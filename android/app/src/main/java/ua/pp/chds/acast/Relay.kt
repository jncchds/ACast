package ua.pp.chds.acast

import java.io.BufferedInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap
import java.util.zip.GZIPInputStream
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Serves a site's stream to a TV that can't fetch it itself: requests go out with the headers and cookies the
 * browser would use, manifests are rewritten so everything they point to comes back here, and the media itself
 * passes through unchanged. Plain JVM code.
 *
 * Paths, below /s/<session>/:
 *   video.<ext>             the stream itself
 *   joined.<ext>?start=SEC  an HLS stream as one continuous file, for TVs that can't play HLS
 *   f/<sig>/<url>/x.<ext>   one address from a manifest
 *   d/<sig>/<folder>/…      anything below a folder (DASH: players fill in the rest of the address)
 *
 * Only addresses signed with the session's secret are fetched, so nobody can use the relay, and with it the
 * user's cookies, for anything else.
 */
class Relay(private val headersFor: (url: String, session: Session) -> Map<String, String>) {

    class Session(val url: String, val kind: String, val contentType: String, val pageUrl: String?) {
        val id = randomId()
        internal val secret = ByteArray(32).also(RANDOM::nextBytes)
        internal var joined: Joined? = null

        /** Path of the stream; the ending helps TVs that go by it. */
        val path get() = "/s/$id/video." + when (kind) {
            "hls" -> "m3u8"
            "dash" -> "mpd"
            else -> extension(url) ?: "mp4"
        }
    }

    /** An HLS stream that can be sent as one file by putting its segments together. */
    class Joined(internal val playlist: String, val contentType: String, val isLive: Boolean, val duration: Double, private val starts: List<Double>) {
        fun path(session: Session, start: Double) = "/s/${session.id}/joined.${if (contentType == "video/mp4") "mp4" else "ts"}?start=$start"

        /** Where playback really starts when asked for [seconds]: at the beginning of a segment. */
        fun startOf(seconds: Double) = if (isLive) 0.0 else starts.lastOrNull { it <= seconds } ?: 0.0
    }

    private val sessions = ConcurrentHashMap<String, Session>()

    /** When a TV last fetched something, or is still fetching ([System.nanoTime]). */
    @Volatile
    var lastUse = System.nanoTime()
        private set

    val isEmpty get() = sessions.isEmpty()

    fun add(session: Session) {
        lastUse = System.nanoTime()
        sessions[session.id] = session
    }

    fun remove(id: String) {
        sessions.remove(id)
    }

    fun clear() = sessions.clear()

    /** @return false when the request isn't for the relay. */
    fun handle(x: HttpServer.Exchange): Boolean {
        if (!x.path.startsWith("/s/")) return false
        lastUse = System.nanoTime()
        val parts = x.path.split('/', limit = 5) // "", s, id, kind, rest
        val session = sessions[parts.getOrNull(2)]
        when {
            session == null -> x.send(404)
            x.method == "OPTIONS" -> x.respond(204, CORS)
            x.method != "GET" && x.method != "HEAD" -> x.send(405)
            parts.size == 4 && parts[3].startsWith("video.") -> pass(x, session, session.url, entry = true)
            parts.size == 4 && parts[3].startsWith("joined.") -> join(x, session)
            parts.size == 5 && parts[3] == "f" -> {
                val (sig, encoded) = parts[4].split('/').takeIf { it.size >= 2 } ?: return true.also { x.send(404) }
                val url = decode(encoded)
                if (url == null || !sameText(sig, sign(session, "f$url"))) return true.also { x.send(403) }
                // Low-latency HLS players add their own parameters to playlist addresses.
                val extra = x.query.takeIf { it.startsWith("_HLS_") }
                pass(x, session, if (extra == null) url else url + (if ('?' in url) "&" else "?") + extra)
            }
            parts.size == 5 && parts[3] == "d" -> {
                val (sig, encoded) = parts[4].split('/').takeIf { it.size >= 2 } ?: return true.also { x.send(404) }
                val folder = decode(encoded)
                if (folder == null || !sameText(sig, sign(session, "d$folder"))) return true.also { x.send(403) }
                val rest = x.target.substringAfter("$sig/$encoded/", "")
                if (climbs(rest)) return true.also { x.send(403) }
                pass(x, session, folder + rest)
            }
            else -> x.send(404)
        }
        return true
    }

    // region Addresses

    private fun fileLink(session: Session, root: String, url: String) =
        "$root/s/${session.id}/f/${sign(session, "f$url")}/${encode(url)}/x.${extension(url) ?: "bin"}"

    private fun folderLink(session: Session, root: String, folder: String) =
        "$root/s/${session.id}/d/${sign(session, "d$folder")}/${encode(folder)}/"

