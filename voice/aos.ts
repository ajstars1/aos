// The voice layer over aos: the same access the Discord buddy has, no more.
// Read: agenda, tasks, runner runs, outreach activity, pending drafts. Write: add a task (for Ayush,
// never an unattended runner task) and mark a task done, each only after he says yes. Nothing that sends, approves, deletes or finishes anything.
// Each call is checked here against the agent's permissions; the voice model only asks.

import { z } from 'zod'
import type { Permission } from '../core/permissions'
import { parseMcpReply } from './agenda'

export type AosCall = (tool: string, args: Record<string, unknown>) => Promise<string>

type VoiceTool = {
  name: string
  needs: Permission
  description: string
  parameters: Record<string, unknown>
  /** Turns what the model asked for into the aos tool call, with the safe fields only. */
  toAos: (args: Record<string, unknown>) => { tool: string; args: Record<string, unknown> }
}

const Days = z.number().int().min(1).max(31).optional()
const TaskArgs = z.object({
  title: z.string().min(3).max(300),
  due_at: z.string().datetime({ offset: true }).optional(),
  notes: z.string().max(2000).optional(),
  venture: z.string().max(40).optional(),
})

const DoneArgs = z.object({ id: z.number().int().positive(), note: z.string().max(500).optional() })

export const VOICE_TOOLS: readonly VoiceTool[] = [
  {
    name: 'aos_agenda',
    needs: 'read_agenda',
    description: "Ayush's agenda from aos: overdue, today, coming up, calendar events, drafts waiting for his approval.",
    parameters: { type: 'object', properties: { days: { type: 'integer', minimum: 1, maximum: 31 } } },
    toAos: (a) => ({ tool: 'agenda', args: { days: Days.parse(a.days) ?? 1 } }),
  },
  {
    name: 'aos_tasks',
    needs: 'read_agenda',
    description: 'Search open tasks in aos by words, venture or owner.',
    parameters: {
      type: 'object',
      properties: { query: { type: 'string' }, venture: { type: 'string' }, owner: { type: 'string', enum: ['ayush', 'claude', 'shiven', 'family'] } },
    },
    toAos: (a) => ({
      tool: 'task_list',
      args: {
        ...(typeof a.query === 'string' && a.query ? { query: a.query.slice(0, 200) } : {}),
        ...(typeof a.venture === 'string' && a.venture ? { venture: a.venture.slice(0, 40) } : {}),
        ...(typeof a.owner === 'string' && ['ayush', 'claude', 'shiven', 'family'].includes(a.owner) ? { owner: a.owner } : {}),
        limit: 15,
      },
    }),
  },
  {
    name: 'aos_runs',
    needs: 'read_agenda',
    description: 'What the unattended aos runner did recently.',
    parameters: { type: 'object', properties: {} },
    toAos: () => ({ tool: 'runs_recent', args: { limit: 10 } }),
  },
  {
    name: 'aos_activity',
    needs: 'read_agenda',
    description: 'Outreach log for the last few days (who was messaged, replies).',
    parameters: { type: 'object', properties: { days: { type: 'integer', minimum: 1, maximum: 31 }, venture: { type: 'string' } } },
    toAos: (a) => ({
      tool: 'activity_recent',
      args: { days: Days.parse(a.days) ?? 3, ...(typeof a.venture === 'string' && a.venture ? { venture: a.venture.slice(0, 40) } : {}) },
    }),
  },
  {
    name: 'aos_drafts',
    needs: 'read_agenda',
    description: 'Drafts waiting for Ayush to approve in aos. You can read them out; you cannot approve or send them.',
    parameters: { type: 'object', properties: {} },
    toAos: () => ({ tool: 'approval_list', args: { status: 'pending' } }),
  },
  {
    name: 'aos_add_task',
    needs: 'add_task',
    description: 'Add a task for Ayush to aos. Say the title back to him first and add it only when he agrees.',
    parameters: {
      type: 'object',
      properties: {
        title: { type: 'string' },
        due_at: { type: 'string', description: 'ISO 8601 with offset, e.g. 2026-12-04T10:00:00+05:30' },
        notes: { type: 'string' },
        venture: { type: 'string', description: '0unveiled | dawnwell | gkt | linkedin | general' },
      },
      required: ['title'],
    },
    // owner ayush, kind task, never auto: a voice can't start unattended work
    toAos: (a) => ({ tool: 'task_add', args: { ...TaskArgs.parse(a), owner: 'ayush', kind: 'task', auto: false, source: 'aos voice' } }),
  },
  {
    name: 'aos_task_done',
    needs: 'add_task',
    description: 'Mark one aos task done by its number. First find it (aos_tasks or aos_agenda), read its number and title back to Ayush, and call this only after he says yes.',
    parameters: { type: 'object', properties: { id: { type: 'integer' }, note: { type: 'string' } }, required: ['id'] },
    // never "skipped": a voice only marks real work done
    toAos: (a) => ({ tool: 'task_done', args: { ...DoneArgs.parse(a), note: `${DoneArgs.parse(a).note ?? ''} (marked done by voice)`.trim() } }),
  },
]

