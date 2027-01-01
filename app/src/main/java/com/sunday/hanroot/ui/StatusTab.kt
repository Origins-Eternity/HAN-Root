package com.sunday.hanroot.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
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
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sunday.hanroot.R
import com.sunday.hanroot.RootEngine
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.InfiniteProgressIndicator
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.CheckCircleFill
import top.yukonga.miuix.kmp.icon.symbol.ChevronForward
import top.yukonga.miuix.kmp.icon.symbol.Clock
import top.yukonga.miuix.kmp.icon.symbol.ErrorBold
import top.yukonga.miuix.kmp.icon.symbol.Key
import top.yukonga.miuix.kmp.icon.symbol.LightningPowerSaving
import top.yukonga.miuix.kmp.icon.symbol.MyDevice
import top.yukonga.miuix.kmp.icon.symbol.Processor
import top.yukonga.miuix.kmp.icon.symbol.SystemPersonalization
import top.yukonga.miuix.kmp.icon.symbol.Rocket
import top.yukonga.miuix.kmp.icon.symbol.SecurityBolt
import top.yukonga.miuix.kmp.icon.symbol.SecurityCheckFill
import top.yukonga.miuix.kmp.icon.symbol.Shield
import top.yukonga.miuix.kmp.squircle.squircleBackground
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType

/**
 * 控制台主页（Status Tab）：
 * - Hero 状态仪表卡（动态语义主题光感、7 步阶梯轨道、实时进度条、Tips 提示与主操作按钮）
 * - Bento 双列快捷指标卡（Shizuku 通道 + 内核兼容链路）
 * - 设备硬件遥测卡片（机型、系统、完整内核与实时开机时长）
 */
