import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { mkdir, mkdtemp, readFile, readdir, rm, stat, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { sha256 } from './contracts.mjs'
import { characterErrors, normalizeTranscript, QUALITY_VERSION, scoreQuality, scoreQualityFiles } from './quality.mjs'

const root = fileURLToPath(new URL('../', import.meta.url))
const identity = name => sha256(name)
function vectors() {
  const manifest = {
    schema_version: QUALITY_VERSION, experiment_id: 'scorer-vectors',
    protocol: { id: 'test-protocol', sha256: identity('synthetic protocol'), frozen: false },
    dataset: { id: 'two-synthetic-vectors', sha256: identity('synthetic inputs'), kind: 'synthetic_vectors' },
    variants: ['B0', 'B1'].map(id => ({ id, model: 'synthetic/no-provider', config_sha256: identity(id) })),
    scenes: ['SHORT', 'LONG'].map(id => ({ id, input_sha256: identity(id), source_group: 'synthetic-unit',
      split: 'development', modality: 'synthetic_text', metrics: ['asr', 'review', 'plan'] })),
  }
  const observations = manifest.variants.flatMap(variant => manifest.scenes.map(scene => ({
    schema_version: QUALITY_VERSION, scene_id: scene.id, variant: variant.id, input_sha256: scene.input_sha256,
    condition_sha256: identity('same-model-material-tools-budget-cache-environment'), output_sha256: identity(`${scene.id}/${variant.id}`),
    status: 'success', error_code: null, provider_attempts: 0,
    transcript: scene.id === 'SHORT' ? 'a' : 'Java Java',
    factual_claim_ids: scene.id === 'SHORT' ? ['C1'] : ['C1', 'C2', 'C3'],
    plan: { task_count: 1, checks: [{ id: 'no_overlap', passed: true, evidence_sha256: identity('synthetic deterministic evidence') }] },
    usage: { input_tokens: 0, output_tokens: 0, cached_input_tokens: 0, reasoning_tokens: 0, other_tokens: 0 },
    cost: { currency: 'DEMO_CREDIT', reserved: '0', settled: '0', pending: '0' },
    latency: { queue_ms: 0, parse_ms: 0, agent_ms: 0, human_wait_ms: 0, total_ms: scene.id === 'SHORT' ? 100 : 200 },
  })))
  const gold = manifest.scenes.map(scene => ({
    schema_version: QUALITY_VERSION, scene_id: scene.id, input_sha256: scene.input_sha256,
    annotation_id: `annotation-${scene.id}`, annotation_version: 'v1', provenance: 'synthetic_test_vector',
    reference_text: scene.id === 'SHORT' ? 'ab' : 'Java Java Java', terms: scene.id === 'SHORT' ? [] : ['Java'],
    key_point_ids: scene.id === 'SHORT' ? ['P1'] : ['P1', 'P2', 'P3'], plan_criterion_ids: ['no_overlap'],
    judgments: manifest.variants.map(variant => ({
      variant: variant.id, output_sha256: identity(`${scene.id}/${variant.id}`),
      support: (scene.id === 'SHORT' ? ['C1'] : ['C1', 'C2', 'C3']).map((claim_id, index) =>
        ({ claim_id, verdict: index === 0 ? 'supported' : index === 1 ? 'contradicted' : 'insufficient_evidence' })),
      coverage: (scene.id === 'SHORT' ? ['P1'] : ['P1', 'P2', 'P3']).map((point_id, index) => ({ point_id, covered: index === 0 })),
    })),
  }))
  return { manifest, observations, gold }
}
const score = batch => scoreQuality(batch.manifest, batch.observations, batch.gold)
async function temporary(action) {
  await mkdir(join(root, '.cache'), { recursive: true })
  const directory = await mkdtemp(join(root, '.cache/quality-test-'))
  try { return await action(directory) }
  finally { await rm(directory, { recursive: true, force: false }) }
}
async function files(directory, batch) {
  const paths = { manifestFile: join(directory, 'manifest.json'), runsFile: join(directory, 'runs.jsonl'), goldFile: join(directory, 'gold.jsonl') }
  await writeFile(paths.manifestFile, JSON.stringify(batch.manifest))
  for (const [file, value] of [[paths.runsFile, batch.observations], [paths.goldFile, batch.gold]]) {
    await writeFile(file, value.map(item => JSON.stringify(item)).join('\n') + (value.length ? '\n' : ''))
  }
  return paths
}
function cli(paths, output, extra = []) {
  return spawnSync(process.execPath, ['evals/cli.mjs', 'score', '--manifest', paths.manifestFile,
    '--runs', paths.runsFile, '--gold', paths.goldFile, '--out', output, ...extra],
  { cwd: root, encoding: 'utf8', timeout: 10000, maxBuffer: 1024 * 1024 })
}

test('CER uses NFC and Unicode code points; empty outputs, empty references and insertions are not clamped', () => {
  assert.equal(normalizeTranscript(' e\u0301\tA，\n'), 'éA，')
  assert.equal(characterErrors('你好🙂', '你好🙃').errors, 1)
  assert.equal(characterErrors('你好🙂', '你好🙃').reference_characters, 3)
  assert.equal(characterErrors('A，', 'a,').errors, 2)
  assert.equal(characterErrors('ab', '').errors, 2)
  assert.equal(characterErrors('', 'abc').errors, 3)
  const batch = vectors()
  batch.observations[0].transcript = 'abxxxxx'
  assert.equal(score(batch).scenes[0].metrics.cer.value, 2.5)
  batch.gold[0].reference_text = ''
  assert.equal(score(batch).scenes[0].metrics.cer.value, null)
  assert.equal(score(batch).summaries.B0.metrics.cer.status, 'incomplete')
  assert.throws(() => normalizeTranscript('a'.repeat(2001)), /exceeds 2000/)
  assert.throws(() => normalizeTranscript('\ud800'), /well-formed Unicode/)
})

test('micro and macro denominators differ; repeated terms are occurrence counts, not substring semantics', () => {
  const result = score(vectors()), metrics = result.summaries.B0.metrics
  assert.equal(metrics.cer.micro, 5 / 14)
  assert.equal(metrics.cer.macro, (1 / 2 + 4 / 12) / 2)
  assert.equal(metrics.support.micro, 2 / 4)
  assert.equal(metrics.support.macro, (1 + 1 / 3) / 2)
  assert.equal(metrics.coverage.micro, 2 / 4)
  assert.equal(metrics.terms.micro, 2 / 3)
  assert.equal(metrics.terms.states.not_applicable, 1)
  assert.deepEqual(result.scenes[1].metrics.terms.terms[0],
    { index: 0, reference_occurrences: 3, hypothesis_occurrences: 2, matched_occurrences: 2 })
  assert.equal(result.outcome, 'scored')
  assert.equal(result.formal_acceptance, 'not_evaluated')
})

test('human labels, not text matches, decide support and coverage; missing labels do not imply false or success', () => {
  const batch = vectors()
  batch.gold[1].judgments[0].support.pop()
  batch.gold[1].judgments[0].coverage.pop()
  const result = score(batch)
  assert.equal(result.scenes[1].metrics.support.value, null)
  assert.equal(result.scenes[1].metrics.support.denominator, 3)
  assert.equal(result.scenes[1].metrics.support.missing_items, 1)
  assert.equal(result.summaries.B0.metrics.support.micro, null)
  assert.equal(result.summaries.B0.metrics.support.scored_subset.micro, 1)
  assert.equal(result.summaries.B0.metrics.support.expected_records, 2)
  assert.equal(result.summaries.B0.metrics.coverage.micro, null)
  assert.equal(result.outcome, 'incomplete')
  batch.gold[0].provenance = 'model'
  assert.throws(() => score(batch), /unsupported value/)
})

test('empty plans cannot pass merely because overlap checks pass; missing evidence remains incomplete', () => {
  const batch = vectors()
  batch.observations[0].plan.task_count = 0
  assert.equal(score(batch).scenes[0].metrics.plan.value, 0)
  batch.observations[0].plan.checks[0].passed = null
  batch.observations[0].plan.checks[0].evidence_sha256 = null
  assert.equal(score(batch).scenes[0].metrics.plan.value, null)
  batch.observations[0].plan.checks[0].passed = true
  assert.throws(() => score(batch), /expected SHA256/)
})

test('failed/refused/timeout/cancelled observations retain denominators, usage, money and censored latency', () => {
  for (const status of ['failed', 'refused', 'timeout', 'cancelled']) {
    const batch = vectors(), run = batch.observations[0]
    run.status = status; run.error_code = 'SYNTHETIC_FAILURE'
    run.provider_attempts = 2; run.usage.input_tokens = 7; run.cost.settled = '0.100001'; run.latency.total_ms = 2500
    const result = score(batch), summary = result.summaries.B0
    assert.equal(summary.statuses[status], 1)
    assert.equal(summary.metrics.cer.expected_records, 2)
    assert.equal(summary.metrics.cer.states.execution_failed, 1)
    assert.equal(summary.metrics.cer.micro, null)
    assert.equal(summary.ledger_by_status[status].provider_attempts.total, 2)
    assert.equal(summary.ledger_by_status[status].usage.input_tokens.total, 7)
    assert.equal(summary.ledger.cost.by_currency.DEMO_CREDIT.settled.total, '0.100001')
    assert.equal(summary.ledger.latency.total_ms.percentiles.p95, 2500)
    assert.equal(result.comparison.status, 'not_comparable')
    assert.equal(result.comparison.metrics.cer.delta_b1_minus_b0, null)
  }
})

test('unknown and mixed-currency money never become zero or a cross-currency total', () => {
  const batch = vectors()
  batch.observations[0].cost = { currency: 'CNY', reserved: '0.2', settled: '0.100001', pending: null }
  batch.observations[1].cost = { currency: 'USD', reserved: '0.1', settled: '0.000002', pending: '0' }
  batch.observations[0].usage.other_tokens = null
  batch.observations[0].latency.agent_ms = null
  let result = score(batch), ledger = result.summaries.B0.ledger
  assert.deepEqual(Object.keys(ledger.cost.by_currency), ['CNY', 'USD'])
  assert.equal(ledger.cost.by_currency.CNY.settled.total, '0.100001')
  assert.equal(ledger.cost.by_currency.CNY.pending.total, null)
  assert.equal(ledger.usage.other_tokens.total, null)
  assert.equal(ledger.usage.other_tokens.unknown_records, 1)
  assert.equal(ledger.latency.agent_ms.percentiles.p95, null)
  assert.equal(result.outcome, 'incomplete')
  batch.observations[1].cost = null
  ledger = score(batch).summaries.B0.ledger
  assert.equal(ledger.cost.unknown_currency_records, 1)
  assert.equal(ledger.cost.by_currency.CNY.settled.total, null)
  assert.equal(ledger.cost.by_currency.CNY.settled.known_subtotal, '0.100001')
})

test('missing executions and material hashes stay visible; absent B0 cannot yield an improvement', () => {
  const batch = vectors()
  batch.observations = batch.observations.filter(row => row.variant === 'B1')
  batch.gold.forEach(row => { row.judgments = row.judgments.filter(item => item.variant === 'B1') })
  let result = score(batch)
  assert.equal(result.summaries.B0.statuses.not_run, 2)
  assert.equal(result.summaries.B0.metrics.support.micro, null)
  assert.equal(result.comparison.status, 'not_comparable')
  assert.equal(result.comparison.metrics.coverage.delta_b1_minus_b0, null)
  batch.observations = []; batch.gold = []; batch.manifest.scenes[0].input_sha256 = null
  result = score(batch)
  assert.equal(result.missing_material_records, 1)
  assert.equal(result.summaries.B1.statuses.not_run, 2)
  assert.equal(result.outcome, 'incomplete')
})

test('comparison requires the same scene/input/model/conditions, not only two baseline names', () => {
  const batch = vectors()
  batch.observations[2].transcript = 'ab'
  let result = score(batch)
  assert.equal(result.comparison.status, 'aligned')
  assert.equal(result.comparison.metrics.cer.b0_micro, 5 / 14)
  assert.equal(result.comparison.metrics.cer.b1_micro, 4 / 14)
  assert.equal(result.comparison.metrics.cer.direction, 'lower_is_better')
  batch.observations[2].condition_sha256 = identity('different budget')
  assert.equal(score(batch).comparison.metrics.cer.delta_b1_minus_b0, null)
  batch.observations[2].input_sha256 = identity('different material')
  assert.throws(() => score(batch), /input identity mismatch/)
  batch.observations[2].input_sha256 = batch.manifest.scenes[0].input_sha256
  batch.observations[2].condition_sha256 = batch.observations[0].condition_sha256
  batch.manifest.variants[1].model = 'different/model'
  assert.equal(score(batch).comparison.status, 'not_comparable')
})

test('mismatched output annotations, duplicate records, unsupported fields and invalid terms fail explicitly', () => {
  let batch = vectors()
  batch.gold[0].judgments[0].output_sha256 = identity('different output')
  assert.throws(() => score(batch), /bind an observed output/)
  batch = vectors(); batch.observations.push(batch.observations[0])
  assert.throws(() => score(batch), /duplicate identifier/)
  batch = vectors(); batch.observations[0].automatic_grade = 1
  assert.throws(() => score(batch), /unsupported field/)
  batch = vectors(); batch.gold[1].terms = ['not in reference']
  assert.throws(() => score(batch), /term absent/)
})

test('CLI writes a private source-bound report without copying gold/reference text or executing scenes', async () => temporary(async directory => {
  const batch = vectors(), paths = await files(directory, batch), output = join(directory, 'scored')
  const child = cli(paths, output)
  assert.equal(child.status, 0, child.stderr)
  const receipt = JSON.parse(child.stdout), reportBytes = await readFile(join(output, 'report.json'))
  assert.equal(receipt.report_sha256, sha256(reportBytes))
  assert.equal(receipt.quality_scenes_executed, 0); assert.equal(receipt.provider_calls, 0)
  assert.deepEqual(await readdir(output), ['report.json'])
  assert.equal((await stat(output)).mode & 0o777, 0o700)
  assert.equal((await stat(join(output, 'report.json'))).mode & 0o777, 0o600)
  const report = JSON.parse(reportBytes)
  for (const input of report.input_files) assert.equal(input.sha256, sha256(await readFile(input.file)))
  for (const input of report.scorer_sources) assert.equal(input.sha256, sha256(await readFile(join(root, input.file))))
  assert.equal(report.identity.dataset.kind, 'synthetic_vectors')
  assert.ok(!reportBytes.toString().includes('Java Java Java'))
  assert.equal(cli(paths, output).status, 1)
  assert.equal(sha256(await readFile(join(output, 'report.json'))), receipt.report_sha256)
}))

test('CLI missing-data exit 2 retains an incomplete report; malformed/oversized inputs create no output', async () => temporary(async directory => {
  const batch = vectors(); batch.observations = []; batch.gold = []
  const paths = await files(directory, batch), output = join(directory, 'incomplete')
  const child = cli(paths, output)
  assert.equal(child.status, 2, child.stderr)
  assert.equal(JSON.parse(child.stdout).outcome, 'incomplete')
  const report = JSON.parse(await readFile(join(output, 'report.json')))
  assert.equal(report.summaries.B0.statuses.not_run, 2)
  assert.equal(report.summaries.B0.metrics.cer.micro, null)
  await writeFile(paths.runsFile, '{bad\n')
  let bad = join(directory, 'bad')
  assert.equal(cli(paths, bad).status, 1)
  await assert.rejects(() => stat(bad), { code: 'ENOENT' })
  await writeFile(paths.runsFile, '\uFEFF{}\n')
  bad = join(directory, 'bom')
  await assert.rejects(() => scoreQualityFiles({ ...paths, output: bad }), /malformed JSON/)
  await assert.rejects(() => stat(bad), { code: 'ENOENT' })
  await writeFile(paths.runsFile, 'x'.repeat(2 * 1024 * 1024 + 1))
  bad = join(directory, 'large')
  await assert.rejects(() => scoreQualityFiles({ ...paths, output: bad }), /exceeds 2 MiB/)
  await assert.rejects(() => stat(bad), { code: 'ENOENT' })
  await assert.rejects(() => scoreQualityFiles({ ...paths, runsFile: directory, output: join(directory, 'directory-input') }),
    /expected a regular input file/)
  assert.equal(cli(paths, join(directory, 'invalid-option'), ['--unknown', 'value']).status, 1)
}))
