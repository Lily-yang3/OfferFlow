import { useQuery } from '@tanstack/react-query'
import { NavLink } from 'react-router'
import { notificationsApi } from '../../api/notifications'
import { isCurrentUser } from '../../session'

export function useUnread(owner: string) {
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
