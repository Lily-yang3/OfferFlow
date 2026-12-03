import { cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { onlineManager, QueryClientProvider } from '@tanstack/react-query'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AppRoutes } from '../../App'
import type { CalendarEvent } from '../../api/calendar'
import { queryClient, setSession } from '../../session'
import { apiError, seedUnreadCount, user } from '../../test/fixtures'
import { CalendarEditor } from './CalendarEditor'

const event: CalendarEvent = {
  id: '55555555-5555-4555-8555-555555555555', title: '合成跨日面试', kind: 'INTERVIEW', status: 'SCHEDULED',
  starts_at: '2026-11-30T23:00:00Z', ends_at: '2026-12-01T00:00:00Z', time_zone: 'UTC',
  application_id: null, interview_id: null, deadline_at: null, notes: null, version: 0,
  created_at: '2026-11-30T00:00:00Z', updated_at: '2026-11-30T00:00:00Z',
  learning_task_id: null,
}
const csrf = () => Response.json({ header_name: 'X-CSRF-TOKEN', token: 'synthetic-token' })

beforeEach(() => {
  vi.spyOn(Date, 'now').mockReturnValue(Date.parse('2026-11-30T08:00:00Z'))
  queryClient.clear(); setSession(user)
  seedUnreadCount(queryClient)
})
afterEach(() => { cleanup(); setSession(null); queryClient.clear() })

function page(path = '/calendar') {
  return render(<QueryClientProvider client={queryClient}><MemoryRouter initialEntries={[path]}><AppRoutes /></MemoryRouter></QueryClientProvider>)
}
function editor(kind: 'event' | 'window', record?: CalendarEvent) {
  const saved = vi.fn()
  render(<QueryClientProvider client={queryClient}><MemoryRouter>
    <CalendarEditor editor={kind === 'event' ? { kind, record } : { kind }} owner={user.id} date="2026-11-30" zone="UTC" onSaved={saved} onClose={vi.fn()} />
  </MemoryRouter></QueryClientProvider>)
  return saved
}

function linkedEvent(read: () => Response | Promise<Response>) {
  vi.stubGlobal('fetch', vi.fn(async (path: string) => {
    const settings = { time_zone: 'UTC', time_zone_confirmed: true, revision: 1 }
    if (path === '/api/calendar/settings') return Response.json(settings)
    if (path.startsWith('/api/calendar?')) return Response.json({ settings, events: [event], availability: [] })
    if (path === '/api/applications') return Response.json({ items: [], next_cursor: null })
    if (path === `/api/calendar/events/${event.id}`) return read()
    throw new Error(`Unexpected request: ${path}`)
  }))
  return page(`/calendar?event=${event.id}`)
}

