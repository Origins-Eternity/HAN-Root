# HAN Root v1.0.4

对应提交：`1ed8d08`

- 修复临时 Root 第三步内核 panic：提权前清理陈旧 `SLIDE_FLAG` / `ROOTED_FLAG` / `pwn_auto.log`，避免复用上一次开机遗留的 KASLR slide 写错内核地址；真机验证一次成功。
- 修复 Root 状态误判：改用 `/proc/sys/kernel/random/boot_id` 判定同一次开机，完整重启后不再错误显示“已 Root”。
- 修复退出 App 后进度丢失：`onCreate` 中异步恢复状态被 `setPhase(-1)` 覆盖的竞态。
- 重写「修复 LSPosed」链路：关闭内置 NyaZygisk，改由独立 Zygisksu 接管；`ksud soft-reboot` 重建注入链，手动拉起 LSPosed daemon，再执行 `setprop ctl.restart zygote`。所有 LSP 相关命令统一走 Shizuku `su` 通道，规避 14444 root socket 的 `u:r:ueventd:s0` 上下文无法运行 `lspctl` 的问题。
- 修复 LSPosed 状态误判：严格以 `lspctl status` 的 `System server: connected` 为准；已就绪时按钮自动禁用。
- 修复 Shizuku 授权体验：点击 Shizuku 行直接在应用内弹原生“始终允许”授权框，不再误跳转 App；区分 Shizuku 应用授权与 KernelSU/SukiSU 的 Shell `su` 授权，任一失效时明确显示“请先获取 Shizuku 授权”，不再误报“已授权”。
- 设置页检查更新增加 jsDelivr 备用接口；未发布更新提示“当前已是最新版本”，不再误报更新失败。
- 界面：自绘 `CapsuleSwitch` 修复自动检查更新开关样式；浅色主题改为图标同款双主色；图标缩小留白；主页新增机型识别；“开机时间”改为“开机时长”。
- 文档：README 同步 Magic5 系列、Magic VS3、荣耀 100 系列同内核兼容范围与 1.0.4 说明。

注意：临时 Root 在完整重启后失效。LSPosed 需要在每次重新取得临时 Root 后按下方流程恢复。仅供个人自有设备技术研究使用。

---

## 完整安装 LSPosed 流程（临时 Root 环境）

前置条件：

1. 已用 HAN Root 完成一键临时 Root，KernelSU / SukiSU 已加载，`su -c id` 返回 `uid=0` 且 context 为 `u:r:ksu:s0`。
2. 已启动 Shizuku，并在 Shizuku 中授权 HAN Root。
3. 已在 KernelSU / SukiSU 管理器中授权 Shell 的 root 权限。Shizuku 应用授权与 Shell `su` 授权是两个独立步骤，缺一不可。
4. 已安装独立 Zygisksu / ZygiskNext 模块和 LSPosed（Zygisk 版）模块。
5. **必须关闭或卸载 KernelSU / SukiSU 内置 Zygisk（NyaZygisk）**。内置 Zygisk 与独立 Zygisksu 冲突，会在 daemon 启动或 zygote 重启时触发 `AP_S_PANIC` 导致完整重启、丢失临时 Root。

标准流程：

1. 在 KernelSU / SukiSU 管理器中关闭内置 Zygisk，必要时软重启一次使设置生效。
2. 确认独立 Zygisksu 已接管注入链。执行：
   ```sh
   /data/adb/ksu/bin/znctl status
   ```
   应看到 `zygote_states:2`、`inject_state:1`，`modules64/modules32` 中包含 `zygisk_lsposed`，且 `modules_with_issue:0`。若显示 `Last injection failed` / `failed to connect` / `zygote_states:0`，执行：
   ```sh
   ksud soft-reboot
   ```
   等待设备恢复后再次检查。`ksud soft-reboot` 在关闭内置 Zygisk 后不会丢失临时 Root。
3. 手动拉起 LSPosed daemon（必须走 Shizuku 的 `su`，不能走 App 的 14444 root socket）：
   ```sh
   su -c "setsid /data/adb/modules/zygisk_lsposed/daemon --force >/data/local/tmp/han_lspd.log 2>&1 < /dev/null &"
   ```
   稍等后执行 `lspctl status`，应能返回 LSPosed 版本信息。
4. 软重启 zygote 完成 system_server 注入：
   ```sh
   su -c "setprop ctl.restart zygote"
   ```
   设备会短暂离线，等待重新连接。
5. 验证：
   ```sh
   /data/adb/ksu/bin/lspctl status
   ```
   出现 `System server: connected` 即表示 LSPosed 已完全生效。
6. 回到 HAN Root，按钮显示“LSPosed 已就绪”并置灰，表示本开机周期内已成功。若仍显示“修复 LSPosed”，可直接点击该按钮，App 会自动执行上述第 2～5 步。

排查要点：

- `sys.resettype=abnormal:AP_S_PANIC` 或 `ro.boot.init_fatal_panic=true` 表示发生了内核 panic，通常是没有关掉内置 Zygisk。
- `sys.boot.reason.last=reboot` 本身不足以判断原因，需结合上面的 panic 字段。
- 若 Shizuku 未授权或 Shell 的 `su` 授权被撤销，App 会显示“请先获取 Shizuku 授权”；重新授权后再点修复。
- 完整重启后临时 Root、KernelSU 模块和 LSPosed 注入链都会失效，需要重新一键 Root 并从第 1 步开始。
