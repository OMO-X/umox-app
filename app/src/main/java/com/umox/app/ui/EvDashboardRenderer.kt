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
 * 1. Tipografi Vektor Tebal & Kontras Tinggi (Anti-Blur Chroma 4:2:0).
 * 2. Zona Kiri: Speedometer Digital Besar dengan integrasi GPS Asli (KM/H SPEED GPS),
 *    EV Power Arc, dan Status READY.
 * 3. Zona Tengah: Telemetri Perangkat & Koneksi Asli (Model HP, Mode Sistem, Link 60 FPS, GPS).
 * 4. Zona Kanan: Command Deck Carousel Mode SCROLL (3 Tile Terlihat sekaligus, Navigasi Joystick Stang,
 *    Zero Overflow, Indikator ▲/▼ dan Scrollbar Neon).
 * 5. HUD Loading Modal saat memulai Android Auto dengan watchdog timeout otomatis kembali ke dashboard.
 */
class EvDashboardRenderer(
    private val context: Context,
    private val onActionTriggered: (action: DashboardMenuAction, param: Int) -> Unit
) {

    enum class DashboardMenuAction {
        TOGGLE_ANDROID_AUTO,
        OPEN_YOUTUBE_CAST,
        OPEN_IPTV,
        TOGGLE_ECO_MODE,
        CYCLE_ANTI_REDUP,
        TOGGLE_APP_MODE,
        CYCLE_STREAM_QUALITY,
        CYCLE_SAFE_MARGIN,
        RECONNECT_CLUSTER
    }

    companion object {
        const val WIDTH = 960f
        const val HEIGHT = 360f

        const val TOTAL_MENU_ITEMS = 8

        // Luxury Automotive Obsidian & Champagne Gold Palette
        const val COLOR_BG_TOP = 0xFF08090C.toInt()
        const val COLOR_BG_BOTTOM = 0xFF0E1016.toInt()
        const val COLOR_CYAN = 0xFFD4AF6A.toInt()        // Champagne Gold primary accent
        const val COLOR_CYAN_DIM = 0xFF7A633A.toInt()
        const val COLOR_EMERALD = 0xFF34C77B.toInt()     // Sage Emerald
        const val COLOR_AMBER = 0xFFE5A93C.toInt()       // Warm Amber
        const val COLOR_PURPLE = 0xFFB89B72.toInt()      // Brushed Bronze
        const val COLOR_CARD_BG = 0xEE12141B.toInt()
        const val COLOR_CARD_BORDER = 0xFF262A34.toInt()
        const val COLOR_TEXT_WHITE = 0xFFF5F6F8.toInt()
        const val COLOR_TEXT_SLATE = 0xFF9AA1AE.toInt()
        const val COLOR_TEXT_MUTED = 0xFF636A77.toInt()

        @Volatile
        var globalInstance: EvDashboardRenderer? = null
            private set
    }

    private val isRunning = AtomicBoolean(false)
    private var renderThread: Thread? = null

    // Menu Selection State (0 s/d 5)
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
        strokeWidth = 1.8f
        color = COLOR_CARD_BORDER
    }
    private val cyanGlowPaint = Paint(basePaintFlags).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.4f
        color = COLOR_CYAN
    }
    private val arcGaugePaint = Paint(basePaintFlags).apply {
        style = Paint.Style.STROKE
        strokeWidth = 13f
        strokeCap = Paint.Cap.ROUND
    }
    private val textBrandPaint = Paint(basePaintFlags).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textSize = 14f
        color = COLOR_CYAN
    }
    private val textHeaderPaint = Paint(basePaintFlags).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textSize = 13.5f
        color = COLOR_CYAN
    }
    private val textSpeedPaint = Paint(basePaintFlags).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textSize = 92f
        color = COLOR_TEXT_WHITE
        textAlign = Paint.Align.CENTER
    }
    private val textSpeedUnitPaint = Paint(basePaintFlags).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textSize = 17f
        color = COLOR_CYAN
        textAlign = Paint.Align.CENTER
    }
    private val textSpeedGpsPaint = Paint(basePaintFlags).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textSize = 12f
        color = COLOR_EMERALD
        textAlign = Paint.Align.CENTER
    }
    private val textRegularPaint = Paint(basePaintFlags).apply {
        textSize = 13f
        color = COLOR_TEXT_SLATE
    }
    private val textBoldPaint = Paint(basePaintFlags).apply {
        typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textSize = 14f
        color = COLOR_TEXT_WHITE
    }
    private val tileCursorPaint = Paint(basePaintFlags).apply {
        style = Paint.Style.FILL
        color = 0x2BD4AF6A.toInt()
    }
    private val tileBorderActivePaint = Paint(basePaintFlags).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f
        color = COLOR_CYAN
    }
    private val scrollbarPaint = Paint(basePaintFlags).apply {
        style = Paint.Style.STROKE
        strokeWidth = 3f
        strokeCap = Paint.Cap.ROUND
        color = COLOR_CYAN
    }
    private val scrollbarTrackPaint = Paint(basePaintFlags).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
        strokeCap = Paint.Cap.ROUND
        color = 0xFF262A34.toInt()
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
                    // Surface transisi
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
    // NAVIGASI 5-TOMBOL JOYSTICK / ROTARY STANG MOTOR (MODE SCROLL CAROUSEL)
    // =========================================================================

    fun onJoystickUp() {
        if (isAaLoading) {
            cancelAaStartup()
            return
        }
        val curr = selectedIndex.get()
        val next = (curr - 1 + TOTAL_MENU_ITEMS) % TOTAL_MENU_ITEMS
        selectedIndex.set(next)
    }

    fun onJoystickDown() {
        if (isAaLoading) {
            cancelAaStartup()
            return
        }
        val curr = selectedIndex.get()
        val next = (curr + 1) % TOTAL_MENU_ITEMS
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
            1 -> triggerSelectedAction(1)
            2 -> triggerSelectedAction(2)
            3 -> {
                val nextEco = !AppConfig.ecoAntiOverheatMode
                AppConfig.setEcoAntiOverheatMode(context, nextEco)
                showFeedback(if (nextEco) "❄ Eco Anti-Panas: AKTIF" else "⚡ Eco Anti-Panas: NONAKTIF")
                onActionTriggered(DashboardMenuAction.TOGGLE_ECO_MODE, if (nextEco) 1 else 0)
            }
            4 -> {
                // Boost Anti-Redup: 0 (OFF), 1 (Soft), 2 (High), 3 (Ultra)
                val currentLevel = getCurrentBoostLevel()
                val nextLevel = (currentLevel + delta + 4) % 4
                applyBoostLevel(nextLevel)
                showFeedback("☀ Boost Anti-Redup: ${getBoostLevelTitle(nextLevel)}")
                onActionTriggered(DashboardMenuAction.CYCLE_ANTI_REDUP, nextLevel)
            }
            5 -> {
                // Mode Sistem: STANDALONE <-> SERVER <-> CLIENT
                val modes = AppConfig.AppMode.values()
                val currentIdx = modes.indexOf(AppConfig.appMode)
                val nextIdx = (currentIdx + delta + modes.size) % modes.size
                AppConfig.appMode = modes[nextIdx]
                showFeedback("🔀 Mode Sistem: ${AppConfig.appMode.name}")
                onActionTriggered(DashboardMenuAction.TOGGLE_APP_MODE, nextIdx)
            }
            6 -> {
                // Kualitas Stream: 1 s/d 5
                val curr = AppConfig.streamQualityLevel
                val next = ((curr - 1 + delta + 5) % 5) + 1
                AppConfig.setStreamQualityLevel(context, next)
                showFeedback("📶 Kualitas: ${AppConfig.getQualityTitle(next)}")
                onActionTriggered(DashboardMenuAction.CYCLE_STREAM_QUALITY, next)
            }
            7 -> triggerSelectedAction(7)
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
                    aaLoadingMessage = "Menghubungkan ke Server Head Unit (5277)..."
                    aaLoadingStartTimeMs = SystemClock.elapsedRealtime()
                    showFeedback("🧭 Menghubungkan ke Android Auto (5277)...")
                    onActionTriggered(DashboardMenuAction.TOGGLE_ANDROID_AUTO, 1)
                }
            }
            1 -> {
                showFeedback("📺 Membuka YouTube Cast Leanback...")
                onActionTriggered(DashboardMenuAction.OPEN_YOUTUBE_CAST, 1)
            }
            2 -> {
                showFeedback("📡 Membuka DhanyTV IPTV...")
                onActionTriggered(DashboardMenuAction.OPEN_IPTV, 1)
            }
            3 -> adjustValue(3, 1)
            4 -> adjustValue(4, 1)
            5 -> adjustValue(5, 1)
            6 -> adjustValue(6, 1)
            7 -> {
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

        // 1. Background Solid Gelap Antariksa (Mencegah makroblok H.264)
        canvas.drawRect(0f, 0f, WIDTH, HEIGHT, bgPaint)

        // 2. Garis Grid Dinamis & Frame Cyberpunk
        drawGridAndAccents(canvas)

        // 3. Status Bar Atas (Y: 0 s/d 36)
        drawTopStatusBar(canvas, now)

        // 4. Zona Kiri: Speedometer & EV Power Arc (X: 18..296, Y: 44..326)
        drawLeftEvGauge(canvas)

        // 5. Zona Tengah: Telemetri Perangkat & Konektivitas Asli (X: 310..624, Y: 44..326)
        drawCenterTelemetryCard(canvas)

        // 6. Zona Kanan: Command Deck MODE SCROLL (X: 638..942, Y: 44..326)
        drawRightScrollCommandDeck(canvas)

        // 7. Status Bar Bawah: Navigasi Joystick Stang & Port Status (Y: 334 s/d 360)
        drawBottomLegend(canvas)

        // 8. Dialog Modal Loading Android Auto (Menghubungkan ke port 5277 secara live tanpa black screen)
        if (isAaLoading) {
            drawAaLoadingModal(canvas)
        }

        // 9. Overlay Banner Feedback Aksi
        if (!isAaLoading && SystemClock.elapsedRealtime() < feedbackUntilMs && feedbackMessage.isNotBlank()) {
            drawFeedbackToast(canvas, feedbackMessage)
        }
    }

    private fun drawGridAndAccents(canvas: Canvas) {
        linePaint.color = 0xFF242833.toInt()
        linePaint.strokeWidth = 1.0f
        canvas.drawLine(18f, 38f, WIDTH - 18f, 38f, linePaint)
        canvas.drawLine(18f, 332f, WIDTH - 18f, 332f, linePaint)

        // Garis aksen Champagne Gold halus di batas atas
        linePaint.color = 0xAAD4AF6A.toInt()
        linePaint.strokeWidth = 2.0f
        canvas.drawLine(18f, 38f, 148f, 38f, linePaint)
        canvas.drawLine(WIDTH - 148f, 38f, WIDTH - 18f, 38f, linePaint)
    }

    private fun drawTopStatusBar(canvas: Canvas, now: Date) {
        textBrandPaint.textSize = 14f
        textBrandPaint.color = COLOR_CYAN
        canvas.drawText("UMOX • GRAND TOURER", 24f, 26f, textBrandPaint)

        // Indikator Subnet / Wi-Fi
        val wifiText = if (ScreenCastService.isBikeProjecting) {
            "● OMOWAY LINKED (192.168.2.1)"
        } else {
            "◌ OMOWAY STANDBY (5GHz)"
        }
        textRegularPaint.textSize = 12.5f
        textRegularPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textRegularPaint.color = if (ScreenCastService.isBikeProjecting) COLOR_EMERALD else COLOR_AMBER
        canvas.drawText(wifiText, 320f, 26f, textRegularPaint)

        // Jam Real-time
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

        tempRect.set(left, top, right, bottom)
        canvas.drawRoundRect(tempRect, 12f, 12f, cardPaint)
        canvas.drawRoundRect(tempRect, 12f, 12f, cardBorderPaint)

        val cx = (left + right) / 2f
        val cy = top + 116f
        val radius = 82f

        // Outer Track Arc
        arcGaugePaint.strokeWidth = 10f
        arcGaugePaint.color = 0xFF222630.toInt()
        tempRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        canvas.drawArc(tempRect, 135f, 270f, false, arcGaugePaint)

        // Active Segment Power Arc
        val speedFactor = (currentGpsSpeedKmh / 120f).coerceIn(0.05f, 1.0f)
        val sweepAngle = 270f * speedFactor
        arcGaugePaint.color = COLOR_CYAN
        canvas.drawArc(tempRect, 135f, sweepAngle, false, arcGaugePaint)

        // Angka Kecepatan Digital Besar
        canvas.drawText(currentGpsSpeedKmh.toString(), cx, cy + 26f, textSpeedPaint)

        // Satuan Kecepatan
        canvas.drawText("KM / H", cx, cy + 50f, textSpeedUnitPaint)

        // Keterangan Speed GPS Asli
        canvas.drawText("GPS TELEMETRY", cx, cy + 68f, textSpeedGpsPaint)

        // Status Badge: [ READY ]
        val badgeW = 92f
        val badgeH = 24f
        val badgeY = bottom - 46f
        tempRect.set(cx - badgeW / 2f, badgeY, cx + badgeW / 2f, badgeY + badgeH)
        cardPaint.color = 0x2234C77B.toInt()
        canvas.drawRoundRect(tempRect, 12f, 12f, cardPaint)
        cardPaint.color = COLOR_CARD_BG

        cyanGlowPaint.color = COLOR_EMERALD
        cyanGlowPaint.strokeWidth = 1.2f
        canvas.drawRoundRect(tempRect, 12f, 12f, cyanGlowPaint)

        textBoldPaint.color = COLOR_EMERALD
        textBoldPaint.textSize = 12f
        canvas.drawText("● READY", cx - 28f, badgeY + 17f, textBoldPaint)

        // Profil Mode EV
        textRegularPaint.color = COLOR_CYAN
        textRegularPaint.textSize = 11f
        val ecoLabel = if (AppConfig.ecoAntiOverheatMode) "TOURING • ECO COOL" else "TOURING • SPORT+"
        val ecoW = textRegularPaint.measureText(ecoLabel)
        canvas.drawText(ecoLabel, cx - ecoW / 2f, bottom - 12f, textRegularPaint)
    }

    private fun drawCenterTelemetryCard(canvas: Canvas) {
        val left = 310f
        val top = 44f
        val right = 624f
        val bottom = 326f

        tempRect.set(left, top, right, bottom)
        canvas.drawRoundRect(tempRect, 12f, 12f, cardPaint)
        canvas.drawRoundRect(tempRect, 12f, 12f, cardBorderPaint)

        // Header
        textHeaderPaint.textSize = 13.5f
        textHeaderPaint.color = COLOR_CYAN
        canvas.drawText("COCKPIT TELEMETRY", left + 18f, top + 26f, textHeaderPaint)

        linePaint.color = 0x2A262A34.toInt()
        linePaint.strokeWidth = 1.2f
        canvas.drawLine(left + 18f, top + 36f, right - 18f, top + 36f, linePaint)

        // 1. Model HP
        var yPos = top + 64f
        val devName = "${Build.MANUFACTURER.uppercase()} ${Build.MODEL}"
        drawTelemetryBlock(canvas, left + 18f, yPos, "DEVICE", devName, COLOR_TEXT_WHITE)

        // 2. Mode Sistem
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
        drawTelemetryBlock(canvas, left + 18f, yPos, "MODE SISTEM", modeDesc, modeColor)

        // 3. Cluster OMOWAY Socket 9528
        yPos += 46f
        val clusterText = if (ScreenCastService.isBikeProjecting) {
            "CONNECTED (960×360 @ 60 FPS)"
        } else {
            "WAITING CONNECTION..."
        }
        val clusterColor = if (ScreenCastService.isBikeProjecting) COLOR_EMERALD else COLOR_AMBER
        drawTelemetryBlock(canvas, left + 18f, yPos, "HEAD UNIT LINK", clusterText, clusterColor)

        // 4. Bitrate & Stream
        yPos += 46f
        val streamInfo = "${AppConfig.getQualityTitle()} • CBR"
        drawTelemetryBlock(canvas, left + 18f, yPos, "STREAM BITRATE", streamInfo, COLOR_TEXT_WHITE)

        // 5. GPS & Status
        yPos += 46f
        val netInfo = "64KB TCP • GPS ACTIVE (${currentGpsSpeedKmh} KM/H)"
        drawTelemetryBlock(canvas, left + 18f, yPos, "NETWORK & GPS", netInfo, COLOR_CYAN)
    }

    private fun drawTelemetryBlock(
        canvas: Canvas,
        xStart: Float,
        y: Float,
        label: String,
        value: String,
        valColor: Int = COLOR_TEXT_WHITE
    ) {
        textRegularPaint.textSize = 11.5f
        textRegularPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.NORMAL)
        textRegularPaint.color = COLOR_TEXT_MUTED
        canvas.drawText(label, xStart, y, textRegularPaint)

        textBoldPaint.textSize = 14f
        textBoldPaint.color = valColor
        canvas.drawText(value, xStart, y + 18f, textBoldPaint)
    }

    // =========================================================================
    // COMMAND DECK DALAM MODE SCROLL CAROUSEL (ZERO OVERFLOW!)
    // =========================================================================

    private fun drawRightScrollCommandDeck(canvas: Canvas) {
        val left = 638f
        val top = 44f
        val right = 942f
        val bottom = 326f

        // Frame Utama Kartu
        tempRect.set(left, top, right, bottom)
        canvas.drawRoundRect(tempRect, 12f, 12f, cardPaint)
        canvas.drawRoundRect(tempRect, 12f, 12f, cardBorderPaint)

        // Header Deck
        textHeaderPaint.textSize = 13.5f
        textHeaderPaint.color = COLOR_CYAN
        canvas.drawText("COMMAND MENU", left + 18f, top + 26f, textHeaderPaint)

        linePaint.color = 0x2A262A34.toInt()
        linePaint.strokeWidth = 1.2f
        canvas.drawLine(left + 18f, top + 36f, right - 18f, top + 36f, linePaint)

        val totalItems = TOTAL_MENU_ITEMS
        val visibleCount = 3
        val sel = selectedIndex.get()

        // Perhitungan Jendela Scroll: Menjaga item yang dipilih selalu di tengah frame
        val firstVisible = when {
            sel <= 1 -> 0
            sel >= totalItems - 2 -> totalItems - visibleCount
            else -> sel - 1
        }

        val tileHeight = 56f
        val tileSpacing = 10f
        val totalTilesHeight = (visibleCount * tileHeight) + ((visibleCount - 1) * tileSpacing)
        val tilesStartY = top + 52f

        // Indikator Panah Scroll ▲ Atas
        val arrowX = (left + right - 20f) / 2f
        textBoldPaint.textSize = 11.5f
        textBoldPaint.color = if (firstVisible > 0) COLOR_CYAN else 0x3364748B.toInt()
        val upText = "▲ SCROLL ATAS ▲"
        val upW = textBoldPaint.measureText(upText)
        canvas.drawText(upText, arrowX - upW / 2f, tilesStartY - 6f, textBoldPaint)

        // Indikator Panah Scroll ▼ Bawah
        textBoldPaint.color = if (firstVisible + visibleCount < totalItems) COLOR_CYAN else 0x3364748B.toInt()
        val downText = "▼ SCROLL BAWAH ▼"
        val downW = textBoldPaint.measureText(downText)
        canvas.drawText(downText, arrowX - downW / 2f, tilesStartY + totalTilesHeight + 16f, textBoldPaint)

        // Track & Thumb Scrollbar Neon di Sisi Kanan
        val scrollbarX = right - 14f
        val trackTop = tilesStartY
        val trackBottom = tilesStartY + totalTilesHeight
        canvas.drawLine(scrollbarX, trackTop, scrollbarX, trackBottom, scrollbarTrackPaint)

        val thumbH = totalTilesHeight * (visibleCount.toFloat() / totalItems.toFloat())
        val thumbProgress = (sel.toFloat() / (totalItems - 1).toFloat()).coerceIn(0f, 1f)
        val thumbTop = trackTop + (totalTilesHeight - thumbH) * thumbProgress
        canvas.drawLine(scrollbarX, thumbTop, scrollbarX, thumbTop + thumbH, scrollbarPaint)

        // Clip Canvas agar Tile 100% Tidak Melebihi Frame Kartu
        canvas.save()
        tempRect.set(left + 8f, top + 42f, right - 22f, bottom - 10f)
        canvas.clipRect(tempRect)

        for (k in 0 until visibleCount) {
            val itemIdx = firstVisible + k
            val itemTop = tilesStartY + (k * (tileHeight + tileSpacing))
            val itemBottom = itemTop + tileHeight
            val isCurrentSelected = (itemIdx == sel)

            tempRect.set(left + 12f, itemTop, right - 24f, itemBottom)

            if (isCurrentSelected) {
                // Background Highlight Neon Terang
                canvas.drawRoundRect(tempRect, 8f, 8f, tileCursorPaint)
                canvas.drawRoundRect(tempRect, 8f, 8f, tileBorderActivePaint)

                // Indikator panah kiri ►
                textBoldPaint.color = COLOR_CYAN
                textBoldPaint.textSize = 15f
                canvas.drawText("►", left + 20f, itemTop + 35f, textBoldPaint)
            } else {
                cardPaint.color = 0x550F1A30.toInt()
                canvas.drawRoundRect(tempRect, 8f, 8f, cardPaint)
                cardPaint.color = COLOR_CARD_BG

                cardBorderPaint.color = 0x44283A5E.toInt()
                canvas.drawRoundRect(tempRect, 8f, 8f, cardBorderPaint)
                cardBorderPaint.color = COLOR_CARD_BORDER
            }

            // Teks Judul & Nilai Menu
            val textX = left + (if (isCurrentSelected) 38f else 24f)
            val (title, valueBadge, badgeColor) = getMenuItemData(itemIdx)

            textBoldPaint.textSize = 14f
            textBoldPaint.color = if (isCurrentSelected) COLOR_TEXT_WHITE else COLOR_TEXT_SLATE
            canvas.drawText(title, textX, itemTop + 34f, textBoldPaint)

            // Badge Nilai di Kanan
            textBoldPaint.textSize = 13.5f
            textBoldPaint.color = badgeColor
            val badgeWidth = textBoldPaint.measureText(valueBadge)
            canvas.drawText(valueBadge, right - 34f - badgeWidth, itemTop + 34f, textBoldPaint)
        }

        canvas.restore()
    }

    private fun getMenuItemData(index: Int): Triple<String, String, Int> {
        val isAaRunning = ScreenCastService.currentMode == StreamMode.ANDROID_AUTO
        return when (index) {
            0 -> Triple(
                if (isAaRunning) "STOP ANDROID AUTO" else "ANDROID AUTO",
                if (isAaRunning) "[ AKTIF ]" else "[ MULAI ]",
                if (isAaRunning) COLOR_EMERALD else COLOR_CYAN
            )
            1 -> Triple(
                "YOUTUBE CAST TV",
                "[ LEANBACK ]",
                COLOR_CYAN
            )
            2 -> Triple(
                "DHANYTV IPTV",
                "[ 920+ CH ]",
                COLOR_EMERALD
            )
            3 -> Triple(
                "ECO ANTI-PANAS",
                if (AppConfig.ecoAntiOverheatMode) "[ ON ]" else "[ OFF ]",
                if (AppConfig.ecoAntiOverheatMode) COLOR_EMERALD else COLOR_AMBER
            )
            4 -> Triple(
                "ANTI-REDUP HUD",
                "[ ${getBoostLevelTitle(getCurrentBoostLevel())} ]",
                if (OmowayViewportConfig.colorBoostEnabled) COLOR_CYAN else COLOR_TEXT_MUTED
            )
            5 -> Triple(
                "SISTEM MODE",
                "[ ${AppConfig.appMode.name} ]",
                when (AppConfig.appMode) {
                    AppConfig.AppMode.STANDALONE -> COLOR_CYAN
                    AppConfig.AppMode.SERVER -> COLOR_PURPLE
                    AppConfig.AppMode.CLIENT -> COLOR_EMERALD
                }
            )
            6 -> Triple(
                "KUALITAS STREAM",
                "[ ${AppConfig.streamQualityLevel} • ${AppConfig.currentFps}fps ]",
                COLOR_AMBER
            )
            7 -> Triple(
                "RECONNECT MOTOR",
                "[ RESET ]",
                COLOR_AMBER
            )
            else -> Triple("MENU", "", COLOR_TEXT_WHITE)
        }
    }

    private fun drawBottomLegend(canvas: Canvas) {
        textRegularPaint.textSize = 11.5f
        textRegularPaint.typeface = Typeface.create(Typeface.SANS_SERIF, Typeface.BOLD)
        textRegularPaint.color = COLOR_TEXT_MUTED
        canvas.drawText("JOYSTICK: [▲▼] PILIH    [◄►] UBAH NILAI    [ENTER] EKSEKUSI", 24f, HEIGHT - 12f, textRegularPaint)

        val portText = "PORT 9528 VIDEO  |  PORT 9527 CTRL  |  ${AppConfig.currentFps} FPS ENGINE"
        val portWidth = textRegularPaint.measureText(portText)
        canvas.drawText(portText, WIDTH - 24f - portWidth, HEIGHT - 12f, textRegularPaint)
    }

    private fun drawAaLoadingModal(canvas: Canvas) {
        // Overlay Semi-Transparan Gelap di atas seluruh dashboard
        cardPaint.color = 0xDD08090C.toInt()
        tempRect.set(0f, 0f, WIDTH, HEIGHT)
        canvas.drawRect(tempRect, cardPaint)
        cardPaint.color = COLOR_CARD_BG

        // Kotak Dialog Tengah
        val boxW = 560f
        val boxH = 196f
        val boxX = (WIDTH - boxW) / 2f
        val boxY = (HEIGHT - boxH) / 2f
        tempRect.set(boxX, boxY, boxX + boxW, boxY + boxH)

        cardPaint.color = 0xF514161C.toInt()
        canvas.drawRoundRect(tempRect, 16f, 16f, cardPaint)
        cardPaint.color = COLOR_CARD_BG

        cyanGlowPaint.color = COLOR_CYAN
        cyanGlowPaint.strokeWidth = 2.0f
        canvas.drawRoundRect(tempRect, 16f, 16f, cyanGlowPaint)

        // Pulsing Ring Animation
        val pulse = ((SystemClock.elapsedRealtime() / 12) % 360).toFloat()
        val spinnerRadius = 26f
        val spinnerCx = WIDTH / 2f
        val spinnerCy = boxY + 52f
        tempRect.set(spinnerCx - spinnerRadius, spinnerCy - spinnerRadius, spinnerCx + spinnerRadius, spinnerCy + spinnerRadius)

        arcGaugePaint.strokeWidth = 4.5f
        arcGaugePaint.color = 0x33D4AF6A.toInt()
        canvas.drawArc(tempRect, 0f, 360f, false, arcGaugePaint)

        arcGaugePaint.color = COLOR_CYAN
        canvas.drawArc(tempRect, pulse, 110f, false, arcGaugePaint)

        // Teks Judul Loading
        textBoldPaint.textSize = 17.5f
        textBoldPaint.color = COLOR_TEXT_WHITE
        val titleText = "MEMULAI ANDROID AUTO..."
        val titleW = textBoldPaint.measureText(titleText)
        canvas.drawText(titleText, (WIDTH - titleW) / 2f, boxY + 114f, textBoldPaint)

        // Subteks Server Status
        textRegularPaint.textSize = 13.5f
        textRegularPaint.color = COLOR_TEXT_SLATE
        val subW = textRegularPaint.measureText(aaLoadingMessage)
        canvas.drawText(aaLoadingMessage, (WIDTH - subW) / 2f, boxY + 142f, textRegularPaint)

        // Petunjuk Pembatalan
        textRegularPaint.textSize = 11.5f
        textRegularPaint.color = COLOR_TEXT_MUTED
        val cancelHint = "[ Tekan Tombol Joystick Stang untuk Batalkan ]"
        val cancelW = textRegularPaint.measureText(cancelHint)
        canvas.drawText(cancelHint, (WIDTH - cancelW) / 2f, boxY + 172f, textRegularPaint)
    }

    private fun drawFeedbackToast(canvas: Canvas, message: String) {
        textBoldPaint.textSize = 14f
        val textWidth = textBoldPaint.measureText(message)
        val toastW = textWidth + 48f
        val toastH = 36f
        val toastX = (WIDTH - toastW) / 2f
        val toastY = HEIGHT - 56f

        tempRect.set(toastX, toastY, toastX + toastW, toastY + toastH)
        cardPaint.color = 0xF514161C.toInt()
        canvas.drawRoundRect(tempRect, 12f, 12f, cardPaint)
        cardPaint.color = COLOR_CARD_BG

        cyanGlowPaint.color = COLOR_CYAN
        cyanGlowPaint.strokeWidth = 1.5f
        canvas.drawRoundRect(tempRect, 12f, 12f, cyanGlowPaint)

        textBoldPaint.color = COLOR_CYAN
        canvas.drawText(message, toastX + 24f, toastY + 23f, textBoldPaint)
    }
}
