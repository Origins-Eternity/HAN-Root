# HAN Root

一键在 5.15.194 内核的荣耀设备上取得临时 Root 并加载 KernelSU 的 Android 工具。已在 MAG-AN00（荣耀 90 GT）、同内核 Magic5 系列、Magic VS3、荣耀 100 系列与荣耀 200（ELI-AN00，升级至 11.0.0.125 后内核同为 5.15.194）上验证可用。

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

- 5.15.194：已验证 MAG-AN00（荣耀 90 GT）、同内核 Magic5 系列、Magic VS3、荣耀 100 系列、荣耀 200（ELI-AN00）、MAA-AN00；新增适配荣耀 300（AMM-AN00，11.0.0.112），**尚待实机验证**
- 目标内核：`5.15.194-android13-8-gd1cdcc28f0f7`（MAG-AN00 等）与 `5.15.194-android13-8-gef70c8ac1ab0`（AMM-AN00）。两者虽同主版本，但符号地址整体偏移、`sk_buff` / `io_ring_ctx` / `task_struct` 布局不同，已按完整构建串分流 payload（`pwn_stage` / `pwn_stage_amm`）；AMM 的参数表由官方 OTA 的 `boot.img` 提取 vmlinux 符号 + 内嵌 BTF 重新标定
- 荣耀 200 注意：出厂的 10.0.0.175（内核 5.15.180）不在支持范围；升级到 11.0.0.112/125 后内核变为上述 5.15.194，即可用同一方案 Root
- 竞态提权属概率命中，没有"一组参数必成"的保证。设置页「快速模式」默认开启：按机型把已验证成功组合排前（荣耀100/200/90GT 各自优先），每组轮转全部 8 组 lead/qlag，未命中再退回全量扫描；关闭则直接遍历所有 CPU 组合 × delay × lead/qlag。已成功案例命中的组合包括 `old=2 morph=3 v=6 q=4`、`old=0 morph=5 v=6 q=4`、`old=3 morph=4 v=6 q=5` 与 `old=1 morph=5 v=4 q=6`，全量扫描也已把这些组合前置；但同一机型不同次运行命中的 delay/时序并不相同
- 5.10.*：走 143204 竞态链（`pwn_stage_510`，参数由 5.10 ELF 反推），默认按机型轮转已验证组合再退回全量扫描。原 98260 测试链在部分 5.10 机型（如 ALI-AN00 / 荣耀 X50）被 SELinux 挡住 tracefs（`errno=13`、`no_trace_records`）而不可用，现已整体移除，5.10 直接走竞态链。已离线标定 `5.10.236-android12-9-g4b262e5255ed` 与 `5.10.236-android12-9-g3f22bda13048`（按完整构建串自动选择 payload），其他 5.10 构建需用 ExtractKit 标定对应 boot.img；竞态命中属概率，5.10 实机成功率仍待验证
- 6.1.*（如荣耀 200 Pro `6.1.157-android14-11-g0f4e54826dcc`）：暂不支持。6.1 缺 `.cfi_jt` 跳板、无法复用 143204 竞态链，原 98260 测试链已移除
- Magic4 / LGE-AN00 的 `5.10.66` 已纳入 5.10 适配目标，待实机验证
- 其他内核或构建暂不支持

## 第三步 `STEP_ALL_FAILED` 排查（Issue #1）

`STEP_ALL_FAILED` 表示竞态窗口没有命中，并不等于设备不支持。荣耀 200（ELI-AN00，11.0.0.125，内核 `5.15.194-android13-8-gd1cdcc28f0f7`）已有多份成功日志，同一内核的 MAA-AN00 也已验证成功。

v1.0.5 针对该问题做了以下改善：

- 新增「快速模式」（默认开启）：先对已验证成功组合轮转全部 `lead/qlag` 时序，未命中再退回全量扫描。
- 已验证组合前置，并缩短失败等待时间。
- 失败日志补充 `RACEGATE/RACEPOST`、`STEP SCAN`、Stage A 与门限统计，便于判断是否卡在候选门或后处理门。

若仍持续失败：

