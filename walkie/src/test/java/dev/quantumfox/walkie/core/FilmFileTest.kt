package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import kotlin.random.Random

class FilmFileTest {
    private val aac = hex("1408")
    private val sps = hex("6742C01E95A0A0FD80880000030008000003") + hex("01E478A150")
    private val pps = hex("68CE3C80")
    private val start = byteArrayOf(0, 0, 0, 1)
    private val short = byteArrayOf(0, 0, 1)

    private fun hex(s: String) = s.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    /** A NAL of [size] with nothing in it that looks like a start code. */
    private fun nal(type: Int, size: Int, seed: Int = size) =
        Random(seed).nextBytes(size).also { b -> for (i in b.indices) if (b[i] in 0..3) b[i] = 9; b[0] = (0x60 or type).toByte() }

    private fun writer(turn: Int = 0, rate: Int = 16_000, channels: Int = 1) = FilmWriter(320, 240, turn, rate, channels, aac, sps, pps)

    /** What went into a film, and the film. */
    private class Made(val file: ByteArray, val units: List<Any>, val beforeEnd: Int) {
        class Pic(val nals: List<ByteArray>, val key: Boolean, val timeUs: Long)
        class Snd(val frame: ByteArray, val timeUs: Long)
        val pics get() = units.filterIsInstance<Pic>()
        val snds get() = units.filterIsInstance<Snd>()
    }

    private fun make(pictures: Int = 40, turn: Int = 0, everyUs: Long = 66_667, rate: Int = 16_000): Made {
        val w = writer(turn, rate)
        val out = ByteArrayOutputStream()
        val units = ArrayList<Any>()
        out.write(w.heading())
        var sounds = 0
        repeat(pictures) { n ->
            val timeUs = n * everyUs + if (n > 0) n % 3 * 100 else 0
            val nals = List(1 + n % 2) { nal(if (n % 10 == 0) 5 else 1, 300 + 7 * n + it, seed = 100 * n + it) }
            out.write(w.picture(nals.fold(ByteArray(0)) { all, one -> all + start + one }, n % 10 == 0, timeUs)!!)
            units += Made.Pic(nals, n % 10 == 0, timeUs)
            while (sounds * 1_024L * 1_000_000 / rate <= timeUs) {
                val frame = Random(sounds).nextBytes(60 + sounds % 50)
                out.write(w.sound(frame))
                units += Made.Snd(frame, sounds++ * 1_024L * 1_000_000 / rate)
            }
        }
        val before = out.toByteArray()
        out.write(w.end())
        assertThat(out.toByteArray().copyOf(before.size)).isEqualTo(before)
        return Made(out.toByteArray(), units, before.size)
    }

    // ---- an MP4 parser that shares nothing with the writer ----

    private class Box(val file: ByteArray, val type: String, val start: Int, val from: Int, val to: Int) {
        val b: ByteBuffer get() = ByteBuffer.wrap(file, from, to - from).slice()
        val size get() = to - start
        fun u16(at: Int) = b.getShort(at).toInt() and 0xFFFF
        fun i32(at: Int) = b.getInt(at)
        fun bytes(at: Int, count: Int) = file.copyOfRange(from + at, from + at + count).also { check(from + at + count <= to) }
        /** The boxes in it, from [skip] on. They have to fill it exactly. */
        fun boxes(skip: Int = 0) = boxesOf(file, from + skip, to)
        fun one(type: String, skip: Int = 0): Box = boxes(skip).single { it.type == type }
        fun at(path: String): Box = path.split('/').fold(this) { box, type -> box.one(type) }
        /** Numbers after version, flags and count. */
        fun table(across: Int, before: Int = 4): List<List<Int>> {
            val count = i32(before)
            check(to - from == before + 4 + count * across * 4) { "$type is ${to - from} long for $count" }
            return List(count) { row -> List(across) { i32(before + 4 + (row * across + it) * 4) } }
        }
    }

