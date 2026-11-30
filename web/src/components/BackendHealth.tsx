import { useEffect, useState } from 'react'
import { checkBackendHealth, HEALTH_INVALIDATED } from '../api/health'

type HealthState =
  | { kind: 'loading' }
  | { kind: 'healthy' }
  | { kind: 'stale' }
  | { kind: 'error'; message: string }

export function BackendHealth() {
  const [attempt, setAttempt] = useState(0)
  const [state, setState] = useState<HealthState>({ kind: 'loading' })
  const [checkedAt, setCheckedAt] = useState<number | null>(null)

  useEffect(() => {
    const refresh = () => setAttempt((previous) => previous + 1)
    const interval = window.setInterval(() => { if (!document.hidden) refresh() }, 60_000)
    window.addEventListener('focus', refresh)
    window.addEventListener('online', refresh)
    window.addEventListener('offline', refresh)
    window.addEventListener(HEALTH_INVALIDATED, refresh)
    document.addEventListener('visibilitychange', refresh)
    return () => {
      window.clearInterval(interval)
      window.removeEventListener('focus', refresh)
      window.removeEventListener('online', refresh)
      window.removeEventListener('offline', refresh)
      window.removeEventListener(HEALTH_INVALIDATED, refresh)
      document.removeEventListener('visibilitychange', refresh)
    }
  }, [])

  useEffect(() => {
    if (!navigator.onLine) {
      setState({ kind: 'error', message: '网络已断开。恢复网络后会重新检查服务。' })
      return
    }
    if (document.hidden) {
      setState({ kind: 'stale' })
      return
    }
    const controller = new AbortController()
    let active = true
    let timedOut = false

    setState({ kind: 'loading' })

    const timeout = window.setTimeout(() => {
      timedOut = true
      controller.abort()
    }, 8_000)

    void checkBackendHealth(controller.signal)
      .then(() => {
        if (active) {
          setState({ kind: 'healthy' })
          setCheckedAt(Date.now())
        }
      })
      .catch((error: unknown) => {
        if (!active) {
          return
        }

        const message = timedOut
          ? '连接超时（8 秒），请确认后端已启动后重试。'
          : error instanceof TypeError
            ? '无法连接后端，请检查网络和本地服务后重试。'
            : error instanceof Error
              ? error.message
              : '无法连接后端，请确认服务已启动后重试。'

        setState({ kind: 'error', message })
        setCheckedAt(Date.now())
      })
      .finally(() => window.clearTimeout(timeout))

    return () => {
      active = false
      window.clearTimeout(timeout)
      controller.abort()
    }
  }, [attempt])

  return (
    <section className="health-card" aria-labelledby="health-heading">
      <div className="section-label">真实连接 · 非模拟数据</div>
      <h2 id="health-heading">前后端连接</h2>
      <p className="muted">网页通过同源代理访问 Spring Boot 健康检查接口。</p>

      <div className={`health-result health-result--${state.kind}`}>
        <span className="status-dot" aria-hidden="true" />
        {state.kind === 'error' ? (
          <p role="alert">{state.message}</p>
        ) : (
          <p role="status" aria-live="polite">
            {state.kind === 'loading' ? '正在连接后端…' : state.kind === 'stale' ? '页面暂离，返回后重新检查。' : '后端已连接'}
          </p>
        )}
      </div>

      <div className="health-footer">
        <code>GET /api/health</code>
        <button
          type="button"
          disabled={state.kind === 'loading'}
          onClick={() => setAttempt((previous) => previous + 1)}
        >
          {state.kind === 'loading' ? '检查中…' : '重新检查'}
        </button>
      </div>
      <p className="health-note">最近检查：{checkedAt === null ? '尚未完成' :
        <time dateTime={new Date(checkedAt).toISOString()}>{new Date(checkedAt).toLocaleTimeString('zh-CN', { hour12: false })}</time>}。前台每分钟更新，返回页面或网络恢复时重查。</p>
      <p className="health-note">当前包含数据库连通检查，但不代表所有业务或 AI 已就绪。</p>
    </section>
  )
}
