import { act, cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { QueryClientProvider } from '@tanstack/react-query'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AppRoutes } from '../../App'
import type { Asset } from '../../api/assets'
import { apiError, application, user } from '../../test/fixtures'
import { queryClient, setSession } from '../../session'

const interview = {
  id: '88888888-8888-4888-8888-888888888888', round_name: '合成技术面', status: 'COMPLETED', notes: null,
  version: 0, created_at: application.created_at, updated_at: application.updated_at,
  calendar_event_id: null, scheduled_start: null, scheduled_end: null, scheduled_time_zone: null,
}
const fresh: Asset = {
  id: '99999999-9999-4999-8999-999999999999', application_id: application.id, interview_id: interview.id,
  file_name: 'synthetic.pdf', declared_content_type: 'application/pdf', kind: 'PDF', bytes: 4, version: 0,
  state: 'WAITING_UPLOAD', created_at: application.created_at, updated_at: application.updated_at,
  upload_expires_at: '2030-01-01T00:00:00Z', delete_requested_at: null, upload_failure: null, problem: null,
  media: null, verification: null, cleanup: null, can_confirm: false, can_retry: false, can_download: false, can_recover_upload: false,
}
const ready: Asset = { ...fresh, version: 4, state: 'READY', can_download: true,
  media: { format: 'PDF', sha256: 'a'.repeat(64), bytes: 4, duration_millis: null, width: null, height: null, pages: 1 } }
let records: Asset[]

beforeEach(() => { queryClient.clear(); setSession(user); records = [] })
afterEach(() => { cleanup(); setSession(null); queryClient.clear() })

function mount() {
  return render(<QueryClientProvider client={queryClient}><MemoryRouter initialEntries={[
    `/applications/${application.id}/interviews/${interview.id}/materials`,
  ]}><AppRoutes /></MemoryRouter></QueryClientProvider>)
}
function base(path: string) {
  if (path === `/api/applications/${application.id}`) return Response.json(application)
  if (path === `/api/applications/${application.id}/interviews/${interview.id}`) return Response.json(interview)
  if (path.startsWith('/api/assets?')) return Response.json({ items: records, next_cursor: null })
  if (path === '/api/auth/csrf') return Response.json({ header_name: 'X-CSRF-TOKEN', token: 'synthetic-token' })
  if (path === '/api/health') return Response.json({ status: 'UP' })
  if (path === '/api/notifications/unread-count') return Response.json({ unread_count: 0, checked_at: application.created_at })
  return null
}