    private fun sign(session: Session, text: String): String {
        val mac = Mac.getInstance("HmacSHA256").apply { init(SecretKeySpec(session.secret, "HmacSHA256")) }
        return encode(mac.doFinal(text.toByteArray()).copyOf(16))
    }

    private fun climbs(rest: String): Boolean {
        val path = rest.substringBefore('?').replace("%2e", ".", ignoreCase = true).replace("%2f", "/", ignoreCase = true)
            .replace("%5c", "/", ignoreCase = true).replace('\\', '/')
        return path.startsWith("/") || path.split('/').any { it == ".." }
    }

    // endregion

    // region Fetching

    private class Upstream(val connection: HttpURLConnection, val url: String, val status: Int) : AutoCloseable {
        fun header(name: String): String? = connection.getHeaderField(name)

        /** The body, unpacked if the server compressed it although we asked it not to. */
        fun body(): InputStream {
            val raw = connection.inputStream
            return if (header("Content-Encoding").equals("gzip", ignoreCase = true)) GZIPInputStream(raw) else raw
        }

        override fun close() = connection.disconnect()
    }

    /** Request an address the way the browser would. Follows redirects itself, because each hop needs its own cookies. */
    private fun fetch(session: Session, url: String, range: String? = null): Upstream {
        var current = url
        repeat(MAX_REDIRECTS) {
            val connection = URL(current).openConnection() as HttpURLConnection
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 10_000
            connection.readTimeout = 30_000
            for ((name, value) in headersFor(current, session)) connection.setRequestProperty(name, value)
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (range != null) connection.setRequestProperty("Range", range)
            val status = connection.responseCode
            val location = connection.getHeaderField("Location")
            if (status !in 301..308 || status == 304 || location == null) return Upstream(connection, current, status)
            connection.disconnect()
            current = resolveUrl(current, location) ?: throw IOException("Redirected to an address that can't be opened")
        }
        throw IOException("Too many redirects")
    }

    private fun <T> read(session: Session, url: String, range: Hls.Range? = null, use: (Upstream, InputStream) -> T): T =
        fetch(session, url, range?.toString()).use { up ->
            if (up.status !in 200..299) throw IOException("HTTP ${up.status}")
            val body = up.body()
            // A server that ignores Range sends the whole file.
            if (range != null && up.status == 200) {
                body.skipFully(range.start)
                use(up, body.limited(range.length))
            } else {
                use(up, body)
            }
        }

    private fun readText(session: Session, url: String): Pair<String, String> =
        read(session, url) { up, body -> String(body.readUpTo(MAX_MANIFEST), Charsets.UTF_8) to up.url }

    // endregion

    /** Answer with an upstream resource: manifests rewritten, everything else as it is. */
    private fun pass(x: HttpServer.Exchange, session: Session, url: String, entry: Boolean = false) {
        val isManifest = entry && session.kind != "progressive"
        val range = x.headers["range"].takeIf { !isManifest }
        fetch(session, url, range).use { up ->
            if (up.status !in 200..299) {
                val headers = CORS + listOfNotNull(up.header("Content-Range")?.let { "Content-Range" to it })
                x.send(if (up.status in 400..599) up.status else 502, "text/plain", "The site answers HTTP ${up.status}".toByteArray(), headers)
                return
            }
            val body = BufferedInputStream(up.body(), BUFFER)
            if (up.status == 200 && session.kind != "progressive") {
                val type = up.header("Content-Type").orEmpty()
                val start = body.peek(512)
                // Relative to the page that loaded the manifest, so the TV reaches us at the address it already uses.
                val root = "http://${x.headers["host"]}"
                val text = when {
                    Hls.isPlaylist(start) -> Hls.rewrite(String(body.readUpTo(MAX_MANIFEST), Charsets.UTF_8), up.url) { fileLink(session, root, it) }
                    type.contains("dash+xml", true) || start.contains("<MPD") || (isManifest && session.kind == "dash" && start.trimStart('﻿', ' ', '\r', '\n').startsWith("<")) ->
                        Dash.rewrite(String(body.readUpTo(MAX_MANIFEST), Charsets.UTF_8), up.url, { folderLink(session, root, it) }, { fileLink(session, root, it) })
                    isManifest -> throw IOException("The site did not send a playlist")
                    else -> null
                }
                if (text != null) {
                    val manifestType = if (Hls.isPlaylist(start)) "application/x-mpegurl" else "application/dash+xml"
                    x.send(200, manifestType, text.toByteArray(), CORS + ("Cache-Control" to "no-store"))
                    return
                }
            }

            val headers = LinkedHashMap(CORS)
            val unpacked = up.header("Content-Encoding").equals("gzip", ignoreCase = true)
            for (name in listOf("Content-Length", "Content-Range", "Accept-Ranges", "Last-Modified", "ETag")) {
                if (unpacked && name == "Content-Length") continue
                up.header(name)?.let { headers[name] = it }
            }
            val type = up.header("Content-Type")
            headers["Content-Type"] = when {
                entry && (type == null || !type.startsWith("video/", true)) -> session.contentType
                // Some sites disguise video segments as pictures.
                type == null || type.startsWith("image/", true) -> "application/octet-stream"
                else -> type
            }
            if (entry) {
                headers.putIfAbsent("Accept-Ranges", "bytes")
                headers["transferMode.dlna.org"] = "Streaming"
                headers["contentFeatures.dlna.org"] = "DLNA.ORG_OP=01;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
            }
            val out = x.respond(up.status, headers)
            if (x.method != "HEAD") copy(body, out)
        }
    }

