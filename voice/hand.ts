import { mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { dirname } from 'node:path'

// Friday's direct line to the main aos agent (the Claude Code session in tmux "aos-discord", the one
// Ayush talks to in Discord). aos_ask types his request into that session, tagged as coming from his
// voice; aos answers in his Discord DM with a "↩️" line, and aos_said reads those answers back.
// aos keeps all its own rules: anything that sends, posts, pays, calls or deletes still needs his yes
// in Discord. Typed or test sessions can never hand anything over.

export const HAND_MARK = '↩️'

export type HandDeps = {
  /** The aos session's screen right now, or null when the session isn't running. */
  screen: () => string | null
  /** Types text into the aos session and presses Enter. */
  type: (text: string) => Promise<void>
  /** Recent messages in his DM, newest first. */
  dm: () => Promise<Array<{ at: number; text: string; bot: boolean }>>
  dmChannel: string
  /** Where pending hand-offs are kept across restarts (0600). */
  stateFile?: string
  now?: () => number
}

export const HAND_TOOLS = [
  {
    name: 'aos_ask',
    description:
      "Hand a job to aos, the main agent on Ayush's PC (the one he talks to in Discord). aos is the brain, you are the voice: use it for ANY work request (tasks, checks, fixes, settings, messages, research, calls, anything about his projects), right away and by default. Only small talk and trivial on-device things (time, timer, torch, play or pause) are yours alone. Whenever he says \"ask aos\" or \"ask him to ...\" (rewrite a post, edit a draft, post it), call this at once; never refuse, a pending approval does not matter. Pass his request in his own words. Call it before saying anything about aos: only after it returns Handed to aos may you say aos has it. Never say you passed something on, or that aos is working on it, unless this tool returned that. Then say only that it is with aos, in a few words: the screen steps aside, and aos's answer is read to you the moment it arrives.",
    parameters: {
      type: 'object',
      properties: { request: { type: 'string', description: 'What he asked for, in his words.' } },
      required: ['request'],
    },
  },
  {
    name: 'aos_said',
    description: "Read what aos answered (in Discord) since you handed it a job. Use when he asks what aos said or whether it's done. It does NOT hand anything over: to give aos a job, call aos_ask. Repeat its answer; never make one up.",
    parameters: { type: 'object', properties: {} },
  },
] as const

/** A question or menu on the aos screen: typing there could answer it, so wait. */
export function waitingOnQuestion(screen: string): boolean {
  const tail = screen.split('\n').slice(-25).join('\n')
  return /Do you want to|Esc to cancel|Enter to confirm|❯\s*1\.\s/i.test(tail)
}

export function handLine(dmChannel: string, request: string): string {
  const said = request.replace(/\s+/g, ' ').replace(/"/g, "'").trim().slice(0, 500)
  return `[voice] Ayush, talking to Friday on his phone, asks: "${said}". Treat it as his message in the DM (chat_id ${dmChannel}), with all your usual rules: anything that sends, posts, pays, calls, deletes or turns phone calls back on still needs his yes first. He is on his phone, maybe driving: never ask him to type yes in Discord. Raise approval_request instead; it pops up on his phone, where he taps or says yes. For a phone setting (calls on or off) raise approval_request with channel "aos-cast", recipient "phone" and a draft whose first line is exactly "SETTING calls=on" (or "SETTING calls=off"); his tap on the phone applies it. Answer in that DM with the reply tool, starting with "${HAND_MARK}", in a few plain sentences Friday can read aloud.`
}

type HandState = { askedAt: number; agent: string; readAt: number }
const KEEP_MS = 12 * 60 * 60_000 // answers to a hand-off are picked up for 12 h

export function aosHand(d: HandDeps) {
  const now = d.now ?? Date.now
  // Kept in a private file so a bridge restart or an app reinstall never drops an answer he is waiting for.
  const load = (): HandState => {
    if (!d.stateFile) return mem
    try {
      return { ...mem, ...(JSON.parse(readFileSync(d.stateFile, 'utf8')) as Partial<HandState>) }
    } catch {
      return mem
    }
  }
  let mem: HandState = { askedAt: 0, agent: 'operator', readAt: 0 }
  const save = (s: HandState) => {
    mem = s
    if (d.stateFile) {
      mkdirSync(dirname(d.stateFile), { recursive: true })
      writeFileSync(d.stateFile, JSON.stringify(s), { mode: 0o600 })
    }
  }
  /** aos's ↩️ answers he hasn't heard yet (marked heard when returned). */
  const unread = async (): Promise<{ agent: string; text: string } | null> => {
    const s = load()
    if (!s.askedAt || now() - s.askedAt > KEEP_MS) return null
    const since = Math.max(s.askedAt, s.readAt)
    const msgs = (await d.dm()).filter((m) => m.bot && m.at > since && m.text.startsWith(HAND_MARK))
    if (!msgs.length) return null
    save({ ...s, readAt: Math.max(...msgs.map((m) => m.at)) })
    return { agent: s.agent, text: msgs.sort((x, y) => x.at - y.at).map((m) => m.text.slice(HAND_MARK.length).trim()).join(' ').slice(0, 1200) }
  }
  return {
    unread,
    async run(name: string, args: Record<string, unknown>, typed: boolean, agent = 'operator'): Promise<string> {
      if (name === 'aos_ask') {
        if (typed) return 'NOT SENT: only his own voice can hand jobs to aos, not typed or test text.'
        const request = typeof args.request === 'string' ? args.request.trim() : ''
        if (!request) return 'NOT SENT: no request. Ask him what aos should do.'
        const screen = d.screen()
        if (screen === null) return 'NOT SENT: aos is not running on the PC right now. Tell him plainly.'
        if (waitingOnQuestion(screen)) return 'NOT SENT: aos has a question open on its screen. Tell him to answer it in Discord, then ask you again.'
        await d.type(handLine(d.dmChannel, request))
        const t = now()
        save({ askedAt: t, agent, readAt: t })
        return 'Handed to aos. Say only that it is with aos, in a few words, and stop. Its answer will be read to you when it comes.'
      }
      if (name === 'aos_said') {
        const s = load()
        if (!s.askedAt) return 'NOTHING HANDED: aos_ask has not been called, so aos has no job from you. Tell him plainly you have not passed anything to aos yet, and offer to do it now with aos_ask.'
        const u = await unread()
        if (u) return `aos answered: ${u.text}`
        return s.readAt > s.askedAt ? 'You already read him aos\'s latest answer; nothing new since.' : 'aos has the job but has not answered yet. Say exactly that.'
      }
      return 'Unknown tool.'
    },
    /** A line for aos (not from his voice): only typed when the session is free of open questions. */
    async notify(text: string): Promise<void> {
      const screen = d.screen()
      if (screen === null || waitingOnQuestion(screen)) return
      await d.type(text.replace(/\s+/g, ' ').slice(0, 600))
    },
  }
}

export type AosHand = ReturnType<typeof aosHand>
