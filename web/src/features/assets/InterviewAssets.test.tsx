import { act, cleanup, render, screen, waitFor, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { isCancelledError, QueryClientProvider } from '@tanstack/react-query'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AppRoutes } from '../../App'
import type { Asset } from '../../api/assets'
import type { CalendarEvent } from '../../api/calendar'
import type { NotificationItem, ReminderSettings } from '../../api/notifications'
import type { components } from '../../api/schema'
import { apiError, application, learningTask, question, user } from '../../test/fixtures'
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
  media: null, verification: null, cleanup: null, can_confirm: false, can_retry: false, can_download: false, can_recover_upload: false, deletion: null,
}
const ready: Asset = { ...fresh, version: 4, state: 'READY', can_download: true,
  media: { format: 'PDF', sha256: 'a'.repeat(64), bytes: 4, duration_millis: null, width: null, height: null, pages: 1 } }
const cleanupJob: NonNullable<Asset['cleanup']> = {
  id: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', operation: 'asset.cleanup', processor_version: 'deletion-v1',
  state: 'FAILED', version: 8, input_snapshot_id: 'bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb', input_revision: 1, input_available: true,
  created_at: application.created_at, updated_at: application.updated_at, dispatches: [],
  steps: [
    { id: 'cccccccc-cccc-4ccc-8ccc-cccccccccccc', name: 'asset.cleanup', state: 'COMPLETED', attempt: 1, max_attempts: 3,
      result_id: 'dddddddd-dddd-4ddd-8ddd-dddddddddddd', last_error: null, next_attempt_at: null },
    { id: 'eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee', name: 'asset.purge', state: 'FAILED', attempt: 3, max_attempts: 3,
      result_id: null, last_error: 'TRANSIENT_FAILURE', next_attempt_at: null },
  ],
}
const failedDeletion: Asset = {
  ...ready, version: 5, state: 'DELETE_FAILED', media: null, can_download: false, can_retry: true,
  delete_requested_at: '2026-01-02T00:00:00Z', cleanup: cleanupJob, problem: 'EXECUTION_FAILED',
  deletion: { original_erased: true, derived_purged: false, derived_purged_at: null },
}
const deletionImpact: components['schemas']['PlanDeletionImpact'] = {
  plans: 2, tasks: 3, events: 2, edited_tasks_retained: 1, edited_events_retained: 1,
  edited_notifications_retained: 2, completion_facts_retained: 5, tombstoned: false, plan_bodies_purged: false,
  affected_data_domains: ['plans', 'learning_tasks', 'calendar', 'reminders', 'notifications'],
  retention_policy: 'Unchanged generated text is removed; user edits and completion facts remain.',
}
let records: Asset[]

beforeEach(() => { queryClient.clear(); setSession(user); records = [] })
afterEach(() => { cleanup(); setSession(null); queryClient.clear() })

function mount(path = `/applications/${application.id}/interviews/${interview.id}/materials`) {
  return render(<QueryClientProvider client={queryClient}><MemoryRouter initialEntries={[path]}>
    <AppRoutes /></MemoryRouter></QueryClientProvider>)
}
function base(path: string) {
  if (path === `/api/applications/${application.id}`) return Response.json(application)
  if (path === `/api/applications/${application.id}/interviews/${interview.id}`) return Response.json(interview)
  if (path.startsWith('/api/assets?')) return Response.json({ items: records, next_cursor: null })
  if (path === '/api/auth/csrf') return Response.json({ header_name: 'X-CSRF-TOKEN', token: 'synthetic-token' })
  if (path === '/api/health') return Response.json({ status: 'UP' })
  if (path === '/api/notifications/unread-count') return Response.json({ unread_count: 0, checked_at: application.created_at })
  if (path === `/api/assets/${ready.id}/plan-impact`) return Response.json({ ...deletionImpact,
    tombstoned: Boolean(records[0]?.delete_requested_at), plan_bodies_purged: Boolean(records[0]?.deletion?.derived_purged) })
  return null
}
async function confirmDeletion(events: ReturnType<typeof userEvent.setup>, page: ReturnType<typeof within>) {
  const button = page.getByRole('button', { name: '确认删除' })
  await waitFor(() => expect(button).toBeEnabled())
  await events.click(button)
}

