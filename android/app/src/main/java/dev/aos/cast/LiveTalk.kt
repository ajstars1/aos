package dev.aos.cast

// A live conversation with Gemini, from the wake word until the owner is done.
//
// Ported from Lucius by Shiven Aggarwal (mac/Sources/Lucius/Live.swift and Conversation.swift, at commit 16220b7),
// under the MIT licence:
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
// Changes for aos: Kotlin + OkHttp + AudioRecord/AudioTrack; the token comes from the aos bridge, which locks the
// persona, the core rules and the one tool (end_conversation) into it, so the phone never holds a Google key and a
// voice can talk but never act. The audio from just before the wake word goes first, so "Friday, are you here" is
// heard as one sentence.

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.util.Base64
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.TimeUnit
import kotlin.math.sqrt

object LiveWire {
  const val END_TOOL = "end_conversation"
  const val IN_RATE = 16000
  const val OUT_RATE = 24000

  fun url(token: String): String =
    "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1alpha.GenerativeService." +
      "BidiGenerateContentConstrained?access_token=" + URLEncoder.encode(token, "UTF-8")

  fun setup(model: String): String =
    JSONObject().put("setup", JSONObject().put("model", if (model.startsWith("models/")) model else "models/$model")).toString()

  fun audio(pcm: ByteArray, n: Int = pcm.size): String =
    JSONObject().put(
      "realtimeInput",
      JSONObject().put("audio", JSONObject().put("data", Base64.encodeToString(pcm, 0, n, Base64.NO_WRAP)).put("mimeType", "audio/pcm;rate=$IN_RATE")),
    ).toString()

  fun toolResponse(id: String, name: String, output: String = "ok", error: Boolean = false): String =
    JSONObject().put(
      "toolResponse",
      JSONObject().put(
        "functionResponses",
        JSONArray().put(
          JSONObject().put("id", id).put("name", name)
            .put("response", JSONObject().put(if (error) "error" else "output", output).put("scheduling", "WHEN_IDLE")),
        ),
      ),
    ).toString()

  /** What one server message carries; every part, since one message can hold several. */
  data class In(
    val ready: Boolean = false,
    val audio: List<String> = emptyList(),
    val heard: String = "",
    val said: String = "",
    val interrupted: Boolean = false,
    val turnComplete: Boolean = false,
    val calls: List<Call> = emptyList(),
    val goAway: Boolean = false,
  )

  data class Call(val id: String, val name: String, val args: JSONObject)

  fun parse(text: String): In {
    val m = try { JSONObject(text) } catch (_: Exception) { return In() }
    val c = m.optJSONObject("serverContent")
    val parts = c?.optJSONObject("modelTurn")?.optJSONArray("parts")
    val audio = buildList {
      if (parts != null) for (i in 0 until parts.length()) parts.optJSONObject(i)?.optJSONObject("inlineData")?.optString("data")?.takeIf { it.isNotEmpty() }?.let(::add)
    }
    val fns = m.optJSONObject("toolCall")?.optJSONArray("functionCalls")
    val calls = buildList {
      if (fns != null) for (i in 0 until fns.length()) fns.optJSONObject(i)?.let { add(Call(it.optString("id"), it.optString("name"), it.optJSONObject("args") ?: JSONObject())) }
    }
    return In(
      ready = m.has("setupComplete"),
      audio = audio,
      heard = c?.optJSONObject("inputTranscription")?.optString("text").orEmpty(),
      said = c?.optJSONObject("outputTranscription")?.optString("text").orEmpty(),
      interrupted = c?.optBoolean("interrupted") == true,
      turnComplete = c?.optBoolean("turnComplete") == true,
      calls = calls,
      goAway = m.has("goAway"),
    )
  }
}

/**
 * One conversation. [run] returns when it ends: end_conversation, [quietMs] of nobody talking, the socket closing,
 * or the coroutine being cancelled. Callbacks come on the main thread.
 */
