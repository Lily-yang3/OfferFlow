import { createHash, randomBytes, randomUUID } from 'node:crypto'
import { execFile, spawn } from 'node:child_process'
import { closeSync, openSync, writeSync } from 'node:fs'
import { lstat, mkdir, open, readFile, realpath, rename, stat, unlink, writeFile } from 'node:fs/promises'
import { join, relative, resolve } from 'node:path'
import { fileURLToPath } from 'node:url'
import { promisify } from 'node:util'
import { checkedPort, parseConfig, requireJava25 } from './local.mjs'

const exec = promisify(execFile)
const root = await realpath(fileURLToPath(new URL('../', import.meta.url)))
const workspace = createHash('sha256').update(root).digest('hex').slice(0, 12)
const project = `offerflow-${workspace}`
const container = `${project}-mysql-1`
const dockerPrefix = ['--context', 'desktop-linux']
const sha = (bytes) => createHash('sha256').update(bytes).digest('hex')

export function identifier(value) {
  if (typeof value !== 'string' || !/^[a-z][a-z0-9_]{0,63}$/.test(value) ||
      ['mysql', 'sys', 'information_schema', 'performance_schema'].includes(value)) {
    throw new Error('A non-system lowercase database identifier is required.')
  }
  return value
}

export function databaseLocation(value) {
  if (typeof value !== 'string' || !value.startsWith('jdbc:mysql://')) throw new Error('An explicit local JDBC URL is required.')
  const url = new URL(value.slice(5))
  if (url.hostname !== '127.0.0.1' || !url.port || url.username || url.password || url.hash) throw new Error("Recovery requires this workspace's explicit loopback database port.")
  const database = identifier(url.pathname.slice(1))
  const port = checkedPort(url.port, 33077)
  const expected = { connectionTimeZone: 'UTC', forceConnectionTimeZoneToSession: 'true', sslMode: 'DISABLED', allowPublicKeyRetrieval: 'true' }
  for (const [key, val] of url.searchParams) {
    if (expected[key] !== val || url.searchParams.getAll(key).length !== 1) throw new Error('Unexpected JDBC connection option.')
  }
  if (Object.entries(expected).some(([key, val]) => url.searchParams.get(key) !== val)) throw new Error('Explicit UTC and local transport options are required.')
  return { database, port }
}

export function canonicalUuid(value) {
  if (typeof value !== 'string' || !/^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$/.test(value)) {
    throw new Error('A canonical backup or operation UUID is required.')
  }
  return value
}

export function checkBackup(manifest, current, databaseBytes, objectBytes) {
  if (manifest?.format !== 'offerflow-backup-v1' || manifest.workspace !== workspace ||
      manifest.database !== current.database || manifest.journal !== current.journal ||
      manifest.migrations_sha256 !== current.migrations ||
      manifest.database_sha256 !== sha(databaseBytes) || manifest.objects_sha256 !== sha(objectBytes)) {
    throw new Error('Backup identity, migration version or complete file digest does not match; nothing was imported.')
  }
  canonicalUuid(manifest.backup_id)
}

async function localPath(value) {
  const path = resolve(root, value)
  if (!relative(root, path) || relative(root, path).startsWith('..') || await realpath(path) !== path) {
    throw new Error('Use an existing, non-linked file inside this worktree.')
  }
  return path
}

async function privateFile(value) {
  const path = await localPath(value)
  const info = await stat(path)
  if (!info.isFile() || (info.mode & 0o077) !== 0 || info.uid !== process.getuid()) throw new Error('Recovery files must be owned regular private files (mode 600).')
  return path
}

async function privateDirectory(path) {
  await mkdir(path, { recursive: true, mode: 0o700 })
  const info = await stat(path)
  if (await realpath(path) !== path || (info.mode & 0o077) !== 0 || info.uid !== process.getuid()) throw new Error('Recovery directories must be owned, real and private (mode 700).')
}

