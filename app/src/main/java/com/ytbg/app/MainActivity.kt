package com.ytbg.app

import android.Manifest
import android.animation.ArgbEvaluator
import android.animation.ObjectAnimator
import android.animation.PropertyValuesHolder
import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.activity.addCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.graphics.ColorUtils
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.core.view.isVisible
import androidx.core.view.updatePadding
import androidx.webkit.ScriptHandler
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature
import org.json.JSONArray
import org.json.JSONException
import java.io.File
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Locale
import java.util.concurrent.Executors

class MainActivity : AppCompatActivity(), PlayerBridge.Controller, PlayerBridge.Listener {

    private lateinit var webView: BackgroundWebView
    private lateinit var powerButton: View
    private lateinit var powerRing: View
    private lateinit var statusText: TextView
    private lateinit var nowPlayingText: TextView
    private lateinit var progress: ProgressBar
    private lateinit var fullscreenContainer: FrameLayout

    private var enabled = false
    private var started = false
    private var injectOnPageLoad = true
    private var pageScript: ScriptHandler? = null
    @Volatile
    private var bridgeToken: String = newBridgeToken()

    // Read from the WebView network thread in shouldInterceptRequest.
    @Volatile
    private var adBlock = true
    private var ambient = true
    private var ambientStrength = 0.55f
    private var networkRecovery = true
    private var bgCacheTrim = true
    private var freshPageVideos = 6
    private var rendererImportant = true
    private var stallTimeoutMs = 9000L
    private var ambientIntervalMs = 900

    /** Network Watchdog state: recovers stalled playback after tunnels, metro or weak signal. */
    private var networkOffline = false
    private var recoverOnNetworkReturn = false
    private var mainFrameError = false
    private var lastStallReloadAt = 0L
    private var stallReloadCountForVideo = 0
    private var networkCallbackRegistered = false

