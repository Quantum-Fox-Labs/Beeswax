package dev.quantumfox.walkie.ui

import android.content.Intent
import android.content.res.ColorStateList
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.View
import androidx.core.app.NotificationManagerCompat
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isVisible
import dev.quantumfox.tor.Route
import dev.quantumfox.tor.TorState
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.core.ContactState
import dev.quantumfox.walkie.core.GroupPart
import dev.quantumfox.walkie.core.GroupTalk
import dev.quantumfox.walkie.core.LinkStatus
import dev.quantumfox.walkie.core.Picture
import dev.quantumfox.walkie.core.Standing
import dev.quantumfox.walkie.databinding.WkActiveBinding
import dev.quantumfox.walkie.databinding.WkHomeBinding

/** The Beeswax tab: the switch, the mute, the connection, and everybody who can be talked to now, groups after contacts. */
internal class HomePage(private val screen: WalkieActivity, private val views: WkHomeBinding) {

    private val walkie get() = screen.walkie
    private val rows = HashMap<String, WkActiveBinding>()
    private val titleSize = views.wkOnTitle.textSize

    init {
        views.root.background = Honeycomb(screen)
        views.wkSwitch.setOnClickListener { if (views.wkSwitch.isChecked) screen.turnOn() else walkie.turnOff() }
        views.wkOnBar.setOnClickListener { views.wkSwitch.performClick() }
        views.wkOnBar.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
        views.wkSwitch.contentDescription = screen.getString(R.string.wk_title)
        views.wkMenu.setOnClickListener { screen.startActivity(Intent(screen, SettingsActivity::class.java)) }
        views.wkOnBar.addOnLayoutChangeListener { _, left, _, right, _, oldLeft, _, oldRight, _ -> if (right - left != oldRight - oldLeft) views.wkOnBar.post(::fitTitle) }
        views.wkQuiet.setOnClickListener {
            walkie.setQuiet(!walkie.quiet.value)
            if (walkie.quiet.value) screen.toast(R.string.wk_quiet_explain)
        }
        views.wkLogo.clipToOutline = true
        views.wkEnded.setOnClickListener { walkie.noticeRead() }
        views.wkBattery.setOnClickListener { screen.askToStayOpen() }
        views.wkNotify.setOnClickListener { screen.allowNotifications() }
        views.wkRoute.setOnClickListener { showRoutes(!views.wkRoutes.isVisible) }
        showRoutes(false)
    }

    /** The name stays on one line. With little room the bars before it go, as the light around it says the same, and then it gets smaller. */
    private fun fitTitle() {
        val bar = views.wkOnBar
        if (bar.width == 0) return
        val dp = screen.resources.displayMetrics.density
        val room = bar.width - bar.paddingStart - bar.paddingEnd - views.wkSwitch.width - 8 * dp
        val full = TextPaint(views.wkOnTitle.paint).apply { textSize = titleSize }.measureText(views.wkOnTitle.text.toString())
        views.wkSignal.isVisible = full <= room - 42 * dp
        views.wkOnTitle.setTextSize(TypedValue.COMPLEX_UNIT_PX, if (full < room) titleSize else titleSize * room / full * .98f)
    }

    fun showTor(on: Boolean, tor: TorState) {
        val ready = on && tor is TorState.Online
        views.wkSwitch.isChecked = on
        views.wkOnBar.lit = on
        views.wkSignal.imageTintList = ColorStateList.valueOf(
            screen.getColor(if (ready) R.color.wk_good else if (on) R.color.wk_wait else R.color.wk_text_quiet),
        )
        views.wkOnTitle.text = screen.getString(if (on) R.string.wk_app_on else R.string.wk_app_off, screen.getString(R.string.wk_title))
        fitTitle()
        views.wkTorStatus.text = with(screen) {
            when {
                !on -> getString(R.string.wk_off_about)
                tor is TorState.Online ->
                    if (tor.route == Route.DIRECT) getString(R.string.wk_online) else getString(R.string.wk_online_by, nameOf(tor.route))
                tor is TorState.NoNetwork -> getString(R.string.wk_no_network)
                tor is TorState.Failed -> getString(R.string.wk_tor_failed)
                tor is TorState.Starting ->
                    getString(if (tor.slow) R.string.wk_starting_slow else R.string.wk_starting, tor.percent, nameOf(tor.route))
                else -> getString(R.string.wk_starting, 0, nameOf(walkie.route.value))
            }
        }
        views.wkRouteNow.glow(ready, R.color.wk_text_quiet)
        views.wkIntro.isVisible = !on
        showBattery()
        showNotify()
    }