    private companion object {
        fun boxesOf(file: ByteArray, from: Int, to: Int): List<Box> {
            val found = ArrayList<Box>()
            var at = from
            while (at < to) {
                check(at + 8 <= to) { "crumbs at $at" }
                val size = ByteBuffer.wrap(file).getInt(at)
                check(size >= 8 && at + size <= to) { "box of $size at $at" }
                found += Box(file, String(file, at + 4, 4, Charsets.US_ASCII), at, at + 8, at + size)
                at += size
            }
            return found
        }
    }

    private class Sample(val offset: Int, val size: Int, val at: Long, val long: Long)

    private fun samples(trak: Box): List<Sample> {
        val stbl = trak.at("mdia/minf/stbl")
        val sizes = stbl.one("stsz").also { assertThat(it.i32(4)).isEqualTo(0) }.table(1, before = 8).map { it[0] }
        val offsets = stbl.one("stco").table(1).map { it[0] }
        assertThat(stbl.one("stsc").table(3)).containsExactly(listOf(1, 1, 1))
        val runs = stbl.one("stts").table(2)
        // Runs that are really runs, for exactly as many as there are.
        runs.zipWithNext { a, b -> assertThat(a[1]).isNotEqualTo(b[1]) }
        val lengths = runs.flatMap { (count, long) -> List(count) { long.toLong() } }
        assertThat(lengths).hasSize(sizes.size)
        assertThat(offsets).hasSize(sizes.size)
        var at = 0L
        val found = sizes.indices.map { Sample(offsets[it], sizes[it], at, lengths[it]).also { s -> at += s.long } }
        assertThat(trak.at("mdia/mdhd").i32(16).toLong()).isEqualTo(at)
        return found
    }

    private fun traks(file: ByteArray): Map<String, Box> =
        boxesOf(file, 0, file.size).last().boxes().filter { it.type == "trak" }.associateBy { String(it.at("mdia/hdlr").bytes(8, 4), Charsets.US_ASCII) }

    // ---- the file ----

    @Test fun `the boxes come in order and fill the file`() {
        val made = make()
        val boxes = boxesOf(made.file, 0, made.file.size)
        assertThat(boxes.map { it.type }).isEqualTo(listOf("ftyp", "free") + made.units.map { "mdat" } + "moov")
        assertThat(boxes[0].size).isEqualTo(32)
        assertThat(String(boxes[0].bytes(0, 4)) + boxes[0].i32(4) + String(boxes[0].bytes(8, 16))).isEqualTo("isom512isomiso2avc1mp41")
        assertThat(boxes[1].bytes(0, 18)).isEqualTo(hex("51464C31" + "0140" + "00F0" + "0000" + "00003E80" + "01" + "02" + "1408"))
        assertThat(boxes[1].bytes(18, boxes[1].size - 8 - 18))
            .isEqualTo(byteArrayOf(0, sps.size.toByte()) + sps + byteArrayOf(0, pps.size.toByte()) + pps)
        assertThat(boxes.last().start).isEqualTo(made.beforeEnd)
        assertThat(boxes.last().boxes().map { it.type }).containsExactly("mvhd", "trak", "trak").inOrder()
    }

    @Test fun `the index points at exactly the right bytes`() {
        val made = make()
        val traks = traks(made.file)
        val pictures = samples(traks.getValue("vide"))
        assertThat(pictures).hasSize(made.pics.size)
        pictures.zip(made.pics).forEachIndexed { n, (sample, pic) ->
            var at = sample.offset
            for (nal in pic.nals) {
                assertThat(ByteBuffer.wrap(made.file).getInt(at)).isEqualTo(nal.size)
                assertThat(made.file.copyOfRange(at + 4, at + 4 + nal.size)).isEqualTo(nal)
                at += 4 + nal.size
            }
            assertThat(at).isEqualTo(sample.offset + sample.size)
            assertThat(sample.at).isEqualTo(pic.timeUs * 90 / 1_000)
            // Just behind the eight bytes of ours, in a box that ends where the sample does.
            assertThat(String(made.file, sample.offset - 12, 4)).isEqualTo("mdat")
            assertThat(ByteBuffer.wrap(made.file).getInt(sample.offset - 16)).isEqualTo(sample.size + 16)
            assertThat(made.file[sample.offset - 8].toInt()).isEqualTo(if (n % 10 == 0) 1 else 2)
        }
        val keys = traks.getValue("vide").at("mdia/minf/stbl/stss").table(1).map { it[0] }
        assertThat(keys).containsExactly(1, 11, 21, 31).inOrder()

        val sounds = samples(traks.getValue("soun"))
        assertThat(sounds).hasSize(made.snds.size)
        sounds.zip(made.snds).forEachIndexed { n, (sample, snd) ->
            assertThat(made.file.copyOfRange(sample.offset, sample.offset + sample.size)).isEqualTo(snd.frame)
            assertThat(sample.at).isEqualTo(n * 1_024L)
            assertThat(sample.long).isEqualTo(1_024)
        }
    }

