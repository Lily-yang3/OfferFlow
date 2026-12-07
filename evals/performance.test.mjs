import assert from 'node:assert/strict'
import { createServer } from 'node:http'
import { test } from 'node:test'
import { awaitSyntheticAccounts, boundedRequest, digest, localOrigin, measureStage, parseProcessSample, summarize } from './performance.mjs'

const payload = '{"items":[{"id":"synthetic"}],"next_cursor":null}'
async function fixture(handler, action) {
  const server = createServer(handler)
  await new Promise(resolve => server.listen(0, '127.0.0.1', resolve))
  try { await action(`http://127.0.0.1:${server.address().port}`) }
  finally {
    server.closeAllConnections()
    await new Promise((resolve, reject) => server.close(error => error ? reject(error) : resolve()))
  }
}
const settings = origin => ({ origin, endpoint: 'applications', cookie: 'synthetic-only',
  expectedHash: digest(payload), concurrency: 3, durationMs: 2000, maxRequests: 12, timeoutMs: 200 })

test('all failures remain in the latency and throughput denominators', () => {
  const records = [
    { status: 200, outcome: 'success', latency_ms: 10 },
    { status: 503, outcome: 'http_error', latency_ms: 40 },
    { status: null, outcome: 'timeout', latency_ms: 2500 },
    { status: 200, outcome: 'invalid_payload', latency_ms: 60 },
  ]
  const result = summarize(records, 4000)
  assert.equal(result.requests, 4)
  assert.equal(result.successful, 1)
  assert.equal(result.non_successful, 3)
  assert.equal(result.throughput_rps, 1)
  assert.equal(result.goodput_rps, 0.25)
  assert.deepEqual(result.latency_ms, { p50: 40, p95: 2500, p99: 2500, max: 2500 })
  assert.equal(result.http_statuses['200'], 2)
  assert.equal(result.outcomes.timeout, 1)
  assert.equal(summarize([], 20).latency_ms.p99, null)
  assert.throws(() => summarize([{ outcome: 'success', latency_ms: NaN }], 10))
})

test('rejects shared/external origins and non-business paths before issuing requests', async () => {
  for (const value of ['https://example.com:9000', 'http://localhost:9000', 'http://127.0.0.1:8088',
    'http://127.0.0.1:4218', 'http://a:b@127.0.0.1:9999', 'http://127.0.0.1:9999/api']) {
    assert.throws(() => localOrigin(value))
  }
  await assert.rejects(() => measureStage({ ...settings('http://127.0.0.1:45678'), endpoint: '/api/auth/login' }))
  await assert.rejects(() => measureStage({ ...settings('http://127.0.0.1:45678'), concurrency: 11 }))
  await assert.rejects(() => measureStage({ ...settings('http://127.0.0.1:45678'), maxRequests: 2401 }))
})

test('caps total starts and in-flight concurrency without hidden retries', async () => {
  let active = 0, maximum = 0, received = 0
  await fixture((request, response) => {
    received++
    active++
    maximum = Math.max(maximum, active)
    setTimeout(() => { active--; response.end(payload) }, 15)
  }, async origin => {
    const result = await measureStage(settings(origin))
    assert.equal(result.summary.stop_reason, 'request_limit')
    assert.equal(result.summary.requests, 12)
    assert.equal(result.summary.successful, 12)
    assert.equal(received, 12)
    assert.equal(maximum, 3)
    assert.equal(new Set(result.records.map(row => row.sequence)).size, 12)
    assert.ok(result.records.every(row => row.latency_ms >= 10))
    assert.ok(result.records.every(row => !Object.hasOwn(row, 'body') && !Object.hasOwn(row, 'headers')))
  })
})

test('records HTTP errors, malformed successes and timeouts instead of dropping samples', async () => {
  let received = 0
  await fixture((request, response) => {
    received++
    if (received === 1) { response.statusCode = 503; response.end('unavailable') }
    else if (received === 2) response.end('{"different":true}')
    else if (received === 3) return
    else response.end(payload)
  }, async origin => {
    const result = await measureStage({ ...settings(origin), concurrency: 1, maxRequests: 4, timeoutMs: 60 })
    assert.equal(result.summary.requests, 4)
    assert.equal(result.summary.successful, 1)
    assert.equal(result.summary.outcomes.http_error, 1)
    assert.equal(result.summary.outcomes.invalid_payload, 1)
    assert.equal(result.summary.outcomes.timeout, 1)
    assert.equal(received, 4)
    assert.ok(result.summary.latency_ms.p99 >= 50)
  })
})

test('does not follow redirects and bounds oversized response bodies', async () => {
  let received = 0
  await fixture((request, response) => {
    received++
    if (request.url === '/api/large') response.end('x'.repeat(5000))
    else { response.statusCode = 302; response.setHeader('Location', '/api/another'); response.end() }
  }, async origin => {
    const result = await measureStage({ ...settings(origin), concurrency: 1, maxRequests: 1 })
    assert.equal(result.summary.http_statuses['302'], 1)
    assert.equal(result.summary.successful, 0)
    assert.equal(received, 1)
    const large = await boundedRequest({ origin, path: '/api/large', maxBytes: 1024 })
    assert.equal(large.outcome, 'response_too_large')
    assert.equal(large.body.length, 0)
  })
})

test('duration closes admission and drains every already-started request', async () => {
  await fixture((request, response) => {
    setTimeout(() => response.end(payload), 70)
  }, async origin => {
    const result = await measureStage({ ...settings(origin), concurrency: 2, durationMs: 30, maxRequests: 100 })
    assert.equal(result.summary.stop_reason, 'duration_limit')
    assert.equal(result.summary.requests, 2)
    assert.equal(result.summary.successful, 2)
    assert.ok(result.summary.elapsed_ms >= 60)
    assert.ok(result.records.every(row => row.start_offset_ms < 30))
  })
})

test('cancellation records inflight requests and stops issuing work', async () => {
  const controller = new AbortController()
  let received = 0
  await fixture((request, response) => {
    if (++received === 2) controller.abort('synthetic stop')
  }, async origin => {
    const result = await measureStage({ ...settings(origin), concurrency: 2, signal: controller.signal })
    assert.equal(received, 2)
    assert.equal(result.summary.requests, 2)
    assert.equal(result.summary.outcomes.aborted, 2)
    assert.equal(result.summary.stop_reason, 'aborted')
  })
})

test('CPU time and RSS parsing preserves units and rejects another PID', () => {
  assert.deepEqual(parseProcessSample(' 123 12:34.56 1024\n', 123),
    { pid: 123, cpu_seconds: 754.56, rss_bytes: 1048576 })
  assert.equal(parseProcessSample('123 2-01:02:03 1', 123).cpu_seconds, 176523)
  assert.throws(() => parseProcessSample('124 1:00.00 1', 123))
  assert.throws(() => parseProcessSample('123 unknown 1', 123))
})

test('fixture login waits for committed accounts instead of treating web health as seed readiness', async () => {
  const counts = [0, 0, 2]
  const observations = await awaitSyntheticAccounts(async () => counts.shift(), { attempts: 4, intervalMs: 0 })
  assert.deepEqual(observations.map(row => row.committed_accounts), [0, 0, 2])
  let probes = 0
  await assert.rejects(() => awaitSyntheticAccounts(async () => { probes++; return 0 }, { attempts: 3, intervalMs: 0 }),
    /no login was attempted/)
  assert.equal(probes, 3)
})
