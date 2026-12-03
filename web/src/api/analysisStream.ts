import { z } from 'zod'
import { ApiError, ownedStream, query } from './client'
import { analysisEvent, eventCursor } from './analyses'
import type { AnalysisEvent } from './analyses'

const checkpoint = z.strictObject({ cursor: eventCursor })
const ending = z.strictObject({ cursor: eventCursor, reason: z.enum(['TERMINAL', 'RENEW']) })
const failure = z.strictObject({
  code: z.enum(['EVENT_HISTORY_GAP', 'EVENT_CURSOR_AHEAD', 'NOT_FOUND', 'UNAUTHENTICATED', 'SESSION_CHANGED', 'STREAM_UNAVAILABLE']),
  request_id: z.uuid(),
})
const invalid = () => new ApiError(200, 'INVALID_RESPONSE', '实时事件格式或上下文不符，已停止合并；请重新读取运行快照。')
const gap = () => new ApiError(409, 'EVENT_HISTORY_GAP', '实时事件不连续，需要重新读取权威快照。')

export async function readAnalysisStream(owner: string, run: string, after: string, signal: AbortSignal,
  changed: (event: AnalysisEvent) => Promise<void>, connected: () => void, heartbeat: () => void = () => {}): Promise<'TERMINAL' | 'RENEW'> {
  if (!eventCursor.safeParse(after).success) throw invalid()
  const controller = new AbortController()
  const { body, signal: combined } = await ownedStream(owner, `/analyses/${run}/events/stream${query({ after })}`,
    AbortSignal.any([signal, controller.signal]))
  const reader = body.getReader()
  const decoder = new TextDecoder('utf-8', { fatal: true })
  let buffer = '', cursor = after, ready = false
  let timeout: ReturnType<typeof window.setTimeout>
  const arm = () => {
    window.clearTimeout(timeout)
    timeout = window.setTimeout(() => controller.abort(new ApiError(0, 'STREAM_IDLE', '实时连接未收到心跳，正在核对快照。')), 25_000)
  }
  arm()
  try {
    while (true) {
      combined.throwIfAborted()
      let abort: () => void = () => {}
      let chunk: ReadableStreamReadResult<Uint8Array>
      try {
        chunk = await Promise.race([reader.read(), new Promise<never>((_resolve, reject) => {
          abort = () => reject(combined.reason)
          combined.addEventListener('abort', abort, { once: true })
          if (combined.aborted) abort()
        })])
      } finally { combined.removeEventListener('abort', abort) }
      combined.throwIfAborted()
      if (chunk.done) throw new ApiError(0, 'STREAM_DISCONNECTED', '实时连接已断开；恢复时先读取快照，不会重新创建任务。')
      try { buffer = (buffer + decoder.decode(chunk.value, { stream: true })).replace(/\r\n/g, '\n') }
      catch (error) { if (error instanceof TypeError) throw invalid(); throw error }
      let boundary: number
      while ((boundary = buffer.indexOf('\n\n')) >= 0) {
        const raw = buffer.slice(0, boundary)
        buffer = buffer.slice(boundary + 2)
        if (raw.length > 16_384) throw invalid()
        const fields = new Map<string, string>()
        for (const line of raw.split('\n')) {
          if (!line || line.startsWith(':')) continue
          const colon = line.indexOf(':')
          const key = line.slice(0, colon)
          if (colon < 1 || !['event', 'id', 'data'].includes(key) || fields.has(key)) throw invalid()
          fields.set(key, line.slice(colon + 1).replace(/^ /, ''))
        }
        if (!fields.size) continue
        let payload: unknown
        try { payload = JSON.parse(fields.get('data') ?? '') }
        catch (error) { if (error instanceof SyntaxError) throw invalid(); throw error }
        const type = fields.get('event')
        if (type !== 'phase' && fields.has('id')) throw invalid()
        if (type === 'ready' || type === 'heartbeat') {
          const value = checkpoint.safeParse(payload)
          if (!value.success || value.data.cursor !== cursor || (type === 'ready' ? ready : !ready)) throw invalid()
          arm()
          if (type === 'ready') { ready = true; connected() }
          else heartbeat()
        } else if (type === 'phase') {
          const value = analysisEvent.safeParse(payload)
          if (!ready || !value.success || value.data.run_id !== run || value.data.sequence !== fields.get('id')) throw invalid()
          if (BigInt(value.data.sequence) <= BigInt(cursor)) continue
          if (BigInt(value.data.sequence) !== BigInt(cursor) + 1n) throw gap()
          arm()
          cursor = value.data.sequence
          await changed(value.data)
          combined.throwIfAborted()
        } else if (type === 'end') {
          const value = ending.safeParse(payload)
          if (!ready || !value.success) throw invalid()
          if (value.data.cursor !== cursor) throw gap()
          return value.data.reason
        } else if (type === 'reset' || type === 'revoked' || type === 'error') {
          const value = failure.safeParse(payload)
          if (!value.success) throw invalid()
          const { code, request_id } = value.data
          if (type === 'reset' && !['EVENT_HISTORY_GAP', 'EVENT_CURSOR_AHEAD'].includes(code)
            || type === 'revoked' && !['NOT_FOUND', 'UNAUTHENTICATED', 'SESSION_CHANGED'].includes(code)
            || type === 'error' && code !== 'STREAM_UNAVAILABLE') throw invalid()
          throw new ApiError(type === 'reset' ? 409 : type === 'error' ? 503 : code === 'NOT_FOUND' ? 404 : 401,
            code, type === 'reset' ? '历史不可连续恢复，必须重新读取快照。' : '实时读取已停止，请核对登录、来源与服务状态。', request_id)
        } else throw invalid()
      }
      if (buffer.length > 16_384) throw invalid()
    }
  } catch (error) {
    combined.throwIfAborted()
    if (error instanceof TypeError) throw new ApiError(0, 'NETWORK_ERROR', '实时连接中断；不会自动重试业务任务。')
    throw error
  } finally {
    window.clearTimeout(timeout!)
    controller.abort()
    try { await reader.cancel() }
    catch (error) {
      if (error !== combined.reason && !(error instanceof TypeError)
        && !(error instanceof DOMException && error.name === 'AbortError')) throw error
    }
    reader.releaseLock()
  }
}
