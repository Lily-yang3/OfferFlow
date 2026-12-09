import assert from 'node:assert/strict'
import { execFile } from 'node:child_process'
import { EventEmitter } from 'node:events'
import { chmod, mkdir, mkdtemp, readFile, readdir, rmdir, stat, symlink, unlink, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { PassThrough } from 'node:stream'
import { fileURLToPath } from 'node:url'
import { promisify } from 'node:util'
import test from 'node:test'
import { readEnvironmentCredential } from './dmx-credentials.mjs'
import { BUDGET, digest, execute, inspectBudget, MAX_RESPONSE_BYTES, REQUEST_JSON, requestCompletion, sanitizeCompletion } from './dmx-text-preflight.mjs'

const exec = promisify(execFile)
const KEY = 'SYNTHETIC-QWEN-PREFLIGHT-TOKEN'
const binding = { sha256: 'a'.repeat(64) }
const parent = fileURLToPath(new URL('../.cache/verification/', import.meta.url))
const put = (directory, name, value) => writeFile(join(directory, name), JSON.stringify(value, null, 2) + '\n', { mode: 0o600, flag: 'wx' })
const failure = code => error => error.code === code && error.message === code

function completion() {
  return {
    id: 'synthetic-completion-1', object: 'chat.completion', model: 'qwen-plus',
    choices: [{ index: 0, finish_reason: 'stop', message: {
      role: 'assistant', content: JSON.stringify({ kind: 'WAIT', missing_information: ['source_excerpt'] }),
    } }],
    usage: { prompt_tokens: 70, completion_tokens: 15, total_tokens: 85 },
  }
}

async function fixture(t) {
  await mkdir(parent, { recursive: true })
  const directory = await mkdtemp(join(parent, 'qwen-preflight-test-'))
  await chmod(directory, 0o700)
  await put(directory, 'budget.json', BUDGET)
  t.after(async () => {
    for (const name of await readdir(directory)) await unlink(join(directory, name))
    await rmdir(directory)
  })
  return directory
}

async function approve(directory, attempt = 1, maximum = 1_000_000, change = value => value) {
  const evidenceName = `account-bound-${attempt}.json`
  await put(directory, evidenceName, { synthetic_test_only: true, description: 'Not a real billing review or execution permission.' })
  const previous = []
  for (let index = 1; index < attempt; index++) previous.push(digest(await readFile(join(directory, `attempt-${index}.result.json`))))
  const approval = {
    schema: 1, attempt, execute_one_request: true, source_sha256: binding.sha256,
    request_sha256: digest(REQUEST_JSON), budget_sha256: digest(await readFile(join(directory, 'budget.json'))),
    previous_results_sha256: previous,
    account_bound: {
      verified_for_this_account_and_request: true, maximum_cny_micros: maximum,
      evidence_sha256: digest(await readFile(join(directory, evidenceName))),
    },
    coordinator_decision_reference: 'synthetic-test-only/not-real-approval',
  }
  await put(directory, `approval-${attempt}.json`, change(approval))
}

function transport({ status = 200, body = completion(), mode = 'normal', key = KEY } = {}) {
  let requests = 0, ends = 0
  return {
    counts: () => ({ requests, ends }),
    request(url, options, callback) {
      requests++
      assert.equal(url, 'https://www.dmxapi.cn/v1/chat/completions')
      assert.equal(options.method, 'POST')
      assert.equal(options.agent, false)
      assert.equal(options.rejectUnauthorized, true)
      assert.equal(options.maxHeaderSize, 8192)
      assert.deepEqual(options.headers, {
        Authorization: `Bearer ${key}`, Accept: 'application/json', 'Content-Type': 'application/json',
        'Content-Length': Buffer.byteLength(REQUEST_JSON), 'Accept-Encoding': 'identity',
      })
      if (mode === 'throw') throw new Error(`Private transport failure: ${key}`)
      const req = new EventEmitter()
      req.destroy = () => {}
      req.end = payload => {
        ends++
        assert.equal(payload, REQUEST_JSON)
        const parsed = JSON.parse(payload)
        assert.deepEqual(Object.keys(parsed).sort(), ['enable_search', 'enable_thinking', 'max_tokens', 'messages',
          'model', 'n', 'response_format', 'stream'].sort())
        assert.equal(parsed.model, 'qwen-plus')
        assert.equal(parsed.n, 1)
        assert.equal(parsed.stream, false)
        assert.equal(parsed.max_tokens, 128)
        assert.equal(parsed.enable_thinking, false)
        assert.equal(parsed.enable_search, false)
        assert.deepEqual(parsed.response_format, { type: 'json_object' })
        assert.deepEqual(parsed.messages.map(message => message.role), ['system', 'user'])
        assert.ok(Buffer.byteLength(payload) < 1024)
        if (mode === 'hang') return
        queueMicrotask(() => {
          if (mode === 'error') { req.emit('error', new Error(key)); return }
          const incoming = new PassThrough()
          incoming.statusCode = status
          incoming.headers = { 'content-type': 'application/json', location: `https://invalid.example/${key}` }
          callback(incoming)
          if (mode === 'aborted') { incoming.emit('aborted'); return }
          if (mode === 'oversize') incoming.end(Buffer.alloc(MAX_RESPONSE_BYTES + 1, 65))
          else if (mode === 'exact-size') incoming.end(JSON.stringify(body).padEnd(MAX_RESPONSE_BYTES, ' '))
          else if (mode === 'invalid-json') incoming.end(`not-json-${key}`)
          else incoming.end(JSON.stringify(body))
        })
      }
      return req
    },
  }
}

async function run(directory, { attempt = 1, load, ...settings } = {}) {
  const fake = transport(settings)
  const key = settings.key ?? KEY
  let reads = 0, credential
  const report = await execute({
    directory, attempt, binding, request: fake.request, timeout: settings.mode === 'hang' ? 5 : 1000,
    load: async () => {
      reads++
      const state = await inspectBudget(directory)
      assert.equal(state.attempts.length, attempt)
      assert.equal((await stat(join(directory, `attempt-${attempt}.started.json`))).mode & 0o777, 0o600)
      credential = load ? await load() : Buffer.from(key)
      return credential
    },
  })
  if (Buffer.isBuffer(credential)) assert.ok(credential.every(byte => byte === 0))
  for (const name of await readdir(directory)) {
    if (name === '.env.app') continue
    assert.ok(!(await readFile(join(directory, name), 'utf8')).includes(key), name)
  }
  return { report, reads, ...fake.counts() }
}

async function forbiddenIo(directory, attempt, code) {
  let calls = 0
  await assert.rejects(execute({
    directory, attempt, binding,
    load: async () => { calls++; throw new Error('Real credential access must not happen') },
    request: () => { calls++; throw new Error('External request must not happen') },
  }), failure(code))
  assert.equal(calls, 0)
}

test('missing approval, missing budget and unsafe records fail before any credential or transport access', async t => {
  await t.test('missing approval is not automatically created', async t => {
    const directory = await fixture(t)
    await forbiddenIo(directory, 1, 'REVIEWED_PRIVATE_RECORD_REQUIRED')
    assert.deepEqual(await readdir(directory), ['budget.json'])
  })
  await t.test('missing ledger is not reinitialized', async t => {
    const directory = await fixture(t)
    await unlink(join(directory, 'budget.json'))
    await forbiddenIo(directory, 1, 'REVIEWED_PRIVATE_RECORD_REQUIRED')
    assert.deepEqual(await readdir(directory), [])
  })
  await t.test('unsafe budget permissions are rejected, not repaired silently', async t => {
    const directory = await fixture(t)
    await chmod(join(directory, 'budget.json'), 0o644)
    await forbiddenIo(directory, 1, 'PRIVATE_RECORD_INVALID')
  })
  await t.test('symbolic-link approvals cannot select a different permission record', async t => {
    const directory = await fixture(t)
    await symlink(join(directory, 'budget.json'), join(directory, 'approval-1.json'))
    await forbiddenIo(directory, 1, 'REVIEWED_PRIVATE_RECORD_REQUIRED')
  })
})

test('approval binds exact source, request, original budget and an explicit account billing review', async t => {
  const changes = [
    ['source', approval => ({ ...approval, source_sha256: 'b'.repeat(64) }), 'EXECUTION_APPROVAL_REQUIRED'],
    ['request', approval => ({ ...approval, request_sha256: 'c'.repeat(64) }), 'EXECUTION_APPROVAL_REQUIRED'],
    ['budget', approval => ({ ...approval, budget_sha256: 'd'.repeat(64) }), 'EXECUTION_APPROVAL_REQUIRED'],
    ['permission', approval => ({ ...approval, execute_one_request: false }), 'EXECUTION_APPROVAL_REQUIRED'],
    ['billing', approval => ({ ...approval, account_bound: { ...approval.account_bound, verified_for_this_account_and_request: false } }), 'ACCOUNT_BILLING_BOUND_REQUIRED'],
    ['zero ceiling', approval => ({ ...approval, account_bound: { ...approval.account_bound, maximum_cny_micros: 0 } }), 'ACCOUNT_BILLING_BOUND_REQUIRED'],
    ['changed evidence', approval => ({ ...approval, account_bound: { ...approval.account_bound, evidence_sha256: 'e'.repeat(64) } }), 'ACCOUNT_BILLING_EVIDENCE_CHANGED'],
  ]
  for (const [name, change, code] of changes) await t.test(name, async t => {
    const directory = await fixture(t)
    await approve(directory, 1, 1_000_000, change)
    await forbiddenIo(directory, 1, code)
    assert.equal((await inspectBudget(directory)).attempts.length, 0)
  })
})

test('the synthetic ENV reader is reused once, after durable reservation, for one fixed JSON request', async t => {
  const directory = await fixture(t)
  await writeFile(join(directory, '.env.app'), `OFFERFLOW_DMXAPI_CREDENTIAL_SOURCE=ENV\nOFFERFLOW_DMXAPI_API_KEY=${KEY}\n`, { mode: 0o600 })
  await approve(directory)
  const result = await run(directory, {
    load: () => readEnvironmentCredential(directory), body: { ...completion(), id: KEY, provider_debug: KEY },
  })
  assert.equal(result.reads, 1)
  assert.equal(result.requests, 1)
  assert.equal(result.ends, 1)
  assert.equal(result.report.structured_text_received, true)
  assert.deepEqual(result.report.response.structured_output, { kind: 'WAIT', missing_information: ['source_excerpt'] })
  assert.equal(result.report.response.usage.cached_tokens, null)
  assert.equal(result.report.response.usage.reasoning_tokens, null)
  assert.equal(result.report.account_charge_cny, null)
  assert.equal(result.report.response.public_tariff_estimate_cny, null)
  assert.equal(result.report.account_charge_status, 'UNKNOWN')
  assert.equal(result.report.remaining_budget_cny_micros, 9_000_000)
})

test('HTTP errors, redirects, timeout, transport errors and unsafe bodies consume one slot without retry', async t => {
  const cases = [
    ['unauthorized', { status: 401 }, 'HTTP_REJECTED'],
    ['redirect', { status: 302 }, 'HTTP_REJECTED'],
    ['rate limit', { status: 429 }, 'HTTP_REJECTED'],
    ['server error', { status: 500 }, 'HTTP_REJECTED'],
    ['timeout', { mode: 'hang' }, 'REQUEST_TIMED_OUT'],
    ['synchronous failure', { mode: 'throw' }, 'TRANSPORT_FAILED'],
    ['asynchronous failure', { mode: 'error' }, 'TRANSPORT_FAILED'],
    ['oversized body', { mode: 'oversize' }, 'RESPONSE_TOO_LARGE'],
    ['invalid JSON', { mode: 'invalid-json' }, 'RESPONSE_INVALID_JSON'],
    ['aborted body', { mode: 'aborted' }, 'RESPONSE_ABORTED'],
  ]
  for (const [name, options, code] of cases) await t.test(name, async t => {
    const directory = await fixture(t)
    await approve(directory)
    const result = await run(directory, options)
    assert.equal(result.report.structured_text_received, false)
    assert.equal(result.report.failure.code, code)
    assert.equal(result.requests, 1)
    assert.equal(result.report.may_have_been_sent, true)
    assert.equal((await inspectBudget(directory)).reserved_cny_micros, 1_000_000)
    await forbiddenIo(directory, 1, 'ATTEMPT_ALREADY_RESERVED_OR_OUT_OF_ORDER')
  })
  await t.test('exactly the response-byte limit is accepted', async t => {
    const directory = await fixture(t)
    await approve(directory)
    const result = await run(directory, { mode: 'exact-size' })
    assert.equal(result.report.structured_text_received, true)
    assert.equal(result.requests, 1)
  })
})

test('a credential failure is sanitized and conservatively retains the reserved slot', async t => {
  const directory = await fixture(t)
  await approve(directory)
  const result = await run(directory, { load: async () => { throw new Error(KEY) } })
  assert.equal(result.report.failure.code, 'ENV_CREDENTIAL_UNAVAILABLE')
  assert.equal(result.report.transport_calls, 0)
  assert.equal(result.report.may_have_been_sent, false)
  assert.equal(result.requests, 0)
  assert.equal((await inspectBudget(directory)).attempts.length, 1)
})

test('unsupported usage diagnostics locate root and nested fields while retaining rejection and reservation', async t => {
  const directory = await fixture(t)
  await approve(directory)
  const body = completion()
  Object.assign(body.usage, {
    extra_count: 21, extra_text: KEY, extra_object: { private: KEY }, extra_array: [KEY],
    extra_flag: true, extra_null: null, extra_fraction: 0.25,
    prompt_tokens_details: { cached_tokens: 0, audio_tokens: 0 },
    completion_tokens_details: { reasoning_tokens: 0, accepted_prediction_tokens: 2 },
  })
  const result = await run(directory, { body })
  assert.deepEqual(result.report.failure, {
    code: 'USAGE_FIELDS_UNSUPPORTED', http_status: 200,
    usage_diagnostics: {
      fields: [
        { path: 'usage.extra_count', kind: 'nonzero_integer' },
        { path: 'usage.extra_text', kind: 'string' },
        { path: 'usage.extra_object', kind: 'object' },
        { path: 'usage.extra_array', kind: 'array' },
        { path: 'usage.extra_flag', kind: 'boolean' },
        { path: 'usage.extra_null', kind: 'null' },
        { path: 'usage.extra_fraction', kind: 'other_number' },
        { path: 'usage.prompt_tokens_details.audio_tokens', kind: 'zero_integer' },
        { path: 'usage.completion_tokens_details.accepted_prediction_tokens', kind: 'nonzero_integer' },
      ],
      omitted_fields: 0,
    },
  })
  assert.equal(result.report.structured_text_received, false)
  assert.equal(result.report.response, undefined)
  assert.equal(result.report.account_charge_cny, null)
  assert.equal(result.report.account_charge_status, 'UNKNOWN')
  assert.equal(result.requests, 1)
  assert.equal(result.ends, 1)
  assert.equal((await inspectBudget(directory)).reserved_cny_micros, 1_000_000)
  await forbiddenIo(directory, 1, 'ATTEMPT_ALREADY_RESERVED_OR_OUT_OF_ORDER')
})

test('unsupported usage diagnostics omit secret reflections from errors, serialized output and evidence', async t => {
  const directory = await fixture(t)
  await approve(directory)
  const key = 'Synthetic_Secret_Key42'
  const reflections = [key, key.toLowerCase(), key.replaceAll('_', ''),
    Buffer.from(key).toString('hex'), Buffer.from(key).toString('base64url')]
  const names = [...reflections.map(value => `leak_${value}`), 'bad\nname', 'bad.name', 'x'.repeat(65),
    'bad\n', 'bad\r', 'bad\u2028', 'bad\u2029']
  const body = completion()
  body.usage.safe_detail = key
  for (const name of names) body.usage[name] = key
  const expected = { fields: [{ path: 'usage.safe_detail', kind: 'string' }], omitted_fields: names.length }
  const fake = transport({ key, body })
  await assert.rejects(requestCompletion(Buffer.from(key), { request: fake.request }), error => {
    assert.equal(error.code, 'USAGE_FIELDS_UNSUPPORTED')
    assert.equal(error.message, 'USAGE_FIELDS_UNSUPPORTED')
    assert.deepEqual(error.usageDiagnostics, expected)
    for (const reflected of reflections) {
      assert.ok(!String(error).includes(reflected))
      assert.ok(!JSON.stringify(error).includes(reflected))
    }
    return true
  })
  const { report } = await run(directory, { key, body })
  assert.deepEqual(report.failure.usage_diagnostics, expected)
  const stored = await readFile(join(directory, 'attempt-1.result.json'), 'utf8')
  assert.deepEqual(JSON.parse(stored), report)
  for (const reflected of reflections) {
    assert.ok(!JSON.stringify(report).includes(reflected))
    assert.ok(!stored.includes(reflected))
  }
})

test('unsupported usage diagnostics bound field count, name length and characters across all levels', async t => {
  const directory = await fixture(t)
  await approve(directory)
  const body = completion()
  body.usage['x'.repeat(64)] = 0
  body.usage['x'.repeat(65)] = KEY
  body.usage['bad\nname'] = KEY
  for (let index = 0; index < 20; index++) body.usage[`extra_${index}`] = index
  body.usage.prompt_tokens_details = { extra_prompt: 0 }
  body.usage.completion_tokens_details = { extra_output: 0 }
  const { report } = await run(directory, { body })
  assert.equal(report.failure.code, 'USAGE_FIELDS_UNSUPPORTED')
  const diagnostic = report.failure.usage_diagnostics
  assert.equal(diagnostic.fields.length, 16)
  assert.equal(diagnostic.omitted_fields, 9)
  assert.equal(diagnostic.fields[0].path, `usage.${'x'.repeat(64)}`)
  assert.ok(diagnostic.fields.every(field => /^[A-Za-z_][A-Za-z0-9_]{0,63}$/.test(field.path.split('.').at(-1))))
  assert.ok(Buffer.byteLength(JSON.stringify(diagnostic)) < 3072)
})

test('all three attempts share the original cap and a fresh process cannot reuse a slot or start a fourth', async t => {
  const directory = await fixture(t)
  for (let attempt = 1; attempt <= 3; attempt++) {
    await approve(directory, attempt)
    const result = await run(directory, { attempt, status: 401 })
    assert.equal(result.requests, 1)
  }
  const moduleUrl = new URL('./dmx-text-preflight.mjs', import.meta.url).href
  const script = `
    import { execute, inspectBudget } from ${JSON.stringify(moduleUrl)};
    const directory = process.argv[1];
    const state = await inspectBudget(directory);
    let calls = 0;
    const failures = [];
    for (const attempt of [1, 4]) {
      try { await execute({directory, attempt, binding: {sha256: '${binding.sha256}'},
        load: async () => { calls++; }, request: () => { calls++; }}); }
      catch (error) { failures.push(error.code); }
    }
    console.log(JSON.stringify({attempts: state.attempts.length, reserved: state.reserved_cny_micros, calls, failures}));
  `
  const output = await exec(process.execPath, ['--input-type=module', '-e', script, directory], { env: {}, timeout: 5000 })
  assert.equal(output.stderr, '')
  assert.deepEqual(JSON.parse(output.stdout), {
    attempts: 3, reserved: 3_000_000, calls: 0,
    failures: ['ATTEMPT_ALREADY_RESERVED_OR_OUT_OF_ORDER', 'ATTEMPT_LIMIT'],
  })
})

test('failed requests do not refund a ceiling and the remaining CNY10 budget cannot be exceeded', async t => {
  const directory = await fixture(t)
  await approve(directory, 1, 6_000_000)
  await run(directory, { status: 500 })
  await approve(directory, 2, 5_000_000)
  await forbiddenIo(directory, 2, 'BUDGET_EXHAUSTED')
  assert.equal((await inspectBudget(directory)).reserved_cny_micros, 6_000_000)
  await unlink(join(directory, 'approval-2.json'))
  await unlink(join(directory, 'account-bound-2.json'))
  await approve(directory, 2, 4_000_000)
  const exact = await run(directory, { attempt: 2 })
  assert.equal(exact.report.remaining_budget_cny_micros, 0)
  await approve(directory, 3, 1)
  await forbiddenIo(directory, 3, 'BUDGET_EXHAUSTED')
})

test('a later request needs the exact previous receipt reviewed, including a previous failure', async t => {
  const directory = await fixture(t)
  await approve(directory)
  await run(directory, { status: 500 })
  await approve(directory, 2, 1_000_000, approval => ({ ...approval, previous_results_sha256: ['0'.repeat(64)] }))
  await forbiddenIo(directory, 2, 'PREVIOUS_RESULT_REVIEW_REQUIRED')
  assert.equal((await inspectBudget(directory)).attempts.length, 1)
})

test('crash uncertainty and concurrent starts fail closed instead of expiring locks or recycling slots', async t => {
  await t.test('a stale lock is not removed by a new invocation', async t => {
    const directory = await fixture(t)
    await writeFile(join(directory, 'send.lock'), '', { mode: 0o600 })
    await forbiddenIo(directory, 1, 'BUDGET_BUSY_OR_UNRESOLVED')
    assert.ok((await readdir(directory)).includes('send.lock'))
  })
  await t.test('an unfinished durable reservation cannot be retried or advanced past', async t => {
    const directory = await fixture(t)
    await put(directory, 'attempt-1.started.json', {
      attempt: 1, budget_id: BUDGET.id, reserved_cny_micros: 1_000_000,
      request_sha256: digest(REQUEST_JSON), source_sha256: binding.sha256,
    })
    await forbiddenIo(directory, 1, 'ATTEMPT_ALREADY_RESERVED_OR_OUT_OF_ORDER')
    await put(directory, 'attempt-1.result.json', { attempt: 1 })
    await approve(directory, 2)
    await unlink(join(directory, 'attempt-1.result.json'))
    await forbiddenIo(directory, 2, 'REVIEWED_PRIVATE_RECORD_REQUIRED')
  })
  await t.test('only one concurrent invocation can read a credential or invoke transport', async t => {
    const directory = await fixture(t)
    await approve(directory)
    let arrived, resume
    const entered = new Promise(resolve => { arrived = resolve })
    const release = new Promise(resolve => { resume = resolve })
    const first = run(directory, { load: async () => { arrived(); await release; return Buffer.from(KEY) } })
    await entered
    try { await forbiddenIo(directory, 1, 'BUDGET_BUSY_OR_UNRESOLVED') }
    finally { resume() }
    assert.equal((await first).requests, 1)
    assert.equal((await inspectBudget(directory)).attempts.length, 1)
  })
})

test('unexpected model aliases, tools, thinking, extra fields and truncated or missing usage are not accepted', () => {
  const changes = [
    value => { value.model = 'qwen-plus-search' },
    value => { value.error = { message: KEY } },
    value => { value.choices[0].finish_reason = 'length' },
    value => { value.choices[0].message.tool_calls = [] },
    value => { value.choices[0].message.reasoning_content = KEY },
    value => { value.choices[0].message.content = JSON.stringify({ kind: 'WAIT', missing_information: ['source_excerpt'], private: KEY }) },
    value => { value.choices[0].message.content = '```json\n{}\n```' },
    value => { value.usage.completion_tokens = 129 },
    value => { value.usage.total_tokens = -1 },
    value => { value.usage.completion_tokens_details = { reasoning_tokens: 5 } },
    value => { value.usage.prompt_tokens_details = { cached_tokens: 71 } },
    value => { delete value.usage },
  ]
  for (const change of changes) {
    const value = completion()
    change(value)
    assert.throws(() => sanitizeCompletion(value), error => error.message === error.code && !error.message.includes(KEY))
  }
  const value = completion()
  value.usage.cache_creation_input_tokens = 20
  assert.throws(() => sanitizeCompletion(value), failure('USAGE_FIELDS_UNSUPPORTED'))
})
