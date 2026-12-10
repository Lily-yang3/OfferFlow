import { useEffect, useRef, useState } from 'react'
import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Link, useOutletContext, useParams, useSearchParams } from 'react-router'
import { z } from 'zod'
import { api, ApiError } from '../../api/client'
import type { User } from '../../api/client'
import { assetsApi } from '../../api/assets'
import { parsingApi } from '../../api/parsing'
import { evidenceApi } from '../../api/evidence'
import type { EditEvidence, EvidenceDocument, EvidenceRevision, ImportEvidence } from '../../api/evidence'
import { ErrorNotice, Loading } from '../../components/Feedback'
import { isCurrentUser } from '../../session'
import { recordedAt } from '../learning/shared'
import { AssetPreview } from '../assets/AssetPreview'

const sourceName = (source: Pick<EvidenceRevision, 'processor_version' | 'simulated'>) => source.processor_version === 'demo-v1'
  ? '模拟来源' : source.processor_version === 'apple-speech-v1' ? '本机语音识别来源'
    : source.simulated ? '本机协议桩来源' : '协议解析来源'

function useEvidenceWrite<T>(owner: string, submit: (input: T, key: string) => Promise<EvidenceDocument>,
  saved: (document: EvidenceDocument) => void) {
  const cache = useQueryClient()
  const mounted = useRef(true)
  useEffect(() => { mounted.current = true; return () => { mounted.current = false } }, [])
  const attempt = useRef<{ fingerprint: string; key: string; uncertain: boolean } | null>(null)
  const write = useMutation({
    mutationKey: ['evidence-write', owner],
    mutationFn: (input: T) => {
      const fingerprint = JSON.stringify(input)
      if (attempt.current?.uncertain && attempt.current.fingerprint !== fingerprint) {
        throw new Error('上次提交结果尚未确认。请核对当前证据与历史，或恢复原内容重试；不会用新编号重复保存。')
      }
      if (attempt.current?.fingerprint !== fingerprint) attempt.current = { fingerprint, key: crypto.randomUUID(), uncertain: false }
      return submit(input, attempt.current.key)
    },
    onError: (error, input) => {
      if (attempt.current?.fingerprint === JSON.stringify(input)) {
        attempt.current.uncertain = error instanceof ApiError && (error.status === 0 || error.status >= 500 || error.code === 'INVALID_RESPONSE')
      }
    },
    onSuccess: (document) => {
      attempt.current = null
      if (mounted.current && isCurrentUser(owner)) saved(document)
    },
    onSettled: () => { if (isCurrentUser(owner)) void cache.invalidateQueries({ queryKey: ['evidence', owner] }) },
  })
  return { ...write, resetIntent() { attempt.current = null; write.reset() } }
}

export function InterviewEvidencePage() {
  const { id, interview } = useParams()
  const [params] = useSearchParams()
  if (!id || !interview || !z.uuid().safeParse(id).success || !z.uuid().safeParse(interview).success
      || ((params.has('revision') || params.has('evidence')) && !params.has('asset'))
      || (params.has('evidence') && !params.has('revision'))
      || ['asset', 'revision', 'evidence'].some(key => params.has(key) && !z.uuid().safeParse(params.get(key)).success)) {
    return <main className="page"><ErrorNotice error={new Error('投递、面试或证据编号格式不正确。')} /></main>
  }
  return <InterviewEvidence key={`${id.toLowerCase()}:${interview.toLowerCase()}`}
    applicationId={id.toLowerCase()} interviewId={interview.toLowerCase()} />
}

