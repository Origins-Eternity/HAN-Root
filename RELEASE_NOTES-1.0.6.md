# HAN Root v1.0.6 更新说明

相对 v1.0.5，v1.0.6 主要更新了兼容范围、竞态提权稳定性、Root 后授权链路、LSPosed 修复流程与日志体验。

## 新增兼容

- 新增荣耀 300（AMM-AN00，11.0.0.112，内核 `5.15.194-android13-8-gef70c8ac1ab0`）专用 payload 与参数表。
- 新增 5.15.180 支持，按 `5.15.180-` 前缀自动使用 `pwn_stage_180`；MAA-AN00 已实机 `PWN_SUCCESS`。
- 5.10 内核改为走 143204 竞态链，内置两套 payload，按完整内核构建串自动选择：
  - `5.10.236-android12-9-g4b262e5255ed`
  - `5.10.236-android12-9-g3f22bda13048`
- 移除原 98260 测试链；6.1 内核暂不支持。

## 竞态提权稳定性

- 移除“快速模式”开关，统一走全量扫描；已验证成功的 CPU 组合前置，但仍保留完整 32 组 CPU × 40 档 delay × 8 组 lead/qlag 覆盖。
- 恢复原始 delay 表顺序，避免重排 delay 改变 `attempt` 号与端口映射，导致已验证成功窗口无法复现。
- Stage A / QUARANTINE 二次采样偶发失效时，改为重启完整全量扫描，不再缩窄成单组合单 delay。
- 修复 QUARANTINE 定向重试缺少 `env` 前缀导致 payload 未启动的问题。
- 优化进度停滞判断：Stage A 就绪后放宽看门狗，失败时输出更完整的门限统计与线程等待点。

## Root 后授权链路

- 提权前仍需要 Shizuku 启动 payload；Root 成功后，HAN Root 优先使用本地 KernelSU `su`，不再依赖 Shizuku 执行 LSP 修复、软重启和完整重启。
- 新增 HAN Root 本体 Root 授权引导：若 HAN Root 未出现在 KernelSU/SukiSU 授权名单中，会提示打开管理器授权。
- 修复本地 su 候选路径提前返回的问题：不再因 `/data/adb/ksu/bin/su` 不可读而跳过 `/system/bin/su`。
- 修复 LSPosed daemon 启动与 zygote 重启仍走 Shizuku 的问题，Root 后统一走本地 KernelSU su。

## LSPosed 修复

- 修复 LSPosed 前先判断 Zygisk 是否已注入；未注入时引导先软重启，避免直接修复失败。
- 软重启后不再自动恢复 WiFi；App 已按需求移除所有 WiFi 修复逻辑。
- 修复 LSP 成功与网络状态混判的问题，避免真实异常被吞掉。

## 电源与界面

- 完整重启优先使用本地 KernelSU `su`，并正确识别 `Failed to set property` 等隐性失败；修复点“重启”无反应的问题。
- 历史日志改为独立页面，支持时间排序、关键词过滤、独立查看与分享。
- 内核/兼容信息展示更完整，失败锁按 `boot_id` 持久化，进度动画更平滑。
- 新增 native gate：构建时校验签名与 DEX 完整性，配套 `build-gate.sh` 生成正式包。

## WiFi 说明

WiFi 异常属于概率性问题，主要出现在软重启或 zygote 重启后：系统开关可能显示已开启，但 QCA6490 驱动/固件卡在 recovering，表现为 `wlan0` DOWN、拿不到 IP。v1.0.6 已按需求移除 App 内所有 WiFi 修复逻辑，App 不会自动拉起或重置 WiFi。

处理顺序：

1. **先完整重启手机**（不是软重启）。完整重启会让 WiFi 芯片彻底断电复位，通常即可恢复；临时 Root 会失效，需重新执行一键 Root。
2. 若完整重启后仍未恢复，可尝试**重装模块流程**：在 SukiSU Nova / KernelSU 管理器中禁用或卸载近期安装的第三方模块（尤其 WiFi、HAL、Zygisk 相关），完整重启后再逐个重新启用必要模块；必要时重装 KernelSU / LSPosed 模块后重试。
3. 仍异常时，请导出 App 日志与 `dmesg` 中 `qca6490 / Driver Loading Timed-out` 相关信息反馈。

## 使用注意

- 首次 Root 前仍需安装并授权 Shizuku。
- Root 成功后，请在 SukiSU Nova / KernelSU 管理器中给 HAN Root 本体授权 Root，否则 LSP 修复、软重启和完整重启仍会失败。
- 竞态提权属概率命中；失败后建议完整重启设备、等待系统空闲后再试。
- 临时 Root 在完整重启后失效，需要重新执行一键 Root。
