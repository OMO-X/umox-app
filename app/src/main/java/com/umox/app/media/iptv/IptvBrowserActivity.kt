package com.umox.app.media.iptv

import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.TextureView
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.button.MaterialButton
import com.umox.app.R
import com.umox.app.config.AppConfig
import com.umox.app.databinding.ActivityIptvBinding
import com.umox.app.databinding.ItemIptvChannelBinding
import com.umox.app.stream.OmowayViewportConfig
import com.umox.app.stream.ScreenCastService
import com.umox.app.stream.SplitLayout
import com.umox.app.stream.StreamMode
import com.umox.app.ui.FullscreenPreviewActivity
import com.umox.app.ui.SplitTunerDialog
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Browser & Pemutar IPTV DhanyTV (`dhasap/dhanytv`) yang terhubung langsung
 * ke proyeksi speedometer OMOWAY (960×360).
 */
class IptvBrowserActivity : AppCompatActivity() {

    private lateinit var binding: ActivityIptvBinding
    private lateinit var repository: DhanyTvRepository
    private lateinit var adapter: ChannelAdapter

    private var allChannels: List<IptvChannel> = emptyList()
    private var filteredChannels: List<IptvChannel> = emptyList()
    private var epgMap: Map<String, EpgProgramme> = emptyMap()
    private var selectedGroup: String = "Semua"
    private var searchQuery: String = ""

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        binding = ActivityIptvBinding.inflate(layoutInflater)
        setContentView(binding.root)

        repository = DhanyTvRepository(applicationContext)
        adapter = ChannelAdapter(
            onClick = { channel -> playChannelOnCluster(channel) },
            onToggleFav = { channel ->
                val isFav = AppConfig.toggleIptvFavorite(applicationContext, channel.streamUrl)
                channel.isFavorite = isFav
                applyFilters()
            }
        )

        binding.rvIptvChannels.layoutManager = LinearLayoutManager(this)
        binding.rvIptvChannels.adapter = adapter