function InterviewEvidence({ applicationId, interviewId }: { applicationId: string; interviewId: string }) {
  const user = useOutletContext<User>()
  const [params, setParams] = useSearchParams()
  const asset = params.get('asset')?.toLowerCase() ?? ''
  const [text, setText] = useState('')
  const [search, setSearch] = useState('')
  const enabled = () => isCurrentUser(user.id)
  const application = useQuery({ queryKey: ['application', user.id, applicationId], enabled,
    queryFn: ({ signal }) => api.application(user.id, applicationId, signal) })
  const interview = useQuery({ queryKey: ['interview', user.id, applicationId, interviewId], enabled,
    queryFn: ({ signal }) => api.interview(user.id, applicationId, interviewId, signal) })
  const scoped = () => enabled() && application.isSuccess && interview.isSuccess
  const assets = useInfiniteQuery({
    queryKey: ['evidence', user.id, 'assets', applicationId, interviewId], enabled: scoped, staleTime: 0, initialPageParam: '',
    queryFn: ({ pageParam, signal }) => assetsApi.list(user.id, applicationId, interviewId, pageParam, signal),
    getNextPageParam: page => page.next_cursor ?? undefined,
  })
  const results = useInfiniteQuery({
    queryKey: ['evidence', user.id, 'search', applicationId, interviewId, search], enabled: scoped, staleTime: 0, initialPageParam: '',
    queryFn: ({ pageParam, signal }) => evidenceApi.search(user.id, applicationId, interviewId, search, pageParam, signal),
    getNextPageParam: page => page.next_cursor ?? undefined,
  })
  const materials = `/applications/${applicationId}/interviews/${interviewId}/materials`
  if (application.isPending || interview.isPending) return <Loading />
  if (application.isError || interview.isError || !application.data || !interview.data) {
    return <main className="page"><Link className="back-link" to={materials}>← 返回面试素材</Link>
      <ErrorNotice error={application.error || interview.error} onRetry={() => { void application.refetch(); void interview.refetch() }} /></main>
  }
  const choices = assets.data?.pages.flatMap(page => page.items).filter(item => !item.delete_requested_at) ?? []
  const hits = results.data?.pages.flatMap(page => page.items) ?? []
  return <main className="page narrow-page evidence-page">
    <Link className="back-link" to={materials}>← {application.data.company_name} · 面试素材</Link>
    <div className="page-heading"><div><span className="section-label">保留来源，也保留每一次修订</span><h1>这轮的证据与修订</h1>
      <p className="detail-job">{application.data.job_title} · {interview.data.round_name}</p></div><span className="stage-pill">来源独立保留</span></div>
    <div className="asset-scope-note"><strong>文字可整理，来源不能被改写</strong>
      <p>每个版本保留模拟、协议桩、协议解析或本机识别标记，人工修订不会改变来源性质。识别器时间也未经人工核对，不提供可信原件跳转。选中证据后可手动回听或查看绑定原件，二者不等同。</p></div>
    <section className="panel evidence-search" aria-labelledby="evidence-search-title">
      <h2 id="evidence-search-title">在当前面试内查找</h2>
      <form className="form-stack" onSubmit={event => { event.preventDefault(); setSearch(text.trim()) }}>
        <label>证据关键词<input type="search" maxLength={200} value={text} onChange={event => setText(event.target.value)}
          placeholder="按当前文字查找，例如：边界条件" /></label>
        <div className="form-actions"><button className="button button--small" type="submit">查找当前证据</button>
          <button className="text-button" type="button" disabled={results.isFetching} onClick={() => { void results.refetch() }}>刷新检索</button></div>
      </form>
      <p className="muted">只匹配本轮有效最新版本的文字；旧版和无法确认的空白片段不参与。不是语义检索。</p>
      <ErrorNotice error={results.error} onRetry={() => { void results.refetch() }} />
      {results.isPending && <Loading />}
      {!results.isPending && !results.isError && !hits.length && <p className="empty-panel">暂无匹配的当前证据。可先从下方素材选择已完成解析，或调整关键词。</p>}
      {!results.isError && <div className="evidence-hits">{hits.map(hit => <article className="evidence-hit" key={`${hit.revision.id}:${hit.id}`}>
        <Link className="back-link" to={`?${new URLSearchParams({ asset: hit.asset_id, revision: hit.revision.id, evidence: hit.id })}`}>
          {hit.file_name} · 版本 {hit.revision.version} · 片段 {hit.item.position}</Link>
        <p>{hit.item.text}</p><span className="field-hint">{sourceName(hit.revision)} · 不可定位到原件内容</span>
      </article>)}</div>}
      {!results.isError && results.hasNextPage && <button className="text-button" disabled={results.isFetchingNextPage}
        onClick={() => { void results.fetchNextPage() }}>加载更多匹配</button>}
    </section>
    <section className="panel evidence-picker" aria-labelledby="evidence-picker-title">
      <h2 id="evidence-picker-title">选择要整理的素材</h2>
      <ErrorNotice error={assets.error} onRetry={() => { void assets.refetch() }} />
      {assets.isPending && <Loading />}
      {!assets.isError && <div className="evidence-choices">{choices.map(item => <button key={item.id}
        className={`evidence-choice${asset === item.id ? ' evidence-choice--selected' : ''}`} aria-pressed={asset === item.id}
        onClick={() => setParams({ asset: item.id })}>{item.file_name}<span>{item.state === 'READY' ? '核验通过' : '尚未可用'}</span></button>)}</div>}
      {!assets.isPending && !assets.isError && !choices.length && <p className="muted">还没有可整理的素材。<Link className="back-link" to={materials}>返回上传</Link></p>}
      {!assets.isError && assets.hasNextPage && <button className="text-button" disabled={assets.isFetchingNextPage}
        onClick={() => { void assets.fetchNextPage() }}>加载更早的素材</button>}
    </section>
    {asset && <EvidenceAsset key={asset} owner={user.id} applicationId={applicationId} interviewId={interviewId}
      assetId={asset} timeZone={user.time_zone} materials={materials} />}
  </main>
}