    @Test fun `lengths are in the right scales`() {
        val made = make()
        val moov = boxesOf(made.file, 0, made.file.size).last()
        val traks = traks(made.file)
        val soundLength = made.snds.size * 1_024L
        traks.getValue("vide").at("mdia/mdhd").let { assertThat(it.i32(12)).isEqualTo(90_000); assertThat(it.u16(20)).isEqualTo(0x55C4) }
        traks.getValue("soun").at("mdia/mdhd").let { assertThat(it.i32(12)).isEqualTo(16_000); assertThat(it.i32(16).toLong()).isEqualTo(soundLength) }
        val pictureLength = traks.getValue("vide").at("mdia/mdhd").i32(16)
        // The last picture lasts as long as the one before it, or until the sound is over.
        val pictures = samples(traks.getValue("vide"))
        assertThat(pictures.last().long).isEqualTo(maxOf(pictures[pictures.size - 2].long, soundLength * 90_000 / 16_000 - pictures.last().at))
        val mvhd = moov.one("mvhd")
        assertThat(mvhd.size).isEqualTo(108)
        assertThat(mvhd.i32(12)).isEqualTo(1_000)
        val (vide, soun) = listOf("vide", "soun").map { traks.getValue(it).one("tkhd") }
        assertThat(vide.i32(20)).isEqualTo(Math.round(pictureLength / 90.0).toInt())
        assertThat(soun.i32(20)).isEqualTo(Math.round(soundLength / 16.0).toInt())
        assertThat(mvhd.i32(16)).isEqualTo(maxOf(vide.i32(20), soun.i32(20)))
        assertThat(mvhd.i32(96)).isEqualTo(3)
    }

    @Test fun `what describes the picture`() {
        val vide = traks(make().file).getValue("vide")
        val tkhd = vide.one("tkhd")
        assertThat(tkhd.size).isEqualTo(92)
        assertThat(tkhd.i32(0)).isEqualTo(7)
        assertThat(tkhd.i32(12)).isEqualTo(1)
        assertThat(tkhd.u16(36)).isEqualTo(0)
        assertThat(listOf(tkhd.i32(76), tkhd.i32(80))).containsExactly(320 shl 16, 240 shl 16).inOrder()
        assertThat(vide.at("mdia/minf").boxes().map { it.type }).containsExactly("vmhd", "dinf", "stbl").inOrder()
        assertThat(vide.at("mdia/minf/vmhd").let { it.size to it.i32(0) }).isEqualTo(20 to 1)
        checkSameFile(vide)
        val stbl = vide.at("mdia/minf/stbl")
        assertThat(stbl.boxes().map { it.type }).containsExactly("stsd", "stts", "stss", "stsc", "stsz", "stco").inOrder()
        val stsd = stbl.one("stsd")
        assertThat(stsd.i32(4)).isEqualTo(1)
        val avc1 = stsd.boxes(8).single()
        assertThat(avc1.type).isEqualTo("avc1")
        assertThat(avc1.u16(6)).isEqualTo(1)
        assertThat(avc1.u16(24) to avc1.u16(26)).isEqualTo(320 to 240)
        assertThat(listOf(avc1.i32(28), avc1.i32(32))).containsExactly(0x480000, 0x480000)
        assertThat(listOf(avc1.u16(40), avc1.u16(74), avc1.u16(76))).containsExactly(1, 24, 0xFFFF).inOrder()
        val avcC = avc1.boxes(78).single()
        assertThat(avcC.type).isEqualTo("avcC")
        assertThat(avcC.bytes(0, avcC.size - 8)).isEqualTo(
            hex("0142C01EFFE1") + byteArrayOf(0, sps.size.toByte()) + sps + byteArrayOf(1, 0, pps.size.toByte()) + pps
        )
    }

