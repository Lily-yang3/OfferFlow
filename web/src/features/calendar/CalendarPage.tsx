import { useEffect, useMemo, useRef, useState } from 'react'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Link, useOutletContext, useSearchParams } from 'react-router'
import { z } from 'zod'
import type { User } from '../../api/client'
import { ApiError } from '../../api/client'
import { calendarApi, eventKinds } from '../../api/calendar'
import { learningApi } from '../../api/learning'
import type { Availability, CalendarEvent, CalendarSettings } from '../../api/calendar'
import { ErrorNotice, Loading } from '../../components/Feedback'
import { isCurrentUser } from '../../session'
import { usePrivateDataGuard } from '../../privateData'
import { CalendarEditor } from './CalendarEditor'
import type { CalendarEditorState } from './CalendarEditor'
import { refreshCalendar, TimeZoneField } from './shared'
import { addDays, formatRange, localDate, monday, startOfDate, validZone } from './time'

export function CalendarPage() {
  const user = useOutletContext<User>()
  const [params, setParams] = useSearchParams()
  const [selectedDay, setSelectedDay] = useState<string | null>(null)
  const [view, setView] = useState<'week' | 'list'>(() => window.matchMedia?.('(max-width: 720px)').matches ? 'list' : 'week')
  const [editor, setEditor] = useState<CalendarEditorState | null>(null)
  const [settingsEditor, setSettingsEditor] = useState<CalendarSettings | null>(null)
  const settingsAction = useRef<HTMLButtonElement>(null)
  const [saved, setSaved] = useState('')
  const [showCancelled, setShowCancelled] = useState(false)
  const settings = useQuery({
    queryKey: ['calendar-settings', user.id], enabled: () => isCurrentUser(user.id),
    queryFn: ({ signal }) => calendarApi.settings(user.id, signal),
  })
  const zone = settings.data?.time_zone ?? user.time_zone
  const today = localDate(Date.now(), zone)
  const week = monday(selectedDay ?? today)
  const days = useMemo(() => Array.from({ length: 8 }, (_, index) => {
    const date = addDays(week, index)
    return { date, start: startOfDate(date, zone) }
  }), [week, zone])
  const calendar = useQuery({
    queryKey: ['calendar', user.id, days[0].start, days[7].start],
    enabled: () => isCurrentUser(user.id) && Boolean(settings.data),
    queryFn: ({ signal }) => calendarApi.list(user.id, days[0].start, days[7].start, signal),
  })
  const eventId = params.get('event')
  const taskId = params.get('task')
  const requestedTask = useQuery({
    queryKey: ['learning-task', user.id, taskId],
    enabled: () => isCurrentUser(user.id) && Boolean(taskId && z.uuid().safeParse(taskId).success),
    queryFn: ({ signal }) => learningApi.task(user.id, taskId!, signal),
  })
  const requestedEvent = useQuery({
    queryKey: ['calendar-event', user.id, eventId], staleTime: 0,
    enabled: () => isCurrentUser(user.id) && Boolean(eventId && z.uuid().safeParse(eventId).success),
    queryFn: ({ signal }) => calendarApi.event(user.id, eventId!, signal),
  })
  useEffect(() => {
    if (!settings.data?.time_zone_confirmed || !requestedTask.data || !taskId || eventId) return
    const task = requestedTask.data
    if (task.calendar_event_id) { setParams({ event: task.calendar_event_id }, { replace: true }); return }
    if (task.status !== 'PENDING' && task.status !== 'IN_PROGRESS') return
    setEditor({ kind: 'event', learningTaskId: task.id, taskTitle: task.title, applicationId: task.application_id ?? undefined })
    setParams({}, { replace: true })
  }, [requestedTask.data, taskId, eventId, settings.data, setParams])
  useEffect(() => {
    if (!eventId || !requestedEvent.isSuccess || requestedEvent.fetchStatus !== 'idle') return
    setEditor({ kind: 'event', record: requestedEvent.data })
    setSelectedDay(localDate(requestedEvent.data.starts_at, zone))
    setParams({}, { replace: true })
  }, [requestedEvent.data, requestedEvent.isSuccess, requestedEvent.fetchStatus, eventId, zone, setParams])
  useEffect(() => {
    const applicationId = params.get('application')
    const interviewId = params.get('interview')
    if (!settings.data?.time_zone_confirmed || !applicationId || !z.uuid().safeParse(applicationId).success) return
    if (interviewId && !z.uuid().safeParse(interviewId).success) return
    setEditor({ kind: 'event', applicationId, interviewId: interviewId ?? undefined })
    setParams({}, { replace: true })
  }, [params, setParams, settings.data])
  const invalidLink = ['event', 'application', 'interview', 'task'].some((name) => params.has(name) && !z.uuid().safeParse(params.get(name)).success)
  const events = calendar.data?.events.filter((event) => showCancelled || event.status === 'SCHEDULED') ?? []
  const windows = calendar.data?.availability ?? []
  const confirmed = settings.data?.time_zone_confirmed === true
  const needsConfirmation = settings.data?.time_zone_confirmed === false
  const open = (next: CalendarEditorState) => { setSaved(''); setEditor(next); setSettingsEditor(null) }
  const onSaved = (start?: string) => {
    setEditor(null)
    if (start) setSelectedDay(localDate(start, zone))
    setSaved('日历已更新，修改已保存。')
  }

  return <main className="page calendar-page">
    <div className="page-heading"><div><span className="section-label">把下一步，安排在明确的时间里</span><h1>我的日历</h1>
      <p className="muted">正式日程不重叠，相邻可衔接。跟进日期仍是日期标记，不自动预约或发送提醒。</p></div>
      <div className="form-actions">
        <button className="button button--plain" onClick={() => open({ kind: 'window' })} disabled={!confirmed}
          aria-describedby={needsConfirmation ? 'timezone-setup-description' : undefined}>＋ 可用窗口</button>
        <button className="button" onClick={() => open({ kind: 'event' })} disabled={!confirmed}
          aria-describedby={needsConfirmation ? 'timezone-setup-description' : undefined}>＋ 新增日程</button>
      </div>
    </div>
    {settings.data && <section className={needsConfirmation ? 'timezone-onboarding' : 'timezone-summary'} aria-label="日历时区设置">
      {needsConfirmation ? <div className="timezone-onboarding-copy">
        <span className="section-label">开始安排前，只需确认一次</span>
        <h2>先确认日历时区</h2>
        <p id="timezone-setup-description">当前显示时区 <strong>{zone}</strong>，尚未确认。确认后即可新增日程和可用窗口。</p>
        <p>可以保留当前时区，也可以选择所在时区；不会自动切换到上海时间，也不会移动已有日程。</p>
      </div> : <span>显示时区 <strong>{zone}</strong></span>}
      <button ref={settingsAction} className={needsConfirmation ? 'button' : 'text-button'} aria-expanded={Boolean(settingsEditor)}
        aria-controls={settingsEditor ? 'calendar-timezone-editor' : undefined}
        onClick={() => { if (settings.data) { setSettingsEditor(settings.data); setEditor(null) } }}>
        {needsConfirmation ? '先确认时区' : '更改时区'}
      </button>
    </section>}
    <ErrorNotice error={settings.error} onRetry={() => { void settings.refetch() }} />
    {settings.isPending && <Loading text="正在读取时区设置…" />}
    {settingsEditor && <SettingsEditor key={`${settingsEditor.revision}-${settingsEditor.time_zone}`} owner={user.id} settings={settingsEditor}
      onClose={() => { setSettingsEditor(null); settingsAction.current?.focus() }} onReload={setSettingsEditor} />}
    {saved && <p className="success-notice" role="status">{saved}</p>}
    {invalidLink && <ErrorNotice error={new Error('日历链接中的记录编号无效，请从投递详情或日历重新进入。')} />}
    {eventId && !invalidLink && (requestedEvent.isPending || requestedEvent.fetchStatus !== 'idle') && <Loading text="正在读取预约…" />}
    <ErrorNotice error={requestedEvent.error} onRetry={() => { void requestedEvent.refetch() }} />
    {taskId && !invalidLink && requestedTask.isPending && <Loading text="正在读取待安排的学习任务…" />}
    <ErrorNotice error={requestedTask.error} onRetry={() => { void requestedTask.refetch() }} />
    {taskId && requestedTask.data && !requestedTask.data.calendar_event_id && ['COMPLETED', 'CANCELLED'].includes(requestedTask.data.status) &&
      <p className="copy-hint">此任务已结束，请先<Link to={`/learning/tasks/${taskId}`}>重新开始任务</Link>，再安排准备时间。</p>}
    {editor && <CalendarEditor key={`${editor.kind}-${editor.record?.id ?? 'new'}-${editor.kind === 'event' ? editor.interviewId ?? editor.learningTaskId ?? '' : ''}`}
      editor={editor} owner={user.id} date={selectedDay ?? today} zone={zone} onSaved={onSaved} onClose={() => setEditor(null)} />}
    <div className="calendar-toolbar">
      <div className="calendar-navigation" role="group" aria-label="选择日历周">
        <button className="button button--small button--plain" aria-label="上一周" onClick={() => setSelectedDay(addDays(week, -7))}>←</button>
        <button className="button button--small button--plain" onClick={() => setSelectedDay(today)}>本周</button>
        <button className="button button--small button--plain" aria-label="下一周" onClick={() => setSelectedDay(addDays(week, 7))}>→</button>
      </div>
      <label className="calendar-date">查看日期<input aria-label="查看日期" type="date" value={selectedDay ?? today} min="1000-01-08" max="9999-12-23"
        onChange={(event) => { if (event.target.value && event.target.validity.valid) setSelectedDay(event.target.value) }} /></label>
      <div className="calendar-view-switch" role="group" aria-label="日历视图">
        <button aria-pressed={view === 'week'} onClick={() => setView('week')}>周视图</button>
        <button aria-pressed={view === 'list'} onClick={() => setView('list')}>日程列表</button>
      </div>
      <button className="text-button" disabled={calendar.isFetching} onClick={() => { void calendar.refetch() }}>刷新日历</button>
    </div>
    <div className="calendar-caption"><h2>{week} — {addDays(week, 6)}</h2>
      <label className="checkbox-label"><input type="checkbox" checked={showCancelled} onChange={(event) => setShowCancelled(event.target.checked)} />显示已取消</label></div>
    {calendar.isFetching && <Loading text="正在更新这一周的日程…" />}
    <ErrorNotice error={calendar.error} onRetry={() => { void calendar.refetch() }} />
    {!calendar.isPending && !calendar.isError && <div className={`calendar-content calendar-content--${view}`}>
      <div className={view === 'week' ? 'calendar-week' : 'calendar-agenda'} aria-label={view === 'week' ? '一周日程' : '按日期排列的日程'}>
        {days.slice(0, 7).map(({ date, start }, index) => {
          const next = days[index + 1].start
          const inDay = events.filter((event) => Date.parse(event.starts_at) < Date.parse(next) && Date.parse(event.ends_at) > Date.parse(start))
          return <section className={`calendar-day${date === today ? ' calendar-day--today' : ''}`} key={date} aria-label={`${date}的日程`}>
            <div className="calendar-day-heading"><span>{['周一', '周二', '周三', '周四', '周五', '周六', '周日'][index]}</span>
              <h3>{date.slice(5)}{date === today && <small>今天</small>}</h3></div>
            <div className="calendar-day-events">
              {inDay.map((event) => <EventCard key={event.id} event={event} zone={zone} date={date} onEdit={() => open({ kind: 'event', record: event })} />)}
              {!inDay.length && <p className="day-empty">暂无日程</p>}
            </div>
          </section>
        })}
      </div>
    </div>}
    {!calendar.isPending && !calendar.isError && !events.length && <p className="empty-note">{needsConfirmation
      ? '本周还没有日程。先在上方确认日历时区，再新增日程或可用窗口。'
      : '本周还没有日程。收到面试邀约后，可从“新增日程”或对应面试轮次开始。'}</p>}
    <section className="availability-section" aria-labelledby="availability-title">
      <div className="section-heading"><div><span className="section-label">没有预约，不等于全天有空</span><h2 id="availability-title">可用于准备的时间</h2></div></div>
      <p className="muted">只用于自主准备及后续准备计划。面试、笔试、课程等外部固定日程无需位于这些窗口内；窗口本身不会占用日程。</p>
      {!calendar.isPending && !calendar.isError && !windows.length && <div className="empty-panel">这一周尚未设置可用窗口。需要安排准备时，请先明确你有空的时间。</div>}
      <div className="availability-list">{!calendar.isError && windows.map((window) => <WindowCard key={window.id} window={window} zone={zone}
        onEdit={() => open({ kind: 'window', record: window })} />)}</div>
    </section>
  </main>
}

