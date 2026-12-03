import { z } from 'zod'
import type { components } from './schema'
import { invalidateBackendHealth } from './health'

type Schemas = components['schemas']
export type User = Schemas['User']
export type Application = Schemas['Application']
export type ApplicationPage = Schemas['ApplicationPage']
export type Interview = Schemas['Interview']
export type Material = Schemas['Material']
export type Stage = Schemas['Stage']
export type CreateApplication = Schemas['CreateApplication']

export const stages: { value: Stage; label: string }[] = [
  { value: 'SAVED', label: '待投递' },
  { value: 'SUBMITTED', label: '已投递' },
  { value: 'INTERVIEWING', label: '面试中' },
  { value: 'OFFER', label: '已获 Offer' },
  { value: 'REJECTED', label: '未通过' },
  { value: 'WITHDRAWN', label: '已撤回' },
]
export const interviewStatuses: { value: Schemas['InterviewStatus']; label: string }[] = [
  { value: 'PLANNED', label: '待面试' },
  { value: 'COMPLETED', label: '已完成' },
  { value: 'CANCELLED', label: '已取消' },
]
export const stageSchema = z.enum(['SAVED', 'SUBMITTED', 'INTERVIEWING', 'OFFER', 'REJECTED', 'WITHDRAWN'])
export const interviewStatusSchema = z.enum(['PLANNED', 'COMPLETED', 'CANCELLED'])
const uuid = z.uuid()
const timestamp = z.iso.datetime({ offset: true })
const version = z.int().nonnegative()

const userSchema = z.object({
  id: uuid, username: z.string(), display_name: z.string(), time_zone: z.string(),
}) satisfies z.ZodType<User>
const applicationSchema = z.object({
  id: uuid, company_name: z.string(), job_title: z.string(), source: z.string().nullable(),
  notes: z.string().nullable(), stage: stageSchema, version, material_revision: z.int().positive(),
  created_at: timestamp, updated_at: timestamp,
  follow_up_date: z.iso.date().nullable(),
}) satisfies z.ZodType<Application>
const materialSchema = z.object({
  revision: z.int().positive(), jd_snapshot_id: uuid, resume_version_id: uuid,
  jd_content: z.string(), resume_content: z.string(), created_at: timestamp,
}) satisfies z.ZodType<Material>
export const interviewSchema = z.object({
  id: uuid, round_name: z.string(), status: interviewStatusSchema,
  notes: z.string().nullable(), version, created_at: timestamp, updated_at: timestamp,
  calendar_event_id: uuid.nullable(), scheduled_start: timestamp.nullable(), scheduled_end: timestamp.nullable(),
  scheduled_time_zone: z.string().nullable(),
}) satisfies z.ZodType<Interview>
const applicationPageSchema = z.object({
  items: z.array(applicationSchema), next_cursor: z.string().nullable(),
}) satisfies z.ZodType<ApplicationPage>
const materialPageSchema = z.object({
  items: z.array(materialSchema), next_before: z.int().positive().nullable(),
}) satisfies z.ZodType<Schemas['MaterialPage']>
const interviewPageSchema = z.object({
  items: z.array(interviewSchema), next_cursor: z.string().nullable(),
}) satisfies z.ZodType<Schemas['InterviewPage']>
const historyPageSchema = z.object({
  items: z.array(z.object({
    application_version: version, from_stage: stageSchema.nullable(), to_stage: stageSchema, changed_at: timestamp,
  })),
  next_before: z.int().nonnegative().nullable(),
}) satisfies z.ZodType<Schemas['HistoryPage']>
const csrfSchema = z.object({ header_name: z.literal('X-CSRF-TOKEN'), token: z.string().min(1) })
const createdSchema = z.object({ id: uuid }) satisfies z.ZodType<Schemas['Created']>
const errorSchema = z.object({
  code: z.string(), message: z.string(), request_id: uuid,
  retryable: z.boolean(), details: z.record(z.string(), z.string()),
}) satisfies z.ZodType<Schemas['ApiError']>

export class ApiError extends Error {
  constructor(
    readonly status: number,
    readonly code: string,
    message: string,
    readonly requestId?: string,
    readonly details: Record<string, string> = {},
  ) { super(message) }
}

