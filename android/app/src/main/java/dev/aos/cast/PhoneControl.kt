package dev.aos.cast

import android.Manifest
import android.app.SearchManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.ContactsContract
import android.provider.MediaStore
import android.view.KeyEvent
import org.json.JSONObject

/**
 * The phone_ tools of a Live session, run on the phone itself. A call goes out only when the person
 * answered yes, out loud, in a turn after the agent asked "calling X, ok?": the model cannot confirm
 * on its own. Nothing here sends a message or pays.
 */
class PhoneControl(private val c: Context, private val talk: () -> LiveTalk?) {

  private data class Pending(val name: String, val number: String, val turn: Int, val at: Long, val mark: Int, val asked: Set<String>)
  private var pending: Pending? = null
  /**
   * May this conversation dial straight away on "call X"? Set by the service: only when it was started by
   * his own voice (strict voiceprint match on the wake) or his own tap; never typed, never self-started.
   */
  var direct: () -> Boolean = { false }
  /** Calls on/off from the bridge, per conversation: only his tap on an aos approval turns it on. */
  @Volatile var callsOn = false

  /** Shows "Call X?" with Call / Cancel buttons on the overlay (his tap is a yes too). */
  var onAsk: ((String) -> Unit)? = null
  var onDone: (() -> Unit)? = null

  /** His tap on Call. Dials the contact he was asked about; nothing else. */
  fun tapCall(): String {
    if (!callsOn) return "Calling is switched off."
    val p = pending ?: return "Nothing to call."
    return dial(p, talk())
  }

  fun tapCancel() { pending = null; onDone?.invoke() }

