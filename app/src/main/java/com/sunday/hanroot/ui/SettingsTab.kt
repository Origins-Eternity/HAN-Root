package com.sunday.hanroot.ui

import android.graphics.Color as AndroidColor
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sunday.hanroot.R
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.HsvHueSlider
import top.yukonga.miuix.kmp.basic.HsvSaturationSlider
import top.yukonga.miuix.kmp.basic.HsvValueSlider
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassDropdownPreference
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.AppUpdate
import top.yukonga.miuix.kmp.icon.symbol.CheckCircleFill
import top.yukonga.miuix.kmp.icon.symbol.ColorFilter
import top.yukonga.miuix.kmp.icon.symbol.ColorPicker
import top.yukonga.miuix.kmp.icon.symbol.Info
import top.yukonga.miuix.kmp.icon.symbol.Layers
import top.yukonga.miuix.kmp.icon.symbol.LightDarkMode
import top.yukonga.miuix.kmp.icon.symbol.Link
import top.yukonga.miuix.kmp.icon.symbol.Lock
import top.yukonga.miuix.kmp.icon.symbol.PowerSavingBattery
import top.yukonga.miuix.kmp.icon.symbol.Shield
import top.yukonga.miuix.kmp.icon.symbol.Translate
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.preference.SwitchPreference
import top.yukonga.miuix.kmp.squircle.squircleBackground
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.theme.MiuixTheme
import java.util.Locale

/**
 * 设置页（Settings Tab）：
 * - 外观模式（跟随系统 / 浅色 / 深色）+ 深色模式纯黑背景 + 液态玻璃模糊
 * - 莫奈动态配色支持：系统壁纸取色、6 个精选预设种子色与 Miuix 原生 HSV 自定义调色弹窗
 */
