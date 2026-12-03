import { act, cleanup, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { QueryClientProvider } from '@tanstack/react-query'
import { Link, MemoryRouter } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AppRoutes } from './App'
import { queryClient, setSession } from './session'
import { seedUnreadCount, user } from './test/fixtures'

const imports = vi.hoisted(() => {
  let release!: () => void
  const ready = new Promise<void>((resolve) => { release = resolve })
  return { ready, release, board: vi.fn(), calendar: vi.fn() }
})

vi.mock('./features/ApplicationBoard', async () => {
  imports.board()
  await imports.ready
  return vi.importActual<typeof import('./features/ApplicationBoard')>('./features/ApplicationBoard')
})
vi.mock('./features/calendar/CalendarPage', () => {
  imports.calendar()
  throw new TypeError('Synthetic route chunk failure')
})

const otherUser = { ...user, id: '44444444-4444-4444-8444-444444444444', username: 'demo-b', display_name: '合成账号 B' }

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

function mount(path: string) {
  return render(<QueryClientProvider client={queryClient}><MemoryRouter initialEntries={[path]}>
    <Link to="/applications/new?from=check#draft">只更改查询参数和锚点</Link>
    <AppRoutes />
  </MemoryRouter></QueryClientProvider>)
}

describe('route loading boundaries (not browser request measurements)', () => {
  it('defers private code until authenticated and cannot restore a late page after logout', async () => {
    setSession(null)
    const owners: (string | null)[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/health') return Response.json({ status: 'UP' })
      if (path === '/api/auth/csrf') return Response.json({ header_name: 'X-CSRF-TOKEN', token: 'synthetic-token' })
      if (path === '/api/auth/logout') return new Response(null, { status: 204 })
      if (path === '/api/notifications/unread-count') return Response.json({ unread_count: 0, checked_at: '2026-01-01T12:00:00Z' })
      if (path === '/api/applications') {
        owners.push(new Headers(init?.headers).get('X-Expected-User'))
        return Response.json({ items: [], next_cursor: null })
      }
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount('/applications')
    await screen.findByRole('heading', { name: '登录本地工作台' })
    expect(imports.board).not.toHaveBeenCalled()
    await act(async () => setSession(user))
    const loading = await screen.findByText('正在加载页面…')
    expect(loading).toHaveAttribute('role', 'status')
    expect(loading.closest('[aria-busy="true"]')).toBeNull()
    expect(imports.board).toHaveBeenCalledOnce()
    await events.click(screen.getByRole('button', { name: '退出登录' }))
    await screen.findByRole('heading', { name: '登录本地工作台' })
    await act(async () => { imports.release(); await imports.ready })
    expect(screen.queryByRole('heading', { name: '我的投递' })).not.toBeInTheDocument()
    expect(owners).toEqual([])
    expect(queryClient.getQueryCache().getAll().some((query) => query.queryKey[0] !== 'session')).toBe(false)
    await act(async () => setSession(otherUser))
    await screen.findByRole('heading', { name: '我的投递' })
    await waitFor(() => expect(owners).toEqual([otherUser.id]))
    expect(screen.getByText(otherUser.display_name)).toBeVisible()
    expect(imports.board).toHaveBeenCalledOnce()
  })

  it('keeps a real import rejection explicit without retrying, and lets another route open', async () => {
    const report = vi.spyOn(console, 'error').mockImplementation(() => {})
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path === '/api/learning/tasks?status=OPEN') return Response.json({ items: [], next_cursor: null })
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount('/calendar')
    expect(await screen.findByRole('heading', { name: '页面暂时无法加载' })).toBeVisible()
    expect(screen.getByRole('alert')).toHaveTextContent('页面代码加载失败')
    expect(screen.getByRole('button', { name: '重新加载此页' })).toBeEnabled()
    expect(screen.getByRole('button', { name: '退出登录' })).toBeEnabled()
    expect(screen.getByText(/没有自动刷新或重试/)).toBeVisible()
    expect(imports.calendar).toHaveBeenCalledOnce()
    expect(report).toHaveBeenCalled()
    await events.click(screen.getByRole('link', { name: '问题与学习' }))
    expect(await screen.findByRole('heading', { name: '问题与学习' })).toBeVisible()
    expect(screen.queryByRole('heading', { name: '页面暂时无法加载' })).not.toBeInTheDocument()
    expect(imports.calendar).toHaveBeenCalledOnce()
  })

  it('preserves drafts across same-owner rerenders and query changes, but clears them on account change', async () => {
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path === '/api/notifications/unread-count') return Response.json({ unread_count: 0, checked_at: '2026-01-01T12:00:00Z' })
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount('/applications/new')
    await events.type(await screen.findByLabelText('公司名称'), 'Private unsaved draft')
    await act(async () => setSession({ ...user, display_name: '同一账号的新显示名' }))
    await events.click(screen.getByRole('link', { name: '只更改查询参数和锚点' }))
    act(() => { window.dispatchEvent(new Event('vite:preloadError')) })
    expect(screen.getByLabelText('公司名称')).toHaveValue('Private unsaved draft')
    await act(async () => setSession(otherUser))
    await waitFor(() => expect(screen.getByLabelText('公司名称')).toHaveValue(''))
  })

  it('retains the current owner recovery metadata at bootstrap but clears other accounts and a later session switch outside plans', async () => {
    const own = `offerflow:private:${user.id}:plans:submissions:synthetic-operation`
    const foreign = `offerflow:private:${otherUser.id}:plans:submissions:synthetic-operation`
    window.sessionStorage.setItem(own, 'synthetic original operation metadata')
    window.sessionStorage.setItem(foreign, 'synthetic foreign operation metadata')
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path === '/api/health') return Response.json({ status: 'UP' })
      if (path === '/api/notifications/unread-count') return Response.json({ unread_count: 0, checked_at: '2026-01-01T12:00:00Z' })
      throw new Error(`Unexpected request: ${path}`)
    }))
    mount('/applications/new')
    await screen.findByLabelText('公司名称')
    expect(window.sessionStorage.getItem(own)).toBe('synthetic original operation metadata')
    expect(window.sessionStorage.getItem(foreign)).toBeNull()
    await act(async () => setSession(otherUser))
    await screen.findByText(otherUser.display_name)
    expect(window.sessionStorage.getItem(own)).toBeNull()
    expect(window.sessionStorage.getItem(foreign)).toBeNull()
  })
})
