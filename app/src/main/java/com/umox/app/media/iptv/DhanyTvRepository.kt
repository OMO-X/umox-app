package com.umox.app.media.iptv

import android.content.Context
import android.util.Xml
import com.umox.app.config.AppConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedReader
import java.io.File
import java.io.FileInputStream
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * Repositori & Parser M3U + XMLTV EPG untuk playlist **dhasap/dhanytv**.
 *
 * - Mendukung playlist Full (`dhanytv.m3u`: HLS + DASH/ClearKey DRM) dan OTT (`dhanytv-ott.m3u`: HLS Non-DRM).
 * - Mendukung `#EXTINF` atribut (`tvg-id`, `tvg-name`, `tvg-logo`, `group-title`),
 *   `#KODIPROP:inputstream.adaptive.license_type` / `license_key`, `#EXTVLCOPT:http-user-agent` / `http-referrer`,
 *   serta parameter pipe URL (`|User-Agent=...&Referer=...`).
 * - Menyimpan cache di disk (`cacheDir`) selama 12 jam agar startup instan & hemat kuota/baterai.
 */
class DhanyTvRepository(private val context: Context) {

    companion object {
        const val URL_FULL_M3U = "https://raw.githubusercontent.com/dhasap/dhanytv/main/dhanytv.m3u"
        const val URL_OTT_M3U = "https://raw.githubusercontent.com/dhasap/dhanytv/main/dhanytv-ott.m3u"
        const val URL_EPG_XML = "https://raw.githubusercontent.com/dhasap/dhanytv/main/epg.xml"
        private const val CACHE_TTL_MS = 12L * 60L * 60L * 1000L // 12 jam
    }

    suspend fun loadChannels(useFullPlaylist: Boolean, forceRefresh: Boolean = false): List<IptvChannel> =
        withContext(Dispatchers.IO) {
            val url = if (useFullPlaylist) URL_FULL_M3U else URL_OTT_M3U
            val cacheFile = File(context.cacheDir, if (useFullPlaylist) "dhanytv_full.m3u" else "dhanytv_ott.m3u")
            val text = fetchTextWithCache(url, cacheFile, forceRefresh)
            parseM3u(text)
        }

    suspend fun loadCurrentEpgMap(forceRefresh: Boolean = false): Map<String, EpgProgramme> =
        withContext(Dispatchers.IO) {
            val cacheFile = File(context.cacheDir, "dhanytv_epg.xml")
            if (forceRefresh || !cacheFile.exists() || (System.currentTimeMillis() - cacheFile.lastModified()) > CACHE_TTL_MS) {
                downloadToFile(URL_EPG_XML, cacheFile)
            }
            if (!cacheFile.exists()) return@withContext emptyMap()
            parseStreamingEpg(cacheFile)
        }

    private fun fetchTextWithCache(url: String, cacheFile: File, forceRefresh: Boolean): String {
        val expired = !cacheFile.exists() || (System.currentTimeMillis() - cacheFile.lastModified()) > CACHE_TTL_MS
        if (forceRefresh || expired) {
            try {
                downloadToFile(url, cacheFile)
            } catch (e: Exception) {
                if (!cacheFile.exists()) throw e
            }
        }
        return cacheFile.readText(Charsets.UTF_8)
    }

