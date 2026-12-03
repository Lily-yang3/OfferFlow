import { useEffect, useId, useRef, useState } from 'react'
import { useQuery } from '@tanstack/react-query'
import { Link } from 'react-router'
import { ApiError } from '../../api/client'
import { assetsApi } from '../../api/assets'
import type { Asset } from '../../api/assets'
import { ErrorNotice, Loading } from '../../components/Feedback'
import { PrivateDataBoundary, usePrivateDataGuard } from '../../privateData'

const formats = {
  MP3: { kind: 'AUDIO', type: 'audio/mpeg' }, M4A: { kind: 'AUDIO', type: 'audio/mp4' },
  WAV: { kind: 'AUDIO', type: 'audio/wav' }, PNG: { kind: 'IMAGE', type: 'image/png' },
  JPEG: { kind: 'IMAGE', type: 'image/jpeg' }, PDF: { kind: 'PDF', type: 'application/pdf' },
} satisfies Record<NonNullable<Asset['media']>['format'], { kind: Asset['kind']; type: string }>

export function AssetPreview({ asset, owner, sourceSha256 }: { asset: Asset; owner: string; sourceSha256?: string }) {
  return <PrivateDataBoundary owner={owner} domains={['originals']}>
    <PreviewSession key={`${owner}:${asset.id}:${asset.version}:${sourceSha256 ?? ''}`}
      asset={asset} owner={owner} sourceSha256={sourceSha256} />
  </PrivateDataBoundary>
}

function PreviewSession({ asset, owner, sourceSha256 }: { asset: Asset; owner: string; sourceSha256?: string }) {
  const [open, setOpen] = useState(false)
  const button = useRef<HTMLButtonElement>(null)
  const id = useId()
  const media = asset.media
  const available = asset.can_download && asset.state === 'READY' && !asset.delete_requested_at
    && media && media.bytes === asset.bytes && formats[media.format].kind === asset.kind
  const matched = !sourceSha256 || sourceSha256 === media?.sha256
  const materials = `/applications/${asset.application_id}/interviews/${asset.interview_id}/materials`
  return <section className="original-preview" aria-label="原件查看">
    <div className="asset-card-heading"><div><span className="section-label">真实原件 · 手动核对</span>
      <h3>{asset.kind === 'AUDIO' ? '回听录音' : asset.kind === 'IMAGE' ? '查看原图' : '查看 PDF 原件'}</h3></div>
      {available && matched && <button ref={button} className="button button--small button--plain"
        aria-expanded={open} aria-controls={id} onClick={() => setOpen(value => !value)}>
        {open ? '关闭原件预览' : '载入原件预览'}</button>}</div>
    {!available ? <p className="asset-problem">原件当前不能预览：尚未核验、已经失效，或核验记录不完整。</p>
      : !matched ? <ErrorNotice error={new Error('引用绑定的原件摘要与当前核验记录不一致，已阻止预览，不会替换来源。')} />
      : <p className="field-hint">点击后在本页载入 {(asset.bytes / 1_000_000).toFixed(2)} MB 原件，不自动保存文件或开始播放。模拟文字没有可靠时间或区域，不能据此自动定位。</p>}
    <div id={id}>{open && available && matched && <OriginalResource owner={owner} asset={asset} media={media}
      close={() => { setOpen(false); button.current?.focus() }} />}</div>
    <p className="field-hint">关闭、离页或账号切换会释放本页预览；已打开到其他页面或已保存的副本不能撤回。<Link className="back-link" to={materials}>返回素材管理</Link></p>
  </section>
}

function OriginalResource({ asset, owner, media, close }: {
  asset: Asset; owner: string; media: NonNullable<Asset['media']>; close: () => void
}) {
  const guard = usePrivateDataGuard(owner, ['originals'])
  const original = useQuery({
    queryKey: ['asset-original', owner, asset.id, asset.version, media.sha256],
    enabled: guard.active, gcTime: 0, staleTime: Infinity,
    queryFn: ({ signal }) => guard.run(async () => {
      const blob = await assetsApi.original(owner, asset.id, signal)
      if (blob.size !== media.bytes) throw new ApiError(200, 'INVALID_RESPONSE', '原件长度与核验记录不符，未打开预览。')
      if (!crypto.subtle) throw new Error('当前页面无法核对原件摘要，请使用可信的本机地址或 HTTPS。')
      const bytes = await blob.arrayBuffer()
      signal.throwIfAborted()
      const hash = new Uint8Array(await crypto.subtle.digest('SHA-256', bytes))
      signal.throwIfAborted()
      if (Array.from(hash, value => value.toString(16).padStart(2, '0')).join('') !== media.sha256) {
        throw new ApiError(200, 'INVALID_RESPONSE', '原件摘要与核验记录不符，未打开预览。')
      }
      return blob.slice(0, blob.size, formats[media.format].type)
    }),
  })
  return <div className="original-resource">
    {original.isPending && <Loading text="正在载入并核对原件，不会自动播放…" />}
    <ErrorNotice error={original.error} onRetry={() => { void original.refetch() }} />
    {original.isSuccess && guard.active() && <OriginalMedia key={original.dataUpdatedAt} blob={original.data} asset={asset} />}
    <button className="text-button" onClick={close}>释放本页原件</button>
  </div>
}

function OriginalMedia({ blob, asset }: { blob: Blob; asset: Asset }) {
  const [url, setUrl] = useState('')
  const [failed, setFailed] = useState(false)
  const audio = useRef<HTMLAudioElement>(null)
  useEffect(() => {
    if (failed) return
    const objectUrl = URL.createObjectURL(blob)
    setUrl(objectUrl)
    return () => URL.revokeObjectURL(objectUrl)
  }, [blob, failed])
  useEffect(() => {
    const player = audio.current
    return () => { if (player) { player.pause(); player.removeAttribute('src'); player.load() } }
  }, [url, failed])
  if (failed) return <ErrorNotice error={new Error('浏览器无法显示或播放此原件。请返回素材页核对格式，或明确下载后使用本地工具查看。')} />
  if (!url) return <Loading text="正在准备原件预览…" />
  return <>
    {asset.kind === 'AUDIO' && <audio ref={audio} controls preload="metadata" src={url} aria-label={`原件录音：${asset.file_name}`}
      onError={() => setFailed(true)} />}
    {asset.kind === 'IMAGE' && <img src={url} alt={`原件图片：${asset.file_name}`} onError={() => setFailed(true)} />}
    {asset.kind === 'PDF' && <div className="original-pdf">
      <p>原件已核对。使用浏览器自己的 PDF 查看器，不将模拟页码当作定位。</p>
      <a className="button button--small button--plain" href={url} target="_blank" rel="noopener noreferrer">在新标签页查看 PDF 原件</a>
    </div>}
    <p className="field-hint">原件字节与已核验摘要一致；这不表示模拟文字或报告内容来自此原件。</p>
  </>
}
