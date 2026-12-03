// The voice bridge as a plain fetch handler, so tests can call it directly.
// The phone (or the web page) sends text it heard; the bridge routes it to an
// agent and a model tier, then streams two NDJSON lines back: the route at
// once (so the GUI can show who is answering), then the reply.

import { randomBytes, timingSafeEqual } from 'node:crypto'
import { z } from 'zod'
import { type Cast } from '../core/cast'
import { type ProviderSetup, modelFor } from '../core/models'
import { systemPrompt } from '../core/prompt'
import { route } from '../core/router'
import type { AgendaSource } from './agenda'
import type { Provider } from './providers'
import type { SpendBook } from './spend'
import { PAGE_HTML } from './page'
import { type Gemini, liveInstruction } from './gemini'
import { type AosCall, declarations, runTool } from './aos'
import { CALLS_OFF_WAYS, PHONE_WAYS, phoneDeclarations } from './phone'
import { type AosHand, HAND_TOOLS } from './hand'
import { unbackedClaim } from './claims'
import { checkins } from './checkin'
import { type Settings, settingOf } from './settings'
import { board, closeTask, decide, voiceLines } from './board'
import { dayMemory } from './memory'
import { noLog, type VoiceLog } from './discord-log'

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
  /** Gemini voice and live talk, when GEMINI_STUDIO_KEY is set */
  gemini?: Gemini
  /** aos tools for live voices (buddy-level access), when AOS_AGENDA_ENV points at the aos MCP */
  aos?: AosCall
  /** Conversation log (Discord), for tracking and testing */
  voiceLog?: VoiceLog
  /** Where today's conversation memory is kept (0600); none = in memory only */
  memoryFile?: string
  /** Friday's direct line to the main aos agent */
  hand?: AosHand
  /** Stareha's spoken check-ins (local times like "13:30"), handed to a free phone */
  checkin?: { slots: string[]; file: string }
  /** Phone settings only his tap on an approval turns on */
  settings?: Settings
  /** The owner's own aos access for the app's board (adds approval_decide); never handed to a voice */
  owner?: AosCall
}

const TurnBody = z.object({ text: z.string().trim().min(1).max(1000) })
const SpeakBody = z.object({ text: z.string().trim().min(1).max(1500), agent: z.string().max(32).optional() })
const Device = z.string().trim().max(24).regex(/^[\w .-]*$/).optional()
const LiveBody = z.object({ agent: z.string().max(32).optional(), device: Device })
const Session = z.string().regex(/^[a-f0-9]{12}$/)
const LogBody = z.object({ session: Session, kind: z.enum(['heard', 'said', 'end', 'error', 'tool']), text: z.string().max(1500) })
const CrashBody = z.object({ text: z.string().min(1).max(8000) })
const TaskBody = z.object({ id: z.number().int().positive(), action: z.enum(['done', 'skip']) })
const DecideBody = z.object({ id: z.number().int().positive(), decision: z.enum(['approved', 'rejected']), by: z.enum(['tap', 'voice']).default('tap') })
const ToolBody = z.object({ agent: z.string().max(32).optional(), name: z.string().max(40), args: z.record(z.string(), z.unknown()).default({}), session: Session.optional(), typed: z.boolean().optional() })

function safeEqual(a: string, b: string): boolean {
  const x = Buffer.from(a)
  const y = Buffer.from(b)
  return x.length === y.length && timingSafeEqual(x, y)
}

function json(status: number, body: unknown): Response {
  return new Response(JSON.stringify(body), { status, headers: { 'content-type': 'application/json' } })
}

type Pending = { id: number; channel: string; recipient: string; draft: string }
async function pendingApprovals(owner: AosCall): Promise<Pending[]> {
  const v: unknown = JSON.parse(await owner('approval_list', { status: 'pending' }))
  const list = Array.isArray(v) ? v : []
  return list
    .filter((a): a is Record<string, unknown> => typeof a === 'object' && a !== null && typeof (a as { id?: unknown }).id === 'number')
    .map((a) => ({ id: a.id as number, channel: String(a.channel ?? ''), recipient: String(a.recipient ?? ''), draft: String(a.draft ?? '') }))
}

