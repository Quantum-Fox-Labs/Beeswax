package dev.quantumfox.walkie.ui

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Dialog
import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Outline
import android.media.AudioManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PersistableBundle
import android.os.PowerManager
import android.provider.Settings
import android.text.InputType
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.util.TypedValue
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.Window
import android.view.WindowManager
import android.view.inputmethod.EditorInfo
import android.view.inputmethod.InputMethodManager
import android.widget.CompoundButton
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.ColorRes
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.biometric.BiometricManager
import androidx.biometric.BiometricManager.Authenticators
import androidx.biometric.BiometricPrompt
import androidx.core.content.ContextCompat
import androidx.appcompat.widget.SwitchCompat
import androidx.core.view.AccessibilityDelegateCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import dev.quantumfox.tor.Route
import dev.quantumfox.walkie.Choices
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.Walkie
import dev.quantumfox.walkie.core.ContactState
import dev.quantumfox.walkie.core.LinkStatus
import dev.quantumfox.walkie.core.Quality
import dev.quantumfox.walkie.core.Role
import dev.quantumfox.walkie.core.waitsFor
import dev.quantumfox.walkie.databinding.WkCoverBinding
import dev.quantumfox.walkie.databinding.WkRouteBinding
import kotlinx.coroutines.launch
import java.util.Locale

/** What is behind the pages: being counted as visible, and the questions asked from more than one of them. */
abstract class WalkieScreen : AppCompatActivity() {
    internal val walkie by lazy { Walkie.get(this) }

    /** The theme and text size this screen was made with. Another choice takes another screen. */
    private var madeAs: Any? = null
    private fun chosen() = Choices.dark(this) to Choices.textSize(this)

    override fun attachBaseContext(base: Context) {
        madeAs = Choices.dark(base) to Choices.textSize(base)
        delegate.localNightMode = if (Choices.dark(base)) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        super.attachBaseContext(Choices.sized(base))
    }

    /** Being made anew: what comes in now is for the next one. */
    protected var remaking = false
        private set

    /** Something would be lost if this were made anew at this moment. */
    protected open val busy get() = proving || working > 0 || waiting.isNotEmpty() || questions.any { it.isShowing }
    private val questions = ArrayList<Dialog>()
    internal fun asking(question: Dialog) { questions.removeAll { !it.isShowing }; questions += question }
    private var working = 0

    /** For what must be seen through on this screen: until it is done, no other takes its place. */
    internal fun work(what: suspend () -> Unit) {
        working++
        lifecycleScope.launch { try { what() } finally { working--; if (hasWindowFocus()) keepUp() } }
    }

    /**
     * After a choice in the settings, or because the phone has gone light or dark and this follows
     * it. With a question open or the phone's own settings pulled down it waits until those are gone.
     */
    protected fun keepUp() {
        if (remaking || busy || madeAs == chosen()) return
        remaking = true
        recreate()
    }