    @Test fun `what describes the sound`() {
        val made = make()
        val soun = traks(made.file).getValue("soun")
        val tkhd = soun.one("tkhd")
        assertThat(tkhd.i32(12)).isEqualTo(2)
        assertThat(tkhd.u16(36)).isEqualTo(0x100)
        assertThat(tkhd.i32(76) or tkhd.i32(80)).isEqualTo(0)
        assertThat(soun.at("mdia/minf").boxes().map { it.type }).containsExactly("smhd", "dinf", "stbl").inOrder()
        assertThat(soun.at("mdia/minf/smhd").size).isEqualTo(16)
        checkSameFile(soun)
        val stbl = soun.at("mdia/minf/stbl")
        assertThat(stbl.boxes().map { it.type }).containsExactly("stsd", "stts", "stsc", "stsz", "stco").inOrder()
        assertThat(stbl.one("stts").table(2)).containsExactly(listOf(made.snds.size, 1_024))
        val mp4a = stbl.one("stsd").boxes(8).single()
        assertThat(mp4a.type).isEqualTo("mp4a")
        assertThat(listOf(mp4a.u16(6), mp4a.u16(16), mp4a.u16(18), mp4a.i32(24))).containsExactly(1, 1, 16, 16_000 shl 16).inOrder()
        val esds = mp4a.boxes(28).single()
        assertThat(esds.type).isEqualTo("esds")
        assertThat(esds.i32(0)).isEqualTo(0)
        // Each descriptor has to end exactly where the one it is in does.
        val b = esds.b.apply { position(4) }
        fun tag(expected: Int): ByteBuffer {
            assertThat(b.get().toInt()).isEqualTo(expected)
            val length = b.get().toInt()
            assertThat(length).isIn(1..b.remaining())
            return b.slice().apply { limit(length) }
        }
        val es = tag(3)
        assertThat(es.remaining()).isEqualTo(b.remaining())
        b.position(b.position() + 3)
        val config = tag(4)
        assertThat(config.remaining()).isEqualTo(13 + 2 + aac.size)
        assertThat(config.short.toInt()).isEqualTo(0x4015)
        assertThat((config.get().toInt() shl 16) + config.short).isEqualTo(made.snds.maxOf { it.frame.size })
        val (most, usual) = config.int to config.int
        assertThat(usual).isEqualTo(made.snds.sumOf { it.frame.size } * 8 * 16_000L / 1_024 / made.snds.size)
        assertThat(most).isAtLeast(usual)
        b.position(b.position() + 13)
        val setup = tag(5)
        assertThat(ByteArray(setup.remaining()).also { setup.get(it) }).isEqualTo(aac)
        b.position(b.position() + aac.size)
        assertThat(tag(6).let { it.remaining() to it.get().toInt() }).isEqualTo(1 to 2)
        assertThat(b.remaining()).isEqualTo(1)
    }

    private fun checkSameFile(trak: Box) {
        val dref = trak.at("mdia/minf/dinf/dref")
        assertThat(dref.i32(4)).isEqualTo(1)
        assertThat(dref.boxes(8).single().let { Triple(it.type, it.size, it.i32(0)) }).isEqualTo(Triple("url ", 12, 1))
    }

    @Test fun `all four turns`() {
        val one = 0x10000
        val matrices = mapOf(0 to listOf(one, 0, 0, one), 90 to listOf(0, one, -one, 0), 180 to listOf(-one, 0, 0, -one), 270 to listOf(0, -one, one, 0))
        for ((turn, m) in matrices) {
            val made = make(pictures = 3, turn = turn)
            assertThat((FilmReader().feed(made.file).first() as FilmReader.Part.Heading).turn).isEqualTo(turn)
            val matrix = { box: Box, at: Int -> List(9) { box.i32(at + 4 * it) } }
            val traks = traks(made.file)
            assertThat(matrix(traks.getValue("vide").one("tkhd"), 40)).isEqualTo(listOf(m[0], m[1], 0, m[2], m[3], 0, 0, 0, 0x40000000))
            val straight = listOf(one, 0, 0, 0, one, 0, 0, 0, 0x40000000)
            assertThat(matrix(traks.getValue("soun").one("tkhd"), 40)).isEqualTo(straight)
            assertThat(matrix(boxesOf(made.file, 0, made.file.size).last().one("mvhd"), 36)).isEqualTo(straight)
        }
        assertThrows(IllegalArgumentException::class.java) { writer(turn = 45) }
    }

