import { constants } from 'node:fs'
import { mkdir, open, readFile, writeFile } from 'node:fs/promises'
import { join, resolve } from 'node:path'
import { ContractError, location, parseJsonl, sha256 } from './contracts.mjs'
import { alignmentBounds, LONG_TRANSCRIPT_LIMITS, longCharacterErrors, normalizeLongTranscript } from './quality-text.mjs'
import { boundQualityImages, IMAGE_LIMITS, loadQualityImages } from './quality-images.mjs'

export const QUALITY_VERSION = 'offerflow-quality/1'
export const QUALITY_VERSION_V2 = 'offerflow-quality/2'
export const QUALITY_VERSION_SYNTHETIC = 'offerflow-quality/synthetic-reference-1'
export const QUALITY_GROUPS = Object.freeze(['standard_review', 'image_decisive', 'time_preparation',
  'missing_conflicting_recognition', 'injection_isolation'])
const metrics = ['cer', 'terms', 'support', 'coverage', 'plan']
const extendedMetrics = [...metrics, 'citation_legality', 'image_entities', 'image_relations', 'image_answers']
const families = { cer: 'asr', terms: 'asr', support: 'review', coverage: 'review', plan: 'plan',
  citation_legality: 'citations', image_entities: 'image', image_relations: 'image', image_answers: 'image' }
const citationChecks = ['resource_valid', 'position_valid', 'version_valid', 'permission_valid']
const modalities = ['synthetic_text', 'text', 'audio', 'image', 'multimodal']
const statuses = ['success', 'failed', 'refused', 'timeout', 'cancelled', 'not_run']
const tokenFields = ['input_tokens', 'output_tokens', 'cached_input_tokens', 'reasoning_tokens', 'other_tokens']
const timeFields = ['queue_ms', 'parse_ms', 'agent_ms', 'human_wait_ms', 'total_ms']
const moneyFields = ['reserved', 'settled', 'pending']
const observationFields = ['schema_version', 'scene_id', 'variant', 'input_sha256', 'condition_sha256', 'output_sha256',
  'status', 'error_code', 'provider_attempts', 'transcript', 'factual_claim_ids', 'plan', 'usage', 'cost', 'latency']
const extendedObservationFields = [...observationFields, 'image', 'citations', 'citation_context_sha256']
const executionFields = ['id', 'kind', 'source_sha256', 'receipt_sha256', 'model_revision', 'product_integration', 'summary_sha256']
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

export function qualityObservationDigest(row) {
  object(row, extendedObservationFields.concat(Object.hasOwn(row ?? {}, 'execution') ? ['execution'] : []), 'observation summary')
  const projection = Object.fromEntries(extendedObservationFields.map(field => [field, row[field]]))
  if (Object.hasOwn(row, 'execution')) {
    if (row.execution === null) projection.execution = null
    else {
      object(row.execution, executionFields, 'execution')
      projection.execution = Object.fromEntries(executionFields.filter(field => field !== 'summary_sha256')
        .map(field => [field, row.execution[field]]))
    }
  }
  return sha256(JSON.stringify(projection))
}

function validateSyntheticExecution(row) {
  if (row.status === 'not_run') {
    check(row.execution === null, 'execution', 'an unexecuted observation cannot claim an execution identity')
    return
  }
  const execution = row.execution
  object(execution, executionFields, 'execution')
  alias(execution.id, 'execution.id')
  nullable(execution.kind, value => choice(value, ['actual_provider', 'actual_local_asr'], 'execution.kind'), 'execution.kind')
  for (const field of ['source_sha256', 'receipt_sha256', 'summary_sha256']) hash(execution[field], `execution.${field}`)
  nullable(execution.model_revision, value => check(typeof value === 'string' && value.isWellFormed()
    && value.length <= 160 && value.trim().length > 0, 'execution.model_revision', 'expected a bounded revision or explicit unknown'), 'execution.model_revision')
  boolean(execution.product_integration, 'execution.product_integration')
  check(execution.summary_sha256 === qualityObservationDigest(row), 'execution.summary_sha256', 'scored observation changed after execution binding')
  check(row.status !== 'success' || execution.kind !== null, 'execution.kind', 'successful observations require a known execution kind')
  check(row.cost?.currency !== 'DEMO_CREDIT', 'execution.cost', 'deterministic fixture credit is not an actual model observation')
  if (execution.kind === 'actual_local_asr') {
    check(row.variant === 'LOCAL_ASR' && !execution.product_integration && row.provider_attempts === 0,
      'execution.kind', 'standalone local ASR must not become B0/B1, product integration or provider calls')
  } else if (execution.kind === 'actual_provider') {
    check(row.variant !== 'LOCAL_ASR' && (row.provider_attempts === null || row.provider_attempts > 0),
      'execution.kind', 'actual provider execution cannot be standalone local ASR or known zero provider attempts')
  }
  if (row.variant === 'LOCAL_ASR') {
    check(!execution.product_integration && row.provider_attempts === 0 && execution.kind !== 'actual_provider',
      'execution.kind', 'LOCAL_ASR is a separate standalone execution, not a product baseline')
  }
}

