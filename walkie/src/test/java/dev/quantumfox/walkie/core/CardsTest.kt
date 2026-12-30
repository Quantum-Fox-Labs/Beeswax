package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.json.JSONObject
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException

/** One's own notes about contacts and groups. */
class CardsTest {
    private class Shelf : CardStore {
        val files = HashMap<String, ByteArray>()
        var full = false
        var shut = false
        /** While one is being written. */
        var meanwhile: () -> Unit = {}
        override fun keys() = files.keys.toSet()
        override fun read(key: String) = if (shut) throw IOException() else files[key]
        override fun write(key: String, bytes: ByteArray): Boolean { meanwhile(); if (!full) files[key] = bytes; return !full }
        override fun delete(key: String) { files.remove(key) }
    }

    private val shelf = Shelf()
    private val book = CardBook(shelf)
    private val sam = CardBook.CONTACT + "1"
    private val hiking = CardBook.GROUP + "1"
    private fun write(key: String, notes: String, phone: String = "") = book.hold(key, book.open(key).with(notes, phone))
    /** As the next start finds it. */
    private fun again(key: String) = CardBook(shelf).open(key)

    @Test fun `it is the same after it was written down`() {
        write(sam, "Likes tea.\nBirthday 3 May", "+1 202 555 0123")
        assertThat(book.settle { true }).isTrue()
        assertThat(again(sam).notes).isEqualTo("Likes tea.\nBirthday 3 May")
        assertThat(again(sam).phone).isEqualTo("+1 202 555 0123")
        assertThat(again(hiking).notes).isEmpty()
    }

    @Test fun `blank fields are left out, and what a later version wrote is kept`() {
        assertThat(String(Card(notes = "a").toBytes())).isEqualTo("""{"notes":"a"}""")
        assertThat(String(Card().toBytes())).isEqualTo("{}")
        shelf.files[sam] = """{"notes":"a","phone":"1","colour":{"red":3}}""".toByteArray()
        write(sam, "", "2")
        book.settle { true }
        val now = JSONObject(String(shelf.files.getValue(sam)))
        assertThat(now.keySet()).containsExactly("phone", "colour")
        assertThat(now.getJSONObject("colour").getInt("red")).isEqualTo(3)
        // Also when all that this one knows is gone.
        write(sam, "")
        book.settle { true }
        assertThat(JSONObject(String(shelf.files.getValue(sam))).keySet()).containsExactly("colour")
    }

    @Test fun `what is held goes before what is on the disk`() {
        write(sam, "old")
        book.settle { true }
        write(sam, "new")
        assertThat(book.open(sam).notes).isEqualTo("new")
        assertThat(again(sam).notes).isEqualTo("old")
    }

    @Test fun `on a full phone it stays in memory until there is room`() {
        shelf.full = true
        write(sam, "a")
        assertThat(book.settle { true }).isFalse()
        assertThat(book.open(sam).notes).isEqualTo("a")
        shelf.full = false
        assertThat(book.settle { true }).isTrue()
        assertThat(again(sam).notes).isEqualTo("a")
    }

    @Test fun `one written while the last goes to the disk is not lost`() {
        write(sam, "a")
        shelf.meanwhile = { book.hold(sam, Card("b")) }
        assertThat(book.settle { true }).isTrue()
        shelf.meanwhile = {}
        assertThat(book.open(sam).notes).isEqualTo("b")
        book.settle { true }
        assertThat(again(sam).notes).isEqualTo("b")
    }

    @Test fun `notes saved at the moment of a burn do not come back`() {
        write(sam, "a")
        book.settle { true }
        // The page closes and keeps what is on it, before or after it is forgotten.
        write(sam, "b")
        book.forget(sam)
        assertThat(book.settle { false }).isTrue()
        write(sam, "c")
        assertThat(book.settle { false }).isTrue()
        assertThat(shelf.files).isEmpty()
        assertThat(book.open(sam).notes).isEmpty()
        // Nor later, should there be another by that id.
        book.settle { true }
        assertThat(shelf.files).isEmpty()
    }

