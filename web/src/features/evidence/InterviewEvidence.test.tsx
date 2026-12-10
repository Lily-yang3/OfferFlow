import { act, cleanup, fireEvent, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { QueryClientProvider } from '@tanstack/react-query'
import { MemoryRouter, Outlet, Route, Routes } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { InterviewEvidencePage } from './InterviewEvidence'
import type { Asset } from '../../api/assets'
import type { MaterialParse } from '../../api/parsing'
import type { EditEvidence, EvidenceDocument } from '../../api/evidence'
import { apiError, application as applicationFixture, user } from '../../test/fixtures'
import { queryClient, setSession } from '../../session'
import { discardDerivedData } from '../../privateData'

const application = { ...applicationFixture, id: '22222222-2222-4222-8222-222222222abc' }
const interview = {
  id: '88888888-8888-4888-8888-888888888abc', round_name: '合成技术面', status: 'COMPLETED', notes: null,
  version: 0, created_at: application.created_at, updated_at: application.updated_at,
  calendar_event_id: null, scheduled_start: null, scheduled_end: null, scheduled_time_zone: null,
}
const asset: Asset = {
  id: '99999999-9999-4999-8999-999999999abc', application_id: application.id, interview_id: interview.id,
  file_name: 'synthetic-evidence.pdf', declared_content_type: 'application/pdf', kind: 'PDF', bytes: 100, version: 4,
  state: 'READY', created_at: application.created_at, updated_at: application.updated_at,
  upload_expires_at: '2030-01-01T00:00:00Z', delete_requested_at: null, upload_failure: null, problem: null,
  media: { format: 'PDF', sha256: 'a'.repeat(64), bytes: 100, duration_millis: null, width: null, height: null, pages: 1 },
  verification: null, cleanup: null, can_confirm: false, can_retry: false, can_download: true, can_recover_upload: false, deletion: null,
}
const parsed: MaterialParse = {
  id: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', asset_id: asset.id, root_id: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa',
  previous_id: null, source_version: 4, source_sha256: 'a'.repeat(64), processor_version: 'demo-v1', simulated: true,
  scenario: 'SUCCESS', created_at: application.created_at,
  job: { id: 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', operation: 'material.parse', processor_version: 'demo-v1', state: 'COMPLETED', version: 2,
    input_snapshot_id: 'cccccccc-cccc-4ccc-8ccc-cccccccccccc', input_revision: 1, input_available: true,
    created_at: application.created_at, updated_at: application.updated_at, dispatches: [],
    steps: [{ id: 'dddddddd-dddd-4ddd-8ddd-dddddddddddd', name: 'material.parse', state: 'COMPLETED', attempt: 1, max_attempts: 3,
      result_id: 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee', last_error: null, next_attempt_at: null }] },
  problem: null, can_retry: false, result: {
    parse_id: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', asset_id: asset.id, source_sha256: 'a'.repeat(64),
    processor_version: 'demo-v1', simulated: true, reservation_id: 'ffffffff-ffff-4fff-8fff-ffffffffffff',
    segments: [{ id: 's1', start_millis: null, end_millis: null, page: 1, text: '模拟原句：说明事务边界。', unrecognized: false }],
  },
  usage: { currency: 'DEMO_CREDIT', limit_micros: 600_000_000, settled_micros: 1_000_000, reserved_micros: 0,
    unknown_micros: 0, calls: 1, call_limit: 6, remaining_micros: 599_000_000 },
}
const initial: EvidenceDocument = {
  id: '12345678-1234-4234-8234-123456789000', asset_id: asset.id, application_id: application.id,
  interview_id: interview.id, file_name: asset.file_name, modality: 'PDF', current_version: 1,
  revision: { id: '12345678-1234-4234-8234-12345678ab01', version: 1, parse_id: parsed.id, previous_id: null, source_version: 4,
    source_sha256: 'a'.repeat(64), processor_version: 'demo-v1', simulated: true, checkpoint_sha256: 'b'.repeat(64),
    content_sha256: 'c'.repeat(64), change_kind: 'PARSE_IMPORT', reason: '明确选择模拟来源。', created_at: application.created_at, current: true },
  items: [{ id: '12345678-1234-4234-8234-12345678ab02', position: 1, text: '模拟原句：说明事务边界。',
    unrecognized: false, locator: { available: false, reason: 'SIMULATED_SOURCE' } }],
}
let current: EvidenceDocument | null
let history: EvidenceDocument[]
let failedRead: boolean
let override: unknown
let selectedAsset: Asset
const path = `/api/assets/${asset.id}/evidence`

beforeEach(() => {
  queryClient.clear(); setSession(user)
  current = structuredClone(initial); history = [structuredClone(initial)]; failedRead = false; override = undefined; selectedAsset = asset
})
afterEach(() => { cleanup(); setSession(null); queryClient.clear(); vi.restoreAllMocks() })

function mount(parameters = `asset=${asset.id}`, route = `/applications/${application.id}/interviews/${interview.id}/evidence`) {
  return render(<QueryClientProvider client={queryClient}><MemoryRouter initialEntries={[
    `${route}?${parameters}`,
  ]}><Routes><Route element={<Outlet context={user} />}>
    <Route path="/applications/:id/interviews/:interview/evidence" element={<InterviewEvidencePage />} />
  </Route></Routes></MemoryRouter></QueryClientProvider>)
}
function view(document: EvidenceDocument): EvidenceDocument {
  return { ...document, current_version: current?.current_version ?? document.current_version,
    revision: { ...document.revision, current: document.revision.id === current?.revision.id } }
}
function revise(input: EditEvidence) {
  if (!current) throw new Error('Missing fixture document')
  current = { ...current, current_version: current.current_version + 1,
    revision: { ...current.revision, id: crypto.randomUUID(), previous_id: current.revision.id,
      version: current.current_version + 1, change_kind: 'MANUAL_EDIT', reason: input.reason, created_at: '2026-01-01T13:00:00Z' },
    items: [{ ...current.items[0], text: input.text, unrecognized: input.unrecognized }] }
  history.unshift(structuredClone(current))
  return current
}
function base(url: string) {
  const request = new URL(url, 'http://localhost')
  if (request.pathname === `/api/applications/${application.id}`) return Response.json(application)
  if (request.pathname === `/api/applications/${application.id}/interviews/${interview.id}`) return Response.json(interview)
  if (request.pathname === '/api/assets') return Response.json({ items: [asset], next_cursor: null })
  if (request.pathname === `/api/assets/${asset.id}`) return Response.json(selectedAsset)
  if (request.pathname === path) return failedRead ? apiError(503, 'DEPENDENCY_UNAVAILABLE', '合成依赖故障，无法核对证据。')
    : Response.json({ document: override === undefined ? current : override })
  if (request.pathname === path + '/revisions') return Response.json({ items: history.map(item => view(item).revision), next_cursor: null })
  if (request.pathname.startsWith(path + '/revisions/')) {
    const found = history.find(item => item.revision.id === request.pathname.split('/').at(-1))
    return found ? Response.json(view(found)) : apiError(404, 'NOT_FOUND', '版本不存在。')
  }
  if (request.pathname === `/api/assets/${asset.id}/parses`) return Response.json({ items: [parsed], next_cursor: null })
  if (request.pathname.endsWith(`/interviews/${interview.id}/evidence`)) {
    const q = request.searchParams.get('q') ?? ''
    const items = !selectedAsset.delete_requested_at ? current?.items.filter(item => !item.unrecognized && item.text.includes(q)).map(item => ({
      id: item.id, document_id: current!.id, asset_id: asset.id, application_id: application.id, interview_id: interview.id,
      file_name: selectedAsset.file_name, modality: selectedAsset.kind, current_version: current!.current_version, revision: current!.revision, item,
    })) ?? [] : []
    return Response.json({ items, next_cursor: null })
  }
  if (request.pathname === '/api/auth/csrf') return Response.json({ header_name: 'X-CSRF-TOKEN', token: 'synthetic-token' })
  return null
}
function fetcher(custom?: (url: string, init?: RequestInit) => Response | Promise<Response> | null) {
  vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
    const chosen = await custom?.(url, init)
    const response = chosen ?? base(url)
    if (response) return response
    throw new Error(`Unexpected evidence request: ${url}`)
  }))
}

describe('versioned simulated evidence', () => {
  it('keeps native provenance and unverified timing distinct from demo text without writing on read', async () => {
    selectedAsset = { ...asset, kind: 'AUDIO', file_name: 'native-synthetic.wav', declared_content_type: 'audio/wav',
      media: { ...asset.media!, format: 'WAV', duration_millis: 1000, pages: null } }
    current = { ...initial, file_name: selectedAsset.file_name, modality: 'AUDIO',
      revision: { ...initial.revision, processor_version: 'apple-speech-v1', simulated: false },
      items: [{ ...initial.items[0], text: '夹具中的原识别字词未被自动纠正。',
        locator: { available: false, reason: 'LOCAL_ASR_UNVERIFIED_TIMING' } }] }
    history = [structuredClone(current)]
    fetcher()
    mount()
    const item = await screen.findByRole('article', { name: '证据片段 1' })
    expect(item).toHaveTextContent(current.items[0].text)
    expect(screen.getAllByText(/本机语音识别来源/).length).toBeGreaterThan(0)
    expect(item).not.toHaveTextContent('模拟内容')
    expect(vi.mocked(fetch).mock.calls.every(([, init]) => init?.method !== 'POST')).toBe(true)
  })

  it('does not create evidence on read and requires explicit demo consent before importing a completed source', async () => {
    current = null; history = []
    let submitted: RequestInit | undefined
    fetcher((url, init) => {
      if (url === path && init?.method === 'POST') {
        submitted = init; current = structuredClone(initial); history = [current]
        return Response.json(current, { status: 201 })
      }
      return null
    })
    const events = userEvent.setup()
    mount()
    await screen.findByText(/尚未整理证据/)
    expect(vi.mocked(fetch).mock.calls.some(([, init]) => init?.method === 'POST')).toBe(false)
    await waitFor(() => expect(screen.getByLabelText('解析来源')).toBeEnabled())
    await events.selectOptions(screen.getByLabelText('解析来源'), parsed.id)
    expect(screen.getByRole('button', { name: '采用为当前模拟证据' })).toBeDisabled()
    await events.click(screen.getByRole('checkbox', { name: /我确认这是模拟文字/ }))
    await events.click(screen.getByRole('button', { name: '采用为当前模拟证据' }))
    await screen.findByRole('article', { name: '证据片段 1' })
    expect(JSON.parse(String(submitted?.body))).toEqual({
      parse_id: parsed.id, parse_job_version: 2, asset_version: 4, document_version: 0, demo_acknowledged: true,
    })
    const headers = new Headers(submitted?.headers)
    expect(headers.get('X-Expected-User')).toBe(user.id)
    expect(headers.get('X-CSRF-TOKEN')).toBe('synthetic-token')
    expect(headers.get('Idempotency-Key')).toBeTruthy()
    expect(within(screen.getByRole('article', { name: '证据片段 1' })).getByText('模拟内容 · 不能定位原件')).toBeVisible()
  })

  it('keeps one submission identity when an uncertain import is retried unchanged', async () => {
    current = null; history = []
    const keys: (string | null)[] = []
    fetcher((url, init) => {
      if (url === path && init?.method === 'POST') {
        keys.push(new Headers(init.headers).get('Idempotency-Key'))
        if (keys.length === 1) throw new TypeError('Synthetic connection loss')
        current = structuredClone(initial); history = [current]
        return Response.json(current, { status: 201 })
      }
      return null
    })
    const events = userEvent.setup()
    mount()
    const source = await screen.findByLabelText('解析来源')
    await waitFor(() => expect(source).toBeEnabled())
    await events.selectOptions(source, parsed.id)
    await events.click(screen.getByRole('checkbox', { name: /我确认这是模拟文字/ }))
    await events.click(screen.getByRole('button', { name: '采用为当前模拟证据' }))
    await screen.findByRole('alert')
    await waitFor(() => expect(screen.getByRole('button', { name: '采用为当前模拟证据' })).toBeEnabled())
    await events.click(screen.getByRole('button', { name: '采用为当前模拟证据' }))
    await screen.findByRole('article', { name: '证据片段 1' })
    expect(keys).toHaveLength(2)
    expect(keys[1]).toBe(keys[0])
  })

  it('appends a versioned correction without sending mutable provenance or locator fields', async () => {
    let submitted: EditEvidence | undefined
    fetcher((url, init) => {
      if (url === `/api/evidence/${initial.items[0].id}/revisions` && init?.method === 'POST') {
        submitted = JSON.parse(String(init.body))
        return Response.json(revise(submitted!), { status: 201 })
      }
      return null
    })
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('button', { name: '修订片段 1' }))
    await events.clear(screen.getByLabelText('修订文字'))
    await events.type(screen.getByLabelText('修订文字'), '我的修订仍是模拟材料。')
    await events.type(screen.getByLabelText('修订说明'), '更正记录')
    await events.click(screen.getByRole('button', { name: '保存为新版本' }))
    await screen.findByRole('heading', { name: '证据版本 2' })
    expect(submitted).toEqual({ document_version: 1, text: '我的修订仍是模拟材料。', unrecognized: false, reason: '更正记录' })
    const item = screen.getByRole('article', { name: '证据片段 1' })
    expect(item).toHaveTextContent(initial.items[0].id)
    expect(item).toHaveTextContent('模拟内容 · 不能定位原件')
    await events.click(screen.getByRole('link', { name: '版本 1 · 来源选择 · 旧版' }))
    await screen.findByText(/本页旧内容不能作为最新分析依据/)
    expect(within(screen.getByRole('article', { name: '证据片段 1' })).getByText(initial.items[0].text)).toBeVisible()
    expect(screen.queryByRole('button', { name: '修订片段 1' })).not.toBeInTheDocument()
  })

  it('retains a draft after a version conflict and never silently rebases it onto another edit', async () => {
    fetcher((url, init) => {
      if (url.endsWith('/revisions') && init?.method === 'POST') {
        revise({ document_version: 1, text: '另一页面保存的版本。', unrecognized: false, reason: 'Concurrent edit' })
        return apiError(409, 'VERSION_CONFLICT', '版本已经变化。')
      }
      return null
    })
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('button', { name: '修订片段 1' }))
    await events.clear(screen.getByLabelText('修订文字'))
    await events.type(screen.getByLabelText('修订文字'), '我尚未保存的草稿。')
    await events.type(screen.getByLabelText('修订说明'), '本地更正')
    await events.click(screen.getByRole('button', { name: '保存为新版本' }))
    await screen.findByRole('alert')
    await screen.findByRole('heading', { name: '证据版本 2' })
    expect(screen.getByLabelText('修订文字')).toHaveValue('我尚未保存的草稿。')
    expect(screen.getByRole('heading', { name: '修订草稿 · 基于版本 1' })).toBeVisible()
    expect(screen.getByRole('button', { name: '保存为新版本' })).toBeDisabled()
    expect(screen.getByRole('alert')).toHaveTextContent('未覆盖服务器数据')
  })

  it('hides failed document refresh data but preserves the explicitly unsaved draft', async () => {
    fetcher()
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('button', { name: '修订片段 1' }))
    await events.clear(screen.getByLabelText('修订文字'))
    await events.type(screen.getByLabelText('修订文字'), '离线草稿待核对。')
    failedRead = true
    await events.click(screen.getByRole('button', { name: '核对最新版本' }))
    await screen.findByRole('alert')
    expect(screen.queryByRole('article', { name: '证据片段 1' })).not.toBeInTheDocument()
    expect(screen.getByLabelText('修订文字')).toHaveValue('离线草稿待核对。')
    expect(screen.getByRole('button', { name: '保存为新版本' })).toBeDisabled()
    expect(screen.getByRole('button', { name: '采用为当前模拟证据' })).toBeDisabled()
  })

  it('submits unknown fragments as empty without erasing text when the checkbox is toggled back', async () => {
    let submitted: EditEvidence | undefined
    fetcher((url, init) => {
      if (url.endsWith('/revisions') && init?.method === 'POST') {
        submitted = JSON.parse(String(init.body))
        return Response.json(revise(submitted!), { status: 201 })
      }
      return null
    })
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('button', { name: '修订片段 1' }))
    const unknown = screen.getByRole('checkbox', { name: '无法确认，保持文字为空' })
    await events.click(unknown)
    expect(screen.getByLabelText('修订文字')).toHaveValue('')
    await events.click(unknown)
    expect(screen.getByLabelText('修订文字')).toHaveValue(initial.items[0].text)
    await events.click(unknown)
    await events.type(screen.getByLabelText('修订说明'), '不猜测内容')
    await events.click(screen.getByRole('button', { name: '保存为新版本' }))
    await screen.findByRole('heading', { name: '证据版本 2' })
    expect(submitted?.text).toBe('')
    expect(submitted?.unrecognized).toBe(true)
    expect(screen.getByRole('article', { name: '证据片段 1' })).toHaveTextContent('无法确认 · 保持留空，不补写猜测')
  })

  it.each(['provenance', 'location'])('rejects an unsupported %s claim instead of presenting it as real evidence', async claim => {
    override = claim === 'provenance' ? { ...initial, revision: { ...initial.revision, simulated: false } }
      : { ...initial, items: [{ ...initial.items[0], locator: { available: true, reason: 'SIMULATED_SOURCE' } }] }
    fetcher()
    mount()
    expect(await screen.findByRole('alert')).toHaveTextContent('响应格式不符合接口约定')
    expect(screen.queryByRole('article', { name: '证据片段 1' })).not.toBeInTheDocument()
    expect(screen.getByRole('button', { name: '采用为当前模拟证据' })).toBeDisabled()
  })

  it('checks the interview scope before requesting a selected asset document', async () => {
    selectedAsset = { ...asset, interview_id: '77777777-7777-4777-8777-777777777777' }
    fetcher()
    mount()
    expect(await screen.findByRole('alert')).toHaveTextContent('该素材不在当前面试中')
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url).startsWith(path))).toBe(false)
  })

  it('keeps exact versioned deep links on refresh and sends literal search text without broadening its scope', async () => {
    fetcher()
    const events = userEvent.setup()
    const target = `asset=${asset.id}&revision=${initial.revision.id}&evidence=${initial.items[0].id}`
    const first = mount(target)
    const item = await screen.findByRole('article', { name: '证据片段 1' })
    await waitFor(() => expect(item).toHaveFocus())
    first.unmount()
    queryClient.clear(); setSession(user)
    mount(target)
    await screen.findByRole('article', { name: '证据片段 1' })
    await events.type(screen.getByLabelText('证据关键词'), '%_!')
    await events.click(screen.getByRole('button', { name: '查找当前证据' }))
    await waitFor(() => expect(vi.mocked(fetch).mock.calls.some(([url]) => {
      const request = new URL(String(url), 'http://localhost')
      return request.pathname === `/api/applications/${application.id}/interviews/${interview.id}/evidence`
        && request.searchParams.get('q') === '%_!'
    })).toBe(true))
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url) === `${path}/revisions/${initial.revision.id}`)).toBe(true)
  })

  it('normalizes valid uppercase identifiers in the route and exact-version link', async () => {
    fetcher()
    mount(new URLSearchParams({ asset: asset.id.toUpperCase(), revision: initial.revision.id.toUpperCase(),
      evidence: initial.items[0].id.toUpperCase() }).toString(),
    `/applications/${application.id.toUpperCase()}/interviews/${interview.id.toUpperCase()}/evidence`)
    const item = await screen.findByRole('article', { name: '证据片段 1' })
    await waitFor(() => expect(item).toHaveFocus())
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url) === `${path}/revisions/${initial.revision.id}`)).toBe(true)
  })

  it('rechecks a cached source on return instead of showing a deleted original as current', async () => {
    queryClient.setQueryData(['evidence', user.id, 'asset', asset.id], asset)
    queryClient.setQueryData(['evidence', user.id, 'document', asset.id], { document: initial })
    selectedAsset = { ...asset, state: 'DELETED', version: asset.version + 2, file_name: '已删除素材', media: null,
      declared_content_type: null, delete_requested_at: '2026-01-01T13:00:00Z', can_download: false,
      deletion: { original_erased: true, derived_purged: true, derived_purged_at: '2026-01-01T13:01:00Z' } }
    fetcher()
    mount()
    expect(await screen.findByRole('alert')).toHaveTextContent('已经进入删除流程')
    expect(screen.queryByRole('article', { name: '证据片段 1' })).not.toBeInTheDocument()
    expect(vi.mocked(fetch).mock.calls.some(([url]) => String(url) === `/api/assets/${asset.id}`)).toBe(true)
  })

  it('refreshes document, history, search and newly completed sources together', async () => {
    fetcher()
    const events = userEvent.setup()
    mount()
    await screen.findByRole('button', { name: '修订片段 1' })
    await screen.findByRole('option', { name: /模拟解析已完成/ })
    revise({ document_version: 1, text: '另页追加的模拟修订。', unrecognized: false, reason: 'Another page saved' })
    vi.mocked(fetch).mockClear()
    await events.click(screen.getByRole('button', { name: '核对最新版本' }))
    await screen.findByRole('heading', { name: '证据版本 2' })
    expect(await screen.findByRole('link', { name: '版本 2 · 人工修订 · 当前' })).toBeVisible()
    expect(await screen.findByRole('link', { name: `${asset.file_name} · 版本 2 · 片段 1` })).toBeVisible()
    await waitFor(() => expect(vi.mocked(fetch).mock.calls.some(([url]) => {
      const request = new URL(String(url), 'http://localhost')
      return request.pathname === `/api/assets/${asset.id}/parses` && request.searchParams.get('limit') === '5'
    })).toBe(true))
  })

  it('rechecks fresh cached documents and source choices when revisiting', async () => {
    queryClient.setQueryData(['evidence', user.id, 'asset', asset.id], asset)
    queryClient.setQueryData(['evidence', user.id, 'document', asset.id], { document: initial })
    queryClient.setQueryData(['evidence', user.id, 'parses', asset.id], {
      pages: [{ items: [], next_cursor: null }], pageParams: [''],
    })
    revise({ document_version: 1, text: '另一页面更新了模拟文字。', unrecognized: false, reason: 'Revisit after correction' })
    fetcher()
    mount()
    expect(await screen.findByRole('heading', { name: '证据版本 2' })).toBeVisible()
    expect(await screen.findByRole('option', { name: /模拟解析已完成/ })).toBeInTheDocument()
    expect(screen.getByRole('article', { name: '证据片段 1' })).toHaveTextContent('另一页面更新了模拟文字。')
  })

  it.each(['current-first', 'selected-first'])('review regression: reconciles legal cross-request snapshots without relabeling old text as current: %s', async order => {
    const oldSnapshot = structuredClone(initial)
    revise({ document_version: 1, text: '较新的模拟修订。', unrecognized: false, reason: 'Concurrent revision' })
    const currentSnapshot = structuredClone(current)
    const revisionPath = `${path}/revisions/${initial.revision.id}`
    const responses = new Map<string, (response: Response) => void>()
    fetcher(url => url === path || url === revisionPath ? new Promise<Response>(resolve => responses.set(url, resolve)) : null)
    mount(`asset=${asset.id}&revision=${initial.revision.id}&evidence=${initial.items[0].id}`)
    await waitFor(() => expect(responses.size).toBe(2))
    const releases = order === 'current-first'
      ? [path, revisionPath] : [revisionPath, path]
    for (const url of releases) {
      await act(async () => { responses.get(url)!(Response.json(url === path ? { document: currentSnapshot } : oldSnapshot)) })
      const key = url === path ? ['evidence', user.id, 'document', asset.id]
        : ['evidence', user.id, 'revision', asset.id, initial.revision.id]
      await waitFor(() => expect(queryClient.getQueryState(key)?.status).toBe('success'))
    }
    await waitFor(() => expect(screen.getByRole('button', { name: '核对最新版本' })).toBeEnabled())
    expect(screen.getByText('旧版本 · 仅供追溯')).toBeVisible()
    expect(screen.getByText(/当前已是版本 2/)).toBeVisible()
    expect(screen.getByRole('article', { name: '证据片段 1' })).toHaveTextContent(oldSnapshot.items[0].text)
    expect(screen.queryByRole('button', { name: '修订片段 1' })).not.toBeInTheDocument()
    expect(screen.queryByRole('alert')).not.toBeInTheDocument()
  })

  it.each(['missing', 'other-source'])('review regression: refuses an exact fragment link that does not belong to the returned revision: %s', async kind => {
    let fragmentId = '11111111-aaaa-4111-8111-111111111111'
    if (kind === 'other-source') {
      fragmentId = initial.items[0].id
      current = { ...initial, current_version: 2,
        revision: { ...initial.revision, id: '12345678-1234-4234-8234-12345678ab99', version: 2,
          previous_id: initial.revision.id, parse_id: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaab', reason: '明确切换模拟来源。' },
        items: [{ ...initial.items[0], id: '12345678-1234-4234-8234-12345678ab98', text: '另一模拟来源的片段。' }] }
      history = [structuredClone(current), structuredClone(initial)]
    }
    const target = current!
    fetcher()
    const events = userEvent.setup()
    mount(`asset=${asset.id}&revision=${target.revision.id}&evidence=${fragmentId}`)
    expect(await screen.findByRole('alert')).toHaveTextContent('证据片段不属于所选版本')
    expect(screen.queryByRole('article', { name: '证据片段 1' })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '修订片段 1' })).not.toBeInTheDocument()
    await events.click(screen.getByRole('link', { name: `版本 ${target.revision.version} · 来源选择 · 当前` }))
    expect(await screen.findByRole('article', { name: '证据片段 1' })).toHaveTextContent(target.items[0].text)
  })

  it('retains a newer known version when leaving the selected-version query for an older snapshot', async () => {
    const newer = structuredClone(revise({ document_version: 1, text: '版本二的模拟内容。', unrecognized: false, reason: 'Newer snapshot' }))
    fetcher(url => {
      if (url === path) return Response.json({ document: initial })
      if (url === `${path}/revisions`) return Response.json({ items: [initial.revision], next_cursor: null })
      if (url === `${path}/revisions/${newer.revision.id}`) return Response.json(newer)
      return null
    })
    const events = userEvent.setup()
    mount(`asset=${asset.id}&revision=${newer.revision.id}`)
    await screen.findByRole('heading', { name: '证据版本 2' })
    await waitFor(() => expect(screen.getByRole('button', { name: '核对最新版本' })).toBeEnabled())
    await events.click(screen.getByRole('button', { name: '查看当前版本' }))
    await screen.findByRole('heading', { name: '证据版本 1' })
    await waitFor(() => expect(screen.getByRole('button', { name: '核对最新版本' })).toBeEnabled())
    expect(screen.getByText('旧版本 · 仅供追溯')).toBeVisible()
    expect(screen.getByText(/当前已是版本 2/)).toBeVisible()
    expect(screen.queryByRole('button', { name: '修订片段 1' })).not.toBeInTheDocument()
  })
})

