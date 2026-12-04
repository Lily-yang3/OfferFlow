import { z } from 'zod'

export const providerConsentSchema = z.object({
  mode: z.enum(['LOOPBACK', 'EXTERNAL']), policy_id: z.string().regex(/^openai-[a-f0-9]{40}$/),
})
export type ProviderConsent = z.infer<typeof providerConsentSchema>
export const consentIdentity = (value: ProviderConsent | null | undefined) => value ? `${value.mode}:${value.policy_id}` : null
export function capabilityPolicyMatches(value: {
  real_provider_enabled: boolean; provider_mode: string; provider_policy: ProviderConsent | null; usage_reconciliation_required: boolean
}) {
  return value.provider_mode === 'DISABLED' ? !value.real_provider_enabled && value.provider_policy === null
    : value.provider_policy?.mode === value.provider_mode && value.real_provider_enabled === !value.usage_reconciliation_required
}
