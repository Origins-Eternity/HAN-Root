package com.sunday.hanroot.ui

import android.app.Activity
import android.os.Build
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.asPaddingValues
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.core.view.WindowCompat
import com.sunday.hanroot.R
import com.sunday.hanroot.RootEngine
import com.sunday.hanroot.ui.liquid.IosFloatingBottomBar
import com.sunday.hanroot.ui.liquid.IosFloatingBottomBarItem
import kotlinx.coroutines.launch
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SnackbarHost
import top.yukonga.miuix.kmp.basic.SnackbarHostState
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.glass.GlassNavigationBar
import top.yukonga.miuix.kmp.glass.GlassNavigationItem
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Copy
import top.yukonga.miuix.kmp.icon.symbol.Filter
import top.yukonga.miuix.kmp.icon.symbol.GridView
import top.yukonga.miuix.kmp.icon.symbol.Home
import top.yukonga.miuix.kmp.icon.symbol.Layers
import top.yukonga.miuix.kmp.icon.symbol.Log
import top.yukonga.miuix.kmp.icon.symbol.Power
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Settings
import top.yukonga.miuix.kmp.icon.symbol.Share
import top.yukonga.miuix.kmp.icon.symbol.Shield
import top.yukonga.miuix.kmp.material.isRuntimeShaderSupported
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.toImageVector
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

/**
 * HAN Root 根应用容器（Miuix 0.9.5-rc08 液态玻璃原生架构）：
 * - 默认全程启用 HyperOS 连续曲率超椭圆轮廓；
 * - 支持莫奈壁纸取色 / 预设 / 自定义种子色与深色模式 OLED 纯黑背景；
 * - 单行左对齐液态玻璃顶栏（HanGlassTopBar）将大标题与放大协调的右侧按钮合并同行；
 * - 移除未绑定的 scrollBehavior，确保 4 个页面原生流畅滚动；
 * - 底栏仅在 GlassNavigationBar 圆角胶囊内部应用实时液态折射模糊，胶囊外保持清晰正常。
 */
