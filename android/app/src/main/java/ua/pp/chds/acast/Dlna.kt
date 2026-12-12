package ua.pp.chds.acast

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.util.concurrent.Executors

/**
 * Plays videos on DLNA (UPnP) TVs. Lives as long as the app's process, so it survives activity changes.
 * Call it from the main thread; callbacks arrive there too.
 */
object Dlna {
    data class State(
        val device: DlnaDevice,
        val title: String,
        val transport: DlnaClient.Transport,
        val time: Int,
        val duration: Int,
    )

    private class Playback(val device: DlnaDevice, val req: CastRequest) {
        val client = DlnaClient(device)
        val startedAt = SystemClock.elapsedRealtime()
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
    var state: State? = null
        private set

    /** The visible activity: told about new TVs, playback changes and problems worth a message. */
    interface Listener {
        fun onDevices()
        fun onState(state: State?)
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
        val p = Playback(device, req)
        playback = p
        target = device
        update(State(device, req.title, DlnaClient.Transport.BUSY, 0, 0))
        // TVs know HLS by its registered name, not the one Chromecast uses.
        val type = if (req.kind == "hls") "application/vnd.apple.mpegurl" else req.contentType
        run({ p.client.open(req.url, type, req.title) }) { result ->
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

    fun playPause() {
        val p = playback ?: return
        val pause = state?.transport == DlnaClient.Transport.PLAYING
        run({ if (pause) p.client.pause() else p.client.play() }) { pollSoon() }
    }

    fun seek(seconds: Int) {
        val p = playback ?: return
        state?.let { update(it.copy(time = seconds)) }
        run({ p.client.seek(seconds) }) { pollSoon() }
    }

    /** Stop the video and forget the TV, so the next video asks where to play. */
    fun stop() {
        val p = playback ?: return
        target = null
        clear()
        run({ p.client.stop() }) {}
    }

    private fun clear() {
        playback = null
        update(null)
    }

    private fun update(new: State?) {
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

    private fun onPolled(p: Playback, transport: DlnaClient.Transport, position: DlnaClient.Position?) {
        p.failedPolls = 0
        if (transport == DlnaClient.Transport.PLAYING && !p.played) {
            p.played = true
            // Most TVs can only jump once they are playing.
            val from = p.req.currentTime.toInt()
            if (from > 1 && !p.req.isLive) run({ p.client.seek(from) }) {}
        }
        if (transport == DlnaClient.Transport.STOPPED) {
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
        val shown = if (transport == DlnaClient.Transport.STOPPED) DlnaClient.Transport.BUSY else transport
        val old = state
        update(State(p.device, p.req.title, shown, position?.time ?: old?.time ?: 0, position?.duration ?: old?.duration ?: 0))
    }

    private fun onPollFailed(p: Playback) {
        if (++p.failedPolls < 4) return
        target = null
        devices = devices - p.device
        clear()
        listener?.onProblem(Problem.LOST, p.device)
    }
}
