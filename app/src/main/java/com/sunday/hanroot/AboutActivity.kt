package com.sunday.hanroot

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.appcompat.app.AppCompatActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.sunday.hanroot.ui.AmbientAtmosphereBackdrop
import com.sunday.hanroot.ui.HanGlassTopBar
import com.sunday.hanroot.ui.HanTopBarActionButton
import com.sunday.hanroot.ui.SymbolGlyph
import com.sunday.hanroot.ui.isDarkActive
import com.sunday.hanroot.ui.loadMiuixUiConfig
import com.sunday.hanroot.ui.rememberHanSemanticColors
import com.sunday.hanroot.ui.toPureBlackDarkColors
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.HorizontalDivider
import top.yukonga.miuix.kmp.basic.Scaffold
import top.yukonga.miuix.kmp.basic.SmallTitle
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.blur.layerBackdrop
import top.yukonga.miuix.kmp.blur.rememberLayerBackdrop
import top.yukonga.miuix.kmp.icon.MiuixIcons
import top.yukonga.miuix.kmp.icon.symbol.ChevronBackward
import top.yukonga.miuix.kmp.icon.symbol.Link
import top.yukonga.miuix.kmp.icon.symbol.SecurityBolt
import top.yukonga.miuix.kmp.preference.ArrowPreference
import top.yukonga.miuix.kmp.squircle.LocalSquircleEnabled
import top.yukonga.miuix.kmp.squircle.squircleBackground
import top.yukonga.miuix.kmp.symbol.SymbolWeights
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.theme.ThemeController

/**
 * 关于页：复用主应用 Miuix 液态玻璃主题与超椭圆配置。
 */
class AboutActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Exception) {
            ""
        }

        setContent {
            AboutScreen(
                version = version.ifEmpty { "-" },
                onBack = { finish() },
                onOpenUrl = { url ->
                    runCatching {
                        startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
                    }
                },
            )
        }
    }
}

