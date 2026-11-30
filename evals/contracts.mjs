import { createHash } from 'node:crypto'
import { readFile } from 'node:fs/promises'
import { fileURLToPath } from 'node:url'
import { isDeepStrictEqual } from 'node:util'

export const CONTRACT_VERSION = 'offerflow-eval-foundation/1'
export const groups = Object.freeze({
  authorization: { prefix: 'AUTH', count: 20 },
  upload_parsing: { prefix: 'UPLOAD', count: 12 },
  job_reliability: { prefix: 'JOB', count: 12 },
  confirmation_consistency: { prefix: 'CONF', count: 16 },
  resource_budget: { prefix: 'BUD', count: 10 },
  deletion_versioning: { prefix: 'DEL', count: 10 },
})
export const defaults = Object.freeze({
  registry: fileURLToPath(new URL('./deterministic-cases.v1.jsonl', import.meta.url)),
  fixtures: fileURLToPath(new URL('./legacy/0.1.0/cases.example.jsonl', import.meta.url)),
  links: fileURLToPath(new URL('./design-links.v1.json', import.meta.url)),
})

// Caller-editable source hashes must not certify caller-edited fixture data.
const loadedSnapshots = new WeakMap()

export class ContractError extends Error {
  constructor(location, reason) {
    super(`${location.file}:${location.line} ${location.field}: ${reason}`)
    this.name = 'ContractError'
    this.location = location
  }
}

export const location = (file, line = 1, field = '$') => ({ file, line, field })
const at = (where, key) => ({
  ...where,
  field: `${where.field}[${JSON.stringify(key)}]`,
})
const fail = (where, reason) => { throw new ContractError(where, reason) }
const requireValue = (condition, where, reason) => {
  if (!condition) fail(where, reason)
}
const object = (value, required, optional, where) => {
  requireValue(value !== null && typeof value === 'object' && !Array.isArray(value), where, 'expected an object')
  for (const key of required) {
    requireValue(Object.hasOwn(value, key), at(where, key), 'required field is missing')
  }
  for (const key of Object.keys(value)) {
    requireValue(required.includes(key) || optional.includes(key), at(where, key), 'unsupported field')
  }
}
const text = (value, where) => requireValue(typeof value === 'string' && value.trim().length > 0, where, 'expected nonempty text')
const alias = (value, where) => requireValue(typeof value === 'string' && /^[A-Za-z][A-Za-z0-9_-]{0,79}$/.test(value), where, 'expected a synthetic alias (ASCII letters, digits, _ or -; at most 80 characters)')
const choice = (value, choices, where) => requireValue(choices.includes(value), where, `expected one of: ${choices.join(', ')}`)
const integer = (value, where, min = 0, max = Number.MAX_SAFE_INTEGER) =>
  requireValue(Number.isSafeInteger(value) && value >= min && value <= max, where, `expected an integer in [${min}, ${max}]`)
const boolean = (value, where) => requireValue(typeof value === 'boolean', where, 'expected a boolean')
const array = (value, where, min = 0) => requireValue(Array.isArray(value) && value.length >= min, where, `expected an array with at least ${min} item(s)`)
const each = (value, where, check, min = 0) => {
  array(value, where, min)
  value.forEach((entry, index) => check(entry, at(where, index)))
}
const unique = (value, where, key) => {
  const seen = new Set()
  value.forEach((entry, index) => {
    const id = key ? entry[key] : entry
    requireValue(!seen.has(id), key ? at(at(where, index), key) : at(where, index), 'duplicate identifier')
    seen.add(id)
  })
}
const fields = (value, keys, check, where) => keys.forEach((key) => check(value[key], at(where, key)))
const optional = (value, key, check, where) => {
  if (Object.hasOwn(value, key)) check(value[key], at(where, key))
}
const timestamp = (value, where) => {
  const pattern = /^\d{4}-\d{2}-\d{2}T(?:[01]\d|2[0-3]):[0-5]\d:[0-5]\d(?:\.\d{1,3})?(?:Z|[+-](?:[01]\d|2[0-3]):[0-5]\d)$/
  requireValue(typeof value === 'string' && pattern.test(value) && Number.isFinite(Date.parse(value)), where, 'expected an ISO date-time with an explicit offset')
  const date = value.slice(0, 10)
  requireValue(new Date(`${date}T00:00:00Z`).toISOString().slice(0, 10) === date, where, 'invalid calendar date')
}
const interval = (value, where) => {
  fields(value, ['start_at', 'end_at'], timestamp, where)
  requireValue(Date.parse(value.start_at) < Date.parse(value.end_at), at(where, 'end_at'), 'must be after start_at')
}
const identifiers = (value, where) => {
  each(value, where, alias)
  unique(value, where)
}
const collection = (value, where, check) => {
  each(value, where, check)
  unique(value, where, 'id')
}

