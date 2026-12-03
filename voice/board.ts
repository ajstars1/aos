// The owner's board in the app: what needs him (approvals), his tasks, and the logs (runner runs,
// outreach activity, voice turns). Deciding an approval is only for the owner's own tap in the app
// or the overlay: it is not a voice tool, so no model can reach it.

import type { AosCall } from './aos'

export type VoiceLines = { add(line: string): void; recent(): string[] }

export function voiceLines(max = 80): VoiceLines {
  const lines: string[] = []
  return {
    add(line) {
      lines.push(`${new Date().toISOString()} ${line}`)
      if (lines.length > max) lines.splice(0, lines.length - max)
    },
    recent: () => [...lines].reverse(),
  }
}

function parse(text: string): unknown {
  try {
    return JSON.parse(text)
  } catch {
    return text
  }
}

async function safe(p: Promise<string>): Promise<unknown> {
  try {
    return parse(await p)
  } catch (e) {
    return { error: e instanceof Error ? e.message : 'aos_failed' }
  }
}

/** Everything for the app's board in one round trip; each part fails on its own. */
export async function board(owner: AosCall, voice: VoiceLines) {
  const [agenda, approvals, tasks, runs, activity] = await Promise.all([
    safe(owner('agenda', { days: 1 })),
    safe(owner('approval_list', { status: 'pending' })),
    safe(owner('task_list', { limit: 200 })),
    safe(owner('runs_recent', { limit: 20 })),
    safe(owner('activity_recent', { days: 3 })),
  ])
  return { agenda, approvals, tasks, runs, activity, voice: voice.recent() }
}

/** His tap on Done or Skip in the app's board. */
export async function closeTask(owner: AosCall, id: number, skip: boolean): Promise<string> {
  return owner('task_done', { id, skipped: skip, note: `(${skip ? 'skipped' : 'done'} from the aos cast app)` })
}

export async function decide(owner: AosCall, id: number, decision: 'approved' | 'rejected'): Promise<string> {
  return owner('approval_decide', { id, decision })
}
