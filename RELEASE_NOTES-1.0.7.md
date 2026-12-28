# HAN Root v1.0.7 更新说明

相对 v1.0.6，v1.0.7 主要更新独立内置 su、5.10 竞态提权与 KernelSU 模块适配、LSPosed 修复与软重启交互、电源命令可靠性。适配机型与内核构建串以 README 表格为准。

## 内置 Root 通道

- 新增独立 `han_su` 客户端（`assets/bin/han_su`）：直连 `127.0.0.1:14444` root 守护，执行前自动切 `u:r:ksu:s0`，读到 `__HAN_SU_RC__` 退出码标记即返回，不依赖 KernelSU `su_compat` / allowlist 或 Shizuku 服务。
- 三通道动态降级：`han_su` → Shizuku su（`allow_shell=1`）→ App 本地 su；记住上次成功通道，失效秒级切换并带失败短缓存。
- 14444 守护掉线时自动复活：借任一可用 su 通道重新拉起 `root_payload --serve`，恢复后后续命令全部回到内置 `han_su`，软重启后无需重启 Shizuku 或给 App 授权即可继续使用。
- `clearWatchdog()` / LSP 修复链路统一走内置 su 优先，读取 allowlist 的 `nc` 加 `-q 1 -w 2` 消除 8 秒空等；点击「修复 LSPosed」立即显示反馈。
- 内置 `han_su` 与 LSP 按钮状态判定统一改为 `han_su` 优先：不再因 allowlist 未授权或 Shizuku 停用而在 LSPosed 已连接时误显示「修复 LSPosed」。
- 修复 `han_su` 连接与后台命令：socket 超时选项移到 `connect()` 之后（解决 App UID 连接 14444 报 EINPROGRESS），命令标记改用换行拼接（解决 `&` 结尾产生 `&; echo` 语法错误），软重启严格判定 su 成功。

## 新增兼容与 5.10 竞态提权

- 新增已验证机型：REA-AN00（荣耀 90）、AGI-AN00（荣耀 X60 GT）、ELI-AN00（荣耀 200）、MAA-AN10（荣耀 100 Pro）、PGT-AN00（荣耀 Magic5）、PGT-AN10（荣耀 Magic5 Pro）。
- 新增 5.10 专用参数表：AGI-AN00、REA-AN00，并为 REA-AN00 配套专用 KernelSU ko。
- X60 GT：Stage B 围绕 Stage A 获胜几何循环热组合，全局端口序号，`behind` 尺寸轮换至 kmalloc-2k，预写 `sk+0x100` 触发 `cap_effective` 下溢。
- QUARANTINE 时不再调用 `reboot`，改为打印诊断并自动重试；5.15 机型重试时轮换 `REBIRTH_DELAYS` 命中邻域，重试上限提高。
- 荣耀 X50（ALI-AN00）、荣耀畅玩 60 Plus（ALT-AN00）实机验证仅存在 `rmem=1344` 假阳性门限、零次真正悬挂释放，当前提权原语无法利用，已从兼容范围移除并拦截，不再尝试。

## KernelSU 模块

- 5.10 内核改用官方 KernelSU v3.3.2 LKM ko；`ko_patch` 支持隐藏 `commit_creds` 的锚点 slide 回退解析。
- `ko_patch` 支持任意长度 vermagic：放不下时重建 `.modinfo` 并更新 ELF 节表，解决 X60 GT / X50 等 77 字符 vermagic 导致的 `vermagic too long` → `[6/7]` insmod 失败。
- insmod 后改由本地 shizuku shell 验证模块与 su，不再依赖可能已卡死的 14444 通道，避免已 Root 却误报 step6 异常中断；移除未使用的 `ksu-332-android13-510.ko`。

## LSPosed 修复与电源

- 不再在已启动系统上 live 执行 ZN `post-fs-data.sh`（会触发内核硬重启），改为只读检测；未注入时弹「需要先软重启」确认框，保留临时 Root 重建注入链，回来再点修复。
- 电源菜单恢复「软重启」按钮（含 WiFi 风险提示与确认弹窗）；完整重启改以 `/system/bin/reboot` 为主并核对生效，解决部分 MagicOS 上 `setprop sys.powerctl` 静默空操作导致的「点确定不重启」。
- 移除修复 LSPosed 的旧 allowlist 授权前置门；Shizuku 服务 binder 失效时明确提示重启 Shizuku 服务，不再误导为 Root 授权问题。
- 全程严格 Enforcing，不使用 `setenforce 0` 回退。

