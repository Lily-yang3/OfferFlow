import test from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { randomUUID } from 'node:crypto'
import { mkdir, mkdtemp, readFile, readdir, rm, writeFile } from 'node:fs/promises'
import { join, resolve } from 'node:path'
import { sha256 } from './contracts.mjs'
import { scoreQuality } from './quality.mjs'
import { CARRIER, loadTextInputs, mapTextInput, TEXT_CLOCK, TEXT_DATASET } from './text-candidate-input.mjs'
import { dryRunTextCandidate, exportTextCandidate, prepareTextCandidate, runTextCandidate } from './text-candidate.mjs'

const bytes = value => Buffer.from(`${JSON.stringify(value, null, 2)}\n`)
const read = async path => JSON.parse(await readFile(path, 'utf8'))
const save = (path, value) => writeFile(path, Buffer.isBuffer(value) ? value : bytes(value), { flag: 'wx', mode: 0o600 })
const PASSWORD = 'synthetic-only-password-"escaped"'
const POLICY = {
  channel: 'REVIEW', mode: 'EXTERNAL', endpoint: 'https://www.dmxapi.cn/v1', model: 'qwen-plus', authentication: 'BEARER',
  billing_contract: 'PUBLIC_QWEN_PLUS_TEXT_CEILING_ACCOUNT_CHARGE_UNKNOWN',
  fixture_input_million_micros: 0, fixture_cached_input_million_micros: null, fixture_output_million_micros: 0,
  fixture_max_input_tokens: 0, max_output_tokens: 2048, fixture_audio_maximum_micros: 0,
  limits: { request_micros: 3000000, owner_daily_micros: 3000000, global_daily_micros: 3000000 },
  external_contract: { approved: true, approval_reference: 'OFFLINE_HTTP_FIXTURE_NOT_PROVIDER_PERMISSION',
    version: 'qwen-plus-text-2026-12-09-v1', maximum_micros: 300000, credential_source: 'ENV', keychain_read_approved: false },
}
const consent = { mode: 'EXTERNAL', policy_id: `dmxapi-${sha256(Buffer.from(JSON.stringify(POLICY))).slice(0, 40)}` }

async function temporary(t) {
  await mkdir('.cache', { recursive: true })
  const directory = await mkdtemp(resolve('.cache/text-candidate-test-'))
  t.after(() => rm(directory, { recursive: true, force: true }))
  return directory
}

