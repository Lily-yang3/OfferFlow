import { createHash } from 'node:crypto'
import { Agent, request } from 'node:http'
import { setTimeout as delay } from 'node:timers/promises'

export const READ_APIS = Object.freeze({
  applications: '/api/applications?limit=50',
  calendar: '/api/calendar?from=2027-01-10T16:00:00Z&to=2027-01-17T16:00:00Z',
  tasks: '/api/learning/tasks?status=OPEN&limit=50',
})
export const BODY_LIMIT = 262144
export const digest = bytes => createHash('sha256').update(bytes).digest('hex')
const requireThat = (condition, message) => { if (!condition) throw new Error(message) }
const outcomes = ['success', 'http_error', 'timeout', 'transport_error', 'invalid_payload', 'response_too_large', 'aborted']

export function localOrigin(value) {
  const url = new URL(value)
  requireThat(url.protocol === 'http:' && url.hostname === '127.0.0.1' && url.pathname === '/'
    && !url.search && !url.hash && !url.username && !url.password, 'Only an explicit loopback HTTP origin is eligible')
  const port = Number(url.port)
  requireThat(Number.isInteger(port) && port >= 1024 && port <= 65535
    && ![8080, 8087, 8088, 4173, 4187, 4218, 33067, 33077, 56777, 9007, 8101].includes(port),
  'Shared or invalid ports are ineligible')
  return url.origin
}

export function boundedRequest({ origin, path, method = 'GET', headers = {}, body, agent, signal,
  timeoutMs = 2500, maxBytes = BODY_LIMIT }) {
  const base = localOrigin(origin)
  requireThat(typeof path === 'string' && path.startsWith('/api/') && !path.includes('#')
    && !/[\r\n]/.test(path) && ['GET', 'POST', 'PUT'].includes(method), 'Invalid local API request')
  requireThat(Number.isInteger(timeoutMs) && timeoutMs >= 20 && timeoutMs <= 5000
    && Number.isInteger(maxBytes) && maxBytes > 0 && maxBytes <= BODY_LIMIT, 'Invalid request bounds')
  const started = performance.now()
  return new Promise(resolve => {
    let status = null, bytes = 0, responseHeaders = {}, reason, timer, settled = false
    const chunks = []
    const finish = (outcome, errorCode = null) => {
      if (settled) return
      settled = true
      clearTimeout(timer)
      signal?.removeEventListener('abort', abort)
      resolve({ started_ms: started, ended_ms: performance.now(), status, bytes, outcome, error_code: errorCode,
        headers: responseHeaders, body: outcome === 'received' ? Buffer.concat(chunks) : Buffer.alloc(0) })
    }
    const req = request(new URL(path, base), {
      method, agent, headers: { Accept: 'application/json', 'Accept-Encoding': 'identity', ...headers },
    }, response => {
      status = response.statusCode
      responseHeaders = response.headers
      response.on('data', chunk => {
        bytes += chunk.length
        if (bytes > maxBytes) {
          reason = 'response_too_large'
          req.destroy()
          finish(reason)
        } else chunks.push(chunk)
      })
      response.once('end', () => finish('received'))
      response.once('aborted', () => finish(reason ?? 'transport_error', 'RESPONSE_ABORTED'))
      response.once('error', () => finish(reason ?? 'transport_error', 'RESPONSE_ERROR'))
    })
    const abort = () => {
      reason = 'aborted'
      req.destroy()
      finish(reason)
    }
    req.once('error', error => finish(reason ?? 'transport_error',
      /^[A-Z0-9_]{1,60}$/.test(error.code ?? '') ? error.code : 'REQUEST_ERROR'))
    timer = setTimeout(() => {
      reason = 'timeout'
      req.destroy()
      finish(reason)
    }, timeoutMs)
    signal?.addEventListener('abort', abort, { once: true })
    if (signal?.aborted) abort()
    else req.end(body)
  })
}

export function summarize(records, elapsedMs) {
  requireThat(Number.isFinite(elapsedMs) && elapsedMs > 0, 'Elapsed time must include the final in-flight drain')
  const counts = Object.fromEntries(outcomes.map(outcome => [outcome, 0]))
  const statusCounts = {}
  for (const row of records) {
    requireThat(Object.hasOwn(counts, row.outcome) && Number.isFinite(row.latency_ms) && row.latency_ms >= 0,
      'Invalid request observation')
    counts[row.outcome]++
    const key = row.status === null ? 'no_http_status' : String(row.status)
    statusCounts[key] = (statusCounts[key] ?? 0) + 1
  }
  const sorted = records.map(row => row.latency_ms).sort((a, b) => a - b)
  const percentile = fraction => sorted.length ? sorted[Math.ceil(sorted.length * fraction) - 1] : null
  return {
    requests: records.length, successful: counts.success, non_successful: records.length - counts.success,
    outcomes: counts, http_statuses: statusCounts, elapsed_ms: elapsedMs,
    throughput_rps: records.length * 1000 / elapsedMs, goodput_rps: counts.success * 1000 / elapsedMs,
    latency_ms: { p50: percentile(0.5), p95: percentile(0.95), p99: percentile(0.99),
      max: sorted.at(-1) ?? null },
    latency_population: 'all started requests, including failures and observed/censored timeouts; nearest-rank percentiles',
  }
}

