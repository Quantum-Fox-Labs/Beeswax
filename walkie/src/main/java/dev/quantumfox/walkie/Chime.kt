package dev.quantumfox.walkie

import android.app.NotificationManager
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.media.MediaPlayer
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * A second of the whistle when a message has come in and Beeswax is not on the screen: res/raw/wk_message.wav,
 * which is [Ringer]'s own sound from 1.6 to 2.6 s. As with rings the phone's own settings decide, by its silent
 * switch, Do Not Disturb and the volume of notifications, and not the mutes in the app. Nothing is shown, so
 * Android has no switch for it: the settings have.
 */
internal class Chime(private val context: Context) {
    private val audio = context.getSystemService(AudioManager::class.java)
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val looks = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION).setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION).build()

    private val silent
        get() = audio.ringerMode != AudioManager.RINGER_MODE_NORMAL ||
            manager.currentInterruptionFilter > NotificationManager.INTERRUPTION_FILTER_ALL

    /** Until it is over, or this is cancelled. */
    suspend fun play() = withContext(Dispatchers.IO) {
        if (silent) return@withContext
        // Null if Android cannot open it just now. It may also throw, if its player has broken down.
        val player = try {
            MediaPlayer.create(context, R.raw.wk_message, looks, AudioManager.AUDIO_SESSION_ID_GENERATE)
        } catch (e: RuntimeException) {
            Log.w("QFWalkie", "Cannot open the message sound: ${e.message}")
            null
        } ?: return@withContext
        // The listener does nothing, but without one Android takes this and the loudspeaker's own request for the same.
        val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK).setAudioAttributes(looks).setOnAudioFocusChangeListener { }.build()
        try {
            ensureActive()
            audio.requestAudioFocus(focus)
            val over = CompletableDeferred<Unit>()
            player.setOnCompletionListener { over.complete(Unit) }
            player.setOnErrorListener { _, _, _ -> over.complete(Unit) }
            player.start()
            // Android has been known to keep the end of a sound to itself.
            withTimeoutOrNull(LATEST_MS) { over.await() }
        } catch (e: IllegalStateException) {
            // Android's player broke down. The next message is to be heard all the same.
            if (e is CancellationException) throw e
            Log.w("QFWalkie", "Message sound: ${e.message}")
        } finally {
            player.release()
            audio.abandonAudioFocusRequest(focus)
        }
    }

    private companion object { const val LATEST_MS = 2_500L }
}
