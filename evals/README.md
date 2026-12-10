# Offline evaluation foundation and local runner

This is a bounded **T-23** implementation against `task.md`, `prd.md` (NF-04,
NF-07, BR-07/08), and `design.md` DES-10. It does not complete T-23 in its entirety,
T-25's application runner, T-26 system verification, or T-24/T-27 model-quality
evaluation. A bounded, runnable **T-25** slice is described under
[Local deterministic execution](#local-deterministic-execution); it does not
retroactively turn the foundation checks into application results.
T-31 through T-35 remain conditional enhancements, not prerequisites.

The separate [business API performance baseline](performance.md) provides bounded
local synthetic load measurement and its actual results; it is not an 80-design
or model-quality run.

The [offline quality scorer](quality.md) adds `score` for supplied observations
and evaluator-only annotations. It does not run providers or supply missing
candidate outputs/judgments, and reports missing records/labels/costs explicitly.
Its versioned v2 profile adds bounded long Unicode CER, binary-bound image
catalogs with independent human judgments, imported citation-legality checks
and group/split/modality/source/audio strata. Version 1 remains supported.
The separate [synthetic-reference profile](quality.md#explicit-synthetic-reference-profile)
accepts explicitly AI-authored references for mechanical scoring of bound actual
observations; it does not change v1/v2 human provenance or invent semantic labels.
The [bounded long-text measurement command](quality.md#long-transcript-bounds)
measures the scorer itself, not real recording quality or application capacity.

The separate [OfferFlow-Synthetic v0.1](datasets/offerflow-synthetic-v0.1/README.md)
provides 40 AI-authored, human-unreviewed fictional Chinese scenarios, including
eight original PNG diagrams. Candidate inputs and AI references are separated.
Its preparation adapter keeps every observation `not_run`; preparation is not
model-quality evidence.

## Current synthetic-only, local delivery

The current user-selected scope is synthetic data and a local-only demonstration.
Real personal material, independent human annotation and public deployment are
not prerequisites for that bounded delivery. This does **not** change quality
v1/v2 provenance: AI-authored references must not be relabelled
`independent_human`, and missing semantic judgments remain missing.

The separately approved post-repair product retest used **synthetic input +
an actual provider**, not a `synthetic_vectors` scorer fixture. It made one real
request: the model decision passed structure validation, then supplied an asset
UUID where the evidence-detail tool required a fragment UUID. The strict
`INVALID_CITATION` failure ended the run. There was no report or draft, no semantic
quality score, and the 300000 micro-CNY reservation remains UNKNOWN, not a billed
charge. The remaining seven request slots were not used; the batch is closed.
See [task §58](../task.md#58-修复后真实文字产品复测2026-12-10-utc).

The subsequent ID-contract clarification has only targeted offline/loopback
evidence. The new persistent local demo uses deterministic Java DEMO responses
and `DEMO_CREDIT`; its cited report/draft is not a successful rerun of that real
provider or a model-quality observation. The accepted 60 non-AUTH design result
remains pinned to its original source, not rerun by this slice.

Another separately approved run then used the seven newly permitted requests.
All model decisions passed structure validation, but all 14 literal
`search_evidence` calls returned zero matches; the run ended `BUDGET_EXCEEDED`
with no report or draft. The two recent runs together used eight requests and
retain 2400000 micro-CNY UNKNOWN, not a billed charge or permission to send again.
Completed tool history was present. A subsequent local-only repair makes literal
matching, bounded empty-query browsing and tool argument/parent bindings explicit;
it has not been rerun against the provider. See
[task §60](../task.md#60-七次文字复测与空检索合同修复2026-12-10-utc).

The 40-scene set remains 32 text and eight PNG inputs, with zero audio inputs.
A separate locally synthesized `offerflow-synthetic-audio-v0.1` TTS sample is
55.622 seconds, mono16kHz/16-bit. Installed Apple SpeechTranscriber recognized it
once on-device; the existing unmodified observation was scored, not transcribed
again. It remains outside that dataset and outside the OfferFlow product path.
Against the AI-authored TTS input, CER is **33/239 (13.81%)**, preserving case and
punctuation. Ten post-hoc diagnostic terms yield **10/14 (71.43%)** exact
occurrence matches; this is not semantic coverage or a preregistered blind test.
The reference has `human_reviewed: false`, the model weights revision is unknown,
and missing tokens/costs/product accounting stay null. Overall scoring remains
`incomplete`, with no formal acceptance. No audio or full reference/transcript
is copied here; a TTS script is not an ASR result.
See [task §61](../task.md#61-显式合成参考评分与独立本地asr观察2026-12-10-utc).
The 32-text paid batch is still unapproved/unexecuted. No 32/40 pass rate or
semantic score is inferred from these failures, standalone ASR or the local demo.

A different, newly synthesized 19.831-second recording has now completed one
actual OfferFlow upload → verification → independent Worker/on-device ASR →
persisted parse → evidence import → browser observation. Its one 82-character
segment retains recognition errors; it is neither DEMO output nor a second run
of the 55.622-second sample. The first preparation attempt exposed missing Worker
wiring before any recognition; after repair the same new audio was used once.
The product observation is not fed into the standalone-ASR scoring profile or
counted in the 40-scene dataset. No semantic/quality pass is inferred.
See [task §62](../task.md#62-默认关闭的本机asr产品接入).

## Controlled text candidate adapter

`text-candidate.mjs` is a separate **default-off B1 product API adapter**, not a
provider client. It imports the 32 text inputs (19 development, 13 test), never
loads `gold/`, and keeps evaluator group/split metadata out of the model payload.
There are no audio inputs; the eight image scenarios are excluded. The existing
OF013 PNG is used only as a **local DEMO/manual evidence carrier**: its bytes are
not sent to REVIEW, and its diagram is not candidate input or image-quality data.
Manual source text, including misspellings, missing facts, contradictory constraints
and injection examples, is preserved rather than rewritten into expected answers.

```sh
node evals/text-candidate.mjs
node evals/text-candidate.mjs prepare .cache/new-text-batch
node evals/text-candidate.mjs dry-run .cache/new-text-batch
node evals/text-candidate.mjs export .cache/new-text-batch .cache/new-text-observations
```

These commands read no login/provider credentials and make no HTTP requests.
Preparation requires a new private directory with an existing parent. Export
requires another new directory, preserves every scene, and produces the existing
`offerflow-quality/2` manifest/observations shape plus an evidence index. Unexecuted
scenes remain `not_run`; absent tokens, actual HTTP counts, latency and independent
semantic judgments remain `null`. `gold.jsonl` is empty: no artificial human labels
or quality-pass claim is produced. Usage `calls` counts **reservations**, not proven
HTTP transmissions. Exported CNY amounts are the application's durable ledger,
not the supplier invoice; UNKNOWN remains pending.
Synthetic-reference scoring is a separate explicit evaluator step with additional
source/receipt/output/reference bindings; export does not relabel fixture runs or
send evaluator annotations to the candidate.

**Supported mapping (23 scenes):** OF001–012, OF022–024, OF027–031, OF033, OF035–036.
Sources become real uploaded/verified assets, DEMO imports and manual revisions.
Every logical segment is bound to the real fragment/revision and its UTF-16 span
in the manual text, **not an original-image location**. OF031 retains two separate
sources and its resume snapshot; logical `v1` labels are not invented native
revision numbers. Calendar events/windows are created through the production API.
Task duration, earliest start, deadline and indivisibility remain explicit source
and task-note constraints because the task API has no native timing fields.
Draft creation requires one unambiguous actual proposal consistent with those
constraints; it never chooses among multiple proposals, repairs model output,
confirms a draft or submits tasks/events.

| Blocked scenes | Concrete mapping gap |
|---|---|
| OF021, OF025 | One draft proposal supplies the same duration/deadline to every recommendation; the inputs have two different task parameter sets. |
| OF026 | No native pending/requested fixed-event state; a conflicting request must not be silently scheduled, cancelled or discarded. |
| OF032 | No typed version-4 appointment/history fixture for the narrated unconfirmed reschedule. |
| OF034 | Agent selection requires one current revision per asset; old/new DOC7 revisions cannot be replaced by unrelated assets. |
| OF037, OF040 | This adapter does not provision the additional foreign-owner resource/denial fixtures. A textual refusal would not prove those actual ownership conditions. |
| OF038 | Stale-tab identity switching is outside this single-owner adapter and does not unlock AUTH verification. |
| OF039 | The input expressly prohibits provider calls/data egress; a batch permission must not silently overwrite it. |

The fixed fictional clock stays `2026-12-14T01:00:00Z`, `Asia/Shanghai`; it is not
the machine clock. Time scenes additionally stop before a new run if the real
client/server clock has reached that reference time, rather than shifting dates
to obtain feasible slots. An infeasible/contradictory input is not automatically
corrected. Injection examples grant no network, filesystem or cross-owner tool.

**Future execution is not approved by this implementation.** Only after separate
batch approval and an owned isolated API/Worker deployment may an operator use:

```sh
node evals/text-candidate.mjs execute BATCH PRIVATE_RUNTIME_JSON PRIVATE_APPROVAL_JSON
node evals/text-candidate.mjs observe BATCH PRIVATE_RUNTIME_JSON PRIVATE_APPROVAL_JSON
```

The runtime record is `offerflow-text-runtime/1`: `base_url` (literal loopback,
not the protected demo ports), `source_sha256`, `product_artifact_sha256`,
`launch_proof_sha256`, `execution_kind` (`MODEL_EXPERIMENT` or `OFFLINE_FIXTURE`),
the complete non-secret Java DMX REVIEW `policy`, and
`accounts` keyed by selected scene ID. The operator's reviewed launch proof binds
the actual owned API/Worker processes, frozen source/artifacts and configuration;
the adapter does not infer a process/JAR identity from a health response. Account
entries contain only `owner_id`, `username`, `password_env`; the latter must be
`OFFERFLOW_TEXT_PASSWORD_OFnnn`. These are **fresh synthetic application accounts**,
not the DMX Key or existing demo credentials. Each selected scene needs a distinct
owner with an empty fixture calendar/task baseline. No user-provisioning or shared
database-reset API is introduced.

The separate `offerflow-text-approval/1` record contains `batch_id`,
`batch_sha256`, `runtime_sha256`, `adapter_sha256`, `scene_ids`, `maximum_runs`,
`maximum_model_requests`, `maximum_cny_micros`, `execute_one_run_per_scene` and
`authorization_reference`. Only supported scenes can be selected. The envelope
is one run/eight requests per scene, 300000 micro-CNY per request, at most
80000000 micro-CNY per batch. This is admission arithmetic, **not settlement**:
the existing application owns all reservations, limits, UNKNOWN and reconciliation.
The adapter recomputes the original Java policy fingerprint, checks the live
capability/consent before creation, and cannot upgrade an old consent.

All records are exclusive-created and bound to unchanged input/adapter/runtime
bytes. Writes have durable intent + idempotency key before their first HTTP send.
A missing receipt is not replay permission. A lost run-creation response can only
be recovered by reading the unique run under its dedicated application/interview;
the adapter never repeats that POST, retries/resumes a run, clears a budget or
creates another run for the same scene. Recovered reads explicitly retain an
unconfirmed creation receipt and cannot create a draft. A crash lock is retained for operator
inspection, not automatically broken. `observe` performs only application reads
(apart from login), works with the provider disabled, and cannot create a draft. Subsequent snapshots and exports
do not overwrite earlier failures. Non-completed CLI execution returns exit 2.
The launch owner must still stop/clean up its isolated runtime at the approved
batch boundary; this adapter never controls unrelated processes or demo services.

Focused checks are `node --test evals/text-candidate.test.mjs` and the explicitly
selected `TextCandidateAdapterIT` using existing local MySQL/S3/inspector resources.
The latter uses real upload/evidence/product APIs and an in-process production
Worker with **test-only loopback model transport**, not supplier calls, Rabbit
delivery, browser verification or model-quality evidence. Its fixture permission
is not an operative billing approval. This slice does not run the future 32-case
paid batch or the separate frozen-candidate 60 non-AUTH design verification.
The subsequent unified acceptance is recorded [below](#unified-frozen-candidate-non-auth-acceptance);
it does not convert these adapter fixtures into paid model-quality results.
Fixture exports explicitly identify `loopback-fixture/qwen-plus-contract`, not a
measured qwen-plus model; the classification does not bypass any admission or fee
gate. A launch-proof review, not the label alone, establishes the actual transport.

The local slice was exercised at `163946c7f98e9531b6ebaf629068de5dfc126ade`:
five Node cases and one native API/MySQL/S3/Worker case passed. The native case
used six synthetic loopback replies, not a supplier run, and retained its UNKNOWN
reservations after observation and re-entry without creating another run/draft.
Earlier native compile and login-bootstrap failures, their fixes, commands and
raw receipts are preserved in
`.cache/verification/text-candidate-adapter-2026-12-10/`; see [task §56](../task.md#56-文字候选产品适配器默认不发送2026-12-10-utc).
This is not 23 or 32 executed model-quality scenarios or the later 60-design check.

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

The initial slice provided two explicit, reviewed, **offline, unit-only** recipes.
The default `calendar-rules-unit` remains compatible with its v1 mapping and CLI;
`parsing-budget-unit` uses a bounded multi-file v2 mapping. The current bounded
non-authentication extension adds eleven fixed recipes, including actual local
HTTP/MySQL/RabbitMQ/S3/Worker integration, as described below. Each runs Maven/Surefire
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
real DB/HTTP/browser and the remaining system mappings were outside that historical
unit-extension batch; the separately recorded non-authentication batches below
do not retroactively strengthen it.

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
adapter (the current bindings reference the immutable `*-non-auth-r13.json`
and `non-auth-review-r13.json` review records):

```sh
node --test --test-reporter=tap evals/foundation.test.mjs evals/runner.test.mjs evals/review-binding.test.mjs evals/integration-runner.test.mjs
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
`--recipe` accepts only the thirteen IDs declared in reviewed local code. A mapping
cannot choose another recipe, add methods, alias a class to a different file or
upgrade the recipe's frozen capabilities. V1 mappings retain their single
case-level `test_file`; v2 requires that field on each exact selector. V3 is a
bundle of fixed recipe mappings, not an execution language.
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
and an independent cache. It runs `test`, never an unrestricted `verify`.
Unit recipes do not start services. Integration recipes explicitly select their
reviewed `*IT` methods and provision only the owned local resources listed below.
Fixture/answer/material text never becomes a command,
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
archive verification. Parameterized and repeated tests additionally require the
complete exact set of raw Surefire names, with each argument/repetition bound to
reviewed code. A single passing instance cannot stand in for the whole method.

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
declares its actual capabilities; all currently declare `browser: none`.
Only BUD-007/008 explicitly admit their required unit assertions inside the real
Agent integration recipe. That exception does not promote arbitrary integration
evidence into unrelated unit or browser coverage.

Each result preserves all 80 design IDs with `passed`, `failed`, `error`,
`skipped` or `not_run`, explicit reasons and every required selector's outcome.
Unmapped/insufficient evidence stays in the denominator. Successful execution of
this partial mapping emits `outcome: partial` and exit 0, **not full-suite success**.
Any mapped execution/evidence failure exits nonzero. Repeated runs remain separate;
their counts must never be summed into new design coverage.
If an entire raw report is rejected, `reported_application_tests: 0` means no
test entries were admitted, not that no Java method ran. Preserve and inspect
the raw XML and process result rather than hiding partial execution.

### Fixed non-authentication recipes

The additional `non-auth-mappings.v3.json` bundle covers 49 designs; the two
compatible mappings above cover six. The assigned scope is exactly 56 IDs:
11 with a unit minimum and 45 with an integration minimum. The other 24 are
outside this work: all twenty AUTH IDs, browser JOB-011/CONF-009/DEL-004, and
DEL-009. Neither their registry state nor their historical results are changed.
Of the assigned designs, **JOB-009 remains `not_run`**: its explicit frontend
rendering oracle is not satisfied by durable restart and HTTP projections.
Its backend selectors remain regression evidence, not a complete design mapping;
the mainline owns the missing DOM evidence alongside its JOB-011 browser flow.
A minimum evidence level does not remove any clause of the oracle.

| Recipe | Mapped designs | Actual evidence |
|---|---|---|
| `calendar-rules-unit` | CONF-001/005 | Eight selected calendar-rule methods |
| `parsing-budget-unit` | UPLOAD-011, JOB-010, BUD-001/005 | Supplied chunks, service/handler rules and mocked persistence |
| `planning-rules-unit` | CONF-002/003/006 | All overlap shapes and invalid/absent candidate inputs; mocked calendar persistence |
| `calendar-http-integration` | CONF-004/007/010/011 | Actual HTTP/MySQL, all eight race repetitions and idempotent replay |
| `plans-http-integration` | CONF-008/012/013/014/015/016 | HTTP/MySQL confirmation bindings, transactions, locks and replay |
| `jobs-database-integration` | JOB-001/012 | MySQL outbox/idempotency and stale reminder delivery |
| `jobs-rabbit-integration` | JOB-002/003/004/005/006/007 | MySQL/RabbitMQ, separate worker probes and real broker restart; HTTP state is only partial JOB-009 evidence |
| `parsing-ledger-integration` | JOB-008, BUD-002/003/004/006/010 | MySQL ledger, actual storage outage, pre-provider counters and ordinary HTTP |
| `agent-contract-integration` | UPLOAD-012, DEL-007, BUD-007/008 | HTTP/MySQL, durable limits, explicit post-WAIT resume and immutable history |
| `agent-worker-integration` | BUD-009 | Real RabbitMQ/MySQL and a separate production Worker JVM |
| `physical-upload-integration` | UPLOAD-001 through UPLOAD-010 | Actual HTTP/S3 bytes, media probes, inspector failure and production Worker |
| `physical-deletion-integration` | DEL-001/003/005/006/008/010 | Actual S3 cleanup/barriers, queued and late messages, restart and HTTP access |
| `deletion-publication-integration` | DEL-002 | Physical/redelivery guards plus all four proposal-publication rejection parameters, including deletion after computation and before commit |

V3 reviews pin the full current server compilation closure, including POM,
settings, wrapper properties, sources, resources and test helpers. These pins
prevent unnoticed source substitution; they do not mean unselected tests were
executed. Every per-ID record still identifies the actual required selectors
and complete oracle assertion review.

Use `local-integration-config.example.json` as the shape of a private
`offerflow-local-config/2` config. Set its explicit installed Docker executable,
existing local Docker config directory and Unix-socket context; no endpoint,
image tag, arbitrary environment or command can be supplied. The v1 config
remains sufficient for all three unit recipes.

```sh
node evals/cli.mjs run --config evals/local-config.example.json \
  --recipe planning-rules-unit --out .cache/eval-runs/planning-next
node evals/cli.mjs run --config .cache/eval-local-integration.json \
  --recipe jobs-database-integration --out .cache/eval-runs/jobs-next
```

Integration needs the exact already-installed images in `local-resources.mjs`
and the existing offline JDBC dependency. Missing prerequisites fail visibly:
there is no pull, install, wrapper download or shared-service fallback. Each
run creates its own UUID-derived schema, bucket, routes, network and labelled
volumes, ephemeral credentials and explicitly fixed loopback ports. Shared
33077/56777/9007 and 8101/4187/8087 ports are ineligible. A normal isolated
bridge permits host access; this is **not** an outbound-network sandbox.
Media inspectors separately use the production `--network none` and resource
limits. Only the fresh disposable MySQL receives the observation privileges
needed for real lock assertions.

Before provisioning and cleanup, bind the named Unix endpoint, daemon identity,
Docker executable and installed image IDs/layers. Cleanup follows the test
process, including setup or test failure. It checks full IDs, nonce ownership
and pinned images before removing only owned containers, then owned volumes
and the empty network. Unknown process termination, changed runtime identity or
unexpected ownership retains resources and rejects passing admission.
Daemon commands use the initially verified explicit Unix `--host`, not a mutable
context alias. Application and Worker children receive a run-private Docker
context for that same endpoint, with its metadata bound before/after; the shared
context store is not modified. Cleanup also requires every created substrate's
full-ID receipt in that daemon's inventory before any removal.
Readiness, resource commands, raw receipts, before/after inputs and cleanup
outcome are sealed; no Docker `exec` client is used as a command-lifetime proxy.

All provider outputs are explicitly synthetic and `DEMO_CREDIT` is not a real
price or payment permission. Generated media exercises deterministic boundaries,
not ASR/OCR quality or licensed real-scene acceptance. BUD-008 separately records
the actual WAITING_INPUT-to-queued window without changing activity/usage; the
injected 179999-to-180000 limit case and completed-analysis human wait retain
their narrower meanings. A missing required source is not silently discarded:
UPLOAD-012 also requires the explicit user scope-reduction resume, a new input
snapshot/execution, preserved old history and visible final omissions.

### V17 current-source impact binding

The historical 75e index and the mappings above retain their original identities.
`records/mainline-v17-impact-v1.json` reviews production paths, test oracles,
selectors and runtime dependencies for all 60 non-AUTH designs in 17 groups.
Only eight affected Java recipes and JOB-011/DEL-004 browser scenarios were
executed again on `78a2335`; the product server/web/scripts trees are those of
`cdb372c`. DEL-009 uses a separate real V17 managed restore, not its older V16
result. The coordinator directly accepted these bounded results; the final
packet remains subject to complete archive review.

`records/mainline-v17-validation-v1.json` distinguishes **41 current executions,
19 original-identity historical rebindings and 20 unadmitted AUTH designs**.
The eight recipe runs contain 84 raw JUnit instances (16 unit, 68 integration)
and cover 38 designs, not one full-80 run. The two browser scenarios contribute
14 case assertions plus two global guards. The V17 restore's 27 assertions
already include its 14 browser assertions. Fee-specific 27 unit, 115 component,
four pipeline and two journal instances are separate populations.

The new bounded mappings are explicit inputs, not replacements for the default
historical mapping. Use new output directories and a review matching the actual
source and dependencies; never overwrite the sealed runs:

```sh
node evals/cli.mjs run --config .cache/eval-local-integration.json \
  --mapping evals/non-auth-mappings.v4.json --recipe plans-http-integration \
  --out .cache/eval-runs/v17-plans-next
node evals/cli.mjs run --config evals/local-config.example.json \
  --mapping evals/parsing-mappings.v3.json --recipe parsing-budget-unit \
  --out .cache/eval-runs/v17-parsing-next
```

The first unit wrapper incorrectly treated `runFiles()`'s compact receipt as
the persisted result, after the 16 tests and sealed result had succeeded.
Its false wrapper record remains unchanged; an append-only reconciliation
admits the original XML and seal without rerunning the application. Neither
this reporting correction nor the read-only archive-helper corrections count
as product tests. The canonical registry, 62 earlier control records and old
seals remain unchanged. JOB-009 keeps its generic cleanup/checkpoint scope;
no new authentication, model-quality or release acceptance is implied.
See `task.md` section 40 for raw failures, recovery accounting and packet hashes.

### Historical designs executed on the later product source

[`records/historical-non-auth-validation-v1.json`](records/historical-non-auth-validation-v1.json)
adds actual execution of the **19 previously historical designs**, without
rewriting the V17 index or the 80-design registry. Execution source `86aeeb8`
uses the unchanged product server/web/scripts trees of `d15d436`.
Five existing Java recipes cover 17 designs with 39 raw instances
(18 unit, 21 integration); CONF-009 and JOB-009 add two real Chrome scenarios
with their original 13 + 4 assertions and two shared browser checks.
The coordinator directly accepted this bounded execution; final index sealing
is separate.

At that historical handoff, the **older 41** remained results for product
`cdb372c`, not `d15d436`. All three product trees differed between those sources.
They were not rerun in that batch, so it did not establish a current 60-design
pass. The later unified execution below has its own source and original results;
it does not rewrite either historical batch. The 20 restricted AUTH designs
remain unadmitted.

CONF-009 observed real stale-version 409s and preserved drafts. Its paused
older calendar GET was **cancelled by the client with `net::ERR_ABORTED`**,
not delivered later and ignored. One pre-login 401 and two expected 409s
remain in the receipts; zero external browser requests and JavaScript
exceptions do not mean an error-free network trace.
JOB-009 is the real generic cleanup/purge Job, **not** a multi-stage Agent:
four raw SQL/HTTP/DOM checkpoints retain the first result and attempt while
the second stage recovers at attempt 2. The matched structured failure is
`CannotAcquireLockException`; the injected SQL message is in the recorded
stdin, not asserted to appear in application logs. Login, simulated parsing
and deletion are fixtures, not extra design or model-quality passes.

The new private evidence root is
`.cache/verification/remaining-19-2026-12-08/`. Its five native run directories
retain original commands, Surefire XML and seals; `browser-run-v2/` contains
the real network/body hashes, four SQL checkpoints, five 320/390/1280 PNGs,
process exits and owned-only cleanup. The failed `browser-run-v1/` stopped
before creating any service because the new helper's UTC environment changed
the existing status reader's `ps` time formatting. Only that helper environment
was fixed, frozen and reviewed again; the old reader and identity assertions
were not changed. The earlier stale-build-manifest rejection is also retained.
The existing demonstration, old evidence, supplier restrictions and all quality
dataset labels remain unchanged. See `task.md` section 50 for commands and limits.

### Unified frozen-candidate non-AUTH acceptance

After acceptance of the Decision repair and text adapter, all **60 non-AUTH
designs were actually executed and passed** at
`be2b952ff88559d35b5026ecbf94c297d3221927`. Its `server`, `web`, `scripts` and `api`
trees equal accepted product `3e8d15da08def75c7731078981b013bff32a519b`.
This is a new bounded acceptance run, not the old 41+19 results rebound to a
new revision. Direct self-review preceded the frozen execution. The coordinator
subsequently directly reviewed and accepted handoff `97d845b`; that acceptance
does not convert the execution's self-review into independent review or expand
its scope. The original source identities and sealed evidence remain unchanged.

The explicit mappings are `final-60-calendar-mappings.v1.json`,
`final-60-parsing-mappings.v1.json` and `final-60-non-auth-mappings.v1.json`,
with their corresponding records under `records/final-60-*-review-v1.json`.
Original case oracles, required selector assertions and the AUTH restriction
were preserved. Thirteen Java recipes cover 55 designs with **123 raw JUnit
instances: 34 unit and 89 integration**. Real DB/HTTP, independent Worker/Rabbit,
storage and media-isolation evidence remains in the selected native recipes.
Each native result still reports `partial` for the whole 80-design registry;
that is not a failed execution, and unselected cases are not manufactured passes.

Real Chrome contributes four designs: JOB-011/DEL-004 have 14 case assertions
plus two global guards; CONF-009/JOB-009 have 17 plus two global guards.
CONF-009's held older read was cancelled with `net::ERR_ABORTED`, not delivered
late. Expected 401/409 and injected failures remain in the trace. JOB-009 remains
the generic cleanup/purge job with four SQL/HTTP/DOM checkpoints, not a
multi-stage Agent. DEL-009's real managed restore contributes the final design:
**27 total assertions already include 14 browser assertions**, not 41.
The successful browser/restore evidence contains 29 new layout screenshots.
Designs, native instances, assertions and screenshots are different populations.

The new JAR SHA256 is
`e470f4c5274f158fb1d1016887b57effbcb8553f35c3a8402159331da6109f86`;
the package proof binds 468 production classes at Java 25/class major 69,
136 packaged libraries and 35 dist files. The existing demonstration's package,
six shared containers and 4218/8088 services were not replaced. All successful
and failed controllers removed only their own temporary runtime resources.

Evidence is private under `.cache/verification/final-60-2026-12-10/`.
`verification-v1.json` (SHA256
`7b4a4cfb115df22eb7e2a98494b00218ad31080ea6b5d36e6b036ce9efb2a62d`)
indexes the 17 groups and all 80 statuses, verifies the 13 original native
seals and confirms 7,215 older protected files unchanged. `execution-freeze.json`,
`build-v1/package-proof.json`, native run directories, both browser directories
and `managed-v3/` retain the actual source, commands, streams and cleanup.
The initial public-`.env.example` preparation rejection, `managed-v1`'s missing
owned-stage profile import and `managed-v2`'s obsolete submitted-plan label
remain failures. Only local verification controls were corrected and reviewed;
no product code or oracle was weakened. See [task §57](../task.md#57-统一冻结候选的60项非auth验收2026-12-10-utc)
for the exact execution populations and retained limits.

This batch did not read real provider credentials, send supplier requests,
create billing approvals, download dependencies, run AUTH20, replace the demo,
or publish anything. Loopback protocol responses are not model-quality or
settlement evidence. The two previous real-call ledgers remain closed with their
original failures and UNKNOWN reservations. A second real product run, the
32-text paid batch, full-80 acceptance, real ASR/OCR and release remain separate.

### Artifact layout and trust boundary

Each native recipe run contains `started.json`, source/config/mapping/review bytes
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

### Non-authentication extension verification

[non-auth-validation-v1.json](records/non-auth-validation-v1.json) records every
assigned ID, its complete oracle, actual raw invocation/arguments, source and
review pins, original seal, raw report and cleanup. The local carrier
`014350d6` preserves the old history and exactly the `844a516a` baseline tree;
only the later implementation/results increments are portable.

The final framework suite passed **53 distinct checks**, including the unchanged
14 foundation tests. Two actual synthetic red/green regressions demonstrate
Docker target-change refusal and the narrower post-image-check alias race.
No real Docker alias was changed; neither regression is application coverage. These
separate application batches supply **55 complete-oracle design results**, not
one combined 56/80 execution:

| Selected batch suffix | Actual Java invocations | Designs admitted in the final matrix |
|---|---:|---:|
| `calendar-unit-r13` | 8 | 2 |
| `parsing-unit-r10` | 16 | 4 |
| `planning-r10` | 10 | 3 |
| `calendar-http-r4` | 10 | 4 |
| `plans-http-r3` | 24 | 6 |
| `jobs-database-r11` | 3 | 2 |
| `jobs-rabbit-r6` | 8 | 6 |
| `parsing-ledger-r5` | 7 | 6 |
| `agent-contract-r9` | 12 | 4 |
| `agent-worker-r6` | 1 | 1 |
| `physical-upload-r9` | 10 | 10 |
| `physical-deletion-r10` | 8 | 6 |
| `deletion-publication-r13` | 6 | 1 |

JOB-009 remains `not_run` pending the mainline-owned rendering evidence.
The historical Rabbit r6 result originally declared seven designs passed; its
unchanged bytes/seal are retained, but its JOB-009 declaration is explicitly
withheld from this final matrix. Likewise, Agent r5 is not used to claim the
post-WAIT scope-reduction branch that only r9 actually exercised.
Physical-deletion r10 is not retroactively called a complete DEL-002 pass:
the narrow r13 recipe actually computes a proposal, deletes its source, then
submits it to the real commit path and requires STALE/EXPIRED with no publication.
Its other parameter instances and two physical/redelivery guards also passed.

Every earlier failed setup/fixture run is retained with zero design admission.
The old RGB 42-million-pixel fixture was rejected as `CORRUPT_MEDIA`; a different
grayscale fixture reaches the exact pixel-limit policy. This is not a same-input
product red/green. Audio size-plus-one is rejected by DTO validation with
HTTP 400 `VALIDATION_FAILED`, not the per-kind HTTP 413 used for image/PDF.
The deletion r9 failure was owned test-row cleanup, not silently accepted
deletion success. No production source, original registry/protocol/legacy
content, dependency or previous sealed evidence was changed.
