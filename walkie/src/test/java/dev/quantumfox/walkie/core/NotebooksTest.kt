package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Test
import java.util.concurrent.CopyOnWriteArrayList

/** Two books of notes that read as one, and contacts who notice nothing of the other. */
class NotebooksTest : PhonesTest() {
    private var now = 1_000_000L
    private val contacts = NoteBook(MemoryNotes()) { now }
    private val groups = NoteBook(MemoryNotes(), Note.AS_POSTED) { now }
    private val records = MutableStateFlow(GroupRecords())
    private val both = Notebooks(contacts, groups, records)

    private fun group(id: String, state: GroupRecord.State = GroupRecord.State.IN, muted: Boolean = false) = GroupRecord(id, "Hiking", hosting = true, state = state, muted = muted)
    private fun NoteBook.came(id: String, from: String, seq: Long = 0, kind: Kind = Kind.TEXT, whole: Boolean = true) {
        assertThat(incoming(id, from, Quality.STANDARD, now, heard = false, kind, seq = seq, postedAt = seq)).isTrue()
        ended(id, 5)
        if (whole) more(id, from, 0, List(5) { byteArrayOf(1) })
    }

    @Test fun `without a group it is the contacts' own list and nothing else`() {
        contacts.load(); groups.load()
        contacts.came("1", "ann")
        assertThat(both.notes.value).isSameInstanceAs(contacts.notes.value)
        // Something left over from a group nobody knows any more.
        groups.came("2", "g", seq = 5)
        assertThat(both.notes.value).isSameInstanceAs(contacts.notes.value)
        assertThat(both.of("2")).isNull()
        assertThat(both.due(1)).isEmpty()
    }

    @Test fun `contacts first and then the groups, each in the order of its own`() {
        contacts.load(); groups.load()
        records.value = GroupRecords(groups = listOf(group("g")))
        contacts.came("1", "ann"); now++
        groups.came("4", "g", seq = 9); now++
        groups.came("3", "g", seq = 5); now++
        contacts.came("2", "ann")
        assertThat(both.notes.value.map { it.id }).containsExactly("1", "2", "3", "4").inOrder()
    }

    @Test fun `what has not been given its place and what was wiped is not seen`() {
        contacts.load(); groups.load()
        records.value = GroupRecords(groups = listOf(group("g"), group("w", GroupRecord.State.WIPED), group("o", GroupRecord.State.OUT)))
        groups.came("1", "the link of somebody in g")
        groups.came("2", "w", seq = 1)
        groups.came("3", "o", seq = 1)
        assertThat(both.notes.value.map { it.id }).containsExactly("3")
        for (hidden in listOf("1", "2")) {
            assertThat(both.of(hidden)).isNull()
            assertThat(both.audio(hidden)).isEmpty()
            assertThat(both.inGroup(hidden)).isFalse()
            both.heard(hidden)
            assertThat(groups.of(hidden)!!.heard).isFalse()
        }
    }

    @Test fun `what is done to a note is done where it is`() {
        contacts.load(); groups.load()
        records.value = GroupRecords(groups = listOf(group("g")))
        contacts.came("c", "ann", kind = Kind.VOICE); groups.came("g1", "g", seq = 1, kind = Kind.VOICE)
        assertThat(both.inGroup("g1")).isTrue(); assertThat(both.inGroup("c")).isFalse()
        for ((id, book) in listOf("c" to contacts, "g1" to groups)) {
            assertThat(both.audio(id)).hasSize(5)
            both.heard(id); both.finished(id)
            assertThat(book.of(id)!!.let { it.heard && it.missed && it.doneAt == now }).isTrue()
            both.unheard(id)
            assertThat(book.of(id)!!.heard).isFalse()
            both.heard(id); both.finished(id)
        }
        now += 100
        assertThat(both.due(50).map { it.id }).containsExactly("c", "g1").inOrder()
    }

    @Test fun `a contact who gives a note the id of one in a group does not get in its place`() {
        contacts.load(); groups.load()
        val g = group("g")
        records.value = GroupRecords(groups = listOf(g))
        both.arrived()
        groups.came("x", "g", seq = 1, kind = Kind.VOICE)
        assertThat(both.arrived()).isTrue()
        contacts.came("1", "mallory")
        assertThat(both.arrived()).isTrue()
        assertThat(contacts.incoming("x", "mallory", Quality.STANDARD, now, heard = false, Kind.TEXT)).isTrue()
        contacts.ended("x", 1); contacts.more("x", "mallory", 0, listOf(byteArrayOf(9)))
        assertThat(both.arrived()).isFalse()
        assertThat(both.notes.value.map { it.id to it.contactId }).containsExactly("1" to "mallory", "x" to "g").inOrder()
        assertThat(both.of("x")!!.contactId).isEqualTo("g")
        assertThat(both.audio("x")).hasSize(5)
        // Burning goes by this.
        assertThat(both.inGroup("x")).isTrue()
        contacts.heard("x"); contacts.finished("x")
        assertThat(both.of("x")!!.heard).isFalse()
        now += 100
        assertThat(both.due(50)).isEmpty()
        both.heard("x"); both.finished("x")
        assertThat(contacts.of("x")!!.kind).isEqualTo(Kind.TEXT)
        now += 100
        assertThat(both.due(50).map { it.contactId }).containsExactly("g")
        // Once that of the group has burned there is only the other, and it is about that one again.
        assertThat(groups.burnFor("x", setOf(2))).isTrue()
        assertThat(both.of("x")!!.contactId).isEqualTo("mallory")
        assertThat(both.inGroup("x")).isFalse()
        assertThat(both.audio("x")).hasSize(1)
        assertThat(both.notes.value.map { it.contactId }).containsExactly("mallory", "mallory")
    }