    fun showBattery() { views.wkBattery.isVisible = walkie.on.value && !screen.mayStayOpen }

    /** A ring is a notification: with those off this phone stays silent, and nothing else says so. */
    fun showNotify() { views.wkNotify.isVisible = walkie.on.value && !NotificationManagerCompat.from(screen).areNotificationsEnabled() }

    /** Nobody here does not mean nobody known. */
    fun showStuck(stuck: Boolean) { views.wkActiveNone.setText(if (stuck) R.string.wk_stuck else R.string.wk_active_none) }

    fun showRoute(route: Route) { views.wkRouteNow.text = screen.nameOf(route) }

    fun showEnded(name: String?) {
        views.wkEnded.isVisible = name != null
        views.wkEnded.text = screen.getString(R.string.wk_ended_by_other, name.orEmpty())
    }

    fun showQuiet(quiet: Boolean) {
        views.wkQuietSwitch.isChecked = quiet
        views.wkQuietIcon.showSpeaker(quiet)
        views.wkQuietNow.setText(if (quiet) R.string.wk_quiet_is_on else R.string.wk_quiet_is_off)
        views.wkQuietNow.glow(quiet, R.color.wk_text_quiet)
        // The box is what is tapped, so it is the box that says it is a switch.
        ViewCompat.setAccessibilityDelegate(views.wkQuiet, object : androidx.core.view.AccessibilityDelegateCompat() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: AccessibilityNodeInfoCompat) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.Switch"
                info.isCheckable = true
                info.isChecked = quiet
            }
        })
    }

    private fun showRoutes(open: Boolean) {
        if (open) screen.listRoutes(views.wkRoutes) { showRoutes(false) }
        views.wkRoutes.isVisible = open
        views.wkRouteArrow.rotation = if (open) 180f else 0f
        ViewCompat.replaceAccessibilityAction(
            views.wkRoute, AccessibilityActionCompat.ACTION_CLICK,
            screen.getString(if (open) R.string.wk_section_close else R.string.wk_section_open), null,
        )
    }

    /** In a group somebody else has to be there as well, or it is not active. */
    private val ContactState.there get() = group?.active ?: (status == LinkStatus.CONNECTED)

    fun show(all: List<ContactState>, talking: String?, playing: String?, pictures: Map<String, Picture>, talk: Map<String, GroupTalk>) {
        val online = all.count { it.there }
        // Whoever is being talked to stays while the button is held: a dropped line does not
        // end the message, and the button must not go from under the finger.
        val active = all.filter { it.there || it.contact.id == talking }
        views.wkOnline.text = screen.getString(R.string.wk_online_count, online)
        val light = screen.getColor(if (online > 0) R.color.wk_good else R.color.wk_text_quiet)
        views.wkOnline.setTextColor(light)
        views.wkActiveDot.imageTintList = ColorStateList.valueOf(light)
        views.wkActiveNone.isVisible = active.isEmpty()
        settleRows(views.wkActiveList, rows, active.map { it.contact.id }, { it.root }) { id ->
            WkActiveBinding.inflate(screen.layoutInflater, views.wkActiveList, false).also { row ->
                row.root.setOnClickListener { screen.openWindow(id) }
                ViewCompat.replaceAccessibilityAction(
                    row.root, AccessibilityActionCompat.ACTION_CLICK, screen.getString(R.string.wk_opens_window), null,
                )
                screen.holdToTalk(row.wkTalk, id, tapped = { screen.openWindow(id) })
            }
        }
        // Beside the name are about 208 of these, and the button, which grows with the writing. Without its word it is
        // still told by its sign, and a name is not told by one letter.
        val spare = screen.resources.configuration.run { (screenWidthDp - 208) / fontScale - 83 }
        for (s in active) {
            val contact = s.contact
            val part = s.group
            val row = rows.getValue(contact.id)
            val connected = s.there
            val name = if (part == null) contact.name else screen.nameOf(s)
            val aloud = if (part == null) name else isolated(name)
            row.wkName.text = name
            row.wkRing.mode = ringOf(s, talking, playing)
            row.wkRing.initial = initialOf(name)
            // The same sign as in Messages, and only groups have one here.
            row.wkRing.badge = ContactRing.Badge.GROUP.takeIf { part != null }
            row.wkRing.there = connected.takeIf { part != null }
            // And as whom one is about to speak there, as wherever else that can be done.
            val asWho = part?.record?.takeIf { it.incognito }?.let { screen.getString(R.string.wk_incognito_you, isolated(it.me?.name.orEmpty())) }
            val kind = part?.let { listOfNotNull(screen.getString(R.string.wk_group), asWho).joinToString(". ") }
            if (ViewCompat.getStateDescription(row.root)?.toString() != kind) ViewCompat.setStateDescription(row.root, kind)
            row.wkRing.picture = Faces.of(pictures[contact.id])
            val steady = connected && !s.quiet && talking != contact.id && playing != contact.id
            // Short while all is well. The dot says that they are there.
            row.wkStatus.text = if (part != null) howIs(row, s, part, talking, playing, talk[contact.id]).let {
                if (asWho == null) it else TextUtils.concat(row.wkStatus.incognito(long = false), " ", it)
            } else listOfNotNull(
                if (steady) screen.getString(if (contact.muted) R.string.wk_muted else R.string.wk_ready) else screen.describe(s, talking, playing),
                screen.rangOf(contact.missedRings),
            ).joinToString(" · ")
            row.wkDot.imageTintList = ColorStateList.valueOf(screen.getColor(if (connected && !s.quiet) R.color.wk_good else R.color.wk_wait))
            row.wkSpeaker.showSpeaker(contact.muted)
            row.wkSpeaker.contentDescription = screen.getString(if (contact.muted) R.string.wk_unmute_who else R.string.wk_mute_who, aloud)
            row.wkSpeaker.setOnClickListener { walkie.setMuted(contact.id, !contact.muted) }
            row.wkTalkWord.isVisible = spare >= 45
            row.wkTalk.isActivated = talking == contact.id
            row.wkTalk.contentDescription = listOfNotNull(screen.getString(R.string.wk_hold_cd, aloud), asWho).joinToString(". ")
        }
    }

    /** Under the name of a group: that one talks there oneself, or who else does, or how many are there. */
    private fun howIs(row: WkActiveBinding, s: ContactState, part: GroupPart, talking: String?, playing: String?, talk: GroupTalk?): CharSequence {
        val speaking = talk?.talkers.orEmpty().filter { it.speaking }
        return when {
            // Somebody else began first, and nothing of it has reached anybody yet.
            talking == s.contact.id && talk != null && talk.ahead > 0 ->
                if (talk.ahead == 1) screen.getString(R.string.wk_group_next) else screen.getString(R.string.wk_group_after, talk.ahead)
            talking == s.contact.id && talk?.held == true -> screen.getString(R.string.wk_group_held)
            talking == s.contact.id -> screen.describe(s, talking, playing)
            // Beside the button there is no room for a name as well.
            speaking.size > 1 -> screen.getString(R.string.wk_group_so_many_talking, speaking.size)
            speaking.isNotEmpty() -> {
                // On two lines or three. The name keeps some letters however narrow it is, and before the card has a width.
                val paint = row.wkStatus.paint
                val least = paint.measureText(screen.getString(R.string.wk_group_is_talking, "")) + 60 * screen.resources.displayMetrics.density
                screen.talkingOf(speaking, paint, maxOf(row.wkStatus.width * 3 / 2, least.toInt()))
            }
            playing == s.contact.id -> screen.describe(s, talking, playing)
            // That the host is there, the dot says already, and the button leaves little room.
            part.standing == Standing.HERE -> part.record.present.size.let { screen.afterMuted(part, screen.resources.getQuantityString(R.plurals.wk_group_so_many, it, it)) }
            else -> screen.standingOrMuted(part, s.status, away = false)
        }
    }
}
