package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** What is kept in memory and what on disk, with nobody on the line. */
class NoteBookTest {

    private class Disk : NoteStore {
        val about = HashMap<String, Note>()
        val sound = HashMap<String, List<ByteArray>>()
        var full = false
        var reads = 0
        /** Saves that have to outlast a flat battery. */
        val lasting = ArrayList<String>()
        var shut = false
        override fun load(): List<Note> { if (shut) throw java.io.IOException("shut"); return about.values.toList() }
        override fun audio(id: String): List<ByteArray> { reads++; return sound[id].orEmpty() }
        override fun saveAudio(id: String, packets: List<ByteArray>, lasting: Boolean): Boolean {
            if (!full) { sound[id] = packets.toList(); if (lasting) this.lasting += "sound $id" }
            return !full
        }
        override fun saveNote(note: Note, lasting: Boolean): Boolean {
            if (!full) { about[note.id] = note; if (lasting) this.lasting += "note ${note.id}" }
            return !full
        }
        override fun deleteAudio(id: String) { sound.remove(id) }
        override fun delete(id: String) { sound.remove(id); about.remove(id) }
        override fun hasRoom() = true
    }

    private val disk = Disk()
    private val book = NoteBook(disk) { 1_000 }
    private fun packets(from: Int, until: Int) = (from until until).map { byteArrayOf(it.toByte()) }
    private fun offered(id: String, total: Int, from: String = "them"): Int? {
        book.incoming(id, from, Quality.STANDARD, 1_000, heard = false)
        return book.ended(id, total)
    }

    @Test fun `of many notes begun at once only a few stay in memory, and each can go on`() {
        val ids = (1..8).map { "n$it" }
        for (id in ids) { assertThat(offered(id, 100)).isEqualTo(0); book.more(id, "them", 0, packets(0, 10)) }
        // The first four were written down to make way.
        for (id in ids.take(4)) assertThat(disk.sound[id]).hasSize(10)
        for (id in ids.drop(4)) assertThat(disk.sound[id]).isEmpty()
        for (id in ids) assertThat(book.more(id, "them", 10, packets(10, 100))).isEqualTo(100)
        for (id in ids) assertThat(disk.sound[id]!!.map { it[0].toInt() }).isEqualTo((0 until 100).toList())
    }

    @Test fun `four at once are not read again for every lot`() {
        val ids = (1..4).map { "n$it" }
        ids.forEach { offered(it, 100) }
        for (start in 0 until 100 step 10) ids.forEach { book.more(it, "them", start, packets(start, start + 10)) }
        assertThat(disk.reads).isEqualTo(4)
        assertThat(book.notes.value.all { it.whole }).isTrue()
    }

    @Test fun `what is new of one is there as it grows and once it is whole, and with nothing new the disk is not read`() {
        fun from(start: Int) = book.from("n", start).map { it[0].toInt() }
        book.incoming("n", "them", Quality.STANDARD, 1_000, heard = false)
        assertThat(from(0)).isEmpty()
        packets(0, 7).forEach { book.append("n", it) }
        assertThat(from(0)).isEqualTo((0..6).toList())
        assertThat(from(5)).containsExactly(5, 6).inOrder()
        book.ended("n", 7)
        assertThat(from(7) + from(9)).isEmpty()
        assertThat(disk.reads).isEqualTo(0)
        assertThat(from(4)).containsExactly(4, 5, 6).inOrder()
        assertThat(book.from("nobody's", 0)).isEmpty()
    }

    @Test fun `one person's notes do not push out another's`() {
        offered("other", 100, from = "somebody else"); book.more("other", "somebody else", 0, packets(0, 10))
        for (n in 1..8) { offered("n$n", 100); book.more("n$n", "them", 0, packets(0, 10)) }
        assertThat(disk.sound["other"]).isEmpty()
    }

