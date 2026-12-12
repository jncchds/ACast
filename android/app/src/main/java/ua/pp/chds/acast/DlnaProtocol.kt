package ua.pp.chds.acast

import org.w3c.dom.Document
import org.w3c.dom.Element
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.DatagramPacket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.InetSocketAddress
import java.net.MulticastSocket
import java.net.NetworkInterface
import java.net.SocketTimeoutException
import java.net.URL
import javax.xml.parsers.DocumentBuilderFactory

// UPnP AV / DLNA: finding TVs and the few playback commands we need. Plain JVM code; everything here blocks.

/** A TV (or speaker, Kodi, …) that accepts UPnP playback commands. */
data class DlnaDevice(override val id: String, override val name: String, val controlUrl: String, val serviceType: String) : Tv

/** The TV answered a command with an error. */
class DlnaError(val code: Int, message: String) : IOException(message)

object DlnaDiscovery {
    private const val SEARCH_TARGET = "urn:schemas-upnp-org:device:MediaRenderer:1"
    private const val SCAN_MS = 4_000L
    private val GROUP = InetSocketAddress("239.255.255.250", 1900)

    /** Ask every local network for TVs and report each one found. Returns after about four seconds. */
    fun scan(group: InetSocketAddress = GROUP, onFound: (DlnaDevice) -> Unit) {
        // Ask on every interface: with a VPN or mobile data up, the default one is often not the Wi-Fi.
        val threads = localInterfaces().map { (nic, address) ->
            Thread {
                try {
                    MulticastSocket(InetSocketAddress(address, 0)).use { scanOn(it, nic, group, onFound) }
                } catch (_: IOException) {
                    // this interface can't reach the local network
                }
            }.apply { start() }
        }
        threads.forEach { it.join() }
    }

    private fun localInterfaces(): List<Pair<NetworkInterface, Inet4Address>> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint && it.supportsMulticast() }
            .mapNotNull { nic -> nic.inetAddresses.toList().filterIsInstance<Inet4Address>().firstOrNull()?.let { nic to it } }
    } catch (_: IOException) {
        emptyList()
    }

    private fun scanOn(socket: MulticastSocket, nic: NetworkInterface, group: InetSocketAddress, onFound: (DlnaDevice) -> Unit) {
        socket.networkInterface = nic
        socket.timeToLive = 2
        val query = listOf(
            "M-SEARCH * HTTP/1.1", "HOST: 239.255.255.250:1900", "MAN: \"ssdp:discover\"", "MX: 2", "ST: $SEARCH_TARGET", "", "",
        ).joinToString("\r\n").toByteArray()

        val seen = HashSet<String>()
        val start = System.nanoTime()
        var sent = 0
        while (true) {
            val elapsed = (System.nanoTime() - start) / 1_000_000
            if (elapsed >= SCAN_MS) return
            // UDP gets lost, so ask three times.
            if (sent < 3 && elapsed >= sent * 700L) {
                socket.send(DatagramPacket(query, query.size, group))
                sent++
            }
            val packet = DatagramPacket(ByteArray(4096), 4096)
            socket.soTimeout = 200
            try {
                socket.receive(packet)
            } catch (_: SocketTimeoutException) {
                continue
            }
            val location = header(String(packet.data, 0, packet.length), "LOCATION") ?: continue
            if (!seen.add(location)) continue
            // Only follow addresses on the device that answered.
            if (runCatching { URL(location).host }.getOrNull() != packet.address.hostAddress) continue
            Thread { runCatching { describe(location) }.getOrNull()?.let(onFound) }.start()
        }
    }

    private fun header(response: String, name: String): String? =
        response.lineSequence().firstOrNull { it.startsWith("$name:", ignoreCase = true) }?.substringAfter(':')?.trim()

    /** Read a device's description. null when it can't be told to play a URL. */
    fun describe(location: String): DlnaDevice? {
        val connection = URL(location).openConnection() as HttpURLConnection
        connection.connectTimeout = 3_000
        connection.readTimeout = 3_000
        val doc = try {
            parseXml(connection.inputStream.use { it.readLimited() })
        } finally {
            connection.disconnect()
        }
        val services = doc.getElementsByTagNameNS("*", "service")
        for (i in 0 until services.length) {
            val service = services.item(i) as Element
            val type = service.text("serviceType") ?: continue
            if (!type.contains(":AVTransport:")) continue
            val control = service.text("controlURL") ?: continue
            val base = doc.documentElement.text("URLBase") ?: location
            return DlnaDevice(
                id = doc.documentElement.text("UDN") ?: location,
                name = doc.documentElement.text("friendlyName") ?: URL(location).host,
                controlUrl = URL(URL(base), control).toString(),
                serviceType = type,
            )
        }
        return null
    }
}

/** Playback commands for one TV. */
class DlnaClient(private val device: DlnaDevice) {
    /** Seconds; a duration of 0 means live or not known. */
    data class Position(val time: Int, val duration: Int)

    fun open(url: String, contentType: String, title: String) {
        runCatching { stop() } // some TVs refuse a new video while one is playing
        try {
            setUri(url, metadata(url, contentType, title))
        } catch (_: DlnaError) {
            setUri(url, "") // others refuse the description
        }
        play()
    }

