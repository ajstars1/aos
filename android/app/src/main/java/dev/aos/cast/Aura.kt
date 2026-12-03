package dev.aos.cast

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RuntimeShader
import android.os.Build
import android.view.Choreographer
import android.view.View
import androidx.annotation.RequiresApi

/**
 * The look of a voice: a liquid glow that rises from the phone's edges, and a field of dots that morphs
 * with the conversation (drifting when idle, a wave that follows your voice while listening, a pulsing
 * ring while the agent speaks). AGSL shaders on Android 13+; a plain fallback below that.
 */
object Aura {
  /** Three colours from the agent's one: itself, a neighbour on the colour wheel, and a light highlight. */
  fun palette(argb: Int): FloatArray {
    val hsv = FloatArray(3)
    Color.colorToHSV(argb, hsv)
    val a = Color.HSVToColor(floatArrayOf(hsv[0], (hsv[1] * 1.1f).coerceAtMost(1f), 1f))
    val b = Color.HSVToColor(floatArrayOf((hsv[0] + 330f) % 360f, 0.8f, 1f)) // toward cyan for blue
    val c = Color.HSVToColor(floatArrayOf((hsv[0] + 40f) % 360f, 0.55f, 1f)) // a touch of violet for blue
    return floatArrayOf(
      Color.red(a) / 255f, Color.green(a) / 255f, Color.blue(a) / 255f,
      Color.red(b) / 255f, Color.green(b) / 255f, Color.blue(b) / 255f,
      Color.red(c) / 255f, Color.green(c) / 255f, Color.blue(c) / 255f,
    )
  }

  private const val NOISE = """
    float hash(float2 p) { return fract(sin(dot(p, float2(127.1, 311.7))) * 43758.5453); }
    float noise(float2 p) {
      float2 i = floor(p); float2 f = fract(p);
      float2 u = f * f * (3.0 - 2.0 * f);
      return mix(mix(hash(i), hash(i + float2(1, 0)), u.x), mix(hash(i + float2(0, 1)), hash(i + float2(1, 1)), u.x), u.y);
    }
    float fbm(float2 p) {
      float v = 0.0; float a = 0.5;
      for (int i = 0; i < 4; i++) { v += a * noise(p); p = p * 2.03 + float2(1.7, 9.2); a *= 0.5; }
      return v;
    }
  """

  /** The glow from the bezels: strongest at the bottom edge, flowing like liquid, rising in with `rise`. */
  val GLOW = """
    uniform float2 res;
    uniform float t;
    uniform float rise;
    uniform float energy;
    uniform float corner;
    uniform float3 c1;
    uniform float3 c2;
    uniform float3 c3;
    $NOISE
    half4 main(float2 fc) {
      float2 h = res * 0.5;
      float2 p = fc - h;
      float2 q = abs(p) - (h - corner);
      float d = -(length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - corner); // distance in from the edge
      float fromBottom = (res.y - fc.y) / res.y;
      if (d > 320.0 && fromBottom > 0.45) return half4(0);
      float2 uv = fc / res.y;
      float n = fbm(uv * 3.0 + float2(0.0, -t * 0.18));
      float w = fbm(uv * 5.0 + float2(t * 0.11, -t * 0.27) + n * 1.7); // liquid: noise warped by noise
      float thick = (22.0 + 70.0 * energy) * (0.55 + 0.9 * w);
      float edge = exp(-max(d, 0.0) / thick);
      // It rises from the bottom bezel: the top of the glow climbs as `rise` goes to 1.
      float reach = rise * 1.25;
      float riseMask = smoothstep(reach, reach - 0.55, fromBottom);
      float bloom = smoothstep(0.38, 0.0, fromBottom + (w - 0.5) * 0.12) * (0.5 + 0.6 * energy) * rise;
      float g = clamp(edge * riseMask * (0.8 + 0.4 * energy) + bloom * 0.75, 0.0, 1.0);
      float a = fract(atan(p.y, p.x) / 6.2831 + t * 0.04 + n * 0.35);
      float3 col = mix(c1, c2, smoothstep(0.0, 0.5, a));
      col = mix(col, c3, smoothstep(0.5, 1.0, a) * 0.8);
      col = mix(col, float3(1.0), pow(g, 3.0) * 0.35); // hot core near the edge
      return half4(half3(col * g), half(g));
    }
  """

