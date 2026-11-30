import { act, render, screen } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { describe, expect, it, vi } from 'vitest'
import { BackendHealth } from './BackendHealth'

describe('backend health feedback', () => {
  it('shows loading until the backend confirms it is ready', async () => {
    let respond: (response: Response) => void = () => {
      throw new Error('The request has not started.')
    }
    vi.stubGlobal(
      'fetch',
      vi.fn(() => new Promise<Response>((resolve) => { respond = resolve })),
    )

    render(<BackendHealth />)

    expect(screen.getByRole('status')).toHaveTextContent('正在连接后端')
    expect(screen.getByRole('button', { name: '检查中…' })).toBeDisabled()

    await act(async () => { respond(Response.json({ status: 'UP' })) })

    expect(await screen.findByText('后端已连接')).toHaveAttribute('role', 'status')
    expect(screen.getByRole('button', { name: '重新检查' })).toBeEnabled()
  })

  it('shows HTTP failure and can retry the actual health request', async () => {
    const fetchHealth = vi.fn()
      .mockResolvedValueOnce(new Response(null, { status: 503 }))
      .mockResolvedValueOnce(Response.json({ status: 'UP' }))
    vi.stubGlobal('fetch', fetchHealth)
    const user = userEvent.setup()

    render(<BackendHealth />)

    expect(await screen.findByRole('alert')).toHaveTextContent('HTTP 503')

    await user.click(screen.getByRole('button', { name: '重新检查' }))

    expect(await screen.findByText('后端已连接')).toHaveAttribute('role', 'status')
    expect(fetchHealth).toHaveBeenCalledTimes(2)
  })

  it.each([
    { name: 'missing status', response: () => Response.json({ ok: true }), message: '数据格式无效' },
    { name: 'invalid JSON', response: () => new Response('<html>Not JSON</html>'), message: '数据格式无效' },
    { name: 'unhealthy status', response: () => Response.json({ status: 'DOWN' }), message: '后端尚未就绪' },
  ])('does not present $name as a healthy connection', async ({ response, message }) => {
    vi.stubGlobal('fetch', vi.fn().mockResolvedValue(response()))

    render(<BackendHealth />)

    expect(await screen.findByRole('alert')).toHaveTextContent(message)
    expect(screen.queryByText('后端已连接')).not.toBeInTheDocument()
  })

  it('explains a network failure without presenting a successful connection', async () => {
    vi.stubGlobal('fetch', vi.fn().mockRejectedValue(new TypeError('Failed to fetch')))

    render(<BackendHealth />)

    expect(await screen.findByRole('alert')).toHaveTextContent('请检查网络和本地服务')
    expect(screen.queryByText('后端已连接')).not.toBeInTheDocument()
  })

  it('aborts a slow request and explains the timeout', async () => {
    vi.useFakeTimers()
    vi.stubGlobal(
      'fetch',
      vi.fn((_input: RequestInfo | URL, init?: RequestInit) =>
        new Promise<Response>((_resolve, reject) => {
          init?.signal?.addEventListener(
            'abort',
            () => reject(new DOMException('Aborted', 'AbortError')),
            { once: true },
          )
        }),
      ),
    )

    render(<BackendHealth />)

    await act(async () => { await vi.advanceTimersByTimeAsync(8_000) })

    expect(screen.getByRole('alert')).toHaveTextContent('连接超时（8 秒）')
    expect(screen.getByRole('button', { name: '重新检查' })).toBeEnabled()
  })

  it('cancels the request when the component unmounts', () => {
    let requestSignal: AbortSignal | null | undefined
    vi.stubGlobal(
      'fetch',
      vi.fn((_input: RequestInfo | URL, init?: RequestInit) => {
        requestSignal = init?.signal
        return new Promise<Response>(() => {})
      }),
    )
    const { unmount } = render(<BackendHealth />)

    unmount()

    expect(requestSignal?.aborted).toBe(true)
  })
})
