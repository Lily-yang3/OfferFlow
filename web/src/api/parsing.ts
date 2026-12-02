import { z } from 'zod'
import type { components } from './schema'
import { json, owned, query } from './client'
import { processingJobSchema } from './assets'

type Schemas = components['schemas']
export type MaterialParse = Schemas['MaterialParse']
export type ParsingScenario = Schemas['ParsingScenario']
export type CreateMaterialParse = Schemas['CreateMaterialParse']
const uuid = z.uuid()
const count = z.int().nonnegative()
const digest = z.string().regex(/^[0-9a-f]{64}$/)
const version = z.literal('demo-v1')
const scenario = z.enum(['SUCCESS', 'RATE_LIMIT_ONCE', 'TIMEOUT_UNKNOWN', 'INVALID_RESPONSE'])
const result = z.object({
  parse_id: uuid, asset_id: uuid, source_sha256: digest, processor_version: version, simulated: z.literal(true), reservation_id: uuid,
  segments: z.array(z.object({
    id: z.string().regex(/^s[1-9][0-9]*$/), start_millis: count.max(3_600_000).nullable(),
    end_millis: z.int().min(1).max(3_600_000).nullable(), page: z.int().min(1).max(100).nullable(),
    text: z.string().max(120), unrecognized: z.boolean(),
  })).min(1).max(100),
}) satisfies z.ZodType<Schemas['ParsingResult']>
const usage = z.object({
  currency: z.literal('DEMO_CREDIT'), limit_micros: count, settled_micros: count, reserved_micros: count, unknown_micros: count,
  calls: count.max(6), call_limit: z.literal(6), remaining_micros: count,
}) satisfies z.ZodType<Schemas['ParsingUsage']>
const parse = z.object({
  id: uuid, asset_id: uuid, root_id: uuid, previous_id: uuid.nullable(), source_version: count,
  source_sha256: digest, processor_version: version, simulated: z.literal(true), scenario, created_at: z.iso.datetime({ offset: true }),
  job: processingJobSchema,
  problem: z.enum(['RATE_LIMITED', 'TIMEOUT_UNKNOWN', 'INVALID_RESPONSE', 'MISSING_CHUNKS', 'BUDGET_EXCEEDED', 'PRICE_UNKNOWN',
    'SOURCE_UNAVAILABLE', 'DISPATCH_FAILED', 'EXECUTION_FAILED', 'INPUT_UNAVAILABLE']).nullable(),
  result: result.nullable(), usage, can_retry: z.boolean(),
}).refine(value => !value.result || (value.result.parse_id === value.id && value.result.asset_id === value.asset_id
  && value.result.source_sha256 === value.source_sha256 && value.job.state === 'COMPLETED' && value.job.input_available),
{ message: '解析结果与任务或原件绑定不一致。' }) satisfies z.ZodType<MaterialParse>
const page = z.object({ items: z.array(parse), next_cursor: z.string().nullable() }) satisfies z.ZodType<Schemas['MaterialParsePage']>
const capabilities = z.object({
  demo_enabled: z.boolean(), real_provider_enabled: z.literal(false), processor_version: version,
}) satisfies z.ZodType<Schemas['ParsingCapabilities']>
const post = (body: unknown, key: string) => {
  const init = json('POST', body)
  const headers = new Headers(init.headers)
  headers.set('Idempotency-Key', key)
  return { ...init, headers }
}

export const parsingApi = {
  capabilities: (owner: string, signal?: AbortSignal) => owned(owner, '/parsing/capabilities', capabilities, { signal }),
  list: (owner: string, asset: string, cursor: string, signal?: AbortSignal) =>
    owned(owner, `/assets/${asset}/parses${query({ cursor, limit: '5' })}`, page, { signal }),
  get: (owner: string, id: string, signal?: AbortSignal) => owned(owner, `/parses/${id}`, parse, { signal }),
  create: (owner: string, asset: string, input: CreateMaterialParse, key: string) =>
    owned(owner, `/assets/${asset}/parses`, parse, post(input, key)),
  retry: (owner: string, record: MaterialParse, key: string) =>
    owned(owner, `/parses/${record.id}/retry`, parse, post({ version: record.job.version }, key)),
  cancel: (owner: string, record: MaterialParse) =>
    owned(owner, `/jobs/${record.job.id}/cancel`, processingJobSchema, json('POST', { version: record.job.version })),
}
