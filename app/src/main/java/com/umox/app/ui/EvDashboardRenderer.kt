package com.umox.app.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.BatteryManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.Surface
import androidx.core.content.ContextCompat
import com.umox.app.config.AppConfig
import com.umox.app.stream.OmowayViewportConfig
import com.umox.app.stream.ScreenCastService
import com.umox.app.stream.StreamMode
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Hyper-Cockpit 2026 EV Digital Instrument Cluster Renderer.
 *
 * Menghadirkan antarmuka digital dashboard mobil listrik masa depan (EV 2026)
 * pada layar head unit / speedometer OMOWAY (960×360 @ 60 FPS H.264):
 *
 * 1. Rendering 1:1 Native 960×360 tanpa margin aman atau downscaling viewport,
 *    menggunakan font vektor tebal, tajam, dan kontras tinggi (Anti-Blur Chroma).
 * 2. Zona Kiri: Speedometer Digital Besar dengan integrasi Kecepatan GPS Asli (KM/H SPEED GPS),
 *    EV Power Arc, dan Status READY.
 * 3. Zona Tengah: Telemetri Perangkat & Koneksi Asli (Model HP, Mode Sistem, Cluster 60 FPS, Jaringan).
 * 4. Zona Kanan: Command Deck 5 Tile Interaktif Ukuran Besar yang dapat dikontrol via 5-Tombol Joystick Stang:
 *    - Tile 0: Mulai / Stop Android Auto
 *    - Tile 1: Boost Anti-Redup (OFF, Soft, High, Ultra)
 *    - Tile 2: Mode Sistem (Standalone, Server, Client)
 *    - Tile 3: Kualitas Stream (1.5M s/d 16M Super HD)
 *    - Tile 4: Reset & Reconnect Soket Cluster
 * 5. HUD Loading Modal saat memulai Android Auto dengan watchdog timeout otomatis kembali ke dashboard.
 */
