import { useEffect, useState } from 'react'
import { useInfiniteQuery, useQuery, useQueryClient } from '@tanstack/react-query'
import { Link, useNavigate, useOutletContext, useParams, useSearchParams } from 'react-router'
import { z } from 'zod'
import { api, ApiError } from '../../api/client'
import type { Application, Interview, User } from '../../api/client'
import { analysesApi } from '../../api/analyses'
import { analysisProvider, providerConfigured } from '../../api/providers'
import type { Analysis } from '../../api/analyses'
import { plansApi } from '../../api/plans'
import type { CreatePlan, Plan } from '../../api/plans'
import { Loading } from '../../components/Feedback'
import { PlanDetail } from './PlanDetail'
import { planKeys, unreadablePlan, usePlanCalendar, usePlanCommand, usePlanGuard } from './state'
import type { PlanGuard, PlanScope } from './state'
import { PlanBoundary, PlanError, planStates } from './presentation'
import './plans.css'

export type PlanContext = {
  scope: PlanScope; guard: PlanGuard; user: User; application: Application; interview: Interview; analysis: Analysis
  base: string; commandsAllowed: boolean; checking: boolean; readError: Error | null; reload: () => void
}
export function AnalysisPlansPage() { return <PlanRoute /> }
export function PlanDetailPage() { return <PlanRoute detail /> }

function PlanRoute({ detail = false }: { detail?: boolean }) {
  const params = useParams()
  const user = useOutletContext<User>()
  const [search] = useSearchParams()
  const ids = [params.id, params.interview, params.analysis, ...(detail ? [params.plan] : [])]
  const extra = ['proposal', 'confirmation', 'submission'].map(key => search.get(key)).filter(value => value !== null)
  if (ids.some(value => !z.uuid().safeParse(value).success) || extra.some(value => !z.uuid().safeParse(value).success)
    || (search.has('submission') && !search.has('confirmation'))) {
    return <main className="page"><PlanError error={new Error('计划、上下文或状态编号无效，未读取私有内容。')} /><Link to="/applications">返回投递看板</Link></main>
  }
  const scope = { owner: user.id, application: params.id!.toLowerCase(), interview: params.interview!.toLowerCase(),
    analysis: params.analysis!.toLowerCase() }
  const id = detail ? params.plan!.toLowerCase() : undefined
  return <PlanScopePage key={`${JSON.stringify(scope)}:${id ?? 'list'}`} scope={scope} id={id} user={user} />
}

function PlanScopePage({ scope, id, user }: { scope: PlanScope; id?: string; user: User }) {
  const guard = usePlanGuard(scope)
  if (guard.rejection) return <main className="page narrow-page plans-page">
    <PlanError error={guard.rejection} /><Link to={`/applications/${scope.application}`}>重新核对投递与素材</Link>
  </main>
  return <PlanContent scope={scope} id={id} user={user} guard={guard} />
}

