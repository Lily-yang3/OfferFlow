import { afterEach, describe, expect, it, vi } from 'vitest'
import { api, resetSessionRequests } from './client'
import { apiError, application, user } from '../test/fixtures'
import { HEALTH_INVALIDATED } from './health'

afterEach(() => resetSessionRequests())

const create = { company_name: 'Synthetic company', job_title: 'Backend', stage: 'SAVED' as const, jd_content: '', resume_content: '' }

describe('typed API transport', () => {
  it('distinguishes an expired session from an unavailable service', async () => {
    vi.stubGlobal('fetch', vi.fn()
      .mockResolvedValueOnce(apiError(401, 'UNAUTHENTICATED', '请登录。'))
      .mockResolvedValueOnce(apiError(503, 'DEPENDENCY_UNAVAILABLE', '服务暂不可用。')))
    expect(await api.me()).toBeNull()
    await expect(api.me()).rejects.toMatchObject({ status: 503, code: 'DEPENDENCY_UNAVAILABLE' })
  })

  it('does not present malformed successful responses as valid user data', async () => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(Response.json({ ok: true })))
    await expect(api.me()).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
  })

  it('gets fresh CSRF for each write and preserves caller idempotency and expected identity', async () => {
    const fetcher = vi.fn()
      .mockResolvedValueOnce(Response.json({ header_name: 'X-CSRF-TOKEN', token: 'first-token' }))
      .mockResolvedValueOnce(Response.json({ id: application.id }, { status: 201 }))
      .mockResolvedValueOnce(Response.json({ header_name: 'X-CSRF-TOKEN', token: 'rotated-token' }))
      .mockResolvedValueOnce(Response.json({ id: application.id }, { status: 201 }))
    vi.stubGlobal('fetch', fetcher)
    const key = crypto.randomUUID()
    await api.createApplication(user.id, create, key)
    await api.createApplication(user.id, create, key)
    for (const [index, token] of [[1, 'first-token'], [3, 'rotated-token']] as const) {
      const init: RequestInit = fetcher.mock.calls[index][1]
      const headers = new Headers(init.headers)
      expect(init.credentials).toBe('same-origin')
      expect(headers.get('X-CSRF-TOKEN')).toBe(token)
      expect(headers.get('X-Expected-User')).toBe(user.id)
      expect(headers.get('Idempotency-Key')).toBe(key)
    }
  })

  it('cancels a pending draft before POST when the session changes during CSRF acquisition', async () => {
    let respond: (response: Response) => void = () => { throw new Error('CSRF has not started') }
    const fetcher = vi.fn(() => new Promise<Response>((resolve) => { respond = resolve }))
    vi.stubGlobal('fetch', fetcher)
    const pending = api.createApplication(user.id, create, crypto.randomUUID())
    const rejected = expect(pending).rejects.toMatchObject({ name: 'AbortError' })
    resetSessionRequests()
    respond(Response.json({ header_name: 'X-CSRF-TOKEN', token: 'old-token' }))
    await rejected
    expect(fetcher).toHaveBeenCalledTimes(1)
  })

  it('exposes an uncertain network failure rather than an invented successful write', async () => {
    vi.stubGlobal('fetch', vi.fn()
      .mockResolvedValueOnce(Response.json({ header_name: 'X-CSRF-TOKEN', token: 'test-token' }))
      .mockRejectedValueOnce(new TypeError('network disconnected')))
    await expect(api.createApplication(user.id, create, crypto.randomUUID()))
      .rejects.toMatchObject({ status: 0, code: 'NETWORK_ERROR' })
  })

  it('invalidates a previous health result even when a failed proxy returns HTML', async () => {
    const listener = vi.fn()
    window.addEventListener(HEALTH_INVALIDATED, listener)
    try {
      vi.stubGlobal('fetch', vi.fn().mockResolvedValue(new Response('<html>Unavailable</html>', { status: 503 })))
      await expect(api.me()).rejects.toMatchObject({ status: 503, code: 'DEPENDENCY_UNAVAILABLE' })
      expect(listener).toHaveBeenCalledOnce()
    } finally { window.removeEventListener(HEALTH_INVALIDATED, listener) }
  })
})
