import { act, cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { focusManager, QueryClientProvider } from '@tanstack/react-query'
import { Link, MemoryRouter } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AppRoutes } from '../../App'
import { apiError } from '../../test/fixtures'
import { queryClient, setSession } from '../../session'
import type { Plan, PlanConfirmation, PlanSubmission } from '../../api/plans'
import { planKeys } from './state'
import {
  fixtureApplication, fixtureBase, fixtureCapabilities, fixtureEvidence, fixtureHistory, fixtureInterview,
  fixtureRun, fixtureRunId, fixtureUser, fixtureReport,
} from '../analyses/fixtures'
import {
  calendarSettings, completedSubmission, confirmationId, eventId, fixtureConfirmation, fixturePlan, fixtureSubmission,
  planId, plansBase, submissionId, taskId,
} from './fixtures'

const scope = { owner: fixtureUser.id, application: fixtureApplication.id, interview: fixtureInterview.id, analysis: fixtureRunId }
const recoveryKey = `offerflow:private:${scope.owner}:plans:submissions:${scope.application}:${scope.interview}:${scope.analysis}:${planId}`
const savedOperation = () => {
  const value = window.sessionStorage.getItem(recoveryKey)
  return value === null ? null : JSON.parse(value)
}
let plan: Plan
let confirmation: PlanConfirmation
let submission: PlanSubmission
let analysis: ReturnType<typeof fixtureRun>
let calendar: typeof calendarSettings
let capabilities: typeof fixtureCapabilities
let requests: { path: string; init?: RequestInit }[]

beforeEach(() => {
  queryClient.clear(); setSession(fixtureUser)
  plan = fixturePlan(); confirmation = fixtureConfirmation(plan); submission = fixtureSubmission()
  analysis = fixtureRun(); calendar = { ...calendarSettings }; capabilities = { ...fixtureCapabilities }; requests = []
})
afterEach(() => { cleanup(); vi.restoreAllMocks(); setSession(null); queryClient.clear(); focusManager.setFocused(undefined) })
const writes = () => requests.filter(item => item.init?.method && item.init.method !== 'GET')
const body = (request: { init?: RequestInit }) => JSON.parse(String(request.init?.body))
function base(path: string, init?: RequestInit): Response | null {
  if (init?.method && init.method !== 'GET') return null
  if (path === '/api/health') return Response.json({ status: 'UP' })
  if (path === '/api/auth/csrf') return Response.json({ header_name: 'X-CSRF-TOKEN', token: 'synthetic-plan-csrf' })
  if (path === '/api/notifications/unread-count') return Response.json({ unread_count: 0, checked_at: plan.created_at })
  if (path === `/api/applications/${fixtureApplication.id}`) return Response.json(fixtureApplication)
  if (path === `/api/applications/${fixtureApplication.id}/interviews/${fixtureInterview.id}`) return Response.json(fixtureInterview)
  if (path === `/api/analyses/${analysis.id}`) return Response.json(analysis)
  if (path === `/api/analyses/${analysis.id}/history`) return Response.json(fixtureHistory(analysis))
  if (path.startsWith(`/api/analyses/${analysis.id}/plans`)) return Response.json({ items: [plan], next_cursor: null })
  if (path === '/api/agents/capabilities') return Response.json(capabilities)
  if (path === '/api/calendar/settings') return Response.json(calendar)
  if (path === `/api/plans/${plan.id}`) return Response.json(plan)
  if (path === `/api/plans/${plan.id}/confirmations/${confirmation.id}`) return Response.json(confirmation)
  if (path === `/api/plan-submissions/${submission.id}`) return Response.json(submission)
  return null
}
function fetcher(custom?: (path: string, init?: RequestInit) => Response | Promise<Response> | null) {
  vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
    requests.push({ path, init })
    const response = await custom?.(path, init) ?? base(path, init)
    if (response) return response
    throw new Error(`Unexpected plan request: ${init?.method ?? 'GET'} ${path}`)
  }))
}
function mount(path = `${plansBase}/${planId}`, next?: string) {
  return render(<QueryClientProvider client={queryClient}><MemoryRouter initialEntries={[path]}>
    <Link to="/away">离开审核页</Link>{next && <Link to={next}>进入另一个计划上下文</Link>}<AppRoutes />
  </MemoryRouter></QueryClientProvider>)
}
async function review(events: ReturnType<typeof userEvent.setup>) {
  await events.click(await screen.findByRole('checkbox', { name: /我已逐项审核内容/ }))
  await events.click(screen.getByRole('button', { name: '获取服务端确认（尚不执行）' }))
  await screen.findByText('状态：读取时有效')
}
async function execute(events: ReturnType<typeof userEvent.setup>) {
  await events.click(screen.getByRole('checkbox', { name: /我明确同意现在新增/ }))
  await events.click(screen.getByRole('button', { name: '提交正式计划' }))
}
function confirmations(path: string, init?: RequestInit) {
  if (path === `/api/plans/${planId}/confirmations` && init?.method === 'POST') {
    confirmation = fixtureConfirmation(plan, { binding: body({ init }).binding })
    return Response.json(confirmation, { status: 201 })
  }
  return null
}

function reassessedPlan(state: 'DRAFT' | 'SUBMITTED') {
  const value = fixturePlan({ state, can_confirm: false, outdated_reasons: ['CALENDAR_REVISION_CONFLICT'] })
  if (state === 'SUBMITTED') {
    value.revision = 1
    value.binding.plan_revision = 1
  }
  value.assessments[0].issues = [{
    item_id: value.items[0].id, code: 'CALENDAR_CONFLICT', message: '安排与固定事件或本草稿的另一任务重叠。',
  }]
  return value
}

function protocolWithRestoredAccounting(provider: 'OPENAI' | 'DMXAPI' = 'OPENAI') {
  const original = fixtureRun()
  const version = provider === 'OPENAI' ? 'openai-review-v1' : 'dmxapi-review-v1'
  analysis = { ...original, model_version: version, job: { ...original.job, processor_version: version },
    report: { ...fixtureReport, model_version: version },
    usage: { currency: provider === 'OPENAI' ? 'USD' : 'CNY', limit_micros: 1_000_000, settled_micros: 255, reserved_micros: 0, unknown_micros: 0,
      remaining_micros: 999745, calls: 5, call_limit: 8 } }
  capabilities = provider === 'OPENAI' ? { ...fixtureCapabilities, provider_mode: 'LOOPBACK',
    provider_policy: { mode: 'LOOPBACK', policy_id: `openai-${'a'.repeat(40)}` }, usage_reconciliation_required: true }
    : { ...fixtureCapabilities, demo_enabled: false, usage_reconciliation_required: true,
      dmxapi: { mode: 'LOOPBACK', configured: true, enabled: false, model_version: 'dmxapi-review-v1', model: 'synthetic-chat-model',
        currency: 'CNY', policy: { mode: 'LOOPBACK', policy_id: `dmxapi-${'d'.repeat(40)}` },
        unavailable_reason: 'RECOVERY_USAGE_RECONCILIATION_REQUIRED' } }
}

