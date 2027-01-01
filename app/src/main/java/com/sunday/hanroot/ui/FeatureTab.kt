package com.sunday.hanroot.ui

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
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathNode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sunday.hanroot.R
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Icon
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.MobileNetwork
import top.yukonga.miuix.kmp.icon.symbol.NetworkDiagnostics
import top.yukonga.miuix.kmp.icon.symbol.Tune
import top.yukonga.miuix.kmp.icon.symbol.Wifi73Bars
import top.yukonga.miuix.kmp.squircle.squircleBackground
import top.yukonga.miuix.kmp.theme.MiuixTheme

/** 模块图标：拼图块（Material Design Extension 标准矢量路径） */
private val ModulePuzzleVector by lazy {
    fun m(x: Float, y: Float) = PathNode.MoveTo(x, y)
    fun l(x: Float, y: Float) = PathNode.LineTo(x, y)
    fun c(x1: Float, y1: Float, x2: Float, y2: Float, x3: Float, y3: Float) =
        PathNode.CurveTo(x1, y1, x2, y2, x3, y3)
    val nodes = listOf(
        m(20.5f, 11f), l(19f, 11f), l(19f, 7f),
        c(19f, 5.9f, 18.1f, 5f, 17f, 5f),
        l(13f, 5f), l(13f, 3.5f),
        c(13f, 2.12f, 11.88f, 1f, 10.5f, 1f),
        c(9.12f, 1f, 8f, 2.12f, 8f, 3.5f),
        l(8f, 5f), l(4f, 5f),
        c(2.9f, 5f, 2f, 5.9f, 2f, 7f),
        l(2f, 10.8f), l(3.5f, 10.8f),
        c(4.99f, 10.8f, 6.2f, 12.01f, 6.2f, 13.5f),
        c(6.2f, 14.99f, 4.99f, 16.2f, 3.5f, 16.2f),
        l(2f, 16.2f), l(2f, 20f),
        c(2f, 21.1f, 2.9f, 22f, 4f, 22f),
        l(7.8f, 22f), l(7.8f, 20.5f),
        c(7.8f, 19.01f, 9.01f, 17.8f, 10.5f, 17.8f),
        c(11.99f, 17.8f, 13.2f, 19.01f, 13.2f, 20.5f),
        l(13.2f, 22f), l(17f, 22f),
        c(18.1f, 22f, 19f, 21.1f, 19f, 20f),
        l(19f, 16f), l(20.5f, 16f),
        c(21.88f, 16f, 23f, 14.88f, 23f, 13.5f),
        c(23f, 12.12f, 21.88f, 11f, 20.5f, 11f),
        PathNode.Close,
    )
    ImageVector.Builder(
        name = "ModulePuzzle",
        defaultWidth = 24.dp,
        defaultHeight = 24.dp,
        viewportWidth = 24f,
        viewportHeight = 24f,
    ).addPath(pathData = nodes, fill = SolidColor(Color.Black)).build()
}

@Composable
private fun ModulePuzzleIcon(tint: Color) {
    Icon(
        imageVector = ModulePuzzleVector,
        contentDescription = null,
        tint = tint,
        modifier = Modifier.size(18.dp),
    )
}

/**
 * 工具箱页（Feature Tab）：
 * - 模块框架卡片（LSPosed / Zygisk 状态双徽标 + 一键修复）
 * - 网络诊断卡片（无线接口、默认路由、连通性实时检测 + 一键修复）
 */
