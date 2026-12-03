package dev.aos.cast

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale

/**
 * The phone's own speech recognizer. Prefers the on-device one (audio stays on
 * the phone; only the words go to aos). Must be used from the main thread.
 */
class Ears(private val context: Context) {
  private var recognizer: SpeechRecognizer? = null

  val onDevice: Boolean =
    Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && SpeechRecognizer.isOnDeviceRecognitionAvailable(context)

  fun available(): Boolean = onDevice || SpeechRecognizer.isRecognitionAvailable(context)

  fun listen(
    locale: String,
    onPartial: (String) -> Unit,
    onFinal: (String) -> Unit,
    onError: (String) -> Unit,
    onLevel: (Float) -> Unit,
    plain: Boolean = false,
  ) {
    stop()
    // The phone's usual recognizer (online when it can); the on-device one only when there is no other,
    // since it needs a downloaded pack for the language.
    val r =
      if (!SpeechRecognizer.isRecognitionAvailable(context) && onDevice && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) SpeechRecognizer.createOnDeviceSpeechRecognizer(context)
      else SpeechRecognizer.createSpeechRecognizer(context)
    recognizer = r
    r.setRecognitionListener(object : RecognitionListener {
      override fun onReadyForSpeech(params: Bundle?) {}
      override fun onBeginningOfSpeech() {}
      override fun onRmsChanged(rmsdB: Float) = onLevel(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
      override fun onBufferReceived(buffer: ByteArray?) {}
      override fun onEndOfSpeech() {}
      override fun onEvent(eventType: Int, params: Bundle?) {}
      override fun onPartialResults(partialResults: Bundle?) {
        partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull()?.let(onPartial)
      }
      override fun onResults(results: Bundle?) {
        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull().orEmpty()
        if (text.isBlank()) onError("Didn't catch that") else onFinal(text)
      }
      override fun onError(error: Int) {
        // No pack for that language: try once more with the phone's own default language.
        if (!plain && (error == SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE || error == SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED)) {
          android.os.Handler(android.os.Looper.getMainLooper()).post { listen(locale, onPartial, onFinal, onError, onLevel, plain = true) }
          return
        }
        onError(describe(error))
      }
    })
    val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
      putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
      if (!plain) putExtra(RecognizerIntent.EXTRA_LANGUAGE, locale)
      putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
      putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, context.packageName)
    }
    r.startListening(intent)
  }

  fun stop() {
    recognizer?.destroy()
    recognizer = null
  }

  private fun describe(code: Int): String = when (code) {
    SpeechRecognizer.ERROR_NO_MATCH, SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "Didn't catch that"
    SpeechRecognizer.ERROR_AUDIO -> "Mic problem"
    SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "Mic permission needed"
    SpeechRecognizer.ERROR_NETWORK, SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "Speech service needs the network"
    SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "Recognizer busy, try again"
    SpeechRecognizer.ERROR_LANGUAGE_UNAVAILABLE, SpeechRecognizer.ERROR_LANGUAGE_NOT_SUPPORTED -> "Language not on this phone"
    else -> "Speech error $code"
  }
}

/** The phone's TTS, tuned per agent (pitch, rate, locale from its persona file). */
class Mouth(context: Context, private val onDone: () -> Unit) {
  private var ready = false
  private val tts: TextToSpeech = TextToSpeech(context.applicationContext) { status ->
    ready = status == TextToSpeech.SUCCESS
  }

  init {
    tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
      override fun onStart(utteranceId: String?) {}
      override fun onDone(utteranceId: String?) = onDone()
      @Deprecated("Deprecated in Java")
      override fun onError(utteranceId: String?) = onDone()
      override fun onError(utteranceId: String?, errorCode: Int) = onDone()
    })
  }

  /** Returns false when TTS isn't ready, so the caller can skip the speaking state. */
  fun say(text: String, voice: Voice): Boolean {
    if (!ready) return false
    tts.language = Locale.forLanguageTag(voice.locale)
    tts.setPitch(voice.pitch)
    tts.setSpeechRate(voice.rate)
    tts.speak(text, TextToSpeech.QUEUE_FLUSH, null, "aos-${System.nanoTime()}")
    return true
  }

  fun stop() {
    tts.stop()
  }

  fun shutdown() {
    tts.shutdown()
  }
}
