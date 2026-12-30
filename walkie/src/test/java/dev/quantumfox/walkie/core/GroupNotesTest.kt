package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.json.JSONObject
import org.junit.Test

/** What a group adds to notes, and that it adds nothing to those of contacts. */
class GroupNotesTest {

    /** Keeps the text, as a phone does. */
    private class Disk : NoteStore {
        val about = HashMap<String, String>()
        val sound = HashMap<String, List<ByteArray>>()
        var full = false
        val lasting = ArrayList<String>()
        override fun load() = about.values.map { Note.fromJson(JSONObject(it)) }
        override fun audio(id: String) = sound[id].orEmpty()
        override fun saveAudio(id: String, packets: List<ByteArray>, lasting: Boolean): Boolean {
            if (!full) { sound[id] = packets.toList(); if (lasting) this.lasting += "sound $id" }
            return !full
        }
        override fun saveNote(note: Note, lasting: Boolean): Boolean {
            if (!full) { about[note.id] = note.toJson().toString(); if (lasting) this.lasting += "note ${note.id}" }
            return !full
        }
        override fun deleteAudio(id: String) { sound.remove(id) }
        override fun delete(id: String) { sound.remove(id); about.remove(id) }
        override fun hasRoom() = true
    }

    private val disk = Disk()
    private var now = 1_000_000L
    private fun opened() = NoteBook(disk, Note.AS_POSTED) { now }.apply { load() }
    private var book = opened()
    private fun again() { book = opened() }
    private val day = 24 * 60 * 60 * 1000L

    /** From the member whose link is [link], and whole. */
    private fun came(id: String, link: String = "ann's link", kind: Kind = Kind.VOICE) {
        assertThat(book.incoming(id, link, Quality.STANDARD, now, heard = false, kind, wire = "w$id")).isTrue()
        book.ended(id, 10)
        assertThat(book.more(id, link, 0, List(10) { byteArrayOf(1) })).isEqualTo(10)
    }
    private fun said(group: String = "g"): String = book.begin(group, Quality.STANDARD).also { id -> repeat(10) { book.append(id, byteArrayOf(1)) }; book.finish(id) }

    // ---- the text ----

    @Test fun `a note without a group is written down exactly as before there were groups`() {
        val n = Note("n1", "0102", mine = false, at = 5, quality = Quality.STANDARD)
        // Recorded from the version before.
        val before = mapOf(
            n to """{"mine":false,"total":-1,"at":5,"missed":false,"contact":"0102","count":0,"delivered":false,"id":"n1","heard":false,"quality":2,"burned":false}""",
            n.copy(mine = true, count = 9, total = 9, delivered = true, doneAt = 77, fadeMs = 88) to
                """{"mine":true,"total":9,"at":5,"fade":88,"contact":"0102","count":9,"delivered":true,"id":"n1","done":77,"heard":false,"quality":2,"burned":false}""",
            n.copy(count = 9, total = 9, heard = true, missed = true, doneAt = Note.IN_PART) to
                """{"mine":false,"total":9,"at":5,"missed":true,"contact":"0102","count":9,"delivered":false,"id":"n1","done":-1,"heard":true,"quality":2,"burned":false}""",
            n.copy(kind = Kind.VIDEO, videoMs = 600) to """{"mine":false,"total":-1,"at":5,"contact":"0102","count":0,"delivered":false,"id":"n1","video":600,"heard":false,"quality":2,"burned":false}""",
            n.copy(kind = Kind.PHOTO) to """{"mine":false,"total":-1,"at":5,"contact":"0102","count":0,"photo":true,"delivered":false,"id":"n1","heard":false,"quality":2,"burned":false}""",
            n.copy(kind = Kind.TEXT, burned = true) to """{"mine":false,"total":-1,"at":5,"contact":"0102","count":0,"delivered":false,"id":"n1","text":true,"heard":false,"quality":2,"burned":true}""",
            n.copy(kind = Kind.FILE, name = "a.pdf", size = 12) to
                """{"mine":false,"total":-1,"at":5,"file":"a.pdf","size":12,"contact":"0102","count":0,"delivered":false,"id":"n1","heard":false,"quality":2,"burned":false}""",
        )
        for ((note, text) in before) {
            assertThat(note.toJson().toString()).isEqualTo(text)
            assertThat(Note.fromJson(JSONObject(text))).isEqualTo(note)
        }
    }

