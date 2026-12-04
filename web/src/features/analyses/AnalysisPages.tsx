import { useEffect } from 'react'
import type { ReactNode } from 'react'
import { useInfiniteQuery, useQuery } from '@tanstack/react-query'
import { Link, useNavigate, useOutletContext, useParams } from 'react-router'
import { z } from 'zod'
import { api, ApiError } from '../../api/client'
import type { Application, Interview, User } from '../../api/client'
import { analysesApi, snapshotInput } from '../../api/analyses'
import type { AgentCapabilities } from '../../api/analyses'
import { Loading } from '../../components/Feedback'
import { AnalysisForm } from './AnalysisForm'
import { AnalysisRun } from './AnalysisRun'
import { analysisKeys, unreadableFailure, useAnalysisGuard } from './state'
import type { AnalysisGuard } from './state'
import { AnalysisError, analysisState, DemoBoundary, modelName, recordedTime, SourceLinks } from './presentation'
import './analyses.css'

export type AnalysisContext = {
  user: User
  application: Application
  interview: Interview
  capability?: AgentCapabilities
  capabilityCurrent: boolean
  commandsAllowed: boolean
  checkingContext: boolean
  guard: AnalysisGuard
  base: string
}
type Mode = 'list' | 'create' | 'run'

export function InterviewAnalysesPage() { return <AnalysisRoute mode="list" /> }
export function CreateAnalysisPage() { return <AnalysisRoute mode="create" /> }
export function AnalysisDetailPage() { return <AnalysisRoute mode="run" /> }

function AnalysisRoute({ mode }: { mode: Mode }) {
  const { id, interview, analysis } = useParams()
  const user = useOutletContext<User>()
  if (!id || !interview || !z.uuid().safeParse(id).success || !z.uuid().safeParse(interview).success
    || (mode === 'run' && (!analysis || !z.uuid().safeParse(analysis).success))) {
    return <main className="page"><AnalysisError error={new Error('投递、面试或复盘编号格式不正确。')} /><Link className="back-link" to="/applications">返回投递看板</Link></main>
  }
  return <AnalysisScope key={`${user.id}:${id.toLowerCase()}:${interview.toLowerCase()}:${analysis?.toLowerCase() ?? mode}`}
    user={user} applicationId={id.toLowerCase()} interviewId={interview.toLowerCase()} analysisId={analysis?.toLowerCase()} mode={mode} />
}

function AnalysisScope({ user, applicationId, interviewId, analysisId, mode }: {
  user: User; applicationId: string; interviewId: string; analysisId?: string; mode: Mode
}) {
  const scopeKey = analysisKeys.scope(user.id, applicationId, interviewId)
  const guard = useAnalysisGuard(user.id, scopeKey)
  const base = `/applications/${applicationId}/interviews/${interviewId}/analyses`
  const back = <Link className="back-link" to={mode === 'list' ? `/applications/${applicationId}` : base}>
    ← {mode === 'list' ? '返回投递与面试' : '返回这轮复盘列表'}</Link>
  if (guard.revoked) return <main className="page narrow-page analysis-page">{back}
    <AnalysisError error={guard.rejection ?? new Error('私有来源已被清除或变为不可读。已停止请求并隐藏正文；请从投递页面重新核对。')} />
    <Link className="back-link" to={`/applications/${applicationId}`}>重新核对投递与素材</Link></main>
  return <AnalysisContent user={user} applicationId={applicationId} interviewId={interviewId} analysisId={analysisId}
    mode={mode} guard={guard} base={base} back={back} />
}

