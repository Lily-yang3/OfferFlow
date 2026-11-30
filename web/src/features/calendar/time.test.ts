import { describe, expect, it } from 'vitest'
import { addDays, chooseTime, instantMilliseconds, localDate, monday, offsetFor, startOfDate, timeChoices } from './time'

describe('explicit calendar time conversion', () => {
  it('converts Shanghai instants across a UTC date boundary without shifting date-only navigation', () => {
    const choices = timeChoices('2026-12-02T00:30', 'Asia/Shanghai')
    expect(choices).toEqual([{ instant: '2026-12-01T16:30:00.000Z', offset: '+08:00', value: '2026-12-02T00:30:00+08:00' }])
    expect(localDate(choices[0].instant, 'Asia/Shanghai')).toBe('2026-12-02')
    expect(monday('2026-12-02')).toBe('2026-11-30')
    expect(addDays('2026-12-31', 1)).toBe('2027-01-01')
  })

  it('rejects a spring gap and an impossible calendar date instead of silently normalizing them', () => {
    expect(timeChoices('2026-03-08T02:30', 'America/New_York')).toEqual([])
    expect(timeChoices('2026-02-30T10:00', 'UTC')).toEqual([])
    expect(() => chooseTime('2026-03-08T02:30', 'America/New_York', '', '开始时间')).toThrow('不存在')
  })

  it('requires the user to choose one of two autumn occurrences', () => {
    const choices = timeChoices('2026-11-01T01:30', 'America/New_York')
    expect(choices.map((choice) => choice.instant)).toEqual(['2026-11-01T05:30:00.000Z', '2026-11-01T06:30:00.000Z'])
    expect(() => chooseTime('2026-11-01T01:30', 'America/New_York', '', '开始时间')).toThrow('明确选择')
    expect(chooseTime('2026-11-01T01:30', 'America/New_York', '-05:00', '开始时间')).toBe('2026-11-01T01:30:00-05:00')
  })

  it('also handles a half-hour DST fold instead of assuming every shift is one hour', () => {
    expect(timeChoices('2026-04-05T01:45', 'Australia/Lord_Howe').map((choice) => choice.offset)).toEqual(['+11:00', '+10:30'])
  })

  it('builds a seven-civil-day week across DST rather than adding 168 UTC hours', () => {
    const start = startOfDate('2026-03-02', 'America/New_York')
    const end = startOfDate('2026-03-09', 'America/New_York')
    expect((Date.parse(end) - Date.parse(start)) / 3_600_000).toBe(167)
    expect(startOfDate('2026-11-02', 'America/New_York')).toBe('2026-11-02T05:00:00.000Z')
  })

  it('preserves microseconds for unchanged fields and parses historical offsets with seconds', () => {
    const original = { instant: '2026-11-01T06:30:15.123456Z', zone: 'America/New_York' }
    expect(offsetFor(original.instant, original.zone)).toBe('-05:00')
    expect(chooseTime('2026-11-01T01:30', original.zone, '-05:00', '开始时间', original))
      .toBe('2026-11-01T01:30:15.123456-05:00')
    expect(chooseTime('2026-11-01T01:45', original.zone, '-04:00', '开始时间', original))
      .toBe('2026-11-01T01:45:00-04:00')
    const historical = timeChoices('1880-01-01T09:00', 'America/New_York')[0]
    expect(historical.offset).toBe('-04:56:02')
    expect(instantMilliseconds(historical.value)).toBe(Date.parse(historical.instant))
    expect(localDate(historical.value, 'America/New_York')).toBe('1880-01-01')
  })
})