async function config(file) {
  if (file) return { values: parseConfig(await readFile(await privateFile(file), 'utf8')), configPath: await privateFile(file), custom: true }
  const env = parseConfig(await readFile(await privateFile('.env'), 'utf8'))
  const app = parseConfig(await readFile(await privateFile('.env.app'), 'utf8'))
  for (const name of ['.env.assets', '.env.recovery']) {
    try { Object.assign(app, parseConfig(await readFile(await privateFile(name), 'utf8'))) }
    catch (error) { if (error.code !== 'ENOENT') throw error }
  }
  return { values: { ...env, ...app, OFFERFLOW_DB_USER: app.OFFERFLOW_DB_USER ?? 'offerflow',
    OFFERFLOW_DB_URL: app.OFFERFLOW_DB_URL ?? `jdbc:mysql://127.0.0.1:${checkedPort(env.OFFERFLOW_DB_PORT, 33077)}/offerflow?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&sslMode=DISABLED&allowPublicKeyRetrieval=true` },
  configPath: join(root, '.env.recovery'), custom: false }
}

async function ownedDatabase(port) {
  const { stdout } = await exec('docker', [...dockerPrefix, 'inspect', container, '--format', '{{json .}}'],
    { timeout: 10_000, maxBuffer: 1024 * 1024 })
  const info = JSON.parse(stdout)
  const binding = info.NetworkSettings.Ports['3306/tcp']
  if (info.Config.Labels['dev.offerflow.workspace'] !== workspace || info.Config.Labels['com.docker.compose.project'] !== project ||
      !info.State.Running || info.State.Health?.Status !== 'healthy' || binding?.length !== 1 ||
      binding[0].HostIp !== '127.0.0.1' || binding[0].HostPort !== String(port)) {
    throw new Error('The existing, healthy, workspace-owned MySQL container must match the configured loopback port.')
  }
  return info.Id
}

async function ownedStorage(values) {
  const endpoint = new URL(values.OFFERFLOW_ASSETS_ENDPOINT)
  const storageProject = `${project}-assets`
  const { stdout } = await exec('docker', [...dockerPrefix, 'inspect', `${storageProject}-storage-1`, '--format', '{{json .}}'],
    { timeout: 10_000, maxBuffer: 1024 * 1024 })
  const info = JSON.parse(stdout)
  const binding = info.NetworkSettings.Ports['9000/tcp']
  if (endpoint.hostname !== '127.0.0.1' || endpoint.protocol !== 'http:' || endpoint.username || endpoint.password ||
      endpoint.search || endpoint.hash || !['', '/'].includes(endpoint.pathname) ||
      info.Config.Labels['dev.offerflow.workspace'] !== workspace || info.Config.Labels['com.docker.compose.project'] !== storageProject ||
      !info.State.Running || binding?.length !== 1 || binding[0].HostIp !== '127.0.0.1' || binding[0].HostPort !== endpoint.port) {
    throw new Error('Recovery only copies originals within the existing workspace-owned loopback store.')
  }
}

async function rootSql(sql, execution) {
  return containerCommand(execution, ['mysql', '--protocol=socket', '-uroot', '--batch', '--skip-column-names', '--raw', '--connect-timeout=5'],
    { input: sql, label: 'owned management SQL', timeout: 30_000 })
}

async function rootQuiescent(database, execution) {
  const visible = await rootSql(`SELECT COUNT(*) FROM information_schema.user_privileges WHERE PRIVILEGE_TYPE='PROCESS' AND GRANTEE=CONCAT(QUOTE(SUBSTRING_INDEX(CURRENT_USER(),'@',1)),'@',QUOTE(SUBSTRING_INDEX(CURRENT_USER(),'@',-1)));\nSELECT COUNT(*) FROM information_schema.processlist WHERE db='${database}';\n`, execution)
  if (visible.trim() !== '1\n0') throw new Error("Full management visibility and zero connections are required. Stop only the target instance's API, worker and other clients first.")
}

