package com.sunday.hanroot.ui

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sunday.hanroot.R
import com.sunday.hanroot.RootEngine
import kotlinx.coroutines.delay
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.glass.GlassBottomSheet
import top.yukonga.miuix.kmp.glass.GlassCard
import top.yukonga.miuix.kmp.glass.GlassDialog
import top.yukonga.miuix.kmp.glass.GlassDialogButton
import top.yukonga.miuix.kmp.glass.GlassDialogButtonRole
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.CheckCircleFill
import top.yukonga.miuix.kmp.icon.symbol.Close
import top.yukonga.miuix.kmp.icon.symbol.Copy
import top.yukonga.miuix.kmp.icon.symbol.Power
import top.yukonga.miuix.kmp.icon.symbol.Refresh
import top.yukonga.miuix.kmp.icon.symbol.Rocket
import top.yukonga.miuix.kmp.icon.symbol.Share
import top.yukonga.miuix.kmp.icon.symbol.Shield
import top.yukonga.miuix.kmp.squircle.squircleBackground
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType

/**
 * 集中管理全部液态玻璃弹层（Miuix GlassDialog & GlassBottomSheet）。
 */
@Composable
fun HanRootDialogs(
    state: HanRootUiState,
    semantics: HanSemanticColors,
    backdrop: Backdrop?,
    progressiveBlur: Boolean,
    controller: HanRootController,
) {
    val scheme = MiuixTheme.colorScheme

    // 1. 风险提示液态玻璃弹窗（3 秒倒计时后解锁确认按钮）
    var riskSeconds by remember(state.showRiskDialog) { mutableIntStateOf(3) }
    LaunchedEffect(state.showRiskDialog) {
        if (state.showRiskDialog) {
            riskSeconds = 3
            while (riskSeconds > 0) {
                delay(1000)
                riskSeconds--
            }
        }
    }
    GlassDialog(
        show = state.showRiskDialog,
        onDismissRequest = { controller.dismissRiskDialog() },
        backdrop = backdrop,
        title = stringResource(R.string.risk_title),
        summary = stringResource(R.string.risk_message),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GlassDialogButton(
                onClick = { controller.dismissRiskDialog() },
                modifier = Modifier.weight(1f),
            ) {
                Text(text = stringResource(R.string.risk_cancel), style = MiuixTheme.textStyles.button)
            }
            GlassDialogButton(
                onClick = { controller.confirmRiskAndStart() },
                enabled = riskSeconds <= 0,
                role = GlassDialogButtonRole.Destructive,
                modifier = Modifier.weight(1f),
            ) {
                Text(
                    text = if (riskSeconds > 0) {
                        stringResource(R.string.risk_countdown, riskSeconds)
                    } else {
                        stringResource(R.string.risk_confirm)
                    },
                    style = MiuixTheme.textStyles.button,
                )
            }
        }
    }

    // 2. 免费/反倒卖声明液态玻璃弹窗
    GlassDialog(
        show = state.showFreeNotice,
        onDismissRequest = { controller.dismissFreeNotice(noMore = false) },
        backdrop = backdrop,
        title = stringResource(R.string.free_notice_title),
        summary = stringResource(R.string.free_notice_content),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            GlassDialogButton(
                onClick = { controller.dismissFreeNotice(noMore = false) },
                modifier = Modifier.weight(1f),
            ) {
                Text(text = stringResource(R.string.free_notice_ok), style = MiuixTheme.textStyles.button)
            }
            GlassDialogButton(
                onClick = { controller.dismissFreeNotice(noMore = true) },
                role = GlassDialogButtonRole.Primary,
                modifier = Modifier.weight(1f),
            ) {
                Text(text = stringResource(R.string.free_notice_no_more), style = MiuixTheme.textStyles.button)
            }
        }
    }

    // 3. 通用二次确认液态玻璃弹窗
    val confirm = state.confirmDialog
    GlassDialog(
        show = confirm != null,
        onDismissRequest = { controller.dismissConfirmDialog() },
        backdrop = backdrop,
        title = confirm?.title,
        summary = confirm?.message,
    ) {
        if (confirm != null) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                if (confirm.showCancel) {
                    GlassDialogButton(
                        onClick = { controller.dismissConfirmDialog() },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(
                            text = confirm.cancelLabel ?: stringResource(R.string.risk_cancel),
                            style = MiuixTheme.textStyles.button,
                        )
                    }
                }
                GlassDialogButton(
                    onClick = {
                        controller.dismissConfirmDialog()
                        confirm.onConfirm()
                    },
                    role = if (confirm.destructive) {
                        GlassDialogButtonRole.Destructive
                    } else {
                        GlassDialogButtonRole.Primary
                    },
                    modifier = Modifier.weight(1f),
                ) {
                    Text(
                        text = confirm.confirmLabel ?: stringResource(
                            if (confirm.showCancel) R.string.risk_confirm else R.string.update_ok,
                        ),
                        style = MiuixTheme.textStyles.button,
                    )
                }
            }
        }
    }

    // 4. 更新检查液态玻璃弹窗
    val upd = state.updateDialog
    GlassDialog(
        show = upd != null,
        onDismissRequest = { controller.dismissUpdateDialog() },
        backdrop = backdrop,
        title = when (upd) {
            is UpdateDialogData.Available -> stringResource(R.string.update_found_title, upd.info.tag)
            is UpdateDialogData.UpToDate -> stringResource(R.string.update_latest_title)
            null -> null
        },
        summary = when (upd) {
            is UpdateDialogData.Available -> stringResource(R.string.update_found_message, upd.currentVersion, upd.notesText)
            is UpdateDialogData.UpToDate -> stringResource(R.string.update_latest_message, upd.currentVersion)
            null -> null
        },
    ) {
        when (upd) {
            is UpdateDialogData.Available -> {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    GlassDialogButton(
                        onClick = { controller.dismissUpdateDialog() },
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(text = stringResource(R.string.update_later), style = MiuixTheme.textStyles.button)
                    }
                    GlassDialogButton(
                        onClick = {
                            val url = upd.info.htmlUrl.ifEmpty { upd.info.apkUrl }
                            controller.openReleaseUrl(url)
                        },
                        role = GlassDialogButtonRole.Primary,
                        modifier = Modifier.weight(1f),
                    ) {
                        Text(text = stringResource(R.string.update_open), style = MiuixTheme.textStyles.button)
                    }
                }
            }
            is UpdateDialogData.UpToDate -> {
                GlassDialogButton(
                    onClick = { controller.dismissUpdateDialog() },
                    role = GlassDialogButtonRole.Primary,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(text = stringResource(R.string.update_ok), style = MiuixTheme.textStyles.button)
                }
            }
            null -> Unit
        }
    }

    // 5. 电源控制液态玻璃底部面板（GlassBottomSheet + GlassCard）
    GlassBottomSheet(
        show = state.showPowerSheet,
        onDismissRequest = { controller.dismissPowerSheet() },
        backdrop = backdrop,
        title = stringResource(R.string.power_menu_title),
        endAction = {
            GlassIconButton(onClick = { controller.dismissPowerSheet() }) {
                SymbolGlyph(MiuixIcons.Symbol.Close, scheme.onSurface, size = 20.dp)
            }
        },
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            PowerSheetCard(
                icon = MiuixIcons.Symbol.Rocket,
                title = stringResource(R.string.soft_restart),
                subtitle = stringResource(R.string.power_soft_desc),
                accent = scheme.primary,
                onClick = { controller.requestSoftRestart() },
            )
            PowerSheetCard(
                icon = MiuixIcons.Symbol.Refresh,
                title = stringResource(R.string.restart),
                subtitle = stringResource(R.string.power_restart_desc),
                accent = semantics.warn,
                onClick = { controller.requestRestart() },
            )
            PowerSheetCard(
                icon = MiuixIcons.Symbol.Power,
                title = stringResource(R.string.power_off),
                subtitle = stringResource(R.string.power_off_desc),
                accent = semantics.fail,
                onClick = { controller.requestPowerOff() },
            )
        }
    }

    // 6. 兼容内核矩阵液态玻璃底部面板
    GlassBottomSheet(
        show = state.showCompatSheet,
        onDismissRequest = { controller.dismissCompatSheet() },
        backdrop = backdrop,
        title = stringResource(R.string.compat_menu_title),
        endAction = {
            GlassIconButton(onClick = { controller.dismissCompatSheet() }) {
                SymbolGlyph(MiuixIcons.Symbol.Close, scheme.onSurface, size = 20.dp)
            }
        },
    ) {
        val compatItems = listOf(
            RootEngine.KernelMode.TARGET_515194 to R.string.compat_ok,
            RootEngine.KernelMode.TARGET_515180 to R.string.compat_ok_515180,
            RootEngine.KernelMode.KSU_510 to R.string.compat_ok_510,
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(bottom = 16.dp),
        ) {
            GlassCard(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 20.dp,
            ) {
                compatItems.forEachIndexed { idx, (mode, labelRes) ->
                    val isCurrent = mode == state.kernelMode
                    val label = stringResource(labelRes)
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .then(
                                if (isCurrent) {
                                    Modifier.clickable { controller.confirmCurrentCompat(label) }
                                } else {
                                    Modifier
                                },
                            )
                            .padding(horizontal = 16.dp, vertical = 14.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.weight(1f),
                        ) {
                            SymbolGlyph(
                                symbol = if (isCurrent) MiuixIcons.Symbol.CheckCircleFill else MiuixIcons.Symbol.Shield,
                                tint = if (isCurrent) semantics.ok else scheme.onSurfaceVariantSummary,
                                size = 20.dp,
                            )
                            Spacer(Modifier.width(12.dp))
                            Text(
                                text = label,
                                fontSize = 15.sp,
                                fontWeight = if (isCurrent) FontWeight.SemiBold else FontWeight.Normal,
                                color = if (isCurrent) scheme.onSurface else scheme.onSurfaceVariantSummary,
                            )
                        }
                        if (isCurrent) {
                            StatusPill(
                                text = stringResource(R.string.ready),
                                accent = semantics.ok,
                                container = semantics.okContainer,
                            )
                        }
                    }
                    if (idx != compatItems.lastIndex) {
                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                    }
                }
            }
        }
    }

    // 7. 历史日志只读详情液态玻璃底部面板
    val viewFile = state.viewingLogFile
    GlassBottomSheet(
        show = viewFile != null,
        onDismissRequest = { controller.dismissViewingLog() },
        backdrop = backdrop,
        progressiveBlur = progressiveBlur,
        title = viewFile?.name ?: stringResource(R.string.history_log_title),
        endAction = {
            GlassIconButton(onClick = { controller.dismissViewingLog() }) {
                SymbolGlyph(MiuixIcons.Symbol.Close, scheme.onSurface, size = 20.dp)
            }
        },
    ) {
        if (viewFile != null) {
            val scroll = rememberScrollState()
            LaunchedEffect(viewFile.absolutePath) {
                scroll.scrollTo(scroll.maxValue)
            }
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .navigationBarsPadding()
                    .padding(bottom = 16.dp),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 240.dp, max = 420.dp)
                        .squircleBackground(semantics.terminalBg, 16.dp)
                        .squircleBorder(1.dp, semantics.terminalBorder, 16.dp)
                        .squircleClip(16.dp)
                        .verticalScroll(scroll)
                        .padding(14.dp),
                ) {
                    SelectionContainer {
                        Text(
                            text = state.viewingLogContent,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            lineHeight = 16.sp,
                            color = semantics.terminalFg,
                        )
                    }
                }
                Spacer(Modifier.height(14.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    GlassDialogButton(
                        onClick = { controller.copyText(state.viewingLogContent) },
                        modifier = Modifier.weight(1f),
                    ) {
                        SymbolGlyph(MiuixIcons.Symbol.Copy, scheme.onSurface, size = 17.dp)
                        Spacer(Modifier.width(6.dp))
                        Text(text = stringResource(R.string.btn_copy), style = MiuixTheme.textStyles.button)
                    }
                    GlassDialogButton(
                        onClick = { controller.shareLogFile(viewFile) },
                        role = GlassDialogButtonRole.Primary,
                        modifier = Modifier.weight(1f),
                    ) {
                        SymbolGlyph(MiuixIcons.Symbol.Share, scheme.onPrimary, size = 17.dp)
                        Spacer(Modifier.width(6.dp))
                        Text(text = stringResource(R.string.history_share), style = MiuixTheme.textStyles.button)
                    }
                }
            }
        }
    }
}

@Composable
private fun PowerSheetCard(
    icon: VariableSymbol,
    title: String,
    subtitle: String,
    accent: Color,
    onClick: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    GlassCard(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 18.dp,
        pressFeedbackType = PressFeedbackType.Sink,
        onClick = onClick,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .squircleBackground(accent.copy(alpha = 0.16f), 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                SymbolGlyph(symbol = icon, tint = accent, size = 20.dp)
            }
            Spacer(Modifier.width(14.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 15.5.sp,
                    fontWeight = FontWeight.SemiBold,
                    color = scheme.onSurface,
                )
                Spacer(Modifier.height(2.dp))
                Text(
                    text = subtitle,
                    fontSize = 12.5.sp,
                    color = scheme.onSurfaceVariantSummary,
                )
            }
        }
    }
}
