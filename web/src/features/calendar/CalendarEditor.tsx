import { useEffect, useRef, useState } from 'react'
import { useForm } from 'react-hook-form'
import { zodResolver } from '@hookform/resolvers/zod'
import { useMutation, useQueryClient } from '@tanstack/react-query'
import { Link } from 'react-router'
import { z } from 'zod'
import { calendarApi, eventKinds, kindSchema } from '../../api/calendar'
import type { Availability, CalendarEvent, EventInput } from '../../api/calendar'
import { ApiError } from '../../api/client'
import { ErrorNotice, FieldError } from '../../components/Feedback'
import { usePrivateDataGuard } from '../../privateData'
import { CalendarLinks } from './CalendarLinks'
import { TaskPicker } from '../learning/TaskPicker'
import { OffsetChoice, refreshCalendar, TimeZoneField } from './shared'
import { CalendarInputError, chooseTime, formatRange, instantMilliseconds, localDateTime, offsetFor, validZone } from './time'

export type CalendarEditorState =
  | { kind: 'event'; record?: CalendarEvent; applicationId?: string; interviewId?: string; learningTaskId?: string; taskTitle?: string }
  | { kind: 'window'; record?: Availability }

const schema = z.object({
  title: z.string().trim().min(1, '请输入日程或窗口名称。').max(160, '名称最多 160 个字符。'),
  kind: kindSchema, starts_local: z.string().min(1, '请选择开始时间。'), ends_local: z.string().min(1, '请选择结束时间。'),
  time_zone: z.string().refine(validZone, '请输入有效的 IANA 时区。'),
  start_offset: z.string(), end_offset: z.string(), deadline_offset: z.string(),
  application_id: z.string(), interview_id: z.string(), learning_task_id: z.string(), deadline_local: z.string(),
  notes: z.string().max(2000, '备注最多 2,000 个字符。'),
})
type Values = z.infer<typeof schema>

function initial(editor: CalendarEditorState, date: string, zone: string): Values {
  const record = editor.record
  const event = editor.kind === 'event' ? editor.record : undefined
  const timeZone = record?.time_zone ?? zone
  return {
    title: record?.title ?? (editor.kind === 'event' ? editor.taskTitle ?? '' : ''),
    kind: event?.kind ?? (editor.kind === 'event' && editor.learningTaskId ? 'PREPARATION' : 'INTERVIEW'), time_zone: timeZone,
    starts_local: record ? localDateTime(record.starts_at, timeZone) : `${date}T09:00`,
    ends_local: record ? localDateTime(record.ends_at, timeZone) : `${date}T10:00`,
    start_offset: record ? offsetFor(record.starts_at, timeZone) : '',
    end_offset: record ? offsetFor(record.ends_at, timeZone) : '',
    deadline_offset: event?.deadline_at ? offsetFor(event.deadline_at, timeZone) : '',
    application_id: event?.application_id ?? (editor.kind === 'event' ? editor.applicationId ?? '' : ''),
    interview_id: event?.interview_id ?? (editor.kind === 'event' ? editor.interviewId ?? '' : ''),
    learning_task_id: event?.learning_task_id ?? (editor.kind === 'event' ? editor.learningTaskId ?? '' : ''),
    deadline_local: event?.deadline_at ? localDateTime(event.deadline_at, timeZone) : '',
    notes: event?.notes ?? '',
  }
}