export async function command(program, args, { input, beforeInput, env, cwd = root, label, timeout = 120_000, logPath } = {}) {
  return new Promise((resolvePromise, reject) => {
    const log = logPath ? openSync(logPath, 'wx', 0o600) : null
    const child = spawn(program, args, { cwd, env, stdio: ['pipe', 'pipe', 'pipe'] })
    const stdout = []
    let bytes = 0, failed = false, reason, escalation, terminationDeadline
    const handlers = new Map()
    const finish = (error, value) => {
      if (failed) return
      failed = true
      clearTimeout(timer)
      clearTimeout(escalation)
      clearTimeout(terminationDeadline)
      for (const [signal, handler] of handlers) process.off(signal, handler)
      if (log !== null) closeSync(log)
      if (error && logPath) error.message += ` Private diagnostics: ${relative(root, logPath)}.`
      error ? reject(error) : resolvePromise(value)
    }
    const terminate = (error, signal = 'SIGTERM') => {
      if (reason || failed) return
      reason = error
      child.kill(signal)
      escalation = setTimeout(() => {
        child.kill('SIGKILL')
        terminationDeadline = setTimeout(() => {
          const uncertain = new Error(`${label} termination could not be confirmed; its command lock must remain held.`)
          uncertain.retainLock = true
          finish(uncertain)
        }, 10_000)
      }, 10_000)
    }
    for (const signal of ['SIGINT', 'SIGTERM']) {
      const handler = () => terminate(new Error(`${label} was interrupted. Inspect recovery status before any explicit retry.`), signal)
      handlers.set(signal, handler)
      process.once(signal, handler)
    }
    const timer = setTimeout(() => terminate(new Error(`${label} exceeded its bounded command time. No service was automatically restarted.`)), timeout)
    const record = chunk => {
      if (failed) return false
      bytes += chunk.length
      if (bytes > 64 * 1024 * 1024) {
        terminate(new Error(`${label} exceeded the 64 MiB output bound; no success was recorded.`))
        return false
      }
      if (log !== null) {
        try { writeSync(log, chunk) }
        catch { terminate(new Error(`${label} could not persist its private diagnostics.`)); return false }
      }
      return true
    }
    child.stdout.on('data', chunk => { if (record(chunk)) stdout.push(chunk) })
    child.stderr.on('data', record)
    child.stdin.on('error', () => terminate(new Error(`${label} input was not completely accepted.`)))
    child.once('error', () => {
      const error = new Error(`Cannot start or control ${label}; no download or automatic retry was attempted.`)
      if (!child.pid) finish(error)
      else terminate(error)
    })
    child.once('close', async (code, signal) => {
      await inputPreparation
      if (reason) finish(reason)
      else if (code !== 0) finish(new Error(`${label} failed (${code ?? signal}). Private partial files remain; inspect recovery status before retrying.`))
      else finish(null, Buffer.concat(stdout).toString('utf8'))
    })
    const inputPreparation = (async () => {
      try {
        if (beforeInput) await beforeInput(child.stderr)
        if (!reason && !failed) child.stdin.end(input)
      } catch (error) {
        terminate(new Error(`${label} input could not be prepared or sent.`, { cause: error }))
      }
    })()
  })
}

function retainedCommand(message, cause) {
  const error = new Error(`${message} The command lock and container receipt remain; no recovery gate was opened.`, { cause })
  error.retainLock = true
  return error
}

async function noContainerReceipt(lockPath) {
  try { await lstat(`${lockPath}.container`) }
  catch (error) { if (error.code === 'ENOENT') return; throw error }
  throw retainedCommand('An unresolved container command prevents acquiring or releasing this lock.')
}

async function writeReceipt(path, receipt, flag) {
  const destination = flag === 'wx' ? path : `${path}.${receipt.nonce}.tmp`
  const handle = await open(destination, 'wx', 0o600)
  try { await handle.writeFile(JSON.stringify(receipt)); await handle.sync() }
  finally { await handle.close() }
  if (destination !== path) await rename(destination, path)
}

function containerIdentity(stderr, nonce) {
  return new Promise((resolveIdentity, reject) => {
    let text = ''
    const cleanup = () => {
      stderr.off('data', data)
      for (const event of ['end', 'close', 'error']) stderr.off(event, closed)
    }
    const closed = () => { cleanup(); reject(new Error('The container identity receipt was not completed.')) }
    const data = chunk => {
      text += chunk.toString('utf8')
      if (text.length > 2048) { closed(); return }
      const end = text.indexOf('\n')
      if (end < 0) return
      cleanup()
      const match = /^OFFERFLOW_RECOVERY_EXEC ([0-9a-f-]{36}) ([0-9]+) ([0-9a-f-]{36}) ([0-9]+)$/.exec(text.slice(0, end))
      if (!match || match[1] !== nonce || !Number.isSafeInteger(Number(match[2])) || Number(match[2]) < 2 || match[4].length > 32) {
        reject(new Error('The container identity receipt does not match the owned command.')); return
      }
      try { canonicalUuid(match[3]) }
      catch (error) { reject(error); return }
      resolveIdentity({ pid: Number(match[2]), boot: match[3], start: match[4] })
    }
    stderr.on('data', data)
    for (const event of ['end', 'close', 'error']) stderr.once(event, closed)
  })
}

