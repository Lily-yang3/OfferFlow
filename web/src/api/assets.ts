import { z } from 'zod'
import type { components } from './schema'
import { json, owned, query } from './client'

type Schemas = components['schemas']
export type Asset = Schemas['Asset']
export type AssetKind = Schemas['AssetKind']
export type AssetPage = Schemas['AssetPage']
export type InitializeAsset = Schemas['InitializeAsset']
export type PlanDeletionImpact = Schemas['PlanDeletionImpact']
export const deletionDomains = ['plans', 'learning_tasks', 'calendar', 'reminders', 'notifications'] as const
const uuid = z.uuid()
const time = z.iso.datetime({ offset: true })
const count = z.int().nonnegative()
const jobState = z.enum(['QUEUED', 'RUNNING', 'RETRY_WAIT', 'COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED'])
const failure = z.enum(['TRANSIENT_FAILURE', 'PERMANENT_FAILURE', 'INVALID_RESULT', 'UNSUPPORTED_STEP', 'LEASE_EXPIRED']).nullable()
export const processingJobSchema = z.object({
  id: uuid, operation: z.string(), processor_version: z.string(), state: jobState, version: count,
  input_snapshot_id: uuid, input_revision: z.int().positive(), input_available: z.boolean(), created_at: time, updated_at: time,
  steps: z.array(z.object({
    id: uuid, name: z.string(), state: z.enum(['BLOCKED', 'QUEUED', 'RUNNING', 'RETRY_WAIT', 'COMPLETED', 'FAILED', 'CANCELLED', 'EXPIRED']),
    attempt: count, max_attempts: z.int().positive(), result_id: uuid.nullable(), last_error: failure, next_attempt_at: time.nullable(),
  })),
  dispatches: z.array(z.object({
    id: uuid, step_id: uuid, attempt: z.int().positive(), state: z.enum(['PENDING', 'PUBLISHING', 'PUBLISHED', 'FAILED']),
    publish_attempts: count, publish_limit: z.int().positive(),
    last_error: z.enum(['UNKNOWN', 'NACKED', 'UNROUTABLE', 'LEASE_EXPIRED']).nullable(), available_at: time.nullable(),
  })),
}) satisfies z.ZodType<Schemas['ProcessingJob']>
const asset = z.object({
  id: uuid, application_id: uuid, interview_id: uuid, file_name: z.string(), declared_content_type: z.string().nullable(),
  kind: z.enum(['AUDIO', 'IMAGE', 'PDF']), bytes: z.int().positive(), version: count,
  state: z.enum(['WAITING_UPLOAD', 'UPLOADING', 'UPLOAD_FAILED', 'UPLOAD_EXPIRED', 'WAITING_CONFIRMATION', 'QUEUED',
    'VERIFYING', 'RETRY_WAIT', 'READY', 'REJECTED', 'FAILED', 'DELETING', 'DELETE_FAILED', 'DELETED']),
  created_at: time, updated_at: time, upload_expires_at: time, delete_requested_at: time.nullable(),
  upload_failure: z.enum(['READ_FAILED', 'LENGTH_MISMATCH', 'REMOTE_UNKNOWN', 'REMOTE_REJECTED']).nullable(),
  problem: z.enum(['TYPE_MISMATCH', 'CORRUPT_MEDIA', 'LIMIT_EXCEEDED', 'ENCRYPTED_PDF', 'FILE_CHANGED',
    'DISPATCH_FAILED', 'EXECUTION_FAILED', 'INPUT_UNAVAILABLE']).nullable(),
  media: z.object({
    format: z.enum(['MP3', 'M4A', 'WAV', 'PNG', 'JPEG', 'PDF']), sha256: z.string().regex(/^[0-9a-f]{64}$/),
    bytes: z.int().positive(), duration_millis: z.int().positive().nullable(), width: z.int().positive().nullable(),
    height: z.int().positive().nullable(), pages: z.int().positive().nullable(),
  }).nullable(),
  verification: processingJobSchema.nullable(), cleanup: processingJobSchema.nullable(), can_confirm: z.boolean(), can_retry: z.boolean(), can_download: z.boolean(), can_recover_upload: z.boolean(),
  deletion: z.object({ original_erased: z.boolean(), derived_purged: z.boolean(), derived_purged_at: time.nullable() }).nullable(),
}).refine(value =>
  Boolean(value.delete_requested_at) === Boolean(value.deletion)
  && (!value.deletion || value.deletion.derived_purged === Boolean(value.deletion.derived_purged_at))
  && (value.state !== 'DELETED' || Boolean(value.deletion?.original_erased && value.deletion.derived_purged)),
  '素材清理状态不一致，请刷新后重试。',
) satisfies z.ZodType<Asset>
const page = z.object({ items: z.array(asset), next_cursor: z.string().nullable() }) satisfies z.ZodType<Schemas['AssetPage']>
const impact = z.object({
  plans: count, tasks: count, events: count, edited_tasks_retained: count, edited_events_retained: count,
  edited_notifications_retained: count, completion_facts_retained: count, tombstoned: z.boolean(),
  plan_bodies_purged: z.boolean(), affected_data_domains: z.array(z.enum(deletionDomains)), retention_policy: z.string(),
}) satisfies z.ZodType<PlanDeletionImpact>

function command(owner: string, id: string, action: 'complete' | 'retry' | 'delete', version: number, key: string) {
  const init = json('POST', { version })
  const headers = new Headers(init.headers)
  headers.set('Idempotency-Key', key)
  return owned(owner, `/assets/${id}/${action}`, asset, { ...init, headers })
}

export const assetsApi = {
  list: (owner: string, application: string, interview: string, cursor: string, signal?: AbortSignal) =>
    owned(owner, `/assets${query({ application, interview, cursor })}`, page, { signal }),
  get: (owner: string, id: string, signal?: AbortSignal) => owned(owner, `/assets/${id}`, asset, { signal }),
  planImpact: (owner: string, id: string, signal?: AbortSignal) => owned(owner, `/assets/${id}/plan-impact`, impact, { signal }),
  initialize(owner: string, input: InitializeAsset, key: string) {
    const init = json('POST', input)
    const headers = new Headers(init.headers)
    headers.set('Idempotency-Key', key)
    return owned(owner, '/assets', asset, { ...init, headers })
  },
  upload: (owner: string, id: string, version: number, file: File) =>
    owned(owner, `/assets/${id}/content?version=${version}`, asset,
      { method: 'PUT', headers: { 'Content-Type': 'application/octet-stream' }, body: file }, { timeoutMs: 180_000 }),
  recover: (owner: string, id: string, version: number) =>
    owned(owner, `/assets/${id}/recover-upload`, asset, json('POST', { version }), { timeoutMs: 180_000 }),
  command,
  original: (owner: string, id: string, signal?: AbortSignal) =>
    owned(owner, `/assets/${id}/original`, z.instanceof(Blob), { signal }, { timeoutMs: 180_000, binary: true }),
}
