import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'node:net'
import { EventEmitter } from 'node:events'
import { mkdir, mkdtemp, readFile, readdir, rmdir, stat, unlink, writeFile } from 'node:fs/promises'
import { join } from 'node:path'
import { PassThrough } from 'node:stream'
import { checkedPort, parseConfig, assertPortFree, backendEnvironment, databaseStatus, dmxEnvironmentKey, requireJava25, withoutDmxEnvironment } from './local.mjs'
import { credentialStatus, hiddenKey, readEnvironmentCredential, saveEnvironmentCredential } from './dmx-credentials.mjs'

test('private configuration is parsed as data, never evaluated or silently duplicated', () => {
  assert.deepEqual(parseConfig('# reference\nNAME=literal=value\nPORT=33077\n'), { NAME: 'literal=value', PORT: '33077' })
  assert.throws(() => parseConfig('NAME=a\nNAME=b'), /duplicate/)
  assert.throws(() => parseConfig('invalid line'), /Invalid/)
  assert.throws(() => parseConfig('export NAME=x'), /Invalid/)
})

test('startup cannot silently use the existing demo ports or an invalid port', () => {
  for (const port of ['33067', '8080', '4173', '80', '65536', '8e3', 'port']) assert.throws(() => checkedPort(port, 8087))
  assert.equal(checkedPort(undefined, 8087), 8087)
})

test('a port collision is reported without stopping its existing listener', async () => {
  const server = createServer()
  await new Promise((resolve) => server.listen(0, '127.0.0.1', resolve))
  try {
    await assert.rejects(assertPortFree(server.address().port), /occupied/)
    assert.equal(server.listening, true)
  } finally { await new Promise((resolve) => server.close(resolve)) }
})

test('a stopped database cannot inherit the last running health result', () => {
  for (const status of ['healthy', 'unhealthy']) {
    assert.equal(databaseStatus({ Running: false, Health: { Status: status } }), 'not running')
  }
  assert.equal(databaseStatus({ Running: true, Health: { Status: 'starting' } }), 'starting')
  assert.equal(databaseStatus({ Running: true }), 'health unavailable')
})

test('startup accepts Java 25 version output from the selected installed runtime', () => {
  for (const output of [
    'java version "25.0.4" 2026-07-21 LTS\nJava(TM) SE Runtime Environment',
    'openjdk version "25" 2025-09-16\nOpenJDK Runtime Environment',
    'openjdk version "25.0.1+8" 2025-10-21\nOpenJDK Runtime Environment',
  ]) assert.doesNotThrow(() => requireJava25(output))
})

test('startup rejects other or unrecognized Java versions without echoing process output', () => {
  for (const output of [
    'java version "21.0.9"',
    'java version "24.0.2"',
    'openjdk version "26"',
    'java version "250"',
    'unrecognized output containing a synthetic-private-marker',
    '',
  ]) {
    assert.throws(() => requireJava25(output), (error) => {
      assert.match(error.message, /Java 25 is required/)
      assert.doesNotMatch(error.message, /synthetic-private-marker/)
      return true
    })
  }
})

test('DMX env selection preserves literal tokens, rejects missing/invalid values and never trims or falls back', () => {
  const key = 'SYNTHETIC-env-token+/=='
  assert.equal(dmxEnvironmentKey(parseConfig(`OFFERFLOW_DMXAPI_CREDENTIAL_SOURCE=ENV\nOFFERFLOW_DMXAPI_API_KEY=${key}\n`)), key)
  for (const value of ['', 'short', ` ${key}`, `${key} `, `"${key}"`, `\`${key}\``, '${placeholder}', 'x'.repeat(4097)]) {
    const config = parseConfig(`OFFERFLOW_DMXAPI_CREDENTIAL_SOURCE=ENV\nOFFERFLOW_DMXAPI_API_KEY=${value}\n`)
    assert.throws(() => dmxEnvironmentKey(config), error => !error.message.includes(key))
  }
  assert.throws(() => dmxEnvironmentKey({ OFFERFLOW_DMXAPI_API_KEY: key }), /explicitly be ENV/)
  assert.throws(() => dmxEnvironmentKey({ OFFERFLOW_DMXAPI_CREDENTIAL_SOURCE: 'KEYCHAIN', OFFERFLOW_DMXAPI_API_KEY: key }), /no fallback/)
})

