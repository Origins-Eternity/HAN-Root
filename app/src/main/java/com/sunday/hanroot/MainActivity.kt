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
import android.view.animation.PathInterpolator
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
import kotlin.math.abs

class MainActivity : AppCompatActivity() {

    private lateinit var pageStatus: View
    private lateinit var pageRun: View
    private lateinit var pageFeature: View
    private lateinit var pageSettings: View
    private lateinit var pageStrip: View
    private var pageWidthPx = 0
    private var pageAnimator: ValueAnimator? = null

    // 底部胶囊导航
    private lateinit var navContainer: View
    private lateinit var navIndicator: View
    private lateinit var navStatus: View
    private lateinit var navRun: View
    private lateinit var navFeature: View
    private lateinit var navSettings: View
    private lateinit var iconStatus: ImageView
    private lateinit var iconRun: ImageView
    private lateinit var iconFeature: ImageView
    private lateinit var iconSettings: ImageView
    private lateinit var labelStatus: TextView
    private lateinit var labelRun: TextView
    private lateinit var labelFeature: TextView
    private lateinit var labelSettings: TextView
    private var currentPage = 0
    private var indicatorX = 0f
    private var navWeights = floatArrayOf(1.6f, 0.8f, 0.8f, 0.8f)
    private var navLayoutAnimator: ValueAnimator? = null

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
    @Volatile private var failReason: String? = null
    @Volatile private var rootDone = false
    @Volatile private var lsposedActive = false
    @Volatile private var zygiskReady = false
    @Volatile private var featureVersions = RootEngine.FeatureVersions()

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

    // 功能页（LSP/Zygisk 状态）
    private lateinit var valLspStatus: TextView
    private lateinit var valZygiskStatus: TextView

    // 设置页（行式，点击弹窗）
    private lateinit var rowTheme: View
    private lateinit var rowLanguage: View
    private lateinit var rowAbout: View
    private lateinit var rowGithub: View
    private lateinit var rowCheckUpdate: View
    private lateinit var rowUpdateValue: TextView
    private lateinit var switchAutoUpdate: CapsuleSwitch
    private lateinit var rowThemeValue: TextView
    private lateinit var rowLanguageValue: TextView
    private lateinit var chevronTheme: TextView
    private lateinit var chevronLanguage: TextView
    private lateinit var rowManager: View
    private lateinit var rowManagerValue: TextView
    private lateinit var chevronManager: TextView
    private lateinit var rowSelinux: View
    private lateinit var rowSelinuxValue: TextView
    private lateinit var chevronSelinux: TextView
    private var optionsPopup: PopupWindow? = null
    private var selinuxPopup: PopupWindow? = null
    private var managerPopup: PopupWindow? = null

    private lateinit var btnStart: Button
    private lateinit var btnFixLsposed: Button
    private lateinit var btnFixNetwork: Button
    private lateinit var valNetIface: TextView
    private lateinit var valNetRoute: TextView
    private lateinit var valNetConn: TextView
    private lateinit var valNetMobile: TextView
    private var netFixing = false
    @Volatile private var netHealthy = false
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
    // 防止成功收尾/双击/状态恢复期间再次启动一键 Root；仅在进程内有效，
    // 完整重启后自动重置，不引入跨进程持久状态。
    @Volatile
    private var flowToken = 0L
    private val flowStartLock = Any()
    // 运行时保持屏幕常亮，避免长流程（等待空闲 + 竞态提权）中熄屏打断 Shizuku/进程
    private var wakeLock: PowerManager.WakeLock? = null
    private val logBuf = StringBuilder()
    private val logLock = Any()
    // 6/7 insmod、7/7 收尾阶段日志密集：合并 TextView 刷新，避免每条日志都全量 toString 卡主线程
    private var logUiPending = false
    private val logUiRunnable = Runnable {
        logUiPending = false
        if (isFinishing || isDestroyed) return@Runnable
        val text = synchronized(logLock) { logBuf.toString() }
        tvLog.text = text
        logScroll.post { logScroll.fullScroll(ScrollView.FOCUS_DOWN) }
    }
    private lateinit var logFile: File
    private var logModel = "UNKNOWN"
    private var logTimeTag = ""
    /** 分享按钮当前对应的日志文件（启动时指向最近一次尝试日志，而不是内部 startup.log） */
    private var shareTargetFile: File? = null
    /** 重启后功能操作（修复网络/修复 LSP）的会话日志：落到 logs/ 下可分享，不再只写内部 startup.log */
    private var featureLogFile: File? = null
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
        pageFeature = findViewById(R.id.pageFeature)
        pageSettings = findViewById(R.id.pageSettings)

        navContainer = findViewById(R.id.navContainer)
        navIndicator = findViewById(R.id.navIndicator)
        navStatus = findViewById(R.id.navStatus)
        navRun = findViewById(R.id.navRun)
        navFeature = findViewById(R.id.navFeature)
        navSettings = findViewById(R.id.navSettings)
        pageStrip = findViewById(R.id.pageStrip)
        setupPageStrip()
        iconStatus = findViewById(R.id.iconStatus)
        iconRun = findViewById(R.id.iconRun)
        iconFeature = findViewById(R.id.iconFeature)
        iconSettings = findViewById(R.id.iconSettings)
        labelStatus = findViewById(R.id.labelStatus)
        labelRun = findViewById(R.id.labelRun)
        labelFeature = findViewById(R.id.labelFeature)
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

        valLspStatus = findViewById(R.id.valLspStatus)
        valZygiskStatus = findViewById(R.id.valZygiskStatus)

        rowTheme = findViewById(R.id.rowTheme)
        rowLanguage = findViewById(R.id.rowLanguage)
        rowAbout = findViewById(R.id.rowAbout)
        rowGithub = findViewById(R.id.rowGithub)
        rowCheckUpdate = findViewById(R.id.rowCheckUpdate)
        rowUpdateValue = findViewById(R.id.rowUpdateValue)
        switchAutoUpdate = findViewById(R.id.switchAutoUpdate)
        rowThemeValue = findViewById(R.id.rowThemeValue)
        rowLanguageValue = findViewById(R.id.rowLanguageValue)
        chevronTheme = findViewById(R.id.chevronTheme)
        chevronLanguage = findViewById(R.id.chevronLanguage)
        rowManager = findViewById(R.id.rowManager)
        rowManagerValue = findViewById(R.id.rowManagerValue)
        chevronManager = findViewById(R.id.chevronManager)
        rowSelinux = findViewById(R.id.rowSelinux)
        rowSelinuxValue = findViewById(R.id.rowSelinuxValue)
        chevronSelinux = findViewById(R.id.chevronSelinux)

        btnStart = findViewById(R.id.btnStart)
        btnFixLsposed = findViewById(R.id.btnFixLsposed)
        btnFixNetwork = findViewById(R.id.btnFixNetwork)
        valNetIface = findViewById(R.id.valNetIface)
        valNetRoute = findViewById(R.id.valNetRoute)
        valNetConn = findViewById(R.id.valNetConn)
        valNetMobile = findViewById(R.id.valNetMobile)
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
        RootEngine.init(this)
        RootEngine.logSink = { msg -> appendLog(msg) }
        Shizuku.addRequestPermissionResultListener(shizukuListener)

        // 导航点击（带动画）
        navStatus.setOnClickListener { switchPage(0) }
        navRun.setOnClickListener { switchPage(1) }
        navFeature.setOnClickListener { switchPage(2) }
        navSettings.setOnClickListener { switchPage(3) }
        // 提权前仍需要 Shizuku 授权；Root 后该行显示为已 Root，不再引导 Shizuku。
        rowShizuku.setOnClickListener {
            if (rootDone || shizukuReady) return@setOnClickListener
            openOrRequestShizuku()
        }
        btnPower.setOnClickListener { showPowerPopup(it) }
        rowCompat.setOnClickListener { showCompatMenu(it) }

