import assert from 'node:assert/strict'
import { execFile, execFileSync, spawn } from 'node:child_process'
import { randomBytes, randomUUID } from 'node:crypto'
import { copyFile, mkdir, open, readFile, realpath, stat, unlink, writeFile } from 'node:fs/promises'
import { createServer } from 'node:net'
import { arch, cpus, homedir, loadavg, platform, release, totalmem } from 'node:os'
import { join, relative, resolve } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'
import { fileURLToPath } from 'node:url'
import { promisify } from 'node:util'
import { LocalResources } from './local-resources.mjs'
import { awaitSyntheticAccounts, boundedRequest, digest, localOrigin, measureStage, parseProcessSample, READ_APIS } from './performance.mjs'

const root = fileURLToPath(new URL('../', import.meta.url))
const exec = promisify(execFile)
const git = args => execFileSync('git', args, { cwd: root, maxBuffer: 8 * 1024 * 1024 }).toString().trim()
const save = (path, value) => writeFile(path, `${JSON.stringify(value, null, 2)}\n`, { flag: 'wx', mode: 0o600 })
const sequence = value => String(value).padStart(3, '0')
const expectedPaths = ['evals/performance.mjs', 'evals/performance-local.mjs', 'evals/performance.test.mjs',
  'evals/local-resources.mjs', 'evals/process.mjs', 'evals/JdbcReady.java']
const limits = Object.freeze({ work_deadline_ms: 600000, api_stop_deadline_ms: 15000, concurrency: [1, 5, 10],
  warmup_ms: 3000, warmup_requests: 500, sample_ms: 12000, sample_requests: 2400, timeout_ms: 2500 })
const scale = Object.freeze({ applications: 120, tasks: 120, events: 28, availability: 7 })

function options(args) {
  const result = {}
  for (let index = 0; index < args.length; index += 2) {
    const key = args[index]
    assert.ok(['--out', '--jar', '--jar-sha256', '--build-source'].includes(key) && args[index + 1]
      && !Object.hasOwn(result, key), 'Use --out NEW_DIRECTORY --jar LOCAL_JAR --jar-sha256 SHA256 --build-source COMMIT')
    result[key] = args[index + 1]
  }
  assert.equal(Object.keys(result).length, 4)
  assert.match(result['--jar-sha256'], /^[a-f0-9]{64}$/)
  assert.match(result['--build-source'], /^[a-f0-9]{40}$/)
  return result
}

async function unusedPort() {
  const server = createServer()
  await new Promise((resolve, reject) => {
    server.once('error', reject)
    server.listen(0, '127.0.0.1', resolve)
  })
  const port = server.address().port
  await new Promise((resolve, reject) => server.close(error => error ? reject(error) : resolve()))
  localOrigin(`http://127.0.0.1:${port}`)
  return port
}

async function startApi({ java, jar, port, cwd, env, output }) {
  const stdout = await open(join(output, 'api.stdout.log'), 'wx', 0o600)
  const stderr = await open(join(output, 'api.stderr.log'), 'wx', 0o600)
  const args = ['-Xms128m', '-Xmx512m', '-XX:MaxDirectMemorySize=128m', '-XX:ActiveProcessorCount=2',
    '-jar', jar, '--spring.profiles.active=local', '--server.address=127.0.0.1', `--server.port=${port}`]
  const child = spawn(java, args, { cwd, env, shell: false, stdio: ['ignore', stdout.fd, stderr.fd] })
  let exit
  const ended = new Promise(resolve => {
    child.once('error', error => { exit = { error: error.code ?? 'SPAWN_ERROR' } })
    child.once('close', (code, signal) => { exit = { ...exit, code, signal }; resolve(exit) })
  })
  return {
    pid: child.pid,
    metadata: { executable: java, args, pid: child.pid ?? null, started_at: new Date().toISOString(), cwd,
      cpu_limit: 'ActiveProcessorCount is a JVM hint, not an OS CPU quota',
      memory_limit: '512 MiB heap + 128 MiB direct memory; total RSS is not hard-capped' },
    alive: () => !exit && child.pid !== undefined,
    async stop() {
      if (!exit) child.kill('SIGTERM')
      let timeout
      await Promise.race([ended, new Promise(resolve => { timeout = setTimeout(resolve, 10000) })])
      clearTimeout(timeout)
      if (!exit) {
        child.kill('SIGKILL')
        await Promise.race([ended, new Promise(resolve => { timeout = setTimeout(resolve, 5000) })])
        clearTimeout(timeout)
      }
      if (exit) { await stdout.close(); await stderr.close() }
      const result = { pid: child.pid ?? null, stopped: Boolean(exit), exit: exit ?? null }
      await save(join(output, 'api-cleanup.json'), result)
      return result
    },
  }
}

