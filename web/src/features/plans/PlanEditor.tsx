import { useState } from 'react'
import { useFieldArray, useForm } from 'react-hook-form'
import { zodResolver } from '@hookform/resolvers/zod'
import { z } from 'zod'
import type { CalendarSettings } from '../../api/calendar'
import { planItemSchema, plansApi } from '../../api/plans'
import type { EditPlan, Plan, PlanItem } from '../../api/plans'
import { FieldError } from '../../components/Feedback'
import { OffsetChoice, TimeZoneField } from '../calendar/shared'
import { chooseTime, localDateTime, offsetFor, validZone } from '../calendar/time'
import type { PlanContext } from './PlanPages'
import { PlanError } from './presentation'
import { uncertainPlan, usePlanCommand } from './state'

const itemFields = z.object({
  id: z.uuid(), title: z.string().trim().min(1, '请输入任务名称。').max(160), notes: z.string().max(2000),
  reason: z.string().trim().min(1, '请输入采用理由。').max(2000), recommendation: z.string(), duration: z.int('请输入整数分钟。'),
  scheduled: z.boolean(), starts: z.string(), ends: z.string(), deadline: z.string(),
  zone: z.string().refine(validZone, '请输入有效的 IANA 时区。'), startOffset: z.string(), endOffset: z.string(), deadlineOffset: z.string(),
  reminders: z.array(z.int()).max(2),
})
const schema = z.object({ items: z.array(itemFields).min(1, '请至少保留一项任务。').max(10, '最多 10 项任务。') })
type Values = z.infer<typeof schema>

function fields(item: PlanItem, defaultZone: string): Values['items'][number] {
  const zone = item.slot?.time_zone ?? defaultZone
  const local = (value: string | null | undefined) => value ? validZone(zone) ? localDateTime(value, zone) : value.slice(0, 16) : ''
  const offset = (value: string | null | undefined) => value && validZone(zone) ? offsetFor(value, zone) : ''
  return {
    id: item.id, title: item.title, notes: item.notes ?? '', reason: item.reason, recommendation: item.recommendation_index?.toString() ?? '',
    duration: item.duration_minutes, scheduled: Boolean(item.slot), zone, starts: local(item.slot?.starts_at),
    ends: local(item.slot?.ends_at), deadline: local(item.deadline_at), startOffset: offset(item.slot?.starts_at),
    endOffset: offset(item.slot?.ends_at), deadlineOffset: offset(item.deadline_at), reminders: item.reminder_minutes,
  }
}

