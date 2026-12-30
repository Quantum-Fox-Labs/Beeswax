package dev.quantumfox.walkie

import android.content.Context
import android.content.res.Configuration
import android.content.res.Resources
import dev.quantumfox.walkie.core.Quality

/**
 * What can be chosen in the settings, apart from the two switches in [dev.quantumfox.walkie.ui.Guard]
 * and the ring, which is Android's to keep: see [Ringer]. Until something is chosen each is as it
 * was before there was a choice.
 */
internal object Choices {
    enum class Look { DARK, LIGHT, PHONE }
    enum class TextSize(val times: Float) { SMALL(.85f), NORMAL(1f), LARGE(1.15f), LARGEST(1.3f) }
    enum class BurnAfter(val ms: Long) { NEVER(0), HOUR(3_600_000), DAY(24 * HOUR.ms), WEEK(7 * DAY.ms), MONTH(30 * DAY.ms) }

    private const val LOOK = "look"
    private const val TEXT = "text-size"
    private const val QUALITY = "starting-quality"
    private const val BURN = "burn-after"
    private const val MISSED = "missed-message"
    private const val LIVE = "live-video"
    private const val SLIDE = "slide-pages"
    /** Larger than this the buttons no longer hold their words. A phone that is set larger still keeps its own size. */
    private const val MOST = 2f

    private fun prefs(context: Context) = context.getSharedPreferences("walkie", Context.MODE_PRIVATE)
    private fun put(context: Context, key: String, value: Enum<*>) = prefs(context).edit().putString(key, value.name).apply()
    private inline fun <reified T : Enum<T>> get(context: Context, key: String, usual: T): T {
        val name = prefs(context).getString(key, null)
        return enumValues<T>().firstOrNull { it.name == name } ?: usual
    }

    fun look(context: Context) = get(context, LOOK, Look.DARK)
    fun setLook(context: Context, look: Look) = put(context, LOOK, look)
    fun textSize(context: Context) = get(context, TEXT, TextSize.NORMAL)
    fun setTextSize(context: Context, size: TextSize) = put(context, TEXT, size)
    fun startQuality(context: Context) = get(context, QUALITY, Quality.STANDARD)
    fun setStartQuality(context: Context, quality: Quality) = put(context, QUALITY, quality)
    fun burnAfter(context: Context) = get(context, BURN, BurnAfter.NEVER)
    fun missedSound(context: Context) = prefs(context).getBoolean(MISSED, true)
    fun setMissedSound(context: Context, on: Boolean) = prefs(context).edit().putBoolean(MISSED, on).apply()
    /** Both ways: what is filmed here is sent as it is filmed, and theirs is shown as it comes in. */
    fun liveVideo(context: Context) = prefs(context).getBoolean(LIVE, true)
    fun setLiveVideo(context: Context, on: Boolean) = prefs(context).edit().putBoolean(LIVE, on).apply()
    /** Whether a thumb can slide from one page to the next. The tabs do the same. */
    fun slides(context: Context) = prefs(context).getBoolean(SLIDE, true)
    fun setSlides(context: Context, on: Boolean) = prefs(context).edit().putBoolean(SLIDE, on).apply()
    fun setBurnAfter(context: Context, after: BurnAfter) = put(context, BURN, after)

    fun dark(context: Context) = when (look(context)) {
        Look.DARK -> true
        Look.LIGHT -> false
        // Not from the screen that asks, which has been given one or the other.
        Look.PHONE -> Resources.getSystem().configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK == Configuration.UI_MODE_NIGHT_YES
    }

    /** With the text as large as was chosen, on top of what the phone itself is set to. */
    fun sized(base: Context): Context {
        val times = textSize(base).times
        if (times == 1f) return base
        val phone = base.resources.configuration.fontScale
        val scale = if (times < 1f) phone * times else maxOf(phone, minOf(phone * times, MOST))
        return base.createConfigurationContext(Configuration().apply { fontScale = scale })
    }
}
