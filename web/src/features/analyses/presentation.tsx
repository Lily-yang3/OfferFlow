import { Link } from 'react-router'
import type { AgentCapabilities, Analysis } from '../../api/analyses'
import { ApiError } from '../../api/client'
import { ErrorNotice } from '../../components/Feedback'

export const analysisStates: Record<Analysis['state'], string> = {
  QUEUED: '等待执行', RUNNING: '正在模拟复盘', RETRY_WAIT: '等待后台有限重试', WAITING_INPUT: '等待你补充输入',
  COMPLETED: '模拟报告已保存', FAILED: '本次执行失败', CANCELLED: '已取消', EXPIRED: '输入已失效',
}
export const analysisProblems: Record<NonNullable<Analysis['problem']>, string> = {
  MODEL_LIMIT: '模型调用次数已达本次上限。重试或补充不会重置计数；请检查输入后另行发起复盘。',
  TOOL_LIMIT: '只读工具调用次数已达上限，未继续执行或拼接成功报告。',
  ACTIVE_TIME_LIMIT: '累计活动时间额度已耗尽。排队、等待补充和重试都不会重置额度。',
  BUDGET_EXCEEDED: '模拟预算不足。本次运行及账号 / 全局日额度共同约束调用；不会绕过预算继续执行。',
  CONCURRENCY_LIMIT: '当前可用执行名额不足；仅在服务端允许时可显式重试。',
  PRICE_UNKNOWN: '没有有效的模拟计价规则，已拒绝继续调用；未知价格不按免费处理。',
  TIMEOUT_UNKNOWN: '模拟调用超时，用量尚未确认。未知额度和执行占用仍保留，不等于零用量。',
  INVALID_STRUCTURE: '模拟返回值结构不合规，未发布成功报告。',
  INVALID_CITATION: '引用未通过归属、所选版本或有效性校验，未发布报告。',
  TOOL_NOT_ALLOWED: '请求了未允许的工具，已停止；没有执行正式写入。',
  INVALID_TOOL_ARGUMENTS: '只读工具参数不符合约定，已停止。',
  UNSUPPORTED_CAPABILITY: '请求的能力未实现；本地引擎不提供图像理解或真实模型能力。',
  SOURCE_OUTDATED: '所选来源或投递 / 面试上下文已变化。请明确选择当前版本，不会自动替换历史输入。',
  SOURCE_UNAVAILABLE: '所选来源已不可用。请回素材与证据页核对，不能继续沿用旧来源。',
  INPUT_UNAVAILABLE: '持久任务输入已失效，不能继续展示为可用结果。请重新核对来源。',
  EXECUTION_FAILED: '后台执行未完成。请检查服务状态；仅在允许时显式重试，历史计数不清零。',
  DISPATCH_FAILED: '任务派发已用尽本轮次数。服务恢复后，可在允许时显式重试；不会自动新建复盘。',
}
export const toolNames: Record<string, string> = {
  get_case_context: '读取投递与面试上下文', search_evidence: '检索所选证据',
  get_evidence_detail: '读取指定证据版本', get_calendar: '读取日历快照',
  propose_slots: '生成只读候选时间', get_learning_history: '读取已有学习记录',
}
const reasons: Record<string, string> = {
  CASE_CONTEXT_CHANGED: '投递、面试或资料版本已变化',
  REQUIRED_JD: '缺少必需的 JD 文本',
  REQUIRED_RESUME: '缺少必需的简历文本',
  REQUIRED_EVIDENCE: '必需素材尚未明确选择证据版本',
  REQUIRED_EVIDENCE_UNRECOGNIZED: '必需证据全部标为无法确认，需要补充可确认文字',
  OPTIONAL_EVIDENCE_NOT_SELECTED: '可选素材未选择证据版本，未纳入结论',
  UNRECOGNIZED_EVIDENCE: '有证据片段无法确认，未补写猜测',
  ASSET_VERSION_CHANGED: '素材版本已变化',
  EVIDENCE_REVISION_CHANGED: '证据已有新版本',
  EVIDENCE_UNAVAILABLE: '证据不可用',
}
export function reasonText(value: string) {
  const [code, ...rest] = value.split(':')
  return reasons[code] ? `${reasons[code]}${rest.length ? ` · 素材 ${rest.join(':')}` : ''}` : value
}
export const recordedTime = (instant: string, zone: string) => `${new Date(instant).toLocaleString('zh-CN', { timeZone: zone })} (${zone})`
export const credits = (value: number) => (value / 1_000_000).toLocaleString('zh-CN', { maximumFractionDigits: 6 })

