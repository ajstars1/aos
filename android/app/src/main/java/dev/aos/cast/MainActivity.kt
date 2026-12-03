package dev.aos.cast

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private val Bg = Color(0xFF0E0F12)
private val Fg = Color(0xFFE9E7E2)
private val Dim = Color(0xFF8B8F98)
private val Line = Color(0xFF2A2D33)
private val Neutral = Color(0xFF8A8A8A)

class MainActivity : ComponentActivity() {
  private val vm: CastViewModel by viewModels()

  private var afterMic: (() -> Unit)? = null
  private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
    if (granted) afterMic?.invoke()
    afterMic = null
  }
  private val askNotify = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

  private fun withMic(then: () -> Unit) {
    if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) then()
    else {
      afterMic = then
      askMic.launch(Manifest.permission.RECORD_AUDIO)
    }
  }

  private fun toggleAlways(on: Boolean) {
    if (!on) {
      vm.setAlwaysOn(false)
      return
    }
    if (Build.VERSION.SDK_INT >= 33 &&
      checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) askNotify.launch(Manifest.permission.POST_NOTIFICATIONS)
    withMic { vm.setAlwaysOn(true) }
  }

  private fun openOverlaySettings() {
    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    handleSetupLink(intent)
    setContent {
      MaterialTheme(colorScheme = darkColorScheme(background = Bg, surface = Bg, onSurface = Fg)) {
        Screen(
          vm,
          onOrb = ::orb,
          onAlways = ::toggleAlways,
          canOverlay = { Settings.canDrawOverlays(this) },
          onOverlay = ::openOverlaySettings,
        )
      }
    }
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    handleSetupLink(intent)
  }

  /** aoscast://setup?url=http://<pc-address>:8787&token=...[&listen=1] */
  private fun handleSetupLink(intent: Intent?) {
    val data = intent?.data ?: return
    if (data.scheme != "aoscast" || data.host != "setup") return
    val url = data.getQueryParameter("url").orEmpty()
    val token = data.getQueryParameter("token").orEmpty()
    if (url.startsWith("http://") || url.startsWith("https://")) vm.save(url, token)
    if (data.getQueryParameter("listen") == "1") toggleAlways(true)
    // Debug builds only: aoscast://setup?ask=... types a question into a Live session (tests without a voice).
    data.getQueryParameter("ask")?.takeIf { BuildConfig.DEBUG && it.isNotBlank() }?.let { WakeService.ask(this, it) }
  }

  private fun orb() {
    if (Hub.phase == Phase.Idle) withMic { vm.tapOrb() } else vm.tapOrb()
  }
}

