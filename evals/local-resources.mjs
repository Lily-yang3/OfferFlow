import { createHash, createHmac, randomBytes } from 'node:crypto'
import { lstat, mkdir, readFile, realpath, unlink, writeFile } from 'node:fs/promises'
import { dirname, isAbsolute, join, relative } from 'node:path'
import { createServer } from 'node:net'
import { setTimeout as delay } from 'node:timers/promises'
import { isDeepStrictEqual } from 'node:util'
import { captureProcess } from './process.mjs'

// These are already installed local images, not tags to resolve or permission to pull.
export const LOCAL_IMAGES = Object.freeze({
  mysql: 'sha256:ae113cae2661960c4665a586812ae8150b2a133772a9f3ad63d1f1ae4f9e8ce7',
  rabbit: 'sha256:42ef8e4d924881c8e79e327dd9f056026046282ebcb42ab2d666b016c9c9c89e',
  storage: 'sha256:76e467ade73b068c8ff814d870c37e6e4d704c95f9b40e7edca4d0ef06d458c1',
  inspector: 'sha256:6e187db1dbfec7b5596729ee9c685fe5a64189e63eed1155977e17b58a19be3e',
})
const hash = (bytes) => createHash('sha256').update(bytes).digest('hex')
const save = (path, value) => writeFile(path, `${JSON.stringify(value, null, 2)}\n`, { flag: 'wx', mode: 0o600 })
const requireThat = (condition, message) => { if (!condition) throw new Error(message) }
const INSPECT = '{"id":{{json .Id}},"image":{{json .Image}},"labels":{{json .Config.Labels}},'
  + '"state":{{json .State}},"ports":{{json .NetworkSettings.Ports}},"mounts":{{json .Mounts}},'
  + '"host":{{json .HostConfig}}}'

export function validateInfrastructure(value) {
  requireThat(value && typeof value === 'object' && !Array.isArray(value)
    && isDeepStrictEqual(Object.keys(value).sort(), ['docker', 'docker_config', 'docker_context']),
  'Infrastructure config must contain only docker, docker_config and docker_context')
  requireThat(isAbsolute(value.docker) && isAbsolute(value.docker_config)
    && /^[a-zA-Z0-9][a-zA-Z0-9_.-]{0,80}$/.test(value.docker_context), 'Use explicit installed local Docker paths and context')
}

export function ownedContainer(value, runId, nonce, service) {
  requireThat(/^[a-f0-9]{64}$/.test(value?.id ?? ''), 'Container receipt lacks a full immutable ID')
  const labels = value.labels ?? {}
  requireThat(labels['dev.offerflow.workspace'] === nonce, 'Container workspace ownership differs')
  const media = value.image === LOCAL_IMAGES.inspector
    && (labels['dev.offerflow.eval.run'] === runId || Object.hasOwn(labels, 'dev.offerflow.inspector'))
  const substrate = labels['dev.offerflow.eval.run'] === runId
    && ['mysql', 'rabbit', 'storage'].includes(labels['dev.offerflow.eval.service'])
    && LOCAL_IMAGES[labels['dev.offerflow.eval.service']] === value.image
  requireThat(media || substrate, 'Container does not match the reviewed local image and nonce')
  if (service) requireThat(substrate && labels['dev.offerflow.eval.service'] === service, 'Container service differs')
  return value
}

export function isolatedPort(receipt, port) {
  const values = receipt.ports?.[`${port}/tcp`]
  requireThat(values?.length === 1 && values[0].HostIp === '127.0.0.1', 'A single loopback-only published port is required')
  const observed = Number(values[0].HostPort)
  requireThat(Number.isSafeInteger(observed) && observed >= 1024 && observed <= 65535
    && ![33077, 56777, 9007, 8101, 4187, 8087].includes(observed), 'Shared or invalid service port is ineligible')
  requireThat(isDeepStrictEqual(receipt.host?.PortBindings?.[`${port}/tcp`], values),
    'The published port must be explicitly fixed so container restart cannot change the endpoint')
  return observed
}

async function unusedLoopbackPort() {
  const server = createServer()
  try {
    await new Promise((resolve, reject) => {
      server.once('error', reject)
      server.listen(0, '127.0.0.1', resolve)
    })
    const port = server.address().port
    requireThat(![33077, 56777, 9007, 8101, 4187, 8087].includes(port), 'Local port allocation selected a reserved service port')
    return port
  } finally {
    if (server.listening) await new Promise((resolve, reject) => server.close((error) => error ? reject(error) : resolve()))
  }
}

