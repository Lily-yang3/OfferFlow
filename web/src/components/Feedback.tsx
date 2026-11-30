import { ApiError } from '../api/client'

export function ErrorNotice({ error, onRetry }: { error: unknown; onRetry?: () => void }) {
  if (!error) return null
  const message = error instanceof Error ? error.message : '操作未完成，请重试。'
  return (
    <div className="error-notice" role="alert">
      <strong>{message}</strong>
      {error instanceof ApiError && error.code === 'VERSION_CONFLICT' && (
        <p>未覆盖服务器数据。表单输入仍保留，请核对最新数据后重新编辑；不要反复强行提交旧版本。</p>
      )}
      {error instanceof ApiError && error.code === 'CSRF_INVALID' && <p>安全校验已失效，这次请求未提交。请重试以获取新校验；若会话已到期，请重新登录。</p>}
      {error instanceof ApiError && (error.status >= 500 || error.status === 0) && <p>这不是密码错误。请先检查网络、Docker 与本地服务；恢复后再确认上次操作结果。</p>}
      {error instanceof ApiError && error.details.conflict_title && <p>冲突日程：{error.details.conflict_title}</p>}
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
