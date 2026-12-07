import { constants } from 'node:fs'
import { mkdir, open, readFile, writeFile } from 'node:fs/promises'
import { join, resolve } from 'node:path'
import { ContractError, location, parseJsonl, sha256 } from './contracts.mjs'

export const QUALITY_VERSION = 'offerflow-quality/1'
const metrics = ['cer', 'terms', 'support', 'coverage', 'plan']
const statuses = ['success', 'failed', 'refused', 'timeout', 'cancelled', 'not_run']
const tokenFields = ['input_tokens', 'output_tokens', 'cached_input_tokens', 'reasoning_tokens', 'other_tokens']
const timeFields = ['queue_ms', 'parse_ms', 'agent_ms', 'human_wait_ms', 'total_ms']
const moneyFields = ['reserved', 'settled', 'pending']
const check = (condition, field, reason) => {
  if (!condition) throw new ContractError(location('<quality>', 1, field), reason)
}
const object = (value, fields, at) => {
  check(value !== null && typeof value === 'object' && !Array.isArray(value), at, 'expected object')
  check(Object.keys(value).length === fields.length && fields.every(key => Object.hasOwn(value, key)), at, 'missing or unsupported field')
}
const list = (value, at, max, min = 0) => check(Array.isArray(value) && value.length >= min && value.length <= max, at, 'invalid list size')
const choice = (value, options, at) => check(options.includes(value), at, 'unsupported value')
const integer = (value, at, max = 1e12) => check(Number.isSafeInteger(value) && value >= 0 && value <= max, at, 'expected bounded nonnegative integer')
const alias = (value, at) => check(typeof value === 'string' && /^[A-Za-z][A-Za-z0-9_-]{0,79}$/.test(value), at, 'expected ASCII identifier')
const hash = (value, at) => check(typeof value === 'string' && /^[a-f0-9]{64}$/.test(value), at, 'expected SHA256')
const nullable = (value, validate, at) => { if (value !== null) validate(value, at) }
const unique = (values, at) => check(new Set(values).size === values.length, at, 'duplicate identifier')
const ids = (value, at, max = 80) => {
  list(value, at, max)
  value.forEach(item => alias(item, at))
  unique(value, at)
}
const text = (value, at) => check(typeof value === 'string' && value.isWellFormed() && value.length <= 8000,
  at, 'expected well-formed Unicode text of at most 8000 UTF-16 units')
const boolean = (value, at) => check(typeof value === 'boolean', at, 'expected boolean')
const key = (scene, variant) => `${scene}/${variant}`
const decimal = value => {
  check(typeof value === 'string' && /^(?:0|[1-9]\d{0,8})(?:\.\d{1,6})?$/.test(value), 'cost', 'expected nonnegative decimal string, up to six places')
  const [whole, fraction = ''] = value.split('.')
  return BigInt(whole) * 1000000n + BigInt(fraction.padEnd(6, '0'))
}
const money = value => `${value / 1000000n}.${String(value % 1000000n).padStart(6, '0')}`

export function normalizeTranscript(value) {
  text(value, 'transcript')
  const normalized = value.normalize('NFC').replace(/\p{White_Space}/gu, '')
  check([...normalized].length <= 2000, 'transcript', 'normalized text exceeds 2000 Unicode code points')
  return normalized
}

export function characterErrors(reference, hypothesis) {
  const expected = [...normalizeTranscript(reference)], actual = [...normalizeTranscript(hypothesis)]
  let previous = Array.from({ length: actual.length + 1 }, (_, index) => index)
  for (let row = 1; row <= expected.length; row++) {
    const current = [row]
    for (let column = 1; column <= actual.length; column++) {
      current[column] = Math.min(previous[column] + 1, current[column - 1] + 1,
        previous[column - 1] + (expected[row - 1] === actual[column - 1] ? 0 : 1))
    }
    previous = current
  }
  return { errors: previous[actual.length], reference_characters: expected.length, hypothesis_characters: actual.length,
    empty_hypothesis: actual.length === 0 }
}

