package dev.quantumfox.walkie.core

/**
 * On the host's phone: what goes on to the others while it is still being said. Which one that is, and how it ends, [GroupHall] says; there is only
 * ever one for each group. It keeps no sound of its own, only where the packets are, and takes whatever is new [from] the book of notes.
 *
 * Whoever cannot be told the next of it gets no more this way, and has the rest with the note, which is offered to everybody afterwards.
 *
 * Of speech nothing is answered. It goes only a little ahead of the clock, so that whoever had to wait with a minute of it does not fill the
 * connection for everybody. A video is ten times as much, so it goes to few, and only so far ahead of what each of them says is there.
 *
 * Used on the engine's thread, but for [live].
 */
internal class Air(
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 },
    /** How long the answer about a video may take. */
    private val stalledMs: Long = 10_000,
    /** A contact goes before all this: then videos come only as notes, and speech hardly goes ahead. */
    private val busy: () -> Boolean = { false },
    private val from: (id: String, start: Int) -> List<ByteArray>,
) {
    /** Somebody who is there and hears it as it is said, [far] away or on this very phone. [who]: whose answers are theirs. [hears] answers whether that could be told. */
    class Hearer(val far: Boolean = true, val who: String = "", val hears: (GroupFrames.Live) -> Boolean) {
        internal var sent = 0
        internal var on = true
        /** Of a video: how much they have said they have, up to where they were last asked, and since when that has been without an answer. */
        internal var had = 0
        internal var asked = 0
        internal var since = 0L
    }

    private class Item(val note: Note, val author: Int, val hearers: List<Hearer>, val since: Long) {
        val pieces = ArrayList<ByteArray>()
        var begun = false
        /** Speech, with more in a packet than its quality makes. */
        var tooMuch = false
    }
    private val items = LinkedHashMap<String, Item>()

    private var films = 0
    /** Who was shown a video as it was filmed, and which one that was last. */
    private val shown = HashMap<String, Int>()

    /** Those that somebody elsewhere hears at this moment, or is about to. From any thread. */
    @Volatile var live = emptyList<Note>()
        private set

    /** Some of it may be here already: that goes out at once. Once for each [note]. */
    fun begin(note: Note, author: Int, hearers: List<Hearer>) {
        val to = if (note.video) few(hearers) else hearers
        if (to.isEmpty()) return
        items[note.id] = Item(note, author, to, elapsedMs())
        pour(note.id)
    }

    /** Those who are shown a video: at most so many, over all groups, and first whoever has gone without for longest. */
    private fun few(hearers: List<Hearer>): List<Hearer> {
        val (far, here) = hearers.partition { it.far }
        val room = if (busy()) 0 else MOST_SHOWN - items.values.filter { it.note.video }.sumOf { item -> item.hearers.count { it.far && it.on } }
        films++
        return far.sortedBy { shown[it.who] ?: 0 }.take(room.coerceAtLeast(0)).onEach { shown[it.who] = films } + here
    }

    /** There may be more of it. */
    fun pour(id: String) { items[id]?.let { goOn(it, all = false); look() } }

    /** [who] has said that so much of a video is there. */
    fun answered(id: String, who: String, count: Int) {
        val one = items[id]?.hearers?.firstOrNull { it.far && it.who == who } ?: return
        // They may say anything.
        if (count !in one.had + 1..one.asked) return
        one.had = count
        one.since = elapsedMs()
        pour(id)
    }

    fun end(id: String, how: House.End) {
        val item = items.remove(id) ?: return
        if (how != House.End.GONE) goOn(item, all = true)
        look()
        if (!item.begun) return
        val last = when (how) {
            House.End.WHOLE -> GroupFrames.Live.Whole(id, item.pieces.size)
            House.End.CUT -> GroupFrames.Live.Cut(id)
            House.End.GONE -> GroupFrames.Live.Gone(id)
        }
        // Also those who have not had all of it.
        item.hearers.forEach { it.hears(last) }
    }

    /** There are no lines any more. */
    fun clear() = items.keys.toList().forEach { end(it, House.End.CUT) }

    /** [all]: no more is to come, so nothing waits until there is enough for one write. */
    private fun goOn(item: Item, all: Boolean) {
        val id = item.note.id
        val video = item.note.video
        val new = from(id, item.pieces.size)
        item.pieces += new
        if (!video && new.any { it.size > item.note.quality.bitrate / 8 * Quality.PACKET_MS / 1000 }) item.tooMuch = true
        if (!item.begun) {
            // A button only brushed is nobody's business. A video is meant, however short.
            if (item.pieces.size < if (video) 1 else NoteBook.LEAST) return
            item.begun = true
            val begun = GroupFrames.Live.Begun(id, item.note.kind, item.note.quality, item.author, if (video) WalkieEngine.LIVE_FORMAT else 0)
            item.hearers.forEach { it.on = it.hears(begun) }
        }
        // Somebody's speech goes out over the same connection.
        val window = if (live.any { !it.video }) WalkieEngine.PARTS_AT_ONCE else WalkieEngine.LIVE_AHEAD
        val spoken = (elapsedMs() - item.since + if (busy()) AHEAD_BUSY_MS else AHEAD_MS) / Quality.PACKET_MS
        for (one in item.hearers) {
            val answers = video && one.far
            if (one.on && (one.far && item.tooMuch || answers && (busy() || one.asked > one.had && elapsedMs() - one.since >= stalledMs))) leave(one, id)
            val until = if (one.far && !video) minOf(item.pieces.size.toLong(), spoken).toInt() else item.pieces.size
            while (one.on && until - one.sent >= (if (all || video) 1 else item.note.quality.perWrite) && !(answers && one.sent - one.had >= window)) {
                val next = minOf(WalkieEngine.fitting(item.pieces, one.sent), until)
                val ask = answers && next - one.asked >= WalkieEngine.PARTS_AT_ONCE
                if (next == one.sent || !one.hears(GroupFrames.Live.Pieces(id, one.sent, item.pieces.subList(one.sent, next).toList(), ask))) { leave(one, id); break }
                one.sent = next
                if (ask) { if (one.asked == one.had) one.since = elapsedMs(); one.asked = next }
            }
        }
    }

    /** They are told, if that is possible, or they would wait for more. */
    private fun leave(one: Hearer, id: String) { one.on = false; one.hears(GroupFrames.Live.Cut(id)) }

    private fun look() { live = items.values.filter { item -> item.hearers.any { it.far && it.on } }.map { it.note } }

    private companion object {
        /** Some 84 kB/s, as worked out; 95 is what a host's phone was measured to get out in all. */
        const val MOST_SHOWN = 3
        /** How much more of speech may have gone out than could have been said since it began to: the rest comes with the note. */
        const val AHEAD_MS = 3_000L
        const val AHEAD_BUSY_MS = 1_000L
    }
}