function validateSyntheticReference(entry, scene) {
  choice(entry.provenance, ['ai_authored_reference', 'ai_authored_tts_input'], 'gold.provenance')
  const origin = entry.reference_origin
  object(origin, ['source_sha256', 'text_sha256', 'human_reviewed', 'semantic_judgments'], 'reference_origin')
  hash(origin.source_sha256, 'reference_origin.source_sha256')
  nullable(origin.text_sha256, hash, 'reference_origin.text_sha256')
  nullable(origin.human_reviewed, boolean, 'reference_origin.human_reviewed')
  choice(origin.semantic_judgments, ['not_supplied'], 'reference_origin.semantic_judgments')
  check(entry.reference_text === null ? origin.text_sha256 === null : origin.text_sha256 === sha256(entry.reference_text),
    'reference_origin.text_sha256', 'reference text changed after source binding')
  if (entry.provenance === 'ai_authored_tts_input') {
    check(['audio', 'multimodal'].includes(scene.modality), 'gold.provenance', 'a TTS input reference requires declared audio material')
  }
  for (const judgment of entry.judgments) {
    check(judgment.support === null && judgment.coverage === null && judgment.image === null,
      'gold.judgments', 'this mechanical profile does not create human or model-self-graded semantic judgments')
  }
}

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

function validateSceneV2(scene, synthetic) {
  choice(scene.group, QUALITY_GROUPS, 'scene.group')
  if (scene.audio !== null) {
    object(scene.audio, ['sha256', 'duration_ms', 'clarity'], 'scene.audio')
    nullable(scene.audio.sha256, hash, 'scene.audio.sha256')
    nullable(scene.audio.duration_ms, value => {
      integer(value, 'scene.audio.duration_ms', 86400000)
      check(value > 0, 'scene.audio.duration_ms', 'duration must be positive or unknown')
    })
    choice(scene.audio.clarity, ['clear', 'noisy', 'unknown'], 'scene.audio.clarity')
    check(['audio', 'multimodal'].includes(scene.modality), 'scene.audio', 'audio metadata requires an audio modality')
  }
  if (!synthetic && scene.metrics.includes('asr')) {
    check(['audio', 'multimodal'].includes(scene.modality), 'scene.modality', 'observed ASR requires audio, not a text placeholder')
  }
  list(scene.images, 'scene.images', 4)
  for (const image of scene.images) {
    object(image, ['id', 'sha256', 'media_type'], 'scene.image')
    alias(image.id, 'image.id'); nullable(image.sha256, hash, 'image.sha256')
    choice(image.media_type, ['image/png', 'image/jpeg'], 'image.media_type')
  }
  unique(scene.images.map(image => image.id), 'scene.images')
  unique(scene.images.map(image => image.sha256).filter(value => value !== null), 'scene.image hashes')
  if (scene.images.length || scene.metrics.includes('image')) {
    check(['image', 'multimodal'].includes(scene.modality), 'scene.modality', 'image metrics require image material, not text placeholders')
  }
  if (scene.metrics.includes('image')) check(scene.images.length > 0, 'scene.images', 'declare the required image material')
  if (scene.group === 'image_decisive') check(scene.metrics.includes('image'), 'scene.group', 'image-decisive scenes require image metrics')
}

function validateRunV2(row) {
  if (row.image !== null) {
    object(row.image, ['entity_ids', 'relation_ids', 'answer_ids'], 'observation.image')
    for (const field of ['entity_ids', 'relation_ids', 'answer_ids']) ids(row.image[field], `image.${field}`)
  }
  nullable(row.citation_context_sha256, hash, 'citation_context_sha256')
  if (row.citations !== null) {
    list(row.citations, 'citations', 80)
    for (const item of row.citations) {
      object(item, ['id', 'reference_sha256'], 'citation')
      alias(item.id, 'citation.id'); hash(item.reference_sha256, 'citation.reference_sha256')
    }
    unique(row.citations.map(item => item.id), 'citations')
  }
}

function validateImageGold(entry, scene) {
  if (entry.image === null) return
  object(entry.image, ['images', 'entity_ids', 'relation_ids', 'question_ids'], 'gold.image')
  list(entry.image.images, 'gold.image.images', 4)
  for (const image of entry.image.images) {
    object(image, ['id', 'sha256'], 'gold.image material')
    check(scene.images.some(expected => expected.id === image.id && expected.sha256 === image.sha256),
      'gold.image material', 'image annotation must bind the declared image bytes')
  }
  unique(entry.image.images.map(image => image.id), 'gold.image.images')
  check(entry.image.images.length === scene.images.length, 'gold.image.images', 'missing image annotation binding')
  for (const field of ['entity_ids', 'relation_ids', 'question_ids']) nullable(entry.image[field], ids, `gold.image.${field}`)
}

