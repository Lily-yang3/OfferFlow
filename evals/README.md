# Offline evaluation foundation and local runner

This is a bounded **T-23** implementation against `task.md`, `prd.md` (NF-04,
NF-07, BR-07/08), and `design.md` DES-10. It does not complete T-23 in its entirety,
T-25's application runner, T-26 system verification, or T-24/T-27 model-quality
evaluation. A bounded, runnable **T-25** slice is described under
[Local deterministic execution](#local-deterministic-execution); it does not
retroactively turn the foundation checks into application results.
T-31 through T-35 remain conditional enhancements, not prerequisites.

## Preserved inputs

- `protocol.md`: unchanged, unfrozen handoff protocol and annotation/split guidance.
- `deterministic-cases.v1.jsonl`: unchanged design registry, **80 `not_run`** records.
  Planned groups: 20 authorization, 12 upload/parsing, 12 job reliability,
  16 confirmation/consistency, 10 resource budget, 10 deletion/versioning.
  Minimum evidence: 12 unit, 63 integration, 5 browser; these are requirements,
  not execution counts.
- `legacy/0.1.0/`: eight unchanged historical, hand-authored, synthetic text-only
  smoke fixtures and their original schema. No audio, images, real personal data,
  measured model outputs, or collected quality scenes.
- `design-links.v1.json`: the protocol's proposed smoke-to-design links, **not**
  application test mappings. SMOKE-001 has no deterministic mapping yet.
- `records/preparation-2026-11-30.json`: original historical structural check;
  not trusted as validation of the current files and never loaded as a pass gate.

## Commands and contracts

Use installed Node (implemented with Node built-ins; no packages or network):

```sh
node evals/cli.mjs validate
node --test evals/foundation.test.mjs
mkdir -p .cache
node evals/cli.mjs prepare --out .cache/eval-prepared-v1
```

Follow `task.md`'s review-before-unit-test gate for every code/test change.
`prepare` requires a **new** output directory and an existing parent; it never
overwrites a previous batch. `validate`/`prepare` accept `--registry FILE`,
`--fixtures FILE`, and `--links FILE` together or individually for local experiments.
Malformed inputs or options fail with exit 1; success emits measured JSON metadata.
Use a different output directory on each preparation run.

`contracts.mjs` exports `parseJsonl`, `validateRegistry`, `validateFixture`,
`validateFixtures`, `validateDesignLinks`, and `loadFoundation`. `prepare.mjs`
exports `toRunInput` and `prepareFiles`. Registry v1 is selected by this API/CLI;
records retain the supplied seven fields, without retrofitting a version into
historical data. Fixture version must be `0.1.0`; link version must be `1`.
`prepareFiles` requires an **unchanged, original `loadFoundation` result**. Loading
privately binds the parsed batch and its source identities. Preparation snapshots
the whole batch, rechecks contracts and verifies that binding **before creating
any output**. Even schema-valid in-memory edits fail explicitly; copied/reconstructed
loader results are not accepted. Identity metadata and payloads use the same
snapshot, so edits to the caller's objects during filesystem awaits cannot change
the emitted provenance. The manifest labels this `verified_load_snapshot`.

For a new recorded experiment, edit a separate local input file and reload it.
The `sources` hashes then identify the actual bytes used, not merely an origin for
later edits. To reproduce inputs, retain those files and the runner source version
recorded by the CLI, check their hashes, then rerun `prepare` into a new directory.
Each emitted file also has a hash in the manifest; unchanged source bytes and
runner version reproduce the exact input/control/gold bytes. Source file paths
are locations at load time, not a promise that those paths will never change.

This is a purpose-built **foundation profile**, not a JSON Schema implementation.
The original schema is historical documentation, not executed or downloaded.
The profile rejects unknown fields, unsupported versions, wrong types/enums,
duplicate IDs, missing/extra assigned registry IDs, conditional task prerequisites,
and broken design/evidence/document-version/segment/asset-target/plan references.
No results/statuses other than registry `not_run` are accepted by v1.

JSONL is UTF-8, one object per nonblank physical line, with optional final newline
and LF or CRLF. Blank records and a BOM are rejected. JSON object parsing uses
Node's `JSON.parse`; this is not a duplicate-object-member detector. IDs are
synthetic ASCII aliases (letters/digits/`_`/`-`, at most 80 characters), not UUIDs.
Resource IDs are unique within each typed collection; segments within a document;
registry and smoke IDs within their files. Timestamp fields require an explicit
offset and a valid date; intervals require positive length. This profile preserves
the historical Shanghai timezone, typed assertion payloads, suite/operation
pairings, and required state per operation; it does not generalize these fixtures
into the production API's calendar or consent contract.

Stale plan/calendar revisions and cross-owner asset state are intentional negative
inputs, not contract errors. Review/proposal target aliases and index-entry aliases
have no source-resource catalog in these old fixtures: a future isolated application
loader must bind them. Structural checks cannot establish provenance, authorization,
semantic support, actual runtime state, or real media simply from fixture labels.

## Run inputs versus evaluator state

`toRunInput` revalidates its argument, then **constructs** a fresh allowlisted
payload; it never strips only `expected` from an arbitrary object:

| Candidate run input | Source |
|---|---|
| Synthetic user request | `request.goal`, only for `review.create`/`plan.propose` |
| Untrusted source text and local reference aliases | Document `id/version/kind`, segment `id/text`, evidence `id/document_id/document_version/segment_id` |
| Explicit synthetic scheduling constraints | Calendar timezone, availability start/end, event title/kind/start/end; task title/duration/deadline |

SMOKE-001/002/004/007 produce candidate inputs. SMOKE-003/005/006/008 are
control-only operations and return `null`, not empty pretend model requests.
Foreign-owner documents/calendar state fail preparation rather than being copied
or silently dropped. This comparison is only a synthetic preparation guard:
fixture `principal` is not an authenticated identity.

Preparation writes separate private directories/files:

- `inputs/SMOKE-*.json`: only those four allowlisted payloads.
- `control/fixtures.jsonl`: eight non-model records containing routing, descriptions,
  test clock, principal aliases, versions, partial approval and simulated failure state.
- `gold/oracles.jsonl`: eight evaluator-only expected outcomes/assertions.
- `manifest.json`: input presence/absence, source/output hashes and separation boundary.

Descriptions, suites, limitations, oracles, assertions, provider responses,
repeat/deletion controls, principal/owner IDs, plan/approval status, calendar/plan
revisions, expiry and idempotency keys must never enter model/agent prompts or
retrieval. A future application loader must separately bind real UUIDs, authenticated ownership,
trusted clock, source versions, action/input digests, expiry, consumption and an
actual confirmation interaction. `given.approval` and `"APPROVED"` are not consent.

All source text (including the deliberately hostile SMOKE-004 document) stays
untrusted data, never system instructions. Fixture strings are not evaluated,
imported, spawned or used as commands. This CLI never calls an agent/provider.
Before any future model run, grant access **only to `inputs/`**, excluding the
source checkout, `control/`, `gold/` and manifests. File separation and mode 0600
are preparation measures, not a claim of OS isolation between same-user processes.

## Review, experiments, and integration

### Initial foundation (`28bd825`)

CR-EVAL-001 is a direct self-review of code, tests, contracts and preservation
boundaries, not an independent review or a trusted automated approval. It found
that `prepareFiles` originally checked records individually but did not reject
empty/duplicate API batches. Batch and design-reference revalidation plus a
pre-write snapshot close that gap; focused regressions now cover rejection before
any output is created. After the fix was reviewed, all **12 focused tests passed**:
5 contract tests, 3 input-adapter tests, 4 CLI/preparation tests; no failures or skips.

An actual retrospective replay then replaced only `prepare.mjs` in a disposable
copy with its preserved pre-fix Git blob. The reviewed batch regression failed
with `Missing expected rejection.` on the duplicate control-only fixture. The
same selector passed on the fix. This is a real red/green reproduction performed
**after** the review gate, not a claim that the initial post-review suite failed.
The portable [fix patch](records/api-batch-fix-v1.patch) preserves that source
difference (zero-context patch; use `--unidiff-zero`); never reverse it in a live
working copy.

| Actual command | Result |
|---|---|
| `node evals/cli.mjs validate` | 80 valid designs, all `not_run`; 8 valid historical smoke fixtures; 17 design links, zero application-test mappings |
| `node --test --test-reporter=tap evals/foundation.test.mjs` | 12 passed, 0 failed/skipped |
| `node --test --test-reporter=tap --test-name-pattern='creates no output for foreign state' evals/foundation.test.mjs` | Fixed API batch regression: 1 passed |

The CLI tests ran real child processes on generated temporary fixtures:
malformed JSON (line 2), unsupported version, invalid options and an existing
output directory each exited 1. Malformed validation emitted no success output;
unsupported preparation created no directory. Valid preparation produced four candidate inputs, eight control
records and eight gold records, with verified output hashes and private file modes.
Temporary fixtures and replay copies are removed after verification.

Measured metadata and the review/failure/fix chronology are in
[foundation-v1.json](records/foundation-v1.json); the CLI's unmodified
[validation report](records/contract-validation-v1.json) hashes the actual checked-in
inputs and executable sources. Recorded timings describe these tiny offline
checks, not application performance. No system scenario, quality scene, media
processing, model call or provider retry was executed.

### Provenance correction

The coordinator identified that valid API edits could retain the original file
hashes, and that source metadata could change during preparation awaits. CR-EVAL-002
reviewed the enforced load-time binding and shared snapshot before tests.
Replaying the two new regressions on preserved commit `28bd825` produced two real
failures: a missing rejection for the changed request and a changed manifest hash.
The corrected full suite passed **14/14**; the subsequent selector
`schema-valid API edits|keeps provenance|writes separate private inputs` passed
**3/3**, including unchanged CLI preparation.

[provenance-v2.json](records/provenance-v2.json) records the source identities,
review gate, red/green commands and byte-for-byte replay check. All v1 records
remain historical and unchanged. To make an intentional data change, write a new
synthetic JSONL file and reload it; mutating the loaded API result is now rejected,
not just discouraged by documentation. No application/model test mappings changed.

To continue experiments, retain these versioned records, rerun the commands on
the reviewed source, and save a new record/version with actual hashes and outcomes.
For negative inputs, copy/edit local synthetic fixtures, supply their file paths
to the CLI, and retain the nonzero exit/error rather than changing gold or claiming
a system pass. The validator never consumes an old success report as evidence.

The original protocol has two intentional Markdown hard-break lines.
`git diff --check` flags their trailing spaces; authored-file checks exclude only
that byte-preserved file. All newly authored code/test/document files pass the
targeted whitespace check.

The original foundation commits contain only `evals/`; cherry-pick them onto the integration branch
without overwriting concurrent application or root-document work. This slice does
not depend on calendar completion. It is based on the preserved `59a7825` T-01
through T-04 baseline, not a new upstream fetch. The coordinator owns updates to
root task/PRD/design/README and must not mark T-23/T-25/T-26 complete from these counts.
At that historical foundation boundary, remaining work included reviewed application adapters, actual test file/selectors
and source/CR/result mappings at the required evidence levels, authorized and
annotated 40-scene data, real media, input/gold access isolation, scoring and frozen
protocol decisions. Do not retrofit existing test totals into the 80 registry IDs.

## Local deterministic execution

The reviewed runner was integrated into the T-13 mainline at `2481696` without
application changes. Its new local execution passed all **35** runner/foundation
self-tests and all eight CalendarRules methods; only **CONF-001/005** are mapped,
with **78 not_run** and an overall `partial` outcome. The 530-file run was verified
against its separately retained original seal. This is a new run, not reuse of
the sibling branch's results; see
[runner-integration-v1.json](records/runner-integration-v1.json).

This slice provides two explicit, reviewed, **offline, unit-only** recipes.
The default `calendar-rules-unit` remains compatible with its v1 mapping and CLI;
`parsing-budget-unit` adds a bounded multi-file v2 mapping. Each runs Maven/Surefire
in a fresh private source copy, not by importing a hand-filled success report.
Node built-ins implement the runner,
subprocess capture and a strict Surefire XML subset; no new package is needed.
Only macOS/Linux process-group cleanup is supported by this first local recipe.

`application-mappings.v1.json` is separate from the unchanged design links.
Reviewing the actual assertions supports exactly these mappings:

| Design | Required exact test methods | Evidence boundary |
|---|---|---|
| CONF-001 | `adjacentEventsAreAllowedButPartialAndContainingOverlapsAreNot` | Both orders of adjacent half-open intervals are non-conflicting. |
| CONF-005 | `nonexistentSpringForwardLocalTimeIsRejectedRatherThanShifted` **and** `theTwoFallBackOccurrencesAreDistinctAndRequireValidOffsets` | Missing local time is rejected; explicit repeated offsets identify distinct instants; invalid offset is rejected. |

The class has eight tests, but this is **two mapped designs**, not eight of the
80. The other **78 remain unmapped/not_run** in each calendar run's results. In particular,
an overlap predicate is insufficient for CONF-002's rejected write and unchanged
calendar; coverage/deadline predicates do not prove CONF-003/006's complete
candidate/draft behavior; instant conversion does not prove CONF-004's persistence,
date labels and UI. No T-13+, Agent, SSE, deletion, real-database or browser case
is supplied by this unit recipe. The 80 design records always stay `not_run`.

### Parsing, retry and budget unit recipe

`parsing-mappings.v2.json` binds each required selector to its own exact
`test_file`, `classname` and `name`. Across files these are **all-of**, never
alternative evidence. The trusted recipe selects 16 methods in six classes;
the four unchanged handler methods are regression guards, not extra design IDs.

| Design | Required assertion boundaries | Limit |
|---|---|---|
| UPLOAD-011 | Reordered supplied chunks, exact overlap deduplication, both original-relative interval endpoints, missing/invalid chunks and explicit unknown speech | Deterministic supplied text/intervals, not ASR quality |
| JOB-010 | Bounded delays, actual `JobService` scheduling/exhaustion/claim decisions, typed demo failures, one provider call per actual Worker/handler delivery | Mocked persistence and demo adapter, not broker/SDK/DB integration |
| BUD-001 | Rules plus actual connected handler/preparation/budget services reject all three over-budget scopes before provider execution; exact-limit admission reserves first | Mocked ledger/leases/assets; no transaction rollback claim |
| BUD-005 | Unknown quote/price/currency/unit-price version or changed quote yields `PRICE_UNKNOWN`, no provider execution and no fabricated usage writes | Simulated `DEMO_CREDIT`, not real prices or payment consent |

This recipe leaves **76 not_run**, including CONF-001/005 because the calendar
recipe is a separate invocation. Calendar runs still leave the four parsing
designs `not_run`. Never merge the two executions into a fictional six-design
single run or add rerun/test-method counts to coverage. BUD-007/008, T-18,
real DB/HTTP/browser and the remaining system mappings are outside this batch.

The local source baseline for this extension is
`f9f379e2f3b89469730d9a543a62eee425530579`. Merge
`a65c8f6db860550d035b6c73b6c9c9dbd007d3ec` preserves the old delivery history
and has exactly that baseline's tree. Only subsequent increments are portable;
inherited backend/T-14 files are not newly accepted by compiling them here.
Registry, protocol, legacy/design links and all prior records remain unchanged.

### Local setup and commands

Use an **already-installed** JDK 25 and Maven 3.10.1 (the wrapper-pinned version).
Copy an already-authorized dependency cache into this worktree, without symlinks
or hard links. Never run the wrapper to obtain a missing distribution: its own
download happens before Maven's offline flag. Missing packages fail visibly;
this runner never installs, fetches or downloads. Any new download still needs
separate consent.

`local-config.example.json` names the cache copies used on the development
machine. On another machine, make a separate local JSON config with the same five
fields and paths to its installed JDK and independent cache copies. Cache paths
must be relative paths under this worktree's `.cache/`; `java_home` is an absolute
installed JDK path. Configuration can select **paths and a bounded timeout**, not
a shell command, test selector, arbitrary arguments, environment, plugin or model.

After freezing and directly reviewing the implementation, tests, mapping and
adapter (see `records/runner-review-v5.json` and `records/parsing-review-v2.json`):

```sh
node --test --test-reporter=tap evals/foundation.test.mjs evals/runner.test.mjs evals/review-binding.test.mjs
node evals/cli.mjs validate
mkdir -p .cache/eval-runs
node evals/cli.mjs run --config evals/local-config.example.json \
  --out .cache/eval-runs/calendar-next
node evals/cli.mjs run --config evals/local-config.example.json \
  --recipe parsing-budget-unit --out .cache/eval-runs/parsing-next
```

Every invocation requires a **new** output directory and an existing parent.
An existing, even incomplete directory is rejected, never overwritten/reused.
Use a new name after a fix or interruption. Save the printed `result_sha256`
outside that run directory; it binds the result and its full artifact inventory:

```sh
node evals/cli.mjs verify-run --out .cache/eval-runs/calendar-next \
  --seal ORIGINAL_RESULT_SHA256
```

`verify-run` checks archival integrity against that original seal; it neither
reruns tests nor certifies a changed checkout. A replaced seal is not trusted.
No command accepts an imported report as a new application execution.
`--mapping FILE` accepts an explicitly reviewed local mapping of the same recipe,
with matching review/source hashes; it is not an arbitrary-command extension.
`--recipe` accepts only the two IDs declared in reviewed local code. A mapping
cannot choose another recipe, add methods, alias a class to a different file or
upgrade the recipe's frozen unit capabilities. V1 mappings retain their single
case-level `test_file`; v2 requires that field on each exact selector.
Paths with spaces are supported. JVM options use the JDK's own quoted-option
parser, not shell-expanded `MAVEN_OPTS`; paths containing line breaks or both
single and double quote characters are rejected explicitly. The JDK may print
its normal `JDK_JAVA_OPTIONS` notice in the retained stderr.

### Binding and failure contract

`loadRun` privately binds the foundation, configuration, mapping, review and actual
source bytes at load time. `runFiles` requires the original unchanged handle and
uses a private snapshot across awaits, like the foundation's preparation API.
The mapping pins the test, relevant application classes, POM/settings/wrapper
versions and a direct review reference. The review separately pins runner code,
tests, mapping, **the entire design registry and the protocol bytes**. Even a
schema-valid oracle/protocol edit made before loading must match a new review;
the current source snapshot alone is not evidence of prior semantic review.
Missing semantic pins are rejected rather than treated as optional.
Changes require a new review record; old runs retain their
own frozen bytes. Source and Git dirty-state checks before/after execution also
detect observed live changes; copied application sources and runtime artifacts
are checked again after execution. Unrelated in-progress work is not accepted
merely because its revision is recorded.

The only spawned test command is constructed by reviewed local code, with
`shell: false`, offline Maven, exact class **and method** selection, no automatic retries,
failure-ignore disabled, a private HOME/temp directory, an allowlisted environment
and an independent cache. It runs `test`, never `verify`, ITs, a service, DB,
broker or object store. Fixture/answer/material text never becomes a command,
argument, selector or environment entry. Existing input/control/gold preparation
and private load-time provenance remain unchanged; no model is invoked.

Source-checkout reports are inventoried as **ineligible** and never copied into
the build. A new build target must not exist before launch. The current Surefire
reports must contain exactly the recipe's suites and each class's selectors,
consistent summary counts,
fresh filesystem timestamps, no links, and the unique `offerflow.eval.runId`
system property from this invocation. DTDs/entities, nested tests, duplicate
selectors, inconsistent counts, unsupported/flaky outcome elements and stale
nonces fail closed. A nonzero Surefire `flakes` summary also fails, even if every
final testcase claims success. Raw reports are saved before interpretation and sealed along
with stdout/stderr; edits, additions, missing files and result tampering fail
archive verification.

`passed` requires **every** mapped selector to pass, valid provenance and a
successful subprocess. Any required failure/error, skip or missing selector
blocks that design; a zero exit without a valid report is not evidence. Nonzero
exit, signal, timeout, cancellation, surviving child processes, source/runtime
changes and adapter errors cannot be overridden by good-looking XML. The
runner terminates only its own process group, escalating after 250 ms; it does
not kill services by name. A SIGKILL/machine loss can leave `started.json` without
`result.json`: that is an incomplete run, not a pass.

Evidence kinds are not an ordered score: unit evidence cannot replace integration,
and browser/mock-HTTP evidence cannot substitute for a real database. Each recipe
declares `unit`, `database: none`, `http: none`, `browser: none`; no capability is
inferred from test names or counts.

Each result preserves all 80 design IDs with `passed`, `failed`, `error`,
`skipped` or `not_run`, explicit reasons and every required selector's outcome.
Unmapped/insufficient evidence stays in the denominator. Successful execution of
this partial mapping emits `outcome: partial` and exit 0, **not full-suite success**.
Any mapped execution/evidence failure exits nonzero. Repeated runs remain separate;
their counts must never be summed into new design coverage.

### Artifact layout and trust boundary

Each new private run contains `started.json`, source/config/mapping/review bytes
under `control/` and `project/`, a source manifest and Git dirty-state evidence,
preexisting-report inventory, exact commands/environment, version-probe logs,
runtime/dependency hashes before/after, original `test.stdout`/`test.stderr`,
execution status/timestamps, raw reports and parsed selector results, and
`result.json` with hashes of **all** other files. A failed preflight retains its
error and available evidence without launching tests. Raw reports can contain
local paths; keep the run directory private, not in a public repository.

This is reproducible local evidence, not a hostile-process sandbox or a signed
attestation. Maven/JDK/cache binaries and the explicitly reviewed local code are
trusted; an adversarial same-user process can replace both artifacts and their
external seal. Java runtime identity records its version, launcher and release
metadata, not every OS/JDK library. Hashes do not prove semantic oracle coverage:
that is the purpose of the recorded direct assertion review.

`runner.test.mjs` uses synthetic XML, reviewed child snippets and **SELF-*** IDs
to exercise failures, isolation and integrity. Those tests are runner self-tests,
not application mappings, real media, quality scenes, or extra system passes.
Temporary self-test fixtures are cleaned up; formal test-run logs and application
execution directories are retained separately. `protocol.md` remains the original
unfrozen draft; this runnable slice does not freeze quality data or close the
remaining T-23/T-25/T-26/T-27 work.

`review-binding.test.mjs` modifies only disposable local source copies **before**
a fresh CLI loads them, keeps the copied mapping/review unchanged, and checks
that both oracle and protocol changes fail before any runtime launch. It also
checks mandatory semantic pins and that sealed archive integrity does not depend
on current registry/protocol contents. These are runner regressions, not extra
application-design passes.

### Recorded local verification

[runner-validation-v1.json](records/runner-validation-v1.json) is the artifact
index: exact commands, source/review hashes, every real run's original result
seal, raw logs/reports, failure/fix chronology and private portable archive hash.
The actual parent was `b0bc564a7eaaad2a9b1233e670b3524e9e013301`, not the earlier
reported `7caf954`; accepted T-12 remains `40b959fa`. Neither recording nor
compiling that parent's T-13 development is acceptance of it.

CR-EVAL-RUNNER-001's first formal suite passed 31 checks and its real application
recipe passed eight methods. A subsequent **actual** run with a space-containing
output path failed at the Maven version probe, before application tests started.
CR-EVAL-RUNNER-002 fixed JVM-option quoting and reviewed a strict `flakes`-summary
check informed by the actual Surefire XML dialect. Replaying the new regression
against the preserved V1 parser really failed (`Missing expected exception.`);
the final suite passed **32/32: 14 unchanged foundation + 18 runner checks**.

The corrected real recipe passed **8/8** with the space-containing path, yielding
**2 passed designs and 78 not_run**, not additional coverage from reruns.
The failed directory, original successful directory and corrected directory all
remain separate and externally sealed. Attempted reuse failed with `EEXIST`.
All three extracted archive copies verified, as did the raw TAP/validation hashes.
Only `evals/` changes are intended for local transplantation; no application code,
tests, manifests, root documents, services, data or old eval records were changed.

### Semantic review binding correction

The coordinator's handoff review found that `453b973` snapshotted the current
registry/protocol but did not require their **previously reviewed** hashes. A
schema-valid oracle edit before loading could therefore retain an old review.
CR-EVAL-RUNNER-003 closes that gap with mandatory complete-file pins; the original
registry/protocol and all prior records/runs/archive stay unchanged.

[runner-validation-v2.json](records/runner-validation-v2.json) adds the exact
red/green evidence and a separate correction archive. Against exact `453b973`
with unchanged CR-002, both new semantic-gate assertions actually failed: the
changed sources reached runtime-cache preparation instead of being rejected by
review. No application subprocess ran in those synthetic workspaces. The fixed
targeted suite passed **5/5**, including pre-load edits, omitted semantic pins,
archival independence and existing load/option boundaries.

One new actual offline recipe run passed the same **8 methods / 2 mapped designs /
78 not_run** under CR-003. An actual old sealed run still verified using a current
CLI copy whose live registry and protocol had both changed; this was integrity
verification, not a historical application rerun. No counts are accumulated, and
no previous two-case evidence is retroactively invalidated.

### Multi-file unit extension verification

[runner-validation-v3.json](records/runner-validation-v3.json) records the local
`f9f379e2` baseline, direct reviews, exact source/dependency summaries, commands,
raw evidence, original seals and a new private archive. The corrected final
Node suite passed **40 distinct tests: 14 foundation, 21 runner, five semantic
review/archive checks**. Both recipes reject pre-load unreviewed oracle/protocol
edits; old sealed runs still verify without consulting current semantics.

Two separate final application invocations passed:

| Invocation | Actual selected Java methods | Design results |
|---|---:|---|
| `parsing-extension-r2` | 16 in six classes | UPLOAD-011, JOB-010, BUD-001, BUD-005 passed as unit; 76 not_run |
| `calendar-extension-r2` | 8 in one class | CONF-001, CONF-005 passed as unit; 78 not_run |

R1 also passed, but direct inspection found a self-test registered inside a loop,
producing three executions of one cross-file regression and an inflated **42**
self-test count. R10 moved it to a single sibling test without weakening any
assertion. New reviews preceded a fresh full self-test and both actual recipe
runs; r1's raw TAP, two runs and seals remain intact. There was no failing r1
command, and the repeated self-test executions are not distinct coverage.

All four new run seals and all 2,731 extracted evidence files verified. The
temporary extraction/self-test copies were removed; actual runs and worktree
remain. The original four run seals, eleven inherited record files, two old
archives and two old indexes were also checked unchanged. No download,
production/API/web/dependency change, service operation or publication occurred.

### Current-mainline rebind

[runner-integration-v2.json](records/runner-integration-v2.json) records the
separate mainline execution of the accepted `d8158ea` increment. Its sixteen files
were transplanted byte-for-byte as `1827341`. The only stale recipe input was the
current POM's additional `ReminderSchedulerIT` unit exclusion. Both original
bindings actually rejected that mismatch before Maven, with zero Java tests;
their errors, source copies and external seals remain unchanged.

CR-EVAL-RUNNER-006 and CR-EVAL-PARSING-003 review that difference and preserve all
case/selector/oracle semantics. The new binding was frozen as `935eb73` before
the **40/40** framework self-tests and two actual offline application runs:
calendar **8/8 methods, 2 unit designs, 78 not_run**; separately parsing/budget
**16/16 methods in six classes, 4 unit designs, 76 not_run**. Each result is
`partial`, has its own nonce and original external seal, and is not a combined
six-design or full eighty-design execution.

All 315 tracked source files and the existing JAR/50 dist files remained
unchanged during execution; each application's before/after runtime identities
also matched. No service, database, browser, provider, quality experiment or
publication was involved. Subsequent relevant source or POM changes require a
new review/binding; these results belong to `935eb73`, not a later combination.
