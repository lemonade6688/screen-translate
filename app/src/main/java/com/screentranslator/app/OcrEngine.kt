package com.screentranslator.app

import android.graphics.Bitmap
import android.graphics.Rect
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.latin.TextRecognizerOptions
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlinx.coroutines.suspendCancellableCoroutine

/**
 * On-device Latin OCR via ML Kit (bundled model, works offline).
 * Returns paragraphs sorted top-to-bottom, with boxes in full-screen pixels
 * plus per-block lineCount and median line height for accurate overlay sizing.
 */
object OcrEngine {

    private val recognizer by lazy {
        TextRecognition.getClient(TextRecognizerOptions.DEFAULT_OPTIONS)
    }

    suspend fun recognize(bitmap: Bitmap, offsetX: Int = 0, offsetY: Int = 0): List<TextBlock> {
        val image = InputImage.fromBitmap(bitmap, 0)
        val result = suspendCancellableCoroutine { cont ->
            recognizer.process(image)
                .addOnSuccessListener { text -> if (cont.isActive) cont.resume(text) }
                .addOnFailureListener { e -> if (cont.isActive) cont.resumeWithException(e) }
        }
        val blocks = mutableListOf<TextBlock>()
        for (block in result.textBlocks) {
            val box = block.boundingBox ?: continue
            val text = block.text.replace('\n', ' ').replace(Regex("\\s+"), " ").trim()
            if (!isWorthTranslating(text)) continue
            val lineHeights = block.lines
                .mapNotNull { line -> line.boundingBox?.height()?.takeIf { it > 0 } }
                .sorted()
            val lineCount = maxOf(1, block.lines.size)
            val avgLineH = if (lineHeights.isNotEmpty()) {
                lineHeights[lineHeights.size / 2].toFloat()
            } else {
                box.height().toFloat() / lineCount
            }
            blocks.add(
                TextBlock(
                    text = text,
                    box = Rect(
                        box.left + offsetX,
                        box.top + offsetY,
                        box.right + offsetX,
                        box.bottom + offsetY,
                    ),
                    lineCount = lineCount,
                    avgLineHeightPx = maxOf(1f, avgLineH),
                )
            )
        }
        return mergeAdjacentBodyBlocks(blocks.sortedBy { it.box.top }, bitmap.width)
    }

    /**
     * Merges body-text fragments that ML Kit split vertically within the same
     * paragraph (similar line height, aligned left edge, gap < 0.85 line height).
     * Normal cross-paragraph gaps remain separate so API concurrency stays high.
     */
    private fun mergeAdjacentBodyBlocks(sorted: List<TextBlock>, refWidth: Int): List<TextBlock> {
        if (sorted.size <= 1) return sorted
        val merged = mutableListOf<TextBlock>()
        for (next in sorted) {
            val prev = merged.lastOrNull()
            if (prev != null && shouldMerge(prev, next, refWidth)) {
                val totalLines = prev.lineCount + next.lineCount
                val weightedLineH =
                    (prev.avgLineHeightPx * prev.lineCount + next.avgLineHeightPx * next.lineCount) /
                        totalLines
                val combinedBox = Rect(
                    min(prev.box.left, next.box.left),
                    min(prev.box.top, next.box.top),
                    max(prev.box.right, next.box.right),
                    max(prev.box.bottom, next.box.bottom),
                )
                merged[merged.lastIndex] = TextBlock(
                    text = "${prev.text} ${next.text}",
                    box = combinedBox,
                    lineCount = totalLines,
                    avgLineHeightPx = maxOf(1f, weightedLineH),
                )
            } else {
                merged.add(next)
            }
        }
        return merged
    }

    private fun shouldMerge(a: TextBlock, b: TextBlock, refWidth: Int): Boolean {
        val maxLineH = maxOf(a.avgLineHeightPx, b.avgLineHeightPx)
        if (abs(a.avgLineHeightPx - b.avgLineHeightPx) > maxLineH * 0.25f) return false
        if (abs(a.box.left - b.box.left) > a.avgLineHeightPx * 1.4f) return false
        if (maxOf(a.box.width(), b.box.width()) < refWidth * 0.45f) return false
        val vGap = b.box.top - a.box.bottom
        return vGap >= -a.avgLineHeightPx * 0.25f && vGap <= a.avgLineHeightPx * 0.85f
    }

    /** Skip numbers/symbols, broken short fragments, and already-Chinese paragraphs. */
    private fun isWorthTranslating(text: String): Boolean {
        if (text.length < 3) return false
        val letters = text.count { it.isLetter() }
        if (letters < 3) return false
        val cjk = text.count { it in '\u4e00'..'\u9fff' }
        if (cjk > letters / 2) return false
        val latin = text.count { it in 'a'..'z' || it in 'A'..'Z' }
        if (latin < 3) return false
        if (text.length < 12) {
            val nonLetter = text.count { it.isDigit() || (!it.isLetter() && !it.isWhitespace()) }
            if (nonLetter > latin) return false
            val openParens = text.count { it == '(' || it == '[' || it == '（' }
            val closeParens = text.count { it == ')' || it == ']' || it == '）' }
            if (openParens != closeParens && latin < 5) return false
        }
        return true
    }
}