    /** The clock and the rest of what the phone shows at the top, and its buttons below. */
    internal fun darkIcons(dark: Boolean) = WindowCompat.getInsetsController(window, window.decorView).run {
        isAppearanceLightStatusBars = dark
        // Android 8.0 cannot have them dark by theme, so there the bar below is always black.
        isAppearanceLightNavigationBars = dark && Build.VERSION.SDK_INT >= 27
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) { super.onWindowFocusChanged(hasFocus); if (hasFocus) keepUp() }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (hasWindowFocus()) keepUp()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        setTheme(R.style.Wk_Theme)
        super.onCreate(savedInstanceState)
        window.keepFromAutofill()
        // Made here each time, so that an answer given while the screen was made anew still arrives.
        prompt = BiometricPrompt(this, ContextCompat.getMainExecutor(this), object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                proving = false
                Guard.open()
                uncover()
                withPin = null
                proved.also { proved = null }?.invoke()
            }
            override fun onAuthenticationError(code: Int, text: CharSequence) {
                proving = false
                proved = null
                val other = withPin.also { withPin = null }
                if (other != null && code in NOT_READ) {
                    // Once the box that has just failed is gone.
                    window.decorView.post { if (lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) other() }
                    return
                }
                // Called off by leaving the app, so it is asked again on coming back.
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) asked = false
                if (code !in GIVEN_UP) Toast.makeText(this@WalkieScreen, text, Toast.LENGTH_LONG).show()
            }
        })
    }

    override fun onStart() {
        super.onStart()
        // Said each time: what a video set stays with the window, also when the screen is made anew.
        darkIcons(resources.getBoolean(R.bool.wk_light))
        keepUp()
        if (showing++ == 0) Guard.cameBack()
        if (Guard.locked(this)) cover() else uncover()
        walkie.showing(!locked)
        volumeControlStream = AudioManager.STREAM_MUSIC
    }

    override fun onResume() {
        super.onResume()
        askWhenLocked()
        if (!locked && !remaking && walkie.ringer.lost()) toast(R.string.wk_sound_reset)
    }

    /** By itself once each time; after a no there is the button. */
    private fun askWhenLocked() {
        if (locked && !veiled && !asked && !proving && !remaking && !isFinishing) { asked = true; askToOpen() }
    }

    /** Something of the app's own, set by whoever shows it, lies over this screen for a moment. The question for the finger waits for it to go. */
    var veiled = false
        set(value) {
            field = value
            if (!value && lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED)) askWhenLocked()
        }

    override fun onStop() {
        if (--showing == 0) {
            Guard.left(this)
            // Already now, so that nothing of the app is seen for a moment on the way back.
            if (Guard.lockOn(this) && Guard.canAsk(this) && !isFinishing && !isChangingConfigurations) cover()
        }
        walkie.showing(showing > 0 && !Guard.locked(this))
        // On older phones the question for the PIN is a screen of its own, in front of this one.
        if (!proving) asked = false
        super.onStop()
    }

    override fun onDestroy() {
        cover?.dismiss()
        cover = null
        super.onDestroy()
    }

    // ---- the lock; see [Guard] ----

    private lateinit var prompt: BiometricPrompt
    private var cover: Dialog? = null
    private var asked = false
    private var proving = false
    private var proved: (() -> Unit)? = null

    /** The same question by the PIN, for when the finger is not read any more. */
    private var withPin: (() -> Unit)? = null
    private val waiting = ArrayList<() -> Unit>()

    /** What is on this screen cannot be seen or touched until it has been unlocked. */
    protected val locked get() = cover != null || Guard.locked(this)

    /** The cover has just been taken away. */
    protected open fun unlocked() = Unit

    /** Now, or once it has been unlocked: a question must not come up in front of the cover. */
    internal fun whenOpen(what: () -> Unit) { if (locked) waiting += what else what() }

    /**
     * Ask for the fingerprint, for something other than coming in; for the PIN where none is set up. The
     * phone's box lies over the whole screen, nothing here hears of a tap beside it, and Samsung's ignores
     * those. So it has to have its button to call it off, which it cannot have together with the PIN.
     */
    internal fun prove(title: Int = R.string.wk_lock_prove, then: () -> Unit) {
        val read = BiometricManager.from(this).canAuthenticate(finger) == BiometricManager.BIOMETRIC_SUCCESS
        ask(title, if (read) finger else PIN, then)
    }

    private fun askToOpen() = ask(R.string.wk_lock_ask, finger or PIN, null)

    /** The stricter kind cannot be combined with the PIN on Android 9 and 10. */
    private val finger get() = if (Build.VERSION.SDK_INT in 28..29) Authenticators.BIOMETRIC_WEAK else Authenticators.BIOMETRIC_STRONG

    private fun ask(title: Int, what: Int, then: (() -> Unit)?) {
        if (proving) return
        proving = true
        proved = then
        withPin = if (what == finger && then != null) ({ ask(title, PIN, then) }) else null
        // Before Android 11 the PIN cannot be asked for alone.
        val kinds = if (what == PIN && Build.VERSION.SDK_INT < 30) finger or PIN else what
        prompt.authenticate(
            BiometricPrompt.PromptInfo.Builder().setTitle(getString(title))
                .setAllowedAuthenticators(kinds)
                // Only without the PIN can the phone's box have a button to call it off.
                .apply { if ((kinds and PIN) == 0) setNegativeButtonText(getString(R.string.wk_cancel)) }
                .setConfirmationRequired(false).build(),
        )
    }

    /** A window of its own, as a question that was left open would lie over anything on the page. */
    private fun cover() {
        findViewById<View>(android.R.id.content).visibility = View.INVISIBLE
        if (cover != null) return
        val views = WkCoverBinding.inflate(layoutInflater)
        views.root.background = Honeycomb(this)
        views.wkCoverLogo.outlineProvider = AroundPicture
        views.wkCoverLogo.clipToOutline = true
        views.wkUnlock.setOnClickListener { askToOpen() }
        cover = object : Dialog(this, R.style.Wk_Cover) {
            @Deprecated("Still what Android calls for a dialog")
            override fun onBackPressed() { moveTaskToBack(true) }
        }.apply {
            // The Escape key of a keyboard would take it away. Back still comes to the above.
            setCancelable(false)
            setContentView(views.root)
            window?.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            window?.coverLike(this@WalkieScreen)
            show()
        }
    }

    private fun uncover() {
        val was = cover ?: return
        cover = null
        findViewById<View>(android.R.id.content).visibility = View.VISIBLE
        was.dismiss()
        walkie.showing(showing > 0)
        unlocked()
        waiting.toList().also { waiting.clear() }.forEach { it() }
    }

    internal fun toast(text: Int) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    internal val mayStayOpen get() = getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    /** Android asks the question itself, in its own words. */
    @SuppressLint("BatteryLife")
    internal fun askToStayOpen() {
        runCatching {
            startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName")))
        }
    }

    /** The same list by itself, from a channel's menu. */
    internal fun chooseRoute() {
        val gap = (20 * resources.displayMetrics.density).toInt()
        val list = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; setPadding(gap, gap / 2, gap, 0) }
        val dialog = AlertDialog.Builder(this).setTitle(R.string.wk_route_title)
            .setView(ScrollView(this).apply { addView(list) })
            .setNegativeButton(R.string.wk_cancel, null)
            .create()
        listRoutes(list) { dialog.dismiss() }
        dialog.showCovered(this)
    }

    /** The ways of reaching Tor, each with an "i" that says in plain words what it does. Takes effect at once. */
    internal fun listRoutes(list: LinearLayout, chosen: () -> Unit) {
        list.removeAllViews()
        val now = walkie.route.value
        for (route in Route.entries) {
            val row = WkRouteBinding.inflate(layoutInflater, list, true)
            row.wkRouteName.text = nameOf(route)
            row.wkRouteName.isChecked = route == now
            row.wkRouteName.setOnClickListener { chosen(); walkie.chooseRoute(route) }
            row.wkRouteAbout.setText(aboutOf(route))
            row.wkRouteInfo.contentDescription = getString(R.string.wk_route_info, nameOf(route))
            row.wkRouteInfo.setOnClickListener { row.wkRouteAbout.isVisible = !row.wkRouteAbout.isVisible }
        }
        list.addView(TextView(this).apply {
            setText(R.string.wk_route_alone)
            setTextColor(getColor(R.color.wk_text_quiet))
            val gap = (10 * resources.displayMetrics.density).toInt()
            setPadding(gap, gap / 2, gap, gap / 2)
        })
    }

    /**
     * Says what goes from which phone, then ends the channel, which is the contact: there is
     * never one without the other.
     */
    internal fun askToRemove(contactId: String) {
        val contact = contactOf(contactId) ?: return
        val waits = contact.waitsFor != null
        val (title, explain) = when {
            waits -> R.string.wk_group_remove_title to R.string.wk_connect_remove_about
            contact.met -> R.string.wk_remove_title to R.string.wk_remove_met
            contact.role == Role.HOST -> R.string.wk_remove_invite_title to R.string.wk_remove_invited
            else -> R.string.wk_remove_title to R.string.wk_remove_joining
        }
        AlertDialog.Builder(this).setTitle(getString(title, contact.name)).setMessage(explain)
            .setNegativeButton(R.string.wk_cancel, null)
            .setPositiveButton(if (waits) R.string.wk_group_burn_here_short else R.string.wk_remove_do) { _, _ ->
                // They may have joined while the question stood, and then more would go than it said.
                if (contactOf(contactId)?.met == contact.met) lifecycleScope.launch { walkie.engine.burn(contactId) }
                else askToRemove(contactId)
            }
            .create().showCovered(this)
            .getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(getColor(R.color.wk_bad))
    }

    private fun contactOf(id: String) = walkie.engine.contacts.value.firstOrNull { it.contact.id == id }?.contact

    /** Once, unasked for. After a no there is still the card on the first screen. */
    internal fun askToStayOpenOnce() {
        val prefs = getSharedPreferences("walkie", Context.MODE_PRIVATE)
        if (mayStayOpen || prefs.getBoolean(ASKED, false)) return
        prefs.edit().putBoolean(ASKED, true).apply()
        askToStayOpen()
    }

    private companion object {
        const val ASKED = "asked-to-stay-open"
        /** Or pattern, or password: whatever the phone itself is opened with. */
        const val PIN = Authenticators.DEVICE_CREDENTIAL
        /** Not worth a word: the person did it, or the app was left. */
        val GIVEN_UP = setOf(BiometricPrompt.ERROR_USER_CANCELED, BiometricPrompt.ERROR_NEGATIVE_BUTTON, BiometricPrompt.ERROR_CANCELED)
        /** The finger cannot be read, or not any more for now. */
        val NOT_READ = setOf(
            BiometricPrompt.ERROR_LOCKOUT, BiometricPrompt.ERROR_LOCKOUT_PERMANENT,
            BiometricPrompt.ERROR_HW_UNAVAILABLE, BiometricPrompt.ERROR_NO_BIOMETRICS,
        )
        var showing = 0
    }
}