export function toolsFor(permissions: readonly Permission[]): VoiceTool[] {
  return VOICE_TOOLS.filter((t) => permissions.includes(t.needs))
}

/** Live function declarations for an agent (NON_BLOCKING so the voice keeps talking while aos answers). */
export function declarations(permissions: readonly Permission[]): Array<Record<string, unknown>> {
  return toolsFor(permissions).map((t) => ({ name: t.name, description: t.description, parametersJsonSchema: t.parameters, behavior: 'NON_BLOCKING' }))
}

export type ToolOutcome = { ok: true; text: string } | { ok: false; status: number; error: string }

/** One tool call from a voice: permission check, argument check, then aos. */
export async function runTool(
  call: AosCall | undefined,
  permissions: readonly Permission[],
  name: string,
  args: Record<string, unknown>,
): Promise<ToolOutcome> {
  const t = VOICE_TOOLS.find((x) => x.name === name)
  if (!t) return { ok: false, status: 400, error: 'unknown_tool' }
  if (!permissions.includes(t.needs)) return { ok: false, status: 403, error: 'not_allowed' }
  if (!call) return { ok: false, status: 503, error: 'aos_not_connected' }
  let req: { tool: string; args: Record<string, unknown> }
  try {
    req = t.toAos(args)
  } catch {
    return { ok: false, status: 400, error: 'bad_arguments' }
  }
  try {
    return { ok: true, text: await call(req.tool, req.args) }
  } catch (e) {
    return { ok: false, status: 502, error: e instanceof Error ? e.message : 'aos_failed' }
  }
}

const ALLOWED_AOS = new Set(['agenda', 'task_list', 'runs_recent', 'activity_recent', 'approval_list', 'task_add', 'task_done'])
/** The owner's own taps in the app (never a voice or a model): the buddy list plus deciding an approval. */
export const OWNER_AOS = new Set([...ALLOWED_AOS, 'approval_decide'])

/** Calls the aos MCP over streamable HTTP. Refuses any tool outside the allow-list (the buddy's by default). */
export function mcpCaller(url: string, token: string, fetchImpl: typeof fetch = fetch, allowed: ReadonlySet<string> = ALLOWED_AOS, maxChars?: number): AosCall {
  let id = 0
  return async (tool, args) => {
    if (!allowed.has(tool)) throw new Error('tool not allowed')
    const res = await fetchImpl(url, {
      method: 'POST',
      headers: { authorization: `Bearer ${token}`, 'content-type': 'application/json', accept: 'application/json, text/event-stream' },
      body: JSON.stringify({ jsonrpc: '2.0', id: ++id, method: 'tools/call', params: { name: tool, arguments: args } }),
      signal: AbortSignal.timeout(12_000),
    })
    if (!res.ok) throw new Error(`aos said ${res.status}`)
    return parseMcpReply(await res.text(), maxChars) ?? 'Nothing.'
  }
}
