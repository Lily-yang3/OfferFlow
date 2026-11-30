export const HEALTH_INVALIDATED = 'offerflow:health-invalidated'

export function invalidateBackendHealth() {
  window.dispatchEvent(new Event(HEALTH_INVALIDATED))
}

export async function checkBackendHealth(signal: AbortSignal): Promise<void> {
  const response = await fetch('/api/health', {
    signal,
    headers: { Accept: 'application/json' },
    cache: 'no-store',
  })

  if (!response.ok) {
    throw new Error(`后端连接失败（HTTP ${response.status}），请确认服务已启动。`)
  }

  let payload: unknown

  try {
    payload = await response.json()
  } catch (error) {
    if (error instanceof SyntaxError) {
      throw new Error('后端返回的健康检查数据格式无效。')
    }

    throw error
  }

  if (
    typeof payload !== 'object' ||
    payload === null ||
    !('status' in payload) ||
    typeof payload.status !== 'string'
  ) {
    throw new Error('后端返回的健康检查数据格式无效。')
  }

  if (payload.status !== 'UP') {
    throw new Error('后端尚未就绪，请稍后重新检查。')
  }
}