    @Test fun `what a group adds to a note is read back`() {
        val note = Note("n", "g", mine = false, at = 5, quality = Quality.STANDARD, count = 9, total = 9, author = 3, from = "Ann", seq = 1_798_000_000_000, wire = "0a", owed = setOf(4, 2, 65_535), postedAt = 78)
        assertThat(Note.fromJson(JSONObject(note.toJson().toString()))).isEqualTo(note)
    }

    @Test fun `what a contact leaves has nothing of a group in it`() {
        val theirs = NoteBook(disk) { now }
        theirs.incoming("n", "them", Quality.STANDARD, 5, heard = false); theirs.ended("n", 10); theirs.more("n", "them", 0, List(10) { byteArrayOf(1) })
        theirs.heard("n"); theirs.finished("n")
        assertThat(JSONObject(disk.about["n"]!!).keySet()).containsExactly("id", "contact", "mine", "at", "quality", "count", "total", "delivered", "heard", "burned", "done", "missed")
        assertThat(theirs.owedTo("them", 0)).isEmpty()
    }

    // ---- on the host's phone ----

    @Test fun `a note is posted in one lasting write, and is then the group's`() {
        came("a")
        disk.lasting.clear()
        assertThat(book.post("a", "g", 2, "Ann", 50, setOf(2, 3, 4))).isTrue()
        assertThat(disk.lasting).containsExactly("note a")
        again()
        val note = book.of("a")!!
        assertThat(listOf(note.contactId, note.author, note.from, note.seq, note.owed, note.postedAt, note.wire, note.mine)).isEqualTo(listOf("g", 2, "Ann", 50L, setOf(2, 3, 4), now, "wa", false))
        assertThat(book.audio("a")).hasSize(10)
        // Once more, as at a start after it had been posted.
        assertThat(book.post("a", "g", 2, "Ann", 99, setOf(5))).isTrue()
        assertThat(book.of("a")!!.let { it.seq == 50L && it.owed == setOf(2, 3, 4) }).isTrue()
    }

    @Test fun `one that could not be saved is not posted, and one not whole never is`() {
        came("a")
        disk.full = true
        assertThat(book.post("a", "g", 2, "Ann", 50, setOf(3))).isFalse()
        assertThat(book.of("a")!!.let { it.contactId == "ann's link" && it.seq == 0L && it.owed.isEmpty() }).isTrue()
        assertThat(book.owedTo("g", 3)).isEmpty()
        disk.full = false
        assertThat(book.post("a", "g", 2, "Ann", 50, setOf(3))).isTrue()
        book.incoming("half", "ann's link", Quality.STANDARD, now, heard = false); book.ended("half", 10)
        assertThat(book.post("half", "g", 2, "Ann", 51, setOf(3))).isFalse()
        assertThat(book.post("nobody's", "g", 2, "Ann", 51, setOf(3))).isFalse()
    }

    @Test fun `what the host said, and could not be saved, is saved with its sound once it can be posted`() {
        disk.full = true
        val id = said()
        assertThat(book.post(id, "g", 1, "Sam", 50, setOf(2))).isFalse()
        assertThat(book.of(id)!!.seq).isEqualTo(0)
        disk.full = false
        assertThat(book.post(id, "g", 1, "Sam", 50, setOf(2))).isTrue()
        assertThat(disk.lasting).containsExactly("sound $id", "note $id").inOrder()
        again()
        assertThat(book.audio(id)).hasSize(10)
        assertThat(book.owedTo("g", 2).map { it.id }).containsExactly(id)
    }

    @Test fun `each gets theirs in order, and once`() {
        came("a"); came("b"); came("c", "bob's link")
        book.post("b", "g", 2, "Ann", 30, setOf(2, 3)); book.post("a", "g", 2, "Ann", 20, setOf(3)); book.post("c", "other", 3, "Bob", 10, setOf(3))
        assertThat(book.owedTo("g", 3).map { it.id }).containsExactly("a", "b").inOrder()
        assertThat(book.owedTo("g", 2).map { it.id }).containsExactly("b")
        // Somebody else has that number in another group.
        assertThat(book.owedTo("other", 3).map { it.id }).containsExactly("c")
        disk.lasting.clear()
        book.handed("a", 3); book.handed("a", 3); book.handed("a", 9)
        assertThat(disk.lasting).isEmpty()
        again()
        assertThat(book.owedTo("g", 3).map { it.id }).containsExactly("b")
        // That one was handed over is lost: it is offered once more, and nothing else happens.
        disk.full = true; book.handed("b", 3); assertThat(book.owedTo("g", 3)).isEmpty(); disk.full = false
        again()
        assertThat(book.owedTo("g", 3).map { it.id }).containsExactly("b")
    }

