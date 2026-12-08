import assert from 'node:assert/strict'
import { cp, mkdir, mkdtemp, readFile, readdir, rm, writeFile } from 'node:fs/promises'
import { join, resolve } from 'node:path'
import test from 'node:test'
import { scoreQuality } from '../../quality.mjs'
import { bindQualityImages } from '../../quality-images.mjs'
import { datasetRoot, loadDataset, prepareDataset, validateDataset } from './dataset.mjs'

const original = await loadDataset()
const copy = () => ({ ...original, catalog: structuredClone(original.catalog), diagrams: structuredClone(original.diagrams),
  entries: original.entries.map(entry => ({ ...entry, input: structuredClone(entry.input), gold: structuredClone(entry.gold) })) })
const entry = (data, id) => data.entries.find(row => row.id === id)

test('all 40 inputs have traceable references, source splits and real image envelopes', () => {
  const report = validateDataset(original)
  assert.equal(report.scene_count, 40)
  assert.deepEqual(report.splits, { development: 24, test: 16 })
  assert.deepEqual(Object.values(report.groups).map(row => row.development + row.test), [12, 8, 8, 6, 6])
  assert.equal(report.source_groups.length, 15)
  assert.equal(report.distinct_material_fingerprints, 40)
  assert.equal(report.images.length, 8)
  assert.ok(report.references.segment > 0 && report.references.pointer > 0 && report.references.image > 0)
  assert.equal(report.plans.filter(row => row.status === 'feasible').length, 5)
  assert.equal(report.plans.reduce((sum, row) => sum + (row.examples ?? 0), 0), 6)
  assert.equal(report.plans.find(row => row.scene === 'OF024').longest_contiguous_minutes, 45)
  assert.equal(report.plans.find(row => row.scene === 'OF026').overlap_minutes, 30)
  assert.match(report.reference_clock.local, /Monday.*14\/12\/2026.*09:00/)
})

test('references must resolve to actual quotes, present pointers including null, and visible elements', () => {
  for (const ref of [{ segment: 'M1', quote: 'a nonexistent quotation' }, { pointer: '/context/absent' }, { image: 'D13', element: 'N999' }]) {
    const data = copy()
    entry(data, 'OF013').gold.facts[0].refs = [ref]
    assert.throws(() => validateDataset(data), /quote not in segment|nonexistent pointer|nonexistent image element/)
  }
  const data = copy()
  entry(data, 'OF028').gold.facts[0].refs = [{ pointer: '/context/follow_up_time' }]
  assert.doesNotThrow(() => validateDataset(data))
})

test('source groups cannot cross splits and name-only changes cannot disguise repeated material', () => {
  const sourceLeak = copy()
  sourceLeak.catalog.scenes.find(row => row.id === 'OF008').source_group = 'SRC-A'
  assert.throws(() => validateDataset(sourceLeak), /source crosses split/)
  const duplicate = copy()
  entry(duplicate, 'OF008').input.segments = structuredClone(entry(duplicate, 'OF001').input.segments)
  assert.throws(() => validateDataset(duplicate), /duplicate substantive material/)
})

test('candidate inputs reject nested answer/control fields', () => {
  const data = copy()
  entry(data, 'OF021').input.context.expected = { tasks: ['T1'] }
  assert.throws(() => validateDataset(data), /answer\/control field/)
})

test('reference schedules reject duration errors, wrong timezones, and false infeasibility', () => {
  const duration = copy()
  entry(duration, 'OF021').gold.plan.examples[0].slots[0].end = '2026-12-14T18:30:00+08:00'
  assert.throws(() => validateDataset(duration), /task duration mismatch/)
  const timezone = copy()
  entry(timezone, 'OF025').input.context.time.events[0].start = '2026-12-16T10:00:00+08:00'
  assert.throws(() => validateDataset(timezone), /offset\/IANA local time/)
  const missingZone = copy()
  delete entry(missingZone, 'OF025').input.context.time.events[0].timezone
  assert.throws(() => validateDataset(missingZone), /explicit IANA timezone/)
  const infeasible = copy()
  entry(infeasible, 'OF024').input.context.time.tasks[0].minutes = 30
  assert.throws(() => validateDataset(infeasible), /a contiguous window does exist/)
  const date = copy()
  entry(date, 'OF028').input.context.follow_up_date = '2026-02-31'
  assert.throws(() => validateDataset(date), /invalid follow-up calendar date/)
})