@Composable
fun SettingsTab(
    state: HanRootUiState,
    uiConfig: MiuixUiConfig,
    backdrop: Backdrop?,
    listState: LazyListState,
    contentPadding: PaddingValues,
    onUiConfigChange: (MiuixUiConfig) -> Unit,
    onSelectLanguage: (String) -> Unit,
    onSelectManager: (String) -> Unit,
    onSelectSelinux: (String) -> Unit,
    onToggleAutoUpdate: (Boolean) -> Unit,
    onCheckUpdate: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenGithub: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    var showCustomColorDialog by remember { mutableStateOf(false) }

    val themeModeLabels = listOf(
        stringResource(R.string.color_mode_system),
        stringResource(R.string.color_mode_light),
        stringResource(R.string.color_mode_dark),
    )
    val baseThemeIdx = uiConfig.colorSchemeMode.baseThemeIndex
    val dynamicColorEnabled = uiConfig.colorSchemeMode.isDynamicColor
    val bottomBarStyleLabels = listOf(
        stringResource(R.string.bottom_bar_style_default),
        "iOS",
    )

    val langTags = listOf("", "zh-CN", "en")
    val langLabels = listOf(
        stringResource(R.string.lang_follow),
        stringResource(R.string.lang_zh),
        stringResource(R.string.lang_en),
    )
    val langSelected = langTags.indexOf(state.languageTag).coerceAtLeast(0)

    val managerPkgs = listOf("") + state.installedManagers.map { it.packageName }
    val managerLabels = listOf(stringResource(R.string.manager_auto)) +
        state.installedManagers.map { it.label }
    val managerSelected = managerPkgs.indexOf(state.selectedManagerPkg).coerceAtLeast(0)

    val selinuxValues = listOf("enforcing", "permissive")
    val selinuxLabels = listOf(
        stringResource(R.string.selinux_enforcing),
        stringResource(R.string.selinux_permissive),
    )
    val selinuxSelected = if (state.selinuxMode == "permissive") 1 else 0

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = contentPadding.calculateTopPadding() + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 28.dp,
            start = 16.dp,
            end = 16.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        // 1. 外观与液态玻璃
        item(key = "sec_appearance") {
            SmallTitle(
                text = stringResource(R.string.settings_appearance),
                insideMargin = PaddingValues(start = 8.dp, top = 2.dp, bottom = 0.dp),
            )
        }
        item(key = "card_appearance") {
            Card(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 22.dp,
            ) {
                GlassDropdownPreference(
                    onSelectedIndexChange = { idx ->
                        onUiConfigChange(
                            uiConfig.copy(
                                colorSchemeMode = resolveColorSchemeMode(idx, dynamicColorEnabled),
                            ),
                        )
                    },
                    items = themeModeLabels,
                    selectedIndex = baseThemeIdx,
                    title = stringResource(R.string.settings_color_mode),
                    backdrop = backdrop,
                    startAction = { PrefIconBadge(MiuixIcons.Symbol.LightDarkMode, scheme.primary) },
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                SwitchPreference(
                    checked = uiConfig.pureBlackDark,
                    onCheckedChange = { onUiConfigChange(uiConfig.copy(pureBlackDark = it)) },
                    title = stringResource(R.string.settings_pure_black),
                    summary = stringResource(R.string.settings_pure_black_summary),
                    startAction = { PrefIconBadge(MiuixIcons.Symbol.PowerSavingBattery, Color(0xFF6366F1)) },
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                SwitchPreference(
                    checked = uiConfig.enableProgressiveBlur,
                    onCheckedChange = { onUiConfigChange(uiConfig.copy(enableProgressiveBlur = it)) },
                    title = stringResource(R.string.settings_progressive_blur),
                    summary = stringResource(R.string.settings_progressive_blur_summary),
                    startAction = { PrefIconBadge(MiuixIcons.Symbol.ColorFilter, Color(0xFF06B6D4)) },
                )
                // 开启液态玻璃模糊后联动展开底栏风格选项（默认 / iOS）
                AnimatedVisibility(
                    visible = uiConfig.enableProgressiveBlur,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        GlassDropdownPreference(
                            onSelectedIndexChange = { idx ->
                                onUiConfigChange(uiConfig.copy(iosBottomBar = idx == 1))
                            },
                            items = bottomBarStyleLabels,
                            selectedIndex = if (uiConfig.iosBottomBar) 1 else 0,
                            title = stringResource(R.string.settings_bottom_bar_style),
                            backdrop = backdrop,
                            startAction = { PrefIconBadge(MiuixIcons.Symbol.Layers, Color(0xFF0EA5E9)) },
                        )
                    }
                }
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                SwitchPreference(
                    checked = dynamicColorEnabled,
                    onCheckedChange = { enabled ->
                        onUiConfigChange(
                            uiConfig.copy(
                                colorSchemeMode = resolveColorSchemeMode(baseThemeIdx, enabled),
                            ),
                        )
                    },
                    title = stringResource(R.string.settings_dynamic_color),
                    summary = stringResource(R.string.settings_dynamic_color_summary),
                    startAction = { PrefIconBadge(MiuixIcons.Symbol.ColorPicker, Color(0xFFEC4899)) },
                )

                // 启用莫奈后展开：跟随壁纸 + 6 个精选预设 + 自定义色盘入口
                AnimatedVisibility(
                    visible = dynamicColorEnabled,
                    enter = expandVertically() + fadeIn(),
                    exit = shrinkVertically() + fadeOut(),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                        MonetPaletteStrip(
                            selectedArgb = uiConfig.monetKeyColorArgb,
                            onSelectArgb = { argb ->
                                onUiConfigChange(uiConfig.copy(monetKeyColorArgb = argb))
                            },
                            onOpenCustomPicker = { showCustomColorDialog = true },
                        )
                    }
                }
            }
        }

        // 2. Root 引擎与系统
        item(key = "sec_engine") {
            SmallTitle(
                text = stringResource(R.string.settings_engine),
                insideMargin = PaddingValues(start = 8.dp, top = 4.dp, bottom = 0.dp),
            )
        }
        item(key = "card_engine") {
            Card(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 22.dp,
            ) {
                GlassDropdownPreference(
                    onSelectedIndexChange = { idx -> onSelectManager(managerPkgs[idx]) },
                    items = managerLabels,
                    selectedIndex = managerSelected,
                    title = stringResource(R.string.settings_manual_manager),
                    backdrop = backdrop,
                    enabled = !state.busy,
                    startAction = { PrefIconBadge(MiuixIcons.Symbol.Shield, Color(0xFF10B981)) },
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                GlassDropdownPreference(
                    onSelectedIndexChange = { idx -> onSelectSelinux(selinuxValues[idx]) },
                    items = selinuxLabels,
                    selectedIndex = selinuxSelected,
                    title = stringResource(R.string.row_selinux),
                    backdrop = backdrop,
                    enabled = !state.busy,
                    startAction = { PrefIconBadge(MiuixIcons.Symbol.Lock, Color(0xFFF59E0B)) },
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                GlassDropdownPreference(
                    onSelectedIndexChange = { idx -> onSelectLanguage(langTags[idx]) },
                    items = langLabels,
                    selectedIndex = langSelected,
                    title = stringResource(R.string.settings_language),
                    backdrop = backdrop,
                    enabled = !state.busy,
                    startAction = { PrefIconBadge(MiuixIcons.Symbol.Translate, Color(0xFF3B82F6)) },
                )
            }
        }

        // 3. 更新与关于
        item(key = "sec_about") {
            SmallTitle(
                text = stringResource(R.string.settings_about),
                insideMargin = PaddingValues(start = 8.dp, top = 4.dp, bottom = 0.dp),
            )
        }
        item(key = "card_about") {
            Card(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 22.dp,
            ) {
                SwitchPreference(
                    checked = state.autoUpdate,
                    onCheckedChange = onToggleAutoUpdate,
                    title = stringResource(R.string.row_auto_update),
                    summary = state.appVersionLabel,
                    startAction = { PrefIconBadge(MiuixIcons.Symbol.AppUpdate, Color(0xFF0EA5E9)) },
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                ArrowPreference(
                    title = stringResource(R.string.row_check_update),
                    summary = state.appVersionLabel,
                    startAction = { PrefIconBadge(MiuixIcons.Symbol.AppUpdate, scheme.primary) },
                    onClick = onCheckUpdate,
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                ArrowPreference(
                    title = stringResource(R.string.about_title),
                    summary = stringResource(R.string.row_thanks_summary),
                    startAction = { PrefIconBadge(MiuixIcons.Symbol.Info, Color(0xFF6366F1)) },
                    onClick = onOpenAbout,
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                ArrowPreference(
                    title = stringResource(R.string.row_github),
                    summary = stringResource(R.string.row_github_summary),
                    startAction = { PrefIconBadge(MiuixIcons.Symbol.Link, Color(0xFF64748B)) },
                    onClick = onOpenGithub,
                )
            }
        }
    }

    // 自定义莫奈种子色液态玻璃拾色弹窗
    MonetCustomColorDialog(
        show = showCustomColorDialog,
        initialArgb = if (uiConfig.monetKeyColorArgb != 0L) {
            uiConfig.monetKeyColorArgb
        } else {
            scheme.primary.toArgb().toLong() and 0xFFFFFFFFL
        },
        backdrop = backdrop,
        onDismiss = { showCustomColorDialog = false },
        onResetWallpaper = {
            showCustomColorDialog = false
            onUiConfigChange(uiConfig.copy(monetKeyColorArgb = 0L))
        },
        onConfirm = { pickedArgb ->
            showCustomColorDialog = false
            onUiConfigChange(
                uiConfig.copy(
                    colorSchemeMode = resolveColorSchemeMode(baseThemeIdx, true),
                    monetKeyColorArgb = pickedArgb,
                ),
            )
        },
    )
}

/**
 * 莫奈种子色横向快选栏：跟随壁纸 + 6 个精选预设圆点 + 自定义色盘入口。
 */
@Composable
private fun MonetPaletteStrip(
    selectedArgb: Long,
    onSelectArgb: (Long) -> Unit,
    onOpenCustomPicker: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val isWallpaper = selectedArgb == 0L
    val isCustom = selectedArgb != 0L && selectedArgb !in HanMonetPresetArgbs
    val scroll = rememberScrollState()

    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(scroll)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        // 1. 跟随系统壁纸胶囊
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(
                    if (isWallpaper) scheme.primary.copy(alpha = 0.16f)
                    else scheme.surfaceContainerHigh,
                )
                .border(
                    width = if (isWallpaper) 1.5.dp else 1.dp,
                    color = if (isWallpaper) scheme.primary else scheme.onSurface.copy(alpha = 0.10f),
                    shape = RoundedCornerShape(999.dp),
                )
                .clickable { onSelectArgb(0L) }
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            SymbolGlyph(
                symbol = MiuixIcons.Symbol.ColorFilter,
                tint = if (isWallpaper) scheme.primary else scheme.onSurfaceVariantSummary,
                size = 15.dp,
            )
            Spacer(Modifier.width(5.dp))
            Text(
                text = stringResource(R.string.monet_source_wallpaper),
                fontSize = 12.5.sp,
                fontWeight = if (isWallpaper) FontWeight.SemiBold else FontWeight.Medium,
                color = if (isWallpaper) scheme.primary else scheme.onSurface,
            )
        }

        // 2. 精选预设莫奈色圆点
        HanMonetPresetArgbs.forEach { presetArgb ->
            val presetColor = Color(presetArgb.toInt())
            val selected = selectedArgb == presetArgb
            Box(
                modifier = Modifier
                    .size(34.dp)
                    .clip(CircleShape)
                    .background(presetColor)
                    .then(
                        if (selected) {
                            Modifier.border(2.5.dp, scheme.onSurface, CircleShape)
                        } else {
                            Modifier.border(1.dp, Color.White.copy(alpha = 0.25f), CircleShape)
                        },
                    )
                    .clickable { onSelectArgb(presetArgb) },
                contentAlignment = Alignment.Center,
            ) {
                if (selected) {
                    SymbolGlyph(
                        symbol = MiuixIcons.Symbol.CheckCircleFill,
                        tint = Color.White,
                        size = 18.dp,
                    )
                }
            }
        }

        // 3. 自定义色彩胶囊（带当前自定义色或彩虹渐变圆点）
        val rainbowBrush = remember {
            Brush.sweepGradient(
                listOf(
                    Color(0xFFEF4444),
                    Color(0xFFF59E0B),
                    Color(0xFF10B981),
                    Color(0xFF3B82F6),
                    Color(0xFF8B5CF6),
                    Color(0xFFEC4899),
                    Color(0xFFEF4444),
                ),
            )
        }
        Row(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(
                    if (isCustom) scheme.primary.copy(alpha = 0.16f)
                    else scheme.surfaceContainerHigh,
                )
                .border(
                    width = if (isCustom) 1.5.dp else 1.dp,
                    color = if (isCustom) scheme.primary else scheme.onSurface.copy(alpha = 0.10f),
                    shape = RoundedCornerShape(999.dp),
                )
                .clickable { onOpenCustomPicker() }
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(16.dp)
                    .clip(CircleShape)
                    .then(
                        if (isCustom) Modifier.background(Color(selectedArgb.toInt()))
                        else Modifier.background(rainbowBrush),
                    ),
            )
            Spacer(Modifier.width(6.dp))
            Text(
                text = stringResource(R.string.monet_source_custom),
                fontSize = 12.5.sp,
                fontWeight = if (isCustom) FontWeight.SemiBold else FontWeight.Medium,
                color = if (isCustom) scheme.primary else scheme.onSurface,
            )
        }
    }
}

/**
 * Miuix 原生 HSV 三滑块自定义莫奈种子色液态玻璃弹窗。
 */
@Composable
private fun MonetCustomColorDialog(
    show: Boolean,
    initialArgb: Long,
    backdrop: Backdrop?,
    onDismiss: () -> Unit,
    onResetWallpaper: () -> Unit,
    onConfirm: (Long) -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val initHsv = remember(show, initialArgb) {
        FloatArray(3).also { AndroidColor.colorToHSV(initialArgb.toInt(), it) }
    }
    var hue by remember(show, initialArgb) { mutableFloatStateOf(initHsv[0]) }
    var sat by remember(show, initialArgb) { mutableFloatStateOf(initHsv[1].coerceAtLeast(0.15f)) }
    var value by remember(show, initialArgb) { mutableFloatStateOf(initHsv[2].coerceAtLeast(0.25f)) }

    val previewColor = Color.hsv(
        hue = hue.coerceIn(0f, 360f),
        saturation = sat.coerceIn(0f, 1f),
        value = value.coerceIn(0f, 1f),
    )
    val previewArgb = (previewColor.toArgb().toLong() and 0x00FFFFFFL) or 0xFF000000L
    val hexText = String.format(Locale.US, "#%06X", previewArgb and 0xFFFFFFL)

    GlassDialog(
        show = show,
        onDismissRequest = onDismiss,
        backdrop = backdrop,
        title = stringResource(R.string.monet_picker_title),
        summary = stringResource(R.string.monet_picker_summary),
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 实时色块与 Hex 数值预览条
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .squircleBackground(scheme.surfaceContainerHigh.copy(alpha = 0.72f), 14.dp)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Box(
                        modifier = Modifier
                            .size(28.dp)
                            .clip(CircleShape)
                            .background(previewColor)
                            .border(1.5.dp, Color.White.copy(alpha = 0.4f), CircleShape),
                    )
                    Spacer(Modifier.width(10.dp))
                    Text(
                        text = hexText,
                        fontFamily = FontFamily.Monospace,
                        fontSize = 15.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = scheme.onSurface,
                    )
                }
                Text(
                    text = "H ${hue.toInt()}° · S ${(sat * 100).toInt()}% · V ${(value * 100).toInt()}%",
                    fontSize = 11.5.sp,
                    color = scheme.onSurfaceVariantSummary,
                    style = MiuixTheme.textStyles.body2.copy(fontFeatureSettings = "tnum"),
                )
            }

            // Miuix 原生 HSV 触感滑条
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.monet_hue),
                    fontSize = 12.sp,
                    color = scheme.onSurfaceVariantSummary,
                )
                HsvHueSlider(
                    currentHue = hue,
                    onHueChanged = { hue = it },
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.monet_saturation),
                    fontSize = 12.sp,
                    color = scheme.onSurfaceVariantSummary,
                )
                HsvSaturationSlider(
                    currentHue = hue,
                    currentSaturation = sat,
                    onSaturationChanged = { sat = it },
                )
            }
            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = stringResource(R.string.monet_value),
                    fontSize = 12.sp,
                    color = scheme.onSurfaceVariantSummary,
                )
                HsvValueSlider(
                    currentHue = hue,
                    currentSaturation = sat,
                    currentValue = value,
                    onValueChanged = { value = it },
                )
            }

            Spacer(Modifier.height(4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                GlassDialogButton(
                    onClick = onResetWallpaper,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = stringResource(R.string.monet_reset_wallpaper),
                        style = MiuixTheme.textStyles.button,
                    )
                }
                GlassDialogButton(
                    onClick = { onConfirm(previewArgb) },
                    role = GlassDialogButtonRole.Primary,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = stringResource(R.string.risk_confirm),
                        style = MiuixTheme.textStyles.button,
                    )
                }
            }
        }
    }
}

@Composable
private fun PrefIconBadge(
    symbol: VariableSymbol,
    accent: Color,
) {
    Box(
        modifier = Modifier
            .padding(end = 12.dp)
            .size(34.dp)
            .squircleBackground(accent.copy(alpha = 0.14f), 11.dp),
        contentAlignment = Alignment.Center,
    ) {
        SymbolGlyph(
            symbol = symbol,
            tint = accent,
            size = 18.dp,
        )
    }
}