    @Test fun `what was fetched is written down when the line goes`() {
        offered("n", 100); book.more("n", "them", 0, packets(0, 30))
        book.lineEnded("them")
        assertThat(disk.sound["n"]).hasSize(30)
        assertThat(disk.about["n"]!!.count).isEqualTo(30)
    }

    @Test fun `a note that cannot be saved can be played, and counts as here only once it is saved`() {
        disk.full = true
        assertThat(offered("n", 20)).isNull()
        disk.full = false
        assertThat(book.ended("n", 20)).isEqualTo(0)
        disk.full = true
        assertThat(book.more("n", "them", 0, packets(0, 20))).isNull()
        assertThat(book.audio("n")).hasSize(20)
        assertThat(disk.about["n"]!!.whole).isFalse()
        // Neither a packet sent twice nor another offer makes it so.
        assertThat(book.more("n", "them", 0, packets(0, 20))).isNull()
        assertThat(book.ended("n", 20)).isNull()
        disk.full = false
        assertThat(book.ended("n", 20)).isEqualTo(20)
        assertThat(disk.sound["n"]).hasSize(20)
        assertThat(disk.about["n"]!!.whole).isTrue()
    }

    @Test fun `what was cut off and could not be saved can be burned, but not what is being spoken`() {
        book.incoming("n", "them", Quality.STANDARD, 1_000, heard = true)
        repeat(20) { book.append("n", byteArrayOf(1)) }
        assertThat(book.burn("n")).isFalse()
        disk.full = true
        book.interrupted("n")
        assertThat(book.burn("n")).isTrue()
        assertThat(book.notes.value).isEmpty()
    }

    @Test fun `notes that open late bring back nothing that was burned meanwhile, and disturb nothing new`() {
        for (id in listOf("a", "b")) { offered(id, 20); book.more(id, "them", 0, packets(0, 20)) }
        offered("c", 20, from = "gone"); book.more("c", "gone", 0, packets(0, 20))
        disk.shut = true
        val later = NoteBook(disk) { 1_000 }
        assertThat(runCatching { later.load() }.isFailure).isTrue()
        later.forget("a", "them")
        later.forgetAll("gone")
        val mine = later.begin("them", Quality.STANDARD)
        disk.shut = false
        later.load()
        assertThat(later.opened).isTrue()
        assertThat(later.notes.value.map { it.id }).containsExactly("b", mine)
        assertThat(disk.about.keys).containsExactly("b", mine)
        repeat(20) { later.append(mine, byteArrayOf(1)) }
        assertThat(later.finish(mine)).isEqualTo(20)
    }

    @Test fun `on a full disk too only a few stay in memory`() {
        val ids = (1..8).map { "n$it" }
        ids.forEach { offered(it, 100) }
        disk.full = true
        ids.forEach { book.more(it, "them", 0, packets(0, 10)) }
        // The others are unknown now, and will be offered afresh.
        assertThat(book.notes.value.map { it.id }).containsExactlyElementsIn(ids.drop(4))
    }

    @Test fun `hearing a note that could not be saved saves its sound first`() {
        offered("n", 20)
        disk.full = true
        book.more("n", "them", 0, packets(0, 20))
        disk.full = false
        book.heard("n")
        assertThat(disk.sound["n"]).hasSize(20)
        assertThat(disk.about["n"]!!.heard).isTrue()
    }

    @Test fun `sound that is shorter than was written down is asked for from where it stops`() {
        offered("n", 100); book.more("n", "them", 0, packets(0, 60)); book.lineEnded("them")
        disk.sound["n"] = disk.sound["n"]!!.take(50)
        assertThat(book.more("n", "them", 60, packets(60, 70))).isEqualTo(50)
        assertThat(book.more("n", "them", 50, packets(50, 100))).isEqualTo(100)
        assertThat(disk.sound["n"]!!.map { it[0].toInt() }).isEqualTo((0 until 100).toList())
    }