export function redactedEnvironment(env) {
  return Object.fromEntries(Object.entries(env).map(([key, value]) => [key,
    /PASSWORD|SECRET|ACCESS_KEY/.test(key) ? { ephemeral_value_sha256: hash(value) } : value]))
}

async function bucketRequest(endpoint, bucket, access, secret, method) {
  const timestamp = new Date().toISOString().replaceAll(/[-:]|\.\d{3}/g, '')
  const date = timestamp.slice(0, 8)
  const scope = `${date}/us-east-1/s3/aws4_request`
  const url = new URL(`${endpoint}/${bucket}`)
  requireThat(url.hostname === '127.0.0.1' && url.protocol === 'http:', 'S3 setup is loopback-only')
  const payload = hash('')
  const headers = `host:${url.host}\nx-amz-content-sha256:${payload}\nx-amz-date:${timestamp}\n`
  const signed = 'host;x-amz-content-sha256;x-amz-date'
  const canonical = `${method}\n/${bucket}\n\n${headers}\n${signed}\n${payload}`
  const hmac = (key, text) => createHmac('sha256', key).update(text).digest()
  const signing = hmac(hmac(hmac(hmac(`AWS4${secret}`, date), 'us-east-1'), 's3'), 'aws4_request')
  const signature = hmac(signing, `AWS4-HMAC-SHA256\n${timestamp}\n${scope}\n${hash(canonical)}`).toString('hex')
  const response = await fetch(url, {
    method, redirect: 'error', signal: AbortSignal.timeout(3000),
    headers: {
      'x-amz-content-sha256': payload, 'x-amz-date': timestamp,
      Authorization: `AWS4-HMAC-SHA256 Credential=${access}/${scope}, SignedHeaders=${signed}, Signature=${signature}`,
    },
  })
  return { at: new Date().toISOString(), method, url: String(url), status: response.status, body: await response.text() }
}

export class LocalResources {
  constructor({ output, config, toolchain, runId, sourceDigest, recipe, signal }) {
    this.output = output
    this.config = config.infrastructure
    validateInfrastructure(this.config)
    this.tools = toolchain
    this.runId = runId
    this.nonce = runId.replaceAll('-', '').slice(0, 12)
    this.sourceDigest = sourceDigest
    this.recipe = recipe
    this.signal = signal
    this.name = `offerflow-eval-${this.nonce}`
    this.network = `${this.name}-network`
    this.receipts = []
    this.volumes = []
    this.counter = 0
    this.uncertainProcess = false
    this.env = { ...toolchain.env, DOCKER_CONFIG: this.config.docker_config,
      PATH: `${join(toolchain.javaHome, 'bin')}:${dirname(this.config.docker)}:/usr/local/bin:/usr/bin:/bin` }
  }

  async command(args, { tolerate = false, cleanup = false, timeoutMs = 30000 } = {}) {
    const prefix = join(this.output, 'resources', String(++this.counter).padStart(4, '0'))
    requireThat(this.endpoint || (args[0] === 'context' && args[1] === 'inspect'),
      'Resolve the reviewed local endpoint before issuing any daemon command')
    const target = this.endpoint ? ['--host', this.endpoint] : ['--context', this.config.docker_context]
    const command = { executable: this.config.docker, args: [...target, ...args] }
    await save(`${prefix}.command.json`, command)
    const result = await captureProcess({
      ...command, cwd: this.output, env: this.env, timeoutMs,
      stdout: `${prefix}.stdout`, stderr: `${prefix}.stderr`, signal: cleanup ? undefined : this.signal,
    })
    await save(`${prefix}.execution.json`, result)
    if (result.outcome === 'cleanup_error') this.uncertainProcess = true
    const stdout = await readFile(`${prefix}.stdout`, 'utf8')
    if (!tolerate) requireThat(result.outcome === 'succeeded', `Local Docker command ${this.counter} failed: ${result.outcome}; see raw resource evidence`)
    return { result, stdout }
  }

