package dev.quantumfox.walkie.core

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged

// Who is speaking in a group, for the screens, whether or not they can be heard already: this is only what the host's phone
// says of it, and it ends when what they said is here.

/** One who is speaking in a group, or has just finished and whose voice is still on its way here. */
data class Talker(
    val number: Int, val name: String,
    /** Still. Otherwise they have let go a moment ago, or their line has gone, and what they said may yet come, or not. */
    val speaking: Boolean,
    /** The voices and videos of theirs that were here before this one. */
    private val before: Set<String> = emptySet(),
    /** With the queue on: the voices of this phone's owner that have no place yet, and were begun after theirs. */
    val goesBefore: Set<String> = emptySet(),
    val incognito: Boolean = false,
) {
    /** Whether [note], which can be played already, is what they were saying. */
    internal fun said(note: Note) = !speaking && isNew(note)
    /** Whether [note] can be played, and is not one of those. */
    internal fun isNew(note: Note) = note.id !in before && note.isOf(number) && note.playable

    override fun toString() = "Talker(speaking=$speaking)"
}
internal fun Note.isOf(number: Int) = !mine && kind == Kind.VOICE && author == number
/** The same, or what they have filmed. */
private fun Note.wasMadeBy(number: Int) = !mine && plays && author == number

/** What goes on in a group at this moment. */
data class GroupTalk(
    /** Not this phone's owner. Whoever began first is in front. */
    val talkers: List<Talker> = emptyList(),
    /**
     * With the queue on: after how many others comes what this phone's owner is saying, or has said and has yet to be given its
     * place. 0: after nobody, as far as is known here. 1 is "Yours comes next".
     */
    val ahead: Int = 0,
    /** Somebody who began before this phone's owner still speaks, or a video from here is still on its way, so what is being said or filmed here does not reach the others yet. */
    val held: Boolean = false,
) {
    override fun toString() = "GroupTalk" // nor how many
}

/**
 * Those of whom there is no voice yet in [conversation], as it is about to be shown. What is known of the two may have changed one after
 * the other, and nobody is to be there twice.
 */
fun List<Talker>.notYetIn(conversation: List<Note>): List<Talker> = filter { one -> conversation.none(one::said) }

/** By group; one in which nobody speaks and nothing waits is not in it. [elapsedMs] never goes back. */
fun groupTalk(people: StateFlow<List<ContactState>>, notes: StateFlow<List<Note>>, elapsedMs: () -> Long): Flow<Map<String, GroupTalk>> = channelFlow {
    val watches = HashMap<String, TalkWatch>()
    combine(people, notes) { _, _ -> }.collectLatest {
        while (true) {
            // The notes first: whoever has finished is said to have before what they said is here.
            val all = notes.value
            val groups = people.value.mapNotNull { it.group }
            watches.keys.retainAll(groups.mapTo(HashSet()) { it.record.id })
            val now = elapsedMs()
            val told = HashMap<String, GroupTalk>()
            for (group in groups) {
                val id = group.record.id
                val talk = watches.getOrPut(id, ::TalkWatch).look(group, all.filter { it.contactId == id }, now)
                if (talk != GroupTalk()) told[id] = talk
            }
            send(told)
            delay((watches.values.mapNotNull { it.nextAt }.minOrNull() ?: break) - now)
        }
    }
}.distinctUntilChanged()

/** One group, looked at again and again. What it reckons of the order is what the host's [TalkQueue] does, as far as it can be known here. */
internal class TalkWatch {
    private class One(val number: Int) {
        var before = emptySet<String>()
        var stoppedAt: Long? = null
        /** What they said has been offered, and is on its way. */
        var coming: String? = null
        /** When they are gone in any case, once they have stopped. */
        val until get() = stoppedAt?.let { it + if (coming == null) SOON_MS else COMING_MS }
    }
    private val ones = ArrayList<One>()

    /** A voice of somebody else's that may still wait at the host for its place. */
    private class Place(val number: Int) { var open = true }
    /** In the order they were begun. Whoever has finished behind somebody who still speaks has to wait as well. */
    private val line = ArrayList<Place>()

    /** One of this phone's own that has no place yet: what still comes [before] it, and whose bubbles were there when it was begun. */
    private class Own(var before: List<Place>, val under: List<One>, /** Whoever spoke then. */ val began: List<Place> = before)
    private val own = LinkedHashMap<String, Own>()
    private var first = true

    /** When to look again if nothing changes. */
    val nextAt: Long? get() = ones.mapNotNull { it.until }.minOrNull()