let sessionRequests = new AbortController()

export function resetSessionRequests() {
  sessionRequests.abort()
  sessionRequests = new AbortController()
}

type TransferOptions = { timeoutMs?: number; binary?: boolean }

async function request<T>(path: string, schema: z.ZodType<T>, init: RequestInit = {}, options: TransferOptions = {}): Promise<T> {
  const signals = [sessionRequests.signal, AbortSignal.timeout(options.timeoutMs ?? 10_000)]
  if (init.signal) signals.push(init.signal)
  const signal = AbortSignal.any(signals)
  const headers = new Headers(init.headers)
  headers.set('Accept', options.binary ? 'application/octet-stream' : 'application/json')
  const method = init.method ?? 'GET'

  try {
    if (method !== 'GET') {
      const csrf = await request('/auth/csrf', csrfSchema, { signal })
      headers.set(csrf.header_name, csrf.token)
    }
    // A logout/login must not let an older draft continue under the next user's cookie.
    signal.throwIfAborted()
    const response = await fetch(`/api${path}`, {
      ...init, headers, signal, credentials: 'same-origin', cache: 'no-store',
    })
    if (response.status >= 500) invalidateBackendHealth()
    let payload: unknown
    try {
      payload = response.status === 204 ? undefined
        : response.ok && options.binary ? await response.blob() : await response.json()
    } catch (error) {
      signal.throwIfAborted()
      if (error instanceof SyntaxError) {
        if (response.status >= 500) {
          throw new ApiError(response.status, 'DEPENDENCY_UNAVAILABLE', '服务暂时不可用，请检查本地服务状态后重试。')
        }
        throw new ApiError(response.status, 'INVALID_RESPONSE', '服务返回了无法识别的内容，请重试。')
      }
      throw error
    }
    signal.throwIfAborted()
    if (!response.ok) {
      const result = errorSchema.safeParse(payload)
      if (!result.success) throw new ApiError(response.status, 'INVALID_RESPONSE', '请求失败，服务未返回有效的错误信息。')
      throw new ApiError(response.status, result.data.code, result.data.message, result.data.request_id, result.data.details)
    }
    const result = schema.safeParse(payload)
    if (!result.success) throw new ApiError(response.status, 'INVALID_RESPONSE', '响应格式不符合接口约定，请重试。')
    return result.data
  } catch (error) {
    if (error instanceof TypeError || (error instanceof DOMException && error.name === 'TimeoutError')) {
      invalidateBackendHealth()
      throw new ApiError(0, 'NETWORK_ERROR', '网络连接失败或超时。提交可能已保存，请保留输入，重试或刷新确认。')
    }
    throw error
  }
}

export function json(method: string, data: unknown): RequestInit {
  return { method, headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(data) }
}

export function owned<T>(owner: string, path: string, schema: z.ZodType<T>, init: RequestInit = {}, options: TransferOptions = {}) {
  const headers = new Headers(init.headers)
  headers.set('X-Expected-User', owner)
  return request(path, schema, { ...init, headers }, options)
}

export async function ownedStream(owner: string, path: string, signal: AbortSignal) {
  const connecting = new AbortController()
  const timeout = window.setTimeout(() => connecting.abort(new DOMException('Stream connection timed out.', 'TimeoutError')), 10_000)
  const combined = AbortSignal.any([sessionRequests.signal, signal, connecting.signal])
  try {
    combined.throwIfAborted()
    const response = await fetch(`/api${path}`, {
      headers: { Accept: 'text/event-stream, application/json', 'X-Expected-User': owner },
      signal: combined, credentials: 'same-origin', cache: 'no-store',
    })
    if (response.status >= 500) invalidateBackendHealth()
    if (!response.ok) {
      let payload: unknown
      try { payload = await response.json() }
      catch (error) {
        combined.throwIfAborted()
        if (!(error instanceof SyntaxError)) throw error
        if (response.status >= 500) throw new ApiError(response.status, 'DEPENDENCY_UNAVAILABLE', '实时连接服务暂时不可用，请稍后重连。')
        throw new ApiError(response.status, 'INVALID_RESPONSE', '实时连接未返回有效的错误信息。')
      }
      const result = errorSchema.safeParse(payload)
      if (!result.success) throw new ApiError(response.status, 'INVALID_RESPONSE', '实时连接未返回有效的错误信息。')
      throw new ApiError(response.status, result.data.code, result.data.message, result.data.request_id, result.data.details)
    }
    if (!response.headers.get('Content-Type')?.toLowerCase().startsWith('text/event-stream') || !response.body) {
      throw new ApiError(response.status, 'INVALID_RESPONSE', '服务未返回有效事件流；请刷新运行快照。')
    }
    window.clearTimeout(timeout)
    combined.throwIfAborted()
    return { body: response.body, signal: combined }
  } catch (error) {
    if (error instanceof TypeError || (error instanceof DOMException && error.name === 'TimeoutError')) {
      invalidateBackendHealth()
      throw new ApiError(0, 'NETWORK_ERROR', '实时连接失败或超时；没有重新创建或重试业务任务。')
    }
    throw error
  } finally { window.clearTimeout(timeout) }
}