async function containerReceipt(lockPath, owner, containerId) {
  const path = `${lockPath}.container`
  try { await lstat(path) }
  catch (error) { if (error.code === 'ENOENT') return null; throw error }
  const receipt = JSON.parse(await readFile(await privateFile(path), 'utf8'))
  if (receipt.format !== 'offerflow-container-command-v1' || receipt.workspace !== workspace ||
      receipt.database !== owner.database || receipt.owner_pid !== owner.pid ||
      receipt.container_id !== containerId || !/^[0-9a-f]{64}$/.test(receipt.container_id)) {
    throw new Error('The retained container command identity does not match this lock and owned container.')
  }
  canonicalUuid(receipt.nonce)
  const identity = receipt.process
  if (!identity || !Number.isSafeInteger(identity.pid) || identity.pid < 2 ||
      typeof identity.start !== 'string' || !/^[0-9]{1,32}$/.test(identity.start)) {
    throw new Error('Container execution was not identified; its lock cannot be automatically removed.')
  }
  canonicalUuid(identity.boot)
  return receipt
}

async function confirmContainerStopped(lockPath, owner, containerId) {
  const receipt = await containerReceipt(lockPath, owner, containerId)
  if (!receipt) return false
  // An unreadable stat file is an observation failure, not proof that its process exited.
  const { stdout } = await exec('docker', [...dockerPrefix, 'exec', containerId, 'sh', '-c',
    'IFS= read -r boot < /proc/sys/kernel/random/boot_id || exit 125; printf "%s\\n" "$boot"; if [ -d "/proc/$1" ]; then cat "/proc/$1/stat"; else printf "ABSENT\\n"; fi',
    'inspect-recorded-recovery-process', String(receipt.process.pid)], { timeout: 5000, maxBuffer: 8192 })
  const lines = stdout.trim().split('\n')
  if (lines.length !== 2) throw new Error('The container process observation was incomplete.')
  canonicalUuid(lines[0])
  if (lines[0] !== receipt.process.boot || lines[1] === 'ABSENT') return true
  const end = lines[1].lastIndexOf(')')
  const pid = Number(lines[1].slice(0, lines[1].indexOf(' ')))
  const fields = lines[1].slice(end + 2).split(/\s+/)
  if (end < 1 || pid !== receipt.process.pid || !/^[0-9]+$/.test(fields[19] ?? '') || !/^[A-Z]$/.test(fields[0] ?? '')) {
    throw new Error('The container process observation did not contain a complete matching identity.')
  }
  return fields[19] !== receipt.process.start || ['Z', 'X'].includes(fields[0])
}

