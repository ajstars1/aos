// Core: model tiers, their rough cost, and the budget rule. A flavor or a
// person may lower the ceiling or the daily budget, never raise them above
// the core caps below.

export const TIERS = ['local', 'fast', 'smart', 'deep'] as const
export type Tier = (typeof TIERS)[number]

export function isTier(x: string): x is Tier {
  return (TIERS as readonly string[]).includes(x)
}

export function tierRank(t: Tier): number {
  return TIERS.indexOf(t)
}

export function minTier(a: Tier, b: Tier): Tier {
  return tierRank(a) <= tierRank(b) ? a : b
}

/** Estimated USD for one short voice turn, used to plan before a call. Real cost replaces it after. */
export const TIER_ESTIMATE_USD: Readonly<Record<Tier, number>> = {
  local: 0,
  fast: 0.002,
  smart: 0.03,
  deep: 0.15,
}

/** Hard caps no flavor or persona can exceed. */
export const CORE_MAX_DAILY_USD = 5
export const CORE_MAX_TIER: Tier = 'deep'

export type ModelChoice = {
  tier: Tier
  provider: 'local' | 'claude' | 'gemini' | 'stub'
  model: string
}

export type ProviderSetup = {
  /** Gemini API key present: the fast tier uses Gemini Flash, else Claude Haiku. */
  gemini: boolean
  /** Use the stub provider for every tier (tests, dry runs). */
  stub: boolean
}

export function modelFor(tier: Tier, setup: ProviderSetup): ModelChoice {
  if (tier === 'local') return { tier, provider: 'local', model: 'rules' }
  if (setup.stub) return { tier, provider: 'stub', model: `stub-${tier}` }
  if (tier === 'fast') {
    return setup.gemini
      ? { tier, provider: 'gemini', model: 'gemini-flash-latest' }
      : { tier, provider: 'claude', model: 'haiku' }
  }
  if (tier === 'smart') return { tier, provider: 'claude', model: 'sonnet' }
  return { tier, provider: 'claude', model: 'opus' }
}