    @Test fun `a note is safe from a flat battery before anybody is told that it is here`() {
        offered("n", 60)
        disk.lasting.clear()
        book.more("n", "them", 0, packets(0, 50))
        assertThat(disk.sound["n"]).hasSize(50)
        assertThat(disk.lasting).isEmpty()
        book.more("n", "them", 50, packets(50, 60))
        assertThat(disk.lasting).containsExactly("sound n", "note n").inOrder()
    }

    @Test fun `when a note was done with, and what was asked about it, are kept`() {
        val note = Note("n", "them", mine = false, at = 5, quality = Quality.HD, count = 9, total = 9, heard = true, doneAt = 77, fadeMs = 88)
        assertThat(Note.fromJson(note.toJson())).isEqualTo(note)
        assertThat(Note.fromJson(note.copy(doneAt = 0, fadeMs = 0).toJson()).doneAt).isEqualTo(0)
    }

    @Test fun `nobody is told that a note will go if that could not be written down`() {
        offered("n", 10); book.more("n", "them", 0, packets(0, 10))
        // Before the notes have been opened, one from before may not be known yet.
        assertThat(book.fade("n", "them", 5)).isFalse()
        book.load()
        disk.full = true; assertThat(book.fade("n", "them", 5)).isFalse()
        disk.full = false; assertThat(book.fade("n", "them", 5)).isTrue()
        assertThat(disk.about["n"]!!.fadeMs).isEqualTo(5)
        // Somebody else cannot ask it.
        assertThat(book.fade("n", "other", 1)).isTrue()
        assertThat(book.of("n")!!.fadeMs).isEqualTo(5)
        assertThat(book.due(0)).isEmpty()
        book.heard("n"); assertThat(book.of("n")!!.doneAt).isEqualTo(Note.IN_PART)
        book.finished("n"); assertThat(book.of("n")!!.doneAt).isEqualTo(1_000)
        book.unheard("n"); assertThat(book.of("n")!!.doneAt).isEqualTo(0)
    }

    @Test fun `asked by the other phone, one heard before this was written down gets its full time from now`() {
        disk.sound["old"] = packets(0, 9)
        disk.about["old"] = Note("old", "them", mine = false, at = 5, quality = Quality.STANDARD, count = 9, total = 9, heard = true)
        book.load()
        assertThat(book.due(900).map { it.id }).containsExactly("old")
        assertThat(book.fade("old", "them", 900)).isTrue()
        assertThat(disk.about["old"]!!.doneAt).isEqualTo(1_000)
        assertThat(book.due(0)).isEmpty()
    }

    @Test fun `only one played to its end has a time that runs`() {
        offered("n", 10); book.more("n", "them", 0, packets(0, 6))
        // The end of what was here is not the end of it.
        book.heard("n"); book.more("n", "them", 6, packets(6, 10)); book.finished("n", 6)
        assertThat(book.of("n")!!.waiting).isTrue()
        book.heard("n"); book.finished("n", 6)
        assertThat(book.of("n")!!.heard).isTrue()
        assertThat(disk.about["n"]!!.doneAt).isEqualTo(Note.IN_PART)
        assertThat(book.due(1)).isEmpty()
        book.finished("n", 10)
        assertThat(disk.about["n"]!!.doneAt).isEqualTo(1_000)
        // Played again: its time does not begin again.
        book.heard("n"); book.finished("n", 10)
        assertThat(book.of("n")!!.doneAt).isEqualTo(1_000)
    }

    // ---- videos that come and go as they are recorded ----

    private fun coming(id: String) = assertThat(book.incoming(id, "them", Quality.STANDARD, 1_000, heard = false, Kind.VIDEO)).isTrue()