@Composable
private fun Screen(
  vm: CastViewModel,
  onOrb: () -> Unit,
  onAlways: (Boolean) -> Unit,
  canOverlay: () -> Boolean,
  onOverlay: () -> Unit,
) {
  Box(Modifier.fillMaxSize().background(Bg).safeDrawingPadding().imePadding()) {
    if (Hub.phase == Phase.Setup) Setup(vm) else Talk(vm, onOrb, onAlways, canOverlay, onOverlay)
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun Talk(
  vm: CastViewModel,
  onOrb: () -> Unit,
  onAlways: (Boolean) -> Unit,
  canOverlay: () -> Boolean,
  onOverlay: () -> Unit,
) {
  val accent by animateColorAsState(Hub.agent?.let { Color(it.color) } ?: Neutral, tween(450), label = "accent")
  Column(Modifier.fillMaxSize().padding(horizontal = 22.dp, vertical = 16.dp)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Text(
        "AOS · ${Hub.cast?.flavor?.uppercase() ?: "CAST"}",
        color = Dim, fontSize = 13.sp, letterSpacing = 1.4.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.weight(1f),
      )
      TextButton(onClick = vm::openSetup) { Text("Settings", color = Dim, fontSize = 12.sp) }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Hub.cast?.agents?.forEach { a -> AgentChip(a, on = Hub.agent?.id == a.id) }
    }
    Spacer(Modifier.height(10.dp))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Column(Modifier.weight(1f)) {
        Text("Always listen for \"Friday\"", color = Fg, fontSize = 14.sp)
        Text(
          if (Hub.alwaysOn) "On: works from the home screen and with the screen off" else "Off: tap the orb to talk",
          color = Dim, fontSize = 11.sp,
        )
      }
      Switch(
        checked = Hub.alwaysOn,
        onCheckedChange = onAlways,
        colors = SwitchDefaults.colors(checkedTrackColor = Color(0xFF3A7BD5)),
      )
    }
    if (Hub.alwaysOn && !canOverlay()) {
      Text(
        "Allow \"Display over other apps\" so Friday can open this screen when you call her from the home screen",
        color = Color(0xFFE0A03A), fontSize = 12.sp,
        modifier = Modifier.clickable(onClick = onOverlay).padding(vertical = 6.dp),
      )
    }

    Column(
      Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()),
      horizontalAlignment = Alignment.CenterHorizontally,
    ) {
      Spacer(Modifier.height(28.dp))
      Orb(Hub.phase, accent, Hub.level, onOrb)
      Spacer(Modifier.height(16.dp))
      Text(Hub.status, color = Dim, fontSize = 14.sp, textAlign = TextAlign.Center)
      Spacer(Modifier.height(8.dp))
      if (Hub.heard.isNotBlank()) {
        Text("“${Hub.heard}”", color = Fg.copy(alpha = 0.8f), fontSize = 18.sp, textAlign = TextAlign.Center)
      }
      Spacer(Modifier.height(22.dp))
      Hub.agent?.let { a ->
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
          Box(Modifier.size(10.dp).clip(CircleShape).background(Color(a.color)))
          Spacer(Modifier.width(10.dp))
          Text(a.name, color = Fg, fontSize = 21.sp, fontWeight = FontWeight.Bold)
          Spacer(Modifier.width(10.dp))
          Text(
            Hub.tierLine, color = Dim, fontSize = 12.sp,
            modifier = Modifier.border(1.dp, Line, RoundedCornerShape(6.dp)).padding(horizontal = 8.dp, vertical = 2.dp),
          )
        }
        Spacer(Modifier.height(10.dp))
      }
      if (Hub.reply.isNotBlank()) {
        Text(Hub.reply, color = Fg, fontSize = 19.sp, lineHeight = 28.sp, modifier = Modifier.fillMaxWidth())
        Spacer(Modifier.height(10.dp))
      }
      if (Hub.reasons.isNotBlank()) {
        Text(Hub.reasons, color = Dim, fontSize = 12.sp, modifier = Modifier.fillMaxWidth())
      }
    }

    TypeBox(enabled = Hub.phase == Phase.Idle || Hub.phase == Phase.Speaking, onSend = vm::send)
    Spacer(Modifier.height(6.dp))
    Text(
      Hub.footer + if (vm.onDeviceSpeech) " · speech on this phone" else "",
      color = Dim, fontSize = 11.sp,
    )
  }
}

@Composable
private fun AgentChip(a: Agent, on: Boolean) {
  val c = Color(a.color)
  val bg by animateColorAsState(if (on) c.copy(alpha = 0.18f) else Color.Transparent, label = "chip")
  Row(
    Modifier.clip(RoundedCornerShape(50)).background(bg)
      .border(BorderStroke(1.dp, if (on) c else Line), RoundedCornerShape(50))
      .padding(horizontal = 11.dp, vertical = 5.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(8.dp).clip(CircleShape).background(c))
    Spacer(Modifier.width(6.dp))
    Text(a.name, color = if (on) Fg else Dim, fontSize = 13.sp)
  }
}

