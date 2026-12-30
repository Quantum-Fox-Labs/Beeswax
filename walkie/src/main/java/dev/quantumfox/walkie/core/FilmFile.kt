package dev.quantumfox.walkie.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.nio.ByteBuffer

private const val MARK = 0x51464C31                 // QFL1
private const val KEY_PICTURE = 1
private const val PICTURE = 2
private const val SOUND = 3
/** From the beginning of a unit to its data. */
private const val BEFORE_DATA = 16

private const val SLICE = 1
private const val KEY_SLICE = 5
private const val SPS = 7
private const val PPS = 8

private const val MOVIE_SCALE = 1_000
private const val PICTURE_SCALE = 90_000
/** Samples in one AAC frame. */
private const val FRAME = 1_024

private fun typeOf(nal: ByteArray, at: Int = 0) = nal[at].toInt() and 0x1F

/** What lies between the start codes, of three bytes or of four. */
private fun nalsOf(annexB: ByteArray): List<ByteArray> {
    val found = ArrayList<ByteArray>()
    var start = -1
    fun cut(at: Int) {
        if (start < 0) return
        var end = at
        // Never the last byte of a NAL: it belongs to the next start code, or is padding.
        while (end > start && annexB[end - 1].toInt() == 0) end--
        if (end > start) found += annexB.copyOfRange(start, end)
    }
    var i = 0
    while (i + 3 <= annexB.size) {
        if (annexB[i].toInt() == 0 && annexB[i + 1].toInt() == 0 && annexB[i + 2].toInt() == 1) {
            cut(i)
            start = i + 3
            i += 3
        } else i++
    }
    cut(annexB.size)
    return found
}

private fun bytes(fill: DataOutputStream.() -> Unit): ByteArray =
    ByteArrayOutputStream().also { DataOutputStream(it).fill() }.toByteArray()

private fun box(type: String, fill: DataOutputStream.() -> Unit): ByteArray {
    val inside = bytes(fill)
    return bytes { writeInt(8 + inside.size); writeBytes(type); write(inside) }
}

/** One with a version, always 0 here, and flags. */
private fun full(type: String, flags: Int = 0, fill: DataOutputStream.() -> Unit) = box(type) { writeInt(flags); fill() }

/**
 * Writes a video that can be sent while it is still being recorded. It is an ordinary MP4 to anything that
 * plays those, but nothing written is ever changed: every picture and every bit of sound goes into a
 * small box of its own, with its time, and the index an ordinary player needs comes at the end.
 *
 *   ftyp
 *   free  'QFL1' width2 height2 turn2 rate4 channels1 aacLen1 aac spsLen2 sps ppsLen2 pps
 *   mdat  kind1 zero3 timeUs4 data        as often as there is a picture or a bit of sound
 *   moov
 *
 * The index points past the eight bytes in front of the data, so ordinary players never see them.
 *
 * What each function answers with is to be put behind what came before, all of it and in that
 * order. For one thread.
 *
 * [aac] is the encoder's csd-0. [sps] and [pps] are its csd-0 and csd-1, with or without start codes.
 */
