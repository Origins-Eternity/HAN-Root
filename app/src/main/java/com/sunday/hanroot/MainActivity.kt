package com.sunday.hanroot

import android.animation.ArgbEvaluator
import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.net.Uri
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.LeadingMarginSpan
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.*
import android.app.Dialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.os.LocaleListCompat
import rikka.shizuku.Shizuku
import java.io.File
import java.text.SimpleDateFormat
import java.util.*
import kotlin.concurrent.thread
import kotlin.jvm.Volatile

class MainActivity : AppCompatActivity() {

    private lateinit var pageStatus: View
    private lateinit var pageRun: View
    private lateinit var pageSettings: View

    // 底部胶囊导航
    private lateinit var navContainer: View
    private lateinit var navIndicator: View
    private lateinit var navStatus: View
    private lateinit var navRun: View
    private lateinit var navSettings: View
    private lateinit var iconStatus: ImageView
    private lateinit var iconRun: ImageView
    private lateinit var iconSettings: ImageView
    private lateinit var labelStatus: TextView
    private lateinit var labelRun: TextView
    private lateinit var labelSettings: TextView
    private var currentPage = 0
    private var indicatorX = 0f

    // 主页进度卡片
    private lateinit var tvPercent: TextView
    private lateinit var tvPhaseInline: TextView
    private lateinit var tvTips: TextView
    private lateinit var progressHome: ProgressBar

    private var currentPct = 0
    private var progressAnimator: ValueAnimator? = null
    @Volatile private var raceTicks = 0
    @Volatile private var lastRaceRound = -1
    @Volatile private var flowFailed = false
    @Volatile private var shizukuReady = false
    // Shizuku 应用授权 + Shell 的 su 授权都可用，才算 LSP 修复链路就绪。
    @Volatile private var lspAuthReady = false
    @Volatile private var failReason: String? = null
    @Volatile private var rootDone = false
    @Volatile private var lsposedActive = false

    // 主页设备信息
    private lateinit var rowShizuku: View
    private lateinit var valShizuku: TextView
    private lateinit var chevronShizuku: View
    private lateinit var valModel: TextView
    private lateinit var valSystem: TextView
    private lateinit var valKernel: TextView
    private lateinit var rowCompat: View
    private lateinit var valCompat: TextView
    private lateinit var compatChevron: View
    private lateinit var valUptime: TextView
    private lateinit var btnPower: View

    // 执行页（仅日志）
    private lateinit var tvLog: TextView
    private lateinit var logScroll: ScrollView

    // 设置页（行式，点击弹窗）
    private lateinit var rowTheme: View
    private lateinit var rowLanguage: View
    private lateinit var rowAbout: View
    private lateinit var rowGithub: View
    private lateinit var rowCheckUpdate: View
    private lateinit var rowUpdateValue: TextView
    private lateinit var switchAutoUpdate: CapsuleSwitch
    private lateinit var rowFixWifi: View
    private lateinit var rowRaceModeValue: TextView
    private lateinit var switchRaceMode: CapsuleSwitch
    private lateinit var rowThemeValue: TextView
    private lateinit var rowLanguageValue: TextView
    private lateinit var chevronTheme: TextView
    private lateinit var chevronLanguage: TextView
    private var optionsPopup: PopupWindow? = null

    private lateinit var btnStart: Button
    private lateinit var btnFixLsposed: Button
    private lateinit var btnHistoryLog: Button
    private lateinit var btnCopyLog: Button
    private lateinit var btnShareLog: Button
    private lateinit var pageHistory: View
    private lateinit var historyList: LinearLayout
    private lateinit var historyEmpty: TextView
    private lateinit var btnHistoryFilter: View
    private lateinit var btnHistorySort: View
    private lateinit var sortArrowUp: TextView
    private lateinit var sortArrowDown: TextView

    private var busy = false
    // 运行时保持屏幕常亮，避免长流程（等待空闲 + 竞态提权）中熄屏打断 Shizuku/进程
    private var wakeLock: PowerManager.WakeLock? = null
    private val logBuf = StringBuilder()
    private val logLock = Any()
    private lateinit var logFile: File
    private var logModel = "UNKNOWN"
    private var logTimeTag = ""
    private val timeFmt = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    private val phases: Array<String> by lazy { resources.getStringArray(R.array.phases) }
    private val tips: Array<String> by lazy {
        arrayOf(
            getString(R.string.tip_idle), getString(R.string.tip_1), getString(R.string.tip_2),
            getString(R.string.tip_3), getString(R.string.tip_4), getString(R.string.tip_5),
            getString(R.string.tip_6)
        )
    }

    // Tips 自动轮播
    private val tipHandler = Handler(Looper.getMainLooper())
    private var tipIndex = 0
    private val tipRunnable = object : Runnable {
        override fun run() {
            if (!isFinishing && !isDestroyed && !flowFailed && !rootDone) {
                tipIndex = (tipIndex + 1) % tips.size
                tvTips.animate().alpha(0f).setDuration(260).withEndAction {
                    tvTips.text = tips[tipIndex]
                    tvTips.animate().alpha(1f).setDuration(320).start()
                }.start()
            }
            tipHandler.postDelayed(this, 5000)
        }
    }

    // 开机时间基准：只在进入 App 时取一次，之后本地计时
    private var uptimeBaseSec = 0L
    private var uptimeBaseElapsed = 0L

    /** 内置计时器：每秒刷新开机时长，不再重复读取设备信息 */
    private val uptimeRunnable = object : Runnable {
        override fun run() {
            if (!isFinishing && !isDestroyed) updateUptimeOnly()
            tipHandler.postDelayed(this, 1000)
        }
    }

    private val reqShizuku = 1001
    private val prefs by lazy { getSharedPreferences("uaroot", Context.MODE_PRIVATE) }

