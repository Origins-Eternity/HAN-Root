# HAN Root

[English](README_EN.md) | 中文

> 提权漏洞：[CVE-2026-143204（UAR）](https://github.com/V4bel/UAR)。

一键在 5.15.194 / 5.15.180 / 5.10 内核的荣耀设备上取得临时 Root 并加载 KernelSU 的 Android 工具。已在荣耀 90 / 90 GT / 90 Pro、100 / 100 Pro、200、300、Magic4 / Magic4 Pro、Magic5 / Magic5 Pro、Magic V2、X60 GT 等机型上验证可用，见[兼容范围](#兼容范围)。

> 本项目为技术研究产物，仅供个人在自有设备上研究使用。请遵守当地法律与设备保修条款。

## 功能

- 一键获取 5.15.194 / 5.15.180 / 5.10 内核的临时 Root，完整重启后自动失效
- 自动检查运行环境与内核兼容性；未检测到受支持的管理器时阻止执行并提示先安装（见[管理器适配](#管理器适配)）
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
| 荣耀 100（MAA-AN00） | `5.15.194-android13-8-gd1cdcc28f0f7` / `5.15.180-android13-8-g8a5665422aad` | 已验证（11.0.0.125 / 10.0.0.175） |
| 荣耀 100 Pro（MAA-AN10） | `5.15.194-android13-8-gd1cdcc28f0f7` | 已验证 |
| 荣耀 200（ELI-AN00） | `5.15.194-android13-8-gd1cdcc28f0f7` / `5.15.180-android13-8-ge5d92b9375d9` | 已验证（11.0.0.125 / 10.0.0.175） |
| 荣耀 300（AMM-AN00） | `5.15.194-android13-8-gef70c8ac1ab0` | 已验证 |
| 荣耀 Magic V2（VER-AN10） | `5.15.180-android13-8-g1c54d617912d` | 已验证 |
| 荣耀 Magic4（LGE-AN00） | `5.10.236-android12-9-g49e82b2e0691` | 已验证（感谢 [@fall2wish](https://github.com/fall2wish) 的 [PR #6](https://github.com/Origins-Eternity/HAN-Root/pull/6)） |
| 荣耀 Magic4 Pro（LGE-AN10） | `5.10.236-android12-9-g773c3853c0d1` | 已验证 |
| 荣耀 Magic5（PGT-AN00） | `5.15.194-android13-8-gd1cdcc28f0f7` | 已验证 |
| 荣耀 Magic5 Pro（PGT-AN10） | `5.15.194-android13-8-gd1cdcc28f0f7` / `5.15.180-android13-8-g1c54d617912d` | 已验证（11.0.0.125 / 10.0.0.175） |
| 荣耀 X60 GT（AGI-AN00） | `5.10.252-g240cf8782771` / `5.10.236-gfb0096ef85d2` | 已验证（10.0.0.200 / 10.0.0.175） |

说明：

- 竞态提权属概率命中，没有“一组参数必成”的保证。流程使用 `REBIRTH_SCAN=1 REBIRTH_TIMING=1` 全量扫描（32 组 CPU × 多档 delay × 8 组 lead/qlag），已验证成功的组合与 delay 前置；荣耀 X60 GT（AGI-AN00，`g240cf8782771`）首轮沿用 12-26 成功相位 `KP_BEHIND_SIZE=512 / prefill=2048 / groom=20ms`，Stage A 命中后异常中断时仅轮换 `behind` 档位。失败后按机型轮换参数相位自动有限次重试。
- 已成功案例命中的组合包括 `old=2 morph=3 v=6 q=4`、`old=0 morph=1 v=4 q=7`、`old=0 morph=7 v=5 q=4`、`old=3 morph=4 v=6 q=5` 与 `old=1 morph=5 v=4 q=6`，但同一机型不同次运行命中的 delay/时序并不相同。

## 管理器适配

加载 ko 前会自动识别已安装管理器的 UAPI（4/5/6/7）并重定位符号、调整上报值；成功后会校验 ksud 分支并按需注册动态管理器证书/UID，无需手动换包。

| 管理器 | 包名 | 说明 |
| --- | --- | --- |
| [KernelSU](https://github.com/tiann/KernelSU)（官方） | `me.weishu.kernelsu` | UAPI 按版本识别；使用 `ksud manager add` 注册 |
| [SukiSU Ultra](https://github.com/SukiSU-Ultra/SukiSU-Ultra) | `com.sukisu.ultra`、`com.sukisu.ultra.pr` | UAPI 6/7 |
| [SukiSU Nova](https://github.com/SukiSU-Nova/SukiSU-Nova) | `com.sukisu.nova`、`com.sukisu.nova.pr`、`me.weishu.kernelsu.nova` | UAPI 6/7；支持第三方主题/重签名证书动态注册 |
| [KernelSU-Next](https://github.com/KernelSU-Next/KernelSU-Next) | `com.rifsxd.ksunext`、`me.weishu.kernelsu.next` | UAPI 按版本识别 |
| [BakaSU / ReSukiSU](https://github.com/Baka-SU/BakaSU) | `com.sukisu.bakasu`、`com.bakasu.manager`、`com.resukisu.manager` | ko 源码基线同源 |
| [FinaSU](https://github.com/LyraVoid/FinaSU) | `me.yuki.fina`、`me.yuki.fina.pr` | UAPI 7；使用 `ksud dynamic set-uid` 注册动态管理器 |

## 使用

1. 安装上表列出的任一管理器，并安装启动 Shizuku，授权 HAN Root（首次一键 Root 需要 Shizuku 启动 payload）。
2. 打开 App，确认内核兼容且电量大于 20%；若管理器列表为空，按弹窗提示先安装管理器。
3. 点击「一键 Root」，阅读风险提示并手动确认。
4. 等待流程完成。App 会在加载 ko 前自动识别管理器 UAPI 并调整上报值，无需手动换包；成功后自动把 14444 守护重建为 `u:r:ksu:s0`，内置 `han_su` 优先可用。如需使用 KernelSU su / 管理器授权，可在管理器中给 HAN Root 本体或 Shell 授权（非必需）。
5. 验证：App 内置 su 或 `su -c id` 应返回 `uid=0(root)`。

临时 Root 在完整重启后失效，需要重新执行。

## 启用 LSPosed

按上面的步骤取得临时 Root 后，再操作 LSPosed：

1. 打开 KernelSU / SukiSU 等管理器，在模块或设置里**关闭或卸载内置 Zygisk（NyaZygisk）**。它和独立 Zygisksu 同时开启时，手机可能会完整重启并丢失 Root。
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
`applicationId` 为 `com.sunday.hanroot`，`versionName` 为 `1.1.0`。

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
│   ├── java/com/sunday/hanroot/    # 入口、RootEngine、关于页；ui/ 为 Compose 界面与液态玻璃组件
│   ├── cpp/ , c/                   # han_su、native_gate、ko_patch、ksu_check
│   ├── jniLibs/arm64-v8a/          # 预编译 native 库
│   ├── res/                        # 布局、主题、图标、多语言
│   └── assets/bin/                 # pwn_pack.bin、han_su、root_payload、ko_patch、ksu-*.ko
├── exploit-src/                    # pwn_stage*.c、kernel_params_*.h、uar_ubuntu_race*.c、build.sh
├── build-gate.sh / build-native.sh / test-on-device.sh
└── version.json、NOTICE.md、art/ic_launcher_1024.png、keystore.properties.example
```

## 许可证

Apache License 2.0，见 [LICENSE](LICENSE)。
内置的 KernelSU ko 按 GPL-2.0 使用，第三方组件说明见 [NOTICE.md](NOTICE.md)。

## 致谢

- [UAR / CVE-2026-143204](https://github.com/V4bel/UAR) — 提权原语，上游公开漏洞
- [GhostLock](https://github.com/search?q=GhostLock+Android+root)（YuKongA/ghostlock-app，Apache-2.0）— 方法论参考，洞未采用
- [Sakuramoe233/magic5-one-click-root](https://github.com/Sakuramoe233/magic5-one-click-root) — 提供 ko、BTF 对齐与踩坑文档
- [HOneClick](https://github.com/search?q=HOneClick) — 符号重定位算法参考

## UI

- [Miuix](https://github.com/YuKongA/Miuix)
- [AndroidLiquidGlass](https://github.com/Kyant0/AndroidLiquidGlass)
- [Jetpack Compose](https://developer.android.com/jetpack/compose)

感谢 [@crepus4256](https://github.com/crepus4256) 的 [PR #10](https://github.com/Origins-Eternity/HAN-Root/pull/10) 提交：Miuix 0.9.5-rc08 液态玻璃 UI 重构与 iOS 悬浮底栏。
