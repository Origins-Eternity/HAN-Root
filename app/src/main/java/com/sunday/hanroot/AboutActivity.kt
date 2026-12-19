package com.sunday.hanroot

import android.graphics.Color
import android.graphics.Typeface
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.method.LinkMovementMethod
import android.text.style.ForegroundColorSpan
import android.text.style.LeadingMarginSpan
import android.text.style.StyleSpan
import android.text.style.URLSpan
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

class AboutActivity : AppCompatActivity() {

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)

        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (e: Exception) {
            ""
        }
        findViewById<TextView>(R.id.aboutVersion).text =
            getString(R.string.about_version_format, version.ifEmpty { "-" })

        // about_content 末尾原本带了一段“免责声明：”，这里拆成独立卡片，不重复显示
        val intro = getString(R.string.about_content)
            .substringBefore("免责声明：")
            .substringBefore("Disclaimer:")
            .trim()
        setIndented(findViewById(R.id.aboutIntro), intro)
        setIndented(findViewById(R.id.aboutCredits), getString(R.string.thanks_content), linkify = true)
        setIndented(findViewById(R.id.aboutLicense), getString(R.string.license_content))
        setIndented(findViewById(R.id.aboutFreeNotice), getString(R.string.free_notice_content))

        findViewById<View>(R.id.btnBack).setOnClickListener { finish() }
    }

    /** 每个段落首行缩进两个字符，段内换行不重复缩进；致谢段落附带可点击链接 */
    private fun setIndented(tv: TextView, text: String, linkify: Boolean = false) {
        val indent = (12 * resources.displayMetrics.density).toInt()
        val sb = SpannableStringBuilder()
        text.split(Regex("\\n\\s*\\n")).forEachIndexed { index, paragraph ->
            if (index > 0) sb.append("\n\n")
            val start = sb.length
            sb.append(paragraph.trim())
            sb.setSpan(
                LeadingMarginSpan.Standard(indent * 2, 0),
                start, sb.length,
                Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
            )
        }
        if (linkify) applyCreditLinks(sb)
        tv.text = sb
        if (linkify) {
            tv.movementMethod = LinkMovementMethod.getInstance()
            tv.highlightColor = Color.TRANSPARENT
        }
    }

    /** 致谢里的项目名 → 对应开源仓库/搜索页 */
    private fun applyCreditLinks(sb: SpannableStringBuilder) {
        val linkColor = ContextCompat.getColor(this, R.color.primary)
        val links = arrayOf(
            "UAR / CVE-2026-143204" to "https://github.com/search?q=CVE-2026-143204",
            "UAR / CVE-2026-143204 upstream researchers" to "https://github.com/search?q=CVE-2026-143204",
            "UAR / CVE-2026-143204 上游研究者" to "https://github.com/search?q=CVE-2026-143204",
            "GhostLock" to "https://github.com/search?q=GhostLock+Android+root",
            "Sakuramoe233/magic5-one-click-root" to "https://github.com/Sakuramoe233/magic5-one-click-root",
            "BakaSU / ReSukiSU" to "https://github.com/Baka-SU/BakaSU",
            "KernelSU" to "https://github.com/tiann/KernelSU",
            "SukiSU Nova" to "https://github.com/SukiSU-Ultra/SukiSU-Ultra",
            "HOneClick" to "https://github.com/search?q=HOneClick"
        )
        for ((label, url) in links) {
            val start = sb.indexOf(label)
            if (start >= 0) {
                val end = start + label.length
                sb.setSpan(URLSpan(url), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(StyleSpan(Typeface.BOLD), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                sb.setSpan(ForegroundColorSpan(linkColor), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
    }
}
