# HAN Root

English | [中文](README.md)

> Privilege escalation vulnerability: [CVE-2026-143204 (UAR)](https://github.com/V4bel/UAR).

A one-click Android tool to obtain temporary root on Honor devices running 5.15.194 / 5.15.180 / 5.10 kernels and load KernelSU. Verified on Honor 90 / 90 GT / 90 Pro, 100 / 100 Pro, 200, 300, Magic4 / Magic4 Pro, Magic5 / Magic5 Pro, Magic V2, X60 GT and more — see [Compatibility](#compatibility).

> This project is a technical research artifact intended only for personal use on your own devices. Please comply with local laws and your device's warranty terms.

## Features

- One-click temporary root on 5.15.194 / 5.15.180 / 5.10 kernels; automatically lost after a full reboot
- Checks the runtime environment and kernel compatibility; blocks execution and prompts you to install a supported manager if none is detected (see [Compatible managers](#compatible-managers))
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
| Honor 100 (MAA-AN00) | `5.15.194-android13-8-gd1cdcc28f0f7` / `5.15.180-android13-8-g8a5665422aad` | Verified (11.0.0.125 / 10.0.0.175) |
| Honor 100 Pro (MAA-AN10) | `5.15.194-android13-8-gd1cdcc28f0f7` | Verified |
| Honor 200 (ELI-AN00) | `5.15.194-android13-8-gd1cdcc28f0f7` / `5.15.180-android13-8-ge5d92b9375d9` | Verified (11.0.0.125 / 10.0.0.175) |
| Honor 300 (AMM-AN00) | `5.15.194-android13-8-gef70c8ac1ab0` | Verified |
| Honor Magic V2 (VER-AN10) | `5.15.180-android13-8-g1c54d617912d` | Verified |
| Honor Magic4 (LGE-AN00) | `5.10.236-android12-9-g49e82b2e0691` | Verified (thanks to [@fall2wish](https://github.com/fall2wish) for [PR #6](https://github.com/Origins-Eternity/HAN-Root/pull/6)) |
| Honor Magic4 Pro (LGE-AN10) | `5.10.236-android12-9-g773c3853c0d1` | Verified |
| Honor Magic5 (PGT-AN00) | `5.15.194-android13-8-gd1cdcc28f0f7` | Verified |
| Honor Magic5 Pro (PGT-AN10) | `5.15.194-android13-8-gd1cdcc28f0f7` / `5.15.180-android13-8-g1c54d617912d` | Verified (11.0.0.125 / 10.0.0.175) |
| Honor X60 GT (AGI-AN00) | `5.10.252-g240cf8782771` / `5.10.236-gfb0096ef85d2` | Verified (10.0.0.200 / 10.0.0.175) |

Notes:

- Race-based privilege escalation is probabilistic; there is no guarantee that any single parameter set always succeeds. The flow uses `REBIRTH_SCAN=1 REBIRTH_TIMING=1` full scanning (32 CPU groups × multiple delay steps × 8 lead/qlag groups), with previously verified combinations and delays prioritized. For Honor X60 GT (AGI-AN00, `g240cf8782771`), the first round reuses the 12-26 winning phase `KP_BEHIND_SIZE=512 / prefill=2048 / groom=20ms`; if Stage A hits but aborts unexpectedly, only the `behind` step is rotated. On failure, parameter phases are rotated per device for a limited number of automatic retries.
- Winning combinations seen so far include `old=2 morph=3 v=6 q=4`, `old=0 morph=1 v=4 q=7`, `old=0 morph=7 v=5 q=4`, `old=3 morph=4 v=6 q=5`, and `old=1 morph=5 v=4 q=6`, but the delay/timing that hits varies between runs even on the same device.

## Compatible managers

Before loading the ko, the app detects the installed manager's UAPI (4/5/6/7), relocates symbols and adjusts the reported UAPI accordingly. After success it verifies the ksud branch and registers the dynamic manager certificate/UID when needed — no manual package swapping.

| Manager | Packages | Notes |
| --- | --- | --- |
| [KernelSU](https://github.com/tiann/KernelSU) (official) | `me.weishu.kernelsu` | UAPI detected by version; registers via `ksud manager add` |
| [SukiSU Ultra](https://github.com/SukiSU-Ultra/SukiSU-Ultra) | `com.sukisu.ultra`, `com.sukisu.ultra.pr` | UAPI 6/7 |
| [SukiSU Nova](https://github.com/SukiSU-Nova/SukiSU-Nova) | `com.sukisu.nova`, `com.sukisu.nova.pr`, `me.weishu.kernelsu.nova` | UAPI 6/7; supports dynamic registration of themed / re-signed certificates |
| [KernelSU-Next](https://github.com/KernelSU-Next/KernelSU-Next) | `com.rifsxd.ksunext`, `me.weishu.kernelsu.next` | UAPI detected by version |
| [BakaSU / ReSukiSU](https://github.com/Baka-SU/BakaSU) | `com.sukisu.bakasu`, `com.bakasu.manager`, `com.resukisu.manager` | Same lineage as the ko source baseline |
| [FinaSU](https://github.com/LyraVoid/FinaSU) | `me.yuki.fina`, `me.yuki.fina.pr` | UAPI 7; registers via `ksud dynamic set-uid` |

## Usage

1. Install any manager listed above, install and start Shizuku, and grant permission to HAN Root (the first one-click Root needs Shizuku to launch the payload).
2. Open the app, confirm kernel compatibility and battery level above 20%; if the manager list is empty, install a manager following the dialog.
3. Tap "One-click Root", read the risk notice, and confirm manually.
4. Wait for the flow to finish. The app detects the manager's UAPI before loading the ko and adjusts the reported value automatically — no manual package swapping is needed. On success it rebuilds the 14444 daemon as `u:r:ksu:s0` so the built-in `han_su` takes priority. To use KernelSU su / manager authorization, optionally grant root to HAN Root itself or Shell in the manager.
5. Verify: the built-in su or `su -c id` should return `uid=0(root)`.

Temporary root is lost after a full reboot and needs to be obtained again.

## Enabling LSPosed

After obtaining temporary root as above:

1. Open your KernelSU / SukiSU manager and **disable or uninstall the built-in Zygisk (NyaZygisk)** under modules or settings. Leaving it enabled alongside the standalone ZygiskSU can cause a full reboot and loss of root.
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
`applicationId` is `com.sunday.hanroot`, `versionName` is `1.1.0-dev`.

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
│   │   ├── MainActivity.kt          # entry Activity
│   │   ├── RootEngine.kt            # built-in han_su / Shizuku exec, exploit flow, ko patch, insmod
│   │   ├── NativeGate.kt            # JNI bridge for the native integrity gate
│   │   ├── UpdateChecker.kt         # online update check
│   │   ├── CapsuleSwitch.kt / NoTouchHorizontalScrollView.kt  # shared Compose widgets
│   │   ├── AboutActivity.kt         # about page
│   │   └── ui/                      # Compose UI layer
│   │       ├── HanRootApp.kt        # scaffold / page shell
│   │       ├── HanRootController.kt # flow orchestration and state persistence
│   │       ├── HanRootUiState.kt / HanRootComponents.kt / HanRootDialogs.kt
│   │       ├── StatusTab.kt / LogTab.kt / FeatureTab.kt / SettingsTab.kt
│   │       ├── MiuixAppearance.kt   # theming / dark-mode detection
│   │       └── liquid/              # liquid-glass components (Backdrop, Lens, ...)
│   ├── cpp/                         # native helper module sources
│   │   ├── han_su.c                 # built-in su
│   │   ├── native_gate.cpp          # native integrity gate
│   │   └── gate_hashes.h
│   ├── c/                           # standalone CLI tool sources
│   │   ├── ko_patch.c               # ELF64 symbol relocation / UAPI patch tool
│   │   └── ksu_check.c              # KernelSU driver state probe
│   ├── jniLibs/arm64-v8a/           # prebuilt native libraries (libhan_su.so, libnativegate.so)
│   ├── res/                         # layouts, themes, icons, locales
│   └── assets/bin/                  # arm64 native binaries and KernelSU ko files
│       ├── pwn_pack.bin             # packed archive of 8 race payloads (SHA-256 manifest)
│       ├── han_su / root_payload / ko_patch / ksu_check
│       └── ksu-*.ko                 # KernelSU LKMs per kernel layout
├── exploit-src/                     # race payload sources
│   ├── pwn_stage*.c                 # per-kernel-layout entry variants
│   ├── kernel_params_*.h            # struct offsets per kernel
│   ├── uar_ubuntu_race*.c           # UAR race core
│   └── build.sh                     # payload cross-build script (needs NDK 28)
├── build-gate.sh                    # release build script (two-pass build)
├── build-native.sh                  # native build script for cpp/ and c/
├── test-on-device.sh                # on-device smoke test
├── version.json                     # current version and update-check config
├── art/ic_launcher_1024.png         # high-res launcher icon source
├── NOTICE.md                        # third-party components and licenses
└── keystore.properties.example      # release signing config template
```

## License

Apache License 2.0, see [LICENSE](LICENSE).
The bundled KernelSU ko is used under GPL-2.0; see [NOTICE.md](NOTICE.md) for third-party components.

## Acknowledgements

- [UAR / CVE-2026-143204](https://github.com/V4bel/UAR) — privilege escalation primitive, upstream public vulnerability
- [GhostLock](https://github.com/search?q=GhostLock+Android+root) (YuKongA/ghostlock-app, Apache-2.0) — methodology reference, exploit not adopted
- [Sakuramoe233/magic5-one-click-root](https://github.com/Sakuramoe233/magic5-one-click-root) — decisive: provided the ko, BTF alignment and troubleshooting notes
- [BakaSU / ReSukiSU](https://github.com/Baka-SU/BakaSU) — ko source baseline
- [KernelSU](https://github.com/tiann/KernelSU) (GPL-3.0) — origin of the root solution
- [HOneClick](https://github.com/search?q=HOneClick) — symbol relocation algorithm reference