/** Rounds the picture itself, which can be narrower than its place. */
private object AroundPicture : ViewOutlineProvider() {
    override fun getOutline(view: View, outline: Outline) {
        val picture = (view as ImageView).drawable ?: return
        val width = minOf(view.width, view.height * picture.intrinsicWidth / picture.intrinsicHeight)
        val left = (view.width - width) / 2
        outline.setRoundRect(left, 0, left + width, view.height, 18 * view.resources.displayMetrics.density)
    }
}

internal fun Context.nameOf(route: Route) = getString(
    when (route) {
        Route.AUTO -> R.string.wk_route_auto
        Route.DIRECT -> R.string.wk_route_direct
        Route.OBFS4 -> R.string.wk_route_obfs4
        Route.SNOWFLAKE -> R.string.wk_route_snowflake
        Route.MEEK -> R.string.wk_route_meek
    },
)

/** Its name, and what it is good for. */
internal fun wordsFor(quality: Quality) = when (quality) {
    Quality.SAVER -> R.string.wk_quality_saver to R.string.wk_quality_saver_about
    Quality.STANDARD -> R.string.wk_quality_standard to R.string.wk_quality_standard_about
    Quality.HIGH -> R.string.wk_quality_high to R.string.wk_quality_high_about
    Quality.HD -> R.string.wk_quality_hd to R.string.wk_quality_hd_about
}

