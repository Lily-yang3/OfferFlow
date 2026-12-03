import { useEffect, useState } from 'react'
import { useQuery, useQueryClient } from '@tanstack/react-query'
import { Link } from 'react-router'
import { ApiError } from '../../api/client'
import { analysesApi } from '../../api/analyses'
import type { Analysis } from '../../api/analyses'
import { Loading } from '../../components/Feedback'
import type { AnalysisContext } from './AnalysisPages'
import { AnalysisForm } from './AnalysisForm'
import { ActionRecord, AnalysisHistory, InputSnapshot, ReviewReport } from './AnalysisReport'
import { analysisKeys, canCancelAnalysis, isActiveAnalysis, uncertainFailure, unreadableFailure, useAnalysisCommand } from './state'
import { AnalysisError, analysisProblems, analysisStates, reasonText, recordedTime, SourceLinks, toolNames, UsageSummary } from './presentation'

type Command = { action: 'retry' | 'cancel'; version: number }
export function AnalysisRun({ context, id }: { context: AnalysisContext; id: string }) {
  const { user, application, interview, guard } = context
  const cache = useQueryClient()
  const key = [...analysisKeys.run(user.id, id), 'snapshot']
  const [autoUntil, setAutoUntil] = useState(0)
  const [intent, setIntent] = useState<Command | null>(null)
  const [supplying, setSupplying] = useState(false)
  const snapshot = useQuery({
    queryKey: key, enabled: () => guard.active() && !intent, staleTime: 0, refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => {
      const result = await analysesApi.get(user.id, id, application.id, interview.id, signal)
      const current = cache.getQueryData<Analysis>(key)
      if (current && (result.version < current.version || result.input.revision < current.input.revision
        || (result.job.id === current.job.id && result.job.version < current.job.version))) {
        throw new ApiError(409, 'SNAPSHOT_OUTDATED', '读取到了较旧的运行快照，未覆盖较新内容。请重新核对。')
      }
      return result
    },
    refetchInterval: query => guard.active() && !intent && !supplying && autoUntil > Date.now()
      && query.state.status !== 'error' && query.state.data && isActiveAnalysis(query.state.data) ? 3000 : false,
    refetchIntervalInBackground: false,
  })
  const command = useAnalysisCommand<Command>(user.id, guard, analysisKeys.scope(user.id, application.id, interview.id),
    async (value, commandKey, signal) => {
      await cache.cancelQueries({ queryKey: analysisKeys.run(user.id, id) })
      signal.throwIfAborted()
      return value.action === 'retry' ? analysesApi.retry(user.id, id, value.version, commandKey, signal)
        : analysesApi.cancel(user.id, id, value.version, signal)
    }, () => {
      setIntent(null)
      void cache.invalidateQueries({ queryKey: analysisKeys.run(user.id, id) })
      void cache.invalidateQueries({ queryKey: analysisKeys.list(user.id, application.id, interview.id) })
    })
  useEffect(() => {
    if (unreadableFailure(snapshot.error)) guard.revoke(snapshot.error)
    if (snapshot.isError || (snapshot.data && !isActiveAnalysis(snapshot.data))) setAutoUntil(0)
  }, [snapshot.error, snapshot.isError, snapshot.data, guard])
  useEffect(() => {
    if (!autoUntil) return
    const timer = window.setTimeout(() => setAutoUntil(0), Math.max(0, autoUntil - Date.now()))
    return () => window.clearTimeout(timer)
  }, [autoUntil])
  const refresh = async () => {
    if (!guard.active()) return
    await cache.invalidateQueries({ queryKey: analysisKeys.run(user.id, id), refetchType: 'none' })
    return snapshot.refetch()
  }
  const reconsider = async () => {
    const result = await refresh()
    if (result?.isSuccess && guard.active()) { command.resetIntent(); setIntent(null) }
  }
  const run = snapshot.data
  const begin = (action: Command['action']) => {
    if (!run || snapshot.isFetching || !guard.active() || intent) return
    if (action === 'retry' && (!run.can_retry || !context.commandsAllowed)) return
    if (action === 'cancel' && !canCancelAnalysis(run)) return
    const selected = { action, version: run.version }
    setAutoUntil(0); setIntent(selected); command.mutate(selected)
  }
  if (snapshot.isPending) return <Loading text="正在读取持久运行快照…" />
  if (snapshot.isError) return <AnalysisError error={snapshot.error} retry={() => { void refresh() }} />
  if (!run) return <AnalysisError error={new Error('没有可读运行快照，请返回列表核对。')} />
  const latestAction = run.actions.filter(action => action.input_id === run.input.id).sort((a, b) => a.sequence - b.sequence).at(-1)
  const auto = autoUntil > Date.now() && isActiveAnalysis(run)
  const busy = command.isPending || snapshot.isFetching
  return <>
    <section className="panel analysis-section" aria-labelledby="analysis-run-title">
      <div className="section-heading"><div><h2 id="analysis-run-title">{analysisStates[run.state]}</h2>
        <p className="muted">运行数据版本 {run.version} · 输入第 {run.input.revision} 版</p></div>
        <button className="button button--plain" disabled={busy} onClick={() => { void refresh() }}>刷新运行快照</button></div>
      <p className="analysis-read-time">本页读取时间：{recordedTime(new Date(snapshot.dataUpdatedAt).toISOString(), user.time_zone)}。这是快照，不是实时事件流。</p>
      {snapshot.isFetching && <p className="muted" role="status">正在核对服务器快照；暂不可提交动作。</p>}
      {run.outdated && <div className="analysis-warning" role="status"><strong>来源已过期 · 下方仅为历史快照</strong>
        <ul>{run.outdated_reasons.map((reason, index) => <li key={index}>{reasonText(reason)}</li>)}</ul>
        <p>引用与正文没有被改成最新版本。请明确选择当前输入，不要把历史报告当作当前结论。</p></div>}
      {run.problem && <p className="analysis-warning">{analysisProblems[run.problem]}</p>}
      {run.state === 'WAITING_INPUT' ? <div className="analysis-waiting" role="status">
        <strong>等待你的补充，不是在持续运行</strong><p>此时没有活动 Worker 或占用的执行槽；刷新不会补齐必需输入。</p>
        <ul>{run.missing_information.map((reason, index) => <li key={index}>{reasonText(reason)}</li>)}</ul>
        {!run.can_resume && <p>服务端当前不允许继续补充；请核对累计额度 / 时间限制，或在明确新输入后另行创建。</p>}
      </div> : <p className="muted" role="status">{latestAction
        ? `最近持久动作：步骤 ${latestAction.sequence} · ${latestAction.kind === 'MODEL' ? '确定性模拟模型' : toolNames[latestAction.name] ?? latestAction.name}`
        : '尚无持久动作记录；请以服务器任务状态为准。'}</p>}
      <SourceLinks application={application.id} interview={interview.id} />
      <div className="form-actions">
        {run.can_resume && <button className="button" disabled={busy || Boolean(intent) || supplying || !context.commandsAllowed}
          onClick={() => { setAutoUntil(0); setSupplying(true) }}>明确补充输入</button>}
        {run.can_retry && <button className="button button--plain" disabled={busy || Boolean(intent) || supplying || !context.commandsAllowed}
          onClick={() => begin('retry')}>重试本次复盘</button>}
        {canCancelAnalysis(run) && <button className="text-button" disabled={busy || Boolean(intent) || supplying}
          onClick={() => begin('cancel')}>取消本次复盘</button>}
        {isActiveAnalysis(run) && <button className="text-button" disabled={busy || Boolean(intent) || supplying}
          onClick={() => setAutoUntil(auto ? 0 : Date.now() + 60_000)}>{auto ? '停止自动核对' : '自动核对 1 分钟'}</button>}
        {!isActiveAnalysis(run) && context.commandsAllowed && <Link className="back-link" to={`${context.base}/new`}>另行创建复盘（重新选择输入）</Link>}
      </div>
      <p className="field-hint">{auto ? '每 3 秒读取快照，最多 1 分钟；等待输入、终态、错误或离开页面即停止，后台标签不轮询。'
        : '默认仅显式刷新。可选有界快照刷新，不使用 SSE，不制造进度百分比。'} 取消后不发布迟到正文；已有调用仍可能结算。</p>
      <AnalysisError error={command.error} />
      {intent && command.isError && <div className="form-actions">
        {uncertainFailure(command.error) && <button className="button button--plain" onClick={command.replay}>重发同一{intent.action === 'retry' ? '重试' : '取消'}请求</button>}
        <button className="button button--plain" disabled={snapshot.isFetching} onClick={() => { void reconsider() }}>核对快照后重新选择操作</button>
        <p className="field-hint">原请求版本 {intent.version} 已保留；未自动改版本或换编号重提交。</p>
      </div>}
      <InputSnapshot context={context} input={run.input} />
    </section>
    {supplying && <AnalysisForm context={context} run={run} refreshRun={refresh} close={() => setSupplying(false)}
      saved={() => { setSupplying(false); void refresh() }} />}
    <UsageSummary run={run} />
    <section className="panel analysis-section">
      {run.report ? <ReviewReport context={context} input={run.input} report={run.report} />
        : run.state === 'COMPLETED' ? <AnalysisError error={new Error('服务标记执行完成，但没有结构化报告；不能视为完整复盘成功。')} />
          : <p className="muted">此状态尚无已发布的结构化报告。不会用占位结论、缺失证据或空成功报告替代。</p>}
    </section>
    <section className="panel analysis-section" aria-labelledby="analysis-actions-title"><h2 id="analysis-actions-title">持久动作与只读候选</h2>
      <p className="muted">模型 / 工具动作分别记录。只读取服务端公开的动作摘要、参数和结果；未发生的步骤不会预填成功。</p>
      {run.actions.length ? run.actions.map(action => <ActionRecord key={action.id} context={context} run={run} action={action} />)
        : <p className="empty-panel">尚无已持久记录的动作。</p>}
      <details className="analysis-snapshot"><summary>后台任务与派发记录</summary>
        <p>任务状态 {run.job.state} · 任务版本 {run.job.version} · 输入{run.job.input_available ? '可用' : '已失效'}</p>
        {run.job.steps.map(step => <p key={step.id}>{step.name} · {step.state} · 尝试 {step.attempt} / {step.max_attempts}
          {step.next_attempt_at ? ` · 下次尝试 ${recordedTime(step.next_attempt_at, user.time_zone)}` : ''}</p>)}
        {run.job.dispatches.map(dispatch => <p key={dispatch.id}>派发 {dispatch.attempt} · {dispatch.state}
          {' · '}发布尝试 {dispatch.publish_attempts} / {dispatch.publish_limit}{dispatch.last_error ? ` · ${dispatch.last_error}` : ''}</p>)}
      </details>
    </section>
    <AnalysisHistory context={context} run={run} />
  </>
}
