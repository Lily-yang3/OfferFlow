import { z } from 'zod'
import { owned, stageSchema } from './client'
import type { components } from './schema'

export type Overview = components['schemas']['Overview']
const timestamp = z.iso.datetime({ offset: true })
const count = z.int().nonnegative()
const schema = z.object({
  generated_at: timestamp, time_zone: z.string(), time_zone_confirmed: z.boolean(), date: z.iso.date(),
  today_start: timestamp, today_end: timestamp, upcoming_end: timestamp,
  total_applications: count, stages: z.array(z.object({ stage: stageSchema, count })),
  today_events: count, upcoming_interviews: count, follow_ups: count, open_tasks: count,
}) satisfies z.ZodType<Overview>

export const overviewApi = { overview: (owner: string, signal?: AbortSignal) => owned(owner, '/overview', schema, { signal }) }