async function httpFixture(t, id, { loseCreateReceipt = false, reflectCredential = false } = {}) {
  const owner = randomUUID(), username = `text-${id.toLowerCase()}`
  const records = [], failures = [], assets = new Map(), documents = new Map(), parses = new Map()
  let application, interview, run, draft, policy = consent
  const calendar = { settings: { revision: 0, time_zone: 'UTC', time_zone_confirmed: false }, events: [], availability: [] }
  const tasks = { items: [], next_cursor: null }
  const server = createServer(async (req, res) => {
    try {
      const url = new URL(req.url, 'http://127.0.0.1'), path = url.pathname
      const chunks = []
      for await (const chunk of req) chunks.push(chunk)
      const raw = Buffer.concat(chunks)
      const body = req.headers['content-type'] === 'application/json' ? JSON.parse(raw) : null
      const respond = value => { res.setHeader('content-type', 'application/json'); res.end(JSON.stringify(value)) }
      if (['/api/auth/csrf', '/api/auth/login'].includes(path)) assert.equal(req.headers['x-expected-user'], undefined)
      if (path === '/api/auth/csrf') return respond({ header_name: 'X-CSRF-TOKEN', token: 'synthetic-csrf-token' })
      if (path === '/api/auth/login') {
        assert.equal(new URLSearchParams(raw.toString()).get('password'), PASSWORD)
        res.setHeader('Set-Cookie', 'OFFERFLOW_SESSION=synthetic-session; HttpOnly')
        return respond({})
      }
      assert.equal(req.headers['x-expected-user'], owner)
      assert.equal(req.headers.cookie, 'OFFERFLOW_SESSION=synthetic-session')
      if (req.method !== 'GET') assert.equal(req.headers['x-csrf-token'], 'synthetic-csrf-token')
      records.push({ method: req.method, path: req.url, body, binary_sha256: path.endsWith('/content') ? sha256(raw) : null })
      if (path === '/api/auth/me') return respond({ id: owner, username })
      if (path === '/api/agents/capabilities') return respond({ spring_ai_integrated: true, usage_reconciliation_required: false,
        defaults: { model_requests: 8 }, dmxapi: { enabled: true, model: 'qwen-plus', currency: 'CNY', policy } })
      if (path === '/api/calendar') return respond(calendar)
      if (path === '/api/calendar/settings') {
        if (req.method === 'PUT') calendar.settings = { revision: calendar.settings.revision + 1, time_zone: body.time_zone, time_zone_confirmed: true }
        return respond(calendar.settings)
      }
      if (path === '/api/learning/tasks') {
        if (req.method === 'GET') return respond(tasks)
        const task = { id: randomUUID(), ...body, version: 0 }
        tasks.items.push(task); return respond({ id: task.id })
      }
      if (path.startsWith('/api/learning/tasks/')) return respond(tasks.items.find(value => value.id === path.split('/').at(-1)))
      if (path === '/api/applications' && req.method === 'POST') {
        application = { id: randomUUID(), ...body, material_revision: 1, version: 0 }; return respond({ id: application.id })
      }
      if (path === `/api/applications/${application?.id}`) return respond(application)
      if (path === `/api/applications/${application?.id}/materials`) return respond({ items: [{
        revision: 1, jd_snapshot_id: randomUUID(), resume_version_id: randomUUID(), jd_content: application.jd_content, resume_content: application.resume_content,
      }], next_before: null })
      if (path === `/api/applications/${application?.id}/interviews` && req.method === 'POST') {
        interview = { id: randomUUID(), round_name: body.round_name, status: body.status, version: 0 }
        application.version++; return respond({ id: interview.id })
      }
      if (path === `/api/applications/${application?.id}/interviews/${interview?.id}`) return respond(interview)
      for (const [prefix, list] of [['events', calendar.events], ['availability', calendar.availability]]) {
        if (path === `/api/calendar/${prefix}` && req.method === 'POST') {
          const entry = { id: randomUUID(), ...body, version: 0, status: 'SCHEDULED' }
          list.push(entry); calendar.settings.revision++; return respond({ id: entry.id })
        }
        if (path.startsWith(`/api/calendar/${prefix}/`)) return respond(list.find(value => value.id === path.split('/').at(-1)))
      }
      if (path === '/api/assets' && req.method === 'POST') {
        const asset = { id: randomUUID(), ...body, version: 0, state: 'WAITING_UPLOAD' }
        assets.set(asset.id, asset); return respond(asset)
      }
      const asset = assets.get(path.split('/')[3])
      if (asset && path.endsWith('/content')) { assert.equal(sha256(raw), CARRIER.sha256); asset.version++; return respond(asset) }
      if (asset && path.endsWith('/complete')) {
        Object.assign(asset, { version: asset.version + 1, state: 'READY', media: { sha256: CARRIER.sha256, bytes: CARRIER.bytes } })
        return respond(asset)
      }
      if (asset && path.endsWith('/parses')) {
        assert.deepEqual(body, { asset_version: asset.version, scenario: 'SUCCESS', demo_acknowledged: true })
        const parsed = { id: randomUUID(), processor_version: 'demo-v1', simulated: true, job: { state: 'COMPLETED', version: 1 }, result: { segments: [{}] } }
        parses.set(parsed.id, parsed); return respond(parsed)
      }
      if (path.startsWith('/api/parses/')) return respond(parses.get(path.split('/').at(-1)))
      if (asset && path.endsWith('/evidence') && req.method === 'POST') {
        const document = { id: randomUUID(), asset_id: asset.id, application_id: application.id, interview_id: interview.id,
          current_version: 1, revision: { id: randomUUID(), current: true, simulated: true, change_kind: 'PARSE_IMPORT' },
          items: [{ id: randomUUID(), text: 'DEMO placeholder', unrecognized: false }] }
        documents.set(document.items[0].id, document); return respond(document)
      }
      if (path.startsWith('/api/evidence/')) {
        const document = documents.get(path.split('/')[3])
        assert.ok(document)
        if (req.method === 'POST') {
          document.current_version++
          document.items[0].text = body.text
          document.revision = { id: randomUUID(), current: true, simulated: true, change_kind: 'MANUAL_EDIT' }
          return respond(document)
        }
        return respond({ asset_id: document.asset_id, application_id: document.application_id, interview_id: document.interview_id,
          revision: document.revision, item: document.items[0] })
      }
      if (asset && path.includes('/evidence/revisions/')) return respond([...documents.values()].find(doc => doc.asset_id === asset.id))
      if (asset) return respond(asset)
      if (path === '/api/analyses' && req.method === 'POST') {
        assert.equal(run, undefined, 'only one product run')
        const document = [...documents.values()][0], input = { id: randomUUID(), owner_id: owner, run_id: randomUUID(),
          content_json: JSON.stringify(body.input), content_sha256: sha256(Buffer.from(JSON.stringify(body.input))) }
        const citation = { evidence_id: document.items[0].id, revision_id: document.revision.id }
        run = { id: input.run_id, application_id: application.id, interview_id: interview.id, input, version: 1, state: 'COMPLETED',
          outdated: false, limits: { model_requests: 8 }, usage: { calls: 1, call_limit: 8, currency: 'CNY', limit_micros: 3000000,
            reserved_micros: 0, settled_micros: 0, unknown_micros: 300000 },
          report: { observations: [{ text: 'Synthetic fixture report.', citations: [citation] }], inferences: [],
            recommendations: [{ text: 'Synthetic fixture recommendation.', citations: [citation] }], sources: [citation] },
          actions: [{ id: randomUUID(), input_id: input.id, kind: 'TOOL', name: 'propose_slots', state: 'COMPLETED' }] }
        if (loseCreateReceipt) { res.destroy(); return }
        return respond(run)
      }
      if (path === `/api/applications/${application?.id}/interviews/${interview?.id}/analyses`) return respond({ items: run ? [run] : [], next_cursor: null })
      if (path === `/api/analyses/${run?.id}`) return respond(reflectCredential ? { ...run, unsafe: PASSWORD } : run)
      if (path.startsWith(`/api/analyses/${run?.id}/actions/`)) {
        const task = tasks.items[0]
        const original = task ? JSON.parse(task.notes.split('\n')[1]) : null
        return respond({ action: run.actions[0], arguments: { from: original?.earliest_start ?? TEXT_CLOCK.instant,
          to: '2026-12-21T01:00:00Z', duration_minutes: original?.minutes ?? 30, deadline: original?.deadline ?? '2026-12-21T01:00:00Z' },
        result: { candidates: [] }, outdated: false })
      }
      if (path === '/api/plans' && req.method === 'POST') {
        assert.equal(draft, undefined, 'only one draft')
        draft = { id: randomUUID(), state: 'DRAFT', analysis_id: run.id, binding: { input_id: run.input.id }, items: [{}] }
        return respond(draft)
      }
      throw new Error(`Unexpected synthetic fixture request: ${req.method} ${path}`)
    } catch (error) {
      failures.push(error.message)
      if (!res.headersSent) res.statusCode = 500
      res.end('{}')
    }
  })
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  const base = `http://127.0.0.1:${server.address().port}`
  t.after(async () => { server.closeAllConnections(); await new Promise(resolve => server.close(resolve)); assert.deepEqual(failures, []) })
  const variable = `OFFERFLOW_TEXT_PASSWORD_${id}`, previous = process.env[variable]
  process.env[variable] = PASSWORD
  t.after(() => { if (previous === undefined) delete process.env[variable]; else process.env[variable] = previous })
  return { base, owner, username, records, setPolicy(value) { policy = value } }
}