    private val networkCallback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) {
            handler.post { onNetworkStateChanged() }
        }

        override fun onLost(network: Network) {
            handler.post { onNetworkStateChanged() }
        }

        override fun onCapabilitiesChanged(network: Network, networkCapabilities: NetworkCapabilities) {
            handler.post { onNetworkStateChanged() }
        }
    }

    /**
     * Ambient lighting in the header: the colours of the top of the video from left to right
     * ([glowTint]), fading in from the plain background at the top ([glowFade]), so the header
     * runs into the glow on the page below it.
     */
    private val glowTint = GradientDrawable(GradientDrawable.Orientation.LEFT_RIGHT, IntArray(3))
    private val glowFade = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, IntArray(2))
    private var glowColors = IntArray(3)
    private var glowSource: IntArray? = null
    private var lastHeaderBase = 0
    private var glowAnimator: ValueAnimator? = null
    private var colorAnimator: ValueAnimator? = null
    private var ringAnimator: ObjectAnimator? = null

    /**
     * Setting "Save data in the background": unseen videos play at minimum quality. Switching quality makes
     * YouTube rebuffer and the sound stops for a moment, so it is switched only between tracks:
     * [lowQualityWanted] while in the background, [lowQualityActive] once a track was switched.
     */
    private var lowQualityWanted = false
    private var lowQualityActive = false

    /** JavaScript timers stopped because the app sat paused in the background. */
    private var suspended = false

    /** Videos played in the current page: YouTube's page only grows as autoplay goes on. */
    private var videosSinceLoad = 0

    /** The system is short of memory: open the next video in a fresh page. */
    private var freshLoadPending = false
    private var lastFreshLoadAt = 0L

    /** Guard against infinite reload loops if the WebView renderer crashes repeatedly. */
    private var consecutiveRendererCrashes = 0
    private var lastRendererCrashAt = 0L

    private var lastVideoId: String? = null
    private var lastWatchUrl: String? = null
    private var lastSavedAt = 0L
    private var sponsorSettings: Pair<Boolean, Set<String>>? = null

    @Volatile
    private var lastBridgeReportAt = 0L

    private var pageLoadStartAt = 0L
    private var lastPageLoadMs = 0L
    private val adBlockedCount = java.util.concurrent.atomic.AtomicInteger(0)
    private var bgCacheTrimCount = 0
    private var noFeedPreview = true

    /** Sub-resource failures since start: tells a slow VPN/CDN apart from a slow page. */
    private var netErrors = 0
    private var imgNetErrors = 0
    private var httpErrors = 0
    private var lastNetError: String? = null

    private val handler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor()
    /** Frees Chromium's in-memory cache only after a long stay in background and when RSS is actually high. */
    private val trimBackgroundCache = Runnable {
        if (!isDestroyed && !isFinishing && !started) {
            val rss = Diagnostics.currentRssMb()
            if (rss >= BG_CACHE_TRIM_MIN_RSS_MB) {
                webView.clearCache(false)
                bgCacheTrimCount++
                Diagnostics.recordSnapshot(this, "bg-trim", started = false, playing = PlayerBridge.info.playing)
            }
        }
    }
    private val pollState = object : Runnable {
        override fun run() {
            if (isDestroyed || isFinishing || suspended) return
            // The page reports by itself; ask only if those reports stopped arriving.
            if (isAllowedYouTubeUrl(webView.url) && SystemClock.elapsedRealtime() - lastBridgeReportAt > BRIDGE_STALE_MS) {
                webView.evaluateJavascript(Scripts.STATE) { result ->
                    if (!isDestroyed && isAllowedYouTubeUrl(webView.url)) {
                        parsePlaybackState(result)?.let(PlayerBridge::reportPlayback)
                    }
                }
            }
            if (PlayerBridge.info.playing) savePlayback(PlayerBridge.info)
            val delay = if (started) STATE_POLL_FOREGROUND_MS else STATE_POLL_BACKGROUND_MS
            handler.postDelayed(this, delay)
        }
    }

    /** Paused in the background for a while: stop the heavy YouTube page from running. */
    private val suspendIdle = Runnable {
        if (!isDestroyed && !started && !PlayerBridge.info.playing && !suspended && !signingIn) {
            webView.onPause()
            webView.pauseTimers()
            suspended = true
            handler.removeCallbacks(pollState)
        }
    }

    /**
     * The page is on Google's sign-in. The 2-step confirmation takes the user to another app or
     * the browser, and the sign-in finishes here in the background: keep the page running, and
     * tell the user when it is done so they know to come back.
     */
    private var signingIn = false

    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    private var pendingInstallApk: File? = null

    private val notificationPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private val installPermission =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) {
            val apk = pendingInstallApk
            pendingInstallApk = null
            if (apk != null && apk.exists() &&
                (Build.VERSION.SDK_INT < Build.VERSION_CODES.O || packageManager.canRequestPackageInstalls())
            ) {
                AppUpdater.installApk(this, apk, ::requestInstallPermission)
            }
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge()
        super.onCreate(savedInstanceState)
        Diagnostics.installCrashHandler(this)
        setContentView(R.layout.activity_main)

        webView = findViewById(R.id.webView)
        powerButton = findViewById(R.id.powerButton)
        powerRing = findViewById(R.id.powerRing)
        statusText = findViewById(R.id.statusText)
        nowPlayingText = findViewById(R.id.nowPlayingText)
        progress = findViewById(R.id.progress)
        fullscreenContainer = findViewById(R.id.fullscreenContainer)

        val content = findViewById<View>(R.id.content)
        ViewCompat.setOnApplyWindowInsetsListener(content) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout() or
                    WindowInsetsCompat.Type.ime(),
            )
            view.updatePadding(left = bars.left, top = bars.top, right = bars.right, bottom = bars.bottom)
            insets
        }

        adBlock = Prefs.isAdBlockEnabled(this)
        ambient = Prefs.isAmbientEnabled(this)
        ambientStrength = Prefs.ambientStrength(this)
        networkRecovery = Prefs.isNetworkRecoveryEnabled(this)
        bgCacheTrim = Prefs.isBgCacheTrimEnabled(this)
        freshPageVideos = Prefs.freshPageVideos(this)
        rendererImportant = Prefs.isRendererImportant(this)
        stallTimeoutMs = Prefs.stallTimeoutMs(this)
        ambientIntervalMs = Prefs.ambientIntervalMs(this)
        noFeedPreview = Prefs.isNoFeedPreview(this)
        registerNetworkCallback()
        glowColors = IntArray(3) { ContextCompat.getColor(this, R.color.header_bg) }
        glowTint.colors = glowColors.copyOf()
        findViewById<View>(R.id.header).background = LayerDrawable(arrayOf(glowTint, glowFade))
        setupWebView()
        findViewById<View>(R.id.settingsButton).setOnClickListener {
            startActivity(Intent(this, SettingsActivity::class.java))
        }
        powerButton.setOnClickListener { toggle() }

        PlayerBridge.controller = this
        PlayerBridge.addListener(this)
        applyBackgroundMode(Prefs.isEnabled(this), animate = false)
        onPlaybackChanged(PlayerBridge.info)
        // Needed for the player notification on Android 13+.
        requestNotificationPermission()

        onBackPressedDispatcher.addCallback(this) {
            when {
                customView != null -> chromeClient.onHideCustomView()
                webView.canGoBack() -> webView.goBack()
                // Keep the WebView (and the music) alive instead of finishing the activity.
                this@MainActivity.enabled -> moveTaskToBack(true)
                else -> finish()
            }
        }

        schedulePoll()

        if (savedInstanceState == null || webView.restoreState(savedInstanceState) == null) {
            webView.loadUrl(urlFromIntent(intent) ?: resumeUrl() ?: HOME_URL)
        }

        AppUpdater.cleanupOldDownloads(this)
        handler.postDelayed(
            {
                if (!isDestroyed && !isFinishing) {
                    AppUpdater.checkIfDue(this) { release ->
                        if (!isDestroyed && !isFinishing && started) {
                            AppUpdater.showUpdateDialog(this, release, allowSkip = true, ::requestInstallPermission)
                        }
                    }
                }
            },
            UPDATE_CHECK_DELAY_MS,
        )
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupWebView() {
        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            loadWithOverviewMode = true
            useWideViewPort = true
            cacheMode = WebSettings.LOAD_DEFAULT
            // Without the WebView markers YouTube serves the normal mobile site
            // and Google sign-in is less likely to be refused.
            userAgentString = userAgentString
                .replace("; wv", "")
                .replace(Regex("Version/\\S+ "), "")
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(webView, true)
        webView.addJavascriptInterface(JsBridge(), "YTBG")
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            applyRendererPriority()
        }

        installPageScript()

        webView.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                if (request.isForMainFrame) trackSignIn(request.url)
                return handleExternalUrl(request.url)
            }

            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                mainFrameError = false
                pageLoadStartAt = SystemClock.elapsedRealtime()
                url?.let {
                    if (isWatchUrl(it)) lastWatchUrl = it
                    trackSignIn(Uri.parse(it))
                }
                if (injectOnPageLoad && isAllowedYouTubeUrl(url)) {
                    view.evaluateJavascript(Scripts.page(adBlock, ambient, bridgeToken), null)
                }
                // A fresh page has lost the skip segments: load them again for the next video.
                lastVideoId = null
                videosSinceLoad = 0
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                super.onReceivedError(view, request, error)
                if (!request.isForMainFrame) {
                    netErrors++
                    val host = request.url.host.orEmpty()
                    if (host.endsWith("ytimg.com") || host.endsWith("ggpht.com")) imgNetErrors++
                    lastNetError = "${error.errorCode} ${error.description} @$host"
                }
                if (request.isForMainFrame && (isWatchUrl(request.url.toString()) || lastWatchUrl != null)) {
                    mainFrameError = true
                    if (networkRecovery) recoverOnNetworkReturn = true
                }
            }

            override fun onReceivedHttpError(
                view: WebView,
                request: WebResourceRequest,
                errorResponse: WebResourceResponse,
            ) {
                super.onReceivedHttpError(view, request, errorResponse)
                httpErrors++
                lastNetError = "HTTP ${errorResponse.statusCode} @${request.url.host.orEmpty()}"
            }

            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                // Without this the whole app would crash together with the page.
                Diagnostics.note(
                    this@MainActivity,
                    getString(if (detail.didCrash()) R.string.diag_renderer_crashed else R.string.diag_renderer_killed),
                )
                if (view === webView) {
                    val now = SystemClock.elapsedRealtime()
                    consecutiveRendererCrashes = if (now - lastRendererCrashAt < RENDERER_CRASH_WINDOW_MS) {
                        consecutiveRendererCrashes + 1
                    } else {
                        1
                    }
                    lastRendererCrashAt = now
                    val delay = when (consecutiveRendererCrashes) {
                        1 -> 0L
                        2 -> 1500L
                        else -> 4000L
                    }
                    val fallbackHome = consecutiveRendererCrashes >= 3
                    handler.postDelayed(
                        {
                            if (!isDestroyed && !isFinishing && view === webView) {
                                recreateWebView(fallbackHome = fallbackHome)
                            }
                        },
                        delay,
                    )
                }
                return true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                if (pageLoadStartAt > 0L) {
                    lastPageLoadMs = SystemClock.elapsedRealtime() - pageLoadStartAt
                    pageLoadStartAt = 0L
                    Diagnostics.recordPerf(this@MainActivity, perfBase())
                }
                url?.let {
                    if (isWatchUrl(it)) lastWatchUrl = it
                    trackSignIn(Uri.parse(it))
                }
                if (isAllowedYouTubeUrl(url)) {
                    if (injectOnPageLoad) {
                        view.evaluateJavascript(Scripts.page(adBlock, ambient, bridgeToken), null)
                    }
                    view.evaluateJavascript(
                        Scripts.visible(started) +
                            Scripts.ambientStrength(ambientStrength) +
                            Scripts.networkRecovery(networkRecovery) +
                            Scripts.feedPreview(noFeedPreview) +
                            Scripts.advancedTuning(stallTimeoutMs, ambientIntervalMs),
                        null,
                    )
                }
            }

            override fun shouldInterceptRequest(view: WebView, request: WebResourceRequest): WebResourceResponse? =
                if (adBlock && AdBlock.isAd(request.url)) {
                    adBlockedCount.incrementAndGet()
                    AdBlock.emptyResponse(request)
                } else {
                    null
                }
        }

        webView.webChromeClient = chromeClient
    }

    // Kept in a field: WebView.getWebChromeClient() only exists on API 26+.
    private val chromeClient = object : WebChromeClient() {
        override fun onProgressChanged(view: WebView, newProgress: Int) {
            progress.progress = newProgress
            progress.isVisible = newProgress < 100
        }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (customView != null) {
                callback.onCustomViewHidden()
                return
            }
            customView = view
            customViewCallback = callback
            fullscreenContainer.addView(view)
            fullscreenContainer.isVisible = true
            systemBars().hide(WindowInsetsCompat.Type.systemBars())
        }

        override fun onHideCustomView() {
            val view = customView ?: return
            fullscreenContainer.removeView(view)
            fullscreenContainer.isVisible = false
            customView = null
            customViewCallback?.onCustomViewHidden()
            customViewCallback = null
            systemBars().show(WindowInsetsCompat.Type.systemBars())
        }
    }

    private fun installPageScript() {
        if (!WebViewFeature.isFeatureSupported(WebViewFeature.DOCUMENT_START_SCRIPT)) return
        pageScript?.remove()
        pageScript = WebViewCompat.addDocumentStartJavaScript(
            webView,
            Scripts.page(adBlock, ambient, bridgeToken),
            YOUTUBE_SCRIPT_ORIGINS,
        )
        injectOnPageLoad = false
    }

    /** Replaces a WebView whose renderer died, continuing where the music was. */
    private fun recreateWebView(fallbackHome: Boolean = false) {
        if (isDestroyed || isFinishing) return
        if (customView != null) chromeClient.onHideCustomView()
        val old = webView
        val parent = old.parent as? ViewGroup ?: return
        val index = parent.indexOfChild(old)
        val params = old.layoutParams
        val wasPlaying = PlayerBridge.info.playing
        val recoverUrl = if (!fallbackHome && wasPlaying) {
            lastWatchUrl?.let { withPosition(it, PlayerBridge.info.expectedPosition()) } ?: resumeUrl()
        } else {
            null
        }
        destroyWebView(old, parent)
        pageScript = null
        bridgeToken = newBridgeToken()
        injectOnPageLoad = true
        suspended = false
        lowQualityActive = false
        webView = BackgroundWebView(this).apply { id = R.id.webView }
        parent.addView(webView, index, params)
        webView.keepPlayingInBackground = enabled
        setupWebView()
        if (fallbackHome) webView.clearCache(true)
        schedulePoll()
        // Only reopen the track if it was playing: opening a video starts it.
        webView.loadUrl(recoverUrl ?: HOME_URL)
    }

    private fun destroyWebView(target: WebView, parent: ViewGroup? = target.parent as? ViewGroup) {
        target.stopLoading()
        target.removeJavascriptInterface("YTBG")
        target.webViewClient = WebViewClient()
        target.webChromeClient = null
        parent?.removeView(target)
        target.destroy()
    }

    private fun schedulePoll() {
        handler.removeCallbacks(pollState)
        if (!suspended && !isDestroyed && !isFinishing) {
            handler.post(pollState)
        }
    }

    /** The last watch page with the position, or null when the setting is off. */
    private fun resumeUrl(): String? {
        if (!Prefs.isResumeEnabled(this)) return null
        return withPosition(Prefs.lastPlaybackUrl(this) ?: return null, Prefs.lastPlaybackPosition(this))
    }

    /** [url] with its start time ("t") replaced by [positionMs]. */
    private fun withPosition(url: String, positionMs: Long): String {
        val uri = Uri.parse(url)
        val builder = uri.buildUpon().clearQuery()
        for (name in uri.queryParameterNames) {
            if (name == "t") continue
            uri.getQueryParameters(name).forEach { builder.appendQueryParameter(name, it) }
        }
        val seconds = positionMs / 1000
        if (seconds > 0) builder.appendQueryParameter("t", "${seconds}s")
        return builder.build().toString()
    }

    private fun isWatchUrl(url: String?): Boolean =
        url != null && ("/watch" in url || "/shorts/" in url)

    /**
     * Opens the current video in a new page at the same second. The old page is thrown
     * away with everything it piled up over hours of autoplay; the music pauses only for
     * the moment the new page loads. Returns false when not on a video.
     */
    private fun loadFresh(allowFallbackLastUrl: Boolean = false): Boolean {
        val currentWatch = webView.url?.takeIf(::isWatchUrl)
        val url = currentWatch ?: (if (allowFallbackLastUrl) lastWatchUrl else null) ?: return false
        freshLoadPending = false
        lastFreshLoadAt = SystemClock.elapsedRealtime()
        webView.loadUrl(withPosition(url, PlayerBridge.info.expectedPosition()))
        return true
    }

    private fun savePlayback(info: PlaybackInfo, force: Boolean = false) {
        val url = webView.url?.takeIf(::isWatchUrl) ?: lastWatchUrl
        if (url != null) lastWatchUrl = url
        if (info.videoId == null || !Prefs.isResumeEnabled(this) || url == null) return
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastSavedAt < SAVE_INTERVAL_MS) return
        lastSavedAt = now
        Prefs.saveLastPlayback(this, url, info.expectedPosition(now))
    }

    private fun loadSkipSegments(videoId: String) {
        val (on, categories) = sponsorSettings ?: return
        if (!on || !SponsorBlock.VIDEO_ID.matches(videoId)) return
        SponsorBlock.segments(videoId, categories) { segments ->
            if (!isDestroyed && !isFinishing && segments.isNotEmpty() && PlayerBridge.info.videoId == videoId) {
                webView.evaluateJavascript(Scripts.segments(videoId, segments), null)
            }
        }
    }

    /** Picks up changes made on the settings screen. */
    private fun applySettings() {
        val newAdBlock = Prefs.isAdBlockEnabled(this)
        val newAmbient = Prefs.isAmbientEnabled(this)
        if (newAdBlock != adBlock || newAmbient != ambient) {
            adBlock = newAdBlock
            ambient = newAmbient
            if (!ambient) setHeaderGlow(null)
            installPageScript()
            webView.reload()
        }
        val newStrength = Prefs.ambientStrength(this)
        if (newStrength != ambientStrength) {
            ambientStrength = newStrength
            webView.evaluateJavascript(Scripts.ambientStrength(ambientStrength), null)
            setHeaderGlow(glowSource)
        }
        val newSponsor = Prefs.isSponsorBlockEnabled(this) to Prefs.sponsorCategories(this)
        if (newSponsor != sponsorSettings) {
            sponsorSettings = newSponsor
            webView.evaluateJavascript(Scripts.segments("", emptyList()), null)
            lastVideoId = null
            PlayerBridge.info.videoId?.let { onVideoChanged(it) }
        }
        val newNetRecovery = Prefs.isNetworkRecoveryEnabled(this)
        if (newNetRecovery != networkRecovery) {
            networkRecovery = newNetRecovery
            webView.evaluateJavascript(Scripts.networkRecovery(networkRecovery), null)
            if (!networkRecovery) recoverOnNetworkReturn = false
        }
        bgCacheTrim = Prefs.isBgCacheTrimEnabled(this)
        freshPageVideos = Prefs.freshPageVideos(this)
        val newNoFeedPreview = Prefs.isNoFeedPreview(this)
        if (newNoFeedPreview != noFeedPreview) {
            noFeedPreview = newNoFeedPreview
            webView.evaluateJavascript(Scripts.feedPreview(noFeedPreview), null)
        }
        val newRendererImportant = Prefs.isRendererImportant(this)
        if (newRendererImportant != rendererImportant) {
            rendererImportant = newRendererImportant
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) applyRendererPriority()
        }
        val newStallMs = Prefs.stallTimeoutMs(this)
        val newAmbientMs = Prefs.ambientIntervalMs(this)
        if (newStallMs != stallTimeoutMs || newAmbientMs != ambientIntervalMs) {
            stallTimeoutMs = newStallMs
            ambientIntervalMs = newAmbientMs
            webView.evaluateJavascript(Scripts.advancedTuning(stallTimeoutMs, ambientIntervalMs), null)
        }
        if (Prefs.consumeForceCacheReload(this)) {
            webView.clearCache(true)
            webView.reload()
        }
    }

    private fun applyRendererPriority() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
        if (rendererImportant) {
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_IMPORTANT, false)
        } else {
            webView.setRendererPriorityPolicy(WebView.RENDERER_PRIORITY_BOUND, true)
        }
    }

    private fun onVideoChanged(videoId: String) {
        lastVideoId = videoId
        stallReloadCountForVideo = 0
        webView.url?.takeIf(::isWatchUrl)?.let { lastWatchUrl = it }
        // Never force a full page reload while the user is actively interacting in the foreground.
        videosSinceLoad++
        if (!started && (freshLoadPending || (freshPageVideos > 0 && videosSinceLoad > freshPageVideos))) {
            if (loadFresh()) return
        }
        loadSkipSegments(videoId)
        // A new video started while in the background: the track boundary hides the rebuffering.
        if (lowQualityWanted && !started) {
            webView.evaluateJavascript(Scripts.LOW_QUALITY, null)
            lowQualityActive = true
        }
    }

    private fun wake() {
        handler.removeCallbacks(suspendIdle)
        if (!suspended) return
        webView.resumeTimers()
        webView.onResume()
        suspended = false
        schedulePoll()
    }

    private fun trackSignIn(uri: Uri) {
        val host = uri.host ?: return
        if (host.startsWith("accounts.google.")) {
            signingIn = true
        } else if (signingIn && (host == "youtube.com" || host.endsWith(".youtube.com"))) {
            // Back on YouTube: signed in (accounts.youtube.com sets the session), or cancelled.
            signingIn = false
            CookieManager.getInstance().flush()
            if (!started) showSignedInNotice() else scheduleIdleSuspend()
        }
    }

    /** "Signed in, tap to return": the user is still in the app that confirmed the sign-in. */
    @SuppressLint("MissingPermission")
    private fun showSignedInNotice() {
        val notifications = NotificationManagerCompat.from(this)
        if (!notifications.areNotificationsEnabled()) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(SIGN_IN_CHANNEL, getString(R.string.signin_channel), NotificationManager.IMPORTANCE_HIGH),
            )
        }
        val open = PendingIntent.getActivity(
            this,
            SIGN_IN_NOTIFICATION_ID,
            Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        notifications.notify(
            SIGN_IN_NOTIFICATION_ID,
            NotificationCompat.Builder(this, SIGN_IN_CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setColor(ContextCompat.getColor(this, R.color.power_on))
                .setContentTitle(getString(R.string.signin_done_title))
                .setContentText(getString(R.string.signin_done_text))
                .setContentIntent(open)
                .setAutoCancel(true)
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_STATUS)
                .build(),
        )
    }

    private fun scheduleIdleSuspend() {
        handler.removeCallbacks(suspendIdle)
        if (!started && !PlayerBridge.info.playing) handler.postDelayed(suspendIdle, IDLE_SUSPEND_MS)
    }

    private fun systemBars(): WindowInsetsControllerCompat =
        WindowCompat.getInsetsController(window, window.decorView).apply {
            systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
        }

    /** Returns true when the URL must not be opened inside the WebView. */
    private fun handleExternalUrl(uri: Uri): Boolean {
        val scheme = uri.scheme ?: return true
        if (scheme != "http" && scheme != "https") {
            // intent://, vnd.youtube:// and friends would hand the video to the official app.
            return true
        }
        val host = uri.host ?: return false
        if (INTERNAL_HOSTS.any { host == it || host.endsWith(".$it") }) return false
        // Google sign-in may go through a country domain: google.com.ua, google.by, google.kz...
        if (GOOGLE_COUNTRY_HOST.matches(host)) return false
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri))
        } catch (e: ActivityNotFoundException) {
            // No browser installed: just stay on the page.
        }
        return true
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        urlFromIntent(intent)?.let {
            wake()
            webView.loadUrl(it)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        lastHeaderBase = 0
        setHeaderGlow(glowSource)
    }

    private fun urlFromIntent(intent: Intent?): String? = when (intent?.action) {
        Intent.ACTION_VIEW -> validateYouTubeIntentUrl(intent.dataString)
        Intent.ACTION_SEND -> intent.getStringExtra(Intent.EXTRA_TEXT)?.let { text ->
            HTTPS_URL_REGEX.findAll(text)
                .mapNotNull { validateYouTubeIntentUrl(it.value.trimEnd('.', ',', ';', ')', ']', '"', '\'')) }
                .firstOrNull()
        }
        else -> null
    }

    private fun toggle() {
        val newState = !enabled
        Prefs.setEnabled(this, newState)
        applyBackgroundMode(newState, animate = true)
        Tiles.refresh(this)
        powerButton.animate().scaleX(0.9f).scaleY(0.9f).setDuration(90).withEndAction {
            powerButton.animate().scaleX(1f).scaleY(1f).setDuration(140).start()
        }.start()
    }

    private fun requestNotificationPermission() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun requestInstallPermission(apkFile: File) {
        pendingInstallApk = apkFile
        try {
            installPermission.launch(AppUpdater.unknownSourcesIntent(this))
        } catch (e: ActivityNotFoundException) {
            pendingInstallApk = null
        }
    }

    private fun applyBackgroundMode(on: Boolean, animate: Boolean) {
        enabled = on
        webView.keepPlayingInBackground = on
        statusText.setText(if (on) R.string.mode_on else R.string.mode_off)

        val target = ContextCompat.getColor(this, if (on) R.color.power_on else R.color.power_off)
        colorAnimator?.cancel()
        if (animate && started) {
            val from = powerButton.backgroundTintList?.defaultColor ?: target
            colorAnimator = ValueAnimator.ofObject(ArgbEvaluator(), from, target).apply {
                duration = 250
                addUpdateListener {
                    powerButton.backgroundTintList = ColorStateList.valueOf(it.animatedValue as Int)
                }
                start()
            }
        } else {
            powerButton.backgroundTintList = ColorStateList.valueOf(target)
        }

        ringAnimator?.cancel()
        ringAnimator = null
        powerRing.alpha = 0f
        if (on) {
            ringAnimator = ObjectAnimator.ofPropertyValuesHolder(
                powerRing,
                PropertyValuesHolder.ofFloat(View.SCALE_X, 1f, 1.4f),
                PropertyValuesHolder.ofFloat(View.SCALE_Y, 1f, 1.4f),
                PropertyValuesHolder.ofFloat(View.ALPHA, 0.7f, 0f),
            ).apply {
                duration = 1400
                repeatCount = ValueAnimator.INFINITE
                if (started) start()
            }
        }
    }

    override fun onStart() {
        super.onStart()
        started = true
        handler.removeCallbacks(trimBackgroundCache)
        NotificationManagerCompat.from(this).cancel(SIGN_IN_NOTIFICATION_ID)
        wake()
        webView.onResume()
        webView.evaluateJavascript(Scripts.visible(true), null)
        lowQualityWanted = false
        if (lowQualityActive) {
            webView.evaluateJavascript(Scripts.RESTORE_QUALITY, null)
            lowQualityActive = false
        }
        if (enabled) {
            ringAnimator?.let { anim ->
                when {
                    anim.isPaused -> anim.resume()
                    !anim.isRunning -> anim.start()
                }
            }
        }
        setHeaderGlow(glowSource)
        schedulePoll()
    }

    override fun onResume() {
        super.onResume()
        applySettings()
        // A start refused while the app was in the background is retried here.
        if (PlayerBridge.info.playing && !PlaybackService.isShowing) PlaybackService.start(this)
    }

    override fun onPause() {
        // Start the foreground service while still in the foreground only when actively playing,
        // so paused /watch pages never hold an unnecessary mediaPlayback FGS on Android 14/15/16.
        if (enabled && !isFinishing && !PlaybackService.isShowing && PlayerBridge.info.playing) {
            PlaybackService.start(this)
        }
        super.onPause()
    }

    override fun onStop() {
        started = false
        ringAnimator?.pause()
        glowAnimator?.cancel()
        // Written first, so a page that never answers is visible in the crash log too.
        Diagnostics.recordPerf(this, "${perfBase()}, js=no reply")
        webView.evaluateJavascript(Scripts.PERF) { res ->
            if (isDestroyed) return@evaluateJavascript
            val js = try {
                JSONArray("[${res ?: "null"}]").optString(0, "null")
            } catch (_: JSONException) {
                res ?: "null"
            }
            Diagnostics.recordPerf(this, "${perfBase()}, $js")
        }
        webView.evaluateJavascript(Scripts.visible(false), null)
        savePlayback(PlayerBridge.info, force = true)
        ioExecutor.execute {
            try {
                CookieManager.getInstance().flush()
            } catch (_: Exception) {
            }
        }
        if (!enabled) {
            pauseInBackground()
        } else {
            // Also when the screen turns off: the activity stops then too.
            lowQualityWanted = Prefs.isLowQualityInBackground(this)
            handler.removeCallbacks(trimBackgroundCache)
            if (bgCacheTrim) handler.postDelayed(trimBackgroundCache, BG_CACHE_TRIM_DELAY_MS)
        }
        Diagnostics.recordSnapshot(this, "onStop", started = false, playing = PlayerBridge.info.playing)
        scheduleIdleSuspend()
        super.onStop()
    }

    private fun pauseInBackground() {
        PlayerBridge.pause()
        webView.onPause()
    }

    private fun perfBase(): String =
        "load=${lastPageLoadMs}ms, prog=${progress.progress}%, adBlk=${adBlockedCount.get()}, " +
            "trims=$bgCacheTrimCount, netErr=$netErrors (img $imgNetErrors), http=$httpErrors" +
            (lastNetError?.let { " [last: $it]" } ?: "")

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onTrimMemory(level: Int) {
        super.onTrimMemory(level)
        if (level == TRIM_MEMORY_UI_HIDDEN) return
        // Never wipe RAM cache on routine TRIM_MEMORY_BACKGROUND (40), which Huawei fires on every app switch.
        // Only trim on genuine memory pressure (>= TRIM_MEMORY_MODERATE) while in the background.
        var cacheCleared = false
        if (!started && bgCacheTrim && level >= TRIM_MEMORY_MODERATE) {
            webView.clearCache(false)
            bgCacheTrimCount++
            cacheCleared = true
        }
        Diagnostics.recordSnapshot(this, "trim($level)", started = started, playing = PlayerBridge.info.playing)
        val severe = level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_MODERATE
        if (!severe) return
        savePlayback(PlayerBridge.info, force = true)
        val critical = level == TRIM_MEMORY_RUNNING_CRITICAL || level >= TRIM_MEMORY_COMPLETE
        if (critical && !cacheCleared) {
            webView.clearCache(false)
            bgCacheTrimCount++
        }
        val now = critical && !started && PlayerBridge.info.playing &&
            SystemClock.elapsedRealtime() - lastFreshLoadAt > FRESH_LOAD_INTERVAL_MS && loadFresh()
        if (!now) {
            freshLoadPending = true
            // Paused in the background: no need to wait the usual minute to put the page to sleep.
            if (!started && !PlayerBridge.info.playing) {
                handler.removeCallbacks(suspendIdle)
                suspendIdle.run()
            }
        }
        Diagnostics.note(
            this,
            getString(if (now) R.string.diag_low_memory_reloaded else R.string.diag_low_memory_pending, level) +
                " (${Diagnostics.currentRssMb()}MB)",
        )
    }

    private fun registerNetworkCallback() {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        try {
            cm.registerDefaultNetworkCallback(networkCallback)
            networkCallbackRegistered = true
            networkOffline = !hasInternet()
        } catch (e: Exception) {
            // Some OEM builds throw SecurityException when registering a default callback.
        }
    }

    private fun unregisterNetworkCallback() {
        if (!networkCallbackRegistered) return
        networkCallbackRegistered = false
        val cm = getSystemService(ConnectivityManager::class.java) ?: return
        try {
            cm.unregisterNetworkCallback(networkCallback)
        } catch (e: Exception) {
        }
    }

    private fun hasInternet(): Boolean {
        val cm = getSystemService(ConnectivityManager::class.java) ?: return true
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) return false
        // VPN transports (e.g. Happ/sing-box) may omit NET_CAPABILITY_VALIDATED while online.
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) ||
            !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)
    }

    private fun onNetworkStateChanged() {
        if (isDestroyed || isFinishing) return
        val online = hasInternet()
        if (!online) {
            if (!networkOffline) {
                networkOffline = true
                if (PlayerBridge.info.playing) recoverOnNetworkReturn = true
            }
            return
        }
        if (networkOffline) {
            networkOffline = false
            if (networkRecovery && (recoverOnNetworkReturn || mainFrameError || PlayerBridge.info.playing)) {
                recoverOnNetworkReturn = false
                handler.postDelayed({ triggerNetworkRecovery() }, NETWORK_SETTLE_DELAY_MS)
            }
        }
    }

    private fun triggerNetworkRecovery() {
        if (isDestroyed || isFinishing || !networkRecovery || !hasInternet()) return
        val brokenPage = mainFrameError || webView.url?.startsWith("chrome-error://") == true
        if (brokenPage) {
            mainFrameError = false
            wake()
            if (loadFresh(allowFallbackLastUrl = true)) {
                Diagnostics.note(this, getString(R.string.diag_network_recovered))
            }
            return
        }
        if (isWatchUrl(webView.url)) {
            wake()
            webView.evaluateJavascript(Scripts.RECOVER_NETWORK, null)
            Diagnostics.note(this, getString(R.string.diag_network_recovered))
        }
    }

    private fun handlePlaybackStalled(reason: String) {
        if (isDestroyed || isFinishing || !networkRecovery) return
        if (!hasInternet()) {
            recoverOnNetworkReturn = true
            return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastStallReloadAt < STALL_RELOAD_COOLDOWN_MS) return
        if (stallReloadCountForVideo >= MAX_STALL_RELOADS_PER_VIDEO) return
        lastStallReloadAt = now
        stallReloadCountForVideo++
        wake()
        if (loadFresh()) {
            Diagnostics.note(this, getString(R.string.diag_stalled_reloaded, reason))
        }
    }

    override fun onDestroy() {
        Diagnostics.note(this, getString(if (isFinishing) R.string.diag_closed_user else R.string.diag_closed_system))
        unregisterNetworkCallback()
        handler.removeCallbacksAndMessages(null)
        PlayerBridge.removeListener(this)
        if (PlayerBridge.controller === this) PlayerBridge.controller = null
        PlaybackService.stop(this)
        if (customView != null) chromeClient.onHideCustomView()
        ringAnimator?.cancel()
        colorAnimator?.cancel()
        glowAnimator?.cancel()
        ioExecutor.shutdown()
        CookieManager.getInstance().flush()
        destroyWebView(webView)
        super.onDestroy()
    }

    // PlayerBridge.Controller

    override fun play() {
        if (isDestroyed || isFinishing) return
        wake()
        webView.evaluateJavascript(Scripts.PLAY, null)
    }

    override fun pause() {
        if (isDestroyed || isFinishing) return
        recoverOnNetworkReturn = false
        wake()
        webView.evaluateJavascript(Scripts.PAUSE, null)
    }

    override fun next() {
        if (isDestroyed || isFinishing) return
        wake()
        webView.evaluateJavascript(Scripts.NEXT, null)
    }

    override fun previous() {
        if (isDestroyed || isFinishing) return
        wake()
        webView.evaluateJavascript(Scripts.PREVIOUS, null)
    }

    // PlayerBridge.Listener

    override fun seekTo(positionMs: Long) {
        if (isDestroyed || isFinishing) return
        wake()
        webView.evaluateJavascript(Scripts.seekTo(positionMs), null)
    }

    override fun onPlaybackChanged(info: PlaybackInfo) {
        // The mobile site's page title is just "YouTube": not worth showing.
        val title = info.title?.takeUnless { it == "YouTube" }
        nowPlayingText.isVisible = title != null
        nowPlayingText.text = title?.let { getString(R.string.now_playing, it) }
        if (info.videoId != null && info.videoId != lastVideoId) onVideoChanged(info.videoId)
        if (!info.playing) {
            savePlayback(info, force = true)
            scheduleIdleSuspend()
        }
        // The player notification appears as soon as something plays, like in Spotify.
        if (info.playing && !PlaybackService.isShowing) PlaybackService.start(this)
    }

    override fun onBackgroundModeChanged(enabled: Boolean) {
        applyBackgroundMode(enabled, animate = true)
        if (!enabled && !started) pauseInBackground()
    }

    /** Tints the header with [colors] (left, middle, right of the video's top), or back to plain for null. */
    private fun setHeaderGlow(colors: IntArray?) {
        glowSource = colors
        if (!started) return
        val base = ContextCompat.getColor(this, R.color.header_bg)
        if (base != lastHeaderBase) {
            lastHeaderBase = base
            val clear = base and 0x00FFFFFF
            // Plain at the very top, full glow over the lower half.
            glowFade.colors = intArrayOf(base, clear, clear)
        }
        val night = (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
        val target = IntArray(3) { i ->
            if (colors == null || !night || !ambient) base else ColorUtils.blendARGB(base, colors[i], ambientStrength)
        }
        if (target.contentEquals(glowColors)) return
        val from = glowColors.copyOf()
        glowAnimator?.cancel()
        glowAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 500
            addUpdateListener {
                for (i in 0..2) glowColors[i] = ColorUtils.blendARGB(from[i], target[i], it.animatedFraction)
                glowTint.colors = glowColors.copyOf()
            }
            start()
        }
    }

    private fun isValidBridgeToken(token: String?): Boolean {
        if (token.isNullOrEmpty()) return false
        return MessageDigest.isEqual(
            token.toByteArray(Charsets.UTF_8),
            bridgeToken.toByteArray(Charsets.UTF_8),
        )
    }

    private inner class JsBridge {
        @JavascriptInterface
        fun onState(token: String?, json: String) {
            if (!isValidBridgeToken(token)) return
            handler.post {
                if (isDestroyed || isFinishing || !isAllowedYouTubeUrl(webView.url)) return@post
                lastBridgeReportAt = SystemClock.elapsedRealtime()
                parsePlaybackState(json)?.let(PlayerBridge::reportPlayback)
            }
        }

        /** "#rrggbb,#rrggbb,#rrggbb": left, middle and right of the top of the video; "" for no glow. */
        @JavascriptInterface
        fun onAmbient(token: String?, colors: String) {
            if (!isValidBridgeToken(token)) return
            val parsed = try {
                colors.split(',').map { Color.parseColor(it.trim()) }.takeIf { it.size == 3 }?.toIntArray()
            } catch (e: IllegalArgumentException) {
                null
            }
            handler.post {
                if (!isDestroyed && !isFinishing && isAllowedYouTubeUrl(webView.url)) setHeaderGlow(parsed)
            }
        }

        /** Called by the JS Network Watchdog when buffer nudging failed and a fresh load is needed. */
        @JavascriptInterface
        fun onPlaybackStalled(token: String?, reason: String) {
            if (!isValidBridgeToken(token)) return
            val safeReason = reason.take(32)
            handler.post {
                if (!isDestroyed && !isFinishing && isAllowedYouTubeUrl(webView.url)) {
                    handlePlaybackStalled(safeReason)
                }
            }
        }
    }

    companion object {
        private const val HOME_URL = "https://m.youtube.com/"
        private const val SIGN_IN_CHANNEL = "sign_in"

        /** The player notification uses 1. */
        private const val SIGN_IN_NOTIFICATION_ID = 2
        private const val STATE_POLL_FOREGROUND_MS = 5_000L
        private const val STATE_POLL_BACKGROUND_MS = 15_000L
        private const val BRIDGE_STALE_MS = 18_000L
        private const val SAVE_INTERVAL_MS = 15_000L
        private const val IDLE_SUSPEND_MS = 60_000L

        /** In the background the page is replaced by a fresh one after this many videos. */
        private const val FRESH_PAGE_VIDEOS = 6

        /** Wait 5 min in background before checking RSS to trim cache, so app switching stays instant. */
        private const val BG_CACHE_TRIM_DELAY_MS = 5 * 60_000L

        /** Skip the delayed background cache trim unless RSS is actually approaching Huawei's kill threshold. */
        private const val BG_CACHE_TRIM_MIN_RSS_MB = 260

        /** Repeated "memory critical" signals reload the page at most this often. */
        private const val FRESH_LOAD_INTERVAL_MS = 2 * 60_000L

        /** Consecutive renderer crashes within this window trigger backoff and cache clear. */
        private const val RENDERER_CRASH_WINDOW_MS = 60_000L

        /** Delay initial background update check so first WebView load stays unobstructed. */
        private const val UPDATE_CHECK_DELAY_MS = 2_500L

        /** Wait briefly after connectivity returns so DNS/routing settles after leaving a tunnel. */
        private const val NETWORK_SETTLE_DELAY_MS = 1_200L

        /** Guardrails against reload storms on persistently flaky connections. */
        private const val STALL_RELOAD_COOLDOWN_MS = 25_000L
        private const val MAX_STALL_RELOADS_PER_VIDEO = 3

        /** Parses the array built by the page script's state(); null when there is no player. */
        private fun parsePlaybackState(json: String?): PlaybackInfo? {
            val state = try {
                JSONArray(json ?: return null)
            } catch (e: JSONException) {
                return null
            }
            return PlaybackInfo(
                playing = state.optBoolean(0),
                title = state.optString(1).ifBlank { null },
                artist = state.optString(2).ifBlank { null },
                artworkUrl = state.optString(3).ifBlank { null },
                positionMs = state.optLong(4),
                durationMs = state.optLong(5),
                videoId = state.optString(6).ifBlank { null },
                updatedAt = SystemClock.elapsedRealtime(),
            )
        }

        private val HTTPS_URL_REGEX = Regex("https://\\S+")
        private val GOOGLE_COUNTRY_HOST = Regex("(.+\\.)?google(\\.com?)?\\.[a-z]{2,3}")

        private val YOUTUBE_HOSTS = setOf(
            "youtube.com",
            "youtu.be",
            "youtube-nocookie.com",
        )

        private val YOUTUBE_SCRIPT_ORIGINS = setOf(
            "https://youtube.com",
            "https://*.youtube.com",
            "https://youtu.be",
            "https://*.youtu.be",
            "https://*.youtube-nocookie.com",
        )

        private fun newBridgeToken(): String {
            val bytes = ByteArray(16)
            SecureRandom().nextBytes(bytes)
            return bytes.joinToString("") { "%02x".format(Locale.ROOT, it) }
        }

        private fun isAllowedYouTubeUri(uri: Uri?): Boolean {
            if (uri == null) return false
            if (!uri.scheme.equals("https", ignoreCase = true)) return false
            if (!uri.encodedUserInfo.isNullOrEmpty()) return false
            if (uri.port != -1 && uri.port != 443) return false
            val host = uri.host?.lowercase(Locale.ROOT) ?: return false
            return YOUTUBE_HOSTS.any { host == it || host.endsWith(".$it") }
        }

        private fun validateYouTubeIntentUrl(raw: String?): String? {
            if (raw.isNullOrBlank()) return null
            val trimmed = raw.trim()
            if ('\\' in trimmed) return null
            val uri = try {
                Uri.parse(trimmed)
            } catch (_: Exception) {
                return null
            }
            return if (isAllowedYouTubeUri(uri)) uri.toString() else null
        }

        private fun isAllowedYouTubeUrl(raw: String?): Boolean = validateYouTubeIntentUrl(raw) != null

        private val INTERNAL_HOSTS = listOf(
            "youtube.com",
            "youtu.be",
            "youtube-nocookie.com",
            "ytimg.com",
            "ggpht.com",
            "googlevideo.com",
            "google.com",
            "google.ru",
            "gstatic.com",
            "googleusercontent.com",
            "googleapis.com",
        )
    }
}
