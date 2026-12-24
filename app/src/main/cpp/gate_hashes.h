#ifndef HANROOT_GATE_HASHES_H
#define HANROOT_GATE_HASHES_H

/*
 * 完整性基准值，由 build-gate.sh 在每次构建时自动更新。
 * GATE_CERT_SHA256: 官方签名证书 DER 的 SHA-256（同一 keystore 恒定不变）
 * GATE_DEX_SHA256 : classes.dex 的 SHA-256（每次 Kotlin 源码变化都会变）
 * GATE_DEX_CRC32  : classes.dex 的 CRC32（同上）
 */
#define GATE_CERT_SHA256 "d30fb471dff899b9ed80ceee18af89d98ba7a8510ee8347f681face1b1ba3f12"
#define GATE_DEX_SHA256  "41c9677677e91c4938e846b75504bf518fcfb8cb682f783a82445f8cacb82f03"
#define GATE_DEX_CRC32   0xb3d6d967u

#endif /* HANROOT_GATE_HASHES_H */
