package dev.aos.cast

import android.Manifest
import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.ToneGenerator
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import kotlin.coroutines.resume

/**
 * Always listening for the wake word while it runs, from the home screen and with the screen
 * off. A foreground service with a microphone type: Android shows a notification and the mic
 * indicator the whole time. Waiting for the name stays on the phone (Vosk); after it, the sentence
 * goes to Gemini Live (token from the bridge), or to the phone's recognizer and the bridge without a key.
 */
class WakeService : Service() {
  companion object {
    private const val ACTION_STOP = "dev.aos.cast.STOP"
    private const val ACTION_LISTEN = "dev.aos.cast.LISTEN"
    private const val ACTION_ONCE = "dev.aos.cast.ONCE"
    private const val ACTION_ENROL = "dev.aos.cast.ENROL"
    private const val ACTION_FORGET = "dev.aos.cast.FORGET"
    private const val CHANNEL = "listening"
    private const val NOTE_ID = 7
    private const val RATE = 16000
    /** Extra voiceprint similarity a wake needs before "call X" dials without asking. */
    private const val STRICT_MARGIN = 0.1f
    const val WAKE = "friday"

    fun start(c: Context) {
      c.startForegroundService(Intent(c, WakeService::class.java))
    }

    fun stop(c: Context) {
      c.startService(Intent(c, WakeService::class.java).setAction(ACTION_STOP))
    }

    fun ask(c: Context, text: String) {
      c.startService(Intent(c, WakeService::class.java).setAction(ACTION_LISTEN).putExtra("ask", text.take(300)))
    }

    /** Next five "Friday"s teach it his voice (nothing else happens on them). */
    fun enrol(c: Context) { c.startService(Intent(c, WakeService::class.java).setAction(ACTION_ENROL)) }
    fun forgetVoice(c: Context) { c.startService(Intent(c, WakeService::class.java).setAction(ACTION_FORGET)) }

    /** Tap to talk with always-listen off: one Live conversation (through the bridge relay), then the service stops. */
    fun talkOnce(c: Context) {
      c.startForegroundService(Intent(c, WakeService::class.java).setAction(ACTION_ONCE))
    }

    fun listenNow(c: Context) {
      c.startService(Intent(c, WakeService::class.java).setAction(ACTION_LISTEN))
    }
  }

  private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  @Volatile private var forceCommand = false
  /** Started by a tap with always-listen off: stop after this one conversation. */
  @Volatile private var once = false
  /** When the name was first spotted (for the timing line). */
  private var wakeAt = 0L
  private var running = false
  @Volatile private var askText: String? = null
  @Volatile private var current: LiveTalk? = null
  private val bubble: Bubble by lazy { Bubble(this) { current?.stop() ?: bubble.hide() } }
  private val shownApprovals = mutableSetOf<Int>()
  @Volatile private var currentSession: String? = null
  /** A note for the next session right after a refresh reconnect. */
  @Volatile private var afterStart: String? = null

  /**
   * An aos approval as a pop-up on the overlay, opening it (and lighting the screen) when it is closed.
   * His tap is the only way to decide it; the result goes to the open conversation, if any. Main thread.
   */
  private fun popApproval(list: List<Approval>, again: Boolean = false) {
    val a = list.firstOrNull { again || it.id !in shownApprovals } ?: return
    if (!bubble.allowed()) return
    shownApprovals += a.id
    val solo = current == null
    val related = a.channel == "aos-cast" || System.currentTimeMillis() - handedAt < 15 * 60_000
    if (solo && related && !again) {
      // Something he started by voice: open a conversation that reads it to him (hands-free), card included.
      wakeScreen()
      afterStart = null; readOnStart = a to (list.size - 1); wakeAgent = "operator"; forceCommand = true
      return
    }
    if (solo) {
      bubble.show("aos", 0xff8b7cf6)
      bubble.state("Needs your OK")
      wakeScreen()
    }
    current?.let { if (spoken == null) readApproval(it, a, list.size - 1) }
    bubble.approval(a, list.size - 1) { yes ->
      if (spoken?.a?.id == a.id) spoken = null
      scope.launch {
        val msg = runCatching { Hub.bridge().decide(a.id, yes) }.getOrElse { "That didn't go through: ${it.message}" }
        Log.i("aos-live", "approval #${a.id} ${if (yes) "approved" else "rejected"} by tap: $msg")
        currentSession?.let { s -> if (current != null) runCatching { Hub.bridge().log(s, "tool", "approval #${a.id} ${if (yes) "approved" else "rejected"} by tap: $msg") } }
        val t = current
        when {
          t == null -> {}
          // phone_call is fixed into a session's tools when it starts: reconnect so calls work right now.
          yes && msg.startsWith("Calls are on") -> t.refresh("calls on")
          else -> t.note("He just tapped ${if (yes) "Approve" else "Reject"} on aos approval #${a.id}. Result: $msg Tell him in one short sentence.")
        }
        withContext(Dispatchers.Main) {
          if (current == null) {
            bubble.state(msg)
            kotlinx.coroutines.delay(1800)
            if (current == null) bubble.hide()
          }
        }
      }
    }
  }