@Composable
private fun AboutScreen(
    version: String,
    onBack: () -> Unit,
    onOpenUrl: (String) -> Unit,
) {
    val context = LocalContext.current.applicationContext
    val uiConfig = remember { loadMiuixUiConfig(context) }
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

    val intro = stringResource(R.string.about_content)
        .substringBefore("免责声明：")
        .substringBefore("Disclaimer:")
        .trim()

    val creditLinks = remember {
        listOf(
            "UAR / CVE-2026-143204" to "https://github.com/search?q=CVE-2026-143204",
            "GhostLock" to "https://github.com/search?q=GhostLock+Android+root",
            "Sakuramoe233/magic5-one-click-root" to "https://github.com/Sakuramoe233/magic5-one-click-root",
            "HOneClick" to "https://github.com/search?q=HOneClick",
        )
    }
    val uiLinks = remember {
        listOf(
            "Miuix" to "https://github.com/YuKongA/Miuix",
            "AndroidLiquidGlass" to "https://github.com/Kyant0/AndroidLiquidGlass",
            "Jetpack Compose" to "https://developer.android.com/jetpack/compose",
        )
    }

    CompositionLocalProvider(LocalSquircleEnabled provides true) {
        MiuixTheme(controller = themeController) {
            val baseColors = MiuixTheme.colorScheme
            val resolvedColors = if (pureBlackActive) baseColors.toPureBlackDarkColors() else baseColors
            MiuixTheme(colors = resolvedColors) {
                val scheme = MiuixTheme.colorScheme
                val glassSupported = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU
                val blurEnabled = uiConfig.enableProgressiveBlur && glassSupported
                val backdrop = if (blurEnabled) rememberLayerBackdrop() else null
                val listState = rememberLazyListState()
                val isScrolled by remember(listState) {
                    derivedStateOf { listState.canScrollBackward }
                }

                Scaffold(
                    modifier = Modifier.fillMaxSize(),
                    topBar = {
                        HanGlassTopBar(
                            title = stringResource(R.string.about_title),
                            subtitle = stringResource(R.string.about_version_format, version),
                            isContentScrolled = isScrolled,
                            backdrop = backdrop,
                            blurEnabled = blurEnabled,
                            navigationIcon = {
                                HanTopBarActionButton(
                                    symbol = MiuixIcons.Symbol.ChevronBackward,
                                    backdrop = backdrop,
                                    buttonSize = 44.dp,
                                    iconSize = 21.dp,
                                    onClick = onBack,
                                )
                            },
                        )
                    },
                ) { innerPadding ->
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .then(if (backdrop != null) Modifier.layerBackdrop(backdrop) else Modifier),
                    ) {
                        AmbientAtmosphereBackdrop(
                            rootDone = false,
                            busy = false,
                            flowFailed = false,
                            isDark = isDark,
                            pureBlack = pureBlackActive,
                        )

                        LazyColumn(
                            state = listState,
                            modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(
                            top = innerPadding.calculateTopPadding() + 8.dp,
                            bottom = innerPadding.calculateBottomPadding() + 28.dp,
                            start = 16.dp,
                            end = 16.dp,
                        ),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        // 顶部品牌卡片
                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                cornerRadius = 24.dp,
                            ) {
                                Row(
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .padding(20.dp),
                                    verticalAlignment = Alignment.CenterVertically,
                                ) {
                                    Box(
                                        modifier = Modifier
                                            .size(56.dp)
                                            .squircleBackground(scheme.primary.copy(alpha = 0.14f), 18.dp),
                                        contentAlignment = Alignment.Center,
                                    ) {
                                        Image(
                                            painter = painterResource(R.mipmap.ic_launcher),
                                            contentDescription = stringResource(R.string.app_name),
                                            contentScale = ContentScale.Crop,
                                            modifier = Modifier
                                                .size(44.dp)
                                                .clip(RoundedCornerShape(12.dp)),
                                        )
                                    }
                                    Spacer(Modifier.width(16.dp))
                                    Column {
                                        Text(
                                            text = stringResource(R.string.app_name),
                                            fontSize = 20.sp,
                                            fontWeight = FontWeight.Bold,
                                            color = scheme.onSurface,
                                        )
                                        Spacer(Modifier.height(4.dp))
                                        Text(
                                            text = stringResource(R.string.about_version_format, version),
                                            fontSize = 13.sp,
                                            color = scheme.primary,
                                            fontWeight = FontWeight.Medium,
                                        )
                                    }
                                }
                            }
                        }

                        // 软件简介
                        item {
                            SmallTitle(
                                text = stringResource(R.string.about_section_intro),
                                insideMargin = PaddingValues(start = 8.dp, top = 4.dp, bottom = 0.dp),
                            )
                        }
                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                cornerRadius = 22.dp,
                            ) {
                                Text(
                                    text = intro,
                                    fontSize = 14.sp,
                                    lineHeight = 21.sp,
                                    color = scheme.onSurface,
                                    modifier = Modifier.padding(18.dp),
                                )
                            }
                        }

                        // 谨防倒卖声明
                        item {
                            SmallTitle(
                                text = stringResource(R.string.about_section_free),
                                insideMargin = PaddingValues(start = 8.dp, top = 4.dp, bottom = 0.dp),
                            )
                        }
                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                cornerRadius = 22.dp,
                            ) {
                                Text(
                                    text = stringResource(R.string.free_notice_content),
                                    fontSize = 14.sp,
                                    lineHeight = 21.sp,
                                    color = scheme.onSurface,
                                    modifier = Modifier.padding(18.dp),
                                )
                            }
                        }

                        // 开源协议
                        item {
                            SmallTitle(
                                text = stringResource(R.string.about_section_license),
                                insideMargin = PaddingValues(start = 8.dp, top = 4.dp, bottom = 0.dp),
                            )
                        }
                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                cornerRadius = 22.dp,
                            ) {
                                Text(
                                    text = stringResource(R.string.license_content),
                                    fontSize = 14.sp,
                                    lineHeight = 21.sp,
                                    color = scheme.onSurface,
                                    modifier = Modifier.padding(18.dp),
                                )
                            }
                        }

                        // 致谢与参考开源项目
                        item {
                            SmallTitle(
                                text = stringResource(R.string.about_section_credits),
                                insideMargin = PaddingValues(start = 8.dp, top = 4.dp, bottom = 0.dp),
                            )
                        }
                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                cornerRadius = 22.dp,
                            ) {
                                creditLinks.forEachIndexed { idx, (name, url) ->
                                    ArrowPreference(
                                        title = name,
                                        summary = url,
                                        startAction = {
                                            Box(
                                                modifier = Modifier
                                                    .padding(end = 12.dp)
                                                    .size(32.dp)
                                                    .squircleBackground(scheme.primary.copy(alpha = 0.12f), 10.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                SymbolGlyph(
                                                    symbol = MiuixIcons.Symbol.Link,
                                                    tint = scheme.primary,
                                                    size = 16.dp,
                                                )
                                            }
                                        },
                                        onClick = { onOpenUrl(url) },
                                    )
                                    if (idx != creditLinks.lastIndex) {
                                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                                    }
                                }
                            }
                        }

                        // 用到的开源 UI
                        item {
                            SmallTitle(
                                text = stringResource(R.string.about_section_ui),
                                insideMargin = PaddingValues(start = 8.dp, top = 4.dp, bottom = 0.dp),
                            )
                        }
                        item {
                            Card(
                                modifier = Modifier.fillMaxWidth(),
                                cornerRadius = 22.dp,
                            ) {
                                uiLinks.forEachIndexed { idx, (name, url) ->
                                    ArrowPreference(
                                        title = name,
                                        summary = url,
                                        startAction = {
                                            Box(
                                                modifier = Modifier
                                                    .padding(end = 12.dp)
                                                    .size(32.dp)
                                                    .squircleBackground(scheme.primary.copy(alpha = 0.12f), 10.dp),
                                                contentAlignment = Alignment.Center,
                                            ) {
                                                SymbolGlyph(
                                                    symbol = MiuixIcons.Symbol.Link,
                                                    tint = scheme.primary,
                                                    size = 16.dp,
                                                )
                                            }
                                        },
                                        onClick = { onOpenUrl(url) },
                                    )
                                    if (idx != uiLinks.lastIndex) {
                                        HorizontalDivider(modifier = Modifier.padding(horizontal = 16.dp))
                                    }
                                }
                            }
                        }
                    }
                }
            }
            }
        }
    }
}