function validateJudgmentV2(judgment, run, entry) {
  if (judgment.image !== null) {
    check(run.image !== null && entry.image !== null, 'judgment.image', 'image output and gold catalogs are required')
    object(judgment.image, ['entities', 'relations', 'answers'], 'judgment.image')
    for (const [field, catalog] of [['entities', 'entity_ids'], ['relations', 'relation_ids']]) {
      const matches = judgment.image[field]
      if (matches === null) continue
      list(matches, `image.${field}`, 80)
      for (const item of matches) {
        object(item, ['output_id', 'reference_id'], `image.${field}`)
        check(run.image[catalog].includes(item.output_id), 'image.output_id', 'item absent from output catalog')
        check(item.reference_id === null || entry.image[catalog]?.includes(item.reference_id), 'image.reference_id', 'item absent from gold catalog')
      }
      unique(matches.map(item => item.output_id), `image.${field}`)
      unique(matches.map(item => item.reference_id).filter(value => value !== null), `image.${field} one-to-one matches`)
    }
    if (judgment.image.answers !== null) {
      list(judgment.image.answers, 'image.answers', 80)
      for (const item of judgment.image.answers) {
        object(item, ['question_id', 'answer_id', 'correct'], 'image.answer')
        check(entry.image.question_ids?.includes(item.question_id), 'image.question_id', 'question absent from gold catalog')
        check(item.answer_id === null || run.image.answer_ids.includes(item.answer_id), 'image.answer_id', 'answer absent from output catalog')
        boolean(item.correct, 'image.answer.correct')
        check(!item.correct || item.answer_id !== null, 'image.answer', 'a missing answer cannot be marked correct')
      }
      unique(judgment.image.answers.map(item => item.question_id), 'image.answers')
      unique(judgment.image.answers.map(item => item.answer_id).filter(value => value !== null), 'image.answer binding')
    }
  }
  if (judgment.citation_legality !== null) {
    const legal = judgment.citation_legality
    object(legal, ['context_sha256', 'evidence_sha256', 'checks'], 'citation_legality')
    nullable(legal.context_sha256, hash, 'citation_legality.context_sha256')
    nullable(legal.evidence_sha256, hash, 'citation_legality.evidence_sha256')
    list(legal.checks, 'citation_legality.checks', 80)
    for (const item of legal.checks) {
      object(item, ['citation_id', 'reference_sha256', ...citationChecks], 'citation_legality.check')
      check(run.citations?.some(reference => reference.id === item.citation_id && reference.reference_sha256 === item.reference_sha256),
        'citation_legality.check', 'check must bind a reference in the observed output')
      citationChecks.forEach(field => nullable(item[field], boolean, `citation_legality.${field}`))
    }
    unique(legal.checks.map(item => item.citation_id), 'citation_legality.checks')
    if (legal.context_sha256 !== null) check(legal.context_sha256 === run.citation_context_sha256,
      'citation_legality.context_sha256', 'permission/validation context mismatch')
    if (legal.checks.some(item => citationChecks.some(field => item[field] !== null))) {
      hash(legal.context_sha256, 'citation_legality.context_sha256')
      hash(legal.evidence_sha256, 'citation_legality.evidence_sha256')
    }
  }
}

