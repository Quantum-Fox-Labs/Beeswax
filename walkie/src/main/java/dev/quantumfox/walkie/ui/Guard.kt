package dev.quantumfox.walkie.ui

import android.app.Activity
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.view.WindowManager.LayoutParams.FLAG_SECURE
import androidx.core.content.ContextCompat
import dev.quantumfox.walkie.audio.Speaker
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * The three switches in the settings that keep others out of the app, and whether it is locked
 * just now. For the main thread.
 *
 * The lock is a door and not a safe: it keeps somebody who has the unlocked phone in their
 * hand from reading and talking. What is stored is sealed whether it is on or not, and with
 * it on people are still heard and can still ring.
 */
object Guard {
    private const val LOCK = "app-lock"
    private const val NO_PICTURES = "block-screenshots"
    private const val NO_SOUND = "block-sound"
    /** Long enough to pick a picture or answer another app without having to unlock again. */
    private const val AWAY_MS = 30_000L
    /** Enough to look for a file. */
    private const val CHOOSING_MS = 120_000L

    private var unlocked = false
    private var leftAt: Long? = null

    private fun prefs(context: Context) = context.getSharedPreferences("walkie", Context.MODE_PRIVATE)

    internal fun lockOn(context: Context) = prefs(context).getBoolean(LOCK, false)
    internal fun setLock(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(LOCK, on).apply()
        unlocked = true
    }

    internal fun picturesBlocked(context: Context) = prefs(context).getBoolean(NO_PICTURES, true)
    internal fun blockPictures(context: Context, on: Boolean) = prefs(context).edit().putBoolean(NO_PICTURES, on).apply()

    /** Android lets no ordinary app record what another one plays before version 10, and has nothing to switch there. */
    internal val soundCanBeBlocked = Build.VERSION.SDK_INT >= 29
    internal fun soundBlocked(context: Context) = prefs(context).getBoolean(NO_SOUND, true)
    internal fun blockSound(context: Context, on: Boolean) {
        prefs(context).edit().putBoolean(NO_SOUND, on).apply()
        protectSound(context)
        Speaker.rulesChanged()
    }

    /**
     * For all that this app begins to play from here on. Android forgets it when the app ends,
     * so it is said again at every start, before there is anything to hear.
     */
    internal fun protectSound(context: Context) {
        if (Build.VERSION.SDK_INT >= 29) context.getSystemService(AudioManager::class.java).allowedCapturePolicy =
            if (soundBlocked(context)) AudioAttributes.ALLOW_CAPTURE_BY_NONE else AudioAttributes.ALLOW_CAPTURE_BY_ALL
    }

    /** The phone has a fingerprint, PIN, pattern or password of its own to ask for. */
    internal fun canAsk(context: Context) = context.getSystemService(KeyguardManager::class.java).isDeviceSecure

    /**
     * A phone that no longer has a screen lock is not asked for one: it would never open again,
     * and taking the phone's lock away took the very same PIN.
     */
    internal fun locked(context: Context) = lockOn(context) && !unlocked && canAsk(context)

    internal fun open() { unlocked = true }

    private val _vault = MutableStateFlow(false)
    /** Somebody has just come through the door of the vault, and it has been on the screen since. Never written down. */
    internal val vault: StateFlow<Boolean> = _vault.asStateFlow()
    internal var vaultOpen by _vault::value

    private var watching = false
    /** Since when Android has been asking which file or where to, in front of the vault. */
    private var waitingSince = 0L

    /** Counts the openings, so that a screen that goes away late does not close the vault on the one after it. */
    internal var opening = 0
        private set
    internal fun vaultLeft(mine: Int) { if (mine == opening) vaultOpen = false }

    /** Through the door. Any question that was in front of it before is over, however that was left. */
    internal fun openVault(context: Context) {
        waitingSince = 0
        opening++
        if (!watching) {
            watching = true
            // The screen of the vault closes with a dark phone by itself, but not while something else lies over it.
            // For good, because Android may only pass this on after somebody has come back.
            ContextCompat.registerReceiver(context.applicationContext, object : BroadcastReceiver() {
                override fun onReceive(context: Context, intent: Intent) { vaultOpen = false }
            }, IntentFilter(Intent.ACTION_SCREEN_OFF), ContextCompat.RECEIVER_NOT_EXPORTED)
        }
        vaultOpen = true
    }

    /** The vault stays open behind that question, but not if the phone goes dark meanwhile, nor for long. Answers with what to call it by. */
    internal fun vaultWaits(): Long = SystemClock.elapsedRealtime().also { waitingSince = it }

    /** It has been answered. Whether the vault is still open; if not it is to be asked for again. */
    internal fun vaultBack(asked: Long): Boolean {
        if (asked == waitingSince) waitingSince = 0
        if (SystemClock.elapsedRealtime() - asked > CHOOSING_MS) vaultOpen = false
        return vaultOpen
    }

    /** The vault went away together with the question, as when somebody starts the app anew. Nothing if it has been opened again since. */
    internal fun vaultLost(asked: Long) { if (asked == waitingSince) { waitingSince = 0; vaultOpen = false } }

    /** The last screen has gone. At once if it is the phone that went dark. */
    internal fun left(context: Context) {
        leftAt = SystemClock.elapsedRealtime()
        if (!context.getSystemService(PowerManager::class.java).isInteractive) unlocked = false
    }

    internal fun cameBack() {
        leftAt?.let { if (SystemClock.elapsedRealtime() - it > AWAY_MS) unlocked = false }
        leftAt = null
    }

    /** For every screen of the app, each time it comes up: the switches may have changed since. */
    fun protect(activity: Activity) {
        val vault = activity is VaultActivity
        // Before Android 13 nothing else keeps the vault out of the picture in Recents.
        activity.window.setFlags(if (picturesBlocked(activity) || vault && Build.VERSION.SDK_INT < 33) FLAG_SECURE else 0, FLAG_SECURE)
        // With screenshots allowed the picture in Recents would show what the lock is there to hide.
        if (Build.VERSION.SDK_INT >= 33) activity.setRecentsScreenshotEnabled(!lockOn(activity) && !vault)
    }
}
