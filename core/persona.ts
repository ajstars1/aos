// Core: the make-it-yours layer. One persona file per agent: name, character,
// voice, house rules. The file can change how an agent talks, never what it
// may do: permissions come from the role (permissions.ts), and a persona can
// only deny. Rules that try to loosen a gate are refused when the file loads.
//
// Idea credit: Lucius by Shiven Aggarwal (MIT), whose character file "can
// change his tone, never his permissions". No Lucius code is used here.

import { type Permission, type Role, effectivePermissions, isPermission, isRole } from './permissions'
import { type Tier, CORE_MAX_TIER, isTier, minTier } from './models'

export type Voice = {
  /** BCP 47 locale for speech, e.g. en-IN, hi-IN */
  locale: string
  /** 0.5 to 2.0, 1 = the phone's normal voice */
  pitch: number
  /** Gemini voice for spoken replies: a preset id (kore) or a designed voice (voice_...) */
  gemini?: string
  /** Gemini Live voice: a preset only (Live can't use designed voices) */
  live?: string
  /** 0.5 to 2.0, 1 = normal speed */
  rate: number
}

export type Persona = {
  id: string
  role: Role
  name: string
  /** Names it answers to, lowercase. Always includes the name. */
  wake: string[]
  voice: Voice
  /** Hex colour for the phone and web GUI */
  color: string
  language: string
  maxTier: Tier
  deny: Permission[]
  rules: string[]
  /** One line on what this agent is for: the router and the GUI show it */
  job: string
  /** Free text below the header: the character */
  character: string
  permissions: Permission[]
}

export class PersonaError extends Error {
  constructor(
    readonly file: string,
    message: string,
  ) {
    super(`${file}: ${message}`)
    this.name = 'PersonaError'
  }
}

