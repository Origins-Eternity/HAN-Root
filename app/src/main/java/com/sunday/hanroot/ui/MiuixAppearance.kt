package com.sunday.hanroot.ui

import android.content.Context
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.ui.graphics.Color
import top.yukonga.miuix.kmp.theme.ColorSchemeMode
import top.yukonga.miuix.kmp.theme.Colors

private const val PREFS_UI = "hanroot_miuix_ui"
private const val KEY_COLOR_MODE = "color_scheme_mode"
private const val KEY_PROGRESSIVE_BLUR = "enable_progressive_blur"
private const val KEY_IOS_BOTTOM_BAR = "ios_bottom_bar"
private const val KEY_PURE_BLACK_DARK = "pure_black_dark"
private const val KEY_MONET_KEY_COLOR = "monet_key_color_argb"

/** 莫奈预设种子色条目。 */
@Immutable
data class MonetColorPreset(
    val argb: Long,
    val labelRes: Int,
)

/**
 * 精选莫奈预设种子色（驱动 Miuix ThemeController keyColor 生成完整协调色板）。
 */
val HanMonetPresetArgbs: List<Long> = listOf(
    0xFF2563EBL, // 极光蓝
    0xFF10B981L, // 翡翠绿
    0xFF8B5CF6L, // 星云紫
    0xFFF59E0BL, // 琥珀金
    0xFFF43F5EL, // 珊瑚玫红
    0xFF06B6D4L, // 冰川青
)

/**
 * Miuix 液态玻璃主题配置模型（持久化至 SharedPreferences）：
 * - 默认全程启用 HyperOS 连续曲率超椭圆，不再提供单独开关；
 * - monetKeyColorArgb == 0L 表示跟随系统壁纸取色，非 0L 表示使用预设/自定义种子色；
 * - pureBlackDark 在深色模式下启用 OLED 纯黑背景（#000000）。
 */
@Immutable
data class MiuixUiConfig(
    val colorSchemeMode: ColorSchemeMode = ColorSchemeMode.System,
    val monetKeyColorArgb: Long = 0L,
    val pureBlackDark: Boolean = false,
    val enableProgressiveBlur: Boolean = true,
    val iosBottomBar: Boolean = false,
) {
    /** 传递给 ThemeController 的种子色：仅在莫奈开启且非「跟随壁纸」时生效。 */
    val resolvedKeyColor: Color?
        get() = if (colorSchemeMode.isDynamicColor && monetKeyColorArgb != 0L) {
            Color(monetKeyColorArgb.toInt())
        } else {
            null
        }
}

fun loadMiuixUiConfig(context: Context): MiuixUiConfig {
    val p = context.getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE)
    val modeName = p.getString(KEY_COLOR_MODE, ColorSchemeMode.System.name)
    val mode = ColorSchemeMode.entries.firstOrNull { it.name == modeName } ?: ColorSchemeMode.System
    return MiuixUiConfig(
        colorSchemeMode = mode,
        monetKeyColorArgb = p.getLong(KEY_MONET_KEY_COLOR, 0L),
        pureBlackDark = p.getBoolean(KEY_PURE_BLACK_DARK, false),
        enableProgressiveBlur = p.getBoolean(KEY_PROGRESSIVE_BLUR, true),
        iosBottomBar = p.getBoolean(KEY_IOS_BOTTOM_BAR, false),
    )
}

fun saveMiuixUiConfig(context: Context, config: MiuixUiConfig) {
    context.getSharedPreferences(PREFS_UI, Context.MODE_PRIVATE).edit()
        .putString(KEY_COLOR_MODE, config.colorSchemeMode.name)
        .putLong(KEY_MONET_KEY_COLOR, config.monetKeyColorArgb)
        .putBoolean(KEY_PURE_BLACK_DARK, config.pureBlackDark)
        .putBoolean(KEY_PROGRESSIVE_BLUR, config.enableProgressiveBlur)
        .putBoolean(KEY_IOS_BOTTOM_BAR, config.iosBottomBar)
        .apply()
}

val MiuixUiConfigSaver = listSaver<MiuixUiConfig, Any>(
    save = {
        listOf(
            it.colorSchemeMode.name,
            it.monetKeyColorArgb,
            it.pureBlackDark,
            it.enableProgressiveBlur,
            it.iosBottomBar,
        )
    },
    restore = {
        val name = it[0] as String
        val mode = ColorSchemeMode.entries.firstOrNull { m -> m.name == name } ?: ColorSchemeMode.System
        MiuixUiConfig(
            colorSchemeMode = mode,
            monetKeyColorArgb = it[1] as Long,
            pureBlackDark = it[2] as Boolean,
            enableProgressiveBlur = it[3] as Boolean,
            iosBottomBar = it.getOrNull(4) as? Boolean ?: false,
        )
    },
)

