import { useState } from 'react'
import { useInfiniteQuery, useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import { Link, NavLink, useOutletContext } from 'react-router'
import type { User } from '../../api/client'
import { notificationsApi } from '../../api/notifications'
import type { NotificationItem } from '../../api/notifications'
import { ErrorNotice, Loading } from '../../components/Feedback'
import { isCurrentUser } from '../../session'

function useUnread(owner: string) {
  return useQuery({
    queryKey: ['notification-count', owner], enabled: () => isCurrentUser(owner),
    queryFn: ({ signal }) => notificationsApi.unread(owner, signal),
    refetchInterval: (query) => query.state.status === 'error' ? false : 30_000,
  })
}

export function NotificationNav({ owner }: { owner: string }) {
  const count = useUnread(owner)
  const label = count.isError ? '通知中心，未读数量暂不可用'
    : count.data ? `通知中心，${count.data.unread_count} 条未读` : '通知中心，正在读取未读数量'
  return <NavLink to="/notifications" aria-label={label} title={label}>通知中心
    <span className={`notification-count${count.isError ? ' notification-count--unknown' : ''}`} aria-hidden="true">
      {count.isError ? '?' : count.data ? (count.data.unread_count > 99 ? '99+' : count.data.unread_count) : '…'}
    </span></NavLink>
}

const contexts: Record<NotificationItem['context'], string> = {
  CURRENT: '按原计划', UPDATED: '安排已更新', CANCELLED: '安排已取消', COMPLETED: '轮次已完成', STARTED: '已到开始时间',
}
const time = (value: string, zone: string) => new Date(value).toLocaleString('zh-CN', { timeZone: zone })

export function NotificationCenter() {
  const user = useOutletContext<User>()
  const cache = useQueryClient()
  const count = useUnread(user.id)
  const [unreadOnly, setUnreadOnly] = useState(false)
  const [message, setMessage] = useState('')
  const records = useInfiniteQuery({
    queryKey: ['notifications', user.id, unreadOnly], enabled: () => isCurrentUser(user.id),
    initialPageParam: '', queryFn: ({ pageParam, signal }) => notificationsApi.list(user.id, unreadOnly, pageParam, signal),
    getNextPageParam: (last) => last.next_cursor ?? undefined,
    refetchInterval: (query) => query.state.status === 'error' ? false : 30_000,
  })
  const read = useMutation({
    mutationKey: ['read-notification', user.id],
    mutationFn: (id: string) => notificationsApi.read(user.id, id),
    onSuccess: () => {
      if (!isCurrentUser(user.id)) return
      setMessage('这条通知已标记为已读。')
    },
    onSettled: () => {
      if (!isCurrentUser(user.id)) return
      void cache.invalidateQueries({ queryKey: ['notifications', user.id] })
      void cache.invalidateQueries({ queryKey: ['notification-count', user.id] })
    },
  })
  const refresh = () => { void records.refetch(); void count.refetch() }
  const items = records.data?.pages.flatMap((page) => page.items) ?? []
  return <main className="page narrow-page notifications-page">
    <div className="page-heading"><div><span className="section-label">只属于你的面试提醒</span><h1>通知中心</h1>
      <p className="detail-job">{count.isError ? '未读数量暂不可用' : count.data ? `${count.data.unread_count} 条未读` : '正在读取未读数量…'}</p></div>
      <button className="button button--plain" disabled={records.isFetching || count.isFetching} onClick={refresh}>刷新通知</button></div>
    <div className="reminder-policy"><strong>站内生成，不等于已经读过</strong>
      <p>通知只保存在 OfferFlow，不会发送邮件、短信或系统推送。已生成的通知不会因关闭提醒被撤回；改期和取消会在这里标注，原计划仍保留。</p></div>
    <div className="notification-toolbar"><div className="notification-filters" role="group" aria-label="通知筛选">
      <button type="button" aria-pressed={!unreadOnly} onClick={() => { setUnreadOnly(false); setMessage('') }}>全部通知</button>
      <button type="button" aria-pressed={unreadOnly} onClick={() => { setUnreadOnly(true); setMessage('') }}>只看未读</button></div>
      <p className="muted">显示时区：{user.time_zone}{count.data && !count.isError ? ` · 数量核对于 ${time(count.data.checked_at, user.time_zone)}` : ''}</p>
    </div>
    <ErrorNotice error={count.error} onRetry={() => { void count.refetch() }} />
    <ErrorNotice error={records.error} onRetry={() => { void records.refetch() }} />
    <ErrorNotice error={read.error} />
    {message && <p className="success-notice" role="status">{message}</p>}
    {records.isPending && <Loading text="正在读取通知…" />}
    {!records.isPending && !records.isError && !items.length && <div className="empty-panel notification-empty">
      <h2>{unreadOnly ? '未读通知已处理完' : '还没有站内通知'}</h2>
      <p>{unreadOnly ? '已读记录仍可在“全部通知”中查看。' : '在投递详情的面试轮次中设置提前提醒。默认关闭，不会替你自动开启。'}</p>
      {!unreadOnly && <Link className="button button--plain" to="/applications">前往投递看板</Link>}
    </div>}
    {!records.isError && <div className="notification-list">{items.map((item) =>
      <article className={`panel notification-card${item.read_at ? '' : ' notification-card--unread'}`} key={item.id} aria-label={`${item.company_name} · ${item.round_name}`}>
        <div className="notification-card-heading"><div><span className="section-label">面试安排提醒 · 提前 {item.offset_minutes === 1440 ? '24 小时' : '1 小时'}</span>
          <h2>{item.company_name} · {item.round_name}</h2></div>
          <span className="notification-state">{item.read_at ? '已读' : '未读'}</span></div>
        <p className="notification-title">{item.event_title}</p>
        <div className="notification-plan"><span className="stage-pill">{contexts[item.context]}</span>
          <p>原计划开始：<time dateTime={item.starts_at}>{time(item.starts_at, user.time_zone)}</time></p>
          {(item.context === 'UPDATED' || item.context === 'CANCELLED') && <p>这不是当前有效的面试安排，请打开对应面试查看最新状态。</p>}
        </div>
        <p className="muted">原定提醒：{time(item.due_at, user.time_zone)} · 实际生成：{time(item.created_at, user.time_zone)}</p>
        {item.read_at && <p className="muted">首次标记已读：{time(item.read_at, user.time_zone)}</p>}
        <div className="form-actions"><Link className="button button--small button--plain"
          to={`/applications/${item.application_id}/interviews/${item.interview_id}/reminders`}>查看这轮面试</Link>
          {!item.read_at && <button className="button button--small" disabled={read.isPending}
            onClick={() => { setMessage(''); read.mutate(item.id) }}>标记已读</button>}</div>
      </article>)}</div>}
    {!records.isError && records.hasNextPage && <button className="button button--plain load-more" disabled={records.isFetchingNextPage}
      onClick={() => { void records.fetchNextPage() }}>加载更早的通知</button>}
  </main>
}
