package com.sunday.hanroot.ui

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.Backdrop
import top.yukonga.miuix.kmp.blur.ProgressiveBlur
import top.yukonga.miuix.kmp.blur.progressiveTextureBlur
import top.yukonga.miuix.kmp.glass.GlassIconButton
import top.yukonga.miuix.kmp.glass.GlassTopAppBarDefaults
import top.yukonga.miuix.kmp.squircle.squircleBackground
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.symbol.Symbol
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.symbol.VariableSymbol
import top.yukonga.miuix.kmp.theme.MiuixTheme

/**
 * 动态氛围光斑底图：
 * - 普通浅/深色模式下随当前 Root 状态平滑切换环境光晕；
 * - 深色纯黑模式（pureBlack = true）下直接绘制纯粹 #000000 OLED 背景，保证纯黑质感。
 */
@Composable
fun AmbientAtmosphereBackdrop(
    rootDone: Boolean,
    busy: Boolean,
    flowFailed: Boolean,
    isDark: Boolean,
    pureBlack: Boolean = false,
    modifier: Modifier = Modifier,
) {
    if (isDark && pureBlack) {
        Box(modifier = modifier.fillMaxSize().background(Color.Black))
        return
    }

    val primary = MiuixTheme.colorScheme.primary
    val targetGlow1 = when {
        flowFailed -> Color(0xFFEF4444)
        rootDone -> Color(0xFF10B981)
        busy -> Color(0xFF6366F1)
        else -> primary
    }
    val targetGlow2 = when {
        flowFailed -> Color(0xFFF59E0B)
        rootDone -> Color(0xFF06B6D4)
        busy -> Color(0xFF3B82F6)
        else -> Color(0xFF38BDF8)
    }

    val glow1 by animateColorAsState(targetGlow1, tween(700), label = "glow1")
    val glow2 by animateColorAsState(targetGlow2, tween(700), label = "glow2")
    val surface = MiuixTheme.colorScheme.surface

    val alpha1 = if (isDark) 0.22f else 0.14f
    val alpha2 = if (isDark) 0.16f else 0.10f

    Canvas(modifier = modifier.fillMaxSize().background(surface)) {
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(glow1.copy(alpha = alpha1), Color.Transparent),
                center = Offset(size.width * 0.18f, size.height * 0.10f),
                radius = size.width * 0.85f,
            ),
            radius = size.width * 0.85f,
            center = Offset(size.width * 0.18f, size.height * 0.10f),
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(glow2.copy(alpha = alpha2), Color.Transparent),
                center = Offset(size.width * 0.88f, size.height * 0.36f),
                radius = size.width * 0.78f,
            ),
            radius = size.width * 0.78f,
            center = Offset(size.width * 0.88f, size.height * 0.36f),
        )
        drawCircle(
            brush = Brush.radialGradient(
                colors = listOf(glow1.copy(alpha = alpha2 * 0.85f), Color.Transparent),
                center = Offset(size.width * 0.50f, size.height * 0.94f),
                radius = size.width * 0.72f,
            ),
            radius = size.width * 0.72f,
            center = Offset(size.width * 0.50f, size.height * 0.94f),
        )
    }
}

/**
 * 封装 Miuix VariableSymbol 图标渲染。
 */
@Composable
fun SymbolGlyph(
    symbol: VariableSymbol,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = 22.dp,
    weight: Float = SymbolWeights.Medium,
    contentDescription: String? = null,
) {
    Symbol(
        symbol = symbol,
        contentDescription = contentDescription,
        modifier = modifier.size(size),
        weight = weight,
        tint = tint,
    )
}

/**
 * 语义状态胶囊徽章（支持运行中脉动圆点）。
 */
