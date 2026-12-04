import { createHash } from 'node:crypto'
import { spawn, execFile } from 'node:child_process'
import { access, mkdir, open, readFile, realpath, stat, unlink, writeFile } from 'node:fs/promises'
import { createServer } from 'node:net'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { promisify } from 'node:util'
import { setTimeout as delay } from 'node:timers/promises'

const exec = promisify(execFile)
const root = await realpath(fileURLToPath(new URL('../', import.meta.url)))
const workspace = createHash('sha256').update(root).digest('hex').slice(0, 12)
const project = `offerflow-${workspace}`
const container = `${project}-mysql-1`
const image = 'mysql:8.4@sha256:a81d043930e51745522bd5c430961cf8286f0a23f0a9a2a6e0108f7ea71b0902'
const runtimeDir = join(root, '.cache/local')
const runtimePath = join(runtimeDir, 'runtime.json')
const dockerPrefix = ['--context', 'desktop-linux']

export function parseConfig(text) {
  const result = {}
  for (const raw of text.split(/\r?\n/)) {
    const line = raw.trim()
    if (!line || line.startsWith('#')) continue
    const equal = line.indexOf('=')
    if (equal < 1) throw new Error('Invalid local configuration line. Values are never evaluated as shell code.')
    const key = line.slice(0, equal)
    if (!/^[A-Z][A-Z0-9_]*$/.test(key) || Object.hasOwn(result, key)) throw new Error('Invalid or duplicate local configuration key.')
    result[key] = key === 'OFFERFLOW_DMXAPI_API_KEY' ? raw.slice(raw.indexOf('=') + 1) : line.slice(equal + 1)
  }
  return result
}

export function dmxEnvironmentKey(config) {
  if (config.OFFERFLOW_DMXAPI_CREDENTIAL_SOURCE !== 'ENV') throw new Error('DMX credential source must explicitly be ENV; no fallback was attempted.')
  const key = config.OFFERFLOW_DMXAPI_API_KEY
  if (typeof key !== 'string' || !/^[A-Za-z0-9._~+/=-]{8,4096}$/.test(key)) {
    throw new Error('DMX environment API key is missing or invalid; no value was printed or request sent.')
  }
  return key
}

export function withoutDmxEnvironment(environment) {
  return Object.fromEntries(Object.entries(environment).filter(([key]) =>
    !key.startsWith('OFFERFLOW_DMXAPI_') && !(key.startsWith('VITE_') && /DMX/i.test(key))))
}

export function backendEnvironment(environment, app) {
  const source = app.OFFERFLOW_DMXAPI_CREDENTIAL_SOURCE ?? 'KEYCHAIN'
  if (!['KEYCHAIN', 'ENV'].includes(source)) throw new Error('DMX credential source must be KEYCHAIN or ENV.')
  const result = { ...withoutDmxEnvironment(environment), ...app, OFFERFLOW_DMXAPI_CREDENTIAL_SOURCE: source }
  if (app.OFFERFLOW_DMXAPI_MODE === 'EXTERNAL' && source === 'ENV') dmxEnvironmentKey(result)
  else delete result.OFFERFLOW_DMXAPI_API_KEY
  return result
}

export function checkedPort(value, fallback) {
  const raw = value ?? String(fallback)
  if (!/^\d+$/.test(raw)) throw new Error('Ports must be decimal integers.')
  const port = Number(raw)
  if (port < 1024 || port > 65535 || [33067, 8080, 4173].includes(port)) {
    throw new Error('Use an unprivileged port other than the existing demo ports 33067/8080/4173.')
  }
  return port
}

export function requireJava25(output) {
  const version = /^(?:openjdk|java) version "(\d+)(?:[.+-][^"]*)?"/m.exec(output)
  if (version?.[1] !== '25') {
    throw new Error('Java 25 is required. Set JAVA_HOME to an installed JDK 25 or put its java on PATH. No download was attempted.')
  }
}

async function checkJava(java) {
  let version
  try { version = await exec(java, ['-version'], { cwd: root, timeout: 5000, maxBuffer: 64 * 1024 }) }
  catch (error) {
    throw new Error('Cannot run the Java 25 version check. Select an installed JDK 25 with JAVA_HOME or PATH; no service was started or downloaded.', { cause: error })
  }
  requireJava25(`${version.stdout}\n${version.stderr}`)
}

