package com.sunday.hanroot

/**
 * Native 完整性闸门。
 *
 * 把「免费声明是否弹出」「APK 签名/DEX 是否被篡改」的判断全部下沉到
 * libnativegate.so：smali 层只剩一个 JNI 调用，看不到任何 if 分支或明文哈希，
 * 攻击者改 smali 无效，必须分析 .so 或动态 Hook native 函数，门槛更高。
 *
 * 校验失败时 native 侧静默不回调，不弹任何提示、不写敏感日志。
 */
object NativeGate {

    init {
        System.loadLibrary("nativegate")
    }

    /**
     * 由 native 判断是否展示免费/反倒卖声明。
     * 标记文件逻辑与 legacy 迁移都在 native 内完成；只有需要展示时才回调 [onShow]。
     *
     * @param filesDir app 私有 files 目录（存放 native 标记文件）
     * @param seed     token 派生种子（用包名，保证换包名后标记失效）
     * @param legacyShown 旧 SharedPreferences 的 free_notice_shown，用于一次性静默迁移
     */
    external fun maybeShowNotice(
        filesDir: String,
        seed: String,
        legacyShown: Boolean,
        onShow: Runnable
    )

    /** 点击「不再提示」：由 native 写入带 token 的标记文件 */
    external fun markNoticeShown(filesDir: String, seed: String)

    /**
     * 完整性闸门：native 校验签名证书 SHA-256 + classes.dex SHA-256/CRC32。
     * 通过才回调 [onPass] 继续 Root 流程，失败静默返回（不弹提示、不落日志）。
     *
     * @param apkPath 当前 APK 路径（applicationInfo.sourceDir）
     */
    external fun runGuarded(apkPath: String, onPass: Runnable)
}
