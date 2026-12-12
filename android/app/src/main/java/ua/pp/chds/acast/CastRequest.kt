package ua.pp.chds.acast

import android.net.Uri
import com.google.android.gms.cast.HlsSegmentFormat
import com.google.android.gms.cast.HlsVideoSegmentFormat
import com.google.android.gms.cast.MediaInfo
import com.google.android.gms.cast.MediaMetadata
import com.google.android.gms.common.images.WebImage
import org.json.JSONObject

/** Mirror of core/types.ts CastRequest: everything needed to start playback on the TV. */
data class CastRequest(
    val url: String,
    val kind: String,
    val contentType: String,
    val hlsSegmentFormat: String?,
    val currentTime: Double,
    val isLive: Boolean,
    val title: String,
    val poster: String?,
    val pageUrl: String?,
    /** The page found that the TV can't fetch this by itself; null = not checked. */
    val relay: Boolean? = null,
) {
    fun toMediaInfo(): MediaInfo {
        val metadata = MediaMetadata(MediaMetadata.MEDIA_TYPE_MOVIE).apply {
            putString(MediaMetadata.KEY_TITLE, title)
            poster?.let { addImage(WebImage(Uri.parse(it))) }
        }
        val builder = MediaInfo.Builder(url)
            .setStreamType(if (isLive) MediaInfo.STREAM_TYPE_LIVE else MediaInfo.STREAM_TYPE_BUFFERED)
            .setContentType(contentType)
            .setMetadata(metadata)
        when (hlsSegmentFormat) {
            "fmp4" -> builder.setHlsSegmentFormat(HlsSegmentFormat.FMP4).setHlsVideoSegmentFormat(HlsVideoSegmentFormat.FMP4)
            "aac" -> builder.setHlsSegmentFormat(HlsSegmentFormat.AAC)
            "ts" -> builder.setHlsSegmentFormat(HlsSegmentFormat.TS).setHlsVideoSegmentFormat(HlsVideoSegmentFormat.MPEG2_TS)
        }
        return builder.build()
    }

    companion object {
        private val HTTP = Regex("^https?://", RegexOption.IGNORE_CASE)

        /** Parse and validate a request coming from a web page or another app (untrusted input). */
        fun fromJson(text: String?): CastRequest? = try {
            text?.let { fromJson(JSONObject(it)) }
        } catch (_: Exception) {
            null
        }

        fun fromJson(o: JSONObject): CastRequest? {
            val url = o.optString("url")
            if (!HTTP.containsMatchIn(url)) return null
            val kind = o.optString("kind").takeIf { it in setOf("hls", "dash", "progressive") } ?: return null
            val poster = o.optString("poster").takeIf { HTTP.containsMatchIn(it) }
            return CastRequest(
                url = url,
                kind = kind,
                contentType = o.optString("contentType").ifBlank { contentTypeFor(kind, url) },
                hlsSegmentFormat = o.optString("hlsSegmentFormat").takeIf { it in setOf("ts", "fmp4", "aac") },
                currentTime = o.optDouble("currentTime", 0.0).takeIf { it.isFinite() && it >= 0 } ?: 0.0,
                isLive = o.optBoolean("isLive", false),
                title = o.optString("title").take(300).ifBlank { Uri.parse(url).host ?: "Video" },
                poster = poster,
                pageUrl = o.optString("pageUrl").takeIf { HTTP.containsMatchIn(it) },
                relay = if (o.has("relay")) o.optBoolean("relay") else null,
            )
        }

        /** A link that is itself a stream (shared to the app), or null for an ordinary page. */
        fun fromDirectUrl(url: String, title: String? = null): CastRequest? {
            val kind = classify(url) ?: return null
            return CastRequest(
                url = url,
                kind = kind,
                contentType = contentTypeFor(kind, url),
                hlsSegmentFormat = null,
                currentTime = 0.0,
                isLive = false,
                title = title?.takeIf { it.isNotBlank() } ?: (Uri.parse(url).lastPathSegment ?: "Video"),
                poster = null,
                pageUrl = null,
            )
        }

        /** Same rules as core/classify.ts classifyUrl. */
        fun classify(url: String): String? {
            val path = try {
                Uri.parse(url).path?.lowercase()
            } catch (_: Exception) {
                null
            } ?: return null
            return when {
                path.endsWith(".m3u8") || path.endsWith(".m3u") -> "hls"
                path.endsWith(".mpd") -> "dash"
                Regex("""\.(mp4|m4v|webm|mov|mkv|ogv)$""").containsMatchIn(path) -> "progressive"
                else -> null
            }
        }

        fun classifyContentType(contentType: String?): String? = when {
            contentType == null -> null
            contentType.contains("mpegurl", ignoreCase = true) -> "hls"
            contentType.contains("dash+xml", ignoreCase = true) -> "dash"
            else -> null
        }

        fun contentTypeFor(kind: String, url: String): String = when (kind) {
            "hls" -> "application/x-mpegurl"
            "dash" -> "application/dash+xml"
            else -> when (Uri.parse(url).path?.substringAfterLast('.', "")?.lowercase()) {
                "webm" -> "video/webm"
                "mov" -> "video/quicktime"
                "mkv" -> "video/x-matroska"
                "ogv" -> "video/ogg"
                else -> "video/mp4"
            }
        }
    }
}