  /**
   * After a hand-off: the overlay slides away once the agent has said "it's with aos", and rises again
   * by itself when aos answers (up to 10 min), with the answer read out. An open conversation just hears it.
   */
  private fun awaitAos(agent: String) {
    handedAt = System.currentTimeMillis()
    current?.finishAfterReply()
  }
  @Volatile private var handedAt = 0L
  @Volatile private var readOnStart: Pair<Approval, Int>? = null
  /** The agent a self-started session (aos's answer) talks as. */
  @Volatile private var wakeAgent: String? = null
  /** The last wake's voice passed the strict check (threshold + margin): allows a direct call. */
  @Volatile private var strongWake = false

  /** An approval read out loud, waiting for his spoken answer in the next turn. */
  private data class Spoken(val a: Approval, val turn: Int, val sends: Boolean)
  @Volatile private var spoken: Spoken? = null

  /** Read an approval out in the open conversation; his next turn (words + voiceprint) can decide it. */
  private fun readApproval(t: LiveTalk, a: Approval, more: Int) {
    val sends = a.channel != "aos-cast"
    val what = a.draft.lines().firstOrNull { it.isNotBlank() && !it.startsWith("SEND AS") }?.take(160).orEmpty()
    spoken = Spoken(a, t.turnCount, sends)
    t.note(
      "Read this aos approval to him in one sentence: #${a.id}, ${a.channel}${if (a.recipient.isNotBlank()) " to ${a.recipient}" else ""}: \"$what\"." +
        (if (sends) " Say it messages ${a.recipient.ifBlank { "someone" }} and is riskier, so he must say \"yes send\" to approve, or tap." else " He can say yes, or tap.") +
        (if (more > 0) " There are $more more in the app." else "") +
        " Mention it once only, then follow whatever he says next: never bring it up again, never ask him to approve, and never let it stop you doing what he asks." +
        " If he answers it with a yes, say only \"one moment\": the phone decides it from his own voice, never you. Never say it is approved unless told so.",
    )
  }

  /** His answer to a read-out approval: a clear (named, for sends) yes AND his voiceprint, else it stays for a tap. */
  private suspend fun checkSpoken(t: LiveTalk) {
    val s = spoken ?: return
    val mark = t.turnEndMark(s.turn + 1) ?: return
    val at = t.turnEndTime(s.turn + 1) ?: return
    val answer = t.heardSince(mark).trim()
    if (answer.isBlank()) return
    spoken = null
    // Only a short answer with yes/no/send words is an answer to the approval; anything else means he moved on.
    if (!WakeLogic.answersApproval(answer)) { Log.i("aos-live", "approval #${s.a.id}: he moved on ('${answer.take(60)}')"); return }
    val words = if (s.sends) WakeLogic.namedYes(answer) else WakeLogic.clearYes(answer, emptySet())
    val audio = t.voiceSince(at)
    val v = withContext(Dispatchers.IO) { loadSpk()?.let { Voiceprint.embed(loadModel(), it, RATE, WakeLogic.castGrammar(), audio) } }
    val voice = voiceprint.verifies(v)
    Log.i("aos-live", "spoken answer to #${s.a.id}: '$answer' words=$words voice=$voice (${audio.size} frames)")
    val why = when {
      !words -> if (s.sends) "he didn't say a clear \"yes send\"" else "that wasn't a clear yes"
      !voice -> "his voice check didn't pass (too short or not clear)"
      else -> null
    }
    if (why != null) {
      currentSession?.let { runCatching { Hub.bridge().log(it, "tool", "approval #${s.a.id} not decided by voice: $why ('$answer')") } }
      t.note("Approval #${s.a.id} was NOT approved: $why. It's still on the card: he can tap Approve. Tell him in one sentence.")
      return
    }
    val msg = runCatching { Hub.bridge().decide(s.a.id, true, byVoice = true) }.getOrElse { "That didn't go through: ${it.message}" }
    currentSession?.let { runCatching { Hub.bridge().log(it, "tool", "approval #${s.a.id} approved by voice: $msg ('$answer')") } }
    withContext(Dispatchers.Main) { bubble.approvalHide() }
    if (msg.startsWith("Calls are on")) t.refresh("calls on") else t.note("Approval #${s.a.id} is approved by his voice. Result: $msg Tell him in one short sentence.")
  }