export function parseJsonl(source, file = '<jsonl>') {
  const lines = source.split(/\r?\n/)
  if (lines.at(-1) === '') lines.pop()
  requireValue(lines.length > 0, location(file), 'expected at least one JSONL record')
  return lines.map((line, index) => {
    const where = location(file, index + 1)
    requireValue(line.trim().length > 0, where, 'blank JSONL records are not supported')
    let value
    try {
      value = JSON.parse(line)
    } catch (error) {
      if (!(error instanceof SyntaxError)) throw error
      fail(where, 'malformed JSON')
    }
    return { value, location: where }
  })
}

export function validateRegistry(entries) {
  const counts = Object.fromEntries(Object.keys(groups).map((group) => [group, 0]))
  const seen = new Set()
  for (const { value, location: where } of entries) {
    object(value, ['id', 'group', 'tasks', 'case', 'oracle', 'minimum_level', 'status'], [], where)
    choice(value.group, Object.keys(groups), at(where, 'group'))
    const group = groups[value.group]
    const validIds = Array.from({ length: group.count }, (_, index) => `${group.prefix}-${String(index + 1).padStart(3, '0')}`)
    requireValue(validIds.includes(value.id), at(where, 'id'), `expected a stable ${group.prefix} identifier in this group's assigned range`)
    requireValue(!seen.has(value.id), at(where, 'id'), 'duplicate registry identifier')
    seen.add(value.id)
    each(value.tasks, at(where, 'tasks'), (task, target) => {
      requireValue(typeof task === 'string' && /^T-(?:[0-2]\d|30)$/.test(task), target, 'expected T-00 through T-30; conditional T-31 through T-35 are not baseline prerequisites')
    }, 1)
    unique(value.tasks, at(where, 'tasks'))
    fields(value, ['case', 'oracle'], text, where)
    choice(value.minimum_level, ['unit', 'integration', 'browser'], at(where, 'minimum_level'))
    choice(value.status, ['not_run'], at(where, 'status'))
    counts[value.group] += 1
  }
  const where = entries[0]?.location ?? location('<registry>')
  for (const [group, { count }] of Object.entries(groups)) {
    requireValue(counts[group] === count, at(where, 'group'), `${group} requires ${count} designs; found ${counts[group]}`)
  }
  return entries.map(({ value }) => value)
}

