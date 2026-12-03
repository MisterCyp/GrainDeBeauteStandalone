package com.grainbeaute.samlab

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.view.MotionEvent
import android.view.View

internal class PointView(context: Context, private val photo: Bitmap, private val onPoint: (PointF) -> Unit) : View(context) {
    var mask: Bitmap? = null
    var outline: Bitmap? = null
    var unetOutline: Bitmap? = null
    var showMask = true
    var showOutline = true
    var showUnetOutline = true
    var point: PointF? = null
    private var moving = false
    private val frame = RectF()
    private val imagePaint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val maskPaint = Paint(Paint.FILTER_BITMAP_FLAG).apply {
        colorFilter = PorterDuffColorFilter(Color.rgb(0, 220, 245), PorterDuff.Mode.SRC_IN)
        alpha = 115
    }
    private val dot = Paint(Paint.ANTI_ALIAS_FLAG)

    override fun onDraw(canvas: Canvas) {
        val scale = minOf(width.toFloat() / photo.width, height.toFloat() / photo.height)
        val w = photo.width * scale
        val h = photo.height * scale
        frame.set((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
        canvas.drawBitmap(photo, null, frame, imagePaint)
        if (showMask && !moving) mask?.let { canvas.drawBitmap(it, null, frame, maskPaint) }
        if (showOutline) outline?.let { canvas.drawBitmap(it, null, frame, imagePaint) }
        if (showUnetOutline) unetOutline?.let { canvas.drawBitmap(it, null, frame, imagePaint) }
        point?.let {
            val x = frame.left + it.x * scale
            val y = frame.top + it.y * scale
            dot.color = Color.BLACK
            canvas.drawCircle(x, y, 13f, dot)
            dot.color = Color.YELLOW
            canvas.drawCircle(x, y, 9f, dot)
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (!isEnabled || frame.isEmpty) return false
        if (event.actionMasked == MotionEvent.ACTION_CANCEL) {
            moving = false
            invalidate()
            return true
        }
        if (event.actionMasked == MotionEvent.ACTION_DOWN && !frame.contains(event.x, event.y)) return false
        val x = ((event.x - frame.left) / frame.width() * photo.width).coerceIn(0f, photo.width - 1f)
        val y = ((event.y - frame.top) / frame.height() * photo.height).coerceIn(0f, photo.height - 1f)
        val valid = photo.getPixel(x.toInt(), y.toInt()) ushr 24 != 0
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> if (valid) {
                moving = true
                point = PointF(x, y)
            }
            MotionEvent.ACTION_UP -> {
                if (valid) point = PointF(x, y)
                if (moving || valid) point?.let(onPoint)
                moving = false
                performClick()
            }
        }
        invalidate()
        return true
    }

    override fun performClick(): Boolean {
        super.performClick()
        return true
    }
}
