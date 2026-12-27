package com.screentranslator.app

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Centralized thresholds and timings for screen change detection, settle logic,
 * overlay masking, and state transitions.
 */
object FrameDetectConfig {
    const val POLL_INTERVAL_MS = 100L
    const val STARTUP_GRACE_MS = 1500L
    const val DEFAULT_STABLE_DELAY_MS = 350L
    const val MIN_STABLE_DELAY_MS = 150L
    const val MAX_STABLE_DELAY_MS = 2000L

    const val PIXEL_CHANNEL_THRESHOLD = 24
    const val SETTLE_CHANGE_THRESHOLD = 0.03
    const val ADJACENT_STILL_THRESHOLD = 0.02
    const val ADJACENT_STILL_FRAMES = 1
    const val RETRANSLATE_MIN_DIFF = 0.08

    const val SHOWING_SUSTAINED_DIFF_THRESHOLD = 0.12
    const val SHOWING_SUSTAINED_POLLS = 3
    const val SHOWING_OVERRIDE_DIFF_THRESHOLD = 0.25
    const val SHOWING_OVERRIDE_POLLS = 2

    const val MIN_SHOW_DURATION_MS = 900L
    const val MAX_SHOW_EXTENSION_MS = 6000L
    const val UPDATE_SUPPRESSION_MS = 600L
    const val OVERLAY_HIDE_SETTLE_MS = 280L

    const val MIN_UNMASKED_RATIO = 0.15
    const val VERTICAL_SHIFT_MIN_ROWS = 2
    const val VERTICAL_SHIFT_MAX_ROWS = 12
    const val VERTICAL_SHIFT_MIN_RAW_DIFF = 0.05
    const val VERTICAL_SHIFT_IMPROVEMENT_RATIO = 0.5
    const val VERTICAL_SHIFT_MIN_PAIRS = 60

    const val CARD_MASK_PADDING_DP = 4f
    const val BALL_MASK_PADDING_DP = 6f
    const val HEARTBEAT_INTERVAL_MS = 1000L
    const val TRANSLATE_WATCHDOG_MS = 45_000L
}

enum class CaptureState {
    IDLE,
    SETTLING,
    TRANSLATING,
    SHOWING,
}

data class IntRect(
    val left: Int,
    val top: Int,
    val right: Int,
    val bottom: Int,
) {
    fun contains(x: Int, y: Int): Boolean = x in left until right && y in top until bottom
}

/**
 * Analytic linear alpha-blend description of the full-screen scrim drawn by
 * OverlayController. Applying this to the pre-overlay raw baseline lets us
 * keep the pre-overlay raw frame as the sole comparison baseline even when
 * MEDIUM or STRONG scrim is enabled.
 */
data class ScrimBlend(
    val windowAlpha: Float = 0f,
    val scrimArgb: Int = 0,
) {
    val effectiveAlpha: Float =
        (windowAlpha * ((scrimArgb ushr 24) and 0xff) / 255f).coerceIn(0f, 1f)

    val isActive: Boolean = effectiveAlpha > 0.005f

    private val scrimR: Float = ((scrimArgb ushr 16) and 0xff).toFloat()
    private val scrimG: Float = ((scrimArgb ushr 8) and 0xff).toFloat()
    private val scrimB: Float = (scrimArgb and 0xff).toFloat()
    private val invAlpha: Float = 1f - effectiveAlpha

    fun applyToPixel(argb: Int): Int {
        if (!isActive) return argb
        val a = argb and 0xff000000.toInt()
        val r = (((argb ushr 16) and 0xff) * invAlpha + scrimR * effectiveAlpha).roundToInt().coerceIn(0, 255)
        val g = (((argb ushr 8) and 0xff) * invAlpha + scrimG * effectiveAlpha).roundToInt().coerceIn(0, 255)
        val b = ((argb and 0xff) * invAlpha + scrimB * effectiveAlpha).roundToInt().coerceIn(0, 255)
        return a or (r shl 16) or (g shl 8) or b
    }
}

/**
 * Coarse screen grid sampled directly from the Image plane without allocating
 * any Bitmap. Pixels are packed as canonical `0xAARRGGBB`.
 */
class SampledGrid(
    val pixels: IntArray,
    val rows: Int,
    val cols: Int,
    val xs: IntArray,
    val ys: IntArray,
)

