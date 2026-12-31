package dev.quantumfox.walkie.ui

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.Ringtone
import android.media.RingtoneManager
import android.net.Uri
import android.os.Bundle
import android.text.SpannableString
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.text.style.RelativeSizeSpan
import android.widget.TextView
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import dev.quantumfox.walkie.Choices
import dev.quantumfox.walkie.Choices.BurnAfter
import dev.quantumfox.walkie.Choices.Look
import dev.quantumfox.walkie.Choices.TextSize
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.Ringer
import dev.quantumfox.walkie.core.Quality
import dev.quantumfox.walkie.databinding.WkSettingBinding
import dev.quantumfox.walkie.databinding.WkSettingsPageBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * One page of the settings. A row says what is set and changes it when tapped; what it does stands behind its i,
 * and opens under the row.
 */
class SettingsPageActivity : WalkieScreen() {
    internal enum class Page(@StringRes val title: Int) {
        PRIVACY(R.string.wk_settings_private), LOOK(R.string.wk_settings_look), SOUND(R.string.wk_settings_sound)
    }

    private lateinit var views: WkSettingsPageBinding
    /** The rows whose explanation is open, by the name of their title. */
    private val open = mutableSetOf<String>()
    /** Each puts into its row what is set now. */
    private val rows = ArrayList<() -> Unit>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        views = WkSettingsPageBinding.inflate(layoutInflater)
        setContentView(views.root)
        views.root.background = Honeycomb(this)
        views.root.padForSystemBars {}
        views.wkBack.setOnClickListener { finish() }
        savedInstanceState?.getStringArray(OPEN)?.let(open::addAll)
        val page = Page.entries.getOrElse(intent.getIntExtra(PAGE, 0)) { Page.PRIVACY }
        views.wkTitle.setText(page.title)
        when (page) {
            Page.PRIVACY -> addPrivacy()
            Page.LOOK -> addLook()
            Page.SOUND -> addSound()
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putStringArray(OPEN, open.toTypedArray())
    }

    /** Something may have been changed in the phone's own settings meanwhile. */
    override fun onStart() { super.onStart(); show() }

    override fun onStop() { hush(); super.onStop() }

    private fun show() = rows.forEach { it() }

    private fun addPrivacy() {
        addSwitch(R.drawable.wk_ic_lock, R.string.wk_lock, R.string.wk_lock_short, { getString(R.string.wk_lock_about) }, { Guard.lockOn(this) }, ::changeLock)
        addSwitch(R.drawable.wk_ic_screenshot, R.string.wk_no_pictures, R.string.wk_no_pictures_short, { getString(R.string.wk_no_pictures_about) }, { Guard.picturesBlocked(this) }) {
            Guard.blockPictures(this, !Guard.picturesBlocked(this))
            Guard.protect(this)
            show()
        }
        if (Guard.soundCanBeBlocked) {
            addSwitch(R.drawable.wk_ic_speaker_off, R.string.wk_no_sound, R.string.wk_no_sound_short, { getString(R.string.wk_no_sound_about) }, { Guard.soundBlocked(this) }) {
                Guard.blockSound(this, !Guard.soundBlocked(this)); show()
            }
        }
        addChoice(R.drawable.wk_ic_burn, R.string.wk_burn_after, { withGroups(R.string.wk_burn_after_about, "\n\n", R.string.wk_group_burn_after_about) }, { getString(wordsFor(Choices.burnAfter(this))) }) {
            choose(R.string.wk_burn_after, BurnAfter.entries, Choices.burnAfter(this), { getString(wordsFor(it)) }, ::burnAfter)
        }
    }

    private fun addLook() {
        addChoice(R.drawable.wk_ic_theme, R.string.wk_look, { getString(R.string.wk_look_about) }, { getString(wordsFor(Choices.look(this))) }) {
            choose(R.string.wk_look, Look.entries, Choices.look(this), { getString(wordsFor(it)) }) { Choices.setLook(this, it); show(); keepUp() }
        }
        addChoice(R.drawable.wk_ic_text_size, R.string.wk_text_size, { getString(R.string.wk_text_size_about) }, { getString(wordsFor(Choices.textSize(this))) }) {
            val now = Choices.textSize(this)
            // Each as large as it would be.
            choose(R.string.wk_text_size, TextSize.entries, now, { words(getString(wordsFor(it)), RelativeSizeSpan(it.times / now.times)) }) {
                Choices.setTextSize(this, it); show(); keepUp()
            }
        }
        addSwitch(R.drawable.wk_ic_slide, R.string.wk_slide, R.string.wk_slide_short, { getString(R.string.wk_slide_about) }, { Choices.slides(this) }) {
            Choices.setSlides(this, !Choices.slides(this)); show()
        }
    }