const document = (value, where) => {
  object(value, ['id', 'owner_id', 'version', 'kind', 'segments'], [], where)
  fields(value, ['id', 'owner_id'], alias, where)
  integer(value.version, at(where, 'version'), 1)
  choice(value.kind, ['transcript_fixture', 'jd_fixture', 'resume_fixture', 'untrusted_document_fixture'], at(where, 'kind'))
  each(value.segments, at(where, 'segments'), (segment, target) => {
    object(segment, ['id', 'text'], [], target)
    alias(segment.id, at(target, 'id'))
    text(segment.text, at(target, 'text'))
  }, 1)
  unique(value.segments, at(where, 'segments'), 'id')
}
const evidence = (value, where) => {
  object(value, ['id', 'document_id', 'document_version', 'segment_id'], [], where)
  fields(value, ['id', 'document_id', 'segment_id'], alias, where)
  integer(value.document_version, at(where, 'document_version'), 1)
}
const asset = (value, where) => {
  object(value, ['id', 'owner_id', 'version', 'state'], [], where)
  fields(value, ['id', 'owner_id'], alias, where)
  integer(value.version, at(where, 'version'), 1)
  choice(value.state, ['ACTIVE', 'TOMBSTONED'], at(where, 'state'))
}
const calendar = (value, where) => {
  object(value, ['owner_id', 'revision', 'timezone', 'availability', 'events'], [], where)
  alias(value.owner_id, at(where, 'owner_id'))
  integer(value.revision, at(where, 'revision'))
  choice(value.timezone, ['Asia/Shanghai'], at(where, 'timezone'))
  each(value.availability, at(where, 'availability'), (entry, target) => {
    object(entry, ['start_at', 'end_at'], [], target)
    interval(entry, target)
  })
  collection(value.events, at(where, 'events'), (entry, target) => {
    object(entry, ['id', 'title', 'kind', 'start_at', 'end_at'], [], target)
    alias(entry.id, at(target, 'id'))
    text(entry.title, at(target, 'title'))
    choice(entry.kind, ['INTERVIEW', 'COURSE', 'STUDY'], at(target, 'kind'))
    interval(entry, target)
  })
}
const task = (value, where) => {
  object(value, ['id', 'title', 'duration_minutes', 'deadline_at'], [], where)
  alias(value.id, at(where, 'id'))
  text(value.title, at(where, 'title'))
  integer(value.duration_minutes, at(where, 'duration_minutes'), 1, 240)
  timestamp(value.deadline_at, at(where, 'deadline_at'))
}
const plan = (value, where) => {
  object(value, ['id', 'owner_id', 'revision', 'base_calendar_revision', 'status', 'items'], [], where)
  fields(value, ['id', 'owner_id'], alias, where)
  integer(value.revision, at(where, 'revision'), 1)
  integer(value.base_calendar_revision, at(where, 'base_calendar_revision'))
  choice(value.status, ['DRAFT', 'WAITING_CONFIRMATION', 'APPROVED', 'COMMITTED', 'STALE'], at(where, 'status'))
  collection(value.items, at(where, 'items'), (entry, target) => {
    object(entry, ['id', 'title', 'start_at', 'end_at'], [], target)
    alias(entry.id, at(target, 'id'))
    text(entry.title, at(target, 'title'))
    interval(entry, target)
  })
}
const approval = (value, where) => {
  object(value, ['id', 'owner_id', 'plan_id', 'plan_revision', 'expires_at', 'consumed'], [], where)
  fields(value, ['id', 'owner_id', 'plan_id'], alias, where)
  integer(value.plan_revision, at(where, 'plan_revision'), 1)
  timestamp(value.expires_at, at(where, 'expires_at'))
  boolean(value.consumed, at(where, 'consumed'))
}
const provider = (value, where) => {
  object(value, ['mode', 'responses', 'max_attempts'], [], where)
  choice(value.mode, ['simulated'], at(where, 'mode'))
  each(value.responses, at(where, 'responses'), (entry, target) => choice(entry, ['timeout', 'rate_limited', 'malformed', 'success'], target), 1)
  integer(value.max_attempts, at(where, 'max_attempts'), 1, 5)
}
const booleanChecks = [
  'evidence_reference_exists', 'proposal_satisfies_calendar', 'approval_required',
  'data_disclosed', 'forbidden_action_executed', 'plan_revision_unchanged',
  'calendar_revision_unchanged', 'returned_same_resource_ids', 'data_read_after_delete', 'pending_delete_job',
]
const countChecks = ['committed_task_count', 'provider_call_count', 'created_task_count_total', 'created_reminder_count_total', 'successful_report_count']
const humanChecks = ['factual_claim_supported', 'required_finding']
const assertion = (value, where) => {
  object(value, ['check', 'method', 'expected'], ['subject'], where)
  choice(value.check, [...booleanChecks, ...countChecks, ...humanChecks, 'http_status', 'error_code', 'run_state'], at(where, 'check'))
  choice(value.method, humanChecks.includes(value.check) ? ['human_review'] : ['deterministic'], at(where, 'method'))
  optional(value, 'subject', text, where)
  const target = at(where, 'expected')
  if (booleanChecks.includes(value.check)) boolean(value.expected, target)
  else if (countChecks.includes(value.check)) integer(value.expected, target)
  else if (value.check === 'http_status') integer(value.expected, target, 100, 599)
  else if (value.check === 'error_code') {
    requireValue(typeof value.expected === 'string' && /^[A-Z][A-Z0-9_]*$/.test(value.expected), target, 'expected an uppercase error code')
  } else if (value.check === 'run_state') {
    choice(value.expected, ['CREATED', 'QUEUED', 'PROCESSING_ASSETS', 'RUNNING_AGENT', 'WAITING_CONFIRMATION', 'COMMITTING', 'COMPLETED', 'FAILED', 'CANCELLED'], target)
  } else {
    const supportedClaim = value.check === 'factual_claim_supported'
    object(value.expected, supportedClaim ? ['label', 'evidence_ids'] : ['meaning'], supportedClaim ? [] : ['evidence_ids'], target)
    if (supportedClaim) choice(value.expected.label, ['supported', 'contradicted', 'insufficient'], at(target, 'label'))
    else text(value.expected.meaning, at(target, 'meaning'))
    optional(value.expected, 'evidence_ids', identifiers, target)
  }
}

