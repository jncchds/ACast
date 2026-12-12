package ua.pp.chds.acast

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.net.URL
import java.util.concurrent.Executors

/**
 * Plays videos on DLNA (UPnP) TVs. Lives as long as the app's process, so it survives activity changes.
 * Call it from the main thread; callbacks arrive there too.
 */
object Dlna : TvControls {
    private class Playback(val device: DlnaDevice, val req: CastRequest) {
        val client = DlnaClient(device)
        val host: String? = runCatching { URL(device.controlUrl).host }.getOrNull()
        var startedAt = SystemClock.elapsedRealtime()

        /** Set when the TV gets the stream from the phone. */
        @Volatile
        var session: Relay.Session? = null

        /** Set when an HLS stream is sent as one file. The TV can't jump in it, so jumping means starting it anew. */
        @Volatile
        var joined: Relay.Joined? = null

        /** Where in the video the joined file starts. */
        @Volatile
        var offset = 0.0
        var played = false
        var stoppedPolls = 0
        var failedPolls = 0
    }

    private const val POLL_MS = 1_000L
    private const val START_TIMEOUT_MS = 20_000L

    private val main = Handler(Looper.getMainLooper())
    private val network = Executors.newSingleThreadExecutor()

    /** TVs found so far, by name. */
    var devices: List<DlnaDevice> = emptyList()
        private set
    private var scanning = false

    /** Where videos go until the user picks something else; null = Chromecast, or ask. */
    var target: DlnaDevice? = null

    private var playback: Playback? = null
    var state: TvState? = null
        private set

    /** The visible activity: told about new TVs, playback changes and problems worth a message. */
    interface Listener {
        fun onDevices()
        fun onState(state: TvState?)
        fun onProblem(problem: Problem, device: DlnaDevice)
    }

    enum class Problem { NOT_PLAYABLE, LOST }

    /** Polling runs only while someone is watching; the TV keeps playing without us. */
    var listener: Listener? = null
        set(value) {
            field = value
            main.removeCallbacks(poll)
            if (value != null) {
                value.onState(state)
                main.post(poll)
            }
        }

    fun scan() {
        if (scanning) return
        scanning = true
        Thread {
            DlnaDiscovery.scan { found ->
                main.post {
                    devices = (devices.filter { it.id != found.id } + found).sortedBy { it.name.lowercase() }
                    listener?.onDevices()
                }
            }
            main.post { scanning = false }
        }.start()
    }

    /** Start a video on the TV. [done] reports whether the TV accepted it; what happens next arrives in the listener. */
    fun play(device: DlnaDevice, req: CastRequest, done: (Result<Unit>) -> Unit) {
        playback?.let(::release)
        val p = Playback(device, req)
        playback = p
        target = device
        update(TvState(device, req.title, Transport.BUSY, 0, 0))
        run({ open(p) }) { result ->
            if (playback !== p) release(p) // replaced or stopped before the relay was set up
            if (playback === p && result.isFailure) {
                clear()
                if (result.exceptionOrNull() !is DlnaError) {
                    // Not reachable: look again instead of offering it next time.
                    target = null
                    devices = devices - device
                }
            }
            done(result)
        }
    }

    /** Network thread. Through the phone unless it's a plain file the TV can surely get: few DLNA TVs do https or HLS. */
    private fun open(p: Playback) {
        val req = p.req
        val direct = req.kind == "progressive" && req.url.startsWith("http://", ignoreCase = true) && !PhoneRelay.isNeeded(req)
        if (direct) return p.client.open(req.url, req.contentType, req.title)
        val session = PhoneRelay.publish(req).also { p.session = it }
        val joined = runCatching { PhoneRelay.planJoined(session) }.getOrNull()
        p.joined = joined
        if (joined != null) {
            openJoined(p, joined, if (req.isLive) 0.0 else req.currentTime)
        } else {
            // TVs know HLS by its registered name, not the one Chromecast uses.
            val type = if (req.kind == "hls") "application/vnd.apple.mpegurl" else req.contentType
            p.client.open(PhoneRelay.address(session.path, p.host), type, req.title)
        }
    }

