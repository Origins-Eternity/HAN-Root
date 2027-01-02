package com.sunday.hanroot.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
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
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.Clock
import top.yukonga.miuix.kmp.icon.symbol.Key
import top.yukonga.miuix.kmp.icon.symbol.MyDevice
import top.yukonga.miuix.kmp.icon.symbol.Processor
import top.yukonga.miuix.kmp.icon.symbol.SystemPersonalization
import top.yukonga.miuix.kmp.icon.symbol.Shield
import top.yukonga.miuix.kmp.squircle.squircleBackground
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 控制台主页（Status Tab）：
 * - Hero 状态仪表卡（动态语义主题光感、7 步阶梯轨道、实时进度条、Tips 提示与主操作按钮）
 * - 设备硬件遥测卡片（机型、系统、完整内核与实时开机时长）
 */
@Composable
fun StatusTab(
    controller: HanRootController,
    state: HanRootUiState,
    semantics: HanSemanticColors,
    listState: LazyListState,
    contentPadding: PaddingValues,
    onStartRoot: () -> Unit,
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
    val heroHeadline = when {
        state.flowFailed -> stringResource(R.string.progress_failed)
        state.rootDone -> stringResource(R.string.phase_rooted)
        state.busy -> stringResource(R.string.progress_format, state.currentStep, totalSteps)
        else -> stringResource(R.string.progress_format, state.currentStep, totalSteps)
    }

    val compatSupported = state.kernelMode != RootEngine.KernelMode.UNSUPPORTED

    val startButtonText = when {
        state.rootDone -> stringResource(R.string.btn_rooted)
        state.busy -> stringResource(R.string.btn_running)
        state.flowFailed -> stringResource(R.string.btn_retry_reboot)
        !compatSupported -> stringResource(R.string.btn_kernel_unsupported)
        !state.shizukuReady -> stringResource(R.string.btn_shizuku_required)
        else -> stringResource(R.string.btn_root)
    }
    // 内核不兼容时禁用；仅缺 Shizuku 授权时仍可点击，点击后拉起授权
    val startEnabled = !state.rootDone && !state.busy && !state.flowFailed && compatSupported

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
                        .squircleClip(24.dp)
                        .padding(20.dp),
                ) {
                    // 大号钥匙作为卡片右上角背景水印：略上移进 padding 区与进度条拉开距离，
                    // 容器不再二次 squircleClip（否则负偏移会裁掉图标顶部），仅由卡片圆角统一裁边
                    Box(
                        modifier = Modifier.matchParentSize(),
                        contentAlignment = Alignment.TopEnd,
                    ) {
                        Box(modifier = Modifier.offset(x = 14.dp, y = (-12).dp)) {
                            SymbolGlyph(
                                symbol = MiuixIcons.Symbol.Key,
                                tint = heroAccent.copy(alpha = if (state.rootDone) 0.18f else 0.10f),
                                size = 100.dp,
                                weight = SymbolWeights.Regular,
                            )
                        }
                    }
                    Column(modifier = Modifier.fillMaxWidth()) {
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

                        Spacer(Modifier.height(12.dp))

                        // Tips 提示槽（与标题/进度条左对齐，无背景框，位于进度条上方；
                        // 失败时直接显示具体失败原因，如 STEP_ALL_FAILED / QUARANTINE）
                        Text(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 4.dp),
                            text = when {
                                state.flowFailed ->
                                    state.failReason?.takeIf { it.isNotBlank() }
                                        ?: state.tipText.ifEmpty { stringResource(R.string.tip_failed) }
                                else -> state.tipText.ifEmpty { stringResource(R.string.tip_idle) }
                            },
                            textAlign = androidx.compose.ui.text.style.TextAlign.Start,
                            fontSize = 12.5.sp,
                            lineHeight = 17.sp,
                            maxLines = 3,
                            overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                            color = if (state.flowFailed) semantics.fail else scheme.onSurfaceVariantSummary,
                        )

                        Spacer(Modifier.height(14.dp))

                        // 精简单一 7 阶段合并进度条
                        UnifiedStepProgressBar(
                            totalSteps = totalSteps,
                            currentStep = state.currentStep,
                            busy = state.busy,
                            completed = state.rootDone,
                            failed = state.flowFailed,
                            activeColor = heroAccent,
                            trackColor = scheme.onSurface.copy(alpha = 0.09f),
                        )

                        Spacer(Modifier.height(16.dp))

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
                    icon = MiuixIcons.Symbol.Shield,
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
                    value = controller.uptimeText,
                    accent = semantics.ok,
                )
            }
        }
    }
}
