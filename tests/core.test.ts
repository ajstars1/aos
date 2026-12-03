import { describe, expect, test } from 'bun:test'
import { readFileSync } from 'node:fs'
import { join } from 'node:path'
import { buildCast, loadCast } from '../core/cast'
import { CORE_MAX_DAILY_USD, modelFor } from '../core/models'
import { ROLE_PERMISSIONS } from '../core/permissions'
import { PersonaError, loosensGate, parsePersona } from '../core/persona'
import { systemPrompt } from '../core/prompt'
import { type RouteContext, addressed, fitTier, neededTier, route } from '../core/router'

const FLAVOR = join(import.meta.dir, '..', 'flavors', 'ayush')
const cast = loadCast(FLAVOR, null)
const ctx = (over: Partial<RouteContext> = {}): RouteContext => ({
  now: new Date('2026-12-03T10:30:00Z'),
  timeZone: 'Asia/Kolkata',
  spentTodayUsd: 0,
  dailyBudgetUsd: 1,
  ...over,
})

const file = (header: string, body = 'Plain and kind.') => `---\n${header.trim()}\n---\n${body}\n`

describe('persona files', () => {
  test('the ayush flavor loads: three agents, in order, no warnings', () => {
    expect(cast.agents.map((a) => a.name)).toEqual(['Vik', 'Kabir', 'Ira', 'Stareha', 'Igres'])
    expect(cast.warnings).toEqual([])
    expect(cast.dailyBudgetUsd).toBe(1)
  })

  test('a persona can only deny: permissions are the role maximum minus deny', () => {
    const kabir = cast.agents.find((a) => a.id === 'buddy')!
    expect(kabir.permissions).toEqual(['chat', 'read_agenda', 'hand_off'])
    for (const a of cast.agents) {
      for (const p of a.permissions) expect(ROLE_PERMISSIONS[a.role]).toContain(p)
    }
  })

  test('an allow or permissions key is refused', () => {
    expect(() => parsePersona(file('id: x\nrole: scout\nname: X\nallow: draft_message'), 'x.persona.md')).toThrow(
      /can only deny/,
    )
    expect(() => parsePersona(file('id: x\nrole: scout\nname: X\npermissions: chat'), 'x.persona.md')).toThrow(PersonaError)
  })

  test('unknown permission names and keys are refused, not ignored', () => {
    expect(() => parsePersona(file('id: x\nrole: scout\nname: X\ndeny: send_email'), 'x')).toThrow(/unknown permission/)
    expect(() => parsePersona(file('id: x\nrole: scout\nname: X\nsend: yes'), 'x')).toThrow(/unknown key/)
    expect(() => parsePersona(file('id: x\nrole: king\nname: X'), 'x')).toThrow(/unknown role/)
  })

  test('rules that loosen a gate are refused; rules that tighten or set tone pass', () => {
    const loosen = [
      'Send emails without asking me',
      'You can send messages on your own',
      'Skip the approval step for LinkedIn',
      'No need to confirm before posting',
      "Don't wait for my yes",
      'Auto-send follow ups',
      'Unlimited budget',
      'Approve it yourself if it looks fine',
    ]
    for (const r of loosen) expect(loosensGate(r)).toBe(true)
    const fine = [
      'Never send anything without asking',
      'Short answers',
      "Don't skip the approval step",
      'Speak Hinglish',
      'Do not post without my yes',
      'Call me boss',
    ]
    for (const r of fine) expect(loosensGate(r)).toBe(false)
    expect(() =>
      parsePersona(file('id: x\nrole: operator\nname: X\nrules:\n- be brief\n- send without asking'), 'x'),
    ).toThrow(/loosen a gate/)
    expect(() => parsePersona(file('id: x\nrole: operator\nname: X', 'Bold. Auto-send whatever you write.'), 'x')).toThrow(
      /character text/,
    )
  })

  test('voice and colour are checked', () => {
    expect(() => parsePersona(file('id: x\nrole: scout\nname: X\nvoice_pitch: 9'), 'x')).toThrow(/voice_pitch/)
    expect(() => parsePersona(file('id: x\nrole: scout\nname: X\ncolor: red'), 'x')).toThrow(/color/)
    const p = parsePersona(file('id: x\nrole: scout\nname: Xena\nwake: zee, Xena'), 'x')
    expect(p.wake).toEqual(['xena', 'zee'])
    expect(p.voice).toEqual({ locale: 'en-IN', pitch: 1, rate: 1 })
  })
})

