package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** What a conversation shows from one moment to the next, and where its list goes. */
class ChatLookTest {
    private val watch = ChatWatch()
    private val scroll = ChatScroll()
    private var notes = emptyList<Note>()
    private var now = 1_000L
    private var heard: String? = null

    /** [count] of 20 is here. */
    private fun voice(id: String, who: Int, count: Int = 20, heard: Boolean = false, mine: Boolean = false, kind: Kind = Kind.VOICE) {
        val one = Note(id, "g", mine, at = 0, quality = Quality.STANDARD, count = count, total = 20, heard = heard, author = who, kind = kind)
        notes = if (notes.any { it.id == id }) notes.map { if (it.id == id) one else it } else notes + one
    }
    private fun speaks(who: Int, vararg before: String) = Talker(who, "$who", speaking = true, before = before.toSet())
    private fun done(who: Int, vararg before: String) = Talker(who, "$who", speaking = false, before = before.toSet())
    private fun see(vararg talkers: Talker) = watch.see(notes, talkers.toList(), heard, now)
    /** From the top, with a star at each that glows. */
    private fun ChatLook.rows() = notes.map { it.id + if (it.id in glowing) "*" else "" } + talkers.map { "${it.number}*" }

    @Test fun `with a contact there are the notes and nothing glows`() {
        voice("old", 0, heard = true)
        voice("new", 0)
        assertThat(see().rows()).containsExactly("old", "new").inOrder()
        voice("more", 0)
        assertThat(see()).isEqualTo(ChatLook(notes))
        assertThat(watch.nextAt).isNull()
    }

    @Test fun `whoever speaks is under the last of it, in the order they began`() {
        voice("old", 2, heard = true)
        assertThat(see(speaks(2, "old")).rows()).containsExactly("old", "2*").inOrder()
        assertThat(see(speaks(2, "old"), speaks(3)).rows()).containsExactly("old", "2*", "3*").inOrder()
        // Something typed meanwhile is among what was said, and they are still under it.
        voice("text", 4, kind = Kind.TEXT)
        assertThat(see(speaks(2, "old"), speaks(3)).rows()).containsExactly("old", "text", "2*", "3*").inOrder()
    }

    @Test fun `the bubble becomes the voice, and there is never both nor none, nor dark between them`() {
        see(speaks(2), speaks(3))
        assertThat(see(done(2), speaks(3)).rows()).containsExactly("2*", "3*").inOrder()
        voice("a", 2, count = 0)
        assertThat(watch.see(emptyList(), listOf(done(2), speaks(3)), null, now).rows()).containsExactly("2*", "3*").inOrder()
        voice("a", 2, count = 5)
        // The list of who is speaking does not know it yet.
        assertThat(see(done(2), speaks(3)).rows()).containsExactly("a*", "3*").inOrder()
        assertThat(see(speaks(3)).rows()).containsExactly("a*", "3*").inOrder()
        voice("a", 2)
        assertThat(see(speaks(3)).rows()).containsExactly("a*", "3*").inOrder()
        now += ChatWatch.SOON_MS - 1
        heard = "a"
        assertThat(see(speaks(3)).rows()).containsExactly("a*", "3*").inOrder()
        voice("a", 2, heard = true)
        now += 60_000
        assertThat(see(speaks(3)).rows()).containsExactly("a*", "3*").inOrder()
        heard = null
        assertThat(see(speaks(3)).rows()).containsExactly("a", "3*").inOrder()
    }

    @Test fun `one's own that has to wait is under those who go before it, and nothing changes places`() {
        voice("old", 2, heard = true)
        val ann = speaks(2, "old").copy(goesBefore = setOf("mine"))
        fun ChatLook.all() = rows.map { it.note?.id ?: "${it.talker!!.number}*" }
        assertThat(see(ann, speaks(3)).all()).containsExactly("old", "2*", "3*").inOrder()
        voice("mine", 4, mine = true)
        assertThat(see(ann, speaks(3)).all()).containsExactly("old", "2*", "mine", "3*").inOrder()
        assertThat(watch.look.size).isEqualTo(4)
        assertThat(see(ann.copy(speaking = false), speaks(3)).all()).containsExactly("old", "2*", "mine", "3*").inOrder()
        // It has its place, and one's own has none yet.
        voice("a", 2)
        notes = listOf(notes[0], notes[2], notes[1])
        assertThat(see(speaks(3)).all()).containsExactly("old", "a", "mine", "3*").inOrder()
        assertThat(watch.look.rows.toString()).doesNotContainMatch("[0-9]|old|mine")
    }

    @Test fun `the next one glows once the first is over`() {
        see(speaks(2), speaks(3))
        voice("a", 2); voice("b", 3)
        assertThat(see().rows()).containsExactly("a*", "b*").inOrder()
        heard = "a"
        see()
        now = watch.nextAt!!
        // It waits, and is one that has not been heard, until it is its turn.
        assertThat(see().rows()).containsExactly("a*", "b").inOrder()
        voice("a", 2, heard = true)
        heard = "b"
        assertThat(see().rows()).containsExactly("a", "b*").inOrder()
        assertThat(watch.nextAt).isNull()
    }

    @Test fun `what has been played is not new for a moment at its end, and is again if it was cut off`() {
        voice("a", 2)
        heard = "a"
        assertThat(see().rows()).containsExactly("a*")
        // Over, and that it was heard is written down only now.
        heard = null
        assertThat(see().rows()).containsExactly("a*")
        val unheard = notes
        voice("a", 2, heard = true)
        assertThat(see().rows()).containsExactly("a")
        notes = unheard
        heard = "a"
        see()
        heard = null
        see()
        now = watch.nextAt!!
        assertThat(see().rows()).containsExactly("a")
        assertThat(watch.nextAt).isNull()
    }

