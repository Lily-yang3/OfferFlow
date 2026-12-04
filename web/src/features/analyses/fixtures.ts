import type { Application, Interview, User } from '../../api/client'
import type { Asset } from '../../api/assets'
import type { EvidenceDocument } from '../../api/evidence'
import type { AgentCapabilities, Analysis, AnalysisEvent, AnalysisHistoryItem, AnalysisInput, StructuredReview } from '../../api/analyses'

export const fixtureUser: User = {
  id: '11111111-1111-4111-8111-111111111111', username: 'synthetic-review',
  display_name: '合成复盘账号', time_zone: 'Asia/Shanghai',
}
export const fixtureApplication: Application = {
  id: '22222222-2222-4222-8222-222222222222', company_name: '合成星桥公司', job_title: '后端开发实习生',
  source: '受控合成夹具', notes: null, stage: 'INTERVIEWING', version: 3, material_revision: 2,
  created_at: '2026-12-01T04:00:00Z', updated_at: '2026-12-02T04:00:00Z', follow_up_date: null,
}
export const fixtureInterview: Interview = {
  id: '44444444-4444-4444-8444-444444444444', round_name: '合成技术面', status: 'COMPLETED', notes: null, version: 2,
  created_at: fixtureApplication.created_at, updated_at: fixtureApplication.updated_at,
  calendar_event_id: null, scheduled_start: null, scheduled_end: null, scheduled_time_zone: null,
}
export const fixtureAsset: Asset = {
  id: '55555555-5555-4555-8555-555555555555', application_id: fixtureApplication.id, interview_id: fixtureInterview.id,
  file_name: '合成复盘材料.pdf', declared_content_type: 'application/pdf', kind: 'PDF', bytes: 100, version: 4, state: 'READY',
  created_at: fixtureApplication.created_at, updated_at: fixtureApplication.updated_at, upload_expires_at: '2030-01-01T00:00:00Z',
  delete_requested_at: null, upload_failure: null, problem: null,
  media: { format: 'PDF', sha256: 'a'.repeat(64), bytes: 100, duration_millis: null, width: null, height: null, pages: 1 },
  verification: null, cleanup: null, can_confirm: false, can_retry: false, can_download: true, can_recover_upload: false, deletion: null,
}
export const fixtureEvidence: EvidenceDocument = {
  id: '77777777-7777-4777-8777-777777777777', asset_id: fixtureAsset.id, application_id: fixtureApplication.id,
  interview_id: fixtureInterview.id, file_name: fixtureAsset.file_name, modality: 'PDF', current_version: 2,
  revision: {
    id: '88888888-8888-4888-8888-888888888888', version: 2, parse_id: '99999999-9999-4999-8999-999999999999',
    previous_id: '88888888-8888-4888-8888-888888888887', source_version: 4, source_sha256: 'a'.repeat(64),
    processor_version: 'demo-v1', simulated: true, checkpoint_sha256: 'b'.repeat(64), content_sha256: 'c'.repeat(64),
    change_kind: 'MANUAL_EDIT', reason: '合成夹具的明确修订。', created_at: fixtureApplication.updated_at, current: true,
  },
  items: [{
    id: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', position: 1, text: '合成证据：说明事务隔离与失败恢复边界。',
    unrecognized: false, locator: { available: false, reason: 'SIMULATED_SOURCE' },
  }],
}
export const fixtureInput: AnalysisInput = {
  goal: '复盘事务隔离与失败恢复的表达', application_version: 3, interview_version: 2, material_revision: 2,
  sources: [{ asset_id: fixtureAsset.id, revision_id: fixtureEvidence.revision.id, required: true }],
  require_jd: true, require_resume: true, calendar_from: '2026-12-04T01:00:00Z', calendar_to: '2026-12-11T01:00:00Z',
}
const citations = [{ evidence_id: fixtureEvidence.items[0].id, revision_id: fixtureEvidence.revision.id }]
export const fixtureReport: StructuredReview = {
  schema_version: 1, model_version: 'demo-agent-v1', simulated: true,
  observations: [{ text: '模拟观察：所选文字提到了事务隔离与失败恢复。', citations }],
  inferences: [{ text: '模拟推断：仅是确定性演示，不评估真实面试表现。', citations }],
  recommendations: [{ text: '练习建议：人工核对所引版本后再决定练习内容。未创建正式任务。', citations }],
  missing_information: [`UNRECOGNIZED_EVIDENCE:${fixtureAsset.id}`], sources: citations,
}
export const fixtureCapabilities: AgentCapabilities = {
  demo_enabled: true, real_provider_enabled: false, spring_ai_integrated: false, adapter: 'DETERMINISTIC_JAVA_STUB',
  model_version: 'demo-agent-v1', image_inspection_supported: false,
  provider_mode: 'DISABLED', real_model_version: 'openai-review-v1', real_image_limit: 4, provider_policy: null,
  usage_reconciliation_required: false,
  dmxapi: { mode: 'DISABLED', configured: false, enabled: false, model_version: 'dmxapi-review-v1', model: null,
    currency: 'CNY', policy: null, unavailable_reason: 'DISABLED' },
  tools: ['get_case_context', 'search_evidence', 'get_evidence_detail', 'get_calendar', 'propose_slots', 'get_learning_history'],
  defaults: { model_requests: 8, tool_calls: 20, active_millis: 180000, owner_concurrency: 2, global_concurrency: 4 },
}
export const fixtureRunId = '66666666-6666-4666-8666-666666666666'
export const fixtureActionId = 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee'
export const fixtureBase = `/applications/${fixtureApplication.id}/interviews/${fixtureInterview.id}/analyses`
export function fixtureEvent(sequence = '41', phase: AnalysisEvent['phase'] = 'MODEL_STARTED'): AnalysisEvent {
  return { run_id: fixtureRunId, sequence, phase, run_version: 25, job_version: 5, execution_sequence: 1,
    input_revision: 1, action_sequence: 7, created_at: fixtureApplication.updated_at }
}