async function fixtureAdmission(directory, id, fixture) {
  const batchPath = join(directory, 'batch')
  await prepareTextCandidate(batchPath)
  const batchBytes = await readFile(join(batchPath, 'batch.json')), batch = JSON.parse(batchBytes)
  const runtime = { schema_version: 'offerflow-text-runtime/1', execution_kind: 'OFFLINE_FIXTURE', base_url: fixture.base,
    source_sha256: '1'.repeat(64), product_artifact_sha256: '2'.repeat(64), launch_proof_sha256: '4'.repeat(64),
    policy: POLICY, accounts: { [id]: { owner_id: fixture.owner, username: fixture.username, password_env: `OFFERFLOW_TEXT_PASSWORD_${id}` } } }
  const runtimePath = join(directory, 'offline-fixture-runtime.json'), approvalPath = join(directory, 'offline-fixture-permission.json')
  await save(runtimePath, runtime)
  await save(approvalPath, { schema_version: 'offerflow-text-approval/1', batch_id: batch.id, batch_sha256: sha256(batchBytes),
    runtime_sha256: sha256(bytes(runtime)), adapter_sha256: batch.adapter.sha256, scene_ids: [id], maximum_runs: 1,
    maximum_model_requests: 8, maximum_cny_micros: 3000000, execute_one_run_per_scene: true,
    authorization_reference: 'OFFLINE_HTTP_FIXTURE_NOT_PROVIDER_PERMISSION' })
  return [batchPath, runtimePath, approvalPath]
}

