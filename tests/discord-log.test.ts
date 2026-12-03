import { describe, expect, test } from 'bun:test'
import { clean, discordLog } from '../voice/discord-log'

describe('discord conversation log', () => {
  test('clean: no mentions, no code ticks, one line', () => {
    expect(clean('hi @everyone\n`x`')).toBe("hi @​everyone 'x'")
  })

  test('one message per conversation, edited as it grows, mentions off', async () => {
    const calls: Array<{ url: string; method: string; body: { content: string; allowed_mentions: unknown } }> = []
    const fake = (async (url: string, init: RequestInit) => {
      calls.push({ url, method: String(init.method), body: JSON.parse(String(init.body)) })
      return new Response(JSON.stringify({ id: '999' }), { status: 200 })
    }) as unknown as typeof fetch
    const log = discordLog('t', '123456789012345678', fake, () => {})
    log.start('abc', '🎙️ Friday · phone')
    log.start('early', '🎙️ Friday · phone') // opened early, never used
    log.add('early', '⏹️ quiet')
    await Bun.sleep(50)
    expect(calls.length).toBe(0)
    log.add('abc', '🗣️ what is on today')
    await Bun.sleep(1400)
    log.add('abc', '🤖 nothing today')
    await Bun.sleep(50)
    log.add('nope', 'ignored: unknown session')
    await Bun.sleep(1400)
    expect(calls.length).toBe(2)
    expect(calls.every((c) => !c.body.content.includes('quiet'))).toBe(true)
    expect(calls[0]!.method).toBe('POST')
    expect(calls[1]!.method).toBe('PATCH')
    expect(calls[1]!.url.endsWith('/messages/999')).toBe(true)
    expect(calls[1]!.body.content).toBe('🎙️ Friday · phone\n🗣️ what is on today\n🤖 nothing today')
    expect(calls[1]!.body.allowed_mentions).toEqual({ parse: [] })
  })
})
