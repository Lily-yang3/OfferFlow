# Offline evaluation foundation

This is a bounded **T-23** implementation against `task.md`, `prd.md` (NF-04,
NF-07, BR-07/08), and `design.md` DES-10. It does not complete T-23 in its entirety,
T-25's application runner, T-26 system verification, or T-24/T-27 model-quality
evaluation. T-31 through T-35 remain conditional enhancements, not prerequisites.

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

The local commit contains only `evals/`; cherry-pick it onto the integration branch
without overwriting concurrent application or root-document work. This slice does
not depend on calendar completion. It is based on the preserved `59a7825` T-01
through T-04 baseline, not a new upstream fetch. The coordinator owns updates to
root task/PRD/design/README and must not mark T-23/T-25/T-26 complete from these counts.
Remaining work includes reviewed application adapters, actual test file/selectors
and source/CR/result mappings at the required evidence levels, authorized and
annotated 40-scene data, real media, input/gold access isolation, scoring and frozen
protocol decisions. Do not retrofit existing test totals into the 80 registry IDs.