    @Test fun `settling never deletes a file`() {
        write(sam, "a")
        write(hiking, "b")
        book.settle { true }
        write(sam, "")
        write(hiking, "c")
        assertThat(book.settle { if (it == sam) true else false }).isTrue()
        assertThat(again(sam).notes).isEmpty()
        assertThat(shelf.files.keys).containsExactly(sam, hiking)
        assertThat(again(hiking).notes).isEqualTo("b")
    }

    @Test fun `it waits until it can be told whether there is anybody`() {
        write(hiking, "a")
        write(sam, "b")
        assertThat(book.settle { if (it == sam) true else null }).isTrue()
        assertThat(shelf.files.keys).containsExactly(sam)
        assertThat(book.open(hiking).notes).isEqualTo("a")
        book.settle { true }
        assertThat(again(hiking).notes).isEqualTo("a")
    }

    @Test fun `what a crash left behind goes, of its own kind alone`() {
        for (key in listOf("c-1", "c-2", "g-1", "g-2")) shelf.files[key] = Card("a").toBytes()
        // It cannot be told who there is.
        book.sweep(CardBook.CONTACT) { null }
        assertThat(shelf.files).hasSize(4)
        book.sweep(CardBook.CONTACT) { setOf("c-1") }
        assertThat(shelf.files.keys).containsExactly("c-1", "g-1", "g-2")
        book.sweep(CardBook.GROUP) { setOf("g-2", "g-3") }
        assertThat(shelf.files.keys).containsExactly("c-1", "g-2")
        // The last one was removed.
        book.sweep(CardBook.CONTACT) { emptySet() }
        assertThat(shelf.files.keys).containsExactly("g-2")
    }

    @Test fun `one that cannot be opened just now is not an empty one`() {
        write(sam, "a")
        book.settle { true }
        shelf.shut = true
        assertThrows(IOException::class.java) { book.open(sam) }
        shelf.shut = false
        assertThat(book.open(sam).notes).isEqualTo("a")
        // Nor is one that makes no sense to this version.
        shelf.files[sam] = "x".toByteArray()
        assertThrows(Exception::class.java) { book.open(sam) }
    }

    @Test fun `a number is dialled without anything but its digits`() {
        assertThat(dialable("+1 (202) 555-0123")).isEqualTo("+12025550123")
        assertThat(dialable("+44 (0) 7700 900123")).isEqualTo("+447700900123")
        assertThat(dialable("(+1) 202")).isEqualTo("+1202")
        assertThat(dialable("07700 / 900123")).isEqualTo("07700900123")
        assertThat(dialable("*#06#")).isEqualTo("06")
        assertThat(dialable("later")).isNull()
        assertThat(dialable("+")).isNull()
        assertThat(dialable("")).isNull()
    }

    @Test fun `of two numbers the first is dialled, and nothing after a pause`() {
        assertThat(dialable("020 79460123,55")).isEqualTo("02079460123")
        assertThat(dialable("+44 20 79460123;55")).isEqualTo("+442079460123")
        assertThat(dialable("1,2;3+4")).isEqualTo("1")
        assertThat(dialable("020 79460123 / 07700 900123")).isEqualTo("02079460123")
        assertThat(dialable("020 79460123/07700 900123")).isEqualTo("02079460123")
        assertThat(dialable("+44 20 79460123 / +44 7700 900123")).isEqualTo("+442079460123")
        assertThat(dialable("020 79460123 +44 7700 900123")).isEqualTo("02079460123")
        // These are one.
        assertThat(dialable("020/79460123")).isEqualTo("02079460123")
        assertThat(dialable("+44 / (0) 7700 / 900123")).isEqualTo("+447700900123")
    }

    @Test fun `nothing on it gets into a log`() {
        assertThat(Card("secret", "123").toString()).isEqualTo("Card")
    }
}
