package dev.aos.cast

import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** Tap-to-talk on the screen. With "Always listen" on, the wake service owns the mic instead. */
class CastViewModel(app: Application) : AndroidViewModel(app) {
  private val ears = Ears(app)
  private var job: Job? = null
  private val ctx = app

  val onDeviceSpeech: Boolean get() = ears.onDevice

  init {
    Hub.init(app)
    refreshCast()
  }

  fun save(url: String, token: String) {
    Hub.save(url, token)
    refreshCast()
  }

  fun openSetup() {
    stopAll()
    Hub.phase = Phase.Setup
  }

  fun refreshCast() {
    viewModelScope.launch { Hub.refreshCast() }
  }

  fun setAlwaysOn(on: Boolean) {
    stopAll()
    if (on) WakeService.start(ctx) else WakeService.stop(ctx)
  }

  fun tapOrb() {
    if (Hub.alwaysOn) {
      // The service holds the mic: ask it to take the next thing you say as a command.
      if (Hub.phase == Phase.Idle) WakeService.listenNow(ctx) else Hub.stopSpeaking()
      return
    }
    when (Hub.phase) {
      Phase.Idle -> listen()
      Phase.Setup -> Unit
      else -> {
        stopAll()
        Hub.idle()
      }
    }
  }

  private fun listen() {
    if (!ears.available()) {
      Hub.status = "No speech recognizer on this phone; type below"
      return
    }
    Hub.stopSpeaking()
    Hub.clearTurn()
    Hub.phase = Phase.Listening
    Hub.status = "Listening"
    ears.listen(
      locale = "en-IN",
      onPartial = { Hub.heard = it },
      onFinal = { send(it) },
      onError = { Hub.idle(it) },
      onLevel = { Hub.level = it },
    )
  }

  fun send(text: String) {
    if (text.isBlank() || Hub.phase == Phase.Setup) return
    ears.stop()
    job?.cancel()
    job = viewModelScope.launch { Hub.turn(text) }
  }

  private fun stopAll() {
    ears.stop()
    Hub.stopSpeaking()
    job?.cancel()
    Hub.level = 0f
  }

  override fun onCleared() {
    ears.stop()
  }
}