    private fun openJoined(p: Playback, joined: Relay.Joined, from: Double) {
        p.offset = joined.startOf(from)
        p.client.open(PhoneRelay.address(joined.path(p.session!!, p.offset), p.host), joined.contentType, p.req.title)
    }

    override fun playPause() {
        val p = playback ?: return
        val pause = state?.transport == Transport.PLAYING
        run({ if (pause) p.client.pause() else p.client.play() }) { pollSoon() }
    }

    override fun seek(seconds: Int) {
        val p = playback ?: return
        state?.let { update(it.copy(time = seconds)) }
        val joined = p.joined
        if (joined == null) {
            run({ p.client.seek(seconds) }) { pollSoon() }
            return
        }
        // To the poll this looks like a new start.
        p.played = false
        p.stoppedPolls = 0
        p.startedAt = SystemClock.elapsedRealtime()
        run({ openJoined(p, joined, seconds.toDouble()) }) { pollSoon() }
    }

    /** Stop the video and forget the TV, so the next video asks where to play. */
    override fun stop() {
        val p = playback ?: return
        target = null
        clear()
        run({ p.client.stop() }) {}
    }

    private fun release(p: Playback) {
        p.session?.let(PhoneRelay::release)
        p.session = null
    }

    private fun clear() {
        playback?.let(::release)
        playback = null
        update(null)
    }

    private fun update(new: TvState?) {
        state = new
        listener?.onState(new)
    }

    private fun <T> run(work: () -> T, done: (Result<T>) -> Unit) {
        network.execute {
            val result = runCatching(work)
            main.post { done(result) }
        }
    }

    private fun pollSoon() {
        main.removeCallbacks(poll)
        if (listener != null) main.post(poll)
    }

    private val poll: Runnable = Runnable { pollOnce() }

    private fun pollOnce() {
        val p = playback
        if (p == null) {
            schedulePoll()
            return
        }
        run({ p.client.transport() to runCatching { p.client.position() }.getOrNull() }) { result ->
            if (playback === p) result.fold({ (transport, position) -> onPolled(p, transport, position) }, { onPollFailed(p) })
            schedulePoll()
        }
    }

    private fun schedulePoll() {
        main.removeCallbacks(poll)
        if (listener != null) main.postDelayed(poll, POLL_MS)
    }

    private fun onPolled(p: Playback, transport: Transport, position: DlnaClient.Position?) {
        p.failedPolls = 0
        if (transport == Transport.PLAYING && !p.played) {
            p.played = true
            // Most TVs can only jump once they are playing.
            val from = p.req.currentTime.toInt()
            if (from > 1 && !p.req.isLive && p.joined == null) run({ p.client.seek(from) }) {}
        }
        if (transport == Transport.STOPPED) {
            p.stoppedPolls++
            if (p.played) {
                if (p.stoppedPolls >= 2) clear() // the end, or stopped with the TV's remote
                return
            }
            if (SystemClock.elapsedRealtime() - p.startedAt > START_TIMEOUT_MS) {
                clear()
                listener?.onProblem(Problem.NOT_PLAYABLE, p.device)
                return
            }
        } else {
            p.stoppedPolls = 0
        }
        val shown = if (transport == Transport.STOPPED) Transport.BUSY else transport
        val old = state
        val joined = p.joined
        val time = position?.time?.let { if (joined == null) it else it + p.offset.toInt() }
        val duration = joined?.duration?.toInt() ?: position?.duration
        update(TvState(p.device, p.req.title, shown, time ?: old?.time ?: 0, duration ?: old?.duration ?: 0))
    }

    private fun onPollFailed(p: Playback) {
        if (++p.failedPolls < 4) return
        target = null
        devices = devices - p.device
        clear()
        listener?.onProblem(Problem.LOST, p.device)
    }
}