    private val shizukuListener = Shizuku.OnRequestPermissionResultListener { req, grant ->
        if (req == reqShizuku) {
            if (grant == PackageManager.PERMISSION_GRANTED) {
                appendLog(getString(R.string.shizuku_ok))
                refresh()
            } else {
                appendLog("Shizuku denied")
                refresh()
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        pageStatus = findViewById(R.id.pageStatus)
        pageRun = findViewById(R.id.pageRun)
        pageSettings = findViewById(R.id.pageSettings)

        navContainer = findViewById(R.id.navContainer)
        navIndicator = findViewById(R.id.navIndicator)
        navStatus = findViewById(R.id.navStatus)
        navRun = findViewById(R.id.navRun)
        navSettings = findViewById(R.id.navSettings)
        iconStatus = findViewById(R.id.iconStatus)
        iconRun = findViewById(R.id.iconRun)
        iconSettings = findViewById(R.id.iconSettings)
        labelStatus = findViewById(R.id.labelStatus)
        labelRun = findViewById(R.id.labelRun)
        labelSettings = findViewById(R.id.labelSettings)

        tvPercent = findViewById(R.id.tvPercent)
        tvPhaseInline = findViewById(R.id.tvPhaseInline)
        tvTips = findViewById(R.id.tvTips)
        progressHome = findViewById(R.id.progressHome)

        rowShizuku = findViewById(R.id.rowShizuku)
        valShizuku = findViewById(R.id.valShizuku)
        chevronShizuku = findViewById(R.id.chevronShizuku)
        valModel = findViewById(R.id.valModel)
        valSystem = findViewById(R.id.valSystem)
        valKernel = findViewById(R.id.valKernel)
        rowCompat = findViewById(R.id.rowCompat)
        valCompat = findViewById(R.id.valCompat)
        compatChevron = findViewById(R.id.compatChevron)
        valUptime = findViewById(R.id.valUptime)
        btnPower = findViewById(R.id.btnPower)

        tvLog = findViewById(R.id.tvLog)
        logScroll = findViewById(R.id.logScroll)

        rowTheme = findViewById(R.id.rowTheme)
        rowLanguage = findViewById(R.id.rowLanguage)
        rowAbout = findViewById(R.id.rowAbout)
        rowGithub = findViewById(R.id.rowGithub)
        rowCheckUpdate = findViewById(R.id.rowCheckUpdate)
        rowUpdateValue = findViewById(R.id.rowUpdateValue)
        switchAutoUpdate = findViewById(R.id.switchAutoUpdate)
        rowFixWifi = findViewById(R.id.rowFixWifi)
        rowRaceModeValue = findViewById(R.id.rowRaceModeValue)
        switchRaceMode = findViewById(R.id.switchRaceMode)
        rowThemeValue = findViewById(R.id.rowThemeValue)
        rowLanguageValue = findViewById(R.id.rowLanguageValue)
        chevronTheme = findViewById(R.id.chevronTheme)
        chevronLanguage = findViewById(R.id.chevronLanguage)

        btnStart = findViewById(R.id.btnStart)
        btnFixLsposed = findViewById(R.id.btnFixLsposed)
        btnHistoryLog = findViewById(R.id.btnHistoryLog)
        btnCopyLog = findViewById(R.id.btnCopyLog)
        btnShareLog = findViewById(R.id.btnShareLog)
        pageHistory = findViewById(R.id.pageHistory)
        historyList = findViewById(R.id.historyList)
        historyEmpty = findViewById(R.id.historyEmpty)
        btnHistoryFilter = findViewById(R.id.btnHistoryFilter)
        btnHistorySort = findViewById(R.id.btnHistorySort)
        sortArrowUp = findViewById(R.id.sortArrowUp)
        sortArrowDown = findViewById(R.id.sortArrowDown)

        loadLastLog()
        // 把 RootEngine 所有底层命令执行细节汇聚到日志页，方便测试新功能时一键抓取
        RootEngine.logSink = { msg -> appendLog(msg) }
        Shizuku.addRequestPermissionResultListener(shizukuListener)

        // 导航点击（带动画）
        navStatus.setOnClickListener { switchPage(0) }
        navRun.setOnClickListener { switchPage(1) }
        navSettings.setOnClickListener { switchPage(2) }
        // Shizuku 应用权限 + Shell su 均就绪时不再响应点击（箭头也会隐藏），
        // 只有未授权/授权失效时才弹原生授权框重新获取
        rowShizuku.setOnClickListener {
            if (shizukuReady && lspAuthReady) return@setOnClickListener
            openOrRequestShizuku()
        }
        btnPower.setOnClickListener { showPowerPopup(it) }
        rowCompat.setOnClickListener { showCompatMenu(it) }

        // 主操作
        btnStart.setOnClickListener {
            if (busy) return@setOnClickListener
            // 点击即弹风险提示，3 秒倒计时后手动确认才继续
            showRiskDialog { checkAndStartFlow() }
        }
        btnFixLsposed.setOnClickListener {
            if (busy) return@setOnClickListener
            // 修复按钮走 Shizuku 的 su 通道；Shizuku 或 Shell 授权失效都先引导授权
            if (!shizukuReady || !lspAuthReady) {
                openOrRequestShizuku()
                return@setOnClickListener
            }
            btnFixLsposed.isEnabled = false
            thread {
                acquireWakeLock()
                var fixResult: Result<String>? = null
                try {
                    if (!RootEngine.isRootedViaSu()) {
                        runOnUiThread {
                            lspAuthReady = false
                            btnFixLsposed.isEnabled = true
                            applyLsposedButtonState()
                            // Shell 的 su 授权被撤销：弹确认框引导重新授权
                            openOrRequestShizuku()
                        }
                        return@thread
                    }
                    runOnUiThread {
                        toast(getString(R.string.lsposed_fixing))
                    }
                    fixResult = RootEngine.fixLsposed()
                } finally {
                    releaseWakeLock()
                }
                val result = fixResult ?: Result.failure(IllegalStateException("修复未完成"))
                runOnUiThread {
                    btnFixLsposed.isEnabled = true
                    if (result.isSuccess) {
                        val state = result.getOrNull()
                        if (state == "NEED_REBOOT") {
                            // Zygisk 注入链断裂，App 内无解；如实提示，不假报成功、不禁用按钮
                            toastAndLog(getString(R.string.lsposed_need_reboot), Toast.LENGTH_LONG)
                        } else {
                            // 真实检测到 System server: connected 才算修复成功
                            markLspDone()
                            applyLsposedButtonState()
                            toastAndLog(getString(R.string.lsposed_fix_ok))
                        }
                    } else {
                        val msg = result.exceptionOrNull()?.message ?: ""
                        toastAndLog(getString(R.string.lsposed_fix_failed, msg))
                    }
                }
            }
        }
        btnHistoryLog.setOnClickListener { showHistoryPage() }
        btnCopyLog.setOnClickListener { copyLog() }
        btnShareLog.setOnClickListener { shareLog() }
        findViewById<View>(R.id.btnHistoryBack).setOnClickListener { closeHistoryPage() }
        btnHistoryFilter.setOnClickListener { showHistoryFilterPopup(btnHistoryFilter) }
        btnHistorySort.setOnClickListener {
            val newest = !prefs.getBoolean("history_newest_first", true)
            prefs.edit().putBoolean("history_newest_first", newest).apply()
            updateHistorySortArrows()
            refreshHistoryList()
        }
        updateHistorySortArrows()

        // 设置页：外观行点击弹出浮层，不影响下方行位置
        rowTheme.setOnClickListener {
            if (busy) { toast(getString(R.string.busy_no_switch)); return@setOnClickListener }
            showOptionsPopup(rowTheme, true)
        }
        rowLanguage.setOnClickListener {
            if (busy) { toast(getString(R.string.busy_no_switch)); return@setOnClickListener }
            showOptionsPopup(rowLanguage, false)
        }

        // 设置页：关于跳转独立页面（含感谢与免责声明），GitHub 打开仓库，检查更新
        rowAbout.setOnClickListener { startActivity(Intent(this, AboutActivity::class.java)) }
        rowGithub.setOnClickListener { openGithub() }
        rowUpdateValue.text = "v${appVersionName()}" + if (isDevBuild()) " dev" else ""
        rowCheckUpdate.setOnClickListener { checkForUpdate() }
        rowFixWifi.setOnClickListener {
            if (busy) {
                toast(getString(R.string.busy_no_switch))
                return@setOnClickListener
            }
            rowFixWifi.isEnabled = false
            // 【2026-12-20】即时反馈：脚本可能跑 20+ 秒（su 检测 + 轮询 IP），
            // 点击后到结果弹窗之间没有任何提示，用户会以为「点了没反应」。
            toast(getString(R.string.wifi_repair_starting))
            thread {
                // 【坑】Toast 必须在主线程 show()，在后台线程直接 toastAndLog 会抛
                // "Can't toast on a thread that has not called Looper.prepare()" 导致闪退。
                // 这里后台只取结果，日志与 Toast 全部切回主线程。
                val result = runCatching {
                    acquireWakeLock()
                    try { RootEngine.repairWifi().getOrThrow() } finally { releaseWakeLock() }
                }
                runOnUiThread {
                    rowFixWifi.isEnabled = true
                    result.onSuccess { out ->
                        appendLog("=== WIFI REPAIR ===")
                        out.split('\n').forEach { appendLog(it) }
                        // 修复脚本现在无论是否已有 IP 都做一次温和重连（不再短路），
                        // 有旧 IP 时输出 HAD_IP_BEFORE：提示「已重新连接」并带上 IP。
                        val hadIp = out.lineSequence()
                            .firstOrNull { it.startsWith("HAD_IP_BEFORE=") }
                            ?.removePrefix("HAD_IP_BEFORE=")?.trim().orEmpty()
                        if (!hadIp.isNullOrEmpty()) {
                            toastAndLog(getString(R.string.wifi_reconnected, hadIp), Toast.LENGTH_LONG)
                        } else {
                            toastAndLog(getString(R.string.wifi_repair_ok), Toast.LENGTH_LONG)
                        }
                    }.onFailure { e ->
                        val msg = e.message ?: ""
                        appendLog("=== WIFI REPAIR FAILED === $msg")
                        // 授权类失败：引导用户去赋权，而不是只弹一句干巴巴的「修复失败」
                        if (msg.contains("Root 通道") || msg.contains("授权")) {
                            guideRootAuthForWifi()
                        } else {
                            toastAndLog(getString(R.string.wifi_repair_failed, msg), Toast.LENGTH_LONG)
                        }
                    }
                }
            }
        }
        switchAutoUpdate.setCheckedSilently(prefs.getBoolean("auto_update", true))
        switchAutoUpdate.onCheckedChangeListener = CapsuleSwitch.OnCheckedChangeListener { checked ->
            prefs.edit().putBoolean("auto_update", checked).apply()
        }
        switchRaceMode.setCheckedSilently(prefs.getBoolean("race_fast_mode", true))
        switchRaceMode.onCheckedChangeListener = CapsuleSwitch.OnCheckedChangeListener { checked ->
            prefs.edit().putBoolean("race_fast_mode", checked).apply()
            updateSettingRows()
        }
        updateSettingRows()
        initUptimeBase()
        // 若本开机周期已 Root（prefs 缓存命中），不要重置进度：
        // checkRootState() 会在异步线程里恢复 7/7；否则先显示空闲态。
        // 旧代码无条件 setPhase(-1)，会覆盖异步恢复的完成态，导致退出再进入进度归零。
        val bootNow = RootEngine.bootId()
        val hasRootCache = bootNow != null && prefs.getBoolean("root_done", false) &&
                bootNow == prefs.getString("root_done_boot", null)
        if (!hasRootCache) setPhase(-1)
        checkRootState()
        refresh()
        tvTips.text = tips[0]
        tipHandler.postDelayed(tipRunnable, 5000)
        startUptimeTicker()
        // 启动时自动检查更新（受开关控制，静默：仅发现新版本才弹卡片）
        if (prefs.getBoolean("auto_update", true)) checkForUpdate(silent = true)

        // 恢复上次页面（无动画）
        val savedPage = prefs.getInt("page", 0)
        currentPage = savedPage
        showPagesOnly(savedPage)
        navContainer.post {
            moveIndicator(savedPage, animate = false)
            applyNavState(savedPage, animate = false)
        }
        // 首次启动弹一次免费/反倒卖声明。是否展示由 native 判断（smali 无可见分支），
        // 标记文件与旧版 prefs 迁移都在 native 内完成；需要展示时才回调这里。
        navContainer.postDelayed({
            if (isFinishing || isDestroyed) return@postDelayed
            runCatching {
                NativeGate.maybeShowNotice(
                    filesDir.absolutePath,
                    packageName,
                    prefs.getBoolean("free_notice_shown", false)
                ) { runOnUiThread { if (!isFinishing && !isDestroyed) showFreeNoticeDialog() } }
            }
        }, 600)
    }

    /** 免费/反倒卖声明弹窗：两个按钮都确认并写入标记，避免重复打扰。 */
    private fun showFreeNoticeDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_free_notice, null, false)
        val dialog = Dialog(this)
        dialog.setContentView(view)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setDimAmount(0.65f)
        dialog.setCanceledOnTouchOutside(false)
        // 首行缩进，与页面其他弹窗文案风格一致
        setDialogText(view.findViewById(R.id.freeDialogMessage), getString(R.string.free_notice_content))
        // 「知道了」只关闭本次，下次仍会弹；「不再提示」由 native 写标记文件，以后不再弹。
        view.findViewById<Button>(R.id.freeBtnOk).setOnClickListener { dialog.dismiss() }
        view.findViewById<Button>(R.id.freeBtnNoMore).setOnClickListener {
            runCatching { NativeGate.markNoticeShown(filesDir.absolutePath, packageName) }
            prefs.edit().putBoolean("free_notice_shown", true).apply()
            dialog.dismiss()
        }
        dialog.show()
    }

    override fun onPause() {
        super.onPause()
        pauseAnimations()
        tipHandler.removeCallbacks(uptimeRunnable)
    }

    override fun onBackPressed() {
        if (::pageHistory.isInitialized && pageHistory.visibility == View.VISIBLE) {
            closeHistoryPage()
            return
        }
        super.onBackPressed()
    }

    override fun onResume() {
        super.onResume()
        resumeAnimations()
        updateUptimeOnly()
        checkRootState()
        // 从 Shizuku / 授权管理器返回后，主动重算授权与 LSP 按钮状态
        refresh()
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        // 执行中切语言/主题不重建 Activity，只刷新设置行文字
        updateSettingRows()
    }

