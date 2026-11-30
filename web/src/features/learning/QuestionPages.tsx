import { useState } from 'react'
import { useForm } from 'react-hook-form'
import { zodResolver } from '@hookform/resolvers/zod'
import { useInfiniteQuery, useMutation, useQuery } from '@tanstack/react-query'
import { Link, useNavigate, useOutletContext, useParams, useSearchParams } from 'react-router'
import { z } from 'zod'
import { ApiError } from '../../api/client'
import type { User } from '../../api/client'
import { learningApi } from '../../api/learning'
import type { AnswerInput, Question, QuestionInput } from '../../api/learning'
import { ErrorNotice, FieldError, Loading } from '../../components/Feedback'
import { isCurrentUser } from '../../session'
import { CalendarLinks } from '../calendar/CalendarLinks'
import { recordedAt, useCreateRecord } from './shared'

const questionFormSchema = z.object({
  question: z.string().max(2000, '问题最多 2,000 个字符。').refine((value) => value.trim().length > 0, '请输入问题。'),
  original_answer: z.string().max(20000, '原回答最多 20,000 个字符。'),
  source: z.string().max(2000, '来源最多 2,000 个字符。'), application_id: z.string(), interview_id: z.string(),
})
const answerFormSchema = z.object({
  answer: z.string().max(20000, '答案最多 20,000 个字符。').refine((value) => value.trim().length > 0, '请输入修订答案。'),
  notes: z.string().max(2000, '说明最多 2,000 个字符。'),
})

export function CreateQuestionPage() {
  const user = useOutletContext<User>()
  const navigate = useNavigate()
  const [params] = useSearchParams()
  const application = params.get('application') ?? ''
  const interview = params.get('interview') ?? ''
  const valid = (!application || z.uuid().safeParse(application).success) && (!interview || Boolean(application) && z.uuid().safeParse(interview).success)
  const form = useForm<z.infer<typeof questionFormSchema>>({
    resolver: zodResolver(questionFormSchema),
    defaultValues: { question: '', original_answer: '', source: '', application_id: application, interview_id: interview },
  })
  const save = useCreateRecord<QuestionInput>(user.id, (input, key) => learningApi.createQuestion(user.id, input, key),
    (id) => { void navigate(`/learning/questions/${id}`, { replace: true }) })
  return <main className="page narrow-page learning-detail">
    <Link className="back-link" to="/learning?section=questions">← 返回问题记录</Link>
    <div className="page-heading"><div><span className="section-label">如实记录，是复盘的开始</span><h1>记录问题</h1></div></div>
    <p className="muted">题目、当时的回答与来源会作为原记录保留。之后追加“我的修订”，不会覆盖原文，也不会自动生成学习任务。</p>
    {!valid ? <ErrorNotice error={new Error('来源链接无效，请从对应投递或轮次重新进入。')} /> : <form className="panel form-stack" noValidate onSubmit={form.handleSubmit((values) => {
      save.submit({ ...values, application_id: values.application_id || null, interview_id: values.interview_id || null, source: values.source || null })
    })}>
      <fieldset className="form-stack" disabled={save.busy}>
        <label>问题原文<textarea {...form.register('question')} rows={3} maxLength={2000} />
          <FieldError message={form.formState.errors.question?.message} /></label>
        <label>当时的回答（选填）<textarea {...form.register('original_answer')} rows={7} maxLength={20000} placeholder="保留当时的思路，包括不确定或答错的地方" />
          <span className="field-hint">保留原文与换行。留空表示未记录，不代表没有回答或已经掌握。</span>
          <FieldError message={form.formState.errors.original_answer?.message} /></label>
        <label>来源说明（选填）<textarea {...form.register('source')} rows={2} maxLength={2000} placeholder="例如：技术一面、课程章节或手动练习" />
          <FieldError message={form.formState.errors.source?.message} /></label>
        <CalendarLinks owner={user.id} applicationId={form.watch('application_id')} interviewId={form.watch('interview_id')}
          allowInterview includeEndedRounds onApplication={(value) => { form.setValue('application_id', value); form.setValue('interview_id', '') }}
          onInterview={(value) => form.setValue('interview_id', value)} />
        <button className="button" type="submit">{save.busy ? '正在保存…' : '保存原记录'}</button>
      </fieldset>
      <ErrorNotice error={save.error} />
    </form>}
  </main>
}

