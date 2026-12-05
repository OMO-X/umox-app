package com.umox.app.media.youtube

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.URLDecoder
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * DIAL + SSDP Discovery Server (Port 8098 + UDP 1900) seperti VacuumTube / Smart TV.
 *
 * Mengiklankan perangkat **"UMOX Omoway TV"** di jaringan lokal / Hotspot HP agar aplikasi
 * YouTube resmi di ponsel dapat menemukan dan melakukan Cast langsung ke layar speedometer OMOWAY.
 */
class DialCastServer(
    private val context: Context,
    private val deviceName: String = "UMOX Omoway TV",
    private val httpPort: Int = 8098,
    private val onCastLaunch: (videoId: String?, listId: String?, pairingCode: String?, rawBody: String) -> Unit,
    private val onCastStop: () -> Unit,
    private val onLog: (String) -> Unit
) {
    companion object {
        private const val TAG = "DialCastServer"
        private const val SSDP_ADDR = "239.255.255.250"
        private const val SSDP_PORT = 1900
    }

    private val isRunning = AtomicBoolean(false)
    private val deviceUuid = UUID.nameUUIDFromBytes("umox-omoway-dial-tv".toByteArray()).toString()
    private val executor = Executors.newCachedThreadPool()

    private var ssdpSocket: MulticastSocket? = null
    private var httpServer: ServerSocket? = null
    private var multicastLock: WifiManager.MulticastLock? = null

    @Volatile
    var isPlaybackRunning: Boolean = true

    @Volatile
    var screenId: String? = null

    fun start() {
        if (isRunning.getAndSet(true)) return
        try {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wm?.createMulticastLock("UMOX-DIAL-SSDP")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (_: Exception) {}
        executor.execute { runHttpServer() }
        executor.execute { runSsdpListener() }
    }

    fun stop() {
        isRunning.set(false)
        try {
            if (multicastLock?.isHeld == true) multicastLock?.release()
        } catch (_: Exception) {}
        multicastLock = null
        try { ssdpSocket?.close() } catch (_: Exception) {}
        try { httpServer?.close() } catch (_: Exception) {}
        ssdpSocket = null
        httpServer = null
        try { executor.shutdownNow() } catch (_: Exception) {}
    }

    fun getBestLocalIpv4(): String {
        return try {
            var fallback: String? = null
            val interfaces = NetworkInterface.getNetworkInterfaces()
            while (interfaces.hasMoreElements()) {
                val iface = interfaces.nextElement()
                if (!iface.isUp || iface.isLoopback) continue
                val addrs = iface.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (!ip.startsWith("192.168.2.")) {
                            return ip
                        }
                        if (fallback == null) fallback = ip
                    }
                }
            }
            fallback ?: "127.0.0.1"
        } catch (_: Exception) {
            "127.0.0.1"
        }
    }

    private fun runSsdpListener() {
        try {
            val group = InetAddress.getByName(SSDP_ADDR)
            val sock = MulticastSocket(null).apply {
                reuseAddress = true
                bind(InetSocketAddress(SSDP_PORT))
                joinGroup(group)
                soTimeout = 0
            }
            ssdpSocket = sock
            onLog("📡 DIAL SSDP aktif ($SSDP_ADDR:$SSDP_PORT) • '$deviceName'")

            val buf = ByteArray(2048)
            while (isRunning.get()) {
                val packet = DatagramPacket(buf, buf.size)
                sock.receive(packet)
                val msg = String(packet.data, 0, packet.length, Charsets.UTF_8)
                if (msg.startsWith("M-SEARCH", ignoreCase = true) &&
                    (msg.contains("urn:dial-multiscreen-org:service:dial:1", ignoreCase = true) ||
                        msg.contains("ssdp:all", ignoreCase = true))
                ) {
                    val localIp = getBestLocalIpv4()
                    val response = buildString {
                        append("HTTP/1.1 200 OK\r\n")
                        append("CACHE-CONTROL: max-age=1800\r\n")
                        append("EXT:\r\n")
                        append("LOCATION: http://$localIp:$httpPort/dd.xml\r\n")
                        append("SERVER: Linux/5.10 UPnP/1.1 UMOX-DIAL/1.0\r\n")
                        append("ST: urn:dial-multiscreen-org:service:dial:1\r\n")
                        append("USN: uuid:$deviceUuid::urn:dial-multiscreen-org:service:dial:1\r\n")
                        append("\r\n")
                    }.toByteArray(Charsets.UTF_8)
                    val reply = DatagramPacket(response, response.size, packet.address, packet.port)
                    sock.send(reply)
                }
            }
        } catch (e: Exception) {
            if (isRunning.get()) {
                Log.w(TAG, "SSDP listener berhenti: ${e.message}")
                onLog("⚠ DIAL SSDP tidak dapat bind port 1900 (${e.message}). Gunakan 'Link TV Code' atau Share link YouTube.")
            }
        }
    }

    private fun runHttpServer() {
        try {
            val srv = ServerSocket().apply {
                reuseAddress = true
                bind(InetSocketAddress("0.0.0.0", httpPort))
            }
            httpServer = srv
            onLog("✔ DIAL HTTP Server siap di port $httpPort")

            while (isRunning.get()) {
                val client = srv.accept()
                executor.execute { handleHttpClient(client) }
            }
        } catch (e: Exception) {
            if (isRunning.get()) {
                Log.w(TAG, "DIAL HTTP Server error: ${e.message}")
            }
        }
    }

    private fun handleHttpClient(client: Socket) {
        try {
            client.soTimeout = 3000
            val reader = BufferedReader(InputStreamReader(client.getInputStream(), Charsets.UTF_8))
            val requestLine = reader.readLine() ?: return
            val parts = requestLine.split(" ")
            if (parts.size < 2) return
            val method = parts[0].uppercase()
            val path = parts[1].substringBefore("?")

            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Content-Length:", ignoreCase = true)) {
                    contentLength = line.substringAfter(":").trim().toIntOrNull() ?: 0
                }
            }

            val body = if (contentLength in 1..16384) {
                val chars = CharArray(contentLength)
                var totalRead = 0
                while (totalRead < contentLength) {
                    val r = reader.read(chars, totalRead, contentLength - totalRead)
                    if (r < 0) break
                    totalRead += r
                }
                String(chars, 0, totalRead)
            } else {
                ""
            }

            val localIp = getBestLocalIpv4()
            val out = client.getOutputStream()

            when {
                method == "GET" && path == "/dd.xml" -> {
                    val xml = """
                        <?xml version="1.0"?>
                        <root xmlns="urn:schemas-upnp-org:device-1-0">
                          <specVersion><major>1</major><minor>0</minor></specVersion>
                          <device>
                            <deviceType>urn:schemas-upnp-org:device:tvdevice:1</deviceType>
                            <friendlyName>$deviceName</friendlyName>
                            <manufacturer>UMOX Auto</manufacturer>
                            <modelName>Omoway 960x360 Cluster</modelName>
                            <UDN>uuid:$deviceUuid</UDN>
                          </device>
                        </root>
                    """.trimIndent()
                    val headers = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/xml; charset=utf-8\r\n" +
                        "Application-URL: http://$localIp:$httpPort/apps/\r\n" +
                        "Content-Length: ${xml.toByteArray().size}\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(headers.toByteArray())
                    out.write(xml.toByteArray())
                }

                method == "GET" && path == "/apps/YouTube" -> {
                    val state = if (isPlaybackRunning) "running" else "stopped"
                    val sid = screenId?.trim().orEmpty()
                    val additionalBlock = if (sid.isNotEmpty()) {
                        "<additionalData><screenId>$sid</screenId></additionalData>"
                    } else {
                        ""
                    }
                    val xml = """
                        <?xml version="1.0" encoding="UTF-8"?>
                        <service xmlns="urn:dial-multiscreen-org:schemas:dial" dialVer="2.1">
                          <name>YouTube</name>
                          <options allowStop="true"/>
                          <state>$state</state>
                          $additionalBlock
                          <link rel="run" href="run"/>
                        </service>
                    """.trimIndent()
                    val headers = "HTTP/1.1 200 OK\r\n" +
                        "Content-Type: application/xml; charset=utf-8\r\n" +
                        "Content-Length: ${xml.toByteArray().size}\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(headers.toByteArray())
                    out.write(xml.toByteArray())
                }

                method == "POST" && (path == "/apps/YouTube" || path == "/apps/YouTube/run") -> {
                    isPlaybackRunning = true
                    val params = parseFormBody(body)
                    val videoId = params["v"]
                    val listId = params["list"]
                    val pairingCode = params["pairingCode"]
                    onCastLaunch(videoId, listId, pairingCode, body)

                    val headers = "HTTP/1.1 201 Created\r\n" +
                        "LOCATION: http://$localIp:$httpPort/apps/YouTube/run\r\n" +
                        "Content-Length: 0\r\n" +
                        "Connection: close\r\n\r\n"
                    out.write(headers.toByteArray())
                }

                method == "DELETE" && path == "/apps/YouTube/run" -> {
                    isPlaybackRunning = false
                    onCastStop()
                    val headers = "HTTP/1.1 200 OK\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    out.write(headers.toByteArray())
                }

                else -> {
                    val headers = "HTTP/1.1 404 Not Found\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
                    out.write(headers.toByteArray())
                }
            }
            out.flush()
        } catch (_: Exception) {
        } finally {
            try { client.close() } catch (_: Exception) {}
        }
    }

    private fun parseFormBody(body: String): Map<String, String> {
        val map = HashMap<String, String>()
        if (body.isBlank()) return map
        for (pair in body.split("&")) {
            val eq = pair.indexOf('=')
            if (eq > 0) {
                val k = URLDecoder.decode(pair.substring(0, eq), "UTF-8")
                val v = URLDecoder.decode(pair.substring(eq + 1), "UTF-8")
                map[k] = v
            }
        }
        return map
    }
}
