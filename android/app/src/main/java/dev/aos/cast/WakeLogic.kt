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

  /**
   * The cast's spoken names, as the small Vosk model can hear them (it has no "Stareha" or "Igres",
   * so their sound-alikes stand in), each to the agent id it wakes.
   */
  val NAMES: Map<String, String> = linkedMapOf(
    "friday" to "operator",
    "star ha" to "heart", "stair ha" to "heart", "starry ha" to "heart", "star a ha" to "heart", "stereo ha" to "heart", "sarah ha" to "heart", "star a" to "heart", "stair a" to "heart", "starry" to "heart",
    "egress" to "keeper", "igor" to "keeper", "eager" to "keeper", "ego" to "keeper",
  )

  /** Spotter grammar for every name, alone or after hey / okay / hi. */
  fun castGrammar(): String = NAMES.keys.flatMap { n -> listOf(n, "hey $n", "okay $n", "hi $n") }
    .joinToString(", ", "[", ", \"[unk]\"]") { "\"$it\"" }

  /** Which agent the start of the spotter's text calls, and how many words the call took; null if none. */
  fun spot(spotterText: String): Pair<String, Int>? {
    val w = spotterText.lowercase().trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    val start = if (w.size >= 2 && w[0] in FILLERS) 1 else 0
    for ((name, id) in NAMES) {
      val n = name.split(' ')
      if (w.drop(start).take(n.size) == n) return id to (start + n.size)
    }
    return null
  }

  /** The agent a partial result is already calling (to fetch its session early), or null. */
  fun spotPartial(partial: String): String? {
    val p = " ${partial.lowercase().trim()} "
    return NAMES.entries.firstOrNull { p.contains(" ${it.key} ") }?.value
  }

  /** Gemini's transcript of the first words: does it call this agent? (Names it can't spell well are matched loosely.) */
  fun addressedTo(transcript: String, agentId: String): Boolean {
    val w = transcript.lowercase().replace(Regex("[^a-z' ]"), " ").split(Regex("\\s+")).filter { it.isNotEmpty() }.take(4)
    return when (agentId) {
      "operator" -> addressed(transcript, "friday")
      "heart" -> w.any { it.startsWith("star") || it.startsWith("stair") || it.startsWith("ster") || it.startsWith("sitar") || it == "sarah" }
      "keeper" -> w.any { it.startsWith("igr") || it.startsWith("egr") || it.startsWith("eag") || it.startsWith("igor") || it.startsWith("ego") || it.startsWith("ig") }
      else -> true
    }
  }

  private val NAME_WORDS = NAMES.keys.flatMap { it.split(' ') }.toSet() + setOf("stareha", "igres", "friday")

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
      .filter { it.isNotEmpty() && it != wake && it !in NAME_WORDS && it !in setOf("hey", "ok", "okay", "please", "now", "just", "bro", "yaar") }
      .joinToString(" ")
    return t in OUT
  }

  private val YES = setOf("yes", "yeah", "yep", "yup", "ya", "haan", "han", "ha", "haa", "ok", "okay", "sure", "theek", "thik", "right", "correct", "ji", "हाँ", "हां", "हा", "जी", "ठीक")
  private val NO = setOf("no", "nope", "nahi", "nahin", "na", "mat", "wait", "ruko", "cancel", "stop", "don't", "dont", "नहीं", "नही", "ना", "मत", "रुको")

  /** A clear spoken yes, with no "no" in it ("haan kar do", "yes call", not "no wait"). */
  fun saidYes(transcript: String): Boolean {
    val w = transcript.lowercase().replace(Regex("[^a-z' ]"), " ").split(Regex("\\s+")).filter { it.isNotEmpty() }
    return w.isNotEmpty() && w.none { it in NO } && w.any { it in YES }
  }

  /** His answer words after a question, without the words of his own earlier request (late transcripts) or fillers. */
  fun answerWords(transcript: String, request: Set<String>): String {
    val w = transcript.lowercase().replace(Regex("[^a-z' ]"), " ").split(Regex("\\s+")).filter { it.isNotEmpty() }
    // If his late request ("okay Friday, call mom") is in there, its "okay" is not an answer.
    val lateRequest = w.any { it in request }
    return w.filter {
      it !in request && it !in NAME_WORDS && it !in setOf("my", "please", "the", "to", "ko", "mom", "mummy", "hey", "hi") &&
        !(lateRequest && it in setOf("ok", "okay"))
    }.joinToString(" ")
  }

  /** A short, clear yes on its own ("haan", "yes, call her"): at most 5 words, a yes word, no no-word, not his request again. */
  private fun words(s: String) = s.lowercase().replace(Regex("[^a-z\u0900-\u097F' ]"), " ").split(Regex("\\s+")).filter { it.isNotEmpty() }
  private val SEND_WORDS = setOf("send", "sent", "bhej", "bhejo", "bhejdo", "post", "भेज", "भेजो", "भेजदो", "पोस्ट")

  /** Looks like an answer to a read-out approval: short, with a yes, no, approve, reject or send word. */
  fun answersApproval(answer: String): Boolean {
    val w = words(answer)
    return w.isNotEmpty() && w.size <= 6 && w.any { it in YES || it in NO || it in SEND_WORDS || it in setOf("approve", "approved", "reject") }
  }

  /** For approvals that message other people: a short yes that names the action ("yes send", "haan bhej do"). */
  fun namedYes(answer: String): Boolean {
    val w = words(answer)
    if (w.isEmpty() || w.size > 6 || w.any { it in NO }) return false
    return w.any { it in YES } && w.any { it in SEND_WORDS }
  }

  fun clearYes(answer: String, request: Set<String>): Boolean {
    val w = words(answer)
    if (w.isEmpty() || w.size > 5) return false
    if (w.any { it in NO }) return false
    if (w.any { it in request && it != "call" } || w.any { it in NAME_WORDS }) return false
    return w.any { it in YES }
  }
}
