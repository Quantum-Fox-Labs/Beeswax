package dev.quantumfox.walkie

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentResolver
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.RingtoneManager
import android.net.Uri
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import dev.quantumfox.walkie.ui.WalkieActivity

/**
 * Makes a ring heard and seen. It is Android that plays it, as a notification's sound, so
 * what decides is the phone's own settings: silent, Do Not Disturb, and the "Rings" switch
 * among this app's notifications. The mutes in the app have no say.
 *
 * Android keeps the sound a channel was made with, so another sound takes another channel, and
 * the channel is where the sound in use is kept. It may have been changed in the phone's own
 * settings, which is as good. To change our own ring, replace res/raw/wk_ring.m4a; [Chime] has a piece of it.
 */
internal class Ringer(private val context: Context) {
    private val manager = context.getSystemService(NotificationManager::class.java)

    private val prefs = context.getSharedPreferences("walkie", Context.MODE_PRIVATE)
    /** By name and not by number, which the next version may give to something else. */
    val own: Uri = Uri.parse("${ContentResolver.SCHEME_ANDROID_RESOURCE}://${context.packageName}/raw/wk_ring")
    private val rings get() = RINGS + prefs.getInt(NUMBER, 1)

    /** One of the phone's own ringtones. */
    class Sound(val uri: Uri, val name: String)

    fun sounds(): List<Sound> = sounds(context)

    /** What rings now: null for our own, [Uri.EMPTY] for no sound at all. */
    fun sound(): Uri? {
        val channel = manager.getNotificationChannel(rings) ?: return null
        val sound = channel.sound ?: return Uri.EMPTY
        return sound.takeIf { it.scheme != ContentResolver.SCHEME_ANDROID_RESOURCE }
    }

    /** Rings have been switched off or made silent in the phone's settings. */
    val off get() = !manager.areNotificationsEnabled() ||
        manager.getNotificationChannel(rings).let { it != null && it.importance < NotificationManager.IMPORTANCE_DEFAULT }

    /**
     * Ring with [sound] from now on; null for our own. What else was set for rings in the phone's
     * settings is taken along, but for the leave to come through Do Not Disturb and what a locked
     * screen shows of them, which only the person can set: see [lost].
     */
    @Synchronized fun use(sound: Uri?) {
        val before = manager.getNotificationChannel(rings)
        prefs.edit().putInt(NUMBER, prefs.getInt(NUMBER, 1) + 1).putString(PICKED, sound?.toString()).apply()
        make(sound ?: own, before)
        if (before == null) return
        val after = manager.getNotificationChannel(rings)
        if (after?.canBypassDnd() != before.canBypassDnd() || after.lockscreenVisibility != before.lockscreenVisibility) prefs.edit().putBoolean(LOST, true).apply()
        manager.deleteNotificationChannel(before.id)
    }

    /** Whether something they had set for rings has to be set again, for them to be told once. */
    fun lost(): Boolean = prefs.getBoolean(LOST, false).also { if (it) prefs.edit().remove(LOST).apply() }

    /**
     * Android remembers the importance a channel began with, and goes back to that when rings are
     * switched off and on again. So it always begins high, and is lowered to what it was after that.
     */
    private fun make(sound: Uri, like: NotificationChannel?) {
        make(sound, like, NotificationManager.IMPORTANCE_HIGH)
        if (like != null && like.importance < NotificationManager.IMPORTANCE_HIGH) make(sound, like, like.importance)
    }

    private fun make(sound: Uri, like: NotificationChannel?, importance: Int) = manager.createNotificationChannel(
        NotificationChannel(rings, context.getString(R.string.wk_rings_channel), importance).apply {
            description = context.getString(R.string.wk_rings_channel_about)
            setSound(sound, AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build())
            vibrationPattern = VIBRATION
            enableVibration(like?.shouldVibrate() ?: true)
            like?.let { setShowBadge(it.canShowBadge()) }
        },
    )

