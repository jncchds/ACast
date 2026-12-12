package ua.pp.chds.acast

import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.BindException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit

/**
 * A minimal HTTP/1.1 server for the local network: one request per connection, one thread each.
 * Plain JVM code. Only answers devices on private addresses that use the phone's IP address as the host,
 * so neither the internet nor a web page behind a rebound DNS name can talk to it.
 */
class HttpServer(private val handler: (Exchange) -> Unit) {

    /** One request and its answer. Header names are lower case; [target] is the path and query exactly as sent. */
    class Exchange(
        val method: String,
        val target: String,
        val headers: Map<String, String>,
        val body: String,
        val remote: InetAddress,
        private val socket: Socket,
    ) {
        val path get() = target.substringBefore('?')
        val query get() = target.substringAfter('?', "")
        var responded = false
            private set

        /** Send the status and headers; write the body to the result. Without Content-Length the body ends with the connection. */
        fun respond(status: Int, headers: Map<String, String> = emptyMap()): OutputStream {
            responded = true
            val head = buildString {
                append("HTTP/1.1 $status ${REASONS[status] ?: "Status"}\r\n")
                for ((name, value) in headers) append("$name: ${value.replace('\r', ' ').replace('\n', ' ')}\r\n")
                append("Connection: close\r\n\r\n")
            }
            val out = socket.getOutputStream()
            out.write(head.toByteArray(Charsets.UTF_8))
            out.flush()
            return out
        }

        fun send(status: Int, contentType: String, body: ByteArray, headers: Map<String, String> = emptyMap()) {
            val out = respond(status, headers + mapOf("Content-Type" to contentType, "Content-Length" to body.size.toString()))
            if (method != "HEAD") out.write(body)
            out.flush()
        }

        fun send(status: Int, text: String = REASONS[status] ?: "") = send(status, "text/plain; charset=utf-8", text.toByteArray())
    }

    private var server: ServerSocket? = null
    private val open: MutableSet<Socket> = ConcurrentHashMap.newKeySet()
    private var pool: ThreadPoolExecutor? = null

    /** 0 when stopped. */
    val port get() = server?.localPort ?: 0

    @Synchronized
    fun start() {
        if (server != null) return
        val socket = bind()
        val workers = ThreadPoolExecutor(0, MAX_CONNECTIONS, 30, TimeUnit.SECONDS, SynchronousQueue())
        server = socket
        pool = workers
        Thread({
            while (!socket.isClosed) {
                val client = try {
                    socket.accept()
                } catch (_: IOException) {
                    continue // closed, or one bad connection
                }
                if (!isLocal(client.inetAddress)) {
                    client.closeQuietly()
                    continue
                }
                open.add(client)
                try {
                    workers.execute { serve(client) }
                } catch (_: RejectedExecutionException) {
                    open.remove(client)
                    client.closeQuietly()
                }
            }
        }, "acast-http").start()
    }

    @Synchronized
    fun stop() {
        server?.close()
        server = null
        open.forEach { it.closeQuietly() }
        pool?.shutdown()
        pool = null
    }

    private fun bind(): ServerSocket {
        for (port in FIRST_PORT until FIRST_PORT + PORTS) {
            val socket = ServerSocket()
            try {
                socket.reuseAddress = true
                socket.bind(InetSocketAddress(InetAddress.getByAddress(ByteArray(4)), port))
                return socket
            } catch (_: BindException) {
                socket.close()
            }
        }
        throw BindException("No free port")
    }

    private fun serve(socket: Socket) {
        try {
            socket.soTimeout = 15_000
            socket.tcpNoDelay = true
            val exchange = read(socket) ?: return
            try {
                if (!isAddress(exchange.headers["host"])) exchange.send(403) else handler(exchange)
            } catch (e: IOException) {
                if (!exchange.responded) exchange.send(502, e.message ?: "Could not fetch")
            }
        } catch (_: IOException) {
            // the other side hung up
        } finally {
            open.remove(socket)
            socket.closeQuietly()
        }
    }

    private fun read(socket: Socket): Exchange? {
        val input = BufferedInputStream(socket.getInputStream())
        val first = readLine(input)?.split(' ') ?: return null
        if (first.size != 3 || !first[1].startsWith("/")) return null
        val headers = HashMap<String, String>()
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) break
            if (headers.size > 100) return null
            headers[line.substringBefore(':').trim().lowercase()] = line.substringAfter(':', "").trim()
        }
        val length = headers["content-length"]?.toIntOrNull() ?: 0
        if (length !in 0..MAX_BODY) return null
        val body = ByteArray(length)
        var got = 0
        while (got < length) {
            val n = input.read(body, got, length - got)
            if (n < 0) return null
            got += n
        }
        return Exchange(first[0], first[1], headers, String(body, Charsets.UTF_8), socket.inetAddress, socket)
    }

    private fun readLine(input: InputStream): String? {
        val line = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return null
            if (c == '\n'.code) return line.toString().removeSuffix("\r")
            if (line.length >= MAX_LINE) return null
            line.append(c.toChar())
        }
    }

    companion object {
        const val FIRST_PORT = 8765
        const val PORTS = 10
        private const val MAX_CONNECTIONS = 64
        private const val MAX_LINE = 32 * 1024
        private const val MAX_BODY = 16 * 1024
        private val REASONS = mapOf(
            200 to "OK", 204 to "No Content", 206 to "Partial Content", 400 to "Bad Request", 403 to "Forbidden",
            404 to "Not Found", 405 to "Method Not Allowed", 416 to "Range Not Satisfiable", 502 to "Bad Gateway",
        )

        private fun isLocal(a: InetAddress) =
            a is Inet4Address && (a.isSiteLocalAddress || a.isLoopbackAddress || a.isLinkLocalAddress)

        /** "192.168.1.5:8765", as opposed to a name. */
        private fun isAddress(host: String?) = host != null && Regex("""[\d.]+(:\d+)?""").matches(host)

        private fun Socket.closeQuietly() {
            try {
                close()
            } catch (_: IOException) {
                // already gone
            }
        }
    }
}
