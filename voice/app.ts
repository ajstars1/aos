// The voice bridge as a plain fetch handler, so tests can call it directly.
// The phone (or the web page) sends text it heard; the bridge routes it to an
// agent and a model tier, then streams two NDJSON lines back: the route at
// once (so the GUI can show who is answering), then the reply.

import { timingSafeEqual } from 'node:crypto'
import { z } from 'zod'
import { type Cast } from '../core/cast'
import { type ProviderSetup, modelFor } from '../core/models'
import { systemPrompt } from '../core/prompt'
import { route } from '../core/router'
import type { AgendaSource } from './agenda'
import type { Provider } from './providers'
import type { SpendBook } from './spend'
import { PAGE_HTML } from './page'

export type Deps = {
  token: string
  loadCast: () => Cast
  providers: { claude: Provider; gemini?: Provider; stub: Provider }
  setup: ProviderSetup
  spend: SpendBook
  agenda?: AgendaSource
  timeZone: string
  now?: () => Date
  /** Turns per minute, all callers together */
  rateLimit?: number
  log?: (line: string) => void
}

const TurnBody = z.object({ text: z.string().trim().min(1).max(1000) })

function safeEqual(a: string, b: string): boolean {
  const x = Buffer.from(a)
  const y = Buffer.from(b)
  return x.length === y.length && timingSafeEqual(x, y)
}

function json(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } })
}

export function createApp(deps: Deps): (req: Request) => Promise<Response> {
  const now = deps.now ?? (() => new Date())
  const limit = deps.rateLimit ?? 30
  const hits: number[] = []
  const log = deps.log ?? (() => {})

  const authed = (req: Request) => {
    const h = req.headers.get('authorization') ?? ''
    const m = /^Bearer (.+)$/.exec(h)
    return Boolean(m && safeEqual(m[1]!, deps.token))
  }

  const publicAgent = (a: Cast['agents'][number]) => ({
    id: a.id, name: a.name, role: a.role, job: a.job, color: a.color, voice: a.voice,
    permissions: a.permissions, maxTier: a.maxTier,
  })

  return async (req) => {
    const url = new URL(req.url)
    try {
      if (req.method === 'GET' && url.pathname === '/') {
        return new Response(PAGE_HTML, { headers: { 'content-type': 'text/html; charset=utf-8' } })
      }
      if (req.method === 'GET' && url.pathname === '/health') return json(200, { ok: true })
      if (!url.pathname.startsWith('/v1/')) return json(404, { error: 'not_found' })
      if (!authed(req)) return json(401, { error: 'unauthorized' })

      if (req.method === 'GET' && url.pathname === '/v1/cast') {
        const cast = deps.loadCast()
        return json(200, {
          flavor: cast.flavor.name,
          maker: cast.flavor.maker,
          agents: cast.agents.filter((a) => a.role !== 'listener').map(publicAgent),
          warnings: cast.warnings,
          budget: { dailyUsd: cast.dailyBudgetUsd, spentTodayUsd: deps.spend.today(now()) },
        })
      }

      if (req.method === 'POST' && url.pathname === '/v1/turn') {
        const t = Date.now()
        while (hits.length && t - hits[0]! > 60_000) hits.shift()
        if (hits.length >= limit) return json(429, { error: 'rate_limited', message: `at most ${limit} turns a minute` })
        hits.push(t)

        let raw: unknown
        try {
          raw = await req.json()
        } catch {
          return json(400, { error: 'bad_json' })
        }
        const body = TurnBody.safeParse(raw)
        if (!body.success) return json(400, { error: 'bad_request', message: 'text must be 1 to 1000 characters' })

        const cast = deps.loadCast()
        const at = now()
        const r = route(body.data.text, cast.agents, {
          now: at,
          timeZone: deps.timeZone,
          spentTodayUsd: deps.spend.today(at),
          dailyBudgetUsd: cast.dailyBudgetUsd,
        })
        const choice = modelFor(r.tier, deps.setup)

        const enc = new TextEncoder()
        const stream = new ReadableStream<Uint8Array>({
          async start(ctrl) {
            const send = (o: unknown) => ctrl.enqueue(enc.encode(`${JSON.stringify(o)}\n`))
            send({
              type: 'route',
              agent: publicAgent(r.agent),
              tier: r.tier,
              model: choice.model,
              provider: choice.provider,
              reasons: r.reasons,
              addressed: r.addressed,
              heard: body.data.text,
            })
            try {
              let text: string
              let costUsd = 0
              let ms = 0
              if (r.localReply !== undefined) {
                text = r.localReply
              } else {
                const agenda = r.agent.permissions.includes('read_agenda') && deps.agenda ? await deps.agenda() : undefined
                const sys = systemPrompt(r.agent, {
                  cast: cast.agents,
                  agenda,
                  nowLine: `Now: ${new Intl.DateTimeFormat('en-IN', { dateStyle: 'full', timeStyle: 'short', timeZone: deps.timeZone }).format(at)}.`,
                })
                const provider =
                  choice.provider === 'gemini' && deps.providers.gemini
                    ? deps.providers.gemini
                    : choice.provider === 'stub'
                      ? deps.providers.stub
                      : deps.providers.claude
                const out = await provider(choice, sys, r.text)
                text = out.text
                costUsd = out.costUsd
                ms = out.ms
                deps.spend.add(at, costUsd)
              }
              log(`${r.agent.id} ${r.tier}/${choice.model} $${costUsd.toFixed(4)} ${ms}ms`)
              send({ type: 'reply', text, costUsd, ms, spentTodayUsd: deps.spend.today(at) })
            } catch (e) {
              log(`error ${e instanceof Error ? e.message : String(e)}`)
              send({ type: 'error', message: e instanceof Error ? e.message : 'something went wrong' })
            } finally {
              ctrl.close()
            }
          },
        })
        return new Response(stream, { headers: { 'content-type': 'application/x-ndjson', 'cache-control': 'no-store' } })
      }
      return json(404, { error: 'not_found' })
    } catch (e) {
      log(`error ${e instanceof Error ? e.message : String(e)}`)
      return json(500, { error: 'server_error', message: e instanceof Error ? e.message : 'error' })
    }
  }
}