private fun aboutOf(route: Route) = when (route) {
    Route.AUTO -> R.string.wk_route_auto_about
    Route.DIRECT -> R.string.wk_route_direct_about
    Route.OBFS4 -> R.string.wk_route_obfs4_about
    Route.SNOWFLAKE -> R.string.wk_route_snowflake_about
    Route.MEEK -> R.string.wk_route_meek_about
}

/** [typing] is told whether the keyboard is up. */
internal fun View.padForSystemBars(typing: (Boolean) -> Unit) {
    // Where Android makes the window smaller by itself, the keyboard is not among the insets given here.
    var was = false
    fun look() {
        val now = ViewCompat.getRootWindowInsets(this)?.isVisible(WindowInsetsCompat.Type.ime()) == true
        if (now != was) { was = now; typing(now) }
    }
    addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> v.post(::look) }
    val (l, t, r, b) = listOf(paddingLeft, paddingTop, paddingRight, paddingBottom)
    ViewCompat.setOnApplyWindowInsetsListener(this) { v, insets ->
        val bars = insets.getInsets(
            WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout() or WindowInsetsCompat.Type.ime(),
        )
        v.setPadding(l + bars.left, t + bars.top, r + bars.right, b + bars.bottom)
        v.post(::look)
        WindowInsetsCompat.CONSUMED
    }
}

/**
 * For every dialog, in place of show(). It has a window of its own, which Android does not keep
 * out of screenshots because the one below is: that is taken over here, as it is at this moment.
 * Nor is what is typed in it offered to an autofill service.
 */