function AnalysisContent({ user, applicationId, interviewId, analysisId, mode, guard, base, back }: {
  user: User; applicationId: string; interviewId: string; analysisId?: string; mode: Mode; guard: AnalysisGuard; base: string; back: ReactNode
}) {
  const scope = useQuery({
    queryKey: analysisKeys.scope(user.id, applicationId, interviewId), enabled: guard.active, staleTime: 0,
    queryFn: async ({ signal }) => {
      const [application, interview] = await Promise.all([
        api.application(user.id, applicationId, signal), api.interview(user.id, applicationId, interviewId, signal),
      ])
      if (application.id !== applicationId || interview.id !== interviewId) {
        throw new ApiError(200, 'INVALID_RESPONSE', '投递或面试上下文不匹配，未加载私有复盘。')
      }
      return { application, interview }
    },
  })
  const capability = useQuery({
    queryKey: [...analysisKeys.all(user.id), 'capabilities'], enabled: guard.active, staleTime: 0,
    queryFn: ({ signal }) => analysesApi.capabilities(user.id, signal),
  })
  if (scope.isPending) return <main className="page narrow-page">{back}<Loading text="正在核对投递与面试归属…" /></main>
  if (scope.isError) return <main className="page narrow-page">{back}<AnalysisError error={scope.error} retry={() => { void scope.refetch() }} /></main>
  const context: AnalysisContext = { user, ...scope.data, capability: capability.data,
    capabilityCurrent: capability.isSuccess && !capability.isFetching,
    commandsAllowed: capability.isSuccess && !capability.isFetching && (capability.data.demo_enabled || capability.data.real_provider_enabled || capability.data.dmxapi.enabled),
    checkingContext: scope.isFetching, guard, base }
  return <main className="page narrow-page analysis-page">
    {back}
    <div className="page-heading"><div><span className="section-label">来源有版本，复盘可追溯</span>
      <h1>{mode === 'list' ? '这轮的复盘' : mode === 'create' ? '创建复盘' : '复盘运行与报告'}</h1>
      <p className="detail-job">{scope.data.application.company_name} · {scope.data.application.job_title} · {scope.data.interview.round_name}</p>
    </div><span className="stage-pill">来源与处理方式明确标记</span></div>
    <DemoBoundary capability={context.capability} />
    <AnalysisError error={capability.error} retry={() => { void capability.refetch() }} />
    {capability.data?.usage_reconciliation_required && <div className="analysis-warning" role="status">
      <strong>恢复后的费用账本完整性未确认</strong>，美元及人民币协议调用均已暂停。已知用量仅来自当前备份，差额不是可用付费额度。
      跨日、重启、切换配置或重新同意都不会解除；当前没有对账解锁功能。普通业务和明确选择的模拟处理不受此门禁影响。
    </div>}
    {capability.isPending && <Loading text="正在读取复盘能力开关…" />}
    {capability.isSuccess && !capability.data.demo_enabled && !capability.data.real_provider_enabled && !capability.data.dmxapi.enabled && <div className="analysis-warning" role="status">
      当前服务未开启复盘处理，不能创建、补充或重试；不会自动切换真实服务。已有记录仍可读取，活动运行可取消。
      <button className="text-button" disabled={capability.isFetching} onClick={() => { void capability.refetch() }}>重新核对能力开关</button>
    </div>}
    {mode === 'list' && <AnalysisList context={context} />}
    {mode === 'create' && (context.capability?.demo_enabled || context.capability?.real_provider_enabled || context.capability?.dmxapi.enabled) && <CreateForm context={context} />}
    {mode === 'run' && analysisId && <AnalysisRun context={context} id={analysisId} />}
  </main>
}

function CreateForm({ context }: { context: AnalysisContext }) {
  const navigate = useNavigate()
  return <AnalysisForm context={context} saved={value => { void navigate(`${context.base}/${value.id}`, { replace: true }) }} />
}

function AnalysisList({ context }: { context: AnalysisContext }) {
  const { user, application, interview, guard, base } = context
  const records = useInfiniteQuery({
    queryKey: analysisKeys.list(user.id, application.id, interview.id), enabled: guard.active, staleTime: 0,
    initialPageParam: '', queryFn: ({ pageParam, signal }) => analysesApi.list(user.id, application.id, interview.id, pageParam, signal),
    getNextPageParam: page => page.next_cursor ?? undefined,
  })
  useEffect(() => { if (unreadableFailure(records.error)) guard.revoke(records.error) }, [records.error, guard])
  const items = records.data?.pages.flatMap(page => page.items) ?? []
  return <>
    <div className="section-heading analysis-section"><div><h2>持久运行记录</h2>
      <p className="muted">按创建顺序倒序。来源删除后的运行不再可读，也不会被空白成功报告替代。</p></div>
      <div className="form-actions">
        <button className="button button--plain" disabled={records.isFetching} onClick={() => { void records.refetch() }}>刷新复盘列表</button>
        {context.commandsAllowed ? <Link className="button" to={`${base}/new`}>{context.capability?.real_provider_enabled || context.capability?.dmxapi.enabled ? '＋ 创建复盘' : '＋ 创建模拟复盘'}</Link>
          : <button className="button" disabled>创建复盘 · 尚不可用</button>}
      </div>
    </div>
    <SourceLinks application={application.id} interview={interview.id} />
    <AnalysisError error={records.error} retry={() => { void records.refetch() }} />
    {records.isPending && <Loading />}
    {!records.isPending && !records.isError && !items.length && <div className="empty-panel">这轮还没有可读的复盘。创建时请明确选择当前来源与必需输入。</div>}
    {!records.isError && <div className="analysis-list">{items.map(run => <article className="panel analysis-card" key={run.id}>
      <div className="section-heading"><h3><Link to={`${base}/${run.id}`}>{snapshotInput(run.input)?.goal ?? '输入正文不可用'}</Link></h3>
        <span className="stage-pill">{analysisState(run)}</span></div>
      <p className="field-hint">{modelName(run)} · 内容须核对</p>
      <p className="muted">当前输入第 {run.input.revision} 版 · 运行数据版本 {run.version} · 输入保存于 {recordedTime(run.input.created_at, user.time_zone)}</p>
      {run.outdated && <p className="analysis-warning">来源已过期：保留的是历史快照，不是当前版本结论。</p>}
      {run.state === 'WAITING_INPUT' && <p className="muted">等待你补充，不占用执行槽，也不会靠刷新自动补齐。</p>}
      <Link className="back-link" to={`${base}/${run.id}`}>查看状态、报告与允许的操作 →</Link>
    </article>)}</div>}
    {!records.isError && records.hasNextPage && <button className="button button--plain load-more" disabled={records.isFetchingNextPage}
      onClick={() => { void records.fetchNextPage() }}>加载更早的复盘</button>}
  </>
}