    @Test fun `the host's own has arrived once everybody has it`() {
        val id = said()
        book.post(id, "g", 1, "Sam", 50, setOf(2, 3))
        book.handed(id, 2)
        assertThat(book.of(id)!!.delivered).isFalse()
        now += 5_000
        book.handed(id, 3)
        assertThat(book.of(id)!!.let { it.delivered && it.doneAt == now }).isTrue()
        // With nobody else there, at once.
        val alone = said()
        book.post(alone, "g", 1, "Sam", 51)
        assertThat(book.of(alone)!!.delivered).isTrue()
    }

    @Test fun `of many handed over at once not every one is drawn, and none is forgotten`() {
        val id = said()
        book.post(id, "g", 1, "Sam", 50, setOf(2, 3, 4, 5))
        fun drawn() = book.notes.value.single().owed.size
        book.handed(id, 2); assertThat(drawn()).isEqualTo(3)
        now += 100; book.handed(id, 3); book.handed(id, 4)
        assertThat(drawn()).isEqualTo(3)
        now += 400; book.handed(id, 5); assertThat(drawn()).isEqualTo(0)
        val more = said()
        book.post(more, "g", 1, "Sam", 51, setOf(2, 3))
        now += 100; book.handed(more, 2)
        assertThat(book.notes.value.last().owed).hasSize(2)
        book.catchUp()
        assertThat(book.notes.value.last().owed).hasSize(1)
    }

    @Test fun `whoever is out is owed nothing, in that group alone`() {
        came("a"); came("b"); came("c")
        val own = said()
        book.post("a", "g", 2, "Ann", 1, setOf(3, 4)); book.post("b", "other", 2, "Ann", 2, setOf(3)); book.post(own, "g", 1, "Sam", 3, setOf(3))
        book.post("c", "g", 2, "Ann", 4, setOf(3)); book.burnFor("c", setOf(3))
        book.strike("g", 3)
        again()
        assertThat(book.owedTo("g", 3)).isEmpty()
        assertThat(book.of("a")!!.owed).containsExactly(4)
        assertThat(book.of(own)!!.delivered).isTrue()
        assertThat(book.owedTo("other", 3)).hasSize(1)
        // Nobody is left to be told of it.
        assertThat(disk.about.keys).containsExactly("a", "b", own)
    }

    @Test fun `burned for everybody, the sound goes now and the id once all have been told`() {
        came("a", kind = Kind.PHOTO)
        book.post("a", "g", 2, "Ann", 50, setOf(2, 3))
        disk.lasting.clear()
        assertThat(book.burnFor("a", setOf(2, 3))).isTrue()
        assertThat(disk.lasting).containsExactly("note a")
        assertThat(disk.sound).isEmpty()
        assertThat(book.notes.value).isEmpty()
        again()
        assertThat(book.of("a")!!.let { it.burned && it.seq == 50L && it.from.isEmpty() && it.at == 0L && it.wire == "wa" && it.author == 2 }).isTrue()
        assertThat(book.owedTo("g", 3).single().burned).isTrue()
        // One that was burned cannot be handed over, nor one that was not be told.
        book.handed("a", 3); assertThat(book.owedTo("g", 3)).hasSize(1)
        book.told("a", 3); assertThat(book.owedTo("g", 3)).isEmpty()
        assertThat(book.of("a")).isNotNull()
        book.told("a", 2)
        assertThat(book.of("a")).isNull()
        assertThat(disk.about).isEmpty()
        assertThat(book.burnFor("a", setOf(2))).isTrue()
    }

    @Test fun `that a note is burned is not said before it is written down`() {
        came("a"); book.post("a", "g", 2, "Ann", 50, setOf(3))
        disk.full = true
        assertThat(book.burnFor("a", setOf(3))).isFalse()
        assertThat(book.burnFor("a", setOf(3))).isFalse()
        disk.full = false
        assertThat(book.burnFor("a", setOf(3))).isTrue()
        again()
        assertThat(book.of("a")!!.burned).isTrue()
        // Nobody to tell, so nothing stays.
        came("b"); assertThat(book.burnFor("b", emptySet())).isTrue()
        assertThat(disk.about.keys).containsExactly("a")
        // Not while it comes in.
        book.incoming("c", "ann's link", Quality.STANDARD, now, heard = true); book.append("c", byteArrayOf(1))
        assertThat(book.burnFor("c", setOf(3))).isFalse()
    }

