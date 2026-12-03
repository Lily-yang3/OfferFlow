import { useEffect, useSyncExternalStore } from 'react'
import { MutationCache, QueryCache, QueryClient, useQuery } from '@tanstack/react-query'
import { api, ApiError, resetSessionRequests } from './api/client'
import type { User } from './api/client'

const sessionKey = ['session'] as const
export const privateSessionPrefix = 'offerflow:private:'
let sessionNotice: string | null = null
const noticeListeners = new Set<() => void>()

export function clearPrivateSessionState({ keepOwner, prefix = privateSessionPrefix }: { keepOwner?: string; prefix?: string } = {}) {
  try {
    const storage = window.sessionStorage
    for (let index = storage.length - 1; index >= 0; index--) {
      const key = storage.key(index)
      if (key?.startsWith(prefix) && !(keepOwner && key.startsWith(`${privateSessionPrefix}${keepOwner}:`))) storage.removeItem(key)
    }
    return null
  } catch (error) {
    if (!(error instanceof DOMException) || !['SecurityError', 'QuotaExceededError'].includes(error.name)) throw error
    return new Error('无法清除本页的私有操作恢复记录，请关闭此标签页。')
  }
}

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

export function handleUnauthorized(error: Error, owner: unknown) {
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
  const cleanupError = clearPrivateSessionState()
  notice([message, cleanupError?.message].filter(Boolean).join(' ') || null)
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
        const cleanupError = clearPrivateSessionState()
        notice([user === null && previous ? '会话已到期，请重新登录后继续。' : null, cleanupError?.message].filter(Boolean).join(' ') || null)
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
    const cleanupError = clearPrivateSessionState({ keepOwner: owner })
    if (cleanupError && !sessionNotice?.includes(cleanupError.message)) {
      notice([sessionNotice, cleanupError.message].filter(Boolean).join(' '))
    }
    // Reclaim queries an outgoing observer may have rebuilt before its route unmounted.
    queryClient.removeQueries({ predicate: (query) => query.queryKey[0] !== 'session' && query.queryKey[1] !== owner })
  }, [owner, resolved])
  return session
}