data class MaskedComparison(
    val unmaskedDiff: Double,
    val unmaskedRatio: Double,
    val scrollDetected: Boolean,
    val shiftRows: Int,
    val shiftedDiff: Double,
)

sealed class FrameAction {
    object None : FrameAction()
    object StartAutoTranslate : FrameAction()
    object HideOverlayAndCancel : FrameAction()
    object CancelTranslation : FrameAction()
}

object GridComparator {
    fun channelDiff(p: Int, q: Int): Int {
        if (p == q) return 0
        return maxOf(
            abs(((p ushr 24) and 0xff) - ((q ushr 24) and 0xff)),
            abs(((p ushr 16) and 0xff) - ((q ushr 16) and 0xff)),
            abs(((p ushr 8) and 0xff) - ((q ushr 8) and 0xff)),
            abs((p and 0xff) - (q and 0xff)),
        )
    }

    fun maskedDiff(
        base: SampledGrid?,
        curr: SampledGrid,
        excludedRects: List<IntRect>,
        pixelThreshold: Int = FrameDetectConfig.PIXEL_CHANNEL_THRESHOLD,
    ): Double {
        if (base == null || base.rows != curr.rows || base.cols != curr.cols || curr.pixels.isEmpty()) {
            return 1.0
        }
        val rows = curr.rows
        val cols = curr.cols
        val hasExcl = excludedRects.isNotEmpty()
        var unmaskedTotal = 0
        var changed = 0
        for (r in 0 until rows) {
            val y = curr.ys[r]
            val rowOff = r * cols
            for (c in 0 until cols) {
                if (hasExcl && isExcluded(curr.xs[c], y, excludedRects)) continue
                unmaskedTotal++
                val idx = rowOff + c
                if (channelDiff(base.pixels[idx], curr.pixels[idx]) > pixelThreshold) {
                    changed++
                }
            }
        }
        if (unmaskedTotal == 0) return 0.0
        return changed.toDouble() / unmaskedTotal
    }

