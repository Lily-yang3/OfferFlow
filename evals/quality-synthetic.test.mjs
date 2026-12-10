import assert from 'node:assert/strict'
import { mkdir, mkdtemp, readFile, readdir, rm, stat, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { sha256 } from './contracts.mjs'
import { QUALITY_VERSION, QUALITY_VERSION_V2, QUALITY_VERSION_SYNTHETIC, qualityObservationDigest,
  scoreQuality, scoreQualityFiles } from './quality.mjs'

const root = fileURLToPath(new URL('../', import.meta.url))
// Fabricated contract-test records, never collected observations or model-quality evidence.
function fixture() {
  const scene = { id: 'SAMPLE', input_sha256: sha256('test audio bytes'), source_group: 'test-source',
    split: 'development', modality: 'audio', group: 'standard_review', metrics: ['asr', 'review', 'plan', 'citations'],
    audio: { sha256: sha256('test audio bytes'), duration_ms: 1000, clarity: 'unknown' }, images: [] }
  const manifest = { schema_version: QUALITY_VERSION_SYNTHETIC, experiment_id: 'synthetic-profile-contract-test',
    protocol: { id: 'test-protocol', sha256: sha256('test protocol'), frozen: false },
    dataset: { id: 'test-records', sha256: sha256('test inputs'), kind: 'scene_observations' },
    variants: [{ id: 'B1', model: 'declared-provider/model', config_sha256: sha256('test model configuration') }], scenes: [scene] }
  const context = sha256('test validation context'), reference = 'cache retry!'
  const row = { schema_version: QUALITY_VERSION_SYNTHETIC, scene_id: scene.id, variant: 'B1', input_sha256: scene.input_sha256,
    condition_sha256: sha256('test conditions'), output_sha256: sha256('test original output bytes'),
    status: 'success', error_code: null, provider_attempts: 1, transcript: 'cache retry', factual_claim_ids: null,
    plan: { task_count: 1, checks: [{ id: 'no_overlap', passed: true, evidence_sha256: sha256('test plan check') }] },
    usage: null, cost: { currency: 'CNY', reserved: '0', settled: null, pending: '0.300000' }, latency: null,
    image: null, citations: [{ id: 'R1', reference_sha256: sha256('test citation') }], citation_context_sha256: context,
    execution: { id: 'EXEC-1', kind: 'actual_provider', source_sha256: sha256('test source'),
      receipt_sha256: sha256('test execution receipt'), model_revision: null, product_integration: true, summary_sha256: null } }
  row.execution.summary_sha256 = qualityObservationDigest(row)
  const gold = { schema_version: QUALITY_VERSION_SYNTHETIC, scene_id: scene.id, input_sha256: scene.input_sha256,
    annotation_id: 'test-ai-reference', annotation_version: 'v1', provenance: 'ai_authored_tts_input',
    reference_origin: { source_sha256: sha256(reference), text_sha256: sha256(reference), human_reviewed: false, semantic_judgments: 'not_supplied' },
    reference_text: reference, terms: ['cache', 'retry'], key_point_ids: null, plan_criterion_ids: ['no_overlap'], image: null,
    judgments: [{ variant: 'B1', output_sha256: row.output_sha256, support: null, coverage: null, image: null,
      citation_legality: { context_sha256: context, evidence_sha256: sha256('test imported citation checks'), checks: [{
        citation_id: 'R1', reference_sha256: sha256('test citation'), resource_valid: true, position_valid: true,
        version_valid: true, permission_valid: true }] } }] }
  return { manifest, observations: [row], gold: [gold] }
}
const score = batch => scoreQuality(batch.manifest, batch.observations, batch.gold)
const bind = row => { row.execution.summary_sha256 = qualityObservationDigest(row) }
function localAsr() {
  const batch = fixture(), row = batch.observations[0], gold = batch.gold[0]
  batch.manifest.variants[0].id = row.variant = 'LOCAL_ASR'
  batch.manifest.variants[0].model = 'declared-on-device/asr'
  batch.manifest.scenes[0].metrics = ['asr']
  row.execution.kind = 'actual_local_asr'; row.execution.product_integration = false
  row.provider_attempts = 0; row.plan = null; row.cost = null; row.citations = null; row.citation_context_sha256 = null
  gold.plan_criterion_ids = null; gold.judgments = []
  bind(row)
  return batch
}

test('legacy human provenance gates remain separate from explicitly AI-authored reference records', () => {
  for (const version of [QUALITY_VERSION, QUALITY_VERSION_V2]) {
    const batch = fixture(), scene = batch.manifest.scenes[0], row = batch.observations[0], gold = batch.gold[0]
    batch.manifest.schema_version = row.schema_version = gold.schema_version = version
    delete row.execution; delete gold.reference_origin
    if (version === QUALITY_VERSION) {
      for (const field of ['group', 'audio', 'images']) delete scene[field]
      scene.metrics = ['asr', 'review', 'plan']
      for (const field of ['image', 'citations', 'citation_context_sha256']) delete row[field]
      delete gold.image
      for (const judgment of gold.judgments) { delete judgment.image; delete judgment.citation_legality }
    }
    assert.throws(() => score(batch), /gold.provenance.*unsupported value/)
  }
  for (const provenance of ['human', 'independent_human', 'synthetic_test_vector', 'model_self_grade']) {
    const batch = fixture()
    batch.gold[0].provenance = provenance
    assert.throws(() => score(batch), /gold.provenance.*unsupported value/)
  }
})

test('the synthetic profile measures bound mechanical observations without fabricating semantic labels or charges', () => {
  const result = score(fixture()), row = result.scenes[0], ledger = result.summaries.B1.ledger
  assert.equal(row.metrics.cer.numerator, 1)
  assert.equal(row.metrics.cer.denominator, 11)
  assert.equal(row.metrics.terms.value, 1)
  assert.equal(row.metrics.plan.value, 1)
  assert.equal(row.metrics.citation_legality.value, 1)
  assert.equal(row.metrics.support.value, null)
  assert.equal(row.metrics.coverage.value, null)
  assert.equal(row.annotation.provenance, 'ai_authored_tts_input')
  assert.equal(row.annotation.reference_origin.human_reviewed, false)
  assert.equal(result.reference_profile.semantic_judgments, 'not_supplied')
  assert.equal(row.execution.kind, 'actual_provider')
  assert.equal(row.execution.model_revision, null)
  assert.equal(ledger.usage.input_tokens.total, null)
  assert.equal(ledger.cost.by_currency.CNY.settled.total, null)
  assert.equal(ledger.cost.by_currency.CNY.pending.total, '0.300000')
  assert.equal(result.outcome, 'incomplete')
  assert.equal(result.formal_acceptance, 'not_evaluated')
  assert.deepEqual(result.executions_by_this_scorer, { quality_scenes: 0, provider_calls: 0 })
  const text = fixture()
  text.manifest.scenes[0].modality = 'text'; text.manifest.scenes[0].audio = null
  text.manifest.scenes[0].metrics = ['review', 'plan', 'citations']
  text.observations[0].transcript = null; bind(text.observations[0])
  text.gold[0].provenance = 'ai_authored_reference'
  text.gold[0].reference_text = null; text.gold[0].reference_origin.text_sha256 = null; text.gold[0].terms = null
  assert.equal(score(text).scenes[0].metrics.plan.value, 1)
  assert.equal(score(text).scenes[0].metrics.support.value, null)
})

test('missing references, unsuccessful observations and unknown execution kinds remain missing or failed', () => {
  const missing = fixture()
  missing.gold[0].reference_text = null; missing.gold[0].reference_origin.text_sha256 = null
  missing.gold[0].reference_origin.human_reviewed = null
  assert.equal(score(missing).scenes[0].metrics.cer.state, 'incomplete')
  assert.equal(score(missing).scenes[0].annotation.reference_origin.human_reviewed, null)
  const failed = fixture(), row = failed.observations[0]
  row.status = 'timeout'; row.error_code = 'RESULT_UNKNOWN'; row.execution.kind = null
  bind(row)
  const result = score(failed)
  assert.equal(result.scenes[0].execution.kind, null)
  assert.equal(result.scenes[0].metrics.cer.state, 'execution_failed')
  assert.equal(result.summaries.B1.metrics.cer.micro, null)
  assert.equal(result.summaries.B1.ledger_by_status.timeout.cost.by_currency.CNY.pending.total, '0.300000')
  failed.observations = []; failed.gold[0].judgments = []
  assert.equal(score(failed).scenes[0].status, 'not_run')
  assert.equal(score(failed).scenes[0].execution, null)
  const unexecuted = localAsr(), absent = unexecuted.observations[0]
  absent.status = 'not_run'
  for (const field of ['condition_sha256', 'output_sha256', 'transcript', 'factual_claim_ids', 'plan', 'usage', 'cost', 'latency',
    'image', 'citations', 'citation_context_sha256', 'execution']) absent[field] = null
  assert.equal(score(unexecuted).scenes[0].metrics.cer.state, 'not_run')
  absent.execution = fixture().observations[0].execution
  assert.throws(() => score(unexecuted), /unexecuted observation cannot claim/)
})

test('actual local ASR has its own identity and never becomes B0/B1, a fixture or a product run', () => {
  const result = score(localAsr()), row = result.scenes[0]
  assert.equal(row.variant, 'LOCAL_ASR')
  assert.equal(row.execution.product_integration, false)
  assert.equal(result.summaries.LOCAL_ASR.ledger.provider_attempts.total, 0)
  assert.equal(result.comparison.status, 'not_comparable')
  assert.equal(result.summaries.B0, undefined)
  for (const kind of ['OFFLINE_FIXTURE', 'synthetic_vectors', 'actual_provider']) {
    const batch = localAsr()
    batch.observations[0].execution.kind = kind
    bind(batch.observations[0])
    assert.throws(() => score(batch), /execution.kind/)
  }
  const integrated = localAsr()
  integrated.observations[0].execution.product_integration = true
  bind(integrated.observations[0])
  assert.throws(() => score(integrated), /execution.kind/)
  const vectors = fixture()
  vectors.manifest.dataset.kind = 'synthetic_vectors'
  assert.throws(() => score(vectors), /dataset.kind/)
  const mixed = localAsr()
  mixed.manifest.variants.push({ ...mixed.manifest.variants[0], id: 'B0' })
  assert.throws(() => score(mixed), /cannot be mixed/)
  const credit = fixture()
  credit.observations[0].cost.currency = 'DEMO_CREDIT'; bind(credit.observations[0])
  assert.throws(() => score(credit), /fixture credit/)
})

test('stale output/reference bindings, repeated execution identities and semantic self-grades are rejected', () => {
  for (const change of [
    row => { row.transcript = 'cache retry!' },
    row => { row.output_sha256 = sha256('replacement output') },
    row => { row.cost.settled = '0' },
    row => { row.execution.receipt_sha256 = sha256('replacement receipt') },
    row => { row.execution.kind = null },
  ]) {
    const batch = fixture()
    change(batch.observations[0])
    assert.throws(() => score(batch), /observation changed after execution binding/)
  }
  const editedReference = fixture()
  editedReference.gold[0].reference_text += ' '
  assert.throws(() => score(editedReference), /reference text changed/)
  const repeated = fixture(), second = structuredClone(repeated.observations[0])
  second.scene_id = 'SECOND'; bind(second)
  repeated.manifest.scenes.push({ ...repeated.manifest.scenes[0], id: 'SECOND' })
  repeated.observations.push(second)
  assert.throws(() => score(repeated), /execution identities.*duplicate/)
  const selfGraded = fixture(), row = selfGraded.observations[0]
  row.factual_claim_ids = ['C1']; bind(row)
  selfGraded.gold[0].judgments[0].support = [{ claim_id: 'C1', verdict: 'supported' }]
  assert.throws(() => score(selfGraded), /does not create human or model-self-graded semantic judgments/)
})

test('the existing file scorer stays offline, preserves new identities and never copies source text into its report', async () => {
  await mkdir(join(root, '.cache'), { recursive: true })
  const directory = await mkdtemp(join(root, '.cache/quality-synthetic-test-')), originalFetch = globalThis.fetch
  try {
    globalThis.fetch = () => { throw new Error('A scorer must not make HTTP requests') }
    const batch = fixture()
    const paths = { manifestFile: join(directory, 'manifest.json'), runsFile: join(directory, 'runs.jsonl'),
      goldFile: join(directory, 'gold.jsonl'), output: join(directory, 'score') }
    await writeFile(paths.manifestFile, JSON.stringify(batch.manifest), { mode: 0o600 })
    await writeFile(paths.runsFile, batch.observations.map(row => JSON.stringify(row)).join('\n') + '\n', { mode: 0o600 })
    await writeFile(paths.goldFile, batch.gold.map(row => JSON.stringify(row)).join('\n') + '\n', { mode: 0o600 })
    const result = await scoreQualityFiles(paths), report = JSON.parse(await readFile(result.report, 'utf8'))
    assert.equal(result.exit_code, 2)
    assert.equal(report.schema_version, QUALITY_VERSION_SYNTHETIC)
    assert.equal(report.scenes[0].execution.summary_sha256, qualityObservationDigest(batch.observations[0]))
    assert.equal(report.input_files[2].sha256, sha256(await readFile(paths.goldFile)))
    assert.equal(report.scorer_sources.some(item => item.file === 'evals/quality-text.mjs'), true)
    assert.equal(report.scorer_sources.some(item => item.file === 'evals/quality-images.mjs'), true)
    assert.doesNotMatch(JSON.stringify(report), /cache retry/)
    assert.deepEqual(await readdir(paths.output), ['report.json'])
    assert.equal((await stat(paths.output)).mode & 0o777, 0o700)
    assert.equal((await stat(result.report)).mode & 0o777, 0o600)
    await assert.rejects(() => scoreQualityFiles(paths), /EEXIST/)
  } finally {
    globalThis.fetch = originalFetch
    await rm(directory, { recursive: true, force: false })
  }
})
