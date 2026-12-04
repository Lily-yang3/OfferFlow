import { z } from 'zod'
import { capabilityPolicyMatches, dmxCapabilitySchema, providerConsentSchema } from './providers'
import type { components } from './schema'
import { ApiError, json, owned, query } from './client'
import { processingJobSchema } from './assets'

type Schemas = components['schemas']
export type Analysis = Schemas['Analysis']
export type AnalysisInput = Schemas['AnalysisInput']
export type AnalysisInputSnapshot = Schemas['AnalysisInputSnapshot']
export type CreateAnalysis = Schemas['CreateAnalysis']
export type AnalysisHistoryItem = Schemas['AnalysisHistoryItem']
export type AnalysisAction = Schemas['AnalysisAction']
export type StructuredReview = Schemas['StructuredReview']
export type ReviewCitation = Schemas['ReviewCitation']
export type AgentCapabilities = Schemas['AgentCapabilities']
export type AnalysisEvent = Schemas['AnalysisEvent']

const uuid = z.uuid()
const count = z.int().nonnegative()
const timestamp = z.iso.datetime({ offset: true })
const modelVersion = z.enum(['demo-agent-v1', 'openai-review-v1', 'dmxapi-review-v1'])
export const eventCursor = z.string().regex(/^(0|[1-9][0-9]{0,18})$/)
  .pipe(z.string().refine(value => BigInt(value) <= 9223372036854775807n))
export const analysisEvent = z.strictObject({
  run_id: uuid, sequence: eventCursor.refine(value => value !== '0'),
  phase: z.enum(['EXECUTION_QUEUED', 'RUN_CHANGED', 'RUN_CANCELLED', 'MODEL_STARTED', 'TOOL_STARTED',
    'MODEL_COMPLETED', 'TOOL_COMPLETED', 'MODEL_REJECTED', 'TOOL_REJECTED', 'ACTION_UNKNOWN',
    'PROBLEM_RECORDED', 'JOB_QUEUED', 'JOB_RUNNING', 'JOB_RETRY_WAIT', 'JOB_COMPLETED',
    'JOB_FAILED', 'JOB_CANCELLED', 'JOB_EXPIRED', 'DISPATCH_CHANGED', 'USAGE_CHANGED']),
  run_version: count, job_version: count, execution_sequence: z.int().positive(),
  input_revision: z.int().positive(), action_sequence: count.max(28), created_at: timestamp,
}) satisfies z.ZodType<AnalysisEvent>
const eventBatch = z.strictObject({
  cursor: eventCursor, events: z.array(analysisEvent).max(16), more: z.boolean(), terminal: z.boolean(),
}) satisfies z.ZodType<Schemas['AnalysisEventBatch']>
export const agentScenarioSchema = z.enum([
  'SUCCESS', 'REPAIR_ONCE', 'INVALID_RESPONSE', 'TIMEOUT_UNKNOWN', 'LOOP_MODELS', 'LOOP_TOOLS', 'SLOW_SUCCESS',
])
const problem = z.enum([
  'MODEL_LIMIT', 'TOOL_LIMIT', 'ACTIVE_TIME_LIMIT', 'BUDGET_EXCEEDED', 'CONCURRENCY_LIMIT', 'PRICE_UNKNOWN',
  'TIMEOUT_UNKNOWN', 'INVALID_STRUCTURE', 'INVALID_CITATION', 'TOOL_NOT_ALLOWED', 'INVALID_TOOL_ARGUMENTS',
  'UNSUPPORTED_CAPABILITY', 'SOURCE_OUTDATED', 'SOURCE_UNAVAILABLE', 'INPUT_UNAVAILABLE', 'EXECUTION_FAILED', 'DISPATCH_FAILED',
  'PROVIDER_DISABLED', 'REFUSED', 'REJECTED', 'INPUT_TOO_LARGE', 'RATE_LIMITED', 'CREDENTIAL_UNAVAILABLE',
]).nullable() satisfies z.ZodType<Schemas['AgentProblem']>
const limits = z.object({
  model_requests: z.literal(8), tool_calls: z.literal(20), active_millis: z.literal(180000),
  owner_concurrency: z.literal(2), global_concurrency: z.literal(4),
}) satisfies z.ZodType<Schemas['AgentLimits']>
const capabilities = z.object({
  demo_enabled: z.boolean(), real_provider_enabled: z.boolean(), spring_ai_integrated: z.literal(false),
  adapter: z.literal('DETERMINISTIC_JAVA_STUB'), model_version: z.literal('demo-agent-v1'), image_inspection_supported: z.boolean(),
  tools: z.array(z.enum(['get_case_context', 'search_evidence', 'get_evidence_detail', 'get_calendar', 'propose_slots', 'get_learning_history'])),
  defaults: limits, provider_mode: z.enum(['DISABLED', 'LOOPBACK', 'EXTERNAL']), real_model_version: z.literal('openai-review-v1'),
  real_image_limit: z.literal(4), provider_policy: providerConsentSchema.nullable(), usage_reconciliation_required: z.boolean(),
  dmxapi: dmxCapabilitySchema.extend({ model_version: z.literal('dmxapi-review-v1') }),
}).refine(capabilityPolicyMatches, { message: '协议能力与所显示的配置身份不一致。' }) satisfies z.ZodType<AgentCapabilities>

