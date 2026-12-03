import { useEffect, useRef, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import type { UseQueryResult } from '@tanstack/react-query'
import { Link, useSearchParams } from 'react-router'
import { ApiError } from '../../api/client'
import { analysesApi, snapshotInput } from '../../api/analyses'
import { plansApi, sameBinding } from '../../api/plans'
import type { Plan, PlanBinding, PlanConfirmation, PlanSubmission, SubmitPlan } from '../../api/plans'
import { Loading } from '../../components/Feedback'
import { refreshCalendar } from '../calendar/shared'
import { PlanEditor } from './PlanEditor'
import type { PlanContext } from './PlanPages'
import { BindingDetails, PlanContents, PlanError, planProblem, planStates, planTime } from './presentation'
import { planKeys, unreadablePlan, uncertainPlan, usePlanCalendar, usePlanCommand } from './state'

export function PlanDetail({ context, id }: { context: PlanContext; id: string }) {
  const { scope, guard } = context
  const snapshot = useQuery({
    queryKey: planKeys.plan(scope, id), enabled: () => guard.active() && !context.readError, staleTime: 0, refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => guard.observe(await plansApi.get(scope.owner, scope.analysis, id, signal)),
  })
  const error = context.readError ?? snapshot.error ?? (snapshot.data ? guard.problem(snapshot.data) : null)
  useEffect(() => { if (unreadablePlan(error)) guard.revoke(error!) }, [error, guard])
  if (!snapshot.data && error) return <PlanError error={error} retry={() => { void snapshot.refetch() }} />
  if (snapshot.isPending) return <Loading text="正在读取计划的持久版本…" />
  if (!snapshot.data) return <PlanError error={new Error('没有可读的计划，未展示空成功。')} />
  return <PlanReview context={context} id={id} plan={snapshot.data} snapshot={snapshot} snapshotError={error} />
}

function PlanReview({ context, id, plan, snapshot, snapshotError }: {
  context: PlanContext; id: string; plan: Plan; snapshot: UseQueryResult<Plan, Error>; snapshotError: Error | null
}) {
  const { scope, guard } = context
  const cache = useQueryClient()
  const key = planKeys.plan(scope, id)
  const [search, setSearch] = useSearchParams()
  const confirmationId = search.get('confirmation')?.toLowerCase() ?? ''
  const submissionId = search.get('submission')?.toLowerCase() ?? ''
  const [editing, setEditing] = useState(false)
  const [reviewed, setReviewed] = useState<PlanBinding | null>(null)
  const [executionConsent, setExecutionConsent] = useState(false)
  const [rejectConsent, setRejectConsent] = useState(false)
  const [pollUntil, setPollUntil] = useState(0)
  const [clock, setClock] = useState(Date.now())
  const refreshedResult = useRef<string | null>(null)
  const calendar = usePlanCalendar(scope, guard)
  const sources = useQuery({
    queryKey: [...key, 'source', plan.binding.input_id, plan.binding.input_sha256, plan.revision],
    enabled: () => guard.active() && !snapshotError, staleTime: 0, refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => {
      const history = await analysesApi.history(scope.owner, scope.analysis, signal)
      const entry = history.find(item => item.input.id === plan.binding.input_id)
      const selected = entry && snapshotInput(entry.input)
      const report = entry?.outcome?.report
      if (!entry || entry.input.content_sha256 !== plan.binding.input_sha256 || !selected || !report
        || plan.assessments.some(assessment => assessment.sources.some(reference =>
          !selected.sources.some(source => source.revision_id === reference.revision_id)
          || !report.sources.some(source => source.evidence_id === reference.evidence_id && source.revision_id === reference.revision_id)))) {
        throw new ApiError(200, 'INVALID_RESPONSE', '计划来源与不可变输入或证据引用不一致，未采用当前来源替换。')
      }
      return { input: entry.input, report }
    },
  })
  const confirmationKey = [...key, 'confirmation', confirmationId]
  const confirmation = useQuery({
    queryKey: confirmationKey, enabled: () => guard.active() && !snapshotError && Boolean(confirmationId), staleTime: 0, refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => {
      const value = await plansApi.confirmation(scope.owner, id, confirmationId, signal)
      const previous = cache.getQueryData<PlanConfirmation>(confirmationKey)
      if (previous && (previous.expires_at !== value.expires_at || !sameBinding(previous.binding, value.binding)
        || (previous.state !== 'ACTIVE' && value.state === 'ACTIVE'))) {
        throw new ApiError(409, 'CONFIRMATION_INVALIDATED', '返回了较旧或不一致的确认状态，未采用。')
      }
      return value
    },
  })
  const submissionKey = [...key, 'submission', submissionId, confirmationId]
  const status = useQuery({
    queryKey: submissionKey, enabled: () => guard.active() && !snapshotError && Boolean(submissionId && confirmationId),
    staleTime: 0, refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => {
      const value = await plansApi.submission(scope.owner, id, submissionId, confirmationId, signal)
      const previous = cache.getQueryData<PlanSubmission>(submissionKey)
      if (previous?.state === 'COMPLETED' && (value.state !== 'COMPLETED' || JSON.stringify(previous.result) !== JSON.stringify(value.result))) {
        throw new ApiError(409, 'PLAN_SNAPSHOT_OUTDATED', '原提交结果发生倒退或不一致，未替换原结果。')
      }
      if (value.result && (value.result.resources.length !== plan.items.length
        || value.result.resources.some(resource => !plan.items.some(item => item.id === resource.item_id)))) {
        throw new ApiError(200, 'INVALID_RESPONSE', '提交结果与这份计划的任务项不匹配。')
      }
      return value
    },
    refetchInterval: query => guard.active() && !snapshotError && Date.now() < pollUntil && query.state.status !== 'error'
      && query.state.data?.state === 'PROCESSING' ? 3000 : false,
    refetchIntervalInBackground: false,
  })
  useEffect(() => {
    const error = [snapshot.error, sources.error, calendar.error, confirmation.error, status.error].find(unreadablePlan)
    if (error) guard.revoke(error)
  }, [snapshot.error, sources.error, calendar.error, confirmation.error, status.error, guard])
  useEffect(() => {
    if (!confirmation.data) return
    setClock(Date.now())
    const delay = Math.max(0, Date.parse(confirmation.data.expires_at) - Date.now())
    const timer = window.setTimeout(() => setClock(Date.now()), Math.min(delay + 1, 2_147_483_647))
    return () => window.clearTimeout(timer)
  }, [confirmation.data])
  useEffect(() => {
    if (!pollUntil) return
    const timer = window.setTimeout(() => setPollUntil(0), Math.max(0, pollUntil - Date.now()))
    return () => window.clearTimeout(timer)
  }, [pollUntil])
  useEffect(() => {
    if (!guard.active() || snapshotError || !status.isSuccess || status.data.state !== 'COMPLETED' || refreshedResult.current === status.data.id) return
    refreshedResult.current = status.data.id
    void refreshCalendar(cache, scope.owner)
    void cache.invalidateQueries({ queryKey: [...planKeys.context(scope), 'calendar'] })
    void cache.invalidateQueries({ queryKey: ['notifications', scope.owner] })
    void cache.invalidateQueries({ queryKey: ['notification-count', scope.owner] })
    void cache.invalidateQueries({ queryKey: key })
    void cache.invalidateQueries({ queryKey: planKeys.list(scope) })
  }, [status.data, status.isSuccess, cache, scope.owner, guard, key, snapshotError])
  const refresh = async () => {
    if (!guard.active()) return
    void cache.invalidateQueries({ queryKey: planKeys.scope(scope) })
    void calendar.refetch()
    const result = await snapshot.refetch()
    if (confirmationId && guard.active()) void confirmation.refetch()
    return result.isSuccess && guard.active() ? result.data : undefined
  }
  const confirm = usePlanCommand<{ binding: PlanBinding }, PlanConfirmation>(scope, guard, 'confirm',
    (input, token, signal) => plansApi.confirm(scope.owner, id, input, token, signal),
    value => {
      setExecutionConsent(false)
      setSearch(previous => { const next = new URLSearchParams(previous); next.set('confirmation', value.id); next.delete('submission'); return next }, { replace: true })
      void cache.invalidateQueries({ queryKey: [...key, 'confirmation', value.id] })
    })
  const submit = usePlanCommand<SubmitPlan, PlanSubmission>(scope, guard, 'submit',
    async (input, token, signal) => {
      await cache.cancelQueries({ queryKey: [...key, 'submission'] })
      signal.throwIfAborted()
      return plansApi.submit(scope.owner, id, input, token, signal)
    },
    value => {
      setPollUntil(Date.now() + 60_000)
      setSearch(previous => { const next = new URLSearchParams(previous); next.set('confirmation', value.confirmation_id); next.set('submission', value.id); return next }, { replace: true })
      void cache.invalidateQueries({ queryKey: [...key, 'submission', value.id, value.confirmation_id] })
    },
    // A confirmation is immutable and single-use; an explicit retry after reload keeps its original submission key.
    input => input.confirmation_id)
  const reject = usePlanCommand<{ revision: number }, Plan>(scope, guard, 'reject',
    (input, _token, signal) => plansApi.reject(scope.owner, scope.analysis, id, input.revision, signal),
    value => { guard.observe(value); setRejectConsent(false); setReviewed(null); void refresh() })
  if (snapshotError) return <PlanError error={snapshotError} retry={context.readError ? context.reload : () => { void snapshot.refetch() }} />
  if (sources.isError) return <PlanError error={sources.error} retry={() => { void sources.refetch() }} />
  const sourceCurrent = context.analysis.input.id === plan.binding.input_id
    && context.analysis.input.content_sha256 === plan.binding.input_sha256 && !context.analysis.outdated
    && context.analysis.state === 'COMPLETED' && context.analysis.report !== null
    && plan.outdated_reasons.every(reason => reason === 'CALENDAR_REVISION_CONFLICT')
  const idle = !context.checking && !snapshot.isFetching && !sources.isFetching && !calendar.isFetching
    && !confirm.isPending && !submit.isPending && !reject.isPending
  const current = sourceCurrent && context.commandsAllowed && sources.isSuccess && calendar.isSuccess
  const canConfirm = current && idle && plan.can_confirm && calendar.data?.revision === plan.binding.calendar_revision
    && plan.state === 'DRAFT' && !editing
  const hasReviewed = reviewed !== null && sameBinding(reviewed, plan.binding)
  const active = confirmation.isSuccess && confirmation.data.state === 'ACTIVE' && !confirmation.isFetching
    && sameBinding(confirmation.data.binding, plan.binding) && clock < Date.parse(confirmation.data.expires_at)
  const reminders = plan.items.reduce((count, item) => count + item.reminder_minutes.length, 0)
  return <>
    <section className="panel plan-section">
      <div className="section-heading"><div><h2>{planStates[plan.state]}</h2><p>计划版本 {plan.revision} · 模拟来源标记保留</p></div>
        <button className="button button--plain" disabled={!idle} onClick={() => { void refresh() }}>刷新审核快照</button></div>
      {(!sourceCurrent || plan.outdated_reasons.length > 0) && <div className="plan-warning">
        <strong>来源或日历已变化，不能沿用旧确认</strong>
        <ul>{plan.outdated_reasons.map((reason, index) => <li key={index}>{planProblem(reason)}</li>)}</ul>
        {!sourceCurrent && <p>需重新分析并建立新草稿。不会自动把旧引用改为当前版本。</p>}
      </div>}
      <PlanError error={calendar.error} retry={() => { void calendar.refetch() }} />
      {calendar.isSuccess && <p>计划绑定日历版本 {plan.binding.calendar_revision} · 当前读取版本 {calendar.data.revision} · {calendar.data.time_zone}
        {!calendar.data.time_zone_confirmed ? '（尚未确认时区）' : ''}</p>}
      <div className="form-actions"><Link className="back-link" to="/calendar">核对可用时间与固定日程</Link>
        <Link className="back-link" to={`/applications/${scope.application}/interviews/${scope.interview}/analyses/new`}>重新选择输入并分析</Link>
        {plan.state === 'DRAFT' && <button className="button button--plain" disabled={!current || !idle || editing || submit.hasIntent()}
          onClick={() => { setEditing(true); setReviewed(null); setExecutionConsent(false) }}>编辑任务与安排</button>}</div>
    </section>
    {sources.isPending && <Loading text="正在核对绑定输入与准确证据版本…" />}
    {sources.isSuccess && <PlanContents plan={plan} scope={scope} input={sources.data.input} zone={context.user.time_zone} />}
    {editing && sources.isSuccess && <PlanEditor context={context} plan={plan} calendar={calendar.data} current={current && idle}
      recommendations={sources.data.report.recommendations.map(item => item.text)} reload={refresh} close={() => setEditing(false)}
      saved={value => {
        guard.observe(value); setEditing(false); setReviewed(null); setExecutionConsent(false); confirm.clear()
        void refresh()
      }} />}
    {plan.state === 'DRAFT' && <section className="panel plan-section" aria-label="版本审核与正式提交">
      <h2>先确认版本，再明确提交</h2>
      <p>成功执行将新增 {plan.items.length} 个待办学习任务、{plan.items.length} 个准备日程、{reminders} 条所选站内提醒记录。不是完成记录或掌握证明。</p>
      {!plan.can_confirm && <p className="plan-warning">服务端当前不允许确认，请先处理逐项问题、来源或日历变化。</p>}
      <label className="plan-check"><input type="checkbox" checked={hasReviewed} disabled={!canConfirm || confirm.hasIntent() || submit.hasIntent()}
        onChange={event => setReviewed(event.target.checked ? structuredClone(plan.binding) : null)} />我已逐项审核内容、证据版本与提醒，确认上述精确绑定</label>
      <button className="button" disabled={!canConfirm || !hasReviewed || confirm.hasIntent() || submit.hasIntent()}
        onClick={() => { if (canConfirm && hasReviewed) confirm.mutate({ binding: structuredClone(plan.binding) }) }}>获取服务端确认（尚不执行）</button>
      <PlanError error={confirm.error} />
      {confirm.isError && <button className="button button--plain" disabled={confirm.isPending} onClick={confirm.replay}>重发同一确认请求</button>}
      {confirmationId && <div className="plan-status">
        <h3>服务端确认 · 不是正式写入结果</h3>
        <PlanError error={confirmation.error} retry={() => { void confirmation.refetch() }} />
        {confirmation.isPending && <Loading text="正在核对确认记录…" />}
        {confirmation.isSuccess && <>
          <p>状态：{({ ACTIVE: '读取时有效', EXPIRED: '已过期', CONSUMED: '已消耗', INVALIDATED: '已失效' })[confirmation.data.state]}</p>
          <p>确认到期：{planTime(confirmation.data.expires_at, context.user.time_zone)}。服务端十分钟有效期；同编号重放不会续期。</p>
          {clock >= Date.parse(confirmation.data.expires_at) && <p className="plan-warning">本地时钟已到显示的期限，请核对服务端状态；不能直接执行旧确认。</p>}
          {!sameBinding(confirmation.data.binding, plan.binding) && <p className="plan-warning">确认绑定与当前计划不同，不能执行。</p>}
          <BindingDetails value={confirmation.data.binding} />
        </>}
        <button className="text-button" disabled={confirmation.isFetching} onClick={() => { void confirmation.refetch() }}>核对确认状态</button>
      </div>}
      <label className="plan-check"><input type="checkbox" checked={executionConsent} disabled={!active || !canConfirm || submit.hasIntent()}
        onChange={event => setExecutionConsent(event.target.checked)} />我明确同意现在新增上述任务、日程和所选站内提醒，不标记已完成</label>
      <button className="button" disabled={!active || !canConfirm || !executionConsent || submit.hasIntent()}
        onClick={() => {
          if (active && canConfirm && executionConsent && confirmation.data) submit.mutate({
            confirmation_id: confirmation.data.id, binding: structuredClone(confirmation.data.binding),
          })
        }}>提交正式计划</button>
      <p className="field-hint">30 秒执行租约与十分钟确认到期是不同概念。处理中不代表执行成功，不会按倒计时自动重提。</p>
      {(confirm.isError || (confirmation.isSuccess && !active)) && !submit.hasIntent() && !uncertainPlan(confirm.error) &&
        <button className="text-button" disabled={!idle || confirmation.isFetching} onClick={() => {
          confirm.clear(); setReviewed(null); setExecutionConsent(false)
          setSearch(previous => { const next = new URLSearchParams(previous); next.delete('confirmation'); return next }, { replace: true })
          void refresh()
        }}>重新核对并开始新的版本审核</button>}
      <div className="plan-section"><label className="plan-check"><input type="checkbox" checked={rejectConsent}
        disabled={!idle || submit.hasIntent()} onChange={event => setRejectConsent(event.target.checked)} />拒绝这份草稿，不创建正式资源</label>
        <button className="text-button" disabled={!idle || !rejectConsent || submit.hasIntent() || reject.hasIntent()}
          onClick={() => reject.mutate({ revision: plan.revision })}>确认拒绝草稿</button></div>
      <PlanError error={reject.error} />
      {reject.isError && <button className="text-button" onClick={reject.replay}>重发同一拒绝请求</button>}
    </section>}
    <PlanError error={submit.error} />
    {submit.isError && <p className="plan-warning">正式提交结果尚待核对。原确认、绑定和幂等编号已保留；不会自动重新确认或换编号。</p>}
    {(submit.isError || (status.isSuccess && status.data.state !== 'COMPLETED')) && submit.hasIntent() &&
      <button className="button button--plain" disabled={submit.isPending || status.isFetching} onClick={submit.replay}>重发同一正式提交请求</button>}
    {submissionId && <section className="panel plan-section" aria-label="持久提交结果">
      <div className="section-heading"><h2>持久提交结果</h2><button className="button button--plain" disabled={status.isFetching || submit.isPending}
        onClick={() => { void status.refetch() }}>刷新提交结果</button></div>
      <p className="field-hint">仅查询已校验编号对应的本地状态路径；不会跟随任意返回 URL。</p>
      <PlanError error={status.error} retry={() => { void status.refetch() }} />
      {status.isPending && <Loading text="正在读取原提交结果，尚不能视为成功…" />}
      {status.isSuccess && status.data.state === 'PROCESSING' && <div className="plan-warning" role="status">
        <strong>正式写入处理中，尚未完成</strong><p>当前没有已提交资源结果。每 3 秒查询，最多 1 分钟，后台标签不轮询；不会自动重发 POST。</p>
        <button className="text-button" onClick={() => setPollUntil(pollUntil > Date.now() ? 0 : Date.now() + 60_000)}>
          {pollUntil > Date.now() ? '停止结果自动核对' : '核对提交结果 1 分钟'}</button>
      </div>}
      {status.isSuccess && status.data.state === 'FAILED' && <div className="plan-warning"><strong>正式写入失败，未声明已创建资源</strong>
        <p>{planProblem(status.data.problem ?? 'SUBMISSION_FAILED')}</p>
        {!submit.hasIntent() && <p>本页没有原始幂等请求，不能凭空生成新编号重试；这里只读核对结果。</p>}</div>}
      {status.isSuccess && status.data.state === 'COMPLETED' && status.data.result && <div className="plan-status">
        <h3>正式资源已创建 · 原提交结果</h3><p>原事务提交日历版本 {status.data.result.calendar_revision}。这是原结果，不会换成当前日历版本。</p>
        <ul className="plan-result-list">{status.data.result.resources.map((resource, index) => <li key={resource.item_id}>
          <strong>计划项 {index + 1}</strong><div className="form-actions">
            <Link to={`/learning/tasks/${resource.task_id}`}>查看已创建学习任务</Link>
            <Link to={`/calendar?event=${resource.event_id}`}>查看已创建准备日程</Link></div>
          <p>{resource.reminder_ids.length} 条原提交提醒记录；不等于站内通知已生成或已读。</p>
        </li>)}</ul><Link to="/notifications">查看站内通知</Link>
      </div>}
    </section>}
    {plan.state === 'SUBMITTED' && !submissionId && <p className="plan-warning">计划已提交，但本页没有原提交编号。此状态不提供可推测的资源链接，请从原提交结果地址核对。</p>}
    <p className="field-hint">离页会中止本页读取与接收回执，不会撤销服务器已经接收的事务。未知请求请保留当前页面并重发同一意图；本页不会自动重建确认。</p>
  </>
}
