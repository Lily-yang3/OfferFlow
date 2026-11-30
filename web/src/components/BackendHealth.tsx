import { useEffect, useState } from 'react'
import { checkBackendHealth } from '../api/health'

type HealthState =
  | { kind: 'loading' }
  | { kind: 'healthy' }
  | { kind: 'error'; message: string }

export function BackendHealth() {
  const [attempt, setAttempt] = useState(0)
  const [state, setState] = useState<HealthState>({ kind: 'loading' })

  useEffect(() => {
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
            {state.kind === 'loading' ? '正在连接后端…' : '后端已连接'}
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
      <p className="health-note">当前包含数据库连通检查，但不代表所有业务或 AI 已就绪。</p>
    </section>
  )
}
