package dev.quantumfox.walkie.ui

import android.graphics.SurfaceTexture
import android.view.Surface
import android.view.TextureView
import android.view.ViewGroup
import android.widget.FrameLayout
import androidx.activity.OnBackPressedCallback
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.audio.NotePlayer
import dev.quantumfox.walkie.databinding.WkFilmBinding

/** A video being watched: over the whole screen for as long as it plays. A tap anywhere ends it. */
internal class Film(private val screen: WalkieScreen) {
    private var views: WkFilmBinding? = null
    private var noteId: String? = null

    private val back = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() = screen.walkie.stopVideo()
    }

    fun show(now: NotePlayer.Playing?) {
        val size = now?.film
        // Another video gets a view of its own, or it would begin on the last picture of this one.
        if (size == null || noteId != now.noteId) take()
        if (size == null) return
        val here = views ?: put(now.noteId, size)
        here.wkFilmBar.progress = (now.part * 1000).toInt()
    }

    private fun put(id: String, size: android.util.Size): WkFilmBinding {
        val content = screen.findViewById<ViewGroup>(android.R.id.content)
        val made = WkFilmBinding.inflate(screen.layoutInflater, content, true)
        views = made
        noteId = id
        made.root.setOnClickListener { screen.walkie.stopVideo() }
        made.wkFilmStop.setOnClickListener { screen.walkie.stopVideo() }
        made.root.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> if (v.width > 0) v.post { fit(made, size) } }
        made.wkFilm.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(texture: SurfaceTexture, width: Int, height: Int) =
                screen.walkie.showVideoOn(id, Surface(texture))
            override fun onSurfaceTextureSizeChanged(texture: SurfaceTexture, width: Int, height: Int) = Unit
            override fun onSurfaceTextureDestroyed(texture: SurfaceTexture) = true
            override fun onSurfaceTextureUpdated(texture: SurfaceTexture) = Unit
        }
        screen.onBackPressedDispatcher.addCallback(screen, back)
        screen.blackBars(true)
        return made
    }

    /** As large as it goes without losing any of it. */
    private fun fit(made: WkFilmBinding, size: android.util.Size) {
        if (size.width <= 0 || size.height <= 0) return
        val scale = minOf(made.root.width.toFloat() / size.width, made.root.height.toFloat() / size.height)
        val (w, h) = (size.width * scale).toInt() to (size.height * scale).toInt()
        val at = made.wkFilm.layoutParams as FrameLayout.LayoutParams
        if (at.width == w && at.height == h) return
        at.width = w
        at.height = h
        made.wkFilm.layoutParams = at
    }

    private fun take() {
        val gone = views ?: return
        views = null
        noteId = null
        back.remove()
        screen.blackBars(false)
        screen.walkie.videoGone()
        (gone.root.parent as? ViewGroup)?.removeView(gone.root)
    }
}

/** A video or a photo is on black in either theme, and so is what the phone shows above and below it. */
@Suppress("DEPRECATION") // The colours are for Android 14 and before; from 15 on the page is behind the bars.
internal fun WalkieScreen.blackBars(on: Boolean) {
    window.statusBarColor = getColor(if (on) R.color.wk_night else R.color.wk_page)
    window.navigationBarColor = getColor(if (on) R.color.wk_night else R.color.wk_bar)
    darkIcons(!on && resources.getBoolean(R.bool.wk_light))
}