class FilmWriter(
    private val width: Int, private val height: Int, private val turn: Int,
    private val rate: Int, private val channels: Int, private val aac: ByteArray, sps: ByteArray, pps: ByteArray,
) {
    private class Track { val sizes = ArrayList<Int>(); val offsets = ArrayList<Int>() }

    private val sps = bare(sps, SPS)
    private val pps = bare(pps, PPS)
    private val pictures = Track()
    private val sounds = Track()
    /** Numbers of the key pictures, from 1. */
    private val keys = ArrayList<Int>()
    /** When each picture is shown, in [PICTURE_SCALE]. */
    private val shown = ArrayList<Long>()
    private var lastUs = 0L

    init {
        require(turn in TURNS.keys) { "Turned by $turn" }
        require(this.sps.size >= 4) { "SPS too short" }
        require(aac.size in 1..64) { "AAC setup of ${aac.size} bytes" }
    }

    private val head = box("ftyp") { writeBytes("isom"); writeInt(0x200); writeBytes("isomiso2avc1mp41") } + box("free") {
        writeInt(MARK)
        writeShort(width); writeShort(height); writeShort(turn)
        writeInt(rate); writeByte(channels)
        writeByte(aac.size); write(aac)
        writeShort(this@FilmWriter.sps.size); write(this@FilmWriter.sps)
        writeShort(this@FilmWriter.pps.size); write(this@FilmWriter.pps)
    }
    /** Where in the file the next box comes. */
    private var at = head.size

    /** The very beginning of the file. */
    fun heading(): ByteArray = head

    /** Annex B in, 3- and 4-byte start codes. Null if there is no slice in it. */
    fun picture(annexB: ByteArray, key: Boolean, timeUs: Long): ByteArray? {
        val slices = nalsOf(annexB).filter { typeOf(it) == SLICE || typeOf(it) == KEY_SLICE }
        if (slices.isEmpty()) return null
        lastUs = maxOf(lastUs, timeUs)
        // An MP4 has no other beginning than its first picture, so that is there from the start.
        shown += if (shown.isEmpty()) 0 else lastUs * PICTURE_SCALE / 1_000_000
        if (key) keys += shown.size
        return unit(pictures, if (key) KEY_PICTURE else PICTURE, lastUs, bytes { slices.forEach { writeInt(it.size); write(it) } })
    }

    /** One raw AAC frame, without ADTS. Its time follows from how many there were before it. */
    fun sound(frame: ByteArray): ByteArray =
        if (frame.isEmpty()) frame else unit(sounds, SOUND, sounds.sizes.size.toLong() * FRAME * 1_000_000 / rate, frame)

    private fun unit(track: Track, kind: Int, timeUs: Long, data: ByteArray): ByteArray {
        track.sizes += data.size
        track.offsets += at + BEFORE_DATA
        return box("mdat") { writeInt(kind shl 24); writeInt(timeUs.toInt()); write(data) }.also { at += it.size }
    }

    /** The index, and with it the end of the file. */
    fun end(): ByteArray {
        val soundLength = sounds.sizes.size.toLong() * FRAME
        val lasting = ArrayList<Long>()
        if (shown.isNotEmpty()) {
            shown.zipWithNext { a, b -> lasting += b - a }
            // Nothing says how long the last one is. As long as the one before, and until the sound is over.
            lasting += maxOf(lasting.lastOrNull() ?: (PICTURE_SCALE / 15L), soundLength * PICTURE_SCALE / rate - shown.last())
        }
        val pictureLength = lasting.sum()
        val pictureMs = inMovie(pictureLength, PICTURE_SCALE)
        val soundMs = inMovie(soundLength, rate)
        return box("moov") {
            write(full("mvhd") {
                writeInt(0); writeInt(0)                                        // no dates
                writeInt(MOVIE_SCALE); writeInt(maxOf(pictureMs, soundMs))
                writeInt(0x10000); writeShort(0x100); writeShort(0)             // speed, loudness
                writeInt(0); writeInt(0)
                matrix(0)
                repeat(6) { writeInt(0) }
                writeInt(3)                                                     // the next track there could be
            })
            // An empty track is worse than none.
            if (shown.isNotEmpty()) write(box("trak") {
                write(tkhd(1, pictureMs, sound = false))
                write(box("mdia") {
                    write(mdhd(PICTURE_SCALE, pictureLength))
                    write(hdlr("vide", "VideoHandler"))
                    write(box("minf") {
                        write(full("vmhd", flags = 1) { writeShort(0); repeat(3) { writeShort(0) } })
                        write(dinf())
                        write(box("stbl") {
                            write(full("stsd") { writeInt(1); write(avc1()) })
                            write(stts(lasting))
                            write(full("stss") { writeInt(keys.size); keys.forEach(::writeInt) })
                            places(pictures)
                        })
                    })
                })
            })
            if (sounds.sizes.isNotEmpty()) write(box("trak") {
                write(tkhd(2, soundMs, sound = true))
                write(box("mdia") {
                    write(mdhd(rate, soundLength))
                    write(hdlr("soun", "SoundHandler"))
                    write(box("minf") {
                        write(full("smhd") { writeShort(0); writeShort(0) })
                        write(dinf())
                        write(box("stbl") {
                            write(full("stsd") { writeInt(1); write(mp4a()) })
                            write(stts(List(sounds.sizes.size) { FRAME.toLong() }))
                            places(sounds)
                        })
                    })
                })
            })
        }
    }

    private fun inMovie(length: Long, scale: Int) = ((length * MOVIE_SCALE + scale / 2) / scale).toInt()

    private fun DataOutputStream.matrix(turn: Int) {
        val (a, b, c, d) = TURNS.getValue(turn)
        writeInt(a shl 16); writeInt(b shl 16); writeInt(0)
        writeInt(c shl 16); writeInt(d shl 16); writeInt(0)
        writeInt(0); writeInt(0); writeInt(0x40000000)
    }

    private fun tkhd(id: Int, lengthMs: Int, sound: Boolean) = full("tkhd", flags = 7) {      // on, part of the film and of its preview
        writeInt(0); writeInt(0)
        writeInt(id); writeInt(0)
        writeInt(lengthMs)
        writeInt(0); writeInt(0)
        writeShort(0); writeShort(0)
        writeShort(if (sound) 0x100 else 0); writeShort(0)
        matrix(if (sound) 0 else turn)
        // As the camera gave it, before it is turned.
        writeInt(if (sound) 0 else width shl 16); writeInt(if (sound) 0 else height shl 16)
    }

    private fun mdhd(scale: Int, length: Long) = full("mdhd") {
        writeInt(0); writeInt(0)
        writeInt(scale); writeInt(length.toInt())
        writeShort(0x55C4); writeShort(0)                                       // language: und
    }

    private fun hdlr(type: String, name: String) = full("hdlr") {
        writeInt(0); writeBytes(type)
        repeat(3) { writeInt(0) }
        writeBytes(name); writeByte(0)
    }

    private fun dinf() = box("dinf") {
        write(full("dref") { writeInt(1); write(full("url ", flags = 1) {}) })  // in this same file
    }

    private fun avc1() = box("avc1") {
        repeat(3) { writeShort(0) }; writeShort(1)
        repeat(4) { writeInt(0) }
        writeShort(width); writeShort(height)
        writeInt(72 shl 16); writeInt(72 shl 16)                                // dots per inch, which nobody looks at
        writeInt(0)
        writeShort(1)                                                           // pictures per sample
        write(ByteArray(32))
        writeShort(24); writeShort(-1)
        write(box("avcC") {
            writeByte(1)
            write(sps, 1, 3)                                                    // profile, what it keeps to, level
            writeByte(0xFC or 3)                                                // lengths of 4 bytes
            writeByte(0xE0 or 1); writeShort(sps.size); write(sps)
            writeByte(1); writeShort(pps.size); write(pps)
            // The high profiles want it said once more that this is ordinary 4:2:0 of 8 bits.
            if ((sps[1].toInt() and 0xFF) in HIGH) { writeByte(0xFC or 1); writeByte(0xF8); writeByte(0xF8); writeByte(0) }
        })
    }

    private fun mp4a() = box("mp4a") {
        repeat(3) { writeShort(0) }; writeShort(1)
        writeInt(0); writeInt(0)
        writeShort(channels); writeShort(16)
        writeInt(0)
        writeInt(rate shl 16)
        write(full("esds") {
            val largest = sounds.sizes.max()
            // All of these are far below 128 bytes, so that one byte says their length.
            write(tagged(0x03) {
                writeShort(0); writeByte(0)
                write(tagged(0x04) {
                    writeByte(0x40); writeByte(0x15)                            // AAC, a stream of sound
                    writeByte(0); writeShort(largest)
                    writeInt((largest * 8L * rate / FRAME).toInt())
                    writeInt((sounds.sizes.sumOf { it.toLong() } * 8 * rate / FRAME / sounds.sizes.size).toInt())
                    write(tagged(0x05) { write(aac) })
                })
                write(tagged(0x06) { writeByte(2) })
            })
        })
    }

    private fun tagged(tag: Int, fill: DataOutputStream.() -> Unit): ByteArray {
        val inside = bytes(fill)
        check(inside.size < 128)
        return bytes { writeByte(tag); writeByte(inside.size); write(inside) }
    }

    /** How long each lasts, as runs of the same length. */
    private fun stts(lasting: List<Long>) = full("stts") {
        val runs = ArrayList<IntArray>()
        for (long in lasting) runs.lastOrNull()?.takeIf { it[1] == long.toInt() }?.let { it[0]++ } ?: runs.add(intArrayOf(1, long.toInt()))
        writeInt(runs.size)
        runs.forEach { writeInt(it[0]); writeInt(it[1]) }
    }

    /** Every sample is a chunk of its own. */
    private fun DataOutputStream.places(track: Track) {
        write(full("stsc") { writeInt(1); writeInt(1); writeInt(1); writeInt(1) })
        write(full("stsz") { writeInt(0); writeInt(track.sizes.size); track.sizes.forEach(::writeInt) })
        write(full("stco") { writeInt(track.offsets.size); track.offsets.forEach(::writeInt) })
    }

    private companion object {
        /** a, b, c and d of the matrix, as Android's own writer has them. */
        val TURNS = mapOf(0 to listOf(1, 0, 0, 1), 90 to listOf(0, 1, -1, 0), 180 to listOf(-1, 0, 0, -1), 270 to listOf(0, -1, 1, 0))
        val HIGH = setOf(100, 110, 122, 144)

        /** Some encoders put both into the first of the two. */
        fun bare(given: ByteArray, type: Int): ByteArray =
            requireNotNull(nalsOf(given).ifEmpty { listOf(given) }.firstOrNull { it.isNotEmpty() && typeOf(it) == type }) { "No NAL of type $type" }
    }
}

