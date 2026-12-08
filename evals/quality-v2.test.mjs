import assert from 'node:assert/strict'
import { spawnSync } from 'node:child_process'
import { mkdir, mkdtemp, readFile, readdir, rm, stat, symlink, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { test } from 'node:test'
import { fileURLToPath } from 'node:url'
import { sha256 } from './contracts.mjs'
import { characterErrors, QUALITY_VERSION_V2, scoreQuality, scoreQualityFiles } from './quality.mjs'
import { alignmentBounds, LONG_TRANSCRIPT_LIMITS, longCharacterErrors, normalizeLongTranscript } from './quality-text.mjs'
import { bindQualityImages, boundQualityImages, IMAGE_LIMITS } from './quality-images.mjs'

const root = fileURLToPath(new URL('../', import.meta.url))
const pixel = Buffer.from('iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAYAAAAfFcSJAAAADUlEQVR4nGNgYGD4DwABBAEAX+XDSwAAAABJRU5ErkJggg==', 'base64')
const image = { id: 'synthetic-pixel', sha256: sha256(pixel), media_type: 'image/png' }
const context = sha256('synthetic permission-check context')

// All catalogs, labels and audio-duration metadata below are synthetic tool vectors.
function vectors() {
  const manifest = {
    schema_version: QUALITY_VERSION_V2, experiment_id: 'synthetic-v2-vectors',
    protocol: { id: 'synthetic-v2', sha256: sha256('unfrozen synthetic protocol'), frozen: false },
    dataset: { id: 'two-tool-vectors', sha256: sha256('synthetic vector inputs'), kind: 'synthetic_vectors' },
    variants: ['B0', 'B1'].map(id => ({ id, model: 'synthetic/no-provider', config_sha256: sha256(id) })),
    scenes: [
      { id: 'SOUND', input_sha256: sha256('synthetic sound input identity'), source_group: 'synthetic-audio-source',
        split: 'development', modality: 'audio', group: 'standard_review', metrics: ['asr', 'review', 'citations'],
        audio: { sha256: sha256('synthetic audio identity, not an actual recording'), duration_ms: 1200000, clarity: 'noisy' }, images: [] },
      { id: 'IMAGE', input_sha256: sha256('synthetic image input identity'), source_group: 'synthetic-image-source',
        split: 'test', modality: 'image', group: 'image_decisive', metrics: ['image'], audio: null, images: [image] },
    ],
  }
  const observations = manifest.variants.flatMap(variant => manifest.scenes.map(scene => ({
    schema_version: QUALITY_VERSION_V2, scene_id: scene.id, variant: variant.id, input_sha256: scene.input_sha256,
    condition_sha256: sha256('same retained synthetic comparison conditions'), output_sha256: sha256(`${scene.id}/${variant.id}`),
    status: 'success', error_code: null, provider_attempts: 0,
    transcript: scene.id === 'SOUND' ? 'Java' : null,
    factual_claim_ids: scene.id === 'SOUND' ? ['C1'] : null, plan: null,
    image: scene.id === 'IMAGE' ? { entity_ids: ['OE1', 'OE2', 'OE_EXTRA'], relation_ids: ['OR1', 'OR_BAD'], answer_ids: ['A1', 'A2'] } : null,
    citations: scene.id === 'SOUND' ? ['R1', 'R2'].map(id => ({ id, reference_sha256: sha256(`synthetic raw citation ${id}`) })) : null,
    citation_context_sha256: scene.id === 'SOUND' ? context : null,
    usage: { input_tokens: 0, output_tokens: 0, cached_input_tokens: 0, reasoning_tokens: 0, other_tokens: 0 },
    cost: { currency: 'DEMO_CREDIT', reserved: '0', settled: '0', pending: '0' },
    latency: { queue_ms: 0, parse_ms: 0, agent_ms: 0, human_wait_ms: 0, total_ms: 10 },
  })))
  const gold = manifest.scenes.map(scene => ({
    schema_version: QUALITY_VERSION_V2, scene_id: scene.id, input_sha256: scene.input_sha256,
    annotation_id: `synthetic-${scene.id}`, annotation_version: 'v1', provenance: 'synthetic_test_vector',
    reference_text: scene.id === 'SOUND' ? 'Java SQL' : null, terms: scene.id === 'SOUND' ? ['Java', 'SQL'] : null,
    key_point_ids: scene.id === 'SOUND' ? ['P1'] : null, plan_criterion_ids: null,
    image: scene.id === 'IMAGE' ? { images: [{ id: image.id, sha256: image.sha256 }],
      entity_ids: ['GE1', 'GE2'], relation_ids: ['GR1', 'GR2'], question_ids: ['Q1', 'Q2'] } : null,
    judgments: manifest.variants.map(variant => ({
      variant: variant.id, output_sha256: sha256(`${scene.id}/${variant.id}`),
      support: scene.id === 'SOUND' ? [{ claim_id: 'C1', verdict: 'supported' }] : null,
      coverage: scene.id === 'SOUND' ? [{ point_id: 'P1', covered: true }] : null,
      image: scene.id === 'IMAGE' ? {
        entities: [{ output_id: 'OE1', reference_id: 'GE1' }, { output_id: 'OE2', reference_id: 'GE2' }, { output_id: 'OE_EXTRA', reference_id: null }],
        relations: [{ output_id: 'OR1', reference_id: 'GR1' }, { output_id: 'OR_BAD', reference_id: null }],
        answers: [{ question_id: 'Q1', answer_id: 'A1', correct: true }, { question_id: 'Q2', answer_id: 'A2', correct: false }],
      } : null,
      citation_legality: scene.id === 'SOUND' ? { context_sha256: context, evidence_sha256: sha256('synthetic independent check evidence'),
        checks: ['R1', 'R2'].map(id => ({ citation_id: id, reference_sha256: sha256(`synthetic raw citation ${id}`),
          resource_valid: true, position_valid: true, version_valid: true, permission_valid: id === 'R1' })) } : null,
    })),
  }))
  return { manifest, observations, gold }
}
const score = (batch, binding = bindQualityImages([pixel])) => scoreQuality(batch.manifest, batch.observations, batch.gold, binding)
async function temporary(action) {
  await mkdir(join(root, '.cache'), { recursive: true })
  const directory = await mkdtemp(join(root, '.cache/quality-v2-test-'))
  try { return await action(directory) }
  finally { await rm(directory, { recursive: true, force: false }) }
}
async function files(directory, batch) {
  const paths = { manifestFile: join(directory, 'manifest.json'), runsFile: join(directory, 'runs.jsonl'), goldFile: join(directory, 'gold.jsonl') }
  await writeFile(paths.manifestFile, JSON.stringify(batch.manifest), { mode: 0o600 })
  for (const [file, value] of [[paths.runsFile, batch.observations], [paths.goldFile, batch.gold]]) {
    await writeFile(file, value.map(item => JSON.stringify(item)).join('\n') + (value.length ? '\n' : ''), { mode: 0o600 })
  }
  return paths
}
const cli = (paths, output, images) => spawnSync(process.execPath, ['evals/cli.mjs', 'score', '--manifest', paths.manifestFile,
  '--runs', paths.runsFile, '--gold', paths.goldFile, '--out', output, ...(images ? ['--images', images] : [])],
{ cwd: root, encoding: 'utf8', timeout: 15000, maxBuffer: 1024 * 1024 })

test('long global Unicode distance agrees with an independent DP oracle and never aligns arbitrary chunks', () => {
  let layer = ['']
  const strings = ['']
  for (let length = 1; length <= 3; length++) {
    layer = layer.flatMap(prefix => ['a', 'b', '🙂'].map(point => prefix + point)); strings.push(...layer)
  }
  for (const reference of strings) for (const hypothesis of strings) {
    assert.equal(longCharacterErrors(reference, hypothesis).errors, characterErrors(reference, hypothesis).errors)
  }
  const shifted = 'a'.repeat(2050) + 'b'
  assert.equal(longCharacterErrors(shifted, 'b' + 'a'.repeat(2050)).errors, 2)
  assert.equal(longCharacterErrors('e\u0301 \t🙂', 'é🙃').errors, 1)
  const boundary = 'a'.repeat(65) + '🙂'.repeat(63) + 'b'.repeat(65)
  assert.equal(longCharacterErrors(boundary, 'x' + boundary).errors, 1)
  const asymmetric = vectors()
  asymmetric.gold[0].reference_text = 'a'.repeat(2051); asymmetric.gold[0].terms = []
  asymmetric.observations[0].transcript = 'a'
  assert.equal(score(asymmetric).scenes[0].metrics.cer.value, 2050 / 2051)
  assert.equal([...normalizeLongTranscript('🙂'.repeat(32768))].length, 32768)
  assert.throws(() => normalizeLongTranscript('🙂'.repeat(32769)), /32768 Unicode/)
  assert.throws(() => normalizeLongTranscript(' '.repeat(131073)), /131072 UTF-16/)
  assert.throws(() => normalizeLongTranscript('\ud800'), /well-formed Unicode/)
})

test('image entities/relations use one-to-one human matches and answers use supplied independent labels', () => {
  const batch = vectors(), result = score(batch), value = result.scenes.find(row => row.scene_id === 'IMAGE').metrics
  assert.equal(result.outcome, 'scored'); assert.equal(result.executions_by_this_scorer.quality_scenes, 0)
  assert.equal(value.image_entities.value, 4 / 5)
  assert.equal(value.image_entities.precision, 2 / 3); assert.equal(value.image_entities.recall, 1)
  assert.equal(value.image_relations.value, 1 / 2); assert.equal(value.image_answers.value, 1 / 2)
  batch.gold[1].judgments[0].image.entities.pop()
  let incomplete = score(batch)
  assert.equal(incomplete.scenes[1].metrics.image_entities.state, 'incomplete')
  assert.equal(incomplete.summaries.B0.metrics.image_entities.micro, null)
  batch.gold[1].judgments[0].image.entities.push({ output_id: 'OE_EXTRA', reference_id: 'GE1' })
  assert.throws(() => score(batch), /duplicate identifier/)
  batch.gold[1].judgments[0].image.entities.pop()
  batch.gold[1].judgments[0].image.answers.pop()
  incomplete = score(batch)
  assert.equal(incomplete.scenes[1].metrics.image_answers.missing_items, 1)
  batch.gold[1].provenance = 'model_self_grade'
  assert.throws(() => score(batch), /unsupported value/)
  const empty = vectors()
  empty.observations[1].image.entity_ids = []
  empty.gold[1].judgments[0].image.entities = []
  assert.equal(score(empty).scenes[1].metrics.image_entities.value, 0)
  empty.gold[1].judgments[0].image.answers[0].answer_id = null
  assert.throws(() => score(empty), /missing answer cannot be marked correct/)
})

test('image scores cannot use text placeholders, forged verification metadata or absent image bytes', () => {
  const batch = vectors()
  assert.throws(() => bindQualityImages([Buffer.from('a description of an ER diagram')]), /binary PNG\/JPEG/)
  assert.throws(() => bindQualityImages([Buffer.from('ffd8ffffffffffffffffffffffffffd9', 'hex')]), /truncated JPEG marker/)
  assert.throws(() => score(batch, { sha256: image.sha256, verified: true }), /original binary image binding/)
  const missing = scoreQuality(batch.manifest, batch.observations, batch.gold)
  assert.equal(missing.outcome, 'incomplete'); assert.equal(missing.missing_image_scene_records, 1)
  assert.equal(missing.scenes[1].metrics.image_answers.state, 'incomplete')
  const bound = bindQualityImages([pixel]), metadata = boundQualityImages(bound)
  metadata[0].sha256 = sha256('caller-edited')
  assert.equal(score(batch, bound).bound_images[0].sha256, image.sha256)
  batch.manifest.scenes[1].modality = 'text'
  assert.throws(() => score(batch), /not text placeholders/)
  batch.manifest.scenes[1].modality = 'image'
  batch.gold[1].image.images[0].sha256 = sha256('different annotation image')
  assert.throws(() => score(batch), /bind the declared image/)
})

test('citation legality is independent of semantic support and retains missing checks and immutable bindings', () => {
  const batch = vectors()
  batch.gold[0].judgments[0].support[0].verdict = 'contradicted'
  let result = score(batch), value = result.scenes[0].metrics
  assert.equal(value.support.value, 0); assert.equal(value.citation_legality.value, 1 / 2)
  assert.deepEqual(value.citation_legality.checks.permission_valid, { passed: 1, failed: 1, unknown: 0 })
  batch.gold[0].judgments[0].citation_legality.checks[1].permission_valid = null
  result = score(batch)
  assert.equal(result.scenes[0].metrics.citation_legality.state, 'incomplete')
  assert.equal(result.scenes[0].metrics.citation_legality.denominator, 2)
  assert.equal(result.summaries.B0.metrics.citation_legality.micro, null)
  batch.gold[0].judgments[0].citation_legality.context_sha256 = sha256('wrong permission snapshot')
  assert.throws(() => score(batch), /context mismatch/)
  batch.gold[0].judgments[0].citation_legality.context_sha256 = context
  batch.gold[0].judgments[0].citation_legality.evidence_sha256 = null
  assert.throws(() => score(batch), /expected SHA256/)
  batch.gold[0].judgments[0].citation_legality.evidence_sha256 = sha256('synthetic proof')
  batch.gold[0].judgments[0].citation_legality.checks[0].reference_sha256 = sha256('different raw reference')
  assert.throws(() => score(batch), /bind a reference/)
  batch.observations[0].citations = []
  batch.gold[0].judgments[0].citation_legality.checks = []
  value = score(batch).scenes[0].metrics.citation_legality
  assert.equal(value.state, 'undefined'); assert.equal(value.value, null)
})

test('every stratum retains its population, failures, missing runs and unknown costs without inflating scenes', () => {
  const batch = vectors(), failed = batch.observations.find(row => row.scene_id === 'IMAGE' && row.variant === 'B1')
  failed.status = 'timeout'; failed.error_code = 'SYNTHETIC_TIMEOUT'
  failed.cost = null; failed.usage.other_tokens = null; failed.latency.total_ms = 900
  const absent = row => row.scene_id === 'SOUND' && row.variant === 'B0'
  batch.observations = batch.observations.filter(row => !absent(row))
  batch.gold[0].judgments = batch.gold[0].judgments.filter(row => row.variant !== 'B0')
  const result = score(batch)
  assert.equal(result.independent_scene_records, 2); assert.equal(result.expected_observation_records, 4)
  assert.equal(result.provided_observation_records, 3)
  for (const axis of ['group', 'split', 'modality', 'source_group', 'audio_length', 'audio_clarity']) {
    assert.equal(Object.values(result.strata[axis]).reduce((sum, item) => sum + item.independent_scene_records, 0), 2)
  }
  const imageGroup = result.strata.group.image_decisive.summaries.B1
  assert.equal(imageGroup.expected_records, 1); assert.equal(imageGroup.statuses.timeout, 1)
  assert.equal(imageGroup.metrics.image_entities.states.execution_failed, 1); assert.equal(imageGroup.metrics.image_entities.micro, null)
  assert.equal(imageGroup.ledger_by_status.timeout.cost.unknown_currency_records, 1)
  assert.equal(imageGroup.ledger_by_status.timeout.usage.other_tokens.total, null)
  assert.equal(imageGroup.ledger_by_status.timeout.latency.total_ms.total, 900)
  assert.equal(result.strata.split.development.summaries.B0.statuses.not_run, 1)
  assert.equal(result.strata.audio_length.long_15_to_30_minutes.independent_scene_records, 1)
  assert.equal(result.strata.group.time_preparation.comparison.status, 'not_applicable')
  assert.equal(result.comparison.status, 'not_comparable')
  assert.equal(result.comparison.metrics.image_answers.delta_b1_minus_b0, null)
  batch.manifest.scenes[0].audio.duration_ms = null
  assert.equal(score(batch).strata.audio_length.unknown.independent_scene_records, 1)
})

test('audio review without metadata remains unknown without losing stratum states or denominators', () => {
  const batch = vectors(), scene = batch.manifest.scenes[0]
  scene.metrics = ['review']; scene.audio = null
  const failed = batch.observations.find(row => row.scene_id === scene.id && row.variant === 'B1')
  failed.status = 'timeout'; failed.error_code = 'SYNTHETIC_TIMEOUT'; failed.cost = null
  let result = score(batch)
  for (const axis of ['audio_length', 'audio_clarity']) {
    const unknown = result.strata[axis].unknown
    assert.equal(unknown.independent_scene_records, 1, axis)
    assert.equal(result.strata[axis].not_audio.independent_scene_records, 1, axis)
    assert.deepEqual(unknown.summaries, result.strata.modality.audio.summaries)
    assert.equal(unknown.summaries.B0.expected_records, 1)
    assert.equal(unknown.summaries.B0.statuses.success, 1)
    assert.equal(unknown.summaries.B0.metrics.support.scored_subset.denominator, 1)
    assert.equal(unknown.summaries.B0.metrics.coverage.scored_subset.denominator, 1)
    assert.equal(unknown.summaries.B1.expected_records, 1)
    assert.equal(unknown.summaries.B1.statuses.timeout, 1)
    assert.equal(unknown.summaries.B1.metrics.support.applicable_records, 1)
    assert.equal(unknown.summaries.B1.metrics.support.states.execution_failed, 1)
    assert.equal(unknown.summaries.B1.metrics.support.micro, null)
    assert.equal(unknown.summaries.B1.ledger_by_status.timeout.cost.unknown_currency_records, 1)
    assert.equal(unknown.comparison.expected_pairs, 1)
    assert.equal(unknown.comparison.status, 'not_comparable')
  }
  batch.observations = batch.observations.filter(row => row.scene_id !== scene.id || row.variant !== 'B0')
  batch.gold[0].judgments = batch.gold[0].judgments.filter(row => row.variant !== 'B0')
  result = score(batch)
  for (const axis of ['audio_length', 'audio_clarity']) {
    const missing = result.strata[axis].unknown.summaries.B0
    assert.equal(missing.expected_records, 1)
    assert.equal(missing.statuses.not_run, 1)
    assert.equal(missing.metrics.coverage.states.not_run, 1)
  }
  for (const modality of ['text', 'image', 'multimodal']) {
    scene.modality = modality
    const nonAudio = score(batch)
    for (const axis of ['audio_length', 'audio_clarity']) {
      assert.equal(nonAudio.strata[axis].unknown.independent_scene_records, 0, modality)
      assert.equal(nonAudio.strata[axis].not_audio.independent_scene_records, 2, modality)
      assert.deepEqual(nonAudio.strata[axis].not_audio.summaries, nonAudio.summaries)
    }
  }
})

test('v2 rejects split leakage, mixed versions and repeated observations; comparisons keep all condition gates', () => {
  let batch = vectors()
  batch.manifest.scenes[1].source_group = batch.manifest.scenes[0].source_group
  assert.throws(() => score(batch), /crosses development and test/)
  batch = vectors(); batch.manifest.scenes[1].input_sha256 = batch.manifest.scenes[0].input_sha256
  assert.throws(() => score(batch), /crosses development and test/)
  batch = vectors(); batch.observations.push(batch.observations[0])
  assert.throws(() => score(batch), /duplicate identifier/)
  batch = vectors(); batch.gold[0].schema_version = 'offerflow-quality/1'
  assert.throws(() => score(batch), /unsupported value/)
  batch = vectors(); batch.observations[2].condition_sha256 = sha256('different tools or budget')
  assert.equal(score(batch).strata.group.standard_review.comparison.status, 'not_comparable')
  batch.manifest.variants[1].model = 'different/model'
  assert.equal(score(batch).strata.group.image_decisive.comparison.status, 'not_comparable')
  batch = vectors(); batch.manifest.dataset.kind = 'scene_observations'
  assert.throws(() => score(batch), /unsupported value/)
  batch.gold.forEach(row => { row.provenance = 'independent_human' })
  batch.manifest.scenes[0].audio.sha256 = null
  assert.equal(score(batch).scenes[0].metrics.cer.state, 'incomplete')
})

test('whole-batch long-alignment work is rejected before computation rather than dropping or slicing records', () => {
  const original = vectors(), batch = { manifest: { ...original.manifest, scenes: [] }, observations: [], gold: [] }
  for (let index = 0; index < 8; index++) {
    const id = `LIMIT${index}`, input = sha256(id)
    batch.manifest.scenes.push({ ...original.manifest.scenes[0], id, input_sha256: input, metrics: ['asr'] })
    batch.gold.push({ ...original.gold[0], scene_id: id, input_sha256: input,
      reference_text: 'a'.repeat(32768), terms: [], judgments: [] })
    for (const variant of batch.manifest.variants) batch.observations.push({ ...original.observations[0],
      scene_id: id, variant: variant.id, input_sha256: input, transcript: 'b'.repeat(32768) })
  }
  assert(alignmentBounds(32768, 32768).alignment_word_work * 16 > LONG_TRANSCRIPT_LIMITS.batch_alignment_word_work)
  assert.throws(() => scoreQuality(batch.manifest, batch.observations, batch.gold), /no text was truncated or scored/)
})

test('v2 CLI binds local images privately and returns incomplete for missing bytes; invalid images never create a report', async () => temporary(async directory => {
  const batch = vectors(), paths = await files(directory, batch), images = join(directory, 'images')
  await mkdir(images); const imageFile = join(images, `${image.sha256}.png`)
  await writeFile(imageFile, pixel)
  const output = join(directory, 'scored'), child = cli(paths, output, images)
  assert.equal(child.status, 0, child.stderr)
  const receipt = JSON.parse(child.stdout), reportBytes = await readFile(join(output, 'report.json')), report = JSON.parse(reportBytes)
  assert.equal(receipt.report_sha256, sha256(reportBytes))
  assert.equal(report.bound_images[0].sha256, sha256(await readFile(report.bound_images[0].file)))
  assert.equal(report.bound_images[0].check, 'binary_envelope_and_sha256_not_decoder')
  for (const source of report.scorer_sources) assert.equal(source.sha256, sha256(await readFile(join(root, source.file))))
  assert.equal((await stat(output)).mode & 0o777, 0o700); assert.equal((await stat(join(output, 'report.json'))).mode & 0o777, 0o600)
  assert.deepEqual(await readdir(output), ['report.json'])
  assert.equal(report.executions_by_this_scorer.provider_calls, 0)
  assert.equal(cli(paths, output, images).status, 1)
  assert.equal(sha256(await readFile(join(output, 'report.json'))), receipt.report_sha256)
  const missing = cli(paths, join(directory, 'missing'))
  assert.equal(missing.status, 2, missing.stderr)
  assert.equal(JSON.parse(await readFile(join(directory, 'missing/report.json'))).missing_image_scene_records, 1)
  await rm(imageFile); await symlink(paths.manifestFile, imageFile)
  await assert.rejects(() => scoreQualityFiles({ ...paths, imagesDirectory: images, output: join(directory, 'symlink') }), { code: 'ELOOP' })
  await rm(imageFile); await writeFile(imageFile, Buffer.from('not an image'))
  const invalid = join(directory, 'invalid')
  assert.equal(cli(paths, invalid, images).status, 1)
  await assert.rejects(() => stat(invalid), { code: 'ENOENT' })
  await writeFile(imageFile, Buffer.alloc(IMAGE_LIMITS.file_bytes + 1))
  await assert.rejects(() => scoreQualityFiles({ ...paths, imagesDirectory: images, output: join(directory, 'oversize') }), /bounded regular image/)
}))