function validate(manifest, observations, gold) {
  object(manifest, ['schema_version', 'experiment_id', 'protocol', 'dataset', 'variants', 'scenes'], 'manifest')
  choice(manifest.schema_version, [QUALITY_VERSION], 'manifest.schema_version')
  alias(manifest.experiment_id, 'experiment_id')
  object(manifest.protocol, ['id', 'sha256', 'frozen'], 'protocol')
  alias(manifest.protocol.id, 'protocol.id'); hash(manifest.protocol.sha256, 'protocol.sha256'); boolean(manifest.protocol.frozen, 'protocol.frozen')
  object(manifest.dataset, ['id', 'sha256', 'kind'], 'dataset')
  alias(manifest.dataset.id, 'dataset.id'); hash(manifest.dataset.sha256, 'dataset.sha256')
  choice(manifest.dataset.kind, ['synthetic_vectors', 'scene_observations'], 'dataset.kind')
  list(manifest.variants, 'variants', 2, 1)
  for (const variant of manifest.variants) {
    object(variant, ['id', 'model', 'config_sha256'], 'variant')
    choice(variant.id, ['B0', 'B1'], 'variant.id')
    check(typeof variant.model === 'string' && /^[A-Za-z0-9][A-Za-z0-9_./:@+-]{0,159}$/.test(variant.model), 'variant.model', 'expected explicit model identity')
    hash(variant.config_sha256, 'variant.config_sha256')
  }
  unique(manifest.variants.map(item => item.id), 'variants')
  list(manifest.scenes, 'scenes', 40, 1)
  for (const scene of manifest.scenes) {
    object(scene, ['id', 'input_sha256', 'source_group', 'split', 'modality', 'metrics'], 'scene')
    alias(scene.id, 'scene.id'); alias(scene.source_group, 'scene.source_group')
    nullable(scene.input_sha256, hash, 'scene.input_sha256')
    choice(scene.split, ['development', 'test'], 'scene.split')
    choice(scene.modality, ['synthetic_text', 'text', 'audio', 'image', 'multimodal'], 'scene.modality')
    check((manifest.dataset.kind === 'synthetic_vectors') === (scene.modality === 'synthetic_text'), 'scene.modality', 'synthetic vectors and observed modalities must not be conflated')
    list(scene.metrics, 'scene.metrics', 3, 1)
    scene.metrics.forEach(item => choice(item, ['asr', 'review', 'plan'], 'scene.metrics'))
    unique(scene.metrics, 'scene.metrics')
  }
  unique(manifest.scenes.map(item => item.id), 'scenes')
  const scenes = new Map(manifest.scenes.map(item => [item.id, item]))
  const variants = new Set(manifest.variants.map(item => item.id))
  list(observations, 'observations', 80)
  unique(observations.map(item => key(item?.scene_id, item?.variant)), 'observations')
  for (const row of observations) {
    object(row, ['schema_version', 'scene_id', 'variant', 'input_sha256', 'condition_sha256', 'output_sha256',
      'status', 'error_code', 'provider_attempts', 'transcript', 'factual_claim_ids', 'plan', 'usage', 'cost', 'latency'], 'observation')
    choice(row.schema_version, [QUALITY_VERSION], 'observation.schema_version')
    check(scenes.has(row.scene_id) && variants.has(row.variant), 'observation', 'scene or variant outside manifest')
    check(row.input_sha256 === scenes.get(row.scene_id).input_sha256, 'observation.input_sha256', 'input identity mismatch')
    nullable(row.condition_sha256, hash, 'condition_sha256'); nullable(row.output_sha256, hash, 'output_sha256')
    choice(row.status, statuses, 'status')
    nullable(row.provider_attempts, integer, 'provider_attempts')
    if (row.status === 'success' || row.status === 'not_run') check(row.error_code === null, 'error_code', 'unexpected error code')
    else check(typeof row.error_code === 'string' && /^[A-Z][A-Z0-9_]{0,79}$/.test(row.error_code), 'error_code', 'failure status requires an error code')
    if (row.status !== 'not_run') check(row.input_sha256 !== null, 'input_sha256', 'executed observations require material identity')
    if (row.status === 'success') hash(row.output_sha256, 'output_sha256')
    nullable(row.transcript, normalizeTranscript, 'transcript')
    nullable(row.factual_claim_ids, ids, 'factual_claim_ids')
    if (row.plan !== null) {
      object(row.plan, ['task_count', 'checks'], 'plan')
      integer(row.plan.task_count, 'plan.task_count', 1000)
      list(row.plan.checks, 'plan.checks', 40)
      for (const item of row.plan.checks) {
        object(item, ['id', 'passed', 'evidence_sha256'], 'plan.check')
        alias(item.id, 'plan.check.id'); nullable(item.passed, boolean, 'plan.check.passed')
        nullable(item.evidence_sha256, hash, 'plan.check.evidence_sha256')
        if (item.passed !== null) hash(item.evidence_sha256, 'plan.check.evidence_sha256')
      }
      unique(row.plan.checks.map(item => item.id), 'plan.checks')
    }
    if (row.usage !== null) {
      object(row.usage, tokenFields, 'usage')
      tokenFields.forEach(field => nullable(row.usage[field], integer, `usage.${field}`))
    }
    if (row.cost !== null) {
      object(row.cost, ['currency', ...moneyFields], 'cost')
      choice(row.cost.currency, ['CNY', 'USD', 'DEMO_CREDIT'], 'cost.currency')
      moneyFields.forEach(field => nullable(row.cost[field], decimal, `cost.${field}`))
    }
    if (row.latency !== null) {
      object(row.latency, timeFields, 'latency')
      timeFields.forEach(field => nullable(row.latency[field], value =>
        check(Number.isFinite(value) && value >= 0 && value <= 1e12, `latency.${field}`, 'invalid milliseconds'), `latency.${field}`))
    }
    if (row.status === 'not_run') {
      check(row.provider_attempts === 0 && ['condition_sha256', 'output_sha256', 'transcript', 'factual_claim_ids', 'plan', 'usage', 'cost', 'latency']
        .every(field => row[field] === null), 'not_run', 'unexecuted records cannot carry output or measured resources')
    }
  }
  const runs = new Map(observations.map(row => [key(row.scene_id, row.variant), row]))
  list(gold, 'gold', 40)
  unique(gold.map(item => item?.scene_id), 'gold')
  for (const entry of gold) {
    object(entry, ['schema_version', 'scene_id', 'input_sha256', 'annotation_id', 'annotation_version', 'provenance',
      'reference_text', 'terms', 'key_point_ids', 'plan_criterion_ids', 'judgments'], 'gold')
    choice(entry.schema_version, [QUALITY_VERSION], 'gold.schema_version')
    check(scenes.has(entry.scene_id) && entry.input_sha256 === scenes.get(entry.scene_id).input_sha256, 'gold.input_sha256', 'unknown scene or mismatched input')
    alias(entry.annotation_id, 'annotation_id'); alias(entry.annotation_version, 'annotation_version')
    choice(entry.provenance, manifest.dataset.kind === 'synthetic_vectors' ? ['synthetic_test_vector'] : ['human'], 'gold.provenance')
    nullable(entry.reference_text, normalizeTranscript, 'reference_text')
    if (entry.terms !== null) {
      list(entry.terms, 'terms', 80)
      const terms = entry.terms.map(normalizeTranscript)
      check(terms.every(term => term.length > 0 && [...term].length <= 128), 'terms', 'empty or oversized normalized term')
      unique(terms, 'terms')
      if (entry.reference_text !== null) check(terms.every(term => normalizeTranscript(entry.reference_text).includes(term)), 'terms', 'term absent from reference')
    }
    nullable(entry.key_point_ids, ids, 'key_point_ids')
    nullable(entry.plan_criterion_ids, (value, at) => ids(value, at, 40), 'plan_criterion_ids')
    list(entry.judgments, 'judgments', 2)
    unique(entry.judgments.map(item => item?.variant), 'judgments')
    for (const judgment of entry.judgments) {
      object(judgment, ['variant', 'output_sha256', 'support', 'coverage'], 'judgment')
      const run = runs.get(key(entry.scene_id, judgment.variant))
      check(run && run.output_sha256 !== null && judgment.output_sha256 === run.output_sha256, 'judgment.output_sha256', 'annotation must bind an observed output')
      if (judgment.support !== null) {
        list(judgment.support, 'support', 80)
        for (const item of judgment.support) {
          object(item, ['claim_id', 'verdict'], 'support')
          check(run.factual_claim_ids?.includes(item.claim_id), 'support.claim_id', 'claim absent from output catalog')
          choice(item.verdict, ['supported', 'contradicted', 'insufficient_evidence'], 'support.verdict')
        }
        unique(judgment.support.map(item => item.claim_id), 'support')
      }
      if (judgment.coverage !== null) {
        list(judgment.coverage, 'coverage', 80)
        for (const item of judgment.coverage) {
          object(item, ['point_id', 'covered'], 'coverage')
          check(entry.key_point_ids?.includes(item.point_id), 'coverage.point_id', 'point absent from gold catalog')
          boolean(item.covered, 'coverage.covered')
        }
        unique(judgment.coverage.map(item => item.point_id), 'coverage')
      }
    }
    for (const variant of variants) {
      const plan = runs.get(key(entry.scene_id, variant))?.plan
      if (plan && entry.plan_criterion_ids !== null) {
        check(plan.checks.every(item => entry.plan_criterion_ids.includes(item.id)), 'plan.checks', 'check absent from required gold criteria')
      }
    }
  }
}

