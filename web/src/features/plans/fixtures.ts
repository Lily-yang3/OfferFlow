import type { Plan, PlanConfirmation, PlanSubmission } from '../../api/plans'
import { fixtureActionId, fixtureBase, fixtureEvidence, fixtureInput, fixtureRun, fixtureRunId } from '../analyses/fixtures'

export const planId = '12121212-1212-4212-8212-121212121212'
export const itemId = '13131313-1313-4313-8313-131313131313'
export const confirmationId = '14141414-1414-4414-8414-141414141414'
export const submissionId = '15151515-1515-4515-8515-151515151515'
export const taskId = '16161616-1616-4616-8616-161616161616'
export const eventId = '17171717-1717-4717-8717-171717171717'
export const reminderId = '18181818-1818-4818-8818-181818181818'
export const plansBase = `${fixtureBase}/${fixtureRunId}/plans`
export const calendarSettings = { revision: 4, time_zone: 'Asia/Shanghai', time_zone_confirmed: true }

export function fixturePlan(patch: Partial<Plan> = {}): Plan {
  const analysis = fixtureRun()
  return structuredClone({
    id: planId, analysis_id: analysis.id, proposal_action_id: fixtureActionId, revision: 0, state: 'DRAFT',
    binding: { plan_revision: 0, input_id: analysis.input.id, input_sha256: analysis.input.content_sha256,
      sources_sha256: 'e'.repeat(64), calendar_revision: 4, actions_sha256: 'f'.repeat(64) },
    items: [{ id: itemId, title: '合成准备计划：事务边界练习', notes: '人工核对所引版本后再练习。', reason: '模拟建议，不是掌握证明。',
      recommendation_index: 0, duration_minutes: 30, deadline_at: fixtureInput.calendar_to,
      slot: { starts_at: '2026-12-04T10:00:00+08:00', ends_at: '2026-12-04T10:30:00+08:00', time_zone: 'Asia/Shanghai' }, reminder_minutes: [60] }],
    assessments: [{ item_id: itemId, sources: [{ evidence_id: fixtureEvidence.items[0].id, revision_id: fixtureEvidence.revision.id }], issues: [] }],
    assumptions: ['合成确定性模拟；空日历不代表全天可用。'], simulated: true, outdated_reasons: [], can_confirm: true,
    created_at: '2026-12-03T08:00:00Z', updated_at: '2026-12-03T08:00:00Z', ...patch,
  })
}
export function fixtureConfirmation(plan = fixturePlan(), patch: Partial<PlanConfirmation> = {}): PlanConfirmation {
  return structuredClone({ id: confirmationId, plan_id: plan.id, binding: plan.binding, state: 'ACTIVE',
    expires_at: new Date(Date.now() + 600_000).toISOString(), ...patch })
}
export function fixtureSubmission(patch: Partial<PlanSubmission> = {}): PlanSubmission {
  return structuredClone({ id: submissionId, plan_id: planId, confirmation_id: confirmationId, state: 'PROCESSING',
    result: null, problem: null, result_url: `/api/plan-submissions/${submissionId}`, ...patch })
}
export function completedSubmission() {
  return fixtureSubmission({ state: 'COMPLETED', result: { resources: [{
    item_id: itemId, task_id: taskId, event_id: eventId, reminder_ids: [reminderId],
  }], calendar_revision: 5 } })
}
