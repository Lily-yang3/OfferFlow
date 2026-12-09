import { createHash } from 'node:crypto'
import { constants } from 'node:fs'
import { lstat, open, readFile, realpath, unlink } from 'node:fs/promises'
import https from 'node:https'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { readEnvironmentCredential } from './dmx-credentials.mjs'

const ROOT = fileURLToPath(new URL('../', import.meta.url))
const DIRECTORY = join(ROOT, '.cache/verification/dmxapi-live-text-2026-12-04/generation-budget-v1')
const SOURCE_FILES = ['scripts/dmx-text-preflight.mjs', 'scripts/dmx-credentials.mjs', 'scripts/local.mjs']
const HEX = /^[a-f0-9]{64}$/
const MAX_FILE_BYTES = 16 * 1024
export const MAX_RESPONSE_BYTES = 16 * 1024
export const TIMEOUT_MS = 30_000
export const ENDPOINT = 'https://www.dmxapi.cn/v1/chat/completions'
export const BUDGET = Object.freeze({
  schema: 1, id: 'offerflow-original-synthetic-text-3-cny10',
  max_attempts: 3, max_cny_micros: 10_000_000, prior_generation_attempts: 0,
})
export const REQUEST_JSON = JSON.stringify({
  model: 'qwen-plus',
  messages: [
    { role: 'system', content: 'This is a synthetic read-only check. Return only JSON with kind "WAIT" and missing_information ["source_excerpt"]. No tools, recommendations or completed-work claims.' },
    { role: 'user', content: 'Synthetic interview: explain an indexing tradeoff. No source excerpt is supplied.' },
  ],
  n: 1, stream: false, max_tokens: 128, enable_thinking: false, enable_search: false,
  response_format: { type: 'json_object' },
})
export const digest = bytes => createHash('sha256').update(bytes).digest('hex')
const REQUEST_SHA256 = digest(REQUEST_JSON)

export class PreflightFailure extends Error {
  constructor(code, status = null) { super(code); this.code = code; this.status = status }
}
const fail = code => { throw new PreflightFailure(code) }
const object = value => value !== null && typeof value === 'object' && !Array.isArray(value)
const exactKeys = (value, keys) => object(value) && Object.keys(value).sort().join(',') === [...keys].sort().join(',')
const integer = (value, maximum) => Number.isSafeInteger(value) && value >= 0 && value <= maximum
const httpStatus = value => Number.isInteger(value) && value >= 100 && value <= 599 ? value : null

export function describe() {
  return {
    scope: 'One synthetic text transport check, not an Agent run or production enablement.',
    endpoint: ENDPOINT, method: 'POST', request: JSON.parse(REQUEST_JSON),
    request_bytes: Buffer.byteLength(REQUEST_JSON), request_sha256: REQUEST_SHA256,
    timeout_ms: TIMEOUT_MS, max_response_bytes: MAX_RESPONSE_BYTES,
    budget: BUDGET, execution_authorized_by_describe: false, account_charge_cny: null,
    execution_gate: 'A separately reviewed per-attempt approval and account-specific billing bound are required.',
  }
}

export async function sourceBinding() {
  const files = {}
  for (const name of SOURCE_FILES) files[name] = digest(await readFile(join(ROOT, name)))
  return { files, sha256: digest(JSON.stringify(files)) }
}

async function privateDirectory(directory) {
  const info = await lstat(directory)
  if (!info.isDirectory() || info.isSymbolicLink() || info.uid !== process.getuid()
    || (info.mode & 0o777) !== 0o700 || await realpath(directory) !== resolve(directory)) {
    fail('PRIVATE_BUDGET_DIRECTORY_REQUIRED')
  }
}

async function privateJson(path, optional = false) {
  let file
  try {
    file = await open(path, constants.O_RDONLY | constants.O_NOFOLLOW | constants.O_NONBLOCK)
  } catch (error) {
    if (optional && error.code === 'ENOENT') return null
    fail('REVIEWED_PRIVATE_RECORD_REQUIRED')
  }
  try {
    const info = await file.stat()
    if (!info.isFile() || info.nlink !== 1 || info.uid !== process.getuid()
      || (info.mode & 0o777) !== 0o600 || info.size > MAX_FILE_BYTES) fail('PRIVATE_RECORD_INVALID')
    const bytes = await file.readFile()
    if (bytes.length > MAX_FILE_BYTES) fail('PRIVATE_RECORD_INVALID')
    let value
    try { value = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes)) }
    catch { fail('PRIVATE_RECORD_INVALID') }
    return { value, sha256: digest(bytes) }
  } finally { await file.close() }
}

