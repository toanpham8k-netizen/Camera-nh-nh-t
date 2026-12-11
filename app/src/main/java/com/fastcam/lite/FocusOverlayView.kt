package com.fastcam.lite

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.util.AttributeSet
import android.view.View

/**
 * Overlay vẽ trực tiếp bằng Canvas:
 * - Lưới bố cục 3x3 (khớp chính xác khung 3:4 hoặc 1:1).
 * - Khung lấy nét (Tap-to-focus) và thanh trượt chỉnh độ sáng (EV).
 */
class FocusOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#66FFFFFF")
        strokeWidth = 1f * density
    }

    private val boxPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD54F")
        style = Paint.Style.STROKE
        strokeWidth = 2f * density
    }

    private val sliderTrackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#88FFFFFF")
        strokeWidth = 2f * density
        strokeCap = Paint.Cap.ROUND
    }

    private val sliderKnobPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFD54F")
        style = Paint.Style.FILL
    }

    private val gridBounds = Rect()
    private var showGrid = false

    private var focusX = -1f
    private var focusY = -1f
    private var showIndicator = false
    private var evFraction = 0.5f
    private var hasEvControl = false

    private val hideRunnable = Runnable {
        showIndicator = false
        invalidate()
    }

    fun setGridEnabled(enabled: Boolean) {
        if (showGrid != enabled) {
            showGrid = enabled
            invalidate()
        }
    }

    fun setGridBounds(left: Int, top: Int, right: Int, bottom: Int) {
        if (gridBounds.left != left || gridBounds.top != top ||
            gridBounds.right != right || gridBounds.bottom != bottom
        ) {
            gridBounds.set(left, top, right, bottom)
            if (showGrid) invalidate()
        }
    }

    fun showFocus(x: Float, y: Float, evNormalized: Float, evEnabled: Boolean) {
        focusX = x
        focusY = y
        evFraction = evNormalized.coerceIn(0f, 1f)
        hasEvControl = evEnabled
        showIndicator = true
        invalidate()
        scheduleHide()
    }

    fun updateEv(evNormalized: Float) {
        if (!showIndicator) return
        evFraction = evNormalized.coerceIn(0f, 1f)
        invalidate()
        scheduleHide()
    }

    fun isShowing(): Boolean = showIndicator

    fun hideImmediate() {
        removeCallbacks(hideRunnable)
        showIndicator = false
        invalidate()
    }

    private fun scheduleHide() {
        removeCallbacks(hideRunnable)
        postDelayed(hideRunnable, 3000L)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)

        // 1. Vẽ lưới 3x3 khớp đúng vùng SurfaceView
        if (showGrid && gridBounds.width() > 0 && gridBounds.height() > 0) {
            val l = gridBounds.left.toFloat()
            val t = gridBounds.top.toFloat()
            val r = gridBounds.right.toFloat()
            val b = gridBounds.bottom.toFloat()
            val thirdW = gridBounds.width() / 3f
            val thirdH = gridBounds.height() / 3f

            canvas.drawLine(l + thirdW, t, l + thirdW, b, gridPaint)
            canvas.drawLine(l + thirdW * 2f, t, l + thirdW * 2f, b, gridPaint)
            canvas.drawLine(l, t + thirdH, r, t + thirdH, gridPaint)
            canvas.drawLine(l, t + thirdH * 2f, r, t + thirdH * 2f, gridPaint)
        }

        // 2. Vẽ khung lấy nét & thanh EV
        if (!showIndicator) return

        val halfBox = 34f * density
        val corner = 6f * density
        canvas.drawRoundRect(
            focusX - halfBox,
            focusY - halfBox,
            focusX + halfBox,
            focusY + halfBox,
            corner,
            corner,
            boxPaint
        )

        if (!hasEvControl) return

        val sliderOffset = 50f * density
        val sliderX = if (focusX + sliderOffset + 12f * density < width) {
            focusX + sliderOffset
        } else {
            focusX - sliderOffset
        }
        val halfTrack = 56f * density
        val topY = (focusY - halfTrack).coerceAtLeast(16f * density)
        val bottomY = (focusY + halfTrack).coerceAtMost(height - 16f * density)

        canvas.drawLine(sliderX, topY, sliderX, bottomY, sliderTrackPaint)

        val knobY = bottomY - evFraction * (bottomY - topY)
        canvas.drawCircle(sliderX, knobY, 6f * density, sliderKnobPaint)
    }
}