    @Test fun `of a video still being recorded pieces are taken only as they are sent live`() {
        coming("v")
        assertThat(book.more("v", "them", 0, packets(0, 10))).isEqualTo(0)
        assertThat(book.more("v", "them", 0, packets(0, 10), live = true)).isEqualTo(10)
        // Not in their place.
        assertThat(book.more("v", "them", 12, packets(12, 14), live = true)).isEqualTo(10)
        assertThat(book.of("v")!!.playable).isFalse()
        assertThat(book.ended("v", 12, 7_000)).isEqualTo(10)
        assertThat(book.of("v")!!.videoMs).isEqualTo(7_000)
        assertThat(book.more("v", "them", 10, packets(10, 12))).isEqualTo(12)
        assertThat(disk.about["v"]!!.let { it.whole && it.videoMs == 7_000L }).isTrue()
        assertThat(disk.sound["v"]!!.map { it[0].toInt() }).isEqualTo((0 until 12).toList())
        // An offer that does not say how long it runs takes nothing back.
        book.ended("v", 12)
        assertThat(book.of("v")!!.videoMs).isEqualTo(7_000)
    }

    @Test fun `a video watched as it comes in stays watched, and is new again if the rest comes later`() {
        coming("v")
        book.more("v", "them", 0, packets(0, 10), live = true)
        book.heard("v")
        book.more("v", "them", 10, packets(10, 20), live = true)
        assertThat(book.of("v")!!.let { it.heard && it.doneAt == Note.IN_PART }).isTrue()
        book.interrupted("v")
        assertThat(disk.sound["v"]).hasSize(20)
        assertThat(book.ended("v", 30, 5_000)).isEqualTo(20)
        book.more("v", "them", 20, packets(20, 30))
        assertThat(book.of("v")!!.let { it.waiting && it.doneAt == 0L }).isTrue()
    }

    @Test fun `a video that never ends is taken only up to a point`() {
        coming("v")
        assertThat(book.more("v", "them", 0, packets(0, NoteBook.MOST + 1), live = true)).isEqualTo(NoteBook.MOST)
        assertThat(book.more("v", "them", NoteBook.MOST, packets(0, 5), live = true)).isEqualTo(NoteBook.MOST)
        assertThat(book.ended("v", NoteBook.MOST)).isEqualTo(NoteBook.MOST)
    }

    @Test fun `a video recorded here is a note once it has ended, however short`() {
        val id = book.begin("them", Quality.STANDARD, Kind.VIDEO, 77)
        book.append(id, byteArrayOf(1))
        assertThat(book.undelivered("them")).isEmpty()
        assertThat(book.burn(id)).isFalse()
        book.finishFilm(id, 600)
        val note = book.undelivered("them").single()
        assertThat(note).isEqualTo(Note(id, "them", mine = true, at = 77, quality = Quality.STANDARD, count = 1, total = 1, kind = Kind.VIDEO, videoMs = 600))
        assertThat(disk.about[id]).isEqualTo(note)
        assertThat(disk.sound[id]).hasSize(1)
        // One with nothing in it, and one that was burned with its channel meanwhile.
        val empty = book.begin("them", Quality.STANDARD, Kind.VIDEO)
        book.finishFilm(empty, 0)
        val gone = book.begin("other", Quality.STANDARD, Kind.VIDEO)
        book.forgetAll("other"); book.append(gone, byteArrayOf(1)); book.finishFilm(gone, 600)
        assertThat(disk.about.keys).containsExactly(id)
        assertThat(disk.sound.keys).containsExactly(id)
    }

    @Test fun `a video that arrived but could not be saved here is not taken from them after a restart`() {
        val id = book.begin("them", Quality.STANDARD, Kind.VIDEO)
        repeat(60) { book.append(id, byteArrayOf(1)) }
        disk.full = true
        assertThat(book.finishFilm(id, 5_000)).isFalse()
        // It is still here to be sent.
        assertThat(book.audio(id)).hasSize(60)
        book.delivered(id)
        assertThat(book.of(id)!!.delivered).isTrue()
        val later = NoteBook(disk) { 1_000 }
        later.load()
        assertThat(later.of(id)).isNull()
        assertThat(later.burned("them")).isEmpty()
    }

