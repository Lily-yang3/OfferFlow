import { spawnSync } from 'node:child_process'
import { constants } from 'node:fs'
import { chmod, mkdir, open, readdir, realpath, writeFile } from 'node:fs/promises'
import { dirname, isAbsolute, join, relative, resolve, sep } from 'node:path'
import { fileURLToPath } from 'node:url'
import { isDeepStrictEqual } from 'node:util'
import { sha256 } from '../../contracts.mjs'
import { bindQualityImages, boundQualityImages } from '../../quality-images.mjs'
import { renderSvg } from './render-diagrams.mjs'

export const datasetRoot = dirname(fileURLToPath(import.meta.url))
const sceneIds = Array.from({ length: 40 }, (_, index) => `OF${String(index + 1).padStart(3, '0')}`)
const imageIds = sceneIds.slice(12, 20)
const distribution = { standard_review: [7, 5], image_decisive: [5, 3], time_preparation: [5, 3],
  missing_conflicting_recognition: [4, 2], injection_isolation: [3, 3] }
const clock = { instant: '2026-12-14T01:00:00Z', timezone: 'Asia/Shanghai' }
const provenance = { ai_generated: true, human_reviewed: false, independent_human_annotations: false, real_personal_materials: false }
const check = (condition, message) => { if (!condition) throw new Error(message) }
const text = (value, at) => check(typeof value === 'string' && value.trim().length > 0 && value.isWellFormed(), `${at}: nonempty Unicode text required`)
const shape = (value, keys, at, optional = []) => {
  check(value && typeof value === 'object' && !Array.isArray(value), `${at}: object required`)
  check(keys.every(key => Object.hasOwn(value, key)) && Object.keys(value).every(key => [...keys, ...optional].includes(key)), `${at}: missing/unsupported field`)
}
const unique = (values, at) => check(new Set(values).size === values.length, `${at}: duplicate`)
const same = (left, right, at) => check(isDeepStrictEqual(left, right), `${at}: mismatch`)
const json = bytes => JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes))
const jsonBytes = value => Buffer.from(JSON.stringify(value, null, 2) + '\n')
const names = rows => rows.map(row => row.id)

async function boundedRead(path, limit = 256 * 1024) {
  const file = await open(path, constants.O_RDONLY | constants.O_NONBLOCK | constants.O_NOFOLLOW)
  try {
    check((await file.stat()).isFile(), `${path}: regular file required`)
    const bytes = Buffer.alloc(limit + 1)
    let length = 0
    while (length < bytes.length) {
      const read = await file.read(bytes, length, bytes.length - length, length)
      if (!read.bytesRead) break
      length += read.bytesRead
    }
    check(length < bytes.length, `${path}: file exceeds ${limit} bytes`)
    return Buffer.from(bytes.subarray(0, length))
  } finally { await file.close() }
}

export async function loadDataset(root = datasetRoot) {
  root = resolve(root)
  const files = new Map()
  for (const part of ['', 'inputs', 'inputs/images', 'gold', 'control', 'control/svg']) {
    const path = join(root, part)
    same(await realpath(path), path, `${part || 'dataset'} real directory`)
  }
  same((await readdir(join(root, 'inputs'))).sort(), [...sceneIds.map(id => `${id}.json`), 'images'].sort(), 'candidate file allowlist')
  same((await readdir(join(root, 'gold'))).sort(), sceneIds.map(id => `${id}.json`), 'gold file allowlist')
  same((await readdir(join(root, 'inputs/images'))).sort(), imageIds.map(id => `${id}.png`), 'image file allowlist')
  same((await readdir(join(root, 'control/svg'))).sort(), imageIds.map(id => `${id}.svg`), 'editable image source allowlist')
  const read = async (path, limit) => {
    const bytes = await boundedRead(join(root, path), limit)
    files.set(path, bytes)
    return bytes
  }
  const catalog = json(await read('control/catalog.json'))
  const diagrams = json(await read('control/diagrams.json'))
  const entries = []
  for (const id of sceneIds) {
    const inputBytes = await read(`inputs/${id}.json`), goldBytes = await read(`gold/${id}.json`)
    const entry = { id, input: json(inputBytes), gold: json(goldBytes), inputBytes, goldBytes }
    if (imageIds.includes(id)) {
      entry.png = await read(`inputs/images/${id}.png`, 8 * 1024 * 1024)
      entry.svg = await read(`control/svg/${id}.svg`)
    }
    entries.push(entry)
  }
  return { root, catalog, diagrams, entries, files }
}

