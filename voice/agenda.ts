// Read-only: today's agenda from an aos MCP endpoint (tool `agenda`), cached
// for 5 minutes. Only ever calls the `agenda` tool; nothing that writes.

export type AgendaSource = () => Promise<string | undefined>

const CACHE_MS = 5 * 60_000
const MAX_CHARS = 3000

type RpcResult = { result?: { content?: Array<{ type?: string; text?: string }> }; error?: { message?: string } }

/** A streamable-HTTP MCP reply is either plain JSON or SSE `data:` lines. */
export function parseMcpReply(body: string, max = MAX_CHARS): string | undefined {
  const candidates = body.trim().startsWith('{')
    ? [body]
    : body.split('\n').filter((l) => l.startsWith('data:')).map((l) => l.slice(5).trim())
  for (const c of candidates) {
    try {
      const j = JSON.parse(c) as RpcResult
      const text = (j.result?.content ?? []).filter((p) => p.type === 'text').map((p) => p.text ?? '').join('\n').trim()
      if (text) return text.slice(0, max)
    } catch {
      // not this line
    }
  }
  return undefined
}

export function mcpAgenda(url: string, token: string, fetchImpl: typeof fetch = fetch): AgendaSource {
  let cached: { at: number; text: string | undefined } | null = null
  return async () => {
    if (cached && Date.now() - cached.at < CACHE_MS) return cached.text
    try {
      const res = await fetchImpl(url, {
        method: 'POST',
        headers: {
          authorization: `Bearer ${token}`,
          'content-type': 'application/json',
          accept: 'application/json, text/event-stream',
        },
        body: JSON.stringify({ jsonrpc: '2.0', id: 1, method: 'tools/call', params: { name: 'agenda', arguments: {} } }),
        signal: AbortSignal.timeout(10_000),
      })
      const text = res.ok ? parseMcpReply(await res.text()) : undefined
      cached = { at: Date.now(), text }
      return text
    } catch {
      cached = { at: Date.now(), text: undefined }
      return undefined
    }
  }
}
