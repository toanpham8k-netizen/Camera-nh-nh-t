package com.fastcam.lite

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView
import kotlin.math.roundToInt

/**
 * SurfaceView tự điều chỉnh tỷ lệ khung hình theo kích thước preview của cảm biến
 * (giữ đúng tỷ lệ 4:3 ở màn hình dọc để hình ảnh không bị kéo giãn).
 */
class AutoFitSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr) {

    private var aspectRatio = 3f / 4f // width / height ở chế độ dọc

    fun setAspectRatio(previewWidth: Int, previewHeight: Int) {
        if (previewWidth <= 0 || previewHeight <= 0) return
        // Cảm biến trả về landscape (vd 1920x1440), màn hình portrait sẽ là 1440/1920
        val w = minOf(previewWidth, previewHeight)
        val h = maxOf(previewWidth, previewHeight)
        val newRatio = w.toFloat() / h.toFloat()
        if (newRatio != aspectRatio) {
            aspectRatio = newRatio
            requestLayout()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val height = MeasureSpec.getSize(heightMeasureSpec)
        if (width == 0 || height == 0) return

        val measuredHeight = (width / aspectRatio).roundToInt()
        if (measuredHeight <= height) {
            setMeasuredDimension(width, measuredHeight)
        } else {
            val measuredWidth = (height * aspectRatio).roundToInt()
            setMeasuredDimension(measuredWidth, height)
        }
    }
}
