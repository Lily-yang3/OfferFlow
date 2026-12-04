import { createHash, randomBytes } from 'node:crypto'
import { execFile, spawn } from 'node:child_process'
import { readFile, realpath, stat, writeFile } from 'node:fs/promises'
import { join, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { promisify } from 'node:util'
import { assertPortFree, backendEnvironment, checkedPort, parseConfig, requireJava25, recoveryEnvironment, withoutDmxEnvironment } from './local.mjs'

const exec = promisify(execFile)
const root = await realpath(fileURLToPath(new URL('../', import.meta.url)))
const workspace = createHash('sha256').update(root).digest('hex').slice(0, 12)
const project = `offerflow-${workspace}-jobs`
const container = `${project}-rabbitmq-1`
const image = 'rabbitmq@sha256:50df801ac16185a0610c69959ca5f311b391eea6f04a65214f56f585cb1d4515'
const docker = (args, options = {}) => exec('docker', ['--context', 'desktop-linux', ...args],
  { cwd: root, timeout: 15_000, maxBuffer: 1024 * 1024, ...options })

async function privateConfig(name) {
  const path = join(root, name)
  const info = await stat(path)
  if (await realpath(path) !== path || !info.isFile() || (info.mode & 0o077) !== 0) {
    throw new Error(`${name} must be a workspace-owned regular private file (mode 600).`)
  }
  return parseConfig(await readFile(path, 'utf8'))
}

async function owned(kind, name) {
  const list = await docker(kind === 'container'
    ? ['container', 'ls', '-a', '--format', '{{.Names}}'] : ['volume', 'ls', '--format', '{{.Name}}'])
  if (!list.stdout.trim().split('\n').includes(name)) return null
  const result = JSON.parse((await docker([kind, 'inspect', name, '--format', '{{json .}}'])).stdout)
  const labels = kind === 'container' ? result.Config.Labels : result.Labels
  if (labels?.['dev.offerflow.workspace'] !== workspace || labels?.['com.docker.compose.project'] !== project) {
    throw new Error(`Refusing ${name}: ownership does not match this workspace's jobs project.`)
  }
  return result
}

async function settings() {
  const values = await privateConfig('.env.jobs')
  if (values.OFFERFLOW_RABBIT_HOST !== '127.0.0.1' || !values.OFFERFLOW_RABBIT_USERNAME ||
      !values.OFFERFLOW_RABBIT_PASSWORD || !values.OFFERFLOW_RABBIT_VIRTUALHOST) {
    throw new Error('Local jobs require explicit loopback connection details in .env.jobs. No credentials were printed.')
  }
  const port = checkedPort(values.OFFERFLOW_RABBIT_PORT, 56777)
  return { port, env: { ...withoutDmxEnvironment({ ...process.env, ...values }), OFFERFLOW_RABBIT_PORT: String(port),
    OFFERFLOW_JOBS_PROJECT: project, OFFERFLOW_WORKSPACE_ID: workspace } }
}

function healthy(info, port) {
  const bindings = info?.NetworkSettings.Ports['5672/tcp']
  return info?.State.Running && info.State.Health?.Status === 'healthy' && bindings?.length === 1 &&
    bindings[0].HostIp === '127.0.0.1' && bindings[0].HostPort === String(port)
}

async function main(command) {
  if (command === 'init') {
    await writeFile(join(root, '.env.jobs'),
      `OFFERFLOW_RABBIT_HOST=127.0.0.1\nOFFERFLOW_RABBIT_PORT=56777\nOFFERFLOW_RABBIT_USERNAME=offerflow_jobs\n` +
      `OFFERFLOW_RABBIT_PASSWORD=${randomBytes(32).toString('hex')}\nOFFERFLOW_RABBIT_VIRTUALHOST=offerflow_jobs\n`,
      { flag: 'wx', mode: 0o600 })
    console.log('Created private .env.jobs. No existing file, service, password or database was changed.')
    return
  }
  if (!['broker', 'stop-broker', 'status', 'worker'].includes(command)) {
    throw new Error('Usage: node scripts/jobs.mjs init|broker|stop-broker|status|worker')
  }
  const config = await settings()
  const current = await owned('container', container)
  if (command === 'status') {
    console.log(JSON.stringify({ container, state: current?.State.Status ?? 'absent', ready: healthy(current, config.port) || false,
      endpoint: `127.0.0.1:${config.port}`, automatic_worker_restart: false }))
    return
  }
  if (command === 'stop-broker') {
    if (current?.State.Running) await docker(['stop', '--time', '30', container], { timeout: 40_000 })
    console.log('Owned jobs broker stopped or already absent/stopped. Its data volume was not removed.')
    return
  }
  if (command === 'broker') {
    const installed = JSON.parse((await docker(['image', 'inspect', image, '--format', '{{json .}}'])).stdout)
    if (installed.Os !== 'linux' || installed.Architecture !== 'arm64' || !installed.RepoDigests.includes(image)) {
      throw new Error('The approved immutable arm64 image is not installed. No image was pulled.')
    }
    await owned('volume', `${project}_rabbitmq-data`)
    if (current?.State.Running && !healthy(current, config.port)) {
      throw new Error('Existing owned broker is not healthy on the configured port; inspect it before changing it.')
    }
    if (!current?.State.Running) await assertPortFree(config.port)
    const compose = ['compose', '--project-name', project, '--file', join(root, 'compose.jobs.yaml'),
      '--env-file', join(root, '.env.jobs')]
    await docker([...compose, 'config', '--quiet'], { env: config.env })
    await docker([...compose, 'up', '-d', '--wait', '--wait-timeout', '150', '--pull', 'never'],
      { env: config.env, timeout: 160_000 })
    if (!healthy(await owned('container', container), config.port)) throw new Error('Owned jobs broker did not become ready.')
    console.log(`Jobs broker ready at 127.0.0.1:${config.port}; no management port published, data preserved.`)
    return
  }
  if (!healthy(current, config.port)) throw new Error('Start the owned jobs broker first; no fallback transport is available.')
  const env = await privateConfig('.env')
  const app = await privateConfig('.env.app')
  try { Object.assign(app, await privateConfig('.env.assets')) }
  catch (error) { if (error.code !== 'ENOENT') throw error }
  Object.assign(app, await recoveryEnvironment())
  const backend = backendEnvironment(config.env, app)
  const dbPort = checkedPort(env.OFFERFLOW_DB_PORT, 33077)
  const database = JSON.parse((await docker(['inspect', `offerflow-${workspace}-mysql-1`, '--format',
    '{"labels":{{json .Config.Labels}},"state":{{json .State}},"ports":{{json .NetworkSettings.Ports}}}'])).stdout)
  const dbBindings = database.ports['3306/tcp']
  if (database.labels['dev.offerflow.workspace'] !== workspace ||
      database.labels['com.docker.compose.project'] !== `offerflow-${workspace}` ||
      !database.state.Running || database.state.Health?.Status !== 'healthy' || dbBindings?.length !== 1 ||
      dbBindings[0].HostIp !== '127.0.0.1' || dbBindings[0].HostPort !== String(dbPort)) {
    throw new Error('The owned application database must be healthy on its configured loopback port.')
  }
  const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin/java') : 'java'
  const version = await exec(java, ['-version'], { timeout: 5000 })
  requireJava25(version.stdout + version.stderr)
  const jar = join(root, 'server/target/offerflow-server-0.1.0-SNAPSHOT.jar')
  await stat(jar)
  const jarTool = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin/jar') : 'jar'
  const contents = await exec(jarTool, ['--list', '--file', jar], { timeout: 10_000, maxBuffer: 1024 * 1024 })
  if (!contents.stdout.split('\n').includes('BOOT-INF/classes/dev/offerflow/jobs/WorkerProcess.class')) {
    throw new Error('This JAR predates the independent worker entry. Build the current source before starting a worker.')
  }
  if (app.OFFERFLOW_RECOVERY_JOURNAL_SCHEMA &&
      !contents.stdout.split('\n').includes('BOOT-INF/classes/dev/offerflow/recovery/RecoveryJournal.class')) {
    throw new Error('A managed database cannot run a pre-recovery worker JAR.')
  }
  const child = spawn(java, ['-Dspring.main.web-application-type=none', '-jar', jar, '--worker', '--spring.profiles.active=local'], {
    cwd: join(root, 'server'), stdio: 'inherit',
    env: { ...backend, OFFERFLOW_DB_URL:
      `jdbc:mysql://127.0.0.1:${dbPort}/offerflow?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&sslMode=DISABLED&allowPublicKeyRetrieval=true` },
  })
  await superviseWorker(child)
}

export async function superviseWorker(child, signals = process) {
  const requested = new Set()
  const handlers = new Map(['SIGINT', 'SIGTERM'].map(signal => [signal, () => {
    if (child.kill(signal)) requested.add(signal)
  }]))
  for (const [signal, handler] of handlers) signals.once(signal, handler)
  try {
    await new Promise((resolve, reject) => {
      child.once('error', reject)
      child.once('exit', (code, signal) => {
        if (code === 0 || requested.has(signal) ||
            (code === 130 && requested.has('SIGINT')) || (code === 143 && requested.has('SIGTERM'))) resolve()
        else reject(new Error(`Worker exited (${code ?? signal}); no automatic restart or retry loop was started.`))
      })
    })
  } finally {
    for (const [signal, handler] of handlers) signals.off(signal, handler)
  }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main(process.argv[2]).catch((error) => { console.error(error.message); process.exitCode = 1 })
}