async function exclusiveJson(directory, name, value) {
  const bytes = JSON.stringify(value, null, 2) + '\n'
  if (Buffer.byteLength(bytes) > MAX_FILE_BYTES) fail('EVIDENCE_TOO_LARGE')
  let file
  try {
    file = await open(join(directory, name), constants.O_WRONLY | constants.O_CREAT | constants.O_EXCL | constants.O_NOFOLLOW, 0o600)
    await file.writeFile(bytes)
    await file.sync()
    const parent = await open(directory, constants.O_RDONLY)
    try { await parent.sync() } finally { await parent.close() }
  } catch { fail('EXCLUSIVE_EVIDENCE_WRITE_FAILED') }
  finally { await file?.close() }
}

export async function inspectBudget(directory) {
  await privateDirectory(directory)
  const budget = await privateJson(join(directory, 'budget.json'))
  if (!exactKeys(budget.value, Object.keys(BUDGET))
    || Object.entries(BUDGET).some(([key, value]) => budget.value[key] !== value)) fail('ORIGINAL_BUDGET_REQUIRED')
  const attempts = []
  let reserved = 0, gap = false
  for (let index = 1; index <= BUDGET.max_attempts; index++) {
    const entry = await privateJson(join(directory, `attempt-${index}.started.json`), true)
    if (!entry) { gap = true; continue }
    const row = entry.value
    if (gap || !object(row) || row.attempt !== index || row.budget_id !== BUDGET.id
      || !integer(row.reserved_cny_micros, BUDGET.max_cny_micros) || row.reserved_cny_micros === 0
      || !HEX.test(row.request_sha256 ?? '') || !HEX.test(row.source_sha256 ?? '')) fail('ATTEMPT_LEDGER_INVALID')
    reserved += row.reserved_cny_micros
    attempts.push(row)
  }
  if (reserved > BUDGET.max_cny_micros) fail('ATTEMPT_LEDGER_INVALID')
  return { budget_sha256: budget.sha256, attempts, reserved_cny_micros: reserved }
}

async function reviewedApproval(directory, attempt, binding, state) {
  const { value } = await privateJson(join(directory, `approval-${attempt}.json`))
  if (!exactKeys(value, ['schema', 'attempt', 'execute_one_request', 'source_sha256', 'request_sha256',
    'budget_sha256', 'previous_results_sha256', 'account_bound', 'coordinator_decision_reference'])
    || value.schema !== 1 || value.attempt !== attempt || value.execute_one_request !== true
    || value.source_sha256 !== binding.sha256 || value.request_sha256 !== REQUEST_SHA256
    || value.budget_sha256 !== state.budget_sha256
    || typeof value.coordinator_decision_reference !== 'string'
    || !/^[A-Za-z0-9/-]{8,160}$/.test(value.coordinator_decision_reference)
    || !Array.isArray(value.previous_results_sha256) || value.previous_results_sha256.length !== attempt - 1) {
    fail('EXECUTION_APPROVAL_REQUIRED')
  }
  const bound = value.account_bound
  if (!exactKeys(bound, ['verified_for_this_account_and_request', 'maximum_cny_micros', 'evidence_sha256'])
    || bound.verified_for_this_account_and_request !== true || !HEX.test(bound.evidence_sha256 ?? '')
    || !integer(bound.maximum_cny_micros, BUDGET.max_cny_micros) || bound.maximum_cny_micros === 0) {
    fail('ACCOUNT_BILLING_BOUND_REQUIRED')
  }
  const evidence = await privateJson(join(directory, `account-bound-${attempt}.json`))
  if (evidence.sha256 !== bound.evidence_sha256) fail('ACCOUNT_BILLING_EVIDENCE_CHANGED')
  for (let index = 1; index < attempt; index++) {
    const prior = await privateJson(join(directory, `attempt-${index}.result.json`))
    if (!object(prior.value) || prior.value.attempt !== index
      || prior.sha256 !== value.previous_results_sha256[index - 1]) fail('PREVIOUS_RESULT_REVIEW_REQUIRED')
  }
  if (state.reserved_cny_micros + bound.maximum_cny_micros > BUDGET.max_cny_micros) fail('BUDGET_EXHAUSTED')
  return bound.maximum_cny_micros
}