function EvidenceAsset({ owner, applicationId, interviewId, assetId, timeZone, materials }: {
  owner: string; applicationId: string; interviewId: string; assetId: string; timeZone: string; materials: string
}) {
  const cache = useQueryClient()
  const [params, setParams] = useSearchParams()
  const selected = params.get('revision')?.toLowerCase() ?? ''
  const focusId = params.get('evidence')?.toLowerCase() ?? ''
  const [parseId, setParseId] = useState('')
  const [acknowledged, setAcknowledged] = useState(false)
  const [message, setMessage] = useState('')
  const [latestSeenVersion, setLatestSeenVersion] = useState(0)
  const [draft, setDraft] = useState<(EditEvidence & { id: string }) | null>(null)
  const enabled = () => isCurrentUser(owner)
  const asset = useQuery({ queryKey: ['evidence', owner, 'asset', assetId], enabled, staleTime: 0,
    queryFn: ({ signal }) => assetsApi.get(owner, assetId, signal) })
  const owned = () => enabled() && asset.isSuccess && asset.data.application_id === applicationId
    && asset.data.interview_id === interviewId && !asset.data.delete_requested_at
  const current = useQuery({ queryKey: ['evidence', owner, 'document', assetId], enabled: owned, staleTime: 0,
    queryFn: ({ signal }) => evidenceApi.get(owner, assetId, signal) })
  const old = useQuery({ queryKey: ['evidence', owner, 'revision', assetId, selected], enabled: () => owned() && Boolean(selected), staleTime: 0,
    queryFn: ({ signal }) => evidenceApi.revision(owner, assetId, selected, signal) })
  const history = useInfiniteQuery({
    queryKey: ['evidence', owner, 'history', assetId], enabled: owned, staleTime: 0, initialPageParam: '',
    queryFn: ({ pageParam, signal }) => evidenceApi.history(owner, assetId, pageParam, signal),
    getNextPageParam: page => page.next_cursor ?? undefined,
  })
  const parses = useInfiniteQuery({
    queryKey: ['evidence', owner, 'parses', assetId], enabled: owned, staleTime: 0, initialPageParam: '',
    queryFn: ({ pageParam, signal }) => parsingApi.list(owner, assetId, pageParam, signal),
    getNextPageParam: page => page.next_cursor ?? undefined,
  })
  const adopt = useEvidenceWrite<ImportEvidence>(owner, (input, key) => evidenceApi.import(owner, assetId, input, key), result => {
    setMessage(`请求已保存为证据版本 ${result.revision.version}（${sourceName(result.revision)}）；正在读取当前版本。`)
    setAcknowledged(false); setParams({ asset: assetId })
  })
  const edit = useEvidenceWrite<EditEvidence & { id: string }>(owner, ({ id, ...input }, key) => evidenceApi.edit(owner, id, input, key), result => {
    setMessage(`修订已保存为版本 ${result.revision.version}，原文与旧版本保留；${sourceName(result.revision)}不变。`)
    setDraft(null); setParams({ asset: assetId })
  })
  const document = selected ? old.data : current.data?.document
  const invalidReference = Boolean(focusId && document && !document.items.some(item => item.id === focusId))
  const bodyError = current.error || (selected ? old.error : null) || (invalidReference
    ? new Error('指定的证据片段不属于所选版本。请从修订历史重新打开；不会替换引用或显示整篇内容。') : null)
  const revisions = history.data?.pages.flatMap(page => page.items) ?? []
  const latestVersion = revisions.reduce((value, item) => Math.max(value, item.version),
    Math.max(latestSeenVersion, current.data?.document?.current_version ?? 0, document?.current_version ?? 0))
  useEffect(() => { setLatestSeenVersion(latestVersion) }, [latestVersion])
  const latest = document?.revision.current === true && document.revision.version === latestVersion
  const checking = current.isFetching || (Boolean(selected) && old.isFetching) || asset.isFetching
  const ready = owned() && asset.data?.state === 'READY'
  const writable = ready && current.isSuccess && !bodyError && !checking && latest
    && document?.revision.id === current.data?.document?.revision.id
  const choices = parses.data?.pages.flatMap(page => page.items) ?? []
  const source = choices.find(item => item.id === parseId)
  const focused = useRef<HTMLElement | null>(null)
  const lastFocus = useRef('')
  const refresh = () => { if (enabled()) void cache.invalidateQueries({ queryKey: ['evidence', owner] }) }
  useEffect(() => {
    const target = `${selected}:${focusId}`
    if (focusId && document && !bodyError && focused.current && lastFocus.current !== target) {
      focused.current.focus(); lastFocus.current = target
    }
  }, [selected, focusId, document, bodyError])
  if (asset.isPending) return <Loading text="正在核对素材来源…" />
  if (asset.isError) return <ErrorNotice error={asset.error} onRetry={() => { void asset.refetch() }} />
  if (!owned()) return <ErrorNotice error={new Error('该素材不在当前面试中，或已经进入删除流程。未显示证据正文。')} />
  return <section className="evidence-document" aria-labelledby="evidence-document-title">
    <div className="section-heading"><div><span className="section-label">独立版本 · 追加保存</span><h2 id="evidence-document-title">{asset.data.file_name}</h2></div>
      <button className="button button--small button--plain" disabled={checking} onClick={refresh}>核对最新版本</button></div>
    {message && <p className="success-notice" role="status">{message}</p>}
    <ErrorNotice error={bodyError} onRetry={invalidReference ? undefined : refresh} />
    {current.isPending || (selected && old.isPending) ? <Loading /> : null}
    {checking && document && !bodyError && <p className="muted" role="status">正在核对版本；下方为上次读取内容，暂不可修改。</p>}
    {!bodyError && document && <div className="evidence-workspace">
      <AssetPreview asset={asset.data} owner={owner} sourceSha256={document.revision.source_sha256} />
      <div className="panel evidence-version">
      <div className="asset-card-heading"><h3>证据版本 {document.revision.version}</h3>
        <span className="asset-status">{checking ? '上次读取 · 核对中' : latest ? '当前版本' : '旧版本 · 仅供追溯'}</span></div>
      {!latest && <p className="evidence-outdated" role="status">当前已是版本 {latestVersion}。本页旧内容不能作为最新分析依据，也不能直接修改。</p>}
      <p className="muted">{document.revision.change_kind === 'MANUAL_EDIT' ? '人工修订 · 来源未变' : '采用解析'} · {sourceName(document.revision)} · {recordedAt(document.revision.created_at, timeZone)}</p>
      <p className="evidence-reason">{document.revision.reason}</p>
      <details className="evidence-source"><summary>查看来源与版本标识</summary>
        <dl><dt>原件版本</dt><dd>{document.revision.source_version}</dd><dt>处理版本</dt><dd>{document.revision.processor_version} · {sourceName(document.revision)}</dd>
          <dt>解析编号</dt><dd>{document.revision.parse_id}</dd><dt>本次版本编号</dt><dd>{document.revision.id}</dd>
          <dt>原件 SHA-256</dt><dd>{document.revision.source_sha256}</dd><dt>当前正文 SHA-256</dt><dd>{document.revision.content_sha256}</dd></dl>
      </details>
      <div className="evidence-fragments">{document.items.map(item => <article key={item.id} className="evidence-fragment"
        ref={focusId === item.id ? focused : undefined} tabIndex={-1} aria-label={`证据片段 ${item.position}`}>
        <div className="asset-card-heading"><h3>片段 {item.position}</h3><span className="field-hint">{document.revision.processor_version === 'demo-v1'
          ? '模拟内容 · 不能定位原件' : `${sourceName(document.revision)} · 无可靠原件定位`}</span></div>
        <p className={item.unrecognized ? 'muted' : 'evidence-text'}>{item.unrecognized ? '无法确认 · 保持留空，不补写猜测' : item.text}</p>
        <small className="evidence-id">证据编号：{item.id}</small>
        {writable && <button className="text-button" disabled={Boolean(draft) || adopt.isPending}
          onClick={() => { edit.resetIntent(); setDraft({ id: item.id, document_version: document.revision.version, text: item.text, unrecognized: item.unrecognized, reason: '' }) }}>修订片段 {item.position}</button>}
      </article>)}</div>
    </div></div>}
    {!bodyError && current.isSuccess && !current.data.document && !selected && <p className="empty-panel">尚未整理证据。下方选择一个有效完成的解析，再明确采用。</p>}
    {draft && <EvidenceEditor draft={draft} change={setDraft} error={edit.error} busy={edit.isPending}
      allowed={Boolean(writable && draft.document_version === document?.revision.version)}
      save={() => { edit.mutate({ ...draft, text: draft.unrecognized ? '' : draft.text }) }} cancel={() => { setDraft(null); edit.reset() }} />}
    <section className="panel evidence-import" aria-labelledby="evidence-import-title">
      <h3 id="evidence-import-title">采用已完成解析作为来源</h3>
      <p className="muted">不同来源会建立新版本。重新选择历史来源将从那次解析的原始文字开始；已有修订仍留在历史，不会覆盖原件或改变来源标记。</p>
      <ErrorNotice error={parses.error} onRetry={() => { void parses.refetch() }} />
      {parses.isPending && <Loading />}
      {!parses.isError && <form className="form-stack" onSubmit={event => {
        event.preventDefault()
        if (source && current.isSuccess && acknowledged) adopt.mutate({
          parse_id: source.id, parse_job_version: source.job.version, asset_version: asset.data.version,
          document_version: current.data.document?.current_version ?? 0,
          ...(source.processor_version === 'demo-v1' ? { demo_acknowledged: true } : { source_acknowledged: true }),
        })
      }}>
        <fieldset className="form-stack" disabled={adopt.isPending || Boolean(draft) || !ready || Boolean(bodyError) || checking || parses.isFetching}>
          <label>解析来源<select value={parseId} onChange={event => { setParseId(event.target.value); setAcknowledged(false) }}>
            <option value="">请选择已完成解析</option>
            {choices.map(item => <option key={item.id} value={item.id} disabled={!item.result}>
              {recordedAt(item.created_at, timeZone)} · {item.result ? item.processor_version === 'demo-v1' ? '模拟解析已完成'
                : `${sourceName(item)}已完成` : '尚无有效结果'} · {item.id.slice(0, 8)}
            </option>)}</select></label>
          <label className="evidence-check"><input type="checkbox" checked={acknowledged} onChange={event => setAcknowledged(event.target.checked)} />
            {!source || source.processor_version === 'demo-v1' ? '我确认这是模拟文字，整理或修订后仍不代表原件证据。'
              : source.processor_version === 'apple-speech-v1' ? '我确认采用本机识别文字；字词和时间可能有误，采用或修订不会自动验证它们。'
              : '我已核对协议来源及内容；采用或修订不保证内容真实，也不会产生可靠原件定位。'}</label>
          <button className="button" type="submit" disabled={!acknowledged || !source?.result || current.isPending
            || source.id === current.data?.document?.revision.parse_id}>{adopt.isPending ? '正在建立版本…'
              : !source || source.processor_version === 'demo-v1' ? '采用为当前模拟证据' : '采用为当前证据'}</button>
          {source && source.id === current.data?.document?.revision.parse_id && <p className="field-hint">已是当前来源，已有人工修订不会被重置。</p>}
        </fieldset>
      </form>}
      {!ready && <p className="asset-problem">原件尚未可用。请回素材页完成核验及所选解析。</p>}
      {!parses.isError && parses.hasNextPage && <button className="text-button" disabled={parses.isFetchingNextPage}
        onClick={() => { void parses.fetchNextPage() }}>加载更早的解析</button>}
      <ErrorNotice error={adopt.error} />
      {adopt.isError && current.isSuccess && !checking && <button className="text-button" onClick={() => {
        adopt.resetIntent(); setAcknowledged(false)
      }}>已核对当前版本，重新确认提交</button>}
      <Link className="back-link" to={materials}>返回素材页查看原件或选择解析方式 →</Link>
    </section>
    <section className="panel evidence-history" aria-labelledby="evidence-history-title">
      <div className="section-heading"><h3 id="evidence-history-title">不可覆盖的修订历史</h3>
        <button className="text-button" onClick={() => { setParams({ asset: assetId }); refresh() }}>查看当前版本</button></div>
      <ErrorNotice error={history.error} onRetry={() => { void history.refetch() }} />
      {history.isPending && <Loading />}
      {!history.isError && <ol>{revisions.map(item => <li key={item.id}><Link to={`?${new URLSearchParams({ asset: assetId, revision: item.id })}`}>
        版本 {item.version} · {item.change_kind === 'MANUAL_EDIT' ? '人工修订' : '来源选择'}{item.current && item.version === latestVersion ? ' · 当前' : ' · 旧版'}</Link>
        <p>{item.reason}</p><small>{recordedAt(item.created_at, timeZone)} · {sourceName(item)}</small></li>)}</ol>}
      {!history.isError && history.hasNextPage && <button className="text-button" disabled={history.isFetchingNextPage}
        onClick={() => { void history.fetchNextPage() }}>加载更早的版本</button>}
    </section>
  </section>
}

