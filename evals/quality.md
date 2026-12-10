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
node --test --test-timeout=15000 --test-reporter=tap evals/quality.test.mjs evals/quality-v2.test.mjs evals/foundation.test.mjs
node --test --test-timeout=15000 --test-reporter=tap evals/quality-synthetic.test.mjs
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
The report includes hashes of all three input files and the scorer/CLI/contracts
(including the long-text and image-binding modules),
runtime, protocol/dataset/variant identities and per-scene output/annotation
bindings. These hashes identify supplied bytes, not proof that their declarations
are true. Raw source files must be retained separately for reproduction.

## Explicit synthetic-reference profile

`offerflow-quality/synthetic-reference-1` is an explicit, separate schema version
for **actual observations evaluated against AI-authored references**. It reuses
the v2 fields, Unicode scorer, binary image binding, deterministic plan/citation
checks, resource ledger and missing-data rules; it is not another scoring engine.
The original v1 `human` and v2 `independent_human` requirements remain unchanged.
Nothing automatically converts old observations, AI references or tool fixtures.

Use this version consistently in the manifest, observations and references.
`dataset.kind` must be `scene_observations`, never `synthetic_vectors`. Actual
provider processing of fictional input is still an actual provider observation.
`B0` and `B1` keep their existing meanings. The separate `LOCAL_ASR` variant is
only for standalone, audio-only recognition observations with `metrics: ["asr"]`;
it cannot be mixed into a B0/B1 comparison or labelled an OfferFlow product run.

Each observation additionally requires `execution`, null for `not_run`, otherwise:

| Field | Required meaning |
|---|---|
| `id` | A unique execution alias, not reused across scenes/variants |
| `kind` | `actual_provider` or `actual_local_asr`; null only for an unsuccessful observation whose kind is unknown |
| `source_sha256`, `receipt_sha256` | Retained execution implementation and actual execution receipt digests |
| `model_revision` | Published/exposed model revision, or null; do not invent a weights version from an OS version |
| `product_integration` | Whether the observation actually used the product path |
| `summary_sha256` | `qualityObservationDigest(observation)`, binding the scored fields and execution metadata |

Set the complete `execution` object with a temporary null `summary_sha256`, then
compute that field with the exported helper. It serializes the v2 observation
fields and execution metadata in fixed field order, omitting only the recursive
`summary_sha256`; nested observation objects retain their supplied key order.
The independent `output_sha256` still identifies the retained original output,
not a cleaned transcript. This detects a stale scoring projection; hashes and
declarations alone do not prove execution. Retain the original receipt and
source/output artifacts for review. Actual local ASR must have zero provider
attempts and `product_integration: false`; actual provider execution cannot have
known-zero attempts. `DEMO_CREDIT` and fixture execution kinds are rejected.

References additionally require `reference_origin`:

| Field | Required meaning |
|---|---|
| `source_sha256` | Retained reference-source digest |
| `text_sha256` | Exact UTF-8 `reference_text` digest, or null when the reference is absent |
| `human_reviewed` | Explicit true/false, or null when unknown; not independent-human provenance |
| `semantic_judgments` | `not_supplied` in this bounded mechanical profile |

`provenance` is `ai_authored_reference` or `ai_authored_tts_input`; the latter
requires audio material. Preserve recognition mistakes and the TTS input's actual
origin. A script is a reference, never proof that ASR ran. Per-output `support`,
`coverage` and semantic `image` judgments must remain null. No string matching,
model self-grading or relabelling creates a complete factual-claim inventory,
semantic support, coverage or independent human judgment.

CER and exact-term counts are mechanically scored when the bound transcript and
reference exist. Plan and citation checks still require their original
deterministic evidence/output/context bindings. Unknown tokens, costs and timing
remain null, so a partially measurable observation can correctly produce an
`incomplete` report. The scorer does not infer a supplier charge of zero from a
local execution. Mark post-hoc term selection as diagnostic, not preregistered or
held-out, and keep the original punctuation/case normalization rules.

The existing CLI accepts this schema without a new sending command. The pure
in-memory API can score already retained source files without copying their full
reference/transcript into a new dataset. Candidate `text-candidate.mjs export`
continues to produce v2 observations with evaluator data excluded. A new
synthetic-reference evaluation must explicitly supply and verify the additional
execution/reference bindings; it must not upgrade `OFFLINE_FIXTURE` to an actual
model run. Neither scoring nor preparation authorizes or sends any request.