    fun compareForShowing(
        preOverlayBase: SampledGrid?,
        curr: SampledGrid,
        cardAndBallRects: List<IntRect>,
        ballOnlyRects: List<IntRect>,
        scrimBlend: ScrimBlend,
        detectShift: Boolean,
        pixelThreshold: Int = FrameDetectConfig.PIXEL_CHANNEL_THRESHOLD,
    ): MaskedComparison {
        if (preOverlayBase == null ||
            preOverlayBase.rows != curr.rows ||
            preOverlayBase.cols != curr.cols ||
            curr.pixels.isEmpty()
        ) {
            return MaskedComparison(-1.0, 0.0, false, 0, 1.0)
        }
        val rows = curr.rows
        val cols = curr.cols
        val total = rows * cols
        if (total == 0) return MaskedComparison(-1.0, 0.0, false, 0, 1.0)

        val currMasked = BooleanArray(total)
        val baseMasked = BooleanArray(total)
        val hasCardAndBall = cardAndBallRects.isNotEmpty()
        val hasBall = ballOnlyRects.isNotEmpty()

        var unmaskedTotal = 0
        var unmaskedChanged = 0
        for (r in 0 until rows) {
            val y = curr.ys[r]
            val rowOff = r * cols
            for (c in 0 until cols) {
                val x = curr.xs[c]
                val idx = rowOff + c
                val cMask = hasCardAndBall && isExcluded(x, y, cardAndBallRects)
                val bMask = hasBall && isExcluded(x, y, ballOnlyRects)
                currMasked[idx] = cMask
                baseMasked[idx] = bMask
                if (!cMask) {
                    unmaskedTotal++
                    val expected = scrimBlend.applyToPixel(preOverlayBase.pixels[idx])
                    if (channelDiff(expected, curr.pixels[idx]) > pixelThreshold) {
                        unmaskedChanged++
                    }
                }
            }
        }

        val unmaskedRatio = unmaskedTotal.toDouble() / total
        // Dense full-screen cards can mask >85% of samples. Returning "unknown"
        // there would disable hide detection forever (overlay stuck over a
        // scrolled page), so only bail out when almost no samples remain;
        // sustained-poll + min-show/suppression gates absorb the extra noise.
        if (unmaskedTotal < 40) {
            return MaskedComparison(-1.0, unmaskedRatio, false, 0, 1.0)
        }

        val unshiftedDiff = unmaskedChanged.toDouble() / unmaskedTotal
        if (!detectShift || unshiftedDiff < FrameDetectConfig.VERTICAL_SHIFT_MIN_RAW_DIFF) {
            return MaskedComparison(unshiftedDiff, unmaskedRatio, false, 0, unshiftedDiff)
        }

        val minPairs = maxOf(FrameDetectConfig.VERTICAL_SHIFT_MIN_PAIRS, (total * 0.10).toInt())
        var bestShiftedDiff = unshiftedDiff
        var bestShift = 0

        for (shift in -FrameDetectConfig.VERTICAL_SHIFT_MAX_ROWS..FrameDetectConfig.VERTICAL_SHIFT_MAX_ROWS) {
            if (abs(shift) < FrameDetectConfig.VERTICAL_SHIFT_MIN_ROWS) continue
            val rStart = maxOf(0, -shift)
            val rEnd = minOf(rows, rows - shift)
            if (rStart >= rEnd) continue

            var pairs = 0
            var changed = 0
            for (r in rStart until rEnd) {
                val baseOff = r * cols
                val currOff = (r + shift) * cols
                for (c in 0 until cols) {
                    val bIdx = baseOff + c
                    val cIdx = currOff + c
                    if (baseMasked[bIdx] || currMasked[cIdx]) continue
                    pairs++
                    val expected = scrimBlend.applyToPixel(preOverlayBase.pixels[bIdx])
                    if (channelDiff(expected, curr.pixels[cIdx]) > pixelThreshold) {
                        changed++
                    }
                }
            }
            if (pairs >= minPairs) {
                val d = changed.toDouble() / pairs
                if (d < bestShiftedDiff) {
                    bestShiftedDiff = d
                    bestShift = shift
                }
            }
        }

        val scrollDetected = bestShift != 0 &&
            bestShiftedDiff < unshiftedDiff * FrameDetectConfig.VERTICAL_SHIFT_IMPROVEMENT_RATIO
        return MaskedComparison(
            unmaskedDiff = unshiftedDiff,
            unmaskedRatio = unmaskedRatio,
            scrollDetected = scrollDetected,
            shiftRows = if (scrollDetected) bestShift else 0,
            shiftedDiff = bestShiftedDiff,
        )
    }

    private fun isExcluded(x: Int, y: Int, rects: List<IntRect>): Boolean {
        for (i in rects.indices) {
            if (rects[i].contains(x, y)) return true
        }
        return false
    }
}

/**
 * Centralized 4-state machine breaking the self-capture feedback loop:
 * - IDLE: no overlay shown; watches for change against last translated frame.
 * - SETTLING: change detected; waits for stableDelayMs + 3 adjacent still frames
 *   + >0.08 diff vs last translated raw baseline.
 * - TRANSLATING: OCR/API in progress; cancels only on real scroll shift or
 *   sustained high diff.
 * - SHOWING: overlay visible; masks card + ball rects against the pre-overlay
 *   raw baseline (with analytic scrim compensation), enforces minShow + update
 *   suppression, and exits only on sustained large diff or true vertical scroll.
 */
class FrameStateMachine(private val log: (String) -> Unit) {
    private val lock = Any()

    private var state: CaptureState = CaptureState.IDLE
    private var activeToken: Long = 0L

    private var preOverlayGrid: SampledGrid? = null
    private var lastTranslatedRawGrid: SampledGrid? = null
    private var prevFrameGrid: SampledGrid? = null
    private var settleAnchorGrid: SampledGrid? = null

    private var graceUntilMs: Long = 0L
    private var overlayHidingUntilMs: Long = 0L
    private var lastLargeChangeMs: Long = 0L
    private var consecutiveStillAdjacentFrames: Int = 0

    private var firstShowMs: Long = 0L
    private var lastCardUpdateMs: Long = 0L
    private var minShowUntilMs: Long = 0L
    private var suppressUntilMs: Long = 0L
    private var sustainedHighDiffCount: Int = 0
    private var majorOverrideCount: Int = 0
    private var lastHeartbeatMs: Long = 0L

    val currentState: CaptureState
        get() = synchronized(lock) { state }

