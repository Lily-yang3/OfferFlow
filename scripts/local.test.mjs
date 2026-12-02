import { test } from 'node:test'
import assert from 'node:assert/strict'
import { createServer } from 'node:net'
import { checkedPort, parseConfig, assertPortFree, databaseStatus, requireJava25 } from './local.mjs'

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