  /** Free for a check-in: screen on, not in a call, nothing playing, no conversation open. */
  private fun phoneFree(): Boolean {
    val am = getSystemService(android.media.AudioManager::class.java)
    return current == null && getSystemService(android.os.PowerManager::class.java).isInteractive &&
      am.mode == android.media.AudioManager.MODE_NORMAL && !am.isMusicActive
  }

  @Suppress("DEPRECATION")
  private fun wakeScreen() {
    val pm = getSystemService(android.os.PowerManager::class.java)
    if (!pm.isInteractive) pm.newWakeLock(android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP, "aos:approval").acquire(10_000)
  }
  private val phone by lazy { PhoneControl(this) { current } }
  private var model: Model? = null
  private var spk: org.vosk.SpeakerModel? = null
  private val voiceprint by lazy { Voiceprint(this).also { Hub.voiceKnown = it.enrolled } }
  private val tones by lazy { ToneGenerator(AudioManager.STREAM_MUSIC, 70) }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    Hub.init(this)
    Crash.report()
    Hub.voiceKnown = voiceprint.enrolled
    val nm = getSystemService(NotificationManager::class.java)
    nm.createNotificationChannel(NotificationChannel(CHANNEL, "Listening for the wake word", NotificationManager.IMPORTANCE_LOW))
    // New aos approvals pop up on the overlay within ~15 s, even when no one is talking.
    scope.launch {
      while (isActive) {
        kotlinx.coroutines.delay(15_000)
        if (!Hub.configured()) continue
        val box = runCatching { Hub.bridge().inbox(free = phoneFree()) }.getOrNull() ?: run { Hub.reach(force = true); null } ?: continue
        val list = box.approvals
        shownApprovals.retainAll(list.map { it.id }.toSet())
        if (list.any { it.id !in shownApprovals }) withContext(Dispatchers.Main) { popApproval(list) }
        // aos answered a voice request: read it now, in the open conversation or a new one that rises by itself.
        box.answer?.let { text ->
          Log.i("aos-live", "aos answer arrived")
          val note = "aos answered: $text Read this to him now, briefly, in your own words."
          val t = current
          if (t != null) t.note(note) else { afterStart = note; wakeAgent = box.answerAgent ?: "operator"; wakeScreen(); forceCommand = true }
        }
        // Stareha's check-in: only handed out when the phone said it was free.
        box.checkin?.let { note ->
          Log.i("aos-live", "check-in from ${box.checkinAgent}")
          if (current == null) { afterStart = note; wakeAgent = box.checkinAgent ?: "heart"; forceCommand = true }
        }
      }
    }
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    when (intent?.action) {
      ACTION_STOP -> {
        stopSelf()
        return START_NOT_STICKY
      }
      ACTION_ENROL -> {
        voiceprint.startEnrol()
        Hub.status = "Say \"Friday\" 5 times, a few seconds apart (0/5)"
        return START_STICKY
      }
      ACTION_FORGET -> {
        voiceprint.forget()
        Hub.voiceKnown = false
        Hub.status = "Voice forgotten: any voice wakes Friday"
        return START_STICKY
      }
      ACTION_LISTEN -> {
        askText = if (BuildConfig.DEBUG) intent.getStringExtra("ask") else null
        forceCommand = true
        return START_STICKY
      }
      ACTION_ONCE -> {
        forceCommand = true
        if (!running) once = true
      }
      else -> { once = false; Hub.alwaysOn = true }
    }
    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
      Hub.status = "Mic permission needed"
      stopSelf()
      return START_NOT_STICKY
    }
    val n = note("Say \"Friday\" any time")
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
      startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
    } else {
      startForeground(NOTE_ID, n)
    }
    if (!running) {
      running = true
      scope.launch { run() }
    }
    return if (once) START_NOT_STICKY else START_STICKY
  }

  override fun onDestroy() {
    Hub.alwaysOn = false
    current?.stop()
    bubble.hide()
    scope.cancel()
    model?.close()
    tones.release()
    super.onDestroy()
  }

  private fun note(text: String): Notification {
    val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)
    val stop = PendingIntent.getService(
      this, 1, Intent(this, WakeService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE,
    )
    return Notification.Builder(this, CHANNEL)
      .setSmallIcon(R.drawable.ic_note)
      .setContentTitle("Friday is listening")
      .setContentText(text)
      .setStyle(Notification.BigTextStyle().bigText(text))
      .setOngoing(true)
      .setContentIntent(open)
      .addAction(Notification.Action.Builder(null, "Stop", stop).build())
      .build()
  }

  private fun updateNote(text: String) {
    getSystemService(NotificationManager::class.java).notify(NOTE_ID, note(text))
  }

  private fun loadModel(): Model {
    model?.let { return it }
    return Model(unpack("vosk-en-in").absolutePath).also { model = it }
  }

  /** The speaker model for the voiceprint; null if it isn't in this build (then every voice wakes it). */
  private fun loadSpk(): org.vosk.SpeakerModel? {
    spk?.let { return it }
    return runCatching { org.vosk.SpeakerModel(unpack("vosk-spk").absolutePath) }
      .onFailure { Log.w("aos-voice", "no speaker model: ${it.message}") }.getOrNull().also { spk = it }
  }

  private fun unpack(name: String): File {
    val dir = File(filesDir, name)
    val marker = File(dir, ".ok-v1")
    if (!marker.exists()) {
      Hub.status = "Getting the wake word ready (first time only)"
      dir.deleteRecursively()
      val files = assets.open("$name.files").bufferedReader().readLines().filter { it.isNotBlank() }
      for (f in files) {
        val out = File(dir, f)
        out.parentFile?.mkdirs()
        assets.open("$name/$f").use { i -> out.outputStream().use { o -> i.copyTo(o) } }
      }
      marker.writeText("ok")
    }
    return dir
  }

  @SuppressLint("MissingPermission") // checked in onStartCommand
  private fun openMic(): AudioRecord {
    val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
    return AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, RATE, AudioFormat.CHANNEL_IN_MONO,
      AudioFormat.ENCODING_PCM_16BIT, maxOf(min, RATE))
  }

  private suspend fun run() {
    val m = try {
      loadModel()
    } catch (e: Exception) {
      withContext(Dispatchers.Main) { Hub.idle("Wake word failed to load: ${e.message}") }
      stopSelf()
      return
    }
    withContext(Dispatchers.Main) { if (Hub.phase != Phase.Setup) Hub.idle("Say \"Friday\" or tap") }
    // Vosk only listens for the name (a tiny grammar, all on the phone). Understanding is Gemini's job.
    val spotter = Recognizer(m, RATE.toFloat(), WakeLogic.castGrammar())
    val buf = ShortArray(RATE / 10)
    val ring = ArrayDeque<ShortArray>()
    try {
      while (scope.isActive) {
        val mic = openMic()
        mic.startRecording()
        spotter.reset()
        ring.clear()
        var heardSince = -1 // chunks since the name showed up in a partial; -1 = not yet
        var token: Deferred<LiveToken?>? = null
        var tokenFor: String? = null
        var call: List<ShortArray>? = null
        while (scope.isActive && call == null) {
          if (forceCommand) {
            forceCommand = false
            wakeAt = android.os.SystemClock.elapsedRealtime()
            call = emptyList()
            break
          }
          val n = mic.read(buf, 0, buf.size)
          if (n <= 0) continue
          val chunk = buf.copyOf(n)
          ring.addLast(chunk)
          if (heardSince < 0 && ring.size > 20) ring.removeFirst() // 2 s before the name
          val final = spotter.acceptWaveForm(chunk, n)
          if (!final) {
            val early = if (heardSince < 0 && !mediaPlaying()) WakeLogic.spotPartial(WakeLogic.text(spotter.partialResult, "partial")) else null
            if (early != null) {
              heardSince = 0
              wakeAt = android.os.SystemClock.elapsedRealtime()
              tokenFor = early
              token = prefetch(early) // in parallel with the rest of the sentence (reused if fresh)
            } else if (heardSince >= 0 && ++heardSince > 60) {
              call = ring.toList() // 6 s and still talking: go anyway
            }
            continue
          }
          val spotted = WakeLogic.text(spotter.result)
          // Reels, videos, music on this phone: its own speaker must not wake us. (Tap the orb to talk then.)
          val hit = WakeLogic.spot(spotted)?.takeIf { !mediaPlaying() || run { Log.i("aos-wake", "ignored '$spotted': media is playing"); false } }
          val words = hit?.second
          Log.i("aos-wake", "spotter='$spotted' calls=${hit?.first}")
          if (hit != null && hit.first != tokenFor) { // the partial guessed another name
            tokenFor = hit.first
            token = prefetch(hit.first)
          }
          if (words == null) { // no name, or "[unk] friday": mentioned mid-sentence, not a call
            heardSince = -1
            token = null // kept as the spare for a minute
            while (ring.size > 20) ring.removeFirst()
            continue
          }
          if (heardSince < 0) wakeAt = android.os.SystemClock.elapsedRealtime()
          call = ring.toList()
        }
        mic.stop()
        mic.release()
        if (call != null && call.isNotEmpty()) {
          // Whose voice? Only the owner's wakes it (once he has enrolled).
          val sp = loadSpk()
          val v = sp?.let { Voiceprint.embed(m, it, RATE, WakeLogic.castGrammar(), call) }
          if (voiceprint.enrolling) {
            val n = if (v != null) voiceprint.addSample(v) else 0
            withContext(Dispatchers.Main) {
              tones.startTone(ToneGenerator.TONE_PROP_BEEP, 80)
              Hub.voiceKnown = voiceprint.enrolled
              Hub.status = if (voiceprint.enrolled) "Got your voice: Friday now wakes only for you" else if (v == null) "Didn't catch that, say \"Friday\" again" else "Say \"Friday\" again ($n/${Voiceprint.NEEDED})"
            }
            continue
          }
          if (!voiceprint.matches(v)) {
            Log.i("aos-voice", "not his voice: ignored")
            continue
          }
          strongWake = voiceprint.verifies(v, STRICT_MARGIN)
        }
        if (call != null) { if (token != null && spare?.second === token) spare = null; handle(call, token) }
        if (once) { withContext(Dispatchers.Main) { stopSelf() }; break }
      }
    } finally {
      spotter.close()
    }
  }

  // One early token per agent, reused for a minute: a run of false "Friday" partials (TV, talk that
  // only mentions the name) must not mint a new session every few seconds.
  private var spare: Pair<String, Deferred<LiveToken?>>? = null
  private var spareAt = 0L

  private fun prefetch(agent: String): Deferred<LiveToken?> {
    val s = spare
    val now = android.os.SystemClock.elapsedRealtime()
    if (s != null && s.first == agent && now - spareAt < 60_000 && !s.second.isCancelled) return s.second
    return scope.async(Dispatchers.IO) { liveToken(agent) }.also { spare = agent to it; spareAt = now }
  }

  private fun mediaPlaying(): Boolean = getSystemService(android.media.AudioManager::class.java).isMusicActive

  private suspend fun liveToken(agent: String? = null): LiveToken? {
    if (!Hub.reach()) { Log.w("aos-wake", "no bridge address answers"); return null }
    return try { Hub.bridge().live(agent) } catch (e: Exception) {
      Log.w("aos-wake", "no live token: ${e.message}")
      // The remembered address may have just gone away (left home): try the others once.
      if (e is java.io.IOException && e !is BridgeException && Hub.reach(force = true)) runCatching { Hub.bridge().live(agent) }.getOrNull() else null
    }
  }

  /** A call came in, with the audio of what was said. Gemini Live when the bridge has a key, else the old way. */
  private suspend fun handle(audio: List<ShortArray>, pending: Deferred<LiveToken?>?) {
    // Where this conversation came from: his voice, his tap, or the phone itself (aos's answer / an approval).
    val selfStarted = wakeAgent != null
    val byVoice = audio.isNotEmpty()
    val strong = strongWake.also { strongWake = false }
    val timing = Timing(if (wakeAt > 0) android.os.SystemClock.elapsedRealtime() - wakeAt else 0).also { wakeAt = 0 }
    phone.direct = { !selfStarted && askText == null && (!byVoice || strong) }
    withContext(Dispatchers.Main) {
      tones.startTone(ToneGenerator.TONE_PROP_ACK, 120)
      bubble.show(Hub.agent?.name ?: "Friday", Hub.agent?.color ?: 0xff3a7bd5)
      bubble.state("Connecting")
      Hub.clearTurn()
      Hub.phase = Phase.Thinking
      Hub.status = "Connecting"
    }
    var next: LiveToken? = pending?.await() ?: liveToken(wakeAgent?.also { wakeAgent = null } ?: Hub.picked)
    timing.mark("token")
    var reconnects = 0
    while (next != null) {
      val live: LiveToken = next
      next = null
      withContext(Dispatchers.Main) {
        Hub.agent = live.agent
        Hub.tierLine = "live · ${live.model}"
        Hub.phase = Phase.Listening
        Hub.status = "${live.agent.name} is listening"
      }
      val ask = askText.also { askText = null }
      bubble.show(live.agent.name, live.agent.color)
      bubble.state("Listening")
      val session = live.session
      val log: (String, String) -> Unit = { kind, text -> if (session != null && text.isNotBlank()) scope.launch { Hub.bridge().log(session, kind, text) } }
      phone.callsOn = live.calls
      // Pending aos approvals: answerable by his own tap on the overlay (never by the voice).
      scope.launch {
        val pend = runCatching { Hub.bridge().approvalsPending() }.getOrDefault(emptyList())
        withContext(Dispatchers.Main) { popApproval(pend, again = true) }
      }
      val talk = LiveTalk(
        live, audio,
        ask = ask,
        onHeard = { Hub.heard = it; bubble.heard(it) },
        onSaid = { Hub.reply = it; bubble.said(it) },
        onSpeaking = { on ->
          bubble.speaking(on)
          Hub.phase = if (on) Phase.Speaking else Phase.Listening
          Hub.status = if (on) "${live.agent.name} is speaking" else "${live.agent.name} is listening"
        },
        onLevel = { Hub.level = it; bubble.level(it) },
        tool = { name, args ->
          Log.i("aos-live", "tool $name $args")
          if (phone.handles(name)) {
            val out = withContext(Dispatchers.Main) { runCatching { phone.run(name, args) }.getOrElse { "That failed: ${it.message}" } }
            Log.i("aos-live", "tool $name -> $out")
            log("tool", "$name $args: $out")
            out
          } else {
            val out = runCatching { Hub.bridge().tool(live.agent.id, name, args, session, ask != null) }
            Log.i("aos-live", "tool $name -> ${out.exceptionOrNull()?.message ?: "ok"}")
            if (name == "aos_ask" && out.getOrNull()?.startsWith("Handed to aos") == true) awaitAos(live.agent.id)
            out.getOrThrow()
          }
        },
        // In order (the bridge pairs them into its memory of today's talk).
        relay = Hub.bridge().liveRequest(live.token),
        timing = timing,
        speak = if (Hub.designedVoice) { text -> Hub.bridge().speak(text, live.agent.id) } else null,
        onTurn = { h, s -> scope.launch { current?.let { checkSpoken(it) } }; if (session != null) scope.launch { runCatching { Hub.bridge().log(session, "heard", h.ifBlank { "(no words caught)" }); Hub.bridge().log(session, "said", s)?.let { fix -> Log.i("aos-live", "claim check: correction sent"); current?.note(fix) } } } },
      )
      current = talk
      currentSession = session
      afterStart?.let { n -> afterStart = null; scope.launch { delay(1_500); if (current === talk) talk.note(n) } }
      readOnStart?.let { (a, more) -> readOnStart = null; scope.launch { delay(1_500); if (current === talk) withContext(Dispatchers.Main) { readApproval(talk, a, more) } } }
      phone.onAsk = { who -> bubble.callCard(who, { val r = phone.tapCall(); log("tool", "tap Call: $r") }, { phone.tapCancel(); log("tool", "tap Cancel") }) }
      phone.onDone = { bubble.callCardHide() }
      val why = try { talk.run(scope) } finally { current = null }
      val tl = timing.line(live.agent.id, Hub.designedVoice) + " addr=${Hub.active?.let { Hub.label(it) } ?: "?"}"
      Log.i("aos-live", tl)
      scope.launch { runCatching { Hub.bridge().timing(tl) } }
      Log.i("aos-live", "session ${live.agent.id} ended: $why")
      log("end", why)
      // Gemini ends long sessions (goAway / a dropped socket): carry on in a fresh one, with the same
      // agent and the turns so far (the bridge hands them over), without closing on him.
      if (why.startsWith("refresh")) {
        withContext(Dispatchers.Main) { bubble.state("Updating") }
        delay(1_700)
        next = liveToken(live.agent.id)
        if (next != null) { afterStart = "Calls are on now: he turned them on with his tap on the approval, and phone_call works in this conversation. Tell him in one short sentence."; continue }
      }
      if ((why.startsWith("Gemini asked to reconnect") || why.startsWith("Gemini closed")) && reconnects < 3) {
        reconnects++
        withContext(Dispatchers.Main) { bubble.state("Reconnecting") }
        delay(1_700) // let the last turn reach the bridge first
        next = liveToken(live.agent.id)
        if (next != null) continue
      }
      withContext(Dispatchers.Main) { bubble.hide() }
      if (Hub.reply.isNotBlank()) updateNote("${live.agent.name}: ${Hub.reply}")
      withContext(Dispatchers.Main) {
        Hub.idle(if (why in setOf("quiet", "ended", "closed", "stopped", "not for us")) "Say \"Friday\" or tap" else why)
      }
      return
    }
    if (!Hub.reachable) {
      // His PC is out of reach: say so plainly instead of going quiet.
      withContext(Dispatchers.Main) {
        val why = Hub.unreachable()
        bubble.state(why)
        tones.startTone(ToneGenerator.TONE_PROP_NACK, 200)
        Hub.idle(why)
        updateNote(why)
      }
      delay(3_000)
      withContext(Dispatchers.Main) { bubble.hide() }
      return
    }
    withContext(Dispatchers.Main) { bubble.hide() }
    // No Gemini key on the bridge: the phone's own recognizer for the words, then the bridge.
    delay(200)
    val text = withContext(Dispatchers.Main) { listenOnce() }.orEmpty()
    if (text.isBlank()) {
      withContext(Dispatchers.Main) { Hub.idle("Didn't catch that. Say \"Friday\" or tap") }
      return
    }
    val reply = withContext(Dispatchers.Main) { Hub.turn(text) }
    if (reply != null) updateNote("${Hub.agent?.name ?: "Friday"}: $reply")
    while (scope.isActive && withContext(Dispatchers.Main) { Hub.speaking() }) delay(150)
    withContext(Dispatchers.Main) { if (Hub.phase == Phase.Idle) Hub.status = "Say \"Friday\" or tap" }
  }

  /** The phone's own recognizer (better than the small model) for the command after "Friday". */
  private suspend fun listenOnce(): String? = suspendCancellableCoroutine { cont ->
    val ears = Ears(this)
    Hub.clearTurn()
    Hub.phase = Phase.Listening
    Hub.status = "Listening"
    ears.listen(
      locale = "en-IN",
      onPartial = { Hub.heard = it },
      onFinal = {
        ears.stop()
        if (cont.isActive) cont.resume(it)
      },
      onError = {
        ears.stop()
        if (cont.isActive) cont.resume(null)
      },
      onLevel = { Hub.level = it },
    )
    cont.invokeOnCancellation { ears.stop() }
  }


}
