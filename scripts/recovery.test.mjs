import { test } from 'node:test'
import assert from 'node:assert/strict'
import { randomUUID, createHash } from 'node:crypto'
import { once } from 'node:events'
import { mkdir, readFile, writeFile, stat, rm, unlink, symlink } from 'node:fs/promises'
import { join, resolve } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'
import { acquireLock, canonicalUuid, checkBackup, command, containerCommand, databaseLocation, identifier } from './recovery.mjs'

const root = resolve(import.meta.dirname, '..')
const hash = data => createHash('sha256').update(data).digest('hex')
const workspace = hash(root).slice(0, 12)

test('recovery cannot select system, remote, shared-demo or credential-bearing database URLs', () => {
  const suffix = '?connectionTimeZone=UTC&forceConnectionTimeZoneToSession=true&sslMode=DISABLED&allowPublicKeyRetrieval=true'
  assert.deepEqual(databaseLocation(`jdbc:mysql://127.0.0.1:33077/owned_fixture${suffix}`), { database: 'owned_fixture', port: 33077 })
  for (const name of ['mysql', 'sys', 'information_schema', 'performance_schema', 'Mixed', 'one;DROP', 'a/b', '']) {
    assert.throws(() => identifier(name))
  }
  for (const url of [
    `jdbc:mysql://example.org:33077/owned_fixture${suffix}`, `jdbc:mysql://user:password@127.0.0.1:33077/owned_fixture${suffix}`,
    `jdbc:mysql://127.0.0.1:33067/owned_fixture${suffix}`, `jdbc:mysql://127.0.0.1:33077/owned_fixture${suffix}&allowMultiQueries=true`,
    `jdbc:mysql://127.0.0.1/owned_fixture${suffix}`,
    `jdbc:mysql://127.0.0.1:33077/owned_fixture${suffix}&connectionTimeZone=UTC`, 'jdbc:mysql://127.0.0.1:33077/owned_fixture',
  ]) assert.throws(() => databaseLocation(url))
})

test('registered backup files are checked completely with exact target and migration identity', () => {
  const sql = Buffer.from('synthetic complete snapshot')
  const originals = Buffer.from('{"synthetic":"manifest"}\n')
  const current = { database: 'owned_fixture', journal: 'separate_journal', migrations: hash('migrations') }
  const manifest = { format: 'offerflow-backup-v1', workspace, database: current.database, journal: current.journal,
    backup_id: randomUUID(), migrations_sha256: current.migrations, database_sha256: hash(sql), objects_sha256: hash(originals) }
  checkBackup(manifest, current, sql, originals)
  for (const changed of [{ database: 'other_fixture' }, { journal: 'other_journal' }, { workspace: 'foreign' },
    { migrations_sha256: hash('changed migration') }, { database_sha256: '0'.repeat(64) }, { backup_id: '../not-a-backup' }]) {
    assert.throws(() => checkBackup({ ...manifest, ...changed }, current, sql, originals))
  }
  assert.throws(() => checkBackup(manifest, current, sql.subarray(0, sql.length - 1), originals))
  assert.throws(() => checkBackup(manifest, current, sql, Buffer.concat([originals, Buffer.from('extra')])))
  assert.throws(() => canonicalUuid('1-1-1-1-1'))
})

test('a process exit is not treated as the end of its inherited output stream', async () => {
  const child = "setTimeout(() => process.stdout.write('tail\\n'), 200)"
  const parent = `require('node:child_process').spawn(process.execPath, ['-e', ${JSON.stringify(child)}], {stdio:['ignore',1,2]}); process.stdout.write('head\\n'); process.exit(0)`
  assert.equal(await command(process.execPath, ['-e', parent], { label: 'bounded trailing-output fixture', timeout: 5000 }), 'head\ntail\n')
})

