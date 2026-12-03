import { useRef, useState } from 'react'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Link, useOutletContext, useParams } from 'react-router'
import { z } from 'zod'
import { api, ApiError, interviewStatuses } from '../../api/client'
import type { User } from '../../api/client'
import { notificationsApi } from '../../api/notifications'
import type { Reminder, ReminderSettings } from '../../api/notifications'
import { ErrorNotice, Loading } from '../../components/Feedback'
import { isCurrentUser } from '../../session'
import { usePrivateDataGuard } from '../../privateData'
import { formatRange } from '../calendar/time'

const states: Record<Reminder['state'], string> = {
  PENDING: '等待计划时间', QUEUED: '等待后台处理', GENERATED: '站内通知已生成', DISABLED: '提醒已关闭',
  SUPERSEDED: '旧安排已失效', INACTIVE: '轮次不再待面试', COALESCED: '已合并到更近的提醒', EXPIRED: '已过开始时间，不再补发', FAILED: '未完成，可查看恢复状态',
}
const problems: Record<NonNullable<Reminder['problem']>, string> = {
  DISPATCH_FAILED: '派发次数已用尽。依赖恢复后可显式恢复，不会清除原有尝试记录。',
  EXECUTION_FAILED: '本轮后台处理未完成。仍在有效时间内时可发起一次新的有限重试。',
  INPUT_UNAVAILABLE: '本次处理输入已失效。仍有效的安排可通过明确恢复建立新的一次处理。',
  INVALID_RESULT: '后台结果与当前提醒不匹配，未生成通知。可在检查服务后明确恢复。',
}
type Draft = Pick<ReminderSettings, 'minutes' | 'version'>

export function InterviewRemindersPage() {
  const { id, interview } = useParams()
  if (!id || !interview || !z.uuid().safeParse(id).success || !z.uuid().safeParse(interview).success) {
    return <main className="page"><ErrorNotice error={new Error('投递或面试编号格式不正确。')} /></main>
  }
  return <InterviewReminders key={`${id}:${interview}`} applicationId={id} interviewId={interview} />
}

