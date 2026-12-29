package com.freellmapi.multitab

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Insets
import android.graphics.Rect
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Message
import android.provider.Settings
import android.util.Base64
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.SslErrorHandler
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.net.http.SslError
import android.webkit.MimeTypeMap
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ProgressBar
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.splashscreen.SplashScreen.Companion.installSplashScreen
import androidx.core.view.GravityCompat
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import androidx.drawerlayout.widget.DrawerLayout
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.textfield.TextInputLayout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

class MainActivity : AppCompatActivity() {

    private companion object {
        const val IME_SCROLL_DELAY_MS = 250L
        val BAR_COLOR = Color.parseColor("#121620")
        const val RETRY_SCHEME = "freellm-retry"
        const val TAG = "FreeLLMMulti"
        const val PERMISSION_WRITE_STORAGE = 2001
        const val PERMISSION_RECORD_AUDIO = 2002
        const val JS_BRIDGE = "AndroidSaver"
        const val KEY_CURRENT_TAB_ID = "current_tab_id"
        const val HEALTH_TIMEOUT_MS = 3000
        const val RETRY_PROBE_TIMEOUT_MS = 3000
        const val PAYLOAD_HEALTH = "health"
        val RETRY_DELAYS_MS = longArrayOf(2000L, 4000L, 8000L, 15000L)
        const val JS_BRIDGE_NOTIFY = "AndroidNotify"
        const val PERMISSION_WEB_NOTIFY_OS = 2004
    }

    private fun isAnimationsEnabled(): Boolean {
        return Settings.Global.getFloat(contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f) > 0f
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
    private lateinit var webContainer: FrameLayout
    private lateinit var mainContentView: View

    private lateinit var tabManager: TabManager
    private val tabs = mutableListOf<Tab>()
    private val webViews = mutableMapOf<String, WebView>()
    private val progressBars = mutableMapOf<String, ProgressBar>()
    private val errorShown = mutableMapOf<String, Boolean>()
    private val errorOverlays = mutableMapOf<String, View>()
    private val errorDetails = mutableMapOf<String, String>()
    private val tabUrls = ConcurrentHashMap<String, String>()
    private val tabOrigins = ConcurrentHashMap<String, String>()
    private val tabTokens = ConcurrentHashMap<String, String>()
    private val healthStates = mutableMapOf<String, Health.Result>()
    private var currentTabId: String = ""

    // Website notifications
    private lateinit var notificationStore: NotificationPermissionStore
    private val pendingNotifyRequests = mutableMapOf<String, MutableList<Pair<String, String>>>()
    private var activePermissionPrompt: String? = null
    private var pendingOsPermissionOrigin: String? = null
    private var pendingOsPermissionRequestIds: List<String> = emptyList()
    private var pendingOsPermissionTabId: String? = null
    private var pendingKeepAliveEnable = false
    private var pendingNotifSettingsRefresh: (() -> Unit)? = null

    private var fileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingAfterPermission: (() -> Unit)? = null
    private var pendingAudioRequest: PermissionRequest? = null

    // Background work: one executor for IO (downloads, scanner), one for health, one scheduler for retry.
    private val ioExecutor = Executors.newSingleThreadExecutor()
    private val downloadEngine by lazy {
        DownloadEngine(
            activity = this,
            executor = ioExecutor,
            isAllowed = { tabId -> isDownloadAllowed(tabId) },
            toast = { message -> toast(message) }
        )
    }
    private val healthExecutor = Executors.newSingleThreadExecutor()
    private val retryScheduler = Executors.newSingleThreadScheduledExecutor()
    private var healthCheckInFlight = false

    // Auto-retry for errored tabs.
    private var isResumed = false
    private var retryTabId: String? = null
    private var retryFuture: ScheduledFuture<*>? = null

    // OWN picker launchers: we control intent.type and omit EXTRA_MIME_TYPES entirely.
    // ActivityResultContracts.OpenDocument would put acceptTypes straight into
    // EXTRA_MIME_TYPES, which OEM DocumentsUI builds (TECNO/HiOS) use to gray out
    // every file whose MediaStore type does not match.
    private val pickFileLauncher = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        onPickerResult(result.resultCode, result.data)
    }

    private var imeVisible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        installSplashScreen()
        super.onCreate(savedInstanceState)
        tabManager = TabManager(this)
        tabs.addAll(tabManager.getTabs())

        val debuggable = (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) != 0
        WebView.setWebContentsDebuggingEnabled(debuggable)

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
        toolbarProgressLine.pivotX = 0f
        webContainer = findViewById(R.id.webContainer)
        mainContentView = findViewById(R.id.main_content) ?: findViewById(R.id.root)

        downloadEngine.registerCancelReceiver()
        setUpDrawer()
        setUpBackHandling()
        applyInsetsFallback()
        setupToolbarBlur()
        setUpToolbarButtons()
        setUpVersionFooter()
        findViewById<ImageButton>(R.id.btn_drawer_refresh)?.setOnClickListener { runHealthChecks() }

        notificationStore = NotificationPermissionStore(applicationContext)
        WebNotificationHelper.ensureChannels(applicationContext)
        WebNotificationHelper.eventSink = { tabId, clientId, event ->
            postToUi { dispatchNotifyEvent(tabId, clientId, event) }
        }

