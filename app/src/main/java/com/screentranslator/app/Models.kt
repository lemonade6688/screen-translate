package com.screentranslator.app

import android.graphics.Rect
import android.graphics.Typeface

/** One OCR paragraph: recognized source text, full-screen box, and line metrics. */
data class TextBlock(
    val text: String,
    val box: Rect,
    val lineCount: Int = 1,
    val avgLineHeightPx: Float = box.height().toFloat(),
)

/** One paragraph ready to draw: original box plus translated text. */
data class TranslatedBlock(
    val box: Rect,
    val sourceText: String,
    val translatedText: String,
)

enum class EngineMode(val label: String, val shortLabel: String) {
    API_FIRST_OFFLINE_FALLBACK("B站快翻 + 离线兜底（推荐）", "B站优先"),
    OFFLINE_ONLY("仅离线", "仅离线"),
}

/** 精翻方式：整屏一键 / 2B先上屏35B自动后上 / 关闭。 */
enum class RefineMode(val label: String) {
    SCREEN("手动"),
    AUTO("自动"),
    OFF("不"),
}

enum class ThemeMode(val label: String) {
    SYSTEM("自动（跟随系统）"),
    LIGHT("浅色"),
    DARK("深色"),
}

/**
 * Centralized overlay font selector so typeface experiments stay in one place.
 */
enum class OverlayFont(val label: String, val familyName: String) {
    SERIF("系统衬线 (serif)", "serif"),
    SANS_MEDIUM("黑体 (sans-medium)", "sans-serif-medium");

    fun resolveNormal(): Typeface = Typeface.create(familyName, Typeface.NORMAL)

    fun resolveBold(): Typeface = Typeface.create(
        if (this == SANS_MEDIUM) "sans-serif" else familyName,
        Typeface.BOLD,
    )
}

enum class ScrimLevel(val label: String) {
    STRONG("加深蒙层"),
    MEDIUM("标准蒙层"),
    NONE("无蒙层"),
}

enum class DarkTextColor(
    val label: String,
    val textColorInt: Int,
    val borderColorInt: Int,
) {
    WARM_GOLD(
        label = "醒目暖金",
        textColorInt = android.graphics.Color.rgb(255, 228, 132),   // #FFE484
        borderColorInt = android.graphics.Color.argb(86, 255, 218, 115),
    ),
    PURE_WHITE(
        label = "极亮纯白",
        textColorInt = android.graphics.Color.rgb(255, 255, 255),   // #FFFFFF
        borderColorInt = android.graphics.Color.argb(72, 255, 255, 255),
    ),
    ICE_CYAN(
        label = "高对比冰青",
        textColorInt = android.graphics.Color.rgb(142, 242, 255),   // #8EF2FF
        borderColorInt = android.graphics.Color.argb(84, 125, 232, 255),
    ),
}

enum class LightTextColor(
    val label: String,
    val textColorInt: Int,
    val borderColorInt: Int,
    val accentColorInt: Int,
) {
    INK_BLACK(
        label = "经典墨黑",
        textColorInt = android.graphics.Color.rgb(22, 25, 30),      // #16191E
        borderColorInt = android.graphics.Color.argb(38, 15, 23, 42),
        accentColorInt = android.graphics.Color.argb(175, 201, 100, 66),
    ),
    DEEP_NAVY(
        label = "深海靛蓝",
        textColorInt = android.graphics.Color.rgb(18, 52, 118),     // #123476
        borderColorInt = android.graphics.Color.argb(46, 18, 52, 118),
        accentColorInt = android.graphics.Color.argb(185, 37, 99, 235),
    ),
    FOREST_GREEN(
        label = "松烟深绿",
        textColorInt = android.graphics.Color.rgb(19, 82, 46),      // #13522E
        borderColorInt = android.graphics.Color.argb(46, 19, 82, 46),
        accentColorInt = android.graphics.Color.argb(180, 22, 130, 72),
    ),
    WARM_SEPIA(
        label = "暖咖褐墨",
        textColorInt = android.graphics.Color.rgb(86, 44, 24),      // #562C18
        borderColorInt = android.graphics.Color.argb(46, 120, 62, 34),
        accentColorInt = android.graphics.Color.argb(185, 180, 92, 52),
    ),
}
