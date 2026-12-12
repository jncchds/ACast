package ua.pp.chds.acast

import android.content.Context
import androidx.mediarouter.app.MediaRouteButton
import com.google.android.gms.cast.CastStatusCodes
import com.google.android.gms.cast.MediaLoadRequestData
import com.google.android.gms.cast.framework.CastContext
import com.google.android.gms.cast.framework.CastSession
import com.google.android.gms.cast.framework.SessionManagerListener

/**
 * Loads a [CastRequest] on the connected Cast device, opening the device picker first if needed.
 * Callbacks run on the main thread.
 */
class Caster(private val context: Context, private val routeButton: MediaRouteButton) {

    /** null when Google Play services (and so Cast) is unavailable on this device. */
    private val castContext: CastContext? = try {
        @Suppress("DEPRECATION")
        CastContext.getSharedInstance(context)
    } catch (_: Exception) {
        null
    }

    private var pending: Pair<CastRequest, (Result<String>) -> Unit>? = null

    private val listener = object : SessionManagerListener<CastSession> {
        override fun onSessionStarted(session: CastSession, sessionId: String) {
            Dlna.target = null // the user just picked a Chromecast instead
            flush(session)
        }
        override fun onSessionResumed(session: CastSession, wasSuspended: Boolean) = flush(session)
        override fun onSessionStartFailed(session: CastSession, error: Int) {
            pending?.second?.invoke(Result.failure(Exception(context.getString(R.string.status_session_failed))))
            pending = null
        }
        override fun onSessionStarting(session: CastSession) {}
        override fun onSessionEnding(session: CastSession) {}
        override fun onSessionEnded(session: CastSession, error: Int) {}
        override fun onSessionResuming(session: CastSession, sessionId: String) {}
        override fun onSessionResumeFailed(session: CastSession, error: Int) {}
        override fun onSessionSuspended(session: CastSession, reason: Int) {}
    }

    val isAvailable get() = castContext != null
    val isConnected get() = castContext?.sessionManager?.currentCastSession?.isConnected == true

    fun start() {
        castContext?.sessionManager?.addSessionManagerListener(listener, CastSession::class.java)
    }

    fun stop() {
        castContext?.sessionManager?.removeSessionManagerListener(listener, CastSession::class.java)
    }

    fun cast(req: CastRequest, done: (Result<String>) -> Unit) {
        val ctx = castContext ?: return done(Result.failure(Exception(context.getString(R.string.status_no_play_services))))
        val session = ctx.sessionManager.currentCastSession
        if (session?.isConnected == true) {
            load(session, req, done)
            return
        }
        // Replace any earlier request that never got a device.
        pending?.second?.invoke(Result.failure(Exception("Cancelled.")))
        pending = req to done
        routeButton.showDialog()
    }

    private fun flush(session: CastSession) {
        val (req, done) = pending ?: return
        pending = null
        load(session, req, done)
    }

    private fun load(session: CastSession, req: CastRequest, done: (Result<String>) -> Unit) {
        val client = session.remoteMediaClient
            ?: return done(Result.failure(Exception(context.getString(R.string.status_session_failed))))
        val data = MediaLoadRequestData.Builder()
            .setMediaInfo(req.toMediaInfo())
            .setAutoplay(true)
            .apply { if (!req.isLive && req.currentTime > 1) setCurrentTime((req.currentTime * 1000).toLong()) }
            .build()
        client.load(data).setResultCallback { result ->
            val status = result.status
            if (status.isSuccess) {
                val device = session.castDevice?.friendlyName ?: "TV"
                done(Result.success(context.getString(R.string.status_casting, device)))
            } else {
                val reason = status.statusMessage ?: CastStatusCodes.getStatusCodeString(status.statusCode)
                done(Result.failure(Exception(context.getString(R.string.status_load_failed, reason))))
            }
        }
    }
}
