package dev.quantumfox.walkie

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Keeps this app from being frozen while another one plays a video of the vault, which it reads from
 * here piece by piece. Only needed while the walkie-talkie is off, as [WalkieService] does the same.
 * It holds no wake lock: whoever plays keeps the phone awake.
 */
class LendService : Service() {
    private var watching: Job? = null
    private var last = 0

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val standing = runCatching {
            ServiceCompat.startForeground(this, NOTIFICATION_ID, notification(), if (Build.VERSION.SDK_INT >= 29) ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC else 0)
        }.onFailure { Log.w("QFWalkie", "Not allowed to keep a video playing: ${it.javaClass.simpleName}") }.isSuccess
        last = startId
        // With its number: another start may be on its way, and ending that one unanswered would end the app.
        if (!standing) { stopSelf(startId); return START_NOT_STICKY }
        if (watching == null) watching = CoroutineScope(Dispatchers.Main.immediate).launch {
            while (true) {
                // Not if another has been lent meanwhile. Once the walkie-talkie is on, its own service does this.
                if (!Lending.inUse() || Walkie.get(this@LendService).on.value) stopSelf(last)
                delay(LOOK_MS)
            }
        }
        return START_NOT_STICKY
    }

    /** Android 15 allows six hours a day. */
    override fun onTimeout(startId: Int, type: Int) = stopSelf()

    override fun onDestroy() {
        watching?.cancel()
        super.onDestroy()
    }

    private fun notification() = run {
        getSystemService(NotificationManager::class.java).createNotificationChannel(
            NotificationChannel(CHANNEL, getString(R.string.wk_lend_channel), NotificationManager.IMPORTANCE_LOW).apply { setShowBadge(false) },
        )
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.wk_ic_notification)
            .setContentTitle(getString(R.string.wk_lend_title))
            .setContentText(getString(R.string.wk_lend_text))
            .setOngoing(true).setSilent(true)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setVisibility(NotificationCompat.VISIBILITY_SECRET)
            .build()
    }

    internal companion object {
        private const val CHANNEL = "wk_lending"
        private const val NOTIFICATION_ID = 7072
        private const val LOOK_MS = 5_000L

        /** Allowed while this app is on the screen, and for a moment after. */
        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, LendService::class.java)) }
                .onFailure { Log.w("QFWalkie", "No service for the video: ${it.javaClass.simpleName}") }
        }
    }
}