## 界面

- 设置页新增手动选择 KernelSU ko 与管理器；管理器列表为空时阻止执行并弹窗提示先安装管理器。
- 点击「修复 LSPosed」即时反馈，不再等待授权检测完成，也不再被 WiFi 或授权弹窗阻断。

## 使用注意

- 首次 Root 前仍需安装并授权 Shizuku；Root 成功后可在管理器中给 HAN Root 本体授权 Root（使用内置 `han_su` 时非必需）。
- 完整重启后临时 Root 会失效，需要重新执行一键 Root；软重启保留临时 Root。
- 竞态命中属概率事件，首次失败可重启设备后重试。

## 12-27 收口（AGI-AN00 / X60 GT 自动重启）

- 首轮 `KP_BEHIND_SIZE` 恢复 `2048B`（12/26 13:27 唯一 `PWN_SUCCESS` 当时 payload 编译期固定 2048B）；此前 `512B` 全量扫描零命中。
- 12/26 11:02 与 12/27 11:43 两次整机自动重启均精确停在 `delay=44 lead=0 qlag=0`，已从 240cf 扫描表通过 `REBIRTH_DELAYS` 剔除 `44us` 档，并把唯一成功档 `60us` 前置，降低 X60 GT 扫描期自动重启概率。
- 清理 README 中已移除的「竞速模式」过时描述，与实际扫描策略保持一致。
- 12:00 真机验证新包已不再触发扫描期自动重启；同时发现 11:30 重编 `pwn_stage_240cf` 时漏带 `-DKP_STAGE_B_RESTART_SCAN`，导致 Stage A 命中后 Stage B 仅试一次即 `PWN_FAILED`。已补齐该宏重编（保留 `-DKP_BEHIND_SWEEP -DPHONE_SAFE` 与 2048B 默认 behind），恢复 Stage B 失败后热组合池重扫（最多 48 次 miss）。
- 12:11 真机连续两轮扫描（2048B → 1024B）均无自动重启；首轮 2048B 真命中 `RACEPOST rmem=0 root=1` 但 `STAGEA_INVALID recv=2047 raw=0x0`，切到 1024B 重试后 2038 次门限采样零真命中。X60 GT 的 QUARANTINE 自动重试改为前 4 相位保持 2048B，重试上限 2 → 4。
- 按 12/26 13:27 唯一 `PWN_SUCCESS` 实证参数复现扫描顺序：Stage A 前置 `delay=84 / lead=2000 / qlag=0`（放在 delay 表 index=3 与 `timing_table[3]` 精确配对），Stage B 热池 slot0 直接复现 `delay=60 / lead=0 / qlag=500`，均为几何 `old=0 morph=1 v=4 q=7`；保留 2048B behind 与 `44us` 剔除，并移除 240cf payload 不识别的 `REBIRTH_PREFILL_PLAIN` / `REBIRTH_GROOM_WAIT_MS` 无效参数。
- 12:44 另一构建版本实际 `PWN_SUCCESS`（旧 step6 14444 卡死导致日志显示失败）：首轮 `512/2560/40` 读回 `'B'` 哨兵，自动重试相位 1 用 `KP_BEHIND_SIZE=1024 REBIRTH_PREFILL_PLAIN=2304 REBIRTH_GROOM_WAIT_MS=25` 命中，Stage B `STEP attempt=11 delay=104 cpus 0/1/4/7 lead=0 qlag=500`。已将 `REBIRTH_PREFILL_PLAIN` / `REBIRTH_GROOM_WAIT_MS`（含 `STEP STAGEA_OPTS`）正式移植进仓库 240cf payload，AGI 首轮直接采用该成功相位，同时保留原生 40 项 delay 表去掉 `44us` 并让 index=14 保持 `104`。

## 12-27 15:00 收口（MAG-AN00 内置 su 守护 / 修复 LSP / 软重启）

