package ua.pp.chds.acast

import java.net.MalformedURLException
import java.net.URL

// Reading HLS and DASH manifests and pointing the addresses in them at the relay. Plain JVM code, no network.

/** Resolve a link found in [base]. null when it isn't http(s). */
fun resolveUrl(base: String, link: String): String? = try {
    val url = when {
        // java.net.URL drops the file name here.
        link.startsWith("?") -> URL(base.substringBefore('#').substringBefore('?') + link)
        else -> URL(URL(base), link)
    }
    url.toString().takeIf { url.protocol == "http" || url.protocol == "https" }
} catch (_: MalformedURLException) {
    null // data:, skd: and the like
}

object Hls {
    data class Variant(val url: String, val bandwidth: Long, val height: Int, val codecs: String, val separateAudio: Boolean)

    /** One AES-128 key as the playlist describes it. [iv] is null when it follows from the segment's number. */
    data class Key(val url: String, val iv: ByteArray?)

    data class Range(val start: Long, val length: Long) {
        override fun toString() = "bytes=$start-${start + length - 1}"
    }

    data class Segment(
        val url: String,
        val sequence: Long,
        val start: Double,
        val duration: Double,
        val range: Range?,
        val key: Key?,
        val init: Pair<String, Range?>?,
    )

    class Media(val segments: List<Segment>, val isLive: Boolean, val targetDuration: Double, val encryptedOtherwise: Boolean) {
        val duration get() = segments.lastOrNull()?.let { it.start + it.duration } ?: 0.0
    }

    private val URI_ATTRIBUTE = Regex("""\bURI="([^"]+)"""")

    fun isPlaylist(text: String) = text.removePrefix("﻿").trimStart().startsWith("#EXTM3U")

    /** Replace every address in a playlist. */
    fun rewrite(text: String, base: String, relay: (String) -> String): String =
        text.removePrefix("﻿").lineSequence().joinToString("\n") { raw ->
            val line = raw.trim()
            when {
                line.isEmpty() -> line
                line.startsWith("#") -> line.replace(URI_ATTRIBUTE) { m ->
                    val url = resolveUrl(base, m.groupValues[1])
                    if (url == null) m.value else "URI=\"${relay(url)}\""
                }
                else -> resolveUrl(base, line)?.let(relay) ?: line
            }
        }

    /** The quality levels of a master playlist; empty when [text] is a media playlist. */
    fun variants(text: String, base: String): List<Variant> {
        val lines = text.lines().map { it.trim() }
        return lines.mapIndexedNotNull { i, line ->
            if (!line.startsWith("#EXT-X-STREAM-INF")) return@mapIndexedNotNull null
            val link = lines.drop(i + 1).firstOrNull { it.isNotEmpty() && !it.startsWith("#") } ?: return@mapIndexedNotNull null
            val attrs = attributes(line)
            val audio = attrs["AUDIO"]
            Variant(
                url = resolveUrl(base, link) ?: return@mapIndexedNotNull null,
                bandwidth = attrs["BANDWIDTH"]?.toLongOrNull() ?: 0,
                height = attrs["RESOLUTION"]?.substringAfter('x')?.toIntOrNull() ?: 0,
                codecs = attrs["CODECS"].orEmpty(),
                separateAudio = audio != null && lines.any {
                    it.startsWith("#EXT-X-MEDIA:") && attributes(it).let { a -> a["TYPE"] == "AUDIO" && a["GROUP-ID"] == audio && "URI" in a }
                },
            )
        }
    }

    fun media(text: String, base: String): Media {
        val segments = ArrayList<Segment>()
        var sequence = 0L
        var start = 0.0
        var duration = 0.0
        var target = 6.0
        var range: Range? = null
        var nextByte = 0L
        var key: Key? = null
        var init: Pair<String, Range?>? = null
        var otherEncryption = false
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            when {
                line.startsWith("#EXT-X-MEDIA-SEQUENCE:") -> sequence = line.substringAfter(':').trim().toLongOrNull() ?: 0
                line.startsWith("#EXT-X-TARGETDURATION:") -> target = line.substringAfter(':').trim().toDoubleOrNull() ?: target
                line.startsWith("#EXTINF:") -> duration = line.substringAfter(':').substringBefore(',').trim().toDoubleOrNull() ?: 0.0
                line.startsWith("#EXT-X-BYTERANGE:") -> range = parseRange(line.substringAfter(':'), nextByte)
                line.startsWith("#EXT-X-KEY:") -> {
                    val attrs = attributes(line)
                    val url = attrs["URI"]?.let { resolveUrl(base, it) }
                    key = null
                    when {
                        attrs["METHOD"] == "NONE" -> {}
                        attrs["METHOD"] == "AES-128" && url != null -> key = Key(url, attrs["IV"]?.let(::parseHex))
                        else -> otherEncryption = true
                    }
                }
                line.startsWith("#EXT-X-MAP:") -> {
                    val attrs = attributes(line)
                    init = attrs["URI"]?.let { resolveUrl(base, it) }?.let { it to attrs["BYTERANGE"]?.let { r -> parseRange(r, 0) } }
                }
                line.isEmpty() || line.startsWith("#") -> {}
                else -> {
                    resolveUrl(base, line)?.let { segments += Segment(it, sequence, start, duration, range, key, init) }
                    nextByte = range?.let { it.start + it.length } ?: 0
                    range = null
                    sequence++
                    start += duration
                }
            }
        }
        return Media(segments, !text.contains("#EXT-X-ENDLIST"), target, otherEncryption)
    }

