// Phone settings that only the owner's tap can turn on. aos raises an approval of this exact shape:
//   channel "aos-cast", recipient "phone", draft first line "SETTING calls=on" (or "calls=off")
// and the bridge applies it when, and only when, he taps Approve on the phone (POST /v1/approval).
// Turning a setting off needs no approval. The file is private (0600).

import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { dirname } from 'node:path'

export type CastSettings = { calls: boolean }

export const SETTING_CHANNEL = 'aos-cast'
const LINE = /^SETTING (calls)=(on|off)\s*$/

/** The setting an approval asks for, if it is a cast setting approval. */
export function settingOf(a: { channel?: unknown; draft?: unknown }): { key: 'calls'; on: boolean } | null {
  if (a.channel !== SETTING_CHANNEL || typeof a.draft !== 'string') return null
  const m = LINE.exec(a.draft.split('\n')[0]!.trim())
  return m ? { key: 'calls', on: m[2] === 'on' } : null
}

export function castSettings(file: string) {
  const read = (): CastSettings => {
    try {
      const v = JSON.parse(readFileSync(file, 'utf8')) as Partial<CastSettings>
      return { calls: v.calls === true }
    } catch {
      return { calls: false }
    }
  }
  return {
    get: read,
    set(next: Partial<CastSettings>) {
      if (!existsSync(dirname(file))) mkdirSync(dirname(file), { recursive: true })
      writeFileSync(file, JSON.stringify({ ...read(), ...next }), { mode: 0o600 })
    },
  }
}

export type Settings = ReturnType<typeof castSettings>