    @Test fun `one picture, and pictures without sound`() {
        val w = writer()
        var file = w.heading() + w.picture(start + nal(5, 50), true, 0)!!
        file += w.end()
        traks(file).let {
            assertThat(it.keys).containsExactly("vide")
            assertThat(samples(it.getValue("vide")).single().long).isEqualTo(6_000)
        }
        val sounding = writer()
        file = sounding.heading() + sounding.picture(start + nal(5, 50), true, 0)!!
        repeat(10) { file += sounding.sound(ByteArray(20) { 1 }) }
        file += sounding.end()
        // It stays until the sound is over.
        assertThat(samples(traks(file).getValue("vide")).single().long).isEqualTo(10 * 1_024 * 90_000L / 16_000)
    }

    @Test fun `the length of a film does not wander off with rounding`() {
        val w = writer()
        var file = w.heading()
        val times = List(300) { it * 1_000_000L / 30 }
        times.forEach { file += w.picture(start + nal(5, 30), true, it)!! }
        file += w.end()
        assertThat(samples(traks(file).getValue("vide")).map { it.at }).isEqualTo(times.map { it * 9 / 100 })
    }

    // ---- what goes in ----

    @Test fun `start codes of either length, and only slices are kept`() {
        val (a, b) = nal(1, 40) to nal(1, 50)
        val sei = nal(6, 20); val aud = nal(9, 2)
        val given = short + aud + start + sps + short + pps + start + sei + short + a + start + b + byteArrayOf(0, 0)
        val w = writer()
        val parts = FilmReader().feed(w.heading() + w.picture(given, false, 0)!!)
        assertThat((parts[1] as FilmReader.Part.Picture).annexB).isEqualTo(start + a + start + b)
        assertThat(w.picture(start + sps + short + pps + start + sei, true, 0)).isNull()
        assertThat(w.picture(ByteArray(0), true, 0)).isNull()
        assertThat(w.picture(start, true, 0)).isNull()
        assertThat(w.picture(a, true, 0)).isNull()
        // What was not taken is not in the index either.
        val moov = w.end()
        assertThat(samples(boxesOf(moov, 0, moov.size).single().one("trak"))).hasSize(1)
    }

    @Test fun `the setup may have start codes, and be all in one`() {
        val plain = writer().heading()
        assertThat(FilmWriter(320, 240, 0, 16_000, 1, aac, start + sps, start + pps).heading()).isEqualTo(plain)
        val both = start + sps + short + pps
        assertThat(FilmWriter(320, 240, 0, 16_000, 1, aac, both, both).heading()).isEqualTo(plain)
        assertThrows(IllegalArgumentException::class.java) { FilmWriter(320, 240, 0, 16_000, 1, aac, pps, pps) }
    }

    @Test fun `times that go back are held where they were`() {
        val w = writer()
        val file = w.heading() + w.picture(start + nal(5, 30), true, 500)!! + w.picture(start + nal(1, 30), false, 400)!!
        assertThat(FilmReader().feed(file).drop(1).map { (it as FilmReader.Part.Picture).timeUs }).containsExactly(500L, 500L)
    }