@Composable
fun StatusPill(
    text: String,
    accent: Color,
    container: Color,
    pulsing: Boolean = false,
    modifier: Modifier = Modifier,
) {
    val pulseAlpha = if (pulsing) {
        val transition = rememberInfiniteTransition(label = "pillPulse")
        transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(800, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "pillAlpha",
        ).value
    } else {
        1f
    }

    Row(
        modifier = modifier
            .clip(RoundedCornerShape(999.dp))
            .background(container)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(accent.copy(alpha = pulseAlpha)),
        )
        Spacer(Modifier.width(6.dp))
        Text(
            text = text,
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold,
            color = accent,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

/**
 * 单行左对齐液态玻璃顶栏：
 * - 左侧显示醒目左对齐标题 + 副标题，右侧同行居中对齐大尺寸玻璃操作按钮，消除双行留白；
 * - 滚动时平滑叠加顶部渐进液态模糊与柔光渐变带，关闭液态模糊时自动降级为清爽半透明底。
 */
@Composable
fun HanGlassTopBar(
    title: String,
    subtitle: String,
    isContentScrolled: Boolean,
    backdrop: Backdrop?,
    blurEnabled: Boolean,
    modifier: Modifier = Modifier,
    navigationIcon: (@Composable () -> Unit)? = null,
    actions: (@Composable RowScope.() -> Unit)? = null,
) {
    val scheme = MiuixTheme.colorScheme
    val bandAlpha by animateFloatAsState(
        targetValue = if (isContentScrolled) 1f else 0f,
        animationSpec = tween(220),
        label = "topBarBandAlpha",
    )
    val surfaceColor = scheme.surface

    Box(
        modifier = modifier
            .fillMaxWidth()
            .then(
                if (blurEnabled && backdrop != null && isContentScrolled) {
                    Modifier.progressiveTextureBlur(
                        backdrop,
                        RectangleShape,
                        GlassTopAppBarDefaults.ProgressiveBlurRadius.value,
                        ProgressiveBlur.Top,
                    )
                } else {
                    Modifier
                },
            )
            .background(
                if (blurEnabled) {
                    Brush.verticalGradient(
                        0.0f to surfaceColor.copy(alpha = 0.84f * bandAlpha),
                        0.72f to surfaceColor.copy(alpha = 0.56f * bandAlpha),
                        1.0f to Color.Transparent,
                    )
                } else {
                    Brush.verticalGradient(
                        0.0f to surfaceColor.copy(alpha = 0.98f * bandAlpha),
                        0.88f to surfaceColor.copy(alpha = 0.96f * bandAlpha),
                        1.0f to surfaceColor.copy(alpha = 0.88f * bandAlpha),
                    )
                },
            )
            .statusBarsPadding()
            .padding(start = 20.dp, end = 16.dp, top = 12.dp, bottom = 12.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (navigationIcon != null) {
                navigationIcon()
                Spacer(Modifier.width(12.dp))
            }
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    fontSize = 24.sp,
                    fontWeight = FontWeight.Bold,
                    color = scheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (subtitle.isNotBlank()) {
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = subtitle,
                        fontSize = 12.5.sp,
                        color = scheme.onSurfaceVariantSummary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        style = MiuixTheme.textStyles.body2.copy(fontFeatureSettings = "tnum"),
                    )
                }
            }
            if (actions != null) {
                Spacer(Modifier.width(12.dp))
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    content = actions,
                )
            }
        }
    }
}

/**
 * 顶栏专用液态玻璃图标按钮：
 * - 统一为 44dp 尺寸与 21dp 图标（与日志页右上角一致），保持 Miuix 默认液态玻璃阴影。
 */
@Composable
fun HanTopBarActionButton(
    symbol: VariableSymbol,
    backdrop: Backdrop?,
    onClick: () -> Unit,
    buttonSize: Dp = 44.dp,
    iconSize: Dp = 21.dp,
) {
    val scheme = MiuixTheme.colorScheme
    GlassIconButton(
        onClick = onClick,
        inheritTopBarMaterial = false,
        backdrop = backdrop,
        size = buttonSize,
    ) {
        SymbolGlyph(
            symbol = symbol,
            tint = scheme.onSurface,
            size = iconSize,
        )
    }
}

/**
 * 精简单行 7 阶段合并进度轨道：
 * - 替代原有的双层进度条，不额外增加冗余文字行；
 * - 执行中当前步骤呈现柔和水平流光扫光动画，状态一目了然。
 */
@Composable
fun UnifiedStepProgressBar(
    totalSteps: Int,
    currentStep: Int,
    busy: Boolean,
    completed: Boolean,
    failed: Boolean,
    activeColor: Color,
    trackColor: Color,
    modifier: Modifier = Modifier,
) {
    val pulseSweep = if (busy && !completed && !failed) {
        val transition = rememberInfiniteTransition(label = "stepSweep")
        transition.animateFloat(
            initialValue = -0.6f,
            targetValue = 1.6f,
            animationSpec = infiniteRepeatable(
                animation = tween(1350, easing = LinearEasing),
                repeatMode = RepeatMode.Restart,
            ),
            label = "sweepPos",
        ).value
    } else {
        0f
    }

    Row(
        modifier = modifier
            .fillMaxWidth()
            .height(9.dp)
            .squircleClip(5.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        for (i in 1..totalSteps) {
            val isDone = completed || i < currentStep
            val isCurrentRunning = busy && !completed && !failed && i == currentStep.coerceAtLeast(1)
            val isFailedStep = failed && i == currentStep.coerceAtLeast(1)
            val isReachedIdle = !busy && !completed && !failed && i <= currentStep

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .clip(RoundedCornerShape(999.dp))
                    .background(trackColor),
            ) {
                when {
                    isDone || isFailedStep || isReachedIdle -> {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.horizontalGradient(
                                        colors = listOf(
                                            activeColor.copy(alpha = 0.88f),
                                            activeColor,
                                        ),
                                    ),
                                ),
                        )
                    }
                    isCurrentRunning -> {
                        Canvas(modifier = Modifier.fillMaxSize()) {
                            drawRect(color = activeColor.copy(alpha = 0.45f))
                            val bandW = size.width * 0.72f
                            val startX = (pulseSweep - 0.36f) * size.width
                            drawRect(
                                brush = Brush.horizontalGradient(
                                    colors = listOf(
                                        Color.Transparent,
                                        activeColor,
                                        Color.White.copy(alpha = 0.55f),
                                        activeColor,
                                        Color.Transparent,
                                    ),
                                    startX = startX,
                                    endX = startX + bandW,
                                ),
                            )
                        }
                    }
                }
            }
        }
    }
}

