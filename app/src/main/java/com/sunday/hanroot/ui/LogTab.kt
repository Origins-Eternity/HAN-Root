package com.sunday.hanroot.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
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
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.sunday.hanroot.R
import top.yukonga.miuix.kmp.basic.Button
import top.yukonga.miuix.kmp.basic.ButtonDefaults
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.IconButton
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.glass.GlassNavigationBarDefaults
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ArrowDown
import top.yukonga.miuix.kmp.icon.symbol.ArrowUp
import top.yukonga.miuix.kmp.icon.symbol.Copy
import top.yukonga.miuix.kmp.icon.symbol.Document
import top.yukonga.miuix.kmp.icon.symbol.Log
import top.yukonga.miuix.kmp.icon.symbol.Share
import top.yukonga.miuix.kmp.squircle.squircleBackground
import top.yukonga.miuix.kmp.squircle.squircleBorder
import top.yukonga.miuix.kmp.squircle.squircleClip
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.PressFeedbackType
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/**
 * 终端与日志页（Log Tab）：
 * - 顶部使用 Miuix GlassSegmentedTabRow 在「实时终端」与「历史档案」之间一键切换
 * - 实时终端：深色高对比控制台卡片 + 自动滚底 + 复制/分享快捷条
 * - 历史档案：GlassTabRow 筛选（全部/成功/失败）+ 排序按钮 + 档案卡片列表
 */
