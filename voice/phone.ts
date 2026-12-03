// Phone control for a voice on the owner's phone. The bridge only declares these tools in the Live
// session; the phone runs them itself (contacts, dialer, media keys, clock, launcher, torch), and
// it alone decides whether a call may go out: a call needs his spoken yes after "calling X, ok?".
// Nothing here sends a message or pays.

import type { Permission } from '../core/permissions'

type PhoneTool = { name: string; description: string; parameters: Record<string, unknown> }

export const PHONE_TOOLS: readonly PhoneTool[] = [
  {
    name: 'phone_call',
    description:
      'Call one of his contacts, in two steps in two different turns. Step 1: call with the name as he said it (no confirm); the phone finds the contact. Then ask him out loud "calling <name>, ok?" and stop talking. Step 2, only in your next turn after he says yes: call again with confirm true. Never send confirm in step 1, and never say you are calling until step 2 answers "Calling".',
    parameters: { type: 'object', properties: { name: { type: 'string' }, confirm: { type: 'boolean' } }, required: ['name'] },
  },
  {
    name: 'phone_media',
    description: 'Control whatever is playing on the phone (any app).',
    parameters: { type: 'object', properties: { action: { type: 'string', enum: ['play', 'pause', 'next', 'previous'] } }, required: ['action'] },
  },
  {
    name: 'phone_play',
    description: 'Play a song, artist, album or playlist by search, in Spotify (default) or YouTube Music.',
    parameters: { type: 'object', properties: { query: { type: 'string' }, app: { type: 'string', enum: ['spotify', 'ytmusic'] } }, required: ['query'] },
  },
  {
    name: 'phone_alarm',
    description: 'Set an alarm in the clock app (24-hour time, his local time).',
    parameters: { type: 'object', properties: { hour: { type: 'integer', minimum: 0, maximum: 23 }, minute: { type: 'integer', minimum: 0, maximum: 59 }, label: { type: 'string' } }, required: ['hour', 'minute'] },
  },
  {
    name: 'phone_timer',
    description: 'Start a countdown timer.',
    parameters: { type: 'object', properties: { seconds: { type: 'integer', minimum: 1, maximum: 86400 }, label: { type: 'string' } }, required: ['seconds'] },
  },
  {
    name: 'phone_open_app',
    description: 'Open an app on the phone by its name.',
    parameters: { type: 'object', properties: { name: { type: 'string' } }, required: ['name'] },
  },
  {
    name: 'phone_torch',
    description: 'Turn the flashlight on or off.',
    parameters: { type: 'object', properties: { on: { type: 'boolean' } }, required: ['on'] },
  },
]

/** Live declarations: only for an agent allowed to run the phone, only in a session on the phone. */
/** Calls are switched off until the yes check is proven on the phone (3 Dec: a call went out without his request). */

export function phoneDeclarations(permissions: readonly Permission[], device: string | undefined, calls = false): Array<Record<string, unknown>> {
  if (device !== 'phone' || !permissions.includes('phone')) return []
  // Blocking: the voice waits for the phone's answer, so it can't claim a call the phone refused.
  return PHONE_TOOLS.filter((t) => calls || t.name !== 'phone_call').map((t) => ({ name: t.name, description: t.description, parametersJsonSchema: t.parameters }))
}

export const CALLS_OFF_WAYS = `Placing phone calls is switched off right now. Never say calls are on or active unless you were told "Calls are on now". If he asks you to call someone, say so in one friendly sentence and offer to ask aos to switch calls on; if he agrees, call aos_ask with "turn calls on". aos then puts an Approve / Reject card on this phone and only his tap turns calls on. Don't argue and don't pretend you can turn it on yourself.`

export const PHONE_WAYS = `You are running on his phone and can work it with your phone_ tools. Every time he asks you to call someone, call phone_call first, before you say anything about the call (never ask "should I call?" yourself: phone_call finds the contact and tells you the exact question to ask), with his exact words for the person ("mom", not "Mummy ji"), even if you tried before in this conversation. Never say a contact was found, not found or is being called unless phone_call said so just now; repeat what it returned. Never say calling, connecting, dialing or ringing unless phone_call returned "Calling <name>." If it returned NOT CALLED, say plainly that you did not call. If phone_call returns "Calling <name>" straight away (he asked plainly and the match was clear), just confirm in a few words. If it tells you to ask, ask exactly that and wait for his yes. Say what you did in a few words ("done, alarm at 7").`