/** Whether this is a video as [FilmWriter] makes it, going by its beginning. Only such a one can [FilmReader] take apart. */
fun isLiveFilm(pieces: List<ByteArray>): Boolean = runCatching { FilmReader().let { reader -> pieces.any { reader.feed(it).isNotEmpty() } } }.getOrDefault(false)

/** Cuts what is written into pieces for the line, all but the last of them of [most] bytes unless [flush] is called in between. */
class Cutter(private val most: Int = NoteBook.PIECE) {
    private val held = ByteArray(most)
    private var filled = 0

    /** The pieces that became full with this. */
    fun add(bytes: ByteArray): List<ByteArray> {
        val full = ArrayList<ByteArray>()
        var from = 0
        while (from < bytes.size) {
            val some = minOf(most - filled, bytes.size - from)
            bytes.copyInto(held, filled, from, from + some)
            filled += some
            from += some
            if (filled == most) flush()?.let(full::add)
        }
        return full
    }

    /** What there is, as a piece of its own. Null if there is nothing. */
    fun flush(): ByteArray? = if (filled == 0) null else held.copyOf(filled).also { filled = 0 }
}

/**
 * Takes a video apart again while it is still coming in. It comes from another phone, so nothing in
 * it is believed: whatever is not exactly as [FilmWriter] makes it is an IOException, at once and
 * from then on.
 */
