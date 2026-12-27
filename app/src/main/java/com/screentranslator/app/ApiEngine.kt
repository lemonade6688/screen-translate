package com.screentranslator.app

import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject

/**
 * Online engine: any OpenAI-compatible chat completions endpoint.
 *
 * Uses per-paragraph tasks scheduled on a bounded worker pool in strict
 * top-to-bottom reading order:
 * - Long paragraphs (> 450 chars) are split on sentence boundaries into
 *   300..450-char chunks translated in parallel and reassembled in order.
 * - Duplicate texts on the same screen share a single in-flight request.
 * - Each finished paragraph immediately invokes [onParagraphDone] so the
 *   overlay streams results instead of waiting for the slowest batch.
 * - Coroutine cancellation truly cancels every in-flight OkHttp [Call].
 */
object ApiEngine {

    private const val SPLIT_THRESHOLD = 450
    private const val CHUNK_TARGET = 420
    private const val CHUNK_MIN = 300
    private const val RETRY_BACKOFF_MS = 600L

    private val SYSTEM_PROMPT =
        "Translate the English news text into fluent, natural Simplified Chinese. " +
            "Output ONLY the translation without quotes or explanations."

    private val ABBREVIATIONS = setOf(
        "mr.", "mrs.", "ms.", "dr.", "prof.", "sr.", "jr.",
        "st.", "no.", "vs.", "etc.", "e.g.", "i.e.",
        "u.s.", "u.k.", "e.u.", "u.n.",
        "inc.", "corp.", "ltd.", "co.", "gov.", "sen.", "rep.",
        "jan.", "feb.", "mar.", "apr.", "jun.", "jul.", "aug.", "sep.", "sept.", "oct.", "nov.", "dec.",
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(35, TimeUnit.SECONDS)
        .build()

    private val jsonMedia = "application/json; charset=utf-8".toMediaType()

    // Bilibili Index-Translate is pinned primary (no key needed); own AI optional.
    fun isConfigured(): Boolean = true
    fun ownAiConfigured(): Boolean = Prefs.apiKey.isNotBlank() && Prefs.apiModel.isNotBlank()

    /** Lightweight HEAD warmup against the base URL to pre-establish TLS/HTTP2. */
    fun warmupConnection(scope: CoroutineScope) {
        val base = "https://index-translate.bilibili.com"
        scope.launch(Dispatchers.IO) {
            runCatching {
                val req = Request.Builder().url(base).head().build()
                client.newCall(req).execute().close()
            }
        }
    }

    data class ApiBatchStats(
        val taskCount: Int,
        val concurrency: Int,
        val failedBlocks: Int,
        val lastError: String?,
    )

    private class HttpFailure(val code: Int, override val message: String) : IOException(message) {
        val retryable: Boolean get() = code == 429 || code in 500..599
    }

    private class UniqueParagraph(
        val id: Int,
        val originalIndexes: MutableList<Int>,
        val totalChunks: Int,
        val chunkResults: Array<String?>,
        var failed: Boolean = false,
    )

    private data class ChunkWork(
        val paragraph: UniqueParagraph,
        val chunkIndex: Int,
        val text: String,
    )

    suspend fun translateStreaming(
        indexedTexts: List<IndexedValue<String>>,
        concurrency: Int,
        onParagraphDone: (index: Int, translated: String) -> Unit,
    ): ApiBatchStats {
        val clampedConcurrency = concurrency.coerceIn(2, 8)
        if (indexedTexts.isEmpty()) {
            return ApiBatchStats(0, clampedConcurrency, 0, null)
        }

        // Deduplicate identical texts in top-to-bottom order so they share one request.
        val byText = LinkedHashMap<String, UniqueParagraph>()
        val allChunks = mutableListOf<ChunkWork>()
        for ((index, text) in indexedTexts) {
            val existing = byText[text]
            if (existing != null) {
                existing.originalIndexes.add(index)
                continue
            }
            val chunks = splitIntoSentenceChunks(text)
            val para = UniqueParagraph(
                id = byText.size,
                originalIndexes = mutableListOf(index),
                totalChunks = chunks.size,
                chunkResults = arrayOfNulls(chunks.size),
            )
            byText[text] = para
            chunks.forEachIndexed { chunkIdx, chunkText ->
                allChunks.add(ChunkWork(para, chunkIdx, chunkText))
            }
        }

        val nextCursor = AtomicInteger(0)
        val failedBlockCount = AtomicInteger(0)
        val lastError = AtomicReference<String?>(null)
        val workerCount = minOf(clampedConcurrency, allChunks.size)

        coroutineScope {
            repeat(workerCount) {
                launch(Dispatchers.IO) {
                    while (isActive) {
                        val pos = nextCursor.getAndIncrement()
                        if (pos >= allChunks.size) break
                        val work = allChunks[pos]
                        val para = work.paragraph
                        if (synchronized(para) { para.failed }) continue

                        val translatedChunk = try {
                            translateChunkWithRetry(work.text)
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (e: Exception) {
                            lastError.set(e.message ?: "请求失败")
                            val firstFail = synchronized(para) {
                                if (!para.failed) {
                                    para.failed = true
                                    true
                                } else {
                                    false
                                }
                            }
                            if (firstFail) {
                                failedBlockCount.addAndGet(para.originalIndexes.size)
                            }
                            null
                        }

                        if (translatedChunk != null) {
                            val completedText = synchronized(para) {
                                if (para.failed) return@synchronized null
                                para.chunkResults[work.chunkIndex] = translatedChunk
                                if (para.chunkResults.all { it != null }) {
                                    joinTranslatedChunks(para.chunkResults.map { it!! })
                                } else {
                                    null
                                }
                            }
                            if (completedText != null) {
                                for (origIndex in para.originalIndexes) {
                                    onParagraphDone(origIndex, completedText)
                                }
                            }
                        }
                    }
                }
            }
        }

        return ApiBatchStats(
            taskCount = allChunks.size,
            concurrency = clampedConcurrency,
            failedBlocks = failedBlockCount.get(),
            lastError = lastError.get(),
        )
    }

    private suspend fun translateChunkWithRetry(text: String): String {
        return try {
            executeSingleRequest(text)
        } catch (ce: CancellationException) {
            throw ce
        } catch (e: HttpFailure) {
            if (!e.retryable || !currentCoroutineContext().isActive) throw e
            delay(RETRY_BACKOFF_MS)
            executeSingleRequest(text)
        } catch (e: IOException) {
            if (!currentCoroutineContext().isActive) throw e
            delay(RETRY_BACKOFF_MS)
            executeSingleRequest(text)
        }
    }

    private data class Endpoint(val url: String, val key: String, val model: String, val browserUa: Boolean)

    private fun bilibiliKey(): String = Prefs.translateApiKey.ifBlank { "dummy" }

    private fun endpoints(): List<Endpoint> {
        val url = "https://index-translate.bilibili.com/v1/chat/completions"
        val models = when (Prefs.translateModelChoice) {
            "35b" -> listOf("Index-Translate-35B-A3B", "Index-Translate-2B")
            "9b" -> listOf("Index-Translate-9B", "Index-Translate-2B", "Index-Translate-35B-A3B")
            else -> listOf("Index-Translate-2B", "Index-Translate-35B-A3B") // auto / 2b: fast first
        }
        val list = models.map { Endpoint(url, bilibiliKey(), it, true) }.toMutableList()
        if (ownAiConfigured()) {
            val base = Prefs.apiBaseUrl.trim().trimEnd('/')
            if (base.startsWith("http")) list.add(Endpoint("$base/chat/completions", Prefs.apiKey, Prefs.apiModel, false))
        }
        return list
    }

    /** ✦ 精翻: retranslate with 35B, retry once, then own-AI fallback. */
    suspend fun refine(text: String): String {
        val url = "https://index-translate.bilibili.com/v1/chat/completions"
        val chain = mutableListOf(Endpoint(url, bilibiliKey(), "Index-Translate-35B-A3B", true))
        if (ownAiConfigured()) {
            val base = Prefs.apiBaseUrl.trim().trimEnd('/')
            if (base.startsWith("http")) chain.add(Endpoint("$base/chat/completions", Prefs.apiKey, Prefs.apiModel, false))
        }
        var last: Exception? = null
        for (ep in chain) {
            repeat(2) { attempt ->
                try { return executeAt(ep, text) }
                catch (ce: CancellationException) { throw ce }
                catch (e: Exception) { last = e; if (attempt == 0) delay(RETRY_BACKOFF_MS) }
            }
        }
        throw last ?: IOException("精翻失败")
    }

    private suspend fun executeSingleRequest(text: String): String {
        var last: Exception? = null
        for (ep in endpoints()) {
            try { return executeAt(ep, text) }
            catch (ce: CancellationException) { throw ce }
            catch (e: Exception) { last = e }
        }
        throw last ?: IOException("翻译失败")
    }

    private suspend fun executeAt(ep: Endpoint, text: String): String {
        val maxTokens = (text.length * 2 + 96).coerceIn(128, 1200)
        val body = JSONObject().apply {
            put("model", ep.model)
            put("temperature", 0.1)
            put("max_tokens", maxTokens)
            put("messages", JSONArray()
                .put(JSONObject().put("role", "system").put("content", SYSTEM_PROMPT))
                .put(JSONObject().put("role", "user").put("content", text)))
        }
        val builder = Request.Builder().url(ep.url)
            .header("Authorization", "Bearer ${ep.key}")
            .header("Content-Type", "application/json")
        if (ep.browserUa) builder.header("User-Agent", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Mobile Safari/537.36")
        val request = builder.post(body.toString().toRequestBody(jsonMedia)).build()
        val call = client.newCall(request)
        return suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { runCatching { call.cancel() } }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) { if (cont.isActive) cont.resumeWithException(e) }
                override fun onResponse(call: Call, response: Response) {
                    response.use { resp ->
                        val responseText = resp.body?.string().orEmpty()
                        if (!resp.isSuccessful) {
                            if (cont.isActive) cont.resumeWithException(HttpFailure(resp.code, "API HTTP ${resp.code}: ${responseText.take(180)}"))
                            return
                        }
                        try {
                            val content = JSONObject(responseText).getJSONArray("choices").getJSONObject(0)
                                .getJSONObject("message").getString("content").trim()
                            if (content.isEmpty()) { if (cont.isActive) cont.resumeWithException(IOException("API 返回内容为空")) }
                            else if (cont.isActive) cont.resume(content)
                        } catch (e: Exception) {
                            if (cont.isActive) cont.resumeWithException(IOException("API 响应解析失败：${e.message}"))
                        }
                    }
                }
            })
        }
    }

    /**
     * Splits long paragraphs (> 450 chars) on natural sentence boundaries into
     * 300..450-char chunks so long articles parallelize across workers without
     * cutting sentences mid-thought.
     */
    internal fun splitIntoSentenceChunks(text: String): List<String> {
        val trimmed = text.trim()
        if (trimmed.length <= SPLIT_THRESHOLD) return listOf(trimmed)

        val sentences = splitSentences(trimmed)
        val chunks = mutableListOf<String>()
        val current = StringBuilder()

        fun flush() {
            val s = current.toString().trim()
            if (s.isNotEmpty()) chunks.add(s)
            current.clear()
        }

        for (sentence in sentences) {
            if (sentence.length > SPLIT_THRESHOLD) {
                if (current.isNotEmpty()) flush()
                chunks.addAll(splitLongSentence(sentence))
                continue
            }
            if (current.isEmpty()) {
                current.append(sentence)
            } else if (current.length + 1 + sentence.length <= SPLIT_THRESHOLD) {
                current.append(' ').append(sentence)
            } else {
                flush()
                current.append(sentence)
            }
        }
        flush()

        // Avoid leaving a tiny trailing tail if it merges cleanly with the previous chunk.
        if (chunks.size >= 2 && chunks.last().length < 100 &&
            chunks[chunks.size - 2].length + 1 + chunks.last().length <= 520
        ) {
            val tail = chunks.removeAt(chunks.lastIndex)
            chunks[chunks.lastIndex] = "${chunks.last()} $tail"
        }
        return chunks
    }

    private fun splitSentences(text: String): List<String> {
        val sentences = mutableListOf<String>()
        var start = 0
        var i = 0
        val n = text.length
        while (i < n) {
            val ch = text[i]
            if (ch == '.' || ch == '!' || ch == '?') {
                var end = i + 1
                while (end < n && (text[end] == '"' || text[end] == '\'' || text[end] == ')' || text[end] == '”' || text[end] == '’')) {
                    end++
                }
                if (end < n && text[end].isWhitespace() && !isAbbreviation(text, i)) {
                    val piece = text.substring(start, end).trim()
                    if (piece.isNotEmpty()) sentences.add(piece)
                    while (end < n && text[end].isWhitespace()) end++
                    start = end
                    i = end
                    continue
                }
            }
            i++
        }
        val tail = text.substring(start).trim()
        if (tail.isNotEmpty()) sentences.add(tail)
        return sentences
    }

    private fun isAbbreviation(text: String, dotIndex: Int): Boolean {
        if (text[dotIndex] != '.') return false
        // Decimal number or ellipsis
        if (dotIndex > 0 && text[dotIndex - 1].isDigit() &&
            dotIndex + 1 < text.length && text[dotIndex + 1].isDigit()
        ) {
            return true
        }
        if (dotIndex + 1 < text.length && text[dotIndex + 1] == '.') return true
        // Look back to start of word
        var wordStart = dotIndex
        while (wordStart > 0 && !text[wordStart - 1].isWhitespace()) wordStart--
        val word = text.substring(wordStart, dotIndex + 1).lowercase()
        if (word in ABBREVIATIONS) return true
        // Single uppercase initial (e.g. "J.")
        if (word.length == 2 && text[wordStart].isUpperCase()) return true
        return false
    }

    private fun splitLongSentence(sentence: String): List<String> {
        val result = mutableListOf<String>()
        var start = 0
        val n = sentence.length
        while (start < n) {
            if (n - start <= SPLIT_THRESHOLD) {
                result.add(sentence.substring(start).trim())
                break
            }
            val searchFrom = (start + CHUNK_MIN).coerceAtMost(n)
            val searchTo = (start + CHUNK_TARGET).coerceAtMost(n)
            var cut = -1
            for (p in searchTo downTo searchFrom) {
                val c = sentence[p - 1]
                if ((c == ';' || c == ':' || c == ',' || c == '—') && p < n && sentence[p].isWhitespace()) {
                    cut = p
                    break
                }
            }
            if (cut == -1) {
                for (p in searchTo downTo searchFrom) {
                    if (sentence[p].isWhitespace()) {
                        cut = p
                        break
                    }
                }
            }
            if (cut == -1) {
                cut = sentence.indexOf(' ', startIndex = searchTo).takeIf { it > 0 } ?: n
            }
            val piece = sentence.substring(start, cut).trim()
            if (piece.isNotEmpty()) result.add(piece)
            start = cut
            while (start < n && sentence[start].isWhitespace()) start++
        }
        return result
    }

    internal fun joinTranslatedChunks(chunks: List<String>): String {
        if (chunks.isEmpty()) return ""
        val sb = StringBuilder(chunks.first().trim())
        for (i in 1 until chunks.size) {
            val next = chunks[i].trim()
            if (next.isEmpty()) continue
            val prevLast = sb.lastOrNull()
            val nextFirst = next.first()
            if (prevLast != null && isAsciiWordChar(prevLast) && isAsciiWordChar(nextFirst)) {
                sb.append(' ')
            }
            sb.append(next)
        }
        return sb.toString()
    }

    private fun isAsciiWordChar(c: Char): Boolean =
        c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9'
}
