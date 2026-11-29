package com.swiftload.app

import android.content.Context
import android.graphics.Matrix
import android.graphics.RectF
import android.util.AttributeSet
import android.view.GestureDetector
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import androidx.appcompat.widget.AppCompatImageView

/**
 * Photo view with pinch-zoom (1x–5x), drag and double-tap zoom. While zoomed in it keeps the touch for itself,
 * so the ViewPager2 around it only swipes to the next photo when the photo is not zoomed (or is at its edge).
 */
class ZoomImageView @JvmOverloads constructor(context: Context, attrs: AttributeSet? = null) :
    AppCompatImageView(context, attrs) {

    private val m = Matrix()
    private var minScale = 1f
    private val maxZoom = 5f
    private val values = FloatArray(9)

    init { scaleType = ScaleType.MATRIX }

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            val cur = currentScale()
            val target = (cur * d.scaleFactor).coerceIn(minScale, minScale * maxZoom)
            val f = target / cur
            m.postScale(f, f, d.focusX, d.focusY)
            fix()
            return true
        }
    })

    private val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
            if (!isZoomed()) return false
            m.postTranslate(-dx, -dy)
            fix()
            return true
        }

        override fun onDoubleTap(e: MotionEvent): Boolean {
            if (isZoomed()) reset() else {
                m.postScale(2.5f, 2.5f, e.x, e.y)
                fix()
            }
            return true
        }

        override fun onSingleTapConfirmed(e: MotionEvent): Boolean = performClick()
    })

    fun isZoomed() = currentScale() > minScale * 1.01f

    private fun currentScale(): Float { m.getValues(values); return values[Matrix.MSCALE_X] }

    /** Fit the picture into the view (no zoom). */
    fun reset() {
        val d = drawable ?: return
        if (width == 0 || height == 0) return
        val s = minOf(width.toFloat() / d.intrinsicWidth, height.toFloat() / d.intrinsicHeight)
        minScale = s
        m.reset()
        m.postScale(s, s)
        m.postTranslate((width - d.intrinsicWidth * s) / 2f, (height - d.intrinsicHeight * s) / 2f)
        imageMatrix = m
    }

    /** Keeps the picture on screen: centered when smaller than the view, edges never pulled inside. */
    private fun fix() {
        val d = drawable ?: return
        val r = RectF(0f, 0f, d.intrinsicWidth.toFloat(), d.intrinsicHeight.toFloat())
        m.mapRect(r)
        val dx = when {
            r.width() <= width -> (width - r.width()) / 2f - r.left
            r.left > 0 -> -r.left
            r.right < width -> width - r.right
            else -> 0f
        }
        val dy = when {
            r.height() <= height -> (height - r.height()) / 2f - r.top
            r.top > 0 -> -r.top
            r.bottom < height -> height - r.bottom
            else -> 0f
        }
        m.postTranslate(dx, dy)
        imageMatrix = m
    }

    override fun setImageBitmap(bm: android.graphics.Bitmap?) {
        super.setImageBitmap(bm)
        post { reset() }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        reset()
    }

    @android.annotation.SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestures.onTouchEvent(event)
        // Zoomed in (or two fingers): don't let the pager swipe to the next photo
        parent?.requestDisallowInterceptTouchEvent(isZoomed() || event.pointerCount > 1)
        return true
    }

    override fun performClick(): Boolean { super.performClick(); return true }
}
