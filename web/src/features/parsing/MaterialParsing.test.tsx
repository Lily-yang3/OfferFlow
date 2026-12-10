import { cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { QueryClientProvider } from '@tanstack/react-query'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { MaterialParsing } from './MaterialParsing'
import type { MaterialParse } from '../../api/parsing'
import type { ProviderConsent } from '../../api/providers'
import type { Asset } from '../../api/assets'
import { apiError, application, user } from '../../test/fixtures'
import { queryClient, setSession } from '../../session'

const id = '99999999-9999-4999-8999-999999999999'
const parseId = 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa'
const jobId = 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb'
const asset: Asset = {
  id, application_id: application.id, interview_id: '88888888-8888-4888-8888-888888888888',
  file_name: 'synthetic.pdf', declared_content_type: 'application/pdf', kind: 'PDF', bytes: 100, version: 4, state: 'READY',
  created_at: application.created_at, updated_at: application.updated_at, upload_expires_at: '2030-01-01T00:00:00Z',
  delete_requested_at: null, upload_failure: null, problem: null,
  media: { format: 'PDF', sha256: 'a'.repeat(64), bytes: 100, duration_millis: null, width: null, height: null, pages: 1 },
  verification: null, cleanup: null, can_confirm: false, can_retry: false, can_download: true, can_recover_upload: false, deletion: null,
}
const queued: MaterialParse = {
  id: parseId, asset_id: id, root_id: parseId, previous_id: null, source_version: 4, source_sha256: 'a'.repeat(64),
  processor_version: 'demo-v1', simulated: true, scenario: 'SUCCESS', created_at: application.created_at,
  job: { id: jobId, operation: 'material.parse', processor_version: 'demo-v1', state: 'QUEUED', version: 0,
    input_snapshot_id: 'cccccccc-cccc-4ccc-8ccc-cccccccccccc', input_revision: 1, input_available: true,
    created_at: application.created_at, updated_at: application.updated_at, dispatches: [],
    steps: [{ id: 'dddddddd-dddd-4ddd-8ddd-dddddddddddd', name: 'material.parse', state: 'QUEUED',
      attempt: 0, max_attempts: 3, result_id: null, last_error: null, next_attempt_at: application.created_at }] },
  problem: null, result: null, usage: { currency: 'DEMO_CREDIT', limit_micros: 600_000_000, settled_micros: 0,
    reserved_micros: 0, unknown_micros: 0, calls: 0, call_limit: 6, remaining_micros: 600_000_000 }, can_retry: false,
}
const completed: MaterialParse = { ...queued, job: { ...queued.job, state: 'COMPLETED', version: 2 },
  result: { parse_id: parseId, asset_id: id, source_sha256: 'a'.repeat(64), processor_version: 'demo-v1', simulated: true,
    reservation_id: 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee',
    segments: [{ id: 's1', start_millis: null, end_millis: null, page: 1, text: '固定模拟文字，不是文件原文。', unrecognized: false }] },
  usage: { ...queued.usage, calls: 1, settled_micros: 1_000_000, remaining_micros: 599_000_000 } }
let records: MaterialParse[]
let protocolEnabled = false
let reconciliationRequired = false
let protocolPolicy: ProviderConsent
let dmxMode: 'DISABLED' | 'LOOPBACK' | 'EXTERNAL' = 'DISABLED'
let localEnabled = false
let localPolicy = `local-${'a'.repeat(40)}`
const dmxPolicy: ProviderConsent = { mode: 'LOOPBACK', policy_id: `dmxapi-${'d'.repeat(40)}` }

beforeEach(() => {
  queryClient.clear(); setSession(user); records = []; protocolEnabled = false; reconciliationRequired = false; dmxMode = 'DISABLED'
  protocolPolicy = { mode: 'LOOPBACK', policy_id: `openai-${'a'.repeat(40)}` }
  localEnabled = false; localPolicy = `local-${'a'.repeat(40)}`
})
afterEach(() => { cleanup(); setSession(null); queryClient.clear() })
function mount(selectedAsset = asset) {
  return render(<QueryClientProvider client={queryClient}><MaterialParsing asset={selectedAsset} owner={user.id} timeZone={user.time_zone} /></QueryClientProvider>)
}
function base(path: string) {
  if (path === '/api/parsing/capabilities') return Response.json({ demo_enabled: true, real_provider_enabled: protocolEnabled && !reconciliationRequired, processor_version: 'demo-v1',
    provider_mode: protocolEnabled ? protocolPolicy.mode : 'DISABLED', real_processor_version: 'openai-file-v1',
    real_media: ['AUDIO', 'IMAGE', 'PDF'], audio_timestamps_supported: false, provider_policy: protocolEnabled ? protocolPolicy : null,
    usage_reconciliation_required: reconciliationRequired,
    local_asr: { configured: localEnabled, enabled: localEnabled, processor_version: 'apple-speech-v1',
      engine: 'Apple SpeechTranscriber (macOS, installed zh_CN)', locale: 'zh_CN', currency: 'LOCAL_NO_FEE',
      policy_id: localEnabled ? localPolicy : null, unavailable_reason: localEnabled ? null : 'DISABLED' },
    dmxapi: { mode: dmxMode, configured: dmxMode !== 'DISABLED', enabled: dmxMode === 'LOOPBACK' && !reconciliationRequired,
      model_version: 'dmxapi-audio-v1', model: 'synthetic-audio-model', currency: 'CNY', policy: dmxMode === 'LOOPBACK' ? dmxPolicy : null,
      unavailable_reason: dmxMode === 'DISABLED' ? 'DISABLED' : dmxMode === 'EXTERNAL' ? 'CONTRACT_UNVERIFIED'
        : reconciliationRequired ? 'RECOVERY_USAGE_RECONCILIATION_REQUIRED' : null } })
  if (path.startsWith(`/api/assets/${id}/parses?`)) return Response.json({ items: records, next_cursor: null })
  if (path === '/api/auth/csrf') return Response.json({ header_name: 'X-CSRF-TOKEN', token: 'synthetic-token' })
  return null
}

describe('explicit synthetic parsing', () => {
  const audio: Asset = { ...asset, kind: 'AUDIO', file_name: 'synthetic.wav', declared_content_type: 'audio/wav',
    media: { ...asset.media!, format: 'WAV', duration_millis: 1000, pages: null } }
  const localResult: MaterialParse = { ...completed, processor_version: 'apple-speech-v1', simulated: false,
    job: { ...completed.job, processor_version: 'apple-speech-v1',
      steps: completed.job.steps.map(step => ({ ...step, state: 'COMPLETED', attempt: 1, max_attempts: 1 })) },
    usage: { currency: 'LOCAL_NO_FEE', limit_micros: 0, settled_micros: 0, reserved_micros: 0,
      unknown_micros: 0, calls: 1, call_limit: 6, remaining_micros: 0 },
    result: { ...completed.result!, processor_version: 'apple-speech-v1', simulated: false,
      segments: [{ id: 's1', text: '合成边界夹具中的原样字词；不是 ASR 质量观察。', unrecognized: false,
        start_millis: 0, end_millis: 1000, page: null }],
      local_recognition: { engine: 'apple-speech-transcriber-on-device', locale: 'zh_CN',
        os_version: 'SYNTHETIC_BOUNDARY_ONLY', executable_sha256: 'a'.repeat(64), output_sha256: 'b'.repeat(64),
        model_revision: null, analysis_millis: 7 } } }

  it('keeps native recognition unavailable by default even for audio without starting a request', async () => {
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected default-native request: ${path}`)
    }))
    mount(audio)
    await screen.findByText(/还没有解析演示/)
    expect(screen.getByRole('option', { name: /本机中文语音识别/ })).toBeDisabled()
    expect(vi.mocked(fetch).mock.calls.every(([, init]) => init?.method !== 'POST')).toBe(true)
  })

  it('binds local consent, replays a lost receipt unchanged, and displays real-native provenance without a supplier ledger', async () => {
    localEnabled = true
    const calls: RequestInit[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === `/api/assets/${id}/parses` && init?.method === 'POST') {
        calls.push(init); records = [localResult]
        if (calls.length === 1) return apiError(502, 'SYNTHETIC_RECEIPT_LOST', '合成本机回执暂不可用。')
        return Response.json(localResult)
      }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected native request: ${path}`)
    }))
    const events = userEvent.setup()
    mount(audio)
    await screen.findByText(/还没有解析演示/)
    await events.selectOptions(screen.getByLabelText('处理方式'), 'LOCAL_ASR')
    expect(screen.getByRole('button', { name: '开始本机识别' })).toBeDisabled()
    await events.click(screen.getByRole('checkbox'))
    await events.click(screen.getByRole('button', { name: '开始本机识别' }))
    await screen.findByText('合成本机回执暂不可用。')
    localPolicy = `local-${'b'.repeat(40)}`
    await events.click(screen.getByRole('button', { name: '刷新解析状态' }))
    await screen.findByText(new RegExp(localPolicy))
    expect(screen.getByRole('checkbox')).not.toBeChecked()
    await events.click(screen.getByRole('button', { name: '重发同一解析请求' }))
    await screen.findByRole('heading', { name: '本机转写已保存' })
    expect(calls).toHaveLength(2)
    expect(JSON.parse(String(calls[0].body))).toEqual({ asset_version: 4, scenario: 'SUCCESS',
      provider: 'LOCAL_ASR', real_acknowledged: true, local_policy_id: `local-${'a'.repeat(40)}` })
    expect(calls[1].body).toBe(calls[0].body)
    expect(new Headers(calls[1].headers).get('Idempotency-Key')).toBe(new Headers(calls[0].headers).get('Idempotency-Key'))
    expect(screen.getByText('实际本机识别 · 待核对')).toBeVisible()
    expect(screen.getByText(/识别时间（未核对）/)).toBeVisible()
    expect(screen.getByText('供应商费用').parentElement).toHaveTextContent('不产生')
    expect(screen.queryByText('用量未知 · 仍占额度')).not.toBeInTheDocument()
    expect(screen.getByText(/模型权重版本未公开/)).toBeVisible()
    expect(screen.getByText(localResult.result!.segments[0].text)).toBeVisible()
  })

  it.each(['missing-provenance', 'invented-fee'] as const)('rejects an inconsistent native observation: %s', async mutation => {
    const invalid = structuredClone(localResult)
    if (mutation === 'missing-provenance') delete invalid.result!.local_recognition
    else invalid.usage.unknown_micros = 300_000
    records = [invalid]
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected malformed-native request: ${path}`)
    }))
    mount(audio)
    await screen.findByRole('alert')
    expect(screen.queryByText(localResult.result!.segments[0].text)).not.toBeInTheDocument()
    expect(vi.mocked(fetch).mock.calls.every(([, init]) => init?.method !== 'POST')).toBe(true)
  })

  it('uses explicit DMX audio consent and replays only the original CNY request after restored accounting closes admission', async () => {
    dmxMode = 'LOOPBACK'
    const audio: Asset = { ...asset, kind: 'AUDIO', file_name: 'synthetic.wav', declared_content_type: 'audio/wav',
      media: { ...asset.media!, format: 'WAV', duration_millis: 1000, pages: null } }
    const parsed: MaterialParse = { ...completed, processor_version: 'dmxapi-audio-v1',
      job: { ...completed.job, processor_version: 'dmxapi-audio-v1' }, result: { ...completed.result!,
        processor_version: 'dmxapi-audio-v1', segments: [{ id: 's1', text: '合成音频文字，无可靠时间定位。', unrecognized: false,
          page: null, start_millis: null, end_millis: null }] },
      usage: { currency: 'CNY', limit_micros: 1_000_000, settled_micros: 0, reserved_micros: 0, unknown_micros: 12345,
        calls: 1, call_limit: 6, remaining_micros: 987655 } }
    const attempts: RequestInit[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === `/api/assets/${id}/parses` && init?.method === 'POST') {
        attempts.push(init); records = [parsed]
        if (attempts.length === 1) return apiError(502, 'SYNTHETIC_RECEIPT_LOST', '合成回执暂不可用。')
        return Response.json(parsed)
      }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected DMX request: ${path}`)
    }))
    const events = userEvent.setup()
    mount(audio)
    await screen.findByText(/还没有解析演示/)
    await events.selectOptions(screen.getByLabelText('处理方式'), 'DMXAPI')
    expect(screen.getByRole('button', { name: '开始协议解析' })).toBeDisabled()
    await events.click(screen.getByRole('checkbox'))
    await events.click(screen.getByRole('button', { name: '开始协议解析' }))
    await screen.findByText('合成回执暂不可用。')
    reconciliationRequired = true
    await events.click(screen.getByRole('button', { name: '刷新解析状态' }))
    await screen.findByText('恢复后的费用账本完整性未确认')
    await events.click(screen.getByRole('button', { name: '重发同一解析请求' }))
    await screen.findByText('合成音频文字，无可靠时间定位。')
    expect(attempts).toHaveLength(2)
    expect(JSON.parse(String(attempts[0].body))).toEqual({ asset_version: 4, scenario: 'SUCCESS',
      provider: 'DMXAPI', real_acknowledged: true, provider_consent: dmxPolicy })
    expect(attempts[1].body).toBe(attempts[0].body)
    expect(new Headers(attempts[1].headers).get('Idempotency-Key')).toBe(new Headers(attempts[0].headers).get('Idempotency-Key'))
    expect(screen.getByText('用量未知 · 仍占额度').parentElement).toHaveTextContent('0.012345')
    expect(screen.getByText(/单位 CNY/)).toBeVisible()
    expect(screen.queryByText(/本组剩余额度/)).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '开始协议解析' })).toBeDisabled()
  })

  it.each(['LOOPBACK', 'EXTERNAL'] as const)('does not offer DMX for a PDF under %s configuration', async mode => {
    dmxMode = mode
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected unsupported DMX request: ${path}`)
    }))
    mount()
    await screen.findByText(/还没有解析演示/)
    expect(screen.getByRole('option', { name: /DMXAPI 音频/ })).toBeDisabled()
    if (mode === 'EXTERNAL') expect(screen.getByText(/真实鉴权、用量和计费上界尚未确认/)).toBeVisible()
    expect(vi.mocked(fetch).mock.calls.every(([, init]) => init?.method !== 'POST')).toBe(true)
  })

  it('clears DMX audio consent on a mode change without displaying OpenAI external authorization', async () => {
    dmxMode = 'LOOPBACK'
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected DMX mode-change request: ${path}`)
    }))
    const events = userEvent.setup()
    mount({ ...asset, kind: 'AUDIO', file_name: 'synthetic.wav', declared_content_type: 'audio/wav',
      media: { ...asset.media!, format: 'WAV', duration_millis: 1000, pages: null } })
    await screen.findByText(/还没有解析演示/)
    await events.selectOptions(screen.getByLabelText('处理方式'), 'DMXAPI')
    await events.click(screen.getByRole('checkbox'))
    expect(screen.getByRole('checkbox')).toBeChecked()
    dmxMode = 'EXTERNAL'
    await events.click(screen.getByRole('button', { name: '刷新解析状态' }))
    const consent = await screen.findByRole('checkbox', { name: /DMXAPI 真实音频通道尚未启用/ })
    expect(consent).toBeDisabled()
    expect(consent).not.toBeChecked()
    expect(screen.queryByText(/将这份原件发送到已配置的 OpenAI 服务/)).not.toBeInTheDocument()
    dmxMode = 'LOOPBACK'
    await events.click(screen.getByRole('button', { name: '刷新解析状态' }))
    await screen.findByText(/已显示配置：LOOPBACK/)
    expect(screen.getByRole('checkbox')).not.toBeChecked()
    expect(screen.getByRole('button', { name: '开始协议解析' })).toBeDisabled()
    expect(vi.mocked(fetch).mock.calls.every(([, init]) => init?.method !== 'POST')).toBe(true)
  })

  it('clears consent when restored accounting blocks the unchanged policy and keeps only historical USD amounts', async () => {
    protocolEnabled = true
    records = [{ ...queued, processor_version: 'openai-file-v1', job: { ...queued.job, processor_version: 'openai-file-v1', state: 'CANCELLED' },
      can_retry: true, usage: { currency: 'USD', limit_micros: 1_000_000, settled_micros: 51, unknown_micros: 49152,
        reserved_micros: 0, calls: 2, call_limit: 6, remaining_micros: 950797 } }]
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected recovery request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await screen.findByRole('heading', { name: '解析已取消' })
    await events.selectOptions(screen.getByLabelText('处理方式'), 'OPENAI')
    await events.click(screen.getByRole('checkbox'))
    expect(screen.getByRole('checkbox')).toBeChecked()
    reconciliationRequired = true
    await events.click(screen.getByRole('button', { name: '刷新解析状态' }))
    await screen.findByText('恢复后的费用账本完整性未确认')
    await waitFor(() => expect(screen.getByRole('checkbox')).not.toBeChecked())
    expect(screen.getByRole('button', { name: '开始协议解析' })).toBeDisabled()
    expect(screen.getByRole('button', { name: '重试协议解析' })).toBeDisabled()
    expect(screen.queryByText(/本组剩余额度/)).not.toBeInTheDocument()
    expect(screen.getByText('已结算').parentElement).toHaveTextContent('0.000051')
    expect(screen.getByText('用量未知 · 仍占额度').parentElement).toHaveTextContent('0.049152')
    expect(screen.getByText(/跨日、重启、切换配置或重新同意都不会解除/)).toBeVisible()
    await events.selectOptions(screen.getByLabelText('处理方式'), 'DEMO')
    await events.click(screen.getByRole('checkbox'))
    expect(screen.getByRole('button', { name: '开始模拟解析' })).toBeEnabled()
    expect(vi.mocked(fetch).mock.calls.every(([, init]) => init?.method !== 'POST')).toBe(true)
  })

  it('does not present a cached USD difference as spendable when capability refresh fails', async () => {
    protocolEnabled = true
    records = [{ ...queued, processor_version: 'openai-file-v1', job: { ...queued.job, processor_version: 'openai-file-v1', state: 'CANCELLED' },
      can_retry: true, usage: { currency: 'USD', limit_micros: 1_000_000, settled_micros: 51, unknown_micros: 49152,
        reserved_micros: 0, calls: 2, call_limit: 6, remaining_micros: 950797 } }]
    let fail = false
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (fail && path === '/api/parsing/capabilities') return apiError(503, 'DEPENDENCY_UNAVAILABLE', '合成费用准入读取失败。')
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected recovery request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await screen.findByText(/本组剩余额度/)
    fail = true
    await events.click(screen.getByRole('button', { name: '刷新解析状态' }))
    await screen.findByText('合成费用准入读取失败。')
    expect(screen.queryByText(/本组剩余额度/)).not.toBeInTheDocument()
    expect(screen.getByText(/尚未取得当前费用准入状态/)).toBeVisible()
    expect(screen.getByRole('button', { name: '重试协议解析' })).toBeDisabled()
    expect(vi.mocked(fetch).mock.calls.every(([, init]) => init?.method !== 'POST')).toBe(true)
  })

  it('requires acknowledgment and sends trusted-session headers, source version and an idempotency key', async () => {
    let request: RequestInit | undefined
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === `/api/assets/${id}/parses` && init?.method === 'POST') {
        request = init; records = [queued]; return Response.json(queued, { status: 201 })
      }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await screen.findByText(/还没有解析演示/)
    expect(screen.getByRole('button', { name: '开始模拟解析' })).toBeDisabled()
    await events.click(screen.getByRole('checkbox'))
    await events.click(screen.getByRole('button', { name: '开始模拟解析' }))
    expect(await screen.findByRole('heading', { name: '等待解析演示' })).toBeVisible()
    expect(screen.queryByRole('heading', { name: '模拟文本（非原件内容）' })).not.toBeInTheDocument()
    expect(JSON.parse(String(request?.body))).toEqual({ asset_version: 4, scenario: 'SUCCESS', demo_acknowledged: true })
    const headers = new Headers(request?.headers)
    expect(headers.get('X-Expected-User')).toBe(user.id)
    expect(headers.get('X-CSRF-TOKEN')).toBe('synthetic-token')
    expect(headers.get('Idempotency-Key')).toBeTruthy()
    expect(screen.getByRole('button', { name: '开始模拟解析' })).toBeDisabled()
  })

  it('keeps the same request identity after an uncertain creation instead of blindly creating a new intent', async () => {
    const keys: (string | null)[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === `/api/assets/${id}/parses` && init?.method === 'POST') {
        keys.push(new Headers(init.headers).get('Idempotency-Key'))
        if (keys.length === 1) throw new TypeError('Synthetic disconnect')
        records = [queued]; return Response.json(queued, { status: 201 })
      }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await screen.findByText(/还没有解析演示/)
    await events.click(screen.getByRole('checkbox'))
    await events.click(screen.getByRole('button', { name: '开始模拟解析' }))
    await screen.findByRole('alert')
    await events.click(screen.getByRole('button', { name: '重发同一解析请求' }))
    await screen.findByRole('heading', { name: '等待解析演示' })
    expect(keys).toHaveLength(2)
    expect(keys[1]).toBe(keys[0])
  })

  it('shows persistent simulated results without relabeling them as original evidence', async () => {
    records = [completed]
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const view = mount()
    expect(await screen.findByText('固定模拟文字，不是文件原文。')).toBeVisible()
    expect(screen.getByText('模拟第 1 页')).toBeVisible()
    expect(screen.getByText('模拟 · 非原件内容')).toBeVisible()
    view.unmount()
    queryClient.clear()
    setSession(user)
    mount()
    expect(await screen.findByText('固定模拟文字，不是文件原文。')).toBeVisible()
    expect(screen.getByText(/原件不会发给外部服务/)).toBeVisible()
    expect(vi.mocked(fetch).mock.calls.every(([, init]) => init?.method !== 'POST')).toBe(true)
  })

  it('keeps unknown usage visible during an explicit retry and submits the current job version', async () => {
    const failed: MaterialParse = { ...queued, scenario: 'TIMEOUT_UNKNOWN', job: { ...queued.job, state: 'FAILED', version: 6 },
      problem: 'TIMEOUT_UNKNOWN', can_retry: true,
      usage: { ...queued.usage, calls: 3, unknown_micros: 3_000_000, remaining_micros: 597_000_000 } }
    records = [failed]
    let retry: RequestInit | undefined
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === `/api/parses/${parseId}/retry`) {
        retry = init
        const next: MaterialParse = { ...queued, id: 'ffffffff-ffff-4fff-8fff-ffffffffffff', previous_id: failed.id,
          scenario: failed.scenario, usage: failed.usage }
        records = [next, failed]
        return Response.json(next)
      }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await screen.findByRole('heading', { name: '解析演示失败' })
    expect(screen.getByText(/用量未确认时仍保留预留/)).toBeVisible()
    const unknownLabel = screen.getByText('用量未知 · 仍占额度')
    expect(unknownLabel.parentElement).toHaveTextContent('3')
    await events.click(screen.getByRole('button', { name: '重试解析演示' }))
    await screen.findByRole('heading', { name: '等待解析演示' })
    expect(JSON.parse(String(retry?.body))).toEqual({ version: 6 })
    expect(screen.getAllByText('用量未知 · 仍占额度')).toHaveLength(2)
    expect(screen.queryByRole('heading', { name: '模拟文本（非原件内容）' })).not.toBeInTheDocument()
  })

  it('hides stale result text on refresh failure and recovers only after a successful read', async () => {
    records = [completed]
    let fail = false
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (fail && path.startsWith(`/api/assets/${id}/parses?`)) return apiError(503, 'DEPENDENCY_UNAVAILABLE', '解析状态暂不可用。')
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await screen.findByText('固定模拟文字，不是文件原文。')
    fail = true
    await events.click(screen.getByRole('button', { name: '刷新解析状态' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('解析状态暂不可用')
    expect(screen.queryByText('固定模拟文字，不是文件原文。')).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '开始模拟解析' })).toBeDisabled()
    fail = false
    await events.click(screen.getByRole('button', { name: '刷新解析状态' }))
    expect(await screen.findByText('固定模拟文字，不是文件原文。')).toBeVisible()
  })

  it('refuses mismatched result bindings and never renders the untrusted body as a successful parse', async () => {
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path.startsWith(`/api/assets/${id}/parses?`)) return Response.json({
        items: [{ ...completed, result: { ...completed.result, asset_id: jobId } }], next_cursor: null,
      })
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    mount()
    await screen.findByRole('alert')
    expect(screen.queryByText('固定模拟文字，不是文件原文。')).not.toBeInTheDocument()
  })

  it('cancels the existing job rather than creating another parse and refreshes its persisted terminal state', async () => {
    records = [queued]
    let cancellation: RequestInit | undefined
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === `/api/jobs/${jobId}/cancel`) {
        cancellation = init
        records = [{ ...queued, job: { ...queued.job, state: 'CANCELLED', version: 1 }, can_retry: true }]
        return Response.json(records[0].job)
      }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('button', { name: '取消解析' }))
    await screen.findByRole('heading', { name: '解析演示已取消' })
    expect(JSON.parse(String(cancellation?.body))).toEqual({ version: 0 })
    await waitFor(() => expect(screen.queryByRole('button', { name: '取消解析' })).not.toBeInTheDocument())
    expect(within(screen.getByRole('region', { name: '解析演示记录' })).getByText('模拟 · 非原件内容')).toBeVisible()
  })

  it('keeps demo as default and requires fresh, distinct consent before sending a PDF to the enabled loopback protocol', async () => {
    protocolEnabled = true
    let request: RequestInit | undefined
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === `/api/assets/${id}/parses` && init?.method === 'POST') {
        request = init
        const protocol: MaterialParse = { ...completed, processor_version: 'openai-file-v1', simulated: true,
          job: { ...completed.job, processor_version: 'openai-file-v1' },
          result: { ...completed.result!, processor_version: 'openai-file-v1',
            segments: [{ id: 's1', text: '合成 PDF 协议回执', start_millis: null, end_millis: null, page: null, unrecognized: false }] },
          usage: { currency: 'USD', limit_micros: 1000000, settled_micros: 60, reserved_micros: 0,
            unknown_micros: 1000, remaining_micros: 998940, calls: 2, call_limit: 6 } }
        records = [protocol]
        return Response.json(protocol, { status: 201 })
      }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await screen.findByText(/还没有解析演示/)
    expect(screen.getByLabelText('处理方式')).toHaveValue('DEMO')
    await events.click(screen.getByRole('checkbox'))
    await events.selectOptions(screen.getByLabelText('处理方式'), 'OPENAI')
    expect(screen.getByRole('checkbox')).not.toBeChecked()
    expect(screen.getByRole('button', { name: '开始协议解析' })).toBeDisabled()
    expect(screen.queryByLabelText('演示场景')).not.toBeInTheDocument()
    await events.click(screen.getByRole('checkbox', { name: /我同意将原件发送到本机协议桩/ }))
    await events.click(screen.getByRole('button', { name: '开始协议解析' }))
    expect(await screen.findByText('合成 PDF 协议回执')).toBeVisible()
    expect(JSON.parse(String(request?.body))).toEqual({ asset_version: 4, scenario: 'SUCCESS', provider: 'OPENAI',
      real_acknowledged: true, provider_consent: protocolPolicy })
    expect(screen.getByText('无可靠时间 / 页码定位')).toBeVisible()
    expect(screen.getByText(/本机协议桩的测试估算，不是实际费用/)).toBeVisible()
    expect(screen.queryByText('模拟第 1 页')).not.toBeInTheDocument()
  })

  it('does not make the protocol selectable when deployment has not enabled it', async () => {
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    mount()
    await screen.findByText(/还没有解析演示/)
    expect(screen.getByRole('option', { name: 'OpenAI 协议（未启用）' })).toBeDisabled()
    expect(vi.mocked(fetch).mock.calls.every(([, init]) => init?.method !== 'POST')).toBe(true)
  })

  it('invalidates old loopback consent on a mode or price-policy refresh before a new intent can be sent', async () => {
    protocolEnabled = true
    const writes: RequestInit[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (init?.method === 'POST' && path.endsWith('/parses')) {
        writes.push(init)
        return apiError(409, 'PROVIDER_POLICY_CHANGED', '合成配置已更新。')
      }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await screen.findByText(/还没有解析演示/)
    await events.selectOptions(screen.getByLabelText('处理方式'), 'OPENAI')
    await events.click(screen.getByRole('checkbox'))
    const originalPolicy = protocolPolicy
    protocolPolicy = { mode: 'EXTERNAL', policy_id: `openai-${'b'.repeat(40)}` }
    await events.click(screen.getByRole('button', { name: '刷新解析状态' }))
    await screen.findByText(/已显示配置：EXTERNAL/)
    expect(screen.getByRole('checkbox')).not.toBeChecked()
    expect(screen.getByRole('button', { name: '开始协议解析' })).toBeDisabled()
    expect(writes).toHaveLength(0)
    protocolPolicy = originalPolicy
    await events.click(screen.getByRole('button', { name: '刷新解析状态' }))
    await screen.findByText(/已显示配置：LOOPBACK/)
    expect(screen.getByRole('checkbox')).not.toBeChecked()
    expect(screen.getByRole('button', { name: '开始协议解析' })).toBeDisabled()
    await events.click(screen.getByRole('checkbox'))
    protocolPolicy = { ...protocolPolicy, policy_id: `openai-${'c'.repeat(40)}` }
    await events.click(screen.getByRole('button', { name: '刷新解析状态' }))
    await waitFor(() => expect(screen.getByRole('checkbox')).not.toBeChecked())
    expect(writes).toHaveLength(0)
    await events.click(screen.getByRole('checkbox'))
    await events.click(screen.getByRole('button', { name: '开始协议解析' }))
    await screen.findByText('合成配置已更新。')
    expect(JSON.parse(String(writes[0].body)).provider_consent).toEqual(protocolPolicy)
  })

  it('replays an uncertain protocol request with its original consent and key, never upgrading to refreshed external policy', async () => {
    protocolEnabled = true
    const writes: RequestInit[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (init?.method === 'POST' && path.endsWith('/parses')) {
        writes.push(init)
        if (writes.length === 1) throw new TypeError('Synthetic missing receipt')
        return apiError(409, 'PROVIDER_POLICY_CHANGED', '旧同意不适用于当前配置。')
      }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await screen.findByText(/还没有解析演示/)
    await events.selectOptions(screen.getByLabelText('处理方式'), 'OPENAI')
    await events.click(screen.getByRole('checkbox'))
    await events.click(screen.getByRole('button', { name: '开始协议解析' }))
    await screen.findByRole('button', { name: '重发同一解析请求' })
    protocolPolicy = { mode: 'EXTERNAL', policy_id: `openai-${'b'.repeat(40)}` }
    await events.click(screen.getByRole('button', { name: '刷新解析状态' }))
    await screen.findByText(/已显示配置：EXTERNAL/)
    expect(screen.getByLabelText('处理方式')).toBeDisabled()
    await events.click(screen.getByRole('button', { name: '重发同一解析请求' }))
    await screen.findByText('旧同意不适用于当前配置。')
    expect(writes[1].body).toBe(writes[0].body)
    expect(new Headers(writes[1].headers).get('Idempotency-Key')).toBe(new Headers(writes[0].headers).get('Idempotency-Key'))
    expect(JSON.parse(String(writes[1].body)).provider_consent.mode).toBe('LOOPBACK')
    expect(screen.getByRole('checkbox')).not.toBeChecked()
    await events.click(screen.getByRole('checkbox'))
    await events.click(screen.getByRole('button', { name: '开始协议解析' }))
    await waitFor(() => expect(writes).toHaveLength(3))
    expect(JSON.parse(String(writes[2].body)).provider_consent).toEqual(protocolPolicy)
    expect(new Headers(writes[2].headers).get('Idempotency-Key')).not.toBe(new Headers(writes[0].headers).get('Idempotency-Key'))
  })
})
