package dev.quantumfox.walkie.ui

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Outline
import android.net.Uri
import android.text.InputFilter
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.inputmethod.InputMethodManager
import android.widget.EditText
import android.widget.FrameLayout
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.widget.doAfterTextChanged
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.core.Card
import dev.quantumfox.walkie.core.CardBook
import dev.quantumfox.walkie.core.ContactState
import dev.quantumfox.walkie.core.LinkStatus
import dev.quantumfox.walkie.core.Picture
import dev.quantumfox.walkie.core.Standing
import dev.quantumfox.walkie.core.dialable
import dev.quantumfox.walkie.core.waitsFor
import dev.quantumfox.walkie.databinding.WkCardPageBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.launch

/**
 * The card of a contact or a group, small and over the list their picture was tapped in: the picture, how they are, and what
 * this phone's owner has written about them, which saves itself. [WalkieActivity] opens and closes it.
 *
 * To look at it is neither to answer their ring nor to listen to them, so [dev.quantumfox.walkie.Walkie] is not told that it is open.
 */
internal class CardPage(private val screen: WalkieActivity, val id: String, parent: ViewGroup) {

    private val walkie get() = screen.walkie
    private val views = WkCardPageBinding.inflate(screen.layoutInflater, parent, true)
    /** What is on the disk or on its way there. Null until that is known, and until then nothing can be written. */
    private var card: Card? = null
    private var key = ""
    private var saving: Job? = null
    private val working: Job

    init {
        views.root.background = Honeycomb(screen)
        views.wkCardInfo.setOnClickListener {
            val open = !views.wkCardHelp.isVisible
            views.wkCardHelp.isVisible = open
            if (!open) return@setOnClickListener
            views.wkCardHelp.setText(if (!views.wkCardNotesPart.isVisible) R.string.wk_card_about_waiting else if (views.wkFace.isClickable) R.string.wk_card_about_own_group else if (walkie.isGroup(id)) R.string.wk_card_about_group else R.string.wk_card_about)
            views.wkCardScroll.smoothScrollTo(0, 0)
        }
        views.wkCardMore.setOnClickListener { if (walkie.isGroup(id)) screen.asks.showMenu(it, id) else screen.personMenu(it, id) }
        views.wkCardClose.setOnClickListener { screen.closeCard() }
        views.wkWrite.setOnClickListener { screen.openChat(id) }
        views.wkTalk.setOnClickListener { screen.openWindow(id) }
        views.wkCardPeople.setOnClickListener { screen.openGroup(id) }
        views.wkCardCall.setOnClickListener { call(it) }
        views.wkCardPicture.setOnClickListener { screen.asks.showPicture(it, id) }
        // The keyboard takes from below, where the line may be that is being written.
        views.wkCardScroll.addOnLayoutChangeListener { scroll, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top < oldBottom - oldTop) scroll.post { (scroll.findFocus() as? EditText)?.run { bringPointIntoView(selectionEnd) } }
        }
        // So that it is all there from the first moment.
        lookOf(walkie.people.value, walkie.hostsAway.value, walkie.pictures.value)?.let(::draw)
        parent.alpha = 0f
        parent.animate().alpha(1f).setDuration(COMES_MS)
        views.root.run { scaleX = .96f; scaleY = .96f; animate().scaleX(1f).scaleY(1f).setDuration(COMES_MS) }