    @Test fun `after a crash a voice keeps what there was, and of a video only the word that it is gone`() {
        val voice = book.begin("them", Quality.STANDARD)
        val film = book.begin("them", Quality.STANDARD, Kind.VIDEO)
        repeat(60) { book.append(voice, byteArrayOf(1)); book.append(film, byteArrayOf(1)) }
        // Nothing of this one had been written down, but the other phone may have some.
        val early = book.begin("them", Quality.STANDARD, Kind.VIDEO)
        val brushed = book.begin("them", Quality.STANDARD)
        val later = NoteBook(disk) { 1_000 }
        later.load()
        assertThat(later.notes.value.map { it.id }).containsExactly(voice)
        assertThat(later.of(voice)!!.let { it.whole && it.count == 50 }).isTrue()
        assertThat(later.burned("them").map { it.id }).containsExactly(film, early)
        assertThat(disk.sound.keys).containsExactly(voice)
        assertThat(disk.about.keys).containsExactly(voice, film, early)
        assertThat(disk.about[film]!!.let { it.burned && it.count == 0 && it.total == 0 }).isTrue()
        assertThat(later.of(brushed)).isNull()
        // Once more, before the other phone could be told.
        val again = NoteBook(disk) { 1_000 }
        again.load()
        assertThat(again.burned("them")).hasSize(2)
        again.forget(film, "them"); again.forget(early, "them")
        assertThat(disk.about.keys).containsExactly(voice)
    }

    @Test fun `a voice that was missed is still known as such after it has been played, and one heard live is not`() {
        offered("missed", 10); book.more("missed", "them", 0, packets(0, 10)); book.heard("missed"); book.finished("missed", 10)
        book.incoming("live", "them", Quality.STANDARD, 1_000, heard = true); repeat(10) { book.append("live", byteArrayOf(1)) }; book.ended("live", 10); book.finished("live")
        // Played once more: that does not make it one that was missed.
        book.heard("live")
        for (note in listOf(book.of("missed")!!, Note.fromJson(book.of("missed")!!.toJson()))) assertThat(note.missed).isTrue()
        for (note in listOf(book.of("live")!!, Note.fromJson(book.of("live")!!.toJson()))) assertThat(note.missed).isFalse()
    }

    @Test fun `one that was to be heard as it came in, and had not been when the app ended, is new again`() {
        fun live(id: String) { book.incoming(id, "them", Quality.STANDARD, 1_000, heard = true); repeat(10) { book.append(id, byteArrayOf(1)) }; book.ended(id, 10) }
        live("held"); live("whole"); book.finished("whole")
        offered("begun", 10); book.more("begun", "them", 0, packets(0, 10)); book.heard("begun")
        val later = NoteBook(disk) { 1_000 }.apply { load() }
        assertThat(later.of("held")!!.waiting).isTrue()
        assertThat(later.of("whole")!!.heard).isTrue()
        // Played by hand, and only in part: that one is not new.
        assertThat(later.of("begun")!!.heard).isTrue()
        assertThat(later.notes.value.conversation { false }.map { it.id }).containsExactly("held", "begun")
    }

    @Test fun `of notes from an earlier version, those played long after they were spoken had been missed`() {
        fun old(doneAt: Long, mine: Boolean = false) = Note.fromJson(
            Note("n", "them", mine, at = 1_000_000, quality = Quality.STANDARD, count = 50, total = 50, heard = true, doneAt = doneAt).toJson().apply { remove("missed") },
        ).missed
        assertThat(old(1_005_000)).isFalse()
        // A clock two minutes slow, and a minute until it was its turn.
        assertThat(old(1_190_000)).isFalse()
        assertThat(old(5_000_000)).isTrue()
        assertThat(old(Note.IN_PART)).isTrue()
        // Not written down then, so nobody knows.
        assertThat(old(0)).isFalse()
        assertThat(old(5_000_000, mine = true)).isFalse()
    }
}
