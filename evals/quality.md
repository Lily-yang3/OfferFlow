# Offline quality scoring

The [scorer](quality.mjs) summarizes **supplied observations and separate
annotations**. It does not run an Agent, transcribe audio, call a provider,
create a dataset or freeze the [draft evaluation protocol](protocol.md).
The small [synthetic test vectors](quality.test.mjs) test the scoring tool;
they are not collected quality scenes or model measurements.

## CLI and separation

Use the installed Node runtime (verified commands and results are recorded below).
No dependency install, model, network or application service is involved.

```sh
node --test --test-timeout=15000 --test-reporter=tap evals/quality.test.mjs evals/foundation.test.mjs
node evals/cli.mjs score \
  --manifest /path/to/private-batch/control/quality-manifest.json \
  --runs /path/to/private-batch/control/observations.jsonl \
  --gold /path/to/private-batch/gold/annotations.jsonl \
  --out .cache/quality-score-next
```

The second command requires your actual local files; the paths are placeholders.
Only the evaluator receives `control/` and `gold/`. A future candidate execution
must receive only its authorized `inputs/`, **never** these annotations, the
source test factory or the resulting score report. This tool cannot establish
OS isolation, material consent or a blind test merely from file names.

`--out` must be a new directory with an existing parent. Validation and scoring
finish before it is created. The directory is mode 0700 and `report.json` is
0600; source reference texts and raw model responses are not copied into it.
Existing output is never overwritten. The CLI prints the report path and SHA256:

| Exit | Meaning |
|---|---|
| 0 | All declared metrics and imported resource accounting are available; **scored**, not “quality passed” |
| 2 | Valid inputs but incomplete observations, annotations, identities or resource accounting; the incomplete report is retained |
| 1 | Invalid input/options, stale annotation binding, oversized file or output/I/O error; no success fallback |

`scoreQuality(manifest, observations, gold)` is the pure in-memory scorer.
`scoreQualityFiles({manifestFile, runsFile, goldFile, output})` reads bounded,
immutable byte snapshots, validates them and writes the source-bound report.
The report includes hashes of all three input files and the scorer/CLI/contracts,
runtime, protocol/dataset/variant identities and per-scene output/annotation
bindings. These hashes identify supplied bytes, not proof that their declarations
are true. Raw source files must be retained separately for reproduction.

## Version 1 input contract

All three files use `schema_version: "offerflow-quality/1"`. Unknown fields,
duplicate scene/variant records, unsupported enums, broken references and stale
output annotations fail explicitly. IDs are ASCII aliases beginning with a
letter, up to 80 characters; SHA256 values are lowercase 64-hex strings.
All fields below are required; `null` means explicitly unknown/missing, not zero.

The manifest is one JSON object:

| Field | Shape / meaning |
|---|---|
| `experiment_id` | Alias for this imported experiment |
| `protocol` | `{id, sha256, frozen}`; `frozen` is a supplied boolean, not a freeze performed by this tool |
| `dataset` | `{id, sha256, kind}`; kind is `synthetic_vectors` or `scene_observations` |
| `variants` | One or two `{id, model, config_sha256}` objects, IDs `B0` / `B1`; explicit provider/model/revision identity in `model` |
| `scenes` | One to 40 distinct `{id, input_sha256, source_group, split, modality, metrics}` objects |

`split` is `development` or `test`; it does not prove a held-out split.
`input_sha256` can be null when material is missing. `modality` is
`synthetic_text`, `text`, `audio`, `image` or `multimodal`; only `synthetic_vectors`
uses `synthetic_text`. Metrics are a nonempty subset of `asr`, `review`, `plan`.
The 40-record bound is a tool limit, **not** a collected-scene count.

Observations are JSONL, at most one record per declared scene/variant:

