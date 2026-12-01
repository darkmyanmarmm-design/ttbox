package com.example.tiktoktv

import android.annotation.SuppressLint
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Choreographer
import android.view.InputDevice
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.PermissionRequest
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import kotlin.math.abs

/**
 * TikTok for Android TV / TV boxes.
 *
 * Two remote-control modes:
 *  - VIDEO mode  : D-pad drives the TikTok feed (next/prev, play/pause, mute, like).
 *  - CURSOR mode : D-pad drives a virtual mouse that injects real touch events.
 *
 * Toggle modes with MENU, INFO, or a long-press on OK / DPAD_CENTER.
 */
class MainActivity : AppCompatActivity() {

    // ---------------------------------------------------------------- views
    private lateinit var root: FrameLayout
    private lateinit var webView: WebView
    private lateinit var loadingOverlay: View
    private lateinit var loadingText: TextView
    private lateinit var modeBadge: TextView
    private lateinit var statusText: TextView
    private lateinit var cursorView: ImageView

    private val handler = Handler(Looper.getMainLooper())
    private var density = 1f

    // ---------------------------------------------------------------- state
    private var cursorMode = false
    private var cursorX = 0f
    private var cursorY = 0f

    private var overlayHidden = false
    private var lastBackPressTime = 0L
    private var lastStepTime = 0L

    @Volatile
    private var textInputFocused = false

    // OK / DPAD_CENTER long-press tracking
    private var selectDown = false
    private var selectLongHandled = false

    // Cursor movement (frame driven for smoothness + acceleration)
    private val heldKeys = mutableSetOf<Int>()
    private var holdStartNs = 0L
    private var lastFrameNs = 0L
    private var loopRunning = false
    private var scrollAccum = 0f
    private var lastScrollSend = 0L

    // Fullscreen video support
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null

    // ------------------------------------------------------------ lifecycle
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        density = resources.displayMetrics.density

        root = findViewById(R.id.root)
        webView = findViewById(R.id.webView)
        loadingOverlay = findViewById(R.id.loadingOverlay)
        loadingText = findViewById(R.id.loadingText)
        modeBadge = findViewById(R.id.modeBadge)
        statusText = findViewById(R.id.statusText)
        cursorView = findViewById(R.id.cursorView)

        enterImmersive()
        setupWebView()
        setupBackHandling()

        cursorView.pivotX = CURSOR_HOTSPOT_DP * density
        cursorView.pivotY = CURSOR_HOTSPOT_DP * density
        root.post {
            cursorX = root.width / 2f
            cursorY = root.height / 2f
            updateCursorView()
        }

        val restored = savedInstanceState?.let { webView.restoreState(it) } != null
        if (!restored) webView.loadUrl(HOME_URL)

