import { useEffect, useRef, useState } from 'react'
import { useMutation, useQuery, useQueryClient } from '@tanstack/react-query'
import type { InfiniteData } from '@tanstack/react-query'
import { ApiError } from '../../api/client'
import { calendarApi } from '../../api/calendar'
import type { Plan, PlanPage } from '../../api/plans'
import { sameBinding } from '../../api/plans'
import { clearPrivateSessionState, isCurrentUser, privateSessionPrefix } from '../../session'

export type PlanScope = { owner: string; application: string; interview: string; analysis: string }
export const planKeys = {
  all: (owner: string) => ['plans', owner] as const,
  context: (scope: PlanScope) => ['plans', scope.owner, scope.application, scope.interview, scope.analysis] as const,
  scope: (scope: PlanScope) => [...planKeys.context(scope), 'scope'] as const,
  list: (scope: PlanScope) => [...planKeys.context(scope), 'list'] as const,
  plan: (scope: PlanScope, id: string) => [...planKeys.context(scope), 'plan', id] as const,
}
export const submissionStoragePrefix = (owner: string) => `${privateSessionPrefix}${owner}:plans:submissions:`
export const unreadablePlan = (error: unknown) => error instanceof ApiError
  && (error.status === 403 || error.status === 404 || error.code === 'PLAN_SOURCE_UNAVAILABLE')
export const uncertainPlan = (error: unknown) => error instanceof ApiError
  && (error.status === 0 || error.status >= 500 || error.code === 'INVALID_RESPONSE')

export function usePlanGuard(scope: PlanScope) {
  const cache = useQueryClient()
  const [rejection, setRejection] = useState<Error | null>(null)
  const blocked = useRef(false)
  const alive = useRef(true)
  const controller = useRef(new AbortController())
  const known = useRef(new Map<string, Plan>())
  const scopeHash = JSON.stringify(planKeys.scope(scope))
  const active = () => alive.current && !blocked.current && isCurrentUser(scope.owner)
  const revoke = (error = new Error('计划私有来源已被清除。已停止读取并隐藏正文，请返回投递页核对。')) => {
    if (!alive.current || blocked.current) return
    blocked.current = true
    controller.current.abort()
    known.current.clear()
    const cleanupError = clearPrivateSessionState({ prefix: submissionStoragePrefix(scope.owner) })
    setRejection(cleanupError ? new Error(`${error.message} ${cleanupError.message}`) : error)
    void cache.cancelQueries({ queryKey: planKeys.all(scope.owner) })
    cache.removeQueries({ queryKey: planKeys.all(scope.owner) })
    for (const mutation of cache.getMutationCache().getAll()) {
      if (mutation.options.mutationKey?.[0] === 'plans' && mutation.options.mutationKey[1] === scope.owner) {
        cache.getMutationCache().remove(mutation)
      }
    }
  }
  useEffect(() => {
    alive.current = true
    if (controller.current.signal.aborted && !blocked.current) controller.current = new AbortController()
    const unsubscribe = cache.getQueryCache().subscribe(event => {
      if (event.type === 'removed' && JSON.stringify(event.query.queryKey) === scopeHash) revoke()
    })
    return () => { alive.current = false; controller.current.abort(); unsubscribe() }
  }, [cache, scopeHash])
  useEffect(() => {
    if (rejection) cache.removeQueries({ queryKey: planKeys.all(scope.owner) })
  }, [cache, rejection, scope.owner])
  const problem = (value: Plan) => {
    if (value.state === 'SOURCE_UNAVAILABLE') return new ApiError(404, 'PLAN_SOURCE_UNAVAILABLE', '计划来源已不可读。')
    const previous = [known.current.get(value.id), cache.getQueryData<Plan>(planKeys.plan(scope, value.id)),
      ...(cache.getQueryData<InfiniteData<PlanPage>>(planKeys.list(scope))?.pages.flatMap(page => page.items) ?? [])]
      .filter((item): item is Plan => Boolean(item && item.id === value.id))
    if (previous.some(item => item.revision > value.revision
      || (item.revision === value.revision && (item.state !== value.state || !sameBinding(item.binding, value.binding)))
      || item.outdated_reasons.some(reason => reason !== 'CALENDAR_REVISION_CONFLICT' && !value.outdated_reasons.includes(reason)))) {
      return new ApiError(409, 'PLAN_SNAPSHOT_OUTDATED', '读取到了较旧或不一致的计划版本，未覆盖已知的新版本。请重新核对。')
    }
    return null
  }
  const observe = (value: Plan) => {
    if (!active()) throw new DOMException('Plan route is no longer current.', 'AbortError')
    const error = problem(value)
    if (error) throw error
    known.current.set(value.id, value)
    return value
  }
  return { active, revoke, rejection, observe, problem, signal: () => controller.current.signal }
}
export type PlanGuard = ReturnType<typeof usePlanGuard>