| Field | Shape / meaning |
|---|---|
| `scene_id`, `variant`, `input_sha256` | Must bind the declared scene and its material; non-`not_run` records require a known input hash |
| `condition_sha256` | Hash of the shared comparison conditions, or null; include model/tool/parser versions, material preparation, budget, cache, environment and concurrency in the retained condition artifact |
| `output_sha256` | Hash of the retained output being annotated, required for `success`; otherwise hash or null |
| `status`, `error_code` | `success`, `failed`, `refused`, `timeout`, `cancelled`, `not_run`; non-success executed statuses require an uppercase error code, others require null |
| `provider_attempts` | Total known attempts, including retries, or null; this tool issues none |
| `transcript` | Supplied hypothesis text or null |
| `factual_claim_ids` | Exhaustive reviewed factual-claim catalog for the output, or null; do not infer completeness from a model's self-selected claims |
| `plan` | Null or `{task_count, checks}`; checks are `{id, passed, evidence_sha256}`; `passed` is boolean or null, non-null decisions require a retained deterministic evidence hash |
| `usage` | Null or `{input_tokens, output_tokens, cached_input_tokens, reasoning_tokens, other_tokens}`; each value is a nonnegative integer or null |
| `cost` | Null or `{currency, reserved, settled, pending}`; currency `CNY`, `USD` or `DEMO_CREDIT`; each amount is a nonnegative decimal **string** with up to six places, or null |
| `latency` | Null or `{queue_ms, parse_ms, agent_ms, human_wait_ms, total_ms}`; each is nonnegative milliseconds or null |

A record's model/config identity comes from its declared variant. Changing the
pipeline under one variant without changing its config identity is invalid
experiment bookkeeping, not something the scorer can detect from text.
Use separate experiment manifests for repeated runs; duplicate observations
cannot silently replace a failure or inflate the scene count.

