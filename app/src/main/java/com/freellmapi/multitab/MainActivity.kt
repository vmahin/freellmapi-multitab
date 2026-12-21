package com.freellmapi.multitab

import android.Manifest
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Insets
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
import android.view.animation.AccelerateDecelerateInterpolator
import android.view.animation.AnimationUtils
import android.view.Choreographer
import android.webkit.CookieManager
import android.webkit.DownloadListener
import android.webkit.JavascriptInterface
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import android.graphics.drawable.Drawable
import android.provider.Settings
import androidx.appcompat.app.ActionBarDrawerToggle
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.GravityCompat
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.textfield.TextInputEditText
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import kotlin.math.max

class MainActivity : AppCompatActivity() {

    private companion object {
        const val IME_SCROLL_DELAY_MS = 250L
        val BAR_COLOR = Color.parseColor("#121620")
        const val RETRY_SCHEME = "freellm-retry"
        const val TAG = "FreeLLMMulti"
        const val PERMISSION_WRITE_STORAGE = 2001
        const val JS_BRIDGE = "AndroidSaver"
        const val KEY_CURRENT_TAB_ID = "current_tab_id"
    }

    private fun isAnimationsEnabled(): Boolean {
        return Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
    }

    // Adaptive blur state
    private var currentBlurRadius = 20f
    private var blurDrops = 0
    private var lastFrameTime = 0L
    private var isMonitoringFrames = false
    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (lastFrameTime > 0) {
                val frameTimeMs = (frameTimeNanos - lastFrameTime) / 1_000_000
                if (frameTimeMs > 16) {
                    blurDrops++
                } else {
                    blurDrops = max(0, blurDrops - 1)
                }
            }
            lastFrameTime = frameTimeNanos

            // Check if we should adjust blur
            if (isMonitoringFrames && blurDrops > 3) {
                adjustBlurRadius()
            }

