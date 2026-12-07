# Local business API performance baseline

This is a reproducible **small, hot, synthetic read workload**, not a capacity,
SLA, authentication, browser, model-quality or 80-design/40-scene acceptance test.
No production endpoint or existing demonstration database was load-tested.

## Workload and environment

The [local entry point](performance-local.mjs) creates its own MySQL container,
volume, network and loopback API process. It performs one ordinary fixture login,
then creates 120 applications, 120 open learning tasks, 28 non-overlapping course
events and seven availability windows. It checks all fixture IDs, versions,
pagination and calendar settings before measurement and compares the complete
fixture snapshot again afterwards.

| Name | Measured GET |
|---|---|
| Applications | `/api/applications?limit=50` |
| Calendar | `/api/calendar?from=2027-01-10T16:00:00Z&to=2027-01-17T16:00:00Z` |
| Tasks | `/api/learning/tasks?status=OPEN&limit=50` |

The calendar covers 11–17 January 2027 in explicitly confirmed `Asia/Shanghai`.
Application/task responses contain 50 items, not the entire 120-item dataset.
There is one authenticated synthetic user and no background business workload.

- Host: Apple M4, arm64, 10 logical CPUs, 24 GiB RAM, Darwin 27.0.0; shared host.
- Node 24.14.0; Java 25.0.4+7-LTS-189; Docker Desktop `desktop-linux`.
  This run does not establish Java 21 or Linux host compatibility.
- API: 128–512 MiB heap, 128 MiB maximum direct memory, `ActiveProcessorCount=2`.
  The processor count is a JVM hint, **not an OS CPU quota**; total RSS is not
  hard-capped by the heap limit.
- MySQL: existing pinned local 8.4 arm64 image, 768 MiB memory and 2 CPU quota.
  Image ID: `sha256:ae113cae2661960c4665a586812ae8150b2a133772a9f3ad63d1f1ae4f9e8ce7`.
- Worker, broker, object storage, parsing and real providers are disabled.
  No root private environment file, real credential or existing database is used.

The [measurement implementation](performance.mjs) uses HTTP/1.1 keep-alive and
closed-loop concurrency 1, 5, then 10, with applications, calendar, tasks in that
fixed order. Each cell has a separate warmup (3 seconds **or** 500 requests) and
sample (12 seconds **or** 2,400 requests), whichever admission bound is hit first.
Each request has a 2.5-second client deadline and a 256 KiB response bound. There
are no retries or redirect following. Issued requests are drained and retained.
Setup is separately bounded to 400 fixture requests; the work deadline is ten
minutes, followed by separately bounded owned-resource cleanup.

Success requires HTTP 200 **and** the exact body hash of the validated fixture
response. Latency runs from request initiation through full response receipt,
excluding the subsequent hash check. Throughput includes client validation and
final drain. Every started request, including errors and censored timeouts, is
in the denominator and nearest-rank P50/P95/P99 population; failed requests are
never dropped. Goodput counts only successful responses.

## Measured result

Run `f40eb6b3-8085-4043-8cb5-52d6347b59b0`, 7 December 2026 UTC:
**20,118/20,118 sampled requests succeeded**, with zero HTTP errors, timeouts,
transport errors, invalid payloads, oversized responses or cancellations.
Warmup contributed a separate 4,423 requests; setup/verification used 293.
Warmup and setup are excluded from the following table.

| API | Concurrency | Samples | Sample seconds | Admission stop | RPS / goodput | P50 ms | P95 ms | P99 ms | Max ms |
|---|---:|---:|---:|---|---:|---:|---:|---:|---:|
| Applications | 1 | 2,400 | 10.516 | Request cap | 228.22 | 3.81 | 7.38 | 10.85 | 18.60 |
| Calendar | 1 | 1,726 | 12.001 | Duration | 143.83 | 5.14 | 14.20 | 17.75 | 31.92 |
| Tasks | 1 | 1,592 | 12.002 | Duration | 132.64 | 5.67 | 13.94 | 16.89 | 128.41 |
| Applications | 5 | 2,400 | 3.133 | Request cap | 765.97 | 6.31 | 8.29 | 10.12 | 16.72 |
| Calendar | 5 | 2,400 | 3.998 | Request cap | 600.31 | 7.99 | 11.40 | 14.43 | 21.63 |
| Tasks | 5 | 2,400 | 3.558 | Request cap | 674.63 | 7.13 | 9.79 | 12.50 | 17.27 |
| Applications | 10 | 2,400 | 2.324 | Request cap | 1,032.74 | 7.76 | 18.24 | 24.26 | 29.73 |
| Calendar | 10 | 2,400 | 2.885 | Request cap | 831.80 | 11.23 | 18.15 | 25.34 | 37.96 |
| Tasks | 10 | 2,400 | 2.892 | Request cap | 829.76 | 11.49 | 17.44 | 21.63 | 28.64 |

API CPU is the cumulative `ps` CPU-time delta divided by the observation interval,
in **one-core percent** (100% means one CPU, not the whole host). RSS is a
roughly one-second sample plus stage boundaries, not an exact peak.