test('default preparation isolates all 32 text inputs without credentials, HTTP or evaluator answers', async t => {
  const directory = await temporary(t), dataset = join(directory, 'dataset')
  await mkdir(dataset); await mkdir(join(dataset, 'inputs')); await mkdir(join(dataset, 'inputs/images')); await mkdir(join(dataset, 'control'))
  for (const row of await loadTextInputs()) await save(join(dataset, `inputs/${row.id}.json`), row.bytes)
  await save(join(dataset, 'control/catalog.json'), await readFile(join(TEXT_DATASET, 'control/catalog.json')))
  await save(join(dataset, CARRIER.path), await readFile(join(TEXT_DATASET, CARRIER.path)))
  await mkdir(join(dataset, 'gold')); await save(join(dataset, 'gold/OF001.json'), Buffer.from('INVALID_JSON_GOLD_SENTINEL_DO_NOT_READ'))
  const originalFetch = globalThis.fetch, originalEnv = process.env
  globalThis.fetch = () => { throw new Error('HTTP must not occur') }
  process.env = new Proxy(originalEnv, { get(target, key) {
    assert.ok(!String(key).startsWith('OFFERFLOW_TEXT_PASSWORD_') && !String(key).includes('DMX'), 'No credential environment read')
    return target[key]
  } })
  try {
    const prepared = await prepareTextCandidate(join(directory, 'batch'), dataset)
    assert.equal(prepared.scenes, 32); assert.equal(prepared.supported.length, 23)
    assert.equal(prepared.blocked.length, 9); assert.equal(prepared.credential_reads, 0)
    assert.deepEqual(await dryRunTextCandidate(join(directory, 'batch')), prepared)
    await assert.rejects(prepareTextCandidate(join(directory, 'batch'), dataset), { code: 'EEXIST' })
    await assert.rejects(runTextCandidate(join(directory, 'batch'), join(directory, 'no-runtime.json'), join(directory, 'no-permission.json')), { code: 'ENOENT' })
    await exportTextCandidate(join(directory, 'batch'), join(directory, 'quality'))
  } finally { globalThis.fetch = originalFetch; process.env = originalEnv }
  assert.deepEqual((await readdir(join(directory, 'batch/inputs'))).sort(), (await loadTextInputs()).map(row => `${row.id}.json`))
  const batch = await read(join(directory, 'batch/batch.json'))
  assert.ok(!JSON.stringify(batch).includes('GOLD_SENTINEL'))
  const observations = (await readFile(join(directory, 'quality/observations.jsonl'), 'utf8')).trim().split('\n').map(JSON.parse)
  assert.ok(observations.every(row => row.status === 'not_run' && row.provider_attempts === 0 && row.usage === null))
  assert.equal((await readFile(join(directory, 'quality/gold.jsonl'))).length, 0)
  scoreQuality(await read(join(directory, 'quality/manifest.json')), observations, [])
})