async function seedAndRead(origin, password, signal, records) {
  let cookie = '', csrf, owner, issued = 0
  const request = async (path, { method = 'GET', body, status = 200, login = false } = {}) => {
    assert.ok(++issued <= 400, 'Fixture request budget exhausted')
    const headers = { Cookie: cookie }
    if (csrf) headers[csrf.header_name] = csrf.token
    if (owner) headers['X-Expected-User'] = owner
    if (method !== 'GET' && !login) {
      headers['Idempotency-Key'] = randomUUID()
      headers['Content-Type'] = 'application/json'
    }
    if (login) headers['Content-Type'] = 'application/x-www-form-urlencoded'
    const bytes = body === undefined ? undefined : login ? body : JSON.stringify(body)
    const response = await boundedRequest({ origin, path, method, headers, body: bytes, timeoutMs: 5000, signal })
    records.push({ sequence: issued, method, path, status: response.status, outcome: response.outcome,
      latency_ms: response.ended_ms - response.started_ms, response_bytes: response.bytes })
    assert.equal(response.outcome, 'received', 'Fixture request did not complete; see request observations')
    assert.equal(response.status, status, 'Fixture request status differs; response bodies/credentials are not logged')
    const cookies = response.headers['set-cookie'] ?? []
    const session = cookies.find(value => value.startsWith('OFFERFLOW_SESSION='))
    if (session) cookie = session.split(';', 1)[0]
    return { value: JSON.parse(response.body), hash: digest(response.body) }
  }
  csrf = (await request('/api/auth/csrf')).value
  assert.equal(csrf.header_name, 'X-CSRF-TOKEN')
  const login = await request('/api/auth/login', { method: 'POST', login: true,
    body: new URLSearchParams({ username: 'demo-a', password }).toString() })
  owner = login.value.id
  assert.match(owner, /^[a-f0-9-]{36}$/)
  csrf = (await request('/api/auth/csrf')).value
  const ids = { applications: [], tasks: [], events: [], availability: [] }
  const settings = (await request('/api/calendar/settings')).value
  await request('/api/calendar/settings', { method: 'PUT', body: { time_zone: 'Asia/Shanghai', revision: settings.revision } })
  const create = async (path, body) => {
    const value = (await request(path, { method: 'POST', body, status: 201 })).value
    assert.match(value.id, /^[a-f0-9-]{36}$/)
    return value.id
  }
  for (let index = 0; index < scale.applications; index++) {
    ids.applications.push(await create('/api/applications', {
      company_name: `Synthetic Company ${sequence(index)}`, job_title: 'Synthetic backend internship',
      source: 'performance-fixture-v1', notes: 'Synthetic performance data, not a real application.',
      stage: ['SAVED', 'SUBMITTED', 'INTERVIEWING'][index % 3], jd_content: 'Synthetic role requirements.',
      resume_content: 'Synthetic skills summary.', follow_up_date: '2027-01-11',
    }))
  }
  for (let index = 0; index < scale.tasks; index++) {
    ids.tasks.push(await create('/api/learning/tasks', { title: `Synthetic Task ${sequence(index)}`,
      notes: 'Synthetic study task.', application_id: ids.applications[index], question_id: null }))
  }
  for (let day = 0; day < 7; day++) {
    const date = `2027-01-${11 + day}`
    ids.availability.push(await create('/api/calendar/availability', { title: `Synthetic window ${day}`,
      starts_at: `${date}T08:00:00+08:00`, ends_at: `${date}T18:00:00+08:00`, time_zone: 'Asia/Shanghai' }))
    for (const [slot, hour] of ['09', '11', '14', '16'].entries()) {
      ids.events.push(await create('/api/calendar/events', { title: `Synthetic event ${day}-${slot}`, kind: 'COURSE',
        starts_at: `${date}T${hour}:00:00+08:00`, ends_at: `${date}T${hour}:30:00+08:00`, time_zone: 'Asia/Shanghai',
        application_id: ids.applications[day * 4 + slot], interview_id: null, deadline_at: null,
        notes: 'Synthetic fixed calendar event.' }))
    }
  }
  const snapshot = async () => {
    const full = {}
    for (const [name, path] of [['applications', '/api/applications'], ['tasks', '/api/learning/tasks']]) {
      let cursor, rows = []
      for (let page = 0; page < 3; page++) {
        const result = (await request(`${path}?limit=100${cursor ? `&cursor=${encodeURIComponent(cursor)}` : ''}`)).value
        assert.ok(Array.isArray(result.items))
        rows = rows.concat(result.items)
        cursor = result.next_cursor
        if (cursor === null) break
      }
      assert.equal(cursor, null, 'Fixture pagination did not end within its bound')
      assert.equal(rows.length, scale[name])
      assert.deepEqual(rows.map(row => row.id).sort(), [...ids[name]].sort())
      assert.ok(rows.every(row => row.version === 0 && (name === 'applications'
        ? row.company_name.startsWith('Synthetic Company ') && row.material_revision === 1
        : row.status === 'PENDING' && ids.applications.includes(row.application_id) && row.completion_count === 0)))
      full[name] = rows
    }
    const calendar = (await request(READ_APIS.calendar)).value
    assert.equal(calendar.settings.time_zone, 'Asia/Shanghai')
    assert.equal(calendar.settings.time_zone_confirmed, true)
    for (const name of ['events', 'availability']) {
      assert.equal(calendar[name].length, scale[name])
      assert.deepEqual(calendar[name].map(row => row.id).sort(), [...ids[name]].sort())
      assert.ok(calendar[name].every(row => row.status === 'SCHEDULED' && row.version === 0))
    }
    full.calendar = calendar
    return digest(JSON.stringify(full))
  }
  const before = await snapshot()
  const responses = {}
  for (const [name, path] of Object.entries(READ_APIS)) {
    const response = await request(path)
    if (name !== 'calendar') {
      assert.equal(response.value.items.length, 50)
      assert.equal(typeof response.value.next_cursor, 'string')
      assert.ok(response.value.items.every(row => ids[name].includes(row.id)))
    }
    responses[name] = response.hash
  }
  return { cookie, ids, responses, before, snapshot }
}