describe('plan review, confirmation and owned request boundaries', () => {
  it('shows submitted calendar reassessments as history in the list and completed receipt', async () => {
    plan = reassessedPlan('SUBMITTED')
    calendar = { ...calendar, revision: 5 }
    confirmation = { ...confirmation, state: 'CONSUMED' }
    submission = completedSubmission()
    fetcher()
    const events = userEvent.setup()
    mount(plansBase, `${plansBase}/${planId}?confirmation=${confirmationId}&submission=${submissionId}`)
    const listed = await screen.findByRole('article')
    expect(within(listed).queryByText('来源或日历已变化，需重新核对。')).not.toBeInTheDocument()
    expect(within(listed).getByText(/当前来源或日历与历史绑定不同/)).toBeVisible()
    expect(within(listed).queryByRole('link', { name: /编辑与版本审核/ })).not.toBeInTheDocument()
    await events.click(within(listed).getByRole('link', { name: '查看历史计划 →' }))
    await screen.findByRole('region', { name: '已提交的历史计划内容' })
    expect(screen.queryByRole('link', { name: '查看已创建学习任务' })).not.toBeInTheDocument()
    await events.click(screen.getByRole('link', { name: '进入另一个计划上下文' }))
    await screen.findByText('正式资源已创建 · 原提交结果')
    expect(screen.getByText(/当前读取版本 5/)).toBeVisible()
    expect(screen.getByText(/当前日历版本与原计划绑定不同/)).toBeVisible()
    expect(screen.getByText(/CALENDAR_CONFLICT/)).toBeVisible()
    expect(screen.getByText('当前条件下的校验信息 · 非原提交结果')).toBeVisible()
    expect(screen.queryByText('来源或日历已变化，不能沿用旧确认')).not.toBeInTheDocument()
    expect(screen.queryByText(/编辑时需明确采用当前日历版本并重新审核/)).not.toBeInTheDocument()
    expect(screen.queryByText('服务端逐项问题 · 尚不能确认')).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '获取服务端确认（尚不执行）' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '提交正式计划' })).not.toBeInTheDocument()
    expect(screen.getByRole('link', { name: '查看已创建学习任务' })).toHaveAttribute('href', `/learning/tasks/${taskId}`)
    expect(screen.getByRole('link', { name: '查看已创建准备日程' })).toHaveAttribute('href', `/calendar?event=${eventId}`)
    expect(writes()).toHaveLength(0)
  })

  it('keeps submitted source changes visible without fabricating an unreadable original receipt', async () => {
    plan = reassessedPlan('SUBMITTED')
    plan.outdated_reasons.push('PLAN_SOURCE_CHANGED')
    analysis = fixtureRun({ outdated: true, outdated_reasons: ['CASE_CONTEXT_CHANGED'] })
    calendar = { ...calendar, revision: 5 }
    confirmation = { ...confirmation, state: 'CONSUMED' }
    fetcher(path => path === `/api/plan-submissions/${submissionId}`
      ? apiError(503, 'DEPENDENCY_UNAVAILABLE', '合成原提交回执暂不可读。') : null)
    mount(`${plansBase}/${planId}?confirmation=${confirmationId}&submission=${submissionId}`)
    await screen.findByText('合成原提交回执暂不可读。')
    expect(screen.getByRole('region', { name: '已提交的历史计划内容' })).toBeVisible()
    expect(screen.getByText(/当前来源版本与原计划绑定不同/)).toBeVisible()
    expect(screen.getByText(/CALENDAR_CONFLICT/)).toBeVisible()
    expect(screen.queryByText(/需重新分析并建立新草稿/)).not.toBeInTheDocument()
    expect(screen.queryByText('服务端逐项问题 · 尚不能确认')).not.toBeInTheDocument()
    expect(screen.queryByText('正式资源已创建 · 原提交结果')).not.toBeInTheDocument()
    expect(screen.queryByRole('link', { name: '查看已创建学习任务' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '提交正式计划' })).not.toBeInTheDocument()
    expect(writes()).toHaveLength(0)
  })

  it.each([false, true])('keeps draft reassessment warnings and confirmation guards (source changed: %s)', async sourceChanged => {
    plan = reassessedPlan('DRAFT')
    if (sourceChanged) plan.outdated_reasons.push('PLAN_SOURCE_CHANGED')
    calendar = { ...calendar, revision: 5 }
    fetcher(); mount()
    await screen.findByText(/CALENDAR_CONFLICT/)
    expect(screen.getByText('来源或日历已变化，不能沿用旧确认')).toBeVisible()
    expect(screen.getByText('服务端逐项问题 · 尚不能确认')).toBeVisible()
    expect(screen.getByText(/编辑时需明确采用当前日历版本并重新审核/)).toBeVisible()
    expect(screen.getByRole('button', { name: '获取服务端确认（尚不执行）' })).toBeDisabled()
    expect(screen.getByRole('button', { name: '提交正式计划' })).toBeDisabled()
    if (sourceChanged) {
      expect(screen.getByText('需重新分析并建立新草稿。不会自动把旧引用改为当前版本。')).toBeVisible()
      expect(screen.getByRole('button', { name: '编辑任务与安排' })).toBeDisabled()
    } else {
      await waitFor(() => expect(screen.getByRole('button', { name: '编辑任务与安排' })).toBeEnabled())
    }
    expect(writes()).toHaveLength(0)
  })

  it.each(['OPENAI', 'DMXAPI'] as const)('edits, confirms and submits an existing %s plan despite the fee gate, replaying only the original uncertain commit', async provider => {
    protocolWithRestoredAccounting(provider)
    fetcher((path, init) => {
      if (path === `/api/plans/${planId}` && init?.method === 'PUT') {
        plan = { ...plan, items: body({ init }).items, revision: 1, binding: { ...plan.binding, plan_revision: 1, actions_sha256: '9'.repeat(64) } }
        return Response.json(plan)
      }
      if (path.endsWith('/submissions') && init?.method === 'POST') {
        submission = completedSubmission()
        if (writes().filter(item => item.path === path).length === 1) throw new TypeError('Synthetic missing formal commit receipt')
        return Response.json(submission)
      }
      return confirmations(path, init)
    })
    const events = userEvent.setup()
    mount()
    await screen.findByText(/本页只审核已有报告与计划，不调用供应商/)
    expect(screen.getByRole('note')).toHaveTextContent(provider === 'DMXAPI'
      ? '人民币（CNY）数值仅为测试估算' : '美元数值仅为测试估算')
    expect(screen.getByRole('note')).not.toHaveTextContent(provider === 'DMXAPI' ? '美元' : '人民币')
    await events.click(await screen.findByRole('button', { name: '编辑任务与安排' }))
    await events.clear(screen.getByLabelText('任务名称')); await events.type(screen.getByLabelText('任务名称'), '恢复后人工审核的有效计划')
    await events.click(screen.getByRole('checkbox', { name: /明确采用当前日历版本/ }))
    await events.click(screen.getByRole('button', { name: '保存草稿，不执行' }))
    await waitFor(() => expect(screen.queryByRole('region', { name: '编辑计划草稿' })).not.toBeInTheDocument())
    await review(events); await execute(events)
    await events.click(await screen.findByRole('button', { name: '重发同一正式提交请求' }))
    await screen.findByText('正式资源已创建 · 原提交结果')
    expect(writes().map(item => item.path)).toEqual([
      `/api/plans/${planId}`, `/api/plans/${planId}/confirmations`, `/api/plans/${planId}/submissions`, `/api/plans/${planId}/submissions`,
    ])
    const attempts = writes().filter(item => item.path.endsWith('/submissions'))
    expect(attempts[1].init?.body).toBe(attempts[0].init?.body)
    expect(new Headers(attempts[1].init?.headers).get('Idempotency-Key')).toBe(new Headers(attempts[0].init?.headers).get('Idempotency-Key'))
    expect(screen.getByRole('link', { name: '查看已创建学习任务' })).toHaveAttribute('href', `/learning/tasks/${taskId}`)
  })

  it.each((['OPENAI', 'DMXAPI'] as const).flatMap(provider =>
    (['deployment-disabled', 'source-outdated'] as const).map(restriction => ({ provider, restriction }))))
  ('$provider does not let the accounting exception bypass $restriction review restrictions', async ({ provider, restriction }) => {
    protocolWithRestoredAccounting(provider)
    if (restriction === 'deployment-disabled') capabilities = provider === 'OPENAI'
      ? { ...capabilities, provider_mode: 'DISABLED', provider_policy: null }
      : { ...capabilities, dmxapi: { ...fixtureCapabilities.dmxapi } }
    else {
      analysis = { ...analysis, outdated: true, outdated_reasons: ['CASE_CONTEXT_CHANGED'] }
      plan = { ...plan, can_confirm: false, outdated_reasons: ['CASE_CONTEXT_CHANGED'] }
    }
    fetcher()
    mount()
    await screen.findByRole('heading', { name: '审核准备计划' })
    const confirm = await screen.findByRole('button', { name: '获取服务端确认（尚不执行）' })
    expect(confirm).toBeDisabled()
    expect(screen.getByRole('button', { name: '提交正式计划' })).toBeDisabled()
    if (restriction === 'deployment-disabled') expect(screen.getByRole('button', { name: '编辑任务与安排' })).toBeDisabled()
    expect(writes()).toHaveLength(0)
  })

  it('reaches plans from the real report, edits a draft, confirms exact versions and resolves a 202 to original resource links', async () => {
    fetcher((path, init) => {
      if (path === '/api/plans' && init?.method === 'POST') return Response.json(plan, { status: 201 })
      if (path === `/api/plans/${plan.id}` && init?.method === 'PUT') {
        plan = { ...plan, items: body({ init }).items, revision: 1,
          binding: { ...plan.binding, plan_revision: 1, actions_sha256: '9'.repeat(64) } }
        return Response.json(plan)
      }
      if (path.endsWith('/submissions') && init?.method === 'POST') return Response.json(submission, { status: 202 })
      return confirmations(path, init)
    })
    const events = userEvent.setup()
    mount(`${fixtureBase}/${fixtureRunId}`)
    await events.click(await screen.findByRole('link', { name: /准备计划草稿并审核/ }))
    await events.click(await screen.findByRole('checkbox', { name: '明确采用显示的输入、提案和日历版本' }))
    await events.click(screen.getByRole('checkbox', { name: /我理解这些是模拟建议/ }))
    await events.click(screen.getByRole('button', { name: '创建计划草稿（不执行）' }))
    const item = await screen.findByRole('article', { name: '计划项 1' })
    expect(within(item).getByRole('link', { name: /证据/ })).toHaveAttribute('href',
      `/applications/${scope.application}/interviews/${scope.interview}/evidence?asset=${fixtureEvidence.asset_id}&revision=${fixtureEvidence.revision.id}&evidence=${fixtureEvidence.items[0].id}`)
    expect(writes().map(item => item.path)).toEqual(['/api/plans'])
    await events.click(screen.getByRole('button', { name: '编辑任务与安排' }))
    await events.clear(screen.getByLabelText('任务名称')); await events.type(screen.getByLabelText('任务名称'), '明确人工核对后的准备任务')
    await events.click(screen.getByRole('checkbox', { name: /明确采用当前日历版本 4/ }))
    await events.click(screen.getByRole('button', { name: '保存草稿，不执行' }))
    await waitFor(() => expect(screen.queryByRole('region', { name: '编辑计划草稿' })).not.toBeInTheDocument())
    await screen.findByText('计划版本 1 · 模拟来源标记保留')
    await review(events)
    const confirmationWrite = writes().find(item => item.path.endsWith('/confirmations'))!
    expect(body(confirmationWrite)).toEqual({ binding: plan.binding })
    expect(writes().some(item => item.path.endsWith('/submissions'))).toBe(false)
    await execute(events)
    await screen.findByText('正式写入处理中，尚未完成')
    expect(screen.queryByText('正式资源已创建 · 原提交结果')).not.toBeInTheDocument()
    expect(requests.some(item => item.path === `/api/plan-submissions/${submissionId}`)).toBe(true)
    submission = completedSubmission()
    calendar = { ...calendar, revision: 20 }
    await events.click(screen.getByRole('button', { name: '刷新提交结果' }))
    await screen.findByText('正式资源已创建 · 原提交结果')
    await screen.findByText(/当前读取版本 20/)
    expect(screen.getByRole('link', { name: '查看已创建学习任务' })).toHaveAttribute('href', `/learning/tasks/${taskId}`)
    expect(screen.getByRole('link', { name: '查看已创建准备日程' })).toHaveAttribute('href', `/calendar?event=${eventId}`)
    expect(screen.getByText(/原事务提交日历版本 5/)).toBeVisible()
    expect(writes().map(item => item.path)).toEqual(['/api/plans', `/api/plans/${planId}`, `/api/plans/${planId}/confirmations`, `/api/plans/${planId}/submissions`])
    for (const item of writes()) {
      expect(new Headers(item.init?.headers).get('X-Expected-User')).toBe(scope.owner)
      expect(new Headers(item.init?.headers).get('X-CSRF-TOKEN')).toBe('synthetic-plan-csrf')
    }
  })

  it('keeps a stale edit and version on 409 until explicitly discarding it for the newer plan', async () => {
    fetcher((path, init) => {
      if (path === `/api/plans/${planId}` && init?.method === 'PUT') {
        plan = fixturePlan({ revision: 1, binding: { ...plan.binding, plan_revision: 1, actions_sha256: '1'.repeat(64) } })
        return apiError(409, 'PLAN_REVISION_CONFLICT', '合成计划版本冲突。')
      }
      return null
    })
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('button', { name: '编辑任务与安排' }))
    await events.type(screen.getByLabelText('任务名称'), ' 未保存修改')
    await events.click(screen.getByRole('checkbox', { name: /明确采用当前日历版本/ }))
    await events.click(screen.getByRole('button', { name: '保存草稿，不执行' }))
    await screen.findByText('合成计划版本冲突。')
    expect(screen.getByLabelText('任务名称')).toHaveValue(`${fixturePlan().items[0].title} 未保存修改`)
    expect(body(writes()[0]).revision).toBe(0)
    expect(writes()).toHaveLength(1)
    await events.click(screen.getByRole('button', { name: '放弃当前输入，载入最新审核版本' }))
    await screen.findByRole('heading', { name: '编辑草稿 · 基于计划版本 1' })
    expect(screen.getByLabelText('任务名称')).toHaveValue(plan.items[0].title)
    expect(screen.getByRole('checkbox', { name: /明确采用当前日历版本/ })).not.toBeChecked()
    expect(writes()).toHaveLength(1)
  })

  it('keeps the original confirmation and submission body/key after uncertain receipts without automatically reconfirming', async () => {
    fetcher((path, init) => {
      if (path.endsWith('/confirmations') && init?.method === 'POST') {
        if (writes().filter(item => item.path === path).length === 1) throw new TypeError('Synthetic lost confirmation receipt')
        return confirmations(path, init)
      }
      if (path.endsWith('/submissions') && init?.method === 'POST') {
        submission = completedSubmission()
        if (writes().filter(item => item.path === path).length === 1) throw new TypeError('Synthetic lost commit receipt')
        calendar = { ...calendar, revision: 19 }
        return Response.json(submission)
      }
      return null
    })
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('checkbox', { name: /我已逐项审核内容/ }))
    await events.click(screen.getByRole('button', { name: '获取服务端确认（尚不执行）' }))
    await events.click(await screen.findByRole('button', { name: '重发同一确认请求' }))
    await screen.findByText('状态：读取时有效')
    await execute(events)
    await events.click(await screen.findByRole('button', { name: '重发同一正式提交请求' }))
    await screen.findByText('正式资源已创建 · 原提交结果')
    expect(screen.getByText(/原事务提交日历版本 5/)).toBeVisible()
    for (const suffix of ['/confirmations', '/submissions']) {
      const attempts = writes().filter(item => item.path.endsWith(suffix))
      expect(attempts).toHaveLength(2)
      expect(attempts[1].init?.body).toBe(attempts[0].init?.body)
      expect(new Headers(attempts[1].init?.headers).get('Idempotency-Key')).toBe(new Headers(attempts[0].init?.headers).get('Idempotency-Key'))
    }
  })

  it('freezes an uncertain draft creation and replays its exact selected source versions', async () => {
    fetcher((path, init) => {
      if (path === '/api/plans' && init?.method === 'POST') {
        if (writes().length === 1) throw new TypeError('Synthetic lost draft receipt')
        return Response.json(plan, { status: 201 })
      }
      return null
    })
    const events = userEvent.setup()
    mount(`${plansBase}?proposal=${plan.proposal_action_id}`)
    await events.click(await screen.findByRole('checkbox', { name: '明确采用显示的输入、提案和日历版本' }))
    await events.click(screen.getByRole('checkbox', { name: /我理解这些是模拟建议/ }))
    await events.click(screen.getByRole('button', { name: '创建计划草稿（不执行）' }))
    await screen.findByRole('button', { name: '重发同一草稿请求' })
    expect(screen.getByLabelText('采用的只读提案')).toBeDisabled()
    await events.click(screen.getByRole('button', { name: '重发同一草稿请求' }))
    await screen.findByRole('heading', { name: '审核准备计划' })
    expect(writes()).toHaveLength(2)
    expect(writes()[1].init?.body).toBe(writes()[0].init?.body)
    expect(new Headers(writes()[1].init?.headers).get('Idempotency-Key')).toBe(new Headers(writes()[0].init?.headers).get('Idempotency-Key'))
  })

  it.each(['EXPIRED', 'CONSUMED', 'INVALIDATED'] as const)('does not execute a server %s confirmation or silently replace it', async state => {
    confirmation = fixtureConfirmation(plan, { state })
    fetcher()
    mount(`${plansBase}/${planId}?confirmation=${confirmationId}`)
    await screen.findByText(`状态：${{ EXPIRED: '已过期', CONSUMED: '已消耗', INVALIDATED: '已失效' }[state]}`)
    expect(screen.getByRole('button', { name: '提交正式计划' })).toBeDisabled()
    expect(writes()).toHaveLength(0)
  })

  it('keeps binding conflicts explicit, retains reviewed content, and replays only the original confirmation intent', async () => {
    fetcher((path, init) => path.endsWith('/confirmations') && init?.method === 'POST'
      ? apiError(409, 'PLAN_ACTIONS_CHANGED', '合成审核绑定已改变。') : null)
    const events = userEvent.setup()
    mount()
    const title = plan.items[0].title
    await events.click(await screen.findByRole('checkbox', { name: /我已逐项审核内容/ }))
    await events.click(screen.getByRole('button', { name: '获取服务端确认（尚不执行）' }))
    await screen.findByText('合成审核绑定已改变。')
    expect(screen.getByRole('heading', { name: title })).toBeVisible()
    expect(writes()).toHaveLength(1)
    await events.click(screen.getByRole('button', { name: '重发同一确认请求' }))
    await waitFor(() => expect(writes()).toHaveLength(2))
    expect(writes()[1].init?.body).toBe(writes()[0].init?.body)
    expect(new Headers(writes()[1].init?.headers).get('Idempotency-Key')).toBe(new Headers(writes()[0].init?.headers).get('Idempotency-Key'))
    expect(screen.getByRole('button', { name: '提交正式计划' })).toBeDisabled()
  })

  it('explicitly rejects a draft without creating any confirmation or formal resource', async () => {
    fetcher((path, init) => {
      if (path.endsWith('/reject') && init?.method === 'POST') {
        plan = { ...plan, state: 'REJECTED', revision: 1, can_confirm: false, binding: { ...plan.binding, plan_revision: 1 } }
        return Response.json(plan)
      }
      return null
    })
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('checkbox', { name: '拒绝这份草稿，不创建正式资源' }))
    await events.click(screen.getByRole('button', { name: '确认拒绝草稿' }))
    await screen.findByRole('heading', { name: '已拒绝 · 未执行' })
    expect(writes().map(item => [item.path, body(item)])).toEqual([[`/api/plans/${planId}/reject`, { revision: 0 }]])
    expect(screen.queryByRole('button', { name: '提交正式计划' })).not.toBeInTheDocument()
  })

  it('shows server scheduling issues and a disabled capability without fabricating availability or source updates', async () => {
    plan = fixturePlan({ can_confirm: false, outdated_reasons: ['PLAN_SOURCE_CHANGED'] })
    plan.items[0].slot = null
    plan.assessments[0].issues = [{ item_id: plan.items[0].id, code: 'MISSING_AVAILABILITY', message: '缺少明确可用窗口。' }]
    capabilities.demo_enabled = false
    fetcher(); mount()
    await screen.findByText(/缺少明确可用窗口/)
    expect(screen.getByText(/当前部署未开启此来源的处理方式/)).toBeVisible()
    expect(screen.getByRole('button', { name: '编辑任务与安排' })).toBeDisabled()
    expect(screen.getByRole('button', { name: '获取服务端确认（尚不执行）' })).toBeDisabled()
    expect(writes()).toHaveLength(0)
  })

  it('keeps a failed submission response explicit and retries the same intent', async () => {
    let attempts = 0
    fetcher((path, init) => {
      if (path.endsWith('/submissions') && init?.method === 'POST') {
        attempts++
        submission = attempts === 1 ? fixtureSubmission({ state: 'FAILED', problem: 'PLAN_NOT_SCHEDULABLE' }) : completedSubmission()
        return attempts === 1 ? apiError(503, 'SUBMISSION_FAILED', '合成事务失败。') : Response.json(submission)
      }
      return confirmations(path, init)
    })
    const events = userEvent.setup()
    mount()
    await review(events); await execute(events)
    await screen.findByText('合成事务失败。')
    expect(screen.queryByText('正式资源已创建 · 原提交结果')).not.toBeInTheDocument()
    await events.click(screen.getByRole('button', { name: '重发同一正式提交请求' }))
    await screen.findByText('正式资源已创建 · 原提交结果')
    const commands = writes().filter(item => item.path.endsWith('/submissions'))
    expect(commands[1].init?.body).toBe(commands[0].init?.body)
    expect(new Headers(commands[1].init?.headers).get('Idempotency-Key')).toBe(new Headers(commands[0].init?.headers).get('Idempotency-Key'))
  })

  it('bounds 202 status polling, stops in the background, and never retries a POST automatically', async () => {
    fetcher((path, init) => path.endsWith('/submissions') && init?.method === 'POST'
      ? Response.json(submission, { status: 202 }) : confirmations(path, init))
    const events = userEvent.setup()
    mount()
    await review(events); await execute(events)
    await screen.findByText('正式写入处理中，尚未完成')
    vi.useFakeTimers()
    await act(async () => { await vi.advanceTimersByTimeAsync(6_100) })
    const count = () => requests.filter(item => item.path === `/api/plan-submissions/${submissionId}`).length
    const before = count()
    await act(async () => { focusManager.setFocused(false); await vi.advanceTimersByTimeAsync(10_000) })
    expect(count()).toBe(before)
    await act(async () => { focusManager.setFocused(true); await vi.advanceTimersByTimeAsync(45_000) })
    const after = count()
    await act(async () => { await vi.advanceTimersByTimeAsync(60_000) })
    expect(count()).toBe(after)
    expect(after).toBeLessThanOrEqual(21)
    expect(writes().filter(item => item.path.endsWith('/submissions'))).toHaveLength(1)
  })

  it.each(['confirmations', 'submissions'] as const)('revokes mounted private content and aborts a late %s receipt after namespace deletion', async operation => {
    let release!: (response: Response) => void
    let signal: AbortSignal | undefined
    fetcher((path, init) => {
      if (path.endsWith(`/${operation}`) && init?.method === 'POST') {
        signal = init.signal ?? undefined
        return new Promise<Response>(resolve => { release = resolve })
      }
      return confirmations(path, init)
    })
    const events = userEvent.setup()
    mount()
    if (operation === 'confirmations') {
      await events.click(await screen.findByRole('checkbox', { name: /我已逐项审核内容/ }))
      await events.click(screen.getByRole('button', { name: '获取服务端确认（尚不执行）' }))
    } else { await review(events); await execute(events) }
    await waitFor(() => expect(release).toBeDefined())
    if (operation === 'submissions') expect(savedOperation()).not.toBeNull()
    await act(async () => {
      await queryClient.cancelQueries({ queryKey: planKeys.all(scope.owner) })
      queryClient.removeQueries({ queryKey: planKeys.all(scope.owner) })
    })
    await screen.findByText(/计划私有来源已被清除/)
    await act(async () => release(Response.json(operation === 'confirmations' ? confirmation : completedSubmission(), { status: operation === 'confirmations' ? 201 : 200 })))
    expect(signal?.aborted).toBe(true)
    expect(screen.queryByText(plan.items[0].title)).not.toBeInTheDocument()
    expect(queryClient.getQueryCache().getAll().some(query => query.queryKey[0] === 'plans')).toBe(false)
    expect(queryClient.getMutationCache().getAll().some(value => value.options.mutationKey?.[0] === 'plans')).toBe(false)
    expect(savedOperation()).toBeNull()
  })

  it('does not retain an old owner or deliver its late submission into another account', async () => {
    let release!: (response: Response) => void
    let signal: AbortSignal | undefined
    fetcher((path, init) => {
      if (path.endsWith('/submissions') && init?.method === 'POST') {
        signal = init.signal ?? undefined
        return new Promise<Response>(resolve => { release = resolve })
      }
      return confirmations(path, init)
    })
    const events = userEvent.setup()
    mount()
    await review(events); await execute(events)
    await waitFor(() => expect(release).toBeDefined())
    expect(savedOperation()).not.toBeNull()
    await act(async () => setSession({ ...fixtureUser, id: '11111111-1111-4111-8111-111111111112', display_name: '合成另一账号' }))
    await screen.findByText('合成另一账号')
    await act(async () => release(Response.json(completedSubmission())))
    expect(signal?.aborted).toBe(true)
    expect(screen.queryByText(plan.items[0].title)).not.toBeInTheDocument()
    expect(screen.queryByText('正式资源已创建 · 原提交结果')).not.toBeInTheDocument()
    expect(queryClient.getQueryCache().getAll().some(query => query.queryKey[0] === 'plans' && query.queryKey[1] === scope.owner)).toBe(false)
    expect(savedOperation()).toBeNull()
  })

  it('cannot navigate back to a plan after its draft creation completes on an abandoned route', async () => {
    let release!: (response: Response) => void
    let signal: AbortSignal | undefined
    fetcher((path, init) => {
      if (path === '/api/plans' && init?.method === 'POST') {
        signal = init.signal ?? undefined
        return new Promise<Response>(resolve => { release = resolve })
      }
      return null
    })
    const events = userEvent.setup()
    mount(`${plansBase}?proposal=${plan.proposal_action_id}`)
    await events.click(await screen.findByRole('checkbox', { name: '明确采用显示的输入、提案和日历版本' }))
    await events.click(screen.getByRole('checkbox', { name: /我理解这些是模拟建议/ }))
    await events.click(screen.getByRole('button', { name: '创建计划草稿（不执行）' }))
    await waitFor(() => expect(release).toBeDefined())
    await events.click(screen.getByRole('link', { name: '离开审核页' }))
    await screen.findByText('页面不存在')
    await act(async () => release(Response.json(plan, { status: 201 })))
    expect(signal?.aborted).toBe(true)
    expect(screen.getByText('页面不存在')).toBeVisible()
    expect(requests.some(item => item.path === `/api/plans/${planId}`)).toBe(false)
  })

  it('hides private content on a 503 read and recovers explicitly, then revokes it on actual 404', async () => {
    let failure = 0
    fetcher(path => path === `/api/plans/${planId}` && failure ? apiError(failure,
      failure === 503 ? 'DEPENDENCY_UNAVAILABLE' : 'NOT_FOUND', failure === 503 ? '合成计划读取故障。' : '合成计划来源已删除。') : null)
    const events = userEvent.setup()
    mount()
    await screen.findByRole('article', { name: '计划项 1' })
    failure = 503
    await events.click(screen.getByRole('button', { name: '刷新审核快照' }))
    await screen.findByText('合成计划读取故障。')
    expect(screen.queryByText(plan.items[0].title)).not.toBeInTheDocument()
    failure = 0
    await events.click(screen.getByRole('button', { name: '重新加载' }))
    await screen.findByRole('article', { name: '计划项 1' })
    failure = 404
    await events.click(screen.getByRole('button', { name: '刷新审核快照' }))
    await screen.findByText('合成计划来源已删除。')
    expect(screen.queryByText(plan.items[0].title)).not.toBeInTheDocument()
    expect(queryClient.getQueryCache().getAll().some(query => query.queryKey[0] === 'plans')).toBe(false)
  })

  it('never displays a warm plan under a different valid analysis while the mismatched GET is pending', async () => {
    const otherId = '66666666-6666-4666-8666-666666666667'
    const otherAnalysis = fixtureRun({ id: otherId, input: { ...analysis.input, run_id: otherId } })
    const otherBase = plansBase.replace(fixtureRunId, otherId)
    let hold = false
    let release!: (response: Response) => void
    fetcher(path => {
      if (path === `/api/analyses/${otherId}`) return Response.json(otherAnalysis)
      if (hold && path === `/api/plans/${planId}`) return new Promise<Response>(resolve => { release = resolve })
      return null
    })
    const events = userEvent.setup()
    mount(undefined, `${otherBase}/${planId}`)
    await screen.findByRole('article', { name: '计划项 1' })
    hold = true
    await events.click(screen.getByRole('link', { name: '进入另一个计划上下文' }))
    await waitFor(() => expect(release).toBeDefined())
    expect(screen.queryByText(plan.items[0].title)).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '提交正式计划' })).not.toBeInTheDocument()
    await act(async () => release(Response.json(plan)))
    await screen.findByText('响应格式不符合接口约定，请重试。')
    expect(writes()).toHaveLength(0)
  })

  it('does not render a warm older detail once a separate plan list has revealed a newer rejected revision', async () => {
    let hold = false
    let release!: (response: Response) => void
    fetcher(path => hold && path === `/api/plans/${planId}` ? new Promise<Response>(resolve => { release = resolve }) : null)
    const events = userEvent.setup()
    mount()
    await screen.findByRole('article', { name: '计划项 1' })
    await events.click(screen.getByRole('link', { name: /返回这次分析的计划列表/ }))
    plan = fixturePlan({ state: 'REJECTED', revision: 1, can_confirm: false, binding: { ...plan.binding, plan_revision: 1 } })
    await events.click(await screen.findByRole('button', { name: '刷新计划与来源' }))
    await screen.findByText(/已拒绝 · 未执行 · 版本 1/)
    hold = true
    await events.click(screen.getByRole('link', { name: /查看来源、编辑与版本审核/ }))
    await waitFor(() => expect(release).toBeDefined())
    expect.soft(screen.queryByRole('article', { name: '计划项 1' })).not.toBeInTheDocument()
    expect.soft(screen.queryByRole('button', { name: '提交正式计划' })).not.toBeInTheDocument()
    await act(async () => release(Response.json(fixturePlan())))
    await screen.findByText('读取到了较旧或不一致的计划版本，未覆盖已知的新版本。请重新核对。')
    expect(writes()).toHaveLength(0)
  })

  it('does not treat a plan missing from a later page as a deleted source', async () => {
    let empty = false
    fetcher(path => empty && path.startsWith(`/api/analyses/${analysis.id}/plans`)
      ? Response.json({ items: [], next_cursor: 'synthetic-next' }) : null)
    const events = userEvent.setup()
    mount(undefined, `${plansBase}/${planId}`)
    await screen.findByRole('article', { name: '计划项 1' })
    await events.click(screen.getByRole('link', { name: /返回这次分析的计划列表/ }))
    empty = true
    await events.click(await screen.findByRole('button', { name: '刷新计划与来源' }))
    await screen.findByText(/这次分析还没有可读计划/)
    await events.click(screen.getByRole('link', { name: '进入另一个计划上下文' }))
    expect(await screen.findByRole('article', { name: '计划项 1' })).toBeVisible()
    expect(writes()).toHaveLength(0)
  })

  it('keeps an uncertain submission intent across a failed review-snapshot refresh and recovery', async () => {
    let readFailure = false
    let submitted = false
    fetcher((path, init) => {
      if (path === `/api/plans/${planId}` && (!init?.method || init.method === 'GET') && readFailure) {
        return apiError(503, 'DEPENDENCY_UNAVAILABLE', '合成审核快照读取故障。')
      }
      if (path.endsWith('/submissions') && init?.method === 'POST') {
        if (!submitted) { submitted = true; throw new TypeError('Synthetic missing receipt') }
        submission = completedSubmission()
        return Response.json(submission)
      }
      return confirmations(path, init)
    })
    const events = userEvent.setup()
    mount()
    await review(events); await execute(events)
    await screen.findByRole('button', { name: '重发同一正式提交请求' })
    readFailure = true
    await events.click(screen.getByRole('button', { name: '刷新审核快照' }))
    await screen.findByText('合成审核快照读取故障。')
    readFailure = false
    await events.click(screen.getByRole('button', { name: '重新加载' }))
    await screen.findByRole('article', { name: '计划项 1' })
    await events.click(await screen.findByRole('button', { name: '重发同一正式提交请求' }))
    await screen.findByText('正式资源已创建 · 原提交结果')
    const attempts = writes().filter(item => item.path.endsWith('/submissions'))
    expect(attempts).toHaveLength(2)
    expect(attempts[1].init?.body).toBe(attempts[0].init?.body)
    expect(new Headers(attempts[1].init?.headers).get('Idempotency-Key')).toBe(new Headers(attempts[0].init?.headers).get('Idempotency-Key'))
    expect(writes().filter(item => item.path.endsWith('/confirmations'))).toHaveLength(1)
  })

  it('does not erase a known source invalidation when a healthy response with the same plan revision arrives late', async () => {
    let hold = false
    let release!: (response: Response) => void
    fetcher(path => hold && path === `/api/plans/${planId}` ? new Promise<Response>(resolve => { release = resolve }) : null)
    const events = userEvent.setup()
    mount()
    await screen.findByRole('article', { name: '计划项 1' })
    await events.click(screen.getByRole('link', { name: /返回这次分析的计划列表/ }))
    plan = fixturePlan({ can_confirm: false, outdated_reasons: ['PLAN_SOURCE_CHANGED'] })
    await events.click(await screen.findByRole('button', { name: '刷新计划与来源' }))
    await screen.findByText('来源或日历已变化，需重新核对。')
    hold = true
    await events.click(screen.getByRole('link', { name: /查看来源、编辑与版本审核/ }))
    await waitFor(() => expect(release).toBeDefined())
    expect.soft(screen.queryByRole('article', { name: '计划项 1' })).not.toBeInTheDocument()
    await act(async () => release(Response.json(fixturePlan())))
    await screen.findByText('读取到了较旧或不一致的计划版本，未覆盖已知的新版本。请重新核对。')
    expect(writes()).toHaveLength(0)
  })

  it('does not claim completion or invent a retry when opening a failed status without its original request', async () => {
    submission = fixtureSubmission({ state: 'FAILED', problem: 'PLAN_NOT_SCHEDULABLE' })
    fetcher()
    mount(`${plansBase}/${planId}?confirmation=${confirmationId}&submission=${submissionId}`)
    await screen.findByText('正式写入失败，未声明已创建资源')
    expect(screen.getByText('本页没有原始幂等请求，不能凭空生成新编号重试；这里只读核对结果。')).toBeVisible()
    expect(screen.queryByRole('link', { name: '查看已创建学习任务' })).not.toBeInTheDocument()
    expect(writes()).toHaveLength(0)
  })

  it('preserves an unchanged deadline instant, including seconds, when a draft has no slot', async () => {
    plan.items[0].slot = null
    plan.items[0].deadline_at = '2026-12-11T09:00:37+08:00'
    plan.can_confirm = false
    plan.assessments[0].issues = [{ item_id: plan.items[0].id, code: 'MISSING_SLOT', message: '请指定安排。' }]
    fetcher((path, init) => {
      if (path === `/api/plans/${planId}` && init?.method === 'PUT') {
        plan = { ...plan, items: body({ init }).items, revision: 1, binding: { ...plan.binding, plan_revision: 1 } }
        return Response.json(plan)
      }
      return null
    })
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('button', { name: '编辑任务与安排' }))
    await events.type(screen.getByLabelText('任务名称'), ' 修改标题不改时间')
    await events.click(screen.getByRole('checkbox', { name: /明确采用当前日历版本/ }))
    await events.click(screen.getByRole('button', { name: '保存草稿，不执行' }))
    await waitFor(() => expect(writes()).toHaveLength(1))
    expect(Date.parse(body(writes()[0]).items[0].deadline_at)).toBe(Date.parse('2026-12-11T09:00:37+08:00'))
    expect(body(writes()[0]).items[0].slot).toBeNull()
  })

  it('uses the same immutable confirmation intent for an explicit uncertain submission retry after a page remount', async () => {
    let attempts = 0
    fetcher((path, init) => {
      if (path.endsWith('/submissions') && init?.method === 'POST') {
        attempts++
        if (attempts === 1) throw new TypeError('Synthetic lost submission')
        submission = completedSubmission()
        return Response.json(submission)
      }
      return confirmations(path, init)
    })
    const events = userEvent.setup()
    mount()
    await review(events); await execute(events)
    await screen.findByRole('button', { name: '重发同一正式提交请求' })
    cleanup()
    mount(`${plansBase}/${planId}?confirmation=${confirmationId}`)
    await screen.findByText('状态：读取时有效')
    expect(attempts).toBe(1)
    expect(screen.getByRole('button', { name: '提交正式计划' })).toBeDisabled()
    await events.click(await screen.findByRole('button', { name: '重发保存的原提交请求' }))
    await screen.findByText('正式资源已创建 · 原提交结果')
    const commands = writes().filter(item => item.path.endsWith('/submissions'))
    expect(commands[1].init?.body).toBe(commands[0].init?.body)
    expect(new Headers(commands[1].init?.headers).get('Idempotency-Key')).toBe(new Headers(commands[0].init?.headers).get('Idempotency-Key'))
  })

  it('recovers a lost first commit receipt after a cold reload using the original consumed confirmation and binding', async () => {
    let attempts = 0
    fetcher((path, init) => {
      if (path.endsWith('/submissions') && init?.method === 'POST') {
        attempts++
        submission = completedSubmission()
        if (attempts === 1) {
          confirmation = { ...confirmation, state: 'CONSUMED' }
          plan = { ...plan, state: 'SUBMITTED', can_confirm: false, revision: 1,
            binding: { ...plan.binding, plan_revision: 1 } }
          calendar = { ...calendar, revision: 23 }
          throw new TypeError('Synthetic committed transaction with a lost first receipt')
        }
        return Response.json(submission)
      }
      return confirmations(path, init)
    })
    const events = userEvent.setup()
    mount()
    await review(events); await execute(events)
    await screen.findByRole('button', { name: '重发同一正式提交请求' })
    const original = writes().find(item => item.path.endsWith('/submissions'))!
    expect(savedOperation()).toEqual({
      version: 1, scope, plan_id: planId, idempotency_key: new Headers(original.init?.headers).get('Idempotency-Key'),
      request: body(original), submission_id: null,
    })
    cleanup(); queryClient.clear()
    queryClient.setQueryData(['session'], fixtureUser)
    mount()
    await screen.findByText('计划版本 1 · 模拟来源标记保留')
    const recover = await screen.findByRole('button', { name: '重发保存的原提交请求' })
    await waitFor(() => expect(recover).toBeEnabled())
    expect(attempts).toBe(1)
    expect(screen.queryByText('正式资源已创建 · 原提交结果')).not.toBeInTheDocument()
    await events.click(recover)
    await screen.findByText('正式资源已创建 · 原提交结果')
    const commands = writes().filter(item => item.path.endsWith('/submissions'))
    expect(commands).toHaveLength(2)
    expect(commands[1].init?.body).toBe(original.init?.body)
    expect(body(commands[1]).binding.plan_revision).toBe(0)
    expect(new Headers(commands[1].init?.headers).get('Idempotency-Key')).toBe(new Headers(original.init?.headers).get('Idempotency-Key'))
    expect(writes().filter(item => item.path.endsWith('/confirmations'))).toHaveLength(1)
    expect(screen.getByText(/原事务提交日历版本 5/)).toBeVisible()
    expect(screen.getByText(/当前读取版本 23/)).toBeVisible()
    expect(screen.getByRole('link', { name: '查看已创建学习任务' })).toHaveAttribute('href', `/learning/tasks/${taskId}`)
    expect(savedOperation().submission_id).toBe(submissionId)
  })

  it.each(['EXPIRED', 'INVALIDATED'] as const)('leaves a cold failed result and %s confirmation together before starting a new review', async state => {
    confirmation = fixtureConfirmation(plan, { state })
    submission = fixtureSubmission({ state: 'FAILED', problem: 'PLAN_NOT_SCHEDULABLE' })
    fetcher()
    const events = userEvent.setup()
    mount(`${plansBase}/${planId}?confirmation=${confirmationId}&submission=${submissionId}`)
    await screen.findByText('正式写入失败，未声明已创建资源')
    await events.click(screen.getByRole('button', { name: '重新核对并开始新的版本审核' }))
    await waitFor(() => expect(screen.queryByText('计划、上下文或状态编号无效，未读取私有内容。')).not.toBeInTheDocument())
    expect(await screen.findByRole('button', { name: '获取服务端确认（尚不执行）' })).toBeVisible()
    expect(screen.queryByRole('region', { name: '持久提交结果' })).not.toBeInTheDocument()
    expect(screen.getByRole('checkbox', { name: /我已逐项审核内容/ })).not.toBeChecked()
    expect(writes()).toHaveLength(0)
  })

  it('does not refetch an empty confirmation when an old review refresh finishes after clearing its status identifiers', async () => {
    let holdSnapshot = false
    let release!: (response: Response) => void
    confirmation = fixtureConfirmation(plan, { state: 'EXPIRED' })
    submission = fixtureSubmission({ state: 'FAILED', problem: 'CONFIRMATION_EXPIRED' })
    fetcher(path => holdSnapshot && path === `/api/plans/${planId}`
      ? new Promise<Response>(resolve => { release = resolve }) : null)
    const events = userEvent.setup()
    mount(`${plansBase}/${planId}?confirmation=${confirmationId}&submission=${submissionId}`)
    await screen.findByText('正式写入失败，未声明已创建资源')
    holdSnapshot = true
    await events.click(screen.getByRole('button', { name: '重新核对并开始新的版本审核' }))
    await waitFor(() => expect(release).toBeDefined())
    await waitFor(() => expect(screen.queryByRole('region', { name: '持久提交结果' })).not.toBeInTheDocument())
    await act(async () => release(Response.json(plan)))
    await waitFor(() => expect(screen.getByRole('button', { name: '刷新审核快照' })).toBeEnabled())
    expect(requests.filter(item => item.path.includes('/confirmations/')).map(item => item.path)).toEqual([
      `/api/plans/${planId}/confirmations/${confirmationId}`,
    ])
    expect(writes()).toHaveLength(0)
  })

  it.each(['refresh', 'edit'] as const)('requires fresh rejection consent before replacing a 409 intent after a newer draft %s', async mode => {
    let attempts = 0
    fetcher((path, init) => {
      if (path.endsWith('/reject') && init?.method === 'POST') {
        attempts++
        if (attempts === 1) {
          plan = { ...plan, revision: 1, binding: { ...plan.binding, plan_revision: 1 } }
          return apiError(409, 'PLAN_REVISION_CONFLICT', '合成拒绝版本冲突。')
        }
        plan = { ...plan, state: 'REJECTED', can_confirm: false, revision: plan.revision + 1,
          binding: { ...plan.binding, plan_revision: plan.revision + 1 } }
        return Response.json(plan)
      }
      if (path === `/api/plans/${planId}` && init?.method === 'PUT') {
        plan = { ...plan, items: body({ init }).items, revision: 2, binding: { ...plan.binding, plan_revision: 2 } }
        return Response.json(plan)
      }
      return null
    })
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('checkbox', { name: '拒绝这份草稿，不创建正式资源' }))
    await events.click(screen.getByRole('button', { name: '确认拒绝草稿' }))
    await screen.findByText('合成拒绝版本冲突。')
    await events.click(screen.getByRole('button', { name: '刷新审核快照' }))
    await screen.findByText('计划版本 1 · 模拟来源标记保留')
    if (mode === 'edit') {
      await events.click(screen.getByRole('button', { name: '编辑任务与安排' }))
      await events.type(screen.getByLabelText('任务名称'), ' 新审核内容')
      await events.click(screen.getByRole('checkbox', { name: /明确采用当前日历版本/ }))
      await events.click(screen.getByRole('button', { name: '保存草稿，不执行' }))
      await screen.findByText('计划版本 2 · 模拟来源标记保留')
    }
    expect(screen.getByRole('button', { name: '确认拒绝草稿' })).toBeDisabled()
    await events.click(await screen.findByRole('button', { name: '采用当前版本重新准备拒绝' }))
    expect(screen.getByRole('checkbox', { name: '拒绝这份草稿，不创建正式资源' })).not.toBeChecked()
    expect(screen.getByRole('button', { name: '确认拒绝草稿' })).toBeDisabled()
    expect(attempts).toBe(1)
    await events.click(screen.getByRole('checkbox', { name: '拒绝这份草稿，不创建正式资源' }))
    await events.click(screen.getByRole('button', { name: '确认拒绝草稿' }))
    await screen.findByRole('heading', { name: '已拒绝 · 未执行' })
    expect(writes().filter(item => item.path.endsWith('/reject')).map(body)).toEqual([
      { revision: 0 }, { revision: mode === 'edit' ? 2 : 1 },
    ])
  })

  it('retains the original uncertain rejection after a newer draft read instead of offering a new intent', async () => {
    fetcher((path, init) => {
      if (path.endsWith('/reject') && init?.method === 'POST') {
        plan = { ...plan, revision: 1, binding: { ...plan.binding, plan_revision: 1 } }
        return apiError(503, 'DEPENDENCY_UNAVAILABLE', '合成拒绝回执不确定。')
      }
      return null
    })
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('checkbox', { name: '拒绝这份草稿，不创建正式资源' }))
    await events.click(screen.getByRole('button', { name: '确认拒绝草稿' }))
    await screen.findByText('合成拒绝回执不确定。')
    await events.click(screen.getByRole('button', { name: '刷新审核快照' }))
    await screen.findByText('计划版本 1 · 模拟来源标记保留')
    expect(screen.queryByRole('button', { name: '采用当前版本重新准备拒绝' })).not.toBeInTheDocument()
    await events.click(screen.getByRole('button', { name: '重发同一拒绝请求' }))
    await waitFor(() => expect(writes()).toHaveLength(2))
    expect(writes().map(body)).toEqual([{ revision: 0 }, { revision: 0 }])
    expect(screen.getByRole('button', { name: '确认拒绝草稿' })).toBeDisabled()
  })

  it.each(['PROCESSING', 'FAILED'] as const)('restores a known %s status from minimal metadata without another submission or confirmation', async state => {
    fetcher((path, init) => {
      if (path.endsWith('/submissions') && init?.method === 'POST') {
        submission = fixtureSubmission({ state, problem: state === 'FAILED' ? 'PLAN_NOT_SCHEDULABLE' : null })
        return Response.json(submission, { status: state === 'PROCESSING' ? 202 : 200 })
      }
      return confirmations(path, init)
    })
    const events = userEvent.setup()
    mount()
    await review(events); await execute(events)
    const text = state === 'PROCESSING' ? '正式写入处理中，尚未完成' : '正式写入失败，未声明已创建资源'
    await screen.findByText(text)
    expect(savedOperation().submission_id).toBe(submissionId)
    const before = requests.length
    cleanup(); queryClient.clear(); queryClient.setQueryData(['session'], fixtureUser)
    mount()
    await screen.findByText(text)
    expect(requests.slice(before).some(item => item.path === `/api/plan-submissions/${submissionId}`)).toBe(true)
    expect(writes().filter(item => item.path.endsWith('/submissions'))).toHaveLength(1)
    expect(writes().filter(item => item.path.endsWith('/confirmations'))).toHaveLength(1)
    expect(screen.queryByText('正式资源已创建 · 原提交结果')).not.toBeInTheDocument()
  })

  it('can explicitly leave a verified failed saved submission without mislabelling a new review as a replay', async () => {
    fetcher((path, init) => {
      if (path.endsWith('/submissions') && init?.method === 'POST') {
        submission = fixtureSubmission({ state: 'FAILED', problem: 'CONFIRMATION_INVALIDATED' })
        confirmation = { ...confirmation, state: 'INVALIDATED' }
        return Response.json(submission)
      }
      return confirmations(path, init)
    })
    const events = userEvent.setup()
    mount()
    await review(events); await execute(events)
    await screen.findByText('正式写入失败，未声明已创建资源')
    cleanup(); queryClient.clear(); queryClient.setQueryData(['session'], fixtureUser)
    mount()
    await screen.findByText('状态：已失效')
    await screen.findByText('正式写入失败，未声明已创建资源')
    expect(savedOperation()).not.toBeNull()
    await events.click(await screen.findByRole('button', { name: '重新核对并开始新的版本审核' }))
    await waitFor(() => expect(screen.queryByRole('region', { name: '原提交恢复' })).not.toBeInTheDocument())
    expect(savedOperation()).toBeNull()
    expect(screen.queryByRole('region', { name: '持久提交结果' })).not.toBeInTheDocument()
    expect(screen.getByRole('checkbox', { name: /我已逐项审核内容/ })).not.toBeChecked()
    expect(writes()).toHaveLength(2)
  })

  it('preserves the original request but not a late receipt after leaving, then clears it when the session changes away from plans', async () => {
    let release!: (response: Response) => void
    let signal: AbortSignal | undefined
    fetcher((path, init) => {
      if (path.endsWith('/submissions') && init?.method === 'POST') {
        signal = init.signal ?? undefined
        return new Promise<Response>(resolve => { release = resolve })
      }
      return confirmations(path, init)
    })
    const events = userEvent.setup()
    mount()
    await review(events); await execute(events)
    await waitFor(() => expect(release).toBeDefined())
    const original = savedOperation()
    expect(original).not.toBeNull()
    await events.click(screen.getByRole('link', { name: '离开审核页' }))
    await screen.findByText('页面不存在')
    await act(async () => release(Response.json(completedSubmission())))
    expect(signal?.aborted).toBe(true)
    expect(savedOperation()).toEqual(original)
    expect(savedOperation().submission_id).toBeNull()
    await act(async () => setSession({ ...fixtureUser, id: '11111111-1111-4111-8111-111111111112' }))
    expect(savedOperation()).toBeNull()
    expect(writes()).toHaveLength(2)
  })

  it('clears saved metadata on an actual source tombstone before a delayed submission receipt can return', async () => {
    let deleted = false
    let release!: (response: Response) => void
    fetcher((path, init) => {
      if (path.endsWith('/submissions') && init?.method === 'POST') return new Promise<Response>(resolve => { release = resolve })
      if (deleted && path === `/api/plans/${planId}`) return apiError(404, 'PLAN_SOURCE_UNAVAILABLE', '合成来源墓碑。')
      return confirmations(path, init)
    })
    const events = userEvent.setup()
    mount()
    await review(events); await execute(events)
    await waitFor(() => expect(release).toBeDefined())
    expect(savedOperation()).not.toBeNull()
    deleted = true
    await act(async () => { await queryClient.invalidateQueries({ queryKey: planKeys.plan(scope, planId), exact: true }) })
    await screen.findByText('合成来源墓碑。')
    expect(savedOperation()).toBeNull()
    await act(async () => release(Response.json(completedSubmission())))
    expect(savedOperation()).toBeNull()
    expect(screen.queryByText(plan.items[0].title)).not.toBeInTheDocument()
    expect(screen.queryByText('正式资源已创建 · 原提交结果')).not.toBeInTheDocument()
    expect(queryClient.getQueryCache().getAll().some(query => query.queryKey[0] === 'plans')).toBe(false)
  })

  it.each(['wrong-context', 'unsafe-url', 'changed-binding'] as const)('refuses %s recovery metadata without reconstructing an intent or reading an unverified status', async kind => {
    fetcher((path, init) => path.endsWith('/submissions') && init?.method === 'POST'
      ? Promise.reject(new TypeError('Synthetic missing receipt')) : confirmations(path, init))
    const events = userEvent.setup()
    mount()
    await review(events); await execute(events)
    await screen.findByRole('button', { name: '重发同一正式提交请求' })
    const record = savedOperation()
    if (kind === 'wrong-context') record.scope.interview = '88888888-8888-4888-8888-888888888887'
    if (kind === 'unsafe-url') record.result_url = 'https://invalid.example/private-status'
    if (kind === 'changed-binding') record.request.binding.actions_sha256 = 'a'.repeat(64)
    window.sessionStorage.setItem(recoveryKey, JSON.stringify(record))
    cleanup(); queryClient.clear(); queryClient.setQueryData(['session'], fixtureUser)
    const before = requests.length
    mount()
    await screen.findByText(kind === 'wrong-context' ? '保存的原提交操作与当前账号或计划上下文不匹配，未恢复或重发。'
      : kind === 'unsafe-url' ? '保存的原提交操作无法校验，未恢复或重发，也不会替换它另建提交。请保留原结果地址核对。'
        : '确认与保存的原提交绑定不一致，不能重发。')
    expect(screen.getByRole('button', { name: '提交正式计划' })).toBeDisabled()
    expect(requests.slice(before).some(item => item.path.startsWith('/api/plan-submissions/') || item.path.startsWith('http'))).toBe(false)
    expect(writes()).toHaveLength(2)
    if (kind !== 'changed-binding') {
      expect(requests.slice(before).some(item => item.path.includes('/confirmations/'))).toBe(false)
    } else expect(screen.getByRole('button', { name: '重发保存的原提交请求' })).toBeDisabled()
  })

  it('fails closed before sending when recovery metadata cannot be saved, then explicitly retries the frozen request', async () => {
    fetcher((path, init) => {
      if (path.endsWith('/submissions') && init?.method === 'POST') {
        submission = completedSubmission()
        return Response.json(submission)
      }
      return confirmations(path, init)
    })
    const events = userEvent.setup()
    mount()
    await review(events)
    const storage = vi.spyOn(Storage.prototype, 'setItem').mockImplementation(() => { throw new DOMException('Synthetic full storage', 'QuotaExceededError') })
    await execute(events)
    await screen.findByText(/无法保存原提交操作/)
    expect(writes().filter(item => item.path.endsWith('/submissions'))).toHaveLength(0)
    storage.mockRestore()
    await events.click(screen.getByRole('button', { name: '重发同一正式提交请求' }))
    await screen.findByText('正式资源已创建 · 原提交结果')
    expect(writes().filter(item => item.path.endsWith('/submissions'))).toHaveLength(1)
    expect(savedOperation().idempotency_key).toBe(confirmationId)
  })

  it('keeps the original saved binding and key when explicit recovery receives a 409 against a newer draft', async () => {
    let attempts = 0
    fetcher((path, init) => {
      if (path.endsWith('/submissions') && init?.method === 'POST') {
        attempts++
        if (attempts === 1) {
          plan = { ...plan, revision: 1, binding: { ...plan.binding, plan_revision: 1, actions_sha256: '9'.repeat(64) } }
          confirmation = { ...confirmation, state: 'INVALIDATED' }
          throw new TypeError('Synthetic missing receipt')
        }
        return apiError(409, 'PLAN_REVISION_CONFLICT', '合成原提交绑定已过期。')
      }
      return confirmations(path, init)
    })
    const events = userEvent.setup()
    mount()
    await review(events); await execute(events)
    await screen.findByRole('button', { name: '重发同一正式提交请求' })
    const original = savedOperation()
    cleanup(); queryClient.clear(); queryClient.setQueryData(['session'], fixtureUser)
    mount()
    await screen.findByText('状态：已失效')
    const recover = await screen.findByRole('button', { name: '重发保存的原提交请求' })
    await waitFor(() => expect(recover).toBeEnabled())
    await events.click(recover)
    await screen.findByText('合成原提交绑定已过期。')
    expect(savedOperation()).toEqual(original)
    expect(screen.getByText('计划版本 1 · 模拟来源标记保留')).toBeVisible()
    expect(screen.queryByRole('button', { name: '重新核对并开始新的版本审核' })).not.toBeInTheDocument()
    await events.click(screen.getByRole('button', { name: '重发同一正式提交请求' }))
    await waitFor(() => expect(attempts).toBe(3))
    const commands = writes().filter(item => item.path.endsWith('/submissions'))
    expect(commands.every(item => item.init?.body === commands[0].init?.body)).toBe(true)
    expect(commands.every(item => new Headers(item.init?.headers).get('Idempotency-Key') === original.idempotency_key)).toBe(true)
    expect(writes().filter(item => item.path.endsWith('/confirmations'))).toHaveLength(1)
  })
})