    private fun copy(from: InputStream, to: OutputStream) {
        val buffer = ByteArray(BUFFER)
        while (true) {
            val n = from.read(buffer)
            if (n < 0) break
            to.write(buffer, 0, n)
            lastUse = System.nanoTime()
        }
        to.flush()
    }

    // region HLS as one file

    /**
     * Find out whether an HLS stream can be sent as one file, for a TV that can't play HLS: MPEG-TS segments (and
     * with luck fragmented MP4) just follow one another. Not possible when sound and picture come separately.
     */
    fun planJoined(session: Session): Joined? {
        if (session.kind != "hls") return null
        var (text, base) = readText(session, session.url)
        val variants = Hls.variants(text, base)
        if (variants.isNotEmpty()) {
            val whole = variants.filter { !it.separateAudio }
            // TVs without HLS are older ones: prefer H.264 up to 1080p.
            val best = whole.filter { it.height <= 1080 && (it.codecs.isEmpty() || it.codecs.contains("avc", true)) }.ifEmpty { whole }
                .maxByOrNull { it.bandwidth } ?: return null
            readText(session, best.url).let { text = it.first; base = it.second }
        }
        val media = Hls.media(text, base)
        val first = media.segments.firstOrNull() ?: return null
        if (media.encryptedOtherwise || extension(first.url) in setOf("aac", "mp3", "vtt")) return null
        val mp4 = first.init != null
        // A later playlist refresh must ask for the original address again, not where it was redirected to.
        val playlist = if (variants.isEmpty()) session.url else base
        return Joined(playlist, if (mp4) "video/mp4" else "video/mp2t", media.isLive, if (media.isLive) 0.0 else media.duration, media.segments.map { it.start })
            .also { session.joined = it }
    }

    private fun join(x: HttpServer.Exchange, session: Session) {
        val plan = session.joined ?: return x.send(404)
        val start = Regex("""(?:^|&)start=([\d.]+)""").find(x.query)?.groupValues?.get(1)?.toDoubleOrNull() ?: 0.0
        val out = x.respond(
            200,
            CORS + mapOf(
                "Content-Type" to plan.contentType,
                "Accept-Ranges" to "none",
                "transferMode.dlna.org" to "Streaming",
                "contentFeatures.dlna.org" to "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000",
            ),
        )
        if (x.method == "HEAD") return

        val keys = HashMap<String, ByteArray>()
        var init: Pair<String, Hls.Range?>? = null
        var next = -1L
        while (sessions.containsKey(session.id)) {
            val (text, base) = retry { readText(session, plan.playlist) }
            val media = Hls.media(text, base)
            if (next < 0) {
                next = if (media.isLive) media.segments.takeLast(3).firstOrNull()?.sequence ?: -1
                else media.segments.firstOrNull { it.start + it.duration > start }?.sequence ?: return
            }
            // A live stream that restarted counts from the beginning again.
            if (media.isLive && media.segments.isNotEmpty() && media.segments.last().sequence + 10 < next) next = media.segments.first().sequence
            for (segment in media.segments) {
                if (segment.sequence < next) continue
                segment.init?.takeIf { it != init }?.let { part ->
                    out.write(retry { read(session, part.first, part.second) { _, body -> body.readUpTo(MAX_MANIFEST) } })
                    init = part
                }
                send(session, segment, keys, out)
                next = segment.sequence + 1
            }
            if (!media.isLive) return
            Thread.sleep((media.targetDuration * 500).toLong().coerceIn(1_000, 10_000))
        }
    }