    @Test fun `twenty seconds fit into a note`() {
        for (fps in listOf(15, 30)) {
            val w = writer()
            val cutter = Cutter()
            val pieces = ArrayList<ByteArray>()
            val all = ByteArrayOutputStream()
            fun put(b: ByteArray) { all.write(b); pieces += cutter.add(b) }
            put(w.heading())
            var sounds = 0
            for (n in 0 until 20 * fps) {
                val timeUs = n * 1_000_000L / fps + n % 7 * 300
                put(w.picture(start + nal(if (n % (2 * fps) == 0) 5 else 1, 200_000 / 8 / fps, seed = n), n % (2 * fps) == 0, timeUs)!!)
                while (sounds * 64_000L <= timeUs) { put(w.sound(ByteArray(192) { 7 })); sounds++ }
                if (n % (fps / 5) == 0) cutter.flush()?.let { pieces += it }
            }
            val moov = w.end()
            assertThat(moov.size).isAtMost(7 * NoteBook.PIECE)
            put(moov)
            cutter.flush()?.let { pieces += it }
            assertThat(pieces.size).isAtMost(NoteBook.MOST)
            assertThat(pieces.maxOf { it.size }).isAtMost(NoteBook.PIECE)
            assertThat(pieces.fold(ByteArrayOutputStream()) { o, p -> o.apply { write(p) } }.toByteArray()).isEqualTo(all.toByteArray())
        }
    }

    @Test fun `the cutter`() {
        val cutter = Cutter(4)
        assertThat(cutter.flush()).isNull()
        assertThat(cutter.add(byteArrayOf(1, 2, 3))).isEmpty()
        val full = cutter.add(byteArrayOf(4, 5, 6, 7, 8, 9))
        assertThat(full.map { it.toList() }).containsExactly(listOf<Byte>(1, 2, 3, 4), listOf<Byte>(5, 6, 7, 8)).inOrder()
        assertThat(cutter.flush()).isEqualTo(byteArrayOf(9))
        assertThat(cutter.flush()).isNull()
        // What was handed out is not written over.
        cutter.add(byteArrayOf(0, 0, 0, 0))
        assertThat(full[1]).isEqualTo(byteArrayOf(5, 6, 7, 8))
    }

    // ---- reading ----

    private fun FilmReader.all(file: ByteArray, most: Int) =
        file.indices.step(most).flatMap { feed(file.copyOfRange(it, minOf(it + most, file.size))) }

    @Test fun `everything comes back, however it is cut`() {
        val made = make()
        for (most in listOf(1, 7, NoteBook.PIECE, made.file.size)) {
            val parts = FilmReader().all(made.file, most)
            (parts.first() as FilmReader.Part.Heading).let {
                assertThat(listOf(it.width, it.height, it.turn, it.rate, it.channels)).containsExactly(320, 240, 0, 16_000, 1).inOrder()
                assertThat(it.aac).isEqualTo(aac); assertThat(it.sps).isEqualTo(sps); assertThat(it.pps).isEqualTo(pps)
            }
            assertThat(parts.last()).isEqualTo(FilmReader.Part.End)
            val units = parts.drop(1).dropLast(1)
            assertThat(units).hasSize(made.units.size)
            units.zip(made.units).forEach { (part, unit) ->
                if (unit is Made.Pic) {
                    part as FilmReader.Part.Picture
                    assertThat(part.annexB).isEqualTo(unit.nals.fold(ByteArray(0)) { all, one -> all + start + one })
                    assertThat(part.key).isEqualTo(unit.key)
                    assertThat(part.timeUs).isEqualTo(unit.timeUs)
                } else {
                    part as FilmReader.Part.Sound; unit as Made.Snd
                    assertThat(part.frame).isEqualTo(unit.frame)
                    assertThat(part.timeUs).isEqualTo(unit.timeUs)
                }
            }
        }
    }

    @Test fun `a unit is there with its last byte and not before`() {
        val w = writer()
        val file = w.heading() + w.picture(start + nal(5, 100), true, 0)!!
        val reader = FilmReader()
        assertThat(reader.feed(file.copyOf(file.size - 1))).hasSize(1)
        assertThat(reader.feed(byteArrayOf(file.last()))).hasSize(1)
        assertThat(reader.feed(ByteArray(0))).isEmpty()
    }

    private fun raw(type: String, inside: ByteArray, size: Int = 8 + inside.size): ByteArray =
        ByteBuffer.allocate(8 + inside.size).putInt(size).put(type.toByteArray()).put(inside).array()

