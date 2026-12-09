import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { focusManager, QueryClientProvider } from '@tanstack/react-query'
import { Link, MemoryRouter, Outlet, Route, Routes } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AnalysisDetailPage, CreateAnalysisPage, InterviewAnalysesPage } from './AnalysisPages'
import type { Analysis, CreateAnalysis } from '../../api/analyses'
import { apiError } from '../../test/fixtures'
import { queryClient, setSession, useSession } from '../../session'
import { analysisKeys, useAnalysisCommand } from './state'
import {
  fixtureActionId, fixtureApplication, fixtureAsset, fixtureBase, fixtureCapabilities, fixtureEvidence, fixtureHistory,
  fixtureInput, fixtureInterview, fixtureProposals, fixtureReport, fixtureRun, fixtureRunId, fixtureUser, fixtureEvent,
} from './fixtures'

let run: Analysis
let capabilities = fixtureCapabilities
let application = fixtureApplication
let evidence = fixtureEvidence
let requests: { path: string; init?: RequestInit }[]
let streams: { controller: ReadableStreamDefaultController<Uint8Array>; signal: AbortSignal; cancelled: boolean }[]

beforeEach(() => {
  queryClient.clear(); setSession(fixtureUser)
  run = fixtureRun(); capabilities = structuredClone(fixtureCapabilities)
  application = structuredClone(fixtureApplication); evidence = structuredClone(fixtureEvidence); requests = []
  streams = []
})
afterEach(() => { cleanup(); setSession(null); queryClient.clear(); focusManager.setFocused(undefined) })

function SessionLayout() {
  const session = useSession()
  return session.data ? <Outlet context={session.data} /> : <p>合成登录边界</p>
}
function mount(path = `${fixtureBase}/${fixtureRunId}`, nextPath?: string) {
  return render(<QueryClientProvider client={queryClient}><MemoryRouter initialEntries={[path]}>
    <Link to="/away">离开复盘</Link>
    {nextPath && <Link to={nextPath}>进入另一面试上下文</Link>}
    <Routes><Route element={<SessionLayout />}>
      <Route path="/applications/:id/interviews/:interview/analyses" element={<InterviewAnalysesPage />} />
      <Route path="/applications/:id/interviews/:interview/analyses/new" element={<CreateAnalysisPage />} />
      <Route path="/applications/:id/interviews/:interview/analyses/:analysis" element={<AnalysisDetailPage />} />
      <Route path="/away" element={<p>已离开复盘</p>} />
    </Route></Routes>
  </MemoryRouter></QueryClientProvider>)
}
function base(path: string, init?: RequestInit): Response | null {
  const url = new URL(path, 'http://localhost')
  if (init?.method && init.method !== 'GET') return null
  if (url.pathname === '/api/auth/csrf') return Response.json({ header_name: 'X-CSRF-TOKEN', token: 'synthetic-token' })
  if (url.pathname === '/api/agents/capabilities') return Response.json(capabilities)
  if (url.pathname === `/api/applications/${application.id}`) return Response.json(application)
  if (url.pathname === `/api/applications/${application.id}/interviews/${fixtureInterview.id}`) return Response.json(fixtureInterview)
  if (url.pathname === `/api${fixtureBase}`) return Response.json({ items: [run], next_cursor: null })
  if (url.pathname === '/api/assets') return Response.json({ items: [fixtureAsset], next_cursor: null })
  if (url.pathname === `/api/assets/${fixtureAsset.id}`) return Response.json(fixtureAsset)
  if (url.pathname === `/api/assets/${fixtureAsset.id}/evidence`) return Response.json({ document: evidence })
  if (url.pathname === `/api/analyses/${fixtureRunId}`) return Response.json(run)
  if (url.pathname === `/api/analyses/${fixtureRunId}/events/stream`) {
    let active: typeof streams[number]
    return new Response(new ReadableStream<Uint8Array>({
      start(controller) {
        active = { controller, signal: init!.signal!, cancelled: false }; streams.push(active)
        controller.enqueue(encodeFrame('ready', { cursor: url.searchParams.get('after') }))
      },
      cancel() { active.cancelled = true },
    }), { headers: { 'Content-Type': 'text/event-stream' } })
  }
  if (url.pathname === `/api/analyses/${fixtureRunId}/history`) return Response.json(fixtureHistory(run))
  if (url.pathname === `/api/analyses/${fixtureRunId}/actions/${fixtureActionId}`) {
    return Response.json({ action: run.actions[0], arguments: { from: fixtureInput.calendar_from, to: fixtureInput.calendar_to,
      duration_minutes: 30, deadline: fixtureInput.calendar_to }, result: fixtureProposals, outdated: run.outdated })
  }
  return null
}
function encodeFrame(type: string, data: unknown, id?: string) {
  return new TextEncoder().encode(`${id ? `id: ${id}\n` : ''}event: ${type}\ndata: ${JSON.stringify(data)}\n\n`)
}
function fetcher(custom?: (path: string, init?: RequestInit) => Response | Promise<Response> | null) {
  vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
    requests.push({ path, init })
    const response = await custom?.(path, init) ?? base(path, init)
    if (response) return response
    throw new Error(`Unexpected analyses request: ${init?.method ?? 'GET'} ${path}`)
  }))
}
const writes = () => requests.filter(item => item.init?.method === 'POST')
async function selectInputs(events: ReturnType<typeof userEvent.setup>, version: string = fixtureEvidence.revision.id) {
  const goal = await screen.findByLabelText('复盘目标')
  await events.clear(goal); await events.type(goal, fixtureInput.goal)
  await events.click(screen.getByRole('checkbox', { name: '我明确采用上述当前上下文版本' }))
  const asset = screen.getByRole('checkbox', { name: /纳入 合成复盘材料/ })
  if (!(asset as HTMLInputElement).checked) await events.click(asset)
  const select = await screen.findByLabelText(`证据版本 · ${fixtureAsset.file_name}`)
  await waitFor(() => expect(select).toBeEnabled())
  await events.selectOptions(select, version)
  fireEvent.change(screen.getByLabelText('范围开始'), { target: { value: '2026-12-04T09:00' } })
  fireEvent.change(screen.getByLabelText('范围结束'), { target: { value: '2026-12-11T09:00' } })
}
const consent = () => screen.getByRole('checkbox', { name: /我确认这是确定性模拟/ })
function enableProtocol() {
  capabilities = { ...fixtureCapabilities, real_provider_enabled: true, image_inspection_supported: true, provider_mode: 'LOOPBACK',
    provider_policy: { mode: 'LOOPBACK', policy_id: `openai-${'a'.repeat(40)}` } }
}
function enableDmx(blocked = false, mode: 'LOOPBACK' | 'EXTERNAL' = 'LOOPBACK') {
  capabilities = { ...fixtureCapabilities, usage_reconciliation_required: blocked,
    dmxapi: { mode, configured: true, enabled: !blocked, model_version: 'dmxapi-review-v1', model: mode === 'EXTERNAL' ? 'qwen-plus' : 'synthetic-chat-model',
      currency: 'CNY', policy: { mode, policy_id: `dmxapi-${(mode === 'EXTERNAL' ? 'e' : 'd').repeat(40)}` },
      unavailable_reason: blocked ? 'RECOVERY_USAGE_RECONCILIATION_REQUIRED' : null } }
}