export function query(values: Record<string, string | undefined>) {
  const result = new URLSearchParams()
  for (const [key, value] of Object.entries(values)) if (value !== undefined && value !== '') result.set(key, value)
  return result.size ? `?${result}` : ''
}

export function createOwned(owner: string, path: string, input: unknown, key: string) {
  const init = json('POST', input)
  const headers = new Headers(init.headers)
  headers.set('Idempotency-Key', key)
  return owned(owner, path, createdSchema, { ...init, headers })
}

export const api = {
  async me(signal?: AbortSignal): Promise<User | null> {
    try { return await request('/auth/me', userSchema, { signal }) }
    catch (error) {
      if (error instanceof ApiError && error.status === 401) return null
      throw error
    }
  },
  login(username: string, password: string) {
    return request('/auth/login', userSchema, {
      method: 'POST', body: new URLSearchParams({ username, password }),
    })
  },
  logout: (owner: string) => owned(owner, '/auth/logout', z.undefined(), { method: 'POST' }),
  applications(owner: string, q: string, stage: Stage | '', cursor: string, signal?: AbortSignal, followUpBy?: string) {
    return owned(owner, `/applications${query({ q, stage, cursor, follow_up_by: followUpBy })}`, applicationPageSchema, { signal })
  },
  createApplication(owner: string, input: CreateApplication, key: string) {
    return createOwned(owner, '/applications', input, key)
  },
  application: (owner: string, id: string, signal?: AbortSignal) => owned(owner, `/applications/${id}`, applicationSchema, { signal }),
  changeStage: (owner: string, id: string, input: Schemas['ChangeStage']) =>
    owned(owner, `/applications/${id}`, applicationSchema, json('PATCH', input)),
  editApplication: (owner: string, id: string, input: Schemas['EditApplication']) =>
    owned(owner, `/applications/${id}`, applicationSchema, json('PUT', input)),
  materials: (owner: string, id: string, before: number | undefined, signal?: AbortSignal) =>
    owned(owner, `/applications/${id}/materials${query({ before: before?.toString() })}`, materialPageSchema, { signal }),
  addMaterials: (owner: string, id: string, input: Schemas['AddMaterials']) =>
    owned(owner, `/applications/${id}/materials`, applicationSchema, json('POST', input)),
  history: (owner: string, id: string, before: number | undefined, signal?: AbortSignal) =>
    owned(owner, `/applications/${id}/history${query({ before: before?.toString() })}`, historyPageSchema, { signal }),
  interviews: (owner: string, id: string, cursor: string, signal?: AbortSignal) =>
    owned(owner, `/applications/${id}/interviews${query({ cursor })}`, interviewPageSchema, { signal }),
  interview: (owner: string, id: string, interview: string, signal?: AbortSignal) =>
    owned(owner, `/applications/${id}/interviews/${interview}`, interviewSchema, { signal }),
  addInterview: (owner: string, id: string, input: Schemas['InterviewInput']) =>
    owned(owner, `/applications/${id}/interviews`, createdSchema, json('POST', input)),
  editInterview: (owner: string, id: string, interview: string, input: Schemas['InterviewInput']) =>
    owned(owner, `/applications/${id}/interviews/${interview}`, interviewSchema, json('PATCH', input)),
}