    /** A ringtone can go, with an update of the phone say. Android would then show no ring at all. */
    private fun ready() {
        val picked = prefs.getString(PICKED, null)
        val now = manager.getNotificationChannel(rings)
        if (now == null) make(picked?.let(Uri::parse) ?: own, null)
        if (picked != null && (now == null || now.sound?.toString() == picked) && !opens(Uri.parse(picked))) use(null)
        // An earlier version kept our own by its number, which may be another's by now.
        val ours = now?.sound?.takeIf { it.scheme == ContentResolver.SCHEME_ANDROID_RESOURCE } ?: return
        if (ours != own && ours.lastPathSegment != R.raw.wk_ring.toString()) use(null)
    }

    private fun opens(sound: Uri) = runCatching { context.contentResolver.openAssetFileDescriptor(sound, "r")!!.close() }.isSuccess

    @Synchronized fun ring(contactId: String, name: String) {
        ready()
        val silence = PendingIntent.getService(
            context, 1, Intent(context, WalkieService::class.java).setAction(WalkieService.SILENCE), PendingIntent.FLAG_IMMUTABLE,
        )
        val ringing = about(rings, contactId, context.getString(R.string.wk_ring_in, name), R.string.wk_ring_in_someone)
            .setContentText(context.getString(R.string.wk_ring_in_tap))
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setPriority(NotificationCompat.PRIORITY_HIGH)
            .setTimeoutAfter(Walkie.RING_MS + 2_000)
            .addAction(0, context.getString(R.string.wk_ring_silence), silence)
            .build()
        // Again and again until it is taken away, which is at the latest after RING_MS.
        ringing.flags = ringing.flags or Notification.FLAG_INSISTENT
        show(contactId, ID, ringing)
    }

    /** Not a change to the ringing one: that one's time limit would take this away as well. */
    fun missed(contactId: String, name: String) {
        clear(contactId)
        manager.createNotificationChannel(
            NotificationChannel(MISSED, context.getString(R.string.wk_missed_channel), NotificationManager.IMPORTANCE_LOW),
        )
        show(contactId, MISSED_ID, about(MISSED, contactId, context.getString(R.string.wk_ring_missed, name), R.string.wk_ring_missed_someone).setSilent(true).build())
    }

    fun clear(contactId: String) {
        manager.cancel(contactId, ID)
        manager.cancel(contactId, MISSED_ID)
    }

    /** Who it is stays off a locked screen that hides such things. */
    private fun about(channel: String, contactId: String, text: String, publicly: Int): NotificationCompat.Builder {
        val open = PendingIntent.getActivity(
            context, contactId.hashCode(), WalkieActivity.intent(context, contactId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        fun base(title: String) = NotificationCompat.Builder(context, channel)
            .setSmallIcon(R.drawable.wk_ic_notification).setContentTitle(title).setContentIntent(open).setAutoCancel(true)
        return base(text).setVisibility(NotificationCompat.VISIBILITY_PRIVATE)
            .setPublicVersion(base(context.getString(publicly)).build())
    }

    @SuppressLint("MissingPermission") // Without it Android shows nothing, and the app still marks the ring as missed.
    private fun show(contactId: String, id: Int, notification: Notification) {
        runCatching { NotificationManagerCompat.from(context).notify(contactId, id, notification) }
            .onFailure { Log.w("QFWalkie", "Could not show a ring: ${it.message}") }
    }

    companion object {
        /** Those that every app may use. Takes a moment. */
        fun sounds(context: Context): List<Sound> = runCatching {
            val all = RingtoneManager(context).apply { setType(RingtoneManager.TYPE_RINGTONE) }
            all.cursor.use { list ->
                List(list.count) { at ->
                    list.moveToPosition(at)
                    Sound(all.getRingtoneUri(at), list.getString(RingtoneManager.TITLE_COLUMN_INDEX))
                }
            }
        }.getOrElse { Log.w("QFWalkie", "Ringtones: ${it.message}"); emptyList() }

        /** And a number after it, a new one for every other sound. */
        private const val RINGS = "wk_rings_"
        private const val NUMBER = "ring-channel"
        private const val PICKED = "ring-sound"
        private const val LOST = "ring-set-again"
        private const val MISSED = "wk_missed_rings"
        private const val ID = 7071
        private const val MISSED_ID = 7072
        private val VIBRATION = longArrayOf(0, 600, 400, 600, 1_400)
    }
}