const unscored = (state, reason, details = {}) => ({ state, reason, numerator: null, denominator: null, value: null, ...details })
const scored = (numerator, denominator, details = {}) => denominator === 0
  ? unscored('undefined', 'zero denominator', { numerator, denominator, ...details })
  : { state: 'scored', numerator, denominator, value: numerator / denominator, ...details }
const countTerm = (text, term) => text.split(term).length - 1

function sceneMetrics(scene, run, gold) {
  const result = {}
  for (const name of metrics) {
    const family = ['cer', 'terms'].includes(name) ? 'asr' : ['support', 'coverage'].includes(name) ? 'review' : 'plan'
    if (!scene.metrics.includes(family)) result[name] = unscored('not_applicable', 'not declared for this scene')
    else if (!run || run.status === 'not_run') result[name] = unscored('not_run', 'scene/variant not executed')
    else if (run.status !== 'success') result[name] = unscored('execution_failed', run.status)
    else if (!gold) result[name] = unscored('incomplete', 'missing gold/annotation')
  }
  if (!result.cer) {
    if (run.transcript === null || gold.reference_text === null) result.cer = unscored('incomplete', 'missing hypothesis or reference')
    else {
      const errors = characterErrors(gold.reference_text, run.transcript)
      result.cer = scored(errors.errors, errors.reference_characters, errors)
    }
  }
  if (!result.terms) {
    if (run.transcript === null || gold.reference_text === null || gold.terms === null) result.terms = unscored('incomplete', 'missing hypothesis, reference or terminology annotation')
    else if (gold.terms.length === 0) result.terms = unscored('not_applicable', 'explicitly no annotated terms')
    else {
      const reference = normalizeTranscript(gold.reference_text), hypothesis = normalizeTranscript(run.transcript)
      const terms = gold.terms.map((term, index) => {
        const normalized = normalizeTranscript(term)
        const expected = countTerm(reference, normalized), actual = countTerm(hypothesis, normalized)
        return { index, reference_occurrences: expected, hypothesis_occurrences: actual, matched_occurrences: Math.min(expected, actual) }
      })
      result.terms = scored(terms.reduce((sum, item) => sum + item.matched_occurrences, 0),
        terms.reduce((sum, item) => sum + item.reference_occurrences, 0), { terms })
    }
  }
  const judgment = gold?.judgments.find(item => item.variant === run?.variant)
  if (!result.support) {
    if (run.factual_claim_ids === null || judgment?.support == null) result.support = unscored('incomplete', 'missing factual-claim catalog or human support labels')
    else {
      const counts = Object.fromEntries(['supported', 'contradicted', 'insufficient_evidence'].map(verdict =>
        [verdict, judgment.support.filter(item => item.verdict === verdict).length]))
      const missing = run.factual_claim_ids.length - judgment.support.length
      result.support = missing ? unscored('incomplete', 'unannotated factual claims',
        { numerator: counts.supported, denominator: run.factual_claim_ids.length, annotated: counts, missing_items: missing })
        : scored(counts.supported, run.factual_claim_ids.length, { annotated: counts })
    }
  }
  if (!result.coverage) {
    if (gold.key_point_ids === null || judgment?.coverage == null) result.coverage = unscored('incomplete', 'missing gold points or human coverage labels')
    else {
      const missing = gold.key_point_ids.length - judgment.coverage.length
      result.coverage = missing ? unscored('incomplete', 'unannotated key points',
        { numerator: judgment.coverage.filter(item => item.covered).length, denominator: gold.key_point_ids.length, missing_items: missing })
        : scored(judgment.coverage.filter(item => item.covered).length, gold.key_point_ids.length)
    }
  }
  if (!result.plan) {
    if (run.plan === null || !gold.plan_criterion_ids?.length) result.plan = unscored('incomplete', 'missing plan or required deterministic criteria')
    else {
      const known = run.plan.checks.filter(item => item.passed !== null)
      const missing = gold.plan_criterion_ids.length - known.length
      const details = { task_count: run.plan.task_count, required_checks: gold.plan_criterion_ids.length,
        passed_checks: known.filter(item => item.passed).length, missing_checks: missing }
      result.plan = missing ? unscored('incomplete', 'missing deterministic check evidence', details)
        : scored(run.plan.task_count > 0 && known.every(item => item.passed) ? 1 : 0, 1, details)
    }
  }
  return result
}

