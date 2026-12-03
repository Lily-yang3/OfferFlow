import { Component, lazy, Suspense } from 'react'
import type { ComponentType, ReactNode } from 'react'
import { Link } from 'react-router'
import { ErrorNotice, Loading } from './Feedback'

class PageLoadError extends Error {}

export function lazyPage(load: () => Promise<ComponentType>) {
  return lazy(async () => {
    try { return { default: await load() } }
    catch (cause) { throw new PageLoadError('页面代码加载失败，可能是网络中断或版本更新。', { cause }) }
  })
}

export class RouteLoading extends Component<{ children: ReactNode }, { error: PageLoadError | null }> {
  state: { error: PageLoadError | null } = { error: null }

  static getDerivedStateFromError(error: unknown) {
    if (!(error instanceof PageLoadError)) throw error
    return { error }
  }

  render() {
    if (this.state.error) return <main className="page narrow-page">
      <h1>页面暂时无法加载</h1>
      <ErrorNotice error={this.state.error} />
      <p className="muted">没有自动刷新或重试。请先自行保留未提交的内容，检查网络后重新加载当前地址。</p>
      <div className="form-actions">
        <button className="button" type="button" onClick={() => window.location.reload()}>重新加载此页</button>
        <Link className="button button--plain" to="/applications">返回投递看板</Link>
      </div>
    </main>

    return <Suspense fallback={<main className="page"><Loading text="正在加载页面…" /></main>}>
      {this.props.children}
    </Suspense>
  }
}
