import { afterEach, describe, expect, it, vi } from 'vitest'
import { readAnalysisStream } from './analysisStream'
import { resetSessionRequests } from './client'
import { fixtureEvent, fixtureRunId, fixtureUser } from '../features/analyses/fixtures'

afterEach(() => resetSessionRequests())
const frame = (type: string, value: unknown, id?: string) => `${id ? `id: ${id}\n` : ''}event: ${type}\ndata: ${JSON.stringify(value)}\n\n`
const ready = frame('ready', { cursor: '40' })
function response(text: string, split = false) {
  const bytes = new TextEncoder().encode(text)
  return new Response(new ReadableStream({
    start(controller) {
      if (split) for (const byte of bytes) controller.enqueue(new Uint8Array([byte]))
      else controller.enqueue(bytes)
      controller.close()
    },
  }), { headers: { 'Content-Type': 'text/event-stream' } })
}
describe('protected analysis SSE decoding', () => {
  it('handles arbitrary chunk boundaries, exact 64-bit cursors and duplicates without repeating updates', async () => {
    const after = '9007199254740992', sequence = '9007199254740993'
    const text = frame('ready', { cursor: after })
      + frame('phase', fixtureEvent(sequence), sequence) + frame('phase', fixtureEvent(sequence), sequence)
      + frame('heartbeat', { cursor: sequence }) + frame('end', { cursor: sequence, reason: 'TERMINAL' })
    const fetch = vi.fn(async () => response(text.replace(/\n/g, '\r\n'), true))
    vi.stubGlobal('fetch', fetch)
    const changed = vi.fn(async () => {}), connected = vi.fn()
    await expect(readAnalysisStream(fixtureUser.id, fixtureRunId, after, new AbortController().signal, changed, connected)).resolves.toBe('TERMINAL')
    expect(changed).toHaveBeenCalledExactlyOnceWith(fixtureEvent(sequence))
    expect(connected).toHaveBeenCalledOnce()
    expect(fetch).toHaveBeenCalledWith(`/api/analyses/${fixtureRunId}/events/stream?after=${after}`,
      expect.objectContaining({ credentials: 'same-origin', cache: 'no-store', headers: {
        Accept: 'text/event-stream, application/json', 'X-Expected-User': fixtureUser.id,
      } }))
  })
  it.each([
    ['gap', ready + frame('phase', fixtureEvent('42'), '42'), 'EVENT_HISTORY_GAP'],
    ['foreign run', ready + frame('phase', { ...fixtureEvent(), run_id: fixtureUser.id }, '41'), 'INVALID_RESPONSE'],
    ['private extra fields', ready + frame('phase', { ...fixtureEvent(), report: 'must not be accepted' }, '41'), 'INVALID_RESPONSE'],
    ['id mismatch', ready + frame('phase', fixtureEvent(), '42'), 'INVALID_RESPONSE'],
    ['bad cursor', ready + frame('phase', fixtureEvent('01'), '01'), 'INVALID_RESPONSE'],
    ['oversized buffer', ready + 'data: ' + 'x'.repeat(17000), 'INVALID_RESPONSE'],
    ['unannounced disconnect', ready, 'STREAM_DISCONNECTED'],
  ])('rejects %s without applying guessed progress', async (_title, text, code) => {
    vi.stubGlobal('fetch', vi.fn(async () => response(text)))
    const changed = vi.fn(async () => {})
    await expect(readAnalysisStream(fixtureUser.id, fixtureRunId, '40', new AbortController().signal, changed, () => {}))
      .rejects.toMatchObject({ code })
    expect(changed).not.toHaveBeenCalled()
  })
  it.each(['page', 'session'])('cancels a stalled reader when the %s context is released', async type => {
    const cancel = vi.fn()
    vi.stubGlobal('fetch', vi.fn(async () => new Response(new ReadableStream({ cancel }), { headers: { 'Content-Type': 'text/event-stream' } })))
    const controller = new AbortController()
    const pending = readAnalysisStream(fixtureUser.id, fixtureRunId, '40', controller.signal, async () => {}, () => {})
    const rejected = expect(pending).rejects.toMatchObject({ name: 'AbortError' })
    await vi.waitFor(() => expect(fetch).toHaveBeenCalledOnce())
    if (type === 'page') controller.abort()
    else resetSessionRequests()
    await rejected
    expect(cancel).toHaveBeenCalledOnce()
  })
  it('does not let proxy comments mask a missing valid heartbeat', async () => {
    vi.useFakeTimers()
    let stream!: ReadableStreamDefaultController<Uint8Array>
    const cancel = vi.fn()
    vi.stubGlobal('fetch', vi.fn(async () => new Response(new ReadableStream({
      start(controller) { stream = controller; controller.enqueue(new TextEncoder().encode(ready)) }, cancel,
    }), { headers: { 'Content-Type': 'text/event-stream' } })))
    const pending = readAnalysisStream(fixtureUser.id, fixtureRunId, '40', new AbortController().signal, async () => {}, () => {})
    const rejected = expect(pending).rejects.toMatchObject({ code: 'STREAM_IDLE' })
    await vi.advanceTimersByTimeAsync(0)
    for (let count = 0; count < 2; count++) {
      await vi.advanceTimersByTimeAsync(10_000)
      stream.enqueue(new TextEncoder().encode(': proxy keepalive\n\n'))
      await vi.advanceTimersByTimeAsync(0)
    }
    await vi.advanceTimersByTimeAsync(5001)
    await rejected
    expect(cancel).toHaveBeenCalledOnce()
  })
})
