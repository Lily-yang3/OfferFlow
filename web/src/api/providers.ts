import { z } from 'zod'

export const providerConsentSchema = z.object({
  mode: z.enum(['LOOPBACK', 'EXTERNAL']), policy_id: z.string().regex(/^(openai|dmxapi)-[a-f0-9]{40}$/),
})
export type ProviderConsent = z.infer<typeof providerConsentSchema>
export const providerChoiceSchema = z.enum(['DEMO', 'OPENAI', 'DMXAPI'])
export type ProviderChoice = z.infer<typeof providerChoiceSchema>
export const parsingProviderChoiceSchema = z.enum(['DEMO', 'OPENAI', 'DMXAPI', 'LOCAL_ASR'])
export type ParsingProviderChoice = z.infer<typeof parsingProviderChoiceSchema>
export const localAsrCapabilitySchema = z.object({
  configured: z.boolean(), enabled: z.boolean(), processor_version: z.literal('apple-speech-v1'),
  engine: z.string().max(100), locale: z.literal('zh_CN'), currency: z.literal('LOCAL_NO_FEE'),
  policy_id: z.string().regex(/^local-[a-f0-9]{40}$/).nullable(),
  unavailable_reason: z.enum(['DISABLED', 'UNSUPPORTED_PLATFORM', 'EXECUTABLE_UNAVAILABLE', 'ASSETS_UNAVAILABLE', 'PROBE_FAILED']).nullable(),
}).refine(value => !value.configured
  ? !value.enabled && value.policy_id === null && value.unavailable_reason === 'DISABLED'
  : value.enabled ? value.policy_id !== null && value.unavailable_reason === null
    : value.policy_id === null && value.unavailable_reason !== null && value.unavailable_reason !== 'DISABLED')
export const dmxCapabilitySchema = z.object({
  mode: z.enum(['DISABLED', 'LOOPBACK', 'EXTERNAL']), configured: z.boolean(), enabled: z.boolean(),
  model_version: z.enum(['dmxapi-review-v1', 'dmxapi-audio-v1']), model: z.string().max(100).nullable(),
  currency: z.literal('CNY'), policy: providerConsentSchema.nullable(),
  unavailable_reason: z.enum(['DISABLED', 'CONTRACT_UNVERIFIED', 'RECOVERY_USAGE_RECONCILIATION_REQUIRED']).nullable(),
})
type DmxCapability = z.infer<typeof dmxCapabilitySchema>
type Capabilities = {
  demo_enabled: boolean; real_provider_enabled: boolean; provider_mode: string; provider_policy: ProviderConsent | null
  usage_reconciliation_required: boolean; dmxapi: DmxCapability
  local_asr?: z.infer<typeof localAsrCapabilitySchema>
}
export const consentIdentity = (value: ProviderConsent | null | undefined) => value ? `${value.mode}:${value.policy_id}` : null
export function capabilityPolicyMatches(value: Capabilities) {
  const openai = value.provider_mode === 'DISABLED' ? !value.real_provider_enabled && value.provider_policy === null
    : value.provider_policy?.mode === value.provider_mode && value.provider_policy.policy_id.startsWith('openai-')
      && value.real_provider_enabled === !value.usage_reconciliation_required
  const dmx = value.dmxapi
  if (!dmx.configured) return openai && !dmx.enabled && dmx.policy === null && dmx.unavailable_reason === 'DISABLED'
  if (!dmx.model || !/^[A-Za-z0-9][A-Za-z0-9._-]{0,99}$/.test(dmx.model)) return false
  if (dmx.mode === 'EXTERNAL' && dmx.policy === null) return openai && !dmx.enabled && dmx.unavailable_reason === 'CONTRACT_UNVERIFIED'
  const supported = dmx.mode === 'LOOPBACK'
    || dmx.mode === 'EXTERNAL' && dmx.model_version === 'dmxapi-review-v1' && dmx.model === 'qwen-plus'
  return openai && supported && dmx.policy?.mode === dmx.mode && dmx.policy.policy_id.startsWith('dmxapi-')
    && Boolean(dmx.model) && dmx.enabled === !value.usage_reconciliation_required
    && dmx.unavailable_reason === (value.usage_reconciliation_required ? 'RECOVERY_USAGE_RECONCILIATION_REQUIRED' : null)
}
export function protocolCapability(value: Capabilities | undefined, provider: ParsingProviderChoice) {
  if (!value || provider === 'DEMO' || provider === 'LOCAL_ASR') return undefined
  return provider === 'DMXAPI' ? value.dmxapi : {
    configured: value.provider_mode !== 'DISABLED', enabled: value.real_provider_enabled,
    mode: value.provider_mode, policy: value.provider_policy, currency: 'USD',
  }
}
export function providerEnabled(value: Capabilities | undefined, provider: ParsingProviderChoice) {
  if (provider === 'LOCAL_ASR') return value?.local_asr?.enabled === true
  return provider === 'DEMO' ? value?.demo_enabled === true : protocolCapability(value, provider)?.enabled === true
}
export function providerConfigured(value: Capabilities | undefined, provider: ParsingProviderChoice) {
  if (provider === 'LOCAL_ASR') return value?.local_asr?.configured === true
  return provider === 'DEMO' ? value?.demo_enabled === true : protocolCapability(value, provider)?.configured === true
}
export function analysisProvider(version: string): ProviderChoice {
  if (version === 'demo-agent-v1') return 'DEMO'
  if (version === 'openai-review-v1') return 'OPENAI'
  if (version === 'dmxapi-review-v1') return 'DMXAPI'
  throw new Error('Unsupported analysis provider')
}
export function parsingProvider(version: string): ParsingProviderChoice {
  if (version === 'demo-v1') return 'DEMO'
  if (version === 'openai-file-v1') return 'OPENAI'
  if (version === 'dmxapi-audio-v1') return 'DMXAPI'
  if (version === 'apple-speech-v1') return 'LOCAL_ASR'
  throw new Error('Unsupported parsing provider')
}
