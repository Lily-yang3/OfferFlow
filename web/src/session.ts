import { useEffect } from 'react'
import { MutationCache, QueryCache, QueryClient, useQuery } from '@tanstack/react-query'
import { api, ApiError, resetSessionRequests } from './api/client'
import type { User } from './api/client'

const sessionKey = ['session'] as const

function handleUnauthorized(error: Error, owner: unknown) {
  if (error instanceof ApiError && error.status === 401 && isCurrentUser(owner)) setSession(null)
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

export function setSession(user: User | null) {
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
