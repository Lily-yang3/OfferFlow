import { act, cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { QueryClientProvider } from '@tanstack/react-query'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AppRoutes } from '../App'
import { queryClient, setSession } from '../session'
import { application, apiError, seedUnreadCount, user } from '../test/fixtures'
import { MetadataEditor } from './ApplicationForms'

beforeEach(() => {
  queryClient.clear()
  setSession(user)
  seedUnreadCount(queryClient)
})
afterEach(() => {
  cleanup()
  setSession(null)
  queryClient.clear()
})

function mount(path = '/applications') {
  return render(<QueryClientProvider client={queryClient}><MemoryRouter initialEntries={[path]}><AppRoutes /></MemoryRouter></QueryClientProvider>)
}
function csrf() { return Response.json({ header_name: 'X-CSRF-TOKEN', token: 'synthetic-token' }) }

describe('business UI flows', () => {
  it('shows login failures and only opens the board after a real successful response', async () => {
    setSession(null)
    let attempts = 0
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path === '/api/health') return Response.json({ status: 'UP' })
      if (path === '/api/notifications/unread-count') return Response.json({ unread_count: 0, checked_at: application.created_at })
      if (path === '/api/auth/csrf') return csrf()
      if (path === '/api/auth/login') {
        attempts += 1
        return attempts === 1 ? apiError(401, 'INVALID_CREDENTIALS', '账号或密码不正确。') : Response.json(user)
      }
      if (path === '/api/applications') return Response.json({ items: [], next_cursor: null })
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount('/login')
    await events.type(screen.getByLabelText('密码'), 'synthetic-test-password')
    await events.click(screen.getByRole('button', { name: '进入工作台' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('账号或密码不正确')
    expect(screen.queryByRole('heading', { name: '我的投递' })).not.toBeInTheDocument()
    await events.click(screen.getByRole('button', { name: '进入工作台' }))
    expect(await screen.findByRole('heading', { name: '我的投递' })).toBeVisible()
  })

  it('rolls an optimistic stage change back when the write conflicts', async () => {
    let respond: (response: Response) => void = () => { throw new Error('PATCH has not started') }
    const fetcher = vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/auth/csrf') return csrf()
      if (path === '/api/applications') return Response.json({ items: [application], next_cursor: null })
      if (path === `/api/applications/${application.id}` && init?.method === 'PATCH') {
        return new Promise<Response>((resolve) => { respond = resolve })
      }
      throw new Error(`Unexpected request: ${path}`)
    })
    vi.stubGlobal('fetch', fetcher)
    const events = userEvent.setup()
    mount()
    await events.selectOptions(await screen.findByLabelText(`${application.company_name}的阶段`), 'OFFER')
    await waitFor(() => expect(fetcher).toHaveBeenCalledWith(`/api/applications/${application.id}`, expect.objectContaining({ method: 'PATCH' })))
    expect(within(screen.getByRole('region', { name: '已获 Offer' })).getByText(application.company_name)).toBeVisible()
    await act(async () => { respond(apiError(409, 'VERSION_CONFLICT', '数据版本已变化。')) })
    expect(await screen.findByRole('alert')).toHaveTextContent('数据版本已变化')
    await waitFor(() => expect(screen.getByLabelText(`${application.company_name}的阶段`)).toHaveValue('SAVED'))
    expect(within(screen.getByRole('region', { name: '待投递' })).getByText(application.company_name)).toBeVisible()
  })

  it('updates a warm detail cache and invalidates stage history after moving a card', async () => {
    const updated = { ...application, stage: 'SUBMITTED' as const, version: 1 }
    let current = application
    const detailKey = ['application', user.id, application.id]
    const historyKey = ['history', user.id, application.id]
    queryClient.setQueryData(detailKey, application)
    queryClient.setQueryData(historyKey, {
      pages: [{ items: [{ application_version: 0, from_stage: null, to_stage: application.stage, changed_at: application.created_at }], next_before: null }],
      pageParams: [-1],
    })
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/auth/csrf') return csrf()
      if (path === '/api/applications') return Response.json({ items: [current], next_cursor: null })
      if (path === `/api/applications/${application.id}` && init?.method === 'PATCH') {
        current = updated
        return Response.json(updated)
      }
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await events.selectOptions(await screen.findByLabelText(`${application.company_name}的阶段`), 'SUBMITTED')
    await waitFor(() => expect(queryClient.getQueryData(detailKey)).toEqual(updated))
    await waitFor(() => expect(queryClient.getQueryState(historyKey)?.isInvalidated).toBe(true))
    await waitFor(() => expect(screen.getByLabelText(`${application.company_name}的阶段`)).toBeEnabled())
  })

  it('reuses the create key after an uncertain failure and refuses to silently create changed content', async () => {
    const keys: (string | null)[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/auth/csrf') return csrf()
      if (path === '/api/applications' && init?.method === 'POST') {
        keys.push(new Headers(init.headers).get('Idempotency-Key'))
        throw new TypeError('Synthetic disconnect')
      }
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount('/applications/new')
    await events.type(await screen.findByLabelText('公司名称'), 'Synthetic company')
    await events.type(screen.getByLabelText('岗位名称'), 'Backend intern')
    await events.click(screen.getByRole('button', { name: '创建投递' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('提交可能已保存')
    await events.click(screen.getByRole('button', { name: '创建投递' }))
    await waitFor(() => expect(keys).toHaveLength(2))
    expect(keys[0]).toBeTruthy()
    expect(keys[1]).toBe(keys[0])
    await events.type(screen.getByLabelText('公司名称'), ' changed')
    await events.click(screen.getByRole('button', { name: '创建投递' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('上次提交结果尚未确认')
    expect(keys).toHaveLength(2)
  })

  it('keeps unsaved form input after a version conflict instead of silently adopting a newer version', async () => {
    const saved = vi.fn()
    const bodies: string[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/auth/csrf') return csrf()
      if (path === `/api/applications/${application.id}` && init?.method === 'PUT') {
        if (typeof init.body !== 'string') throw new Error('Expected JSON body')
        bodies.push(init.body)
        return apiError(409, 'VERSION_CONFLICT', '数据版本已变化。')
      }
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    render(<QueryClientProvider client={queryClient}><MetadataEditor application={application} owner={user.id} onSaved={saved} onCancel={vi.fn()} /></QueryClientProvider>)
    await events.type(screen.getByLabelText('投递备注（选填）'), 'Keep this draft')
    await events.click(screen.getByRole('button', { name: '保存修改' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('表单输入仍保留')
    expect(screen.getByLabelText('投递备注（选填）')).toHaveValue('Keep this draft')
    expect(JSON.parse(bodies[0]).version).toBe(0)
    expect(saved).not.toHaveBeenCalled()
  })

  it('clears private caches and returns to login after logout', async () => {
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path === '/api/auth/csrf') return csrf()
      if (path === '/api/health') return Response.json({ status: 'UP' })
      if (path === '/api/auth/logout') return new Response(null, { status: 204 })
      if (path === '/api/applications') return Response.json({ items: [application], next_cursor: null })
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await screen.findByText(application.company_name)
    await events.click(screen.getByRole('button', { name: '退出登录' }))
    expect(await screen.findByRole('heading', { name: '登录本地工作台' })).toBeVisible()
    expect(queryClient.getQueryData(['applications', user.id, '', ''])).toBeUndefined()
    expect(screen.queryByText(application.company_name)).not.toBeInTheDocument()
    expect(queryClient.getMutationCache().getAll()).toHaveLength(0)
  })

  it('does not restore an optimistic private cache after a session-expiry redirect', async () => {
    let listReads = 0
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/auth/csrf') return csrf()
      if (path === '/api/health') return Response.json({ status: 'UP' })
      if (path === '/api/applications') {
        listReads += 1
        return Response.json({ items: [application], next_cursor: null })
      }
      if (path === `/api/applications/${application.id}` && init?.method === 'PATCH') return apiError(401, 'UNAUTHENTICATED', '请重新登录。')
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await events.selectOptions(await screen.findByLabelText(`${application.company_name}的阶段`), 'OFFER')
    expect(await screen.findByRole('heading', { name: '登录本地工作台' })).toBeVisible()
    expect(queryClient.getQueryData(['applications', user.id, '', ''])).toBeUndefined()
    expect(queryClient.getQueryCache().getAll().some((query) => query.queryKey[0] !== 'session')).toBe(false)
    expect(listReads).toBe(1)
  })

  it('discards the previous account draft when another session becomes active', async () => {
    const events = userEvent.setup()
    mount('/applications/new')
    await events.type(await screen.findByLabelText('公司名称'), 'Private draft of account A')
    await act(async () => setSession({ ...user, id: '44444444-4444-4444-8444-444444444444', username: 'demo-b', display_name: '合成账号 B' }))
    expect(await screen.findByText('合成账号 B')).toBeVisible()
    expect(screen.getByLabelText('公司名称')).toHaveValue('')
  })

  it('shows copy-format hints without trimming or blocking a password and supports visibility toggling', async () => {
    setSession(null)
    const submitted: string[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/health') return Response.json({ status: 'UP' })
      if (path === '/api/auth/csrf') return csrf()
      if (path === '/api/auth/login') {
        submitted.push(new URLSearchParams(String(init?.body)).get('password')!)
        return apiError(401, 'INVALID_CREDENTIALS', '账号或密码不正确。')
      }
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount('/login')
    const value = ' `synthetic-password` '
    await events.type(screen.getByLabelText('密码'), value)
    expect(screen.getByText(/密码两端含空白/)).toBeVisible()
    expect(screen.getByLabelText('密码')).toHaveAttribute('type', 'password')
    await events.click(screen.getByRole('button', { name: '显示密码' }))
    expect(screen.getByLabelText('密码')).toHaveAttribute('type', 'text')
    expect(screen.getByLabelText('密码')).toHaveValue(value)
    await events.click(screen.getByRole('button', { name: '隐藏密码' }))
    await events.click(screen.getByRole('button', { name: '进入工作台' }))
    await screen.findByText('账号或密码不正确。')
    expect(submitted).toEqual([value])
  })

  it('explains unavailable login and CSRF failure differently without losing the password', async () => {
    setSession(null)
    let attempts = 0
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path === '/api/health') return Response.json({ status: 'UP' })
      if (path === '/api/auth/csrf') return csrf()
      if (path === '/api/auth/login') {
        attempts += 1
        return attempts === 1 ? apiError(503, 'DEPENDENCY_UNAVAILABLE', '登录服务暂不可用。')
          : apiError(403, 'CSRF_INVALID', '请求校验失败。')
      }
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount('/login')
    await events.type(screen.getByLabelText('密码'), 'synthetic-password')
    await events.click(screen.getByRole('button', { name: '进入工作台' }))
    expect(await screen.findByText(/这不是密码错误/)).toBeVisible()
    expect(screen.getByLabelText('密码')).toHaveValue('synthetic-password')
    await events.click(screen.getByRole('button', { name: '进入工作台' }))
    expect(await screen.findByText(/安全校验已失效/)).toBeVisible()
    expect(attempts).toBe(2)
    expect(screen.getByLabelText('密码')).toHaveValue('synthetic-password')
  })
})