export async function containerCommand(execution, args, options) {
  const { lockPath, database, containerId } = execution
  const owner = JSON.parse(await readFile(await privateFile(lockPath), 'utf8'))
  if (owner.workspace !== workspace || owner.database !== database || owner.pid !== process.pid || !/^[0-9a-f]{64}$/.test(containerId)) {
    throw new Error('A container command requires this process to hold the matching recovery lock.')
  }
  const nonce = randomUUID(), path = `${lockPath}.container`
  const receipt = { format: 'offerflow-container-command-v1', workspace, database, owner_pid: owner.pid,
    container_id: containerId, nonce, process: null }
  try { await writeReceipt(path, receipt, 'wx') }
  catch (error) { throw retainedCommand(`${options.label}: the pending container receipt could not be persisted.`, error) }
  let result, failure
  try {
    result = await command('docker', [...dockerPrefix, 'exec', '-i', containerId, 'sh', '-c', `
set -f
identity() {
  IFS= read -r boot < /proc/sys/kernel/random/boot_id || exit 125
  IFS= read -r info < "/proc/$$/stat" || exit 125
  set -- \${info##*) }
  shift 19 || exit 125
  printf "OFFERFLOW_RECOVERY_EXEC %s %s %s %s\\n" "$0" "$$" "$boot" "$1" >&2
}
identity
IFS= read -r activation || exit 125
[ "$activation" = "$0" ] || exit 125
MYSQL_PWD="$MYSQL_ROOT_PASSWORD" exec "$@"
`, nonce, ...args], { ...options, input: Buffer.concat([Buffer.from(`${nonce}\n`), Buffer.from(options.input ?? '')]),
      beforeInput: async stderr => {
        receipt.process = await containerIdentity(stderr, nonce)
        await writeReceipt(await privateFile(path), receipt, 'w')
      } })
  } catch (error) { failure = error }
  try {
    if (!await confirmContainerStopped(lockPath, owner, containerId)) {
      throw new Error('The recorded container process is still running or unconfirmed.')
    }
    await unlink(path)
  } catch (error) {
    throw retainedCommand(`${failure?.message ?? `${options.label} client completed.`} Container termination could not be confirmed.`, error)
  }
  if (failure) throw failure
  return result
}

async function runtime(jarValue, values, directory) {
  const java = process.env.JAVA_HOME ? join(process.env.JAVA_HOME, 'bin/java') : 'java'
  const version = await exec(java, ['-version'], { timeout: 5000 })
  requireJava25(version.stdout + version.stderr)
  const jar = await localPath(jarValue ?? 'server/target/offerflow-server-0.1.0-SNAPSHOT.jar')
  const list = (await exec('unzip', ['-Z1', jar], { timeout: 10_000, maxBuffer: 1024 * 1024 })).stdout.split('\n')
  if (!list.includes('BOOT-INF/classes/dev/offerflow/recovery/RecoveryProcess.class')) throw new Error('This JAR has no managed recovery entry. Build reviewed source separately; no artifact was replaced.')
  const migrations = []
  for (const path of list.filter(path => /^BOOT-INF\/classes\/db\/migration\/V\d+__[^/]+\.sql$/.test(path)).sort()) {
    const bytes = (await exec('unzip', ['-p', jar, path], { timeout: 5000, encoding: 'buffer', maxBuffer: 1024 * 1024 })).stdout
    migrations.push({ path, sha256: sha(bytes) })
  }
  if (!migrations.some(file => file.path.endsWith('/V16__recovery_binding.sql'))) throw new Error('A V16-aware reviewed runtime is required.')
  const journalSql = (await exec('unzip', ['-p', jar, 'BOOT-INF/classes/recovery-journal.sql'], { timeout: 5000, maxBuffer: 64 * 1024 })).stdout
  const env = { ...process.env, ...values, OFFERFLOW_DB_USER: values.OFFERFLOW_RECOVERY_ADMIN_USER,
    OFFERFLOW_DB_PASSWORD: values.OFFERFLOW_RECOVERY_ADMIN_PASSWORD, OFFERFLOW_ASSETS_SPOOL_DIRECTORY: join(directory, 'spool') }
  for (const key of Object.keys(env)) if (key.startsWith('SPRING_')) delete env[key]
  Object.assign(env, { SPRING_DATASOURCE_URL: values.OFFERFLOW_DB_URL, SPRING_DATASOURCE_USERNAME: values.OFFERFLOW_RECOVERY_ADMIN_USER,
    SPRING_DATASOURCE_PASSWORD: values.OFFERFLOW_RECOVERY_ADMIN_PASSWORD,
    OFFERFLOW_RECOVERY_EXPECTED_DATABASE: databaseLocation(values.OFFERFLOW_DB_URL).database })
  const logs = join(directory, 'logs')
  await privateDirectory(logs)
  return { migrations: sha(JSON.stringify(migrations)), jarSha: sha(await readFile(jar)), journalSql,
    invoke: async (name, ...args) => {
      const output = await command(java, ['-jar', jar, '--recovery', name, ...args],
        { cwd: join(root, 'server'), env, label: `recovery ${name}`, timeout: 300_000, logPath: join(logs, `${name}-${randomUUID()}.log`) })
      const results = output.split('\n').filter(line => line.startsWith('OFFERFLOW_RECOVERY_RESULT '))
      if (results.length !== 1) throw new Error('The recovery process did not return exactly one explicit result.')
      return JSON.parse(results[0].slice('OFFERFLOW_RECOVERY_RESULT '.length))
    } }
}

