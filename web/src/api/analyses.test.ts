import { afterEach, describe, expect, it, vi } from 'vitest'
import { analysesApi, analysisInputSchema } from './analyses'
import { resetSessionRequests } from './client'
import { capabilityPolicyMatches } from './providers'
import {
  fixtureApplication, fixtureCapabilities, fixtureEvidence, fixtureInput, fixtureInterview, fixtureRun, fixtureRunId, fixtureUser,
} from '../features/analyses/fixtures'

afterEach(() => resetSessionRequests())
const read = () => analysesApi.get(fixtureUser.id, fixtureRunId, fixtureApplication.id, fixtureInterview.id)

describe('analysis response boundaries', () => {
  it.each([false, true])('accepts only policy-bound qwen text approval with recovery blocked=%s', async blocked => {
    const value = { ...fixtureCapabilities, usage_reconciliation_required: blocked,
      dmxapi: { mode: 'EXTERNAL' as const, configured: true, enabled: !blocked, model_version: 'dmxapi-review-v1' as const,
        model: 'qwen-plus', currency: 'CNY' as const, policy: { mode: 'EXTERNAL' as const, policy_id: `dmxapi-${'e'.repeat(40)}` },
        unavailable_reason: blocked ? 'RECOVERY_USAGE_RECONCILIATION_REQUIRED' as const : null } }
    vi.stubGlobal('fetch', vi.fn(async () => Response.json(value)))
    expect((await analysesApi.capabilities(fixtureUser.id)).dmxapi.enabled).toBe(!blocked)
    expect(capabilityPolicyMatches({ ...value, dmxapi: { ...value.dmxapi, model_version: 'dmxapi-audio-v1' } })).toBe(false)
    expect(capabilityPolicyMatches({ ...value, dmxapi: { ...value.dmxapi, model: 'unverified-model' } })).toBe(false)
    expect(capabilityPolicyMatches({ ...value, dmxapi: { ...value.dmxapi, policy: { ...value.dmxapi.policy, mode: 'LOOPBACK' } } })).toBe(false)
    expect(capabilityPolicyMatches({ ...value, dmxapi: { ...value.dmxapi, policy: null } })).toBe(false)
  })

  it.each([false, true])('accepts framework integration %s without enabling real providers', async integrated => {
    vi.stubGlobal('fetch', vi.fn(async () => Response.json({
      ...fixtureCapabilities, spring_ai_integrated: integrated,
    })))
    const result = await analysesApi.capabilities(fixtureUser.id)
    expect(result.spring_ai_integrated).toBe(integrated)
    expect(result.real_provider_enabled).toBe(false)
    expect(result.dmxapi.enabled).toBe(false)
  })

  it.each([
    ['malformed immutable input', (value: ReturnType<typeof fixtureRun>) => { value.input.content_json = '{"goal":' }],
    ['foreign input owner', (value: ReturnType<typeof fixtureRun>) => { value.input.owner_id = '11111111-1111-4111-8111-111111111112' }],
    ['foreign interview', (value: ReturnType<typeof fixtureRun>) => { value.interview_id = '44444444-4444-4444-8444-444444444445' }],
    ['different run identity', (value: ReturnType<typeof fixtureRun>) => { value.id = '66666666-6666-4666-8666-666666666667' }],
    ['report using an unselected revision', (value: ReturnType<typeof fixtureRun>) => {
      value.input.content_json = JSON.stringify({ ...fixtureInput,
        sources: [{ ...fixtureInput.sources[0], revision_id: '88888888-8888-4888-8888-888888888889' }] })
    }],
    ['report on expired input', (value: ReturnType<typeof fixtureRun>) => { value.job.input_available = false }],
    ['non-simulated report', (value: ReturnType<typeof fixtureRun>) => {
      Object.assign(value.report!, { simulated: false })
    }],
  ] as const)('rejects %s instead of rendering a plausible success', async (_title, change) => {
    const value = fixtureRun()
    change(value)
    vi.stubGlobal('fetch', vi.fn(async () => Response.json(value)))
    await expect(read()).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
  })

  it('rejects a history outcome attached to a different execution', async () => {
    const run = fixtureRun()
    vi.stubGlobal('fetch', vi.fn(async () => Response.json([{
      id: 'ffffffff-ffff-4fff-8fff-ffffffffffff', sequence: 1, input: run.input, job: run.job,
      outdated: false, outdated_reasons: [], outcome: {
        run_id: run.id, input_id: run.input.id, execution_id: 'ffffffff-ffff-4fff-8fff-fffffffffffe',
        final_action_id: run.actions[0].id, model_version: 'demo-agent-v1', simulated: true, kind: 'REPORT',
        report: run.report, missing_information: [],
      },
    }])))
    await expect(analysesApi.history(fixtureUser.id, run.id)).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
  })

  it('rejects an action response for another input, including a plausible-looking candidate list', async () => {
    const run = fixtureRun()
    vi.stubGlobal('fetch', vi.fn(async () => Response.json({
      action: { ...run.actions[0], input_id: 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbc' },
      arguments: {}, result: { candidates: [], status: 'NO_AVAILABLE_SLOT', formal: false }, outdated: false,
    })))
    await expect(analysesApi.action(fixtureUser.id, run.id, run.actions[0].id, run.input.id)).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
  })

  it('accepts explicit missing evidence but not duplicate or entirely optional sources', () => {
    expect(analysisInputSchema.safeParse({ ...fixtureInput,
      sources: [{ ...fixtureInput.sources[0], revision_id: null }] }).success).toBe(true)
    expect(analysisInputSchema.safeParse({ ...fixtureInput, sources: [...fixtureInput.sources, ...fixtureInput.sources] }).success).toBe(false)
    expect(analysisInputSchema.safeParse({ ...fixtureInput,
      sources: [{ ...fixtureInput.sources[0], revision_id: fixtureEvidence.revision.id, required: false }] }).success).toBe(false)
  })
})