### Retained standalone ASR observation

The profile and six new behavior tests were frozen at
`4766c6fcc4bf082a43bc82fc902f5f8621e24481`. Direct author review preceded the
26/26 native Node tests across `quality.test.mjs`, `quality-v2.test.mjs` and
`quality-synthetic.test.mjs`. These are scoring-tool regressions, not 26 model
scenes. A preparation-only path guard initially rejected already-protected
public helpers/build files; that receipt was kept, the guard was corrected, and
no tests or scoring had occurred in that first preparation attempt.

The retained `OF-AUDIO-SYN-001` observation is one real on-device Apple
SpeechTranscriber execution on a separate 55.622-second synthetic TTS WAV.
This scorer only read the existing output and AI-authored input script in place:
zero new recognition/provider calls, no audio/reference/transcript copies, and
no changes to the original 40-scene dataset. The native implementation, receipt,
WAV, exact output and exact script digests are retained with the score.

| Mechanical measure | Observed value |
|---|---|
| CER | 33 edits / 239 normalized reference code points = 13.81%; hypothesis 219 code points |
| Exact diagnostic term occurrences | 10 / 14 = 71.43%, from ten post-hoc selected terms |
| Reference provenance | `ai_authored_tts_input`; `human_reviewed: false`; no semantic judgments |
| Execution identity | `actual_local_asr`, `LOCAL_ASR`, `product_integration: false`; weights revision unknown |