function summarizeMetrics(rows) {
  return Object.fromEntries(metrics.map(name => {
    const values = rows.map(row => row.metrics[name]), assessed = values.filter(item => item.state === 'scored')
    const states = Object.fromEntries(['scored', 'incomplete', 'undefined', 'not_run', 'execution_failed', 'not_applicable']
      .map(state => [state, values.filter(item => item.state === state).length]))
    const applicable = values.length - states.not_applicable
    const numerator = assessed.reduce((sum, item) => sum + item.numerator, 0)
    const denominator = assessed.reduce((sum, item) => sum + item.denominator, 0)
    const micro = denominator ? numerator / denominator : null
    const macro = assessed.length ? assessed.reduce((sum, item) => sum + item.value, 0) / assessed.length : null
    const complete = assessed.length === applicable
    return [name, { status: !applicable ? 'not_applicable' : complete ? 'scored' : 'incomplete',
      expected_records: values.length, applicable_records: applicable, states,
      micro: complete ? micro : null, macro: complete ? macro : null,
      scored_subset: { records: assessed.length, numerator, denominator, micro, macro } }]
  }))
}

function quantities(values) {
  const known = values.filter(value => value !== null)
  return { known_records: known.length, unknown_records: values.length - known.length,
    known_subtotal: known.reduce((sum, value) => sum + value, 0),
    total: known.length === values.length && known.length ? known.reduce((sum, value) => sum + value, 0) : null }
}

