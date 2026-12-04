import { Link } from 'react-router'
import type { AgentCapabilities, Analysis } from '../../api/analyses'
import { ApiError } from '../../api/client'
import { analysisProvider } from '../../api/providers'
import { ErrorNotice } from '../../components/Feedback'

export const analysisStates: Record<Analysis['state'], string> = {
  QUEUED: '等待执行', RUNNING: '正在模拟复盘', RETRY_WAIT: '等待后台有限重试', WAITING_INPUT: '等待你补充输入',
  COMPLETED: '模拟报告已保存', FAILED: '本次执行失败', CANCELLED: '已取消', EXPIRED: '输入已失效',
}
export const analysisState = (run: Analysis) => run.model_version !== 'demo-agent-v1' && run.state === 'RUNNING' ? '正在协议复盘'
  : run.model_version !== 'demo-agent-v1' && run.state === 'COMPLETED' ? '协议报告已保存' : analysisStates[run.state]
export const modelName = (run: Pick<Analysis, 'model_version' | 'simulated'>) => run.model_version === 'demo-agent-v1'
  ? '确定性模拟模型' : run.simulated ? `${analysisProvider(run.model_version) === 'DMXAPI' ? 'DMXAPI ' : ''}本机协议桩`
    : `${analysisProvider(run.model_version) === 'DMXAPI' ? 'DMXAPI' : 'OpenAI'} 协议模型`
export const analysisProblems: Record<NonNullable<Analysis['problem']>, string> = {
  MODEL_LIMIT: '模型调用次数已达本次上限。重试或补充不会重置计数；请检查输入后另行发起复盘。',
  TOOL_LIMIT: '只读工具调用次数已达上限，未继续执行或拼接成功报告。',
  ACTIVE_TIME_LIMIT: '累计活动时间额度已耗尽。排队、等待补充和重试都不会重置额度。',
  BUDGET_EXCEEDED: '预算不足。本次运行及账号 / 全局日额度共同约束调用；不会绕过预算继续执行。',
  CONCURRENCY_LIMIT: '当前可用执行名额不足；仅在服务端允许时可显式重试。',
  PRICE_UNKNOWN: '没有有效的固定计价规则，已拒绝继续调用；未知价格不按免费处理。',
  TIMEOUT_UNKNOWN: '调用超时。已经发送的生成请求没有可靠用量时保留预留，不等于零用量。',
  INVALID_STRUCTURE: '返回值结构不合规，未发布成功报告。',
  INVALID_CITATION: '引用未通过归属、所选版本或有效性校验，未发布报告。',
  TOOL_NOT_ALLOWED: '请求了未允许的工具，已停止；没有执行正式写入。',
  INVALID_TOOL_ARGUMENTS: '只读工具参数不符合约定，已停止。',
  UNSUPPORTED_CAPABILITY: '请求了所选处理方式不支持的能力，不会自动切换服务。',
  SOURCE_OUTDATED: '所选来源或投递 / 面试上下文已变化。请明确选择当前版本，不会自动替换历史输入。',
  SOURCE_UNAVAILABLE: '所选来源已不可用。请回素材与证据页核对，不能继续沿用旧来源。',
  INPUT_UNAVAILABLE: '持久任务输入已失效，不能继续展示为可用结果。请重新核对来源。',
  EXECUTION_FAILED: '后台执行未完成。请检查服务状态；仅在允许时显式重试，历史计数不清零。',
  DISPATCH_FAILED: '任务派发已用尽本轮次数。服务恢复后，可在允许时显式重试；不会自动新建复盘。',
  PROVIDER_DISABLED: '所选协议未启用，未自动切换为模拟结果或其他服务。',
  REFUSED: '服务拒绝生成该内容，没有发布占位报告。',
  REJECTED: '服务拒绝协议请求，请核对配置；未展示供应商原始错误内容。',
  INPUT_TOO_LARGE: '原件或上下文超出有界限制，请缩小处理范围。',
  RATE_LIMITED: '服务返回限流；仅按持久任务的有限重试规则继续。',
  CREDENTIAL_UNAVAILABLE: '后端凭据不可访问（可能缺失、锁定、拒绝或超时），未发送请求。请在本机核对，不要在聊天或网页填写密钥。',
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
  SIMULATED_EVIDENCE: '输入包含模拟或协议桩证据，不能作为真实内容事实',
}
export function reasonText(value: string) {
  const [code, ...rest] = value.split(':')
  return reasons[code] ? `${reasons[code]}${rest.length ? ` · 素材 ${rest.join(':')}` : ''}` : value
}
export const recordedTime = (instant: string, zone: string) => `${new Date(instant).toLocaleString('zh-CN', { timeZone: zone })} (${zone})`
export const credits = (value: number) => (value / 1_000_000).toLocaleString('zh-CN', { maximumFractionDigits: 6 })

