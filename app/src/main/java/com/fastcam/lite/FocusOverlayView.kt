package com.fastcam.lite

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * Overlay vẽ trực tiếp bằng Canvas cho khung lấy nét (Tap-to-focus)
 * và thanh trượt chỉnh độ sáng (EV) — không tốn View hierarchy hay PNG.
 */
class FocusOverlayView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val density = resources.displayMetrics.density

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

    private var focusX = -1f
    private var focusY = -1f
    private var showIndicator = false
    private var evFraction = 0.5f // 0f = tối nhất, 0.5f = 0 EV, 1f = sáng nhất
    private var hasEvControl = false

    private val hideRunnable = Runnable {
        showIndicator = false
        invalidate()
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

        // Vẽ thanh trượt EV ở bên phải khung (hoặc bên trái nếu chạm sát mép phải)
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

        // Nút tròn biểu thị mức EV (evFraction = 1 ở trên cùng, 0 ở dưới cùng)
        val knobY = bottomY - evFraction * (bottomY - topY)
        canvas.drawCircle(sliderX, knobY, 6f * density, sliderKnobPaint)
    }
}
