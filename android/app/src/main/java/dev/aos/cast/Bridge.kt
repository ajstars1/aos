package dev.aos.cast

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

data class Voice(val locale: String, val pitch: Float, val rate: Float)

data class Agent(
  val id: String,
  val name: String,
  val role: String,
  val job: String,
  val color: Long,
  val voice: Voice,
)

data class CastInfo(
  val flavor: String,
  val agents: List<Agent>,
  val warnings: List<String>,
  val dailyUsd: Double,
  val spentTodayUsd: Double,
)

/** One NDJSON line from POST /v1/turn. */
sealed interface TurnEvent {
  data class Routed(
    val agent: Agent,
    val tier: String,
    val model: String,
    val reasons: List<String>,
  ) : TurnEvent

  data class Replied(val text: String, val costUsd: Double, val ms: Long, val spentTodayUsd: Double) : TurnEvent

  data class Failed(val message: String) : TurnEvent
}

class BridgeException(message: String) : IOException(message)

/** A one-use Gemini Live token from the bridge; the persona and core rules are locked into it. */
data class LiveToken(val token: String, val model: String, val agent: Agent, val session: String?, val calls: Boolean = false)

/** Parsing lives apart from the network so unit tests can run it on the JVM. */
object Wire {
  fun color(hex: String): Long =
    if (Regex("^#[0-9a-fA-F]{6}$").matches(hex)) 0xFF000000L or hex.substring(1).toLong(16) else 0xFF8A8A8AL

  fun agent(o: JSONObject): Agent {
    val v = o.getJSONObject("voice")
    return Agent(
      id = o.getString("id"),
      name = o.getString("name"),
      role = o.getString("role"),
      job = o.optString("job"),
      color = color(o.optString("color")),
      voice = Voice(v.optString("locale", "en-IN"), v.optDouble("pitch", 1.0).toFloat(), v.optDouble("rate", 1.0).toFloat()),
    )
  }

  fun cast(body: String): CastInfo {
    val o = JSONObject(body)
    val agents = o.getJSONArray("agents")
    val warnings = o.optJSONArray("warnings")
    val budget = o.getJSONObject("budget")
    return CastInfo(
      flavor = o.optString("flavor"),
      agents = (0 until agents.length()).map { agent(agents.getJSONObject(it)) },
      warnings = (0 until (warnings?.length() ?: 0)).map { warnings!!.getString(it) },
      dailyUsd = budget.optDouble("dailyUsd"),
      spentTodayUsd = budget.optDouble("spentTodayUsd"),
    )
  }

  fun event(line: String): TurnEvent? {
    if (line.isBlank()) return null
    val o = JSONObject(line)
    return when (o.optString("type")) {
      "route" -> {
        val r = o.optJSONArray("reasons")
        TurnEvent.Routed(
          agent = agent(o.getJSONObject("agent")),
          tier = o.optString("tier"),
          model = o.optString("model"),
          reasons = (0 until (r?.length() ?: 0)).map { r!!.getString(it) },
        )
      }
      "reply" -> TurnEvent.Replied(o.getString("text"), o.optDouble("costUsd"), o.optLong("ms"), o.optDouble("spentTodayUsd"))
      "error" -> TurnEvent.Failed(o.optString("message", "error"))
      else -> null
    }
  }
}

class Bridge(private val baseUrl: String, private val token: String) {
  companion object {
    /** True when the bridge at [base] answers /health (4 s each way: WARP on mobile data can be slow). */
    fun answers(base: String): Boolean = runCatching {
      val c = URL(base.trimEnd('/') + "/health").openConnection() as HttpURLConnection
      c.connectTimeout = 4_000
      c.readTimeout = 4_000
      try { c.responseCode == 200 } finally { c.disconnect() }
    }.getOrDefault(false)
  }

  private fun open(path: String): HttpURLConnection {
    val c = URL(baseUrl.trimEnd('/') + path).openConnection() as HttpURLConnection
    c.setRequestProperty("Authorization", "Bearer $token")
    c.connectTimeout = 8_000
    c.readTimeout = 100_000
    return c
  }

  private fun check(c: HttpURLConnection) {
    val code = c.responseCode
    if (code == 401) throw BridgeException("Wrong token")
    if (code == 429) throw BridgeException("Too many turns, wait a minute")
    if (code !in 200..299) throw BridgeException("Bridge said $code")
  }

