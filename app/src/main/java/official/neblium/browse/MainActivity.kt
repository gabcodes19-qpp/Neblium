package official.neblium.browse

import android.Manifest
import android.annotation.SuppressLint
import android.app.DownloadManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.graphics.Bitmap
import android.graphics.drawable.Drawable
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.webkit.CookieManager
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.CheckBox
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream

class MainActivity : AppCompatActivity() {

    companion object {
        const val EXTRA_OPEN_URL = "official.neblium.browse.OPEN_URL"
        const val EXTRA_SHOW_UPDATE = "official.neblium.browse.SHOW_UPDATE"
        private const val HOME = "file:///android_asset/newtab.html"
        private const val MAX_TABS = 12
        private const val PREFS = "neblium_prefs"
        private const val UA =
            "Mozilla/5.0 (Linux; Android 14; Pixel 8) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/124.0.0.0 Mobile Safari/537.36"

        private val TRACKERS = setOf(
            "doubleclick.net",
            "google-analytics.com",
            "googletagmanager.com",
            "googlesyndication.com",
            "googleadservices.com",
            "connect.facebook.net",
            "scorecardresearch.com",
            "adnxs.com",
            "taboola.com",
            "outbrain.com",
            "criteo.com",
            "hotjar.com",
            "segment.io",
            "amplitude.com",
            "mixpanel.com",
            "quantserve.com",
            "moatads.com",
            "adsrvr.org"
        )
    }

    private data class Tab(val webView: WebView, var title: String, var url: String)

    private lateinit var webContainer: FrameLayout
    private lateinit var urlBar: EditText
    private lateinit var pageProgress: ProgressBar
    private lateinit var tabBadge: TextView
    private lateinit var updateBanner: MaterialCardView
    private lateinit var txtUpdateBanner: TextView
    private lateinit var btnShield: ImageButton

    private val tabs = mutableListOf<Tab>()
    private var tabIndex = -1
    private val currentTab: Tab? get() = tabs.getOrNull(tabIndex)

    private var pendingFileCallback: ValueCallback<Array<Uri>>? = null
    private var pendingUpdate: UpdateInfo? = null
    private var checkingUpdates = false

    @Volatile
    private var blockTrackers = true
    private val blockedCount = java.util.concurrent.atomic.AtomicInteger(0)