| API / concurrency | API CPU % | Observed API RSS maximum MiB | Valid `ps` samples | Load-generator CPU % |
|---|---:|---:|---:|---:|
| Applications / 1 | 86.25 | 338.44 | 13 | 7.23 |
| Calendar / 1 | 60.39 | 341.75 | 14 | 7.43 |
| Tasks / 1 | 49.88 | 342.25 | 14 | 8.68 |
| Applications / 5 | 168.75 | 304.03 | 5 | 22.92 |
| Calendar / 5 | 150.78 | 313.80 | 6 | 15.14 |
| Tasks / 5 | 170.79 | 315.17 | 6 | 18.85 |
| Applications / 10 | 195.53 | 316.95 | 5 | 32.02 |
| Calendar / 10 | 181.11 | 315.62 | 5 | 29.08 |
| Tasks / 10 | 244.82 | 316.53 | 5 | 35.03 |

There were no `ps` sampling errors. Nine **post-stage single** `docker stats`
observations showed MySQL container memory usage of 463.8–468.3 MiB and CPU
0.46–0.80%. These are idle/post-load observations, **not load-stage averages or
peaks**; stage-level MySQL CPU/memory is unknown. Host one-minute load average
changed from 3.09 to 5.82; unrelated host activity was not controlled.

The fixture snapshots matched after sampling. The API exited; only the run's
owned container, volume and network were removed. Existing OfferFlow container
IDs, images, state, start timestamps and restart counts matched before/after;
this is not a new health acceptance of those existing services.

## Reproduction and evidence

Use an already installed local toolchain, JDBC cache and the pinned local image;
this entry point never installs or pulls anything. It currently uses the
repository's macOS resource profile and `/usr/local/bin/docker`. Supply an existing
JAR under this checkout and its **actual** SHA256 and build-source commit. The
working tree must be clean; current main sources/POM must equal that build source.
Choose a new `.cache` output directory with an existing parent.

```sh
node --test --test-timeout=5000 --test-reporter=tap evals/performance.test.mjs
node --max-old-space-size=256 evals/performance-local.mjs \
  --out .cache/performance-next \
  --jar path/to/already-built.jar \
  --jar-sha256 ACTUAL_64_HEX_SHA256 \
  --build-source ACTUAL_40_HEX_BUILD_COMMIT
```

These are placeholders for a local build, not a downloadable binary or a
one-command new-clone environment. See the [local development prerequisites](../docs/local-development.md).
Review changed measurement code/tests before executing them.

This measurement used runner source
`13299ed61cdc25452da3a4dc45d59139ec2a3ef7` and the existing 57,688,838-byte JAR from
`1c50210d333c8d19496c92d3687ee9a7c98813d5`, SHA256
`07267644f697ff590fcfe86d39bcfb0d101481f6a6867f4cca3198f5e0644345`.
All 179 current main/POM files matched the recorded source. No backend rebuild
or production-code change was needed.

Local, ignored evidence is retained under
`.cache/verification/performance-2026-12-07/` (not shipped in a new clone):

- `review-v1.json`, `review-v2.json`: direct **self-reviews**, not independent reviews.
- `unit-v1*`: 8/8 focused tests passed; `unit-v2*`: 9/9 passed after the fixture fix.
- `run-v1/`: retained setup failure, HTTP 401 on the sole ordinary login,
  zero measured stages, owned resources removed.
- `run-v2/`: `sources.json`, `started.json`, fixture hashes/readiness, per-stage
  results, `requests.jsonl`, `resource-samples.jsonl`, API/cleanup receipts.
  `result.json` SHA256:
  `19041bf5ba4cc13933ac912aecce382d12c0b09d9a6cc19c3cd777befa631ef4`.
  `requests.jsonl` SHA256:
  `5b009cee1e55dc31ce6fe502f49966443f834c5d40946b03d3f055257ad8da49`.

The first failure exposed an insufficient fixture readiness condition:
[`LocalDemoUsers`](../server/src/main/java/dev/offerflow/auth/LocalDemoUsers.java)
initializes two accounts in an `ApplicationRunner` transaction; HTTP health does
not prove that transaction committed. The fixture now performs a bounded,
count-only check in its own new database before its sole login. In run-v2, HTTP
was already healthy while observed committed-account counts were **0, 0, 2**;
the subsequent single login succeeded. The deleted run-v1 database's exact
transaction timing cannot be reconstructed. No production authentication rule,
password handling or login retry was changed.

All 24,541 warmup/sample raw records were separately recomputed against the 18
stage summaries: counts, status/outcome denominators, ranks, throughput, lane
ordering, concurrency/admission limits and drain coverage matched. Source/JAR
hashes, fixture equality and ownership cleanup were also checked.

## Interpretation limits

Closed-loop admission has **coordinated omission**: slower responses reduce the
offered load, so this is not an open-loop arrival distribution. A client timeout
would be a censored observation, not the server's eventual completion latency.
One run, fixed order, short capped stages, warm caches and a small dataset do not
establish steady-state capacity, confidence intervals or an improvement over
another version. The load generator, API and Docker VM share the machine, and
resource polling also adds overhead.

No tuning was justified from these samples alone. This baseline supplies a
repeatable comparison point; a future optimization needs the same fixture,
conditions and a separately recorded baseline/candidate run. Writes, larger
datasets, multiple users, TLS/proxy, browsers, Worker and actual model latency
remain outside this result. The original AUTH, 80-design and 40-scene gates are
unchanged.
