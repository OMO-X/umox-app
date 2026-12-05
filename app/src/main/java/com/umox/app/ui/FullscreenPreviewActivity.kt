package com.umox.app.ui

import android.annotation.SuppressLint
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Bundle
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.TextureView
import android.view.View
import android.view.WindowManager
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import com.umox.app.aa.AaHeadlessReceiver
import com.umox.app.databinding.ActivityFullscreenPreviewBinding
import com.umox.app.stream.OmowayViewportConfig
import com.umox.app.stream.ScreenCastService
import com.umox.app.stream.SplitLayout
import com.umox.app.stream.StreamMode

/**
 * Layar Pratinjau Fullscreen & Pinch-to-Zoom untuk navigasi sentuh Android Auto yang lebih nyaman di HP.
 *
 * - Mendukung cubit (pinch-to-zoom 1.0× s/d 2.5×), geser 2 jari (pan), atau mode 1-jari Geser.
 * - Mengonversi koordinat sentuh balik menggunakan matriks invers agar klik tombol Maps/Waze
 *   tetap 100% akurat walaupun layar sedang di-zoom.
 */
class FullscreenPreviewActivity : AppCompatActivity() {

    private lateinit var binding: ActivityFullscreenPreviewBinding
    private lateinit var scaleDetector: ScaleGestureDetector

    private val transformMatrix = Matrix()
    private val inverseMatrix = Matrix()
    private val touchPoint = FloatArray(2)

