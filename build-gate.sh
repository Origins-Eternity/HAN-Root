#!/bin/sh
# HAN Root 本地 Release 构建脚本（Git Bash / Windows）
# 关键点：native gate 里写死了 classes.dex 的 SHA-256/CRC32，
# 所以采用两遍构建：第一遍拿到最终 DEX -> 回填哈希重编 .so -> 第二遍产出正式包。
set -eu
ROOT="$(cd "$(dirname "$0")" && pwd)"
NDK="${ANDROID_NDK_HOME:-C:/Users/Sunday/WorkBuddy AI/2026-12-10-15-43-52/tools/android-ndk-r28c}"
CC="$NDK/toolchains/llvm/prebuilt/windows-x86_64/bin/aarch64-linux-android26-clang++"
HDR="$ROOT/app/src/main/cpp/gate_hashes.h"
SO="$ROOT/app/src/main/jniLibs/arm64-v8a/libnativegate.so"
APK_OUT="$ROOT/app/build/outputs/apk/release"

echo "[1/6] 用当前哈希编译 libnativegate.so"
"$CC" -shared -fPIC -O2 -std=c++11 -static-libstdc++ -o "$SO" "$ROOT/app/src/main/cpp/native_gate.cpp" -lz

echo "[2/6] 第一遍 assembleRelease（拿到最终 classes.dex）"
(cd "$ROOT" && ./gradlew assembleRelease --console=plain -q)

APK=$(find "$APK_OUT" -name '*.apk' | head -1)
echo "  APK: $APK"

echo "[3/6] 计算 classes.dex SHA-256 / CRC32"
read DEX_SHA DEX_CRC <<EOF
$(python -c "
import zipfile,hashlib,zlib,sys
z=zipfile.ZipFile(sys.argv[1]); d=z.read('classes.dex')
print(hashlib.sha256(d).hexdigest(), format(zlib.crc32(d)&0xffffffff,'08x'))
" "$APK")
EOF
echo "  SHA256=$DEX_SHA  CRC32=0x$DEX_CRC"

echo "[4/6] 回填真实哈希到 gate_hashes.h"
python - "$HDR" "$DEX_SHA" "$DEX_CRC" <<'PY'
import re,sys
p,sha,crc=sys.argv[1],sys.argv[2],sys.argv[3]
s=open(p,encoding='utf-8').read()
s=re.sub(r'#define GATE_DEX_SHA256\s+"[0-9a-f]+"', '#define GATE_DEX_SHA256  "%s"'%sha, s)
s=re.sub(r'#define GATE_DEX_CRC32\s+0x[0-9a-f]+u', '#define GATE_DEX_CRC32   0x%su'%crc, s)
open(p,'w',encoding='utf-8').write(s)
PY

echo "[5/6] 用真实哈希重编 .so"
"$CC" -shared -fPIC -O2 -std=c++11 -static-libstdc++ -o "$SO" "$ROOT/app/src/main/cpp/native_gate.cpp" -lz

echo "[6/6] 第二遍 assembleRelease（产出正式包）"
(cd "$ROOT" && ./gradlew assembleRelease --console=plain -q)

# 校验第二遍 DEX 与第一遍一致（Kotlin 未改则必然一致）
DEX_SHA2=$(python -c "
import zipfile,hashlib,sys
z=zipfile.ZipFile(sys.argv[1]); print(hashlib.sha256(z.read('classes.dex')).hexdigest())
" "$APK")
if [ "$DEX_SHA" != "$DEX_SHA2" ]; then
    echo "ERROR: DEX 哈希两遍不一致（$DEX_SHA != $DEX_SHA2），请重跑本脚本" >&2
    exit 1
fi
echo "OK: DEX 哈希一致，正式包已就绪：$APK"
ls -la "$APK_OUT"
