"""Benchmark PostgreSQL imports of the Bogotá feed."""
import argparse
import json
import os
import re
import statistics
import subprocess
from collections import Counter
from datetime import datetime
from pathlib import Path
from tempfile import TemporaryDirectory

from pymongo import MongoClient

from run import DRIVER, RESULTS, download_feeds, import_feed, wait_for_server, write_json

SETTINGS = ("default", "256MB", "256MB", "default")
TIMESTAMP = re.compile(r"\b\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d+")
TABLES = ("stop_times", "trips", "shapes")


def sql(container, database, statement):
    return subprocess.check_output([
        "docker", "exec", container, "psql", "-X", "-U", "postgres", "-d", database,
        "-v", "ON_ERROR_STOP=1", "-At", "-c", statement,
    ], text=True).strip()


def stop_times_markers(log):
    start = log.index("Loading GTFS table stop_times")
    end = re.search(r"loaded in \d+ stop_times records", log[start:])
    if end is None:
        raise RuntimeError("Could not find the end of the stop_times load in the server log")
    # Keep the timestamp from the line containing the first marker.
    first_line = log.rfind("\n", 0, start) + 1
    lines = log[first_line:start + end.end()].splitlines()
    markers = (
        "Loading GTFS table stop_times",
        "from temporary text file...",
        "Indexing stop_times...",
        "Committing transaction...",
    )
    times = []
    thread = None
    remaining = iter(lines)
    for marker in markers:
        for line in remaining:
            timestamp = TIMESTAMP.search(line)
            if marker in line and timestamp:
                times.append(datetime.fromisoformat(timestamp.group() + "+00:00"))
                if thread is None:
                    suffix = re.sub(r"\x1b\[[0-9;]*m", "", line[timestamp.end():])
                    thread = re.match(r"\s*\[([^\]]+)\]", suffix)[1]
                break
        else:
            raise RuntimeError(f"Missing stop_times phase in server log: {marker}")
    return times, thread


def stop_times_phases(times):
    return {
        label: round((times[index + 1] - times[index]).total_seconds(), 3)
        for index, label in enumerate(("prepare_seconds", "copy_seconds", "index_seconds"))
    }


def stored_outcome(container, db):
    version = db.FeedVersion.find_one(
        {}, {"namespace": 1, "validationResult": 1, "mobilityDataResult.notices": 1}
    )
    if not version:
        raise RuntimeError("Import did not persist a feed version")
    schema = version["namespace"]
    if not re.fullmatch(r"[a-zA-Z_][a-zA-Z_0-9]*", schema):
        raise RuntimeError("Unexpected imported PostgreSQL schema name")
    counts = {
        table: int(sql(container, db.name, f'SELECT count(*) FROM "{schema}"."{table}"'))
        for table in TABLES
    }
    validation = version["validationResult"]
    notices = Counter()
    for notice in version["mobilityDataResult"]["notices"]:
        notices[(notice["code"], notice["severity"])] += notice["totalNotices"]
    return {
        "row_counts": counts,
        "internal_validation": {
            key: validation[key] for key in ("errorCount", "firstCalendarDate", "lastCalendarDate")
        },
        "mobilitydata_notices": [
            {"code": code, "severity": severity, "count": count}
            for (code, severity), count in sorted(notices.items())
        ],
    }