    fun onServiceStarted(nowMs: Long) = synchronized(lock) {
        clearAllLocked()
        graceUntilMs = nowMs + FrameDetectConfig.STARTUP_GRACE_MS
        transitionToLocked(CaptureState.IDLE, "service_started", forceLog = true)
    }

    fun onServiceStopped(nowMs: Long) = synchronized(lock) {
        clearAllLocked()
        transitionToLocked(CaptureState.IDLE, "service_stopped", forceLog = true)
    }

    fun onRegionChanged(hasRegion: Boolean, nowMs: Long) = synchronized(lock) {
        val wasShowing = state == CaptureState.SHOWING
        activeToken = 0L
        preOverlayGrid = null
        lastTranslatedRawGrid = null
        prevFrameGrid = null
        settleAnchorGrid = null
        lastLargeChangeMs = nowMs
        consecutiveStillAdjacentFrames = 0
        sustainedHighDiffCount = 0
        majorOverrideCount = 0
        firstShowMs = 0L
        lastCardUpdateMs = 0L
        minShowUntilMs = 0L
        suppressUntilMs = 0L
        overlayHidingUntilMs = if (wasShowing) nowMs + FrameDetectConfig.OVERLAY_HIDE_SETTLE_MS else 0L
        transitionToLocked(
            CaptureState.IDLE,
            if (hasRegion) "region_locked" else "region_cleared",
            forceLog = true,
        )
    }

    /** Returns true if caller should hide the overlay and cancel active translation. */
    fun onAutoModeChanged(enabled: Boolean, nowMs: Long): Boolean = synchronized(lock) {
        if (!enabled) {
            val wasActive = state == CaptureState.SHOWING || state == CaptureState.TRANSLATING
            activeToken = 0L
            sustainedHighDiffCount = 0
            majorOverrideCount = 0
            firstShowMs = 0L
            lastCardUpdateMs = 0L
            minShowUntilMs = 0L
            suppressUntilMs = 0L
            if (wasActive) {
                overlayHidingUntilMs = nowMs + FrameDetectConfig.OVERLAY_HIDE_SETTLE_MS
            }
            transitionToLocked(CaptureState.IDLE, "auto_disabled", forceLog = true)
            true
        } else {
            lastTranslatedRawGrid = null
            settleAnchorGrid = null
            consecutiveStillAdjacentFrames = 0
            sustainedHighDiffCount = 0
            majorOverrideCount = 0
            if (state == CaptureState.IDLE || state == CaptureState.SETTLING) {
                transitionToLocked(CaptureState.IDLE, "auto_enabled", forceLog = true)
            }
            false
        }
    }

    fun onManualHide(nowMs: Long) = synchronized(lock) {
        if (preOverlayGrid != null) {
            lastTranslatedRawGrid = preOverlayGrid
        } else if (prevFrameGrid != null) {
            lastTranslatedRawGrid = prevFrameGrid
        }
        activeToken = 0L
        overlayHidingUntilMs = nowMs + FrameDetectConfig.OVERLAY_HIDE_SETTLE_MS
        sustainedHighDiffCount = 0
        majorOverrideCount = 0
        consecutiveStillAdjacentFrames = 0
        firstShowMs = 0L
        lastCardUpdateMs = 0L
        minShowUntilMs = 0L
        suppressUntilMs = 0L
        transitionToLocked(CaptureState.IDLE, "manual_hide", forceLog = true)
    }

    fun onManualPrepare(nowMs: Long) = synchronized(lock) {
        activeToken = 0L
        overlayHidingUntilMs = nowMs + FrameDetectConfig.OVERLAY_HIDE_SETTLE_MS
        sustainedHighDiffCount = 0
        majorOverrideCount = 0
        consecutiveStillAdjacentFrames = 0
        firstShowMs = 0L
        lastCardUpdateMs = 0L
        minShowUntilMs = 0L
        suppressUntilMs = 0L
        transitionToLocked(CaptureState.IDLE, "manual_prepare", forceLog = true)
    }

