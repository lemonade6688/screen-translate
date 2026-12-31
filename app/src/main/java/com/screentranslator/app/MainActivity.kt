package com.screentranslator.app

import android.Manifest
import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.projection.MediaProjectionManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

// Claude warm parchment & ink palette
private val ClaudeLightColors = lightColorScheme(
    primary = Color(0xFFC96442),
    onPrimary = Color(0xFFFAF9F5),
    primaryContainer = Color(0xFFF3DDD4),
    onPrimaryContainer = Color(0xFF4A1F10),
    background = Color(0xFFFAF9F5),
    onBackground = Color(0xFF191816),
    surface = Color(0xFFFAF9F5),
    onSurface = Color(0xFF191816),
    surfaceVariant = Color(0xFFEFECE3),
    onSurfaceVariant = Color(0xFF5E5D57),
    outline = Color(0xFFCFC8B8),
    outlineVariant = Color(0xFFDDD7CA),
)

// High-contrast warm dark palette
private val ClaudeDarkColors = darkColorScheme(
    primary = Color(0xFFEB8463),
    onPrimary = Color(0xFF1A110C),
    primaryContainer = Color(0xFF533022),
    onPrimaryContainer = Color(0xFFFFE5DA),
    background = Color(0xFF111110),
    onBackground = Color(0xFFF7F5F0),
    surface = Color(0xFF111110),
    onSurface = Color(0xFFF7F5F0),
    surfaceVariant = Color(0xFF1E1D1A),
    onSurfaceVariant = Color(0xFFC4C0B6),
    outline = Color(0xFF6B675E),
    outlineVariant = Color(0xFF4A4740),
)

class MainActivity : ComponentActivity() {

