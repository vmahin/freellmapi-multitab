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
 * Dialog with opaque frosted glass card:
 * - Opaque dark glass card (gradient #F20F1B33 → #F2121620, 28dp corners)
 * - 65% dim behind, no blur
 * - 90% screen width, centered
 * - AdjustResize for keyboard
 * - View properties initialized after setContentView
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
    var messageText: TextView? = null

    init {
        // Apply dialog styling
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(layoutRes)

        val animationsEnabled = Settings.Global.getFloat(context.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f

        window?.apply {
            setBackgroundDrawable(android.graphics.drawable.ColorDrawable(Color.TRANSPARENT))
            setDimAmount(0.65f) // 65% dim
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)

            // Make window floating and centered
            addFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)

            // NO BLUR - only dim
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                // NO BLUR - only dim
                setDimAmount(0.65f)
            } else {
                setDimAmount(0.65f)
            }
        }

        // Set window to 90% screen width, centered, with adjustResize for keyboard
        window?.apply {
            val displayMetrics = context.resources.displayMetrics
            val width = (displayMetrics.widthPixels * 0.9f).toInt()
            setLayout(width, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(android.view.Gravity.CENTER)
            // Move dialog above keyboard
            setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
        }

        // Initialize view references AFTER setContentView
        initViews()

        // Fade-in animation (respect reduce animations)
        if (animationsEnabled) {
            val fadeIn = android.view.animation.AnimationUtils.loadAnimation(context, android.R.anim.fade_in)
            findViewById<View>(android.R.id.content)?.startAnimation(fadeIn)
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
        messageText = findViewById<TextView>(R.id.messageText)
    }

    /** Check if a required view is available */
    fun hasRequiredViews(): Boolean {
        return nameInput != null && urlInput != null && emojiInput != null
            && btnConfirm != null && btnCancel != null
    }
}