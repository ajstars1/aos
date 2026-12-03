// Today's model spend, by local date, kept in a small JSON file so a restart
// does not reset the budget.

import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { dirname } from 'node:path'

export type SpendBook = {
  today(now: Date): number
  add(now: Date, usd: number): void
}

function dayKey(now: Date, timeZone: string): string {
  return new Intl.DateTimeFormat('en-CA', { timeZone, year: 'numeric', month: '2-digit', day: '2-digit' }).format(now)
}

export function memorySpend(timeZone: string): SpendBook {
  const days = new Map<string, number>()
  return {
    today: (now) => days.get(dayKey(now, timeZone)) ?? 0,
    add: (now, usd) => {
      const k = dayKey(now, timeZone)
      days.set(k, (days.get(k) ?? 0) + Math.max(0, usd))
    },
  }
}

export function fileSpend(path: string, timeZone: string): SpendBook {
  let state: { day: string; usd: number } = { day: '', usd: 0 }
  if (existsSync(path)) {
    try {
      const j = JSON.parse(readFileSync(path, 'utf8')) as { day?: unknown; usd?: unknown }
      if (typeof j.day === 'string' && typeof j.usd === 'number') state = { day: j.day, usd: j.usd }
    } catch {
      // a broken file starts the day at zero spent, which the budget still caps
    }
  }
  return {
    today: (now) => (state.day === dayKey(now, timeZone) ? state.usd : 0),
    add: (now, usd) => {
      const k = dayKey(now, timeZone)
      state = { day: k, usd: (state.day === k ? state.usd : 0) + Math.max(0, usd) }
      mkdirSync(dirname(path), { recursive: true })
      writeFileSync(path, JSON.stringify(state), { mode: 0o600 })
    },
  }
}
