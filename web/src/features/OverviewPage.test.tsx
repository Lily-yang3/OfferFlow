import { act, cleanup, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { QueryClientProvider } from '@tanstack/react-query'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AppRoutes } from '../App'
import { queryClient, setSession } from '../session'
import { apiError, learningTask, seedUnreadCount, user } from '../test/fixtures'
import type { Overview } from '../api/overview'

const overview: Overview = {
  generated_at: '2026-01-01T12:00:00Z', time_zone: 'Asia/Shanghai', time_zone_confirmed: true, date: '2026-01-01',
  today_start: '2025-12-31T16:00:00Z', today_end: '2026-01-01T16:00:00Z', upcoming_end: '2026-01-07T16:00:00Z',
  total_applications: 105, stages: [{ stage: 'SAVED', count: 100 }, { stage: 'OFFER', count: 5 }],
  today_events: 3, upcoming_interviews: 2, follow_ups: 73, open_tasks: 58,
}
beforeEach(() => { queryClient.clear(); setSession(user); seedUnreadCount(queryClient) })
afterEach(() => { cleanup(); setSession(null); queryClient.clear() })
function mount(path = '/overview') {
  return render(<QueryClientProvider client={queryClient}><MemoryRouter initialEntries={[path]}><AppRoutes /></MemoryRouter></QueryClientProvider>)
}

