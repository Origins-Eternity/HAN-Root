# HAN Root v1.0.6

相对 v1.0.5，v1.0.6 重点改进 Root 后授权链路、竞态提权稳定性、LSPosed 修复与重启可靠性。具体适配机型和内核构建串以 README 表格为准。

## 重点变化

- **Root 后不再依赖 Shizuku**：提权前仍需 Shizuku 启动 payload；Root 成功后，LSP 修复、软重启和完整重启统一走本地 KernelSU `su`。需要在 SukiSU Nova / KernelSU 管理器中给 HAN Root 本体授权 Root。
- **竞态提权更稳定**：移除快速模式，统一走全量扫描；成功 CPU 组合前置，但恢复原始 delay 表与端口映射；QUARANTINE 改为重启全量扫描；修复重试缺少 `env` 前缀导致 payload 不启动的问题。
- **LSPosed 修复更可靠**：修复前先判断 Zygisk 是否已注入；daemon 启动与 zygote 重启改走本地 su；修复点“重启”无反应的问题。
- **兼容范围更新**：新增荣耀 300 AMM-AN00、5.15.180、5.10 双 payload；荣耀 Magic V2 已验证适配。详细机型与内核构建串见 README。
- **日志与完整性校验**：历史日志改为独立页面，支持排序、过滤、查看和分享；新增 native gate，构建时校验签名与 DEX 完整性。
- **移除 WiFi 修复入口**：WiFi 异常属概率性问题，完整重启通常可恢复；具体处理方式见 README「WiFi 说明」。

## 升级注意

- 首次 Root 前仍需安装并授权 Shizuku。
- Root 成功后，请给 HAN Root 本体授权 Root。
- 完整重启后临时 Root 会失效，需要重新执行一键 Root。
- 竞态命中属概率事件，首次失败可重启设备后重试。