/** The orb reacts: pulses rings while listening (and to your voice level), breathes while thinking, bounces while speaking. */
@Composable
private fun Orb(phase: Phase, color: Color, level: Float, onTap: () -> Unit) {
  val t = rememberInfiniteTransition(label = "orb")
  val ring by t.animateFloat(0f, 1f, infiniteRepeatable(tween(1100, easing = LinearEasing)), label = "ring")
  val breathe by t.animateFloat(1f, 0.9f, infiniteRepeatable(tween(700, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "breathe")
  val talk by t.animateFloat(1f, 1.06f, infiniteRepeatable(tween(320, easing = FastOutSlowInEasing), RepeatMode.Reverse), label = "talk")
  val voice by animateFloatAsState(level, tween(90), label = "level")
  val scale = when (phase) {
    Phase.Listening -> 1f + voice * 0.12f
    Phase.Thinking -> breathe
    Phase.Speaking -> talk
    else -> 1f
  }
  Box(Modifier.size(230.dp), contentAlignment = Alignment.Center) {
    if (phase == Phase.Listening) {
      Canvas(Modifier.fillMaxSize()) {
        val base = size.minDimension / 2 * 0.66f
        for (k in 0..1) {
          val p = (ring + k * 0.5f) % 1f
          drawCircle(color.copy(alpha = (1f - p) * 0.55f), radius = base + p * base * 0.5f, style = Stroke(width = 3.dp.toPx()))
        }
      }
    }
    Box(
      Modifier.size(150.dp).scale(scale).clip(CircleShape)
        .background(
          Brush.radialGradient(
            listOf(lerp(color, Color.White, 0.35f), color, lerp(color, Color.Black, 0.45f)),
            center = Offset(150f, 120f),
          ),
        )
        .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onTap),
    )
  }
}

private fun lerp(a: Color, b: Color, f: Float) = Color(
  red = a.red + (b.red - a.red) * f,
  green = a.green + (b.green - a.green) * f,
  blue = a.blue + (b.blue - a.blue) * f,
  alpha = 1f,
)

@Composable
private fun TypeBox(enabled: Boolean, onSend: (String) -> Unit) {
  var text by rememberSaveable { mutableStateOf("") }
  val send = {
    if (text.isNotBlank()) {
      onSend(text)
      text = ""
    }
  }
  OutlinedTextField(
    value = text,
    onValueChange = { if (it.length <= 1000) text = it },
    enabled = enabled,
    placeholder = { Text("Or type here", color = Dim) },
    singleLine = true,
    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
    keyboardActions = KeyboardActions(onSend = { send() }),
    colors = fieldColors(),
    shape = RoundedCornerShape(12.dp),
    modifier = Modifier.fillMaxWidth(),
  )
}

@Composable
private fun fieldColors() = OutlinedTextFieldDefaults.colors(
  focusedTextColor = Fg, unfocusedTextColor = Fg, focusedBorderColor = Dim, unfocusedBorderColor = Line,
  cursorColor = Fg, focusedContainerColor = Color(0xFF16181C), unfocusedContainerColor = Color(0xFF16181C),
)

@Composable
private fun Setup(vm: CastViewModel) {
  var url by rememberSaveable { mutableStateOf(Hub.url.ifBlank { "http://" }) }
  var token by rememberSaveable { mutableStateOf(Hub.token) }
  Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
    Text("Connect to your aos bridge", color = Fg, fontSize = 22.sp, fontWeight = FontWeight.Bold)
    Text(
      "Run  bun voice/server.ts  on your PC with AOS_VOICE_HOST set to its LAN or Tailscale address. " +
        "Its terminal shows where the token is.",
      color = Dim, fontSize = 14.sp,
    )
    OutlinedTextField(url, { url = it.trim() }, label = { Text("Bridge address") }, singleLine = true, colors = fieldColors(), modifier = Modifier.fillMaxWidth())
    OutlinedTextField(
      token, { token = it.trim() }, label = { Text("Token") }, singleLine = true,
      visualTransformation = PasswordVisualTransformation(), colors = fieldColors(), modifier = Modifier.fillMaxWidth(),
    )
    Text(Hub.status.takeIf { it != "Tap to talk" }.orEmpty(), color = Dim, fontSize = 13.sp)
    Box(
      Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFF3A7BD5))
        .clickable { vm.save(url, token) }.padding(vertical = 14.dp),
      contentAlignment = Alignment.Center,
    ) { Text("Save", color = Color.White, fontWeight = FontWeight.SemiBold) }
  }
}
