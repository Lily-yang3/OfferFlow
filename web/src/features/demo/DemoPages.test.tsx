import { act, cleanup, render, screen, within } from '@testing-library/react'
import userEvent from '@testing-library/user-event'
import { QueryClientProvider } from '@tanstack/react-query'
import { MemoryRouter } from 'react-router'
import { afterEach, beforeEach, describe, expect, it, vi } from 'vitest'
import { AppRoutes } from '../../App'
import { queryClient } from '../../session'
import { user } from '../../test/fixtures'
import { DemoPage } from './DemoPages'

beforeEach(() => {
  queryClient.clear()
  window.localStorage.clear()
  window.sessionStorage.clear()
})
afterEach(() => {
  cleanup()
  queryClient.clear()
  vi.restoreAllMocks()
  window.localStorage.clear()
  window.sessionStorage.clear()
})
const acknowledgement = /我已核对所选样例内容/
const firstSuggestion = /用一个并发场景讲清事务隔离/
const secondSuggestion = /整理重试与幂等的验证步骤/

function demo() {
  return render(<MemoryRouter><DemoPage /></MemoryRouter>)
}
function tasks() {
  return within(screen.getByRole('region', { name: '临时学习清单' }))
}

describe('isolated in-memory visitor sample (not layout or backend acceptance)', () => {
  it.each([false, true])('public navigation does not read or change private state (cached account: %s)', async (cached) => {
    const fetch = vi.fn(async () => { throw new Error('Public samples must not request an API') })
    vi.stubGlobal('fetch', fetch)
    const canary = { company_name: 'PRIVATE-CACHE-CANARY-NOT-A-SAMPLE' }
    if (cached) {
      queryClient.setQueryData(['session'], user, { updatedAt: 1 })
      queryClient.setQueryData(['applications', user.id], canary)
      queryClient.setQueryData(['applications', 'different-synthetic-owner'], canary)
    }
    const originalQueries = queryClient.getQueryCache().getAll().map((query) => ({ key: query.queryKey, data: query.state.data }))
    window.localStorage.setItem('synthetic-existing-preference', 'unchanged')
    window.sessionStorage.setItem('offerflow:private:foreign-owner:plans:submissions:fixture', 'synthetic-existing-metadata')
    const storage = (['getItem', 'setItem', 'removeItem', 'clear'] as const).map((method) =>
      vi.spyOn(Storage.prototype, method))
    const privateReads = vi.spyOn(queryClient, 'getQueryData')
    const events = userEvent.setup()
    render(<QueryClientProvider client={queryClient}><MemoryRouter initialEntries={['/']}><AppRoutes /></MemoryRouter></QueryClientProvider>)
    expect(await screen.findByRole('heading', { name: /把每次投递/ })).toBeVisible()
    const repository = screen.getByRole('link', { name: '查看代码仓库' })
    expect(repository).toHaveAttribute('href', 'https://github.com/Lily-yang3/OfferFlow')
    expect(screen.getByText(/实际运行版本以本机演示指南为准/)).toBeVisible()
    await events.click(screen.getByRole('link', { name: '免登录体验样例' }))
    expect(await screen.findByRole('heading', { name: '临时演示工作区' })).toBeVisible()
    expect(screen.queryByText(canary.company_name)).not.toBeInTheDocument()
    expect(screen.queryByText(user.display_name)).not.toBeInTheDocument()
    await events.selectOptions(screen.getByLabelText('晨杉科技的样例阶段'), 'OFFER')
    await events.click(screen.getByRole('button', { name: '重置样例' }))
    act(() => { window.dispatchEvent(new Event('online')); window.dispatchEvent(new Event('focus')) })
    await events.click(screen.getByRole('link', { name: 'OfferFlow 产品介绍' }))
    await screen.findByRole('heading', { name: /把每次投递/ })
    expect(fetch).not.toHaveBeenCalled()
    expect(privateReads).not.toHaveBeenCalled()
    storage.forEach((spy) => { expect(spy).not.toHaveBeenCalled(); spy.mockRestore() })
    expect(queryClient.getQueryCache().getAll().map((query) => ({ key: query.queryKey, data: query.state.data }))).toEqual(originalQueries)
    expect(window.localStorage.getItem('synthetic-existing-preference')).toBe('unchanged')
    expect(window.sessionStorage.getItem('offerflow:private:foreign-owner:plans:submissions:fixture')).toBe('synthetic-existing-metadata')
  })

  it('keeps moved-card focus and isolates reset and remount between component instances', async () => {
    const events = userEvent.setup()
    const mounted = render(<MemoryRouter><DemoPage /><DemoPage /></MemoryRouter>)
    const [first, second] = screen.getAllByRole('main').map((main) => within(main))
    const original = first.getByLabelText('晨杉科技的样例阶段')
    await events.selectOptions(original, 'OFFER')
    expect(first.getByLabelText('晨杉科技的样例阶段')).toHaveValue('OFFER')
    expect(first.getByLabelText('晨杉科技的样例阶段')).toHaveFocus()
    expect(original).not.toBeInTheDocument()
    expect(second.getByLabelText('晨杉科技的样例阶段')).toHaveValue('WISHLIST')
    await events.selectOptions(second.getByLabelText('北岸设计的样例阶段'), 'INTERVIEWING')
    await events.click(first.getByRole('button', { name: '重置样例' }))
    expect(first.getByRole('button', { name: '重置样例' })).toHaveFocus()
    expect(first.getByLabelText('晨杉科技的样例阶段')).toHaveValue('WISHLIST')
    expect(second.getByLabelText('北岸设计的样例阶段')).toHaveValue('INTERVIEWING')
    mounted.unmount()
    demo()
    expect(screen.getByLabelText('北岸设计的样例阶段')).toHaveValue('SUBMITTED')
  })

  it('requires a selection, renewed review after edits, and a distinct final confirmation', async () => {
    const events = userEvent.setup()
    demo()
    const next = () => screen.getByRole('button', { name: '核对后进入确认' })
    expect(next()).toBeDisabled()
    await events.click(screen.getByRole('checkbox', { name: firstSuggestion }))
    await events.click(screen.getByRole('checkbox', { name: secondSuggestion }))
    await events.click(screen.getByRole('checkbox', { name: acknowledgement }))
    expect(next()).toBeDisabled()
    expect(screen.getByText('请至少选择一项样例建议。')).toBeVisible()
    await events.click(screen.getByRole('checkbox', { name: firstSuggestion }))
    expect(screen.getByRole('checkbox', { name: acknowledgement })).not.toBeChecked()
    await events.click(screen.getByRole('checkbox', { name: acknowledgement }))
    await events.click(next())
    expect(screen.getByRole('heading', { name: '第二步：明确确认' })).toHaveFocus()
    expect(tasks().getAllByRole('listitem')).toHaveLength(1)
    await events.click(screen.getByRole('button', { name: '返回修改' }))
    expect(screen.getByRole('heading', { name: '第一步：核对样例建议' })).toHaveFocus()
    expect(next()).toBeDisabled()
    expect(screen.getByRole('checkbox', { name: firstSuggestion })).toBeChecked()
    expect(screen.getByRole('checkbox', { name: secondSuggestion })).not.toBeChecked()
    await events.click(screen.getByRole('checkbox', { name: acknowledgement }))
    await events.click(next())
    await events.dblClick(screen.getByRole('button', { name: '确认加入临时清单' }))
    expect(screen.getByRole('heading', { name: '已加入临时清单' })).toHaveFocus()
    expect(tasks().getAllByRole('listitem')).toHaveLength(2)
    expect(tasks().getByRole('heading', { name: firstSuggestion })).toBeVisible()
    expect(tasks().queryByRole('heading', { name: secondSuggestion })).not.toBeInTheDocument()
    expect(screen.queryByRole('button', { name: '确认加入临时清单' })).not.toBeInTheDocument()
  })

  it('keeps completion reversible and resets confirmed samples without persisting or importing them', async () => {
    const events = userEvent.setup()
    demo()
    await events.click(screen.getByRole('button', { name: '完成：整理一份岗位要求清单' }))
    expect(tasks().getByText('15 分钟 · 演示中已完成')).toBeVisible()
    await events.click(screen.getByRole('button', { name: '重新打开：整理一份岗位要求清单' }))
    expect(tasks().getByText('15 分钟 · 临时待准备')).toBeVisible()
    await events.click(screen.getByRole('checkbox', { name: acknowledgement }))
    await events.click(screen.getByRole('button', { name: '核对后进入确认' }))
    await events.click(screen.getByRole('button', { name: '确认加入临时清单' }))
    expect(tasks().getAllByRole('listitem')).toHaveLength(3)
    await events.click(screen.getByRole('button', { name: '重置样例' }))
    expect(tasks().getAllByRole('listitem')).toHaveLength(1)
    expect(screen.getByRole('checkbox', { name: acknowledgement })).not.toBeChecked()
    expect(screen.getByRole('checkbox', { name: firstSuggestion })).toBeChecked()
    expect(screen.getByRole('checkbox', { name: secondSuggestion })).toBeChecked()
    expect(screen.getByRole('button', { name: '核对后进入确认' })).toBeDisabled()
    expect(screen.getByRole('status')).toHaveTextContent('当前页面之外的账号、页面和数据不受影响')
  })
})
