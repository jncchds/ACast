package ua.pp.chds.acast

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import org.json.JSONException
import org.json.JSONObject
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

/** A browser on another device that has our receiver page open. */
data class WebScreen(override val id: String, override val name: String, val address: String) : Tv

/**
 * Plays videos in browsers that have the receiver page open (android/js/receiver.ts), through the relay.
 * The page keeps an event stream open (GET /api/events) for commands and posts its state (POST /api/state).
 * Call everything but [handle] from the main thread; callbacks arrive there too.
 */
object WebScreens : TvControls {
    interface Listener {
        fun onScreens()
        fun onScreenState(state: TvState?)
        fun onScreenProblem(text: String?, screen: WebScreen)
    }

    private class Link(val screen: WebScreen) {
        val commands = LinkedBlockingQueue<String>()

        @Volatile
        var seenAt = SystemClock.elapsedRealtime()
    }

    private class Playback(val screen: WebScreen, val link: Link, val req: CastRequest, val session: Relay.Session)

    private val main = Handler(Looper.getMainLooper())
    private val links = ConcurrentHashMap<String, Link>()

    /** Screens with the page open, by name. */
    var screens: List<WebScreen> = emptyList()
        private set
    var target: WebScreen? = null
    var state: TvState? = null
        private set
    var listener: Listener? = null
        set(value) {
            field = value
            value?.onScreenState(state)
        }
    private var playback: Playback? = null

    fun play(screen: WebScreen, req: CastRequest): Boolean {
        val link = links[screen.id] ?: return false
        val old = playback
        val session = PhoneRelay.publish(req)
        playback = Playback(screen, link, req, session)
        old?.let {
            PhoneRelay.release(it.session)
            if (it.screen.id != screen.id) send(it.screen, JSONObject().put("type", "stop"))
        }
        target = screen
        update(TvState(screen, req.title, Transport.BUSY, 0, 0))
        link.commands.add(
            JSONObject().put("type", "load").put("media", session.id).put("url", session.path).put("kind", req.kind)
                .put("title", req.title).put("poster", req.poster ?: "").put("time", if (req.isLive) 0.0 else req.currentTime).toString(),
        )
        return true
    }

    override fun playPause() {
        val type = if (state?.transport == Transport.PLAYING) "pause" else "play"
        playback?.let { send(it.screen, JSONObject().put("type", type)) }
    }

    override fun seek(seconds: Int) {
        val p = playback ?: return
        state?.let { update(it.copy(time = seconds)) }
        send(p.screen, JSONObject().put("type", "seek").put("time", seconds))
    }

    override fun stop() {
        playback?.let { send(it.screen, JSONObject().put("type", "stop")) }
        target = null
        clear()
    }

    private fun send(screen: WebScreen, command: JSONObject) {
        links[screen.id]?.commands?.add(command.toString())
    }

    private fun clear() {
        playback?.let { PhoneRelay.release(it.session) }
        playback = null
        update(null)
    }

    private fun update(new: TvState?) {
        state = new
        listener?.onScreenState(new)
    }

    /** Requests from the page, on a server thread. @return false when it isn't one. */
    fun handle(x: HttpServer.Exchange): Boolean {
        if (!x.path.startsWith("/api/")) return false
        // Other web pages must not register as screens or report for one.
        val origin = x.headers["origin"]
        if (origin != null && origin != "http://${x.headers["host"]}") {
            x.send(403)
            return true
        }
        when {
            x.path == "/api/events" && x.method == "GET" -> events(x)
            x.path == "/api/state" && x.method == "POST" -> {
                val o = try {
                    JSONObject(x.body)
                } catch (_: JSONException) {
                    x.send(400)
                    return true
                }
                links[o.optString("id")]?.seenAt = SystemClock.elapsedRealtime()
                main.post { onReport(o) }
                x.respond(204)
            }
            else -> x.send(404)
        }
        return true
    }

    private fun events(x: HttpServer.Exchange) {
        val query = x.query.split('&').associate { it.substringBefore('=') to java.net.URLDecoder.decode(it.substringAfter('=', ""), "UTF-8") }
        val id = query["id"].orEmpty()
        if (!Regex("[A-Za-z0-9]{16,64}").matches(id)) return x.send(400)
        val name = query["name"].orEmpty().filter { !it.isISOControl() }.take(40).ifBlank { "Browser" }
        val link = Link(WebScreen(id, name, x.remote.hostAddress.orEmpty()))
        links[id] = link
        main.post { refresh() }
        try {
            val out = x.respond(200, mapOf("Content-Type" to "text/event-stream", "Cache-Control" to "no-store"))
            out.write("retry: 2000\n\n".toByteArray())
            out.flush()
            // The page reports every few seconds; a TV that was switched off doesn't say goodbye.
            while (links[id] === link && SystemClock.elapsedRealtime() - link.seenAt < SILENCE_MS) {
                val command = link.commands.poll(5, TimeUnit.SECONDS)
                out.write((if (command == null) ":\n\n" else "data: $command\n\n").toByteArray())
                out.flush()
            }
        } catch (_: IOException) {
            // closed
        } finally {
            if (links.remove(id, link)) main.postDelayed({ onGone(id) }, RECONNECT_MS)
        }
    }

    private fun refresh() {
        screens = links.values.map { it.screen }.sortedBy { it.name.lowercase() }
        listener?.onScreens()
    }

    private fun onGone(id: String) {
        if (links.containsKey(id)) return // came back
        refresh()
        if (target?.id == id) target = null
        val p = playback ?: return
        if (p.screen.id != id) return
        clear()
        listener?.onScreenProblem(null, p.screen)
    }

    private fun onReport(o: JSONObject) {
        val p = playback ?: return
        if (o.optString("id") != p.screen.id) return
        // A report about another video was on its way while we sent this one, unless the page lost it by reloading.
        val reloaded = o.optBoolean("fresh") && links[p.screen.id] !== p.link
        if (o.optString("media") != p.session.id && !reloaded) return
        when (val transport = o.optString("state")) {
            "ended", "idle" -> clear()
            "error" -> {
                clear()
                listener?.onScreenProblem(o.optString("error").take(200), p.screen)
            }
            else -> update(
                TvState(
                    p.screen,
                    p.req.title,
                    when (transport) {
                        "playing" -> Transport.PLAYING
                        "paused" -> Transport.PAUSED
                        else -> Transport.BUSY
                    },
                    seconds(o, "time"),
                    seconds(o, "duration"),
                ),
            )
        }
    }

    private fun seconds(o: JSONObject, name: String) = o.optDouble(name, 0.0).takeIf { it.isFinite() && it in 0.0..1e7 }?.toInt() ?: 0

    private const val SILENCE_MS = 40_000L
    private const val RECONNECT_MS = 8_000L
}
