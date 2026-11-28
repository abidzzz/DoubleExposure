package com.example.doubleexposure

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.widget.ImageView

/** Reference grid drawn exactly over the displayed image. level: 0 = off, 1 = 3x3, 2 = 4x4 */
class GridOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    var target: ImageView? = null
    var level = 0

    private val dp = resources.displayMetrics.density
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xCCFFFFFF.toInt()
        strokeWidth = 1.2f * dp
        style = Paint.Style.STROKE
    }
    private val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0x66000000
        strokeWidth = 2.4f * dp
        style = Paint.Style.STROKE
    }

    override fun onDraw(canvas: Canvas) {
        if (level == 0) return
        val t = target ?: return
        val d = t.drawable ?: return
        val r = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        t.imageMatrix.mapRect(r)
        val n = if (level == 1) 3 else 4
        for (i in 1 until n) {
            val x = r.left + r.width() * i / n
            val y = r.top + r.height() * i / n
            canvas.drawLine(x, r.top, x, r.bottom, shadow)
            canvas.drawLine(r.left, y, r.right, y, shadow)
            canvas.drawLine(x, r.top, x, r.bottom, line)
            canvas.drawLine(r.left, y, r.right, y, line)
        }
        canvas.drawRect(r, line)
    }
}