function EventCard({ event, zone, date, onEdit }: { event: CalendarEvent; zone: string; date: string; onEdit: () => void }) {
  return <article className={`calendar-event calendar-event--${event.kind.toLowerCase()}${event.status === 'CANCELLED' ? ' calendar-event--cancelled' : ''}`}>
    <span className="event-kind">{eventKinds.find((kind) => kind.value === event.kind)?.label} · {event.status === 'CANCELLED' ? '已取消' : '正式日程'}</span>
    <h4><button onClick={onEdit} aria-label={`查看或编辑${event.title}`}>{event.title}</button></h4>
    <p><time dateTime={event.starts_at}>{formatRange(event.starts_at, event.ends_at, zone)}</time></p>
    {localDate(event.starts_at, zone) !== date && <p className="field-hint">跨日继续</p>}
    {event.application_id && <Link className="event-link" to={`/applications/${event.application_id}`}>查看关联投递{event.interview_id ? '与轮次' : ''} →</Link>}
    {event.learning_task_id && <Link className="event-link" to={`/learning/tasks/${event.learning_task_id}`}>查看学习任务 →</Link>}
  </article>
}

function WindowCard({ window, zone, onEdit }: { window: Availability; zone: string; onEdit: () => void }) {
  return <article className="availability-card"><div><h3>{window.title}</h3><p>{formatRange(window.starts_at, window.ends_at, zone)}</p></div>
    <button className="text-button" onClick={onEdit} aria-label={`编辑可用窗口${window.title}`}>编辑窗口</button></article>
}