    private fun heading(
        mark: String = "QFL1", width: Int = 320, height: Int = 240, turn: Int = 0, rate: Int = 16_000, channels: Int = 1,
        aac: ByteArray = this.aac, sps: ByteArray = this.sps, pps: ByteArray = this.pps, more: ByteArray = ByteArray(0),
    ) = raw("free", ByteBuffer.allocate(20 + aac.size + sps.size + pps.size + more.size).put(mark.toByteArray())
        .putShort(width.toShort()).putShort(height.toShort()).putShort(turn.toShort()).putInt(rate).put(channels.toByte())
        .put(aac.size.toByte()).put(aac).putShort(sps.size.toShort()).put(sps).putShort(pps.size.toShort()).put(pps).put(more).array())

    private fun unit(kind: Int, timeUs: Int, data: ByteArray) =
        raw("mdat", ByteBuffer.allocate(8 + data.size).putInt(kind).putInt(timeUs).put(data).array())

    private fun sized(nal: ByteArray, said: Int = nal.size) = ByteBuffer.allocate(4 + nal.size).putInt(said).put(nal).array()

    private val ftyp = raw("ftyp", ByteArray(24))

    private fun refused(what: String, file: ByteArray) {
        val reader = FilmReader()
        try { reader.feed(file) } catch (e: IOException) {
            // And nothing after it is looked at.
            assertThrows(IOException::class.java) { reader.feed(ByteArray(0)) }
            return
        }
        throw AssertionError("Taken: $what")
    }

    @Test fun `whether it can be played as it comes is told by its beginning`() {
        val file = make(pictures = 3).file
        assertThat(isLiveFilm(Cutter().add(file) + file.copyOf(1))).isTrue()
        assertThat(isLiveFilm(file.toList().chunked(7) { it.toByteArray() })).isTrue()
        // Android's own recorder has another box behind the first one, or the index in front.
        val other = file.copyOf().also { "mdat".toByteArray().copyInto(it, ByteBuffer.wrap(file).getInt(0) + 4) }
        assertThat(isLiveFilm(listOf(other))).isFalse()
        assertThat(isLiveFilm(listOf(Random(1).nextBytes(2_000)))).isFalse()
        assertThat(isLiveFilm(emptyList())).isFalse()
        assertThat(isLiveFilm(listOf(file.copyOf(20)))).isFalse()
    }

    @Test fun `each limit of the beginning`() {
        // First that what the others are made from is good.
        assertThat(FilmReader().feed(ftyp + heading())).hasSize(1)
        assertThat(FilmReader().feed(ftyp + heading(width = 1_920, height = 16, turn = 270, rate = 48_000, channels = 2))).hasSize(1)
        refused("no beginning", heading())
        refused("something else first", raw("moov", ByteArray(24)))
        refused("a long beginning", raw("ftyp", ByteArray(57)))
        refused("a beginning that only says it is long", raw("ftyp", ByteArray(0), size = Int.MAX_VALUE))
        refused("a size below nothing", raw("ftyp", ByteArray(0), size = -1))
        refused("a size of nothing", raw("ftyp", ByteArray(0), size = 0))
        refused("no heading", ftyp + unit(3 shl 24, 0, ByteArray(9)))
        refused("the end for a heading", ftyp + raw("moov", ByteArray(9)))
        refused("a long heading", ftyp + raw("free", ByteArray(0), size = 1_025))
        refused("another mark", ftyp + heading(mark = "QFL2"))
        refused("narrow", ftyp + heading(width = 15)); refused("wide", ftyp + heading(width = 1_921))
        refused("low", ftyp + heading(height = 15)); refused("high", ftyp + heading(height = 65_535))
        refused("a turn", ftyp + heading(turn = 45)); refused("another turn", ftyp + heading(turn = 360))
        refused("slow", ftyp + heading(rate = 7_999)); refused("fast", ftyp + heading(rate = 48_001)); refused("negative", ftyp + heading(rate = -1))
        refused("no channels", ftyp + heading(channels = 0)); refused("three channels", ftyp + heading(channels = 3))
        refused("no sound", ftyp + heading(aac = ByteArray(0)))
        refused("no SPS", ftyp + heading(sps = ByteArray(0))); refused("no PPS", ftyp + heading(pps = ByteArray(0)))
        refused("the wrong way round", ftyp + heading(sps = pps, pps = sps))
        refused("something behind it", ftyp + heading(more = ByteArray(1)))
        val cut = heading().let { raw("free", it.copyOfRange(8, it.size - 1)) }
        refused("cut short", ftyp + cut)
        refused("empty", ftyp + raw("free", ByteArray(0)))
    }

