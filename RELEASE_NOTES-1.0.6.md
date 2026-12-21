# HAN Root v1.0.6 更新说明

相对 v1.0.5，v1.0.6 主要更新兼容范围、竞态提权稳定性、Root 后授权链路、LSPosed 修复、电源与界面。适配机型和内核构建串以 README 表格为准。

## 新增兼容

- 新增荣耀 300 AMM-AN00、5.15.180、5.10 双 payload。
- 荣耀 Magic V2 已验证适配。
- 详细机型与内核构建串见 README。

## 竞态提权稳定性

- 移除快速模式，统一全量扫描；成功 CPU 组合前置，保留完整覆盖。
- 恢复原始 delay 表与端口映射，避免成功窗口失效。
- QUARANTINE 改为重启全量扫描；修复重试缺少 `env` 导致 payload 未启动的问题。

## Root 后授权链路

- 提权前仍需 Shizuku；Root 后 LSP 修复、软重启和完整重启统一走本地 KernelSU `su`。
- 新增 HAN Root 本体 Root 授权引导。
- 修复本地 su 候选路径、daemon 启动与 zygote 重启仍走 Shizuku 的问题。

## LSPosed 修复

- 修复前先判断 Zygisk 是否已注入。
- daemon 启动与 zygote 重启改用本地 su，提升软重启后的恢复成功率。

## 电源与界面

- 完整重启优先本地 su，修复 `Failed to set property` 导致的假成功。
- 历史日志支持排序、过滤、查看和分享。
- 新增 native gate，构建时校验签名与 DEX 完整性。

## WiFi 说明

- App 已移除 WiFi 修复入口。
- WiFi 异常属概率性问题，完整重启通常可恢复；仍未恢复可尝试重装模块流程，详见 README「WiFi 说明」。

## 使用注意

- 首次 Root 前仍需安装并授权 Shizuku。
- Root 成功后，请在管理器中给 HAN Root 本体授权 Root。
- 完整重启后临时 Root 会失效，需要重新执行一键 Root。
- 竞态命中属概率事件，首次失败可重启设备后重试。
