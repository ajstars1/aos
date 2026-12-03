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
    Crash.report()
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
      // The same Live conversation as the wake word, through the bridge relay (never the phone's own recognizer).
      Phase.Idle -> WakeService.talkOnce(ctx)
      Phase.Setup -> Unit
      else -> {
        stopAll()
        Hub.idle()
      }
    }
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
