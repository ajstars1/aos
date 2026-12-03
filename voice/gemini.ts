// Gemini voice for the cast: expressive speech (TTS) and live talk (Gemini Live).
//
// Ported from Lucius by Shiven Aggarwal (lib/voice.ts geminiSpeech + wavOf, lib/live.ts liveConfig +
// googleMint, at commit 16220b7), under the MIT licence:
//
//   Copyright (c) 2026 Shiven Aggarwal
//   Permission is hereby granted, free of charge, to any person obtaining a copy of this software and
//   associated documentation files (the "Software"), to deal in the Software without restriction,
//   including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense,
//   and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so,
//   subject to the following conditions: The above copyright notice and this permission notice shall be
//   included in all copies or substantial portions of the Software.
//   THE SOFTWARE IS PROVIDED "AS IS", WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT
//   LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN
//   NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY,
//   WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE
//   SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
//
// Changes for aos: the character comes from the persona file plus the core rules (core/prompt.ts);
// live sessions get no tools except end_conversation, so a voice can talk but never act (sending stays
// behind the owner's yes in aos); the voice and its direction come per agent.

import type { Persona } from '../core/persona'

export const TTS_MODEL = 'gemini-3.1-flash-tts-preview'
export const LIVE_MODEL = 'gemini-3.1-flash-live-preview'
/** Gemini stock voices per role, until a persona names its own (voice_gemini). */
export const ROLE_VOICE: Readonly<Record<string, string>> = { operator: 'Kore', buddy: 'Puck', scout: 'Leda' }
export const END_TOOL = 'end_conversation'

/** 16-bit mono PCM as a WAV file (from Lucius wavOf). */
export const wavOf = (pcm: Uint8Array, rate: number): Uint8Array => {
  const h = new DataView(new ArrayBuffer(44))
  const put = (at: number, t: string) => [...t].forEach((c, i) => h.setUint8(at + i, c.charCodeAt(0)))
  put(0, 'RIFF'); h.setUint32(4, 36 + pcm.byteLength, true); put(8, 'WAVE'); put(12, 'fmt ')
  h.setUint32(16, 16, true); h.setUint16(20, 1, true); h.setUint16(22, 1, true); h.setUint32(24, rate, true)
  h.setUint32(28, rate * 2, true); h.setUint16(32, 2, true); h.setUint16(34, 16, true); put(36, 'data'); h.setUint32(40, pcm.byteLength, true)
  const out = new Uint8Array(44 + pcm.byteLength)
  out.set(new Uint8Array(h.buffer), 0)
  out.set(pcm, 44)
  return out
}

export function voiceFor(agent: Persona): string {
  return ROLE_VOICE[agent.role] ?? 'Kore'
}

/** How to say it: the persona's character, in one line for the speech model. */
export function direction(agent: Persona): string {
  const character = agent.character.replace(/\s+/g, ' ').trim()
  return `Read this aloud as ${agent.name}. ${character} Natural and conversational, never like an announcer. Say only the words after the colon:`
}

