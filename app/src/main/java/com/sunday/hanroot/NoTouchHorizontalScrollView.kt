package com.sunday.hanroot

import android.content.Context
import android.util.AttributeSet
import android.view.MotionEvent
import android.widget.HorizontalScrollView

/**
 * 只接受代码 scrollTo 切页，不接管用户触摸手势：
 * 避免内容区横向误滑切页，同时保留子 View 的点击与外层纵向滚动。
 */
class NoTouchHorizontalScrollView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : HorizontalScrollView(context, attrs) {
    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean = false

    override fun onTouchEvent(ev: MotionEvent): Boolean = false
}