        if (ScreenCastService.currentMode != StreamMode.ANDROID_AUTO &&
            ScreenCastService.currentMode != StreamMode.IPTV
        ) {
            startClusterIptvBridge()
        }
        setupPreviewTexture()
        setupControls()
        loadPlaylist(forceRefresh = false)
    }

    override fun onResume() {
        super.onResume()
        if (binding.textureIptvPreview.isAvailable && AppConfig.phonePreviewEnabled) {
            binding.textureIptvPreview.surfaceTexture?.let { st ->
                OmowayViewportConfig.attachPreview(
                    st,
                    binding.textureIptvPreview.width,
                    binding.textureIptvPreview.height
                )
            }
        }
        syncSplitButtonText()
        registerJoystickHandler()
    }

    override fun onPause() {
        super.onPause()
        OmowayViewportConfig.pausePreview(binding.textureIptvPreview.surfaceTexture)
        if (ScreenCastService.onExternalJoystickEvent != null) {
            ScreenCastService.onExternalJoystickEvent = null
        }
    }

    private fun startClusterIptvBridge() {
        val intent = Intent(this, ScreenCastService::class.java).apply {
            action = ScreenCastService.ACTION_START_IPTV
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

    private fun ensurePlayerEngine(): IptvPlayerEngine {
        val existing = ScreenCastService.activeIptvEngine
        if (existing != null) {
            existing.attachSurface(ScreenCastService.activeMediaInputSurface)
            return existing
        }
        val engine = IptvPlayerEngine(applicationContext) { statusText, _ ->
            runOnUiThread {
                binding.tvIptvNowPlaying.text = statusText
            }
        }
        engine.attachSurface(ScreenCastService.activeMediaInputSurface)
        ScreenCastService.activeIptvEngine = engine
        return engine
    }

    private fun playChannelOnCluster(channel: IptvChannel) {
        lifecycleScope.launch {
            if (ScreenCastService.currentMode == StreamMode.ANDROID_AUTO) {
                var secSurface = ScreenCastService.activeEncoder?.secondaryInputSurface
                if (secSurface == null) {
                    var tries = 0
                    while (secSurface == null && tries++ < 25) {
                        delay(100)
                        secSurface = ScreenCastService.activeEncoder?.secondaryInputSurface
                    }
                }
                if (secSurface == null) {
                    Toast.makeText(this@IptvBrowserActivity, "Surface Split Maps belum siap", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                val layout = if (OmowayViewportConfig.isSecondaryVideoActive) {
                    OmowayViewportConfig.splitLayout
                } else {
                    SplitLayout.CINEMA_1_3_MAPS
                }
                val engine = ScreenCastService.attachIptvOverlay(this@IptvBrowserActivity, layout) { statusText, _ ->
                    runOnUiThread { binding.tvIptvNowPlaying.text = statusText }
                } ?: ensurePlayerEngine()
                engine.setPlaylist(if (filteredChannels.isNotEmpty()) filteredChannels else allChannels)
                engine.attachSurface(secSurface)
                engine.playChannel(channel)
                syncSplitButtonText()
                return@launch
            }

            if (ScreenCastService.currentMode != StreamMode.IPTV || ScreenCastService.activeMediaInputSurface == null) {
                startClusterIptvBridge()
                var attempts = 0
                while (ScreenCastService.activeMediaInputSurface == null && attempts++ < 25) {
                    delay(100)
                }
            }
            val surface = ScreenCastService.activeMediaInputSurface
            if (surface == null) {
                Toast.makeText(this@IptvBrowserActivity, "Surface OMOWAY belum siap", Toast.LENGTH_SHORT).show()
                return@launch
            }
            val engine = ensurePlayerEngine()
            engine.setPlaylist(if (filteredChannels.isNotEmpty()) filteredChannels else allChannels)
            engine.attachSurface(surface)
            engine.playChannel(channel)
            ScreenCastService.requestImmediateKeyFrame()
        }
    }

    private fun setupPreviewTexture() {
        binding.textureIptvPreview.surfaceTextureListener = object : SurfaceTextureListenerAdapter() {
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
        }
    }

    private fun setupControls() {
        binding.btnIptvBack.setOnClickListener { finish() }

        binding.btnIptvFullscreen.setOnClickListener {
            startActivity(Intent(this, FullscreenPreviewActivity::class.java))
        }

        binding.btnIptvPlaylistToggle.text = if (AppConfig.iptvUseFullPlaylist) "Full (HLS+DRM)" else "OTT (HLS)"
        binding.btnIptvPlaylistToggle.setOnClickListener {
            val next = !AppConfig.iptvUseFullPlaylist
            AppConfig.setIptvUseFullPlaylist(applicationContext, next)
            binding.btnIptvPlaylistToggle.text = if (next) "Full (HLS+DRM)" else "OTT (HLS)"
            loadPlaylist(forceRefresh = false)
        }

        binding.btnIptvRefresh.setOnClickListener {
            loadPlaylist(forceRefresh = true)
        }

        binding.btnIptvPrev.setOnClickListener {
            ScreenCastService.activeIptvEngine?.prevChannel()
        }
        binding.btnIptvNext.setOnClickListener {
            ScreenCastService.activeIptvEngine?.nextChannel()
        }
        binding.btnIptvPlayPause.setOnClickListener {
            ScreenCastService.activeIptvEngine?.togglePlayPause()
        }

        binding.btnIptvSplitMaps.setOnClickListener {
            if (ScreenCastService.currentMode == StreamMode.ANDROID_AUTO) {
                if (OmowayViewportConfig.isSecondaryVideoActive) {
                    ScreenCastService.cycleSplitLayout()
                } else {
                    val engine = ScreenCastService.attachIptvOverlay(this, SplitLayout.CINEMA_1_3_MAPS) { statusText, _ ->
                        runOnUiThread { binding.tvIptvNowPlaying.text = statusText }
                    }
                    if (engine != null && engine.currentChannel == null && filteredChannels.isNotEmpty()) {
                        engine.setPlaylist(filteredChannels)
                        engine.playChannel(filteredChannels.first())
                    }
                }
                syncSplitButtonText()
            } else {
                val curCh = ScreenCastService.activeIptvEngine?.currentChannel ?: filteredChannels.firstOrNull()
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
                    val engine = ScreenCastService.attachIptvOverlay(this@IptvBrowserActivity, SplitLayout.CINEMA_1_3_MAPS) { statusText, _ ->
                        runOnUiThread { binding.tvIptvNowPlaying.text = statusText }
                    }
                    if (engine != null && curCh != null) {
                        engine.setPlaylist(if (filteredChannels.isNotEmpty()) filteredChannels else allChannels)
                        engine.playChannel(curCh)
                    }
                    syncSplitButtonText()
                }
            }
        }

        binding.btnIptvSplitTune.setOnClickListener {
            if (ScreenCastService.currentMode == StreamMode.ANDROID_AUTO && !OmowayViewportConfig.isSecondaryVideoActive) {
                val engine = ScreenCastService.attachIptvOverlay(this, SplitLayout.CINEMA_1_3_MAPS) { statusText, _ ->
                    runOnUiThread { binding.tvIptvNowPlaying.text = statusText }
                }
                if (engine != null && engine.currentChannel == null && filteredChannels.isNotEmpty()) {
                    engine.setPlaylist(filteredChannels)
                    engine.playChannel(filteredChannels.first())
                }
                syncSplitButtonText()
            } else if (ScreenCastService.currentMode != StreamMode.ANDROID_AUTO) {
                Toast.makeText(this, "Tekan 'Maps + TV' dulu agar preview Split tampil saat mengatur", Toast.LENGTH_SHORT).show()
            }
            SplitTunerDialog.show(this) { syncSplitButtonText() }
        }

        binding.etIptvSearch.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
                searchQuery = s?.toString().orEmpty().trim()
                applyFilters()
            }
            override fun afterTextChanged(s: Editable?) {}
        })
    }

    private fun loadPlaylist(forceRefresh: Boolean) {
        binding.tvIptvCount.text = "Mengunduh playlist DhanyTV..."
        lifecycleScope.launch {
            try {
                val channels = repository.loadChannels(AppConfig.iptvUseFullPlaylist, forceRefresh)
                allChannels = channels
                buildGroupChips(channels)
                applyFilters()
                binding.tvIptvCount.text = "${channels.size} Channel DhanyTV siap"

                // Muat EPG di latar belakang tanpa memblokir UI
                val loadedEpg = try {
                    repository.loadCurrentEpgMap(forceRefresh)
                } catch (_: Exception) {
                    emptyMap()
                }
                if (loadedEpg.isNotEmpty()) {
                    epgMap = loadedEpg
                    adapter.notifyDataSetChanged()
                }
            } catch (e: Exception) {
                binding.tvIptvCount.text = "Gagal memuat playlist: ${e.message}"
                Toast.makeText(this@IptvBrowserActivity, "Gagal memuat DhanyTV: ${e.message}", Toast.LENGTH_LONG).show()
            }
        }
    }

    private fun buildGroupChips(channels: List<IptvChannel>) {
        val groups = ArrayList<String>()
        groups.add("Semua")
        groups.add("Favorit")
        channels.map { it.group }.distinct().sorted().forEach { groups.add(it) }

        binding.layoutIptvGroups.removeAllViews()
        for (g in groups) {
            val btn = MaterialButton(this).apply {
                text = g
                textSize = 10.5f
                isAllCaps = false
                insetTop = 0
                insetBottom = 0
                cornerRadius = (16 * resources.displayMetrics.density).toInt()
                setPadding(24, 4, 24, 4)
                val isSelected = g == selectedGroup
                setTextColor(Color.parseColor(if (isSelected) "#090A0D" else "#E6E8EC"))
                backgroundTintList = ColorStateList.valueOf(
                    Color.parseColor(if (isSelected) "#D4AF6A" else "#191C24")
                )
                setOnClickListener {
                    selectedGroup = g
                    buildGroupChips(allChannels)
                    applyFilters()
                }
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                (32 * resources.displayMetrics.density).toInt()
            ).apply {
                marginEnd = 12
            }
            binding.layoutIptvGroups.addView(btn, lp)
        }
    }

    private fun applyFilters() {
        val q = searchQuery.lowercase()
        filteredChannels = allChannels.filter { ch ->
            val groupMatch = when (selectedGroup) {
                "Semua" -> true
                "Favorit" -> ch.isFavorite
                else -> ch.group == selectedGroup
            }
            val searchMatch = q.isEmpty() ||
                ch.name.lowercase().contains(q) ||
                ch.group.lowercase().contains(q)
            groupMatch && searchMatch
        }
        adapter.submitList(filteredChannels)
        ScreenCastService.activeIptvEngine?.setPlaylist(filteredChannels)
    }

    private fun syncSplitButtonText() {
        val mapsPct = OmowayViewportConfig.splitMapsPercent.coerceIn(25, 65)
        val vidPct = 100 - mapsPct
        binding.btnIptvSplitMaps.text = when {
            ScreenCastService.currentMode != StreamMode.ANDROID_AUTO -> "🗺️ Maps + TV"
            !OmowayViewportConfig.isSecondaryVideoActive -> "🗺️ Maps + TV"
            OmowayViewportConfig.splitLayout == SplitLayout.CINEMA_1_3_MAPS -> "◫ $mapsPct:$vidPct"
            OmowayViewportConfig.splitLayout == SplitLayout.VIDEO_LEFT_2_3 -> "◪ $vidPct:$mapsPct"
            OmowayViewportConfig.splitLayout == SplitLayout.PIP_CORNER -> "▣ PiP"
            else -> "▭ Full Maps"
        }
    }

    private fun registerJoystickHandler() {
        ScreenCastService.onExternalJoystickEvent = { event ->
            if (event.action == KeyEvent.ACTION_DOWN) {
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_PAGE_UP, KeyEvent.KEYCODE_BUTTON_L1,
                    KeyEvent.KEYCODE_VOLUME_UP, KeyEvent.KEYCODE_MEDIA_PREVIOUS, KeyEvent.KEYCODE_DPAD_LEFT -> {
                        runOnUiThread { ScreenCastService.activeIptvEngine?.prevChannel() }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_PAGE_DOWN, KeyEvent.KEYCODE_BUTTON_R1,
                    KeyEvent.KEYCODE_VOLUME_DOWN, KeyEvent.KEYCODE_MEDIA_NEXT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                        runOnUiThread { ScreenCastService.activeIptvEngine?.nextChannel() }
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER,
                    KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_BUTTON_A -> {
                        runOnUiThread { ScreenCastService.activeIptvEngine?.togglePlayPause() }
                        true
                    }
                    else -> false
                }
            } else {
                true
            }
        }
    }

    private open class SurfaceTextureListenerAdapter : TextureView.SurfaceTextureListener {
        override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {}
        override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
        override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
        override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
    }

    private inner class ChannelAdapter(
        private val onClick: (IptvChannel) -> Unit,
        private val onToggleFav: (IptvChannel) -> Unit
    ) : RecyclerView.Adapter<ChannelAdapter.ChannelHolder>() {

        private var items: List<IptvChannel> = emptyList()

        fun submitList(newList: List<IptvChannel>) {
            items = newList
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ChannelHolder {
            val b = ItemIptvChannelBinding.inflate(LayoutInflater.from(parent.context), parent, false)
            return ChannelHolder(b)
        }

        override fun getItemCount(): Int = items.size

        override fun onBindViewHolder(holder: ChannelHolder, position: Int) {
            val ch = items[position]
            holder.binding.tvChannelName.text = ch.name
            val badgeText = when {
                ch.drmScheme != null -> ch.drmScheme.uppercase()
                ch.streamUrl.contains(".mpd", ignoreCase = true) -> "DASH"
                else -> "HLS"
            }
            holder.binding.tvChannelBadge.text = badgeText
            holder.binding.tvChannelBadge.setTextColor(
                Color.parseColor(if (ch.drmScheme != null) "#E5A93C" else "#34C77B")
            )

            val epg = epgMap[ch.id]
            holder.binding.tvChannelMeta.text = if (epg != null) {
                "${ch.group} • Sedang tayang: ${epg.title}"
            } else {
                ch.group
            }

            holder.binding.btnChannelFav.text = if (ch.isFavorite) "★" else "☆"
            holder.binding.btnChannelFav.setOnClickListener { onToggleFav(ch) }
            holder.binding.root.setOnClickListener { onClick(ch) }
        }

        inner class ChannelHolder(val binding: ItemIptvChannelBinding) : RecyclerView.ViewHolder(binding.root)
    }
}
