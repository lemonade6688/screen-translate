package com.screentranslator.app

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Typeface
import android.hardware.input.InputManager
import android.os.Build
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.util.TypedValue
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.TextView
import android.view.WindowManager
import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min

/**
 * Full-screen, touch-through translation overlay.
 *
 * Layout invariants:
 * 1. Body column left/right bounds are inferred once from ALL OCR blocks on
 *    the screen so cards expand cleanly and never jump during streaming updates.
 * 2. Each cardRect is finalized FIRST; StaticLayout width is strictly
 *    `cardRect.width() - padH * 2` (single source of truth).
 * 3. Font size comes from each block's OCR median line height with exact 1.34x
 *    baseline line height and incremental StaticLayout caching.
 * 4. Cards are sorted top-to-bottom with 6dp minimum collision spacing.
 * 5. Android 12+ untrusted-touch compliance is strictly preserved: window
 *    alpha stays capped at `min(0.8f, maximumObscuringOpacityForTouch)` and
 *    hidden overlay views are set to `View.GONE`.
 */
class OverlayController(private val context: Context) {

    private val windowManager =
        context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val density = context.resources.displayMetrics.density

    private var view: OverlayView? = null
    private var fadeAnimator: ValueAnimator? = null
    private var windowAlpha: Float = 1f

    @Volatile
    var isShowing: Boolean = false
        private set

    @Volatile
    var activeCardRects: List<Rect> = emptyList()
        private set

    /** ✦ 精翻 tapped on card [index]; 2B text stays until 35B replaces it. */
    var onRefine: ((Int) -> Unit)? = null
    private val refiningIndices = mutableSetOf<Int>()
    private val chipViews = mutableListOf<TextView>()

    fun setRefining(index: Int, refining: Boolean) {
        if (refining) refiningIndices.add(index) else refiningIndices.remove(index)
        syncChips()
    }

    fun getScrimBlend(): ScrimBlend = ScrimBlend(
        windowAlpha = windowAlpha,
        scrimArgb = view?.currentScrimColor ?: 0,
    )

