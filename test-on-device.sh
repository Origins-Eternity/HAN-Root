#!/bin/bash
# 在真机上验证 App 的 native 二进制（提权成功后运行）。
# 用法: bash MagiskRootTool/test-on-device.sh
ROOT="/c/Users/Sunday/WorkBuddy AI/2026-12-10-15-43-52"
ADB="$ROOT/tools/platform-tools/adb.exe"
BIN="$ROOT/MagiskRootTool/app/src/main/assets/bin"
DEV=/data/local/tmp
export MSYS_NO_PATHCONV=1
rshell() { printf '%s\n' "$1" | "$ADB" shell "nc 127.0.0.1 14444" 2>/dev/null | tr -d '\r'; }

echo "[test] 0. root 检查"
rshell "id" | grep -q "uid=0" || { echo "NO_ROOT — 先跑 uarbuild/auto_run.sh 提权"; exit 1; }

echo "[test] 1. push App 的 native 二进制到设备"
for f in ko_patch pwn_stage root_payload ksu-magic5-35257-uapi6.ko; do
  "$ADB" push "$BIN/$f" "$DEV/app_$f" >/dev/null 2>&1 || { echo "push $f FAILED"; exit 1; }
done
rshell "chmod 755 $DEV/app_ko_patch $DEV/app_pwn_stage $DEV/app_root_payload"

echo "[test] 2. dump 本次 kallsyms (root)"
rshell "echo 0 > /proc/sys/kernel/kptr_restrict; cat /proc/kallsyms > $DEV/app_ks.txt; chmod 666 $DEV/app_ks.txt; wc -l $DEV/app_ks.txt"

echo "[test] 3. 验证 ko_patch (C 版) — 期望 patched=207"
rshell "$DEV/app_ko_patch $DEV/app_ksu-magic5-35257-uapi6.ko $DEV/app_ksu_final.ko $DEV/app_ks.txt"

echo "[test] 4. 校验 patch 结果"
rshell "echo ===UND===; readelf -s $DEV/app_ksu_final.ko 2>/dev/null | grep -c ' UND ' || echo 'no readelf'; echo ===SIZE===; ls -l $DEV/app_ksu_final.ko"

echo "[test] 5. (可选) 加载验证 — 关 panic + 后台 insmod"
read -p "是否加载 ko 验证? (y/N): " ans
if [ "$ans" = "y" ]; then
  rshell "echo 0 > /proc/sys/kernel/panic_on_oops 2>/dev/null; echo 0 > /proc/sys/kernel/hung_task_panic 2>/dev/null; echo 0 > /sys/module/module/parameters/sig_enforce 2>/dev/null; dmesg -c >/dev/null 2>&1; (setsid insmod $DEV/app_ksu_final.ko > $DEV/app_insmod.out 2>&1 &); echo launched"
  sleep 4
  rshell "echo ===MOD===; grep -i kernelsu /proc/modules || echo NO_MODULE; echo ===DM===; dmesg | grep -aiE 'KernelSU|manager' | tail -8"
fi

echo "[test] done"
