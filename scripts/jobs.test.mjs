import { test } from 'node:test'
import assert from 'node:assert/strict'
import { spawn } from 'node:child_process'
import { EventEmitter, once } from 'node:events'
import { superviseWorker } from './jobs.mjs'

async function worker(t, behavior) {
  const child = spawn(process.execPath, ['--input-type=module', '-e', `
    ${behavior}
    process.send('ready')
    setInterval(() => {}, 1000)
  `], { stdio: ['ignore', 'ignore', 'pipe', 'ipc'] })
  const signals = new EventEmitter()
  const outcome = superviseWorker(child, signals).then(() => ({ ok: true }), error => ({ ok: false, error }))
  t.after(async () => {
    if (child.exitCode === null && child.signalCode === null) {
      child.kill('SIGKILL')
      await once(child, 'close', { signal: AbortSignal.timeout(2000) })
    }
    assert.equal(signals.listenerCount('SIGTERM'), 0)
    assert.equal(signals.listenerCount('SIGINT'), 0)
  })
  const [ready] = await once(child, 'message', { signal: t.signal })
  assert.equal(ready, 'ready')
  return { child, signals, outcome }
}

for (const [signal, code] of [['SIGTERM', 143], ['SIGINT', 130]]) {
  test(`a requested ${signal} permits the JVM-style numeric exit ${code}`, { timeout: 5000 }, async t => {
    const { child, signals, outcome } = await worker(t, `process.on('${signal}', () => process.exit(${code}))`)
    signals.emit(signal)
    assert.deepEqual(await outcome, { ok: true })
    assert.equal(child.exitCode, code)
    assert.equal(child.signalCode, null)
  })
}

test('a requested signal also permits native signal termination', { timeout: 5000 }, async t => {
  const { child, signals, outcome } = await worker(t, '')
  signals.emit('SIGTERM')
  assert.deepEqual(await outcome, { ok: true })
  assert.equal(child.signalCode, 'SIGTERM')
})

test('a normal zero exit remains successful without a stop request', { timeout: 5000 }, async t => {
  const { child, outcome } = await worker(t, 'process.once(\'message\', () => process.exit(0))')
  child.send('exit')
  assert.deepEqual(await outcome, { ok: true })
})

for (const code of [1, 130, 143]) {
  test(`an unsolicited numeric exit ${code} remains a failure`, { timeout: 5000 }, async t => {
    const { child, outcome } = await worker(t, `process.once('message', () => process.exit(${code}))`)
    child.send('exit')
    const result = await outcome
    assert.equal(result.ok, false)
    assert.match(result.error.message, new RegExp(`Worker exited \\(${code}\\)`))
    assert.equal(child.exitCode, code)
  })
}

test('an unsolicited native termination remains a failure', { timeout: 5000 }, async t => {
  const { child, outcome } = await worker(t, '')
  child.kill('SIGTERM')
  const result = await outcome
  assert.equal(result.ok, false)
  assert.match(result.error.message, /Worker exited \(SIGTERM\)/)
})

test('a different native termination does not match the requested signal', { timeout: 5000 }, async t => {
  const { child, signals, outcome } = await worker(t, 'process.on(\'SIGTERM\', () => process.kill(process.pid, \'SIGINT\'))')
  signals.emit('SIGTERM')
  const result = await outcome
  assert.equal(result.ok, false)
  assert.match(result.error.message, /Worker exited \(SIGINT\)/)
  assert.equal(child.signalCode, 'SIGINT')
})

for (const code of [1, 130]) {
  test(`requesting SIGTERM does not excuse a different numeric exit ${code}`, { timeout: 5000 }, async t => {
    const { child, signals, outcome } = await worker(t, `process.on('SIGTERM', () => process.exit(${code}))`)
    signals.emit('SIGTERM')
    const result = await outcome
    assert.equal(result.ok, false)
    assert.match(result.error.message, new RegExp(`Worker exited \\(${code}\\)`))
    assert.equal(child.exitCode, code)
  })
}

test('a signal that could not be forwarded cannot excuse exit 143', async () => {
  const child = new EventEmitter()
  child.kill = () => false
  const signals = new EventEmitter()
  const outcome = superviseWorker(child, signals)
  const rejected = assert.rejects(outcome, /Worker exited \(143\)/)
  signals.emit('SIGTERM')
  child.emit('exit', 143, null)
  await rejected
})