async function dump(database, execution) {
  return containerCommand(execution, ['mysqldump', '--protocol=socket', '-uroot', '--single-transaction', '--skip-lock-tables',
    '--no-tablespaces', '--set-gtid-purged=OFF', '--hex-blob', '--skip-comments', '--default-character-set=utf8mb4', database],
  { label: 'offline database snapshot', timeout: 120_000 })
}

export async function acquireLock(path, metadata) {
  await noContainerReceipt(path)
  const handle = await open(path, 'wx', 0o600)
  try { await handle.writeFile(JSON.stringify({ ...metadata, pid: process.pid })); await handle.sync() }
  finally { await handle.close() }
  return async () => { await noContainerReceipt(path); await unlink(path) }
}

async function unlock(path, database, containerId) {
  const lock = JSON.parse(await readFile(await privateFile(path), 'utf8'))
  if (lock.workspace !== workspace || lock.database !== database || !Number.isSafeInteger(lock.pid) || lock.pid < 1) throw new Error('Lock ownership is not valid.')
  try { process.kill(lock.pid, 0) }
  catch (error) {
    if (error.code !== 'ESRCH') throw error
    const receipt = await containerReceipt(path, lock, containerId)
    if (receipt) {
      if (!await confirmContainerStopped(path, lock, containerId)) {
        throw retainedCommand('The recorded container process is still running.')
      }
      await unlink(`${path}.container`)
    }
    await unlink(path)
    return
  }
  throw new Error('The recorded command process is still present; it was not stopped and its lock was not removed.')
}

