#ifndef HANROOT_GATE_HASHES_H
#define HANROOT_GATE_HASHES_H

/*
 * 完整性基准值，由 build-gate.sh 在每次构建时自动更新。
 * GATE_CERT_SHA256: 官方签名证书 DER 的 SHA-256（同一 keystore 恒定不变）
 * GATE_DEX_SHA256 : classes.dex 的 SHA-256（每次 Kotlin 源码变化都会变）
 * GATE_DEX_CRC32  : classes.dex 的 CRC32（同上）
 */
#define GATE_CERT_SHA256 "d30fb471dff899b9ed80ceee18af89d98ba7a8510ee8347f681face1b1ba3f12"
#define GATE_DEX_SHA256  "58a6927cfc9a2c43c38c5e1d6e76985b5b9091b1cea42bb060a7c2cc336c04dd"
#define GATE_DEX_CRC32   0x3b5c0b00u

#endif /* HANROOT_GATE_HASHES_H */