    private fun setUri(url: String, metadata: String) {
        call("SetAVTransportURI", "CurrentURI" to url, "CurrentURIMetaData" to metadata)
    }

    fun play() {
        call("Play", "Speed" to "1")
    }

    fun pause() {
        call("Pause")
    }

    fun stop() {
        call("Stop")
    }

    fun seek(seconds: Int) {
        call("Seek", "Unit" to "REL_TIME", "Target" to formatTime(seconds))
    }

    fun transport(): Transport = when (call("GetTransportInfo").text("CurrentTransportState")) {
        "PLAYING" -> Transport.PLAYING
        "PAUSED_PLAYBACK" -> Transport.PAUSED
        "STOPPED", "NO_MEDIA_PRESENT" -> Transport.STOPPED
        else -> Transport.BUSY
    }

    fun position(): Position {
        val info = call("GetPositionInfo")
        return Position(parseTime(info.text("RelTime")), parseTime(info.text("TrackDuration")))
    }

    private fun call(action: String, vararg args: Pair<String, String>): Element {
        val body = buildString {
            append("""<?xml version="1.0" encoding="utf-8"?>""")
            append("""<s:Envelope xmlns:s="http://schemas.xmlsoap.org/soap/envelope/" """)
            append("""s:encodingStyle="http://schemas.xmlsoap.org/soap/encoding/"><s:Body>""")
            append("""<u:$action xmlns:u="${device.serviceType}"><InstanceID>0</InstanceID>""")
            for ((name, value) in args) append("<$name>${escapeXml(value)}</$name>")
            append("</u:$action></s:Body></s:Envelope>")
        }.toByteArray()

        val connection = URL(device.controlUrl).openConnection() as HttpURLConnection
        try {
            connection.requestMethod = "POST"
            connection.doOutput = true
            connection.connectTimeout = 4_000
            connection.readTimeout = 15_000 // some TVs open the stream before they answer
            connection.setRequestProperty("Content-Type", "text/xml; charset=\"utf-8\"")
            connection.setRequestProperty("SOAPACTION", "\"${device.serviceType}#$action\"")
            connection.setFixedLengthStreamingMode(body.size)
            connection.outputStream.use { it.write(body) }
            val status = connection.responseCode
            if (status in 200..299) return parseXml(connection.inputStream.use { it.readLimited() }).documentElement
            val fault = runCatching { parseXml(connection.errorStream.use { it.readLimited() }).documentElement }.getOrNull()
            val code = fault?.text("errorCode")?.toIntOrNull() ?: status
            throw DlnaError(code, fault?.text("errorDescription")?.let { "$it, $code" } ?: "error $code")
        } finally {
            connection.disconnect()
        }
    }

    companion object {
        fun metadata(url: String, contentType: String, title: String): String {
            // Plain files allow seeking by byte range; TVs read that from these DLNA flags.
            // Joined streams (Relay) have no length, so no byte ranges either.
            val features = if (contentType.startsWith("video/") && !url.contains("/joined.")) {
                "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
            } else {
                "*"
            }
            return """<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" """ +
                """xmlns:dc="http://purl.org/dc/elements/1.1/" xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/">""" +
                """<item id="0" parentID="-1" restricted="1"><dc:title>${escapeXml(title)}</dc:title>""" +
                """<upnp:class>object.item.videoItem</upnp:class>""" +
                """<res protocolInfo="http-get:*:${escapeXml(contentType)}:$features">${escapeXml(url)}</res></item></DIDL-Lite>"""
        }

        fun formatTime(seconds: Int): String = "%02d:%02d:%02d".format(java.util.Locale.ROOT, seconds / 3600, seconds / 60 % 60, seconds % 60)

        /** "0:01:30", "00:01:30.500"; anything else ("NOT_IMPLEMENTED", live streams) is 0. */
        fun parseTime(text: String?): Int {
            val m = Regex("""(\d+):(\d{1,2}):(\d{1,2})(?:\..*)?""").matchEntire(text?.trim() ?: return 0) ?: return 0
            val (h, min, s) = m.destructured
            return (h.toLongOrNull() ?: 0).coerceAtMost(1000).toInt() * 3600 + min.toInt() * 60 + s.toInt()
        }
    }
}

private fun escapeXml(text: String): String =
    text.filter { it >= ' ' || it == '\n' || it == '\t' }
        .replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

private fun parseXml(bytes: ByteArray): Document =
    DocumentBuilderFactory.newInstance().apply { isNamespaceAware = true }.newDocumentBuilder().parse(bytes.inputStream())

/** Text of the first element with this name, whatever its namespace prefix. */
private fun Element.text(name: String): String? =
    getElementsByTagNameNS("*", name).item(0)?.textContent?.trim()?.takeIf { it.isNotEmpty() }

private fun InputStream.readLimited(max: Int = 512 * 1024): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val n = read(buffer)
        if (n < 0) return out.toByteArray()
        out.write(buffer, 0, n)
        if (out.size() > max) throw IOException("Response too large")
    }
}
