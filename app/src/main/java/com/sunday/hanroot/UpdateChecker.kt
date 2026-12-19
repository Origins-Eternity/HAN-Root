package com.sunday.hanroot

import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL

object UpdateChecker {

    data class ReleaseInfo(
        val tag: String,
        val name: String,
        val body: String,
        val htmlUrl: String,
        val apkUrl: String
    )

    private const val LATEST_API =
        "https://api.github.com/repos/Origins-Eternity/HAN-Root/releases/latest"
    // 备用：jsDelivr 代理仓库内的 version.json（国内可达，api.github.com 被劫持时使用）
    private const val FALLBACK_JSON =
        "https://cdn.jsdelivr.net/gh/Origins-Eternity/HAN-Root@main/version.json"

    /** 依次尝试 GitHub API 与 jsDelivr 备用接口；返回 null 表示尚未发布更新 */
    fun fetchLatest(): Result<ReleaseInfo?> {
        val primary = runCatching { fetchFrom(LATEST_API) { parseRelease(it) } }
        if (primary.isSuccess) return Result.success(primary.getOrNull())
        val fallback = runCatching { fetchFrom(FALLBACK_JSON) { parseVersionJson(it) } }
        if (fallback.isSuccess) return Result.success(fallback.getOrNull())
        // 任一接口明确返回 404：服务可达但未发布更新，视为已是最新版本
        val errs = listOf(primary.exceptionOrNull(), fallback.exceptionOrNull())
        if (errs.any { it?.message?.contains("HTTP 404") == true }) {
            return Result.success(null)
        }
        // 其余失败给出友好提示（网络不可达 / 服务错误）
        val cause = fallback.exceptionOrNull() ?: primary.exceptionOrNull()
        return Result.failure(friendlyError(cause))
    }

    private fun fetchFrom(url: String, parse: (String) -> ReleaseInfo): ReleaseInfo {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "HAN-Root")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            return parse(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun parseRelease(text: String): ReleaseInfo {
        val obj = JSONObject(text)
        var apkUrl = ""
        val assets = obj.optJSONArray("assets")
        if (assets != null) {
            for (i in 0 until assets.length()) {
                val asset = assets.getJSONObject(i)
                if (asset.optString("name").endsWith(".apk", ignoreCase = true)) {
                    apkUrl = asset.optString("browser_download_url")
                    if (apkUrl.isNotEmpty()) break
                }
            }
        }
        return ReleaseInfo(
            tag = obj.optString("tag_name"),
            name = obj.optString("name"),
            body = obj.optString("body").trim(),
            htmlUrl = obj.optString("html_url"),
            apkUrl = apkUrl
        )
    }

    private fun parseVersionJson(text: String): ReleaseInfo {
        val obj = JSONObject(text)
        return ReleaseInfo(
            tag = obj.optString("tag"),
            name = obj.optString("name"),
            body = obj.optString("notes").trim(),
            htmlUrl = obj.optString("htmlUrl"),
            apkUrl = obj.optString("apkUrl")
        )
    }

    /** 把底层网络异常转成用户可理解的中文提示 */
    private fun friendlyError(cause: Throwable?): Throwable {
        val msg = cause?.message ?: ""
        val text = when {
            cause is java.net.SocketTimeoutException ||
                cause is java.net.ConnectException ||
                msg.contains("Failed to connect", true) ||
                msg.contains("HTTP 000") ->
                "网络不可达，请检查网络后重试"
            msg.contains("HTTP 404") -> "更新信息暂未发布，请稍后再试"
            msg.contains("HTTP", true) -> "更新服务暂不可用，请稍后再试"
            else -> "无法连接更新服务"
        }
        return IllegalStateException(text)
    }

    fun isNewer(latestTag: String, currentVersion: String): Boolean {
        val a = versionParts(latestTag)
        val b = versionParts(currentVersion)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0 }
            val y = b.getOrElse(i) { 0 }
            if (x != y) return x > y
        }
        return false
    }

    /**
     * dev 构建与正式版可能共用同一个数字版本（例如 dev 1.0.5 与 release v1.0.5）。
     * 这种情况下普通 isNewer 会返回 false，测试机就收不到正式版发布提示。
     * 因此 dev 版把“数字版本相同”的正式 tag 也视为可更新；
     * 正式版之间仍保持原有逻辑，只有更高版本才提示。
     */
    fun isUpdateAvailable(latestTag: String, currentVersion: String, devBuild: Boolean): Boolean {
        if (isNewer(latestTag, currentVersion)) return true
        return devBuild && sameNumericVersion(latestTag, currentVersion)
    }

    fun sameNumericVersion(latestTag: String, currentVersion: String): Boolean {
        val a = versionParts(latestTag)
        val b = versionParts(currentVersion)
        return a.isNotEmpty() && a == b
    }

    private fun versionParts(v: String): List<Int> =
        v.trim().removePrefix("v").removePrefix("V")
            .split(Regex("[^0-9]+"))
            .filter { it.isNotEmpty() }
            .map { it.toIntOrNull() ?: 0 }
}
