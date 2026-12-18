# HAN Root

一键在 MAG-AN00（荣耀 90 GT / 5.15.194 内核）上取得临时 Root 并加载 KernelSU 的 Android 工具。

> 本项目为技术研究产物，仅供个人在自有设备上研究使用。请遵守当地法律与设备保修条款。

## 功能

- 检查 Shizuku 授权与内核兼容性
- 等待开机负载回落后执行竞态提权
- 读取本次 kallsyms，修补并加载内置 KernelSU 模块
- 执行失败时停止并给出明确原因
- Root 成功后按钮锁定为「已 Root」
- 右上角电源菜单：关机 / 重启（带二次确认）
- 开机时间本地计时，实时显示秒数

## 使用

1. 安装并启动 Shizuku，授权 HAN Root。
2. 打开 App，确认内核兼容且电量大于 20%。
3. 点击「一键 Root」，阅读风险提示并手动确认。
4. 等待流程完成，到 SukiSU Nova 授权 Shell。
5. 用 `su -c id` 验证，应返回 `uid=0(root)`。

临时 Root 在完整重启后失效，需要重新执行。

## 构建

```bash
git clone https://github.com/Origins-Eternity/HAN-Root.git
cd HAN-Root
./gradlew assembleDebug
```

Debug APK 位于 `app/build/outputs/apk/debug/app-debug.apk`。

需要 Android SDK 35 与 JDK 17；Windows 下可在 `local.properties` 中设置 `sdk.dir`（该文件已被忽略）。

工程使用 Gradle 8.9 / AGP 8.5.2 / Kotlin 2.0.20 / Shizuku API 13.1.5。
`applicationId` 为 `com.sunday.hanroot`，`versionName` 为 `1.0.0`。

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
./gradlew assembleRelease
```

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
│   ├── c/ko_patch.c            # ELF64 符号重定位工具源码
│   ├── res/                    # 布局、主题、图标
│   └── assets/bin/             # arm64 原生程序与 KernelSU ko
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
