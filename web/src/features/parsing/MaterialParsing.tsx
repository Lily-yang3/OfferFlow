import { useId, useRef, useState } from 'react'
import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { z } from 'zod'
import { parsingApi } from '../../api/parsing'
import type { MaterialParse, ParsingScenario } from '../../api/parsing'
import type { Asset } from '../../api/assets'
import { ErrorNotice, Loading } from '../../components/Feedback'
import { isCurrentUser } from '../../session'

const scenarios: { value: ParsingScenario; label: string }[] = [
  { value: 'SUCCESS', label: '正常模拟结果' },
  { value: 'RATE_LIMIT_ONCE', label: '先模拟限流，再有限重试' },
  { value: 'TIMEOUT_UNKNOWN', label: '模拟超时与用量未知' },
  { value: 'INVALID_RESPONSE', label: '模拟无效结果，不发布正文' },
]
const states: Record<MaterialParse['job']['state'], string> = {
  QUEUED: '等待解析演示', RUNNING: '正在模拟处理', RETRY_WAIT: '等待有限重试',
  COMPLETED: '模拟结果已保存', FAILED: '解析演示失败', CANCELLED: '解析演示已取消', EXPIRED: '输入已失效',
}
const problems: Record<NonNullable<MaterialParse['problem']>, string> = {
  RATE_LIMITED: '模拟服务本次返回限流；只由后台任务按有限次数重试，不会叠加另一层自动重试。',
  TIMEOUT_UNKNOWN: '模拟调用超时，用量未确认。对应预留仍占用额度，没有按零用量结算。',
  INVALID_RESPONSE: '模拟返回值不符合解析契约，未发布正文。已知用量仍如实保留。',
  MISSING_CHUNKS: '返回的分片或页面不完整，未用缺失的材料拼出成功结果。',
  BUDGET_EXCEEDED: '模拟额度或调用次数已达上限，本次没有再调用服务。新一天不会重置本组演示的共享上限。',
  PRICE_UNKNOWN: '没有有效的价格版本，已拒绝调用；不会把未知价格当作免费。',
  SOURCE_UNAVAILABLE: '原件已不可用，不能继续处理。',
  DISPATCH_FAILED: '派发次数已用尽。恢复后可按允许的动作追加有限派发窗口，原次数不清零。',
  EXECUTION_FAILED: '任务未完成。请检查独立 Worker；允许重试时，历史调用和用量仍保留。',
  INPUT_UNAVAILABLE: '任务输入已失效，旧结果不会继续作为有效正文返回。',
}
const active = (record: MaterialParse) => ['QUEUED', 'RUNNING', 'RETRY_WAIT'].includes(record.job.state) && record.job.input_available
const credits = (micros: number) => (micros / 1_000_000).toLocaleString('zh-CN', { maximumFractionDigits: 6 })
const time = (millis: number) => `${Math.floor(millis / 60_000)}:${String(Math.floor(millis / 1000) % 60).padStart(2, '0')}.${String(millis % 1000).padStart(3, '0')}`

