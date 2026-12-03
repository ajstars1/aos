// Conversation log on Discord, for tracking and testing: one message per conversation, edited as it
// grows (device, what was heard, what the agent said, aos tools, how it ended). Nothing is posted until
// the conversation has a real line, so sessions opened early and thrown away (false wakes) stay silent. Posts with the aos bot
// to one channel the owner picked. Never throws into a voice turn: logging failures only go to stderr.

export type VoiceLog = {
  start(session: string, line: string): void
  add(session: string, line: string): void
}

type Entry = { lines: string[]; messageId?: string; timer?: ReturnType<typeof setTimeout>; sending: Promise<void>; at: number }

const MAX = 1900
const EDIT_DELAY_MS = 1200

export function noLog(): VoiceLog {
  return { start() {}, add() {} }
}

/** Turns a line into safe Discord text: no mentions, no markdown links, one line. */
export function clean(text: string, max = 400): string {
  return text
    .replace(/\s+/g, ' ')
    .replace(/@/g, '@​')
    .replace(/`/g, "'")
    .trim()
    .slice(0, max)
}

export function discordLog(token: string, channel: string, fetchImpl: typeof fetch = fetch, warn: (s: string) => void = console.error): VoiceLog {
  const sessions = new Map<string, Entry>()
  const api = `https://discord.com/api/v10/channels/${channel}/messages`
  const headers = { authorization: `Bot ${token}`, 'content-type': 'application/json', 'user-agent': 'aos-voice (log, 1.0)' }

  const flush = (id: string) => {
    const e = sessions.get(id)
    if (!e) return
    e.sending = e.sending.then(async () => {
      let content = e.lines.join('\n')
      if (content.length > MAX) {
        // Too long for one message: freeze this one and continue in a new one.
        e.messageId = undefined
        e.lines = [e.lines[0]!, '…', ...e.lines.slice(-6)]
        content = e.lines.join('\n').slice(0, MAX)
      }
      try {
        const res = await fetchImpl(e.messageId ? `${api}/${e.messageId}` : api, {
          method: e.messageId ? 'PATCH' : 'POST',
          headers,
          body: JSON.stringify({ content, allowed_mentions: { parse: [] } }),
          signal: AbortSignal.timeout(10_000),
        })
        if (!res.ok) warn(`discord log: ${res.status}`)
        else if (!e.messageId) e.messageId = ((await res.json()) as { id?: string }).id
      } catch (err) {
        warn(`discord log: ${err instanceof Error ? err.message : String(err)}`)
      }
    })
  }

  const later = (id: string) => {
    const e = sessions.get(id)
    if (!e) return
    if (e.timer) clearTimeout(e.timer)
    e.timer = setTimeout(() => flush(id), EDIT_DELAY_MS)
  }

  return {
    start(session, line) {
      // Forget conversations older than a day.
      for (const [k, v] of sessions) if (Date.now() - v.at > 86_400_000) sessions.delete(k)
      sessions.set(session, { lines: [clean(line, 300)], sending: Promise.resolve(), at: Date.now() })
    },
    add(session, line) {
      const e = sessions.get(session)
      if (!e) return
      if (e.lines.length === 1 && line.startsWith('⏹️')) return // ended before anything happened
      e.lines.push(clean(line))
      later(session)
    },
  }
}