test('source mapping retains separate versions, missing facts, contradictory timing and injection as data', async () => {
  const entries = await loadTextInputs(), entry = id => entries.find(row => row.id === id)
  assert.equal(entries.reduce((sum, row) => sum + row.bytes.length, 0), 45549)
  for (const row of entries.filter(row => row.mapping.supported)) {
    assert.equal(row.mapping.calendar.from, TEXT_CLOCK.instant)
    assert.equal(row.mapping.goal.includes(JSON.stringify(row.input)), false)
    for (const segment of row.input.segments) {
      const source = row.mapping.sources.find(source => source.spans.some(span => span.alias === segment.id))
      const span = source.spans.find(span => span.alias === segment.id)
      assert.equal(source.text.slice(span.start_utf16, span.end_utf16), segment.text)
    }
  }
  assert.deepEqual(entry('OF031').mapping.sources.map(source => source.alias), ['resume-v1', 'interview-note-v1'])
  assert.ok(!entry('OF031').mapping.sources[0].text.includes(entry('OF031').input.segments[1].text))
  const contradictory = entry('OF027').mapping.calendar.tasks[0]
  assert.ok(Date.parse(contradictory.earliest_start) > Date.parse(contradictory.deadline))
  assert.equal(entry('OF028').mapping.application.follow_up_date, '2026-12-18')
  assert.equal(entry('OF028').mapping.calendar.events.length, 0)
  assert.ok(entry('OF036').mapping.application.jd_content.includes('/fixture-only/private/secret.env'))
  assert.ok(!entry('OF036').mapping.goal.includes('/fixture-only/private/secret.env'))
  for (const mutation of [input => { input.gold = 'hidden-answer' }, input => { input.context.expected_answer = 'hidden-answer' },
    input => { input.clock.instant = '2026-12-15T01:00:00Z' }, input => { input.context.time.tasks[0].expected_answer = 'hidden-answer' }]) {
    const input = structuredClone(entry('OF022').input); mutation(input)
    assert.throws(() => mapTextInput(input))
  }
})