export function MaterialParsing({ asset, owner, timeZone }: { asset: Asset; owner: string; timeZone: string }) {
  const heading = useId()
  const cache = useQueryClient()
  const listKey = ['material-parses', owner, asset.id]
  const capability = useQuery({
    queryKey: ['parsing-capabilities', owner], enabled: () => isCurrentUser(owner),
    queryFn: ({ signal }) => parsingApi.capabilities(owner, signal),
  })
  const records = useInfiniteQuery({
    queryKey: listKey, enabled: () => isCurrentUser(owner), initialPageParam: '',
    queryFn: ({ pageParam, signal }) => parsingApi.list(owner, asset.id, pageParam, signal),
    getNextPageParam: last => last.next_cursor ?? undefined,
    refetchInterval: query => query.state.status !== 'error' && query.state.data?.pages.some(page => page.items.some(active)) ? 2000 : false,
  })
  const [scenario, setScenario] = useState<ParsingScenario>('SUCCESS')
  const [acknowledged, setAcknowledged] = useState(false)
  const attempt = useRef<{ scenario: ParsingScenario; version: number; key: string } | null>(null)
  const refresh = async () => { if (isCurrentUser(owner)) await cache.invalidateQueries({ queryKey: listKey }) }
  const create = useMutation({
    mutationKey: ['create-material-parse', owner, asset.id],
    mutationFn: () => {
      if (!acknowledged) throw new Error('请先确认这是模拟解析，不会识别原件。')
      if (!attempt.current || attempt.current.scenario !== scenario || attempt.current.version !== asset.version) {
        attempt.current = { scenario, version: asset.version, key: crypto.randomUUID() }
      }
      return parsingApi.create(owner, asset.id, { asset_version: asset.version, scenario, demo_acknowledged: true }, attempt.current.key)
    },
    onSuccess: () => { if (isCurrentUser(owner)) attempt.current = null },
    onSettled: refresh,
  })
  const items = records.data?.pages.flatMap(page => page.items) ?? []
  const busy = items.some(active)
  const enabled = capability.data?.demo_enabled === true && !capability.isError
  return <section className="parsing-panel" aria-labelledby={heading}>
    <div className="section-heading"><div><span className="section-label">处理链路演示 · 不产生真实费用</span>
      <h3 id={heading}>模拟解析</h3></div>
      <button className="button button--small button--plain" disabled={records.isFetching}
        onClick={() => { void records.refetch(); void capability.refetch() }}>刷新解析状态</button></div>
    <div className="parsing-boundary" role="note">
      <strong>这里不是语音转写或文字识别</strong>
      <p>文本、时间段和页码来自固定模拟规则，与原件内容无关，不能作为面试证据或复盘结论。原件不会发给外部服务。</p>
    </div>
    <ErrorNotice error={capability.error} onRetry={() => { void capability.refetch() }} />
    {capability.isPending && <Loading />}
    {!capability.isPending && !capability.isError && !enabled && <p className="asset-problem">当前服务没有启用模拟解析；不会自动切换到真实服务。</p>}
    <form className="form-stack parsing-form" onSubmit={event => { event.preventDefault(); create.mutate() }}>
      <fieldset className="form-stack" disabled={!enabled || create.isPending || records.isPending || records.isError || busy}>
        <label>演示场景<select value={scenario}
          onChange={event => { setScenario(z.enum(['SUCCESS', 'RATE_LIMIT_ONCE', 'TIMEOUT_UNKNOWN', 'INVALID_RESPONSE']).parse(event.target.value)); create.reset() }}>
          {scenarios.map(option => <option value={option.value} key={option.value}>{option.label}</option>)}</select></label>
        <label className="parsing-consent"><input type="checkbox" checked={acknowledged} onChange={event => setAcknowledged(event.target.checked)} />
          <span>我知道结果是模拟内容，不是这份原件的识别结果。</span></label>
        <button className="button button--small" type="submit" disabled={!acknowledged}>{create.isPending ? '正在提交演示…' : '开始模拟解析'}</button>
      </fieldset>
      <p className="field-hint">每份原件同时只运行一项解析；每轮最多 3 次自动尝试。手动重试共享本组最多 6 次调用和 600 模拟额度，不清除未知用量。</p>
    </form>
    {busy && <p className="muted" role="status">任务由独立 Worker 处理，可以刷新或离开页面，不会因刷新重新创建。</p>}
    <ErrorNotice error={create.error} />
    <ErrorNotice error={records.error} onRetry={() => { void records.refetch() }} />
    {records.isPending && <Loading />}
    {!records.isPending && !records.isError && !items.length && <p className="parsing-empty">还没有解析演示。确认模拟边界后，可选择一个场景查看完整处理过程。</p>}
    {!records.isError && <div className="parsing-records">{items.map(record =>
      <ParseRecord key={record.id} record={record} owner={owner} timeZone={timeZone} enabled={enabled} refresh={refresh} />)}</div>}
    {!records.isError && records.hasNextPage && <button className="button button--small button--plain" disabled={records.isFetchingNextPage}
      onClick={() => { void records.fetchNextPage() }}>更早的解析记录</button>}
  </section>
}

