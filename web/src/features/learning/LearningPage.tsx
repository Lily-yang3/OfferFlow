import { useState } from 'react'
import { useInfiniteQuery } from '@tanstack/react-query'
import { Link, useOutletContext, useSearchParams } from 'react-router'
import { z } from 'zod'
import type { User } from '../../api/client'
import { learningApi, taskFilterSchema, taskStatuses } from '../../api/learning'
import type { TaskFilter } from '../../api/learning'
import { ErrorNotice, Loading } from '../../components/Feedback'
import { isCurrentUser } from '../../session'
import { QuestionCard, TaskCard } from './shared'

export function LearningPage() {
  const user = useOutletContext<User>()
  const [params, setParams] = useSearchParams()
  const section = params.get('section') ?? 'tasks'
  const application = params.get('application') ?? ''
  const question = params.get('question') ?? ''
  const filter = taskFilterSchema.safeParse(params.get('status') ?? 'OPEN')
  const valid = ['tasks', 'questions'].includes(section) && filter.success &&
    (!application || z.uuid().safeParse(application).success) && (!question || z.uuid().safeParse(question).success)
  const [search, setSearch] = useState('')
  const [query, setQuery] = useState('')
  const status: TaskFilter = filter.success ? filter.data : 'OPEN'
  const tasks = useInfiniteQuery({
    queryKey: ['learning-tasks', user.id, status, query, application, question],
    enabled: () => isCurrentUser(user.id) && valid && section === 'tasks',
    initialPageParam: '', queryFn: ({ pageParam, signal }) => learningApi.tasks(user.id, status, query, application, question, pageParam, signal),
    getNextPageParam: (last) => last.next_cursor ?? undefined,
  })
  const questions = useInfiniteQuery({
    queryKey: ['learning-questions', user.id, query, application],
    enabled: () => isCurrentUser(user.id) && valid && section === 'questions',
    initialPageParam: '', queryFn: ({ pageParam, signal }) => learningApi.questions(user.id, query, application, pageParam, signal),
    getNextPageParam: (last) => last.next_cursor ?? undefined,
  })
  const active = section === 'tasks' ? tasks : questions
  const loaded = active.data?.pages.reduce((sum, page) => sum + page.items.length, 0) ?? 0
  return <main className="page learning-page">
    <div className="page-heading"><div><span className="section-label">留下原记录，看得见每一次练习</span><h1>问题与学习</h1>
      <p className="muted">原回答、我的修订和实际完成记录分开保存。这里不生成 AI 建议，也不推断掌握程度。</p></div>
      <div className="form-actions"><Link className="button button--plain" to="/learning/questions/new">＋ 记录问题</Link>
        <Link className="button" to="/learning/tasks/new">＋ 新建任务</Link></div>
    </div>
    <nav className="learning-tabs" aria-label="学习记录类型">
      <Link aria-current={section === 'tasks' ? 'page' : undefined} to="/learning">学习任务</Link>
      <Link aria-current={section === 'questions' ? 'page' : undefined} to="/learning?section=questions">问题记录</Link>
    </nav>
    <form className="board-toolbar" onSubmit={(event) => { event.preventDefault(); setQuery(search.trim()) }}>
      <label className="search-field"><span className="sr-only">搜索学习记录</span><input value={search} maxLength={100}
        placeholder={section === 'tasks' ? '搜索任务名称或说明…' : '搜索问题或来源…'} onChange={(event) => setSearch(event.target.value)} /></label>
      <button className="button button--plain" type="submit">搜索</button>
      {section === 'tasks' && <label><span className="sr-only">筛选任务状态</span><select value={status} onChange={(event) => {
        const next = new URLSearchParams(params); next.set('status', event.target.value); setParams(next)
      }}><option value="OPEN">未完成任务</option><option value="">所有状态</option>
        {taskStatuses.map((item) => <option key={item.value} value={item.value}>{item.label}</option>)}
      </select></label>}
      <button className="text-button" type="button" disabled={!valid || active.isFetching} onClick={() => { void active.refetch() }}>刷新记录</button>
    </form>
    {(application || question) && <p className="copy-hint">当前仅查看关联{question ? '问题' : '投递'}的记录。<Link to="/learning">清除关联筛选</Link></p>}
    {!valid && <ErrorNotice error={new Error('学习记录链接中的筛选条件无效，请清除筛选后重试。')} />}
    {valid && <>
      {active.isFetching && <Loading text="正在读取学习记录…" />}
      <ErrorNotice error={active.error} onRetry={() => { void active.refetch() }} />
      {!active.isError && !active.isPending && <>
        <p className="muted">当前已加载 {loaded} 条 · 仅包含你的记录</p>
        <div className="learning-list">{section === 'tasks'
          ? tasks.data?.pages.flatMap((page) => page.items).map((task) => <TaskCard key={task.id} task={task} zone={user.time_zone} />)
          : questions.data?.pages.flatMap((page) => page.items).map((item) => <QuestionCard key={item.id} question={item} />)}</div>
        {!loaded && <div className="empty-panel">{query || application || question ? '没有符合条件的记录，试试调整筛选。'
          : section === 'tasks' ? '这里还没有符合状态的任务。可以新建任务，也可以从问题记录创建一次练习。' : '还没有问题记录。先保存一道想继续思考的问题吧。'}</div>}
      </>}
      {active.hasNextPage && <button className="button button--plain load-more" disabled={active.isFetchingNextPage} onClick={() => { void active.fetchNextPage() }}>加载更多记录</button>}
    </>}
  </main>
}
