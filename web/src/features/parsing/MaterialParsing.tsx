import { useEffect, useId, useRef, useState } from 'react'
import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { z } from 'zod'
import { parsingApi } from '../../api/parsing'
import type { CreateMaterialParse, MaterialParse, ParsingScenario } from '../../api/parsing'
import { ApiError } from '../../api/client'
import { consentIdentity, parsingProvider, protocolCapability, parsingProviderChoiceSchema, providerEnabled } from '../../api/providers'
import type { ParsingProviderChoice } from '../../api/providers'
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
const protocolStates: typeof states = {
  QUEUED: '等待解析', RUNNING: '正在处理原件', RETRY_WAIT: '等待有限重试',
  COMPLETED: '协议结果已保存', FAILED: '解析失败', CANCELLED: '解析已取消', EXPIRED: '输入已失效',
}
const problems: Record<NonNullable<MaterialParse['problem']>, string> = {
  RATE_LIMITED: '服务本次返回限流；只由后台任务按有限次数重试，不会叠加另一层自动重试。',
  TIMEOUT_UNKNOWN: '调用超时；已发送生成请求的用量未确认时仍保留预留，不能视为免费。',
  INVALID_RESPONSE: '返回值不符合解析契约，未发布正文。已知用量仍按固定规则保留。',
  MISSING_CHUNKS: '返回的分片或页面不完整，未用缺失的材料拼出成功结果。',
  BUDGET_EXCEEDED: '额度或调用次数已达上限，本次没有再调用服务。新一天不会重置本组的共享上限。',
  PRICE_UNKNOWN: '没有有效的价格版本，已拒绝调用；不会把未知价格当作免费。',
  SOURCE_UNAVAILABLE: '原件已不可用，不能继续处理。',
  DISPATCH_FAILED: '派发次数已用尽。恢复后可按允许的动作追加有限派发窗口，原次数不清零。',
  EXECUTION_FAILED: '任务未完成。请检查独立 Worker；允许重试时，历史调用和用量仍保留。',
  INPUT_UNAVAILABLE: '任务输入已失效，旧结果不会继续作为有效正文返回。',
  PROVIDER_DISABLED: '所选协议未启用，未自动切换到模拟内容或其他服务。',
  REFUSED: '服务拒绝生成该内容，没有发布占位正文。',
  REJECTED: '服务拒绝了协议请求，请核对配置；未显示供应商原始错误内容。',
  INPUT_TOO_LARGE: '原件、上下文或返回内容超过当前协议的有界限制，请缩小处理范围。',
  UNSUPPORTED_MEDIA: '此原件不符合当前有界音频、图片或 PDF 协议；不会退回模拟解析。',
  USAGE_UNAVAILABLE: '响应的用量或计价信息不完整，保留全部预留，不视为免费。',
  CREDENTIAL_UNAVAILABLE: '后端凭据不可访问（可能缺失、锁定、拒绝或超时），未发送请求。请在本机核对，不要在聊天或网页填写密钥。',
}
const nativeProblems: Partial<typeof problems> = {
  RATE_LIMITED: '本机处理并发已满；本轮不会自动重新识别。',
  TIMEOUT_UNKNOWN: '本机识别超时，未发布正文，也不会自动再跑一次；没有供应商调用或费用。',
  INVALID_RESPONSE: '本机识别结果不符合约定，未发布正文；没有用参考文本或模拟内容补齐。',
  PRICE_UNKNOWN: '本机识别器或处理策略与冻结记录不符，已停止处理。',
  PROVIDER_DISABLED: '本机识别器未就绪；不会下载语音资产或回退外部服务。',
  INPUT_TOO_LARGE: '本机识别只接受 2 MiB 内、60 秒内的音频，返回内容也有明确上限。',
  UNSUPPORTED_MEDIA: '本机识别只接受单声道 16 kHz、16 位 PCM WAV；不会自动转码或回退云端。',
}
const nativeStates: typeof states = { ...protocolStates, COMPLETED: '本机转写已保存' }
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
  const [provider, setProvider] = useState<ParsingProviderChoice>('DEMO')
  const [acknowledgedPolicy, setAcknowledgedPolicy] = useState<string | null>(null)
  const [uncertain, setUncertain] = useState(false)
  const selectedProtocol = protocolCapability(capability.data, provider)
  const policyIdentity = provider === 'DEMO' ? 'DEMO' : provider === 'LOCAL_ASR'
    ? capability.data?.local_asr.policy_id ?? null : consentIdentity(selectedProtocol?.policy)
  const acknowledged = policyIdentity !== null && acknowledgedPolicy === policyIdentity
  useEffect(() => { setAcknowledgedPolicy(null) }, [policyIdentity, capability.data?.usage_reconciliation_required])
  const attempt = useRef<{ input: CreateMaterialParse; key: string } | null>(null)
  const refresh = async () => { if (isCurrentUser(owner)) await cache.invalidateQueries({ queryKey: listKey }) }
  const create = useMutation({
    mutationKey: ['create-material-parse', owner, asset.id],
    mutationFn: (replay: boolean) => {
      if (replay) {
        if (!attempt.current) throw new Error('没有可重发的原请求。')
        return parsingApi.create(owner, asset.id, attempt.current.input, attempt.current.key)
      }
      if (uncertain) throw new Error('上次请求尚未核对，不能用新意图替换。')
      if (!acknowledged) throw new Error('请先确认所选处理方式与内容边界。')
      const policy = selectedProtocol?.policy
      let input: CreateMaterialParse
      if (provider === 'LOCAL_ASR') {
        const localPolicy = capability.data?.local_asr.policy_id
        if (!localPolicy) throw new Error('本机识别器没有可确认的配置身份。')
        input = { asset_version: asset.version, scenario: 'SUCCESS', provider, real_acknowledged: true, local_policy_id: localPolicy }
      } else if (provider !== 'DEMO') {
        if (!policy) throw new Error('所选协议没有可确认的配置身份。')
        input = { asset_version: asset.version, scenario: 'SUCCESS', provider, real_acknowledged: true, provider_consent: policy }
      } else input = { asset_version: asset.version, scenario, demo_acknowledged: true }
      if (!attempt.current || JSON.stringify(attempt.current.input) !== JSON.stringify(input)) {
        attempt.current = { input, key: crypto.randomUUID() }
      }
      return parsingApi.create(owner, asset.id, attempt.current.input, attempt.current.key)
    },
    onError: error => {
      if (error instanceof ApiError) setUncertain(error.status === 0 || error.status >= 500 || error.code === 'INVALID_RESPONSE')
    },
    onSuccess: () => { if (isCurrentUser(owner)) { attempt.current = null; setUncertain(false) } },
    onSettled: refresh,
  })
  const items = records.data?.pages.flatMap(page => page.items) ?? []
  const busy = items.some(active)
  const enabled = !capability.isError && providerEnabled(capability.data, provider)
    && (provider === 'DEMO' || (provider === 'LOCAL_ASR' ? asset.media?.format === 'WAV'
      && asset.media.bytes <= 2 * 1024 * 1024 && asset.media.duration_millis !== null && asset.media.duration_millis <= 60_000
      : provider === 'DMXAPI' ? asset.kind === 'AUDIO' : capability.data?.real_media.includes(asset.kind)))
  return <section className="parsing-panel" aria-labelledby={heading}>
    <div className="section-heading"><div><span className="section-label">明确选择处理方式 · 不自动回退</span>
      <h3 id={heading}>{provider === 'DEMO' ? '模拟解析' : provider === 'LOCAL_ASR' ? '本机语音识别' : '协议解析'}</h3></div>
      <button className="button button--small button--plain" disabled={records.isFetching}
        onClick={() => { void records.refetch(); void capability.refetch() }}>刷新解析状态</button></div>
    <div className="parsing-boundary" role="note">
      <strong>{provider === 'DEMO' ? '这里不是语音转写或文字识别' : provider === 'LOCAL_ASR'
        ? '实际端侧转写 · 不发给外部模型' : selectedProtocol?.mode === 'LOOPBACK'
        ? '本机协议桩 · 不是实际识别质量验证' : provider === 'DMXAPI' ? 'DMXAPI 通道未启用' : '外部协议处理 · 内容仍须人工核对'}</strong>
      <p>{provider === 'DEMO' ? '文本、时间段和页码来自固定模拟规则，与原件内容无关，不能作为面试证据或复盘结论。原件不会发给外部服务。'
        : provider === 'LOCAL_ASR' ? '仅在已安装中文语音资产的 macOS 上运行 Apple SpeechTranscriber，默认关闭。不下载、不使用麦克风、不回退云端；没有供应商费用。仅接受 2 MiB、60 秒内的单声道 16 kHz 16 位 PCM WAV。识别文字和时间仍需核对，原有误字会保留。'
        : provider === 'DMXAPI' ? '仅支持音频原件，最多 25 MB；文字没有可靠时间定位。当前只允许本机协议桩，CNY 预留是合成测试额度，音频真实计费契约尚未确认，不会用本地时长推算实际费用。'
          : '将读取并核验这份原件，再发送到明确配置的端点。音频最多 25 MB，图片和 PDF 最多 10 MB，PDF 最多 20 页。返回文字没有可靠时间或页码定位，不会伪造定位。'}</p>
    </div>
    <ErrorNotice error={capability.error} onRetry={() => { void capability.refetch() }} />
    {capability.data?.local_asr.configured && !capability.data.local_asr.enabled && <p className="asset-problem" role="status">
      本机识别器尚未就绪（{capability.data.local_asr.unavailable_reason}）。请由本机操作员核对平台、可执行物摘要和已安装中文资产；应用不会自动安装或回退。</p>}
    {capability.data?.dmxapi.unavailable_reason === 'CONTRACT_UNVERIFIED' && <p className="asset-problem" role="status">
      DMXAPI 音频的真实鉴权、用量和计费上界尚未确认，外部通道保持关闭。保存钥匙串项目不会自动读取密钥或产生费用。</p>}
    {capability.data?.usage_reconciliation_required && <p className="asset-problem" role="status">
      <strong>恢复后的费用账本完整性未确认</strong>，美元及人民币协议调用均已暂停。已知用量仅来自当前备份，差额不是可用付费额度。
      跨日、重启、切换配置或重新同意都不会解除；当前没有对账解锁功能。普通业务、明确选择的模拟处理和无供应商费用的本机识别不受此门禁影响。</p>}
    {capability.isPending && <Loading />}
    {!capability.isPending && !capability.isError && !enabled && <p className="asset-problem">{provider === 'DEMO'
      ? '当前服务没有启用模拟解析；不会自动切换到真实服务。' : provider === 'LOCAL_ASR'
        ? '本机识别未就绪，或原件不符合支持范围；不会改用模拟内容或外部服务。' : capability.data?.usage_reconciliation_required
        ? '恢复费用待核对，协议调用已暂停；已有结果仍可核对，不会切换成模拟结果。'
        : '协议适配器尚未启用，或该原件格式不受支持；不会切换成模拟结果。'}</p>}
    <form className="form-stack parsing-form" onSubmit={event => { event.preventDefault(); create.mutate(false) }}>
      <label>处理方式<select value={provider} disabled={uncertain || create.isPending || busy || !capability.isSuccess || capability.isFetching}
        onChange={event => {
          setProvider(parsingProviderChoiceSchema.parse(event.target.value)); setAcknowledgedPolicy(null); setScenario('SUCCESS'); create.reset()
        }}>
        <option value="DEMO">确定性模拟（不读取原件内容）</option>
        <option value="LOCAL_ASR" disabled={!capability.data?.local_asr.enabled || asset.kind !== 'AUDIO'}>本机中文语音识别（{capability.data?.local_asr.enabled ? 'macOS · 无供应商费用' : '未启用'}）</option>
        <option value="OPENAI" disabled={!capability.data?.real_provider_enabled}>OpenAI 协议（{capability.data?.provider_mode === 'LOOPBACK' ? '本机桩' : capability.data?.provider_mode === 'EXTERNAL' ? '外部服务' : '未启用'}）</option>
        <option value="DMXAPI" disabled={!capability.data?.dmxapi.enabled || asset.kind !== 'AUDIO'}>DMXAPI 音频（{capability.data?.dmxapi.enabled ? '本机桩' : '未启用'}）</option>
      </select></label>
      {provider !== 'DEMO' && selectedProtocol?.policy && <p className="field-hint" style={{ overflowWrap: 'anywhere' }}>
        已显示配置：{selectedProtocol.policy.mode} · {selectedProtocol.policy.policy_id}。模式或策略变化后必须重新确认。</p>}
      {provider === 'LOCAL_ASR' && policyIdentity && <p className="field-hint" style={{ overflowWrap: 'anywhere' }}>
        本机配置：{policyIdentity}。识别器或处理边界变化后必须重新确认；这不是外部服务同意。</p>}
      <fieldset className="form-stack" disabled={!enabled || uncertain || capability.isFetching || create.isPending || records.isPending || records.isError || busy}>
        {provider === 'DEMO' && <label>演示场景<select value={scenario}
          onChange={event => { setScenario(z.enum(['SUCCESS', 'RATE_LIMIT_ONCE', 'TIMEOUT_UNKNOWN', 'INVALID_RESPONSE']).parse(event.target.value)); create.reset() }}>
          {scenarios.map(option => <option value={option.value} key={option.value}>{option.label}</option>)}</select></label>}
        <label className="parsing-consent"><input type="checkbox" checked={acknowledged} onChange={event => setAcknowledgedPolicy(event.target.checked ? policyIdentity : null)} />
          <span>{provider === 'DEMO' ? '我知道结果是模拟内容，不是这份原件的识别结果。'
            : provider === 'LOCAL_ASR' ? '我同意由本机识别器读取这份音频；不发给外部服务，识别文字和时间仍需核对。'
            : selectedProtocol?.mode === 'LOOPBACK' ? `我同意将原件发送到本机协议桩；结果和${selectedProtocol.currency === 'CNY' ? '人民币合成' : '美元'}估算仅用于本机流程验证。`
              : provider === 'DMXAPI' ? 'DMXAPI 真实音频通道尚未启用；保存密钥或勾选确认不会产生外部调用授权。'
              : '我明确同意将这份原件发送到已配置的 OpenAI 服务，并接受可能产生的费用；结果仍须核对。'}</span></label>
        <button className="button button--small" type="submit" disabled={!acknowledged}>{create.isPending ? '正在提交…' : provider === 'DEMO' ? '开始模拟解析' : provider === 'LOCAL_ASR' ? '开始本机识别' : '开始协议解析'}</button>
      </fieldset>
      <p className="field-hint">{provider === 'LOCAL_ASR'
        ? '每份原件同时只运行一项解析，每轮只识别一次，不自动重复；显式手动重试共享本组最多 6 次处理及并发限制。无供应商预留或未知费用。'
        : '每份原件同时只运行一项解析；每轮最多 3 次自动尝试。手动重试共享本组最多 6 次调用和固定预算（模拟模式为 600 额度），不清除未知用量。'}</p>
    </form>
    {busy && <p className="muted" role="status">任务由独立 Worker 处理，可以刷新或离开页面，不会因刷新重新创建。</p>}
    <ErrorNotice error={create.error} />
    {uncertain && <div className="asset-problem" role="status"><p>原解析请求与配置同意已冻结；不能把本机同意升级成当前外部配置。</p>
      <button className="button button--plain" disabled={create.isPending} onClick={() => create.mutate(true)}>重发同一解析请求</button></div>}
    <ErrorNotice error={records.error} onRetry={() => { void records.refetch() }} />
    {records.isPending && <Loading />}
    {!records.isPending && !records.isError && !items.length && <p className="parsing-empty">{provider === 'DEMO'
      ? '还没有解析演示。确认模拟边界后，可选择一个场景查看完整处理过程。'
      : provider === 'LOCAL_ASR' ? '还没有解析记录。核对本机处理范围后，可明确发起一次识别。'
        : '还没有解析记录。核对当前配置与发送边界后，可明确发起协议解析。'}</p>}
    {!records.isError && <div className="parsing-records">{items.map(record =>
      <ParseRecord key={record.id} record={record} owner={owner} timeZone={timeZone}
        enabled={!capability.isError && providerEnabled(capability.data, parsingProvider(record.processor_version))}
        usageBlocked={record.usage.currency === 'DEMO_CREDIT' || record.usage.currency === 'LOCAL_NO_FEE' ? false : capability.isSuccess && !capability.isFetching
          ? capability.data.usage_reconciliation_required : undefined}
        refresh={refresh} />)}</div>}
    {!records.isError && records.hasNextPage && <button className="button button--small button--plain" disabled={records.isFetchingNextPage}
      onClick={() => { void records.fetchNextPage() }}>更早的解析记录</button>}
  </section>
}