async function privateConfig(name) {
  const path = join(root, name)
  if (await realpath(path) !== path) throw new Error(`${name} must belong to this workspace, not be a link to shared configuration.`)
  const info = await stat(path)
  if (!info.isFile() || (info.mode & 0o777) !== 0o600) throw new Error(`${name} must be a regular private file (chmod 600); no values were printed.`)
  return parseConfig(await readFile(path, 'utf8'))
}

export async function recoveryEnvironment() {
  try {
    const config = await privateConfig('.env.recovery')
    const schema = config.OFFERFLOW_RECOVERY_JOURNAL_SCHEMA
    if (!/^[a-z][a-z0-9_]{0,63}$/.test(schema ?? '')) throw new Error('Invalid managed recovery journal setting.')
    return { OFFERFLOW_RECOVERY_JOURNAL_SCHEMA: schema }
  } catch (error) {
    if (error.code === 'ENOENT') return {}
    throw error
  }
}

async function config() {
  const env = await privateConfig('.env')
  const app = await privateConfig('.env.app')
  try { Object.assign(app, await privateConfig('.env.assets')) }
  catch (error) { if (error.code !== 'ENOENT') throw error }
  Object.assign(app, await recoveryEnvironment())
  if (!env.MYSQL_PASSWORD || !env.MYSQL_ROOT_PASSWORD) throw new Error('Missing local database credentials. Run init-local only if both private files are absent.')
  const db = checkedPort(env.OFFERFLOW_DB_PORT, 33077)
  const api = checkedPort(env.OFFERFLOW_API_PORT, 8087)
  const web = checkedPort(env.OFFERFLOW_WEB_PORT, 4187)
  if (new Set([db, api, web]).size !== 3) throw new Error('Database, API and web ports must be different.')
  return { db, api, web, app, env: { ...withoutDmxEnvironment({ ...process.env, ...env }), OFFERFLOW_DB_PORT: String(db), OFFERFLOW_WORKSPACE_ID: workspace } }
}

async function docker(args, options = {}) {
  return exec('docker', [...dockerPrefix, ...args], { cwd: root, timeout: 15_000, maxBuffer: 1024 * 1024, ...options })
}

async function inspectOwned(kind, name, options = {}) {
  const listArgs = kind === 'container' ? ['container', 'ls', '-a', '--format', '{{.Names}}'] : ['volume', 'ls', '--format', '{{.Name}}']
  const { stdout: names } = await docker(listArgs, options)
  if (!names.trim().split('\n').includes(name)) return null
  const { stdout } = await docker([kind, 'inspect', name, '--format', '{{json .}}'], options)
  const info = JSON.parse(stdout)
  const labels = kind === 'container' ? info.Config.Labels : info.Labels
  if (labels?.['dev.offerflow.workspace'] !== workspace || labels?.['com.docker.compose.project'] !== project) {
    throw new Error(`Refusing to manage ${name}: ownership labels do not match this workspace.`)
  }
  return info
}

export async function assertPortFree(port) {
  await new Promise((resolvePromise, reject) => {
    const server = createServer()
    server.once('error', () => reject(new Error(`127.0.0.1:${port} is occupied; no existing process was stopped.`)))
    server.listen(port, '127.0.0.1', () => server.close((error) => error ? reject(error) : resolvePromise()))
  })
}

