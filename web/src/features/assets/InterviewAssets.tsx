import { useRef, useState } from 'react'
import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import type { InfiniteData } from '@tanstack/react-query'
import { Link, useOutletContext, useParams } from 'react-router'
import { z } from 'zod'
import { api, ApiError, interviewStatuses } from '../../api/client'
import type { User } from '../../api/client'
import { assetsApi } from '../../api/assets'
import type { Asset, AssetKind, AssetPage, PlanDeletionImpact } from '../../api/assets'
import { ErrorNotice, Loading } from '../../components/Feedback'
import { clearPrivateSessionState, isCurrentUser, privateSessionPrefix } from '../../session'
import { discardDerivedData } from '../../privateData'
import { MaterialParsing } from '../parsing/MaterialParsing'
import { AssetPreview } from './AssetPreview'

const kinds: { value: AssetKind; label: string; accept: string; limit: number; hint: string }[] = [
  { value: 'AUDIO', label: '面试录音', accept: '.mp3,.m4a,.wav', limit: 200_000_000, hint: 'MP3 / M4A / WAV · 200 MB · 最多 60 分钟' },
  { value: 'IMAGE', label: '图片', accept: '.png,.jpg,.jpeg', limit: 10_000_000, hint: 'PNG / JPEG · 10 MB · 每边最多 10,000 像素，总计 4,000 万像素' },
  { value: 'PDF', label: 'PDF 文档', accept: '.pdf', limit: 20_000_000, hint: 'PDF · 20 MB · 最多 100 页 · 不支持加密文件' },
]
const states: Record<Asset['state'], string> = {
  WAITING_UPLOAD: '等待上传', UPLOADING: '传输中 / 等待回执', UPLOAD_FAILED: '上传未确认', UPLOAD_EXPIRED: '上传已过期',
  WAITING_CONFIRMATION: '原件已入库 · 待提交核验', QUEUED: '等待后台核验', VERIFYING: '正在核验', RETRY_WAIT: '等待有限重试',
  READY: '核验通过', REJECTED: '核验未通过', FAILED: '处理失败', DELETING: '正在清理素材', DELETE_FAILED: '清理未完成', DELETED: '素材清理完成',
}
const problems: Record<NonNullable<Asset['problem']>, string> = {
  TYPE_MISMATCH: '实际格式与文件名或所选类型不一致，或包含不支持的内容。请上传正确文件。',
  CORRUPT_MEDIA: '文件无法完整解码，可能损坏或不完整。请检查原文件后重新上传。',
  LIMIT_EXCEEDED: '文件超过大小、时长、页数、像素或解码资源限制。请缩小文件后重新上传。',
  ENCRYPTED_PDF: '不支持加密 PDF。请先在本地导出未加密副本。',
  FILE_CHANGED: '存储内容与上传时的摘要不一致，已阻止原件访问。',
  DISPATCH_FAILED: '任务派发次数已用尽。依赖恢复后可显式重试，历史尝试不会被清除。',
  EXECUTION_FAILED: '本轮处理未成功。依赖恢复后可按下方允许的操作重试。',
  INPUT_UNAVAILABLE: '本次处理输入已失效，不能继续重试。',
}
const pending = new Set<Asset['state']>(['UPLOADING', 'QUEUED', 'VERIFYING', 'RETRY_WAIT', 'DELETING'])
const size = (bytes: number) => bytes < 1_000_000 ? `${(bytes / 1000).toFixed(1)} KB` : `${(bytes / 1_000_000).toFixed(2)} MB`
const newerJob = (current: Asset['cleanup'], incoming: Asset['cleanup']) =>
  Boolean(current && incoming && current.id === incoming.id && current.version > incoming.version)

export function InterviewAssetsPage() {
  const { id, interview } = useParams()
  if (!z.uuid().safeParse(id).success || !z.uuid().safeParse(interview).success || !id || !interview) {
    return <main className="page"><ErrorNotice error={new Error('投递或面试编号格式不正确。')} /></main>
  }
  return <InterviewAssets key={`${id}:${interview}`} applicationId={id} interviewId={interview} />
}

