package dev.aos.cast

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.animation.OvershootInterpolator
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The agent's presence during a conversation, opening from inside the phone like the Assistant:
 * a liquid glow rises from the bezels (the app behind stays visible and usable), and a sheet slides
 * up from the bottom edge with a field of morphing dots and a dark glass pill (agent, what you said,
 * the reply). Tap the pill to end. Needs "Display over other apps"; Android keeps it under the lock
 * screen. Main thread only.
 */
class Bubble(private val context: Context, private val onTap: () -> Unit) {
  private val wm = context.getSystemService(WindowManager::class.java)
  private var glow: GlowView? = null
  private var sheet: FrameLayout? = null
  private var dots: DotsView? = null
  private var mic: View? = null
  private var name: TextView? = null
  private var heard: TextView? = null
  private var said: TextView? = null
  private var anim: ValueAnimator? = null
  private var card: View? = null
  private var shown = false
  private var accent = Color.rgb(58, 123, 213)

  private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, context.resources.displayMetrics)

  fun allowed(): Boolean = Settings.canDrawOverlays(context)

  private fun baseFlags() = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
    WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED

  fun show(agentName: String, color: Long) {
    if (!allowed() || Hub.foreground) return // the app's own screen shows the conversation
    val pal = Aura.palette(color.toInt())
    accent = color.toInt() or 0xff000000.toInt()
    if (shown) {
      name?.text = agentName
      glow?.palette = pal
      dots?.palette = pal
      (mic as? DotsView)?.palette = pal
      return
    }
    // 1) The glow: the whole screen, never takes a touch.
    val g = GlowView(context).apply { palette = pal; energy = 0.35f }
    val glp = WindowManager.LayoutParams(
      WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
      WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
      // Keep the screen on while he talks; the flag goes when the window is removed at the end.
      baseFlags() or WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON,
      PixelFormat.TRANSLUCENT,
    ).apply {
      if (Build.VERSION.SDK_INT >= 28) layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
      if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
      title = "aos-glow"
    }

    // 2) The sheet: dots across the bottom, a glass pill on top.
    val sheetH = dp(300f).toInt()
    val root = SheetRoot(context, dp(72f)) { onTap() }
    val d = DotsView(context, sphere = false).apply { palette = pal; listen = 1f }
    root.addView(d, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
    val pad = dp(16f).toInt()
    val pill = LinearLayout(context).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(pad + pad / 2, pad, pad, pad)
      background = GradientDrawable().apply {
        cornerRadius = dp(34f)
        colors = intArrayOf(Color.argb(190, 10, 11, 16), Color.argb(215, 18, 20, 28))
        orientation = GradientDrawable.Orientation.TOP_BOTTOM
        setStroke(dp(1f).toInt(), Color.argb(46, 255, 255, 255))
      }
      elevation = dp(10f)
      setOnClickListener { onTap() }
    }
    val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val n = TextView(context).apply {
      text = agentName
      setTextColor(Color.argb(200, 255, 255, 255))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
      letterSpacing = 0.12f
      isAllCaps = true
    }
    val h = TextView(context).apply {
      setTextColor(Color.argb(150, 255, 255, 255))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 14f)
      maxLines = 1
      ellipsize = TextUtils.TruncateAt.START
      text = "Listening"
    }
    val s = TextView(context).apply {
      setTextColor(Color.WHITE)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f)
      maxLines = 3
      ellipsize = TextUtils.TruncateAt.START
      visibility = View.GONE
    }
    texts.addView(n)
    texts.addView(h)
    texts.addView(s)
    pill.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    // The agent's disc: a small sphere of the same morphing dots.
    val m = DotsView(context, sphere = true).apply {
      palette = pal; listen = 1f; rise = 1f
      clipToOutline = true
      outlineProvider = object : android.view.ViewOutlineProvider() {
        override fun getOutline(view: View, outline: android.graphics.Outline) = outline.setOval(0, 0, view.width, view.height)
      }
      background = GradientDrawable().apply { shape = GradientDrawable.OVAL; setColor(Color.argb(255, 8, 9, 14)) }
    }
    val micSize = dp(64f).toInt()
    pill.addView(m, LinearLayout.LayoutParams(micSize, micSize).apply { marginStart = pad })
    root.addView(pill, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM).apply {
      val side = dp(14f).toInt()
      setMargins(side, 0, side, dp(30f).toInt())
    })
    val slp = WindowManager.LayoutParams(
      WindowManager.LayoutParams.MATCH_PARENT, sheetH,
      WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
      // Focusable (so Back reaches it) but not modal: touches outside go to the app and tell us.
      (baseFlags() and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()) or
        WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH,
      PixelFormat.TRANSLUCENT,
    ).apply {
      gravity = Gravity.BOTTOM
      if (Build.VERSION.SDK_INT >= 30) setFitInsetsTypes(0)
      title = "aos-sheet"
    }
    try {
      wm.addView(g, glp)
      wm.addView(root, slp)
    } catch (_: Exception) {
      runCatching { wm.removeView(g) }
      return // permission revoked between the check and now
    }
    glow = g; sheet = root; dots = d; mic = m; name = n; heard = h; said = s
    shown = true

    // In: the glow climbs out of the bottom bezel, the sheet rises with a small liquid overshoot.
    root.translationY = sheetH.toFloat()
    pill.alpha = 0f
    root.animate().translationY(0f).setDuration(520).setInterpolator(OvershootInterpolator(0.9f)).start()
    pill.animate().alpha(1f).setStartDelay(140).setDuration(320).start()
    animateRise(0f, 1f, 700) {}
  }

  private fun animateRise(from: Float, to: Float, ms: Long, end: () -> Unit) {
    anim?.cancel()
    anim = ValueAnimator.ofFloat(from, to).apply {
      duration = ms
      interpolator = DecelerateInterpolator(1.6f)
      addUpdateListener {
        val v = it.animatedValue as Float
        glow?.rise = v
        dots?.rise = v
      }
      addListener(object : android.animation.AnimatorListenerAdapter() {
        override fun onAnimationEnd(animation: android.animation.Animator) = end()
      })
      start()
    }
  }

  /** One pending aos approval above the pill, with the owner's own Approve / Reject buttons. */
  /** An aos approval as a glass pill over the sheet, same style as the call card. Only his tap decides. */
  fun approval(a: Approval, more: Int, decide: (Boolean) -> Unit) {
    val root = sheet ?: return
    card?.let { root.removeView(it) }
    val what = a.draft.lines().firstOrNull { it.isNotBlank() && !it.startsWith("SEND AS") }?.take(160).orEmpty()
    val title = if (a.channel == "aos-cast" && what.startsWith("SETTING calls=")) "Turn phone calls ${what.substringAfter("=").trim()}" else what
    card = pill(
      "NEEDS YOU · #${a.id} ${a.channel}${if (a.recipient.isNotBlank() && a.recipient != "phone") " → ${a.recipient}" else ""}${if (more > 0) " · +$more" else ""}",
      title, "Approve", "Reject",
    ) { yes -> card = null; decide(yes) }
  }

  fun approvalHide() { card?.let { v -> (v.parent as? android.view.ViewGroup)?.removeView(v) }; card = null }

  private fun pill(label: String, title: String, yesText: String, noText: String, done: (Boolean) -> Unit): View? {
    val root = sheet ?: return null
    val pad = dp(14f).toInt()
    val box = LinearLayout(context).apply {
      orientation = LinearLayout.VERTICAL
      setPadding(pad + pad / 2, pad, pad, pad)
      background = GradientDrawable().apply {
        cornerRadius = dp(30f)
        colors = intArrayOf(Color.argb(190, 10, 11, 16), Color.argb(215, 18, 20, 28))
        orientation = GradientDrawable.Orientation.TOP_BOTTOM
        setStroke(dp(1f).toInt(), Color.argb(46, 255, 255, 255))
      }
      elevation = dp(10f)
      alpha = 0f
      translationY = dp(24f)
    }
    box.addView(TextView(context).apply {
      text = label.uppercase(); setTextColor(Color.argb(200, 255, 255, 255)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f); letterSpacing = 0.12f
      maxLines = 1; ellipsize = TextUtils.TruncateAt.END
    })
    box.addView(TextView(context).apply {
      text = title; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 17f); maxLines = 3; ellipsize = TextUtils.TruncateAt.END
      setPadding(0, pad / 4, 0, pad / 2)
    })
    val row = LinearLayout(context).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.END }
    for (ok in listOf(false, true)) {
      row.addView(TextView(context).apply {
        text = if (ok) yesText else noText
        setTextColor(if (ok) Color.WHITE else Color.argb(190, 255, 255, 255))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(pad + pad / 3, pad * 2 / 3, pad + pad / 3, pad * 2 / 3)
        background = GradientDrawable().apply {
          cornerRadius = dp(22f)
          if (ok) setColor(Color.argb(150, Color.red(accent), Color.green(accent), Color.blue(accent)))
          else setColor(Color.argb(20, 255, 255, 255))
          setStroke(dp(1f).toInt(), if (ok) accent else Color.argb(46, 255, 255, 255))
        }
        setOnClickListener {
          if (!row.isEnabled) return@setOnClickListener
          row.isEnabled = false
          (box.parent as? android.view.ViewGroup)?.removeView(box)
          done(ok)
        }
      }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = pad / 2 })
    }
    box.addView(row)
    root.addView(box, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
      val side = dp(14f).toInt(); setMargins(side, dp(10f).toInt(), side, 0)
    })
    box.animate().alpha(1f).translationY(0f).setDuration(320).setInterpolator(OvershootInterpolator(0.8f)).start()
    return box
  }

  private var call: View? = null

  /** "Call Mom?" as a second glass pill over the sheet, in the agent's colour: his tap is the yes. */
  fun callCard(who: String, yes: () -> Unit, no: () -> Unit) {
    val root = sheet ?: return
    callCardHide()
    val pad = dp(14f).toInt()
    val box = LinearLayout(context).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(pad + pad / 2, pad, pad, pad)
      background = GradientDrawable().apply {
        cornerRadius = dp(34f)
        colors = intArrayOf(Color.argb(190, 10, 11, 16), Color.argb(215, 18, 20, 28))
        orientation = GradientDrawable.Orientation.TOP_BOTTOM
        setStroke(dp(1f).toInt(), Color.argb(46, 255, 255, 255))
      }
      elevation = dp(10f)
      alpha = 0f
      translationY = dp(24f)
    }
    val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    texts.addView(TextView(context).apply {
      text = "CALL"; setTextColor(Color.argb(200, 255, 255, 255)); setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f); letterSpacing = 0.12f
    })
    texts.addView(TextView(context).apply { text = who; setTextColor(Color.WHITE); setTextSize(TypedValue.COMPLEX_UNIT_SP, 18f) })
    box.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
    for (ok in listOf(false, true)) {
      box.addView(TextView(context).apply {
        text = if (ok) "Call" else "Not now"
        setTextColor(if (ok) Color.WHITE else Color.argb(190, 255, 255, 255))
        setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
        setPadding(pad + pad / 3, pad * 2 / 3, pad + pad / 3, pad * 2 / 3)
        background = GradientDrawable().apply {
          cornerRadius = dp(22f)
          if (ok) setColor(Color.argb(150, Color.red(accent), Color.green(accent), Color.blue(accent)))
          else setColor(Color.argb(20, 255, 255, 255))
          setStroke(dp(1f).toInt(), if (ok) accent else Color.argb(46, 255, 255, 255))
        }
        setOnClickListener { callCardHide(); if (ok) yes() else no() }
      }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply { marginStart = pad / 2 })
    }
    root.addView(box, FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP).apply {
      val side = dp(14f).toInt(); setMargins(side, dp(10f).toInt(), side, 0)
    })
    box.animate().alpha(1f).translationY(0f).setDuration(320).setInterpolator(OvershootInterpolator(0.8f)).start()
    call = box
  }

  fun callCardHide() {
    call?.let { v -> (v.parent as? android.view.ViewGroup)?.removeView(v) }
    call = null
  }

  fun heard(text: String) {
    if (text.isNotBlank()) heard?.text = "“$text”"
  }

  fun said(text: String) {
    val s = said ?: return
    s.text = text
    s.visibility = if (text.isBlank()) View.GONE else View.VISIBLE
  }

  fun state(line: String) {
    if (said?.text.isNullOrEmpty()) heard?.text = line
  }

  fun level(v: Float) {
    dots?.level = v
    glow?.level = v
    (mic as? DotsView)?.level = v
  }

  fun speaking(on: Boolean) {
    dots?.speak = if (on) 1f else 0f
    dots?.listen = if (on) 0f else 1f
    (mic as? DotsView)?.let { it.speak = if (on) 1f else 0f; it.listen = if (on) 0f else 1f }
    if (said?.text.isNullOrEmpty() || on) heard?.let { if (it.text == "Listening" || it.text == "Speaking") it.text = if (on) "Speaking" else "Listening" }
    glow?.energy = if (on) 0.75f else 0.35f
  }

  fun hide() {
    if (!shown) return
    shown = false
    val g = glow
    val r = sheet
    glow = null; sheet = null; dots = null; mic = null; card = null; call = null; name = null; heard = null; said = null
    r?.animate()?.translationY(r.height.toFloat())?.setDuration(320)?.setInterpolator(DecelerateInterpolator())?.start()
    // Fade the glow back into the bezel, then remove both windows.
    anim?.cancel()
    anim = ValueAnimator.ofFloat(g?.rise ?: 1f, 0f).apply {
      duration = 380
      addUpdateListener { g?.rise = it.animatedValue as Float }
      addListener(object : android.animation.AnimatorListenerAdapter() {
        override fun onAnimationEnd(animation: android.animation.Animator) {
          g?.let { runCatching { wm.removeView(it) } }
          r?.let { runCatching { wm.removeView(it) } }
        }
      })
      start()
    }
  }
}

