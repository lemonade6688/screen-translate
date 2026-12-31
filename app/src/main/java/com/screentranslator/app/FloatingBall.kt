package com.screentranslator.app

import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * The Claude-styled floating ball, its warm card menu, and the region-select layer.
 *
 * Gesture behaviour:
 * - Real-time auto mode: single-tap slides out / toggles menu; double-tap
 *   translates immediately; long-press (480 ms) selects a persistent region.
 * - Single-tap one-shot mode: single-tap (even when edge-snapped) triggers
 *   a one-shot translation (or hides the current overlay); long-press (480 ms)
 *   slides out and opens the menu.
 */
class FloatingBall(
    private val context: Context,
    private val callbacks: Callbacks,
) {
    interface Callbacks {
        fun onImmediateTranslate()
        fun onManualSingleTap()
        fun onRegionSelected(rect: Rect)
        fun hasLockedRegion(): Boolean
        fun onClearRegion()
        fun isAutoEnabled(): Boolean
        fun onToggleAuto(): Boolean
        fun engineModeLabel(): String
        fun onCycleEngine(): String
        fun onOpenSettings()
        fun onExit()
    }

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = context.resources.displayMetrics.density
    private val handler = Handler(Looper.getMainLooper())
    private val ballSize = (52 * density).toInt()
    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop

    private var ballView: TextView? = null
    private var ballParams: WindowManager.LayoutParams? = null
    private var menuView: LinearLayout? = null
    private var regionView: RegionSelectView? = null

    private var snappedHidden = false
    private var snappedLeft = false
    private var animator: ValueAnimator? = null

    private val idleFadeRunnable = Runnable {
        if (menuView == null) animateBall(alpha = 0.34f)
    }
    private val idleSnapRunnable = Runnable {
        if (menuView == null && !snappedHidden) snapToEdge()
    }

    fun show() {
        if (ballView != null) return
        val (screenW, screenH) = screenSize()
        val isDark = Prefs.isDarkActive(context)
        val ball = TextView(context).apply {
            gravity = Gravity.CENTER
            typeface = Typeface.create(Typeface.SERIF, Typeface.BOLD)
            background = createBallBackground(isDark)
            setTextColor(createBallTextColor(isDark))
            elevation = 2f * density // window is exact-size; large elevation shadow clips into a hard dark edge
        }
        val params = WindowManager.LayoutParams(
            ballSize,
            ballSize,
            OverlayController.overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = screenW - ballSize
            y = screenH / 3
        }
        ball.setOnTouchListener(BallTouchListener())
        windowManager.addView(ball, params)
        ballView = ball
        ballParams = params
        updateRegionBadge(callbacks.hasLockedRegion())
        snappedHidden = false
        scheduleIdleSnap()
    }

    fun getBoundsRect(): Rect? {
        val ball = ballView ?: return null
        val pad = (FrameDetectConfig.BALL_MASK_PADDING_DP * density).toInt()
        if (ball.isAttachedToWindow && ball.width > 0 && ball.height > 0) {
            val loc = IntArray(2)
            ball.getLocationOnScreen(loc)
            return Rect(
                loc[0] - pad,
                loc[1] - pad,
                loc[0] + ball.width + pad,
                loc[1] + ball.height + pad,
            )
        }
        val p = ballParams ?: return null
        return Rect(p.x - pad, p.y - pad, p.x + ballSize + pad, p.y + ballSize + pad)
    }

    fun getExclusionRects(): List<Rect> {
        val rects = mutableListOf<Rect>()
        getBoundsRect()?.let { rects.add(it) }
        val menu = menuView
        if (menu != null && menu.isAttachedToWindow && menu.width > 0 && menu.height > 0) {
            val pad = (4f * density).toInt()
            val loc = IntArray(2)
            menu.getLocationOnScreen(loc)
            rects.add(
                Rect(
                    loc[0] - pad,
                    loc[1] - pad,
                    loc[0] + menu.width + pad,
                    loc[1] + menu.height + pad,
                )
            )
        }
        return rects
    }

    fun applyTheme() {
        val isDark = Prefs.isDarkActive(context)
        ballView?.let { ball ->
            ball.background = createBallBackground(isDark)
            ball.setTextColor(createBallTextColor(isDark))
        }
        if (menuView != null) {
            hideMenu()
            showMenu()
        }
    }

    fun updateRegionBadge(locked: Boolean) {
        ballView?.let { ball ->
            if (locked) {
                ball.text = "译·区"
                ball.textSize = 14f
            } else {
                ball.text = "译"
                ball.textSize = 20f
            }
        }
    }

    private fun createBallTextColor(isDark: Boolean): Int =
        if (isDark) Color.rgb(242, 239, 233) else Color.rgb(250, 249, 245)

    private fun createBallBackground(isDark: Boolean): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.OVAL
        if (isDark) {
            setColor(Color.argb(240, 42, 40, 35))                          // #2A2823 warm charcoal
            setStroke((2f * density).toInt().coerceAtLeast(2), Color.argb(220, 217, 119, 87))
        } else {
            setColor(Color.argb(236, 201, 100, 66))                         // #C96442 Claude terracotta
            setStroke((1.5f * density).toInt().coerceAtLeast(1), Color.argb(200, 250, 249, 245))
        }
    }

    fun destroy() {
        handler.removeCallbacksAndMessages(null)
        animator?.cancel()
        hideMenu()
        regionView?.let { runCatching { windowManager.removeView(it) } }
        regionView = null
        ballView?.let { runCatching { windowManager.removeView(it) } }
        ballView = null
        ballParams = null
    }

    // ------------------------------------------------------------------ ball

    private inner class BallTouchListener : View.OnTouchListener {
        private var downRawX = 0f
        private var downRawY = 0f
        private var startX = 0
        private var startY = 0
        private var dragging = false
        private var longPressFired = false
        private var lastTapTime = 0L
        private var pendingSingleTap: Runnable? = null

        private val longPressRunnable = Runnable {
            longPressFired = true
            pendingSingleTap?.let { handler.removeCallbacks(it) }
            pendingSingleTap = null
            if (!callbacks.isAutoEnabled()) {
                // Single-tap one-shot mode: long-press opens the menu.
                if (snappedHidden) {
                    slideOutImmediate()
                }
                toggleMenu()
            } else {
                // Real-time auto mode: long-press picks a persistent region.
                if (snappedHidden) {
                    slideOutImmediate()
                }
                hideMenu()
                startRegionSelect()
            }
        }

        override fun onTouch(v: View, event: MotionEvent): Boolean {
            val params = ballParams ?: return false
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    downRawX = event.rawX
                    downRawY = event.rawY
                    startX = params.x
                    startY = params.y
                    dragging = false
                    longPressFired = false
                    handler.removeCallbacks(idleFadeRunnable)
                    handler.removeCallbacks(idleSnapRunnable)
                    handler.postDelayed(longPressRunnable, 480)
                    return true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                        handler.removeCallbacks(longPressRunnable)
                        pendingSingleTap?.let { handler.removeCallbacks(it) }
                        pendingSingleTap = null
                        hideMenu()
                        snappedHidden = false
                        v.alpha = 1f
                    }
                    if (dragging) {
                        val (screenW, screenH) = screenSize()
                        params.x = (startX + dx).toInt()
                            .coerceIn(-ballSize / 2, screenW - ballSize / 2)
                        params.y = (startY + dy).toInt()
                            .coerceIn(0, screenH - ballSize)
                        windowManager.updateViewLayout(v, params)
                    }
                    return true
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    handler.removeCallbacks(longPressRunnable)
                    when {
                        longPressFired -> Unit
                        dragging -> snapToEdge()
                        menuView != null -> {
                            hideMenu()
                            scheduleIdleSnap()
                        }
                        !callbacks.isAutoEnabled() -> {
                            // Zero-latency single-tap translation (even when snapped).
                            pulseFeedback(v)
                            callbacks.onManualSingleTap()
                            if (snappedHidden) {
                                handler.removeCallbacks(idleFadeRunnable)
                                handler.postDelayed(idleFadeRunnable, 3000)
                            } else {
                                scheduleIdleSnap()
                            }
                        }
                        snappedHidden -> slideOut()
                        else -> handleAutoModeTap()
                    }
                    return true
                }
            }
            return false
        }

        private fun handleAutoModeTap() {
            val now = System.currentTimeMillis()
            val pending = pendingSingleTap
            if (pending != null && now - lastTapTime < 280) {
                handler.removeCallbacks(pending)
                pendingSingleTap = null
                hideMenu()
                callbacks.onImmediateTranslate()
                scheduleIdleSnap()
                return
            }
            lastTapTime = now
            val runnable = Runnable {
                pendingSingleTap = null
                toggleMenu()
            }
            pendingSingleTap = runnable
            handler.postDelayed(runnable, 280)
        }
    }

    private fun pulseFeedback(view: View) {
        view.animate().cancel()
        view.alpha = 1f
        view.animate()
            .scaleX(0.90f)
            .scaleY(0.90f)
            .setDuration(80)
            .withEndAction {
                view.animate()
                    .scaleX(1f)
                    .scaleY(1f)
                    .setDuration(110)
                    .start()
            }
            .start()
    }

    private fun slideOutImmediate() {
        val view = ballView ?: return
        val params = ballParams ?: return
        val (screenW, _) = screenSize()
        animator?.cancel()
        params.x = if (snappedLeft) 0 else screenW - ballSize
        snappedHidden = false
        view.alpha = 1f
        runCatching { windowManager.updateViewLayout(view, params) }
    }

    /** Snap to the nearest edge, leaving ~1/3 visible, translucent. */
    private fun snapToEdge() {
        val params = ballParams ?: return
        val (screenW, _) = screenSize()
        snappedLeft = params.x + ballSize / 2 < screenW / 2
        val targetX = if (snappedLeft) -ballSize * 2 / 3 else screenW - ballSize / 3
        snappedHidden = true
        animateBall(targetX = targetX, alpha = 0.62f)
        handler.removeCallbacks(idleFadeRunnable)
        handler.postDelayed(idleFadeRunnable, 3500)
    }

    /** Slide the full ball back out from the edge strip. */
    private fun slideOut() {
        val (screenW, _) = screenSize()
        val targetX = if (snappedLeft) 0 else screenW - ballSize
        snappedHidden = false
        animateBall(targetX = targetX, alpha = 1f)
        scheduleIdleSnap()
    }

    private fun scheduleIdleSnap() {
        handler.removeCallbacks(idleSnapRunnable)
        handler.postDelayed(idleSnapRunnable, 4500)
    }

    private fun animateBall(targetX: Int? = null, alpha: Float? = null) {
        val view = ballView ?: return
        val params = ballParams ?: return
        animator?.cancel()
        val startX = params.x
        val startAlpha = view.alpha
        animator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 220
            addUpdateListener { anim ->
                val fraction = anim.animatedValue as Float
                if (targetX != null) {
                    params.x = (startX + (targetX - startX) * fraction).toInt()
                    runCatching { windowManager.updateViewLayout(view, params) }
                }
                if (alpha != null) {
                    view.alpha = startAlpha + (alpha - startAlpha) * fraction
                }
            }
            start()
        }
    }

    // ------------------------------------------------------------------ menu

    private fun toggleMenu() {
        if (menuView != null) {
            hideMenu()
            scheduleIdleSnap()
        } else {
            showMenu()
        }
    }

    private fun showMenu() {
        val params = ballParams ?: return
        handler.removeCallbacks(idleSnapRunnable)
        val isDark = Prefs.isDarkActive(context)
        val menuTextColor = if (isDark) Color.rgb(248, 246, 240) else Color.rgb(25, 24, 22)
        val dividerColor = if (isDark) Color.argb(56, 248, 246, 240) else Color.argb(28, 25, 24, 22)
        val menu = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            background = GradientDrawable().apply {
                cornerRadius = 16f * density
                if (isDark) {
                    setColor(Color.argb(250, 20, 20, 18))
                    setStroke((1f * density).toInt().coerceAtLeast(1), Color.rgb(88, 84, 76))
                } else {
                    setColor(Color.argb(250, 250, 249, 245))                // #FAF9F5
                    setStroke((1f * density).toInt().coerceAtLeast(1), Color.rgb(218, 211, 198))
                }
            }
            setPadding(
                (6 * density).toInt(), (6 * density).toInt(),
                (6 * density).toInt(), (6 * density).toInt(),
            )
            elevation = 2f * density // as above: avoid clipped-shadow black edge
        }

        fun addDivider() {
            val line = View(context).apply {
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    max(1, (0.7f * density).toInt()),
                ).apply {
                    marginStart = (10 * density).toInt()
                    marginEnd = (10 * density).toInt()
                }
                setBackgroundColor(dividerColor)
            }
            menu.addView(line)
        }

        fun item(label: String, accent: Boolean = false, action: (TextView) -> Unit): TextView {
            return TextView(context).apply {
                text = label
                textSize = 14.5f
                setTextColor(
                    if (accent) {
                        if (isDark) Color.rgb(217, 119, 87) else Color.rgb(201, 100, 66)
                    } else {
                        menuTextColor
                    }
                )
                setPadding(
                    (14 * density).toInt(), (14 * density).toInt(),
                    (14 * density).toInt(), (14 * density).toInt(),
                )
                contentDescription = label
                isClickable = true
                background = RippleDrawable(
                    ColorStateList.valueOf(
                        if (isDark) Color.argb(48, 248, 246, 240) else Color.argb(36, 201, 100, 66)
                    ),
                    null,
                    GradientDrawable().apply {
                        cornerRadius = 10f * density
                        setColor(Color.WHITE)
                    },
                )
                setOnClickListener { action(this) }
            }
        }

        var itemCount = 0
        menu.addView(item(modeLabel()) { view ->
            callbacks.onToggleAuto()
            view.text = modeLabel()
        })
        itemCount++
        menu.addView(item("立即翻译", accent = true) {
            hideMenu()
            callbacks.onImmediateTranslate()
            scheduleIdleSnap()
        })
        itemCount++

        addDivider()
        if (!callbacks.hasLockedRegion()) {
            menu.addView(item("范围：全屏（点此框选）") {
                hideMenu()
                startRegionSelect()
            })
            itemCount++
        } else {
            menu.addView(item("范围：指定区域（回全屏）") {
                callbacks.onClearRegion()
                updateRegionBadge(false)
                hideMenu()
                scheduleIdleSnap()
            })
            itemCount++
            menu.addView(item("重新框选翻译区域") {
                hideMenu()
                startRegionSelect()
            })
            itemCount++
        }

        addDivider()
        menu.addView(item("设置") {
            hideMenu()
            callbacks.onOpenSettings()
        })
        itemCount++
        menu.addView(item("退出") {
            hideMenu()
            callbacks.onExit()
        })
        itemCount++

        val menuWidth = (210 * density).toInt()
        val (screenW, screenH) = screenSize()
        val menuHeight = (itemCount * 50 * density).toInt() + (16 * density).toInt()
        val menuX = if (params.x + ballSize / 2 < screenW / 2) {
            min(params.x + ballSize + (8 * density).toInt(), screenW - menuWidth)
        } else {
            max(0, params.x - menuWidth - (8 * density).toInt())
        }
        val menuY = params.y.coerceIn(0, max(0, screenH - menuHeight))
        val menuParams = WindowManager.LayoutParams(
            menuWidth,
            WindowManager.LayoutParams.WRAP_CONTENT,
            OverlayController.overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = menuX
            y = menuY
        }
        windowManager.addView(menu, menuParams)
        menuView = menu
    }

    private fun modeLabel(): String =
        if (callbacks.isAutoEnabled()) "模式：实时自动" else "模式：单击单次"

    private fun hideMenu() {
        menuView?.let { runCatching { windowManager.removeView(it) } }
        menuView = null
    }

    // ------------------------------------------------------------ region pick

    private fun startRegionSelect() {
        if (regionView != null) return
        val view = RegionSelectView(context) { rect ->
            regionView?.let { runCatching { windowManager.removeView(it) } }
            regionView = null
            if (rect != null) callbacks.onRegionSelected(rect)
            scheduleIdleSnap()
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            OverlayController.overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT,
        ).apply {
            layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        windowManager.addView(view, params)
        regionView = view
    }

    private inner class RegionSelectView(
        context: Context,
        private val onDone: (Rect?) -> Unit,
    ) : View(context) {
        private var startX = 0f
        private var startY = 0f
        private var currentX = 0f
        private var currentY = 0f
        private var selecting = false

        private val dimPaint = Paint().apply { color = Color.argb(105, 20, 19, 16) }
        private val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(217, 119, 87)                                 // #D97757
            style = Paint.Style.STROKE
            strokeWidth = 2.5f * density
        }
        private val handlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(217, 119, 87)
            style = Paint.Style.STROKE
            strokeWidth = 4.5f * density
            strokeCap = Paint.Cap.ROUND
        }
        private val fillPaint = Paint().apply { color = Color.argb(36, 217, 119, 87) }
        private val tipBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(232, 33, 32, 28)
        }
        private val tipBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.argb(160, 217, 119, 87)
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
        }
        private val tipTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(244, 241, 234)
            textSize = 14f * density
            textAlign = Paint.Align.CENTER
        }
        private val tipText = "拖动手指框选翻译区域（轻点空白处取消）"

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), dimPaint)

            // Draw top hint pill
            val textW = tipTextPaint.measureText(tipText)
            val pillW = textW + 28f * density
            val pillH = 38f * density
            val pillLeft = (width - pillW) / 2f
            val pillTop = 56f * density
            val pillRect = RectF(pillLeft, pillTop, pillLeft + pillW, pillTop + pillH)
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, tipBgPaint)
            canvas.drawRoundRect(pillRect, pillH / 2f, pillH / 2f, tipBorderPaint)
            val fm = tipTextPaint.fontMetrics
            val baseline = pillRect.centerY() - (fm.ascent + fm.descent) / 2f
            canvas.drawText(tipText, pillRect.centerX(), baseline, tipTextPaint)

            if (selecting) {
                val rect = RectF(
                    min(startX, currentX), min(startY, currentY),
                    max(startX, currentX), max(startY, currentY),
                )
                canvas.drawRect(rect, fillPaint)
                canvas.drawRect(rect, strokePaint)
                val len = min(18f * density, min(rect.width(), rect.height()) / 3f)
                if (len > 4f) {
                    canvas.drawLine(rect.left, rect.top, rect.left + len, rect.top, handlePaint)
                    canvas.drawLine(rect.left, rect.top, rect.left, rect.top + len, handlePaint)
                    canvas.drawLine(rect.right, rect.top, rect.right - len, rect.top, handlePaint)
                    canvas.drawLine(rect.right, rect.top, rect.right, rect.top + len, handlePaint)
                    canvas.drawLine(rect.left, rect.bottom, rect.left + len, rect.bottom, handlePaint)
                    canvas.drawLine(rect.left, rect.bottom, rect.left, rect.bottom - len, handlePaint)
                    canvas.drawLine(rect.right, rect.bottom, rect.right - len, rect.bottom, handlePaint)
                    canvas.drawLine(rect.right, rect.bottom, rect.right, rect.bottom - len, handlePaint)
                }
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = event.rawX
                    startY = event.rawY
                    currentX = event.rawX
                    currentY = event.rawY
                    selecting = true
                    invalidate()
                }
                MotionEvent.ACTION_MOVE -> {
                    currentX = event.rawX
                    currentY = event.rawY
                    invalidate()
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    val rect = Rect(
                        min(startX, currentX).toInt(),
                        min(startY, currentY).toInt(),
                        max(startX, currentX).toInt(),
                        max(startY, currentY).toInt(),
                    )
                    val minSize = (40 * density).toInt()
                    onDone(
                        if (rect.width() >= minSize && rect.height() >= minSize) rect else null
                    )
                }
            }
            return true
        }
    }

    private fun screenSize(): Pair<Int, Int> {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val bounds = windowManager.currentWindowMetrics.bounds
            bounds.width() to bounds.height()
        } else {
            val metrics = context.resources.displayMetrics
            metrics.widthPixels to metrics.heightPixels
        }
    }
}