async function database(settings, signal) {
  await docker(['info', '--format', '{{.ServerVersion}}'], { signal })
  try { await docker(['image', 'inspect', image, '--format', '{{.Id}}'], { signal }) }
  catch (error) {
    if (error.name === 'AbortError') throw error
    throw new Error('Cannot confirm the pinned local MySQL image. Check Docker and local image availability; no pull was attempted.', { cause: error })
  }
  const existing = await inspectOwned('container', container, { signal })
  await inspectOwned('volume', `${project}_mysql-data`, { signal })
  if (!existing?.State.Running) await assertPortFree(settings.db)
  const compose = ['compose', '--project-name', project, '--file', join(root, 'compose.yaml'), '--env-file', join(root, '.env')]
  await docker([...compose, 'config', '--quiet'], { env: settings.env, signal })
  await docker([...compose, 'up', '-d', '--wait', '--wait-timeout', '180', '--pull', 'never'], { env: settings.env, signal, timeout: 190_000 })
  const ready = await inspectOwned('container', container, { signal })
  const binding = ready?.NetworkSettings.Ports['3306/tcp']
  if (ready?.State.Health?.Status !== 'healthy' || binding?.length !== 1 || binding[0].HostIp !== '127.0.0.1' || binding[0].HostPort !== String(settings.db)) {
    throw new Error('Owned database did not become healthy on the expected loopback port.')
  }
  console.log(`Database ready: ${container} at 127.0.0.1:${settings.db}; data preserved.`)
}

async function testDatabase() {
  const owned = await inspectOwned('container', container)
  if (!owned?.State.Running) throw new Error('Start this workspace database with "node scripts/local.mjs database" first.')
  await new Promise((resolvePromise, reject) => {
    const child = spawn('docker', [...dockerPrefix, 'exec', '-i', container, 'sh', '-c',
      'MYSQL_PWD="$MYSQL_ROOT_PASSWORD" mysql --protocol=socket -uroot --batch'], { stdio: ['pipe', 'ignore', 'pipe'] })
    const timer = setTimeout(() => child.kill('SIGTERM'), 15_000)
    let errors = ''
    child.stderr.on('data', (chunk) => { errors += chunk.toString() })
    child.once('error', (error) => { clearTimeout(timer); reject(error) })
    child.once('exit', (code) => {
      clearTimeout(timer)
      if (code === 0) resolvePromise()
      else reject(new Error(`Isolated test database preparation failed (exit ${code}); database was not cleared. ${errors.replace(/password[^\n]*/gi, '[redacted]')}`))
    })
    child.stdin.end("CREATE DATABASE IF NOT EXISTS offerflow_test CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;\nGRANT ALL PRIVILEGES ON offerflow_test.* TO 'offerflow'@'%';\nGRANT ALL PRIVILEGES ON `offerflow_upgrade_%`.* TO 'offerflow'@'%';\n")
  })
  console.log('Prepared offerflow_test and permission for uniquely named offerflow_upgrade_* schemas in the owned container only. No data deleted.')
}

async function processInfo(pid) {
  if (!Number.isSafeInteger(pid) || pid < 1) throw new Error('Invalid recorded PID; refusing process management.')
  try {
    const { stdout } = await exec('ps', ['-p', String(pid), '-o', 'lstart=', '-o', 'command='], { timeout: 3000 })
    return stdout.trim() || null
  } catch (error) {
    if (error.code === 1) return null
    throw error
  }
}

async function readRuntime() {
  let state
  try { state = JSON.parse(await readFile(runtimePath, 'utf8')) }
  catch (error) { if (error.code === 'ENOENT') return null; throw error }
  if (state.workspace !== workspace || state.root !== root) throw new Error('Runtime record belongs to another workspace; refusing to manage it.')
  return state
}

async function probe(url, signal) {
  try {
    const response = await fetch(url, { signal: signal ? AbortSignal.any([signal, AbortSignal.timeout(8000)]) : AbortSignal.timeout(8000), cache: 'no-store' })
    if (!response.ok) return `HTTP ${response.status}`
    const data = await response.json()
    return data?.status === 'UP' ? 'UP' : 'not ready'
  } catch (error) {
    if (error instanceof TypeError || error instanceof SyntaxError || error.name === 'TimeoutError') return 'unreachable or invalid response'
    throw error
  }
}

async function waitHealth(url, child, signal) {
  const deadline = Date.now() + 90_000
  let last = ''
  while (Date.now() < deadline) {
    signal.throwIfAborted()
    if (child.exitCode !== null || child.signalCode !== null) throw new Error('Owned service exited before readiness. Inspect .cache/local logs.')
    last = await probe(url, signal)
    if (last === 'UP') return
    await delay(1000, undefined, { signal })
  }
  throw new Error(`Readiness timed out for ${url}: ${last}. Inspect .cache/local logs.`)
}

