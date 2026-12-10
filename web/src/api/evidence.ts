import { z } from 'zod'
import type { components } from './schema'
import { json, owned, query } from './client'

type Schemas = components['schemas']
export type EvidenceDocument = Schemas['EvidenceDocument']
export type EvidenceRevision = Schemas['EvidenceRevision']
export type EvidenceFragment = Schemas['EvidenceFragment']
export type ImportEvidence = Schemas['ImportEvidence']
export type EditEvidence = Schemas['EditEvidence']
const uuid = z.uuid()
const count = z.int().nonnegative()
const digest = z.string().regex(/^[0-9a-f]{64}$/)
const revision = z.object({
  id: uuid, version: count.min(1), parse_id: uuid, previous_id: uuid.nullable(), source_version: count,
  source_sha256: digest, processor_version: z.enum(['demo-v1', 'openai-file-v1', 'dmxapi-audio-v1', 'apple-speech-v1']), simulated: z.boolean(),
  checkpoint_sha256: digest, content_sha256: digest, change_kind: z.enum(['PARSE_IMPORT', 'MANUAL_EDIT']),
  reason: z.string().min(1).max(500), created_at: z.iso.datetime({ offset: true }), current: z.boolean(),
}).refine(value => value.processor_version === 'demo-v1' ? value.simulated
  : value.processor_version !== 'apple-speech-v1' || !value.simulated) satisfies z.ZodType<EvidenceRevision>
const fragment = z.object({
  id: uuid, position: z.int().min(1).max(100), text: z.string().max(2000), unrecognized: z.boolean(),
  locator: z.object({ available: z.literal(false), reason: z.enum(['SIMULATED_SOURCE', 'PROVIDER_NO_LOCATOR', 'LOCAL_ASR_UNVERIFIED_TIMING']) }),
}).refine(item => item.unrecognized ? item.text === '' : item.text.trim().length > 0) satisfies z.ZodType<EvidenceFragment>
const context = {
  id: uuid, asset_id: uuid, application_id: uuid, interview_id: uuid, file_name: z.string(),
  modality: z.enum(['AUDIO', 'IMAGE', 'PDF']), current_version: count.min(1), revision,
}
const versionMatches = (value: Pick<EvidenceDocument, 'current_version' | 'revision'>) =>
  value.revision.version <= value.current_version && value.revision.current === (value.revision.version === value.current_version)
const locatorReason = (value: EvidenceRevision) => value.simulated ? 'SIMULATED_SOURCE'
  : value.processor_version === 'apple-speech-v1' ? 'LOCAL_ASR_UNVERIFIED_TIMING' : 'PROVIDER_NO_LOCATOR'
const document = z.object({ ...context, items: z.array(fragment).min(1).max(100) })
  .refine(versionMatches)
  .refine(value => value.revision.processor_version !== 'apple-speech-v1' || value.modality === 'AUDIO')
  .refine(value => new Set(value.items.map(item => item.id)).size === value.items.length
    && value.items.every((item, index) => item.position === index + 1)
    && value.items.reduce((size, item) => size + item.text.length, 0) <= 20_000
    && value.items.every(item => item.locator.reason === locatorReason(value.revision))) satisfies z.ZodType<EvidenceDocument>
const reference = z.object({ ...context, document_id: uuid, item: fragment })
  .refine(value => value.revision.processor_version !== 'apple-speech-v1' || value.modality === 'AUDIO')
  .refine(versionMatches).refine(value => value.id === value.item.id
    && value.item.locator.reason === locatorReason(value.revision)) satisfies z.ZodType<Schemas['EvidenceReference']>
const history = z.object({ items: z.array(revision), next_cursor: z.string().nullable() }) satisfies z.ZodType<Schemas['EvidenceRevisionPage']>
const page = z.object({ items: z.array(reference), next_cursor: z.string().nullable() }) satisfies z.ZodType<Schemas['EvidenceReferencePage']>
const state = z.object({ document: document.nullable() })
const post = (input: unknown, key: string) => {
  const init = json('POST', input)
  const headers = new Headers(init.headers)
  headers.set('Idempotency-Key', key)
  return { ...init, headers }
}

export const evidenceApi = {
  get: (owner: string, asset: string, signal?: AbortSignal) =>
    owned(owner, `/assets/${asset}/evidence`, state.refine(value => !value.document || value.document.asset_id === asset), { signal }),
  revision: (owner: string, asset: string, id: string, signal?: AbortSignal) =>
    owned(owner, `/assets/${asset}/evidence/revisions/${id}`,
      document.refine(value => value.asset_id === asset && value.revision.id === id), { signal }),
  history: (owner: string, asset: string, cursor: string, signal?: AbortSignal) =>
    owned(owner, `/assets/${asset}/evidence/revisions${query({ cursor })}`, history, { signal }),
  reference: (owner: string, id: string, revision: string, signal?: AbortSignal) =>
    owned(owner, `/evidence/${id}${query({ revision })}`,
      reference.refine(value => value.id === id && value.revision.id === revision), { signal }),
  import: (owner: string, asset: string, input: ImportEvidence, key: string) =>
    owned(owner, `/assets/${asset}/evidence`,
      document.refine(value => value.asset_id === asset && value.revision.parse_id === input.parse_id), post(input, key)),
  edit: (owner: string, id: string, input: EditEvidence, key: string) =>
    owned(owner, `/evidence/${id}/revisions`, document.refine(value => value.items.some(item => item.id === id)), post(input, key)),
  search: (owner: string, application: string, interview: string, q: string, cursor: string, signal?: AbortSignal) =>
    owned(owner, `/applications/${application}/interviews/${interview}/evidence${query({ q, cursor })}`,
      page.refine(value => value.items.every(hit => hit.application_id === application && hit.interview_id === interview
        && hit.revision.current && !hit.item.unrecognized)), { signal }),
}
