package com.screentranslator.app

import android.os.SystemClock
import android.util.Log
import android.util.LruCache
import java.security.MessageDigest
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Orchestrates offline and streaming API engines with real job cancellation,
 * cache-first instant display, and 100 ms throttled overlay updates.
 */
class TranslationCoordinator(
    private val scope: CoroutineScope,
    private val offlineEngine: OfflineEngine,
) {
    @Volatile
    var currentToken: Long = 0
        private set

    @Volatile
    private var activeJob: Job? = null

    private val cache = LruCache<String, String>(500)

    fun nextToken(): Long {
        cancelActiveJob(currentToken)
        return ++currentToken
    }

    fun invalidate() {
        val oldToken = currentToken
        currentToken++
        cancelActiveJob(oldToken)
    }

    private fun cancelActiveJob(token: Long) {
        val prev = activeJob
        activeJob = null
        if (prev != null && prev.isActive) {
            prev.cancel()
            Log.i(TAG, "screen#$token cancelled (scroll/new trigger)")
        }
    }

    /**
     * @param onUpdate called whenever one or more paragraphs become ready
     *                 (throttled to ~100 ms after the immediate first update).
     *                 Unfinished entries stay `null` and are not drawn.
     * @param onComplete called when the screen translation finishes cleanly.
     * @param onError called when every configured engine failed to produce text.
     */
    fun translate(
        token: Long,
        blocks: List<TextBlock>,
        onUpdate: (Long, List<TextBlock>, List<String?>) -> Unit,
        onComplete: (Long, Boolean) -> Unit,
        onError: (Long, String) -> Unit,
    ) {
        if (blocks.isEmpty()) {
            onComplete(token, false)
            return
        }
        val startMs = SystemClock.elapsedRealtime()
        // LAZY + assign before start: an invalidate() landing between launch
        // and assignment must still cancel this job (no orphan API requests).
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val mode = Prefs.engineMode
            val concurrency = Prefs.apiConcurrency
            val currentTranslations = arrayOfNulls<String>(blocks.size)
            val stateLock = Any()
            var firstShowMs = -1L
            var totalCacheHits = 0
            var apiTaskCount = 0
            var failedBlocks = 0
            var showedSomething = false
            var lastError: String? = null

            // 100 ms UI throttle after an immediate first push.
            var lastEmitMs = 0L
            var pendingEmitJob: Job? = null

            fun emitSnapshotNow() {
                if (token != currentToken) return
                val snapshot: List<String?>
                synchronized(stateLock) {
                    if (currentTranslations.all { it.isNullOrBlank() }) return
                    snapshot = currentTranslations.toList()
                    lastEmitMs = SystemClock.elapsedRealtime()
                    if (firstShowMs < 0L) {
                        firstShowMs = lastEmitMs - startMs
                    }
                    showedSomething = true
                }
                onUpdate(token, blocks, snapshot)
            }

            fun scheduleEmit(immediate: Boolean = false) {
                if (token != currentToken) return
                val now = SystemClock.elapsedRealtime()
                val shouldImmediate: Boolean
                val delayMs: Long
                synchronized(stateLock) {
                    shouldImmediate = immediate || firstShowMs < 0L || (now - lastEmitMs >= THROTTLE_MS)
                    delayMs = (THROTTLE_MS - (now - lastEmitMs)).coerceAtLeast(10L)
                    if (shouldImmediate) {
                        pendingEmitJob?.cancel()
                        pendingEmitJob = null
                    }
                }
                if (shouldImmediate) {
                    emitSnapshotNow()
                } else {
                    synchronized(stateLock) {
                        if (pendingEmitJob?.isActive != true) {
                            pendingEmitJob = scope.launch {
                                delay(delayMs)
                                emitSnapshotNow()
                            }
                        }
                    }
                }
            }

            suspend fun runOffline(indices: List<Int>, forceWaitDownload: Boolean): Boolean {
                if (indices.isEmpty()) return true
                val texts = indices.map { blocks[it].text }
                val cached = texts.map { cache.get(cacheKey("offline", it)) }
                val missingPos = texts.indices.filter { cached[it] == null }
                var anyApplied = false
                synchronized(stateLock) {
                    cached.forEachIndexed { pos, hit ->
                        if (hit != null) {
                            totalCacheHits++
                            val origIdx = indices[pos]
                            if (currentTranslations[origIdx] == null) {
                                currentTranslations[origIdx] = hit
                                anyApplied = true
                            }
                        }
                    }
                }
                if (anyApplied) scheduleEmit(immediate = true)

                if (missingPos.isNotEmpty()) {
                    val waitDownload = forceWaitDownload ||
                        (mode == EngineMode.OFFLINE_ONLY) ||
                        !ApiEngine.isConfigured()
                    if (!waitDownload && !OfflineEngine.isModelDownloaded()) {
                        scope.launch { OfflineEngine.downloadModel() }
                    }
                    val fresh = offlineEngine.translateAll(
                        missingPos.map { texts[it] },
                        allowDownloadWait = waitDownload,
                    ) ?: run {
                        lastError = "内置离线语言包尚未下载完成（请在主界面下载离线包，或配置 API Key）"
                        return anyApplied
                    }
                    var newlyAdded = false
                    synchronized(stateLock) {
                        missingPos.forEachIndexed { i, pos ->
                            val value = fresh.getOrNull(i)
                            if (!value.isNullOrBlank()) {
                                cache.put(cacheKey("offline", texts[pos]), value)
                                val origIdx = indices[pos]
                                if (currentTranslations[origIdx] == null) {
                                    currentTranslations[origIdx] = value
                                    newlyAdded = true
                                }
                            }
                        }
                    }
                    if (newlyAdded) {
                        anyApplied = true
                        scheduleEmit(immediate = true)
                    } else if (!anyApplied) {
                        lastError = "离线翻译失败"
                        return false
                    }
                }
                return anyApplied
            }

            suspend fun runApiStreaming(): Boolean {
                if (!ApiEngine.isConfigured()) {
                    lastError = "API 未配置（请在主界面填写 Base URL、Key 和模型）"
                    return false
                }
                val toRequest = mutableListOf<IndexedValue<String>>()
                var cacheApplied = false
                // Cache is scoped to endpoint+model: switching either must not
                // resurrect translations produced by the previous configuration.
                val apiCacheScope = "api:" + Prefs.apiBaseUrl.trim() + "|" + Prefs.apiModel.trim()
                synchronized(stateLock) {
                    for (i in blocks.indices) {
                        val hit = cache.get(cacheKey(apiCacheScope, blocks[i].text))
                        if (!hit.isNullOrBlank()) {
                            totalCacheHits++
                            currentTranslations[i] = hit
                            cacheApplied = true
                        } else {
                            toRequest.add(IndexedValue(i, blocks[i].text))
                        }
                    }
                }
                if (cacheApplied) {
                    scheduleEmit(immediate = true)
                }
                if (toRequest.isEmpty()) {
                    return true
                }

                val stats = ApiEngine.translateStreaming(
                    indexedTexts = toRequest,
                    concurrency = concurrency,
                    onParagraphDone = { index, translated ->
                        if (token == currentToken) {
                            cache.put(cacheKey(apiCacheScope, blocks[index].text), translated)
                            synchronized(stateLock) {
                                currentTranslations[index] = translated
                            }
                            scheduleEmit(immediate = false)
                        }
                    },
                )
                apiTaskCount = stats.taskCount
                failedBlocks = stats.failedBlocks
                if (stats.lastError != null) {
                    lastError = "API 翻译失败：${stats.lastError}"
                }
                // Force-flush the final paragraph(s) immediately.
                synchronized(stateLock) {
                    pendingEmitJob?.cancel()
                    pendingEmitJob = null
                }
                emitSnapshotNow()
                return synchronized(stateLock) { currentTranslations.any { !it.isNullOrBlank() } }
            }

            try {
                when (mode) {
                    EngineMode.OFFLINE_ONLY -> {
                        runOffline(blocks.indices.toList(), forceWaitDownload = true)
                    }
                    EngineMode.API_ONLY -> {
                        runApiStreaming()
                    }
                    EngineMode.OFFLINE_FIRST_API_REPLACE -> {
                        runOffline(blocks.indices.toList(), forceWaitDownload = !ApiEngine.isConfigured())
                        runApiStreaming()
                    }
                    EngineMode.API_FIRST_OFFLINE_FALLBACK -> {
                        runApiStreaming()
                        val remaining = synchronized(stateLock) {
                            blocks.indices.filter { currentTranslations[it].isNullOrBlank() }
                        }
                        if (remaining.isNotEmpty()) {
                            runOffline(remaining, forceWaitDownload = true)
                        }
                    }
                }
                synchronized(stateLock) {
                    pendingEmitJob?.cancel()
                    pendingEmitJob = null
                }
                val totalMs = SystemClock.elapsedRealtime() - startMs
                Log.i(
                    TAG,
                    "screen#$token summary: mode=${mode.name}, ocrBlocks=${blocks.size}, " +
                        "cacheHits=$totalCacheHits, apiTasks=$apiTaskCount, concurrency=$concurrency, " +
                        "firstShowMs=$firstShowMs, totalMs=$totalMs, failedBlocks=$failedBlocks",
                )
                if (token == currentToken) {
                    if (showedSomething) {
                        emitSnapshotNow()
                        onComplete(token, true)
                    } else {
                        onError(token, lastError ?: "翻译失败")
                    }
                }
            } catch (ce: CancellationException) {
                synchronized(stateLock) {
                    pendingEmitJob?.cancel()
                    pendingEmitJob = null
                }
                throw ce
            } finally {
                synchronized(stateLock) {
                    pendingEmitJob?.cancel()
                    pendingEmitJob = null
                }
            }
        }
        activeJob = job
        job.start()
    }

    private fun cacheKey(engine: String, text: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(text.toByteArray(Charsets.UTF_8))
        return engine + ":" + digest.joinToString("") { "%02x".format(it) }
    }

    companion object {
        private const val TAG = "ScreenTranslator"
        private const val THROTTLE_MS = 100L
    }
}
