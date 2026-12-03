import { describe, expect, test } from 'bun:test'
import { join } from 'node:path'
import { loadCast } from '../core/cast'
import { parseMcpReply } from '../voice/agenda'
import { type Deps, createApp } from '../voice/app'
import { type Provider, parseClaudeJson, stubProvider } from '../voice/providers'
import { memorySpend } from '../voice/spend'

const FLAVOR = join(import.meta.dir, '..', 'flavors', 'ayush')
const TOKEN = 'test-token-0123456789abcdefghij'

function app(over: Partial<Deps> = {}) {
  return createApp({
    token: TOKEN,
    loadCast: () => loadCast(FLAVOR, null),
    providers: { claude: stubProvider, stub: stubProvider },
    setup: { gemini: false, stub: true },
    spend: memorySpend('Asia/Kolkata'),
    timeZone: 'Asia/Kolkata',
    now: () => new Date('2026-12-03T10:30:00Z'),
    ...over,
  })
}

const turn = (a: ReturnType<typeof app>, text: unknown, token = TOKEN) =>
  a(
    new Request('http://x/v1/turn', {
      method: 'POST',
      headers: { authorization: `Bearer ${token}`, 'content-type': 'application/json' },
      body: JSON.stringify({ text }),
    }),
  )

async function lines(res: Response): Promise<Array<Record<string, unknown>>> {
  return (await res.text()).trim().split('\n').map((l) => JSON.parse(l) as Record<string, unknown>)
}

describe('voice bridge', () => {
  test('needs the token on every /v1 route, but the page and health are open', async () => {
    const a = app()
    expect((await turn(a, 'hi', 'wrong-token-0123456789abcdefgh')).status).toBe(401)
    expect((await a(new Request('http://x/v1/cast'))).status).toBe(401)
    expect((await a(new Request('http://x/'))).status).toBe(200)
    expect((await a(new Request('http://x/health'))).status).toBe(200)
  })

  test('streams the route first, then the reply', async () => {
    const out = await lines(await turn(app(), 'Kabir, how was the match?'))
    expect(out[0]).toMatchObject({ type: 'route', tier: 'fast', addressed: true })
    expect((out[0]!.agent as { name: string }).name).toBe('Kabir')
    expect(out[1]).toMatchObject({ type: 'reply' })
    expect(out[1]!.text).toContain('Kabir (stub-fast) heard: how was the match?')
  })

  test('local answers make no model call and cost nothing', async () => {
    let calls = 0
    const counting: Provider = async (c, s, u) => {
      calls++
      return stubProvider(c, s, u)
    }
    const out = await lines(await turn(app({ providers: { claude: counting, stub: counting } }), 'what time is it'))
    expect(out[0]).toMatchObject({ tier: 'local', model: 'rules' })
    expect(out[1]).toMatchObject({ text: "It's 4:00 pm.", costUsd: 0 })
    expect(calls).toBe(0)
  })

  test('spend is counted and the budget holds', async () => {
    const spend = memorySpend('Asia/Kolkata')
    const pricey: Provider = async () => ({ text: 'ok', costUsd: 0.6, ms: 1 })
    const a = app({ spend, setup: { gemini: false, stub: false }, providers: { claude: pricey, stub: pricey } })
    await lines(await turn(a, 'Vik, plan my week'))
    await lines(await turn(a, 'Vik, plan my week'))
    expect(spend.today(new Date('2026-12-03T10:30:00Z'))).toBeCloseTo(1.2)
    const out = await lines(await turn(a, 'Vik, plan my week'))
    expect(out[0]).toMatchObject({ tier: 'local' })
    expect(out[1]!.text).toMatch(/budget/)
  })

  test('a model error comes back as an error line, not a crash', async () => {
    const broken: Provider = async () => {
      throw new Error('claude took longer than 90 s')
    }
    const out = await lines(await turn(app({ providers: { claude: broken, stub: broken } }), 'Ira, what is pi'))
    expect(out[1]).toEqual({ type: 'error', message: 'claude took longer than 90 s' })
  })

  test('input is checked and turns are rate limited', async () => {
    const a = app({ rateLimit: 2 })
    expect((await turn(a, '')).status).toBe(400)
    expect((await turn(a, 'x'.repeat(1001))).status).toBe(400)
    expect((await turn(app(), 42)).status).toBe(400)
    const b = app({ rateLimit: 2 })
    await turn(b, 'one')
    await turn(b, 'two')
    expect((await turn(b, 'three')).status).toBe(429)
  })

  test('agenda reaches only agents allowed to read it', async () => {
    let seen = ''
    const spy: Provider = async (c, s, u) => {
      seen = s
      return stubProvider(c, s, u)
    }
    const a = app({ providers: { claude: spy, stub: spy }, agenda: async () => '#7 call Sam' })
    await lines(await turn(a, 'Vik, anything urgent?'))
    expect(seen).toContain('#7 call Sam')
    await lines(await turn(a, 'Ira, anything urgent?'))
    expect(seen).not.toContain('#7 call Sam')
  })

  test('cast endpoint lists agents with voice and budget', async () => {
    const res = await app()(new Request('http://x/v1/cast', { headers: { authorization: `Bearer ${TOKEN}` } }))
    const j = (await res.json()) as { agents: Array<{ name: string; voice: { pitch: number } }>; budget: { dailyUsd: number } }
    expect(j.agents.map((a) => a.name)).toEqual(['Vik', 'Kabir', 'Ira', 'Stareha', 'Igres'])
    expect(j.agents[2]!.voice.pitch).toBe(1.12)
    expect(j.budget.dailyUsd).toBe(1)
  })
})

