// Core: the Listener and the router. For each thing the owner says:
// 1. Listener: was an agent called by name? ("Kabir, ..." / "hey Ira ...")
// 2. If not, which agent's job fits best (cheap keyword rules, no model).
// 3. Can it be answered with no model at all (time, date, who's here)?
// 4. Else the cheapest model tier that fits, under the agent's ceiling and
//    the day's budget. Over budget steps down; never up.
// The rules are deliberately simple and run in microseconds; task #175's
// decision model (Laya or whichever wins) can replace step 2 later.

import { type Role } from './permissions'
import { type Tier, TIERS, TIER_ESTIMATE_USD, minTier, tierRank } from './models'
import type { Persona } from './persona'

export type Route = {
  agent: Persona
  tier: Tier
  /** The words for the agent, with the wake name taken off */
  text: string
  /** How the decision was made, in plain words (shown in the GUI) */
  reasons: string[]
  /** Set when the turn needs no model */
  localReply?: string
  /** True when the agent was called by name */
  addressed: boolean
  /** Work for aos (the brain behind every voice), not something the voice answers alone */
  toAos?: boolean
}

export type RouteContext = {
  now: Date
  timeZone: string
  spentTodayUsd: number
  dailyBudgetUsd: number
}

const FILLER = new Set(['hey', 'hi', 'ok', 'okay', 'hello', 'yo', 'oi', 'arre', 'acha'])

