package com.bubbletranslate.app

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.launch

private val Accent = Color(0xFF4F6BED)
private val Bg = Color(0xFFF6F7FB)
private val Ink = Color(0xFF16181D)
private val Muted = Color(0xFF6B7280)
private val Line = Color(0xFFE6E8EF)
private val Good = Color(0xFF1FA463)

class MainActivity : ComponentActivity() {
    private var resumeTick by mutableIntStateOf(0)

    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        launchCapture()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        enableEdgeToEdge()
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Accent, onPrimary = Color.White, background = Bg, surface = Color.White,
                    onSurface = Ink, onBackground = Ink, outline = Line,
                )
            ) {
                Screen(tick = resumeTick, onStart = { start() })
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumeTick++
    }

    private fun start() {
        if (!Settings.canDrawOverlays(this)) {
            startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:$packageName")))
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        launchCapture()
    }

    private fun launchCapture() {
        startActivity(Intent(this, ProjectionRequestActivity::class.java))
    }
}

// ============================================================================ screen

@Composable
private fun Screen(tick: Int, onStart: () -> Unit) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val running by TranslatorService.running.collectAsState()
    val detected by Detected.lang.collectAsState()
    val active by TranslatorService.active.collectAsState()

    var src by remember { mutableStateOf(Prefs.sourceLang) }
    var tgt by remember { mutableStateOf(Prefs.targetLang) }
    var engine by remember { mutableStateOf(Prefs.engine) }
    var provider by remember { mutableStateOf(Prefs.aiProvider) }
    var vision by remember { mutableStateOf(Prefs.aiVision) }
    var style by remember { mutableStateOf(Prefs.bubbleStyle) }
    var scale by remember { mutableStateOf(Prefs.textScale) }
    var speed by remember { mutableStateOf(Prefs.speed) }
    var hideScroll by remember { mutableStateOf(Prefs.hideWhileScrolling) }
    var boostSmall by remember { mutableStateOf(Prefs.boostSmallText) }
    var skipStatus by remember { mutableStateOf(Prefs.skipStatusBar) }
    var useA11y by remember { mutableStateOf(Prefs.useA11yOverlay) }

    // Re-checked every time you come back to the app (tick changes in onResume).
    val overlayOk = remember(tick) { Settings.canDrawOverlays(ctx) }
    val a11yOn = remember(tick) { OverlayA11yService.instance != null }
    var readImages by remember { mutableStateOf(Prefs.aiReadImages) }
    var preview by remember { mutableStateOf(Prefs.instantPreview) }
    val visionOn = engine == Engine.AI && vision && provider == AiProvider.GEMINI
    // The AI can read any script from the picture; on-device OCR only reads some.
    val anyScript = engine == Engine.AI && (readImages || visionOn)

    Column(
        Modifier
            .fillMaxSize()
            .background(Bg)
            .verticalScroll(rememberScrollState())
            .statusBarsPadding()
            .navigationBarsPadding()
            .padding(horizontal = 18.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // ---------------------------------------------------------------- header
        Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.padding(top = 8.dp, bottom = 2.dp)) {
            Box(
                Modifier.size(40.dp).clip(RoundedCornerShape(12.dp)).background(Accent),
                contentAlignment = Alignment.Center,
            ) { Text("文A", color = Color.White, fontWeight = FontWeight.Bold, fontSize = 15.sp) }
            Spacer(Modifier.width(12.dp))
            Column {
                Text("Bubble Translate", fontSize = 22.sp, fontWeight = FontWeight.SemiBold, color = Ink)
                Text("Manga · Manhwa · Manhua", fontSize = 13.sp, color = Muted)
            }
        }

        // ---------------------------------------------------------------- status / start
        Card {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    Modifier.size(10.dp).clip(CircleShape)
                        .background(if (running && active) Good else if (running) Color(0xFFF2A93B) else Color(0xFFC4C8D2))
                )
                Spacer(Modifier.width(8.dp))
                Text(
                    when {
                        running && active -> "Translating your screen"
                        running -> "Paused"
                        else -> "Off"
                    },
                    fontWeight = FontWeight.Medium, color = Ink,
                )
            }
            Spacer(Modifier.height(12.dp))
            if (!running) {
                Button(
                    onClick = onStart,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    shape = RoundedCornerShape(14.dp),
                ) { Text(if (overlayOk) "Start translator" else "Allow overlay, then start", fontSize = 16.sp) }
            } else {
                Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                    Button(
                        onClick = { TranslatorService.instance?.toggleActive() },
                        modifier = Modifier.weight(1f).height(50.dp),
                        shape = RoundedCornerShape(14.dp),
                    ) { Text(if (active) "Pause" else "Resume") }
                    OutlinedButton(
                        onClick = { ctx.startService(Intent(ctx, TranslatorService::class.java).setAction(TranslatorService.ACTION_STOP)) },
                        modifier = Modifier.weight(1f).height(50.dp),
                        shape = RoundedCornerShape(14.dp),
                        border = BorderStroke(1.dp, Line),
                    ) { Text("Stop", color = Ink) }
                }
            }
            Spacer(Modifier.height(10.dp))
            Hint(
                "Open your reader app and tap the floating 文A bubble to pause/resume. " +
                    "Long-press it to come back here. You can also add the \"Translate screen\" Quick Settings tile."
            )
        }

        // ---------------------------------------------------------------- setup
        if (!overlayOk || !a11yOn) {
            Card(title = "Setup") {
                PermissionRow(
                    title = "Display over other apps",
                    desc = "Required to draw translations.",
                    done = overlayOk,
                ) {
                    ctx.startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION, Uri.parse("package:${ctx.packageName}")))
                }
                Divider()
                PermissionRow(
                    title = "Crisp overlay (recommended)",
                    desc = "Enable \"Bubble Translate overlay\" in Accessibility → Installed apps. Boxes become fully " +
                        "opaque while you can still scroll. If it's greyed out: App info → ⋮ → Allow restricted settings.",
                    done = a11yOn,
                ) { ctx.startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS)) }
            }
        }

        // ---------------------------------------------------------------- languages
        Card(title = "Languages") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                LangPicker("From", src, Languages.sources(anyScript), Modifier.weight(1f)) {
                    src = it; Prefs.sourceLang = it
                }
                TextButton(
                    onClick = {
                        if (src != "auto") {
                            val s = src; src = tgt; tgt = s
                            Prefs.sourceLang = src; Prefs.targetLang = tgt
                        }
                    },
                    enabled = src != "auto",
                ) { Text("⇄", fontSize = 20.sp) }
                LangPicker("To", tgt, Languages.targets, Modifier.weight(1f)) { tgt = it; Prefs.targetLang = it }
            }
            Spacer(Modifier.height(8.dp))
            Hint(
                when {
                    src != "auto" && Languages.byCode(src).script == Script.OTHER && !anyScript ->
                        "Your phone can't read this alphabet by itself. Switch the engine to AI so it reads the bubbles as pictures."
                    src == "auto" && detected != null -> "✓ Detected: ${Languages.nameOf(detected!!)}. Locked in for accurate translations."
                    src == "auto" -> "Auto-detect works out the language from the first few bubbles, then locks it in."
                    else -> if (anyScript) "Any language works: the AI reads each bubble as a picture."
                    else "For languages with accents or other alphabets, the AI engine reads text most accurately."
                }
            )
        }

        // ---------------------------------------------------------------- engine
        Card(title = "Translation engine") {
            Segmented(Engine.entries, engine, { it.label }) { engine = it; Prefs.engine = it }
            Spacer(Modifier.height(8.dp))
            Hint(
                when (engine) {
                    Engine.GOOGLE -> "Google Translate. Fast and free, no key needed. Accuracy depends on how well your phone " +
                        "reads the text, so accents (Vietnamese) and stylised fonts can come out wrong."
                    Engine.DEEPL -> "DeepL: very natural, human-sounding translations. Needs a free DeepL API key " +
                        "(500,000 characters a month)."
                    Engine.OFFLINE -> "On-device Google ML Kit. Works without internet and is the fastest. Quality is lower. " +
                        "Each language model (~30 MB) downloads the first time you use it."
                    Engine.AI -> "Best quality, any language. The AI reads each bubble itself, so OCR mistakes don't matter. " +
                        "Fastest with Gemini Flash-Lite (free key)."
                }
            )
            if (engine == Engine.DEEPL) {
                Spacer(Modifier.height(12.dp))
                DeepLFields()
            }
            if (engine == Engine.AI) {
                Spacer(Modifier.height(14.dp))
                Segmented(AiProvider.entries, provider, { it.label }) { provider = it; Prefs.aiProvider = it }
                Spacer(Modifier.height(10.dp))
                key(provider) { AiFields(provider) }
                Divider()
                ToggleRow(
                    "Read bubbles as pictures",
                    "Sends a small picture of each bubble to the AI so it reads the text itself. Fixes lost accents " +
                        "and works for any language and alphabet. Recommended.",
                    readImages,
                ) { readImages = it; Prefs.aiReadImages = it }
                Divider()
                ToggleRow(
                    "Instant preview",
                    "Shows Google's translation immediately, then swaps in the AI's better one a moment later.",
                    preview,
                ) { preview = it; Prefs.instantPreview = it }
                if (provider == AiProvider.GEMINI) {
                    Divider()
                    ToggleRow(
                        "Full-screen vision mode",
                        "Gemini finds and reads all text in the whole screenshot. Only needed if bubbles are being missed. " +
                            "Slowest option (1–3 s per screen).",
                        vision,
                    ) { vision = it; Prefs.aiVision = it }
                }
            }
        }

        // ---------------------------------------------------------------- appearance
        Card(title = "Appearance") {
            Label("Bubble style")
            Segmented(BubbleStyle.entries, style, { it.label }) { style = it; Prefs.bubbleStyle = it }
            Spacer(Modifier.height(14.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Label("Text size", Modifier.weight(1f))
                Text("${(scale * 100).toInt()}%", color = Muted, fontSize = 13.sp)
            }
            Slider(
                value = scale, onValueChange = { scale = it }, onValueChangeFinished = { Prefs.textScale = scale },
                valueRange = 0.7f..1.5f, steps = 7,
                colors = SliderDefaults.colors(inactiveTrackColor = Line),
            )
            Divider()
            ToggleRow(
                "Use crisp overlay when available",
                if (a11yOn) "Accessibility overlay is on." else "Turn on the accessibility overlay in Setup above.",
                useA11y,
            ) { useA11y = it; Prefs.useA11yOverlay = it }
        }

        // ---------------------------------------------------------------- behaviour
        Card(title = "Speed & scrolling") {
            Segmented(Speed.entries, speed, { it.label }) { speed = it; Prefs.speed = it }
            Spacer(Modifier.height(8.dp))
            Hint(
                when (speed) {
                    Speed.INSTANT -> "Re-scans continuously, even mid-scroll. Best for fast webtoon scrolling."
                    Speed.BALANCED -> "Scans a little less often. Saves battery."
                    Speed.CALM -> "Waits until you stop scrolling. Uses the least battery and API quota."
                }
            )
            Divider()
            ToggleRow(
                "Hide while scrolling fast",
                "Translations normally follow the page as you scroll. Turn this on to hide them until you stop.",
                hideScroll,
            ) { hideScroll = it; Prefs.hideWhileScrolling = it }
            Divider()
            ToggleRow(
                "Find small text",
                "When the page stops moving, reads it again zoomed in to catch small bubbles. Great for page-style " +
                    "manga shrunk to fit the screen. Takes about a second on still pages.",
                boostSmall,
            ) { boostSmall = it; Prefs.boostSmallText = it }
            Divider()
            ToggleRow("Ignore status bar", "Don't translate the clock/notification area.", skipStatus) {
                skipStatus = it; Prefs.skipStatusBar = it
            }
        }

        Card(title = "Tips") {
            Hint(
                "• When Android asks what to share, pick \"Entire screen\" or choose your reader app.\n" +
                    "• Scroll as fast as you like. Translations move with the page and new bubbles get translated as they appear.\n" +
                    "• Translations are cached, so scrolling back up is instant.\n" +
                    "• Text cut off at the very top or bottom edge waits until it's fully on screen."
            )
        }
        Spacer(Modifier.height(12.dp))
    }
}

