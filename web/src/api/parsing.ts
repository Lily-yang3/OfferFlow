import { z } from 'zod'
import { capabilityPolicyMatches, dmxCapabilitySchema, localAsrCapabilitySchema, providerConsentSchema } from './providers'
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
const version = z.enum(['demo-v1', 'openai-file-v1', 'dmxapi-audio-v1', 'apple-speech-v1'])
const scenario = z.enum(['SUCCESS', 'RATE_LIMIT_ONCE', 'TIMEOUT_UNKNOWN', 'INVALID_RESPONSE'])
const result = z.object({
  parse_id: uuid, asset_id: uuid, source_sha256: digest, processor_version: version, simulated: z.boolean(), reservation_id: uuid,
  segments: z.array(z.object({
    id: z.string().regex(/^s[1-9][0-9]*$/), start_millis: count.max(3_600_000).nullable(),
    end_millis: z.int().min(1).max(3_600_000).nullable(), page: z.int().min(1).max(100).nullable(),
    text: z.string().max(1000), unrecognized: z.boolean(),
  })).min(1).max(100),
  local_recognition: z.object({
    engine: z.literal('apple-speech-transcriber-on-device'), locale: z.literal('zh_CN'), os_version: z.string().min(1).max(100),
    executable_sha256: digest, output_sha256: digest, model_revision: z.null(), analysis_millis: count.max(25_000),
  }).optional(),
}).refine(value => value.processor_version === 'apple-speech-v1'
  ? !value.simulated && value.local_recognition !== undefined && value.segments.length <= 32
    && value.segments.reduce((length, part) => length + part.text.length, 0) <= 8000
    && value.segments.every(part => part.start_millis !== null && part.end_millis !== null
      && part.end_millis > part.start_millis && part.end_millis <= 60_000 && part.page === null)
  : value.local_recognition === undefined && (value.processor_version === 'demo-v1' ? value.simulated && value.segments.every(part => part.text.length <= 120)
  : value.segments.length <= 9 && value.segments.reduce((length, part) => length + part.text.length, 0) <= 8000
    && value.segments.every(part => part.start_millis === null && part.end_millis === null && part.page === null))) satisfies z.ZodType<Schemas['ParsingResult']>
const usage = z.object({
  currency: z.enum(['DEMO_CREDIT', 'USD', 'CNY', 'LOCAL_NO_FEE']), limit_micros: count, settled_micros: count, reserved_micros: count, unknown_micros: count,
  calls: count.max(6), call_limit: z.literal(6), remaining_micros: count,
}).refine(value => value.currency !== 'LOCAL_NO_FEE' || [value.limit_micros, value.settled_micros,
  value.reserved_micros, value.unknown_micros, value.remaining_micros].every(amount => amount === 0)) satisfies z.ZodType<Schemas['ParsingUsage']>
const parse = z.object({
  id: uuid, asset_id: uuid, root_id: uuid, previous_id: uuid.nullable(), source_version: count,
  source_sha256: digest, processor_version: version, simulated: z.boolean(), scenario, created_at: z.iso.datetime({ offset: true }),
  job: processingJobSchema,
  problem: z.enum(['RATE_LIMITED', 'TIMEOUT_UNKNOWN', 'INVALID_RESPONSE', 'MISSING_CHUNKS', 'BUDGET_EXCEEDED', 'PRICE_UNKNOWN',
    'SOURCE_UNAVAILABLE', 'DISPATCH_FAILED', 'EXECUTION_FAILED', 'INPUT_UNAVAILABLE',
    'PROVIDER_DISABLED', 'REFUSED', 'REJECTED', 'INPUT_TOO_LARGE', 'UNSUPPORTED_MEDIA', 'USAGE_UNAVAILABLE', 'CREDENTIAL_UNAVAILABLE']).nullable(),
  result: result.nullable(), usage, can_retry: z.boolean(),
}).refine(value => (value.processor_version === 'demo-v1' ? value.simulated && value.usage.currency === 'DEMO_CREDIT'
  : value.processor_version === 'apple-speech-v1' ? !value.simulated && value.usage.currency === 'LOCAL_NO_FEE'
    : value.usage.currency === (value.processor_version === 'dmxapi-audio-v1' ? 'CNY' : 'USD'))
  && (!value.result || (value.result.parse_id === value.id && value.result.asset_id === value.asset_id
  && value.result.source_sha256 === value.source_sha256 && value.result.processor_version === value.processor_version
  && value.result.simulated === value.simulated && value.job.state === 'COMPLETED' && value.job.input_available)),
{ message: '解析结果与任务或原件绑定不一致。' }) satisfies z.ZodType<MaterialParse>
const page = z.object({ items: z.array(parse), next_cursor: z.string().nullable() }) satisfies z.ZodType<Schemas['MaterialParsePage']>
const capabilities = z.object({
  demo_enabled: z.boolean(), real_provider_enabled: z.boolean(), processor_version: z.literal('demo-v1'),
  provider_mode: z.enum(['DISABLED', 'LOOPBACK', 'EXTERNAL']), real_processor_version: z.literal('openai-file-v1'),
  real_media: z.array(z.enum(['AUDIO', 'IMAGE', 'PDF'])), audio_timestamps_supported: z.literal(false),
  provider_policy: providerConsentSchema.nullable(), usage_reconciliation_required: z.boolean(),
  dmxapi: dmxCapabilitySchema.extend({ model_version: z.literal('dmxapi-audio-v1') }),
  local_asr: localAsrCapabilitySchema,
}).refine(capabilityPolicyMatches, { message: '协议能力与所显示的配置身份不一致。' }) satisfies z.ZodType<Schemas['ParsingCapabilities']>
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