test('only explicit external ENV passes the private key to backend, never to the frontend child or parent environment', () => {
  const inherited = { PATH: '/synthetic/bin', OFFERFLOW_DMXAPI_API_KEY: 'WRONG-INHERITED-KEY', VITE_DMXAPI_API_KEY: 'WRONG-FRONTEND-KEY' }
  const app = { OFFERFLOW_DMXAPI_CREDENTIAL_SOURCE: 'ENV', OFFERFLOW_DMXAPI_API_KEY: 'SYNTHETIC-PRIVATE-KEY', OFFERFLOW_DB_PASSWORD: 'synthetic-db' }
  assert.deepEqual(withoutDmxEnvironment(inherited), { PATH: '/synthetic/bin' })
  for (const mode of [undefined, 'DISABLED', 'LOOPBACK']) {
    assert.equal(backendEnvironment(inherited, { ...app, OFFERFLOW_DMXAPI_MODE: mode }).OFFERFLOW_DMXAPI_API_KEY, undefined)
  }
  assert.equal(backendEnvironment(inherited, { ...app, OFFERFLOW_DMXAPI_MODE: 'EXTERNAL' }).OFFERFLOW_DMXAPI_API_KEY, app.OFFERFLOW_DMXAPI_API_KEY)
  assert.equal(backendEnvironment(inherited, { ...app, OFFERFLOW_DMXAPI_CREDENTIAL_SOURCE: 'KEYCHAIN', OFFERFLOW_DMXAPI_MODE: 'EXTERNAL' }).OFFERFLOW_DMXAPI_API_KEY, undefined)
  assert.throws(() => backendEnvironment(inherited, { OFFERFLOW_DMXAPI_MODE: 'EXTERNAL', OFFERFLOW_DMXAPI_CREDENTIAL_SOURCE: 'ENV' }), /missing or invalid/)
  assert.equal(inherited.OFFERFLOW_DMXAPI_API_KEY, 'WRONG-INHERITED-KEY')
})

async function privateFixture(t, content) {
  const parent = new URL('../.cache/verification/', import.meta.url)
  await mkdir(parent, { recursive: true })
  const directory = await mkdtemp(new URL('dmx-env-config-test-', parent))
  await writeFile(join(directory, '.env.app'), content, { mode: 0o600 })
  t.after(async () => {
    for (const name of await readdir(directory)) await unlink(join(directory, name))
    await rmdir(directory)
  })
  return directory
}

test('hidden-entry file update preserves unrelated private configuration, stays0600 and refuses overwriting an existing key', async t => {
  const original = '# synthetic fixture\r\nOFFERFLOW_DB_PASSWORD=fixture=db=value\r\nOFFERFLOW_DMXAPI_MODE=DISABLED\r\n'
  const directory = await privateFixture(t, original)
  const key = Buffer.from('SYNTHETIC-NEW-DMX-KEY')
  await saveEnvironmentCredential(key, directory)
  assert.equal(await readFile(join(directory, '.env.app'), 'utf8'),
    original + 'OFFERFLOW_DMXAPI_CREDENTIAL_SOURCE=ENV\r\nOFFERFLOW_DMXAPI_API_KEY=SYNTHETIC-NEW-DMX-KEY\r\n')
  assert.equal((await stat(join(directory, '.env.app'))).mode & 0o777, 0o600)
  assert.deepEqual(await credentialStatus(directory), {
    credential_source: 'ENV', key_present: true, key_format_valid: true, external_enabled_by_this_command: false,
  })
  const credential = await readEnvironmentCredential(directory)
  assert.equal(credential.toString(), key.toString())
  credential.fill(0)
  await assert.rejects(saveEnvironmentCredential(Buffer.from('SYNTHETIC-REPLACEMENT'), directory), /not displayed or overwritten/)
  assert.deepEqual(await readdir(directory), ['.env.app'])
  key.fill(0)
})