function PlanContent({ scope, id, user, guard }: { scope: PlanScope; id?: string; user: User; guard: PlanGuard }) {
  const cache = useQueryClient()
  const context = useQuery({
    queryKey: planKeys.scope(scope), enabled: guard.active, staleTime: 0, refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => {
      const [application, interview, analysis] = await Promise.all([
        api.application(scope.owner, scope.application, signal), api.interview(scope.owner, scope.application, scope.interview, signal),
        analysesApi.get(scope.owner, scope.analysis, scope.application, scope.interview, signal),
      ])
      if (application.id !== scope.application || interview.id !== scope.interview) {
        throw new ApiError(200, 'INVALID_RESPONSE', '计划的投递或面试上下文不匹配。')
      }
      const previous = cache.getQueryData<{ application: Application; interview: Interview; analysis: Analysis }>(planKeys.scope(scope))
      if (previous && (application.version < previous.application.version || interview.version < previous.interview.version
        || analysis.version < previous.analysis.version || analysis.input.revision < previous.analysis.input.revision
        || (previous.analysis.input.id === analysis.input.id && previous.analysis.outdated && !analysis.outdated))) {
        throw new ApiError(409, 'PLAN_SNAPSHOT_OUTDATED', '读取到了较旧的来源上下文，未采用。')
      }
      return { application, interview, analysis }
    },
  })
  const capability = useQuery({
    queryKey: [...planKeys.context(scope), 'capabilities'], enabled: guard.active, staleTime: 0,
    queryFn: ({ signal }) => analysesApi.capabilities(scope.owner, signal),
  })
  useEffect(() => { if (unreadablePlan(context.error)) guard.revoke(context.error!) }, [context.error, guard])
  const base = `/applications/${scope.application}/interviews/${scope.interview}/analyses/${scope.analysis}/plans`
  if (context.isPending) return <main className="page narrow-page"><Loading text="正在核对计划来源与账号…" /></main>
  if (!context.data) return <main className="page narrow-page"><PlanError error={context.error} retry={() => { void context.refetch() }} /></main>
  const configured = capability.isSuccess && providerConfigured(capability.data, analysisProvider(context.data.analysis.model_version))
  const value: PlanContext = { scope, guard, user, ...context.data, base,
    commandsAllowed: context.isSuccess && configured && !capability.isFetching,
    checking: context.isFetching, readError: context.error, reload: () => { void context.refetch() } }
  return <main className="page narrow-page plans-page">
    <Link className="back-link" to={id ? base : base.slice(0, -6)}>← {id ? '返回这次分析的计划列表' : '返回复盘报告'}</Link>
    {!context.isError && <div className="page-heading"><div><span className="section-label">明确来源 · 逐项审核 · 版本确认</span>
      <h1>{id ? '审核准备计划' : '这次分析的计划草稿'}</h1>
      <p className="detail-job">{value.application.company_name} · {value.interview.round_name}</p></div></div>}
    <PlanBoundary analysis={value.analysis} />
    <PlanError error={capability.error} retry={() => { void capability.refetch() }} />
    {capability.isPending && <Loading text="正在读取处理能力…" />}
    {capability.isSuccess && !configured
      && <p className="plan-warning">当前部署未开启此来源的处理方式，新增草稿、确认和正式提交入口不可用。已有记录可只读核对。</p>}
    {capability.data?.usage_reconciliation_required && value.analysis.model_version !== 'demo-agent-v1'
      && <p className="plan-warning" role="status">恢复后的费用账本完整性未确认，新的协议调用仍被阻断。
        本页只审核已有报告与计划，不调用供应商；部署仍启用且来源、版本、日历和明确确认都有效时，可继续审核与正式提交。</p>}
    {id ? <PlanDetail context={value} id={id} /> : <PlanList context={value} />}
  </main>
}

