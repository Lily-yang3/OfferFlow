import { z } from 'zod'
import { createOwned, json, owned, query } from './client'
import type { components } from './schema'

type Schemas = components['schemas']
export type Question = Schemas['Question']
export type QuestionSummary = Schemas['QuestionSummary']
export type QuestionInput = Schemas['QuestionInput']
export type AnswerInput = Schemas['AnswerInput']
export type LearningTask = Schemas['LearningTask']
export type TaskInput = Schemas['TaskInput']
export type TaskStatus = Schemas['TaskStatus']
export type TaskFilter = TaskStatus | 'OPEN' | ''
export type ChangeTaskStatus = Schemas['ChangeTaskStatus']
export const taskStatuses: { value: TaskStatus; label: string }[] = [
  { value: 'PENDING', label: '待开始' }, { value: 'IN_PROGRESS', label: '进行中' },
  { value: 'COMPLETED', label: '已完成' }, { value: 'CANCELLED', label: '已取消' },
]
export const taskFilterSchema = z.enum(['', 'OPEN', 'PENDING', 'IN_PROGRESS', 'COMPLETED', 'CANCELLED'])
const id = z.uuid()
const timestamp = z.iso.datetime({ offset: true })
const version = z.int().nonnegative()
const summarySchema = z.object({
  id, question: z.string(), source: z.string().nullable(), application_id: id.nullable(), interview_id: id.nullable(),
  version, created_at: timestamp, updated_at: timestamp,
}) satisfies z.ZodType<QuestionSummary>
const questionSchema = summarySchema.extend({ original_answer: z.string() }) satisfies z.ZodType<Question>
const questionPageSchema = z.object({ items: z.array(summarySchema), next_cursor: z.string().nullable() }) satisfies z.ZodType<Schemas['QuestionPage']>
const answerSchema = z.object({ id, revision: z.int().positive(), answer: z.string(), notes: z.string().nullable(), created_at: timestamp })
const answerPageSchema = z.object({ items: z.array(answerSchema), next_before: z.int().positive().nullable() }) satisfies z.ZodType<Schemas['AnswerPage']>
const taskSchema = z.object({
  id, title: z.string(), notes: z.string().nullable(), application_id: id.nullable(), question_id: id.nullable(),
  status: z.enum(['PENDING', 'IN_PROGRESS', 'COMPLETED', 'CANCELLED']), version, created_at: timestamp, updated_at: timestamp,
  calendar_event_id: id.nullable(), scheduled_start: timestamp.nullable(), scheduled_end: timestamp.nullable(),
  scheduled_time_zone: z.string().nullable(), completion_count: version, last_completed_at: timestamp.nullable(),
}) satisfies z.ZodType<LearningTask>
const taskPageSchema = z.object({ items: z.array(taskSchema), next_cursor: z.string().nullable() }) satisfies z.ZodType<Schemas['LearningTaskPage']>
const completionPageSchema = z.object({
  items: z.array(z.object({
    task_version: z.int().positive(), actual_minutes: z.int().min(1).max(10080).nullable(), notes: z.string().nullable(), completed_at: timestamp,
  })), next_before: z.int().positive().nullable(),
}) satisfies z.ZodType<Schemas['CompletionPage']>

export const learningApi = {
  questions: (owner: string, q: string, application: string, cursor: string, signal?: AbortSignal) =>
    owned(owner, `/learning/questions${query({ q, application, cursor })}`, questionPageSchema, { signal }),
  question: (owner: string, id: string, signal?: AbortSignal) => owned(owner, `/learning/questions/${id}`, questionSchema, { signal }),
  createQuestion: (owner: string, input: QuestionInput, key: string) => createOwned(owner, '/learning/questions', input, key),
  answers: (owner: string, id: string, before: number | undefined, signal?: AbortSignal) =>
    owned(owner, `/learning/questions/${id}/answers${query({ before: before?.toString() })}`, answerPageSchema, { signal }),
  addAnswer: (owner: string, id: string, input: AnswerInput, key: string) => createOwned(owner, `/learning/questions/${id}/answers`, input, key),
  tasks: (owner: string, status: TaskFilter, q: string, application: string, question: string, cursor: string, signal?: AbortSignal) =>
    owned(owner, `/learning/tasks${query({ status, q, application, question, cursor })}`, taskPageSchema, { signal }),
  task: (owner: string, id: string, signal?: AbortSignal) => owned(owner, `/learning/tasks/${id}`, taskSchema, { signal }),
  createTask: (owner: string, input: TaskInput, key: string) => createOwned(owner, '/learning/tasks', input, key),
  editTask: (owner: string, id: string, input: Schemas['EditTask']) => owned(owner, `/learning/tasks/${id}`, taskSchema, json('PUT', input)),
  changeStatus: (owner: string, id: string, input: ChangeTaskStatus) =>
    owned(owner, `/learning/tasks/${id}/status`, taskSchema, json('PATCH', input)),
  completions: (owner: string, id: string, before: number | undefined, signal?: AbortSignal) =>
    owned(owner, `/learning/tasks/${id}/completions${query({ before: before?.toString() })}`, completionPageSchema, { signal }),
}
