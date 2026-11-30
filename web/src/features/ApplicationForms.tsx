import { useRef, useState } from 'react'
import { FormProvider, useForm, useFormContext } from 'react-hook-form'
import { zodResolver } from '@hookform/resolvers/zod'
import { useMutation, useQueryClient } from '@tanstack/react-query'
import type { QueryClient } from '@tanstack/react-query'
import { Link, useNavigate, useOutletContext } from 'react-router'
import { z } from 'zod'
import { api, ApiError, interviewStatuses, interviewStatusSchema, stages, stageSchema } from '../api/client'
import type { Application, CreateApplication, Interview, Material, User } from '../api/client'
import { isCurrentUser } from '../session'
import { ErrorNotice, FieldError } from '../components/Feedback'

const metadataSchema = z.object({
  company_name: z.string().trim().min(1, '请输入公司名称。').max(120, '最多 120 个字符。'),
  job_title: z.string().trim().min(1, '请输入岗位名称。').max(160, '最多 160 个字符。'),
  source: z.string().trim().max(120, '最多 120 个字符。'),
  notes: z.string().max(2000, '备注最多 2,000 个字符。'),
  stage: stageSchema,
  follow_up_date: z.union([z.literal(''), z.iso.date().refine((value) => value >= '1000-01-01' && value <= '9999-12-31', '日期需在 1000–9999 年之间。')]),
})
const materialSchema = z.object({
  jd_content: z.string().max(20000, 'JD 最多 20,000 个字符。'),
  resume_content: z.string().max(20000, '简历最多 20,000 个字符。'),
})
const createSchema = metadataSchema.extend(materialSchema.shape)
const interviewSchema = z.object({
  round_name: z.string().trim().min(1, '请输入轮次名称。').max(80, '最多 80 个字符。'),
  status: interviewStatusSchema,
  notes: z.string().max(2000, '备注最多 2,000 个字符。'),
})
type MetadataValues = z.infer<typeof metadataSchema>

function metadata(values: MetadataValues) {
  return {
    company_name: values.company_name, job_title: values.job_title, stage: values.stage,
    source: values.source || null, notes: values.notes || null, follow_up_date: values.follow_up_date || null,
  }
}

function MetadataFields() {
  const { register, formState: { errors } } = useFormContext<MetadataValues>()
  return (
    <>
      <div className="form-grid">
        <label>公司名称<input {...register('company_name')} maxLength={120} />
          <FieldError message={errors.company_name?.message} />
        </label>
        <label>岗位名称<input {...register('job_title')} maxLength={160} />
          <FieldError message={errors.job_title?.message} />
        </label>
        <label>投递阶段<select {...register('stage')}>
          {stages.map((stage) => <option value={stage.value} key={stage.value}>{stage.label}</option>)}
        </select><FieldError message={errors.stage?.message} /></label>
        <label>来源（选填）<input {...register('source')} maxLength={120} placeholder="例如：校招官网" />
          <FieldError message={errors.source?.message} />
        </label>
        <label>跟进日期（选填）<input type="date" {...register('follow_up_date')} min="1000-01-01" max="9999-12-31" />
          <span className="field-hint">仅作日期标记，不会创建日程或提醒。</span>
          <FieldError message={errors.follow_up_date?.message} />
        </label>
      </div>
      <label>投递备注（选填）<textarea {...register('notes')} maxLength={2000} rows={3} />
        <FieldError message={errors.notes?.message} />
      </label>
    </>
  )
}

function MaterialFields() {
  const { register, formState: { errors } } = useFormContext<z.infer<typeof materialSchema>>()
  return (
    <div className="form-grid">
      <label>JD 文本（选填）<textarea {...register('jd_content')} maxLength={20000} rows={7} placeholder="仅粘贴合成的岗位要求" />
        <FieldError message={errors.jd_content?.message} />
      </label>
      <label>简历文本（选填）<textarea {...register('resume_content')} maxLength={20000} rows={7} placeholder="仅粘贴合成的简历片段" />
        <FieldError message={errors.resume_content?.message} />
      </label>
    </div>
  )
}

