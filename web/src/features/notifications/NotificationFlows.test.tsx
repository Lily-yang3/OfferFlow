import { act, cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { QueryClientProvider } from '@tanstack/react-query'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AppRoutes } from '../../App'
import type { NotificationItem, Reminder, ReminderSettings } from '../../api/notifications'
import { apiError, application, user } from '../../test/fixtures'
import { queryClient, setSession } from '../../session'

const interview = {
  id: '88888888-8888-4888-8888-888888888888', round_name: '合成技术面', status: 'PLANNED' as const, notes: null,
  version: 0, created_at: application.created_at, updated_at: application.updated_at,
  calendar_event_id: null, scheduled_start: null, scheduled_end: null, scheduled_time_zone: null,
}
const settingsPath = `/api/applications/${application.id}/interviews/${interview.id}/reminders`
const route = settingsPath.slice(4)
const first: NotificationItem = {
  id: '99999999-9999-4999-8999-999999999999', application_id: application.id, interview_id: interview.id,
  event_id: '55555555-5555-4555-8555-555555555555', company_name: application.company_name,
  round_name: interview.round_name, event_title: '合成面试安排', starts_at: '2026-12-03T08:00:00Z',
  due_at: '2026-12-03T07:00:00Z', offset_minutes: 60, created_at: '2026-12-03T07:02:00Z', read_at: null, context: 'CURRENT',
}
const second: NotificationItem = { ...first, id: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', company_name: '第二条合成通知', context: 'UPDATED' }
const failed: Reminder = {
  id: '77777777-7777-4777-8777-777777777777', offset_minutes: 60, due_at: first.due_at,
  state: 'FAILED', version: 4, problem: 'DISPATCH_FAILED', generated_at: null, can_retry: true,
}
let settings: ReminderSettings

beforeEach(() => {
  queryClient.clear(); setSession(user)
  settings = { interview, minutes: [], version: 0, reminders: [] }
})
afterEach(() => { cleanup(); setSession(null); queryClient.clear() })

function mount(path = '/notifications') {
  return render(<QueryClientProvider client={queryClient}><MemoryRouter initialEntries={[path]}><AppRoutes /></MemoryRouter></QueryClientProvider>)
}
function base(path: string) {
  if (path === settingsPath) return Response.json(settings)
  if (path === `/api/applications/${application.id}`) return Response.json(application)
  if (path === '/api/notifications/unread-count') return Response.json({ unread_count: 0, checked_at: first.created_at })
  if (path === '/api/auth/csrf') return Response.json({ header_name: 'X-CSRF-TOKEN', token: 'synthetic-token' })
  if (path === '/api/health') return Response.json({ status: 'UP' })
  throw new Error(`Unexpected request: ${path}`)
}

describe('owned reminders and inbox interaction, not browser layout', () => {
  it('distinguishes a completed preparation task from a completed interview round', async () => {
    const completedInterview: NotificationItem = { ...first, context: 'COMPLETED' }
    const completedPreparation: NotificationItem = { ...second, interview_id: null, round_name: 'Preparation', context: 'COMPLETED' }
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path === '/api/notifications') return Response.json({ items: [completedInterview, completedPreparation], next_cursor: null })
      return base(path)
    }))
    mount()
    const round = await screen.findByRole('article', { name: `${completedInterview.company_name} · ${completedInterview.round_name}` })
    const task = await screen.findByRole('article', { name: `${completedPreparation.company_name} · 准备安排` })
    expect(within(round).getByText('轮次已完成')).toBeVisible()
    expect(within(round).queryByText('任务已完成')).not.toBeInTheDocument()
    expect(within(task).getByText('任务已完成')).toBeVisible()
    expect(within(task).queryByText('轮次已完成')).not.toBeInTheDocument()
  })

  it('reads mixed interview and preparation notices and accepts a nullable preparation mark-read receipt', async () => {
    let preparation: NotificationItem = { ...second, interview_id: null, round_name: 'Preparation', event_title: '合成准备练习' }
    const calls: { path: string; init?: RequestInit }[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      calls.push({ path, init })
      if (path === '/api/notifications') return Response.json({ items: [first, preparation], next_cursor: null })
      if (path === `/api/notifications/${preparation.id}/read`) {
        expect(new Headers(init?.headers).get('X-Expected-User')).toBe(user.id)
        expect(new Headers(init?.headers).get('X-CSRF-TOKEN')).toBe('synthetic-token')
        preparation = { ...preparation, read_at: first.created_at }
        return Response.json(preparation)
      }
      return base(path)
    }))
    const events = userEvent.setup()
    mount()
    const interviewNotice = await screen.findByRole('article', { name: `${first.company_name} · ${first.round_name}` })
    expect(within(interviewNotice).getByRole('link', { name: '查看这轮面试' })).toHaveAttribute('href', route)
    const notice = await screen.findByRole('article', { name: `${preparation.company_name} · 准备安排` })
    expect(within(notice).getByRole('link', { name: '查看准备日程' })).toHaveAttribute('href', `/calendar?event=${preparation.event_id}`)
    expect(within(notice).getByRole('link', { name: '查看关联投递' })).toHaveAttribute('href', `/applications/${preparation.application_id}`)
    expect(notice).toHaveTextContent('准备安排提醒')
    expect(document.querySelector('a[href*="/interviews/null"]')).toBeNull()
    await events.click(within(notice).getByRole('button', { name: '标记已读' }))
    await screen.findByText('这条通知已标记为已读。')
    await waitFor(() => expect(within(notice).queryByRole('button', { name: '标记已读' })).not.toBeInTheDocument())
    expect(calls.filter(item => item.init?.method === 'POST').map(item => item.path)).toEqual([`/api/notifications/${preparation.id}/read`])
  })

  it('paginates without automatically marking notices read and reconciles explicit read state and the badge', async () => {
    let records = [first, second]
    let writes = 0
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/notifications/unread-count') return Response.json({ unread_count: records.filter((item) => !item.read_at).length, checked_at: first.created_at })
      if (path === `/api/notifications/${first.id}/read`) {
        expect(init?.method).toBe('POST')
        expect(new Headers(init?.headers).get('X-Expected-User')).toBe(user.id)
        expect(new Headers(init?.headers).get('X-CSRF-TOKEN')).toBe('synthetic-token')
        writes++
        records = records.map((item) => item.id === first.id ? { ...item, read_at: '2026-12-03T07:05:00Z' } : item)
        return Response.json(records[0])
      }
      if (path === '/api/notifications' || path.startsWith('/api/notifications?')) {
        const params = new URL(path, 'http://localhost').searchParams
        const visible = params.get('unread') === 'true' ? records.filter((item) => !item.read_at) : records
        const offset = params.has('cursor') ? 1 : 0
        return Response.json({ items: visible.slice(offset, offset + 1), next_cursor: offset === 0 && visible.length > 1 ? 'synthetic-cursor' : null })
      }
      return base(path)
    }))
    const events = userEvent.setup()
    mount()
    const article = await screen.findByRole('article', { name: `${first.company_name} · ${first.round_name}` })
    expect(writes).toBe(0)
    expect(within(article).getByRole('link', { name: '查看这轮面试' })).toHaveAttribute('href', route)
    await events.click(screen.getByRole('button', { name: '加载更早的通知' }))
    expect(await screen.findByRole('article', { name: `${second.company_name} · ${second.round_name}` })).toHaveTextContent('安排已更新')
    expect(writes).toBe(0)
    await events.click(within(article).getByRole('button', { name: '标记已读' }))
    expect(await screen.findByText('这条通知已标记为已读。')).toBeVisible()
    await waitFor(() => expect(screen.getByRole('link', { name: '通知中心，1 条未读' })).toBeVisible())
    await events.click(screen.getByRole('button', { name: '只看未读' }))
    await waitFor(() => expect(screen.queryByRole('article', { name: `${first.company_name} · ${first.round_name}` })).not.toBeInTheDocument())
    expect(screen.getByRole('article')).toHaveTextContent(second.company_name)
    expect(writes).toBe(1)
  })

  it('shows an unknown badge and hides stale records on a refresh failure rather than claiming an empty inbox', async () => {
    let unavailable = false
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path.startsWith('/api/notifications')) {
        if (unavailable) return apiError(503, 'DEPENDENCY_UNAVAILABLE', '通知读取暂不可用。')
        return path.endsWith('unread-count')
          ? Response.json({ unread_count: 1, checked_at: first.created_at })
          : Response.json({ items: [first], next_cursor: null })
      }
      return base(path)
    }))
    const events = userEvent.setup()
    mount()
    await screen.findByRole('article')
    unavailable = true
    await events.click(screen.getByRole('button', { name: '刷新通知' }))
    expect(await screen.findByRole('link', { name: '通知中心，未读数量暂不可用' })).toHaveTextContent('?')
    await waitFor(() => expect(screen.queryByRole('article')).not.toBeInTheDocument())
    expect(screen.queryByText('还没有站内通知')).not.toBeInTheDocument()
    expect(screen.queryByText('未读通知已处理完')).not.toBeInTheDocument()
    unavailable = false
    await events.click(screen.getByRole('button', { name: '刷新通知' }))
    expect(await screen.findByRole('article')).toHaveTextContent(first.company_name)
    expect(screen.getByRole('link', { name: '通知中心，1 条未读' })).toBeVisible()
  })

  it('keeps new reminders off until an explicit keyboard selection and saves settings even before a booking exists', async () => {
    const writes: unknown[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === settingsPath && init?.method === 'PUT') {
        const input = JSON.parse(String(init.body))
        writes.push(input)
        expect(new Headers(init.headers).get('X-Expected-User')).toBe(user.id)
        expect(new Headers(init.headers).get('X-CSRF-TOKEN')).toBe('synthetic-token')
        settings = { ...settings, minutes: input.minutes, version: settings.version + 1 }
      }
      return base(path)
    }))
    const events = userEvent.setup()
    mount(route)
    const hour = await screen.findByRole('checkbox', { name: /提前 1 小时/ })
    expect(hour).not.toBeChecked()
    expect(screen.getByRole('checkbox', { name: /提前 24 小时/ })).not.toBeChecked()
    expect(screen.getByText(/尚无有效预约/)).toBeVisible()
    hour.focus()
    await events.keyboard(' ')
    await events.click(screen.getByRole('button', { name: '保存提醒设置' }))
    expect(await screen.findByText('提醒设置已保存。通知生成后会出现在站内通知中心。')).toBeVisible()
    expect(writes).toEqual([{ minutes: [60], version: 0 }])
    expect(screen.queryByText('站内通知已生成')).not.toBeInTheDocument()
    await events.click(hour)
    await events.click(screen.getByRole('button', { name: '保存提醒设置' }))
    expect(await screen.findByText('本轮提醒已关闭。已经生成的通知仍保留。')).toBeVisible()
    expect(writes).toEqual([{ minutes: [60], version: 0 }, { minutes: [], version: 1 }])
  })

  it('preserves a conflicting draft and its old version until explicit reload instead of overwriting newer settings', async () => {
    const writes: unknown[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === settingsPath && init?.method === 'PUT') {
        const input = JSON.parse(String(init.body))
        writes.push(input)
        if (writes.length === 1) {
          settings = { ...settings, minutes: [1440], version: 1 }
          return apiError(409, 'VERSION_CONFLICT', '数据版本已变化。')
        }
        settings = { ...settings, minutes: input.minutes, version: 2 }
      }
      return base(path)
    }))
    const events = userEvent.setup()
    mount(route)
    await events.click(await screen.findByRole('checkbox', { name: /提前 1 小时/ }))
    await events.click(screen.getByRole('button', { name: '保存提醒设置' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('数据版本已变化')
    await waitFor(() => expect(screen.getByRole('button', { name: '保存提醒设置' })).toBeDisabled())
    expect(screen.getByRole('checkbox', { name: /提前 1 小时/ })).toBeChecked()
    expect(screen.getByRole('checkbox', { name: /提前 24 小时/ })).not.toBeChecked()
    expect(writes).toEqual([{ minutes: [60], version: 0 }])
    await events.click(screen.getByRole('button', { name: '重新载入设置（放弃当前勾选）' }))
    expect(screen.getByRole('checkbox', { name: /提前 24 小时/ })).toBeChecked()
    expect(screen.getByRole('checkbox', { name: /提前 1 小时/ })).not.toBeChecked()
    await events.click(screen.getByRole('checkbox', { name: /提前 1 小时/ }))
    await events.click(screen.getByRole('button', { name: '保存提醒设置' }))
    await screen.findByText('提醒设置已保存。通知生成后会出现在站内通知中心。')
    expect(writes).toEqual([{ minutes: [60], version: 0 }, { minutes: [1440, 60], version: 1 }])
  })

  it('reuses the same explicit recovery key after an uncertain result and refreshes the durable state', async () => {
    settings = { ...settings, minutes: [60], version: 1, reminders: [failed] }
    const requests: { key: string | null; body: unknown }[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === `/api/reminders/${failed.id}/retry`) {
        requests.push({ key: new Headers(init?.headers).get('Idempotency-Key'), body: JSON.parse(String(init?.body)) })
        if (requests.length === 1) throw new TypeError('Synthetic disconnect after recovery')
        settings = { ...settings, reminders: [{ ...failed, state: 'QUEUED', version: 5, can_retry: false, problem: null }] }
        return Response.json(settings.reminders[0])
      }
      return base(path)
    }))
    const events = userEvent.setup()
    mount(route)
    await events.click(await screen.findByRole('button', { name: '恢复这条提醒' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('提交可能已保存')
    await events.click(screen.getByRole('button', { name: '恢复这条提醒' }))
    await waitFor(() => expect(screen.queryByRole('button', { name: '恢复这条提醒' })).not.toBeInTheDocument())
    expect(screen.getByRole('article')).toHaveTextContent('等待后台处理')
    expect(requests).toHaveLength(2)
    expect(requests[0].key).toBeTruthy()
    expect(requests[1]).toEqual(requests[0])
    expect(requests[0].body).toEqual({ version: 4 })
  })

  it('does not apply a late read response or keep notification data after an account switch', async () => {
    const other = { ...user, id: '44444444-4444-4444-8444-444444444444', display_name: '合成账号 B' }
    let finish: (value: Response) => void = () => { throw new Error('Read has not started') }
    let reading = false
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === `/api/notifications/${first.id}/read`) {
        reading = true
        return new Promise<Response>((resolve) => { finish = resolve })
      }
      if (path === '/api/notifications') return Response.json({
        items: new Headers(init?.headers).get('X-Expected-User') === user.id ? [first] : [], next_cursor: null,
      })
      return base(path)
    }))
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('button', { name: '标记已读' }))
    expect(reading).toBe(true)
    await act(async () => setSession(other))
    await screen.findByText(other.display_name)
    await screen.findByText('还没有站内通知')
    await act(async () => finish(Response.json({ ...first, read_at: first.created_at })))
    expect(screen.queryByRole('article')).not.toBeInTheDocument()
    expect(screen.queryByText('这条通知已标记为已读。')).not.toBeInTheDocument()
    expect(queryClient.getQueryCache().getAll().some((query) => query.queryKey[1] === user.id)).toBe(false)
  })

  it('lets a completed round turn reminders off without reopening it or claiming that a generated notice was recalled', async () => {
    settings = { ...settings, interview: { ...interview, status: 'COMPLETED' }, minutes: [60], version: 1,
      reminders: [{ ...failed, state: 'GENERATED', problem: null, can_retry: false, generated_at: first.created_at }] }
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === settingsPath && init?.method === 'PUT') {
        expect(JSON.parse(String(init.body))).toEqual({ minutes: [], version: 1 })
        settings = { ...settings, minutes: [], version: 2 }
      }
      return base(path)
    }))
    const events = userEvent.setup()
    mount(route)
    await events.click(await screen.findByRole('checkbox', { name: /提前 1 小时/ }))
    expect(screen.getByRole('checkbox', { name: /提前 24 小时/ })).toBeDisabled()
    await events.click(screen.getByRole('button', { name: '保存提醒设置' }))
    expect(await screen.findByText('本轮提醒已关闭。已经生成的通知仍保留。')).toBeVisible()
    expect(screen.getByRole('article')).toHaveTextContent('站内通知已生成')
    expect(screen.queryByRole('link', { name: '安排日程' })).not.toBeInTheDocument()
  })
})