  private fun dial(p: Pending, t: LiveTalk?): String {
    if (c.checkSelfPermission(Manifest.permission.CALL_PHONE) != PackageManager.PERMISSION_GRANTED) return "No call permission: tell him to allow calls for aos cast."
    pending = null
    onDone?.invoke()
    android.util.Log.i("aos-live", "dialing ${p.name}")
    c.startActivity(Intent(Intent.ACTION_CALL, Uri.fromParts("tel", p.number, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    t?.stop()
    return "Calling ${p.name}."
  }

  fun handles(name: String) = name.startsWith("phone_")

  suspend fun run(name: String, a: JSONObject): String = when (name) {
    "phone_call" -> call(a.optString("name"), a.optBoolean("confirm"))
    "phone_media" -> media(a.optString("action"))
    "phone_play" -> play(a.optString("query"), a.optString("app", "spotify"))
    "phone_alarm" -> start(Intent(AlarmClock.ACTION_SET_ALARM)
      .putExtra(AlarmClock.EXTRA_HOUR, a.optInt("hour")).putExtra(AlarmClock.EXTRA_MINUTES, a.optInt("minute"))
      .putExtra(AlarmClock.EXTRA_MESSAGE, a.optString("label").ifBlank { "aos" }).putExtra(AlarmClock.EXTRA_SKIP_UI, true),
      "Alarm set for %02d:%02d.".format(a.optInt("hour"), a.optInt("minute")))
    "phone_timer" -> start(Intent(AlarmClock.ACTION_SET_TIMER)
      .putExtra(AlarmClock.EXTRA_LENGTH, a.optInt("seconds")).putExtra(AlarmClock.EXTRA_MESSAGE, a.optString("label").ifBlank { "aos" })
      .putExtra(AlarmClock.EXTRA_SKIP_UI, true), "Timer running: ${a.optInt("seconds")} seconds.")
    "phone_open_app" -> openApp(a.optString("name"))
    "phone_torch" -> torch(a.optBoolean("on"))
    else -> throw IllegalArgumentException("unknown phone tool")
  }

  private fun start(i: Intent, ok: String): String {
    c.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    return ok
  }

  private suspend fun call(name: String, confirm: Boolean): String {
    val t = talk() ?: return "No conversation."
    if (!callsOn) return "NOT CALLED: calling is switched off for now. Tell him plainly."
    if (t.typed) return "NOT CALLED: calls need his own voice, not typed or test text."
    val p = pending
    if (confirm && p != null) {
      if (SystemClock.elapsedRealtime() - p.at > 90_000) { pending = null; onDone?.invoke(); return "NOT CALLED: that was too long ago. Ask him again." }
      if (t.turnCount <= p.turn) return "NOT CALLED. He has not answered yet. Do not say calling or connecting. Ask \"calling ${p.name}, ok?\" and wait."
      // His answer: only his words after the question finished ("calling X, ok?"), waiting up to 3 s for
      // the transcript. Must be a short, clear yes and nothing else.
      val qMark = t.turnEndMark(p.turn + 1) ?: return "NOT CALLED. You haven't asked him yet. Ask \"calling ${p.name}, ok?\" and wait."
      var answer = ""
      for (i in 0 until 20) {
        answer = t.heardSince(qMark).trim()
        if (answer.isNotBlank()) break
        kotlinx.coroutines.delay(250)
      }
      android.util.Log.i("aos-live", "call answer for ${p.name}: '$answer'")
      if (answer.isBlank()) return "NOT CALLED. His answer didn't come through. Do not say calling or connecting. Ask him to say yes again or tap Call on the screen."
      if (!WakeLogic.clearYes(answer, p.asked)) { pending = null; onDone?.invoke(); return "NOT CALLED: he said \"$answer\", not a clear yes. Tell him you won't call." }
      return dial(p, t) + " (his answer: \"$answer\")"
    }
    if (c.checkSelfPermission(Manifest.permission.READ_CONTACTS) != PackageManager.PERMISSION_GRANTED) return "No contacts permission: tell him to allow contacts for aos cast."
    // The model sometimes rewrites the name ("Mummy ji" for "mom"): also try his own words.
    val said = t.heardNow().lowercase().replace(Regex("[^a-z ]"), " ").split(Regex("\\s+"))
      .filter { it.length >= 2 && it !in setOf("call", "friday", "please", "to", "ko", "karo", "kar", "do", "phone", "can", "you", "the", "hey", "ok", "okay") }
    val hits = candidates(name).ifEmpty { said.firstNotNullOfOrNull { w -> candidates(w).ifEmpty { null } } ?: emptyList() }
    val hit = hits.firstOrNull()
      ?: return "NO MATCH: searched the phone's contacts for \"$name\"${if (said.isNotEmpty()) " and for his words \"${said.joinToString(" ")}\"" else ""}; none found. Say exactly that and ask how the contact is saved."
    val asked = (name.lowercase().split(Regex("[^a-z]+")) + said + listOf("call", "friday")).filter { it.isNotEmpty() }.toSet()
    val p0 = Pending(hit.first, hit.second, t.turnCount, SystemClock.elapsedRealtime(), t.heardMark, asked)
    // Straight away when he plainly asked in this wake, one contact matches, and the wake was his.
    val unique = hits.map { it.second.filter(Char::isDigit).takeLast(10) }.distinct().size == 1
    var mine = ""
    for (i in 0 until 8) { mine = t.heardSince(0); if (askedToCall(mine, hit.first, name)) break; kotlinx.coroutines.delay(250) }
    val askedNow = askedToCall(mine, hit.first, name)
    val direct = direct()
    android.util.Log.i("aos-live", "call ${hit.first}: unique=$unique asked='${mine.take(80)}' ($askedNow) direct=$direct")
    if (unique && askedNow && direct) return dial(p0, t) + " (straight away: he asked, one clear match)"
    pending = p0
    t.holdUntil = System.currentTimeMillis() + 25_000
    onAsk?.invoke(hit.first)
    return "NOT CALLED YET. Found ${hit.first}. Ask him exactly \"calling ${hit.first}, ok?\", then stop and wait. Only after he says yes, call phone_call again with confirm true. He can also tap Call on the screen. Never say calling or connecting unless phone_call returns \"Calling\"."
  }

  /** "call" (or phone / lagao / karo) and the contact's name, or the name he used, in his own words this wake. */
  private fun askedToCall(heard: String, contact: String, name: String): Boolean {
    val w = heard.lowercase().replace(Regex("[^a-z ]"), " ").split(Regex("\\s+")).filter { it.isNotEmpty() }.toSet()
    if (w.none { it in setOf("call", "phone", "ring", "dial", "lagao", "lagaao", "milao") }) return false
    val names = (contact.lowercase().split(Regex("[^a-z]+")) + name.lowercase().split(Regex("[^a-z]+"))).filter { it.length >= 2 }.toSet()
    val family = FAMILY.firstOrNull { g -> names.any { it in g } }.orEmpty()
    return w.any { it in names || it in family }
  }

  /** Every contact for a spoken name, best tier only: exact, else whole word, else starts-with/contains. */
  private fun candidates(spoken: String): List<Pair<String, String>> {
    val q = spoken.trim().lowercase().replace(Regex("[^a-z0-9 ]"), " ").split(Regex("\\s+"))
      .filter { it.isNotEmpty() && it !in setOf("my", "meri", "mere", "mera", "ji", "jee") }.joinToString(" ")
    if (q.isEmpty()) return emptyList()
    val all = contacts()
    android.util.Log.i("aos-live", "contacts: searching '$q' among ${all.size} numbers")
    fun tier(x: String, loose: Boolean): List<Pair<String, String>> {
      val exact = all.filter { it.first.lowercase() == x }
      if (exact.isNotEmpty()) return exact
      val word = all.filter { it.first.lowercase().split(' ').any { w -> w == x } }
      if (word.isNotEmpty() || !loose) return word
      return all.filter { it.first.lowercase().startsWith(x) }.ifEmpty { all.filter { it.first.lowercase().contains(x) } }
    }
    tier(q, true).let { if (it.isNotEmpty()) return it }
    val family = FAMILY.firstOrNull { g -> q.split(' ').any { it in g } } ?: return emptyList()
    return family.firstNotNullOfOrNull { f -> tier(f, false).ifEmpty { null } } ?: emptyList()
  }

  private fun contacts(): List<Pair<String, String>> {
    val all = mutableListOf<Pair<String, String>>()
    c.contentResolver.query(
      ContactsContract.CommonDataKinds.Phone.CONTENT_URI,
      arrayOf(ContactsContract.CommonDataKinds.Phone.DISPLAY_NAME, ContactsContract.CommonDataKinds.Phone.NUMBER),
      null, null, null,
    )?.use { cur -> while (cur.moveToNext()) all += (cur.getString(0) ?: "") to (cur.getString(1) ?: "") }
    return all.filter { it.first.isNotBlank() && it.second.isNotBlank() }
  }

  companion object {
    val FAMILY = listOf(
      listOf("mom", "mummy", "mum", "mumma", "mama", "maa", "ma", "mother", "ammi"),
      listOf("dad", "papa", "daddy", "father", "pappa", "pitaji", "abbu"),
    )
  }

  private fun media(action: String): String {
    val code = when (action) {
      "play" -> KeyEvent.KEYCODE_MEDIA_PLAY
      "pause" -> KeyEvent.KEYCODE_MEDIA_PAUSE
      "next" -> KeyEvent.KEYCODE_MEDIA_NEXT
      "previous" -> KeyEvent.KEYCODE_MEDIA_PREVIOUS
      else -> return "Unknown action."
    }
    val am = c.getSystemService(AudioManager::class.java)
    am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, code))
    am.dispatchMediaKeyEvent(KeyEvent(KeyEvent.ACTION_UP, code))
    return "Done: $action."
  }