const originalBytes = new Uint8Array([79, 70, 32, 115, 121, 110, 116, 104, 101, 116, 105, 99])
async function previewFixture(kind: Asset['kind'] = 'IMAGE') {
  const format = kind === 'AUDIO' ? 'WAV' : kind === 'IMAGE' ? 'PNG' : 'PDF'
  const hash = '12'.repeat(32)
  selectedAsset = { ...asset, kind, file_name: `synthetic-original.${format.toLowerCase()}`, bytes: originalBytes.length,
    media: { ...asset.media!, format, bytes: originalBytes.length, sha256: hash,
      duration_millis: kind === 'AUDIO' ? 1000 : null, pages: kind === 'PDF' ? 1 : null,
      width: kind === 'IMAGE' ? 1 : null, height: kind === 'IMAGE' ? 1 : null } }
  current = { ...initial, file_name: selectedAsset.file_name, modality: kind,
    revision: { ...initial.revision, source_sha256: hash } }
  history = [structuredClone(current)]
  const responseBlob = await new Response(originalBytes).blob()
  vi.stubGlobal('Blob', responseBlob.constructor)
  const nativeCrypto = crypto
  const digest = vi.fn(async (_algorithm: AlgorithmIdentifier, data: BufferSource) => {
    const bytes = ArrayBuffer.isView(data) ? new Uint8Array(data.buffer, data.byteOffset, data.byteLength) : new Uint8Array(data)
    const matches = bytes.length === originalBytes.length && bytes.every((value, index) => value === originalBytes[index])
    return new Uint8Array(32).fill(matches ? 0x12 : 0x34).buffer
  })
  vi.stubGlobal('crypto', { randomUUID: () => nativeCrypto.randomUUID(), subtle: { digest } })
  const create = vi.fn((_object: Blob | MediaSource) => 'blob:synthetic-original-preview')
  const revoke = vi.fn((_url: string) => {})
  vi.stubGlobal('URL', class extends URL {
    static createObjectURL = create
    static revokeObjectURL = revoke
  })
  const pause = vi.spyOn(HTMLMediaElement.prototype, 'pause').mockImplementation(() => {})
  const load = vi.spyOn(HTMLMediaElement.prototype, 'load').mockImplementation(() => {})
  return { create, revoke, pause, load, digest }
}
const originalPath = `/api/assets/${asset.id}/original`
const originalRequests = () => vi.mocked(fetch).mock.calls.filter(([url]) => url === originalPath)
const openPreview = async () => {
  const events = userEvent.setup()
  await events.click(await screen.findByRole('button', { name: '载入原件预览' }))
  return events
}