    fun onManualTranslateStarted(token: Long, rawGrid: SampledGrid?, nowMs: Long) = synchronized(lock) {
        activeToken = token
        preOverlayGrid = rawGrid
        if (rawGrid != null) {
            prevFrameGrid = rawGrid
        }
        sustainedHighDiffCount = 0
        majorOverrideCount = 0
        consecutiveStillAdjacentFrames = 0
        lastLargeChangeMs = nowMs
        transitionToLocked(CaptureState.TRANSLATING, "manual", forceLog = true)
    }

    fun onAutoTranslateTokenAssigned(token: Long) = synchronized(lock) {
        if (state == CaptureState.TRANSLATING) {
            activeToken = token
        }
    }

    /**
     * Validates and registers a streaming or initial overlay draw. Returns false
     * when the token is stale or the state machine has already moved on.
     */
    fun onTranslationStageShown(token: Long, nowMs: Long): Boolean = synchronized(lock) {
        if (token != activeToken || (state != CaptureState.TRANSLATING && state != CaptureState.SHOWING)) {
            return false
        }
        if (state == CaptureState.TRANSLATING) {
            firstShowMs = nowMs
            lastCardUpdateMs = nowMs
            minShowUntilMs = nowMs + FrameDetectConfig.MIN_SHOW_DURATION_MS
            suppressUntilMs = nowMs + FrameDetectConfig.UPDATE_SUPPRESSION_MS
            sustainedHighDiffCount = 0
            majorOverrideCount = 0
            lastHeartbeatMs = 0L
            transitionToLocked(CaptureState.SHOWING, "first_stage_shown")
        } else {
            lastCardUpdateMs = nowMs
            minShowUntilMs = minOf(
                firstShowMs + FrameDetectConfig.MAX_SHOW_EXTENSION_MS,
                nowMs + FrameDetectConfig.MIN_SHOW_DURATION_MS,
            )
            suppressUntilMs = maxOf(suppressUntilMs, nowMs + FrameDetectConfig.UPDATE_SUPPRESSION_MS)
            sustainedHighDiffCount = 0
        }
        true
    }

    fun onOverlayThemeRedraw(nowMs: Long) = synchronized(lock) {
        if (state == CaptureState.SHOWING) {
            lastCardUpdateMs = nowMs
            suppressUntilMs = maxOf(suppressUntilMs, nowMs + FrameDetectConfig.UPDATE_SUPPRESSION_MS)
            sustainedHighDiffCount = 0
        }
    }

    fun onTranslationFinished(token: Long, reason: String) = synchronized(lock) {
        if (token != 0L && token != activeToken) return
        if (state == CaptureState.TRANSLATING) {
            lastTranslatedRawGrid = preOverlayGrid
            activeToken = 0L
            transitionToLocked(CaptureState.IDLE, reason)
        }
    }

    fun onWatchdogTimeout(token: Long): Boolean = synchronized(lock) {
        if (token == activeToken && state == CaptureState.TRANSLATING) {
            activeToken = 0L
            transitionToLocked(CaptureState.IDLE, "watchdog")
            return true
        }
        false
    }

    fun onFrame(
        grid: SampledGrid,
        nowMs: Long,
        autoEnabled: Boolean,
        isSelfForeground: Boolean,
        stableDelayMs: Long,
        cardRects: List<IntRect>,
        ballRects: List<IntRect>,
        scrimBlend: ScrimBlend,
    ): FrameAction = synchronized(lock) {
        // Grace window (startup) and brief overlay fade-out settle window.
        if (nowMs < graceUntilMs) {
            if (state == CaptureState.IDLE || state == CaptureState.SETTLING) {
                prevFrameGrid = grid
                lastTranslatedRawGrid = grid
                settleAnchorGrid = grid
                lastLargeChangeMs = nowMs
                consecutiveStillAdjacentFrames = 0
                return FrameAction.None
            }
        }
        if (nowMs < overlayHidingUntilMs) {
            if (state == CaptureState.IDLE || state == CaptureState.SETTLING) {
                prevFrameGrid = grid
                settleAnchorGrid = grid
                lastLargeChangeMs = nowMs
                consecutiveStillAdjacentFrames = 0
                return FrameAction.None
            }
        }

        return when (state) {
            CaptureState.IDLE -> handleIdleLocked(grid, nowMs, autoEnabled, isSelfForeground, ballRects)
            CaptureState.SETTLING -> handleSettlingLocked(
                grid, nowMs, autoEnabled, isSelfForeground, stableDelayMs, ballRects,
            )
            CaptureState.TRANSLATING -> handleTranslatingLocked(grid, nowMs, autoEnabled, ballRects)
            CaptureState.SHOWING -> handleShowingLocked(
                grid, nowMs, autoEnabled, cardRects, ballRects, scrimBlend,
            )
        }
    }