@Composable
fun LogTab(
    controller: HanRootController,
    state: HanRootUiState,
    semantics: HanSemanticColors,
    listState: LazyListState,
    contentPadding: PaddingValues,
    onSelectSubTab: (Int) -> Unit,
    onToggleSort: () -> Unit,
    onViewFile: (File) -> Unit,
    onShareFile: (File) -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val subTabs = listOf(
        stringResource(R.string.log_live_tab),
        stringResource(R.string.log_history_tab),
    )
    val dateFmt = remember { SimpleDateFormat("MM-dd HH:mm:ss", Locale.getDefault()) }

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
        // 与日志卡片同图层：使用 Card 实色玻璃胶囊，不依赖 backdrop 折射，
        // 避免液态玻璃模糊开启时发白或关闭时背景消失；纯文字 + 滑动高亮，40dp 窄高度
        item(key = "log_segment") {
            LogSubTabCapsule(
                tabs = subTabs,
                selectedIndex = state.logSubTab,
                onSelect = onSelectSubTab,
                modifier = Modifier.fillMaxWidth(),
            )
        }
        if (state.logSubTab == 0) {
            // 实时终端卡片
            item(key = "live_console") {
                val consoleScroll = rememberScrollState()
                // 只渲染最近 300 行：切进日志页无需对上千行全文做一次性排版，消除卡顿；
                // 复制/分享仍由右上角按钮读取完整日志缓冲与文件，不受影响。
                val liveLog = controller.logText
                val visibleLog = remember(liveLog) {
                    val lines = liveLog.lineSequence().toList()
                    if (lines.size > 300) lines.takeLast(300).joinToString("\n")
                    else liveLog
                }
                val lineCount = remember(liveLog) {
                    if (liveLog.isBlank()) 0 else liveLog.count { it == '\n' } + 1
                }
                LaunchedEffect(visibleLog) {
                    consoleScroll.scrollTo(consoleScroll.maxValue)
                }

                Card(
                    modifier = Modifier.fillMaxWidth(),
                    cornerRadius = 22.dp,
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(14.dp),
                    ) {
                        // 终端标题头
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                SymbolGlyph(
                                    symbol = MiuixIcons.Symbol.Log,
                                    tint = scheme.primary,
                                    size = 18.dp,
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = stringResource(R.string.log_lines_format, lineCount),
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium,
                                    color = scheme.onSurface,
                                    style = MiuixTheme.textStyles.body2.copy(fontFeatureSettings = "tnum"),
                                )
                            }
                            StatusPill(
                                text = when {
                                    state.busy -> stringResource(R.string.btn_running)
                                    state.flowFailed -> stringResource(R.string.progress_failed)
                                    state.rootDone -> stringResource(R.string.phase_rooted)
                                    else -> stringResource(R.string.phase_idle_short)
                                },
                                accent = when {
                                    state.busy -> scheme.primary
                                    state.flowFailed -> semantics.fail
                                    state.rootDone -> semantics.ok
                                    else -> semantics.neutral
                                },
                                container = when {
                                    state.busy -> scheme.primary.copy(alpha = 0.14f)
                                    state.flowFailed -> semantics.failContainer
                                    state.rootDone -> semantics.okContainer
                                    else -> semantics.neutralContainer
                                },
                                pulsing = false, // 运行期保持静态，避免 60/120fps 脉动重绘
                            )
                        }

                        Spacer(Modifier.height(12.dp))

                        // 浅/深色自适应等宽终端视口
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .heightIn(min = 340.dp, max = 480.dp)
                                .squircleBackground(semantics.terminalBg, 16.dp)
                                .squircleBorder(1.dp, semantics.terminalBorder, 16.dp)
                                .squircleClip(16.dp)
                                .verticalScroll(consoleScroll)
                                .padding(14.dp),
                        ) {
                            SelectionContainer {
                                Text(
                                    text = visibleLog.ifBlank { stringResource(R.string.phase_idle) },
                                    fontFamily = FontFamily.Monospace,
                                    fontSize = 11.5.sp,
                                    lineHeight = 16.5.sp,
                                    color = semantics.terminalFg,
                                )
                            }
                        }

                    }
                }
            }
        } else {
            // 列表上方：按时间排序 + 箭头合为一个可点击整体（筛选已移至右上角按钮）
            item(key = "history_controls") {
                Card(
                    cornerRadius = 20.dp,
                    pressFeedbackType = PressFeedbackType.Sink,
                    onClick = onToggleSort,
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Text(
                            text = stringResource(R.string.history_sort_by_time),
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Medium,
                            color = scheme.onSurface,
                        )
                        SymbolGlyph(
                            symbol = if (state.historyNewestFirst) {
                                MiuixIcons.Symbol.ArrowDown
                            } else {
                                MiuixIcons.Symbol.ArrowUp
                            },
                            tint = scheme.primary,
                            size = 18.dp,
                        )
                    }
                }
            }

            if (state.historyFiles.isEmpty()) {
                item(key = "history_empty") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 22.dp,
                    ) {
                        Column(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(vertical = 44.dp, horizontal = 20.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(52.dp)
                                    .squircleBackground(semantics.neutralContainer, 16.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                SymbolGlyph(
                                    symbol = MiuixIcons.Symbol.Document,
                                    tint = semantics.neutral,
                                    size = 26.dp,
                                )
                            }
                            Spacer(Modifier.height(12.dp))
                            Text(
                                text = stringResource(R.string.history_log_empty),
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Medium,
                                color = scheme.onSurface,
                            )
                            Spacer(Modifier.height(4.dp))
                            Text(
                                text = if (state.historyNewestFirst) {
                                    stringResource(R.string.history_sort_newest)
                                } else {
                                    stringResource(R.string.history_sort_oldest)
                                },
                                fontSize = 12.5.sp,
                                color = scheme.onSurfaceVariantSummary,
                            )
                        }
                    }
                }
            } else {
                item(key = "history_card") {
                    Card(
                        modifier = Modifier.fillMaxWidth(),
                        cornerRadius = 22.dp,
                    ) {
                        state.historyFiles.forEachIndexed { index, file ->
                            HistoryLogRow(
                                file = file,
                                dateFmt = dateFmt,
                                semantics = semantics,
                                onView = { onViewFile(file) },
                                onShare = { onShareFile(file) },
                            )
                            if (index != state.historyFiles.lastIndex) {
                                HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun HistoryLogRow(
    file: File,
    dateFmt: SimpleDateFormat,
    semantics: HanSemanticColors,
    onView: () -> Unit,
    onShare: () -> Unit,
) {
    val scheme = MiuixTheme.colorScheme
    val isSuccess = file.name.contains("成功")
    val isFailed = file.name.contains("失败")
    val accent = when {
        isSuccess -> semantics.ok
        isFailed -> semantics.fail
        else -> semantics.neutral
    }
    val container = when {
        isSuccess -> semantics.okContainer
        isFailed -> semantics.failContainer
        else -> semantics.neutralContainer
    }

    Card(
        modifier = Modifier.fillMaxWidth(),
        cornerRadius = 0.dp,
        pressFeedbackType = PressFeedbackType.Sink,
        onClick = onView,
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Box(
                modifier = Modifier
                    .size(38.dp)
                    .squircleBackground(container, 12.dp),
                contentAlignment = Alignment.Center,
            ) {
                SymbolGlyph(
                    symbol = MiuixIcons.Symbol.Document,
                    tint = accent,
                    size = 19.dp,
                )
            }
            Spacer(Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = file.name,
                    fontSize = 13.5.sp,
                    fontWeight = FontWeight.Medium,
                    color = scheme.onSurface,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(4.dp))
                Text(
                    text = "${dateFmt.format(Date(file.lastModified()))} · ${(file.length() / 1024).coerceAtLeast(1)} KB",
                    fontSize = 12.sp,
                    color = scheme.onSurfaceVariantSummary,
                    style = MiuixTheme.textStyles.body2.copy(fontFeatureSettings = "tnum"),
                )
            }
            Spacer(Modifier.width(6.dp))
            IconButton(onClick = onShare) {
                SymbolGlyph(
                    symbol = MiuixIcons.Symbol.Share,
                    tint = scheme.onSurfaceVariantSummary,
                    size = 19.dp,
                )
            }
        }
    }
}

/**
 * 纯文字子页签胶囊：与日志卡片同图层、同 Card 实色材质，不依赖 backdrop 折射，
 * 液态玻璃模糊开/关均保持一致的深色胶囊背景框；40dp 窄高度 + 滑动高亮。
 */
@Composable
private fun LogSubTabCapsule(
    tabs: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val scheme = MiuixTheme.colorScheme
    val indicatorColor = GlassNavigationBarDefaults.indicatorColor()

    var barWidthPx by remember { mutableIntStateOf(0) }
    val indicatorX by animateFloatAsState(
        targetValue = (barWidthPx / 2f) * selectedIndex,
        animationSpec = spring(dampingRatio = 0.86f, stiffness = 420f),
        label = "logSubTabIndicator",
    )

    Card(
        modifier = modifier.fillMaxWidth(),
        cornerRadius = 20.dp,
    ) {
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(40.dp)
                .onSizeChanged { barWidthPx = it.width }
                .squircleClip(20.dp),
        ) {
        if (barWidthPx > 0) {
            Box(
                modifier = Modifier
                    .offset { IntOffset(indicatorX.roundToInt(), 0) }
                    .fillMaxWidth(0.5f)
                    .fillMaxHeight()
                    .padding(2.5.dp)
                    .squircleBackground(indicatorColor, 17.5.dp),
            )
        }
        Row(modifier = Modifier.fillMaxSize()) {
            tabs.forEachIndexed { index, label ->
                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxHeight()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { onSelect(index) },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        fontSize = 13.5.sp,
                        fontWeight = if (index == selectedIndex) FontWeight.SemiBold else FontWeight.Medium,
                        color = if (index == selectedIndex) {
                            scheme.onSurface
                        } else {
                            scheme.onSurfaceVariantSummary
                        },
                    )
                }
            }
        }
        }
    }
}