- 14:59 MAG-AN00 `PWN_SUCCESS` 后 `[6/7]` insmod（含 `sleep 2 + sleep 3`）与 `[7/7]` Enforcing 恢复（含 `sleep 1 + ping`）被 `han_su` 2 秒接收超时腰斩，客户端提前 close 导致服务端持久 shell 排队，后续连 `id` 都报 `no response`；`han_su.c` 将 `SO_RCVTIMEO` 放宽到 10 秒（读到 `__HAN_SU_RC__` 仍立即返回，短命令延迟不变）。
- 14444 守护重建原用 `pkill -x`（SIGTERM）杀不掉卡死的 `u:r:ueventd:s0` 实例，新 `root_payload` bind 失败却因 `su -c` 返回 0 被误判成功；改为 `pkill -9 -x` + 等待端口释放 + 实测 `han_su id` 验证，失败再强杀重试，并加 `synchronized` 防止 DONE 收尾与 reviveHanSu 并发互杀。
- 软重启前记录守护重建结果；`ksud soft-reboot` 返回后核对 `sys.boot_completed`，MagicOS 上静默空操作时自动兜底 `setprop sys.powerctl soft-reboot`，仍无效则明确报错而非「点了没反应」。
- 15:10 MAG-AN00 实测「软重启变硬重启」根因：`znctl status` 已报 `failed to connect to server` + `err:❌ User requested to exit!`（Zygisk Next 守护已退出），此时 `ksud soft-reboot` 会执行 ZN 的 `emulated-soft-reboot.sh`（`zygiskd exit`）再 `stop/waitsys/start` 且跳过模块脚本，卡在等待 boot complete 后升级为完整重启、丢失临时 Root ko。16:25 真机实测 `setprop sys.powerctl soft-reboot` 为静默空操作（exit=0、`boot_id`/`uptime` 均不变），故不再尝试原生探测以省去延迟。
- 16:36 真机区分「卸载 ZN 模块」与「ZN 守护已退出」两种状态：模块已卸载时没有 `emulated-soft-reboot.sh`，`ksud soft-reboot` 是正常 userspace 软重启（实证 24s 完成、`boot_id` 不变、ko 保留），必须放行；仅当模块仍在且守护已退出（`User requested to exit` / `failed to connect` / `not running`）时才抛 `SOFT_REBOOT_UNSUPPORTED` 弹窗拦截提示卸载重装 Zygisk Next。同时移除「ksud 下发后 App 仍存活即判未生效」的误报逻辑（framework stop/start 窗口内 App 可能短暂存活，曾导致弹窗拦截与设备实际已软重启同时发生）。
- 22:35 MAG-AN00 收尾 14444 重建两次失败（`HAN_SU_REBUILD_RETRY`）：`setenforce 1` 自检打断旧会话后，`pwn_stage` 经 ptrace 拉起的旧守护 comm 可能不是 `root_payload`，单靠 `pkill -9 -x` 杀不掉、仍占着 14444。重建清理追加 cmdline 匹配 `pkill -9 -f '[r]oot_payload --serve'` 并把新守护 stderr 留档到 `/data/local/tmp/han_daemon_launch.log`；探测失败时打印 `HAN_SU_REBUILD_PROBE_FAIL`（此前 3s 超时静默无日志）。

## 12-28 收口（Magic4 Pro / LGE-AN10）

- 荣耀 Magic4 Pro（LGE-AN10，`5.10.236-android12-9-g773c3853c0d1`，Android 15）实机 `PWN_SUCCESS`：`pwn_stage_510` 通用 143204 链，Stage A `attempt=28 delay=56 cpus old=0 morph=1 v=4 q=7 lead=5000 qlag=0`，3 秒后 Stage B 命中；KO 用 `ksu-rea-g3f22bda.ko`（`patched=227`、`uapi_patched=1 uapi=7`、`kernelsu ... Live`、`SU_VERIFIED=1`）。
- `koAsset` 将 `g773c3853c0d1` 纳入 REA ko 自动分流（此前需手动选择 `ksu-rea-g3f22bda.ko`，默认会选未在该机验证的 `ksu-332-android12-510.ko`）；README 兼容表新增 Magic4 Pro 已验证行。