        // Fail-safe: never leave the loading overlay up forever.
        handler.postDelayed({ hideLoadingOverlay() }, OVERLAY_FAILSAFE_MS)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        webView.saveState(outState)
    }

    override fun onResume() {
        super.onResume()
        webView.onResume()
        webView.resumeTimers()
        enterImmersive()
    }

    override fun onPause() {
        heldKeys.clear()
        webView.onPause()
        CookieManager.getInstance().flush()
        super.onPause()
    }

    override fun onStop() {
        CookieManager.getInstance().flush()
        super.onStop()
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) enterImmersive() else heldKeys.clear()
    }

    override fun onDestroy() {
        handler.removeCallbacksAndMessages(null)
        Choreographer.getInstance().removeFrameCallback(frameCallback)
        hideCustomView()
        (webView.parent as? ViewGroup)?.removeView(webView)
        webView.stopLoading()
        webView.destroy()
        super.onDestroy()
    }

    private fun enterImmersive() {
        val controller = WindowInsetsControllerCompat(window, window.decorView)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior =
            WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    // -------------------------------------------------------------- WebView
    @SuppressLint("SetJavaScriptEnabled")
    @Suppress("DEPRECATION")
    private fun setupWebView() {
        if (applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0) {
            WebView.setWebContentsDebuggingEnabled(true)
        }

        webView.setBackgroundColor(Color.BLACK)
        webView.setLayerType(View.LAYER_TYPE_HARDWARE, null)
        webView.isFocusable = true
        webView.isFocusableInTouchMode = true
        webView.isVerticalScrollBarEnabled = false
        webView.isHorizontalScrollBarEnabled = false
        webView.overScrollMode = View.OVER_SCROLL_NEVER

        webView.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            databaseEnabled = true
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            mediaPlaybackRequiresUserGesture = false
            userAgentString = DESKTOP_USER_AGENT
            useWideViewPort = true
            loadWithOverviewMode = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            setSupportZoom(false)
            builtInZoomControls = false
            displayZoomControls = false
            textZoom = 100
            cacheMode = WebSettings.LOAD_DEFAULT
            allowFileAccess = false
            allowContentAccess = false
            loadsImagesAutomatically = true
        }

        // Persistent cookies => login survives app restarts.
        CookieManager.getInstance().apply {
            setAcceptCookie(true)
            setAcceptThirdPartyCookies(webView, true)
        }

        webView.addJavascriptInterface(TvBridge(), "TVBridge")
        webView.webViewClient = TvWebViewClient()
        webView.webChromeClient = TvWebChromeClient()
    }

    /** Receives text-field focus changes from the page so we never steal typing keys. */
    private inner class TvBridge {
        @JavascriptInterface
        fun onTextFocus(focused: Boolean) {
            textInputFocused = focused
        }
    }

    private inner class TvWebViewClient : WebViewClient() {

        override fun shouldOverrideUrlLoading(
            view: WebView,
            request: WebResourceRequest
        ): Boolean {
            // Keep http(s) inside the WebView; block app deep-links (intent://, snssdk://, tiktok://...)
            val scheme = request.url.scheme?.lowercase()
            return !(scheme == "http" || scheme == "https")
        }

        override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
            textInputFocused = false
        }

        override fun onPageFinished(view: WebView, url: String?) {
            injectScripts()
            CookieManager.getInstance().flush()
            handler.postDelayed({ hideLoadingOverlay() }, 400)
        }

        override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) {
            // TikTok is a SPA: re-assert CSS/helpers after client-side navigation (idempotent).
            injectScripts()
        }

        override fun onReceivedError(
            view: WebView,
            request: WebResourceRequest,
            error: WebResourceError
        ) {
            if (!request.isForMainFrame) return
            val failing = JSONObject.quote(request.url.toString())
            val html = "<html><body style='background:#000;color:#fff;font-family:sans-serif;" +
                "display:flex;align-items:center;justify-content:center;height:100vh;" +
                "margin:0;text-align:center'><div><h1>No connection</h1>" +
                "<p>Can't reach TikTok. Retrying automatically…</p></div>" +
                "<script>setTimeout(function(){location.replace($failing);},8000);</script>" +
                "</body></html>"
            view.loadDataWithBaseURL(
                request.url.toString(), html, "text/html", "utf-8", request.url.toString()
            )
            hideLoadingOverlay()
        }

        override fun onRenderProcessGone(
            view: WebView,
            detail: RenderProcessGoneDetail
        ): Boolean {
            // The renderer died (usually out of memory). Rebuild the activity cleanly.
            handler.post { recreate() }
            return true
        }
    }

    private inner class TvWebChromeClient : WebChromeClient() {

        override fun onProgressChanged(view: WebView, newProgress: Int) {
            if (!overlayHidden) {
                loadingText.text = getString(R.string.loading).replace("…", " $newProgress%")
            }
        }

        override fun onShowCustomView(view: View, callback: CustomViewCallback) {
            if (customView != null) {
                callback.onCustomViewHidden()
                return
            }
            customView = view
            customViewCallback = callback
            view.setBackgroundColor(Color.BLACK)
            root.addView(
                view,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.MATCH_PARENT
                )
            )
            webView.visibility = View.INVISIBLE
            bringOverlaysToFront()
        }

        override fun onHideCustomView() {
            hideCustomView()
        }

        override fun getDefaultVideoPoster(): Bitmap? =
            Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888)

        override fun onPermissionRequest(request: PermissionRequest) {
            request.deny() // No camera / microphone on the TV app.
        }
    }

    private fun hideCustomView() {
        val view = customView ?: return
        root.removeView(view)
        customView = null
        customViewCallback?.onCustomViewHidden()
        customViewCallback = null
        webView.visibility = View.VISIBLE
        webView.requestFocus()
    }

    private fun bringOverlaysToFront() {
        loadingOverlay.bringToFront()
        modeBadge.bringToFront()
        statusText.bringToFront()
        cursorView.bringToFront()
    }

    private fun hideLoadingOverlay() {
        if (overlayHidden) return
        overlayHidden = true
        loadingOverlay.animate()
            .alpha(0f)
            .setDuration(350)
            .withEndAction { loadingOverlay.visibility = View.GONE }
            .start()
    }

    // --------------------------------------------------- script injection
    private fun injectScripts() {
        webView.evaluateJavascript(INJECTION_SCRIPT, null)
    }

    /** Calls a method on window.__tv and returns its string result on the main thread. */
    private fun runTv(call: String, onResult: (String) -> Unit) {
        val js = "(function(){try{return window.__tv?String(window.__tv.$call):'nohelper';}" +
            "catch(e){return 'err';}})()"
        webView.evaluateJavascript(js) { raw ->
            onResult(raw?.trim('"') ?: "")
        }
    }

    // ------------------------------------------------------------ back key
    private fun setupBackHandling() {
        onBackPressedDispatcher.addCallback(this, object : OnBackPressedCallback(true) {
            override fun handleOnBackPressed() {
                if (customView != null) {
                    hideCustomView()
                    return
                }
                if (webView.canGoBack()) {
                    webView.goBack()
                    return
                }
                val now = SystemClock.elapsedRealtime()
                if (now - lastBackPressTime < BACK_EXIT_WINDOW_MS) {
                    finish()
                } else {
                    lastBackPressTime = now
                    Toast.makeText(
                        this@MainActivity, R.string.press_back_again, Toast.LENGTH_SHORT
                    ).show()
                }
            }
        })
    }

    // ------------------------------------------------------- key dispatch
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        val isDown = event.action == KeyEvent.ACTION_DOWN

        // Mode toggle keys always work.
        if (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_INFO) {
            if (isDown && event.repeatCount == 0) toggleMode()
            return true
        }

        // Let a focused text field (search / comments) receive typing in Video mode.
        if (textInputFocused && !cursorMode) return super.dispatchKeyEvent(event)

        return when (code) {
            KeyEvent.KEYCODE_DPAD_UP,
            KeyEvent.KEYCODE_DPAD_DOWN,
            KeyEvent.KEYCODE_DPAD_LEFT,
            KeyEvent.KEYCODE_DPAD_RIGHT ->
                if (cursorMode) handleCursorDirection(event) else handleVideoDirection(event)

            KeyEvent.KEYCODE_DPAD_CENTER,
            KeyEvent.KEYCODE_ENTER,
            KeyEvent.KEYCODE_NUMPAD_ENTER,
            KeyEvent.KEYCODE_BUTTON_A -> {
                // A real keyboard's Enter should submit the focused text field.
                val fromKeyboard = event.device?.keyboardType == InputDevice.KEYBOARD_TYPE_ALPHABETIC
                if (textInputFocused && fromKeyboard &&
                    (code == KeyEvent.KEYCODE_ENTER || code == KeyEvent.KEYCODE_NUMPAD_ENTER)
                ) {
                    super.dispatchKeyEvent(event)
                } else {
                    handleSelect(event)
                }
            }

            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_MEDIA_PLAY,
            KeyEvent.KEYCODE_MEDIA_PAUSE -> {
                if (isDown && event.repeatCount == 0) togglePlayPause()
                true
            }

            else -> super.dispatchKeyEvent(event)
        }
    }

    // ------------------------------------------------------- Video mode
    private fun handleVideoDirection(event: KeyEvent): Boolean {
        if (event.action != KeyEvent.ACTION_DOWN || event.repeatCount != 0) return true
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_DOWN -> stepVideo(1)
            KeyEvent.KEYCODE_DPAD_UP -> stepVideo(-1)
            KeyEvent.KEYCODE_DPAD_LEFT -> toggleMute()
            KeyEvent.KEYCODE_DPAD_RIGHT -> likeVideo()
        }
        return true
    }

    private fun stepVideo(direction: Int) {
        val now = SystemClock.uptimeMillis()
        if (now - lastStepTime < STEP_COOLDOWN_MS) return
        lastStepTime = now
        runTv("step($direction)") { if (it == "nohelper") onPageNotReady() }
    }

    private fun togglePlayPause() {
        runTv("togglePlay()") { result ->
            when (result) {
                "playing" -> showStatus("▶  Playing")
                "paused" -> showStatus("❚❚  Paused")
                "none" -> showStatus("No video on screen")
                else -> onPageNotReady()
            }
        }
    }

    private fun toggleMute() {
        runTv("toggleMute()") { result ->
            when (result) {
                "muted" -> showStatus("Muted")
                "unmuted" -> showStatus("Sound on")
                else -> onPageNotReady()
            }
        }
    }

    private fun likeVideo() {
        runTv("like()") { result ->
            when (result) {
                "liked" -> showStatus("♥  Liked")
                "unliked" -> showStatus("♡  Like removed")
                "key" -> showStatus("♥  Like sent")
                else -> onPageNotReady()
            }
        }
    }

    private fun onPageNotReady() {
        injectScripts()
        showStatus("Page still loading…")
    }

    // ----------------------------------------------- OK / CENTER handling
    private val longPressRunnable = Runnable {
        if (selectDown) {
            selectLongHandled = true
            toggleMode()
        }
    }

    private fun handleSelect(event: KeyEvent): Boolean {
        when (event.action) {
            KeyEvent.ACTION_DOWN -> {
                if (event.repeatCount == 0) {
                    selectDown = true
                    selectLongHandled = false
                    handler.postDelayed(longPressRunnable, LONG_PRESS_MS)
                }
            }
            KeyEvent.ACTION_UP -> {
                handler.removeCallbacks(longPressRunnable)
                if (selectDown && !selectLongHandled) {
                    if (cursorMode) performCursorClick() else togglePlayPause()
                }
                selectDown = false
            }
        }
        return true
    }

    // ------------------------------------------------------- Cursor mode
    private fun toggleMode() = setCursorMode(!cursorMode)

    private fun setCursorMode(enabled: Boolean) {
        cursorMode = enabled
        heldKeys.clear()
        if (enabled) {
            cursorView.visibility = View.VISIBLE
            cursorView.bringToFront()
            updateCursorView()
            webView.requestFocus()
            showModeBadge(
                "CURSOR MODE\nD-pad: move  •  OK: click\nMENU / hold OK: video mode"
            )
        } else {
            cursorView.visibility = View.GONE
            showModeBadge(
                "VIDEO MODE\n▲▼ prev/next  •  OK: play/pause\n◀ mute  •  ▶ like  •  MENU: cursor"
            )
        }
    }

    private fun handleCursorDirection(event: KeyEvent): Boolean {
        val code = event.keyCode
        when (event.action) {
            KeyEvent.ACTION_DOWN -> if (event.repeatCount == 0) {
                if (heldKeys.isEmpty()) {
                    holdStartNs = System.nanoTime()
                    lastFrameNs = holdStartNs
                }
                heldKeys.add(code)
                // Immediate small nudge so a quick tap always moves a little.
                val nudge = CURSOR_NUDGE_DP * density
                when (code) {
                    KeyEvent.KEYCODE_DPAD_LEFT -> moveCursor(-nudge, 0f)
                    KeyEvent.KEYCODE_DPAD_RIGHT -> moveCursor(nudge, 0f)
                    KeyEvent.KEYCODE_DPAD_UP -> moveCursor(0f, -nudge)
                    KeyEvent.KEYCODE_DPAD_DOWN -> moveCursor(0f, nudge)
                }
                startCursorLoop()
            }
            KeyEvent.ACTION_UP -> heldKeys.remove(code)
        }
        return true
    }

    private fun startCursorLoop() {
        if (loopRunning) return
        loopRunning = true
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private val frameCallback = object : Choreographer.FrameCallback {
        override fun doFrame(frameTimeNanos: Long) {
            if (!cursorMode || heldKeys.isEmpty()) {
                loopRunning = false
                scrollAccum = 0f
                return
            }
            val dt = ((frameTimeNanos - lastFrameNs) / 1_000_000_000f).coerceIn(0f, 0.05f)
            lastFrameNs = frameTimeNanos
            val heldSeconds = ((frameTimeNanos - holdStartNs) / 1_000_000_000f).coerceAtLeast(0f)

            // Acceleration: the longer a key is held, the faster the cursor travels.
            val speedPx = (CURSOR_BASE_DP_S + CURSOR_ACCEL_DP_S2 * heldSeconds)
                .coerceAtMost(CURSOR_MAX_DP_S) * density

            val dirX = (if (KeyEvent.KEYCODE_DPAD_RIGHT in heldKeys) 1 else 0) -
                (if (KeyEvent.KEYCODE_DPAD_LEFT in heldKeys) 1 else 0)
            val dirY = (if (KeyEvent.KEYCODE_DPAD_DOWN in heldKeys) 1 else 0) -
                (if (KeyEvent.KEYCODE_DPAD_UP in heldKeys) 1 else 0)
            val norm = if (dirX != 0 && dirY != 0) 0.7071f else 1f

            moveCursor(dirX * speedPx * dt * norm, dirY * speedPx * dt * norm)
            handleEdgeScroll(dirY, dt)

            Choreographer.getInstance().postFrameCallback(this)
        }
    }

    private fun moveCursor(dx: Float, dy: Float) {
        val maxX = (root.width - 1).coerceAtLeast(0).toFloat()
        val maxY = (root.height - 1).coerceAtLeast(0).toFloat()
        cursorX = (cursorX + dx).coerceIn(0f, maxX)
        cursorY = (cursorY + dy).coerceIn(0f, maxY)
        updateCursorView()
    }

    private fun updateCursorView() {
        val hotspot = CURSOR_HOTSPOT_DP * density
        cursorView.translationX = cursorX - hotspot
        cursorView.translationY = cursorY - hotspot
    }

    /** When the cursor is pushed against the top/bottom edge, scroll the page under it. */
    private fun handleEdgeScroll(dirY: Int, dt: Float) {
        val edge = EDGE_ZONE_DP * density
        val scrollDir = when {
            dirY < 0 && cursorY <= edge -> -1
            dirY > 0 && cursorY >= root.height - edge -> 1
            else -> 0
        }
        if (scrollDir == 0) {
            scrollAccum = 0f
            return
        }
        scrollAccum += scrollDir * EDGE_SCROLL_DP_S * density * dt
        val now = SystemClock.uptimeMillis()
        if (now - lastScrollSend >= SCROLL_SEND_INTERVAL_MS && abs(scrollAccum) >= 1f) {
            val amount = scrollAccum
            scrollAccum = 0f
            lastScrollSend = now
            webView.evaluateJavascript(
                "window.__tv&&window.__tv.scrollAt($cursorX,$cursorY,${webView.width},$amount)",
                null
            )
        }
    }

    /** Dispatches a real touch tap at the cursor's exact on-screen position. */
    private fun performCursorClick() {
        val x = cursorX
        val y = cursorY
        webView.requestFocus()

        val downTime = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(downTime, downTime, MotionEvent.ACTION_DOWN, x, y, 0)
        down.source = InputDevice.SOURCE_TOUCHSCREEN
        webView.dispatchTouchEvent(down)
        down.recycle()

        handler.postDelayed({
            val up = MotionEvent.obtain(
                downTime, SystemClock.uptimeMillis(), MotionEvent.ACTION_UP, x, y, 0
            )
            up.source = InputDevice.SOURCE_TOUCHSCREEN
            webView.dispatchTouchEvent(up)
            up.recycle()
        }, TAP_DURATION_MS)

        // Visual click feedback.
        cursorView.animate().cancel()
        cursorView.scaleX = 0.7f
        cursorView.scaleY = 0.7f
        cursorView.animate().scaleX(1f).scaleY(1f).setDuration(160).start()
    }

    // ------------------------------------------------------- Overlays
    private val hideBadgeRunnable = Runnable {
        modeBadge.animate().alpha(0f).setDuration(300).start()
    }
    private val hideStatusRunnable = Runnable {
        statusText.animate().alpha(0f).setDuration(250).start()
    }

    private fun showModeBadge(text: String) {
        handler.removeCallbacks(hideBadgeRunnable)
        modeBadge.text = text
        modeBadge.animate().alpha(1f).setDuration(150).start()
        handler.postDelayed(hideBadgeRunnable, BADGE_VISIBLE_MS)
    }

    private fun showStatus(text: String) {
        handler.removeCallbacks(hideStatusRunnable)
        statusText.text = text
        statusText.animate().alpha(1f).setDuration(120).start()
        handler.postDelayed(hideStatusRunnable, STATUS_VISIBLE_MS)
    }

    // ------------------------------------------------------- Constants
    companion object {
        private const val HOME_URL = "https://www.tiktok.com/"

        private const val DESKTOP_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

        /**
         * CSS-pixel width the page is laid out at. 1280 gives the desktop TikTok layout a
         * comfortable scale on a 1080p/4K TV regardless of the box's density bucket.
         * Set to 0 to leave the page's own viewport untouched.
         */
        private const val VIEWPORT_CSS_WIDTH = 1280

        private const val BACK_EXIT_WINDOW_MS = 2000L
        private const val LONG_PRESS_MS = 700L
        private const val STEP_COOLDOWN_MS = 450L
        private const val OVERLAY_FAILSAFE_MS = 25_000L
        private const val BADGE_VISIBLE_MS = 3000L
        private const val STATUS_VISIBLE_MS = 1300L
        private const val TAP_DURATION_MS = 50L

        // Cursor tuning (dp based so it feels identical on every TV)
        private const val CURSOR_HOTSPOT_DP = 3f
        private const val CURSOR_NUDGE_DP = 6f
        private const val CURSOR_BASE_DP_S = 320f
        private const val CURSOR_ACCEL_DP_S2 = 900f
        private const val CURSOR_MAX_DP_S = 1800f
        private const val EDGE_ZONE_DP = 48f
        private const val EDGE_SCROLL_DP_S = 900f
        private const val SCROLL_SEND_INTERVAL_MS = 50L

        /** Best-effort selectors for TikTok's "get the app" banners / popups. Edit freely. */
        private val HIDDEN_SELECTORS = listOf(
            "[data-e2e='app-banner']",
            "[class*='DivBannerContainer']",
            "[class*='DivAppBanner']",
            "[class*='DivDownloadBanner']",
            "[class*='DivGetApp']",
            "[class*='DivOpenApp']",
            "[class*='AppDownload']",
            "[class*='DivSmartBanner']",
            "[class*='DivFloatingDownload']",
            "[class*='DivAppPopup']",
            "[class*='DivCookieBanner']",
            "tiktok-cookie-banner",
            "[id*='cookie-banner']"
        )

        private val CUSTOM_CSS: String = listOf(
            "html,body{background:#000!important;margin:0!important;" +
                "overscroll-behavior:none!important;}",
            "::-webkit-scrollbar{display:none!important;width:0!important;height:0!important;}",
            HIDDEN_SELECTORS.joinToString(",") + "{display:none!important;}",
            "video{background:#000!important;}",
            "*{-webkit-tap-highlight-color:transparent!important;}"
        ).joinToString("")

        private val VIEWPORT_JS: String = if (VIEWPORT_CSS_WIDTH > 0) {
            "var m=document.querySelector('meta[name=viewport]');" +
                "if(!m){m=document.createElement('meta');m.name='viewport';" +
                "(document.head||document.documentElement).appendChild(m);}" +
                "if(m.content!=='width=$VIEWPORT_CSS_WIDTH'){m.content='width=$VIEWPORT_CSS_WIDTH';}"
        } else ""

        /** Helper API exposed to Kotlin as window.__tv (installed once per document). */
        private val HELPER_JS: String = """
(function(){
  if (window.__tv && window.__tv.v === 1) return;
  var tv = window.__tv = { v: 1, muted: null };

  function activeVideo() {
    var vs = document.querySelectorAll('video'), best = null, bestArea = 0;
    var w = window.innerWidth, h = window.innerHeight;
    for (var i = 0; i < vs.length; i++) {
      var r = vs[i].getBoundingClientRect();
      var a = Math.max(0, Math.min(r.bottom, h) - Math.max(r.top, 0)) *
              Math.max(0, Math.min(r.right, w) - Math.max(r.left, 0));
      if (a > bestArea) { bestArea = a; best = vs[i]; }
    }
    return best;
  }

  function fireKey(key, code, kc) {
    var target = document.activeElement || document.body;
    ['keydown', 'keyup'].forEach(function (type) {
      var e = new KeyboardEvent(type, { key: key, code: code, bubbles: true, cancelable: true });
      try {
        Object.defineProperty(e, 'keyCode', { get: function () { return kc; } });
        Object.defineProperty(e, 'which', { get: function () { return kc; } });
      } catch (x) {}
      target.dispatchEvent(e);
    });
  }

  function scroller(el) {
    var se = document.scrollingElement || document.documentElement;
    while (el && el !== document.body && el !== document.documentElement) {
      var s = getComputedStyle(el);
      if ((s.overflowY === 'auto' || s.overflowY === 'scroll') && el.scrollHeight > el.clientHeight + 4) return el;
      el = el.parentElement;
    }
    return se;
  }

  function isText(el) {
    if (!el) return false;
    var t = el.tagName;
    if (t === 'TEXTAREA') return true;
    if (t === 'INPUT') {
      var ty = (el.type || 'text').toLowerCase();
      return ['button','submit','checkbox','radio','range','image','reset','file','color'].indexOf(ty) < 0;
    }
    return !!el.isContentEditable;
  }

  function report() {
    if (window.TVBridge) window.TVBridge.onTextFocus(isText(document.activeElement));
  }

  tv.togglePlay = function () {
    var v = activeVideo();
    if (!v) return 'none';
    if (v.paused) { var p = v.play(); if (p && p.catch) p.catch(function () {}); return 'playing'; }
    v.pause();
    return 'paused';
  };

  tv.toggleMute = function () {
    var v = activeVideo();
    var target = v ? !v.muted : !(tv.muted === true);
    tv.muted = target;
    [].forEach.call(document.querySelectorAll('video'), function (x) {
      x.muted = target;
      if (!target && x.volume === 0) x.volume = 1;
    });
    return target ? 'muted' : 'unmuted';
  };

  tv.step = function (dir) {
    var v = activeVideo();
    var top0 = v ? v.getBoundingClientRect().top : 0;
    if (dir > 0) fireKey('ArrowDown', 'ArrowDown', 40); else fireKey('ArrowUp', 'ArrowUp', 38);
    setTimeout(function () {
      var v2 = activeVideo();
      var moved = (v2 !== v) || (v2 && Math.abs(v2.getBoundingClientRect().top - top0) > 8);
      if (moved) return;
      var sc = scroller(v2 || document.body);
      var se = document.scrollingElement || document.documentElement;
      var h = (sc === se) ? window.innerHeight : sc.clientHeight;
      sc.scrollBy({ top: dir * h, behavior: 'smooth' });
    }, 450);
    return 'ok';
  };

  tv.like = function () {
    var icons = document.querySelectorAll("[data-e2e='like-icon'],[data-e2e='browse-like-icon']");
    if (!icons.length) { fireKey('l', 'KeyL', 76); return 'key'; }
    var v = activeVideo();
    var vr = v ? v.getBoundingClientRect() : null;
    var cy = vr ? (vr.top + vr.bottom) / 2 : window.innerHeight / 2;
    var best = null, bestD = 1e9;
    for (var i = 0; i < icons.length; i++) {
      var r = icons[i].getBoundingClientRect();
      var d = Math.abs((r.top + r.bottom) / 2 - cy);
      if (d < bestD) { bestD = d; best = icons[i]; }
    }
    var btn = best.closest('button') || best;
    var wasLiked = btn.getAttribute('aria-pressed') === 'true';
    btn.click();
    return wasLiked ? 'unliked' : 'liked';
  };

  tv.scrollAt = function (x, y, wpx, dy) {
    var k = window.innerWidth / wpx;
    var cx = Math.min(Math.max(x * k, 0), window.innerWidth - 1);
    var cy = Math.min(Math.max(y * k, 0), window.innerHeight - 1);
    var el = document.elementFromPoint(cx, cy);
    scroller(el || document.body).scrollTop += dy * k;
  };

  document.addEventListener('play', function (e) {
    var t = e.target;
    if (t && t.tagName === 'VIDEO' && tv.muted !== null) t.muted = tv.muted;
  }, true);
  document.addEventListener('focusin', report, true);
  document.addEventListener('focusout', function () { setTimeout(report, 60); }, true);
})();
""".trimIndent()

        /** Everything injected on page load: CSS cleanup, viewport, and the helper API. */
        private val INJECTION_SCRIPT: String = "(function(){try{" +
            "var css=${JSONObject.quote(CUSTOM_CSS)};" +
            "var s=document.getElementById('tvc-css');" +
            "if(!s){s=document.createElement('style');s.id='tvc-css';" +
            "(document.head||document.documentElement).appendChild(s);}" +
            "if(s.textContent!==css){s.textContent=css;}" +
            VIEWPORT_JS +
            "}catch(e){}})();" + HELPER_JS
    }
}