async function stopDatabase() {
  const owned = await inspectOwned('container', container)
  if (owned?.State.Running) await docker(['stop', '--time', '20', owned.Id], { timeout: 30_000 })
}

async function start(settings) {
  const backend = backendEnvironment(process.env, settings.app)
  const old = await readRuntime()
  if (old) {
    if (await processInfo(old.pid)) throw new Error('A manager PID is already recorded. Use status/stop; no process was replaced.')
    throw new Error('A stale runtime record remains. Use stop to check owned child processes before starting again.')
  }
  const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin/java') : 'java'
  await checkJava(java)
  const jar = join(root, 'server/target/offerflow-server-0.1.0-SNAPSHOT.jar')
  const vite = join(root, 'web/node_modules/vite/bin/vite.js')
  for (const file of [jar, vite, join(root, 'web/dist/index.html')]) {
    try { await access(file) }
    catch (error) { throw new Error(`Missing ${file}. Build with existing offline dependencies after review; this entry point never downloads or builds implicitly.`, { cause: error }) }
  }
  if (settings.app.OFFERFLOW_RECOVERY_JOURNAL_SCHEMA) {
    const jarTool = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin/jar') : 'jar'
    const contents = await exec(jarTool, ['--list', '--file', jar], { timeout: 10_000, maxBuffer: 1024 * 1024 })
    if (!contents.stdout.split('\n').includes('BOOT-INF/classes/dev/offerflow/recovery/RecoveryJournal.class')) {
      throw new Error('The configured managed database cannot be started with a pre-recovery JAR. Keep the matching guarded runtime.')
    }
  }
  await assertPortFree(settings.api)
  await assertPortFree(settings.web)
  await mkdir(runtimeDir, { recursive: true })
  const state = { workspace, root, pid: process.pid, fingerprint: await processInfo(process.pid), children: [], api: settings.api, web: settings.web, db: settings.db }
  await writeFile(runtimePath, JSON.stringify(state), { flag: 'wx', mode: 0o600 })
  const children = []
  const startup = new AbortController()
  let databaseTask
  let stopping = false
  let ownsDatabase = false
  let stopped
  const finished = new Promise((resolvePromise) => { stopped = resolvePromise })
  async function cleanup() {
    if (stopping) return finished
    stopping = true
    startup.abort()
    const running = (child) => child.pid && child.exitCode === null && child.signalCode === null
    try {
      // The startup caller reports failures; settle its command before inspecting newly created containers.
      if (databaseTask) await Promise.allSettled([databaseTask])
      for (const child of children) if (running(child)) child.kill('SIGTERM')
      for (let count = 0; count < 100 && children.some(running); count++) await delay(100)
      for (const child of children) if (running(child)) child.kill('SIGKILL')
      for (let count = 0; count < 50 && children.some(running); count++) await delay(100)
      if (children.some(running)) throw new Error('An owned process is still running; its runtime record was retained.')
      if (ownsDatabase) await stopDatabase()
      await unlink(runtimePath)
    } finally { stopped() }
  }
  for (const signal of ['SIGINT', 'SIGTERM']) process.once(signal, () => {
    void cleanup().catch((error) => { console.error(error.message); process.exitCode = 1 })
  })
  async function launch(command, args, cwd, logName, env) {
    const log = await open(join(runtimeDir, logName), 'a', 0o600)
    try {
      startup.signal.throwIfAborted()
      const child = spawn(command, args, { cwd, env, stdio: ['ignore', log.fd, log.fd] })
      children.push(child)
      child.once('exit', (code) => {
        if (!stopping) {
          console.error(`${logName}: service stopped unexpectedly (${code}); stopping only this workspace.`)
          process.exitCode = 1
          void cleanup().catch((error) => console.error(error.message))
        }
      })
      await new Promise((resolvePromise, reject) => { child.once('spawn', resolvePromise); child.once('error', reject) })
      const fingerprint = await processInfo(child.pid)
      startup.signal.throwIfAborted()
      if (!fingerprint) throw new Error(`${logName}: service exited during startup.`)
      state.children.push({ pid: child.pid, fingerprint })
      await writeFile(runtimePath, JSON.stringify(state), { mode: 0o600, flag: 'r+' })
      return child
    } finally { await log.close() }
  }
  try {
    const existing = await inspectOwned('container', container, { signal: startup.signal })
    startup.signal.throwIfAborted()
    ownsDatabase = !existing?.State.Running
    databaseTask = database(settings, startup.signal)
    await databaseTask
    startup.signal.throwIfAborted()
    const dbUrl = `jdbc:mysql://127.0.0.1:${settings.db}/offerflow?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&sslMode=DISABLED&allowPublicKeyRetrieval=true`
    const api = await launch(java, [`-Dofferflow.workspace=${workspace}`, '-jar', jar, '--spring.profiles.active=local', `--server.port=${settings.api}`],
      join(root, 'server'), 'api.log', { ...backend, OFFERFLOW_DB_URL: dbUrl })
    await waitHealth(`http://127.0.0.1:${settings.api}/api/health`, api, startup.signal)
    const web = await launch(process.execPath, [vite, 'preview', '--host', '127.0.0.1', '--port', String(settings.web), '--strictPort'],
      join(root, 'web'), 'web.log', { ...withoutDmxEnvironment(process.env), BACKEND_URL: `http://127.0.0.1:${settings.api}` })
    await waitHealth(`http://127.0.0.1:${settings.web}/api/health`, web, startup.signal)
    startup.signal.throwIfAborted()
    console.log(`OfferFlow ready: http://127.0.0.1:${settings.web}/ (API ${settings.api}). Manager stays in the foreground; Ctrl+C or local.mjs stop preserves database data.`)
    await finished
  } catch (error) {
    if (!(startup.signal.aborted && error.name === 'AbortError')) throw error
  } finally { await cleanup() }
}