    @Test fun `gone from this phone alone leaves no word behind, and never what others have yet to get`() {
        came("a"); book.post("a", "g", 2, "Ann", 50, setOf(3))
        assertThat(book.dropHere("a")).isFalse()
        book.handed("a", 3)
        assertThat(book.dropHere("a")).isTrue()
        assertThat(book.burned("g")).isEmpty()
        // One's own that the host does not have yet, and one that is not all here.
        val own = said("g2")
        assertThat(book.dropHere(own)).isFalse()
        book.delivered(own); assertThat(book.dropHere(own)).isTrue()
        book.incoming("half", "g2", Quality.STANDARD, now, heard = false); book.ended("half", 10); book.lineEnded("g2")
        assertThat(book.dropHere("half")).isFalse()
        assertThat(disk.about.keys).containsExactly("half")
        assertThat(disk.sound.keys).containsExactly("half")
        assertThat(book.dropHere("nobody's")).isTrue()
    }

    @Test fun `what the host may offer once more is known again when it has gone from here, for as long as it may`() {
        came("a"); came("b"); came("c"); book.post("a", "g", 2, "Ann", 50); book.post("b", "g", 2, "Ann", 51); book.post("c", "g", 2, "Ann", 52)
        val own = said("g"); book.delivered(own)
        for (id in listOf("a", "b", own)) assertThat(book.dropHere(id, offered = true)).isTrue()
        assertThat(book.of(own)).isNull()
        assertThat(book.notes.value.map { it.id }).containsExactly("c")
        assertThat(disk.sound.keys).containsExactly("c")
        // Without room not even that can be written down, but it does not come back empty either.
        disk.full = true
        assertThat(book.dropHere("c", offered = true)).isTrue()
        assertThat(book.of("c")!!.burned).isTrue()
        disk.full = false
        again()
        assertThat(book.of("c")).isNull()
        assertThat(book.of("a")!!.let { it.burned && it.from.isEmpty() && it.at == 0L && it.owed.isEmpty() }).isTrue()
        assertThat(book.incoming("a", "g", Quality.STANDARD, now, heard = false)).isFalse()
        now += NoteBook.KEEP_FOR_MS
        book.clear()
        assertThat(disk.about.keys).containsExactly("a", "b")
        now += 1
        book.clear()
        assertThat(disk.about).isEmpty()
    }

    @Test fun `the time of a note does not run out while somebody has yet to get it`() {
        came("a"); book.post("a", "g", 2, "Ann", 50, setOf(3))
        val own = said(); book.post(own, "g", 1, "Sam", 51, setOf(3))
        book.heard("a"); book.finished("a")
        now += 5_000
        assertThat(book.due(1_000)).isEmpty()
        book.handed("a", 3)
        assertThat(book.due(1_000).map { it.id }).containsExactly("a")
        book.handed(own, 3)
        // That one's begins only now.
        assertThat(book.due(1_000).map { it.id }).containsExactly("a")
        now += 1_000
        assertThat(book.due(1_000).map { it.id }).containsExactly("a", own)
    }

    @Test fun `what the host has not had the chance to offer again stays as it is until they have`() {
        came("a"); book.post("a", "g", 2, "Ann", 50); book.dropHere("a", offered = true)
        val own = said("g"); book.delivered(own)
        now += 15 * day
        book.clear { it != "g" }
        assertThat(book.of("a")).isNotNull()
        assertThat(book.of(own)!!.seq).isEqualTo(0)
        // Its place may still come.
        assertThat(book.post(own, "g", 1, "Sam", 51)).isTrue()
        val other = said("g"); book.delivered(other)
        now += 15 * day
        book.clear { it == "g" }
        assertThat(book.of("a")).isNull()
        assertThat(book.of(other)!!.seq).isEqualTo(now - 15 * day)
    }

