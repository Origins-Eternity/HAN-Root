package com.sunday.hanroot

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.animation.DecelerateInterpolator
import androidx.core.content.ContextCompat

/**
 * 仿 Element Plus 风格的胶囊开关：轨道 40x20dp、圆点直径 16dp、四周留 2dp，
 * 圆点完整包在轨道内部，不会突出。开=primary 色带白色对勾，关=灰色纯白点。
 *
 * 用 Canvas 自绘，尺寸完全可控，绕开 SwitchCompat 在不同主题下 track/thumb
 * intrinsic size 塌陷导致圆点突出的问题。
 */
class CapsuleSwitch @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    var isChecked: Boolean = false
        set(value) {
            if (field != value) {
                field = value
                animateThumb()
            }
        }

    fun interface OnCheckedChangeListener {
        fun onCheckedChanged(checked: Boolean)
    }

    var onCheckedChangeListener: OnCheckedChangeListener? = null

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val trackW = dp(46f)
    private val trackH = dp(26f)
    private val radius = trackH / 2f
    private val thumbR = dp(10f)
    private val inset = (trackH - thumbR * 2) / 2f  // 轨道内上下留白，圆点完整包住

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val thumbPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val checkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        style = Paint.Style.STROKE
        strokeWidth = dp(2.2f)
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
    }
    private val trackRect = RectF()
    private val checkPath = Path()

    // 0=关(圆点在左) 1=开(圆点在右)，用于滑动动画
    private var progress = 0f
    private var animator: ValueAnimator? = null

    private val colorOn: Int get() = ContextCompat.getColor(context, R.color.primary)
    private val colorOff: Int get() = ContextCompat.getColor(context, R.color.switch_track_off)

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = (trackW + paddingLeft + paddingRight).toInt()
        val h = (trackH + paddingTop + paddingBottom).toInt()
        setMeasuredDimension(resolveSize(w, widthMeasureSpec), resolveSize(h, heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        val left = paddingLeft.toFloat()
        val top = paddingTop.toFloat()
        trackRect.set(left, top, left + trackW, top + trackH)

        // 轨道：颜色随进度在关色/开色之间过渡
        trackPaint.color = blend(colorOff, colorOn, progress)
        canvas.drawRoundRect(trackRect, radius, radius, trackPaint)

        // 圆点：从左侧 inset 滑到右侧，始终在轨道内部
        val thumbX = left + inset + thumbR + (trackW - inset * 2 - thumbR * 2) * progress
        val thumbY = top + trackH / 2f
        canvas.drawCircle(thumbX, thumbY, thumbR, thumbPaint)

        // 对勾：仅开启时显示，位于白色圆点中心
        if (progress > 0.35f) {
            checkPaint.alpha = (255 * ((progress - 0.35f) / 0.65f)).toInt().coerceIn(0, 255)
            val s = thumbR * 0.52f
            checkPath.reset()
            checkPath.moveTo(thumbX - s, thumbY)
            checkPath.lineTo(thumbX - s * 0.15f, thumbY + s * 0.75f)
            checkPath.lineTo(thumbX + s, thumbY - s * 0.7f)
            canvas.drawPath(checkPath, checkPaint)
            checkPaint.alpha = 255
        }
    }

    private fun blend(c1: Int, c2: Int, t: Float): Int {
        val r = (Color.red(c1) + (Color.red(c2) - Color.red(c1)) * t).toInt()
        val g = (Color.green(c1) + (Color.green(c2) - Color.green(c1)) * t).toInt()
        val b = (Color.blue(c1) + (Color.blue(c2) - Color.blue(c1)) * t).toInt()
        return Color.rgb(r, g, b)
    }

    private fun animateThumb() {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(progress, if (isChecked) 1f else 0f).apply {
            duration = 220
            interpolator = DecelerateInterpolator(1.2f)
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    /** 初始化静默设置，不触发回调、不做动画 */
    fun setCheckedSilently(checked: Boolean) {
        isChecked = checked
        progress = if (checked) 1f else 0f
        invalidate()
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        when (event.actionMasked) {
            MotionEvent.ACTION_UP -> {
                isChecked = !isChecked
                onCheckedChangeListener?.onCheckedChanged(isChecked)
                performClick()
                return true
            }
        }
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }

    override fun onDetachedFromWindow() {
        animator?.cancel()
        super.onDetachedFromWindow()
    }
}
