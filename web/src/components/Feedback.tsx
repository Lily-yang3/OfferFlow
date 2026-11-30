import { ApiError } from '../api/client'

export function ErrorNotice({ error, onRetry }: { error: unknown; onRetry?: () => void }) {
  if (!error) return null
  const message = error instanceof Error ? error.message : '操作未完成，请重试。'
  return (
    <div className="error-notice" role="alert">
      <strong>{message}</strong>
      {error instanceof ApiError && error.status === 409 && (
        <p>未覆盖服务器数据。表单输入仍保留，请核对最新数据后重新编辑；不要反复强行提交旧版本。</p>
      )}
      {error instanceof ApiError && error.requestId && <small>请求编号：{error.requestId}</small>}
      {onRetry && <button className="button button--small button--plain" onClick={onRetry} type="button">重新加载</button>}
    </div>
  )
}

export function FieldError({ message }: { message?: string }) {
  return message ? <span className="field-error" role="alert">{message}</span> : null
}

export function Loading({ text = '正在加载…' }: { text?: string }) {
  return <p className="loading-message" role="status">{text}</p>
}