async function initialize(settings, database, directory, jarValue, execution) {
  const { values, configPath } = settings
  const receiptPath = join(directory, 'provision.json')
  let receipt
  try { receipt = JSON.parse(await readFile(await privateFile(receiptPath), 'utf8')) }
  catch (error) { if (error.code !== 'ENOENT') throw error }
  if (!receipt) {
    if (values.OFFERFLOW_RECOVERY_ADMIN_USER || values.OFFERFLOW_RECOVERY_ADMIN_PASSWORD) throw new Error('Initialization will not adopt or change an existing management account.')
    const journal = identifier(values.OFFERFLOW_RECOVERY_JOURNAL_SCHEMA ?? `of_journal_${randomBytes(8).toString('hex')}`)
    if (journal === database) throw new Error('The deletion journal must be outside application SQL backups.')
    if ((await rootSql(`SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name='${journal}';`, execution)).trim() !== '0') throw new Error('The new journal schema already exists; it was not changed.')
    const managed = await rootSql(`SELECT COUNT(*) FROM information_schema.tables WHERE table_schema='${database}' AND table_name='recovery_binding';`, execution)
    if (managed.trim() === '1' && (await rootSql(`SELECT COUNT(*) FROM \`${database}\`.recovery_binding WHERE instance_id IS NOT NULL;`, execution)).trim() !== '0') {
      throw new Error('This database already has a recovery identity; missing configuration or journals cannot be replaced by initialization.')
    }
    const user = `ofrec_${randomBytes(10).toString('hex')}`
    const password = randomBytes(32).toString('hex')
    receipt = { workspace, database, journal, admin: user, phase: 'prepared' }
    await writeFile(receiptPath, JSON.stringify(receipt), { flag: 'wx', mode: 0o600 })
    const additions = { OFFERFLOW_RECOVERY_JOURNAL_SCHEMA: journal, OFFERFLOW_RECOVERY_ADMIN_USER: user, OFFERFLOW_RECOVERY_ADMIN_PASSWORD: password }
    let previous = '', existing = false
    try { previous = await readFile(await privateFile(configPath), 'utf8'); existing = true }
    catch (error) { if (error.code !== 'ENOENT') throw error }
    const content = previous.split(/\r?\n/).filter(line => !line.startsWith('OFFERFLOW_RECOVERY_JOURNAL_SCHEMA=')).join('\n')
    await writeFile(configPath, content + '\n' + Object.entries(additions).map(([key, value]) => `${key}=${value}`).join('\n') + '\n',
      { flag: existing ? 'w' : 'wx', mode: 0o600 })
    Object.assign(values, additions)
  }
  if (receipt.workspace !== workspace || receipt.database !== database ||
      receipt.journal !== values.OFFERFLOW_RECOVERY_JOURNAL_SCHEMA || receipt.admin !== values.OFFERFLOW_RECOVERY_ADMIN_USER) {
    throw new Error('Provisioning ownership does not match this private configuration.')
  }
  identifier(receipt.journal)
  if (!/^ofrec_[0-9a-f]{20}$/.test(receipt.admin) || !/^[0-9a-f]{64}$/.test(values.OFFERFLOW_RECOVERY_ADMIN_PASSWORD)) throw new Error('Invalid owned management account metadata.')
  const app = values.OFFERFLOW_DB_USER
  if (!/^[a-z][a-z0-9_]{0,31}$/.test(app) || app === receipt.admin || app === 'root') throw new Error('An existing non-root application account is required.')
  const run = await runtime(jarValue, values, directory)
  if (receipt.phase === 'prepared') {
    const before = join(directory, 'database-before-initialize.sql')
    await writeFile(before, await dump(database, execution), { flag: 'wx', mode: 0o600 })
    await rootSql(`CREATE USER '${receipt.admin}'@'%' IDENTIFIED BY '${values.OFFERFLOW_RECOVERY_ADMIN_PASSWORD}';\nGRANT PROCESS ON *.* TO '${receipt.admin}'@'%';\nGRANT ALL PRIVILEGES ON \`${database}\`.* TO '${receipt.admin}'@'%';\nCREATE DATABASE \`${receipt.journal}\` CHARACTER SET utf8mb4 COLLATE utf8mb4_0900_ai_ci;\nUSE \`${receipt.journal}\`;\n${run.journalSql}\nGRANT SELECT,INSERT,UPDATE ON \`${receipt.journal}\`.* TO '${receipt.admin}'@'%';\nGRANT SELECT,INSERT ON \`${receipt.journal}\`.recovery_deletions TO '${app}'@'%';\nGRANT SELECT,UPDATE ON \`${receipt.journal}\`.recovery_instances TO '${app}'@'%';\n`, execution)
    receipt.phase = 'provisioned'
    await writeFile(receiptPath, JSON.stringify(receipt), { mode: 0o600 })
  }
  if (receipt.phase !== 'provisioned' && receipt.phase !== 'initialized') throw new Error('Unknown provisioning phase.')
  await run.invoke('migrate')
  const state = await run.invoke('initialize')
  receipt.phase = 'initialized'
  await writeFile(receiptPath, JSON.stringify(receipt), { mode: 0o600 })
  console.log(JSON.stringify({ initialized: true, state, note: 'Only the new dedicated manager received PROCESS. Start the API/worker with the journal setting; originals remain in the private store.' }))
}