private const val SPEECH_RMS = 0.015f
/** End of a sentence: . ! ? or the Hindi danda, then a space. */
private val SENTENCE_END = Regex("[.!?\u0964]+[\"')]?\\s")

class LiveTalk(
  private val live: LiveToken,
  private val prefix: List<ShortArray>,
  /** Debug builds: a typed question sent once the session is ready. */
  private val ask: String? = null,
  private val onHeard: (String) -> Unit,
  private val onSaid: (String) -> Unit,
  private val onSpeaking: (Boolean) -> Unit,
  private val onLevel: (Float) -> Unit,
  /** Runs an aos tool through the bridge, which checks it; returns the text or throws. */
  private val tool: suspend (name: String, args: JSONObject) -> String,
  /** Each finished turn: what was heard, what was said (for the log). */
  private val onTurn: (heard: String, said: String) -> Unit = { _, _ -> },
  private val quietMs: Long = 12_000,
  /** Designed-voice mode: Live's own audio is dropped and each reply is spoken by this (bridge TTS, WAV bytes). */
  private val speak: (suspend (String) -> ByteArray?)? = null,
  /** Gemini Live through the bridge (/v1/live/ws): the phone never needs to reach Google. Direct only if this fails. */
  private val relay: Request? = null,
  /** Latency marks for this talk (sent to the bridge log at the end). */
  private val timing: Timing? = null,
) {
  /** Replies still being turned into speech by [speak]. */
  private val speaking = java.util.concurrent.atomic.AtomicInteger(0)
  /** Sentences being spoken, in order: each fetched at once, played as soon as it and those before it are ready. */
  private val sentences = Channel<Pair<Int, Deferred<ByteArray?>>>(Channel.UNLIMITED)
  /** How much of this turn's reply has gone to [speak]. */
  private var spokenTo = 0

  private fun sayPart(text: String) {
    val t = text.trim()
    val fn = speak ?: return
    if (t.isEmpty() || !t.any { it.isLetterOrDigit() }) return
    speaking.incrementAndGet()
    val gen = flushes.get()
    timing?.ttsAsk()
    sentences.trySend(gen to io.async { runCatching { fn(t).also { timing?.ttsGot() } }.onFailure { Log.w("aos-live", "speak failed: ${it.message}") }.getOrNull() })
  }

  /** Sends each finished sentence of the reply so far (at least ~25 characters at a time). */
  private fun sayFinished(reply: String) {
    if (spokenTo > reply.length) spokenTo = reply.length
    var cut = -1
    for (m in SENTENCE_END.findAll(reply, spokenTo)) if (m.range.last + 1 - spokenTo >= 25) cut = m.range.last + 1
    if (cut > spokenTo) { sayPart(reply.substring(spokenTo, cut)); spokenTo = cut }
  }

  private fun startSpeaker() {
    if (speak != null) io.launch {
      for ((gen, wav) in sentences) {
        try {
          val pcm = runCatching { wav.await()?.let { pcmOfWav(it, LiveWire.OUT_RATE) } }.onFailure { Log.e("aos-live", "designed voice failed", it); Crash.note(it) }.getOrNull()
          if (pcm != null && gen == flushes.get()) outQueue.put(pcm)
        } finally {
          speaking.decrementAndGet()
        }
      }
    }
  }

  // A failure in any background job is logged and ends this talk, never the app.
  private val io = CoroutineScope(Dispatchers.IO + kotlinx.coroutines.CoroutineExceptionHandler { _, e -> Log.e("aos-live", "background job failed", e); Crash.note(e) })
  private val http = OkHttpClient.Builder().readTimeout(0, TimeUnit.MILLISECONDS).pingInterval(20, TimeUnit.SECONDS).build()
  private val done = CompletableDeferred<String>()
  private val waiting = ArrayList<String>()
  @Volatile private var ready = false
  @Volatile private var lastActive = System.currentTimeMillis()
  @Volatile private var framesWritten = 0L
  @Volatile private var lastAudioEnd = 0L
  @Volatile private var ending = false
  private var ws: WebSocket? = null
  private var heard = StringBuilder()
  private var said = StringBuilder()
  private var turns = 0
  /** Finished turns so far, and what he has said in the turn under way (for the phone's call check). */
  val turnCount: Int get() = turns
  /** Don't close for quiet before this (e.g. while he decides on "calling X, ok?"). */
  @Volatile var holdUntil = 0L
  fun heardNow(): String = heard.toString()
  // Everything he said this conversation, never reset: his words often arrive after the model's reply,
  // so anything that needs "what he said since X" reads from a mark in here, not from the current turn.
  private val allHeard = StringBuilder()
  private var reported = 0
  val heardMark: Int get() = synchronized(allHeard) { allHeard.length }
  /** True when this conversation began from typed/debug text, not his voice: no calls from it. */
  val typed: Boolean get() = ask != null
  // Where his words stood when each of Friday's turns finished (turn number -> mark).
  private val turnEnds = java.util.concurrent.ConcurrentHashMap<Int, Int>()
  fun turnEndMark(turn: Int): Int? = turnEnds[turn]
  private val turnEndTimes = java.util.concurrent.ConcurrentHashMap<Int, Long>()
  fun turnEndTime(turn: Int): Long? = turnEndTimes[turn]
  /** His voiced mic audio (last ~10 s), for the voiceprint check on a spoken answer. */
  private val voiced = java.util.ArrayDeque<Pair<Long, ShortArray>>()
  fun voiceSince(at: Long): List<ShortArray> = synchronized(voiced) { voiced.filter { it.first >= at }.map { it.second } }
  fun heardSince(mark: Int): String = synchronized(allHeard) { allHeard.substring(mark.coerceIn(0, allHeard.length)) }
  @Volatile private var checked = false // was the first thing heard really for us?

  private val track: AudioTrack = AudioTrack.Builder()
    .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANT).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
    .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT).setSampleRate(LiveWire.OUT_RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
    .setBufferSizeInBytes(maxOf(AudioTrack.getMinBufferSize(LiveWire.OUT_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT) * 4, LiveWire.OUT_RATE * 2))
    .setTransferMode(AudioTrack.MODE_STREAM)
    .build()

  // Gemini sends audio faster than it plays: a queue and one writer thread, so the socket reader never blocks.
  private val outQueue = java.util.concurrent.LinkedBlockingQueue<ByteArray>()
  private val flushes = java.util.concurrent.atomic.AtomicInteger(0)
  private val writer = Thread {
    try {
      while (true) {
        val pcm = outQueue.take()
        if (pcm.isEmpty()) break
        val gen = flushes.get()
        var off = 0
        while (off < pcm.size && gen == flushes.get()) {
          val n = track.write(pcm, off, minOf(4800, pcm.size - off))
          if (n <= 0) break
          off += n
          framesWritten += n / 2
          timing?.played()
        }
      }
    } catch (_: InterruptedException) {
    } catch (e: Throwable) {
      // The speaker went away mid-write (released at the end, or a device change): stop playing, don't crash.
      Log.e("aos-live", "playback failed", e)
      Crash.note(e)
    }
  }.apply { isDaemon = true; name = "aos-live-out" }

  /** Friday's voice still coming out of the speaker (frames written but not played yet). */
  private fun playing(): Boolean = framesWritten - (track.playbackHeadPosition.toLong() and 0xffffffffL) > 0 || outQueue.isNotEmpty() || speaking.get() > 0

  /** Echo guard: while she talks and for 0.7 s after, the mic sends silence, so she never hears herself. */
  private fun guarded(): Boolean {
    val now = System.currentTimeMillis()
    if (playing()) { lastAudioEnd = now; return true }
    return now - lastAudioEnd < 700
  }

  private fun send(text: String) {
    synchronized(waiting) {
      if (!ready) { waiting.add(text); return }
    }
    ws?.send(text)
  }

  private fun pcmBytes(s: ShortArray, n: Int = s.size): ByteArray {
    val b = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
    for (i in 0 until n) b.putShort(s[i])
    return b.array()
  }

  @SuppressLint("MissingPermission") // the wake service checked RECORD_AUDIO
  suspend fun run(scope: CoroutineScope): String {
    startSpeaker()
    val main = CoroutineScope(Dispatchers.Main)
    fun connect(req: Request, viaBridge: Boolean) {
      timing?.path = if (viaBridge) "relay" else "direct"
      var opened = false
      ws = http.newWebSocket(req, object : WebSocketListener() {
        override fun onOpen(webSocket: WebSocket, response: Response) { opened = true; timing?.mark("open") }
        override fun onMessage(webSocket: WebSocket, text: String) = safely(text, main)
        override fun onMessage(webSocket: WebSocket, bytes: okio.ByteString) = safely(bytes.utf8(), main)
        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
          done.complete(if (code == 1000) "closed" else "Gemini closed: $reason")
        }
        override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
          if (viaBridge && !opened && !done.isCompleted) {
            // An older bridge without the relay, or a blip: try Google directly once.
            Log.w("aos-live", "relay failed (${response?.code ?: t.message}), going direct")
            connect(Request.Builder().url(LiveWire.url(live.token)).build(), viaBridge = false)
            return
          }
          done.complete("Gemini Live failed${if (viaBridge) " (via your PC)" else ""}: ${t.message ?: response?.message ?: "no answer"}")
        }
      })
      ws?.send(LiveWire.setup(live.model))
    }
    if (relay != null) connect(relay, viaBridge = true) else connect(Request.Builder().url(LiveWire.url(live.token)).build(), viaBridge = false)
    // What was said with the wake word goes first.
    for (c in prefix) send(LiveWire.audio(pcmBytes(c)))
    ask?.let { send(JSONObject().put("realtimeInput", JSONObject().put("text", it)).toString()) }

    track.play()
    writer.start()
    val min = AudioRecord.getMinBufferSize(LiveWire.IN_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
    // VOICE_RECOGNITION: clean audio and no call-mode routing (that made her voice thin and choppy).
    // Echo is handled by the guard below instead.
    val mic = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, LiveWire.IN_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, LiveWire.IN_RATE))
    val aec = if (AcousticEchoCanceler.isAvailable()) AcousticEchoCanceler.create(mic.audioSessionId)?.apply { enabled = true } else null
    val ns = if (NoiseSuppressor.isAvailable()) NoiseSuppressor.create(mic.audioSessionId)?.apply { enabled = true } else null
    val pump: Job = scope.launch(Dispatchers.IO) {
      mic.startRecording()
      val buf = ShortArray(LiveWire.IN_RATE / 20) // 50 ms
      var wasTalking = false
      while (isActive && !done.isCompleted) {
        val n = mic.read(buf, 0, buf.size)
        if (n <= 0) continue
        var sum = 0.0
        for (i in 0 until n) sum += (buf[i] / 32768.0) * (buf[i] / 32768.0)
        val rms = sqrt(sum / n).toFloat()
        withContext(Dispatchers.Main) { onLevel(minOf(1f, rms * 12f)) }
        // The phone's own speaker is loud and close: while she talks Gemini hears silence (no cutting in by voice).
        val talking = guarded()
        if (talking != wasTalking) { wasTalking = talking; withContext(Dispatchers.Main) { onSpeaking(talking) } }
        send(LiveWire.audio(pcmBytes(if (talking) ShortArray(n) else buf, n)))
        if (talking) lastActive = System.currentTimeMillis()
        // His own voice keeps the conversation open too (transcripts lag, and a long sentence can outlast the timer).
        if (!talking && rms > SPEECH_RMS) {
          timing?.voice()
          lastActive = System.currentTimeMillis()
          synchronized(voiced) { voiced.add(lastActive to buf.copyOf(n)); while (voiced.size > 200) voiced.removeFirst() }
        }
        val quiet = System.currentTimeMillis() - lastActive
        if (!talking && quiet > quietMs && System.currentTimeMillis() > holdUntil) done.complete("quiet")
      }
    }
    val why = try { done.await() } finally {
      pump.cancel()
      // Let a goodbye finish playing.
      var waited = 0
      while (playing() && waited++ < 150) delay(100)
      // Stop the writer before the speaker is released under it.
      flushes.incrementAndGet()
      outQueue.clear()
      outQueue.put(ByteArray(0))
      runCatching { writer.join(1_000) }
      runCatching { mic.stop() }
      mic.release()
      aec?.release()
      ns?.release()
      runCatching { track.stop() }
      track.release()
      ws?.close(1000, null)
      http.dispatcher.executorService.shutdown()
      withContext(Dispatchers.Main) { onSpeaking(false); onLevel(0f) }
    }
    Log.i("aos-live", "ended: $why turns=$turns")
    return why
  }

  /** Ends the conversation now (the floating card was tapped). */
  /** A note to the model mid-conversation (the bridge's claim-check correction). */
  fun note(text: String) = send(JSONObject().put("realtimeInput", JSONObject().put("text", text)).toString())

  /** Ends this session so the service reconnects with a fresh token (new tools), keeping the conversation. */
  /** Close right after the reply being spoken now (a job went to aos: the overlay steps aside). */
  fun finishAfterReply() { ending = true }

  fun refresh(why: String) { done.complete("refresh: $why") }

  fun stop() {
    done.complete("stopped")
  }

  /** One message from Gemini; a bad one ends this talk with the reason instead of crashing the app. */
  private fun safely(text: String, main: CoroutineScope) {
    try {
      handle(text, main)
    } catch (e: Throwable) {
      Log.e("aos-live", "message failed", e)
      Crash.note(e)
      done.complete("Something broke: ${e.javaClass.simpleName}")
    }
  }

  private fun handle(text: String, main: CoroutineScope) {
    val m = LiveWire.parse(text)
    if (m.ready) {
      timing?.mark("setup")
      val queued = synchronized(waiting) { ready = true; waiting.toList().also { waiting.clear() } }
      for (q in queued) ws?.send(q)
    }
    if (m.audio.isNotEmpty() || m.heard.isNotEmpty() || m.said.isNotEmpty() || m.calls.isNotEmpty()) lastActive = System.currentTimeMillis()
    if (m.audio.isNotEmpty() && speak == null) timing?.inbound()
    if (m.said.isNotEmpty() && speak != null) timing?.inbound()
    if (m.interrupted) {
      flushes.incrementAndGet()
      outQueue.clear()
      spokenTo = said.length
      track.pause(); track.flush(); track.play()
      framesWritten = (track.playbackHeadPosition.toLong() and 0xffffffffL)
      main.launch { onSpeaking(false) }
    }
    if (speak == null) for (b64 in m.audio) {
      outQueue.put(Base64.decode(b64, Base64.DEFAULT))
    }
    if (m.heard.isNotEmpty()) {
      heard.append(m.heard)
      synchronized(allHeard) { allHeard.append(m.heard) }
      if (!checked && ask == null && heard.split(' ').count { it.isNotBlank() } >= 2) {
        checked = true
        if (!WakeLogic.addressedTo(heard.toString(), live.agent.id)) {
          // The spotter fired on something else (a video, a mention): close before she answers.
          Log.i("aos-live", "not for us: '${heard.toString().trim()}'")
          flushes.incrementAndGet(); outQueue.clear()
          runCatching { track.pause(); track.flush() }
          done.complete("not for us")
          return
        }
      }
      val h = heard.toString().trim()
      main.launch { onHeard(h) }
      if (WakeLogic.wantsOut(h, WakeService.WAKE)) {
        // "bye" / "cancel" / "stop" on its own: close if nothing more comes in 0.7 s, without waiting for the model.
        val mine = heard
        main.launch {
          delay(700)
          if (heard === mine && mine.toString().trim() == h) {
            Log.i("aos-live", "closed by '$h'")
            flushes.incrementAndGet(); outQueue.clear()
            runCatching { track.pause(); track.flush() }
            done.complete("closed")
          }
        }
      }
    }
    if (m.said.isNotEmpty()) {
      said.append(m.said)
      if (speak != null) sayFinished(said.toString())
      val s = said.toString().trim()
      main.launch { onSaid(s) }
    }
    if (m.turnComplete) {
      timing?.turnDone()
      if (said.isNotBlank()) {
        checked = true
        turns++
        turnEnds[turns] = heardMark
        turnEndTimes[turns] = System.currentTimeMillis()
        val h = heard.toString().trim()
        val s = said.toString().trim()
        Log.i("aos-live", "turn $turns heard='$h' said='$s'")
        if (speak != null) { val r = said.toString(); if (spokenTo < r.length) sayPart(r.substring(spokenTo)) }
        // Report the turn a moment later, with his words as they finally came in (they lag the reply).
        main.launch {
          // His words lag the reply: wait up to 5 s for them before logging "(no words caught)".
          var waited = 0
          do { delay(500); waited += 500 } while (waited < 5_000 && (waited < 1_500 || synchronized(allHeard) { allHeard.length == reported }))
          val words = synchronized(allHeard) { allHeard.substring(reported).trim().also { reported = allHeard.length } }
          onTurn(words.ifBlank { h }, s)
        }
      }
      heard = StringBuilder()
      said = StringBuilder()
      spokenTo = 0
      if (ending) done.complete("ended")
    }
    for (c in m.calls) {
      if (c.name == LiveWire.END_TOOL) {
        ws?.send(LiveWire.toolResponse(c.id, c.name))
        ending = true
        // If no goodbye turn follows, close shortly.
        main.launch { delay(2_500); done.complete("ended") }
        continue
      }
      io.launch {
        val reply = try { LiveWire.toolResponse(c.id, c.name, tool(c.name, c.args)) } catch (e: Exception) {
          LiveWire.toolResponse(c.id, c.name, e.message ?: "aos did not answer", error = true)
        }
        lastActive = System.currentTimeMillis()
        ws?.send(reply)
      }
    }
    if (m.goAway) done.complete("Gemini asked to reconnect")
  }
}

