package dev.quantumfox.walkie.ui

import android.content.ClipData
import android.content.ClipDescription
import android.content.ClipboardManager
import android.content.Context
import android.content.res.ColorStateList
import android.os.Build
import android.os.PersistableBundle
import android.os.SystemClock
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.text.TextPaint
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.OrientationEventListener
import android.view.TextureView
import android.view.View
import android.view.ViewOutlineProvider
import android.text.format.DateFormat
import android.text.format.DateUtils
import android.view.ViewGroup
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import dev.quantumfox.walkie.Choices
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.Walkie
import dev.quantumfox.walkie.audio.NotePlayer
import dev.quantumfox.walkie.core.HeardInGroup
import dev.quantumfox.walkie.video.VideoCamera
import dev.quantumfox.walkie.core.Begun
import dev.quantumfox.walkie.core.Burning
import dev.quantumfox.walkie.core.Contact
import dev.quantumfox.walkie.core.ContactState
import dev.quantumfox.walkie.core.GroupPart
import dev.quantumfox.walkie.core.GroupRecord
import dev.quantumfox.walkie.core.Kind
import dev.quantumfox.walkie.core.LinkStatus
import dev.quantumfox.walkie.core.Note
import dev.quantumfox.walkie.core.PhotoPile
import dev.quantumfox.walkie.core.Quality
import dev.quantumfox.walkie.core.Role
import dev.quantumfox.walkie.core.Standing
import dev.quantumfox.walkie.core.burning
import dev.quantumfox.walkie.core.canGo
import dev.quantumfox.walkie.core.heldTurn
import dev.quantumfox.walkie.core.keepable
import dev.quantumfox.walkie.core.nobodyElse
import dev.quantumfox.walkie.core.waitsFor
import dev.quantumfox.walkie.databinding.WkChannelBinding
import dev.quantumfox.walkie.databinding.WkNoteBinding
import dev.quantumfox.walkie.databinding.WkShelfBinding
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import java.util.Locale
import kotlin.math.ceil

/**
 * One person: their invite until it is used, or that it waits for them if they are from a group, and after that a button to hold. Or a group,
 * without what belongs to the line between two phones: the invite, the numbers to compare and the ring. A page over
 * the tab it belongs to; [WalkieActivity] opens and closes it, and says when it can be seen.
 */
internal class ChannelPage(private val screen: WalkieActivity, val id: String, parent: ViewGroup, val pile: PhotoPile) {

    private val walkie get() = screen.walkie
    private val views = WkChannelBinding.inflate(screen.layoutInflater, parent, true)
    private var shown: ContactState? = null
    private val begun = Begun()
    private var drawnInvite: String? = null
    private var codeAsked = false
    private val box = TopBox(views, parent) { group != null }
    private val live = Live(screen, parent, box, ::filmOf)
    private val photo = PhotoBox(screen, views, parent, box, away = { pile.away(it); walkie.seen(it); showPhoto() }, bad = { pile.away(it); showPhoto() })
    private val picks = Picking(views.wkPicked, views.wkTop, { walkie.stopKept() }) { shelves.forEach { it.redraw() } }
    private val shelves: List<Shelf> = listOf(Shelf(views.wkVoices, Kind.VOICE), Shelf(views.wkVideos, Kind.VIDEO), Shelf(views.wkPhotos, Kind.PHOTO))
    /** Before that no photo is there, and the first look would take them all for new ones. */
    private var loaded = false
    private val working: Job
    /** What the button is for. Voice again whenever the window is opened: a camera should not come on by itself. */
    private enum class Use { VOICE, PHOTO, VIDEO }
    private var use = Use.VOICE
    private val filming get() = use != Use.VOICE
    private val photos get() = use == Use.PHOTO
    private val uses = mapOf(Use.VOICE to views.wkUseVoice, Use.PHOTO to views.wkUsePhoto, Use.VIDEO to views.wkUseVideo)

    private fun getString(id: Int, vararg with: Any) = screen.getString(id, *with)
    private fun getColor(id: Int) = screen.getColor(id)

