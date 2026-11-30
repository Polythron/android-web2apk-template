package com.template.webview

import android.animation.ObjectAnimator
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.view.View
import android.view.animation.AccelerateDecelerateInterpolator
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.MimeTypeMap
import android.webkit.URLUtil
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.annotation.ColorInt
import androidx.annotation.Keep
import androidx.appcompat.app.AppCompatActivity
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity() {

    private lateinit var mainContainer: LinearLayout
    private lateinit var statusBarBackground: View
    private lateinit var webView: WebView
    private lateinit var offlineContainer: LinearLayout
    private lateinit var tvOfflineDescription: TextView
    private lateinit var viewBlinkingDot: View

    private lateinit var targetUrl: String
    private var isCacheEnabled: Boolean = true

    private var isOfflineVisible: Boolean = false
    private var isActivityInForeground: Boolean = false
    private var hasMainFrameError: Boolean = false

    @ColorInt
    private var lastDetectedPageColor: Int = Color.WHITE

    @ColorInt
    private var currentStatusBarColor: Int = Color.WHITE

    private var statusBarColorAnimator: ValueAnimator? = null

    // Tracks cache refresh state so LOAD_CACHE_ELSE_NETWORK refreshes when the server is reachable
    private var hasRefreshedCacheThisSession: Boolean = false
    private var isCacheRefreshInProgress: Boolean = false
    private var lastBackgroundTimestampMs: Long = 0L

    private var dotBlinkAnimator: ObjectAnimator? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newCachedThreadPool()

    // Stores filenames captured from <a download="..."> attributes keyed by href URL
    private val capturedDownloadFilenames = ConcurrentHashMap<String, String>()

    @Volatile
    private var lastCapturedDownloadFilename: String? = null

    private var pendingDownload: PendingDownload? = null
    private var fileUploadCallback: ValueCallback<Array<Uri>>? = null

    private sealed class PendingDownload {
        abstract val fileName: String
        abstract val mimeType: String

        data class Bytes(
            val data: ByteArray,
            override val fileName: String,
            override val mimeType: String
        ) : PendingDownload()

        data class RemoteUrl(
            val url: String,
            val userAgent: String,
            override val fileName: String,
            override val mimeType: String
        ) : PendingDownload()
    }

    // Runnable that retries loading the target page every 2 seconds while offline
    private val retryConnectionRunnable = Runnable {
        if (isOfflineVisible && isActivityInForeground) {
            attemptReconnect()
        }
    }

    // Launcher for saving exported/downloaded files via ACTION_CREATE_DOCUMENT
    private val createDocumentLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val task = pendingDownload
        pendingDownload = null
        val destinationUri = result.data?.data

        if (result.resultCode == Activity.RESULT_OK && destinationUri != null && task != null) {
            savePendingDownloadToUri(destinationUri, task)
        }
    }

    // Launcher for selecting files to upload via <input type="file">
    private val fileChooserLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult()
    ) { result ->
        val callback = fileUploadCallback
        fileUploadCallback = null
        if (callback == null) return@registerForActivityResult

        val uris = extractSelectedUris(result.resultCode, result.data)
        callback.onReceiveValue(uris)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContentView(R.layout.activity_main)

        // Load native configuration values from res/values/config.xml
        targetUrl = getString(R.string.app_url)
        isCacheEnabled = resources.getBoolean(R.bool.enable_cache)

        bindViews()
        setupWindowInsets()
        setupOfflineUi()
        setupWebView()
        setupBackNavigation()

        // Start initial page load
        webView.loadUrl(targetUrl)
    }

    override fun onResume() {
        super.onResume()
        isActivityInForeground = true
        webView.onResume()

        if (isOfflineVisible) {
            startBlinkingDotAnimation()
            scheduleNextRetry()
        } else if (isCacheEnabled && lastBackgroundTimestampMs > 0L) {
            val elapsedMs = SystemClock.elapsedRealtime() - lastBackgroundTimestampMs
            if (elapsedMs >= CACHE_REVALIDATE_INTERVAL_MS) {
                hasRefreshedCacheThisSession = false
                refreshCacheIfServerReachable(webView.url ?: targetUrl)
            }
        }
    }

    override fun onPause() {
        isActivityInForeground = false
        lastBackgroundTimestampMs = SystemClock.elapsedRealtime()
        // Pause retry loop and indicator animation when the app enters background
        mainHandler.removeCallbacks(retryConnectionRunnable)
        stopBlinkingDotAnimation()
        webView.onPause()
        super.onPause()
    }

    override fun onDestroy() {
        mainHandler.removeCallbacksAndMessages(null)
        statusBarColorAnimator?.cancel()
        dotBlinkAnimator?.cancel()
        fileUploadCallback?.onReceiveValue(null)
        fileUploadCallback = null
        ioExecutor.shutdownNow()
        webView.destroy()
        super.onDestroy()
    }

    private fun bindViews() {
        mainContainer = findViewById(R.id.main)
        statusBarBackground = findViewById(R.id.statusBarBackground)
        webView = findViewById(R.id.webView)
        offlineContainer = findViewById(R.id.offlineContainer)
        tvOfflineDescription = findViewById(R.id.tvOfflineDescription)
        viewBlinkingDot = findViewById(R.id.viewBlinkingDot)
    }

    private fun setupWindowInsets() {
        // Apply Edge-to-Edge insets to the dedicated status bar spacer and root container
        ViewCompat.setOnApplyWindowInsetsListener(mainContainer) { view, insets ->
            val systemBars = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())

            val statusParams = statusBarBackground.layoutParams
            if (statusParams.height != systemBars.top) {
                statusParams.height = systemBars.top
                statusBarBackground.layoutParams = statusParams
            }

            val bottomInset = maxOf(systemBars.bottom, imeInsets.bottom)
            view.setPadding(systemBars.left, 0, systemBars.right, bottomInset)
            insets
        }
        ViewCompat.requestApplyInsets(mainContainer)
        applyStatusBarAppearance(Color.WHITE, animate = false)
    }

    private fun setupOfflineUi() {
        // Select description message depending on whether caching is enabled in config.xml
        val descriptionResId = if (isCacheEnabled) {
            R.string.error_no_internet_desc_cache_enabled
        } else {
            R.string.error_no_internet_desc_cache_disabled
        }
        tvOfflineDescription.setText(descriptionResId)

        dotBlinkAnimator = ObjectAnimator.ofFloat(viewBlinkingDot, View.ALPHA, 1.0f, 0.2f).apply {
            duration = BLINK_DURATION_MS
            repeatCount = ValueAnimator.INFINITE
            repeatMode = ValueAnimator.REVERSE
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            allowContentAccess = true
            allowFileAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE

            // Configure cache mode according to res/values/config.xml
            cacheMode = if (isCacheEnabled) {
                WebSettings.LOAD_CACHE_ELSE_NETWORK
            } else {
                WebSettings.LOAD_NO_CACHE
            }
        }

        if (!isCacheEnabled) {
            webView.clearCache(true)
        }

        // Register @Keep-annotated JavaScript bridge for download attributes, blobs, and theme color
        webView.addJavascriptInterface(WebAppBridge(), JS_BRIDGE_NAME)

        webView.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView?, url: String?, favicon: Bitmap?) {
                super.onPageStarted(view, url, favicon)
                if (url != null && url != BLANK_URL) {
                    hasMainFrameError = false
                }
            }

            override fun onPageCommitVisible(view: WebView?, url: String?) {
                super.onPageCommitVisible(view, url)
                if (url != null && url != BLANK_URL && !hasMainFrameError) {
                    injectDownloadAndBlobHooks()
                }
            }

            override fun onPageFinished(view: WebView?, url: String?) {
                super.onPageFinished(view, url)
                if (url == null || url == BLANK_URL) return

                if (!hasMainFrameError) {
                    hideOfflineScreen()
                    injectDownloadAndBlobHooks()
                    injectThemeColorObserver()

                    if (!isCacheEnabled) {
                        // Ensure no cached responses remain stored when cache is disabled
                        webView.clearCache(true)
                    } else if (isCacheRefreshInProgress) {
                        // Restore LOAD_CACHE_ELSE_NETWORK after completing the online cache refresh
                        isCacheRefreshInProgress = false
                        webView.settings.cacheMode = WebSettings.LOAD_CACHE_ELSE_NETWORK
                    } else if (!hasRefreshedCacheThisSession) {
                        hasRefreshedCacheThisSession = true
                        refreshCacheIfServerReachable(url)
                    }
                }
            }

            override fun onReceivedError(
                view: WebView?,
                request: WebResourceRequest?,
                error: WebResourceError?
            ) {
                super.onReceivedError(view, request, error)
                if (request?.isForMainFrame == true) {
                    if (isCacheRefreshInProgress && !isOfflineVisible) {
                        // Keep the already-loaded cached page if background cache refresh fails
                        isCacheRefreshInProgress = false
                        webView.settings.cacheMode = WebSettings.LOAD_CACHE_ELSE_NETWORK
                        return
                    }
                    hasMainFrameError = true
                    showOfflineScreen()
                }
            }
        }

        webView.webChromeClient = object : WebChromeClient() {
            override fun onShowFileChooser(
                webView: WebView?,
                filePathCallback: ValueCallback<Array<Uri>>?,
                fileChooserParams: FileChooserParams?
            ): Boolean {
                // Cancel any previously pending file chooser callback before opening a new one
                this@MainActivity.fileUploadCallback?.onReceiveValue(null)
                this@MainActivity.fileUploadCallback = filePathCallback

                val acceptTypes = fileChooserParams?.acceptTypes ?: emptyArray()
                val allowMultiple =
                    fileChooserParams?.mode == FileChooserParams.MODE_OPEN_MULTIPLE
                val mimeTypes = resolveAcceptedMimeTypes(acceptTypes)

                val intent = Intent(Intent.ACTION_GET_CONTENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    putExtra(Intent.EXTRA_ALLOW_MULTIPLE, allowMultiple)
                    when {
                        mimeTypes.isEmpty() || mimeTypes.contains("*/*") -> {
                            type = "*/*"
                        }
                        mimeTypes.size == 1 -> {
                            type = mimeTypes.first()
                        }
                        else -> {
                            type = "*/*"
                            putExtra(Intent.EXTRA_MIME_TYPES, mimeTypes.toTypedArray())
                        }
                    }
                }

                return try {
                    fileChooserLauncher.launch(intent)
                    true
                } catch (e: Exception) {
                    this@MainActivity.fileUploadCallback = null
                    Toast.makeText(
                        this@MainActivity,
                        R.string.file_chooser_error,
                        Toast.LENGTH_SHORT
                    ).show()
                    false
                }
            }
        }

        webView.setDownloadListener { url, userAgent, contentDisposition, mimeType, _ ->
            handleDownloadRequest(url, userAgent, contentDisposition, mimeType)
        }
    }

    /**
     * Checks whether the remote server is reachable and, if so, reloads using LOAD_DEFAULT
     * so WebView refreshes stale cached assets while preserving offline fallback capability.
     */
    private fun refreshCacheIfServerReachable(urlToCheck: String) {
        if (!isCacheEnabled || isCacheRefreshInProgress) return
        if (!urlToCheck.startsWith("http://", ignoreCase = true) &&
            !urlToCheck.startsWith("https://", ignoreCase = true)
        ) {
            return
        }

        ioExecutor.execute {
            val reachable = isServerReachable(urlToCheck)
            if (reachable) {
                mainHandler.post {
                    if (!isDestroyed && !isFinishing && !isOfflineVisible && isCacheEnabled) {
                        isCacheRefreshInProgress = true
                        webView.settings.cacheMode = WebSettings.LOAD_DEFAULT
                        webView.reload()
                    }
                }
            }
        }
    }

    private fun isServerReachable(urlString: String): Boolean {
        var connection: HttpURLConnection? = null
        return try {
            connection = (URL(urlString).openConnection() as HttpURLConnection).apply {
                requestMethod = "HEAD"
                instanceFollowRedirects = true
                connectTimeout = 2_500
                readTimeout = 2_500
                useCaches = false
            }
            val code = connection.responseCode
            code in 200..499
        } catch (e: Exception) {
            false
        } finally {
            connection?.disconnect()
        }
    }

    private fun setupBackNavigation() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (!isOfflineVisible && webView.canGoBack()) {
                    webView.goBack()
                } else {
                    isEnabled = false
                    onBackPressedDispatcher.onBackPressed()
                }
            }
        })
    }

    private fun showOfflineScreen() {
        mainHandler.removeCallbacks(retryConnectionRunnable)
        isOfflineVisible = true

        // Hide WebView so Chromium's built-in error page is never displayed
        webView.visibility = View.INVISIBLE
        offlineContainer.visibility = View.VISIBLE

        // Match the white offline background with dark status bar icons
        applyStatusBarAppearance(Color.WHITE)

        if (isActivityInForeground) {
            startBlinkingDotAnimation()
            scheduleNextRetry()
        }
    }

    private fun hideOfflineScreen() {
        mainHandler.removeCallbacks(retryConnectionRunnable)
        isOfflineVisible = false

        stopBlinkingDotAnimation()
        offlineContainer.visibility = View.GONE
        webView.visibility = View.VISIBLE

        applyStatusBarAppearance(lastDetectedPageColor)
    }

    private fun scheduleNextRetry() {
        mainHandler.removeCallbacks(retryConnectionRunnable)
        if (isOfflineVisible && isActivityInForeground) {
            mainHandler.postDelayed(retryConnectionRunnable, RETRY_INTERVAL_MS)
        }
    }

    private fun attemptReconnect() {
        if (!isCacheEnabled) {
            webView.clearCache(true)
        }
        val currentUrl = webView.url
        if (!currentUrl.isNullOrBlank() && currentUrl != BLANK_URL) {
            webView.reload()
        } else {
            webView.loadUrl(targetUrl)
        }
    }

    private fun startBlinkingDotAnimation() {
        val animator = dotBlinkAnimator ?: return
        if (!animator.isStarted) {
            animator.start()
        } else if (animator.isPaused) {
            animator.resume()
        }
    }

    private fun stopBlinkingDotAnimation() {
        val animator = dotBlinkAnimator ?: return
        if (animator.isRunning) {
            animator.pause()
        }
        viewBlinkingDot.alpha = 1.0f
    }

    /**
     * Injects JavaScript helpers to:
     * 1. Retain Blob objects across immediate URL.revokeObjectURL() calls so blob: exports succeed.
     * 2. Capture the exact "download" attribute from <a download="..."> links (DOM and detached).
     */
    private fun injectDownloadAndBlobHooks() {
        val script = """
            (function() {
                if (window.__androidDownloadHooksInstalled) return;
                window.__androidDownloadHooksInstalled = true;

                // Retain Blob instances even if the page calls URL.revokeObjectURL() synchronously
                window.__androidBlobStore = new Map();
                var origCreateObjectURL = URL.createObjectURL;
                URL.createObjectURL = function(obj) {
                    var createdUrl = origCreateObjectURL.apply(this, arguments);
                    if (obj instanceof Blob) {
                        window.__androidBlobStore.set(createdUrl, obj);
                    }
                    return createdUrl;
                };

                var origRevokeObjectURL = URL.revokeObjectURL;
                URL.revokeObjectURL = function(revokedUrl) {
                    setTimeout(function() {
                        origRevokeObjectURL.call(URL, revokedUrl);
                        if (window.__androidBlobStore) {
                            window.__androidBlobStore.delete(revokedUrl);
                        }
                    }, 60000);
                };

                function recordAnchorDownload(anchor) {
                    if (!anchor || anchor.tagName !== 'A') return;
                    var downloadAttr = anchor.download || anchor.getAttribute('download');
                    if (downloadAttr !== null && downloadAttr !== undefined && String(downloadAttr).trim() !== '') {
                        $JS_BRIDGE_NAME.registerDownloadFilename(
                            anchor.href || '',
                            String(downloadAttr).trim()
                        );
                    }
                }

                document.addEventListener('click', function(event) {
                    var el = event.target;
                    while (el && el !== document) {
                        if (el.tagName === 'A') {
                            recordAnchorDownload(el);
                            break;
                        }
                        el = el.parentElement;
                    }
                }, true);

                var originalClick = HTMLAnchorElement.prototype.click;
                HTMLAnchorElement.prototype.click = function() {
                    recordAnchorDownload(this);
                    return originalClick.apply(this, arguments);
                };

                var originalDispatchEvent = HTMLAnchorElement.prototype.dispatchEvent;
                HTMLAnchorElement.prototype.dispatchEvent = function(event) {
                    if (event && event.type === 'click') {
                        recordAnchorDownload(this);
                    }
                    return originalDispatchEvent.apply(this, arguments);
                };

                function sendBlobToNative(blob, blobUrl, fileName, fallbackMime) {
                    var reader = new FileReader();
                    reader.onloadend = function() {
                        if (window.__androidBlobStore && blobUrl) {
                            window.__androidBlobStore.delete(blobUrl);
                        }
                        var result = reader.result || '';
                        var commaIdx = result.indexOf(',');
                        var base64Data = commaIdx >= 0 ? result.substring(commaIdx + 1) : '';
                        var resolvedMime = blob.type || fallbackMime || 'application/octet-stream';
                        $JS_BRIDGE_NAME.onBlobFileReady(base64Data, fileName, resolvedMime);
                    };
                    reader.onerror = function() {
                        $JS_BRIDGE_NAME.onBlobFileError();
                    };
                    reader.readAsDataURL(blob);
                }

                window.__androidFetchBlob = function(blobUrl, fileName, fallbackMime) {
                    var storedBlob = window.__androidBlobStore ? window.__androidBlobStore.get(blobUrl) : null;
                    if (storedBlob) {
                        sendBlobToNative(storedBlob, blobUrl, fileName, fallbackMime);
                        return;
                    }
                    fetch(blobUrl)
                        .then(function(response) { return response.blob(); })
                        .then(function(blob) {
                            sendBlobToNative(blob, blobUrl, fileName, fallbackMime);
                        })
                        .catch(function() {
                            $JS_BRIDGE_NAME.onBlobFileError();
                        });
                };
            })();
        """.trimIndent()

        webView.evaluateJavascript(script, null)
    }

    /**
     * Reads exclusively fully opaque colors from <meta name="theme-color"> or body/html backgrounds,
     * and attaches a MutationObserver restricted strictly to <html> and <body> (plus theme-color meta)
     * to prevent flickering from transient overlays, shadows, or viewport sampling.
     */
    private fun injectThemeColorObserver() {
        val script = """
            (function() {
                // Convert any valid CSS color to a normalized opaque rgb(r,g,b) string; ignore translucent colors
                function resolveOpaqueCssColor(rawColor) {
                    if (!rawColor || rawColor === 'transparent') return null;
                    var canvas = window.__androidColorCanvas || (window.__androidColorCanvas = document.createElement('canvas'));
                    canvas.width = 1;
                    canvas.height = 1;
                    var ctx = canvas.getContext('2d', { willReadFrequently: true });
                    if (!ctx) return null;
                    ctx.clearRect(0, 0, 1, 1);
                    ctx.fillStyle = 'rgba(0, 0, 0, 0)';
                    ctx.fillStyle = rawColor;
                    ctx.fillRect(0, 0, 1, 1);
                    var data = ctx.getImageData(0, 0, 1, 1).data;
                    // Strictly accept only fully opaque colors (alpha == 255)
                    if (data[3] !== 255) return null;
                    return 'rgb(' + data[0] + ',' + data[1] + ',' + data[2] + ')';
                }

                function resolveThemeOrDocumentColor() {
                    var metaTheme = document.querySelector('meta[name="theme-color"]');
                    if (metaTheme && metaTheme.content) {
                        var metaColor = resolveOpaqueCssColor(metaTheme.content);
                        if (metaColor) return metaColor;
                    }

                    if (document.body) {
                        var bodyBg = resolveOpaqueCssColor(window.getComputedStyle(document.body).backgroundColor);
                        if (bodyBg) return bodyBg;
                    }

                    if (document.documentElement) {
                        var htmlBg = resolveOpaqueCssColor(window.getComputedStyle(document.documentElement).backgroundColor);
                        if (htmlBg) return htmlBg;
                    }

                    return 'rgb(255,255,255)';
                }

                function detectAndNotifyThemeColor() {
                    var opaqueColor = resolveThemeOrDocumentColor();
                    if (opaqueColor === window.__androidLastSentColor) return;
                    window.__androidLastSentColor = opaqueColor;
                    $JS_BRIDGE_NAME.onBackgroundColorDetected(opaqueColor);
                }

                function scheduleThemeColorCheck() {
                    if (window.__androidThemeColorTimer) {
                        clearTimeout(window.__androidThemeColorTimer);
                    }
                    window.__androidThemeColorTimer = setTimeout(detectAndNotifyThemeColor, 80);
                }

                detectAndNotifyThemeColor();

                if (!window.__androidThemeObserverInstalled) {
                    window.__androidThemeObserverInstalled = true;
                    var observer = new MutationObserver(scheduleThemeColorCheck);
                    var rootConfig = {
                        attributes: true,
                        attributeFilter: ['class', 'style', 'data-theme', 'data-mode', 'data-color-scheme']
                    };

                    // Restrict MutationObserver strictly to <html> and <body> (no subtree observation)
                    if (document.documentElement) {
                        observer.observe(document.documentElement, rootConfig);
                    }
                    if (document.body) {
                        observer.observe(document.body, rootConfig);
                    }

                    var metaTheme = document.querySelector('meta[name="theme-color"]');
                    if (metaTheme) {
                        observer.observe(metaTheme, {
                            attributes: true,
                            attributeFilter: ['content']
                        });
                    }

                    if (window.matchMedia) {
                        var darkMedia = window.matchMedia('(prefers-color-scheme: dark)');
                        if (darkMedia.addEventListener) {
                            darkMedia.addEventListener('change', scheduleThemeColorCheck);
                        }
                    }
                }
            })();
        """.trimIndent()

        webView.evaluateJavascript(script, null)
    }

    private fun handleDownloadRequest(
        url: String,
        userAgent: String,
        contentDisposition: String?,
        mimeType: String?
    ) {
        val capturedName = capturedDownloadFilenames.remove(url)
            ?: lastCapturedDownloadFilename?.also { lastCapturedDownloadFilename = null }

        val resolvedMimeType = resolveDownloadMimeType(url, mimeType, capturedName)
        val resolvedFileName = if (!capturedName.isNullOrBlank()) {
            capturedName
        } else {
            URLUtil.guessFileName(url, contentDisposition, resolvedMimeType)
                .ifBlank { getString(R.string.download_default_filename) }
        }

        when {
            url.startsWith("blob:", ignoreCase = true) -> {
                val argsJson = JSONObject().apply {
                    put("url", url)
                    put("fileName", resolvedFileName)
                    put("mimeType", resolvedMimeType)
                }.toString()
                val jsCall = """
                    (function(cfg) {
                        if (window.__androidFetchBlob) {
                            window.__androidFetchBlob(cfg.url, cfg.fileName, cfg.mimeType);
                        }
                    })($argsJson);
                """.trimIndent()
                webView.evaluateJavascript(jsCall, null)
            }

            url.startsWith("data:", ignoreCase = true) -> {
                val parsed = parseDataUrl(url, resolvedMimeType)
                if (parsed != null) {
                    val finalName = ensureExtensionForMime(resolvedFileName, parsed.second)
                    launchCreateDocument(
                        PendingDownload.Bytes(
                            data = parsed.first,
                            fileName = finalName,
                            mimeType = parsed.second
                        )
                    )
                } else {
                    Toast.makeText(this, R.string.download_error, Toast.LENGTH_SHORT).show()
                }
            }

            else -> {
                launchCreateDocument(
                    PendingDownload.RemoteUrl(
                        url = url,
                        userAgent = userAgent,
                        fileName = resolvedFileName,
                        mimeType = resolvedMimeType
                    )
                )
            }
        }
    }

    private fun launchCreateDocument(download: PendingDownload) {
        pendingDownload = download
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = download.mimeType
            putExtra(Intent.EXTRA_TITLE, download.fileName)
        }
        createDocumentLauncher.launch(intent)
    }

    private fun savePendingDownloadToUri(destinationUri: Uri, task: PendingDownload) {
        ioExecutor.execute {
            try {
                when (task) {
                    is PendingDownload.Bytes -> {
                        contentResolver.openOutputStream(destinationUri)?.use { output ->
                            output.write(task.data)
                            output.flush()
                        } ?: throw IOException("Unable to open output stream")
                    }

                    is PendingDownload.RemoteUrl -> {
                        val connection = (URL(task.url).openConnection() as HttpURLConnection).apply {
                            instanceFollowRedirects = true
                            connectTimeout = 15_000
                            readTimeout = 30_000
                            setRequestProperty("User-Agent", task.userAgent)
                            val cookies = CookieManager.getInstance().getCookie(task.url)
                            if (!cookies.isNullOrBlank()) {
                                setRequestProperty("Cookie", cookies)
                            }
                        }
                        try {
                            val responseCode = connection.responseCode
                            if (responseCode !in 200..299) {
                                throw IOException("Server returned HTTP $responseCode")
                            }
                            connection.inputStream.use { input ->
                                contentResolver.openOutputStream(destinationUri)?.use { output ->
                                    input.copyTo(output)
                                    output.flush()
                                } ?: throw IOException("Unable to open output stream")
                            }
                        } finally {
                            connection.disconnect()
                        }
                    }
                }

                mainHandler.post {
                    Toast.makeText(this, R.string.download_success, Toast.LENGTH_SHORT).show()
                }
            } catch (e: Exception) {
                mainHandler.post {
                    Toast.makeText(this, R.string.download_error, Toast.LENGTH_SHORT).show()
                }
            }
        }
    }

    private fun parseDataUrl(dataUrl: String, fallbackMime: String): Pair<ByteArray, String>? {
        val commaIndex = dataUrl.indexOf(',')
        if (commaIndex < 5) return null

        val header = dataUrl.substring(5, commaIndex)
        val payload = dataUrl.substring(commaIndex + 1)
        val parts = header.split(';')
        val extractedMime = parts.firstOrNull()?.takeIf { it.contains('/') } ?: fallbackMime
        val isBase64 = parts.any { it.equals("base64", ignoreCase = true) }

        return try {
            val bytes = if (isBase64) {
                val normalizedPayload = if (payload.contains('%')) {
                    URLDecoder.decode(payload, Charsets.UTF_8.name())
                } else {
                    payload
                }
                Base64.decode(normalizedPayload, Base64.DEFAULT)
            } else {
                try {
                    URLDecoder.decode(payload, Charsets.UTF_8.name()).toByteArray(Charsets.UTF_8)
                } catch (e: IllegalArgumentException) {
                    payload.toByteArray(Charsets.UTF_8)
                }
            }
            bytes to extractedMime
        } catch (e: Exception) {
            null
        }
    }

    private fun resolveDownloadMimeType(
        url: String,
        rawMimeType: String?,
        fileName: String?
    ): String {
        if (!rawMimeType.isNullOrBlank() && rawMimeType != "application/octet-stream") {
            return rawMimeType.substringBefore(';').trim()
        }
        val candidateName = fileName ?: url.substringBefore('?').substringAfterLast('/')
        val ext = candidateName.substringAfterLast('.', "").lowercase(Locale.US)
        if (ext.isNotEmpty()) {
            MimeTypeMap.getSingleton().getMimeTypeFromExtension(ext)?.let { return it }
            EXTRA_EXTENSION_MIME_MAP[ext]?.let { return it }
        }
        return "application/octet-stream"
    }

    private fun ensureExtensionForMime(fileName: String, mimeType: String): String {
        if (fileName.contains('.')) return fileName
        val ext = MimeTypeMap.getSingleton().getExtensionFromMimeType(mimeType)
        return if (!ext.isNullOrBlank()) "$fileName.$ext" else fileName
    }

    private fun resolveAcceptedMimeTypes(acceptTypes: Array<String>): List<String> {
        val result = LinkedHashSet<String>()
        val mimeTypeMap = MimeTypeMap.getSingleton()

        for (rawEntry in acceptTypes) {
            for (token in rawEntry.split(',')) {
                val cleaned = token.trim().lowercase(Locale.US)
                if (cleaned.isEmpty()) continue

                if (cleaned.startsWith(".")) {
                    val ext = cleaned.removePrefix(".")
                    val mapped = mimeTypeMap.getMimeTypeFromExtension(ext)
                        ?: EXTRA_EXTENSION_MIME_MAP[ext]
                    if (!mapped.isNullOrBlank()) {
                        result.add(mapped)
                    }
                } else if (cleaned.contains('/')) {
                    result.add(cleaned)
                }
            }
        }
        return result.toList()
    }

    private fun extractSelectedUris(resultCode: Int, data: Intent?): Array<Uri>? {
        if (resultCode != Activity.RESULT_OK || data == null) return null

        val clipData = data.clipData
        if (clipData != null && clipData.itemCount > 0) {
            return Array(clipData.itemCount) { index -> clipData.getItemAt(index).uri }
        }

        val singleUri = data.data
        return if (singleUri != null) arrayOf(singleUri) else null
    }

    /**
     * Smoothly transitions the dedicated status bar background color using a ValueAnimator
     * and updates light/dark system status bar icons based on target background luminance.
     */
    private fun applyStatusBarAppearance(
        @ColorInt backgroundColor: Int,
        animate: Boolean = true
    ) {
        val opaqueTargetColor = ColorUtils.setAlphaComponent(backgroundColor, 255)
        val isLightBackground = ColorUtils.calculateLuminance(opaqueTargetColor) > 0.5
        WindowInsetsControllerCompat(window, window.decorView).isAppearanceLightStatusBars =
            isLightBackground

        statusBarColorAnimator?.cancel()

        if (!animate || currentStatusBarColor == opaqueTargetColor) {
            currentStatusBarColor = opaqueTargetColor
            statusBarBackground.setBackgroundColor(opaqueTargetColor)
            return
        }

        val startColor = currentStatusBarColor
        statusBarColorAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = STATUS_BAR_COLOR_ANIM_DURATION_MS
            interpolator = AccelerateDecelerateInterpolator()
            addUpdateListener { animator ->
                val fraction = animator.animatedValue as Float
                val blendedColor = ColorUtils.blendARGB(startColor, opaqueTargetColor, fraction)
                currentStatusBarColor = blendedColor
                statusBarBackground.setBackgroundColor(blendedColor)
            }
            start()
        }
    }

    @ColorInt
    private fun parseOpaqueCssColor(rawColor: String): Int? {
        val value = rawColor.trim()
        if (value.startsWith("#")) {
            return try {
                val normalized = if (value.length == 4) {
                    val r = value[1]
                    val g = value[2]
                    val b = value[3]
                    "#$r$r$g$g$b$b"
                } else {
                    value
                }
                val parsed = Color.parseColor(normalized)
                if (Color.alpha(parsed) == 255) parsed else null
            } catch (e: IllegalArgumentException) {
                null
            }
        }

        val rgbRegex = Regex(
            """rgba?\(\s*(\d+)[\s,]+(\d+)[\s,]+(\d+)(?:[\s,/]+([\d.]+))?\s*\)""",
            RegexOption.IGNORE_CASE
        )
        val match = rgbRegex.matchEntire(value) ?: return null
        val r = match.groupValues[1].toIntOrNull()?.coerceIn(0, 255) ?: return null
        val g = match.groupValues[2].toIntOrNull()?.coerceIn(0, 255) ?: return null
        val b = match.groupValues[3].toIntOrNull()?.coerceIn(0, 255) ?: return null
        val alpha = match.groupValues[4].toFloatOrNull() ?: 1f

        // Accept strictly fully opaque colors only
        if (alpha < 0.999f) return null
        return Color.rgb(r, g, b)
    }

    /**
     * JavaScript bridge preserved with @Keep so R8/ProGuard does not strip or rename it.
     */
    @Keep
    inner class WebAppBridge {

        @Keep
        @JavascriptInterface
        fun registerDownloadFilename(href: String, downloadFileName: String) {
            if (downloadFileName.isBlank()) return
            lastCapturedDownloadFilename = downloadFileName
            if (href.isNotBlank()) {
                capturedDownloadFilenames[href] = downloadFileName
            }
        }

        @Keep
        @JavascriptInterface
        fun onBlobFileReady(base64Data: String, fileName: String, mimeType: String) {
            val decodedBytes = try {
                Base64.decode(base64Data, Base64.DEFAULT)
            } catch (e: IllegalArgumentException) {
                mainHandler.post {
                    Toast.makeText(this@MainActivity, R.string.download_error, Toast.LENGTH_SHORT)
                        .show()
                }
                return
            }

            val resolvedMime = mimeType.ifBlank { "application/octet-stream" }
            val safeName = ensureExtensionForMime(
                fileName.ifBlank { getString(R.string.download_default_filename) },
                resolvedMime
            )

            mainHandler.post {
                launchCreateDocument(
                    PendingDownload.Bytes(
                        data = decodedBytes,
                        fileName = safeName,
                        mimeType = resolvedMime
                    )
                )
            }
        }

        @Keep
        @JavascriptInterface
        fun onBlobFileError() {
            mainHandler.post {
                Toast.makeText(this@MainActivity, R.string.download_error, Toast.LENGTH_SHORT).show()
            }
        }

        @Keep
        @JavascriptInterface
        fun onBackgroundColorDetected(cssColor: String) {
            val parsedColor = parseOpaqueCssColor(cssColor) ?: return
            if (parsedColor == lastDetectedPageColor) return
            lastDetectedPageColor = parsedColor
            mainHandler.post {
                if (!isOfflineVisible) {
                    applyStatusBarAppearance(parsedColor)
                }
            }
        }
    }

    companion object {
        private const val JS_BRIDGE_NAME = "AndroidDownloadBridge"
        private const val BLANK_URL = "about:blank"
        private const val RETRY_INTERVAL_MS = 2_000L
        private const val BLINK_DURATION_MS = 700L
        private const val CACHE_REVALIDATE_INTERVAL_MS = 30_000L
        private const val STATUS_BAR_COLOR_ANIM_DURATION_MS = 240L

        private val EXTRA_EXTENSION_MIME_MAP = mapOf(
            "csv" to "text/csv",
            "json" to "application/json",
            "md" to "text/markdown",
            "svg" to "image/svg+xml",
            "webp" to "image/webp",
            "xlsx" to "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
            "xls" to "application/vnd.ms-excel",
            "docx" to "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
            "doc" to "application/msword"
        )
    }
}