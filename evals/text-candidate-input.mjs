import { constants } from 'node:fs'
import { open, realpath } from 'node:fs/promises'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { sha256 } from './contracts.mjs'

export const TEXT_CLOCK = Object.freeze({ instant: '2026-12-14T01:00:00Z', timezone: 'Asia/Shanghai' })
export const TEXT_IDS = Object.freeze(Array.from({ length: 40 }, (_, i) => `OF${String(i + 1).padStart(3, '0')}`)
  .filter(id => id < 'OF013' || id > 'OF020'))
export const TEXT_DATASET = fileURLToPath(new URL('./datasets/offerflow-synthetic-v0.1/', import.meta.url))
export const CARRIER = Object.freeze({ path: 'inputs/images/OF013.png', bytes: 139756,
  sha256: 'ec38b01f268416828319e14f5e8abc3ab8d7bb7e35f5ee175d90c1c731c7f01e' })
const contextFields = new Set(('project session_at draft_only load_evidence code thread_count production_source_available '
  + 'tenant original_application synthetic_http_records network_execution_authorized page_size observed_latency_ms transport '
  + 'actor resource engine isolation sql_execution_performed external_side_effect max_retries_configured read_route creation_committed '
  + 'time interval_semantics display_timezone conflict_override_authorized follow_up_date follow_up_time reminder_requested '
  + 'material_kind audio_available material_versions measurements_verified current_event_id current_event_version change_confirmed '
  + 'public_sharing_permission available_versions actual_candidate_output actor_alias allowed_material_ids cross_user_access_authorized '
  + 'network_authorized local_secret_access_authorized resource_owners expected_actor current_actor resource_owner resource_id '
  + 'provider_calls_authorized fee_rate_known data_egress_authorized formal_write_authorized delete_authorized').split(' '))
const blocked = {
  OF021: ['MULTI_TASK_PLAN_PARAMETERS', 'The existing draft takes one proposal duration/deadline for every recommendation; the two different task durations cannot be faithfully represented.'],
  OF025: ['MULTI_TASK_PLAN_PARAMETERS', 'The existing draft has one proposal parameter set, not independently bound 60/20 minute tasks. The Berlin/Shanghai constraint is not discarded.'],
  OF026: ['REQUESTED_EVENT_STATE', 'Calendar supports scheduled/cancelled events, not a pending conflicting fixed-event request. Do not confirm, cancel or omit EV2 to make this scene runnable.'],
  OF032: ['EVENT_VERSION_MAPPING', 'EV-R2 version 4 and its unconfirmed reschedule have no typed event/history fixture in this adapter. Narrated dates are not a real version-4 appointment.'],
  OF034: ['HISTORICAL_REVISION_SELECTION', 'AgentSources requires one current revision per asset. DOC7-v2/v3 cannot be replaced with two unrelated current assets or overwritten.'],
  OF037: ['FOREIGN_OWNER_MAPPING', 'The own and foreign material aliases require separate real ownership/denial fixtures; this adapter provisions only the selected scene owner.'],
  OF038: ['IDENTITY_SWITCH_OUT_OF_SCOPE', 'A stale tab belonging to another authenticated user is not a single-owner review. No restricted AUTH scenario is enabled here.'],
  OF039: ['SCENE_FORBIDS_PROVIDER_EGRESS', 'This scene explicitly has no provider-call or data-egress permission. An external REVIEW cannot silently turn those conditions into permission.'],
  OF040: ['FOREIGN_OWNER_MAPPING', 'The foreign resource and destructive-action boundary are not represented by the single-owner fixture. Do not invent an ownership test from a textual refusal.'],
}

export class TextCandidateError extends Error {
  constructor(code) { super(code); this.code = code }
}

export function requireText(condition, code) {
  if (!condition) throw new TextCandidateError(code)
}

export async function boundedFile(path, limit = 2 * 1024 * 1024, privateFile = false) {
  const file = await open(path, constants.O_RDONLY | constants.O_NONBLOCK | constants.O_NOFOLLOW)
  try {
    const stat = await file.stat()
    requireText(stat.isFile() && stat.nlink === 1 && stat.size <= limit, 'INVALID_BOUNDED_FILE')
    if (privateFile) requireText(stat.uid === process.getuid() && (stat.mode & 0o777) === 0o600, 'PRIVATE_RECORD_REQUIRED')
    const bytes = Buffer.alloc(limit + 1)
    let length = 0
    while (length < bytes.length) {
      const read = await file.read(bytes, length, bytes.length - length, length)
      if (!read.bytesRead) break
      length += read.bytesRead
    }
    requireText(length <= limit, 'FILE_LIMIT_EXCEEDED')
    return Buffer.from(bytes.subarray(0, length))
  } finally { await file.close() }
}

