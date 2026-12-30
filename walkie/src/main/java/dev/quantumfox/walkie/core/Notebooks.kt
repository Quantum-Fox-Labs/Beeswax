package dev.quantumfox.walkie.core

import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.emitAll
import kotlinx.coroutines.flow.flow

/**
 * What the screens, the loudspeaker and the vault see of the notes, whichever [NoteBook] each is in: that of
 * the contacts, or that of the groups. Anything another phone has to hear of, such as burning one, goes
 * through that one's [WalkieEngine] instead.
 *
 * Of a group only what has a place there is seen. What somebody has sent to the host and nobody has been given yet
 * lies under the id of their link, and that is no group.
 */
class Notebooks(
    private val contacts: NoteBook, private val groups: NoteBook, private val records: StateFlow<GroupRecords>,
    /** See [GroupVoices.announced]. */
    private val announced: (Note) -> Boolean = { true },
) {

    private fun shown(note: Note, all: GroupRecords = records.value) = all.group(note.contactId).let { it != null && it.state != GroupRecord.State.WIPED }
    private val shownOnce = Once<List<Note>, GroupRecords, List<Note>> { notes, all -> notes.filter { shown(it, all) } }
    /** The groups' alone. */
    internal val ofGroups: StateFlow<List<Note>> = joined(groups.notes, records) { shownOnce.of(groups.notes.value, records.value) }

    private val bothOnce = Once<List<Note>, List<Note>, List<Note>> { one, theirs -> if (theirs.isEmpty()) one else ofContacts(theirs, one) + theirs }
    /** See [NoteBook.notes]. First the contacts', then the groups', each in the order of its own; those of one person or group are to be read as they come. */
    val notes: StateFlow<List<Note>> = joined(contacts.notes, groups.notes, records) {
        // As long as there are none it is the very same list.
        bothOnce.of(contacts.notes.value, ofGroups.value)
    }
    /** See [NoteBook.opened]. Those of groups count only if there is one. */
    val opened: Boolean get() = contacts.opened && (groups.opened || records.value.groups.isEmpty())

    /**
     * Whether one of a group goes by this id. A contact may give one of theirs an id they know from a group, but nobody can do
     * so there: see [hereId]. So that of the group is meant, and the other is not seen as long as there are both. This asks the
     * list, for the book may be busy opening, and contacts do not wait for that.
     */
    private fun ofGroup(id: String) = groups.notes.value.any { it.id == id && shown(it) }
    private fun ofContacts(theirs: List<Note>, one: List<Note> = contacts.notes.value): List<Note> = theirs.mapTo(HashSet()) { it.id }.let { taken -> one.filter { it.id !in taken } }

    private fun group(id: String) = groups.of(id)?.takeIf(::shown)
    private fun book(id: String) = if (ofGroup(id) || contacts.of(id) == null && group(id) != null) groups else contacts

    fun of(id: String): Note? = book(id).of(id)
    /** Whether it was said in a group. */
    fun inGroup(id: String): Boolean = book(id) === groups
    fun audio(id: String): List<ByteArray> = book(id).audio(id)
    fun heard(id: String) = book(id).heard(id)
    fun finished(id: String, played: Int = Int.MAX_VALUE) = book(id).finished(id, played)
    fun unheard(id: String) = book(id).unheard(id)
    fun due(burnAfterMs: Long): List<Note> = contacts.due(burnAfterMs).filter { !ofGroup(it.id) } + groups.due(burnAfterMs).filter(::shown)

    // ---- what has just come in ----

    private val fromContacts = Arrivals()
    /** With one of their own, as they are opened at another time, or not at all. */
    private val fromGroups = Arrivals()

    /** Whether there is something new since the last time, that is not from a muted group nor plays by itself. See [Arrivals.any]. */
    @Synchronized fun arrived(): Boolean {
        // Whether they are open is asked first: between the two they may open, and all the old ones would count as new.
        val opened = contacts.opened
        val one = fromContacts.any(ofContacts(ofGroups.value), opened)
        val openedToo = groups.opened
        val theirs = ofGroups.value
        theirs.forEach { if (it.whole && records.value.group(it.contactId)?.muted == true) fromGroups.hushed(it.id) }
        // Both have to look.
        val other = fromGroups.any(theirs.filter(announced), openedToo)
        return one || other
    }
    /** See [Arrivals.hushed]. Only of contacts: for groups see [announced]. */
    fun hushed(id: String) = fromContacts.hushed(id)
    fun again(id: String) = fromContacts.again(id)
}

/** Many ask for the same, and there may be thousands of notes in it. So it is only worked out anew once one of the two it follows [from] is another. */
private class Once<A : Any, B : Any, R>(private val from: (A, B) -> R) {
    @Volatile private var last: Triple<A, B, R>? = null
    fun of(a: A, b: B): R = last?.takeIf { it.first === a && it.second === b }?.third ?: from(a, b).also { last = Triple(a, b, it) }
}

/** One that follows from [parts], and is at every moment what they are at that moment. */
internal fun <T> joined(vararg parts: StateFlow<*>, now: () -> T): StateFlow<T> = object : StateFlow<T> {
    override val value: T get() = now()
    override val replayCache: List<T> get() = listOf(value)
    override suspend fun collect(collector: FlowCollector<T>): Nothing {
        // The first at once, as from any other.
        flow { emit(now()); emitAll(combine(parts.asList()) { now() }) }.distinctUntilChanged().collect(collector)
        awaitCancellation()
    }
}