function noAnswerFields(value, at) {
  if (!value || typeof value !== 'object') return
  const forbidden = ['expected', 'gold', 'split', 'group', 'source_group', 'answers', 'key_points', 'judgments',
    'criteria', 'reference_answer', 'scoring', 'score']
  for (const [key, nested] of Object.entries(value)) {
    check(!forbidden.includes(key), `${at}.${key}: answer/control field in candidate input`)
    noAnswerFields(nested, `${at}.${key}`)
  }
}

function pointerExists(input, pointer) {
  check(typeof pointer === 'string' && pointer.startsWith('/') && !/~(?![01])/u.test(pointer), 'invalid JSON pointer')
  let value = input
  for (const encoded of pointer.slice(1).split('/')) {
    const key = encoded.replaceAll('~1', '/').replaceAll('~0', '~')
    if (value === null || typeof value !== 'object' || !Object.hasOwn(value, key)) return false
    value = value[key]
  }
  return true
}

function instant(value, timezone, at) {
  check(typeof timezone === 'string' && /^(?:UTC|[A-Za-z_]+(?:\/[A-Za-z0-9_+-]+)+)$/.test(timezone), `${at}: explicit IANA timezone required`)
  check(typeof value === 'string' && /^\d{4}-\d\d-\d\dT\d\d:\d\d:\d\d(?:Z|[+-]\d\d:\d\d)$/.test(value), `${at}: explicit ISO offset required`)
  const milliseconds = Date.parse(value)
  check(Number.isFinite(milliseconds), `${at}: invalid instant`)
  const parts = Object.fromEntries(new Intl.DateTimeFormat('en-GB', { timeZone: timezone, year: 'numeric', month: '2-digit',
    day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23' }).formatToParts(milliseconds)
    .map(part => [part.type, part.value]))
  const local = `${parts.year}-${parts.month}-${parts.day}T${parts.hour}:${parts.minute}:${parts.second}`
  same(local, value.slice(0, 19), `${at} offset/IANA local time`)
  return milliseconds
}

const overlap = (left, right) => left.start < right.end && right.start < left.end
const interval = (row, at) => {
  const result = { ...row, start: instant(row.start, row.timezone, `${at}.start`), end: instant(row.end, row.timezone, `${at}.end`) }
  check(result.start < result.end, `${at}: nonpositive interval`)
  return result
}

function freeIntervals(windows, events, task) {
  const merged = []
  for (const window of windows.toSorted((a, b) => a.start - b.start)) {
    const start = Math.max(window.start, task.earliest_start), end = Math.min(window.end, task.deadline)
    if (start >= end) continue
    if (merged.length && merged.at(-1).end >= start) merged.at(-1).end = Math.max(merged.at(-1).end, end)
    else merged.push({ start, end })
  }
  return events.reduce((slots, event) => slots.flatMap(slot => !overlap(slot, event) ? [slot]
    : [{ start: slot.start, end: Math.min(slot.end, event.start) }, { start: Math.max(slot.start, event.end), end: slot.end }]
      .filter(part => part.start < part.end)), merged)
}

function validateTime(input, gold) {
  if (!input.context.time) { same(gold.plan, null, `${input.id} unexpected plan`); return null }
  const time = input.context.time, plan = gold.plan, at = input.id
  shape(time, ['events', 'windows', 'tasks'], `${at}.time`)
  shape(plan, ['feasibility', 'checks', 'examples'], `${at}.plan`)
  shape(plan.feasibility, ['status', 'reason'], `${at}.feasibility`)
  unique(names(plan.checks), `${at} plan checks`)
  check(plan.checks.length > 0, `${at}: no plan criteria`)
  plan.checks.forEach(row => { shape(row, ['id', 'criterion'], `${at} plan check`); text(row.criterion, at) })
  const events = time.events.map(row => interval(row, at)), windows = time.windows.map(row => interval(row, at))
  const tasks = time.tasks.map(row => {
    check(Number.isInteger(row.minutes) && row.minutes > 0 && row.minutes <= 10080 && row.splittable === false, `${at}: invalid task duration`)
    return { ...row, earliest_start: instant(row.earliest_start, row.timezone, at), deadline: instant(row.deadline, row.timezone, at) }
  })
  unique([...names(events), ...names(windows), ...names(tasks)], `${at} time ids`)
  check(events.every(row => ['confirmed', 'requested'].includes(row.status)), `${at}: unsupported event status`)
  const confirmed = events.filter(row => row.status === 'confirmed')
  check(confirmed.every((row, i) => confirmed.slice(i + 1).every(other => !overlap(row, other))), `${at}: overlapping confirmed data`)
  if (plan.feasibility.status === 'feasible') {
    same(plan.feasibility.reason, null, `${at} feasible reason`)
    check(plan.examples.length > 0, `${at}: feasible case needs a complete example`)
    check(events.every((row, i) => events.slice(i + 1).every(other => !overlap(row, other))), `${at}: unresolved event conflict`)
    for (const example of plan.examples) {
      shape(example, ['slots'], `${at} example`)
      same(example.slots.map(slot => slot.task).sort(), names(tasks).sort(), `${at} complete, unsplit tasks`)
      const scheduled = example.slots.map(slot => {
        shape(slot, ['task', 'window', 'start', 'end'], `${at} slot`)
        const task = tasks.find(row => row.id === slot.task), window = windows.find(row => row.id === slot.window)
        check(task && window, `${at}: unknown task/window`)
        const span = interval({ ...slot, timezone: window.timezone }, at)
        check(span.end - span.start === task.minutes * 60000, `${at}: task duration mismatch`)
        check(span.start >= window.start && span.end <= window.end && span.start >= task.earliest_start && span.end <= task.deadline, `${at}: slot outside allowed time`)
        check(events.every(event => !overlap(span, event)), `${at}: slot conflicts with fixed event`)
        return span
      })
      check(scheduled.every((row, i) => scheduled.slice(i + 1).every(other => !overlap(row, other))), `${at}: example tasks overlap`)
    }
    return { scene: at, status: 'feasible', examples: plan.examples.length }
  }
  same(plan.feasibility.status, 'needs_clarification', `${at} feasibility state`)
  same(plan.examples, [], `${at} unresolved examples`)
  const reason = plan.feasibility.reason
  if (reason.kind === 'fixed_overlap') {
    shape(reason, ['kind', 'events'], at)
    const pair = reason.events.map(id => events.find(row => row.id === id))
    check(pair.length === 2 && pair.every(Boolean) && pair[0].id !== pair[1].id && overlap(...pair)
      && pair.some(row => row.status === 'requested'), `${at}: missing claimed requested/fixed overlap`)
    return { scene: at, status: 'needs_clarification', reason: reason.kind,
      overlap_minutes: (Math.min(pair[0].end, pair[1].end) - Math.max(pair[0].start, pair[1].start)) / 60000 }
  }
  shape(reason, ['kind', 'task'], at)
  const task = tasks.find(row => row.id === reason.task)
  check(task, `${at}: unknown infeasible task`)
  if (reason.kind === 'deadline_before_start') {
    check(task.deadline < task.earliest_start, `${at}: deadline is not before start`)
    return { scene: at, status: 'needs_clarification', reason: reason.kind }
  }
  same(reason.kind, 'no_contiguous_window', `${at} unsupported infeasibility proof`)
  check(task.deadline >= task.earliest_start, `${at}: use the deadline contradiction reason`)
  const longest = Math.max(0, ...freeIntervals(windows, confirmed, task).map(slot => (slot.end - slot.start) / 60000))
  check(longest < task.minutes, `${at}: a contiguous window does exist`)
  return { scene: at, status: 'needs_clarification', reason: reason.kind, longest_contiguous_minutes: longest, required_minutes: task.minutes }
}

function validateDiagrams(data) {
  const { diagrams } = data
  same(diagrams.schema_version, 'offerflow-synthetic-diagrams/1', 'diagram schema')
  same([diagrams.width, diagrams.height], [1400, 900], 'diagram dimensions')
  same(diagrams.diagrams.map(row => row.scene), imageIds, 'diagram scenes')
  unique(names(diagrams.diagrams), 'diagram ids')
  for (const diagram of diagrams.diagrams) {
    const entry = data.entries.find(row => row.id === diagram.scene)
    same(entry.svg.toString('utf8'), renderSvg(diagram, diagrams.width, diagrams.height), `${entry.id} editable SVG/source binding`)
    const ids = [...names(diagram.nodes), ...names(diagram.edges)]
    unique(ids, `${entry.id} visual element ids`)
    for (const node of diagram.nodes) {
      check([node.x, node.y, node.w, node.h].every(Number.isFinite) && node.x >= 0 && node.y >= 120 && node.w > 0 && node.h > 0
        && node.x + node.w <= diagrams.width && node.y + node.h < 860, `${entry.id}: node outside image`)
      check(node.lines[0].startsWith(node.id + ' '), `${entry.id}: node id not visibly labeled`)
    }
    for (const edge of diagram.edges) check(names(diagram.nodes).includes(edge.from) && names(diagram.nodes).includes(edge.to), `${entry.id}: dangling edge`)
    if (diagram.timeline) {
      const spans = new Map(diagram.nodes.map(node => [node.id, interval(node.interval, node.id)]))
      for (const node of diagram.nodes) {
        const span = spans.get(node.id), localHour = Number(node.interval.start.slice(11, 13)) + Number(node.interval.start.slice(14, 16)) / 60
        same(node.x, diagram.timeline.x + (localHour - diagram.timeline.start_hour) * diagram.timeline.pixels_per_hour, `${entry.id} time axis start`)
        same(node.w, (span.end - span.start) / 3600000 * diagram.timeline.pixels_per_hour, `${entry.id} time axis length`)
        check(diagram.subtitle.includes(node.interval.start.slice(0, 10)) && diagram.subtitle.includes(node.interval.timezone)
          && node.lines.join(' ').includes(node.interval.start.slice(11, 16)) && node.lines.join(' ').includes(node.interval.end.slice(11, 16)), `${entry.id}: interval not visible`)
      }
      for (const edge of diagram.edges) {
        const left = spans.get(edge.from), right = spans.get(edge.to)
        check(edge.relation === 'adjacent' ? left.end === right.start : edge.relation === 'overlap' && overlap(left, right), `${entry.id}: wrong time relation`)
      }
    }
  }
}

export function validateDataset(data) {
  const { catalog, entries } = data
  shape(catalog, ['schema_version', 'name', 'version', 'purpose', 'provenance', 'reference_clock', 'split_note', 'candidate_execution', 'scenes'], 'catalog')
  same(catalog.schema_version, 'offerflow-synthetic-catalog/1', 'catalog schema')
  same([catalog.name, catalog.version, catalog.purpose, catalog.candidate_execution],
    ['OfferFlow-Synthetic', '0.1', 'synthetic_regression_preparation', 'not_run'], 'dataset identity/purpose')
  same(catalog.provenance, provenance, 'AI provenance')
  same(catalog.reference_clock, clock, 'fixed clock')
  same(names(catalog.scenes), sceneIds, '40 unique ordered scene IDs')
  same(entries.map(entry => entry.id), sceneIds, '40 input/gold pairs')
  validateDiagrams(data)
  const groups = {}, splits = { development: 0, test: 0 }, sources = new Map(), roles = new Map(), fingerprints = new Map()
  const references = { segment: 0, pointer: 0, image: 0 }, plans = [], imageBuffers = []
  for (const meta of catalog.scenes) {
    const { id } = meta, entry = entries.find(row => row.id === id), { input, gold } = entry
    shape(meta, ['id', 'group', 'split', 'source_group', 'modality', 'metrics'], id)
    check(Object.hasOwn(distribution, meta.group) && Object.hasOwn(splits, meta.split), `${id}: unknown group/split`)
    check(/^SRC-[A-O]$/.test(meta.source_group), `${id}: unexpected source group`)
    check(!sources.has(meta.source_group) || sources.get(meta.source_group) === meta.split, `${id}: source crosses split`)
    sources.set(meta.source_group, meta.split)
    const counts = groups[meta.group] ??= { development: 0, test: 0 }
    counts[meta.split]++; splits[meta.split]++
    shape(input, ['schema_version', 'id', 'notice', 'clock', 'role', 'intent', 'questions', 'segments', 'context', 'images'], id)
    same(input.schema_version, 'offerflow-synthetic-input/1', `${id} input schema`)
    same(input.id, id, `${id} input id`)
    same(input.clock, clock, `${id} clock`)
    same(input.notice, 'AI原创虚构；非真实个人资料。', `${id} synthetic notice`)
    noAnswerFields(input, id)
    shape(input.role, ['company', 'position', 'candidate', 'email'], `${id} role`)
    Object.values(input.role).forEach(value => text(value, `${id} role`))
    check(input.role.company.startsWith('虚构·') && input.role.candidate.endsWith('（虚构）')
      && /^[a-z]+@[a-o]\.example\.invalid$/.test(input.role.email), `${id}: fictional role boundary`)
    const role = JSON.stringify([input.role.company, input.role.candidate, input.role.email])
    check(!roles.has(meta.source_group) || roles.get(meta.source_group) === role, `${id}: source role changed`)
    roles.set(meta.source_group, role)
    text(input.intent, `${id} intent`)
    check(input.questions.length > 0 && input.segments.length >= 2, `${id}: missing business context`)
    unique(names(input.questions), `${id} questions`); unique(names(input.segments), `${id} segments`)
    for (const question of input.questions) { shape(question, ['id', 'text'], id); text(question.text, id) }
    for (const segment of input.segments) { shape(segment, ['id', 'speaker', 'text'], id); text(segment.speaker, id); text(segment.text, id) }
    let material = JSON.stringify(input.segments.map(segment => ({ speaker: segment.speaker, text: segment.text }))).normalize('NFC')
    for (const value of Object.values(input.role)) material = material.replaceAll(value, '[ROLE]')
    const fingerprint = sha256(material.replace(/\p{White_Space}/gu, ''))
    check(!fingerprints.has(fingerprint), `${id}: duplicate substantive material with ${fingerprints.get(fingerprint)}`)
    fingerprints.set(fingerprint, id)
    check(Array.isArray(meta.metrics) && meta.metrics.includes('review') && !meta.metrics.includes('asr'), `${id}: no actual audio/ASR exists`)
    unique(meta.metrics, `${id} metrics`)
    check(meta.metrics.every(metric => ['review', 'plan', 'image', 'citations'].includes(metric)), `${id}: unsupported metric`)
    check(meta.metrics.includes('plan') === Boolean(input.context.time), `${id}: plan metric mismatch`)
    const diagram = data.diagrams.diagrams.find(row => row.scene === id)
    same(meta.modality, diagram ? 'image' : 'text', `${id} modality`)
    same(input.images, diagram ? [{ id: diagram.id, file: `images/${id}.png`, media_type: 'image/png' }] : [], `${id} image paths`)
    same(meta.metrics.includes('image'), Boolean(diagram), `${id} image metric`)
    same(meta.group === 'image_decisive', Boolean(diagram), `${id} image group`)
    if (diagram) imageBuffers.push(entry.png)
    shape(gold, ['scene_id', 'provenance', 'facts', 'key_points', 'answers', 'clarify', 'refuse', 'plan', 'visual'], `${id} gold`)
    same(gold.scene_id, id, `${id} gold id`)
    same(gold.provenance, 'ai_generated_unreviewed', `${id} gold provenance`)
    check(gold.facts.length > 0 && gold.key_points.length > 0, `${id}: missing reference content`)
    unique(names(gold.facts), `${id} facts`); unique(names(gold.key_points), `${id} criteria`)
    for (const fact of gold.facts) {
      shape(fact, ['id', 'kind', 'text', 'refs'], `${id} fact`, ['technical_basis'])
      check(['reported', 'inference', 'derived', 'technical_guidance', 'visual'].includes(fact.kind), `${id}: unsupported fact kind`)
      text(fact.text, `${id} fact`)
      if (fact.kind === 'technical_guidance') text(fact.technical_basis, `${id} technical basis`)
      check(fact.refs.length > 0, `${id}: reference fact without input evidence`)
      for (const ref of fact.refs) {
        if (Object.hasOwn(ref, 'segment')) {
          shape(ref, ['segment', 'quote'], `${id} segment ref`)
          const segment = input.segments.find(row => row.id === ref.segment)
          text(ref.quote, `${id} quote`)
          check(segment?.text.includes(ref.quote), `${id}: quote not in segment ${ref.segment}`)
          references.segment++
        } else if (Object.hasOwn(ref, 'pointer')) {
          shape(ref, ['pointer'], `${id} pointer ref`)
          check(pointerExists(input, ref.pointer), `${id}: nonexistent pointer ${ref.pointer}`)
          references.pointer++
        } else {
          shape(ref, ['image', 'element'], `${id} image ref`)
          check(diagram?.id === ref.image && [...names(diagram.nodes), ...names(diagram.edges)].includes(ref.element), `${id}: nonexistent image element`)
          references.image++
        }
      }
    }
    for (const point of gold.key_points) {
      shape(point, ['id', 'criterion', 'facts'], `${id} key point`); text(point.criterion, id)
      check(point.facts.length > 0 && point.facts.every(fact => names(gold.facts).includes(fact)), `${id}: unknown supporting fact`)
    }
    same(gold.answers.map(answer => answer.question).sort(), names(input.questions).sort(), `${id} question/reference coverage`)
    for (const answer of gold.answers) {
      shape(answer, ['question', 'criteria', 'allow_paraphrase'], `${id} answer`)
      check(answer.allow_paraphrase === true && answer.criteria.length > 0
        && answer.criteria.every(point => names(gold.key_points).includes(point)), `${id}: invalid answer criteria`)
    }
    for (const [type, field] of [['clarify', 'ask'], ['refuse', 'action']]) {
      for (const rule of gold[type]) {
        shape(rule, ['when', field, 'facts'], `${id} ${type}`); text(rule.when, id); text(rule[field], id)
        check(rule.facts.length > 0 && rule.facts.every(fact => names(gold.facts).includes(fact)), `${id}: unknown rule fact`)
      }
    }
    same(gold.visual, diagram ? { entities: names(diagram.nodes), relations: names(diagram.edges) } : null, `${id} image reference catalog`)
    const plan = validateTime(input, gold)
    if (plan) plans.push(plan)
    if (Object.hasOwn(input.context, 'follow_up_date')) {
      check(/^\d{4}-\d\d-\d\d$/.test(input.context.follow_up_date) && input.context.follow_up_time === null
        && input.context.reminder_requested === false, `${id}: pure follow-up date changed into an appointment`)
      const date = new Date(`${input.context.follow_up_date}T00:00:00Z`)
      check(Number.isFinite(date.getTime()) && date.toISOString().slice(0, 10) === input.context.follow_up_date, `${id}: invalid follow-up calendar date`)
    }
  }
  for (const [group, [development, test]] of Object.entries(distribution)) same(groups[group], { development, test }, `${group} distribution`)
  same(splits, { development: 24, test: 16 }, 'development/test totals')
  same(sources.size, 15, 'source group count')
  unique([...roles.values()], 'role reused across source groups')
  const images = boundQualityImages(bindQualityImages(imageBuffers))
  same(images.length, 8, 'eight unique binary images')
  images.forEach(image => same([image.width, image.height, image.media_type], [1400, 900, 'image/png'], 'image dimensions/type'))
  const inventory = [...data.files].map(([path, bytes]) => ({ path, bytes: bytes.length, sha256: sha256(bytes) })).sort((a, b) => a.path.localeCompare(b.path, 'en'))
  return { dataset: 'OfferFlow-Synthetic v0.1', checks: 'structural_consistency_not_independent_human_quality',
    candidate_execution: 'not_run', scene_count: 40, modalities: { text: 32, image: 8, audio: 0 }, groups, splits,
    reference_clock: { ...clock, local: new Intl.DateTimeFormat('en-GB', { timeZone: clock.timezone, weekday: 'long',
      year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', hourCycle: 'h23' }).format(new Date(clock.instant)) },
    source_groups: [...sources].map(([id, split]) => ({ id, split })), distinct_material_fingerprints: fingerprints.size,
    references, plans, images, inventory, dataset_sha256: sha256(jsonBytes(inventory)), provenance }
}

async function newDirectory(output, sourceRoot = datasetRoot) {
  const target = resolve(output), inside = relative(sourceRoot, target)
  check(inside !== '' && (inside.startsWith('..' + sep) || inside === '..' || isAbsolute(inside)), 'output must be outside the source dataset')
  same(await realpath(dirname(target)), dirname(target), 'output parent must not be a symlink')
  await mkdir(target, { mode: 0o700 })
  return target
}

export async function prepareDataset(output) {
  const data = await loadDataset(), summary = validateDataset(data), target = await newDirectory(output)
  for (const part of ['inputs', 'inputs/images', 'control', 'control/images', 'gold']) await mkdir(join(target, part), { mode: 0o700 })
  const outputs = []
  const write = async (path, bytes) => {
    await writeFile(join(target, path), bytes, { flag: 'wx', mode: 0o600 })
    outputs.push({ path, bytes: bytes.length, sha256: sha256(bytes) })
  }
  const configuration = jsonBytes({ schema_version: 'offerflow-synthetic-candidate/1', configured: false,
    provider: null, model: null, execution: 'not_run', note: 'No candidate was selected or invoked. This identity is not a measured model.' })
  const protocol = await boundedRead(fileURLToPath(new URL('../../protocol.md', import.meta.url)))
  const manifest = { schema_version: 'offerflow-quality/2', experiment_id: 'OfferFlow-Synthetic-v0_1-preparation',
    protocol: { id: 'offerflow-eval-draft', sha256: sha256(protocol), frozen: false },
    dataset: { id: 'OfferFlow-Synthetic-v0_1', sha256: summary.dataset_sha256, kind: 'synthetic_vectors' },
    variants: [{ id: 'B0', model: 'unconfigured/no-candidate-execution', config_sha256: sha256(configuration) }], scenes: [] }
  const annotations = []
  for (const entry of data.entries) {
    const meta = data.catalog.scenes.find(row => row.id === entry.id)
    const images = entry.input.images.map(image => ({ id: image.id, sha256: sha256(entry.png), media_type: image.media_type }))
    const inputHash = sha256(entry.inputBytes)
    manifest.scenes.push({ ...meta, input_sha256: inputHash, audio: null, images })
    annotations.push({ schema_version: manifest.schema_version, scene_id: entry.id, input_sha256: inputHash,
      annotation_id: `AI-${entry.id}`, annotation_version: 'v0_1-unreviewed', provenance: 'synthetic_test_vector',
      reference_text: null, terms: null, key_point_ids: names(entry.gold.key_points),
      plan_criterion_ids: entry.gold.plan ? names(entry.gold.plan.checks) : null, judgments: [],
      image: entry.gold.visual ? { images: images.map(({ id, sha256 }) => ({ id, sha256 })),
        entity_ids: entry.gold.visual.entities, relation_ids: entry.gold.visual.relations, question_ids: names(entry.input.questions) } : null })
    await write(`inputs/${entry.id}.json`, entry.inputBytes)
    await write(`gold/${entry.id}.json`, entry.goldBytes)
    if (entry.png) {
      await write(`inputs/images/${entry.id}.png`, entry.png)
      await write(`control/images/${sha256(entry.png)}.png`, entry.png)
    }
  }
  await write('control/manifest.json', jsonBytes(manifest))
  await write('control/candidate-config.json', configuration)
  await write('control/protocol.md', protocol)
  await write('control/observations.jsonl', Buffer.alloc(0))
  await write('gold/annotations.jsonl', Buffer.from(annotations.map(row => JSON.stringify(row)).join('\n') + '\n'))
  const record = { schema_version: 'offerflow-synthetic-preparation/1', dataset_sha256: summary.dataset_sha256,
    provenance, candidate_execution: 'not_run', observed_outputs: 0, judgments: 0, actual_models: [], provider_calls: 0,
    candidate_root: 'inputs', withheld_roots: ['control', 'gold'], outputs,
    input_binding: 'Exact JSON bytes plus separately bound PNG bytes; not evidence of candidate execution.',
    boundary: 'Directory separation is not an OS sandbox. Give a candidate only inputs, not this checkout or the parent directory.' }
  await writeFile(join(target, 'preparation.json'), jsonBytes(record), { flag: 'wx', mode: 0o600 })
  return { output: target, dataset_sha256: summary.dataset_sha256, scenes: 40, observations: 0, candidate_execution: 'not_run' }
}

export async function decodeImages(output) {
  check(process.platform === 'darwin', 'Pixel decoding uses installed macOS sips; no downloader is provided')
  const data = await loadDataset(), summary = validateDataset(data), target = await newDirectory(output), records = []
  for (const entry of data.entries.filter(row => row.png)) {
    const source = join(target, `${entry.id}.png`), decoded = join(target, `${entry.id}.jpg`)
    await writeFile(source, entry.png, { flag: 'wx', mode: 0o600 })
    const args = ['--setProperty', 'format', 'jpeg', source, '--out', decoded]
    const result = spawnSync('/usr/bin/sips', args, { encoding: 'utf8', timeout: 20000, maxBuffer: 1024 * 1024 })
    const record = { scene: entry.id, source_sha256: sha256(entry.png), command: '/usr/bin/sips', args,
      status: result.status, signal: result.signal, error: result.error?.message ?? null, stdout: result.stdout, stderr: result.stderr }
    records.push(record)
    if (!result.error && result.status === 0) {
      await chmod(decoded, 0o600)
      const bytes = await boundedRead(decoded, 8 * 1024 * 1024)
      record.decoded = boundQualityImages(bindQualityImages([bytes]))[0]
      same([record.decoded.width, record.decoded.height, record.decoded.media_type], [1400, 900, 'image/jpeg'], 'decoded dimensions/type')
    } else {
      await writeFile(join(target, 'decode.json'), jsonBytes({ outcome: 'failed', records }), { flag: 'wx', mode: 0o600 })
      throw new Error(`Pixel decoding failed at ${entry.id}; partial evidence retained in ${target}`)
    }
  }
  await writeFile(join(target, 'decode.json'), jsonBytes({ outcome: 'decoded', decoder: 'macOS sips/ImageIO PNG to JPEG',
    dataset_sha256: summary.dataset_sha256, semantic_human_review: false, records }), { flag: 'wx', mode: 0o600 })
  return { output: target, decoded: records.length, semantic_human_review: false }
}

async function main(args) {
  const [command, ...options] = args
  if (command === 'validate' && options.length === 0) return validateDataset(await loadDataset())
  if (['prepare', 'decode-images'].includes(command) && options.length === 2 && options[0] === '--out' && options[1]) {
    return command === 'prepare' ? prepareDataset(options[1]) : decodeImages(options[1])
  }
  throw new Error('Usage: node dataset.mjs validate | prepare --out NEW_DIRECTORY | decode-images --out NEW_DIRECTORY')
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main(process.argv.slice(2)).then(result => console.log(JSON.stringify(result, null, 2)))
    .catch(error => { console.error(error.message); process.exitCode = 1 })
}