test('AI references cannot claim human provenance or observed audio', () => {
  const human = copy()
  entry(human, 'OF008').gold.provenance = 'independent_human'
  assert.throws(() => validateDataset(human), /gold provenance/)
  const audio = copy()
  audio.catalog.scenes.find(row => row.id === 'OF029').metrics.push('asr')
  assert.throws(() => validateDataset(audio), /no actual audio\/ASR/)
})

test('image bytes and editable sources cannot be replaced by metadata or stale sources', () => {
  const bytes = copy()
  entry(bytes, 'OF013').png = Buffer.from('{"media_type":"image/png","width":1400,"height":900}')
  assert.throws(() => validateDataset(bytes), /binary PNG\/JPEG/)
  const source = copy()
  entry(source, 'OF013').svg = Buffer.from('<svg xmlns="http://www.w3.org/2000/svg"/>')
  assert.throws(() => validateDataset(source), /editable SVG\/source binding/)
})

test('prepared candidate bundle contains no controls; empty observations stay incomplete with 40 not_run', async t => {
  await mkdir(resolve('.cache'), { recursive: true })
  const parent = await mkdtemp(resolve('.cache/synthetic-dataset-test-'))
  t.after(() => rm(parent, { recursive: true }))
  const output = join(parent, 'prepared')
  await prepareDataset(output)
  assert.deepEqual((await readdir(join(output, 'inputs'))).sort(),
    [...original.entries.map(row => `${row.id}.json`), 'images'].sort())
  for (const row of original.entries) assert.deepEqual(await readFile(join(output, 'inputs', `${row.id}.json`)), row.inputBytes)
  assert.equal((await readFile(join(output, 'control/observations.jsonl'))).length, 0)
  const manifest = JSON.parse(await readFile(join(output, 'control/manifest.json'), 'utf8'))
  const annotations = (await readFile(join(output, 'gold/annotations.jsonl'), 'utf8')).trimEnd().split('\n').map(line => JSON.parse(line))
  assert.ok(annotations.every(row => row.provenance === 'synthetic_test_vector' && row.judgments.length === 0))
  assert.equal(manifest.protocol.frozen, false)
  assert.equal(manifest.variants[0].model, 'unconfigured/no-candidate-execution')
  const report = scoreQuality(manifest, [], annotations, bindQualityImages(original.entries.filter(row => row.png).map(row => row.png)))
  assert.equal(report.outcome, 'incomplete')
  assert.equal(report.expected_observation_records, 40)
  assert.equal(report.provided_observation_records, 0)
  assert.equal(report.missing_image_scene_records, 0)
  assert.equal(report.summaries.B0.statuses.not_run, 40)
  assert.ok(report.scenes.every(row => row.status === 'not_run' && row.output_sha256 === null && row.condition_sha256 === null))
  assert.deepEqual(report.executions_by_this_scorer, { quality_scenes: 0, provider_calls: 0 })
  const observed = structuredClone(manifest)
  observed.dataset.kind = 'scene_observations'
  assert.throws(() => scoreQuality(observed, [], annotations), /gold.provenance/)
  const before = await readFile(join(output, 'preparation.json'))
  await assert.rejects(prepareDataset(output), { code: 'EEXIST' })
  assert.deepEqual(await readFile(join(output, 'preparation.json')), before)
  await assert.rejects(prepareDataset(join(datasetRoot, 'inputs', 'unsafe-output')), /outside the source dataset/)
})

test('unexpected files in a candidate directory fail before preparing or exposing references', async t => {
  const parent = await mkdtemp(resolve('.cache/synthetic-file-allowlist-test-'))
  t.after(() => rm(parent, { recursive: true }))
  const root = join(parent, 'source')
  await cp(datasetRoot, root, { recursive: true })
  await writeFile(join(root, 'inputs', 'gold.json'), '{}\n', { flag: 'wx' })
  await assert.rejects(loadDataset(root), /candidate file allowlist/)
})
