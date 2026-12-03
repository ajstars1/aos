package dev.aos.cast

import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

enum class Phase { Setup, Idle, Listening, Thinking, Speaking }

/**
 * One place for what the screen shows, shared by the screen (tap to talk) and the
 * wake word service (say "Friday"). Compose reads these fields directly.
 */
object Hub {
  private val main = Handler(Looper.getMainLooper())
  private var app: Context? = null
  private var mouth: Mouth? = null

  var url by mutableStateOf("")
    private set
  var token by mutableStateOf("")
    private set
  /** The agent a tap on the orb talks to (chip picked in the app); null = the first one. */
  var picked by mutableStateOf<String?>(null)
  /** He has taught Friday his voice (wake only for him). */
  var voiceKnown by mutableStateOf(false)
  var phase by mutableStateOf(Phase.Setup)
  var status by mutableStateOf("Tap to talk")
  var heard by mutableStateOf("")
  var agent by mutableStateOf<Agent?>(null)
  var tierLine by mutableStateOf("")
  var reasons by mutableStateOf("")
  var reply by mutableStateOf("")
  var footer by mutableStateOf("")
  var cast by mutableStateOf<CastInfo?>(null)
  var level by mutableFloatStateOf(0f)
  /** The aos cast screen is in front: conversations show there, not on the overlay. */
  @Volatile var foreground = false
  /** True while the wake word service runs */
  var alwaysOn by mutableStateOf(false)
  /** Replies in the persona's designed voice (bridge TTS, a second or two slower) instead of the stock live voice. */
  var designedVoice by mutableStateOf(false)

  fun init(context: Context) {
    if (app != null) return
    val c = context.applicationContext
    app = c
    val prefs = c.getSharedPreferences("aos-cast", Context.MODE_PRIVATE)
    url = prefs.getString("url", "").orEmpty()
    token = prefs.getString("token", "").orEmpty()
    designedVoice = prefs.getBoolean("designedVoice", false)
    phase = if (configured()) Phase.Idle else Phase.Setup
    mouth = Mouth(c) { main.post { if (phase == Phase.Speaking) idle() } }
  }

  fun setDesigned(on: Boolean) {
    designedVoice = on
    app?.getSharedPreferences("aos-cast", Context.MODE_PRIVATE)?.edit()?.putBoolean("designedVoice", on)?.apply()
  }

  fun configured() = url.isNotBlank() && token.isNotBlank()

  fun save(newUrl: String, newToken: String) {
    url = newUrl.trim().trimEnd('/')
    token = newToken.trim()
    app?.getSharedPreferences("aos-cast", Context.MODE_PRIVATE)?.edit()
      ?.putString("url", url)?.putString("token", token)?.apply()
    phase = if (configured()) Phase.Idle else Phase.Setup
    status = "Tap to talk"
  }

  fun bridge() = Bridge(url, token)

  fun idle(message: String = "Tap to talk") {
    phase = if (configured()) Phase.Idle else Phase.Setup
    status = message
    level = 0f
  }

  fun clearTurn(heardText: String = "") {
    heard = heardText
    reply = ""
    reasons = ""
    agent = null
    tierLine = ""
  }

  fun speaking(): Boolean = phase == Phase.Speaking

  fun stopSpeaking() {
    mouth?.stop()
  }

  fun budgetLine(spent: Double, daily: Double?): String =
    "Today \$%.3f".format(spent) + (daily?.let { " of \$%.2f".format(it) } ?: "")

  suspend fun refreshCast() {
    if (!configured()) return
    try {
      val c = bridge().cast()
      cast = c
      footer = budgetLine(c.spentTodayUsd, c.dailyUsd) + c.warnings.joinToString("") { " · $it" }
    } catch (e: Exception) {
      status = e.message ?: "Can't reach the bridge"
    }
  }

  /** Send words to the bridge, show who answers, speak the reply. Returns the reply text, or null. Main thread. */
  suspend fun turn(text: String): String? {
    val t = text.trim()
    if (t.isEmpty() || !configured()) return null
    mouth?.stop()
    clearTurn(t)
    level = 0f
    phase = Phase.Thinking
    status = "Thinking"
    var out: String? = null
    try {
      bridge().turn(t) { e ->
        when (e) {
          is TurnEvent.Routed -> {
            agent = e.agent
            tierLine = "${e.tier} · ${e.model}"
            reasons = e.reasons.joinToString(" · ")
            status = "${e.agent.name} is thinking"
          }
          is TurnEvent.Replied -> {
            reply = e.text
            out = e.text
            footer = budgetLine(e.spentTodayUsd, cast?.dailyUsd) + if (e.ms > 0) " · %.1f s".format(e.ms / 1000.0) else ""
            val a = agent
            if (a != null && mouth?.say(e.text, a.voice) == true) {
              phase = Phase.Speaking
              status = "${a.name} is speaking"
            } else {
              idle()
            }
          }
          is TurnEvent.Failed -> idle(e.message)
        }
      }
      if (phase == Phase.Thinking) idle("No reply")
    } catch (e: Exception) {
      if (phase == Phase.Thinking) idle(e.message ?: "Can't reach the bridge")
    }
    return out
  }
}
