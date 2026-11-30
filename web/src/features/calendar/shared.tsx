import { useId } from 'react'
import type { QueryClient } from '@tanstack/react-query'
import { isCurrentUser } from '../../session'
import { timeChoices } from './time'

export async function refreshCalendar(cache: QueryClient, owner: string) {
  if (!isCurrentUser(owner)) return
  await Promise.all(['calendar', 'calendar-settings', 'calendar-event', 'calendar-round', 'calendar-applications', 'interviews', 'application', 'applications',
    'learning-task', 'learning-tasks', 'calendar-agenda', 'overview'].map((name) =>
    cache.invalidateQueries({ queryKey: [name, owner] })))
}

export function TimeZoneField({ value, onChange }: { value: string; onChange: (value: string) => void }) {
  const id = useId()
  return <div className="form-stack">
    <label htmlFor={id}>时区</label>
    <input id={id} value={value} onChange={(event) => onChange(event.target.value)} list={`${id}-zones`}
      aria-describedby={`${id}-hint`} maxLength={64} autoComplete="off" />
    <datalist id={`${id}-zones`}>
      {['Asia/Shanghai', 'UTC', 'Asia/Tokyo', 'Asia/Kolkata', 'America/New_York', 'America/Los_Angeles',
        'Europe/London', 'Europe/Berlin', 'Australia/Sydney', 'Pacific/Auckland'].map((zone) => <option key={zone} value={zone} />)}
    </datalist>
    <span id={`${id}-hint`} className="field-hint">输入 IANA 时区。开始、结束与截止时间都按此时区解释。</span>
  </div>
}

export function OffsetChoice({ local, zone, label, value, onChange }: {
  local: string; zone: string; label: string; value: string; onChange: (value: string) => void
}) {
  const choices = timeChoices(local, zone)
  if (choices.length < 2) return null
  return <label className="offset-choice">{label}的 UTC 偏移（此时刻出现两次）
    <select value={value} onChange={(event) => onChange(event.target.value)}>
      <option value="">请选择具体时刻</option>
      {choices.map((choice, index) => <option key={choice.offset} value={choice.offset}>
        第 {index + 1} 次 · UTC{choice.offset}
      </option>)}
    </select>
  </label>
}
