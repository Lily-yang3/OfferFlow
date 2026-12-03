import { useState } from 'react'
import { useInfiniteQuery, useMutation, useQueryClient } from '@tanstack/react-query'
import type { InfiniteData } from '@tanstack/react-query'
import { Link, useOutletContext, useSearchParams } from 'react-router'
import { api, stages, stageSchema } from '../api/client'
import type { Application, ApplicationPage, Stage, User } from '../api/client'
import { isCurrentUser } from '../session'
import { ErrorNotice, Loading } from '../components/Feedback'

export function ApplicationBoard() {
  const user = useOutletContext<User>()
  const cache = useQueryClient()
  const [params, setParams] = useSearchParams()
  const [search, setSearch] = useState('')
  const [query, setQuery] = useState('')
  const requestedStage = params.get('stage') ?? ''
  const parsedStage = stageSchema.safeParse(requestedStage)
  const validFilter = !requestedStage || parsedStage.success
  const filter: { q: string; stage: Stage | '' } = { q: query, stage: parsedStage.success ? parsedStage.data : '' }
  const [moveError, setMoveError] = useState<Error | null>(null)
  const [announcement, setAnnouncement] = useState('')
  const key = ['applications', user.id, filter.q, filter.stage] as const
  const applications = useInfiniteQuery({
    queryKey: key,
    enabled: () => isCurrentUser(user.id) && validFilter,
    initialPageParam: '',
    queryFn: ({ pageParam, signal }) => api.applications(user.id, filter.q, filter.stage, pageParam, signal),
    getNextPageParam: (last) => last.next_cursor ?? undefined,
  })
  const items = applications.data?.pages.flatMap((page) => page.items) ?? []
  const move = useMutation({
    mutationKey: ['change-stage', user.id],
    mutationFn: ({ application, stage }: { application: Application; stage: Stage }) =>
      api.changeStage(user.id, application.id, { stage, version: application.version }),
    onMutate: async ({ application, stage }) => {
      setMoveError(null)
      setAnnouncement('')
      await cache.cancelQueries({ queryKey: key })
      if (!isCurrentUser(user.id)) throw new DOMException('Session changed', 'AbortError')
      const previous = cache.getQueryData<InfiniteData<ApplicationPage, string>>(key)
      cache.setQueryData<InfiniteData<ApplicationPage, string>>(key, (current) => current && ({
        ...current,
        pages: current.pages.map((page) => ({
          ...page, items: page.items.map((item) => item.id === application.id ? { ...item, stage } : item),
        })),
      }))
      return { previous, key }
    },
    onError: (error, _variables, context) => {
      if (!isCurrentUser(user.id)) return
      if (context?.previous) cache.setQueryData(context.key, context.previous)
      setMoveError(error)
    },
    onSuccess: async (updated) => {
      if (!isCurrentUser(user.id)) return
      const detailKey = ['application', user.id, updated.id]
      await cache.cancelQueries({ queryKey: detailKey, exact: true })
      if (!isCurrentUser(user.id)) return
      cache.setQueryData(detailKey, updated)
      setAnnouncement('投递阶段已保存。')
    },
    onSettled: async (_data, _error, { application }) => {
      if (!isCurrentUser(user.id)) return
      await Promise.all([
        cache.invalidateQueries({ queryKey: ['applications', user.id] }),
        cache.invalidateQueries({ queryKey: ['application', user.id, application.id], exact: true }),
        cache.invalidateQueries({ queryKey: ['history', user.id, application.id], exact: true }),
        cache.invalidateQueries({ queryKey: ['overview', user.id] }),
      ])
    },
  })

  function changeStage(application: Application, stage: Stage) {
    if (stage !== application.stage && !move.isPending) move.mutate({ application, stage })
  }

  function drop(id: string, stage: Stage) {
    const application = items.find((item) => item.id === id)
    if (!application) {
      setMoveError(new Error('请拖动当前已加载列表中的投递卡片。'))
      return
    }
    changeStage(application, stage)
  }

  return (
    <main className="page">
      <div className="page-heading">
        <div><span className="section-label">从收藏岗位，到确认下一步</span><h1>我的投递</h1><p className="muted">当前已加载 {items.length} 条 · 仅包含你的记录</p></div>
        <Link className="button" to="/applications/new">＋ 新增投递</Link>
      </div>
      <form className="board-toolbar" onSubmit={(event) => {
        event.preventDefault()
        setQuery(search.trim())
      }}>
        <label className="search-field"><span className="sr-only">搜索公司或岗位</span>
          <input value={search} onChange={(event) => setSearch(event.currentTarget.value)} maxLength={100} placeholder="搜索公司或岗位…" />
        </label>
        <button className="button button--plain" type="submit">搜索</button>
        <label><span className="sr-only">筛选投递阶段</span>
          <select value={filter.stage} onChange={(event) => {
            const value = event.currentTarget.value
            if (value === '') setParams({})
            else {
              const stage = stageSchema.safeParse(value)
              if (stage.success) setParams({ stage: stage.data })
              else setMoveError(new Error('请选择有效的投递阶段。'))
            }
          }}>
            <option value="">所有阶段</option>
            {stages.map((stage) => <option key={stage.value} value={stage.value}>{stage.label}</option>)}
          </select>
        </label>
        <button className="text-button" type="button" disabled={applications.isFetching} onClick={() => { void applications.refetch() }}>刷新</button>
      </form>
      <p className="board-hint">拖动卡片左上角的手柄切换阶段，也可使用卡片内的选择器。窄屏可横向滚动看板。</p>
      {!validFilter && <ErrorNotice error={new Error('投递阶段筛选无效，请选择有效阶段或清除筛选。')} />}
      <ErrorNotice error={applications.error} onRetry={() => { void applications.refetch() }} />
      <ErrorNotice error={moveError} />
      <p className="sr-only" role="status">{announcement}</p>
      {!validFilter ? null : applications.isPending ? <Loading /> : applications.isError && !applications.data ? null : (
        <div className="board" aria-label="投递阶段看板">
          {stages.map((stage) => {
            const cards = items.filter((item) => item.stage === stage.value)
            return (
              <section key={stage.value} className={`board-column board-column--${stage.value.toLowerCase()}`}
                aria-label={stage.label} onDragOver={(event) => event.preventDefault()}
                onDrop={(event) => { event.preventDefault(); drop(event.dataTransfer.getData('application/x-offerflow-id'), stage.value) }}>
                <h2><span className="column-dot" />{stage.label}<span className="column-count">{cards.length}</span></h2>
                <div className="card-list">
                  {cards.map((application) => (
                    <article className="application-card" key={application.id}>
                      <span className="drag-handle" draggable={!move.isPending} aria-hidden="true" title="拖动以改变阶段"
                        onDragStart={(event) => {
                          event.dataTransfer.setData('application/x-offerflow-id', application.id)
                          event.dataTransfer.effectAllowed = 'move'
                        }}>⠿ <span>移动</span></span>
                      <Link className="card-link" to={`/applications/${application.id}`} draggable={false}>
                        <h3>{application.company_name}</h3><p>{application.job_title}</p>
                      </Link>
                      <p className="card-meta">{application.source || '未填写来源'} · 资料 v{application.material_revision}</p>
                      {application.follow_up_date && <p className="follow-up-date">跟进 {application.follow_up_date}</p>}
                      <label className="card-stage"><span className="sr-only">{application.company_name}的阶段</span>
                        <select value={application.stage} disabled={move.isPending} onChange={(event) => {
                          const next = stageSchema.safeParse(event.currentTarget.value)
                          if (next.success) changeStage(application, next.data)
                          else setMoveError(new Error('请选择有效的投递阶段。'))
                        }}>
                          {stages.map((option) => <option key={option.value} value={option.value}>{option.label}</option>)}
                        </select>
                      </label>
                    </article>
                  ))}
                  {!cards.length && <p className="column-empty">暂无{stage.label}的投递</p>}
                </div>
              </section>
            )
          })}
        </div>
      )}
      {!applications.isPending && !applications.isError && !items.length && (
        <p className="empty-note">{filter.q || filter.stage ? '没有符合条件的投递，试试调整筛选条件。' : '看板还是空的，先添加一个心仪岗位吧。'}</p>
      )}
      {applications.hasNextPage && <button className="button button--plain load-more" disabled={applications.isFetchingNextPage}
        onClick={() => { void applications.fetchNextPage() }}>加载更多投递</button>}
      <aside className="scope-note"><strong>下一步也有记录</strong><p>可在“我的总览”核对完整数据，在“问题与学习”复盘和安排准备时间。面试轮次可设置站内提醒、上传原件并体验明确标记的模拟解析与复盘；计划须独立审核确认，不调用真实识别或外部模型。</p></aside>
    </main>
  )
}