export function CreateApplicationPage() {
  const user = useOutletContext<User>()
  const navigate = useNavigate()
  const cache = useQueryClient()
  const [submissionError, setSubmissionError] = useState<Error | null>(null)
  const attempt = useRef<{ fingerprint: string; key: string } | null>(null)
  const form = useForm<z.infer<typeof createSchema>>({
    resolver: zodResolver(createSchema),
    defaultValues: { company_name: '', job_title: '', source: '', notes: '', stage: 'SAVED', jd_content: '', resume_content: '', follow_up_date: '' },
  })
  const create = useMutation({
    mutationKey: ['create-application', user.id],
    mutationFn: ({ input, key }: { input: CreateApplication; key: string }) => api.createApplication(user.id, input, key),
    onSuccess: async () => {
      if (isCurrentUser(user.id)) await Promise.all([
        cache.invalidateQueries({ queryKey: ['applications', user.id] }),
        cache.invalidateQueries({ queryKey: ['overview', user.id] }),
      ])
    },
  })

  function submit(values: z.infer<typeof createSchema>) {
    const input = { ...metadata(values), jd_content: values.jd_content, resume_content: values.resume_content }
    const fingerprint = JSON.stringify(input)
    if (attempt.current && attempt.current.fingerprint !== fingerprint &&
        create.error instanceof ApiError && (create.error.status === 0 || create.error.status >= 500 || create.error.code === 'INVALID_RESPONSE')) {
      setSubmissionError(new Error('上次提交结果尚未确认。请先在看板确认是否已创建，或恢复原内容重试；修改内容后不能自动当作一次新投递。'))
      return
    }
    if (attempt.current?.fingerprint !== fingerprint) attempt.current = { fingerprint, key: crypto.randomUUID() }
    setSubmissionError(null)
    create.mutate({ input, key: attempt.current.key }, {
      onSuccess: (result) => { if (isCurrentUser(user.id)) void navigate(`/applications/${result.id}`, { replace: true }) },
    })
  }

  return (
    <main className="page narrow-page">
      <Link className="back-link" to="/applications">← 返回投递看板</Link>
      <div className="page-heading"><div><span className="section-label">建立一份可追溯的记录</span><h1>新增投递</h1></div></div>
      <p className="muted">资料会保存为独立版本；留空表示未提供，不代表已完成分析。当前请只使用合成演示内容。</p>
      <FormProvider {...form}>
        <form className="panel form-stack" onSubmit={form.handleSubmit(submit)} noValidate>
          <fieldset className="form-stack" disabled={create.isPending}>
            <MetadataFields />
            <h2 className="subheading">初始资料 · 第 1 版</h2>
            <MaterialFields />
            <ErrorNotice error={submissionError ?? create.error} />
            <div className="form-actions"><button className="button" type="submit">{create.isPending ? '正在创建…' : '创建投递'}</button></div>
          </fieldset>
        </form>
      </FormProvider>
    </main>
  )
}

type EditorProps = { application: Application; owner: string; onSaved: () => void; onCancel: () => void }

async function refreshRecord(cache: QueryClient, owner: string, id: string, related: 'history' | 'materials' | 'interviews') {
  if (!isCurrentUser(owner)) return
  await Promise.all([
    cache.invalidateQueries({ queryKey: ['application', owner, id] }),
    cache.invalidateQueries({ queryKey: ['applications', owner] }),
    cache.invalidateQueries({ queryKey: [related, owner, id] }),
    cache.invalidateQueries({ queryKey: ['overview', owner] }),
    ...(related === 'interviews' ? [
      cache.invalidateQueries({ queryKey: ['calendar', owner] }),
      cache.invalidateQueries({ queryKey: ['calendar-settings', owner] }),
      cache.invalidateQueries({ queryKey: ['calendar-event', owner] }),
      cache.invalidateQueries({ queryKey: ['calendar-agenda', owner] }),
    ] : []),
  ])
}

export function MetadataEditor({ application, owner, onSaved, onCancel }: EditorProps) {
  const cache = useQueryClient()
  const form = useForm<MetadataValues>({
    resolver: zodResolver(metadataSchema),
    defaultValues: { ...application, source: application.source ?? '', notes: application.notes ?? '', follow_up_date: application.follow_up_date ?? '' },
  })
  const save = useMutation({
    mutationKey: ['edit-application', owner],
    mutationFn: (values: MetadataValues) =>
      api.editApplication(owner, application.id, { ...metadata(values), version: application.version }),
    onSuccess: () => refreshRecord(cache, owner, application.id, 'history'),
    onError: (error) => {
      if (error instanceof ApiError && error.status === 409) return refreshRecord(cache, owner, application.id, 'history')
    },
  })
  return (
    <FormProvider {...form}>
      <form className="panel form-stack" onSubmit={form.handleSubmit((value) => save.mutate(value, { onSuccess: onSaved }))} noValidate>
        <h2>编辑投递信息</h2>
        <p className="muted">基于数据版本 {application.version} 编辑；保存不会改写已有资料快照。</p>
        <fieldset className="form-stack" disabled={save.isPending}>
          <MetadataFields /><ErrorNotice error={save.error} />
          <EditorActions pending={save.isPending} onCancel={onCancel} />
        </fieldset>
      </form>
    </FormProvider>
  )
}

