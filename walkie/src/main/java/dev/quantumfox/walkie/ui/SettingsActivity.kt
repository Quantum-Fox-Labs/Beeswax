package dev.quantumfox.walkie.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import dev.quantumfox.walkie.Choices
import dev.quantumfox.walkie.Choices.BurnAfter
import dev.quantumfox.walkie.Choices.TextSize
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.databinding.WkSettingsBinding
import dev.quantumfox.walkie.databinding.WkSettingsCardBinding
import dev.quantumfox.walkie.ui.SettingsPageActivity.Page
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Behind the three dots on the first page: how private Beeswax is set, and the way to the rest, each with what
 * is set there in a few words. What can be changed is on the pages behind it: see [SettingsPageActivity].
 */
class SettingsActivity : WalkieScreen() {
    private lateinit var views: WkSettingsBinding

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        views = WkSettingsBinding.inflate(layoutInflater)
        setContentView(views.root)
        views.root.background = Honeycomb(this)
        views.root.padForSystemBars {}
        views.wkBack.setOnClickListener { finish() }
        views.wkPrivacy.background = GoldCard(this)
        views.wkPrivacy.setOnClickListener { open(Page.PRIVACY) }
        views.wkHelp.lead(R.drawable.wk_ic_help, R.string.wk_help) { open(HelpActivity::class.java) }
        views.wkHelp.wkNow.setText(R.string.wk_help_about)
        views.wkLook.lead(R.drawable.wk_ic_look, R.string.wk_settings_look) { open(Page.LOOK) }
        views.wkSound.lead(R.drawable.wk_ic_speaker, R.string.wk_settings_sound) { open(Page.SOUND) }
        views.wkAbout.lead(R.drawable.wk_ic_info, R.string.wk_settings_about) { open(LicencesActivity::class.java) }
        views.wkAbout.wkNow.setText(R.string.wk_licences)
    }

    /** It may have been changed on the page behind this one, or in the phone's own settings. */
    override fun onStart() { super.onStart(); show() }

    private fun WkSettingsCardBinding.lead(@DrawableRes icon: Int, @StringRes title: Int, go: () -> Unit) {
        wkIcon.setImageResource(icon)
        wkTitle.setText(title)
        wkCard.setOnClickListener { go() }
    }

    private fun open(page: Page) = startActivity(SettingsPageActivity.intent(this, page))
    private fun open(screen: Class<out Activity>) = startActivity(Intent(this, screen))

    private fun show() {
        views.wkSayLock.setText(when {
            !Guard.lockOn(this) -> R.string.wk_say_lock_off
            // Such a phone is not asked, so it must not look as if it were locked.
            !Guard.canAsk(this) -> R.string.wk_say_lock_none
            else -> R.string.wk_say_lock_on
        })
        views.wkSayPictures.setText(if (Guard.picturesBlocked(this)) R.string.wk_say_pictures_on else R.string.wk_say_pictures_off)
        views.wkSaySound.isVisible = Guard.soundCanBeBlocked
        views.wkSaySound.setText(if (Guard.soundBlocked(this)) R.string.wk_say_sound_on else R.string.wk_say_sound_off)
        views.wkSayBurn.setText(when (Choices.burnAfter(this)) {
            BurnAfter.NEVER -> R.string.wk_say_burn_never
            BurnAfter.HOUR -> R.string.wk_say_burn_hour
            BurnAfter.DAY -> R.string.wk_say_burn_day
            BurnAfter.WEEK -> R.string.wk_say_burn_week
            BurnAfter.MONTH -> R.string.wk_say_burn_month
        })
        views.wkLook.wkNow.text = getString(when (Choices.textSize(this)) {
            TextSize.SMALL -> R.string.wk_say_text_small
            TextSize.NORMAL -> R.string.wk_say_text_normal
            TextSize.LARGE -> R.string.wk_say_text_large
            TextSize.LARGEST -> R.string.wk_say_text_largest
        }, getString(wordsFor(Choices.look(this))))
        showSound()
    }

    private var naming: Job? = null

    private fun showSound() {
        fun say(ring: String) { views.wkSound.wkNow.text = getString(if (Choices.liveVideo(this)) R.string.wk_say_live_on else R.string.wk_say_live_off, ring) }
        naming?.cancel()
        val now = walkie.ringer.sound()
        when {
            walkie.ringer.off -> say(getString(R.string.wk_say_ring_off))
            now == null -> say(getString(R.string.wk_sound_own))
            now == Uri.EMPTY -> say(getString(R.string.wk_say_ring_none))
            // Looking up its name takes a moment.
            else -> naming = lifecycleScope.launch {
                say(withContext(Dispatchers.IO) { walkie.ringer.sounds().firstOrNull { it.uri == now }?.name } ?: getString(R.string.wk_say_ring_other))
            }
        }
    }
}