  /**
   * Dots that morph. shape 0: a band (the sheet), shape 1: a sphere (the app's orb).
   * listen/speak blend the states; level is the mic.
   */
  val DOTS = """
    uniform float2 res;
    uniform float t;
    uniform float level;
    uniform float listen;
    uniform float speak;
    uniform float rise;
    uniform float shape;
    uniform float3 c1;
    uniform float3 c2;
    uniform float3 c3;
    $NOISE
    half4 main(float2 fc) {
      float s0 = min(res.x, res.y);
      float2 uv = fc / res;
      // Liquid distortion: the whole field is pulled through moving noise.
      float flow = 0.35 + level * 1.4 + speak * 0.6;
      float2 warp = float2(fbm(fc / s0 * 2.2 + float2(t * 0.35, 0.0)), fbm(fc / s0 * 2.2 + float2(-t * 0.3, 5.2))) - 0.5;
      float2 p = fc + warp * 26.0 * flow;
      float sp = shape > 0.5 ? 9.0 : 8.0;
      float2 cell = floor(p / sp);
      float2 f = fract(p / sp) - 0.5;
      float2 cuv = (cell + 0.5) * sp / res;
      float2 cc = (cuv - 0.5) * float2(res.x / s0, res.y / s0);
      float r = length(cc);
      // States.
      float idle = 0.35 + 0.5 * fbm(cuv * 5.0 + float2(t * 0.15, t * 0.1));
      float yb = shape > 0.5 ? cc.y : (cuv.y - 0.55);
      float wv = 0.22 * sin(cuv.x * 10.0 - t * 5.0) * (0.25 + level * 1.8) + 0.06 * sin(cuv.x * 23.0 + t * 7.0) * level;
      float wave = exp(-abs(yb - wv) * (shape > 0.5 ? 9.0 : 11.0));
      float ringR = (shape > 0.5 ? 0.30 : 0.16) + 0.035 * sin(t * 7.0) + 0.05 * level;
      float ring = exp(-pow((r - ringR) * 11.0, 2.0)) + 0.5 * exp(-pow((r - ringR * 0.55 - 0.02 * sin(t * 9.0)) * 14.0, 2.0));
      float s = mix(idle, mix(wave, ring, speak), clamp(listen + speak, 0.0, 1.0));
      // Shape mask: a sphere with a liquid rim, or a band that fades upward.
      float mask;
      if (shape > 0.5) {
        float rim = 0.42 + 0.03 * sin(atan(cc.y, cc.x) * 5.0 + t * 2.0) * (0.4 + level + speak);
        mask = smoothstep(rim, rim - 0.06, r);
        s = max(s, 0.35 * smoothstep(rim, 0.0, r)); // the sphere has body even when idle
      } else {
        mask = smoothstep(0.0, 0.6, uv.y) * (0.55 + 0.45 * smoothstep(1.0, 0.7, uv.y));
      }
      float rad = 0.1 + 0.34 * s;
      float dotv = smoothstep(rad, rad - 0.12, length(f));
      float3 col = mix(c1, c2, clamp(cuv.x + 0.25 * sin(t * 0.7), 0.0, 1.0));
      col = mix(col, c3, clamp(s - 0.4, 0.0, 1.0));
      float a = dotv * (0.4 + 0.6 * s) * mask * rise;
      return half4(half3(col * a), half(a));
    }
  """
}

/** Drives a view at the display's frame rate while it is attached and `running`. */
abstract class AuraView(context: Context) : View(context), Choreographer.FrameCallback {
  private val start = System.nanoTime()
  protected val seconds: Float get() = (System.nanoTime() - start) / 1e9f
  var running = true
    set(v) { field = v; if (v) Choreographer.getInstance().postFrameCallback(this) }
  var palette = Aura.palette(Color.rgb(58, 123, 213))
  var level = 0f
  var listen = 0f
  var speak = 0f
  var rise = 0f