describe('parsers', () => {
  test('claude json', () => {
    expect(parseClaudeJson('{"result":"hi","total_cost_usd":0.0002}')).toEqual({ text: 'hi', costUsd: 0.0002 })
    expect(() => parseClaudeJson('{"is_error":true,"result":"limit"}')).toThrow(/limit/)
    expect(() => parseClaudeJson('nope')).toThrow(/not JSON/)
  })
  test('mcp reply as json or sse', () => {
    const body = '{"jsonrpc":"2.0","id":1,"result":{"content":[{"type":"text","text":"Today: #7"}]}}'
    expect(parseMcpReply(body)).toBe('Today: #7')
    expect(parseMcpReply(`event: message\ndata: ${body}\n\n`)).toBe('Today: #7')
    expect(parseMcpReply('event: x\ndata: nope')).toBeUndefined()
  })
})

describe('gemini voice and live', () => {
  const fakeGemini = {
    speak: async (text: string) => new Uint8Array([82, 73, 70, 70, text.length]),
    liveToken: async (instruction: string) => ({ token: `auth_tokens/${instruction.length}`, model: 'live-x', expires: 'soon' }),
  }
  const post = (a: ReturnType<typeof app>, path: string, body: unknown) =>
    a(new Request(`http://x${path}`, { method: 'POST', headers: { authorization: `Bearer ${TOKEN}` }, body: JSON.stringify(body) }))

  test('off without a key: 503 with how to turn it on', async () => {
    const r = await post(app(), '/v1/speak', { text: 'hi' })
    expect(r.status).toBe(503)
    expect(((await r.json()) as { message: string }).message).toMatch(/GEMINI_STUDIO_KEY/)
  })

  test('speak returns wav audio', async () => {
    const r = await post(app({ gemini: fakeGemini }), '/v1/speak', { text: 'Yes, I am here', agent: 'buddy' })
    expect(r.headers.get('content-type')).toBe('audio/wav')
    expect(new Uint8Array(await r.arrayBuffer())[0]).toBe(82)
  })

  test('live token carries the persona and core rules, never tools that act', async () => {
    let seen = ''
    const g = { ...fakeGemini, liveToken: async (i: string) => ((seen = i), { token: 't', model: 'm', expires: 'e' }) }
    const r = await post(app({ gemini: g }), '/v1/live', {})
    const j = (await r.json()) as { token: string; agent: { name: string } }
    expect(j.agent.name).toBe('Vik')
    expect(seen).toContain('You are Vik.')
    expect(seen).toContain('You yourself cannot send, post, pay, delete or approve anything')
    expect(seen).toContain('end_conversation')
  })

  test('live config from the port: audio out, only the end tool', async () => {
    const { liveConfig } = await import('../voice/gemini')
    const c = liveConfig('x', 'Kore', 'Friday') as { tools: Array<{ functionDeclarations: Array<{ name: string }> }> }
    expect(c.tools[0]!.functionDeclarations.map((f) => f.name)).toEqual(['end_conversation'])
  })
})

describe('phone crash reports', () => {
  const send = (a: ReturnType<typeof app>, body: unknown, token = TOKEN) =>
    a(new Request('http://x/v1/crash', { method: 'POST', headers: { authorization: `Bearer ${token}` }, body: JSON.stringify(body) }))

  test('land in the bridge log, token required', async () => {
    const logged: string[] = []
    const a = app({ log: (l) => logged.push(l) })
    expect((await send(a, { text: 'x' }, 'wrong-token-0123456789abcdefgh')).status).toBe(401)
    expect((await send(a, { text: '' })).status).toBe(400)
    expect((await send(a, { text: 'CRASH in aos-live-out: IllegalStateException' })).status).toBe(200)
    expect(logged.some((l) => l.includes('phone crash report') && l.includes('IllegalStateException'))).toBe(true)
  })
})

describe('phone timing lines', () => {
  test('land in the bridge log on one line, token required', async () => {
    const logged: string[] = []
    const a = app({ log: (l) => logged.push(l) })
    const send = (body: unknown, token = TOKEN) => a(new Request('http://x/v1/timing', { method: 'POST', headers: { authorization: `Bearer ${token}` }, body: JSON.stringify(body) }))
    expect((await send({ text: 'x' }, 'wrong-token-0123456789abcdefgh')).status).toBe(401)
    expect((await send({ text: 'timing operator path=relay\nopen=300' })).status).toBe(200)
    expect(logged).toContain('phone timing operator path=relay open=300')
  })
})
