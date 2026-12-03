import { useState } from 'react'
import { useForm } from 'react-hook-form'
import { zodResolver } from '@hookform/resolvers/zod'
import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Link, useNavigate, useOutletContext, useParams, useSearchParams } from 'react-router'
import { z } from 'zod'
import { ApiError } from '../../api/client'
import type { User } from '../../api/client'
import { learningApi, taskStatuses } from '../../api/learning'
import type { ChangeTaskStatus, LearningTask, Question, TaskInput, TaskStatus } from '../../api/learning'
import { ErrorNotice, FieldError, Loading } from '../../components/Feedback'
import { isCurrentUser } from '../../session'
import { usePrivateDataGuard } from '../../privateData'
import { CalendarLinks } from '../calendar/CalendarLinks'
import { formatRange } from '../calendar/time'
import { recordedAt, refreshLearning, useCreateRecord } from './shared'

const taskFormSchema = z.object({
  title: z.string().trim().min(1, '请输入任务名称。').max(160, '名称最多 160 个字符。'),
  notes: z.string().max(2000, '说明最多 2,000 个字符。'), application_id: z.string(),
})
type TaskValues = z.infer<typeof taskFormSchema>
const completionSchema = z.object({
  actual_minutes: z.string().refine((value) => value === '' || /^\d+$/.test(value) && Number(value) >= 1 && Number(value) <= 10080, '请填写 1–10,080 的整数分钟，或留空。'),
  completion_notes: z.string().max(2000, '完成说明最多 2,000 个字符。'),
})

export function CreateTaskPage() {
  const user = useOutletContext<User>()
  const [params] = useSearchParams()
  const source = params.get('question') ?? ''
  const application = params.get('application') ?? ''
  const valid = (!source || z.uuid().safeParse(source).success) && (!application || z.uuid().safeParse(application).success)
  const question = useQuery({
    queryKey: ['learning-question', user.id, source], enabled: () => isCurrentUser(user.id) && valid && Boolean(source),
    queryFn: ({ signal }) => learningApi.question(user.id, source, signal),
  })
  return <main className="page narrow-page learning-detail">
    <Link className="back-link" to={source ? `/learning/questions/${source}` : '/learning'}>← 返回{source ? '问题复盘' : '学习任务'}</Link>
    <div className="page-heading"><div><span className="section-label">把要练习的事，变成具体的一步</span><h1>新建学习任务</h1></div></div>
    <p className="muted">手动创建待开始任务。来源会保留；需要预约时再选择日历时段，不把任务完成等同于知识掌握。</p>
    {!valid && <ErrorNotice error={new Error('任务来源链接无效，请从问题或投递详情重新进入。')} />}
    {valid && source && question.isPending && <Loading text="正在读取来源问题…" />}
    <ErrorNotice error={question.error} onRetry={() => { void question.refetch() }} />
    {valid && (!source || question.data && !question.isError) && <CreateTaskForm key={source || application || 'new'}
      owner={user.id} question={question.data} application={application} />}
  </main>
}

function CreateTaskForm({ owner, question, application }: { owner: string; question?: Question; application: string }) {
  const navigate = useNavigate()
  const form = useForm<TaskValues>({
    resolver: zodResolver(taskFormSchema), defaultValues: {
      title: question ? `练习 · ${question.question}`.slice(0, 160) : '', notes: '', application_id: question?.application_id ?? application,
    },
  })
  const save = useCreateRecord<TaskInput>(owner, (input, key) => learningApi.createTask(owner, input, key),
    (id) => { void navigate(`/learning/tasks/${id}`, { replace: true }) }, 'learning_tasks')
  return <form className="panel form-stack" noValidate onSubmit={form.handleSubmit((values) => save.submit({
    title: values.title, notes: values.notes || null, application_id: values.application_id || null, question_id: question?.id ?? null,
  }))}>
    <fieldset className="form-stack" disabled={save.busy}>
      {question && <div className="copy-hint"><strong>来源问题</strong><p className="preserve-lines">{question.question}</p>
        <Link to={`/learning/questions/${question.id}`}>查看原回答与修订</Link></div>}
      <TaskFields form={form} />
      {question?.application_id ? <p className="field-hint">已关联问题所属投递。创建后来源不会被任务编辑覆盖。</p>
        : <CalendarLinks owner={owner} applicationId={form.watch('application_id')} interviewId="" allowInterview={false}
          onApplication={(value) => form.setValue('application_id', value)} onInterview={() => {}} />}
      <button className="button" type="submit">{save.busy ? '正在保存…' : '创建学习任务'}</button>
    </fieldset>
    <ErrorNotice error={save.error} />
  </form>
}

