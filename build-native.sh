#!/bin/sh
# 重新编译 assets/bin 下的 arm64 静态二进制。
# 需要在有 Android NDK r28c 的环境运行；Windows 下用 Git Bash。
set -eu
ROOT="$(cd "$(dirname "$0")" && pwd)"
PROJ="$(cd "$ROOT/.." && pwd)"
NDK="${ANDROID_NDK_HOME:-$PROJ/tools/android-ndk-r28c}"
CC="$(find "$NDK/toolchains/llvm/prebuilt" -type f -name aarch64-linux-android29-clang | head -1)"
if [ -z "$CC" ]; then echo "clang not found under $NDK" >&2; exit 1; fi

BIN="$ROOT/app/src/main/assets/bin"
mkdir -p "$BIN"

echo "[1/3] ko_patch (ELF64 符号重定位工具)"
"$CC" -static -O2 -o "$BIN/ko_patch" "$ROOT/app/src/main/c/ko_patch.c"

echo "[2/3] pwn_stage + root_payload (从 uarbuild 源码)"
UAR="$PROJ/uarbuild"
"$CC" -static -O2 -pthread -I "$UAR" -o "$BIN/pwn_stage" "$UAR/pwn_stage.c"
"$CC" -static -O2 -o "$BIN/root_payload" "$UAR/root_payload.c"

echo "[3/3] KernelSU ko (从成品包)"
cp -f "$PROJ/pgt/ksu-magic5-35257-uapi6.ko" "$BIN/"

ls -la "$BIN"
echo "Done. 注意：偏移量写死在 uarbuild/kernel_params.h，换内核需重新适配。"
