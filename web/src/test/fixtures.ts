import type { Application, User } from '../api/client'
import type { Question, LearningTask } from '../api/learning'
import type { QueryClient } from '@tanstack/react-query'

export const user: User = {
  id: '11111111-1111-4111-8111-111111111111',
  username: 'demo-a', display_name: '合成账号 A', time_zone: 'UTC',
}
export const application: Application = {
  id: '22222222-2222-4222-8222-222222222222',
  company_name: '合成星桥公司', job_title: '后端开发实习生', source: '合成校招', notes: null,
  stage: 'SAVED', version: 0, material_revision: 1,
  created_at: '2026-01-01T12:00:00Z', updated_at: '2026-01-01T12:00:00Z',
  follow_up_date: null,
}
export const question: Question = {
  id: '66666666-6666-4666-8666-666666666666', question: '合成问题：事务隔离是什么？',
  original_answer: '  当时不完整的回答\n保留原文\n', source: '合成面试记录', application_id: null, interview_id: null,
  version: 0, created_at: '2026-01-01T12:00:00Z', updated_at: '2026-01-01T12:00:00Z',
}
export const learningTask: LearningTask = {
  id: '77777777-7777-4777-8777-777777777777', title: '合成任务：复述事务隔离', notes: '手动练习',
  application_id: null, question_id: question.id, status: 'PENDING', version: 0,
  created_at: '2026-01-01T12:00:00Z', updated_at: '2026-01-01T12:00:00Z',
  calendar_event_id: null, scheduled_start: null, scheduled_end: null, scheduled_time_zone: null, completion_count: 0, last_completed_at: null,
}
export function apiError(status: number, code: string, message: string) {
  return Response.json({
    code, message, request_id: '33333333-3333-4333-8333-333333333333', retryable: false, details: {},
  }, { status })
}

export function seedUnreadCount(cache: QueryClient) {
  cache.setQueryData(['notification-count', user.id], { unread_count: 0, checked_at: '2026-01-01T12:00:00Z' })
}