/** The sheet's root: closes on Back, a touch outside the sheet, or a downward swipe. */
private class SheetRoot(context: Context, private val swipe: Float, private val close: () -> Unit) : FrameLayout(context) {
  private var downY = 0f
  private var closed = false

  init { isFocusableInTouchMode = true }

  private fun end() {
    if (closed) return
    closed = true
    close()
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    requestFocus()
  }

  override fun dispatchKeyEvent(event: android.view.KeyEvent): Boolean {
    if (event.keyCode == android.view.KeyEvent.KEYCODE_BACK) {
      if (event.action == android.view.KeyEvent.ACTION_UP) end()
      return true
    }
    return super.dispatchKeyEvent(event)
  }

  override fun dispatchTouchEvent(ev: android.view.MotionEvent): Boolean {
    if (ev.actionMasked == android.view.MotionEvent.ACTION_OUTSIDE) { end(); return true }
    return super.dispatchTouchEvent(ev)
  }

  override fun onInterceptTouchEvent(ev: android.view.MotionEvent): Boolean {
    when (ev.actionMasked) {
      android.view.MotionEvent.ACTION_DOWN -> downY = ev.rawY
      android.view.MotionEvent.ACTION_MOVE -> if (ev.rawY - downY > swipe / 3) return true
    }
    return false
  }

  override fun onTouchEvent(ev: android.view.MotionEvent): Boolean {
    when (ev.actionMasked) {
      android.view.MotionEvent.ACTION_DOWN -> { downY = ev.rawY; return true }
      android.view.MotionEvent.ACTION_MOVE -> translationY = (ev.rawY - downY).coerceAtLeast(0f)
      android.view.MotionEvent.ACTION_UP, android.view.MotionEvent.ACTION_CANCEL ->
        if (ev.rawY - downY > swipe) end() else animate().translationY(0f).setDuration(180).start()
    }
    return true
  }
}
