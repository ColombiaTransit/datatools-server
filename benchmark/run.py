"""Benchmark the Datatools API against disposable local databases."""
import gzip
import hashlib
import json
import math
import os
import re
import statistics
import subprocess
import time
from contextlib import contextmanager
from datetime import datetime, timezone
from pathlib import Path
from tempfile import TemporaryDirectory
from urllib.error import URLError
from urllib.parse import urlencode, urlsplit
from urllib.request import Request, urlopen

from bson import json_util
from pymongo import MongoClient

SCENARIOS = (2, 10, 50)
VERSIONS_PER_FEED = 5
WARMUPS = 3
SAMPLES = 15
PROFILE_SAMPLES = 3
API = "http://127.0.0.1:4000/api/manager/"
DRIVER = "datatools-benchmark"
RESULTS = Path("benchmark-results").resolve()
FIXTURE = Path("candidate/src/test/resources/com/conveyal/datatools/gtfs/bart_new_lite.zip")


def json_response(data):
    if data.startswith(b"\x1f\x8b"):
        data = gzip.decompress(data)
    result = json.loads(data)
    # Some Datatools routes serialize a JSON string containing a job response.
    return json.loads(result) if isinstance(result, str) else result


def request(route, payload=None):
    body = None if payload is None else json.dumps(payload).encode()
    headers = {"Accept": "application/json", "Content-Type": "application/json"}
    with urlopen(Request(API + route, data=body, headers=headers), timeout=30) as reply:
        return json_response(reply.read())


def write_json(path, value):
    path.write_text(json_util.dumps(value, indent=2) + "\n", encoding="utf-8")


def seed_project(db, project_id, count):
    date = datetime(2026, 1, 1, tzinfo=timezone.utc)
    db.Project.insert_one({"_id": project_id, "name": project_id, "autoFetchFeeds": False})
    label_id = project_id + "-label"
    db.Label.insert_one({
        "_id": label_id, "projectId": project_id, "name": "Benchmark label",
        "color": "#336699", "adminOnly": False,
    })
    feeds, notes, versions = [], [], []
    for number in range(count):
        feed_id = f"{project_id}-feed-{number}"
        note_id = feed_id + "-note"
        feed = {
            "_id": feed_id, "name": feed_id, "projectId": project_id,
            "isPublic": False, "deployable": False, "lastUpdated": date,
            "labelIds": [label_id], "noteIds": [note_id],
            "publishedVersionId": f"{feed_id}-v1",
        }
        feeds.append(feed)
        notes.append({"_id": note_id, "body": "Benchmark note", "date": date, "adminOnly": False})
        for version in range(1, VERSIONS_PER_FEED + 1):
            version_id = f"{feed_id}-v{version}"
            versions.append({
                "_id": version_id, "feedSourceId": feed_id, "version": version,
                "namespace": version_id, "name": version_id, "updated": date,
                "lastUpdated": date,
                "validationResult": {
                    "errorCount": 0, "firstCalendarDate": "20000101", "lastCalendarDate": "20991231",
                },
            })
    db.FeedSource.insert_many(feeds)
    db.Note.insert_many(notes)
    db.FeedVersion.insert_many(versions)


def measure(db, route, expected, output, scenario, capture_plans=False):
    for _ in range(WARMUPS):
        rows = request(route)
        if not isinstance(rows, list) or len(rows) != expected:
            raise RuntimeError(f"{scenario}: expected {expected} API results")
        if route == "secure/project" and any(row.get("feedSourceCount") != 10 for row in rows):
            raise RuntimeError(f"{scenario}: incorrect feed counts")
        if route != "secure/project" and any(
            (row.get("latestVersion") or {}).get("id") != f"{row['id']}-v{VERSIONS_PER_FEED}" for row in rows
        ):
            raise RuntimeError(f"{scenario}: incorrect latest feed versions")

    durations = []
    for _ in range(SAMPLES):
        started = time.perf_counter()
        request(route)
        durations.append((time.perf_counter() - started) * 1000)

    # Count MongoDB operations separately so the profiler does not affect HTTP timings.
    db["system.profile"].drop()
    db.command("profile", 2)
    try:
        for _ in range(PROFILE_SAMPLES):
            request(route)
    finally:
        db.command("profile", 0)

    operations = list(db["system.profile"].find({"appName": {"$ne": DRIVER}}))
    if not operations:
        raise RuntimeError(f"{scenario}: no MongoDB operations captured")
    if capture_plans:
        plans = []
        seen = set()
        for operation in operations:
            command = operation.get("command", {})
            if "pipeline" not in command:
                continue
            query = {key: command[key] for key in ("aggregate", "pipeline", "cursor")}
            signature = json_util.dumps(query)
            if signature not in seen:
                plans.append(db.command("explain", query, verbosity="executionStats"))
                seen.add(signature)
        write_json(output / f"{scenario}-explain.json", plans)

    return {
        "scenario": scenario, "endpoint": route, "items_returned": expected,
        "samples_ms": [round(value, 3) for value in durations],
        "median_ms": round(statistics.median(durations), 3),
        "p95_ms": round(sorted(durations)[math.ceil(len(durations) * 0.95) - 1], 3),
        "mongo_operations": len(operations), "profile_requests": PROFILE_SAMPLES,
        "mongo_operations_per_request": round(len(operations) / PROFILE_SAMPLES, 2),
    }