  suspend fun cast(): CastInfo = withContext(Dispatchers.IO) {
    val c = open("/v1/cast")
    try {
      check(c)
      Wire.cast(c.inputStream.bufferedReader().readText())
    } finally {
      c.disconnect()
    }
  }

  /** Sends what was heard; calls [onEvent] for each line as it arrives (route first, then reply). */
  suspend fun turn(text: String, onEvent: suspend (TurnEvent) -> Unit) = withContext(Dispatchers.IO) {
    val c = open("/v1/turn")
    try {
      c.requestMethod = "POST"
      c.doOutput = true
      c.setRequestProperty("Content-Type", "application/json")
      c.outputStream.use { it.write(JSONObject().put("text", text).toString().toByteArray()) }
      check(c)
      c.inputStream.bufferedReader().useLines { lines ->
        for (line in lines) {
          val e = Wire.event(line) ?: continue
          withContext(Dispatchers.Main) { onEvent(e) }
        }
      }
    } finally {
      c.disconnect()
    }
  }

  /** The owner's board: approvals, tasks, runs, activity, voice turns (JSON). */
  suspend fun board(): JSONObject = withContext(Dispatchers.IO) {
    val c = open("/v1/board")
    try {
      check(c)
      JSONObject(c.inputStream.bufferedReader().readText())
    } finally {
      c.disconnect()
    }
  }

  /** The owner's own decision on an approval. Only ever called from a tap on a button, never from a voice. */
  suspend fun decide(id: Int, approve: Boolean, byVoice: Boolean = false): String = withContext(Dispatchers.IO) {
    val c = open("/v1/approval")
    try {
      c.requestMethod = "POST"
      c.doOutput = true
      c.setRequestProperty("Content-Type", "application/json")
      c.outputStream.use { it.write(JSONObject().put("id", id).put("decision", if (approve) "approved" else "rejected").put("by", if (byVoice) "voice" else "tap").toString().toByteArray()) }
      check(c)
      val o = JSONObject(c.inputStream.bufferedReader().readText())
      o.optString("applied").ifBlank { if (approve) "Approved." else "Rejected." }
    } finally {
      c.disconnect()
    }
  }

  /** His tap on Done / Skip for an aos task. */
  suspend fun closeTask(id: Int, skip: Boolean): String = withContext(Dispatchers.IO) {
    val c = open("/v1/task")
    try {
      c.requestMethod = "POST"
      c.doOutput = true
      c.setRequestProperty("Content-Type", "application/json")
      c.outputStream.use { it.write(JSONObject().put("id", id).put("action", if (skip) "skip" else "done").toString().toByteArray()) }
      check(c)
      JSONObject(c.inputStream.bufferedReader().readText()).optString("text")
    } finally {
      c.disconnect()
    }
  }

  data class Inbox(val approvals: List<Approval>, val answerAgent: String?, val answer: String?, val checkinAgent: String? = null, val checkin: String? = null)

  /** Pending approvals and an unheard aos answer (each answer is returned once). */
  suspend fun inbox(free: Boolean = false): Inbox = withContext(Dispatchers.IO) {
    val c = open(if (free) "/v1/inbox?free=1" else "/v1/inbox")
    try {
      check(c)
      val o = JSONObject(c.inputStream.bufferedReader().readText())
      val a = o.optJSONObject("answer")
      val ci = o.optJSONObject("checkin")
      Inbox(approvals(o), a?.optString("agent"), a?.optString("text")?.takeIf { it.isNotBlank() }, ci?.optString("agent"), ci?.optString("note")?.takeIf { it.isNotBlank() })
    } finally {
      c.disconnect()
    }
  }

  /** Pending aos approvals, for the overlay pop-up. */
  suspend fun approvalsPending(): List<Approval> = withContext(Dispatchers.IO) {
    val c = open("/v1/approvals")
    try {
      check(c)
      approvals(JSONObject(c.inputStream.bufferedReader().readText()))
    } finally {
      c.disconnect()
    }
  }

  /** A Gemini Live token, or null when the bridge has no Gemini key (then the phone uses the old path). */
  suspend fun live(agent: String? = null, device: String = "phone"): LiveToken? = withContext(Dispatchers.IO) {
    val c = open("/v1/live")
    try {
      c.requestMethod = "POST"
      c.doOutput = true
      c.setRequestProperty("Content-Type", "application/json")
      c.outputStream.use { it.write(JSONObject().put("device", device).apply { if (agent != null) put("agent", agent) }.toString().toByteArray()) }
      if (c.responseCode == 503) return@withContext null
      check(c)
      val o = JSONObject(c.inputStream.bufferedReader().readText())
      LiveToken(o.getString("token"), o.getString("model"), Wire.agent(o.getJSONObject("agent")), o.optString("session").takeIf { it.isNotEmpty() }, o.optBoolean("calls"))
    } finally {
      c.disconnect()
    }
  }