// ============================================================================ AI fields

@Composable
private fun AiFields(p: AiProvider) {
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    var key by remember { mutableStateOf(Prefs.apiKey(p)) }
    var model by remember { mutableStateOf(Prefs.model(p)) }
    var url by remember { mutableStateOf(Prefs.customUrl) }
    var show by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }

    Field(
        value = key, label = if (p == AiProvider.CUSTOM) "API key (optional)" else "${p.label} API key",
        onChange = { key = it; Prefs.setApiKey(p, it) },
        secret = !show,
        trailing = { TextButton(onClick = { show = !show }) { Text(if (show) "Hide" else "Show", fontSize = 13.sp) } },
    )
    Spacer(Modifier.height(8.dp))
    Field(value = model, label = "Model", onChange = { model = it; Prefs.setModel(p, it) })
    if (p == AiProvider.CUSTOM) {
        Spacer(Modifier.height(8.dp))
        Field(value = url, label = "Base URL (OpenAI-compatible)", onChange = { url = it; Prefs.customUrl = it }, keyboard = KeyboardType.Uri)
    }
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        val link = when (p) {
            AiProvider.GEMINI -> "Get a free key" to "https://aistudio.google.com/apikey"
            AiProvider.OPENAI -> "Get a key" to "https://platform.openai.com/api-keys"
            AiProvider.CLAUDE -> "Get a key" to "https://console.anthropic.com/settings/keys"
            AiProvider.CUSTOM -> "OpenRouter keys" to "https://openrouter.ai/keys"
        }
        TextButton(onClick = { runCatching { uri.openUri(link.second) } }) { Text(link.first) }
        Spacer(Modifier.weight(1f))
        OutlinedButton(
            onClick = {
                testing = true; result = null
                scope.launch {
                    result = runCatching { "✓ " + AiTranslator().test(Prefs.targetLang) }
                        .getOrElse { "✗ " + (it.message ?: "Failed") }
                    testing = false
                }
            },
            enabled = !testing,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, Line),
        ) { Text(if (testing) "Testing…" else "Test key", color = Ink) }
    }
    result?.let {
        Text(it, fontSize = 13.sp, color = if (it.startsWith("✓")) Good else Color(0xFFD14343))
    }
}