    @Test fun `a note waits fourteen days, and the word that one is burned thirty`() {
        came("old"); came("told"); came("other"); came("gone")
        book.post("old", "g", 2, "Ann", 1, setOf(3, 4)); book.post("told", "g", 2, "Ann", 2, setOf(3)); book.post("other", "h", 2, "Ann", 3, setOf(5))
        book.post("gone", "g", 2, "Ann", 4, setOf(3)); book.burnFor("gone", setOf(3))
        book.handed("told", 3)
        val own = said(); book.post(own, "g", 1, "Sam", 5, setOf(7))
        now += 1 * day
        came("new"); book.post("new", "g", 2, "Ann", 6, setOf(3))
        now += 13 * day
        assertThat(book.clear()).isEmpty()
        now += 1
        assertThat(book.clear()).isEqualTo(mapOf("g" to setOf(3, 4, 7), "h" to setOf(5)))
        assertThat(book.clear()).isEmpty()
        again()
        // They are still here to be read and played.
        assertThat(book.notes.value.map { it.id }).containsExactly("old", "told", "other", "new", own)
        assertThat(book.owedTo("g", 3).map { it.id }).containsExactly("gone", "new")
        // It can go in its time now.
        assertThat(book.of(own)!!.delivered).isTrue()
        now += 16 * day - 1
        book.clear()
        assertThat(book.of("gone")).isNotNull()
        now += 1
        book.clear()
        assertThat(book.of("gone")).isNull()
        assertThat(book.of("old")).isNotNull()
    }

    @Test fun `whom a note no longer waits for is known before it is given up, and its author has not missed it`() {
        for ((n, id) in listOf("a", "b", "c").withIndex()) { came(id); book.post(id, "g", 2, "Ann", n + 1L, setOf(2, 3, 4)) }
        book.handed("b", 4); book.handed("c", 4)
        came("burned"); book.post("burned", "g", 3, "Bob", 9, setOf(4)); book.burnFor("burned", setOf(4))
        now += 14 * day
        assertThat(book.missing()).isEmpty()
        now += 1
        assertThat(book.missing()).isEqualTo(mapOf("g" to mapOf(3 to 3L, 4 to 1L)))
        book.clear()
        assertThat(book.missing()).isEmpty()
    }

    @Test fun `in a group that is over nothing is on its way any more, and what is here has its time`() {
        val here = said("j"); val elsewhere = said("k")
        for (group in listOf("j", "k")) {
            book.incoming("half $group", group, Quality.STANDARD, now, heard = false, Kind.VOICE, wire = "w")
            book.incoming("whole $group", group, Quality.STANDARD, now, heard = false, Kind.VOICE, wire = "v")
            book.ended("whole $group", 10); book.more("whole $group", group, 0, List(10) { byteArrayOf(1) })
        }
        now += day
        // Its own had not arrived yet, so its time had not begun.
        assertThat(book.due(0)).isEmpty()
        book.close("j")
        assertThat(book.notes.value.map { it.id }).containsExactly(here, "whole j", elsewhere, "half k", "whole k")
        val since = book.of(here)!!.doneAt
        assertThat(since).isEqualTo(now)
        now += 1
        book.close("j"); again(); book.close("j")
        assertThat(book.of(here)!!.doneAt).isEqualTo(since)
        assertThat(book.of(elsewhere)!!.doneAt).isEqualTo(0)
        assertThat(book.of(here)!!.delivered).isFalse()
        assertThat(book.dropHere(here)).isTrue()
        assertThat(book.dropHere(elsewhere)).isFalse()
    }

    // ---- the order ----

    @Test fun `all phones list by the host's order, and one's own without a number at the end by time`() {
        // On the author's phone: said first, and second in the order.
        val first = said(); now += 10
        val later = said(); now += 10
        val last = said()
        book.incoming("theirs", "g", Quality.STANDARD, now, heard = false, wire = "x", author = 3, from = "Bob", seq = 70, postedAt = now)
        assertThat(book.of("theirs")!!.let { it.author == 3 && it.from == "Bob" && it.wire == "x" && it.postedAt == now }).isTrue()
        assertThat(book.notes.value.map { it.id }).containsExactly("theirs", first, later, last).inOrder()
        assertThat(book.post(first, "g", 2, "Ann", 80)).isTrue()
        assertThat(book.of(first)!!.delivered).isTrue()
        assertThat(book.post(later, "g", 2, "Ann", 60)).isTrue()
        assertThat(book.notes.value.map { it.id }).containsExactly(later, "theirs", first, last).inOrder()
        again()
        assertThat(book.notes.value.map { it.id }).containsExactly(later, "theirs", first, last).inOrder()
    }

    @Test fun `the next place is after the last, also if that is burned or the clock was put back`() {
        assertThat(book.nextSeq("g")).isEqualTo(now)
        came("a"); book.post("a", "g", 2, "Ann", now + 7, setOf(3)); book.burnFor("a", setOf(3))
        again()
        assertThat(book.nextSeq("g")).isEqualTo(now + 8)
        assertThat(book.nextSeq("h")).isEqualTo(now)
        now += 100
        assertThat(book.nextSeq("g")).isEqualTo(now)
    }
}