This is not a human listening reference, blind test, product pipeline,
multi-speaker benchmark or acceptance result. The duration is outside the
protocol's 1–5 minute and 15–30 minute strata, and no threshold is applied.
Tokens, costs and product-stage timings are not invented: the overall report is
`incomplete` even though its two mechanical metrics are available.
See [task §61](../task.md#61-显式合成参考评分与独立本地asr观察2026-12-10-utc).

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

## Version 2 additions

Use `schema_version: "offerflow-quality/2"` consistently in all three files.
Version 1 retains its input fields, short-text algorithm, limits and result
semantics; old artifacts are not converted or rewritten. A new run binds the
current sources, including imported modules, even when scoring version 1.
The [v2 test vectors](quality-v2.test.mjs) are synthetic, not a collected dataset.

Version 2 retains the fields above and requires these additions:

| Location | Added fields |
|---|---|
| Scene | `group`, `audio`, `images` |
| Observation | `image`, `citations`, `citation_context_sha256`; all null for `not_run` |
| Gold | `image`; observed data requires provenance `independent_human`, not `human` or a model grade |
| Judgment | `image`, `citation_legality`; explicit null when missing/not applicable |

`metrics` may now also include `image` and `citations`. `group` is one of
`standard_review`, `image_decisive`, `time_preparation`,
`missing_conflicting_recognition`, `injection_isolation`, matching DES-10.1.
Image-decisive scenes must declare image metrics. The manifest still has at most
40 scenes and two variants, not a required or fabricated 40-scene dataset.

`audio` is null or `{sha256, duration_ms, clarity}`. Hash and duration can be
null; known duration is a positive integer in milliseconds, at most 86,400,000.
Clarity is `clear`, `noisy` or `unknown`. Observed ASR requires an audio or
multimodal scene and an original-audio hash; missing audio identity makes its
CER/terms incomplete. The scorer does **not** load or decode audio, verify a
recording's duration, or infer minutes from transcript length.

Observed scenes cannot be `synthetic_text`. Explicit synthetic tool vectors may
use media metadata, but never become real quality scenes. A repeated known
input/audio/image hash or `source_group` across development and test is rejected.
This catches declared leakage, not undeclared slices, participants or provenance.

### Long transcript bounds

Version 2 permits 131,072 raw UTF-16 units and 32,768 normalized Unicode code
points per reference/hypothesis. Normalization is unchanged: NFC, remove Unicode
White_Space, preserve punctuation/case. Terms remain at most 128 normalized code
points, with a 512 raw UTF-16-unit bound. JSON/JSONL files remain capped at 2 MiB.
Exceeding a bound fails explicitly; no truncation or arbitrary chunk alignment.

`quality-text.mjs` computes **exact global unit-cost Levenshtein distance** with
the Myers BigInt recurrence. It uses the shorter side as the bit pattern; the
CER denominator still uses the original reference. Each iteration operates on
at most `P + 1` bits, where `P` is the shorter normalized length, and masks live
state to `P` bits. For longer length `T`, reported word-work units are
`ceil((P + 1) / 64) * (P + T)` (zero for an empty pattern). This is a conservative
width-weighted iteration budget, not an instruction count or a wall-time promise.
The whole batch is rejected **before any CER calculation** if its eligible
comparisons exceed 536,870,912 units; failing or missing observations are not
silently discarded to fit. All individual texts must fit even in unsuccessful
observations.

At most `P` character masks are retained. The upper bound for their numeric
payload is `sum(8 * ceil(k / 64), k = 1..P)`; at 32,768 it is 67,239,936 bytes.
This excludes Map/string/array/object overhead, temporary BigInts and GC:
**it is not a process RSS limit**. At the maximum equal lengths the word-work
bound is 33,619,968 per comparison. Normalization, parsing and annotation
aggregation are separate bounded work, not charged as fictitious edit cells.
No promise is made that every 15–30-minute recording fits this character limit.

The independent [measurement entry](quality-benchmark.mjs) runs two synthetic
maximum-length cases with simple exact oracles: disjoint alphabets (all
substitutions), and one insertion in the middle of the complete reference.

```sh
node evals/quality-benchmark.mjs --out .cache/quality-long-measurement-next
```

Its new-only private directory retains start/source identity, raw child streams
and a report. Two sequential child processes each have a 30-second hard timeout,
1 MiB output bound and `--max-old-space-size=256`. That flag limits V8 old space,
not total RSS. Generation/scoring wall time, process CPU, sampled process peak
RSS and memory snapshots are measured, not estimated from test-suite duration.
There is no warmup or statistical/worst-case-latency claim; neither case is a
real audio transcript. Timeout/crash/incorrect output remains a failed measurement.

### Binary image inputs and human judgments

Each scene's `images` is a list of up to four `{id, sha256, media_type}` objects;
IDs and known hashes are unique in the scene. Hash may be null for missing
material. Supported types are `image/png` and `image/jpeg`. Image metrics require
nonempty declared image material and an `image`/`multimodal` modality, not text.

For file scoring, optionally add `--images /path/to/private-batch/images`.
The real, non-symlink directory contains content-addressed `<sha256>.png` or
`<sha256>.jpg` files, not paths supplied by annotations. Final-file symlinks and
non-regular files are rejected. Limits are 8 MiB per file, 32 MiB for unique
images in the batch, and 16,777,216 pixels. Reads are bounded even if a file grows.
Digests, binary PNG/JPEG envelope, dimensions and declared type must agree.
This is **not a pixel decoder**: PNG CRC/deflate and JPEG entropy are not decoded.
An accepted envelope is not a claim that image content, provenance or labels
are correct; the retained material must still be inspected by the annotator.
An omitted directory or missing declared file gives incomplete image metrics;
malformed bytes, wrong digest/type or other I/O errors fail, with no report.
There is no downloader or text-to-image fallback.

The pure API accepts a fourth argument only for v2: the opaque handle returned
by `bindQualityImages([Uint8Array, ...])` from `quality-images.mjs`.
It verifies/copies actual bytes, privately binds their metadata, rejects duplicate
images and cannot be replaced with a caller-provided `verified: true` object.
`scoreQualityFiles` accepts `imagesDirectory`; raw images are not copied into
reports. `bound_images` records their hashes, sizes, envelope/dimensions and
file locations (null for the in-memory API), not their pixels.

The following catalogs and labels must be exhaustive, independently supplied,
and retained with the original output and annotation evidence:

| Location | Shape |
|---|---|
| Observation `image` | Null or `{entity_ids, relation_ids, answer_ids}`; each catalog has up to 80 unique IDs |
| Gold `image` | Null or `{images, entity_ids, relation_ids, question_ids}`; `images` binds every scene image as `{id, sha256}`; the three ID lists can be null |
| Judgment `image` | Null or `{entities, relations, answers}`; each list can be null |
| `entities` / `relations` | `{output_id, reference_id}` per prediction; null reference means unmatched; non-null reference matches are one-to-one |
| `answers` | `{question_id, answer_id, correct}` per reference question; null answer cannot be correct; question and non-null answer IDs are unique |

Entity/relation scores are micro/macro **F1**: numerator `2 * matched`,
denominator `predictions + reference_items`. Per-scene precision and recall
are separate. Missing labels make the metric incomplete, not an implicit
non-match. Explicitly empty predictions with known nonempty references score
zero; both catalogs empty are not applicable. Question accuracy is independently
human-marked correct answers / all reference questions. Missing answers may be
explicitly marked incorrect; missing judgments remain incomplete. Unmapped output
answers are counted, not silently mapped to favorable references. Empty question
denominators do not yield a perfect score.

### Citation legality, separate from semantic support

Observation `citations` is null or up to 80 unique `{id, reference_sha256}`
records. The hash identifies the retained complete raw reference, including its
resource, location and version; `citation_context_sha256` identifies the retained
permission/validation snapshot or is null.

Judgment `citation_legality` is null or
`{context_sha256, evidence_sha256, checks}`. Each check has `citation_id`,
`reference_sha256`, and four boolean-or-null decisions: `resource_valid`,
`position_valid`, `version_valid`, `permission_valid`. IDs/hashes must match the
observed output, the context must match the observation, and any known decision
requires both context and independent validation-evidence hashes. Raw output,
input and judgment identities retain the same binding as version 1.

All four decisions must be true for a reference to count as legal. The denominator
is **all** cataloged citations. Missing/unknown checks or evidence are incomplete,
and zero references are undefined rather than 100%. Per-rule passed/failed/unknown
counts remain visible. Legality does not imply semantic support; support/coverage
still depend only on separate human labels. These are **imported checks**:
the scorer never calls an owner/permission/resource API or claims it did so.
Declaring `independent_human` and recording digests cannot prove that the declared
human work or validation actually occurred.

### Stratification and repeated runs

Version 2 reports the full population and each declared scene's group, split,
modality, source group, audio-length band and clarity. Length bands are 1–5
minutes, 15–30 minutes, outside those ranges, unknown, and not-audio, based only
on supplied duration metadata. No duration is inferred from CER input length.
An explicit `audio` scene with `audio: null` belongs to `unknown` on both audio
axes, even when it requests only review metrics. Missing metadata does not make
it non-audio. Text/image scenes without audio remain `not_audio`; a `multimodal`
label alone also does not establish audio without ASR metrics or audio metadata.
All five groups, both splits and all supported modality categories are retained;
absent categories have zero records and not-applicable metrics/comparisons.

Each stratum uses the same strict denominators, status counts, per-status
resource ledgers and B0/B1 comparison gates as the whole report. Unsuccessful,
missing and incompletely annotated records are not removed from their stratum.
A comparable local subset does not make the entire experiment comparable.
Different stratification axes overlap; do not sum them as independent scenes.
`independent_scene_records` counts declared unique scenes, not proof of actual
independence or recordings collected. `expected_observation_records` includes
missing scene/variant pairs.

One observation per scene/variant remains the rule; duplicates fail. Repeats
require separate experiment identities and are not pooled by this small scorer.
It does not calculate repeat variance, invent extra independent scenes, freeze
the planned 24/16 split or silently equate zero-cost synthetic vectors with
provider billing.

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

## Recorded version 1 tool verification

Source `405cef4cb4554a7223677fe71cae5f937768ce4e` was directly self-reviewed
before execution on Node 24.14.0 / macOS arm64. The review corrected the default
UTF-8 decoder's BOM removal to preserve the existing strict JSONL rule and
restricted bounded reads to regular files. This is self-review, not independent
quality annotation or review.

The original combined command (without `quality-v2.test.mjs`) passed **11 scorer + 14 affected foundation tests**,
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

## Recorded version 2 tool verification

The extension was frozen at `6bb6431b08a39860e2947f3fd588e196f36513fe`,
directly author-reviewed, and corrected/refrozen at
`d38c9e7ebc27f66a8eeef555d6b217b6272bb115` before execution. Review replaced
an unverified PNG literal with a locally generated, CRC-correct 1x1 RGBA image
and added the asymmetric long-reference CER denominator assertion. The reviewed
verification helper also preserves any pre-existing temporary files rather than
assuming it owns them. This is self-review, not independent review/annotation.

On 2026-12-08 UTC, the combined targeted command passed **33 tests**: 8 new v2,
11 v1 scorer and 14 affected foundation tests, with zero failures, cancellations
or skips. The v2 groups cover an independent DP cross-check of all 1,600 small
Unicode string pairs, cross-boundary global edits, text/work limits, image
matching/missing labels and actual byte binding, separate citation decisions,
stratum populations and unknown ledgers, split/condition gates, and private CLI
output. Framework tests are not executions of the original 80 business designs.

The retained v1 input files were scored without writing them; the full pure
result is exactly equal to the historical v1 report after removing only file
provenance/runtime fields. Its original report digest above remains unchanged.
One additional **synthetic** v2 CLI vector retained actual exits **0 / 2 / 1 / 1**:
scored, missing image bytes, text supplied as an image, and existing output.
The invalid image produced no report; the existing report was unchanged.
All current source/input/report bindings and private output modes were checked.
The local macOS system decoder converted the synthetic PNG to a 1x1 JPEG,
which the image binder also accepted. This is not a real image-question scene
or a claim that the scorer itself decodes arbitrary images.

The two sequential maximum-length measurements used Node 24.14.0 / V8
13.6.233.17-node.41, Darwin 27.0.0 arm64, Apple M4, 10 logical CPUs and 24 GiB
physical memory. There was no core affinity or machine-wide isolation. Each
child had the documented 30-second timeout and 256 MiB V8 old-space cap:

| Synthetic input, reference / hypothesis code points | Exact edits | Normalize + distance, ms | Generation + scoring, ms | CPU user / system, ms | Sampled process peak RSS, KiB |
|---|---:|---:|---:|---:|---:|
| Disjoint alphabets, 32,768 / 32,768 | 32,768 | 215.940 | 225.437 | 221.425 / 41.583 | 262,192 |
| One global middle insertion, 32,767 / 32,768 | 1 | 398.020 | 404.976 | 395.414 / 40.472 | 262,416 |

Both children exited 0 with empty stderr and unchanged sources. The peak RSS
values are approximately **256.047 / 256.266 MiB**, slightly above 256 MiB:
the old-space flag is **not** a total-memory limit. Process CPU includes runtime/GC
work and can exceed wall time. These are single cold observations of specified
synthetic cases, not a distribution, a universal worst case, real ASR quality,
15–30-minute audio execution or an application performance result.

Private local evidence is in `.cache/verification/quality-metrics-2026-12-08/`:
`review-v1.json`, the retained `verify-v1.mjs`, and `execution-v1/` with raw TAP,
separate control/gold/images, CLI streams/receipts, v1 compatibility record and
`long-measurement/` with raw per-child results and input-generation recipes/hashes.
The scorer and resource-measurement execution had no unexpected failure;
expected incomplete/rejected cases remain in the record. A subsequent document
check had a false negative: unanchored section splitting matched a subheading
and cut off the measured table. The checker now anchors level-two headings;
its original stdin source/error and the corrected checker are retained.
No scorer assertion, code or measurement changed or reran for that correction.
These ignored artifacts are not included in a new clone.
The versioned test and benchmark commands above can create new results locally.

No supplier call, real key, application service change, AUTH recipe, previous
accepted experiment, dependency download, push or deployment was performed.
Real materials, independent annotations, model outputs and fee conditions for
the 40-scene evaluation remain separate prerequisites. Tool verification does
not close that evaluation or freeze the 90%/80%/15% targets.

### Audio metadata classification correction

Coordinator review found that an audio-only review scene with no audio metadata
was incorrectly assigned to `not_audio` on both audio axes. The one-line fix
and regression were frozen and author-reviewed at
`0a0ba81d51157533c284110f3d7da33b07e2bc5f`. The new regression failed against
the unchanged `8a160c2` production modules (`audio_length`: 0 unknown scenes,
expected 1), then the affected v1/v2 scorer suites passed **20/20** on the fix.
The regression also retains success/timeout/missing states, review denominators,
unknown costs and comparison populations, while text/image and multimodal
without ASR or audio metadata stay non-audio.

Separate source-bound evidence is retained in
`.cache/verification/quality-audio-metadata-2026-12-08/`. The initial index and
its 54 evidence files remained unchanged. The three long-benchmark source
digests were unchanged, so that measurement was not rerun or relabeled.
