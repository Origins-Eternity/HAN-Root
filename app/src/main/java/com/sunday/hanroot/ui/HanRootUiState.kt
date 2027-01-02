package com.sunday.hanroot.ui

import com.sunday.hanroot.RootEngine
import com.sunday.hanroot.UpdateChecker
import java.io.File

/**
 * 通用二次确认弹窗数据。
 */
data class ConfirmDialogData(
    val title: String,
    val message: String,
    val confirmLabel: String? = null,
    val cancelLabel: String? = null,
    val destructive: Boolean = false,
    val showCancel: Boolean = true,
    val onConfirm: () -> Unit = {},
)

/**
 * 更新检查结果弹窗数据。
 */
sealed interface UpdateDialogData {
    data class Available(
        val info: UpdateChecker.ReleaseInfo,
        val currentVersion: String,
        val notesText: String,
    ) : UpdateDialogData

    data class UpToDate(
        val currentVersion: String,
    ) : UpdateDialogData
}

/**
 * 已安装的 KSU 管理器信息。
 */
data class ManagerOption(
    val packageName: String,
    val label: String,
    val shortLabel: String,
)

/**
 * HAN Root 主界面统一状态模型。
 */
data class HanRootUiState(
    // 底部导航（0=状态 1=日志 2=功能 3=设置）
    val currentTab: Int = 0,

    // 提权进度与状态
    val busy: Boolean = false,
    val rootDone: Boolean = false,
    val flowFailed: Boolean = false,
    val failReason: String? = null,
    val currentStep: Int = 0, // 0..7
    val progressFraction: Float = 0f,
    val phaseText: String = "",
    val tipText: String = "",

    // 设备遥测信息
    val shizukuReady: Boolean = false,
    val model: String = "—",
    val systemVersion: String = "—",
    val kernel: String = "—",
    val kernelShort: String = "—",
    val kernelMode: RootEngine.KernelMode = RootEngine.KernelMode.UNSUPPORTED,
    val compatSummary: String = "—",

    // 实时日志与历史日志（在日志页用分段切换器切换）
    // 注：uptimeText 与 logText 为高频字段，独立存放在 HanRootController，
    // 避免每秒/每行日志都触发顶层 HanRootUiState 复制与整页重组。
    val logSubTab: Int = 0, // 0=实时日志 1=历史记录
    val historyFiles: List<File> = emptyList(),
    val historyNewestFirst: Boolean = true,
    val historyFilter: String = "all", // all | success | failed
    val viewingLogFile: File? = null,
    val viewingLogContent: String = "",

    // 工具箱（LSPosed / Zygisk / 网络）
    val lsposedActive: Boolean = false,
    val zygiskReady: Boolean = false,
    val featureVersions: RootEngine.FeatureVersions = RootEngine.FeatureVersions(),
    val lspFixing: Boolean = false,
    val netFixing: Boolean = false,
    val netIface: String = "",
    val netRoute: String = "",
    val netConn: String = "",
    val netMobile: String = "",
    val netRouteOk: Boolean? = null,
    val netConnLevel: Int = 0, // 0=未知/未Root 1=正常 2=DNS异常 3=不可用
    val netHealthy: Boolean = false,

    // 设置项
    val languageTag: String = "", // "" | "zh-CN" | "en"
    val installedManagers: List<ManagerOption> = emptyList(),
    val selectedManagerPkg: String = "",
    val selectedManagerShortLabel: String = "",
    val selinuxMode: String = "enforcing", // enforcing | permissive
    val autoUpdate: Boolean = true,
    val appVersionLabel: String = "",

    // 液态玻璃弹窗与底部面板状态
    val showFreeNotice: Boolean = false,
    val showRiskDialog: Boolean = false,
    val showPowerSheet: Boolean = false,
    val showCompatSheet: Boolean = false,
    val confirmDialog: ConfirmDialogData? = null,
    val updateDialog: UpdateDialogData? = null,
)
