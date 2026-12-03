package com.freellmapi.multitab

import android.Manifest
import android.app.DownloadManager
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Insets
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Base64
import android.util.Log
import android.view.Menu
import android.view.MenuItem
import android.view.View
import android.view.Window
import android.view.WindowInsets
import android.view.WindowManager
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
import android.widget.ProgressBar
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.RequiresApi
import androidx.appcompat.app.ActionBarDrawerToggle
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.widget.Toolbar
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.isVisible
import androidx.drawerlayout.widget.DrawerLayout
import com.google.android.material.navigation.NavigationView
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream

/**
 * FreeLLM Multi — Tasks 1–6.
 *
 *  - Two persistent WebViews created at startup (Chat + CloudCLI); showTab(i)
 *    only toggles VISIBLE/GONE, so each keeps its page state and never reloads.
 *  - DrawerLayout + NavigationView (Task 6): toolbar hamburger + edge swipe open
 *    the sidebar; selecting an item calls showTab() and closes the drawer.
 *  - Root padding carries the systemBar/displayCutout (Task 3) and IME (Task 4)
 *    insets, so content never renders under the bars or keyboard.
 *
 * WindowCompat.setDecorFitsSystemWindows(window, true) is reproduced with
 * framework calls (kept framework-level to match the Task 3 contract):
 *   API 30+  -> window.setDecorFitsSystemWindows(true)
 *   API < 30 -> clear SYSTEM_UI_FLAG_LAYOUT_{STABLE,FULLSCREEN,HIDE_NAVIGATION}
 */
class MainActivity : AppCompatActivity() {

    private companion object {
        const val TAB_CHAT = 0
        const val TAB_CLOUDCLI = 1

        const val URL_CHAT = "http://localhost:5173/models/chat"
        const val URL_CLOUDCLI = "http://localhost:4001"

        const val IME_SCROLL_DELAY_MS = 250L
        val BAR_COLOR = Color.parseColor("#080808")

        /** Internal scheme used by the error page's Retry link. */
        const val RETRY_SCHEME = "freellm-retry"

        const val TAG = "FreeLLMMulti"
        const val PERMISSION_WRITE_STORAGE = 2001

        /** Name of the JS bridge the page calls to hand over blob bytes. */
        const val JS_BRIDGE = "AndroidSaver"
    }

    private lateinit var root: View
    private lateinit var drawerLayout: DrawerLayout
    private lateinit var navigationView: NavigationView
    private lateinit var toolbar: Toolbar
    private lateinit var drawerToggle: ActionBarDrawerToggle
    private lateinit var webViews: Array<WebView>
    private lateinit var progressChat: ProgressBar
    private lateinit var progressCloudcli: ProgressBar
    private var currentTab = TAB_CHAT

    /** True while a tab is showing its error page (so Reload re-requests the URL). */
    private val errorShown = booleanArrayOf(false, false)

    /** Pending <input type=file> callback; null when no chooser is open. */
    private var fileCallback: ValueCallback<Array<Uri>>? = null

    /** Receives ACTION_DOWNLOAD_COMPLETE for DownloadManager downloads. */
    private var downloadReceiver: BroadcastReceiver? = null

    /** Work to run once WRITE_EXTERNAL_STORAGE is granted (API <= 28 only). */
    private var pendingAfterPermission: (() -> Unit)? = null

