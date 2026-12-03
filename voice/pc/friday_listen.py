#!/usr/bin/env python3
"""Always-listening wake word for the PC: say "Friday, ..." and the cast answers.

Two stages, both on this machine, both free:
  1. Vosk with a tiny grammar (just the wake phrases) spots a candidate. Cheap, runs all the time.
  2. faster-whisper (base.en) transcribes only that utterance and confirms it starts with the
     wake word. This throws away "I fried it yesterday" and "the meeting is on Friday", and gives
     the command ("are you here") in the same breath.
If nothing follows the wake word, it chimes and listens for the command.
The command goes to the local voice bridge as text; the reply is spoken with piper and shown as
a desktop notification. Audio never leaves the machine; only the transcribed words reach the bridge,
and the bridge sends only those words to a model.

Env (all optional): AOS_CAST_HOME (~/.local/share/aos-cast), AOS_VOICE_URL (http://127.0.0.1:8787),
AOS_WAKE_NAME (friday), AOS_PIPER_VOICE, AOS_WHISPER_MODEL (base.en).
"""

from __future__ import annotations

import json
import math
import os
import queue
import re
import struct
import subprocess
import sys
import tempfile
import threading
import time
import urllib.request
import wave
from collections import deque
from pathlib import Path

import numpy as np
import vosk
from faster_whisper import WhisperModel

HOME = Path(os.environ.get("AOS_CAST_HOME", Path.home() / ".local/share/aos-cast"))
BRIDGE = os.environ.get("AOS_VOICE_URL", "http://127.0.0.1:8787").rstrip("/")
WAKE = os.environ.get("AOS_WAKE_NAME", "friday").lower()
PIPER = Path.home() / ".local/share/piper-tts/venv/bin/piper"
PIPER_VOICE = Path(os.environ.get("AOS_PIPER_VOICE", HOME / "voices/en_GB-jenny_dioco-medium.onnx"))
VOSK_MODEL = HOME / "models/vosk-model-small-en-in-0.4"
WHISPER = os.environ.get("AOS_WHISPER_MODEL", "base.en")
TOKEN_FILE = Path.home() / ".config/aos/voice-token"

RATE = 16000
CHUNK = 1600  # 0.1 s of 16-bit mono
PRE_ROLL_S = 1.5  # audio kept from before the spotter fired
END_SILENCE_S = 0.8
MAX_UTTERANCE_S = 12

# Whisper spellings of the wake word seen in tests (Indian and British voices).
WAKE_FORMS = {
    "friday": r"(fri\s?-?day|fry\s?day|fridays?|fridey|frady|fradi|fadi|fraidy)",
}
FILLER = r"(hey|hi|ok|okay|oh|so|yo|arre)"


def log(msg: str) -> None:
    print(time.strftime("%H:%M:%S"), msg, flush=True)


def wake_regex(name: str) -> re.Pattern[str]:
    form = WAKE_FORMS.get(name, re.escape(name))
    return re.compile(rf"^\s*(?:{FILLER}[\s,.!]+)?{form}\b[\s,.!?:;-]*(?P<cmd>.*)$", re.IGNORECASE | re.DOTALL)


def split_wake(text: str, rx: re.Pattern[str]) -> str | None:
    """None if the text doesn't start with the wake word; else the command after it (may be '')."""
    m = rx.match(text.strip())
    if not m:
        return None
    return m.group("cmd").strip()


class Mic:
    """pw-record into a queue of 0.1 s chunks, on its own thread."""

    def __init__(self) -> None:
        self.q: queue.Queue[bytes] = queue.Queue(maxsize=600)
        # AOS_MIC_CMD: any command that writes 16 kHz mono s16 to stdout (tests feed a file this way)
        cmd = os.environ.get("AOS_MIC_CMD")
        argv = ["sh", "-c", cmd] if cmd else ["pw-record", "--rate", str(RATE), "--channels", "1", "--format", "s16", "-"]
        self.proc = subprocess.Popen(argv, stdout=subprocess.PIPE, stderr=subprocess.DEVNULL)
        threading.Thread(target=self._pump, daemon=True).start()

    def _pump(self) -> None:
        assert self.proc.stdout
        while True:
            b = self.proc.stdout.read(CHUNK * 2)
            if not b:
                log("mic stream ended")
                os._exit(1)  # systemd restarts us
            try:
                self.q.put_nowait(b)
            except queue.Full:
                self.q.get_nowait()
                self.q.put_nowait(b)

    def read(self, timeout: float | None = None) -> bytes | None:
        try:
            return self.q.get(timeout=timeout)
        except queue.Empty:
            return None

    def flush(self) -> None:
        while not self.q.empty():
            self.q.get_nowait()


