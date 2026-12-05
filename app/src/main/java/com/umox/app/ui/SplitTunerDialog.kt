package com.umox.app.ui

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.view.Window
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import com.google.android.material.button.MaterialButton
import com.umox.app.config.AppConfig
import com.umox.app.stream.OmowayViewportConfig
import com.umox.app.stream.ScreenCastService
import com.umox.app.stream.SplitLayout
import kotlin.math.roundToInt

/**
 * Panel pengatur rasio Split & geser area tangkap Google Maps secara live tanpa menggelapkan
 * layar pratinjau di bagian atas, sehingga pengguna dapat melihat hasil geseran secara langsung
 * baik di layar HP maupun di speedometer OMOWAY (30-60 FPS).
 */
class SplitTunerDialog(
    context: Context,
    private val onChanged: () -> Unit
) : Dialog(context) {

    companion object {
        fun show(context: Context, onChanged: () -> Unit) {
            SplitTunerDialog(context, onChanged).show()
        }
    }

    private lateinit var tvRatio: TextView
    private lateinit var sbRatio: SeekBar
    private lateinit var tvPan: TextView
    private lateinit var sbPan: SeekBar
    private lateinit var tvWidth: TextView
    private lateinit var sbWidth: SeekBar

    private lateinit var btnPresetLeft: MaterialButton
    private lateinit var btnPresetRight: MaterialButton
    private lateinit var btnPresetPip: MaterialButton
    private lateinit var btnPresetFull: MaterialButton

    private var updatingControls = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestWindowFeature(Window.FEATURE_NO_TITLE)

        val d = context.resources.displayMetrics.density
        fun dp(v: Int): Int = (v * d).roundToInt()

        val rootCard = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), dp(14), dp(16), dp(16))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#F2101218"))
                cornerRadii = floatArrayOf(
                    dp(18).toFloat(), dp(18).toFloat(),
                    dp(18).toFloat(), dp(18).toFloat(),
                    0f, 0f, 0f, 0f
                )
                setStroke(dp(1), Color.parseColor("#4DD4AF6A"))
            }
        }

        // Header Row
        val headerRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(10) }
        }

        val tvTitle = TextView(context).apply {
            text = "🎛 Atur Rasio & Geser Maps"
            setTextColor(Color.parseColor("#E6E8EC"))
            textSize = 14f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        val btnReset = makeChipButton("↺ Reset", "#191C24", "#9AA1AE", dp(32)).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(32)
            ).apply { marginEnd = dp(8) }
            setOnClickListener {
                OmowayViewportConfig.resetSplitTunerDefaults()
                AppConfig.saveSplitTunerSettings(context)
                syncControlsFromConfig()
                ScreenCastService.requestImmediateKeyFrame()
                onChanged()
            }
        }

        val btnDone = makeChipButton("Selesai", "#D4AF6A", "#0B0C10", dp(32)).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(32)
            )
            setOnClickListener {
                AppConfig.saveSplitTunerSettings(context)
                onChanged()
                dismiss()
            }
        }

        headerRow.addView(tvTitle)
        headerRow.addView(btnReset)
        headerRow.addView(btnDone)
        rootCard.addView(headerRow)

        // Slider 1: Rasio Maps vs Video (25%..65%)
        tvRatio = makeSliderLabel()
        sbRatio = makeStyledSeekBar(40)
        rootCard.addView(tvRatio)
        rootCard.addView(sbRatio)

        // Slider 2: Geser Posisi Maps (Kiri <-> Kanan) (0..100%)
        tvPan = makeSliderLabel()
        sbPan = makeStyledSeekBar(100)
        rootCard.addView(tvPan)
        rootCard.addView(sbPan)

        // Slider 3: Lebar Area Tangkap Maps (420..1120 px)
        tvWidth = makeSliderLabel()
        sbWidth = makeStyledSeekBar(700)
        rootCard.addView(tvWidth)
        rootCard.addView(sbWidth)

        // Row 4: Preset Layout Cepat
        val presetRow = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = dp(8) }
        }

        btnPresetLeft = makePresetButton("◫ Maps Kiri", SplitLayout.CINEMA_1_3_MAPS, dp(6))
        btnPresetRight = makePresetButton("◪ Maps Kanan", SplitLayout.VIDEO_LEFT_2_3, dp(6))
        btnPresetPip = makePresetButton("▣ PiP", SplitLayout.PIP_CORNER, dp(6))
        btnPresetFull = makePresetButton("▭ Full", SplitLayout.FULL_PRIMARY, 0)

        presetRow.addView(btnPresetLeft)
        presetRow.addView(btnPresetRight)
        presetRow.addView(btnPresetPip)
        presetRow.addView(btnPresetFull)
        rootCard.addView(presetRow)

        setContentView(rootCard)

        window?.apply {
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            setGravity(Gravity.BOTTOM)
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            // Jangan redupkan layar pratinjau di atas agar pengguna bisa memantau hasil geseran secara langsung
            clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND)
        }

        wireSeekBars()
        syncControlsFromConfig()
    }

    private fun makeSliderLabel(): TextView {
        val d = context.resources.displayMetrics.density
        return TextView(context).apply {
            setTextColor(Color.parseColor("#D4AF6A"))
            textSize = 11.5f
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = (6 * d).roundToInt() }
        }
    }

    private fun makeStyledSeekBar(maxVal: Int): SeekBar {
        val d = context.resources.displayMetrics.density
        return SeekBar(context).apply {
            max = maxVal
            progressTintList = ColorStateList.valueOf(Color.parseColor("#34C77B"))
            thumbTintList = ColorStateList.valueOf(Color.parseColor("#D4AF6A"))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = (4 * d).roundToInt() }
        }
    }

    private fun makeChipButton(label: String, bgHex: String, textHex: String, heightPx: Int): MaterialButton {
        val d = context.resources.displayMetrics.density
        return MaterialButton(context).apply {
            text = label
            textSize = 11f
            isAllCaps = false
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            minimumWidth = 0
            minHeight = heightPx
            minimumHeight = heightPx
            setPadding((12 * d).roundToInt(), 0, (12 * d).roundToInt(), 0)
            setTextColor(Color.parseColor(textHex))
            setTypeface(typeface, android.graphics.Typeface.BOLD)
            backgroundTintList = ColorStateList.valueOf(Color.parseColor(bgHex))
            cornerRadius = (9 * d).roundToInt()
        }
    }

    private fun makePresetButton(label: String, targetLayout: SplitLayout, endMarginPx: Int): MaterialButton {
        val d = context.resources.displayMetrics.density
        return MaterialButton(context).apply {
            text = label
            textSize = 10.5f
            isAllCaps = false
            insetTop = 0
            insetBottom = 0
            minWidth = 0
            minimumWidth = 0
            setPadding((6 * d).roundToInt(), 0, (6 * d).roundToInt(), 0)
            cornerRadius = (9 * d).roundToInt()
            layoutParams = LinearLayout.LayoutParams(0, (36 * d).roundToInt(), 1f).apply {
                marginEnd = endMarginPx
            }
            setOnClickListener {
                applyLayoutPreset(targetLayout)
            }
        }
    }

    private fun applyLayoutPreset(targetLayout: SplitLayout) {
        OmowayViewportConfig.splitLayout = targetLayout
        val ytW = if (targetLayout == SplitLayout.CINEMA_1_3_MAPS || targetLayout == SplitLayout.VIDEO_LEFT_2_3) {
            640
        } else {
            960
        }
        ScreenCastService.activeYoutubeHost?.let { host ->
            ScreenCastService.activeEncoder?.secondaryInputSurface?.let { sec ->
                host.start(sec, width = ytW, height = 360)
            }
        }
        ScreenCastService.requestImmediateKeyFrame()
        syncPresetHighlight()
        onChanged()
    }

    private fun wireSeekBars() {
        val saveOnStop: (SeekBar) -> Unit = {
            AppConfig.saveSplitTunerSettings(context)
            onChanged()
        }

        sbRatio.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (updatingControls) return
                val pct = (25 + progress).coerceIn(25, 65)
                OmowayViewportConfig.splitMapsPercent = pct
                updateSliderTexts()
                ScreenCastService.requestImmediateKeyFrame()
                onChanged()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                seekBar?.let(saveOnStop)
            }
        })

        sbPan.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (updatingControls) return
                OmowayViewportConfig.mapsCropPanFraction = (progress.coerceIn(0, 100)) / 100f
                updateSliderTexts()
                ScreenCastService.requestImmediateKeyFrame()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                seekBar?.let(saveOnStop)
            }
        })

        sbWidth.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(seekBar: SeekBar?, progress: Int, fromUser: Boolean) {
                if (updatingControls) return
                OmowayViewportConfig.mapsCropWidthPx = (420 + progress).coerceIn(420, 1120)
                updateSliderTexts()
                ScreenCastService.requestImmediateKeyFrame()
            }
            override fun onStartTrackingTouch(seekBar: SeekBar?) {}
            override fun onStopTrackingTouch(seekBar: SeekBar?) {
                seekBar?.let(saveOnStop)
            }
        })
    }

    private fun syncControlsFromConfig() {
        updatingControls = true
        sbRatio.progress = (OmowayViewportConfig.splitMapsPercent - 25).coerceIn(0, 40)
        sbPan.progress = (OmowayViewportConfig.mapsCropPanFraction * 100f).roundToInt().coerceIn(0, 100)
        sbWidth.progress = (OmowayViewportConfig.mapsCropWidthPx - 420).coerceIn(0, 700)
        updatingControls = false
        updateSliderTexts()
        syncPresetHighlight()
    }

    private fun updateSliderTexts() {
        val pct = OmowayViewportConfig.splitMapsPercent.coerceIn(25, 65)
        val panPct = (OmowayViewportConfig.mapsCropPanFraction * 100f).roundToInt().coerceIn(0, 100)
        val widthPx = OmowayViewportConfig.mapsCropWidthPx.coerceIn(420, 1120)
        tvRatio.text = "Rasio Layar: Maps ${pct}% • Video ${100 - pct}%"
        tvPan.text = "Geser Maps (Kiri ↔ Kanan): ${panPct}%"
        tvWidth.text = "Lebar Area Maps: ${widthPx}px${if (widthPx >= 1110) " (Full Utuh)" else ""}"
    }

    private fun syncPresetHighlight() {
        val cur = OmowayViewportConfig.splitLayout
        val pairs = listOf(
            btnPresetLeft to SplitLayout.CINEMA_1_3_MAPS,
            btnPresetRight to SplitLayout.VIDEO_LEFT_2_3,
            btnPresetPip to SplitLayout.PIP_CORNER,
            btnPresetFull to SplitLayout.FULL_PRIMARY
        )
        for ((btn, layout) in pairs) {
            val active = cur == layout
            btn.backgroundTintList = ColorStateList.valueOf(
                Color.parseColor(if (active) "#13221B" else "#191C24")
            )
            btn.setTextColor(Color.parseColor(if (active) "#34C77B" else "#9AA1AE"))
            btn.strokeWidth = if (active) (1 * context.resources.displayMetrics.density).roundToInt() else 0
            btn.strokeColor = ColorStateList.valueOf(Color.parseColor("#4D34C77B"))
        }
    }
}