function InterviewAssets({ applicationId, interviewId }: { applicationId: string; interviewId: string }) {
  const user = useOutletContext<User>()
  const cache = useQueryClient()
  const listKey = ['assets', user.id, applicationId, interviewId]
  const application = useQuery({ queryKey: ['application', user.id, applicationId], enabled: () => isCurrentUser(user.id),
    queryFn: ({ signal }) => api.application(user.id, applicationId, signal) })
  const interview = useQuery({ queryKey: ['interview', user.id, applicationId, interviewId], enabled: () => isCurrentUser(user.id),
    queryFn: ({ signal }) => api.interview(user.id, applicationId, interviewId, signal) })
  const records = useInfiniteQuery({
    queryKey: listKey, enabled: () => isCurrentUser(user.id) && Boolean(application.data) && Boolean(interview.data),
    initialPageParam: '', queryFn: ({ pageParam, signal }) => assetsApi.list(user.id, applicationId, interviewId, pageParam, signal),
    getNextPageParam: (last) => last.next_cursor ?? undefined,
    refetchInterval: (query) => query.state.status !== 'error' && query.state.data?.pages.some((page) => page.items.some((asset) => pending.has(asset.state))) ? 2000 : false,
  })
  const [kind, setKind] = useState<AssetKind>('AUDIO')
  const [file, setFile] = useState<File | null>(null)
  const [message, setMessage] = useState('')
  const [phase, setPhase] = useState('')
  const input = useRef<HTMLInputElement>(null)
  const draft = useRef<{ file: File; kind: AssetKind; key: string; completeKey: string; sent: boolean } | null>(null)
  const refresh = async (updated?: Asset) => {
    if (!isCurrentUser(user.id)) return
    if (updated) {
      await cache.cancelQueries({ queryKey: listKey })
      if (!isCurrentUser(user.id)) return
      cache.setQueryData<InfiniteData<AssetPage, string>>(listKey, current => current && ({
        ...current, pages: current.pages.map(page => ({
          ...page, items: page.items.map(item => {
            if (item.id !== updated.id || item.version > updated.version) return item
            // Asset rows and processing jobs have independent versions.
            if (item.version === updated.version && (newerJob(item.cleanup, updated.cleanup) || newerJob(item.verification, updated.verification))) return item
            return updated
          }),
        })),
      }))
    }
    void cache.invalidateQueries({ queryKey: listKey })
  }
  const clearFile = () => { setFile(null); draft.current = null; if (input.current) input.current.value = '' }
  const upload = useMutation({
    mutationKey: ['asset-upload', user.id, interviewId],
    mutationFn: async () => {
      if (!file) throw new Error('请先选择一个文件。')
      const rule = kinds.find((option) => option.value === kind)!
      const suffix = file.name.slice(file.name.lastIndexOf('.')).toLowerCase()
      if (!file.size || file.size > rule.limit || !rule.accept.split(',').includes(suffix)) {
        throw new Error(`请检查文件类型和大小：${rule.hint}。`)
      }
      if (draft.current && (draft.current.file !== file || draft.current.kind !== kind)) {
        throw new Error('上次提交结果尚未确认，请先核对素材列表；清空选择后才能发起另一份上传。')
      }
      draft.current ??= { file, kind, key: crypto.randomUUID(), completeKey: crypto.randomUUID(), sent: false }
      const attempt = draft.current
      setPhase('正在建立素材记录…')
      let asset = await assetsApi.initialize(user.id, {
        application_id: applicationId, interview_id: interviewId, file_name: file.name,
        declared_content_type: file.type || 'application/octet-stream', kind, bytes: file.size,
      }, attempt.key)
      void refresh()
      if (asset.state === 'WAITING_UPLOAD') {
        if (attempt.sent) throw new Error('上传请求已经发出，请先刷新记录核对状态，不会自动重发文件。')
        attempt.sent = true
        setPhase('正在传输原件，请勿关闭页面…')
        asset = await assetsApi.upload(user.id, asset.id, asset.version, file)
      }
      if (asset.can_confirm) {
        setPhase('原件已入库，正在提交后台核验…')
        asset = await assetsApi.command(user.id, asset.id, 'complete', asset.version, attempt.completeKey)
      }
      if (['UPLOAD_FAILED', 'UPLOAD_EXPIRED', 'UPLOADING'].includes(asset.state)) {
        throw new Error('上传结果需核对。请在记录中刷新或核对存储回执；不会自动覆盖原件。')
      }
      return asset
    },
    onSuccess: (asset) => {
      if (!isCurrentUser(user.id)) return
      clearFile()
      setMessage(`${asset.file_name}：${states[asset.state]}。上传成功不代表内容已通过核验。`)
    },
    onSettled: (updated) => { if (isCurrentUser(user.id)) { setPhase(''); return refresh(updated) } },
  })
  if (application.isPending || interview.isPending) return <Loading />
  if (application.isError || interview.isError || !application.data || !interview.data) {
    return <main className="page"><Link className="back-link" to={`/applications/${applicationId}`}>← 返回投递详情</Link>
      <ErrorNotice error={application.error || interview.error} onRetry={() => { void application.refetch(); void interview.refetch() }} /></main>
  }
  const assets = records.data?.pages.flatMap((page) => page.items) ?? []
  const choice = kinds.find((option) => option.value === kind)!
  return <main className="page narrow-page">
    <Link className="back-link" to={`/applications/${applicationId}`}>← {application.data.company_name} · 投递详情</Link>
    <div className="page-heading"><div><span className="section-label">留好原件，为每一轮准备积累依据</span><h1>面试素材</h1>
      <p className="detail-job">{application.data.job_title} · {interview.data.round_name}</p></div>
      <span className="stage-pill">{interviewStatuses.find((status) => status.value === interview.data.status)?.label}</span></div>
    <div className="asset-scope-note"><strong>私有原件 · 先核验，再访问</strong>
      <p>仅本人可访问这轮素材。核验只检查真实格式和资源限制，不会自动解析或调用 AI。核验后可查看明确标记的模拟解析；协议适配器默认关闭，启用后也需另行选择并确认发送范围和费用。请仅上传你有权使用的文件。</p></div>
    <Link className="back-link" to={`/applications/${applicationId}/interviews/${interviewId}/evidence`}>查看本轮证据、修订与检索 →</Link>
    <section className="panel asset-upload" aria-labelledby="upload-title">
      <span className="section-label">添加到当前面试</span><h2 id="upload-title">上传一份素材</h2>
      <form className="form-stack" onSubmit={(event) => { event.preventDefault(); setMessage(''); upload.mutate() }}>
        <fieldset className="form-stack" disabled={upload.isPending}>
          <label>素材类型<select value={kind} onChange={(event) => { setKind(z.enum(['AUDIO', 'IMAGE', 'PDF']).parse(event.target.value)); upload.reset() }}>
            {kinds.map((option) => <option value={option.value} key={option.value}>{option.label}</option>)}</select></label>
          <label className="asset-file">选择文件<input ref={input} type="file" accept={choice.accept} aria-describedby="asset-limits"
            onChange={(event) => { setFile(event.target.files?.[0] ?? null); upload.reset(); setMessage('') }} /></label>
          <p className="field-hint" id="asset-limits">{choice.hint}。大小采用十进制单位；每次一份，不自动压缩或修改原件。</p>
          {file && <p className="asset-selected">{file.name} · {size(file.size)}</p>}
          <div className="form-actions"><button className="button" disabled={!file} type="submit">{upload.isPending ? '正在提交…' : '上传并提交核验'}</button>
            {file && <button className="text-button" type="button" onClick={() => { clearFile(); upload.reset() }}>清空选择（不删除记录）</button>}</div>
        </fieldset>
      </form>
      {phase && <p className="muted" role="status">{phase}</p>}
      <ErrorNotice error={upload.error} />
    </section>
    {message && <p className="success-notice" role="status">{message}</p>}
    <section className="detail-section" aria-labelledby="asset-list-title">
      <div className="section-heading"><div><span className="section-label">刷新后仍从服务器读取</span><h2 id="asset-list-title">这轮的素材记录</h2></div>
        <button className="button button--small button--plain" disabled={records.isFetching} onClick={() => { void records.refetch() }}>刷新状态</button></div>
      <p className="muted">处理中会自动查询状态。长时间排队表示尚未完成，请检查独立 Worker。未完成的上传一小时后进入清理队列；删除后不再允许新读取，但不能撤回已下载的内容。</p>
      <ErrorNotice error={records.error} onRetry={() => { void records.refetch() }} />
      {records.isPending && <Loading />}
      {!records.isPending && !records.isError && !assets.length && <div className="empty-panel">这轮还没有素材。选择一份录音、图片或 PDF，从保留原件开始。</div>}
      {!records.isError && <div className="asset-list">{assets.map((asset) =>
        <AssetCard key={asset.id} asset={asset} owner={user.id} timeZone={user.time_zone} changed={refresh} />)}</div>}
      {!records.isError && records.hasNextPage && <button className="button button--plain load-more" disabled={records.isFetchingNextPage}
        onClick={() => { void records.fetchNextPage() }}>加载更早的素材</button>}
    </section>
  </main>
}