function ParseRecord({ record, owner, timeZone, enabled, refresh }: {
  record: MaterialParse; owner: string; timeZone: string; enabled: boolean; refresh: () => Promise<void>
}) {
  const retryKey = useRef<{ version: number; key: string } | null>(null)
  const mutation = useMutation({
    mutationKey: ['material-parse-command', owner, record.id],
    mutationFn: async (action: 'retry' | 'cancel') => {
      if (action === 'cancel') { await parsingApi.cancel(owner, record); return }
      if (!retryKey.current || retryKey.current.version !== record.job.version) {
        retryKey.current = { version: record.job.version, key: crypto.randomUUID() }
      }
      await parsingApi.retry(owner, record, retryKey.current.key)
    },
    onSettled: refresh,
  })
  return <section className="parsing-record" aria-label="解析演示记录">
    <div className="parsing-record-heading"><h4>{record.problem === 'INPUT_UNAVAILABLE' ? '输入已失效' : states[record.job.state]}</h4>
      <span className="parsing-demo-badge">模拟 · 非原件内容</span></div>
    <p className="muted">{new Date(record.created_at).toLocaleString('zh-CN', { timeZone })} · 原件版本 {record.source_version} · {record.processor_version}</p>
    <p className="muted">{scenarios.find(item => item.value === record.scenario)?.label} · 本轮执行 {record.job.steps[0]?.attempt ?? 0} / 3 次</p>
    {record.problem && <p className="asset-problem">{problems[record.problem]}</p>}
    <dl className="parsing-usage" aria-label="模拟用量账本">
      <div><dt>已结算</dt><dd>{credits(record.usage.settled_micros)}</dd></div>
      <div><dt>处理中预留</dt><dd>{credits(record.usage.reserved_micros)}</dd></div>
      <div><dt>用量未知 · 仍占额度</dt><dd>{credits(record.usage.unknown_micros)}</dd></div>
      <div><dt>本组调用次数</dt><dd>{record.usage.calls} / {record.usage.call_limit}</dd></div>
    </dl>
    <p className="field-hint">单位为模拟额度，不是人民币或真实账单。{record.previous_id ? '这是显式重试，' : ''}本组剩余额度 {credits(record.usage.remaining_micros)}；另受 UTC 日额度限制。</p>
    {record.result && <div className="parsing-result"><h4>模拟文本（非原件内容）</h4>
      <ol>{record.result.segments.map(segment => <li key={segment.id}>
        <span className="parsing-locator">{segment.start_millis !== null && segment.end_millis !== null
          ? `模拟时间 ${time(segment.start_millis)}–${time(segment.end_millis)}`
          : segment.page !== null ? `模拟第 ${segment.page} 页` : '模拟图片片段'}</span>
        <p>{segment.unrecognized ? '此片段标记为无法识别，未编造文字。' : segment.text}</p>
      </li>)}</ol>
    </div>}
    <div className="form-actions">
      {record.can_retry && <button className="button button--small button--plain" disabled={!enabled || mutation.isPending}
        onClick={() => mutation.mutate('retry')}>重试解析演示</button>}
      {active(record) && <button className="text-button" disabled={mutation.isPending} onClick={() => mutation.mutate('cancel')}>取消解析</button>}
    </div>
    {active(record) && <p className="field-hint">取消后不会发布迟到正文；已经开始的模拟调用仍会记录用量。</p>}
    <ErrorNotice error={mutation.error} />
  </section>
}