    override fun onDestroy() {
        super.onDestroy()
        tipHandler.removeCallbacks(tipRunnable)
        tipHandler.removeCallbacks(uptimeRunnable)
        progressAnimator?.cancel()
        Shizuku.removeRequestPermissionResultListener(shizukuListener)
        releaseWakeLock()
        RootEngine.logSink = null
    }

    /** 运行时点亮并锁住屏幕，最长 30 分钟兜底，防止流程中熄屏 */
    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        runCatching {
            val pm = getSystemService(Context.POWER_SERVICE) as PowerManager
            wakeLock = pm.newWakeLock(
                PowerManager.SCREEN_DIM_WAKE_LOCK or PowerManager.ACQUIRE_CAUSES_WAKEUP,
                "HANRoot:runtime"
            ).apply { setReferenceCounted(false); acquire(30 * 60 * 1000L) }
        }
    }

    private fun releaseWakeLock() {
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
        }
    }

    private fun logDir(): File {
        val base = getExternalFilesDir(null) ?: filesDir
        return File(base, "logs").apply { mkdirs() }
    }

    /** 文件名安全化：去掉机型/原因里不能进文件名的字符，限长 */
    private fun safeNamePart(raw: String): String =
        raw.trim().replace(Regex("[\\\\/:*?\"<>|\\r\\n]"), "_").take(48).ifEmpty { "UNKNOWN" }

    /** 建日志临时文件：先用型号-时间，流程结束后再按结果改名（成功/失败原因当时未知）。 */
    private fun newLogFile(model: String = "UNKNOWN") {
        logModel = safeNamePart(model)
        logTimeTag = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.getDefault()).format(Date())
        logFile = File(logDir(), "$logModel-$logTimeTag-RUNNING.txt")
    }

    /**
     * 流程结束后把临时日志改名为「型号-时间-成功/失败-原因.txt」。
     * 成功原因取 PWN_SUCCESS，失败原因从异常信息里抽取关键短语（如 STEP_ALL_FAILED / QUARANTINE）。
     */
    private fun finalizeLogName(success: Boolean, reason: String?) {
        if (!::logFile.isInitialized) return
        val status = if (success) "成功" else "失败"
        val cause = if (success) "PWN_SUCCESS" else extractFailCause(reason)
        val target = File(logDir(), "$logModel-$logTimeTag-$status-$cause.txt")
        val ok = try {
            if (logFile.exists() && !target.exists()) logFile.renameTo(target) else false
        } catch (_: Exception) { false }
        if (ok) logFile = target
        else appendLog("日志改名失败，保留文件名：${logFile.name}")
    }

    /** 从失败原因里抽一个能进文件名的短标识 */
    private fun extractFailCause(reason: String?): String {
        if (reason.isNullOrBlank()) return "UNKNOWN"
        val known = listOf(
            "STAGEA_INVALID", "QUARANTINE", "STEP_ALL_FAILED", "PWN_FAILED",
            "提权超时", "提权无进展", "pwn_stage 启动失败", "kernel mismatch",
            "无本地 Root 通道", "Shizuku not ready"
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

    /** 启动时加载最后一次日志；日志文件在应用外部目录，重启后仍保留。 */
    private fun loadLastLog() {
        val latest = logDir().listFiles { f ->
            f.isFile && f.name.endsWith(".txt") && !f.name.endsWith("-RUNNING.txt")
        }?.maxByOrNull { it.lastModified() }
        if (latest == null) {
            newLogFile(RootEngine.deviceInfo().model)
            return
        }
        logFile = latest
        // 从文件名还原型号/时间，保证后续改名不会用错前缀
        val parts = latest.nameWithoutExtension.split("-")
        if (parts.size >= 2) {
            logModel = parts[0]
            logTimeTag = parts[1]
        }
        val text = try { latest.readText() } catch (_: Exception) { "" }
        synchronized(logLock) {
            logBuf.clear()
            logBuf.append(text)
        }
        tvLog.text = text
        logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    /** 进入独立历史日志页：用胶囊列表列出 logs/ 下所有已完成日志。
     *  每行最右三个点弹悬浮菜单（查看/分享）；查看=独立弹窗只读展示，
     *  不影响当前日志窗口，也不会往历史文件追加。 */
    private fun showHistoryPage() {
        pageHistory.visibility = View.VISIBLE
        pageHistory.alpha = 0f
        pageHistory.animate().alpha(1f).setDuration(180).start()
        refreshHistoryList()
    }

    private fun closeHistoryPage() {
        optionsPopup?.dismiss()
        pageHistory.visibility = View.GONE
    }

    /** 排序整体控件：文字固定「按时间排序」，用 ↑↓ 箭头亮暗表示当前顺序。
     *  最新优先 = ↑亮↓暗；最早优先 = ↑暗↓亮。 */
    private fun updateHistorySortArrows() {
        val newest = prefs.getBoolean("history_newest_first", true)
        val on = ContextCompat.getColor(this, R.color.primary)
        val off = ContextCompat.getColor(this, R.color.text_hint)
        sortArrowUp.setTextColor(if (newest) on else off)
        sortArrowDown.setTextColor(if (newest) off else on)
    }

    /** 右上角筛选图标：弹出筛选菜单，样式与主题/语言选项一致 */
    private fun showHistoryFilterPopup(anchor: View) {
        optionsPopup?.dismiss()
        val view = layoutInflater.inflate(R.layout.popup_history_filter, null, false)
        val opts = arrayOf(
            view.findViewById<TextView>(R.id.optFilterAll),
            view.findViewById<TextView>(R.id.optFilterSuccess),
            view.findViewById<TextView>(R.id.optFilterFailed)
        )
        opts[0].text = getString(R.string.history_filter_all)
        opts[1].text = getString(R.string.history_filter_success)
        opts[2].text = getString(R.string.history_filter_failed)

        val filter = prefs.getString("history_filter", "all") ?: "all"
        val filterSel = when (filter) {
            "success" -> 1
            "failed" -> 2
            else -> 0
        }
        styleOptions(opts, filterSel)

        for (i in opts.indices) {
            opts[i].setOnClickListener {
                prefs.edit().putString(
                    "history_filter",
                    arrayOf("all", "success", "failed")[i]
                ).apply()
                optionsPopup?.dismiss()
                refreshHistoryList()
            }
        }

        val d = resources.displayMetrics.density
        val w = (168 * d).toInt()
        val popup = PopupWindow(view, w, WindowManager.LayoutParams.WRAP_CONTENT, true)
        popup.setBackgroundDrawable(null)
        popup.isOutsideTouchable = true
        popup.elevation = 8f
        popup.showAsDropDown(anchor, anchor.width - w, (4 * d).toInt())
        optionsPopup = popup
    }

    private fun refreshHistoryList() {
        val newest = prefs.getBoolean("history_newest_first", true)
        val filter = prefs.getString("history_filter", "all") ?: "all"
        val files = logDir().listFiles { f ->
            val statusOk = when (filter) {
                "success" -> f.name.contains("成功")
                "failed" -> f.name.contains("失败")
                else -> true
            }
            f.isFile && f.name.endsWith(".txt") && !f.name.endsWith("-RUNNING.txt") && statusOk
        }?.let { list ->
            if (newest) list.sortedByDescending { it.lastModified() }
            else list.sortedBy { it.lastModified() }
        } ?: emptyList()
        historyEmpty.visibility = if (files.isEmpty()) View.VISIBLE else View.GONE
        historyList.removeAllViews()
        for (file in files) {
            val item = layoutInflater.inflate(R.layout.item_history_log, historyList, false)
            item.findViewById<TextView>(R.id.historyName).text = file.name
            // 点整行 = 查看
            item.setOnClickListener { viewHistoryFile(file) }
            // 三个点 = 悬浮菜单（查看 / 分享）
            item.findViewById<View>(R.id.historyMore).setOnClickListener { anchor ->
                showHistoryItemMenu(anchor, file)
            }
            historyList.addView(item)
        }
    }

    /** 胶囊最右三个点的悬浮菜单：查看 / 分享（样式与主页电源菜单一致） */
    private fun showHistoryItemMenu(anchor: View, file: File) {
        optionsPopup?.dismiss()
        val view = layoutInflater.inflate(R.layout.popup_history_item, null, false)
        val d = resources.displayMetrics.density
        val w = (150 * d).toInt()
        val popup = PopupWindow(view, w, WindowManager.LayoutParams.WRAP_CONTENT, true)
        popup.setBackgroundDrawable(null)
        popup.isOutsideTouchable = true
        popup.elevation = 8f
        view.findViewById<TextView>(R.id.optHistoryView).setOnClickListener {
            popup.dismiss()
            viewHistoryFile(file)
        }
        view.findViewById<TextView>(R.id.optHistoryShare).setOnClickListener {
            popup.dismiss()
            shareLogFile(file)
        }
        popup.showAsDropDown(anchor, -w + anchor.width, (4 * d).toInt())
        optionsPopup = popup
    }

    /** 查看历史日志：独立弹窗只读展示，不改当前日志窗口、不切换页面 */
    private fun viewHistoryFile(file: File) {
        val text = try { file.readText() } catch (_: Exception) { "" }
        val view = layoutInflater.inflate(R.layout.dialog_view_log, null, false)
        view.findViewById<TextView>(R.id.viewLogTitle).text = file.name
        view.findViewById<TextView>(R.id.viewLogText).text = text

        val dialog = Dialog(this)
        dialog.setContentView(view)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setDimAmount(0.65f)
        dialog.setCanceledOnTouchOutside(true)
        val dm = resources.displayMetrics
        dialog.window?.setLayout((dm.widthPixels * 0.92f).toInt(), (dm.heightPixels * 0.82f).toInt())
        view.findViewById<View>(R.id.btnViewLogClose).setOnClickListener { dialog.dismiss() }
        dialog.show()
        val logViewScroll = view.findViewById<ScrollView>(R.id.viewLogScroll)
        logViewScroll.post { logViewScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }

    /** 分享指定历史日志文件 */
    private fun shareLogFile(file: File) {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, getString(R.string.log_share_subject) + " " + file.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.history_share)))
        } catch (e: Exception) {
            toast(getString(R.string.log_share_fail))
        }
    }

    private fun openOrRequestShizuku() {
        val candidates = arrayOf("moe.shizuku.privileged.api", "moe.shizuku.manager")
        val installed = candidates.firstOrNull { pkg ->
            try { packageManager.getPackageInfo(pkg, 0); true } catch (e: Exception) { false }
        }
        if (installed == null) {
            appendLog("Shizuku not installed, opening site")
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse("https://shizuku.rikka.app/")))
            } catch (e: Exception) {
                appendLog("Cannot open browser")
            }
            return
        }
        if (!Shizuku.pingBinder()) {
            // 仅当服务确实没运行时才跳转 App 启动 Shizuku（否则弹框也无效）
            appendLog("Shizuku service not running, launching app")
            launchShizukuApp(installed)
            return
        }
        if (Shizuku.checkSelfPermission() != PackageManager.PERMISSION_GRANTED) {
            // 应用尚未获得 Shizuku 权限：直接弹原生授权框（含“始终允许”）
            appendLog("Requesting Shizuku permission…")
            try {
                Shizuku.requestPermission(reqShizuku)
            } catch (e: Throwable) {
                appendLog("Permission error: ${e.message}")
            }
            return
        }
        // Shizuku 权限已授予，但还要确认 su 可用；区分“临时 Root 未加载”和“Shell 被拒绝”。
        thread {
            val state = RootEngine.shellSuState()
            runOnUiThread {
                lspAuthReady = state == RootEngine.SuState.OK
                if (lspAuthReady) {
                    appendLog(getString(R.string.shizuku_ok))
                    applyLsposedButtonState()
                    refresh()
                } else {
                    appendLog("Shizuku granted, but su state=$state")
                    when (state) {
                        RootEngine.SuState.NO_ROOT -> showShizukuNoRootDialog()
                        else -> showShizukuReauthDialog()
                    }
                }
            }
        }
    }

    /** 重启/panic 后临时 Root 丢失，su 不存在：不要误导成“Shell 授权失效”，直接提示先 Root */
    private fun showShizukuNoRootDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_confirm, null, false)
        val dialog = Dialog(this)
        dialog.setContentView(view)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setDimAmount(0.7f)
        dialog.setCanceledOnTouchOutside(true)
        view.findViewById<TextView>(R.id.dialogConfirmTitle).text =
            getString(R.string.shizuku_no_root_title)
        setDialogText(view.findViewById(R.id.dialogConfirmMessage), getString(R.string.shizuku_no_root_message))
        view.findViewById<View>(R.id.btnConfirmCancel).visibility = View.GONE
        view.findViewById<Button>(R.id.btnConfirmOk).apply {
            text = getString(R.string.update_ok)
            setOnClickListener { dialog.dismiss() }
        }
        dialog.show()
    }

    /** KernelSU/SukiSU 拒绝了 Shell 的 su：直接引导打开管理器授权 Shell */
    private fun showShizukuReauthDialog() {
        val view = layoutInflater.inflate(R.layout.dialog_confirm, null, false)
        val dialog = Dialog(this)
        dialog.setContentView(view)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setDimAmount(0.7f)
        dialog.setCanceledOnTouchOutside(true)
        view.findViewById<TextView>(R.id.dialogConfirmTitle).text =
            getString(R.string.shizuku_reauth_title)
        setDialogText(view.findViewById(R.id.dialogConfirmMessage), getString(R.string.shizuku_reauth_message))
        view.findViewById<Button>(R.id.btnConfirmCancel).apply {
            text = getString(R.string.update_ok)
            setOnClickListener { dialog.dismiss() }
        }
        view.findViewById<Button>(R.id.btnConfirmOk).apply {
            text = getString(R.string.shizuku_reauth_action)
            setOnClickListener {
                dialog.dismiss()
                openRootManager()
            }
        }
        dialog.show()
    }

    private fun openRootManager() {
        val candidates = arrayOf(
            "com.sukisu.nova",
            "com.sukisu.ultra",
            "me.weishu.kernelsu",
            "me.weishu.kernelsu.nova"
        )
        for (pkg in candidates) {
            val intent = packageManager.getLaunchIntentForPackage(pkg)
            if (intent != null) {
                startActivity(intent)
                return
            }
        }
        // Android 11+ 包可见性可能仍拦截 PackageManager；已 Root 时直接走 root 通道拉起
        appendLog("Root manager not visible via PackageManager, trying root launch")
        thread {
            val ok = candidates.any { pkg ->
                runCatching { RootEngine.launchAppAsRoot(pkg) }.getOrElse { false }
            }
            if (!ok) {
                runOnUiThread {
                    appendLog("Root manager not found")
                    toast(getString(R.string.root_manager_not_found))
                }
            }
        }
    }

    private fun launchShizukuApp(pkg: String) {
        val intent = packageManager.getLaunchIntentForPackage(pkg)
        if (intent != null) startActivity(intent)
        else appendLog("Cannot launch Shizuku app")
    }

    /** 读取当前电量百分比；无法读取返回 -1 */
    private fun batteryLevel(): Int {
        val intent = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) ?: return -1
        val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, 100)
        return if (level >= 0 && scale > 0) level * 100 / scale else -1
    }

    private fun refresh() {
        thread {
            val apiReady = RootEngine.shizukuAvailable()
            // 只有 Shizuku 应用权限 + Shell 的 su 权限都可用，LSP 修复链路才真的就绪。
            val shellReady = apiReady && RootEngine.isRootedViaSu()
            val info = RootEngine.deviceInfo()
            // LSPosed 状态必须实时检测：软重启 boot_id 不变，但 LSP 可能已经掉线，
            // 不能用 lsp_done 缓存直接判定“已就绪”，否则修复按钮会永久禁用。
            if (shellReady) {
                val active = RootEngine.lsposedActive()
                lsposedActive = active
                if (active) {
                    markLspDone()
                } else {
                    prefs.edit().putBoolean("lsp_done", false).apply()
                }
            } else {
                // 无法探测时先清掉旧状态，避免软重启后误显示“LSPosed 已就绪”
                lsposedActive = false
            }
            shizukuReady = apiReady
            lspAuthReady = shellReady
            runOnUiThread {
                // 状态行只反映 Shizuku 本身授权态，不掺 su：一键 Root（临时 Root）
                // 只需要 Shizuku 的 shell 权限跑 pwn_stage，su 是 Root 成功后才有的，
                // 未 Root 时 su 不可用属正常，不该显示成「需要处理」迷惑用户。
                valShizuku.text = getString(
                    if (apiReady) R.string.shizuku_ok else R.string.shizuku_no
                )
                // 已授权即隐藏箭头并禁用整行点击；只有未授权时才允许点击去授权。
                chevronShizuku.visibility = if (apiReady) View.GONE else View.VISIBLE
                rowShizuku.isClickable = !apiReady
                rowShizuku.isFocusable = !apiReady
                applyRootButtonState()
                applyLsposedButtonState()
                valModel.text = info.model.ifEmpty { getString(R.string.dash) }
                valSystem.text = info.systemVersion.ifEmpty { getString(R.string.dash) }
                valKernel.text = info.kernel.ifEmpty { getString(R.string.dash) }
                // 内核行已显示完整内核串；兼容行只显示数字版本 + 括号里的执行链路，
                // 避免两行重复。如：5.15.194（143204 竞态链）、5.10.236（143204 竞态链）。
                val chainRes = when (info.kernelMode) {
                    RootEngine.KernelMode.TARGET_515194,
                    RootEngine.KernelMode.TARGET_515180,
                    RootEngine.KernelMode.KSU_510 -> R.string.chain_143204
                    else -> R.string.compat_bad
                }
                valCompat.text = "${info.kernelShort}（${getString(chainRes)}）"
                valUptime.text = formatUptime(currentUptimeSec())
            }
        }
    }

    /** 只切页面内容（供 onCreate 恢复用，无动画） */
    private fun showPagesOnly(index: Int) {
        pageStatus.visibility = if (index == 0) View.VISIBLE else View.GONE
        pageRun.visibility = if (index == 1) View.VISIBLE else View.GONE
        pageSettings.visibility = if (index == 2) View.VISIBLE else View.GONE
    }

    /** 切换页面 + 导航动画（药丸滑动 + 图标渐变 + 文字淡入 + 页面淡入） */
    private fun switchPage(index: Int) {
        if (index == currentPage && pageStatus.visibility == View.VISIBLE) return
        currentPage = index
        prefs.edit().putInt("page", index).apply()

        // 页面淡入
        val pages = arrayOf(pageStatus, pageRun, pageSettings)
        for (i in pages.indices) {
            if (i == index) {
                pages[i].visibility = View.VISIBLE
                pages[i].alpha = 0f
                pages[i].animate().alpha(1f).setDuration(220).start()
            } else {
                pages[i].visibility = View.GONE
            }
        }

        // 药丸 indicator 滑动到目标 tab
        moveIndicator(index, animate = true)

        applyNavState(index, animate = true)
        findViewById<ScrollView>(R.id.rootScroll).scrollTo(0, 0)
    }

    /** 导航图标着色 + 文字显隐（选中项显示文字，未选中仅图标） */
    private fun applyNavState(index: Int, animate: Boolean) {
        val icons = arrayOf(iconStatus, iconRun, iconSettings)
        val labels = arrayOf(labelStatus, labelRun, labelSettings)
        val activeColor = ContextCompat.getColor(this, R.color.nav_active_text)
        val inactiveColor = ContextCompat.getColor(this, R.color.nav_inactive)
        for (i in icons.indices) {
            val on = i == index
            val targetColor = if (on) activeColor else inactiveColor
            if (animate) animateColor(icons[i], targetColor)
            else { icons[i].setColorFilter(targetColor); icons[i].tag = targetColor }
            if (on) {
                labels[i].visibility = View.VISIBLE
                if (animate) {
                    labels[i].alpha = 0f
                    labels[i].animate().alpha(1f).setDuration(240).start()
                } else {
                    labels[i].alpha = 1f
                }
            } else {
                labels[i].visibility = View.GONE
            }
        }
    }

    /** indicator 平移到目标 tab：中英文统一宽度，选中时一样饱满 */
    private fun moveIndicator(index: Int, animate: Boolean) {
        val tabs = arrayOf(navStatus, navRun, navSettings)
        if (index !in tabs.indices) return
        navContainer.post {
            val tab = tabs[index]
            val d = resources.displayMetrics.density

            // 中英文统一药丸宽度 = tab 宽 - 左右各 7dp，保证选中时一样饱满；
            // 字号已缩到 12sp，英文 Settings 也能完整放进药丸。
            val targetW = tab.width - (14 * d).toInt()
            val targetX = tab.left + (tab.width - targetW) / 2f

            if (animate) {
                val wAnim = ValueAnimator.ofInt(navIndicator.width, targetW).apply {
                    addUpdateListener {
                        navIndicator.layoutParams.width = it.animatedValue as Int
                        navIndicator.requestLayout()
                    }
                }
                val xAnim = ObjectAnimator.ofFloat(navIndicator, "translationX", indicatorX, targetX).apply {
                    interpolator = DecelerateInterpolator(1.2f)
                }
                android.animation.AnimatorSet().apply {
                    duration = 320
                    playTogether(wAnim, xAnim)
                    start()
                }
            } else {
                navIndicator.layoutParams.width = targetW
                navIndicator.requestLayout()
                navIndicator.translationX = targetX
            }
            indicatorX = targetX
        }
    }

    /** 图标 tint 颜色渐变 */
    private fun animateColor(iv: ImageView, target: Int) {
        // 从当前渲染色推断：用 tag 记录，首次直接 setColorFilter
        val from = iv.tag as? Int ?: target
        if (from == target && iv.tag != null) return
        val anim = ValueAnimator.ofObject(ArgbEvaluator(), from, target)
        anim.duration = 240
        anim.addUpdateListener { iv.setColorFilter(it.animatedValue as Int) }
        anim.start()
        iv.tag = target
    }

    /** 外观选项：锚定在设置行下方的浮层，覆盖在页面上，不影响下方行位置 */
    private fun showOptionsPopup(anchor: View, theme: Boolean) {
        optionsPopup?.dismiss()
        val view = layoutInflater.inflate(R.layout.popup_options, null, false)
        val labels = if (theme) {
            arrayOf(getString(R.string.theme_follow), getString(R.string.theme_light), getString(R.string.theme_dark))
        } else {
            arrayOf(getString(R.string.lang_follow), getString(R.string.lang_zh), getString(R.string.lang_en))
        }
        val mode = AppCompatDelegate.getDefaultNightMode()
        val tag = AppCompatDelegate.getApplicationLocales().get(0)?.language ?: ""
        val selected = if (theme) {
            when (mode) {
                AppCompatDelegate.MODE_NIGHT_NO -> 1
                AppCompatDelegate.MODE_NIGHT_YES -> 2
                else -> 0
            }
        } else {
            when {
                tag.isEmpty() -> 0
                tag.startsWith("zh") -> 1
                else -> 2
            }
        }
        val opts = arrayOf(
            view.findViewById<TextView>(R.id.opt0),
            view.findViewById<TextView>(R.id.opt1),
            view.findViewById<TextView>(R.id.opt2)
        )
        for (i in opts.indices) {
            opts[i].text = labels[i]
            opts[i].setOnClickListener {
                if (theme) {
                    val values = intArrayOf(
                        AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM,
                        AppCompatDelegate.MODE_NIGHT_NO,
                        AppCompatDelegate.MODE_NIGHT_YES
                    )
                    chooseTheme(values[i])
                } else {
                    chooseLang(arrayOf("", "zh-CN", "en")[i])
                }
            }
        }
        styleOptions(opts, selected)

        val d = resources.displayMetrics.density
        val w = (168 * d).toInt()
        val popup = PopupWindow(view, w, WindowManager.LayoutParams.WRAP_CONTENT, true)
        popup.setBackgroundDrawable(null)
        popup.isOutsideTouchable = true
        popup.elevation = 8f
        popup.setOnDismissListener {
            chevronTheme.animate().rotation(0f).setDuration(160).start()
            chevronLanguage.animate().rotation(0f).setDuration(160).start()
        }
        popup.showAsDropDown(anchor, anchor.width - w - (6 * d).toInt(), (4 * d).toInt())
        optionsPopup = popup
        if (theme) chevronTheme.animate().rotation(90f).setDuration(160).start()
        else chevronLanguage.animate().rotation(90f).setDuration(160).start()
    }

    private fun chooseTheme(mode: Int) {
        AppCompatDelegate.setDefaultNightMode(mode)
        optionsPopup?.dismiss()
        updateSettingRows()
        // Activity 声明了 uiMode configChanges，系统不会自动重建，需手动刷新深浅色资源
        recreate()
    }

    private fun chooseLang(tag: String) {
        setLang(tag)
        optionsPopup?.dismiss()
        updateSettingRows()
    }

    private fun setLang(tag: String) {
        val locales = if (tag.isEmpty()) LocaleListCompat.getEmptyLocaleList()
                      else LocaleListCompat.forLanguageTags(tag)
        AppCompatDelegate.setApplicationLocales(locales)
    }

    /** 弹窗正文首行缩进两个字符 */
    private fun setDialogText(tv: TextView, text: String) {
        val indent = (12 * resources.displayMetrics.density).toInt()
        val sb = SpannableStringBuilder(text)
        sb.setSpan(
            LeadingMarginSpan.Standard(indent * 2, 0),
            0, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
        tv.text = sb
    }

    /** 说明弹窗：使用与页面一致的卡片/胶囊样式，避免系统弹窗割裂 */
    private fun showInfoDialog(title: String, content: String) {
        val view = layoutInflater.inflate(R.layout.dialog_info, null, false)
        val dialog = Dialog(this)
        dialog.setContentView(view)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setDimAmount(0.65f)
        dialog.setCanceledOnTouchOutside(true)
        view.findViewById<TextView>(R.id.dialogTitle).text = title
        setDialogText(view.findViewById(R.id.dialogMessage), content)
        view.findViewById<Button>(R.id.dialogOk).setOnClickListener { dialog.dismiss() }
        // 内容较长时限制卡片高度，避免弹窗顶到屏幕边缘
        val scroll = view.findViewById<ScrollView>(R.id.dialogScroll)
        scroll.post {
            val maxH = (360f * resources.displayMetrics.density).toInt()
            if (scroll.height > maxH) {
                scroll.layoutParams.height = maxH
                scroll.requestLayout()
            }
        }
        dialog.show()
    }

    private fun markLspDone() {
        lsposedActive = true
        prefs.edit()
            .putBoolean("lsp_done", true)
            .putString("lsp_done_boot", RootEngine.bootId())
            .apply()
    }

    /** 进入页面时检测实际 root 状态，软重启后据此恢复完成态 */
    private fun checkRootState() {
        thread {
            val bootId = RootEngine.bootId()
            val flagged = prefs.getBoolean("root_done", false)
            val storedBoot = prefs.getString("root_done_boot", null)
            // boot_id 一致才说明仍是同一次开机；完整重启后必然为 false
            val sameBoot = bootId != null && flagged && bootId == storedBoot

            // sameBoot 只覆盖软重启瞬间 root shell 尚未恢复的窗口；
            // 完整重启后 boot_id 变化，实际检测失败就回到未 Root，不再假报已 Root。
            val rooted = sameBoot || RootEngine.isRooted()
            rootDone = rooted
            if (rooted) {
                // 【2026-12-20】成功后清掉本开机周期的失败锁，避免残留标记
                prefs.edit().putBoolean("flow_failed", false).apply()
                markRootDone()
                runOnUiThread {
                    if (!busy) showRootedState()
                }
                // 电源菜单软重启后：App 重启时消费标记，自动恢复网络栈。
                // 此时 framework / wpa_supplicant 可能仍在重建，延时重试保证命令生效。
                if (RootEngine.consumeNetResetFlag()) {
                    restoreNetworkAfterSoftReboot()
                }
            } else {
                // 【2026-12-20】失败锁按 boot_id 持久化：同一次开机内 root 失败过就锁死，
                // 退出应用重开也绕不过去（旧版 flowFailed 只是内存变量，重开即解锁）。
                // 只有完整重启（boot_id 变化）才解锁，符合「必须重启才能下一次 root」。
                val failedBoot = prefs.getString("flow_failed_boot", null)
                flowFailed = bootId != null && prefs.getBoolean("flow_failed", false) &&
                        bootId == failedBoot
                prefs.edit().putBoolean("root_done", false).putBoolean("lsp_done", false).apply()
                lsposedActive = false
                runOnUiThread { applyRootButtonState(); applyLsposedButtonState() }
            }
        }
    }

    /**
     * 软重启后自动恢复网络栈。
     * 【坑】软重启后 framework 反复重建，App 进程被反复拉起又杀死——实测标记被消费
     * 9 次，但跑在 App 线程里的 Thread.sleep(6000) 一次都没走完（0 条 svc 命令）。
     * 所以改为把带内部延时的恢复脚本交给 root 后台进程（setsid），不依赖 App 存活。
     * VPN 隧道由第三方 app 持有，软重启会杀掉其进程，无法代为重连，仅提示用户。
     */
    private fun restoreNetworkAfterSoftReboot() {
        thread {
            val scheduled = RootEngine.scheduleNetworkRestore()
            runOnUiThread {
                if (scheduled) {
                    toast(getString(R.string.net_restored_after_soft_reboot), Toast.LENGTH_LONG)
                }
                // VPN 需手动重连，与网络恢复结果无关，统一提示
                toast(getString(R.string.vpn_reconnect_hint), Toast.LENGTH_LONG)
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

    private fun showRootedState() {
        flowFailed = false
        failReason = null
        tipHandler.removeCallbacks(tipRunnable)
        setPhase(6)
        completeProgress()
        tvPhaseInline.text = getString(R.string.phase_rooted)
        tvTips.text = getString(R.string.tip_rooted)
        applyRootButtonState()
    }

    /**
     * 修复 WiFi 因权限失败时，引导用户去赋予 Root/Shell 权限。
     * 区分「临时 Root 未加载」与「Shell 被拒绝」，复用已有的授权引导弹窗。
     */
    private fun guideRootAuthForWifi() {
        thread {
            // 【坑】先判 Shizuku 授权：Shizuku 掉授权后 su 探测必然失败，
            // 旧逻辑直接落到 showShizukuReauthDialog()，误导成「Shell 没有 Root 授权」。
            // 实机 Shell 的 Root 授权仍在，只是 HAN Root 的 Shizuku 授权没了。
            if (!RootEngine.shizukuAvailable()) {
                runOnUiThread { showShizukuAuthDialogForWifi() }
                return@thread
            }
            val state = RootEngine.shellSuState()
            runOnUiThread {
                when (state) {
                    RootEngine.SuState.OK -> toast(getString(R.string.wifi_repair_retry))
                    RootEngine.SuState.NO_ROOT -> showShizukuNoRootDialog()
                    else -> showShizukuReauthDialog()
                }
            }
        }
    }

    /** WiFi 修复专用：Shizuku 授权丢失时提示重新授权 App，而不是去管理器重复授权 Shell */
    private fun showShizukuAuthDialogForWifi() {
        val view = layoutInflater.inflate(R.layout.dialog_confirm, null, false)
        val dialog = Dialog(this)
        dialog.setContentView(view)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setDimAmount(0.7f)
        dialog.setCanceledOnTouchOutside(true)
        view.findViewById<TextView>(R.id.dialogConfirmTitle).text =
            getString(R.string.shizuku_dialog_title)
        setDialogText(view.findViewById(R.id.dialogConfirmMessage), getString(R.string.wifi_need_shizuku_message))
        view.findViewById<View>(R.id.btnConfirmCancel).visibility = View.GONE
        view.findViewById<Button>(R.id.btnConfirmOk).apply {
            text = getString(R.string.shizuku_open)
            setOnClickListener {
                dialog.dismiss()
                openOrRequestShizuku()
            }
        }
        dialog.show()
    }

    /** 二次确认弹窗 */
    private fun showConfirmDialog(title: String, message: String, onConfirm: () -> Unit) {
        val view = layoutInflater.inflate(R.layout.dialog_confirm, null, false)
        val dialog = Dialog(this)
        dialog.setContentView(view)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setDimAmount(0.7f)
        dialog.setCanceledOnTouchOutside(true)
        view.findViewById<TextView>(R.id.dialogConfirmTitle).text = title
        setDialogText(view.findViewById(R.id.dialogConfirmMessage), message)
        view.findViewById<Button>(R.id.btnConfirmCancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<Button>(R.id.btnConfirmOk).setOnClickListener {
            dialog.dismiss()
            onConfirm()
        }
        dialog.show()
    }

    /** 内核兼容下拉：列出所有兼容内核，只允许选择当前内核 */
    private fun showCompatMenu(anchor: View) {
        optionsPopup?.dismiss()
        val view = layoutInflater.inflate(R.layout.popup_compat, null, false)
        val d = resources.displayMetrics.density
        val popup = PopupWindow(view, (180 * d).toInt(), WindowManager.LayoutParams.WRAP_CONTENT, true)
        popup.setBackgroundDrawable(null)
        popup.isOutsideTouchable = true
        popup.elevation = 8f

        val current = RootEngine.deviceInfo().kernelMode
        val items = listOf(
            Triple(view.findViewById<TextView>(R.id.optCompat194), RootEngine.KernelMode.TARGET_515194, R.string.compat_ok),
            Triple(view.findViewById<TextView>(R.id.optCompat180), RootEngine.KernelMode.TARGET_515180, R.string.compat_ok_515180),
            Triple(view.findViewById<TextView>(R.id.optCompat510), RootEngine.KernelMode.KSU_510, R.string.compat_ok_510)
        )
        items.forEach { (tv, mode, labelRes) ->
            // 当前内核可点（主色）；其他内核灰色且不可点，点击不响应。
            val isCurrent = mode == current
            tv.text = getString(labelRes)
            tv.setTextColor(ContextCompat.getColor(this, if (isCurrent) R.color.text_primary else R.color.text_hint))
            tv.isEnabled = isCurrent
            tv.isClickable = isCurrent
            tv.isFocusable = isCurrent
            if (isCurrent) {
                tv.setOnClickListener {
                    popup.dismiss()
                    toast(getString(labelRes))
                }
            } else {
                tv.setOnClickListener(null)
            }
        }
        optionsPopup = popup
        popup.showAsDropDown(anchor, anchor.width - popup.width, (4 * d).toInt())
    }

    /** 右上角电源菜单：关机 / 重启 / 软重启 */
    private fun showPowerPopup(anchor: View) {
        if (busy) {
            toast(getString(R.string.power_busy))
            return
        }
        optionsPopup?.dismiss()
        val view = layoutInflater.inflate(R.layout.popup_power, null, false)
        val d = resources.displayMetrics.density
        val w = (150 * d).toInt()
        val popup = PopupWindow(view, w, WindowManager.LayoutParams.WRAP_CONTENT, true)
        popup.setBackgroundDrawable(null)
        popup.isOutsideTouchable = true
        popup.elevation = 8f
        view.findViewById<TextView>(R.id.optPowerOff).setOnClickListener {
            popup.dismiss()
            showConfirmDialog(
                getString(R.string.power_off_confirm_title),
                getString(R.string.power_off_confirm_message)
            ) { performPower(getString(R.string.powering_off)) { RootEngine.powerOff() } }
        }
        view.findViewById<TextView>(R.id.optRestart).setOnClickListener {
            popup.dismiss()
            showConfirmDialog(
                getString(R.string.restart_confirm_title),
                getString(R.string.restart_confirm_message)
            ) { performPower(getString(R.string.restarting)) { RootEngine.restart() } }
        }
        view.findViewById<TextView>(R.id.optSoftRestart).setOnClickListener {
            popup.dismiss()
            showConfirmDialog(
                getString(R.string.soft_restart_confirm_title),
                getString(R.string.soft_restart_confirm_message)
            ) { performPower(getString(R.string.soft_restarting)) { RootEngine.softReboot() } }
        }
        popup.showAsDropDown(anchor, -(20 * d).toInt(), (4 * d).toInt())
        optionsPopup = popup
    }

    /** 执行电源操作：必须在后台线程运行，并把失败结果回主线程提示，避免"点了没反应" */
    private fun performPower(message: String, action: () -> Result<Unit>) {
        if (busy) {
            toast(getString(R.string.power_busy))
            return
        }
        appendLog("电源操作：$message")
        toast(message)
        thread {
            val result = runCatching { action() }.getOrElse { Result.failure(it) }
            val error = result.exceptionOrNull()
            if (error != null) {
                runOnUiThread {
                    val detail = error.message?.takeIf { it.isNotBlank() }
                        ?: getString(R.string.power_action_failed)
                    appendLog("电源操作失败: $detail")
                    toast(detail, Toast.LENGTH_LONG)
                }
            }
        }
    }

    /** 风险提示弹窗：3 秒倒计时后才允许手动确认 */
    private fun showRiskDialog(onConfirm: () -> Unit) {
        val view = layoutInflater.inflate(R.layout.dialog_risk, null, false)
        val dialog = Dialog(this)
        dialog.setContentView(view)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setDimAmount(0.7f)
        dialog.setCanceledOnTouchOutside(false)
        setDialogText(view.findViewById(R.id.dialogRiskMessage), getString(R.string.risk_message))

        val btnConfirm = view.findViewById<Button>(R.id.btnRiskConfirm)
        btnConfirm.isEnabled = false
        btnConfirm.setBackgroundResource(R.drawable.bg_btn_disabled)
        btnConfirm.setTextColor(ContextCompat.getColor(this, R.color.btn_disabled_text))

        var left = 3
        btnConfirm.text = getString(R.string.risk_countdown, left)

        val handler = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                if (!dialog.isShowing) return
                if (left > 0) {
                    btnConfirm.text = getString(R.string.risk_countdown, left)
                    left--
                    handler.postDelayed(this, 1000)
                } else {
                    btnConfirm.isEnabled = true
                    btnConfirm.text = getString(R.string.risk_confirm)
                    btnConfirm.setBackgroundResource(R.drawable.bg_btn_primary)
                    btnConfirm.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.primary_text))
                }
            }
        }

        view.findViewById<Button>(R.id.btnRiskCancel).setOnClickListener { dialog.dismiss() }
        btnConfirm.setOnClickListener {
            dialog.dismiss()
            onConfirm()
        }
        dialog.show()
        handler.post(tick)
    }

    private fun openGithub() {
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(getString(R.string.github_url))))
        } catch (e: Exception) {
            toast(getString(R.string.browser_not_found))
        }
    }

    private fun appVersionName(): String = try {
        packageManager.getPackageInfo(packageName, 0).versionName ?: ""
    } catch (e: Exception) {
        ""
    }

    /** dev 构建：应用名带 dev 后缀。同数字版本的正式 tag 对 dev 版也算更新。 */
    private fun isDevBuild(): Boolean = try {
        packageManager.getApplicationLabel(applicationInfo).toString().contains("dev", ignoreCase = true)
    } catch (e: Exception) {
        false
    }

    /**
     * 检查更新。silent=true 用于启动时自动检查：仅在发现新版本时弹卡片，
     * 无更新或失败均静默，避免每次启动打扰。
     */
    private fun checkForUpdate(silent: Boolean = false) {
        if (!silent) toast(getString(R.string.update_checking))
        appendLog("检查更新开始（silent=$silent，当前 v${appVersionName()}）")
        thread {
            val result = UpdateChecker.fetchLatest()
            runOnUiThread {
                result.onSuccess { info ->
                    val current = appVersionName()
                    if (info == null) {
                        appendLog("检查更新：无已发布版本")
                    } else {
                        val devBuild = isDevBuild()
                        val hasUpdate = UpdateChecker.isUpdateAvailable(info.tag, current, devBuild)
                        val sameVersionRelease =
                            devBuild && !UpdateChecker.isNewer(info.tag, current) &&
                                UpdateChecker.sameNumericVersion(info.tag, current)
                        appendLog(
                            "检查更新：最新=${info.tag} 当前=v$current 有新版本=$hasUpdate" +
                                if (sameVersionRelease) "（dev→同数字版本正式版）" else ""
                        )
                        if (hasUpdate) {
                            // 自动检查时同一 tag 只提示一次；手动点击检查更新始终弹卡片
                            val seenTag = prefs.getString("dev_release_update_seen", "").orEmpty()
                            if (silent && seenTag == info.tag) {
                                appendLog("检查更新：${info.tag} 已提示过，静默跳过")
                            } else {
                                prefs.edit().putString("dev_release_update_seen", info.tag).apply()
                                showUpdateDialog(info, current)
                            }
                        } else if (!silent) {
                            // info 为 null 表示尚未发布更新，同样视为已是最新版本
                            showLatestDialog(current)
                        }
                    }
                    if (!silent && info == null) showLatestDialog(current)
                }.onFailure { e ->
                    appendLog("检查更新失败：${e.message}")
                    if (!silent) {
                        toast(
                            getString(R.string.update_check_failed, e.message ?: ""),
                            Toast.LENGTH_LONG
                        )
                    }
                }
            }
        }
    }

    private fun showUpdateDialog(info: UpdateChecker.ReleaseInfo, current: String) {
        val view = layoutInflater.inflate(R.layout.dialog_update, null, false)
        val dialog = Dialog(this)
        dialog.setContentView(view)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setDimAmount(0.7f)
        dialog.setCanceledOnTouchOutside(true)
        view.findViewById<TextView>(R.id.dialogUpdateTitle).text =
            getString(R.string.update_found_title, info.tag)
        // Release Notes 可能很长：只展示前 10 行 / 600 字符，完整内容引导到发布页
        val rawNotes = info.body.ifEmpty { info.name }
        val tenLines = rawNotes.lineSequence().take(10).joinToString("\n")
        val trimmed = if (tenLines.length > 600) tenLines.take(600) + "…" else tenLines
        val notes = if (trimmed.length < rawNotes.length) {
            trimmed + "\n" + getString(R.string.update_notes_omitted)
        } else {
            trimmed
        }
        view.findViewById<TextView>(R.id.dialogUpdateMessage).text =
            getString(R.string.update_found_message, current, notes)
        view.findViewById<Button>(R.id.btnUpdateCancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<Button>(R.id.btnUpdateOpen).setOnClickListener {
            dialog.dismiss()
            val url = info.htmlUrl.ifEmpty { info.apkUrl }
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (e: Exception) {
                toast(getString(R.string.browser_not_found))
            }
        }
        dialog.show()
    }

    private fun showLatestDialog(current: String) {
        val view = layoutInflater.inflate(R.layout.dialog_update, null, false)
        val dialog = Dialog(this)
        dialog.setContentView(view)
        dialog.window?.setBackgroundDrawableResource(android.R.color.transparent)
        dialog.window?.setDimAmount(0.7f)
        dialog.setCanceledOnTouchOutside(true)
        view.findViewById<TextView>(R.id.dialogUpdateTitle).text =
            getString(R.string.update_latest_title)
        view.findViewById<TextView>(R.id.dialogUpdateMessage).text =
            getString(R.string.update_latest_message, current)
        view.findViewById<View>(R.id.btnUpdateCancel).visibility = View.GONE
        view.findViewById<Button>(R.id.btnUpdateOpen).apply {
            text = getString(R.string.update_ok)
            setOnClickListener { dialog.dismiss() }
        }
        dialog.show()
    }

    /** 设置行右侧当前值 + 内嵌选项选中态 */
    private fun updateSettingRows() {
        val mode = AppCompatDelegate.getDefaultNightMode()
        val themeIdx = when (mode) {
            AppCompatDelegate.MODE_NIGHT_NO -> 1
            AppCompatDelegate.MODE_NIGHT_YES -> 2
            else -> 0
        }
        val themeLabel = when (themeIdx) {
            1 -> getString(R.string.theme_light)
            2 -> getString(R.string.theme_dark)
            else -> getString(R.string.theme_follow)
        }
        rowThemeValue.text = getString(R.string.row_theme_value_current, themeLabel)

        val tag = AppCompatDelegate.getApplicationLocales().get(0)?.language ?: ""
        val langIdx = when {
            tag.isEmpty() -> 0
            tag.startsWith("zh") -> 1
            else -> 2
        }
        val langLabel = when (langIdx) {
            1 -> getString(R.string.lang_zh)
            2 -> getString(R.string.lang_en)
            else -> getString(R.string.lang_follow)
        }
        rowLanguageValue.text = getString(R.string.row_theme_value_current, langLabel)

        val fastMode = prefs.getBoolean("race_fast_mode", true)
        rowRaceModeValue.text = getString(if (fastMode) R.string.race_mode_fast else R.string.race_mode_full)
    }

    private fun styleOptions(opts: Array<TextView>, selected: Int, selected2: Int = -1) {
        val active = ContextCompat.getColor(this, R.color.nav_active_text)
        val inactive = ContextCompat.getColor(this, R.color.text_primary)
        for (i in opts.indices) {
            val on = i == selected || i == selected2
            opts[i].setBackgroundResource(if (on) R.drawable.bg_nav_active else 0)
            opts[i].setTextColor(if (on) active else inactive)
            opts[i].typeface = if (on) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
        }
    }

    /** 进度条只前进不后退；平滑补间但不做流光/缩放动画 */
    private fun animateProgress(target: Int) {
        val to = target.coerceIn(0, 100)
        if (to == 0) {
            progressAnimator?.cancel()
            progressHome.progress = 0
            currentPct = 0
            return
        }
        if (to <= progressHome.progress) {
            currentPct = progressHome.progress
            return
        }
        progressAnimator?.cancel()
        progressAnimator = ValueAnimator.ofInt(progressHome.progress, to).apply {
            duration = 260
            interpolator = DecelerateInterpolator(1.2f)
            addUpdateListener { progressHome.progress = it.animatedValue as Int }
            start()
        }
        currentPct = to
    }

    /** 主页进度卡片：进度 n/7 + 当前阶段 + Tips */
    private fun setPhase(index: Int) {
        runOnUiThread {
            val step = if (index < 0) 0 else index + 1
            tvPercent.text = getString(R.string.progress_format, step, phases.size)
            tvPercent.setTextColor(ContextCompat.getColor(this@MainActivity, R.color.primary))
            progressHome.progressDrawable =
                ContextCompat.getDrawable(this@MainActivity, R.drawable.progress_bar_rounded)
            tvPhaseInline.text = if (index < 0) getString(R.string.phase_idle_short) else phases[index]
            // 阶段开始时停在本阶段起点，剩余进度交给真实事件推进
            animateProgress(if (index < 0) 0 else index * 100 / phases.size)
        }
    }

    /** Root 完成后补满进度 */
    private fun completeProgress() {
        runOnUiThread {
            tvPercent.text = getString(R.string.progress_format, phases.size, phases.size)
            animateProgress(100)
        }
    }

    /** 第三步：按 payload 实际尝试轮数推进显示，严格单调，避免来回跳 */
    private fun updateRaceProgress(line: String) {
        // 新阶段开始：重置轮数基准，但进度条不回退
        if (line.contains("快速模式") || line.contains("全量扫描") || line.contains("启动 pwn_stage")) {
            lastRaceRound = -1
            return
        }
        val round = Regex("STEP attempt=(\\d+)").find(line)
            ?.groupValues?.get(1)?.toIntOrNull() ?: return
        if (round == lastRaceRound) return
        lastRaceRound = round
        raceTicks++
        runOnUiThread {
            tvPhaseInline.text = getString(R.string.phase_race_round, round)
            val span = 100 / phases.size
            val within = (raceTicks.coerceAtMost(24) * span / 24).coerceAtMost(span)
            animateProgress(2 * span + within)
        }
    }

    /** App 退到后台时暂停 Tips 轮播 */
    private fun pauseAnimations() {
        tipHandler.removeCallbacks(tipRunnable)
    }

    /** 回到前台/流程结束时恢复 Tips 轮播 */
    private fun resumeAnimations() {
        tipHandler.removeCallbacks(tipRunnable)
        if (!flowFailed && !rootDone) tipHandler.postDelayed(tipRunnable, 5000)
        startUptimeTicker()
    }

    /** 进入 App 时只取一次开机时长，之后用本地计时器递增 */
    private fun initUptimeBase() {
        uptimeBaseSec = RootEngine.deviceInfo().uptimeSec
        uptimeBaseElapsed = SystemClock.elapsedRealtime()
    }

    private fun currentUptimeSec(): Long =
        uptimeBaseSec + (SystemClock.elapsedRealtime() - uptimeBaseElapsed) / 1000L

    private fun startUptimeTicker() {
        tipHandler.removeCallbacks(uptimeRunnable)
        tipHandler.post(uptimeRunnable)
    }

    private fun updateUptimeOnly() {
        valUptime.text = formatUptime(currentUptimeSec())
    }

    private fun formatUptime(sec: Long): String = when {
        sec >= 3600 -> getString(R.string.uptime_hm, sec / 3600, (sec % 3600) / 60, sec % 60)
        sec >= 60 -> getString(R.string.uptime_m, sec / 60, sec % 60)
        else -> getString(R.string.uptime_lt1, sec)
    }

    /** LSPosed 按钮状态：就绪 > 未 Root / 未授权 > 可修复 */
    private fun applyLsposedButtonState() {
        // 修复 LSPosed 的前提是「已有临时 Root」（Shizuku 授权 + su 都依赖它）。
        // 未授权或未 Root 时统一提示「请先获取临时 Root」，不与主按钮的 Shizuku 文案重复。
        when {
            lsposedActive -> {
                btnFixLsposed.apply {
                    isEnabled = false
                    text = getString(R.string.lsposed_ready)
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.btn_disabled_text))
                    background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_btn_disabled)
                }
            }
            !rootDone || !shizukuReady || !lspAuthReady -> {
                // 未 Root / Shizuku 未授权 / su 不可用：统一走「请先获取临时 Root」禁用态，
                // 不再单独提示 Shizuku，避免和主按钮文案重复。
                btnFixLsposed.apply {
                    isEnabled = false
                    text = getString(R.string.lsposed_need_root)
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.btn_disabled_text))
                    background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_btn_disabled)
                }
            }
            else -> {
                // 与主 Root 按钮正常态完全一致：蓝色实心 + primary_text
                btnFixLsposed.apply {
                    isEnabled = true
                    text = getString(R.string.btn_fix_lsposed)
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.primary_text))
                    background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_btn_primary)
                }
            }
        }
    }

    /** 根据 busy / 失败态 / Shizuku 授权状态统一设置主按钮 */
    private fun applyRootButtonState() {
        if (rootDone) {
            btnStart.apply {
                isEnabled = false
                text = getString(R.string.btn_rooted)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.btn_disabled_text))
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_btn_disabled)
            }
            return
        }
        if (busy) {
            btnStart.apply {
                isEnabled = false
                text = getString(R.string.btn_running)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.btn_disabled_text))
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_btn_disabled)
            }
            return
        }
        if (flowFailed) {
            setButtonFailed()
            return
        }
        if (!shizukuReady) {
            btnStart.apply {
                isEnabled = false
                text = getString(R.string.btn_shizuku_required)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.btn_disabled_text))
                background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_btn_disabled)
            }
            return
        }
        setButtonNormal()
    }

    /** 把主按钮恢复为可点击的正常态 */
    private fun setButtonNormal() {
        btnStart.apply {
            isEnabled = true
            text = getString(R.string.btn_root)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.primary_text))
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_btn_primary)
        }
    }

    /** 执行失败后：按钮置灰、不可再点，提示重启后再试 */
    private fun setButtonFailed() {
        btnStart.apply {
            isEnabled = false
            text = getString(R.string.btn_retry_reboot)
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.btn_disabled_text))
            background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_btn_disabled)
        }
    }

    /** 执行失败后：进度卡片明确显示失败状态 */
    private fun setFlowFailed() {
        tvPercent.text = getString(R.string.progress_failed)
        tvPercent.setTextColor(ContextCompat.getColor(this, R.color.fail))
        progressHome.progressDrawable =
            ContextCompat.getDrawable(this, R.drawable.progress_bar_failed)
        tvPhaseInline.text = getString(R.string.phase_failed)
        tvTips.text = failReason ?: getString(R.string.tip_failed)
    }

    /**
     * 风险确认通过后的前置检查。
     * 最外层包 native 完整性闸门：签名证书 SHA-256 / classes.dex SHA+CRC 由 .so 校验，
     * 不通过则静默 return（不弹提示、不写日志），攻击者改 smali 分支无效。
     */
    private fun checkAndStartFlow() {
        val passed = runCatching {
            var ok = false
            NativeGate.runGuarded(applicationInfo.sourceDir) { ok = true }
            ok
        }.getOrDefault(false)
        if (!passed) return

        // 电量门槛：大于 20% 才允许执行
        val battery = batteryLevel()
        if (battery in 0..20) {
            val msg = getString(R.string.low_battery, battery)
            appendLog("BLOCKED $msg")
            toast(msg, Toast.LENGTH_LONG)
            return
        }
        if (battery < 0) appendLog("Battery level unknown, continue anyway")

        // 内核强绑定：非目标构建直接拦截，避免错误偏移导致内核崩溃
        val info = RootEngine.deviceInfo()
        if (!info.supportedKernel) {
            appendLog("BLOCKED kernel mismatch: ${info.kernel}")
            toast(getString(R.string.kernel_blocked), Toast.LENGTH_LONG)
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
        val info = RootEngine.deviceInfo()
        if (!info.supportedKernel) {
            appendLog("BLOCKED kernel mismatch, offsets would be invalid")
            return
        }
        busy = true
        acquireWakeLock()
        flowFailed = false
        // 真正开始新一轮执行，清掉上一次的失败锁（正常路径下按钮已锁死无法进入此处；
        // 保留清理是为了让「成功→再执行」等合法重入不残留旧标记）
        prefs.edit().putBoolean("flow_failed", false).apply()
        failReason = null
        rootDone = false
        raceTicks = 0
        lastRaceRound = -1
        // 执行期间保留 Tips 轮播，进度条只随真实阶段/轮数变化
        runOnUiThread {
            applyRootButtonState()
            tipHandler.removeCallbacks(tipRunnable)
            tipHandler.postDelayed(tipRunnable, 1500)
        }
        newLogFile(info.model)
        synchronized(logLock) { logBuf.clear() }
        runOnUiThread { tvLog.text = "" }
        appendLog("START")
        appendLog("Model: ${info.model} | Board: ${android.os.Build.BOARD}")
        appendLog("System: ${info.systemVersion} (SDK ${android.os.Build.VERSION.SDK_INT})")
        appendLog("Kernel: ${info.kernel}")
        appendLog("Uptime: ${info.uptimeSec}s | Battery: ${batteryLevel()}%")

        var step = 0
        thread {
            try {
                // 启动自检：打印完整设备信息 + 门1(网络栈/端口)诊断，便于失败后直接分析。
                // 放在最前面，任何后续步骤失败都能拿到这份基线。
                appendLog("=== BOOT DIAGNOSTICS ===")
                RootEngine.dumpBootDiagnostics().lineSequence().forEach { appendLog(it) }
                appendLog("=== END DIAGNOSTICS ===")

                step = 1
                setPhase(0)
                appendLog("[1/7] 释放内置文件")
                RootEngine.releaseAssets(this@MainActivity).getOrThrow()
                appendLog("[1/7] OK")

                step = 2
                setPhase(1)
                appendLog("[2/7] 等待开机稳定（uptime>=180s，idle>=550 连续 3 次）")
                RootEngine.waitForIdle { appendLog(it) }
                appendLog("[2/7] OK")

                // 竞态提权（5.15.194 / 5.15.180 / 5.10 全走 143204 链）；6.1 测试链已移除。
                step = 3
                setPhase(2)
                // 5.10 有两个 GKI 构建，各自 143204 参数不同；pwnAsset 按完整构建串选 payload，
                // 日志标签直接用实际选中的名字，便于反馈时定位是哪个 5.10 构建。
                val pwnLabel = if (info.kernelMode == RootEngine.KernelMode.KSU_510)
                    "${info.pwnAsset}（143204）" else "pwn_stage"
                appendLog("[3/7] 竞态提权 $pwnLabel")
                // 快速模式先轮转已验证成功组合的全部时序；未命中再退回全量扫描。
                val raceMode = if (prefs.getBoolean("race_fast_mode", true))
                    RootEngine.RaceMode.FAST else RootEngine.RaceMode.FULL_SCAN
                RootEngine.runExploit({ line ->
                    appendLog(line)
                    updateRaceProgress(line)
                }, mode = raceMode).getOrThrow()
                appendLog("[3/7] OK PWN_SUCCESS")

                step = 4
                setPhase(3)
                appendLog("[4/7] 导出本次开机 kallsyms")
                val symbols = RootEngine.dumpKallsyms().getOrThrow().trim()
                appendLog("[4/7] OK ${firstNonBlank(symbols)}")

                step = 5
                setPhase(4)
                appendLog("[5/7] 修补 ko 符号与 vermagic")
                val patched = RootEngine.patchKo().getOrThrow().trim()
                appendLog("[5/7] OK ${firstNonBlank(patched)}")

                step = 6
                setPhase(5)
                appendLog("[6/7] 加载 KernelSU 模块")
                val loaded = RootEngine.loadKo().getOrThrow().trim()
                appendLog("[6/7] OK ${firstNonBlank(loaded)}")

                step = 7
                setPhase(6)
                markRootDone()
                appendLog("[7/7] 完成，请到 SukiSU Nova 授权 Shell")
                appendLog("Verify: su -c id -> uid=0(root) context=u:r:ksu:s0")
                appendLog("DONE")
            } catch (e: Throwable) {
                flowFailed = true
                // 【2026-12-20】失败锁按 boot_id 持久化：同一次开机内失败过就锁死，
                // 退出应用重开也绕不过去；完整重启（boot_id 变）才自动解锁。
                prefs.edit()
                    .putBoolean("flow_failed", true)
                    .putString("flow_failed_boot", RootEngine.bootId())
                    .apply()
                val reason = e.message?.takeIf { it.isNotBlank() } ?: "竞态未命中，请重启后再试"
                failReason = reason
                appendLog("FAILED at step $step/7: $reason")
                appendLog("竞态失败属正常，重启后再试；若持续第三步失败，请开启快速模式并附日志反馈。")
                // 失败后若 14444 仍有 root shell，说明是此前成功留下的残留，
                // 避免用户把日志末尾的 uid=0(root) 误认为本次提权成功。
                if (runCatching { RootEngine.isRooted() }.getOrDefault(false)) {
                    appendLog("设备已有 Root 残留：本次失败不代表当前无 Root，日志末尾的 uid=0(root) 可能来自此前成功的 root_payload。")
                }
            } finally {
                // 所有 appendLog 已结束，此时按最终结果给日志改名（型号-时间-成功/失败-原因）
                finalizeLogName(!flowFailed, failReason)
                busy = false
                releaseWakeLock()
                runOnUiThread {
                    if (flowFailed) setFlowFailed()
                    else if (rootDone) showRootedState()
                    applyRootButtonState()
                    resumeAnimations()
                }
                refresh()
            }
        }
    }

    private fun firstNonBlank(text: String): String =
        text.lines().firstOrNull { it.isNotBlank() }?.trim() ?: ""

    private fun appendLog(msg: String) {
        val line = "[${timeFmt.format(Date())}] $msg"
        synchronized(logLock) {
            logBuf.appendLine(line)
            try { logFile.appendText(line + "\n") } catch (_: Exception) {}
        }
        runOnUiThread {
            tvLog.text = logBuf.toString()
            logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
        }
    }

    /** 所有 Toast 统一走这里：强制压成一行并限制长度，避免长文案折行或看不完 */
    private fun toast(msg: String, duration: Int = Toast.LENGTH_SHORT) {
        val oneLine = msg.replace(Regex("\\s+"), " ").trim().take(60)
        Toast.makeText(this, oneLine, duration).show()
    }

    /** 关键操作提示：既弹 Toast 又写日志页，方便测试时抓取 */
    private fun toastAndLog(msg: String, duration: Int = Toast.LENGTH_SHORT) {
        appendLog(msg)
        toast(msg, duration)
    }

    private fun copyLog() {
        val cm = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("uaroot-log", logBuf.toString()))
        toast(getString(R.string.toast_log_copied))
    }

    private fun shareLog() {
        try {
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", logFile)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, getString(R.string.log_share_subject) + " " + logFile.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.btn_share)))
        } catch (e: Exception) {
            appendLog(getString(R.string.log_share_fail))
        }
    }
}