class FilmReader {
    sealed interface Part {
        /** [sps] and [pps] without a start code: a decoder wants 0, 0, 0, 1 in front of each. */
        class Heading(
            val width: Int, val height: Int, val turn: Int, val rate: Int, val channels: Int,
            val aac: ByteArray, val sps: ByteArray, val pps: ByteArray,
        ) : Part
        class Picture(val annexB: ByteArray, val key: Boolean, val timeUs: Long) : Part
        class Sound(val frame: ByteArray, val timeUs: Long) : Part
        /** moov reached. */
        data object End : Part
    }

    private enum class At { BEGINNING, HEADING, UNITS, END, BROKEN }

    private var at = At.BEGINNING
    /** What has come in and not been used, between [from] and [to]. */
    private var held = ByteArray(4_096)
    private var from = 0
    private var to = 0
    private var pictureUs = 0L
    private var soundUs = 0L

    /** What became whole with this piece. */
    fun feed(piece: ByteArray): List<Part> {
        if (at == At.BROKEN) throw IOException("Not a live video")
        if (at == At.END) return emptyList()
        try {
            hold(piece)
            return read()
        } catch (e: Exception) {
            at = At.BROKEN
            held = ByteArray(0)
            // Something that says it is longer than it is: the reading ran over its end.
            throw e as? IOException ?: IOException("Not a live video", e)
        }
    }

    private fun hold(piece: ByteArray) {
        if (to + piece.size > held.size) {
            val left = to - from
            val room = if (left + piece.size > held.size) ByteArray(2 * (left + piece.size)) else held
            held.copyInto(room, 0, from, to)
            held = room; from = 0; to = left
        }
        piece.copyInto(held, to)
        to += piece.size
    }

