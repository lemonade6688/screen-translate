package com.screentranslator.app

import android.content.Context
import android.content.SharedPreferences
import android.content.res.Configuration

/** All user settings. The API key is encrypted via AndroidKeyStore AES/GCM in private storage. */
object Prefs {
    private const val NAME = "settings"

    private fun prefs(context: Context): SharedPreferences =
        context.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    // Fixed chain 2B -> 35B -> own AI -> offline; no user engine choice.
    var engineMode: EngineMode
        get() = EngineMode.API_FIRST_OFFLINE_FALLBACK
        set(@Suppress("UNUSED_PARAMETER") value) = Unit

    var themeMode: ThemeMode
        get() = runCatching {
            ThemeMode.valueOf(prefsHolder.getString(KEY_THEME, null) ?: "")
        }.getOrDefault(ThemeMode.SYSTEM)
        set(value) = prefsHolder.edit().putString(KEY_THEME, value.name).apply()

    var overlayFont: OverlayFont
        get() {
            val raw = prefsHolder.getString(KEY_OVERLAY_FONT, null) ?: return OverlayFont.SERIF
            if (raw == "SANS") return OverlayFont.SANS_MEDIUM
            return runCatching { OverlayFont.valueOf(raw) }.getOrDefault(OverlayFont.SERIF)
        }
        set(value) = prefsHolder.edit().putString(KEY_OVERLAY_FONT, value.name).apply()

    /**
     * When true, translation cards always use a dark surface (#15181D) with light
     * text (#F2F3F5) so source text ghosting is suppressed better under the OS
     * 0.8 obscuring-opacity ceiling.
     */
    var strongOcclusionCard: Boolean
        get() = prefsHolder.getBoolean(KEY_STRONG_OCCLUSION, false)
        set(value) = prefsHolder.edit().putBoolean(KEY_STRONG_OCCLUSION, value).apply()

    /** Max concurrent per-paragraph API requests (2 / 4 / 6 / 8, default 6). */
    var apiConcurrency: Int
        get() = prefsHolder.getInt(KEY_API_CONCURRENCY, 6).coerceIn(2, 8)
        set(value) = prefsHolder.edit().putInt(KEY_API_CONCURRENCY, value.coerceIn(2, 8)).apply()

    var scrimLevel: ScrimLevel
        get() = runCatching {
            ScrimLevel.valueOf(prefsHolder.getString(KEY_SCRIM_LEVEL, null) ?: "")
        }.getOrDefault(ScrimLevel.MEDIUM)
        set(value) = prefsHolder.edit().putString(KEY_SCRIM_LEVEL, value.name).apply()

    var lightTextColor: LightTextColor
        get() = runCatching {
            LightTextColor.valueOf(prefsHolder.getString(KEY_LIGHT_TEXT_COLOR, null) ?: "")
        }.getOrDefault(LightTextColor.INK_BLACK)
        set(value) = prefsHolder.edit().putString(KEY_LIGHT_TEXT_COLOR, value.name).apply()

    var darkTextColor: DarkTextColor
        get() = runCatching {
            DarkTextColor.valueOf(prefsHolder.getString(KEY_DARK_TEXT_COLOR, null) ?: "")
        }.getOrDefault(DarkTextColor.WARM_GOLD)
        set(value) = prefsHolder.edit().putString(KEY_DARK_TEXT_COLOR, value.name).apply()

    fun isDarkActive(context: Context): Boolean = when (themeMode) {
        ThemeMode.DARK -> true
        ThemeMode.LIGHT -> false
        ThemeMode.SYSTEM -> {
            val nightMask = context.resources.configuration.uiMode and
                Configuration.UI_MODE_NIGHT_MASK
            nightMask == Configuration.UI_MODE_NIGHT_YES
        }
    }

    // The object is initialized once from MainActivity / CaptureService.
    private lateinit var prefsHolder: SharedPreferences

    fun init(context: Context) {
        if (!::prefsHolder.isInitialized) {
            prefsHolder = prefs(context.applicationContext)
        }
    }

    var apiBaseUrl: String
        get() = prefsHolder.getString(KEY_BASE_URL, "https://api.openai.com/v1") ?: ""
        set(value) = prefsHolder.edit().putString(KEY_BASE_URL, value.trim()).apply()

