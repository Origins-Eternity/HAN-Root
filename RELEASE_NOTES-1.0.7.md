# HAN Root v1.0.7 更新说明

相对 v1.0.6，v1.0.7 主要更新兼容范围、5.10 竞态提权与 KernelSU 模块适配、LSPosed 修复安全性及手动选择能力。适配机型和内核构建串以 README 表格为准。

## 新增兼容

- 新增已验证机型：REA-AN00（荣耀 90）、AGI-AN00（荣耀 X60 GT）、ELI-AN00（荣耀 200）、MAA-AN10（荣耀 100 Pro）、PGT-AN00（荣耀 Magic5）、PGT-AN10（荣耀 Magic5 Pro）。
- 新增 5.10 专用参数表：AGI-AN00、REA-AN00、ALT-AN00，并为 REA-AN00 配套专用 KernelSU ko。

## 5.10 竞态提权

- X60 GT：Stage B 围绕 Stage A 获胜几何循环热组合，全局端口序号，`behind` 尺寸轮换至 kmalloc-2k，预写 `sk+0x100` 触发 `cap_effective` 下溢。
- parrot 平台（ALT-AN00 / ALI-AN00）：针对 `rmem=1344` 稳态改为自标定多缓存探测，自动轮换 `behind` 尺寸并联合喷射 `io_ring_ctx` / `pipe_buffer`。
- QUARANTINE 隔离危险描述符时不再调用 `reboot`，并在隔离进程仍存活时要求完整重启，避免叠加进程引发异常中断。

## KernelSU 模块

- 5.10 内核改用官方 KernelSU v3.3.2 LKM ko；`ko_patch` 支持隐藏 `commit_creds` 的锚点 slide 回退解析。
- insmod 后改由本地 shizuku shell 验证模块与 su，不再依赖可能已卡死的 14444 通道，避免已 Root 却误报 step6 异常中断。

## LSPosed 修复

- 不再在已启动系统上 live 执行 ZN `post-fs-data.sh`（会触发内核硬重启），改为只读检测，未注入时引导在管理器内软重启后重试。

## 界面

- 设置页新增手动选择 KernelSU ko 与管理器。

## 使用注意

- 首次 Root 前仍需安装并授权 Shizuku。
- Root 成功后，请在管理器中给 HAN Root 本体授权 Root。
- 完整重启后临时 Root 会失效，需要重新执行一键 Root。
- 竞态命中属概率事件，首次失败可重启设备后重试；若提示「危险描述符已隔离，请完整重启」，需完整重启后再试。
