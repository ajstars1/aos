import { describe, expect, test } from 'bun:test'
import { declarations, mcpCaller, runTool, toolsFor } from '../voice/aos'
import { liveConfig, liveVoiceFor, voiceFor } from '../voice/gemini'
import { parsePersona } from '../core/persona'

const calls: Array<{ tool: string; args: Record<string, unknown> }> = []
const fake = async (tool: string, args: Record<string, unknown>) => {
  calls.push({ tool, args })
  return `ran ${tool}`
}

describe('voice tools over aos', () => {
  test('buddy-level only: reads plus add task, gated by permissions', () => {
    expect(toolsFor(['chat']).length).toBe(0)
    expect(toolsFor(['chat', 'read_agenda']).map((t) => t.name)).not.toContain('aos_add_task')
    expect(toolsFor(['chat', 'read_agenda', 'add_task']).map((t) => t.name)).toContain('aos_add_task')
    for (const d of declarations(['chat', 'read_agenda', 'add_task', 'draft_message'])) {
      expect(String(d.name)).toMatch(/^aos_(agenda|tasks|runs|activity|drafts|add_task|task_done)$/)
    }
  })

  test('a call the agent lacks is refused before aos', async () => {
    calls.length = 0
    const r = await runTool(fake, ['chat', 'read_agenda'], 'aos_add_task', { title: 'call the vet' })
    expect(r).toEqual({ ok: false, status: 403, error: 'not_allowed' })
    expect(calls.length).toBe(0)
    expect((await runTool(fake, ['chat'], 'approval_decide', {})).ok).toBe(false)
  })

  test('add task is always for Ayush, never auto, with only safe fields', async () => {
    calls.length = 0
    const r = await runTool(fake, ['add_task'], 'aos_add_task', { title: 'Call the vet', auto: true, owner: 'claude', prompt: 'rm -rf', kind: 'send' })
    expect(r.ok).toBe(true)
    expect(calls[0]).toEqual({ tool: 'task_add', args: { title: 'Call the vet', owner: 'ayush', kind: 'task', auto: false, source: 'aos voice' } })
    expect((await runTool(fake, ['add_task'], 'aos_add_task', { title: 'x' })).ok).toBe(false) // too short
  })

  test('task done: by id only, never skipped, refused without add_task', async () => {
    calls.length = 0
    expect((await runTool(fake, ['read_agenda'], 'aos_task_done', { id: 14 })).ok).toBe(false)
    expect((await runTool(fake, ['add_task'], 'aos_task_done', { id: 14, skipped: true })).ok).toBe(true)
    expect(calls[0]).toEqual({ tool: 'task_done', args: { id: 14, note: '(marked done by voice)' } })
    expect((await runTool(fake, ['add_task'], 'aos_task_done', { id: 'all' })).ok).toBe(false)
  })

  test('without aos connected it says so', async () => {
    expect(await runTool(undefined, ['read_agenda'], 'aos_agenda', {})).toEqual({ ok: false, status: 503, error: 'aos_not_connected' })
  })

  test('the MCP caller refuses tools outside the allow-list', async () => {
    const call = mcpCaller('http://x', 't', (async () => new Response('{}')) as unknown as typeof fetch)
    await expect(call('approval_decide', {})).rejects.toThrow('not allowed')
    await expect(call('task_delete', {})).rejects.toThrow('not allowed')
  })

  test('live config carries end plus the given tools', () => {
    const c = liveConfig('x', 'Kore', 'Friday', declarations(['read_agenda'])) as { tools: Array<{ functionDeclarations: Array<{ name: string }> }> }
    expect(c.tools[0]!.functionDeclarations.map((f) => f.name)).toEqual(['end_conversation', 'aos_agenda', 'aos_tasks', 'aos_runs', 'aos_activity', 'aos_drafts'])
  })
})

describe('persona Gemini voices', () => {
  const file = (extra: string) => parsePersona(`---\nid: operator\nrole: operator\nname: Friday\n${extra}---\nCalm.\n`, 'f.md')
  test('a designed voice is for spoken replies; Live falls back to a preset', () => {
    const p = file('voice_gemini: voice_abc123\n')
    expect(voiceFor(p)).toBe('voice_abc123')
    expect(liveVoiceFor(p)).toBe('Kore')
    expect(liveVoiceFor(file('voice_gemini: voice_abc123\nvoice_live: aoede\n'))).toBe('aoede')
  })
  test('Live refuses a designed voice', () => {
    expect(() => file('voice_live: voice_abc123\n')).toThrow('preset')
  })
})

import { phoneDeclarations } from '../voice/phone'

describe('phone control tools', () => {
  test('only on the phone, only with the phone permission', () => {
    expect(phoneDeclarations(['chat', 'phone'], 'phone').map((d) => d.name)).not.toContain('phone_call') // calls off until the yes check is proven
    expect(phoneDeclarations(['chat', 'phone'], 'phone').map((d) => d.name)).toContain('phone_media')
    expect(phoneDeclarations(['chat', 'phone'], 'pc')).toEqual([])
    expect(phoneDeclarations(['chat'], 'phone')).toEqual([])
  })
})


describe('approvals from the app', () => {
  test('a voice tool can never decide an approval; the owner caller can', async () => {
    expect((await runTool(async () => 'x', ['chat', 'read_agenda', 'add_task'], 'approval_decide', { id: 1 })).ok).toBe(false)
    const calls: string[] = []
    const ok = mcpCaller('http://x', 't', (async (_u: string, init: RequestInit) => {
      calls.push(String(init.body))
      return new Response('{"result":{"content":[{"type":"text","text":"ok"}]}}')
    }) as unknown as typeof fetch, new Set(['approval_decide']))
    expect(await ok('approval_decide', { id: 1, decision: 'approved' })).toBeTruthy()
    await expect(mcpCaller('http://x', 't')('approval_decide', { id: 1 })).rejects.toThrow('tool not allowed')
  })
})

import { dayMemory } from '../voice/memory'

describe('memory between wakes', () => {
  test('keeps today per agent, forgets at the next local day', () => {
    const m = dayMemory('Asia/Kolkata')
    m.add('operator', 'call Mom', 'Calling Mom, ok?', new Date('2026-12-03T09:40:00Z'))
    expect(m.recall('operator', new Date('2026-12-03T10:00:00Z'))).toContain('call Mom')
    expect(m.recall('heart', new Date('2026-12-03T10:00:00Z'))).toBe('')
    expect(m.recall('operator', new Date('2026-12-03T19:00:00Z'))).toBe('') // past midnight IST
  })
})

import { mkdtempSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join as pjoin } from 'node:path'

test('memory survives a bridge restart (same day)', () => {
  const f = pjoin(mkdtempSync(pjoin(tmpdir(), 'mem-')), 'm.json')
  dayMemory('Asia/Kolkata', f).add('operator', 'about Lucius', 'Shiven’s repo, yes', new Date('2026-12-03T10:20:00Z'))
  expect(dayMemory('Asia/Kolkata', f).recall('operator', new Date('2026-12-03T10:30:00Z'))).toContain('Lucius')
})
