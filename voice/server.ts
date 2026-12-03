// Start the voice bridge: bun voice/server.ts
//
// Env (all optional):
//   AOS_VOICE_HOST   address to listen on (default 127.0.0.1; use your LAN or Tailscale IP for the phone)
//   AOS_VOICE_PORT   default 8787
//   AOS_VOICE_TOKEN  bearer token; else one is made once and kept in ~/.config/aos/voice-token (0600)
//   AOS_FLAVOR_DIR   default flavors/ayush next to this folder
//   AOS_PERSONAL_DIR your own persona files (default ~/.config/aos/personas)
//   AOS_TZ           default Asia/Kolkata
//   GEMINI_API_KEY   fast tier uses Gemini Flash; without it, Claude Haiku
//   AOS_STUB=1       no model calls at all (dry run)
//   GEMINI_STUDIO_KEY Google AI Studio key: Gemini voices (/v1/speak) and live talk tokens (/v1/live)
//   AOS_AGENDA_ENV   path to an env file with AOS_MCP_URL and AOS_MCP_TOKEN: agents with
//                    read_agenda get today's agenda, read-only (only the `agenda` tool is called)

import { randomBytes } from 'node:crypto'
import { existsSync, mkdirSync, readFileSync, writeFileSync } from 'node:fs'
import { homedir } from 'node:os'
import { dirname, join, resolve } from 'node:path'
import { loadCast } from '../core/cast'
import { liveRelay, RELAY_PATH } from './relay'
import { type AgendaSource, mcpAgenda } from './agenda'
import { type AosCall, OWNER_AOS, mcpCaller } from './aos'
import { discordLog, type VoiceLog } from './discord-log'
import { type AosHand, aosHand } from './hand'
import { castSettings } from './settings'
import { createApp } from './app'
import { claudeProvider, geminiProvider, stubProvider } from './providers'
import { fileSpend } from './spend'
import { gemini as makeGemini } from './gemini'

const here = dirname(new URL(import.meta.url).pathname)
const cfg = join(homedir(), '.config', 'aos')

function token(): string {
  const env = process.env.AOS_VOICE_TOKEN?.trim()
  if (env) {
    if (env.length < 24) throw new Error('AOS_VOICE_TOKEN must be at least 24 characters')
    return env
  }
  const file = join(cfg, 'voice-token')
  if (existsSync(file)) return readFileSync(file, 'utf8').trim()
  mkdirSync(cfg, { recursive: true, mode: 0o700 })
  const t = randomBytes(24).toString('base64url')
  writeFileSync(file, `${t}\n`, { mode: 0o600 })
  return t
}

