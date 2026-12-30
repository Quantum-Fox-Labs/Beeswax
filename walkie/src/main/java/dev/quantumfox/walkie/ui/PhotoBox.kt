package dev.quantumfox.walkie.ui

import android.graphics.Bitmap
import android.os.SystemClock
import android.view.ViewGroup
import androidx.core.view.ViewCompat
import androidx.core.view.accessibility.AccessibilityNodeInfoCompat.AccessibilityActionCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.databinding.WkChannelBinding
import dev.quantumfox.walkie.databinding.WkPhotoBoxBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A photo that has just come, in the [box] at the top of the talk window, until a tap on it or on any empty part of the [page].
 * The buttons there do what they always do, and it stays.
 */
internal class PhotoBox(
    private val screen: WalkieActivity, private val page: WkChannelBinding, private val parent: ViewGroup, private val box: TopBox,
    /** It has been on the screen, and somebody has put it away. */
    private val away: (String) -> Unit,
    /** There is no picture in it. */
    private val bad: (String) -> Unit,
) {
    /** [count]: which of how many, or nothing if it is the only one. */
    data class Shown(val noteId: String, val who: String, val incognito: Boolean, val count: String)

    private var now: Shown? = null
    private var views: WkPhotoBoxBinding? = null
    /** Whose picture is there. Before it is, a tap means nothing. */
    private var pictured: String? = null
    /** Since when that picture can be seen. A tap right after it was meant for what was there before. */
    private var since = 0L
    private var covered = false
    private var opening: Job? = null
    private val empty = listOf(page.root, page.wkTalk).onEach { it.onlyForFingers() }

    fun show(next: Shown?) {
        val before = now
        if (next == before) return
        if (next == null) return take(FADE_MS)
        now = next
        if (next.noteId != before?.noteId) open(next.noteId)
        say()
    }

    /** Gone at once: nobody can see this window any more. */
    fun close() = take(0)

    private fun open(id: String) {
        pictured = null
        views?.wkBoxPhoto?.setImageDrawable(null)
        opening?.cancel()
        opening = screen.lifecycleScope.launch {
            // A wide one goes over the whole width.
            val side = maxOf((TopBox.MOST * screen.resources.displayMetrics.density).toInt(), parent.width)
            val image = withContext(Dispatchers.IO) { runCatching { screen.walkie.fileOf(id) }.getOrNull()?.let { Photo.open(it, side) } }
            if (image == null) bad(id) else put(id, image)
        }
    }

    private fun put(id: String, image: Bitmap) {
        val made = views ?: lay()
        made.wkBoxPhoto.setImageBitmap(image)
        fit()
        pictured = id
        since = SystemClock.uptimeMillis()
        say()
    }

    private fun lay(): WkPhotoBoxBinding {
        val made = WkPhotoBoxBinding.inflate(screen.layoutInflater, parent, false)
        views = made
        made.root.clipToOutline = true
        ViewCompat.replaceAccessibilityAction(made.root, AccessibilityActionCompat.ACTION_CLICK, screen.getString(R.string.wk_photo_close), null)
        for (view in empty + made.root) view.setOnClickListener { if (box.onTop(made.root) && SystemClock.uptimeMillis() - since >= LOOK_MS) pictured?.let(away) }
        covered = false
        box.lay(made.root, film = false) {
            val under = !box.onTop(made.root)
            if (covered && !under) since = SystemClock.uptimeMillis()
            covered = under
            fit()
        }
        made.root.alpha = 0f
        made.root.animate().alpha(1f).setDuration(FADE_MS).start()
        return made
    }

    private fun fit() {
        val made = views ?: return
        val image = made.wkBoxPhoto.drawable ?: return
        box.size(made.root, made.wkBoxPhoto, made.wkBoxShade, image.intrinsicWidth, image.intrinsicHeight)
    }

    private fun say() {
        val made = views ?: return
        val shown = now ?: return
        val dp = screen.resources.displayMetrics.density
        made.wkBoxCount.text = shown.count
        made.wkBoxCount.isVisible = shown.count.isNotEmpty()
        // Beside the margins and the count.
        val room = screen.resources.displayMetrics.widthPixels - 80 * dp - made.wkBoxCount.paint.measureText(shown.count)
        made.wkBoxWho.text = if (shown.incognito) made.wkBoxWho.named(shown.who, true, room.toInt()) else isolated(shown.who)
        val who = isolated(shown.who).let { if (shown.incognito) screen.getString(R.string.wk_incognito_is, it) else it }
        made.root.contentDescription = listOf(screen.getString(R.string.wk_photo_from, who), shown.count).filter { it.isNotEmpty() }.joinToString(", ")
    }

    private fun take(within: Long) {
        opening?.cancel()
        now = null
        pictured = null
        val gone = views ?: return
        views = null
        for (view in empty + gone.root) { view.setOnClickListener(null); view.isClickable = false }
        box.lift(gone.root)
        gone.root.animate().cancel()
        if (within == 0L) parent.removeView(gone.root)
        else gone.root.animate().alpha(0f).setDuration(within).withEndAction { parent.removeView(gone.root) }.start()
    }

    private companion object {
        const val FADE_MS = 150L
        const val LOOK_MS = 500L
    }
}
