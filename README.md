# HAN Root

一键在 5.15.194 / 5.15.180 / 5.10 内核的荣耀设备上取得临时 Root 并加载 KernelSU 的 Android 工具。已在 MAG-AN00（荣耀 90 GT）、AMM-AN00（荣耀 300）、MAA-AN00（荣耀 100）、PGT-AN10、AGI-AN00（荣耀 X60 GT）等机型上验证可用，完整列表见[兼容范围](#兼容范围)。

> 本项目为技术研究产物，仅供个人在自有设备上研究使用。请遵守当地法律与设备保修条款。

## 功能

- 一键获取临时 Root
- 自动检查运行环境与内核兼容性
- 现场重定位并加载 KernelSU 模块
- 自动识别已安装管理器的 UAPI 版本（4/5/6/7），避免“请更新内核 / 识别不到管理器”
- Root 成功后清理 watchdog 计数，避免软重启被 rescue-party 抬成完整重启
- 显示执行进度，失败时停止并说明原因
- 保存最后一次 Root 日志，再次打开 App 可回看
- 软重启后一键修复 LSPosed（拉起守护并重启 zygote）
- 设置页检查 GitHub 上的最新版本
- Root 状态可验证，重启后自动失效

## 兼容范围

| 适配机型 | 内核构建串 | 状态 | 备注 |
| --- | --- | --- | --- |
| AGI-AN00（荣耀 X60 GT，10.0.0.200） | `5.10.252-android12-9-g240cf8782771` | 已验证 | 实机 `PWN_SUCCESS`（18s）→ `[6/7] kernelsu ... Live`，设备侧越狱成功且使用正常；专用参数表 + behind 尺寸轮换 |
| ALI-AN00（荣耀 X50） | `5.10.236-android12-9-g4b262e5255ed` | 已标定，待实机突破 | 走 143204 竞态链；parrot 平台全绿门限稳定停在 `rmem=1344`，已提供容忍 1344 的实验版待验证 |
| ALT-AN00（荣耀 60 Plus） | `5.10.252-android12-9-g839eb53a56c3` | 已标定，待实机突破 | 专用参数表已从官方 boot.img 标定；parrot 平台同样停在 `rmem=1344`，Stage A 多缓存自标定探测中 |
| AMM-AN00（荣耀 300，11.0.0.112） | `5.15.194-android13-8-gef70c8ac1ab0` | 已验证 | 实机 `PWN_SUCCESS` → `[6/7] kernelsu ... Live (OE)`，`su` 可用；原内置 ko 为 gd1cdcc/5.15.180 ABI（`cred=0x750`），与本机 `0x798` 不兼容会触发 `setup_ksu_cred` Oops、停在 `Loading (OE+)`；现按 ACK `android13-5.15-lts` + 本机真实 config/BTF + BakaSU 源码单独编译 GKI 布局匹配 ko（`stack_canary=0x5e0` / `tasks=0x4d0` / `cred=0x798` / 原生 vermagic 对齐），`ko_patch` 后 UAPI7 加载成功 |
| DVD-AN80（荣耀 Power，11.0.0.112 SP5） | `5.15.194-android13-8-gfdd1bccc32be` | 已标定，待实机验证 | 专用参数表从官方 boot.img 标定；`io_ring_ctx` 布局与 90GT/荣耀300 不同；Stage A 时序已参数化微调 |
| ELI-AN00 | `5.15.194-android13-8-gd1cdcc28f0f7` / `5.15.180-android13-8-ge5d92b9375d9` | 已验证 | 实机 `PWN_SUCCESS` → `kernelsu ... Live`，`su -c id -> uid=0(root)` |
| LGE-AN00（荣耀 Magic4） | `5.10.236-android12-9-g49e82b2e0691` | 已标定，待实机突破 | 走 143204 竞态链并已移植 Stage A 旋钮；实机提权成功，ko 待适配（`Unknown symbol commit_creds`） |
| MAA-AN00（荣耀 100） | `5.15.180-android13-8-g8a5665422aad` | 已验证 | 参数表来源为 `5.15.180-android13-8-g1c54d617912d`，概率命中 |
| MAA-AN10 | `5.15.194-android13-8-gd1cdcc28f0f7` | 已验证 | 实机 `PWN_SUCCESS` → `kernelsu ... Live`，`su -c id -> uid=0(root)` |
| MAG-AN00（荣耀 90 GT） | `5.15.194-android13-8-gd1cdcc28f0f7` | 已验证 | 同内核 Magic5 系列、Magic VS3、荣耀 100 / 200 系列多机型实机 `PWN_SUCCESS` |
| PGT-AN00 | `5.15.194-android13-8-gd1cdcc28f0f7` | 已验证 | 实机 `PWN_SUCCESS` → `kernelsu ... Live`，`su -c id -> uid=0(root)` |
| PGT-AN10 | `5.15.194-android13-8-gd1cdcc28f0f7` | 已验证 | 实机 `PWN_SUCCESS` → `kernelsu ... Live (OE)`，`su -c id -> uid=0(root)` |
| REA-AN00 | `5.10.236-android12-9-g3f22bda13048` | 已标定，待实机突破 | 专用参数表与 ko 按完整构建串自动选择；实机提权成功，ko 待适配（`Unknown symbol commit_creds`） |
| VER-AN10 | `5.15.180-android13-8-g1c54d617912d` | 已验证 | 实机 `PWN_SUCCESS` → `kernelsu ... Live`，`su -c id -> uid=0(root)` |
| 荣耀 Magic V2 | `5.15.180-android13-8-gb5b2f2620acb` | 已验证 | 实机验证通过；内核完整版本 `v4.2.0-rc3-1c54d6170ReSukiSU` |

说明：

- 竞态提权属概率命中，没有“一组参数必成”的保证。当前统一走全量扫描，并保留完整 32 组 CPU × 40 档 delay × 8 组 lead/qlag 覆盖；已验证成功的 CPU 组合与 delay 会前置。
- 已成功案例命中的组合包括 `old=2 morph=3 v=6 q=4`、`old=0 morph=1 v=4 q=7`、`old=0 morph=7 v=5 q=4`、`old=3 morph=4 v=6 q=5` 与 `old=1 morph=5 v=4 q=6`，但同一机型不同次运行命中的 delay/时序并不相同。

## 使用

1. 安装并启动 Shizuku，授权 HAN Root。
2. 打开 App，确认内核兼容且电量大于 20%。
3. 点击「一键 Root」，阅读风险提示并手动确认。
4. 等待流程完成，到已安装的管理器（SukiSU Nova / SukiSU Ultra / KernelSU / BakaSU）授权 Shell。App 会在加载 ko 前自动识别管理器 UAPI 并调整上报值，无需手动换包。
5. 用 `su -c id` 验证，应返回 `uid=0(root)`。

临时 Root 在完整重启后失效，需要重新执行。

## 启用 LSPosed

按上面的步骤取得临时 Root 后，再操作 LSPosed：

1. 打开 KernelSU / SukiSU Nova 管理器，在模块或设置里**关闭或卸载内置 Zygisk（NyaZygisk）**。它和独立 Zygisksu 同时开启时，手机可能会完整重启并丢失 Root。
2. 确认独立 Zygisksu / ZygiskNext 已启用，LSPosed（Zygisk 版）模块也已启用。刚改过的话，先用管理器里的软重启让设置生效。
3. 在 SukiSU Nova / KernelSU 管理器里给 HAN Root 本体授权 Root。仅 Shell/Shizuku 有 Root 不够；Root 后 LSP 修复、软重启和完整重启都走 HAN Root 自己的本地 su。
4. 在首页点「修复 LSPosed」。App 会自动完成剩下的操作，期间可能短暂黑屏或断开连接，属正常现象，等手机自己恢复即可。
5. 恢复后回到 App，按钮显示「LSPosed 已就绪」且不能点击，说明已经成功；也可以打开 LSPosed 管理器确认模块列表正常。

如果按钮提示「需要 Root 授权」，回到第 3 步给 HAN Root 授权；如果提示「LSPosed 注入暂未恢复」，按提示先软重启一次，再回来重试；仍失败的话，重新执行一键 Root 并从第 1 步开始。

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
`applicationId` 为 `com.sunday.hanroot`，`versionName` 为 `1.0.7-dev`。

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
│   │   ├── RootEngine.kt       # Shizuku 执行、提权、patch、insmod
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
