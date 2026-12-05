package com.umox.app.media.iptv

import android.content.Context
import android.util.Base64
import android.util.Log
import android.view.Surface
import androidx.annotation.OptIn
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.drm.DefaultDrmSessionManager
import androidx.media3.exoplayer.drm.FrameworkMediaDrm
import androidx.media3.exoplayer.drm.HttpMediaDrmCallback
import androidx.media3.exoplayer.drm.LocalMediaDrmCallback
import androidx.media3.exoplayer.hls.HlsMediaSource
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.source.MediaSource
import org.json.JSONArray
import org.json.JSONObject

/**
 * Mesin Pemutar IPTV berbasis AndroidX Media3 (ExoPlayer) dengan dukungan HLS, DASH,
 * dan ClearKey / Widevine DRM dari DhanyTV.
 *
 * Merender video secara **Zero-Copy** langsung ke `Surface` milik `MediaEncoder` (960×360)
 * agar diproyeksikan ke speedometer OMOWAY (lengkap dengan Margin Aman HUD & Boost Anti-Redup),
 * sementara audio diputar normal ke Intercom Bluetooth / speaker HP.
 */
@OptIn(UnstableApi::class)
class IptvPlayerEngine(
    private val context: Context,
    private val onStateChanged: (statusText: String, isPlaying: Boolean) -> Unit
) {
    companion object {
        private const val TAG = "IptvPlayerEngine"
    }

    private var exoPlayer: ExoPlayer? = null
    private var outputSurface: Surface? = null
    private var playlist: List<IptvChannel> = emptyList()
    private var currentIndex: Int = -1

    val currentChannel: IptvChannel?
        get() = playlist.getOrNull(currentIndex)

    fun attachSurface(surface: Surface?) {
        outputSurface = surface
        exoPlayer?.setVideoSurface(surface)
    }

    fun setPlaylist(channels: List<IptvChannel>) {
        playlist = channels
    }

    fun playChannel(channel: IptvChannel) {
        val idx = playlist.indexOfFirst { it.streamUrl == channel.streamUrl }
        if (idx >= 0) currentIndex = idx

        val player = ensurePlayer()
        val ua = channel.userAgent?.takeIf { it.isNotBlank() } ?: "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36"
        val headers = HashMap<String, String>()
        channel.referer?.takeIf { it.isNotBlank() }?.let { headers["Referer"] = it }

        val dataSourceFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(ua)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
            .apply {
                if (headers.isNotEmpty()) setDefaultRequestProperties(headers)
            }

        val mediaSource = buildMediaSource(channel, dataSourceFactory)
        player.setVideoSurface(outputSurface)
        player.setMediaSource(mediaSource)
        player.prepare()
        player.playWhenReady = true
        onStateChanged("Memuat: ${channel.name}...", true)
    }

    fun nextChannel() {
        if (playlist.isEmpty()) return
        currentIndex = (currentIndex + 1) % playlist.size
        playChannel(playlist[currentIndex])
    }

    fun prevChannel() {
        if (playlist.isEmpty()) return
        currentIndex = if (currentIndex <= 0) playlist.size - 1 else currentIndex - 1
        playChannel(playlist[currentIndex])
    }

    fun togglePlayPause(): Boolean {
        val player = exoPlayer ?: return false
        val nextPlay = !player.playWhenReady
        player.playWhenReady = nextPlay
        val name = currentChannel?.name ?: "IPTV"
        onStateChanged(if (nextPlay) "▶ $name" else "⏸ Dijeda: $name", nextPlay)
        return nextPlay
    }

    fun release() {
        try {
            exoPlayer?.setVideoSurface(null)
            exoPlayer?.stop()
            exoPlayer?.release()
        } catch (_: Exception) {}
        exoPlayer = null
    }

    private fun ensurePlayer(): ExoPlayer {
        val existing = exoPlayer
        if (existing != null) return existing

        val created = ExoPlayer.Builder(context).build().apply {
            addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(playbackState: Int) {
                    val ch = currentChannel?.name ?: "IPTV"
                    when (playbackState) {
                        Player.STATE_BUFFERING -> onStateChanged("Buffering: $ch...", playWhenReady)
                        Player.STATE_READY -> onStateChanged(
                            if (playWhenReady) "▶ Live: $ch" else "⏸ Dijeda: $ch",
                            playWhenReady
                        )
                        Player.STATE_ENDED -> onStateChanged("Stream selesai: $ch", false)
                        Player.STATE_IDLE -> Unit
                    }
                }

                override fun onPlayerError(error: PlaybackException) {
                    Log.w(TAG, "ExoPlayer error: ${error.message}")
                    onStateChanged("✖ Gagal memutar: ${error.errorCodeName}", false)
                }
            })
        }
        exoPlayer = created
        return created
    }

    private fun buildMediaSource(
        channel: IptvChannel,
        dataSourceFactory: DefaultHttpDataSource.Factory
    ): MediaSource {
        val mediaItem = MediaItem.fromUri(channel.streamUrl)
        val drmSessionManager = buildDrmSessionManager(channel, dataSourceFactory)

        val lowerUrl = channel.streamUrl.lowercase()
        return when {
            lowerUrl.contains(".m3u8") -> {
                val factory = HlsMediaSource.Factory(dataSourceFactory)
                if (drmSessionManager != null) {
                    factory.setDrmSessionManagerProvider { drmSessionManager }
                }
                factory.createMediaSource(mediaItem)
            }
            lowerUrl.contains(".mpd") || channel.drmScheme != null -> {
                val factory = DashMediaSource.Factory(dataSourceFactory)
                if (drmSessionManager != null) {
                    factory.setDrmSessionManagerProvider { drmSessionManager }
                }
                factory.createMediaSource(mediaItem)
            }
            else -> {
                val factory = DefaultMediaSourceFactory(dataSourceFactory)
                if (drmSessionManager != null) {
                    factory.setDrmSessionManagerProvider { drmSessionManager }
                }
                factory.createMediaSource(mediaItem)
            }
        }
    }

    private fun buildDrmSessionManager(
        channel: IptvChannel,
        dataSourceFactory: DefaultHttpDataSource.Factory
    ): DefaultDrmSessionManager? {
        val scheme = channel.drmScheme?.lowercase() ?: return null
        val keyStr = channel.drmLicenseKey?.trim() ?: return null

        return try {
            when (scheme) {
                "clearkey" -> {
                    val jwkJson = convertClearKeyToJwkJson(keyStr) ?: return null
                    val callback = LocalMediaDrmCallback(jwkJson.toByteArray(Charsets.UTF_8))
                    DefaultDrmSessionManager.Builder()
                        .setUuidAndExoMediaDrmProvider(C.CLEARKEY_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                        .build(callback)
                }
                "widevine" -> {
                    if (!keyStr.startsWith("http")) return null
                    val callback = HttpMediaDrmCallback(keyStr, dataSourceFactory)
                    DefaultDrmSessionManager.Builder()
                        .setUuidAndExoMediaDrmProvider(C.WIDEVINE_UUID, FrameworkMediaDrm.DEFAULT_PROVIDER)
                        .build(callback)
                }
                else -> null
            }
        } catch (e: Exception) {
            Log.w(TAG, "Gagal konfigurasi DRM ($scheme): ${e.message}")
            null
        }
    }

    /**
     * Mengubah format `kidHex:keyHex` (atau `kid1:key1,kid2:key2` / JWK JSON) menjadi JWK ClearKey JSON.
     */
    private fun convertClearKeyToJwkJson(rawKey: String): String? {
        if (rawKey.startsWith("{")) return rawKey
        val keysArr = JSONArray()
        for (pair in rawKey.split(",")) {
            val parts = pair.trim().split(":")
            if (parts.size != 2) continue
            val kidBytes = hexToBytes(parts[0].trim()) ?: continue
            val keyBytes = hexToBytes(parts[1].trim()) ?: continue
            val kidB64 = Base64.encodeToString(kidBytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            val keyB64 = Base64.encodeToString(keyBytes, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP)
            keysArr.put(
                JSONObject().apply {
                    put("kty", "oct")
                    put("k", keyB64)
                    put("kid", kidB64)
                }
            )
        }
        if (keysArr.length() == 0) return null
        return JSONObject().apply {
            put("keys", keysArr)
            put("type", "temporary")
        }.toString()
    }

    private fun hexToBytes(hex: String): ByteArray? {
        val clean = hex.replace("-", "")
        if (clean.length % 2 != 0 || clean.isEmpty()) return null
        return try {
            ByteArray(clean.length / 2) { idx ->
                clean.substring(idx * 2, idx * 2 + 2).toInt(16).toByte()
            }
        } catch (_: Exception) {
            null
        }
    }
}