1. 保持「快速模式」开启，重启设备后再试；避免后台高占用应用，等待 `idle>=550%` 稳定后再点一键 Root。
2. 快速模式未命中时，关闭「快速模式」切到全量扫描再试一次。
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
3. 回到 HAN Root，确认首页 Shizuku 一行显示「已授权」。如果显示「未就绪」，点这一行，在弹窗里选「始终允许」；如果显示「Shell 权限失效」，按提示到管理器里重新给 Shell 授权。
4. 在首页点「修复 LSPosed」。App 会自动完成剩下的操作，期间可能短暂黑屏或断开连接，属正常现象，等手机自己恢复即可。
5. 恢复后回到 App，按钮显示「LSPosed 已就绪」且不能点击，说明已经成功；也可以打开 LSPosed 管理器确认模块列表正常。

如果按钮提示「请先获取 Shizuku 授权」，回到第 3 步重新授权；如果提示「LSPosed 注入暂未恢复」，稍等一会儿再点一次；仍失败的话，重新执行一键 Root 并从第 1 步开始。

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
`applicationId` 为 `com.sunday.hanroot`，`versionName` 为 `1.0.6-dev`。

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

> **不要用普通 `./gradlew assembleRelease` 出正式包**：App 内置 native gate（`libnativegate.so`），
> 里面写死了签名证书 SHA-256 和 `classes.dex` 的 SHA-256/CRC32。Kotlin 源码一改，DEX 哈希就会变，
> 直接单遍构建会让校验失败、Root 流程被静默拦截。`build-gate.sh` 自动做两遍构建：
> 第一遍拿到最终 DEX → 回填哈希并重编 `.so` → 第二遍产出正式包，并校验两遍 DEX 一致。
> 脚本需要 NDK（默认 `C:/Users/Sunday/WorkBuddy AI/2026-12-10-15-43-52/tools/android-ndk-r28c`，
> 或设置 `ANDROID_NDK_HOME`）与 Python。

产物位于 `app/build/outputs/apk/release/app-release.apk`。
`keystore.properties` 与 `*.jks` 已加入 `.gitignore`，请勿提交真实密钥或密码。

## 反篡改（native gate）

免费/反倒卖声明是否弹出、签名与 DEX 完整性校验都在 native 层（`app/src/main/cpp/native_gate.cpp`）完成，
Kotlin/smali 侧只剩一个 JNI 调用，看不到判断分支或明文哈希：改 smali 无效，攻击者必须分析 `.so` 或动态 Hook native 函数。

- 免费声明标记写在 app 私有目录的 `.hanroot_gate` 文件（token 由包名派生），不再用明文 SharedPreferences 布尔值。
- 一键 Root 前 native 校验：APK 签名证书 DER 的 SHA-256 必须为官方值，且 `classes.dex` 的 SHA-256/CRC32 与写死值一致。
- 任一校验失败则静默跳过 Root 流程，不弹提示、不写日志，避免暴露检查点。
- 基准值在 `app/src/main/cpp/gate_hashes.h`，由 `build-gate.sh` 自动维护，一般无需手改。

## 工程结构

```
HAN-Root/
├── app/src/main/
│   ├── java/com/sunday/hanroot/
│   │   ├── MainActivity.kt     # UI、流程编排、弹窗、日志
│   │   ├── RootEngine.kt       # Shizuku 执行、提权、patch、insmod
│   │   ├── NativeGate.kt       # native 完整性闸门 JNI 封装
│   │   └── AboutActivity.kt
│   ├── cpp/native_gate.cpp     # native 弹窗判断 + 签名/DEX 校验
│   ├── cpp/gate_hashes.h       # 写死的证书/DEX 基准哈希（脚本维护）
│   ├── jniLibs/arm64-v8a/      # 预编译 libnativegate.so
│   ├── c/ko_patch.c            # ELF64 符号重定位工具源码
│   ├── res/                    # 布局、主题、图标
│   └── assets/bin/             # arm64 原生程序与 KernelSU ko
├── build-gate.sh               # 两遍构建脚本（自动回填 DEX 哈希）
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
