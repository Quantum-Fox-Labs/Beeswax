package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Which photos pop up over the talk window, and when each goes. */
class PhotoPileTest {

    private var now = 10_000_000L
    private val pile = PhotoPile { now }
    private var notes = emptyList<Note>()
    private fun photo(id: String, at: Long = now, posted: Long = 0) =
        Note(id, "ann", mine = false, at = at, quality = Quality.STANDARD, count = 2, total = 2, kind = Kind.PHOTO, postedAt = posted)
    private fun come(vararg new: Note) { notes = notes + new }
    private fun change(id: String, how: (Note) -> Note) { notes = notes.map { if (it.id == id) how(it) else it } }
    private fun there(muted: Boolean = false) = pile.look(notes, muted).map { it.id }

    @Test fun `one that comes while the window is open pops up, and one that was there does not`() {
        come(photo("old"))
        assertThat(there()).isEmpty()
        come(photo("a"))
        assertThat(there()).containsExactly("a")
        assertThat(there()).containsExactly("a")
    }

    @Test fun `only a photo, theirs, all of it and new`() {
        there()
        come(
            photo("mine").copy(mine = true), photo("seen").copy(heard = true), photo("burned").copy(burned = true), photo("part").copy(count = 1),
            photo("video").copy(kind = Kind.VIDEO), photo("voice").copy(kind = Kind.VOICE), photo("file").copy(kind = Kind.FILE), photo("text").copy(kind = Kind.TEXT),
        )
        assertThat(there()).isEmpty()
        change("part") { it.copy(count = 2) }
        assertThat(there()).containsExactly("part")
    }

    @Test fun `not one that was taken, or in a group posted, long ago`() {
        there()
        come(photo("late", at = now - 120_000), photo("just", at = now - 119_999), photo("waited", at = now - 900_000, posted = now - 1_000), photo("posted late", at = now, posted = now - 120_000))
        assertThat(there()).containsExactly("just", "waited").inOrder()
        // Once there it stays as long as nobody looks.
        now += 3_600_000
        assertThat(there()).containsExactly("just", "waited").inOrder()
    }

    @Test fun `not from somebody muted, nor once they are not any more`() {
        there()
        come(photo("a"))
        assertThat(there(muted = true)).isEmpty()
        assertThat(there()).isEmpty()
        come(photo("b"))
        assertThat(there()).containsExactly("b")
        assertThat(there(muted = true)).containsExactly("b")
    }

    @Test fun `one after the other, oldest first`() {
        there()
        come(photo("a"), photo("b")); there(); come(photo("c"))
        assertThat(there()).containsExactly("a", "b", "c").inOrder()
        assertThat(pile.gone).isEqualTo(0)
        pile.away("a"); pile.away("a")
        // Also before the note says so.
        assertThat(there()).containsExactly("b", "c").inOrder()
        assertThat(pile.gone).isEqualTo(1)
        change("a") { it.copy(heard = true) }
        pile.away("b"); pile.away("c")
        assertThat(there()).isEmpty()
        come(photo("d"))
        assertThat(there()).containsExactly("d")
        assertThat(pile.gone).isEqualTo(0)
    }

    @Test fun `burned, or opened in the list, it goes by itself and is not counted`() {
        there()
        come(photo("a"), photo("b"), photo("c")); there()
        notes = notes.filter { it.id != "a" }
        change("b") { it.copy(heard = true) }
        assertThat(there()).containsExactly("c")
        assertThat(pile.gone).isEqualTo(0)
    }

    @Test fun `a screen made anew goes on with the pile, and with the count`() {
        there()
        come(photo("a"), photo("b"), photo("c")); there()
        pile.away("a")
        change("a") { it.copy(heard = true) }
        there()
        come(photo("meanwhile"))
        val next = PhotoPile(pile.ids, pile.gone) { now }
        now += 3_600_000
        assertThat(next.look(notes, false).map { it.id }).containsExactly("b", "c").inOrder()
        assertThat(next.gone).isEqualTo(1)
        // Burned, or seen, before the next one looked.
        change("b") { it.copy(heard = true) }
        notes = notes.filter { it.id != "c" }
        val last = PhotoPile(next.ids, next.gone) { now }
        assertThat(last.look(notes, false)).isEmpty()
        assertThat(last.gone).isEqualTo(0)
        come(photo("d"))
        assertThat(last.look(notes, false).map { it.id }).containsExactly("d")
    }

    @Test fun `no more than nine at a time`() {
        there()
        come(*Array(12) { photo("p$it") })
        assertThat(there()).isEqualTo((0 until 9).map { "p$it" })
        pile.away("p0")
        // Those too many are in the list, and do not come up long after.
        assertThat(there()).isEqualTo((1 until 9).map { "p$it" })
        come(photo("next"))
        assertThat(there()).hasSize(9)
    }
}
