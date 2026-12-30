package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.json.JSONObject
import org.junit.Test

class VaultTest {

    private class Disk : VaultStore {
        val about = LinkedHashMap<String, String>()
        val bodies = HashMap<String, List<ByteArray>>()
        var full = false
        var noAbout = false
        var shut = false
        override fun load(): List<Kept> { if (shut) throw java.io.IOException("shut"); return about.values.map { Kept.fromJson(JSONObject(it)) } }
        override fun body(id: String) = bodies[id].orEmpty()
        override fun saveBody(id: String, packets: List<ByteArray>): Boolean { if (!full) bodies[id] = packets; return !full }
        override fun save(kept: Kept): Boolean { if (full || noAbout) return false; about[kept.id] = kept.toJson().toString(); return true }
        var garbled = 0
        override fun reads(kept: Kept) = if (garbled > 0) { garbled--; false } else about[kept.id] == kept.toJson().toString()
        override fun delete(id: String) { about.remove(id); bodies.remove(id); file(id).delete() }
        val dir = java.nio.file.Files.createTempDirectory("vault").toFile().apply { deleteOnExit() }
        var room = Long.MAX_VALUE
        override fun file(id: String) = java.io.File(dir, id)
        override fun hasRoom(more: Long) = !full && more < room
    }

    private val disk = Disk()
    private var now = 1_000L
    private val vault = Vault(disk) { now }
    private val sound = listOf(byteArrayOf(1, 2), byteArrayOf(3))
    private fun message(id: String = "m", kind: Kind = Kind.VOICE, mine: Boolean = false, heard: Boolean = false) =
        Note(id, "bee", mine, at = 500, quality = Quality.HIGH, count = 2, total = 2, heard = heard, kind = kind, videoMs = if (kind == Kind.VIDEO) 4_000 else 0, fadeMs = 60_000)
    private fun again() = Vault(disk) { now }.apply { open() }
    private val all get() = vault.kept.value!!

    @Test fun `what cannot be read again is not said to be saved, and a second look is taken first`() {
        disk.garbled = 1
        assertThat(vault.keep(message("one"), "Bee", sound)).isEqualTo(Vault.Saved.SAVED)
        disk.garbled = 2
        assertThat(vault.keep(message("two"), "Bee", sound)).isEqualTo(Vault.Saved.NOT_KEPT)
        disk.garbled = 2
        assertThat(vault.write(null, "words")).isEqualTo(Vault.Saved.NOT_KEPT)
        assertThat(all.map { it.source }).containsExactly("one")
        assertThat(disk.about).hasSize(1)
        assertThat(disk.bodies).hasSize(1)
        assertThat(vault.keep(message("two"), "Bee", sound)).isEqualTo(Vault.Saved.SAVED)
    }

    @Test fun `a copy says who and when, and nothing that ties it to the contact`() {
        assertThat(vault.keep(message(), "Bee", sound, wave = "00ff")).isEqualTo(Vault.Saved.SAVED)
        val kept = again().kept.value!!.single()
        assertThat(kept).isEqualTo(all.single())
        assertThat(kept.with).isEqualTo("Bee")
        assertThat(kept.note.at).isEqualTo(500)
        assertThat(kept.note.contactId).isEmpty()
        assertThat(kept.note.fadeMs).isEqualTo(0)
        assertThat(kept.id).isNotEqualTo("m")
        assertThat(kept.note.durationMs).isEqualTo(120)
        assertThat(kept.own).isFalse()
        assertThat(vault.body(kept.id)).isEqualTo(sound)
    }

    @Test fun `the same message is kept once, until its copy is deleted`() {
        vault.keep(message(), "Bee", sound)
        assertThat(vault.keep(message(), "Bee", sound)).isEqualTo(Vault.Saved.ALREADY)
        assertThat(again().keep(message(), "Bee", sound)).isEqualTo(Vault.Saved.ALREADY)
        vault.delete(all.single().id)
        assertThat(disk.about).isEmpty()
        assertThat(disk.bodies).isEmpty()
        assertThat(vault.keep(message(), "Bee", sound)).isEqualTo(Vault.Saved.SAVED)
    }

    @Test fun `what is written can be changed, and comes to the top`() {
        vault.write(null, "milk")
        now = 2_000; vault.write(null, "bread")
        val milk = all.last().id
        now = 3_000; vault.write(milk, "milk and honey")
        assertThat(all.map { it.text }).containsExactly("milk and honey", "bread").inOrder()
        assertThat(again().kept.value).isEqualTo(all)
        // Looked at and closed: it does not move.
        now = 4_000; vault.write(all.last().id, "bread")
        assertThat(all.first().text).isEqualTo("milk and honey")
    }

    @Test fun `a note deleted while it was being written is not lost`() {
        vault.write(null, "a")
        val id = all.single().id
        vault.delete(id)
        vault.write(id, "a b")
        assertThat(all.single().text).isEqualTo("a b")
    }

    @Test fun `a typed message that was saved is not written over`() {
        vault.keep(message(kind = Kind.TEXT), "Bee", emptyList(), text = "hello")
        vault.write(all.single().id, "other words")
        assertThat(all.map { it.text }).containsExactly("hello", "other words")
        assertThat(disk.bodies).isEmpty()
    }