function TaskFields({ form }: { form: ReturnType<typeof useForm<TaskValues>> }) {
  return <>
    <label>任务名称<input {...form.register('title')} maxLength={160} placeholder="例如：用自己的话复述事务隔离级别" />
      <FieldError message={form.formState.errors.title?.message} /></label>
    <label>任务说明（选填）<textarea {...form.register('notes')} maxLength={2000} rows={4} />
      <FieldError message={form.formState.errors.notes?.message} /></label>
  </>
}

export function TaskDetailPage() {
  const user = useOutletContext<User>()
  const { id = '' } = useParams()
  const valid = z.uuid().safeParse(id).success
  const [editing, setEditing] = useState(false)
  const [action, setAction] = useState<TaskStatus | null>(null)
  const [notice, setNotice] = useState('')
  const task = useQuery({
    queryKey: ['learning-task', user.id, id], enabled: () => isCurrentUser(user.id) && valid,
    queryFn: ({ signal }) => learningApi.task(user.id, id, signal),
  })
  const completions = useInfiniteQuery({
    queryKey: ['learning-completions', user.id, id], enabled: () => isCurrentUser(user.id) && Boolean(task.data),
    initialPageParam: undefined as number | undefined,
    queryFn: ({ pageParam, signal }) => learningApi.completions(user.id, id, pageParam, signal),
    getNextPageParam: (last) => last.next_before ?? undefined,
  })
  const record = task.data
  const active = record?.status === 'PENDING' || record?.status === 'IN_PROGRESS'
  const done = (message: string) => { setEditing(false); setAction(null); setNotice(message) }
  return <main className="page narrow-page learning-detail">
    <Link className="back-link" to="/learning">← 返回学习任务</Link>
    {!valid && <ErrorNotice error={new Error('任务编号无效，请从学习记录重新打开。')} />}
    {valid && task.isPending && <Loading text="正在读取学习任务…" />}
    <ErrorNotice error={task.error} onRetry={() => { void task.refetch() }} />
    {record && !task.isError && <>
      <div className="page-heading"><div><span className="section-label">学习任务 · 完成记录不是掌握证明</span><h1>学习任务</h1></div>
        {!editing && !action && <button className="button button--plain" onClick={() => { setEditing(true); setNotice('') }}>编辑任务</button>}</div>
      {notice && <p className="success-notice" role="status">{notice}</p>}
      <section className="panel">
        <span className={`task-status task-status--${record.status.toLowerCase()}`}>{taskStatuses.find((item) => item.value === record.status)?.label}</span>
        <h2>{record.title}</h2><p className="preserve-lines">{record.notes || '未填写任务说明'}</p>
        <p className="muted">版本 {record.version} · 创建于 {recordedAt(record.created_at, user.time_zone)}</p>
        <div className="form-actions">{record.question_id && <Link className="back-link" to={`/learning/questions/${record.question_id}`}>查看来源问题与答案</Link>}
          {record.application_id && <Link className="back-link" to={`/applications/${record.application_id}`}>查看关联投递</Link>}</div>
        <h3>准备日程</h3>
        {record.calendar_event_id && record.scheduled_start && record.scheduled_end ? <>
          <p>{formatRange(record.scheduled_start, record.scheduled_end, user.time_zone)} · {user.time_zone}</p>
          <Link className="back-link" to={`/calendar?event=${record.calendar_event_id}`}>查看日程 / 改期</Link>
        </> : <><p className="muted">尚无有效预约。任务存在不表示已经排期。</p>
          {active && <Link className="button button--small button--plain" to={`/calendar?task=${record.id}`}>安排准备时间</Link>}</>}
        <p className="field-hint">日程时间与完成事实分别保存。完成任务不自动改期或释放预约；取消任务会同步取消有效预约，旧记录仍保留。</p>
        {!editing && !action && <div className="form-actions task-actions">
          {record.status === 'PENDING' && <button className="button button--plain" onClick={() => setAction('IN_PROGRESS')}>开始任务</button>}
          {active ? <><button className="button" onClick={() => setAction('COMPLETED')}>记录完成</button>
            <button className="text-button cancel-action" onClick={() => setAction('CANCELLED')}>取消任务</button></>
            : <button className="button button--plain" onClick={() => setAction('IN_PROGRESS')}>重新开始</button>}
        </div>}
      </section>
      {editing && <TaskEditor key={id} owner={user.id} task={record} onClose={() => setEditing(false)} onSaved={() => done('任务修改已保存，来源和完成历史未改变。')} />}
      {action && <TaskAction key={`${id}-${action}`} owner={user.id} task={record} action={action} onClose={() => setAction(null)}
        onSaved={() => done(action === 'COMPLETED' ? '已保存这次完成事实；不代表已掌握，原日程保持不变。' : action === 'CANCELLED' ? '任务已取消，有效预约已同步释放。' : '任务已开始，既有完成历史仍然保留。')} />}
      <div className="section-heading"><div><span className="section-label">你实际填写的完成情况</span><h2>完成记录 · {record.completion_count} 次</h2></div></div>
      {completions.isFetching && <Loading text="正在读取完成历史…" />}
      <ErrorNotice error={completions.error} onRetry={() => { void completions.refetch() }} />
      {!completions.isError && completions.data && <div className="answer-history">
        {completions.data.pages.flatMap((page) => page.items).map((fact) => <article className="panel" key={fact.task_version}>
          <h3>{recordedAt(fact.completed_at, user.time_zone)} · 手动记录</h3>
          <p>{fact.actual_minutes === null ? '未填写实际用时' : `实际用时 ${fact.actual_minutes} 分钟`} · 任务版本 {fact.task_version}</p>
          <p className="preserve-lines">{fact.notes || '未填写完成说明'}</p>
        </article>)}
        {!completions.data.pages[0].items.length && <div className="empty-panel">还没有完成记录。日程结束或任务开始不会自动制造完成事实。</div>}
      </div>}
      {completions.hasNextPage && <button className="button button--plain load-more" disabled={completions.isFetchingNextPage}
        onClick={() => { void completions.fetchNextPage() }}>加载更早完成记录</button>}
    </>}
  </main>
}