        working = screen.lifecycleScope.launch {
            walkie.load(id)
            launch { open() }
            screen.repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(walkie.people, walkie.hostsAway, walkie.pictures, ::lookOf)
                    // There is news at every ping, and hardly ever any that is seen here.
                    .distinctUntilChanged()
                    .collect { if (it == null) screen.closeCard(id) else draw(it) }
            }
        }
    }

    fun close() {
        keep()
        saving?.cancel()
        working.cancel()
        screen.getSystemService(InputMethodManager::class.java).hideSoftInputFromWindow(views.root.windowToken, 0)
        (views.root.parent as? ViewGroup)?.removeView(views.root)
    }

    /** Away from the list under it. */
    fun takeFocus() { views.wkCardAll.requestFocus() }

    // ---- who it is ----

    /** Whatever is seen of them here. [second]: what the button beside Messages says. [people] is null where that is not known, or not any more. [notes]: whether anything can be written about them. [mine]: a group of one's own, whose picture is for this phone's owner to choose. */
    private data class Look(val group: Boolean, val name: String, val how: String, val there: Boolean, val writes: Boolean, val second: Int?, val people: Int?, val face: Picture?, val notes: Boolean, val mine: Boolean = false)

    /** Null if they are gone. Of a group that was wiped nothing is left to be seen here. */
    private fun lookOf(all: List<ContactState>, away: Set<String>, faces: Map<String, Picture>): Look? {
        val s = all.firstOrNull { it.contact.id == id } ?: return null
        val there = s.status == LinkStatus.CONNECTED
        val part = s.group ?: return Look(
            group = false, s.contact.name, screen.howIs(s), there, writes = s.contact.met,
            second = if (s.contact.invited) R.string.wk_invite_short else R.string.wk_hold.takeIf { s.contact.waitsFor == null }, people = null, faces[id], notes = true,
        )
        if (part.standing == Standing.WIPED) return null
        return Look(
            group = true, screen.nameOf(s), screen.standingOrMuted(part, s.status, id in away), there, writes = true,
            second = R.string.wk_hold.takeIf { part.goesOn }, people = part.record.present.size.takeIf { part.goesOn && !part.record.waiting }, faces[id],
            // One that waits can go by itself, and come again as another: nothing written about it would be left.
            notes = !part.record.waiting, mine = screen.asks.mayPicture(part),
        )
    }

    private fun draw(now: Look) {
        val name = if (now.group) isolated(now.name) else now.name
        if (views.wkName.text.toString() != now.name) {
            views.wkName.text = now.name
            ViewCompat.setAccessibilityPaneTitle(views.root, screen.getString(R.string.wk_card_open, name))
        }
        views.wkFace.initial = initialOf(now.name)
        views.wkFace.picture = Faces.of(now.face)
        views.wkFace.badge = if (now.group) ContactRing.Badge.GROUP else ContactRing.Badge.PERSON
        views.wkFace.there = now.there
        screen.asks.offerPicture(views.wkFace, id, may = now.mine)
        views.wkCardPicture.isVisible = now.mine && now.face == null
        val side = ((if (now.face == null) 96 else 128) * screen.resources.displayMetrics.density).toInt()
        if (views.wkFace.layoutParams.width != side) views.wkFace.layoutParams = views.wkFace.layoutParams.apply { width = side; height = side }
        views.wkDot.imageTintList = ColorStateList.valueOf(screen.getColor(if (now.there) R.color.wk_good else R.color.wk_text_quiet))
        views.wkStatus.text = now.how

        views.wkCardButtons.isVisible = now.writes || now.second != null
        views.wkWrite.isVisible = now.writes
        views.wkWrite.contentDescription = screen.getString(R.string.wk_write_cd, name)
        views.wkTalk.isVisible = now.second != null
        now.second?.let(views.wkTalk::setText)
        views.wkTalk.contentDescription = if (now.second == R.string.wk_hold) screen.getString(R.string.wk_talk_cd, name) else null
        views.wkTalk.setBackgroundResource(if (now.there) R.drawable.wk_box_gold else R.drawable.wk_box)

        views.wkCardPeople.isVisible = now.people != null
        now.people?.let { views.wkCardCount.text = screen.getString(R.string.wk_group_people, it) }
        views.wkCardPhonePart.isVisible = !now.group
        if (views.wkCardNotesPart.isVisible != now.notes) {
            views.wkCardNotesPart.isVisible = now.notes
            // It says something else now.
            views.wkCardHelp.isVisible = false
        }
    }

    // ---- what is written about them ----

    private suspend fun open() {
        key = (if (walkie.isGroup(id)) CardBook.GROUP else CardBook.CONTACT) + id
        val read = walkie.cardOf(key)
        card = read
        // Empty fields that could be written in would replace what is there.
        views.wkCardShut.isVisible = read == null
        for ((field, text, most) in listOf(Triple(views.wkCardPhone, read?.phone, Card.PHONE_MOST), Triple(views.wkCardNotes, read?.notes, Card.NOTES_MOST))) {
            if (text == null) { field.alpha = .5f; continue }
            field.setText(text)
            // Only now: what is there already is not to be cut.
            field.filters = arrayOf(InputFilter.LengthFilter(most))
            field.isEnabled = true
            field.doAfterTextChanged { showCall(); keepSoon() }
        }
        showCall()
    }

    private fun keepSoon() {
        saving?.cancel()
        saving = screen.lifecycleScope.launch { delay(KEEP_AFTER_MS); keep() }
    }

    /** Only if something has changed. */
    fun keep() {
        val was = card ?: return
        val notes = views.wkCardNotes.text.toString().trimEnd()
        if (notes == was.notes && phone == was.phone) return
        card = was.with(notes, phone).also { walkie.keepCard(key, it) }
    }

    // ---- the number ----

    private val phone get() = views.wkCardPhone.text.toString().trim()

    private fun showCall() {
        val can = dialable(phone) != null
        views.wkCardCall.isEnabled = can
        views.wkCardCall.imageTintList = ColorStateList.valueOf(screen.getColor(if (can) R.color.wk_gold else R.color.wk_edge_off))
    }

    /** Not at the first tap: the number goes to another app. That one does not ring anybody before its own button is pressed. */
    private fun call(at: View) {
        val phone = phone
        val number = dialable(phone) ?: return
        screen.menu(at, listOf(
            R.string.wk_card_phone_open to {
                runCatching { screen.startActivity(Intent(Intent.ACTION_DIAL, Uri.fromParts("tel", number, null)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                    .onFailure { screen.toast(R.string.wk_card_phone_none) }
                Unit
            },
            R.string.wk_copy to { screen.copySecretly(phone) },
        ))
    }

    private companion object {
        const val COMES_MS = 120L
        const val KEEP_AFTER_MS = 1_500L
    }
}

/** What the card lies on: round at its corners, and on a wide screen no wider than is good to read. */
internal class CardFrame(context: Context, attrs: AttributeSet?) : FrameLayout(context, attrs) {
    private val dp = resources.displayMetrics.density

    init {
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) = outline.setRoundRect(0, 0, view.width, view.height, 26 * dp)
        }
        clipToOutline = true
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) =
        super.onMeasure(MeasureSpec.makeMeasureSpec(minOf(MeasureSpec.getSize(widthMeasureSpec), (420 * dp).toInt()), MeasureSpec.EXACTLY), heightMeasureSpec)

    /** Or it would close what is under the finger. It is no button either, which a screen reader would take it for if it were clickable. */
    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(event: MotionEvent) = true
}