        // 主操作
        btnStart.setOnClickListener {
            if (busy || flowToken != 0L) return@setOnClickListener
            if (rootDone) {
                appendLog("IGNORED one-click: root already marked ready in this boot")
                toast(getString(R.string.phase_rooted))
                return@setOnClickListener
            }
            // 点击即弹风险提示，3 秒倒计时后手动确认才继续
            showRiskDialog { checkAndStartFlow() }
        }
        btnFixLsposed.setOnClickListener {
            if (busy) return@setOnClickListener
            if (!rootDone) { toast(getString(R.string.lsposed_need_root)); return@setOnClickListener }
            if (!requireRootManager()) return@setOnClickListener
            switchToFeatureLog()
            // 【2026-12-28】修复按钮本就是给「未加载」用的，之前 `if (!lsposedActive) return`
            // 把真正需要修复的场景拦掉，点按钮只弹「未加载」而不执行 fixLsposed。
            appendLog("[LSP] 点击修复：当前状态=${if (lsposedActive) "已就绪" else "未加载"}")
            // 【2026-12-27】修复 LSP 全程内置 han_su（14444 ksu 域）优先，不再用 WiFi 弹窗拦在入口：
            // 14444 的 ueventd/shell 域下 `settings get global wifi_on` 会失败并误判 WiFi 未开。
            // 真正的软重启风险提示只在电源菜单手动软重启时保留。
            run {
                btnFixLsposed.apply {
                    isEnabled = false
                    text = getString(R.string.lsposed_fixing)
                }
                // 【2026-12-26】点击即给可见反馈；不再用旧的 isRootedViaSu()/.allowlist
                // 做前置门（LSP 正常、内置 han_su 可用时 allowlist 读取失败也会误弹授权）。
                // 真实 Root 通道由 RootEngine.fixLsposed() 开头的 execSu("id") 探测，
                // 失败时同样会弹授权引导。
                toast(getString(R.string.lsposed_fixing))
                thread {
                    acquireWakeLock()
                    var fixResult: Result<String>? = null
                    try {
                        fixResult = RootEngine.fixLsposed()
                    } finally {
                        releaseWakeLock()
                    }
                    val result = fixResult ?: Result.failure(IllegalStateException("修复未完成"))
                    runOnUiThread {
                        applyLsposedButtonState()
                        if (result.isSuccess) {
                            val state = result.getOrNull()
                            if (state == "NEED_REBOOT") {
                                // daemon 已起但 system_server 未连接；如实提示，不假报成功、不禁用按钮
                                appendLog("[LSP] 修复未完成：daemon 已起但 system_server 未连接，需完整重启")
                                toastAndLog(getString(R.string.lsposed_need_reboot), Toast.LENGTH_LONG)
                            } else {
                                // 真实检测到 System server: connected 才算修复成功
                                markLspDone()
                                applyLsposedButtonState()
                                appendLog("[LSP] 修复成功：System server: connected")
                                toastAndLog(getString(R.string.lsposed_fix_ok))
                            }
                        } else {
                            val msg = result.exceptionOrNull()?.message ?: ""
                            appendLog("=== LSP REPAIR FAILED === $msg")
                            if (msg.startsWith("MISSING_MODULES:")) {
                                val body = msg.removePrefix("MISSING_MODULES:")
                                val missZ = body.contains("Zygisk Next（zygisksu）")
                                val missL = body.contains("LSPosed（zygisk_lsposed）") ||
                                    body.contains("LSPosed 模块文件不完整")
                                val titleRes = when {
                                    missZ && missL -> R.string.modules_missing_title
                                    missZ -> R.string.zygisk_module_missing_title
                                    else -> R.string.lsposed_modules_missing_title
                                }
                                showConfirmDialog(getString(titleRes), body) { openRootManager() }
                            } else if (msg.startsWith("NEED_SOFT_REBOOT:") ||
                                msg.startsWith("MODULES_PENDING:")) {
                                // 临时 Root 下完整重启会丢 ko，ZN/LSP 新装后只能靠软重启激活注入；
                                // 确认后执行 ksud soft-reboot，完成后回来再点一次「修复 LSPosed」。
                                appendLog("[LSP] 需要先软重启激活 Zygisk Next / LSPosed：${msg.take(160)}")
                                showConfirmDialog(
                                    getString(R.string.lsposed_need_soft_reboot_title),
                                    getString(R.string.lsposed_need_soft_reboot_message)
                                ) {
                                    performPower(getString(R.string.soft_restarting)) {
                                        RootEngine.softReboot()
                                    }
                                }
                            } else if (msg.contains("Root 通道") || msg.contains("授权")) {
                                // 【2026-12-27】不再弹授权引导打断修复流程；真实原因直接展示，
                                // 若是内置 su 守护未就绪，RootEngine 会先尝试重建为 ksu 域。
                                toastAndLog("${getString(R.string.lsposed_fix_failed)}：$msg", Toast.LENGTH_LONG)
                            } else {
                                // 不再只弹笼统的「修复失败」，把具体原因带出来便于排查
                                toastAndLog("${getString(R.string.lsposed_fix_failed)}：$msg", Toast.LENGTH_LONG)
                            }
                        }
                    }
                }
            }
        }
        btnFixNetwork.setOnClickListener {
            if (busy || netFixing) return@setOnClickListener
            if (!rootDone) { toast(getString(R.string.net_fix_need_root)); return@setOnClickListener }
            switchToFeatureLog()
            netFixing = true
            applyLsposedButtonState()
            btnFixNetwork.apply {
                isEnabled = false
                text = getString(R.string.net_fix_running)
            }
            appendLog("[NET] 点击修复网络")
            thread {
                val r = RootEngine.fixNetwork()
                runOnUiThread {
                    netFixing = false
                    applyLsposedButtonState()
                    val out = r.getOrNull()
                    if (out != null) {
                        appendLog("[NET] 修复结果：${out.replace('\n', ' ').take(600)}")
                        // 以真实连通性为准：只补上路由但 IP/DNS 仍不通不能报「已恢复」
                        val ok = out.contains("PING_DNS=OK") ||
                            (out.contains("PING_IP=OK") && !out.contains("PING_DNS=FAIL"))
                        if (ok && out.contains("DEFNET=none")) {
                            // 数据面通了但系统没有默认网络（定向 zygote 重启后 netd/Connectivity 脱节）
                            toastAndLog(getString(R.string.net_fix_defnet_none), Toast.LENGTH_LONG)
                        } else if (ok && out.contains("LAN_STATUS=bad")) {
                            toastAndLog(getString(R.string.net_fix_lan_bad), Toast.LENGTH_LONG)
                        } else {
                            toastAndLog(getString(if (ok) R.string.net_fix_ok else R.string.net_fix_fail), Toast.LENGTH_LONG)
                        }
                        refreshNetStatus()
                    } else {
                        val rawMsg = r.exceptionOrNull()?.message ?: ""
                        val msg = rawMsg.removePrefix("ROOT_CHANNEL_UNAVAILABLE:")
                            .removePrefix("SHIZUKU_DOWN:")
                        appendLog("[NET] 修复失败：${rawMsg.replace('\n', ' ').take(600)}")
                        toastAndLog("${getString(R.string.net_fix_fail)}：${msg.lineSequence().firstOrNull().orEmpty().take(80)}", Toast.LENGTH_LONG)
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
        // 自选 KSU 管理器：只列当前已安装的管理器，按所选管理器匹配 UAPI（"" = 自动取第一个）
        rowManager.setOnClickListener {
            if (busy) { toast(getString(R.string.busy_no_switch)); return@setOnClickListener }
            showManagerPickerPopup(rowManager)
        }
        // SELinux 模式：Enforcing（默认）/ Permissive
        rowSelinux.setOnClickListener {
            if (busy) { toast(getString(R.string.busy_no_switch)); return@setOnClickListener }
            showSelinuxPopup(rowSelinux)
        }

        // 设置页：关于跳转独立页面（含感谢与免责声明），GitHub 打开仓库，检查更新
        rowAbout.setOnClickListener { startActivity(Intent(this, AboutActivity::class.java)) }
        rowGithub.setOnClickListener { openGithub() }
        rowUpdateValue.text = "v${appVersionName()}" + if (isDevBuild()) " dev" else ""
        rowCheckUpdate.setOnClickListener { checkForUpdate() }
        switchAutoUpdate.setCheckedSilently(prefs.getBoolean("auto_update", true))
        switchAutoUpdate.onCheckedChangeListener = CapsuleSwitch.OnCheckedChangeListener { checked ->
            prefs.edit().putBoolean("auto_update", checked).apply()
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
        val savedPage = prefs.getInt("page", 0).coerceIn(0, 3)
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

    /**
     * 每次尝试单独一个日志文件：先建「型号-yyyyMMdd-HHmmss-RUNNING.txt」临时文件，
     * 本次尝试结束（无论成败）再改名为「型号-时间-成功/失败-阶段-原因.txt」。
     * 不再按 boot_id 合并同一开机的多次尝试。
     */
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

    /**
     * 流程结束后把本次尝试的临时日志改名为：
     *   成功：型号-时间-成功-PWN_SUCCESS.txt
     *   失败：型号-时间-失败-stageA|stageB|stepN-原因.txt
     */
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
        } catch (_: Exception) { false }
        if (ok) {
            logFile = target
            shareTargetFile = target
        } else {
            shareTargetFile = logFile
            appendLog("日志改名失败，保留文件名：${logFile.name}")
        }
    }

    /** 失败阶段标签：竞态步骤区分 stageA（Stage A 未就绪）与 stageB（Stage A 已就绪后），其余步骤标 stepN。 */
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

    /** 从失败原因里抽一个能进文件名的短标识 */
    private fun extractFailCause(reason: String?): String {
        if (reason.isNullOrBlank()) return "UNKNOWN"
        val known = listOf(
            "STAGEA_INVALID", "QUARANTINE", "STEP_ALL_FAILED", "PWN_FAILED",
            "提权超时", "提权无进展", "提权进度停滞", "二次竞态失效", "Stage B 未推进",
            "pwn_stage 启动失败", "kernel mismatch",
            "SU_VERIFIED=0", "无本地 Root 通道", "Shizuku not ready"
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
        // 【2026-12-23】6/7 加载 ko 触发整机重启时流程不会走到 finalizeLogName，
        // 日志文件停在 "-RUNNING.txt"。旧逻辑把它过滤掉导致重启后「日志没了」。
        // 这里把残留的 RUNNING 日志按中断时所在阶段改名为「失败-<阶段>-异常中断」保留。
        logDir().listFiles { f ->
            f.isFile && f.name.endsWith("-RUNNING.txt")
        }?.forEach { f ->
            val text = runCatching { f.readText() }.getOrDefault("")
            val lastStep = Regex("""\[([1-7])/7\]""").findAll(text).lastOrNull()
                ?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val stageTag = when {
                lastStep == 3 && text.contains("Stage A 已完成") -> "stageB"
                lastStep == 3 -> "stageA"
                lastStep in 1..7 -> "step$lastStep"
                else -> "stageA"
            }
            val target = File(
                logDir(),
                f.name.removeSuffix("-RUNNING.txt") + "-失败-$stageTag-异常中断.txt"
            )
            if (!target.exists()) f.renameTo(target)
        }
        val latest = logDir().listFiles { f ->
            f.isFile && f.name.endsWith(".txt")
        }?.maxByOrNull { it.lastModified() }
        // 【2026-12-25】启动/检查更新日志不再写入尝试日志，也不在空目录时预建 -RUNNING 占位：
        // 统一写内部 filesDir/startup.log，避免把启动日志污染进上一次尝试，或下次启动被误标
        // 成「失败-stepN-异常中断」。只有用户真正点开始 Root 时 newLogFile() 才建尝试日志。
        logFile = File(filesDir, "startup.log")
        if (latest == null) {
            logModel = safeNamePart(RootEngine.deviceInfo().model)
            logTimeTag = ""
            shareTargetFile = null
            return
        }
        // 仅用于界面展示与分享：最近一次尝试日志
        shareTargetFile = latest
        // 从文件名还原型号/时间前缀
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

    /** 已知管理器包名，顺序与 openRootManager() 保持一致：检测到的第一个就是默认要授权的管理器。 */
    private val rootManagerPackages = arrayOf(
        "com.sukisu.nova",
        "com.sukisu.ultra",
        "com.sukisu.bakasu",
        "com.bakasu.manager",
        "com.resukisu.manager",
        "me.weishu.kernelsu",
        "me.weishu.kernelsu.nova",
        "me.weishu.kernelsu.next",
        "com.rifsxd.ksunext"
    )

    /** 当前已安装的 KSU 系管理器（白名单顺序优先，分支包名关键字兜底去重） */
    private fun installedManagers(): List<android.content.pm.PackageInfo> {
        val found = LinkedHashMap<String, android.content.pm.PackageInfo>()
        for (pkg in rootManagerPackages) {
            val pi = runCatching { packageManager.getPackageInfo(pkg, 0) }.getOrNull() ?: continue
            found[pi.packageName] = pi
        }
        val matched = runCatching {
            packageManager.getInstalledPackages(0).filter { pi ->
                val p = pi.packageName.lowercase(Locale.ROOT)
                p.contains("kernelsu") || p.contains("sukisu") || p.contains("bakasu") ||
                        p.contains("resukisu") || p.contains("ksunext") || p.contains(".ksu")
            }
        }.getOrDefault(emptyList())
        matched.forEach { found.putIfAbsent(it.packageName, it) }
        return found.values.toList()
    }

    private fun managerVersionCode(pi: android.content.pm.PackageInfo): Long =
        if (android.os.Build.VERSION.SDK_INT >= 28) pi.longVersionCode else pi.versionCode.toLong()

    /** 管理器短名：仅应用名，显示在设置行右侧，避免一行溢出 */
    private fun managerShortLabel(pi: android.content.pm.PackageInfo): String =
        runCatching { pi.applicationInfo?.loadLabel(packageManager)?.toString() }.getOrNull()
            ?.takeIf { it.isNotBlank() && it != pi.packageName } ?: pi.packageName

    /** 管理器选项名：应用名 + 版本（UAPI 由内部自动匹配，不在选项中展示） */
    private fun managerLabel(pi: android.content.pm.PackageInfo): String {
        val v = pi.versionName.orEmpty()
        return if (v.isEmpty()) managerShortLabel(pi) else "${managerShortLabel(pi)} $v"
    }

    /** 按设置页「自选 KSU 管理器」返回目标管理器；未选或所选已卸载时回退到第一个已安装者 */
    private fun selectedManager(installed: List<android.content.pm.PackageInfo>): android.content.pm.PackageInfo? {
        val saved = prefs.getString("manual_manager", "") ?: ""
        if (saved.isNotEmpty()) installed.firstOrNull { it.packageName == saved }?.let { return it }
        return installed.firstOrNull()
    }

    /** 管理器列表为空时阻止执行并弹窗提示先安装管理器；返回 true 表示允许继续执行。 */
    private fun requireRootManager(): Boolean {
        if (installedManagers().isNotEmpty()) return true
        showConfirmDialog(
            getString(R.string.manager_missing_title),
            getString(R.string.manager_missing_message)
        ) {}
        return false
    }

    /** 打开 KernelSU / SukiSU 管理器（优先用户自选），让用户给 HAN Root 本体授权 Root。 */
    private fun openRootManager() {
        val chosen = selectedManager(installedManagers())
        if (chosen != null) {
            val intent = packageManager.getLaunchIntentForPackage(chosen.packageName)
            if (intent != null) {
                startActivity(intent)
                return
            }
        }
        toast(getString(R.string.root_manager_not_found), Toast.LENGTH_LONG)
    }

    /**
     * 自动检测已安装管理器的 UAPI 版本，给 ko_patch 用。
     *
     * 背景：3.3.2 管理器 UAPI=7，3.3.1 是 5，SukiSU Nova/Ultra 3.0.0 是 6，
     * ReSukiSU/BakaSU 4.2.0-rc3 是 4。内置 ko 固定上报 UAPI6，因此会出现
     * “请更新内核 / 需要更新管理器 / 识别不到管理器”。这里在 insmod 前按包名+版本
     * 把 ko 的 get_info 上报值改成一致；ksu_get_info_cmd 在这些 UAPI 下都是 16 字节、
     * 字段偏移不变，只改上报值不会引起结构体错位。
     */
    private fun detectManagerUapi(): Int {
        val installed = installedManagers()
        val pi = selectedManager(installed)
        if (pi == null) {
            appendLog("MANAGER 未检测到已知管理器，沿用 UAPI7")
            return 7
        }
        val name = pi.versionName.orEmpty()
        val code = managerVersionCode(pi)
        val uapi = managerUapiFrom(pi.packageName, name, code)
        val manual = prefs.getString("manual_manager", "").orEmpty().isNotEmpty()
        appendLog("MANAGER ${pi.packageName} version=$name code=$code -> UAPI$uapi${if (manual) " (自选)" else " (自动)"}")
        return uapi
    }

    private fun managerUapiFrom(pkg: String, name: String, code: Long): Int {
        val n = name.lowercase(Locale.ROOT)
        val p = pkg.lowercase(Locale.ROOT)
        val isBaka = p.contains("bakasu") || p.contains("resukisu")
        val isSuki = p.contains("sukisu") && !isBaka
        val isKsu = p.contains("kernelsu") && !isSuki && !isBaka
        val ver = Regex("(\\d+)\\.(\\d+)\\.(\\d+)").find(n)?.destructured?.let { (a, b, c) ->
            Triple(a.toInt(), b.toInt(), c.toInt())
        }
        // 管理器版本名括号里的 "<code>-<uapi>" 是确切 UAPI 版本（如 v3.0.0 (35000-6)→6、
        // v3.0.0-r1 (35189-7)→7、v3.3.1-55 (32735-6)→6、v3.3.1 (32680-5)→5）。
        // 同为 SukiSU 3.0.0 却有 -6/-7 两种 UAPI，必须以此为准，不能按版本号一刀切。
        val uapiTag = Regex("\\((\\d+)-(\\d+)\\)").find(n)?.groupValues?.getOrNull(2)?.toIntOrNull()
        return when {
            // 版本名里显式写 uapiN 的，最高优先级
            n.contains("uapi7") -> 7
            n.contains("uapi6") -> 6
            n.contains("uapi5") -> 5
            n.contains("uapi4") -> 4
            // 括号里的 UAPI 尾数同样是最直接证据，优先于版本分支/versionCode 段
            uapiTag != null && uapiTag in 4..7 -> uapiTag
            // 截图实锤：BakaSU/ReSukiSU 当前 UAPI7；SukiSU Nova/Ultra 3.0.0-r1 是 UAPI7
            // （管理器版本行显示 35189-7，内核驱动 35257-6 是旧 ko 的上报值）
            isBaka || p.contains("ksunext") -> 7
            // 【2026-12-24 MAA-AN00 截图实锤】SukiSU Nova v3.0.0 的 APK versionName 只有
            // "v3.0.0"，UI 里显示的 "v3.0.0 (35000-6)" 是它自己拼的 versionCode-UAPI，
            // 拿不到括号后缀，必须按 versionCode 分段：35000-6 → UAPI6，35189-7 → UAPI7。
            // 误判成 7 会让内核报 35257-7，管理器 UAPI6 < 内核7 → 红条「需要更新管理器」。
            isSuki && ver != null && ver.first == 3 && ver.second == 0 ->
                if (code >= 35189) 7 else if (code >= 35000) 6 else 7
            // KernelSU 官方同版本名不同构建的 UAPI 也不同，必须按 versionCode 分段：
            // 32680(3.3.1)→5、32735(3.3.1-55)→6、32767(3.3.2)→7（均有截图实锤）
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
            // 新分支管理器普遍是 UAPI7；未知分支按 7 处理比按 6 更容易匹配
            else -> 7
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
        // Shizuku 仅用于提权前启动 payload；授权完成即可，不再要求 Shell 的 su 状态。
        appendLog(getString(R.string.shizuku_ok))
        refresh()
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
            val rooted = rootDone
            // LSP 探测走 execSu（han_su → Shizuku su → 本地 su），不必强依赖 App 本地 su；
            // 否则只有 14444 han_su 可用时会一直误报「未加载」。
            val rootReady = rooted || RootEngine.isRootedViaSu() || RootEngine.isKernelRootLoaded()
            val info = RootEngine.deviceInfo()
            // LSPosed 状态必须实时检测：软重启 boot_id 不变，但 LSP 可能已经掉线，
            // 不能用 lsp_done 缓存直接判定“已就绪”，否则修复按钮会永久禁用。
            if (rootReady) {
                val active = RootEngine.lsposedActive()
                if (active != lsposedActive) {
                    // 只在状态变化时写一行，避免功能页 5s 轮询刷屏
                    appendLog("[LSP] 状态刷新：${if (active) "已就绪" else "未加载"}（lspctl: ${RootEngine.lastLspStatus.take(140).replace('\n', ' ')}）")
                }
                lsposedActive = active
                if (active) {
                    markLspDone()
                } else {
                    prefs.edit().putBoolean("lsp_done", false).apply()
                }
            } else {
                // 无法探测时先清掉旧状态，避免软重启后误显示“LSPosed 已就绪”
                if (lsposedActive) appendLog("[LSP] 状态刷新：Root 通道不可用，清除已就绪缓存")
                lsposedActive = false
            }
            featureVersions = if (rootReady) RootEngine.featureVersions() else RootEngine.FeatureVersions()
            zygiskReady = if (rootReady) RootEngine.zygiskInjected() else false
            shizukuReady = apiReady
            runOnUiThread {
                if (rootDone) {
                    // Root 后不再提示 Shizuku：直接显示已 Root，且该行不可点击。
                    valShizuku.text = getString(R.string.phase_rooted)
                    chevronShizuku.visibility = View.GONE
                    rowShizuku.isClickable = false
                    rowShizuku.isFocusable = false
                } else {
                    // 提权前仍需 Shizuku 启动 payload。
                    valShizuku.text = getString(
                        if (apiReady) R.string.shizuku_ok else R.string.shizuku_no
                    )
                    chevronShizuku.visibility = if (apiReady) View.GONE else View.VISIBLE
                    rowShizuku.isClickable = !apiReady
                    rowShizuku.isFocusable = !apiReady
                }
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

    private fun pageContainerWidth(): Int {
        val w = findViewById<HorizontalScrollView>(R.id.pageContainer).width
        return if (w > 0) w else {
            val pad = (18f * resources.displayMetrics.density).toInt() * 2
            (resources.displayMetrics.widthPixels - pad).coerceAtLeast(1)
        }
    }

    /** 4 个页面在 HorizontalScrollView 内横向并排，每页宽=容器宽，scrollX 控制当前页 */
    private fun setupPageStrip() {
        val container = findViewById<HorizontalScrollView>(R.id.pageContainer)
        container.post {
            val w = pageContainerWidth()
            pageWidthPx = w
            for (p in arrayOf(pageStatus, pageRun, pageFeature, pageSettings)) {
                p.layoutParams.width = w
                p.requestLayout()
            }
            pageStrip.layoutParams.width = w * 4
            pageStrip.requestLayout()
            container.scrollTo(currentPage * w, 0)
        }
    }

    /** 只恢复上次页面（供 onCreate 用，无动画） */
    private fun showPagesOnly(index: Int) {
        currentPage = index.coerceIn(0, 3)
        for (p in arrayOf(pageStatus, pageRun, pageFeature, pageSettings)) p.visibility = View.VISIBLE
        val w = pageContainerWidth()
        pageWidthPx = w
        for (p in arrayOf(pageStatus, pageRun, pageFeature, pageSettings)) {
            p.layoutParams.width = w
            p.requestLayout()
        }
        pageStrip.layoutParams.width = w * 4
        pageStrip.requestLayout()
        findViewById<HorizontalScrollView>(R.id.pageContainer).scrollTo(currentPage * w, 0)
        setupPageStrip()
    }

    /** ViewPager 式连续平移：第 1→4 页中间第 2、3 页会依次滑过，单次轻缓减速避免掉帧 */
    private fun switchPage(index: Int) {
        val target = index.coerceIn(0, 3)
        if (target == currentPage && (pageAnimator == null || !pageAnimator!!.isRunning)) return
        val prev = currentPage
        currentPage = target
        prefs.edit().putInt("page", target).apply()
        if (target == 2) refreshNetStatus()

        val container = findViewById<HorizontalScrollView>(R.id.pageContainer)
        val w = if (pageWidthPx > 0) pageWidthPx else pageContainerWidth()
        pageWidthPx = w
        val pages = arrayOf(pageStatus, pageRun, pageFeature, pageSettings)
        for (p in pages) {
            if (p.layoutParams.width != w) {
                p.layoutParams.width = w
                p.requestLayout()
            }
        }
        if (pageStrip.layoutParams.width != w * 4) {
            pageStrip.layoutParams.width = w * 4
            pageStrip.requestLayout()
        }
        val duration = pageAnimDuration(abs(target - prev))
        pageAnimator?.cancel()
        val from = container.scrollX.toFloat()
        val to = (target * w).toFloat()
        pageAnimator = ValueAnimator.ofFloat(from, to).apply {
            this.duration = duration
            interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
            addUpdateListener { container.scrollTo((it.animatedValue as Float).toInt(), 0) }
            start()
        }

        // 图标着色 + 文字淡入，再按动态权重滑动药丸到目标 tab
        applyNavState(target, animate = true)
        moveIndicator(target, animate = true, durationMs = duration)
        findViewById<ScrollView>(R.id.rootScroll).scrollTo(0, 0)
    }

    /** 导航图标着色 + 文字显隐（选中项显示文字，未选中仅图标） */
    private fun applyNavState(index: Int, animate: Boolean) {
        val icons = arrayOf(iconStatus, iconRun, iconFeature, iconSettings)
        val labels = arrayOf(labelStatus, labelRun, labelFeature, labelSettings)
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

    /**
     * 动态间距 + indicator 平移：选中 tab 用更大权重容纳原字号图标+文字，
     * 其余 3 个仅显示图标、间距自动收窄，避免缩小原有字体。
     */
    private fun moveIndicator(index: Int, animate: Boolean, durationMs: Long = PAGE_ANIM_DURATION_MS) {
        val tabs = arrayOf(navStatus, navRun, navFeature, navSettings)
        if (index !in tabs.indices) return
        if (navContainer.width <= 0) {
            navContainer.post { moveIndicator(index, animate, durationMs) }
            return
        }
        navLayoutAnimator?.cancel()
        val start = navWeights.copyOf()
        val target = FloatArray(tabs.size) { if (it == index) 1.6f else 0.8f }
        val d = resources.displayMetrics.density
        val total = navContainer.width.toFloat()

        fun apply(w: FloatArray) {
            navWeights = w
            val sum = w.sum()
            var x = 0f
            var activeW = 0f
            for (i in tabs.indices) {
                val lp = tabs[i].layoutParams as LinearLayout.LayoutParams
                lp.weight = w[i]
                tabs[i].layoutParams = lp
                val wi = total * w[i] / sum
                if (i == index) activeW = wi
                if (i < index) x += wi
            }
            val pillW = (activeW - 8 * d).coerceAtLeast(1f)
            val pillX = x + 4 * d
            navIndicator.layoutParams.width = pillW.toInt()
            navIndicator.requestLayout()
            navIndicator.translationX = pillX
            navIndicator.scaleX = 1f
            indicatorX = pillX
        }

        if (animate) {
            // 平滑插值 tab 权重（选中项 1.6 / 其余 0.8），保留自动放大/缩小间距过渡
            navLayoutAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
                this.duration = durationMs
                interpolator = PathInterpolator(0.4f, 0f, 0.2f, 1f)
                addUpdateListener {
                    val p = it.animatedValue as Float
                    apply(FloatArray(tabs.size) { i -> start[i] + (target[i] - start[i]) * p })
                }
                start()
            }
        } else {
            apply(target)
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
        managerPopup?.dismiss()
        optionsPopup?.dismiss()
        selinuxPopup?.dismiss()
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

    /** 设置页「自选 KSU 管理器」浮层：只列当前已安装的管理器，选中后按其 UAPI 匹配 ko */
    private fun showManagerPickerPopup(anchor: View) {
        managerPopup?.dismiss()
        optionsPopup?.dismiss()
        selinuxPopup?.dismiss()
        val view = layoutInflater.inflate(R.layout.popup_manager_picker, null, false)
        val container = view.findViewById<LinearLayout>(R.id.managerOptionsContainer)
        val installed = installedManagers()
        val packages = arrayOf("") + installed.map { it.packageName }.toTypedArray()
        val labels = arrayOf(getString(R.string.manager_auto)) +
            installed.map { managerLabel(it) }.toTypedArray()
        val saved = prefs.getString("manual_manager", "") ?: ""
        val selected = packages.indexOf(saved).coerceAtLeast(0)
        val opts = ArrayList<TextView>(packages.size)
        for (i in packages.indices) {
            val tv = TextView(this).apply {
                text = labels[i]
                textSize = 13f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding((14 * resources.displayMetrics.density).toInt(),
                    (11 * resources.displayMetrics.density).toInt(),
                    (10 * resources.displayMetrics.density).toInt(),
                    (11 * resources.displayMetrics.density).toInt())
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    prefs.edit().putString("manual_manager", packages[i]).apply()
                    managerPopup?.dismiss()
                    updateSettingRows()
                }
            }
            container.addView(tv)
            opts.add(tv)
        }
        styleOptions(opts.toTypedArray(), selected)

        val d = resources.displayMetrics.density
        val w = (240 * d).toInt()
        val maxH = (340 * d).toInt()
        view.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED))
        if (view.measuredHeight > maxH) {
            val lp = view.layoutParams ?: android.view.ViewGroup.LayoutParams(w, maxH)
            lp.height = maxH
            view.layoutParams = lp
        }
        val popup = PopupWindow(view, w, WindowManager.LayoutParams.WRAP_CONTENT, true)
        popup.setBackgroundDrawable(null)
        popup.isOutsideTouchable = true
        popup.elevation = 8f
        popup.setOnDismissListener {
            chevronManager.animate().rotation(0f).setDuration(160).start()
        }
        popup.showAsDropDown(anchor, anchor.width - w - (6 * d).toInt(), (4 * d).toInt())
        managerPopup = popup
        chevronManager.animate().rotation(90f).setDuration(160).start()
    }

    /** SELinux 模式浮层：Enforcing（默认）/ Permissive */
    private fun showSelinuxPopup(anchor: View) {
        optionsPopup?.dismiss()
        managerPopup?.dismiss()
        selinuxPopup?.dismiss()
        val view = layoutInflater.inflate(R.layout.popup_options, null, false)
        val labels = arrayOf(getString(R.string.selinux_enforcing), getString(R.string.selinux_permissive))
        val values = arrayOf("enforcing", "permissive")
        val selected = if (prefs.getString("selinux_mode", "enforcing") == "permissive") 1 else 0
        val opt0 = view.findViewById<TextView>(R.id.opt0)
        val opt1 = view.findViewById<TextView>(R.id.opt1)
        val opt2 = view.findViewById<TextView>(R.id.opt2)
        opt2.visibility = View.GONE
        val opts = arrayOf(opt0, opt1)
        for (i in opts.indices) {
            opts[i].text = labels[i]
            opts[i].setOnClickListener {
                prefs.edit().putString("selinux_mode", values[i]).apply()
                selinuxPopup?.dismiss()
                updateSettingRows()
                val mode = values[i]
                val enforce = mode == "enforcing"
                val label = labels[i]
                thread {
                    val r = RootEngine.applySelinuxMode(enforce)
                    runOnUiThread {
                        toast(if (r.isSuccess) {
                            getString(R.string.selinux_applied, label)
                        } else {
                            getString(R.string.selinux_next_root, label)
                        })
                    }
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
            chevronSelinux.animate().rotation(0f).setDuration(160).start()
        }
        popup.showAsDropDown(anchor, anchor.width - w - (6 * d).toInt(), (4 * d).toInt())
        selinuxPopup = popup
        chevronSelinux.animate().rotation(90f).setDuration(160).start()
    }

    private fun chooseTheme(mode: Int) {
        AppCompatDelegate.setDefaultNightMode(mode)
        optionsPopup?.dismiss()
        updateSettingRows()
        // 主动切换时立即重建；系统深浅色变化由 Manifest 不再拦截 uiMode，交给系统自动重建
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

            // 实际检测必须走 KernelSU su/内置守护，绝不能用 isRooted() 命中残留的 ueventd 域守护。
            // 软重启后同一 boot_id 下若 Root 通道暂未恢复，先等待/尝试重建 90s；
            // 恢复失败就如实显示未 Root，不再仅凭 sameBoot 把界面误标成已 Root。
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
            // 软重启会杀掉 14444 root_payload 守护进程；只要本开机周期已 Root 且内置 su 已掉，
            // 就借 Shizuku/本地 su 自动把 u:r:ksu:s0 域守护重建回来（有 5s 节流，正常在线时直接跳过）。
            // 不能只依赖 isKernelRootLoaded()：模块自隐藏 /sys/module/kernelsu 后，App 沙箱
            // 对 /proc/modules 的读取也可能受限，会漏掉重建。
            if (rooted && !RootEngine.isHanSuAlive()) {
                val revived = RootEngine.ensureKsuContextDaemon()
                appendLog("[SU] 软重启后内置 su 丢失，自动重建 14444 守护=$revived（kernelLoaded=${RootEngine.isKernelRootLoaded()}）")
            }
            if (rooted) {
                // 提前装好 14444 自愈脚本，覆盖从 KSU 管理器触发软重启（绕过本 App）的情况
                runCatching { RootEngine.installSuReviveScripts() }
                // 【2026-12-20】成功后清掉本开机周期的失败锁，避免残留标记
                prefs.edit().putBoolean("flow_failed", false).apply()
                // SELinux 已在 Root 收尾（postRootCleanup）恢复 Enforcing；此处不反复改写状态
                markRootDone()
                runOnUiThread {
                    if (!busy) showRootedState()
                }
                refreshNetStatus()
                // 【2026-12-25】ksud soft-reboot 会先执行 ZN 的 emulated-soft-reboot.sh
                // (`zygiskd exit`) 再跳过模块脚本，导致 ZN daemon 停了没人拉、LSP 连不上。
                // 每次已 Root 进页面都做一次轻量自愈检查：ZN 正常时仅两条本地 su 查询即返回；
                // 若发现 ZN 未注入则只读返回 SKIP_NO_ZYGISK，绝不在 live 系统跑 ZN 脚本（会硬重启）。
                if (prefs.getBoolean("lsp_fix_pending", false)) {
                    prefs.edit().putBoolean("lsp_fix_pending", false).apply()
                }
                RootEngine.ensureLspDaemon()
                    .onSuccess { out -> out.lineSequence().forEach { appendLog("LSP_RESUME: $it") } }
                    .onFailure { e -> appendLog("LSP_RESUME failed: ${e.message}") }
            } else {
                // 【2026-12-20】失败锁按 boot_id 持久化：同一次开机内 root 失败过就锁死，
                // 退出应用重开也绕不过去（旧版 flowFailed 只是内存变量，重开即解锁）。
                // 只有完整重启（boot_id 变化）才解锁，符合「必须重启才能下一次 root」。
                val failedBoot = prefs.getString("flow_failed_boot", null)
                flowFailed = bootId != null && prefs.getBoolean("flow_failed", false) &&
                        bootId == failedBoot
                prefs.edit().putBoolean("root_done", false).putBoolean("lsp_done", false).apply()
                lsposedActive = false
                zygiskReady = false
                featureVersions = RootEngine.FeatureVersions()
                runOnUiThread { applyRootButtonState(); applyLsposedButtonState() }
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

    /**
     * 重启（软重启 / zygote 重启）前 WiFi 风险提示，不硬性阻止。
     * WiFi 未开 / 未就绪时弹窗告知风险，用户点「确认」则执意继续、点「取消」则放弃；
     * WiFi 正常或检测失败时直接放行。被取消时不会执行 onProceed，因此不会弹「正在…」Toast。
     */
    private fun warnWifiBeforeSoftRestart(onProceed: () -> Unit) {
        thread {
            val safe = RootEngine.isWifiSafeBeforeSoftRestart()
            runOnUiThread {
                if (safe) {
                    onProceed()
                } else {
                    showConfirmDialog(
                        getString(R.string.wifi_risk_title),
                        getString(R.string.wifi_risk_message)
                    ) { onProceed() }
                }
            }
        }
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
            ) {
                warnWifiBeforeSoftRestart {
                    performPower(getString(R.string.soft_restarting)) { RootEngine.softReboot(fromPowerMenu = true) }
                }
            }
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
                    // 【2026-12-27】原生 sys.powerctl=soft-reboot 不可用时弹窗拦截，
                    // 明确提示卸载重装 Zygisk Next 模块；绝不回退 ksud soft-reboot（会变硬重启丢 Root）。
                    if (detail.startsWith("ZN_VERSION_UNSUPPORTED:")) {
                        showConfirmDialog(
                            getString(R.string.soft_reboot_unsupported_title),
                            detail.removePrefix("ZN_VERSION_UNSUPPORTED:")
                        ) {}
                    } else if (detail.startsWith("SOFT_REBOOT_UNSUPPORTED:")) {
                        showConfirmDialog(
                            getString(R.string.soft_reboot_unsupported_title),
                            getString(R.string.soft_reboot_unsupported_message)
                        ) {}
                    } else {
                        // 其他失败直接展示具体原因（如「内置 su 守护未就绪且 Shizuku 不可用」）。
                        toast("$detail", Toast.LENGTH_LONG)
                    }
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
                        toast(getString(R.string.update_check_failed), Toast.LENGTH_SHORT)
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
        val installed = installedManagers()
        val savedManager = prefs.getString("manual_manager", "") ?: ""
        val exact = installed.firstOrNull { it.packageName == savedManager }
        rowManagerValue.text = when {
            exact != null -> managerShortLabel(exact)
            installed.isEmpty() -> getString(R.string.manager_none)
            else -> getString(R.string.manager_auto)
        }
        rowSelinuxValue.text = if (prefs.getString("selinux_mode", "enforcing") == "permissive") {
            getString(R.string.selinux_permissive)
        } else {
            getString(R.string.selinux_enforcing)
        }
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
        if (line.contains("全量扫描") || line.contains("启动 pwn_stage")) {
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

    /** 刷新功能页网络卡片（WiFi、默认路由、默认网络连通性、移动数据）；正常时修复按钮置灰 */
    private fun refreshNetStatus() {
        valNetConn.text = getString(R.string.net_conn_checking)
        thread {
            val st = RootEngine.netStatus()
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                if (!st.available) {
                    // 所有通道都读不到网络信息（14444/Shizuku/本地 su 均不可用）时明确提示通道不可用
                    valNetIface.text = getString(R.string.net_channel_unavailable)
                    valNetRoute.text = getString(R.string.dash)
                    valNetConn.text = getString(R.string.dash)
                    valNetMobile.text = getString(R.string.dash)
                    netHealthy = false
                    applyLsposedButtonState()
                    return@runOnUiThread
                }
                valNetIface.text = if (st.iface.isEmpty()) getString(R.string.net_iface_none)
                    else st.iface + (if (st.ip.isNotEmpty()) " · ${st.ip}" else "")
                // 默认网络为蜂窝时 WiFi 网段路由缺失属正常，不显示「缺失」
                val routeOk = st.routeOk || st.defaultNet == "cellular"
                valNetRoute.text = getString(if (routeOk) R.string.net_route_ok else R.string.net_route_missing)
                valNetConn.text = getString(when {
                    st.defaultDns -> R.string.net_conn_ok
                    st.defaultPing -> R.string.net_conn_dns_fail
                    else -> R.string.net_conn_fail
                })
                valNetMobile.text = getString(when {
                    st.defaultNet == "cellular" -> R.string.net_mobile_ok
                    st.mobileUp && st.defaultNet == "wifi" -> R.string.net_mobile_standby
                    st.mobileUp -> R.string.net_mobile_not_default
                    else -> R.string.net_mobile_none
                })
                netHealthy = st.healthy
                applyLsposedButtonState()
            }
        }
    }

    /** 功能页 LSPosed 卡片状态；显示模块版本+加载状态，已就绪 / 未 Root 时按钮置灰 */
    private fun applyLsposedButtonState() {
        val zv = featureVersions.zygisk
        val lv = featureVersions.lsposed
        valLspStatus.text = when {
            !rootDone -> getString(R.string.lsposed_need_root)
            lsposedActive -> if (lv.isEmpty()) getString(R.string.ready)
                else "$lv（${getString(R.string.ready)}）"
            // 仅软重启不能修复 LSP，未就绪统一提示「需要修复」
            lv.isEmpty() -> getString(R.string.need_fix)
            else -> "$lv（${getString(R.string.need_fix)}）"
        }
        valZygiskStatus.text = when {
            !rootDone -> getString(R.string.lsposed_need_root)
            zv.isEmpty() -> getString(R.string.lsposed_not_ready)
            else -> "$zv（${getString(if (zygiskReady) R.string.feature_zygisk_loaded else R.string.need_soft_reboot)}）"
        }
        val canFix = rootDone && !lsposedActive
        btnFixLsposed.apply {
            isEnabled = canFix
            text = getString(when {
                lsposedActive -> R.string.lsposed_ready
                !rootDone -> R.string.lsposed_need_root
                else -> R.string.btn_fix_lsp
            })
            setTextColor(ContextCompat.getColor(this@MainActivity,
                if (canFix) R.color.primary_text else R.color.btn_disabled_text))
            background = ContextCompat.getDrawable(this@MainActivity,
                if (canFix) R.drawable.bg_btn_primary else R.drawable.bg_btn_disabled)
        }
        // 网络正常（默认网络存在且外网/DNS 通）时按钮置灰不可点；异常或默认网络缺失才可点
        val canNet = rootDone && !netFixing && !busy && !netHealthy
        btnFixNetwork.apply {
            isEnabled = canNet
            text = getString(when {
                netFixing -> R.string.net_fix_running
                rootDone && netHealthy -> R.string.net_ok_button
                else -> R.string.btn_fix_network
            })
            setTextColor(ContextCompat.getColor(this@MainActivity,
                if (canNet) R.color.primary_text else R.color.btn_disabled_text))
            background = ContextCompat.getDrawable(this@MainActivity,
                if (canNet) R.drawable.bg_btn_primary else R.drawable.bg_btn_disabled)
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
        if (busy || flowToken != 0L) {
            appendLog("IGNORED risk-confirm restart: flow already active")
            return
        }
        // 管理器列表为空时直接阻止执行，弹窗提示先安装 KernelSU / SukiSU 管理器
        if (!requireRootManager()) {
            appendLog("BLOCKED 未检测到 KSU/SukiSU 管理器，请先安装管理器")
            return
        }
        val passed = runCatching {
            var ok = false
            NativeGate.runGuarded(applicationInfo.sourceDir) { ok = true }
            ok
        }.getOrDefault(false)
        if (!passed) return

        // 电量门槛：大于 20% 才允许执行
        val battery = batteryLevel()
        if (battery in 0..20) {
            val msg = getString(R.string.low_battery)
            appendLog("BLOCKED $msg (battery=$battery)")
            toast(msg, Toast.LENGTH_SHORT)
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
        val myToken = synchronized(flowStartLock) {
            if (busy || flowToken != 0L || rootDone) {
                appendLog("IGNORED duplicate startFlow: busy=$busy tokenActive=${flowToken != 0L} rootDone=$rootDone")
                return
            }
            busy = true
            val token = flowToken + 1L
            flowToken = token
            token
        }
        val info = runCatching { RootEngine.deviceInfo() }.getOrNull()
        if (info == null || !info.supportedKernel) {
            synchronized(flowStartLock) {
                busy = false
                if (flowToken == myToken) flowToken = 0L
            }
            if (info == null) {
                appendLog("BLOCKED deviceInfo failed")
                return
            }
            appendLog("BLOCKED kernel mismatch, offsets would be invalid")
            return
        }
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
        appendLog("App: HAN Root ${appVersionString()}")
        appendLog("Model: ${info.model} | Board: ${android.os.Build.BOARD}")
        appendLog("System: ${info.systemVersion} (SDK ${android.os.Build.VERSION.SDK_INT})")
        appendLog("Kernel: ${info.kernel}")
        appendLog("Uptime: ${info.uptimeSec}s | Battery: ${batteryLevel()}%")

        var step = 0
        var raceStage = "stageA"
        // 仅真正走完 [7/7] DONE 分支才记为成功；不能只看 flowFailed（KO_NOT_LIVE / SU_VERIFIED=0
        // 分支不抛异常但并未成功，旧逻辑会把这种尝试误命名为「成功-PWN_SUCCESS」）。
        var logSuccess = false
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
                // 上次若在 3/7 被内核 panic 重启打断，输出上次 pwn_auto.log 尾部（重启前现场）
                runCatching { RootEngine.readPrevPwnLog() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { prev ->
                    appendLog("[pwn-prev] 上次 3/7 运行未正常结束（异常中断/内核重启），pwn_auto.log 尾部：")
                    prev.lineSequence().forEach { appendLog("[pwn-prev] $it") }
                }

                step = 2
                setPhase(1)
                appendLog("[2/7] 等待开机稳定（uptime>=180s，idle>=550 连续 3 次）")
                RootEngine.waitForIdle { appendLog(it) }
                appendLog("[2/7] OK")

                // 竞态提权（5.15.194 / 5.15.180 / 5.10 全走 143204 链）；6.1 测试链已移除。
                step = 3
                setPhase(2)
                // 若上一次在 3/7 竞态中内核 panic 重启，本次开跑前先从 pstore/ramoops 取回崩溃现场，
                // 否则重启会打断日志、永远拿不到 panic 点（AGI-AN00 5.10.252 多次 3/7 重启实证）。
                runCatching { RootEngine.dumpLastCrash() }.getOrNull()?.takeIf { it.isNotBlank() }?.let { crash ->
                    appendLog("[crash-before-3/7] 上次开机内核崩溃现场：\n${crash.take(2000)}")
                }
                // 5.10 有多个 GKI 构建，各自 143204 参数不同；pwnAsset 按完整构建串选 payload，
                // 日志标签直接用实际选中的名字，便于反馈时定位是哪个 5.10 构建。
                val pwnLabel = if (info.kernelMode == RootEngine.KernelMode.KSU_510)
                    "${info.pwnAsset}（143204）" else "pwn_stage"
                appendLog("[3/7] 竞态提权 $pwnLabel")
                // 统一全量扫描：payload 内部已把实机成功组合与 delay 前置。
                RootEngine.runExploit({ line ->
                    // 跟踪当前所处竞态阶段，供失败日志文件名标注 stageA / stageB
                    if (line.startsWith("Stage A 已完成")) raceStage = "stageB"
                    else if (line.startsWith("竞态已命中但")) raceStage = "stageA"
                    appendLog(line)
                    updateRaceProgress(line)
                }).getOrThrow()
                appendLog("[3/7] OK PWN_SUCCESS")
                // 上次若在 6/7 加载 ko 时整机重启，这里从 pstore/ramoops 取回崩溃关键行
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
                // 不因 unresolved 直接中止：MAG-AN00 等 5.15.194 内核的 commit_creds 由
                // __ksymtab_commit_creds 导出，内核 insmod 可自行解析 UND（10:05 实证
                // unresolved=1 仍 SU_VERIFIED=1）；真正拒载由 [6/7] 的 insmod.out /
                // insmod_dmesg.txt 快照实证判定，避免一刀切误杀本来能成功的机型。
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
                    managerPi?.packageName ?: "me.weishu.kernelsu"
                ).getOrThrow().trim()
                loaded.lineSequence().filter { it.isNotBlank() }.forEach { appendLog("[6/7] $it") }

                step = 7
                setPhase(6)
                appendLog("[7/7] 收尾：清理看门狗计数")
                val enforceSelinux = prefs.getString("selinux_mode", "enforcing") != "permissive"
                // 【2026-12-30】必须在切 Enforcing 之前（此时 pwn_stage 仍把 SELinux 放在
                // Permissive、App 还能执行 /system/bin/su）把 14444 守护从 u:r:ueventd:s0
                // 重建为 u:r:ksu:s0。否则一旦切回 Enforcing，untrusted_app 执行 su 会被
                // SELinux 拦（inaccessible or not found），后续 ensureKsuContextDaemon()
                // 与自愈脚本全部救不回 14444，反复出现 han_su 超时 / SHIZUKU_DOWN。
                if (RootEngine.lastLoadKoSuOk) {
                    appendLog("[7/7] 切 Enforcing 前重建 14444 守护为 ksu 域…")
                    runCatching { RootEngine.ensureKsuContextDaemon() }
                }
                RootEngine.postRootCleanup(enforceSelinux)
                    .onSuccess { out -> out.lineSequence().forEach { appendLog("[7/7] $it") } }
                    .onFailure { e -> appendLog("[7/7] 收尾失败（不影响 Root）：${e.message}") }
                // 【2027-01-01】ko Live + SU_VERIFIED=1 + [6/7] 同步 ksud 初始化即视为越狱成功：
                // ksu_check 只作诊断（late-load 重启管理器窗口内可能 mgr_pid=-1），
                // 不因诊断失败误判 Root 失败；收尾主动重启并跳转管理器刷新「工作中」。
                val ksuActivated = RootEngine.lastLoadKoSuOk
                if (ksuActivated) {
                    logSuccess = true
                    markRootDone()
                    appendLog("[7/7] 完成，KernelSU 越狱已激活，正在跳转到管理器给 HAN Root 授权")
                    appendLog("Verify: su -c id -> uid=0(root) context=u:r:ksu:s0")
                    appendLog("DONE")
                    // 【2026-12-24 更新】只需给 HAN Root 本体授权即可：本地 su 优先走 HAN Root 的
                    // KernelSU 授权（allowlist 权威判定兜底 magic mount 投影抖动），无需给 Shell 授权。
                    appendLog("[7/7] 检测 Root su 通道…")
                    // 异步探测，避免未授权时 su 超时阻塞主流程 thread 的 finally 收尾（日志改名/按钮恢复）。
                    // 必须容错：探测异常绝不能冒泡到外层 catch，否则会把已成功的 Root 误标 flowFailed。
                    thread {
                        // pwn_stage 拉起的 root_payload 是 u:r:ueventd:s0，Enforcing 下 shell 会卡死；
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
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) openRootManager()
                    }
                } else {
                    // 模块 Live 但 su 未就绪 / 管理器未激活：绝不假报已 Root
                    rootDone = false
                    failReason = if (!RootEngine.lastLoadKoSuOk)
                        "SU_VERIFIED=0：su 未就绪，未标记已 Root"
                    else
                        "KSU_ACTIVE=0：KernelSU 管理器未激活（首页仍显示未安装），未标记已 Root"
                    appendLog("[7/7] $failReason；请附本日志反馈，勿在同次开机重复叠跑提权")
                    runOnUiThread {
                        applyRootButtonState()
                        applyLsposedButtonState()
                    }
                }
            } catch (e: Throwable) {
                flowFailed = true
                // 【2026-12-20】失败锁按 boot_id 持久化：同一次开机内失败过就锁死，
                // 退出应用重开也绕不过去；完整重启（boot_id 变）才自动解锁。
                prefs.edit()
                    .putBoolean("flow_failed", true)
                    .putString("flow_failed_boot", RootEngine.bootId())
                    .apply()
                val reason = e.message?.takeIf { it.isNotBlank() }
                    ?: "竞态未命中，请重启后再试（${e.javaClass.simpleName}）"
                failReason = reason
                appendLog("FAILED at step $step/7: $reason")
                // 只有第 3 步竞态失败才提示“重启再试”；[5/7]/[6/7] 是确定性的符号修补/模块加载失败，
                // 旧文案会误导用户以为重启能解决（issue #5）。按步骤给出准确提示。
                appendLog(when (step) {
                    3 -> "竞态失败属正常，重启后再试；若持续第三步失败，请附日志反馈。"
                    5 -> "符号修补失败：[5/7] 未通过，未进入模块加载；与第 3 步竞态无关，请附日志反馈。"
                    6 -> "模块加载失败：[6/7] insmod 未成功；与第 3 步竞态无关，请勿反复重启重试，请附日志反馈。"
                    else -> "若反复失败，请附日志反馈。"
                })
                // 失败后若 14444 仍有 root shell，说明是此前成功留下的残留，
                // 避免用户把日志末尾的 uid=0(root) 误认为本次提权成功。
                if (runCatching { RootEngine.isRooted() }.getOrDefault(false)) {
                    appendLog("设备已有 Root 残留：本次失败不代表当前无 Root，日志末尾的 uid=0(root) 可能来自此前成功的 root_payload。")
                }
            } finally {
                // 所有 appendLog 已结束，此时按最终结果给本次尝试的日志改名。
                // 成功判定用 logSuccess（仅 DONE 分支置 true），不再用 !flowFailed。
                finalizeLogName(logSuccess, failReason, step, raceStage)
                synchronized(flowStartLock) {
                    busy = false
                    if (flowToken == myToken) flowToken = 0L
                }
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

    /** 日志开头打印的软件版本，如 1.0.7 (8) */
    private fun appVersionString(): String = try {
        val pi = packageManager.getPackageInfo(packageName, 0)
        "${pi.versionName} (${androidx.core.content.pm.PackageInfoCompat.getLongVersionCode(pi)})"
    } catch (_: Throwable) {
        "unknown"
    }

    /**
     * 切换到功能会话日志：App 被 zygote 重启杀掉后重开时，logFile 默认是内部 startup.log
     * （历史页/分享按钮都看不到）；点修复网络/修复 LSP 时改写到 logs/ 下独立文件，
     * 这样失败记录能被历史页列出并分享。
     */
    private fun switchToFeatureLog() {
        val existing = featureLogFile
        if (existing != null && existing.exists()) {
            logFile = existing
            shareTargetFile = existing
            return
        }
        val f = File(logDir(), "${logModel}-${SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())}-功能日志.txt")
        featureLogFile = f
        logFile = f
        shareTargetFile = f
        // 带上本次启动以来 startup.log 的尾部，保留触发前的上下文
        runCatching {
            val cur = File(filesDir, "startup.log")
            if (cur.exists() && cur.length() > 0) {
                f.appendText(cur.readText().takeLast(6000))
            }
        }
    }

    private fun appendLog(msg: String) {
        val line = "[${timeFmt.format(Date())}] $msg"
        synchronized(logLock) {
            logBuf.appendLine(line)
            // 【2026-12-25】逐行 fsync 落盘：整机在 6/7 insmod 等阶段突然重启/panic 时，
            // 页缓存里的日志尾部会丢失，导致下次启动只能看到很早的 [2/7] 并误标 step2-异常中断。
            try {
                java.io.FileOutputStream(logFile, true).use { out ->
                    out.write((line + "\n").toByteArray(Charsets.UTF_8))
                    out.flush()
                    out.fd.sync()
                }
            } catch (_: Exception) {}
        }
        runOnUiThread {
            if (!logUiPending) {
                logUiPending = true
                tipHandler.post(logUiRunnable)
            }
        }
    }

    /** 所有 Toast 统一走这里：强制压成一行并限制长度，避免长文案折行或看不完 */
    private fun toast(msg: String, duration: Int = Toast.LENGTH_SHORT) {
        val oneLine = msg.replace(Regex("\\s+"), " ").trim().take(24)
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
            val target = shareTargetFile ?: logFile
            val uri = FileProvider.getUriForFile(this, "$packageName.fileprovider", target)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_STREAM, uri)
                putExtra(Intent.EXTRA_SUBJECT, getString(R.string.log_share_subject) + " " + target.name)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            startActivity(Intent.createChooser(intent, getString(R.string.btn_share)))
        } catch (e: Exception) {
            appendLog(getString(R.string.log_share_fail))
        }
    }

    companion object {
        const val PAGE_ANIM_DURATION_MS = 360L
        /** 跨页越多给略长时长；FastOutSlowIn 缓起缓停，看着不晃眼 */
        fun pageAnimDuration(steps: Int): Long =
            (PAGE_ANIM_DURATION_MS + (steps - 1).coerceAtLeast(0) * 90).coerceAtMost(640).toLong()
    }
}