  labels(service) {
    return ['--label', `dev.offerflow.eval.run=${this.runId}`,
      '--label', `dev.offerflow.workspace=${this.nonce}`,
      '--label', `dev.offerflow.eval.service=${service}`]
  }

  async imageInputs() {
    const contexts = JSON.parse((await this.command(['context', 'inspect', this.config.docker_context], { cleanup: true })).stdout)
    const context = contexts.length === 1 ? contexts[0] : null
    requireThat(context?.Name === this.config.docker_context && context?.Endpoints?.docker?.Host?.startsWith('unix:///'),
      'Only the named existing local Unix-socket Docker context is eligible')
    requireThat(!this.endpoint || context.Endpoints.docker.Host === this.endpoint, 'Configured Docker endpoint changed during this run')
    this.endpoint ??= context.Endpoints.docker.Host
    const daemon = JSON.parse((await this.command(['info', '--format', '{{json .ID}}'], { cleanup: true })).stdout)
    requireThat(typeof daemon === 'string' && daemon.length > 0, 'Docker must report its actual daemon identity')
    const result = { context: { name: context.Name, endpoint: context.Endpoints.docker.Host }, daemon_id: daemon }
    for (const service of ['mysql', ...(this.recipe.resources.rabbit ? ['rabbit'] : []),
      ...(this.recipe.resources.storage ? ['storage', 'inspector'] : [])]) {
      const { stdout } = await this.command(['image', 'inspect', LOCAL_IMAGES[service],
        '--format', '{"id":{{json .Id}},"os":{{json .Os}},"architecture":{{json .Architecture}},"layers":{{json .RootFS.Layers}}}'], { cleanup: true })
      const value = JSON.parse(stdout)
      requireThat(value.id === LOCAL_IMAGES[service], `Installed ${service} image differs; no image will be pulled`)
      result[service] = value
    }
    const executable = await realpath(this.config.docker)
    result.client = { executable, sha256: hash(await readFile(executable)) }
    if (this.applicationConfig) result.application_context = await this.applicationContextInput()
    return result
  }

  async applicationContextInput() {
    const contexts = JSON.parse((await this.command(['--config', this.applicationConfig, 'context', 'inspect', this.name],
      { cleanup: true })).stdout)
    const context = contexts.length === 1 ? contexts[0] : null
    requireThat(context?.Name === this.name && context?.Endpoints?.docker?.Host === this.endpoint,
      'Application Docker context no longer matches the pinned local endpoint')
    const metadata = await realpath(context.Storage.MetadataPath)
    const store = await realpath(join(this.applicationConfig, 'contexts/meta'))
    requireThat(/^[a-f0-9]{64}$/.test(relative(store, metadata)), 'Private context metadata escaped its run directory')
    const file = join(metadata, 'meta.json')
    requireThat((await lstat(file)).isFile(), 'Private context metadata must be a regular file')
    return { context, metadata_file: relative(this.output, file), sha256: hash(await readFile(file)) }
  }

  async inspect(id, service) {
    const { stdout } = await this.command(['inspect', id, '--format', INSPECT], { cleanup: true })
    return ownedContainer(JSON.parse(stdout), this.runId, this.nonce, service)
  }

  async create(service, environment, args, dataPath, containerPort) {
    const port = await unusedLoopbackPort()
    const volume = `${this.name}-${service}-data`
    this.volumes.push(volume)
    await this.command(['volume', 'create', ...this.labels(service), volume])
    const credentials = join(this.output, 'resources', `${service}.env`)
    await writeFile(credentials, Object.entries(environment).map(([key, value]) => `${key}=${value}\n`).join(''), { flag: 'wx', mode: 0o600 })
    await save(`${credentials}.digest.json`, { sha256: hash(await readFile(credentials)), environment: redactedEnvironment(environment) })
    try {
      const { stdout } = await this.command(['run', '--detach', '--pull=never', '--name', `${this.name}-${service}`,
        ...this.labels(service), '--network', this.network,
        '--publish', `127.0.0.1:${port}:${containerPort}`,
        '--mount', `type=volume,source=${volume},target=${dataPath}`, '--env-file', credentials, ...args, LOCAL_IMAGES[service]],
      { timeoutMs: 60000 })
      const id = stdout.trim()
      requireThat(/^[a-f0-9]{64}$/.test(id), 'Creation did not return one full container ID; retain nonce ownership for reconciliation')
      const receipt = await this.inspect(id, service)
      requireThat(isolatedPort(receipt, containerPort) === port, 'Docker published an unexpected service endpoint')
      this.receipts.push(receipt)
      return receipt
    } finally { await unlink(credentials) }
  }