export function DemoBoundary({ capability }: { capability?: AgentCapabilities }) {
  return <aside className="analysis-boundary" role="note">
    <strong>默认确定性模拟 · 明确选择后才使用已配置协议</strong>
    <p>默认本地 Java 规则模拟，不调用真实模型，不产生真实费用。协议模式不会自动启用或回退；本机协议桩不证明模型质量，外部模式须单独配置与授权。文字、推断和建议均不能替代人工核对。</p>
    <p>DEMO_CREDIT 是模拟额度，不是人民币或美元。复盘与候选建议本身不自动写入；正式任务、日程和提醒须在独立准备计划中明确审核、确认并提交。</p>
    {capability && <small>{capability.model_version} · {capability.adapter} · OpenAI {capability.provider_mode} · DMXAPI {capability.dmxapi.mode} · 无自动回退</small>}
    {capability?.dmxapi.unavailable_reason === 'CONTRACT_UNVERIFIED' && <p>DMXAPI 真实计费契约尚未确认，外部调用保持关闭。
      仅保存钥匙串项目不会启用模型或收费；不会探测密钥，也不把其他模型示例当作已验证支持。</p>}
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
    <Link className="back-link" to={`/applications/${application}/interviews/${interview}/evidence`}>补充 / 修订证据</Link>
  </div>
}

export function UsageSummary({ run, usageBlocked }: { run: Analysis; usageBlocked: boolean | undefined }) {
  const demo = run.model_version === 'demo-agent-v1'
  const unavailable = !demo && usageBlocked !== false
  return <section className="panel analysis-section" aria-labelledby="analysis-usage-title">
    <h2 id="analysis-usage-title">{demo ? '真实记录的模拟用量' : '协议用量与固定费率估算'}</h2>
    <dl className="analysis-metrics">
      <div><dt>已知 · 已结算</dt><dd>{credits(run.usage.settled_micros)}</dd></div>
      <div><dt>处理中预留</dt><dd>{credits(run.usage.reserved_micros)}</dd></div>
      <div><dt>未知 · 仍占额度</dt><dd>{credits(run.usage.unknown_micros)}</dd></div>
      <div><dt>{unavailable ? '付费调用准入' : '服务端剩余额度'}</dt><dd>{unavailable
        ? usageBlocked ? '费用待核对 · 不可继续协议调用' : '尚未核对 · 不显示可用付费额度'
        : `${credits(run.usage.remaining_micros)} / ${credits(run.usage.limit_micros)}`}</dd></div>
    </dl>
    <p className="field-hint">{demo ? '单位 DEMO_CREDIT，无真实费用。' : run.simulated
      ? `单位 ${run.usage.currency}，为本机协议桩的合成测试估算，不是实际费用。`
      : `单位 ${run.usage.currency}，按冻结费率与回执估算，不是供应商账单。`}
      未知用量不是零；取消不保证释放已发生的调用、未知费用或名额。</p>
    {unavailable && <p className="analysis-warning">{usageBlocked
      ? '恢复后的账本可能缺失已发生用量，上述历史数字只代表备份内记录，不能把差额当作可用付费额度。'
      : '尚未取得当前费用准入状态；历史账本仍可核对，但不把差额显示为可用付费额度。'}</p>}
    <dl className="analysis-metrics">
      <div><dt>{demo ? '模型调用' : run.model_version === 'openai-review-v1' ? '调用尝试（含预检）' : '调用尝试（无免费计数预检）'}</dt><dd>{run.usage.calls} / {run.usage.call_limit}</dd></div>
      <div><dt>只读工具调用</dt><dd>{run.activity.tool_calls} / {run.limits.tool_calls}</dd></div>
      <div><dt>已测活动时间</dt><dd>{run.activity.active_millis} ms</dd></div>
      <div><dt>预留 / 未知时间</dt><dd>{run.activity.held_millis} / {run.activity.unknown_millis} ms</dd></div>
    </dl>
    <p className="muted">累计活动时间上限 {run.limits.active_millis} ms。修复、重试、补充共享本次上限及解析使用的账号 / 全局 UTC 日额度；排队与等待输入不代表进度百分比。</p>
  </section>
}
