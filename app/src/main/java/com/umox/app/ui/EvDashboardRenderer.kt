package com.umox.app.ui

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.BatteryManager
import android.os.Build
import android.os.SystemClock
import android.view.Surface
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
 * 1. Zona Kiri: Speedometer & EV Power Dynamics (Speed Dial, Power/Regen Arc, READY status).
 * 2. Zona Tengah: Telemetri Perangkat & Jaringan Asli (Model HP, Mode Sistem, Status Port 9528, Bitrate, TCP Buffer).
 * 3. Zona Kanan: Command Deck 6 Tile Interaktif yang dapat dikontrol 100% via 5-Tombol Joystick Stang:
 *    - Tile 0: Mulai / Stop Android Auto
 *    - Tile 1: Boost Anti-Redup (OFF, Soft, High, Ultra)
 *    - Tile 2: Mode Sistem (Standalone, Server, Client)
 *    - Tile 3: Kualitas Stream (1.5M s/d 16M Super HD)
 *    - Tile 4: Margin Aman HUD (0px, 8px, 16px)
 *    - Tile 5: Reconnect Socket Cluster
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

        const val COLOR_BG_TOP = 0xFF070B14.toInt()
        const val COLOR_BG_BOTTOM = 0xFF0A111F.toInt()
        const val COLOR_CYAN = 0xFF00F0FF.toInt()
        const val COLOR_CYAN_DIM = 0xFF007788.toInt()
        const val COLOR_EMERALD = 0xFF00E676.toInt()
        const val COLOR_AMBER = 0xFFFFB800.toInt()
        const val COLOR_PURPLE = 0xFFA855F7.toInt()
        const val COLOR_CARD_BG = 0xB80E172A.toInt()
        const val COLOR_CARD_BORDER = 0xFF1E293B.toInt()
        const val COLOR_TEXT_WHITE = 0xFFFFFFFF.toInt()
        const val COLOR_TEXT_SLATE = 0xFF94A3B8.toInt()
        const val COLOR_TEXT_MUTED = 0xFF64748B.toInt()

        @Volatile
        var globalInstance: EvDashboardRenderer? = null
            private set
    }

    private val isRunning = AtomicBoolean(false)
    private var renderThread: Thread? = null

    // Menu Selection State (0 s/d 5)
    val selectedIndex = AtomicInteger(0)

    // Telemetry State
    private var batteryLevel: Int = 100
    private var isBatteryCharging: Boolean = false
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val dateFormat = SimpleDateFormat("EEE, dd MMM yyyy", Locale.getDefault())

    // Feedback Banner
    @Volatile private var feedbackMessage: String = ""
    @Volatile private var feedbackUntilMs: Long = 0L

    // Pre-allocated Drawing Objects
    private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val linePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val cardPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = COLOR_CARD_BG
    }
    private val cardBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 1.2f
        color = COLOR_CARD_BORDER
    }
    private val cyanGlowPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.0f
        color = COLOR_CYAN
    }
    private val arcGaugePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 10f
        strokeCap = Paint.Cap.ROUND
    }
    private val textHeaderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 12f
        color = COLOR_CYAN
    }
    private val textSpeedPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 72f
        color = COLOR_TEXT_WHITE
        textAlign = Paint.Align.CENTER
    }
    private val textSpeedUnitPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 13f
        color = COLOR_CYAN
        textAlign = Paint.Align.CENTER
    }
    private val textRegularPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 11f
        color = COLOR_TEXT_SLATE
    }
    private val textBoldPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
        textSize = 11f
        color = COLOR_TEXT_WHITE
    }
    private val tileCursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
        color = 0x3300F0FF.toInt()
    }
    private val tileBorderActivePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2f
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
        val curr = selectedIndex.get()
        val next = (curr - 1 + 6) % 6
        selectedIndex.set(next)
    }

    fun onJoystickDown() {
        val curr = selectedIndex.get()
        val next = (curr + 1) % 6
        selectedIndex.set(next)
    }

    fun onJoystickLeft() {
        adjustValue(selectedIndex.get(), -1)
    }

    fun onJoystickRight() {
        adjustValue(selectedIndex.get(), 1)
    }

    fun onJoystickEnter() {
        triggerSelectedAction(selectedIndex.get())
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
                // Cycle Kualitas: 1 s/d 5
                val curr = AppConfig.streamQualityLevel
                val next = ((curr - 1 + delta + 5) % 5) + 1
                AppConfig.setStreamQualityLevel(context, next)
                showFeedback("📶 Kualitas: ${AppConfig.getQualityTitle(next)}")
                onActionTriggered(DashboardMenuAction.CYCLE_STREAM_QUALITY, next)
            }
            4 -> {
                // Cycle Margin Safe HUD: 0px, 8px, 16px, 24px
                val currentMargin = OmowayViewportConfig.marginRight
                val nextMargin = if (delta > 0) {
                    when (currentMargin) {
                        0 -> 60
                        60 -> 120
                        120 -> 160
                        else -> 0
                    }
                } else {
                    when (currentMargin) {
                        160 -> 120
                        120 -> 60
                        60 -> 0
                        else -> 120
                    }
                }
                OmowayViewportConfig.marginRight = nextMargin
                OmowayViewportConfig.useClusterSafeMargins = nextMargin > 0
                AppConfig.saveViewportAndBoostSettings(context)
                showFeedback("🌓 Margin HUD Omoway: ${nextMargin}px")
                onActionTriggered(DashboardMenuAction.CYCLE_SAFE_MARGIN, nextMargin)
            }
            5 -> triggerSelectedAction(5)
        }
    }

    private fun triggerSelectedAction(index: Int) {
        when (index) {
            0 -> {
                val isRunning = ScreenCastService.currentMode == StreamMode.ANDROID_AUTO
                showFeedback(if (isRunning) "⏹ Menghentikan Android Auto..." else "🚀 Meluncurkan Android Auto 60 FPS...")
                onActionTriggered(DashboardMenuAction.TOGGLE_ANDROID_AUTO, if (isRunning) 0 else 1)
            }
            1 -> adjustValue(1, 1)
            2 -> adjustValue(2, 1)
            3 -> adjustValue(3, 1)
            4 -> adjustValue(4, 1)
            5 -> {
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

    private fun showFeedback(msg: String) {
        feedbackMessage = msg
        feedbackUntilMs = SystemClock.elapsedRealtime() + 2500L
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

        // 3. Status Bar Atas (Y: 0 s/d 34)
        drawTopStatusBar(canvas, now)

        // 4. Zona Kiri: Speedometer & EV Power Arc (X: 16..290, Y: 42..326)
        drawLeftEvGauge(canvas)

        // 5. Zona Tengah: Telemetri Perangkat & Konektivitas Asli (X: 302..616, Y: 42..326)
        drawCenterTelemetryCard(canvas)

        // 6. Zona Kanan: 6 Tile Interaktif Navigasi Joystick (X: 628..944, Y: 42..326)
        drawRightCommandDeck(canvas)

        // 7. Status Bar Bawah: Navigasi Joystick Stang & Indikator Aktif (Y: 334 s/d 360)
        drawBottomLegend(canvas)

        // 8. Overlay Banner Feedback Aksi (Jika baru saja ditekan)
        if (SystemClock.elapsedRealtime() < feedbackUntilMs && feedbackMessage.isNotBlank()) {
            drawFeedbackToast(canvas, feedbackMessage)
        }
    }

    private fun drawGridAndAccents(canvas: Canvas) {
        linePaint.color = 0x1A00F0FF.toInt()
        linePaint.strokeWidth = 1f
        // Garis batas horizontal atas & bawah
        canvas.drawLine(16f, 36f, WIDTH - 16f, 36f, linePaint)
        canvas.drawLine(16f, 332f, WIDTH - 16f, 332f, linePaint)

        // Garis aksen cyan glowing tipis di batas atas
        linePaint.color = 0x8800F0FF.toInt()
        linePaint.strokeWidth = 2f
        canvas.drawLine(16f, 36f, 180f, 36f, linePaint)
        canvas.drawLine(WIDTH - 180f, 36f, WIDTH - 16f, 36f, linePaint)
    }

    private fun drawTopStatusBar(canvas: Canvas, now: Date) {
        // Logo / Title Brand
        textHeaderPaint.textSize = 12f
        textHeaderPaint.color = COLOR_CYAN
        canvas.drawText("UMOX // HYPER-COCKPIT 2026", 24f, 24f, textHeaderPaint)

        // Indikator Subnet / Wi-Fi
        val wifiText = if (ScreenCastService.isBikeProjecting) {
            "● OMOWAY LINKED (192.168.2.1:9528)"
        } else {
            "◌ OMOWAY WAITING (5GHz 80MHz)"
        }
        textRegularPaint.textSize = 11f
        textRegularPaint.color = if (ScreenCastService.isBikeProjecting) COLOR_EMERALD else COLOR_AMBER
        canvas.drawText(wifiText, 320f, 24f, textRegularPaint)

        // Jam & Tanggal Real-time
        val timeStr = timeFormat.format(now)
        val dateStr = dateFormat.format(now)
        textBoldPaint.textSize = 13f
        textBoldPaint.color = COLOR_TEXT_WHITE
        canvas.drawText(timeStr, WIDTH - 260f, 24f, textBoldPaint)

        textRegularPaint.textSize = 10f
        textRegularPaint.color = COLOR_TEXT_SLATE
        canvas.drawText(dateStr, WIDTH - 190f, 24f, textRegularPaint)

        // Baterai HP
        val battText = "$batteryLevel% ${if (isBatteryCharging) "⚡" else ""}"
        textBoldPaint.color = if (batteryLevel > 20) COLOR_EMERALD else COLOR_AMBER
        textBoldPaint.textSize = 11f
        canvas.drawText(battText, WIDTH - 64f, 24f, textBoldPaint)
    }

    private fun drawLeftEvGauge(canvas: Canvas) {
        val left = 20f
        val top = 44f
        val right = 296f
        val bottom = 326f

        // Frame Kartu Kaca
        tempRect.set(left, top, right, bottom)
        canvas.drawRoundRect(tempRect, 10f, 10f, cardPaint)
        canvas.drawRoundRect(tempRect, 10f, 10f, cardBorderPaint)

        val cx = (left + right) / 2f
        val cy = top + 115f
        val radius = 80f

        // Outer Track Arc (Lingkaran meter daya)
        arcGaugePaint.strokeWidth = 8f
        arcGaugePaint.color = 0x221E293B.toInt()
        tempRect.set(cx - radius, cy - radius, cx + radius, cy + radius)
        canvas.drawArc(tempRect, 135f, 270f, false, arcGaugePaint)

        // Active Segment Power Arc (Gradien Cyan -> Biru -> Amber)
        arcGaugePaint.color = COLOR_CYAN
        canvas.drawArc(tempRect, 135f, 65f, false, arcGaugePaint)

        // Kecepatan Digital Besar
        canvas.drawText("0", cx, cy + 22f, textSpeedPaint)
        canvas.drawText("KM / H", cx, cy + 44f, textSpeedUnitPaint)

        // Status Badge: [ READY ]
        val badgeW = 76f
        val badgeH = 20f
        val badgeY = bottom - 56f
        tempRect.set(cx - badgeW / 2f, badgeY, cx + badgeW / 2f, badgeY + badgeH)
        cardPaint.color = 0x2600E676.toInt()
        canvas.drawRoundRect(tempRect, 4f, 4f, cardPaint)
        cardPaint.color = COLOR_CARD_BG

        cyanGlowPaint.color = COLOR_EMERALD
        cyanGlowPaint.strokeWidth = 1f
        canvas.drawRoundRect(tempRect, 4f, 4f, cyanGlowPaint)

        textBoldPaint.color = COLOR_EMERALD
        textBoldPaint.textSize = 10f
        canvas.drawText("● READY", cx - 24f, badgeY + 14f, textBoldPaint)

        // Profil Mode EV
        textRegularPaint.color = COLOR_AMBER
        textRegularPaint.textSize = 10f
        canvas.drawText("⚡ HYPER EV SPORT+", cx - 50f, bottom - 16f, textRegularPaint)
    }

    private fun drawCenterTelemetryCard(canvas: Canvas) {
        val left = 308f
        val top = 44f
        val right = 620f
        val bottom = 326f

        // Frame Kartu Kaca
        tempRect.set(left, top, right, bottom)
        canvas.drawRoundRect(tempRect, 10f, 10f, cardPaint)
        canvas.drawRoundRect(tempRect, 10f, 10f, cardBorderPaint)

        // Header
        textHeaderPaint.textSize = 11f
        textHeaderPaint.color = COLOR_CYAN
        canvas.drawText("DEVICE & LINK TELEMETRY", left + 16f, top + 24f, textHeaderPaint)

        linePaint.color = 0x2200F0FF.toInt()
        linePaint.strokeWidth = 1f
        canvas.drawLine(left + 16f, top + 34f, right - 16f, top + 34f, linePaint)

        // 1. Model Perangkat HP yang Terhubung
        var yPos = top + 56f
        drawTelemetryRow(canvas, left + 16f, right - 16f, yPos, "DEVICE", "${Build.MANUFACTURER.uppercase()} ${Build.MODEL}")

        // 2. Sistem Operasi
        yPos += 28f
        drawTelemetryRow(canvas, left + 16f, right - 16f, yPos, "ANDROID", "v${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")

        // 3. Mode Operasional
        yPos += 28f
        val modeColor = when (AppConfig.appMode) {
            AppConfig.AppMode.STANDALONE -> COLOR_CYAN
            AppConfig.AppMode.SERVER -> COLOR_PURPLE
            AppConfig.AppMode.CLIENT -> COLOR_EMERALD
        }
        drawTelemetryRow(canvas, left + 16f, right - 16f, yPos, "MODE", AppConfig.appMode.name, modeColor)

        // 4. Cluster Speedometer
        yPos += 28f
        val clusterText = if (ScreenCastService.isBikeProjecting) "CONNECTED (60 FPS)" else "CONNECTING..."
        val clusterColor = if (ScreenCastService.isBikeProjecting) COLOR_EMERALD else COLOR_AMBER
        drawTelemetryRow(canvas, left + 16f, right - 16f, yPos, "CLUSTER", clusterText, clusterColor)

        // 5. Resolusi & Bitrate Pipeline
        yPos += 28f
        drawTelemetryRow(canvas, left + 16f, right - 16f, yPos, "STREAM", "960×360 @ ${AppConfig.getQualityTitle()}")

        // 6. TCP Buffer & Latensi
        yPos += 28f
        drawTelemetryRow(canvas, left + 16f, right - 16f, yPos, "SOCKET", "64KB Low-Jitter TCP")

        // 7. Shaders Anti-Redup
        yPos += 28f
        val shaderText = if (OmowayViewportConfig.colorBoostEnabled) {
            "ACTIVE (${getBoostLevelTitle(getCurrentBoostLevel())})"
        } else {
            "DISABLED"
        }
        val shaderColor = if (OmowayViewportConfig.colorBoostEnabled) COLOR_CYAN else COLOR_TEXT_MUTED
        drawTelemetryRow(canvas, left + 16f, right - 16f, yPos, "SHADERS", shaderText, shaderColor)
    }

    private fun drawTelemetryRow(canvas: Canvas, xStart: Float, xEnd: Float, y: Float, label: String, value: String, valColor: Int = COLOR_TEXT_WHITE) {
        textRegularPaint.textSize = 10.5f
        textRegularPaint.color = COLOR_TEXT_MUTED
        canvas.drawText(label, xStart, y, textRegularPaint)

        textBoldPaint.textSize = 11f
        textBoldPaint.color = valColor
        val valWidth = textBoldPaint.measureText(value)
        canvas.drawText(value, xEnd - valWidth, y, textBoldPaint)
    }

    private fun drawRightCommandDeck(canvas: Canvas) {
        val left = 632f
        val top = 44f
        val right = 940f
        val bottom = 326f

        // Frame Kartu Kaca
        tempRect.set(left, top, right, bottom)
        canvas.drawRoundRect(tempRect, 10f, 10f, cardPaint)
        canvas.drawRoundRect(tempRect, 10f, 10f, cardBorderPaint)

        // Header Deck
        textHeaderPaint.textSize = 11f
        textHeaderPaint.color = COLOR_CYAN
        canvas.drawText("COMMAND TILES // JOYSTICK", left + 16f, top + 22f, textHeaderPaint)

        val selected = selectedIndex.get()
        val itemHeight = 38f
        val startY = top + 34f

        for (i in 0..5) {
            val itemTop = startY + (i * (itemHeight + 4f))
            val itemBottom = itemTop + itemHeight
            val isCurrentSelected = (i == selected)

            tempRect.set(left + 10f, itemTop, right - 10f, itemBottom)

            if (isCurrentSelected) {
                // Background Highlight Neon
                canvas.drawRoundRect(tempRect, 6f, 6f, tileCursorPaint)
                canvas.drawRoundRect(tempRect, 6f, 6f, tileBorderActivePaint)

                // Indikator panah kiri ►
                textBoldPaint.color = COLOR_CYAN
                textBoldPaint.textSize = 11f
                canvas.drawText("►", left + 16f, itemTop + 24f, textBoldPaint)
            } else {
                cardPaint.color = 0x33111827.toInt()
                canvas.drawRoundRect(tempRect, 6f, 6f, cardPaint)
                cardPaint.color = COLOR_CARD_BG

                cardBorderPaint.color = 0x22334155.toInt()
                canvas.drawRoundRect(tempRect, 6f, 6f, cardBorderPaint)
                cardBorderPaint.color = COLOR_CARD_BORDER
            }

            // Teks Judul & Nilai Menu
            val textX = left + (if (isCurrentSelected) 32f else 22f)
            val (title, valueBadge, badgeColor) = getMenuItemData(i)

            textBoldPaint.textSize = 10.5f
            textBoldPaint.color = if (isCurrentSelected) COLOR_TEXT_WHITE else COLOR_TEXT_SLATE
            canvas.drawText(title, textX, itemTop + 24f, textBoldPaint)

            // Badge Nilai di Kanan
            textBoldPaint.textSize = 10f
            textBoldPaint.color = badgeColor
            val badgeWidth = textBoldPaint.measureText(valueBadge)
            canvas.drawText(valueBadge, right - 22f - badgeWidth, itemTop + 24f, textBoldPaint)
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
                "[ ${AppConfig.streamQualityLevel} // ${AppConfig.currentBitrate / 1_000_000}M ]",
                COLOR_AMBER
            )
            4 -> Triple(
                "MARGIN AMAN HUD",
                "[ ${OmowayViewportConfig.marginRight}px ]",
                COLOR_CYAN
            )
            5 -> Triple(
                "RECONNECT SOKET",
                "[ RESET ]",
                COLOR_AMBER
            )
            else -> Triple("MENU", "", COLOR_TEXT_WHITE)
        }
    }

    private fun drawBottomLegend(canvas: Canvas) {
        textRegularPaint.textSize = 10f
        textRegularPaint.color = COLOR_TEXT_MUTED
        canvas.drawText("JOYSTICK: [▲▼] PILIH    [◄►] UBAH NILAI    [ENTER] EKSEKUSI", 24f, HEIGHT - 12f, textRegularPaint)

        val portText = "PORT 9528 VIDEO  |  PORT 9527 CTRL  |  60 FPS ENGINE"
        val portWidth = textRegularPaint.measureText(portText)
        canvas.drawText(portText, WIDTH - 24f - portWidth, HEIGHT - 12f, textRegularPaint)
    }

    private fun drawFeedbackToast(canvas: Canvas, message: String) {
        textBoldPaint.textSize = 12f
        val textWidth = textBoldPaint.measureText(message)
        val toastW = textWidth + 40f
        val toastH = 32f
        val toastX = (WIDTH - toastW) / 2f
        val toastY = HEIGHT - 52f

        tempRect.set(toastX, toastY, toastX + toastW, toastY + toastH)
        cardPaint.color = 0xEE0B132B.toInt()
        canvas.drawRoundRect(tempRect, 6f, 6f, cardPaint)
        cardPaint.color = COLOR_CARD_BG

        cyanGlowPaint.color = COLOR_CYAN
        cyanGlowPaint.strokeWidth = 1.5f
        canvas.drawRoundRect(tempRect, 6f, 6f, cyanGlowPaint)

        textBoldPaint.color = COLOR_CYAN
        canvas.drawText(message, toastX + 20f, toastY + 21f, textBoldPaint)
    }
}