function inspectUsageFields(usage) {
  const detailPlaceholders = ['text_tokens', 'audio_tokens', 'image_tokens']
  const groups = [
    ['usage', usage, ['prompt_tokens', 'completion_tokens', 'total_tokens', 'prompt_tokens_details', 'completion_tokens_details'],
      ['input_tokens', 'output_tokens', 'claude_cache_creation_5_m_tokens', 'claude_cache_creation_1_h_tokens']],
    ['usage.prompt_tokens_details', usage.prompt_tokens_details ?? {}, ['cached_tokens'], detailPlaceholders],
    ['usage.completion_tokens_details', usage.completion_tokens_details ?? {}, ['reasoning_tokens'], detailPlaceholders],
  ]
  const result = { unsupported: [], accepted_placeholders: [], unverified_cost_ignored: false }
  for (const [parent, values, supported, zeroFields] of groups) {
    for (const [name, value] of Object.entries(values)) {
      if (supported.includes(name)) continue
      const path = `${parent}.${name}`
      const kind = typeof value === 'number'
        ? (Number.isSafeInteger(value) ? (value === 0 ? 'zero_integer' : 'nonzero_integer') : 'other_number')
        : value === null ? 'null' : Array.isArray(value) ? 'array' : typeof value
      if ((zeroFields.includes(name) && value === 0)
        || (parent === 'usage' && name === 'input_tokens_details' && value === null)) {
        result.accepted_placeholders.push({ path, kind })
      } else if (parent === 'usage' && name === 'cost' && typeof value === 'string') {
        result.unverified_cost_ignored = true
      } else {
        result.unsupported.push({ name, path, kind })
      }
    }
  }
  return result
}

function usageDiagnostics(usage, credential) {
  const unknown = inspectUsageFields(usage).unsupported
  const normalize = value => value.toLowerCase().replace(/[^a-z0-9]/g, '')
  // Screen literal, encoded and punctuation-normalized credential reflections in memory only.
  const secrets = ['ascii', 'hex', 'base64'].map(encoding => normalize(credential.toString(encoding)))
  const fields = unknown.filter(({ name, path }) => /^[A-Za-z_][A-Za-z0-9_]{0,63}$/.test(name)
    && !secrets.some(secret => normalize(path).includes(secret)))
    .slice(0, 16).map(({ path, kind }) => ({ path, kind }))
  return { fields, omitted_fields: unknown.length - fields.length }
}

export function sanitizeCompletion(value) {
  if (!object(value) || value.error != null || value.object !== 'chat.completion' || value.model !== 'qwen-plus'
    || typeof value.id !== 'string' || !value.id.length || value.id.length > 200
    || !Array.isArray(value.choices) || value.choices.length !== 1) fail('COMPLETION_INVALID')
  const choice = value.choices[0]
  const message = choice?.message
  if (!object(message) || message.role !== 'assistant' || choice.index !== 0 || choice.finish_reason !== 'stop'
    || message.tool_calls != null || message.function_call != null
    || (message.refusal != null && message.refusal !== '')
    || (message.reasoning_content != null && message.reasoning_content !== '')
    || message.annotations != null || value.search_results != null || message.search_results != null
    || typeof message.content !== 'string' || message.content.length > 1024) fail('COMPLETION_OUT_OF_SCOPE')
  let decision
  try { decision = JSON.parse(message.content) } catch { fail('STRUCTURED_TEXT_INVALID') }
  if (!exactKeys(decision, ['kind', 'missing_information']) || decision.kind !== 'WAIT'
    || !Array.isArray(decision.missing_information) || decision.missing_information.length !== 1
    || decision.missing_information[0] !== 'source_excerpt') fail('STRUCTURED_TEXT_INVALID')
  const usage = value.usage
  if (!object(usage) || !integer(usage.prompt_tokens, 1_000_000) || !integer(usage.completion_tokens, 128)
    || !integer(usage.total_tokens, 1_000_128) || usage.total_tokens !== usage.prompt_tokens + usage.completion_tokens) {
    fail('USAGE_INVALID_OR_MISSING')
  }
  const inputDetails = usage.prompt_tokens_details
  const outputDetails = usage.completion_tokens_details
  if ((inputDetails != null && !object(inputDetails)) || (outputDetails != null && !object(outputDetails))) fail('USAGE_INVALID_OR_MISSING')
  const cached = inputDetails?.cached_tokens
  const reasoning = outputDetails?.reasoning_tokens
  if (cached != null && !integer(cached, usage.prompt_tokens)) fail('USAGE_INVALID_OR_MISSING')
  if (reasoning != null && reasoning !== 0) fail('COMPLETION_OUT_OF_SCOPE')
  const inspection = inspectUsageFields(usage)
  const unknownUsage = inspection.unsupported.length > 0
  if (unknownUsage) fail('USAGE_FIELDS_UNSUPPORTED')
  return {
    http_status: 200, structured_output: { kind: 'WAIT', missing_information: ['source_excerpt'] },
    usage: {
      prompt_tokens: usage.prompt_tokens, completion_tokens: usage.completion_tokens, total_tokens: usage.total_tokens,
      cached_tokens: cached ?? null, reasoning_tokens: reasoning ?? null, unrecognized_fields_present: unknownUsage,
      ...(inspection.accepted_placeholders.length ? { accepted_placeholders: inspection.accepted_placeholders } : {}),
      ...(inspection.unverified_cost_ignored ? { unverified_cost_ignored: true } : {}),
    },
    account_charge_cny: null, account_charge_status: 'UNKNOWN',
    public_tariff_estimate_cny: null,
  }
}