class EvDashboardRenderer(
    private val context: Context,
    private val onActionTriggered: (action: DashboardMenuAction, param: Int) -> Unit
) {

    enum class DashboardMenuAction {
        TOGGLE_ANDROID_AUTO,
        CYCLE_ANTI_REDUP,
        TOGGLE_APP_MODE,
        CYCLE_STREAM_QUALITY,
        CYCLE_SAFE_MARGIN,
        RECONNECT_CLUSTER
    }

    companion object {
        const val WIDTH = 960f
        const val HEIGHT = 360f

        const val COLOR_BG_TOP = 0xFF050811.toInt()
        const val COLOR_BG_BOTTOM = 0xFF0B1220.toInt()
        const val COLOR_CYAN = 0xFF00E5FF.toInt()
        const val COLOR_CYAN_DIM = 0xFF006677.toInt()
        const val COLOR_EMERALD = 0xFF00E676.toInt()
        const val COLOR_AMBER = 0xFFFFB300.toInt()
        const val COLOR_PURPLE = 0xFFA855F7.toInt()
        const val COLOR_CARD_BG = 0xD90A1124.toInt()
        const val COLOR_CARD_BORDER = 0xFF1E2D4A.toInt()
        const val COLOR_TEXT_WHITE = 0xFFFFFFFF.toInt()
        const val COLOR_TEXT_SLATE = 0xFF94A3B8.toInt()
        const val COLOR_TEXT_MUTED = 0xFF64748B.toInt()

        @Volatile
        var globalInstance: EvDashboardRenderer? = null
            private set
    }

    private val isRunning = AtomicBoolean(false)
    private var renderThread: Thread? = null

    // Menu Selection State (0 s/d 4)
    val selectedIndex = AtomicInteger(0)

    // Android Auto Loading State
    @Volatile var isAaLoading: Boolean = false
    @Volatile var aaLoadingMessage: String = "MEMULAI ANDROID AUTO..."
    @Volatile var aaLoadingStartTimeMs: Long = 0L

    // Live Telemetry & GPS Speed State
    @Volatile var currentGpsSpeedKmh: Int = 0
        private set
    private var locationManager: LocationManager? = null
    private var locationListener: LocationListener? = null

    private var batteryLevel: Int = 100
    private var isBatteryCharging: Boolean = false
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("EEE, dd MMM yyyy", Locale.getDefault())

    // Feedback Banner
    @Volatile private var feedbackMessage: String = ""
    @Volatile private var feedbackUntilMs: Long = 0L

    // Pre-allocated High-DPI Anti-Aliased Vector Paints
    private val basePaintFlags = Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG

    private val bgPaint = Paint(basePaintFlags)
    private val linePaint = Paint(basePaintFlags)
    private val cardPaint = Paint(basePaintFlags).apply {
        style = Paint.Style.FILL
        color = COLOR_CARD_BG
    }
    private val cardBorderPaint = Paint(basePaintFlags).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.6f
        color = COLOR_CARD_BORDER
    }
    private val cyanGlowPaint = Paint(basePaintFlags).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f
        color = COLOR_CYAN
    }
    private val arcGaugePaint = Paint(basePaintFlags).apply {
        style = Paint.Style.STROKE
        strokeWidth = 12f
        strokeCap = Paint.Cap.ROUND
    }
    private val textBrandPaint = Paint(basePaintFlags).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 14f
        color = COLOR_CYAN
    }
    private val textHeaderPaint = Paint(basePaintFlags).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 13f
        color = COLOR_CYAN
    }
    private val textSpeedPaint = Paint(basePaintFlags).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 86f
        color = COLOR_TEXT_WHITE
        textAlign = Paint.Align.CENTER
    }
    private val textSpeedUnitPaint = Paint(basePaintFlags).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 16f
        color = COLOR_CYAN
        textAlign = Paint.Align.CENTER
    }
    private val textSpeedGpsPaint = Paint(basePaintFlags).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 11.5f
        color = COLOR_EMERALD
        textAlign = Paint.Align.CENTER
    }
    private val textRegularPaint = Paint(basePaintFlags).apply {
        textSize = 13f
        color = COLOR_TEXT_SLATE
    }
    private val textBoldPaint = Paint(basePaintFlags).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 13.5f
        color = COLOR_TEXT_WHITE
    }
    private val tileCursorPaint = Paint(basePaintFlags).apply {
        style = Paint.Style.FILL
        color = 0x3800E5FF.toInt()
    }
    private val tileBorderActivePaint = Paint(basePaintFlags).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
        color = COLOR_CYAN
    }

    private val tempRect = RectF()
    private val tempPath = Path()

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context?, intent: Intent?) {
            if (intent == null) return
            val level = intent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
            val scale = intent.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
            if (level >= 0 && scale > 0) {
                batteryLevel = (level * 100) / scale
            }
            val status = intent.getIntExtra(BatteryManager.EXTRA_STATUS, -1)
            isBatteryCharging = status == BatteryManager.BATTERY_STATUS_CHARGING ||
                status == BatteryManager.BATTERY_STATUS_FULL
        }
    }

    init {
        globalInstance = this
        bgPaint.shader = LinearGradient(0f, 0f, 0f, HEIGHT, COLOR_BG_TOP, COLOR_BG_BOTTOM, Shader.TileMode.CLAMP)
        try {
            val filter = IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            context.registerReceiver(batteryReceiver, filter)
        } catch (_: Exception) {}

        startGpsTracking()
    }

    private fun startGpsTracking() {
        try {
            val fineGranted = ContextCompat.checkSelfPermission(
                context,
                android.Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED

            if (fineGranted) {
                locationManager = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager
                locationListener = object : LocationListener {
                    override fun onLocationChanged(loc: Location) {
                        if (loc.hasSpeed()) {
                            currentGpsSpeedKmh = (loc.speed * 3.6f).toInt().coerceAtLeast(0)
                        } else {
                            currentGpsSpeedKmh = 0
                        }
                    }
                    @Deprecated("Deprecated in Java")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                    override fun onProviderEnabled(provider: String) {}
                    override fun onProviderDisabled(provider: String) {}
                }
                locationListener?.let { listener ->
                    locationManager?.requestLocationUpdates(
                        LocationManager.GPS_PROVIDER,
                        500L,
                        0.5f,
                        listener
                    )
                    locationManager?.requestLocationUpdates(
                        LocationManager.PASSIVE_PROVIDER,
                        500L,
                        0.5f,
                        listener
                    )
                }
            }
        } catch (_: Exception) {}
    }

    private fun stopGpsTracking() {
        try {
            locationListener?.let { listener ->
                locationManager?.removeUpdates(listener)
            }
        } catch (_: Exception) {}
        locationListener = null
        locationManager = null
    }

    fun start(surface: Surface, targetFps: Int = 30) {
        if (isRunning.get()) return
        isRunning.set(true)
        renderThread = Thread({
            val frameIntervalMs = (1000L / targetFps.coerceIn(15, 60))
            while (isRunning.get() && surface.isValid) {
                val startMs = SystemClock.elapsedRealtime()
                try {
                    val canvas = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                        try {
                            surface.lockHardwareCanvas()
                        } catch (_: Exception) {
                            surface.lockCanvas(null)
                        }
                    } else {
                        surface.lockCanvas(null)
                    }

                    if (canvas != null) {
                        try {
                            drawDashboard(canvas)
                        } finally {
                            surface.unlockCanvasAndPost(canvas)
                        }
                    }
                } catch (_: Exception) {
                    // Surface sedang transisi atau di-release
                }

                val elapsed = SystemClock.elapsedRealtime() - startMs
                val sleepTime = frameIntervalMs - elapsed
                if (sleepTime > 0) {
                    SystemClock.sleep(sleepTime)
                }
            }
        }, "UMOX-EvDashboardRender").apply {
            priority = Thread.NORM_PRIORITY + 2
            start()
        }
    }

    fun stop() {
        isRunning.set(false)
        stopGpsTracking()
        try {
            context.unregisterReceiver(batteryReceiver)
        } catch (_: Exception) {}
        renderThread?.interrupt()
        renderThread = null
        if (globalInstance == this) {
            globalInstance = null
        }
    }

    // =========================================================================
    // NAVIGASI 5-TOMBOL JOYSTICK / ROTARY STANG MOTOR
    // =========================================================================

    fun onJoystickUp() {
        if (isAaLoading) {
            cancelAaStartup()
            return
        }
        val curr = selectedIndex.get()
        val next = (curr - 1 + 5) % 5
        selectedIndex.set(next)
    }

    fun onJoystickDown() {
        if (isAaLoading) {
            cancelAaStartup()
            return
        }
        val curr = selectedIndex.get()
        val next = (curr + 1) % 5
        selectedIndex.set(next)
    }

    fun onJoystickLeft() {
        if (isAaLoading) {
            cancelAaStartup()
            return
        }
        adjustValue(selectedIndex.get(), -1)
    }

    fun onJoystickRight() {
        if (isAaLoading) {
            cancelAaStartup()
            return
        }
        adjustValue(selectedIndex.get(), 1)
    }

    fun onJoystickEnter() {
        if (isAaLoading) {
            cancelAaStartup()
            return
        }
        triggerSelectedAction(selectedIndex.get())
    }

    private fun cancelAaStartup() {
        isAaLoading = false
        showFeedback("Batal memulai Android Auto")
        ScreenCastService.cancelAaLaunch()
    }

    private fun adjustValue(index: Int, delta: Int) {
        when (index) {
            0 -> triggerSelectedAction(0)
            1 -> {
                // Cycle Boost Anti-Redup: 0 (OFF), 1 (Soft), 2 (High), 3 (Ultra)
                val currentLevel = getCurrentBoostLevel()
                val nextLevel = (currentLevel + delta + 4) % 4
                applyBoostLevel(nextLevel)
                showFeedback("⚡ Boost Anti-Redup: ${getBoostLevelTitle(nextLevel)}")
                onActionTriggered(DashboardMenuAction.CYCLE_ANTI_REDUP, nextLevel)
            }
            2 -> {
                // Toggle Mode Sistem: STANDALONE <-> SERVER <-> CLIENT
                val modes = AppConfig.AppMode.values()
                val currentIdx = modes.indexOf(AppConfig.appMode)
                val nextIdx = (currentIdx + delta + modes.size) % modes.size
                AppConfig.appMode = modes[nextIdx]
                showFeedback("🔀 Mode Sistem: ${AppConfig.appMode.name}")
                onActionTriggered(DashboardMenuAction.TOGGLE_APP_MODE, nextIdx)
            }
            3 -> {
                // Cycle Kualitas Stream: 1 s/d 5
                val curr = AppConfig.streamQualityLevel
                val next = ((curr - 1 + delta + 5) % 5) + 1
                AppConfig.setStreamQualityLevel(context, next)
                showFeedback("📶 Kualitas: ${AppConfig.getQualityTitle(next)}")
                onActionTriggered(DashboardMenuAction.CYCLE_STREAM_QUALITY, next)
            }
            4 -> triggerSelectedAction(4)
        }
    }

    private fun triggerSelectedAction(index: Int) {
        when (index) {
            0 -> {
                val isRunning = ScreenCastService.currentMode == StreamMode.ANDROID_AUTO
                if (isRunning) {
                    showFeedback("⏹ Menghentikan Android Auto...")
                    onActionTriggered(DashboardMenuAction.TOGGLE_ANDROID_AUTO, 0)
                } else {
                    isAaLoading = true
                    aaLoadingMessage = "MEMULAI ANDROID AUTO..."
                    aaLoadingStartTimeMs = SystemClock.elapsedRealtime()
                    showFeedback("🚀 Menghubungkan ke Server Android Auto (5277)...")
                    onActionTriggered(DashboardMenuAction.TOGGLE_ANDROID_AUTO, 1)
                }
            }
            1 -> adjustValue(1, 1)
            2 -> adjustValue(2, 1)
            3 -> adjustValue(3, 1)
            4 -> {
                showFeedback("🔄 Mereset soket video 9528 & kontrol 9527...")
                onActionTriggered(DashboardMenuAction.RECONNECT_CLUSTER, 1)
            }
        }
    }

    private fun getCurrentBoostLevel(): Int {
        if (!OmowayViewportConfig.colorBoostEnabled) return 0
        val b = OmowayViewportConfig.boostBrightness
        return when {
            b < 0.10f -> 1
            b < 0.18f -> 2
            else -> 3
        }
    }

    private fun getBoostLevelTitle(level: Int): String {
        return when (level) {
            0 -> "OFF"
            1 -> "LV 1 (SOFT)"
            2 -> "LV 2 (HIGH)"
            3 -> "LV 3 (ULTRA)"
            else -> "OFF"
        }
    }

    private fun applyBoostLevel(level: Int) {
        when (level) {
            0 -> {
                OmowayViewportConfig.colorBoostEnabled = false
            }
            1 -> {
                OmowayViewportConfig.colorBoostEnabled = true
                OmowayViewportConfig.boostBrightness = 0.08f
                OmowayViewportConfig.boostContrast = 1.15f
                OmowayViewportConfig.boostGamma = 0.82f
                OmowayViewportConfig.boostSaturation = 1.20f
                OmowayViewportConfig.edgeSharpening = 0.25f
            }
            2 -> {
                OmowayViewportConfig.colorBoostEnabled = true
                OmowayViewportConfig.boostBrightness = 0.14f
                OmowayViewportConfig.boostContrast = 1.32f
                OmowayViewportConfig.boostGamma = 0.68f
                OmowayViewportConfig.boostSaturation = 1.35f
                OmowayViewportConfig.edgeSharpening = 0.45f
            }
            3 -> {
                OmowayViewportConfig.colorBoostEnabled = true
                OmowayViewportConfig.boostBrightness = 0.22f
                OmowayViewportConfig.boostContrast = 1.48f
                OmowayViewportConfig.boostGamma = 0.52f
                OmowayViewportConfig.boostSaturation = 1.50f
                OmowayViewportConfig.edgeSharpening = 0.60f
            }
        }
        AppConfig.saveViewportAndBoostSettings(context)
    }

    fun showFeedback(msg: String) {
        feedbackMessage = msg
        feedbackUntilMs = SystemClock.elapsedRealtime() + 2800L
    }

    fun setAaLoadingFailed(errorReason: String) {
        isAaLoading = false
        showFeedback("⚠ $errorReason")
    }

    // =========================================================================
    // RENDER UTAMA CANVAS DASHBOARD (960×360)
    // =========================================================================

    private fun drawDashboard(canvas: Canvas) {
        val now = Date()

        // 1. Background Gradient Ruang Angkasa Gelap
        canvas.drawRect(0f, 0f, WIDTH, HEIGHT, bgPaint)

        // 2. Garis Grid Dinamis & Frame Cyberpunk
        drawGridAndAccents(canvas)

        // 3. Status Bar Atas (Y: 0 s/d 36)
        drawTopStatusBar(canvas, now)

        // 4. Zona Kiri: Speedometer & EV Power Arc (X: 18..294, Y: 44..326)
        drawLeftEvGauge(canvas)

        // 5. Zona Tengah: Telemetri Perangkat & Konektivitas Asli (X: 308..622, Y: 44..326)
        drawCenterTelemetryCard(canvas)

        // 6. Zona Kanan: 5 Tile Interaktif Navigasi Joystick (X: 636..942, Y: 44..326)
        drawRightCommandDeck(canvas)

        // 7. Status Bar Bawah: Navigasi Joystick Stang & Port Status (Y: 334 s/d 360)
        drawBottomLegend(canvas)

        // 8. Dialog Modal Loading Android Auto (Jika sedang proses koneksi)
        if (isAaLoading) {
            drawAaLoadingModal(canvas)
        }

        // 9. Overlay Banner Feedback Aksi (Jika baru saja ditekan)
        if (!isAaLoading && SystemClock.elapsedRealtime() < feedbackUntilMs && feedbackMessage.isNotBlank()) {
            drawFeedbackToast(canvas, feedbackMessage)
        }
    }

    private fun drawGridAndAccents(canvas: Canvas) {
        linePaint.color = 0x1E00E5FF.toInt()
        linePaint.strokeWidth = 1.2f
        canvas.drawLine(16f, 38f, WIDTH - 16f, 38f, linePaint)
        canvas.drawLine(16f, 332f, WIDTH - 16f, 332f, linePaint)

        // Garis aksen cyan glowing di batas atas & bawah
        linePaint.color = 0xAA00E5FF.toInt()
        linePaint.strokeWidth = 2.5f
        canvas.drawLine(18f, 38f, 160f, 38f, linePaint)
        canvas.drawLine(WIDTH - 160f, 38f, WIDTH - 18f, 38f, linePaint)
    }

    private fun drawTopStatusBar(canvas: Canvas, now: Date) {
        // Logo / Title Brand
        textBrandPaint.textSize = 14f
        textBrandPaint.color = COLOR_CYAN
        canvas.drawText("UMOX // HYPER-COCKPIT 2026", 24f, 26f, textBrandPaint)

        // Indikator Subnet / Wi-Fi
        val wifiText = if (ScreenCastService.isBikeProjecting) {
            "● OMOWAY LINKED (192.168.2.1:9528)"
        } else {
            "◌ OMOWAY WAITING (5GHz 80MHz)"
        }
        textRegularPaint.textSize = 12.5f
        textRegularPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textRegularPaint.color = if (ScreenCastService.isBikeProjecting) COLOR_EMERALD else COLOR_AMBER
        canvas.drawText(wifiText, 320f, 26f, textRegularPaint)

        // Jam & Tanggal Real-time
        val timeStr = timeFormat.format(now)
        textBoldPaint.textSize = 16f
        textBoldPaint.color = COLOR_TEXT_WHITE
        canvas.drawText(timeStr, WIDTH - 240f, 26f, textBoldPaint)

        // Baterai HP
        val battText = "$batteryLevel% ${if (isBatteryCharging) "⚡" else ""}"
        textBoldPaint.color = if (batteryLevel > 20) COLOR_EMERALD else COLOR_AMBER
        textBoldPaint.textSize = 13.5f
        canvas.drawText(battText, WIDTH - 76f, 26f, textBoldPaint)
    }

    private fun drawLeftEvGauge(canvas: Canvas) {
        val left = 18f
        val top = 44f
        val right = 296f
        val bottom = 326f

        // Frame Kartu Kaca
        tempRect.set(left, top, right, bottom)
        canvas.drawRoundRect(tempRect, 12f, 12f, cardPaint)
        canvas.drawRoundRect(tempRect, 12f, 12f, cardBorderPaint)

        val cx = (left + right) / 2f
        val cy = top + 116f
        val radius = 82f

        // Outer Track Arc (Lingkaran meter daya)
        arcGaugePaint.strokeWidth = 10f
        arcGaugePaint.color = 0x2E1E2D4A.toInt()
        tempRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        canvas.drawArc(tempRect, 135f, 270f, false, arcGaugePaint)

        // Active Segment Power Arc (Gradien Cyan -> Emerald)
        val speedFactor = (currentGpsSpeedKmh / 120f).coerceIn(0.05f, 1.0f)
        val sweepAngle = 270f * speedFactor
        arcGaugePaint.color = COLOR_CYAN
        canvas.drawArc(tempRect, 135f, sweepAngle, false, arcGaugePaint)

        // Kecepatan Digital Besar
        canvas.drawText(currentGpsSpeedKmh.toString(), cx, cy + 24f, textSpeedPaint)

        // Satuan Kecepatan
        canvas.drawText("KM / H", cx, cy + 48f, textSpeedUnitPaint)

        // Keterangan Speed GPS (Jelas & Terlihat!)
        canvas.drawText("🛰 SPEED GPS", cx, cy + 66f, textSpeedGpsPaint)

        // Status Badge: [ READY ]
        val badgeW = 90f
        val badgeH = 24f
        val badgeY = bottom - 46f
        tempRect.set(cx - badgeW / 2f, badgeY, cx + badgeW / 2f, badgeY + badgeH)
        cardPaint.color = 0x2A00E676.toInt()
        canvas.drawRoundRect(tempRect, 6f, 6f, cardPaint)
        cardPaint.color = COLOR_CARD_BG

        cyanGlowPaint.color = COLOR_EMERALD
        cyanGlowPaint.strokeWidth = 1.4f
        canvas.drawRoundRect(tempRect, 6f, 6f, cyanGlowPaint)

        textBoldPaint.color = COLOR_EMERALD
        textBoldPaint.textSize = 12f
        canvas.drawText("● READY", cx - 28f, badgeY + 17f, textBoldPaint)

        // Profil Mode EV
        textRegularPaint.color = COLOR_AMBER
        textRegularPaint.textSize = 11f
        canvas.drawText("⚡ HYPER EV SPORT+", cx - 56f, bottom - 12f, textRegularPaint)
    }

    private fun drawCenterTelemetryCard(canvas: Canvas) {
        val left = 310f
        val top = 44f
        val right = 624f
        val bottom = 326f

        // Frame Kartu Kaca
        tempRect.set(left, top, right, bottom)
        canvas.drawRoundRect(tempRect, 12f, 12f, cardPaint)
        canvas.drawRoundRect(tempRect, 12f, 12f, cardBorderPaint)

        // Header
        textHeaderPaint.textSize = 13f
        textHeaderPaint.color = COLOR_CYAN
        canvas.drawText("DEVICE & LINK TELEMETRY", left + 18f, top + 26f, textHeaderPaint)

        linePaint.color = 0x2A00E5FF.toInt()
        linePaint.strokeWidth = 1.2f
        canvas.drawLine(left + 18f, top + 36f, right - 18f, top + 36f, linePaint)

        // 1. Model Perangkat HP yang Terhubung
        var yPos = top + 64f
        val devName = "${Build.MANUFACTURER.uppercase()} ${Build.MODEL}"
        drawTelemetryBlock(canvas, left + 18f, right - 18f, yPos, "DEVICE", devName, COLOR_TEXT_WHITE)

        // 2. Mode Operasional Sistem
        yPos += 46f
        val modeColor = when (AppConfig.appMode) {
            AppConfig.AppMode.STANDALONE -> COLOR_CYAN
            AppConfig.AppMode.SERVER -> COLOR_PURPLE
            AppConfig.AppMode.CLIENT -> COLOR_EMERALD
        }
        val modeDesc = when (AppConfig.appMode) {
            AppConfig.AppMode.STANDALONE -> "STANDALONE (Direct GPU Bridge)"
            AppConfig.AppMode.SERVER -> "SERVER HOST (USB/Hotspot)"
            AppConfig.AppMode.CLIENT -> "CLIENT RECEIVER (5GHz Remote)"
        }
        drawTelemetryBlock(canvas, left + 18f, right - 18f, yPos, "MODE SISTEM", modeDesc, modeColor)

        // 3. Cluster OMOWAY Socket 9528 & Engine
        yPos += 46f
        val clusterText = if (ScreenCastService.isBikeProjecting) {
            "CONNECTED (960×360 @ 60 FPS)"
        } else {
            "WAITING CONNECTION..."
        }
        val clusterColor = if (ScreenCastService.isBikeProjecting) COLOR_EMERALD else COLOR_AMBER
        drawTelemetryBlock(canvas, left + 18f, right - 18f, yPos, "HEAD UNIT LINK", clusterText, clusterColor)

        // 4. Resolusi & Bitrate Pipeline
        yPos += 46f
        val streamInfo = "${AppConfig.getQualityTitle()} • KeyInt=6 • CBR"
        drawTelemetryBlock(canvas, left + 18f, right - 18f, yPos, "STREAM BITRATE", streamInfo, COLOR_TEXT_WHITE)

        // 5. GPS & Jaringan Status
        yPos += 46f
        val netInfo = "64KB TCP • GPS ACTIVE (${currentGpsSpeedKmh} KM/H)"
        drawTelemetryBlock(canvas, left + 18f, right - 18f, yPos, "NETWORK & GPS", netInfo, COLOR_CYAN)
    }

    private fun drawTelemetryBlock(
        canvas: Canvas,
        xStart: Float,
        xEnd: Float,
        y: Float,
        label: String,
        value: String,
        valColor: Int = COLOR_TEXT_WHITE
    ) {
        textRegularPaint.textSize = 11.5f
        textRegularPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.NORMAL)
        textRegularPaint.color = COLOR_TEXT_MUTED
        canvas.drawText(label, xStart, y, textRegularPaint)

        textBoldPaint.textSize = 13.5f
        textBoldPaint.color = valColor
        canvas.drawText(value, xStart, y + 18f, textBoldPaint)
    }

    private fun drawRightCommandDeck(canvas: Canvas) {
        val left = 638f
        val top = 44f
        val right = 942f
        val bottom = 326f

        // Frame Kartu Kaca
        tempRect.set(left, top, right, bottom)
        canvas.drawRoundRect(tempRect, 12f, 12f, cardPaint)
        canvas.drawRoundRect(tempRect, 12f, 12f, cardBorderPaint)

        // Header Deck
        textHeaderPaint.textSize = 13f
        textHeaderPaint.color = COLOR_CYAN
        canvas.drawText("COMMAND TILES // JOYSTICK", left + 18f, top + 26f, textHeaderPaint)

        linePaint.color = 0x2A00E5FF.toInt()
        linePaint.strokeWidth = 1.2f
        canvas.drawLine(left + 18f, top + 36f, right - 18f, top + 36f, linePaint)

        val selected = selectedIndex.get()
        val itemHeight = 44f
        val startY = top + 46f
        val spacing = 8f

        for (i in 0..4) {
            val itemTop = startY + (i * (itemHeight + spacing))
            val itemBottom = itemTop + itemHeight
            val isCurrentSelected = (i == selected)

            tempRect.set(left + 12f, itemTop, right - 12f, itemBottom)

            if (isCurrentSelected) {
                // Background Highlight Neon Terang
                canvas.drawRoundRect(tempRect, 8f, 8f, tileCursorPaint)
                canvas.drawRoundRect(tempRect, 8f, 8f, tileBorderActivePaint)

                // Indikator panah kiri ►
                textBoldPaint.color = COLOR_CYAN
                textBoldPaint.textSize = 14f
                canvas.drawText("►", left + 20f, itemTop + 28f, textBoldPaint)
            } else {
                cardPaint.color = 0x40111D33.toInt()
                canvas.drawRoundRect(tempRect, 8f, 8f, cardPaint)
                cardPaint.color = COLOR_CARD_BG

                cardBorderPaint.color = 0x33283A5E.toInt()
                canvas.drawRoundRect(tempRect, 8f, 8f, cardBorderPaint)
                cardBorderPaint.color = COLOR_CARD_BORDER
            }

            // Teks Judul & Nilai Menu
            val textX = left + (if (isCurrentSelected) 38f else 24f)
            val (title, valueBadge, badgeColor) = getMenuItemData(i)

            textBoldPaint.textSize = 13f
            textBoldPaint.color = if (isCurrentSelected) COLOR_TEXT_WHITE else COLOR_TEXT_SLATE
            canvas.drawText(title, textX, itemTop + 28f, textBoldPaint)

            // Badge Nilai di Kanan
            textBoldPaint.textSize = 12.5f
            textBoldPaint.color = badgeColor
            val badgeWidth = textBoldPaint.measureText(valueBadge)
            canvas.drawText(valueBadge, right - 22f - badgeWidth, itemTop + 28f, textBoldPaint)
        }
    }

    private fun getMenuItemData(index: Int): Triple<String, String, Int> {
        val isAaRunning = ScreenCastService.currentMode == StreamMode.ANDROID_AUTO
        return when (index) {
            0 -> Triple(
                if (isAaRunning) "STOP ANDROID AUTO" else "START ANDROID AUTO",
                if (isAaRunning) "[ AKTIF ]" else "[ MULAI ]",
                if (isAaRunning) COLOR_EMERALD else COLOR_CYAN
            )
            1 -> Triple(
                "BOOST ANTI-REDUP",
                "[ ${getBoostLevelTitle(getCurrentBoostLevel())} ]",
                if (OmowayViewportConfig.colorBoostEnabled) COLOR_CYAN else COLOR_TEXT_MUTED
            )
            2 -> Triple(
                "SISTEM MODE",
                "[ ${AppConfig.appMode.name} ]",
                when (AppConfig.appMode) {
                    AppConfig.AppMode.STANDALONE -> COLOR_CYAN
                    AppConfig.AppMode.SERVER -> COLOR_PURPLE
                    AppConfig.AppMode.CLIENT -> COLOR_EMERALD
                }
            )
            3 -> Triple(
                "STREAM QUALITY",
                "[ ${AppConfig.streamQualityLevel} • ${AppConfig.currentBitrate / 1_000_000}M ]",
                COLOR_AMBER
            )
            4 -> Triple(
                "RECONNECT SOKET",
                "[ RESET ]",
                COLOR_AMBER
            )
            else -> Triple("MENU", "", COLOR_TEXT_WHITE)
        }
    }

    private fun drawBottomLegend(canvas: Canvas) {
        textRegularPaint.textSize = 11.5f
        textRegularPaint.typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textRegularPaint.color = COLOR_TEXT_MUTED
        canvas.drawText("JOYSTICK: [▲▼] PILIH    [◄►] UBAH NILAI    [ENTER] EKSEKUSI", 24f, HEIGHT - 12f, textRegularPaint)

        val portText = "PORT 9528 VIDEO  |  PORT 9527 CTRL  |  60 FPS ENGINE"
        val portWidth = textRegularPaint.measureText(portText)
        canvas.drawText(portText, WIDTH - 24f - portWidth, HEIGHT - 12f, textRegularPaint)
    }

    private fun drawAaLoadingModal(canvas: Canvas) {
        // Overlay Semi-Transparan Gelap
        cardPaint.color = 0xDD050811.toInt()
        tempRect.set(0f, 0f, WIDTH, HEIGHT)
        canvas.drawRect(tempRect, cardPaint)
        cardPaint.color = COLOR_CARD_BG

        // Kotak Dialog Tengah
        val boxW = 540f
        val boxH = 190f
        val boxX = (WIDTH - boxW) / 2f
        val boxY = (HEIGHT - boxH) / 2f
        tempRect.set(boxX, boxY, boxX + boxW, boxY + boxH)

        cardPaint.color = 0xF20F1B33.toInt()
        canvas.drawRoundRect(tempRect, 16f, 16f, cardPaint)
        cardPaint.color = COLOR_CARD_BG

        cyanGlowPaint.color = COLOR_CYAN
        cyanGlowPaint.strokeWidth = 2.5f
        canvas.drawRoundRect(tempRect, 16f, 16f, cyanGlowPaint)

        // Pulsing Ring Animation
        val pulse = ((SystemClock.elapsedRealtime() / 15) % 360).toFloat()
        val spinnerRadius = 26f
        val spinnerCx = WIDTH / 2f
        val spinnerCy = boxY + 50f
        tempRect.set(spinnerCx - spinnerRadius, spinnerCy - spinnerRadius, spinnerCx + spinnerRadius, spinnerCy + spinnerRadius)

        arcGaugePaint.strokeWidth = 4.5f
        arcGaugePaint.color = 0x3300E5FF.toInt()
        canvas.drawArc(tempRect, 0f, 360f, false, arcGaugePaint)

        arcGaugePaint.color = COLOR_CYAN
        canvas.drawArc(tempRect, pulse, 110f, false, arcGaugePaint)

        // Teks Judul Loading
        textBoldPaint.textSize = 17f
        textBoldPaint.color = COLOR_TEXT_WHITE
        val titleText = "MEMULAI ANDROID AUTO..."
        val titleW = textBoldPaint.measureText(titleText)
        canvas.drawText(titleText, (WIDTH - titleW) / 2f, boxY + 110f, textBoldPaint)

        // Subteks Server Status
        textRegularPaint.textSize = 13f
        textRegularPaint.color = COLOR_TEXT_SLATE
        val subW = textRegularPaint.measureText(aaLoadingMessage)
        canvas.drawText(aaLoadingMessage, (WIDTH - subW) / 2f, boxY + 138f, textRegularPaint)

        // Petunjuk Pembatalan
        textRegularPaint.textSize = 11f
        textRegularPaint.color = COLOR_TEXT_MUTED
        val cancelHint = "[ Tekan Joystick Apa Saja untuk Batalkan ]"
        val cancelW = textRegularPaint.measureText(cancelHint)
        canvas.drawText(cancelHint, (WIDTH - cancelW) / 2f, boxY + 168f, textRegularPaint)
    }

    private fun drawFeedbackToast(canvas: Canvas, message: String) {
        textBoldPaint.textSize = 13.5f
        val textWidth = textBoldPaint.measureText(message)
        val toastW = textWidth + 48f
        val toastH = 36f
        val toastX = (WIDTH - toastW) / 2f
        val toastY = HEIGHT - 56f

        tempRect.set(toastX, toastY, toastX + toastW, toastY + toastH)
        cardPaint.color = 0xF5081124.toInt()
        canvas.drawRoundRect(tempRect, 8f, 8f, cardPaint)
        cardPaint.color = COLOR_CARD_BG

        cyanGlowPaint.color = COLOR_CYAN
        cyanGlowPaint.strokeWidth = 2.0f
        canvas.drawRoundRect(tempRect, 8f, 8f, cyanGlowPaint)

        textBoldPaint.color = COLOR_CYAN
        canvas.drawText(message, toastX + 24f, toastY + 23f, textBoldPaint)
    }
}