def rms(b: bytes) -> float:
    a = np.frombuffer(b, np.int16).astype(np.float32)
    return float(np.sqrt(np.mean(a * a))) if len(a) else 0.0


class Noise:
    """Running noise floor, so 'silence' adapts to the room."""

    def __init__(self) -> None:
        self.floor = 300.0

    def update(self, level: float) -> None:
        if level < self.floor * 2.5:
            self.floor = 0.97 * self.floor + 0.03 * max(level, 50.0)

    def speech(self, level: float) -> bool:
        return level > max(self.floor * 2.2, 400.0)


def record_until_silence(mic: Mic, noise: Noise, start: list[bytes], wait_s: float) -> bytes:
    """Keep reading until END_SILENCE_S of quiet after speech (or no speech in wait_s)."""
    chunks = list(start)
    heard = any(noise.speech(rms(c)) for c in start)
    quiet = 0.0
    begun = time.time()
    while True:
        c = mic.read(timeout=1.0)
        if c is None:
            break
        chunks.append(c)
        lvl = rms(c)
        if noise.speech(lvl):
            heard, quiet = True, 0.0
        else:
            quiet += 0.1
        if heard and quiet >= END_SILENCE_S:
            break
        if not heard and time.time() - begun > wait_s:
            break
        if len(chunks) * 0.1 > MAX_UTTERANCE_S:
            break
    return b"".join(chunks) if heard else b""


class Voice:
    gemini_ok = True  # flips off for 10 min after a 503 (no key) so we don't ask every turn
    gemini_retry = 0.0

    def _gemini(self, text: str, agent: str | None) -> bool:
        """The agent's Gemini voice through the bridge (/v1/speak). False: use piper."""
        if not self.gemini_ok and time.time() < self.gemini_retry:
            return False
        try:
            token = os.environ.get("AOS_VOICE_TOKEN") or TOKEN_FILE.read_text().strip()
            req = urllib.request.Request(
                f"{BRIDGE}/v1/speak", data=json.dumps({"text": text, "agent": agent}).encode(),
                headers={"authorization": f"Bearer {token}", "content-type": "application/json"}, method="POST",
            )
            with urllib.request.urlopen(req, timeout=30) as res:
                wav = res.read()
        except Exception as e:  # noqa: BLE001 - any failure falls back to piper
            self.gemini_ok, self.gemini_retry = False, time.time() + 600
            log(f"gemini voice off for now: {e}")
            return False
        self.gemini_ok = True
        fd, path = tempfile.mkstemp(prefix="aos-gem-", suffix=".wav")
        with os.fdopen(fd, "wb") as f:
            f.write(wav)
        try:
            self.play(path)
        finally:
            os.unlink(path)
        return True

    def __init__(self) -> None:
        self.chime_wav = self._tone([880, 1320], 0.09)
        self.done_wav = self._tone([660], 0.07)

    def _tone(self, freqs: list[int], each_s: float) -> str:
        fd, path = tempfile.mkstemp(prefix="aos-chime-", suffix=".wav")
        os.close(fd)
        with wave.open(path, "wb") as w:
            w.setnchannels(1)
            w.setsampwidth(2)
            w.setframerate(22050)
            frames = bytearray()
            for f in freqs:
                n = int(22050 * each_s)
                for i in range(n):
                    env = min(1.0, i / 200, (n - i) / 400)
                    frames += struct.pack("<h", int(9000 * env * math.sin(2 * math.pi * f * i / 22050)))
            w.writeframes(bytes(frames))
        return path

    def play(self, path: str) -> None:
        if os.environ.get("AOS_MUTE") == "1":
            return
        subprocess.run(["pw-play", path], stderr=subprocess.DEVNULL, check=False)

    def say(self, text: str, agent: str | None = None) -> None:
        if os.environ.get("AOS_MUTE") == "1":
            return
        if self._gemini(text, agent):
            return
        if not PIPER.exists() or not PIPER_VOICE.exists():
            subprocess.run(["spd-say", "-w", text], check=False)
            return
        fd, path = tempfile.mkstemp(prefix="aos-say-", suffix=".wav")
        os.close(fd)
        try:
            subprocess.run([str(PIPER), "-q", "-m", str(PIPER_VOICE), "-f", path], input=text.encode(),
                           stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, check=True)
            self.play(path)
        except subprocess.CalledProcessError:
            subprocess.run(["spd-say", "-w", text], check=False)
        finally:
            os.unlink(path)


