import { Fragment, useEffect, useRef } from 'react'
import type { ReactNode } from 'react'
import { notifyManager, useQueries, useQueryClient } from '@tanstack/react-query'
import type { QueryClient } from '@tanstack/react-query'
import { deletionDomains } from './api/assets'
import { isCurrentUser } from './session'

export type PrivateDataDomain = typeof deletionDomains[number] | 'originals'
const privateDomains: readonly PrivateDataDomain[] = [...deletionDomains, 'originals']
const queryPrefixes: Record<PrivateDataDomain, readonly string[]> = {
  plans: ['plans'],
  learning_tasks: ['learning-tasks', 'learning-task', 'learning-completions', 'overview'],
  calendar: ['calendar', 'calendar-event', 'calendar-settings', 'calendar-agenda', 'overview'],
  reminders: ['reminder-settings'],
  notifications: ['notifications', 'notification-count'],
  originals: ['asset-original'],
}
const mutationPrefixes: Record<PrivateDataDomain, readonly string[]> = {
  plans: ['plans'],
  learning_tasks: ['create-learning-task', 'edit-learning-task', 'reload-learning-task', 'learning-task-status', 'reload-task-status'],
  calendar: ['save-calendar', 'cancel-calendar', 'reload-calendar', 'save-calendar-settings', 'reload-calendar-settings'],
  reminders: ['save-reminders', 'retry-reminder'],
  notifications: ['read-notification'],
  originals: [],
}
const scopeKey = (owner: string, domain: PrivateDataDomain) => ['private-data-scope', owner, domain] as const

function useGeneration(owner: string, domains: readonly PrivateDataDomain[]) {
  return useQueries({ queries: domains.map(domain => ({
    queryKey: scopeKey(owner, domain), queryFn: () => crypto.randomUUID(),
    initialData: () => crypto.randomUUID(), staleTime: Infinity,
  })) }).map(query => query.data).join(':')
}

export function PrivateDataBoundary({ owner, domains, children }: {
  owner: string; domains: readonly PrivateDataDomain[]; children: ReactNode
}) {
  const generation = useGeneration(owner, domains)
  return <Fragment key={generation}>{children}</Fragment>
}

export function usePrivateDataGuard(owner: string, domains: readonly PrivateDataDomain[]) {
  const cache = useQueryClient()
  const generation = useGeneration(owner, domains)
  const captured = useRef(generation)
  const mounted = useRef(true)
  useEffect(() => {
    mounted.current = true
    return () => { mounted.current = false }
  }, [])
  const active = () => mounted.current && isCurrentUser(owner)
    && captured.current === domains.map(domain => cache.getQueryData(scopeKey(owner, domain))).join(':')
  const requireCurrent = () => {
    if (!active()) throw new DOMException('Private data scope was retired.', 'AbortError')
  }
  return {
    active,
    async run<T>(request: () => Promise<T>): Promise<T> {
      requireCurrent()
      const value = await request()
      requireCurrent()
      return value
    },
  }
}

export function discardDerivedData(cache: QueryClient, owner: string) {
  if (!isCurrentUser(owner)) return Promise.resolve()
  const queries = new Set(privateDomains.flatMap(domain => queryPrefixes[domain]))
  const mutations = new Set(privateDomains.flatMap(domain => mutationPrefixes[domain]))
  const filter = { predicate: (query: { queryKey: readonly unknown[] }) =>
    query.queryKey[1] === owner && typeof query.queryKey[0] === 'string' && queries.has(query.queryKey[0]) }
  return notifyManager.batch(() => {
    // Retire callbacks synchronously, before cancellation promises or fresh reads can settle.
    for (const domain of privateDomains) cache.setQueryData(scopeKey(owner, domain), crypto.randomUUID())
    const cancelled = cache.cancelQueries(filter)
    cache.removeQueries({ queryKey: ['plans', owner] })
    void cache.resetQueries({ ...filter, type: 'active' })
    cache.removeQueries({ ...filter, type: 'inactive' })
    for (const mutation of cache.getMutationCache().getAll()) {
      const key = mutation.options.mutationKey
      if (key?.[1] === owner && typeof key[0] === 'string' && mutations.has(key[0])) {
        cache.getMutationCache().remove(mutation)
      }
    }
    return cancelled
  })
}
