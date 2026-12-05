package com.umox.app.media.iptv

/**
 * Representasi satu saluran TV dari playlist DhanyTV (`dhasap/dhanytv`).
 */
data class IptvChannel(
    val id: String,
    val name: String,
    val group: String,
    val logoUrl: String,
    val streamUrl: String,
    val userAgent: String? = null,
    val referer: String? = null,
    val drmScheme: String? = null, // "clearkey" | "widevine" | null
    val drmLicenseKey: String? = null,
    var isFavorite: Boolean = false
)

/**
 * Representasi satu jadwal acara EPG XMLTV.
 */
data class EpgProgramme(
    val channelId: String,
    val title: String,
    val startMs: Long,
    val endMs: Long
)