    private fun addSound() {
        val ring = add(R.drawable.wk_ic_ring, R.string.wk_sound, { getString(R.string.wk_sound_about) }, ::chooseSound)
        ring.wkNow.showGold()
        rows += { showSound(ring) }
        addSwitch(R.drawable.wk_ic_messages, R.string.wk_missed, R.string.wk_missed_short, { withGroups(R.string.wk_missed_about, " ", R.string.wk_group_missed_about) }, { Choices.missedSound(this) }) {
            Choices.setMissedSound(this, !Choices.missedSound(this)); show()
        }
        addSwitch(R.drawable.wk_ic_video, R.string.wk_live, R.string.wk_live_short, { getString(R.string.wk_live_about) }, { Choices.liveVideo(this) }) {
            Choices.setLiveVideo(this, !Choices.liveVideo(this)); show()
        }
        addChoice(R.drawable.wk_ic_mic, R.string.wk_start_quality, { getString(R.string.wk_start_quality_about) }, { getString(wordsFor(Choices.startQuality(this)).first) }) {
            choose(R.string.wk_start_quality, Quality.entries, Choices.startQuality(this), { quality ->
                val (name, about) = wordsFor(quality)
                SpannableStringBuilder(getString(name)).append("\n").append(words(getString(about), RelativeSizeSpan(.8f), ForegroundColorSpan(getColor(R.color.wk_text_quiet))))
            }) { Choices.setStartQuality(this, it); show() }
        }
    }

    // ---- the rows ----

    private fun add(@DrawableRes icon: Int, @StringRes title: Int, about: () -> String, tapped: () -> Unit): WkSettingBinding {
        val row = WkSettingBinding.inflate(layoutInflater, views.wkRows, true)
        val name = resources.getResourceEntryName(title)
        row.wkLine.isVisible = views.wkRows.childCount > 1
        row.wkIcon.setImageResource(icon)
        // Large words on a narrow screen need its room.
        row.wkIcon.isVisible = resources.configuration.run { screenWidthDp - 219 >= 92 * fontScale }
        row.wkTitle.setText(title)
        // Not gone but unseen, here and below: it keeps its width.
        row.wkSwitch.isInvisible = true
        row.wkBar.setOnClickListener { tapped() }
        row.wkAbout.isVisible = name in open
        row.wkInfo.contentDescription = getString(R.string.wk_settings_info, getString(title))
        row.wkInfo.setOnClickListener {
            if (!open.remove(name)) open += name
            row.wkAbout.text = about()
            row.wkAbout.isVisible = name in open
        }
        rows += { row.wkAbout.text = about() }
        return row
    }

    private fun addSwitch(@DrawableRes icon: Int, @StringRes title: Int, @StringRes short: Int, about: () -> String, on: () -> Boolean, tapped: () -> Unit) {
        val row = add(icon, title, about, tapped)
        row.wkNow.setText(short)
        row.wkSwitch.isInvisible = false
        row.wkGo.isInvisible = true
        rows += { row.wkBar.saySwitch(row.wkSwitch, on()) }
    }

    private fun addChoice(@DrawableRes icon: Int, @StringRes title: Int, about: () -> String, now: () -> String, tapped: () -> Unit) {
        val row = add(icon, title, about, tapped)
        row.wkNow.showGold()
        rows += { row.wkNow.text = now() }
    }