test('timeout waits for owned child termination before the command lock is released', async () => {
  const directory = join(root, '.cache', `recovery-command-test-${randomUUID()}`)
  await mkdir(directory, { mode: 0o700 })
  const lock = join(directory, 'command.lock'), stopped = join(directory, 'term.json'), releasePath = join(directory, 'release')
  const release = await acquireLock(lock, { workspace, database: 'owned_fixture' })
  const script = `const fs=require('node:fs'); process.on('SIGTERM',()=>{fs.writeFileSync(${JSON.stringify(stopped)},String(process.pid)); const timer=setInterval(()=>{if(fs.existsSync(${JSON.stringify(releasePath)})){clearInterval(timer); process.exit(0)}},10); setTimeout(()=>process.exit(0),5000)}); setInterval(()=>{},100)`
  const execution = command(process.execPath, ['-e', script], { label: 'bounded delayed-stop fixture', timeout: 1000 })
    .finally(release).then(() => null, error => error)
  let fixturePid
  try {
    const deadline = Date.now() + 5000
    while (true) {
      try { await stat(stopped); break }
      catch (error) { if (error.code !== 'ENOENT' || Date.now() >= deadline) throw error; await delay(20) }
    }
    const pid = Number(await readFile(stopped, 'utf8'))
    fixturePid = pid
    await assert.rejects(acquireLock(lock, { workspace, database: 'owned_fixture' }), { code: 'EEXIST' })
    assert.doesNotThrow(() => process.kill(pid, 0))
    await writeFile(releasePath, 'finish', { flag: 'wx', mode: 0o600 })
    assert.match((await execution).message, /bounded command time/)
    assert.throws(() => process.kill(pid, 0), { code: 'ESRCH' })
    await assert.rejects(stat(lock), { code: 'ENOENT' })
  } finally {
    await writeFile(releasePath, 'finish', { mode: 0o600 })
    await execution
    const deadline = Date.now() + 6000
    while (fixturePid) {
      try { process.kill(fixturePid, 0) }
      catch (error) { if (error.code === 'ESRCH') break; throw error }
      if (Date.now() >= deadline) throw new Error('Owned stop fixture is still present; retained its directory.')
      await delay(20)
    }
    await rm(directory, { recursive: true })
  }
})

test('private child diagnostics stay in the private log, not the public failure message', async () => {
  const directory = join(root, '.cache', `recovery-command-test-${randomUUID()}`)
  await mkdir(directory, { mode: 0o700 })
  const log = join(directory, 'failure.log')
  try {
    await assert.rejects(command(process.execPath, ['-e', "console.error('synthetic-private-diagnostic'); process.exitCode=2"],
      { label: 'bounded failed fixture', timeout: 5000, logPath: log }), error => {
      assert.match(error.message, /failed \(2\)/)
      assert.doesNotMatch(error.message, /synthetic-private-diagnostic/)
      return true
    })
    assert.match(await readFile(log, 'utf8'), /synthetic-private-diagnostic/)
    assert.equal((await stat(log)).mode & 0o077, 0)
  } finally { await rm(directory, { recursive: true }) }
})

test('command input waits until identity preparation has completed', async () => {
  const directory = join(root, '.cache', `recovery-command-test-${randomUUID()}`)
  await mkdir(directory, { mode: 0o700 })
  const receipt = join(directory, 'identity.json')
  const script = `const fs=require('node:fs'); process.stderr.write('identity-ready\\n'); process.stdin.on('data',data=>{if(!fs.existsSync(${JSON.stringify(receipt)})){process.exitCode=9;return}process.stdout.write(data)});`
  try {
    const output = await command(process.execPath, ['-e', script], {
      label: 'owned input handshake fixture', timeout: 5000, input: 'approved-input\n',
      beforeInput: async stderr => {
        const [bytes] = await once(stderr, 'data')
        assert.equal(bytes.toString(), 'identity-ready\n')
        await delay(50)
        await writeFile(receipt, 'synthetic-identity', { flag: 'wx', mode: 0o600 })
      },
    })
    assert.equal(output, 'approved-input\n')
    assert.equal(await readFile(receipt, 'utf8'), 'synthetic-identity')
  } finally { await rm(directory, { recursive: true }) }
})

test('failed identity preparation sends no command input and does not expose its private error', async () => {
  const directory = join(root, '.cache', `recovery-command-test-${randomUUID()}`)
  await mkdir(directory, { mode: 0o700 })
  const received = join(directory, 'received')
  const script = `process.stdin.on('data',()=>require('node:fs').writeFileSync(${JSON.stringify(received)},'unexpected')); setInterval(()=>{},100)`
  try {
    await assert.rejects(command(process.execPath, ['-e', script], {
      label: 'owned failed preparation fixture', timeout: 5000, input: 'must-not-be-sent',
      beforeInput: async () => { throw new Error('synthetic-private-identity-error') },
    }), error => {
      assert.match(error.message, /input could not be prepared or sent/)
      assert.doesNotMatch(error.message, /synthetic-private-identity-error/)
      return true
    })
    await assert.rejects(stat(received), { code: 'ENOENT' })
  } finally { await rm(directory, { recursive: true }) }
})