function PlanList({ context }: { context: PlanContext }) {
  const { scope, guard, analysis } = context
  const cache = useQueryClient()
  const navigate = useNavigate()
  const [search] = useSearchParams()
  const [proposal, setProposal] = useState(search.get('proposal') ?? '')
  const [reviewed, setReviewed] = useState<string | null>(null)
  const [acknowledged, setAcknowledged] = useState(false)
  const calendar = usePlanCalendar(scope, guard)
  const records = useInfiniteQuery({
    queryKey: planKeys.list(scope), enabled: guard.active, staleTime: 0, initialPageParam: '', refetchOnWindowFocus: false,
    queryFn: async ({ pageParam, signal }) => {
      const page = await plansApi.list(scope.owner, scope.analysis, pageParam, signal)
      return { ...page, items: page.items.map(guard.observe) }
    },
    getNextPageParam: page => page.next_cursor ?? undefined,
  })
  useEffect(() => {
    const error = unreadablePlan(records.error) ? records.error : unreadablePlan(calendar.error) ? calendar.error : null
    if (error) guard.revoke(error)
  }, [records.error, calendar.error, guard])
  const create = usePlanCommand<CreatePlan, Plan>(scope, guard, 'create',
    (input, key, signal) => plansApi.create(scope.owner, input, key, signal),
    value => {
      guard.observe(value)
      void cache.invalidateQueries({ queryKey: planKeys.list(scope) })
      void navigate(`${context.base}/${value.id}`)
    })
  const actions = analysis.actions.filter(action => action.input_id === analysis.input.id && action.kind === 'TOOL'
    && action.name === 'propose_slots' && action.state === 'COMPLETED')
  const fingerprint = JSON.stringify([analysis.version, analysis.input.id, proposal, calendar.data?.revision])
  const current = context.commandsAllowed && !context.checking && analysis.state === 'COMPLETED' && !analysis.outdated
    && calendar.isSuccess && !calendar.isFetching && actions.some(action => action.id === proposal)
  const refresh = () => {
    void cache.invalidateQueries({ queryKey: planKeys.scope(scope) })
    void calendar.refetch(); void records.refetch()
  }
  const listProblem = records.data?.pages.flatMap(page => page.items).map(guard.problem).find(Boolean)
  if (context.readError) return <PlanError error={context.readError} retry={context.reload} />
  return <>
    <section className="panel plan-section" aria-label="准备草稿">
      <h2>从已完成的只读提案准备草稿</h2>
      <p>这一步只保存可编辑草稿。服务端重新评估所选提案的时长、期限和可用窗口；不是自动预约。</p>
      {analysis.outdated && <p className="plan-warning">分析来源已变化，请重新分析后建立新草稿，不能自动改绑旧引用。</p>}
      {!actions.length && <p className="plan-warning">当前输入没有已完成的 propose_slots 动作，不能准备计划草稿。</p>}
      <PlanError error={calendar.error} retry={() => { void calendar.refetch() }} />
      <fieldset className="form-stack" disabled={!context.commandsAllowed || create.isPending || create.hasIntent()}>
        <label>采用的只读提案<select value={proposal} onChange={event => { setProposal(event.target.value); setReviewed(null) }}>
          <option value="">请选择当前输入的提案</option>
          {actions.map(action => <option key={action.id} value={action.id}>步骤 {action.sequence} · {action.id}</option>)}
        </select></label>
        <p>分析版本 {analysis.version} · 输入第 {analysis.input.revision} 版 · 当前日历版本 {calendar.isSuccess ? calendar.data.revision : '尚未核对'}</p>
        <label className="plan-check"><input type="checkbox" checked={reviewed === fingerprint} disabled={!current}
          onChange={event => setReviewed(event.target.checked ? fingerprint : null)} />明确采用显示的输入、提案和日历版本</label>
        <label className="plan-check"><input type="checkbox" checked={acknowledged} onChange={event => setAcknowledged(event.target.checked)} />
          {analysis.model_version === 'demo-agent-v1' ? '我理解这些是模拟建议；创建草稿不会写入正式任务、日程或提醒'
            : '我已核对协议报告及其来源限制；建议不是事实保证，创建草稿不写入正式任务、日程或提醒'}</label>
        <button className="button" disabled={!current || reviewed !== fingerprint || !acknowledged}
          onClick={() => {
            if (current && reviewed === fingerprint && acknowledged && calendar.data) create.mutate({
              analysis_id: analysis.id, analysis_version: analysis.version, input_id: analysis.input.id,
              proposal_action_id: proposal, calendar_revision: calendar.data.revision,
              ...(analysis.model_version === 'demo-agent-v1' ? { demo_acknowledged: true } : { source_acknowledged: true }),
            })
          }}>创建计划草稿（不执行）</button>
      </fieldset>
      <PlanError error={create.error} />
      {create.isError && <div className="plan-warning"><p>原输入与请求编号已保留；不会自动新建或重新确认。</p>
        <button className="button button--plain" disabled={create.isPending} onClick={create.replay}>重发同一草稿请求</button>
        {!((create.error instanceof ApiError) && (create.error.status === 0 || create.error.status >= 500 || create.error.code === 'INVALID_RESPONSE'))
          && <button className="text-button" onClick={() => { create.clear(); setReviewed(null); setAcknowledged(false); refresh() }}>核对后重新选择草稿来源</button>}
      </div>}
    </section>
    <section className="plan-section"><div className="section-heading"><h2>持久计划列表</h2>
      <button className="button button--plain" disabled={records.isFetching || create.isPending} onClick={refresh}>刷新计划与来源</button></div>
      <PlanError error={records.error ?? listProblem} retry={() => { void records.refetch() }} />
      {records.isPending && <Loading text="正在读取计划草稿…" />}
      {!records.isError && !listProblem && records.data?.pages.every(page => !page.items.length) && <p className="empty-panel">这次分析还没有可读计划；不会把建议当作已创建任务。</p>}
      {!records.isError && !listProblem && records.data?.pages.flatMap(page => page.items).map(plan => <article className="panel plan-list-item" key={plan.id}>
        <h3><Link to={`${context.base}/${plan.id}`}>{plan.items[0].title}</Link></h3>
        <p>{planStates[plan.state]} · 版本 {plan.revision} · {plan.items.length} 项 · {analysis.model_version === 'demo-agent-v1'
          ? '模拟来源' : plan.simulated ? '本机协议桩来源' : '协议响应来源'}</p>
        {!!plan.outdated_reasons.length && <p className={plan.state === 'SUBMITTED' ? 'field-hint' : 'plan-warning'}>
          {plan.state === 'SUBMITTED' ? '当前来源或日历与历史绑定不同；请核对历史计划及原提交回执。' : '来源或日历已变化，需重新核对。'}</p>}
        <Link className="back-link" to={`${context.base}/${plan.id}`}>{plan.state === 'SUBMITTED' ? '查看历史计划 →' : '查看来源、编辑与版本审核 →'}</Link>
      </article>)}
      {!records.isError && records.hasNextPage && <button className="button button--plain" disabled={records.isFetchingNextPage}
        onClick={() => { void records.fetchNextPage() }}>加载更早的计划</button>}
    </section>
  </>
}
