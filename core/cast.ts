// Core: a cast = a flavor's agents with the owner's personal files laid on top.

import { readdirSync, readFileSync, existsSync } from 'node:fs'
import { join } from 'node:path'
import { z } from 'zod'
import { CORE_MAX_DAILY_USD } from './models'
import { type Persona, PersonaError, overlay, parsePersona } from './persona'

export const FlavorSchema = z.object({
  name: z.string().min(1).max(40),
  maker: z.string().min(1).max(80),
  /** Persona ids in the cast, first = who answers when nobody is named and nothing else fits */
  agents: z.array(z.string().regex(/^[a-z][a-z0-9-]{0,31}$/)).min(1).max(8),
  daily_budget_usd: z.number().min(0).max(CORE_MAX_DAILY_USD),
})
export type Flavor = z.infer<typeof FlavorSchema>

export type Cast = {
  flavor: Flavor
  agents: Persona[]
  /** Daily spend cap in USD (flavor's, never above core's) */
  dailyBudgetUsd: number
  /** Files that were skipped, with why: shown to the owner, never silent */
  warnings: string[]
}

function personaFiles(dir: string): string[] {
  if (!existsSync(dir)) return []
  return readdirSync(dir).filter((f) => f.endsWith('.persona.md')).sort().map((f) => join(dir, f))
}

/** Pure part: build a cast from file texts. */
export function buildCast(
  flavorJson: string,
  flavorFiles: ReadonlyArray<{ file: string; text: string }>,
  personalFiles: ReadonlyArray<{ file: string; text: string }>,
): Cast {
  let parsed: unknown
  try {
    parsed = JSON.parse(flavorJson)
  } catch {
    throw new PersonaError('flavor.json', 'is not valid JSON')
  }
  const res = FlavorSchema.safeParse(parsed)
  if (!res.success) throw new PersonaError('flavor.json', res.error.issues.map((i) => `${i.path.join('.')}: ${i.message}`).join('; '))
  const flavor = res.data

  const base = new Map<string, Persona>()
  for (const f of flavorFiles) {
    const p = parsePersona(f.text, f.file) // a broken flavor file is the maker's bug: fail loudly
    if (base.has(p.id)) throw new PersonaError(f.file, `id "${p.id}" is used twice in the flavor`)
    base.set(p.id, p)
  }

  const warnings: string[] = []
  const mine = new Map<string, Persona>()
  for (const f of personalFiles) {
    try {
      const p = parsePersona(f.text, f.file)
      if (!base.has(p.id)) {
        warnings.push(`${f.file}: no agent "${p.id}" in flavor ${flavor.name}; skipped`)
        continue
      }
      mine.set(p.id, p)
    } catch (e) {
      // A person's typo must not take the assistant down: keep the flavor's version and say why.
      warnings.push(e instanceof Error ? `${e.message} (kept the flavor's version)` : String(e))
    }
  }

  const agents: Persona[] = []
  for (const id of flavor.agents) {
    const b = base.get(id)
    if (!b) throw new PersonaError('flavor.json', `agent "${id}" has no ${id}.persona.md`)
    const m = mine.get(id)
    agents.push(m ? overlay(b, m) : b)
  }

  const seen = new Map<string, string>()
  for (const a of agents) {
    for (const w of a.wake) {
      const other = seen.get(w)
      if (other && other !== a.id) warnings.push(`"${w}" wakes both ${other} and ${a.id}; ${other} wins`)
      else seen.set(w, a.id)
    }
  }

  return { flavor, agents, dailyBudgetUsd: Math.min(flavor.daily_budget_usd, CORE_MAX_DAILY_USD), warnings }
}

/** Load a flavor folder plus the owner's personal folder from disk. */
export function loadCast(flavorDir: string, personalDir: string | null): Cast {
  const read = (file: string) => ({ file, text: readFileSync(file, 'utf8') })
  return buildCast(
    readFileSync(join(flavorDir, 'flavor.json'), 'utf8'),
    personaFiles(flavorDir).map(read),
    personalDir ? personaFiles(personalDir).map(read) : [],
  )
}