  /** One aos tool for a live voice; the bridge checks the agent may use it. */
  /** One line in the Discord conversation log; failures are ignored (logging never breaks a talk). */
  /** Logs a line; returns the bridge's correction for the agent when it claimed an action no tool backed. */
  suspend fun log(session: String, kind: String, text: String): String? = withContext(Dispatchers.IO) {
    runCatching {
      val c = open("/v1/log")
      try {
        c.requestMethod = "POST"
        c.doOutput = true
        c.readTimeout = 8_000
        c.setRequestProperty("Content-Type", "application/json")
        c.outputStream.use { it.write(JSONObject().put("session", session).put("kind", kind).put("text", text.take(1500)).toString().toByteArray()) }
        if (c.responseCode in 200..299) JSONObject(c.inputStream.bufferedReader().readText()).optString("correct").ifBlank { null } else null
      } finally {
        c.disconnect()
      }
    }.getOrNull()
  }

  /** One conversation's latency marks, into the bridge's log. */
  fun timing(text: String): Boolean = runCatching {
    val c = open("/v1/timing")
    try {
      c.requestMethod = "POST"
      c.doOutput = true
      c.readTimeout = 8_000
      c.setRequestProperty("Content-Type", "application/json")
      c.outputStream.use { it.write(JSONObject().put("text", text.take(2_000)).toString().toByteArray()) }
      c.responseCode in 200..299
    } finally {
      c.disconnect()
    }
  }.getOrDefault(false)

  /** A crash report from the phone, into the bridge's log. */
  fun crash(text: String): Boolean = runCatching {
    val c = open("/v1/crash")
    try {
      c.requestMethod = "POST"
      c.doOutput = true
      c.readTimeout = 8_000
      c.setRequestProperty("Content-Type", "application/json")
      c.outputStream.use { it.write(JSONObject().put("text", text.take(8_000)).toString().toByteArray()) }
      c.responseCode in 200..299
    } finally {
      c.disconnect()
    }
  }.getOrDefault(false)

  /** The Gemini Live socket through this bridge, with the short-lived token it minted (/v1/live/ws). */
  fun liveRequest(access: String): okhttp3.Request = okhttp3.Request.Builder()
    .url(baseUrl.trimEnd('/').replaceFirst(Regex("^http"), "ws") + "/v1/live/ws?access_token=" + java.net.URLEncoder.encode(access, "UTF-8"))
    .header("Authorization", "Bearer $token")
    .build()

  /** The reply in the agent's designed voice (bridge Gemini TTS); WAV bytes, or null. */
  suspend fun speak(text: String, agent: String): ByteArray? = withContext(Dispatchers.IO) {
    val c = open("/v1/speak")
    try {
      c.requestMethod = "POST"
      c.doOutput = true
      c.readTimeout = 20_000
      c.setRequestProperty("Content-Type", "application/json")
      c.outputStream.use { it.write(JSONObject().put("text", text.take(1500)).put("agent", agent).toString().toByteArray()) }
      if (c.responseCode in 200..299) c.inputStream.use { it.readBytes() } else null
    } finally {
      c.disconnect()
    }
  }

  suspend fun tool(agent: String, name: String, args: JSONObject, session: String? = null, typed: Boolean = true): String = withContext(Dispatchers.IO) {
    val c = open("/v1/tool")
    try {
      c.requestMethod = "POST"
      c.doOutput = true
      c.readTimeout = 20_000
      c.setRequestProperty("Content-Type", "application/json")
      c.outputStream.use { it.write(JSONObject().put("agent", agent).put("name", name).put("args", args).put("typed", typed).apply { if (session != null) put("session", session) }.toString().toByteArray()) }
      if (c.responseCode !in 200..299) {
        val err = runCatching { JSONObject(c.errorStream.bufferedReader().readText()).optString("error") }.getOrNull()
        throw BridgeException(err ?: "bridge said ${c.responseCode}")
      }
      JSONObject(c.inputStream.bufferedReader().readText()).optString("text")
    } finally {
      c.disconnect()
    }
  }
}
