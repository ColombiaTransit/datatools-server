# Datatools API benchmark

Run **Datatools API benchmark** from the repository's Actions tab. The selected
workflow ref supplies the candidate. Set `baseline_ref` to an optional branch,
tag or commit from the same repository to run both builds on the same runner.
The summary records both commit IDs. Pull requests that change the benchmark
compare the head with the PR base commit and use the bundled GTFS fixture.

The workflow starts disposable MongoDB 8.0 and PostgreSQL 17 service containers
and runs the Java 21 server locally. It uses Datatools' disabled-auth test mode
and does not connect to a deployed stack or copy its data.

## Add GTFS feeds

The repository's small BART fixture always runs as an import smoke test. To add
larger feeds, enter a JSON array in the workflow's **feeds** input. Use publicly
downloadable, versioned HTTPS ZIP URLs and the SHA-256 checksum of each file.

```json
[
  {
    "name": "Example GTFS",
    "url": "https://github.com/owner/repo/releases/download/v1.0/example.zip",
    "sha256": "<64 hexadecimal characters>"
  }
]
```

Each ZIP is downloaded and verified once before either server starts. Both
versions upload it through the API and poll the server's job endpoint. The
import can take up to 15 minutes per feed within the overall workflow timeout.

## Read the results

- Project list at 2, 10 and 50 projects with 10 feed sources each.
- Feed summaries for projects with 2, 10 and 50 feeds. Each synthetic feed has
  five versions and a label and note.
- Median and p95 of 15 sequential HTTP requests after three warmups. MongoDB
  operations per request come from a separate three-request profiler pass.
  Traced aggregation commands are replayed with `executionStats`.
- The 50-feed scenario runs again on the same fixtures and server after adding
  compound indexes on `FeedVersion(feedSourceId, version)` and
  `FeedVersion(feedSourceId, namespace)`. Compare `50-feeds` with
  `50-feeds-indexed` within the same build. The experiment removes its indexes
  before the import measurements.
- Import upload acknowledgment, elapsed time to observed job completion,
  the duration reported by the job, and peak server RSS sampled during polling.

The action summary shows the main numbers. The artifact includes raw latency
samples, query plans, indexes, import metrics and server logs. The timings
include normal server processing and loopback HTTP. Job completion is observed
with one-second polling. Use the MongoDB operation counts as the reproducible
comparison and treat timing differences as indicative on shared runners.