function EvidenceEditor({ draft, change, allowed, busy, error, save, cancel }: {
  draft: EditEvidence & { id: string }; change: (draft: EditEvidence & { id: string }) => void; allowed: boolean;
  busy: boolean; error: unknown; save: () => void; cancel: () => void
}) {
  return <section className="panel evidence-editor" aria-labelledby="evidence-editor-title">
    <h3 id="evidence-editor-title">修订草稿 · 基于版本 {draft.document_version}</h3>
    <p className="muted">只追加新版本，不覆盖原文。这里是未保存的草稿，不代表当前服务端内容；人工编辑不会改变原解析来源标记。</p>
    <form className="form-stack" onSubmit={event => { event.preventDefault(); if (allowed) save() }}>
      <fieldset className="form-stack" disabled={busy}>
        <label>修订文字<textarea rows={6} maxLength={2000} value={draft.unrecognized ? '' : draft.text} disabled={draft.unrecognized}
          onChange={event => change({ ...draft, text: event.target.value })} /></label>
        <p className="field-hint">{draft.unrecognized ? 0 : draft.text.length} / 2,000 字符</p>
        <label className="evidence-check"><input type="checkbox" checked={draft.unrecognized}
          onChange={event => change({ ...draft, unrecognized: event.target.checked })} />无法确认，保持文字为空</label>
        <label>修订说明<input value={draft.reason} maxLength={500} required onChange={event => change({ ...draft, reason: event.target.value })} /></label>
        <div className="form-actions"><button className="button" disabled={!allowed || !draft.reason.trim() || (!draft.unrecognized && !draft.text.trim())} type="submit">
          {busy ? '正在保存修订…' : '保存为新版本'}</button><button className="text-button" type="button" onClick={cancel}>取消编辑</button></div>
      </fieldset>
    </form>
    {!allowed && <p className="evidence-outdated">暂不能提交：当前来源/版本未确认或已变化。草稿仍保留；可先复制需要的文字，核对最新版本后重新编辑。</p>}
    <ErrorNotice error={error} />
  </section>
}