function TaskEditor({ owner, task, onSaved, onClose }: { owner: string; task: LearningTask; onSaved: () => void; onClose: () => void }) {
  const cache = useQueryClient()
  const guard = usePrivateDataGuard(owner, ['learning_tasks'])
  const [basis, setBasis] = useState(task)
  const form = useForm<TaskValues>({ resolver: zodResolver(taskFormSchema), defaultValues: { title: task.title, notes: task.notes ?? '', application_id: task.application_id ?? '' } })
  const save = useMutation({
    mutationKey: ['edit-learning-task', owner],
    mutationFn: (values: TaskValues) => guard.run(() => learningApi.editTask(owner, task.id, { title: values.title, notes: values.notes || null, version: basis.version })),
    onSuccess: async () => { if (!guard.active()) return; await refreshLearning(cache, owner); if (guard.active()) onSaved() },
  })
  const reload = useMutation({
    mutationKey: ['reload-learning-task', owner], mutationFn: () => guard.run(() => learningApi.task(owner, task.id)),
    onSuccess: (current) => {
      if (!guard.active()) return
      setBasis(current); form.reset({ title: current.title, notes: current.notes ?? '', application_id: current.application_id ?? '' }); save.reset()
    },
  })
  return <form className="panel form-stack" noValidate onSubmit={form.handleSubmit((values) => save.mutate(values))}>
    <h2>编辑任务</h2><p className="muted">基于版本 {basis.version}。只修改任务名称与说明，不修改原问题或独立日程名称。</p>
    <fieldset className="form-stack" disabled={save.isPending || reload.isPending}><TaskFields form={form} />
      <div className="form-actions"><button className="button" type="submit">保存任务修改</button>
        <button className="text-button" type="button" onClick={onClose}>取消编辑</button></div></fieldset>
    <ErrorNotice error={reload.error ?? save.error} />
    {save.error instanceof ApiError && save.error.code === 'VERSION_CONFLICT' && <button className="text-button" type="button"
      disabled={reload.isPending} onClick={() => reload.mutate()}>放弃此草稿，载入服务器最新记录</button>}
  </form>
}

