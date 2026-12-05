package com.umox.app.media.youtube

import android.app.AlertDialog
import android.content.Intent
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.TextureView
import android.widget.EditText
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.umox.app.config.AppConfig
import com.umox.app.databinding.ActivityYoutubeLeanbackBinding
import com.umox.app.stream.OmowayViewportConfig
import com.umox.app.stream.ScreenCastService
import com.umox.app.stream.SplitLayout
import com.umox.app.stream.StreamMode
import com.umox.app.ui.FullscreenPreviewActivity
import com.umox.app.ui.SplitTunerDialog
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Kontroler & Live Preview untuk **YouTube Background Cast Host** di dalam `ScreenCastService`.
 *
 * Karena mesin `YouTubeBackgroundHost` berjalan di dalam `ScreenCastService`, pengguna dapat:
 * - Menekan **"Buka YouTube HP"** dan memilih/mengontrol video dari aplikasi YouTube resmi di HP yang sama
 *   (melalui pairing Kode TV atau DIAL Cast).
 * - Mengaktifkan **"Split dgn Maps"** untuk menampilkan YouTube berdampingan atau PiP dengan Google Maps!
 */
class YouTubeLeanbackActivity : AppCompatActivity() {

    private lateinit var binding: ActivityYoutubeLeanbackBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityYoutubeLeanbackBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupPreviewTexture()
        setupControls()