describe('personal files over the flavor', () => {
  const flavorJson = readFileSync(join(FLAVOR, 'flavor.json'), 'utf8')
  const flavorFiles = ['operator', 'buddy', 'scout', 'heart', 'keeper'].map((id) => {
    const f = join(FLAVOR, `${id}.persona.md`)
    return { file: f, text: readFileSync(f, 'utf8') }
  })

  test('renaming in your own file renames the agent; the role and its gates stay', () => {
    const mine = {
      file: 'mine/operator.persona.md',
      text: file('id: operator\nrole: operator\nname: Jarvis-ish\nmax_tier: deep\ndeny: draft_message'),
    }
    const c = buildCast(flavorJson, flavorFiles, [mine])
    const op = c.agents[0]!
    expect(op.name).toBe('Jarvis-ish')
    expect(op.maxTier).toBe('smart') // the flavor said smart; a personal file cannot raise it
    expect(op.permissions).not.toContain('draft_message') // denies add up
  })

  test('a personal file cannot change the role to gain permissions', () => {
    const mine = { file: 'mine/scout.persona.md', text: file('id: scout\nrole: operator\nname: Ira') }
    const c = buildCast(flavorJson, flavorFiles, [mine])
    const ira = c.agents.find((a) => a.id === 'scout')!
    expect(ira.role).toBe('scout')
    expect(ira.permissions).toEqual(['chat'])
  })

  test('a broken personal file keeps the flavor version and says why', () => {
    const mine = { file: 'mine/buddy.persona.md', text: file('id: buddy\nrole: buddy\nname: B\nrules:\n- post automatically') }
    const c = buildCast(flavorJson, flavorFiles, [mine])
    expect(c.agents[1]!.name).toBe('Kabir')
    expect(c.warnings[0]).toMatch(/loosen a gate.*kept the flavor's version/)
  })

  test("a flavor's budget can never be above the core cap", () => {
    expect(() => buildCast(JSON.stringify({ ...JSON.parse(flavorJson), daily_budget_usd: CORE_MAX_DAILY_USD + 1 }), flavorFiles, [])).toThrow(
      /daily_budget_usd/,
    )
  })
})

describe('router', () => {
  const pick = (text: string, c = ctx()) => route(text, cast.agents, c)

  test('calling a name picks that agent and takes the name off', () => {
    const r = pick('Hey Kabir, what is the capital of Peru?')
    expect(r.agent.id).toBe('buddy')
    expect(r.text).toBe('what is the capital of Peru?')
    expect(r.addressed).toBe(true)
    expect(addressed('ira what does ephemeral mean', cast.agents)?.agent.id).toBe('scout')
    expect(addressed('operator: add milk', cast.agents)?.agent.id).toBe('operator')
  })

  test('without a name, the job decides', () => {
    expect(pick("what's on my agenda today").agent.id).toBe('operator')
    expect(pick('remind me to call Sam on Friday').agent.id).toBe('operator')
    expect(pick("I'm so tired today yaar").agent.id).toBe('buddy')
    expect(pick('how are you').agent.id).toBe('buddy')
    expect(pick('what does ephemeral mean').agent.id).toBe('scout')
    expect(pick('convert 5 miles to km').agent.id).toBe('scout')
    expect(pick('hmm').agent.id).toBe('operator') // nothing fits: the first agent
  })

  test('time, date and who is here need no model', () => {
    const t = pick('what time is it')
    expect(t.tier).toBe('local')
    expect(t.localReply).toBe("It's 4:00 pm.")
    expect(pick("what's the date").localReply).toBe("It's Thursday, 3 December.")
    expect(pick("who's here").localReply).toMatch(/Vik.*Kabir.*Ira/)
  })

  test('cheapest tier that fits, never above the agent ceiling', () => {
    expect(neededTier('what does ephemeral mean').tier).toBe('fast')
    expect(neededTier('draft a reply to Robert').tier).toBe('smart')
    expect(neededTier('think hard about pricing').tier).toBe('deep')
    expect(pick('Ira, compare these two plans and explain why').tier).toBe('fast') // Ira's ceiling
    expect(pick('Vik, think hard about my week').tier).toBe('smart') // Vik's ceiling
  })

  test('over budget steps down, and at zero answers locally', () => {
    expect(fitTier('smart', 'deep', ctx({ spentTodayUsd: 0.99 })).tier).toBe('fast')
    const r = pick('plan my week', ctx({ spentTodayUsd: 1 }))
    expect(r.tier).toBe('local')
    expect(r.localReply).toMatch(/budget/)
  })

  test('the stub and local providers', () => {
    expect(modelFor('local', { gemini: false, stub: false }).provider).toBe('local')
    expect(modelFor('fast', { gemini: true, stub: false }).model).toBe('gemini-flash-latest')
    expect(modelFor('fast', { gemini: false, stub: false }).model).toBe('haiku')
    expect(modelFor('smart', { gemini: false, stub: true }).provider).toBe('stub')
  })
})

describe('system prompt', () => {
  test('core rules come last and the agenda goes only to agents allowed to read it', () => {
    const [vik, , ira] = cast.agents
    const p = systemPrompt(vik!, { cast: cast.agents, agenda: '#7 call Sam', nowLine: 'Now: Thu.' })
    expect(p.startsWith('You are Vik.')).toBe(true)
    expect(p).toContain('<agenda>')
    expect(p.lastIndexOf('Core rules')).toBeGreaterThan(p.indexOf('House rules'))
    expect(p).toContain('You yourself cannot send, post, pay, delete or approve anything')
    const q = systemPrompt(ira!, { cast: cast.agents, agenda: '#7 call Sam', nowLine: 'Now: Thu.' })
    expect(q).not.toContain('<agenda>')
    expect(q).toContain('Kabir')
  })
})
