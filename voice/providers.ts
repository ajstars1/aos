// Model calls for the voice bridge. Every provider can only produce text:
// Claude runs through `claude -p` with no built-in tools, no MCP servers and
// no settings (so no hooks, no plugins); Gemini runs over its REST API.

import { spawn } from 'node:child_process'
import { mkdtempSync } from 'node:fs'
import { tmpdir } from 'node:os'
import { join } from 'node:path'
import type { ModelChoice } from '../core/models'

export type Reply = { text: string; costUsd: number; ms: number }

export type Provider = (choice: ModelChoice, system: string, user: string) => Promise<Reply>

export class ProviderError extends Error {
  constructor(message: string) {
    super(message)
    this.name = 'ProviderError'
  }
}

const TIMEOUT_MS = 90_000
const MAX_REPLY = 4000

// An empty folder to run claude in, so it reads no project files or CLAUDE.md.
let emptyDir: string | null = null
function quietCwd(): string {
  if (!emptyDir) emptyDir = mkdtempSync(join(tmpdir(), 'aos-voice-'))
  return emptyDir
}

type ClaudeJson = { result?: unknown; total_cost_usd?: unknown; is_error?: unknown }

export function parseClaudeJson(out: string): { text: string; costUsd: number } {
  let j: ClaudeJson
  try {
    j = JSON.parse(out) as ClaudeJson
  } catch {
    throw new ProviderError('claude returned something that is not JSON')
  }
  if (j.is_error === true || typeof j.result !== 'string') {
    throw new ProviderError(`claude failed: ${typeof j.result === 'string' ? j.result.slice(0, 200) : 'no result'}`)
  }
  return { text: j.result.slice(0, MAX_REPLY), costUsd: typeof j.total_cost_usd === 'number' ? j.total_cost_usd : 0 }
}

export const claudeProvider: Provider = (choice, system, user) =>
  new Promise<Reply>((resolve, reject) => {
    const started = Date.now()
    const args = [
      '-p', '--model', choice.model,
      '--tools', '',
      '--strict-mcp-config',
      '--setting-sources', '',
      '--no-session-persistence',
      '--output-format', 'json',
      '--max-budget-usd', choice.tier === 'deep' ? '0.5' : '0.2',
      '--system-prompt', system,
    ]
    const child = spawn('claude', args, { cwd: quietCwd(), stdio: ['pipe', 'pipe', 'pipe'] })
    let out = ''
    let err = ''
    const timer = setTimeout(() => {
      child.kill('SIGTERM')
      reject(new ProviderError('claude took longer than 90 s'))
    }, TIMEOUT_MS)
    child.stdout.on('data', (d: Buffer) => {
      out += d.toString()
    })
    child.stderr.on('data', (d: Buffer) => {
      err += d.toString()
    })
    child.on('error', (e) => {
      clearTimeout(timer)
      reject(new ProviderError(`could not start claude: ${e.message}`))
    })
    child.on('close', () => {
      clearTimeout(timer)
      try {
        const r = parseClaudeJson(out)
        resolve({ ...r, ms: Date.now() - started })
      } catch (e) {
        reject(e instanceof ProviderError && err ? new ProviderError(`${e.message} (${err.slice(0, 200)})`) : e)
      }
    })
    child.stdin.end(user)
  })

// Gemini Flash list prices (USD per 1M tokens), rough, for the budget only.
const GEMINI_IN = 0.3
const GEMINI_OUT = 2.5

type GeminiJson = {
  candidates?: Array<{ content?: { parts?: Array<{ text?: string }> } }>
  usageMetadata?: { promptTokenCount?: number; candidatesTokenCount?: number }
  error?: { message?: string }
}

export function geminiProvider(apiKey: string): Provider {
  return async (choice, system, user) => {
    const started = Date.now()
    const ctrl = new AbortController()
    const timer = setTimeout(() => ctrl.abort(), TIMEOUT_MS)
    try {
      const res = await fetch(
        `https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(choice.model)}:generateContent`,
        {
          method: 'POST',
          headers: { 'content-type': 'application/json', 'x-goog-api-key': apiKey },
          body: JSON.stringify({
            systemInstruction: { parts: [{ text: system }] },
            contents: [{ role: 'user', parts: [{ text: user }] }],
            generationConfig: { maxOutputTokens: 400 },
          }),
          signal: ctrl.signal,
        },
      )
      const j = (await res.json()) as GeminiJson
      if (!res.ok) throw new ProviderError(`gemini ${res.status}: ${j.error?.message?.slice(0, 200) ?? 'error'}`)
      const text = (j.candidates?.[0]?.content?.parts ?? []).map((p) => p.text ?? '').join('').trim()
      if (!text) throw new ProviderError('gemini returned no text')
      const u = j.usageMetadata ?? {}
      const costUsd = ((u.promptTokenCount ?? 0) * GEMINI_IN + (u.candidatesTokenCount ?? 0) * GEMINI_OUT) / 1e6
      return { text: text.slice(0, MAX_REPLY), costUsd, ms: Date.now() - started }
    } catch (e) {
      if (e instanceof ProviderError) throw e
      throw new ProviderError(`gemini call failed: ${e instanceof Error ? e.message : String(e)}`)
    } finally {
      clearTimeout(timer)
    }
  }
}

/** For tests and dry runs: answers without any model. */
export const stubProvider: Provider = async (choice, system, user) => {
  const name = /^You are ([^.]+)\./.exec(system)?.[1] ?? 'aos'
  return { text: `${name} (${choice.model}) heard: ${user.slice(0, 200)}`, costUsd: 0, ms: 0 }
}