    /**
     * SAF pickers registered via ActivityResultContracts. OpenDocument grants a
     * read URI permission per chosen file, so no runtime permission is needed.
     */
    private val singleFileLauncher =
        registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            onFilesPicked(listOfNotNull(uri))
        }

    private val multipleFilesLauncher =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
            onFilesPicked(uris)
        }

    /** Tracks the IME visibility so the scroll fix runs only when it opens. */
    private var imeVisible = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        configureSystemBars()

        root = findViewById(R.id.root)
        drawerLayout = findViewById(R.id.drawerLayout)
        navigationView = findViewById(R.id.navigationView)
        toolbar = findViewById(R.id.toolbar)
        webViews = arrayOf(
            findViewById(R.id.webViewChat),
            findViewById(R.id.webViewCloudcli)
        )
        progressChat = findViewById(R.id.progressChat)
        progressCloudcli = findViewById(R.id.progressCloudcli)
        savedInstanceState?.getBooleanArray(KEY_ERROR_SHOWN)?.let {
            it.copyInto(errorShown, 0, 0, minOf(it.size, errorShown.size))
        }

        setUpDrawer()
        setUpBackHandling()
        applyInsetsFallback()

        // Both WebViews are created and configured up front, each loading once.
        webViews.forEach { configureWebView(it) }

        // restoreState returns null when there is nothing to restore, so fall back
        // to a fresh load instead of leaving a blank WebView.
        val chatRestored = savedInstanceState?.getBundle(KEY_CHAT_STATE)
            ?.let { webViews[TAB_CHAT].restoreState(it) } != null
        val cloudcliRestored = savedInstanceState?.getBundle(KEY_CLOUDCLI_STATE)
            ?.let { webViews[TAB_CLOUDCLI].restoreState(it) } != null

        if (!chatRestored) webViews[TAB_CHAT].loadUrl(URL_CHAT)
        if (!cloudcliRestored) webViews[TAB_CLOUDCLI].loadUrl(URL_CLOUDCLI)

        showTab(savedInstanceState?.getInt(KEY_CURRENT_TAB, TAB_CHAT) ?: TAB_CHAT)
    }

    // ----------------------------------------------------------------- drawer

    private fun setUpDrawer() {
        setSupportActionBar(toolbar)
        supportActionBar?.setDisplayShowTitleEnabled(true)
        drawerToggle = ActionBarDrawerToggle(
            this,
            drawerLayout,
            toolbar,
            R.string.menu_desc,
            R.string.menu_desc
        )
        // Adds the hamburger animation and enables the open/close edge swipe.
        drawerLayout.addDrawerListener(drawerToggle)
        drawerToggle.syncState()

        navigationView.setNavigationItemSelectedListener { item ->
            when (item.itemId) {
                R.id.nav_chat -> showTab(TAB_CHAT)
                R.id.nav_cloudcli -> showTab(TAB_CLOUDCLI)
                else -> return@setNavigationItemSelectedListener false
            }
            drawerLayout.closeDrawers()
            true
        }
    }

    override fun onPostCreate(savedInstanceState: Bundle?) {
        super.onPostCreate(savedInstanceState)
        drawerToggle.syncState()
    }

    /**
     * Back order (Task 7):
     *   1. Active WebView has history  -> go back in that WebView
     *   2. Drawer is open             -> close the drawer
     *   3. Otherwise                  -> exit the app
     *
     * Implemented with OnBackPressedDispatcher so it works on every API level and
     * never relies on the deprecated Activity.onBackPressed() override.
     */
    private fun setUpBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                when {
                    activeWebView.canGoBack() -> activeWebView.goBack()
                    drawerLayout.isDrawerOpen(navigationView) -> drawerLayout.closeDrawers()
                    else -> {
                        // Disable this callback so the default handler (finish) runs.
                        isEnabled = false
                        onBackPressedDispatcher.onBackPressed()
                    }
                }
            }
        })
    }

    // ------------------------------------------------------------------- tabs

    /**
     * Switch tabs by toggling VISIBLE/GONE only — no reload, no loadUrl.
     * Each WebView keeps its scroll position, history, form state and session.
     * Also keeps the drawer's checked item and the toolbar title in sync.
     */
    fun showTab(index: Int) {
        if (index != TAB_CHAT && index != TAB_CLOUDCLI) return
        currentTab = index
        webViews.forEachIndexed { i, webView ->
            webView.isVisible = (i == index)
        }
        navigationView.setCheckedItem(
            if (index == TAB_CHAT) R.id.nav_chat else R.id.nav_cloudcli
        )
        supportActionBar?.setTitle(
            if (index == TAB_CHAT) R.string.title_chat else R.string.title_cloudcli
        )
    }

    private val activeWebView: WebView
        get() = webViews[currentTab]

    // ------------------------------------------------------------ system bars

    /**
     * System bar setup. Must run after setContentView() so the DecorView exists
     * (requesting the insets controller earlier throws NPE in PhoneWindow).
     * Wrapped in try/catch so bar styling can never crash the app.
     */
    private fun configureSystemBars() {
        try {
            val window: Window = window

            // Safe (and correct) to call any time; also handles API < 30.
            WindowCompat.setDecorFitsSystemWindows(window, true)

            @Suppress("DEPRECATION")
            window.addFlags(WindowManager.LayoutParams.FLAG_DRAWS_SYSTEM_BAR_BACKGROUNDS)

            // Solid bars matching the app background.
            @Suppress("DEPRECATION")
            window.statusBarColor = BAR_COLOR
            @Suppress("DEPRECATION")
            window.navigationBarColor = BAR_COLOR

            // Light icons for the dark bars (contrast). The controller is obtained
            // from the now-existing content view, never from window.insetsController.
            val controller = WindowCompat.getInsetsController(
                window,
                findViewById<View>(android.R.id.content)
            )
            controller.isAppearanceLightStatusBars = false
            controller.isAppearanceLightNavigationBars = false
        } catch (t: Throwable) {
            Log.w(TAG, "System bar configuration failed", t)
        }
    }

    /**
     * Pad the root by the system-bar + cutout insets so no content can render
     * behind the status bar or navigation bar (matters on Android 15+, where
     * edge-to-edge enforcement ignores the solid bar colors).
     *
     * The IME bottom inset is folded in as well, so the WebViews sit fully above
     * the keyboard. Below API 30 the IME height is reported through
     * systemWindowInsetBottom under adjustResize.
     */
    private fun applyInsetsFallback() {
        root.setOnApplyWindowInsetsListener { _, insets ->
            if (insets == null) {
                return@setOnApplyWindowInsetsListener insets
            }

            var left = 0
            var top = 0
            var right = 0
            var bottom = 0
            var imeBottom = 0

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val bars: Insets = insets.getInsets(
                    WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout()
                )
                val ime: Insets = insets.getInsets(WindowInsets.Type.ime())
                left = bars.left
                top = bars.top
                right = bars.right
                bottom = maxOf(bars.bottom, ime.bottom)
                imeBottom = ime.bottom
            } else {
                @Suppress("DEPRECATION")
                left = insets.systemWindowInsetLeft
                @Suppress("DEPRECATION")
                top = insets.systemWindowInsetTop
                @Suppress("DEPRECATION")
                right = insets.systemWindowInsetRight
                @Suppress("DEPRECATION")
                bottom = insets.systemWindowInsetBottom
            }

            root.setPadding(left, top, right, bottom)
            onImeChanged(imeBottom > 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                WindowInsets.CONSUMED
            } else {
                insets
            }
        }
        root.requestApplyInsets()
    }

    /**
     * Edge-triggered: when the keyboard transitions to visible, wait briefly for
     * the layout to settle and then center the focused input in the viewport so
     * typed text stays visible above the keyboard.
     */
    private fun onImeChanged(visible: Boolean) {
        if (visible == imeVisible) return
        imeVisible = visible
        if (!visible) return

        root.postDelayed({
            if (!imeVisible) return@postDelayed
            activeWebView.evaluateJavascript(
                "document.activeElement && " +
                    "document.activeElement.scrollIntoView({block:'center'});",
                null
            )
        }, IME_SCROLL_DELAY_MS)
    }

    // ---------------------------------------------------------------- webview

    /** Apply the same settings to every WebView. */
    private fun configureWebView(webView: WebView) {
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        val settings: WebSettings = webView.settings
        settings.javaScriptEnabled = true
        settings.domStorageEnabled = true
        settings.databaseEnabled = true
        settings.useWideViewPort = true
        settings.loadWithOverviewMode = true
        settings.cacheMode = WebSettings.LOAD_DEFAULT
        // Localhost dev servers serve plain HTTP for every subresource.
        settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE

        webView.webViewClient = Client(webView)
        webView.webChromeClient = Chromium(webView)
        setUpDownloads(webView)
        webView.addJavascriptInterface(Saver(webView), JS_BRIDGE)
    }

    private fun tabIndexFor(webView: WebView): Int =
        if (webViews[0] === webView) TAB_CHAT else TAB_CLOUDCLI

    private fun baseUrlFor(index: Int): String =
        if (index == TAB_CHAT) URL_CHAT else URL_CLOUDCLI

    private fun progressFor(index: Int): ProgressBar =
        if (index == TAB_CHAT) progressChat else progressCloudcli

    private fun isErrorPage(index: Int): Boolean = errorShown[index]

    /**
     * WebViewClient for one tab: keeps navigation in-WebView, drives the tab's
     * progress bar, and shows the error page on a failed main-frame load.
     */
    private inner class Client(private val webView: WebView) : WebViewClient() {

        private val tab = tabIndexFor(webView)
        private val progress = progressFor(tab)

        override fun shouldOverrideUrlLoading(
            view: WebView?,
            request: WebResourceRequest?
        ): Boolean {
            val uri = request?.url ?: return false
            // Retry links on the error page point at this internal scheme.
            if (uri.scheme == RETRY_SCHEME) {
                loadFresh(tab)
                return true
            }
            // Everything else (including external hosts) stays in the WebView:
            // navigation is never handed off to another app.
            return false
        }

        override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
            progress.isVisible = true
        }

        override fun onPageFinished(view: WebView?, url: String?) {
            progress.isVisible = false
        }

        override fun onReceivedError(
            view: WebView?,
            request: WebResourceRequest?,
            error: WebResourceError?
        ) {
            if (request?.isForMainFrame == true) {
                progress.isVisible = false
                showErrorPage(tab)
            }
        }

        @Suppress("DEPRECATION", "OVERRIDE_DEPRECATION")
        override fun onReceivedError(
            view: WebView?,
            errorCode: Int,
            description: String?,
            failingUrl: String?
        ) {
            if (failingUrl != null && failingUrl == baseUrlFor(tab)) {
                progress.isVisible = false
                showErrorPage(tab)
            }
        }

        override fun onReceivedHttpError(
            view: WebView?,
            request: WebResourceRequest?,
            errorResponse: WebResourceResponse?
        ) {
            // Main-frame 5xx from the dev server is as unreachable as a socket fail.
            val status = errorResponse?.statusCode ?: return
            if (request?.isForMainFrame == true && status >= 500) {
                showErrorPage(tab)
            }
        }
    }

    private inner class Chromium(private val webView: WebView) : WebChromeClient() {
        private val progress = progressFor(tabIndexFor(webView))

        override fun onProgressChanged(view: WebView?, newProgress: Int) {
            progress.isVisible = newProgress < 100
        }

        /**
         * Task 9: <input type="file"> in either tab.
         *
         * Uses the Storage Access Framework (OpenDocument / OpenMultipleDocuments).
         * SAF grants read access to the chosen file as part of the result, so no
         * runtime permission is required — "request permissions only where needed"
         * means none here (no READ_EXTERNAL_STORAGE on any API level).
         */
        override fun onShowFileChooser(
            webView: WebView?,
            filePathCallback: ValueCallback<Array<Uri>>?,
            fileChooserParams: FileChooserParams?
        ): Boolean {
            if (filePathCallback == null || fileChooserParams == null) return false

            // Only one chooser at a time: cancel any pending one first.
            fileCallback?.onReceiveValue(null)
            fileCallback = filePathCallback

            val mimeTypes = normalizeMimeTypes(fileChooserParams.acceptTypes)
            val multiple = fileChooserParams.mode == FileChooserParams.MODE_OPEN_MULTIPLE
            return try {
                if (multiple) {
                    multipleFilesLauncher.launch(mimeTypes)
                } else {
                    singleFileLauncher.launch(mimeTypes)
                }
                true
            } catch (e: ActivityNotFoundException) {
                fileCallback = null
                false
            }
        }
    }

    /**
     * Map the HTML accept attribute to SAF MIME types. An empty or wildcard
     * accept list becomes the any-type MIME so any file can be picked.
     */
    private fun normalizeMimeTypes(acceptTypes: Array<String>?): Array<String> {
        if (acceptTypes == null || acceptTypes.isEmpty()) return arrayOf("*/*")
        val mapped = acceptTypes.flatMap { raw ->
            val value = raw.trim().lowercase()
            when {
                value.isEmpty() || value == "*" || value == "*/*" -> listOf("*/*")
                // Extensions like ".png" are not MIME types; let SAF accept any.
                value.startsWith(".") -> listOf("*/*")
                else -> listOf(value)
            }
        }.distinct()
        return if (mapped.isEmpty()) arrayOf("*/*") else mapped.toTypedArray()
    }

    /** Deliver the picked documents back to the WebView's file input. */
    private fun onFilesPicked(uris: List<Uri>) {
        val callback = fileCallback ?: return
        fileCallback = null
        val values = if (uris.isEmpty()) null else uris.toTypedArray()
        callback.onReceiveValue(values)
    }

    // -------------------------------------------------------------- downloads

    /**
     * Task 10: downloads from either tab.
     *
     *  - http/https (and any non-blob URL) -> DownloadManager into Downloads
     *  - blob:  -> page-side fetch -> base64 -> save (MediaStore / legacy file);
     *              DownloadManager cannot fetch blob: URLs.
     *  - data:  -> decode the inline payload directly.
     *
     * Completion shows a toast.
     */
    private fun setUpDownloads(webView: WebView) {
        webView.setDownloadListener(DownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            when {
                url.startsWith("blob:", ignoreCase = true) -> saveBlob(webView, url)
                url.startsWith("data:", ignoreCase = true) -> saveDataUrl(url)
                else -> downloadWithManager(webView, url, userAgent, contentDisposition, mimeType)
            }
        })
    }

    private fun downloadWithManager(
        webView: WebView,
        url: String,
        userAgent: String?,
        contentDisposition: String?,
        mimeType: String?
    ) {
        val guessedName = URLUtil.guessFileName(url, contentDisposition, mimeType)
        // Below API 29 DownloadManager needs WRITE_EXTERNAL_STORAGE to write into
        // the public Downloads directory; request it only on those versions.
        withLegacyStoragePermission {
            val request = DownloadManager.Request(Uri.parse(url)).apply {
                if (userAgent != null) addRequestHeader("User-Agent", userAgent)
                // Carry the session so authenticated dev-server downloads succeed.
                CookieManager.getInstance().getCookie(url)?.let { addRequestHeader("Cookie", it) }
                if (mimeType != null) setMimeType(mimeType)
                setTitle(guessedName)
                setDescription("Downloading from ${webView.title ?: "FreeLLM"}")
                setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                setAllowedOverMetered(true)
                setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, guessedName)
            }

            val manager = getSystemService(DOWNLOAD_SERVICE) as? DownloadManager
            if (manager == null) {
                toast("Unable to start download")
                return@withLegacyStoragePermission
            }
            try {
                val id = manager.enqueue(request)
                registerDownloadReceiver(manager, id, guessedName)
            } catch (e: Exception) {
                Log.w(TAG, "enqueue failed", e)
                toast("Download failed")
            }
        }
    }

    /**
     * Runs [action] immediately on API 29+ (no permission needed), and on API
     * 26-28 only once WRITE_EXTERNAL_STORAGE is granted — requesting it on the
     * spot if it is not. This keeps the permission scoped to the versions that
     * actually require it.
     */
    private fun withLegacyStoragePermission(action: () -> Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q || hasWritePermission()) {
            action()
            return
        }
        pendingAfterPermission = action
        @Suppress("DEPRECATION")
        requestPermissions(
            arrayOf(Manifest.permission.WRITE_EXTERNAL_STORAGE),
            PERMISSION_WRITE_STORAGE
        )
    }

    private fun hasWritePermission(): Boolean =
        ContextCompat.checkSelfPermission(
            this, Manifest.permission.WRITE_EXTERNAL_STORAGE
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Listen for completion of the specific download we just enqueued, then toast.
     * Registered with RECEIVER_NOT_EXPORTED on API 33+ (system broadcasts still
     * arrive; the flag only stops other apps from sending them to us).
     */
    private fun registerDownloadReceiver(manager: DownloadManager, id: Long, name: String) {
        unregisterDownloadReceiver()
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                val completedId = intent?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: -1L
                if (completedId != id) return
                unregisterDownloadReceiver()
                toast("Saved to Downloads: $name")
            }
        }
        downloadReceiver = receiver
        val filter = IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            registerReceiver(receiver, filter, Context.RECEIVER_NOT_EXPORTED)
        } else {
            @Suppress("UnspecifiedRegisterReceiverFlag")
            registerReceiver(receiver, filter)
        }
    }

    private fun unregisterDownloadReceiver() {
        downloadReceiver?.let {
            try {
                unregisterReceiver(it)
            } catch (e: IllegalArgumentException) {
                // Already unregistered.
            }
        }
        downloadReceiver = null
    }

    // ------------------------------------------------------- blob: / data: URLs

    /**
     * blob: URLs only exist inside the page, so fetch() them there, convert to
     * base64 and hand the bytes to the Kotlin bridge for saving.
     */
    private fun saveBlob(webView: WebView, blobUrl: String) {
        val js = """
            (function() {
              try {
                fetch(${JSONObject.quote(blobUrl)})
                  .then(function(r) { return r.blob(); })
                  .then(function(b) {
                    var reader = new FileReader();
                    reader.onloadend = function() {
                      var res = reader.result;
                      if (typeof res !== 'string') { return; }
                      var comma = res.indexOf(',');
                      var meta = res.substring(5, comma);
                      var b64 = res.substring(comma + 1);
                      var mime = meta.split(';')[0] || 'application/octet-stream';
                      AndroidSaver.saveBase64File(b64, mime);
                    };
                    reader.onerror = function() {
                      AndroidSaver.saveFailed('read error');
                    };
                    reader.readAsDataURL(b);
                  })
                  .catch(function(e) {
                    AndroidSaver.saveFailed(String(e));
                  });
              } catch (e) {
                AndroidSaver.saveFailed(String(e));
              }
            })();
        """.trimIndent()
        webView.evaluateJavascript(js, null)
    }

    /** data: URLs already carry the payload inline. */
    private fun saveDataUrl(dataUrl: String) {
        try {
            val comma = dataUrl.indexOf(',')
            if (comma < 0) {
                toast("Download failed")
                return
            }
            val meta = dataUrl.substring(5, comma)
            val payload = dataUrl.substring(comma + 1)
            val mime = meta.split(';')[0].ifBlank { "application/octet-stream" }
            val bytes =
                if (meta.contains("base64", ignoreCase = true)) {
                    Base64.decode(payload, Base64.DEFAULT)
                } else {
                    Uri.decode(payload).toByteArray(Charsets.UTF_8)
                }
            writeAndToast(bytes, "download", mime)
        } catch (e: Exception) {
            Log.w(TAG, "data: download failed", e)
            toast("Download failed")
        }
    }

    /**
     * JS-facing bridge. The page must still be a localhost dev server — anything
     * else is refused, so a hijacked/remote page cannot write files.
     */
    private inner class Saver(private val webView: WebView) {
        @JavascriptInterface
        fun saveBase64File(base64: String?, mime: String?) {
            // Trust the page that owns *this* bridge, not whichever tab is visible.
            if (!isTrustedPage(webView)) {
                runOnUiThread { toast("Download blocked") }
                return
            }
            try {
                val bytes = Base64.decode(base64 ?: "", Base64.DEFAULT)
                val type = mime?.takeIf { it.isNotBlank() } ?: "application/octet-stream"
                val name = guessBlobName(type)
                runOnUiThread { writeAndToast(bytes, name, type) }
            } catch (e: Exception) {
                Log.w(TAG, "blob save failed", e)
                runOnUiThread { toast("Download failed") }
            }
        }

        @JavascriptInterface
        fun saveFailed(reason: String?) {
            Log.w(TAG, "page could not read blob: $reason")
            runOnUiThread { toast("Download failed") }
        }
    }

    private fun isTrustedPage(webView: WebView): Boolean {
        val host = webView.url?.let { Uri.parse(it).host } ?: return false
        return host.equals("localhost", ignoreCase = true) || host == "127.0.0.1"
    }

    private fun guessBlobName(mime: String): String {
        val ext = when {
            mime.contains("json") -> "json"
            mime.contains("csv") -> "csv"
            mime.contains("plain") -> "txt"
            mime.contains("png") -> "png"
            mime.contains("jpeg") || mime.contains("jpg") -> "jpg"
            mime.contains("pdf") -> "pdf"
            mime.contains("zip") -> "zip"
            else -> "bin"
        }
        return "download_${System.currentTimeMillis()}.$ext"
    }

    /** Save bytes into Downloads and toast the outcome. */
    private fun writeAndToast(bytes: ByteArray, name: String, mime: String) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uri = insertIntoMediaStore(bytes, name, mime)
            if (uri != null) toast("Saved to Downloads: $name") else toast("Download failed")
            return
        }
        withLegacyStoragePermission { writeLegacy(bytes, name, mime) }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun insertIntoMediaStore(bytes: ByteArray, name: String, mime: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Downloads.DISPLAY_NAME, name)
            put(MediaStore.Downloads.MIME_TYPE, mime)
            put(MediaStore.Downloads.IS_PENDING, 1)
        }
        val resolver = contentResolver
        val collection = MediaStore.Downloads.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
        val uri = resolver.insert(collection, values) ?: return null
        return try {
            val out: OutputStream = resolver.openOutputStream(uri)
                ?: throw IllegalStateException("no output stream")
            out.use { it.write(bytes) }
            values.clear()
            values.put(MediaStore.Downloads.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            uri
        } catch (e: Exception) {
            Log.w(TAG, "MediaStore write failed", e)
            resolver.delete(uri, null, null)
            null
        }
    }

    @Suppress("DEPRECATION")
    private fun writeLegacy(bytes: ByteArray, name: String, mime: String): Boolean {
        return try {
            val dir = Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (!dir.exists() && !dir.mkdirs()) return false
            val file = File(dir, name)
            FileOutputStream(file).use { it.write(bytes) }
            android.media.MediaScannerConnection.scanFile(this, arrayOf(file.absolutePath), arrayOf(mime), null)
            toast("Saved to Downloads: $name")
            true
        } catch (e: Exception) {
            Log.w(TAG, "legacy write failed", e)
            toast("Download failed")
            false
        }
    }

    @Deprecated("Deprecated in API 23; required for minSdk 26 legacy path")
    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode != PERMISSION_WRITE_STORAGE) return
        val action = pendingAfterPermission ?: return
        pendingAfterPermission = null
        if (grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            action()
        } else {
            toast("Storage permission required to save")
        }
    }

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }

    // ----------------------------------------------------------------- errors

    /** Load the tab's real URL, replacing whatever is currently on screen. */
    private fun loadFresh(index: Int) {
        errorShown[index] = false
        webViews[index].loadUrl(baseUrlFor(index))
    }

    // The error flag is only cleared here (not in onPageStarted): loadDataWithBaseURL
    // reports the base URL to onPageStarted too, so clearing there would immediately
    // forget that the current page is the error screen.

    /** Dark, self-contained "can't reach server" page with a working Retry link. */
    private fun showErrorPage(index: Int) {
        errorShown[index] = true
        progressFor(index).isVisible = false

        val url = baseUrlFor(index)
        val title = if (index == TAB_CHAT) "Chat" else "CloudCLI"
        val retryHref = "$RETRY_SCHEME://retry/$index"

        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <meta charset="utf-8">
              <meta name="viewport" content="width=device-width, initial-scale=1">
              <style>
                html, body { height: 100%; margin: 0; }
                body { font-family: sans-serif; text-align: center;
                       display: flex; flex-direction: column; justify-content: center;
                       align-items: center; padding: 24px; box-sizing: border-box;
                       color: #F5F5F5; background: #080808; }
                h2 { font-size: 20px; margin: 0 0 8px; }
                p { font-size: 14px; color: #B0B0B0; margin: 0 0 4px; max-width: 320px; }
                code { background: #1A1A1A; padding: 2px 6px; border-radius: 4px;
                       color: #D0D0D0; }
                a.retry { display: inline-block; margin-top: 24px; padding: 12px 36px;
                          background: #7AA2FF; color: #080808; text-decoration: none;
                          border-radius: 24px; font-size: 15px; font-weight: bold; }
              </style>
            </head>
            <body>
              <h2>Can't reach $title</h2>
              <p>The server at <code>$url</code> isn't responding.</p>
              <p>Start it, then retry.</p>
              <a class="retry" href="$retryHref">Retry</a>
            </body>
            </html>
        """.trimIndent()

        webViews[index].loadDataWithBaseURL(url, html, "text/html", "UTF-8", null)
    }

    // ------------------------------------------------------------------- menu

    override fun onCreateOptionsMenu(menu: Menu): Boolean {
        menuInflater.inflate(R.menu.menu_main, menu)
        return true
    }

    override fun onOptionsItemSelected(item: MenuItem): Boolean {
        if (drawerToggle.onOptionsItemSelected(item)) return true
        return when (item.itemId) {
            R.id.action_reload -> {
                if (isErrorPage(currentTab)) loadFresh(currentTab) else activeWebView.reload()
                true
            }
            else -> super.onOptionsItemSelected(item)
        }
    }

    // -------------------------------------------------------------- lifecycle

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(KEY_CURRENT_TAB, currentTab)
        outState.putBooleanArray(KEY_ERROR_SHOWN, errorShown)
        webViews.forEachIndexed { i, webView ->
            val state = Bundle()
            webView.saveState(state)
            outState.putBundle(if (i == TAB_CHAT) KEY_CHAT_STATE else KEY_CLOUDCLI_STATE, state)
        }
    }

    override fun onResume() {
        super.onResume()
        webViews.forEach { it.onResume() }
    }

    override fun onPause() {
        webViews.forEach { it.onPause() }
        super.onPause()
    }

    override fun onDestroy() {
        unregisterDownloadReceiver()
        webViews.forEach { it.destroy() }
        super.onDestroy()
    }
}

private const val KEY_CURRENT_TAB = "current_tab"
private const val KEY_ERROR_SHOWN = "error_shown"
private const val KEY_CHAT_STATE = "chat_state"
private const val KEY_CLOUDCLI_STATE = "cloudcli_state"