    @Test fun `a full phone says so and leaves nothing half there`() {
        vault.write(null, "old")
        disk.noAbout = true
        assertThat(vault.keep(message(), "Bee", sound)).isEqualTo(Vault.Saved.FULL)
        assertThat(vault.write(all.single().id, "new")).isEqualTo(Vault.Saved.FULL)
        disk.noAbout = false; disk.full = true
        assertThat(vault.speak(sound, Quality.HD, 900, "")).isEqualTo(Vault.Saved.FULL)
        disk.full = false
        assertThat(all.single().text).isEqualTo("old")
        assertThat(disk.bodies).isEmpty()
        assertThat(vault.keep(message(), "Bee", sound)).isEqualTo(Vault.Saved.SAVED)
    }

    @Test fun `one that cannot be opened now is not taken for an empty one`() {
        vault.write(null, "a")
        disk.shut = true
        val later = Vault(disk) { now }
        assertThat(runCatching { later.write(null, "b") }.isFailure).isTrue()
        assertThat(later.kept.value).isNull()
        disk.shut = false
        later.write(null, "b")
        assertThat(later.kept.value!!.map { it.text }).containsExactly("a", "b")
    }

    @Test fun `a video of theirs stays unopened until it is played`() {
        vault.keep(message(kind = Kind.VIDEO), "Bee", sound)
        assertThat(all.single().note.heard).isFalse()
        assertThat(all.single().note.durationMs).isEqualTo(4_000)
        vault.opened(all.single().id)
        assertThat(again().kept.value!!.single().note.heard).isTrue()
    }

    @Test fun `only what is all here can be kept, files too`() {
        assertThat(message().keepable).isTrue()
        assertThat(message().copy(count = 1).keepable).isFalse()
        assertThat(message().copy(total = -1).keepable).isFalse()
        assertThat(message().copy(burned = true).keepable).isFalse()
        assertThat(message(kind = Kind.FILE).keepable).isTrue()
    }

    @Test fun `bars come back as they were drawn`() {
        val bars = barsOf(listOf(0f, .2f, 1f, .4f), 2)
        assertThat(bars.toList()).containsExactly(.2f, 1f).inOrder()
        assertThat(barsFrom(written(bars)).toList()).containsExactly(.2f, 1f).inOrder()
        assertThat(barsOf(listOf(.5f), 4).toList()).containsExactly(.5f, .5f, .5f, .5f)
        assertThat(barsOf(emptyList(), 3).toList()).containsExactly(0f, 0f, 0f)
        assertThat(barsFrom("")).isEmpty()
    }

    // ---- files ----