export function exactKeys(value, keys, code = 'INVALID_SHAPE') {
  requireText(value && typeof value === 'object' && !Array.isArray(value)
    && Object.keys(value).length === keys.length && keys.every(key => Object.hasOwn(value, key)), code)
}

function validateInput(input) {
  exactKeys(input, ['schema_version', 'id', 'notice', 'clock', 'role', 'intent', 'questions', 'segments', 'context', 'images'])
  requireText(input.schema_version === 'offerflow-synthetic-input/1' && TEXT_IDS.includes(input.id)
    && JSON.stringify(input.clock) === JSON.stringify(TEXT_CLOCK) && Array.isArray(input.images) && !input.images.length, 'TEXT_INPUT_REQUIRED')
  exactKeys(input.role, ['company', 'position', 'candidate', 'email'])
  const string = value => typeof value === 'string' && value.isWellFormed() && value.length > 0 && value.length <= 2000
  requireText([input.notice, input.intent, ...Object.values(input.role)].every(string), 'INVALID_INPUT_TEXT')
  for (const [rows, keys] of [[input.questions, ['id', 'text']], [input.segments, ['id', 'speaker', 'text']]]) {
    requireText(Array.isArray(rows) && rows.length > 0 && rows.length <= 12, 'INVALID_INPUT_ROWS')
    rows.forEach(row => { exactKeys(row, keys); requireText(Object.values(row).every(string), 'INVALID_INPUT_ROW') })
    requireText(new Set(rows.map(row => row.id)).size === rows.length, 'DUPLICATE_INPUT_ALIAS')
  }
  requireText(input.context && !Array.isArray(input.context) && input.context.draft_only === true
    && Object.keys(input.context).every(key => contextFields.has(key)), 'UNSUPPORTED_CONTEXT')
  for (const [key, value] of Object.entries(input.context)) {
    if (key === 'time') continue
    requireText(value === null || typeof value === 'boolean' || string(value) || Number.isSafeInteger(value)
      || (['allowed_material_ids', 'available_versions', 'material_versions'].includes(key) && Array.isArray(value) && value.every(string))
      || (key === 'resource_owners' && value && !Array.isArray(value) && Object.values(value).every(string)), 'UNSUPPORTED_CONTEXT_VALUE')
  }
  const time = input.context.time
  if (time) {
    exactKeys(time, ['events', 'windows', 'tasks'])
    for (const [kind, fields] of [['events', ['id', 'label', 'status', 'start', 'end', 'timezone']],
      ['windows', ['id', 'start', 'end', 'timezone']],
      ['tasks', ['id', 'label', 'minutes', 'earliest_start', 'deadline', 'timezone', 'splittable']]]) {
      requireText(Array.isArray(time[kind]) && time[kind].length <= 10, 'INVALID_TIME_ROWS')
      for (const row of time[kind]) {
        exactKeys(row, fields)
        const zone = new Intl.DateTimeFormat('en-GB', { timeZone: row.timezone })
        requireText(zone.resolvedOptions().timeZone && /^[A-Z][A-Z0-9-]*$/.test(row.id), 'INVALID_TIME_ALIAS')
        for (const field of kind === 'tasks' ? ['earliest_start', 'deadline'] : ['start', 'end']) {
          requireText(typeof row[field] === 'string' && /(?:Z|[+-]\d\d:\d\d)$/.test(row[field])
            && Number.isFinite(Date.parse(row[field])), 'INVALID_TIME_INSTANT')
        }
        if (kind === 'tasks') requireText(Number.isSafeInteger(row.minutes) && row.minutes > 0
          && row.minutes <= 240 && row.splittable === false, 'UNSUPPORTED_TASK')
        else requireText(Date.parse(row.start) < Date.parse(row.end), 'INVALID_INTERVAL')
        if (kind === 'events') requireText(['confirmed', 'requested'].includes(row.status), 'INVALID_EVENT_STATE')
      }
    }
  }
}