function ledger(runs) {
  const attempted = runs.filter(row => row.status !== 'not_run')
  const currencies = [...new Set(attempted.filter(row => row.cost !== null).map(row => row.cost.currency))].sort()
  return {
    attempted_records: attempted.length,
    provider_attempts: quantities(attempted.map(row => row.provider_attempts)),
    usage: Object.fromEntries(tokenFields.map(field => [field, quantities(attempted.map(row => row.usage?.[field] ?? null))])),
    cost: { unknown_currency_records: attempted.filter(row => row.cost === null).length,
      by_currency: Object.fromEntries(currencies.map(currency => [currency, Object.fromEntries(moneyFields.map(field => {
        const values = attempted.filter(row => row.cost?.currency === currency).map(row => row.cost[field])
        const known = values.filter(value => value !== null), sum = known.reduce((total, value) => total + decimal(value), 0n)
        return [field, { known_records: known.length, unknown_records: values.length - known.length,
          known_subtotal: money(sum), total: known.length === values.length && attempted.every(row => row.cost !== null) ? money(sum) : null }]
      }))])) },
    latency: Object.fromEntries(timeFields.map(field => {
      const values = attempted.map(row => row.latency?.[field] ?? null), known = values.filter(value => value !== null).sort((a, b) => a - b)
      const percentiles = Object.fromEntries([['p50', .5], ['p95', .95], ['p99', .99]]
        .map(([name, fraction]) => [name, known.length ? known[Math.ceil(known.length * fraction) - 1] : null]))
      return [field, { ...quantities(values),
        percentiles: known.length === values.length ? percentiles : { p50: null, p95: null, p99: null },
        known_subset_percentiles: percentiles }]
    })),
  }
}

