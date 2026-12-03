package dev.aos.cast

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/** Open state of the board screen (tasks, approvals, logs). */
object BoardState {
  var open by mutableStateOf(false)
}

private val Fg = Color(0xFFE9E7E2)
private val Dim = Color(0xFF8B8F98)
private val Card = Color(0xFF16181C)
private val Yes = Color(0xFF2E9E5B)
private val No = Color(0xFFB4483C)

data class Approval(val id: Int, val channel: String, val recipient: String, val draft: String)

fun approvals(board: JSONObject?): List<Approval> {
  val a = board?.opt("approvals") as? JSONArray ?: return emptyList()
  return (0 until a.length()).mapNotNull { i ->
    val o = a.optJSONObject(i) ?: return@mapNotNull null
    Approval(o.optInt("id"), o.optString("channel"), o.optString("recipient"), o.optString("draft"))
  }
}

private fun list(board: JSONObject?, key: String): List<JSONObject> {
  val a = board?.opt(key) as? JSONArray ?: return emptyList()
  return (0 until a.length()).mapNotNull { a.optJSONObject(it) }
}

private fun due(t: JSONObject): String {
  val d = t.optString("due_at")
  if (d.isBlank() || d == "null") return ""
  return runCatching {
    val at = java.time.OffsetDateTime.parse(d).atZoneSameInstant(java.time.ZoneId.systemDefault())
    "due " + at.format(java.time.format.DateTimeFormatter.ofPattern("d MMM, h:mm a"))
  }.getOrDefault("due " + d.take(10))
}

/** Open tasks as Overdue / Today / Later / No date (done and skipped left out). */
private fun taskGroups(tasks: List<JSONObject>): List<Pair<String, List<JSONObject>>> {
  val now = java.time.ZonedDateTime.now()
  val endOfToday = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
  val open = tasks.filter { it.optString("status") !in setOf("done", "skipped") }
  fun at(t: JSONObject) = runCatching { java.time.OffsetDateTime.parse(t.optString("due_at")).toZonedDateTime() }.getOrNull()
  val overdue = open.filter { at(it)?.isBefore(now) == true }.sortedBy { at(it) }
  val today = open.filter { at(it)?.let { d -> !d.isBefore(now) && d.isBefore(endOfToday) } == true }.sortedBy { at(it) }
  val later = open.filter { at(it)?.isBefore(endOfToday) == false }.sortedBy { at(it) }
  val none = open.filter { at(it) == null }
  return listOf("Overdue" to overdue, "Today" to today, "Later" to later, "No date" to none)
}

private fun voice(board: JSONObject?): List<String> {
  val a = board?.opt("voice") as? JSONArray ?: return emptyList()
  return (0 until a.length()).map { a.optString(it) }
}

