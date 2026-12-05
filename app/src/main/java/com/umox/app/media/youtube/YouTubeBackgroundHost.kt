package com.umox.app.media.youtube

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.graphics.Color
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.KeyEvent
import android.view.Surface
import android.view.View
import android.view.ViewGroup
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout

/**
 * Host YouTube Leanback (`youtube.com/tv`) yang berjalan di background di dalam `ScreenCastService`.
 *
 * Keunggulan arsitektur ini:
 * 1. Saat pengguna keluar ke aplikasi **YouTube resmi di HP yang sama** untuk memilih video / mengontrol
 *    Play/Pause/Seek/Antrean (via DIAL Cast atau Kode TV Lounge), YouTube di latar belakang **tetap menyala
 *    dan memproyeksikan video 960×360 ke speedometer OMOWAY**.
 * 2. Berjalan di atas `VirtualDisplay` + `Presentation` hardware-accelerated (dengan fallback Canvas draw
 *    otomatis bila ROM membatasi Presentation dari Service).
 * 3. `setTargetSurface(surface)` memungkinkan pemindahan instan antara mode Full YouTube dan Split-Screen/PiP
 *    bersama Google Maps tanpa memuat ulang halaman.
 */
class YouTubeBackgroundHost(
    private val context: Context,
    private val onStatusChanged: (String) -> Unit
) {
    companion object {
        private const val TAG = "YouTubeBackgroundHost"
        private const val SMART_TV_USER_AGENT =
            "Mozilla/5.0 (SMART-TV; LINUX; Tizen 6.5) AppleWebKit/537.36 (KHTML, like Gecko) 85.0.4183.120/6.5 TV Safari/537.36"
        const val YT_TV_HOME = "https://www.youtube.com/tv"
        const val YT_TV_SETTINGS = "https://www.youtube.com/tv#/settings"
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var webView: WebView? = null
    private var rootContainer: FrameLayout? = null
    private var customView: View? = null
    private var customViewCallback: WebChromeClient.CustomViewCallback? = null
    private var targetSurface: Surface? = null
    private var dialServer: DialCastServer? = null
    private var displayWidth: Int = 960
    private var displayHeight: Int = 360

    private var usingFallbackCanvas = false
    private var fallbackDrawRunning = false
    private val fallbackDrawRunnable = object : Runnable {
        override fun run() {
            if (!fallbackDrawRunning || !usingFallbackCanvas) return
            drawFallbackFrame()
            mainHandler.postDelayed(this, 45L)
        }
    }

    @Volatile
    var currentStatusText: String = "Menyiapkan YouTube Leanback..."
        private set

    @Volatile
    var detectedScreenId: String? = null
        private set

    fun start(surface: Surface?, initialUrl: String? = null, width: Int = 960, height: Int = 360) {
        mainHandler.post {
            targetSurface = surface
            ensureDialServerStarted()
            if (webView == null) {
                displayWidth = width.coerceAtLeast(320)
                displayHeight = height.coerceAtLeast(180)
                initVirtualDisplayAndWebView(surface, initialUrl ?: YT_TV_HOME)
            } else {
                setTargetSurfaceInternal(surface)
                if (width != displayWidth || height != displayHeight) {
                    resizeDisplayInternal(width.coerceAtLeast(320), height.coerceAtLeast(180))
                }
                if (!initialUrl.isNullOrBlank()) {
                    webView?.loadUrl(initialUrl)
                }
            }
        }
    }

    private fun resizeDisplayInternal(width: Int, height: Int) {
        displayWidth = width
        displayHeight = height
        try {
            virtualDisplay?.resize(width, height, 160)
        } catch (e: Exception) {
            Log.w(TAG, "Gagal resize VirtualDisplay: ${e.message}")
        }
        rootContainer?.let { container ->
            container.layoutParams = ViewGroup.LayoutParams(width, height)
            if (usingFallbackCanvas) {
                container.measure(
                    View.MeasureSpec.makeMeasureSpec(width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(height, View.MeasureSpec.EXACTLY)
                )
                container.layout(0, 0, width, height)
            }
        }
        updateStatus("✔ YouTube Background Cast Aktif (${width}×${height})")
    }

    fun setTargetSurface(surface: Surface?) {
        mainHandler.post {
            setTargetSurfaceInternal(surface)
        }
    }

    private fun setTargetSurfaceInternal(surface: Surface?) {
        targetSurface = surface
        if (!usingFallbackCanvas) {
            try {
                virtualDisplay?.surface = surface
            } catch (e: Exception) {
                Log.w(TAG, "Gagal setSurface VirtualDisplay: ${e.message}")
            }
        }
    }

    fun loadUrl(url: String) {
        mainHandler.post {
            webView?.loadUrl(url)
        }
    }

    fun loadVideo(videoId: String?, listId: String? = null) {
        if (videoId.isNullOrBlank()) {
            loadUrl(YT_TV_HOME)
            return
        }
        val url = buildString {
            append("$YT_TV_HOME#/watch?v=$videoId")
            if (!listId.isNullOrBlank()) append("&list=$listId")
        }
        updateStatus("▶ Memutar YouTube: $videoId")
        loadUrl(url)
    }

    fun openTvCodeSettings() {
        updateStatus("📺 Buka Aplikasi YouTube HP → Setelan → Tonton di TV → Masukkan Kode TV")
        loadUrl(YT_TV_SETTINGS)
    }

    fun dispatchDpadKey(keyCode: Int) {
        mainHandler.post {
            val target: View = customView ?: webView ?: return@post
            target.requestFocus()
            target.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_DOWN, keyCode))
            target.dispatchKeyEvent(KeyEvent(KeyEvent.ACTION_UP, keyCode))
        }
    }

    fun stop() {
        mainHandler.post {
            fallbackDrawRunning = false
            mainHandler.removeCallbacks(fallbackDrawRunnable)
            try { dialServer?.stop() } catch (_: Exception) {}
            dialServer = null
            try { customViewCallback?.onCustomViewHidden() } catch (_: Exception) {}
            customView = null
            customViewCallback = null
            try { presentation?.dismiss() } catch (_: Exception) {}
            presentation = null
            try { virtualDisplay?.release() } catch (_: Exception) {}
            virtualDisplay = null
            try { webView?.destroy() } catch (_: Exception) {}
            webView = null
            rootContainer = null
            targetSurface = null
        }
    }

    private fun ensureDialServerStarted() {
        if (dialServer != null) return
        dialServer = DialCastServer(
            context = context,
            deviceName = "UMOX Omoway TV",
            httpPort = 8098,
            onCastLaunch = { videoId, listId, pairingCode, _ ->
                mainHandler.post {
                    val url = when {
                        !pairingCode.isNullOrBlank() -> buildString {
                            append("$YT_TV_HOME?pairingCode=$pairingCode&theme=cl")
                            if (!videoId.isNullOrBlank()) append("&v=$videoId")
                            if (!listId.isNullOrBlank()) append("&list=$listId")
                        }
                        !videoId.isNullOrBlank() -> buildString {
                            append("$YT_TV_HOME#/watch?v=$videoId")
                            if (!listId.isNullOrBlank()) append("&list=$listId")
                        }
                        else -> YT_TV_HOME
                    }
                    updateStatus("▶ Cast YouTube terhubung${if (videoId != null) ": $videoId" else ""}")
                    webView?.loadUrl(url)
                }
            },
            onCastStop = {
                mainHandler.post {
                    updateStatus("DIAL Siap • Cast dihentikan")
                    webView?.loadUrl(YT_TV_HOME)
                }
            },
            onLog = { msg ->
                updateStatus(msg)
            }
        ).apply {
            screenId = detectedScreenId
            start()
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "AddJavascriptInterface")
    private fun initVirtualDisplayAndWebView(surface: Surface?, initialUrl: String) {
        val dm = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val flags = DisplayManager.VIRTUAL_DISPLAY_FLAG_OWN_CONTENT_ONLY
        val vd = dm.createVirtualDisplay(
            "UMOX-YouTubeTV",
            displayWidth,
            displayHeight,
            160,
            surface,
            flags
        )
        virtualDisplay = vd

        val displayCtx = try {
            context.createDisplayContext(vd.display)
        } catch (_: Exception) {
            context
        }

        val container = FrameLayout(displayCtx).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = ViewGroup.LayoutParams(displayWidth, displayHeight)
        }
        rootContainer = container

        val wv = WebView(displayCtx).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                databaseEnabled = true
                mediaPlaybackRequiresUserGesture = false
                useWideViewPort = true
                loadWithOverviewMode = true
                userAgentString = SMART_TV_USER_AGENT
                mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
            }
            addJavascriptInterface(object {
                @JavascriptInterface
                fun onScreenId(id: String?) {
                    val clean = id?.trim().orEmpty()
                    if (clean.isNotEmpty() && clean != detectedScreenId) {
                        detectedScreenId = clean
                        dialServer?.screenId = clean
                    }
                }
            }, "UmoxTvBridge")

            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean {
                    return false
                }

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    injectVacuumTubeAndLoungeBridge(view)
                }
            }

            webChromeClient = object : WebChromeClient() {
                override fun onShowCustomView(view: View?, callback: CustomViewCallback?) {
                    if (customView != null) {
                        callback?.onCustomViewHidden()
                        return
                    }
                    customView = view
                    customViewCallback = callback
                    container.addView(
                        view,
                        FrameLayout.LayoutParams(
                            FrameLayout.LayoutParams.MATCH_PARENT,
                            FrameLayout.LayoutParams.MATCH_PARENT
                        )
                    )
                }

                override fun onHideCustomView() {
                    val cv = customView ?: return
                    container.removeView(cv)
                    customViewCallback?.onCustomViewHidden()
                    customView = null
                    customViewCallback = null
                }
            }
        }
        container.addView(wv)
        webView = wv

        try {
            val pres = Presentation(displayCtx, vd.display)
            pres.setContentView(container)
            pres.show()
            presentation = pres
            usingFallbackCanvas = false
            updateStatus("✔ YouTube Background Cast Aktif (${displayWidth}×${displayHeight})")
        } catch (e: Exception) {
            // Fallback jika ROM memblokir Presentation dari Service
            Log.w(TAG, "Presentation gagal (${e.message}), beralih ke Canvas fallback...")
            presentation = null
            usingFallbackCanvas = true
            container.measure(
                View.MeasureSpec.makeMeasureSpec(displayWidth, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(displayHeight, View.MeasureSpec.EXACTLY)
            )
            container.layout(0, 0, displayWidth, displayHeight)
            fallbackDrawRunning = true
            mainHandler.post(fallbackDrawRunnable)
            updateStatus("✔ YouTube Background Active (Canvas Fallback)")
        }

        wv.loadUrl(initialUrl)
    }

    private fun drawFallbackFrame() {
        val surface = targetSurface ?: return
        val container = rootContainer ?: return
        if (!surface.isValid) return
        try {
            val canvas = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                try {
                    surface.lockHardwareCanvas()
                } catch (_: Exception) {
                    surface.lockCanvas(null)
                }
            } else {
                surface.lockCanvas(null)
            } ?: return
            try {
                canvas.drawColor(Color.BLACK)
                container.draw(canvas)
            } finally {
                surface.unlockCanvasAndPost(canvas)
            }
        } catch (_: Exception) {}
    }

    private fun injectVacuumTubeAndLoungeBridge(view: WebView?) {
        val js = """
            (function() {
                if (window.__umoxVacuumInjected) return;
                window.__umoxVacuumInjected = true;
                setInterval(function() {
                    var skipBtn = document.querySelector('.ytp-ad-skip-button, .ytp-skip-ad-button, .ytp-ad-skip-button-modern');
                    if (skipBtn) { skipBtn.click(); }
                    var closeBtn = document.querySelector('.ytp-ad-overlay-close-button');
                    if (closeBtn) { closeBtn.click(); }
                    var player = document.querySelector('.html5-video-player');
                    var video = document.querySelector('video');
                    if (player && video && player.classList.contains('ad-showing')) {
                        video.muted = true;
                        if (video.playbackRate < 8) { video.playbackRate = 16.0; }
                        if (isFinite(video.duration) && video.duration > 0) {
                            video.currentTime = Math.max(video.currentTime, video.duration - 0.2);
                        }
                    }
                    try {
                        var sid = localStorage.getItem('yt.leanback.default::screen-id') || localStorage.getItem('yt-remote-device-id');
                        if (sid && window.UmoxTvBridge) {
                            window.UmoxTvBridge.onScreenId(sid.replace(/"/g, ''));
                        }
                    } catch (e) {}
                }, 600);
            })();
        """.trimIndent()
        view?.evaluateJavascript(js, null)
    }

    private fun updateStatus(msg: String) {
        currentStatusText = msg
        onStatusChanged(msg)
    }
}