    private var resumeTick = mutableIntStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        val coldStart = savedInstanceState == null
        setContent {
            var showSplash by remember { mutableStateOf(coldStart) }
            var themeMode by remember { mutableStateOf(Prefs.themeMode) }
            val systemDark = isSystemInDarkTheme()
            val isDark = when (themeMode) {
                ThemeMode.DARK -> true
                ThemeMode.LIGHT -> false
                ThemeMode.SYSTEM -> systemDark
            }
            val colorScheme = if (isDark) ClaudeDarkColors else ClaudeLightColors
            // Read here (not only in the Box below) so this scope recomposes
            // when the splash ends and the SideEffect restores status/nav bar
            // colours; otherwise the splash's charcoal bars can stick as
            // black bands above/below the main screen.
            val splashShowing = showSplash
            val view = LocalView.current
            if (!view.isInEditMode) {
                SideEffect {
                    val window = (view.context as Activity).window
                    @Suppress("DEPRECATION")
                    window.statusBarColor = colorScheme.background.toArgb()
                    @Suppress("DEPRECATION")
                    window.navigationBarColor = colorScheme.background.toArgb()
                    WindowCompat.getInsetsController(window, view).apply {
                        isAppearanceLightStatusBars = !isDark
                        isAppearanceLightNavigationBars = !isDark
                    }
                }
            }
            MaterialTheme(colorScheme = colorScheme) {
              Box(modifier = Modifier.fillMaxSize()) {
                Surface(
                    modifier = Modifier.fillMaxSize(),
                    color = colorScheme.background,
                ) {
                    MainScreen(
                        resumeTick = resumeTick.intValue,
                        themeMode = themeMode,
                        onThemeModeChange = { mode ->
                            themeMode = mode
                            Prefs.themeMode = mode
                            CaptureService.notifyThemeChanged()
                        },
                    )
                }
                if (splashShowing) {
                    ScanSplash(onDone = { showSplash = false })
                }
              }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        isInForeground = true
        resumeTick.intValue++
    }

    override fun onPause() {
        isInForeground = false
        super.onPause()
    }

    companion object {
        @Volatile
        var isInForeground: Boolean = false
            private set
    }
}

/**
 * Custom cold-start splash: a terracotta scan line sweeps over "Hello"
 * and it becomes 「你好」 — the app's whole job in one gesture.
 * Serif type throughout (system serif family, no bundled font).
 * ~1s, tap to skip, hard timeout so cold start can never hang here.
 */
@Composable
private fun ScanSplash(onDone: () -> Unit) {
    val bg = Color(0xFF26221E)
    val cream = Color(0xFFF5F1E8)
    val terracotta = Color(0xFFE8A87C)
    val progress = remember { Animatable(0f) }
    val fade = remember { Animatable(1f) }
    var finished by remember { mutableStateOf(false) }
    fun finish() {
        if (!finished) {
            finished = true
            onDone()
        }
    }
    LaunchedEffect(Unit) {
        // Hard cap: whatever happens, leave within 1.6s.
        launch {
            delay(1600)
            finish()
        }
        progress.animateTo(1f, tween(durationMillis = 780, easing = FastOutSlowInEasing))
        delay(220)
        fade.animateTo(0f, tween(durationMillis = 180))
        finish()
    }
    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as Activity).window
            @Suppress("DEPRECATION")
            window.statusBarColor = bg.toArgb()
            @Suppress("DEPRECATION")
            window.navigationBarColor = bg.toArgb()
            WindowCompat.getInsetsController(window, view).apply {
                isAppearanceLightStatusBars = false
                isAppearanceLightNavigationBars = false
            }
        }
    }
    val p = progress.value
    val helloAlpha = ((0.58f - p) / 0.26f).coerceIn(0f, 1f)
    val nihaoAlpha = ((p - 0.34f) / 0.26f).coerceIn(0f, 1f)
    Box(
        modifier = Modifier
            .fillMaxSize()
            .graphicsLayer { alpha = fade.value }
            .clickable { finish() },
        contentAlignment = Alignment.Center,
    ) {
        Surface(modifier = Modifier.fillMaxSize(), color = bg) {}
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(
                modifier = Modifier
                    .width(260.dp)
                    .height(120.dp),
                contentAlignment = Alignment.Center,
            ) {
                Text(
                    text = "Hello",
                    color = cream.copy(alpha = 0.88f * helloAlpha),
                    fontFamily = FontFamily.Serif,
                    fontStyle = FontStyle.Italic,
                    fontWeight = FontWeight.Normal,
                    fontSize = 44.sp,
                    letterSpacing = 1.sp,
                )
                Text(
                    text = "你好",
                    color = cream.copy(alpha = nihaoAlpha),
                    fontFamily = FontFamily.Serif,
                    fontWeight = FontWeight.Medium,
                    fontSize = 48.sp,
                    letterSpacing = 6.sp,
                )
                // Scan line with soft glow, sweeping top to bottom.
                val lineY = (-52 + 104 * p).dp
                val lineAlpha = if (p <= 0f || p >= 1f) 0f else 1f
                Box(
                    modifier = Modifier
                        .offset(y = lineY)
                        .width(190.dp)
                        .height(7.dp)
                        .graphicsLayer { alpha = 0.22f * lineAlpha },
                ) {
                    Surface(modifier = Modifier.fillMaxSize(), color = terracotta) {}
                }
                Box(
                    modifier = Modifier
                        .offset(y = lineY)
                        .width(190.dp)
                        .height(2.dp)
                        .graphicsLayer { alpha = lineAlpha },
                ) {
                    Surface(modifier = Modifier.fillMaxSize(), color = terracotta) {}
                }
            }
            Spacer(modifier = Modifier.height(26.dp))
            Text(
                text = "悬浮翻译",
                color = cream.copy(alpha = 0.92f),
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.Medium,
                fontSize = 17.sp,
                letterSpacing = 8.sp,
            )
            Spacer(modifier = Modifier.height(8.dp))
            Text(
                text = "整屏翻译 · 停滚即译",
                color = cream.copy(alpha = 0.55f),
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.Normal,
                fontSize = 12.sp,
                letterSpacing = 3.sp,
            )
        }
    }
}

