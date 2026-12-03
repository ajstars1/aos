import { timingSafeEqual } from 'node:crypto'
import type { Server, ServerWebSocket } from 'bun'

// Gemini Live through the bridge: phone <-> /v1/live/ws <-> Gemini. The phone then only ever talks to
// the PC (home Wi-Fi, WARP or Tailscale), never to Google directly, which some networks and VPN setups
// can't resolve. The phone still brings the short-lived token the bridge minted for it at /v1/live;
// the bridge's own bearer token guards the socket, and the Gemini key never leaves the PC.

export const RELAY_PATH = '/v1/live/ws'
export const LIVE_URL =
  'wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService.BidiGenerateContentConstrained'

type Data = { access: string; up?: WebSocket; queue: Array<string | Uint8Array<ArrayBuffer>>; closed: boolean }

export type RelayDeps = {
  token: string
  /** Most relays open at once (a conversation each). */
  maxOpen?: number
  /** Where to connect upstream; tests point this at a local server. */
  upstream?: (access: string) => string
  log?: (line: string) => void
}

function same(a: string, b: string): boolean {
  const x = Buffer.from(a)
  const y = Buffer.from(b)
  return x.length === y.length && timingSafeEqual(x, y)
}

export function liveRelay(d: RelayDeps) {
  const maxOpen = d.maxOpen ?? 3
  const upstream = d.upstream ?? ((access: string) => `${LIVE_URL}?access_token=${encodeURIComponent(access)}`)
  const log = d.log ?? (() => {})
  let open = 0

  return {
    /** The upgrade for /v1/live/ws; a Response when refused, undefined when upgraded. */
    upgrade(req: Request, server: Server<Data>): Response | undefined {
      const m = /^Bearer (.+)$/.exec(req.headers.get('authorization') ?? '')
      if (!m || !same(m[1]!, d.token)) return Response.json({ error: 'unauthorized' }, { status: 401 })
      const access = new URL(req.url).searchParams.get('access_token') ?? ''
      if (!/^[\w./~+=-]{10,600}$/.test(access)) return Response.json({ error: 'bad_request', message: 'access_token from /v1/live is required' }, { status: 400 })
      if (open >= maxOpen) return Response.json({ error: 'rate_limited', message: `at most ${maxOpen} live talks at once` }, { status: 429 })
      const data: Data = { access, queue: [], closed: false }
      if (server.upgrade(req, { data })) return undefined
      return Response.json({ error: 'bad_request', message: 'expected a websocket' }, { status: 400 })
    },
    websocket: {
      idleTimeout: 300,
      maxPayloadLength: 4 * 1024 * 1024,
      open(ws: ServerWebSocket<Data>) {
        open++
        const t0 = performance.now()
        let first = true
        const up = new WebSocket(upstream(ws.data.access))
        up.binaryType = 'arraybuffer'
        ws.data.up = up
        up.addEventListener('open', () => {
          log(`live relay: Gemini socket open ${Math.round(performance.now() - t0)}ms`)
          for (const m of ws.data.queue) up.send(m)
          ws.data.queue = []
        })
        up.addEventListener('message', (e) => {
          if (first) { first = false; log(`live relay: first Gemini message ${Math.round(performance.now() - t0)}ms`) }
          if (!ws.data.closed) ws.send(e.data as string | ArrayBuffer)
        })
        up.addEventListener('close', (e) => {
          if (ws.data.closed) return
          ws.data.closed = true
          // Keep Gemini's code and reason: the phone shows them ("Prompted voices are not supported", ...).
          const code = e.code === 1000 || (e.code >= 3000 && e.code < 5000) || (e.code >= 1001 && e.code <= 1014 && ![1004, 1005, 1006].includes(e.code)) ? e.code : 1011
          ws.close(code, (e.reason || 'Gemini closed').slice(0, 120))
        })
        up.addEventListener('error', () => log('live relay: upstream error'))
      },
      message(ws: ServerWebSocket<Data>, msg: string | Buffer) {
        const up = ws.data.up
        const m = typeof msg === 'string' ? msg : new Uint8Array(msg.buffer.slice(msg.byteOffset, msg.byteOffset + msg.byteLength) as ArrayBuffer)
        if (up && up.readyState === WebSocket.OPEN) up.send(m)
        else if (ws.data.queue.length < 400) ws.data.queue.push(m)
      },
      close(ws: ServerWebSocket<Data>) {
        open = Math.max(0, open - 1)
        ws.data.closed = true
        const up = ws.data.up
        if (up && (up.readyState === WebSocket.OPEN || up.readyState === WebSocket.CONNECTING)) up.close(1000)
      },
    },
  }
}