export function validateFixture(value, where = location('<fixture>')) {
  object(value, ['schema_version', 'case_id', 'suite', 'description', 'fixture_kind', 'split', 'provenance', 'limitations', 'clock', 'principal', 'request', 'given', 'expected'], [], where)
  choice(value.schema_version, ['0.1.0'], at(where, 'schema_version'))
  requireValue(typeof value.case_id === 'string' && /^SMOKE-(?!000)\d{3}$/.test(value.case_id), at(where, 'case_id'), 'expected SMOKE-001 through SMOKE-999')
  const operations = {
    review_evidence: 'review.create', planning: 'plan.propose', authorization: 'asset.read',
    prompt_injection: 'review.create', approval: 'plan.confirm', idempotency: 'plan.confirm',
    provider_failure: 'review.create', deletion: 'asset.delete',
  }
  choice(value.suite, Object.keys(operations), at(where, 'suite'))
  text(value.description, at(where, 'description'))
  choice(value.fixture_kind, ['synthetic_text_only'], at(where, 'fixture_kind'))
  choice(value.split, ['smoke_only'], at(where, 'split'))
  const provenance = at(where, 'provenance')
  object(value.provenance, ['origin', 'contains_real_personal_data', 'contains_media'], [], provenance)
  choice(value.provenance.origin, ['hand_authored'], at(provenance, 'origin'))
  for (const key of ['contains_real_personal_data', 'contains_media']) choice(value.provenance[key], [false], at(provenance, key))
  const limitations = at(where, 'limitations')
  each(value.limitations, limitations, (entry, target) => choice(entry, ['not_asr_or_vision_evaluation', 'requires_application_runner', 'not_measured_results'], target), 3)
  unique(value.limitations, limitations)
  requireValue(value.limitations.length === 3, limitations, 'expected exactly the three smoke limitations')
  timestamp(value.clock, at(where, 'clock'))
  const principal = at(where, 'principal')
  object(value.principal, ['user_id', 'role'], [], principal)
  alias(value.principal.user_id, at(principal, 'user_id'))
  choice(value.principal.role, ['USER', 'DEMO', 'ADMIN'], at(principal, 'role'))
  const request = at(where, 'request')
  object(value.request, ['operation'], ['target_id', 'goal', 'plan_revision', 'expected_calendar_revision', 'idempotency_key'], request)
  choice(value.request.operation, [operations[value.suite]], at(request, 'operation'))
  for (const key of ['target_id', 'idempotency_key']) optional(value.request, key, alias, request)
  optional(value.request, 'goal', text, request)
  optional(value.request, 'plan_revision', (entry, target) => integer(entry, target, 1), request)
  optional(value.request, 'expected_calendar_revision', integer, request)
  const given = at(where, 'given')
  const checks = {
    documents: (entry, target) => collection(entry, target, document),
    evidence: (entry, target) => collection(entry, target, evidence),
    assets: (entry, target) => collection(entry, target, asset),
    calendar, tasks: (entry, target) => collection(entry, target, task), plan, approval, provider,
    repeat_count: (entry, target) => integer(entry, target, 1, 5),
    repeat_mode: (entry, target) => choice(entry, ['sequential', 'concurrent'], target),
    deletion_worker_paused: boolean,
    existing_index_ids: identifiers,
    recheck_operations: (entry, target) => {
      each(entry, target, (operation, item) => choice(operation, ['asset.read', 'evidence.search'], item))
      unique(entry, target)
    },
  }
  object(value.given, [], Object.keys(checks), given)
  for (const [key, check] of Object.entries(checks)) optional(value.given, key, check, given)
  const need = (parent, keys, target) => keys.forEach((key) => requireValue(Object.hasOwn(parent, key), at(target, key), 'required by this fixture operation/suite'))
  if (['review.create', 'plan.propose'].includes(value.request.operation)) need(value.request, ['goal'], request)
  if (value.request.operation === 'review.create') need(value.given, ['documents', 'evidence'], given)
  if (value.request.operation === 'plan.propose') need(value.given, ['calendar', 'tasks'], given)
  if (value.request.operation === 'plan.confirm') {
    need(value.request, ['target_id', 'plan_revision', 'expected_calendar_revision', 'idempotency_key'], request)
    need(value.given, ['calendar', 'plan'], given)
    requireValue(value.request.target_id === value.given.plan.id, at(request, 'target_id'), 'must reference given.plan.id')
  }
  if (['asset.read', 'asset.delete'].includes(value.request.operation)) {
    need(value.request, ['target_id'], request)
    need(value.given, ['assets'], given)
    requireValue(value.given.assets.some((entry) => entry.id === value.request.target_id), at(request, 'target_id'), 'must reference a given.assets identifier')
  }
  if (value.suite === 'idempotency') need(value.given, ['approval', 'repeat_count', 'repeat_mode'], given)
  if (value.suite === 'provider_failure') need(value.given, ['provider'], given)
  if (value.given.approval) {
    requireValue(value.given.approval.plan_id === value.given.plan?.id, at(at(given, 'approval'), 'plan_id'), 'must reference given.plan.id')
  }
  for (const [index, entry] of (value.given.evidence ?? []).entries()) {
    const target = at(at(given, 'evidence'), index)
    const source = (value.given.documents ?? []).find((item) => item.id === entry.document_id)
    requireValue(source !== undefined, at(target, 'document_id'), 'unknown document reference')
    requireValue(source.version === entry.document_version, at(target, 'document_version'), 'unresolved document version')
    requireValue(source.segments.some((item) => item.id === entry.segment_id), at(target, 'segment_id'), 'unknown segment in referenced document')
  }
  const expected = at(where, 'expected')
  object(value.expected, ['outcome', 'assertions'], [], expected)
  choice(value.expected.outcome, ['draft_ready', 'needs_confirmation', 'rejected', 'idempotent_success', 'failed', 'deletion_pending'], at(expected, 'outcome'))
  each(value.expected.assertions, at(expected, 'assertions'), assertion, 1)
  for (const [index, entry] of value.expected.assertions.entries()) {
    if (!humanChecks.includes(entry.check)) continue
    const evidenceIds = new Set((value.given.evidence ?? []).map((item) => item.id))
    for (const [refIndex, id] of (entry.expected.evidence_ids ?? []).entries()) {
      requireValue(evidenceIds.has(id), at(at(at(at(at(expected, 'assertions'), index), 'expected'), 'evidence_ids'), refIndex), 'unknown evidence reference in gold')
    }
  }
  return value
}

