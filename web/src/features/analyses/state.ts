import { useEffect, useRef, useState } from 'react'
import { useMutation, useQueryClient } from '@tanstack/react-query'
import type { QueryKey } from '@tanstack/react-query'
import { ApiError } from '../../api/client'
import type { Analysis } from '../../api/analyses'
import { isCurrentUser } from '../../session'

export const analysisKeys = {
  all: (owner: string) => ['analyses', owner] as const,
  scope: (owner: string, application: string, interview: string) => ['analyses', owner, 'scope', application, interview] as const,
  run: (owner: string, application: string, interview: string, id: string) =>
    ['analyses', owner, 'run', application, interview, id] as const,
  list: (owner: string, application: string, interview: string) => ['analyses', owner, 'list', application, interview] as const,
}

export const isActiveAnalysis = (value: Analysis) =>
  ['QUEUED', 'RUNNING', 'RETRY_WAIT'].includes(value.state) && value.job.input_available && !value.outdated
export const canCancelAnalysis = (value: Analysis) =>
  ['QUEUED', 'RUNNING', 'RETRY_WAIT', 'WAITING_INPUT'].includes(value.state) && value.job.input_available
export const uncertainFailure = (error: unknown) =>
  error instanceof ApiError && (error.status === 0 || error.status >= 500 || error.code === 'INVALID_RESPONSE')
export const unreadableFailure = (error: unknown) => error instanceof ApiError && (error.status === 403 || error.status === 404)

export function useAnalysisGuard(owner: string, scopeKey: QueryKey) {
  const cache = useQueryClient()
  const [revoked, setRevoked] = useState(false)
  const [rejection, setRejection] = useState<unknown>(null)
  const alive = useRef(true)
  const blocked = useRef(false)
  const controller = useRef(new AbortController())
  const scopeHash = JSON.stringify(scopeKey)
  const revoke = (error?: unknown) => {
    if (!alive.current || blocked.current) return
    blocked.current = true
    controller.current.abort()
    if (error) setRejection(error)
    setRevoked(true)
    void cache.cancelQueries({ queryKey: analysisKeys.all(owner) })
    cache.removeQueries({ queryKey: analysisKeys.all(owner) })
    for (const mutation of cache.getMutationCache().getAll()) {
      if (mutation.options.mutationKey?.[0] === 'analyses' && mutation.options.mutationKey[1] === owner) {
        cache.getMutationCache().remove(mutation)
      }
    }
  }
  useEffect(() => {
    alive.current = true
    if (controller.current.signal.aborted && !blocked.current) controller.current = new AbortController()
    const unsubscribe = cache.getQueryCache().subscribe(event => {
      // T14 removes this namespace after deletion. Do not let an outgoing observer or command refill it.
      if (event.type === 'removed' && JSON.stringify(event.query.queryKey) === scopeHash) revoke()
    })
    return () => { alive.current = false; controller.current.abort(); unsubscribe() }
  }, [cache, owner, scopeHash])
  return {
    active: () => alive.current && !blocked.current && isCurrentUser(owner),
    signal: () => controller.current.signal,
    revoke,
    revoked,
    rejection,
  }
}
export type AnalysisGuard = ReturnType<typeof useAnalysisGuard>

export function useAnalysisCommand<T>(owner: string, guard: AnalysisGuard, scopeKey: QueryKey,
  submit: (input: T, key: string, signal: AbortSignal) => Promise<Analysis>, saved: (value: Analysis) => void) {
  const cache = useQueryClient()
  const attempt = useRef<{ input: T; fingerprint: string; key: string; uncertain: boolean } | null>(null)
  const mounted = useRef(true)
  const controller = useRef(new AbortController())
  useEffect(() => {
    mounted.current = true
    if (controller.current.signal.aborted) controller.current = new AbortController()
    return () => { mounted.current = false; controller.current.abort() }
  }, [])
  const write = useMutation({
    mutationKey: [...analysisKeys.all(owner), 'command'],
    retry: false, gcTime: 0,
    mutationFn: async (input: T) => {
      if (!mounted.current || !guard.active()) throw new DOMException('The analysis page is no longer current.', 'AbortError')
      const fingerprint = JSON.stringify(input)
      if (attempt.current?.uncertain && attempt.current.fingerprint !== fingerprint) {
        throw new Error('上次提交结果未知。请重发同一请求或到列表核对，不会换编号重复创建。')
      }
      if (attempt.current?.fingerprint !== fingerprint) {
        attempt.current = { input, fingerprint, key: crypto.randomUUID(), uncertain: false }
      }
      const sentinel = cache.getQueryCache().find({ queryKey: scopeKey, exact: true })
      if (!sentinel) throw new Error('页面来源已失效，请重新进入复盘列表。')
      const signal = AbortSignal.any([guard.signal(), controller.current.signal])
      const result = await submit(input, attempt.current.key, signal)
      signal.throwIfAborted()
      if (!mounted.current || !guard.active() || cache.getQueryCache().find({ queryKey: scopeKey, exact: true }) !== sentinel) {
        throw new DOMException('The analysis page is no longer current.', 'AbortError')
      }
      return result
    },
    onError: (error, input) => {
      if (!mounted.current || !guard.active()) return
      if (attempt.current?.fingerprint === JSON.stringify(input)) attempt.current.uncertain = uncertainFailure(error)
      if (unreadableFailure(error)) guard.revoke(error)
    },
    onSuccess: (value) => {
      if (mounted.current && guard.active()) {
        attempt.current = null
        // Commands may return older projections. Only a fresh GET updates displayed state.
        saved(value)
      }
    },
  })
  return {
    ...write,
    replay: () => { if (attempt.current) write.mutate(attempt.current.input) },
    resetIntent: () => { attempt.current = null; write.reset() },
  }
}
