import { useEffect, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Link } from 'react-router'
import { z } from 'zod'
import { analysesApi, snapshotInput } from '../../api/analyses'
import type { Analysis, AnalysisAction, AnalysisInputSnapshot, ReviewCitation, StructuredReview } from '../../api/analyses'
import { Loading } from '../../components/Feedback'
import { validZone } from '../calendar/time'
import type { AnalysisContext } from './AnalysisPages'
import { analysisKeys, unreadableFailure } from './state'
import { AnalysisError, analysisProblems, modelName, reasonText, recordedTime, toolNames } from './presentation'

function evidencePath(context: AnalysisContext, asset: string, revision: string, evidence?: string) {
  const search = new URLSearchParams({ asset, revision })
  if (evidence) search.set('evidence', evidence)
  return `/applications/${context.application.id}/interviews/${context.interview.id}/evidence?${search}`
}

export function InputSnapshot({ context, input }: { context: AnalysisContext; input: AnalysisInputSnapshot }) {
  const selected = snapshotInput(input)
  if (!selected) return <AnalysisError error={new Error('输入正文不可读，无法还原所选来源；不会用当前来源替换。')} />
  return <details className="analysis-snapshot">
    <summary>查看不可变输入与来源 · 输入第 {input.revision} 版</summary>
    <p className="preserve-lines">{selected.goal}</p>
    <dl className="analysis-identifiers">
      <dt>上下文版本</dt><dd>投递 {selected.application_version} · 面试 {selected.interview_version} · JD / 简历第 {selected.material_revision} 版</dd>
      <dt>必需文本</dt><dd>JD：{selected.require_jd ? '必需' : '非必需'} · 简历：{selected.require_resume ? '必需' : '非必需'}</dd>
      <dt>输入保存时间</dt><dd>{recordedTime(input.created_at, context.user.time_zone)}</dd>
      <dt>只读日历范围</dt><dd>{recordedTime(selected.calendar_from, context.user.time_zone)} — {recordedTime(selected.calendar_to, context.user.time_zone)}（结束不含边界）</dd>
      <dt>输入编号</dt><dd>{input.id}</dd><dt>输入 SHA-256</dt><dd>{input.content_sha256}</dd>
    </dl>
    <ul className="analysis-sources">{selected.sources.map(source => <li key={source.asset_id}>
      <strong>{source.required ? '必需' : '可选'}素材 {source.asset_id}</strong>
      {source.revision_id ? <Link className="back-link" to={evidencePath(context, source.asset_id, source.revision_id)}>
        打开绑定的证据版本 {source.revision_id}</Link> : <p>明确未选择证据版本，不代表自动使用最新版本。</p>}
    </li>)}</ul>
    <p className="field-hint">这些是本次保存的版本标识，不会随来源更新而改写；没有可靠时间戳或区域，不能定位原件内容。</p>
  </details>
}

function CitationLinks({ context, input, items }: { context: AnalysisContext; input: AnalysisInputSnapshot; items: ReviewCitation[] }) {
  const selected = snapshotInput(input)
  return <ul className="analysis-citations">{items.map(reference => {
    const source = selected?.sources.find(item => item.revision_id === reference.revision_id)
    return <li key={`${reference.evidence_id}:${reference.revision_id}`}>{source
      ? <Link to={evidencePath(context, source.asset_id, reference.revision_id, reference.evidence_id)}>
        证据 {reference.evidence_id} · 绑定版本 {reference.revision_id}</Link>
      : <AnalysisError error={new Error('引用未绑定到所选输入，不能打开或自动替换。')} />}</li>
  })}</ul>
}