describe('owned interview originals', () => {
  it('sends actual binary separately from the acceptance command and never labels queued data as verified', async () => {
    const calls: { path: string; init?: RequestInit }[] = []
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      calls.push({ path, init })
      if (path === '/api/assets' && init?.method === 'POST') { records = [fresh]; return Response.json(fresh, { status: 201 }) }
      if (path === `/api/assets/${fresh.id}/content?version=0`) {
        records = [{ ...fresh, version: 3, state: 'WAITING_CONFIRMATION', can_confirm: true }]
        return Response.json(records[0])
      }
      if (path === `/api/assets/${fresh.id}/complete`) {
        records = [{ ...fresh, version: 4, state: 'QUEUED' }]
        return Response.json(records[0])
      }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await events.selectOptions(await screen.findByLabelText('素材类型'), 'PDF')
    const file = new File(['%PDF'], 'synthetic.pdf', { type: 'application/pdf' })
    await events.upload(screen.getByLabelText('选择文件'), file)
    await events.click(screen.getByRole('button', { name: '上传并提交核验' }))
    expect(await screen.findByRole('article', { name: fresh.file_name })).toHaveTextContent('等待后台核验')
    expect(screen.queryByRole('button', { name: '下载已核验原件' })).not.toBeInTheDocument()
    const binary = calls.find((call) => call.init?.method === 'PUT')
    expect(binary?.init?.body).toBe(file)
    const headers = new Headers(binary?.init?.headers)
    expect(headers.get('X-Expected-User')).toBe(user.id)
    expect(headers.get('X-CSRF-TOKEN')).toBe('synthetic-token')
    expect(headers.get('Content-Type')).toBe('application/octet-stream')
    const completion = calls.find((call) => call.path.endsWith('/complete'))
    expect(JSON.parse(String(completion?.init?.body))).toEqual({ version: 3 })
    expect(new Headers(completion?.init?.headers).get('Idempotency-Key')).toBeTruthy()
  })

  it('does not resend a binary after an uncertain transfer and lets the user reconcile the same stored receipt', async () => {
    let writes = 0
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === '/api/assets' && init?.method === 'POST') { records = records.length ? records : [fresh]; return Response.json(records[0], { status: 201 }) }
      if (path.endsWith('/content?version=0')) {
        writes++
        records = [{ ...fresh, version: 3, state: 'UPLOAD_FAILED', upload_failure: 'REMOTE_UNKNOWN', can_recover_upload: true }]
        throw new TypeError('Synthetic disconnect after upload')
      }
      if (path.endsWith('/recover-upload')) {
        records = [{ ...fresh, version: 4, state: 'WAITING_CONFIRMATION', can_confirm: true }]
        return Response.json(records[0])
      }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await events.selectOptions(await screen.findByLabelText('素材类型'), 'PDF')
    await events.upload(screen.getByLabelText('选择文件'), new File(['%PDF'], 'synthetic.pdf', { type: 'application/pdf' }))
    await events.click(screen.getByRole('button', { name: '上传并提交核验' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('提交可能已保存')
    await events.click(screen.getByRole('button', { name: '上传并提交核验' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('不会自动覆盖原件')
    expect(writes).toBe(1)
    await events.click(screen.getByRole('button', { name: '核对存储回执' }))
    expect(await screen.findByRole('button', { name: '提交后台核验' })).toBeVisible()
    expect(screen.queryByRole('button', { name: '下载已核验原件' })).not.toBeInTheDocument()
    expect(writes).toBe(1)
  })

  it('requires explicit deletion, immediately removes download access, and does not pretend cleanup already succeeded', async () => {
    records = [ready]
    let deletes = 0
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path.endsWith('/delete')) {
        deletes++
        records = [{ ...ready, version: 5, state: 'DELETING', can_download: false, delete_requested_at: '2026-01-02T00:00:00Z' }]
        return Response.json(records[0])
      }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('button', { name: '删除原件' }))
    expect(deletes).toBe(0)
    await events.click(within(screen.getByRole('group', { name: '确认删除原件' })).getByRole('button', { name: '确认删除' }))
    await waitFor(() => expect(screen.queryByRole('button', { name: '下载已核验原件' })).not.toBeInTheDocument())
    expect(screen.getByRole('article')).toHaveTextContent('正在清理原件')
    expect(screen.getByRole('article')).not.toHaveTextContent('原件已清理')
    expect(deletes).toBe(1)
  })

  it('hides stale ready records on a refresh error and keeps the selected local file', async () => {
    records = [ready]
    let fail = false
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (fail && path.startsWith('/api/assets?')) return apiError(503, 'DEPENDENCY_UNAVAILABLE', '素材状态暂不可用。')
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await events.selectOptions(await screen.findByLabelText('素材类型'), 'PDF')
    await events.upload(screen.getByLabelText('选择文件'), new File(['%PDF'], 'draft.pdf', { type: 'application/pdf' }))
    await screen.findByRole('button', { name: '下载已核验原件' })
    fail = true
    await events.click(screen.getByRole('button', { name: '刷新状态' }))
    expect(await screen.findByRole('alert')).toHaveTextContent('素材状态暂不可用')
    expect(screen.queryByRole('button', { name: '下载已核验原件' })).not.toBeInTheDocument()
    expect(screen.getByText('draft.pdf · 0.0 KB')).toBeVisible()
  })

  it('handles an expired session during binary download as an authentication error, not a file', async () => {
    records = [ready]
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path.endsWith('/original')) return apiError(401, 'UNAUTHENTICATED', '请重新登录。')
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('button', { name: '下载已核验原件' }))
    expect(await screen.findByRole('heading', { name: '登录本地工作台' })).toBeVisible()
    expect(queryClient.getQueryCache().getAll().some((query) => query.queryKey[0] === 'assets')).toBe(false)
  })

  it('does not carry a file selection or asset cache into the next signed-in account', async () => {
    records = []
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await events.selectOptions(await screen.findByLabelText('素材类型'), 'PDF')
    await events.upload(screen.getByLabelText('选择文件'), new File(['%PDF'], 'private-draft.pdf', { type: 'application/pdf' }))
    await act(async () => setSession({ ...user, id: '44444444-4444-4444-8444-444444444444', display_name: '合成账号 B' }))
    await screen.findByText('合成账号 B')
    await screen.findByLabelText('选择文件')
    expect(screen.queryByText(/private-draft.pdf/)).not.toBeInTheDocument()
    expect(queryClient.getQueryCache().getAll().some((query) => query.queryKey[0] === 'assets' && query.queryKey[1] === user.id)).toBe(false)
  })
})