async function main(args) {
  let configFile, jarValue
  while (args[0]?.startsWith('--')) {
    const option = args.shift()
    if (!args.length || !['--config', '--jar'].includes(option)) throw new Error('Use --config <private file> and/or --jar <reviewed local JAR>.')
    if (option === '--config') configFile = args.shift()
    else jarValue = args.shift()
  }
  const [action, target] = args
  if (!['initialize', 'status', 'backup', 'abort-backup', 'restore', 'resume', 'retry-cleanup', 'unlock'].includes(action) ||
      args.length !== (['restore', 'abort-backup'].includes(action) ? 2 : 1)) {
    throw new Error('Usage: node scripts/recovery.mjs [--config FILE] [--jar JAR] initialize|status|backup|abort-backup UUID|restore UUID|resume|retry-cleanup|unlock')
  }
  const settings = await config(configFile)
  const { values } = settings
  const { database, port } = databaseLocation(values.OFFERFLOW_DB_URL)
  const containerId = await ownedDatabase(port)
  const directory = join(root, '.cache/recovery', database)
  await privateDirectory(directory)
  const lockPath = join(directory, 'command.lock')
  if (action === 'unlock') { await unlock(lockPath, database, containerId); console.log('Removed only the verified stale command lock; no recovery gate was opened.'); return }
  if (action === 'status') {
    const run = await runtime(jarValue, values, directory)
    console.log(JSON.stringify(await run.invoke('status')))
    return
  }
  const release = await acquireLock(lockPath, { workspace, database })
  const execution = { lockPath, database, containerId }
  let retained = false
  try {
    await rootQuiescent(database, execution)
    if (action === 'initialize') { await initialize(settings, database, directory, jarValue, execution); return }
    const journal = identifier(values.OFFERFLOW_RECOVERY_JOURNAL_SCHEMA)
    if (journal === database || !values.OFFERFLOW_RECOVERY_ADMIN_USER || !values.OFFERFLOW_RECOVERY_ADMIN_PASSWORD) throw new Error('Explicit managed recovery configuration is required.')
    const run = await runtime(jarValue, values, directory)
    if (action === 'abort-backup') { console.log(JSON.stringify(await run.invoke('abort-backup', canonicalUuid(target)))); return }
    await ownedStorage(values)
    if (action === 'backup') {
      const backup = randomUUID()
      const folder = join(directory, 'backups', backup)
      await privateDirectory(folder)
      await run.invoke('begin-backup', backup)
      const originals = Buffer.from(JSON.stringify(await run.invoke('snapshot-objects', backup)) + '\n')
      const sql = Buffer.from(await dump(database, execution))
      await writeFile(join(folder, 'originals.json'), originals, { flag: 'wx', mode: 0o600 })
      await writeFile(join(folder, 'database.sql'), sql, { flag: 'wx', mode: 0o600 })
      const manifest = { format: 'offerflow-backup-v1', workspace, database, journal, backup_id: backup,
        migrations_sha256: run.migrations, runtime_sha256: run.jarSha, database_sha256: sha(sql), objects_sha256: sha(originals),
        created_at: new Date().toISOString(), originals: 'server-side copies in the same private store, not an off-host disaster backup' }
      await writeFile(join(folder, 'manifest.json'), JSON.stringify(manifest) + '\n', { flag: 'wx', mode: 0o600 })
      const registered = await run.invoke('finish-backup', backup, manifest.database_sha256, manifest.objects_sha256)
      console.log(JSON.stringify({ backup, directory: relative(root, folder), registered }))
      return
    }
    const state = await run.invoke('status')
    const resumed = action !== 'restore'
    if (resumed && state.state !== 'RESTORING') throw new Error('There is no quarantined restore to resume.')
    const backup = canonicalUuid(resumed ? state.backup_id : target)
    const operation = resumed ? canonicalUuid(state.operation_id) : randomUUID()
    const folder = join(directory, 'backups', backup)
    const sql = await readFile(await privateFile(join(folder, 'database.sql')))
    const originalsPath = await privateFile(join(folder, 'originals.json'))
    const originals = await readFile(originalsPath)
    const manifest = JSON.parse(await readFile(await privateFile(join(folder, 'manifest.json')), 'utf8'))
    checkBackup(manifest, { database, journal, migrations: run.migrations }, sql, originals)
    if (manifest.backup_id !== backup) throw new Error('Backup folder and manifest identities differ.')
    const quarantined = await run.invoke('begin-restore', operation, backup, manifest.database_sha256, manifest.objects_sha256)
    if (!quarantined.restored_objects_sha256) {
      await rootQuiescent(database, execution)
      await containerCommand(execution, ['mysql', '--protocol=socket', '-uroot', '--binary-mode', '--default-character-set=utf8mb4', `--database=${database}`],
        { input: sql, label: 'quarantined database import', timeout: 120_000 })
      await run.invoke('restore-objects', operation, originalsPath)
    }
    const result = await run.invoke(action === 'retry-cleanup' ? 'retry-replay' : 'replay', operation)
    console.log(JSON.stringify({ restored: true, backup, result, note: 'API and worker were not started; explicit startup is still required.' }))
  } catch (error) {
    retained = error.retainLock === true
    throw error
  } finally { if (!retained) await release() }
}

if (process.argv[1] && resolve(process.argv[1]) === fileURLToPath(import.meta.url)) {
  main(process.argv.slice(2)).catch(error => { console.error(error.message); process.exitCode = 1 })
}
