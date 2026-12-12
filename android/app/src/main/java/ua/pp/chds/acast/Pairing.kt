package ua.pp.chds.acast

import java.io.IOException
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.InterfaceAddress
import java.net.NetworkInterface
import java.net.SocketException
import java.nio.ByteBuffer
import java.security.SecureRandom
import java.util.zip.CRC32
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

// How another device's browser finds the receiver page this phone serves. Plain JVM code.
// Counterpart: docs/src/tv-page.ts.

/**
 * What the ACast TV page (a static https page) shows as a QR code: where its WebRTC socket listens.
 *
 * That page can't be reached over HTTP and has no server to ask, but it can open a WebRTC connection and read
 * statistics about whoever contacts it. So the phone sends one properly signed WebRTC connectivity check (STUN)
 * whose "priority" is the phone's IPv4 address and whose source port is the port of our HTTP server. The page
 * reads both and opens http://address:port/. No WebRTC connection is ever made.
 */
data class PairLink(val user: String, val password: String, val ports: List<Int>, val addresses: List<String>) {

    /** Tell the page where we are. Sends for a few seconds; blocks. */
    fun answer(httpPort: Int) {
        val nets = LocalNet.addresses()
        if (nets.isEmpty()) throw IOException("Not connected to Wi-Fi")
        repeat(ROUNDS) { round ->
            for (net in nets) {
                val local = net.address as Inet4Address
                try {
                    DatagramSocket(null).use { socket ->
                        socket.reuseAddress = true
                        socket.bind(InetSocketAddress(local, httpPort))
                        val packet = request(local)
                        // Browsers usually hide their address behind a random name, so ask the whole network.
                        val hosts = addresses.map { InetAddress.getByName(it) }.ifEmpty { LocalNet.neighbours(net) }
                        for ((i, host) in hosts.withIndex()) {
                            for (port in ports) runCatching { socket.send(DatagramPacket(packet, packet.size, host, port)) }
                            if (i % 32 == 31) Thread.sleep(10) // don't overflow the Wi-Fi's queue
                        }
                    }
                } catch (_: SocketException) {
                    // this network is gone; others may work
                }
            }
            if (round < ROUNDS - 1) Thread.sleep(700)
        }
    }

    /** A STUN binding request (RFC 8489) as ICE (RFC 8445) wants it. */
    internal fun request(local: Inet4Address): ByteArray {
        val id = ByteArray(12).also(RANDOM::nextBytes)
        val tieBreaker = ByteArray(8).also(RANDOM::nextBytes)
        var body = attribute(0x0006, "$user:$PHONE_USER".toByteArray()) +
            attribute(0x0024, local.address) +
            attribute(0x8029, tieBreaker)
        // Both checksums cover the header with a length that already counts their own attribute.
        val mac = Mac.getInstance("HmacSHA1").apply { init(SecretKeySpec(password.toByteArray(), "HmacSHA1")) }
        body += attribute(0x0008, mac.doFinal(header(body.size + 24, id) + body))
        val crc = CRC32().apply { update(header(body.size + 8, id) + body) }.value.toInt() xor 0x5354554e
        body += attribute(0x8028, ByteBuffer.allocate(4).putInt(crc).array())
        return header(body.size, id) + body
    }

    private fun header(length: Int, id: ByteArray) =
        ByteBuffer.allocate(20).putShort(1).putShort(length.toShort()).putInt(0x2112A442).put(id).array()

    private fun attribute(type: Int, value: ByteArray): ByteArray {
        val padded = (value.size + 3) / 4 * 4
        return ByteBuffer.allocate(4 + padded).putShort(type.toShort()).putShort(value.size.toShort()).put(value).array()
    }

    companion object {
        private const val ROUNDS = 4
        private const val PHONE_USER = "acst"
        private val RANDOM = SecureRandom()

        /** `…#p=<user>~<password>~<port,port>~<address,address>`, from the QR code. */
        fun parse(text: String): PairLink? {
            val parts = text.substringAfter("#p=", "").split('~')
            if (parts.size !in 3..4) return null
            val ice = Regex("[A-Za-z0-9+/]{4,256}")
            if (!ice.matches(parts[0]) || !ice.matches(parts[1])) return null
            val ports = parts[2].split(',').mapNotNull { it.toIntOrNull()?.takeIf { p -> p in 1024..65535 } }.distinct().take(8)
            if (ports.isEmpty()) return null
            val addresses = parts.getOrElse(3) { "" }.split(',').filter { LocalNet.isPrivate(it) }.take(8)
            return PairLink(parts[0], parts[1], ports, addresses)
        }
    }
}

object LocalNet {
    /** This device's private IPv4 addresses, Wi-Fi first. */
    fun addresses(): List<InterfaceAddress> = try {
        NetworkInterface.getNetworkInterfaces().toList()
            .filter { it.isUp && !it.isLoopback && !it.isPointToPoint && !it.name.startsWith("rmnet") && !it.name.startsWith("ccmni") }
            .sortedBy { if (it.name.startsWith("wlan")) 0 else 1 }
            .flatMap { nic -> nic.interfaceAddresses.filter { it.address is Inet4Address && it.address.isSiteLocalAddress } }
    } catch (_: SocketException) {
        emptyList()
    }

    fun wifiAddress(): String? = addresses().firstOrNull()?.address?.hostAddress

    /** The address another device on the local network reaches us at. Doesn't send anything. */
    fun addressFor(host: String?): String? {
        if (host != null) {
            val routed = runCatching {
                DatagramSocket().use { s ->
                    s.connect(InetSocketAddress(host, 9))
                    s.localAddress.takeIf { it is Inet4Address && !it.isAnyLocalAddress }?.hostAddress
                }
            }.getOrNull()
            if (routed != null) return routed
        }
        return wifiAddress()
    }

    /** Every address on the same network, including our own; on a very large one, only the nearest 254. */
    fun neighbours(net: InterfaceAddress): List<InetAddress> {
        val own = toInt(net.address.address)
        val mask = -1 shl (32 - net.networkPrefixLength.toInt().coerceIn(22, 30))
        val first = own and mask
        return (1 until mask.inv()).map { first + it }
            .map { InetAddress.getByAddress(ByteBuffer.allocate(4).putInt(it).array()) }
    }

    fun isPrivate(address: String): Boolean =
        Regex("""\d{1,3}(\.\d{1,3}){3}""").matches(address) && runCatching { InetAddress.getByName(address).isSiteLocalAddress }.getOrDefault(false)

    private fun toInt(bytes: ByteArray) = ByteBuffer.wrap(bytes).int

    /**
     * The address as a short number for the TV page, for when there is no QR code to scan. The number of digits
     * tells which private range it is: 6 for 192.168.x.x, 8 for 172.16-31.x.x, 9 for 10.x.x.x.
     */
    fun code(address: String, port: Int): String? {
        val ip = runCatching { toInt(InetAddress.getByName(address).address) }.getOrNull() ?: return null
        val offset = port - HttpServer.FIRST_PORT
        if (offset !in 0 until HttpServer.PORTS) return null
        val (bits, digits) = when {
            ip ushr 16 == 0xC0A8 -> 16 to 6
            ip ushr 20 == 0xAC1 -> 20 to 8
            ip ushr 24 == 10 -> 24 to 9
            else -> return null
        }
        val number = (offset shl bits) + (ip and ((1 shl bits) - 1))
        return number.toString().padStart(digits, '0')
    }
}
