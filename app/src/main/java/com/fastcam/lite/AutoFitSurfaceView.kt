package com.fastcam.lite

import android.content.Context
import android.util.AttributeSet
import android.view.SurfaceView
import kotlin.math.roundToInt

/**
 * SurfaceView tự điều chỉnh tỷ lệ khung hình theo tỷ lệ người dùng chọn (3:4 hoặc 1:1).
 */
class AutoFitSurfaceView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : SurfaceView(context, attrs, defStyleAttr) {

    private var aspectRatio = AspectMode.RATIO_3_4.ratioPortrait

    fun setTargetAspectRatio(ratioPortrait: Float) {
        if (ratioPortrait <= 0f) return
        if (aspectRatio != ratioPortrait) {
            aspectRatio = ratioPortrait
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