        val lastTabId = savedInstanceState?.getString(KEY_CURRENT_TAB_ID) ?: tabManager.getLastActiveTabId()
        val initialTabId = if (tabs.any { it.id == lastTabId }) lastTabId!! else tabs.first().id
        showTab(initialTabId)
        handleNotificationIntent(intent)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleNotificationIntent(intent)
    }

    /** Switch to the tab a tapped notification belongs to and fire its click event. */
    private fun handleNotificationIntent(intent: Intent?) {
        val tabId = intent?.getStringExtra(WebNotificationHelper.EXTRA_OPEN_TAB_ID)
        val clientId = intent?.getStringExtra(WebNotificationHelper.EXTRA_NOTIF_CLIENT_ID)
        val origin = intent?.getStringExtra(WebNotificationHelper.EXTRA_NOTIF_ORIGIN)
        if (tabId.isNullOrEmpty() && clientId.isNullOrEmpty()) return
        // Consume so a configuration change does not re-fire the click.
        try {
            intent.removeExtra(WebNotificationHelper.EXTRA_OPEN_TAB_ID)
            intent.removeExtra(WebNotificationHelper.EXTRA_NOTIF_CLIENT_ID)
            intent.removeExtra(WebNotificationHelper.EXTRA_NOTIF_ORIGIN)
        } catch (_: Throwable) {}

        if (!tabId.isNullOrEmpty() && tabs.any { it.id == tabId }) {
            showTab(tabId)
        }
        if (drawerLayout.isDrawerOpen(drawerPanel)) drawerLayout.closeDrawers()
        if (!clientId.isNullOrEmpty()) {
            if (clientId == "test") {
                toast("Notification tapped")
                return
            }
            WebNotificationHelper.markClicked(clientId)
            val resolvedTabId = tabId ?: currentTabId
            dispatchNotifyEvent(resolvedTabId, clientId, "click", origin)
        }
    }

    /** Dispatch a notification event into a tab's page (click only if the origin still matches). */
    private fun dispatchNotifyEvent(tabId: String, clientId: String, event: String, origin: String? = null) {
        val wv = webViews[tabId] ?: return
        if (event == "click" && !origin.isNullOrEmpty()) {
            val currentOrigin = tabOrigins[tabId]
            if (currentOrigin != origin) return
        }
        val js = "window.__freellmNotifyEvent && window.__freellmNotifyEvent(${JSONObject.quote(clientId)}, ${JSONObject.quote(event)});"
        try {
            wv.evaluateJavascript(js, null)
        } catch (_: Throwable) {}
    }

    private fun setUpVersionFooter() {
        val versionName = try {
            packageManager.getPackageInfo(packageName, 0).versionName ?: ""
        } catch (_: Throwable) {
            ""
        }
        val suffix = if (RustCore.available) " • Rust Core" else " • Kotlin Fallback"
        val text = (if (versionName.startsWith("v")) versionName else "v$versionName") + suffix
        findViewById<TextView>(R.id.drawer_version)?.text = text
    }

    override fun onResume() {
        super.onResume()
        isResumed = true
        if (errorShown[currentTabId] == true) startRetryLoop(currentTabId, 0)
        runHealthChecks()
        if (::notificationStore.isInitialized && notificationStore.isKeepAliveEnabled()) {
            // Back in the foreground: the service no longer needs to hold the process.
            KeepAliveService.stop(applicationContext)
        }
    }

    override fun onPause() {
        isResumed = false
        cancelRetry()
        if (::notificationStore.isInitialized && notificationStore.isKeepAliveEnabled()) {
            KeepAliveService.start(applicationContext)
            // Keep WebView JS timers, sockets and SSE streams running while backgrounded.
            webViews.values.forEach { wv ->
                try { wv.resumeTimers() } catch (_: Throwable) {}
            }
        }
        super.onPause()
    }

    private fun setUpDrawer() {
        // Set up RecyclerView for drawer items
        drawerRecyclerView.layoutManager = LinearLayoutManager(this)
        drawerAdapter = DrawerAdapter()
        drawerRecyclerView.adapter = drawerAdapter
        // Health updates arrive in bursts; change animations cross-fade rows and can
        // interrupt ShimmerView/alpha state, so keep item updates instant.
        drawerRecyclerView.itemAnimator = null

        // Vertical spacing between items plus the single 12dp horizontal gutter.
        val dp8 = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 8f, resources.displayMetrics).toInt()
        val dp4 = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 4f, resources.displayMetrics).toInt()
        val dp12 = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, 12f, resources.displayMetrics).toInt()

        drawerRecyclerView.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(outRect: Rect, view: View, parent: RecyclerView, state: RecyclerView.State) {
                val position = parent.getChildAdapterPosition(view)
                if (position == 0) {
                    outRect.bottom = dp8
                } else {
                    outRect.top = dp4
                    outRect.bottom = dp4
                }
                outRect.left = dp12
                outRect.right = dp12
            }
        })

        // Downloads list
        findViewById<Button>(R.id.btn_downloads)?.setOnClickListener { showDownloads() }

        // Notification settings
        findViewById<Button>(R.id.btn_notifications)?.setOnClickListener { showNotificationSettings() }

        // Reset to defaults button click
        findViewById<Button>(R.id.btn_reset_defaults)?.setOnClickListener {
            showResetDefaultsDialog()
        }

        // Drawer listener: refresh health on open.
        // No staggered fade-in here: setting alpha=0 on rows in onDrawerOpened raced with
        // rebound rows and left tab items permanently invisible.
        drawerLayout.addDrawerListener(object : DrawerLayout.DrawerListener {
            override fun onDrawerSlide(drawerView: View, slideOffset: Float) {
                // Scrim handled by DrawerLayout
            }

            override fun onDrawerOpened(drawerView: View) {
                runHealthChecks()
            }

            override fun onDrawerClosed(drawerView: View) {}

            override fun onDrawerStateChanged(newState: Int) {}
        })
        drawerLayout.setScrimColor(Color.parseColor("#99000000")) // 60% black
    }

    private fun refreshTabsMenu() {
        drawerAdapter.updateTabs()
    }

    private fun runHealthChecks() {
        if (isFinishing || isDestroyed || healthCheckInFlight || tabs.isEmpty()) return
        healthCheckInFlight = true
        val snapshot = tabsToJsonString()
        val ids = tabs.map { it.id }
        healthStates.keys.retainAll(ids.toSet())
        // Show "Checking…" only for tabs that have no result yet.
        notifyHealthChanged()
        healthExecutor.execute {
            val results = try {
                CoreBridge.checkTabsHealth(snapshot, HEALTH_TIMEOUT_MS)
            } catch (_: Throwable) {
                emptyList()
            }
            val byId = results.associateBy { it.tabId }
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                healthCheckInFlight = false
                val currentIds = tabs.map { it.id }.toSet()
                healthStates.keys.retainAll(currentIds)
                tabs.forEach { tab ->
                    val res = byId[tab.id]
                    healthStates[tab.id] = res ?: Health.Result(
                        tab.id, tab.name, tab.url, "", 0, false, null, null, "unavailable"
                    )
                }
                notifyHealthChanged()
            }
        }
    }

    private fun notifyHealthChanged() {
        if (tabs.isEmpty()) return
        // Payload update only: ShimmerView and the active state are not rebound.
        drawerAdapter.notifyHealthChanged()
    }

    // Drawer Adapter for RecyclerView
    private lateinit var drawerAdapter: DrawerAdapter

    private inner class DrawerAdapter : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        fun updateTabs() {
            notifyDataSetChanged()
        }

        fun notifyHealthChanged() {
            if (itemCount > 1) notifyItemRangeChanged(1, tabs.size, PAYLOAD_HEALTH)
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
            // Rows always render as plain, fully visible content (no lingering alpha/translation).
            resetRowPresentation(holder.itemView)
            if (position == 0) {
                (holder as HeaderViewHolder).bind()
            } else {
                val index = position - 1
                val tab = tabs.getOrNull(index) ?: return
                (holder as TabViewHolder).bindTab(tab, tab.id == currentTabId)
            }
        }

        override fun onViewAttachedToWindow(holder: RecyclerView.ViewHolder) {
            super.onViewAttachedToWindow(holder)
            resetRowPresentation(holder.itemView)
        }

        override fun onViewRecycled(holder: RecyclerView.ViewHolder) {
            resetRowPresentation(holder.itemView)
            super.onViewRecycled(holder)
        }

        override fun onBindViewHolder(holder: RecyclerView.ViewHolder, position: Int, payloads: MutableList<Any>) {
            if (position > 0 && payloads.contains(PAYLOAD_HEALTH) && holder is TabViewHolder) {
                val tab = tabs.getOrNull(position - 1) ?: return
                holder.bindHealth(tab.id)
                return
            }
            super.onBindViewHolder(holder, position, payloads)
        }

        inner class HeaderViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val addUrl: View = view.findViewById(R.id.btn_add_url)
            private val scanPorts: View = view.findViewById(R.id.btn_scan_ports)

            fun bind() {
                addUrl.setOnClickListener { showAddTabDialog() }
                scanPorts.setOnClickListener { showPortScannerDialog() }
            }
        }

        inner class TabViewHolder(view: View) : RecyclerView.ViewHolder(view) {
            private val icon: ImageView = view.findViewById(R.id.item_icon)
            private val title: TextView = view.findViewById(R.id.item_title)
            private val check: ImageView = view.findViewById(R.id.item_check)
            private val shimmer: ShimmerView = view.findViewById(R.id.item_shimmer)
            private val btnMore: ImageButton = view.findViewById(R.id.btn_more)
            private val statusDot: View = view.findViewById(R.id.item_status_dot)
            private val statusText: TextView = view.findViewById(R.id.item_status_text)

            fun bindTab(tab: Tab, isActive: Boolean) {
                val emoji = tab.emoji
                if (!emoji.isNullOrBlank()) {
                    title.text = "$emoji ${tab.name}".trim()
                    icon.visibility = View.GONE
                } else {
                    title.text = tab.name
                    icon.visibility = View.VISIBLE
                    icon.setImageResource(
                        when (tab.name.lowercase()) {
                            "chat" -> R.drawable.ic_chat
                            "cloudcli" -> R.drawable.ic_cloudcli
                            else -> R.drawable.ic_tab
                        }
                    )
                    icon.setColorFilter(
                        if (isActive) ContextCompat.getColor(this@MainActivity, R.color.accent)
                        else ContextCompat.getColor(this@MainActivity, R.color.text_primary)
                    )
                }
                check.visibility = if (isActive) View.VISIBLE else View.GONE
                title.setTypeface(title.typeface, if (isActive) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                title.setTextColor(if (isActive) ContextCompat.getColor(this@MainActivity, R.color.accent) else ContextCompat.getColor(this@MainActivity, R.color.text_primary))
                itemView.setBackgroundResource(if (isActive) R.drawable.drawer_item_active else R.drawable.drawer_item_bg)

                bindHealth(tab.id)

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

            /** Health refresh only: updates the dot and status label, nothing else. */
            fun bindHealth(tabId: String) {
                val result = healthStates[tabId]
                val status = Health.statusOf(result)
                statusDot.setBackgroundResource(
                    when (status) {
                        Health.Status.ONLINE -> R.drawable.status_dot_online
                        Health.Status.OFFLINE -> R.drawable.status_dot_offline
                        else -> R.drawable.status_dot_checking
                    }
                )
                statusText.text = Health.statusLabel(result)
            }
        }
    }

    private fun setUpToolbarButtons() {
        // Hamburger button opens drawer
        btnHamburger.setOnClickListener { drawerLayout.openDrawer(GravityCompat.START) }

        // Reload button reloads current tab
        btnReload.setOnClickListener { reloadCurrentTab() }

        applyPressAnim(btnHamburger)
        applyPressAnim(btnReload)
    }

    /** Press animation (0.92 scale). */
    private fun applyPressAnim(view: View) {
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

    private fun setupToolbarBlur() {
        // Crisp translucent pill on all API levels; no RenderEffect blur.
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            floatingToolbarContainer.background = ContextCompat.getDrawable(this, R.drawable.toolbar_pill_floating_fallback)
        }
    }

    /** Rows must always render plainly; nothing here may leave alpha/translation set. */
    private fun resetRowPresentation(view: View) {
        view.animate().cancel()
        view.alpha = 1f
        view.translationX = 0f
        view.visibility = View.VISIBLE
    }

    private fun reloadCurrentTab() {
        cancelRetry()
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
            configureWebView(wv, tabId)
            webContainer.addView(wv)
            webViews[tabId] = wv

            val pb = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                layoutParams = FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, (3 * resources.displayMetrics.density).toInt()).apply {
                    gravity = Gravity.TOP
                }
                isIndeterminate = true
                visibility = View.GONE
            }
            webContainer.addView(pb)
            progressBars[tabId] = pb
            errorShown[tabId] = false
            tabUrls[tabId] = tab.url
            wv.loadUrl(tab.url)

            wv
        }
    }

    /** Apply the per-tab visibility rules: overlay iff active && error; WebView iff active && !error; progress iff active && !error && <100. */
    private fun applyTabVisibility(tabId: String) {
        val active = tabId == currentTabId
        val hasError = errorShown[tabId] == true
        errorOverlays[tabId]?.isVisible = active && hasError
        webViews[tabId]?.isVisible = active && !hasError
        val progress = webViews[tabId]?.progress ?: 100
        progressBars[tabId]?.isVisible = active && !hasError && progress < 100
    }

    private fun showTab(tabId: String) {
        val index = tabs.indexOfFirst { it.id == tabId }
        if (index == -1) return

        if (currentTabId != tabId) cancelRetry()

        currentTabId = tabId
        tabManager.setLastActiveTabId(tabId)

        tabs.forEach { applyTabVisibility(it.id) }
        getOrCreateWebView(tabId)
        tabs.forEach { applyTabVisibility(it.id) }

        // Update floating toolbar title with emoji
        val tab = tabs[index]
        toolbarTitle.text = "${tab.emoji ?: ""} ${tab.name}".trim()

        // Update progress line
        if (errorShown[tabId] == true) {
            hideToolbarProgress()
        } else {
            val progress = webViews[tabId]?.progress ?: 100
            if (progress < 100) {
                toolbarProgressLine.visibility = View.VISIBLE
                toolbarProgressLine.animate().scaleX(progress / 100f).setDuration(100).start()
            } else {
                hideToolbarProgress()
            }
        }

        if (errorShown[tabId] == true && isResumed) startRetryLoop(tabId, 0)

        // Update drawer adapter to reflect active tab
        drawerAdapter.updateTabs()
    }

    private fun hideToolbarProgress() {
        toolbarProgressLine.animate().scaleX(0f).setDuration(200).withEndAction {
            toolbarProgressLine.visibility = View.GONE
        }.start()
    }

    private fun showAddTabDialog() {
        // Close drawer first, then show dialog after it closes
        if (drawerLayout.isDrawerOpen(drawerPanel)) {
            drawerLayout.closeDrawer(drawerPanel)
            drawerLayout.postDelayed({ showAddTabDialogInternal() }, 150)
        } else {
            showAddTabDialogInternal()
        }
    }

    private fun setFieldError(input: EditText?, message: String?) {
        val til = input?.parent as? TextInputLayout
        if (til != null) {
            til.error = message
            if (message != null) til.isErrorEnabled = true
        } else if (!message.isNullOrEmpty()) {
            toast(message)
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
            setFieldError(dialog.nameInput, null)
            setFieldError(dialog.urlInput, null)
            val (error, newTabId) = addTabFromInput(name, url, emoji)
            when (error) {
                null -> {
                    if (newTabId != null) showTab(newTabId)
                    dialog.dismiss()
                }
                "invalid" -> {
                    if (name.isEmpty()) setFieldError(dialog.nameInput, "Enter a name")
                    else setFieldError(dialog.urlInput, "Enter a URL")
                }
                "duplicate" -> setFieldError(dialog.urlInput, "This URL is already added")
                else -> setFieldError(dialog.urlInput, "Could not add tab")
            }
        }

        dialog.btnCancel?.setOnClickListener { dialog.dismiss() }

        dialog.show()
    }

    /** Rust first, Kotlin fallback second. Returns (errorCode or null, newTabId or null). */
    private fun addTabFromInput(name: String, rawUrl: String, emoji: String): Pair<String?, String?> {
        if (RustCore.available) {
            try {
                val result = JSONObject(RustCore.addTab(tabsToJsonString(), name, rawUrl, emoji))
                if (result.optBoolean("ok")) {
                    val newTab = Tab.fromJson(result.getJSONObject("tab"))
                    val updated = parseTabsJson(result.getJSONArray("tabs"))
                    tabs.clear(); tabs.addAll(updated)
                    tabManager.saveTabs(tabs)
                    refreshTabsMenu()
                    return null to newTab.id
                }
                val err = result.optNonNullString("error") ?: "invalid"
                return err to null
            } catch (_: Throwable) {
                // Fall back to the original Kotlin implementation.
            }
        }
        val n = name.trim()
        val u = rawUrl.trim()
        if (n.isEmpty() || u.isEmpty()) return "invalid" to null
        if (UrlRules.isDisallowedScheme(u)) return "invalid" to null
        val normalized = normalizeUrl(u)
        if (normalized.isEmpty()) return "invalid" to null
        if (tabs.any { it.url == normalized }) return "duplicate" to null
        val newTab = Tab(name = n, url = normalized, emoji = emoji.trim().takeIf { it.isNotEmpty() })
        tabs.add(newTab)
        tabManager.saveTabs(tabs)
        refreshTabsMenu()
        return null to newTab.id
    }

    private fun normalizeUrl(url: String): String = CoreBridge.normalizeUrl(url)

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
                            val next = result.optNonNullString("nextActiveTabId")
                            if (next != null) showTab(next)
                            dialog.dismiss()
                            return@setOnClickListener
                        } else if (result.optNonNullString("error") == "last") {
                            toast("Keep at least one tab")
                        }
                        dialog.dismiss()
                        return@setOnClickListener
                    } catch (_: Throwable) {
                        // Fall back to the original Kotlin implementation.
                    }
                }
                val wasActive = currentTabId == tabId
                cleanupWebView(tabId)
                tabs.removeAt(index)
                tabManager.saveTabs(tabs)
                refreshTabsMenu()

                if (wasActive) showTab(tabs.first().id)
            }
            dialog.dismiss()
        }

        dialog.btnCancel?.setOnClickListener { dialog.dismiss() }

        dialog.show()
    }

    private fun cleanupWebView(tabId: String) {
        if (retryTabId == tabId) cancelRetry()
        webViews.remove(tabId)?.let { wv ->
            try {
                webContainer.removeView(wv)
                wv.destroy()
            } catch (_: Throwable) {
                // WebView may already be tearing down (renderer crash).
            }
        }
        progressBars.remove(tabId)?.let { pb ->
            try { webContainer.removeView(pb) } catch (_: Throwable) {}
        }
        clearErrorOverlay(tabId)
        errorShown.remove(tabId)
        errorDetails.remove(tabId)
        tabUrls.remove(tabId)
        healthStates.remove(tabId)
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
            cancelRetry()
            // Detach every existing WebView, progress bar and error overlay before clearing state.
            val existingIds = linkedSetOf<String>()
            existingIds.addAll(tabs.map { it.id })
            existingIds.addAll(webViews.keys)
            existingIds.addAll(progressBars.keys)
            existingIds.addAll(errorOverlays.keys)
            existingIds.forEach { cleanupWebView(it) }
            errorOverlays.values.toList().forEach { overlay ->
                try { webContainer.removeView(overlay) } catch (_: Throwable) {}
            }

            webViews.clear()
            progressBars.clear()
            errorShown.clear()
            errorOverlays.clear()
            errorDetails.clear()
            tabUrls.clear()
            healthStates.clear()
            currentTabId = ""

            val defaults = mutableListOf(
                Tab(name = "Chat", url = "http://172.28.2.2:3001/models/chat", emoji = "💬"),
                Tab(name = "CloudCLI", url = "http://172.28.2.2:3002", emoji = "☁️")
            )

            tabs.clear()
            tabs.addAll(defaults)
            tabManager.saveTabs(defaults)
            refreshTabsMenu()

            // Show first tab
            showTab(defaults.first().id)
            dialog.dismiss()
            toast("Restored default tabs")
            runHealthChecks()
        }

        dialog.btnCancel?.setOnClickListener { dialog.dismiss() }
        dialog.show()
    }

    private fun showEditTabDialog(tabId: String) {
        val index = tabs.indexOfFirst { it.id == tabId }
        if (index == -1) return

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
            val currentIndex = tabs.indexOfFirst { it.id == tabId }
            if (currentIndex == -1) { dialog.dismiss(); return@setOnClickListener }
            val newName = dialog.nameInput?.text?.toString()?.trim() ?: ""
            val rawUrl = dialog.urlInput?.text?.toString()?.trim() ?: ""
            val newEmoji = dialog.emojiInput?.text?.toString()?.trim() ?: ""
            setFieldError(dialog.nameInput, null)
            setFieldError(dialog.urlInput, null)
            val result = editTabFromInput(currentIndex, newName, rawUrl, newEmoji)
            when (result.first) {
                null -> {
                    if (result.second) {
                        clearErrorOverlay(tabId)
                        cancelRetry()
                        loadFresh(tabId)
                    }
                    refreshTabsMenu()
                    showTab(tabId)
                    dialog.dismiss()
                }
                "invalid" -> {
                    if (newName.isEmpty()) setFieldError(dialog.nameInput, "Enter a name")
                    else setFieldError(dialog.urlInput, "Enter a URL")
                }
                "duplicate" -> setFieldError(dialog.urlInput, "This URL is already added")
                else -> setFieldError(dialog.urlInput, "Could not save tab")
            }
        }

        dialog.btnCancel?.setOnClickListener { dialog.dismiss() }

        dialog.show()
    }

    /** Rust first, Kotlin fallback second. Returns (errorCode or null, urlChanged). */
    private fun editTabFromInput(index: Int, name: String, rawUrl: String, emoji: String): Pair<String?, Boolean> {
        if (index !in tabs.indices) return "invalid" to false
        if (RustCore.available) {
            try {
                val result = JSONObject(RustCore.editTab(tabsToJsonString(), index, name, rawUrl, emoji))
                if (result.optBoolean("ok")) {
                    val updated = parseTabsJson(result.getJSONArray("tabs"))
                    tabs.clear(); tabs.addAll(updated)
                    tabManager.saveTabs(tabs)
                    refreshTabsMenu()
                    return null to result.optBoolean("urlChanged")
                }
                val err = result.optNonNullString("error") ?: "invalid"
                return err to false
            } catch (_: Throwable) {
                // Fall back to the original Kotlin implementation.
            }
        }
        val n = name.trim()
        if (n.isEmpty()) return "invalid" to false
        if (rawUrl.trim().isEmpty() || UrlRules.isDisallowedScheme(rawUrl)) return "invalid" to false
        val newUrl = normalizeUrl(rawUrl.trim())
        if (newUrl.isEmpty()) return "invalid" to false
        if (tabs.withIndex().any { it.index != index && it.value.url == newUrl }) return "duplicate" to false
        val old = tabs[index]
        val updated = old.copy(name = n, url = newUrl, emoji = emoji.trim().takeIf { it.isNotEmpty() })
        tabs[index] = updated
        tabManager.saveTabs(tabs)
        refreshTabsMenu()
        return null to (old.url != newUrl)
    }

    private fun showPortScannerDialog(replaceTabId: String? = null) {
        if (isFinishing || isDestroyed) return
        if (replaceTabId == null && drawerLayout.isDrawerOpen(drawerPanel)) {
            drawerLayout.closeDrawer(drawerPanel)
            drawerLayout.postDelayed({ showPortScannerDialog(null) }, 150)
            return
        }
        val dialog = PortScannerDialog(
            activity = this,
            executor = ioExecutor,
            replaceTabId = replaceTabId,
            existingUrls = { JSONArray().apply { tabs.forEach { put(it.url) } } },
            isTabUrlAdded = { url -> tabs.any { it.url == url } },
            onAdd = { svc ->
                val (error, newId) = addTabFromInput(svc.name, svc.url, svc.emoji)
                if (error == null && newId != null) {
                    showTab(newId)
                    true
                } else {
                    if (error == "duplicate") toast("Already added")
                    false
                }
            },
            onUseUrl = { tabId, url -> replaceTabUrl(tabId, url) }
        )
        dialog.show()
    }

    /** Replace mode: point the tab at the discovered URL, clear its error card and reload. */
    private fun replaceTabUrl(tabId: String, rawUrl: String) {
        val index = tabs.indexOfFirst { it.id == tabId }
        if (index == -1) return
        val tab = tabs[index]
        val normalized = normalizeUrl(rawUrl)
        if (normalized.isEmpty()) { toast("Invalid URL"); return }
        if (tab.url == normalized) {
            clearErrorOverlay(tabId)
            loadFresh(tabId)
            return
        }
        val (error, urlChanged) = editTabFromInput(index, tab.name, normalized, tab.emoji ?: "")
        if (error != null) {
            toast(if (error == "duplicate") "This URL is already added" else "Could not update tab")
            return
        }
        if (urlChanged) {
            clearErrorOverlay(tabId)
            cancelRetry()
            loadFresh(tabId)
            showTab(tabId)
        }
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

    private fun configureWebView(wv: WebView, tabId: String) {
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
        wv.webViewClient = Client(tabId)
        wv.webChromeClient = Chromium(tabId)
        setUpDownloads(wv, tabId)
        wv.addJavascriptInterface(Saver(tabId), JS_BRIDGE)

        val token = tabTokens.getOrPut(tabId) { java.util.UUID.randomUUID().toString() }
        tabOrigins[tabId] = CoreBridge.normalizeOrigin(tabUrls[tabId] ?: "") ?: ""
        val notifyBridge = AndroidNotify(this, tabId, token, notificationBridgeHost)
        wv.addJavascriptInterface(notifyBridge, JS_BRIDGE_NOTIFY)
    }

    // ------------------------------------------------- Website notifications

    private val notificationBridgeHost = object : NotificationBridgeHost {
        override fun notificationOriginForTab(tabId: String): String? =
            tabOrigins[tabId]?.takeIf { it.isNotEmpty() }

        override fun requestWebNotificationPermission(tabId: String, origin: String, requestId: String) {
            postToUi { requestWebNotificationPermissionUi(tabId, origin, requestId) }
        }

        override fun resolveWebNotificationPermission(tabId: String, requestId: String, state: String) {
            postToUi {
                if (isFinishing || isDestroyed) {
                    Log.w("FreeLLMNotify", "resolve dropped (activity finishing) tab=$tabId rid=$requestId state=$state")
                } else {
                    resolveJsPermission(tabId, requestId, state)
                }
            }
        }
    }

    private fun injectNotificationPolyfill(wv: WebView?, tabId: String, url: String?) {
        if (wv == null || url == null) return
        val isHttp = url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)
        if (!isHttp) return
        val token = tabTokens[tabId] ?: return
        try {
            wv.evaluateJavascript(NotificationScripts.injected(token), null)
        } catch (_: Throwable) {}
    }

    /** Update the UI-thread origin for a tab and drop the old origin's cached branch. */
    private fun updateTabOrigin(tabId: String, url: String) {
        tabOrigins[tabId] = CoreBridge.normalizeOrigin(url) ?: ""
    }

    private fun resolveJsPermission(tabId: String, requestId: String, state: String) {
        val wv = webViews[tabId]
        if (wv == null) {
            Log.w("FreeLLMNotify", "resolveJsPermission: no WebView tab=$tabId rid=$requestId state=$state")
            return
        }
        Log.i("FreeLLMNotify", "resolveJsPermission tab=$tabId rid=$requestId state=$state")
        val js = "window.__freellmNotifyResolvePermission && window.__freellmNotifyResolvePermission(${JSONObject.quote(requestId)}, ${JSONObject.quote(state)});"
        try {
            wv.evaluateJavascript(js, null)
        } catch (t: Throwable) {
            Log.w("FreeLLMNotify", "resolveJsPermission evaluateJavascript failed rid=$requestId", t)
        }
    }

    private fun requestWebNotificationPermissionUi(tabId: String, origin: String, requestId: String) {
        if (isFinishing || isDestroyed) {
            Log.w("FreeLLMNotify", "permission UI skipped (finishing) tab=$tabId rid=$requestId")
            resolveJsPermission(tabId, requestId, NotificationPermissionStore.STATE_DEFAULT)
            return
        }
        val pending = pendingNotifyRequests.getOrPut(origin) { mutableListOf() }
        if (!pending.any { it.first == tabId && it.second == requestId }) {
            pending.add(tabId to requestId)
        }
        // One dialog per origin: coalesce duplicate requests.
        if (activePermissionPrompt == origin) {
            Log.i("FreeLLMNotify", "permission dialog already active for origin=$origin; queued rid=$requestId")
            return
        }
        if (activePermissionPrompt != null) {
            Log.i("FreeLLMNotify", "permission dialog active for ${activePermissionPrompt}; queued origin=$origin rid=$requestId")
            return
        }

        activePermissionPrompt = origin
        Log.i("FreeLLMNotify", "showing permission dialog origin=$origin tab=$tabId rid=$requestId")
        showNotificationPermissionDialog(tabId, origin)
    }

    /** Show the next queued origin prompt, if any is waiting. */
    private fun showNextQueuedPermissionPrompt() {
        if (activePermissionPrompt != null || isFinishing || isDestroyed) return
        val nextOrigin = pendingNotifyRequests.keys.firstOrNull() ?: return
        val first = pendingNotifyRequests[nextOrigin]?.firstOrNull() ?: return
        activePermissionPrompt = nextOrigin
        if (!isFinishing && !isDestroyed) showNotificationPermissionDialog(first.first, nextOrigin)
    }

    private fun showNotificationPermissionDialog(tabId: String, origin: String) {
        val dialog = GlassDialog(this, R.layout.dialog_notification_permission)
        dialog.setCanceledOnTouchOutside(true)
        dialog.dialogTitle?.text = "Allow Notifications?"
        dialog.messageText?.text = "$origin wants to send you notifications."
        dialog.findViewById<TextView>(R.id.notif_perm_origin)?.text = origin
        val tab = tabs.find { it.id == tabId }
        val tabLabel = if (tab != null) {
            listOfNotNull(tab.emoji?.takeIf { it.isNotBlank() }, tab.name).joinToString(" ")
        } else {
            ""
        }
        dialog.findViewById<TextView>(R.id.notif_perm_tab)?.apply {
            text = tabLabel
            visibility = if (tabLabel.isEmpty()) View.GONE else View.VISIBLE
        }

        var resolved = false
        fun finish(state: String, persist: String?) {
            if (resolved) return
            resolved = true
            Log.i("FreeLLMNotify", "permission dialog finished origin=$origin state=$state persist=$persist")
            if (persist != null) notificationStore.setState(origin, persist)
            activePermissionPrompt = null
            val pending = pendingNotifyRequests.remove(origin) ?: emptyList()
            pending.forEach { (t, rid) -> resolveJsPermission(t, rid, state) }
            try { dialog.dismiss() } catch (_: Throwable) {}
            showNextQueuedPermissionPrompt()
        }

        dialog.btnConfirm?.apply {
            text = "Allow"
            setOnClickListener {
                resolved = true
                activePermissionPrompt = null
                Log.i("FreeLLMNotify", "permission dialog Allow origin=$origin pending=${pendingNotifyRequests[origin]?.size ?: 0}")
                try { dialog.dismiss() } catch (_: Throwable) {}
                val pending = pendingNotifyRequests.remove(origin) ?: emptyList()
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                    ContextCompat.checkSelfPermission(this@MainActivity, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
                ) {
                    Log.i("FreeLLMNotify", "requesting OS POST_NOTIFICATIONS for origin=$origin")
                    pendingOsPermissionOrigin = origin
                    pendingOsPermissionRequestIds = pending.map { it.second }
                    pendingOsPermissionTabId = pending.firstOrNull()?.first ?: tabId
                    requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), PERMISSION_WEB_NOTIFY_OS)
                } else {
                    notificationStore.setState(origin, NotificationPermissionStore.STATE_GRANTED)
                    pending.forEach { (t, rid) -> resolveJsPermission(t, rid, NotificationPermissionStore.STATE_GRANTED) }
                    showNextQueuedPermissionPrompt()
                }
            }
        }
        dialog.btnCancel?.apply {
            text = "Block"
            setOnClickListener { finish(NotificationPermissionStore.STATE_DENIED, NotificationPermissionStore.STATE_DENIED) }
        }
        dialog.setOnCancelListener {
            // Back / outside tap: do not permanently block.
            finish(NotificationPermissionStore.STATE_DEFAULT, null)
        }
        dialog.show()
    }

    private fun onWebNotificationOsPermissionResult(granted: Boolean) {
        val origin = pendingOsPermissionOrigin
        val requestIds = pendingOsPermissionRequestIds
        val tabId = pendingOsPermissionTabId
        pendingOsPermissionOrigin = null
        pendingOsPermissionRequestIds = emptyList()
        pendingOsPermissionTabId = null
        if (origin == null) return
        Log.i("FreeLLMNotify", "OS notification permission result granted=$granted origin=$origin ids=$requestIds")
        if (granted) {
            notificationStore.setState(origin, NotificationPermissionStore.STATE_GRANTED)
            requestIds.forEach { rid -> if (tabId != null) resolveJsPermission(tabId, rid, NotificationPermissionStore.STATE_GRANTED) }
            pendingNotifSettingsRefresh?.invoke()
            showNextQueuedPermissionPrompt()
            return
        }
        // Denied at the OS layer: resolve "default" so the site can retry after the
        // user enables notifications in Android Settings, and offer to open them.
        requestIds.forEach { rid -> if (tabId != null) resolveJsPermission(tabId, rid, NotificationPermissionStore.STATE_DEFAULT) }
        showNextQueuedPermissionPrompt()
        toast("Enable notifications in Android Settings to allow alerts")
        if (!shouldShowRequestPermissionRationale(Manifest.permission.POST_NOTIFICATIONS)) {
            AlertDialog.Builder(this)
                .setTitle("Notifications are off")
                .setMessage("This app's notifications are disabled in Android Settings. Open Settings to turn them on?")
                .setPositiveButton("Open Settings") { _, _ -> openAppNotificationSettings() }
                .setNegativeButton("Later", null)
                .show()
        }
    }

    private fun openAppNotificationSettings() {
        try {
            val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(intent)
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName")))
            } catch (_: Throwable) {
                toast("Open Settings > Apps > FreeLLM Multi")
            }
        }
    }

    private fun showNotificationSettings() {
        if (isFinishing || isDestroyed) return
        if (drawerLayout.isDrawerOpen(drawerPanel)) {
            drawerLayout.closeDrawer(drawerPanel)
            drawerLayout.postDelayed({ showNotificationSettingsInternal() }, 150)
        } else {
            showNotificationSettingsInternal()
        }
    }

    private fun showNotificationSettingsInternal() {
        if (isFinishing || isDestroyed) return
        val dialog = GlassDialog(this, R.layout.dialog_notification_settings)
        dialog.dialogTitle?.text = "Notifications"

        val osStatus = dialog.findViewById<TextView>(R.id.notif_os_status)
        val btnOsSettings = dialog.findViewById<Button>(R.id.btn_notif_os_settings)
        val keepAliveSwitch = dialog.findViewById<Switch>(R.id.switch_keep_alive)
        val btnTest = dialog.findViewById<Button>(R.id.btn_notif_test)
        val sitesList = dialog.findViewById<RecyclerView>(R.id.notif_sites_list)
        val sitesEmpty = dialog.findViewById<TextView>(R.id.notif_sites_empty)
        val btnClearAll = dialog.findViewById<Button>(R.id.btn_notif_clear_all)
        val btnClose = dialog.findViewById<Button>(R.id.btn_notif_close)

        btnOsSettings?.setOnClickListener { openAppNotificationSettings() }

        keepAliveSwitch?.isChecked = notificationStore.isKeepAliveEnabled()
        keepAliveSwitch?.setOnCheckedChangeListener { sw, isChecked -> onKeepAliveSwitch(sw, isChecked) }

        btnTest?.setOnClickListener {
            if (!WebNotificationHelper.osNotificationsEnabled(this)) {
                toast("Enable notifications in Android Settings first")
                return@setOnClickListener
            }
            val ok = WebNotificationHelper.postTestNotification(this, currentTabId)
            toast(if (ok) "Test notification sent" else "Could not post notification")
        }

        btnClose?.setOnClickListener { dialog.dismiss() }

        val adapter = NotificationSitesAdapter()
        sitesList?.layoutManager = LinearLayoutManager(this)
        sitesList?.adapter = adapter
        btnClearAll?.setOnClickListener {
            notificationStore.clearAll()
            refreshNotificationSettingsDialog(osStatus, sitesList, sitesEmpty, btnClearAll, adapter)
        }

        fun refresh() =
            refreshNotificationSettingsDialog(osStatus, sitesList, sitesEmpty, btnClearAll, adapter)

        pendingNotifSettingsRefresh = { if (dialog.isShowing) refresh() }
        dialog.setOnDismissListener { pendingNotifSettingsRefresh = null }
        refresh()
        dialog.show()
    }

    private fun onKeepAliveSwitch(sw: android.widget.CompoundButton, checked: Boolean) {
        if (checked) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
            ) {
                sw.setOnCheckedChangeListener(null)
                sw.isChecked = false
                sw.setOnCheckedChangeListener { s, c -> onKeepAliveSwitch(s, c) }
                pendingKeepAliveEnable = true
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), PERMISSION_WEB_NOTIFY_OS)
            } else {
                notificationStore.setKeepAliveEnabled(true)
                toast("Background keep-alive is on")
            }
        } else {
            notificationStore.setKeepAliveEnabled(false)
            KeepAliveService.stop(applicationContext)
            toast("Background keep-alive is off")
        }
    }

    private fun refreshNotificationSettingsDialog(
        osStatus: TextView?,
        sitesList: RecyclerView?,
        sitesEmpty: TextView?,
        btnClearAll: Button?,
        adapter: NotificationSitesAdapter
    ) {
        val enabled = WebNotificationHelper.osNotificationsEnabled(this)
        osStatus?.text = if (enabled) "Enabled — alerts can appear" else "Disabled in Android Settings"
        val origins = notificationStore.getAllOrigins()
        adapter.submit(origins) {
            notificationStore.removeOrigin(it)
            pendingNotifSettingsRefresh?.invoke()
        }
        adapter.onToggle = { origin, state ->
            val next = if (state == NotificationPermissionStore.STATE_GRANTED) {
                NotificationPermissionStore.STATE_DENIED
            } else {
                NotificationPermissionStore.STATE_GRANTED
            }
            notificationStore.setState(origin, next)
            pendingNotifSettingsRefresh?.invoke()
        }
        adapter.onRemove = { origin ->
            notificationStore.removeOrigin(origin)
            pendingNotifSettingsRefresh?.invoke()
        }
        val empty = origins.isEmpty()
        sitesEmpty?.visibility = if (empty) View.VISIBLE else View.GONE
        sitesList?.visibility = if (empty) View.GONE else View.VISIBLE
        btnClearAll?.isEnabled = !empty
    }

    private inner class NotificationSitesAdapter : RecyclerView.Adapter<NotificationSitesAdapter.Holder>() {
        private val items = mutableListOf<Pair<String, String>>()
        var onToggle: (String, String) -> Unit = { _, _ -> }
        var onRemove: (String) -> Unit = { }

        fun submit(list: List<Pair<String, String>>, onRemove: (String) -> Unit) {
            items.clear()
            items.addAll(list)
            this.onRemove = onRemove
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder =
            Holder(layoutInflater.inflate(R.layout.item_notification_site, parent, false))

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: Holder, position: Int) = holder.bind(items[position])

        inner class Holder(view: View) : RecyclerView.ViewHolder(view) {
            private val origin: TextView = view.findViewById(R.id.notif_site_origin)
            private val state: TextView = view.findViewById(R.id.notif_site_state)
            private val toggle: Button = view.findViewById(R.id.notif_site_toggle)
            private val remove: Button = view.findViewById(R.id.notif_site_remove)

            fun bind(item: Pair<String, String>) {
                origin.text = item.first
                val granted = item.second == NotificationPermissionStore.STATE_GRANTED
                state.text = if (granted) "Allowed" else "Blocked"
                toggle.text = if (granted) "Block" else "Allow"
                toggle.setOnClickListener { onToggle(item.first, item.second) }
                remove.setOnClickListener { onRemove(item.first) }
            }
        }
    }

    private fun handlePendingKeepAliveResult(granted: Boolean) {
        if (!pendingKeepAliveEnable) return
        pendingKeepAliveEnable = false
        if (granted) {
            notificationStore.setKeepAliveEnabled(true)
            toast("Background keep-alive is on")
        } else {
            toast("Notifications permission is required for keep-alive")
        }
        pendingNotifSettingsRefresh?.invoke()
    }

    private inner class Client(private val tabId: String) : WebViewClient() {

        override fun shouldOverrideUrlLoading(v: WebView?, req: WebResourceRequest?): Boolean {
            val uri = req?.url ?: return false
            if (uri.scheme == RETRY_SCHEME) { loadFresh(tabId); return true }
            return false
        }

        override fun onPageStarted(v: WebView?, u: String?, f: Bitmap?) {
            val id = tabId
            if (u != null) {
                tabUrls[id] = u
                updateTabOrigin(id, u)
            }
            val isHttp = u != null && (u.startsWith("http://", ignoreCase = true) || u.startsWith("https://", ignoreCase = true))
            if (isHttp) injectNotificationPolyfill(v, id, u)
            // Only a real http(s) navigation clears an error card; data:/blob:/chrome-error:/about:blank do not.
            if (isHttp) clearErrorOverlay(id)
            val progress = v?.progress ?: 0
            progressBars[id]?.isVisible = id == currentTabId && errorShown[id] != true && progress < 100
            if (id == currentTabId && errorShown[id] != true) {
                toolbarProgressLine.visibility = View.VISIBLE
                toolbarProgressLine.animate().scaleX(0f).setDuration(0).start()
            }
        }

        override fun onPageFinished(v: WebView?, u: String?) {
            val id = tabId
            // Idempotent: the script guards itself with window.__freellmDlHooked.
            try { v?.evaluateJavascript(DownloadScripts.injected(), null) } catch (_: Throwable) {}
            injectNotificationPolyfill(v, id, u)
            if (u != null) {
                tabUrls[id] = u
                updateTabOrigin(id, u)
            }
            progressBars[id]?.isVisible = false
            if (id == currentTabId) {
                if (errorShown[id] == true) hideToolbarProgress()
                else {
                    toolbarProgressLine.animate().scaleX(1f).setDuration(200).withEndAction {
                        toolbarProgressLine.visibility = View.GONE
                    }.start()
                }
            }
            // Do not reset errorShown here: Chromium calls onPageFinished for its error page too.
        }

        override fun onReceivedError(v: WebView?, r: WebResourceRequest?, e: WebResourceError?) {
            if (r?.isForMainFrame != true) return
            val desc = e?.description?.toString()?.takeIf { it.isNotBlank() } ?: "Load error"
            val reason = if (UrlRules.isCleartextError(desc)) {
                "$desc — plain HTTP is only allowed for local/private hosts (see network_security_config)"
            } else desc
            showErrorPage(tabId, reason)
        }

        override fun onReceivedHttpError(v: WebView?, r: WebResourceRequest?, res: WebResourceResponse?) {
            if (r?.isForMainFrame != true) return
            val status = res?.statusCode ?: 0
            if (status >= 500) showErrorPage(tabId, "HTTP $status")
        }

        override fun onRenderProcessGone(view: WebView?, detail: RenderProcessGoneDetail?): Boolean {
            val id = tabId
            val dead = webViews.remove(id)
            try {
                dead?.let { webContainer.removeView(it); it.destroy() }
            } catch (_: Throwable) {}
            cleanupWebView(id)
            showErrorPage(id, "Renderer crashed")
            return true
        }

        override fun onReceivedSslError(view: WebView?, handler: SslErrorHandler?, error: SslError?) {
            val h = handler ?: return
            val host = error?.url?.let { Uri.parse(it).host }?.lowercase().orEmpty()
            if (host.isNotEmpty() && UrlRules.isLocalOrPrivateHost(host)) {
                if (isFinishing || isDestroyed) { h.cancel(); return }
                AlertDialog.Builder(this@MainActivity)
                    .setTitle("Self-signed certificate")
                    .setMessage("$host presented a certificate that isn't trusted. Continue anyway?")
                    .setPositiveButton("Continue") { _, _ -> h.proceed() }
                    .setNegativeButton("Cancel") { _, _ -> h.cancel() }
                    .setOnCancelListener { h.cancel() }
                    .show()
            } else {
                h.cancel()
            }
        }
    }

    private inner class Chromium(private val tabId: String) : WebChromeClient() {
        override fun onProgressChanged(v: WebView?, p: Int) {
            val id = tabId
            val shown = id == currentTabId && errorShown[id] != true && p < 100
            progressBars[id]?.isVisible = shown
            if (id == currentTabId) {
                if (errorShown[id] == true) {
                    hideToolbarProgress()
                    return
                }
                toolbarProgressLine.visibility = View.VISIBLE
                toolbarProgressLine.animate().scaleX(p / 100f).setDuration(50).start()
            }
        }

        override fun onShowFileChooser(wv: WebView?, cb: ValueCallback<Array<Uri>>?, p: FileChooserParams?): Boolean {
            if (cb == null || p == null) return false
            // Never leak a pending callback: Chromium freezes the page's input until it answers.
            try { fileCallback?.onReceiveValue(null) } catch (_: Throwable) {}
            fileCallback = cb
            return try {
                launchFilePicker(p)
            } catch (t: Throwable) {
                Log.w(TAG, "file chooser failed", t)
                finishFilePick(null)
                toast("File picker unavailable")
                false
            }
        }

        override fun onPermissionRequest(request: PermissionRequest?) {
            val req = request ?: return
            val audioOnly = req.resources.isNotEmpty() && req.resources.all { it == PermissionRequest.RESOURCE_AUDIO_CAPTURE }
            val url = tabUrls[tabId] ?: tabs.find { it.id == tabId }?.url ?: ""
            if (!audioOnly || !UrlRules.isTrustedLocalUrl(url, tabsToJsonString()) || isFinishing || isDestroyed) {
                try { req.deny() } catch (_: Throwable) {}
                return
            }
            val host = Uri.parse(url).host ?: url
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Allow microphone?")
                .setMessage("$host wants to use your microphone.")
                .setPositiveButton("Allow") { _, _ -> grantAudioCapture(req) }
                .setNegativeButton("Deny") { _, _ -> req.deny() }
                .setOnCancelListener { req.deny() }
                .show()
        }

        override fun onCreateWindow(view: WebView?, isDialog: Boolean, isUserGesture: Boolean, resultMsg: Message?): Boolean {
            if (resultMsg == null) return false
            val temp = WebView(this@MainActivity)
            temp.webViewClient = object : WebViewClient() {
                private var handled = false
                private fun capture(v: WebView, url: String?) {
                    if (handled) return
                    handled = true
                    try { v.stopLoading() } catch (_: Throwable) {}
                    try { v.destroy() } catch (_: Throwable) {}
                    if (url != null) openExternalOrNewTab(url)
                }
                override fun shouldOverrideUrlLoading(v: WebView?, request: WebResourceRequest?): Boolean {
                    if (v != null) capture(v, request?.url?.toString())
                    return true
                }
                override fun shouldOverrideUrlLoading(v: WebView?, url: String?): Boolean {
                    if (v != null) capture(v, url)
                    return true
                }
            }
            val transport = resultMsg.obj as? WebView.WebViewTransport ?: return false
            transport.webView = temp
            resultMsg.sendToTarget()
            return true
        }
    }

    private fun grantAudioCapture(req: PermissionRequest) {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            try { req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE)) } catch (_: Throwable) { try { req.deny() } catch (_: Throwable) {} }
            return
        }
        pendingAudioRequest?.let { try { it.deny() } catch (_: Throwable) {} }
        pendingAudioRequest = req
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), PERMISSION_RECORD_AUDIO)
    }

    /** `window.open` targets: trusted local hosts become tabs, everything else leaves the app. */
    private fun openExternalOrNewTab(rawUrl: String) {
        val url = rawUrl.trim()
        if (url.isEmpty()) return
        val isHttp = url.startsWith("http://", ignoreCase = true) || url.startsWith("https://", ignoreCase = true)
        if (isHttp && UrlRules.isTrustedLocalUrl(url, tabsToJsonString())) {
            runOnUiThread {
                if (isFinishing || isDestroyed) return@runOnUiThread
                addAndShowTabForUrl(url)
            }
            return
        }
        runOnUiThread {
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (_: ActivityNotFoundException) {
                toast("Can't open link")
            } catch (_: Throwable) {
                toast("Can't open link")
            }
        }
    }

    private fun addAndShowTabForUrl(url: String) {
        val normalized = normalizeUrl(url)
        if (normalized.isEmpty()) return
        val existing = tabs.firstOrNull { it.url == normalized }
        if (existing != null) { showTab(existing.id); return }
        val host = UrlRules.parseHostPort(normalized)?.first?.trim('[', ']') ?: "Link"
        val (error, newId) = addTabFromInput(host, normalized, "")
        if (error == null && newId != null) showTab(newId)
    }

    private fun clearErrorOverlay(tabId: String) {
        errorOverlays.remove(tabId)?.let { overlay ->
            try { webContainer.removeView(overlay) } catch (_: Throwable) {}
        }
        errorDetails.remove(tabId)
        errorShown[tabId] = false
        if (retryTabId == tabId) cancelRetry()
        if (tabId == currentTabId) applyTabVisibility(tabId)
    }

    private fun loadFresh(id: String) {
        val tab = tabs.find { it.id == id } ?: return
        cancelRetry()
        clearErrorOverlay(id)
        val existing = webViews[id]
        if (existing == null) {
            getOrCreateWebView(id)
        } else {
            tabUrls[id] = tab.url
            existing.loadUrl(tab.url)
        }
        applyTabVisibility(id)
        if (id == currentTabId) {
            toolbarProgressLine.visibility = View.VISIBLE
            toolbarProgressLine.animate().scaleX(0f).setDuration(0).start()
        }
    }

    private fun showErrorPage(tabId: String, reason: String?) {
        val tab = tabs.find { it.id == tabId } ?: return
        errorOverlays.remove(tabId)?.let { old ->
            try { webContainer.removeView(old) } catch (_: Throwable) {}
        }
        errorShown[tabId] = true
        errorDetails[tabId] = reason ?: ""
        webViews[tabId]?.isVisible = false
        progressBars[tabId]?.isVisible = false
        if (tabId == currentTabId) hideToolbarProgress()

        // Inflate glass error overlay
        val overlay = layoutInflater.inflate(R.layout.error_page_glass, webContainer, false)
        val errorTitle = overlay.findViewById<TextView>(R.id.errorTitle)
        val errorUrl = overlay.findViewById<TextView>(R.id.errorUrl)
        val errorReason = overlay.findViewById<TextView>(R.id.errorReason)
        val btnRetry = overlay.findViewById<Button>(R.id.btn_retry)
        val btnEditUrl = overlay.findViewById<Button>(R.id.btn_edit_url)
        val btnScanPorts = overlay.findViewById<Button>(R.id.btn_scan_ports)

        errorTitle.text = "Can't reach ${tab.name}"
        errorUrl.text = tab.url
        if (reason.isNullOrBlank()) {
            errorReason.visibility = View.GONE
        } else {
            errorReason.visibility = View.VISIBLE
            errorReason.text = reason
        }

        applyPressAnim(btnRetry)
        btnRetry.setOnClickListener {
            cancelRetry()
            clearErrorOverlay(tabId)
            loadFresh(tabId)
        }

        applyPressAnim(btnEditUrl)
        btnEditUrl.setOnClickListener { showEditTabDialog(tabId) }

        applyPressAnim(btnScanPorts)
        btnScanPorts.setOnClickListener { showPortScannerDialog(tabId) }

        overlay.isVisible = (tabId == currentTabId)
        webContainer.addView(overlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.MATCH_PARENT
        ).apply { gravity = Gravity.CENTER })
        errorOverlays[tabId] = overlay

        if (tabId == currentTabId && isResumed) startRetryLoop(tabId, 0)
    }

    private fun startRetryLoop(tabId: String, attempt: Int) {
        if (!isResumed || isFinishing || isDestroyed) return
        if (errorShown[tabId] != true) return
        cancelRetry()
        retryTabId = tabId
        val delay = RETRY_DELAYS_MS[minOf(attempt, RETRY_DELAYS_MS.size - 1)]
        retryFuture = try {
            retryScheduler.schedule({ probeErrorTab(tabId, attempt) }, delay, TimeUnit.MILLISECONDS)
        } catch (_: Throwable) {
            null
        }
    }

    private fun probeErrorTab(tabId: String, attempt: Int) {
        val url = tabs.find { it.id == tabId }?.url ?: return
        val reachable = CoreBridge.isUrlReachable(url, RETRY_PROBE_TIMEOUT_MS)
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            if (retryTabId != tabId || errorShown[tabId] != true || tabId != currentTabId || !isResumed) return@runOnUiThread
            if (reachable) {
                cancelRetry()
                clearErrorOverlay(tabId)
                loadFresh(tabId)
            } else {
                startRetryLoop(tabId, attempt + 1)
            }
        }
    }

    private fun cancelRetry() {
        try { retryFuture?.cancel(false) } catch (_: Throwable) {}
        retryFuture = null
        retryTabId = null
    }

    private fun setUpDownloads(wv: WebView, tabId: String) {
        wv.setDownloadListener { url, ua, disp, mime, _ ->
            when {
                url.startsWith("blob:") -> {
                    // Same 256 KB slice streamer as the click hook; never reads the blob whole.
                    val suggested = CoreBridge.parseContentDispositionFilename(disp)
                        ?: android.webkit.URLUtil.guessFileName(url, disp, mime)
                    wv.evaluateJavascript(
                        DownloadScripts.blobFallbackScript(url, suggested), null
                    )
                }
                url.startsWith("data:") -> downloadEngine.saveDataUrl(tabId, url)
                url.startsWith("http://", true) || url.startsWith("https://", true) ->
                    downloadEngine.downloadWithHttp(
                        tabId = tabId,
                        url = url,
                        userAgent = ua,
                        referer = tabUrls[tabId],
                        mime = mime,
                        disposition = disp
                    )
                else -> downloadEngine.downloadWithManager(tabId, url, ua, disp, mime)
            }
        }
    }

    /** Shared host gate for every download path; fails closed. */
    private fun isDownloadAllowed(tabId: String): Boolean {
        val originUrl = tabUrls[tabId] ?: tabs.find { it.id == tabId }?.url ?: ""
        return CoreBridge.isAllowedDownloadHost(originUrl, tabsToJsonString())
    }

    private fun postToUi(action: () -> Unit) {
        runOnUiThread {
            if (isFinishing || isDestroyed) return@runOnUiThread
            action()
        }
    }

    /** JS bridge. Holds only the tab id; never touches a WebView. */
    private inner class Saver(private val tabId: String) {
        @JavascriptInterface
        fun beginStreamDownload(suggestedName: String?, mime: String?, totalBytes: Long): String =
            downloadEngine.beginStreamDownload(tabId, suggestedName, mime, totalBytes)

        @JavascriptInterface
        fun writeStreamChunk(sessionId: String?, base64Chunk: String?): Boolean =
            downloadEngine.writeStreamChunk(sessionId ?: "", base64Chunk ?: "")

        @JavascriptInterface
        fun finishStreamDownload(sessionId: String?): Boolean =
            downloadEngine.finishStreamDownload(sessionId ?: "")

        @JavascriptInterface
        fun abortStreamDownload(sessionId: String?, reason: String?) =
            downloadEngine.abortStreamDownload(sessionId ?: "", reason)

        /** Backwards-compatible small-blob path; now goes through the stream engine. */
        @JavascriptInterface
        fun saveBase64File(b64: String?, mime: String?) {
            saveBase64File(b64, mime, "download_${System.currentTimeMillis()}")
        }

        @JavascriptInterface
        fun saveBase64File(b64: String?, mime: String?, suggestedName: String?) {
            if (!isDownloadAllowed(tabId)) {
                postToUi { toast("Download blocked") }
                return
            }
            val sessionJson = downloadEngine.beginStreamDownload(tabId, suggestedName, mime, 0)
            val session = try { JSONObject(sessionJson) } catch (_: Throwable) { null }
            if (session == null || !session.optBoolean("ok")) {
                postToUi { toast("Download failed: " + (session?.optNonNullString("error") ?: "could not start")) }
                return
            }
            val id = session.optNonNullString("sessionId") ?: return
            ioExecutor.execute {
                try {
                    val ok = downloadEngine.writeStreamChunk(id, b64 ?: "")
                    if (ok) downloadEngine.finishStreamDownload(id)
                    else downloadEngine.abortStreamDownload(id, "Chunk write failed")
                } catch (t: Throwable) {
                    downloadEngine.abortStreamDownload(id, t.message ?: "unknown error")
                }
            }
        }

        @JavascriptInterface
        fun registerNextFilename(url: String?, name: String?) =
            downloadEngine.registerNextFilename(url ?: "", name)

        @JavascriptInterface
        fun markBlobHandled(url: String?) = downloadEngine.markBlobHandled(url ?: "")

        @JavascriptInterface
        fun onDownloadError(reason: String?) = downloadEngine.onDownloadError(reason)
    }

    private fun showDownloads() {
        if (isFinishing || isDestroyed) return
        DownloadsDialog(this, downloadEngine).show()
    }

    private fun withLegacyStoragePermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q || ContextCompat.checkSelfPermission(this, Manifest.permission.WRITE_EXTERNAL_STORAGE) == PackageManager.PERMISSION_GRANTED) { action(); return }
        pendingAfterPermission = action
        requestPermissions(arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE), PERMISSION_WRITE_STORAGE)
    }

    override fun onRequestPermissionsResult(rc: Int, p: Array<out String>, gr: IntArray) {
        super.onRequestPermissionsResult(rc, p, gr)
        if (rc == PERMISSION_WRITE_STORAGE && gr.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            pendingAfterPermission?.invoke()
            pendingAfterPermission = null
        } else if (rc == PERMISSION_WRITE_STORAGE) {
            pendingAfterPermission = null
        }
        if (rc == PERMISSION_RECORD_AUDIO) {
            val req = pendingAudioRequest
            pendingAudioRequest = null
            if (req != null) {
                try {
                    if (gr.firstOrNull() == PackageManager.PERMISSION_GRANTED) req.grant(arrayOf(PermissionRequest.RESOURCE_AUDIO_CAPTURE))
                    else req.deny()
                } catch (_: Throwable) {}
            }
        }
        if (rc == PERMISSION_WEB_NOTIFY_OS) {
            val granted = gr.firstOrNull() == PackageManager.PERMISSION_GRANTED
            handlePendingKeepAliveResult(granted)
            onWebNotificationOsPermissionResult(granted)
        }
    }

    /**
     * Build and launch the picker for this request.
     *
     * The filter is intentionally conservative: a MIME list is only passed when
     * every entry is a broad media family; anything else (documents, archives,
     * text, code, unknown extensions) opens the unfiltered picker so no file is
     * ever grayed out.
     */
    private fun launchFilePicker(p: WebChromeClient.FileChooserParams): Boolean {
        val wantsMultiple = p.mode == WebChromeClient.FileChooserParams.MODE_OPEN_MULTIPLE
        if (p.mode == WebChromeClient.FileChooserParams.MODE_SAVE) {
            toast("Saving from the page is not supported")
            finishFilePick(null)
            return false
        }
        val rawTypes = p.acceptTypes ?: emptyArray()
        val resolved = CoreBridge.resolveAcceptTypes(rawTypes)
        val safeMedia = CoreBridge.isSafePickerFilter(resolved)
        // Fallback chain: intent first, then ACTION_GET_CONTENT, then anything.
        val candidates = mutableListOf<Intent>()
        candidates.add(buildPickerIntent(p, resolved, safeMedia, wantsMultiple, documents = true))
        if (safeMedia) candidates.add(buildPickerIntent(p, listOf("*/*"), false, wantsMultiple, documents = true))
        candidates.add(buildPickerIntent(p, listOf("*/*"), false, wantsMultiple, documents = false))
        candidates.add(buildPickerIntent(p, listOf("*/*"), false, wantsMultiple, documents = true))
        for (intent in candidates) {
            try {
                pickFileLauncher.launch(intent)
                return true
            } catch (_: ActivityNotFoundException) {
                continue
            } catch (t: Throwable) {
                Log.w(TAG, "picker launch failed", t)
                continue
            }
        }
        finishFilePick(null)
        toast("No file picker available")
        return false
    }

    private fun buildPickerIntent(
        p: WebChromeClient.FileChooserParams,
        mimeTypes: List<String>,
        safeMedia: Boolean,
        multiple: Boolean,
        documents: Boolean
    ): Intent {
        val action = if (documents) Intent.ACTION_OPEN_DOCUMENT else Intent.ACTION_GET_CONTENT
        val mediaOnly = safeMedia && mimeTypes.all { it == "image/*" || it == "video/*" || it == "audio/*" }
        val base = if (mediaOnly) mimeTypes.first() else "*/*"
        return Intent(action).apply {
            type = base
            addCategory(Intent.CATEGORY_OPENABLE)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            if (mediaOnly && mimeTypes.size > 1) putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toTypedArray())
            if (multiple) putExtra(Intent.EXTRA_ALLOW_MULTIPLE, true)
            // Capture (camera/mic) is offered by the page; without a handler the
            // chooser still opens for files instead of crashing.
            if (p.isCaptureEnabled) putExtra("android.provider.extra.INITIAL_URI", Uri.EMPTY)
        }
    }

    private fun onPickerResult(resultCode: Int, data: Intent?) {
        if (resultCode != Activity.RESULT_OK || data == null) {
            finishFilePick(null)
            return
        }
        val uris = mutableListOf<Uri>()
        val clip = data.clipData
        if (clip != null && clip.itemCount > 0) {
            for (i in 0 until clip.itemCount) {
                clip.getItemAt(i)?.uri?.let { uris.add(it) }
            }
        } else {
            data.data?.let { uris.add(it) }
        }
        val readable = uris.filter { uri ->
            try {
                contentResolver.openInputStream(uri)?.use { true } ?: false
            } catch (_: Throwable) {
                false
            }
        }
        // Only hand real, readable URIs to the page; a dead URI breaks the input.
        finishFilePick(if (readable.isEmpty()) null else readable.toTypedArray())
    }

    /** Answer the pending file input exactly once. */
    private fun finishFilePick(uris: Array<Uri>?) {
        val cb = fileCallback ?: return
        fileCallback = null
        try { cb.onReceiveValue(uris) } catch (t: Throwable) { Log.w(TAG, "file callback failed", t) }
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

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putString(KEY_CURRENT_TAB_ID, currentTabId)
    }

    override fun onDestroy() {
        isResumed = false
        finishFilePick(null)
        cancelRetry()
        // Resolve any pending JS permission promises so pages do not hang forever.
        try {
            activePermissionPrompt = null
            pendingNotifyRequests.values.flatten().forEach { (tabId, rid) ->
                resolveJsPermission(tabId, rid, NotificationPermissionStore.STATE_DEFAULT)
            }
            pendingNotifyRequests.clear()
            WebNotificationHelper.eventSink = null
        } catch (_: Throwable) {}
        pendingAudioRequest?.let { try { it.deny() } catch (_: Throwable) {} }
        pendingAudioRequest = null
        pendingAfterPermission = null
        try { downloadEngine.shutdown() } catch (_: Throwable) {}
        webViews.values.forEach { try { it.destroy() } catch (_: Throwable) {} }
        webViews.clear()
        errorOverlays.clear()
        try { ioExecutor.shutdownNow() } catch (_: Throwable) {}
        try { healthExecutor.shutdownNow() } catch (_: Throwable) {}
        try { retryScheduler.shutdownNow() } catch (_: Throwable) {}
        super.onDestroy()
    }

    private fun toast(m: String) = Toast.makeText(this, m, Toast.LENGTH_SHORT).show()
}
