import { useState } from 'react'
import { useInfiniteQuery, useQuery } from '@tanstack/react-query'
import { Link } from 'react-router'
import { learningApi } from '../../api/learning'
import type { LearningTask } from '../../api/learning'
import { ErrorNotice } from '../../components/Feedback'
import { isCurrentUser } from '../../session'

export function TaskPicker({ owner, value, onChange }: { owner: string; value: string; onChange: (task: LearningTask | null) => void }) {
  const [search, setSearch] = useState('')
  const tasks = useInfiniteQuery({
    queryKey: ['learning-tasks', owner, 'OPEN', search, '', ''],
    enabled: () => isCurrentUser(owner), initialPageParam: '',
    queryFn: ({ pageParam, signal }) => learningApi.tasks(owner, 'OPEN', search, '', '', pageParam, signal),
    getNextPageParam: (last) => last.next_cursor ?? undefined,
  })
  const selected = useQuery({
    queryKey: ['learning-task', owner, value], enabled: () => isCurrentUser(owner) && Boolean(value),
    queryFn: ({ signal }) => learningApi.task(owner, value, signal),
  })
  const choices = tasks.data?.pages.flatMap((page) => page.items) ?? []
  if (selected.data && !choices.some((item) => item.id === selected.data.id)) choices.unshift(selected.data)
  return <div className="association-fields">
    <label>查找学习任务<input type="search" maxLength={100} value={search} onChange={(event) => setSearch(event.target.value)} placeholder="按任务名称或说明查找" /></label>
    <label>关联学习任务（选填）<select value={value} onChange={(event) => {
      const next = event.target.value
      if (!next) onChange(null)
      else {
        const task = choices.find((item) => item.id === next)
        if (task) onChange(task)
      }
    }}>
      <option value="">不关联学习任务</option>
      {value && !choices.some((item) => item.id === value) && <option value={value}>{selected.isError ? '所选任务读取失败' : '正在读取所选任务'}</option>}
      {choices.map((task) => <option key={task.id} value={task.id}>{task.title}{task.calendar_event_id ? '（已有日程）' : ''}
        {task.status === 'COMPLETED' || task.status === 'CANCELLED' ? '（需重新开始后改期）' : ''}</option>)}
    </select></label>
    <p className="field-hint">选择任务会采用它的关联投递。一项任务只保留一个有效预约；完成情况请在任务页单独记录。</p>
    {(tasks.isFetching || selected.isFetching) && <p className="field-hint" role="status">正在读取学习任务…</p>}
    <ErrorNotice error={tasks.error ?? selected.error} onRetry={() => {
      if (tasks.isError) void tasks.refetch()
      if (selected.isError && value) void selected.refetch()
    }} />
    {tasks.hasNextPage && <button className="text-button" type="button" disabled={tasks.isFetchingNextPage} onClick={() => { void tasks.fetchNextPage() }}>加载更多学习任务</button>}
    {value && <Link className="back-link" to={`/learning/tasks/${value}`}>查看关联学习任务</Link>}
  </div>
}
