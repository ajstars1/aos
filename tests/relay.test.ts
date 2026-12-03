import { afterAll, describe, expect, it } from 'bun:test'
import { liveRelay, RELAY_PATH } from '../voice/relay'

// A stand-in for Gemini: echoes text, answers binary with binary, closes with 1007 on "bad".
const fake = Bun.serve<string | null>({
  port: 0,
  fetch: (req, server) => (server.upgrade(req, { data: new URL(req.url).searchParams.get('access_token') }) ? undefined : new Response('no', { status: 400 })),
  websocket: {
    open(ws) { ws.send(`hello ${ws.data}`) },
    message(ws, m) {
      if (m === 'bad') return ws.close(1007, 'Prompted voices are not supported by this model')
      ws.send(typeof m === 'string' ? `echo ${m}` : new Uint8Array(m))
    },
  },
})
const relay = liveRelay({ token: 'secret-token-123', upstream: (a) => `ws://127.0.0.1:${fake.port}/?access_token=${encodeURIComponent(a)}` })
const bridge = Bun.serve({ port: 0, fetch: (req, server) => relay.upgrade(req, server), websocket: relay.websocket })
const url = `ws://127.0.0.1:${bridge.port}${RELAY_PATH}?access_token=auth_tokens/abc123def`

afterAll(() => { bridge.stop(true); fake.stop(true) })

function connect(headers: Record<string, string>) {
  // Bun's WebSocket client accepts headers.
  return new WebSocket(url, { headers } as unknown as string[])
}

describe('live relay', () => {
  it('refuses without the bridge token', async () => {
    const r = await fetch(url.replace('ws://', 'http://'), { headers: { upgrade: 'websocket', connection: 'Upgrade', 'sec-websocket-key': 'x', 'sec-websocket-version': '13' } })
    expect(r.status).toBe(401)
  })

  it('needs the short-lived token', async () => {
    const r = await fetch(`http://127.0.0.1:${bridge.port}${RELAY_PATH}`, { headers: { authorization: 'Bearer secret-token-123' } })
    expect(r.status).toBe(400)
  })

  it('pipes both ways, queueing what comes before Gemini answers, and passes Gemini close reasons', async () => {
    const ws = connect({ authorization: 'Bearer secret-token-123' })
    ws.binaryType = 'arraybuffer'
    const got: string[] = []
    const closed = new Promise<{ code: number; reason: string }>((res) => ws.addEventListener('close', (e) => res({ code: e.code, reason: e.reason })))
    ws.addEventListener('message', (e) => {
      got.push(typeof e.data === 'string' ? e.data : `bin ${new Uint8Array(e.data as ArrayBuffer).join(',')}`)
      if (got.length === 3) ws.send('bad')
    })
    ws.addEventListener('open', () => { ws.send('setup'); ws.send(new Uint8Array([1, 2, 3])) })
    const c = await closed
    expect(got).toEqual(['hello auth_tokens/abc123def', 'echo setup', 'bin 1,2,3'])
    expect(c.code).toBe(1007)
    expect(c.reason).toContain('Prompted voices')
  })
})
