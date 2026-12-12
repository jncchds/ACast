package ua.pp.chds.acast

import android.app.ForegroundServiceStartNotAllowedException
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.google.android.gms.cast.framework.CastContext

/** Keeps the app, the CPU and the Wi-Fi awake while a TV plays through the phone. */
class RelayService : Service() {
    private val main = Handler(Looper.getMainLooper())
    private var wakeLock: PowerManager.WakeLock? = null
    private var wifiLock: WifiManager.WifiLock? = null

    private val check: Runnable = Runnable { stopWhenIdle() }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            ServiceCompat.startForeground(
                this,
                NOTIFICATION_ID,
                notification(),
                if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE else 0,
            )
        } catch (e: IllegalStateException) {
            // Started while the app was no longer visible: relaying goes on for as long as Android lets it.
            if (Build.VERSION.SDK_INT >= 31 && e is ForegroundServiceStartNotAllowedException) stopSelf() else throw e
            return START_NOT_STICKY
        }
        running = true
        if (!PhoneRelay.inUse) {
            stopSelf() // playback ended before we got here
            return START_NOT_STICKY
        }
        if (intent?.action == ACTION_STOP) {
            stopPlayback()
            stopSelf()
            return START_NOT_STICKY
        }
        hold()
        main.removeCallbacks(check)
        main.postDelayed(check, CHECK_MS)
        return START_NOT_STICKY
    }

    @Suppress("DEPRECATION") // the replacement for HIGH_PERF only works while the screen is on
    private fun hold() {
        if (wakeLock == null) {
            wakeLock = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "acast:relay").apply { acquire(MAX_HOURS * 3_600_000L) }
        }
        if (wifiLock == null) {
            wifiLock = applicationContext.getSystemService(WifiManager::class.java)
                .createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "acast:relay").apply { acquire() }
        }
    }

    private fun stopWhenIdle() {
        // A paused Chromecast fetches nothing but still needs us when it continues.
        if (PhoneRelay.idleMs > IDLE_MS && !chromecastBusy()) stopSelf() else main.postDelayed(check, CHECK_MS)
    }

    private fun chromecastBusy(): Boolean = runCatching {
        @Suppress("DEPRECATION")
        CastContext.getSharedInstance(this).sessionManager.currentCastSession?.remoteMediaClient?.hasMediaSession() == true
    }.getOrDefault(false)

    private fun stopPlayback() {
        Dlna.stop()
        WebScreens.stop()
        if (Caster.isRelaying) runCatching {
            @Suppress("DEPRECATION")
            CastContext.getSharedInstance(this).sessionManager.endCurrentSession(true)
        }
    }

    override fun onDestroy() {
        running = false
        main.removeCallbacks(check)
        wakeLock?.takeIf { it.isHeld }?.release()
        wifiLock?.takeIf { it.isHeld }?.release()
        PhoneRelay.onServiceGone()
        super.onDestroy()
    }

    private fun notification() = NotificationCompat.Builder(this, CHANNEL)
        .setSmallIcon(R.drawable.ic_play)
        .setContentTitle(getString(R.string.relay_title))
        .setContentText(getString(R.string.relay_text))
        .setOngoing(true)
        .setContentIntent(
            PendingIntent.getActivity(this, 0, Intent(this, ReturnActivity::class.java), PendingIntent.FLAG_IMMUTABLE),
        )
        .addAction(
            R.drawable.ic_stop,
            getString(R.string.stop),
            PendingIntent.getService(this, 1, Intent(this, RelayService::class.java).setAction(ACTION_STOP), PendingIntent.FLAG_IMMUTABLE),
        )
        .build()

    override fun onCreate() {
        super.onCreate()
        getSystemService(NotificationManager::class.java)
            .createNotificationChannel(NotificationChannel(CHANNEL, getString(R.string.relay_channel), NotificationManager.IMPORTANCE_LOW))
    }

    companion object {
        private const val ACTION_STOP = "ua.pp.chds.acast.STOP_RELAY"
        private const val CHANNEL = "relay"
        private const val NOTIFICATION_ID = 8765
        private const val CHECK_MS = 60_000L
        private const val IDLE_MS = 30 * 60_000L
        private const val MAX_HOURS = 12

        private var running = false

        fun start(context: Context) {
            // Not allowed when the app went to the background meanwhile; then we just go on without it.
            runCatching { ContextCompat.startForegroundService(context, Intent(context, RelayService::class.java)) }
        }

        fun stop(context: Context) {
            // Stopping a service that is still starting crashes the app; onStartCommand takes care of that case.
            if (running) context.stopService(Intent(context, RelayService::class.java))
        }
    }
}