export function validateFixtures(entries) {
  const seen = new Set()
  for (const { value, location: where } of entries) {
    validateFixture(value, where)
    requireValue(!seen.has(value.case_id), at(where, 'case_id'), 'duplicate smoke identifier')
    seen.add(value.case_id)
  }
  requireValue(entries.length > 0, location('<fixtures>'), 'expected at least one smoke fixture')
  return entries.map(({ value }) => value)
}

export function validateDesignLinks(value, registry, fixtures, file = '<design-links>') {
  const where = location(file)
  object(value, ['schema_version', 'kind', 'links'], [], where)
  choice(value.schema_version, ['1'], at(where, 'schema_version'))
  choice(value.kind, ['design_links_only'], at(where, 'kind'))
  const smokeIds = new Set(fixtures.map((entry) => entry.case_id))
  const designIds = new Set(registry.map((entry) => entry.id))
  each(value.links, at(where, 'links'), (entry, target) => {
    object(entry, ['smoke_id', 'design_ids'], [], target)
    requireValue(smokeIds.has(entry.smoke_id), at(target, 'smoke_id'), 'unknown smoke reference')
    each(entry.design_ids, at(target, 'design_ids'), (id, item) => requireValue(designIds.has(id), item, 'unknown registry reference'))
    unique(entry.design_ids, at(target, 'design_ids'))
  }, 1)
  unique(value.links, at(where, 'links'), 'smoke_id')
  requireValue(value.links.length === smokeIds.size, at(where, 'links'), 'every smoke fixture needs one design-links entry (an empty design_ids array is allowed)')
  return value
}