/** Markdown and symbols out, so the voice reads words only. */
export function spokenText(text: string): string {
  return text.replace(/[*_`#>]+/g, '').replace(/\[(.*?)\]\(.*?\)/g, '$1').replace(/\s+/g, ' ').trim().slice(0, 1500)
}

type GenerateResult = {
  candidates?: Array<{ content?: { parts?: Array<{ inlineData?: { data?: string; mimeType?: string } }> } }>
}
export type Generate = (req: { model: string; contents: unknown; config: unknown }) => Promise<GenerateResult>
export type Mint = (p: { model: string; config: unknown; expireTime: string; newSessionExpireTime: string }) => Promise<string>

export type Gemini = {
  speak(text: string, agent: Persona): Promise<Uint8Array | null>
  liveToken(instruction: string, agent: Persona, now?: Date): Promise<{ token: string; model: string; expires: string }>
}

export function gemini(apiKey: string, deps: { generate?: Generate; mint?: Mint } = {}): Gemini {
  let generate = deps.generate
  let mint = deps.mint
  const ai = async () => {
    const { GoogleGenAI } = await import('@google/genai')
    return GoogleGenAI
  }
  return {
    async speak(text, agent) {
      const say = spokenText(text)
      if (!say) return null
      if (!generate) {
        const G = await ai()
        const client = new G({ apiKey, vertexai: false })
        generate = (req) => client.models.generateContent(req as never) as never
      }
      const r = await Promise.race([
        generate({
          model: TTS_MODEL,
          contents: [{ role: 'user', parts: [{ text: `${direction(agent)}\n\n${say}` }] }],
          config: { responseModalities: ['AUDIO'], speechConfig: { voiceConfig: { prebuiltVoiceConfig: { voiceName: voiceFor(agent) } } } },
        }),
        new Promise<never>((_, reject) => setTimeout(() => reject(new Error('Gemini speech took too long')), 25_000)),
      ])
      const part = r.candidates?.[0]?.content?.parts?.find((p) => p.inlineData?.data)
      if (!part?.inlineData?.data) throw new Error('Gemini gave no audio')
      const rate = Number(/rate=(\d+)/.exec(part.inlineData.mimeType ?? '')?.[1] ?? 24000)
      return wavOf(new Uint8Array(Buffer.from(part.inlineData.data, 'base64')), rate)
    },

    async liveToken(instruction, agent, now = new Date()) {
      if (!mint) {
        const G = await ai()
        const client = new G({ vertexai: false, apiKey, httpOptions: { apiVersion: 'v1alpha' } })
        mint = async (p) => {
          const t = await client.authTokens.create({
            config: {
              uses: 1,
              expireTime: p.expireTime,
              newSessionExpireTime: p.newSessionExpireTime,
              liveConnectConstraints: { model: p.model, config: p.config as never },
            },
          })
          if (!t.name) throw new Error('no token')
          return t.name
        }
      }
      const expires = new Date(now.getTime() + 30 * 60_000).toISOString()
      const token = await mint({
        model: LIVE_MODEL,
        config: liveConfig(instruction, voiceFor(agent), agent.name),
        expireTime: expires,
        newSessionExpireTime: new Date(now.getTime() + 2 * 60_000).toISOString(),
      })
      return { token, model: LIVE_MODEL, expires }
    },
  }
}

// From Lucius ROOM_WAYS / LIVE_WAYS, cut down: no tools here, so nothing about tools or the computer.
const LIVE_WAYS = `This is a live conversation, out loud, on the owner's phone or computer. Keep each turn short and leave room; the owner can cut in.
The microphone stays open between questions, so you hear more than what is meant for you. Talk that is not for you (someone else in the room, a phone call, a laugh, a fragment, noise) gets no reply at all. If you cannot tell whether it is for you, stay silent.
When the owner is done or wants quiet (stop, quiet, enough, that's all, goodbye, not now, going to sleep), call ${END_TOOL} at once, after two words at most or none.
The owner speaks English, Hindi and Hinglish (India); understand all three.`

export function liveInstruction(systemPrompt: string): string {
  return `${systemPrompt}\n\n${LIVE_WAYS}`
}

/** The session settings locked into the token (from Lucius liveConfig): audio out, transcripts both ways, no tools but end. */
export function liveConfig(instruction: string, voice: string, name: string): Record<string, unknown> {
  return {
    responseModalities: ['AUDIO'],
    speechConfig: { voiceConfig: { prebuiltVoiceConfig: { voiceName: voice } } },
    systemInstruction: { parts: [{ text: instruction }] },
    tools: [
      {
        functionDeclarations: [
          {
            name: END_TOOL,
            description: 'End this conversation now; the device goes back to waiting for its wake word.',
            parametersJsonSchema: { type: 'object', properties: {} },
          },
        ],
      },
    ],
    inputAudioTranscription: { languageCodes: ['en-IN'], customVocabulary: [name] },
    outputAudioTranscription: {},
    thinkingConfig: { thinkingLevel: 'MINIMAL' },
    contextWindowCompression: { slidingWindow: {} },
  }
}
