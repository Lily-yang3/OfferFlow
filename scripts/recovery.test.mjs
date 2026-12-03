import { test } from 'node:test'
import assert from 'node:assert/strict'
import { randomUUID, createHash } from 'node:crypto'
import { mkdir, readFile, writeFile, stat, rm } from 'node:fs/promises'
import { join, resolve } from 'node:path'
import { setTimeout as delay } from 'node:timers/promises'
import { acquireLock, canonicalUuid, checkBackup, command, databaseLocation, identifier } from './recovery.mjs'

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
