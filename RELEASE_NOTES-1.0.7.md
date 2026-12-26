# HAN Root v1.0.7 更新说明

相对 v1.0.6，v1.0.7 主要更新兼容范围、5.10 竞态提权与 KernelSU 模块适配、Root 后授权与 LSPosed 修复、诊断与界面。适配机型和内核构建串以 README 表格为准。

## 新增兼容

- 新增已验证机型：REA-AN00（荣耀 90）、AGI-AN00（荣耀 X60 GT）、ELI-AN00（荣耀 200）、MAA-AN10（荣耀 100 Pro）、PGT-AN00（荣耀 Magic5）、PGT-AN10（荣耀 Magic5 Pro）、VER-AN10（荣耀 Magic V2）；同内核 Magic5 系列、Magic VS3 等一并验证通过。
- 新增 5.10 专用参数表与 ko：AGI-AN00（`g240cf8782771`）、REA-AN00（`g3f22bda13048`，专用 ko 按 ACK 5.10.236 + 实机配置编译）、ALT-AN00（`g839eb53a56c3`）。
- README 兼容表按「已验证优先 + 机型名称排序」重排，一行一机型并补全中文产品名。

## 竞态提权稳定性

- X60 GT：Stage B 改为围绕 Stage A 获胜几何的热组合循环池，端口序号全局单调递增；预写 `sk+0x100` 触发 `cap_effective` 下溢；`behind` 尺寸轮换至 kmalloc-2k，Stage B 独立 4 分钟预算。
- 5.10 parrot 平台（ALT-AN00 / ALI-AN00）：针对 `rmem=1344` 稳态加入自标定多缓存探测，轮换 `behind` 尺寸并联合喷射 `io_ring_ctx` / `pipe_buffer`；修复 `recv/work2` 门槛与 KASLR slide 判定，新增排空实验与全量 Stage A 汇总。
- QUARANTINE 在 `PHONE_SAFE` 下不再调用 `reboot`；隔离进程仍存活时提示完整重启，避免叠加第二份重负载进程引发异常中断。
- 超时前自动输出门限统计与 Stage A 采样；日志逐行 fsync，每次尝试独立文件并按状态重命名。

## KernelSU 模块与 UAPI

- 5.10 内核改用官方 KernelSU v3.3.2 LKM ko；`ko_patch` 支持锚点 slide 回退解析隐藏的 `commit_creds`、5.10 符号别名与 KASAN-off `.bss` 回退。
- insmod 之后改由本地 shizuku shell 轮询 `/proc/modules` 与 `su -c id`，不再死等可能已卡死的 14444 通道，避免明明已 Root 却误报 step6 异常中断；加载失败时输出 `insmod.out` 与 dmesg 拒载原因。
- 修正 SukiSU Nova 3.0.0（35000）管理器为 UAPI6，自动识别 UAPI 4/5/6/7。

## Root 后授权与 LSPosed 修复

- 修复点「修复 LSPosed」时在已启动系统上 live 执行 ZN `post-fs-data.sh` 触发的内核硬重启；改为只读检测，未注入时弹窗引导到管理器软重启后重试。
- 修复 `lspctl status` 预检的 shell 引号错误；避免 `ksud soft-reboot` 导致的 framework 卡死。
- 保留 HAN Root 本体授权引导、基于 allowlist 的 Shell 授权判定与本地 su 通道。

## 界面与日志

- 设置页新增手动选择 KernelSU ko 与管理器（仅列出已安装、UAPI 匹配项），去掉选择器选项中的 UAPI 后缀。
- 历史日志按 `boot_id` 分组、逐行 fsync 落盘、单次尝试独立文件与状态重命名；失败/超时诊断补全。

## 使用注意

- 首次 Root 前仍需安装并授权 Shizuku。
- Root 成功后，请在管理器中给 HAN Root 本体授权 Root。
- 完整重启后临时 Root 会失效，需要重新执行一键 Root。
- 竞态命中属概率事件，首次失败可重启设备后重试；若提示「危险描述符已隔离，请完整重启」，需完整重启后再试。