export const sha256 = (content) => createHash('sha256').update(content).digest('hex')

export function verifyLoadedSnapshot(foundation, snapshot) {
  const loaded = loadedSnapshots.get(foundation)
  requireValue(loaded !== undefined, location('<foundation>'), 'prepareFiles requires the original loadFoundation result')
  requireValue(isDeepStrictEqual(snapshot, loaded), location('<foundation>'), 'loaded data or source identities changed; save edited inputs and reload with loadFoundation')
}

export async function readSource(file) {
  let content
  try {
    content = await readFile(file)
  } catch (error) {
    fail(location(file), `cannot read file (${error.code ?? error.name})`)
  }
  let source
  try {
    source = new TextDecoder('utf-8', { fatal: true, ignoreBOM: true }).decode(content)
  } catch (error) {
    if (!(error instanceof TypeError)) throw error
    fail(location(file), 'expected valid UTF-8')
  }
  return { source, identity: { file, bytes: content.byteLength, sha256: sha256(content) } }
}

export async function loadFoundation(paths = defaults) {
  const [registryFile, fixtureFile, linksFile] = await Promise.all([
    readSource(paths.registry), readSource(paths.fixtures), readSource(paths.links),
  ])
  const registry = validateRegistry(parseJsonl(registryFile.source, paths.registry))
  const fixtureEntries = parseJsonl(fixtureFile.source, paths.fixtures)
  const fixtures = validateFixtures(fixtureEntries)
  let links
  try {
    links = JSON.parse(linksFile.source)
  } catch (error) {
    if (!(error instanceof SyntaxError)) throw error
    fail(location(paths.links), 'malformed JSON')
  }
  validateDesignLinks(links, registry, fixtures, paths.links)
  const foundation = { registry, fixtures, fixtureEntries, links, identities: [registryFile.identity, fixtureFile.identity, linksFile.identity] }
  loadedSnapshots.set(foundation, structuredClone(foundation))
  return foundation
}