    private fun handleIdleLocked(
        grid: SampledGrid,
        nowMs: Long,
        autoEnabled: Boolean,
        isSelfForeground: Boolean,
        ballRects: List<IntRect>,
    ): FrameAction {
        val prev = prevFrameGrid
        prevFrameGrid = grid
        if (!autoEnabled || isSelfForeground) return FrameAction.None

        val diffFromPrev = if (prev != null) {
            GridComparator.maskedDiff(prev, grid, ballRects)
        } else {
            0.0
        }
        val diffFromLast = if (lastTranslatedRawGrid != null) {
            GridComparator.maskedDiff(lastTranslatedRawGrid, grid, ballRects)
        } else {
            1.0
        }
        if (lastTranslatedRawGrid == null ||
            diffFromPrev > FrameDetectConfig.SETTLE_CHANGE_THRESHOLD ||
            diffFromLast > FrameDetectConfig.RETRANSLATE_MIN_DIFF
        ) {
            settleAnchorGrid = grid
            lastLargeChangeMs = nowMs
            consecutiveStillAdjacentFrames = 0
            val reason = if (lastTranslatedRawGrid == null) "baseline_missing" else "change_detected"
            transitionToLocked(CaptureState.SETTLING, reason, diff = maxOf(diffFromPrev, diffFromLast))
        }
        return FrameAction.None
    }

    private fun handleSettlingLocked(
        grid: SampledGrid,
        nowMs: Long,
        autoEnabled: Boolean,
        isSelfForeground: Boolean,
        stableDelayMs: Long,
        ballRects: List<IntRect>,
    ): FrameAction {
        val prev = prevFrameGrid
        prevFrameGrid = grid
        if (!autoEnabled) {
            transitionToLocked(CaptureState.IDLE, "auto_disabled")
            return FrameAction.None
        }
        if (isSelfForeground) {
            settleAnchorGrid = grid
            lastLargeChangeMs = nowMs
            consecutiveStillAdjacentFrames = 0
            return FrameAction.None
        }

        val adjDiff = GridComparator.maskedDiff(prev, grid, ballRects)
        // Anchor diff must not reset the settle timer: inertial-scroll decay and
        // lazy-loaded images keep cumulative diff > threshold and would restart
        // the delay forever. Only adjacent-frame change resets it.
        if (adjDiff > FrameDetectConfig.SETTLE_CHANGE_THRESHOLD) {
            settleAnchorGrid = grid
            lastLargeChangeMs = nowMs
            consecutiveStillAdjacentFrames = 0
            return FrameAction.None
        }

        if (adjDiff < FrameDetectConfig.ADJACENT_STILL_THRESHOLD) {
            consecutiveStillAdjacentFrames++
        } else {
            consecutiveStillAdjacentFrames = 0
        }

        val clampedDelay = stableDelayMs.coerceIn(
            FrameDetectConfig.MIN_STABLE_DELAY_MS,
            FrameDetectConfig.MAX_STABLE_DELAY_MS,
        )
        if (nowMs - lastLargeChangeMs >= clampedDelay &&
            consecutiveStillAdjacentFrames >= FrameDetectConfig.ADJACENT_STILL_FRAMES
        ) {
            val diffFromLast = if (lastTranslatedRawGrid != null) {
                GridComparator.maskedDiff(lastTranslatedRawGrid, grid, ballRects)
            } else {
                1.0
            }
            if (lastTranslatedRawGrid == null ||
                diffFromLast > FrameDetectConfig.RETRANSLATE_MIN_DIFF
            ) {
                preOverlayGrid = grid
                sustainedHighDiffCount = 0
                majorOverrideCount = 0
                transitionToLocked(CaptureState.TRANSLATING, "settled", diff = diffFromLast)
                return FrameAction.StartAutoTranslate
            } else {
                transitionToLocked(CaptureState.IDLE, "same_as_last_translated", diff = diffFromLast)
                return FrameAction.None
            }
        }
        return FrameAction.None
    }