test('a container receipt blocks release and another acquisition even after its client has gone', async () => {
  const directory = join(root, '.cache', `recovery-command-test-${randomUUID()}`)
  await mkdir(directory, { mode: 0o700 })
  const lock = join(directory, 'command.lock'), receipt = `${lock}.container`
  const release = await acquireLock(lock, { workspace, database: 'owned_fixture' })
  try {
    await writeFile(receipt, '{"process":null}', { flag: 'wx', mode: 0o600 })
    await assert.rejects(release(), error => error.retainLock === true)
    assert.equal(JSON.parse(await readFile(lock, 'utf8')).pid, process.pid)
    await assert.rejects(acquireLock(lock, { workspace, database: 'owned_fixture' }), error => error.retainLock === true)
    await unlink(receipt)
    await release()
    const next = await acquireLock(lock, { workspace, database: 'owned_fixture' })
    await next()
  } finally { await rm(directory, { recursive: true }) }
})

test('orphaned and broken-link container receipts are not treated as an absent execution', async () => {
  const directory = join(root, '.cache', `recovery-command-test-${randomUUID()}`)
  await mkdir(directory, { mode: 0o700 })
  const lock = join(directory, 'command.lock'), receipt = `${lock}.container`
  try {
    await writeFile(receipt, 'incomplete-private-receipt', { flag: 'wx', mode: 0o600 })
    await assert.rejects(acquireLock(lock, { workspace, database: 'owned_fixture' }), error => error.retainLock === true)
    await assert.rejects(stat(lock), { code: 'ENOENT' })
    await unlink(receipt)
    await symlink('missing-private-receipt', receipt)
    await assert.rejects(acquireLock(lock, { workspace, database: 'owned_fixture' }), error => error.retainLock === true)
    await assert.rejects(stat(lock), { code: 'ENOENT' })
  } finally { await rm(directory, { recursive: true }) }
})

test('an existing but unreadable process stat is not accepted as proof of termination',
  { skip: process.getuid?.() === 0 }, async () => {
    const directory = join(root, '.cache', `recovery-command-test-${randomUUID()}`)
    await mkdir(directory, { mode: 0o700 })
    const proc = join(directory, 'proc'), bin = join(directory, 'bin'), boot = randomUUID()
    await mkdir(join(proc, 'sys/kernel/random'), { recursive: true, mode: 0o700 })
    await mkdir(join(proc, '42'), { mode: 0o700 })
    await mkdir(bin, { mode: 0o700 })
    await writeFile(join(proc, 'sys/kernel/random/boot_id'), `${boot}\n`, { flag: 'wx', mode: 0o600 })
    const unreadable = join(proc, '42/stat')
    await writeFile(unreadable, 'synthetic-private-stat', { flag: 'wx', mode: 0o000 })
    const lockPath = join(directory, 'command.lock'), savedPath = process.env.PATH
    const shim = `#!${process.execPath}
const {spawnSync}=require('node:child_process');
const args=process.argv.slice(2), scriptIndex=args.indexOf('-c')+1;
if(args.includes('inspect-recorded-recovery-process')){
  const result=spawnSync('/bin/sh',['-c',args[scriptIndex].replaceAll('/proc',${JSON.stringify(proc)}),...args.slice(scriptIndex+1)],{stdio:'inherit',env:{...process.env,LC_ALL:'C'}});
  process.exit(result.status??99);
}
process.stderr.write('OFFERFLOW_RECOVERY_EXEC '+args[scriptIndex+1]+' 42 ${boot} 10\\n');
process.stdin.resume();process.stdin.on('end',()=>process.stdout.write('synthetic-client-completed\\n'));
`
    try {
      await assert.rejects(readFile(unreadable), { code: 'EACCES' })
      await writeFile(join(bin, 'docker'), shim, { flag: 'wx', mode: 0o700 })
      await acquireLock(lockPath, { workspace, database: 'owned_fixture' })
      process.env.PATH = `${bin}:${savedPath}`
      await assert.rejects(containerCommand({ lockPath, database: 'owned_fixture', containerId: 'a'.repeat(64) },
        ['synthetic-only'], { label: 'owned unreadable observation fixture', timeout: 5000 }), error => {
        assert.equal(error.retainLock, true)
        assert.match(error.cause.message, /Permission denied/)
        return true
      })
      assert.equal(JSON.parse(await readFile(lockPath, 'utf8')).pid, process.pid)
      assert.equal(JSON.parse(await readFile(`${lockPath}.container`, 'utf8')).process.pid, 42)
    } finally {
      if (savedPath === undefined) delete process.env.PATH
      else process.env.PATH = savedPath
      await rm(directory, { recursive: true })
    }
  })
