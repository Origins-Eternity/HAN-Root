package com.sunday.hanroot.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.core.content.pm.PackageInfoCompat
import androidx.core.os.LocaleListCompat
import com.sunday.hanroot.AboutActivity
import com.sunday.hanroot.NativeGate
import com.sunday.hanroot.R
import com.sunday.hanroot.RootEngine
import com.sunday.hanroot.UpdateChecker
import rikka.shizuku.Shizuku
import java.io.File
import java.io.FileOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

/**
 * HAN Root 主业务控制器：
 * 完整承接 Shizuku 授权、防重复启动门禁、REP-AN00 省电模式自动还原、7 步核心流程、
 * 逐行 fsync 日志与历史管理、LSPosed/网络诊断修复、电源控制与 WiFi 风险检查、
 * SELinux 切换、自动更新检查与 NativeGate 首次声明。
 */
class HanRootController(
    private val activity: ComponentActivity,
) {
    private val mainHandler = Handler(Looper.getMainLooper())
    private val prefs by lazy { activity.getSharedPreferences("uaroot", Context.MODE_PRIVATE) }
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    var uiState by mutableStateOf(HanRootUiState())
        private set

    // 高频字段独立成 State：每秒 uptime、每次日志追加都只重组对应页内小组件,
    // 不再复制整个 HanRootUiState 触发 HanRootApp 顶层重组与全屏 backdrop 重采样。
    var uptimeText by mutableStateOf("—")
        private set
    var logText by mutableStateOf("")
        private set

    // 桥接到 Miuix SnackbarHost 的提示回调
    var onShowMessage: ((String) -> Unit)? = null

    // 防止双击、状态恢复或收尾期间重复启动一键 Root
    @Volatile private var flowToken = 0L
    private val flowStartLock = Any()

    @Volatile private var raceTicks = 0
    @Volatile private var lastRaceRound = -1
    @Volatile private var flowFailed = false
    @Volatile private var shizukuReady = false
    @Volatile private var failReason: String? = null
    @Volatile private var rootDone = false
    @Volatile private var lsposedActive = false
    @Volatile private var zygiskReady = false
    @Volatile private var featureVersions = RootEngine.FeatureVersions()

    private var busy = false
    private var netFixing = false
    private var lspFixing = false
    private var wakeLock: PowerManager.WakeLock? = null

    private val logBuf = StringBuilder()
    private val logLock = Any()
    private var logUiPending = false
    private val logUiRunnable = Runnable {
        logUiPending = false
        if (activity.isFinishing || activity.isDestroyed) return@Runnable
        val text = synchronized(logLock) { logBuf.toString() }
        logText = text
    }

    private lateinit var logFile: File
    private var logModel = "UNKNOWN"
    private var logTimeTag = ""
    private var shareTargetFile: File? = null
    /** 重启后功能操作（修复网络/修复 LSP）的会话日志：落到 logs/ 下可分享，不再只写内部 startup.log */

    private val phases: Array<String>
        get() = activity.resources.getStringArray(R.array.phases)

    private val tips: Array<String>
        get() = arrayOf(
            s(R.string.tip_idle), s(R.string.tip_1), s(R.string.tip_2),
            s(R.string.tip_3), s(R.string.tip_4), s(R.string.tip_5),
            s(R.string.tip_6),
        )

    private var tipIndex = 0
    private val tipRunnable = object : Runnable {
        override fun run() {
            if (!activity.isFinishing && !activity.isDestroyed && !flowFailed && !rootDone) {
                val arr = tips
                tipIndex = (tipIndex + 1) % arr.size
                updateState { it.copy(tipText = arr[tipIndex]) }
            }
            mainHandler.postDelayed(this, 5000)
        }
    }

    private var uptimeBaseSec = 0L
    private var uptimeBaseElapsed = 0L
    private val uptimeRunnable = object : Runnable {
        override fun run() {
            if (!activity.isFinishing && !activity.isDestroyed) {
                uptimeText = formatUptime(currentUptimeSec())
            }
            mainHandler.postDelayed(this, 1000)
        }
    }

    private val reqShizuku = 1001
    private val shizukuListener = Shizuku.OnRequestPermissionResultListener { req, grant ->
        if (req == reqShizuku) {
            if (grant == PackageManager.PERMISSION_GRANTED) {
                appendLog(s(R.string.shizuku_ok))
            } else {
                appendLog("Shizuku denied")
            }
            refresh()
        }
    }

    private val rootManagerPackages = arrayOf(
        "me.yuki.fina",
        "me.yuki.fina.pr",
        "com.sukisu.nova",
        "com.sukisu.ultra",
        "com.sukisu.bakasu",
        "com.bakasu.manager",
        "com.resukisu.manager",
        "me.weishu.kernelsu",
        "me.weishu.kernelsu.nova",
        "me.weishu.kernelsu.next",
        "com.rifsxd.ksunext",
    )

    private fun s(resId: Int): String = activity.getString(resId)
    private fun s(resId: Int, vararg args: Any): String = activity.getString(resId, *args)

    private fun runUi(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            if (!activity.isFinishing && !activity.isDestroyed) block()
        } else {
            mainHandler.post {
                if (!activity.isFinishing && !activity.isDestroyed) block()
            }
        }
    }

    private fun updateState(transform: (HanRootUiState) -> HanRootUiState) {
        runUi { uiState = transform(uiState) }
    }

    fun initialize() {
        val savedTab = prefs.getInt("page", 0).coerceIn(0, 3)
        val versionLabel = "v${appVersionName()}" + if (isDevBuild()) " dev" else ""
        val autoUpdate = prefs.getBoolean("auto_update", true)
        val selinux = prefs.getString("selinux_mode", "enforcing") ?: "enforcing"
        val newest = prefs.getBoolean("history_newest_first", true)
        val filter = prefs.getString("history_filter", "all") ?: "all"

        uiState = uiState.copy(
            currentTab = savedTab,
            appVersionLabel = versionLabel,
            autoUpdate = autoUpdate,
            selinuxMode = selinux,
            historyNewestFirst = newest,
            historyFilter = filter,
            tipText = tips[0],
            phaseText = s(R.string.phase_idle_short),
            netIface = s(R.string.net_fix_need_root),
            netRoute = s(R.string.net_fix_need_root),
            netConn = s(R.string.net_fix_need_root),
        )

        loadLastLog()
        RootEngine.init(activity)
        RootEngine.logSink = { msg -> appendLog(msg) }
        RootEngine.onSuAuthRequired = {
            runUi {
                showConfirm(
                    title = s(R.string.su_auth_required_title),
                    message = s(R.string.su_auth_required_message),
                    confirmLabel = s(R.string.su_auth_go_manager),
                    onConfirm = { openRootManager() },
                )
            }
        }
        Shizuku.addRequestPermissionResultListener(shizukuListener)

        updateSettingsMetadata()
        initUptimeBase()

        val bootNow = RootEngine.bootId()
        val hasRootCache = bootNow != null && prefs.getBoolean("root_done", false) &&
            bootNow == prefs.getString("root_done_boot", null)
        if (!hasRootCache) setPhase(-1)

        checkRootState()
        refresh()
        refreshHistoryList()
        mainHandler.postDelayed(tipRunnable, 5000)
        startUptimeTicker()
        if (autoUpdate) checkForUpdate(silent = true)

        mainHandler.postDelayed({
            if (activity.isFinishing || activity.isDestroyed) return@postDelayed
            runCatching {
                NativeGate.maybeShowNotice(
                    activity.filesDir.absolutePath,
                    activity.packageName,
                    prefs.getBoolean("free_notice_shown", false),
                ) {
                    updateState { it.copy(showFreeNotice = true) }
                }
            }
        }, 600)
    }

    fun onResume() {
        mainHandler.removeCallbacks(tipRunnable)
        if (!flowFailed && !rootDone) mainHandler.postDelayed(tipRunnable, 5000)
        startUptimeTicker()
        uptimeText = formatUptime(currentUptimeSec())
        updateSettingsMetadata()
        checkRootState()
        refresh()
    }

    fun onPause() {
        mainHandler.removeCallbacks(tipRunnable)
        mainHandler.removeCallbacks(uptimeRunnable)
    }

    fun onConfigurationChanged() {
        updateSettingsMetadata()
    }

    fun onDestroy() {
        mainHandler.removeCallbacks(tipRunnable)
        mainHandler.removeCallbacks(uptimeRunnable)
        mainHandler.removeCallbacks(logUiRunnable)
        Shizuku.removeRequestPermissionResultListener(shizukuListener)
        releaseWakeLock()
        RootEngine.logSink = null
        RootEngine.onSuAuthRequired = null
    }

    // ==================== 导航与面板控制 ====================

    private var lastHistoryRefreshAt = 0L
    @Volatile private var lastHistorySignature = ""

    fun selectTab(index: Int) {
        val target = index.coerceIn(0, 3)
        prefs.edit().putInt("page", target).apply()
        updateState { it.copy(currentTab = target) }
        // 频繁来回切页时不做重复磁盘扫描，避免日志页切入卡顿
        if (target == 1 && System.currentTimeMillis() - lastHistoryRefreshAt > 1_500L) {
            refreshHistoryList()
        }
        if (target == 2) refreshNetStatus()
        if (target == 3) updateSettingsMetadata()
    }

    fun selectLogSubTab(index: Int) {
        val target = index.coerceIn(0, 1)
        updateState { it.copy(logSubTab = target) }
        if (target == 1) refreshHistoryList()
    }

    fun openPowerSheet() {
        if (busy) {
            showToast(s(R.string.power_busy))
            return
        }
        updateState { it.copy(showPowerSheet = true) }
    }

    fun dismissPowerSheet() = updateState { it.copy(showPowerSheet = false) }
    fun openCompatSheet() = updateState { it.copy(showCompatSheet = true) }
    fun dismissCompatSheet() = updateState { it.copy(showCompatSheet = false) }

    fun confirmCurrentCompat(label: String) {
        updateState { it.copy(showCompatSheet = false) }
        showToast(label)
    }

    fun dismissFreeNotice(noMore: Boolean) {
        if (noMore) {
            runCatching { NativeGate.markNoticeShown(activity.filesDir.absolutePath, activity.packageName) }
            prefs.edit().putBoolean("free_notice_shown", true).apply()
        }
        updateState { it.copy(showFreeNotice = false) }
    }

    fun requestStartRoot() {
        if (busy || flowToken != 0L) return
        if (rootDone) {
            appendLog("IGNORED one-click: root already marked ready in this boot")
            showToast(s(R.string.phase_rooted))
            return
        }
        // Shizuku 尚未授权时直接拉起授权，不弹风险提示
        if (!RootEngine.shizukuAvailable()) {
            appendLog("Shizuku not ready")
            openOrRequestShizuku()
            return
        }
        updateState { it.copy(showRiskDialog = true) }
    }

    fun dismissRiskDialog() = updateState { it.copy(showRiskDialog = false) }

    fun confirmRiskAndStart() {
        updateState { it.copy(showRiskDialog = false) }
        checkAndStartFlow()
    }

    fun dismissConfirmDialog() = updateState { it.copy(confirmDialog = null) }
    fun dismissUpdateDialog() = updateState { it.copy(updateDialog = null) }

    fun openReleaseUrl(url: String) {
        updateState { it.copy(updateDialog = null) }
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (_: Exception) {
            showToast(s(R.string.browser_not_found))
        }
    }

    fun openAboutPage() {
        activity.startActivity(Intent(activity, AboutActivity::class.java))
    }

    fun openGithub() {
        try {
            activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(s(R.string.github_url))))
        } catch (_: Exception) {
            showToast(s(R.string.browser_not_found))
        }
    }

    // ==================== 历史日志与复制分享 ====================

    fun toggleHistorySort() {
        val newest = !prefs.getBoolean("history_newest_first", true)
        prefs.edit().putBoolean("history_newest_first", newest).apply()
        updateState { it.copy(historyNewestFirst = newest) }
        refreshHistoryList()
    }

    fun setHistoryFilter(filter: String) {
        prefs.edit().putString("history_filter", filter).apply()
        updateState { it.copy(historyFilter = filter) }
        refreshHistoryList()
    }

    fun viewHistoryFile(file: File) {
        val text = runCatching { file.readText() }.getOrDefault("")
        updateState { it.copy(viewingLogFile = file, viewingLogContent = text) }
    }

    fun dismissViewingLog() {
        updateState { it.copy(viewingLogFile = null, viewingLogContent = "") }
    }

    fun copyText(text: String) {
        val cm = activity.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("uaroot-log", text))
        showToast(s(R.string.toast_log_copied))
    }

    fun copyLog() {
        val text = synchronized(logLock) { logBuf.toString() }
        copyText(text)
    }

    fun shareCurrentLog() {
        val target = shareTargetFile ?: if (::logFile.isInitialized) logFile else null
        if (target == null || !target.exists()) {
            showToast(s(R.string.log_share_fail))
            return
        }
        shareLogFile(target)
    }

    fun shareLogFile(file: File) {
        try {
            val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, s(R.string.log_share_subject) + " " + file.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            activity.startActivity(Intent.createChooser(intent, s(R.string.history_share)))
        } catch (_: Exception) {
            showToast(s(R.string.log_share_fail))
        }
    }

    fun refreshHistoryList() {
        lastHistoryRefreshAt = System.currentTimeMillis()
        val newest = prefs.getBoolean("history_newest_first", true)
        val filter = prefs.getString("history_filter", "all") ?: "all"
        thread {
            val files = logDir().listFiles { f ->
                val statusOk = when (filter) {
                    "success" -> f.name.contains("成功") ||
                        (f.name.contains("-BOOT-") &&
                            runCatching { f.readText().contains("提权成功 PWN_SUCCESS") }.getOrDefault(false))
                    "failed" -> f.name.contains("失败") ||
                        (f.name.contains("-BOOT-") &&
                            runCatching { f.readText().contains("=== ATTEMPT FINISHED: 失败") }.getOrDefault(false))
                    else -> true
                }
                f.isFile && f.name.endsWith(".txt") && !f.name.endsWith("-RUNNING.txt") && statusOk
            }?.let { list ->
                if (newest) list.sortedByDescending { it.lastModified() }
                else list.sortedBy { it.lastModified() }
            } ?: emptyList()
            // 列表未变化时不触发整页重组
            val signature = files.joinToString("|") { "${it.absolutePath}:${it.lastModified()}" }
            if (signature != lastHistorySignature) {
                lastHistorySignature = signature
                updateState { it.copy(historyFiles = files) }
            }
        }
    }

    // ==================== 设置项 ====================

    fun setLanguage(tag: String) {
        if (busy) {
            showToast(s(R.string.busy_no_switch))
            return
        }
        val locales = if (tag.isEmpty()) LocaleListCompat.getEmptyLocaleList()
        else LocaleListCompat.forLanguageTags(tag)
        AppCompatDelegate.setApplicationLocales(locales)
        updateSettingsMetadata()
    }

    fun setManualManager(packageName: String) {
        if (busy) {
            showToast(s(R.string.busy_no_switch))
            return
        }
        prefs.edit().putString("manual_manager", packageName).apply()
        updateSettingsMetadata()
    }

    fun setSelinuxMode(mode: String) {
        if (busy) {
            showToast(s(R.string.busy_no_switch))
            return
        }
        prefs.edit().putString("selinux_mode", mode).apply()
        updateState { it.copy(selinuxMode = mode) }
        val enforce = mode == "enforcing"
        val label = s(if (enforce) R.string.selinux_enforcing else R.string.selinux_permissive)
        thread {
            val r = RootEngine.applySelinuxMode(enforce)
            runUi {
                showToast(
                    if (r.isSuccess) s(R.string.selinux_applied, label)
                    else s(R.string.selinux_next_root, label),
                )
            }
        }
    }

    fun setAutoUpdate(enabled: Boolean) {
        prefs.edit().putBoolean("auto_update", enabled).apply()
        updateState { it.copy(autoUpdate = enabled) }
    }

    private fun updateSettingsMetadata() {
        val tag = AppCompatDelegate.getApplicationLocales().get(0)?.language ?: ""
        val langTag = when {
            tag.isEmpty() -> ""
            tag.startsWith("zh") -> "zh-CN"
            else -> "en"
        }
        val installed = installedManagers()
        val options = installed.map { pi ->
            ManagerOption(
                packageName = pi.packageName,
                label = managerLabel(pi),
                shortLabel = managerShortLabel(pi),
            )
        }
        val savedManager = prefs.getString("manual_manager", "") ?: ""
        val exact = options.firstOrNull { it.packageName == savedManager }
        val shortLabel = when {
            exact != null -> exact.shortLabel
            options.isEmpty() -> s(R.string.manager_none)
            else -> s(R.string.manager_auto)
        }
        updateState {
            it.copy(
                languageTag = langTag,
                installedManagers = options,
                selectedManagerPkg = exact?.packageName ?: "",
                selectedManagerShortLabel = shortLabel,
                selinuxMode = prefs.getString("selinux_mode", "enforcing") ?: "enforcing",
            )
        }
    }

    // ==================== 电源控制 ====================

    fun requestPowerOff() {
        dismissPowerSheet()
        showConfirm(
            title = s(R.string.power_off_confirm_title),
            message = s(R.string.power_off_confirm_message),
            destructive = true,
        ) {
            performPower(s(R.string.powering_off)) { RootEngine.powerOff() }
        }
    }

    fun requestRestart() {
        dismissPowerSheet()
        showConfirm(
            title = s(R.string.restart_confirm_title),
            message = s(R.string.restart_confirm_message),
            destructive = true,
        ) {
            performPower(s(R.string.restarting)) { RootEngine.restart() }
        }
    }

    fun requestSoftRestart() {
        dismissPowerSheet()
        showConfirm(
            title = s(R.string.soft_restart_confirm_title),
            message = s(R.string.soft_restart_confirm_message),
        ) {
            warnWifiBeforeSoftRestart {
                performPower(s(R.string.soft_restarting)) { RootEngine.softReboot() }
            }
        }
    }

    private fun warnWifiBeforeSoftRestart(onProceed: () -> Unit) {
        thread {
            val safe = RootEngine.isWifiSafeBeforeSoftRestart()
            runUi {
                if (safe) {
                    onProceed()
                } else {
                    showConfirm(
                        title = s(R.string.wifi_risk_title),
                        message = s(R.string.wifi_risk_message),
                        onConfirm = onProceed,
                    )
                }
            }
        }
    }

    private fun performPower(message: String, action: () -> Result<Unit>) {
        if (busy) {
            showToast(s(R.string.power_busy))
            return
        }
        appendLog("电源操作：$message")
        showToast(message)
        thread {
            val result = runCatching { action() }.getOrElse { Result.failure(it) }
            val error = result.exceptionOrNull()
            if (error != null) {
                runUi {
                    val detail = error.message?.takeIf { it.isNotBlank() }
                        ?: s(R.string.power_action_failed)
                    appendLog("电源操作失败: $detail")
                    if (detail.startsWith("SOFT_REBOOT_UNSUPPORTED:")) {
                        showConfirm(
                            title = s(R.string.soft_reboot_unsupported_title),
                            message = s(R.string.soft_reboot_unsupported_message),
                            showCancel = false,
                        )
                    } else {
                        showToast(detail)
                    }
                }
            }
        }
    }

    // ==================== 工具箱：LSPosed & 网络修复 ====================

    fun fixLsposed() {
        if (busy || lspFixing) return
        if (!rootDone) {
            showToast(s(R.string.lsposed_need_root))
            return
        }
        if (!requireRootManager()) return

        switchToLatestLog()
        appendLog("[LSP] 点击修复：当前状态=${if (lsposedActive) "已就绪" else "未加载"}")
        lspFixing = true
        updateState { it.copy(lspFixing = true) }
        showToast(s(R.string.lsposed_fixing))

        thread {
            acquireWakeLock()
            val result = try {
                RootEngine.fixLsposed()
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
                releaseWakeLock()
            }
            runUi {
                lspFixing = false
                updateState { it.copy(lspFixing = false) }
                if (result.isSuccess) {
                    val state = result.getOrNull()
                    if (state == "NEED_REBOOT") {
                        appendLog("[LSP] 修复未完成：daemon 已起但 system_server 未连接，需完整重启")
                        toastAndLog(s(R.string.lsposed_need_reboot))
                    } else {
                        markLspDone()
                        updateState { it.copy(lsposedActive = true) }
                        appendLog("[LSP] 修复成功：System server: connected")
                        toastAndLog(s(R.string.lsposed_fix_ok))
                    }
                } else {
                    val msg = result.exceptionOrNull()?.message ?: ""
                    appendLog("=== LSP REPAIR FAILED === $msg")
                    when {
                        msg.startsWith("MISSING_MODULES:") -> {
                            val body = msg.removePrefix("MISSING_MODULES:")
                            val missZ = body.contains("Zygisk Next（zygisksu）")
                            val missL = body.contains("LSPosed（zygisk_lsposed）") ||
                                body.contains("LSPosed 模块文件不完整")
                            val titleRes = when {
                                missZ && missL -> R.string.modules_missing_title
                                missZ -> R.string.zygisk_module_missing_title
                                else -> R.string.lsposed_modules_missing_title
                            }
                            showConfirm(s(titleRes), body) { openRootManager() }
                        }
                        msg.startsWith("NEED_SOFT_REBOOT:") || msg.startsWith("MODULES_PENDING:") -> {
                            appendLog("[LSP] 需要先软重启激活 Zygisk Next / LSPosed：${msg.take(160)}")
                            showConfirm(
                                s(R.string.lsposed_need_soft_reboot_title),
                                s(R.string.lsposed_need_soft_reboot_message),
                            ) {
                                performPower(s(R.string.soft_restarting)) { RootEngine.softReboot() }
                            }
                        }
                        else -> {
                            toastAndLog("${s(R.string.lsposed_fix_failed)}：$msg")
                        }
                    }
                }
            }
        }
    }

    fun fixNetwork() {
        if (busy || netFixing) return
        if (!rootDone) {
            showToast(s(R.string.net_fix_need_root))
            return
        }
        switchToLatestLog()
        netFixing = true
        updateState { it.copy(netFixing = true) }
        appendLog("[NET] 点击修复网络")
        thread {
            val r = RootEngine.fixNetwork()
            runUi {
                netFixing = false
                updateState { it.copy(netFixing = false) }
                val out = r.getOrNull()
                if (out != null) {
                    appendLog("[NET] 修复结果：${out.replace('\n', ' ').take(600)}")
                    val ok = out.contains("PING_DNS=OK") ||
                        (out.contains("PING_IP=OK") && !out.contains("PING_DNS=FAIL"))
                    when {
                        ok && out.contains("DEFNET=none") -> toastAndLog(s(R.string.net_fix_defnet_none))
                        ok && out.contains("LAN_STATUS=bad") -> toastAndLog(s(R.string.net_fix_lan_bad))
                        else -> toastAndLog(s(if (ok) R.string.net_fix_ok else R.string.net_fix_fail))
                    }
                    refreshNetStatus()
                } else {
                    val rawMsg = r.exceptionOrNull()?.message ?: ""
                    val msg = rawMsg.removePrefix("ROOT_CHANNEL_UNAVAILABLE:")
                        .removePrefix("SHIZUKU_DOWN:")
                    appendLog("[NET] 修复失败：${rawMsg.replace('\n', ' ').take(600)}")
                    toastAndLog("${s(R.string.net_fix_fail)}：${msg.lineSequence().firstOrNull().orEmpty().take(80)}")
                }
            }
        }
    }

    fun refreshNetStatus() {
        updateState { it.copy(netConn = s(R.string.net_conn_checking), netConnLevel = 0) }
        thread {
            val st = RootEngine.netStatus()
            if (!st.available) {
                val dash = s(R.string.dash)
                updateState {
                    it.copy(
                        netIface = s(R.string.net_channel_unavailable),
                        netRoute = dash,
                        netConn = dash,
                        netMobile = dash,
                        netRouteOk = null,
                        netConnLevel = 0,
                        netHealthy = false,
                    )
                }
                return@thread
            }
            val ifaceText = if (st.iface.isEmpty()) s(R.string.net_iface_none)
            else st.iface + (if (st.ip.isNotEmpty()) " · ${st.ip}" else "")
            val routeOk = st.routeOk || st.defaultNet == "cellular"
            val routeText = s(if (routeOk) R.string.net_route_ok else R.string.net_route_missing)
            val (connText, level) = when {
                st.defaultDns -> s(R.string.net_conn_ok) to 1
                st.defaultPing -> s(R.string.net_conn_dns_fail) to 2
                else -> s(R.string.net_conn_fail) to 3
            }
            val mobileText = s(
                when {
                    st.defaultNet == "cellular" -> R.string.net_mobile_ok
                    st.mobileUp && st.defaultNet == "wifi" -> R.string.net_mobile_standby
                    st.mobileUp -> R.string.net_mobile_not_default
                    else -> R.string.net_mobile_none
                },
            )
            updateState {
                it.copy(
                    netIface = ifaceText,
                    netRoute = routeText,
                    netConn = connText,
                    netMobile = mobileText,
                    netRouteOk = routeOk,
                    netConnLevel = level,
                    netHealthy = st.healthy,
                )
            }
        }
    }

    // ==================== 更新检查 ====================

    fun checkForUpdate(silent: Boolean = false) {
        if (!silent) showToast(s(R.string.update_checking))
        appendLog("检查更新开始（silent=$silent，当前 v${appVersionName()}）")
        thread {
            val result = UpdateChecker.fetchLatest()
            runUi {
                result.onSuccess { info ->
                    val current = appVersionName()
                    if (info == null) {
                        appendLog("检查更新：无已发布版本")
                        if (!silent) {
                            updateState { it.copy(updateDialog = UpdateDialogData.UpToDate(current)) }
                        }
                    } else {
                        val devBuild = isDevBuild()
                        val hasUpdate = UpdateChecker.isUpdateAvailable(info.tag, current, devBuild)
                        val sameVersionRelease = devBuild &&
                            !UpdateChecker.isNewer(info.tag, current) &&
                            UpdateChecker.sameNumericVersion(info.tag, current)
                        appendLog(
                            "检查更新：最新=${info.tag} 当前=v$current 有新版本=$hasUpdate" +
                                if (sameVersionRelease) "（dev→同数字版本正式版）" else "",
                        )
                        if (hasUpdate) {
                            val seenTag = prefs.getString("dev_release_update_seen", "").orEmpty()
                            if (silent && seenTag == info.tag) {
                                appendLog("检查更新：${info.tag} 已提示过，静默跳过")
                            } else {
                                prefs.edit().putString("dev_release_update_seen", info.tag).apply()
                                val rawNotes = info.body.ifEmpty { info.name }
                                val tenLines = rawNotes.lineSequence().take(10).joinToString("\n")
                                val trimmed = if (tenLines.length > 600) tenLines.take(600) + "…" else tenLines
                                val notes = if (trimmed.length < rawNotes.length) {
                                    trimmed + "\n" + s(R.string.update_notes_omitted)
                                } else {
                                    trimmed
                                }
                                updateState {
                                    it.copy(updateDialog = UpdateDialogData.Available(info, current, notes))
                                }
                            }
                        } else if (!silent) {
                            updateState { it.copy(updateDialog = UpdateDialogData.UpToDate(current)) }
                        }
                    }
                }.onFailure { e ->
                    appendLog("检查更新失败：${e.message}")
                    if (!silent) showToast(s(R.string.update_check_failed))
                }
            }
        }
    }

    // ==================== Shizuku 与状态刷新 ====================

    fun openOrRequestShizuku() {
        if (rootDone || shizukuReady) return
        val candidates = arrayOf("moe.shizuku.privileged.api", "moe.shizuku.manager")
        val installed = candidates.firstOrNull { pkg ->
            try {
                activity.packageManager.getPackageInfo(pkg, 0)
                true
            } catch (_: Exception) {
                false
            }
        }
        if (installed == null) {
            appendLog("Shizuku not installed, opening site")
            try {
                activity.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/")))
            } catch (_: Exception) {
                appendLog("Cannot open browser")
            }
            return
        }
        if (!Shizuku.pingBinder()) {
            appendLog("Shizuku service not running, launching app")
            val intent = activity.packageManager.getLaunchIntentForPackage(installed)
            if (intent != null) activity.startActivity(intent)
            else appendLog("Cannot launch Shizuku app")
            return
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            appendLog("Requesting Shizuku permission…")
            try {
                Shizuku.requestPermission(reqShizuku)
            } catch (e: Throwable) {
                appendLog("Permission error: ${e.message}")
            }
            return
        }
        appendLog(s(R.string.shizuku_ok))
        refresh()
    }

    fun refresh() {
        thread {
            val apiReady = RootEngine.shizukuAvailable()
            val rooted = rootDone
            val rootReady = rooted || RootEngine.isRootedViaSu() || RootEngine.isKernelRootLoaded()
            val info = RootEngine.deviceInfo()
            if (rootReady) {
                val active = RootEngine.lsposedActive()
                if (active != lsposedActive) {
                    appendLog("[LSP] 状态刷新：${if (active) "已就绪" else "未加载"}（lspctl: ${RootEngine.lastLspStatus.take(140).replace('\n', ' ')}）")
                }
                lsposedActive = active
                if (active) markLspDone()
                else prefs.edit().putBoolean("lsp_done", false).apply()
            } else {
                if (lsposedActive) appendLog("[LSP] 状态刷新：Root 通道不可用，清除已就绪缓存")
                lsposedActive = false
            }
            featureVersions = if (rootReady) RootEngine.featureVersions() else RootEngine.FeatureVersions()
            zygiskReady = if (rootReady) RootEngine.zygiskInjected() else false
            shizukuReady = apiReady

            val chainRes = when (info.kernelMode) {
                RootEngine.KernelMode.TARGET_515194,
                RootEngine.KernelMode.TARGET_515180,
                RootEngine.KernelMode.KSU_510 -> R.string.chain_143204
                else -> R.string.compat_bad
            }
            val compatStr = "${info.kernelShort}（${s(chainRes)}）"
            val dash = s(R.string.dash)

            updateState {
                it.copy(
                    shizukuReady = apiReady,
                    rootDone = rootDone,
                    lsposedActive = lsposedActive,
                    zygiskReady = zygiskReady,
                    featureVersions = featureVersions,
                    model = info.model.ifEmpty { dash },
                    systemVersion = info.systemVersion.ifEmpty { dash },
                    kernel = info.kernel.ifEmpty { dash },
                    kernelShort = info.kernelShort.ifEmpty { dash },
                    kernelMode = info.kernelMode,
                    compatSummary = compatStr,
                )
            }
        }
    }

    private fun checkRootState() {
        thread {
            val bootId = RootEngine.bootId()
            val flagged = prefs.getBoolean("root_done", false)
            val storedBoot = prefs.getString("root_done_boot", null)
            val sameBoot = bootId != null && flagged && bootId == storedBoot

            // 不能用 isHanSuAlive() 直接判已 Root：它只验 uid=0，不验 u:r:ksu:s0，
            // 会命中 [3/7] 残留的 ueventd 域 14444 守护。
            var rooted = RootEngine.isKsuRootReady()
            if (!rooted && sameBoot && !busy) {
                appendLog("[SU] 检测到同一次开机但 Root 通道未恢复，等待并尝试重建 14444 守护…")
                rooted = RootEngine.recoverAfterSoftReboot(90_000L)
                if (!rooted) {
                    appendLog("[SU] 软重启后 Root 通道恢复失败（kernelLoaded=${RootEngine.isKernelRootLoaded()}），判定 Root 已丢失")
                }
            }
            rootDone = rooted
            if (rooted && !RootEngine.isHanSuAlive()) {
                val revived = RootEngine.ensureKsuContextDaemon()
                appendLog("[SU] 软重启后内置 su 丢失，自动重建 14444 守护=$revived（kernelLoaded=${RootEngine.isKernelRootLoaded()}）")
            }
            if (rooted) {
                runCatching { RootEngine.installSuReviveScripts() }
                prefs.edit().putBoolean("flow_failed", false).putString("flow_failed_reason", null).apply()
                markRootDone()
                runUi { if (!busy) showRootedState() }
                refreshNetStatus()
                if (prefs.getBoolean("lsp_fix_pending", false)) {
                    prefs.edit().putBoolean("lsp_fix_pending", false).apply()
                }
                RootEngine.ensureLspDaemon()
                    .onSuccess { out -> out.lineSequence().forEach { appendLog("LSP_RESUME: $it") } }
                    .onFailure { e -> appendLog("LSP_RESUME failed: ${e.message}") }
            } else {
                val failedBoot = prefs.getString("flow_failed_boot", null)
                flowFailed = bootId != null && prefs.getBoolean("flow_failed", false) && bootId == failedBoot
                // 恢复上次失败原因，主页 Tips 直接显示具体失败原因（如 STEP_ALL_FAILED / QUARANTINE）
                val restoredReason = if (flowFailed) prefs.getString("flow_failed_reason", null) else null
                if (restoredReason != null) failReason = restoredReason
                prefs.edit().putBoolean("root_done", false).putBoolean("lsp_done", false).apply()
                lsposedActive = false
                zygiskReady = false
                featureVersions = RootEngine.FeatureVersions()
                updateState {
                    it.copy(
                        rootDone = false,
                        flowFailed = flowFailed,
                        failReason = restoredReason,
                        tipText = if (flowFailed && restoredReason != null) restoredReason else it.tipText,
                        lsposedActive = false,
                        zygiskReady = false,
                        featureVersions = featureVersions,
                    )
                }
                refreshNetStatus()
            }
        }
    }

    private fun markRootDone() {
        rootDone = true
        prefs.edit()
            .putBoolean("root_done", true)
            .putString("root_done_boot", RootEngine.bootId())
            .apply()
    }

    private fun markLspDone() {
        lsposedActive = true
        prefs.edit()
            .putBoolean("lsp_done", true)
            .putString("lsp_done_boot", RootEngine.bootId())
            .apply()
    }

    private fun showRootedState() {
        flowFailed = false
        failReason = null
        mainHandler.removeCallbacks(tipRunnable)
        updateState {
            it.copy(
                rootDone = true,
                flowFailed = false,
                failReason = null,
                currentStep = phases.size,
                progressFraction = 1f,
                phaseText = s(R.string.phase_rooted),
                tipText = s(R.string.tip_rooted),
            )
        }
    }

    private fun setPhase(index: Int) {
        val list = phases
        val step = if (index < 0) 0 else index + 1
        val targetFrac = if (index < 0) 0f else (index.toFloat() / list.size).coerceIn(0f, 1f)
        updateState { st ->
            st.copy(
                currentStep = step,
                progressFraction = if (index < 0) 0f else maxOf(st.progressFraction, targetFrac),
                phaseText = if (index < 0) s(R.string.phase_idle_short) else list[index],
                flowFailed = false,
            )
        }
    }

    private fun updateRaceProgress(line: String) {
        if (line.contains("全量扫描") || line.contains("启动 pwn_stage")) {
            lastRaceRound = -1
            return
        }
        val round = Regex("STEP attempt=(\\d+)").find(line)?.groupValues?.get(1)?.toIntOrNull() ?: return
        if (round == lastRaceRound) return
        lastRaceRound = round
        raceTicks++
        val total = phases.size.coerceAtLeast(1)
        val span = 1f / total
        val within = (raceTicks.coerceAtMost(24) / 24f) * span
        val frac = (2 * span + within).coerceIn(0f, 1f)
        updateState { st ->
            st.copy(
                phaseText = s(R.string.phase_race_round, round),
                progressFraction = maxOf(st.progressFraction, frac),
            )
        }
    }

    // ==================== 7 步核心执行流程 ====================

    private fun checkAndStartFlow() {
        if (busy || flowToken != 0L) {
            appendLog("BLOCKED duplicate one-click start while flow active")
            return
        }
        if (rootDone) {
            appendLog("BLOCKED duplicate one-click start: already rooted")
            showToast(s(R.string.phase_rooted))
            return
        }
        if (!requireRootManager()) {
            appendLog("BLOCKED 未检测到 KSU/SukiSU 管理器，请先安装管理器")
            return
        }
        val passed = runCatching {
            var ok = false
            NativeGate.runGuarded(activity.applicationInfo.sourceDir) { ok = true }
            ok
        }.getOrDefault(false)
        if (!passed) return

        val battery = batteryLevel()
        if (battery in 0..20) {
            val msg = s(R.string.low_battery)
            appendLog("BLOCKED $msg (battery=$battery)")
            showToast(msg)
            return
        }
        if (battery < 0) appendLog("Battery level unknown, continue anyway")

        val info = RootEngine.deviceInfo()
        if (!info.supportedKernel) {
            appendLog("BLOCKED kernel mismatch: ${info.kernel}")
            showToast(s(R.string.kernel_blocked))
            return
        }
        if (!RootEngine.shizukuAvailable()) {
            appendLog("Shizuku not ready")
            openOrRequestShizuku()
            return
        }
        startFlow()
    }

    private fun startFlow() {
        val myToken = synchronized(flowStartLock) {
            if (busy || flowToken != 0L || rootDone) {
                appendLog("IGNORED duplicate startFlow: busy=$busy tokenActive=${flowToken != 0L} rootDone=$rootDone")
                return
            }
            busy = true
            val token = SystemClock.elapsedRealtimeNanos().let { if (it == 0L) 1L else it }
            flowToken = token
            token
        }
        val info = runCatching { RootEngine.deviceInfo() }.getOrNull()
        if (info == null || !info.supportedKernel) {
            synchronized(flowStartLock) {
                busy = false
                if (flowToken == myToken) flowToken = 0L
            }
            appendLog(if (info == null) "BLOCKED deviceInfo failed" else "BLOCKED kernel mismatch, offsets would be invalid")
            return
        }

        acquireWakeLock()
        flowFailed = false
        prefs.edit().putBoolean("flow_failed", false).putString("flow_failed_reason", null).apply()
        failReason = null
        rootDone = false
        raceTicks = 0
        lastRaceRound = -1

        updateState {
            it.copy(
                busy = true,
                flowFailed = false,
                failReason = null,
                rootDone = false,
            )
        }
        logText = ""
        mainHandler.removeCallbacks(tipRunnable)
        mainHandler.postDelayed(tipRunnable, 1500)

        newLogFile(info.model)
        synchronized(logLock) { logBuf.clear() }
        appendLog("START")
        appendLog("App: HAN Root ${appVersionString()}")
        appendLog("Model: ${info.model} | Board: ${Build.BOARD}")
        appendLog("System: ${info.systemVersion} (SDK ${Build.VERSION.SDK_INT})")
        appendLog("Kernel: ${info.kernel}")
        appendLog("Uptime: ${info.uptimeSec}s | Battery: ${batteryLevel()}%")

        var step = 0
        var raceStage = "stageA"
        var logSuccess = false
        thread {
            try {
                appendLog("=== BOOT DIAGNOSTICS ===")
                RootEngine.dumpBootDiagnostics().lineSequence().forEach { appendLog(it) }
                appendLog("=== END DIAGNOSTICS ===")

                step = 1
                setPhase(0)
                appendLog("[1/7] 释放内置文件")
                RootEngine.releaseAssets(activity).getOrThrow()
                appendLog("[1/7] OK")
                runCatching { RootEngine.readPrevPwnLog() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { prev ->
                    appendLog("[pwn-prev] 上次 3/7 运行未正常结束（异常中断/内核重启），pwn_auto.log 尾部：")
                    prev.lineSequence().forEach { appendLog("[pwn-prev] $it") }
                }

                step = 2
                setPhase(1)
                appendLog("[2/7] 等待开机稳定（uptime>=180s，idle>=550 连续 3 次）")
                RootEngine.waitForIdle { appendLog(it) }
                appendLog("[2/7] OK")

                step = 3
                setPhase(2)
                runCatching { RootEngine.dumpLastCrash() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { crash ->
                    appendLog("[crash-before-3/7] 上次开机内核崩溃现场：\n${crash.take(2000)}")
                }
                val pwnLabel = if (info.kernelMode == RootEngine.KernelMode.KSU_510)
                    "${info.pwnAsset}（143204）" else "pwn_stage"
                appendLog("[3/7] 竞态提权 $pwnLabel")
                RootEngine.runExploit({ line ->
                    if (line.startsWith("Stage A 已完成")) raceStage = "stageB"
                    else if (line.startsWith("竞态已命中但")) raceStage = "stageA"
                    appendLog(line)
                    updateRaceProgress(line)
                }).getOrThrow()
                appendLog("[3/7] OK PWN_SUCCESS")
                runCatching { RootEngine.dumpLastCrash() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { crash ->
                    appendLog("[crash] 上次开机内核崩溃现场：")
                    crash.lineSequence().forEach { appendLog("[crash] $it") }
                }

                step = 4
                setPhase(3)
                appendLog("[4/7] 导出本次开机 kallsyms")
                val symbols = RootEngine.dumpKallsyms().getOrThrow().trim()
                appendLog("[4/7] OK ${firstNonBlank(symbols)}")

                step = 5
                setPhase(4)
                appendLog("[5/7] 修补 ko 符号、vermagic 与管理器 UAPI")
                appendLog("[5/7] KO=${RootEngine.deviceInfo().koAsset}")
                val managerPi = selectedManager(installedManagers())
                val managerUid = managerPi?.applicationInfo?.uid ?: 0
                appendLog("MANAGER_UID=$managerUid pkg=${managerPi?.packageName ?: "-"}")
                val managerUapi = detectManagerUapi()
                val patchResult = RootEngine.patchKo(managerUapi).getOrThrow()
                patchResult.log.trim().lineSequence().filter { it.isNotBlank() }
                    .forEach { appendLog("[5/7] $it") }
                if (patchResult.unresolvedCount > 0) {
                    val names = patchResult.unresolvedNames.joinToString(",").ifBlank { "见上方日志" }
                    appendLog("[5/7] WARN: ko_patch 仍有 ${patchResult.unresolvedCount} 个符号未解析（$names），继续进 [6/7] 由 insmod 实证")
                }
                appendLog("[5/7] OK UAPI$managerUapi")

                step = 6
                setPhase(5)
                appendLog("[6/7] 加载 KernelSU 模块（同步等待 ksud 初始化与管理器激活）")
                val loaded = RootEngine.loadKo(
                    managerUid,
                    managerPi?.packageName ?: "me.weishu.kernelsu",
                ).getOrThrow().trim()
                loaded.lineSequence().filter { it.isNotBlank() }.forEach { appendLog("[6/7] $it") }
                // 【2027-01-02】su 就绪时也校验 ksud 版本：/data/adb/ksud 若是其他分支
                // 旧版（如 Nova 随机名 ksud 未装、KernelSU 布局残留），管理器永远「未安装」。
                if (RootEngine.lastLoadKoSuOk) {
                    runCatching {
                        RootEngine.ensureKsudMatchesManager(
                            managerUapi,
                            managerPi?.packageName ?: "me.weishu.kernelsu",
                        )
                    }.getOrDefault("KSUD_UAPI_CHECK_FAILED")
                        .lineSequence().filter { it.isNotBlank() }
                        .forEach { appendLog("[6/7] $it") }
                    // 动态注册当前管理器 APK 的 v2 签名证书到内核 dynamic_manager，
                    // 免得每次换版本/换签名都要重编 ko 加白名单（重启后需重新注册，故每轮提权都跑）
                    runCatching {
                        RootEngine.ensureDynamicManagerRegistered(
                            managerPi?.packageName ?: "me.weishu.kernelsu",
                            managerPi?.applicationInfo?.uid ?: -1,
                        )
                    }.getOrDefault("DYNAMIC_MGR_REGISTER_FAILED")
                        .lineSequence().filter { it.isNotBlank() }
                        .forEach { appendLog("[6/7] $it") }
                }

                step = 7
                setPhase(6)
                appendLog("[7/7] 收尾：清理看门狗计数")
                val enforceSelinux = prefs.getString("selinux_mode", "enforcing") != "permissive"
                if (RootEngine.lastLoadKoSuOk) {
                    appendLog("[7/7] 切 Enforcing 前重建 14444 守护为 ksu 域…")
                    runCatching { RootEngine.ensureKsuContextDaemon() }
                }
                RootEngine.postRootCleanup(enforceSelinux)
                    .onSuccess { out -> out.lineSequence().forEach { appendLog("[7/7] $it") } }
                    .onFailure { e -> appendLog("[7/7] 收尾失败（不影响 Root）：${e.message}") }

                val ksuActivated = RootEngine.lastLoadKoSuOk
                if (ksuActivated) {
                    logSuccess = true
                    markRootDone()
                    appendLog("[7/7] 完成，KernelSU 越狱已激活，正在跳转到管理器给 HAN Root 授权")
                    appendLog("Verify: su -c id -> uid=0(root) context=u:r:ksu:s0")
                    appendLog("DONE")
                    appendLog("[7/7] 检测 Root su 通道…")
                    thread {
                        // 无条件走 ensureKsuContextDaemon()（内部有 5s 节流与 ksu 域校验），
                        // 不能仅凭 isHanSuAlive() 跳过，否则在线但非 ksu 域时切 Enforcing 后 su 会失效。
                        appendLog("[7/7] 重建 14444 守护为 ksu 域…")
                        runCatching { RootEngine.ensureKsuContextDaemon() }
                        val shellRootReady = runCatching { RootEngine.isRootedViaSu() }.getOrDefault(false)
                        if (shellRootReady) {
                            appendLog("[7/7] Root su 已就绪")
                        } else {
                            appendLog("[7/7] HAN Root 未授权 su，弹授权引导")
                        }
                    }
                    // 主动重启管理器让其从新 ko 获取 [ksu_driver] fd，再跳转到管理器
                    managerPi?.packageName?.let { pkg ->
                        appendLog("[7/7] 重启管理器刷新 KernelSU 状态：$pkg")
                        RootEngine.restartRootManager(pkg)
                    }
                    runUi { openRootManager() }
                } else {
                    rootDone = false
                    failReason = if (!RootEngine.lastLoadKoSuOk) {
                        "SU_VERIFIED=0：su 未就绪，未标记已 Root"
                    } else {
                        "KSU_ACTIVE=0：KernelSU 管理器未激活（首页仍显示未安装），未标记已 Root"
                    }
                    appendLog("[7/7] $failReason；请附本日志反馈，勿在同次开机重复叠跑提权")
                    updateState { it.copy(rootDone = false, failReason = failReason) }
                }
            } catch (e: Throwable) {
                flowFailed = true
                val reason = e.message?.takeIf { it.isNotBlank() }
                    ?: "竞态未命中，请重启后再试（${e.javaClass.simpleName}）"
                prefs.edit()
                    .putBoolean("flow_failed", true)
                    .putString("flow_failed_boot", RootEngine.bootId())
                    .putString("flow_failed_reason", reason.take(200))
                    .apply()
                failReason = reason
                appendLog("FAILED at step $step/7: $reason")
                appendLog(
                    when (step) {
                        3 -> "竞态失败属正常，重启后再试；若持续第三步失败，请附日志反馈。"
                        5 -> "符号修补失败：[5/7] 未通过，未进入模块加载；与第 3 步竞态无关，请附日志反馈。"
                        6 -> "模块加载失败：[6/7] insmod 未成功；与第 3 步竞态无关，请勿反复重启重试，请附日志反馈。"
                        else -> "若反复失败，请附日志反馈。"
                    },
                )
                if (runCatching { RootEngine.isRooted() }.getOrDefault(false)) {
                    appendLog("设备已有 Root 残留：本次失败不代表当前无 Root，日志末尾的 uid=0(root) 可能来自此前成功的 root_payload。")
                }
            } finally {
                finalizeLogName(logSuccess, failReason, step, raceStage)
                synchronized(flowStartLock) {
                    busy = false
                    if (flowToken == myToken) flowToken = 0L
                }
                releaseWakeLock()
                runUi {
                    if (flowFailed) {
                        updateState {
                            it.copy(
                                busy = false,
                                flowFailed = true,
                                failReason = failReason,
                                phaseText = s(R.string.phase_failed),
                                tipText = failReason ?: s(R.string.tip_failed),
                            )
                        }
                    } else if (rootDone) {
                        updateState { it.copy(busy = false) }
                        showRootedState()
                    } else {
                        updateState { it.copy(busy = false) }
                    }
                    mainHandler.removeCallbacks(tipRunnable)
                    if (!flowFailed && !rootDone) mainHandler.postDelayed(tipRunnable, 5000)
                }
                refreshHistoryList()
                refresh()
            }
        }
    }

    // ==================== 管理器与 UAPI 辅助 ====================

    private fun installedManagers(): List<PackageInfo> {
        val found = LinkedHashMap<String, PackageInfo>()
        for (pkg in rootManagerPackages) {
            val pi = runCatching { activity.packageManager.getPackageInfo(pkg, 0) }.getOrNull() ?: continue
            found[pi.packageName] = pi
        }
        val matched = runCatching {
            activity.packageManager.getInstalledPackages(0).filter { pi ->
                val p = pi.packageName.lowercase(Locale.ROOT)
                p.contains("kernelsu") || p.contains("sukisu") || p.contains("bakasu") ||
                    p.contains("resukisu") || p.contains("ksunext") || p.contains("finasu") ||
                    p.startsWith("me.yuki.fina") || p.contains(".ksu")
            }
        }.getOrDefault(emptyList())
        matched.forEach { found.putIfAbsent(it.packageName, it) }
        return found.values.toList()
    }

    private fun managerShortLabel(pi: PackageInfo): String =
        runCatching { pi.applicationInfo?.loadLabel(activity.packageManager)?.toString() }.getOrNull()
            ?.takeIf { it.isNotBlank() && it != pi.packageName } ?: pi.packageName

    private fun managerLabel(pi: PackageInfo): String {
        val v = pi.versionName.orEmpty()
        return if (v.isEmpty()) managerShortLabel(pi) else "${managerShortLabel(pi)} $v"
    }

    private fun selectedManager(installed: List<PackageInfo>): PackageInfo? {
        val saved = prefs.getString("manual_manager", "") ?: ""
        if (saved.isNotEmpty()) installed.firstOrNull { it.packageName == saved }?.let { return it }
        return installed.firstOrNull()
    }

    private fun requireRootManager(): Boolean {
        if (installedManagers().isNotEmpty()) return true
        showConfirm(
            title = s(R.string.manager_missing_title),
            message = s(R.string.manager_missing_message),
            showCancel = false,
        )
        return false
    }

    private fun openRootManager() {
        val chosen = selectedManager(installedManagers())
        if (chosen != null) {
            val intent = activity.packageManager.getLaunchIntentForPackage(chosen.packageName)
            if (intent != null) {
                activity.startActivity(intent)
                return
            }
        }
        showToast(s(R.string.root_manager_not_found))
    }

    private fun detectManagerUapi(): Int {
        val installed = installedManagers()
        val pi = selectedManager(installed)
        if (pi == null) {
            appendLog("MANAGER 未检测到已知管理器，沿用 UAPI7")
            return 7
        }
        val name = pi.versionName.orEmpty()
        val code = PackageInfoCompat.getLongVersionCode(pi)
        val uapi = managerUapiFrom(pi.packageName, name, code)
        val manual = prefs.getString("manual_manager", "").orEmpty().isNotEmpty()
        appendLog("MANAGER ${pi.packageName} version=$name code=$code -> UAPI$uapi${if (manual) " (自选)" else " (自动)"}")
        return uapi
    }

    private fun managerUapiFrom(pkg: String, name: String, code: Long): Int {
        val n = name.lowercase(Locale.ROOT)
        val p = pkg.lowercase(Locale.ROOT)
        // FinaSU (LyraVoid/FinaSU) 固定上报 UAPI7（uapi/supercall.h: KERNEL_SU_UAPI_VERSION = 7），
        // versionCode = 30000 + git commit count，versionName = git describe；必须先于通用 code 段判定，
        // 否则 32730..32799 / 35000..35188 段会把 FinaSU 误判成 UAPI6。
        if (p == "me.yuki.fina" || p == "me.yuki.fina.pr" || p.contains("finasu")) return 7
        val isBaka = p.contains("bakasu") || p.contains("resukisu")
        val isSuki = p.contains("sukisu") && !isBaka
        val isKsu = p.contains("kernelsu") && !isSuki && !isBaka
        val ver = Regex("(\\d+)\\.(\\d+)\\.(\\d+)").find(n)?.destructured?.let { (a, b, c) ->
            Triple(a.toInt(), b.toInt(), c.toInt())
        }
        val uapiTag = Regex("\\((\\d+)-(\\d+)\\)").find(n)?.groupValues?.getOrNull(2)?.toIntOrNull()
        return when {
            n.contains("uapi7") -> 7
            n.contains("uapi6") -> 6
            n.contains("uapi5") -> 5
            n.contains("uapi4") -> 4
            uapiTag != null && uapiTag in 4..7 -> uapiTag
            isBaka || p.contains("ksunext") -> 7
            isSuki && ver != null && ver.first == 3 && ver.second == 0 ->
                if (code >= 35189) 7 else if (code >= 35000) 6 else 7
            isKsu && code >= 32767 -> 7
            isKsu && code >= 32700 -> 6
            isKsu && code >= 32680 -> 5
            isKsu && ver != null && ver.first == 3 && ver.second == 3 && ver.third >= 2 -> 7
            isKsu && ver != null && ver.first == 3 && ver.second == 3 && ver.third == 1 -> 6
            isKsu && ver != null && ver.first == 3 && ver.second == 3 && ver.third == 0 -> 5
            code in 33200..33999 -> 7
            code in 32730..32799 -> 6
            code in 35000..35188 -> 6
            code in 35189..35999 || code in 43000..43999 -> 7
            n.contains("4.3") || n.contains("3.4") -> 7
            n.contains("4.2.0") -> 4
            p.contains("kernelsu") -> 2
            else -> 7
        }
    }

    // ==================== 日志落盘、WakeLock、时间与工具 ====================

    private fun logDir(): File {
        val base = activity.getExternalFilesDir(null) ?: activity.filesDir
        return File(base, "logs").apply { mkdirs() }
    }

    /**
     * 功能日志不再单独建文件：修复网络/LSP 直接追加到 logs/ 下最新的一份日志。
     * 若尚无历史日志，则按常规命名新建一份，并接续 startup.log 内容。
     */
    private fun switchToLatestLog() {
        val latest = logDir().listFiles { f -> f.isFile && f.name.endsWith(".txt") }
            ?.maxByOrNull { it.lastModified() }
        if (latest != null) {
            logFile = latest
            shareTargetFile = latest
            return
        }
        newLogFile(RootEngine.deviceInfo().model)
        runCatching {
            val cur = File(activity.filesDir, "startup.log")
            if (cur.exists() && cur.length() > 0) {
                logFile.appendText(cur.readText().takeLast(6000))
            }
        }
    }

    private fun safeNamePart(raw: String): String =
        raw.trim().replace(Regex("[\\\\/:*?\"<>|\\r\\n]"), "_").take(48).ifEmpty { "UNKNOWN" }

    private fun newLogFile(model: String = "UNKNOWN") {
        logModel = safeNamePart(model)
        val baseTime = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
        var tag = baseTime
        var seq = 2
        var candidate = File(logDir(), "$logModel-$tag-RUNNING.txt")
        while (candidate.exists()) {
            tag = "$baseTime-$seq"
            seq++
            candidate = File(logDir(), "$logModel-$tag-RUNNING.txt")
        }
        logTimeTag = tag
        logFile = candidate
        shareTargetFile = candidate
    }

    private fun finalizeLogName(success: Boolean, reason: String?, step: Int, raceStage: String) {
        if (!::logFile.isInitialized) return
        val status = if (success) "成功" else "失败"
        val suffix = if (success) "PWN_SUCCESS"
        else "${failStageTag(step, raceStage, reason)}-${extractFailCause(reason)}"
        appendLog("=== ATTEMPT FINISHED: $status-$suffix ===")
        val dir = logDir()
        var target = File(dir, "$logModel-$logTimeTag-$status-$suffix.txt")
        var seq = 2
        while (target.exists()) {
            target = File(dir, "$logModel-$logTimeTag-$status-$suffix-$seq.txt")
            seq++
        }
        val ok = try {
            logFile.exists() && logFile.renameTo(target)
        } catch (_: Exception) {
            false
        }
        if (ok) {
            logFile = target
            shareTargetFile = target
        } else {
            shareTargetFile = logFile
            appendLog("日志改名失败，保留文件名：${logFile.name}")
        }
    }

    private fun failStageTag(step: Int, raceStage: String, reason: String?): String {
        val r = reason.orEmpty()
        if (step == 3) {
            val isStageB = raceStage == "stageB" ||
                r.contains("Stage A 已就绪") || r.contains("Stage B") ||
                r.contains("已进入 Stage A") || r.contains("PWN_FAILED")
            return if (isStageB) "stageB" else "stageA"
        }
        return if (step in 1..7) "step$step" else "stageA"
    }

    private fun extractFailCause(reason: String?): String {
        if (reason.isNullOrBlank()) return "UNKNOWN"
        val known = listOf(
            "STAGEA_INVALID", "QUARANTINE", "STEP_ALL_FAILED", "PWN_FAILED",
            "提权超时", "提权无进展", "提权进度停滞", "二次竞态失效", "Stage B 未推进",
            "pwn_stage 启动失败", "kernel mismatch",
            "SU_VERIFIED=0", "无本地 Root 通道", "Shizuku not ready",
        )
        for (k in known) {
            if (reason.contains(k, ignoreCase = true)) {
                if ((k == "QUARANTINE" || k == "STAGEA_INVALID") && reason.contains("reason=")) {
                    val detail = reason.substringAfter("reason=").trim()
                    return safeNamePart("$k-${detail.take(28)}")
                }
                return k
            }
        }
        return safeNamePart(reason).take(32)
    }

    private fun loadLastLog() {
        logDir().listFiles { f -> f.isFile && f.name.endsWith("-RUNNING.txt") }?.forEach { f ->
            val text = runCatching { f.readText() }.getOrDefault("")
            val lastStep = Regex("""\[([1-7])/7\]""").findAll(text).lastOrNull()
                ?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val stageTag = when {
                lastStep == 3 && text.contains("Stage A 已完成") -> "stageB"
                lastStep == 3 -> "stageA"
                lastStep in 1..7 -> "step$lastStep"
                else -> "stageA"
            }
            val target = File(logDir(), f.name.removeSuffix("-RUNNING.txt") + "-失败-$stageTag-异常中断.txt")
            if (!target.exists()) f.renameTo(target)
        }
        val latest = logDir().listFiles { f -> f.isFile && f.name.endsWith(".txt") }
            ?.maxByOrNull { it.lastModified() }
        logFile = File(activity.filesDir, "startup.log")
        if (latest == null) {
            logModel = safeNamePart(RootEngine.deviceInfo().model)
            logTimeTag = ""
            shareTargetFile = null
            return
        }
        shareTargetFile = latest
        val parts = latest.nameWithoutExtension.split("-")
        if (parts.size >= 2) {
            logModel = parts[0]
            logTimeTag = parts[1]
        }
        val text = runCatching { latest.readText() }.getOrDefault("")
        synchronized(logLock) {
            logBuf.clear()
            logBuf.append(text)
        }
        logText = text
    }

    fun appendLog(msg: String) {
        val line = "[${timeFmt.format(Date())}] $msg"
        synchronized(logLock) {
            logBuf.appendLine(line)
            if (::logFile.isInitialized) {
                try {
                    FileOutputStream(logFile, true).use { out ->
                        out.write((line + "\n").toByteArray(Charsets.UTF_8))
                        out.flush()
                        out.fd.sync()
                    }
                } catch (_: Exception) {
                }
            }
        }
        runUi {
            if (!logUiPending) {
                logUiPending = true
                mainHandler.post(logUiRunnable)
            }
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = activity.getSystemService(Context.POWER_SERVICE) as PowerManager
            @Suppress("DEPRECATION")
            wakeLock = pm.newWakeLock(
                PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "HANRoot:runtime",
            ).apply {
                setReferenceCounted(false)
                acquire(30 * 60 * 1000L)
            }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
        }
    }

    private fun batteryLevel(): Int {
        val intent = activity.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return -1
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return if (level >= 0 && scale > 0) level * 100 / scale else -1
    }

    private fun initUptimeBase() {
        uptimeBaseSec = RootEngine.deviceInfo().uptimeSec
        uptimeBaseElapsed = SystemClock.elapsedRealtime()
    }

    private fun currentUptimeSec(): Long =
        uptimeBaseSec + (SystemClock.elapsedRealtime() - uptimeBaseElapsed) / 1000L

    private fun startUptimeTicker() {
        mainHandler.removeCallbacks(uptimeRunnable)
        mainHandler.post(uptimeRunnable)
    }

    private fun formatUptime(sec: Long): String = when {
        sec >= 3600 -> s(R.string.uptime_hm, sec / 3600, (sec % 3600) / 60, sec % 60)
        sec >= 60 -> s(R.string.uptime_m, sec / 60, sec % 60)
        else -> s(R.string.uptime_lt1, sec)
    }

    private fun firstNonBlank(text: String): String =
        text.lines().firstOrNull { it.isNotBlank() }?.trim() ?: ""

    private fun appVersionName(): String = try {
        activity.packageManager.getPackageInfo(activity.packageName, 0).versionName ?: ""
    } catch (_: Exception) {
        ""
    }

    private fun appVersionString(): String = try {
        val pi = activity.packageManager.getPackageInfo(activity.packageName, 0)
        "${pi.versionName} (${PackageInfoCompat.getLongVersionCode(pi)})"
    } catch (_: Throwable) {
        "unknown"
    }

    private fun isDevBuild(): Boolean = try {
        activity.packageManager.getApplicationLabel(activity.applicationInfo)
            .toString().contains("dev", ignoreCase = true)
    } catch (_: Exception) {
        false
    }

    fun showToast(msg: String) {
        val oneLine = msg.replace(Regex("\\s+"), " ").trim()
        runUi {
            val sink = onShowMessage
            if (sink != null) {
                sink(oneLine)
            } else {
                Toast.makeText(activity, oneLine.take(36), Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun toastAndLog(msg: String) {
        appendLog(msg)
        showToast(msg)
    }

    private fun showConfirm(
        title: String,
        message: String,
        destructive: Boolean = false,
        showCancel: Boolean = true,
        confirmLabel: String? = null,
        onConfirm: () -> Unit = {},
    ) {
        updateState {
            it.copy(
                confirmDialog = ConfirmDialogData(
                    title = title,
                    message = message,
                    destructive = destructive,
                    showCancel = showCancel,
                    confirmLabel = confirmLabel,
                    onConfirm = onConfirm,
                ),
            )
        }
    }
}
