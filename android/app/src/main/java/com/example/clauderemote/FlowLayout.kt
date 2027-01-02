package com.example.clauderemote

import android.content.Context
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup

/**
 * 自动换行的行布局：审批卡片的操作按钮在窄屏手机上放不下一行时折到第二行，
 * 避免最后一个按钮被裁掉（LinearLayout 横向不会换行）。
 */
class FlowLayout @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) : ViewGroup(context, attrs) {
    private val hGap = (8 * resources.displayMetrics.density).toInt()
    private val vGap = (8 * resources.displayMetrics.density).toInt()

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val widthSize = MeasureSpec.getSize(widthMeasureSpec)
        val widthMode = MeasureSpec.getMode(widthMeasureSpec)
        val hPad = paddingLeft + paddingRight
        val avail = if (widthMode == MeasureSpec.UNSPECIFIED) Int.MAX_VALUE else (widthSize - hPad).coerceAtLeast(0)
        var rowW = 0
        var rowH = 0
        var totalH = 0
        var maxW = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == GONE) continue
            measureChildWithMargins(c, MeasureSpec.makeMeasureSpec(avail, MeasureSpec.AT_MOST), 0, MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED), 0)
            val lp = c.layoutParams as MarginLayoutParams
            val cw = c.measuredWidth + lp.leftMargin + lp.rightMargin
            val ch = c.measuredHeight + lp.topMargin + lp.bottomMargin
            if (rowW > 0 && rowW + hGap + cw > avail) {
                totalH += rowH + vGap
                maxW = maxOf(maxW, rowW)
                rowW = cw
                rowH = ch
            } else {
                rowW = if (rowW == 0) cw else rowW + hGap + cw
                rowH = maxOf(rowH, ch)
            }
        }
        maxW = maxOf(maxW, rowW)
        totalH += rowH
        val desiredW = maxW + hPad
        val w = when (widthMode) {
            MeasureSpec.EXACTLY -> widthSize
            MeasureSpec.AT_MOST -> minOf(widthSize, desiredW)
            else -> desiredW
        }
        setMeasuredDimension(w, totalH + paddingTop + paddingBottom)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val left0 = paddingLeft
        val right = r - l - paddingRight
        var x = left0
        var y = paddingTop
        var rowH = 0
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            if (c.visibility == GONE) continue
            val lp = c.layoutParams as MarginLayoutParams
            val cw = c.measuredWidth + lp.leftMargin + lp.rightMargin
            val ch = c.measuredHeight + lp.topMargin + lp.bottomMargin
            if (x > left0 && x + cw > right) {
                x = left0
                y += rowH + vGap
                rowH = 0
            }
            c.layout(x + lp.leftMargin, y + lp.topMargin, x + lp.leftMargin + c.measuredWidth, y + lp.topMargin + c.measuredHeight)
            x += cw + hGap
            rowH = maxOf(rowH, ch)
        }
    }

    override fun generateDefaultLayoutParams(): LayoutParams = MarginLayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT)
    override fun generateLayoutParams(p: LayoutParams): LayoutParams = MarginLayoutParams(p)
    override fun generateLayoutParams(attrs: AttributeSet?): LayoutParams = MarginLayoutParams(context, attrs)
    override fun checkLayoutParams(p: LayoutParams): Boolean = p is MarginLayoutParams
}