/** 16-bit mono PCM out of a WAV file, resampled (linear) to [rate] when it differs; null if it is not one. */
internal fun pcmOfWav(wav: ByteArray, rate: Int): ByteArray? {
  if (wav.size < 44 || String(wav, 0, 4) != "RIFF" || String(wav, 8, 4) != "WAVE") return null
  val b = ByteBuffer.wrap(wav).order(ByteOrder.LITTLE_ENDIAN)
  var srcRate = rate
  var channels = 1
  var at = 12
  while (at + 8 <= wav.size) {
    val id = String(wav, at, 4)
    val len = b.getInt(at + 4)
    if (id == "fmt ") { channels = b.getShort(at + 10).toInt().coerceAtLeast(1); srcRate = b.getInt(at + 12) }
    if (id == "data") {
      val end = if (len < 0 || at + 8 + len > wav.size) wav.size else at + 8 + len
      val n = (end - at - 8) / (2 * channels)
      val src = ShortArray(n) { b.getShort(at + 8 + it * 2 * channels) }
      if (srcRate == rate) return ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN).apply { src.forEach { putShort(it) } }.array()
      val m = (n.toLong() * rate / srcRate).toInt()
      val out = ByteBuffer.allocate(m * 2).order(ByteOrder.LITTLE_ENDIAN)
      for (i in 0 until m) {
        val x = i.toDouble() * srcRate / rate
        val j = x.toInt().coerceAtMost(n - 1)
        val k = (j + 1).coerceAtMost(n - 1)
        out.putShort((src[j] + (src[k] - src[j]) * (x - j)).toInt().toShort())
      }
      return out.array()
    }
    at += 8 + len + (len and 1)
  }
  return null
}