@Composable
fun HanRootApp(
    controller: HanRootController,
) {
    val context = LocalContext.current.applicationContext
    var uiConfig by rememberSaveable(stateSaver = MiuixUiConfigSaver) {
        mutableStateOf(loadMiuixUiConfig(context))
    }
    LaunchedEffect(uiConfig) { saveMiuixUiConfig(context, uiConfig) }

    val themeController = remember(uiConfig.colorSchemeMode, uiConfig.monetKeyColorArgb) {
        ThemeController(
            colorSchemeMode = uiConfig.colorSchemeMode,
            keyColor = uiConfig.resolvedKeyColor,
        )
    }
    val isDark = uiConfig.colorSchemeMode.isDarkActive()
    val pureBlackActive = isDark && uiConfig.pureBlackDark
    val semantics = rememberHanSemanticColors(isDark = isDark, pureBlack = pureBlackActive)

    val view = LocalView.current
    SideEffect {
        val window = (view.context as? Activity)?.window ?: return@SideEffect
        val insets = WindowCompat.getInsetsController(window, view)
        insets.isAppearanceLightStatusBars = !isDark
        insets.isAppearanceLightNavigationBars = !isDark
    }

    val state = controller.uiState
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()
    var filterMenuOpen by remember { mutableStateOf(false) }
    var powerMenuOpen by remember { mutableStateOf(false) }
    var compatMenuOpen by remember { mutableStateOf(false) }

    DisposableEffect(controller, snackbarHostState) {
        controller.onShowMessage = { msg ->
            scope.launch { snackbarHostState.showSnackbar(msg) }
        }
        onDispose { controller.onShowMessage = null }
    }

    CompositionLocalProvider(LocalSquircleEnabled provides true) {
        MiuixTheme(controller = themeController) {
            val baseColors = MiuixTheme.colorScheme
            // 直接读取 State 属性生成纯黑覆写，确保在纯黑深色模式下切换莫奈种子色也能即时响应
            val resolvedColors = if (pureBlackActive) baseColors.toPureBlackDarkColors() else baseColors

            MiuixTheme(colors = resolvedColors) {
                val glassSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                val blurEnabled = uiConfig.enableProgressiveBlur && glassSupported
                val contentBackdrop = if (blurEnabled) {
                    rememberLayerBackdrop(backgroundColor = resolvedColors.surface)
                } else {
                    null
                }
                val ambientBackdrop = if (blurEnabled) rememberLayerBackdrop() else null

                // 为 4 个页签分别保留独立滚动位置
                val statusListState = rememberLazyListState()
                val logListState = rememberLazyListState()
                val featureListState = rememberLazyListState()
                val settingsListState = rememberLazyListState()

                val activeListState = when (state.currentTab) {
                    0 -> statusListState
                    1 -> logListState
                    2 -> featureListState
                    else -> settingsListState
                }
                val isContentScrolled by remember(activeListState) {
                    derivedStateOf { activeListState.canScrollBackward }
                }

                // 缓存 HyperOS Symbol 矢量图标供 GlassNavigationBar 使用
                val statusIcon = remember { MiuixIcons.Symbol.Home.toImageVector(weight = SymbolWeights.Medium) }
                val logIcon = remember { MiuixIcons.Symbol.Log.toImageVector(weight = SymbolWeights.Medium) }
                val featureIcon = remember { MiuixIcons.Symbol.GridView.toImageVector(weight = SymbolWeights.Medium) }
                val settingsIcon = remember { MiuixIcons.Symbol.Settings.toImageVector(weight = SymbolWeights.Medium) }

                val navItems = listOf(
                    GlassNavigationItem(statusIcon, stringResource(R.string.nav_status)),
                    GlassNavigationItem(logIcon, stringResource(R.string.nav_run)),
                    GlassNavigationItem(featureIcon, stringResource(R.string.nav_feature)),
                    GlassNavigationItem(settingsIcon, stringResource(R.string.nav_settings)),
                )

                val topBarTitle = when (state.currentTab) {
                    0 -> stringResource(R.string.app_name)
                    1 -> stringResource(R.string.card_log)
                    2 -> stringResource(R.string.nav_feature)
                    else -> stringResource(R.string.settings_title)
                }
                val topBarSubtitle = when (state.currentTab) {
                    0 -> stringResource(R.string.exploit_name)
                    1 -> if (state.logSubTab == 0) stringResource(R.string.log_live_tab) else stringResource(R.string.log_history_tab)
                    2 -> stringResource(R.string.feature_lsp_card)
                    else -> state.appVersionLabel
                }

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    snackbarHost = { SnackbarHost(state = snackbarHostState) },
                    topBar = {
                        HanGlassTopBar(
                            title = topBarTitle,
                            subtitle = topBarSubtitle,
                            isContentScrolled = isContentScrolled,
                            backdrop = contentBackdrop,
                            blurEnabled = blurEnabled,
                            actions = when (state.currentTab) {
                                0 -> {
                                    {
                                        Box {
                                            HanTopBarActionButton(
                                                symbol = MiuixIcons.Symbol.Power,
                                                backdrop = contentBackdrop,
                                                onClick = { powerMenuOpen = true },
                                            )
                                            FloatingOptionMenu(
                                                expanded = powerMenuOpen,
                                                onDismiss = { powerMenuOpen = false },
                                                options = listOf(
                                                    Triple("soft", stringResource(R.string.soft_restart), semantics.neutral),
                                                    Triple("restart", stringResource(R.string.restart), semantics.warn),
                                                    Triple("off", stringResource(R.string.power_off), semantics.fail),
                                                ),
                                                onSelect = { key ->
                                                    when (key) {
                                                        "soft" -> controller.requestSoftRestart()
                                                        "restart" -> controller.requestRestart()
                                                        "off" -> controller.requestPowerOff()
                                                    }
                                                },
                                            )
                                        }
                                    }
                                }
                                1 -> {
                                    {
                                        if (state.logSubTab == 1) {
                                            // 历史档案：右上角筛选按钮（全部日志 / 成功 / 失败）
                                            Box {
                                                HanTopBarActionButton(
                                                    symbol = MiuixIcons.Symbol.Filter,
                                                    backdrop = contentBackdrop,
                                                    buttonSize = 44.dp,
                                                    iconSize = 21.dp,
                                                    onClick = { filterMenuOpen = true },
                                                )
                                                if (filterMenuOpen) {
                                                    Popup(
                                                        alignment = Alignment.TopEnd,
                                                        offset = IntOffset(0, 52),
                                                        onDismissRequest = { filterMenuOpen = false },
                                                    ) {
                                                        val opts = listOf(
                                                            "all" to R.string.history_filter_all,
                                                            "success" to R.string.history_filter_success,
                                                            "failed" to R.string.history_filter_failed,
                                                        )
                                                        Card(
                                                            modifier = Modifier.fillMaxWidth(0.45f),
                                                            cornerRadius = 16.dp,
                                                        ) {
                                                            opts.forEachIndexed { idx, (key, labelRes) ->
                                                                Row(
                                                                    modifier = Modifier
                                                                        .fillMaxWidth()
                                                                        .clickable {
                                                                            controller.setHistoryFilter(key)
                                                                            filterMenuOpen = false
                                                                        }
                                                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                                                    verticalAlignment = Alignment.CenterVertically,
                                                                ) {
                                                                    Text(
                                                                        text = stringResource(labelRes),
                                                                        fontSize = 14.sp,
                                                                        fontWeight = if (state.historyFilter == key) {
                                                                            androidx.compose.ui.text.font.FontWeight.SemiBold
                                                                        } else {
                                                                            androidx.compose.ui.text.font.FontWeight.Normal
                                                                        },
                                                                        color = if (state.historyFilter == key) {
                                                                            MiuixTheme.colorScheme.primary
                                                                        } else {
                                                                            MiuixTheme.colorScheme.onSurface
                                                                        },
                                                                    )
                                                                }
                                                                if (idx != opts.lastIndex) {
                                                                    HorizontalDivider(modifier = Modifier.padding(horizontal = 12.dp))
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                        } else {
                                            HanTopBarActionButton(
                                                symbol = MiuixIcons.Symbol.Copy,
                                                backdrop = contentBackdrop,
                                                buttonSize = 44.dp,
                                                iconSize = 21.dp,
                                                onClick = { controller.copyLog() },
                                            )
                                            HanTopBarActionButton(
                                                symbol = MiuixIcons.Symbol.Share,
                                                backdrop = contentBackdrop,
                                                buttonSize = 44.dp,
                                                iconSize = 21.dp,
                                                onClick = { controller.shareCurrentLog() },
                                            )
                                        }
                                    }
                                }
                                2 -> {
                                    {
                                        HanTopBarActionButton(
                                            symbol = MiuixIcons.Symbol.Refresh,
                                            backdrop = contentBackdrop,
                                            onClick = {
                                                controller.refresh()
                                                controller.refreshNetStatus()
                                            },
                                        )
                                    }
                                }
                                else -> null
                            },
                        )
                    },
                    bottomBar = {
                        if (blurEnabled && uiConfig.iosBottomBar && contentBackdrop != null) {
                            // 移植自 KernelSU 的 iOS 液态玻璃悬浮底栏（透镜折射 + 色散 + 重力高光 + 阻尼滑动指示胶囊）
                            val navInset = WindowInsets.navigationBars.asPaddingValues().calculateBottomPadding()
                            val bottomPadding = if (navInset != 0.dp) 8.dp + navInset else 28.dp
                            Box(
                                modifier = Modifier.fillMaxWidth(),
                                contentAlignment = Alignment.BottomCenter,
                            ) {
                                IosFloatingBottomBar(
                                    modifier = Modifier
                                        .padding(start = 28.dp, end = 28.dp, bottom = bottomPadding)
                                        .pointerInput(Unit) { detectTapGestures { } },
                                    selectedIndex = state.currentTab,
                                    onSelected = { controller.selectTab(it) },
                                    backdrop = contentBackdrop,
                                    tabsCount = navItems.size,
                                    isDark = isDark,
                                    isBlurEnabled = isRuntimeShaderSupported(),
                                ) { activateTab ->
                                    navItems.forEachIndexed { index, item ->
                                        IosFloatingBottomBarItem(
                                            selected = state.currentTab == index,
                                            onClick = { activateTab(index) },
                                            modifier = Modifier.defaultMinSize(minWidth = 76.dp),
                                        ) {
                                            Icon(
                                                imageVector = item.icon,
                                                contentDescription = item.label,
                                            )
                                            Text(
                                                text = item.label.orEmpty(),
                                                fontSize = 11.sp,
                                                lineHeight = 14.sp,
                                                maxLines = 1,
                                                softWrap = false,
                                                overflow = TextOverflow.Visible,
                                            )
                                        }
                                    }
                                }
                            }
                        } else {
                            // 默认 Miuix 液态玻璃底栏：仅圆角胶囊自身进行液态模糊与折射，胶囊外部保持清晰正常
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(horizontal = 24.dp),
                                contentAlignment = Alignment.BottomCenter,
                            ) {
                                GlassNavigationBar(
                                    items = navItems,
                                    selectedIndex = state.currentTab,
                                    onSelect = { controller.selectTab(it) },
                                    backdrop = contentBackdrop,
                                )
                            }
                        }
                    },
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .then(if (contentBackdrop != null) Modifier.layerBackdrop(contentBackdrop) else Modifier),
                    ) {
                        AmbientAtmosphereBackdrop(
                            rootDone = state.rootDone,
                            busy = state.busy,
                            flowFailed = state.flowFailed,
                            isDark = isDark,
                            pureBlack = pureBlackActive,
                            modifier = if (ambientBackdrop != null) Modifier.layerBackdrop(ambientBackdrop) else Modifier,
                        )

                        when (state.currentTab) {
                            0 -> StatusTab(
                                state = state,
                                semantics = semantics,
                                listState = statusListState,
                                contentPadding = innerPadding,
                                onStartRoot = { controller.requestStartRoot() },
                                onShizukuClick = { controller.openOrRequestShizuku() },
                                onCompatClick = { compatMenuOpen = true },
                            )
                            1 -> LogTab(
                                state = state,
                                semantics = semantics,
                                backdrop = ambientBackdrop,
                                listState = logListState,
                                contentPadding = innerPadding,
                                onSelectSubTab = { controller.selectLogSubTab(it) },
                                onToggleSort = { controller.toggleHistorySort() },
                                onViewFile = { controller.viewHistoryFile(it) },
                                onShareFile = { controller.shareLogFile(it) },
                            )
                            2 -> FeatureTab(
                                state = state,
                                semantics = semantics,
                                listState = featureListState,
                                contentPadding = innerPadding,
                                onFixLsposed = { controller.fixLsposed() },
                                onFixNetwork = { controller.fixNetwork() },
                            )
                            else -> SettingsTab(
                                state = state,
                                uiConfig = uiConfig,
                                backdrop = contentBackdrop,
                                listState = settingsListState,
                                contentPadding = innerPadding,
                                onUiConfigChange = { uiConfig = it },
                                onSelectLanguage = { controller.setLanguage(it) },
                                onSelectManager = { controller.setManualManager(it) },
                                onSelectSelinux = { controller.setSelinuxMode(it) },
                                onToggleAutoUpdate = { controller.setAutoUpdate(it) },
                                onCheckUpdate = { controller.checkForUpdate(silent = false) },
                                onOpenAbout = { controller.openAboutPage() },
                                onOpenGithub = { controller.openGithub() },
                            )
                        }
                    }

                    // 内核兼容悬浮选项（替代原底部面板，无图标）
                    val compat194 = stringResource(R.string.compat_ok)
                    val compat180 = stringResource(R.string.compat_ok_515180)
                    val compat510 = stringResource(R.string.compat_ok_510)
                    FloatingOptionMenu(
                        expanded = compatMenuOpen,
                        onDismiss = { compatMenuOpen = false },
                        options = listOf(
                            Triple("515194", compat194, semantics.neutral),
                            Triple("515180", compat180, semantics.neutral),
                            Triple("510", compat510, semantics.neutral),
                        ),
                        selectedKey = when (state.kernelMode) {
                            RootEngine.KernelMode.TARGET_515194 -> "515194"
                            RootEngine.KernelMode.TARGET_515180 -> "515180"
                            RootEngine.KernelMode.KSU_510 -> "510"
                            else -> null
                        },
                        onSelect = { key ->
                            controller.confirmCurrentCompat(
                                when (key) {
                                    "515194" -> compat194
                                    "515180" -> compat180
                                    else -> compat510
                                },
                            )
                        },
                        onlySelectedClickable = true,
                    )

                    // 全套液态玻璃弹层挂在 Scaffold 作用域内以接入 MiuixPopupHost
                    HanRootDialogs(
                        state = state,
                        semantics = semantics,
                        backdrop = contentBackdrop,
                        progressiveBlur = blurEnabled,
                        controller = controller,
                    )
                }
            }
        }
    }
}

/** 无图标的悬浮选项菜单（与设置页/历史筛选一致的轻量 Popup 风格） */
@Composable
private fun FloatingOptionMenu(
    expanded: Boolean,
    onDismiss: () -> Unit,
    options: List<Triple<String, String, Color>>,
    selectedKey: String? = null,
    onlySelectedClickable: Boolean = false,
    onSelect: (String) -> Unit,
) {
    if (!expanded) return
    val scheme = MiuixTheme.colorScheme
    Popup(
        alignment = Alignment.TopEnd,
        offset = IntOffset(0, 52),
        onDismissRequest = onDismiss,
    ) {
        Card(
            modifier = Modifier.fillMaxWidth(0.5f),
            cornerRadius = 16.dp,
        ) {
            options.forEachIndexed { idx, (key, label, color) ->
                val selected = key == selectedKey
                val enabled = !onlySelectedClickable || selected
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .then(if (enabled) Modifier.clickable { onSelect(key); onDismiss() } else Modifier)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = label,
                        fontSize = 14.sp,
                        fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.SemiBold
                        else androidx.compose.ui.text.font.FontWeight.Normal,
                        color = if (selected) scheme.primary else color,
                    )
                }
                if (idx != options.lastIndex) {
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 12.dp))
                }
            }
        }
    }
}