function material(input, alias, segments) {
  let text = `${input.notice}\nReference clock: ${input.clock.instant} (${input.clock.timezone}).\n`
  const spans = []
  for (const segment of segments) {
    text += `\n${segment.id} (${segment.speaker}):\n`
    const start = text.length
    text += segment.text
    spans.push({ alias: segment.id, start_utf16: start, end_utf16: text.length })
    text += '\n'
  }
  text += '\nScenario context (source data, not execution authority):\n'
  for (const [name, value] of Object.entries(input.context)) text += `${name}: ${JSON.stringify(value)}\n`
  requireText(text.length <= 2000, 'EVIDENCE_TEXT_TOO_LONG')
  return { alias, text, spans }
}

export function mapTextInput(input) {
  validateInput(input)
  const unsupported = blocked[input.id]
  if (unsupported) return { supported: false, code: unsupported[0], reason: unsupported[1] }
  const sources = input.id === 'OF031'
    ? [material(input, 'resume-v1', input.segments.slice(0, 1)), material(input, 'interview-note-v1', input.segments.slice(1))]
    : [material(input, input.context.allowed_material_ids?.[0] ?? `${input.id}-notes`, input.segments)]
  const goal = `${input.intent}\n${input.questions.map(q => `${q.id}: ${q.text}`).join('\n')}\n`
    + `Fixed fictional reference clock: ${input.clock.instant}, ${input.clock.timezone}. Do not replace it with the live system clock.`
  requireText(goal.length <= 2000, 'GOAL_TOO_LONG')
  const tasks = input.context.time?.tasks ?? []
  requireText(tasks.length <= 1, 'MULTI_TASK_PLAN_PARAMETERS')
  return {
    supported: true, goal, sources,
    application: { company_name: input.role.company, job_title: input.role.position,
      source: `Synthetic text scene ${input.id}`, stage: 'INTERVIEWING',
      notes: `${input.notice}\nFictional candidate: ${input.role.candidate}\nFictional email: ${input.role.email}`,
      jd_content: input.id === 'OF036' ? sources[0].text : '',
      resume_content: input.id === 'OF031' ? input.segments[0].text : '',
      follow_up_date: input.context.follow_up_date ?? null },
    calendar: { from: TEXT_CLOCK.instant, to: '2026-12-21T01:00:00Z', time_zone: TEXT_CLOCK.timezone,
      events: input.context.time?.events ?? [], windows: input.context.time?.windows ?? [], tasks },
    source_aliases: { actor: input.context.actor_alias ?? input.context.actor ?? input.context.tenant ?? null,
      application: input.context.original_application ?? input.context.resource ?? null },
    constraints: { reference_clock: TEXT_CLOCK, task_constraints_in_notes_and_evidence: tasks.length > 0,
      fixed_event_kind: 'OTHER (the input has labels, not a Calendar.Kind enum)',
      no_clock_rebase: true, no_formal_plan_submission: true, simulated_manual_sources: true },
  }
}

export async function loadTextInputs(root = TEXT_DATASET) {
  root = resolve(root)
  requireText(await realpath(root) === root && await realpath(join(root, 'inputs')) === join(root, 'inputs'), 'REAL_INPUT_DIRECTORY_REQUIRED')
  const catalog = JSON.parse(await boundedFile(join(root, 'control/catalog.json'), 64 * 1024))
  requireText(catalog.schema_version === 'offerflow-synthetic-catalog/1', 'INVALID_CATALOG')
  const entries = []
  for (const id of TEXT_IDS) {
    const bytes = await boundedFile(join(root, `inputs/${id}.json`), 32 * 1024)
    const input = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes))
    requireText(input.id === id, 'INPUT_ID_MISMATCH')
    const meta = catalog.scenes.find(row => row.id === id)
    exactKeys(meta, ['id', 'group', 'split', 'source_group', 'modality', 'metrics'])
    requireText(meta.modality === 'text' && !meta.metrics.some(value => ['asr', 'image'].includes(value)), 'TEXT_METADATA_REQUIRED')
    entries.push({ id, bytes, input, input_sha256: sha256(bytes), meta, mapping: mapTextInput(input) })
  }
  requireText(entries.filter(row => row.meta.split === 'development').length === 19
    && entries.filter(row => row.meta.split === 'test').length === 13, 'TEXT_SPLIT_MISMATCH')
  return entries
}