    @Test fun `one that is not played stops glowing`() {
        see(speaks(2))
        voice("a", 2)
        assertThat(see().rows()).containsExactly("a*")
        assertThat(watch.nextAt).isEqualTo(now + ChatWatch.SOON_MS)
        now += ChatWatch.SOON_MS
        assertThat(see().rows()).containsExactly("a")
        assertThat(watch.nextAt).isNull()
    }

    @Test fun `one that never comes to its end stops glowing as well`() {
        see(speaks(2))
        voice("a", 2, count = 5)
        see()
        now += ChatWatch.COMING_MS - 1
        assertThat(see().rows()).containsExactly("a*")
        now++
        assertThat(see().rows()).containsExactly("a")
    }

    @Test fun `nothing is left of somebody who let go without a word, nor of a voice that burned`() {
        see(speaks(2), speaks(3))
        assertThat(see(speaks(3)).rows()).containsExactly("3*")
        voice("b", 3)
        assertThat(see().rows()).containsExactly("b*")
        notes = emptyList()
        assertThat(see()).isEqualTo(ChatLook())
        assertThat(watch.nextAt).isNull()
        heard = "b"
        assertThat(see()).isEqualTo(ChatLook())
    }

    @Test fun `what was there when the page was opened, or comes from somebody else, does not glow`() {
        voice("a", 2)
        assertThat(see().rows()).containsExactly("a")
        see(speaks(3, "a"))
        voice("late", 4)
        assertThat(see(speaks(3, "a")).rows()).containsExactly("a", "late", "3*").inOrder()
    }

    @Test fun `a voice that is ahead of the word that its author has finished is held back for a moment`() {
        see(speaks(2))
        voice("a", 2)
        assertThat(see(speaks(2)).rows()).containsExactly("2*")
        assertThat(watch.nextAt).isEqualTo(now + ChatWatch.UNCLEAR_MS)
        assertThat(see(done(2)).rows()).containsExactly("a*")
        // Or it is one from before, and they go on.
        voice("earlier", 3)
        val also = watch.see(notes, listOf(speaks(3)), null, now)
        assertThat(also.rows()).containsExactly("a*", "3*").inOrder()
        now += ChatWatch.UNCLEAR_MS
        assertThat(see(speaks(3)).rows()).containsExactly("a*", "earlier*", "3*").inOrder()
    }

    @Test fun `one's own glows while it is played, and a video does not`() {
        voice("mine", 4, mine = true)
        voice("film", 2, kind = Kind.VIDEO)
        heard = "mine"
        assertThat(see().rows()).containsExactly("mine*", "film").inOrder()
        heard = "film"
        assertThat(see().rows()).containsExactly("mine", "film").inOrder()
    }

    // ---- where the list goes ----

    private fun go(vararg talkers: Talker, atEnd: Boolean = true, picking: Boolean = false): Go? {
        val before = watch.look
        return scroll.after(before, see(*talkers), atEnd, picking)
    }

    @Test fun `opened, it begins at the first that is new, and otherwise at the end`() {
        assertThat(go()).isNull()
        voice("old", 2, heard = true); voice("new", 2); voice("newer", 3)
        assertThat(go(speaks(4), atEnd = false)).isEqualTo(Go("new"))
        assertThat(go(speaks(4), atEnd = false)).isNull()
        assertThat(ChatScroll().after(ChatLook(), ChatLook(notes.take(1)), atEnd = false)).isEqualTo(Go())
        assertThat(ChatScroll().after(ChatLook(), ChatLook(talkers = listOf(speaks(2))), atEnd = true)).isEqualTo(Go())
    }

    @Test fun `it follows only somebody who is at its end and chooses nothing`() {
        voice("old", 2, heard = true)
        go()
        assertThat(go(speaks(2, "old"))).isEqualTo(Go())
        assertThat(go(speaks(2, "old"), speaks(3), atEnd = false)).isNull()
        assertThat(go(speaks(2, "old"), speaks(3), speaks(4), picking = true)).isNull()
        voice("a", 2)
        assertThat(go(speaks(3), speaks(4), atEnd = false)).isNull()
        voice("b", 3)
        assertThat(go(speaks(4), picking = true)).isNull()
        voice("c", 4)
        assertThat(go()).isEqualTo(Go())
        // Somebody gone is no reason.
        assertThat(go()).isNull()
    }

    @Test fun `what was just sent is shown, wherever the list is, and somebody speaking does not use that up`() {
        voice("old", 2, heard = true)
        go()
        scroll.sent()
        assertThat(go(speaks(2, "old"), atEnd = false)).isNull()
        voice("mine", 1, mine = true)
        assertThat(go(speaks(2, "old"), atEnd = false)).isEqualTo(Go())
        voice("another", 3)
        assertThat(go(speaks(2, "old"), atEnd = false)).isNull()
    }

    @Test fun `each beginning is said once`() {
        val begun = Begun()
        assertThat(begun.of(listOf(speaks(2)))).hasSize(1)
        assertThat(begun.of(listOf(speaks(2), speaks(3))).map { it.number }).containsExactly(3)
        assertThat(begun.of(listOf(done(2), speaks(3)))).isEmpty()
        assertThat(begun.of(listOf(speaks(3), speaks(2))).map { it.number }).containsExactly(2)
    }

    @Test fun `it says nothing of what it holds`() {
        voice("a", 2)
        assertThat(see(speaks(3)).toString()).isEqualTo("ChatLook")
    }
}