def run_trial(container, mongo, jar, workspace, feed, number, setting, profile):
    database = f"perf_pg_import_{number}"
    output = RESULTS / database
    output.mkdir()
    work = workspace / database
    work.mkdir()
    db = mongo[database]
    sql(container, "postgres", f"CREATE DATABASE {database}")
    try:
        if setting != "default":
            sql(container, "postgres", f"ALTER DATABASE {database} SET maintenance_work_mem = '{setting}'")
        actual_setting = sql(container, database, "SHOW maintenance_work_mem")
        if setting != "default" and actual_setting != setting:
            raise RuntimeError(f"Expected {setting} for {database}, got {actual_setting}")
        print(f"Trial {number}: maintenance_work_mem={actual_setting}", flush=True)

        env = work / "env.yml"
        env.write_text(json.dumps({
            "DISABLE_AUTH": True, "AUTH0_CLIENT_ID": "benchmark-local",
            "MONGO_HOST": "127.0.0.1", "MONGO_DB_NAME": database,
            "GTFS_DATABASE_URL": f"jdbc:postgresql://127.0.0.1/{database}",
            "GTFS_DATABASE_USER": "postgres", "GTFS_DATABASE_PASSWORD": "benchmark",
        }), encoding="utf-8")
        config = work / "server.yml"
        config.write_text(json.dumps({
            "application": {
                "port": 4000, "client_assets_url": "http://127.0.0.1",
                "public_url": "http://127.0.0.1:4000", "shortcut_icon_url": "/favicon.ico",
                "notifications_enabled": False,
                "data": {"gtfs": str(work / "gtfs"), "use_s3_storage": False},
            },
            "modules": {}, "extensions": {},
        }), encoding="utf-8")

        server_log = output / "server.log"
        recording = (output / "server.jfr").resolve()
        jvm_args = ["-Xmx4g", "-Duser.timezone=UTC"]
        if profile:
            jvm_args.append(f"-XX:StartFlightRecording=settings=profile,dumponexit=true,filename={recording}")
        with server_log.open("w", encoding="utf-8") as log:
            process = subprocess.Popen([
                "java", *jvm_args, "-jar", str(jar), str(env), str(config),
            ], stdout=log, stderr=subprocess.STDOUT)
            try:
                info = wait_for_server(process)
                db.Project.insert_one({"_id": "benchmark-imports", "name": "Benchmark imports"})
                metrics = import_feed(db, feed, process, number)
                outcome = stored_outcome(container, db)
            finally:
                process.terminate()
                try:
                    process.wait(timeout=15)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()
        log_text = server_log.read_text(encoding="utf-8")
        load = re.search(r"LOAD_FEED .* completed in (\d+) ms", log_text)
        if not load:
            raise RuntimeError(f"Missing the LOAD_FEED duration for trial {number}")
        times, thread = stop_times_markers(log_text)
        result = {
            "trial": number, "commit": info["commit"], "setting": setting,
            "maintenance_work_mem": actual_setting, "load_seconds": int(load[1]) / 1000,
            "end_to_end_seconds": metrics["end_to_end_ms"] / 1000,
            "stop_times": stop_times_phases(times), "outcome": outcome,
        }
        write_json(output / "trial.json", result)
        if profile:
            if outcome["row_counts"] != {"stop_times": 8_884_342, "trips": 175_214, "shapes": 691_005}:
                raise RuntimeError(f"Unexpected Bogotá row counts: {outcome['row_counts']}")
            with (output / "profile.md").open("w", encoding="utf-8") as summary:
                subprocess.run([
                    "java", str(Path(__file__).with_name("StopTimesProfile.java")), str(recording),
                    times[0].isoformat(), times[1].isoformat(), thread,
                ], check=True, stdout=summary)
            report = (output / "profile.md").read_text(encoding="utf-8")
            print(report, flush=True)
            if step_summary := os.getenv("GITHUB_STEP_SUMMARY"):
                with Path(step_summary).open("a", encoding="utf-8") as summary:
                    summary.write(report)
        print(f"Trial {number} complete in {result['end_to_end_seconds']:.2f} s", flush=True)
        return result
    finally:
        sql(container, "postgres", f"DROP DATABASE {database}")


def summarize(trials):
    fields = ("prepare_seconds", "copy_seconds", "index_seconds")
    lines = [
        "## Bogotá PostgreSQL import benchmark", "",
        "| Trial | maintenance_work_mem | Prepare stop_times (s) | COPY (s) | Index (s) | Load job (s) | End to end (s) |",
        "| ---: | --- | ---: | ---: | ---: | ---: | ---: |",
    ]
    for row in trials:
        phases = " | ".join(f"{row['stop_times'][field]:.2f}" for field in fields)
        lines.append(
            f"| {row['trial']} | {row['maintenance_work_mem']} | {phases} | "
            f"{row['load_seconds']:.2f} | {row['end_to_end_seconds']:.2f} |"
        )
    for setting in dict.fromkeys(SETTINGS):
        rows = [row for row in trials if row["setting"] == setting]
        index_time = statistics.median(row["stop_times"]["index_seconds"] for row in rows)
        load_time = statistics.median(row["load_seconds"] for row in rows)
        lines.extend(["", f"- Median ({rows[0]['maintenance_work_mem']}) · index {index_time:.2f} s · load {load_time:.2f} s"])
    same_outcome = all(row["outcome"] == trials[0]["outcome"] for row in trials)
    lines.extend(["", f"Row counts and both validators' counts match across trials: {same_outcome}"])
    text = "\n".join(lines) + "\n"
    (RESULTS / "summary.md").write_text(text, encoding="utf-8")
    print(text)
    if not same_outcome:
        raise RuntimeError("Import row counts or validation counts differ between trials")


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--postgres-container", required=True)
    parser.add_argument("--profile", action="store_true", help="Record a single Bogotá import with JFR")
    args = parser.parse_args()
    RESULTS.mkdir()
    (jar,) = Path("candidate/target").resolve().glob("dt-*.jar")
    with TemporaryDirectory() as working_dir, MongoClient("127.0.0.1", appname=DRIVER) as mongo:
        workspace = Path(working_dir)
        _, feed = download_feeds(workspace)
        trials = []
        settings = ("default",) if args.profile else SETTINGS
        for number, setting in enumerate(settings, start=1):
            trials.append(run_trial(args.postgres_container, mongo, jar, workspace, feed, number, setting, args.profile))
            write_json(RESULTS / "trials.json", trials)
        if not args.profile:
            summarize(trials)


if __name__ == "__main__":
    main()