@Composable
private fun DeepLFields() {
    val scope = rememberCoroutineScope()
    val uri = LocalUriHandler.current
    var key by remember { mutableStateOf(Prefs.deeplKey) }
    var show by remember { mutableStateOf(false) }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<String?>(null) }
    Field(
        value = key, label = "DeepL API key",
        onChange = { key = it; Prefs.deeplKey = it },
        secret = !show,
        trailing = { TextButton(onClick = { show = !show }) { Text(if (show) "Hide" else "Show", fontSize = 13.sp) } },
    )
    Spacer(Modifier.height(8.dp))
    Row(verticalAlignment = Alignment.CenterVertically) {
        TextButton(onClick = { runCatching { uri.openUri("https://www.deepl.com/pro-api") } }) { Text("Get a free key") }
        Spacer(Modifier.weight(1f))
        OutlinedButton(
            onClick = {
                testing = true; result = null
                scope.launch {
                    result = runCatching { "✓ " + DeepLTranslator().test(Prefs.targetLang) }
                        .getOrElse { "✗ " + (it.message ?: "Failed") }
                    testing = false
                }
            },
            enabled = !testing,
            shape = RoundedCornerShape(12.dp),
            border = BorderStroke(1.dp, Line),
        ) { Text(if (testing) "Testing…" else "Test key", color = Ink) }
    }
    result?.let { Text(it, fontSize = 13.sp, color = if (it.startsWith("✓")) Good else Color(0xFFD14343)) }
}