    private fun parseRange(text: String, next: Long): Range? {
        val length = text.trim().substringBefore('@').toLongOrNull() ?: return null
        return Range(if ('@' in text) text.substringAfter('@').trim().toLongOrNull() ?: 0 else next, length)
    }

    private fun parseHex(text: String): ByteArray? {
        val hex = text.trim().removePrefix("0x").removePrefix("0X").padStart(32, '0')
        if (hex.length != 32) return null
        return ByteArray(16) { (hex.substring(it * 2, it * 2 + 2).toIntOrNull(16) ?: return null).toByte() }
    }

    private val ATTRIBUTE = Regex("""([A-Z0-9-]+)=("([^"]*)"|[^,]*)""")

    private fun attributes(line: String): Map<String, String> =
        ATTRIBUTE.findAll(line.substringAfter(':')).associate { it.groupValues[1] to it.groupValues[2].removeSurrounding("\"") }
}

object Dash {
    private val BASE_URL = Regex("""(<(?:\w+:)?BaseURL\b[^>]*>)([^<]*)(<)""")
    private val LOCATION = Regex("""(<(?:\w+:)?Location\b[^>]*>)([^<]*)(<)""")
    private val LINK_ATTRIBUTE = Regex("""\b(media|initialization|sourceURL|index|xlink:href)=("([^"]*)"|'([^']*)')""")
    private val MPD_TAG = Regex("""<((?:\w+:)?)MPD\b[^>]*>""")

    /**
     * Point a manifest's addresses at the relay. Players fill in templates ($Number$ and so on) themselves, so
     * [relayFolder] gets the fixed part of an address up to a "/" and must accept anything appended to its result.
     */
    fun rewrite(text: String, manifestUrl: String, relayFolder: (String) -> String, relay: (String) -> String): String {
        val mpd = MPD_TAG.find(text) ?: return text
        val period = text.indexOf("Period", mpd.range.last).let { if (it < 0) text.length else it }
        val topBase = BASE_URL.find(text, mpd.range.last)?.takeIf { it.range.first < period }
        val base = topBase?.let { resolveUrl(manifestUrl, unescape(it.groupValues[2].trim())) } ?: manifestUrl

        fun folder(url: String): String {
            val fixed = url.substringBefore('$').substringBefore('?')
            val cut = fixed.lastIndexOf('/') + 1
            return relayFolder(url.substring(0, cut)) + url.substring(cut)
        }

        // What the player resolves against the (relayed) base by itself can stay as it is.
        fun link(value: String, from: String): String {
            val v = value.trim()
            val outside = v.startsWith("/") || v.startsWith("../") || v.contains("/../") || v.startsWith("http://", true) || v.startsWith("https://", true)
            return if (outside) resolveUrl(from, v)?.let(::folder) ?: v else v
        }

        var out = LINK_ATTRIBUTE.replace(text) { m ->
            val value = unescape(m.groupValues[3].ifEmpty { m.groupValues[4] })
            "${m.groupValues[1]}=\"${escape(link(value, base))}\""
        }
        // `topBase` was found in the original text; attributes don't change the order, so the first match is still it.
        var first = topBase != null
        out = BASE_URL.replace(out) { m ->
            val value = unescape(m.groupValues[2].trim())
            val url = if (first) resolveUrl(manifestUrl, value)?.let(::folder) ?: value else link(value, base)
            first = false
            m.groupValues[1] + escape(url) + m.groupValues[3]
        }
        out = LOCATION.replace(out) { m ->
            val url = resolveUrl(manifestUrl, unescape(m.groupValues[2].trim()))
            m.groupValues[1] + escape(url?.let(relay) ?: m.groupValues[2]) + m.groupValues[3]
        }
        if (topBase == null) {
            // Keep the schema's order: BaseURL goes after ProgramInformation, but players accept it anywhere in <MPD>.
            out = MPD_TAG.replace(out) { "${it.value}<${it.groupValues[1]}BaseURL>${escape(folder(manifestUrl.substringBefore('?').substringBeforeLast('/') + "/"))}</${it.groupValues[1]}BaseURL>" }
        }
        return out
    }

    private fun unescape(s: String) =
        s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'").replace("&amp;", "&")

    private fun escape(s: String) =
        s.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")
}