@Composable
fun FeatureTab(
    state: HanRootUiState,
    semantics: HanSemanticColors,
    listState: LazyListState,
    contentPadding: PaddingValues,
    onFixLsposed: () -> Unit,
    onFixNetwork: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val zv = state.featureVersions.zygisk
    val lv = state.featureVersions.lsposed

    val lspStatusText = when {
        !state.rootDone -> stringResource(R.string.lsposed_need_root)
        state.lsposedActive -> if (lv.isEmpty()) stringResource(R.string.ready)
        else "$lv（${stringResource(R.string.ready)}）"
        lv.isEmpty() -> stringResource(R.string.need_fix)
        else -> "$lv（${stringResource(R.string.need_fix)}）"
    }
    val (lspAccent, lspBg, lspBadge) = when {
        !state.rootDone -> Triple(semantics.neutral, semantics.neutralContainer, stringResource(R.string.lsposed_not_ready))
        state.lsposedActive -> Triple(semantics.ok, semantics.okContainer, stringResource(R.string.ready))
        else -> Triple(semantics.warn, semantics.warnContainer, stringResource(R.string.need_fix))
    }

    val zygiskStatusText = when {
        !state.rootDone -> stringResource(R.string.lsposed_need_root)
        zv.isEmpty() -> stringResource(R.string.lsposed_not_ready)
        else -> "$zv（${stringResource(if (state.zygiskReady) R.string.feature_zygisk_loaded else R.string.need_soft_reboot)}）"
    }
    val (zygAccent, zygBg, zygBadge) = when {
        !state.rootDone || zv.isEmpty() -> Triple(semantics.neutral, semantics.neutralContainer, stringResource(R.string.lsposed_not_ready))
        state.zygiskReady -> Triple(semantics.ok, semantics.okContainer, stringResource(R.string.feature_zygisk_loaded))
        else -> Triple(semantics.warn, semantics.warnContainer, stringResource(R.string.need_soft_reboot))
    }

    val canFixLsp = state.rootDone && !state.lsposedActive && !state.lspFixing && !state.busy
    val lspBtnText = when {
        state.lspFixing -> stringResource(R.string.lsposed_fixing)
        state.lsposedActive -> stringResource(R.string.lsposed_ready)
        !state.rootDone -> stringResource(R.string.lsposed_need_root)
        else -> stringResource(R.string.btn_fix_lsp)
    }

    // 网络正常（默认网络存在且外网/DNS 通）时按钮置灰不可点；异常或默认网络缺失才可点
    val canFixNet = state.rootDone && !state.netFixing && !state.busy && !state.netHealthy
    val netBtnText = when {
        state.netFixing -> stringResource(R.string.net_fix_running)
        state.rootDone && state.netHealthy -> stringResource(R.string.net_ok_button)
        else -> stringResource(R.string.btn_fix_network)
    }
    val (netAccent, netBg) = when (state.netConnLevel) {
        1 -> semantics.ok to semantics.okContainer
        2 -> semantics.warn to semantics.warnContainer
        3 -> semantics.fail to semantics.failContainer
        else -> semantics.neutral to semantics.neutralContainer
    }

    LazyColumn(
        state = listState,
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            top = contentPadding.calculateTopPadding() + 8.dp,
            bottom = contentPadding.calculateBottomPadding() + 28.dp,
            start = 16.dp,
            end = 16.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        // 1. 模块框架
        item(key = "lsp_header") {
            SmallTitle(
                text = stringResource(R.string.feature_lsp_card),
                insideMargin = PaddingValues(start = 8.dp, top = 2.dp, bottom = 0.dp),
            )
        }
        item(key = "lsp_card") {
            Card(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 22.dp,
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    FeatureStatusRow(
                        icon = { ModulePuzzleIcon(tint = it) },
                        title = stringResource(R.string.feature_lsp_status),
                        subtitle = lspStatusText,
                        badge = lspBadge,
                        accent = lspAccent,
                        container = lspBg,
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    FeatureStatusRow(
                        icon = { ModulePuzzleIcon(tint = it) },
                        title = stringResource(R.string.feature_zygisk_status),
                        subtitle = zygiskStatusText,
                        badge = zygBadge,
                        accent = zygAccent,
                        container = zygBg,
                    )
                    Box(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 16.dp)) {
                        Button(
                            onClick = onFixLsposed,
                            enabled = canFixLsp,
                            modifier = Modifier.fillMaxWidth(),
                            cornerRadius = 15.dp,
                            minHeight = 48.dp,
                            colors = if (canFixLsp) {
                                ButtonDefaults.buttonColorsPrimary()
                            } else {
                                ButtonDefaults.buttonColors()
                            },
                        ) {
                            if (state.lspFixing) {
                                InfiniteProgressIndicator(
                                    color = scheme.onSurfaceVariantSummary,
                                    size = 18.dp,
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(
                                text = lspBtnText,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (canFixLsp) scheme.onPrimary else scheme.disabledOnSecondaryVariant,
                            )
                        }
                    }
                }
            }
        }

        // 2. 网络诊断与修复
        item(key = "net_header") {
            SmallTitle(
                text = stringResource(R.string.feature_net_card),
                insideMargin = PaddingValues(start = 8.dp, top = 4.dp, bottom = 0.dp),
            )
        }
        item(key = "net_card") {
            Card(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 22.dp,
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    TelemetryRow(
                        icon = MiuixIcons.Symbol.Wifi73Bars,
                        label = stringResource(R.string.feature_net_iface),
                        value = state.netIface,
                        // 网络图标随状态自动红/绿切换
                        accent = if (!state.rootDone) semantics.neutral
                        else if (state.netHealthy) semantics.ok else semantics.fail,
                        valueColor = if (!state.rootDone) scheme.onSurface
                        else if (state.netHealthy) semantics.ok else semantics.fail,
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    TelemetryRow(
                        icon = MiuixIcons.Symbol.Tune,
                        label = stringResource(R.string.feature_net_route),
                        value = state.netRoute,
                        accent = when (state.netRouteOk) {
                            true -> semantics.ok
                            false -> semantics.fail
                            null -> semantics.neutral
                        },
                        valueColor = when (state.netRouteOk) {
                            true -> semantics.ok
                            false -> semantics.fail
                            null -> scheme.onSurface
                        },
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    TelemetryRow(
                        icon = MiuixIcons.Symbol.MobileNetwork,
                        label = stringResource(R.string.feature_net_mobile),
                        value = state.netMobile.ifEmpty { stringResource(R.string.dash) },
                        accent = if (state.netHealthy) semantics.ok else semantics.neutral,
                    )
                    HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    // 连通性与上方遥测行保持一致的字体样式
                    TelemetryRow(
                        icon = MiuixIcons.Symbol.NetworkDiagnostics,
                        label = stringResource(R.string.feature_net_conn),
                        value = state.netConn,
                        accent = netAccent,
                        valueColor = netAccent,
                    )
                    Box(modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 6.dp, bottom = 16.dp)) {
                        Button(
                            onClick = onFixNetwork,
                            enabled = canFixNet,
                            modifier = Modifier.fillMaxWidth(),
                            cornerRadius = 15.dp,
                            minHeight = 48.dp,
                            colors = if (canFixNet) {
                                ButtonDefaults.buttonColorsPrimary()
                            } else {
                                ButtonDefaults.buttonColors()
                            },
                        ) {
                            if (state.netFixing) {
                                InfiniteProgressIndicator(
                                    color = scheme.onSurfaceVariantSummary,
                                    size = 18.dp,
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(
                                text = netBtnText,
                                fontSize = 15.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = if (canFixNet) scheme.onPrimary else scheme.disabledOnSecondaryVariant,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun FeatureStatusRow(
    icon: @Composable (Color) -> Unit,
    title: String,
    subtitle: String,
    badge: String,
    accent: Color,
    container: Color,
) {
    val scheme = MiuixTheme.colorScheme
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .squircleBackground(container, 11.dp),
            contentAlignment = Alignment.Center,
        ) {
            icon(accent)
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = title,
                fontSize = 12.sp,
                color = scheme.onSurfaceVariantSummary,
                maxLines = 1,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = subtitle,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = scheme.onSurface,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                style = MiuixTheme.textStyles.body2.copy(fontFeatureSettings = "tnum"),
            )
        }
        Spacer(Modifier.width(8.dp))
        StatusPill(
            text = badge,
            accent = accent,
            container = container,
        )
    }
}