function ParseRecord({ record, owner, timeZone, enabled, usageBlocked, refresh }: {
  record: MaterialParse; owner: string; timeZone: string; enabled: boolean; usageBlocked: boolean | undefined; refresh: () => Promise<void>
}) {
  const demo = record.processor_version === 'demo-v1'
  const local = record.processor_version === 'apple-speech-v1'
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
  return <section className="parsing-record" aria-label={demo ? '解析演示记录' : local ? '本机识别记录' : '协议解析记录'}>
    <div className="parsing-record-heading"><h4>{record.problem === 'INPUT_UNAVAILABLE' ? '输入已失效' : (demo ? states : local ? nativeStates : protocolStates)[record.job.state]}</h4>
      <span className="parsing-demo-badge">{demo ? '模拟 · 非原件内容' : local ? '实际本机识别 · 待核对' : record.simulated ? '本机协议桩 · 非真实识别' : '协议响应 · 待核对'}</span></div>
    <p className="muted">{new Date(record.created_at).toLocaleString('zh-CN', { timeZone })} · 原件版本 {record.source_version} · {record.processor_version}</p>
    <p className="muted">{demo ? scenarios.find(item => item.value === record.scenario)?.label : '有界原件处理'} · 本轮执行 {record.job.steps[0]?.attempt ?? 0} / {local ? 1 : 3} 次</p>
    {record.problem && <p className="asset-problem">{local ? nativeProblems[record.problem] ?? problems[record.problem] : problems[record.problem]}</p>}
    {local ? <dl className="parsing-usage" aria-label="本机处理记录">
      <div><dt>供应商费用</dt><dd>不产生</dd></div>
      <div><dt>本组处理次数</dt><dd>{record.usage.calls} / {record.usage.call_limit}</dd></div>
    </dl> : <dl className="parsing-usage" aria-label={demo ? '模拟用量账本' : '协议用量估算'}>
      <div><dt>已结算</dt><dd>{credits(record.usage.settled_micros)}</dd></div>
      <div><dt>处理中预留</dt><dd>{credits(record.usage.reserved_micros)}</dd></div>
      <div><dt>用量未知 · 仍占额度</dt><dd>{credits(record.usage.unknown_micros)}</dd></div>
      <div><dt>本组调用次数</dt><dd>{record.usage.calls} / {record.usage.call_limit}</dd></div>
    </dl>}
    {local ? <p className="field-hint">LOCAL_NO_FEE 是端侧处理记录，不是模拟额度、人民币账单或本机硬件成本估算。不会用未知费用保留额度，也不会自动再次识别。</p>
      : <p className="field-hint">{demo ? '单位为模拟额度，不是人民币或真实账单。'
      : record.simulated ? `单位 ${record.usage.currency}，本机协议桩的测试估算，不是实际费用。`
        : `单位 ${record.usage.currency}，按冻结费率和回执用量估算，不是供应商账单。`}
      {usageBlocked === true ? '恢复后的账本可能缺失已发生用量，不能把记录内差额当作可用付费额度。'
        : !demo && usageBlocked === undefined ? '尚未取得当前费用准入状态，不能把记录内差额显示为可用付费额度。'
        : <>{record.previous_id ? '这是显式重试，' : ''}本组剩余额度 {credits(record.usage.remaining_micros)}；另受 UTC 日额度限制。</>}
      未知用量继续占用全部预留。</p>}
    {record.result?.local_recognition && <p className="field-hint">识别器：Apple SpeechTranscriber · {record.result.local_recognition.locale}。
      模型权重版本未公开；系统版本不是模型版本。原识别字词未自动纠正。</p>}
    {record.result && <div className="parsing-result"><h4>{demo ? '模拟文本（非原件内容）' : record.simulated ? '协议桩文本（非真实识别）' : '解析文本（待核对）'}</h4>
      <ol>{record.result.segments.map(segment => <li key={segment.id}>
        <span className="parsing-locator">{segment.start_millis !== null && segment.end_millis !== null
          ? `${local ? '识别时间（未核对）' : '模拟时间'} ${time(segment.start_millis)}–${time(segment.end_millis)}`
          : segment.page !== null ? `模拟第 ${segment.page} 页` : demo ? '模拟图片片段' : '无可靠时间 / 页码定位'}</span>
        <p>{segment.unrecognized ? '此片段标记为无法识别，未编造文字。' : segment.text}</p>
      </li>)}</ol>
    </div>}
    <div className="form-actions">
      {record.can_retry && <button className="button button--small button--plain" disabled={!enabled || mutation.isPending}
        onClick={() => mutation.mutate('retry')}>{demo ? '重试解析演示' : local ? '重新发起本机识别' : '重试协议解析'}</button>}
      {active(record) && <button className="text-button" disabled={mutation.isPending} onClick={() => mutation.mutate('cancel')}>取消解析</button>}
    </div>
    {active(record) && <p className="field-hint">{local ? '取消会停止本机处理并拒绝迟到正文；不会自动改用其他服务。'
      : '取消后不会发布迟到正文；已经开始的调用仍会记录用量，不能撤回对方已收到的数据。'}</p>}
    <ErrorNotice error={mutation.error} />
  </section>
}