    private fun some(size: Int) = ByteArray(size).also { java.util.Random(size.toLong()).nextBytes(it) }
    /** As a cloud or a slow card does: never as much at once as was asked for. */
    private class Dripping(private val bytes: ByteArray, private val failAt: Int = Int.MAX_VALUE) : java.io.InputStream() {
        private var at = 0
        var closed = false
        override fun read() = error("one at a time")
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (at >= failAt) throw java.io.IOException("line lost")
            if (at == bytes.size) return -1
            val n = minOf(len, 7_001, bytes.size - at)
            bytes.copyInto(b, off, at, at + n); at += n
            return n
        }
        override fun close() { closed = true }
    }
    private fun bring(bytes: ByteArray, said: Long? = bytes.size.toLong(), going: (Long) -> Boolean = { true }) =
        vault.bring("report.pdf", "application/pdf", said, { Dripping(bytes) }, going = going)
    private val files get() = disk.dir.listFiles()!!.toList()

    @Test fun `a file comes out exactly as it went in, whatever its size`() {
        val piece = SealedFile.PIECE
        for (size in listOf(1, 5_000, piece - 1, piece, piece + 1, 3 * piece, 3 * piece + 17)) {
            assertThat(bring(some(size))).isEqualTo(Vault.Saved.SAVED)
            val kept = again().kept.value!!.single()
            assertThat(kept.note.name).isEqualTo("report.pdf")
            assertThat(kept.mime).isEqualTo("application/pdf")
            assertThat(kept.note.size).isEqualTo(size)
            assertThat(kept.own).isTrue()
            again().openFile(kept.id).use { file ->
                assertThat(file.bytes()).isEqualTo(some(size))
                val out = java.io.ByteArrayOutputStream()
                file.copyTo(out)
                assertThat(out.toByteArray()).isEqualTo(some(size))
            }
            vault.delete(kept.id)
            assertThat(files).isEmpty()
        }
    }

    @Test fun `it can be read from anywhere, also over the edge of a piece`() {
        val whole = some(2 * SealedFile.PIECE + 100)
        bring(whole)
        vault.openFile(all.single().id).use { file ->
            val into = ByteArray(300)
            for (from in listOf(0, SealedFile.PIECE - 150, 2 * SealedFile.PIECE, 17, whole.size - 100)) {
                val n = file.read(from.toLong(), into)
                assertThat(n).isEqualTo(minOf(300, whole.size - from))
                assertThat(into.copyOf(n)).isEqualTo(whole.copyOfRange(from, from + n))
            }
            assertThat(file.read(whole.size.toLong(), into)).isEqualTo(0)
        }
    }

    @Test fun `nothing of it can be read on the disk, and nothing in it changed unseen`() {
        val whole = ByteArray(SealedFile.PIECE + 40) { 'a'.code.toByte() }
        bring(whole)
        val id = all.single().id
        val sealed = disk.file(id).readBytes()
        assertThat(String(sealed, Charsets.ISO_8859_1)).doesNotContain("aaaaaaaa")
        fun opens() = runCatching { vault.openFile(id).use { it.bytes() } }.isSuccess
        assertThat(opens()).isTrue()
        disk.file(id).writeBytes(sealed.copyOf().also { it[SealedFile.PIECE + 20] = (it[SealedFile.PIECE + 20] + 1).toByte() })
        assertThat(opens()).isFalse()
        disk.file(id).writeBytes(sealed.copyOf(sealed.size - 1))
        assertThat(opens()).isFalse()
        disk.file(id).delete()
        assertThat(opens()).isFalse()
    }

    @Test fun `one that did not come whole is not said to be saved, and leaves nothing`() {
        val whole = some(SealedFile.PIECE * 2)
        assertThat(bring(whole, said = whole.size + 1L)).isEqualTo(Vault.Saved.UNREADABLE)
        assertThat(vault.bring("a", "", null, { Dripping(whole, failAt = 300_000) })).isEqualTo(Vault.Saved.UNREADABLE)
        assertThat(vault.bring("a", "", null, { throw java.io.FileNotFoundException() })).isEqualTo(Vault.Saved.UNREADABLE)
        assertThat(vault.bring("a", "", null, { throw SecurityException() })).isEqualTo(Vault.Saved.UNREADABLE)
        assertThat(bring(ByteArray(0))).isEqualTo(Vault.Saved.EMPTY)
        assertThat(bring(whole) { it < SealedFile.PIECE * 2 }).isEqualTo(Vault.Saved.STOPPED)
        // Also while it is being read back.
        assertThat(bring(whole) { it < SealedFile.PIECE * 3 }).isEqualTo(Vault.Saved.STOPPED)
        disk.noAbout = true
        assertThat(bring(whole)).isEqualTo(Vault.Saved.FULL)
        assertThat(all).isEmpty()
        assertThat(files).isEmpty()
        assertThat(disk.about).isEmpty()
    }

    @Test fun `without room it is not even begun, and stops when the room runs out`() {
        val whole = some(SealedFile.PIECE * 2)
        disk.room = whole.size.toLong()
        val from = Dripping(whole)
        assertThat(vault.bring("a", "", whole.size.toLong(), { error("not to be opened") })).isEqualTo(Vault.Saved.FULL)
        disk.room = Long.MAX_VALUE
        assertThat(vault.bring("a", "", null, { from }) { disk.full = true; true }).isEqualTo(Vault.Saved.FULL)
        assertThat(from.closed).isTrue()
        assertThat(files).isEmpty()
    }

    @Test fun `more than was said is fine, and a larger size is the true one`() {
        assertThat(bring(some(500), said = 100)).isEqualTo(Vault.Saved.SAVED)
        assertThat(all.single().note.size).isEqualTo(500)
    }

    @Test fun `a file that came with a message is kept once and says from whom`() {
        fun keep() = vault.bring("a.txt", "text/plain", 3, { byteArrayOf(1, 2, 3).inputStream() }, with = "Bee", source = "m", mine = false, at = 77)
        assertThat(keep()).isEqualTo(Vault.Saved.SAVED)
        assertThat(keep()).isEqualTo(Vault.Saved.ALREADY)
        assertThat(files).hasSize(1)
        assertThat(all.single().with).isEqualTo("Bee")
        assertThat(all.single().own).isFalse()
        assertThat(all.single().note.at).isEqualTo(77)
    }

    @Test fun `each has its own key, so the same file twice does not look the same`() {
        bring(some(1_000)); bring(some(1_000))
        assertThat(all.map { it.key }.toSet()).hasSize(2)
        assertThat(files[0].readBytes()).isNotEqualTo(files[1].readBytes())
    }

    @Test fun `text is read as it was written, and what is no text is not shown as if`() {
        assertThat(plainText("Grüße, 東京".toByteArray())).isEqualTo("Grüße, 東京")
        assertThat(plainText(byteArrayOf(0xEF.toByte(), 0xBB.toByte(), 0xBF.toByte()) + "hi".toByteArray())).isEqualTo("hi")
        assertThat(plainText(byteArrayOf(0xFF.toByte(), 0xFE.toByte()) + "hé".toByteArray(Charsets.UTF_16LE))).isEqualTo("hé")
        assertThat(plainText("Grüße".toByteArray(Charsets.ISO_8859_1))).isNull()
        assertThat(plainText(byteArrayOf(65, 0, 66))).isNull()
        assertThat(plainText(ByteArray(0))).isEmpty()
    }
}