    fun show(
        ocrBlocks: List<TextBlock>,
        translations: List<String?>,
        activeRegion: Rect? = null,
    ) {
        val hasAnyTranslation = translations.any { !it.isNullOrBlank() }
        if (ocrBlocks.isEmpty() || !hasAnyTranslation) {
            hide()
            return
        }
        val overlayView = view ?: OverlayView(context).also { created ->
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                overlayType(),
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT,
            ).apply {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                    val im = context.getSystemService(Context.INPUT_SERVICE) as? InputManager
                    val maxAlpha = im?.maximumObscuringOpacityForTouch ?: 0.8f
                    val capped = min(0.8f, maxAlpha)
                    alpha = capped
                    windowAlpha = capped
                } else {
                    windowAlpha = 1f
                }
            }
            created.visibility = View.GONE
            created.alpha = 0f
            windowManager.addView(created, params)
            view = created
        }
        val wasVisible = isShowing && overlayView.visibility == View.VISIBLE
        overlayView.applyTheme(
            isDark = Prefs.isDarkActive(context),
            strongOcclusion = Prefs.strongOcclusionCard,
            font = Prefs.overlayFont,
            scrim = Prefs.scrimLevel,
            lightColor = Prefs.lightTextColor,
            darkColor = Prefs.darkTextColor,
        )
        overlayView.setData(ocrBlocks, translations, Prefs.fontScale, activeRegion)
        if (!wasVisible) {
            overlayView.alpha = 0f
            overlayView.visibility = View.VISIBLE
            isShowing = true
            fadeTo(overlayView, 1f, hideOnEnd = false)
        } else {
            // Streaming update while already visible: do not flash back to 0.
            isShowing = true
            if (fadeAnimator?.isRunning != true) {
                overlayView.alpha = 1f
            }
        }
        overlayView.invalidate()
        overlayView.post { syncChips() }
    }

    private fun syncChips() {
        val overlayView = view
        val cards = if (isShowing && overlayView != null) overlayView.cardChips() else emptyList()
        // Reuse/create chip windows anchored inside each card's top-right.
        while (chipViews.size > cards.size) {
            val v = chipViews.removeAt(chipViews.lastIndex)
            runCatching { windowManager.removeView(v) }
        }
        cards.forEachIndexed { pos, (index, rect) ->
            val chipW = (62 * density).toInt()
            val chipH = (24 * density).toInt()
            val chip = if (pos < chipViews.size) chipViews[pos] else TextView(context).also { created ->
                created.gravity = Gravity.CENTER
                created.textSize = 11f
                created.setTextColor(Color.rgb(201, 100, 66))
                created.background = GradientDrawable().apply {
                    cornerRadius = 12f * density
                    setColor(Color.argb(217, 252, 251, 248))
                    setStroke((1f * density).toInt(), Color.argb(160, 201, 100, 66))
                }
                val params = WindowManager.LayoutParams(
                    chipW, chipH, overlayType(),
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                    PixelFormat.TRANSLUCENT,
                ).apply { gravity = Gravity.TOP or Gravity.START }
                windowManager.addView(created, params)
                chipViews.add(created)
            }
            chip.text = if (index in refiningIndices) "精翻中…" else "✦ 精翻"
            chip.setOnClickListener { if (index !in refiningIndices) onRefine?.invoke(index) }
            val params = chip.layoutParams as WindowManager.LayoutParams
            params.x = (rect.right - chipW - 4 * density).toInt().coerceAtLeast(0)
            params.y = (rect.top + 3 * density).toInt().coerceAtLeast(0)
            params.width = chipW
            params.height = chipH
            runCatching { windowManager.updateViewLayout(chip, params) }
        }
    }

    private fun removeChips() {
        chipViews.forEach { runCatching { windowManager.removeView(it) } }
        chipViews.clear()
        refiningIndices.clear()
    }

    fun applyTheme() {
        val overlayView = view ?: return
        overlayView.applyTheme(
            isDark = Prefs.isDarkActive(context),
            strongOcclusion = Prefs.strongOcclusionCard,
            font = Prefs.overlayFont,
            scrim = Prefs.scrimLevel,
            lightColor = Prefs.lightTextColor,
            darkColor = Prefs.darkTextColor,
        )
        overlayView.invalidate()
    }

    fun hide() {
        removeChips()
        val overlayView = view ?: return
        isShowing = false
        activeCardRects = emptyList()
        if (overlayView.visibility != View.VISIBLE) return
        fadeTo(overlayView, 0f, hideOnEnd = true)
    }

    fun destroy() {
        removeChips()
        fadeAnimator?.cancel()
        view?.let { runCatching { windowManager.removeView(it) } }
        view = null
        isShowing = false
        activeCardRects = emptyList()
    }

    private fun fadeTo(target: View, alpha: Float, hideOnEnd: Boolean) {
        fadeAnimator?.cancel()
        fadeAnimator = ValueAnimator.ofFloat(target.alpha, alpha).apply {
            duration = 180
            addUpdateListener { target.alpha = it.animatedValue as Float }
            if (hideOnEnd) {
                addListener(object : AnimatorListenerAdapter() {
                    override fun onAnimationEnd(animation: Animator) {
                        if (!isShowing) {
                            target.visibility = View.GONE
                        }
                    }
                })
            }
            start()
        }
    }

    private enum class BlockRole {
        HEADLINE,
        BODY,
        CAPTION,
    }

    private data class ColumnMetrics(
        val colLeft: Float,
        val colRight: Float,
        val colWidth: Float,
        val bodyRefLineH: Float,
    )

    private data class LayoutKey(
        val text: String,
        val layoutWidth: Int,
        val role: BlockRole,
        val fontScale: Float,
        val font: OverlayFont,
        val maxAllowedTextH: Int,
        val textColor: Int,
        val useDarkCard: Boolean,
    )

    private data class CachedLayout(
        val key: LayoutKey,
        val layout: StaticLayout,
        val paint: TextPaint,
        val textSizePx: Float,
    )

    private data class RenderCard(
        val index: Int,
        val rect: RectF,
        val layout: StaticLayout,
        val padH: Float,
        val padV: Float,
    )

    private inner class OverlayView(context: Context) : View(context) {
        private val padH = 12f * density
        private val padV = 10f * density
        private val cardRadius = 10f * density
        private val safeMargin = 12f * density
        private val minGap = 6f * density

        private var fontScale: Float = 1f
        private var currentFont: OverlayFont = Prefs.overlayFont
        private var currentScrim: ScrimLevel = Prefs.scrimLevel
        private var useDarkCard: Boolean = false
        private var normalTypeface: Typeface = currentFont.resolveNormal()
        private var boldTypeface: Typeface = currentFont.resolveBold()

        private var screenSignature: Int = 0
        private var ocrBlocks: List<TextBlock> = emptyList()
        private var translations: List<String?> = emptyList()
        private var regionRect: Rect? = null
        private var layoutDirty: Boolean = false
        private var lastBuiltWidth: Int = 0

        private val layoutCache = HashMap<Int, CachedLayout>()
        private var renderCards: List<RenderCard> = emptyList()

        private val shadowOuterPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val shadowInnerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val scrimPaint = Paint().apply {
            style = Paint.Style.FILL
        }
        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
        }
        private val borderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1f * density
        }
        private val cornerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = 1.8f * density
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private var currentTextColor: Int = Color.rgb(22, 25, 30)
        private val shadowRect = RectF()
        private val accentRect = RectF()

        val currentScrimColor: Int
            get() = if (currentScrim == ScrimLevel.NONE) 0 else scrimPaint.color

        init {
            applyTheme(
                isDark = Prefs.isDarkActive(context),
                strongOcclusion = Prefs.strongOcclusionCard,
                font = Prefs.overlayFont,
                scrim = Prefs.scrimLevel,
                lightColor = Prefs.lightTextColor,
                darkColor = Prefs.darkTextColor,
            )
        }

        private fun sp(value: Float): Float = TypedValue.applyDimension(
            TypedValue.COMPLEX_UNIT_SP,
            value,
            resources.displayMetrics,
        )

        fun applyTheme(
            isDark: Boolean,
            strongOcclusion: Boolean,
            font: OverlayFont,
            scrim: ScrimLevel = Prefs.scrimLevel,
            lightColor: LightTextColor = Prefs.lightTextColor,
            darkColor: DarkTextColor = Prefs.darkTextColor,
        ) {
            val prevDarkCard = useDarkCard
            val nextDarkCard = strongOcclusion || isDark
            val nextTextColor = if (nextDarkCard) {
                darkColor.textColorInt
            } else {
                lightColor.textColorInt
            }
            if (nextDarkCard) {
                bgPaint.color = Color.rgb(8, 10, 15)           // #080A0F deep ink black
                borderPaint.strokeWidth = 1.1f * density
                borderPaint.color = darkColor.borderColorInt
                accentPaint.color = darkColor.borderColorInt
                shadowOuterPaint.color = Color.argb(38, 0, 0, 0)
                shadowInnerPaint.color = Color.argb(56, 0, 0, 0)
                cornerPaint.color = Color.argb(190, 235, 132, 99)
            } else {
                bgPaint.color = Color.rgb(252, 251, 248)       // #FCFBF8 crisp warm paper
                borderPaint.strokeWidth = 1f * density
                borderPaint.color = lightColor.borderColorInt
                accentPaint.color = lightColor.accentColorInt
                shadowOuterPaint.color = Color.argb(14, 15, 23, 42)
                shadowInnerPaint.color = Color.argb(20, 15, 23, 42)
                cornerPaint.color = Color.argb(185, 201, 100, 66)
            }
            scrimPaint.color = when (scrim) {
                ScrimLevel.STRONG -> {
                    if (nextDarkCard) Color.argb(158, 0, 0, 0) else Color.argb(56, 15, 18, 24)
                }
                ScrimLevel.MEDIUM -> {
                    if (nextDarkCard) Color.argb(96, 0, 0, 0) else Color.argb(26, 15, 18, 24)
                }
                ScrimLevel.NONE -> Color.TRANSPARENT
            }
            currentScrim = scrim

            val colorChanged = nextTextColor != currentTextColor
            val fontChanged = font != currentFont
            val darkModeChanged = nextDarkCard != prevDarkCard
            useDarkCard = nextDarkCard
            currentTextColor = nextTextColor
            if (fontChanged || darkModeChanged) {
                if (fontChanged) {
                    currentFont = font
                    normalTypeface = font.resolveNormal()
                    boldTypeface = font.resolveBold()
                }
                layoutCache.clear()
                layoutDirty = true
            } else if (colorChanged) {
                for (entry in layoutCache.values) {
                    entry.paint.color = currentTextColor
                }
                layoutDirty = true
            }
        }

        fun setData(
            blocks: List<TextBlock>,
            texts: List<String?>,
            scale: Float,
            activeRegion: Rect?,
        ) {
            val newSig = computeSignature(blocks, activeRegion)
            if (newSig != screenSignature || scale != fontScale) {
                screenSignature = newSig
                layoutCache.clear()
            }
            ocrBlocks = blocks
            translations = texts
            fontScale = scale
            regionRect = activeRegion?.let { Rect(it) }
            layoutDirty = true
            if (width > 0 && height > 0) {
                rebuildRenderCards()
            } else {
                // Not laid out yet: previous screen's rects must not mask the
                // frame-diff (stale masks can re-open the self-capture loop).
                activeCardRects = emptyList()
            }
        }

        fun cardChips(): List<Pair<Int, RectF>> {
            if (layoutDirty && ocrBlocks.isNotEmpty() && width > 0 && height > 0) {
                rebuildRenderCards()
            }
            val loc = IntArray(2)
            if (isAttachedToWindow) getLocationOnScreen(loc)
            return renderCards.map { card ->
                card.index to RectF(
                    card.rect.left + loc[0], card.rect.top + loc[1],
                    card.rect.right + loc[0], card.rect.bottom + loc[1],
                )
            }
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w > 0 && h > 0 && ocrBlocks.isNotEmpty() && w != lastBuiltWidth) {
                layoutCache.clear()
                layoutDirty = true
                rebuildRenderCards()
            }
        }

        private fun computeSignature(blocks: List<TextBlock>, region: Rect?): Int {
            var h = blocks.size
            val first = blocks.firstOrNull()
            val last = blocks.lastOrNull()
            h = 31 * h + (first?.box?.hashCode() ?: 0)
            h = 31 * h + (last?.box?.hashCode() ?: 0)
            h = 31 * h + (first?.text?.hashCode() ?: 0)
            h = 31 * h + (region?.hashCode() ?: 0)
            return h
        }

        private fun inferColumns(viewW: Float): ColumnMetrics {
            val containerLeft = regionRect?.left?.toFloat() ?: 0f
            val containerRight = regionRect?.right?.toFloat() ?: viewW
            val containerSpan = max(1f, containerRight - containerLeft)
            val wide = ocrBlocks.filter { it.box.width() >= containerSpan * 0.52f }
                .ifEmpty {
                    ocrBlocks.sortedByDescending { it.box.width() }
                        .take(max(1, (ocrBlocks.size + 1) / 2))
                }
            val colLeft = median(wide.map { it.box.left.toFloat() })
            val colRight = median(wide.map { it.box.right.toFloat() })
            val colWidth = max(1f, colRight - colLeft)
            val bodyRefLineH = median(wide.map { it.avgLineHeightPx }).coerceAtLeast(sp(14f))
            return ColumnMetrics(colLeft, colRight, colWidth, bodyRefLineH)
        }

        private fun classifyRole(block: TextBlock, cols: ColumnMetrics): BlockRole {
            if (block.avgLineHeightPx >= cols.bodyRefLineH * 1.26f ||
                (block.avgLineHeightPx >= sp(28f) && block.text.length <= 140)
            ) {
                return BlockRole.HEADLINE
            }
            if (block.avgLineHeightPx <= cols.bodyRefLineH * 0.84f ||
                (block.lineCount == 1 && block.box.width() < cols.colWidth * 0.62f) ||
                (block.text.length < 26 && block.box.width() < cols.colWidth * 0.58f)
            ) {
                return BlockRole.CAPTION
            }
            return BlockRole.BODY
        }

        private fun initialTargetFontSize(block: TextBlock, role: BlockRole): Float {
            return if (useDarkCard) {
                val raw = block.avgLineHeightPx * 0.74f
                when (role) {
                    BlockRole.BODY -> raw.coerceIn(sp(16f), sp(20f)) * fontScale
                    BlockRole.HEADLINE -> raw.coerceIn(sp(21f), sp(27f)) * fontScale
                    BlockRole.CAPTION -> (block.avgLineHeightPx * 0.72f).coerceIn(sp(13f), sp(15f)) * fontScale
                }
            } else {
                val raw = block.avgLineHeightPx * 0.68f
                when (role) {
                    BlockRole.BODY -> raw.coerceIn(sp(15.5f), sp(19.5f)) * fontScale
                    BlockRole.HEADLINE -> raw.coerceIn(sp(20f), sp(26f)) * fontScale
                    BlockRole.CAPTION -> raw.coerceIn(sp(12.5f), sp(14.5f)) * fontScale
                }
            }
        }

        private fun minFontSize(role: BlockRole): Float = if (useDarkCard) {
            when (role) {
                BlockRole.BODY, BlockRole.HEADLINE -> sp(14.5f) * min(1f, fontScale)
                BlockRole.CAPTION -> sp(12.5f) * min(1f, fontScale)
            }
        } else {
            when (role) {
                BlockRole.BODY, BlockRole.HEADLINE -> sp(13.5f) * min(1f, fontScale)
                BlockRole.CAPTION -> sp(11.5f) * min(1f, fontScale)
            }
        }

        private fun rebuildRenderCards() {
            val viewW = width.toFloat()
            val viewH = height.toFloat()
            if (viewW <= 0f || viewH <= 0f || ocrBlocks.isEmpty()) {
                renderCards = emptyList()
                activeCardRects = emptyList()
                layoutDirty = false
                return
            }
            lastBuiltWidth = width
            val cols = inferColumns(viewW)
            val roles = ocrBlocks.map { classifyRole(it, cols) }

            data class DraftCard(
                val index: Int,
                val block: TextBlock,
                val role: BlockRole,
                val text: String,
                val left: Float,
                val right: Float,
                val top: Float,
                val layoutWidth: Int,
                val maxAllowedTextH: Float,
            )

            val drafts = mutableListOf<DraftCard>()
            val maxCardRight = max(safeMargin + 1f, viewW - safeMargin)

            for (i in ocrBlocks.indices) {
                val translated = translations.getOrNull(i)?.trim()
                if (translated.isNullOrEmpty()) continue
                val block = ocrBlocks[i]
                val role = roles[i]

                // 1) Finalize cardRect left/right FIRST so layoutWidth strictly matches it.
                val (cardLeft, cardRight) = when (role) {
                    BlockRole.BODY -> {
                        val l = (min(cols.colLeft, block.box.left.toFloat()) - padH)
                            .coerceIn(safeMargin, maxCardRight - 1f)
                        val r = (max(cols.colRight, block.box.right.toFloat()) + padH)
                            .coerceIn(l + 1f, maxCardRight)
                        l to r
                    }
                    BlockRole.HEADLINE -> {
                        if (block.box.width() >= cols.colWidth * 0.75f) {
                            val l = (min(cols.colLeft, block.box.left.toFloat()) - padH)
                                .coerceIn(safeMargin, maxCardRight - 1f)
                            val r = (max(cols.colRight, block.box.right.toFloat()) + padH)
                                .coerceIn(l + 1f, maxCardRight)
                            l to r
                        } else {
                            val minInner = min(cols.colWidth, 140f * density)
                            val l = (block.box.left.toFloat() - padH)
                                .coerceIn(safeMargin, maxCardRight - 1f)
                            val r = max(
                                block.box.right.toFloat() + padH,
                                l + minInner + padH * 2f,
                            ).coerceIn(l + 1f, maxCardRight)
                            l to r
                        }
                    }
                    BlockRole.CAPTION -> {
                        val l = (block.box.left.toFloat() - padH)
                            .coerceIn(safeMargin, maxCardRight - 1f)
                        val maxR = min(
                            maxCardRight,
                            max(block.box.right.toFloat() + padH, cols.colRight + padH),
                        ).coerceAtLeast(l + 1f)
                        val maxInner = max(1f, maxR - l - padH * 2f)
                        val measurePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                            typeface = normalTypeface
                            textSize = initialTargetFontSize(block, role)
                            letterSpacing = 0.01f
                            isFakeBoldText = useDarkCard && currentFont == OverlayFont.SERIF
                        }
                        val singleLineW = ceil(measurePaint.measureText(translated)) + 2f * density
                        val r = if (singleLineW < maxInner) {
                            (l + singleLineW + padH * 2f).coerceIn(l + 1f, maxR)
                        } else {
                            maxR
                        }
                        l to r
                    }
                }

                val layoutWidth = max(1, (cardRight - cardLeft - padH * 2f).toInt())
                val initTop = (block.box.top.toFloat() - padV * 0.5f).coerceAtLeast(4f * density)

                var nextTop = Float.MAX_VALUE
                for (j in i + 1 until ocrBlocks.size) {
                    val other = ocrBlocks[j]
                    val horizOverlap = min(cardRight, other.box.right.toFloat()) -
                        max(cardLeft, other.box.left.toFloat())
                    if (horizOverlap > 12f * density && other.box.top > block.box.top + 8) {
                        nextTop = (other.box.top.toFloat() - padV * 0.5f)
                        break
                    }
                }
                val naturalCap = block.box.height().toFloat() * (if (useDarkCard) 1.24f else 1.14f)
                val heightCapByNeighbor = if (nextTop < Float.MAX_VALUE) {
                    max(block.avgLineHeightPx * 0.9f, nextTop - minGap - initTop - padV * 2f)
                } else {
                    Float.MAX_VALUE
                }
                val maxAllowedTextH = min(naturalCap, heightCapByNeighbor)

                drafts.add(
                    DraftCard(
                        index = i,
                        block = block,
                        role = role,
                        text = translated,
                        left = cardLeft,
                        right = cardRight,
                        top = initTop,
                        layoutWidth = layoutWidth,
                        maxAllowedTextH = maxAllowedTextH,
                    )
                )
            }

            drafts.sortBy { it.top }

            // 2) Build/reuse StaticLayouts incrementally and resolve vertical collisions.
            val built = mutableListOf<RenderCard>()
            val rectSnapshot = mutableListOf<Rect>()
            for (d in drafts) {
                val maxHInt = if (d.maxAllowedTextH < Float.MAX_VALUE) d.maxAllowedTextH.toInt() else Int.MAX_VALUE
                val key = LayoutKey(
                    text = d.text,
                    layoutWidth = d.layoutWidth,
                    role = d.role,
                    fontScale = fontScale,
                    font = currentFont,
                    maxAllowedTextH = maxHInt,
                    textColor = currentTextColor,
                    useDarkCard = useDarkCard,
                )
                var cached = layoutCache[d.index]
                if (cached == null || cached.key != key) {
                    val startSize = initialTargetFontSize(d.block, d.role)
                    val floorSize = minFontSize(d.role)
                    cached = buildLayoutEntry(key, startSize, floorSize, d.maxAllowedTextH)
                    layoutCache[d.index] = cached
                }

                // Collision only against horizontally overlapping cards, so
                // side-by-side columns are not cascaded down the screen.
                var top = d.top
                for (placed in built) {
                    val horizOverlap = min(d.right, placed.rect.right) - max(d.left, placed.rect.left)
                    if (horizOverlap > 0f) {
                        top = max(top, placed.rect.bottom + minGap)
                    }
                }
                var finalLayout = cached.layout
                var cardH = max(d.block.box.height().toFloat(), finalLayout.height + padV * 2f)
                if (top + cardH > viewH) {
                    val remainingH = viewH - top - padV * 2f
                    if (remainingH > sp(12f) * 1.4f) {
                        val emergencyFloor = sp(12f) * min(1f, fontScale)
                        val shrunk = buildLayoutEntry(
                            key = key,
                            startSize = cached.textSizePx,
                            floorSize = emergencyFloor,
                            maxTextH = remainingH,
                        )
                        finalLayout = shrunk.layout
                        cardH = finalLayout.height + padV * 2f
                    }
                }
                val rect = RectF(d.left, top, d.right, top + cardH)
                built.add(RenderCard(d.index, rect, finalLayout, padH, padV))
            }

            val loc = IntArray(2)
            if (isAttachedToWindow) {
                getLocationOnScreen(loc)
            }
            val maskPad = (FrameDetectConfig.CARD_MASK_PADDING_DP * density).toInt()
            for (card in built) {
                val r = card.rect
                rectSnapshot.add(
                    Rect(
                        r.left.toInt() + loc[0] - maskPad,
                        r.top.toInt() + loc[1] - maskPad,
                        r.right.toInt() + loc[0] + maskPad,
                        r.bottom.toInt() + loc[1] + maskPad,
                    )
                )
            }

            renderCards = built
            activeCardRects = rectSnapshot
            layoutDirty = false
        }

        private fun buildLayoutEntry(
            key: LayoutKey,
            startSize: Float,
            floorSize: Float,
            maxTextH: Float,
        ): CachedLayout {
            val tf = if (key.role == BlockRole.HEADLINE) boldTypeface else normalTypeface
            val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
                isSubpixelText = true
                typeface = tf
                color = key.textColor
                letterSpacing = 0.01f
                if (key.useDarkCard) {
                    isFakeBoldText = (key.font == OverlayFont.SERIF && key.role != BlockRole.HEADLINE)
                    setShadowLayer(2.5f * density, 0f, 1f * density, Color.BLACK)
                }
            }
            var textSize = max(floorSize, startSize)
            while (true) {
                paint.textSize = textSize
                val fm = paint.fontMetrics
                val nativeLineH = (fm.descent - fm.ascent).coerceAtLeast(textSize)
                val targetLineH = textSize * 1.34f
                val extraLineSpace = targetLineH - nativeLineH
                val layout = StaticLayout.Builder
                    .obtain(key.text, 0, key.text.length, paint, key.layoutWidth)
                    .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                    .setLineSpacing(extraLineSpace, 1.0f)
                    .setIncludePad(false)
                    .setUseLineSpacingFromFallbacks(false)
                    .build()
                if (layout.height <= maxTextH || textSize <= floorSize + 0.25f) {
                    return CachedLayout(key, layout, paint, textSize)
                }
                textSize = max(floorSize, textSize * 0.94f)
            }
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (layoutDirty && ocrBlocks.isNotEmpty() && width > 0 && height > 0) {
                rebuildRenderCards()
            }
            if (currentScrim != ScrimLevel.NONE) {
                canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), scrimPaint)
            }
            val outerExpand = 1.6f * density
            val innerExpand = 0.8f * density
            val outerDrop = 2.0f * density
            val innerDrop = 1.0f * density
            val accentW = 2.5f * density
            val accentInsetX = 4.5f * density
            val accentInsetY = 9f * density
            for (card in renderCards) {
                val r = card.rect
                // Subtle hardware-accelerated 2-pass drop shadow (Gaminik-style crisp in-place card)
                shadowRect.set(
                    r.left - outerExpand,
                    r.top + outerDrop * 0.4f,
                    r.right + outerExpand,
                    r.bottom + outerDrop,
                )
                canvas.drawRoundRect(shadowRect, cardRadius + outerExpand, cardRadius + outerExpand, shadowOuterPaint)
                shadowRect.set(
                    r.left - innerExpand,
                    r.top + innerDrop * 0.3f,
                    r.right + innerExpand,
                    r.bottom + innerDrop,
                )
                canvas.drawRoundRect(shadowRect, cardRadius + innerExpand, cardRadius + innerExpand, shadowInnerPaint)

                canvas.drawRoundRect(r, cardRadius, cardRadius, bgPaint)
                canvas.drawRoundRect(r, cardRadius, cardRadius, borderPaint)

                if (card.layout.lineCount >= 2 && r.height() > accentInsetY * 2f + 6f * density) {
                    accentRect.set(
                        r.left + accentInsetX,
                        r.top + accentInsetY,
                        r.left + accentInsetX + accentW,
                        r.bottom - accentInsetY,
                    )
                    canvas.drawRoundRect(accentRect, accentW * 0.5f, accentW * 0.5f, accentPaint)
                }

                val textTop = r.top + max(card.padV, (r.height() - card.layout.height) * 0.48f)
                canvas.save()
                canvas.translate(r.left + card.padH, textTop)
                card.layout.draw(canvas)
                canvas.restore()
            }
            regionRect?.let { r -> drawRegionBrackets(canvas, r) }
        }

        private fun drawRegionBrackets(canvas: Canvas, r: Rect) {
            val out = 3f * density
            val len = 12f * density
            val left = (r.left - out).coerceAtLeast(1f)
            val top = (r.top - out).coerceAtLeast(1f)
            val right = (r.right + out).coerceAtMost(width - 1f)
            val bottom = (r.bottom + out).coerceAtMost(height - 1f)
            canvas.drawLine(left, top, left + len, top, cornerPaint)
            canvas.drawLine(left, top, left, top + len, cornerPaint)
            canvas.drawLine(right, top, right - len, top, cornerPaint)
            canvas.drawLine(right, top, right, top + len, cornerPaint)
            canvas.drawLine(left, bottom, left + len, bottom, cornerPaint)
            canvas.drawLine(left, bottom, left, bottom - len, cornerPaint)
            canvas.drawLine(right, bottom, right - len, bottom, cornerPaint)
            canvas.drawLine(right, bottom, right, bottom - len, cornerPaint)
        }

        private fun median(values: List<Float>): Float {
            if (values.isEmpty()) return 0f
            val sorted = values.sorted()
            val mid = sorted.size / 2
            return if (sorted.size % 2 == 1) {
                sorted[mid]
            } else {
                (sorted[mid - 1] + sorted[mid]) * 0.5f
            }
        }
    }

    companion object {
        fun overlayType(): Int =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
            } else {
                @Suppress("DEPRECATION")
                WindowManager.LayoutParams.TYPE_PHONE
            }
    }
}
