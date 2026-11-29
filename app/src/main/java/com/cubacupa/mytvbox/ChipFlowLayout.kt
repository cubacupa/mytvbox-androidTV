package com.cubacupa.mytvbox

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup

/** 简易流式布局：搜索历史 chip 一行放不下就换行。项目没有 flexbox 依赖，自己实现。 */
class ChipFlowLayout @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0,
) : ViewGroup(context, attrs, defStyleAttr) {

    private val gapH = (8 * resources.displayMetrics.density).toInt()
    private val gapV = (10 * resources.displayMetrics.density).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val available = (widthSize - paddingLeft - paddingRight).coerceAtLeast(0)
        var x = 0
        var rowHeight = 0
        var totalHeight = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            measureChildWithin(child, available)
            val w = child.measuredWidth
            val h = child.measuredHeight
            if (x > 0 && x + gapH + w > available) {
                totalHeight += rowHeight + gapV
                x = 0
                rowHeight = 0
            }
            x += (if (x > 0) gapH else 0) + w
            if (h > rowHeight) rowHeight = h
        }
        totalHeight += rowHeight
        setMeasuredDimension(
            widthSize,
            resolveSize(totalHeight + paddingTop + paddingBottom, heightMeasureSpec),
        )
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val available = (r - l - paddingLeft - paddingRight).coerceAtLeast(0)
        var x = paddingLeft
        var y = paddingTop
        var rowHeight = 0
        for (i in 0 until childCount) {
            val child = getChildAt(i)
            if (child.visibility == View.GONE) continue
            val w = child.measuredWidth
            val h = child.measuredHeight
            if (x > paddingLeft && x + w > paddingLeft + available) {
                x = paddingLeft
                y += rowHeight + gapV
                rowHeight = 0
            }
            child.layout(x, y, x + w, y + h)
            x += w + gapH
            if (h > rowHeight) rowHeight = h
        }
    }

    private fun measureChildWithin(child: View, available: Int) {
        val lp = child.layoutParams
        val wSpec = getChildMeasureSpec(
            MeasureSpec.makeMeasureSpec(available, MeasureSpec.AT_MOST), 0, lp.width,
        )
        val hSpec = getChildMeasureSpec(
            MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), 0, lp.height,
        )
        child.measure(wSpec, hSpec)
    }
}
