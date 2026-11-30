import { useInfiniteQuery, useIsFetching, useQuery, useQueryClient } from '@tanstack/react-query'
import { Link, useOutletContext, useSearchParams } from 'react-router'
import { api, stages } from '../api/client'
import type { User } from '../api/client'
import { calendarApi, eventKinds } from '../api/calendar'
import { learningApi } from '../api/learning'
import { overviewApi } from '../api/overview'
import type { Overview } from '../api/overview'
import { ErrorNotice, Loading } from '../components/Feedback'
import { isCurrentUser } from '../session'
import { formatRange, localDate } from './calendar/time'
import { recordedAt, TaskCard } from './learning/shared'

type Section = 'today' | 'upcoming' | 'followups' | 'tasks'
const sections: { id: Section; name: string; count: keyof Pick<Overview, 'today_events' | 'upcoming_interviews' | 'follow_ups' | 'open_tasks'> }[] = [
  { id: 'today', name: '今日安排', count: 'today_events' }, { id: 'upcoming', name: '近期面试 / 笔试', count: 'upcoming_interviews' },
  { id: 'followups', name: '到期跟进标记', count: 'follow_ups' }, { id: 'tasks', name: '未完成学习任务', count: 'open_tasks' },
]

function recordsQueryKey(owner: string, section: Section, data: Overview) {
  if (section === 'tasks') return ['learning-tasks', owner, 'OPEN', '', '', ''] as const
  if (section === 'followups') return ['applications', owner, '', '', data.date] as const
  return ['calendar-agenda', owner, section === 'today' ? data.today_start : data.generated_at,
    section === 'today' ? data.today_end : data.upcoming_end, section === 'upcoming'] as const
}

export function OverviewPage() {
  const queries = useQueryClient()
  const user = useOutletContext<User>()
  const [params] = useSearchParams()
  const section = sections.find((item) => item.id === (params.get('section') ?? 'today'))
  const overview = useQuery({
    queryKey: ['overview', user.id], enabled: () => isCurrentUser(user.id),
    queryFn: ({ signal }) => overviewApi.overview(user.id, signal), refetchInterval: 60_000,
  })
  const data = overview.data
  const recordsKey = data && section ? recordsQueryKey(user.id, section.id, data) : null
  const recordsFetching = useIsFetching({ queryKey: recordsKey ?? ['overview-records', user.id], exact: true })
  const refresh = () => {
    void overview.refetch()
    if (recordsKey) void queries.invalidateQueries({ queryKey: recordsKey, exact: true })
  }
  return <main className="page overview-page">
    <div className="page-heading"><div><span className="section-label">求职有序，成长有据</span><h1>我的总览</h1>
      <p className="muted">来自你的完整已保存记录，而不是看板当前加载的第一页。</p></div>
      <div className="form-actions"><Link className="button button--plain" to="/applications/new">＋ 新增投递</Link>
        <button className="button" disabled={overview.isFetching || recordsFetching > 0} onClick={refresh}>刷新总览</button></div></div>
    {overview.isFetching && <Loading text="正在更新总览…" />}
    <ErrorNotice error={overview.error} onRetry={refresh} />
    {data && !overview.isError && <>
      <section className="overview-intro"><div><span className="section-label">今天 · {data.date}</span>
        <h2>把注意力，留给下一步</h2><p>全部 {data.total_applications} 条投递 · {data.open_tasks} 项待继续的学习任务</p></div>
        <div className="overview-asof"><span>统计时区 {data.time_zone}</span><span>更新于 {recordedAt(data.generated_at, data.time_zone)}</span>
          <Link to="/calendar">{data.time_zone_confirmed ? '查看日历与时区设置' : '尚未确认时区 · 前往确认'}</Link></div>
      </section>
      <nav className="overview-stats" aria-label="总览数据与对应记录">
        {sections.map((item) => <Link key={item.id} to={`/overview?section=${item.id}`} aria-current={section?.id === item.id ? 'page' : undefined}
          aria-label={`${item.name} ${data[item.count]} 条，查看记录`}><span>{item.name}</span><strong>{data[item.count]}</strong><small>查看对应记录 →</small></Link>)}
      </nav>
      <section className="panel stage-summary" aria-labelledby="stage-summary-heading">
        <div className="section-heading"><h2 id="stage-summary-heading">当前投递阶段</h2><Link className="back-link" to="/applications">全部投递 {data.total_applications} 条 →</Link></div>
        <div className="stage-counts">{data.stages.map((row) => <Link key={row.stage} to={`/applications?stage=${row.stage}`}
          aria-label={`${stages.find((stage) => stage.value === row.stage)?.label} ${row.count} 条投递，查看记录`}>
          <span>{stages.find((stage) => stage.value === row.stage)?.label}</span><strong>{row.count}</strong></Link>)}</div>
        <p className="field-hint">这是当前阶段分布，不是历史转化率，也不预测录用概率。</p>
      </section>
      {!section ? <ErrorNotice error={new Error('总览分组无效，请选择上方数据卡片。')} /> :
        <section className="overview-records" aria-labelledby="overview-records-heading">
          <h2 id="overview-records-heading">{section.name}</h2>
          {section.id === 'today' && <p className="muted">{data.date} · {data.time_zone} · 包含与今天重叠的有效日程，跨日只计一次；也包含今天已发生的日程。</p>}
          {section.id === 'upcoming' && <p className="muted">从本次更新时间起，至 {localDate(data.upcoming_end, data.time_zone)} 00:00 前的有效面试 / 笔试，含进行中的安排；未预约轮次不计入。</p>}
          {section.id === 'followups' && <p className="muted">跟进日期不晚于 {data.date} 的全部投递，包含所有阶段。仅是日期标记，不自动推断已联系或自动提醒。</p>}
          {section.id === 'tasks' && <p className="muted">仅“待开始”和“进行中”任务。不包含已完成或取消的任务；完成不代表掌握。</p>}
          <OverviewRecords key={section.id} owner={user.id} section={section.id} data={data} />
        </section>}
    </>}
  </main>
}

