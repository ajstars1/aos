package dev.aos.cast

import org.json.JSONObject

/**
 * Pure wake word rules, so they can be unit tested.
 *
 * Stage 1 (spotter) is Vosk with a grammar of only the wake phrases plus [unk]. It hears
 * "Friday" well but also "fried it" as "friday", and "meeting on Friday" as "[unk] friday".
 * So: wake only when the utterance STARTS with the wake word (after hey/ok/hi).
 * The command comes from a second, full-vocabulary Vosk pass on the same audio.
 */
object WakeLogic {
  private val FILLERS = setOf("hey", "hi", "okay", "ok")
  // How the small model writes the wake word in free text (it often hears "why" or "fry day").
  private val WAKE_LIKE = setOf("friday", "fridays", "friday's", "fry", "fried", "why", "fri", "freddy", "frida")

  fun grammar(wake: String): String =
    """["$wake", "hey $wake", "okay $wake", "hi $wake", "[unk]"]"""

  fun text(json: String, key: String = "text"): String =
    try { JSONObject(json).optString(key) } catch (_: Exception) { "" }

  /** Words taken by the wake phrase at the start of the spotter's text, or null if it doesn't start with it. */
  fun wakeWords(spotterText: String, wake: String): Int? {
    val w = spotterText.lowercase().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (w.isEmpty()) return null
    if (w[0] == wake) return 1
    if (w.size >= 2 && w[0] in FILLERS && w[1] == wake) return 2
    return null
  }

  /** The command after the wake phrase in the full transcript. */
  fun command(fullText: String, wakeWords: Int): String {
    val w = fullText.lowercase().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    if (w.isEmpty()) return ""
    // If the wake word shows up (in some spelling) in the first few words, cut through it.
    val at = w.take(3).indexOfFirst { it in WAKE_LIKE }
    if (at >= 0) {
      val skip = if (w[at] == "fry" && w.getOrNull(at + 1) == "day") at + 2 else at + 1
      return w.drop(skip).joinToString(" ")
    }
    // Otherwise the small model spelled it as something else: the wake phrase took the first words.
    return w.drop(wakeWords).joinToString(" ")
  }

  /** Gemini's transcript of the first words: does it call us (the name in the first three words)? */
  fun addressed(transcript: String, wake: String): Boolean {
    val w = transcript.lowercase().replace(Regex("[^a-z' ]"), " ").split(Regex("\\s+")).filter { it.isNotEmpty() }.take(4)
    if (w.any { it == wake || it == "${wake}s" || it == "$wake's" }) return true
    return wake == "friday" && w.windowed(2).any { (a, b) -> a in setOf("fri", "fry", "fried") && b == "day" }
  }

  private val OUT = setOf("bye", "goodbye", "bye bye", "cancel", "stop", "close", "never mind", "nevermind", "that's all", "thats all",
    "go away", "shut up", "quiet", "enough", "not now", "bas", "band karo", "chup", "ok bye", "okay bye", "thank you bye", "thanks bye")

  /** True when a whole turn is just "bye" / "cancel" / "stop" (with the wake word or filler around it): close without waiting for the model. */
  fun wantsOut(transcript: String, wake: String): Boolean {
    val t = transcript.lowercase().replace(Regex("[^a-z' ]"), " ").split(Regex("\\s+"))
      .filter { it.isNotEmpty() && it != wake && it !in setOf("hey", "ok", "okay", "please", "now", "just", "bro", "yaar") }
      .joinToString(" ")
    return t in OUT
  }

  private val YES = setOf("yes", "yeah", "yep", "yup", "ya", "haan", "han", "ha", "haa", "ok", "okay", "sure", "call", "karo", "kar", "do", "go", "theek", "thik", "right", "correct")
  private val NO = setOf("no", "nope", "nahi", "nahin", "na", "mat", "wait", "ruko", "cancel", "stop", "don't", "dont")

  /** A clear spoken yes, with no "no" in it ("haan kar do", "yes call", not "no wait"). */
  fun saidYes(transcript: String): Boolean {
    val w = transcript.lowercase().replace(Regex("[^a-z' ]"), " ").split(Regex("\\s+")).filter { it.isNotEmpty() }
    return w.isNotEmpty() && w.none { it in NO } && w.any { it in YES }
  }
}