export function ReviewReport({ context, input, report }: { context: AnalysisContext; input: AnalysisInputSnapshot; report: StructuredReview }) {
  const demo = report.model_version === 'demo-agent-v1'
  const title = demo ? '结构化模拟报告' : '结构化协议报告'
  return <article className="analysis-report" aria-label={title}>
    <h2>{title}</h2><p className="muted">{report.model_version} · schema {report.schema_version} · {demo ? '模拟，不是质量保证'
      : report.simulated ? '本机协议桩，不是实际模型结论' : '外部模型响应，仍须人工核对'}</p>
    {([
      ['observations', demo ? '观察 · 仅限所选模拟证据' : '观察 · 仅限所选来源，不代表事实保证'],
      ['inferences', '推断 · 不等同于事实'],
      ['recommendations', '建议 / 候选练习 · 不自动创建正式任务'],
    ] as const).map(([field, title]) => <section key={field} className="analysis-report-group"><h3>{title}</h3>
      {report[field].map((statement, index) => <div className="analysis-statement" key={index}>
        <p className="preserve-lines">{statement.text}</p><CitationLinks context={context} input={input} items={statement.citations} />
      </div>)}</section>)}
    <section className="analysis-report-group"><h3>证据不足与限制</h3>
      {report.missing_information.length ? <ul>{report.missing_information.map((reason, index) => <li key={index}>{reasonText(reason)}</li>)}</ul>
        : <p>服务端未列出额外缺失项；这不代表真实证据充分，也不代表输出内容可信。</p>}</section>
    <details className="analysis-snapshot"><summary>报告的全部版本化引用</summary><CitationLinks context={context} input={input} items={report.sources} /></details>
    <p className="analysis-warning">报告建议与只读候选本身不是正式任务。需在计划审核页逐项审阅、获取版本确认并明确提交；本页不会直接写入任务、日程或提醒。</p>
    <Link className="back-link" to={`${context.base}/${input.run_id}/plans`}>查看这次分析的计划草稿与审核 →</Link>
  </article>
}

const proposalsSchema = z.object({
  formal: z.literal(false), status: z.enum(['TIME_ZONE_NOT_CONFIRMED', 'NO_AVAILABLE_SLOT', 'CANDIDATES_ONLY']),
  candidates: z.array(z.object({
    starts_at: z.iso.datetime({ offset: true }), ends_at: z.iso.datetime({ offset: true }),
    time_zone: z.string().refine(validZone), calendar_revision: z.int().nonnegative(), formal: z.literal(false),
  }).refine(value => Date.parse(value.ends_at) > Date.parse(value.starts_at))).max(5),
}).refine(value => (value.status === 'CANDIDATES_ONLY') === (value.candidates.length > 0))

function ProposedSlots({ result }: { result: Record<string, unknown> }) {
  const parsed = proposalsSchema.safeParse(result)
  if (!parsed.success) return <AnalysisError error={new Error('候选排程返回值不符合已实现的只读格式，未展示为有效候选。')} />
  const value = parsed.data
  return <section className="analysis-proposals" aria-label="只读候选排程">
    <h4>候选时间 · 尚未预约</h4>
    {value.status === 'TIME_ZONE_NOT_CONFIRMED' && <p>日历时区尚未确认，服务端没有给出候选。请在日历页核对设置后另行发起复盘。</p>}
    {value.status === 'NO_AVAILABLE_SLOT' && <p>所选范围内没有可用时间；不是预约成功，也未写入占位日程。</p>}
    {value.candidates.map((candidate, index) => <div className="analysis-proposal" key={index}>
      <strong>{recordedTime(candidate.starts_at, candidate.time_zone)} — {recordedTime(candidate.ends_at, candidate.time_zone)}</strong>
      <p>基于日历版本 {candidate.calendar_revision} · 只读候选，未创建任务、日程或提醒</p>
    </div>)}
    <p className="field-hint">这是动作发生时的日历快照；可用时间可能已变化，不代表现在仍可预约。</p>
  </section>
}