export function usePlanCalendar(scope: PlanScope, guard: PlanGuard) {
  const cache = useQueryClient()
  const key = [...planKeys.context(scope), 'calendar']
  return useQuery({
    queryKey: key, enabled: guard.active, staleTime: 0, refetchOnWindowFocus: false,
    queryFn: async ({ signal }) => {
      const value = await calendarApi.settings(scope.owner, signal)
      const previous = cache.getQueryData<typeof value>(key)
      if (previous && value.revision < previous.revision) throw new ApiError(409, 'CALENDAR_REVISION_CONFLICT', '读取到较旧的日历版本，未采用。')
      return value
    },
  })
}

export function usePlanCommand<T, R>(scope: PlanScope, guard: PlanGuard, name: string,
  request: (input: T, key: string, signal: AbortSignal) => Promise<R>, saved: (value: R) => void,
  intentKey?: (input: T) => string) {
  const cache = useQueryClient()
  const attempt = useRef<{ input: T; fingerprint: string; key: string } | null>(null)
  const mounted = useRef(true)
  const controller = useRef(new AbortController())
  useEffect(() => {
    mounted.current = true
    if (controller.current.signal.aborted) controller.current = new AbortController()
    return () => { mounted.current = false; controller.current.abort() }
  }, [])
  const write = useMutation({
    mutationKey: [...planKeys.context(scope), 'command', name], retry: false, gcTime: 0,
    mutationFn: async (input: T) => {
      if (!mounted.current || !guard.active()) throw new DOMException('Plan route is no longer current.', 'AbortError')
      const fingerprint = JSON.stringify(input)
      if (attempt.current && attempt.current.fingerprint !== fingerprint) {
        throw new Error('这次操作已有固定输入与编号。请先核对结果，再明确开始新的审核；不会替换原请求。')
      }
      if (!attempt.current) attempt.current = { input: structuredClone(input), fingerprint, key: intentKey?.(input) ?? crypto.randomUUID() }
      const sentinel = cache.getQueryCache().find({ queryKey: planKeys.scope(scope), exact: true })
      if (!sentinel) throw new DOMException('Plan context was removed.', 'AbortError')
      const signal = AbortSignal.any([controller.current.signal, guard.signal()])
      const result = await request(attempt.current.input, attempt.current.key, signal)
      signal.throwIfAborted()
      if (!mounted.current || !guard.active()
        || cache.getQueryCache().find({ queryKey: planKeys.scope(scope), exact: true }) !== sentinel) {
        throw new DOMException('Plan context was removed.', 'AbortError')
      }
      return result
    },
    onError: error => { if (mounted.current && guard.active() && unreadablePlan(error)) guard.revoke(error) },
    onSuccess: value => { if (mounted.current && guard.active()) saved(value) },
  })
  return {
    ...write,
    hasIntent: () => attempt.current !== null,
    replay: () => { if (attempt.current) write.mutate(attempt.current.input) },
    clear: () => { attempt.current = null; write.reset() },
  }
}
