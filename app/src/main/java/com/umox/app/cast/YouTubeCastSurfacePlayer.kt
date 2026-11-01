package com.umox.app.cast

import android.annotation.SuppressLint
import android.app.Presentation
import android.content.Context
import android.hardware.display.DisplayManager
import android.hardware.display.VirtualDisplay
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Surface
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Pemutar Video YouTube berbasis OpenGL Surface & VirtualDisplay Presentation.
 *
 * Menggunakan direct mobile web engine (m.youtube.com) yang 100% bebas dari Error 150 / 152-4
 * ("Watch on YouTube / Embedding restricted"). Semua jenis video (film recap, musik resmi, podcast)
 * dapat diputar dengan mulus dan di-render langsung ke hardware Surface 960x360 @ 60 FPS.
 */
class YouTubeCastSurfacePlayer(
    private val context: Context,
    private val outputSurface: Surface,
    private val onVideoTitleChanged: (String) -> Unit = {},
    private val onPlaybackStateChanged: (isPlaying: Boolean) -> Unit = {},
    private val onLog: (String) -> Unit = {}
) {
    companion object {
        private const val TAG = "YouTubeCastPlayer"
        const val WIDTH = 960
        const val HEIGHT = 360
        const val DPI = 160
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private var virtualDisplay: VirtualDisplay? = null
    private var presentation: Presentation? = null
    private var webView: WebView? = null
    private val isReady = AtomicBoolean(false)
    private var currentVideoId: String? = null

    @Volatile
    var isPlaying: Boolean = false
        private set

    @Volatile
    var currentTitle: String = "YouTube Video"
        private set

    fun start(initialVideoId: String? = null) {
        currentVideoId = initialVideoId
        mainHandler.post {
            try {
                setupPresentation()
            } catch (e: Exception) {
                Log.e(TAG, "Gagal memulai Presentation YouTube: ${e.message}", e)
                onLog("✖ Gagal memuat player YouTube: ${e.message}")
            }
        }
    }

    fun stop() {
        mainHandler.post {
            try {
                val wv = webView
                webView = null
                (wv?.parent as? ViewGroup)?.removeView(wv)
                wv?.destroy()
                presentation?.dismiss()
                presentation = null
                virtualDisplay?.release()
                virtualDisplay = null
                isReady.set(false)
                onLog("⏹ Pemutar YouTube Cast dihentikan.")
            } catch (e: Exception) {
                Log.w(TAG, "Error stopping YouTube player: ${e.message}")
            }
        }
    }

    fun loadVideo(videoId: String) {
        currentVideoId = videoId
        mainHandler.post {
            val wv = webView
            if (wv != null) {
                onLog("🎬 Memuat video YouTube: $videoId (Anti Error 150)...")
                wv.loadUrl("https://m.youtube.com/watch?v=$videoId")
            }
        }
    }

    fun play() {
        mainHandler.post {
            webView?.evaluateJavascript(
                "var v = document.querySelector('video'); if (v) v.play();",
                null
            )
        }
    }

    fun pause() {
        mainHandler.post {
            webView?.evaluateJavascript(
                "var v = document.querySelector('video'); if (v) v.pause();",
                null
            )
        }
    }

    fun togglePlayPause() {
        mainHandler.post {
            webView?.evaluateJavascript(
                "var v = document.querySelector('video'); if (v) { if (v.paused) v.play(); else v.pause(); }",
                null
            )
        }
    }

    fun seekForward(seconds: Float = 10f) {
        mainHandler.post {
            webView?.evaluateJavascript(
                "var v = document.querySelector('video'); if (v) v.currentTime += $seconds;",
                null
            )
            onLog("⏩ Maju $seconds detik")
        }
    }

    fun seekRewind(seconds: Float = 10f) {
        mainHandler.post {
            webView?.evaluateJavascript(
                "var v = document.querySelector('video'); if (v) v.currentTime = Math.max(0, v.currentTime - $seconds);",
                null
            )
            onLog("⏪ Mundur $seconds detik")
        }
    }

    @SuppressLint("SetJavaScriptEnabled")
    private fun setupPresentation() {
        val displayManager = context.getSystemService(Context.DISPLAY_SERVICE) as DisplayManager
        val vd = displayManager.createVirtualDisplay(
            "UMOX-YouTubeDisplay",
            WIDTH,
            HEIGHT,
            DPI,
            outputSurface,
            DisplayManager.VIRTUAL_DISPLAY_FLAG_PRESENTATION
        )
        virtualDisplay = vd

        val pres = object : Presentation(context, vd.display) {
            override fun onCreate(savedInstanceState: android.os.Bundle?) {
                super.onCreate(savedInstanceState)
                window?.addFlags(WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED)
                window?.setLayout(WIDTH, HEIGHT)

                val root = FrameLayout(context).apply {
                    layoutParams = ViewGroup.LayoutParams(WIDTH, HEIGHT)
                    setBackgroundColor(0xFF000000.toInt())
                }

                val wv = WebView(context).apply {
                    layoutParams = FrameLayout.LayoutParams(
                        FrameLayout.LayoutParams.MATCH_PARENT,
                        FrameLayout.LayoutParams.MATCH_PARENT
                    )
                    setBackgroundColor(0xFF000000.toInt())
                    settings.apply {
                        javaScriptEnabled = true
                        mediaPlaybackRequiresUserGesture = false
                        domStorageEnabled = true
                        databaseEnabled = true
                        allowFileAccess = false
                        cacheMode = WebSettings.LOAD_DEFAULT
                        userAgentString = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Mobile Safari/537.36"
                    }
                    webChromeClient = WebChromeClient()
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView?, url: String?) {
                            super.onPageFinished(view, url)
                            onLog("✔ Halaman YouTube dimuat. Menginjeksi optimasi full-screen...")
                            injectPlayerStylesAndControls(view)
                        }
                    }
                    addJavascriptInterface(JsBridge(), "AndroidBridge")
                }

                root.addView(wv)
                setContentView(root)
                webView = wv

                val vid = currentVideoId ?: "dQw4w9WgXcQ"
                onLog("🎬 Memulai YouTube Mobile Engine: $vid")
                wv.loadUrl("https://m.youtube.com/watch?v=$vid")
            }
        }
        presentation = pres
        pres.show()
    }

    private fun injectPlayerStylesAndControls(view: WebView?) {
        val js = """
            (function() {
                var css = `
                    html, body {
                        margin: 0 !important;
                        padding: 0 !important;
                        background: #000 !important;
                        overflow: hidden !important;
                        width: 100vw !important;
                        height: 100vh !important;
                    }
                    ytm-mobile-topbar-renderer,
                    ytm-pivot-bar-renderer,
                    ytm-item-section-renderer,
                    #player-control-overlay,
                    .ytp-chrome-top,
                    .ytp-pause-overlay,
                    .ytp-ce-element,
                    .ytp-watermark,
                    ytm-comments-entry-point-header-renderer {
                        display: none !important;
                    }
                    .player-container,
                    #player-control-container,
                    #player-container-id,
                    #player {
                        position: fixed !important;
                        top: 0 !important;
                        left: 0 !important;
                        width: 100vw !important;
                        height: 100vh !important;
                        z-index: 999999 !important;
                        background: #000 !important;
                    }
                    video {
                        position: fixed !important;
                        top: 0 !important;
                        left: 0 !important;
                        width: 100vw !important;
                        height: 100vh !important;
                        object-fit: contain !important;
                        background: #000 !important;
                    }
                `;
                var s = document.getElementById('umox-yt-css');
                if (!s) {
                    s = document.createElement('style');
                    s.id = 'umox-yt-css';
                    s.innerHTML = css;
                    document.head.appendChild(s);
                }

                function setupVideoWatcher() {
                    var v = document.querySelector('video');
                    if (v) {
                        v.play().catch(function(){});
                        v.onplay = function() { window.AndroidBridge.onStateChange(1); };
                        v.onpause = function() { window.AndroidBridge.onStateChange(2); };
                        v.onended = function() { window.AndroidBridge.onStateChange(0); };
                        window.AndroidBridge.onReady();
                        
                        var title = document.title || "YouTube Video";
                        window.AndroidBridge.onTitle(title);
                    } else {
                        setTimeout(setupVideoWatcher, 400);
                    }
                }
                setupVideoWatcher();

                // Auto-skip iklan jika tombol skip muncul
                setInterval(function() {
                    var skipBtn = document.querySelector('.ytp-ad-skip-button') || 
                                  document.querySelector('.ytp-skip-ad-button') ||
                                  document.querySelector('.videoAdUiSkipButton');
                    if (skipBtn) skipBtn.click();
                }, 1000);
            })();
        """.trimIndent()
        view?.evaluateJavascript(js, null)
    }

    private inner class JsBridge {
        @JavascriptInterface
        fun onReady() {
            isReady.set(true)
            onLog("★ YouTube Player SIAP (Bebas Error 150/152)!")
        }

        @JavascriptInterface
        fun onStateChange(state: Int) {
            val playing = (state == 1)
            isPlaying = playing
            mainHandler.post {
                onPlaybackStateChanged(playing)
            }
        }

        @JavascriptInterface
        fun onTitle(title: String) {
            currentTitle = title.replace(" - YouTube", "").trim()
            mainHandler.post {
                onVideoTitleChanged(currentTitle)
                onLog("🎵 Memutar: $currentTitle")
            }
        }
    }
}
