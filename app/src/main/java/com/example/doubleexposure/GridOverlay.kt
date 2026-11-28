package com.example.doubleexposure

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View

/** Reference grid drawn exactly over the displayed image. level: 0 = off, 1 = 3x3, 2 = golden ratio */
class GridOverlay @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    /** Returns the rectangle (in this view's coordinates) where the image is drawn. */
    var rectProvider: (() -> RectF)? = null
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
        val r = rectProvider?.invoke() ?: return
        if (r.width() <= 0f || r.height() <= 0f) return
        val t = if (level == 1) floatArrayOf(1f / 3, 2f / 3) else floatArrayOf(0.382f, 0.618f)
        for (f in t) {
            val x = r.left + r.width() * f
            val y = r.top + r.height() * f
            canvas.drawLine(x, r.top, x, r.bottom, shadow)
            canvas.drawLine(r.left, y, r.right, y, shadow)
            canvas.drawLine(x, r.top, x, r.bottom, line)
            canvas.drawLine(r.left, y, r.right, y, line)
        }
        canvas.drawRect(r, line)
    }
}
