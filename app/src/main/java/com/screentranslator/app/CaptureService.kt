package com.screentranslator.app

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.PixelFormat
import android.graphics.Rect
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.media.Image
import android.media.ImageReader
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.DisplayMetrics
import android.util.Log
import android.view.WindowManager
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * Foreground service that owns the MediaProjection session.
 *
 * Frame loop (about every 250 ms): sample a coarse grid directly from the
 * newest Image plane inside the active region (full screen or locked region)
 * without allocating any Bitmap, and feed it into [FrameStateMachine].
 * All state transitions, overlay masking, scrim compensation, settle gating,
 * and diagnostic logs are centralized in [FrameStateMachine].
 */
class CaptureService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val mainHandler = Handler(Looper.getMainLooper())

    private var mediaProjection: MediaProjection? = null
    private var virtualDisplay: VirtualDisplay? = null
    private var imageReader: ImageReader? = null

    private lateinit var overlay: OverlayController
    private lateinit var floatingBall: FloatingBall
    private lateinit var offlineEngine: OfflineEngine
    private lateinit var coordinator: TranslationCoordinator
    private val stateMachine = FrameStateMachine { msg -> Log.i(TAG, msg) }

    private val imageLock = Any()
    private var heldImage: Image? = null

    @Volatile
    private var lastFrameTime = 0L

    @Volatile
    private var latestGrid: SampledGrid? = null

    @Volatile
    private var lockedRegion: Rect? = null

    // Last shown screen, for ✦ 精翻 (35B retranslate replaces 2B text in place).
    @Volatile private var lastBlocks: List<TextBlock> = emptyList()
    @Volatile private var lastTranslations: List<String?> = emptyList()
    @Volatile private var lastToken: Long = -1

    private fun refineAll(auto: Boolean = false) {
        val blocks = lastBlocks
        val token = lastToken
        if (blocks.isEmpty()) return
        if (!auto) mainHandler.post { overlay.setRefiningAll(true) }
        scope.launch {
            var anyFail: String? = null
            val updated = lastTranslations.toMutableList()
            // Parallel 35B refine, replace per block as each returns.
            val jobs = blocks.indices.map { index ->
                launch {
                    try {
                        val refined = ApiEngine.refine(blocks[index].text)
                        mainHandler.post {
                            if (token == coordinator.currentToken && overlay.isShowing) {
                                if (index in updated.indices) {
                                    updated[index] = refined
                                    lastTranslations = updated.toList()
                                    overlay.show(blocks, updated.toList(), lockedRegion)
                                }
                            }
                        }
                    } catch (e: Exception) { anyFail = e.message }
                }
            }
            jobs.forEach { it.join() }
            mainHandler.post {
                overlay.setRefiningAll(false)
                if (!auto && anyFail != null) toast("精翻失败：$anyFail")
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        activeInstance = this
        Prefs.init(this)
        overlay = OverlayController(this)
        overlay.onRefineAll = { refineAll() }
        offlineEngine = OfflineEngine()
        coordinator = TranslationCoordinator(scope, offlineEngine)
        floatingBall = FloatingBall(this, ballCallbacks)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        mainHandler.post { applyTheme() }
    }

    private fun applyTheme() {
        floatingBall.applyTheme()
        overlay.applyTheme()
        if (overlay.isShowing) {
            stateMachine.onOverlayThemeRedraw(System.currentTimeMillis())
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundWithNotification()
        if (isRunning) return START_NOT_STICKY

        val resultCode = intent?.getIntExtra(EXTRA_RESULT_CODE, Activity.RESULT_CANCELED)
            ?: Activity.RESULT_CANCELED
        val data: Intent? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            intent?.getParcelableExtra(EXTRA_DATA, Intent::class.java)
        } else {
            @Suppress("DEPRECATION")
            intent?.getParcelableExtra(EXTRA_DATA)
        }
        if (resultCode != Activity.RESULT_OK || data == null) {
            stopSelf()
            return START_NOT_STICKY
        }

        val projectionManager =
            getSystemService(Context.MEDIA_PROJECTION_SERVICE) as MediaProjectionManager
        val projection = runCatching {
            projectionManager.getMediaProjection(resultCode, data)
        }.onFailure { e ->
            Log.e(TAG, "getMediaProjection failed", e)
            toast("录屏权限初始化失败，请重试")
        }.getOrNull()
        if (projection == null) {
            stopSelf()
            return START_NOT_STICKY
        }
        mediaProjection = projection
        projection.registerCallback(object : MediaProjection.Callback() {
            override fun onStop() {
                stopSelf()
            }
        }, mainHandler)

        val (width, height, densityDpi) = screenMetrics()
        val reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 4)
        imageReader = reader
        virtualDisplay = projection.createVirtualDisplay(
            "悬浮翻译",
            width,
            height,
            densityDpi,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR,
            reader.surface,
            null,
            mainHandler,
        )

        isRunning = true
        try {
            floatingBall.show()
        } catch (e: Exception) {
            Log.e(TAG, "floating ball show failed", e)
            toast("悬浮球显示失败，请检查悬浮窗权限")
            stopSelf()
            return START_NOT_STICKY
        }
        // Adopt the first frames (our own settings screen) as baseline.
        stateMachine.onServiceStarted(System.currentTimeMillis())
        startFrameLoop()
        ApiEngine.warmupConnection(scope)
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        isRunning = false
        lockedRegion = null
        stateMachine.onServiceStopped(System.currentTimeMillis())
        if (activeInstance === this) activeInstance = null
        scope.cancel()
        floatingBall.destroy()
        overlay.destroy()
        offlineEngine.close()
        synchronized(imageLock) {
            heldImage?.close()
            heldImage = null
        }
        virtualDisplay?.release()
        virtualDisplay = null
        imageReader?.close()
        imageReader = null
        mediaProjection?.stop()
        mediaProjection = null
        super.onDestroy()
    }

    private fun setLockedRegion(rect: Rect?) {
        lockedRegion = rect?.let { Rect(it) }
        coordinator.invalidate()
        stateMachine.onRegionChanged(rect != null, System.currentTimeMillis())
        mainHandler.post {
            floatingBall.updateRegionBadge(rect != null)
            if (rect == null && overlay.isShowing) {
                overlay.hide()
            }
        }
    }

    // -------------------------------------------------------------- frame loop

    private fun startFrameLoop() {
        scope.launch {
            while (isActive) {
                try {
                    pollFrame()
                } catch (e: Exception) {
                    Log.w(TAG, "frame loop error", e)
                }
                delay(FrameDetectConfig.POLL_INTERVAL_MS)
            }
        }
    }

    private fun pollFrame() {
        val reader = imageReader ?: return
        val image: Image = try {
            reader.acquireLatestImage()
        } catch (e: IllegalStateException) {
            null
        } ?: return
        val region = lockedRegion
        val grid = try {
            sampleGrid(image, region)
        } catch (e: Exception) {
            // Never leak one of the 4 reader buffers on a sampling failure;
            // repeated leaks would stall acquireLatestImage permanently.
            runCatching { image.close() }
            throw e
        }
        val now = System.currentTimeMillis()
        synchronized(imageLock) {
            heldImage?.close()
            heldImage = image
        }
        latestGrid = grid
        lastFrameTime = now

        val cardRects = overlay.activeCardRects.map { IntRect(it.left, it.top, it.right, it.bottom) }
        val ballRects = floatingBall.getExclusionRects().map { IntRect(it.left, it.top, it.right, it.bottom) }
        val action = stateMachine.onFrame(
            grid = grid,
            nowMs = now,
            autoEnabled = Prefs.autoEnabled,
            isSelfForeground = MainActivity.isInForeground,
            stableDelayMs = Prefs.stableDelayMs,
            cardRects = cardRects,
            ballRects = ballRects,
            scrimBlend = overlay.getScrimBlend(),
        )
        when (action) {
            FrameAction.None -> Unit
            FrameAction.StartAutoTranslate -> {
                val bitmap = materializeHeld()
                if (bitmap == null) {
                    stateMachine.onTranslationFinished(0L, "materialize_null")
                } else {
                    translateBitmap(bitmap, lockedRegion, isManual = false)
                }
            }
            FrameAction.HideOverlayAndCancel -> {
                coordinator.invalidate()
                mainHandler.post { overlay.hide() }
            }
            FrameAction.CancelTranslation -> {
                coordinator.invalidate()
            }
        }
    }

    /** Manual trigger: hide overlay first so it is not captured, then translate. */
    private fun manualTranslate(region: Rect?) {
        coordinator.invalidate()
        val hideTime = System.currentTimeMillis()
        stateMachine.onManualPrepare(hideTime)
        mainHandler.post { overlay.hide() }
        scope.launch {
            var waited = 0L
            while ((lastFrameTime <= hideTime || waited < FrameDetectConfig.OVERLAY_HIDE_SETTLE_MS) && waited < 900L) {
                delay(60)
                waited += 60
            }
            val bitmap = materializeHeld() ?: return@launch
            translateBitmap(bitmap, region, isManual = true)
        }
    }

    private fun translateBitmap(bitmap: Bitmap, region: Rect?, isManual: Boolean) {
        val token = coordinator.nextToken()
        if (isManual) {
            stateMachine.onManualTranslateStarted(token, latestGrid, System.currentTimeMillis())
        } else {
            stateMachine.onAutoTranslateTokenAssigned(token)
        }
        scope.launch {
            delay(FrameDetectConfig.TRANSLATE_WATCHDOG_MS)
            if (stateMachine.onWatchdogTimeout(token)) {
                coordinator.invalidate()
            }
        }
        scope.launch {
            try {
                val blocks = if (region == null) {
                    OcrEngine.recognize(bitmap)
                } else {
                    val safe = Rect(
                        region.left.coerceIn(0, bitmap.width - 1),
                        region.top.coerceIn(0, bitmap.height - 1),
                        region.right.coerceIn(1, bitmap.width),
                        region.bottom.coerceIn(1, bitmap.height),
                    )
                    val cropped = Bitmap.createBitmap(
                        bitmap, safe.left, safe.top, safe.width(), safe.height()
                    )
                    try {
                        OcrEngine.recognize(cropped, safe.left, safe.top)
                    } finally {
                        cropped.recycle()
                    }
                }
                if (token != coordinator.currentToken) return@launch
                if (blocks.isEmpty()) {
                    stateMachine.onTranslationFinished(token, "ocr_empty")
                    if (isManual) {
                        toast("未识别到英文文本")
                    } else if (overlay.isShowing) {
                        mainHandler.post { overlay.hide() }
                    }
                    return@launch
                }
                coordinator.translate(
                    token = token,
                    blocks = blocks,
                    onUpdate = { stageToken, stageBlocks, stageTranslations ->
                        if (stageToken == coordinator.currentToken) {
                            val currentRegion = lockedRegion
                            mainHandler.post {
                                if (stageToken == coordinator.currentToken &&
                                    stateMachine.onTranslationStageShown(stageToken, System.currentTimeMillis())
                                ) {
                                    lastBlocks = stageBlocks
                                    lastTranslations = stageTranslations
                                    lastToken = stageToken
                                    overlay.show(stageBlocks, stageTranslations, currentRegion)
                                }
                            }
                        }
                    },
                    onComplete = { completeToken, _ ->
                        if (completeToken == coordinator.currentToken) {
                            stateMachine.onTranslationFinished(completeToken, "completed_empty")
                            if (Prefs.refineMode == RefineMode.AUTO &&
                                Prefs.engineMode != EngineMode.OFFLINE_ONLY
                            ) {
                                refineAll(auto = true)
                            }
                        }
                    },
                    onError = { errorToken, message ->
                        if (errorToken == coordinator.currentToken) {
                            stateMachine.onTranslationFinished(errorToken, "error")
                            toast(message)
                        }
                    },
                )
            } catch (e: Exception) {
                stateMachine.onTranslationFinished(token, "ocr_exception")
                if (token == coordinator.currentToken) {
                    toast("识别失败：${e.message}")
                }
            } finally {
                bitmap.recycle()
            }
        }
    }

    // ---------------------------------------------------------------- helpers

    private fun imageToBitmap(image: Image): Bitmap {
        val plane = image.planes[0]
        val buffer = plane.buffer
        buffer.rewind()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val rowPadding = rowStride - pixelStride * image.width
        val paddedWidth = image.width + rowPadding / pixelStride
        val padded = Bitmap.createBitmap(paddedWidth, image.height, Bitmap.Config.ARGB_8888)
        padded.copyPixelsFromBuffer(buffer)
        if (paddedWidth == image.width) return padded
        val cropped = Bitmap.createBitmap(padded, 0, 0, image.width, image.height)
        padded.recycle()
        return cropped
    }

    /**
     * Coarse sampled grid read directly from the image plane without creating
     * any Bitmap. When [region] is set, only pixels inside that rectangle are
     * sampled (36x36) so changes outside the locked region are ignored.
     * Pixels are packed in canonical `0xAARRGGBB` format for scrim blending.
     */
    private fun sampleGrid(image: Image, region: Rect?): SampledGrid {
        val plane = image.planes[0]
        val buffer = plane.buffer
        val capacity = buffer.capacity()
        val pixelStride = plane.pixelStride
        val rowStride = plane.rowStride
        val steps = if (region != null) 36 else 48
        val startX = region?.left?.coerceIn(0, image.width - 1) ?: 0
        val startY = region?.top?.coerceIn(0, image.height - 1) ?: 0
        val endX = region?.right?.coerceIn(startX + 1, image.width) ?: image.width
        val endY = region?.bottom?.coerceIn(startY + 1, image.height) ?: image.height
        val spanW = maxOf(1, endX - startX)
        val spanH = maxOf(1, endY - startY)
        val stepX = maxOf(1, spanW / steps)
        val stepY = maxOf(1, spanH / steps)

        val xsList = ArrayList<Int>(steps)
        var x = startX + stepX / 2
        while (x < endX && xsList.size < steps) {
            xsList.add(x)
            x += stepX
        }
        val ysList = ArrayList<Int>(steps)
        var y = startY + stepY / 2
        while (y < endY && ysList.size < steps) {
            ysList.add(y)
            y += stepY
        }

        val cols = xsList.size
        val rows = ysList.size
        val xs = IntArray(cols) { xsList[it] }
        val ys = IntArray(rows) { ysList[it] }
        val pixels = IntArray(rows * cols)
        var idx = 0
        for (r in 0 until rows) {
            val rowBase = ys[r] * rowStride
            for (c in 0 until cols) {
                val offset = rowBase + xs[c] * pixelStride
                pixels[idx++] = if (offset + 4 <= capacity) {
                    val red = buffer.get(offset).toInt() and 0xff
                    val green = buffer.get(offset + 1).toInt() and 0xff
                    val blue = buffer.get(offset + 2).toInt() and 0xff
                    val alpha = buffer.get(offset + 3).toInt() and 0xff
                    (alpha shl 24) or (red shl 16) or (green shl 8) or blue
                } else {
                    0
                }
            }
        }
        return SampledGrid(pixels = pixels, rows = rows, cols = cols, xs = xs, ys = ys)
    }

    private fun materializeHeld(): Bitmap? = synchronized(imageLock) {
        val image = heldImage ?: return null
        try {
            imageToBitmap(image)
        } catch (e: Exception) {
            Log.w(TAG, "materialize frame failed", e)
            null
        }
    }

    private fun screenMetrics(): Triple<Int, Int, Int> {
        val windowManager = getSystemService(Context.WINDOW_SERVICE) as WindowManager
        val densityDpi = resources.displayMetrics.densityDpi
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            Triple(bounds.width(), bounds.height(), densityDpi)
        } else {
            val metrics = DisplayMetrics()
            @Suppress("DEPRECATION")
            windowManager.defaultDisplay.getRealMetrics(metrics)
            Triple(metrics.widthPixels, metrics.heightPixels, metrics.densityDpi)
        }
    }

    private fun startForegroundWithNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "悬浮翻译",
                NotificationManager.IMPORTANCE_LOW,
            )
            manager.createNotificationChannel(channel)
        }
        val stopIntent = Intent(this, CaptureService::class.java).setAction(ACTION_STOP)
        val stopPending = PendingIntent.getService(
            this,
            1,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val openIntent = Intent(this, MainActivity::class.java)
        val openPending = PendingIntent.getActivity(
            this,
            2,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, CHANNEL_ID)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        val notification = builder
            .setContentTitle("悬浮翻译运行中")
            .setContentText("支持实时停稳 / 单击单次 / 局部区域持续翻译")
            .setSmallIcon(R.drawable.ic_stat_translate)
            .setContentIntent(openPending)
            .addAction(
                Notification.Action.Builder(null, "停止", stopPending).build()
            )
            .setOngoing(true)
            .build()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(
                NOTIFICATION_ID,
                notification,
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION,
            )
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    private fun toast(message: String) {
        mainHandler.post {
            Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
        }
    }

    private val ballCallbacks = object : FloatingBall.Callbacks {
        override fun onImmediateTranslate() = manualTranslate(lockedRegion)

        override fun onManualSingleTap() {
            if (overlay.isShowing || stateMachine.currentState == CaptureState.TRANSLATING) {
                coordinator.invalidate()
                stateMachine.onManualHide(System.currentTimeMillis())
                mainHandler.post { overlay.hide() }
            } else {
                manualTranslate(lockedRegion)
            }
        }

        override fun onRegionSelected(rect: Rect) {
            setLockedRegion(rect)
            toast(
                if (Prefs.autoEnabled) "已锁定该区域进行不间断翻译" else "已选定翻译区域"
            )
            manualTranslate(rect)
        }

        override fun hasLockedRegion(): Boolean = lockedRegion != null

        override fun onClearRegion() {
            setLockedRegion(null)
            toast("已恢复全屏翻译")
        }

        override fun isAutoEnabled(): Boolean = Prefs.autoEnabled

        override fun onToggleAuto(): Boolean {
            Prefs.autoEnabled = !Prefs.autoEnabled
            val shouldHide = stateMachine.onAutoModeChanged(
                Prefs.autoEnabled,
                System.currentTimeMillis(),
            )
            if (shouldHide) {
                coordinator.invalidate()
                mainHandler.post { overlay.hide() }
                toast("已切换为单击模式：单击悬浮球翻译，长按打开菜单")
            } else {
                toast("已开启实时停稳自动翻译")
            }
            return Prefs.autoEnabled
        }

        override fun engineModeLabel(): String = Prefs.engineMode.shortLabel

        override fun onCycleEngine(): String {
            val modes = EngineMode.values()
            val next = modes[(Prefs.engineMode.ordinal + 1) % modes.size]
            Prefs.engineMode = next
            toast("引擎：${next.label}")
            return next.shortLabel
        }

        override fun onOpenSettings() {
            val intent = Intent(this@CaptureService, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(intent)
        }

        override fun onExit() {
            stopSelf()
        }
    }

    companion object {
        private const val TAG = "ScreenTranslator"
        private const val CHANNEL_ID = "screen_translator"
        private const val NOTIFICATION_ID = 1001
        private const val ACTION_STOP = "com.screentranslator.app.STOP"
        const val EXTRA_RESULT_CODE = "result_code"
        const val EXTRA_DATA = "data"

        @Volatile
        private var activeInstance: CaptureService? = null

        @Volatile
        var isRunning: Boolean = false
            private set

        fun hasActiveRegion(): Boolean = activeInstance?.lockedRegion != null

        fun clearActiveRegion() {
            activeInstance?.setLockedRegion(null)
        }

        fun notifyThemeChanged() {
            activeInstance?.let { svc ->
                svc.mainHandler.post { svc.applyTheme() }
            }
        }

        fun notifyModeOrStyleChanged() {
            activeInstance?.let { svc ->
                svc.mainHandler.post {
                    svc.applyTheme()
                    svc.floatingBall.updateRegionBadge(svc.lockedRegion != null)
                }
                val shouldHide = svc.stateMachine.onAutoModeChanged(
                    Prefs.autoEnabled,
                    System.currentTimeMillis(),
                )
                if (shouldHide) {
                    svc.coordinator.invalidate()
                    svc.mainHandler.post { svc.overlay.hide() }
                }
            }
        }

        fun start(context: Context, resultCode: Int, data: Intent) {
            val intent = Intent(context, CaptureService::class.java)
                .putExtra(EXTRA_RESULT_CODE, resultCode)
                .putExtra(EXTRA_DATA, data)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(intent)
            } else {
                context.startService(intent)
            }
        }

        fun stop(context: Context) {
            context.stopService(Intent(context, CaptureService::class.java))
        }
    }
}