/**
 * 7 段圆环进度：每段对应一个 Root 阶段，置于卡片右侧；当前执行段带扫描呼吸动画。
 */
@Composable
fun SevenSegmentProgressRing(
    totalSteps: Int,
    currentStep: Int,
    busy: Boolean,
    completed: Boolean,
    failed: Boolean,
    activeColor: Color,
    trackColor: Color,
    modifier: Modifier = Modifier,
) {
    val current = currentStep.coerceAtLeast(1)
    val pulse = if (busy && !completed && !failed) {
        val transition = rememberInfiniteTransition(label = "ringPulse")
        transition.animateFloat(
            initialValue = 0.35f,
            targetValue = 1f,
            animationSpec = infiniteRepeatable(
                animation = tween(900, easing = FastOutSlowInEasing),
                repeatMode = RepeatMode.Reverse,
            ),
            label = "pulseAlpha",
        ).value
    } else 1f

    Box(modifier = modifier.size(104.dp), contentAlignment = Alignment.Center) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val stroke = 6.dp.toPx()
            val inset = stroke / 2f + 3.dp.toPx()
            val size = this.size.minDimension - inset * 2f
            val topLeft = Offset(
                (this.size.width - size) / 2f,
                (this.size.height - size) / 2f,
            )
            val arcBox = Size(size, size)
            val stepAngle = 360f / totalSteps
            val gap = 20f
            for (i in 1..totalSteps) {
                val start = -90f + (i - 1) * stepAngle + gap / 2f
                val sweep = stepAngle - gap
                val isDone = completed || i < current
                val isCurrentRunning = busy && !completed && !failed && i == current
                val isFailedStep = failed && i == current
                val isReachedIdle = !busy && !completed && !failed && i <= current
                drawArc(
                    color = trackColor,
                    startAngle = start,
                    sweepAngle = sweep,
                    useCenter = false,
                    topLeft = topLeft,
                    size = arcBox,
                    style = Stroke(width = stroke, cap = StrokeCap.Round),
                )
                if (isDone || isFailedStep || isReachedIdle) {
                    drawArc(
                        color = activeColor,
                        startAngle = start,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcBox,
                        style = Stroke(width = stroke, cap = StrokeCap.Round),
                    )
                } else if (isCurrentRunning) {
                    drawArc(
                        color = activeColor.copy(alpha = pulse),
                        startAngle = start,
                        sweepAngle = sweep,
                        useCenter = false,
                        topLeft = topLeft,
                        size = arcBox,
                        style = Stroke(width = stroke, cap = StrokeCap.Round),
                    )
                }
            }
        }
        val displayStep = when {
            completed -> totalSteps
            busy || failed -> current
            else -> currentStep.coerceAtLeast(0)
        }
        Text(
            text = "$displayStep/$totalSteps",
            fontSize = 14.sp,
            fontWeight = FontWeight.Medium,
            color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
        )
    }
}

/**
 * 紧凑型遥测键值行（带前置图标与右对齐数值，支持多行内核字符串优雅折叠）。
 */
@Composable
fun TelemetryRow(
    icon: VariableSymbol,
    label: String,
    value: String,
    accent: Color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
    valueColor: Color = MiuixTheme.colorScheme.onSurface,
    maxLines: Int = 2,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp, vertical = 13.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            modifier = Modifier
                .size(34.dp)
                .squircleBackground(accent.copy(alpha = 0.12f), 11.dp),
            contentAlignment = Alignment.Center,
        ) {
            SymbolGlyph(
                symbol = icon,
                tint = accent,
                size = 18.dp,
            )
        }
        Spacer(Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = label,
                fontSize = 12.sp,
                color = MiuixTheme.colorScheme.onSurfaceVariantSummary,
                maxLines = 1,
            )
            Spacer(Modifier.height(2.dp))
            Text(
                text = value,
                fontSize = 14.sp,
                fontWeight = FontWeight.Medium,
                color = valueColor,
                maxLines = maxLines,
                overflow = TextOverflow.Ellipsis,
                style = MiuixTheme.textStyles.body2.copy(fontFeatureSettings = "tnum"),
            )
        }
    }
}
