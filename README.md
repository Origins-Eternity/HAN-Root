# HAN Root

[English](#english) | 中文

<a id="chinese"></a>

> 提权漏洞：CVE-2026-143204（UAR）。

一键在 5.15.194 / 5.15.180 / 5.10 内核的荣耀设备上取得临时 Root 并加载 KernelSU 的 Android 工具。已在荣耀 90 / 90 GT / 90 Pro、100 / 100 Pro、200、300、Magic4 / Magic4 Pro、Magic5 / Magic5 Pro、Magic V2、X60 GT 等机型上验证可用，见[兼容范围](#兼容范围)。

> 本项目为技术研究产物，仅供个人在自有设备上研究使用。请遵守当地法律与设备保修条款。

## 功能

- 一键获取 5.15.194 / 5.15.180 / 5.10 内核的临时 Root，完整重启后自动失效
- 自动检查运行环境与内核兼容性；未检测到 KSU / SukiSU 管理器时阻止执行并提示先安装
- 现场重定位并加载 KernelSU 模块，自动识别已安装管理器的 UAPI 版本（4/5/6/7）
- 独立内置 `han_su`：直连 `127.0.0.1:14444` root 守护，不依赖 KernelSU allowlist 或 Shizuku 服务
- 14444 守护自愈，软重启后自动恢复内置 su 通道
- Root 成功后清理 watchdog 计数，避免软重启被 rescue-party 抬成完整重启
- 显示执行进度，失败时停止并说明原因；每次尝试单独保存日志，可在历史页回看
- 修复 LSPosed：需要时先软重启重建 ZN 注入链，再拉起守护并重启 zygote
- 底部导航「功能」页：LSPosed / Zygisk 状态卡片与修复入口、网络状态卡片（接口 / 默认路由 / 连通性）与手动修复网络
- 设置页可切换 SELinux 模式（强制执行 / 宽容模式）与 KSU 管理器
- 启动时自动检查 GitHub 最新版本（设置页可关闭）

## 兼容范围

「已验证」指实机 `PWN_SUCCESS` → `kernelsu ... Live` → `su -c id` 返回 `uid=0(root)`；同内核机型的成功组合已前置。

| 适配机型 | 内核构建串 | 状态与备注 |
| --- | --- | --- |
| 荣耀 90（REA-AN00） | `5.10.236-android12-9-g3f22bda13048` | 已验证 |
| 荣耀 90 GT（MAG-AN00） | `5.15.194-android13-8-gd1cdcc28f0f7` | 已验证 |
| 荣耀 90 Pro（REP-AN00） | `5.10.236-android12-9-g3c84ac3cc469` | 已验证 |
| 荣耀 100（MAA-AN00） | `5.15.180-android13-8-g8a5665422aad` | 已验证 |
| 荣耀 100 Pro（MAA-AN10） | `5.15.194-android13-8-gd1cdcc28f0f7` | 已验证 |
| 荣耀 200（ELI-AN00） | `5.15.194-android13-8-gd1cdcc28f0f7` / `5.15.180-android13-8-ge5d92b9375d9` | 已验证 |
| 荣耀 300（AMM-AN00） | `5.15.194-android13-8-gef70c8ac1ab0` | 已验证 |
| 荣耀 Magic V2（VER-AN10） | `5.15.180-android13-8-g1c54d617912d` / `5.15.180-android13-8-gb5b2f2620acb` | 已验证 |
| 荣耀 Magic4（LGE-AN00） | `5.10.236-android12-9-g49e82b2e0691` | 已验证（感谢 [@fall2wish](https://github.com/fall2wish) 的 [PR #6](https://github.com/Origins-Eternity/HAN-Root/pull/6)） |
| 荣耀 Magic4 Pro（LGE-AN10） | `5.10.236-android12-9-g773c3853c0d1` | 已验证 |
| 荣耀 Magic5（PGT-AN00） | `5.15.194-android13-8-gd1cdcc28f0f7` | 已验证 |
| 荣耀 Magic5 Pro（PGT-AN10） | `5.15.194-android13-8-gd1cdcc28f0f7` | 已验证 |
| 荣耀 Power（DVD-AN80） | `5.15.194-android13-8-gfdd1bccc32be` | 待实机验证（参数表已标定） |
| 荣耀 X60 GT（AGI-AN00） | `5.10.252-g240cf8782771` / `5.10.236-gfb0096ef85d2` | 已验证（10.0.0.200 / 10.0.0.175；10.0.0.177 的 `gb1d3fc1f325e` 未标定） |

说明：

- 竞态提权属概率命中，没有“一组参数必成”的保证。流程使用 `REBIRTH_SCAN=1 REBIRTH_TIMING=1` 全量扫描（32 组 CPU × 多档 delay × 8 组 lead/qlag），已验证成功的组合与 delay 前置；荣耀 X60 GT（AGI-AN00，`g240cf8782771`）首轮沿用 12-26 成功相位 `KP_BEHIND_SIZE=512 / prefill=2048 / groom=20ms`，Stage A 命中后异常中断时仅轮换 `behind` 档位。失败后按机型轮换参数相位自动有限次重试。
- 已成功案例命中的组合包括 `old=2 morph=3 v=6 q=4`、`old=0 morph=1 v=4 q=7`、`old=0 morph=7 v=5 q=4`、`old=3 morph=4 v=6 q=5` 与 `old=1 morph=5 v=4 q=6`，但同一机型不同次运行命中的 delay/时序并不相同。

## 使用

1. 安装 KSU / SukiSU 管理器，并安装启动 Shizuku、授权 HAN Root（首次一键 Root 需要 Shizuku 启动 payload）。
2. 打开 App，确认内核兼容且电量大于 20%；若管理器列表为空，按弹窗提示先安装管理器。
3. 点击「一键 Root」，阅读风险提示并手动确认。
4. 等待流程完成。App 会在加载 ko 前自动识别管理器 UAPI 并调整上报值，无需手动换包；成功后自动把 14444 守护重建为 `u:r:ksu:s0`，内置 `han_su` 优先可用。如需使用 KernelSU su / 管理器授权，可在管理器中给 HAN Root 本体或 Shell 授权（非必需）。
5. 验证：App 内置 su 或 `su -c id` 应返回 `uid=0(root)`。

临时 Root 在完整重启后失效，需要重新执行。

## 启用 LSPosed

按上面的步骤取得临时 Root 后，再操作 LSPosed：

1. 打开 KernelSU / SukiSU Nova 管理器，在模块或设置里**关闭或卸载内置 Zygisk（NyaZygisk）**。它和独立 Zygisksu 同时开启时，手机可能会完整重启并丢失 Root。
2. 确认独立 Zygisksu / ZygiskNext 已启用，LSPosed（Zygisk 版）模块也已启用。刚改过的话，先用管理器里的软重启让设置生效。
3. 在「功能」页点「修复 LSP」（卡片显示 LSPosed 与 Zygisk 状态）。修复全程内置 `han_su` 优先，不需要先给 HAN Root 授权或开着 Shizuku；期间可能短暂黑屏或断开连接，属正常现象，等手机自己恢复即可。
4. 恢复后回到 App，按钮显示「LSPOSED 已就绪」且不能点击，说明已经成功；也可以打开 LSPosed 管理器确认模块列表正常。

如果提示「需要先软重启」，按提示软重启一次再回来点修复；如果提示 `SHIZUKU_DOWN`（内置 su 守护未就绪），先跑一次一键 Root 或重启 Shizuku 服务后重试；仍失败的话附日志反馈。

注意：完整重启后临时 Root 和 LSPosed 都会失效，需要重新一键 Root 并按本节重新启用。

## 构建

```bash
git clone https://github.com/Origins-Eternity/HAN-Root.git
cd HAN-Root
./gradlew assembleDebug
```

Debug APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

需要 Android SDK 35 与 JDK 17；Windows 下可在 `local.properties` 中设置 `sdk.dir`（该文件已被忽略）。

工程使用 Gradle 8.9 / AGP 8.5.2 / Kotlin 2.0.20 / Shizuku API 13.1.5。
`applicationId` 为 `com.sunday.hanroot`，`versionName` 为 `1.0.8`。

## Release 签名

复制 `keystore.properties.example` 为 `keystore.properties`，填入自己的 keystore 路径、别名与密码：

```properties
storeFile=C:/path/to/han-root-release.jks
storePassword=CHANGE_ME
keyAlias=han-root
keyPassword=CHANGE_ME
```

然后执行：

```bash
bash build-gate.sh
```

> 正式包请使用 `build-gate.sh`，不要直接用 `./gradlew assembleRelease`。脚本会按项目既定流程完成两遍构建并产出正式包。
> 脚本需要 NDK 与 Python；可通过 `ANDROID_NDK_HOME` 指定 NDK 路径。

产物位于 `app/build/outputs/apk/release/app-release.apk`。
`keystore.properties` 与 `*.jks` 已加入 `.gitignore`，请勿提交真实密钥或密码。

## 工程结构

```
HAN-Root/
├── app/src/main/
│   ├── java/com/sunday/hanroot/
│   │   ├── MainActivity.kt     # UI、流程编排、弹窗、日志
│   │   ├── RootEngine.kt       # 内置 han_su / Shizuku 执行、提权、patch、insmod
│   │   └── AboutActivity.kt
│   ├── cpp/                    # native 辅助模块
│   ├── jniLibs/arm64-v8a/      # 预编译 native 库
│   ├── c/ko_patch.c            # ELF64 符号重定位工具源码
│   ├── res/                    # 布局、主题、图标
│   └── assets/bin/             # arm64 原生程序与 KernelSU ko
├── build-gate.sh               # 正式包构建脚本
├── art/ic_launcher_1024.png    # 启动图标高清源图
├── NOTICE.md                   # 第三方组件与许可证说明
└── keystore.properties.example # Release 签名配置模板
```

## 许可证

Apache License 2.0，见 [LICENSE](LICENSE)。
内置的 KernelSU ko 按 GPL-2.0 使用，第三方组件说明见 [NOTICE.md](NOTICE.md)。

## 致谢

- UAR / CVE-2026-143204 — 提权原语，上游公开漏洞
- [GhostLock](https://github.com/search?q=GhostLock+Android+root)（YuKongA/ghostlock-app，Apache-2.0）— 方法论参考，洞未采用
- [Sakuramoe233/magic5-one-click-root](https://github.com/Sakuramoe233/magic5-one-click-root) — 决定性：提供 ko、BTF 对齐与踩坑文档
- [BakaSU / ReSukiSU](https://github.com/Baka-SU/BakaSU) — ko 源码基线
- [KernelSU](https://github.com/tiann/KernelSU)（GPL-3.0）— root 方案源头
- [SukiSU-Ultra / SukiSU Nova](https://github.com/SukiSU-Ultra/SukiSU-Ultra) — 最终管理器（uapi6）
- [HOneClick](https://github.com/search?q=HOneClick) — 符号重定位算法参考

---

<a id="english"></a>

# HAN Root

English | [中文](#chinese)

> Privilege escalation vulnerability: CVE-2026-143204 (UAR).

A one-click Android tool to obtain temporary root on Honor devices running 5.15.194 / 5.15.180 / 5.10 kernels and load KernelSU. Verified on Honor 90 / 90 GT / 90 Pro, 100 / 100 Pro, 200, 300, Magic4 / Magic4 Pro, Magic5 / Magic5 Pro, Magic V2, X60 GT and more — see [Compatibility](#compatibility).

> This project is a technical research artifact intended only for personal use on your own devices. Please comply with local laws and your device's warranty terms.

## Features

- One-click temporary root on 5.15.194 / 5.15.180 / 5.10 kernels; automatically lost after a full reboot
- Checks the runtime environment and kernel compatibility; blocks execution and prompts you to install a KSU / SukiSU manager if none is detected
- Relocates and loads the KernelSU kernel module on the fly, auto-detecting the installed manager's UAPI version (4/5/6/7)
- Built-in standalone `han_su`: connects directly to the `127.0.0.1:14444` root daemon, independent of the KernelSU allowlist or Shizuku
- Self-healing 14444 daemon that restores the built-in su channel after a soft reboot
- Clears the watchdog counter after success so rescue-party does not escalate a soft reboot into a full reboot
- Displays progress, stops with a reason on failure; each attempt saves its own log, viewable in the history page
- Fixes LSPosed: when needed, soft-reboots to rebuild the ZN injection chain, then starts the daemon and restarts zygote
- "Features" tab (bottom navigation): LSPosed / Zygisk status card with fix entry, network status card (interface / default route / connectivity) and manual network repair
- Settings page to switch SELinux mode (Enforcing / Permissive) and the KSU manager
- Checks GitHub for the latest version on startup (can be disabled in Settings)

## Compatibility

"Verified" means a real device passed `PWN_SUCCESS` → `kernelsu ... Live` → `su -c id` returning `uid=0(root)`; working combinations for devices with the same kernel are prioritized.

| Device | Kernel build string | Status & notes |
| --- | --- | --- |
| Honor 90 (REA-AN00) | `5.10.236-android12-9-g3f22bda13048` | Verified |
| Honor 90 GT (MAG-AN00) | `5.15.194-android13-8-gd1cdcc28f0f7` | Verified |
| Honor 90 Pro (REP-AN00) | `5.10.236-android12-9-g3c84ac3cc469` | Verified |
| Honor 100 (MAA-AN00) | `5.15.180-android13-8-g8a5665422aad` | Verified |
| Honor 100 Pro (MAA-AN10) | `5.15.194-android13-8-gd1cdcc28f0f7` | Verified |
| Honor 200 (ELI-AN00) | `5.15.194-android13-8-gd1cdcc28f0f7` / `5.15.180-android13-8-ge5d92b9375d9` | Verified |
| Honor 300 (AMM-AN00) | `5.15.194-android13-8-gef70c8ac1ab0` | Verified |
| Honor Magic V2 (VER-AN10) | `5.15.180-android13-8-g1c54d617912d` / `5.15.180-android13-8-gb5b2f2620acb` | Verified |
| Honor Magic4 (LGE-AN00) | `5.10.236-android12-9-g49e82b2e0691` | Verified (thanks to [@fall2wish](https://github.com/fall2wish) for [PR #6](https://github.com/Origins-Eternity/HAN-Root/pull/6)) |
| Honor Magic4 Pro (LGE-AN10) | `5.10.236-android12-9-g773c3853c0d1` | Verified |
| Honor Magic5 (PGT-AN00) | `5.15.194-android13-8-gd1cdcc28f0f7` | Verified |
| Honor Magic5 Pro (PGT-AN10) | `5.15.194-android13-8-gd1cdcc28f0f7` | Verified |
| Honor Power (DVD-AN80) | `5.15.194-android13-8-gfdd1bccc32be` | Pending on-device verification (parameter table calibrated) |
| Honor X60 GT (AGI-AN00) | `5.10.252-g240cf8782771` / `5.10.236-gfb0096ef85d2` | Verified (10.0.0.200 / 10.0.0.175; `gb1d3fc1f325e` of 10.0.0.177 is not calibrated) |

Notes:

- Race-based privilege escalation is probabilistic; there is no guarantee that any single parameter set always succeeds. The flow uses `REBIRTH_SCAN=1 REBIRTH_TIMING=1` full scanning (32 CPU groups × multiple delay steps × 8 lead/qlag groups), with previously verified combinations and delays prioritized. For Honor X60 GT (AGI-AN00, `g240cf8782771`), the first round reuses the 12-26 winning phase `KP_BEHIND_SIZE=512 / prefill=2048 / groom=20ms`; if Stage A hits but aborts unexpectedly, only the `behind` step is rotated. On failure, parameter phases are rotated per device for a limited number of automatic retries.
- Winning combinations seen so far include `old=2 morph=3 v=6 q=4`, `old=0 morph=1 v=4 q=7`, `old=0 morph=7 v=5 q=4`, `old=3 morph=4 v=6 q=5`, and `old=1 morph=5 v=4 q=6`, but the delay/timing that hits varies between runs even on the same device.

## Usage

1. Install a KSU / SukiSU manager, install and start Shizuku, and grant permission to HAN Root (the first one-click Root needs Shizuku to launch the payload).
2. Open the app, confirm kernel compatibility and battery level above 20%; if the manager list is empty, install a manager following the dialog.
3. Tap "One-click Root", read the risk notice, and confirm manually.
4. Wait for the flow to finish. The app detects the manager's UAPI before loading the ko and adjusts the reported value automatically — no manual package swapping is needed. On success it rebuilds the 14444 daemon as `u:r:ksu:s0` so the built-in `han_su` takes priority. To use KernelSU su / manager authorization, optionally grant root to HAN Root itself or Shell in the manager.
5. Verify: the built-in su or `su -c id` should return `uid=0(root)`.

Temporary root is lost after a full reboot and needs to be obtained again.

## Enabling LSPosed

After obtaining temporary root as above:

1. Open your KernelSU / SukiSU Nova manager and **disable or uninstall the built-in Zygisk (NyaZygisk)** under modules or settings. Leaving it enabled alongside the standalone ZygiskSU can cause a full reboot and loss of root.
2. Make sure standalone ZygiskSU / ZygiskNext and the Zygisk version of the LSPosed module are enabled. If you just changed them, soft-reboot from the manager first to apply.
3. On the "Features" tab, tap "Fix LSP" (the card shows LSPosed and Zygisk status). The whole process prioritizes the built-in `han_su`, so no prior root grant to HAN Root or running Shizuku is needed. A brief black screen or disconnection is normal — wait for the device to recover on its own.
4. Back in the app, the button showing "LSPOSED READY" (disabled) means success; you can also open the LSPosed manager to confirm the module list loads normally.

If prompted "soft reboot required", soft-reboot once as instructed and tap Fix again. If you see `SHIZUKU_DOWN` (built-in su daemon not ready), run one-click Root once or restart the Shizuku service and retry. If it still fails, please attach the logs when reporting.

Note: a full reboot clears both temporary root and LSPosed; you need to run one-click Root again and re-enable LSPosed as described above.

## Building

```bash
git clone https://github.com/Origins-Eternity/HAN-Root.git
cd HAN-Root
./gradlew assembleDebug
```

The debug APK is at `app/build/outputs/apk/debug/app-debug.apk`.

Requires Android SDK 35 and JDK 17; on Windows set `sdk.dir` in `local.properties` (this file is gitignored).

The project uses Gradle 8.9 / AGP 8.5.2 / Kotlin 2.0.20 / Shizuku API 13.1.5.
`applicationId` is `com.sunday.hanroot`, `versionName` is `1.0.8`.

## Release signing

Copy `keystore.properties.example` to `keystore.properties` and fill in your own keystore path, alias and passwords:

```properties
storeFile=C:/path/to/han-root-release.jks
storePassword=CHANGE_ME
keyAlias=han-root
keyPassword=CHANGE_ME
```

Then run:

```bash
bash build-gate.sh
```

> Always use `build-gate.sh` for release builds, not `./gradlew assembleRelease`. The script runs the two-pass build required by this project and produces the final package.
> The script requires the NDK and Python; `ANDROID_NDK_HOME` can be used to specify the NDK path.

The output is at `app/build/outputs/apk/release/app-release.apk`.
`keystore.properties` and `*.jks` are in `.gitignore` — never commit real keys or passwords.

## Project structure

```
HAN-Root/
├── app/src/main/
│   ├── java/com/sunday/hanroot/
│   │   ├── MainActivity.kt     # UI, flow orchestration, dialogs, logs
│   │   ├── RootEngine.kt       # built-in han_su / Shizuku exec, privilege escalation, patch, insmod
│   │   └── AboutActivity.kt
│   ├── cpp/                    # native helper modules
│   ├── jniLibs/arm64-v8a/      # prebuilt native libraries
│   ├── c/ko_patch.c            # ELF64 symbol relocation tool source
│   ├── res/                    # layouts, themes, icons
│   └── assets/bin/             # arm64 native binaries and KernelSU ko
├── build-gate.sh               # release build script
├── art/ic_launcher_1024.png    # high-res launcher icon source
├── NOTICE.md                   # third-party components and licenses
└── keystore.properties.example # release signing config template
```

## License

Apache License 2.0, see [LICENSE](LICENSE).
The bundled KernelSU ko is used under GPL-2.0; see [NOTICE.md](NOTICE.md) for third-party components.

## Acknowledgements

- UAR / CVE-2026-143204 — privilege escalation primitive, upstream public vulnerability
- [GhostLock](https://github.com/search?q=GhostLock+Android+root) (YuKongA/ghostlock-app, Apache-2.0) — methodology reference, exploit not adopted
- [Sakuramoe233/magic5-one-click-root](https://github.com/Sakuramoe233/magic5-one-click-root) — decisive: provided the ko, BTF alignment and troubleshooting notes
- [BakaSU / ReSukiSU](https://github.com/Baka-SU/BakaSU) — ko source baseline
- [KernelSU](https://github.com/tiann/KernelSU) (GPL-3.0) — origin of the root solution
- [SukiSU-Ultra / SukiSU Nova](https://github.com/SukiSU-Ultra/SukiSU-Ultra) — final manager (uapi6)
- [HOneClick](https://github.com/search?q=HOneClick) — symbol relocation algorithm reference
