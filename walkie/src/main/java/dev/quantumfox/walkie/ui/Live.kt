package dev.quantumfox.walkie.ui

import android.graphics.SurfaceTexture
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.core.view.isVisible
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.audio.FilmPlayer
import dev.quantumfox.walkie.databinding.WkLiveBinding

/**
 * What somebody films, seen while they film it, or in a group as soon as it is here: in the [box] at the top of the talk
 * window, which lies in [parent]. [whose] film it is changes while it is seen only in whether it is finished.
 */
internal class Live(private val screen: WalkieActivity, private val parent: ViewGroup, private val box: TopBox, private val whose: (noteId: String) -> Whose) {
    /** [inGroup]: then it may be anybody's, so their name is on it. [filming]: they still are. */
    class Whose(val name: String, val filming: Boolean, val inGroup: Boolean = false, val incognito: Boolean = false)

    private val walkie get() = screen.walkie

    private var views: WkLiveBinding? = null
    /** Also once its picture has been closed here, until the player has let go of it. */
    private var noteId: String? = null
    private var picture: TextureView? = null
    private var size: Size? = null
    /** Whether the last one was wide. The next, if it follows at once, most likely is as well. */
    private var wide = false
    private var begun = false
    private var stalled = false
    private var said = 0
    private var leaving = false

    fun show(now: FilmPlayer.Live?) {
        if (now == null) { noteId = null; return leave(STAYS_MS) }
        if (now.noteId != noteId) put(now.noteId)
        val made = views?.takeIf { !leaving } ?: return
        stalled = now.stalled
        val shape = now.size
        if (picture == null && shape != null && shape.width > 0 && shape.height > 0) film(made, now.noteId, shape)
    }

    /** What may change by itself meanwhile. */
    fun look() {
        val made = views?.takeIf { !leaving } ?: return
        made.wkLiveWait.isVisible = !begun
        noteId?.let { made.wkLiveMark.isVisible = whose(it).filming }
        val words = if (stalled) R.string.wk_live_waiting else if (walkie.volumeIsZero) R.string.wk_volume_zero else 0
        // Set again it would be read out again.
        if (words == said) return
        said = words
        if (words != 0) made.wkLiveWords.setText(words)
        made.wkLiveWords.isVisible = words != 0
    }

    /** Gone at once: nobody can see this window any more. */
    fun close() {
        val gone = views ?: return
        views = null
        picture = null
        size = null
        gone.root.animate().cancel()
        parent.removeView(gone.root)
        box.lift(gone.root)
    }

    private fun put(id: String) {
        // One right after the other: no fading in between.
        val follows = views != null
        close()
        noteId = id
        begun = false
        stalled = false
        said = 0
        leaving = false
        val made = WkLiveBinding.inflate(screen.layoutInflater, parent, false)
        views = made
        made.root.clipToOutline = true
        name(made, whose(id))
        // It takes touches only so that what is under it does not.
        made.root.onlyForFingers()
        made.wkLiveClose.setOnClickListener { leave(0); walkie.closeLive() }
        box.lay(made.root, film = true, wide = follows && wide, placed = ::fit)
        if (!follows) { made.root.alpha = 0f; made.root.animate().alpha(1f).setDuration(FADE_MS).start() }
    }

    private fun name(made: WkLiveBinding, by: Whose) {
        val who = isolated(by.name).let { if (by.incognito) screen.getString(R.string.wk_incognito_is, it) else it }
        made.root.contentDescription = screen.getString(if (by.filming) R.string.wk_live_from else R.string.wk_video_from, who)
        made.wkLiveMark.isVisible = by.filming
        made.wkLiveWho.isVisible = by.inGroup
        if (!by.inGroup) return
        val dp = screen.resources.displayMetrics.density
        // Beside the margins, the cross and "Live".
        val room = screen.resources.displayMetrics.widthPixels - 110 * dp - if (by.filming) made.wkLiveMark.run { paint.measureText(text.toString()) + 24 * dp } else 0f
        made.wkLiveWho.text = if (by.incognito) made.wkLiveWho.named(by.name, true, room.toInt()) else isolated(by.name)
    }

    /** A view of its own for each, or it would begin on the last picture of the one before. */
    private fun film(made: WkLiveBinding, id: String, shape: Size) {
        val view = TextureView(screen)
        // Until there is a picture it would be a black box around the wheel.
        view.isOpaque = false
        view.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) = walkie.showLiveOn(id, Surface(texture))
            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture): Boolean { walkie.liveGone(id); return true }
            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) {
                if (begun || views !== made) return
                begun = true
                made.wkLiveWait.isVisible = false
            }
        }
        picture = view
        size = shape
        wide = shape.width > shape.height
        made.root.addView(view, 0, FrameLayout.LayoutParams(0, 0, Gravity.CENTER))
        fit()
    }

    private fun fit() {
        val made = views ?: return
        box.size(made.root, picture ?: return, made.wkLiveShade, size?.width ?: return, size?.height ?: return)
    }

    /** Its last picture stays for [after], and then it fades away. */
    private fun leave(after: Long) {
        val made = views?.takeIf { !leaving } ?: return
        leaving = true
        made.wkLiveWait.isVisible = false
        made.wkLiveWords.isVisible = false
        made.root.postDelayed({
            if (views === made) {
                box.lift(made.root)
                made.root.animate().alpha(0f).setDuration(FADE_MS).withEndAction { if (views === made) close() }.start()
            }
        }, after)
    }

    private companion object {
        const val FADE_MS = 150L
        const val STAYS_MS = 300L
    }
}
