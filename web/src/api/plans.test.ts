import { afterEach, describe, expect, it, vi } from 'vitest'
import { resetSessionRequests } from './client'
import { plansApi } from './plans'
import {
  completedSubmission, confirmationId, fixtureConfirmation, fixturePlan, fixtureSubmission, planId, submissionId,
} from '../features/plans/fixtures'
import { fixtureRunId, fixtureUser } from '../features/analyses/fixtures'

afterEach(() => resetSessionRequests())
describe('owned source-bound plan API', () => {
  it('rejects a foreign analysis, wrong plan id, or inconsistent revision binding', async () => {
    for (const patch of [
      { analysis_id: '66666666-6666-4666-8666-666666666667' },
      { id: '12121212-1212-4212-8212-121212121213' },
      { revision: 8 },
    ]) {
      vi.stubGlobal('fetch', vi.fn(async () => Response.json(fixturePlan(patch))))
      await expect(plansApi.get(fixtureUser.id, fixtureRunId, planId)).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
    }
  })

  it('does not turn semantically unschedulable drafts into a parse failure or an executable success', async () => {
    const plan = fixturePlan({ can_confirm: false })
    plan.items[0].duration_minutes = -1; plan.items[0].slot = null; plan.items[0].reminder_minutes = [5]
    plan.assessments[0].issues = [{ item_id: plan.items[0].id, code: 'INVALID_DURATION', message: '时长不可用。' }]
    vi.stubGlobal('fetch', vi.fn(async () => Response.json(plan)))
    await expect(plansApi.get(fixtureUser.id, fixtureRunId, planId)).resolves.toEqual(plan)
    vi.stubGlobal('fetch', vi.fn(async () => Response.json({ ...plan, can_confirm: true })))
    await expect(plansApi.get(fixtureUser.id, fixtureRunId, planId)).rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
  })

  it('requires the returned confirmation to match the exact displayed binding', async () => {
    const plan = fixturePlan()
    const response = fixtureConfirmation(plan, { binding: { ...plan.binding, actions_sha256: 'a'.repeat(64) } })
    vi.stubGlobal('fetch', vi.fn(async (path: string) => path === '/api/auth/csrf'
      ? Response.json({ header_name: 'X-CSRF-TOKEN', token: 'synthetic-only-token' }) : Response.json(response)))
    await expect(plansApi.confirm(fixtureUser.id, plan.id, { binding: plan.binding }, crypto.randomUUID()))
      .rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
  })

  it.each([
    'https://untrusted.invalid/api/plan-submissions/15151515-1515-4515-8515-151515151515',
    '//untrusted.invalid/status',
    '/api/plan-submissions/15151515-1515-4515-8515-151515151515?redirect=other',
    '/api/plan-submissions/../../auth/logout',
    '/api/plan-submissions/15151515-1515-4515-8515-151515151516',
  ])('refuses noncanonical status URL %s without following it', async result_url => {
    const fetch = vi.fn(async (_path: string) => Response.json(fixtureSubmission({ result_url })))
    vi.stubGlobal('fetch', fetch)
    await expect(plansApi.submission(fixtureUser.id, planId, submissionId, confirmationId))
      .rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
    expect(fetch).toHaveBeenCalledOnce()
    expect(fetch.mock.calls[0]?.[0]).toBe(`/api/plan-submissions/${submissionId}`)
  })

  it('rejects a processing result that pretends resources are already committed and binds receipt identities', async () => {
    for (const value of [
      { ...completedSubmission(), state: 'PROCESSING' },
      { ...completedSubmission(), plan_id: '12121212-1212-4212-8212-121212121213' },
      { ...completedSubmission(), confirmation_id: '14141414-1414-4414-8414-141414141415' },
    ]) {
      vi.stubGlobal('fetch', vi.fn(async () => Response.json(value)))
      await expect(plansApi.submission(fixtureUser.id, planId, submissionId, confirmationId))
        .rejects.toMatchObject({ code: 'INVALID_RESPONSE' })
    }
  })
})
