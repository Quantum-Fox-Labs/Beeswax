package dev.quantumfox.walkie.ui

import android.Manifest
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.Settings
import android.text.InputFilter
import android.text.InputType
import android.text.format.DateUtils
import android.text.format.Formatter
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.BaseAdapter
import android.widget.LinearLayout
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import dev.quantumfox.walkie.Choices
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.Walkie
import dev.quantumfox.walkie.audio.MicEnd
import dev.quantumfox.walkie.audio.NotePlayer
import dev.quantumfox.walkie.core.Errands
import dev.quantumfox.walkie.core.Kept
import dev.quantumfox.walkie.core.Kind
import dev.quantumfox.walkie.core.Picture
import dev.quantumfox.walkie.core.Vault
import dev.quantumfox.walkie.core.barsFrom
import dev.quantumfox.walkie.core.plainText
import dev.quantumfox.walkie.databinding.WkFilterBinding
import dev.quantumfox.walkie.databinding.WkKeptBinding
import dev.quantumfox.walkie.databinding.WkVaultBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * The vault: notes written and spoken for nobody else, and what was saved from conversations. It is
 * opened from its tab, which asks for the fingerprint or PIN first, and it closes for good
 * as soon as it leaves the screen, so that the next time it is asked for again.
 */
class VaultActivity : WalkieScreen() {

    /** A picture or video that came as a file is looked for in both places. */
    private enum class Filter(val title: Int, val icon: Int?, val takes: (Kept) -> Boolean) {
        ALL(R.string.wk_filter_all, null, { true }),
        NOTES(R.string.wk_vault_notes, R.drawable.wk_ic_compose, { it.kind == Kind.TEXT }),
        VOICE(R.string.wk_filter_voice, R.drawable.wk_ic_mic, { it.kind == Kind.VOICE }),
        PICTURES(R.string.wk_vault_pictures, R.drawable.wk_ic_photo, { it.note.photo || it.mime.startsWith("image/") }),
        VIDEOS(R.string.wk_filter_videos, R.drawable.wk_ic_video, { it.note.video || it.mime.startsWith("video/") }),
        FILES(R.string.wk_vault_files, R.drawable.wk_ic_file, { it.note.file }),
    }

    private lateinit var views: WkVaultBinding
    private lateinit var tabs: Tabs
    private lateinit var picks: Picking
    private val shelf = Shelf()
    private val stills by lazy { stillsOf(lifecycleScope, walkie::keptFile) { Faces.small(it, STILL_SIDE) } }
    private val film = Film(this)
    private val photo by lazy { Photo(this, read = { walkie.keptFile(it) }, close = ::closePhoto, bad = ::noPicture, decode = ::pictureIn) }
    private var all: List<Kept>? = null
    private var filter = Filter.ALL
    private var filters = emptyMap<Filter, WkFilterBinding>()

    private val microphone = registerForActivityResult(ActivityResultContracts.RequestPermission()) { if (it) speak() else noMicrophone() }