function validate(manifest, observations, gold) {
  object(manifest, ['schema_version', 'experiment_id', 'protocol', 'dataset', 'variants', 'scenes'], 'manifest')
  choice(manifest.schema_version, [QUALITY_VERSION, QUALITY_VERSION_V2, QUALITY_VERSION_SYNTHETIC], 'manifest.schema_version')
  const extended = manifest.schema_version !== QUALITY_VERSION
  const syntheticReference = manifest.schema_version === QUALITY_VERSION_SYNTHETIC
  const normalize = extended ? normalizeLongTranscript : normalizeTranscript
  alias(manifest.experiment_id, 'experiment_id')
  object(manifest.protocol, ['id', 'sha256', 'frozen'], 'protocol')
  alias(manifest.protocol.id, 'protocol.id'); hash(manifest.protocol.sha256, 'protocol.sha256'); boolean(manifest.protocol.frozen, 'protocol.frozen')
  object(manifest.dataset, ['id', 'sha256', 'kind'], 'dataset')
  alias(manifest.dataset.id, 'dataset.id'); hash(manifest.dataset.sha256, 'dataset.sha256')
  choice(manifest.dataset.kind, syntheticReference ? ['scene_observations'] : ['synthetic_vectors', 'scene_observations'], 'dataset.kind')
  list(manifest.variants, 'variants', 2, 1)
  for (const variant of manifest.variants) {
    object(variant, ['id', 'model', 'config_sha256'], 'variant')
    choice(variant.id, syntheticReference ? ['B0', 'B1', 'LOCAL_ASR'] : ['B0', 'B1'], 'variant.id')
    check(typeof variant.model === 'string' && /^[A-Za-z0-9][A-Za-z0-9_./:@+-]{0,159}$/.test(variant.model), 'variant.model', 'expected explicit model identity')
    hash(variant.config_sha256, 'variant.config_sha256')
  }
  unique(manifest.variants.map(item => item.id), 'variants')
  const standaloneAsr = syntheticReference && manifest.variants.some(variant => variant.id === 'LOCAL_ASR')
  check(!standaloneAsr || manifest.variants.length === 1, 'variants', 'standalone local ASR cannot be mixed into a B0/B1 comparison')
  list(manifest.scenes, 'scenes', 40, 1)
  for (const scene of manifest.scenes) {
    object(scene, ['id', 'input_sha256', 'source_group', 'split', 'modality', 'metrics',
      ...(extended ? ['group', 'audio', 'images'] : [])], 'scene')
    alias(scene.id, 'scene.id'); alias(scene.source_group, 'scene.source_group')
    nullable(scene.input_sha256, hash, 'scene.input_sha256')
    choice(scene.split, ['development', 'test'], 'scene.split')
    choice(scene.modality, modalities, 'scene.modality')
    check(extended ? manifest.dataset.kind === 'synthetic_vectors' || scene.modality !== 'synthetic_text'
      : (manifest.dataset.kind === 'synthetic_vectors') === (scene.modality === 'synthetic_text'),
    'scene.modality', 'synthetic vectors and observed modalities must not be conflated')
    list(scene.metrics, 'scene.metrics', extended ? 5 : 3, 1)
    scene.metrics.forEach(item => choice(item, extended ? ['asr', 'review', 'plan', 'image', 'citations'] : ['asr', 'review', 'plan'], 'scene.metrics'))
    unique(scene.metrics, 'scene.metrics')
    if (extended) validateSceneV2(scene, manifest.dataset.kind === 'synthetic_vectors')
    if (standaloneAsr) check(scene.modality === 'audio' && scene.metrics.length === 1 && scene.metrics[0] === 'asr',
      'scene', 'LOCAL_ASR records only standalone audio recognition, not review or plan execution')
  }
  unique(manifest.scenes.map(item => item.id), 'scenes')
  if (extended) {
    const splits = new Map()
    for (const scene of manifest.scenes) {
      const identities = [`source:${scene.source_group}`, ...[scene.input_sha256, scene.audio?.sha256,
        ...scene.images.map(image => image.sha256)].filter(Boolean).map(digest => `material:${digest}`)]
      for (const identity of identities) {
        check(!splits.has(identity) || splits.get(identity) === scene.split, 'scene.split', 'source/material identity crosses development and test')
        splits.set(identity, scene.split)
      }
    }
  }
  const scenes = new Map(manifest.scenes.map(item => [item.id, item]))
  const variants = new Set(manifest.variants.map(item => item.id))
  list(observations, 'observations', 80)
  unique(observations.map(item => key(item?.scene_id, item?.variant)), 'observations')
  for (const row of observations) {
    object(row, (extended ? extendedObservationFields : observationFields).concat(syntheticReference ? ['execution'] : []), 'observation')
    choice(row.schema_version, [manifest.schema_version], 'observation.schema_version')
    check(scenes.has(row.scene_id) && variants.has(row.variant), 'observation', 'scene or variant outside manifest')
    check(row.input_sha256 === scenes.get(row.scene_id).input_sha256, 'observation.input_sha256', 'input identity mismatch')
    nullable(row.condition_sha256, hash, 'condition_sha256'); nullable(row.output_sha256, hash, 'output_sha256')
    choice(row.status, statuses, 'status')
    nullable(row.provider_attempts, integer, 'provider_attempts')
    if (row.status === 'success' || row.status === 'not_run') check(row.error_code === null, 'error_code', 'unexpected error code')
    else check(typeof row.error_code === 'string' && /^[A-Z][A-Z0-9_]{0,79}$/.test(row.error_code), 'error_code', 'failure status requires an error code')
    if (row.status !== 'not_run') check(row.input_sha256 !== null, 'input_sha256', 'executed observations require material identity')
    if (row.status === 'success') hash(row.output_sha256, 'output_sha256')
    nullable(row.transcript, normalize, 'transcript')
    nullable(row.factual_claim_ids, ids, 'factual_claim_ids')
    if (extended) validateRunV2(row)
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
        .concat(extended ? ['image', 'citations', 'citation_context_sha256'] : [])
        .every(field => row[field] === null), 'not_run', 'unexecuted records cannot carry output or measured resources')
    }
    if (syntheticReference) validateSyntheticExecution(row)
  }
  if (syntheticReference) unique(observations.filter(row => row.execution !== null).map(row => row.execution.id), 'execution identities')
  const runs = new Map(observations.map(row => [key(row.scene_id, row.variant), row]))
  list(gold, 'gold', 40)
  unique(gold.map(item => item?.scene_id), 'gold')
  for (const entry of gold) {
    object(entry, ['schema_version', 'scene_id', 'input_sha256', 'annotation_id', 'annotation_version', 'provenance',
      'reference_text', 'terms', 'key_point_ids', 'plan_criterion_ids', 'judgments', ...(extended ? ['image'] : []),
      ...(syntheticReference ? ['reference_origin'] : [])], 'gold')
    choice(entry.schema_version, [manifest.schema_version], 'gold.schema_version')
    check(scenes.has(entry.scene_id) && entry.input_sha256 === scenes.get(entry.scene_id).input_sha256, 'gold.input_sha256', 'unknown scene or mismatched input')
    alias(entry.annotation_id, 'annotation_id'); alias(entry.annotation_version, 'annotation_version')
    if (!syntheticReference) choice(entry.provenance, manifest.dataset.kind === 'synthetic_vectors' ? ['synthetic_test_vector']
      : [extended ? 'independent_human' : 'human'], 'gold.provenance')
    nullable(entry.reference_text, normalize, 'reference_text')
    if (extended) validateImageGold(entry, scenes.get(entry.scene_id))
    if (entry.terms !== null) {
      list(entry.terms, 'terms', 80)
      if (extended) entry.terms.forEach(term => check(typeof term === 'string' && term.length <= 512, 'terms', 'term exceeds 512 UTF-16 units'))
      const terms = entry.terms.map(normalize)
      check(terms.every(term => term.length > 0 && [...term].length <= 128), 'terms', 'empty or oversized normalized term')
      unique(terms, 'terms')
      if (entry.reference_text !== null) {
        const reference = normalize(entry.reference_text)
        check(terms.every(term => reference.includes(term)), 'terms', 'term absent from reference')
      }
    }
    nullable(entry.key_point_ids, ids, 'key_point_ids')
    nullable(entry.plan_criterion_ids, (value, at) => ids(value, at, 40), 'plan_criterion_ids')
    list(entry.judgments, 'judgments', 2)
    unique(entry.judgments.map(item => item?.variant), 'judgments')
    for (const judgment of entry.judgments) {
      object(judgment, ['variant', 'output_sha256', 'support', 'coverage', ...(extended ? ['image', 'citation_legality'] : [])], 'judgment')
      const run = runs.get(key(entry.scene_id, judgment.variant))
      check(run && run.output_sha256 !== null && judgment.output_sha256 === run.output_sha256, 'judgment.output_sha256', 'annotation must bind an observed output')
      if (extended) validateJudgmentV2(judgment, run, entry)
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
    if (syntheticReference) validateSyntheticReference(entry, scenes.get(entry.scene_id))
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

function imageMatches(predictions, references, labels) {
  if (references === null || labels == null) return unscored('incomplete', 'missing independent image reference/match annotations')
  const matched = labels.filter(item => item.reference_id !== null).length
  const missing = predictions.length - labels.length
  const details = { matched, predictions: predictions.length, reference_items: references.length, missing_items: missing,
    precision: !missing && predictions.length ? matched / predictions.length : null,
    recall: !missing && references.length ? matched / references.length : null }
  if (missing) return unscored('incomplete', 'unannotated image predictions',
    { numerator: 2 * matched, denominator: predictions.length + references.length, ...details })
  if (predictions.length + references.length === 0) return unscored('not_applicable', 'explicitly empty image reference and output catalogs', details)
  return scored(2 * matched, predictions.length + references.length, details)
}

function citationLegality(run, judgment) {
  const labels = judgment?.citation_legality
  if (run.citations === null || labels == null) return unscored('incomplete', 'missing citation catalog or independently imported legality checks')
  const counts = Object.fromEntries(citationChecks.map(field => [field, {
    passed: labels.checks.filter(item => item[field] === true).length,
    failed: labels.checks.filter(item => item[field] === false).length,
    unknown: run.citations.length - labels.checks.filter(item => item[field] !== null).length,
  }]))
  const valid = labels.checks.filter(item => citationChecks.every(field => item[field] === true)).length
  const details = { checks: counts, references: run.citations, context_sha256: labels.context_sha256,
    evidence_sha256: labels.evidence_sha256, execution: 'imported_checks_not_executed_by_scorer' }
  if (labels.context_sha256 === null || labels.evidence_sha256 === null || Object.values(counts).some(item => item.unknown > 0)) {
    return unscored('incomplete', 'missing citation checks or validation-context/evidence binding',
      { numerator: valid, denominator: run.citations.length, ...details })
  }
  return scored(valid, run.citations.length, details)
}

function sceneMetrics(scene, run, gold, { extended, images, synthetic }) {
  const result = {}
  const normalize = extended ? normalizeLongTranscript : normalizeTranscript
  for (const name of extended ? extendedMetrics : metrics) {
    const family = families[name]
    if (!scene.metrics.includes(family)) result[name] = unscored('not_applicable', 'not declared for this scene')
    else if (!run || run.status === 'not_run') result[name] = unscored('not_run', 'scene/variant not executed')
    else if (run.status !== 'success') result[name] = unscored('execution_failed', run.status)
    else if (!gold) result[name] = unscored('incomplete', 'missing gold/annotation')
    else if (extended && !synthetic && family === 'asr' && scene.audio?.sha256 == null) {
      result[name] = unscored('incomplete', 'missing original audio identity; transcript text is not audio material')
    }
  }
  if (!result.cer) {
    if (run.transcript === null || gold.reference_text === null) result.cer = unscored('incomplete', 'missing hypothesis or reference')
    else {
      const errors = (extended ? longCharacterErrors : characterErrors)(gold.reference_text, run.transcript)
      result.cer = scored(errors.errors, errors.reference_characters, errors)
    }
  }
  if (!result.terms) {
    if (run.transcript === null || gold.reference_text === null || gold.terms === null) result.terms = unscored('incomplete', 'missing hypothesis, reference or terminology annotation')
    else if (gold.terms.length === 0) result.terms = unscored('not_applicable', 'explicitly no annotated terms')
    else {
      const reference = normalize(gold.reference_text), hypothesis = normalize(run.transcript)
      const terms = gold.terms.map((term, index) => {
        const normalized = normalize(term)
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
  if (extended) {
    if (!result.citation_legality) result.citation_legality = citationLegality(run, judgment)
    for (const name of ['image_entities', 'image_relations', 'image_answers']) {
      if (result[name]) continue
      const missing = scene.images.filter(image => image.sha256 === null || !images.has(image.sha256)).map(image => image.id)
      if (missing.length) result[name] = unscored('incomplete', 'missing bound binary image bytes', { missing_images: missing })
      else if (run.image === null || gold.image === null || judgment?.image == null) {
        result[name] = unscored('incomplete', 'missing independent image catalogs or judgments')
      } else if (name === 'image_entities') {
        result[name] = imageMatches(run.image.entity_ids, gold.image.entity_ids, judgment.image.entities)
      } else if (name === 'image_relations') {
        result[name] = imageMatches(run.image.relation_ids, gold.image.relation_ids, judgment.image.relations)
      } else if (gold.image.question_ids === null || judgment.image.answers === null) {
        result[name] = unscored('incomplete', 'missing image questions or independent human answer labels')
      } else {
        const correct = judgment.image.answers.filter(item => item.correct).length
        const missing = gold.image.question_ids.length - judgment.image.answers.length
        const details = { missing_items: missing, output_answers: run.image.answer_ids.length,
          unmapped_output_answers: run.image.answer_ids.length - judgment.image.answers.filter(item => item.answer_id !== null).length }
        result[name] = missing ? unscored('incomplete', 'unannotated image questions',
          { numerator: correct, denominator: gold.image.question_ids.length, ...details })
          : gold.image.question_ids.length + run.image.answer_ids.length === 0
            ? unscored('not_applicable', 'explicitly no image questions or answers', details)
            : scored(correct, gold.image.question_ids.length, details)
      }
    }
  }
  return result
}

function summarizeMetrics(rows, names) {
  return Object.fromEntries(names.map(name => {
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

function summarizeRows(rows, observations, variants, names) {
  return Object.fromEntries(variants.map(variant => {
    const selected = rows.filter(row => row.variant === variant.id), imported = observations.filter(row => row.variant === variant.id)
    return [variant.id, { expected_records: selected.length,
      statuses: Object.fromEntries(statuses.map(status => [status, selected.filter(row => row.status === status).length])),
      metrics: summarizeMetrics(selected, names), ledger: ledger(imported),
      ledger_by_status: Object.fromEntries(statuses.filter(status => status !== 'not_run').map(status => [status, ledger(imported.filter(row => row.status === status))])) }]
  }))
}

function compareVariants(scenes, variants, observations, summaries, names) {
  const runs = new Map(observations.map(row => [key(row.scene_id, row.variant), row]))
  const reasons = []
  if (!summaries.B0 || !summaries.B1) reasons.push('both B0 and B1 must be declared')
  if (summaries.B0 && summaries.B1 && variants[0].model !== variants[1].model) reasons.push('model identities differ')
  if (!scenes.length) reasons.push('no scenes in this stratum')
  let alignedPairs = 0
  for (const scene of scenes) {
    const b0 = runs.get(key(scene.id, 'B0')), b1 = runs.get(key(scene.id, 'B1'))
    if (!b0 || !b1 || b0.status !== 'success' || b1.status !== 'success') reasons.push(`${scene.id}: missing or unsuccessful pair`)
    else if (b0.condition_sha256 === null || b0.condition_sha256 !== b1.condition_sha256) reasons.push(`${scene.id}: missing or unequal condition identity`)
    else alignedPairs++
  }
  const comparison = { status: !scenes.length ? 'not_applicable' : reasons.length ? 'not_comparable' : 'aligned', expected_pairs: scenes.length,
    matching_scene_condition_pairs: alignedPairs, reasons, metrics: {} }
  for (const name of names) {
    const before = summaries.B0?.metrics[name], after = summaries.B1?.metrics[name]
    const comparable = reasons.length === 0 && before.status === 'scored' && after.status === 'scored'
    comparison.metrics[name] = { status: comparable ? 'compared' : 'unavailable',
      direction: name === 'cer' ? 'lower_is_better' : 'higher_is_better',
      b0_micro: comparable ? before.micro : null, b1_micro: comparable ? after.micro : null,
      delta_b1_minus_b0: comparable ? after.micro - before.micro : null,
      macro_delta_b1_minus_b0: comparable ? after.macro - before.macro : null }
  }
  return comparison
}

function audioLength(scene) {
  if (scene.audio === null && scene.modality !== 'audio' && !scene.metrics.includes('asr')) return 'not_audio'
  if (scene.audio === null && !['audio', 'multimodal'].includes(scene.modality)) return 'not_audio'
  const duration = scene.audio?.duration_ms
  if (duration == null) return 'unknown'
  if (duration >= 60000 && duration <= 300000) return 'short_1_to_5_minutes'
  if (duration >= 900000 && duration <= 1800000) return 'long_15_to_30_minutes'
  return 'outside_target_ranges'
}

function stratify(manifest, observations, rows, names) {
  const axes = {
    group: { values: QUALITY_GROUPS, select: scene => scene.group },
    split: { values: ['development', 'test'], select: scene => scene.split },
    modality: { values: modalities, select: scene => scene.modality },
    source_group: { values: [...new Set(manifest.scenes.map(scene => scene.source_group))].sort(), select: scene => scene.source_group },
    audio_length: { values: ['short_1_to_5_minutes', 'long_15_to_30_minutes', 'outside_target_ranges', 'unknown', 'not_audio'], select: audioLength },
    audio_clarity: { values: ['clear', 'noisy', 'unknown', 'not_audio'],
      select: scene => audioLength(scene) === 'not_audio' ? 'not_audio' : scene.audio?.clarity ?? 'unknown' },
  }
  return Object.fromEntries(Object.entries(axes).map(([axis, { values, select }]) => [axis, Object.fromEntries(values.map(value => {
    const scenes = manifest.scenes.filter(scene => select(scene) === value), ids = new Set(scenes.map(scene => scene.id))
    const imported = observations.filter(row => ids.has(row.scene_id)), selected = rows.filter(row => ids.has(row.scene_id))
    const summaries = summarizeRows(selected, imported, manifest.variants, names)
    return [value, { independent_scene_records: scenes.length, summaries,
      comparison: compareVariants(scenes, manifest.variants, imported, summaries, names) }]
  }))]))
}

export function scoreQuality(manifest, observations, gold, imageBinding) {
  validate(manifest, observations, gold)
  const extended = manifest.schema_version !== QUALITY_VERSION, names = extended ? extendedMetrics : metrics
  const syntheticReference = manifest.schema_version === QUALITY_VERSION_SYNTHETIC
  check(extended || imageBinding === undefined, 'images', 'binary image bindings require version 2 or the synthetic-reference profile')
  const imageRecords = boundQualityImages(imageBinding), images = new Map(imageRecords.map(image => [image.sha256, image]))
  if (extended) {
    for (const bound of imageRecords) check(manifest.scenes.some(scene => scene.images.some(image =>
      image.sha256 === bound.sha256 && image.media_type === bound.media_type)), 'images', 'bound image not declared in manifest')
    for (const image of manifest.scenes.flatMap(scene => scene.images)) {
      if (images.has(image.sha256)) check(images.get(image.sha256).media_type === image.media_type, 'images', 'image type mismatch')
    }
  }
  const runs = new Map(observations.map(row => [key(row.scene_id, row.variant), row]))
  const answers = new Map(gold.map(row => [row.scene_id, row]))
  let alignmentWork = 0
  if (extended) {
    for (const run of observations) {
      const scene = manifest.scenes.find(scene => scene.id === run.scene_id), answer = answers.get(run.scene_id)
      if (run.status !== 'success' || !scene.metrics.includes('asr') || run.transcript === null || answer?.reference_text == null) continue
      if (manifest.dataset.kind !== 'synthetic_vectors' && scene.audio?.sha256 == null) continue
      alignmentWork += alignmentBounds([...normalizeLongTranscript(answer.reference_text)].length,
        [...normalizeLongTranscript(run.transcript)].length).alignment_word_work
    }
    check(alignmentWork <= LONG_TRANSCRIPT_LIMITS.batch_alignment_word_work, 'transcript batch',
      'CER alignment work exceeds 536870912 bounded word-work units; no text was truncated or scored')
  }
  const rows = manifest.variants.flatMap(variant => manifest.scenes.map(scene => {
    const run = runs.get(key(scene.id, variant.id)), annotation = answers.get(scene.id)
    return { scene_id: scene.id, variant: variant.id, source_group: scene.source_group, split: scene.split, modality: scene.modality,
      input_sha256: scene.input_sha256, condition_sha256: run?.condition_sha256 ?? null, output_sha256: run?.output_sha256 ?? null,
      annotation: annotation ? { id: annotation.annotation_id, version: annotation.annotation_version, provenance: annotation.provenance,
        ...(syntheticReference ? { reference_origin: structuredClone(annotation.reference_origin) } : {}) } : null,
      ...(syntheticReference ? { execution: structuredClone(run?.execution ?? null) } : {}),
      input_missing: scene.input_sha256 === null, status: run?.status ?? 'not_run',
      metrics: sceneMetrics(scene, run, annotation, { extended, images, synthetic: manifest.dataset.kind === 'synthetic_vectors' }),
      ...(extended ? { group: scene.group, audio: structuredClone(scene.audio),
        image_materials: scene.images.map(image => ({ ...image, state: image.sha256 === null ? 'missing_identity'
          : images.has(image.sha256) ? 'bound_binary' : 'missing_bytes' })) } : {}) }
  }))
  const summaries = summarizeRows(rows, observations, manifest.variants, names)
  const comparison = compareVariants(manifest.scenes, manifest.variants, observations, summaries, names)
  const complete = Object.values(summaries).every(summary => Object.values(summary.metrics).every(metric => metric.status !== 'incomplete')
    && summary.statuses.success === summary.expected_records && ledgerComplete(summary.ledger))
    && rows.every(row => row.condition_sha256 !== null)
  return {
    schema_version: manifest.schema_version, purpose: 'offline_scoring_of_supplied_observations',
    outcome: complete ? 'scored' : 'incomplete', formal_acceptance: 'not_evaluated',
    executions_by_this_scorer: { quality_scenes: 0, provider_calls: 0 },
    identity: structuredClone({ experiment_id: manifest.experiment_id, protocol: manifest.protocol, dataset: manifest.dataset, variants: manifest.variants }),
    input_scene_records: manifest.scenes.length, missing_material_records: manifest.scenes.filter(scene => scene.input_sha256 === null).length,
    summaries, scenes: rows, comparison,
    ...(syntheticReference ? { reference_profile: {
      id: 'ai_authored_synthetic_reference_v1', semantic_judgments: 'not_supplied', human_provenance_created: false,
      mechanical_metrics: ['cer', 'terms', 'plan', 'citation_legality'],
      standalone_local_asr_variant: 'LOCAL_ASR',
      execution_binding: 'Retained receipt/source/output identities and the exact supplied scoring projection; declarations are not independent execution proof.',
    } } : {}),
    normalization: 'Unicode NFC; remove Unicode White_Space; preserve case/punctuation; Unicode code points, not UTF-16 or grapheme clusters',
    boundaries: ['Human semantic labels are supplied annotations, never string matching or model self-grading',
      'Terms count exact normalized non-overlapping occurrences per target, not semantic or word recognition',
      'Plan checks are supplied deterministic evidence; this scorer neither executes nor authorizes a plan',
      'Unknown values remain null; reserved/settled/pending currencies and token categories are not added together',
      'Subset metrics are labeled; strict micro/macro remain null if any applicable scene is unscored',
      'Source hashes bind input bytes, not proof of material consent, truth of annotations, model execution or protocol freezing',
      ...(syntheticReference ? [
        'AI-authored references and TTS scripts remain AI-authored; human review is separately declared and may be false or unknown',
        'Semantic support, coverage and image judgments remain unavailable in this mechanical profile, not inferred from text matches',
        'Actual provider/local-ASR observations cannot be synthetic_vectors or deterministic fixture credits; an unknown failed execution kind stays null',
        'LOCAL_ASR is a standalone recognition observation, not a B0/B1 baseline, an OfferFlow product run or a new member of an existing dataset',
      ] : []),
      ...(extended ? [
        'Image scores require bound binary PNG/JPEG and declared independent human labels; envelope checks are not pixel decoding or semantic grading',
        'Citation checks are imported decisions bound to output reference digests, validation context and evidence; no permission/resource validator is executed',
        'Audio duration/clarity are supplied metadata, never inferred from transcript length or measured by this scorer',
        'Strata retain their declared scene populations, failed/missing records and unknown resource accounting; strata are not additional independent scenes',
        'One observation per scene/variant; repeated runs need separate experiment identities and are not pooled or counted as new scenes',
      ] : [])],
    ...(extended ? { independent_scene_records: manifest.scenes.length, expected_observation_records: rows.length,
      provided_observation_records: observations.length,
      missing_image_scene_records: manifest.scenes.filter(scene => scene.metrics.includes('image')
        && scene.images.some(image => image.sha256 === null || !images.has(image.sha256))).length,
      resource_bounds: { text: LONG_TRANSCRIPT_LIMITS, images: IMAGE_LIMITS, admitted_alignment_word_work: alignmentWork },
      bound_images: imageRecords, strata: stratify(manifest, observations, rows, names) } : {}),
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

export async function scoreQualityFiles({ manifestFile, runsFile, goldFile, output, imagesDirectory }) {
  const [manifest, runs, gold] = await Promise.all([manifestFile, runsFile, goldFile].map(boundedText))
  let metadata
  try { metadata = JSON.parse(manifest.text) }
  catch (error) {
    if (!(error instanceof SyntaxError)) throw error
    throw new ContractError(location(manifestFile), 'malformed manifest JSON')
  }
  const entries = (source, name) => source === '' ? [] : parseJsonl(source, name).map(entry => entry.value)
  const observations = entries(runs.text, runsFile), annotations = entries(gold.text, goldFile)
  validate(metadata, observations, annotations)
  check(imagesDirectory === undefined || metadata.schema_version !== QUALITY_VERSION, 'images', '--images requires version 2 or the synthetic-reference profile')
  const imageBinding = metadata.schema_version !== QUALITY_VERSION
    ? await loadQualityImages(metadata.scenes.filter(scene => scene.metrics.includes('image')).flatMap(scene => scene.images), imagesDirectory)
    : undefined
  const result = scoreQuality(metadata, observations, annotations, imageBinding)
  const sources = await Promise.all(['quality.mjs', 'quality-text.mjs', 'quality-images.mjs', 'contracts.mjs', 'cli.mjs'].map(async name =>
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