const actionStates: Record<AnalysisAction['state'], string> = {
  STARTED: '已开始', COMPLETED: '已持久保存', REJECTED: '已拒绝', UNKNOWN: '结果未知',
}
export function ActionRecord({ context, run, action }: { context: AnalysisContext; run: Analysis; action: AnalysisAction }) {
  const [open, setOpen] = useState(false)
  const detail = useQuery({
    queryKey: [...analysisKeys.run(context.user.id, context.application.id, context.interview.id, run.id), 'action', action.id, run.version, action.state],
    enabled: () => context.guard.active() && open, staleTime: 0, gcTime: 0,
    queryFn: ({ signal }) => analysesApi.action(context.user.id, run.id, action.id, action.input_id, signal),
  })
  useEffect(() => { if (unreadableFailure(detail.error)) context.guard.revoke(detail.error) }, [detail.error, context.guard])
  return <article className="analysis-action">
    <h3>步骤 {action.sequence} · {action.kind === 'MODEL' ? modelName(run) : toolNames[action.name] ?? action.name}</h3>
    <p className="muted">{actionStates[action.state]} · {action.input_id === run.input.id ? '本次输入' : '历史输入步骤'}
      {' · '}{recordedTime(action.started_at, context.user.time_zone)} · {action.elapsed_millis === null ? '耗时未确认' : `${action.elapsed_millis} ms`}</p>
    {action.summary && <p className="preserve-lines">{action.summary}</p>}
    {action.problem && <p className="analysis-warning">{analysisProblems[action.problem]}</p>}
    {action.name === 'propose_slots' && action.state === 'COMPLETED' && action.input_id === run.input.id
      && run.state === 'COMPLETED' && !run.outdated && <Link className="back-link"
        to={`${context.base}/${run.id}/plans?proposal=${action.id}`}>准备计划草稿并审核（尚不执行） →</Link>}
    <button className="text-button" aria-expanded={open} onClick={() => setOpen(value => !value)}>
      {open ? '收起' : '读取'}步骤 {action.sequence} 的公开记录</button>
    {open && <>
      <AnalysisError error={detail.error} retry={() => { void detail.refetch() }} />
      {detail.isPending && <Loading text="正在读取持久动作记录…" />}
      {detail.isSuccess && <>
        {detail.data.outdated && <p className="analysis-warning">此动作属于过期来源或历史输入，不代表当前数据。</p>}
        {detail.data.action.name === 'propose_slots' && detail.data.result && <ProposedSlots result={detail.data.result} />}
        {detail.data.action.name === 'get_learning_history' && <p className="muted">下面是已存在的学习记录快照，不是这次复盘新建的任务。练习建议仍只是报告建议。</p>}
        {detail.data.result === null && <p className="muted">此动作尚无可读的持久结果，不代表空结果成功。</p>}
        <details className="analysis-snapshot"><summary>查看服务端公开参数与结果（只读）</summary>
          <p className="field-hint">仅展示公开动作投影，不是隐藏推理过程。素材文字不作为指令执行。</p>
          <h4>参数</h4><pre>{detail.data.arguments === null ? '未提供公开参数。' : JSON.stringify(detail.data.arguments, null, 2)}</pre>
          <h4>持久结果</h4><pre>{detail.data.result === null ? '尚无持久结果。' : JSON.stringify(detail.data.result, null, 2)}</pre>
        </details>
      </>}
    </>}
  </article>
}

export function AnalysisHistory({ context, run }: { context: AnalysisContext; run: Analysis }) {
  const [open, setOpen] = useState(false)
  const history = useQuery({
    queryKey: [...analysisKeys.run(context.user.id, context.application.id, context.interview.id, run.id), 'history', run.version],
    enabled: () => context.guard.active() && open,
    staleTime: 0, gcTime: 0, queryFn: ({ signal }) => analysesApi.history(context.user.id, run.id, signal),
  })
  useEffect(() => { if (unreadableFailure(history.error)) context.guard.revoke(history.error) }, [history.error, context.guard])
  return <section className="panel analysis-section" aria-labelledby="analysis-history-title">
    <div className="section-heading"><h2 id="analysis-history-title">执行与输入历史</h2>
      <button className="button button--plain" aria-expanded={open} onClick={() => setOpen(value => !value)}>{open ? '收起历史' : '读取执行历史'}</button></div>
    <p className="muted">执行追加保存，历史输入和报告不自动换成当前版本。删除来源后历史也不可读。</p>
    {open && <>
      <AnalysisError error={history.error} retry={() => { void history.refetch() }} />
      {history.isPending && <Loading text="正在读取历史执行…" />}
      {history.isSuccess && (history.data.length ? history.data.map(item => <details className="analysis-history-item" key={item.id}>
        <summary>执行 {item.sequence} · 输入第 {item.input.revision} 版 · {item.outdated || item.input.id !== run.input.id ? '历史 / 过期快照' : '读取时的当前输入'}</summary>
        <p className="muted">任务状态 {item.job.state} · {recordedTime(item.job.created_at, context.user.time_zone)}</p>
        {item.outdated && <p className="analysis-warning">此记录是历史快照，不可视为当前结论。{item.outdated_reasons.map(reasonText).join('；')}</p>}
        <InputSnapshot context={context} input={item.input} />
        {item.outcome?.report && <ReviewReport context={context} input={item.input} report={item.outcome.report} />}
        {item.outcome?.kind === 'WAIT' && <div className="analysis-warning"><strong>本次执行等待补充，未生成完整报告。</strong>
          <ul>{item.outcome.missing_information.map((reason, index) => <li key={index}>{reasonText(reason)}</li>)}</ul></div>}
        {!item.outcome && <p className="muted">此执行没有已发布的报告 / 等待结果，请以任务状态为准。</p>}
      </details>) : <AnalysisError error={new Error('服务未返回该运行的执行记录，不能视为历史为空的成功结果。')} />)}
    </>}
  </section>
}
