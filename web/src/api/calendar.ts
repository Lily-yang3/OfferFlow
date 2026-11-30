import { z } from 'zod'
import { json, owned } from './client'
import type { components } from './schema'

type Schemas = components['schemas']
export type CalendarEvent = Schemas['CalendarEvent']
export type Availability = Schemas['Availability']
export type CalendarSettings = Schemas['CalendarSettings']
export type EventInput = Schemas['EventInput']
export type WindowInput = Schemas['WindowInput']
export type CalendarData = Schemas['Calendar']
export type EventKind = Schemas['EventKind']

export const eventKinds: { value: EventKind; label: string }[] = [
  { value: 'INTERVIEW', label: '面试' },
  { value: 'EXAM', label: '笔试' },
  { value: 'COURSE', label: '课程' },
  { value: 'PREPARATION', label: '自主准备' },
  { value: 'OTHER', label: '其他事项' },
]
export const kindSchema = z.enum(['INTERVIEW', 'EXAM', 'COURSE', 'PREPARATION', 'OTHER'])
const timestamp = z.iso.datetime({ offset: true })
const version = z.int().nonnegative()
const status = z.enum(['SCHEDULED', 'CANCELLED'])
const settingsSchema = z.object({
  revision: version, time_zone: z.string(), time_zone_confirmed: z.boolean(),
}) satisfies z.ZodType<CalendarSettings>
const eventSchema = z.object({
  id: z.uuid(), title: z.string(), kind: kindSchema, status, starts_at: timestamp, ends_at: timestamp,
  time_zone: z.string(), application_id: z.uuid().nullable(), interview_id: z.uuid().nullable(),
  deadline_at: timestamp.nullable(), notes: z.string().nullable(), version, created_at: timestamp, updated_at: timestamp,
}) satisfies z.ZodType<CalendarEvent>
const windowSchema = z.object({
  id: z.uuid(), title: z.string(), starts_at: timestamp, ends_at: timestamp, time_zone: z.string(),
  status, version, created_at: timestamp, updated_at: timestamp,
}) satisfies z.ZodType<Availability>
const calendarSchema = z.object({
  settings: settingsSchema, events: z.array(eventSchema), availability: z.array(windowSchema),
}) satisfies z.ZodType<CalendarData>
const created = z.object({ id: z.uuid() })

function create(owner: string, path: string, input: EventInput | WindowInput, key: string) {
  const init = json('POST', input)
  const headers = new Headers(init.headers)
  headers.set('Idempotency-Key', key)
  return owned(owner, path, created, { ...init, headers })
}

export const calendarApi = {
  settings: (owner: string, signal?: AbortSignal) => owned(owner, '/calendar/settings', settingsSchema, { signal }),
  confirmZone: (owner: string, timeZone: string, revision: number) =>
    owned(owner, '/calendar/settings', settingsSchema, json('PUT', { time_zone: timeZone, revision })),
  list: (owner: string, from: string, to: string, signal?: AbortSignal) =>
    owned(owner, `/calendar?${new URLSearchParams({ from, to })}`, calendarSchema, { signal }),
  event: (owner: string, id: string, signal?: AbortSignal) => owned(owner, `/calendar/events/${id}`, eventSchema, { signal }),
  createEvent: (owner: string, input: EventInput, key: string) => create(owner, '/calendar/events', input, key),
  editEvent: (owner: string, id: string, event: EventInput, version: number) =>
    owned(owner, `/calendar/events/${id}`, eventSchema, json('PUT', { event, version })),
  cancelEvent: (owner: string, id: string, version: number) =>
    owned(owner, `/calendar/events/${id}/cancel`, eventSchema, json('POST', { version })),
  window: (owner: string, id: string, signal?: AbortSignal) => owned(owner, `/calendar/availability/${id}`, windowSchema, { signal }),
  createWindow: (owner: string, input: WindowInput, key: string) => create(owner, '/calendar/availability', input, key),
  editWindow: (owner: string, id: string, window: WindowInput, version: number) =>
    owned(owner, `/calendar/availability/${id}`, windowSchema, json('PUT', { window, version })),
  cancelWindow: (owner: string, id: string, version: number) =>
    owned(owner, `/calendar/availability/${id}/cancel`, windowSchema, json('POST', { version })),
}