    private val filePicker = registerForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        val callback = pendingFileCallback
        pendingFileCallback = null
        callback?.onReceiveValue(if (uris.isNullOrEmpty()) null else uris.toTypedArray())
    }

    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { }

    private val downloadReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val id = intent?.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1L) ?: -1L
            if (id > 0) UpdateManager.handleDownloadComplete(this@MainActivity, id)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        bindViews()
        blockTrackers = prefs().getBoolean("block_trackers", true)
        updateShieldTint()
        setupTopBar()
        setupBottomBar()
        setupBackHandler()
        registerDownloadReceiver()

        val initial = intent?.getStringExtra(EXTRA_OPEN_URL)
            ?: intent?.data?.toString()?.takeIf { it.startsWith("http") }
        createTab(initial ?: HOME)

        if (intent?.getBooleanExtra(EXTRA_SHOW_UPDATE, false) == true) {
            window.decorView.post { maybeCheckUpdates(true) }
        }
        requestNotificationPermission()
        maybeCheckUpdates(false)
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        val open = intent.getStringExtra(EXTRA_OPEN_URL)
        if (!open.isNullOrBlank()) {
            openInNewTab(open)
            intent.removeExtra(EXTRA_OPEN_URL)
        } else {
            val data = intent.data?.toString()
            if (data != null && data.startsWith("http")) openInNewTab(data)
        }
        if (intent.getBooleanExtra(EXTRA_SHOW_UPDATE, false)) {
            intent.removeExtra(EXTRA_SHOW_UPDATE)
            pendingUpdate?.let { UpdateManager.showDialog(this, it) }
                ?: maybeCheckUpdates(true)
        }
    }

    override fun onResume() {
        super.onResume()
        pendingUpdate?.let { showUpdateBanner(it) }
        val pendingDownload = prefs().getLong("pending_download", -1L)
        if (pendingDownload > 0) {
            UpdateManager.handleDownloadComplete(this, pendingDownload)
        }
        maybeCheckUpdates(false)
    }

    override fun onPause() {
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onDestroy() {
        runCatching { unregisterReceiver(downloadReceiver) }
        for (tab in tabs) {
            webContainer.removeView(tab.webView)
            tab.webView.stopLoading()
            tab.webView.destroy()
        }
        tabs.clear()
        CookieManager.getInstance().flush()
        super.onDestroy()
    }

    // --------------------------------------------------------------- views

    private fun bindViews() {
        webContainer = findViewById(R.id.webContainer)
        urlBar = findViewById(R.id.urlBar)
        pageProgress = findViewById(R.id.pageProgress)
        tabBadge = findViewById(R.id.tabBadge)
        updateBanner = findViewById(R.id.updateBanner)
        txtUpdateBanner = findViewById(R.id.txtUpdateBanner)
        btnShield = findViewById(R.id.btnShield)
    }

    private fun setupTopBar() {
        findViewById<View>(R.id.logo).setOnClickListener { createTab(HOME) }

        urlBar.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO || actionId == EditorInfo.IME_ACTION_DONE) {
                navigateFromBar()
                true
            } else {
                false
            }
        }
        urlBar.setOnFocusChangeListener { _, hasFocus ->
            if (hasFocus) urlBar.selectAll()
        }
        findViewById<View>(R.id.btnRefresh).setOnClickListener {
            if (urlBar.hasFocus() && urlBar.text.isNotBlank()) {
                navigateFromBar()
            } else {
                currentTab?.webView?.reload()
            }
        }
        btnShield.setOnClickListener { showShieldDialog() }

        updateBanner.setOnClickListener {
            pendingUpdate?.let { UpdateManager.showDialog(this, it) }
        }
    }

    private fun setupBottomBar() {
        findViewById<View>(R.id.btnBack).setOnClickListener {
            val webView = currentTab?.webView
            if (webView?.canGoBack() == true) webView.goBack() else toast("No page to go back to")
        }
        findViewById<View>(R.id.btnForward).setOnClickListener {
            val webView = currentTab?.webView
            if (webView?.canGoForward() == true) webView.goForward() else toast("No page to go forward to")
        }
        findViewById<View>(R.id.btnTabs).setOnClickListener { showTabs() }
        findViewById<View>(R.id.btnChecker).setOnClickListener { startChecker() }
        findViewById<View>(R.id.btnMenu).setOnClickListener { showMenu() }
    }

    private fun setupBackHandler() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                val webView = currentTab?.webView
                if (webView?.canGoBack() == true) {
                    webView.goBack()
                } else if (tabs.size > 1) {
                    closeTab(tabIndex)
                } else {
                    finish()
                }
            }
        })
    }

    // ---------------------------------------------------------------- tabs

    private fun createTab(url: String) {
        if (tabs.size >= MAX_TABS) {
            toast("Tab limit reached")
            return
        }
        val webView = WebView(this)
        configureWebView(webView)
        val tab = Tab(webView, "New tab", url)
        tabs.add(tab)
        webContainer.addView(
            webView,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        )
        webView.visibility = View.GONE
        selectTab(tabs.size - 1)
        webView.loadUrl(url)
        updateTabBadge()
    }

    private fun openInNewTab(url: String) {
        createTab(if (url == HOME) HOME else normalizeInput(url))
    }

    private fun selectTab(index: Int) {
        if (index !in tabs.indices) return
        tabIndex = index
        tabs.forEachIndexed { i, tab ->
            tab.webView.visibility = if (i == index) View.VISIBLE else View.GONE
        }
        displayCurrentUrl(force = true)
        pageProgress.visibility = View.GONE
    }

    private fun closeTab(index: Int) {
        if (index !in tabs.indices) return
        val wasCurrent = index == tabIndex
        val tab = tabs.removeAt(index)
        webContainer.removeView(tab.webView)
        tab.webView.stopLoading()
        tab.webView.destroy()
        if (tabs.isEmpty()) {
            tabIndex = -1
            createTab(HOME)
            updateTabBadge()
            return
        }
        tabIndex = when {
            wasCurrent -> index.coerceAtMost(tabs.size - 1)
            index < tabIndex -> tabIndex - 1
            else -> tabIndex
        }
        selectTab(tabIndex)
        updateTabBadge()
    }

    private fun tabFor(view: WebView?): Tab? = tabs.firstOrNull { it.webView === view }

    private fun updateTabBadge() {
        tabBadge.text = tabs.size.toString()
        tabBadge.visibility = if (tabs.size > 1) View.VISIBLE else View.GONE
    }

    private fun displayCurrentUrl(force: Boolean = false) {
        if (!force && urlBar.hasFocus()) return
        val tab = currentTab ?: return
        val url = tab.webView.url ?: tab.url
        urlBar.setText(
            when {
                url == HOME -> ""
                url.startsWith("file:///android_asset/newtab") -> ""
                url == "about:blank" -> ""
                else -> url
            }
        )
    }

    // -------------------------------------------------------------- webview

    @SuppressLint("SetJavaScriptEnabled")
    private fun configureWebView(webView: WebView) {
        webView.setBackgroundColor(color(R.color.bg))
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            loadWithOverviewMode = true
            useWideViewPort = true
            builtInZoomControls = true
            displayZoomControls = false
            mediaPlaybackRequiresUserGesture = true
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = true
            allowContentAccess = true
            allowFileAccessFromFileURLs = false
            allowUniversalAccessFromFileURLs = false
            userAgentString = UA
        }
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView?,
                request: WebResourceRequest?
            ): Boolean {
                val uri = request?.url ?: return false
                val scheme = uri.scheme?.lowercase() ?: return false
                if (scheme == "http" || scheme == "https") return false
                if (scheme == "about" || scheme == "data" || scheme == "blob") return false
                if (scheme == "file") return true
                if (scheme == "neblium") {
                    handleNebliumUri(uri.toString())
                    return true
                }
                return try {
                    startActivity(Intent(Intent.ACTION_VIEW, uri))
                    true
                } catch (_: Exception) {
                    toast("No app can open this link")
                    true
                }
            }

            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                val tab = tabFor(view) ?: return
                if (url != null) tab.url = url
                if (tab === currentTab) {
                    pageProgress.visibility = View.VISIBLE
                    pageProgress.progress = 0
                    displayCurrentUrl()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                val tab = tabFor(view) ?: return
                if (url != null) tab.url = url
                val title = view?.title
                if (!title.isNullOrBlank()) tab.title = title
                if (tab === currentTab) {
                    pageProgress.visibility = View.GONE
                    displayCurrentUrl()
                }
                updateTabBadge()
            }

            override fun shouldInterceptRequest(
                view: WebView?,
                request: WebResourceRequest?
            ): WebResourceResponse? {
                if (!blockTrackers || request == null || request.isForMainFrame) return null
                if (request.method?.equals("GET", ignoreCase = true) != true) return null
                val host = request.url.host?.lowercase() ?: return null
                if (TRACKERS.any { host == it || host.endsWith(".$it") }) {
                    blockedCount.incrementAndGet()
                    return WebResourceResponse(
                        "text/plain", "utf-8", ByteArrayInputStream(ByteArray(0))
                    )
                }
                return null
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView?, newProgress: Int) {
                if (view !== currentTab?.webView) return
                if (newProgress >= 100) {
                    pageProgress.visibility = View.GONE
                } else {
                    pageProgress.visibility = View.VISIBLE
                    pageProgress.progress = newProgress
                }
            }

            override fun onReceivedTitle(view: WebView?, title: String?) {
                val tab = tabFor(view) ?: return
                if (!title.isNullOrBlank()) tab.title = title
            }

            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                if (filePathCallback == null) return false
                pendingFileCallback?.onReceiveValue(null)
                pendingFileCallback = filePathCallback
                return try {
                    filePicker.launch(arrayOf("*/*"))
                    true
                } catch (_: Exception) {
                    pendingFileCallback = null
                    false
                }
            }
        }

        webView.setDownloadListener { url, _, contentDisposition, mimeType, _ ->
            downloadFile(url, contentDisposition, mimeType)
        }
    }

    // ------------------------------------------------------------- navigation

    private fun navigateFromBar() {
        val input = urlBar.text.toString().trim()
        val target = normalizeInput(input)
        hideKeyboard()
        if (target.startsWith("neblium://")) {
            handleNebliumUri(target)
            return
        }
        val tab = currentTab
        if (tab == null) createTab(target) else tab.webView.loadUrl(target)
    }

    private fun normalizeInput(input: String): String {
        val text = input.trim()
        if (text.isEmpty()) return HOME
        if (text.startsWith("http://") || text.startsWith("https://")) return text
        if (text.startsWith("neblium://")) return text
        if (text.startsWith("file://")) {
            return "https://duckduckgo.com/?q=" + Uri.encode(text)
        }
        if (text.contains(' ') || !text.contains('.')) {
            return "https://duckduckgo.com/?q=" + Uri.encode(text)
        }
        return "https://$text"
    }

    private fun handleNebliumUri(uri: String) {
        when {
            uri.startsWith("neblium://checker") -> startChecker()
            uri.startsWith("neblium://updates") -> maybeCheckUpdates(true)
            else -> createTab(HOME)
        }
    }

    private fun hideKeyboard() {
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        imm.hideSoftInputFromWindow(urlBar.windowToken, 0)
        urlBar.clearFocus()
    }

    private fun downloadFile(url: String, contentDisposition: String?, mimeType: String?) {
        if (!url.startsWith("http://") && !url.startsWith("https://")) {
            toast("This download type is not supported")
            return
        }
        val name = URLUtil.guessFileName(url, contentDisposition, mimeType)
            .ifBlank { "neblium-download.bin" }
        val manager = getSystemService(Context.DOWNLOAD_SERVICE) as DownloadManager
        try {
            val request = DownloadManager.Request(Uri.parse(url))
                .setTitle(name)
                .setDescription("Downloading…")
                .setNotificationVisibility(
                    DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                )
                .setDestinationInExternalPublicDir(Environment.DIRECTORY_DOWNLOADS, name)
                .setAllowedOverMetered(true)
            manager.enqueue(request)
            toast("Downloading $name")
        } catch (_: Exception) {
            try {
                val fallback = DownloadManager.Request(Uri.parse(url))
                    .setTitle(name)
                    .setDescription("Downloading…")
                    .setNotificationVisibility(
                        DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED
                    )
                    .setDestinationInExternalFilesDir(
                        this, Environment.DIRECTORY_DOWNLOADS, name
                    )
                    .setAllowedOverMetered(true)
                manager.enqueue(fallback)
                toast("Downloading $name")
            } catch (e: Exception) {
                toast("Download failed: ${e.message}")
            }
        }
    }

    // ---------------------------------------------------------------- sheets

    private fun showTabs() {
        val sheet = BottomSheetDialog(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(18))
        }
        container.addView(sheetHandle())

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), 0, dp(18), dp(8))
        }
        val title = TextView(this).apply {
            text = "Tabs (${tabs.size})"
            setTextColor(color(R.color.text))
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        val newTab = MaterialButton(this).apply {
            text = "New tab"
            isAllCaps = false
            textSize = 12f
            cornerRadius = dp(12)
            minimumHeight = dp(38)
            backgroundTintList = ColorStateList.valueOf(color(R.color.nebula_cyan))
            setTextColor(color(R.color.bg))
            setOnClickListener {
                sheet.dismiss()
                createTab(HOME)
            }
        }
        header.addView(title)
        header.addView(newTab)
        container.addView(header)

        tabs.forEachIndexed { index, tab ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(18), dp(10), dp(12), dp(10))
                isClickable = true
                isFocusable = true
                background = if (index == tabIndex) {
                    ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_chip)
                } else {
                    rippleBackground()
                }
                setOnClickListener {
                    sheet.dismiss()
                    selectTab(index)
                }
            }
            val textBox = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            }
            val tabTitle = TextView(this).apply {
                text = tab.title.ifBlank { "New tab" }
                setTextColor(color(R.color.text))
                textSize = 14f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            val tabUrl = TextView(this).apply {
                text = if (tab.url == HOME) "Neblium start page" else tab.url
                setTextColor(color(R.color.muted))
                textSize = 11f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
            }
            textBox.addView(tabTitle)
            textBox.addView(tabUrl)
            row.addView(textBox)

            val close = ImageButton(this).apply {
                setImageResource(R.drawable.ic_close)
                imageTintList = ColorStateList.valueOf(color(R.color.muted))
                background = null
                contentDescription = "Close tab"
                setPadding(dp(8), dp(8), dp(8), dp(8))
                layoutParams = LinearLayout.LayoutParams(dp(36), dp(36)).apply {
                    marginStart = dp(6)
                }
                setOnClickListener {
                    sheet.dismiss()
                    closeTab(index)
                }
            }
            row.addView(close)
            container.addView(row)
        }

        val scroll = ScrollView(this).apply {
            isFillViewport = false
            addView(container)
        }
        sheet.setContentView(scroll)
        sheet.show()
    }

    private fun showMenu() {
        val sheet = BottomSheetDialog(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(18))
        }
        container.addView(sheetHandle())

        val header = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(18), 0, dp(18), dp(10))
        }
        header.addView(TextView(this).apply {
            text = "Neblium"
            setTextColor(color(R.color.text))
            textSize = 20f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
        })
        header.addView(TextView(this).apply {
            text = "v${BuildConfig.VERSION_NAME} · private browser"
            setTextColor(color(R.color.muted))
            textSize = 11f
        })
        container.addView(header)

        container.addView(menuRow(R.drawable.ic_add, "New tab", "Open the Neblium start page") {
            sheet.dismiss()
            createTab(HOME)
        })
        container.addView(menuRow(R.drawable.ic_tabs, "Tabs", "${tabs.size} open") {
            sheet.dismiss()
            showTabs()
        })
        container.addView(menuRow(R.drawable.ic_cookie, "Cookie Checker", "Roblox · Cursor · Netflix · Claude") {
            sheet.dismiss()
            startChecker()
        })
        container.addView(menuRow(R.drawable.ic_pin, "Active cookies", "Pinned sessions, ready to open") {
            sheet.dismiss()
            showActiveCookies()
        })
        container.addView(menuRow(R.drawable.ic_update, "Check for updates", "Current: v${BuildConfig.VERSION_NAME}") {
            sheet.dismiss()
            maybeCheckUpdates(true)
        })
        container.addView(menuRow(R.drawable.ic_shield, "Privacy shield", "Trackers blocked: ${blockedCount.get()}") {
            sheet.dismiss()
            showShieldDialog()
        })
        container.addView(menuRow(R.drawable.ic_share, "Share this page", "Send the current address") {
            sheet.dismiss()
            sharePage()
        })
        container.addView(menuRow(R.drawable.ic_home, "Home", "Back to the start page") {
            sheet.dismiss()
            currentTab?.webView?.loadUrl(HOME)
        })
        container.addView(menuRow(R.drawable.ic_info, "About Neblium", "Version, signing and GitHub") {
            sheet.dismiss()
            showAbout()
        })

        val scroll = ScrollView(this).apply { addView(container) }
        sheet.setContentView(scroll)
        sheet.show()
    }

    private fun menuRow(
        iconRes: Int,
        title: String,
        subtitle: String,
        onClick: () -> Unit
    ): View {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(11), dp(18), dp(11))
            isClickable = true
            isFocusable = true
            background = rippleBackground()
            setOnClickListener { onClick() }
        }
        row.addView(ImageView(this).apply {
            setImageResource(iconRes)
            imageTintList = ColorStateList.valueOf(color(R.color.nebula_cyan))
            layoutParams = LinearLayout.LayoutParams(dp(22), dp(22))
        })
        val text = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                .apply { marginStart = dp(14) }
        }
        text.addView(TextView(this).apply {
            this.text = title
            setTextColor(color(R.color.text))
            textSize = 14f
        })
        if (subtitle.isNotBlank()) {
            text.addView(TextView(this).apply {
                this.text = subtitle
                setTextColor(color(R.color.muted))
                textSize = 11f
                setPadding(0, dp(1), 0, 0)
            })
        }
        row.addView(text)
        return row
    }

    private fun showActiveCookies() {
        val actives = CookieStore.allActive(this)
        if (actives.isEmpty()) {
            MaterialAlertDialogBuilder(this)
                .setTitle("No pinned cookies")
                .setMessage(
                    "Open the Cookie Checker, import your exports and tap \"Use cookie\" " +
                            "on a valid result. It will stay pinned here until you change it."
                )
                .setPositiveButton("Open checker") { _, _ -> startChecker() }
                .setNegativeButton("Close", null)
                .show()
            return
        }

        val sheet = BottomSheetDialog(this)
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, 0, 0, dp(18))
        }
        container.addView(sheetHandle())
        container.addView(TextView(this).apply {
            text = "Pinned sessions"
            setTextColor(color(R.color.text))
            textSize = 18f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            setPadding(dp(18), 0, dp(18), dp(2))
        })
        container.addView(TextView(this).apply {
            text = "Applied to the browser until you clear or replace them."
            setTextColor(color(R.color.muted))
            textSize = 11f
            setPadding(dp(18), 0, dp(18), dp(10))
        })

        for (active in actives) {
            val card = MaterialCardView(this).apply {
                layoutParams = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT
                ).apply {
                    marginStart = dp(14)
                    marginEnd = dp(14)
                    bottomMargin = dp(10)
                }
                radius = dp(16).toFloat()
                strokeWidth = dp(1)
                strokeColor = color(R.color.stroke)
                setCardBackgroundColor(color(R.color.surface))
                cardElevation = 0f
            }
            val inner = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(14), dp(12), dp(14), dp(8))
            }
            inner.addView(TextView(this).apply {
                text = active.platform.label.uppercase()
                setTextColor(active.platform.accent)
                textSize = 9f
                letterSpacing = 0.14f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
            })
            inner.addView(TextView(this).apply {
                text = active.title.ifBlank { active.platform.label }
                setTextColor(color(R.color.text))
                textSize = 16f
                setTypeface(typeface, android.graphics.Typeface.BOLD)
                setPadding(0, dp(3), 0, 0)
            })
            if (active.subtitle.isNotBlank()) {
                inner.addView(TextView(this).apply {
                    text = active.subtitle
                    setTextColor(color(R.color.muted))
                    textSize = 11f
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                })
            }
            val buttons = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.END
                setPadding(0, dp(4), 0, 0)
            }
            buttons.addView(sheetButton("Clear", filled = false) {
                CookieStore.clear(this@MainActivity, active.platform)
                sheet.dismiss()
                toast("${active.platform.label} cookie cleared")
            })
            val open = sheetButton("Open", filled = true) {
                sheet.dismiss()
                CookieStore.reapply(this@MainActivity, active)
                openInNewTab(active.platform.homeUrl)
            }
            open.layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { marginStart = dp(8) }
            buttons.addView(open)
            inner.addView(buttons)
            card.addView(inner)
            container.addView(card)
        }

        val scroll = ScrollView(this).apply { addView(container) }
        sheet.setContentView(scroll)
        sheet.show()
    }

    private fun sheetButton(text: String, filled: Boolean, onClick: () -> Unit): MaterialButton =
        MaterialButton(this).apply {
            this.text = text
            isAllCaps = false
            textSize = 12f
            cornerRadius = dp(12)
            minimumHeight = dp(38)
            setPadding(dp(12), 0, dp(12), 0)
            backgroundTintList = ColorStateList.valueOf(
                color(if (filled) R.color.nebula_cyan else R.color.surface_2)
            )
            setTextColor(color(if (filled) R.color.bg else R.color.text))
            setOnClickListener { onClick() }
        }

    private fun sheetHandle(): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(dp(40), dp(4)).apply {
            gravity = Gravity.CENTER_HORIZONTAL
            topMargin = dp(10)
            bottomMargin = dp(8)
        }
        background = ContextCompat.getDrawable(this@MainActivity, R.drawable.bg_bottom_handle)
    }

    private fun rippleBackground(): Drawable? {
        val value = TypedValue()
        theme.resolveAttribute(android.R.attr.selectableItemBackground, value, true)
        return if (value.resourceId != 0) ContextCompat.getDrawable(this, value.resourceId) else null
    }

    // --------------------------------------------------------------- actions

    private fun startChecker() {
        startActivity(Intent(this, CheckerActivity::class.java))
    }

    private fun sharePage() {
        val tab = currentTab ?: return
        val url = tab.webView.url ?: tab.url
        if (url == HOME || url == "about:blank") {
            toast("There is no page to share yet")
            return
        }
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, url)
        }
        startActivity(Intent.createChooser(send, "Share page"))
    }

    private fun showShieldDialog() {
        val check = CheckBox(this).apply {
            text = "Block known trackers and ad networks"
            isChecked = blockTrackers
            setTextColor(color(R.color.text))
            setPadding(dp(20), dp(8), dp(20), dp(8))
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Privacy shield")
            .setMessage(
                "Blocked this session: ${blockedCount.get()}\n\n" +
                        "Neblium blocks common analytics and ad hosts. " +
                        "Searches from the start page go to DuckDuckGo."
            )
            .setView(check)
            .setPositiveButton("Save") { _, _ ->
                blockTrackers = check.isChecked
                prefs().edit().putBoolean("block_trackers", blockTrackers).apply()
                updateShieldTint()
                currentTab?.webView?.reload()
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun updateShieldTint() {
        val tint = color(if (blockTrackers) R.color.nebula_cyan else R.color.muted)
        btnShield.imageTintList = ColorStateList.valueOf(tint)
    }

    private fun showAbout() {
        MaterialAlertDialogBuilder(this)
            .setTitle("Neblium")
            .setMessage(
                "Version ${BuildConfig.VERSION_NAME}\n\n" +
                        "A private, fast Android browser with a built-in cookie checker " +
                        "for Roblox, Cursor, Netflix and Claude.\n\n" +
                        "Package: ${packageName}\n" +
                        "Updates: GitHub Releases (stable signing key)\n\n" +
                        "Neblium is an independent Android browser. It is not affiliated " +
                        "with the Helium desktop project."
            )
            .setPositiveButton("GitHub") { _, _ ->
                openExternal("https://github.com/gabcodes19-qpp/Neblium")
            }
            .setNegativeButton("Close", null)
            .show()
    }

    private fun openExternal(url: String) {
        runCatching {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        }.onFailure {
            toast("No app can open this link")
        }
    }

    // --------------------------------------------------------------- updates

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
        ) return
        if (prefs().getBoolean("asked_notifications", false)) return
        prefs().edit().putBoolean("asked_notifications", true).apply()
        notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private fun maybeCheckUpdates(force: Boolean) {
        if (checkingUpdates) {
            if (force) toast("Already checking for updates")
            return
        }
        if (force && pendingUpdate != null) {
            UpdateManager.showDialog(this, pendingUpdate!!)
            return
        }
        val now = System.currentTimeMillis()
        if (!force && now - prefs().getLong("last_update_check", 0L) < 30L * 60L * 1000L) {
            return
        }
        prefs().edit().putLong("last_update_check", now).apply()
        checkingUpdates = true
        lifecycleScope.launch {
            val info = withContext(Dispatchers.IO) { UpdateManager.check() }
            checkingUpdates = false
            if (info != null) {
                pendingUpdate = info
                showUpdateBanner(info)
                UpdateManager.notifyAvailable(this@MainActivity, info)
                if (force) UpdateManager.showDialog(this@MainActivity, info)
            } else if (force) {
                toast("No newer Neblium release found")
            }
        }
    }

    private fun showUpdateBanner(info: UpdateInfo) {
        txtUpdateBanner.text = "Neblium v${info.version} is ready"
        updateBanner.visibility = View.VISIBLE
    }

    private fun registerDownloadReceiver() {
        ContextCompat.registerReceiver(
            this,
            downloadReceiver,
            IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
            ContextCompat.RECEIVER_EXPORTED
        )
    }

    // --------------------------------------------------------------- helpers

    private fun prefs() = getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun color(resId: Int): Int = ContextCompat.getColor(this, resId)

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    private fun toast(message: String) {
        Toast.makeText(this, message, Toast.LENGTH_SHORT).show()
    }
}