function envFile(path: string): Record<string, string> {
  const out: Record<string, string> = {}
  for (const line of readFileSync(path, 'utf8').split('\n')) {
    const m = /^\s*([A-Z0-9_]+)\s*=\s*(.*)\s*$/.exec(line)
    if (m) out[m[1]!] = m[2]!.replace(/^['"]|['"]$/g, '')
  }
  return out
}

const tz = process.env.AOS_TZ || 'Asia/Kolkata'
const flavorDir = resolve(process.env.AOS_FLAVOR_DIR || join(here, '..', 'flavors', 'ayush'))
const personalDir = process.env.AOS_PERSONAL_DIR || join(cfg, 'personas')
const stub = process.env.AOS_STUB === '1'
const studioKey = process.env.GEMINI_STUDIO_KEY?.trim()
// The fast tier uses Gemini Flash when either key is set (much quicker than a claude -p round trip).
const gemini = process.env.GEMINI_API_KEY?.trim() || studioKey

let agenda: AgendaSource | undefined
let aos: AosCall | undefined
let owner: AosCall | undefined
if (process.env.AOS_AGENDA_ENV) {
  const e = envFile(process.env.AOS_AGENDA_ENV)
  if (e.AOS_MCP_URL && e.AOS_MCP_TOKEN) {
    agenda = mcpAgenda(e.AOS_MCP_URL, e.AOS_MCP_TOKEN)
    aos = mcpCaller(e.AOS_MCP_URL, e.AOS_MCP_TOKEN)
    owner = mcpCaller(e.AOS_MCP_URL, e.AOS_MCP_TOKEN, fetch, OWNER_AOS, 400_000) // whole lists for the app's board
  }
}

// Conversation log on Discord: the aos bot's token (same file the desk hooks use) and one channel.
//   AOS_VOICE_LOG_CHANNEL  Discord channel id (empty = off); AOS_DISCORD_ENV  file with DISCORD_BOT_TOKEN
let voiceLog: VoiceLog | undefined
const logChannel = process.env.AOS_VOICE_LOG_CHANNEL?.trim()
if (logChannel && /^\d{17,20}$/.test(logChannel)) {
  const botEnv = process.env.AOS_DISCORD_ENV || join(homedir(), '.claude/channels/discord/.env')
  const botToken = existsSync(botEnv) ? envFile(botEnv).DISCORD_BOT_TOKEN : undefined
  if (botToken) voiceLog = discordLog(botToken, logChannel)
}

// Direct line to the main aos agent (tmux aos-discord); its answers come back in the same DM.
let hand: AosHand | undefined
if (voiceLog && logChannel) {
  const botEnv = process.env.AOS_DISCORD_ENV || join(homedir(), '.claude/channels/discord/.env')
  const botToken = envFile(botEnv).DISCORD_BOT_TOKEN!
  const tmux = (...a: string[]) => Bun.spawnSync(['tmux', ...a], { stdout: 'pipe', stderr: 'pipe' })
  hand = aosHand({
    dmChannel: logChannel,
    stateFile: join(homedir(), '.local', 'state', 'aos-voice', 'hand.json'),
    screen: () => {
      const r = tmux('capture-pane', '-p', '-t', 'aos-discord')
      return r.exitCode === 0 ? r.stdout.toString() : null
    },
    type: async (text) => {
      tmux('send-keys', '-t', 'aos-discord', '-l', text)
      await Bun.sleep(300) // a burst ending in Enter reads as a paste
      tmux('send-keys', '-t', 'aos-discord', 'Enter')
    },
    dm: async () => {
      const r = await fetch(`https://discord.com/api/v10/channels/${logChannel}/messages?limit=30`, { headers: { Authorization: `Bot ${botToken}` } })
      if (!r.ok) return []
      const list = (await r.json()) as Array<{ timestamp: string; content: string; author: { bot?: boolean } }>
      return list.map((m) => ({ at: Date.parse(m.timestamp), text: m.content, bot: Boolean(m.author.bot) }))
    },
  })
}

const first = loadCast(flavorDir, personalDir) // fail at start on a broken flavor
const appToken = token()
const app = createApp({
  token: appToken,
  loadCast: () => loadCast(flavorDir, personalDir), // read every turn: edit a file, the next turn uses it
  providers: { claude: claudeProvider, gemini: gemini ? geminiProvider(gemini) : undefined, stub: stubProvider },
  setup: { gemini: Boolean(gemini), stub },
  spend: fileSpend(join(homedir(), '.local', 'state', 'aos-voice', 'spend.json'), tz),
  agenda,
  aos,
  owner,
  voiceLog,
  hand,
  // Stareha checks in out loud at these local times (AOS_CHECKIN, e.g. "13:30,20:30"; empty turns it off).
  checkin: { slots: (process.env.AOS_CHECKIN ?? '13:30,20:30').split(',').map((s) => s.trim()).filter((s) => /^\d{1,2}:\d{2}$/.test(s)), file: join(homedir(), '.local', 'state', 'aos-voice', 'checkins.json') },
  settings: castSettings(join(homedir(), '.config', 'aos', 'cast-settings.json')),
  memoryFile: join(homedir(), '.local', 'state', 'aos-voice', 'memory.json'),
  timeZone: tz,
  gemini: studioKey ? makeGemini(studioKey) : undefined,
  log: (l) => process.stdout.write(`${new Date().toISOString()} ${l}\n`),
})

const host = process.env.AOS_VOICE_HOST || '127.0.0.1'
const port = Number(process.env.AOS_VOICE_PORT || 8787)
const relay = liveRelay({ token: appToken, log: (l) => process.stdout.write(`${new Date().toISOString()} ${l}\n`) })
Bun.serve({
  hostname: host,
  port,
  idleTimeout: 120,
  fetch: (req, server) => (new URL(req.url).pathname === RELAY_PATH ? relay.upgrade(req, server) : app(req)),
  websocket: relay.websocket,
})

process.stdout.write(
  [
    `aos voice bridge on http://${host}:${port}`,
    `flavor ${first.flavor.name}: ${first.agents.map((a) => a.name).join(', ')}`,
    `models: ${stub ? 'stub (no calls)' : gemini ? 'Gemini Flash + Claude' : 'Claude (haiku / sonnet / opus)'}; budget $${first.dailyBudgetUsd}/day`,
    `agenda: ${agenda ? 'read-only from aos' : 'off'}; live tools: ${aos ? 'buddy-level aos access' : 'off (set AOS_AGENDA_ENV)'}`,
    `gemini voice + live: ${studioKey ? `on (live relayed at ${RELAY_PATH})` : 'off (set GEMINI_STUDIO_KEY)'}`,
    `discord log: ${voiceLog ? `on (channel ${logChannel})` : 'off (set AOS_VOICE_LOG_CHANNEL)'}`,
    `personal persona files: ${personalDir}`,
    `token: ${join(cfg, 'voice-token')} (or AOS_VOICE_TOKEN)`,
    ...first.warnings.map((w) => `warning: ${w}`),
  ].join('\n') + '\n',
)