Missing records become explicit `not_run` entries. An explicit `not_run` record
must have zero provider attempts and null condition, output, transcript, claim
catalog, plan, usage, cost and latency. Empty observation/gold files are valid
missing-data inputs; blank JSONL records are not. JSONL parsing follows the
existing [foundation contract](README.md#commands-and-contracts); it does not
detect duplicate JSON object members.

Gold is a separate JSONL file with at most one record per scene:

| Field | Shape / meaning |
|---|---|
| `scene_id`, `input_sha256` | Match the manifest scene/material |
| `annotation_id`, `annotation_version` | Stable annotation/version aliases; no personal annotator details required |
| `provenance` | `synthetic_test_vector` for tool tests; `human` for scene observations; model-generated grades are not accepted |
| `reference_text` | Human reference transcript or null |
| `terms` | Target strings or null; explicit `[]` means no terminology metric applies |
| `key_point_ids` | Reference point IDs or null |
| `plan_criterion_ids` | IDs of required deterministic checks or null |
| `judgments` | Zero to two `{variant, output_sha256, support, coverage}` records, bound to an imported output |

`support` is null or a list of `{claim_id, verdict}` with verdict `supported`,
`contradicted` or `insufficient_evidence`. `coverage` is null or a list of
`{point_id, covered}` with a boolean decision. Both are **supplied human
judgments**, not string matching. Missing labels stay unknown, and every
cataloged claim/point must be annotated before a complete metric is reported.
The scorer does not check whether an omitted claim ought to be in the catalog.
No new human annotations or real media are supplied by this implementation.

Inputs must be regular UTF-8 files, without a BOM, each capped at 2 MiB.
There are at most 80 observations, 80 claim/point
IDs or terms per list, 40 plan checks and 1,000 tasks per plan. Text is capped at
8,000 UTF-16 units before normalization and 2,000 Unicode code points afterwards.
This intentionally bounded profile is for short transcript scoring, not long
recordings; it does not silently truncate or segment text.

## Scoring and denominators

| Metric | Numerator / denominator and limits |
|---|---|
| CER | Levenshtein edits / reference Unicode code points. NFC normalization; remove Unicode `White_Space`; preserve case and punctuation. Not UTF-16 units or grapheme clusters. Values may exceed 1. Empty hypothesis is full deletion and flagged; empty reference is undefined, never a perfect zero. |
| Terms | Sum of matched occurrences / reference occurrences. Exact normalized, non-overlapping occurrences per target; matches are capped by the reference count. Targets are counted independently. Not semantic recognition, word precision or evidence support. |
| Support | Human-supported factual claims / all cataloged factual claims. Contradictions and insufficient evidence are separate non-support labels. Citation existence alone is not support. |
| Coverage | Human-marked covered points / all annotated reference points. No keyword-based semantic inference. |
| Plan | 1 only when all required deterministic checks have supplied passing evidence **and task_count > 0**, otherwise 0; denominator 1 per fully observed applicable plan. Empty plans cannot score 100% for having no conflicts. Missing checks/evidence are incomplete. |

These are scoring rules, not a new business validator. The plan metric only
summarizes the declared checks; it does not execute calendar writes, prove that
all necessary rules were declared or grant confirmation.

Each scene/variant retains its status. Every metric reports all expected records
and counts for `scored`, `incomplete`, `undefined`, `not_run`,
`execution_failed` and `not_applicable`. **Strict micro and macro stay null**
if any applicable record is unscored. Failures/refusals/timeouts are not removed
from the expected population or replaced by invented CER/support values.
Separately named `scored_subset` figures expose only the available subset and
its numerator/denominator; they are not whole-dataset results.

Micro pools numerators/denominators; macro weights each scored applicable scene
equally. A fully empty denominator is undefined, not 100%. The report retains
source-group/split identities for each scene rather than merging their provenance.
Audio-independent synthetic CER vectors do not establish actual ASR quality.

Resource ledgers include **all executed statuses**, both pooled and split by
status. Known subtotals and unknown-record counts are explicit; unknown totals
and latency percentiles stay null, with known-subset percentiles separately
labeled. Reported timeout latency remains the supplied censored observation.
Token categories may overlap and are not added into a fabricated total.
Reserved, settled and pending money remain separate; currencies never combine.
Six-place money sums use integer arithmetic; a missing currency prevents a
known-currency subtotal from masquerading as the full total. No account balance,
provider bill or price estimate is fetched or inferred.

## Baseline comparison and acceptance boundary

B0/B1 comparisons require the same declared scene set and input hashes, the same
model identity, matching **known** condition hashes and a successful observation
on both sides for every scene. Different pipeline config hashes identify the
intended intervention; controlled budget/tool/parser/cache/environment belong
in the shared condition identity. Missing B0, mismatches or failed pairs yield
`not_comparable` and null deltas, not an improvement. The count of matching
scene/condition pairs is diagnostic and does not override a model mismatch.

For aligned inputs, a metric delta is available only if both complete metric
summaries are scored. `delta_b1_minus_b0` is signed; lower CER is better, while
higher support/coverage/term/plan values are better. This is a descriptive
comparison, not statistical significance or proof of a generally better model.
Unknown fees cannot yield a cost-reduction claim.

Every report sets `formal_acceptance: "not_evaluated"` and records **zero**
quality scenes/provider calls executed by this scorer. The existing 90%/80%/15%
targets remain unfrozen. Collected material, human annotation, model outputs,
fee reconciliation and the actual 40-scene evaluation are still separate work.
The historical eight smoke fixtures, 80-design registry and previous results
are not rewritten or counted as model-quality evidence.

## Recorded tool verification

Source `405cef4cb4554a7223677fe71cae5f937768ce4e` was directly self-reviewed
before execution on Node 24.14.0 / macOS arm64. The review corrected the default
UTF-8 decoder's BOM removal to preserve the existing strict JSONL rule and
restricted bounded reads to regular files. This is self-review, not independent
quality annotation or review.

The combined command above passed **11 scorer + 14 affected foundation tests**,
25 total, with zero failures/skips. It covers distinct micro/macro denominators,
Unicode/empty/over-100% CER, repeated terminology, unknown/missing labels and
money, all unsuccessful statuses, empty plans, stale output annotations,
comparison mismatches, private source-bound output and invalid/oversized inputs.
No application, AUTH, provider or original 80-design recipe was executed.

A separate retained CLI check used **one explicitly synthetic vector**, not a
real quality scene. Its actual exits were 0 (scored), 2 (missing observations and
gold), 1 (malformed JSONL), 1 (existing output). The malformed run created no
output; the overwrite attempt left the original report unchanged. All input,
scorer and output hashes and 0700/0600 output modes were checked; temporary unit
fixtures were removed.

Local ignored evidence is in `.cache/verification/quality-scoring-2026-12-07/`:
`review-v1.json`, `unit-v1*`, and `execution-v1/` with separate control/gold,
stdout/stderr, command receipts and both reports. It is not included in a new
clone. The synthetic scored report SHA256 is
`a8a4099012cc3052727c1d19b38e38b2ac7f1a82f6688c659d56910a956576ca`;
the incomplete report SHA256 is
`dd5e3a4ab0e1269cdf65f494ddb999fa53011d3500c08635737b1c34b1ed2426`.
These identify tool verification artifacts, **not real model-quality results**.