describe('owned interview originals', () => {
  it('requires a readable impact preview and distinguishes retained user edits and facts before explicit deletion', async () => {
    records = [ready]
    let impactReads = 0
    let deletes = 0
    let release: ((response: Response) => void) | undefined
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path.endsWith('/plan-impact') && ++impactReads === 1) return new Promise<Response>(resolve => { release = resolve })
      if (path.endsWith('/delete')) { deletes++; records = [failedDeletion]; return Response.json(records[0]) }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('button', { name: '删除素材' }))
    const confirmation = within(screen.getByRole('group', { name: '确认删除素材' }))
    try {
      await waitFor(() => expect(release).toBeDefined())
      expect(confirmation.getByRole('button', { name: '确认删除' })).toBeDisabled()
      await act(async () => { release?.(apiError(503, 'DEPENDENCY_UNAVAILABLE', '删除影响暂不可用。')) })
      expect(await confirmation.findByRole('alert')).toHaveTextContent('删除影响暂不可用')
      expect(confirmation.getByRole('button', { name: '确认删除' })).toBeDisabled()
      expect(deletes).toBe(0)
      await events.click(confirmation.getByRole('button', { name: '重新加载' }))
      expect(await confirmation.findByText(/2 份计划 · 3 个任务 · 2 个日程/)).toBeVisible()
      expect(confirmation.getByText(/1 个任务、1 个日程、2 条通知/)).toBeVisible()
      expect(confirmation.getByText(/5 条完成事实/)).toBeVisible()
      expect(confirmation.getByText(/预览不是锁定的最终范围/)).toBeVisible()
      expect(confirmation.getByRole('button', { name: '确认删除' })).toBeEnabled()
      await events.click(confirmation.getByRole('button', { name: '确认删除' }))
      await waitFor(() => expect(deletes).toBe(1))
    } finally { await act(async () => { release?.(Response.json(deletionImpact)) }) }
  })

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
        records = [{ ...ready, version: 5, state: 'DELETING', can_download: false, delete_requested_at: '2026-01-02T00:00:00Z',
          deletion: { original_erased: false, derived_purged: false, derived_purged_at: null } }]
        return Response.json(records[0])
      }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('button', { name: '删除素材' }))
    expect(deletes).toBe(0)
    await confirmDeletion(events, within(screen.getByRole('group', { name: '确认删除素材' })))
    await waitFor(() => expect(screen.queryByRole('button', { name: '下载已核验原件' })).not.toBeInTheDocument())
    expect(screen.getByRole('article')).toHaveTextContent('正在清理素材')
    expect(screen.getByRole('article')).not.toHaveTextContent('素材清理完成')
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

  it('distinguishes the committed original barrier from failed derived cleanup and exposes explicit recovery', async () => {
    records = [failedDeletion]
    let retryBody: unknown
    const retriedJob: NonNullable<Asset['cleanup']> = {
      ...cleanupJob, id: crypto.randomUUID(), input_snapshot_id: crypto.randomUUID(), state: 'QUEUED', version: 0,
      steps: cleanupJob.steps.map((step, index) => ({
        ...step, id: crypto.randomUUID(), state: index ? 'BLOCKED' : 'QUEUED', attempt: 0, result_id: null, last_error: null,
      })),
    }
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path.endsWith('/retry')) {
        retryBody = JSON.parse(String(init?.body))
        expect(new Headers(init?.headers).get('Idempotency-Key')).toBeTruthy()
        records = [{
          ...failedDeletion, state: 'DELETING', version: 6, can_retry: false, problem: null,
          cleanup: retriedJob,
          deletion: { original_erased: false, derived_purged: false, derived_purged_at: null },
        }]
        return Response.json(records[0])
      }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    const progress = await screen.findByLabelText('素材清理进度')
    expect(within(progress).getByText('原件存储').parentElement).toHaveTextContent('已清理')
    expect(within(progress).getByText('派生正文与索引').parentElement).toHaveTextContent('等待恢复')
    expect(progress).toHaveTextContent('本轮尝试 3 / 3')
    expect(screen.queryByText('素材清理完成')).not.toBeInTheDocument()
    await events.click(screen.getByRole('button', { name: '重试清理' }))
    expect(await screen.findByText('正在清理素材')).toBeVisible()
    expect(retryBody).toEqual({ version: 5 })
    records = [{ ...records[0], state: 'DELETED', version: 7, file_name: '已删除素材',
      cleanup: { ...retriedJob, state: 'COMPLETED', version: 4, steps: retriedJob.steps.map(step =>
        ({ ...step, state: 'COMPLETED', attempt: 1, result_id: crypto.randomUUID() })) },
      deletion: { original_erased: true, derived_purged: true, derived_purged_at: '2026-01-02T00:01:00Z' } }]
    await events.click(screen.getByRole('button', { name: '刷新状态' }))
    expect(await screen.findByText('素材清理完成')).toBeVisible()
    expect(within(screen.getByLabelText('素材清理进度')).getAllByText('已清理')).toHaveLength(2)
    expect(screen.queryByRole('button', { name: '下载已核验原件' })).not.toBeInTheDocument()
    expect(screen.getByText(/未知费用不会清零/)).toBeVisible()
  })

  it('shows legacy original-only cleanup as pending derived work, never complete deletion', async () => {
    records = [{ ...failedDeletion, state: 'DELETING', problem: null,
      cleanup: { ...cleanupJob, processor_version: 'original-v1', state: 'COMPLETED', steps: [cleanupJob.steps[0]] } }]
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    mount()
    expect(await screen.findByRole('button', { name: '继续清理派生数据' })).toBeVisible()
    expect(within(screen.getByLabelText('素材清理进度')).getByText('派生正文与索引').parentElement).toHaveTextContent('待接续清理')
    expect(screen.queryByText('素材清理完成')).not.toBeInTheDocument()
  })

  it('applies the deletion receipt before a delayed list read and evicts only affected private content caches', async () => {
    records = [ready]
    const contentKey = ['evidence', user.id, 'revision', ready.id, 'earlier-revision']
    const parseKey = ['material-parses', user.id, ready.id]
    const searchKey = ['evidence', user.id, 'search', application.id, interview.id, 'private']
    const otherKey = ['evidence', user.id, 'document', '77777777-7777-4777-8777-777777777777']
    const analysisKey = ['analyses', user.id, 'detail', 'synthetic-review']
    const analysisHistoryKey = ['analyses', user.id, 'history', 'synthetic-review']
    const planKey = ['plans', user.id, application.id, interview.id, 'synthetic-review', 'plan', 'synthetic-plan']
    const planStatusKey = [...planKey, 'submission', 'synthetic-submission']
    const foreignAnalysisKey = ['analyses', '77777777-7777-4777-8777-777777777777', 'detail', 'foreign-review']
    const foreignPlanKey = ['plans', '77777777-7777-4777-8777-777777777777', 'plan', 'foreign-plan']
    const derivedKeys = [
      ['learning-tasks', user.id, 'OPEN', '', '', ''], ['learning-task', user.id, learningTask.id],
      ['learning-completions', user.id, learningTask.id], ['calendar', user.id, 'from', 'to'],
      ['calendar-event', user.id, 'synthetic-event'], ['calendar-settings', user.id],
      ['calendar-agenda', user.id, 'from', 'to'], ['overview', user.id],
      ['reminder-settings', user.id, application.id, interview.id], ['notifications', user.id, false],
    ]
    const manualQuestionKey = ['learning-question', user.id, question.id]
    queryClient.setQueryData(manualQuestionKey, question)
    for (const key of derivedKeys) queryClient.setQueryData(key, { text: 'synthetic derived private content' })
    for (const key of [contentKey, parseKey, searchKey, otherKey, analysisKey, planKey]) {
      queryClient.setQueryData(key, { text: 'synthetic cached private content' })
    }
    let analysisSignal: AbortSignal | undefined
    let releaseAnalysis: ((value: { text: string }) => void) | undefined
    const analysis = queryClient.fetchQuery({
      queryKey: analysisHistoryKey,
      queryFn: ({ signal }) => {
        analysisSignal = signal
        return new Promise<{ text: string }>(resolve => { releaseAnalysis = resolve })
      },
    }).catch(error => error)
    let planSignal: AbortSignal | undefined
    let releasePlan: ((value: { state: string }) => void) | undefined
    const planStatus = queryClient.fetchQuery({
      queryKey: planStatusKey,
      queryFn: ({ signal }) => {
        planSignal = signal
        return new Promise<{ state: string }>(resolve => { releasePlan = resolve })
      },
    }).catch(error => error)
    let deleted = false
    let release: ((response: Response) => void) | undefined
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path.endsWith('/delete')) {
        deleted = true
        records = [{ ...failedDeletion, state: 'DELETING', problem: null, can_retry: false,
          cleanup: { ...cleanupJob, state: 'QUEUED', version: 0,
            steps: cleanupJob.steps.map((step, index) => ({ ...step, state: index ? 'BLOCKED' : 'QUEUED', attempt: 0, result_id: null, last_error: null })) },
          deletion: { original_erased: false, derived_purged: false, derived_purged_at: null } }]
        return Response.json(records[0])
      }
      if (deleted && path.startsWith('/api/assets?')) return new Promise<Response>(resolve => { release = resolve })
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    const deleteButton = await screen.findByRole('button', { name: '删除素材' })
    const savedPlanKey = `offerflow:private:${user.id}:plans:submissions:synthetic-original-operation`
    const otherSavedPlanKey = 'offerflow:private:77777777-7777-4777-8777-777777777777:plans:submissions:synthetic-foreign-operation'
    window.sessionStorage.setItem(savedPlanKey, 'synthetic original operation metadata')
    window.sessionStorage.setItem(otherSavedPlanKey, 'synthetic foreign operation metadata')
    queryClient.setQueryData(foreignAnalysisKey, { text: 'synthetic cached private content' })
    queryClient.setQueryData(foreignPlanKey, { text: 'synthetic other-owner plan' })
    queryClient.setQueryData(['notification-count', user.id], { unread_count: 7, checked_at: application.created_at })
    expect(queryClient.getQueryData(foreignAnalysisKey)).toEqual({ text: 'synthetic cached private content' })
    await events.click(deleteButton)
    expect(screen.getByRole('group', { name: '确认删除素材' })).toHaveTextContent('关联复盘的输入、过程与报告')
    await confirmDeletion(events, within(screen.getByRole('group', { name: '确认删除素材' })))
    await waitFor(() => expect(release).toBeDefined())
    expect(screen.getByRole('article')).toHaveTextContent('正在清理素材')
    expect(screen.queryByRole('button', { name: '下载已核验原件' })).not.toBeInTheDocument()
    for (const key of [contentKey, parseKey, searchKey, analysisKey, analysisHistoryKey, planKey, planStatusKey]) expect(queryClient.getQueryData(key)).toBeUndefined()
    for (const key of derivedKeys) expect(queryClient.getQueryData(key)).toBeUndefined()
    await waitFor(() => expect(queryClient.getQueryData(['notification-count', user.id])).toEqual({
      unread_count: 0, checked_at: application.created_at,
    }))
    expect(queryClient.getQueryData(manualQuestionKey)).toEqual(question)
    expect(queryClient.getQueryData(otherKey)).toEqual({ text: 'synthetic cached private content' })
    expect(queryClient.getQueryData(foreignAnalysisKey)).toEqual({ text: 'synthetic cached private content' })
    expect(queryClient.getQueryData(foreignPlanKey)).toEqual({ text: 'synthetic other-owner plan' })
    expect(window.sessionStorage.getItem(savedPlanKey)).toBeNull()
    expect(window.sessionStorage.getItem(otherSavedPlanKey)).toBe('synthetic foreign operation metadata')
    expect(analysisSignal?.aborted).toBe(true)
    expect(isCancelledError(await analysis)).toBe(true)
    expect(planSignal?.aborted).toBe(true)
    expect(isCancelledError(await planStatus)).toBe(true)
    await act(async () => {
      releaseAnalysis?.({ text: 'synthetic late private report' })
      releasePlan?.({ state: 'COMPLETED' })
      release?.(Response.json({ items: records, next_cursor: null }))
    })
    expect(queryClient.getQueryData(analysisHistoryKey)).toBeUndefined()
    expect(queryClient.getQueryData(planStatusKey)).toBeUndefined()
    expect(window.sessionStorage.getItem(savedPlanKey)).toBeNull()
  })

  it('closes a mounted task draft and prevents an abort-ignoring old task read from restoring deleted source text', async () => {
    records = [ready]
    const original = { ...learningTask, title: 'synthetic private task', notes: 'synthetic source details' }
    const redacted = { ...original, title: '已清理的计划任务', notes: null, version: 1 }
    let deleted = false
    let reads = 0
    let late: ((response: Response) => void) | undefined
    let signal: AbortSignal | undefined
    vi.stubGlobal('fetch', vi.fn(async (path: string, init?: RequestInit) => {
      if (path === `/api/learning/tasks/${original.id}`) {
        if (deleted) return Response.json(redacted)
        if (++reads === 1) return Response.json(original)
        signal = init?.signal ?? undefined
        return new Promise<Response>(resolve => { late = resolve })
      }
      if (path.startsWith(`/api/learning/tasks/${original.id}/completions`)) return Response.json({ items: [], next_before: null })
      if (path.endsWith('/delete')) { deleted = true; records = [failedDeletion]; return Response.json(records[0]) }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    const task = within(mount(`/learning/tasks/${original.id}`).container)
    await events.click(await task.findByRole('button', { name: '编辑任务' }))
    await events.type(task.getByLabelText('任务名称'), ' unsaved private draft')
    void queryClient.invalidateQueries({ queryKey: ['learning-task', user.id, original.id] })
    await waitFor(() => expect(late).toBeDefined())
    const materials = within(mount().container)
    try {
      await events.click(await materials.findByRole('button', { name: '删除素材' }))
      await confirmDeletion(events, materials)
      expect(await task.findByText(redacted.title)).toBeVisible()
      expect(task.queryByLabelText('任务名称')).not.toBeInTheDocument()
      expect(task.queryByText(original.notes)).not.toBeInTheDocument()
      expect(signal?.aborted).toBe(true)
      await act(async () => { late?.(Response.json(original)) })
      expect(queryClient.getQueryData(['learning-task', user.id, original.id])).toEqual(redacted)
      expect(task.queryByText(original.title)).not.toBeInTheDocument()
    } finally { await act(async () => { late?.(Response.json(original)) }) }
  })

  it('discards the mounted calendar editor rather than retaining its copied source title and notes', async () => {
    records = [ready]
    const event: CalendarEvent = {
      id: '55555555-5555-4555-8555-555555555555', title: 'synthetic private preparation', kind: 'PREPARATION',
      status: 'SCHEDULED', starts_at: '2026-12-03T08:00:00Z', ends_at: '2026-12-03T09:00:00Z', time_zone: 'UTC',
      application_id: application.id, interview_id: null, learning_task_id: learningTask.id,
      notes: 'synthetic private calendar notes', deadline_at: null, version: 0,
      created_at: application.created_at, updated_at: application.updated_at,
    }
    const settings = { revision: 1, time_zone: 'UTC', time_zone_confirmed: true }
    let deleted = false
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path === '/api/calendar/settings') return Response.json(settings)
      if (path === `/api/calendar/events/${event.id}`) return Response.json(event)
      if (path.startsWith('/api/calendar?')) return Response.json({ settings, events: deleted ? [] : [event], availability: [] })
      if (path === `/api/learning/tasks/${learningTask.id}`) return Response.json(learningTask)
      if (path.startsWith('/api/learning/tasks')) return Response.json({ items: [learningTask], next_cursor: null })
      if (path.endsWith('/delete')) { deleted = true; records = [failedDeletion]; return Response.json(records[0]) }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    const calendar = within(mount(`/calendar?event=${event.id}`).container)
    await events.type(await calendar.findByLabelText('日程备注（选填）'), ' unsaved private draft')
    const materials = within(mount().container)
    await events.click(await materials.findByRole('button', { name: '删除素材' }))
    await confirmDeletion(events, materials)
    await waitFor(() => expect(calendar.queryByLabelText('日程备注（选填）')).not.toBeInTheDocument())
    expect(calendar.queryByText(event.title)).not.toBeInTheDocument()
    expect(calendar.queryByText(/unsaved private draft/)).not.toBeInTheDocument()
  })

  it.each(['response', 'callback'])('does not repopulate reminder settings across a delayed %s after deletion and a failed fresh read', async stage => {
    records = [ready]
    const path = `/api/applications/${application.id}/interviews/${interview.id}/reminders`
    const oldNotes = 'synthetic old reminder snapshot'
    const settings: ReminderSettings = { interview: { ...interview, status: 'PLANNED', notes: oldNotes },
      minutes: [], version: 0, reminders: [] }
    let deleted = false
    let late: ((response: Response) => void) | undefined
    let releaseCallback: (() => void) | undefined
    let callbackEntered = false
    const callbackGate = new Promise<void>(resolve => { releaseCallback = resolve })
    const mutationCache = queryClient.getMutationCache()
    const previousSuccess = mutationCache.config.onSuccess
    if (stage === 'callback') mutationCache.config.onSuccess = async (...args) => {
      await previousSuccess?.(...args)
      if (args[3].options.mutationKey?.[0] === 'save-reminders') {
        callbackEntered = true
        await callbackGate
      }
    }
    vi.stubGlobal('fetch', vi.fn(async (url: string, init?: RequestInit) => {
      if (url === path && init?.method === 'PUT') return stage === 'callback'
        ? Response.json({ ...settings, minutes: [60], version: 1 })
        : new Promise<Response>(resolve => { late = resolve })
      if (url === path) return deleted ? apiError(404, 'NOT_FOUND', '提醒来源已不可读。') : Response.json(settings)
      if (url.endsWith('/delete')) { deleted = true; records = [failedDeletion]; return Response.json(records[0]) }
      const response = base(url)
      if (response) return response
      throw new Error(`Unexpected request: ${url}`)
    }))
    const events = userEvent.setup()
    try {
      const reminders = within(mount(path.slice(4)).container)
      await events.click(await reminders.findByRole('checkbox', { name: /提前 1 小时/ }))
      await events.click(reminders.getByRole('button', { name: '保存提醒设置' }))
      await waitFor(() => stage === 'callback' ? expect(callbackEntered).toBe(true) : expect(late).toBeDefined())
      const materials = within(mount().container)
      await events.click(await materials.findByRole('button', { name: '删除素材' }))
      await confirmDeletion(events, materials)
      expect(await reminders.findByRole('alert')).toHaveTextContent('提醒来源已不可读')
      await act(async () => { late?.(Response.json({ ...settings, minutes: [60], version: 1 })); releaseCallback?.() })
      expect(reminders.queryByText(oldNotes)).not.toBeInTheDocument()
      expect(queryClient.getQueryData(['reminder-settings', user.id, application.id, interview.id])).toBeUndefined()
      expect(JSON.stringify(queryClient.getMutationCache().getAll().map(item => item.state.data))).not.toContain('synthetic old reminder snapshot')
    } finally {
      await act(async () => { late?.(Response.json(settings)); releaseCallback?.() })
      mutationCache.config.onSuccess = previousSuccess
    }
  })

  it('does not keep a late private notification receipt or refresh the new view for the retired read action', async () => {
    records = [ready]
    const original: NotificationItem = {
      id: 'aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa', application_id: application.id, interview_id: null,
      event_id: '55555555-5555-4555-8555-555555555555', company_name: application.company_name, round_name: 'Preparation',
      event_title: 'synthetic private reminder title', starts_at: '2026-12-03T08:00:00Z', due_at: '2026-12-03T07:00:00Z',
      offset_minutes: 60, created_at: application.created_at, read_at: null, context: 'CURRENT',
    }
    let deleted = false
    let reads = 0
    let late: ((response: Response) => void) | undefined
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path === `/api/notifications/${original.id}/read`) return new Promise<Response>(resolve => { late = resolve })
      if (path === '/api/notifications') {
        reads++
        return Response.json({ items: [{ ...original, event_title: deleted ? '已清理的准备提醒' : original.event_title }], next_cursor: null })
      }
      if (path.endsWith('/delete')) { deleted = true; records = [failedDeletion]; return Response.json(records[0]) }
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    const notifications = within(mount('/notifications').container)
    await events.click(await notifications.findByRole('button', { name: '标记已读' }))
    await waitFor(() => expect(late).toBeDefined())
    const materials = within(mount().container)
    try {
      await events.click(await materials.findByRole('button', { name: '删除素材' }))
      await confirmDeletion(events, materials)
      expect(await notifications.findByText('已清理的准备提醒')).toBeVisible()
      const freshReads = reads
      await act(async () => { late?.(Response.json({ ...original, read_at: application.created_at })) })
      expect(reads).toBe(freshReads)
      expect(notifications.queryByText('这条通知已标记为已读。')).not.toBeInTheDocument()
      expect(JSON.stringify(queryClient.getMutationCache().getAll().map(item => item.state.data))).not.toContain(original.event_title)
    } finally { await act(async () => { late?.(Response.json(original)) }) }
  })

  it('rejects a successful deletion label without a complete durable progress record', async () => {
    records = [{ ...failedDeletion, state: 'DELETED' }]
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    mount()
    expect(await screen.findByRole('alert')).toBeVisible()
    expect(screen.queryByRole('article')).not.toBeInTheDocument()
    expect(screen.queryByText('素材清理完成')).not.toBeInTheDocument()
  })

  it('does not replace newer cleanup progress with a late command receipt at the same asset version', async () => {
    records = [failedDeletion]
    const queued: Asset = { ...failedDeletion, state: 'DELETING', version: 6, can_retry: false, problem: null,
      cleanup: { ...cleanupJob, id: crypto.randomUUID(), input_snapshot_id: crypto.randomUUID(), state: 'QUEUED', version: 0,
        steps: cleanupJob.steps.map((step, index) => ({ ...step, id: crypto.randomUUID(), state: index ? 'BLOCKED' : 'QUEUED', attempt: 0, result_id: null, last_error: null })) },
      deletion: { original_erased: false, derived_purged: false, derived_purged_at: null } }
    let receipt: ((response: Response) => void) | undefined
    let refresh: ((response: Response) => void) | undefined
    let holdRefresh = false
    vi.stubGlobal('fetch', vi.fn(async (path: string) => {
      if (path.endsWith('/retry')) return new Promise<Response>(resolve => { receipt = resolve })
      if (holdRefresh && path.startsWith('/api/assets?')) return new Promise<Response>(resolve => { refresh = resolve })
      const response = base(path)
      if (response) return response
      throw new Error(`Unexpected request: ${path}`)
    }))
    const events = userEvent.setup()
    mount()
    await events.click(await screen.findByRole('button', { name: '重试清理' }))
    await waitFor(() => expect(receipt).toBeDefined())
    if (!queued.cleanup) throw new Error('Missing synthetic retry job')
    records = [{ ...queued, cleanup: { ...queued.cleanup, version: 2,
      steps: queued.cleanup.steps.map((step, index) => ({ ...step, state: index ? 'QUEUED' : 'COMPLETED',
        attempt: index ? 0 : 1, result_id: index ? null : crypto.randomUUID() })) },
      deletion: { original_erased: true, derived_purged: false, derived_purged_at: null } }]
    await events.click(screen.getByRole('button', { name: '刷新状态' }))
    await waitFor(() => {
      expect(screen.getByRole('article')).toHaveTextContent('版本 6')
      expect(within(screen.getByLabelText('素材清理进度')).getByText('派生正文与索引').parentElement).toHaveTextContent('等待处理')
    })
    holdRefresh = true
    await act(async () => { receipt?.(Response.json(queued)) })
    await waitFor(() => expect(refresh).toBeDefined())
    expect(within(screen.getByLabelText('素材清理进度')).getByText('原件存储').parentElement).toHaveTextContent('已清理')
    expect(screen.queryByText('素材清理完成')).not.toBeInTheDocument()
    await act(async () => { refresh?.(Response.json({ items: records, next_cursor: null })) })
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