export function PlanEditor({ context, plan, calendar, current, recommendations, saved, reload, close }: {
  context: PlanContext; plan: Plan; calendar?: CalendarSettings; current: boolean; recommendations: string[]
  saved: (value: Plan) => void; reload: () => Promise<Plan | undefined>; close: () => void
}) {
  const [basis, setBasis] = useState(plan)
  const [calendarChoice, setCalendarChoice] = useState<number | null>(null)
  const [localError, setLocalError] = useState<Error | null>(null)
  const [reloading, setReloading] = useState(false)
  const form = useForm<Values>({ resolver: zodResolver(schema),
    defaultValues: { items: plan.items.map(item => fields(item, context.user.time_zone)) } })
  const rows = useFieldArray({ control: form.control, name: 'items', keyName: 'rowKey' })
  const values = form.watch('items')
  const save = usePlanCommand<EditPlan, Plan>(context.scope, context.guard, 'edit',
    (input, _key, signal) => plansApi.edit(context.scope.owner, context.scope.analysis, plan.id, input, signal), saved)
  const stale = basis.revision !== plan.revision
  const frozen = save.isPending || save.hasIntent() || reloading || !current || stale || plan.state !== 'DRAFT'
  function submit(value: Values) {
    setLocalError(null)
    try {
      if (!current || stale || !calendar || calendarChoice !== calendar.revision || plan.state !== 'DRAFT') {
        throw new Error('请核对计划来源和版本，并明确采用当前日历版本。旧输入不会自动改绑。')
      }
      const items = value.items.map(item => {
        const previous = basis.items.find(old => old.id === item.id)
        const original = (instant: string | null | undefined) => instant
          ? { instant, zone: previous?.slot?.time_zone ?? context.user.time_zone } : undefined
        return planItemSchema.parse({
          id: item.id, title: item.title, notes: item.notes || null, reason: item.reason,
          recommendation_index: item.recommendation === '' ? null : Number(item.recommendation),
          duration_minutes: item.duration, reminder_minutes: item.reminders,
          deadline_at: item.deadline ? chooseTime(item.deadline, item.zone, item.deadlineOffset, '截止时间', original(previous?.deadline_at)) : null,
          slot: item.scheduled ? {
            starts_at: chooseTime(item.starts, item.zone, item.startOffset, '安排开始', original(previous?.slot?.starts_at)),
            ends_at: chooseTime(item.ends, item.zone, item.endOffset, '安排结束', original(previous?.slot?.ends_at)),
            time_zone: item.zone,
          } : null,
        })
      })
      save.mutate({ revision: basis.revision, calendar_revision: calendarChoice, items })
    } catch (error) {
      if (error instanceof z.ZodError) setLocalError(new Error(error.issues[0]?.message ?? '请检查草稿输入。'))
      else if (error instanceof Error) setLocalError(error)
      else throw error
    }
  }
  const loadCurrent = async () => {
    setReloading(true)
    try {
      const value = await reload()
      if (!value || !context.guard.active()) return
      setBasis(value); setCalendarChoice(null); save.clear(); setLocalError(null)
      form.reset({ items: value.items.map(item => fields(item, context.user.time_zone)) })
    } finally { if (context.guard.active()) setReloading(false) }
  }
  return <section className="panel plan-section" aria-label="编辑计划草稿">
    <div className="section-heading"><h2>编辑草稿 · 基于计划版本 {basis.revision}</h2>
      <button className="text-button" disabled={save.isPending} onClick={close}>关闭编辑</button></div>
    <p>保存只更新草稿并使旧确认失效。时长、期限、可用窗口、冲突及提醒有效性由服务端评估；本页不自行排期。</p>
    {stale && <p className="plan-warning">已知计划版本已变化；你的输入仍保留，但不能覆盖新版本。</p>}
    {!current && <p className="plan-warning">来源变化或能力 / 日历尚未核对，不能保存；不会自动替换引用。</p>}
    <form className="form-stack" onSubmit={form.handleSubmit(submit)} noValidate>
      <fieldset disabled={frozen} className="form-stack">
        <label className="plan-check"><input type="checkbox" checked={calendarChoice !== null && calendarChoice === calendar?.revision}
          disabled={!calendar} onChange={event => setCalendarChoice(event.target.checked && calendar ? calendar.revision : null)} />
          明确采用当前日历版本 {calendar?.revision ?? '尚未读取'}（保存后重新审核）</label>
        {rows.fields.map((row, index) => {
          const item = values[index]
          const errors = form.formState.errors.items?.[index]
          return <fieldset className="plan-editor-item form-stack" key={row.rowKey}><legend>任务 {index + 1}</legend>
            <label>任务名称<input maxLength={160} {...form.register(`items.${index}.title`)} /><FieldError message={errors?.title?.message} /></label>
            <label>采用理由<textarea rows={2} maxLength={2000} {...form.register(`items.${index}.reason`)} /><FieldError message={errors?.reason?.message} /></label>
            <label>备注（选填）<textarea rows={2} maxLength={2000} {...form.register(`items.${index}.notes`)} /><FieldError message={errors?.notes?.message} /></label>
            <label>建议引用<select {...form.register(`items.${index}.recommendation`)}>
              <option value="">人工理由 · 不声明报告引用</option>
              {recommendations.map((text, at) => <option key={at} value={at}>建议 {at + 1} · {text}</option>)}
              {item.recommendation !== '' && !recommendations[Number(item.recommendation)] &&
                <option value={item.recommendation}>旧引用 {item.recommendation} · 请重新核对</option>}
            </select></label>
            <label>预计分钟数<input type="number" step={1} {...form.register(`items.${index}.duration`, { valueAsNumber: true })} />
              <FieldError message={errors?.duration?.message} /></label>
            <TimeZoneField value={item.zone} onChange={value => {
              form.setValue(`items.${index}.zone`, value); form.setValue(`items.${index}.startOffset`, '')
              form.setValue(`items.${index}.endOffset`, ''); form.setValue(`items.${index}.deadlineOffset`, '')
            }} />
            <FieldError message={errors?.zone?.message} />
            {!validZone(item.zone) && <p className="plan-warning">原时区不可识别；保留时间文本，请修正时区和偏移后保存。</p>}
            <label>准备截止时间（缺失会保留为问题）<input type="datetime-local" {...form.register(`items.${index}.deadline`, {
              onChange: () => form.setValue(`items.${index}.deadlineOffset`, ''),
            })} /></label>
            <OffsetChoice local={item.deadline} zone={item.zone} label={`任务 ${index + 1} 截止时间`} value={item.deadlineOffset}
              onChange={value => form.setValue(`items.${index}.deadlineOffset`, value)} />
            <label className="plan-check"><input type="checkbox" {...form.register(`items.${index}.scheduled`)} />指定准备日程时段</label>
            {item.scheduled && <div className="form-grid">
              <label>安排开始<input type="datetime-local" {...form.register(`items.${index}.starts`, { onChange: () => form.setValue(`items.${index}.startOffset`, '') })} /></label>
              <label>安排结束<input type="datetime-local" {...form.register(`items.${index}.ends`, { onChange: () => form.setValue(`items.${index}.endOffset`, '') })} /></label>
              <OffsetChoice local={item.starts} zone={item.zone} label={`任务 ${index + 1} 安排开始`} value={item.startOffset}
                onChange={value => form.setValue(`items.${index}.startOffset`, value)} />
              <OffsetChoice local={item.ends} zone={item.zone} label={`任务 ${index + 1} 安排结束`} value={item.endOffset}
                onChange={value => form.setValue(`items.${index}.endOffset`, value)} />
            </div>}
            <div className="form-grid">{[...new Set([60, 1440, ...item.reminders])].map(minutes =>
              <label key={minutes} className="plan-check"><input type="checkbox" checked={item.reminders.includes(minutes)}
                onChange={event => form.setValue(`items.${index}.reminders`, event.target.checked
                  ? [...item.reminders, minutes] : item.reminders.filter(value => value !== minutes))} />
                {minutes === 60 ? '提前 1 小时' : minutes === 1440 ? '提前 24 小时' : `原有无效选项 ${minutes} 分钟（请移除）`}站内提醒</label>)}</div>
            <button type="button" className="text-button" disabled={rows.fields.length === 1} onClick={() => rows.remove(index)}>移除此任务项</button>
          </fieldset>
        })}
        <FieldError message={form.formState.errors.items?.message} />
        <button type="button" className="text-button" disabled={rows.fields.length >= 10} onClick={() => rows.append(fields({
          id: crypto.randomUUID(), title: '', reason: '', duration_minutes: 30, reminder_minutes: [],
        }, context.user.time_zone))}>添加人工理由任务（最多 10 项）</button>
        <button className="button" type="submit" disabled={!calendar || calendarChoice !== calendar.revision}>保存草稿，不执行</button>
      </fieldset>
      <PlanError error={localError ?? save.error} />
      {save.isError && <p className="plan-warning">当前输入和原版本保留。保存可能已完成时，重发仍使用原内容和版本，不会覆盖新版本。</p>}
      {save.isError && <button className="button button--plain" type="button" onClick={save.replay}>重发同一保存请求</button>}
      {(save.isError || stale) && !uncertainPlan(save.error) && <button className="text-button" type="button" disabled={reloading}
        onClick={() => { void loadCurrent() }}>放弃当前输入，载入最新审核版本</button>}
    </form>
  </section>
}