/** 判断当前 ColorSchemeMode 是否处于深色模式。 */
@Composable
fun ColorSchemeMode.isDarkActive(): Boolean = when (this) {
    ColorSchemeMode.Dark, ColorSchemeMode.MonetDark -> true
    ColorSchemeMode.Light, ColorSchemeMode.MonetLight -> false
    ColorSchemeMode.System, ColorSchemeMode.MonetSystem -> isSystemInDarkTheme()
}

/** 提取基础外观模式索引：0=跟随系统，1=浅色，2=深色。 */
val ColorSchemeMode.baseThemeIndex: Int
    get() = when (this) {
        ColorSchemeMode.System, ColorSchemeMode.MonetSystem -> 0
        ColorSchemeMode.Light, ColorSchemeMode.MonetLight -> 1
        ColorSchemeMode.Dark, ColorSchemeMode.MonetDark -> 2
    }

/** 判断当前是否启用了 Monet 动态配色引擎。 */
val ColorSchemeMode.isDynamicColor: Boolean
    get() = when (this) {
        ColorSchemeMode.MonetSystem, ColorSchemeMode.MonetLight, ColorSchemeMode.MonetDark -> true
        ColorSchemeMode.System, ColorSchemeMode.Light, ColorSchemeMode.Dark -> false
    }

/** 将「基础外观模式 + 莫奈开关」组合为对应 Miuix ColorSchemeMode。 */
fun resolveColorSchemeMode(baseIndex: Int, dynamicColor: Boolean): ColorSchemeMode =
    if (dynamicColor) {
        when (baseIndex) {
            1 -> ColorSchemeMode.MonetLight
            2 -> ColorSchemeMode.MonetDark
            else -> ColorSchemeMode.MonetSystem
        }
    } else {
        when (baseIndex) {
            1 -> ColorSchemeMode.Light
            2 -> ColorSchemeMode.Dark
            else -> ColorSchemeMode.System
        }
    }

/** 深色模式下将 Miuix Colors 覆写为 AMOLED 纯黑背景与高对比卡片层。 */
fun Colors.toPureBlackDarkColors(): Colors = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceVariant = Color(0xFF101013),
    surfaceContainer = Color(0xFF121215),
    surfaceContainerHigh = Color(0xFF1A1A1F),
    surfaceContainerHighest = Color(0xFF24242A),
)

/** 语义状态色板（不随壁纸偏色，清晰区分成功 / 警示 / 错误 / 浅深色与纯黑终端样式）。 */
@Immutable
data class HanSemanticColors(
    val ok: Color,
    val okContainer: Color,
    val warn: Color,
    val warnContainer: Color,
    val fail: Color,
    val failContainer: Color,
    val neutral: Color,
    val neutralContainer: Color,
    val terminalBg: Color,
    val terminalBorder: Color,
    val terminalFg: Color,
)

@Composable
fun rememberHanSemanticColors(
    isDark: Boolean,
    pureBlack: Boolean = false,
): HanSemanticColors = if (isDark) {
    HanSemanticColors(
        ok = Color(0xFF34D399),
        okContainer = Color(0xFF0A2E22),
        warn = Color(0xFFFBBF24),
        warnContainer = Color(0xFF332609),
        fail = Color(0xFFF87171),
        failContainer = Color(0xFF381212),
        neutral = Color(0xFF94A3B8),
        neutralContainer = if (pureBlack) Color(0xFF18181C) else Color(0xFF1F242D),
        terminalBg = if (pureBlack) Color(0xFF07090C) else Color(0xFF0D1117),
        terminalBorder = Color(0x1EFFFFFF),
        terminalFg = Color(0xFFD6E1F0),
    )
} else {
    HanSemanticColors(
        ok = Color(0xFF0E9F6E),
        okContainer = Color(0xFFE6F8F1),
        warn = Color(0xFFD97706),
        warnContainer = Color(0xFFFEF3DC),
        fail = Color(0xFFDC2626),
        failContainer = Color(0xFFFEEAEA),
        neutral = Color(0xFF64748B),
        neutralContainer = Color(0xFFEEF2F6),
        terminalBg = Color(0xFFF2F5FA),
        terminalBorder = Color(0x1A0F172A),
        terminalFg = Color(0xFF1E293B),
    )
}
