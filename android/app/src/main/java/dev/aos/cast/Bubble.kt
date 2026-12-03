package dev.aos.cast

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/**
 * The floating card for a conversation, like the Google Assistant sheet: over whatever app is open,
 * without opening ours. A pulsing dot in the agent's colour, what was heard, what the agent says.
 * Tap it to end the conversation. Needs "Display over other apps"; Android keeps it under the lock screen.
 * Main thread only.
 */
class Bubble(private val context: Context, private val onTap: () -> Unit) {
  private val wm = context.getSystemService(WindowManager::class.java)
  private var root: LinearLayout? = null
  private var dot: Dot? = null
  private var name: TextView? = null
  private var heard: TextView? = null
  private var said: TextView? = null

  private fun dp(v: Float) = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, context.resources.displayMetrics)

  fun allowed(): Boolean = Settings.canDrawOverlays(context)

  fun show(agentName: String, color: Long) {
    if (!allowed()) return
    if (root != null) {
      name?.text = agentName
      dot?.color = color.toInt()
      return
    }
    val pad = dp(14f).toInt()
    val card = LinearLayout(context).apply {
      orientation = LinearLayout.HORIZONTAL
      gravity = Gravity.CENTER_VERTICAL
      setPadding(pad, pad, pad + pad / 2, pad)
      background = GradientDrawable().apply {
        cornerRadius = dp(26f)
        setColor(Color.argb(240, 20, 22, 28))
        setStroke(dp(1f).toInt(), Color.argb(60, 255, 255, 255))
      }
      elevation = dp(8f)
      setOnClickListener { onTap() }
    }
    val d = Dot(context).apply { this.color = color.toInt() }
    card.addView(d, LinearLayout.LayoutParams(dp(40f).toInt(), dp(40f).toInt()).apply { marginEnd = pad })
    val texts = LinearLayout(context).apply { orientation = LinearLayout.VERTICAL }
    val n = TextView(context).apply {
      text = agentName
      setTextColor(Color.WHITE)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
      paint.isFakeBoldText = true
    }
    val h = TextView(context).apply {
      setTextColor(Color.argb(170, 255, 255, 255))
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
      maxLines = 1
      ellipsize = TextUtils.TruncateAt.START
      text = "Listening"
    }
    val s = TextView(context).apply {
      setTextColor(Color.WHITE)
      setTextSize(TypedValue.COMPLEX_UNIT_SP, 15f)
      maxLines = 3
      ellipsize = TextUtils.TruncateAt.START
    }
    texts.addView(n)
    texts.addView(h)
    texts.addView(s)
    card.addView(texts, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

    val lp = WindowManager.LayoutParams(
      WindowManager.LayoutParams.MATCH_PARENT,
      WindowManager.LayoutParams.WRAP_CONTENT,
      WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
      WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
      PixelFormat.TRANSLUCENT,
    ).apply {
      gravity = Gravity.BOTTOM
      val m = dp(12f).toInt()
      horizontalMargin = 0f
      y = dp(28f).toInt()
      card.setPadding(card.paddingLeft, card.paddingTop, card.paddingRight, card.paddingBottom)
      x = 0
      width = context.resources.displayMetrics.widthPixels - 2 * m
    }
    try {
      wm.addView(card, lp)
    } catch (_: Exception) {
      return // permission revoked between the check and now
    }
    root = card
    dot = d
    name = n
    heard = h
    said = s
  }

  fun heard(text: String) {
    if (text.isNotBlank()) heard?.text = "“$text”"
  }

  fun said(text: String) {
    said?.text = text
  }

  fun state(line: String) {
    if (said?.text.isNullOrEmpty()) heard?.text = line
  }

  fun level(v: Float) {
    dot?.level = v
  }

  fun speaking(on: Boolean) {
    dot?.speaking = on
  }

  fun hide() {
    root?.let { runCatching { wm.removeView(it) } }
    root = null
    dot = null
    name = null
    heard = null
    said = null
  }

  /** A dot that breathes with the voice: the mic level while listening, a steady pulse while speaking. */
  private class Dot(context: Context) : View(context) {
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    var color = Color.rgb(58, 123, 213)
      set(v) { field = v; invalidate() }
    var level = 0f
      set(v) { field = v; invalidate() }
    var speaking = false
      set(v) { field = v; invalidate() }

    override fun onDraw(canvas: Canvas) {
      val cx = width / 2f
      val cy = height / 2f
      val base = minOf(cx, cy) * 0.55f
      val pulse = if (speaking) 0.18f + 0.12f * kotlin.math.sin(System.currentTimeMillis() / 120.0).toFloat() else level * 0.45f
      paint.color = color
      paint.alpha = 70
      canvas.drawCircle(cx, cy, minOf(cx, cy) * (0.75f + pulse * 0.5f), paint)
      paint.alpha = 255
      canvas.drawCircle(cx, cy, base * (1f + pulse * 0.3f), paint)
      if (speaking) postInvalidateOnAnimation()
    }
  }
}
