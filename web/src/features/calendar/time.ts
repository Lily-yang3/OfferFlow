const minute = 60_000
const hour = 60 * minute
const day = 24 * hour
const formatters = new Map<string, Intl.DateTimeFormat>()

export function validZone(zone: string): boolean {
  if (zone !== 'UTC' && !zone.includes('/')) return false
  try { formatter(zone); return true }
  catch (error) {
    if (error instanceof RangeError) return false
    throw error
  }
}

function formatter(zone: string) {
  let value = formatters.get(zone)
  if (!value) {
    value = new Intl.DateTimeFormat('en-CA', {
      timeZone: zone, calendar: 'iso8601', numberingSystem: 'latn',
      year: 'numeric', month: '2-digit', day: '2-digit', hour: '2-digit', minute: '2-digit', second: '2-digit', hourCycle: 'h23',
    })
    formatters.set(zone, value)
  }
  return value
}

function parts(instant: number, zone: string) {
  const values = Object.fromEntries(formatter(zone).formatToParts(instant).map((part) => [part.type, part.value]))
  return `${values.year.padStart(4, '0')}-${values.month}-${values.day}T${values.hour}:${values.minute}:${values.second}`
}

export function localDateTime(instant: string | number, zone: string): string {
  return parts(typeof instant === 'number' ? instant : Date.parse(instant), zone).slice(0, 16)
}

export function localDate(instant: string | number, zone: string): string {
  return localDateTime(instant, zone).slice(0, 10)
}

export function addDays(date: string, count: number): string {
  return new Date(Date.parse(`${date}T12:00:00Z`) + count * day).toISOString().slice(0, 10)
}

export function monday(date: string): string {
  const weekday = new Date(`${date}T12:00:00Z`).getUTCDay()
  return addDays(date, -(weekday + 6) % 7)
}

export type TimeChoice = { instant: string; offset: string; value: string }

// Round-trip candidate offsets rather than letting Date silently normalize a DST gap/fold.
export function timeChoices(local: string, zone: string): TimeChoice[] {
  if (!/^\d{4}-\d{2}-\d{2}T\d{2}:\d{2}$/.test(local) || !validZone(zone) || local < '1000-01-01T00:00') return []
  const wall = Date.parse(`${local}:00Z`)
  if (!Number.isFinite(wall) || new Date(wall).toISOString().slice(0, 16) !== local) return []
  const offsets = new Set<number>()
  for (let delta = -48; delta <= 48; delta += 6) {
    const sample = wall + delta * hour
    offsets.add(Date.parse(`${parts(sample, zone)}Z`) - sample)
  }
  return [...offsets].map((offset) => ({ offset, instant: wall - offset }))
    .filter(({ instant }) => parts(instant, zone) === `${local}:00`)
    .sort((first, second) => first.instant - second.instant)
    .map(({ offset, instant }) => {
      const seconds = Math.abs(offset) / 1000
      const digits = (value: number) => String(value).padStart(2, '0')
      const suffix = seconds % 60 ? `:${digits(seconds % 60)}` : ''
      const label = `${offset >= 0 ? '+' : '-'}${digits(Math.floor(seconds / 3600))}:${digits(Math.floor(seconds % 3600 / 60))}${suffix}`
      return { instant: new Date(instant).toISOString(), offset: label, value: `${local}:00${label}` }
    })
}

export function chooseTime(local: string, zone: string, offset: string, label: string): string {
  const choices = timeChoices(local, zone)
  if (!choices.length) throw new Error(`${label}不存在或格式不正确，请检查日期与夏令时。`)
  if (choices.length === 1) return choices[0].value
  const choice = choices.find((candidate) => candidate.offset === offset)
  if (!choice) throw new Error(`${label}因夏令时出现两次，请明确选择 UTC 偏移。`)
  return choice.value
}

export function offsetFor(instant: string, zone: string): string {
  return timeChoices(localDateTime(instant, zone), zone).find((choice) =>
    Date.parse(choice.instant) === Math.floor(Date.parse(instant) / minute) * minute)?.offset ?? ''
}

export function startOfDate(date: string, zone: string): string {
  // Some regions advance their clock at midnight or skip an entire civil date.
  for (let minutes = 0; minutes <= 24 * 60; minutes += 1) {
    const local = new Date(Date.parse(`${date}T00:00:00Z`) + minutes * minute).toISOString().slice(0, 16)
    const choices = timeChoices(local, zone)
    if (choices.length) return choices[0].instant
  }
  throw new Error('无法解析这个日期的时区边界，请选择其他日期。')
}

export function formatTime(instant: string, zone: string, withDate = true): string {
  return new Intl.DateTimeFormat('zh-CN', {
    timeZone: zone, ...(withDate ? { month: '2-digit', day: '2-digit' } : {}),
    hour: '2-digit', minute: '2-digit', hourCycle: 'h23',
  }).format(new Date(instant))
}

export function formatRange(start: string, end: string, zone: string): string {
  return `${formatTime(start, zone)} — ${formatTime(end, zone, localDate(start, zone) !== localDate(end, zone))}`
}