export function requestCompletion(credential, { request, timeout = TIMEOUT_MS }) {
  if (typeof request !== 'function') fail('EXPLICIT_TRANSPORT_REQUIRED')
  return new Promise((accept, reject) => {
    let req, response, settled = false, size = 0
    const chunks = []
    const finish = (error, value) => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      for (const chunk of chunks) chunk.fill(0)
      chunks.length = 0
      if (error) { response?.destroy(); req?.destroy() }
      if (error) reject(error)
      else accept(value)
    }
    const timer = setTimeout(() => finish(new PreflightFailure('REQUEST_TIMED_OUT')), timeout)
    try {
      req = request(ENDPOINT, {
        method: 'POST', agent: false, rejectUnauthorized: true, maxHeaderSize: 8192,
        headers: {
          Authorization: `Bearer ${credential.toString('ascii')}`, Accept: 'application/json',
          'Content-Type': 'application/json', 'Content-Length': Buffer.byteLength(REQUEST_JSON),
          'Accept-Encoding': 'identity',
        },
      }, incoming => {
        response = incoming
        const status = httpStatus(incoming.statusCode)
        incoming.on('error', () => finish(new PreflightFailure('RESPONSE_FAILED', status)))
        incoming.on('aborted', () => finish(new PreflightFailure('RESPONSE_ABORTED', status)))
        if (settled) { incoming.destroy(); return }
        if (status !== 200) { finish(new PreflightFailure('HTTP_REJECTED', status)); return }
        if (!/^application\/json(?:\s*;|$)/i.test(incoming.headers['content-type'] ?? '')
          || (incoming.headers['content-encoding'] != null && incoming.headers['content-encoding'] !== 'identity')) {
          finish(new PreflightFailure('RESPONSE_NOT_PLAIN_JSON', status)); return
        }
        incoming.on('data', chunk => {
          if (settled) { chunk.fill(0); return }
          size += chunk.length
          if (size > MAX_RESPONSE_BYTES) {
            chunk.fill(0); finish(new PreflightFailure('RESPONSE_TOO_LARGE', status)); return
          }
          chunks.push(chunk)
        })
        incoming.on('end', () => {
          if (settled) return
          const bytes = Buffer.concat(chunks)
          let parsed
          try {
            parsed = JSON.parse(new TextDecoder('utf-8', { fatal: true }).decode(bytes))
            const value = sanitizeCompletion(parsed)
            if (JSON.stringify(value).includes(credential.toString('ascii'))) fail('RESPONSE_REDACTION_UNSAFE')
            finish(null, value)
          } catch (error) {
            const failure = new PreflightFailure(error instanceof PreflightFailure ? error.code : 'RESPONSE_INVALID_JSON', status)
            if (error instanceof PreflightFailure && error.code === 'USAGE_FIELDS_UNSUPPORTED') {
              failure.usageDiagnostics = usageDiagnostics(parsed.usage, credential)
            }
            finish(failure)
          } finally { bytes.fill(0) }
        })
      })
      req.on('error', () => finish(new PreflightFailure('TRANSPORT_FAILED')))
      if (settled) req.destroy()
      else req.end(REQUEST_JSON)
    } catch { finish(new PreflightFailure('TRANSPORT_FAILED')) }
  })
}