export async function measureStage({ origin, endpoint, cookie, expectedHash, concurrency, durationMs, maxRequests,
  timeoutMs = 2500, signal }) {
  localOrigin(origin)
  requireThat(Object.hasOwn(READ_APIS, endpoint), 'Only the three reviewed non-AUTH GET APIs may be measured')
  requireThat(typeof cookie === 'string' && !/[\r\n]/.test(cookie) && cookie.length <= 4096,
    'Invalid session cookie')
  requireThat(/^[a-f0-9]{64}$/.test(expectedHash), 'A validated fixture response hash is required')
  requireThat(Number.isInteger(concurrency) && concurrency >= 1 && concurrency <= 10
    && Number.isInteger(durationMs) && durationMs >= 20 && durationMs <= 15000
    && Number.isInteger(maxRequests) && maxRequests >= 1 && maxRequests <= 2400
    && Number.isInteger(timeoutMs) && timeoutMs >= 20 && timeoutMs <= 5000, 'Invalid stage bounds')
  const agent = new Agent({ keepAlive: true, maxSockets: concurrency, maxFreeSockets: concurrency })
  const startedAt = new Date().toISOString(), started = performance.now()
  const records = []
  let issued = 0
  try {
    await Promise.all(Array.from({ length: concurrency }, async (_, lane) => {
      while (!signal?.aborted && performance.now() - started < durationMs && issued < maxRequests) {
        const sequence = ++issued
        const result = await boundedRequest({ origin, path: READ_APIS[endpoint], agent,
          headers: { Cookie: cookie }, timeoutMs, signal })
        const outcome = result.outcome !== 'received' ? result.outcome
          : result.status !== 200 ? 'http_error' : digest(result.body) !== expectedHash ? 'invalid_payload' : 'success'
        records.push({ sequence, lane, start_offset_ms: result.started_ms - started,
          end_offset_ms: result.ended_ms - started, latency_ms: result.ended_ms - result.started_ms,
          status: result.status, outcome, error_code: result.error_code, response_bytes: result.bytes })
      }
    }))
  } finally { agent.destroy() }
  const elapsed = performance.now() - started
  requireThat(records.length === issued, 'Every started request must have one observation')
  return {
    records: records.sort((a, b) => a.sequence - b.sequence),
    summary: { endpoint, path: READ_APIS[endpoint], concurrency, duration_limit_ms: durationMs,
      request_limit: maxRequests, timeout_ms: timeoutMs, started_at: startedAt, finished_at: new Date().toISOString(),
      stop_reason: signal?.aborted ? 'aborted' : issued >= maxRequests ? 'request_limit' : 'duration_limit',
      ...summarize(records, elapsed) },
  }
}

export function parseProcessSample(text, expectedPid) {
  const fields = text.trim().split(/\s+/)
  requireThat(fields.length === 3 && Number(fields[0]) === expectedPid && /^\d+$/.test(fields[2]), 'Unexpected owned process metrics')
  const time = fields[1].split('-')
  requireThat(time.length <= 2 && (time.length === 1 || /^\d+$/.test(time[0])), 'Invalid cumulative CPU days')
  const parts = time.at(-1).split(':')
  requireThat([2, 3].includes(parts.length) && parts.every(value => /^\d+(?:\.\d+)?$/.test(value)),
    'Invalid cumulative CPU time')
  const seconds = parts.map(Number).reduce((total, value) => total * 60 + value, 0)
    + (time.length === 2 ? Number(time[0]) * 86400 : 0)
  return { pid: expectedPid, cpu_seconds: seconds, rss_bytes: Number(fields[2]) * 1024 }
}

export async function awaitSyntheticAccounts(readCount, { signal, attempts = 60, intervalMs = 250 } = {}) {
  requireThat(Number.isInteger(attempts) && attempts >= 1 && attempts <= 60
    && Number.isInteger(intervalMs) && intervalMs >= 0 && intervalMs <= 1000, 'Invalid fixture readiness bounds')
  const observations = []
  for (let attempt = 0; attempt < attempts; attempt++) {
    signal?.throwIfAborted()
    const count = await readCount()
    requireThat(Number.isInteger(count) && count >= 0 && count <= 2, 'Unexpected synthetic account count')
    observations.push({ attempt, committed_accounts: count })
    if (count === 2) return observations
    if (attempt + 1 < attempts) await delay(intervalMs, undefined, { signal })
  }
  throw new Error('Both synthetic fixture accounts did not commit within the readiness bound; no login was attempted')
}
