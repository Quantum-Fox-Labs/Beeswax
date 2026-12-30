package dev.quantumfox.walkie

import android.annotation.SuppressLint
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Keeps the connection open while no screen is showing.
 *
 * Android insists on a notification for this. Its words come from two string resources,
 * which :app fills in, and tapping it opens the app.
 */
class WalkieService : Service() {

    private var awake: PowerManager.WakeLock? = null
    private var watching: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    @SuppressLint("WakelockTimeout")
    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // Refused when started from the background on some phones; a throw out of here
        // would take the whole app down with it.
        val standing = runCatching {
            ServiceCompat.startForeground(
                this, NOTIFICATION_ID, notification(),
                if (Build.VERSION.SDK_INT >= 34) ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE else 0,
            )
        }.onFailure { Log.w("QFWalkie", "Not allowed to stay running: ${it.message}") }.isSuccess
        if (!standing || !Walkie.isOn(this)) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (intent?.action == SILENCE) Walkie.get(this).silenceRing()
        if (awake == null) {
            // The pings have to go out on time. With the processor asleep they do not, and
            // each end concludes that the other has gone.
            val lock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "quantumfox:walkie")
                .apply { setReferenceCounted(false); acquire() }
            awake = lock
            // Without a network, or with nobody to be connected to, there are no pings, and the
            // phone may sleep. Android wakes it when a network comes.
            watching = CoroutineScope(Dispatchers.Main.immediate).launch {
                Walkie.get(this@WalkieService).needed.collectLatest { needed ->
                    if (needed) lock.acquire() else { delay(60_000); lock.release() }
                }
            }
        }
        Walkie.get(this).serviceReady()
        return START_STICKY
    }

    override fun onDestroy() {
        watching?.cancel()
        watching = null
        awake?.takeIf { it.isHeld }?.release()
        awake = null
        super.onDestroy()
    }

    private fun notification() = run {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.wk_notification_channel), NotificationManager.IMPORTANCE_LOW)
                .apply { setShowBadge(false) },
        )
        val open = packageManager.getLaunchIntentForPackage(packageName)
            ?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE) }
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.wk_ic_notification)
            .setContentTitle(getString(R.string.wk_notification_title))
            .setContentText(getString(R.string.wk_notification_text))
            .setContentIntent(open)
            .setOngoing(true)
            .setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .build()
    }

    companion object {
        /** From the button on a ring's notification. */
        internal const val SILENCE = "dev.quantumfox.walkie.SILENCE"
        private const val CHANNEL = "wk_connection"
        private const val NOTIFICATION_ID = 7070

        internal fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, WalkieService::class.java)) }
                .onFailure { Log.w("QFWalkie", "Could not start: ${it.message}") }
        }

        internal fun stop(context: Context) {
            context.stopService(Intent(context, WalkieService::class.java))
        }
    }
}

/** After a restart of the phone, or an update of the app, carry on if it was on. */
class WalkieRestartReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val expected = intent.action == Intent.ACTION_BOOT_COMPLETED || intent.action == Intent.ACTION_MY_PACKAGE_REPLACED
        if (expected && Walkie.isOn(context)) WalkieService.start(context)
    }
}
