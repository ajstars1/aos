package dev.aos.cast

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import java.io.File

/**
 * Crashes and caught failures, kept on the phone and sent to the bridge's log on the next start, so a crash
 * away from home (no adb) still leaves its stack trace on the PC.
 */
object Crash {
  private var file: File? = null

  fun install(c: Context) {
    if (file != null) return
    file = File(c.filesDir, "crashes.txt")
    val before = Thread.getDefaultUncaughtExceptionHandler()
    Thread.setDefaultUncaughtExceptionHandler { t, e ->
      write("CRASH in ${t.name}", e)
      before?.uncaughtException(t, e)
    }
  }

  /** A failure that was caught (the talk ended, the app lived): kept for the next report. */
  fun note(e: Throwable) = write("caught", e)

  private fun write(kind: String, e: Throwable) {
    runCatching {
      val f = file ?: return
      if (f.length() > 64_000) f.delete()
      f.appendText("${java.time.Instant.now()} $kind: ${Log.getStackTraceString(e).take(3_000)}\n")
    }
  }

  /** Sends what was kept to the bridge, then forgets it. */
  fun report() {
    val f = file ?: return
    if (!f.exists() || f.length() == 0L) return
    CoroutineScope(Dispatchers.IO).launch {
      runCatching {
        val text = f.readText().takeLast(8_000)
        if (Hub.reach() && Hub.bridge().crash(text)) f.delete()
      }
    }
  }
}
