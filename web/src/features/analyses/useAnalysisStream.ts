import { useEffect, useRef, useState } from 'react'
import { useQueryClient } from '@tanstack/react-query'
import { ApiError } from '../../api/client'
import { analysesApi } from '../../api/analyses'
import type { Analysis, AnalysisEvent } from '../../api/analyses'
import { readAnalysisStream } from '../../api/analysisStream'
import { handleUnauthorized } from '../../session'
import { analysisKeys, isActiveAnalysis, unreadableFailure } from './state'
import type { AnalysisGuard } from './state'

type Status = 'connecting' | 'live' | 'retrying' | 'paused' | 'stopped' | 'error'
type Diagnostic = { status: Status; attempt: number; error: unknown; recovery: string | null; events: AnalysisEvent[] }
const stopped: Diagnostic = { status: 'stopped', attempt: 0, error: null, recovery: null, events: [] }

export function useAnalysisStream(owner: string, application: string, interview: string, run: string,
  guard: AnalysisGuard, enabled: boolean, current: Analysis | undefined, refresh: () => Promise<Analysis>) {
  const cache = useQueryClient()
  const [diagnostic, setDiagnostic] = useState(stopped)
  const [paused, setPaused] = useState(false)
  const [restart, setRestart] = useState(0)
  const [foreground, setForeground] = useState(() => document.visibilityState !== 'hidden' && navigator.onLine)
  const latest = useRef({ guard, refresh, current })
  latest.current = { guard, refresh, current }
  const cursor = useRef<string | null>(null)
  useEffect(() => {
    const changed = () => setForeground(document.visibilityState !== 'hidden' && navigator.onLine)
    document.addEventListener('visibilitychange', changed)
    window.addEventListener('online', changed); window.addEventListener('offline', changed)
    return () => {
      document.removeEventListener('visibilitychange', changed)
      window.removeEventListener('online', changed); window.removeEventListener('offline', changed)
    }
  }, [])
  useEffect(() => {
    if (!enabled || paused || !foreground) return
    const controller = new AbortController()
    const signal = AbortSignal.any([controller.signal, latest.current.guard.signal()])
    const scope = analysisKeys.scope(owner, application, interview)
    const sentinel = cache.getQueryCache().find({ queryKey: scope, exact: true })
    const active = () => !signal.aborted && latest.current.guard.active()
      && cache.getQueryCache().find({ queryKey: scope, exact: true }) === sentinel
    const update = (patch: Partial<Diagnostic>) => { if (active()) setDiagnostic(current => ({ ...current, ...patch })) }
    const check = () => {
      signal.throwIfAborted()
      if (!active()) throw new DOMException('Analysis context is no longer current.', 'AbortError')
    }
    const fresh = async () => {
      check()
      const snapshot = await latest.current.refresh()
      check()
      return snapshot
    }
    const remember = (event: AnalysisEvent) => {
      check()
      if (cursor.current && BigInt(event.sequence) <= BigInt(cursor.current)) return
      cursor.current = event.sequence
      setDiagnostic(current => ({ ...current, events: [...current.events, event].slice(-8) }))
    }
    const recoverTerminal = async (snapshot: Analysis) => {
      if (!cursor.current) return
      for (let page = 0; BigInt(cursor.current) < BigInt(snapshot.event_cursor) && page < 8; page++) {
        const batch = await analysesApi.events(owner, run, cursor.current, signal)
        check()
        batch.events.forEach(remember)
        if (!batch.more) return
      }
      if (BigInt(cursor.current) < BigInt(snapshot.event_cursor)) throw new ApiError(409, 'EVENT_HISTORY_GAP', '可恢复历史超过有界窗口。')
    }
    const delay = (millis: number) => new Promise<void>((resolve, reject) => {
      const abort = () => { window.clearTimeout(timer); reject(signal.reason) }
      const timer = window.setTimeout(() => { signal.removeEventListener('abort', abort); resolve() }, millis)
      signal.addEventListener('abort', abort, { once: true })
      if (signal.aborted) abort()
    })
    const follow = async () => {
      if (cursor.current === null && latest.current.current && !isActiveAnalysis(latest.current.current)) return
      let failures = 0, resets = 0
      while (active()) {
        try {
          update({ status: 'connecting', error: null })
          let snapshot = await fresh()
          if (!isActiveAnalysis(snapshot)) {
            await recoverTerminal(snapshot)
            update({ status: 'stopped', attempt: 0 })
            return
          }
          cursor.current ??= snapshot.event_cursor
          const reason = await readAnalysisStream(owner, run, cursor.current, signal, async event => {
            remember(event)
            if (BigInt(event.sequence) > BigInt(snapshot.event_cursor)) snapshot = await fresh()
            failures = 0
            update({ attempt: 0 })
          }, () => update({ status: 'live', attempt: failures, error: null }), () => {
            failures = 0; update({ attempt: 0 })
          })
          check()
          if (reason === 'TERMINAL') {
            snapshot = await fresh()
            if (!isActiveAnalysis(snapshot)) { update({ status: 'stopped', attempt: 0 }); return }
          }
          failures = 0; resets = 0
        } catch (error) {
          if (!active()) return
          if (error instanceof Error) handleUnauthorized(error, owner)
          if (!active()) return
          if (unreadableFailure(error)) { latest.current.guard.revoke(error); return }
          if (error instanceof ApiError && ['EVENT_HISTORY_GAP', 'EVENT_CURSOR_AHEAD'].includes(error.code) && resets++ < 2) {
            try {
              const snapshot = await fresh()
              cursor.current = snapshot.event_cursor
              update({ recovery: '历史已缺失或游标失效，已重新获取当前快照；没有补造遗漏阶段。', error: null })
              if (!isActiveAnalysis(snapshot)) { update({ status: 'stopped' }); return }
              continue
            } catch (failure) {
              if (!active()) return
              if (failure instanceof Error) handleUnauthorized(failure, owner)
              if (unreadableFailure(failure)) latest.current.guard.revoke(failure)
              update({ status: 'error', error: failure })
              return
            }
          }
          failures++
          if (failures > 5 || error instanceof ApiError && (error.code === 'INVALID_RESPONSE' || error.status === 400)) {
            update({ status: 'error', attempt: Math.min(failures, 5), error })
            return
          }
          update({ status: 'retrying', attempt: failures, error })
          try { await delay(Math.min(1000 * 2 ** (failures - 1), 16_000)) }
          catch (aborted) { if (signal.aborted) return; throw aborted }
        }
      }
    }
    void follow()
    return () => controller.abort()
  }, [cache, owner, application, interview, run, enabled, current?.job.id, paused, foreground, restart])
  return {
    ...diagnostic,
    status: !enabled ? 'stopped' : paused || !foreground ? 'paused' : diagnostic.status,
    cursor: cursor.current, paused,
    toggle: () => setPaused(value => !value),
    reconnect: () => { setPaused(false); setRestart(value => value + 1) },
  }
}