// ============================================================================ building blocks

@Composable
private fun Card(title: String? = null, content: @Composable () -> Unit) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = Color.White,
        border = BorderStroke(1.dp, Line),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(16.dp)) {
            if (title != null) {
                Text(title, fontWeight = FontWeight.SemiBold, fontSize = 15.sp, color = Ink)
                Spacer(Modifier.height(12.dp))
            }
            content()
        }
    }
}

@Composable
private fun Hint(text: String) = Text(text, fontSize = 13.sp, color = Muted, lineHeight = 18.sp)

@Composable
private fun Label(text: String, modifier: Modifier = Modifier) =
    Text(text, fontSize = 13.sp, fontWeight = FontWeight.Medium, color = Ink, modifier = modifier.padding(bottom = 6.dp))

@Composable
private fun Divider() = Box(Modifier.padding(vertical = 12.dp).fillMaxWidth().height(1.dp).background(Line))

@Composable
private fun <T> Segmented(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(Color(0xFFF0F2F7)).padding(3.dp),
        horizontalArrangement = Arrangement.spacedBy(3.dp),
    ) {
        options.forEach { o ->
            val sel = o == selected
            Box(
                Modifier.weight(1f).clip(RoundedCornerShape(10.dp))
                    .background(if (sel) Color.White else Color.Transparent)
                    .clickable { onSelect(o) }
                    .padding(vertical = 9.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    label(o), fontSize = if (options.size > 4) 12.sp else 13.sp, textAlign = TextAlign.Center, maxLines = 1,
                    fontWeight = if (sel) FontWeight.SemiBold else FontWeight.Normal,
                    color = if (sel) Accent else Muted,
                )
            }
        }
    }
}