    @Test fun `groups that cannot be opened do not say that the contacts are shut`() {
        contacts.load()
        assertThat(both.opened).isTrue()
        records.value = GroupRecords(groups = listOf(group("g")))
        assertThat(both.opened).isFalse()
        groups.load()
        assertThat(both.opened).isTrue()
    }

    @Test fun `it changes with either book and with the groups there are`() = test {
        contacts.load(); groups.load()
        val seen = CopyOnWriteArrayList<List<String>>()
        val looking = kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Default).launch { both.notes.collect { seen += it.map { n -> n.id } } }
        until { seen.size == 1 }
        groups.came("1", "g", seq = 1)
        delay(30)
        // Nobody has to draw anything for what is not seen.
        assertThat(seen).containsExactly(emptyList<String>())
        records.value = GroupRecords(groups = listOf(group("g")))
        until { seen.last() == listOf("1") }
        contacts.came("2", "ann")
        until { seen.last() == listOf("2", "1") }
        records.value = GroupRecords(groups = listOf(group("g", GroupRecord.State.WIPED)))
        until { seen.last() == listOf("2") }
        looking.cancel()
    }

    // ---- the sound of a message ----

    @Test fun `a message to a group is news once, and what was there when they opened is none`() {
        contacts.came("old", "ann"); contacts.load()
        assertThat(both.arrived()).isFalse()
        records.value = GroupRecords(groups = listOf(group("g")))
        groups.came("1", "g", seq = 1)
        // They are opened later than the contacts.
        assertThat(both.arrived()).isFalse()
        groups.load()
        assertThat(both.arrived()).isFalse()
        groups.came("2", "g", seq = 2)
        assertThat(both.arrived()).isTrue()
        assertThat(both.arrived()).isFalse()
        contacts.came("3", "ann")
        assertThat(both.arrived()).isTrue()
    }

    @Test fun `contacts are heard of while the groups cannot be opened`() {
        contacts.load()
        records.value = GroupRecords(groups = listOf(group("g")))
        assertThat(both.arrived()).isFalse()
        contacts.came("1", "ann")
        assertThat(both.arrived()).isTrue()
    }

    @Test fun `on the host's phone it is news when it has its place, and one's own never is`() {
        contacts.load(); groups.load()
        records.value = GroupRecords(groups = listOf(group("g")))
        both.arrived()
        groups.came("1", "the link of ann")
        assertThat(both.arrived()).isFalse()
        assertThat(groups.post("1", "g", 2, "Ann", 7)).isTrue()
        assertThat(both.arrived()).isTrue()
        groups.file("g", Kind.TEXT, "mine".toByteArray(), 0, now)
        assertThat(both.arrived()).isFalse()
    }

    @Test fun `a muted group makes no sound, also not later for what came meanwhile`() {
        contacts.load(); groups.load()
        records.value = GroupRecords(groups = listOf(group("g", muted = true), group("h")))
        both.arrived()
        groups.came("1", "g", seq = 1); groups.came("2", "g", seq = 2, whole = false)
        assertThat(both.arrived()).isFalse()
        groups.came("3", "h", seq = 1); groups.came("4", "g", seq = 3)
        assertThat(both.arrived()).isTrue()
        records.value = GroupRecords(groups = listOf(group("g"), group("h")))
        assertThat(both.arrived()).isFalse()
        // Only what was here by then.
        groups.more("2", "g", 0, List(5) { byteArrayOf(1) })
        assertThat(both.arrived()).isTrue()
    }

    @Test fun `silenced as it was spoken it is no message, until it went wrong`() {
        contacts.load(); groups.load(); both.arrived()
        contacts.came("1", "ann", kind = Kind.VIDEO); both.hushed("1")
        assertThat(both.arrived()).isFalse()
        both.again("1")
        assertThat(both.arrived()).isTrue()
    }

    @Test fun `what follows from others is always what they are now`() = runBlocking<Unit> {
        val a = MutableStateFlow(1); val b = MutableStateFlow(2)
        val sum = joined(a, b) { a.value + b.value }
        assertThat(sum.value).isEqualTo(3)
        a.value = 5
        assertThat(sum.value).isEqualTo(7)
        val seen = launch { withTimeout(5_000) { assertThat(sum.take(2).toList()).containsExactly(7, 9).inOrder() } }
        delay(30)
        // The same again is not said again.
        a.value = 6; b.value = 1
        delay(30)
        b.value = 3
        seen.join()
    }
}
