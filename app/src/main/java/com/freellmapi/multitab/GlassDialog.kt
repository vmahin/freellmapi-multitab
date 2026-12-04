package com.freellmapi.multitab

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import androidx.annotation.LayoutRes

/**
 * Base dialog class with frosted glass styling:
 * - Transparent window background
 * - Centered glass_card container (32dp radius)
 * - Android 12+ (API 31+): Background blur radius 40 + FLAG_BLUR_BEHIND
 * - API < 31: 60% dim behind
 */
open class GlassDialog @JvmOverloads constructor(
    context: Context,
    @LayoutRes private val layoutRes: Int,
    themeRes: Int = R.style.Theme_GlassDialog
) : Dialog(context, themeRes) {

    init {
        // Apply dialog styling
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(layoutRes)

        window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0f) // We'll set dim/blur programmatically
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

            // Make window floating and centered
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // Android 12+: Enable background blur
                setBackgroundBlurRadius(40)
                addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND)
                setDimAmount(0f) // No dim when blur is active
            } else {
                // API < 31: Use 60% dim
                setDimAmount(0.6f)
            }
        }

        // Ensure the glass card container is centered and sized properly
        findViewById<View>(R.id.glass_card_container)?.apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            )
        }
    }
}