import { z } from 'zod'
import type { components } from './schema'
import { json, owned, query } from './client'

type Schemas = components['schemas']
export type Plan = Schemas['Plan']
export type PlanItem = Schemas['PlanItem']
export type PlanPage = Schemas['PlanPage']
export type PlanBinding = Schemas['PlanBinding']
export type CreatePlan = Schemas['CreatePlan']
export type EditPlan = Schemas['EditPlan']
export type PlanConfirmation = Schemas['PlanConfirmation']
export type PlanSubmission = Schemas['PlanSubmission']
export type SubmitPlan = Schemas['SubmitPlan']

const uuid = z.uuid()
const count = z.int().nonnegative()
const time = z.iso.datetime({ offset: true })
const digest = z.string().regex(/^[a-f0-9]{64}$/)
const binding = z.object({
  plan_revision: count, input_id: uuid, input_sha256: digest, sources_sha256: digest,
  calendar_revision: count, actions_sha256: digest,
}) satisfies z.ZodType<PlanBinding>
export const planBindingSchema = binding
export const planItemSchema = z.object({
  id: uuid, title: z.string().min(1, '请输入任务名称。').max(160), notes: z.string().max(2000).nullable().optional(),
  reason: z.string().min(1, '请输入采用这项任务的理由。').max(2000),
  recommendation_index: count.nullable().optional(), duration_minutes: z.int(),
  deadline_at: time.nullable().optional(),
  slot: z.object({ starts_at: time, ends_at: time, time_zone: z.string().min(1).max(64) }).nullable().optional(),
  reminder_minutes: z.array(z.int()).max(2),
}) satisfies z.ZodType<PlanItem>
const plan = z.object({
  id: uuid, analysis_id: uuid, proposal_action_id: uuid, revision: count,
  state: z.enum(['DRAFT', 'REJECTED', 'SUBMITTED', 'SOURCE_UNAVAILABLE']), binding,
  items: z.array(planItemSchema).min(1).max(10),
  assessments: z.array(z.object({
    item_id: uuid, sources: z.array(z.object({ evidence_id: uuid, revision_id: uuid })),
    issues: z.array(z.object({ item_id: uuid, code: z.string(), message: z.string() })),
  })),
  assumptions: z.array(z.string()), simulated: z.literal(true), outdated_reasons: z.array(z.string()),
  can_confirm: z.boolean(), created_at: time, updated_at: time,
}).refine(value => value.revision === value.binding.plan_revision
  && value.assessments.length === value.items.length
  && value.assessments.every((assessment, index) => assessment.item_id === value.items[index].id
    && assessment.issues.every(issue => issue.item_id === assessment.item_id))
  && (!value.can_confirm || (value.state === 'DRAFT' && !value.outdated_reasons.length
    && value.assessments.every(assessment => !assessment.issues.length)))) satisfies z.ZodType<Plan>
const confirmation = z.object({
  id: uuid, plan_id: uuid, binding, state: z.enum(['ACTIVE', 'EXPIRED', 'CONSUMED', 'INVALIDATED']), expires_at: time,
}) satisfies z.ZodType<PlanConfirmation>
const submission = z.object({
  id: uuid, plan_id: uuid, confirmation_id: uuid, state: z.enum(['PROCESSING', 'COMPLETED', 'FAILED']),
  result: z.object({
    resources: z.array(z.object({ item_id: uuid, task_id: uuid, event_id: uuid, reminder_ids: z.array(uuid).max(2) })).min(1).max(10),
    calendar_revision: count,
  }).nullable(),
  problem: z.string().nullable(), result_url: z.string(),
}).refine(value => value.result_url === `/api/plan-submissions/${value.id}`
  && (value.state === 'COMPLETED') === (value.result !== null)
  && (value.state === 'FAILED' ? Boolean(value.problem) : value.problem === null)
  && (!value.result || (['item_id', 'task_id', 'event_id'] as const).every(field => {
    return new Set(value.result?.resources.map(item => item[field])).size === value.result?.resources.length
  }))) satisfies z.ZodType<PlanSubmission>

export function sameBinding(left: PlanBinding, right: PlanBinding) {
  return left.plan_revision === right.plan_revision && left.input_id === right.input_id
    && left.input_sha256 === right.input_sha256 && left.sources_sha256 === right.sources_sha256
    && left.calendar_revision === right.calendar_revision && left.actions_sha256 === right.actions_sha256
}
function command(body: unknown, key?: string, signal?: AbortSignal, method = 'POST') {
  const init = json(method, body)
  const headers = new Headers(init.headers)
  if (key) headers.set('Idempotency-Key', key)
  return { ...init, headers, signal }
}
const scopedPlan = (analysis: string, id?: string) =>
  plan.refine(value => value.analysis_id === analysis && (!id || value.id === id))

export const plansApi = {
  list: (owner: string, analysis: string, cursor: string, signal?: AbortSignal) =>
    owned(owner, `/analyses/${analysis}/plans${query({ cursor, limit: '10' })}`,
      z.object({ items: z.array(scopedPlan(analysis)), next_cursor: z.string().nullable() }), { signal }),
  get: (owner: string, analysis: string, id: string, signal?: AbortSignal) =>
    owned(owner, `/plans/${id}`, scopedPlan(analysis, id), { signal }),
  create: (owner: string, input: CreatePlan, key: string, signal?: AbortSignal) =>
    owned(owner, '/plans', scopedPlan(input.analysis_id).refine(value =>
      value.proposal_action_id === input.proposal_action_id && value.binding.input_id === input.input_id), command(input, key, signal)),
  edit: (owner: string, analysis: string, id: string, input: EditPlan, signal?: AbortSignal) =>
    owned(owner, `/plans/${id}`, scopedPlan(analysis, id), command(input, undefined, signal, 'PUT')),
  reject: (owner: string, analysis: string, id: string, revision: number, signal?: AbortSignal) =>
    owned(owner, `/plans/${id}/reject`, scopedPlan(analysis, id), command({ revision }, undefined, signal)),
  confirm: (owner: string, id: string, input: { binding: PlanBinding }, key: string, signal?: AbortSignal) =>
    owned(owner, `/plans/${id}/confirmations`, confirmation.refine(value =>
      value.plan_id === id && sameBinding(value.binding, input.binding)), command(input, key, signal)),
  confirmation: (owner: string, id: string, confirmationId: string, signal?: AbortSignal) =>
    owned(owner, `/plans/${id}/confirmations/${confirmationId}`, confirmation.refine(value =>
      value.id === confirmationId && value.plan_id === id), { signal }),
  submit: (owner: string, id: string, input: SubmitPlan, key: string, signal?: AbortSignal) =>
    owned(owner, `/plans/${id}/submissions`, submission.refine(value =>
      value.plan_id === id && value.confirmation_id === input.confirmation_id), command(input, key, signal)),
  submission: (owner: string, planId: string, id: string, confirmationId: string, signal?: AbortSignal) =>
    owned(owner, `/plan-submissions/${id}`, submission.refine(value =>
      value.id === id && value.plan_id === planId && value.confirmation_id === confirmationId), { signal }),
}