function AssetCard({ asset, owner, timeZone, changed }: {
  asset: Asset; owner: string; timeZone: string; changed: (updated?: Asset) => Promise<void>
}) {
  const cache = useQueryClient()
  const [confirmDelete, setConfirmDelete] = useState(false)
  const [parsingOpen, setParsingOpen] = useState(false)
  const [recoveryCleanupError, setRecoveryCleanupError] = useState<Error | null>(null)
  const attempt = useRef<{ action: 'complete' | 'retry' | 'delete'; version: number; key: string } | null>(null)
  const impact = useQuery({
    queryKey: ['asset-plan-impact', owner, asset.id, asset.version],
    enabled: () => isCurrentUser(owner) && (confirmDelete || Boolean(asset.delete_requested_at)),
    queryFn: ({ signal }) => assetsApi.planImpact(owner, asset.id, signal),
  })
  const action = useMutation({
    mutationKey: ['asset-action', owner, asset.id],
    mutationFn: async (name: 'complete' | 'retry' | 'delete' | 'recover') => {
      if (name === 'delete' && (!impact.isSuccess || impact.isFetching || impact.data.tombstoned)) {
        throw new Error('请先读取删除影响并核对素材状态，再明确确认删除。')
      }
      if (name === 'recover') return assetsApi.recover(owner, asset.id, asset.version)
      if (!attempt.current || attempt.current.action !== name || attempt.current.version !== asset.version) {
        attempt.current = { action: name, version: asset.version, key: crypto.randomUUID() }
      }
      return assetsApi.command(owner, asset.id, name, attempt.current.version, attempt.current.key)
    },
    onSuccess: async (updated) => {
      if (!isCurrentUser(owner)) return
      setConfirmDelete(false)
      if (updated.delete_requested_at) {
        setParsingOpen(false)
        setRecoveryCleanupError(clearPrivateSessionState({ prefix: `${privateSessionPrefix}${owner}:plans:` }))
        const filter = { predicate: (query: { queryKey: readonly unknown[] }) => query.queryKey[1] === owner
          && ((query.queryKey[0] === 'material-parses' && query.queryKey[2] === asset.id)
            || query.queryKey[0] === 'analyses' || query.queryKey[0] === 'plans'
            || (query.queryKey[0] === 'evidence'
              && (query.queryKey.includes(asset.id) || query.queryKey.includes(asset.interview_id)))) }
        const cancelled = cache.cancelQueries(filter)
        cache.removeQueries(filter)
        await Promise.all([cancelled, discardDerivedData(cache, owner)])
      }
    },
    onSettled: (updated) => { if (isCurrentUser(owner)) return changed(updated) },
  })
  const download = useMutation({
    mutationKey: ['asset-download', owner, asset.id],
    mutationFn: async () => {
      const blob = await assetsApi.original(owner, asset.id)
      if (!isCurrentUser(owner)) throw new DOMException('Session changed', 'AbortError')
      if (blob.size !== asset.bytes) throw new ApiError(200, 'INVALID_RESPONSE', '下载长度不符合核验记录，未保存文件。')
      const url = URL.createObjectURL(blob)
      const link = document.createElement('a')
      link.href = url; link.download = asset.file_name
      document.body.append(link); link.click(); link.remove()
      window.setTimeout(() => URL.revokeObjectURL(url), 1000)
    },
  })
  const media = asset.media
  const job = asset.delete_requested_at ? asset.cleanup : asset.verification
  return <article className={`panel asset-card asset-card--${asset.state.toLowerCase()}`} aria-label={asset.file_name}>
    <div className="asset-card-heading"><div><span className="section-label">{kinds.find((kind) => kind.value === asset.kind)?.label} · {size(asset.bytes)}</span>
      <h3>{asset.file_name}</h3></div><span className="asset-status">{states[asset.state]}</span></div>
    <p className="muted">添加于 {new Date(asset.created_at).toLocaleString('zh-CN', { timeZone })} · 版本 {asset.version}</p>
    {media && <p className="asset-proof">{media.format} · {media.duration_millis ? `${(media.duration_millis / 1000).toFixed(2)} 秒` :
      media.pages ? `${media.pages} 页` : `${media.width} × ${media.height} 像素`} · 原件摘要已核对</p>}
    {asset.problem && <p className="asset-problem">{asset.delete_requested_at && asset.problem === 'INPUT_UNAVAILABLE'
      ? '旧清理任务已失效。可明确重试，建立新的一轮有限清理，历史次数不会被清除。' : problems[asset.problem]}</p>}
    {asset.upload_failure && !asset.delete_requested_at && <p className="asset-problem">{asset.upload_failure === 'REMOTE_UNKNOWN'
      ? '存储回执未确认。可以核对同一原件是否入库，不会重发或覆盖文件。'
      : '原件传输未成功。不能继续覆盖此记录，请删除后选择新的上传。'}</p>}
    {asset.state === 'WAITING_UPLOAD' && <p className="muted">尚未接收文件。离开页面后不能恢复浏览器文件选择；可删除此记录后重新上传。</p>}
    {asset.deletion && <DeletionStatus asset={asset} />}
    {asset.delete_requested_at && <div className="asset-scope-note">
      {impact.isPending && <Loading text="正在读取关联计划的清理与保留范围…" />}
      <ErrorNotice error={impact.error} onRetry={() => { void impact.refetch() }} />
      {impact.data && !impact.isError && <PlanImpactSummary impact={impact.data} />}
    </div>}
    {asset.deletion?.original_erased && asset.deletion.derived_purged && asset.state !== 'DELETED'
      && <p className="muted">正文已净化，任务的最终确认尚未完成；请按当前状态等待或重试，已删除内容不会恢复。</p>}
    {asset.state === 'DELETED' && <p className="muted">活动原件已替换为永久空屏障，相关解析、证据正文与修订说明已净化，关联复盘的输入、过程与报告也已清理。保留删除标记和最小处理、用量审计；未知费用不会清零。</p>}
    {asset.delete_requested_at && <p className="muted">已开始的读取和已保存的副本不能撤回。传输临时副本在操作结束或进程重启时清理；备份和供应商副本不在此进度内。</p>}
    {asset.delete_requested_at && asset.can_retry && <p className="muted">重试会重新确认原件屏障，不恢复已删除内容，也不清除历史尝试。</p>}
    {job && !asset.delete_requested_at && <p className="muted">本轮执行 {job.steps[0]?.attempt ?? 0} / {job.steps[0]?.max_attempts ?? 3} 次 · 核验状态独立保存</p>}
    <div className="form-actions asset-actions">
      {asset.can_download && <button className="button button--small button--plain" disabled={download.isPending || action.isPending}
        onClick={() => download.mutate()}>{download.isPending ? '正在核对原件…' : '下载已核验原件'}</button>}
      {asset.can_download && <button className="button button--small button--plain" disabled={action.isPending}
        aria-expanded={parsingOpen} onClick={() => setParsingOpen(value => !value)}>{parsingOpen ? '收起解析记录' : '查看解析记录'}</button>}
      {asset.can_download && <Link className="button button--small button--plain"
        to={`/applications/${asset.application_id}/interviews/${asset.interview_id}/evidence?asset=${asset.id}`}>整理证据与修订</Link>}
      {asset.can_confirm && <button className="button button--small" disabled={action.isPending} onClick={() => action.mutate('complete')}>提交后台核验</button>}
      {asset.can_recover_upload && <button className="button button--small button--plain" disabled={action.isPending} onClick={() => action.mutate('recover')}>核对存储回执</button>}
      {asset.can_retry && <button className="button button--small button--plain" disabled={action.isPending} onClick={() => action.mutate('retry')}>
        {asset.delete_requested_at ? asset.cleanup?.processor_version === 'original-v1' ? '继续清理派生数据' : '重试清理' : '重试处理'}</button>}
      {!asset.delete_requested_at && !confirmDelete && <button className="text-button asset-delete" disabled={action.isPending}
        onClick={() => setConfirmDelete(true)}>删除素材</button>}
    </div>
    {confirmDelete && !asset.delete_requested_at && <div className="asset-delete-confirm" role="group" aria-label="确认删除素材">
      <p>确认后立即停止这份素材及相关正文的新读取，阻止在途结果发布，再依次清理活动原件、解析、全部证据版本及关联复盘的输入、过程与报告。页面会分别显示实际进度；保留最小删除与用量审计，不清零未知费用。操作不能撤销，已开始的读取、已保存文件和备份不能在这里收回。</p>
      {impact.isFetching && <Loading text="正在读取删除影响…" />}
      <ErrorNotice error={impact.error} onRetry={() => { void impact.refetch() }} />
      {impact.data && !impact.isError && <PlanImpactSummary impact={impact.data} />}
      <p className="field-hint">预览不是锁定的最终范围，确认时会重新检查。当前标签页的相关计划、任务、日历和通知视图会重新读取，相关页面的未保存草稿会关闭；独立的问题记录不受影响。</p>
      <div className="form-actions"><button className="button button--small"
        disabled={action.isPending || !impact.isSuccess || impact.isFetching || impact.data.tombstoned}
        onClick={() => action.mutate('delete')}>确认删除</button>
        <button className="text-button" disabled={action.isPending} onClick={() => setConfirmDelete(false)}>保留素材</button></div>
    </div>}
    <ErrorNotice error={action.error || download.error} />
    <ErrorNotice error={recoveryCleanupError} />
    {asset.can_download && <AssetPreview asset={asset} owner={owner} />}
    {asset.can_download && parsingOpen && <MaterialParsing asset={asset} owner={owner} timeZone={timeZone} />}
  </article>
}

