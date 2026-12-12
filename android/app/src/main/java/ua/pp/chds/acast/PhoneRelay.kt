package ua.pp.chds.acast

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.webkit.CookieManager
import android.webkit.WebSettings
import androidx.core.content.edit
import java.io.IOException

/**
 * The phone's side of everything TVs fetch from it: the [Relay] for streams they can't get themselves and the
 * receiver page. Also remembers how the browser asked for things, so the relay can ask the same way.
 * The server runs while the app is open or something plays ([RelayService] keeps the app alive then).
 */
@SuppressLint("StaticFieldLeak") // the application context
object PhoneRelay {
    private const val KEY_ALWAYS = "relay_always"
    private const val KEY_SCREENS = "web_screens"
    private const val REMEMBER = 400

    private lateinit var context: Context
    private lateinit var prefs: SharedPreferences
    private val main = Handler(Looper.getMainLooper())
    private val relay = Relay(::headersFor)
    private val server = HttpServer(::handle)
    private var appVisible = false

    private val userAgent by lazy { WebSettings.getDefaultUserAgent(context) }

    /** Headers the browser sent, by address and by server. */
    private val byUrl = lru()
    private val byServer = lru()

    private fun lru() = object : LinkedHashMap<String, Map<String, String>>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: Map.Entry<String, Map<String, String>>) = size > REMEMBER
    }

    fun init(context: Context) {
        if (::context.isInitialized) return
        this.context = context.applicationContext
        prefs = context.getSharedPreferences("relay", Context.MODE_PRIVATE)
    }

    /** Play everything through the phone, even what the TV could fetch itself. */
    var always: Boolean
        get() = prefs.getBoolean(KEY_ALWAYS, false)
        set(value) = prefs.edit { putBoolean(KEY_ALWAYS, value) }

    val port get() = server.port

    val inUse get() = !relay.isEmpty

    /** Nothing was fetched for this long. */
    val idleMs get() = (System.nanoTime() - relay.lastUse) / 1_000_000

    // region Running

    /** Once another screen was used, pages left open on it find the phone again whenever the app opens. */
    fun onAppVisible(visible: Boolean) {
        appVisible = visible
        if (visible && prefs.getBoolean(KEY_SCREENS, false)) runCatching { server.start() }
        if (!visible) stopIfUnused()
    }

    @Throws(IOException::class)
    fun startForScreens() {
        server.start()
        prefs.edit { putBoolean(KEY_SCREENS, true) }
    }

    private fun stopIfUnused() {
        if (!appVisible && relay.isEmpty) server.stop()
    }

    /** Make a stream available to TVs. Any thread. */
    @Throws(IOException::class)
    fun publish(req: CastRequest): Relay.Session {
        server.start()
        val session = Relay.Session(req.url, req.kind, req.contentType, req.pageUrl)
        relay.add(session)
        main.post { if (!relay.isEmpty) RelayService.start(context) }
        return session
    }

    fun planJoined(session: Relay.Session) = relay.planJoined(session)

    /** The address of one of our paths for the TV at [tvHost]. */
    @Throws(IOException::class)
    fun address(path: String, tvHost: String?): String {
        val local = LocalNet.addressFor(tvHost) ?: throw IOException(context.getString(R.string.relay_no_wifi))
        return "http://$local:${server.port}$path"
    }

    fun release(session: Relay.Session) {
        relay.remove(session.id)
        main.post {
            if (relay.isEmpty) {
                RelayService.stop(context)
                stopIfUnused()
            }
        }
    }

    /** Android or the user ended the service. */
    fun onServiceGone() {
        relay.clear()
        stopIfUnused()
    }

    // endregion

    /** Can the TV not get this stream by itself? Blocks for links that didn't come from a page. */
    fun isNeeded(req: CastRequest) = always || (req.relay ?: !Relay.isOpen(req.url, req.kind))

    private fun handle(x: HttpServer.Exchange) {
        if (relay.handle(x) || WebScreens.handle(x)) return
        val (asset, type) = when (x.path) {
            "/" -> "receiver.html" to "text/html; charset=utf-8"
            "/receiver.js" -> "receiver.js" to "text/javascript; charset=utf-8"
            else -> return x.send(404)
        }
        x.send(200, type, context.assets.open(asset).use { it.readBytes() }, mapOf("Cache-Control" to "no-cache"))
    }

    // region Asking like the browser

    /** Remember a request the browser makes. Any thread. */
    fun note(uri: Uri, headers: Map<String, String>) {
        val kept = headers.filterKeys { it.lowercase() !in OURS }
        synchronized(byUrl) {
            byUrl[uri.toString()] = kept
            // Requests for media say more about other media than, say, a style sheet's.
            val server = serverOf(uri)
            if (isMedia(uri)) byServer["media $server"] = kept
            byServer[server] = kept
        }
    }

    private fun headersFor(url: String, session: Relay.Session): Map<String, String> {
        val uri = Uri.parse(url)
        val server = serverOf(uri)
        val seen = synchronized(byUrl) { byUrl[url] ?: byServer["media $server"] ?: byServer[server] }
        val headers = LinkedHashMap<String, String>()
        if (seen != null) headers += seen
        fun fill(name: String, value: String) {
            if (headers.keys.none { it.equals(name, ignoreCase = true) }) headers[name] = value
        }
        fill("User-Agent", userAgent)
        fill("Accept", "*/*")
        val page = session.pageUrl?.let(Uri::parse)?.let(::serverOf)
        if (page != null) {
            fill("Referer", "$page/")
            if (session.kind != "progressive" && page != server) fill("Origin", page)
        }
        CookieManager.getInstance().getCookie(url)?.let { headers["Cookie"] = it }
        return headers
    }

    private fun serverOf(uri: Uri) = "${uri.scheme}://${uri.encodedAuthority}".lowercase()

    private fun isMedia(uri: Uri) = Regex("""\.(m3u8?|mpd|ts|m4s|mp4|m4a|m4v|webm|aac|key|cmf[va])$""").containsMatchIn(uri.path.orEmpty().lowercase())

    /** Headers that belong to one request or connection, or that the relay sets itself. */
    private val OURS = setOf(
        "range", "if-range", "if-none-match", "if-modified-since", "accept-encoding", "connection", "host", "content-length", "content-type", "cookie",
    )

    // endregion
}