export function MaterialEditor({ application, material, owner, onSaved, onCancel }: EditorProps & { material: Material }) {
  const cache = useQueryClient()
  const form = useForm<z.infer<typeof materialSchema>>({
    resolver: zodResolver(materialSchema),
    defaultValues: { jd_content: material.jd_content, resume_content: material.resume_content },
  })
  const save = useMutation({
    mutationKey: ['add-materials', owner],
    mutationFn: (values: z.infer<typeof materialSchema>) =>
      api.addMaterials(owner, application.id, { ...values, version: application.version }),
    onSuccess: () => refreshRecord(cache, owner, application.id, 'materials'),
    onError: (error) => {
      if (error instanceof ApiError && error.status === 409) return refreshRecord(cache, owner, application.id, 'materials')
    },
  })
  return (
    <FormProvider {...form}>
      <form className="panel form-stack" onSubmit={form.handleSubmit((value) => save.mutate(value, { onSuccess: onSaved }))} noValidate>
        <h2>新增资料版本</h2>
        <p className="muted">从第 {material.revision} 版继续编辑。保存后旧版依然可查，不会被替换或删除。</p>
        <fieldset className="form-stack" disabled={save.isPending}>
          <MaterialFields /><ErrorNotice error={save.error} />
          <EditorActions pending={save.isPending} onCancel={onCancel} />
        </fieldset>
      </form>
    </FormProvider>
  )
}

export function InterviewEditor({ application, interview, owner, onSaved, onCancel }: EditorProps & { interview?: Interview }) {
  const cache = useQueryClient()
  const form = useForm<z.infer<typeof interviewSchema>>({
    resolver: zodResolver(interviewSchema),
    defaultValues: { round_name: interview?.round_name ?? '', status: interview?.status ?? 'PLANNED', notes: interview?.notes ?? '' },
  })
  const save = useMutation({
    mutationKey: ['save-interview', owner],
    mutationFn: (values: z.infer<typeof interviewSchema>) => {
      const input = { ...values, notes: values.notes || null, version: interview?.version ?? application.version }
      return interview ? api.editInterview(owner, application.id, interview.id, input) : api.addInterview(owner, application.id, input)
    },
    onSuccess: () => refreshRecord(cache, owner, application.id, 'interviews'),
    onError: (error) => {
      if (error instanceof ApiError && error.status === 409) return refreshRecord(cache, owner, application.id, 'interviews')
    },
  })
  return (
    <form className="panel form-stack" onSubmit={form.handleSubmit((value) => save.mutate(value, { onSuccess: onSaved }))} noValidate>
      <h2>{interview ? '编辑面试轮次' : '新增面试轮次'}</h2>
      <p className="muted">新增轮次不自动预约，也不改变投递阶段。取消已有轮次时会同时取消其当前日历预约。</p>
      <fieldset className="form-stack" disabled={save.isPending}>
        <div className="form-grid">
          <label>轮次名称<input {...form.register('round_name')} maxLength={80} placeholder="例如：技术一面" />
            <FieldError message={form.formState.errors.round_name?.message} />
          </label>
          <label>面试状态<select {...form.register('status')}>
            {interviewStatuses.map((status) => <option key={status.value} value={status.value}>{status.label}</option>)}
          </select><FieldError message={form.formState.errors.status?.message} /></label>
        </div>
        <label>面试备注（选填）<textarea {...form.register('notes')} maxLength={2000} rows={4} />
          <FieldError message={form.formState.errors.notes?.message} />
        </label>
        <ErrorNotice error={save.error} /><EditorActions pending={save.isPending} onCancel={onCancel} />
      </fieldset>
    </form>
  )
}

function EditorActions({ pending, onCancel }: { pending: boolean; onCancel: () => void }) {
  return (
    <div className="form-actions">
      <button className="button" type="submit">{pending ? '正在保存…' : '保存修改'}</button>
      <button className="button button--plain" type="button" onClick={onCancel}>取消编辑</button>
    </div>
  )
}