describe('persisted-data overview', () => {
  it('uses server totals and queries matching time ranges instead of deriving counts from displayed items', async () => {
    const urls: URL[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path === '/api/overview') return Response.json(overview)
      if (path.startsWith('/api/calendar/events?')) { urls.push(new URL(path, 'http://localhost')); return Response.json({ items: [], next_cursor: null }) }
      if (path === '/api/learning/tasks?status=OPEN') return Response.json({ items: [learningTask], next_cursor: null })
      if (path.startsWith('/api/applications?')) { urls.push(new URL(path, 'http://localhost')); return Response.json({ items: [], next_cursor: null }) }
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    expect(await screen.findByText('全部 105 条投递 · 58 项待继续的学习任务')).toBeVisible()
    await waitFor(() => expect(urls).toHaveLength(1))
    expect(urls[0].searchParams.get('from')).toBe(overview.today_start)
    expect(urls[0].searchParams.get('to')).toBe(overview.today_end)
    await events.click(screen.getByRole('link', { name: '近期面试 / 笔试 2 条，查看记录' }))
    await waitFor(() => expect(urls).toHaveLength(2))
    expect(urls[1].searchParams.get('from')).toBe(overview.generated_at)
    expect(urls[1].searchParams.get('to')).toBe(overview.upcoming_end)
    expect(urls[1].searchParams.get('interviews_only')).toBe('true')
    await events.click(screen.getByRole('link', { name: '未完成学习任务 58 条，查看记录' }))
    expect(await screen.findByText(/当前已加载 1 条/)).toBeVisible()
    expect(screen.getByRole('link', { name: '未完成学习任务 58 条，查看记录' })).toBeVisible()
    await events.click(screen.getByRole('link', { name: '到期跟进标记 73 条，查看记录' }))
    await waitFor(() => expect(urls).toHaveLength(3))
    expect(urls[2].searchParams.get('follow_up_by')).toBe('2026-01-01')
    await events.click(screen.getByRole('link', { name: '已获 Offer 5 条投递，查看记录' }))
    expect(await screen.findByLabelText('筛选投递阶段')).toHaveValue('OFFER')
    await waitFor(() => expect(urls).toHaveLength(4))
    expect(urls[3].searchParams.get('stage')).toBe('OFFER')
  })

  it('hides stale totals after a failed refresh instead of displaying old numbers as current', async () => {
    let calls = 0
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path === '/api/overview') return ++calls === 1 ? Response.json(overview) : apiError(503, 'DEPENDENCY_UNAVAILABLE', '服务暂不可用。')
      if (path.startsWith('/api/calendar/events?')) return Response.json({ items: [], next_cursor: null })
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await screen.findByText('全部 105 条投递 · 58 项待继续的学习任务')
    await events.click(screen.getByRole('button', { name: '刷新总览' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('服务暂不可用')
    expect(screen.queryByRole('link', { name: '未完成学习任务 58 条，查看记录' })).not.toBeInTheDocument()
  })

  it('refreshes the visible stable-predicate task list without replacing keys or clearing unrelated cache', async () => {
    let tasks = [learningTask]
    const added = { ...learningTask, id: '88888888-8888-4888-8888-888888888888', title: '刷新后新增的合成任务' }
    queryClient.setQueryData(['calendar-settings', user.id], { retained: true })
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path === '/api/overview') return Response.json({ ...overview, open_tasks: tasks.length })
      if (path === '/api/learning/tasks?status=OPEN') return Response.json({ items: tasks, next_cursor: null })
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount('/overview?section=tasks')
    await screen.findByRole('link', { name: learningTask.title })
    const original = queryClient.getQueryCache().findAll({ queryKey: ['learning-tasks', user.id] }).map((query) => query.queryHash)
    tasks = [learningTask, added]
    await events.click(screen.getByRole('button', { name: '刷新总览' }))
    expect(await screen.findByRole('link', { name: added.title })).toBeVisible()
    expect(screen.getByRole('link', { name: '未完成学习任务 2 条，查看记录' })).toBeVisible()
    expect(queryClient.getQueryCache().findAll({ queryKey: ['learning-tasks', user.id] }).map((query) => query.queryHash)).toEqual(original)
    expect(queryClient.getQueryData(['calendar-settings', user.id])).toEqual({ retained: true })
  })

  it('shows a list refresh failure instead of stale rows and can retry that list', async () => {
    let calls = 0
    const added = { ...learningTask, title: '恢复后读取的合成任务' }
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path === '/api/overview') return Response.json({ ...overview, open_tasks: 1 })
      if (path === '/api/learning/tasks?status=OPEN') {
        calls++
        return calls === 2 ? apiError(503, 'DEPENDENCY_UNAVAILABLE', '任务列表暂不可用。')
          : Response.json({ items: [calls === 1 ? learningTask : added], next_cursor: null })
      }
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount('/overview?section=tasks')
    await screen.findByRole('link', { name: learningTask.title })
    await events.click(screen.getByRole('button', { name: '刷新总览' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('任务列表暂不可用')
    expect(screen.queryByRole('link', { name: learningTask.title })).not.toBeInTheDocument()
    await events.click(screen.getByRole('button', { name: '重新加载' }))
    expect(await screen.findByRole('link', { name: added.title })).toBeVisible()
  })

  it('does not restore the old owner list when a refresh completes after an account switch', async () => {
    const other = { ...user, id: '99999999-9999-4999-8999-999999999999', username: 'demo-b', display_name: '合成账号 B' }
    const otherTask = { ...learningTask, title: '另一账号自己的任务' }
    let finishOld!: (response: Response) => void
    const oldResponse = new Promise<Response>((resolve) => { finishOld = resolve })
    let oldCalls = 0
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      const owner = new Headers(init?.headers).get('X-Expected-User')
      if (path === '/api/overview') return Response.json({ ...overview, open_tasks: 1 })
      if (path === '/api/learning/tasks?status=OPEN') {
        if (owner === other.id) return Response.json({ items: [otherTask], next_cursor: null })
        return ++oldCalls === 1 ? Response.json({ items: [learningTask], next_cursor: null }) : oldResponse
      }
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount('/overview?section=tasks')
    await screen.findByRole('link', { name: learningTask.title })
    await events.click(screen.getByRole('button', { name: '刷新总览' }))
    await waitFor(() => expect(oldCalls).toBe(2))
    await act(async () => { setSession(other) })
    await screen.findByRole('link', { name: otherTask.title })
    await act(async () => { finishOld(Response.json({ items: [learningTask], next_cursor: null })); await oldResponse })
    expect(screen.getByRole('link', { name: otherTask.title })).toBeVisible()
    expect(screen.queryByRole('link', { name: learningTask.title })).not.toBeInTheDocument()
    expect(queryClient.getQueryCache().findAll({ predicate: (query) => query.queryKey[1] === user.id })).toHaveLength(0)
  })

  it('does not retain private overview data after an expired session', async () => {
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path === '/api/overview') return apiError(401, 'UNAUTHENTICATED', '登录已失效。')
      if (path === '/api/health') return Response.json({ status: 'UP' })
      throw new Error(`Unexpected request: ${path}`)
    }))
    mount()
    expect(await screen.findByRole('heading', { name: '登录本地工作台' })).toBeVisible()
    await act(async () => { await Promise.resolve() })
    expect(queryClient.getQueryData(['overview', user.id])).toBeUndefined()
  })
})