export function fixtureRun(patch: Partial<Analysis> = {}): Analysis {
  const state = patch.state ?? 'COMPLETED'
  return structuredClone({
    id: fixtureRunId, application_id: fixtureApplication.id, interview_id: fixtureInterview.id, version: 24, event_cursor: '40',
    state, model_version: 'demo-agent-v1', simulated: true, scenario: 'SUCCESS',
    input: { id: 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', owner_id: fixtureUser.id, run_id: fixtureRunId, revision: 1,
      content_json: JSON.stringify(fixtureInput), content_sha256: 'd'.repeat(64), created_at: fixtureApplication.updated_at },
    job: {
      id: 'cccccccc-cccc-4ccc-8ccc-cccccccccccc', operation: 'agent.review', processor_version: 'demo-agent-v1',
      state: state === 'WAITING_INPUT' ? 'COMPLETED' : state, version: 5, input_snapshot_id: 'dddddddd-dddd-4ddd-8ddd-dddddddddddd',
      input_revision: 1, input_available: state !== 'EXPIRED', created_at: fixtureApplication.updated_at,
      updated_at: fixtureApplication.updated_at, steps: [], dispatches: [],
    },
    problem: null, report: state === 'COMPLETED' ? fixtureReport : null,
    missing_information: state === 'WAITING_INPUT' ? [`REQUIRED_EVIDENCE:${fixtureAsset.id}`] : [],
    outdated: false, outdated_reasons: [],
    usage: { currency: 'DEMO_CREDIT', limit_micros: 8000000, settled_micros: 2000000, reserved_micros: 0,
      unknown_micros: 0, calls: 2, call_limit: 8, remaining_micros: 6000000 },
    activity: { tool_calls: 6, active_millis: 150, held_millis: 0, unknown_millis: 0 }, limits: fixtureCapabilities.defaults,
    actions: [{
      id: fixtureActionId, input_id: 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', sequence: 6, kind: 'TOOL', name: 'propose_slots',
      state: 'COMPLETED', summary: '只读候选时间已持久保存，尚未预约。', problem: null, reservation_id: null,
      elapsed_millis: 25, started_at: fixtureApplication.updated_at,
    }],
    can_retry: state === 'CANCELLED', can_resume: state === 'WAITING_INPUT', ...patch,
  })
}
export function fixtureHistory(run: Analysis): AnalysisHistoryItem[] {
  const id = 'ffffffff-ffff-4fff-8fff-ffffffffffff'
  return [{
    id, sequence: 1, input: run.input, job: run.job, outdated: run.outdated, outdated_reasons: run.outdated_reasons,
    outcome: run.report ? {
      run_id: run.id, execution_id: id, input_id: run.input.id, final_action_id: fixtureActionId,
      model_version: run.model_version, simulated: run.simulated, kind: 'REPORT', report: run.report, missing_information: [],
    } : null,
  }]
}
export const fixtureProposals = {
  candidates: [{
    starts_at: '2026-12-04T02:00:00Z', ends_at: '2026-12-04T02:30:00Z', time_zone: 'Asia/Shanghai', calendar_revision: 4, formal: false,
  }],
  status: 'CANDIDATES_ONLY', formal: false,
}