    fun look(group: GroupPart, notes: List<Note>, now: Long): GroupTalk {
        // Without the host nobody knows, and nothing comes.
        if (group.standing != Standing.HERE && group.standing != Standing.HOSTING) ones.clear()
        val talking = if (group.standing == Standing.HERE || group.standing == Standing.HOSTING) group.talking.filter { group.record.person(it)?.state == PersonRecord.State.IN } else emptyList()
        ones.removeAll { one -> group.record.person(one.number)?.state != PersonRecord.State.IN || one.stoppedAt != null && one.number in talking }
        for (number in talking) {
            val one = ones.firstOrNull { it.number == number } ?: One(number).also(ones::add)
            // Whatever comes while they speak is something they said earlier.
            one.before = notes.filter { it.wasMadeBy(number) }.mapTo(HashSet()) { it.id }
        }
        // Whoever has finished and begun again comes after those who began meanwhile. The others keep where they are.
        val inOrder = talking.map { number -> ones.first { it.number == number } }.iterator()
        for (at in ones.indices) if (ones[at].number in talking) ones[at] = inOrder.next()
        ones.removeAll { one -> one.number !in talking && one.over(notes, now) }

        val queue = group.record.queue
        lineUp(talking)
        line.removeAll { group.record.person(it.number)?.state != PersonRecord.State.IN || !queue && !it.open }
        for (note in notes) if (note.mine && note.seq == 0L) when {
            note.kind == Kind.VOICE -> own.getOrPut(note.id) { if (first) Own(emptyList(), emptyList()) else Own(line.toList(), ones.toList()) }
            // Only while it is being filmed. An earlier host gives it no place, so it is not said whom it waits for.
            note.video && note.total < 0 -> own.getOrPut(note.id) { Own(emptyList(), emptyList(), line.toList()) }
        }
        first = false
        own.keys.retainAll(notes.filter { it.mine && it.seq == 0L }.mapTo(HashSet()) { it.id })
        own.values.forEach { mine -> mine.before = if (queue) mine.before.filter { it in line } else emptyList() }

        return GroupTalk(
            ones.map { one ->
                val goesBefore = if (queue) own.filterValues { one in it.under }.keys.toSet() else emptySet()
                group.record.person(one.number)!!.let { Talker(one.number, it.name, one.stoppedAt == null, one.before, goesBefore, it.incognito) }
            },
            own.values.firstOrNull { it.before.isNotEmpty() }?.before?.distinctBy { it.number }?.size ?: 0,
            // What is still being said is the last. With the queue off nothing waits for its place, but only one goes out as it is said.
            own.values.lastOrNull()?.began?.any { it.open && it in line } == true || notes.any { it.video && it.id in own && it.id != own.keys.last() && !it.delivered },
        )
    }

    private fun lineUp(talking: List<Int>) {
        val open = line.filter { it.open }
        var at = 0
        for (number in talking) {
            val same = (at until open.size).firstOrNull { open[it].number == number }
            // Whoever is behind those who began after them has finished and begun again.
            if (same == null) line += Place(number) else { for (n in at until same) open[n].open = false; at = same + 1 }
        }
        for (n in at until open.size) open[n].open = false
        // With nobody before it, it has its place.
        while (line.firstOrNull()?.open == false) line.removeAt(0)
        // Far more than there are people. A host that says anything at all is not to make it longer for ever.
        while (line.size > MOST_PLACES) line.removeAt(line.indexOfFirst { !it.open }.coerceAtLeast(0))
    }

    /** They have finished. Whether nothing is to be waited for any more: it is here, it was burned, or it does not come. */
    private fun One.over(notes: List<Note>, now: Long): Boolean {
        if (stoppedAt == null) stoppedAt = now
        val new = notes.filter { it.wasMadeBy(number) && it.id !in before }
        // Of a video on its way nobody knows whether it is this: a voice that is here goes before it.
        val said = new.firstOrNull { it.playable } ?: new.firstOrNull()
        if (said == null && coming != null || said?.playable == true) return true
        coming = said?.id
        return now >= until!!
    }

    internal companion object {
        /** In the line, with those that are over. */
        private const val MOST_PLACES = 64
        /** By then the host has offered it, unless it waits there for others, or there is nothing. */
        const val SOON_MS = 3_000L
        /** Offered, and not a word of it has come. */
        const val COMING_MS = 15_000L
    }
}

/** A voice or video from a group that can be heard now, [byItself] or because somebody here wanted to. */
data class HeardInGroup(val groupId: String, val noteId: String, val author: Int, /** Empty if it is [mine]. */ val name: String, val mine: Boolean, val byItself: Boolean, val incognito: Boolean = false) {
    override fun toString() = "HeardInGroup" // never a name
}