    private fun downloadToFile(urlStr: String, target: File) {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            connectTimeout = 10_000
            readTimeout = 20_000
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "UMOX-Auto/2.3")
        }
        try {
            val code = conn.responseCode
            if (code !in 200..299) {
                throw IllegalStateException("HTTP $code saat mengunduh $urlStr")
            }
            val tmp = File(target.parentFile, "${target.name}.tmp")
            conn.inputStream.use { input ->
                tmp.outputStream().use { output ->
                    input.copyTo(output, bufferSize = 16384)
                }
            }
            if (target.exists()) target.delete()
            tmp.renameTo(target)
        } finally {
            conn.disconnect()
        }
    }

    private fun parseM3u(content: String): List<IptvChannel> {
        val channels = ArrayList<IptvChannel>(1024)
        val favs = AppConfig.iptvFavoriteUrls

        var pendingId = ""
        var pendingName = ""
        var pendingGroup = "Umum"
        var pendingLogo = ""
        var pendingUa: String? = null
        var pendingRef: String? = null
        var pendingDrmScheme: String? = null
        var pendingDrmKey: String? = null
        var hasExtInf = false

        val reader = BufferedReader(InputStreamReader(content.byteInputStream(Charsets.UTF_8)))
        var line: String?
        while (reader.readLine().also { line = it } != null) {
            val raw = line!!.trim()
            if (raw.isEmpty()) continue

            when {
                raw.startsWith("#EXTINF:", ignoreCase = true) -> {
                    hasExtInf = true
                    pendingUa = null
                    pendingRef = null
                    pendingDrmScheme = null
                    pendingDrmKey = null

                    pendingId = extractAttr(raw, "tvg-id")
                    val tvgName = extractAttr(raw, "tvg-name")
                    pendingLogo = extractAttr(raw, "tvg-logo")
                    pendingGroup = extractAttr(raw, "group-title").ifBlank { "Umum" }
                    val displayName = raw.substringAfterLast(",", "").trim()
                    pendingName = displayName.ifBlank { tvgName }.ifBlank { "Channel" }
                    if (pendingId.isBlank()) pendingId = pendingName
                }

                raw.startsWith("#KODIPROP:", ignoreCase = true) -> {
                    val prop = raw.substringAfter(":", "").trim()
                    val eq = prop.indexOf('=')
                    if (eq > 0) {
                        val k = prop.substring(0, eq).trim().lowercase()
                        val v = prop.substring(eq + 1).trim()
                        if (k.contains("license_type")) {
                            pendingDrmScheme = when {
                                v.contains("clearkey", ignoreCase = true) -> "clearkey"
                                v.contains("widevine", ignoreCase = true) -> "widevine"
                                else -> v.lowercase()
                            }
                        } else if (k.contains("license_key")) {
                            pendingDrmKey = v
                        }
                    }
                }

                raw.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                    val opt = raw.substringAfter(":", "").trim()
                    val eq = opt.indexOf('=')
                    if (eq > 0) {
                        val k = opt.substring(0, eq).trim().lowercase()
                        val v = opt.substring(eq + 1).trim()
                        when (k) {
                            "http-user-agent" -> pendingUa = v
                            "http-referrer" -> pendingRef = v
                        }
                    }
                }

                !raw.startsWith("#") -> {
                    if (hasExtInf) {
                        var streamUrl = raw
                        var urlUa = pendingUa
                        var urlRef = pendingRef
                        val pipeIdx = raw.indexOf('|')
                        if (pipeIdx > 0) {
                            streamUrl = raw.substring(0, pipeIdx).trim()
                            val params = raw.substring(pipeIdx + 1)
                            for (p in params.split("&")) {
                                val eq = p.indexOf('=')
                                if (eq > 0) {
                                    val pk = p.substring(0, eq).trim().lowercase()
                                    val pv = p.substring(eq + 1).trim()
                                    if (pk == "user-agent") urlUa = pv
                                    if (pk == "referer" || pk == "referrer") urlRef = pv
                                }
                            }
                        }
                        if (streamUrl.startsWith("http://") || streamUrl.startsWith("https://")) {
                            channels.add(
                                IptvChannel(
                                    id = pendingId,
                                    name = pendingName,
                                    group = pendingGroup,
                                    logoUrl = pendingLogo,
                                    streamUrl = streamUrl,
                                    userAgent = urlUa,
                                    referer = urlRef,
                                    drmScheme = pendingDrmScheme,
                                    drmLicenseKey = pendingDrmKey,
                                    isFavorite = favs.contains(streamUrl)
                                )
                            )
                        }
                    }
                    hasExtInf = false
                }
            }
        }
        return channels
    }

    private fun extractAttr(line: String, attrName: String): String {
        val token = "$attrName=\""
        val start = line.indexOf(token, ignoreCase = true)
        if (start < 0) return ""
        val valStart = start + token.length
        val end = line.indexOf('"', valStart)
        return if (end > valStart) line.substring(valStart, end).trim() else ""
    }

    /**
     * Streaming parser XMLTV ringan: hanya menyimpan program yang sedang tayang saat ini (`start <= now <= end`)
     * agar pemakaian RAM tetap sangat kecil meski file EPG berisi 32.900+ entri.
     */
    private fun parseStreamingEpg(xmlFile: File): Map<String, EpgProgramme> {
        val nowMs = System.currentTimeMillis()
        val activeMap = HashMap<String, EpgProgramme>(512)
        val parser = Xml.newPullParser()
        val fmtTz = SimpleDateFormat("yyyyMMddHHmmss Z", Locale.US)
        val fmtPlain = SimpleDateFormat("yyyyMMddHHmmss", Locale.US)

        fun parseEpgTime(raw: String?): Long {
            if (raw.isNullOrBlank()) return 0L
            return try {
                if (raw.contains(" ") || raw.contains("+") || raw.contains("-")) {
                    fmtTz.parse(raw.trim())?.time ?: 0L
                } else {
                    fmtPlain.parse(raw.trim().take(14))?.time ?: 0L
                }
            } catch (_: Exception) {
                0L
            }
        }

        FileInputStream(xmlFile).use { fis ->
            parser.setInput(fis, "UTF-8")
            var eventType = parser.eventType
            var curChannel = ""
            var curStart = 0L
            var curEnd = 0L
            var curTitle = ""
            var insideProgramme = false

            while (eventType != XmlPullParser.END_DOCUMENT) {
                when (eventType) {
                    XmlPullParser.START_TAG -> {
                        if (parser.name == "programme") {
                            curStart = parseEpgTime(parser.getAttributeValue(null, "start"))
                            curEnd = parseEpgTime(parser.getAttributeValue(null, "stop"))
                            curChannel = parser.getAttributeValue(null, "channel") ?: ""
                            curTitle = ""
                            insideProgramme = curStart <= nowMs && curEnd >= nowMs && curChannel.isNotBlank()
                        } else if (insideProgramme && parser.name == "title") {
                            curTitle = parser.nextText().trim()
                        }
                    }
                    XmlPullParser.END_TAG -> {
                        if (parser.name == "programme" && insideProgramme) {
                            if (curTitle.isNotBlank() && !activeMap.containsKey(curChannel)) {
                                activeMap[curChannel] = EpgProgramme(curChannel, curTitle, curStart, curEnd)
                            }
                            insideProgramme = false
                        }
                    }
                }
                eventType = parser.next()
            }
        }
        return activeMap
    }
}