    private fun send(session: Session, segment: Hls.Segment, keys: MutableMap<String, ByteArray>, out: OutputStream) {
        // Opening may be retried; once bytes went to the TV, starting over would corrupt the stream.
        var sent = false
        retry(giveUp = { sent }) {
            read(session, segment.url, segment.range) { _, body ->
                val plain = segment.key?.let { key ->
                    val bytes = keys.getOrPut(key.url) { read(session, key.url) { _, k -> k.readUpTo(1024) } }
                    if (bytes.size != 16) throw IOException("Unusable key")
                    val cipher = Cipher.getInstance("AES/CBC/PKCS5Padding")
                    cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(bytes, "AES"), IvParameterSpec(key.iv ?: numberIv(segment.sequence)))
                    javax.crypto.CipherInputStream(body, cipher)
                } ?: body
                val first = ByteArray(BUFFER)
                val n = plain.read(first)
                if (n > 0) {
                    sent = true
                    out.write(first, 0, n)
                }
                copy(plain, out)
            }
        }
    }

    private fun numberIv(sequence: Long) = ByteArray(16) { if (it < 8) 0 else (sequence shr (8 * (15 - it))).toByte() }

    private fun <T> retry(giveUp: () -> Boolean = { false }, work: () -> T): T {
        repeat(2) {
            try {
                return work()
            } catch (e: IOException) {
                if (giveUp()) throw e
                Thread.sleep(700)
            }
        }
        return work()
    }

    // endregion

    companion object {
        private const val MAX_REDIRECTS = 10
        private const val MAX_MANIFEST = 8 * 1024 * 1024
        private const val BUFFER = 64 * 1024
        private val RANDOM = SecureRandom()
        private val CORS = linkedMapOf(
            "Access-Control-Allow-Origin" to "*",
            "Access-Control-Allow-Headers" to "Range, Content-Type, Accept-Encoding",
            "Access-Control-Expose-Headers" to "Content-Length, Content-Range, Accept-Ranges",
            "Access-Control-Allow-Private-Network" to "true",
        )

        fun randomId(): String = encode(ByteArray(16).also(RANDOM::nextBytes))

        private fun encode(bytes: ByteArray): String = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        private fun encode(text: String) = encode(text.toByteArray())
        private fun decode(text: String): String? = try {
            String(Base64.getUrlDecoder().decode(text))
        } catch (_: IllegalArgumentException) {
            null
        }

        private fun sameText(a: String, b: String) = MessageDigest.isEqual(a.toByteArray(), b.toByteArray())

        private fun extension(url: String): String? =
            Regex("""\.([A-Za-z0-9]{2,5})$""").find(url.substringBefore('#').substringBefore('?').substringAfterLast('/'))?.groupValues?.get(1)?.lowercase()

        /**
         * Can the TV fetch this by itself, without the site's cookies? A quick look at the address alone, for
         * links that didn't come from a page (pages check more, see core/diagnose.ts).
         */
        fun isOpen(url: String, kind: String): Boolean = try {
            val connection = URL(url).openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 5_000
                connection.readTimeout = 5_000
                connection.setRequestProperty("Origin", CAST_ORIGIN)
                val allowed = connection.getHeaderField("Access-Control-Allow-Origin")
                connection.responseCode in 200..299 && (kind == "progressive" || allowed == "*" || allowed == CAST_ORIGIN)
            } finally {
                connection.disconnect()
            }
        } catch (_: IOException) {
            false
        }

        private const val CAST_ORIGIN = "https://www.gstatic.com"
    }
}

private fun InputStream.readUpTo(max: Int): ByteArray {
    val out = ByteArrayOutputStream()
    val buffer = ByteArray(16 * 1024)
    while (true) {
        val n = read(buffer)
        if (n < 0) return out.toByteArray()
        out.write(buffer, 0, n)
        if (out.size() > max) throw IOException("Response too large")
    }
}

/** The first bytes as text, without consuming them. */
private fun BufferedInputStream.peek(size: Int): String {
    mark(size)
    val bytes = ByteArray(size)
    var got = 0
    while (got < size) {
        val n = read(bytes, got, size - got)
        if (n < 0) break
        got += n
    }
    reset()
    return String(bytes, 0, got, Charsets.UTF_8)
}

private fun InputStream.skipFully(count: Long) {
    var left = count
    while (left > 0) {
        val n = skip(left)
        if (n > 0) left -= n
        else if (read() < 0) return
        else left--
    }
}

private fun InputStream.limited(count: Long): InputStream = object : InputStream() {
    private var left = count
    override fun read(): Int = if (left <= 0) -1 else this@limited.read().also { if (it >= 0) left-- }
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (left <= 0) return -1
        val n = this@limited.read(b, off, minOf(len.toLong(), left).toInt())
        if (n > 0) left -= n
        return n
    }
}
