package com.screentranslator.app

import com.google.mlkit.common.model.DownloadConditions
import com.google.mlkit.common.model.RemoteModelManager
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.TranslateRemoteModel
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.Translator
import com.google.mlkit.nl.translate.TranslatorOptions
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Built-in offline engine powered by Google ML Kit on-device translation
 * (English -> Simplified Chinese). No external translator app is required.
 *
 * The Translator client is created lazily on Dispatchers.IO so Service.onCreate
 * never blocks the main thread loading libtranslate_jni.so.
 *
 * Note: English is ML Kit's built-in pivot language, so only the Chinese
 * remote model needs to be checked / downloaded via RemoteModelManager.
 */
class OfflineEngine {

    @Volatile
    private var translatorInstance: Translator? = null

    private fun getOrCreateTranslator(): Translator {
        return translatorInstance ?: synchronized(this) {
            translatorInstance ?: Translation.getClient(enToZhOptions()).also {
                translatorInstance = it
            }
        }
    }

    fun close() {
        synchronized(this) {
            translatorInstance?.let { runCatching { it.close() } }
            translatorInstance = null
        }
    }

    /**
     * Translates each segment locally using ML Kit, at most 2 in flight.
     * Returns a list aligned with [texts]; null entries mean that segment failed.
     * Returns null overall when the model is not ready or all segments failed.
     */
    suspend fun translateAll(
        texts: List<String>,
        allowDownloadWait: Boolean = true,
    ): List<String?>? = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        if (!isModelDownloaded()) {
            if (!allowDownloadWait) return@withContext null
            val ok = withTimeoutOrNull(45_000) {
                downloadModel().isSuccess
            } ?: false
            if (!ok) return@withContext null
        }

        val ready = withTimeoutOrNull(15_000) {
            runCatching { awaitDownloadConditions() }.isSuccess
        } ?: false
        if (!ready) return@withContext null

        val semaphore = Semaphore(2)
        val results = coroutineScope {
            texts.map { text ->
                async(Dispatchers.IO) {
                    semaphore.withPermit {
                        withTimeoutOrNull(8_000) { translateOne(text) }
                    }
                }
            }.awaitAll()
        }
        if (results.all { it == null }) null else results
    }

    private suspend fun awaitDownloadConditions() = withContext(Dispatchers.IO) {
        val translator = getOrCreateTranslator()
        suspendCancellableCoroutine<Unit> { cont ->
            val conditions = DownloadConditions.Builder().build()
            translator.downloadModelIfNeeded(conditions)
                .addOnSuccessListener { if (cont.isActive) cont.resume(Unit) }
                .addOnFailureListener { e -> if (cont.isActive) cont.resumeWithException(e) }
        }
    }

    private suspend fun translateOne(text: String): String? = withContext(Dispatchers.IO) {
        val translator = getOrCreateTranslator()
        suspendCancellableCoroutine { cont ->
            translator.translate(text)
                .addOnSuccessListener { result ->
                    if (cont.isActive) cont.resume(result?.takeIf { it.isNotBlank() })
                }
                .addOnFailureListener {
                    if (cont.isActive) cont.resume(null)
                }
        }
    }

    companion object {
        private val zhModel = TranslateRemoteModel.Builder(TranslateLanguage.CHINESE).build()
        private val downloadMutex = Mutex()

        private fun enToZhOptions(): TranslatorOptions = TranslatorOptions.Builder()
            .setSourceLanguage(TranslateLanguage.ENGLISH)
            .setTargetLanguage(TranslateLanguage.CHINESE)
            .build()

        suspend fun isModelDownloaded(): Boolean = withContext(Dispatchers.IO) {
            try {
                suspendCancellableCoroutine { cont ->
                    RemoteModelManager.getInstance().isModelDownloaded(zhModel)
                        .addOnSuccessListener { downloaded ->
                            if (cont.isActive) cont.resume(downloaded)
                        }
                        .addOnFailureListener {
                            if (cont.isActive) cont.resume(false)
                        }
                }
            } catch (_: Exception) {
                false
            }
        }

        suspend fun downloadModel(): Result<Unit> = withContext(Dispatchers.IO) {
            downloadMutex.withLock {
                if (isModelDownloaded()) return@withLock Result.success(Unit)
                val tempClient = Translation.getClient(enToZhOptions())
                try {
                    suspendCancellableCoroutine<Unit> { cont ->
                        val conditions = DownloadConditions.Builder().build()
                        tempClient.downloadModelIfNeeded(conditions)
                            .addOnSuccessListener { if (cont.isActive) cont.resume(Unit) }
                            .addOnFailureListener { e ->
                                if (cont.isActive) cont.resumeWithException(e)
                            }
                    }
                    Result.success(Unit)
                } catch (e: Exception) {
                    Result.failure(e)
                } finally {
                    runCatching { tempClient.close() }
                }
            }
        }
    }
}
