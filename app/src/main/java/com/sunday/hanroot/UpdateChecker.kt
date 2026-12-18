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

    fun fetchLatest(): Result<ReleaseInfo> = runCatching {
        val conn = (URL(LATEST_API).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 8_000
            setRequestProperty("Accept", "application/vnd.github+json")
            setRequestProperty("User-Agent", "HAN-Root")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) throw IllegalStateException("HTTP $code")
            val text = conn.inputStream.bufferedReader().use { it.readText() }
            val obj = JSONObject(text)
            var apkUrl = ""
            val assets = obj.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val asset = assets.getJSONObject(i)
                    val name = asset.optString("name")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = asset.optString("browser_download_url")
                        if (apkUrl.isNotEmpty()) break
                    }
                }
            }
            ReleaseInfo(
                tag = obj.optString("tag_name"),
                name = obj.optString("name"),
                body = obj.optString("body").trim(),
                htmlUrl = obj.optString("html_url"),
                apkUrl = apkUrl
            )
        } finally {
            conn.disconnect()
        }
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

    private fun versionParts(v: String): List<Int> =
        v.trim().removePrefix("v").removePrefix("V")
            .split(Regex("[^0-9]+"))
            .filter { it.isNotEmpty() }
            .map { it.toIntOrNull() ?: 0 }
}