// Tests supply synthetic I/O; the CLI alone binds the original budget and ENV reader.
export async function execute({ directory, attempt, binding, load, request, timeout = TIMEOUT_MS }) {
  if (!Number.isInteger(attempt) || attempt < 1 || attempt > BUDGET.max_attempts) fail('ATTEMPT_LIMIT')
  if (!HEX.test(binding?.sha256 ?? '') || typeof load !== 'function' || typeof request !== 'function') fail('EXPLICIT_IO_REQUIRED')
  await privateDirectory(directory)
  let lock
  try { lock = await open(join(directory, 'send.lock'), 'wx', 0o600) }
  catch { fail('BUDGET_BUSY_OR_UNRESOLVED') }
  try {
    const state = await inspectBudget(directory)
    if (state.attempts.length !== attempt - 1) fail('ATTEMPT_ALREADY_RESERVED_OR_OUT_OF_ORDER')
    const reserved = await reviewedApproval(directory, attempt, binding, state)
    await exclusiveJson(directory, `attempt-${attempt}.started.json`, {
      schema: 1, budget_id: BUDGET.id, attempt, started_at: new Date().toISOString(),
      request_sha256: REQUEST_SHA256, source_sha256: binding.sha256, reserved_cny_micros: reserved,
      state: 'RESERVED_MAY_HAVE_SENT', retry_allowed: false,
    })
    const report = {
      attempt, request_sha256: REQUEST_SHA256, source_sha256: binding.sha256,
      environment_read_attempts: 0, credential_read_succeeded: false, transport_calls: 0,
      may_have_been_sent: false, account_charge_cny: null, account_charge_status: 'UNKNOWN',
      reserved_cny_micros: reserved,
      remaining_budget_cny_micros: BUDGET.max_cny_micros - state.reserved_cny_micros - reserved,
    }
    let credential
    try {
      report.environment_read_attempts = 1
      try { credential = await load() } catch { fail('ENV_CREDENTIAL_UNAVAILABLE') }
      if (!Buffer.isBuffer(credential) || !/^[A-Za-z0-9._~+/=-]{8,4096}$/.test(credential.toString('utf8'))) fail('ENV_CREDENTIAL_INVALID')
      report.credential_read_succeeded = true
      report.transport_calls = 1
      report.may_have_been_sent = true
      report.response = await requestCompletion(credential, { request, timeout })
      report.structured_text_received = true
    } catch (error) {
      report.structured_text_received = false
      report.failure = error instanceof PreflightFailure
        ? { code: error.code, http_status: error.status }
        : { code: 'PREFLIGHT_FAILED', http_status: null }
      if (error instanceof PreflightFailure && error.code === 'USAGE_FIELDS_UNSUPPORTED' && error.usageDiagnostics) {
        report.failure.usage_diagnostics = error.usageDiagnostics
      }
    } finally { if (Buffer.isBuffer(credential)) credential.fill(0) }
    report.completed_at = new Date().toISOString()
    await exclusiveJson(directory, `attempt-${attempt}.result.json`, report)
    return report
  } finally {
    await lock.close()
    await unlink(join(directory, 'send.lock'))
  }
}

async function main() {
  const args = process.argv.slice(2)
  if (args.length === 1 && args[0] === 'describe') { console.log(JSON.stringify(describe(), null, 2)); return }
  if (args.length !== 2 || args[0] !== 'send' || !/^[1-3]$/.test(args[1])) fail('USAGE_DESCRIBE_OR_SEND_ONE_ATTEMPT')
  delete process.env.__CF_USER_TEXT_ENCODING
  if (Object.keys(process.env).length || process.execArgv.length) fail('EMPTY_ENV_AND_NO_NODE_FLAGS_REQUIRED')
  process.umask(0o077)
  const report = await execute({
    directory: DIRECTORY, attempt: Number(args[1]), binding: await sourceBinding(),
    load: readEnvironmentCredential, request: https.request,
  })
  console.log(JSON.stringify(report))
  if (!report.structured_text_received) process.exitCode = 1
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch(error => {
    console.error(JSON.stringify({ event: 'text_preflight_stopped',
      code: error instanceof PreflightFailure ? error.code : 'PREFLIGHT_FAILED' }))
    process.exitCode = 1
  })
}
