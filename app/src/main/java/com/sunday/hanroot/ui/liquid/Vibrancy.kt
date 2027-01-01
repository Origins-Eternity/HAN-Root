// 移植自 KernelSU (tiann/KernelSU) 与 Kyant0/AndroidLiquidGlass (Apache 2.0)

package com.sunday.hanroot.ui.liquid

import top.yukonga.miuix.kmp.blur.BackdropEffectScope
import top.yukonga.miuix.kmp.blur.colorControls

/**
 * 提升液态玻璃底栏采样背景的色彩鲜活度（饱和度增强至 1.5x）。
 */
fun BackdropEffectScope.vibrancy() {
    colorControls(
        brightness = 0f,
        contrast = 1f,
        saturation = 1.5f,
    )
}