export const analysisInputSchema = z.object({
  goal: z.string().min(1, '请输入本次复盘目标。').max(2000, '复盘目标最多 2,000 个字符。').refine(value => value.trim().length > 0),
  application_version: count, interview_version: count, material_revision: z.int().positive(),
  sources: z.array(z.object({ asset_id: uuid, revision_id: uuid.nullable().optional(), required: z.boolean() })).min(1).max(8),
  require_jd: z.boolean(), require_resume: z.boolean(), calendar_from: timestamp, calendar_to: timestamp,
}).refine(value => new Set(value.sources.map(source => source.asset_id)).size === value.sources.length, '不能重复选择同一素材。')
  .refine(value => value.sources.some(source => source.required), '至少选择一项必需素材。')
  .refine(value => {
    const duration = Date.parse(value.calendar_to) - Date.parse(value.calendar_from)
    return duration > 0 && duration <= 62 * 86_400_000
  }, '候选排程范围的结束须晚于开始，且不超过 62 天。') satisfies z.ZodType<AnalysisInput>

export function snapshotInput(snapshot: AnalysisInputSnapshot): AnalysisInput | null {
  if (snapshot.content_json === null) return null
  try { return analysisInputSchema.parse(JSON.parse(snapshot.content_json)) }
  catch (error) {
    if (error instanceof SyntaxError || error instanceof z.ZodError) {
      throw new ApiError(200, 'INVALID_RESPONSE', '持久输入快照格式不符合约定，未展示其报告或来源。')
    }
    throw error
  }
}

const snapshot = z.object({
  id: uuid, owner_id: uuid, run_id: uuid, revision: z.int().positive(),
  content_json: z.string().nullable(), content_sha256: z.string().regex(/^[a-f0-9]{64}$/), created_at: timestamp,
}).superRefine((value, context) => {
  try { snapshotInput(value) }
  catch (error) {
    if (!(error instanceof ApiError)) throw error
    context.addIssue({ code: 'custom', message: error.message, path: ['content_json'] })
  }
}) satisfies z.ZodType<AnalysisInputSnapshot>

const citation = z.object({ evidence_id: uuid, revision_id: uuid }) satisfies z.ZodType<ReviewCitation>
const distinctCitations = (items: ReviewCitation[]) =>
  new Set(items.map(item => `${item.evidence_id}:${item.revision_id}`)).size === items.length