function OverviewRecords({ owner, section, data }: { owner: string; section: Section; data: Overview }) {
  const eventsSection = section === 'today' || section === 'upcoming'
  const from = section === 'upcoming' ? data.generated_at : data.today_start
  const to = section === 'upcoming' ? data.upcoming_end : data.today_end
  const events = useInfiniteQuery({
    queryKey: recordsQueryKey(owner, section === 'upcoming' ? 'upcoming' : 'today', data), initialPageParam: '',
    enabled: () => isCurrentUser(owner) && eventsSection,
    queryFn: ({ pageParam, signal }) => calendarApi.agenda(owner, from, to, section === 'upcoming', pageParam, signal),
    getNextPageParam: (last) => last.next_cursor ?? undefined,
  })
  const applications = useInfiniteQuery({
    queryKey: recordsQueryKey(owner, 'followups', data), initialPageParam: '',
    enabled: () => isCurrentUser(owner) && section === 'followups',
    queryFn: ({ pageParam, signal }) => api.applications(owner, '', '', pageParam, signal, data.date),
    getNextPageParam: (last) => last.next_cursor ?? undefined,
  })
  const tasks = useInfiniteQuery({
    queryKey: recordsQueryKey(owner, 'tasks', data), initialPageParam: '',
    enabled: () => isCurrentUser(owner) && section === 'tasks',
    queryFn: ({ pageParam, signal }) => learningApi.tasks(owner, 'OPEN', '', '', '', pageParam, signal),
    getNextPageParam: (last) => last.next_cursor ?? undefined,
  })
  const result = eventsSection ? events : section === 'followups' ? applications : tasks
  const loaded = result.data?.pages.reduce((sum, page) => sum + page.items.length, 0) ?? 0
  return <>
    {result.isFetching && <Loading text="正在读取对应记录…" />}
    <ErrorNotice error={result.error} onRetry={() => { void result.refetch() }} />
    {!result.isPending && !result.isError && <>
      <p className="field-hint">当前已加载 {loaded} 条。列表按当前已保存数据读取；期间有修改时，请刷新总览重新核对数字。</p>
      <div className="learning-list">
        {eventsSection && events.data?.pages.flatMap((page) => page.items).map((event) => <article className="learning-card" key={event.id}>
          <span className="record-label">{eventKinds.find((item) => item.value === event.kind)?.label}</span>
          <h3><Link to={`/calendar?event=${event.id}`}>{event.title}</Link></h3><p>{formatRange(event.starts_at, event.ends_at, data.time_zone)}</p>
          {event.application_id && <Link className="back-link" to={`/applications/${event.application_id}`}>查看关联投递</Link>}
        </article>)}
        {section === 'followups' && applications.data?.pages.flatMap((page) => page.items).map((application) => <article className="learning-card" key={application.id}>
          <h3><Link to={`/applications/${application.id}`}>{application.company_name} · {application.job_title}</Link></h3>
          <p>跟进 {application.follow_up_date} · {stages.find((item) => item.value === application.stage)?.label}</p>
        </article>)}
        {section === 'tasks' && tasks.data?.pages.flatMap((page) => page.items).map((task) => <TaskCard key={task.id} task={task} zone={data.time_zone} />)}
      </div>
      {!loaded && <div className="empty-panel">这个分组暂无记录。</div>}
    </>}
    {result.hasNextPage && <button className="button button--plain load-more" disabled={result.isFetchingNextPage}
      onClick={() => { void result.fetchNextPage() }}>加载更多对应记录</button>}
  </>
}