function InterviewReminders({ applicationId, interviewId }: { applicationId: string; interviewId: string }) {
  const user = useOutletContext<User>()
  const guard = usePrivateDataGuard(user.id, ['reminders'])
  const cache = useQueryClient()
  const key = ['reminder-settings', user.id, applicationId, interviewId]
  const [draft, setDraft] = useState<Draft | null>(null)
  const [saved, setSaved] = useState('')
  const application = useQuery({
    queryKey: ['application', user.id, applicationId], enabled: () => isCurrentUser(user.id),
    queryFn: ({ signal }) => api.application(user.id, applicationId, signal),
  })
  const settings = useQuery({
    queryKey: key, enabled: () => isCurrentUser(user.id),
    queryFn: ({ signal }) => notificationsApi.settings(user.id, applicationId, interviewId, signal),
    refetchInterval: (query) => query.state.status === 'error' ? false : 10_000,
  })
  const save = useMutation({
    mutationKey: ['save-reminders', user.id, interviewId],
    mutationFn: (input: Draft) => guard.run(() => notificationsApi.save(user.id, applicationId, interviewId, input)),
    onSuccess: (value) => {
      if (!guard.active()) return
      cache.setQueryData(key, value)
      setDraft(null)
      setSaved(value.minutes.length ? '提醒设置已保存。通知生成后会出现在站内通知中心。' : '本轮提醒已关闭。已经生成的通知仍保留。')
    },
    onError: () => { if (guard.active()) void settings.refetch() },
  })
  if (application.isPending || settings.isPending) return <Loading />
  if (application.isError || settings.isError || !application.data || !settings.data) {
    return <main className="page"><Link className="back-link" to={`/applications/${applicationId}`}>← 返回投递详情</Link>
      <ErrorNotice error={application.error || settings.error} onRetry={() => { void application.refetch(); void settings.refetch() }} /></main>
  }
  const value = settings.data
  const round = value.interview
  const selected = draft ?? { minutes: value.minutes, version: value.version }
  const stale = Boolean(draft && draft.version !== value.version)
  const conflict = stale || (save.error instanceof ApiError && save.error.code === 'VERSION_CONFLICT')
  const select = (minutes: 60 | 1440, checked: boolean) => {
    setSaved('')
    setDraft({ version: selected.version, minutes: checked ? [...selected.minutes, minutes] : selected.minutes.filter((item) => item !== minutes) })
  }
  const refresh = () => { if (isCurrentUser(user.id)) void cache.invalidateQueries({ queryKey: key }) }
  return <main className="page narrow-page reminders-page">
    <Link className="back-link" to={`/applications/${applicationId}`}>← {application.data.company_name} · 投递详情</Link>
    <div className="page-heading"><div><span className="section-label">面试详情 · 站内提醒</span><h1>{round.round_name}</h1>
      <p className="detail-job">{application.data.job_title} · {application.data.company_name}</p></div>
      <span className="stage-pill">{interviewStatuses.find((status) => status.value === round.status)?.label}</span></div>
    <section className="panel reminder-booking" aria-labelledby="reminder-booking-title">
      <h2 id="reminder-booking-title">当前预约</h2>
      <p>{round.scheduled_start && round.scheduled_end
        ? `${formatRange(round.scheduled_start, round.scheduled_end, user.time_zone)}（${user.time_zone}）`
        : '尚无有效预约。设置会保留，安排日程后才会建立对应的提醒。'}</p>
      {round.notes && <p className="preserve-lines">{round.notes}</p>}
      <div className="form-actions">
        {round.calendar_event_id ? <Link className="button button--small button--plain" to={`/calendar?event=${round.calendar_event_id}`}>查看预约 / 改期</Link>
          : round.status === 'PLANNED' && <Link className="button button--small button--plain" to={`/calendar?application=${applicationId}&interview=${interviewId}`}>安排日程</Link>}
        <Link className="button button--small button--plain" to={`/applications/${applicationId}/interviews/${interviewId}/materials`}>查看面试素材</Link>
      </div>
    </section>
    <section className="panel reminder-settings" aria-labelledby="reminder-settings-title">
      <div className="section-heading"><div><span className="section-label">默认关闭 · 保存后生效</span><h2 id="reminder-settings-title">提前多久提醒</h2></div>
        <span className="stage-pill">{value.minutes.length ? '已开启站内提醒' : '未开启提醒'}</span></div>
      <form className="form-stack" onSubmit={(event) => {
        event.preventDefault()
        setDraft(selected)
        setSaved('')
        save.mutate(selected)
      }}>
        <fieldset className="reminder-options" disabled={save.isPending} aria-describedby="reminder-policy">
          <legend className="sr-only">选择提前量；都不勾选即关闭提醒</legend>
          {([1440, 60] as const).map((minutes) => <label key={minutes} className="reminder-option">
            <input type="checkbox" checked={selected.minutes.includes(minutes)}
              disabled={round.status !== 'PLANNED' && !selected.minutes.includes(minutes)}
              onChange={(event) => select(minutes, event.target.checked)} />
            <span><strong>提前 {minutes === 1440 ? '24 小时' : '1 小时'}</strong>
              <span>{minutes === 1440 ? '提前回顾资料和行程' : '临近面试，再确认一次准备'}</span></span>
          </label>)}
        </fieldset>
        <p className="field-hint">都不勾选并保存，即关闭本轮提醒。已完成或取消的轮次不能开启新提醒。</p>
        <div className="form-actions"><button className="button" disabled={save.isPending || stale} type="submit">{save.isPending ? '正在保存…' : '保存提醒设置'}</button>
          {draft && <button className="text-button" type="button" disabled={save.isPending}
            onClick={() => { setDraft(null); save.reset(); setSaved(''); void settings.refetch() }}>重新载入设置（放弃当前勾选）</button>}</div>
      </form>
      {conflict && <p className="session-notice">服务端设置已有变化，当前勾选仍保留。请先重新载入，再明确应用所需修改。</p>}
      <ErrorNotice error={save.error} />
      {saved && <p className="success-notice" role="status">{saved}</p>}
    </section>
    <div className="reminder-policy" id="reminder-policy"><strong>提醒规则与本机运行边界</strong>
      <p>24 小时按实际经过时间计算，跨夏令时不一定是前一天的同一钟点。错过提醒时间但面试尚未开始时，只补发最近一条；面试已开始则不再补发。</p>
      <p>仅站内通知，需本地服务和独立 Worker 正常运行，不保证关机时准点提醒。改期、取消或关闭会使尚未生成的旧提醒失效，不撤回已经生成的记录。</p>
    </div>
    <section className="detail-section" aria-labelledby="reminder-records-title">
      <div className="section-heading"><div><span className="section-label">当前预约版本</span><h2 id="reminder-records-title">提醒状态</h2></div>
        <button className="button button--small button--plain" disabled={settings.isFetching} onClick={() => { void settings.refetch() }}>刷新状态</button></div>
      <p className="muted">通知已生成不代表已经读过。<Link className="text-button" to="/notifications">打开通知中心</Link></p>
      {!value.reminders.length && <div className="empty-panel">暂无对应提醒。需要已选择提前量，并有一条有效面试预约。</div>}
      <div className="reminder-records">{value.reminders.map((item) =>
        <ReminderCard key={item.id} reminder={item} owner={user.id} timeZone={user.time_zone} changed={refresh} />)}</div>
    </section>
  </main>
}

function ReminderCard({ reminder, owner, timeZone, changed }: { reminder: Reminder; owner: string; timeZone: string; changed: () => void }) {
  const attempt = useRef<{ version: number; key: string } | null>(null)
  const guard = usePrivateDataGuard(owner, ['reminders'])
  const retry = useMutation({
    mutationKey: ['retry-reminder', owner, reminder.id],
    mutationFn: () => guard.run(() => {
      if (!attempt.current || attempt.current.version !== reminder.version) attempt.current = { version: reminder.version, key: crypto.randomUUID() }
      return notificationsApi.retry(owner, reminder.id, attempt.current.version, attempt.current.key)
    }),
    onSettled: () => { if (guard.active()) changed() },
  })
  return <article className="panel reminder-record" aria-label={`提前 ${reminder.offset_minutes === 1440 ? '24 小时' : '1 小时'}提醒`}>
    <div className="notification-card-heading"><h3>提前 {reminder.offset_minutes === 1440 ? '24 小时' : '1 小时'}</h3>
      <span className="notification-state">{states[reminder.state]}</span></div>
    <p className="muted">计划提醒：{new Date(reminder.due_at).toLocaleString('zh-CN', { timeZone })}</p>
    {reminder.generated_at && <p className="muted">实际生成：{new Date(reminder.generated_at).toLocaleString('zh-CN', { timeZone })}</p>}
    {reminder.problem && <p className="reminder-problem">{problems[reminder.problem]}</p>}
    {reminder.can_retry && <button className="button button--small button--plain" disabled={retry.isPending} onClick={() => retry.mutate()}>恢复这条提醒</button>}
    <ErrorNotice error={retry.error} />
  </article>
}
