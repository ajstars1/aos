# aos cast: talk to your agents (milestone 1)

Branch `cast-m1`. Plan: `notes/aos-build-plan-2026-12.md` in Ayush's workspace (not in this repo).

```
phone mic ─► Android speech recognizer (on the phone) ─► words only
   ─► voice bridge (bun voice/server.ts, your PC) ─► core/: Listener + router
        picks the agent (by name, else by job) and the cheapest model tier
   ─► model (Claude haiku/sonnet/opus via `claude -p` with no tools, or Gemini Flash)
   ─► phone: shows who answers, the reply, and speaks it in that agent's voice
```

## Try it

1. On the PC: `AOS_VOICE_HOST=<PC LAN or Tailscale IP> bun voice/server.ts`
   (first run makes a token in `~/.config/aos/voice-token`).
2. Laptop: open `http://<that address>:8787/`, paste the token, tap the orb or type.
3. Phone: install `android/app/build/outputs/apk/debug/app-debug.apk`, then set it up in one command:
   `adb shell am start -d "aoscast://setup?url=http://<address>:8787&token=$(cat ~/.config/aos/voice-token)"`
   or type the address and token in the app's Settings.
4. Say "who's here", "Ira, what does ephemeral mean", "Kabir, long day yaar", "Vik, plan my Friday".

Read-only agenda for Vik and Kabir: `AOS_AGENDA_ENV=<path to an env file with AOS_MCP_URL and AOS_MCP_TOKEN>`.
Only the `agenda` tool is ever called.

## Make it yours

Copy a persona file to `~/.config/aos/personas/` and edit it: name, `wake` names, voice pitch/rate/locale,
colour, rules, character. The next turn uses it, no restart. What a file cannot do:

- add a permission (there is no `allow`; `deny` only takes away),
- change the role (the role decides permissions),
- raise `max_tier` above the flavor's or the budget above core's $5/day,
- carry a rule that loosens a gate ("send without asking", "skip approval", "auto-send"...): it is refused
  and the flavor's version is kept, with a warning on the page.

## Layers

- `core/`: pure TypeScript, the rules (roles and permissions, persona parsing and the loosen check, cast,
  Listener + router, tiers and budget, system prompt with the core rules last).
- `flavors/ayush/`: a flavor = `flavor.json` + one `*.persona.md` per agent.
- `~/.config/aos/personas/`: personal overrides by `id`.
- `voice/`: the bridge. `android/`: the Kotlin app (Compose, no third-party libraries).

Idea credit: Lucius by Shiven Aggarwal (MIT): the character file changes tone, never permissions; a voice
alone never approves. No Lucius code is used.

Build the APK: `cd android && JAVA_HOME=<JDK 17> ./gradlew assembleDebug` (needs the Android SDK in `local.properties`).

## Wake word "Friday" (added 3 Dec)

- **PC** (`voice/pc/friday_listen.py`, user units in `voice/systemd/`): Vosk with a wake-only grammar spots
  a candidate; faster-whisper base.en checks the utterance starts with the wake word and writes down the command.
  Reply spoken with piper (en_GB jenny) and shown as a notification. Everything local; ~300 MB RAM.
  Install: copy the two units to `~/.config/systemd/user/`, `systemctl --user enable --now aos-cast-bridge aos-friday`.
  Env in `~/.config/aos/cast.env`. Python venv + models in `~/.local/share/aos-cast/` (vosk, faster-whisper).
- **Phone** (`WakeService.kt`): foreground service with the mic type (notification + mic dot always on).
  Vosk spotter + a full Vosk pass for the words after "Friday"; "Friday" alone chimes and hands over to the
  phone's own recognizer. Opens the reacting screen from the home screen or the lock screen only if
  "Display over other apps" is allowed. The Vosk model is copied into the app as assets at build time:
  `cp -r ~/.local/share/aos-cast/models/vosk-model-small-en-in-0.4 android/app/src/main/assets/vosk-en-in`
  then write `assets/vosk-en-in.files` (one path per line), as it is not in git.
- The name "Friday" is a personal persona file (`~/.config/aos/personas/operator.persona.md`), not the flavor.

## Gemini voice and live talk (ported from Lucius)

Put `GEMINI_STUDIO_KEY=...` (an AI Studio key) in `~/.config/aos/cast.env` and restart `aos-cast-bridge`. Then:

- `POST /v1/speak {text, agent?}` returns a WAV in the agent's Gemini voice (Kore, Puck, Leda by role). The PC listener uses it and falls back to piper.
- `POST /v1/live {agent?}` mints a one-use Gemini Live token with the persona, the core rules and only the `end_conversation` tool locked in. The phone opens the Live socket straight to Google with it, so the key never leaves the PC and a voice can talk but never act.

Without the key both answer 503 and everything works as before. `voice/gemini.ts` and `android/.../LiveTalk.kt` are ported from Lucius by Shiven Aggarwal (MIT; the notice is in each file).

Models: Live is `gemini-4-live` (fast mode, about 0.6 s to first audio); spoken replies use `gemini-3.8-flash-tts`.
Voices per persona: `voice_gemini: kore` (a preset) or `voice_gemini: voice_abc123` (a voice designed in AI Studio, spoken replies only) and `voice_live: aoede` (Live takes presets only; Google doesn't support designed voices in Gemini 4 Live).

### Live tools over aos (the buddy's access)

With `AOS_AGENDA_ENV` pointing at a file with `AOS_MCP_URL` and `AOS_MCP_TOKEN`, live voices get `aos_agenda`, `aos_tasks`, `aos_runs`, `aos_activity`, `aos_drafts` (needs `read_agenda`) and `aos_add_task` (needs `add_task`; always owner ayush, never auto). The phone and PC pass each call to `POST /v1/tool`, which checks the agent's permissions again and calls only those aos tools. Nothing sends, approves, deletes or finishes anything.