@Composable
fun Board() {
  BackHandler { BoardState.open = false }
  val scope = rememberCoroutineScope()
  var data by remember { mutableStateOf<JSONObject?>(null) }
  var error by remember { mutableStateOf<String?>(null) }
  var tab by remember { mutableIntStateOf(0) }
  var reload by remember { mutableIntStateOf(0) }
  var busy by remember { mutableStateOf<Int?>(null) }
  var loading by remember { mutableStateOf(true) }
  // Load, and keep retrying every 5 s while it fails (the bridge may be restarting, or the phone off home Wi-Fi).
  LaunchedEffect(reload) {
    loading = true
    while (true) {
      try {
        data = Hub.bridge().board(); error = null
        if (reload == 0 && approvals(data).isEmpty()) tab = 1
        break
      } catch (e: Exception) {
        error = if (!Hub.reach(force = true)) "${Bridge.UNREACHABLE}. Retrying…" else "${e.message ?: "no answer"} (from ${Hub.active ?: Hub.url}). Retrying…"
        kotlinx.coroutines.delay(5_000)
      }
    }
    loading = false
  }
  Column(Modifier.fillMaxSize().padding(horizontal = 18.dp, vertical = 14.dp)) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text("Board", color = Fg, fontSize = 20.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
      TextButton(onClick = { reload++ }) { Text("Refresh", color = Dim, fontSize = 12.sp) }
      TextButton(onClick = { BoardState.open = false }) { Text("Close", color = Dim, fontSize = 12.sp) }
    }
    val pending = approvals(data)
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
      listOf("Needs you (${pending.size})", "Tasks", "Logs").forEachIndexed { i, t ->
        Text(
          t, color = if (tab == i) Fg else Dim, fontSize = 13.sp,
          modifier = Modifier.clip(RoundedCornerShape(16.dp)).background(if (tab == i) Card else Color.Transparent)
            .clickable { tab = i }.padding(horizontal = 12.dp, vertical = 7.dp),
        )
      }
    }
    error?.let {
      Column(Modifier.fillMaxWidth().padding(vertical = 8.dp).clip(RoundedCornerShape(14.dp)).background(Card).padding(12.dp)) {
        Text("Can't reach aos", color = No, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Text(it, color = Dim, fontSize = 12.sp)
        Text("Check: same Wi-Fi as the PC, and the bridge address in Settings.", color = Dim, fontSize = 12.sp)
      }
    }
    if (loading && data == null && error == null) Text("Loading…", color = Dim, fontSize = 13.sp)
    Spacer(Modifier.height(8.dp))
    LazyColumn(verticalArrangement = Arrangement.spacedBy(8.dp)) {
      when (tab) {
        0 -> {
          if (pending.isEmpty()) item { Text("Nothing waiting for you.", color = Dim, fontSize = 14.sp) }
          items(pending, key = { it.id }) { a ->
            Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card).padding(12.dp)) {
              Text("#${a.id} · ${a.channel} → ${a.recipient}", color = Fg, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
              Text(a.draft.take(900), color = Dim, fontSize = 13.sp)
              Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 8.dp)) {
                listOf(true, false).forEach { yes ->
                  Text(
                    if (yes) "✅ Approve" else "❌ Reject", color = Fg, fontSize = 14.sp,
                    modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(if (yes) Yes else No)
                      .clickable(enabled = busy == null) {
                        busy = a.id
                        scope.launch {
                          try { Hub.bridge().decide(a.id, yes) } catch (e: Exception) { error = e.message }
                          busy = null; reload++
                        }
                      }.padding(horizontal = 14.dp, vertical = 8.dp),
                  )
                }
              }
            }
          }
        }
        1 -> {
          val groups = taskGroups(list(data, "tasks"))
          if (data != null && groups.all { it.second.isEmpty() }) item { Text("No open tasks.", color = Dim, fontSize = 14.sp) }
          for ((label, rows) in groups) {
            if (rows.isEmpty()) continue
            item(key = label) { Text("$label (${rows.size})", color = if (label == "Overdue") No else Dim, fontSize = 12.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(top = 6.dp)) }
            items(rows, key = { "t" + it.optInt("id") }) { t ->
              val id = t.optInt("id")
              Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Card).padding(12.dp)) {
                Text("#$id ${t.optString("title")}", color = Fg, fontSize = 14.sp)
                Text(
                  listOf(t.optString("venture"), t.optString("owner"), t.optString("status"), due(t)).filter { it.isNotBlank() && it != "null" }.joinToString(" · "),
                  color = Dim, fontSize = 12.sp,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp), modifier = Modifier.padding(top = 8.dp)) {
                  listOf(false, true).forEach { skip ->
                    Text(
                      if (skip) "Skip" else "Done", color = Fg, fontSize = 13.sp,
                      modifier = Modifier.clip(RoundedCornerShape(10.dp)).background(if (skip) Color(0xFF2A2D33) else Yes)
                        .clickable(enabled = busy == null) {
                          busy = id
                          scope.launch {
                            try { Hub.bridge().closeTask(id, skip) } catch (e: Exception) { error = e.message }
                            busy = null; reload++
                          }
                        }.padding(horizontal = 14.dp, vertical = 7.dp),
                    )
                  }
                }
              }
            }
          }
        }
        else -> {
          item { Text("Voice", color = Dim, fontSize = 12.sp) }
          items(voice(data)) { Text(it, color = Fg, fontSize = 12.sp) }
          item { Text("Runner", color = Dim, fontSize = 12.sp) }
          items(list(data, "runs")) { r ->
            Text("${r.optString("started_at").take(16)} #${r.optInt("task_id")} ${r.optString("status")}: ${r.optString("summary").take(220)}", color = Fg, fontSize = 12.sp)
          }
          item { Text("Activity", color = Dim, fontSize = 12.sp) }
          items(list(data, "activity")) { a ->
            Text("${a.optString("at").take(16)} ${a.optString("channel")} · ${a.optString("account")}: ${a.optString("action")}", color = Fg, fontSize = 12.sp)
          }
        }
      }
    }
  }
}