function ledgerComplete(value) {
  return value.attempted_records > 0 && value.provider_attempts.unknown_records === 0
    && Object.values(value.usage).every(item => item.unknown_records === 0)
    && Object.values(value.latency).every(item => item.unknown_records === 0)
    && value.cost.unknown_currency_records === 0
    && Object.values(value.cost.by_currency).every(fields => Object.values(fields).every(item => item.unknown_records === 0))
}

export function scoreQuality(manifest, observations, gold) {
  validate(manifest, observations, gold)
  const runs = new Map(observations.map(row => [key(row.scene_id, row.variant), row]))
  const answers = new Map(gold.map(row => [row.scene_id, row]))
  const rows = manifest.variants.flatMap(variant => manifest.scenes.map(scene => {
    const run = runs.get(key(scene.id, variant.id))
    const annotation = answers.get(scene.id)
    return { scene_id: scene.id, variant: variant.id, source_group: scene.source_group, split: scene.split, modality: scene.modality,
      input_sha256: scene.input_sha256, condition_sha256: run?.condition_sha256 ?? null, output_sha256: run?.output_sha256 ?? null,
      annotation: annotation ? { id: annotation.annotation_id, version: annotation.annotation_version, provenance: annotation.provenance } : null,
      input_missing: scene.input_sha256 === null, status: run?.status ?? 'not_run',
      metrics: sceneMetrics(scene, run, answers.get(scene.id)) }
  }))
  const summaries = Object.fromEntries(manifest.variants.map(variant => {
    const selected = rows.filter(row => row.variant === variant.id), imported = observations.filter(row => row.variant === variant.id)
    return [variant.id, { expected_records: manifest.scenes.length,
      statuses: Object.fromEntries(statuses.map(status => [status, selected.filter(row => row.status === status).length])),
      metrics: summarizeMetrics(selected), ledger: ledger(imported),
      ledger_by_status: Object.fromEntries(statuses.filter(status => status !== 'not_run').map(status => [status, ledger(imported.filter(row => row.status === status))])) }]
  }))
  const reasons = []
  if (!summaries.B0 || !summaries.B1) reasons.push('both B0 and B1 must be declared')
  if (summaries.B0 && summaries.B1 && manifest.variants[0].model !== manifest.variants[1].model) reasons.push('model identities differ')
  let alignedPairs = 0
  for (const scene of manifest.scenes) {
    const b0 = runs.get(key(scene.id, 'B0')), b1 = runs.get(key(scene.id, 'B1'))
    if (!b0 || !b1 || b0.status !== 'success' || b1.status !== 'success') reasons.push(`${scene.id}: missing or unsuccessful pair`)
    else if (b0.condition_sha256 === null || b0.condition_sha256 !== b1.condition_sha256) reasons.push(`${scene.id}: missing or unequal condition identity`)
    else alignedPairs++
  }
  const comparison = { status: reasons.length ? 'not_comparable' : 'aligned', expected_pairs: manifest.scenes.length,
    matching_scene_condition_pairs: alignedPairs, reasons, metrics: {} }
  for (const name of metrics) {
    const before = summaries.B0?.metrics[name], after = summaries.B1?.metrics[name]
    const comparable = reasons.length === 0 && before.status === 'scored' && after.status === 'scored'
    comparison.metrics[name] = { status: comparable ? 'compared' : 'unavailable',
      direction: name === 'cer' ? 'lower_is_better' : 'higher_is_better',
      b0_micro: comparable ? before.micro : null, b1_micro: comparable ? after.micro : null,
      delta_b1_minus_b0: comparable ? after.micro - before.micro : null,
      macro_delta_b1_minus_b0: comparable ? after.macro - before.macro : null }
  }
  const complete = Object.values(summaries).every(summary => Object.values(summary.metrics).every(metric => metric.status !== 'incomplete')
    && summary.statuses.success === summary.expected_records && ledgerComplete(summary.ledger))
    && rows.every(row => row.condition_sha256 !== null)
  return {
    schema_version: QUALITY_VERSION, purpose: 'offline_scoring_of_supplied_observations',
    outcome: complete ? 'scored' : 'incomplete', formal_acceptance: 'not_evaluated',
    executions_by_this_scorer: { quality_scenes: 0, provider_calls: 0 },
    identity: structuredClone({ experiment_id: manifest.experiment_id, protocol: manifest.protocol, dataset: manifest.dataset, variants: manifest.variants }),
    input_scene_records: manifest.scenes.length, missing_material_records: manifest.scenes.filter(scene => scene.input_sha256 === null).length,
    summaries, scenes: rows, comparison,
    normalization: 'Unicode NFC; remove Unicode White_Space; preserve case/punctuation; Unicode code points, not UTF-16 or grapheme clusters',
    boundaries: ['Human semantic labels are supplied annotations, never string matching or model self-grading',
      'Terms count exact normalized non-overlapping occurrences per target, not semantic or word recognition',
      'Plan checks are supplied deterministic evidence; this scorer neither executes nor authorizes a plan',
      'Unknown values remain null; reserved/settled/pending currencies and token categories are not added together',
      'Subset metrics are labeled; strict micro/macro remain null if any applicable scene is unscored',
      'Source hashes bind input bytes, not proof of material consent, truth of annotations, model execution or protocol freezing'],
  }
}

