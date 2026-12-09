import { useEffect, useRef, useState } from 'react'
import { useForm } from 'react-hook-form'
import { zodResolver } from '@hookform/resolvers/zod'
import { useInfiniteQuery, useQueries, useQueryClient } from '@tanstack/react-query'
import type { InfiniteData } from '@tanstack/react-query'
import { z } from 'zod'
import { analysisProvider, consentIdentity, protocolCapability, providerChoiceSchema, providerEnabled } from '../../api/providers'
import type { ProviderChoice, ProviderConsent } from '../../api/providers'
import { ApiError } from '../../api/client'
import { assetsApi } from '../../api/assets'
import type { Asset, AssetPage } from '../../api/assets'
import { evidenceApi } from '../../api/evidence'
import type { EvidenceDocument } from '../../api/evidence'
import { analysesApi, agentScenarioSchema, analysisInputSchema, snapshotInput } from '../../api/analyses'
import type { Analysis, AnalysisInput } from '../../api/analyses'
import { FieldError, Loading } from '../../components/Feedback'
import { chooseTime, localDateTime, offsetFor } from '../calendar/time'
import { OffsetChoice } from '../calendar/shared'
import type { AnalysisContext } from './AnalysisPages'
import { analysisKeys, uncertainFailure, unreadableFailure, useAnalysisCommand } from './state'
import { AnalysisError, SourceLinks } from './presentation'

const formSchema = z.object({
  goal: z.string().trim().min(1, '请输入本次复盘目标。').max(2000, '最多 2,000 个字符。'),
  from: z.string().min(1, '请选择候选范围开始时间。'), to: z.string().min(1, '请选择候选范围结束时间。'),
  fromOffset: z.string(), toOffset: z.string(), require_jd: z.boolean(), require_resume: z.boolean(),
  scenario: agentScenarioSchema, acknowledged: z.boolean().refine(value => value, '请先确认所选处理方式的边界。'),
})
type SourceChoice = {
  asset_id: string
  required: boolean
  revision_id?: string | null
  asset_version?: number
  document_version?: number
}
type ContextChoice = { application: number; interview: number; material: number; run?: number }
type SourceSnapshot = { asset: Asset; document: EvidenceDocument | null }
function newestAsset(previous: Asset | undefined, incoming: Asset): Asset {
  if (previous?.delete_requested_at) return previous
  return incoming.delete_requested_at || !previous || incoming.version >= previous.version ? incoming : previous
}
const scenarios: Record<Analysis['scenario'], string> = {
  SUCCESS: '正常确定性模拟', REPAIR_ONCE: '模拟一次结构修复', INVALID_RESPONSE: '模拟无效结果',
  TIMEOUT_UNKNOWN: '模拟超时与未知用量', LOOP_MODELS: '模拟模型调用上限', LOOP_TOOLS: '模拟工具调用上限',
  SLOW_SUCCESS: '慢速确定性模拟',
}