  async start() {
    await mkdir(join(this.output, 'resources'), { mode: 0o700 })
    const inputs = await this.imageInputs()
    this.applicationConfig = join(this.output, 'application-docker-config')
    await mkdir(this.applicationConfig, { mode: 0o700 })
    await this.command(['--config', this.applicationConfig, 'context', 'create', this.name, '--docker', `host=${this.endpoint}`])
    this.images = { ...inputs, application_context: await this.applicationContextInput() }
    await save(join(this.output, 'resource-runtime-before.json'), this.images)
    const labels = this.labels('network')
    await this.command(['network', 'create', ...labels, this.network])
    const dbPassword = randomBytes(24).toString('hex')
    const schema = `offerflow_eval_${this.nonce}`
    const observations = join(this.output, 'resources/mysql-observability.sql')
    requireThat(!observations.includes(','), 'Docker bind source contains an unsupported comma')
    await writeFile(observations, "GRANT PROCESS ON *.* TO 'offerflow'@'%';\nGRANT SELECT ON performance_schema.* TO 'offerflow'@'%';\n",
      { flag: 'wx', mode: 0o644 })
    const mysql = await this.create('mysql', {
      MYSQL_DATABASE: schema, MYSQL_USER: 'offerflow', MYSQL_PASSWORD: dbPassword,
      MYSQL_ROOT_PASSWORD: randomBytes(24).toString('hex'), TZ: 'UTC',
    }, ['--memory', '768m', '--cpus', '2',
      '--mount', `type=bind,source=${observations},target=/docker-entrypoint-initdb.d/10-eval-observability.sql,readonly`], '/var/lib/mysql', 3306)
    const dbPort = isolatedPort(mysql, 3306)
    const databaseUrl = `jdbc:mysql://127.0.0.1:${dbPort}/${schema}?useSSL=false&allowPublicKeyRetrieval=true&serverTimezone=UTC`
    const app = {
      OFFERFLOW_EVAL_RUN_ID: this.runId, OFFERFLOW_EVAL_MYSQL_PORT: String(dbPort),
      OFFERFLOW_EVAL_OUTPUT: this.output, OFFERFLOW_EVAL_DOCKER_CONTEXT: this.name, DOCKER_CONFIG: this.applicationConfig,
      OFFERFLOW_DB_URL: databaseUrl, OFFERFLOW_TEST_DB_URL: databaseUrl, OFFERFLOW_DB_USER: 'offerflow', OFFERFLOW_DB_PASSWORD: dbPassword,
      OFFERFLOW_USAGE_PROOF_DIRECTORY: join(this.output, 'usage-proofs'), OFFERFLOW_AGENT_EVIDENCE_DIR: join(this.output, 'application-evidence'),
      OFFERFLOW_AGENT_SOURCE: this.sourceDigest, OFFERFLOW_PARSING_DEMO_ENABLED: 'true', OFFERFLOW_AGENTS_DEMO_ENABLED: 'true',
      OFFERFLOW_LOGIN_MAX_ATTEMPTS: '1000',
    }
    await mkdir(app.OFFERFLOW_AGENT_EVIDENCE_DIR, { mode: 0o700 })
    await writeFile(join(this.output, 'project/.env.app'), `# Isolated run ${this.runId}; ephemeral credentials are in the process environment.\n`,
      { flag: 'wx', mode: 0o600 })
    const ready = await captureProcess({
      executable: this.tools.java, args: ['--class-path',
        join(this.tools.repository, 'com/mysql/mysql-connector-j/9.7.0/mysql-connector-j-9.7.0.jar'),
        join(this.output, 'control/evals/JdbcReady.java')],
      cwd: this.output, env: { ...this.env, ...app }, timeoutMs: 120000, signal: this.signal,
      stdout: join(this.output, 'resources/jdbc-ready.stdout'), stderr: join(this.output, 'resources/jdbc-ready.stderr'),
    })
    await save(join(this.output, 'resources/jdbc-ready.execution.json'), ready)
    if (ready.outcome === 'cleanup_error') this.uncertainProcess = true
    requireThat(ready.outcome === 'succeeded', 'Fresh MySQL authenticated readiness failed')
    if (this.recipe.resources.rabbit) {
      const password = randomBytes(24).toString('hex')
      const virtualHost = `eval-${this.nonce}`
      const rabbit = await this.create('rabbit', {
        RABBITMQ_DEFAULT_USER: 'offerflow', RABBITMQ_DEFAULT_PASS: password, RABBITMQ_DEFAULT_VHOST: virtualHost,
        RABBITMQ_SERVER_ADDITIONAL_ERL_ARGS: '+S 2:2 +A 4',
      }, ['--memory', '384m', '--cpus', '2',
        '--health-cmd', 'rabbitmq-diagnostics -q ping', '--health-interval', '2s', '--health-timeout', '5s', '--health-retries', '60'], '/var/lib/rabbitmq', 5672)
      Object.assign(app, {
        OFFERFLOW_EVAL_CONTAINER_RABBIT: rabbit.id, OFFERFLOW_RABBIT_HOST: '127.0.0.1',
        OFFERFLOW_RABBIT_PORT: String(isolatedPort(rabbit, 5672)), OFFERFLOW_RABBIT_USERNAME: 'offerflow',
        OFFERFLOW_RABBIT_PASSWORD: password, OFFERFLOW_RABBIT_VIRTUALHOST: virtualHost,
        OFFERFLOW_RABBIT_EXCHANGE: `${this.name}.jobs`, OFFERFLOW_RABBIT_QUEUE: `${this.name}.jobs`, OFFERFLOW_RABBIT_ROUTING_KEY: 'jobs',
      })
      const deadline = Date.now() + 120000
      let healthy = false
      while (Date.now() < deadline) {
        const current = await this.inspect(rabbit.id, 'rabbit')
        requireThat(current.state.Running, 'Owned RabbitMQ exited before readiness')
        if (current.state.Health?.Status === 'healthy') { healthy = true; break }
        await delay(500, undefined, { signal: this.signal })
      }
      requireThat(healthy, 'Owned RabbitMQ did not reach actual Docker health readiness')
    }
    if (this.recipe.resources.storage) {
      const access = `eval${this.nonce}`
      const secret = randomBytes(24).toString('hex')
      const storage = await this.create('storage', {
        RUSTFS_ACCESS_KEY: access, RUSTFS_SECRET_KEY: secret, RUSTFS_VOLUMES: '/data', RUSTFS_ADDRESS: ':9000',
        RUSTFS_CONSOLE_ENABLE: 'false',
      }, ['--memory', '1g', '--cpus', '2'], '/data', 9000)
      const endpoint = `http://127.0.0.1:${isolatedPort(storage, 9000)}`
      const bucket = this.name
      const observations = []
      const deadline = Date.now() + 90000
      let created = false
      try {
        while (Date.now() < deadline) {
          this.signal?.throwIfAborted()
          try {
            const receipt = await bucketRequest(endpoint, bucket, access, secret, 'PUT')
            observations.push(receipt)
            if (receipt.status === 200) { created = true; break }
            requireThat([503, 500].includes(receipt.status), `S3 bucket setup refused with HTTP ${receipt.status}`)
          } catch (error) {
            if (!(error instanceof TypeError || error.name === 'TimeoutError')) throw error
            observations.push({ at: new Date().toISOString(), error: error.message, code: error.cause?.code ?? null })
          }
          await delay(500, undefined, { signal: this.signal })
        }
        requireThat(created, 'Fresh isolated S3 bucket was not created')
        const head = await bucketRequest(endpoint, bucket, access, secret, 'HEAD')
        observations.push(head)
        requireThat(head.status === 200, 'S3 bucket HEAD did not confirm creation')
      } finally { await save(join(this.output, 'resources/s3-bucket-receipts.json'), observations) }
      Object.assign(app, {
        OFFERFLOW_EVAL_CONTAINER_STORAGE: storage.id, OFFERFLOW_ASSETS_ENABLED: 'true', OFFERFLOW_ASSETS_ENDPOINT: endpoint,
        OFFERFLOW_ASSETS_BUCKET: bucket, OFFERFLOW_ASSETS_ACCESS_KEY: access, OFFERFLOW_ASSETS_SECRET_KEY: secret,
        OFFERFLOW_ASSETS_SPOOL_DIRECTORY: join(this.output, 'spool'), OFFERFLOW_ASSETS_INSPECTOR_IMAGE: LOCAL_IMAGES.inspector,
        OFFERFLOW_ASSETS_DOCKER_CONTEXT: this.name, OFFERFLOW_ASSETS_WORKSPACE_ID: this.nonce,
      })
    }
    this.appEnv = app
    await save(join(this.output, 'resources-ready.json'), {
      run_id: this.runId, nonce: this.nonce, source_sha256: this.sourceDigest, schema, containers: this.receipts,
      network: this.network, volumes: this.volumes, environment: redactedEnvironment(app),
      boundary: 'Fresh local containers from already installed pinned images; no shared schema, service account, bucket, queue or service control.',
    })
    return { ...this.env, ...app }
  }