    private fun handleTranslatingLocked(
        grid: SampledGrid,
        nowMs: Long,
        autoEnabled: Boolean,
        ballRects: List<IntRect>,
    ): FrameAction {
        prevFrameGrid = grid
        val comp = GridComparator.compareForShowing(
            preOverlayBase = preOverlayGrid,
            curr = grid,
            cardAndBallRects = ballRects,
            ballOnlyRects = ballRects,
            scrimBlend = ScrimBlend(),
            detectShift = true,
        )
        if (comp.unmaskedDiff >= 0.0) {
            if (comp.scrollDetected) {
                activeToken = 0L
                sustainedHighDiffCount = 0
                majorOverrideCount = 0
                settleAnchorGrid = grid
                lastLargeChangeMs = nowMs
                consecutiveStillAdjacentFrames = 0
                transitionToLocked(
                    if (autoEnabled) CaptureState.SETTLING else CaptureState.IDLE,
                    "scroll_shift",
                    diff = comp.unmaskedDiff,
                    shiftRows = comp.shiftRows,
                )
                return FrameAction.CancelTranslation
            }
            if (comp.unmaskedDiff > FrameDetectConfig.SHOWING_SUSTAINED_DIFF_THRESHOLD) {
                sustainedHighDiffCount++
                if (sustainedHighDiffCount >= FrameDetectConfig.SHOWING_SUSTAINED_POLLS) {
                    activeToken = 0L
                    sustainedHighDiffCount = 0
                    majorOverrideCount = 0
                    settleAnchorGrid = grid
                    lastLargeChangeMs = nowMs
                    consecutiveStillAdjacentFrames = 0
                    transitionToLocked(
                        if (autoEnabled) CaptureState.SETTLING else CaptureState.IDLE,
                        "sustained_diff",
                        diff = comp.unmaskedDiff,
                    )
                    return FrameAction.CancelTranslation
                }
            } else {
                sustainedHighDiffCount = 0
            }
        }
        return FrameAction.None
    }

    private fun handleShowingLocked(
        grid: SampledGrid,
        nowMs: Long,
        autoEnabled: Boolean,
        cardRects: List<IntRect>,
        ballRects: List<IntRect>,
        scrimBlend: ScrimBlend,
    ): FrameAction {
        prevFrameGrid = grid
        val allMask = if (cardRects.isEmpty()) ballRects else cardRects + ballRects
        val inMinShow = nowMs < minShowUntilMs
        val inSuppress = nowMs < suppressUntilMs
        val comp = GridComparator.compareForShowing(
            preOverlayBase = preOverlayGrid,
            curr = grid,
            cardAndBallRects = allMask,
            ballOnlyRects = ballRects,
            scrimBlend = scrimBlend,
            detectShift = true,
        )

        if (nowMs - lastHeartbeatMs >= FrameDetectConfig.HEARTBEAT_INTERVAL_MS) {
            lastHeartbeatMs = nowMs
            val minLeft = maxOf(0L, minShowUntilMs - nowMs)
            val supLeft = maxOf(0L, suppressUntilMs - nowMs)
            val shownMs = nowMs - firstShowMs
            val unmaskedPct = (comp.unmaskedRatio * 100.0).roundToInt()
            log(
                "SHOWING heartbeat: unmaskedDiff=${fmtDiff(comp.unmaskedDiff)} " +
                    "unmaskedPct=${unmaskedPct}% shownMs=$shownMs " +
                    "minShowLeft=$minLeft suppressLeft=$supLeft " +
                    "shiftRows=${comp.shiftRows}",
            )
        }

        if (comp.unmaskedDiff < 0.0) {
            sustainedHighDiffCount = 0
            majorOverrideCount = 0
            return FrameAction.None
        }

        if (inMinShow || inSuppress) {
            if (comp.scrollDetected && comp.unmaskedDiff > 0.05) {
                hideFromShowingLocked(
                    reason = "scroll_shift_immediate",
                    diff = comp.unmaskedDiff,
                    shiftRows = comp.shiftRows,
                    nowMs = nowMs,
                    autoEnabled = autoEnabled,
                    grid = grid,
                )
                return FrameAction.HideOverlayAndCancel
            }
            if (comp.unmaskedDiff > FrameDetectConfig.SHOWING_OVERRIDE_DIFF_THRESHOLD) {
                if (comp.scrollDetected) {
                    hideFromShowingLocked(
                        reason = "scroll_shift_override",
                        diff = comp.unmaskedDiff,
                        shiftRows = comp.shiftRows,
                        nowMs = nowMs,
                        autoEnabled = autoEnabled,
                        grid = grid,
                    )
                    return FrameAction.HideOverlayAndCancel
                }
                majorOverrideCount++
                if (majorOverrideCount >= FrameDetectConfig.SHOWING_OVERRIDE_POLLS) {
                    hideFromShowingLocked(
                        reason = "major_change_override",
                        diff = comp.unmaskedDiff,
                        shiftRows = 0,
                        nowMs = nowMs,
                        autoEnabled = autoEnabled,
                        grid = grid,
                    )
                    return FrameAction.HideOverlayAndCancel
                }
            } else {
                majorOverrideCount = 0
                sustainedHighDiffCount = 0
            }
            return FrameAction.None
        }

        majorOverrideCount = 0
        if (comp.scrollDetected) {
            hideFromShowingLocked(
                reason = "scroll_shift",
                diff = comp.unmaskedDiff,
                shiftRows = comp.shiftRows,
                nowMs = nowMs,
                autoEnabled = autoEnabled,
                grid = grid,
            )
            return FrameAction.HideOverlayAndCancel
        }
        if (comp.unmaskedDiff > FrameDetectConfig.SHOWING_SUSTAINED_DIFF_THRESHOLD) {
            sustainedHighDiffCount++
            if (sustainedHighDiffCount >= FrameDetectConfig.SHOWING_SUSTAINED_POLLS) {
                hideFromShowingLocked(
                    reason = "sustained_diff",
                    diff = comp.unmaskedDiff,
                    shiftRows = 0,
                    nowMs = nowMs,
                    autoEnabled = autoEnabled,
                    grid = grid,
                )
                return FrameAction.HideOverlayAndCancel
            }
        } else {
            // Ignore single-frame spikes without resetting any timers.
            sustainedHighDiffCount = 0
        }
        return FrameAction.None
    }

