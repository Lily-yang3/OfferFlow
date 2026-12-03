import { act, cleanup, fireEvent, render, screen, waitFor } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { QueryClientProvider } from '@tanstack/react-query'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AppRoutes } from '../../App'
import { queryClient, setSession } from '../../session'
import { apiError, learningTask, question, seedUnreadCount, user } from '../../test/fixtures'

const csrf = () => Response.json({ header_name: 'X-CSRF-TOKEN', token: 'synthetic-token' })
const empty = () => Response.json({ items: [], next_cursor: null })
beforeEach(() => { queryClient.clear(); setSession(user); seedUnreadCount(queryClient) })
afterEach(() => { cleanup(); setSession(null); queryClient.clear() })
function mount(path: string) {
  return render(<QueryClientProvider client={queryClient}><MemoryRouter initialEntries={[path]}><AppRoutes /></MemoryRouter></QueryClientProvider>)
}

describe('learning records and real-response UI transitions, not layout', () => {
  it('preserves original-answer whitespace and reuses the create key after an uncertain result', async () => {
    const requests: { body: Record<string, unknown>; key: string | null }[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/applications') return empty()
      if (path === '/api/auth/csrf') return csrf()
      if (path === '/api/learning/questions' && init?.method === 'POST') {
        requests.push({ body: JSON.parse(String(init.body)), key: new Headers(init.headers).get('Idempotency-Key') })
        throw new TypeError('Synthetic disconnection')
      }
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount('/learning/questions/new')
    await events.type(await screen.findByLabelText('问题原文'), 'Synthetic question')
    fireEvent.change(screen.getByLabelText(/当时的回答/), { target: { value: question.original_answer } })
    await events.click(screen.getByRole('button', { name: '保存原记录' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('提交可能已保存')
    await events.click(screen.getByRole('button', { name: '保存原记录' }))
    await waitFor(() => expect(requests).toHaveLength(2))
    expect(requests[0].body.original_answer).toBe(question.original_answer)
    expect(requests[0].key).toBeTruthy()
    expect(requests[1].key).toBe(requests[0].key)
    await events.type(screen.getByLabelText('问题原文'), ' changed')
    await events.click(screen.getByRole('button', { name: '保存原记录' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('上次提交结果尚未确认')
    expect(requests).toHaveLength(2)
  })

  it('keeps revision drafts and their original version until explicit conflict reload', async () => {
    const bodies: { version: number; answer: string }[] = []
    let reads = 0
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/auth/csrf') return csrf()
      if (path === `/api/learning/questions/${question.id}`) return Response.json({ ...question, version: reads++ ? 1 : 0 })
      if (path === `/api/learning/questions/${question.id}/answers`) {
        if (init?.method === 'POST') {
          bodies.push(JSON.parse(String(init.body)))
          return apiError(409, 'VERSION_CONFLICT', '版本已经变化。')
        }
        return Response.json({ items: [], next_before: null })
      }
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount(`/learning/questions/${question.id}`)
    await events.click(await screen.findByRole('button', { name: '＋ 追加修订' }))
    await events.type(screen.getByLabelText('我的修订答案'), 'Keep this answer')
    await events.click(screen.getByRole('button', { name: '保存为新修订' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('表单输入仍保留')
    expect(screen.getByLabelText('我的修订答案')).toHaveValue('Keep this answer')
    expect(bodies[0].version).toBe(0)
    await events.click(screen.getByRole('button', { name: '放弃此草稿，载入最新版本' }))
    await waitFor(() => expect(screen.getByLabelText('我的修订答案')).toHaveValue(''))
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    await events.type(screen.getByLabelText('我的修订答案'), 'New revision')
    await events.click(screen.getByRole('button', { name: '保存为新修订' }))
    await waitFor(() => expect(bodies).toHaveLength(2))
    expect(bodies[1].version).toBe(1)
    expect(screen.getByRole('heading', { name: '当时的回答' }).nextElementSibling?.textContent).toBe(question.original_answer)
  })

  it('does not display a completion before confirmation and preserves facts when reopening', async () => {
    let current = learningTask
    let facts: { task_version: number; actual_minutes: number; notes: string | null; completed_at: string }[] = []
    let resolveCompletion: (value: Response) => void = () => { throw new Error('No completion request') }
    let writes = 0
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/auth/csrf') return csrf()
      if (path === `/api/learning/tasks/${learningTask.id}`) return Response.json(current)
      if (path === `/api/learning/tasks/${learningTask.id}/completions`) return Response.json({ items: facts, next_before: null })
      if (path === `/api/learning/tasks/${learningTask.id}/status`) {
        writes += 1
        const body = JSON.parse(String(init?.body))
        if (body.status === 'COMPLETED') {
          expect(body).toMatchObject({ version: 0, actual_minutes: 25 })
          return new Promise<Response>((resolve) => { resolveCompletion = resolve })
        }
        current = { ...current, status: 'IN_PROGRESS', version: 2 }
        return Response.json(current)
      }
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount(`/learning/tasks/${learningTask.id}`)
    await events.click(await screen.findByRole('button', { name: '记录完成' }))
    await events.type(screen.getByLabelText('实际用时（分钟，选填）'), '25')
    await events.click(screen.getByRole('button', { name: '保存完成记录' }))
    await waitFor(() => expect(writes).toBe(1))
    expect(screen.getByRole('heading', { name: '完成记录 · 0 次' })).toBeVisible()
    expect(screen.getByRole('button', { name: '正在保存…' })).toBeDisabled()
    await act(async () => {
      current = { ...learningTask, status: 'COMPLETED', version: 1, completion_count: 1, last_completed_at: '2026-01-02T00:00:00Z' }
      facts = [{ task_version: 1, actual_minutes: 25, notes: null, completed_at: '2026-01-02T00:00:00Z' }]
      resolveCompletion(Response.json(current))
    })
    expect(await screen.findByRole('heading', { name: '完成记录 · 1 次' })).toBeVisible()
    expect(screen.queryByRole('button', { name: '记录完成' })).not.toBeInTheDocument()
    await events.click(screen.getByRole('button', { name: '重新开始' }))
    await events.click(screen.getByRole('button', { name: '确认开始' }))
    expect(await screen.findByRole('button', { name: '记录完成' })).toBeEnabled()
    expect(screen.getByRole('heading', { name: '完成记录 · 1 次' })).toBeVisible()
    expect(screen.getByText(/实际用时 25 分钟/)).toBeVisible()
    expect(writes).toBe(2)
  })

  it('filters tasks using the URL and rejects invalid filters without requesting an unfiltered list', async () => {
    const fetcher = vi.fn(async (path: string) => {
      if (path === '/api/learning/tasks?status=COMPLETED') return Response.json({ items: [{ ...learningTask, status: 'COMPLETED' }], next_cursor: null })
      throw new Error(`Unexpected request: ${path}`)
    })
    vi.stubGlobal('fetch', fetcher)
    const first = mount('/learning?status=COMPLETED')
    expect(await screen.findByRole('link', { name: learningTask.title })).toBeVisible()
    expect(screen.getByLabelText('筛选任务状态')).toHaveValue('COMPLETED')
    first.unmount()
    fetcher.mockClear()
    mount('/learning?status=MASTERY')
    expect(await screen.findByRole('alert')).toHaveTextContent('筛选条件无效')
    expect(fetcher).not.toHaveBeenCalled()
  })

  it('opens a task calendar booking as preparation with its authoritative source and preserves rejected input', async () => {
    const writes: Record<string, unknown>[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/auth/csrf') return csrf()
      if (path === '/api/calendar/settings') return Response.json({ time_zone: 'UTC', time_zone_confirmed: true, revision: 1 })
      if (path.startsWith('/api/calendar?')) return Response.json({ settings: { time_zone: 'UTC', time_zone_confirmed: true, revision: 1 }, events: [], availability: [] })
      if (path === `/api/learning/tasks/${learningTask.id}`) return Response.json(learningTask)
      if (path === '/api/learning/tasks?status=OPEN') return Response.json({ items: [learningTask], next_cursor: null })
      if (path === '/api/calendar/events' && init?.method === 'POST') {
        writes.push(JSON.parse(String(init.body)))
        return apiError(409, 'OUTSIDE_AVAILABILITY', '请先设置可用窗口。')
      }
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount(`/calendar?task=${learningTask.id}`)
    expect(await screen.findByLabelText('日程名称')).toHaveValue(learningTask.title)
    expect(screen.getByLabelText('日程类型')).toHaveValue('PREPARATION')
    await events.click(screen.getByRole('button', { name: '创建日程' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('请先设置可用窗口')
    expect(writes[0]).toMatchObject({ learning_task_id: learningTask.id, application_id: null, kind: 'PREPARATION' })
    expect(screen.getByLabelText('日程名称')).toHaveValue(learningTask.title)
    expect(screen.queryByText('日历已更新，修改已保存。')).not.toBeInTheDocument()
  })

  it('does not submit a source-based task when the source cannot be read', async () => {
    const fetcher = vi.fn(async (path: string) => {
      if (path === `/api/learning/questions/${question.id}`) return apiError(404, 'NOT_FOUND', '记录不存在。')
      throw new Error(`Unexpected request: ${path}`)
    })
    vi.stubGlobal('fetch', fetcher)
    mount(`/learning/tasks/new?question=${question.id}`)
    expect(await screen.findByRole('alert')).toHaveTextContent('记录不存在')
    expect(screen.queryByRole('button', { name: '创建学习任务' })).not.toBeInTheDocument()
    expect(fetcher).toHaveBeenCalledTimes(1)
  })
})