  async finish(execution) {
    const record = { run_id: this.runId, started_at: new Date().toISOString(), containers: [], volumes: [], network: null, errors: [] }
    try {
      requireThat(!this.uncertainProcess && execution?.outcome !== 'cleanup_error',
        'An owned host process did not conclusively terminate; retain its isolated resources')
      const afterImages = await this.imageInputs()
      await save(join(this.output, 'resource-runtime-after.json'), afterImages)
      requireThat(!this.images || isDeepStrictEqual(afterImages, this.images), 'Installed container runtime inputs changed during this run')
      const ids = (await this.command(['ps', '-aq', '--no-trunc', '--filter', `label=dev.offerflow.workspace=${this.nonce}`],
        { cleanup: true })).stdout.trim().split('\n').filter(Boolean)
      // Inspect everything before removing anything: an unexpected resource fails closed.
      const owned = []
      for (const id of ids) owned.push(await this.inspect(id))
      requireThat(this.receipts.every((receipt) => owned.some((container) => container.id === receipt.id)),
        'A created substrate is absent from the pinned daemon inventory; cleanup cannot be confirmed')
      for (const container of owned) {
        await this.command(['logs', '--timestamps', container.id], { cleanup: true })
        await this.command(['rm', '--force', container.id], { cleanup: true, timeoutMs: 60000 })
        record.containers.push({ id: container.id, image: container.image, before_removal: container.state, removed: true })
      }
      requireThat(!(await this.command(['ps', '-aq', '--no-trunc', '--filter', `label=dev.offerflow.workspace=${this.nonce}`],
        { cleanup: true })).stdout.trim(), 'An owned container remains after cleanup')
      const volumes = (await this.command(['volume', 'ls', '-q', '--filter', `label=dev.offerflow.eval.run=${this.runId}`],
        { cleanup: true })).stdout.trim().split('\n').filter(Boolean)
      for (const volume of volumes) {
        requireThat(this.volumes.includes(volume), 'Unexpected volume in the current run; retain it')
        const value = JSON.parse((await this.command(['volume', 'inspect', volume], { cleanup: true })).stdout)[0]
        requireThat(value.Labels?.['dev.offerflow.eval.run'] === this.runId, 'Volume ownership changed')
        await this.command(['volume', 'rm', volume], { cleanup: true })
        record.volumes.push({ name: volume, removed: true })
      }
      const networks = (await this.command(['network', 'ls', '--format', '{{.Name}}', '--filter', `label=dev.offerflow.eval.run=${this.runId}`],
        { cleanup: true })).stdout.trim().split('\n').filter(Boolean)
      for (const network of networks) {
        requireThat(network === this.network, 'Unexpected network in the current run; retain it')
        const value = JSON.parse((await this.command(['network', 'inspect', network], { cleanup: true })).stdout)[0]
        requireThat(value.Labels?.['dev.offerflow.eval.run'] === this.runId && Object.keys(value.Containers ?? {}).length === 0,
          'Network is no longer exclusively owned or empty')
        await this.command(['network', 'rm', network], { cleanup: true })
        record.network = { name: network, removed: true }
      }
      record.outcome = 'owned_resources_removed'
    } catch (error) {
      record.outcome = 'cleanup_unconfirmed_resources_retained'
      record.errors.push(error.message)
    }
    record.finished_at = new Date().toISOString()
    await save(join(this.output, 'resource-cleanup.json'), record)
    return record
  }
}