    @Test fun `each limit of a unit`() {
        val begun = ftyp + heading()
        val key = 1 shl 24; val picture = 2 shl 24; val sound = 3 shl 24
        val slice = nal(1, 30)
        fun taken(file: ByteArray) = assertThat(FilmReader().feed(begun + file)).isNotEmpty()
        taken(unit(key, 60_000_000, sized(slice)) + unit(sound, 60_000_000, ByteArray(4_096 - 16)))
        taken(unit(picture, 0, sized(nal(1, 256 * 1_024 - 20))))
        // Each track has a time of its own.
        taken(unit(picture, 5, sized(slice)) + unit(sound, 0, ByteArray(9)) + unit(picture, 5, sized(slice)))

        refused("another box", begun + raw("free", ByteArray(9)))
        refused("a second heading", begun + heading())
        refused("a big picture", begun + unit(picture, 0, sized(nal(1, 256 * 1_024 - 19))))
        refused("one that only says so", begun + raw("mdat", ByteArray(0), size = 256 * 1_024 + 1))
        refused("a long size", begun + raw("mdat", ByteArray(16), size = 1))
        refused("much sound", begun + unit(sound, 0, ByteArray(4_096 - 15)))
        refused("no sound in it", begun + unit(sound, 0, ByteArray(0)))
        refused("no picture in it", begun + unit(picture, 0, ByteArray(0)))
        refused("no kind", begun + unit(0, 0, sized(slice)))
        refused("another kind", begun + unit(4 shl 24, 0, sized(slice)))
        refused("something where nothing is", begun + unit(picture + 1, 0, sized(slice)))
        refused("a long one", begun + unit(sound, 60_000_001, ByteArray(9)))
        refused("a time beyond all", begun + unit(sound, -1, ByteArray(9)))
        refused("pictures going back", begun + unit(key, 6, sized(slice)) + unit(picture, 5, sized(slice)))
        refused("sound going back", begun + unit(sound, 6, ByteArray(9)) + unit(sound, 5, ByteArray(9)))
        refused("a NAL too long", begun + unit(key, 0, sized(slice, said = 31)))
        refused("a NAL too short", begun + unit(key, 0, sized(slice, said = 29)))
        refused("one of nothing", begun + unit(key, 0, sized(slice) + ByteArray(4)))
        refused("one below nothing", begun + unit(key, 0, sized(slice, said = -4)))
        refused("one as long as can be", begun + unit(key, 0, sized(slice, said = Int.MAX_VALUE)))
        refused("an SPS among them", begun + unit(key, 0, sized(sps)))
        refused("an end of nothing", begun + raw("moov", ByteArray(0), size = 7))
    }

    @Test fun `after the end nothing matters`() {
        val reader = FilmReader()
        assertThat(reader.feed(ftyp + heading() + raw("moov", ByteArray(0), size = 9_999))).hasSize(2)
        assertThat(reader.feed(Random(1).nextBytes(5_000))).isEmpty()
    }

    @Test(timeout = 60_000) fun `damage never hangs, nor does anything but IOException come of it`() {
        val good = make(pictures = 12).file
        val random = Random(5)
        repeat(3_000) { n ->
            val bad = good.copyOf(if (n % 4 == 0) random.nextInt(good.size) else good.size)
            // Most of it in the beginning, where the most can go wrong.
            repeat(1 + random.nextInt(4)) { if (bad.isNotEmpty()) bad[random.nextInt(if (n % 2 == 0) minOf(200, bad.size) else bad.size)] = random.nextInt().toByte() }
            try { FilmReader().all(bad, 1 + random.nextInt(NoteBook.PIECE)) } catch (_: IOException) {}
        }
        repeat(500) { try { FilmReader().feed(random.nextBytes(500)) } catch (_: IOException) {} }
    }
}
