package dev.quantumfox.walkie.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.security.MessageDigest

/** A small JPEG, and the mark that tells it from any other. */
class Picture(val jpeg: ByteArray) {
    private val markBytes = MessageDigest.getInstance("SHA-256").digest(jpeg).copyOf(MARK_BYTES)
    val mark: String = hex(markBytes)

    /** All of it, for whoever has asked. In parts, or it would not fit into a frame. */
    internal fun parts(): List<Frame> = jpeg.indices.step(PART_BYTES).map { from ->
        Frame(FrameType.PICTURE_PART, markBytes + ByteBuffer.allocate(4).putInt(jpeg.size).array() + jpeg.copyOfRange(from, minOf(from + PART_BYTES, jpeg.size)))
    }

    companion object {
        const val MARK_BYTES = 8
        const val MOST_BYTES = 32 * 1024

        /**
         * Null unless it is small and says it is a JPEG. Another phone chose these bytes, and
         * this keeps them away from the decoders of every other kind of picture.
         */
        fun of(bytes: ByteArray): Picture? = bytes.takeIf { it.size <= MOST_BYTES && isJpeg(it) }?.let(::Picture)

        /** Which one there is, or that there is none. */
        internal fun said(picture: Picture?) = Frame(FrameType.PICTURE_IS, picture?.markBytes ?: Frame.EMPTY)

        /** What each of the three frames begins with. Null where it is cut short, or there is none. */
        internal fun markIn(frame: Frame): String? = frame.body.takeIf { it.size >= MARK_BYTES }?.let { hex(it.copyOf(MARK_BYTES)) }
        /** "I do not have it yet", to a [said] that has a mark. */
        internal fun want(said: Frame) = Frame(FrameType.PICTURE_WANT, said.body.copyOf(MARK_BYTES))

        private const val PART_BYTES = 1_900
        private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

        fun isJpeg(bytes: ByteArray) = bytes.size >= 4 && bytes[0] == 0xFF.toByte() && bytes[1] == 0xD8.toByte() && bytes[2] == 0xFF.toByte()
    }
}

/** One that has been asked for, on its way here. */
internal class PictureComing(private val mark: String) {
    private val bytes = ByteArrayOutputStream()
    /** Nothing more is to come of it. */
    var over = false
        private set

    /** Takes a PICTURE_PART. Answers with the picture if that was the last of it, and it is the one that was asked for. */
    fun more(part: Frame): Picture? {
        if (over || Picture.markIn(part) != mark || part.body.size < HEAD) return null
        val total = ByteBuffer.wrap(part.body, Picture.MARK_BYTES, 4).int
        bytes.write(part.body, HEAD, part.body.size - HEAD)
        val here = bytes.size()
        if (total in here + 1..Picture.MOST_BYTES) return null
        over = true
        return if (here == total) Picture.of(bytes.toByteArray())?.takeIf { it.mark == mark } else null
    }

    private companion object { const val HEAD = Picture.MARK_BYTES + 4 }
}

/** Where pictures are kept between runs, by contact id, or [PictureBook.ME], or by the id of the group. */
interface PictureStore {
    /** Throws when they cannot be opened just now, as [ContactStore.load] does. */
    fun load(): Map<String, ByteArray>
    /** Answers whether it was kept. */
    fun save(id: String, jpeg: ByteArray): Boolean
    fun delete(id: String)
}

/** The picture of everybody who has sent one, and this phone's own. Those of groups are in a book of their own. */
class PictureBook(private val store: PictureStore) {
    private val _pictures = MutableStateFlow<Map<String, Picture>>(emptyMap())
    val pictures: StateFlow<Map<String, Picture>> = _pictures.asStateFlow()

    val mine: Picture? get() = of(ME)
    fun of(id: String): Picture? = _pictures.value[id]

    /** Until then that there is none may only mean that they could not be opened. */
    @Volatile var opened = false
        private set

    /** Only [known] people's; one left behind by a crash goes now. What came before they could be opened is newer. */
    @Synchronized fun load(known: Set<String>) {
        val (keep, stray) = store.load().entries.partition { it.key == ME || it.key in known }
        stray.forEach { store.delete(it.key) }
        _pictures.value = keep.mapNotNull { (id, jpeg) -> Picture.of(jpeg)?.let { id to it } }.toMap() + _pictures.value
        opened = true
    }

    /** It is there from now on. Answers whether it still will be when this phone starts again. */
    @Synchronized fun set(id: String, picture: Picture?): Boolean {
        val kept = if (picture == null) { store.delete(id); true } else store.save(id, picture.jpeg)
        _pictures.value = if (picture == null) _pictures.value - id else _pictures.value + (id to picture)
        return kept
    }

    /** Those of anybody or anything else go. */
    @Synchronized fun keepOnly(known: Set<String>) = (_pictures.value.keys - known - ME).forEach { set(it, null) }

    companion object { const val ME = "me" }
}