        val sharedText = extractIncomingSharedText(intent)
        if (sharedText != null) {
            handleSharedVideo(sharedText)
        } else if (ScreenCastService.currentMode != StreamMode.ANDROID_AUTO &&
            ScreenCastService.currentMode != StreamMode.YOUTUBE_CAST
        ) {
            startClusterYoutubeBridge()
        } else if (ScreenCastService.currentMode == StreamMode.ANDROID_AUTO && !OmowayViewportConfig.isSecondaryVideoActive) {
            ScreenCastService.attachYoutubeOverlay(this, SplitLayout.CINEMA_1_3_MAPS)
        }
        refreshUi()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        extractIncomingSharedText(intent)?.let { handleSharedVideo(it) }
    }

    override fun onResume() {
        super.onResume()
        if (binding.textureYtPreview.isAvailable && AppConfig.phonePreviewEnabled) {
            binding.textureYtPreview.surfaceTexture?.let { st ->
                OmowayViewportConfig.attachPreview(
                    st,
                    binding.textureYtPreview.width,
                    binding.textureYtPreview.height
                )
            }
        }
        refreshUi()
    }

    override fun onPause() {
        super.onPause()
        OmowayViewportConfig.pausePreview(binding.textureYtPreview.surfaceTexture)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (ScreenCastService.handleJoystickKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun startClusterYoutubeBridge() {
        val intent = Intent(this, ScreenCastService::class.java).apply {
            action = ScreenCastService.ACTION_START_YOUTUBE
            putExtra(ScreenCastService.EXTRA_TARGET_IP, AppConfig.defaultClusterIp)
            putExtra(ScreenCastService.EXTRA_CTRL_PORT, AppConfig.defaultControlPort)
            putExtra(ScreenCastService.EXTRA_VIDEO_PORT, AppConfig.defaultVideoPort)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }

    private fun handleSharedVideo(rawText: String) {
        val videoId = extractYoutubeVideoId(rawText)
        if (videoId == null) {
            Toast.makeText(this, "Link YouTube tidak dikenali", Toast.LENGTH_SHORT).show()
            return
        }
        lifecycleScope.launch {
            if (ScreenCastService.activeYoutubeHost == null) {
                if (ScreenCastService.currentMode == StreamMode.ANDROID_AUTO) {
                    ScreenCastService.attachYoutubeOverlay(this@YouTubeLeanbackActivity, SplitLayout.CINEMA_1_3_MAPS)
                } else {
                    startClusterYoutubeBridge()
                }
                var tries = 0
                while (ScreenCastService.activeYoutubeHost == null && tries++ < 30) {
                    delay(100)
                }
            }
            ScreenCastService.activeYoutubeHost?.loadVideo(videoId)
            refreshUi()
        }
    }

    private fun extractIncomingSharedText(intent: Intent?): String? {
        return intent?.getStringExtra(Intent.EXTRA_TEXT)
            ?: intent?.getStringExtra("extra_youtube_url")
            ?: intent?.dataString
    }

    private fun extractYoutubeVideoId(text: String): String? {
        val patterns = listOf(
            Regex("""youtu\.be/([A-Za-z0-9_-]{6,15})"""),
            Regex("""[?&]v=([A-Za-z0-9_-]{6,15})"""),
            Regex("""youtube\.com/shorts/([A-Za-z0-9_-]{6,15})"""),
            Regex("""youtube\.com/live/([A-Za-z0-9_-]{6,15})""")
        )
        for (p in patterns) {
            val match = p.find(text)
            if (match != null) return match.groupValues[1]
        }
        return null
    }

    private fun setupPreviewTexture() {
        binding.textureYtPreview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                if (AppConfig.phonePreviewEnabled) {
                    OmowayViewportConfig.attachPreview(surface, width, height)
                }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                if (AppConfig.phonePreviewEnabled) {
                    OmowayViewportConfig.attachPreview(surface, width, height)
                }
            }

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                return OmowayViewportConfig.detachPreview(surface)
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }
    }

    private fun setupControls() {
        binding.btnYtBack.setOnClickListener { finish() }

        binding.btnYtFullscreen.setOnClickListener {
            startActivity(Intent(this, FullscreenPreviewActivity::class.java))
        }

        binding.btnYtStopService.setOnClickListener {
            if (ScreenCastService.currentMode == StreamMode.ANDROID_AUTO) {
                ScreenCastService.detachMediaOverlay()
                Toast.makeText(this, "YouTube ditutup, Maps tetap berjalan", Toast.LENGTH_SHORT).show()
            } else {
                startService(Intent(this, ScreenCastService::class.java).apply {
                    action = ScreenCastService.ACTION_STOP
                })
            }
            finish()
        }

        binding.btnYtTvCode.setOnClickListener {
            val host = ScreenCastService.activeYoutubeHost
            if (host != null) {
                host.openTvCodeSettings()
                binding.tvYtCastStatus.text = "📺 Lihat Kode TV di preview → masukkan di YouTube HP (Tonton di TV)"
            } else {
                Toast.makeText(this, "Menyiapkan YouTube Host, coba sesaat lagi...", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnYtOpenOfficialApp.setOnClickListener {
            val ytIntent = packageManager.getLaunchIntentForPackage("com.google.android.youtube")
            if (ytIntent != null) {
                startActivity(ytIntent)
            } else {
                Toast.makeText(this, "Aplikasi YouTube resmi tidak ditemukan", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnYtSplitMaps.setOnClickListener {
            if (ScreenCastService.currentMode == StreamMode.ANDROID_AUTO) {
                if (OmowayViewportConfig.isSecondaryVideoActive) {
                    val next = ScreenCastService.cycleSplitLayout()
                    Toast.makeText(this, "Layout: ${next.name}", Toast.LENGTH_SHORT).show()
                } else {
                    ScreenCastService.attachYoutubeOverlay(this, SplitLayout.CINEMA_1_3_MAPS)
                }
            } else {
                // Mulai Android Auto + YouTube 2/3 (16:9) sekaligus!
                val aaIntent = Intent(this, ScreenCastService::class.java).apply {
                    action = ScreenCastService.ACTION_START_ANDROID_AUTO
                    putExtra(ScreenCastService.EXTRA_TARGET_IP, AppConfig.defaultClusterIp)
                    putExtra(ScreenCastService.EXTRA_CTRL_PORT, AppConfig.defaultControlPort)
                    putExtra(ScreenCastService.EXTRA_VIDEO_PORT, AppConfig.defaultVideoPort)
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) startForegroundService(aaIntent) else startService(aaIntent)
                lifecycleScope.launch {
                    var tries = 0
                    while (ScreenCastService.activeEncoder?.secondaryInputSurface == null && tries++ < 35) {
                        delay(100)
                    }
                    ScreenCastService.attachYoutubeOverlay(this@YouTubeLeanbackActivity, SplitLayout.CINEMA_1_3_MAPS)
                    refreshUi()
                }
            }
            refreshUi()
        }

        binding.btnYtSplitTune.setOnClickListener {
            if (ScreenCastService.currentMode == StreamMode.ANDROID_AUTO && !OmowayViewportConfig.isSecondaryVideoActive) {
                ScreenCastService.attachYoutubeOverlay(this, SplitLayout.CINEMA_1_3_MAPS)
                refreshUi()
            } else if (ScreenCastService.currentMode != StreamMode.ANDROID_AUTO) {
                Toast.makeText(this, "Tekan 'Maps + YT' dulu agar preview Split tampil saat mengatur", Toast.LENGTH_SHORT).show()
            }
            SplitTunerDialog.show(this) { refreshUi() }
        }

        binding.btnYtPasteLink.setOnClickListener {
            val input = EditText(this).apply {
                hint = "https://youtu.be/... atau Video ID"
                setTextColor(Color.WHITE)
                setHintTextColor(Color.GRAY)
            }
            AlertDialog.Builder(this)
                .setTitle("Putar Video YouTube ke OMOWAY")
                .setMessage("Tempel link YouTube atau gunakan tombol Bagikan (Share) dari aplikasi YouTube resmi.")
                .setView(input)
                .setPositiveButton("Putar") { _, _ ->
                    val raw = input.text.toString().trim()
                    val vid = extractYoutubeVideoId(raw) ?: raw.takeIf { it.length in 8..15 && !it.contains(" ") }
                    if (vid != null) {
                        ScreenCastService.activeYoutubeHost?.loadVideo(vid)
                    } else {
                        Toast.makeText(this, "Link atau Video ID tidak valid", Toast.LENGTH_SHORT).show()
                    }
                }
                .setNegativeButton("Batal", null)
                .show()
        }

        binding.btnYtDpadLeft.setOnClickListener { ScreenCastService.activeYoutubeHost?.dispatchDpadKey(KeyEvent.KEYCODE_DPAD_LEFT) }
        binding.btnYtDpadUp.setOnClickListener { ScreenCastService.activeYoutubeHost?.dispatchDpadKey(KeyEvent.KEYCODE_DPAD_UP) }
        binding.btnYtDpadOk.setOnClickListener { ScreenCastService.activeYoutubeHost?.dispatchDpadKey(KeyEvent.KEYCODE_DPAD_CENTER) }
        binding.btnYtDpadDown.setOnClickListener { ScreenCastService.activeYoutubeHost?.dispatchDpadKey(KeyEvent.KEYCODE_DPAD_DOWN) }
        binding.btnYtDpadRight.setOnClickListener { ScreenCastService.activeYoutubeHost?.dispatchDpadKey(KeyEvent.KEYCODE_DPAD_RIGHT) }
        binding.btnYtDpadBack.setOnClickListener { ScreenCastService.activeYoutubeHost?.dispatchDpadKey(KeyEvent.KEYCODE_ESCAPE) }
    }

    private fun refreshUi() {
        val hostStatus = ScreenCastService.activeYoutubeHost?.currentStatusText
        if (!hostStatus.isNullOrBlank()) {
            binding.tvYtCastStatus.text = hostStatus
        }
        val mapsPct = OmowayViewportConfig.splitMapsPercent.coerceIn(25, 65)
        val vidPct = 100 - mapsPct
        binding.btnYtSplitMaps.text = when {
            ScreenCastService.currentMode != StreamMode.ANDROID_AUTO -> "🗺️ Maps + YT"
            !OmowayViewportConfig.isSecondaryVideoActive -> "🗺️ Maps + YT"
            OmowayViewportConfig.splitLayout == SplitLayout.CINEMA_1_3_MAPS -> "◫ $mapsPct:$vidPct"
            OmowayViewportConfig.splitLayout == SplitLayout.VIDEO_LEFT_2_3 -> "◪ $vidPct:$mapsPct"
            OmowayViewportConfig.splitLayout == SplitLayout.PIP_CORNER -> "▣ PiP"
            else -> "▭ Full Maps"
        }
    }
}
