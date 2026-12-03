package dev.aos.cast

import android.app.Application
import android.content.Context
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

enum class Phase { Setup, Idle, Listening, Thinking, Speaking }

class CastViewModel(app: Application) : AndroidViewModel(app) {
  private val prefs = app.getSharedPreferences("aos-cast", Context.MODE_PRIVATE)
  private val main = Handler(Looper.getMainLooper())
  private val ears = Ears(app)
  private val mouth = Mouth(app) { main.post { if (phase == Phase.Speaking) phase = Phase.Idle } }
  private var job: Job? = null

  var url by mutableStateOf(prefs.getString("url", "").orEmpty())
    private set
  var token by mutableStateOf(prefs.getString("token", "").orEmpty())
    private set

  var phase by mutableStateOf(if (url.isBlank() || token.isBlank()) Phase.Setup else Phase.Idle)
    private set
  var status by mutableStateOf("Tap to talk")
    private set
  var heard by mutableStateOf("")
    private set
  var agent by mutableStateOf<Agent?>(null)
    private set
  var tierLine by mutableStateOf("")
    private set
  var reasons by mutableStateOf("")
    private set
  var reply by mutableStateOf("")
    private set
  var footer by mutableStateOf("")
    private set
  var cast by mutableStateOf<CastInfo?>(null)
    private set
  var level by mutableFloatStateOf(0f)
    private set

  val onDeviceSpeech: Boolean get() = ears.onDevice

  init {
    if (phase != Phase.Setup) refreshCast()
  }

  private fun bridge() = Bridge(url, token)

  fun save(newUrl: String, newToken: String) {
    url = newUrl.trim().trimEnd('/')
    token = newToken.trim()
    prefs.edit().putString("url", url).putString("token", token).apply()
    phase = if (url.isBlank() || token.isBlank()) Phase.Setup else Phase.Idle
    status = "Tap to talk"
    refreshCast()
  }

  fun openSetup() {
    stopAll()
    phase = Phase.Setup
  }

  fun refreshCast() {
    if (url.isBlank() || token.isBlank()) return
    viewModelScope.launch {
      try {
        val c = bridge().cast()
        cast = c
        footer = budgetLine(c.spentTodayUsd, c.dailyUsd) + c.warnings.joinToString("") { " · $it" }
      } catch (e: Exception) {
        status = e.message ?: "Can't reach the bridge"
      }
    }
  }

  /** The orb: idle → listen; listening → stop; thinking or speaking → stop and go idle. */
  fun tapOrb() {
    when (phase) {
      Phase.Idle -> listen()
      Phase.Setup -> Unit
      else -> {
        stopAll()
        phase = Phase.Idle
        status = "Tap to talk"
      }
    }
  }

  private fun listen() {
    if (!ears.available()) {
      status = "No speech recognizer on this phone; type below"
      return
    }
    mouth.stop()
    heard = ""
    reply = ""
    reasons = ""
    agent = null
    tierLine = ""
    phase = Phase.Listening
    status = "Listening"
    ears.listen(
      locale = "en-IN",
      onPartial = { heard = it },
      onFinal = { send(it) },
      onError = {
        phase = Phase.Idle
        status = it
        level = 0f
      },
      onLevel = { level = it },
    )
  }

  fun send(text: String) {
    val t = text.trim()
    if (t.isEmpty() || phase == Phase.Setup) return
    ears.stop()
    level = 0f
    heard = t
    reply = ""
    reasons = ""
    agent = null
    tierLine = ""
    phase = Phase.Thinking
    status = "Thinking"
    job?.cancel()
    job = viewModelScope.launch {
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
              footer = budgetLine(e.spentTodayUsd, cast?.dailyUsd) + if (e.ms > 0) " · %.1f s".format(e.ms / 1000.0) else ""
              val a = agent
              if (a != null && mouth.say(e.text, a.voice)) {
                phase = Phase.Speaking
                status = "${a.name} is speaking"
              } else {
                phase = Phase.Idle
                status = "Tap to talk"
              }
            }
            is TurnEvent.Failed -> {
              phase = Phase.Idle
              status = e.message
            }
          }
        }
        if (phase == Phase.Thinking) {
          phase = Phase.Idle
          status = "No reply"
        }
      } catch (e: Exception) {
        if (phase == Phase.Thinking) {
          phase = Phase.Idle
          status = e.message ?: "Can't reach the bridge"
        }
      }
    }
  }

  private fun budgetLine(spent: Double, daily: Double?): String =
    "Today \$%.3f".format(spent) + (daily?.let { " of \$%.2f".format(it) } ?: "")

  private fun stopAll() {
    ears.stop()
    mouth.stop()
    job?.cancel()
    level = 0f
  }

  override fun onCleared() {
    ears.stop()
    mouth.shutdown()
  }
}
