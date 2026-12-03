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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.animation.core.Animatable
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.viewinterop.AndroidView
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
  override fun onResume() { super.onResume(); Hub.foreground = true }
  override fun onPause() { Hub.foreground = false; super.onPause() }

  private val vm: CastViewModel by viewModels()

  private var afterMic: (() -> Unit)? = null
  private val askMic = registerForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
    if (granted) afterMic?.invoke()
    afterMic = null
  }
  private val askNotify = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }
  private val askPhone = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { }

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
    val phone = arrayOf(Manifest.permission.READ_CONTACTS, Manifest.permission.CALL_PHONE)
      .filter { checkSelfPermission(it) != PackageManager.PERMISSION_GRANTED }
    if (phone.isNotEmpty()) askPhone.launch(phone.toTypedArray())
    withMic { vm.setAlwaysOn(true) }
  }

  private fun openOverlaySettings() {
    startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    handleSetupLink(intent)
    Hub.voiceKnown = getSharedPreferences("voiceprint", MODE_PRIVATE).contains("mean")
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
    data.getQueryParameter("ask")?.takeIf { BuildConfig.DEBUG && it.isNotBlank() }?.let {
      WakeService.ask(this, it)
      moveTaskToBack(true) // a test call should look like a real one: from wherever the phone was
    }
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
  val theme = Hub.agent?.color ?: Hub.cast?.agents?.firstOrNull()?.color ?: 0xff3a7bd5
  val glowColor by animateColorAsState(Color(theme), tween(600), label = "glow")
  Box(Modifier.fillMaxSize().background(Bg)) {
    EdgeGlow(glowColor, Hub.phase, Hub.level)
    Box(Modifier.fillMaxSize().safeDrawingPadding().imePadding()) {
      if (Hub.phase == Phase.Setup) Setup(vm) else if (BoardState.open) Board() else Talk(vm, onOrb, onAlways, canOverlay, onOverlay)
    }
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
  val accent by animateColorAsState(Color(Hub.agent?.color ?: Hub.cast?.agents?.firstOrNull()?.color ?: 0xff3a7bd5), tween(450), label = "accent")
  Column(Modifier.fillMaxSize().padding(horizontal = 22.dp, vertical = 16.dp)) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Text(
        "AOS · ${Hub.cast?.flavor?.uppercase() ?: "CAST"}",
        color = Dim, fontSize = 13.sp, letterSpacing = 1.4.sp, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.weight(1f),
      )
      TextButton(onClick = { BoardState.open = true }) { Text("Board", color = Dim, fontSize = 12.sp) }
      TextButton(onClick = vm::openSetup) { Text("Settings", color = Dim, fontSize = 12.sp) }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
      Hub.cast?.agents?.forEach { a -> AgentChip(a, on = (Hub.picked ?: Hub.agent?.id) == a.id) { Hub.picked = a.id; Hub.agent = a } }
    }
    Spacer(Modifier.height(10.dp))
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Column(Modifier.weight(1f)) {
        Text("Always listen: " + (Hub.cast?.agents?.filter { it.id in setOf("operator", "heart", "keeper") }?.joinToString(", ") { it.name } ?: "Friday"), color = Fg, fontSize = 14.sp)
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
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
      Column(Modifier.weight(1f)) {
        Text("Designed voices", color = Fg, fontSize = 14.sp)
        Text(
          if (Hub.designedVoice) "On: Friday, Stareha and Igres use your designed voices (a second or two slower)" else "Off: stock live voices, fastest",
          color = Dim, fontSize = 11.sp,
        )
      }
      Switch(
        checked = Hub.designedVoice,
        onCheckedChange = { Hub.setDesigned(it) },
        colors = SwitchDefaults.colors(checkedTrackColor = Color(0xFF3A7BD5)),
      )
    }
    if (Hub.alwaysOn && !canOverlay()) {
      Text(
        "Allow \"Display over other apps\" so Friday can rise from the edges of any screen when you call him",
        color = Color(0xFFE0A03A), fontSize = 12.sp,
        modifier = Modifier.clickable(onClick = onOverlay).padding(vertical = 6.dp),
      )
    }
    val ctx = androidx.compose.ui.platform.LocalContext.current
    Text(
      if (Hub.voiceKnown) "Wakes only for your voice · teach again" else "Any voice wakes Friday · teach it your voice",
      color = if (Hub.voiceKnown) Dim else Color(0xFFE0A03A), fontSize = 12.sp,
      modifier = Modifier.clickable { WakeService.enrol(ctx) }.padding(vertical = 6.dp),
    )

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
private fun AgentChip(a: Agent, on: Boolean, onPick: () -> Unit) {
  val c = Color(a.color)
  val bg by animateColorAsState(if (on) c.copy(alpha = 0.18f) else Color.Transparent, label = "chip")
  Row(
    Modifier.clip(RoundedCornerShape(50)).background(bg)
      .border(BorderStroke(1.dp, if (on) c else Line), RoundedCornerShape(50))
      .clickable(onClick = onPick)
      .padding(horizontal = 11.dp, vertical = 5.dp),
    verticalAlignment = Alignment.CenterVertically,
  ) {
    Box(Modifier.size(8.dp).clip(CircleShape).background(c))
    Spacer(Modifier.width(6.dp))
    Text(a.name, color = if (on) Fg else Dim, fontSize = 13.sp)
  }
}

/** The orb: a sphere of dots that morphs with the conversation (drift, a wave with your voice, a ring while speaking). */
@Composable
private fun Orb(phase: Phase, color: Color, level: Float, onTap: () -> Unit) {
  val argb = color.toArgb()
  AndroidView(
    factory = { ctx -> DotsView(ctx, sphere = true).apply { rise = 1f } },
    update = { v ->
      v.palette = Aura.palette(argb)
      v.level = if (phase == Phase.Listening) level else 0f
      v.listen = if (phase == Phase.Listening || phase == Phase.Thinking) 1f else 0f
      v.speak = if (phase == Phase.Speaking) 1f else 0f
    },
    modifier = Modifier.size(280.dp).clip(CircleShape)
      .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null, onClick = onTap),
  )
}

/** The edge glow behind the app: rises in when the screen opens, brighter while talking. */
@Composable
private fun EdgeGlow(color: Color, phase: Phase, level: Float) {
  val rise = remember { Animatable(0f) }
  LaunchedEffect(Unit) { rise.animateTo(1f, tween(900, easing = FastOutSlowInEasing)) }
  val argb = color.toArgb()
  AndroidView(
    factory = { ctx -> GlowView(ctx) },
    update = { v ->
      v.palette = Aura.palette(argb)
      v.rise = rise.value * (if (phase == Phase.Idle || phase == Phase.Setup) 0.55f else 1f)
      v.energy = when (phase) { Phase.Speaking -> 0.75f; Phase.Listening -> 0.45f; Phase.Thinking -> 0.5f; else -> 0.2f }
      v.level = level
    },
    modifier = Modifier.fillMaxSize(),
  )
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
    OutlinedTextField(url, { url = it.trim() }, label = { Text("Bridge addresses (home, WARP, Tailscale)") }, singleLine = true, colors = fieldColors(), modifier = Modifier.fillMaxWidth())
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