export function QuestionDetailPage() {
  const user = useOutletContext<User>()
  const { id = '' } = useParams()
  const valid = z.uuid().safeParse(id).success
  const [adding, setAdding] = useState(false)
  const [saved, setSaved] = useState(false)
  const question = useQuery({
    queryKey: ['learning-question', user.id, id], enabled: () => isCurrentUser(user.id) && valid,
    queryFn: ({ signal }) => learningApi.question(user.id, id, signal),
  })
  const answers = useInfiniteQuery({
    queryKey: ['learning-answers', user.id, id], enabled: () => isCurrentUser(user.id) && Boolean(question.data),
    initialPageParam: undefined as number | undefined,
    queryFn: ({ pageParam, signal }) => learningApi.answers(user.id, id, pageParam, signal),
    getNextPageParam: (last) => last.next_before ?? undefined,
  })
  const record = question.data
  return <main className="page narrow-page learning-detail">
    <Link className="back-link" to="/learning?section=questions">← 返回问题记录</Link>
    {!valid && <ErrorNotice error={new Error('问题编号无效，请从问题记录重新打开。')} />}
    {valid && question.isPending && <Loading text="正在读取问题…" />}
    <ErrorNotice error={question.error} onRetry={() => { void question.refetch() }} />
    {record && !question.isError && <>
      <div className="page-heading"><div><span className="section-label">原记录与修订，清楚分开</span><h1>问题复盘</h1></div>
        <Link className="button button--plain" to={`/learning/tasks/new?question=${id}`}>从这个问题创建任务</Link></div>
      <article className="panel question-original">
        <span className="record-label">原记录 · 只读保留</span><h2 className="preserve-lines">{record.question}</h2>
        <p className="muted">{recordedAt(record.created_at, user.time_zone)} · {user.time_zone}</p>
        <h3>当时的回答</h3><div className="preserve-lines answer-content">{record.original_answer !== '' ? record.original_answer : '未记录原回答'}</div>
        <h3>来源说明</h3><p className="preserve-lines">{record.source || '未填写来源'}</p>
        {record.application_id && <Link className="back-link" to={`/applications/${record.application_id}`}>查看来源投递{record.interview_id ? '与轮次' : ''}</Link>}
      </article>
      <div className="section-heading"><div><span className="section-label">由你填写，不是模型建议</span><h2>我的修订答案</h2></div>
        {!adding && <button className="button button--small" onClick={() => { setAdding(true); setSaved(false) }}>＋ 追加修订</button>}</div>
      {saved && <p className="success-notice" role="status">修订已追加，原回答与旧版本均已保留。</p>}
      {adding && <AnswerForm key={id} owner={user.id} question={record} onClose={() => setAdding(false)} onSaved={() => { setAdding(false); setSaved(true) }} />}
      {answers.isFetching && <Loading text="正在读取修订历史…" />}
      <ErrorNotice error={answers.error} onRetry={() => { void answers.refetch() }} />
      {!answers.isError && answers.data && <div className="answer-history">
        {answers.data.pages.flatMap((page) => page.items).map((answer) => <article className="panel" key={answer.id}>
          <div className="section-heading"><h3>我的修订 v{answer.revision}</h3><time dateTime={answer.created_at}>{recordedAt(answer.created_at, user.time_zone)}</time></div>
          <div className="preserve-lines answer-content">{answer.answer}</div>
          {answer.notes && <p className="preserve-lines muted">修订说明：{answer.notes}</p>}
        </article>)}
        {!answers.data.pages[0].items.length && <div className="empty-panel">尚无修订答案。想清楚后再追加一版，原回答会一直保留。</div>}
      </div>}
      {answers.hasNextPage && <button className="button button--plain load-more" disabled={answers.isFetchingNextPage} onClick={() => { void answers.fetchNextPage() }}>加载更早修订</button>}
      <p><Link className="back-link" to={`/learning?question=${id}&status=`}>查看这个问题的全部学习任务</Link></p>
    </>}
  </main>
}

function AnswerForm({ owner, question, onSaved, onClose }: { owner: string; question: Question; onSaved: () => void; onClose: () => void }) {
  const [basis, setBasis] = useState(question.version)
  const form = useForm<z.infer<typeof answerFormSchema>>({ resolver: zodResolver(answerFormSchema), defaultValues: { answer: '', notes: '' } })
  const save = useCreateRecord<AnswerInput>(owner, (input, key) => learningApi.addAnswer(owner, question.id, input, key), onSaved)
  const reload = useMutation({
    mutationKey: ['reload-question', owner], mutationFn: () => learningApi.question(owner, question.id),
    onSuccess: (current) => { if (isCurrentUser(owner)) { setBasis(current.version); form.reset(); save.resetAfterConflict() } },
  })
  return <form className="panel form-stack" noValidate onSubmit={form.handleSubmit((values) => save.submit({ ...values, notes: values.notes || null, version: basis }))}>
    <p className="muted">基于 v{basis} 追加；不会修改任何原记录或已保存修订。</p>
    <fieldset className="form-stack" disabled={save.busy || reload.isPending}>
      <label>我的修订答案<textarea {...form.register('answer')} rows={7} maxLength={20000} autoFocus />
        <FieldError message={form.formState.errors.answer?.message} /></label>
      <label>修订说明（选填）<textarea {...form.register('notes')} rows={2} maxLength={2000} />
        <FieldError message={form.formState.errors.notes?.message} /></label>
      <div className="form-actions"><button className="button" type="submit">{save.busy ? '正在保存…' : '保存为新修订'}</button>
        <button className="text-button" type="button" onClick={onClose}>取消编辑</button></div>
    </fieldset>
    <ErrorNotice error={reload.error ?? save.error} />
    {save.error instanceof ApiError && save.error.code === 'VERSION_CONFLICT' && <button className="text-button" type="button"
      disabled={reload.isPending || save.busy} onClick={() => reload.mutate()}>放弃此草稿，载入最新版本</button>}
  </form>
}
