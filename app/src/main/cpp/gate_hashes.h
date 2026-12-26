#ifndef HANROOT_GATE_HASHES_H
#define HANROOT_GATE_HASHES_H

/*
 * 完整性基准值，由 build-gate.sh 在每次构建时自动更新。
 * GATE_CERT_SHA256: 官方签名证书 DER 的 SHA-256（同一 keystore 恒定不变）
 * GATE_DEX_SHA256 : classes.dex 的 SHA-256（每次 Kotlin 源码变化都会变）
 * GATE_DEX_CRC32  : classes.dex 的 CRC32（同上）
 */
#define GATE_CERT_SHA256 "d30fb471dff899b9ed80ceee18af89d98ba7a8510ee8347f681face1b1ba3f12"
#define GATE_DEX_SHA256  "bc8ec42a5767956e93a3944ff6b39693ab3f274cbbe08e79c1f456cfe91ae355"
#define GATE_DEX_CRC32   0x8e5e36acu

#endif /* HANROOT_GATE_HASHES_H */