def download_feeds(directory):
    feeds = [{"name": "BART lite (repository fixture)", "path": FIXTURE}]
    entries = json.loads(os.environ.get("BENCHMARK_FEEDS") or "[]")
    if not isinstance(entries, list):
        raise ValueError("feeds must be a JSON array")
    for number, item in enumerate(entries):
        name, url, expected = (item[key] for key in ("name", "url", "sha256"))
        if not name or urlsplit(url).scheme != "https" or not re.fullmatch(r"[a-fA-F0-9]{64}", expected):
            raise ValueError("Each feed requires a name, an HTTPS URL and a SHA-256 checksum")
        path = directory / f"feed-{number}.zip"
        digest = hashlib.sha256()
        with urlopen(url, timeout=60) as response, path.open("wb") as file:
            if urlsplit(response.url).scheme != "https":
                raise ValueError("Feed download must use HTTPS")
            while chunk := response.read(1024 * 1024):
                digest.update(chunk)
                file.write(chunk)
        if digest.hexdigest() != expected.lower():
            raise ValueError(f"Checksum mismatch for {name}")
        feeds.append({"name": name, "path": path})
    return feeds


def import_feed(db, feed, process, number):
    project_id = "benchmark-imports"
    source = request("secure/feedsource", {
        "name": f"Benchmark import {number}", "projectId": project_id,
        "retrievalMethod": "MANUALLY_UPLOADED",
    })
    source_id = source["id"]
    route = API + "secure/feedversion?" + urlencode({"feedSourceId": source_id})
    started = time.perf_counter()
    result = subprocess.run([
        "curl", "--silent", "--show-error", "--fail-with-body", "--max-time", "180",
        "--compressed", "--header", "Content-Type: application/zip", "--header", "Expect:",
        "--data-binary", "@" + str(feed["path"]), route,
    ], check=True, capture_output=True)
    job_id = json_response(result.stdout)["jobId"]
    acknowledged = time.perf_counter()
    peak_rss = 0
    deadline = started + 900
    while time.perf_counter() < deadline:
        status_text = Path(f"/proc/{process.pid}/status").read_text()
        match = re.search(r"^VmRSS:\s+(\d+)", status_text, re.MULTILINE)
        if match:
            peak_rss = max(peak_rss, int(match.group(1)))
        job = request(f"secure/status/jobs/{job_id}")
        status = job["status"]
        if status["error"]:
            raise RuntimeError(f"Import failed for {feed['name']}: {status.get('message')}")
        if status["completed"]:
            elapsed = time.perf_counter() - started
            if not db.FeedVersion.find_one({"feedSourceId": source_id}, {"_id": 1}):
                raise RuntimeError(f"No persisted version for {feed['name']}")
            return {
                "name": feed["name"], "zip_bytes": feed["path"].stat().st_size,
                "upload_ack_ms": round((acknowledged - started) * 1000, 3),
                "end_to_end_ms": round(elapsed * 1000, 3),
                "server_job_ms": status.get("duration"),
                "peak_sampled_server_rss_kib": peak_rss,
            }
        time.sleep(1)
    raise RuntimeError(f"Import timed out for {feed['name']}")


def wait_for_server(process):
    for _ in range(60):
        if process.poll() is not None:
            raise RuntimeError("Datatools stopped during startup. Inspect server.log.")
        try:
            return request("public/appinfo")
        except (URLError, ValueError):
            time.sleep(1)
    raise RuntimeError("Datatools did not start. Inspect server.log.")


@contextmanager
def feed_version_indexes(db):
    indexes = [
        db.FeedVersion.create_index([("feedSourceId", 1), ("version", -1)]),
        db.FeedVersion.create_index([("feedSourceId", 1), ("namespace", 1)]),
    ]
    try:
        yield
    finally:
        for index in indexes:
            db.FeedVersion.drop_index(index)