    /** What is chosen, where a switch has only its few words. */
    private fun TextView.showGold() {
        setTextColor(getColor(R.color.wk_gold))
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    /** What is different in groups is said only to somebody who has one. After a start they are read a moment later. */
    private fun withGroups(@StringRes about: Int, between: String, @StringRes inGroups: Int) =
        if (walkie.groups.records.value.groups.isEmpty()) getString(about) else getString(about) + between + getString(inGroups)

    private fun words(text: String, vararg looks: Any) = SpannableString(text).apply { looks.forEach { setSpan(it, 0, length, 0) } }

    private fun <T> choose(title: Int, all: List<T>, now: T, words: (T) -> CharSequence, chosen: (T) -> Unit) {
        AlertDialog.Builder(this).setTitle(title)
            .setSingleChoiceItems(all.map(words).toTypedArray(), all.indexOf(now)) { question, at -> question.dismiss(); if (all[at] != now) chosen(all[at]) }
            .setNegativeButton(R.string.wk_cancel, null)
            .create().showCovered(this)
            .listView.apply { divider = null; dividerHeight = (8 * resources.displayMetrics.density).toInt() }
    }

    // ---- notes that burn ----

    /** What would go this very minute is asked about first: nothing brings it back. */
    private fun burnAfter(after: BurnAfter) {
        // Not opened yet, so nobody can say how many would go.
        if (after != BurnAfter.NEVER && !walkie.notes.opened) return toast(R.string.wk_burn_after_shut)
        val now = if (after == BurnAfter.NEVER) 0 else walkie.notes.due(after.ms).size
        if (now == 0) return setBurnAfter(after)
        AlertDialog.Builder(this).setTitle(resources.getQuantityString(R.plurals.wk_burn_after_now, now, now)).setMessage(R.string.wk_burn_after_now_about)
            .setNegativeButton(R.string.wk_cancel, null)
            .setPositiveButton(R.string.wk_burn_after_do) { _, _ -> setBurnAfter(after) }
            .create().showCovered(this)
            .getButton(AlertDialog.BUTTON_POSITIVE).setTextColor(getColor(R.color.wk_bad))
    }

    private fun setBurnAfter(after: BurnAfter) {
        Choices.setBurnAfter(this, after)
        walkie.burnDue()
        show()
    }

    // ---- the ring ----

    private var trying: Ringtone? = null
    private fun hush() { trying?.stop(); trying = null }

    private var listing: Job? = null

    /** The list takes a moment, in which it may be tapped again. */
    private fun chooseSound() {
        if (listing?.isActive == true) return
        listing = lifecycleScope.launch {
            val all = withContext(Dispatchers.IO) { walkie.ringer.sounds() }
            whenOpen { askForSound(all) }
        }
    }

    private fun askForSound(all: List<Ringer.Sound>) {
        val now = walkie.ringer.sound()
        val uris = listOf<Uri?>(null) + all.map { it.uri }
        var at = uris.indexOf(now)
        AlertDialog.Builder(this).setTitle(R.string.wk_sound)
            .setSingleChoiceItems((listOf(getString(R.string.wk_sound_own)) + all.map { it.name }).toTypedArray(), at) { _, which -> at = which; tryOut(uris[which]) }
            .setNegativeButton(R.string.wk_cancel, null)
            .setPositiveButton(R.string.wk_sound_use) { _, _ ->
                if (at >= 0 && uris[at] != now) walkie.ringer.use(uris[at])
                if (walkie.ringer.lost()) toast(R.string.wk_sound_reset)
                show()
            }
            .setOnDismissListener { hush() }
            .create().showCovered(this)
        if (getSystemService(AudioManager::class.java).ringerMode != AudioManager.RINGER_MODE_NORMAL) toast(R.string.wk_sound_silent)
    }

    /** As it will ring, and as loud. */
    private fun tryOut(sound: Uri?) {
        hush()
        trying = runCatching { RingtoneManager.getRingtone(this, sound ?: walkie.ringer.own) }.getOrNull()?.also {
            it.audioAttributes = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_NOTIFICATION_RINGTONE).build()
            it.play()
        }
    }

    private var naming: Job? = null

    private fun showSound(row: WkSettingBinding) {
        naming?.cancel()
        val now = walkie.ringer.sound()
        when {
            walkie.ringer.off -> row.wkNow.setText(R.string.wk_sound_off)
            now == null -> row.wkNow.setText(R.string.wk_sound_own)
            now == Uri.EMPTY -> row.wkNow.setText(R.string.wk_sound_none)
            else -> naming = lifecycleScope.launch {
                row.wkNow.text = withContext(Dispatchers.IO) { walkie.ringer.sounds().firstOrNull { it.uri == now }?.name } ?: getString(R.string.wk_sound_other)
            }
        }
    }

    // ---- the lock ----

    /** Only the phone's owner may turn it on or off, and turning it on shows that it will open again. */
    private fun changeLock() {
        if (!Guard.canAsk(this)) {
            // Without a screen lock there is nothing to ask for, nor anything to keep it on for.
            if (Guard.lockOn(this)) { Guard.setLock(this, false); show() } else toast(R.string.wk_lock_none)
            return
        }
        prove {
            Guard.setLock(this, !Guard.lockOn(this))
            Guard.protect(this)
            show()
        }
    }

    internal companion object {
        private const val PAGE = "page"
        private const val OPEN = "open"
        fun intent(context: Context, page: Page): Intent = Intent(context, SettingsPageActivity::class.java).putExtra(PAGE, page.ordinal)
    }
}

internal fun wordsFor(after: BurnAfter) = when (after) {
    BurnAfter.NEVER -> R.string.wk_burn_after_never
    BurnAfter.HOUR -> R.string.wk_burn_after_hour
    BurnAfter.DAY -> R.string.wk_burn_after_day
    BurnAfter.WEEK -> R.string.wk_burn_after_week
    BurnAfter.MONTH -> R.string.wk_burn_after_month
}

internal fun wordsFor(look: Look) = when (look) {
    Look.DARK -> R.string.wk_look_dark
    Look.LIGHT -> R.string.wk_look_light
    Look.PHONE -> R.string.wk_look_phone
}

internal fun wordsFor(size: TextSize) = when (size) {
    TextSize.SMALL -> R.string.wk_text_small
    TextSize.NORMAL -> R.string.wk_text_normal
    TextSize.LARGE -> R.string.wk_text_large
    TextSize.LARGEST -> R.string.wk_text_largest
}