@Composable
fun StatusTab(
    state: HanRootUiState,
    semantics: HanSemanticColors,
    listState: LazyListState,
    contentPadding: PaddingValues,
    onStartRoot: () -> Unit,
    onShizukuClick: () -> Unit,
    onCompatClick: () -> Unit,
) {
    val totalSteps = stringArrayResource(R.array.phases).size
    val scheme = MiuixTheme.colorScheme

    val heroAccent by animateColorAsState(
        targetValue = when {
            state.flowFailed -> semantics.fail
            state.rootDone -> semantics.ok
            state.busy -> scheme.primary
            state.shizukuReady -> scheme.primary
            else -> semantics.warn
        },
        animationSpec = tween(420),
        label = "heroAccent",
    )
    val heroContainer by animateColorAsState(
        targetValue = when {
            state.flowFailed -> semantics.failContainer
            state.rootDone -> semantics.okContainer
            state.busy -> scheme.primary.copy(alpha = 0.14f)
            state.shizukuReady -> scheme.primary.copy(alpha = 0.12f)
            else -> semantics.warnContainer
        },
        animationSpec = tween(420),
        label = "heroContainer",
    )

    val heroIcon = when {
        state.flowFailed -> MiuixIcons.Symbol.ErrorBold
        state.rootDone -> MiuixIcons.Symbol.SecurityCheckFill
        state.busy -> MiuixIcons.Symbol.Rocket
        else -> MiuixIcons.Symbol.SecurityBolt
    }
    val heroHeadline = when {
        state.flowFailed -> stringResource(R.string.progress_failed)
        state.rootDone -> stringResource(R.string.phase_rooted)
        state.busy -> stringResource(R.string.progress_format, state.currentStep, totalSteps)
        else -> stringResource(R.string.progress_format, state.currentStep, totalSteps)
    }
    val heroSubStatus = state.phaseText.ifEmpty { stringResource(R.string.phase_idle_short) }

    val startButtonText = when {
        state.rootDone -> stringResource(R.string.btn_rooted)
        state.busy -> stringResource(R.string.btn_running)
        state.flowFailed -> stringResource(R.string.btn_retry_reboot)
        !state.shizukuReady -> stringResource(R.string.btn_shizuku_required)
        else -> stringResource(R.string.btn_root)
    }
    val startEnabled = !state.rootDone && !state.busy && !state.flowFailed && state.shizukuReady

    val compatSupported = state.kernelMode != RootEngine.KernelMode.UNSUPPORTED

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
        // 1. Hero 核心仪表卡片
        item(key = "hero_card") {
            Card(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 24.dp,
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(20.dp),
                ) {
                    Column(modifier = Modifier.fillMaxWidth()) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Box(
                                    modifier = Modifier
                                        .size(48.dp)
                                        .squircleBackground(heroContainer, 16.dp),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    SymbolGlyph(
                                        symbol = heroIcon,
                                        tint = heroAccent,
                                        size = 26.dp,
                                        weight = SymbolWeights.Demibold,
                                    )
                                }
                                Spacer(Modifier.width(14.dp))
                                Column {
                                    Text(
                                        text = heroHeadline,
                                        fontSize = 22.sp,
                                        fontWeight = FontWeight.Bold,
                                        color = scheme.onSurface,
                                        style = MiuixTheme.textStyles.title2.copy(fontFeatureSettings = "tnum"),
                                    )
                                    Spacer(Modifier.height(2.dp))
                                    Text(
                                        text = stringResource(R.string.card_progress),
                                        fontSize = 12.sp,
                                        color = scheme.onSurfaceVariantSummary,
                                    )
                                }
                            }
                            StatusPill(
                                text = heroSubStatus,
                                accent = heroAccent,
                                container = heroContainer,
                                pulsing = state.busy,
                            )
                        }

                        Spacer(Modifier.height(18.dp))

                        // 精简单一 7 阶段合并进度条（保留上版卡片简洁比例，不额外堆叠文字行）
                        UnifiedStepProgressBar(
                            totalSteps = totalSteps,
                            currentStep = state.currentStep,
                            busy = state.busy,
                            completed = state.rootDone,
                            failed = state.flowFailed,
                            activeColor = heroAccent,
                            trackColor = scheme.onSurface.copy(alpha = 0.09f),
                        )

                        Spacer(Modifier.height(14.dp))

                        // Tips 提示槽
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .squircleBackground(scheme.surfaceContainerHigh.copy(alpha = 0.72f), 14.dp)
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            SymbolGlyph(
                                symbol = MiuixIcons.Symbol.LightningPowerSaving,
                                tint = if (state.flowFailed) semantics.fail else heroAccent,
                                size = 16.dp,
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(
                                text = stringResource(
                                    R.string.tip_format,
                                    state.tipText.ifEmpty { stringResource(R.string.tip_idle) },
                                ),
                                fontSize = 12.5.sp,
                                lineHeight = 17.sp,
                                color = if (state.flowFailed) semantics.fail else scheme.onSurfaceVariantSummary,
                            )
                        }

                        Spacer(Modifier.height(14.dp))

                        // 主操作按钮
                        Button(
                            onClick = onStartRoot,
                            enabled = startEnabled,
                            modifier = Modifier.fillMaxWidth(),
                            cornerRadius = 16.dp,
                            minHeight = 52.dp,
                            colors = if (startEnabled) {
                                ButtonDefaults.buttonColorsPrimary()
                            } else {
                                ButtonDefaults.buttonColors()
                            },
                        ) {
                            if (state.busy) {
                                InfiniteProgressIndicator(
                                    color = scheme.onSurfaceVariantSummary,
                                    size = 18.dp,
                                    strokeWidth = 2.dp,
                                )
                                Spacer(Modifier.width(10.dp))
                            } else if (state.rootDone) {
                                SymbolGlyph(
                                    symbol = MiuixIcons.Symbol.CheckCircleFill,
                                    tint = semantics.ok,
                                    size = 18.dp,
                                )
                                Spacer(Modifier.width(8.dp))
                            } else if (startEnabled) {
                                SymbolGlyph(
                                    symbol = MiuixIcons.Symbol.Rocket,
                                    tint = scheme.onPrimary,
                                    size = 18.dp,
                                )
                                Spacer(Modifier.width(8.dp))
                            }
                            Text(
                                text = startButtonText,
                                fontSize = 15.5.sp,
                                fontWeight = FontWeight.SemiBold,
                                color = when {
                                    startEnabled -> scheme.onPrimary
                                    state.rootDone -> semantics.ok
                                    else -> scheme.disabledOnSecondaryVariant
                                },
                            )
                        }
                    }
                }
            }
        }

        // 2. Bento 双列核心指标卡（Shizuku 通道 + 内核兼容链路）
        item(key = "bento_row") {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                // 左卡：Shizuku / Root 通道
                val shizukuAccent = when {
                    state.rootDone || state.shizukuReady -> semantics.ok
                    else -> semantics.warn
                }
                val shizukuBg = when {
                    state.rootDone || state.shizukuReady -> semantics.okContainer
                    else -> semantics.warnContainer
                }
                val shizukuTitle = when {
                    state.rootDone -> stringResource(R.string.phase_rooted)
                    state.shizukuReady -> stringResource(R.string.shizuku_ok)
                    else -> stringResource(R.string.btn_shizuku)
                }
                val shizukuSubtitle = when {
                    state.rootDone -> "u:r:ksu:s0"
                    state.shizukuReady -> stringResource(R.string.ready)
                    else -> stringResource(R.string.shizuku_no)
                }
                Card(
                    modifier = Modifier.weight(1f),
                    cornerRadius = 20.dp,
                    pressFeedbackType = if (!state.rootDone && !state.shizukuReady) {
                        PressFeedbackType.Sink
                    } else {
                        PressFeedbackType.None
                    },
                    onClick = if (!state.rootDone && !state.shizukuReady) onShizukuClick else null,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .squircleBackground(shizukuBg, 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                SymbolGlyph(
                                    symbol = MiuixIcons.Symbol.Key,
                                    tint = shizukuAccent,
                                    size = 19.dp,
                                )
                            }
                            Text(
                                text = stringResource(R.string.label_shizuku),
                                fontSize = 11.5.sp,
                                color = scheme.onSurfaceVariantSummary,
                            )
                        }
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = shizukuTitle,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = shizukuAccent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = shizukuSubtitle,
                            fontSize = 12.sp,
                            color = scheme.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                // 右卡：内核兼容矩阵入口
                val compatAccent = if (compatSupported) semantics.ok else semantics.fail
                val compatBg = if (compatSupported) semantics.okContainer else semantics.failContainer
                Card(
                    modifier = Modifier.weight(1f),
                    cornerRadius = 20.dp,
                    pressFeedbackType = PressFeedbackType.Sink,
                    onClick = onCompatClick,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(36.dp)
                                    .squircleBackground(compatBg, 12.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                SymbolGlyph(
                                    symbol = MiuixIcons.Symbol.Shield,
                                    tint = compatAccent,
                                    size = 19.dp,
                                )
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = stringResource(R.string.label_compat),
                                    fontSize = 11.5.sp,
                                    color = scheme.onSurfaceVariantSummary,
                                )
                                Spacer(Modifier.width(2.dp))
                                SymbolGlyph(
                                    symbol = MiuixIcons.Symbol.ChevronForward,
                                    tint = scheme.onSurfaceVariantSummary,
                                    size = 13.dp,
                                )
                            }
                        }
                        Spacer(Modifier.height(12.dp))
                        Text(
                            text = state.kernelShort,
                            fontSize = 16.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = compatAccent,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            style = MiuixTheme.textStyles.headline1.copy(fontFeatureSettings = "tnum"),
                        )
                        Spacer(Modifier.height(3.dp))
                        Text(
                            text = if (compatSupported) {
                                stringResource(R.string.chain_143204)
                            } else {
                                stringResource(R.string.compat_bad)
                            },
                            fontSize = 12.sp,
                            color = scheme.onSurfaceVariantSummary,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }

        // 3. 设备遥测信息分组
        item(key = "telemetry_header") {
            SmallTitle(
                text = stringResource(R.string.device_status),
                insideMargin = PaddingValues(start = 8.dp, top = 4.dp, bottom = 0.dp),
            )
        }
        item(key = "telemetry_card") {
            Card(
                modifier = Modifier.fillMaxWidth(),
                cornerRadius = 20.dp,
            ) {
                TelemetryRow(
                    icon = MiuixIcons.Symbol.MyDevice,
                    label = stringResource(R.string.label_model),
                    value = state.model,
                    accent = scheme.primary,
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                TelemetryRow(
                    icon = MiuixIcons.Symbol.SystemPersonalization,
                    label = stringResource(R.string.label_system),
                    value = state.systemVersion,
                    accent = Color(0xFF0EA5E9),
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                TelemetryRow(
                    icon = MiuixIcons.Symbol.Processor,
                    label = stringResource(R.string.label_kernel),
                    value = state.kernel,
                    accent = Color(0xFF8B5CF6),
                    maxLines = 3,
                )
                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                TelemetryRow(
                    icon = MiuixIcons.Symbol.Clock,
                    label = stringResource(R.string.label_uptime),
                    value = state.uptimeText,
                    accent = semantics.ok,
                )
            }
        }
    }
}