internal fun AlertDialog.showCovered(over: Activity): AlertDialog {
    window?.coverLike(over)
    show()
    (over as? WalkieScreen)?.asking(this)
    return this
}

private fun Window.coverLike(over: Activity) {
    val secure = WindowManager.LayoutParams.FLAG_SECURE
    setFlags(over.window.attributes.flags and secure, secure)
    keepFromAutofill()
}

/** Nothing in this window is offered to an autofill service. Every window has to be told: it does not reach from one into another. */
internal fun Window.keepFromAutofill() { decorView.importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS }

internal fun Activity.askText(title: Int, hint: Int, start: String = "", most: Int = 40, done: (String) -> Unit) {
    val field = EditText(this).apply {
        setHint(hint)
        setText(start)
        setSelection(text.length)
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or
            InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_FLAG_NO_PERSONALIZED_LEARNING
        filters = arrayOf(android.text.InputFilter.LengthFilter(most))
    }
    val gap = (20 * resources.displayMetrics.density).toInt()
    val frame = FrameLayout(this).apply { setPadding(gap, gap / 2, gap, 0); addView(field) }
    val dialog = AlertDialog.Builder(this).setTitle(title).setView(frame)
        .setNegativeButton(R.string.wk_cancel, null)
        .setPositiveButton(R.string.wk_ok, null)
        .create()
    dialog.setOnShowListener {
        // Set here rather than above so that an empty answer leaves the question standing.
        dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
            val text = field.text.toString().trim()
            if (text.isNotEmpty()) { dialog.dismiss(); done(text) }
        }
    }
    field.requestFocus()
    dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_VISIBLE)
    dialog.showCovered(this)
}

internal fun Activity.copySecretly(text: String) {
    val clip = ClipData.newPlainText("", text)
    // Keeps it out of the preview that Android pops up.
    if (Build.VERSION.SDK_INT >= 33) clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
    getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
    Toast.makeText(this, R.string.wk_copied, Toast.LENGTH_LONG).show()
}

/** Brings [button] to the middle of its row, so that the ones beside it are seen too: on most phones not all have room. */
internal fun HorizontalScrollView.toMiddle(button: View) = smoothScrollTo((button.left + button.right - width) / 2, 0)

/** For what can be tapped only sometimes: it is seen to be pressed. */
internal fun View.lookPressed() = setBackgroundResource(TypedValue().also { context.theme.resolveAttribute(androidx.appcompat.R.attr.selectableItemBackground, it, true) }.resourceId)

/** What somebody is to join with, by any app that sends text. */
internal fun Activity.sendLink(link: String) =
    startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, link), null))

internal fun TextView.showMark(count: Int) {
    isVisible = count > 0
    text = if (count > 99) "99+" else count.toString()
    contentDescription = resources.getQuantityString(R.plurals.wk_mark, count, count)
}

internal fun Context.describe(s: ContactState, talking: String?, playing: String?): String = when {
    s.quiet -> getString(R.string.wk_status_quiet)
    talking == s.contact.id ->
        getString(if (s.status == LinkStatus.CONNECTED) R.string.wk_status_talking else R.string.wk_status_talking_cut)
    playing == s.contact.id -> getString(R.string.wk_status_hearing)
    else -> when (s.status) {
        LinkStatus.OFF -> getString(R.string.wk_status_off)
        LinkStatus.WAITING_FOR_NETWORK -> getString(R.string.wk_status_no_network)
        LinkStatus.INVITE_OPEN -> getString(R.string.wk_status_invite)
        LinkStatus.CONNECTING -> getString(R.string.wk_status_connecting)
        LinkStatus.RETRYING -> getString(R.string.wk_status_retrying)
        LinkStatus.REFUSED ->
            getString(if (s.contact.met) R.string.wk_status_refused else R.string.wk_status_refused_new)
        LinkStatus.CONNECTED -> s.delayMs
            ?.let { getString(R.string.wk_status_connected_delay, String.format(Locale.getDefault(), "%.1f", it / 1000.0)) }
            ?: getString(R.string.wk_status_connected)
    }
}

