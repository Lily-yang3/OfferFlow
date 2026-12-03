import { z } from 'zod'
import type { components } from './schema'
import { interviewSchema, json, owned, query } from './client'

type Schemas = components['schemas']
export type Reminder = Schemas['Reminder']
export type ReminderSettings = Schemas['ReminderSettings']
export type NotificationItem = Schemas['Notification']

const uuid = z.uuid()
const time = z.iso.datetime({ offset: true })
const offset = z.union([z.literal(60), z.literal(1440)])
const reminder = z.object({
  id: uuid, offset_minutes: offset, due_at: time,
  state: z.enum(['PENDING', 'QUEUED', 'GENERATED', 'DISABLED', 'SUPERSEDED', 'INACTIVE', 'COALESCED', 'EXPIRED', 'FAILED']),
  version: z.int().nonnegative(), problem: z.enum(['DISPATCH_FAILED', 'EXECUTION_FAILED', 'INPUT_UNAVAILABLE', 'INVALID_RESULT']).nullable(),
  generated_at: time.nullable(), can_retry: z.boolean(),
}) satisfies z.ZodType<Reminder>
const settings = z.object({
  interview: interviewSchema, minutes: z.array(offset).max(2), version: z.int().nonnegative(), reminders: z.array(reminder).max(2),
}) satisfies z.ZodType<ReminderSettings>
const notification = z.object({
  id: uuid, application_id: uuid, interview_id: uuid.nullable(), event_id: uuid, company_name: z.string(), round_name: z.string(), event_title: z.string(),
  starts_at: time, due_at: time, offset_minutes: offset, created_at: time, read_at: time.nullable(),
  context: z.enum(['CURRENT', 'UPDATED', 'CANCELLED', 'COMPLETED', 'STARTED']),
}) satisfies z.ZodType<NotificationItem>
const page = z.object({ items: z.array(notification), next_cursor: z.string().nullable() }) satisfies z.ZodType<Schemas['NotificationPage']>
const unread = z.object({ unread_count: z.int().nonnegative(), checked_at: time }) satisfies z.ZodType<Schemas['UnreadNotifications']>
const settingPath = (application: string, interview: string) => `/applications/${application}/interviews/${interview}/reminders`

export const notificationsApi = {
  settings: (owner: string, application: string, interview: string, signal?: AbortSignal) =>
    owned(owner, settingPath(application, interview), settings, { signal }),
  save: (owner: string, application: string, interview: string, input: Schemas['ReminderSettingsInput']) =>
    owned(owner, settingPath(application, interview), settings, json('PUT', input)),
  retry: (owner: string, id: string, version: number, key: string) => {
    const init = json('POST', { version })
    const headers = new Headers(init.headers)
    headers.set('Idempotency-Key', key)
    return owned(owner, `/reminders/${id}/retry`, reminder, { ...init, headers })
  },
  list: (owner: string, unreadOnly: boolean, cursor: string, signal?: AbortSignal) =>
    owned(owner, `/notifications${query({ unread: unreadOnly ? 'true' : undefined, cursor })}`, page, { signal }),
  unread: (owner: string, signal?: AbortSignal) => owned(owner, '/notifications/unread-count', unread, { signal }),
  read: (owner: string, id: string) => owned(owner, `/notifications/${id}/read`, notification, { method: 'POST' }),
}
