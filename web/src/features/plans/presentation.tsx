import { Link } from 'react-router'
import { ApiError } from '../../api/client'
import type { Analysis, AnalysisInputSnapshot } from '../../api/analyses'
import { snapshotInput } from '../../api/analyses'
import type { Plan, PlanBinding } from '../../api/plans'
import { ErrorNotice } from '../../components/Feedback'
import { reasonText } from '../analyses/presentation'
import { validZone } from '../calendar/time'
import type { PlanScope } from './state'

export const planStates: Record<Plan['state'], string> = {
  DRAFT: '待审核草稿', REJECTED: '已拒绝 · 未执行', SUBMITTED: '已提交 · 历史计划', SOURCE_UNAVAILABLE: '来源已不可读',
}
const problems: Record<string, string> = {
  PLAN_REVISION_CONFLICT: '计划版本已变化；保留当前输入，请核对后明确载入新版本。',
  PLAN_SNAPSHOT_OUTDATED: '返回了较旧的计划，未覆盖已知的新版本。',
  PLAN_INPUT_CHANGED: '分析输入已变化。请重新分析并建立新草稿，不能替换旧引用。',
  PLAN_SOURCE_CHANGED: '来源版本已变化。请重新分析并建立新草稿。',
  PLAN_ACTIONS_CHANGED: '审核的任务内容已变化，旧确认不能用于新内容。',
  CALENDAR_REVISION_CONFLICT: '日历已变化；编辑时需明确采用当前日历版本并重新审核。',
  CONFIRMATION_EXPIRED: '服务端确认已过期；重放不会延长有效期。请重新审核。',
  CONFIRMATION_CONSUMED: '确认已被消耗。请查询原提交结果，不要换编号重复提交。',
  CONFIRMATION_INVALIDATED: '确认已失效。请核对计划、来源及日历，不能自动重新确认。',
  PLAN_SOURCE_UNAVAILABLE: '计划或来源已不可读，已停止读取并隐藏正文。',
  PLAN_NOT_DRAFT: '此计划已不处于草稿状态，不能再次编辑或执行。',
  PLAN_NOT_SCHEDULABLE: '服务端仍发现排程问题；请逐项修改后重新审核。',
  IDEMPOTENCY_CONFLICT: '请求编号已绑定不同内容，不能改写这次意图。',
  SUBMISSION_FAILED: '正式写入未完成。请查询持久结果，仅在核对后重发同一请求。',
  DEMO_AGENT_DISABLED: '当前部署未开启模拟能力；不会切换真实服务。',
}
export const planProblem = (code: string) => problems[code] ?? code
const submittedChanges: Record<string, string> = {
  PLAN_INPUT_CHANGED: '当前分析输入与原计划绑定不同。',
  PLAN_SOURCE_CHANGED: '当前来源版本与原计划绑定不同。',
  CALENDAR_REVISION_CONFLICT: '当前日历版本与原计划绑定不同；提交本身也会推进日历版本。',
}
export const submittedPlanChange = (code: string) => submittedChanges[code] ?? reasonText(code)
export function PlanError({ error, retry }: { error: unknown; retry?: () => void }) {
  return <>
    <ErrorNotice error={error} onRetry={retry} />
    {error instanceof ApiError && <p className="plan-warning">
      {error.status === 403 || error.status === 404 ? '记录不存在、已删除或不属于当前账号。旧正文不能继续使用，请返回来源页核对。'
        : problems[error.code] ?? (error.status === 409 ? '不会自动改版本、重新确认或换编号重提。请明确核对。' : '未把读取或提交失败当作成功。')}
    </p>}
  </>
}
export const planTime = (value: string, zone: string) => validZone(zone)
  ? `${new Date(value).toLocaleString('zh-CN', { timeZone: zone })} (${zone})`
  : `${value}（原时区 ${zone} 不可识别，请修正）`

export function PlanBoundary({ analysis }: { analysis: Analysis }) {
  const currency = analysis.usage.currency === 'CNY' ? '人民币（CNY）' : '美元'
  return <aside className="plan-boundary" role="note"><strong>建议须人工审核，最后一步才正式写入</strong>
    <p>{analysis.model_version === 'demo-agent-v1'
      ? '来源是确定性 Java 模拟，没有真实模型、ASR、OCR 或视觉质量保证。DEMO_CREDIT 是模拟额度，不是真实费用。'
      : analysis.simulated ? `来源是本机协议桩，不是实际模型结论；${currency}数值仅为测试估算。`
        : `来源是协议模型响应，仍须核对引用与内容；${currency}数值是冻结费率估算，不是供应商账单。`}</p>
    <p>草稿和服务端确认均不创建资源。只有显式提交成功，才新增待办学习任务、准备日程及所选站内提醒；不记录已完成，也不是掌握证明。</p>
  </aside>
}