export function CalendarEditor({ editor, owner, date, zone, onSaved, onClose }: {
  editor: CalendarEditorState; owner: string; date: string; zone: string
  onSaved: (start?: string) => void; onClose: () => void
}) {
  const cache = useQueryClient()
  const guard = usePrivateDataGuard(owner, ['calendar', 'learning_tasks'])
  const [basis, setBasis] = useState(editor)
  const [localError, setLocalError] = useState<Error | null>(null)
  const [confirmCancel, setConfirmCancel] = useState(false)
  const titleRef = useRef<HTMLHeadingElement>(null)
  const attempt = useRef<{ fingerprint: string; key: string } | null>(null)
  const form = useForm<Values>({ resolver: zodResolver(schema), defaultValues: initial(editor, date, zone) })
  const values = form.watch()
  const isEvent = basis.kind === 'event'
  const record = basis.record
  useEffect(() => { titleRef.current?.focus() }, [])
  const save = useMutation({
    mutationKey: ['save-calendar', owner],
    mutationFn: ({ input, key }: { input: EventInput; key: string }) => guard.run(async () => {
      if (basis.kind === 'event') return basis.record
        ? calendarApi.editEvent(owner, basis.record.id, input, basis.record.version) : calendarApi.createEvent(owner, input, key)
      const window = { title: input.title, starts_at: input.starts_at, ends_at: input.ends_at, time_zone: input.time_zone }
      return basis.record ? calendarApi.editWindow(owner, basis.record.id, window, basis.record.version) : calendarApi.createWindow(owner, window, key)
    }),
    onSuccess: async (_result, { input }) => {
      if (!guard.active()) return
      await refreshCalendar(cache, owner)
      if (guard.active()) onSaved(input.starts_at)
    },
    onError: (error) => { if (guard.active() && error instanceof ApiError && error.status === 409) return refreshCalendar(cache, owner) },
  })
  const cancel = useMutation({
    mutationKey: ['cancel-calendar', owner],
    mutationFn: () => guard.run(async () => {
      if (!record) throw new Error('请先选择已有记录。')
      return isEvent ? calendarApi.cancelEvent(owner, record.id, record.version) : calendarApi.cancelWindow(owner, record.id, record.version)
    }),
    onSuccess: async () => { if (!guard.active()) return; await refreshCalendar(cache, owner); if (guard.active()) onSaved() },
    onError: (error) => { if (guard.active() && error instanceof ApiError && error.status === 409) return refreshCalendar(cache, owner) },
  })
  const reload = useMutation({
    mutationKey: ['reload-calendar', owner],
    mutationFn: () => guard.run<CalendarEditorState>(async () => {
      if (!record) throw new Error('请先选择已有记录。')
      return isEvent ? { kind: 'event', record: await calendarApi.event(owner, record.id) }
        : { kind: 'window', record: await calendarApi.window(owner, record.id) }
    }),
    onSuccess: (next) => {
      if (!guard.active()) return
      setBasis(next); form.reset(initial(next, date, zone)); save.reset(); cancel.reset(); setLocalError(null); setConfirmCancel(false)
    },
  })
  const error = localError ?? reload.error ?? cancel.error ?? save.error
  const busy = save.isPending || cancel.isPending || reload.isPending

  function submit(values: Values) {
    try {
      const start = chooseTime(values.starts_local, values.time_zone, values.start_offset, '开始时间',
        record && { instant: record.starts_at, zone: record.time_zone })
      const end = chooseTime(values.ends_local, values.time_zone, values.end_offset, '结束时间',
        record && { instant: record.ends_at, zone: record.time_zone })
      if (instantMilliseconds(end) < instantMilliseconds(start) || start === end) throw new CalendarInputError('结束时间必须晚于开始时间。')
      const priorDeadline = basis.kind === 'event' ? basis.record?.deadline_at : null
      const input: EventInput = {
        title: values.title, kind: values.kind, starts_at: start, ends_at: end, time_zone: values.time_zone,
        application_id: values.application_id || null, interview_id: values.interview_id || null,
        learning_task_id: values.learning_task_id || null,
        notes: values.notes || null, deadline_at: isEvent && values.kind === 'PREPARATION' && values.deadline_local
          ? chooseTime(values.deadline_local, values.time_zone, values.deadline_offset, '截止时间',
            priorDeadline && record ? { instant: priorDeadline, zone: record.time_zone } : undefined) : null,
      }
      const fingerprint = JSON.stringify(input)
      if (!record && attempt.current && attempt.current.fingerprint !== fingerprint && save.error instanceof ApiError &&
        (save.error.status === 0 || save.error.status >= 500 || save.error.code === 'INVALID_RESPONSE')) {
        throw new CalendarInputError('上次提交结果尚未确认。请先在日程中确认是否已创建，或恢复原内容重试；不会用新编号重复创建。')
      }
      if (attempt.current?.fingerprint !== fingerprint) attempt.current = { fingerprint, key: crypto.randomUUID() }
      setLocalError(null)
      save.mutate({ input, key: attempt.current.key })
    } catch (error) {
      if (!(error instanceof CalendarInputError)) throw error
      setLocalError(error)
    }
  }

  return <section className="panel calendar-editor" aria-labelledby="calendar-editor-title">
    <div className="section-heading">
      <div><span className="section-label">{isEvent ? '正式日程 · 面试提醒需单独设置' : '明确留给准备的时间 · 不代表忙碌预约'}</span>
        <h2 id="calendar-editor-title" ref={titleRef} tabIndex={-1}>{record ? isEvent ? '编辑日程 / 改期' : '编辑可用窗口' : isEvent ? '新增日程' : '新增可用窗口'}</h2></div>
      <button className="text-button" onClick={onClose} disabled={busy}>关闭编辑</button>
    </div>
    {record && <p className="muted">基于版本 {record.version} 编辑。当前时间：{formatRange(record.starts_at, record.ends_at, record.time_zone)}（{record.time_zone}）。不改时间字段时，保留原时间点的秒数与精度。</p>}
    <form className="form-stack" onSubmit={form.handleSubmit(submit)} noValidate>
      <fieldset className="form-stack" disabled={busy || record?.status === 'CANCELLED'}>
        <div className="form-grid">
          <label>{isEvent ? '日程名称' : '窗口名称'}<input {...form.register('title')} maxLength={160} placeholder={isEvent ? '例如：星桥科技 · 技术一面' : '例如：周三晚上的准备时间'} />
            <FieldError message={form.formState.errors.title?.message} /></label>
          {isEvent && <label>日程类型<select {...form.register('kind', { onChange: () => {
            form.setValue('interview_id', ''); form.setValue('learning_task_id', '')
          } })}>
            {eventKinds.map((kind) => <option key={kind.value} value={kind.value}>{kind.label}</option>)}
          </select></label>}
        </div>
        <TimeZoneField value={values.time_zone} onChange={(value) => {
          form.setValue('time_zone', value); form.setValue('start_offset', ''); form.setValue('end_offset', ''); form.setValue('deadline_offset', '')
        }} />
        <FieldError message={form.formState.errors.time_zone?.message} />
        <div className="form-grid">
          <label>开始时间<input type="datetime-local" min="1000-01-01T00:00" max="9999-12-31T23:59"
            {...form.register('starts_local', { onChange: () => form.setValue('start_offset', '') })} />
            <FieldError message={form.formState.errors.starts_local?.message} /></label>
          <label>结束时间<input type="datetime-local" min="1000-01-01T00:00" max="9999-12-31T23:59"
            {...form.register('ends_local', { onChange: () => form.setValue('end_offset', '') })} />
            <FieldError message={form.formState.errors.ends_local?.message} /></label>
          <OffsetChoice local={values.starts_local} zone={values.time_zone} label="开始时间" value={values.start_offset} onChange={(value) => form.setValue('start_offset', value)} />
          <OffsetChoice local={values.ends_local} zone={values.time_zone} label="结束时间" value={values.end_offset} onChange={(value) => form.setValue('end_offset', value)} />
        </div>
        {isEvent && values.kind === 'PREPARATION' && <>
          <p className="copy-hint">准备安排必须在明确录入的可用窗口内，并避开正式日程。可关联已有学习任务，不会自动创建任务或 AI 计划。</p>
          <TaskPicker owner={owner} value={values.learning_task_id} onChange={(task) => {
            form.setValue('learning_task_id', task?.id ?? '')
            if (task) { form.setValue('application_id', task.application_id ?? ''); form.setValue('interview_id', '') }
          }} />
          <label>准备截止时间（选填）<input type="datetime-local" {...form.register('deadline_local', { onChange: () => form.setValue('deadline_offset', '') })} /></label>
          <OffsetChoice local={values.deadline_local} zone={values.time_zone} label="截止时间" value={values.deadline_offset} onChange={(value) => form.setValue('deadline_offset', value)} />
        </>}
        {isEvent && !values.learning_task_id && <CalendarLinks owner={owner} applicationId={values.application_id} interviewId={values.interview_id}
          allowInterview={values.kind === 'INTERVIEW' || values.kind === 'EXAM'}
          onApplication={(value) => { form.setValue('application_id', value); form.setValue('interview_id', '') }}
          onInterview={(value) => form.setValue('interview_id', value)} />}
        {isEvent && <label>日程备注（选填）<textarea {...form.register('notes')} maxLength={2000} rows={3} />
          <FieldError message={form.formState.errors.notes?.message} /></label>}
        <div className="form-actions">
          <button className="button" type="submit">{save.isPending ? '正在保存…' : record ? '保存改期与修改' : isEvent ? '创建日程' : '保存可用窗口'}</button>
          {record && <button className="text-button cancel-action" type="button" onClick={() => setConfirmCancel(true)}>{isEvent ? '取消这次预约' : '移除可用窗口'}</button>}
        </div>
      </fieldset>
      {record?.status === 'CANCELLED' && <p className="muted">此记录已取消并保留历史。如需再次安排，请新建日程。</p>}
      {confirmCancel && <div className="cancellation-confirm">
        <p>{isEvent ? '确认取消这次预约？时间会释放，关联的面试轮次不会自动取消。' : '确认移除这个可用窗口？若已有准备安排依赖它，本次移除会被拒绝。'}</p>
        <button type="button" className="button button--small button--plain" disabled={busy} onClick={() => { setLocalError(null); cancel.mutate() }}>确认{isEvent ? '取消预约' : '移除窗口'}</button>
        <button type="button" className="text-button" onClick={() => setConfirmCancel(false)} disabled={busy}>保留记录</button>
      </div>}
      <ErrorNotice error={error} />
      {error instanceof ApiError && error.details.conflict_id && <Link className="back-link" to={`/calendar?event=${error.details.conflict_id}`}>查看冲突日程</Link>}
      {record && error instanceof ApiError && error.code === 'VERSION_CONFLICT' && <button type="button" className="button button--plain" disabled={busy}
        onClick={() => reload.mutate()}>放弃此草稿，载入服务器最新记录</button>}
    </form>
  </section>
}