internal fun ringOf(s: ContactState, talking: String?, playing: String?): RingMode = when {
    talking == s.contact.id -> RingMode.TALKING
    playing == s.contact.id -> RingMode.HEARING
    s.status == LinkStatus.CONNECTED -> RingMode.READY
    s.status == LinkStatus.CONNECTING || s.status == LinkStatus.RETRYING -> RingMode.SEARCHING
    else -> RingMode.OFF
}

/**
 * Makes [list] show [ids] in that order. Rows that stay are not taken out and put back: a
 * finger holding one of them would be cut off.
 */
internal fun <T> settleRows(list: ViewGroup, rows: HashMap<String, T>, ids: List<String>, rootOf: (T) -> View, make: (String) -> T) {
    (rows.keys - ids.toSet()).forEach { id -> list.removeView(rootOf(rows.remove(id)!!)) }
    ids.forEachIndexed { at, id ->
        val view = rootOf(rows.getOrPut(id) { make(id) })
        if (list.getChildAt(at) !== view) {
            list.removeView(view)
            list.addView(view, at)
        }
    }
}

/** Rings that nobody came to, in words. */
internal fun Context.rangOf(times: Int): String? =
    times.takeIf { it > 0 }?.let { resources.getQuantityString(R.plurals.wk_missed, it, it) }

internal fun Context.lengthOf(ms: Long): String {
    val seconds = ((ms + 500) / 1000).toInt()
    return if (seconds < 60) getString(R.string.wk_note_seconds, seconds)
    else getString(R.string.wk_note_minutes, seconds / 60, seconds % 60)
}

/** As a clock has it: 1:24. */
internal fun clockOf(ms: Long): String = ((ms + 500) / 1000).let { String.format(Locale.getDefault(), "%d:%02d", it / 60, it % 60) }

/** The clock today, the date before that. */
internal fun Context.whenWas(at: Long): String =
    if (DateUtils.isToday(at)) DateFormat.getTimeFormat(this).format(at)
    else DateFormat.format(DateFormat.getBestDateTimePattern(Locale.getDefault(), "MMMd"), at).toString()

/** Green, with a light around it, while what it names is on. */
internal fun TextView.glow(on: Boolean, @ColorRes otherwise: Int) {
    val green = context.getColor(R.color.wk_good)
    setTextColor(if (on) green else context.getColor(otherwise))
    // On white it would be a grey patch around the word.
    val dark = resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    setShadowLayer(if (on && dark) 9 * resources.displayMetrics.density else 0f, 0f, 0f, green)
}

/** The whole box is what is tapped, so it is the box that says it is a switch, or something to tick. */
internal fun View.saySwitch(switch: CompoundButton, on: Boolean) {
    switch.isChecked = on
    ViewCompat.setAccessibilityDelegate(this, object : AccessibilityDelegateCompat() {
        override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
            super.onInitializeAccessibilityNodeInfo(host, info)
            info.className = if (switch is SwitchCompat) "android.widget.Switch" else "android.widget.CheckBox"
            info.isCheckable = true
            info.isChecked = on
        }
    })
}

internal fun ImageView.showSpeaker(muted: Boolean) {
    setImageResource(if (muted) R.drawable.wk_ic_speaker_off else R.drawable.wk_ic_speaker)
    imageTintList = ColorStateList.valueOf(context.getColor(if (muted) R.color.wk_wait else R.color.wk_text))
}

/** A button that opens a field to look for a name in, and closes it again. */
internal class Search(private val button: View, private val field: EditText, private val changed: () -> Unit) {
    val open get() = field.isVisible
    init {
        button.setOnClickListener { show(!open) }
        field.doAfterTextChanged { changed() }
    }
    fun finds(name: String) = !open || name.contains(field.text.trim(), ignoreCase = true)
    fun show(open: Boolean) {
        field.isVisible = open
        val keyboard = field.context.getSystemService(InputMethodManager::class.java)
        if (open) { field.requestFocus(); keyboard.showSoftInput(field, 0) } else { keyboard.hideSoftInputFromWindow(field.windowToken, 0); field.text.clear() }
        changed()
    }
}

internal fun initialOf(name: String): String =
    name.trim().let { if (it.isEmpty()) "" else it.substring(0, it.offsetByCodePoints(0, 1)).uppercase() }