function TaskAction({ owner, task, action, onSaved, onClose }: {
  owner: string; task: LearningTask; action: TaskStatus; onSaved: () => void; onClose: () => void
}) {
  const cache = useQueryClient()
  const guard = usePrivateDataGuard(owner, ['learning_tasks'])
  const [version] = useState(task.version)
  const form = useForm<z.infer<typeof completionSchema>>({ resolver: zodResolver(completionSchema), defaultValues: { actual_minutes: '', completion_notes: '' } })
  const save = useMutation({
    mutationKey: ['learning-task-status', owner], mutationFn: (input: ChangeTaskStatus) => guard.run(() => learningApi.changeStatus(owner, task.id, input)),
    onSuccess: async () => { if (!guard.active()) return; await refreshLearning(cache, owner); if (guard.active()) onSaved() },
  })
  const reload = useMutation({
    mutationKey: ['reload-task-status', owner], mutationFn: () => guard.run(() => learningApi.task(owner, task.id)),
    onSuccess: async () => { if (!guard.active()) return; await refreshLearning(cache, owner); if (guard.active()) onClose() },
  })
  return <form className="panel form-stack" noValidate onSubmit={form.handleSubmit((values) => save.mutate({
    status: action, version, actual_minutes: action === 'COMPLETED' && values.actual_minutes !== '' ? Number(values.actual_minutes) : null,
    completion_notes: action === 'COMPLETED' ? values.completion_notes || null : null,
  }))}>
    <h2>{action === 'COMPLETED' ? '记录这次完成' : action === 'CANCELLED' ? '确认取消任务' : '确认开始任务'}</h2>
    <fieldset className="form-stack" disabled={save.isPending || reload.isPending}>
      {action === 'COMPLETED' ? <>
        <p className="muted">仅记录你明确报告的一次完成；不会推断答题正确率或掌握程度。</p>
        <label>实际用时（分钟，选填）<input type="number" min={1} max={10080} step={1} {...form.register('actual_minutes')} />
          <FieldError message={form.formState.errors.actual_minutes?.message} /></label>
        <label>完成说明（选填）<textarea {...form.register('completion_notes')} rows={3} maxLength={2000} />
          <FieldError message={form.formState.errors.completion_notes?.message} /></label>
      </> : <p>{action === 'CANCELLED' ? '有效准备预约会同时取消并释放时间；任务、日程和已有完成历史仍然保留。' : '任务将变为进行中；既有完成记录不会被清除，不会自动创建新预约。'}</p>}
      <div className="form-actions"><button className="button" type="submit">{save.isPending ? '正在保存…' : action === 'COMPLETED' ? '保存完成记录' : action === 'CANCELLED' ? '确认取消任务' : '确认开始'}</button>
        <button className="text-button" type="button" onClick={onClose}>暂不修改</button></div>
    </fieldset>
    <ErrorNotice error={reload.error ?? save.error} />
    {save.error instanceof ApiError && save.error.status === 409 && <button className="text-button" type="button"
      disabled={reload.isPending} onClick={() => reload.mutate()}>放弃此操作，刷新最新任务状态</button>}
  </form>
}