    private var zoomScale = 1.0f
    private var panX = 0f
    private var panY = 0f
    private var isPanMode = false
    private var isMultiTouchGesture = false
    private var lastPanFocusX = 0f
    private var lastPanFocusY = 0f
    private var isAaTouchDown = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O_MR1) {
            setShowWhenLocked(true)
            setTurnScreenOn(true)
        }
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        binding = ActivityFullscreenPreviewBinding.inflate(layoutInflater)
        setContentView(binding.root)

        hideSystemBars()
        setupTextureAndZoom()
        setupFloatingControls()
    }

    override fun onResume() {
        super.onResume()
        hideSystemBars()
        if (binding.textureFullscreenPreview.isAvailable) {
            binding.textureFullscreenPreview.surfaceTexture?.let { st ->
                OmowayViewportConfig.attachPreview(
                    st,
                    binding.textureFullscreenPreview.width,
                    binding.textureFullscreenPreview.height
                )
            }
        }
    }

    override fun onPause() {
        super.onPause()
        OmowayViewportConfig.pausePreview(binding.textureFullscreenPreview.surfaceTexture)
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (ScreenCastService.handleJoystickKeyEvent(event)) {
            return true
        }
        return super.dispatchKeyEvent(event)
    }

    private fun hideSystemBars() {
        WindowCompat.setDecorFitsSystemWindows(window, false)
        val controller = WindowInsetsControllerCompat(window, binding.root)
        controller.hide(WindowInsetsCompat.Type.systemBars())
        controller.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
    }

    @SuppressLint("ClickableViewAccessibility")
    private fun setupTextureAndZoom() {
        binding.textureFullscreenPreview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                OmowayViewportConfig.attachPreview(surfaceTexture, width, height)
                applyZoomTransform()
            }

            override fun onSurfaceTextureSizeChanged(surfaceTexture: SurfaceTexture, width: Int, height: Int) {
                OmowayViewportConfig.attachPreview(surfaceTexture, width, height)
                applyZoomTransform()
            }

            override fun onSurfaceTextureDestroyed(surfaceTexture: SurfaceTexture): Boolean {
                return OmowayViewportConfig.detachPreview(surfaceTexture)
            }

            override fun onSurfaceTextureUpdated(surfaceTexture: SurfaceTexture) {}
        }

        scaleDetector = ScaleGestureDetector(this, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
            override fun onScale(detector: ScaleGestureDetector): Boolean {
                val prevScale = zoomScale
                zoomScale = (zoomScale * detector.scaleFactor).coerceIn(1.0f, 2.5f)
                val factor = zoomScale / prevScale
                panX = detector.focusX - (detector.focusX - panX) * factor
                panY = detector.focusY - (detector.focusY - panY) * factor
                applyZoomTransform()
                return true
            }
        })

        binding.textureFullscreenPreview.setOnTouchListener { view, event ->
            scaleDetector.onTouchEvent(event)

            val pointerCount = event.pointerCount
            if (pointerCount >= 2 || scaleDetector.isInProgress) {
                if (!isMultiTouchGesture) {
                    isMultiTouchGesture = true
                    cancelAaTouchIfDown()
                    val (fx, fy) = computeFocusPoint(event)
                    lastPanFocusX = fx
                    lastPanFocusY = fy
                } else if (event.actionMasked == MotionEvent.ACTION_MOVE) {
                    val (fx, fy) = computeFocusPoint(event)
                    panX += (fx - lastPanFocusX)
                    panY += (fy - lastPanFocusY)
                    lastPanFocusX = fx
                    lastPanFocusY = fy
                    applyZoomTransform()
                }
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    isMultiTouchGesture = false
                }
                return@setOnTouchListener true
            }

            if (isMultiTouchGesture) {
                if (event.actionMasked == MotionEvent.ACTION_UP || event.actionMasked == MotionEvent.ACTION_CANCEL) {
                    isMultiTouchGesture = false
                }
                return@setOnTouchListener true
            }

            // Mode 1-jari Geser (saat di-zoom untuk menggeser area peta)
            if (isPanMode) {
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        lastPanFocusX = event.x
                        lastPanFocusY = event.y
                    }
                    MotionEvent.ACTION_MOVE -> {
                        panX += (event.x - lastPanFocusX)
                        panY += (event.y - lastPanFocusY)
                        lastPanFocusX = event.x
                        lastPanFocusY = event.y
                        applyZoomTransform()
                    }
                }
                return@setOnTouchListener true
            }

            // Mode Sentuh Android Auto / EV Dashboard dengan pemetaan invers zoom
            if (view.width <= 0 || view.height <= 0) return@setOnTouchListener false

            touchPoint[0] = event.x
            touchPoint[1] = event.y
            transformMatrix.invert(inverseMatrix)
            inverseMatrix.mapPoints(touchPoint)
            val origX = touchPoint[0]
            val origY = touchPoint[1]

            val dashboard = ScreenCastService.activeDashboardRenderer ?: EvDashboardRenderer.globalInstance
            if (ScreenCastService.currentMode == StreamMode.EV_DASHBOARD && dashboard != null) {
                if (event.actionMasked == MotionEvent.ACTION_UP) {
                    val normX = origX / view.width.toFloat()
                    val normY = origY / view.height.toFloat()
                    if (normX >= 0.60f) {
                        val tileFrac = ((normY - 0.12f) / 0.78f).coerceIn(0f, 0.99f)
                        val tileIndex = (tileFrac * EvDashboardRenderer.TOTAL_MENU_ITEMS.toFloat())
                            .toInt()
                            .coerceIn(0, EvDashboardRenderer.TOTAL_MENU_ITEMS - 1)
                        if (dashboard.selectedIndex.get() == tileIndex) {
                            dashboard.onJoystickEnter()
                        } else {
                            dashboard.selectedIndex.set(tileIndex)
                        }
                    }
                }
                return@setOnTouchListener true
            }

            val receiver = ScreenCastService.activeAaReceiver ?: return@setOnTouchListener true
            val outW = OmowayViewportConfig.outputWidth.toFloat()
            val outH = OmowayViewportConfig.outputHeight.toFloat()
            val leftFrac = OmowayViewportConfig.contentLeft / outW
            val topFrac = (if (OmowayViewportConfig.useClusterSafeMargins) OmowayViewportConfig.marginTop else 0) / outH
            val widthFrac = (OmowayViewportConfig.contentWidth / outW).coerceAtLeast(0.2f)
            val heightFrac = (OmowayViewportConfig.contentHeight / outH).coerceAtLeast(0.2f)

            val rawX = origX / view.width.toFloat()
            val rawY = origY / view.height.toFloat()
            var normX = ((rawX - leftFrac) / widthFrac).coerceIn(0f, 1f)
            val normY = ((rawY - topFrac) / heightFrac).coerceIn(0f, 1f)
            if (OmowayViewportConfig.isSecondaryVideoActive) {
                when (OmowayViewportConfig.splitLayout) {
                    SplitLayout.CINEMA_1_3_MAPS -> {
                        val mapsFrac = OmowayViewportConfig.splitMapsFraction
                        if (normX > mapsFrac + 0.005f && !isAaTouchDown) return@setOnTouchListener true
                        val localX = (normX / mapsFrac).coerceIn(0f, 1f)
                        normX = (
                            (OmowayViewportConfig.mapsActiveLeftPx +
                                localX * OmowayViewportConfig.mapsActiveWidthPx) /
                                OmowayViewportConfig.aaActiveWidth.toFloat()
                            ).coerceIn(0f, 1f)
                    }
                    SplitLayout.VIDEO_LEFT_2_3 -> {
                        val mapsFrac = OmowayViewportConfig.splitMapsFraction
                        val startFrac = 1f - mapsFrac
                        if (normX < startFrac - 0.005f && !isAaTouchDown) return@setOnTouchListener true
                        val localX = ((normX - startFrac) / mapsFrac).coerceIn(0f, 1f)
                        normX = (
                            (OmowayViewportConfig.mapsActiveLeftPx +
                                localX * OmowayViewportConfig.mapsActiveWidthPx) /
                                OmowayViewportConfig.aaActiveWidth.toFloat()
                            ).coerceIn(0f, 1f)
                    }
                    else -> {}
                }
            }

            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    isAaTouchDown = true
                    receiver.sendTouch(normX, normY, 0)
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isAaTouchDown) receiver.sendTouch(normX, normY, 2)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isAaTouchDown = false
                    receiver.sendTouch(normX, normY, 1)
                }
            }
            true
        }
    }

    private fun cancelAaTouchIfDown() {
        if (isAaTouchDown) {
            isAaTouchDown = false
            ScreenCastService.activeAaReceiver?.sendTouch(0.5f, 0.5f, 1)
        }
    }

    private fun computeFocusPoint(event: MotionEvent): Pair<Float, Float> {
        var sumX = 0f
        var sumY = 0f
        val count = event.pointerCount.coerceAtLeast(1)
        for (i in 0 until count) {
            sumX += event.getX(i)
            sumY += event.getY(i)
        }
        return (sumX / count) to (sumY / count)
    }

    private fun applyZoomTransform() {
        val w = binding.textureFullscreenPreview.width.toFloat()
        val h = binding.textureFullscreenPreview.height.toFloat()
        if (w <= 0f || h <= 0f) return

        val minPanX = w * (1f - zoomScale)
        val minPanY = h * (1f - zoomScale)
        panX = panX.coerceIn(minPanX.coerceAtMost(0f), 0f)
        panY = panY.coerceIn(minPanY.coerceAtMost(0f), 0f)

        transformMatrix.reset()
        transformMatrix.postScale(zoomScale, zoomScale)
        transformMatrix.postTranslate(panX, panY)
        binding.textureFullscreenPreview.setTransform(transformMatrix)

        binding.btnFsZoomCycle.text = String.format("🔍 %.1f×", zoomScale)
    }

    private fun setupFloatingControls() {
        val zoomPresets = floatArrayOf(1.0f, 1.4f, 1.8f, 2.2f)

        binding.btnFsZoomCycle.setOnClickListener {
            val next = zoomPresets.firstOrNull { it > zoomScale + 0.1f } ?: 1.0f
            val w = binding.textureFullscreenPreview.width.toFloat()
            val h = binding.textureFullscreenPreview.height.toFloat()
            val prevScale = zoomScale
            zoomScale = next
            if (next == 1.0f) {
                panX = 0f
                panY = 0f
            } else {
                val factor = zoomScale / prevScale
                panX = (w / 2f) - ((w / 2f) - panX) * factor
                panY = (h / 2f) - ((h / 2f) - panY) * factor
            }
            applyZoomTransform()
        }

        binding.btnFsPanToggle.setOnClickListener {
            isPanMode = !isPanMode
            if (isPanMode) {
                binding.btnFsPanToggle.text = "🖐 Geser Layar"
                binding.btnFsPanToggle.setTextColor(Color.parseColor("#E5A93C"))
            } else {
                binding.btnFsPanToggle.text = "👆 Sentuh AA"
                binding.btnFsPanToggle.setTextColor(Color.parseColor("#34C77B"))
            }
        }

        binding.btnFsResetZoom.setOnClickListener {
            zoomScale = 1.0f
            panX = 0f
            panY = 0f
            isPanMode = false
            binding.btnFsPanToggle.text = "👆 Sentuh AA"
            binding.btnFsPanToggle.setTextColor(Color.parseColor("#34C77B"))
            applyZoomTransform()
        }

        binding.btnFsVoice.setOnClickListener {
            val receiver = ScreenCastService.activeAaReceiver
            if (receiver != null) {
                receiver.triggerVoiceAssist()
                Toast.makeText(this, "Voice Command (${receiver.activeMicLabel})", Toast.LENGTH_SHORT).show()
            } else {
                Toast.makeText(this, "Mulai Android Auto terlebih dahulu", Toast.LENGTH_SHORT).show()
            }
        }

        binding.btnFsMaps.setOnClickListener {
            ScreenCastService.activeAaReceiver?.sendKey(AaHeadlessReceiver.KEYCODE_NAVIGATION)
        }

        binding.btnFsNight.setOnClickListener {
            val receiver = ScreenCastService.activeAaReceiver ?: return@setOnClickListener
            receiver.sendNightMode(!receiver.isNightModeActive)
            ScreenCastService.requestImmediateKeyFrame()
        }

        binding.btnFsToggleBar.setOnClickListener {
            val visible = binding.layoutFloatingControls.visibility == View.VISIBLE
            binding.layoutFloatingControls.visibility = if (visible) View.GONE else View.VISIBLE
        }

        binding.btnFsExit.setOnClickListener {
            finish()
        }
    }
}