describe('calendar interactions (not layout measurements)', () => {
  it('keeps legacy UTC until explicit timezone confirmation and shows empty preparation availability', async () => {
    let confirmed = false
    let zone = 'UTC'
    const writes: unknown[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/auth/csrf') return csrf()
      if (path === '/api/calendar/settings' && init?.method === 'PUT') {
        const input = JSON.parse(String(init.body))
        writes.push(input); zone = input.time_zone; confirmed = true
      }
      const settings = { time_zone: zone, time_zone_confirmed: confirmed, revision: confirmed ? 1 : 0 }
      if (path === '/api/calendar/settings') return Response.json(settings)
      if (path.startsWith('/api/calendar?')) return Response.json({ settings, events: [], availability: [] })
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    page()
    expect(await screen.findByText('UTC')).toBeVisible()
    expect(screen.getByRole('heading', { name: '先确认日历时区' })).toBeVisible()
    expect(screen.getByRole('button', { name: '＋ 新增日程' })).toBeDisabled()
    expect(screen.getByRole('button', { name: '＋ 新增日程' })).toHaveAccessibleDescription(/尚未确认。确认后即可新增日程和可用窗口/)
    expect(screen.getByRole('button', { name: '＋ 可用窗口' })).toBeDisabled()
    expect(await screen.findByText(/这一周尚未设置可用窗口/)).toBeVisible()
    expect(writes).toEqual([])
    await events.click(screen.getByRole('button', { name: '先确认时区' }))
    expect(screen.getByRole('heading', { name: '确认日历时区' })).toHaveFocus()
    await events.click(screen.getByRole('button', { name: '选择上海时区' }))
    expect(writes).toEqual([])
    await events.click(screen.getByRole('button', { name: '确认使用此时区' }))
    await waitFor(() => expect(screen.getByRole('button', { name: '＋ 新增日程' })).toBeEnabled())
    expect(writes).toEqual([{ time_zone: 'Asia/Shanghai', revision: 0 }])
    expect(queryClient.getQueryData(['session'])).toMatchObject({ time_zone: 'Asia/Shanghai' })
    expect(screen.queryByRole('heading', { name: '先确认日历时区' })).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '更改时区' })).toHaveFocus()
  })

  it('lets keyboard users cancel without confirming and explicitly keep UTC', async () => {
    let confirmed = false
    const writes: unknown[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/auth/csrf') return csrf()
      if (path === '/api/calendar/settings' && init?.method === 'PUT') {
        writes.push(JSON.parse(String(init.body))); confirmed = true
      }
      const settings = { time_zone: 'UTC', time_zone_confirmed: confirmed, revision: confirmed ? 1 : 0 }
      if (path === '/api/calendar/settings') return Response.json(settings)
      if (path.startsWith('/api/calendar?')) return Response.json({ settings, events: [], availability: [] })
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    page()
    const action = await screen.findByRole('button', { name: '先确认时区' })
    action.focus()
    await events.keyboard('{Enter}')
    expect(screen.getByRole('heading', { name: '确认日历时区' })).toHaveFocus()
    await events.tab()
    expect(screen.getByLabelText('时区')).toHaveFocus()
    expect(screen.getByLabelText('时区')).toHaveValue('UTC')
    await events.click(screen.getByRole('button', { name: '选择上海时区' }))
    await events.click(screen.getByRole('button', { name: '取消' }))
    expect(action).toHaveFocus()
    expect(writes).toEqual([])
    expect(screen.getByRole('button', { name: '＋ 新增日程' })).toBeDisabled()
    await events.keyboard('{Enter}')
    expect(screen.getByLabelText('时区')).toHaveValue('UTC')
    await events.click(screen.getByRole('button', { name: '确认使用此时区' }))
    await waitFor(() => expect(screen.getByRole('button', { name: '＋ 可用窗口' })).toBeEnabled())
    expect(writes).toEqual([{ time_zone: 'UTC', revision: 0 }])
    expect(queryClient.getQueryData(['session'])).toMatchObject({ time_zone: 'UTC' })
  })

  it('does not present a settings failure as an unconfirmed timezone and preserves a rejected confirmation', async () => {
    let available = false
    const writes: unknown[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/auth/csrf') return csrf()
      if (path === '/api/calendar/settings' && init?.method === 'PUT') {
        writes.push(JSON.parse(String(init.body)))
        return apiError(503, 'SERVICE_UNAVAILABLE', '合成时区保存失败。')
      }
      const settings = { time_zone: 'UTC', time_zone_confirmed: false, revision: 0 }
      if (path === '/api/calendar/settings') return available ? Response.json(settings) : apiError(503, 'SERVICE_UNAVAILABLE', '合成设置读取失败。')
      if (path.startsWith('/api/calendar?')) return Response.json({ settings, events: [], availability: [] })
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    page()
    expect(screen.getByText('正在读取时区设置…')).toBeVisible()
    expect(screen.queryByRole('button', { name: '先确认时区' })).not.toBeInTheDocument()
    expect(await screen.findByRole('alert')).toHaveTextContent('合成设置读取失败')
    expect(screen.queryByRole('heading', { name: '先确认日历时区' })).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '＋ 新增日程' })).toBeDisabled()
    available = true
    await events.click(screen.getByRole('button', { name: '重新加载' }))
    await events.click(await screen.findByRole('button', { name: '先确认时区' }))
    await events.click(screen.getByRole('button', { name: '选择上海时区' }))
    await events.click(screen.getByRole('button', { name: '确认使用此时区' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('合成时区保存失败')
    expect(screen.getByLabelText('时区')).toHaveValue('Asia/Shanghai')
    expect(screen.getByRole('button', { name: '＋ 新增日程' })).toBeDisabled()
    expect(queryClient.getQueryData(['session'])).toMatchObject({ time_zone: 'UTC' })
    expect(writes).toEqual([{ time_zone: 'Asia/Shanghai', revision: 0 }])
  })

  it('uses the same events in week and list views and excludes an event ending exactly at the next day', async () => {
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      const settings = { time_zone: 'UTC', time_zone_confirmed: true, revision: 1 }
      if (path === '/api/calendar/settings') return Response.json(settings)
      if (path.startsWith('/api/calendar?')) return Response.json({ settings, events: [event], availability: [] })
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    page()
    expect(await screen.findByRole('button', { name: '查看或编辑合成跨日面试' })).toBeVisible()
    expect(screen.queryByRole('button', { name: '先确认时区' })).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '更改时区' })).toBeVisible()
    expect(screen.getByRole('button', { name: '＋ 新增日程' })).toBeEnabled()
    expect(within(screen.getByRole('region', { name: '2026-12-01的日程' })).queryByText(event.title)).not.toBeInTheDocument()
    await events.click(screen.getByRole('button', { name: '日程列表' }))
    expect(screen.getAllByRole('button', { name: '查看或编辑合成跨日面试' })).toHaveLength(1)
  })

  it('preserves an edit after a conflict and only adopts a new resource version through explicit reload', async () => {
    const bodies: { version: number }[] = []
    const latest = { ...event, version: 1, notes: 'Server notes' }
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/auth/csrf') return csrf()
      if (path === '/api/applications') return Response.json({ items: [], next_cursor: null })
      if (path === `/api/calendar/events/${event.id}`) {
        if (init?.method === 'PUT') {
          bodies.push(JSON.parse(String(init.body)))
          return apiError(409, 'VERSION_CONFLICT', '记录已被修改。')
        }
        return Response.json(latest)
      }
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    const saved = editor('event', event)
    await events.type(screen.getByLabelText('日程备注（选填）'), 'Keep calendar draft')
    await events.click(screen.getByRole('button', { name: '保存改期与修改' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('表单输入仍保留')
    expect(screen.getByLabelText('日程备注（选填）')).toHaveValue('Keep calendar draft')
    expect(bodies[0].version).toBe(0)
    expect(saved).not.toHaveBeenCalled()
    await events.click(screen.getByRole('button', { name: '放弃此草稿，载入服务器最新记录' }))
    await waitFor(() => expect(screen.getByLabelText('日程备注（选填）')).toHaveValue('Server notes'))
    await events.click(screen.getByRole('button', { name: '保存改期与修改' }))
    await waitFor(() => expect(bodies).toHaveLength(2))
    expect(bodies[1].version).toBe(1)
  })

  it.each([false, true])('waits for an authoritative read before opening a linked event (invalidated cache: %s)', async (invalidated) => {
    const key = ['calendar-event', user.id, event.id]
    queryClient.setQueryData(key, event)
    if (invalidated) await queryClient.invalidateQueries({ queryKey: key, refetchType: 'none' })
    const latest = { ...event, version: 2, title: '当前预约', notes: 'Current server notes' }
    let finish!: (response: Response) => void
    const response = new Promise<Response>((resolve) => { finish = resolve })
    const read = vi.fn(() => response)
    try {
      linkedEvent(read)
      expect(await screen.findByRole('heading', { name: '我的日历' })).toBeVisible()
      expect(screen.queryByRole('heading', { name: '编辑日程 / 改期' })).not.toBeInTheDocument()
      expect(screen.getByText('正在读取预约…')).toBeVisible()
      expect(read).toHaveBeenCalledTimes(1)
    } finally { finish(Response.json(latest)) }
    expect(await screen.findByLabelText('日程名称')).toHaveValue(latest.title)
    expect(screen.getByLabelText('日程备注（选填）')).toHaveValue(latest.notes)
    expect(screen.getByText(/基于版本 2 编辑/)).toBeVisible()
  })

  it('keeps a failed linked-event read closed until an explicit successful retry', async () => {
    queryClient.setQueryData(['calendar-event', user.id, event.id], event)
    let available = false
    const latest = { ...event, version: 2, title: '重新读取的预约' }
    linkedEvent(() => available ? Response.json(latest) : apiError(503, 'SERVICE_UNAVAILABLE', '合成预约读取失败。'))
    expect(await screen.findByRole('alert')).toHaveTextContent('合成预约读取失败')
    expect(screen.queryByRole('heading', { name: '编辑日程 / 改期' })).not.toBeInTheDocument()
    available = true
    await userEvent.setup().click(screen.getByRole('button', { name: '重新加载' }))
    expect(await screen.findByLabelText('日程名称')).toHaveValue(latest.title)
    expect(screen.getByText(/基于版本 2 编辑/)).toBeVisible()
  })

  it('does not open a cached linked event while its new read is paused offline', async () => {
    queryClient.setQueryData(['calendar-event', user.id, event.id], event)
    const latest = { ...event, version: 2, title: '恢复网络后的预约' }
    const read = vi.fn(() => Response.json(latest))
    onlineManager.setOnline(false)
    try {
      linkedEvent(read)
      expect(await screen.findByRole('heading', { name: '我的日历' })).toBeVisible()
      expect(screen.queryByRole('heading', { name: '编辑日程 / 改期' })).not.toBeInTheDocument()
      expect(screen.getByText('正在读取预约…')).toBeVisible()
      expect(read).not.toHaveBeenCalled()
      onlineManager.setOnline(true)
      expect(await screen.findByLabelText('日程名称')).toHaveValue(latest.title)
      expect(read).toHaveBeenCalledTimes(1)
      expect(screen.getByText(/基于版本 2 编辑/)).toBeVisible()
    } finally { onlineManager.setOnline(true) }
  })

  it('reuses the availability create key after uncertainty and never silently sends changed content as a new create', async () => {
    const keys: (string | null)[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/auth/csrf') return csrf()
      if (path === '/api/calendar/availability') {
        keys.push(new Headers(init?.headers).get('Idempotency-Key'))
        throw new TypeError('Synthetic disconnect')
      }
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    editor('window')
    await events.type(screen.getByLabelText('窗口名称'), 'Evening preparation')
    await events.click(screen.getByRole('button', { name: '保存可用窗口' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('提交可能已保存')
    await events.click(screen.getByRole('button', { name: '保存可用窗口' }))
    await waitFor(() => expect(keys).toHaveLength(2))
    expect(keys[0]).toBeTruthy()
    expect(keys[0]).toBe(keys[1])
    await events.type(screen.getByLabelText('窗口名称'), ' changed')
    await events.click(screen.getByRole('button', { name: '保存可用窗口' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('上次提交结果尚未确认')
    expect(keys).toHaveLength(2)
  })

  it('does not truncate an existing precise appointment when only its notes change', async () => {
    const precise = { ...event, starts_at: '2026-11-30T09:00:15.123456Z', ends_at: '2026-11-30T10:00:45.654321Z' }
    const bodies: { event: { starts_at: string; ends_at: string; notes: string } }[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/auth/csrf') return csrf()
      if (path === '/api/applications') return Response.json({ items: [], next_cursor: null })
      if (path === `/api/calendar/events/${event.id}` && init?.method === 'PUT') {
        bodies.push(JSON.parse(String(init.body)))
        return Response.json({ ...precise, notes: 'Only notes', version: 1 })
      }
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    const saved = editor('event', precise)
    await events.type(screen.getByLabelText('日程备注（选填）'), 'Only notes')
    await events.click(screen.getByRole('button', { name: '保存改期与修改' }))
    await waitFor(() => expect(saved).toHaveBeenCalled())
    expect(bodies[0].event).toMatchObject({
      starts_at: '2026-11-30T09:00:15.123456+00:00', ends_at: '2026-11-30T10:00:45.654321+00:00', notes: 'Only notes',
    })
  })

  it('blocks a DST fold until an offset is explicitly selected and submits the chosen instant', async () => {
    const bodies: { starts_at: string }[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/auth/csrf') return csrf()
      if (path === '/api/calendar/availability') {
        bodies.push(JSON.parse(String(init?.body)))
        return Response.json({ id: event.id }, { status: 201 })
      }
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    editor('window')
    await events.type(screen.getByLabelText('窗口名称'), 'Autumn preparation')
    await events.clear(screen.getByLabelText('时区'))
    await events.type(screen.getByLabelText('时区'), 'America/New_York')
    fireEvent.change(screen.getByLabelText('开始时间'), { target: { value: '2026-11-01T01:15' } })
    fireEvent.change(screen.getByLabelText('结束时间'), { target: { value: '2026-11-01T02:15' } })
    await events.click(screen.getByRole('button', { name: '保存可用窗口' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('明确选择 UTC 偏移')
    expect(bodies).toEqual([])
    await events.selectOptions(screen.getByLabelText('开始时间的 UTC 偏移（此时刻出现两次）'), '-05:00')
    await events.click(screen.getByRole('button', { name: '保存可用窗口' }))
    await waitFor(() => expect(bodies).toHaveLength(1))
    expect(bodies[0].starts_at).toBe('2026-11-01T01:15:00-05:00')
  })
})
