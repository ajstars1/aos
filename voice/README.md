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