function words(s: string): string[] {
  return s.toLowerCase().replace(/[^\p{L}\p{N}' ]+/gu, ' ').split(/\s+/).filter(Boolean)
}

// The voices are personalities only: aos does the work. A voice answers alone only small talk and
// trivial on-device actions; anything else is work and goes to aos (aos_ask).
const TRIVIAL = /^(?:(?:what(?:'s| is) the )?(?:time|date|day)\b|(?:set |start )?(?:a )?(?:timer|alarm)\b|(?:turn |switch )?(?:the )?(?:torch|flash ?light)\b|(?:play|pause|resume|stop|next|previous|skip)\b|(?:open)\b|(?:hi|hey|hello|thanks|thank you|good (?:morning|night|evening)|how are you|bye)\b)/i
const WORK = /\b(task|todo|remind|check|fix|build|deploy|setting|turn (?:on|off) calls|calls? (?:on|off)|email|mail|message|send|post|reply|draft|research|find|look up|search|schedule|meeting|call|approve|update|write|plan|review|status|lead|client|aos)\b/i

/** Work for aos rather than something the voice answers alone. */
export function needsAos(text: string): boolean {
  const t = text.trim()
  if (!t || TRIVIAL.test(t)) return false
  return WORK.test(t) || words(t).length > 12
}

/** Step 1: called by name in the first few words? */
export function addressed(text: string, agents: readonly Persona[]): { agent: Persona; rest: string } | null {
  const raw = text.trim()
  const tokens = raw.split(/\s+/)
  let i = 0
  while (i < tokens.length && FILLER.has(tokens[i]!.toLowerCase().replace(/[^\p{L}]/gu, ''))) i++
  for (let len = 2; len >= 1; len--) {
    const cand = tokens.slice(i, i + len).join(' ').toLowerCase().replace(/[^\p{L}\p{N}' ]+/gu, '').trim()
    if (!cand) continue
    const agent = agents.find((a) => a.wake.includes(cand))
    if (agent) {
      const rest = tokens.slice(i + len).join(' ').replace(/^[\s,.:;!?-]+/, '')
      return { agent, rest }
    }
  }
  return null
}

const ROLE_HINTS: Readonly<Record<Exclude<Role, 'listener'>, readonly string[]>> = {
  operator: [
    'task', 'tasks', 'todo', 'remind', 'reminder', 'agenda', 'today', 'tomorrow', 'schedule', 'calendar',
    'draft', 'email', 'mail', 'message', 'reply', 'follow', 'followup', 'approval', 'approvals', 'plan',
    'add', 'due', 'overdue', 'meeting', 'call', 'send', 'post', 'linkedin', 'outreach', 'lead', 'leads',
  ],
  buddy: [
    'feel', 'feeling', 'tired', 'stressed', 'stress', 'bored', 'sad', 'lonely', 'anxious', 'worried',
    'motivate', 'motivation', 'honestly', 'vent', 'talk', 'chat', 'mood', 'friend', 'yaar', 'bro',
    'confused', 'stuck', 'overwhelmed', 'excited', 'happy', 'proud', 'should', 'life',
  ],
  scout: [
    'what', 'who', 'when', 'where', 'which', 'define', 'meaning', 'mean', 'convert', 'capital', 'fact',
    'spell', 'translate', 'how', 'many', 'much', 'far', 'long', 'quick', 'lookup', 'look', 'tell',
  ],
}

// Some words are strong signals on their own and count double.
const STRONG: ReadonlySet<string> = new Set([
  'task', 'todo', 'remind', 'agenda', 'draft', 'approval', 'approvals', 'overdue',
  'feel', 'feeling', 'tired', 'stressed', 'sad', 'lonely', 'overwhelmed', 'vent',
  'define', 'meaning', 'convert', 'translate', 'capital', 'spell',
])

// Whole phrases that settle it more than single words do.
const PHRASES: Readonly<Record<Exclude<Role, 'listener'>, RegExp>> = {
  operator: /\b(what'?s on|my day|add (a |it )?(task|to)|remind me|follow up)\b/,
  buddy: /\b(how are you|how'?s it going|kaise ho|i feel|i'?m (so )?(tired|stressed|bored|sad|done)|need to talk)\b/,
  scout: /\b(what is|what are|who is|who was|how (many|much|far|long)|what does .+ mean)\b/,
}

/** Step 2: score each agent's role by keyword hits. */
export function byJob(text: string, agents: readonly Persona[]): { agent: Persona; score: number } {
  const ws = words(text)
  const lower = ws.join(' ')
  let best: { agent: Persona; score: number } = { agent: agents[0]!, score: 0 }
  for (const a of agents) {
    if (a.role === 'listener') continue
    const hints = ROLE_HINTS[a.role]
    let score = PHRASES[a.role].test(lower) ? 3 : 0
    for (const w of ws) if (hints.includes(w)) score += STRONG.has(w) ? 2 : 1
    if (score > best.score) best = { agent: a, score }
  }
  return best
}

/** Step 3: answers that need no model. */
export function localAnswer(text: string, agents: readonly Persona[], ctx: RouteContext): string | null {
  const t = ` ${words(text).join(' ')} `
  const fmt = (o: Intl.DateTimeFormatOptions) => new Intl.DateTimeFormat('en-IN', { ...o, timeZone: ctx.timeZone }).format(ctx.now)
  if (/ (what'?s|what is|tell me) the time /.test(t) || / what time is it /.test(t) || t.trim() === 'time') {
    const h = Number(fmt({ hour: 'numeric', hourCycle: 'h23' }))
    const m = fmt({ minute: '2-digit' }).padStart(2, '0')
    return `It's ${h % 12 || 12}:${m} ${h < 12 ? 'am' : 'pm'}.`
  }
  if (/ (what'?s|what is) (the )?(date|day) /.test(t) || / what day is (it|today) /.test(t) || / today'?s date /.test(t)) {
    // Built from parts: ICU versions differ on the comma after the weekday.
    return `It's ${fmt({ weekday: 'long' })}, ${fmt({ day: 'numeric' })} ${fmt({ month: 'long' })}.`
  }
  if (/ who('?s| is) (here|there|on) /.test(t) || / who are you all /.test(t) || / (list|show) (the )?cast /.test(t)) {
    const names = agents.filter((a) => a.role !== 'listener').map((a) => `${a.name} (${a.job || a.role})`)
    return `Here: ${names.join(', ')}. Say a name first to pick one.`
  }
  return null
}

const DEEP_WORDS = /\b(think (hard|deeply|it through)|deep dive|in depth|thorough(ly)?)\b/
const SMART_WORDS =
  /\b(plan|strategy|strategi[sz]e|analy[sz]e|analysis|compare|pros and cons|review|explain why|why (did|does|is|should)|write|draft|rewrite|outline|decide|trade ?offs?)\b/

/** Step 4a: how much model does this need? */
export function neededTier(text: string): { tier: Tier; why: string } {
  const t = text.toLowerCase()
  if (DEEP_WORDS.test(t)) return { tier: 'deep', why: 'asked for deep thinking' }
  if (SMART_WORDS.test(t)) return { tier: 'smart', why: 'needs reasoning or writing' }
  if (words(t).length > 45) return { tier: 'smart', why: 'long request' }
  return { tier: 'fast', why: 'short everyday request' }
}

/** Step 4b: fit under the ceiling and the budget; step down, never up. */
export function fitTier(want: Tier, ceiling: Tier, ctx: RouteContext): { tier: Tier; reasons: string[] } {
  const reasons: string[] = []
  let tier = minTier(want, ceiling)
  if (tier !== want) reasons.push(`capped at ${tier} by this agent's settings`)
  const left = ctx.dailyBudgetUsd - ctx.spentTodayUsd
  while (tier !== 'local' && TIER_ESTIMATE_USD[tier] > left) {
    tier = TIERS[tierRank(tier) - 1]!
    reasons.push(`stepped down to ${tier}: $${Math.max(0, left).toFixed(3)} left of today's $${ctx.dailyBudgetUsd} budget`)
  }
  return { tier, reasons }
}

export function route(text: string, agents: readonly Persona[], ctx: RouteContext): Route {
  const speakers = agents.filter((a) => a.role !== 'listener')
  if (speakers.length === 0) throw new Error('the cast has no agent that can talk')
  const reasons: string[] = []

  const called = addressed(text, speakers)
  let agent: Persona
  let body = text.trim()
  if (called) {
    agent = called.agent
    body = called.rest || text.trim()
    reasons.push(`you called ${agent.name} by name`)
  } else {
    const pick = byJob(text, speakers)
    agent = pick.score > 0 ? pick.agent : speakers[0]!
    reasons.push(pick.score > 0 ? `sounds like ${agent.name}'s job (${agent.job || agent.role})` : `no clear fit, ${agent.name} takes it`)
  }

  const local = localAnswer(body, agents, ctx)
  if (local) {
    reasons.push('answered on this machine, no model')
    return { agent, tier: 'local', text: body, reasons, localReply: local, addressed: Boolean(called) }
  }

  const need = neededTier(body)
  reasons.push(need.why)
  const fit = fitTier(need.tier, agent.maxTier, ctx)
  reasons.push(...fit.reasons)
  if (fit.tier === 'local') {
    return {
      agent,
      tier: 'local',
      text: body,
      reasons,
      localReply: `Today's budget of $${ctx.dailyBudgetUsd} is used up, so I can't think about that until tomorrow. Raise it in flavor.json if you want.`,
      addressed: Boolean(called),
    }
  }
  const toAos = needsAos(body)
  if (toAos) reasons.push('work: aos does it, the voice hands it over')
  return { agent, tier: fit.tier, text: body, reasons, addressed: Boolean(called), toAos }
}