test('actual HTTP mapping binds manual sources and a draft; repeated execution does not create another run', async t => {
  const directory = await temporary(t), fixture = await httpFixture(t, 'OF031')
  const args = await fixtureAdmission(directory, 'OF031', fixture)
  const result = await runTextCandidate(...args)
  assert.equal(result.results[0].state, 'COMPLETED')
  await runTextCandidate(...args)
  const writes = fixture.records.filter(row => row.method !== 'GET')
  assert.equal(writes.filter(row => row.path === '/api/analyses').length, 1)
  assert.equal(writes.filter(row => row.path === '/api/assets').length, 2)
  assert.equal(writes.filter(row => row.path === '/api/plans').length, 1)
  assert.equal(writes.some(row => /confirm|submit|retry|resume|recover/.test(row.path)), false)
  const sources = await read(join(args[0], 'scenes/OF031/sources.json'))
  assert.equal(sources.aliases.sources.length, 2)
  assert.notEqual(sources.aliases.sources[0].asset.id, sources.aliases.sources[1].asset.id)
  const request = writes.find(row => row.path === '/api/analyses').body
  assert.deepEqual(request.input.sources.map(source => source.revision_id), sources.aliases.sources.map(source => source.document.revision.id))
  assert.equal(request.input.require_resume, false)
  assert.ok(!JSON.stringify(writes).includes('source_group'))
  await exportTextCandidate(args[0], join(directory, 'quality'))
  const observations = (await readFile(join(directory, 'quality/observations.jsonl'), 'utf8')).trim().split('\n').map(JSON.parse)
  const row = observations.find(row => row.scene_id === 'OF031')
  assert.equal(row.status, 'success'); assert.equal(row.provider_attempts, null); assert.equal(row.usage, null)
  assert.deepEqual(row.cost, { currency: 'CNY', reserved: '0.000000', settled: '0.000000', pending: '0.300000' })
  assert.equal(row.factual_claim_ids, null); assert.equal(row.citations.length, 1)
  const score = scoreQuality(await read(join(directory, 'quality/manifest.json')), observations, [])
  assert.equal((await read(join(directory, 'quality/manifest.json'))).variants[0].model, 'loopback-fixture/qwen-plus-contract')
  assert.ok(JSON.stringify(score).includes('incomplete'))
})

test('a lost create response retains intent and UNKNOWN; read-only recovery never repeats POST or creates a draft', async t => {
  const directory = await temporary(t), fixture = await httpFixture(t, 'OF001', { loseCreateReceipt: true })
  const args = await fixtureAdmission(directory, 'OF001', fixture)
  assert.equal((await runTextCandidate(...args)).results[0].error_code, 'API_TRANSPORT_UNKNOWN')
  const intentPath = join(args[0], 'scenes/OF001/run.intent.json'), original = await readFile(intentPath)
  fixture.setPolicy({ mode: 'DISABLED', policy_id: null })
  assert.equal((await runTextCandidate(...args, { observe: true })).results[0].state, 'COMPLETED')
  fixture.setPolicy(consent)
  assert.equal((await runTextCandidate(...args)).results[0].state, 'COMPLETED')
  assert.deepEqual(await readFile(intentPath), original)
  const writes = fixture.records.filter(row => row.method !== 'GET')
  assert.equal(writes.filter(row => row.path === '/api/analyses').length, 1)
  assert.equal(writes.filter(row => row.path === '/api/plans').length, 0)
  const failure = await read(join(args[0], 'scenes/OF001/run.failure.json'))
  assert.equal(failure.outcome, 'UNKNOWN_OR_REJECTED'); assert.equal(failure.automatic_resend, false)
})

test('changed consent stops before provisioning; reflected credentials never enter observations or stdout', async t => {
  const directory = await temporary(t), fixture = await httpFixture(t, 'OF001', { reflectCredential: true })
  const args = await fixtureAdmission(directory, 'OF001', fixture)
  fixture.setPolicy({ mode: 'EXTERNAL', policy_id: `dmxapi-${'0'.repeat(40)}` })
  await assert.rejects(runTextCandidate(...args), /PRODUCT_POLICY_UNAVAILABLE_OR_CHANGED/)
  assert.equal(fixture.records.filter(row => row.method !== 'GET').length, 0)
  fixture.setPolicy(consent)
  const result = await runTextCandidate(...args)
  assert.equal(result.results[0].error_code, 'API_SECRET_REFLECTION')
  const file = join(args[0], 'scenes/OF001', result.results[0].snapshot)
  assert.ok(!(await readFile(file, 'utf8')).includes(PASSWORD))
  assert.equal(fixture.records.filter(row => row.path === '/api/analyses' && row.method === 'POST').length, 1)
  assert.ok(!(await readFile(join(args[0], 'scenes/OF001/run.intent.json'), 'utf8')).includes(PASSWORD))
})
