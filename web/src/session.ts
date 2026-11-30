import { useEffect, useSyncExternalStore } from 'react'
import { MutationCache, QueryCache, QueryClient, useQuery } from '@tanstack/react-query'
import { api, ApiError, resetSessionRequests } from './api/client'
import type { User } from './api/client'

const sessionKey = ['session'] as const
let sessionNotice: string | null = null
const noticeListeners = new Set<() => void>()

function notice(message: string | null) {
  sessionNotice = message
  noticeListeners.forEach((listener) => listener())
}

export function useSessionNotice() {
  return useSyncExternalStore((listener) => {
    noticeListeners.add(listener)
    return () => { noticeListeners.delete(listener) }
  }, () => sessionNotice)
}

function handleUnauthorized(error: Error, owner: unknown) {
  if (error instanceof ApiError && error.status === 401 && isCurrentUser(owner)) {
    setSession(null, error.code === 'SESSION_CHANGED'
      ? '此浏览器已切换账号，旧页面已关闭。请确认账号后重新登录。'
      : '会话已到期，请重新登录后继续。本次操作没有自动重试。')
  }
}

export const queryClient = new QueryClient({
  queryCache: new QueryCache({
    onError: (error, query) => handleUnauthorized(error, query.queryKey[1]),
  }),
  mutationCache: new MutationCache({
    onError: (error, _variables, _context, mutation) => handleUnauthorized(error, mutation.options.mutationKey?.[1]),
  }),
  defaultOptions: {
    queries: { retry: false, staleTime: 15_000 },
    mutations: { retry: false },
  },
})

export function isCurrentUser(id: unknown): boolean {
  return typeof id === 'string' && queryClient.getQueryData<User | null>(sessionKey)?.id === id
}

export function setSession(user: User | null, message: string | null = null) {
  notice(message)
  resetSessionRequests()
  void queryClient.cancelQueries({ queryKey: sessionKey, exact: true })
  queryClient.setQueryData(sessionKey, user)
  void queryClient.cancelQueries({ predicate: (query) => query.queryKey[0] !== 'session' })
  queryClient.removeQueries({ predicate: (query) => query.queryKey[0] !== 'session' })
  queryClient.getMutationCache().clear()
}

export function useSession() {
  const session = useQuery({
    queryKey: sessionKey,
    queryFn: async ({ signal }) => {
      const user = await api.me(signal)
      const previous = queryClient.getQueryData<User | null>(sessionKey)
      if (previous !== undefined && previous?.id !== user?.id) {
        notice(user === null && previous ? '会话已到期，请重新登录后继续。' : null)
        resetSessionRequests()
        queryClient.setQueryData(sessionKey, user)
        void queryClient.cancelQueries({ predicate: (query) => query.queryKey[0] !== 'session' })
        queryClient.removeQueries({ predicate: (query) => query.queryKey[0] !== 'session' })
        queryClient.getMutationCache().clear()
      }
      return user
    },
    staleTime: 60_000,
  })
  const owner = session.data?.id
  const resolved = session.data !== undefined
  useEffect(() => {
    if (!resolved) return
    // Reclaim queries an outgoing observer may have rebuilt before its route unmounted.
    queryClient.removeQueries({ predicate: (query) => query.queryKey[0] !== 'session' && query.queryKey[1] !== owner })
  }, [owner, resolved])
  return session
}
