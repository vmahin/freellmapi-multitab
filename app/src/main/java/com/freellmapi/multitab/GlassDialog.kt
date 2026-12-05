package com.freellmapi.multitab

import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Build
import android.provider.Settings
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import androidx.annotation.LayoutRes

/**
 * Base dialog class with frosted glass styling:
 * - Transparent window background
 * - Centered glass_card container (32dp radius)
 * - Android 12+ (API 31+): Background blur radius 40 + FLAG_BLUR_BEHIND
 * - API < 31: 60% dim behind
 *
 * View properties are initialized after setContentView for null-safety.
 */
open class GlassDialog @JvmOverloads constructor(
    context: Context,
    @LayoutRes private val layoutRes: Int,
    themeRes: Int = R.style.Theme_GlassDialog
) : Dialog(context, themeRes) {

    // View references (nullable for safety)
    var nameInput: EditText? = null
    var urlInput: EditText? = null
    var emojiInput: EditText? = null
    var btnConfirm: Button? = null
    var btnCancel: Button? = null
    var btnDelete: Button? = null
    var dialogTitle: TextView? = null

    init {
        // Apply dialog styling
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(layoutRes)

        val animationsEnabled = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f

        window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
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

        // Initialize view references AFTER setContentView
        initViews()

        // Fade-in animation (respect reduce animations)
        if (animationsEnabled) {
            val fadeIn = android.view.animation.AnimationUtils.loadAnimation(context, android.R.anim.fade_in)
            // Try multiple possible container IDs
            findViewById<View>(R.id.glass_card_container)
                ?.startAnimation(fadeIn)
                ?: findViewById<View>(android.R.id.content)
                ?.startAnimation(fadeIn)
        }
    }

    /** Initialize view references after setContentView */
    private fun initViews() {
        nameInput = findViewById<EditText>(R.id.tabNameInput)
        urlInput = findViewById<EditText>(R.id.tabUrlInput)
        emojiInput = findViewById<EditText>(R.id.tabEmojiInput)
        btnConfirm = findViewById<Button>(R.id.btn_confirm)
        btnCancel = findViewById<Button>(R.id.btn_cancel)
        btnDelete = findViewById<Button>(R.id.btn_delete)
        dialogTitle = findViewById<TextView>(R.id.dialogTitle)
    }

    /** Check if a required view is available */
    fun hasRequiredViews(): Boolean {
        return nameInput != null && urlInput != null && emojiInput != null
            && btnConfirm != null && btnCancel != null
    }
}