            if (isMonitoringFrames) {
                Choreographer.getInstance().postFrameCallback(this)
            }
        }
    }

    private fun adjustBlurRadius() {
        blurDrops = 0 // Reset counter
        if (currentBlurRadius > 12f) {
            currentBlurRadius = 12f
        } else if (currentBlurRadius > 0f) {
            currentBlurRadius = 0f
        }
        // Update blur immediately if drawer is open
        if (drawerLayout.isDrawerOpen(drawerPanel)) {
            val blurRadius = currentBlurRadius
            if (blurRadius > 0) {
                val blurEffect = RenderEffect.createBlurEffect(blurRadius, blurRadius, Shader.TileMode.CLAMP)
                mainContentView.setRenderEffect(blurEffect)
            } else {
                mainContentView.setRenderEffect(null)
            }
        }
    }

    private lateinit var root: View
    private lateinit var drawerLayout: DrawerLayout
    private lateinit var drawerPanel: View
    private lateinit var drawerRecyclerView: RecyclerView
    private lateinit var floatingToolbarContainer: FrameLayout
    private lateinit var toolbarBackdrop: View
    private lateinit var toolbarContent: LinearLayout
    private lateinit var btnHamburger: ImageButton
    private lateinit var btnReload: ImageButton
    private lateinit var toolbarTitle: TextView
    private lateinit var toolbarProgressLine: View
    private lateinit var drawerToggle: ActionBarDrawerToggle
    private lateinit var webContainer: FrameLayout
    private lateinit var mainContentView: View

    private lateinit var tabManager: TabManager
    private val tabs = mutableListOf<Tab>()
    private val webViews = mutableMapOf<String, WebView>()
    private val progressBars = mutableMapOf<String, ProgressBar>()
    private val errorShown = mutableMapOf<String, Boolean>()
    private var currentTabId: String = ""

    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var downloadReceiver: BroadcastReceiver? = null
    private var pendingAfterPermission: (() -> Unit)? = null

    private val singleFileLauncher = registerForActivityResult(ActivityResultContracts.OpenDocument()) { onFilesPicked(listOfNotNull(it)) }
    private val multipleFilesLauncher = registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { onFilesPicked(it) }
    private var imeVisible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        tabManager = TabManager(this)
        tabs.addAll(tabManager.getTabs())

        setContentView(R.layout.activity_main)
        configureSystemBars()

        root = findViewById(R.id.root)
        drawerLayout = findViewById(R.id.drawerLayout)
        drawerPanel = findViewById(R.id.drawer_panel)
        drawerRecyclerView = findViewById(R.id.drawer_recycler)
        floatingToolbarContainer = findViewById(R.id.floating_toolbar_container)
        toolbarBackdrop = findViewById(R.id.toolbar_backdrop)
        toolbarContent = findViewById(R.id.toolbar_content)
        btnHamburger = findViewById(R.id.btn_hamburger)
        btnReload = findViewById(R.id.btn_reload)
        toolbarTitle = findViewById(R.id.toolbar_title)
        toolbarProgressLine = findViewById(R.id.toolbar_progress_line)
        webContainer = findViewById(R.id.webContainer)
        mainContentView = findViewById(R.id.main_content) ?: findViewById(R.id.root)

        // Start splash logo fade-in animation
        findViewById<ImageView>(R.id.splash_logo)?.let { logo ->
            val fadeIn = AnimationUtils.loadAnimation(this, R.anim.fade_in)
            logo.startAnimation(fadeIn)
        }

        setUpDrawer()
        setUpBackHandling()
        applyInsetsFallback()
        setupToolbarBlur()
        setUpToolbarButtons()

        // Remove old NavigationView footer (no longer needed)
        // Drawer items are now handled by RecyclerView

        val lastTabId = savedInstanceState?.getString(KEY_CURRENT_TAB_ID) ?: tabManager.getLastActiveTabId()
        val initialTabId = if (tabs.any { it.id == lastTabId }) lastTabId!! else tabs.first().id
        showTab(initialTabId)
    }

    private fun setUpDrawer() {
        // No Toolbar - using custom floating toolbar instead
        drawerToggle = ActionBarDrawerToggle(this, drawerLayout, R.string.menu_desc, R.string.menu_desc)
        drawerLayout.addDrawerListener(drawerToggle)
        drawerToggle.syncState()

        // Set up RecyclerView for drawer items
        drawerRecyclerView.layoutManager = LinearLayoutManager(this)
        drawerAdapter = DrawerAdapter()
        drawerRecyclerView.adapter = drawerAdapter

        // Add item decoration for spacing (8dp vertical, 12dp horizontal margins)
        val dp8 = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 8f, resources.displayMetrics).toInt()
        val dp4 = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 4f, resources.displayMetrics).toInt()
        val dp12 = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 12f, resources.displayMetrics).toInt()

        drawerRecyclerView.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                val position = parent.getChildAdapterPosition(view)
                if (position == 0) {
                    // Header: no top margin, but 8dp bottom margin
                    outRect.bottom = dp8
                } else {
                    // Tab items: 8dp vertical spacing
                    outRect.top = dp4
                    outRect.bottom = dp4
                }
                // 12dp horizontal margins
                outRect.left = dp12
                outRect.right = dp12
            }
        })

        // "Add URL" button click (now handled by header click in adapter)

        // Reset to defaults button click
        findViewById<Button>(R.id.btn_reset_defaults)?.setOnClickListener {
            showResetDefaultsDialog()
        }

        // Drawer listener for staggered item animation (no blur)
        drawerLayout.addDrawerListener(object : DrawerLayout.DrawerListener {
            override fun onDrawerSlide(drawerView: View, slideOffset: Float) {
                // No blur - just scrim handled by DrawerLayout
            }

            override fun onDrawerOpened(drawerView: View) {
                animateDrawerItemsIn()
            }

            override fun onDrawerClosed(drawerView: View) {
                // No blur to clear
            }

            override fun onDrawerStateChanged(newState: Int) {}
        })
        drawerLayout.setScrimColor(Color.parseColor("#99000000")) // 60% black
    }

    private fun refreshTabsMenu() {
        drawerAdapter.updateTabs()
    }

    private fun findViewsWithText(v: View, result: MutableList<View>) {
        if (v is android.widget.TextView && v.text.isNotEmpty()) result.add(v)
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) findViewsWithText(v.getChildAt(i), result)
        }
    }

    // Drawer Adapter for RecyclerView
    private lateinit var drawerAdapter: DrawerAdapter

    private inner class DrawerAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        fun updateTabs() {
            notifyDataSetChanged()
        }

        override fun getItemViewType(position: Int): Int {
            return if (position == 0) 0 else 1
        }

        override fun getItemCount(): Int = tabs.size + 1 // +1 for header

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): RecyclerView.ViewHolder {
            return if (viewType == 0) {
                HeaderViewHolder(layoutInflater.inflate(R.layout.drawer_add_url_header, parent, false))
            } else {
                TabViewHolder(layoutInflater.inflate(R.layout.drawer_item, parent, false))
            }
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int) {
            if (position == 0) {
                // Header - Add URL button
                (holder as HeaderViewHolder).bind()
            } else {
                // Tab item
                val index = position - 1
                val tab = tabs[index]
                (holder as TabViewHolder).bindTab(tab, index == tabs.indexOfFirst { it.id == currentTabId })
            }
        }

        inner class HeaderViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            fun bind() {
                itemView.setOnClickListener { showAddTabDialog() }
            }
        }

        inner class TabViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val icon: ImageView = view.findViewById(R.id.item_icon)
            private val title: TextView = view.findViewById(R.id.item_title)
            private val check: ImageView = view.findViewById(R.id.item_check)
            private val shimmer: ShimmerView = view.findViewById(R.id.item_shimmer)
            private val btnMore: ImageButton = view.findViewById(R.id.btn_more)

            fun bindTab(tab: Tab, isActive: Boolean) {
                title.text = "${tab.emoji ?: ""} ${tab.name}".trim()
                if (tab.emoji != null) {
                    icon.visibility = View.GONE
                } else {
                    icon.visibility = View.VISIBLE
                    icon.setImageResource(when (tab.emoji) {
                        "💬" -> R.drawable.ic_chat
                        "💻" -> R.drawable.ic_cloudcli
                        else -> R.drawable.ic_tab
                    })
                    icon.setColorFilter(if (isActive) ContextCompat.getColor(this@MainActivity, R.color.accent) else ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                }
                check.visibility = if (isActive) View.VISIBLE else View.GONE
                title.setTypeface(title.typeface, if (isActive) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                title.setTextColor(if (isActive) ContextCompat.getColor(this@MainActivity, R.color.accent) else ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                itemView.setBackgroundResource(if (isActive) R.drawable.drawer_item_active else R.drawable.drawer_item_bg)

                // Shimmer on active item (respect reduce animations)
                if (isActive && isAnimationsEnabled()) {
                    shimmer.visibility = View.VISIBLE
                    shimmer.startShimmer()
                } else {
                    shimmer.visibility = View.GONE
                    shimmer.stopShimmer()
                }

                // More button (⋮) click - show popup menu
                btnMore.setOnClickListener {
                    showTabOptionsPopup(tab, btnMore)
                }

                // Long press on item - show same popup menu
                itemView.setOnLongClickListener {
                    showTabOptionsPopup(tab, btnMore)
                    true
                }

                itemView.setOnClickListener {
                    val index = tabs.indexOfFirst { it.id == tab.id }
                    if (index != -1) {
                        showTab(tab.id)
                        drawerLayout.closeDrawers()
                    }
                }
            }
        }
    }

    private fun setUpToolbarButtons() {
        // Hamburger button opens drawer
        btnHamburger.setOnClickListener { drawerLayout.openDrawer(GravityCompat.START) }

        // Reload button reloads current tab
        btnReload.setOnClickListener { reloadCurrentTab() }

        // Press animation (0.92 scale) for both buttons
        val pressAnim = { view: View ->
            view.setOnTouchListener { v, event ->
                when (event.action) {
                    MotionEvent.ACTION_DOWN -> {
                        v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(50).start()
                        false
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                        v.animate().scaleX(1f).scaleY(1f).setDuration(100).start()
                        false
                    }
                    else -> false
                }
            }
        }
        pressAnim(btnHamburger)
        pressAnim(btnReload)
    }

    private fun setupToolbarBlur() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            // Fallback for API < 31: use opaque fill
            floatingToolbarContainer.background = ContextCompat.getDrawable(this, R.drawable.toolbar_pill_floating_fallback)
            toolbarBackdrop.visibility = View.GONE
            return
        }

        // API 31+: Apply real blur to backdrop view
        val blurRenderEffect = RenderEffect.createBlurEffect(24f, 24f, Shader.TileMode.CLAMP)
        toolbarBackdrop.setRenderEffect(blurRenderEffect)
        // Container background stays translucent to show blur through
    }

    private fun animateDrawerItemsIn() {
        val animationsEnabled = isAnimationsEnabled()

        drawerRecyclerView.layoutManager?.let { lm ->
            for (i in 0 until drawerAdapter.itemCount) {
                val vh = drawerRecyclerView.findViewHolderForAdapterPosition(i)
                vh?.itemView?.let { view ->
                    if (animationsEnabled) {
                        view.alpha = 0f
                        view.translationX = -50f
                        view.animate()
                            .alpha(1f)
                            .translationX(0f)
                            .setDuration(300)
                            .setStartDelay(i * 40L)
                            .setInterpolator(AccelerateDecelerateInterpolator())
                            .start()
                    } else {
                        // Immediate show when animations disabled
                        view.alpha = 1f
                        view.translationX = 0f
                    }
                }
            }
        }
    }

    private fun reloadCurrentTab() {
        if (errorShown[currentTabId] == true) loadFresh(currentTabId)
        else webViews[currentTabId]?.reload()
    }

    private fun getOrCreateWebView(tabId: String): WebView {
        return webViews[tabId] ?: run {
            val tab = tabs.find { it.id == tabId } ?: throw IllegalStateException("Tab not found")

            val wv = WebView(this).apply {
                layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
                visibility = View.GONE
                setBackgroundColor(BAR_COLOR)
            }
            configureWebView(wv)
            wv.loadUrl(tab.url)
            webContainer.addView(wv)
            webViews[tabId] = wv

            val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, (3 * resources.displayMetrics.density).toInt()).apply {
                    gravity = android.view.Gravity.TOP
                }
                isIndeterminate = true
                visibility = View.GONE
            }
            webContainer.addView(pb)
            progressBars[tabId] = pb
            errorShown[tabId] = false

            wv
        }
    }

    private fun showTab(tabId: String) {
        val index = tabs.indexOfFirst { it.id == tabId }
        if (index == -1) return

        currentTabId = tabId
        tabManager.setLastActiveTabId(tabId)

        // Hide others, show current
        tabs.forEach { tab ->
            webViews[tab.id]?.isVisible = (tab.id == tabId)
            progressBars[tab.id]?.isVisible = (tab.id == tabId && (webViews[tab.id]?.progress ?: 100) < 100)
        }

        val activeWv = getOrCreateWebView(tabId)
        activeWv.isVisible = true

        // Update floating toolbar title with emoji
        val tab = tabs[index]
        toolbarTitle.text = "${tab.emoji ?: ""} ${tab.name}".trim()

        // Update progress line
        val progress = activeWv.progress
        if (progress < 100) {
            toolbarProgressLine.visibility = View.VISIBLE
            toolbarProgressLine.animate().scaleX(progress / 100f).setDuration(100).start()
        } else {
            toolbarProgressLine.animate().scaleX(0f).setDuration(200).withEndAction {
                toolbarProgressLine.visibility = View.GONE
            }.start()
        }

        // Update drawer adapter to reflect active tab
        drawerAdapter.updateTabs()
    }

    private fun showAddTabDialog() {
        // Close drawer first, then show dialog after it closes
        if (drawerLayout.isDrawerOpen(drawerPanel)) {
            drawerLayout.closeDrawer(drawerPanel)
            // Post delayed to wait for drawer to close
            drawerLayout.postDelayed({ showAddTabDialogInternal() }, 150)
        } else {
            showAddTabDialogInternal()
        }
    }

    private fun showAddTabDialogInternal() {
        val dialog = GlassDialog(this, R.layout.dialog_tab_editor_glass)

        if (!dialog.hasRequiredViews()) {
            toast("Dialog layout error - missing required views")
            return
        }

        dialog.btnConfirm?.setOnClickListener {
            val name = dialog.nameInput?.text?.toString()?.trim() ?: ""
            val url = dialog.urlInput?.text?.toString()?.trim() ?: ""
            val emoji = dialog.emojiInput?.text?.toString()?.trim() ?: ""
            if (RustCore.available) {
                try {
                    val result = JSONObject(RustCore.addTab(tabsToJsonString(), name, url, emoji))
                    if (result.optBoolean("ok")) {
                        val newTab = Tab.fromJson(result.getJSONObject("tab"))
                        val updated = parseTabsJson(result.getJSONArray("tabs"))
                        tabs.clear(); tabs.addAll(updated)
                        tabManager.saveTabs(tabs)
                        refreshTabsMenu()
                        showTab(newTab.id)
                        dialog.dismiss()
                    } else if (result.optString("error") == "duplicate") {
                        toast("Duplicate URL")
                    }
                    return@setOnClickListener
                } catch (_: Throwable) {
                    // Fall back to the original Kotlin implementation.
                }
            }
            var normalizedUrl = url
            if (name.isNotEmpty() && normalizedUrl.isNotEmpty()) {
                normalizedUrl = normalizeUrl(normalizedUrl)
                if (tabs.none { it.url == normalizedUrl }) {
                    val newTab = Tab(name = name, url = normalizedUrl, emoji = emoji)
                    tabs.add(newTab)
                    tabManager.saveTabs(tabs)
                    refreshTabsMenu()
                    showTab(newTab.id)
                    dialog.dismiss()
                } else toast("Duplicate URL")
            }
        }

        dialog.btnCancel?.setOnClickListener { dialog.dismiss() }

        dialog.show()
    }

    private fun normalizeUrl(url: String): String {
        if (RustCore.available) {
            try {
                return RustCore.normalizeUrl(url)
            } catch (_: Throwable) {
                // Fall back to the original Kotlin implementation.
            }
        }
        if (url.startsWith("http://") || url.startsWith("https://")) return url
        val clean = url.substringBefore("/")
        val isLocal = clean.startsWith("localhost") || clean.startsWith("127.0.0.1") || clean.matches(Regex("^[0-9.]+(?::[0-9]+)?$"))
        return if (isLocal) "http://$url" else "https://$url"
    }

    private fun showTabOptionsPopup(tab: Tab, anchorView: View) {
        val index = tabs.indexOfFirst { it.id == tab.id }
        if (index == -1) return

        val popup = PopupMenu(this, anchorView)
        val menu = popup.menu
        menuInflater.inflate(R.menu.drawer_tab_menu, menu)

        // Disable Move Up if first item, Move Down if last item
        menu.findItem(R.id.action_move_up).isEnabled = index > 0
        menu.findItem(R.id.action_move_down).isEnabled = index < tabs.size - 1
        // Disable Delete if only one tab
        menu.findItem(R.id.action_delete).isEnabled = tabs.size > 1

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                R.id.action_edit -> {
                    showEditTabDialog(tab.id)
                    true
                }
                R.id.action_delete -> {
                    confirmDeleteTab(tab.id)
                    true
                }
                R.id.action_move_up -> {
                    moveTab(tabs.indexOfFirst { it.id == tab.id }, -1)
                    true
                }
                R.id.action_move_down -> {
                    moveTab(tabs.indexOfFirst { it.id == tab.id }, 1)
                    true
                }
                else -> false
            }
        }
        popup.show()
    }

    private fun showTabOptions(tabId: String) {
        val index = tabs.indexOfFirst { it.id == tabId }
        if (index == -1) return
        val tab = tabs[index]

        val options = mutableListOf("Edit", "Move Up", "Move Down")
        if (tabs.size > 1) options.add("Delete")

        AlertDialog.Builder(this)
            .setTitle(tab.name)
            .setItems(options.toTypedArray()) { _, which ->
                when (options[which]) {
                    "Edit" -> showEditTabDialog(tabId)
                    "Delete" -> confirmDeleteTab(tabId)
                    "Move Up" -> moveTab(index, -1)
                    "Move Down" -> moveTab(index, 1)
                }
            }
            .show()
    }

    private fun confirmDeleteTab(tabId: String) {
        // Close drawer first, then show dialog after it closes
        if (drawerLayout.isDrawerOpen(drawerPanel)) {
            drawerLayout.closeDrawer(drawerPanel)
            drawerLayout.postDelayed({ confirmDeleteTabInternal(tabId) }, 150)
        } else {
            confirmDeleteTabInternal(tabId)
        }
    }

    private fun confirmDeleteTabInternal(tabId: String) {
        // Prevent deleting the last remaining tab
        if (tabs.size <= 1) {
            toast("Keep at least one tab")
            return
        }

        val dialog = GlassDialog(this, R.layout.dialog_delete_confirm)

        dialog.btnDelete?.setOnClickListener {
            val index = tabs.indexOfFirst { it.id == tabId }
            if (index != -1) {
                if (RustCore.available) {
                    try {
                        val result = JSONObject(RustCore.deleteTab(tabsToJsonString(), index, currentTabId))
                        if (result.optBoolean("ok")) {
                            cleanupWebView(tabId)
                            tabs.clear(); tabs.addAll(parseTabsJson(result.getJSONArray("tabs")))
                            tabManager.saveTabs(tabs)
                            refreshTabsMenu()
                            val next = if (result.isNull("nextActiveTabId")) null else result.getString("nextActiveTabId")
                            if (next != null) showTab(next)
                            dialog.dismiss()
                            return@setOnClickListener
                        } else if (result.optString("error") == "last") {
                            toast("Keep at least one tab")
                        }
                        dialog.dismiss()
                        return@setOnClickListener
                    } catch (_: Throwable) {
                        // Fall back to the original Kotlin implementation.
                    }
                }
                cleanupWebView(tabId)
                tabs.removeAt(index)
                tabManager.saveTabs(tabs)
                refreshTabsMenu()

                if (currentTabId == tabId) showTab(tabs.first().id)
            }
            dialog.dismiss()
        }

        dialog.btnCancel?.setOnClickListener { dialog.dismiss() }

        dialog.show()
    }

    private fun cleanupWebView(tabId: String) {
        webViews[tabId]?.let { webContainer.removeView(it); it.destroy() }
        webViews.remove(tabId)
        progressBars[tabId]?.let { webContainer.removeView(it) }
        progressBars.remove(tabId)
        errorShown.remove(tabId)
    }

    private fun tabsToJsonString(): String {
        val array = JSONArray()
        tabs.forEach { array.put(it.toJson()) }
        return array.toString()
    }

    private fun parseTabsJson(array: JSONArray): MutableList<Tab> {
        val result = mutableListOf<Tab>()
        for (i in 0 until array.length()) {
            result.add(Tab.fromJson(array.getJSONObject(i)))
        }
        return result
    }

    private fun moveTab(index: Int, direction: Int) {
        if (RustCore.available) {
            try {
                val result = JSONObject(RustCore.moveTab(tabsToJsonString(), index, direction))
                if (result.optBoolean("ok")) {
                    tabs.clear(); tabs.addAll(parseTabsJson(result.getJSONArray("tabs")))
                    tabManager.saveTabs(tabs)
                    refreshTabsMenu()
                    showTab(tabs[result.getInt("newIndex")].id)
                }
                return
            } catch (_: Throwable) {
                // Fall back to the original Kotlin implementation.
            }
        }
        val newIndex = index + direction
        if (newIndex in tabs.indices) {
            val tab = tabs.removeAt(index)
            tabs.add(newIndex, tab)
            tabManager.saveTabs(tabs)
            refreshTabsMenu()
            showTab(tab.id)
        }
    }

    private fun showResetDefaultsDialog() {
        if (drawerLayout.isDrawerOpen(drawerPanel)) {
            drawerLayout.closeDrawer(drawerPanel)
            drawerLayout.postDelayed({ showResetDefaultsDialogInternal() }, 150)
        } else {
            showResetDefaultsDialogInternal()
        }
    }

    private fun showResetDefaultsDialogInternal() {
        val dialog = GlassDialog(this, R.layout.dialog_delete_confirm)

        // Update dialog for reset confirmation
        dialog.dialogTitle?.text = "Reset to Defaults"
        dialog.messageText?.text = "This will restore the default tabs (Chat and CloudCLI) and remove all custom tabs. Continue?"

        dialog.btnDelete?.setOnClickListener {
            // Reset to defaults
            val defaults = mutableListOf(
                Tab(name = "Chat", url = "http://localhost:5173/models/chat", emoji = "💬"),
                Tab(name = "CloudCLI", url = "http://localhost:4001", emoji = "☁️")
            )

            // Clean up existing WebViews
            webViews.values.forEach { it.destroy() }
            webViews.clear()
            progressBars.clear()
            errorShown.clear()

            tabs.clear()
            tabs.addAll(defaults)
            tabManager.saveTabs(defaults)
            refreshTabsMenu()

            // Show first tab
            showTab(defaults.first().id)
            dialog.dismiss()
            toast("Restored default tabs")
        }

        dialog.btnCancel?.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun showEditTabDialog(tabId: String) {
        val index = tabs.indexOfFirst { it.id == tabId }
        if (index == -1) return
        val tab = tabs[index]

        // Close drawer first, then show dialog after it closes
        if (drawerLayout.isDrawerOpen(drawerPanel)) {
            drawerLayout.closeDrawer(drawerPanel)
            drawerLayout.postDelayed({ showEditTabDialogInternal(tabId) }, 150)
        } else {
            showEditTabDialogInternal(tabId)
        }
    }

    private fun showEditTabDialogInternal(tabId: String) {
        val index = tabs.indexOfFirst { it.id == tabId }
        if (index == -1) return
        val tab = tabs[index]

        val dialog = GlassDialog(this, R.layout.dialog_tab_editor_glass)

        if (!dialog.hasRequiredViews()) {
            toast("Dialog layout error - missing required views")
            return
        }

        dialog.dialogTitle?.text = "Edit Tab"
        dialog.nameInput?.setText(tab.name)
        dialog.urlInput?.setText(tab.url)
        dialog.emojiInput?.setText(tab.emoji ?: "")
        dialog.btnConfirm?.setText("Save")

        dialog.btnConfirm?.setOnClickListener {
            val newName = dialog.nameInput?.text?.toString()?.trim() ?: ""
            val rawUrl = dialog.urlInput?.text?.toString()?.trim() ?: ""
            val newEmoji = dialog.emojiInput?.text?.toString()?.trim() ?: ""
            if (RustCore.available) {
                try {
                    val result = JSONObject(RustCore.editTab(tabsToJsonString(), index, newName, rawUrl, newEmoji))
                    if (result.optBoolean("ok")) {
                        val updated = Tab.fromJson(result.getJSONObject("tab"))
                        tabs.clear(); tabs.addAll(parseTabsJson(result.getJSONArray("tabs")))
                        tabManager.saveTabs(tabs)
                        if (result.optBoolean("urlChanged")) webViews[tabId]?.loadUrl(updated.url)
                        refreshTabsMenu()
                        showTab(tabId)
                        dialog.dismiss()
                    }
                    return@setOnClickListener
                } catch (_: Throwable) {
                    // Fall back to the original Kotlin implementation.
                }
            }
            val newUrl = normalizeUrl(rawUrl)
            if (newName.isNotEmpty() && newUrl.isNotEmpty()) {
                val updated = tab.copy(name = newName, url = newUrl, emoji = newEmoji)
                tabs[index] = updated
                tabManager.saveTabs(tabs)
                if (tab.url != newUrl) webViews[tabId]?.loadUrl(newUrl)
                refreshTabsMenu()
                showTab(tabId)
                dialog.dismiss()
            }
        }

        dialog.btnCancel?.setOnClickListener { dialog.dismiss() }

        dialog.show()
    }

    private fun configureSystemBars() {
        try {
            val window = window
            // Edge-to-edge: content draws behind system bars
            WindowCompat.setDecorFitsSystemWindows(window, false)
            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)
            @Suppress("DEPRECATION")
            window.statusBarColor = Color.TRANSPARENT
            @Suppress("DEPRECATION")
            window.navigationBarColor = Color.TRANSPARENT
            val controller = WindowCompat.getInsetsController(window, findViewById<View>(android.R.id.content))
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
        } catch (t: Throwable) { Log.w(TAG, "System bar failed", t) }
    }

    private fun applyInsetsFallback() {
        root.setOnApplyWindowInsetsListener { _, insets ->
            if (insets == null) return@setOnApplyWindowInsetsListener insets
            val bars: Insets
            val ime: Insets
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                ime = insets.getInsets(WindowInsets.Type.ime())
                root.setPadding(bars.left, bars.top, bars.right, maxOf(bars.bottom, ime.bottom))
                onImeChanged(ime.bottom > 0)
                WindowInsets.CONSUMED
            } else {
                @Suppress("DEPRECATION")
                root.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop, insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                onImeChanged(insets.systemWindowInsetBottom > 0)
                insets
            }
        }
        root.requestApplyInsets()
    }

    private fun onImeChanged(visible: Boolean) {
        if (visible == imeVisible) return
        imeVisible = visible
        if (visible) root.postDelayed({
            if (imeVisible) webViews[currentTabId]?.evaluateJavascript("document.activeElement?.scrollIntoView({block:'center'})", null)
        }, IME_SCROLL_DELAY_MS)
    }

    private fun configureWebView(wv: WebView) {
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            useWideViewPort = true
            loadWithOverviewMode = true
            cacheMode = WebSettings.LOAD_DEFAULT
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            allowFileAccess = true
            allowContentAccess = true
        }
        WebView.setWebContentsDebuggingEnabled(true)
        wv.webViewClient = Client(wv)
        wv.webChromeClient = Chromium(wv)
        setUpDownloads(wv)
        wv.addJavascriptInterface(Saver(wv), JS_BRIDGE)
    }

    private inner class Client(private val wv: WebView) : WebViewClient() {
        private fun getTabId() = webViews.entries.find { it.value === wv }?.key ?: ""

        override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
            val uri = req?.url ?: return false
            if (uri.scheme == RETRY_SCHEME) { loadFresh(getTabId()); return true }
            return false
        }

        override fun onPageStarted(v: WebView?, u: String?, f: Bitmap?) {
            val id = getTabId()
            if (u != null && !u.startsWith("data:") && !u.startsWith("blob:")) errorShown[id] = false
            progressBars[id]?.isVisible = true
            if (id == currentTabId) {
                toolbarProgressLine.visibility = View.VISIBLE
                toolbarProgressLine.animate().scaleX(0f).setDuration(0).start()
            }
        }

        override fun onPageFinished(v: WebView?, u: String?) {
            val id = getTabId()
            progressBars[id]?.isVisible = false
            if (id == currentTabId) {
                toolbarProgressLine.animate().scaleX(1f).setDuration(200).withEndAction {
                    toolbarProgressLine.visibility = View.GONE
                }.start()
            }
        }

        override fun onReceivedError(v: WebView?, r: WebResourceRequest?, e: WebResourceError?) {
            if (r?.isForMainFrame == true) showErrorPage(getTabId())
        }

        override fun onReceivedHttpError(v: WebView?, r: WebResourceRequest?, res: WebResourceResponse?) {
            if (r?.isForMainFrame == true && (res?.statusCode ?: 0) >= 500) showErrorPage(getTabId())
        }
    }

    private inner class Chromium(private val wv: WebView) : WebChromeClient() {
        override fun onProgressChanged(v: WebView?, p: Int) {
            val id = webViews.entries.find { it.value === wv }?.key
            progressBars[id]?.isVisible = p < 100
            if (id == currentTabId) {
                toolbarProgressLine.visibility = View.VISIBLE
                toolbarProgressLine.animate().scaleX(p / 100f).setDuration(50).start()
            }
        }

        override fun onShowFileChooser(wv: WebView?, cb: ValueCallback<Array<Uri>>?, p: FileChooserParams?): Boolean {
            if (cb == null || p == null) return false
            fileCallback?.onReceiveValue(null)
            fileCallback = cb
            return try {
                if (p.mode == FileChooserParams.MODE_OPEN_MULTIPLE) multipleFilesLauncher.launch(p.acceptTypes)
                else singleFileLauncher.launch(p.acceptTypes)
                true
            } catch (e: Exception) { fileCallback = null; false }
        }
    }

    private fun loadFresh(id: String) {
        val tab = tabs.find { it.id == id } ?: return
        webViews[id]?.loadUrl(tab.url)
    }

    private fun showErrorPage(id: String) {
        val tab = tabs.find { it.id == id } ?: return
        errorShown[id] = true
        progressBars[id]?.isVisible = false
        if (id == currentTabId) {
            toolbarProgressLine.animate().scaleX(0f).setDuration(200).withEndAction {
                toolbarProgressLine.visibility = View.GONE
            }.start()
        }

        // Remove any existing error overlay
        val existingOverlay = webContainer.findViewById<View>(R.id.error_card)
        existingOverlay?.let { webContainer.removeView(it) }

        // Inflate glass error overlay
        val overlay = layoutInflater.inflate(R.layout.error_page_glass, webContainer, false)
        val errorTitle = overlay.findViewById<TextView>(R.id.errorTitle)
        val errorUrl = overlay.findViewById<TextView>(R.id.errorUrl)
        val btnRetry = overlay.findViewById<Button>(R.id.btn_retry)

        errorTitle.text = "Can't reach ${tab.name}"
        errorUrl.text = tab.url

        // Press animation for retry button (0.92 scale)
        btnRetry.setOnTouchListener { v, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    v.animate().scaleX(0.92f).scaleY(0.92f).setDuration(50).start()
                    false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    v.animate().scaleX(1f).scaleY(1f).setDuration(100).start()
                    false
                }
                else -> false
            }
        }

        btnRetry.setOnClickListener {
            webContainer.removeView(overlay)
            loadFresh(id)
        }

        // Add overlay to webContainer centered
        webContainer.addView(overlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ).apply { gravity = Gravity.CENTER })
    }

    private fun setUpDownloads(wv: WebView) {
        wv.setDownloadListener { url, ua, disp, mime, _ ->
            when {
                url.startsWith("blob:") -> saveBlob(wv, url)
                url.startsWith("data:") -> saveDataUrl(url)
                else -> downloadWithManager(wv, url, ua, disp, mime)
            }
        }
    }

    private fun downloadWithManager(wv: WebView, url: String, ua: String?, disp: String?, mime: String?) {
        withLegacyStoragePermission {
            val name = URLUtil.guessFileName(url, disp, mime)
            val req = DownloadManager.Request(Uri.parse(url)).apply {
                if (ua != null) addRequestHeader("User-Agent", ua)
                CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
                if (mime != null) setMimeType(mime)
                setTitle(name)
                setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
            }
            val dm = getSystemService(DOWNLOAD_SERVICE) as? DownloadManager
            dm?.let { registerDownloadReceiver(it, it.enqueue(req), name) }
        }
    }

    private fun registerDownloadReceiver(dm: DownloadManager, id: Long, name: String) {
        unregisterDownloadReceiver()
        downloadReceiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context?, i: Intent?) {
                if (i?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) == id) { unregisterDownloadReceiver(); toast("Saved: $name") }
            }
        }
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) registerReceiver(downloadReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
        else registerReceiver(downloadReceiver, filter)
    }

    private fun unregisterDownloadReceiver() {
        downloadReceiver?.let { try { unregisterReceiver(it) } catch (e: Exception) {} }
        downloadReceiver = null
    }

    private fun saveBlob(wv: WebView, url: String) {
        val js = "(function(){fetch(${JSONObject.quote(url)}).then(r=>r.blob()).then(b=>{var reader=new FileReader();reader.onloadend=()=>AndroidSaver.saveBase64File(reader.result.split(',')[1],b.type);reader.readAsDataURL(b)})})()"
        wv.evaluateJavascript(js, null)
    }

    private fun saveDataUrl(url: String) {
        try {
            val bytes = if (RustCore.available) {
                RustCore.decodeDataUrl(url)
            } else {
                val comma = url.indexOf(',')
                Base64.decode(url.substring(comma + 1), Base64.DEFAULT)
            }
            writeAndToast(bytes, "download", "application/octet-stream")
        } catch (e: Exception) { toast("Failed") }
    }

    private inner class Saver(private val wv: WebView) {
        @JavascriptInterface fun saveBase64File(b64: String?, mime: String?) {
            if (activeWebView.url?.let { Uri.parse(it).host }?.let { it == "localhost" || it == "127.0.0.1" } == false) return
            val bytes = Base64.decode(b64 ?: "", Base64.DEFAULT)
            val type = mime ?: "application/octet-stream"
            runOnUiThread { writeAndToast(bytes, "download_${System.currentTimeMillis()}", type) }
        }
    }

    private fun writeAndToast(bytes: ByteArray, name: String, mime: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uri = insertIntoMediaStore(bytes, name, mime)
            if (uri != null) toast("Saved to Downloads")
        } else withLegacyStoragePermission {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            val file = File(dir, name)
            FileOutputStream(file).use { it.write(bytes) }
            toast("Saved: $name")
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun insertIntoMediaStore(bytes: ByteArray, name: String, mime: String): Uri? {
        val values = ContentValues().apply { put(MediaStore.Downloads.DISPLAY_NAME, name); put(MediaStore.Downloads.MIME_TYPE, mime); put(MediaStore.Downloads.IS_PENDING, 1) }
        val uri = contentResolver.insert(MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY), values) ?: return null
        contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
        values.clear(); values.put(MediaStore.Downloads.IS_PENDING, 0)
        contentResolver.update(uri, values, null, null)
        return uri
    }

    private fun withLegacyStoragePermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q || ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) { action(); return }
        pendingAfterPermission = action
        requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), PERMISSION_WRITE_STORAGE)
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, gr: IntArray) {
        super.onRequestPermissionsResult(rc, p, gr)
        if (rc == PERMISSION_WRITE_STORAGE && gr.firstOrNull() == PackageManager.PERMISSION_GRANTED) { pendingAfterPermission?.invoke(); pendingAfterPermission = null }
    }

    private fun onFilesPicked(uris: List<Uri>) {
        fileCallback?.onReceiveValue(if (uris.isEmpty()) null else uris.toTypedArray())
        fileCallback = null
    }

    private fun setUpBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val activeWv = webViews[currentTabId]
                when {
                    activeWv?.canGoBack() == true -> activeWv.goBack()
                    drawerLayout.isDrawerOpen(drawerPanel) -> drawerLayout.closeDrawers()
                    else -> { isEnabled = false; onBackPressedDispatcher.onBackPressed() }
                }
            }
        })
    }

    override fun onCreateOptionsMenu(menu: Menu): Boolean { menuInflater.inflate(R.menu.menu_main, menu); return true }

    private fun getTabIconResource(emoji: String): Int {
        return when (emoji) {
            "💬" -> R.drawable.ic_chat
            "💻" -> R.drawable.ic_cloudcli
            else -> R.drawable.ic_tab
        }
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (drawerToggle.onOptionsItemSelected(item)) return true
        if (item.itemId == R.id.action_reload) {
            if (errorShown[currentTabId] == true) loadFresh(currentTabId)
            else webViews[currentTabId]?.reload()
            return true
        }
        return super.onOptionsItemSelected(item)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_CURRENT_TAB_ID, currentTabId)
    }

    override fun onDestroy() {
        unregisterDownloadReceiver()
        webViews.values.forEach { it.destroy() }
        super.onDestroy()
    }

    private val activeWebView: WebView get() = webViews[currentTabId] ?: throw IllegalStateException("No active WebView")
    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}
