package com.freellmapi.multitab

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import android.animation.ValueAnimator
import android.animation.Animator

/**
 * ShimmerView - draws a subtle specular sweep across its bounds
 * 3s loop, very low alpha (~5% white), sweeps left to right
 */
class ShimmerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val paint = Paint().apply {
        style = Paint.Style.FILL
    }

    private var shimmerAnimator: ValueAnimator? = null
    private var shimmerProgress = 0f

    init {
        setWillNotDraw(false)
        visibility = View.GONE
        // Decorative only: never take touches away from the row, and never intercept
        // the row's hit testing or focus while it is visible.
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width > 0 && height > 0) {
            drawShimmer(canvas)
        }
    }

    private fun drawShimmer(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()

        // Create gradient that sweeps across the view
        // Center of gradient moves from -w to w+w (full sweep across)
        val sweepCenter = -w + (w * 2) * shimmerProgress

        val gradient = LinearGradient(
            sweepCenter, 0f,
            sweepCenter, h,
            intArrayOf(
                Color.argb(0, 255, 255, 255),       // transparent
                Color.argb(13, 255, 255, 255),      // ~5% white
                Color.argb(0, 255, 255, 255)        // transparent
            ),
            floatArrayOf(0f, 0.5f, 1f),
            Shader.TileMode.CLAMP
        )

        paint.shader = gradient
        canvas.drawRect(0f, 0f, w, h, paint)
    }

    fun startShimmer() {
        if (shimmerAnimator != null) return

        shimmerAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 3000 // 3 second loop
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.RESTART
            interpolator = LinearInterpolator()
            addUpdateListener { animation ->
                shimmerProgress = animation.animatedValue as Float
                invalidate()
            }
        }
        shimmerAnimator?.start()
    }

    fun stopShimmer() {
        shimmerAnimator?.cancel()
        shimmerAnimator = null
        shimmerProgress = 0f
        invalidate()
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        stopShimmer()
    }
}