const citations = z.array(citation).min(1).max(20).refine(distinctCitations)
const statement = z.object({ text: z.string().min(1).max(1000), citations })
const report = z.object({
  schema_version: z.literal(1), model_version: modelVersion, simulated: z.boolean(),
  observations: z.array(statement).min(1).max(12), inferences: z.array(statement).min(1).max(12),
  recommendations: z.array(statement).min(1).max(12), missing_information: z.array(z.string().min(1).max(500)).max(20),
  sources: citations,
}).refine(value => (value.model_version !== 'demo-agent-v1' || value.simulated)
  && [...value.observations, ...value.inferences, ...value.recommendations].every(item =>
  item.citations.every(reference => value.sources.some(source => source.evidence_id === reference.evidence_id
    && source.revision_id === reference.revision_id)))) satisfies z.ZodType<StructuredReview>
const action = z.object({
  id: uuid, input_id: uuid, sequence: z.int().min(1).max(28), kind: z.enum(['MODEL', 'TOOL']), name: z.string(),
  state: z.enum(['STARTED', 'COMPLETED', 'REJECTED', 'UNKNOWN']), summary: z.string().max(500).nullable(), problem,
  reservation_id: uuid.nullable(), elapsed_millis: count.max(30000).nullable(), started_at: timestamp,
}) satisfies z.ZodType<AnalysisAction>
const usage = z.object({
  currency: z.enum(['DEMO_CREDIT', 'USD', 'CNY']), limit_micros: count.min(1), settled_micros: count, reserved_micros: count,
  unknown_micros: count, calls: count.max(8), call_limit: z.literal(8), remaining_micros: count,
}).refine(value => value.settled_micros + value.reserved_micros + value.unknown_micros + value.remaining_micros === value.limit_micros) satisfies z.ZodType<Schemas['AgentUsage']>

function boundReport(input: AnalysisInputSnapshot, value: StructuredReview | null) {
  if (!value) return true
  const selected = snapshotInput(input)
  return selected !== null && value.sources.every(reference =>
    selected.sources.some(source => source.revision_id === reference.revision_id))
    && selected.sources.filter(source => source.required).every(source => value.sources.some(reference => reference.revision_id === source.revision_id))
}

const analysis = z.object({
  id: uuid, application_id: uuid, interview_id: uuid, version: count, event_cursor: eventCursor,
  state: z.enum(['QUEUED', 'RUNNING', 'RETRY_WAIT', 'WAITING_INPUT', 'COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED']),
  model_version: modelVersion, simulated: z.boolean(), scenario: agentScenarioSchema,
  input: snapshot, job: processingJobSchema, problem, report: report.nullable(), missing_information: z.array(z.string()),
  outdated: z.boolean(), outdated_reasons: z.array(z.string()), usage,
  activity: z.object({ tool_calls: count.max(20), active_millis: count.max(180000), held_millis: count.max(180000), unknown_millis: count.max(180000) }),
  limits, actions: z.array(action).max(28), can_retry: z.boolean(), can_resume: z.boolean(),
}).refine(value => value.input.run_id === value.id && value.job.operation === 'agent.review'
  && (value.model_version === 'demo-agent-v1' ? value.simulated && value.usage.currency === 'DEMO_CREDIT' && value.usage.limit_micros === 8000000
    : value.usage.currency === (value.model_version === 'dmxapi-review-v1' ? 'CNY' : 'USD'))
  && (!value.report || (value.state === 'COMPLETED' && value.job.input_available
    && value.report.model_version === value.model_version && value.report.simulated === value.simulated))
  && value.activity.active_millis + value.activity.held_millis + value.activity.unknown_millis <= value.limits.active_millis
  && boundReport(value.input, value.report)) satisfies z.ZodType<Analysis>
const outcome = z.object({
  run_id: uuid, execution_id: uuid, input_id: uuid, final_action_id: uuid, model_version: modelVersion,
  simulated: z.boolean(), kind: z.enum(['WAIT', 'REPORT']), report: report.nullable(), missing_information: z.array(z.string()),
}).refine(value => (value.kind === 'REPORT') === (value.report !== null)
  && (value.model_version !== 'demo-agent-v1' || value.simulated)
  && (!value.report || (value.report.model_version === value.model_version && value.report.simulated === value.simulated))) satisfies z.ZodType<Schemas['AnalysisOutcome']>