def notify(title: str, body: str, replace_id: str = "aos-friday") -> None:
    subprocess.run(["notify-send", "-a", "aos", "-h", f"string:x-canonical-private-synchronous:{replace_id}",
                    title, body[:400]], check=False, stderr=subprocess.DEVNULL)


def ask_bridge(text: str) -> tuple[str, str, str]:
    """Returns (agent name, reply, agent id). Raises on failure."""
    token = os.environ.get("AOS_VOICE_TOKEN") or TOKEN_FILE.read_text().strip()
    req = urllib.request.Request(
        f"{BRIDGE}/v1/turn", data=json.dumps({"text": text}).encode(),
        headers={"authorization": f"Bearer {token}", "content-type": "application/json"}, method="POST",
    )
    name, reply, agent_id = "aos", "", "operator"
    with urllib.request.urlopen(req, timeout=100) as res:
        for line in res:
            if not line.strip():
                continue
            m = json.loads(line)
            if m.get("type") == "route":
                name = m["agent"]["name"]
                agent_id = m["agent"]["id"]
                notify(f"{name} is thinking", m.get("heard", ""))
            elif m.get("type") == "reply":
                reply = m["text"]
            elif m.get("type") == "error":
                raise RuntimeError(m.get("message", "error"))
    return name, reply, agent_id


def to_float(pcm: bytes) -> np.ndarray:
    return np.frombuffer(pcm, np.int16).astype(np.float32) / 32768.0


def main() -> None:
    vosk.SetLogLevel(-1)
    rx = wake_regex(WAKE)
    grammar = json.dumps([WAKE, f"hey {WAKE}", f"okay {WAKE}", f"hi {WAKE}", "[unk]"])
    spot_model = vosk.Model(str(VOSK_MODEL))
    whisper = WhisperModel(WHISPER, device="cpu", compute_type="int8",
                           download_root=str(HOME / "models/whisper"), cpu_threads=2)
    title = WAKE.capitalize()

    def transcribe(pcm: bytes) -> str:
        segs, _ = whisper.transcribe(to_float(pcm), language="en", beam_size=1, without_timestamps=True,
                                     initial_prompt=f"{title}, ", vad_filter=False)
        return " ".join(s.text for s in segs).strip()

    mic = Mic()
    voice = Voice()
    noise = Noise()
    ring: deque[bytes] = deque(maxlen=int(PRE_ROLL_S * 10))
    spotter = vosk.KaldiRecognizer(spot_model, RATE, grammar)
    log(f"listening for '{title}' (bridge {BRIDGE})")

    while True:
        c = mic.read()
        if c is None:
            continue
        ring.append(c)
        noise.update(rms(c))
        final = spotter.AcceptWaveform(c)
        text = json.loads(spotter.Result() if final else spotter.PartialResult()).get("text" if final else "partial", "")
        if WAKE not in text.split():
            continue

        # Stage 2: take this utterance (with pre-roll) and let whisper decide.
        spotter.Reset()
        pcm = record_until_silence(mic, noise, list(ring), wait_s=2.0)
        ring.clear()
        if not pcm:
            continue
        heard = transcribe(pcm)
        command = split_wake(heard, rx)
        if command is None:
            log(f"spotter fired, whisper heard {heard!r}: not for us")
            continue
        log(f"wake: {heard!r}")
        if not command:
            notify(f"{title} is listening", "Go ahead")
            voice.play(voice.chime_wav)
            mic.flush()
            pcm = record_until_silence(mic, noise, [], wait_s=5.0)
            command = transcribe(pcm) if pcm else ""
            if not command:
                notify(title, "Didn't catch that")
                continue
        else:
            voice.play(voice.chime_wav)
        log(f"command: {command!r}")
        try:
            name, reply, agent_id = ask_bridge(f"{title}, {command}")
        except Exception as e:  # noqa: BLE001 - any failure is spoken, the loop keeps going
            log(f"bridge error: {e}")
            notify(title, f"Can't reach the bridge: {e}")
            voice.say("Sorry, I can't reach the bridge right now.")
            mic.flush()
            continue
        notify(name, reply)
        log(f"{name}: {reply!r}")
        voice.say(reply, agent_id)
        mic.flush()  # don't hear ourselves
        spotter.Reset()


if __name__ == "__main__":
    try:
        main()
    except KeyboardInterrupt:
        sys.exit(0)