async function boundedText(file) {
  const path = resolve(file), handle = await open(path, constants.O_RDONLY | constants.O_NONBLOCK)
  try {
    check((await handle.stat()).isFile(), path, 'expected a regular input file')
    const content = Buffer.alloc(2 * 1024 * 1024 + 1)
    let length = 0
    while (length < content.length) {
      const { bytesRead } = await handle.read(content, length, content.length - length, length)
      if (bytesRead === 0) break
      length += bytesRead
    }
    check(length < content.length, path, 'input exceeds 2 MiB')
    const bytes = content.subarray(0, length)
    return { text: new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(bytes),
      identity: { file: path, bytes: length, sha256: sha256(bytes) } }
  } finally { await handle.close() }
}

export async function scoreQualityFiles({ manifestFile, runsFile, goldFile, output }) {
  const [manifest, runs, gold] = await Promise.all([manifestFile, runsFile, goldFile].map(boundedText))
  let metadata
  try { metadata = JSON.parse(manifest.text) }
  catch (error) {
    if (!(error instanceof SyntaxError)) throw error
    throw new ContractError(location(manifestFile), 'malformed manifest JSON')
  }
  const entries = (source, name) => source === '' ? [] : parseJsonl(source, name).map(entry => entry.value)
  const result = scoreQuality(metadata, entries(runs.text, runsFile), entries(gold.text, goldFile))
  const sources = await Promise.all(['quality.mjs', 'contracts.mjs', 'cli.mjs'].map(async name =>
    ({ file: `evals/${name}`, sha256: sha256(await readFile(new URL(name, import.meta.url))) })))
  const report = { ...result, source_binding: 'parsed immutable file snapshot; no caller-edited metadata',
    input_files: [manifest.identity, runs.identity, gold.identity], scorer_sources: sources,
    created_at: new Date().toISOString(), runtime: { node: process.version, platform: process.platform, arch: process.arch } }
  await mkdir(output, { mode: 0o700 })
  const bytes = `${JSON.stringify(report, null, 2)}\n`
  await writeFile(join(output, 'report.json'), bytes, { flag: 'wx', mode: 0o600 })
  return { outcome: report.outcome, report: resolve(output, 'report.json'), report_sha256: sha256(bytes),
    input_scene_records: report.input_scene_records, quality_scenes_executed: 0, provider_calls: 0,
    exit_code: report.outcome === 'scored' ? 0 : 2 }
}