  // Smooth what the voice changes, so nothing jumps.
  protected var sLevel = 0f
  protected var sListen = 0f
  protected var sSpeak = 0f

  init {
    setLayerType(LAYER_TYPE_HARDWARE, null)
  }

  override fun doFrame(frameTimeNanos: Long) {
    if (!isAttachedToWindow || !running) return
    sLevel += (level - sLevel) * 0.25f
    sListen += (listen - sListen) * 0.12f
    sSpeak += (speak - sSpeak) * 0.12f
    invalidate()
    Choreographer.getInstance().postFrameCallback(this)
  }

  override fun onAttachedToWindow() {
    super.onAttachedToWindow()
    if (running) Choreographer.getInstance().postFrameCallback(this)
  }

  override fun onDetachedFromWindow() {
    Choreographer.getInstance().removeFrameCallback(this)
    super.onDetachedFromWindow()
  }
}

class GlowView(context: Context) : AuraView(context) {
  var energy = 0.3f
  private var sEnergy = 0.3f
  private val paint = Paint()
  private val shader: Any? = if (Build.VERSION.SDK_INT >= 33) RuntimeShader(Aura.GLOW) else null
  private val corner = 44f * context.resources.displayMetrics.density

  override fun onDraw(canvas: Canvas) {
    sEnergy += (energy.coerceAtLeast(sLevel) - sEnergy) * 0.15f
    if (Build.VERSION.SDK_INT >= 33) draw33(canvas) else fallback(canvas)
  }

  @RequiresApi(33)
  private fun draw33(canvas: Canvas) {
    val s = shader as RuntimeShader
    s.setFloatUniform("res", width.toFloat(), height.toFloat())
    s.setFloatUniform("t", seconds)
    s.setFloatUniform("rise", rise)
    s.setFloatUniform("energy", sEnergy)
    s.setFloatUniform("corner", corner)
    s.setFloatUniform("c1", palette[0], palette[1], palette[2])
    s.setFloatUniform("c2", palette[3], palette[4], palette[5])
    s.setFloatUniform("c3", palette[6], palette[7], palette[8])
    paint.shader = s
    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
  }

  private fun fallback(canvas: Canvas) {
    paint.shader = android.graphics.LinearGradient(
      0f, height.toFloat(), 0f, height * (1f - 0.3f * rise),
      Color.argb((200 * rise).toInt(), (palette[0] * 255).toInt(), (palette[1] * 255).toInt(), (palette[2] * 255).toInt()),
      Color.TRANSPARENT, android.graphics.Shader.TileMode.CLAMP,
    )
    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
  }
}

class DotsView(context: Context, private val sphere: Boolean) : AuraView(context) {
  private val paint = Paint()
  private val shader: Any? = if (Build.VERSION.SDK_INT >= 33) RuntimeShader(Aura.DOTS) else null

  override fun onDraw(canvas: Canvas) {
    if (Build.VERSION.SDK_INT >= 33) draw33(canvas) else fallback(canvas)
  }

  @RequiresApi(33)
  private fun draw33(canvas: Canvas) {
    val s = shader as RuntimeShader
    s.setFloatUniform("res", width.toFloat(), height.toFloat())
    s.setFloatUniform("t", seconds)
    s.setFloatUniform("level", sLevel)
    s.setFloatUniform("listen", sListen)
    s.setFloatUniform("speak", sSpeak)
    s.setFloatUniform("rise", rise)
    s.setFloatUniform("shape", if (sphere) 1f else 0f)
    s.setFloatUniform("c1", palette[0], palette[1], palette[2])
    s.setFloatUniform("c2", palette[3], palette[4], palette[5])
    s.setFloatUniform("c3", palette[6], palette[7], palette[8])
    paint.shader = s
    canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
  }

  private fun fallback(canvas: Canvas) {
    paint.color = Color.rgb((palette[0] * 255).toInt(), (palette[1] * 255).toInt(), (palette[2] * 255).toInt())
    paint.alpha = (255 * rise).toInt()
    val r = minOf(width, height) * (0.3f + 0.1f * sLevel + 0.05f * sSpeak)
    canvas.drawCircle(width / 2f, height / 2f, r, paint)
  }
}