def run_version(role, feeds, mongo, workspace):
    output = RESULTS / role
    output.mkdir()
    work = workspace / role
    work.mkdir()
    db = mongo[f"perf_{role}"]
    checkout = Path(role)
    (jar,) = checkout.glob("target/dt-*.jar")
    app_env = work / "env.yml"
    app_env.write_text(json.dumps({
        "DISABLE_AUTH": True, "AUTH0_CLIENT_ID": "benchmark-local",
        "MONGO_HOST": "127.0.0.1", "MONGO_DB_NAME": db.name,
        "GTFS_DATABASE_URL": f"jdbc:postgresql://127.0.0.1/{db.name}",
        "GTFS_DATABASE_USER": "postgres", "GTFS_DATABASE_PASSWORD": "benchmark",
    }), encoding="utf-8")
    config = work / "server.yml"
    config.write_text(json.dumps({
        "application": {
            "port": 4000, "public_url": "http://127.0.0.1:4000",
            "client_assets_url": "http://127.0.0.1",
            "shortcut_icon_url": "/favicon.ico", "notifications_enabled": False,
            "data": {"gtfs": str(work / "gtfs"), "use_s3_storage": False},
        },
        "modules": {}, "extensions": {},
    }), encoding="utf-8")

    with (output / "server.log").open("w") as log:
        process = subprocess.Popen([
            "java", "-Xmx4g", "-Duser.timezone=UTC", "-jar", str(jar), str(app_env), str(config),
        ], stdout=log, stderr=subprocess.STDOUT)
        try:
            info = wait_for_server(process)
            rows = []
            first = 0
            for count in SCENARIOS:
                for index in range(first, count):
                    seed_project(db, f"project-{index}", 10)
                rows.append(measure(db, "secure/project", count, output, f"{count}-projects", True))
                first = count
            with feed_version_indexes(db):
                rows.append(measure(db, "secure/project", 50, output, "50-projects-indexed", True))

            for count in SCENARIOS:
                project_id = f"project-with-{count}-feeds"
                seed_project(db, project_id, count)
                route = "secure/feedsourceSummaries?" + urlencode({"projectId": project_id})
                rows.append(measure(db, route, count, output, f"{count}-feeds", True))

            with feed_version_indexes(db):
                write_json(output / "feed-version-indexes-experiment.json", list(db.FeedVersion.list_indexes()))
                rows.append(measure(db, route, 50, output, "50-feeds-indexed", True))

            write_json(output / "api.json", rows)
            write_json(output / "mongo-indexes.json", {
                name: list(db[name].list_indexes()) for name in ("Project", "FeedSource", "FeedVersion", "Label", "Note")
            })
            db.Project.insert_one({"_id": "benchmark-imports", "name": "Benchmark imports"})
            imports = []
            for number, feed in enumerate(feeds):
                imports.append(import_feed(db, feed, process, number))
                write_json(output / "imports.json", imports)
            commit = info.get("commit") or subprocess.check_output(
                ["git", "-C", role, "rev-parse", "HEAD"], text=True
            ).strip()
            write_json(output / "run.json", {"commit": commit, "versions_per_feed": VERSIONS_PER_FEED})
            return commit, rows, imports
        finally:
            process.terminate()
            try:
                process.wait(timeout=15)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


def write_summary(results):
    lines = ["## Datatools API benchmark", ""]
    for role, (commit, rows, imports) in results.items():
        lines.extend([
            f"### {role} · `{commit}`", "",
            "| Scenario | Median (ms) | p95 (ms) | MongoDB operations per request |",
            "| --- | ---: | ---: | ---: |",
        ])
        for row in rows:
            lines.append(f"| {row['scenario']} | {row['median_ms']} | {row['p95_ms']} | "
                         f"{row['mongo_operations_per_request']} |")
        lines.extend([
            "", "| GTFS import | ZIP bytes | Upload acknowledged (ms) | End to end (ms) |",
            "| --- | ---: | ---: | ---: |",
        ])
        for item in imports:
            name = item["name"].replace("|", "&#124;").replace("\n", " ")
            lines.append(f"| {name} | {item['zip_bytes']} | {item['upload_ack_ms']} | {item['end_to_end_ms']} |")
        lines.append("")
    summary = "\n".join(lines)
    (RESULTS / "summary.md").write_text(summary + "\n", encoding="utf-8")
    if step_summary := os.environ.get("GITHUB_STEP_SUMMARY"):
        with open(step_summary, "a", encoding="utf-8") as file:
            file.write(summary + "\n")


def main():
    RESULTS.mkdir()
    results = {}
    with TemporaryDirectory() as temp_dir, MongoClient("127.0.0.1", appname=DRIVER) as mongo:
        workspace = Path(temp_dir)
        feeds = []
        roles = ["baseline", "candidate"] if Path("baseline/pom.xml").exists() else ["candidate"]
        for role in roles:
            results[role] = run_version(role, feeds, mongo, workspace)
        write_summary(results)
        print((RESULTS / "summary.md").read_text(encoding="utf-8"))


if __name__ == "__main__":
    main()