export function AnalysisForm({ context, run, saved, close, refreshRun }: {
  context: AnalysisContext; run?: Analysis; saved: (value: Analysis) => void; close?: () => void; refreshRun?: () => Promise<unknown>
}) {
  const { user, application, interview, guard } = context
  const cache = useQueryClient()
  const assetsKey = [...analysisKeys.all(user.id), 'assets', application.id, interview.id]
  const knownAssets = useRef(new Map<string, Asset>())
  const latestAsset = (id: string) => {
    let latest = knownAssets.current.get(id)
    for (const asset of cache.getQueryData<InfiniteData<AssetPage>>(assetsKey)?.pages.flatMap(page => page.items) ?? []) {
      if (asset.id === id) latest = newestAsset(latest, asset)
    }
    return latest
  }
  const sourceProblem = (id: string, asset?: Asset) => {
    const listed = latestAsset(id)
    if (listed?.delete_requested_at) return new ApiError(404, 'SOURCE_UNAVAILABLE', '素材已进入删除流程，已停止读取并隐藏相关内容。')
    if (listed && (listed.state !== 'READY' || (asset && asset.version < listed.version))) {
      return new ApiError(409, 'SOURCE_SNAPSHOT_OUTDATED', '读取到了较旧或失效的来源快照，未作为当前版本采用。请重新核对。')
    }
    return null
  }
  const original = run ? snapshotInput(run.input) : null
  const [provider, setProvider] = useState<ProviderChoice>(run ? analysisProvider(run.model_version) : 'DEMO')
  const selectedProtocol = protocolCapability(context.capability, provider)
  const providerAllowed = providerEnabled(context.capability, provider)
  const policyIdentity = consentIdentity(selectedProtocol?.policy)
  const [confirmedPolicy, setConfirmedPolicy] = useState<string | null>(null)
  const [selectedContext, setSelectedContext] = useState<ContextChoice | null>(null)
  const [choices, setChoices] = useState<SourceChoice[]>(() => original?.sources.map(source => ({
    asset_id: source.asset_id, required: source.required,
  })) ?? [])
  const [inputError, setInputError] = useState<Error | null>(null)
  const form = useForm<z.infer<typeof formSchema>>({
    resolver: zodResolver(formSchema),
    defaultValues: {
      goal: original?.goal ?? '', from: original ? localDateTime(original.calendar_from, user.time_zone) : '',
      to: original ? localDateTime(original.calendar_to, user.time_zone) : '',
      fromOffset: original ? offsetFor(original.calendar_from, user.time_zone) : '',
      toOffset: original ? offsetFor(original.calendar_to, user.time_zone) : '',
      require_jd: original?.require_jd ?? true, require_resume: original?.require_resume ?? true,
      scenario: run?.scenario ?? 'SUCCESS', acknowledged: false,
    },
  })
  useEffect(() => { form.setValue('acknowledged', false); setConfirmedPolicy(null) },
    [policyIdentity, context.capability?.usage_reconciliation_required, form])
  const enabled = () => guard.active() && context.commandsAllowed
  const assets = useInfiniteQuery({
    queryKey: assetsKey, enabled, staleTime: 0, initialPageParam: '',
    queryFn: async ({ pageParam, signal }) => {
      const page = await assetsApi.list(user.id, application.id, interview.id, pageParam, signal)
      if (page.items.some(item => item.application_id !== application.id || item.interview_id !== interview.id)) {
        throw new ApiError(200, 'INVALID_RESPONSE', '素材归属不匹配，未采用这些来源。')
      }
      signal.throwIfAborted()
      for (const asset of page.items) knownAssets.current.set(asset.id, newestAsset(knownAssets.current.get(asset.id), asset))
      return page
    },
    getNextPageParam: page => page.next_cursor ?? undefined,
  })
  useEffect(() => {
    // Retain explicit facts across page changes; an omitted item is not a deletion.
    for (const asset of assets.data?.pages.flatMap(page => page.items) ?? []) {
      knownAssets.current.set(asset.id, newestAsset(knownAssets.current.get(asset.id), asset))
    }
  }, [assets.data])
  const sources = useQueries({ queries: choices.map(choice => ({
    queryKey: [...analysisKeys.all(user.id), 'source', application.id, interview.id, choice.asset_id], enabled, staleTime: 0,
    queryFn: async ({ signal }: { signal: AbortSignal }) => {
      const asset = await assetsApi.get(user.id, choice.asset_id, signal)
      if (asset.id !== choice.asset_id || asset.application_id !== application.id || asset.interview_id !== interview.id || asset.delete_requested_at) {
        throw new ApiError(404, 'SOURCE_UNAVAILABLE', '素材不在当前面试中，或已进入删除流程。')
      }
      if (asset.state !== 'READY') throw new ApiError(409, 'SOURCE_UNAVAILABLE', '素材尚未可用，请先回素材页完成核验。')
      knownAssets.current.set(asset.id, newestAsset(knownAssets.current.get(asset.id), asset))
      const { document } = await evidenceApi.get(user.id, asset.id, signal)
      if (document && (document.application_id !== application.id || document.interview_id !== interview.id)) {
        throw new ApiError(200, 'INVALID_RESPONSE', '证据归属不匹配，未采用该来源。')
      }
      const previous = cache.getQueryData<SourceSnapshot>([...analysisKeys.all(user.id), 'source', application.id, interview.id, asset.id])
      const problem = sourceProblem(asset.id, asset)
      if (problem) throw problem
      if (asset.version < (previous?.asset.version ?? 0)
        || (document && (!document.revision.current || document.current_version < (previous?.document?.current_version ?? 0)))
        || (!document && previous?.document)) {
        throw new ApiError(409, 'SOURCE_SNAPSHOT_OUTDATED', '读取到了较旧或失效的来源快照，未作为当前版本采用。请重新核对。')
      }
      return { asset, document }
    },
  })) })
  const sourceProblems = choices.map((choice, index) => sourceProblem(choice.asset_id, sources[index].data?.asset))
  useEffect(() => {
    const error = unreadableFailure(assets.error) ? assets.error
      : sourceProblems.find(unreadableFailure) ?? sources.find(source => unreadableFailure(source.error))?.error
    if (error) guard.revoke(error)
  }, [assets.error, sourceProblems, sources, guard])
  const write = useAnalysisCommand<{ input: AnalysisInput; scenario: Analysis['scenario']; provider: ProviderChoice; providerConsent?: ProviderConsent; version?: number }>(
    user.id, guard, analysisKeys.scope(user.id, application.id, interview.id),
    (value, key, signal) => {
      const problem = choices.map((choice, index) => sourceProblem(choice.asset_id, sources[index].data?.asset)).find(Boolean)
      if (problem) throw problem
      if (value.provider !== 'DEMO' && !value.providerConsent) throw new Error('原请求缺少明确的协议配置同意。')
      if (run) {
        if (value.version === undefined) throw new Error('请明确选择要补充的运行版本。')
        return analysesApi.resume(user.id, run.id, value.provider !== 'DEMO'
          ? { input: value.input, version: value.version, real_acknowledged: true, provider_consent: value.providerConsent! }
          : { input: value.input, version: value.version, demo_acknowledged: true }, key, signal)
      }
      return analysesApi.create(user.id, value.provider !== 'DEMO'
        ? { application_id: application.id, interview_id: interview.id, input: value.input, scenario: 'SUCCESS', provider: value.provider, real_acknowledged: true, provider_consent: value.providerConsent! }
        : { application_id: application.id, interview_id: interview.id, input: value.input, scenario: value.scenario, demo_acknowledged: true }, key, signal)
    },
    value => {
      void cache.invalidateQueries({ queryKey: analysisKeys.list(user.id, application.id, interview.id) })
      saved(value)
    },
  )
  const contextMatches = selectedContext?.application === application.version && selectedContext.interview === interview.version
    && selectedContext.material === application.material_revision && (!run || selectedContext.run === run.version)
  const sourceMatches = (choice: SourceChoice, index: number) => {
    const source = sources[index]
    return source.isSuccess && !source.isFetching && choice.revision_id !== undefined
      && !sourceProblem(choice.asset_id, source.data.asset)
      && source.data.asset.version === choice.asset_version
      && (choice.revision_id === null || (source.data.document?.revision.current
        && choice.revision_id === source.data.document.revision.id && choice.document_version === source.data.document.current_version))
  }
  const unavailable = !enabled() || !providerAllowed || (run && !run.can_resume)
  const uncertain = uncertainFailure(write.error)
  const conflict = write.error instanceof ApiError && write.error.status === 409
  const frozen = write.isPending || uncertain || Boolean(unavailable)
  const updateSource = (index: number, patch: Partial<SourceChoice>) => setChoices(previous =>
    previous.map((choice, at) => at === index ? { ...choice, ...patch } : choice))
  const refreshSources = () => {
    if (!guard.active()) return
    void cache.invalidateQueries({ queryKey: analysisKeys.scope(user.id, application.id, interview.id) })
    void cache.invalidateQueries({ queryKey: assetsKey })
    void cache.invalidateQueries({ queryKey: [...analysisKeys.all(user.id), 'source', application.id, interview.id] })
    void refreshRun?.()
  }
  const reviewConflict = () => {
    write.resetIntent(); setSelectedContext(null)
    setChoices(previous => previous.map(choice => ({ asset_id: choice.asset_id, required: choice.required })))
    form.setValue('acknowledged', false)
    refreshSources()
  }
  function submit(values: z.infer<typeof formSchema>) {
    setInputError(null)
    try {
      if (!enabled() || !providerAllowed || (run && !run.can_resume)) throw new Error('服务端当前未允许此操作，请核对能力与运行状态。')
      if (provider !== 'DEMO' && (!policyIdentity || confirmedPolicy !== policyIdentity)) throw new Error('协议模式或策略已变化，请重新明确确认。')
      if (!selectedContext || !contextMatches || context.checkingContext) throw new Error('请明确确认当前投递、面试和资料版本。')
      if (assets.isFetching || assets.isError || choices.some((choice, index) => !sourceMatches(choice, index))) {
        throw new Error('请逐项明确选择当前证据版本，或明确留待补充；读取失败、核对中或旧来源不能提交。')
      }
      const input = analysisInputSchema.parse({
        goal: values.goal, application_version: selectedContext.application, interview_version: selectedContext.interview,
        material_revision: selectedContext.material, require_jd: values.require_jd, require_resume: values.require_resume,
        sources: [...choices].sort((a, b) => a.asset_id.localeCompare(b.asset_id))
          .map(choice => ({ asset_id: choice.asset_id, revision_id: choice.revision_id, required: choice.required })),
        calendar_from: chooseTime(values.from, user.time_zone, values.fromOffset, '范围开始时间'),
        calendar_to: chooseTime(values.to, user.time_zone, values.toOffset, '范围结束时间'),
      })
      write.mutate({ input, scenario: provider !== 'DEMO' ? 'SUCCESS' : values.scenario, provider,
        providerConsent: selectedProtocol?.policy ?? undefined, version: selectedContext?.run })
    } catch (error) {
      if (error instanceof z.ZodError) setInputError(new Error(error.issues[0]?.message ?? '请检查复盘输入。'))
      else if (error instanceof Error) setInputError(error)
      else throw error
    }
  }
  const from = form.watch('from')
  const to = form.watch('to')
  const availableAssets = assets.data?.pages.flatMap(page => page.items)
    .map(item => latestAsset(item.id) ?? item).filter(item => !item.delete_requested_at) ?? []
  return <section className="panel analysis-section" aria-labelledby="analysis-input-title">
    <div className="section-heading"><h2 id="analysis-input-title">{run ? '明确补充输入 · 追加新快照' : '选择本次输入'}</h2>
      <button className="button button--small button--plain" disabled={frozen || assets.isFetching || sources.some(source => source.isFetching)}
        onClick={refreshSources}>核对最新输入版本</button></div>
    <p className="muted">最多 8 项不同素材，至少 1 项为必需。缺少必需证据、JD 或简历会进入等待补充，而不是缩减范围后宣称完成。</p>
    <SourceLinks application={application.id} interview={interview.id} />
    <form className="form-stack" onSubmit={form.handleSubmit(submit)} noValidate>
      <label>复盘处理方式<select value={provider} disabled={Boolean(run) || write.isPending || uncertain || !context.commandsAllowed}
        onChange={event => {
          setProvider(providerChoiceSchema.parse(event.target.value)); form.setValue('acknowledged', false); form.setValue('scenario', 'SUCCESS')
        }}>
        <option value="DEMO">确定性模拟（默认）</option>
        <option value="OPENAI" disabled={!context.capability?.real_provider_enabled}>OpenAI 协议（{context.capability?.provider_mode === 'LOOPBACK'
          ? '本机协议桩' : context.capability?.provider_mode === 'EXTERNAL' ? '外部服务' : '未启用'}）</option>
        <option value="DMXAPI" disabled={!context.capability?.dmxapi.enabled}>DMXAPI 文字（{context.capability?.dmxapi.enabled
          ? context.capability.dmxapi.mode === 'EXTERNAL' ? '外部服务' : '本机协议桩' : '未启用'}）</option>
      </select></label>
      {provider === 'OPENAI' && <p className="analysis-warning">会发送所选文本及最多 4 张已核验图片（每张 10 MB、合计 20 MB）。
        本机桩仅验证协议，不证明模型质量。真实外部处理可能产生费用；预算是冻结费率估算，不是供应商账单。工具只读，任何输出都不能授权正式写入。</p>}
      {provider === 'DMXAPI' && <p className="analysis-warning">仅发送明确选定的文字，不附带图片、PDF 或音频原件。
        {selectedProtocol?.mode === 'EXTERNAL'
          ? '只有操作员批准的 qwen-plus 文字契约可用；按公示合同上界预留 CNY 预算，不代表实际扣费。实际费用仍未知并继续占用额度，不采信响应中的 cost 字段。'
          : '本机 Chat 协议桩与 CNY 合成计价不证明实际模型能力或真实费率；真实计费契约未确认前外部调用保持关闭。'}
        工具只读，任何输出都不能授权正式写入。</p>}
      {provider !== 'DEMO' && selectedProtocol?.policy && <p className="field-hint" style={{ overflowWrap: 'anywhere' }}>
        已显示配置：{selectedProtocol.policy.mode} · {selectedProtocol.policy.policy_id}。模式或策略变化后必须重新确认。</p>}
      <fieldset className="form-stack" disabled={frozen}>
        <label>复盘目标<textarea rows={3} maxLength={2000} {...form.register('goal')} />
          <FieldError message={form.formState.errors.goal?.message} /></label>
        <div className="analysis-input-context">
          <p>读取到的版本：投递 {application.version} · 面试 {interview.version} · JD / 简历第 {application.material_revision} 版{run ? ` · 运行数据版本 ${run.version}` : ''}</p>
          <label className="analysis-check"><input type="checkbox" disabled={context.checkingContext} checked={Boolean(contextMatches)} onChange={event => {
            setSelectedContext(event.target.checked ? { application: application.version, interview: interview.version,
              material: application.material_revision, run: run?.version } : null)
          }} />我明确采用上述当前上下文版本</label>
          {selectedContext && !contextMatches && <p className="analysis-warning">已确认的版本发生变化。请核对后重新确认，不会静默更新提交版本。</p>}
        </div>
        <div className="form-grid">
          <label className="analysis-check"><input type="checkbox" {...form.register('require_jd')} />JD 是必需输入（空白时等待补充）</label>
          <label className="analysis-check"><input type="checkbox" {...form.register('require_resume')} />简历是必需输入（空白时等待补充）</label>
        </div>
        <section aria-labelledby="analysis-source-title"><h3 id="analysis-source-title">素材与明确的证据版本</h3>
          <AnalysisError error={assets.error} retry={() => { void assets.refetch() }} />
          {assets.isPending && <Loading text="正在读取这轮素材…" />}
          {!assets.isError && <div className="analysis-source-picker">{availableAssets.map(asset => <label className="analysis-check" key={asset.id}>
            <input type="checkbox" checked={choices.some(choice => choice.asset_id === asset.id)}
              disabled={asset.state !== 'READY' || (choices.length >= 8 && !choices.some(choice => choice.asset_id === asset.id))}
              onChange={event => setChoices(previous => event.target.checked
                ? [...previous, { asset_id: asset.id, required: true }] : previous.filter(choice => choice.asset_id !== asset.id))} />
            <span>纳入 {asset.file_name}<small>{asset.state === 'READY' ? '已核验 · 尚需选择证据版本' : '尚未可用，请先回素材页处理'}</small></span>
          </label>)}</div>}
          {!assets.isPending && !assets.isError && !availableAssets.length && <p className="empty-panel">暂无可选素材，请先上传并核验。不会凭空创建来源。</p>}
          {!assets.isError && assets.hasNextPage && <button className="text-button" type="button" disabled={assets.isFetchingNextPage}
            onClick={() => { void assets.fetchNextPage() }}>加载更早的素材</button>}
          {choices.map((choice, index) => {
            const source = sources[index]
            const current = source.isSuccess && !sourceProblems[index] ? source.data : null
            const document = current?.document
            return <div className="analysis-source-choice" key={choice.asset_id}>
              <div className="section-heading"><h4>{current?.asset.file_name ?? `素材 ${choice.asset_id}`}</h4>
                <button className="text-button" type="button" onClick={() => setChoices(previous => previous.filter(item => item.asset_id !== choice.asset_id))}>移除此项选择</button></div>
              <AnalysisError error={sourceProblems[index] ?? source.error} retry={refreshSources} />
              {source.isPending && <Loading text="正在读取可选证据版本…" />}
              {current && <>
                <label>证据版本 · {current.asset.file_name}<select value={choice.revision_id === undefined ? '' : choice.revision_id ?? 'missing'}
                  disabled={source.isFetching} onChange={event => {
                    updateSource(index, { revision_id: event.target.value === 'missing' ? null : event.target.value || undefined,
                      asset_version: current.asset.version, document_version: document?.current_version })
                  }}>
                  <option value="">请选择当前版本，或明确留待补充</option>
                  {document && <option value={document.revision.id}>版本 {document.revision.version} · 读取时的当前版 · {document.revision.id}</option>}
                  {choice.revision_id && choice.revision_id !== document?.revision.id && <option value={choice.revision_id} disabled>已选旧版本 · 需重新选择</option>}
                  <option value="missing">暂不提供证据版本（必需项将等待补充）</option>
                </select></label>
                {!document && <p className="muted">尚无证据正文。可先明确留待补充，或回证据页采用已完成解析。</p>}
                {choice.revision_id !== undefined && !source.isFetching && !sourceMatches(choice, index)
                  && <p className="analysis-warning">所选来源已变化，请明确重选当前版本。</p>}
                {document && <p className="field-hint">当前证据第 {document.current_version} 版 · {document.revision.simulated ? '模拟 / 协议桩来源' : '协议解析来源'}，不能定位原件时间或区域。</p>}
              </>}
              <label className="analysis-check"><input type="checkbox" checked={choice.required}
                onChange={event => updateSource(index, { required: event.target.checked })} />此素材为必需输入</label>
            </div>
          })}
        </section>
        <section><h3>只读候选排程范围</h3><p className="muted">按账号时区 {user.time_zone} 解释，最多 62 天；结束为不含边界。仅供读取日历和提出候选，不会预约。</p>
          <div className="form-grid analysis-section">
            <label>范围开始<input type="datetime-local" {...form.register('from')} min="1000-01-01T00:00" />
              <FieldError message={form.formState.errors.from?.message} /></label>
            <label>范围结束<input type="datetime-local" {...form.register('to')} min="1000-01-01T00:00" />
              <FieldError message={form.formState.errors.to?.message} /></label>
          </div>
          <OffsetChoice local={from} zone={user.time_zone} label="范围开始" value={form.watch('fromOffset')} onChange={value => form.setValue('fromOffset', value)} />
          <OffsetChoice local={to} zone={user.time_zone} label="范围结束" value={form.watch('toOffset')} onChange={value => form.setValue('toOffset', value)} />
        </section>
        {!run && provider === 'DEMO' && <label>模拟场景<select {...form.register('scenario')}>{Object.entries(scenarios).map(([value, label]) =>
          <option value={value} key={value}>{label}</option>)}</select><span className="field-hint">这是流程 / 故障模拟，不是对素材质量的检测。</span></label>}
        {run && <p className="muted">沿用原处理方式{provider === 'DEMO' ? `：${scenarios[run.scenario]}` : '与固定报价'}。补充追加新输入快照，不重置预算、工具次数或活动时间。</p>}
        <label className="analysis-check"><input type="checkbox" {...form.register('acknowledged', {
          onChange: event => setConfirmedPolicy(event.target.checked ? policyIdentity : null),
        })} />
          {provider === 'DEMO' ? '我确认这是确定性模拟，无真实模型或识别质量保证，无真实费用，也不会写入正式任务、日程或提醒。'
            : selectedProtocol?.mode === 'LOOPBACK' ? '我明确同意向本机协议桩发送上述输入；测试响应不是实际模型结论，不授权正式写入。'
              : provider === 'DMXAPI' ? selectedProtocol?.policy
                ? '我明确同意向已批准的 DMXAPI qwen-plus 服务发送上述文字，并接受可能的费用；未知费用仍占预算，结果需要人工核对，不授权正式写入。'
                : 'DMXAPI 真实通道尚未启用；保存密钥或勾选确认不会产生外部调用授权。'
              : '我明确同意向已配置的 OpenAI 服务发送上述文本与图片，并接受可能的费用；结果需要人工核对，不授权正式写入。'}</label>
        <FieldError message={form.formState.errors.acknowledged?.message} />
        <div className="form-actions"><button className="button" type="submit"
          disabled={conflict || context.checkingContext || assets.isPending || assets.isFetching || assets.isError
            || sourceProblems.some(Boolean) || sources.some(source => source.isFetching || source.isError)}>
          {write.isPending ? '正在提交持久请求…' : run ? '提交补充输入' : provider === 'DEMO' ? '创建持久模拟复盘' : '创建协议复盘'}</button>
          {close && <button className="text-button" type="button" onClick={close}>暂不补充</button>}</div>
      </fieldset>
      <AnalysisError error={inputError ?? write.error} />
      {uncertain && <div className="analysis-warning"><p>提交可能已保存。输入与幂等编号已冻结；重发会使用同一份输入和同一编号，不会自动新建。</p>
        <button className="button button--plain" type="button" onClick={write.replay}>重发同一请求</button></div>}
      {conflict && <button className="button button--plain" type="button" onClick={reviewConflict}>核对后重新选择来源与版本</button>}
      {unavailable && <p className="analysis-warning">当前能力或运行状态已不允许补充 / 创建。草稿未提交，请核对快照。</p>}
      <p className="field-hint">离开页面会停止本页请求，但不撤销已被服务器接收的运行；不确定时先从列表核对。</p>
    </form>
  </section>
}