export function BindingDetails({ value }: { value: PlanBinding }) {
  return <details className="plan-binding"><summary>本次审核的精确版本绑定</summary>
    <dl><dt>计划版本</dt><dd>{value.plan_revision}</dd><dt>日历版本</dt><dd>{value.calendar_revision}</dd>
      <dt>输入编号</dt><dd>{value.input_id}</dd><dt>输入 SHA-256</dt><dd>{value.input_sha256}</dd>
      <dt>来源 SHA-256</dt><dd>{value.sources_sha256}</dd><dt>动作 SHA-256</dt><dd>{value.actions_sha256}</dd></dl>
    <p>由服务器签发，原样确认。只有哈希匹配并不等于获得写入授权。</p>
  </details>
}

export function PlanContents({ plan, scope, input, zone }: {
  plan: Plan; scope: PlanScope; input: AnalysisInputSnapshot; zone: string
}) {
  const selected = snapshotInput(input)
  const isSubmitted = plan.state === 'SUBMITTED'
  return <section className="plan-section" aria-label={isSubmitted ? '已提交的历史计划内容' : '待审核的计划内容'}>
    <div className="panel plan-section"><h2>来源与假设</h2>
      <p>绑定分析输入第 {input.revision} 版，不会把历史来源替换为当前版本。</p>
      <p className="preserve-lines">{selected?.goal}</p>
      {selected && <p>投递 {selected.application_version} · 面试 {selected.interview_version} · JD / 简历第 {selected.material_revision} 版</p>}
      <ul>{plan.assumptions.map((text, index) => <li key={index}>{text}</li>)}</ul>
      <BindingDetails value={plan.binding} />
    </div>
    {plan.items.map((item, index) => <article className="panel plan-item" key={`${item.id}:${index}`} aria-label={`计划项 ${index + 1}`}>
      <span className="section-label">{isSubmitted ? '历史计划项' : '拟新增任务与准备日程'} · {index + 1}</span><h2>{item.title}</h2>
      <p className="preserve-lines">{item.reason}</p>
      {item.notes && <p className="preserve-lines">备注：{item.notes}</p>}
      <p>{item.recommendation_index == null ? '人工填写理由，不声明来自报告建议。' : `引用绑定报告的第 ${item.recommendation_index + 1} 项建议；不是真实质量证明。`}</p>
      <p>预计 {item.duration_minutes} 分钟 · 截止：{item.deadline_at ? planTime(item.deadline_at, item.slot?.time_zone ?? zone) : '尚未指定'}</p>
      <p>{item.slot ? `${planTime(item.slot.starts_at, item.slot.time_zone)} — ${planTime(item.slot.ends_at, item.slot.time_zone)}` : '尚无安排，不代表全天可用。'}</p>
      <p>站内提醒：{item.reminder_minutes.length ? item.reminder_minutes.map(value =>
        value === 1440 ? '提前 24 小时' : value === 60 ? '提前 1 小时' : `尚未支持的 ${value} 分钟`).join('、') : '关闭'}</p>
      <p className="field-hint">不会发邮件、短信或系统推送；提醒记录不等于通知已生成或已读。</p>
      <ul className="plan-citations">{plan.assessments[index].sources.map(reference => {
        const source = selected?.sources.find(value => value.revision_id === reference.revision_id)
        return <li key={`${reference.evidence_id}:${reference.revision_id}`}>{source
          ? <Link to={`/applications/${scope.application}/interviews/${scope.interview}/evidence?${new URLSearchParams({
            asset: source.asset_id, revision: reference.revision_id, evidence: reference.evidence_id,
          })}`}>证据 {reference.evidence_id} · 绑定版本 {reference.revision_id}</Link>
          : <PlanError error={new Error('引用未绑定到该输入版本，未生成导航链接。')} />}</li>
      })}</ul>
      {plan.assessments[index].issues.length > 0 && <div className={isSubmitted ? 'plan-section' : 'plan-warning'}>
        <strong>{isSubmitted ? '当前条件下的校验信息 · 非原提交结果' : '服务端逐项问题 · 尚不能确认'}</strong>
        {isSubmitted && <p>以下是按当前条件重新校验的信息，可能包含本次提交已创建的日程；不是原提交回执，也不是再次执行的要求。</p>}
        <ul>{plan.assessments[index].issues.map((issue, at) => <li key={at}>{issue.message} <small>({issue.code})</small></li>)}</ul></div>}
    </article>)}
  </section>
}