    /**
     * Stored encrypted (AndroidKeyStore AES/GCM) under [KEY_API_KEY_ENC].
     * Legacy plaintext under [KEY_API_KEY] is encrypted and migrated on first read, then removed.
     */
    var apiKey: String
        get() {
            val enc = prefsHolder.getString(KEY_API_KEY_ENC, null)
            if (enc != null) return KeyCrypto.decrypt(enc)
            val legacy = prefsHolder.getString(KEY_API_KEY, "") ?: ""
            if (legacy.isNotEmpty()) {
                val encrypted = KeyCrypto.encrypt(legacy)
                if (encrypted.isNotEmpty()) {
                    prefsHolder.edit()
                        .putString(KEY_API_KEY_ENC, encrypted)
                        .remove(KEY_API_KEY)
                        .apply()
                }
            }
            return legacy
        }
        set(value) {
            val trimmed = value.trim()
            val encrypted = KeyCrypto.encrypt(trimmed)
            // 非空输入但加密偶发失败时不覆盖已有密文；空输入表示主动清空，写空串并移除旧键。
            if (trimmed.isNotEmpty() && encrypted.isEmpty()) return
            prefsHolder.edit()
                .putString(KEY_API_KEY_ENC, encrypted)
                .remove(KEY_API_KEY)
                .apply()
        }

    /** Bilibili translation model choice: auto / 35b / 9b / 2b (X Lite style). */
    var translateModelChoice: String
        get() = prefsHolder.getString(KEY_TRANSLATE_MODEL, "auto") ?: "auto"
        set(value) = prefsHolder.edit().putString(KEY_TRANSLATE_MODEL, value).apply()

    /** Optional Bilibili translation key, encrypted; empty = dummy key. */
    var translateApiKey: String
        get() = KeyCrypto.decrypt(prefsHolder.getString(KEY_TRANSLATE_KEY_ENC, null) ?: "")
        set(value) {
            val trimmed = value.trim()
            val encrypted = KeyCrypto.encrypt(trimmed)
            if (trimmed.isNotEmpty() && encrypted.isEmpty()) return
            prefsHolder.edit().putString(KEY_TRANSLATE_KEY_ENC, encrypted).apply()
        }

    var apiModel: String
        get() = prefsHolder.getString(KEY_MODEL, "gpt-4o-mini") ?: ""
        set(value) = prefsHolder.edit().putString(KEY_MODEL, value.trim()).apply()

    /** How long the screen must stay still before auto translation fires. */
    var stableDelayMs: Long
        get() = prefsHolder.getLong(KEY_DELAY, FrameDetectConfig.DEFAULT_STABLE_DELAY_MS)
            .let { if (it == 900L || it == 600L) FrameDetectConfig.DEFAULT_STABLE_DELAY_MS else it }
            .coerceIn(FrameDetectConfig.MIN_STABLE_DELAY_MS, FrameDetectConfig.MAX_STABLE_DELAY_MS)
        set(value) = prefsHolder.edit().putLong(
            KEY_DELAY,
            value.coerceIn(FrameDetectConfig.MIN_STABLE_DELAY_MS, FrameDetectConfig.MAX_STABLE_DELAY_MS),
        ).apply()

    var fontScale: Float
        get() = prefsHolder.getFloat(KEY_FONT_SCALE, 1.0f)
        set(value) = prefsHolder.edit().putFloat(KEY_FONT_SCALE, value).apply()

    var autoEnabled: Boolean
        get() = prefsHolder.getBoolean(KEY_AUTO, true)
        set(value) = prefsHolder.edit().putBoolean(KEY_AUTO, value).apply()

    var refineMode: RefineMode
        get() = runCatching {
            RefineMode.valueOf(prefsHolder.getString(KEY_REFINE_MODE, null) ?: "")
        }.getOrDefault(RefineMode.SCREEN)
        set(value) = prefsHolder.edit().putString(KEY_REFINE_MODE, value.name).apply()

    private const val KEY_MODE = "engine_mode"
    private const val KEY_REFINE_MODE = "refine_mode"
    private const val KEY_THEME = "theme_mode"
    private const val KEY_OVERLAY_FONT = "overlay_font"
    private const val KEY_STRONG_OCCLUSION = "strong_occlusion_card"
    private const val KEY_API_CONCURRENCY = "api_concurrency"
    private const val KEY_SCRIM_LEVEL = "scrim_level"
    private const val KEY_LIGHT_TEXT_COLOR = "light_text_color"
    private const val KEY_DARK_TEXT_COLOR = "dark_text_color"
    private const val KEY_BASE_URL = "api_base_url"
    private const val KEY_API_KEY = "api_key" // legacy plaintext key, removed after migration
    private const val KEY_API_KEY_ENC = "api_key_enc"
    private const val KEY_MODEL = "api_model"
    private const val KEY_DELAY = "stable_delay_ms"
    private const val KEY_FONT_SCALE = "font_scale"
    private const val KEY_AUTO = "auto_enabled"
    private const val KEY_TRANSLATE_MODEL = "translate_model_choice"
    private const val KEY_TRANSLATE_KEY_ENC = "translate_api_key_enc"
}