function SettingsEditor({ owner, settings, onClose, onReload }: {
  owner: string; settings: CalendarSettings; onClose: () => void; onReload: (settings: CalendarSettings) => void
}) {
  const [zone, setZone] = useState(settings.time_zone)
  const [error, setError] = useState<Error | null>(null)
  const titleRef = useRef<HTMLHeadingElement>(null)
  const cache = useQueryClient()
  const guard = usePrivateDataGuard(owner, ['calendar'])
  useEffect(() => { titleRef.current?.focus() }, [])
  const save = useMutation({
    mutationKey: ['save-calendar-settings', owner],
    mutationFn: () => guard.run(() => calendarApi.confirmZone(owner, zone, settings.revision)),
    onSuccess: async (updated) => {
      if (!guard.active()) return
      cache.setQueryData<User | null>(['session'], (current) => current ? { ...current, time_zone: updated.time_zone } : current)
      await refreshCalendar(cache, owner)
      if (guard.active()) onClose()
    },
  })
  const reload = useMutation({
    mutationKey: ['reload-calendar-settings', owner], mutationFn: () => guard.run(() => calendarApi.settings(owner)),
    onSuccess: (current) => { if (guard.active()) onReload(current) },
  })
  return <form id="calendar-timezone-editor" className="panel form-stack timezone-editor" onSubmit={(event) => {
    event.preventDefault()
    if (!validZone(zone)) { setError(new Error('请输入有效的 IANA 时区。')); return }
    setError(null); save.mutate()
  }}>
    <h2 ref={titleRef} tabIndex={-1}>确认日历时区</h2><p className="muted">只改变显示与新输入的时区，不改变已有日程的实际时间，也不移动纯日期的跟进标记。</p>
    <fieldset className="form-stack" disabled={save.isPending || reload.isPending}>
      <TimeZoneField value={zone} onChange={setZone} />
      <div className="form-actions">
        <button className="button" type="submit">{save.isPending ? '正在保存…' : '确认使用此时区'}</button>
        <button className="button button--plain" type="button" onClick={() => setZone('Asia/Shanghai')}>选择上海时区</button>
        <button className="text-button" type="button" onClick={onClose}>取消</button>
      </div>
      <ErrorNotice error={error ?? save.error ?? reload.error} />
      {save.error instanceof ApiError && save.error.code === 'VERSION_CONFLICT' && <button type="button" className="text-button" onClick={() => reload.mutate()}>重新载入最新设置后确认</button>}
    </fieldset>
  </form>
}
