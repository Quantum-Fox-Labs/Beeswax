package dev.quantumfox.walkie

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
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
import kotlinx.coroutines.launch

/**
 * Lets a file that is being copied into the vault, or out of it, get there after somebody has left
 * the app, also when the walkie-talkie is off. Without it Android stops the app halfway. It says
 * nothing about which files, and ends with the last of them.
 */
class CopyService : Service() {
    private var awake: PowerManager.WakeLock? = null
    private var watching: Job? = null
    private var last = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val standing = runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        }.onFailure { Log.w("QFWalkie", "Not allowed to go on copying: ${it.javaClass.simpleName}") }.isSuccess
        last = startId
        if (!standing) { stopSelf(startId); return START_NOT_STICKY }
        if (awake == null) awake = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "quantumfox:copy").apply { setReferenceCounted(false); acquire(MOST_MS) }
        if (watching == null) watching = CoroutineScope(Dispatchers.Main.immediate).launch {
            // Not if another has been asked for meanwhile.
            Walkie.get(this@CopyService).copies.collect { if (it == 0) stopSelf(last) }
        }
        return START_NOT_STICKY
    }

    /** Android 15 allows six hours a day. The copy goes on for as long as the app is left alone. */
    override fun onTimeout(startId: Int, type: Int) = stopSelf()

    override fun onDestroy() {
        watching?.cancel()
        awake?.takeIf { it.isHeld }?.release()
        super.onDestroy()
    }

    private fun notification() = run {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.wk_copy_channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
        )
        val open = packageManager.getLaunchIntentForPackage(packageName)?.let { PendingIntent.getActivity(this, 0, it, PendingIntent.FLAG_IMMUTABLE) }
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.wk_ic_notification)
            .setContentTitle(getString(R.string.wk_copy_title))
            .setContentText(getString(R.string.wk_copy_text))
            .setContentIntent(open)
            .setOngoing(true).setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .build()
    }

    internal companion object {
        private const val CHANNEL = "wk_copying"
        private const val NOTIFICATION_ID = 7071
        private const val MOST_MS = 6 * 60 * 60 * 1_000L

        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, CopyService::class.java)) }
                .onFailure { Log.w("QFWalkie", "No service for the copy: ${it.javaClass.simpleName}") }
        }
    }
}