export function createApp(deps: Deps): (req: Request) => Promise<Response> {
  const now = deps.now ?? (() => new Date())
  const limit = deps.rateLimit ?? 30
  const hits: number[] = []
  const log = deps.log ?? (() => {})
  const lines = voiceLines()
  const checkinsFor = deps.checkin ? checkins({ ...deps.checkin, timeZone: deps.timeZone, owner: deps.owner, voice: () => lines.recent() }) : undefined
  const memory = dayMemory(deps.timeZone, deps.memoryFile)
  // session -> agent, and the half turn waiting for its other half (phone/PC report heard, then said)
  const sessions = new Map<string, { agent: string; heard: string; results: string[] }>()
  const dlog = deps.voiceLog ?? noLog()
  // Voice turns go to Discord and to the app's log screen.
  const vlog = {
    start(session: string, line: string) { dlog.start(session, line); lines.add(line) },
    add(session: string, line: string) { dlog.add(session, line); lines.add(line) },
  }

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
          gemini: Boolean(deps.gemini),
          budget: { dailyUsd: cast.dailyBudgetUsd, spentTodayUsd: deps.spend.today(now()) },
        })
      }

      const limited = () => {
        const t = Date.now()
        while (hits.length && t - hits[0]! > 60_000) hits.shift()
        if (hits.length >= limit) return true
        hits.push(t)
        return false
      }

      if (req.method === 'POST' && url.pathname === '/v1/timing') {
        // One conversation's latency marks from the phone (see the app's Timing): into the bridge log.
        if (limited()) return json(429, { error: 'rate_limited' })
        let raw: unknown
        try {
          raw = await req.json()
        } catch {
          return json(400, { error: 'bad_json' })
        }
        const b = CrashBody.safeParse(raw)
        if (!b.success || b.data.text.length > 2000) return json(400, { error: 'bad_request' })
        log(`phone ${b.data.text.replace(/\s+/g, ' ')}`)
        return json(200, { ok: true })
      }
      if (req.method === 'POST' && url.pathname === '/v1/crash') {
        // The phone's crash or caught-failure trace (no adb away from home): into the bridge log, one line each.
        if (limited()) return json(429, { error: 'rate_limited' })
        let raw: unknown
        try {
          raw = await req.json()
        } catch {
          return json(400, { error: 'bad_json' })
        }
        const b = CrashBody.safeParse(raw)
        if (!b.success) return json(400, { error: 'bad_request' })
        log(`phone crash report:\n${b.data.text.replace(/\r/g, '')}`)
        return json(200, { ok: true })
      }
      if (req.method === 'POST' && url.pathname === '/v1/log') {
        let raw: unknown
        try {
          raw = await req.json()
        } catch {
          return json(400, { error: 'bad_json' })
        }
        const b = LogBody.safeParse(raw)
        if (!b.success) return json(400, { error: 'bad_request' })
        const sess = sessions.get(b.data.session)
        if (sess && b.data.kind === 'heard') sess.heard = b.data.text
        // phone tools log "name {args}: result"; keep the result for the claim check
        if (sess && b.data.kind === 'tool') sess.results.push(b.data.text.replace(/^[^:]*\}: /, ''))
        let correct: string | null = null
        if (sess && b.data.kind === 'said') {
          memory.add(sess.agent, sess.heard, b.data.text, now())
          sess.heard = ''
          correct = unbackedClaim(b.data.text, sess.results)
        }
        const icon = { heard: '🗣️', said: '🤖', end: '⏹️', error: '⚠️', tool: '📱' }[b.data.kind]
        vlog.add(b.data.session, `${icon} ${b.data.text}`)
        if (correct) {
          vlog.add(b.data.session, '⚠️ claimed an action no tool backed: correction sent')
          log(`claim check ${b.data.session}: unbacked claim`)
        }
        return json(200, correct ? { ok: true, correct } : { ok: true })
      }
      if (req.method === 'GET' && url.pathname === '/v1/board') {
        if (!deps.owner) return json(503, { error: 'aos_not_connected' })
        return json(200, await board(deps.owner, lines))
      }
      if (req.method === 'POST' && url.pathname === '/v1/task') {
        if (!deps.owner) return json(503, { error: 'aos_not_connected' })
        if (limited()) return json(429, { error: 'rate_limited' })
        let raw: unknown
        try {
          raw = await req.json()
        } catch {
          return json(400, { error: 'bad_json' })
        }
        const b = TaskBody.safeParse(raw)
        if (!b.success) return json(400, { error: 'bad_request' })
        try {
          const text = await closeTask(deps.owner, b.data.id, b.data.action === 'skip')
          lines.add(`✅ task #${b.data.id} ${b.data.action === 'skip' ? 'skipped' : 'done'} (tap in the app)`)
          return json(200, { text })
        } catch (e) {
          return json(502, { error: e instanceof Error ? e.message : 'aos_failed' })
        }
      }
      // The phone's 15 s check: pending approvals, plus aos answers to a voice hand-off he hasn't heard yet.
      if (req.method === 'GET' && url.pathname === '/v1/inbox') {
        try {
          const [approvals, answer] = await Promise.all([
            deps.owner ? pendingApprovals(deps.owner).catch(() => []) : Promise.resolve([]),
            deps.hand ? deps.hand.unread().catch(() => null) : Promise.resolve(null),
          ])
          if (answer) lines.add(`↩️ aos answer queued for the phone (${answer.agent})`)
          // A check-in only goes to a phone that says it is free (screen on, no call, no media, no conversation).
          const checkin = !answer && url.searchParams.get('free') === '1' && checkinsFor ? await checkinsFor.take().catch(() => null) : null
          if (checkin) lines.add(`💬 check-in started (${checkin.agent})`)
          return json(200, { approvals, answer, checkin })
        } catch (e) {
          return json(502, { error: e instanceof Error ? e.message : 'aos_failed' })
        }
      }
      if (req.method === 'GET' && url.pathname === '/v1/approvals') {
        if (!deps.owner) return json(503, { error: 'aos_not_connected' })
        try {
          return json(200, { approvals: await pendingApprovals(deps.owner) })
        } catch (e) {
          return json(502, { error: e instanceof Error ? e.message : 'aos_failed' })
        }
      }
      if (req.method === 'POST' && url.pathname === '/v1/approval') {
        if (!deps.owner) return json(503, { error: 'aos_not_connected' })
        if (limited()) return json(429, { error: 'rate_limited' })
        let raw: unknown
        try {
          raw = await req.json()
        } catch {
          return json(400, { error: 'bad_json' })
        }
        const b = DecideBody.safeParse(raw)
        if (!b.success) return json(400, { error: 'bad_request' })
        try {
          const pending = await pendingApprovals(deps.owner)
          const asked = pending.find((a) => a.id === b.data.id)
          const text = await decide(deps.owner, b.data.id, b.data.decision)
          const how = b.data.by === 'voice' ? 'by voice (his words + voiceprint, checked on the phone)' : 'by tap'
          log(`approval ${b.data.id} ${b.data.decision} ${how}`)
          lines.add(`✋ approval #${b.data.id} ${b.data.decision} ${how}`)
          // A cast setting (calls on/off) is applied here, by his tap, and nowhere else.
          const setting = asked ? settingOf(asked) : null
          let applied = ''
          if (setting && b.data.decision === 'approved' && deps.settings) {
            deps.settings.set({ [setting.key]: setting.on })
            applied = `Calls are ${setting.on ? 'on' : 'off'} now.`
            log(`setting ${setting.key}=${setting.on ? 'on' : 'off'} applied by the owner's tap on #${b.data.id}`)
          }
          await deps.hand?.notify(`[approval] Ayush ${b.data.decision} #${b.data.id} on his phone ${b.data.by === 'voice' ? 'by voice' : 'by tap'}.${applied ? ` ${applied}` : ''} If it was yours, carry on (or stop) and tell him in the DM, starting with "↩️".`)
          return json(200, { text, applied })
        } catch (e) {
          return json(502, { error: e instanceof Error ? e.message : 'aos_failed' })
        }
      }
      if (req.method === 'POST' && url.pathname === '/v1/tool') {
        if (limited()) return json(429, { error: 'rate_limited', message: `at most ${limit} calls a minute` })
        let raw: unknown
        try {
          raw = await req.json()
        } catch {
          return json(400, { error: 'bad_json' })
        }
        const b = ToolBody.safeParse(raw)
        if (!b.success) return json(400, { error: 'bad_request' })
        const cast = deps.loadCast()
        const agent = cast.agents.find((a) => a.id === b.data.agent) ?? cast.agents.find((a) => a.role !== 'listener')!
        const hand = deps.hand && agent.permissions.includes('hand_off') && HAND_TOOLS.some((t) => t.name === b.data.name) ? deps.hand : undefined
        const out = hand
          ? { ok: true as const, text: await hand.run(b.data.name, b.data.args, b.data.typed !== false /* only a live voice session that says typed:false */, agent.id) }
          : await runTool(deps.aos, agent.permissions, b.data.name, b.data.args)
        log(`tool ${agent.id} ${b.data.name} ${out.ok ? 'ok' : out.error}`)
        if (b.data.session) {
          const shown = Object.entries(b.data.args).map(([k, v]) => `${k}=${JSON.stringify(v)}`).join(' ')
          vlog.add(b.data.session, `🔧 ${b.data.name}${shown ? ` ${shown}` : ''}: ${out.ok ? out.text.replace(/\s+/g, ' ').slice(0, 140) : out.error}`)
          if (out.ok) sessions.get(b.data.session)?.results.push(out.text)
        }
        return out.ok ? json(200, { text: out.text }) : json(out.status, { error: out.error })
      }
      if (req.method === 'POST' && (url.pathname === '/v1/speak' || url.pathname === '/v1/live')) {
        if (!deps.gemini) return json(503, { error: 'no_gemini', message: 'Gemini voice is off: set GEMINI_STUDIO_KEY in ~/.config/aos/cast.env' })
        if (limited()) return json(429, { error: 'rate_limited', message: `at most ${limit} calls a minute` })
        let raw: unknown
        try {
          raw = await req.json()
        } catch {
          return json(400, { error: 'bad_json' })
        }
        const cast = deps.loadCast()
        const pickAgent = (id?: string) => cast.agents.find((a) => a.id === id) ?? cast.agents.find((a) => a.role !== 'listener')!
        if (url.pathname === '/v1/speak') {
          const b = SpeakBody.safeParse(raw)
          if (!b.success) return json(400, { error: 'bad_request', message: 'text must be 1 to 1500 characters' })
          const t0 = performance.now()
          const wav = await deps.gemini.speak(b.data.text, pickAgent(b.data.agent))
          log(`speak ${b.data.agent ?? '-'} ${b.data.text.length} chars ${Math.round(performance.now() - t0)}ms`)
          if (!wav) return json(400, { error: 'nothing_to_say' })
          return new Response(new Blob([new Uint8Array(wav)]), { headers: { 'content-type': 'audio/wav', 'cache-control': 'no-store' } })
        }
        const b = LiveBody.safeParse(raw)
        if (!b.success) return json(400, { error: 'bad_request' })
        const agent = pickAgent(b.data.agent)
        const at = now()
        const sys = systemPrompt(agent, {
          cast: cast.agents,
          agenda: agent.permissions.includes('read_agenda') && deps.agenda ? await deps.agenda() : undefined,
          nowLine: `The owner's local time (${deps.timeZone}) when this conversation began: ${new Intl.DateTimeFormat('en-IN', { dateStyle: 'full', timeStyle: 'short', timeZone: deps.timeZone }).format(at)}. For the time or date, always count from this; never use UTC or any other zone.`,
        })
        const earlier = memory.recall(agent.id, at)
        // An aos answer that came while he was away: read it first.
        const missed = deps.hand && agent.permissions.includes('hand_off') ? await deps.hand.unread().catch(() => null) : null
        const aosTools = deps.aos ? declarations(agent.permissions) : []
        const calls = deps.settings?.get().calls ?? false
        const phone = phoneDeclarations(agent.permissions, b.data.device, calls)
        const handTools = deps.hand && agent.permissions.includes('hand_off') ? [...HAND_TOOLS] : []
        const tools = [...aosTools, ...handTools, ...phone]
        const instruction = liveInstruction(sys, aosTools.length > 0) + (phone.length ? `\n${PHONE_WAYS}${calls ? '' : `\n${CALLS_OFF_WAYS}`}` : '') + (earlier ? `\n\n${earlier}` : '') + (missed ? `\n\naos answered his earlier request while he was away. Start this conversation by reading it to him, briefly, in your own words: "${missed.text.replace(/"/g, "'")}"` : '')
        const t0 = performance.now()
        const s = await deps.gemini.liveToken(instruction, agent, at, tools)
        log(`live ${agent.id} ${s.model} mint ${Math.round(performance.now() - t0)}ms (request ${Math.round(performance.now() - at.getTime())}ms)`)
        const session = randomBytes(6).toString('hex')
        sessions.set(session, { agent: agent.id, heard: '', results: calls ? ['Calls are on now (set when this conversation began).'] : [] })
        if (sessions.size > 200) sessions.delete(sessions.keys().next().value!)
        const clock = new Intl.DateTimeFormat('en-IN', { timeStyle: 'short', timeZone: deps.timeZone }).format(at)
        vlog.start(session, `🎙️ **${agent.name}** · ${b.data.device || 'device'} · ${clock} · ${s.model}${aosTools.length ? ' · aos tools on' : ''}${phone.length ? ' · phone control on' : ''}`)
        return json(200, { ...s, agent: publicAgent(agent), session, calls })
      }

      if (req.method === 'POST' && url.pathname === '/v1/turn') {
        if (limited()) return json(429, { error: 'rate_limited', message: `at most ${limit} turns a minute` })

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
                const earlier = memory.recall(r.agent.id, at)
                const noHand = r.toAos && r.agent.permissions.includes('hand_off')
                  ? "\n\nThis is work for aos, and in this text turn you have no aos_ask tool. Tell him in one sentence to say it to you by voice on the phone (you'll hand it to aos), or to tell aos in Discord. Never say you passed it on."
                  : ''
                const out = await provider(choice, (earlier ? `${sys}\n\n${earlier}` : sys) + noHand, r.text)
                text = out.text
                memory.add(r.agent.id, r.text, text, at)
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