@Composable
private fun LangPicker(label: String, code: String, options: List<Lang>, modifier: Modifier, onPick: (String) -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(modifier) {
        Column(
            Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(Color(0xFFF0F2F7))
                .clickable { open = true }.padding(horizontal = 14.dp, vertical = 10.dp)
        ) {
            Text(label, fontSize = 11.sp, color = Muted)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    Languages.byCode(code).name, fontSize = 15.sp, fontWeight = FontWeight.Medium, color = Ink,
                    maxLines = 1, modifier = Modifier.weight(1f),
                )
                Text("▾", color = Muted)
            }
        }
        DropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            options.forEach { l ->
                DropdownMenuItem(
                    text = { Text(l.name, fontWeight = if (l.code == code) FontWeight.SemiBold else FontWeight.Normal) },
                    onClick = { onPick(l.code); open = false },
                )
            }
        }
    }
}

@Composable
private fun ToggleRow(title: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.fillMaxWidth().clickable { onChange(!checked) }) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Ink)
            Spacer(Modifier.height(2.dp))
            Hint(desc)
        }
        Switch(
            checked = checked, onCheckedChange = onChange,
            colors = SwitchDefaults.colors(checkedTrackColor = Accent, uncheckedBorderColor = Line, uncheckedTrackColor = Color(0xFFF0F2F7)),
        )
    }
}

@Composable
private fun PermissionRow(title: String, desc: String, done: Boolean, onGrant: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f).padding(end = 12.dp)) {
            Text(title, fontSize = 14.sp, fontWeight = FontWeight.Medium, color = Ink)
            Spacer(Modifier.height(2.dp))
            Hint(desc)
        }
        if (done) Text("✓ Done", color = Good, fontSize = 13.sp, fontWeight = FontWeight.Medium)
        else Button(
            onClick = onGrant, shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(containerColor = Accent),
        ) { Text("Grant") }
    }
}

@Composable
private fun Field(
    value: String,
    label: String,
    onChange: (String) -> Unit,
    secret: Boolean = false,
    keyboard: KeyboardType = KeyboardType.Text,
    trailing: (@Composable () -> Unit)? = null,
) {
    OutlinedTextField(
        value = value, onValueChange = onChange, label = { Text(label) }, singleLine = true,
        visualTransformation = if (secret) PasswordVisualTransformation() else VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else keyboard),
        trailingIcon = trailing,
        shape = RoundedCornerShape(14.dp),
        colors = OutlinedTextFieldDefaults.colors(unfocusedBorderColor = Line, focusedBorderColor = Accent),
        modifier = Modifier.fillMaxWidth(),
    )
}
