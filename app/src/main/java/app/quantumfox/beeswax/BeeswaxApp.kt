package app.quantumfox.beeswax

import android.app.Activity
import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.os.Bundle
import dev.quantumfox.walkie.ui.Guard
import dev.quantumfox.walkie.ui.WalkieActivity

/**
 * Blocks screenshots, and blanks the picture in Recents, on every screen: they show names,
 * invites and check numbers. It can be switched off in the settings; see [Guard].
 *
 * And has the first screen begin with [Opening], once for as long as the app runs: not again on
 * coming back to it, even if the connection has kept it running for days in between. After a
 * restart of the phone it does come, although the connection may have begun by itself.
 */
class BeeswaxApp : Application(), Application.ActivityLifecycleCallbacks {

    override fun onCreate() {
        super.onCreate()
        registerActivityLifecycleCallbacks(this)
    }

    private var opened = false
    private var toOpen: Activity? = null
    private var opening: Opening? = null

    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
        Guard.protect(activity)
        // With something saved it is only Android that had closed it, and whoever comes back finds what they left.
        if (!opened && activity is WalkieActivity && savedInstanceState == null && Opening.wanted(activity.intent)) toOpen = activity
        opened = true
    }

    /** Again, as it may have been switched on a page in front of this one. */
    override fun onActivityStarted(activity: Activity) = Guard.protect(activity)

    /** Not sooner, or the cover of a locked app would lie over it. */
    override fun onActivityResumed(activity: Activity) {
        if (activity === toOpen && activity is WalkieActivity && !ringing()) opening = Opening(activity) { opening = null }.apply { show() }
        toOpen = null
    }

    /** Whoever opens it now does so to answer. */
    private fun ringing() = getSystemService(NotificationManager::class.java).activeNotifications.any { it.notification.category == Notification.CATEGORY_CALL }

    /** Something else has come, or the app was left. */
    override fun onActivityPaused(activity: Activity) { opening?.dismiss() }
    override fun onActivityStopped(activity: Activity) = Unit
    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) = Unit
    override fun onActivityDestroyed(activity: Activity) = Unit
}
