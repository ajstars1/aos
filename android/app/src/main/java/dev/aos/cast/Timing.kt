package dev.aos.cast

import android.os.SystemClock

/**
 * Where the time goes in one conversation, sent to the bridge log when it ends (no adb needed).
 * Session marks count from the end of his wake sentence; turn numbers count from the end of his speech.
 */
class Timing(private val wakeToEnd: Long) {
  private val t0 = SystemClock.elapsedRealtime()
  private val marks = LinkedHashMap<String, Long>()
  private val turns = ArrayList<String>()
  @Volatile var path = "?"
  @Volatile private var voiceAt = t0
  @Volatile private var awaitPlay = false
  private var turnIn = -1L
  private var turnTtsAsk = -1L
  private var turnTtsGot = -1L
  private var turnPlay = -1L

  private fun now() = SystemClock.elapsedRealtime()

  /** First time only. */
  @Synchronized fun mark(name: String) { marks.putIfAbsent(name, now() - t0) }

  /** His voice is loud right now (the turn's clock starts at the last one). */
  fun voice() { if (!awaitPlay && turnIn < 0) voiceAt = now() }

  /** First audio (or, with designed voices, first words) back from Gemini this turn. */
  @Synchronized fun inbound() {
    if (turnIn >= 0) return
    turnIn = now() - voiceAt
    awaitPlay = true
    mark("in")
  }

  @Synchronized fun ttsAsk() { if (turnTtsAsk < 0) turnTtsAsk = now() - voiceAt; mark("ttsAsk") }
  @Synchronized fun ttsGot() { if (turnTtsGot < 0) turnTtsGot = now() - voiceAt; mark("ttsGot") }

  /** The speaker got its first sound this turn. */
  fun played() {
    if (!awaitPlay) return
    synchronized(this) {
      if (!awaitPlay) return
      awaitPlay = false
      turnPlay = now() - voiceAt
      mark("played")
    }
  }

  @Synchronized fun turnDone() {
    if (turnIn < 0) return
    turns.add("in=${turnIn}" + (if (turnTtsAsk >= 0) " ttsAsk=$turnTtsAsk ttsGot=$turnTtsGot" else "") + " play=${if (turnPlay >= 0) turnPlay else "-"}")
    turnIn = -1; turnTtsAsk = -1; turnTtsGot = -1; turnPlay = -1
  }

  @Synchronized fun line(agent: String, designed: Boolean): String =
    "timing $agent path=$path designed=$designed wake->end=${wakeToEnd}ms | " +
      marks.entries.joinToString(" ") { "${it.key}=${it.value}" } + " | " +
      turns.mapIndexed { i, t -> "t${i + 1}[$t]" }.joinToString(" ")
}