async function stop() {
  const state = await readRuntime()
  if (state) {
    const actual = await processInfo(state.pid)
    if (actual) {
      if (actual !== state.fingerprint) throw new Error('Recorded manager PID has been reused; no process was stopped.')
      process.kill(state.pid, 'SIGTERM')
      for (let count = 0; count < 300 && await processInfo(state.pid); count++) await delay(100)
      if (await processInfo(state.pid)) throw new Error('Manager did not stop within 30 seconds; no unrelated process was killed.')
    } else {
      for (const child of state.children) {
        const actualChild = await processInfo(child.pid)
        if (!actualChild) continue
        if (actualChild !== child.fingerprint) throw new Error('Recorded child PID has been reused; no process was stopped.')
        process.kill(child.pid, 'SIGTERM')
        for (let count = 0; count < 100 && await processInfo(child.pid); count++) await delay(100)
        if (await processInfo(child.pid)) throw new Error('Owned child did not stop; refusing to discard its runtime record.')
      }
      await unlink(runtimePath)
    }
  }
  await stopDatabase()
  console.log('Owned services stopped. Database volume and other projects were not removed.')
}

export function databaseStatus(state) {
  if (!state?.Running) return 'not running'
  return state.Health?.Status ?? 'health unavailable'
}

async function status(settings) {
  const state = await readRuntime()
  const alive = state && await processInfo(state.pid) === state.fingerprint
  console.log(`Workspace project: ${project}; manager: ${alive ? 'running' : 'not running'}`)
  const db = await inspectOwned('container', container)
  const dbStatus = databaseStatus(db?.State)
  const api = await probe(`http://127.0.0.1:${settings.api}/api/health`)
  const web = await probe(`http://127.0.0.1:${settings.web}/api/health`)
  console.log(`Database: ${dbStatus}; API: ${api}; web proxy: ${web}`)
  if (!alive || dbStatus !== 'healthy' || api !== 'UP' || web !== 'UP') process.exitCode = 1
}

async function main() {
  const command = process.argv[2]
  if (command === 'stop') { await stop(); return }
  if (!['start', 'status', 'database', 'test-database'].includes(command)) {
    throw new Error('Usage: node scripts/local.mjs start|status|stop|database|test-database. No implicit downloads, builds or database deletion.')
  }
  const settings = await config()
  if (command === 'database') await database(settings)
  else if (command === 'test-database') await testDatabase()
  else if (command === 'status') await status(settings)
  else await start(settings)
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main().catch((error) => {
    console.error(`OfferFlow local: ${error.message}`)
    process.exitCode = 1
  })
}
