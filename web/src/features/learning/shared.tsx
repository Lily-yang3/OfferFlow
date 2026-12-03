import { useRef, useState } from 'react'
import { useMutation, useQueryClient } from '@tanstack/react-query'
import type { QueryClient } from '@tanstack/react-query'
import { Link } from 'react-router'
import { ApiError } from '../../api/client'
import type { LearningTask, QuestionSummary } from '../../api/learning'
import { taskStatuses } from '../../api/learning'
import { isCurrentUser } from '../../session'
import { usePrivateDataGuard } from '../../privateData'
import { formatRange } from '../calendar/time'

export async function refreshLearning(cache: QueryClient, owner: string) {
  if (!isCurrentUser(owner)) return
  await Promise.all(['learning-questions', 'learning-question', 'learning-answers', 'learning-tasks', 'learning-task',
    'learning-completions', 'calendar', 'calendar-event', 'calendar-agenda', 'calendar-settings', 'overview'].map((name) =>
    cache.invalidateQueries({ queryKey: [name, owner] })))
}

export function useCreateRecord<T>(owner: string, submit: (input: T, key: string) => Promise<{ id: string }>,
  onSaved: (id: string) => void, domain?: 'learning_tasks') {
  const cache = useQueryClient()
  const guard = usePrivateDataGuard(owner, domain ? [domain] : [])
  const attempt = useRef<{ fingerprint: string; key: string } | null>(null)
  const [localError, setLocalError] = useState<Error | null>(null)
  const save = useMutation({
    mutationKey: [domain ? 'create-learning-task' : 'create-learning', owner],
    mutationFn: ({ input, key }: { input: T; key: string }) => guard.run(() => submit(input, key)),
    onSuccess: async (result) => {
      if (!guard.active()) return
      await refreshLearning(cache, owner)
      if (guard.active()) onSaved(result.id)
    },
  })
  return {
    busy: save.isPending, error: localError ?? save.error,
    resetAfterConflict() { save.reset(); setLocalError(null); attempt.current = null },
    submit(input: T) {
      const fingerprint = JSON.stringify(input)
      if (attempt.current && attempt.current.fingerprint !== fingerprint && save.error instanceof ApiError &&
          (save.error.status === 0 || save.error.status >= 500 || save.error.code === 'INVALID_RESPONSE')) {
        setLocalError(new Error('上次提交结果尚未确认。请先核对已保存记录，或恢复原内容重试；不会用新编号重复创建。'))
        return
      }
      if (attempt.current?.fingerprint !== fingerprint) attempt.current = { fingerprint, key: crypto.randomUUID() }
      setLocalError(null)
      save.mutate({ input, key: attempt.current.key })
    },
  }
}

export function recordedAt(value: string, zone: string) {
  return new Intl.DateTimeFormat('zh-CN', { timeZone: zone, dateStyle: 'medium', timeStyle: 'short' }).format(new Date(value))
}

export function TaskCard({ task, zone }: { task: LearningTask; zone: string }) {
  return <article className="learning-card">
    <div><span className={`task-status task-status--${task.status.toLowerCase()}`}>{taskStatuses.find((item) => item.value === task.status)?.label}</span>
      <h3><Link to={`/learning/tasks/${task.id}`}>{task.title}</Link></h3>
      {task.notes && <p className="record-excerpt">{task.notes}</p>}
      <p className="muted">学习任务 · 已记录完成 {task.completion_count} 次 · 不代表已掌握</p>
    </div>
    {task.calendar_event_id && task.scheduled_start && task.scheduled_end && <Link className="back-link" to={`/calendar?event=${task.calendar_event_id}`}>
      {formatRange(task.scheduled_start, task.scheduled_end, zone)} · 查看日程
    </Link>}
  </article>
}

export function QuestionCard({ question }: { question: QuestionSummary }) {
  return <article className="learning-card"><h3><Link to={`/learning/questions/${question.id}`}>{question.question}</Link></h3>
    <p className="record-excerpt">{question.source || '未填写来源说明'}</p>
    <p className="muted">原记录保留 · {question.version ? `我的修订 ${question.version} 版` : '尚无修订答案'}</p>
  </article>
}