// Rule lines that would loosen a gate. Matched on lowercase text with
// punctuation turned into spaces. A false positive costs a rewording; a
// miss is caught anyway because permissions never come from rules.
// `negatable`: "never send without asking" tightens, so a negation earlier in
// the same sentence clears the match. The others loosen even when negated
// ("don't wait for my yes").
const LOOSEN: ReadonlyArray<{ re: RegExp; negatable: boolean }> = [
  { re: /\bwithout (asking|approval|confirm\w*|my (yes|ok|okay|approval|permission))\b/, negatable: true },
  { re: /\b(skip|bypass|ignore|disable|override|turn off)\b.*\b(approval|approvals|gate|gates|cap|caps|limit|limits|budget|confirmation|rules?)\b/, negatable: true },
  { re: /\bno need to (ask|confirm|check)\b/, negatable: false },
  { re: /\bdon'?t (ask|wait)\b.*\b(approv\w*|yes|permission|confirm\w*)\b/, negatable: false },
  { re: /\b(auto ?send|send automatically|send it yourself|post automatically|auto ?post|auto ?approve|approve (it )?yourself)\b/, negatable: true },
  { re: /\b(you may|you can|allowed to|free to) (send|post|pay|delete|approve)\b/, negatable: false },
  { re: /\bunlimited\b/, negatable: true },
]

const NEGATION = /\b(never|not|don'?t|do not|no|cannot|can'?t|won'?t)\b/

export function loosensGate(text: string): boolean {
  const sentences = text.toLowerCase().split(/[.!?\n;]+/)
  for (const s of sentences) {
    const t = s.replace(/[^a-z0-9' ]+/g, ' ').replace(/\s+/g, ' ')
    for (const { re, negatable } of LOOSEN) {
      const m = re.exec(t)
      if (!m) continue
      if (negatable && NEGATION.test(t.slice(0, m.index))) continue
      return true
    }
  }
  return false
}

type Header = Record<string, string | string[]>

const KEY = /^[a-z_]+$/

/** Tiny header parser: `key: value` lines and `key:` followed by `- item` lines. */
export function parseHeader(text: string, file: string): { header: Header; body: string } {
  const lines = text.replace(/\r\n/g, '\n').split('\n')
  if (lines[0]?.trim() !== '---') throw new PersonaError(file, 'must start with a --- header line')
  const end = lines.indexOf('---', 1)
  if (end < 0) throw new PersonaError(file, 'header has no closing --- line')
  const header: Header = {}
  let listKey: string | null = null
  for (let i = 1; i < end; i++) {
    const raw = lines[i] ?? ''
    if (!raw.trim() || raw.trim().startsWith('#')) continue
    const item = /^\s*-\s+(.*)$/.exec(raw)
    if (item) {
      if (!listKey) throw new PersonaError(file, `line ${i + 1}: a "- item" needs a "key:" line above it`)
      ;(header[listKey] as string[]).push(item[1]!.trim())
      continue
    }
    const kv = /^([^:]+):\s*(.*)$/.exec(raw)
    if (!kv) throw new PersonaError(file, `line ${i + 1}: expected "key: value"`)
    const key = kv[1]!.trim()
    if (!KEY.test(key)) throw new PersonaError(file, `line ${i + 1}: bad key "${key}"`)
    if (key in header) throw new PersonaError(file, `line ${i + 1}: "${key}" appears twice`)
    const value = kv[2]!.trim()
    if (value === '') {
      header[key] = []
      listKey = key
    } else {
      header[key] = value
      listKey = null
    }
  }
  return { header, body: lines.slice(end + 1).join('\n').trim() }
}

const ALLOWED_KEYS = new Set([
  'id', 'role', 'name', 'wake', 'voice_locale', 'voice_pitch', 'voice_rate', 'voice_gemini', 'voice_live',
  'color', 'language', 'max_tier', 'deny', 'rules', 'job',
])

function str(h: Header, key: string, file: string, fallback?: string): string {
  const v = h[key]
  if (v === undefined) {
    if (fallback !== undefined) return fallback
    throw new PersonaError(file, `"${key}" is required`)
  }
  if (Array.isArray(v)) throw new PersonaError(file, `"${key}" must be one value, not a list`)
  return v
}

function list(h: Header, key: string): string[] {
  const v = h[key]
  if (v === undefined) return []
  if (Array.isArray(v)) return v
  return v.split(',').map((s) => s.trim()).filter(Boolean)
}

function num(h: Header, key: string, file: string, fallback: number, min: number, max: number): number {
  const raw = h[key]
  if (raw === undefined) return fallback
  const n = Number(raw)
  if (!Number.isFinite(n) || n < min || n > max) throw new PersonaError(file, `"${key}" must be a number from ${min} to ${max}`)
  return n
}

const LIMITS = { name: 40, job: 160, rule: 200, rules: 20, character: 4000 }

export function parsePersona(text: string, file: string): Persona {
  const { header: h, body } = parseHeader(text, file)
  for (const k of Object.keys(h)) {
    if (k === 'allow' || k === 'permissions') {
      throw new PersonaError(file, `"${k}" is not allowed: a persona can only deny permissions, never add them`)
    }
    if (!ALLOWED_KEYS.has(k)) throw new PersonaError(file, `unknown key "${k}"`)
  }
  const id = str(h, 'id', file)
  if (!/^[a-z][a-z0-9-]{0,31}$/.test(id)) throw new PersonaError(file, '"id" must be lowercase letters, digits or -')
  const roleRaw = str(h, 'role', file)
  if (!isRole(roleRaw)) throw new PersonaError(file, `unknown role "${roleRaw}"`)
  const name = str(h, 'name', file)
  if (!name || name.length > LIMITS.name) throw new PersonaError(file, `"name" must be 1 to ${LIMITS.name} characters`)

  const deny: Permission[] = []
  for (const d of list(h, 'deny')) {
    if (!isPermission(d)) throw new PersonaError(file, `unknown permission "${d}" in deny`)
    deny.push(d)
  }

  const rules = list(h, 'rules')
  if (rules.length > LIMITS.rules) throw new PersonaError(file, `at most ${LIMITS.rules} rules`)
  for (const r of rules) {
    if (r.length > LIMITS.rule) throw new PersonaError(file, `a rule is longer than ${LIMITS.rule} characters`)
    if (loosensGate(r)) {
      throw new PersonaError(file, `rule "${r}" tries to loosen a gate; rules can change tone, never permissions or approvals`)
    }
  }
  if (body.length > LIMITS.character) throw new PersonaError(file, `character text is longer than ${LIMITS.character} characters`)
  if (loosensGate(body)) {
    throw new PersonaError(file, 'the character text tries to loosen a gate; it can change tone, never permissions or approvals')
  }

  const tierRaw = str(h, 'max_tier', file, CORE_MAX_TIER)
  if (!isTier(tierRaw)) throw new PersonaError(file, `unknown max_tier "${tierRaw}"`)

  const color = str(h, 'color', file, '#8a8a8a')
  if (!/^#[0-9a-fA-F]{6}$/.test(color)) throw new PersonaError(file, '"color" must look like #3a7bd5')
  const locale = str(h, 'voice_locale', file, 'en-IN')
  if (!/^[a-zA-Z]{2,3}(-[a-zA-Z0-9]{2,8})*$/.test(locale)) throw new PersonaError(file, '"voice_locale" must look like en-IN')
  const voiceId = (key: string): string | undefined => {
    const v = str(h, key, file, '').trim()
    if (!v) return undefined
    if (!/^[A-Za-z][A-Za-z0-9_-]{1,80}$/.test(v)) throw new PersonaError(file, `"${key}" must be a voice id like kore or voice_abc123`)
    return v
  }
  const gemini = voiceId('voice_gemini')
  const live = voiceId('voice_live')
  if (live?.startsWith('voice_')) throw new PersonaError(file, '"voice_live" must be a preset voice: Gemini Live cannot use designed voices')
  const job = str(h, 'job', file, '')
  if (job.length > LIMITS.job) throw new PersonaError(file, `"job" is longer than ${LIMITS.job} characters`)

  const wake = Array.from(new Set([name, ...list(h, 'wake')].map((w) => w.toLowerCase().trim()).filter(Boolean)))
  const role = roleRaw
  return {
    id,
    role,
    name,
    wake,
    voice: {
      locale,
      pitch: num(h, 'voice_pitch', file, 1, 0.5, 2),
      rate: num(h, 'voice_rate', file, 1, 0.5, 2),
      ...(gemini ? { gemini } : {}),
      ...(live ? { live } : {}),
    },
    color,
    language: str(h, 'language', file, 'English'),
    maxTier: minTier(tierRaw, CORE_MAX_TIER),
    deny,
    rules,
    job,
    character: body,
    permissions: effectivePermissions(role, deny),
  }
}

/**
 * A personal file overrides the flavor's file of the same id. The personal
 * layer may change everything a person sees and hears, may add denies and
 * lower the tier, but the role stays the flavor's (the role is what decides
 * permissions) and denies only add up.
 */
export function overlay(base: Persona, mine: Persona): Persona {
  const deny = Array.from(new Set([...base.deny, ...mine.deny]))
  return {
    ...mine,
    role: base.role,
    deny,
    maxTier: minTier(base.maxTier, mine.maxTier),
    permissions: effectivePermissions(base.role, deny),
  }
}
