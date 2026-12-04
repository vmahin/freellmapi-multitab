package com.freellmapi.multitab

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.Shader
import android.util.AttributeSet
import android.view.View
import kotlin.math.max

/**
 * Custom View that draws the Liquid Glass mesh gradient background.
 * Dark base (#070A12) with three soft radial color blobs:
 * - Blue #2F6BFF at 35% alpha (top-left)
 * - Violet #8A5CFF at 30% alpha (bottom-right)
 * - Cyan #21D4FD at 20% alpha (center-right)
 *
 * Drawn entirely in onDraw() using RadialGradient shaders — no bitmaps.
 * Caches shaders after first layout for performance.
 */
class MeshBackgroundView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : View(context, attrs, defStyleAttr) {

    private val basePaint = Paint().apply {
        color = Color.parseColor("#070A12") // mesh_base
    }

    // Blob paints (created lazily after first layout)
    private var blueBlobPaint: Paint? = null
    private var violetBlobPaint: Paint? = null
    private var cyanBlobPaint: Paint? = null

    private var shadersInitialized = false

    private fun initShadersIfNeeded() {
        if (shadersInitialized || width == 0 || height == 0) return

        val w = width.toFloat()
        val h = height.toFloat()
        val maxDim = max(w, h)

        // Blob 1: Blue - top-left (~15%, ~15%), radius ~60% of max dimension
        val blueX = w * 0.15f
        val blueY = h * 0.15f
        val blueRadius = maxDim * 0.60f
        blueBlobPaint = Paint().apply {
            shader = RadialGradient(
                blueX, blueY, blueRadius,
                intArrayOf(Color.parseColor("#5A2F6BFF"), Color.TRANSPARENT),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        // Blob 2: Violet - bottom-right (~85%, ~85%), radius ~55% of max dimension
        val violetX = w * 0.85f
        val violetY = h * 0.85f
        val violetRadius = maxDim * 0.55f
        violetBlobPaint = Paint().apply {
            shader = RadialGradient(
                violetX, violetY, violetRadius,
                intArrayOf(Color.parseColor("#4D8A5CFF"), Color.TRANSPARENT),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        // Blob 3: Cyan - center-right (~75%, ~50%), radius ~40% of max dimension
        val cyanX = w * 0.75f
        val cyanY = h * 0.50f
        val cyanRadius = maxDim * 0.40f
        cyanBlobPaint = Paint().apply {
            shader = RadialGradient(
                cyanX, cyanY, cyanRadius,
                intArrayOf(Color.parseColor("#3321D4FD"), Color.TRANSPARENT),
                floatArrayOf(0f, 1f),
                Shader.TileMode.CLAMP
            )
        }

        shadersInitialized = true
    }

    override fun onDraw(canvas: Canvas) {
        // Draw base color
        canvas.drawPaint(basePaint)

        // Initialize shaders on first draw with valid dimensions
        initShadersIfNeeded()

        // Draw three radial gradient blobs
        blueBlobPaint?.let { canvas.drawPaint(it) }
        violetBlobPaint?.let { canvas.drawPaint(it) }
        cyanBlobPaint?.let { canvas.drawPaint(it) }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        // Reset shaders when size changes (e.g., rotation)
        shadersInitialized = false
    }
}