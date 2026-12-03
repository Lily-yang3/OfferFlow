import { useState } from 'react'
import { z } from 'zod'
import { planBindingSchema, sameBinding } from '../../api/plans'
import type { PlanSubmission, SubmitPlan } from '../../api/plans'
import { submissionStoragePrefix } from './state'
import type { PlanGuard, PlanScope } from './state'

const uuid = z.uuid()
const recoverySchema = z.object({
  version: z.literal(1),
  scope: z.object({ owner: uuid, application: uuid, interview: uuid, analysis: uuid }).strict(),
  plan_id: uuid, idempotency_key: uuid,
  request: z.object({ confirmation_id: uuid, binding: planBindingSchema.strict() }).strict(),
  submission_id: uuid.nullable(),
}).strict()
type Recovery = z.infer<typeof recoverySchema>
const storageKey = (scope: PlanScope, plan: string) =>
  `${submissionStoragePrefix(scope.owner)}${scope.application}:${scope.interview}:${scope.analysis}:${plan}`
const sameRequest = (left: SubmitPlan, right: SubmitPlan) =>
  left.confirmation_id === right.confirmation_id && sameBinding(left.binding, right.binding)
const storageFailure = (error: unknown) =>
  error instanceof DOMException && ['SecurityError', 'QuotaExceededError'].includes(error.name)

function read(scope: PlanScope, plan: string): Recovery | null {
  let text: string | null
  try { text = window.sessionStorage.getItem(storageKey(scope, plan)) } catch (error) {
    if (!storageFailure(error)) throw error
    throw new Error('无法读取本页的原提交操作，已阻止新的正式提交。请允许当前标签页会话存储后重新打开计划。')
  }
  if (text === null) return null
  const invalid = () => new Error('保存的原提交操作无法校验，未恢复或重发，也不会替换它另建提交。请保留原结果地址核对。')
  if (text.length > 2048) throw invalid()
  let value: unknown
  try { value = JSON.parse(text) } catch (error) {
    if (!(error instanceof SyntaxError)) throw error
    throw invalid()
  }
  const parsed = recoverySchema.safeParse(value)
  if (!parsed.success) throw invalid()
  const record = parsed.data
  if (record.plan_id !== plan || (Object.keys(scope) as (keyof PlanScope)[]).some(key => record.scope[key] !== scope[key])) {
    throw new Error('保存的原提交操作与当前账号或计划上下文不匹配，未恢复或重发。')
  }
  return record
}

function write(record: Recovery, phase: 'request' | 'receipt') {
  try { window.sessionStorage.setItem(storageKey(record.scope, record.plan_id), JSON.stringify(record)) } catch (error) {
    if (!storageFailure(error)) throw error
    throw new Error(phase === 'request'
      ? '无法保存原提交操作，未发起正式提交。请允许当前标签页会话存储后重试。'
      : '已收到服务器回执，但无法保存结果编号。原提交操作未被改换；请重发原意图核对，不要另建提交。')
  }
}

export function useSubmissionRecovery(scope: PlanScope, plan: string, guard: PlanGuard) {
  const [stored, setStored] = useState<{ record: Recovery | null; error: Error | null }>(() => {
    try { return { record: read(scope, plan), error: null } } catch (error) {
      if (!(error instanceof Error)) throw error
      return { record: null, error }
    }
  })
  const assertActive = () => {
    if (!guard.active()) throw new DOMException('Plan context was removed.', 'AbortError')
    if (stored.error) throw stored.error
  }
  return {
    ...stored,
    remember: (request: SubmitPlan, key: string) => {
      assertActive()
      const previous = read(scope, plan)
      if (stored.record && !previous) throw new Error('原提交恢复记录已清除，未重新建立或发送。请重新核对来源。')
      if (previous && (previous.idempotency_key !== key || !sameRequest(previous.request, request))) {
        throw new Error('这份计划已有原提交操作；不能改换确认、绑定或编号。')
      }
      const record = previous ?? recoverySchema.parse({
        version: 1, scope, plan_id: plan, idempotency_key: key, request, submission_id: null,
      })
      write(record, 'request')
      setStored({ record, error: null })
    },
    received: (value: PlanSubmission) => {
      assertActive()
      const previous = read(scope, plan)
      if (!previous) throw new Error('原提交恢复记录已清除，未用迟到回执重新建立。')
      if (value.plan_id !== plan || value.confirmation_id !== previous.request.confirmation_id
        || (previous.submission_id !== null && previous.submission_id !== value.id)) {
        throw new Error('回执与保存的原提交操作不一致，未替换原结果编号。')
      }
      const record = { ...previous, submission_id: value.id }
      write(record, 'receipt')
      setStored({ record, error: null })
    },
    discardFailed: (value: PlanSubmission) => {
      try {
        assertActive()
        const previous = read(scope, plan)
        if (!previous || value.state !== 'FAILED' || value.plan_id !== plan
          || value.confirmation_id !== previous.request.confirmation_id || value.id !== previous.submission_id) {
          throw new Error('未核对到这次原提交的确定失败结果，不能丢弃它开始新审核。')
        }
        window.sessionStorage.removeItem(storageKey(scope, plan))
        setStored({ record: null, error: null })
        return true
      } catch (error) {
        if (!(error instanceof Error)) throw error
        setStored({ record: stored.record, error: storageFailure(error)
          ? new Error('无法清除已核对失败的原提交操作，未开始新审核。请允许当前标签页会话存储后重新打开计划。') : error })
        return false
      }
    },
  }
}