@Composable
private fun MainScreen(
    resumeTick: Int,
    themeMode: ThemeMode,
    onThemeModeChange: (ThemeMode) -> Unit,
) {
    val context = LocalContext.current
    val versionName = remember {
        try {
            context.packageManager.getPackageInfo(context.packageName, 0).versionName
                ?.takeIf { it.isNotBlank() }
        } catch (e: Exception) {
            null
        }
    }
    val coroutineScope = rememberCoroutineScope()
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    val overlayGranted = remember(resumeTick) { Settings.canDrawOverlays(context) }
    var running by remember { mutableStateOf(CaptureService.isRunning) }
    var hasRegion by remember { mutableStateOf(CaptureService.hasActiveRegion()) }
    var autoEnabled by remember { mutableStateOf(Prefs.autoEnabled) }
    var overlayFont by remember { mutableStateOf(Prefs.overlayFont) }
    var strongOcclusion by remember { mutableStateOf(Prefs.strongOcclusionCard) }
    var scrimLevel by remember { mutableStateOf(Prefs.scrimLevel) }
    var lightTextColor by remember { mutableStateOf(Prefs.lightTextColor) }
    var darkTextColor by remember { mutableStateOf(Prefs.darkTextColor) }
    var apiConcurrency by remember { mutableIntStateOf(Prefs.apiConcurrency) }

    LaunchedEffect(resumeTick) {
        running = CaptureService.isRunning
        hasRegion = CaptureService.hasActiveRegion()
        autoEnabled = Prefs.autoEnabled
        overlayFont = Prefs.overlayFont
        strongOcclusion = Prefs.strongOcclusionCard
        scrimLevel = Prefs.scrimLevel
        lightTextColor = Prefs.lightTextColor
        darkTextColor = Prefs.darkTextColor
        apiConcurrency = Prefs.apiConcurrency
    }

    var offlineReady by remember { mutableStateOf(false) }
    var offlineDownloading by remember { mutableStateOf(false) }
    var offlineError by remember { mutableStateOf<String?>(null) }

    LaunchedEffect(resumeTick) {
        offlineReady = OfflineEngine.isModelDownloaded()
    }

    fun triggerOfflineDownload() {
        if (offlineDownloading) return
        offlineDownloading = true
        offlineError = null
        coroutineScope.launch {
            val result = OfflineEngine.downloadModel()
            offlineDownloading = false
            if (result.isSuccess) {
                offlineReady = true
                offlineError = null
                Toast.makeText(context, "离线语言包已就绪，断网也可用", Toast.LENGTH_SHORT).show()
            } else {
                offlineReady = OfflineEngine.isModelDownloaded()
                val msg = result.exceptionOrNull()?.localizedMessage ?: "网络不可用"
                offlineError = "下载失败：$msg"
                Toast.makeText(context, "离线语言包下载失败：$msg", Toast.LENGTH_LONG).show()
            }
        }
    }

    var baseUrl by remember { mutableStateOf(Prefs.apiBaseUrl) }
    var apiKey by remember { mutableStateOf(Prefs.apiKey) }
    var model by remember { mutableStateOf(Prefs.apiModel) }
    var translateKey by remember { mutableStateOf(Prefs.translateApiKey) }
    var translateModel by remember { mutableStateOf(Prefs.translateModelChoice) }
    var refineMode by remember { mutableStateOf(Prefs.refineMode) }
    var delayMs by remember {
        mutableFloatStateOf(
            Prefs.stableDelayMs
                .coerceIn(FrameDetectConfig.MIN_STABLE_DELAY_MS, FrameDetectConfig.MAX_STABLE_DELAY_MS)
                .toFloat()
        )
    }
    var fontScale by remember { mutableFloatStateOf(Prefs.fontScale) }

    val projectionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val data = result.data
        if (result.resultCode == Activity.RESULT_OK && data != null) {
            CaptureService.start(context, result.resultCode, data)
            running = true
            Toast.makeText(context, "已启动，切到英文应用即可使用悬浮球", Toast.LENGTH_SHORT)
                .show()
        } else {
            Toast.makeText(context, "未授权录制屏幕，无法启动", Toast.LENGTH_SHORT).show()
        }
    }

    var pendingStart by remember { mutableStateOf(false) }

    fun launchProjection() {
        val manager = context.getSystemService(Context.MEDIA_PROJECTION_SERVICE)
            as MediaProjectionManager
        projectionLauncher.launch(manager.createScreenCaptureIntent())
    }

    val notificationLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) {
        if (pendingStart) {
            pendingStart = false
            mainHandler.post { launchProjection() }
        }
    }

    fun startFlow() {
        if (!Settings.canDrawOverlays(context)) {
            Toast.makeText(context, "请先授予悬浮窗权限", Toast.LENGTH_LONG).show()
            val intent = Intent(
                Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                Uri.parse("package:${context.packageName}"),
            )
            context.startActivity(intent)
            return
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(
                context, Manifest.permission.POST_NOTIFICATIONS
            ) != PackageManager.PERMISSION_GRANTED
        ) {
            pendingStart = true
            notificationLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        launchProjection()
    }

    val offlineStatusText = when {
        offlineReady -> "已就绪"
        offlineDownloading -> "下载中…"
        else -> "未下载"
    }

    val cardShape = RoundedCornerShape(16.dp)
    val cardBorder = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant)
    val cardColors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    val chipColors = FilterChipDefaults.filterChipColors(
        selectedContainerColor = MaterialTheme.colorScheme.primaryContainer,
        selectedLabelColor = MaterialTheme.colorScheme.onPrimaryContainer,
    )

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.Bottom,
        ) {
            Text(
                "悬浮翻译",
                fontSize = 30.sp,
                fontFamily = FontFamily.Serif,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.weight(1f),
            )
            Text(
                versionName?.let { "v$it" } ?: "v—",
                fontSize = 13.sp,
                fontWeight = FontWeight.Medium,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.padding(bottom = 5.dp),
            )
        }
        Spacer(Modifier.height(4.dp))
        Text(
            "只使用录屏与悬浮窗权限，不含无障碍服务。",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 14.sp,
        )
        Spacer(Modifier.height(16.dp))

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = cardShape,
            border = cardBorder,
            colors = cardColors,
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("运行状态", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Spacer(Modifier.height(10.dp))
                StatusLine("悬浮窗权限", if (overlayGranted) "已授予" else "未授予")
                StatusLine("离线引擎", offlineStatusText)
                if (offlineDownloading) {
                    Spacer(Modifier.height(4.dp))
                    LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
                    Spacer(Modifier.height(6.dp))
                } else if (!offlineReady) {
                    offlineError?.let { errorText ->
                        Text(
                            errorText,
                            color = MaterialTheme.colorScheme.error,
                            fontSize = 12.sp,
                        )
                        Spacer(Modifier.height(4.dp))
                    }
                    OutlinedButton(
                        onClick = { triggerOfflineDownload() },
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Text("下载离线包（约30MB）", maxLines = 1, softWrap = false)
                    }
                    Spacer(Modifier.height(6.dp))
                }
                StatusLine("B站翻译", "已启用")
                StatusLine("自有 AI", if (apiKey.isNotBlank()) "已填写" else "未填写")
                StatusLine("翻译服务", if (running) "运行中" else "未启动")
            }
        }
        Spacer(Modifier.height(16.dp))

        if (running) {
            OutlinedButton(
                onClick = {
                    CaptureService.stop(context)
                    running = false
                    hasRegion = false
                },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
            ) {
                Text("停止悬浮翻译", fontSize = 17.sp, fontWeight = FontWeight.Medium)
            }
        } else {
            Button(
                onClick = { startFlow() },
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(54.dp),
            ) {
                Text("启动悬浮翻译", fontSize = 17.sp, fontWeight = FontWeight.SemiBold)
            }
            Spacer(Modifier.height(6.dp))
            Text(
                "启动流程：检查悬浮窗权限 → 系统弹窗授权录屏 → 出现悬浮球。",
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                fontSize = 13.sp,
            )
        }
        Spacer(Modifier.height(20.dp))

        // ------------------------------------------ Trigger mode & region
        SectionTitle("触发模式与范围")
        Spacer(Modifier.height(8.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = autoEnabled,
                onClick = {
                    autoEnabled = true
                    Prefs.autoEnabled = true
                    CaptureService.notifyModeOrStyleChanged()
                },
                colors = chipColors,
                label = { Text("实时自动（停稳持续）", fontSize = 13.sp, maxLines = 1) },
            )
            FilterChip(
                selected = !autoEnabled,
                onClick = {
                    autoEnabled = false
                    Prefs.autoEnabled = false
                    CaptureService.notifyModeOrStyleChanged()
                },
                colors = chipColors,
                label = { Text("单击单次", fontSize = 13.sp, maxLines = 1) },
            )
        }
        Spacer(Modifier.height(6.dp))
        Text(
            if (autoEnabled) {
                "停滚自动持续重译；单击悬浮球开菜单，双击立即翻，长按框选持续翻译区域。"
            } else {
                "单击悬浮球立即翻译一次（贴边状态也能一键点）；再点收起译文，长按打开菜单。"
            },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 12.5.sp,
        )
        Spacer(Modifier.height(10.dp))
        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = cardShape,
            border = cardBorder,
            colors = cardColors,
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        if (running && hasRegion) "当前范围：已锁定局部区域" else "当前范围：全屏",
                        fontWeight = FontWeight.SemiBold,
                        fontSize = 14.sp,
                    )
                    Text(
                        if (running && hasRegion) {
                            "仅监测并翻译框选区域内的文字变化"
                        } else {
                            "在目标应用中打开悬浮菜单或长按悬浮球即可框选局部持续翻译"
                        },
                        fontSize = 12.sp,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (running && hasRegion) {
                    OutlinedButton(
                        onClick = {
                            CaptureService.clearActiveRegion()
                            hasRegion = false
                            Toast.makeText(context, "已恢复全屏翻译", Toast.LENGTH_SHORT).show()
                        },
                    ) {
                        Text("恢复全屏", fontSize = 12.5.sp)
                    }
                }
            }
        }
        Spacer(Modifier.height(20.dp))

        // ------------------------------------------ Appearance & Typography
        SectionTitle("外观与译文排版")
        Spacer(Modifier.height(8.dp))
        Text("外观主题", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ThemeMode.values().forEach { mode ->
                FilterChip(
                    selected = themeMode == mode,
                    onClick = { onThemeModeChange(mode) },
                    colors = chipColors,
                    label = { Text(mode.label, fontSize = 13.sp, maxLines = 1) },
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Text("译文字体", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OverlayFont.values().forEach { font ->
                FilterChip(
                    selected = overlayFont == font,
                    onClick = {
                        overlayFont = font
                        Prefs.overlayFont = font
                        CaptureService.notifyThemeChanged()
                    },
                    colors = chipColors,
                    label = { Text(font.label, fontSize = 12.5.sp, maxLines = 1) },
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Text("卡片遮盖", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            FilterChip(
                selected = !strongOcclusion,
                onClick = {
                    strongOcclusion = false
                    Prefs.strongOcclusionCard = false
                    CaptureService.notifyThemeChanged()
                },
                colors = chipColors,
                label = { Text("跟随主题", fontSize = 13.sp, maxLines = 1) },
            )
            FilterChip(
                selected = strongOcclusion,
                onClick = {
                    strongOcclusion = true
                    Prefs.strongOcclusionCard = true
                    CaptureService.notifyThemeChanged()
                },
                colors = chipColors,
                label = { Text("强遮盖深色卡", fontSize = 13.sp, maxLines = 1) },
            )
        }
        Text(
            "系统安全限制透传悬浮窗透明度上限约 80%，浅色页若觉原文微透可开启强遮盖深色卡。",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(10.dp))
        Text("浅色卡字体色", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            LightTextColor.values().forEach { option ->
                FilterChip(
                    selected = lightTextColor == option,
                    onClick = {
                        lightTextColor = option
                        Prefs.lightTextColor = option
                        CaptureService.notifyThemeChanged()
                    },
                    colors = chipColors,
                    label = { Text(option.label, fontSize = 12.5.sp, maxLines = 1) },
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Text("深色卡字体色", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            DarkTextColor.values().forEach { option ->
                FilterChip(
                    selected = darkTextColor == option,
                    onClick = {
                        darkTextColor = option
                        Prefs.darkTextColor = option
                        CaptureService.notifyThemeChanged()
                    },
                    colors = chipColors,
                    label = { Text(option.label, fontSize = 12.5.sp, maxLines = 1) },
                )
            }
        }
        Spacer(Modifier.height(10.dp))
        Text("背景暗化蒙层", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            ScrimLevel.values().forEach { option ->
                FilterChip(
                    selected = scrimLevel == option,
                    onClick = {
                        scrimLevel = option
                        Prefs.scrimLevel = option
                        CaptureService.notifyThemeChanged()
                    },
                    colors = chipColors,
                    label = { Text(option.label, fontSize = 13.sp, maxLines = 1) },
                )
            }
        }
        Spacer(Modifier.height(20.dp))

        // ------------------------------------------ Translation (X Lite style)
        SectionTitle("翻译（已自动配置）")
        Spacer(Modifier.height(4.dp))
        Text(
            "B站快翻已自动配置，免填 Key。",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 12.5.sp,
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = translateKey,
            onValueChange = {
                translateKey = it
                Prefs.translateApiKey = it
            },
            label = { Text("翻译 Key（可选，不填也能用）") },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        Text("翻译模型", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf("auto" to "自动", "35b" to "35B", "9b" to "9B", "2b" to "2B").forEach { (value, label) ->
                FilterChip(
                    selected = translateModel == value,
                    onClick = {
                        translateModel = value
                        Prefs.translateModelChoice = value
                    },
                    colors = chipColors,
                    label = { Text(label, fontSize = 13.sp, maxLines = 1) },
                )
            }
        }
        Spacer(Modifier.height(8.dp))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("自动翻译", fontSize = 14.5.sp, modifier = Modifier.weight(1f))
            Switch(
                checked = autoEnabled,
                onCheckedChange = {
                    autoEnabled = it
                    Prefs.autoEnabled = it
                    CaptureService.notifyModeOrStyleChanged()
                },
            )
        }
        Spacer(Modifier.height(8.dp))
        Text("精翻", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            RefineMode.values().forEach { option ->
                FilterChip(
                    selected = refineMode == option,
                    onClick = {
                        refineMode = option
                        Prefs.refineMode = option
                    },
                    colors = chipColors,
                    label = { Text(option.label, fontSize = 13.sp, maxLines = 1) },
                )
            }
        }
        Text(
            when (refineMode) {
                RefineMode.SCREEN -> "手动：点按钮整屏精翻。"
                RefineMode.AUTO -> "自动：2B 先上，35B 后换。"
                RefineMode.OFF -> "不精翻，只快翻。"
            },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(16.dp))

        // ------------------------------------------ API settings
        SectionTitle("自有 AI（可选，OpenAI 兼容）")
        Spacer(Modifier.height(4.dp))
        Text(
            "不填也能用：默认走 B站翻译。填了则作为 B站之后的第二兜底。",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 12.5.sp,
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = baseUrl,
            onValueChange = {
                baseUrl = it
                Prefs.apiBaseUrl = it
            },
            label = { Text("Base URL") },
            placeholder = { Text("https://api.openai.com/v1") },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = apiKey,
            onValueChange = {
                apiKey = it
                Prefs.apiKey = it
            },
            label = { Text("API Key（只存本机）") },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(8.dp))
        OutlinedTextField(
            value = model,
            onValueChange = {
                model = it
                Prefs.apiModel = it
            },
            label = { Text("模型") },
            placeholder = { Text("gpt-4o-mini") },
            singleLine = true,
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier.fillMaxWidth(),
        )
        Spacer(Modifier.height(6.dp))
        Text(
            "提示：自有 AI 建议使用快速非推理模型（如 gpt-4o-mini 等），带思考链的推理模型会明显增加首段等待。",
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            fontSize = 12.sp,
        )
        Spacer(Modifier.height(10.dp))
        Text("翻译并发上限", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Spacer(Modifier.height(4.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            listOf(2, 4, 6, 8).forEach { count ->
                val label = if (count == 6) "6（默认）" else "$count"
                FilterChip(
                    selected = apiConcurrency == count,
                    onClick = {
                        apiConcurrency = count
                        Prefs.apiConcurrency = count
                    },
                    colors = chipColors,
                    label = { Text(label, fontSize = 13.sp, maxLines = 1) },
                )
            }
        }
        Spacer(Modifier.height(20.dp))

        Text("停滚触发延迟：${delayMs.toInt()} ms", fontWeight = FontWeight.SemiBold)
        Slider(
            value = delayMs,
            onValueChange = {
                delayMs = it
                Prefs.stableDelayMs = it.toLong()
            },
            valueRange = FrameDetectConfig.MIN_STABLE_DELAY_MS.toFloat()..FrameDetectConfig.MAX_STABLE_DELAY_MS.toFloat(),
            steps = 14,
        )
        Text("译文字号缩放：${"%.2f".format(fontScale)}", fontWeight = FontWeight.SemiBold)
        Slider(
            value = fontScale,
            onValueChange = {
                fontScale = it
                Prefs.fontScale = it
            },
            valueRange = 0.8f..1.4f,
            steps = 11,
        )
        Spacer(Modifier.height(16.dp))

        Card(
            modifier = Modifier.fillMaxWidth(),
            shape = cardShape,
            border = cardBorder,
            colors = cardColors,
        ) {
            Column(modifier = Modifier.padding(16.dp)) {
                Text("使用说明", fontWeight = FontWeight.Bold, fontSize = 16.sp)
                Spacer(Modifier.height(8.dp))
                Text(
                    "• 快翻优先，离线兜底；精翻手动/自动/不。\n" +
                        "• 局部区域持续翻译：框选指定区域后仅监测该区域画面变化，区域外干扰不影响重译；悬浮球会显示「译·区」。\n" +
                        "• 单击单次模式：单击悬浮球立即翻译一次，再点收起译文；长按悬浮球滑出菜单。\n" +
                        "• 视觉排版：采用 Claude 暖色纸墨配色与人文衬线字体（可切换现代黑体），多行段落带赤陶色引导边。\n" +
                        "• 银行、DRM 视频等防截屏 App 无法翻译（系统限制）。",
                    fontSize = 13.5.sp,
                    lineHeight = 20.sp,
                )
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}


@Composable
private fun SectionTitle(text: String) {
    Text(
        text,
        fontWeight = FontWeight.Bold,
        fontSize = 17.sp,
        fontFamily = FontFamily.Serif,
    )
}

@Composable
private fun StatusLine(label: String, value: String) {
    Row(modifier = Modifier.fillMaxWidth()) {
        Text(
            label,
            modifier = Modifier.weight(0.95f),
            fontSize = 13.sp,
            maxLines = 1,
            softWrap = false,
        )
        Text(
            value,
            modifier = Modifier.weight(1.15f),
            fontWeight = FontWeight.Medium,
            fontSize = 13.sp,
            maxLines = 1,
            softWrap = false,
            textAlign = TextAlign.End,
        )
    }
    Spacer(Modifier.height(5.dp))
}
