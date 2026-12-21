# HAN Root

一键在 5.15.194 / 5.15.180 / 5.10 内核的荣耀设备上取得临时 Root 并加载 KernelSU 的 Android 工具。已在 MAG-AN00（荣耀 90 GT）、同内核 Magic5 系列、Magic VS3、荣耀 100 / 200 / 300 系列，以及 MAA-AN00（荣耀 100，5.15.180）上验证可用。

> 本项目为技术研究产物，仅供个人在自有设备上研究使用。请遵守当地法律与设备保修条款。

## 功能

- 一键获取临时 Root
- 自动检查运行环境与内核兼容性
- 现场重定位并加载 KernelSU 模块
- 显示执行进度，失败时停止并说明原因
- 保存最后一次 Root 日志，再次打开 App 可回看
- 软重启后一键修复 LSPosed（拉起守护并重启 zygote）
- 设置页检查 GitHub 上的最新版本
- Root 状态可验证，重启后自动失效

## 兼容范围

| 内核构建串 | 设备 / 机型 | Payload | 状态 | 说明 |
| --- | --- | --- | --- | --- |
| `5.15.194-android13-8-gd1cdcc28f0f7` | MAG-AN00（荣耀 90 GT）、同内核 Magic5 系列、Magic VS3、荣耀 100 / 200 系列、MAA-AN00 | `pwn_stage` | 已验证 | 多机型实机 `PWN_SUCCESS`，已验证 CPU 组合与 delay 前置 |
| `5.15.194-android13-8-gef70c8ac1ab0` | AMM-AN00（荣耀 300，11.0.0.112） | `pwn_stage_amm` | 已验证 | 专用参数表由官方 OTA `boot.img` 提取 vmlinux 符号 + 内嵌 BTF 重新标定 |
| `5.15.180-android13-8-g8a5665422aad` | MAA-AN00（荣耀 100） | `pwn_stage_180` | 已验证 | 参数表来源为 `5.15.180-android13-8-g1c54d617912d`；概率命中，失败可重试 |
| `5.10.236-android12-9-g4b262e5255ed` | 5.10 设备 | `pwn_stage_510` | 离线标定 | 走 143204 竞态链；实机成功率仍待验证 |
| `5.10.236-android12-9-g3f22bda13048` | 5.10 设备 | `pwn_stage_510_g3f22bd` | 离线标定 | 走 143204 竞态链；按完整构建串自动选择 |
| `5.10.252-android12-9-g240cf8782771` | AGI-AN00 / X60 GT（10.0.0.200） | 无 | 未标定 | 已有 OTA 包线索；需提取 `boot.img` 后重新标定，当前不可直接用 |
| `5.10.66` | Magic4 / LGE-AN00 | 无 | 待验证 | 已纳入 5.10 适配目标，尚无实机结果 |
| `6.1.*`（如荣耀 200 Pro） | 6.1 内核设备 | 无 | 不支持 | 缺 `.cfi_jt` 跳板，无法复用 143204 链；原 98260 测试链已移除 |
| 其他内核 / 未标定构建 | 其他设备 | 无 | 不支持 | 需提供对应 `boot.img` 或全量包后另行标定 |

说明：

- 竞态提权属概率命中，没有“一组参数必成”的保证。当前统一走全量扫描，并保留完整 32 组 CPU × 40 档 delay × 8 组 lead/qlag 覆盖；已验证成功的 CPU 组合与 delay 会前置。
- 已成功案例命中的组合包括 `old=2 morph=3 v=6 q=4`、`old=0 morph=1 v=4 q=7`、`old=0 morph=7 v=5 q=4`、`old=3 morph=4 v=6 q=5` 与 `old=1 morph=5 v=4 q=6`，但同一机型不同次运行命中的 delay/时序并不相同。
- 5.10 原 98260 测试链已被移除：部分 5.10 机型（如 ALI-AN00 / 荣耀 X50）会被 SELinux 挡住 tracefs（`errno=13`、`no_trace_records`），因此 5.10 直接走 143204 竞态链。
- 荣耀 200 出厂的 10.0.0.175（内核 5.15.180）未单独验证；升级到 11.0.0.112/125 后内核变为上述 5.15.194，可用同一方案 Root。

## 第三步 `STEP_ALL_FAILED` 排查（Issue #1）

`STEP_ALL_FAILED` 表示竞态窗口没有命中，并不等于设备不支持。荣耀 200（ELI-AN00，11.0.0.125，内核 `5.15.194-android13-8-gd1cdcc28f0f7`）已有多份成功日志，同一内核的 MAA-AN00 也已验证成功。

v1.0.5 针对该问题做了以下改善：

- 取消快速模式开关，统一走全量扫描，避免短组合失败后直接结束。
- 已验证 CPU 组合与 delay 前置，并缩短失败等待时间。
- 失败日志补充 `RACEGATE/RACEPOST`、`STEP SCAN`、Stage A 与门限统计，便于判断是否卡在候选门或后处理门。

若仍持续失败：

1. 重启设备后再试；避免后台高占用应用，等待 `idle>=550%` 稳定后再点一键 Root。
2. 当前已统一走全量扫描并前置成功组合，不需要再切换模式。
3. 多次仍失败，请导出 App 日志（含开头的 `Model` / `System` / `Kernel` 和门限统计），在 GitHub Issue 中附上；若仍无法定位，再按维护者要求提供 `boot.img` 或全量包。

## 使用

1. 安装并启动 Shizuku，授权 HAN Root。
2. 打开 App，确认内核兼容且电量大于 20%。
3. 点击「一键 Root」，阅读风险提示并手动确认。
4. 等待流程完成，到 SukiSU Nova 授权 Shell。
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

## WiFi 说明

WiFi 异常属于概率性问题，主要出现在软重启或 zygote 重启后：系统开关可能显示已开启，但 QCA6490 驱动/固件卡在 recovering，表现为 `wlan0` DOWN、拿不到 IP。v1.0.6 已移除 App 内所有 WiFi 修复逻辑，App 不会自动拉起或重置 WiFi。

处理顺序：

1. 先完整重启手机（不是软重启）。完整重启会让 WiFi 芯片彻底断电复位，通常即可恢复；临时 Root 会失效，需重新一键 Root。
2. 若完整重启后仍未恢复，可尝试重装模块流程：在 SukiSU Nova / KernelSU 管理器中禁用或卸载近期安装的第三方模块（尤其 WiFi、HAL、Zygisk 相关），完整重启后再逐个重新启用必要模块；必要时重装 KernelSU / LSPosed 模块后重试。
3. 仍异常时，请导出 App 日志与 `dmesg` 中 `qca6490 / Driver Loading Timed-out` 相关信息反馈。

## 构建

```bash
git clone https://github.com/Origins-Eternity/HAN-Root.git
cd HAN-Root
./gradlew assembleDebug
```

Debug APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

需要 Android SDK 35 与 JDK 17；Windows 下可在 `local.properties` 中设置 `sdk.dir`（该文件已被忽略）。

工程使用 Gradle 8.9 / AGP 8.5.2 / Kotlin 2.0.20 / Shizuku API 13.1.5。
`applicationId` 为 `com.sunday.hanroot`，`versionName` 为 `1.0.6`。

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