    private fun hideFromShowingLocked(
        reason: String,
        diff: Double,
        shiftRows: Int,
        nowMs: Long,
        autoEnabled: Boolean,
        grid: SampledGrid,
    ) {
        lastTranslatedRawGrid = preOverlayGrid
        activeToken = 0L
        overlayHidingUntilMs = nowMs + FrameDetectConfig.OVERLAY_HIDE_SETTLE_MS
        sustainedHighDiffCount = 0
        majorOverrideCount = 0
        firstShowMs = 0L
        lastCardUpdateMs = 0L
        minShowUntilMs = 0L
        suppressUntilMs = 0L
        settleAnchorGrid = grid
        lastLargeChangeMs = nowMs
        consecutiveStillAdjacentFrames = 0
        transitionToLocked(
            next = if (autoEnabled) CaptureState.SETTLING else CaptureState.IDLE,
            reason = reason,
            diff = diff,
            shiftRows = shiftRows,
        )
    }

    private fun clearAllLocked() {
        activeToken = 0L
        preOverlayGrid = null
        lastTranslatedRawGrid = null
        prevFrameGrid = null
        settleAnchorGrid = null
        graceUntilMs = 0L
        overlayHidingUntilMs = 0L
        lastLargeChangeMs = 0L
        consecutiveStillAdjacentFrames = 0
        firstShowMs = 0L
        lastCardUpdateMs = 0L
        minShowUntilMs = 0L
        suppressUntilMs = 0L
        sustainedHighDiffCount = 0
        majorOverrideCount = 0
        lastHeartbeatMs = 0L
    }

    private fun transitionToLocked(
        next: CaptureState,
        reason: String,
        diff: Double = -1.0,
        shiftRows: Int = 0,
        forceLog: Boolean = false,
    ) {
        val old = state
        state = next
        if (old != next || forceLog) {
            log(
                "STATE: $old -> $next reason=$reason " +
                    "diff=${fmtDiff(diff)} shiftRows=$shiftRows",
            )
        }
    }

    private fun fmtDiff(value: Double): String =
        if (value < 0.0) "n/a" else String.format(java.util.Locale.US, "%.3f", value)
}