  private fun play(query: String, app: String): String {
    val pkg = if (app == "ytmusic") "com.google.android.apps.youtube.music" else "com.spotify.music"
    val i = Intent(MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).setPackage(pkg)
      .putExtra(SearchManager.QUERY, query).putExtra(MediaStore.EXTRA_MEDIA_FOCUS, "vnd.android.cursor.item/*")
    if (i.resolveActivity(c.packageManager) == null) return "${if (pkg.contains("spotify")) "Spotify" else "YouTube Music"} can't take that here."
    return start(i, "Playing $query.")
  }

  private fun openApp(name: String): String {
    val pm = c.packageManager
    val q = name.trim().lowercase()
    val apps = pm.queryIntentActivities(Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER), 0)
      .map { it.loadLabel(pm).toString() to it.activityInfo.packageName }
    val hit = apps.firstOrNull { it.first.lowercase() == q } ?: apps.firstOrNull { it.first.lowercase().startsWith(q) }
      ?: apps.firstOrNull { it.first.lowercase().contains(q) } ?: return "No app called $name."
    val i = pm.getLaunchIntentForPackage(hit.second) ?: return "Can't open ${hit.first}."
    talk()?.stop()
    return start(i, "Opened ${hit.first}.")
  }

  private fun torch(on: Boolean): String {
    val cm = c.getSystemService(CameraManager::class.java)
    val id = cm.cameraIdList.firstOrNull { cm.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true }
      ?: return "No flashlight on this phone."
    cm.setTorchMode(id, on)
    return if (on) "Torch on." else "Torch off."
  }
}