    init {
        views.root.background = Honeycomb(screen)
        views.wkBack.setOnClickListener { screen.closeWindow() }
        views.wkMore.setOnClickListener { showMenu() }
        picks.offer(R.drawable.wk_ic_vault, R.string.wk_pick_vault, R.string.wk_vault_save, { picked().any { it.keepable } }) { screen.keep(picks) }
        screen.asks.offerToBurn(picks, { group }, ::picked) { burnPicked() }
        views.wkSend.setOnClickListener { sendInvite() }
        views.wkCopy.setOnClickListener { copyInvite() }
        views.wkCancelInvite.setOnClickListener { screen.askToRemove(id) }
        views.wkRingThem.setOnClickListener { ringOrStop() }
        views.wkCodeSame.setOnClickListener {
            codeAsked = false
            screen.lifecycleScope.launch { walkie.engine.setCodeChecked(id) }
            shown?.let { show(it, walkie.talking.value, walkie.playing.value) }
        }
        views.wkCodeDifferent.setOnClickListener { askToBurn() }
        screen.holdToTalk(views.wkPtt, id, camera = { camera.takeIf { filming } }, photo = { ::shoot.takeIf { photos } }) { views.wkRing.held = it }
        for ((which, button) in uses) {
            val (icon, name) = when (which) {
                Use.VOICE -> R.drawable.wk_ic_mic to R.string.wk_voice
                Use.PHOTO -> R.drawable.wk_ic_photo to R.string.wk_photo
                Use.VIDEO -> R.drawable.wk_ic_video to R.string.wk_video
            }
            button.wkUseIcon.setImageResource(icon)
            button.wkUseName.setText(name)
            button.root.setOnClickListener { choose(which) }
        }
        showUse()
        keepStill()
        views.wkVideoTurn.setOnClickListener { front = !front; views.wkSelf.surfaceTexture?.let(::openCamera) }
        views.wkSelf.outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) = outline.setOval(0, 0, view.width, view.height)
        }
        views.wkSelf.clipToOutline = true
        views.wkSelf.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) = settleCamera()
            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean { cameraIfAny?.close(); cameraOpen = false; return true }
            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
        }
        views.wkQualityInfo.setOnClickListener { views.wkQualityHelp.isVisible = !views.wkQualityHelp.isVisible }
        views.wkDial.onChosen = { new ->
            // Not kept, it goes back to where it was.
            if (group != null) screen.asks.see { walkie.groups.quality(id, new).also { if (it != null) showAgain() } }
            else screen.lifecycleScope.launch { walkie.engine.setQuality(id, new) }
        }

        working = screen.lifecycleScope.launch {
            launch { watchPerson() }
            screen.repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { walkie.pictures.collect { views.wkFace.picture = Faces.of(it[id]) } }
                launch { walkie.level.collect { views.wkRing.level = it } }
                launch { walkie.talking.collectLatest { if (it == id) countDown() } }
                launch {
                    combine(walkie.ringOut, walkie.ringIn, walkie.people) { out, by, all ->
                        showRing(out?.takeIf { it.contactId == id }, by == id, all.any { it.contact.id == id && it.status == LinkStatus.CONNECTED })
                    }.collect {}
                }
                launch { walkie.counted.collect(::showNotes) }
                launch {
                    walkie.live.map { now -> now?.takeIf { it.contactId == id } }.collectLatest { now ->
                        live.show(now)
                        // Nothing says when the volume changes.
                        while (now != null) { live.look(); delay(500) }
                    }
                }
                launch { walkie.notePlaying.collect { now -> shelves.forEach { it.follow(now) } } }
            }
        }
    }

    /** Nothing under the status moves when its words change, and the three buttons fit any page and any size of writing. */
    private fun keepStill() {
        val metrics = screen.resources.displayMetrics
        val dp = metrics.density
        fun widest(text: TextView, words: List<Int>) = words.maxOf { ceil(text.paint.measureText(getString(it))) }
        val row = minOf(metrics.widthPixels - 16 * dp, 328 * dp)
        views.wkUses.layoutParams = views.wkUses.layoutParams.apply { width = row.toInt() }
        // Without the icon and the room around that and the name.
        val room = row / 3 - (20 + 6 + 20) * dp
        val names = uses.values.map { it.wkUseName }
        val wanted = widest(names[0], listOf(R.string.wk_voice, R.string.wk_photo, R.string.wk_video))
        if (wanted > room) names.forEach { it.setTextSize(TypedValue.COMPLEX_UNIT_PX, it.textSize * room / wanted * .98f) }
        // Those that come and go while somebody talks. On most phones each fits on one line.
        val status = views.wkStatus
        val passing = if (group != null) listOf(R.string.wk_group_host_off_about, R.string.wk_volume_zero) else listOf(R.string.wk_volume_zero, R.string.wk_status_quiet, R.string.wk_status_talking_cut, R.string.wk_status_retrying)
        val longest = widest(status, passing)
        // In a group two things may stand there at once.
        status.minLines = if (group != null || longest > metrics.widthPixels - status.paddingLeft - status.paddingRight) 2 else 1
    }

    private suspend fun watchPerson() {
        walkie.load(id)
        loaded = true
        screen.repeatOnLifecycle(Lifecycle.State.STARTED) {
            launch { walkie.notes.notes.collect { showPhoto() } }
            // With a person nothing of the last one ever changes.
            val inGroup = combine(walkie.groupTalk, walkie.heardInGroup) { talk, heard -> talk[id] to heard?.takeIf { it.groupId == id } }.distinctUntilChanged()
            combine(walkie.people, walkie.talking, walkie.playing, walkie.hostsAway, inGroup) { all, talking, playing, _, _ ->
                val mine = all.firstOrNull { it.contact.id == id }
                // Burned, from either side, or an invite that ran out. Or a group that is over: its conversation says why.
                if (mine == null || mine.group?.goesOn == false) screen.closeWindow(id) else show(mine, talking, playing)
            }.collect {}
        }
    }

    fun close() {
        feel(false)
        cameraIfAny?.release()
        working.cancel()
        live.close()
        photo.close()
        (views.root.parent as? ViewGroup)?.removeView(views.root)
    }

    private val group get() = shown?.group?.record

    private fun show(s: ContactState, talking: String?, playing: String?) {
        s.group?.let { return showGroup(s, it, talking) }
        // They have just joined: from here on it is a talk window.
        if (shown?.contact?.met == false && s.contact.met) screen.joined(id)
        val changed = shown?.status != s.status
        shown = s
        val contact = s.contact
        if (views.wkName.text.toString() != contact.name) {
            views.wkName.text = contact.name
            // It is on every note of theirs as well.
            showNotes(walkie.notes.notes.value)
        } else if (changed) {
            // One that was cut off is no longer being recorded, which by itself changes nothing in the note.
            showNotes(walkie.notes.notes.value)
        }
        val waiting = screen.waitingOf(contact)
        views.wkStatus.text = if (waiting != null && s.status != LinkStatus.REFUSED) waiting else screen.describe(s, talking, playing)
        views.wkFace.initial = initialOf(contact.name)
        views.wkFace.there = s.status == LinkStatus.CONNECTED
        val inviting = waiting != null || contact.role == Role.HOST && !contact.met
        views.wkInvitePanel.isVisible = inviting
        views.wkTalkPanel.isVisible = !inviting
        if (waiting != null) return drawWaiting(s)
        if (inviting) return drawInvite(contact)
        // The connection is worth keeping from here on, whatever app is in front.
        if (contact.met) screen.askToStayOpenOnce()
        showQuality(s)

        views.wkCodeCard.isVisible = contact.met && (!contact.codeChecked || codeAsked)
        // Its host passed the invite on, and could have put a phone in between.
        if (contact.throughGroup) views.wkCodeExplain.text = listOf(
            getString(R.string.wk_code_explain),
            if (contact.through.isEmpty()) getString(R.string.wk_connect_code) else getString(R.string.wk_connect_code_in, isolated(contact.through)),
        ).joinToString("\n\n")
        views.wkCode.text = contact.code.chunked(5).chunked(2).joinToString("\n") { it.joinToString("  ") }

        val mode = ringOf(s, talking, playing)
        if (walkie.volumeIsZero && (mode == RingMode.READY || mode == RingMode.HEARING)) {
            views.wkStatus.setText(R.string.wk_volume_zero)
        }
        views.wkRing.mode = mode
        views.wkFace.mode = mode
        views.wkRoute.mode = mode
        views.wkMic.isVisible = mode != RingMode.TALKING && (!filming || mode == RingMode.HEARING)
        views.wkMic.alpha = if (mode == RingMode.READY || mode == RingMode.HEARING) 1f else .35f
        views.wkMic.setImageResource(if (mode == RingMode.HEARING) R.drawable.wk_ic_speaker else R.drawable.wk_ic_mic)
        views.wkTimer.isVisible = mode == RingMode.TALKING
        views.wkPttText.text = when (mode) {
            RingMode.TALKING -> getString(
                if (!filming) R.string.wk_ptt_talking else filmingWords(),
            )
            RingMode.HEARING -> s.contact.name
            RingMode.READY -> getString(if (!photos) R.string.wk_ptt_hold else if (justTaken) R.string.wk_photo_taken else R.string.wk_photo_tap)
            else -> getString(R.string.wk_ptt_wait)
        }
    }

    /** What is said there is kept until the host has it, so there is no waiting for a line. */
    private fun showGroup(s: ContactState, part: GroupPart, talking: String?) {
        val before = shown
        shown = s
        if (before == null) {
            // Everything that has to do with the line to one other phone.
            for (view in listOf(views.wkCodeCard, views.wkRingThem, views.wkInvitePanel)) view.isVisible = false
            views.wkTalkPanel.isVisible = true
            views.wkQualityTitle.setText(R.string.wk_group_quality)
            views.wkName.minHeight = (48 * screen.resources.displayMetrics.density).toInt()
            views.wkName.gravity = Gravity.CENTER_VERTICAL or Gravity.START
            views.wkName.lookPressed()
            views.wkName.setOnClickListener { screen.openGroup(id) }
            ViewCompat.replaceAccessibilityAction(views.wkName, AccessibilityActionCompat.ACTION_CLICK, getString(R.string.wk_group_page), null)
            keepStill()
            screen.askToStayOpenOnce()
        }
        val name = screen.nameOf(s)
        if (views.wkName.text.toString() != name) views.wkName.text = name
        // Who has what is in the group as well.
        if (before == null || before.group?.record != part.record) showNotes(walkie.notes.notes.value)
        val away = id in walkie.hostsAway.value
        views.wkStatus.text = statusOf(s, part, away)
        views.wkAsWho.showIncognito(part.record)
        views.wkFace.initial = initialOf(name)
        views.wkFace.there = s.status == LinkStatus.CONNECTED
        showQuality(s)
        val now = talking == id
        // A voice that plays by itself is heard as from a contact. One somebody plays is among the notes below.
        val heard = walkie.heardInGroup.value?.takeIf { !now && it.groupId == id && it.byItself }
        val mode = if (now) RingMode.TALKING else if (heard != null) RingMode.HEARING else RingMode.READY
        views.wkRing.mode = mode
        views.wkFace.mode = mode
        // The button is there without a line, for what is said is kept. This shows the line itself.
        views.wkRoute.mode = if (s.status == LinkStatus.CONNECTED) mode else ringOf(s, null, null)
        views.wkMic.isVisible = !now && (!filming || heard != null)
        views.wkMic.alpha = 1f
        views.wkMic.setImageResource(if (heard != null) R.drawable.wk_ic_speaker else R.drawable.wk_ic_mic)
        views.wkTimer.isVisible = now
        val words = heard?.let(::heardOf) ?: getString(
            when {
                now -> if (filming) filmingWords() else sayingWords()
                !photos -> R.string.wk_ptt_hold
                else -> if (justTaken) R.string.wk_photo_taken else R.string.wk_photo_tap
            },
        )
        // Only if it is another: an older phone reads it out each time.
        if (views.wkPttText.text.toString() != words.toString()) views.wkPttText.text = words
        if (inView) sayTalking()
    }

    /** On two lines: whom one hears, and for somebody incognito that they are. It gets smaller by itself, but not without end. */
    private fun heardOf(now: HeardInGroup): CharSequence {
        val name = now.name.ifEmpty { getString(R.string.wk_group_somebody) }
        if (!now.incognito) return isolated(name)
        val dp = screen.resources.displayMetrics.density
        return TextUtils.concat(isolated(cut(name, TextPaint(views.wkPttText.paint).apply { textSize = 11 * dp }, 120 * dp)), "\n", views.wkPttText.incognito())
    }

    /** Who is speaking there, or how it stands, and under that whom one's own voice has to wait for. */
    private fun statusOf(s: ContactState, part: GroupPart, away: Boolean): CharSequence {
        val talk = walkie.groupTalk.value[id]
        val speaking = talk?.talkers.orEmpty().filter { it.speaking }
        val cut = cutOf(part)
        val first = when {
            speaking.isNotEmpty() -> views.wkStatus.run { talking(speaking, screen.resources.displayMetrics.widthPixels - paddingLeft - paddingRight) }
            cut != null -> return screen.afterMuted(part, getString(cut))
            away && part.standing == Standing.HOST_AWAY -> return screen.afterMuted(part, getString(R.string.wk_group_host_off_about))
            part.fullHere && part.standing == Standing.HERE -> return screen.afterMuted(part, getString(R.string.wk_group_full_joined))
            // Of one that is muted nothing would be heard then either.
            walkie.volumeIsZero && s.status == LinkStatus.CONNECTED && !part.record.muted -> return getString(R.string.wk_volume_zero)
            else -> screen.standingOrMuted(part, s.status, away)
        }
        val ahead = talk?.ahead ?: 0
        val second = when (ahead) { 0 -> return first; 1 -> getString(R.string.wk_group_next); else -> getString(R.string.wk_group_after, ahead) }
        return TextUtils.concat(first, "\n", second)
    }

    /** To somebody who cannot see it. */
    private fun sayTalking() = views.root.sayTalking(begun.of(walkie.groupTalk.value[id]?.talkers.orEmpty()), walkie.talking.value != null)

    // ---- video and photos ----

    private var front = true
    private var taking = false
    private var justTaken = false
    private val forgetTaken = Runnable { justTaken = false; showAgain() }
    private var inView = false
    private var cameraOpen = false
    private var cameraIfAny: VideoCamera? = null
    /** Incognito a video is always made in the same way, or each would tell how this phone's owner has set it. */
    private val camera get() = cameraIfAny ?: VideoCamera(screen, live = { walkie.groups.group(id)?.incognito == true || Choices.liveVideo(screen) }, onChange = { look -> screen.runOnUiThread { showSelf(look) } }).also { cameraIfAny = it }

    /** Asked for, and waiting for a yes to the camera. */
    private var asked = Use.VOICE

    private fun choose(next: Use) {
        if (next == use) return
        if (next != Use.VOICE) {
            asked = next
            if (!screen.mayFilm(next == Use.PHOTO)) return
            if (!camera.has(true) && !camera.has(false)) return screen.toast(R.string.wk_cut_camera)
        }
        // What is being recorded was begun the other way.
        walkie.stopTalking()
        use = next
        // Photos and videos each have their own use of the camera, so it is opened anew.
        cameraOpen = false
        showUse()
        settleCamera()
        showAgain()
    }

    private fun showUse() {
        for ((which, button) in uses) {
            val on = which == use
            button.root.isSelected = on
            button.wkUseName.glow(on, R.color.wk_text)
            button.wkUseIcon.imageTintList = ColorStateList.valueOf(getColor(if (on) R.color.wk_good else R.color.wk_text))
        }
        views.wkVideoTurn.isVisible = filming && camera.has(true) && camera.has(false)
        // Over the picture the words go low, where a face is not, and need a shadow.
        val dp = screen.resources.displayMetrics.density
        views.wkPtt.gravity = if (filming) Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL else Gravity.CENTER
        views.wkPtt.setPadding(0, 0, 0, if (filming) (24 * dp).toInt() else 0)
        views.wkTimer.setTextSize(TypedValue.COMPLEX_UNIT_DIP, if (filming) 26f else 44f)
        for (text in listOf(views.wkTimer, views.wkPttText)) text.setShadowLayer(if (filming) 4 * dp else 0f, 0f, 0f, Color.BLACK)
    }

    private fun showAgain() { shown?.let { show(it, walkie.talking.value, walkie.playing.value) } }

    private fun shoot() {
        if (taking) return
        taking = true
        val problem = walkie.takePhoto(id, camera, cameraTurn()) { taken -> screen.runOnUiThread { taking = false; if (taken) sayTaken() } }
        if (problem != null) {
            taking = false
            return if (problem == Walkie.TalkProblem.OVER) screen.toast(R.string.wk_group_out) else walkie.hurry()
        }
        views.wkPtt.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        // A blink, as of a shutter.
        views.wkSelf.alpha = .1f
        views.wkSelf.animate().alpha(1f).setDuration(350).start()
    }

    private fun sayTaken() {
        justTaken = true
        showAgain()
        views.root.removeCallbacks(forgetTaken)
        views.root.postDelayed(forgetTaken, 1_500)
    }

    fun videoAllowed() = choose(asked)

    val picking get() = picks.on

    /** Going back lets go of what is picked first. True if that was all. */
    fun back(): Boolean = picks.on.also { if (it) picks.end() }

    private fun picked() = walkie.notes.notes.value.filter { it.id in picks }

    private fun burnPicked() {
        val ids = picks.ids
        if (group != null) return screen.asks.burn(id, ids) { picks.end() }
        val one = shelves.firstOrNull { ids.size == 1 && it.has(ids.first()) }
        if (one != null) one.askToBurn(ids.first()) else sure(screen.resources.getQuantityString(R.plurals.wk_burn_these_title, ids.size, ids.size), if (ids.size == 1) R.string.wk_note_burn_explain else R.string.wk_burn_these_explain) {
            picks.end()
            ids.forEach(walkie::burnNote)
        }
    }

    /** Whether this window can be seen. The camera is open only then. */
    fun inView(now: Boolean) { if (inView != now) { inView = now; settleCamera(); if (now) sayTalking() else live.close(); showPhoto() } }

    private fun settleCamera() {
        val wanted = filming && inView
        views.wkSelf.isVisible = wanted
        feel(wanted)
        val texture = views.wkSelf.surfaceTexture
        if (wanted && !cameraOpen && texture != null) openCamera(texture)
        // Even if it counts as closed already: one that failed may have another opening behind it.
        if (!wanted) { cameraOpen = false; cameraIfAny?.close() }
    }

    private fun openCamera(texture: SurfaceTexture) {
        cameraOpen = true
        camera.open(texture, front, cameraTurn(), photos)
    }

    @Suppress("DEPRECATION")
    private fun screenTurn() = screen.windowManager.defaultDisplay.rotation * 90

    /** This window stays upright however the phone is held, so for the pictures its sensor is asked. Null until it has said something. */
    private var held: Int? = null
    private var tilt: OrientationEventListener? = null

    /** A new one each time: it tells only what differs from what it has told before, also after a pause. */
    private fun feel(on: Boolean) {
        if (on == (tilt != null)) return
        tilt?.disable()
        held = null
        tilt = if (!on) null else object : OrientationEventListener(screen) {
            override fun onOrientationChanged(degrees: Int) {
                val now = heldTurn(degrees, held)
                if (now == null || now == held) return
                held = now
                cameraIfAny?.turnTo(now)
            }
        }.also { it.enable() }
    }

    private fun cameraTurn() = held ?: screenTurn()

    /** Null: the camera is gone. */
    private fun showSelf(look: VideoCamera.Look?) {
        if (look == null) {
            cameraOpen = false
            if (filming) { choose(Use.VOICE); screen.toast(R.string.wk_cut_camera) }
            return
        }
        // The camera's picture arrives stretched over the whole view. Back to its own shape, and cut round.
        val side = views.wkSelf.width.toFloat()
        val lies = look.sensorTurn % 180 != 0
        val (w, h) = if (lies) look.size.height to look.size.width else look.size.width to look.size.height
        val shape = RectF(0f, 0f, w.toFloat(), h.toFloat()).apply { offset(side / 2 - centerX(), side / 2 - centerY()) }
        views.wkSelf.setTransform(Matrix().apply {
            setRectToRect(RectF(0f, 0f, side, side), shape, Matrix.ScaleToFit.FILL)
            val grow = side / minOf(w, h)
            postScale(grow, grow, side / 2, side / 2)
            postRotate(-screenTurn().toFloat(), side / 2, side / 2)
        })
    }

    // ---- the dial ----

    private fun showQuality(s: ContactState) {
        val group = s.group?.record
        val chosen = s.contact.quality
        val quality = group?.goesOutAs ?: chosen
        val (name, about) = wordsFor(quality)
        val fixed = group?.incognito == true
        val many = !fixed && quality != chosen
        // Why it is not as chosen, or cannot be.
        val why = if (fixed) getString(R.string.wk_group_quality_incognito) else if (many) getString(R.string.wk_group_quality_many, GroupRecord.MOST_HD) else null
        views.wkDial.locked = fixed
        views.wkDial.quality = if (fixed) quality else chosen
        views.wkDial.contentDescription = listOfNotNull(getString(R.string.wk_quality_cd, getString(name)), why).joinToString(". ")
        views.wkQualityName.setText(name)
        views.wkQualityName.setTextColor(views.wkDial.nameColor(quality))
        val slow = s.status == LinkStatus.CONNECTED && (s.quiet || (s.delayMs ?: 0) > SLOW_MS)
        // In a group a voice is heard once all of it is here, so there it would change nothing.
        val advice = slow && group == null && quality != Quality.SAVER
        views.wkQualityInfo.imageTintList = ColorStateList.valueOf(getColor(if (advice || many) R.color.wk_wait else R.color.wk_text))
        views.wkQualityInfo.contentDescription = getString(if (advice) R.string.wk_quality_info_slow else R.string.wk_quality_info)
        views.wkQualityAbout.text = if (advice) getString(R.string.wk_quality_slow) else why ?: getString(about)
        views.wkQualityCost.text = getString(if (group != null) R.string.wk_group_quality_cost else R.string.wk_quality_cost, quality.lineKbit)
    }

    // ---- a video that plays by itself, and a photo that has just come ----

    /** In a group it plays until it is over. After that nobody needs to know. */
    private fun filmOf(noteId: String): Live.Whose {
        val group = walkie.groups.group(id) ?: return Live.Whose(shownName.toString(), filming = true)
        val note = walkie.byItself(noteId) ?: return Live.Whose(getString(R.string.wk_group_somebody), filming = false, inGroup = true)
        return Live.Whose(screen.speakerOf(note), filming = note.total < 0, inGroup = true, incognito = group.isIncognito(note.author))
    }

    private fun showPhoto() {
        if (!loaded) return
        val muted = walkie.people.value.firstOrNull { it.contact.id == id }?.contact?.muted == true
        val there = pile.look(walkie.notes.notes.value.filter { it.contactId == id }, muted)
        // The pile stays until it can be seen.
        if (!inView) return photo.close()
        val note = there.firstOrNull() ?: return photo.show(null)
        val all = pile.gone + there.size
        photo.show(PhotoBox.Shown(
            note.id, if (group != null) screen.speakerOf(note) else shownName.toString(), group?.isIncognito(note.author) == true,
            if (all > 1) getString(R.string.wk_photo_of, pile.gone + 1, all) else "",
        ))
    }

    // ---- voice notes ----

    private fun showNotes(all: List<Note>) {
        val mine = all.filter { it.contactId == id }.asReversed()
        // Gone, or no longer on the list: more have come than it shows.
        if (picks.on) shelves.flatMapTo(HashSet()) { it.shownOf(mine) }.let { there -> picks.keepOnly { it in there } }
        shelves.forEach { it.show(mine) }
        picks.refresh()
    }

    /** The voice notes, the videos or the photos. Open or closed as it was last left, with everybody alike. */
    private inner class Shelf(private val views: WkShelfBinding, private val kind: Kind) {
        private val prefs = screen.getSharedPreferences("walkie", Context.MODE_PRIVATE)
        private val key = when (kind) { Kind.VOICE -> "voices-open"; Kind.VIDEO -> "videos-open"; else -> "photos-open" }
        private var most = NOTES_AT_FIRST
        private val rows = HashMap<String, WkNoteBinding>()
        /** Newest first. */
        private var mine: List<Note> = emptyList()

        init {
            views.wkKind.setImageResource(of(R.drawable.wk_ic_mic, R.drawable.wk_ic_video, R.drawable.wk_ic_photo))
            views.wkTitle.setText(of(R.string.wk_notes, R.string.wk_videos, R.string.wk_photos))
            views.wkNoNotes.setText(of(R.string.wk_notes_none, R.string.wk_videos_none, R.string.wk_photos_none))
            views.wkBar.setOnClickListener {
                val now = !prefs.getBoolean(key, false)
                open(now)
                // The list opens below the edge of most screens.
                if (now) views.root.post { views.root.requestRectangleOnScreen(Rect(0, 0, views.root.width, views.root.height)) }
            }
            views.wkBurnAll.setOnClickListener { askToBurnAll() }
            views.wkOlder.setOnClickListener { most += NOTES_AT_FIRST; list() }
            open(prefs.getBoolean(key, false))
        }

        private fun of(voice: Int, video: Int, photo: Int) = when (kind) { Kind.VOICE -> voice; Kind.VIDEO -> video; else -> photo }

        private fun open(now: Boolean) {
            prefs.edit().putBoolean(key, now).apply()
            views.wkInside.isVisible = now
            // What cannot be seen must not be burned with the others.
            if (!now && mine.isNotEmpty()) picks.keepOnly { !has(it) }
            views.wkArrow.rotation = if (now) 180f else 0f
            if (now) list()
            ViewCompat.replaceAccessibilityAction(
                views.wkBar, AccessibilityActionCompat.ACTION_CLICK, getString(if (now) R.string.wk_shelf_close else R.string.wk_shelf_open), null,
            )
        }

        fun show(all: List<Note>) {
            mine = all.filter { it.kind == kind }
            views.wkMark.showMark(mine.count(walkie::counts))
            // Closed, the number is all there is to see.
            if (views.wkInside.isVisible) list()
        }

        fun has(id: String) = mine.any { it.id == id }
        /** Which of [all] it would show. */
        fun shownOf(all: List<Note>) = if (views.wkInside.isVisible) all.filter { it.kind == kind }.take(most).map { it.id } else emptyList()
        fun redraw() { if (views.wkInside.isVisible) list() }

        fun follow(now: NotePlayer.Playing?) {
            if (kind != Kind.PHOTO) rows.forEach { (id, row) -> showPlaying(row, now?.takeIf { it.noteId == id }?.part) }
        }

        private fun list() {
            val shown = mine.take(most)
            views.wkNoNotes.isVisible = mine.isEmpty()
            val group = group
            if (group != null) views.wkNoNotes.setText(of(R.string.wk_group_notes_none, R.string.wk_group_videos_none, R.string.wk_group_photos_none))
            // Its room stays, or the lists below would move from under the finger.
            views.wkBurnAll.visibility = if (mine.none { it.total >= 0 && group.canGo(listOf(it)) }) View.GONE else if (picks.on) View.INVISIBLE else View.VISIBLE
            views.wkOlder.isVisible = mine.size > shown.size
            val hidden = mine.drop(shown.size).count(walkie::counts)
            views.wkOlder.text = if (hidden == 0) getString(R.string.wk_notes_older)
            else screen.resources.getQuantityString(R.plurals.wk_notes_older_unheard, hidden, hidden)
            settleRows(views.wkNotes, rows, shown.map { it.id }, { it.root }) { id ->
                WkNoteBinding.inflate(screen.layoutInflater, views.wkNotes, false).also { row ->
                    // Not while it is being spoken.
                    for (part in listOf(row.root, row.wkPlay)) part.setOnLongClickListener { if (mine.any { it.id == id && it.total >= 0 }) picks.pick(id); true }
                    row.wkNoteBurn.contentDescription = getString(of(R.string.wk_note_burn, R.string.wk_note_video_burn, R.string.wk_photo_burn))
                }
            }
            val playing = walkie.notePlaying.value
            val dp = screen.resources.displayMetrics.density
            for (note in shown) {
                val row = rows.getValue(note.id)
                val speaking = note.total < 0 && (note.mine || walkie.isReceiving(note.id))
                row.wkNoteDot.isVisible = note.waiting
                val title = listOf(
                    if (group != null) isolated(screen.speakerOf(note)) else if (note.mine) getString(R.string.wk_note_you) else shownName,
                    timeOf(note.at),
                )
                val masked = group != null && !note.mine && group.isIncognito(note.author)
                // Only the mark: there is no room for the word beside the time. A screen reader says it, and all of the name.
                row.wkNoteTitle.text = if (!masked) title.joinToString(" · ") else " · ${title[1]}".let { time ->
                    // Beside the two icons, and the dot. Closed, the list has no width yet.
                    val wide = (views.wkNotes.width.takeIf { it > 0 } ?: (screen.resources.displayMetrics.widthPixels - 52 * dp).toInt()) - (if (note.waiting) 126 else 108) * dp
                    row.wkNoteTitle.run { TextUtils.concat(named(screen.speakerOf(note), true, (wide - paint.measureText(time)).toInt(), long = false), time) }
                }
                val aloud = if (masked) getString(R.string.wk_incognito_is, title[0]) + " · ${title[1]}" else null
                row.wkNoteTitle.contentDescription = aloud
                // Nobody says how much there is in all before it is finished.
                val got = if (group != null && note.mine) screen.gotOf(group, note) else null
                // How much of it, only as long as it goes.
                val onItsWay = note.pieces && note.total > 0 && (group == null || !note.mine || !group.hosting && note.there > 0 && got?.short == null)
                val status = if (group != null && note.mine && !speaking && (note.delivered || !onItsWay)) got?.words ?: getString(R.string.wk_group_got_nobody).takeIf { group.nobodyElse(note) }
                else if (!speaking && onItsWay && !(note.whole && (!note.mine || note.delivered))) getString(
                    if (note.mine) R.string.wk_note_video_sending else R.string.wk_note_video_coming,
                    (if (note.mine) note.there else note.count) * 100 / note.total,
                ) else getString(
                    when {
                        speaking -> if (note.video) R.string.wk_note_recording else R.string.wk_note_speaking
                        note.mine -> if (note.delivered) R.string.wk_note_arrived else R.string.wk_note_sending
                        !note.whole -> R.string.wk_note_partly
                        !note.heard -> of(R.string.wk_unheard, R.string.wk_unwatched, R.string.wk_note_new)
                        else -> R.string.wk_note_arrived
                    },
                )
                // Down here and in words: beside the time it reads as part of the time.
                row.wkNoteStatus.text = listOfNotNull(screen.lengthOf(note.durationMs).takeIf { !note.photo && !(note.video && note.total < 0) }, status).joinToString(" · ")
                row.wkNoteStatus.setTextColor(
                    getColor(
                        when {
                            speaking || note.mine && (note.delivered || group?.hosting == true) -> R.color.wk_text_quiet
                            note.mine || !note.whole -> R.color.wk_wait
                            !note.heard -> R.color.wk_gold
                            else -> R.color.wk_text_quiet
                        },
                    ),
                )
                row.wkNoteBurn.visibility = if (speaking) View.GONE else if (picks.on || !group.canGo(listOf(note))) View.INVISIBLE else View.VISIBLE
                if (group != null) {
                    val here = group.burning(listOf(note)) == Burning.HERE
                    row.wkNoteBurn.setImageResource(if (here) R.drawable.wk_ic_delete else R.drawable.wk_ic_burn)
                    row.wkNoteBurn.contentDescription = getString(if (here) R.string.wk_group_burn_here else R.string.wk_group_burn)
                }
                val playable = !speaking && note.playable
                // While picking it is a part of its row like any other.
                row.wkPlay.isEnabled = playable || picks.on && note.total >= 0
                row.wkPlay.alpha = if (playable) 1f else .3f
                val tint = ColorStateList.valueOf(getColor(if (note.mine) R.color.wk_gold else R.color.wk_good))
                row.wkPlay.imageTintList = tint
                row.wkNoteBar.progressTintList = tint
                if (note.photo) {
                    row.wkPlay.setImageResource(R.drawable.wk_ic_picture)
                    row.wkPlay.contentDescription = getString(R.string.wk_photo_open)
                    row.wkNoteBar.isVisible = false
                } else {
                    showPlaying(row, playing?.takeIf { it.noteId == note.id }?.part)
                }
                row.wkPlay.setOnClickListener { screen.playOrStop(note.id) }
                row.wkNoteBurn.setOnClickListener { askToBurn(note.id) }
                if (!picks.on) { row.root.setOnClickListener(null); row.root.isClickable = false }
                if (note.total >= 0 || !picks.on) picks.mark(row.root, note.id, row.root, listOf(row.wkPlay), at = row.wkNoteBurn, words = "${aloud ?: row.wkNoteTitle.text}, ${row.wkNoteStatus.text}")
            }
        }

        fun askToBurn(id: String) =
            if (group != null) screen.asks.burn(this@ChannelPage.id, listOf(id)) { picks.end() }
            else sure(getString(of(R.string.wk_note_burn_title, R.string.wk_note_video_burn_title, R.string.wk_photo_burn_title)), R.string.wk_note_burn_explain) { picks.end(); walkie.burnNote(id) }

        private fun askToBurnAll() {
            // Those there are now. One that arrives while the question stands was not asked about.
            val ids = walkie.notes.notes.value.filter { it.contactId == id && it.kind == kind }.map { it.id }
            if (group != null) return screen.asks.burn(id, ids)
            sure(getString(of(R.string.wk_notes_burn_all_title, R.string.wk_videos_burn_all_title, R.string.wk_photos_burn_all_title)), R.string.wk_note_burn_explain) {
                ids.forEach(walkie::burnNote)
            }
        }
    }

    private val shownName get() = views.wkName.text

    /** To the second: a conversation is many notes to the minute. */
    private fun timeOf(at: Long): String {
        val clock = if (DateFormat.is24HourFormat(screen)) "Hms" else "hms"
        val pattern = DateFormat.getBestDateTimePattern(Locale.getDefault(), if (DateUtils.isToday(at)) clock else "MMMd$clock")
        return DateFormat.format(pattern, at).toString()
    }

    /** [part] is null when it is not the one playing. */
    private fun showPlaying(row: WkNoteBinding, part: Float?) {
        row.wkPlay.setImageResource(if (part != null) R.drawable.wk_ic_stop else R.drawable.wk_ic_play)
        row.wkPlay.contentDescription = getString(if (part != null) R.string.wk_note_stop else R.string.wk_note_play)
        row.wkNoteBar.progress = ((part ?: 0f) * 1000).toInt()
    }

    private fun sayingWords() = if (walkie.passedOn(id)) R.string.wk_ptt_talking else R.string.wk_group_talking
    private fun filmingWords() = if (walkie.goesLive(id)) R.string.wk_video_live else R.string.wk_video_talking

    /** What is left of the minute, counted down while the button is held. */
    private suspend fun countDown() {
        while (true) {
            val left = (walkie.talkingMost - (SystemClock.elapsedRealtime() - walkie.talkingSince)).coerceAtLeast(0)
            views.wkRing.used = 1f - left.toFloat() / walkie.talkingMost
            views.wkTimer.text = String.format(Locale.getDefault(), "0:%02d", (left / 1000).coerceAtMost(59))
            // Whether it is seen or heard live is only known once it is, and may stop.
            if (filming || group != null) getString(if (filming) filmingWords() else sayingWords()).let { if (!it.contentEquals(views.wkPttText.text)) views.wkPttText.text = it }
            delay(100)
        }
    }

    // ---- ringing ----

    private fun ringOrStop() {
        if (walkie.ringIn.value == id) return walkie.channelOpen(id)
        if (walkie.ringOut.value?.takeIf { it.contactId == id }?.going == true) return walkie.stopRinging(id)
        when (walkie.ring(id)) {
            Walkie.RingProblem.TOO_SOON -> screen.toast(R.string.wk_ring_too_soon)
            Walkie.RingProblem.NOT_CONNECTED -> { walkie.engine.hurry(); screen.toast(R.string.wk_ring_not_connected) }
            null -> Unit
        }
    }

    private fun showRing(out: Walkie.RingOut?, theyRing: Boolean, connected: Boolean) {
        views.wkRingThem.text = when {
            theyRing -> getString(R.string.wk_ring_they, views.wkName.text)
            else -> getString(
                when (out?.state) {
                    null -> R.string.wk_ring
                    Walkie.RingState.CALLING -> R.string.wk_ring_calling
                    Walkie.RingState.RINGING -> R.string.wk_ring_going
                    Walkie.RingState.SEEN -> R.string.wk_ring_seen
                    Walkie.RingState.NO_ANSWER -> R.string.wk_ring_no_answer
                    Walkie.RingState.NO_REPLY -> R.string.wk_ring_no_reply
                },
            )
        }
        views.wkRingThem.alpha = if (connected || theyRing || out != null) 1f else .45f
    }

    // ---- the invite ----

    private fun drawInvite(contact: Contact) {
        val text = contact.invite.encode()
        if (text == drawnInvite) return
        drawnInvite = text
        views.wkQr.setImageBitmap(BarcodeEncoder().encodeBitmap(text, BarcodeFormat.QR_CODE, 720, 720))
        views.wkInviteExplain.text = getString(R.string.wk_invite_explain, until(contact))
    }

    private fun until(contact: Contact) =
        DateUtils.formatDateTime(screen, contact.inviteExpiresAt, DateUtils.FORMAT_SHOW_WEEKDAY or DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME)

    /** Somebody of a group, before the two phones have met. The invite is for them alone and has been sent, so it is not shown. */
    private fun drawWaiting(s: ContactState) {
        for (view in listOf(views.wkQr, views.wkSend, views.wkCopy)) view.isVisible = false
        views.wkInviteExplain.text = getString(if (s.status == LinkStatus.REFUSED) R.string.wk_connect_waits_not else R.string.wk_connect_waits_about, until(s.contact))
        views.wkCancelInvite.setText(R.string.wk_group_burn_here_short)
    }

    private fun sendInvite() {
        screen.sendLink(drawnInvite ?: return)
    }

    private fun copyInvite() {
        val clip = ClipData.newPlainText("", drawnInvite ?: return)
        if (Build.VERSION.SDK_INT >= 33) {
            // Keeps it out of the preview that Android pops up.
            clip.description.extras = PersistableBundle().apply { putBoolean(ClipDescription.EXTRA_IS_SENSITIVE, true) }
        }
        screen.getSystemService(ClipboardManager::class.java).setPrimaryClip(clip)
        screen.toast(R.string.wk_copied)
    }

    // ---- everything else ----

    private fun showMenu() {
        val contact = shown?.contact ?: return
        if (group != null) return screen.asks.showMenu(views.wkMore, id)
        PopupMenu(screen, views.wkMore).apply {
            menu.add(0, 1, 0, R.string.wk_rename)
            if (contact.met) {
                menu.add(0, 2, 1, if (contact.muted) R.string.wk_unmute else R.string.wk_mute)
                menu.add(0, 3, 2, R.string.wk_show_code)
            }
            menu.add(0, 5, 3, R.string.wk_route)
            menu.add(0, 4, 4, if (contact.waitsFor != null) R.string.wk_group_burn_here_short else R.string.wk_burn)
            setOnMenuItemClickListener { item ->
                when (item.itemId) {
                    1 -> screen.askText(R.string.wk_rename, R.string.wk_name_hint, contact.name) {
                        screen.lifecycleScope.launch { walkie.engine.rename(id, it) }
                    }
                    2 -> walkie.setMuted(id, !contact.muted)
                    3 -> { codeAsked = true; shown?.let { show(it, walkie.talking.value, walkie.playing.value) } }
                    5 -> screen.chooseRoute()
                    4 -> screen.askToRemove(id)
                }
                true
            }
            show()
        }
    }

    private fun askToBurn() =
        sure(getString(R.string.wk_burn_title), R.string.wk_code_different_explain) { screen.lifecycleScope.launch { walkie.engine.burn(id) } }

    private fun sure(title: String, explain: Int, burn: () -> Unit) {
        AlertDialog.Builder(screen).setTitle(title).setMessage(explain)
            .setNegativeButton(R.string.wk_cancel, null)
            .setPositiveButton(R.string.wk_burn_do) { _, _ -> burn() }
            .create().showCovered(screen)
    }

    companion object {
        private const val NOTES_AT_FIRST = 20
        /** One way. Tor on a good day is well under one second. */
        private const val SLOW_MS = 2_000L
    }
}