async function main(args) {
  const config = options(args)
  assert.equal(platform(), 'darwin', 'This local resource profile is reviewed for macOS')
  assert.equal(git(['status', '--porcelain', '--untracked-files=all']), '', 'Freeze and review the sources before running')
  const source = git(['rev-parse', 'HEAD'])
  const buildSource = config['--build-source']
  assert.equal(git(['diff', '--name-only', buildSource, source, '--', 'server/src/main', 'server/pom.xml']), '',
    'The supplied build source differs from current production code')
  const output = resolve(root, config['--out'])
  assert.ok(output.startsWith(join(root, '.cache/')) && !output.includes(','), 'Use a fresh output directory under this workspace .cache')
  const jar = await realpath(resolve(root, config['--jar']))
  assert.ok(jar.startsWith(root) && jar.endsWith('.jar'), 'Use an existing JAR in this workspace')
  assert.equal(digest(await readFile(jar)), config['--jar-sha256'], 'Existing JAR digest mismatch')
  const javaHome = await realpath(process.env.JAVA_HOME ?? '/Library/Java/JavaVirtualMachines/jdk-25.jdk/Contents/Home')
  const repository = join(root, '.cache/m2')
  await stat(join(repository, 'com/mysql/mysql-connector-j/9.7.0/mysql-connector-j-9.7.0.jar'))
  await mkdir(output, { mode: 0o700 })
  for (const name of ['project/server', 'control/evals', 'home', 'tmp']) await mkdir(join(output, name), { recursive: true, mode: 0o700 })
  const files = []
  for (const path of expectedPaths) {
    const content = await readFile(join(root, path))
    files.push({ path, sha256: digest(content) })
    await copyFile(join(root, path), join(output, 'control', path))
  }
  const production = []
  for (const path of git(['ls-files', 'server/src/main', 'server/pom.xml']).split('\n')) {
    production.push({ path, sha256: digest(await readFile(join(root, path))) })
  }
  await save(join(output, 'sources.json'), { source, build_source: buildSource, helpers: files, production,
    jar: { path: relative(root, jar), sha256: config['--jar-sha256'], bytes: (await stat(jar)).size } })
  const runId = randomUUID()
  const env = { HOME: join(output, 'home'), JAVA_HOME: javaHome, PATH: `${javaHome}/bin:/usr/local/bin:/usr/bin:/bin`,
    TMPDIR: join(output, 'tmp'), LANG: 'C', LC_ALL: 'C', TZ: 'UTC' }
  const infrastructure = { docker: '/usr/local/bin/docker', docker_config: join(homedir(), '.docker'), docker_context: 'desktop-linux' }
  const dockerEnv = { ...env, DOCKER_CONFIG: infrastructure.docker_config }
  const shared = async () => {
    const command = ['--context', infrastructure.docker_context, 'ps', '-a', '--no-trunc', '--filter', 'name=offerflow-',
      '--format', '{{.ID}}']
    const ids = (await exec(infrastructure.docker, command, { env: dockerEnv, timeout: 10000 })).stdout.trim().split('\n').filter(Boolean)
    if (!ids.length) return []
    const format = '{"id":{{json .Id}},"image":{{json .Image}},"state":{{json .State.Status}},'
      + '"started":{{json .State.StartedAt}},"restarts":{{json .RestartCount}}}'
    return (await exec(infrastructure.docker, ['--context', infrastructure.docker_context, 'inspect', '--format', format, ...ids],
      { env: dockerEnv, timeout: 10000 })).stdout.trim().split('\n').map(line => JSON.parse(line))
  }
  const beforeShared = await shared()
  const controller = new AbortController()
  const interrupt = () => controller.abort('experiment interrupted')
  process.once('SIGINT', interrupt); process.once('SIGTERM', interrupt)
  const deadline = setTimeout(() => controller.abort('experiment work time limit'), limits.work_deadline_ms)
  const resources = new LocalResources({ output, config: { infrastructure },
    toolchain: { env, javaHome, java: join(javaHome, 'bin/java'), repository }, runId,
    sourceDigest: digest(JSON.stringify(production)), recipe: { resources: { mysql: true, rabbit: false, storage: false } },
    signal: controller.signal })
  const machine = { platform: platform(), release: release(), arch: arch(), logical_cpus: cpus().length,
    cpu_model: cpus()[0]?.model ?? 'unknown', total_memory_bytes: totalmem(), load_average_before: loadavg(),
    node: process.version, java: (await exec(join(javaHome, 'bin/java'), ['-version'], { env, timeout: 5000 })).stderr.trim(),
    shared_host: true }
  await save(join(output, 'started.json'), { run_id: runId, source, started_at: new Date().toISOString(),
    scale, limits, machine, shared_resources_before: beforeShared, mode: 'closed-loop, no retries, HTTP/1.1 keep-alive',
    boundaries: ['fresh synthetic MySQL/API only', 'ordinary fixture login, no AUTH suite',
      'no Worker, broker, media, model, browser, proxy or external calls', 'not an 80-design/40-scene evaluation'] })
  let api, sampler, activeStage = null, failure, stopped
  const samplerStop = new AbortController(), fixtureRecords = [], resourceSamples = [], stages = []
  const raw = await open(join(output, 'requests.jsonl'), 'wx', 0o600)
  const metric = async () => {
    const at = performance.now(), stage = activeStage
    try {
      const result = await exec('/bin/ps', ['-p', String(api.pid), '-o', 'pid=,time=,rss='], { env, timeout: 2000 })
      return { at_ms: at, observed_at: new Date().toISOString(), stage,
        api: parseProcessSample(result.stdout, api.pid), load_generator: { ...process.cpuUsage(), rss_bytes: process.memoryUsage().rss } }
    } catch (error) {
      return { at_ms: at, observed_at: new Date().toISOString(), stage,
        api: null, error: `PS_METRICS_UNAVAILABLE:${error.code ?? error.name}` }
    }
  }
  try {
    const app = await resources.start()
    const port = await unusedPort(), origin = `http://127.0.0.1:${port}`, password = randomBytes(24).toString('hex')
    Object.assign(app, { OFFERFLOW_DEMO_PASSWORD: password, OFFERFLOW_LOGIN_MAX_ATTEMPTS: '10',
      OFFERFLOW_PARSING_DEMO_ENABLED: 'false', OFFERFLOW_AGENTS_DEMO_ENABLED: 'false',
      OFFERFLOW_ASSETS_ENABLED: 'false', OFFERFLOW_OPENAI_MODE: 'DISABLED', OFFERFLOW_DMXAPI_MODE: 'DISABLED',
      OFFERFLOW_DMXAPI_KEYCHAIN_READ_APPROVED: 'false' })
    api = await startApi({ java: join(javaHome, 'bin/java'), jar, port, cwd: join(output, 'project/server'), env: app, output })
    await save(join(output, 'api-process.json'), api.metadata)
    const readiness = []
    let ready = false
    for (let attempt = 0; attempt < 180; attempt++) {
      controller.signal.throwIfAborted()
      assert.ok(api.alive(), 'Owned API exited before readiness')
      const probe = await boundedRequest({ origin, path: '/api/health', signal: controller.signal, timeoutMs: 1000 })
      readiness.push({ attempt, status: probe.status, outcome: probe.outcome })
      if (probe.status === 200 && probe.outcome === 'received' && JSON.parse(probe.body).status === 'UP') {
        ready = true
        break
      }
      await delay(500, undefined, { signal: controller.signal })
    }
    await save(join(output, 'api-readiness.json'), { origin, observations: readiness })
    assert.equal(ready, true, 'API did not become ready')
    const mysql = resources.receipts[0], schema = `offerflow_eval_${resources.nonce}`
    assert.match(schema, /^offerflow_eval_[a-f0-9]{12}$/)
    const accountReadiness = await awaitSyntheticAccounts(async () => {
      const { stdout } = await resources.command(['exec', mysql.id, 'sh', '-c',
        'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec mysql --protocol=socket -uroot --batch --skip-column-names --raw -e "$1"',
        'performance-fixture-readiness', `SELECT COUNT(*) FROM ${schema}.users WHERE username IN ('demo-a','demo-b');`],
      { timeoutMs: 5000 })
      assert.match(stdout.trim(), /^[0-2]$/)
      return Number(stdout.trim())
    }, { signal: controller.signal })
    await save(join(output, 'synthetic-users-ready.json'), accountReadiness)
    const fixture = await seedAndRead(origin, password, controller.signal, fixtureRecords)
    await save(join(output, 'fixture.json'), { scale, ids: fixture.ids, response_hashes: fixture.responses,
      before_snapshot_sha256: fixture.before, synthetic_only: true, ordinary_logins: 1 })
    sampler = (async () => {
      while (!samplerStop.signal.aborted && resourceSamples.length < 720) {
        resourceSamples.push(await metric())
        try { await delay(1000, undefined, { signal: samplerStop.signal }) }
        catch (error) { if (error.name !== 'AbortError') throw error }
      }
    })()
    for (const concurrency of limits.concurrency) {
      for (const endpoint of Object.keys(READ_APIS)) {
        for (const phase of ['warmup', 'sample']) {
          controller.signal.throwIfAborted()
          activeStage = `${endpoint}-c${concurrency}-${phase}`
          const before = await metric()
          const measured = await measureStage({ origin, endpoint, cookie: fixture.cookie,
            expectedHash: fixture.responses[endpoint], concurrency, signal: controller.signal,
            durationMs: phase === 'warmup' ? limits.warmup_ms : limits.sample_ms,
            maxRequests: phase === 'warmup' ? limits.warmup_requests : limits.sample_requests, timeoutMs: limits.timeout_ms })
          await raw.write(measured.records.map(row => JSON.stringify({ stage: activeStage, phase, ...row }) + '\n').join(''))
          const after = await metric(), samples = [before, ...resourceSamples.filter(row => row.stage === activeStage), after]
          const known = samples.filter(row => row.api)
          const interval = after.at_ms - before.at_ms
          const metrics = {
            api_cpu_core_percent: before.api && after.api ? (after.api.cpu_seconds - before.api.cpu_seconds) * 100000 / interval : null,
            api_rss_observed_peak_bytes: known.length ? Math.max(...known.map(row => row.api.rss_bytes)) : null,
            api_samples: known.length, api_sample_errors: samples.length - known.length, observation_interval_ms: interval,
            load_generator_cpu_core_percent: before.load_generator && after.load_generator
              ? (after.load_generator.user + after.load_generator.system - before.load_generator.user - before.load_generator.system) / (interval * 10) : null,
          }
          resourceSamples.push(before, after)
          stages.push({ id: activeStage, phase, ...measured.summary, resources: metrics })
          await save(join(output, `${activeStage}.json`), stages.at(-1))
          if (phase === 'sample') {
            const mysql = resources.receipts[0]
            const stats = await resources.command(['stats', '--no-stream', '--format', '{{json .}}', mysql.id],
              { tolerate: true, timeoutMs: 5000 })
            await save(join(output, `${activeStage}-mysql.json`), { source: 'docker stats single post-stage observation, not a stage average or peak',
              available: stats.result.outcome === 'succeeded',
              value: stats.result.outcome === 'succeeded' ? JSON.parse(stats.stdout) : null, outcome: stats.result.outcome })
          }
        }
      }
    }
    activeStage = null
    const afterFixture = await fixture.snapshot()
    assert.equal(afterFixture, fixture.before, 'Measured GET requests changed the fixture')
    await save(join(output, 'fixture-after.json'), { snapshot_sha256: afterFixture, unchanged: true })
  } catch (error) {
    failure = { name: error.name, message: error.message }
  } finally {
    samplerStop.abort()
    const cleanupErrors = []
    try { if (sampler) await sampler } catch (error) { cleanupErrors.push({ phase: 'sampler', message: error.message }) }
    try { await raw.close() } catch (error) { cleanupErrors.push({ phase: 'raw-file', message: error.message }) }
    try { if (api) stopped = await api.stop() } catch (error) { cleanupErrors.push({ phase: 'api-stop', message: error.message }) }
    const cleanup = await resources.finish({ outcome: api && !stopped?.stopped ? 'cleanup_error' : 'succeeded' })
    await unlink(join(output, 'project/.env.app')).catch(error => { if (error.code !== 'ENOENT') throw error })
    clearTimeout(deadline)
    process.removeListener('SIGINT', interrupt); process.removeListener('SIGTERM', interrupt)
    await save(join(output, 'fixture-requests.json'), fixtureRecords)
    await writeFile(join(output, 'resource-samples.jsonl'), resourceSamples.map(row => JSON.stringify(row) + '\n').join(''),
      { flag: 'wx', mode: 0o600 })
    const helpersUnchanged = (await Promise.all(files.map(async file => digest(await readFile(join(root, file.path))) === file.sha256))).every(Boolean)
    const afterShared = await shared()
    const completed = !failure && cleanupErrors.length === 0 && stages.length === 18
      && cleanup.outcome === 'owned_resources_removed' && stopped?.stopped
      && helpersUnchanged && digest(await readFile(jar)) === config['--jar-sha256']
      && JSON.stringify(beforeShared) === JSON.stringify(afterShared) && git(['rev-parse', 'HEAD']) === source
    const result = { run_id: runId, source, build_source: buildSource, completed, failure: failure ?? null, cleanup_errors: cleanupErrors, stages,
      cleanup: cleanup.outcome, api_stopped: stopped?.stopped ?? null, helpers_unchanged: helpersUnchanged,
      shared_resources_unchanged: JSON.stringify(beforeShared) === JSON.stringify(afterShared),
      shared_resources_after: afterShared, load_average_after: loadavg(), finished_at: new Date().toISOString(),
      limitations: ['closed-loop admission has coordinated omission; no open-loop arrival distribution',
        'nearest-rank latency includes non-successes; timeout latency is censored at the client deadline',
        'one shared host, one run, fixed order, hot small fixture, one session; no confidence intervals or SLA conclusion',
        'full-response client latency excludes validation/hash work, but closed-loop throughput includes that work',
        'API CPU is cumulative ps time delta in one-core units; RSS is sampled, not an exact peak',
        'MySQL docker stats are separate post-stage observations; no per-stage MySQL average or peak is inferred',
        'resource sampling and load generation share the host; no browser, TLS/proxy, writes, Worker or real-model performance'] }
    await save(join(output, 'result.json'), result)
    console.log(JSON.stringify({ completed, run_id: runId, output: relative(root, output),
      failure: result.failure, cleanup: result.cleanup, measured_stages: stages.filter(row => row.phase === 'sample').length }))
    assert.equal(completed, true, 'Experiment or ownership cleanup incomplete; retain raw evidence')
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main(process.argv.slice(2)).catch(error => { console.error(error.message); process.exitCode = 1 })
}
