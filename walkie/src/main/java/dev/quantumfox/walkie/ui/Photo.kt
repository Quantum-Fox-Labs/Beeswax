package dev.quantumfox.walkie.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.view.View
import android.view.ViewGroup
import android.view.accessibility.AccessibilityNodeInfo
import androidx.activity.OnBackPressedCallback
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import dev.quantumfox.walkie.R
import dev.quantumfox.walkie.core.Picture
import dev.quantumfox.walkie.databinding.WkPhotoBinding
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A photo over the whole screen, until a tap anywhere closes it. */
internal class Photo(
    private val screen: WalkieScreen,
    /** The JPEG with that id. Not on the main thread. */
    private val read: (String) -> ByteArray,
    private val close: () -> Unit,
    private val seen: (String) -> Unit = {},
    /** With a button that saves it. */
    private val keep: ((String) -> Unit)? = null,
    /** Instead of saying that it cannot be shown. */
    private val bad: ((String) -> Unit)? = null,
    private val decode: (String, ByteArray) -> Bitmap? = { _, jpeg -> open(jpeg, 0) },
) {
    private var views: WkPhotoBinding? = null
    private var noteId: String? = null
    private var opening: Job? = null

    private val back = object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() = close()
    }

    fun show(id: String?) {
        if (id == noteId) return
        take()
        noteId = id ?: return
        opening = screen.lifecycleScope.launch {
            val (file, image) = withContext(Dispatchers.IO) { runCatching { read(id) }.getOrDefault(ByteArray(0)).let { it to decode(id, it) } }
            if (image == null) {
                // There is nothing to wait for in it, so it is not to stay new for good.
                if (file.isNotEmpty()) seen(id)
                close()
                bad?.invoke(id) ?: screen.toast(R.string.wk_photo_bad)
                return@launch
            }
            put(image, id)
            seen(id)
        }
    }

    private fun put(image: Bitmap, id: String) {
        val made = WkPhotoBinding.inflate(screen.layoutInflater, screen.findViewById(android.R.id.content), true)
        views = made
        made.wkPhoto.setImageBitmap(image)
        made.root.setOnClickListener { close() }
        made.wkPhotoKeep.isVisible = keep != null
        made.wkPhotoKeep.setOnClickListener { keep?.invoke(id) }
        screen.onBackPressedDispatcher.addCallback(screen, back)
        screen.blackBars(true)
        // A screen reader is not to go on reading what lies under it.
        under().importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        made.root.post { made.root.performAccessibilityAction(AccessibilityNodeInfo.ACTION_ACCESSIBILITY_FOCUS, null) }
    }

    private fun under(): View = screen.findViewById(R.id.wkRoot)

    private fun take() {
        opening?.cancel()
        noteId = null
        val gone = views ?: return
        views = null
        back.remove()
        screen.blackBars(false)
        under().importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_AUTO
        (gone.root.parent as? ViewGroup)?.removeView(gone.root)
    }

    companion object {
        /** This app sends none larger than 1,280. */
        private const val MOST_SIDE = 2_600

        /**
         * It came from another phone, so what it is and how large gets looked at before it is opened.
         * [side]: as small as that will do, or 0 for all of it.
         */
        fun open(jpeg: ByteArray, side: Int): Bitmap? = if (!Picture.isJpeg(jpeg)) null else runCatching {
            val size = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, size)
            if (size.outWidth !in 1..MOST_SIDE || size.outHeight !in 1..MOST_SIDE) return@runCatching null
            size.inJustDecodeBounds = false
            if (side > 0) size.inSampleSize = generateSequence(1) { it * 2 }.first { minOf(size.outWidth, size.outHeight) / (it * 2) < side }
            BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, size)
        }.getOrNull()
    }
}