describe('original media beside exact evidence', () => {
  it.each(['AUDIO', 'IMAGE', 'PDF'] as const)('loads %s only on request, preserves the exact simulated citation, and releases the preview', async kind => {
    const proof = await previewFixture(kind)
    fetcher(url => url === originalPath ? new Response(originalBytes) : null)
    mount(`asset=${asset.id}&revision=${initial.revision.id}&evidence=${initial.items[0].id}`)
    const fragment = await screen.findByRole('article', { name: '证据片段 1' })
    await waitFor(() => expect(fragment).toHaveFocus())
    expect(originalRequests()).toHaveLength(0)
    expect(proof.create).not.toHaveBeenCalled()
    const events = await openPreview()
    await screen.findByText(/原件字节与已核验摘要一致/)
    if (kind === 'IMAGE') expect(screen.getByRole('img', { name: `原件图片：${selectedAsset.file_name}` })).toHaveAttribute('src', 'blob:synthetic-original-preview')
    if (kind === 'AUDIO') {
      const player = screen.getByLabelText<HTMLAudioElement>(`原件录音：${selectedAsset.file_name}`)
      expect(player).toHaveAttribute('controls')
      expect(player).not.toHaveAttribute('autoplay')
      expect(player.currentTime).toBe(0)
    }
    if (kind === 'PDF') {
      expect(screen.getByRole('link', { name: '在新标签页查看 PDF 原件' })).toHaveAttribute('href', 'blob:synthetic-original-preview')
      expect(screen.getByText(/不将模拟页码当作定位/)).toBeVisible()
    }
    expect(fragment).toHaveTextContent('模拟内容 · 不能定位原件')
    const request = originalRequests()[0][1]
    expect(new Headers(request?.headers).get('X-Expected-User')).toBe(user.id)
    expect(request?.credentials).toBe('same-origin')
    expect(request?.cache).toBe('no-store')
    expect(originalRequests()).toHaveLength(1)
    expect(proof.digest).toHaveBeenCalledWith('SHA-256', expect.anything())
    expect(proof.create).toHaveBeenCalledWith(expect.objectContaining({
      type: kind === 'AUDIO' ? 'audio/wav' : kind === 'IMAGE' ? 'image/png' : 'application/pdf',
    }))
    await events.click(screen.getByRole('button', { name: '释放本页原件' }))
    expect(screen.getByRole('button', { name: '载入原件预览' })).toHaveFocus()
    expect(proof.revoke).toHaveBeenCalledWith('blob:synthetic-original-preview')
    if (kind === 'AUDIO') {
      expect(proof.pause).toHaveBeenCalledOnce()
      expect(proof.load).toHaveBeenCalledOnce()
    }
    await waitFor(() => expect(queryClient.getQueriesData({ queryKey: ['asset-original', user.id] })).toHaveLength(0))
  })

  it.each(['length', 'digest'])('refuses original bytes with a different %s instead of displaying the wrong source', async mismatch => {
    const proof = await previewFixture()
    fetcher(url => url === originalPath ? new Response(mismatch === 'length'
      ? new Uint8Array([1]) : new Uint8Array(originalBytes.length).fill(1)) : null)
    mount()
    await openPreview()
    expect(await screen.findByRole('alert')).toHaveTextContent(mismatch === 'length' ? '原件长度与核验记录不符' : '原件摘要与核验记录不符')
    expect(proof.create).not.toHaveBeenCalled()
    expect(screen.queryByRole('img')).not.toBeInTheDocument()
  })

  it('does not replace a citation whose original digest no longer matches the verified asset', async () => {
    const proof = await previewFixture()
    current = { ...current!, revision: { ...current!.revision, source_sha256: 'f'.repeat(64) } }
    history = [structuredClone(current)]
    fetcher()
    mount()
    expect(await screen.findByRole('alert')).toHaveTextContent('引用绑定的原件摘要与当前核验记录不一致')
    expect(screen.queryByRole('button', { name: '载入原件预览' })).not.toBeInTheDocument()
    expect(originalRequests()).toHaveLength(0)
    expect(proof.create).not.toHaveBeenCalled()
  })

  it.each(['close', 'logout'])('rejects a late original response after %s even when transport ignores abort', async reason => {
    const proof = await previewFixture()
    let release!: (response: Response) => void
    fetcher(url => url === originalPath ? new Promise<Response>(resolve => { release = resolve }) : null)
    mount()
    const events = await openPreview()
    await waitFor(() => expect(originalRequests()).toHaveLength(1))
    try {
      const signal = originalRequests()[0][1]?.signal
      if (reason === 'close') await events.click(screen.getByRole('button', { name: '关闭原件预览' }))
      else act(() => setSession(null))
      await waitFor(() => expect(signal?.aborted).toBe(true))
      await act(async () => { release(new Response(originalBytes)) })
      expect(proof.create).not.toHaveBeenCalled()
      expect(screen.queryByRole('img')).not.toBeInTheDocument()
      await waitFor(() => expect(queryClient.getQueriesData({ queryKey: ['asset-original', user.id] })).toHaveLength(0))
    } finally { release(new Response(originalBytes)) }
  })

  it('retires a preview while its already received bytes are still being verified', async () => {
    const proof = await previewFixture()
    const verified = new Uint8Array(32).fill(0x12).buffer
    let release!: (value: ArrayBuffer) => void
    proof.digest.mockImplementationOnce(() => new Promise(resolve => { release = resolve }))
    fetcher(url => url === originalPath ? new Response(originalBytes) : null)
    mount()
    await openPreview()
    try {
      await waitFor(() => expect(proof.digest).toHaveBeenCalledOnce())
      await act(async () => { await discardDerivedData(queryClient, user.id) })
      await act(async () => { release(verified) })
      expect(proof.create).not.toHaveBeenCalled()
      expect(screen.queryByRole('img')).not.toBeInTheDocument()
      expect(await screen.findByRole('button', { name: '载入原件预览' })).toHaveAttribute('aria-expanded', 'false')
      expect(originalRequests()).toHaveLength(1)
    } finally { release?.(verified) }
  })

  it('closes and revokes an already rendered original when the shared deletion scope retires', async () => {
    const proof = await previewFixture()
    fetcher(url => url === originalPath ? new Response(originalBytes) : null)
    mount()
    await openPreview()
    await screen.findByRole('img')
    await act(async () => { await discardDerivedData(queryClient, user.id) })
    await waitFor(() => expect(screen.queryByRole('img')).not.toBeInTheDocument())
    expect(proof.revoke).toHaveBeenCalledWith('blob:synthetic-original-preview')
    expect(screen.getByRole('button', { name: '载入原件预览' })).toHaveAttribute('aria-expanded', 'false')
    expect(originalRequests()).toHaveLength(1)
    await waitFor(() => expect(queryClient.getQueriesData({ queryKey: ['asset-original', user.id] })).toHaveLength(0))
  })

  it('surfaces a browser decoder error instead of leaving a broken image marked as ready', async () => {
    const proof = await previewFixture()
    fetcher(url => url === originalPath ? new Response(originalBytes) : null)
    mount()
    await openPreview()
    fireEvent.error(await screen.findByRole('img'))
    expect(await screen.findByRole('alert')).toHaveTextContent('浏览器无法显示或播放此原件')
    expect(screen.queryByRole('img')).not.toBeInTheDocument()
    expect(proof.revoke).toHaveBeenCalledWith('blob:synthetic-original-preview')
  })
})
