package dev.aos.cast

import android.content.Context
import android.util.Log
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import org.vosk.SpeakerModel
import kotlin.math.sqrt

/**
 * Wake only for the owner's voice: a speaker embedding (Vosk x-vector, all on the phone, free) of the
 * audio around "Friday", compared with his enrolled voiceprint. Enrolment: he says "Friday" five times.
 * Before he enrols, every voice wakes it (as before).
 */
class Voiceprint(private val c: Context) {
  private val prefs = c.getSharedPreferences("voiceprint", Context.MODE_PRIVATE)
  private val samples = mutableListOf<FloatArray>()

  var enrolling = false
    private set

  val enrolled: Boolean get() = prefs.contains("mean")

  fun startEnrol() { samples.clear(); enrolling = true }

  fun forget() { prefs.edit().clear().apply(); samples.clear(); enrolling = false }

  /** Adds one enrolment sample; returns how many he has given. Saves the voiceprint at [NEEDED]. */
  fun addSample(v: FloatArray): Int {
    samples += norm(v)
    if (samples.size >= NEEDED) {
      val mean = norm(FloatArray(v.size) { i -> samples.sumOf { it[i].toDouble() }.toFloat() })
      val worst = samples.minOf { cos(it, mean) }
      val threshold = (worst - 0.15f).coerceIn(0.25f, 0.75f)
      prefs.edit().putString("mean", mean.joinToString(",")).putFloat("threshold", threshold).apply()
      Log.i("aos-voice", "enrolled: worst sample $worst, threshold $threshold")
      enrolling = false
    }
    return samples.size
  }

  /** True when the voice matches (or nothing is enrolled yet). */
  fun matches(v: FloatArray?): Boolean {
    val mean = prefs.getString("mean", null)?.split(',')?.map { it.toFloat() }?.toFloatArray() ?: return true
    if (v == null || v.size != mean.size) return true // no embedding: don't lock him out
    val sim = cos(norm(v), mean)
    val t = prefs.getFloat("threshold", 0.45f)
    Log.i("aos-voice", "speaker similarity $sim (threshold $t)")
    return sim >= t
  }

  /** Strict check for actions (a direct call, a spoken approval): a real embedding at threshold + [margin]. */
  fun verifies(v: FloatArray?, margin: Float = 0f): Boolean {
    val mean = prefs.getString("mean", null)?.split(',')?.map { it.toFloat() }?.toFloatArray() ?: return false
    if (v == null || v.size != mean.size) return false
    val sim = cos(norm(v), mean)
    val t = prefs.getFloat("threshold", 0.45f) + margin
    Log.i("aos-voice", "strict check: similarity $sim (needs $t)")
    return sim >= t
  }

  companion object {
    const val NEEDED = 5

    /** The x-vector of some audio, or null if Vosk gives none (too short). */
    fun embed(model: Model, spk: SpeakerModel, rate: Int, grammar: String, audio: List<ShortArray>): FloatArray? {
      if (audio.isEmpty()) return null
      val r = Recognizer(model, rate.toFloat(), grammar)
      return try {
        r.setSpeakerModel(spk)
        for (a in audio) r.acceptWaveForm(a, a.size)
        val arr = JSONObject(r.finalResult).optJSONArray("spk") ?: return null
        FloatArray(arr.length()) { arr.getDouble(it).toFloat() }
      } finally {
        r.close()
      }
    }

    private fun norm(v: FloatArray): FloatArray {
      val n = sqrt(v.sumOf { (it * it).toDouble() }).toFloat().takeIf { it > 0f } ?: 1f
      return FloatArray(v.size) { v[it] / n }
    }

    private fun cos(a: FloatArray, b: FloatArray): Float = a.indices.sumOf { (a[it] * b[it]).toDouble() }.toFloat()
  }
}