function PlanImpactSummary({ impact }: { impact: PlanDeletionImpact }) {
  return <>
    <p><strong>{impact.tombstoned ? '关联范围与保留记录' : '关联范围预览'}</strong>：{impact.plans} 份计划 · {impact.tasks} 个任务 · {impact.events} 个日程。</p>
    <p>仅清理未被改写的生成标题与说明。{impact.edited_tasks_retained} 个任务、{impact.edited_events_retained} 个日程、{impact.edited_notifications_retained} 条通知含有后来编辑的文字，这些文字会保留。</p>
    <p>保留 {impact.completion_facts_retained} 条完成事实，也保留独立手工记录、已读回执和用量审计。保留文字仍可能提及来源，不表示所有相关文字已删除。</p>
    {impact.tombstoned && <p className="field-hint">{impact.plan_bodies_purged
      ? '关联计划正文已净化；这不包括上述保留内容。'
      : '服务端已发出删除标记，关联计划不再可读；计划正文仍待后台清理。请按素材状态核对进度。'}</p>}
  </>
}

function DeletionStatus({ asset }: { asset: Asset }) {
  const deletion = asset.deletion
  if (!deletion) return null
  const stages = [
    { name: 'asset.cleanup', title: '原件存储', done: deletion.original_erased },
    { name: 'asset.purge', title: '派生正文与索引', done: deletion.derived_purged },
  ]
  return <dl className="asset-cleanup-progress" aria-label="素材清理进度">
    {stages.map(stage => {
      const step = asset.cleanup?.steps.find(item => item.name === stage.name)
      const status = stage.done ? '已清理' : step?.state === 'RUNNING' ? '正在处理'
        : step?.state === 'RETRY_WAIT' ? '等待有限重试'
        : step && ['FAILED', 'CANCELLED', 'EXPIRED'].includes(step.state) ? '等待恢复'
        : !step && stage.name === 'asset.purge' ? '待接续清理' : '等待处理'
      return <div key={stage.name}><dt>{stage.title}</dt><dd>{status}
        {step && <small>本轮尝试 {step.attempt} / {step.max_attempts}</small>}</dd></div>
    })}
  </dl>
}