describe('persistent simulated analyses', () => {
  it.each(['LOOPBACK', 'EXTERNAL'] as const)('creates a text-only DMX %s request with distinct consent and never upgrades the original uncertain intent', async mode => {
    enableDmx(false, mode)
    evidence = { ...evidence, revision: { ...evidence.revision, processor_version: 'openai-file-v1' } }
    const policy = capabilities.dmxapi.policy
    fetcher((path, init) => {
      if (path === '/api/analyses' && init?.method === 'POST') {
        const original = fixtureRun()
        run = { ...original, model_version: 'dmxapi-review-v1', simulated: mode === 'LOOPBACK',
          job: { ...original.job, processor_version: 'dmxapi-review-v1' },
          report: { ...fixtureReport, model_version: 'dmxapi-review-v1', simulated: mode === 'LOOPBACK' },
          usage: { currency: 'CNY', limit_micros: 1_000_000, settled_micros: mode === 'LOOPBACK' ? 75 : 0,
            reserved_micros: 0, unknown_micros: mode === 'EXTERNAL' ? 300_000 : 0,
            remaining_micros: mode === 'EXTERNAL' ? 700_000 : 999925, calls: 1, call_limit: 8 } }
        return writes().length === 1 ? apiError(502, 'SYNTHETIC_RECEIPT_LOST', '合成复盘回执暂不可用。') : Response.json(run)
      }
      return null
    })
    const events = userEvent.setup()
    mount(`${fixtureBase}/new`)
    await selectInputs(events)
    await events.selectOptions(screen.getByLabelText('复盘处理方式'), 'DMXAPI')
    expect(screen.getByText(/不附带图片、PDF 或音频原件/)).toBeVisible()
    await events.click(screen.getByRole('button', { name: '创建协议复盘' }))
    expect(writes()).toHaveLength(0)
    await events.click(screen.getByRole('checkbox', { name: mode === 'LOOPBACK'
      ? /我明确同意向本机协议桩发送上述输入/ : /我明确同意向已批准的 DMXAPI qwen-plus 服务发送上述文字/ }))
    await events.click(screen.getByRole('button', { name: '创建协议复盘' }))
    await screen.findByText('合成复盘回执暂不可用。')
    enableDmx(true, mode)
    await act(async () => { await queryClient.invalidateQueries({ queryKey: analysisKeys.all(fixtureUser.id) }) })
    await screen.findByText('恢复后的费用账本完整性未确认')
    await events.click(screen.getByRole('button', { name: '重发同一请求' }))
    await screen.findByRole('heading', { name: '协议报告已保存' })
    expect(writes()).toHaveLength(2)
    const [first, second] = writes()
    expect(JSON.parse(String(first.init?.body))).toEqual({ application_id: application.id, interview_id: fixtureInterview.id,
      provider: 'DMXAPI', real_acknowledged: true, provider_consent: policy, scenario: 'SUCCESS',
      input: { ...fixtureInput, calendar_from: '2026-12-04T09:00:00+08:00', calendar_to: '2026-12-11T09:00:00+08:00' } })
    expect(second.init?.body).toBe(first.init?.body)
    expect(new Headers(second.init?.headers).get('Idempotency-Key')).toBe(new Headers(first.init?.headers).get('Idempotency-Key'))
    expect(screen.getByText(/单位 CNY/)).toBeVisible()
    expect(screen.queryByText('服务端剩余额度')).not.toBeInTheDocument()
  })

  it('keeps restored CNY history visible but prevents new continuation even when the demo channel is disabled', async () => {
    enableDmx(true)
    capabilities.demo_enabled = false
    const original = fixtureRun({ state: 'WAITING_INPUT' })
    run = { ...original, model_version: 'dmxapi-review-v1', job: { ...original.job, processor_version: 'dmxapi-review-v1' },
      usage: { currency: 'CNY', limit_micros: 1_000_000, settled_micros: 75, reserved_micros: 0, unknown_micros: 67584,
        remaining_micros: 932341, calls: 2, call_limit: 8 } }
    fetcher()
    mount()
    await screen.findByText('费用待核对 · 不可继续协议调用')
    expect(screen.getByText('已知 · 已结算').parentElement).toHaveTextContent('0.000075')
    expect(screen.getByText('未知 · 仍占额度').parentElement).toHaveTextContent('0.067584')
    expect(screen.getByRole('button', { name: '明确补充输入' })).toBeDisabled()
    expect(screen.queryByText('服务端剩余额度')).not.toBeInTheDocument()
    expect(writes()).toHaveLength(0)
  })

  it('shows the unverified external DMX gate without accessing a credential or silently enabling that choice', async () => {
    enableDmx()
    capabilities.dmxapi = { ...capabilities.dmxapi, mode: 'EXTERNAL', enabled: false, policy: null, unavailable_reason: 'CONTRACT_UNVERIFIED' }
    fetcher()
    mount(`${fixtureBase}/new`)
    await screen.findByText(/DMXAPI 真实计费契约尚未确认/)
    expect(screen.getByRole('option', { name: /DMXAPI 文字/ })).toBeDisabled()
    expect(writes()).toHaveLength(0)
    expect(requests.some(item => /keychain|credential/.test(item.path))).toBe(false)
  })

  it('invalidates protocol consent on a restoration gate without a mode or price-policy change', async () => {
    enableProtocol()
    fetcher()
    const events = userEvent.setup()
    mount(`${fixtureBase}/new`)
    await selectInputs(events)
    await events.selectOptions(screen.getByLabelText('复盘处理方式'), 'OPENAI')
    const acknowledged = () => screen.getByRole('checkbox', { name: /我明确同意向本机协议桩发送上述输入/ })
    await events.click(acknowledged())
    capabilities = { ...capabilities, real_provider_enabled: false, image_inspection_supported: false, usage_reconciliation_required: true }
    await act(async () => { await queryClient.invalidateQueries({ queryKey: analysisKeys.all(fixtureUser.id) }) })
    await screen.findByText('恢复后的费用账本完整性未确认')
    expect(acknowledged()).not.toBeChecked()
    expect(screen.getByRole('button', { name: '创建协议复盘' })).toBeDisabled()
    expect(writes()).toHaveLength(0)
    await events.selectOptions(screen.getByLabelText('复盘处理方式'), 'DEMO')
    expect(screen.getByRole('button', { name: '创建持久模拟复盘' })).toBeEnabled()
    expect(writes()).toHaveLength(0)
  })

  it.each(['COMPLETED', 'CANCELLED', 'WAITING_INPUT'] as const)('shows restored USD history without new fee admission for a %s run', async state => {
    enableProtocol()
    capabilities = { ...capabilities, real_provider_enabled: false, image_inspection_supported: false, usage_reconciliation_required: true }
    const original = fixtureRun({ state })
    run = { ...original, model_version: 'openai-review-v1', job: { ...original.job, processor_version: 'openai-review-v1' },
      report: original.report ? { ...original.report, model_version: 'openai-review-v1' } : null,
      usage: { currency: 'USD', limit_micros: 1_000_000, settled_micros: 51, unknown_micros: 49152, reserved_micros: 0,
        remaining_micros: 950797, calls: 2, call_limit: 8 } }
    fetcher()
    mount()
    await screen.findByText('费用待核对 · 不可继续协议调用')
    expect(screen.getByText('已知 · 已结算').parentElement).toHaveTextContent('0.000051')
    expect(screen.getByText('未知 · 仍占额度').parentElement).toHaveTextContent('0.049152')
    expect(screen.queryByText('服务端剩余额度')).not.toBeInTheDocument()
    expect(screen.getByText(/上述历史数字只代表备份内记录/)).toBeVisible()
    if (state === 'COMPLETED') expect(screen.getByRole('heading', { name: '协议报告已保存' })).toBeVisible()
    else expect(screen.getByRole('button', { name: state === 'CANCELLED' ? '重试本次复盘' : '明确补充输入' })).toBeDisabled()
    expect(writes()).toHaveLength(0)
  })

  it('keeps USD history nonspendable while the current accounting capability cannot be read', async () => {
    enableProtocol()
    const original = fixtureRun()
    run = { ...original, model_version: 'openai-review-v1', job: { ...original.job, processor_version: 'openai-review-v1' },
      report: { ...fixtureReport, model_version: 'openai-review-v1' },
      usage: { currency: 'USD', limit_micros: 1_000_000, settled_micros: 51, unknown_micros: 49152, reserved_micros: 0,
        remaining_micros: 950797, calls: 2, call_limit: 8 } }
    fetcher(path => path === '/api/agents/capabilities' ? apiError(503, 'DEPENDENCY_UNAVAILABLE', '合成费用准入读取失败。') : null)
    mount()
    await screen.findByText('合成费用准入读取失败。')
    await screen.findByText('尚未核对 · 不显示可用付费额度')
    expect(screen.queryByText('服务端剩余额度')).not.toBeInTheDocument()
    expect(writes()).toHaveLength(0)
  })

  it('uses the deployment capability and leaves the list readable without offering unavailable creation', async () => {
    capabilities.demo_enabled = false
    fetcher()
    const events = userEvent.setup()
    mount(fixtureBase)
    expect(await screen.findByText(/当前服务未开启复盘处理/)).toBeVisible()
    expect(screen.getByRole('button', { name: /创建复盘 · 尚不可用/ })).toBeDisabled()
    await events.click(await screen.findByRole('link', { name: /查看状态、报告/ }))
    await screen.findByRole('article', { name: '结构化模拟报告' })
    expect(writes()).toHaveLength(0)
    const keys = queryClient.getQueryCache().getAll().map(query => query.queryKey).filter(key => key[0] !== 'session')
    expect(keys.every(key => key[0] === 'analyses' && key[1] === fixtureUser.id)).toBe(true)
  })

  it('requires explicit current versions and consent, and submits only the implemented create input', async () => {
    let submitted: CreateAnalysis | undefined
    fetcher((path, init) => {
      if (path === '/api/analyses' && init?.method === 'POST') {
        submitted = JSON.parse(String(init.body))
        run = fixtureRun({ state: 'QUEUED' })
        return Response.json(run, { status: 202 })
      }
      return null
    })
    const events = userEvent.setup()
    mount(`${fixtureBase}/new`)
    await selectInputs(events)
    await events.click(screen.getByRole('button', { name: '创建持久模拟复盘' }))
    expect(await screen.findByText('请先确认所选处理方式的边界。')).toBeVisible()
    expect(writes()).toHaveLength(0)
    await events.click(consent())
    await events.click(screen.getByRole('button', { name: '创建持久模拟复盘' }))
    await screen.findByRole('heading', { name: '等待执行' })
    expect(submitted).toEqual({ application_id: application.id, interview_id: fixtureInterview.id,
      input: { ...fixtureInput, calendar_from: '2026-12-04T09:00:00+08:00', calendar_to: '2026-12-11T09:00:00+08:00' },
      scenario: 'SUCCESS', demo_acknowledged: true })
    const headers = new Headers(writes()[0].init?.headers)
    expect(headers.get('X-Expected-User')).toBe(fixtureUser.id)
    expect(headers.get('X-CSRF-TOKEN')).toBe('synthetic-token')
    expect(headers.get('Idempotency-Key')).toBeTruthy()
    expect(writes().map(item => item.path)).toEqual(['/api/analyses'])
  })

  it('freezes an uncertain create and replays the same body and idempotency key', async () => {
    fetcher((path, init) => {
      if (path === '/api/analyses' && init?.method === 'POST') {
        if (writes().length === 1) throw new TypeError('Synthetic lost receipt')
        return Response.json(fixtureRun({ state: 'QUEUED' }), { status: 202 })
      }
      return null
    })
    const events = userEvent.setup()
    mount(`${fixtureBase}/new`)
    await selectInputs(events); await events.click(consent())
    await events.click(screen.getByRole('button', { name: '创建持久模拟复盘' }))
    await screen.findByText(/提交可能已保存。输入与幂等编号已冻结/)
    expect(screen.getByLabelText('复盘目标')).toBeDisabled()
    await events.click(screen.getByRole('button', { name: '重发同一请求' }))
    await screen.findByRole('heading', { name: '模拟报告已保存' })
    expect(writes()).toHaveLength(2)
    expect(writes()[1].init?.body).toBe(writes()[0].init?.body)
    expect(new Headers(writes()[1].init?.headers).get('Idempotency-Key')).toBe(new Headers(writes()[0].init?.headers).get('Idempotency-Key'))
  })

  it('clears protocol consent when the displayed mode or pricing policy changes without substituting a new intent', async () => {
    enableProtocol()
    fetcher()
    const events = userEvent.setup()
    mount(`${fixtureBase}/new`)
    await selectInputs(events); await events.click(consent())
    await events.selectOptions(screen.getByLabelText('复盘处理方式'), 'OPENAI')
    const protocolConsent = () => screen.getByRole('checkbox', { name: /我明确同意向本机协议桩发送上述输入/ })
    expect(protocolConsent()).not.toBeChecked()
    await events.click(protocolConsent())
    capabilities = { ...capabilities, provider_mode: 'EXTERNAL',
      provider_policy: { mode: 'EXTERNAL', policy_id: `openai-${'b'.repeat(40)}` } }
    await act(async () => { await queryClient.invalidateQueries({ queryKey: analysisKeys.all(fixtureUser.id) }) })
    await screen.findByText(/已显示配置：EXTERNAL/)
    const externalConsent = () => screen.getByRole('checkbox', { name: /我明确同意向已配置的 OpenAI/ })
    expect(externalConsent()).not.toBeChecked()
    await events.click(screen.getByRole('button', { name: '创建协议复盘' }))
    await screen.findByText('请先确认所选处理方式的边界。')
    expect(writes()).toHaveLength(0)
    await events.click(externalConsent())
    capabilities = { ...capabilities, provider_policy: { mode: 'EXTERNAL', policy_id: `openai-${'c'.repeat(40)}` } }
    await act(async () => { await queryClient.invalidateQueries({ queryKey: analysisKeys.all(fixtureUser.id) }) })
    await waitFor(() => expect(externalConsent()).not.toBeChecked())
    expect(writes()).toHaveLength(0)
  })

  it('keeps the original loopback consent on uncertain replay even after capabilities change to external mode', async () => {
    enableProtocol()
    fetcher((path, init) => {
      if (path === '/api/analyses' && init?.method === 'POST') {
        if (writes().length === 1) throw new TypeError('Synthetic protocol receipt lost')
        return apiError(409, 'PROVIDER_POLICY_CHANGED', '不能升级旧协议同意。')
      }
      return null
    })
    const events = userEvent.setup()
    mount(`${fixtureBase}/new`)
    await selectInputs(events)
    await events.selectOptions(screen.getByLabelText('复盘处理方式'), 'OPENAI')
    await events.click(screen.getByRole('checkbox', { name: /我明确同意向本机协议桩发送上述输入/ }))
    await events.click(screen.getByRole('button', { name: '创建协议复盘' }))
    await screen.findByText(/提交可能已保存。输入与幂等编号已冻结/)
    capabilities = { ...capabilities, provider_mode: 'EXTERNAL',
      provider_policy: { mode: 'EXTERNAL', policy_id: `openai-${'b'.repeat(40)}` } }
    await act(async () => { await queryClient.invalidateQueries({ queryKey: analysisKeys.all(fixtureUser.id) }) })
    await screen.findByText(/已显示配置：EXTERNAL/)
    expect(screen.getByLabelText('复盘处理方式')).toBeDisabled()
    await events.click(screen.getByRole('button', { name: '重发同一请求' }))
    await screen.findByText('不能升级旧协议同意。')
    expect(writes()).toHaveLength(2)
    expect(writes()[1].init?.body).toBe(writes()[0].init?.body)
    expect(new Headers(writes()[1].init?.headers).get('Idempotency-Key')).toBe(new Headers(writes()[0].init?.headers).get('Idempotency-Key'))
    expect(JSON.parse(String(writes()[1].init?.body)).provider_consent).toEqual({ mode: 'LOOPBACK', policy_id: `openai-${'a'.repeat(40)}` })
  })

  it('retains a conflicted draft without rebasing, then requires explicit new source and context selection', async () => {
    fetcher((path, init) => {
      if (path === '/api/analyses' && init?.method === 'POST') {
        application = { ...application, version: 4 }
        evidence = { ...evidence, current_version: 3, revision: { ...evidence.revision,
          id: '88888888-8888-4888-8888-888888888889', version: 3 } }
        return apiError(409, 'AGENT_SOURCE_OUTDATED', '合成来源已经更新。')
      }
      return null
    })
    const events = userEvent.setup()
    mount(`${fixtureBase}/new`)
    await selectInputs(events); await events.click(consent())
    await events.click(screen.getByRole('button', { name: '创建持久模拟复盘' }))
    await screen.findByText('合成来源已经更新。')
    expect(writes()).toHaveLength(1)
    expect(screen.getByLabelText('复盘目标')).toHaveValue(fixtureInput.goal)
    expect(screen.getByRole('button', { name: '创建持久模拟复盘' })).toBeDisabled()
    await events.click(screen.getByRole('button', { name: '核对后重新选择来源与版本' }))
    await screen.findByText(/读取到的版本：投递 4/)
    expect(screen.getByRole('checkbox', { name: '我明确采用上述当前上下文版本' })).not.toBeChecked()
    expect(screen.getByLabelText(`证据版本 · ${fixtureAsset.file_name}`)).toHaveValue('')
    expect(screen.getByLabelText('复盘目标')).toHaveValue(fixtureInput.goal)
    expect(writes()).toHaveLength(1)
  })

  it('treats a deliberately missing required revision as waiting and resumes with explicit changed input', async () => {
    run = fixtureRun({ state: 'WAITING_INPUT' })
    run.input.content_json = JSON.stringify({ ...fixtureInput, sources: [{ asset_id: fixtureAsset.id, revision_id: null, required: true }] })
    let body: unknown
    fetcher((path, init) => {
      if (path.endsWith('/resume') && init?.method === 'POST') {
        body = JSON.parse(String(init.body)); run = fixtureRun({ state: 'QUEUED', version: 25 })
        return Response.json(run, { status: 202 })
      }
      return null
    })
    const events = userEvent.setup()
    mount()
    await screen.findByText('等待你的补充，不是在持续运行')
    expect(screen.queryByRole('button', { name: '暂停实时更新' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '重试本次复盘' })).not.toBeInTheDocument()
    expect(writes()).toHaveLength(0)
    await events.click(screen.getByRole('button', { name: '明确补充输入' }))
    expect(await screen.findByLabelText(`证据版本 · ${fixtureAsset.file_name}`)).toHaveValue('')
    await selectInputs(events); await events.click(consent())
    await events.click(screen.getByRole('button', { name: '提交补充输入' }))
    await screen.findByRole('heading', { name: '等待执行' })
    expect(body).toEqual({ version: 24, demo_acknowledged: true,
      input: { ...fixtureInput, calendar_from: '2026-12-04T09:00:00+08:00', calendar_to: '2026-12-11T09:00:00+08:00' } })
  })

  it('renders version-bound sections, historical warnings and actual read-only proposals without formal writes', async () => {
    run = fixtureRun({ outdated: true, outdated_reasons: [`EVIDENCE_REVISION_CHANGED:${fixtureAsset.id}`] })
    fetcher()
    const events = userEvent.setup()
    mount()
    const report = await screen.findByRole('article', { name: '结构化模拟报告' })
    expect(within(report).getByRole('heading', { name: '观察 · 仅限所选模拟证据' })).toBeVisible()
    expect(within(report).getByRole('heading', { name: '推断 · 不等同于事实' })).toBeVisible()
    expect(within(report).getByRole('heading', { name: /建议 \/ 候选练习/ })).toBeVisible()
    expect(screen.getByText('来源已过期 · 下方仅为历史快照')).toBeVisible()
    const reference = within(report).getAllByRole('link')[0]
    const url = new URL(reference.getAttribute('href')!, 'http://localhost')
    expect(url.searchParams.get('asset')).toBe(fixtureAsset.id)
    expect(url.searchParams.get('revision')).toBe(fixtureEvidence.revision.id)
    expect(url.searchParams.get('evidence')).toBe(fixtureEvidence.items[0].id)
    await events.click(screen.getByRole('button', { name: '读取步骤 6 的公开记录' }))
    const proposals = await screen.findByRole('region', { name: '只读候选排程' })
    expect(proposals).toHaveTextContent('基于日历版本 4')
    expect(proposals).toHaveTextContent('Asia/Shanghai')
    expect(proposals).toHaveTextContent('未创建任务、日程或提醒')
    await events.click(screen.getByRole('button', { name: '读取执行历史' }))
    await screen.findByText('执行 1 · 输入第 1 版 · 历史 / 过期快照')
    expect(screen.queryByRole('button', { name: /确认.*(任务|排程|预约)/ })).not.toBeInTheDocument()
    expect(writes()).toHaveLength(0)
  })

  it('shows exhausted and unknown usage without enabling unpermitted retry or resume', async () => {
    run = fixtureRun({ state: 'FAILED', problem: 'BUDGET_EXCEEDED', can_retry: false, can_resume: false,
      usage: { currency: 'DEMO_CREDIT', limit_micros: 8000000, settled_micros: 3000000, reserved_micros: 1000000,
        unknown_micros: 4000000, calls: 8, call_limit: 8, remaining_micros: 0 } })
    fetcher(); mount()
    await screen.findByRole('heading', { name: '本次执行失败' })
    expect(screen.getByText('预算不足。本次运行及账号 / 全局日额度共同约束调用；不会绕过预算继续执行。')).toBeVisible()
    expect(screen.getByText('未知 · 仍占额度').parentElement).toHaveTextContent('4')
    expect(screen.getByText('服务端剩余额度').parentElement).toHaveTextContent('0 / 8')
    expect(screen.queryByRole('button', { name: '重试本次复盘' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '明确补充输入' })).not.toBeInTheDocument()
    expect(screen.queryByRole('article', { name: '结构化模拟报告' })).not.toBeInTheDocument()
  })

  it('keeps the original retry version and key after an uncertain command and accepts only a fresh GET projection', async () => {
    run = fixtureRun({ state: 'CANCELLED', version: 24 })
    fetcher((path, init) => {
      if (path.endsWith('/retry') && init?.method === 'POST') {
        if (writes().length === 1) throw new TypeError('Synthetic timeout')
        run = fixtureRun({ state: 'RUNNING', version: 26 })
        return Response.json(fixtureRun({ state: 'CANCELLED', version: 24 }), { status: 202 })
      }
      return null
    })
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('button', { name: '重试本次复盘' }))
    await events.click(await screen.findByRole('button', { name: '重发同一重试请求' }))
    await screen.findByRole('heading', { name: '正在模拟复盘' })
    expect(screen.getByText('运行数据版本 26 · 输入第 1 版')).toBeVisible()
    expect(writes()).toHaveLength(2)
    expect(writes().every(item => item.init?.body === JSON.stringify({ version: 24 }))).toBe(true)
    expect(new Headers(writes()[0].init?.headers).get('Idempotency-Key')).toBe(new Headers(writes()[1].init?.headers).get('Idempotency-Key'))
  })

  it('does not automatically resubmit a 409 retry with a newer version', async () => {
    run = fixtureRun({ state: 'CANCELLED', version: 24 })
    fetcher((path, init) => {
      if (path.endsWith('/retry') && init?.method === 'POST') {
        run = fixtureRun({ state: 'CANCELLED', version: 25, can_retry: false, outdated: true, outdated_reasons: ['CASE_CONTEXT_CHANGED'] })
        return apiError(409, 'AGENT_SOURCE_OUTDATED', '合成上下文已经变化。')
      }
      return null
    })
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('button', { name: '重试本次复盘' }))
    await screen.findByText('合成上下文已经变化。')
    expect(writes()).toHaveLength(1)
    await events.click(screen.getByRole('button', { name: '核对快照后重新选择操作' }))
    await screen.findByText('运行数据版本 25 · 输入第 1 版')
    expect(screen.queryByRole('button', { name: '重试本次复盘' })).not.toBeInTheDocument()
    expect(writes()).toHaveLength(1)
  })

  it('hides an old report on service failure, exposes recovery, and never substitutes an empty success', async () => {
    let fail = false
    fetcher(path => path === `/api/analyses/${fixtureRunId}` && fail ? apiError(503, 'DEPENDENCY_UNAVAILABLE', '合成服务故障。') : null)
    const events = userEvent.setup()
    mount()
    await screen.findByRole('article', { name: '结构化模拟报告' })
    fail = true
    await events.click(screen.getByRole('button', { name: '刷新运行快照' }))
    await screen.findByText('合成服务故障。')
    expect(screen.queryByRole('article', { name: '结构化模拟报告' })).not.toBeInTheDocument()
    expect(screen.queryByText(/这轮还没有可读的复盘/)).not.toBeInTheDocument()
    fail = false
    await events.click(screen.getByRole('button', { name: '重新加载' }))
    expect(await screen.findByRole('article', { name: '结构化模拟报告' })).toBeVisible()
  })

  it('clears private reports and stops reading when an action is actually rejected as unreadable', async () => {
    fetcher(path => path.includes('/actions/') ? apiError(404, 'NOT_FOUND', '合成来源已删除，动作不可读。') : null)
    const events = userEvent.setup()
    mount()
    await screen.findByRole('article', { name: '结构化模拟报告' })
    await events.click(screen.getByRole('button', { name: '读取步骤 6 的公开记录' }))
    await screen.findByText('合成来源已删除，动作不可读。')
    expect(screen.queryByText(fixtureReport.observations[0].text)).not.toBeInTheDocument()
    expect(queryClient.getQueryCache().getAll().filter(query => query.queryKey[0] === 'analyses')).toHaveLength(0)
  })

  it('does not rehydrate a late snapshot after namespace deletion or window focus', async () => {
    let release!: (response: Response) => void
    let hold = false
    let signal: AbortSignal | undefined
    fetcher((path, init) => {
      if (hold && path === `/api/analyses/${fixtureRunId}`) {
        signal = init?.signal ?? undefined
        return new Promise<Response>(resolve => { release = resolve })
      }
      return null
    })
    const events = userEvent.setup()
    mount()
    await screen.findByRole('article', { name: '结构化模拟报告' })
    hold = true
    await events.click(screen.getByRole('button', { name: '刷新运行快照' }))
    await waitFor(() => expect(release).toBeDefined())
    await act(async () => {
      await queryClient.cancelQueries({ queryKey: analysisKeys.all(fixtureUser.id) })
      queryClient.removeQueries({ queryKey: analysisKeys.all(fixtureUser.id) })
    })
    await screen.findByText(/私有来源已被清除或变为不可读/)
    await act(async () => { release(Response.json(run)); window.dispatchEvent(new Event('focus')) })
    expect(signal?.aborted).toBe(true)
    expect(screen.queryByText(fixtureReport.observations[0].text)).not.toBeInTheDocument()
    expect(queryClient.getQueryCache().getAll().filter(query => query.queryKey[0] === 'analyses')).toHaveLength(0)
  })

  it('aborts a late create on route exit instead of navigating back or populating the cache', async () => {
    let release!: (response: Response) => void
    let signal: AbortSignal | undefined
    fetcher((path, init) => {
      if (path === '/api/analyses' && init?.method === 'POST') {
        signal = init.signal ?? undefined
        return new Promise<Response>(resolve => { release = resolve })
      }
      return null
    })
    const events = userEvent.setup()
    mount(`${fixtureBase}/new`)
    await selectInputs(events); await events.click(consent())
    await events.click(screen.getByRole('button', { name: '创建持久模拟复盘' }))
    await waitFor(() => expect(release).toBeDefined())
    await events.click(screen.getByRole('link', { name: '离开复盘' }))
    await screen.findByText('已离开复盘')
    await act(async () => { release(Response.json(run, { status: 202 })) })
    expect(signal?.aborted).toBe(true)
    expect(screen.getByText('已离开复盘')).toBeVisible()
    expect(requests.some(item => item.path === `/api/analyses/${fixtureRunId}`)).toBe(false)
  })

  it('cannot restore private content after logout while a history read is delayed', async () => {
    let release!: (response: Response) => void
    fetcher(path => path.endsWith('/history') ? new Promise<Response>(resolve => { release = resolve }) : null)
    const events = userEvent.setup()
    mount()
    await screen.findByRole('article', { name: '结构化模拟报告' })
    await events.click(screen.getByRole('button', { name: '读取执行历史' }))
    await waitFor(() => expect(release).toBeDefined())
    await act(async () => setSession(null))
    await screen.findByText('合成登录边界')
    await act(async () => { release(Response.json(fixtureHistory(run))) })
    expect(screen.queryByText(fixtureReport.observations[0].text)).not.toBeInTheDocument()
    expect(queryClient.getQueryCache().getAll().some(query => query.queryKey[0] !== 'session')).toBe(false)
  })

  it('does not render a cross-owner report snapshot', async () => {
    run.input.owner_id = '11111111-1111-4111-8111-111111111112'
    fetcher(); mount()
    await screen.findByText('响应格式不符合接口约定，请重试。')
    expect(screen.queryByRole('article', { name: '结构化模拟报告' })).not.toBeInTheDocument()
  })

  it('requires valid bounded calendar input and at least one required source without sending a command', async () => {
    fetcher()
    const events = userEvent.setup()
    mount(`${fixtureBase}/new`)
    await selectInputs(events); await events.click(consent())
    fireEvent.change(screen.getByLabelText('范围结束'), { target: { value: '2027-03-11T09:00' } })
    await events.click(screen.getByRole('button', { name: '创建持久模拟复盘' }))
    await screen.findByText('候选排程范围的结束须晚于开始，且不超过 62 天。')
    fireEvent.change(screen.getByLabelText('范围结束'), { target: { value: '2026-12-11T09:00' } })
    await events.click(screen.getByRole('checkbox', { name: '此素材为必需输入' }))
    await events.click(screen.getByRole('button', { name: '创建持久模拟复盘' }))
    await screen.findByText('至少选择一项必需素材。')
    expect(writes()).toHaveLength(0)
  })

  it('sends an explicitly missing required evidence version as null, never as use-latest', async () => {
    let submitted: CreateAnalysis | undefined
    fetcher((path, init) => {
      if (path === '/api/analyses' && init?.method === 'POST') {
        submitted = JSON.parse(String(init.body))
        run = fixtureRun({ state: 'WAITING_INPUT' })
        run.input.content_json = JSON.stringify(submitted?.input)
        return Response.json(run, { status: 202 })
      }
      return null
    })
    const events = userEvent.setup()
    mount(`${fixtureBase}/new`)
    await selectInputs(events, 'missing'); await events.click(consent())
    await events.click(screen.getByRole('button', { name: '创建持久模拟复盘' }))
    await screen.findByText('等待你的补充，不是在持续运行')
    expect(submitted?.input.sources).toEqual([{ asset_id: fixtureAsset.id, revision_id: null, required: true }])
    expect(screen.queryByRole('article', { name: '结构化模拟报告' })).not.toBeInTheDocument()
  })

  it('cancels using the captured run version and ignores an older command projection', async () => {
    run = fixtureRun({ state: 'RUNNING', version: 24 })
    fetcher((path, init) => {
      if (path.endsWith('/cancel') && init?.method === 'POST') {
        run = fixtureRun({ state: 'CANCELLED', version: 27 })
        return Response.json(fixtureRun({ state: 'RUNNING', version: 24 }))
      }
      return null
    })
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('button', { name: '取消本次复盘' }))
    await screen.findByRole('heading', { name: '已取消' })
    expect(screen.getByText('运行数据版本 27 · 输入第 1 版')).toBeVisible()
    expect(writes().map(item => [item.path, item.init?.body])).toEqual([[`/api/analyses/${fixtureRunId}/cancel`, '{"version":24}']])
    expect(new Headers(writes()[0].init?.headers).get('Idempotency-Key')).toBeNull()
  })

  it('rejects a regressing GET snapshot instead of replacing a newer result', async () => {
    fetcher()
    const events = userEvent.setup()
    mount()
    await screen.findByRole('article', { name: '结构化模拟报告' })
    run = fixtureRun({ state: 'RUNNING', version: 23 })
    await events.click(screen.getByRole('button', { name: '刷新运行快照' }))
    await screen.findByText('读取到了较旧的运行快照，未覆盖较新内容。请重新核对。')
    expect(screen.queryByRole('heading', { name: '正在模拟复盘' })).not.toBeInTheDocument()
    const cached = queryClient.getQueryData<Analysis>([...analysisKeys.run(fixtureUser.id, application.id, fixtureInterview.id, fixtureRunId), 'snapshot'])
    expect(cached?.version).toBe(24)
  })

  it('clears private results on an actual 401 response and does not retry the read', async () => {
    let unauthorized = false
    fetcher(path => unauthorized && path === `/api/analyses/${fixtureRunId}` ? apiError(401, 'SESSION_CHANGED', '合成账号已变化。') : null)
    const events = userEvent.setup()
    mount()
    await screen.findByRole('article', { name: '结构化模拟报告' })
    unauthorized = true
    await events.click(screen.getByRole('button', { name: '刷新运行快照' }))
    await screen.findByText('合成登录边界')
    expect(queryClient.getQueryCache().getAll().some(query => query.queryKey[0] !== 'session')).toBe(false)
    expect(requests.filter(item => item.path === `/api/analyses/${fixtureRunId}`)).toHaveLength(2)
  })

  it('releases the live stream in background and reconnects snapshot-first without business writes', async () => {
    run = fixtureRun({ state: 'RUNNING' })
    fetcher(); mount()
    await screen.findByText('实时连接已建立')
    const visibility = vi.spyOn(document, 'visibilityState', 'get').mockReturnValue('hidden')
    try {
      fireEvent(document, new Event('visibilitychange'))
      await waitFor(() => expect(streams[0].signal.aborted).toBe(true))
      const reads = requests.filter(item => item.path === `/api/analyses/${fixtureRunId}`).length
      vi.useFakeTimers()
      await act(async () => { await vi.advanceTimersByTimeAsync(60_000) })
      expect(requests.filter(item => item.path === `/api/analyses/${fixtureRunId}`)).toHaveLength(reads)
      vi.useRealTimers()
      visibility.mockReturnValue('visible')
      fireEvent(document, new Event('visibilitychange'))
      await waitFor(() => expect(streams).toHaveLength(2))
      const second = requests.length - 1 - [...requests].reverse().findIndex(item => item.path.includes('/events/stream'))
      expect(requests[second - 1].path).toBe(`/api/analyses/${fixtureRunId}`)
      expect(writes()).toHaveLength(0)
    } finally { visibility.mockRestore() }
  })

  it('uses a phase only to refresh authority and stops on waiting without polling', async () => {
    run = fixtureRun({ state: 'RUNNING' })
    fetcher(); mount()
    await screen.findByText('实时连接已建立')
    run = fixtureRun({ state: 'WAITING_INPUT', version: 25, event_cursor: '41' })
    await act(async () => {
      streams[0].controller.enqueue(encodeFrame('phase', fixtureEvent('41', 'JOB_COMPLETED'), '41'))
      streams[0].controller.enqueue(encodeFrame('end', { cursor: '41', reason: 'TERMINAL' }))
    })
    expect(await screen.findByText('等待你的补充，不是在持续运行')).toBeVisible()
    await waitFor(() => expect(streams[0].cancelled).toBe(true))
    const reads = requests.filter(item => item.path === `/api/analyses/${fixtureRunId}`).length
    vi.useFakeTimers()
    await act(async () => { await vi.advanceTimersByTimeAsync(60_000) })
    expect(requests.filter(item => item.path === `/api/analyses/${fixtureRunId}`)).toHaveLength(reads)
    expect(streams).toHaveLength(1)
    expect(writes()).toHaveLength(0)
  })

  it('makes a history reset visible and reconnects only after the new snapshot cursor', async () => {
    run = fixtureRun({ state: 'RUNNING' })
    let rejected = false
    fetcher(path => {
      if (path.includes('/events/stream') && !rejected) {
        rejected = true
        run = fixtureRun({ state: 'RUNNING', event_cursor: '150' })
        return apiError(409, 'EVENT_HISTORY_GAP', '合成保留窗口已过期。')
      }
      return null
    })
    mount()
    expect(await screen.findByText(/历史已缺失或游标失效/)).toBeVisible()
    await screen.findByText('实时连接已建立')
    expect(requests.filter(item => item.path.includes('/events/stream')).map(item => item.path))
      .toEqual([`/api/analyses/${fixtureRunId}/events/stream?after=40`, `/api/analyses/${fixtureRunId}/events/stream?after=150`])
    expect(screen.queryByText(/事件 41/)).not.toBeInTheDocument()
    expect(writes()).toHaveLength(0)
  })

  it('bounds idle-only reconnects and releases a pending retry timer on navigation', async () => {
    run = fixtureRun({ state: 'RUNNING' })
    fetcher(); mount()
    await screen.findByText('实时连接已建立')
    vi.useFakeTimers()
    fireEvent.click(screen.getByRole('button', { name: '暂停实时更新' }))
    await act(async () => {})
    fireEvent.click(screen.getByRole('button', { name: '恢复实时更新' }))
    await act(async () => { await vi.advanceTimersByTimeAsync(182_000) })
    expect(screen.getByText('实时更新已停止；请手动重连或刷新快照。')).toBeVisible()
    const calls = requests.filter(item => item.path.includes('/events/stream')).length
    expect(calls).toBe(7)
    await act(async () => { await vi.advanceTimersByTimeAsync(120_000) })
    expect(requests.filter(item => item.path.includes('/events/stream'))).toHaveLength(calls)
    fireEvent.click(screen.getByRole('button', { name: '重新连接实时更新' }))
    await act(async () => { await vi.advanceTimersByTimeAsync(25_000) })
    expect(screen.getByText(/连接中断，正在有界退避重连/)).toBeVisible()
    fireEvent.click(screen.getByRole('link', { name: '离开复盘' }))
    await act(async () => { await vi.advanceTimersByTimeAsync(60_000) })
    expect(requests.filter(item => item.path.includes('/events/stream'))).toHaveLength(calls + 1)
    expect(writes()).toHaveLength(0)
  })

  it.each(['503', 'network'] as const)('recovers after a %s recovery snapshot failure without adopting cached state', async failure => {
    run = fixtureRun({ state: 'RUNNING' })
    const original = structuredClone(run)
    const path = `/api/analyses/${fixtureRunId}`
    let unavailable = false
    fetcher(request => {
      if (request !== path || !unavailable) return null
      if (failure === 'network') throw new TypeError('Synthetic snapshot network failure')
      return apiError(503, 'DEPENDENCY_UNAVAILABLE', '合成恢复快照暂不可用。')
    })
    mount()
    await screen.findByText('实时连接已建立')
    const start = requests.length
    vi.useFakeTimers({ shouldClearNativeTimers: true })
    unavailable = true
    await act(async () => { streams[0].controller.error(new TypeError('Synthetic broken live stream')) })
    await act(async () => { await vi.advanceTimersByTimeAsync(1000) })
    expect(queryClient.getQueryState([...analysisKeys.run(fixtureUser.id, application.id, fixtureInterview.id, fixtureRunId), 'snapshot'])?.status).toBe('error')
    expect(screen.queryByRole('heading', { name: '正在模拟复盘' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '取消本次复盘' })).not.toBeInTheDocument()
    unavailable = false
    run = fixtureRun({ state: 'RUNNING', version: 25, event_cursor: '41' })
    await act(async () => { await vi.advanceTimersByTimeAsync(2000) })
    expect(requests.slice(start).map(request => request.path)).toEqual([path, path, `${path}/events/stream?after=40`])
    expect(screen.getByText('实时连接已建立')).toBeVisible()
    expect(screen.getByText('运行数据版本 25 · 输入第 1 版')).toBeVisible()
    const current = queryClient.getQueryData<Analysis>([...analysisKeys.run(fixtureUser.id, application.id, fixtureInterview.id, fixtureRunId), 'snapshot'])!
    expect([current.id, current.job.id, current.input.id]).toEqual([original.id, original.job.id, original.input.id])
    expect(current.event_cursor).toBe('41')
    expect(current.usage).toEqual(original.usage)
    expect(requests.slice(start).every(request => new Headers(request.init?.headers).get('X-Expected-User') === fixtureUser.id)).toBe(true)
    expect(writes()).toHaveLength(0)
  })

  it('stops recovery snapshot retries at the existing ceiling and resumes only on explicit reload', async () => {
    run = fixtureRun({ state: 'RUNNING' })
    const path = `/api/analyses/${fixtureRunId}`
    let unavailable = false
    fetcher(request => request === path && unavailable ? apiError(503, 'DEPENDENCY_UNAVAILABLE', '合成恢复快照持续不可用。') : null)
    mount()
    await screen.findByText('实时连接已建立')
    const start = requests.length
    vi.useFakeTimers({ shouldClearNativeTimers: true })
    unavailable = true
    await act(async () => { streams[0].controller.error(new TypeError('Synthetic broken live stream')) })
    for (const [index, delay] of [1000, 2000, 4000, 8000, 16_000].entries()) {
      await act(async () => { await vi.advanceTimersByTimeAsync(delay) })
      expect.soft(requests.slice(start).filter(request => request.path === path)).toHaveLength(index + 1)
    }
    expect.soft(screen.queryByText('实时更新已停止；请手动重连或刷新快照。')).toBeVisible()
    expect(streams).toHaveLength(1)
    expect(screen.queryByRole('heading', { name: '正在模拟复盘' })).not.toBeInTheDocument()
    unavailable = false
    const stoppedAt = requests.length
    await act(async () => { await vi.advanceTimersByTimeAsync(120_000) })
    expect(requests).toHaveLength(stoppedAt)
    fireEvent.click(screen.getByRole('button', { name: '重新加载' }))
    await act(async () => { await vi.advanceTimersByTimeAsync(0) })
    expect(requests.slice(stoppedAt).map(request => request.path)).toEqual([path, `${path}/events/stream?after=40`])
    expect(screen.getByText('实时连接已建立')).toBeVisible()
    expect(writes()).toHaveLength(0)
  })

  it.each([
    ['navigation', 'backoff'], ['logout', 'backoff'], ['navigation', 'pending read'], ['logout', 'pending read'],
  ] as const)('releases recovery snapshot work on %s during %s and rejects late results', async (exit, stage) => {
    run = fixtureRun({ state: 'RUNNING' })
    const path = `/api/analyses/${fixtureRunId}`
    let mode: 'healthy' | 'unavailable' | 'hold' = 'healthy'
    let release: ((response: Response) => void) | undefined
    let signal: AbortSignal | undefined
    fetcher((request, init) => {
      if (request !== path) return null
      if (mode === 'unavailable') return apiError(503, 'DEPENDENCY_UNAVAILABLE', '合成恢复快照暂不可用。')
      if (mode === 'hold') {
        signal = init?.signal ?? undefined
        return new Promise<Response>(resolve => { release = resolve })
      }
      return null
    })
    mount()
    await screen.findByText('实时连接已建立')
    vi.useFakeTimers({ shouldClearNativeTimers: true })
    mode = 'unavailable'
    await act(async () => { streams[0].controller.error(new TypeError('Synthetic broken live stream')) })
    await act(async () => { await vi.advanceTimersByTimeAsync(1000) })
    expect(screen.getByText('合成恢复快照暂不可用。')).toBeVisible()
    if (stage === 'pending read') {
      mode = 'hold'
      await act(async () => { await vi.advanceTimersByTimeAsync(2000) })
      expect(release).toBeDefined()
    }
    await act(async () => {
      if (exit === 'logout') setSession(null)
      else fireEvent.click(screen.getByRole('link', { name: '离开复盘' }))
      await vi.advanceTimersByTimeAsync(0)
    })
    expect(screen.getByText(exit === 'logout' ? '合成登录边界' : '已离开复盘')).toBeVisible()
    const count = requests.length
    await act(async () => {
      release?.(Response.json(fixtureRun({ version: 26, event_cursor: '42' })))
      await vi.advanceTimersByTimeAsync(60_000)
    })
    if (stage === 'pending read') expect(signal?.aborted).toBe(true)
    expect(streams.every(stream => stream.signal.aborted)).toBe(true)
    expect(requests).toHaveLength(count)
    expect(screen.queryByText(fixtureReport.observations[0].text)).not.toBeInTheDocument()
    const cached = queryClient.getQueryData<Analysis>([...analysisKeys.run(fixtureUser.id, application.id, fixtureInterview.id, fixtureRunId), 'snapshot'])
    if (exit === 'logout') expect(cached).toBeUndefined()
    else expect(cached?.event_cursor).toBe('40')
    expect(writes()).toHaveLength(0)
  })

  it('rejects same-version stale accounting by event cursor rather than clearing held or settled usage', async () => {
    run = fixtureRun({ event_cursor: '50', usage: { ...fixtureRun().usage, calls: 3, settled_micros: 3000000, remaining_micros: 5000000 } })
    fetcher()
    const events = userEvent.setup()
    mount()
    await screen.findByRole('article', { name: '结构化模拟报告' })
    run = fixtureRun({ event_cursor: '49' })
    await events.click(screen.getByRole('button', { name: '刷新运行快照' }))
    await screen.findByText('读取到了较旧的运行快照，未覆盖较新内容。请重新核对。')
    const cached = queryClient.getQueryData<Analysis>([...analysisKeys.run(fixtureUser.id, application.id, fixtureInterview.id, fixtureRunId), 'snapshot'])
    expect(cached?.version).toBe(24)
    expect(cached?.event_cursor).toBe('50')
    expect(cached?.usage.settled_micros).toBe(3000000)
  })

  it('aborts on the deletion sentinel and discards a late event-triggered snapshot', async () => {
    run = fixtureRun({ state: 'RUNNING' })
    let release: ((response: Response) => void) | undefined
    let defer = false
    fetcher(path => defer && path === `/api/analyses/${fixtureRunId}` ? new Promise<Response>(resolve => { release = resolve }) : null)
    mount()
    await screen.findByText('实时连接已建立')
    defer = true
    await act(async () => { streams[0].controller.enqueue(encodeFrame('phase', fixtureEvent(), '41')) })
    await waitFor(() => expect(release).toBeDefined())
    await act(async () => { queryClient.removeQueries({ queryKey: analysisKeys.all(fixtureUser.id) }) })
    await screen.findByText(/私有来源已被清除或变为不可读/)
    await act(async () => { release!(Response.json(fixtureRun({ event_cursor: '41' }))) })
    expect(streams[0].signal.aborted).toBe(true)
    expect(screen.queryByRole('article', { name: '结构化模拟报告' })).not.toBeInTheDocument()
    expect(queryClient.getQueryCache().getAll().some(query => query.queryKey[0] === 'analyses')).toBe(false)
    expect(writes()).toHaveLength(0)
  })

  it('does not replace a newer evidence snapshot with an older source read', async () => {
    fetcher()
    const events = userEvent.setup()
    mount(`${fixtureBase}/new`)
    await selectInputs(events); await events.click(consent())
    evidence = { ...evidence, current_version: 1, revision: { ...evidence.revision, version: 1,
      id: '88888888-8888-4888-8888-888888888887' } }
    await events.click(screen.getByRole('button', { name: '核对最新输入版本' }))
    await screen.findByText('读取到了较旧或失效的来源快照，未作为当前版本采用。请重新核对。')
    expect(screen.getByLabelText('复盘目标')).toHaveValue(fixtureInput.goal)
    expect(screen.getByRole('button', { name: '创建持久模拟复盘' })).toBeDisabled()
    expect(writes()).toHaveLength(0)
  })

  it.each([
    ['create', 'list-first', 'newer'],
    ['create', 'source-first', 'newer'],
    ['resume', 'list-first', 'newer'],
    ['resume', 'source-first', 'newer'],
    ['create', 'list-first', 'deleting'],
    ['create', 'source-first', 'deleting'],
    ['resume', 'list-first', 'deleting'],
    ['resume', 'source-first', 'deleting'],
  ] as const)('rejects selected v4 after a separate list reports v5: %s / %s / %s', async (mode, order, fact) => {
    if (mode === 'resume') run = fixtureRun({ state: 'WAITING_INPUT' })
    let refreshing = false
    let releaseList!: (response: Response) => void
    let releaseEvidence!: (response: Response) => void
    fetcher((path, init) => {
      if (init?.method === 'POST') return Response.json(run, { status: 202 })
      if (!refreshing) return null
      if (path.startsWith('/api/assets?')) return new Promise<Response>(resolve => { releaseList = resolve })
      if (path.endsWith(`/${fixtureAsset.id}/evidence`)) return new Promise<Response>(resolve => { releaseEvidence = resolve })
      return null
    })
    const events = userEvent.setup()
    mount(mode === 'create' ? `${fixtureBase}/new` : undefined)
    if (mode === 'resume') await events.click(await screen.findByRole('button', { name: '明确补充输入' }))
    await selectInputs(events); await events.click(consent())
    const form = screen.getByLabelText('复盘目标').closest('form')!
    const submitName = mode === 'create' ? '创建持久模拟复盘' : '提交补充输入'
    expect(screen.getByLabelText(`证据版本 · ${fixtureAsset.file_name}`)).toHaveValue(fixtureEvidence.revision.id)
    refreshing = true
    await events.click(screen.getByRole('button', { name: '核对最新输入版本' }))
    await waitFor(() => { expect(releaseList).toBeDefined(); expect(releaseEvidence).toBeDefined() })
    expect(requests.filter(item => item.path === `/api/assets/${fixtureAsset.id}`)).toHaveLength(2)
    const listed = { ...fixtureAsset, version: 5, ...(fact === 'deleting' ? {
      state: 'DELETING', delete_requested_at: '2026-12-03T07:00:00Z', can_download: false,
      deletion: { original_erased: false, derived_purged: false, derived_purged_at: null },
    } : {}) }
    const fetching = (part: string) => queryClient.getQueryCache().getAll()
      .some(query => query.queryKey[0] === 'analyses' && query.queryKey[2] === part && query.state.fetchStatus === 'fetching')
    if (order === 'list-first') {
      await act(async () => releaseList(Response.json({ items: [listed], next_cursor: null })))
      await waitFor(() => expect(fetching('assets')).toBe(false))
      await act(async () => releaseEvidence(Response.json({ document: fixtureEvidence })))
    } else {
      await act(async () => releaseEvidence(Response.json({ document: fixtureEvidence })))
      await waitFor(() => expect(fetching('source')).toBe(false))
      await act(async () => releaseList(Response.json({ items: [listed], next_cursor: null })))
    }
    await waitFor(() => expect(queryClient.isFetching({ queryKey: analysisKeys.all(fixtureUser.id) })).toBe(0))
    expect.soft(screen.queryByLabelText(`证据版本 · ${fixtureAsset.file_name}`)).not.toBeInTheDocument()
    const submit = screen.queryByRole('button', { name: submitName })
    if (submit) expect.soft(submit).toBeDisabled()
    await act(async () => fireEvent.submit(form))
    expect.soft(writes()).toHaveLength(0)
    if (fact === 'deleting') {
      expect.soft(screen.queryByText(fixtureInput.goal)).not.toBeInTheDocument()
      expect.soft(queryClient.getQueryCache().getAll().filter(query => query.queryKey[0] === 'analyses')).toHaveLength(0)
    }
  })

  it('does not treat absence from an asset page as a deletion of a selected source', async () => {
    let omit = false
    fetcher((path, init) => {
      if (omit && path.startsWith('/api/assets?')) return Response.json({ items: [], next_cursor: 'synthetic-next-page' })
      if (path === '/api/analyses' && init?.method === 'POST') return Response.json(run, { status: 202 })
      return null
    })
    const events = userEvent.setup()
    mount(`${fixtureBase}/new`)
    await selectInputs(events); await events.click(consent())
    omit = true
    await events.click(screen.getByRole('button', { name: '核对最新输入版本' }))
    await waitFor(() => expect(queryClient.isFetching({ queryKey: analysisKeys.all(fixtureUser.id) })).toBe(0))
    expect(screen.getByLabelText(`证据版本 · ${fixtureAsset.file_name}`)).toHaveValue(fixtureEvidence.revision.id)
    await events.click(screen.getByRole('button', { name: '创建持久模拟复盘' }))
    await screen.findByRole('article', { name: '结构化模拟报告' })
    expect(writes()).toHaveLength(1)
  })

  it('retains a known newer list version when a later page omits that selected source', async () => {
    let listVersion = 4
    fetcher((path, init) => {
      if (path.startsWith('/api/assets?')) return Response.json({
        items: listVersion ? [{ ...fixtureAsset, version: listVersion }] : [], next_cursor: null,
      })
      if (init?.method === 'POST') return Response.json(run, { status: 202 })
      return null
    })
    const events = userEvent.setup()
    mount(`${fixtureBase}/new`)
    await selectInputs(events); await events.click(consent())
    listVersion = 5
    await events.click(screen.getByRole('button', { name: '核对最新输入版本' }))
    await waitFor(() => expect(queryClient.isFetching({ queryKey: analysisKeys.all(fixtureUser.id) })).toBe(0))
    listVersion = 0
    await events.click(screen.getByRole('button', { name: '核对最新输入版本' }))
    await waitFor(() => expect(queryClient.isFetching({ queryKey: analysisKeys.all(fixtureUser.id) })).toBe(0))
    expect.soft(screen.queryByLabelText(`证据版本 · ${fixtureAsset.file_name}`)).not.toBeInTheDocument()
    expect.soft(screen.getByRole('button', { name: '创建持久模拟复盘' })).toBeDisabled()
    await act(async () => fireEvent.submit(screen.getByLabelText('复盘目标').closest('form')!))
    expect.soft(writes()).toHaveLength(0)
  })

  it.each(['interview', 'application-and-interview'] as const)(
    'does not render a warm run in a mismatched %s route while its GET is pending', async kind => {
      const otherApplication = { ...fixtureApplication,
        id: kind === 'interview' ? fixtureApplication.id : '22222222-2222-4222-8222-222222222223' }
      const otherInterview = { ...fixtureInterview, id: '44444444-4444-4444-8444-444444444445', round_name: '合成另一轮面试' }
      const otherBase = `/applications/${otherApplication.id}/interviews/${otherInterview.id}/analyses`
      let hold = false
      let release!: (response: Response) => void
      fetcher(path => {
        if (path === `/api/applications/${otherApplication.id}`) return Response.json(otherApplication)
        if (path === `/api/applications/${otherApplication.id}/interviews/${otherInterview.id}`) return Response.json(otherInterview)
        if (hold && path === `/api/analyses/${fixtureRunId}`) return new Promise<Response>(resolve => { release = resolve })
        return null
      })
      const events = userEvent.setup()
      mount(undefined, `${otherBase}/${fixtureRunId}`)
      await screen.findByRole('article', { name: '结构化模拟报告' })
      await events.click(screen.getByRole('button', { name: '读取步骤 6 的公开记录' }))
      await screen.findByRole('region', { name: '只读候选排程' })
      await events.click(screen.getByRole('button', { name: '读取执行历史' }))
      await screen.findByText('执行 1 · 输入第 1 版 · 读取时的当前输入')
      hold = true
      await events.click(screen.getByRole('link', { name: '进入另一面试上下文' }))
      await screen.findByText(/合成另一轮面试/)
      await waitFor(() => expect(release).toBeDefined())
      expect.soft(screen.queryByRole('article', { name: '结构化模拟报告' })).not.toBeInTheDocument()
      expect.soft(screen.queryByText(fixtureInput.goal)).not.toBeInTheDocument()
      expect.soft(screen.queryByText(run.actions[0].summary!)).not.toBeInTheDocument()
      expect.soft(screen.queryByRole('button', { name: '读取执行历史' })).not.toBeInTheDocument()
      expect.soft(screen.queryByRole('button', { name: '读取步骤 6 的公开记录' })).not.toBeInTheDocument()
      expect.soft(document.querySelector(`a[href^="${otherBase.replace('/analyses', '/evidence')}?"]`)).toBeNull()
      expect(writes()).toHaveLength(0)
      await act(async () => release(Response.json(run)))
      await screen.findByText('响应格式不符合接口约定，请重试。')
      expect(screen.queryByText(fixtureReport.observations[0].text)).not.toBeInTheDocument()
      expect(writes()).toHaveLength(0)
    },
  )

  it('clears command receipts and rejects a late retry after a private-namespace purge', async () => {
    run = fixtureRun({ state: 'CANCELLED' })
    let release!: (response: Response) => void
    let signal: AbortSignal | undefined
    fetcher((path, init) => {
      if (path.endsWith('/retry') && init?.method === 'POST') {
        signal = init.signal ?? undefined
        return new Promise<Response>(resolve => { release = resolve })
      }
      return null
    })
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('button', { name: '重试本次复盘' }))
    await waitFor(() => expect(release).toBeDefined())
    await act(async () => {
      await queryClient.cancelQueries({ queryKey: analysisKeys.all(fixtureUser.id) })
      queryClient.removeQueries({ queryKey: analysisKeys.all(fixtureUser.id) })
    })
    await screen.findByText(/私有来源已被清除或变为不可读/)
    const reads = requests.filter(item => item.path === `/api/analyses/${fixtureRunId}`).length
    await act(async () => { release(Response.json(fixtureRun({ state: 'RUNNING', version: 25 }), { status: 202 })) })
    expect(signal?.aborted).toBe(true)
    expect(requests.filter(item => item.path === `/api/analyses/${fixtureRunId}`)).toHaveLength(reads)
    expect(queryClient.getMutationCache().getAll().some(item => item.options.mutationKey?.[0] === 'analyses')).toBe(false)
    expect(queryClient.getQueryCache().getAll().some(item => item.queryKey[0] === 'analyses')).toBe(false)
  })

  it('cannot deliver an old owner’s create into the next account or retain the old private draft', async () => {
    let release!: (response: Response) => void
    let signal: AbortSignal | undefined
    fetcher((path, init) => {
      if (path === '/api/analyses' && init?.method === 'POST') {
        signal = init.signal ?? undefined
        return new Promise<Response>(resolve => { release = resolve })
      }
      return null
    })
    const events = userEvent.setup()
    mount(`${fixtureBase}/new`)
    await selectInputs(events); await events.click(consent())
    await events.click(screen.getByRole('button', { name: '创建持久模拟复盘' }))
    await waitFor(() => expect(release).toBeDefined())
    const nextUser = { ...fixtureUser, id: '11111111-1111-4111-8111-111111111112', display_name: '合成账号 B' }
    await act(async () => setSession(nextUser))
    await waitFor(() => expect(screen.getByLabelText('复盘目标')).toHaveValue(''))
    await act(async () => { release(Response.json(run, { status: 202 })) })
    expect(signal?.aborted).toBe(true)
    expect(screen.queryByRole('heading', { name: '复盘运行与报告' })).not.toBeInTheDocument()
    expect(queryClient.getQueryCache().getAll().some(item => item.queryKey[0] === 'analyses' && item.queryKey[1] === fixtureUser.id)).toBe(false)
    expect(requests.some(item => new Headers(item.init?.headers).get('X-Expected-User') === nextUser.id)).toBe(true)
  })

  it('does not turn a route change before command dispatch into an authentication failure', async () => {
    run = fixtureRun({ state: 'CANCELLED' })
    fetcher()
    mount()
    const retry = await screen.findByRole('button', { name: '重试本次复盘' })
    await act(async () => {
      fireEvent.click(retry)
      fireEvent.click(screen.getByRole('link', { name: '离开复盘' }))
    })
    expect(await screen.findByText('已离开复盘')).toBeVisible()
    expect(queryClient.getQueryData(['session'])).toEqual(fixtureUser)
    expect(writes()).toHaveLength(0)
  })

  it('treats a revoked local guard as cancellation, not a server 401 that logs out the current owner', async () => {
    const submit = vi.fn(async () => run)
    function RevokedCommand() {
      const command = useAnalysisCommand(fixtureUser.id, {
        active: () => false, signal: () => new AbortController().signal, revoke: () => {}, revoked: true, rejection: null,
      }, analysisKeys.scope(fixtureUser.id, application.id, fixtureInterview.id), submit, () => {})
      return <><button onClick={() => command.mutate(undefined)}>模拟已撤销页面的迟到动作</button>
        {command.error && <p role="status">{command.error.name}</p>}</>
    }
    const events = userEvent.setup()
    render(<QueryClientProvider client={queryClient}><RevokedCommand /></QueryClientProvider>)
    await events.click(screen.getByRole('button', { name: '模拟已撤销页面的迟到动作' }))
    const status = await screen.findByRole('status')
    expect(queryClient.getQueryData(['session'])).toEqual(fixtureUser)
    expect(status).toHaveTextContent('AbortError')
    expect(submit).not.toHaveBeenCalled()
  })
})