    private val toBring = registerForActivityResult(ChooseFiles) { files -> answered(files.isNotEmpty()) { walkie.bringIn(files) } }
    private val takeTo = registerForActivityResult(ChoosePlace) { place ->
        val id = taking.also { taking = null }
        answered(id != null && place != null) { walkie.takeOut(id!!, place!!) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        opening = Guard.opening
        taking = savedInstanceState?.getString(TAKING)
        asking = savedInstanceState?.getLong(ASKING) ?: 0
        // Brought back by Android, and not through the door. If it is with an answer that is still seen to, with nothing on the screen.
        if (!Guard.vaultOpen) { if (asking == 0L) finish(); return }
        views = WkVaultBinding.inflate(layoutInflater)
        setContentView(views.root)
        views.root.background = Honeycomb(this)
        views.wkPage.background = Honeycomb(this)
        views.wkRoot.padForSystemBars {}
        tabs = Tabs(views.wkTabs, ::turnTo).apply { show(Tab.VAULT) }
        slide()
        fit()
        views.wkInfo.setOnClickListener { explain() }
        picks = Picking(views.wkPicked, views.wkHeader, { walkie.stopKept() }) { shelf.notifyDataSetChanged() }
        picks.offer(R.drawable.wk_ic_copy, R.string.wk_copy, fits = { picked().all { it.note.text } }) { copySecretly(picked().joinToString("\n") { it.text }); picks.end() }
        picks.offer(R.drawable.wk_ic_delete, R.string.wk_vault_delete) {
            val ids = picks.ids
            askToDelete(ids.size) { picks.end(); ids.forEach(walkie::deleteKept) }
        }
        filters = Filter.entries.associateWith { which ->
            WkFilterBinding.inflate(LayoutInflater.from(this), views.wkFilters, true).also { button ->
                button.wkFilterName.setText(which.title)
                button.wkFilterIcon.isVisible = which.icon != null
                which.icon?.let(button.wkFilterIcon::setImageResource)
                button.root.setOnClickListener { picks.end(); choose(which); views.wkKept.setSelection(0) }
            }
        }
        views.wkKept.adapter = shelf
        views.wkKept.itemsCanFocus = true
        // Nothing of one that was deleted stays behind in a row that is kept to be used again.
        views.wkKept.setRecyclerListener { (it.tag as? WkKeptBinding)?.run { wkImage.setImageBitmap(null); wkText.text = null; wkCard.contentDescription = null } }
        views.wkSpeak.setOnClickListener { speak() }
        views.wkWrite.setOnClickListener { openPage(null, "") }
        views.wkAdd.setOnClickListener { chooseFiles() }
        views.wkBringStop.setOnClickListener { walkie.stopBringing() }
        views.wkStop.setOnClickListener { walkie.stopDictating() }
        views.wkDrop.setOnClickListener { askToDrop() }
        views.wkLevel.part = 1f
        views.wkPageBack.setOnClickListener { closePage() }
        views.wkPageDone.setOnClickListener { closePage() }
        views.wkPageDelete.setOnClickListener {
            val id = page?.id
            if (id == null && views.wkWords.text.isBlank()) shutPage() else askToDelete { shutPage(); id?.let(walkie::deleteKept) }
        }
        onBackPressedDispatcher.addCallback(this, back)
        show()
        // The phone went dark, and that is only heard of now.
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { Guard.vault.collect { if (!it && asking == 0L) finish() } } }
        lifecycleScope.launch { repeatOnLifecycle(Lifecycle.State.STARTED) { walkie.unheard.collect(tabs::showUnheard) } }
        lifecycleScope.launch {
            val kept = walkie.openVault()
            if (kept == null) { views.wkNone.setText(R.string.wk_vault_shut); views.wkNoneAll.isVisible = true; views.wkMake.isVisible = false; return@launch }
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                launch { kept.filterNotNull().collect { now -> stills.keepOnly(now.map { it.note }); all = now; show() } }
                launch { walkie.keptPlaying.collect { film.show(it); shelf.follow(it) } }
                launch { walkie.dictating.collectLatest(::showSpeaking) }
                launch { walkie.dictated.filterNotNull().collect { (how, end) -> walkie.dictated.value = null; spoken(how, end) } }
                launch { combine(walkie.unsaved, walkie.dictating) { _, _ -> }.collect { takeBack() } }
                // A screen that goes dark shuts the vault, in the middle of a word.
                launch { combine(walkie.dictating, walkie.keptPlaying) { spoken, played -> spoken != null || played != null }.distinctUntilChanged().collect(::keepScreenOn) }
                launch { walkie.bringing.collect(::showBringing) }
                launch { walkie.brought.filterNotNull().collect { whenOpen { sayBrought(it) } } }
                launch { walkie.takenOut.filterNotNull().collect { walkie.takenOut.value = null; toast(when (it) { Walkie.TakenOut.SAVED -> R.string.wk_vault_taken; Walkie.TakenOut.STOPPED -> R.string.wk_vault_take_stopped; Walkie.TakenOut.FAILED -> R.string.wk_file_not_saved }) } }
            }
        }
    }

    /** Made anew only when nothing is being written, spoken or looked at. */
    override val busy get() = super.busy || asking != 0L || page != null || lookingAt || walkie.dictating.value != null || walkie.keptPlaying.value != null

    /** Whatever takes it off the screen closes it: what was written and spoken so far is kept. */
    override fun onStop() {
        if (::views.isInitialized) {
            // Also when Android makes it anew, as after a change of the phone's writing size.
            keepWords()
            walkie.stopVideo()
            if (!isChangingConfigurations) {
                walkie.stopDictating()
                walkie.stopKept()
                // Android's own question lies in front of it. Until that is answered nothing here is to be seen.
                if (asking != 0L) views.root.visibility = View.INVISIBLE else {
                    Guard.vaultLeft(opening)
                    finish()
                }
            }
        }
        super.onStop()
    }

    /** Asked for twice, and it is this one again. */
    private var opening = 0
    override fun onNewIntent(intent: Intent) { super.onNewIntent(intent); opening = Guard.opening }

    /** An answer comes before this, so by now there is none to wait for. */
    override fun onResume() {
        if (!Guard.vaultOpen) finish()
        super.onResume()
    }

    override fun onDestroy() {
        if (isFinishing && asking != 0L) Guard.vaultLost(asking)
        super.onDestroy()
    }

    private val back = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
            if (page != null) closePage() else if (picks.on) picks.end() else turnTo(Tab.BEESWAX)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (::views.isInitialized) { tabs.fit(); fit() }
    }

    /** On a phone that lies on its side the list would be a strip: there the filters go beside the title, and the words beside their pictures. */
    private fun fit() {
        val low = isLow
        // In half a split screen it is low and narrow: no room beside the pictures.
        val beside = low && resources.configuration.screenWidthDp >= 480
        val dp = resources.displayMetrics.density
        fun px(size: Int) = (size * dp).toInt()
        val bar = views.wkFilterBar
        val into = if (low) views.wkHeader else views.wkAll
        views.wkHeader.minimumHeight = px(if (low) 48 else 60)
        if (bar.parent !== into) {
            (bar.parent as ViewGroup).removeView(bar)
            if (low) into.addView(bar, into.indexOfChild(views.wkInfo), LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
            else into.addView(bar, into.indexOfChild(views.wkHeader) + 1, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
            bar.setPadding(bar.paddingLeft, px(if (low) 0 else 8), bar.paddingRight, px(if (low) 0 else 8))
            views.wkTitle.layoutParams = LinearLayout.LayoutParams(if (low) ViewGroup.LayoutParams.WRAP_CONTENT else 0, ViewGroup.LayoutParams.WRAP_CONTENT, if (low) 0f else 1f).apply { marginStart = px(10) }
        }
        views.wkMake.setPadding(px(16), px(if (low) 4 else 12), px(16), px(if (low) 4 else 12))
        for (button in listOf(views.wkSpeak, views.wkWrite, views.wkAdd)) {
            button.orientation = if (beside) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
            button.minimumHeight = px(if (low) 48 else 68)
            button.setPadding(px(6), px(if (low) 2 else 8), px(6), px(if (low) 2 else 8))
            button.getChildAt(1).run { layoutParams = (layoutParams as LinearLayout.LayoutParams).apply { topMargin = px(if (beside) 0 else 4); marginStart = px(if (beside) 8 else 0) } }
        }
    }

    /** Only back, to Messages: that is another screen, so what is here gives way a little and does not follow all the way. */
    private fun slide() {
        views.root.can = { way -> way < 0 && Choices.slides(this) && !busy && !picks.on }
        views.root.moved = { views.wkAll.translationX = it / 4 }
        views.root.ends = { way ->
            views.wkAll.animate().translationX(0f).setDuration(SLIDE_MS)
            if (way != 0) turnTo(Tab.MESSAGES)
        }
    }

    /** Going to another tab leaves the vault, and so closes it. */
    private fun turnTo(which: Tab) {
        if (which != Tab.VAULT) startActivity(WalkieActivity.turnTo(this, which))
    }

    private fun explain() {
        AlertDialog.Builder(this).setTitle(R.string.wk_vault)
            .setMessage(getString(R.string.wk_vault_about) + "\n\n" + getString(if (Guard.canAsk(this)) R.string.wk_vault_about_lock else R.string.wk_vault_about_no_lock))
            .setPositiveButton(R.string.wk_ok, null)
            .create().showCovered(this)
    }

    // ---- what is in it ----

    private fun choose(which: Filter) {
        filter = which
        show()
        views.wkFilterBar.toMiddle(filters.getValue(which).root)
    }

    private fun show() {
        for ((which, button) in filters) {
            val on = which == filter
            button.root.isSelected = on
            button.wkFilterName.setTextColor(getColor(if (on) R.color.wk_ink else R.color.wk_text))
            button.wkFilterIcon.imageTintList = ColorStateList.valueOf(getColor(if (on) R.color.wk_ink else R.color.wk_gold))
        }
        // Not opened yet: for a moment there is nothing to say.
        val some = all ?: return
        val shown = some.filter(filter.takes)
        if (picks.on) shown.mapTo(HashSet()) { it.id }.let { there -> picks.keepOnly { it in there } }
        shelf.show(shown)
        views.wkNoneAll.isVisible = shelf.count == 0
        views.wkNone.setText(if (some.isEmpty()) R.string.wk_vault_none else R.string.wk_vault_none_kind)
    }

    private inner class Shelf : BaseAdapter() {
        private var kept = emptyList<Kept>()
        private var playing: NotePlayer.Playing? = null
        private val again: () -> Unit = { notifyDataSetChanged() }

        fun show(now: List<Kept>) { if (now != kept) { kept = now; notifyDataSetChanged() } }

        /** Twenty times a second, so only what moves is touched. */
        fun follow(now: NotePlayer.Playing?) {
            playing = now
            if (views.wkKept.isLayoutRequested) return
            for (at in 0 until views.wkKept.childCount) {
                val row = views.wkKept.getChildAt(at).tag as? WkKeptBinding ?: continue
                kept.getOrNull(views.wkKept.firstVisiblePosition + at)?.let { showPlaying(row, it) }
            }
        }

        override fun getCount() = kept.size
        override fun getItem(at: Int) = kept[at]
        override fun getItemId(at: Int) = at.toLong()
        override fun areAllItemsEnabled() = false
        // With a keyboard a list only goes to what can be chosen. A finger, or a screen reader, is to press what is in the row.
        override fun isEnabled(position: Int) = !views.wkKept.isInTouchMode

        override fun getView(at: Int, old: View?, parent: ViewGroup): View {
            val row = old?.tag as? WkKeptBinding ?: WkKeptBinding.inflate(layoutInflater, parent, false).also {
                it.root.tag = it
                it.wkStill.outlineProvider = ViewOutlineProvider.BACKGROUND
                it.wkStill.clipToOutline = true
            }
            val one = kept[at]
            val note = one.note
            row.wkKind.setImageResource(
                when (one.kind) {
                    Kind.VOICE -> R.drawable.wk_ic_mic
                    Kind.VIDEO -> R.drawable.wk_ic_video
                    Kind.PHOTO -> R.drawable.wk_ic_photo
                    Kind.FILE -> R.drawable.wk_ic_file
                    else -> if (one.own) R.drawable.wk_ic_compose else R.drawable.wk_ic_messages
                },
            )
            row.wkWhose.text = getString(R.string.wk_vault_line, whose(one), whenSaid(note.at))

            row.wkText.isVisible = note.text
            row.wkText.text = one.text.takeIf { note.text }
            row.wkVoice.isVisible = one.kind == Kind.VOICE
            if (one.kind == Kind.VOICE) {
                row.wkWave.bars = barsFrom(one.wave)
                row.wkLength.text = clockOf(note.durationMs)
                row.wkPlay.setOnClickListener { play(one) }
                showPlaying(row, one)
            }
            row.wkFile.isVisible = note.file
            if (note.file) {
                row.wkFileName.text = note.name
                row.wkFileSize.text = Formatter.formatShortFileSize(this@VaultActivity, note.size)
            }
            // Nothing of a file from somebody else is looked into before it is opened.
            // Nor is there a black field for a picture that this phone cannot show.
            val still = note.photo || note.video || shown(one) && note.mine && (!stills.has(note) || stills.of(note, again).width > 1)
            row.wkStill.isVisible = still
            if (!still) row.wkImage.setImageBitmap(null) else {
                // As in the conversation: nothing of a video of theirs is touched before it is opened.
                row.wkImage.setImageBitmap(if (!note.video || note.heard) stills.of(note, again) else null)
                row.wkFilm.isVisible = note.video
                row.wkFilmLength.isVisible = note.video
                row.wkFilmLength.text = clockOf(note.durationMs)
                row.wkStill.contentDescription = getString(if (note.video) R.string.wk_note_play else R.string.wk_photo_open)
                row.wkStill.setOnClickListener { if (note.video) play(one) else openPhoto(one.id) }
            }
            if (note.text || note.file) row.wkCard.setOnClickListener { if (note.file) openFile(one) else read(one) } else { row.wkCard.setOnClickListener(null); row.wkCard.isClickable = false }
            row.wkMore.setOnClickListener { choices(row.wkMore, one) }
            for (part in listOf(row.wkCard, row.wkStill, row.wkPlay)) part.setOnLongClickListener { picks.pick(one.id); true }
            row.wkMore.visibility = if (picks.on) View.INVISIBLE else View.VISIBLE
            picks.mark(
                row.root, one.id, row.wkCard, listOf(row.wkStill, row.wkPlay), at = row.wkMore,
                words = listOfNotNull(
                    when (one.kind) { Kind.VOICE -> R.string.wk_voice; Kind.VIDEO -> R.string.wk_video; Kind.PHOTO -> R.string.wk_photo; else -> null }?.let(::getString),
                    row.wkWhose.text, one.text.takeIf { note.text }, note.name.takeIf { note.file },
                ).joinToString(", "),
            )
            return row.root
        }

        private fun showPlaying(row: WkKeptBinding, one: Kept) {
            if (one.kind != Kind.VOICE) return
            val part = playing?.takeIf { it.noteId == one.id }?.part
            row.wkWave.part = part ?: 0f
            row.wkPlay.setImageResource(if (part != null) R.drawable.wk_stop_round else R.drawable.wk_play_round)
            row.wkPlay.contentDescription = getString(if (part != null) R.string.wk_note_stop else R.string.wk_note_play)
        }
    }

    private fun whose(one: Kept) = when {
        !one.own -> getString(if (one.note.mine) R.string.wk_vault_to else R.string.wk_vault_from, one.with)
        one.kind == Kind.TEXT -> getString(R.string.wk_vault_written)
        one.kind == Kind.FILE -> getString(R.string.wk_file)
        else -> getString(R.string.wk_vault_speak)
    }

    private fun whenSaid(at: Long): String = DateUtils.formatDateTime(
        this, at, DateUtils.FORMAT_SHOW_TIME or if (DateUtils.isToday(at)) 0 else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_ABBREV_MONTH,
    )

    private fun choices(at: View, one: Kept) = PopupMenu(this, at).run {
        if (one.note.text) {
            menu.add(0, 1, 0, if (one.own) R.string.wk_vault_edit else R.string.wk_vault_open)
            menu.add(0, 2, 1, R.string.wk_copy)
        }
        if (one.note.file) {
            menu.add(0, 4, 0, R.string.wk_vault_open)
            menu.add(0, 5, 1, R.string.wk_vault_take)
        }
        menu.add(0, 3, 2, R.string.wk_vault_delete)
        setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> read(one)
                2 -> copySecretly(one.text)
                4 -> openFile(one)
                5 -> askToTake(one)
                else -> askToDelete { walkie.deleteKept(one.id) }
            }
            true
        }
        show()
    }

    private fun picked() = all.orEmpty().filter { it.id in picks }

    private fun askToDelete(many: Int = 1, delete: () -> Unit) {
        AlertDialog.Builder(this).setTitle(if (many == 1) getString(R.string.wk_vault_delete_title) else resources.getQuantityString(R.plurals.wk_vault_delete_these, many, many))
            .setMessage(if (many == 1) R.string.wk_vault_delete_about else R.string.wk_vault_delete_these_about)
            .setNegativeButton(R.string.wk_cancel, null)
            .setPositiveButton(R.string.wk_vault_delete) { _, _ -> delete() }
            .create().showCovered(this)
            .getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(getColor(R.color.wk_bad))
    }

    private fun play(one: Kept) {
        when (walkie.playKept(one)) {
            Walkie.PlayProblem.IN_A_CALL -> toast(R.string.wk_in_call)
            Walkie.PlayProblem.SOMEBODY_SPEAKING -> toast(R.string.wk_play_speaking)
            null -> Unit
        }
    }

    private var lookingAt = false
    private fun openPhoto(id: String) { walkie.stopKept(); lookingAt = true; photo.show(id) }
    private fun closePhoto() { lookingAt = false; photo.show(null) }

    // ---- files ----

    /** The one that is being taken out, while Android asks where to. */
    private var taking: String? = null
    /** That question of Android's, by what [Guard] calls it, or 0. */
    private var asking = 0L
    override fun onSaveInstanceState(outState: Bundle) { super.onSaveInstanceState(outState); outState.putString(TAKING, taking); outState.putLong(ASKING, asking) }

    private fun chooseFiles() = askAndroid(R.string.wk_file_bad) { toBring.launch(arrayOf("*/*")) }

    private fun askAndroid(ifNot: Int, ask: () -> Unit) {
        walkie.stopKept()
        asking = Guard.vaultWaits()
        runCatching(ask).onFailure { Guard.vaultBack(asking); asking = 0; toast(ifNot) }
    }

    /** What was chosen is seen to in any case; only whoever took too long, or let the phone go dark, has to open the vault again. */
    private fun answered(chosen: Boolean, then: () -> Unit) {
        val open = Guard.vaultBack(asking) && ::views.isInitialized
        asking = 0
        if (chosen) then()
        if (open) views.root.visibility = View.VISIBLE else {
            if (chosen) toast(R.string.wk_vault_bringing_shut)
            finish()
        }
    }

    private fun showBringing(now: Walkie.Bringing?) {
        views.wkBringing.isVisible = now != null
        if (now == null) return
        views.wkBringName.text = getString(if (now.out) R.string.wk_vault_taking else R.string.wk_vault_bringing, now.name)
        views.wkBringPart.isIndeterminate = now.part == null
        now.part?.let { views.wkBringPart.progress = (it * 100).toInt() }
    }

    private var report: AlertDialog? = null

    /**
     * The app leaves the originals alone, so whoever wants them gone is told where they are. It is
     * said again at every opening until somebody has answered it.
     */
    private fun sayBrought(what: Errands) {
        if (walkie.brought.value !== what || isFinishing) return
        report?.dismiss()
        if (what.saved.isNotEmpty()) { if (filter != Filter.FILES) choose(Filter.ALL); views.wkKept.setSelection(0) }
        val n = what.saved.size
        val lines = ArrayList<String>()
        if (n > 0) {
            lines += if (n == 1) getString(R.string.wk_vault_brought_one, what.saved[0]) else resources.getQuantityString(R.plurals.wk_vault_brought, n, n)
            lines += resources.getQuantityString(R.plurals.wk_vault_originals, n)
        }
        fun these(heading: Int, some: List<String>) {
            if (some.isNotEmpty()) lines += (listOf(resources.getQuantityString(heading, some.size)) + some).joinToString("\n")
        }
        these(R.plurals.wk_vault_unsure, what.unsure)
        these(R.plurals.wk_vault_brought_not, what.not.map { (name, why) -> getString(R.string.wk_vault_line, name, getString(reason(why))) })
        these(R.plurals.wk_vault_left, what.left)
        val done = { report = null; walkie.read(what) }
        report = AlertDialog.Builder(this)
            .setTitle(if (n + what.unsure.size > 0) R.string.wk_vault_brought_title else if (what.not.isNotEmpty()) R.string.wk_vault_brought_none else R.string.wk_vault_left_title)
            .setMessage(lines.joinToString("\n\n"))
            .setPositiveButton(R.string.wk_ok) { _, _ -> done() }
            // Not when it goes away with the vault.
            .setOnCancelListener { done() }
            .create().showCovered(this)
    }

    private fun reason(why: String) = when (why) {
        Walkie.Keeping.FULL.name -> R.string.wk_vault_why_full
        Walkie.Keeping.SHUT.name -> R.string.wk_vault_why_shut
        Walkie.Keeping.NOT_KEPT.name -> R.string.wk_vault_not_kept
        Walkie.Keeping.EMPTY.name -> R.string.wk_vault_why_empty
        Walkie.Keeping.STOPPED.name -> R.string.wk_vault_why_stopped
        Walkie.Keeping.CUT_OFF.name -> R.string.wk_vault_why_cut_off
        Walkie.Keeping.TOO_MANY.name -> R.string.wk_vault_why_too_many
        else -> R.string.wk_vault_why_unread
    }

    /** One that is shown here. From somebody else only the plainest kind, as with the photos they send. */
    private fun shown(one: Kept) = one.note.file && one.note.size <= LOOK_MOST && one.mime in (if (one.note.mine) PICTURES else JPEG)

    /** Not on the main thread. */
    private fun pictureIn(id: String, bytes: ByteArray): Bitmap? {
        val note = all?.firstOrNull { it.id == id }?.note ?: return null
        return if (!note.file) Photo.open(bytes, 0) else if (note.mine || Picture.isJpeg(bytes) && !huge(bytes)) Faces.open(bytes) else null
    }

    /** A few bytes can say that they are a picture of any size, and to take it in may need memory for all of that. */
    private fun huge(bytes: ByteArray) = BitmapFactory.Options().run {
        inJustDecodeBounds = true
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, this)
        outWidth.toLong() * outHeight > 100_000_000
    }

    /** The phone cannot show it after all: another app may. */
    private fun noPicture(id: String) { all?.firstOrNull { it.id == id && it.note.file }?.let(::askElsewhere) ?: toast(R.string.wk_photo_bad) }

    private fun openFile(one: Kept) {
        if (shown(one)) return openPhoto(one.id)
        if (one.mime !in PLAIN || one.note.size > READ_MOST) return askElsewhere(one)
        work {
            val text = withContext(Dispatchers.IO) { runCatching { plainText(walkie.keptFile(one.id)) }.getOrNull() }
            // Meanwhile something else may have been begun.
            if (page != null || walkie.dictating.value != null) return@work
            if (text == null) askElsewhere(one) else openPage(one.id, text, one.note.name, mine = false)
        }
    }

    private fun askElsewhere(one: Kept) {
        AlertDialog.Builder(this).setTitle(R.string.wk_vault_elsewhere).setMessage(R.string.wk_vault_elsewhere_about)
            .setNegativeButton(R.string.wk_cancel, null)
            .setPositiveButton(R.string.wk_vault_elsewhere_do) { _, _ -> if (one.mime.startsWith("video/")) warnOfSleep(one) else openElsewhere(one) }
            .create().showCovered(this)
    }

    /**
     * The other app reads the video from this one piece by piece. If Android freezes this one
     * meanwhile, it stops. [LendService] prevents that, but some phones end what runs in the background all the same.
     */
    private fun warnOfSleep(one: Kept) {
        AlertDialog.Builder(this).setTitle(R.string.wk_vault_sleep).setMessage(R.string.wk_vault_sleep_about)
            .setNegativeButton(R.string.wk_cancel, null)
            .setPositiveButton(R.string.wk_vault_sleep_do) { _, _ -> openElsewhere(one) }
            .create().showCovered(this)
    }

    private fun openElsewhere(one: Kept) {
        val uri = walkie.lend(one)
        val open = Intent(Intent.ACTION_VIEW).setDataAndType(uri, one.mime)
            // On a card of its own and not on that of this app, where it would come up in front of the lock.
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_MULTIPLE_TASK or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
        open.clipData = ClipData.newRawUri(null, uri)
        runCatching { startActivity(Intent.createChooser(open, null)) }.onFailure { toast(R.string.wk_file_bad) }
    }

    private fun askToTake(one: Kept) {
        AlertDialog.Builder(this).setTitle(R.string.wk_vault_take_title).setMessage(R.string.wk_vault_take_about)
            .setNegativeButton(R.string.wk_cancel, null)
            .setPositiveButton(R.string.wk_vault_take_do) { _, _ ->
                taking = one.id
                askAndroid(R.string.wk_file_not_saved) { takeTo.launch(one.note.name to one.mime) }
            }
            .create().showCovered(this)
    }

    // ---- written ----

    /** What is open to be read or written. [id] is null for a new one. */
    private class Page(val id: String?, val was: String, val mine: Boolean)
    private var page: Page? = null

    private fun read(one: Kept) = openPage(one.id, one.text, whose(one), mine = one.own)

    private fun openPage(id: String?, text: String, title: String = getString(R.string.wk_vault_written), mine: Boolean = true, unsaved: Boolean = false) {
        if (walkie.dictating.value != null) return
        walkie.stopKept()
        // One that comes back unsaved waits for its turn, so this is only ever a note that was left open.
        keepWords()
        page = Page(id, if (unsaved) "" else text, mine)
        views.wkPageTitle.text = title
        views.wkPageDone.isVisible = mine
        // What is only read is no business of the keyboard's. This leaves the lines as they are.
        views.wkWords.setRawInputType(if (mine) WRITING else InputType.TYPE_NULL)
        keyboard.restartInput(views.wkWords)
        // A file that is only read may be longer.
        views.wkWords.filters = if (mine) arrayOf(InputFilter.LengthFilter(Vault.TEXT_MOST)) else emptyArray()
        views.wkWords.setText(text)
        // Somebody else's words are read, not changed. Switched off altogether they could not be scrolled.
        if (!mine) views.wkWords.filters = arrayOf(InputFilter { _, _, _, was, from, to -> was.subSequence(from, to) })
        views.wkWords.showSoftInputOnFocus = mine
        views.wkWords.isCursorVisible = mine
        views.wkWords.setSelection(if (mine) views.wkWords.length() else 0)
        views.wkPage.isVisible = true
        // A screen reader is not to go on reading what lies under it.
        views.wkAll.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        views.wkWords.requestFocus()
        // Nor is a keyboard to go there.
        views.wkAll.descendantFocusability = ViewGroup.FOCUS_BLOCK_DESCENDANTS
        if (id == null && mine) {
            views.wkWords.post { keyboard.showSoftInput(views.wkWords, 0) }
        }
    }

    private val keyboard get() = getSystemService(InputMethodManager::class.java)

    private fun closePage() {
        if (page?.id != null && page?.mine == true && views.wkWords.text.isBlank()) toast(R.string.wk_vault_blank)
        keepWords()
        shutPage()
    }

    /** Only if there is something new to keep. What cannot be saved comes back by itself: see [Walkie.unsaved]. */
    private fun keepWords() {
        val now = page?.takeIf { it.mine } ?: return
        val text = views.wkWords.text.toString().trimEnd()
        if (text.isNotBlank() && text != now.was) walkie.writeNote(now.id, text)
        page = null
    }

    private fun shutPage() {
        page = null
        keyboard.hideSoftInputFromWindow(views.root.windowToken, 0)
        views.wkAll.descendantFocusability = ViewGroup.FOCUS_BEFORE_DESCENDANTS
        views.wkPage.isVisible = false
        views.wkWords.filters = emptyArray()
        views.wkWords.text.clear()
        views.wkAll.importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        takeBack()
    }

    /** Words that could not be saved, one note at a time, once nothing else is being written or spoken. */
    private fun takeBack() {
        if (page != null || walkie.dictating.value != null) return
        val back = walkie.unsaved.value.firstOrNull() ?: return
        walkie.unsaved.update { it - back }
        openPage(back.id, back.text, unsaved = true)
        sayWhy(back.why)
    }

    private fun sayWhy(why: Walkie.Keeping) {
        toast(
            when (why) {
                Walkie.Keeping.SAVED -> return
                Walkie.Keeping.FULL -> R.string.wk_not_saved
                Walkie.Keeping.NOT_KEPT -> R.string.wk_vault_not_kept
                else -> R.string.wk_vault_not_now
            },
        )
    }

    // ---- spoken ----

    private fun speak() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return microphone.launch(Manifest.permission.RECORD_AUDIO)
        }
        if (!walkie.roomInVault()) return toast(R.string.wk_not_saved)
        when (walkie.dictate()) {
            Walkie.PlayProblem.IN_A_CALL -> toast(R.string.wk_in_call)
            Walkie.PlayProblem.SOMEBODY_SPEAKING -> toast(R.string.wk_play_speaking)
            null -> Unit
        }
    }

    private fun noMicrophone() {
        if (shouldShowRequestPermissionRationale(Manifest.permission.RECORD_AUDIO)) return toast(R.string.wk_vault_need_mic)
        // Refused for good: Android does not ask again, so this leads to where it can be allowed.
        AlertDialog.Builder(this).setMessage(R.string.wk_vault_need_mic)
            .setNegativeButton(R.string.wk_cancel, null)
            .setPositiveButton(R.string.wk_open_settings) { _, _ ->
                runCatching { startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:$packageName"))) }
            }
            .create().showCovered(this)
    }

    /** [since] is null when none is being spoken. */
    private suspend fun showSpeaking(since: Long?) {
        views.wkMake.isVisible = since == null
        views.wkSpeaking.isVisible = since != null
        // It ended by itself, so there is nothing left to throw away.
        if (since == null) { dropping?.dismiss(); dropping = null; return }
        var turn = 0
        val levels = ArrayDeque(List(Wave.BARS) { 0f })
        while (true) {
            levels.removeFirst()
            levels.addLast(walkie.level.value)
            views.wkLevel.bars = levels.toFloatArray()
            val now = clockOf(SystemClock.elapsedRealtime() - since)
            if (views.wkSince.text.toString() != now) views.wkSince.text = now
            // Answered on a watch or in a small window, a call does not take this off the screen.
            if (++turn % 7 == 0 && walkie.inCall) walkie.stopDictating()
            delay(70)
        }
    }

    private fun keepScreenOn(on: Boolean) =
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

    private var dropping: AlertDialog? = null

    private fun askToDrop() {
        val since = walkie.dictating.value ?: return
        // So short that it can as well be said again.
        if (SystemClock.elapsedRealtime() - since < 3_000) return walkie.stopDictating(keep = false)
        dropping = AlertDialog.Builder(this).setTitle(R.string.wk_vault_drop_title).setMessage(R.string.wk_vault_delete_about)
            .setNegativeButton(R.string.wk_vault_drop_not, null)
            .setPositiveButton(R.string.wk_vault_drop_do) { _, _ -> walkie.stopDictating(keep = false) }
            .create().showCovered(this)
        dropping?.getButton(AlertDialog.BUTTON_POSITIVE)?.setTextColor(getColor(R.color.wk_bad))
    }

    private fun spoken(how: Walkie.Keeping, end: MicEnd) {
        when {
            how == Walkie.Keeping.FULL || how == Walkie.Keeping.SHUT || how == Walkie.Keeping.NOT_KEPT -> sayWhy(how)
            end == MicEnd.MIC_FAILED -> toast(R.string.wk_cut_mic)
            end == MicEnd.MINUTE_UP -> toast(R.string.wk_vault_time_up)
            how == Walkie.Keeping.SAVED -> { if (filter != Filter.VOICE) choose(Filter.ALL); views.wkKept.setSelection(0) }
        }
    }

    private companion object {
        const val TAKING = "taking"
        const val ASKING = "asking"
        /** As in the layout. Without suggestions no spell checker gets to read it. */
        const val WRITING = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE or InputType.TYPE_TEXT_FLAG_CAP_SENTENCES or InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        /** In memory whole while they are being opened. Larger ones go to another app. */
        const val LOOK_MOST = 40L shl 20
        const val READ_MOST = 200L shl 10
        val JPEG = setOf("image/jpeg")
        val PICTURES = JPEG + setOf("image/png", "image/webp", "image/gif", "image/bmp", "image/x-ms-bmp", "image/heic", "image/heif", "image/avif")
        val PLAIN = setOf("text/plain", "text/csv", "text/comma-separated-values", "text/markdown")
    }
}