test('invalid hidden values and unsafe file modes fail without printing values or modifying the existing file', async t => {
  const original = 'OFFERFLOW_DB_PASSWORD=synthetic-db\nOFFERFLOW_DMXAPI_API_KEY=\n'
  const directory = await privateFixture(t, original)
  await assert.rejects(saveEnvironmentCredential(Buffer.from(' SYNTHETIC-TOKEN '), directory),
    error => !error.message.includes('SYNTHETIC-TOKEN'))
  assert.equal(await readFile(join(directory, '.env.app'), 'utf8'), original)
  const { chmod } = await import('node:fs/promises')
  await chmod(join(directory, '.env.app'), 0o644)
  await assert.rejects(credentialStatus(directory), /mode-0600/)
})

test('a concurrent config change is preserved instead of being overwritten by the hidden input result', async t => {
  const original = 'OFFERFLOW_DB_PASSWORD=synthetic-db\n'
  const directory = await privateFixture(t, original)
  const info = await stat(join(directory, '.env.app'))
  const expected = { path: join(directory, '.env.app'), text: original, config: parseConfig(original), ino: info.ino, dev: info.dev }
  const updated = original + '# concurrent user change\n'
  await writeFile(join(directory, '.env.app'), updated)
  await assert.rejects(saveEnvironmentCredential(Buffer.from('SYNTHETIC-CONCURRENT-KEY'), directory, expected), /changed during key entry/)
  assert.equal(await readFile(join(directory, '.env.app'), 'utf8'), updated)
  assert.deepEqual(await readdir(directory), ['.env.app'])
})

test('local key prompt never echoes input and keeps raw mode through the save callback, then wipes buffers and restores mode', async () => {
  const input = new PassThrough()
  input.isTTY = true; input.isRaw = false
  const modes = []
  input.setRawMode = mode => { modes.push(mode); input.isRaw = mode }
  const signals = new EventEmitter()
  let output = '', captured
  const pending = hiddenKey({ input, output: { isTTY: true, write: text => { output += text } }, signals,
    drainInput: () => { let chunk; while ((chunk = input.read()) !== null) chunk.fill(0) } },
  async value => {
    assert.equal(input.isRaw, true)
    assert.equal(value.toString(), 'SYNTHETIC-HIDDEN-KEY')
    captured = value
  })
  const typed = Buffer.from('SYNTHETIC-HIDDEN-KEY\r')
  input.write(typed)
  await pending
  assert.ok(!output.includes('SYNTHETIC-HIDDEN-KEY'))
  assert.ok(typed.every(byte => byte === 0))
  assert.ok(captured.every(byte => byte === 0))
  assert.deepEqual(modes, [true, false])
  input.destroy()
  for (const signal of ['SIGINT', 'SIGTERM', 'SIGHUP']) assert.equal(signals.listenerCount(signal), 0)
})

test('cancelling hidden key entry never invokes the file-saving callback', async () => {
  const input = new PassThrough()
  input.isTTY = true; input.isRaw = false
  input.setRawMode = mode => { input.isRaw = mode }
  let saves = 0
  const pending = hiddenKey({ input, output: { isTTY: true, write: () => {} }, signals: new EventEmitter(),
    drainInput: () => { let chunk; while ((chunk = input.read()) !== null) chunk.fill(0) } },
  async () => { saves++ })
  const rejected = assert.rejects(pending, /cancelled/)
  input.write(Buffer.from([3]))
  await rejected
  assert.equal(saves, 0)
  assert.equal(input.isRaw, false)
  input.destroy()
})