const historyItem = z.object({
  id: uuid, sequence: z.int().positive(), input: snapshot, job: processingJobSchema, outcome: outcome.nullable(),
  outdated: z.boolean(), outdated_reasons: z.array(z.string()),
}).refine(value => !value.outcome || (value.outcome.execution_id === value.id && value.outcome.input_id === value.input.id
  && value.outcome.run_id === value.input.run_id && boundReport(value.input, value.outcome.report))) satisfies z.ZodType<AnalysisHistoryItem>
const actionDetail = z.object({
  action, arguments: z.record(z.string(), z.unknown()).nullable(), result: z.record(z.string(), z.unknown()).nullable(), outdated: z.boolean(),
})
export type AnalysisActionDetail = z.infer<typeof actionDetail>

const scoped = (owner: string, value: Analysis, application?: string, interview?: string) =>
  value.input.owner_id === owner && (!application || value.application_id === application) && (!interview || value.interview_id === interview)
const post = (body: unknown, key?: string, signal?: AbortSignal) => {
  const init = json('POST', body)
  const headers = new Headers(init.headers)
  if (key) headers.set('Idempotency-Key', key)
  return { ...init, headers, signal }
}

export const analysesApi = {
  capabilities: (owner: string, signal?: AbortSignal) => owned(owner, '/agents/capabilities', capabilities, { signal }),
  list: (owner: string, application: string, interview: string, cursor: string, signal?: AbortSignal) =>
    owned(owner, `/applications/${application}/interviews/${interview}/analyses${query({ cursor, limit: '5' })}`,
      z.object({ items: z.array(analysis), next_cursor: z.string().nullable() })
        .refine(value => value.items.every(item => scoped(owner, item, application, interview))), { signal }),
  get: (owner: string, id: string, application: string, interview: string, signal?: AbortSignal) =>
    owned(owner, `/analyses/${id}`, analysis.refine(value => value.id === id && scoped(owner, value, application, interview)), { signal }),
  events: (owner: string, id: string, after: string, signal?: AbortSignal) =>
    owned(owner, `/analyses/${id}/events${query({ after })}`, eventBatch.refine(value => {
      let cursor = BigInt(after)
      for (const event of value.events) {
        if (event.run_id !== id || BigInt(event.sequence) !== ++cursor) return false
      }
      return cursor <= BigInt(value.cursor) && value.more === (cursor < BigInt(value.cursor))
    }), { signal }),
  create: (owner: string, input: CreateAnalysis, key: string, signal?: AbortSignal) =>
    owned(owner, '/analyses', analysis.refine(value => scoped(owner, value, input.application_id, input.interview_id)), post(input, key, signal)),
  resume: (owner: string, id: string, input: Schemas['ResumeAnalysis'], key: string, signal?: AbortSignal) =>
    owned(owner, `/analyses/${id}/resume`, analysis.refine(value => value.id === id && scoped(owner, value)), post(input, key, signal)),
  retry: (owner: string, id: string, version: number, key: string, signal?: AbortSignal) =>
    owned(owner, `/analyses/${id}/retry`, analysis.refine(value => value.id === id && scoped(owner, value)), post({ version }, key, signal)),
  cancel: (owner: string, id: string, version: number, signal?: AbortSignal) =>
    owned(owner, `/analyses/${id}/cancel`, analysis.refine(value => value.id === id && scoped(owner, value)), post({ version }, undefined, signal)),
  history: (owner: string, id: string, signal?: AbortSignal) =>
    owned(owner, `/analyses/${id}/history`, z.array(historyItem)
      .refine(items => items.every(item => item.input.owner_id === owner && item.input.run_id === id)), { signal }),
  action: (owner: string, id: string, actionId: string, inputId: string, signal?: AbortSignal) =>
    owned(owner, `/analyses/${id}/actions/${actionId}`,
      actionDetail.refine(value => value.action.id === actionId && value.action.input_id === inputId), { signal }),
}
