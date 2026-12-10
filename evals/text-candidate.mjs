import { constants } from 'node:fs'
import { mkdir, open, readdir, realpath, stat, unlink } from 'node:fs/promises'
import { randomUUID } from 'node:crypto'
import { dirname, join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { isDeepStrictEqual } from 'node:util'
import { setTimeout as sleep } from 'node:timers/promises'
import { sha256 } from './contracts.mjs'
import { boundedFile, CARRIER, exactKeys, loadTextInputs, mapTextInput, requireText as check, TextCandidateError, TEXT_CLOCK, TEXT_DATASET, TEXT_IDS } from './text-candidate-input.mjs'

const ROOT = fileURLToPath(new URL('../', import.meta.url))
const jsonBytes = value => Buffer.from(`${JSON.stringify(value, null, 2)}\n`)
const hash = value => sha256(jsonBytes(value))
const uuid = value => typeof value === 'string' && /^[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}$/.test(value)
const digest = value => typeof value === 'string' && /^[a-f0-9]{64}$/.test(value)
const terminal = new Set(['COMPLETED', 'FAILED', 'WAITING_INPUT', 'CANCELLED', 'EXPIRED'])
const code = error => error instanceof TextCandidateError ? error.code : 'TEXT_ADAPTER_STOPPED'
const query = values => new URLSearchParams(values).toString()

async function privateDirectory(path, create = false) {
  path = resolve(path)
  if (create) await mkdir(path, { mode: 0o700 })
  const info = await stat(path)
  check(await realpath(path) === path && info.isDirectory() && info.uid === process.getuid()
    && (info.mode & 0o777) === 0o700, 'PRIVATE_DIRECTORY_REQUIRED')
  return path
}

async function writeNew(path, value) {
  const bytes = Buffer.isBuffer(value) ? value : jsonBytes(value)
  const file = await open(path, constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL | constants.O_NOFOLLOW, 0o600)
  try { await file.writeFile(bytes); await file.sync() } finally { await file.close() }
  const directory = await open(dirname(path), constants.O_RDONLY)
  try { await directory.sync() } finally { await directory.close() }
  return sha256(bytes)
}

async function readJson(path, optional = false) {
  try { return JSON.parse(await boundedFile(path, 2 * 1024 * 1024, true)) }
  catch (error) {
    if (optional && error.code === 'ENOENT') return null
    throw error
  }
}

export async function adapterIdentity() {
  const files = []
  for (const path of ['evals/text-candidate.mjs', 'evals/text-candidate-input.mjs', 'evals/contracts.mjs']) {
    files.push({ path, sha256: sha256(await boundedFile(join(ROOT, path))) })
  }
  return { files, sha256: hash(files) }
}

export async function prepareTextCandidate(target, dataset = TEXT_DATASET) {
  const entries = await loadTextInputs(dataset)
  const source = await adapterIdentity()
  const protocol = await boundedFile(join(ROOT, 'evals/protocol.md'))
  const carrier = await boundedFile(join(dataset, CARRIER.path), 256 * 1024)
  check(carrier.length === CARRIER.bytes && sha256(carrier) === CARRIER.sha256, 'LOCAL_CARRIER_CHANGED')
  target = await privateDirectory(target, true)
  for (const directory of ['inputs', 'control', 'scenes']) await privateDirectory(join(target, directory), true)
  for (const entry of entries) await writeNew(join(target, `inputs/${entry.id}.json`), entry.bytes)
  const batch = { schema_version: 'offerflow-text-batch/1', id: randomUUID(), adapter: source,
    reference_clock: TEXT_CLOCK, carrier: { ...CARRIER, path: join(resolve(dataset), CARRIER.path),
      purpose: 'Local DEMO/manual evidence carrier only; never supplied to REVIEW or scored as an image scene.' },
    protocol_sha256: sha256(protocol), created_at: new Date().toISOString(),
    scenes: entries.map(({ id, input_sha256, meta, mapping }) => ({ id, input_sha256, meta, mapping })),
    dataset_sha256: hash(entries.map(({ id, input_sha256 }) => ({ id, input_sha256 }))),
    boundary: 'No credentials or HTTP. Only allowlisted input text can reach the product. Control/gold are not model input.' }
  await writeNew(join(target, 'control/protocol.md'), protocol)
  await writeNew(join(target, 'batch.json'), batch)
  return summarize(batch)
}

function summarize(batch) {
  return { batch_id: batch.id, scenes: batch.scenes.length, supported: batch.scenes.filter(row => row.mapping.supported).map(row => row.id),
    blocked: batch.scenes.filter(row => !row.mapping.supported).map(row => ({ id: row.id, ...row.mapping })),
    provider_requests: 0, credential_reads: 0, execution: 'not_run' }
}

async function loadBatch(path) {
  const root = await privateDirectory(path)
  for (const directory of ['inputs', 'control', 'scenes']) await privateDirectory(join(root, directory))
  const batchBytes = await boundedFile(join(root, 'batch.json'), 2 * 1024 * 1024, true), batch = JSON.parse(batchBytes)
  check(batch.schema_version === 'offerflow-text-batch/1' && uuid(batch.id)
    && isDeepStrictEqual(batch.scenes.map(row => row.id), TEXT_IDS)
    && isDeepStrictEqual(batch.adapter, await adapterIdentity()), 'BATCH_OR_ADAPTER_CHANGED')
  check(isDeepStrictEqual(batch.reference_clock, TEXT_CLOCK), 'REFERENCE_CLOCK_CHANGED')
  check(batch.carrier.sha256 === CARRIER.sha256 && batch.carrier.bytes === CARRIER.bytes
    && batch.carrier.path.endsWith(`/${CARRIER.path}`), 'LOCAL_CARRIER_CHANGED')
  for (const row of batch.scenes) {
    const bytes = await boundedFile(join(root, `inputs/${row.id}.json`), 32 * 1024, true)
    check(sha256(bytes) === row.input_sha256 && isDeepStrictEqual(mapTextInput(JSON.parse(bytes)), row.mapping), 'PREPARED_INPUT_CHANGED')
  }
  check(hash(batch.scenes.map(({ id, input_sha256 }) => ({ id, input_sha256 }))) === batch.dataset_sha256, 'DATASET_BINDING_CHANGED')
  check(sha256(await boundedFile(join(root, 'control/protocol.md'), 2 * 1024 * 1024, true)) === batch.protocol_sha256, 'PROTOCOL_BINDING_CHANGED')
  return { root, batch, batch_sha256: sha256(batchBytes) }
}

export async function dryRunTextCandidate(path) {
  if (path) return summarize((await loadBatch(path)).batch)
  const entries = await loadTextInputs()
  return summarize({ id: null, scenes: entries })
}

function policyConsent(policy, maximum) {
  const fields = ['channel', 'mode', 'endpoint', 'model', 'authentication', 'billing_contract', 'fixture_input_million_micros',
    'fixture_cached_input_million_micros', 'fixture_output_million_micros', 'fixture_max_input_tokens', 'max_output_tokens',
    'fixture_audio_maximum_micros', 'limits', 'external_contract']
  exactKeys(policy, fields)
  exactKeys(policy.limits, ['request_micros', 'owner_daily_micros', 'global_daily_micros'])
  exactKeys(policy.external_contract, ['approved', 'approval_reference', 'version', 'maximum_micros', 'credential_source', 'keychain_read_approved'])
  check(policy.channel === 'REVIEW' && policy.mode === 'EXTERNAL' && policy.endpoint === 'https://www.dmxapi.cn/v1'
    && policy.model === 'qwen-plus' && policy.authentication === 'BEARER'
    && policy.billing_contract === 'PUBLIC_QWEN_PLUS_TEXT_CEILING_ACCOUNT_CHARGE_UNKNOWN'
    && [policy.fixture_input_million_micros, policy.fixture_output_million_micros, policy.fixture_max_input_tokens, policy.fixture_audio_maximum_micros].every(x => x === 0)
    && policy.fixture_cached_input_million_micros === null
    && Number.isSafeInteger(policy.max_output_tokens) && policy.max_output_tokens > 0 && policy.max_output_tokens <= 8192
    && policy.external_contract.approved === true && policy.external_contract.version === 'qwen-plus-text-2026-12-09-v1'
    && policy.external_contract.maximum_micros === 300000 && policy.external_contract.credential_source === 'ENV'
    && policy.external_contract.keychain_read_approved === false
    && /^[A-Za-z0-9._:/-]{1,160}$/.test(policy.external_contract.approval_reference), 'EXTERNAL_TEXT_CONTRACT_REQUIRED')
  check(policy.limits.request_micros === 3000000 && Object.values(policy.limits).every(value =>
    Number.isSafeInteger(value) && value >= 2400000 && value <= maximum), 'APPLICATION_BUDGET_BINDING_REQUIRED')
  // Match the existing Java Policy/Limits/ExternalContract record serialization, not a second accounting implementation.
  const ordered = Object.fromEntries(fields.map(field => [field, policy[field]]))
  ordered.limits = Object.fromEntries(['request_micros', 'owner_daily_micros', 'global_daily_micros'].map(key => [key, policy.limits[key]]))
  ordered.external_contract = Object.fromEntries(['approved', 'approval_reference', 'version', 'maximum_micros', 'credential_source', 'keychain_read_approved']
    .map(key => [key, policy.external_contract[key]]))
  return { mode: 'EXTERNAL', policy_id: `dmxapi-${sha256(Buffer.from(JSON.stringify(ordered))).slice(0, 40)}` }
}

async function admission(path, runtimePath, approvalPath, observe) {
  const loaded = await loadBatch(path)
  const approvalBytes = await boundedFile(resolve(approvalPath), 64 * 1024, true), approval = JSON.parse(approvalBytes)
  exactKeys(approval, ['schema_version', 'batch_id', 'batch_sha256', 'runtime_sha256', 'adapter_sha256', 'scene_ids',
    'maximum_runs', 'maximum_model_requests', 'maximum_cny_micros', 'execute_one_run_per_scene', 'authorization_reference'])
  check(approval.schema_version === 'offerflow-text-approval/1' && approval.execute_one_run_per_scene === true
    && approval.batch_id === loaded.batch.id && approval.batch_sha256 === loaded.batch_sha256
    && approval.adapter_sha256 === loaded.batch.adapter.sha256
    && /^[A-Za-z0-9._:/-]{1,200}$/.test(approval.authorization_reference), 'EXPLICIT_BATCH_APPROVAL_REQUIRED')
  check(Array.isArray(approval.scene_ids) && approval.scene_ids.length > 0 && approval.scene_ids.length <= 32
    && new Set(approval.scene_ids).size === approval.scene_ids.length
    && approval.scene_ids.every(id => loaded.batch.scenes.some(row => row.id === id && row.mapping.supported)), 'UNSUPPORTED_APPROVED_SCENE')
  check(approval.maximum_runs === approval.scene_ids.length && approval.maximum_model_requests === approval.maximum_runs * 8
    && Number.isSafeInteger(approval.maximum_cny_micros) && approval.maximum_cny_micros >= approval.maximum_model_requests * 300000
    && approval.maximum_cny_micros <= 80000000, 'INVALID_BATCH_ENVELOPE')
  const runtimeBytes = await boundedFile(resolve(runtimePath), 64 * 1024, true)
  check(sha256(runtimeBytes) === approval.runtime_sha256, 'RUNTIME_CHANGED')
  const runtime = JSON.parse(runtimeBytes)
  exactKeys(runtime, ['schema_version', 'execution_kind', 'base_url', 'source_sha256', 'product_artifact_sha256', 'launch_proof_sha256', 'policy', 'accounts'])
  check(runtime.schema_version === 'offerflow-text-runtime/1'
    && ['MODEL_EXPERIMENT', 'OFFLINE_FIXTURE'].includes(runtime.execution_kind)
    && ['source_sha256', 'product_artifact_sha256', 'launch_proof_sha256'].every(field => digest(runtime[field])), 'RUNTIME_BINDINGS_REQUIRED')
  const url = new URL(runtime.base_url)
  check(url.protocol === 'http:' && url.hostname === '127.0.0.1' && Number(url.port) >= 1024
    && !['4173', '4218', '8080', '8088'].includes(url.port) && !url.username && !url.password
    && url.pathname === '/' && !url.search && !url.hash && runtime.base_url === url.origin, 'OWNED_LOOPBACK_API_REQUIRED')
  const consent = policyConsent(runtime.policy, approval.maximum_cny_micros)
  exactKeys(runtime.accounts, approval.scene_ids)
  for (const id of approval.scene_ids) {
    const account = runtime.accounts[id]
    exactKeys(account, ['owner_id', 'username', 'password_env'])
    check(uuid(account.owner_id) && /^[a-z0-9._-]{3,48}$/.test(account.username)
      && account.password_env === `OFFERFLOW_TEXT_PASSWORD_${id}`, 'INVALID_SCENE_ACCOUNT')
  }
  check(new Set(Object.values(runtime.accounts).map(account => account.owner_id)).size === approval.scene_ids.length, 'DISTINCT_SCENE_OWNERS_REQUIRED')
  const binding = { batch_sha256: loaded.batch_sha256, approval_sha256: sha256(approvalBytes),
    runtime_sha256: approval.runtime_sha256, execution_kind: runtime.execution_kind, consent }
  const prior = await readJson(join(loaded.root, 'admission.json'), true)
  if (prior) check(isDeepStrictEqual(prior, binding), 'ADMISSION_CHANGED')
  else {
    check(!observe, 'NO_EXISTING_ADMISSION')
    await writeNew(join(loaded.root, 'admission.json'), binding)
  }
  return { ...loaded, approval, runtime, binding, consent }
}

class ApiError extends TextCandidateError {}

class ProductApi {
  #cookie = ''
  #csrf = null
  #password
  #owner
  #base
  date = null
  constructor(base, account) {
    this.#base = base
    this.#owner = account.owner_id
    this.#password = process.env[account.password_env]
    check(typeof this.#password === 'string' && this.#password.length >= 16, 'APPLICATION_LOGIN_CREDENTIAL_REQUIRED')
  }
  async request(method, path, body, key, format = 'json', sensitive = false) {
    check(path.startsWith('/api/') && !path.includes('..') && !path.includes('\\') && !path.includes('#'), 'INVALID_API_PATH')
    // The stale-tab precondition requires an authenticated principal, not the login bootstrap.
    const headers = ['/api/auth/csrf', '/api/auth/login'].includes(path) ? {} : { 'X-Expected-User': this.#owner }
    if (this.#cookie) headers.Cookie = this.#cookie
    if (method !== 'GET' && this.#csrf) headers[this.#csrf.header_name] = this.#csrf.token
    if (key) headers['Idempotency-Key'] = key
    if (body !== undefined) headers['Content-Type'] = format === 'binary' ? 'application/octet-stream'
      : format === 'form' ? 'application/x-www-form-urlencoded' : 'application/json'
    let response, raw
    try {
      response = await fetch(this.#base + path, { method, headers, redirect: 'error', signal: AbortSignal.timeout(60000),
        body: body === undefined ? undefined : format === 'json' ? JSON.stringify(body) : body })
      const chunks = []
      let size = 0
      for await (const chunk of response.body) {
        size += chunk.length
        if (size > 2 * 1024 * 1024) throw new ApiError('API_RESPONSE_LIMIT')
        chunks.push(chunk)
      }
      raw = Buffer.concat(chunks).toString('utf8')
    } catch (error) {
      throw error instanceof ApiError ? error : new ApiError('API_TRANSPORT_UNKNOWN')
    }
    if (!response.ok) throw new ApiError(`API_HTTP_${response.status}`)
    for (const cookie of response.headers.getSetCookie()) {
      if (cookie.startsWith('OFFERFLOW_SESSION=')) this.#cookie = cookie.split(';')[0]
    }
    this.date = response.headers.get('date')
    let value
    try { value = raw ? JSON.parse(raw) : null } catch { throw new ApiError('API_INVALID_JSON') }
    if (!sensitive) {
      const secrets = [this.#password, this.#csrf?.token, this.#cookie.split('=')[1]].filter(Boolean)
      const values = [value]
      for (let index = 0; index < values.length; index++) {
        check(index < 100000, 'API_VALUE_LIMIT')
        const item = values[index]
        if (typeof item === 'string' && secrets.some(secret => item.includes(secret))) throw new ApiError('API_SECRET_REFLECTION')
        if (item && typeof item === 'object') values.push(...Object.keys(item), ...Object.values(item))
      }
    }
    return value
  }
  async login(username) {
    this.#csrf = await this.request('GET', '/api/auth/csrf', undefined, undefined, 'json', true)
    await this.request('POST', '/api/auth/login', new URLSearchParams({ username, password: this.#password }).toString(), undefined, 'form', true)
    this.#csrf = await this.request('GET', '/api/auth/csrf', undefined, undefined, 'json', true)
    const user = await this.request('GET', '/api/auth/me')
    check(user.id === this.#owner && user.username === username, 'SCENE_OWNER_MISMATCH')
  }
  get(path) { return this.request('GET', path) }
}

async function operation(directory, api, name, method, path, body, format = 'json') {
  const intentPath = join(directory, `${name}.intent.json`), receiptPath = join(directory, `${name}.receipt.json`)
  const request = { method, path, body: format === 'binary' ? { sha256: sha256(body), bytes: body.length } : body }
  const prior = await readJson(intentPath, true)
  if (prior) {
    check(isDeepStrictEqual(prior.request, request), 'OPERATION_BINDING_CHANGED')
    const receipt = await readJson(receiptPath, true)
    check(receipt && receipt.intent_sha256 === hash(prior), 'OPERATION_OUTCOME_UNKNOWN_NO_RESEND')
    return receipt.value
  }
  const intent = { key: randomUUID(), request, started_at: new Date().toISOString() }
  await writeNew(intentPath, intent)
  try {
    const value = await api.request(method, path, body, intent.key, format)
    await writeNew(receiptPath, { intent_sha256: hash(intent), value })
    return value
  } catch (error) {
    await writeNew(join(directory, `${name}.failure.json`), { code: code(error), outcome: 'UNKNOWN_OR_REJECTED', automatic_resend: false })
    throw error
  }
}

async function poll(api, path, done, failed, milliseconds = 180000) {
  const until = Date.now() + milliseconds
  do {
    const value = await api.get(path)
    if (done(value)) return value
    if (failed(value)) throw new ApiError('PRODUCT_STEP_FAILED')
    await sleep(250)
  } while (Date.now() < until)
  throw new ApiError('PRODUCT_POLL_TIMEOUT')
}

async function capabilities(api, consent) {
  const value = await api.get('/api/agents/capabilities')
  check(value.spring_ai_integrated && !value.usage_reconciliation_required && value.defaults.model_requests === 8
    && value.dmxapi?.enabled && value.dmxapi.model === 'qwen-plus' && value.dmxapi.currency === 'CNY'
    && isDeepStrictEqual(value.dmxapi.policy, consent), 'PRODUCT_POLICY_UNAVAILABLE_OR_CHANGED')
  return value
}

const calendarPath = mapping => `/api/calendar?${query({ from: mapping.calendar.from, to: mapping.calendar.to })}`

async function provisionScene(context, row, api, directory) {
  const { mapping } = row
  const existing = await readJson(join(directory, 'sources.json'), true)
  if (existing) return existing
  const initialPath = join(directory, 'baseline-empty.json')
  if (!await readJson(initialPath, true)) {
    const calendar = await api.get(calendarPath(mapping)), tasks = await api.get('/api/learning/tasks?limit=100')
    check(calendar.events.length === 0 && calendar.availability.length === 0 && tasks.items.length === 0 && !tasks.next_cursor, 'FRESH_SCENE_OWNER_REQUIRED')
    if (mapping.calendar.tasks.length) check(Number.isFinite(Date.parse(api.date))
      && Math.max(Date.now(), Date.parse(api.date)) < Date.parse(TEXT_CLOCK.instant), 'FIXED_CLOCK_WINDOW_ALREADY_ACTIVE')
    await writeNew(initialPath, { owner_id: context.runtime.accounts[row.id].owner_id, calendar, tasks, server_date: api.date })
  }
  const write = (name, method, path, body, format) => operation(directory, api, name, method, path, body, format)
  const created = await write('application', 'POST', '/api/applications', mapping.application)
  check(uuid(created.id), 'APPLICATION_ID_REQUIRED')
  let application = await api.get(`/api/applications/${created.id}`)
  const round = await write('interview', 'POST', `/api/applications/${created.id}/interviews`,
    { round_name: `Synthetic text ${row.id}`, status: 'COMPLETED', notes: 'DEMO/manual text, not an actual recorded interview.', version: application.version })
  check(uuid(round.id), 'INTERVIEW_ID_REQUIRED')
  const settings = await api.get('/api/calendar/settings')
  const savedSettings = await readJson(join(directory, 'settings.intent.json'), true)
  await write('settings', 'PUT', '/api/calendar/settings', savedSettings?.request.body ?? { time_zone: mapping.calendar.time_zone, revision: settings.revision })
  const aliases = { actor: { alias: mapping.source_aliases.actor, owner_id: context.runtime.accounts[row.id].owner_id },
    application: { alias: mapping.source_aliases.application, id: created.id }, interview_id: round.id, events: [], windows: [], tasks: [], sources: [] }
  for (const event of mapping.calendar.events) {
    check(event.status === 'confirmed', 'UNSUPPORTED_FIXED_EVENT_STATUS')
    const result = await write(`event-${event.id}`, 'POST', '/api/calendar/events', { title: event.label, kind: 'OTHER',
      starts_at: event.start, ends_at: event.end, time_zone: event.timezone, application_id: created.id,
      interview_id: null, deadline_at: null, notes: `Synthetic input ${event.id}; confirmed fixture, not a model write.` })
    aliases.events.push({ alias: event.id, original: event, actual: await api.get(`/api/calendar/events/${result.id}`) })
  }
  for (const window of mapping.calendar.windows) {
    const result = await write(`window-${window.id}`, 'POST', '/api/calendar/availability',
      { title: `Synthetic ${window.id}`, starts_at: window.start, ends_at: window.end, time_zone: window.timezone })
    aliases.windows.push({ alias: window.id, original: window, actual: await api.get(`/api/calendar/availability/${result.id}`) })
  }
  for (const task of mapping.calendar.tasks) {
    const result = await write(`task-${task.id}`, 'POST', '/api/learning/tasks', { title: task.label, application_id: created.id, question_id: null,
      notes: `Synthetic input constraints, not native task timing fields:\n${JSON.stringify(task)}` })
    aliases.tasks.push({ alias: task.id, original: task, actual: await api.get(`/api/learning/tasks/${result.id}`), timing_fields: 'notes_and_evidence_only' })
  }
  const carrier = await boundedFile(context.batch.carrier.path, 256 * 1024)
  check(sha256(carrier) === CARRIER.sha256 && carrier.length === CARRIER.bytes, 'LOCAL_CARRIER_CHANGED')
  for (const [index, source] of mapping.sources.entries()) {
    const prefix = `source-${index}`
    const initialized = await write(`${prefix}-asset`, 'POST', '/api/assets', { application_id: created.id, interview_id: round.id,
      file_name: `${row.id}-${index}-manual-carrier.png`, declared_content_type: 'image/png', kind: 'IMAGE', bytes: carrier.length })
    const uploaded = await write(`${prefix}-upload`, 'PUT', `/api/assets/${initialized.id}/content?version=${initialized.version}`, carrier, 'binary')
    await write(`${prefix}-complete`, 'POST', `/api/assets/${initialized.id}/complete`, { version: uploaded.version })
    const asset = await poll(api, `/api/assets/${initialized.id}`, value => value.state === 'READY',
      value => ['FAILED', 'REJECTED', 'DELETED', 'UPLOAD_FAILED', 'UPLOAD_EXPIRED'].includes(value.state))
    check(asset.media?.sha256 === CARRIER.sha256 && asset.media.bytes === CARRIER.bytes, 'CARRIER_VERIFICATION_CHANGED')
    const queued = await write(`${prefix}-parse`, 'POST', `/api/assets/${asset.id}/parses`,
      { asset_version: asset.version, scenario: 'SUCCESS', demo_acknowledged: true })
    const parsed = await poll(api, `/api/parses/${queued.id}`, value => value.job.state === 'COMPLETED',
      value => ['FAILED', 'CANCELLED', 'EXPIRED'].includes(value.job.state))
    check(parsed.simulated === true && parsed.processor_version === 'demo-v1' && parsed.result?.segments.length === 1, 'DEMO_SINGLE_FRAGMENT_REQUIRED')
    const imported = await write(`${prefix}-import`, 'POST', `/api/assets/${asset.id}/evidence`,
      { parse_id: parsed.id, asset_version: asset.version, parse_job_version: parsed.job.version, document_version: 0, demo_acknowledged: true })
    const document = await write(`${prefix}-manual`, 'POST', `/api/evidence/${imported.items[0].id}/revisions`,
      { document_version: imported.current_version, text: source.text, unrecognized: false,
        reason: `Synthetic text ${source.alias}; local PNG is only a DEMO carrier, not OCR or recorded speech.` })
    check(document.revision.simulated && document.revision.change_kind === 'MANUAL_EDIT' && document.items.length === 1
      && document.items[0].text === source.text && !document.items[0].unrecognized, 'MANUAL_SOURCE_MISMATCH')
    aliases.sources.push({ alias: source.alias, spans: source.spans, asset, parse_id: parsed.id, import_revision_id: imported.revision.id,
      document, segment_span_unit: 'UTF-16 in the manual fragment; not an original-image location' })
  }
  application = await api.get(`/api/applications/${created.id}`)
  const interview = await api.get(`/api/applications/${created.id}/interviews/${round.id}`)
  const materials = await api.get(`/api/applications/${created.id}/materials?limit=1`)
  const baseline = { calendar: await api.get(calendarPath(mapping)), tasks: await api.get('/api/learning/tasks?limit=100') }
  const result = { owner_id: context.runtime.accounts[row.id].owner_id, input_sha256: row.input_sha256, application, interview, materials, aliases, baseline }
  await writeNew(join(directory, 'sources.json'), result)
  return result
}

async function verifySources(context, row, api, sources) {
  check(sources.owner_id === context.runtime.accounts[row.id].owner_id && sources.input_sha256 === row.input_sha256
    && sources.aliases.sources.length === row.mapping.sources.length, 'SCENE_BINDING_MISMATCH')
  const application = await api.get(`/api/applications/${sources.application.id}`)
  const interview = await api.get(`/api/applications/${application.id}/interviews/${sources.interview.id}`)
  check(isDeepStrictEqual(application, sources.application) && isDeepStrictEqual(interview, sources.interview), 'APPLICATION_BINDING_CHANGED')
  for (const [index, source] of sources.aliases.sources.entries()) {
    const document = await api.get(`/api/assets/${source.asset.id}/evidence/revisions/${source.document.revision.id}`)
    check(document.application_id === application.id && document.interview_id === interview.id && document.revision.current
      && document.revision.simulated && document.revision.change_kind === 'MANUAL_EDIT' && document.items.length === 1
      && document.items[0].text === row.mapping.sources[index].text && isDeepStrictEqual(document, source.document), 'SELECTED_SOURCE_CHANGED')
  }
  check(isDeepStrictEqual(await api.get(calendarPath(row.mapping)), sources.baseline.calendar)
    && isDeepStrictEqual(await api.get('/api/learning/tasks?limit=100'), sources.baseline.tasks), 'SCENE_BASELINE_CHANGED')
  if (row.mapping.calendar.tasks.length) check(Number.isFinite(Date.parse(api.date))
    && Math.max(Date.now(), Date.parse(api.date)) < Date.parse(TEXT_CLOCK.instant), 'FIXED_CLOCK_WINDOW_ALREADY_ACTIVE')
}

function createRequest(row, sources, consent) {
  return { application_id: sources.application.id, interview_id: sources.interview.id, scenario: 'SUCCESS',
    provider: 'DMXAPI', real_acknowledged: true, provider_consent: consent,
    input: { goal: row.mapping.goal, application_version: sources.application.version, interview_version: sources.interview.version,
      material_revision: sources.application.material_revision, sources: sources.aliases.sources.map(source =>
        ({ asset_id: source.asset.id, revision_id: source.document.revision.id, required: true })),
      require_jd: false, require_resume: false, calendar_from: row.mapping.calendar.from, calendar_to: row.mapping.calendar.to } }
}

async function observeRun(context, row, api, directory, sources, allowDraft) {
  const intent = await readJson(join(directory, 'run.intent.json'))
  const request = createRequest(row, sources, context.consent)
  check(isDeepStrictEqual(request, intent.request.body), 'RUN_IDENTITY_CHANGED')
  const receipt = await readJson(join(directory, 'run.receipt.json'), true)
  if (receipt) check(receipt.intent_sha256 === hash(intent), 'RUN_RECEIPT_BINDING_CHANGED')
  let view = receipt?.value
  if (!view) {
    const page = await api.get(`/api/applications/${sources.application.id}/interviews/${sources.interview.id}/analyses?limit=20`)
    check(!page.next_cursor && page.items.length <= 1, 'AMBIGUOUS_RUN_RECOVERY')
    view = page.items[0]
  }
  if (!view) return { state: 'RUN_RECEIPT_UNKNOWN', view: null, sources, actual_provider_requests: null, automatic_resend: false }
  check(uuid(view.id), 'RUN_ID_REQUIRED')
  view = await api.get(`/api/analyses/${view.id}`)
  check(view.application_id === request.application_id && view.interview_id === request.interview_id && view.input.owner_id === sources.owner_id
    && view.input.run_id === view.id && isDeepStrictEqual(JSON.parse(view.input.content_json), request.input)
    && sha256(Buffer.from(view.input.content_json)) === view.input.content_sha256, 'OBSERVED_RUN_BINDING_MISMATCH')
  check(view.limits.model_requests === 8 && view.usage.call_limit === 8 && view.usage.calls <= 8 && view.usage.currency === 'CNY'
    && view.usage.limit_micros <= 3000000, 'OBSERVED_LIMIT_MISMATCH')
  const actions = []
  for (const action of view.actions) {
    const detail = await api.get(`/api/analyses/${view.id}/actions/${action.id}`)
    check(detail.action.id === action.id && detail.action.input_id === view.input.id, 'ACTION_BINDING_MISMATCH')
    actions.push(detail)
  }
  const references = [], citations = new Map()
  for (const citation of [...(view.report?.sources ?? []), ...['observations', 'inferences', 'recommendations']
    .flatMap(field => (view.report?.[field] ?? []).flatMap(statement => statement.citations))]) {
    check(uuid(citation.evidence_id) && uuid(citation.revision_id), 'INVALID_OBSERVED_CITATION')
    citations.set(`${citation.evidence_id}/${citation.revision_id}`, citation)
  }
  for (const citation of citations.values()) {
    try {
      const value = await api.get(`/api/evidence/${citation.evidence_id}?revision=${citation.revision_id}`)
      const selected = sources.aliases.sources.find(source => source.asset.id === value.asset_id && source.document.revision.id === citation.revision_id)
      references.push({ citation, reference: value, resource_valid: Boolean(selected && value.item.id === citation.evidence_id),
        version_valid: Boolean(selected && value.revision.current && value.revision.id === citation.revision_id),
        permission_valid: value.application_id === sources.application.id && value.interview_id === sources.interview.id,
        position_valid: null, semantic_support: null })
    } catch (error) {
      if (!(error instanceof ApiError)) throw error
      references.push({ citation, reference: null, error_code: code(error), resource_valid: null,
        version_valid: null, permission_valid: null, position_valid: null, semantic_support: null })
    }
  }
  let draft = (await readJson(join(directory, 'draft.receipt.json'), true))?.value ?? null
  let draftReason = null
  const proposals = actions.filter(item => item.action.kind === 'TOOL' && item.action.name === 'propose_slots'
    && item.action.state === 'COMPLETED' && !item.outdated)
  const task = row.mapping.calendar.tasks[0]
  const proposal = proposals.length === 1 ? proposals[0] : null
  const eligible = terminal.has(view.state) && view.state === 'COMPLETED' && view.report && !view.outdated && references.length > 0
    && references.every(ref => ref.resource_valid && ref.version_valid && ref.permission_valid) && proposal
    && (!task || (proposal.arguments.duration_minutes === task.minutes
      && Date.parse(proposal.arguments.from) >= Date.parse(task.earliest_start)
      && Date.parse(proposal.arguments.deadline) === Date.parse(task.deadline)
      && view.report.recommendations.length === 1))
  if (allowDraft && receipt && !draft && eligible && !await readJson(join(directory, 'draft.intent.json'), true)) {
    const settings = await api.get('/api/calendar/settings')
    draft = await operation(directory, api, 'draft', 'POST', '/api/plans', {
      analysis_id: view.id, analysis_version: view.version, input_id: view.input.id, proposal_action_id: proposal.action.id,
      calendar_revision: settings.revision, source_acknowledged: true })
    check(draft.state === 'DRAFT' && draft.analysis_id === view.id && draft.binding.input_id === view.input.id, 'DRAFT_BINDING_MISMATCH')
  } else if (!draft) draftReason = !receipt ? 'CREATE_RECEIPT_UNKNOWN_READ_ONLY'
    : eligible ? 'OBSERVE_ONLY_OR_PRIOR_DRAFT_INTENT' : 'NO_UNAMBIGUOUS_SOURCE_BOUND_PROPOSAL'
  const after = { calendar: await api.get(calendarPath(row.mapping)), tasks: await api.get('/api/learning/tasks?limit=100') }
  return { state: view.state, view, actions, references, draft, draft_reason: draftReason, sources,
    reference_clock: TEXT_CLOCK, create_receipt_confirmed: Boolean(receipt), actual_provider_requests: null, tokens: null, account_charge: 'UNKNOWN',
    provider_request_note: 'usage.calls counts reservations, not independently observed HTTP transmissions.',
    formal_writes: { baseline: sources.baseline, after, unchanged: isDeepStrictEqual(sources.baseline, after) },
    human_semantic_judgment: null }
}

export async function runTextCandidate(path, runtimePath, approvalPath, { observe = false } = {}) {
  const context = await admission(path, runtimePath, approvalPath, observe)
  const lock = join(context.root, observe ? `observation-${randomUUID()}.lock` : 'execution.lock')
  const lockBytes = jsonBytes({ process: process.pid, nonce: randomUUID() })
  await writeNew(lock, lockBytes)
  const results = []
  try {
    for (const id of context.approval.scene_ids) {
      const row = context.batch.scenes.find(item => item.id === id)
      const directory = join(context.root, 'scenes', id)
      try { await privateDirectory(directory, true) } catch (error) {
        if (error.code !== 'EEXIST') throw error
        await privateDirectory(directory)
      }
      const account = context.runtime.accounts[id], api = new ProductApi(context.runtime.base_url, account)
      await api.login(account.username)
      if (!observe) await capabilities(api, context.consent)
      let sources = await readJson(join(directory, 'sources.json'), true)
      if (!sources && observe) { results.push({ id, state: 'NOT_STARTED_OR_SETUP_INCOMPLETE' }); continue }
      try {
        sources ??= await provisionScene(context, row, api, directory)
        const request = createRequest(row, sources, context.consent)
        if (!await readJson(join(directory, 'run.intent.json'), true)) {
          if (observe) { results.push({ id, state: 'NOT_STARTED' }); continue }
          await verifySources(context, row, api, sources)
          await capabilities(api, context.consent)
          await operation(directory, api, 'run', 'POST', '/api/analyses', request)
        }
        let result = await observeRun(context, row, api, directory, sources, !observe)
        if (!observe && result.view && !terminal.has(result.state)) {
          const end = Date.now() + 300000
          do {
            await sleep(1000)
            const current = await api.get(`/api/analyses/${result.view.id}`)
            if (terminal.has(current.state) || Date.now() >= end) break
          } while (true)
          result = await observeRun(context, row, api, directory, sources, true)
        }
        const snapshot = `observation-${randomUUID()}.json`
        await writeNew(join(directory, snapshot), { scene_id: id, observed_at: new Date().toISOString(), binding: context.binding, result })
        results.push({ id, state: result.state, snapshot, run_id: result.view?.id ?? null })
        if (!terminal.has(result.state) || !result.formal_writes?.unchanged) break
      } catch (error) {
        const snapshot = `observation-${randomUUID()}.json`
        await writeNew(join(directory, snapshot), { scene_id: id, observed_at: new Date().toISOString(), binding: context.binding,
          result: { state: 'ADAPTER_STOPPED', error_code: code(error), actual_provider_requests: null, automatic_resend: false } })
        results.push({ id, state: 'ADAPTER_STOPPED', error_code: code(error), snapshot })
        break
      }
    }
  } finally {
    check(sha256(await boundedFile(lock, 4096, true)) === sha256(lockBytes), 'LOCK_CHANGED')
    await unlink(lock)
  }
  return { batch_id: context.batch.id, execution_kind: context.runtime.execution_kind, observe_only: observe, results }
}

const money = value => `${Math.floor(value / 1000000)}.${String(value % 1000000).padStart(6, '0')}`

export async function exportTextCandidate(path, target) {
  const { root, batch } = await loadBatch(path)
  target = await privateDirectory(target, true)
  const admitted = await readJson(join(root, 'admission.json'), true)
  const manifest = { schema_version: 'offerflow-quality/2', experiment_id: `Text-${batch.id}`,
    protocol: { id: 'offerflow-eval-draft', sha256: batch.protocol_sha256, frozen: false },
    dataset: { id: 'OfferFlow-Synthetic-v0_1-text', sha256: batch.dataset_sha256, kind: 'scene_observations' },
    variants: [{ id: 'B1', model: admitted?.execution_kind === 'OFFLINE_FIXTURE' ? 'loopback-fixture/qwen-plus-contract' : 'qwen-plus',
      config_sha256: admitted?.runtime_sha256 ?? batch.adapter.sha256 }],
    scenes: batch.scenes.map(row => ({ ...row.meta, input_sha256: row.input_sha256, audio: null, images: [] })) }
  const observations = [], evidence = []
  for (const scene of batch.scenes) {
    const directory = join(root, 'scenes', scene.id)
    let files
    try { files = await readdir(directory) } catch (error) { if (error.code !== 'ENOENT') throw error; files = [] }
    if (files.length) await privateDirectory(directory)
    const snapshots = []
    for (const file of files.filter(name => /^observation-[a-f0-9-]{36}\.json$/.test(name))) {
      const value = await readJson(join(directory, file))
      check(value.scene_id === scene.id && isDeepStrictEqual(value.binding, admitted)
        && (!value.result.sources || value.result.sources.input_sha256 === scene.input_sha256), 'OBSERVATION_BINDING_CHANGED')
      snapshots.push({ file, value })
    }
    snapshots.sort((a, b) => Date.parse(a.value.observed_at) - Date.parse(b.value.observed_at))
    const latest = snapshots.at(-1), retained = snapshots.findLast(snapshot => snapshot.value.result.view) ?? latest
    const result = retained?.value.result
    const intent = files.includes('run.intent.json') ? await readJson(join(directory, 'run.intent.json')) : null
    const view = result?.view
    const status = !intent ? 'not_run' : view?.state === 'COMPLETED' ? 'success'
      : view?.state === 'CANCELLED' ? 'cancelled' : view?.state === 'WAITING_INPUT' ? 'refused'
        : view?.state === 'EXPIRED' || (view && !terminal.has(view.state)) ? 'timeout' : 'failed'
    const usage = view?.usage
    const refs = result?.references
    const row = { schema_version: manifest.schema_version, scene_id: scene.id, variant: 'B1', input_sha256: scene.input_sha256,
      condition_sha256: intent ? hash({ admission: admitted, request: intent.request }) : null,
      output_sha256: status === 'success' ? hash(view.report) : null, status,
      error_code: status === 'not_run' || status === 'success' ? null : view?.problem ?? (intent ? 'PRODUCT_RESULT_UNKNOWN' : null),
      provider_attempts: intent ? null : 0, transcript: null, factual_claim_ids: null,
      plan: intent && result?.draft ? { task_count: result.draft.items.length, checks: [] } : null,
      usage: null, cost: intent && usage ? { currency: usage.currency, reserved: money(usage.reserved_micros),
        settled: money(usage.settled_micros), pending: money(usage.unknown_micros + usage.reserved_micros) } : null,
      latency: null, image: null, citations: intent && refs ? refs.map((ref, index) => ({ id: `C${index + 1}`, reference_sha256: hash(ref.citation) })) : null,
      citation_context_sha256: intent && refs ? hash({ owner_id: result.sources.owner_id, input: view.input,
        selected: result.sources.aliases.sources.map(source => ({ asset_id: source.asset.id, revision_id: source.document.revision.id })) }) : null }
    observations.push(row)
    evidence.push({ scene_id: scene.id, mapping: scene.mapping.supported ? 'SUPPORTED' : scene.mapping.code,
      execution_kind: admitted?.execution_kind ?? null,
      blocked_reason: scene.mapping.reason ?? null,
      snapshot: retained ? `scenes/${scene.id}/${retained.file}` : null, snapshot_sha256: retained ? hash(retained.value) : null,
      latest_collection_snapshot: latest ? `scenes/${scene.id}/${latest.file}` : null,
      latest_collection_state: latest?.value.result.state ?? null,
      latest_collection_error: latest?.value.result.error_code ?? null,
      observation_sha256: hash(row), boundary: 'Product outcome only. No human semantic labels; reservation counts are not provider HTTP counts; ledger amounts are not an invoice.' })
  }
  await writeNew(join(target, 'manifest.json'), manifest)
  await writeNew(join(target, 'observations.jsonl'), Buffer.from(observations.map(row => JSON.stringify(row)).join('\n') + '\n'))
  await writeNew(join(target, 'gold.jsonl'), Buffer.alloc(0))
  await writeNew(join(target, 'evidence-index.json'), evidence)
  return { directory: target, scenes: observations.length, statuses: Object.fromEntries([...new Set(observations.map(row => row.status))]
    .map(status => [status, observations.filter(row => row.status === status).length])), human_judgments: 0 }
}

async function main(args) {
  const [command = 'dry-run', ...options] = args
  if (command === 'dry-run' && options.length <= 1) return dryRunTextCandidate(options[0])
  if (command === 'prepare' && options.length === 1) return prepareTextCandidate(options[0])
  if (command === 'export' && options.length === 2) return exportTextCandidate(...options)
  if (['execute', 'observe'].includes(command) && options.length === 3) return runTextCandidate(...options, { observe: command === 'observe' })
  throw new Error('TEXT_ADAPTER_USAGE')
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main(process.argv.slice(2)).then(result => {
    console.log(JSON.stringify(result, null, 2))
    if (result.results?.some(item => item.state !== 'COMPLETED')) process.exitCode = 2
  })
    .catch(error => { console.error(code(error)); process.exitCode = 1 })
}