    private fun read(): List<Part> {
        val parts = ArrayList<Part>()
        while (to - from >= 8) {
            val size = ByteBuffer.wrap(held).getInt(from)
            val type = String(held, from + 4, 4, Charsets.ISO_8859_1)
            // Before waiting for the rest of it, so that nobody can have us hold any amount.
            when (at) {
                At.BEGINNING -> need(type == "ftyp" && size in 16..MOST_BEGINNING, "beginning")
                At.HEADING -> need(type == "free" && size in 8..MOST_HEADING, "heading")
                else -> {
                    if (type == "moov") {
                        need(size >= 8, "end")
                        parts += Part.End
                        at = At.END
                        held = ByteArray(0)
                        return parts
                    }
                    need(type == "mdat" && size in BEFORE_DATA + 1..MOST_PICTURE, "unit")
                }
            }
            if (to - from < size) break
            val inside = ByteBuffer.wrap(held, from + 8, size - 8).slice()
            when (at) {
                At.BEGINNING -> at = At.HEADING
                At.HEADING -> { parts += heading(inside); at = At.UNITS }
                else -> parts += unit(inside, size)
            }
            from += size
        }
        return parts
    }

    private fun heading(b: ByteBuffer): Part.Heading {
        need(b.int == MARK, "mark")
        val width = b.short.toInt() and 0xFFFF
        val height = b.short.toInt() and 0xFFFF
        val turn = b.short.toInt() and 0xFFFF
        val rate = b.int
        val channels = b.get().toInt() and 0xFF
        need(width in SIDES && height in SIDES, "size")
        need(turn in setOf(0, 90, 180, 270), "turn")
        need(rate in 8_000..48_000 && channels in 1..2, "sound")
        val aac = b.some(b.get().toInt() and 0xFF)
        val sps = b.some(b.short.toInt() and 0xFFFF)
        val pps = b.some(b.short.toInt() and 0xFFFF)
        need(aac.isNotEmpty(), "sound")
        need(sps.size >= 4 && typeOf(sps) == SPS && pps.isNotEmpty() && typeOf(pps) == PPS, "picture setup")
        need(!b.hasRemaining(), "heading")
        return Part.Heading(width, height, turn, rate, channels, aac, sps, pps)
    }

    private fun unit(b: ByteBuffer, size: Int): Part {
        val kind = b.int
        val timeUs = b.int.toLong() and 0xFFFFFFFFL
        need(timeUs <= MOST_US, "time")
        val data = b.some(b.remaining())
        return when (kind) {
            KEY_PICTURE shl 24, PICTURE shl 24 -> {
                need(timeUs >= pictureUs, "picture's time")
                pictureUs = timeUs
                startCodes(data)
                Part.Picture(data, kind == KEY_PICTURE shl 24, timeUs)
            }
            SOUND shl 24 -> {
                need(size <= MOST_SOUND, "length of sound")
                need(timeUs >= soundUs, "sound's time")
                soundUs = timeUs
                Part.Sound(data, timeUs)
            }
            else -> throw IOException("Live video: kind")
        }
    }

    /** Puts one where each length was: they are as long as each other. */
    private fun startCodes(data: ByteArray) {
        val b = ByteBuffer.wrap(data)
        while (b.hasRemaining()) {
            val start = b.position()
            val length = b.int
            need(length in 1..b.remaining(), "length of a NAL")
            need(typeOf(data, start + 4).let { it == SLICE || it == KEY_SLICE }, "NAL")
            b.putInt(start, 1)
            b.position(start + 4 + length)
        }
    }

    private fun ByteBuffer.some(count: Int): ByteArray {
        need(count <= remaining(), "length")
        return ByteArray(count).also { get(it) }
    }

    private fun need(so: Boolean, what: String) { if (!so) throw IOException("Live video: $what") }

    private companion object {
        const val MOST_BEGINNING = 64
        const val MOST_HEADING = 1_024
        const val MOST_PICTURE = 256 * 1_024
        const val MOST_SOUND = 4 * 1_024
        const val MOST_US = 60_000_000L
        val SIDES = 16..1_920
    }
}