export function DemoBoundary({ capability }: { capability?: AgentCapabilities }) {
  return <aside className="analysis-boundary" role="note">
    <strong>确定性模拟复盘 · 不是对真实面试表现的评估</strong>
    <p>本地 Java 规则模拟，没有真实模型、ASR、OCR 或视觉质量保证，不产生真实费用。文字、推断和建议均不能替代人工核对。</p>
    <p>DEMO_CREDIT 是模拟额度，不是人民币或美元。复盘与候选建议本身不自动写入；正式任务、日程和提醒须在独立准备计划中明确审核、确认并提交。</p>
    {capability && <small>{capability.model_version} · {capability.adapter} · 无真实服务或自动回退</small>}
  </aside>
}

export function AnalysisError({ error, retry }: { error: unknown; retry?: () => void }) {
  return <>
    <ErrorNotice error={error} onRetry={retry} />
    {error instanceof ApiError && <p className="analysis-error-guidance">
      {error.status === 403 || error.status === 404 ? '记录或来源已删除、不可读，或不属于当前账号。旧正文已隐藏，请返回列表核对。'
        : error.code === 'DEMO_AGENT_DISABLED' ? '当前部署未开启模拟复盘。请联系本地服务维护者，不会切换真实服务。'
          : error.code === 'AGENT_INPUT_UNCHANGED' ? '补充输入必须与原快照不同；请明确选择新来源或补齐必需内容。'
            : error.status === 409 ? '请求未被自动改版本重提交。请核对最新快照并明确重新选择输入；原草稿不会被静默改写。' : ''}
    </p>}
  </>
}

export function SourceLinks({ application, interview }: { application: string; interview: string }) {
  return <div className="form-actions analysis-source-links">
    <Link className="back-link" to={`/applications/${application}`}>核对 JD / 简历与面试记录</Link>
    <Link className="back-link" to={`/applications/${application}/interviews/${interview}/materials`}>管理这轮素材</Link>
    <Link className="back-link" to={`/applications/${application}/interviews/${interview}/evidence`}>补充 / 修订模拟证据</Link>
  </div>
}

export function UsageSummary({ run }: { run: Analysis }) {
  return <section className="panel analysis-section" aria-labelledby="analysis-usage-title">
    <h2 id="analysis-usage-title">真实记录的模拟用量</h2>
    <dl className="analysis-metrics">
      <div><dt>已知 · 已结算</dt><dd>{credits(run.usage.settled_micros)}</dd></div>
      <div><dt>处理中预留</dt><dd>{credits(run.usage.reserved_micros)}</dd></div>
      <div><dt>未知 · 仍占额度</dt><dd>{credits(run.usage.unknown_micros)}</dd></div>
      <div><dt>服务端剩余额度</dt><dd>{credits(run.usage.remaining_micros)} / {credits(run.usage.limit_micros)}</dd></div>
    </dl>
    <p className="field-hint">单位 DEMO_CREDIT，无真实费用。未知用量不是零；取消不保证释放已发生的调用、未知费用或名额。</p>
    <dl className="analysis-metrics">
      <div><dt>模型调用</dt><dd>{run.usage.calls} / {run.usage.call_limit}</dd></div>
      <div><dt>只读工具调用</dt><dd>{run.activity.tool_calls} / {run.limits.tool_calls}</dd></div>
      <div><dt>已测活动时间</dt><dd>{run.activity.active_millis} ms</dd></div>
      <div><dt>预留 / 未知时间</dt><dd>{run.activity.held_millis} / {run.activity.unknown_millis} ms</dd></div>
    </dl>
    <p className="muted">累计活动时间上限 {run.limits.active_millis} ms。修复、重试、补充共享本次上限及解析使用的账号 / 全局 UTC 日额度；排队与等待输入不代表进度百分比。</p>
  </section>
}
