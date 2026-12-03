package dev.aos.cast

import android.content.Context
import kotlinx.coroutines.async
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
    Crash.install(c)
    val prefs = c.getSharedPreferences("aos-cast", Context.MODE_PRIVATE)
    url = prefs.getString("url", "").orEmpty()
    token = prefs.getString("token", "").orEmpty()
    designedVoice = prefs.getBoolean("designedVoice", false)
    active = prefs.getString("active", null)
    phase = if (configured()) Phase.Idle else Phase.Setup
    mouth = Mouth(c) { main.post { if (phase == Phase.Speaking) idle() } }
  }

  fun setDesigned(on: Boolean) {
    designedVoice = on
    app?.getSharedPreferences("aos-cast", Context.MODE_PRIVATE)?.edit()?.putBoolean("designedVoice", on)?.apply()
  }

  /** Every bridge address he gave (home Wi-Fi, then WARP, then Tailscale), comma or space separated in Settings. */
  fun addresses(): List<String> =
    (url.split(Regex("[,\\s]+")).map { it.trim().trimEnd('/') }.filter { it.startsWith("http") } + defaults.map { it.second }).distinct()

  /** Built-in addresses (home, WARP, Tailscale), tried after his own, so a fresh or one-address setup still finds the PC. */
  private val defaults: List<Pair<String, String>> = BuildConfig.DEFAULT_BRIDGES.split(',').mapNotNull { e ->
    val i = e.indexOf('=')
    if (i <= 0) null else e.substring(0, i).trim() to e.substring(i + 1).trim().trimEnd('/')
  }.filter { it.second.startsWith("http") }

  /** A short name for an address: its built-in label, else its host. */
  fun label(a: String): String = defaults.firstOrNull { it.second == a }?.first ?: a.substringAfter("://").substringBefore('/')

  /** What the last check tried, e.g. "home ✗, WARP ✗, Tailscale ✗". */
  @Volatile var tried = ""

  /** Shown whenever no address answers: which ones were tried. */
  fun unreachable(): String = "Can't reach your PC (tried ${tried.ifBlank { addresses().joinToString(", ") { label(it) } }}). Turn on WARP"

  /** The address that answered last; null until one has. */
  @Volatile var active: String? = null
  /** False after no address answered: his PC is out of reach (off home Wi-Fi without Tailscale). */
  @Volatile var reachable = true
  @Volatile private var checkedAt = 0L

  /** Checks every address at once (4 s each); keeps the remembered one if it answers, else the first that does in order. */
  suspend fun reach(force: Boolean = false): Boolean = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
    val now = android.os.SystemClock.elapsedRealtime()
    if (!force && reachable && active != null && now - checkedAt < 30_000) return@withContext true
    val all = addresses()
    val order = listOfNotNull(active?.takeIf { it in all }) + all.filter { it != active }
    val ok = kotlinx.coroutines.coroutineScope { order.map { a -> async { Bridge.answers(a) } }.map { it.await() } }
    val hit = order.zip(ok).firstOrNull { it.second }?.first
    tried = order.zip(ok).joinToString(", ") { (a, up) -> "${label(a)} ${if (up) "✓" else "✗"}" }
    checkedAt = now
    reachable = hit != null
    if (hit != null && hit != active) {
      active = hit
      app?.getSharedPreferences("aos-cast", Context.MODE_PRIVATE)?.edit()?.putString("active", hit)?.apply()
    }
    hit != null
  }

  fun configured() = token.isNotBlank() && addresses().isNotEmpty()

  fun save(newUrl: String, newToken: String) {
    url = newUrl.trim().trimEnd('/')
    token = newToken.trim()
    active = null
    reachable = true
    app?.getSharedPreferences("aos-cast", Context.MODE_PRIVATE)?.edit()
      ?.putString("url", url)?.putString("token", token)?.apply()
    phase = if (configured()) Phase.Idle else Phase.Setup
    status = "Tap to talk"
  }

  fun bridge() = Bridge(active?.takeIf { it in addresses() } ?: addresses().firstOrNull() ?: url, token)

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
      val far = e is java.io.IOException && e !is BridgeException && !reach(force = true)
      if (phase == Phase.Thinking) idle(if (far) unreachable() else e.message ?: "Can't reach the bridge")
    }
    return out
  }
}
