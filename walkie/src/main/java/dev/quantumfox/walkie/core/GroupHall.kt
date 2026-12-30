package dev.quantumfox.walkie.core

import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * What goes on in the groups on this phone, whether it hosts them or has joined them. It puts together what
 * others know a part of: [GroupBook] who is in which, [NoteBook] what was said and who has yet to get it,
 * and a [TalkQueue] for each group hosted here whose speech is next.
 *
 * On the host's phone a note is written down three times before anybody else gets it: when all of it is
 * here, before its author hears so; when it is given its place, with everybody who is to have it, before
 * they are offered it; and whenever one of them has. Whatever this phone dies in the middle of, [opened]
 * goes on from what is written down.
 *
 * However it ends, for one person or for all, that is written down before anything else, and everything after
 * that can be done again: the messages go, the others hear of it, and whoever it is about is told, on every
 * line, until they answer or it has been [GroupBook.TELL_FOR_MS]. Of one's own group nothing is ever owed to,
 * or taken from, somebody whose link is only there for that.
 *
 * All of it happens on the engine's thread; what the screens call comes there by itself.
 */
class GroupHall(
    private val book: GroupBook,
    private val wallMs: () -> Long = System::currentTimeMillis,
    /** Never goes back. */
    private val elapsedMs: () -> Long = { System.nanoTime() / 1_000_000 },
    /** Never given a name, an id, an address, a key, or how many there are. */
    private val log: (String) -> Unit = {},
    /** How long this phone has to have been to be reached before it gives anybody up; see [settled]. 0: it need not have been at all. */
    private val graceMs: Long = GRACE_MS,
    /** What plays by itself: told of what comes while it is still being said. Asked for each time, as it may be made later than this. */
    private val voices: () -> GroupVoices? = { null },
    /** Told once of each voice and video of somebody else's that is here whole and has its place, and how long ago it was given that. See [GroupVoices.came]. */
    private val voice: (note: Note, postedAgoMs: Long) -> Unit = { _, _ -> },
) : House, Aside {

    /** The one this is given to, and needed before that is started. */
    lateinit var engine: WalkieEngine

    /** What contacts say about it, see [Aside]. */
    private val invites = GroupInvites(book, wallMs, elapsedMs, log, { engine }, ::agree, ::out) { connects.contacts }
    /** And who of a group asks whom of it to connect. */
    private val connects: GroupConnects = GroupConnects(book, wallMs, elapsedMs, log, { engine }, { invites.pairs?.takeIf { invites.pairsOpen } }, { invites.ring() }, { graceMs == 0L || behind() <= graceMs })
    /** The engine that keeps the contacts, which has this as its [Aside]. Without one nobody can be invited. */
    var pairs: WalkieEngine? by invites::pairs
    /** Rings when a contact has asked this phone's owner in, or somebody of a group to connect. For one listener. */
    internal val invited: Flow<Unit> get() = invites.invited

    /** How a group is at this moment. Not written down. */
    data class Now(
        /** The numbers of the others who are speaking, whoever began first in front. */
        val talking: List<Int> = emptyList(),
        /** The host's phone has no room for more. */
        val full: Boolean = false,
        /** On the phone of one who has joined: that one has none, so nothing more comes to it. */
        val fullHere: Boolean = false,
    ) {
        override fun toString() = "Now" // nor how many
    }

    private val _now = MutableStateFlow<Map<String, Now>>(emptyMap())
    /** By group. One that is not in it is quiet. */
    val now: StateFlow<Map<String, Now>> = _now.asStateFlow()

    /** A group hosted here. */
    private class Room(val id: String, val queue: TalkQueue) {
        /** To be given their place, in this order. Something only stays here while it cannot be written down. */
        val ready = LinkedHashSet<String>()
        /** Who was there when somebody began to speak or film. Whoever joins after that has not missed anything. */
        val there = HashMap<String, Set<Int>>()
        /** The one that goes out to the others while it is still being said. */
        var onAir: String? = null
        /** As last looked at. */
        var talking = emptyList<Int>()
        /** Rings when a place in the [queue] may have to be given up. */
        var alarm: Job? = null
        var alarmAt = 0L
    }
    private val rooms = HashMap<String, Room>()

    /** What somebody has been told on the line they are on. */
    private class Told(var group: GroupFrames.Group? = null, var talking: List<Int> = emptyList()) {
        /** The mark of the group's picture, empty for none. Null: nothing has been said of it. */
        var picture: String? = null
        /** The one they have asked for and not been sent yet, and the one they were sent since [picture] was said. */
        var wants: String? = null
        var sent: String? = null
    }
    private val told = HashMap<String, Told>()

    /** How often a host has said how the group is since [from], and the last of it where that is more than anybody needs. */
    private class Heeded(var from: Long) {
        var times = 0
        var waiting: GroupFrames.Group? = null
    }
    private val heeded = HashMap<String, Heeded>()

    /** On the phone of one who has joined: the group's picture, on its way here over the line there is. */
    private val coming = HashMap<String, PictureComing>()
    /**
     * How often within the hour since [from], whatever lines there were. Each picture that is asked for is written down here, and
     * it is the host who says that there is another. Each that is handed out is sent from here, and anybody can call again for it.
     */
    private class Pictured(var from: Long) { var times = 0 }
    private val fetched = HashMap<String, Pictured>()
    private val handed = HashMap<String, Pictured>()
    private fun HashMap<String, Pictured>.hour(link: Contact): Pictured {
        val now = elapsedMs()
        return getOrPut(link.id) { Pictured(now) }.also { if (now - it.from >= HOUR_MS) { it.from = now; it.times = 0 } }
    }

    /** On the phone of one who has joined: when what the host said of who is speaking is no longer believed. */
    private val quietAt = HashMap<String, Long>()
    /** Rings then. One for each group, however often the host says something. */
    private val quieting = HashMap<String, Job>()

    /** On the phone of one who has joined: when what is on its way here was posted, by the host's word and [elapsedMs]. */
    private val postedAt = HashMap<String, Long>()

    /** This phone has no room for more. */
    private var full = false

    /** Something that is there, but for gaps of up to [gapMs]. */
    private class There(private val gapMs: Long) {
        private var from = 0L
        private var last: Long? = null
        fun seen(now: Long) { if (!lately(now)) from = now; last = now }
        private fun lately(now: Long) = last.let { it != null && now - it <= gapMs }
        fun since(now: Long, ms: Long) = lately(now) && now - from >= ms
    }
    /** That the others could come by. */
    private var reached = There(graceMs)
    /** The hosts of the groups this phone has joined, by link. */
    private val hosts = HashMap<String, There>()
    /** Since when a host has been turning down whoever left, by link. Not kept between runs, and then it is counted anew. */
    private val turnedDown = HashMap<String, Long>()
    /** This phone's clock and [elapsedMs] when it was started, or something was first ended. Null once the clock can be believed. */
    private var startedAt: Pair<Long, Long>? = null

    private val records get() = book.records.value
    private fun hosted(id: String) = records.group(id)?.takeIf { it.hosting && it.state == GroupRecord.State.IN }
    private fun joined(id: String) = records.group(id)?.takeIf { !it.hosting && it.state == GroupRecord.State.IN }
    private fun room(group: GroupRecord) = rooms.getOrPut(group.id) { Room(group.id, TalkQueue(group.queue)) }
    private fun numbers(group: GroupRecord) = group.present.mapTo(HashSet()) { it.number }

    // ---- for the screens ----

    /** Null if there is nothing left of a name, or this phone hosts as many as it can carry. It works without a network. */
    suspend fun start(name: String, myName: String): GroupRecord? {
        val clean = cleanName(name) ?: return null
        val mine = cleanName(myName) ?: return null
        return engine.onThread { book.start(clean, mine) }
    }

    /** A way in for whoever is given it: [Contact.invite] of the link. The first of a group needs the network, for the address. */
    suspend fun oneTime(groupId: String): GroupBook.Door = engine.onThread {
        var door = book.oneTime(groupId)
        if (door === GroupBook.Door.NoAddress) {
            engine.newAddress().let { book.housed(groupId, it.address, it.key) }
            door = book.oneTime(groupId)
        }
        agree()
        door
    }

    class Joined(val groupId: String?, val problem: GroupProblem?)

    /** With a one-time link: the group, or why not. */
    suspend fun join(way: Invite, name: String, incognito: Boolean): Joined {
        val clean = cleanName(name) ?: return Joined(null, GroupProblem.NO_OWN_NAME)
        return engine.onThread {
            book.refuses(way)?.let { Joined(null, it) } ?: Joined(book.joinWith(way, clean, incognito)!!.also { agree() }.id, null)
        }
    }

    /** The same, for whoever does not ask why. */
    suspend fun joinWith(way: Invite, name: String, incognito: Boolean): String? = join(way, name, incognito).groupId

    /** The host's. Turned off, everything that waits in the [queue] goes out now. */
    suspend fun switches(groupId: String, queue: Boolean, mayAsk: Boolean) = engine.onThread {
        book.switches(groupId, queue, mayAsk)
        hosted(groupId)?.let { group -> room(group).let { settle(it, it.queue.turn(group.queue, elapsedMs())) }; tell(group) }
        Unit
    }

    /** The host's: [switches], for whom only the first is of interest. False if it is not one's own, or is over. */
    suspend fun queue(groupId: String, on: Boolean): Boolean = engine.onThread {
        val group = hosted(groupId)
        if (group != null) switches(groupId, on, group.mayAsk)
        group != null
    }

    /** The host's: what everybody sees of the group, or null for none. The others have it as soon as they are there. False if it is not one's own, or is over. */
    suspend fun picture(groupId: String, picture: Picture?): Boolean = engine.onThread {
        val group = hosted(groupId) ?: return@onThread false
        val was = engine.pictures.of(groupId)
        if (!engine.pictures.set(groupId, picture)) { engine.pictures.set(groupId, was); throw NotSavedException() }
        tell(group)
        true
    }

    /** The host's: whether people can ask each other to connect. Off, what nobody has answered yet goes. False if it is not one's own, or is over. */
    suspend fun mayAsk(groupId: String, on: Boolean): Boolean = engine.onThread {
        val group = hosted(groupId)
        if (group != null) { switches(groupId, group.queue, on); connects.say() }
        group != null
    }

    // Asking to connect. As invites they hold as soon as they answer, and work without a network.

    suspend fun ask(groupId: String, number: Int): Boolean = ended { connects.ask(groupId, number) }
    suspend fun allow(askId: String): Boolean = ended { connects.allow(askId) }
    suspend fun refuse(askId: String): Boolean = ended { connects.refuse(askId) }
    suspend fun asksSeen(askIds: Collection<String>) = engine.onThread { book.asksSeen(askIds) }

    // Endings. They work without a network and without anybody there, and hold as soon as they answer. Each throws
    // [NotSavedException] if it could not be written down, most likely because the phone is full: then nothing has happened.

    /**
     * The host's: puts [number] out of the group, with [wipe] and with its messages on their phone. From this moment on
     * they are given nothing more, nor is anything of theirs taken; what they had said and was still waiting for its turn is
     * not said. They hear of it when they are next there, for thirty days, and until then [GroupRecords.links] has a link
     * that is parting. False if they are not in it, or it is not a group of one's own that goes on; the host cannot be put out.
     */
    suspend fun remove(groupId: String, number: Int, wipe: Boolean): Boolean = ended { book.remove(groupId, number, wipe) }

    /** The host's: a way in that nobody has used is worth nothing from now on. False if somebody has come in by it a moment ago: they stay. */
    suspend fun takeBack(groupId: String, number: Int): Boolean = ended { book.takeWayBack(groupId, number) }

    /**
     * Anybody else's: out of the group by oneself. What was said stays here to be read, or with [delete] goes at once, and the
     * group with it. It goes in any case if the host was never reached. What the host does not have yet is not said any more.
     * False if one is not in it, or it is one's own: then there is [end].
     */
    suspend fun leave(groupId: String, delete: Boolean): Boolean = ended { book.leave(groupId, delete) }

    /** The host's: over for everybody. What was said stays on every phone. False if it is not one's own, or was over already. */
    suspend fun end(groupId: String): Boolean = ended {
        val group = hosted(groupId) ?: return@ended false
        // Whoever said it was told that it is here, so it is to be found here.
        val room = room(group)
        // Also what came just before this phone was last turned off, and has not been looked at yet.
        val here = engine.notes.notes.value.filter { it.whole && it.seq == 0L && place(it)?.group?.id == groupId }.map { it.id }
        settle(room, room.queue.turn(false, elapsedMs()) + here)
        try {
            // Without its place it would go with the line it came on.
            if (room.ready.isNotEmpty()) throw NotSavedException()
            book.end(groupId)
        } catch (e: NotSavedException) {
            room.queue.turn(group.queue, elapsedMs())
            throw e
        }
    }

    /**
     * Takes one that is over from this phone, with all that was said in it: also the line that is left of one that its host has
     * wiped. Whoever has yet to be told of its end still is. False while it goes on. If it is not there, that is as good.
     */
    suspend fun forget(groupId: String): Boolean = ended { book.forget(groupId) }

    // Invites. They hold as soon as they answer, like endings, and whoever it is about hears of it when they are next there.

    /** The host's: asks [contactIds] in, all or none. Whoever is in already, or has been asked, is passed over. False if it is not one's own, or is over. */
    suspend fun invite(groupId: String, contactIds: Collection<String>): Boolean = ended { book.invite(groupId, contactIds) }

    /** The host's: an invite goes from here and from their phone, and the way in with it. One that was declined is put away. False if they are in, or it is gone. */
    suspend fun takeBack(token: String): Boolean = ended { book.takeBack(token) }

    /** Whoever was asked says yes. False if it is gone, or was said before, or this phone is in too many. */
    suspend fun accept(token: String, name: String, incognito: Boolean): Boolean {
        val clean = cleanName(name) ?: return false
        return ended { book.join(token, clean, incognito) }
    }

    /** Or no, also after yes as long as there is no group here. One that is over is put away. False if there is none of these. */
    suspend fun decline(token: String): Boolean = ended { book.decline(token) }

    suspend fun invitesSeen(tokens: Collection<String>) = engine.onThread { book.invitesSeen(tokens) }

    /** The contacts are open, and some may have been removed: what was open with those goes, and nobody is put out of a group for it. */
    internal suspend fun contactsAre() = engine.onThread { invites.pairsOpen = true; invites.gone(); connects.say() }

    private suspend fun ended(change: () -> Boolean): Boolean = engine.onThread { dated(); change().also { if (it) agree() } }

    // ---- the engine's calls ----

    override fun seat(groupId: String): House.Seat? =
        records.group(groupId)?.takeIf { it.state == GroupRecord.State.IN }?.let { House.Seat(it.hosting, it.myNumber, it.goesOutAs) }

    override fun pictured(): Set<String> = records.groups.filter { it.state != GroupRecord.State.WIPED }.mapTo(HashSet()) { it.id }

    override fun opened() {
        rooms.values.forEach { it.alarm?.cancel() }
        rooms.clear()
        told.clear()
        heeded.clear()
        coming.clear()
        fetched.clear()
        handed.clear()
        quietAt.clear()
        quieting.clear()
        postedAt.clear()
        reached = There(graceMs)
        hosts.clear()
        turnedDown.clear()
        dated()
        _now.value = emptyMap()
        val notes = engine.notes
        full = !notes.hasRoom()
        // This phone may have died at any point of an ending.
        wipe()
        records.links.filter { it.role == Role.HOST && it.parting != Parting.NONE }.forEach { engine.forget(it.id) }
        for (group in records.groups) if (group.hosting) {
            // Written down after they were out of the group, or not at all. Some of them are still to be told what is burned.
            val told = records.links.filter { it.group == group.id && tells(it) }.mapTo(HashSet()) { it.number }
            val owed = (notes.notes.value.filter { it.contactId == group.id } + notes.burned(group.id)).flatMapTo(HashSet()) { it.owed }
            (owed - numbers(group)).forEach { notes.strike(group.id, it, burned = it !in told) }
            notes.burned(group.id).filter { it.owed.isEmpty() }.forEach { notes.forget(it.id, group.id) }
        }
        records.groups.filter { it.state != GroupRecord.State.IN }.forEach { close(it.id) }
        // Their authors may have been told that they are here, or not. Either way they are.
        for (note in notes.notes.value.filter { it.whole && it.seq == 0L }.sortedBy { it.at }) place(note)?.let { room(it.group).ready += note.id }
        rooms.values.forEach(::post)
        lookForRoom()
        records.groups.filter { it.hosting && it.state == GroupRecord.State.IN }.forEach(::tell)
        invites.opened()
        connects.opened()
    }

    override fun tidy() {
        clear()
        agree()
        val notes = engine.notes
        // Also what somebody was still saying here when it ended.
        records.groups.filter { it.state != GroupRecord.State.IN }.forEach { close(it.id) }
        notes.catchUp()
        for (room in rooms.values) {
            // It would ring too late once this phone has slept.
            room.alarm?.cancel()
            settle(room, room.queue.tick(elapsedMs()))
            post(room)
            room.there.keys.removeAll { id -> notes.of(id).let { it == null || it.seq != 0L } }
        }
        full = !notes.hasRoom() || rooms.values.any { it.ready.isNotEmpty() }
        lookForRoom()
        records.groups.filter { it.hosting && it.state == GroupRecord.State.IN }.forEach(::tell)
        quietAt.filterValues { elapsedMs() >= it }.keys.toList().forEach(::quiet)
        postedAt.keys.removeAll { notes.of(it)?.whole != false }
        invites.tidy()
        connects.say()
    }

    override fun lineUp(link: Contact): Frame? {
        told -= link.id
        heeded[link.id]?.waiting = null
        coming -= link.id
        connects.newLine(link.id)
        voices()?.lineLost(link.id)
        if (link.parting != Parting.NONE) return words(link).let { if (it.size > 1) engine.say(link.id, it.dropLast(1)); it.lastOrNull() }
        val group = joined(link.id) ?: return null
        quiet(group.id)
        if (group.refusedAt != 0L) book.notRefused(group.id)
        return GroupFrames.Hello(group.me?.name ?: return null, group.incognito, hearsLive = true).frame()
    }

    override fun lineDown(link: Contact) {
        told -= link.id
        rooms[link.group]?.let { settle(it, it.queue.gone(link.number, elapsedMs())) }
        if (link.role == Role.CALLER) { voices()?.lineLost(link.id); set(link.id) { Now() } }
    }

    override fun frame(link: Contact, frame: Frame) {
        when (frame.type) {
            FrameType.GROUP_HELLO -> greeted(link, GroupFrames.Hello.of(frame.body) ?: return)
            FrameType.GROUP_IS -> heed(link, GroupFrames.Group.of(frame.body) ?: return)
            FrameType.GROUP_TALKING -> {
                val talking = GroupFrames.Talking.of(frame.body) ?: return
                val group = joined(link.id) ?: return
                quietAt[group.id] = elapsedMs() + TalkQueue.LONGEST_MS
                quietInTime(group.id)
                set(group.id) { it.copy(talking = talking.numbers.distinct().filter { n -> n != group.myNumber && group.person(n) != null }) }
            }
            FrameType.GROUP_OUT -> {
                val out = GroupFrames.Out.of(frame.body) ?: return
                book.out(link.id, ended = out.why == GroupFrames.Why.ENDED)
                close(link.id)
                over(link)
            }
            FrameType.PICTURE_IS -> pictureIs(link, frame)
            FrameType.PICTURE_PART -> {
                val one = coming[link.id] ?: return
                one.more(frame)?.let { if (joined(link.id) != null) engine.pictures.set(link.id, it) }
                if (one.over) coming -= link.id
            }
            // The same again they are not sent before their next line.
            FrameType.PICTURE_WANT -> told[link.id]?.let { told ->
                val mark = Picture.markIn(frame)
                if (mark != told.picture || mark == told.sent) return
                told.wants = mark
                hand(link, told)
            }
            // They know. Unasked, or from a host whose own word is awaited, it means nothing.
            FrameType.BURNED -> if (link.parting != Parting.NONE && (link.role == Role.HOST || link.parting == Parting.WIPED_OR_LEFT)) {
                book.linkGone(link.id)
                if (link.role == Role.HOST) engine.notes.strike(link.group, link.number) else close(link.id)
                wipe()
                engine.drop(link.id)
            }
            FrameType.GROUP_ASK -> connects.heed(link, GroupFrames.Ask.of(frame.body) ?: return)
            else -> Unit
        }
    }

    override fun left(link: Contact) {
        if (link.role == Role.CALLER) {
            // In this order: whatever this phone dies in between, it goes on with that when it starts, or the host says it once more.
            book.wipe(link.id)
            wipe()
            return over(link)
        }
        // They have heard on this very line that it is over, and answer that by themselves.
        if (link.parting != Parting.NONE) return
        hosted(link.group)?.let { group ->
            val room = room(group)
            // All that is here whole, also if they could not be told so.
            settle(room, room.queue.left(link.number, elapsedMs()) + whole(link))
            // They say it again on the next line.
            if (whole(link).isNotEmpty()) throw NotSavedException()
        }
        // Nor may what they burned only be so until this phone is started again.
        if (engine.notes.burned(link.group).any { it.author == link.number && !engine.notes.burnFor(it.id, it.owed) }) throw NotSavedException()
        // Before the link goes: after that nothing would say whose these are.
        engine.forget(link.id)
        book.linkGone(link.id)
        // They may have left without being there, and keep what was burned meanwhile.
        val burns = engine.burns(link.id)
        out(link)
        engine.drop(link.id, burns + Frame(FrameType.BURNED))
        hosted(link.group)?.let(::tell)
        connects.say()
    }

    private fun whole(link: Contact) = engine.notes.notes.value.filter { it.contactId == link.id && it.whole }.map { it.id }

    override fun started(note: Note) {
        val place = place(note) ?: return
        val room = room(place.group)
        room.there[note.id] = numbers(place.group)
        settle(room, room.queue.start(note.id, place.author.number, elapsedMs(), note.video))
    }

    // Whose it is, is not said, and by now it may be gone. There are only ever a few rooms.
    override fun packet(noteId: String) { rooms.values.forEach { settle(it, it.queue.heard(noteId, elapsedMs())) }; engine.pour(noteId) }
    override fun stopped(noteId: String) = rooms.values.forEach { settle(it, it.queue.drop(noteId, elapsedMs())) }

    override fun whole(note: Note) {
        // From the host, with its place.
        if (note.seq != 0L) { postedAt.remove(note.id)?.let { if (note.plays) voice(note, elapsedMs() - it) }; return }
        val place = place(note) ?: return
        val room = room(place.group)
        if (note.id in room.ready) return
        // Only speech waits for its turn, and what was filmed if it had one.
        settle(room, if (note.plays) room.queue.whole(note.id, place.author.number, elapsedMs(), note.video) else listOf(note.id))
    }

    override fun offered(noteId: String, postedAgoMs: Long) { postedAt[noteId] = elapsedMs() - postedAgoMs }

    override fun aheadBegun(note: Note): Boolean {
        val group = records.group(note.contactId)?.takeIf { it.state == GroupRecord.State.IN } ?: return false
        val author = group.person(note.author)?.takeIf { it.state == PersonRecord.State.IN && it.number != group.myNumber } ?: return false
        voices()?.begun(note.copy(from = author.name))
        return true
    }
    override fun ahead(noteId: String, from: Int, pieces: List<ByteArray>) { voices()?.more(noteId, from, pieces) }
    override fun aheadOver(noteId: String, how: House.End) { voices()?.over(noteId, how) }

    override fun burnAsked(note: Note, by: Contact?): Boolean {
        val group = hosted(by?.group ?: note.contactId) ?: return false
        if (note.seq != 0L) return engine.notes.burnFor(note.id, tell = numbers(group) - GroupBook.HOST - (by?.number ?: GroupBook.HOST))
        engine.notes.forget(note.id, note.contactId)
        room(group).let { it.ready -= note.id; it.there -= note.id; settle(it, it.queue.drop(note.id, elapsedMs())) }
        return true
    }

    override fun answered(link: Contact, number: Long) = invites.answered(link.id, number)

    // On the thread of the contacts' engine.
    override fun canGroups(contactId: String, yes: Boolean) = invites.canGroups(contactId, yes)
    override fun frame(contactId: String, frame: Frame) = invites.frame(contactId, frame)

    // ---- the host's phone ----

    /** Where a note that has yet to be posted belongs. */
    private class Place(val group: GroupRecord, val author: PersonRecord)

    /** Null if it is of nobody who may say anything in a group hosted here. */
    private fun place(note: Note): Place? {
        val link = records.link(note.contactId)
        if (link != null && link.parting != Parting.NONE) return null
        val group = hosted(link?.group ?: note.contactId) ?: return null
        return Place(group, group.person(link?.number ?: GroupBook.HOST)?.takeIf { it.state == PersonRecord.State.IN } ?: return null)
    }

    private fun greeted(link: Contact, hello: GroupFrames.Hello) {
        // Once on every line. What they are called stays as it was the first time.
        if (engine.begun(link.id)) return
        // The book tells names apart by their letters only, and these are to look different as well.
        val name = nameAmong(hello.name, hosted(link.group)?.present.orEmpty().map { it.name })
        book.hello(link.id, name, hello.incognito) ?: return
        val group = hosted(link.group) ?: return
        val said = asToldTo(group, link.number)
        // What is offered next may be of somebody who came and went while they were away.
        val gone = engine.notes.owedTo(group.id, link.number).mapTo(HashSet()) { it.author }.filter { n -> group.person(n).let { it?.state == PersonRecord.State.OUT && it.incognito } }
        val frame = said.copy(gone = gone.take(MOST_GONE).toSet()).frame() ?: return log("Group: cannot be said")
        told[link.id] = Told(said)
        engine.begin(link.id, frame, hearsLive = hello.hearsLive)
        // To the others only if this was the first time, for then it is news.
        tell(group)
        connects.say()
    }

    private fun asToldTo(group: GroupRecord, number: Int) = GroupFrames.Group(
        group.name, number, group.present.map { GroupFrames.Person(it.number, it.name, it.incognito, it.host) }, group.mayAsk, group.queue, full,
        group.person(number)?.missed ?: 0,
    )

    /**
     * Whoever was at the other end of [link] is out, and that is written down: nothing waits for them any more, nor anybody for what they
     * had begun. If they keep the messages, only the word that some are burned still does.
     */
    private fun out(link: Contact) {
        told -= link.id
        engine.forget(link.id)
        engine.notes.strike(link.group, link.number, burned = !tells(link))
        rooms[link.group]?.let { settle(it, it.queue.removed(link.number, elapsedMs())) }
    }

    /** Everybody who is there hears what has changed since they were last told. What does not fit onto a line now is said by [tidy]. */
    private fun tell(group: GroupRecord) {
        val talking = rooms[group.id]?.talking.orEmpty()
        set(group.id) { Now(talking - GroupBook.HOST, full) }
        for (link in records.links) if (link.group == group.id && engine.begun(link.id)) {
            val told = told.getOrPut(link.id) { Told() }
            val said = asToldTo(group, link.number)
            if (said != told.group && said.frame()?.let { engine.say(link.id, it) } == true) told.group = said
            val others = talking - link.number
            if (others != told.talking && GroupFrames.Talking(others).frame()?.let { engine.say(link.id, it) } == true) told.talking = others
            val picture = engine.pictures.of(group.id)
            // Not that there is none, before that is known: they would throw away the one they have.
            val known = picture != null || engine.pictures.opened
            if (known && picture?.mark.orEmpty() != told.picture && engine.say(link.id, Picture.said(picture))) { told.picture = picture?.mark.orEmpty(); told.sent = null }
            hand(link, told)
        }
    }

    /** The picture they have asked for, if it is still the group's. */
    private fun hand(link: Contact, told: Told) {
        val wants = told.wants ?: return
        val picture = engine.pictures.of(link.group)?.takeIf { it.mark == wants }
        // Together or not at all: they would wait in vain for the rest of it.
        if (picture != null) {
            val hour = handed.hour(link)
            if (hour.times < MOST_PICTURES) { if (engine.say(link.id, picture.parts())) { told.sent = wants; hour.times++ } else return }
        }
        told.wants = null
    }

    /** After anything has happened in the queue of [room], which wants [ids] posted now. */
    private fun settle(room: Room, ids: List<String>) {
        // First that they have finished, and then what they said: so whoever sees it come knows that it is this they were saying.
        val talking = room.queue.talking
        if (talking != room.talking) { room.talking = talking; hosted(room.id)?.let(::tell) }
        val front = room.queue.front
        if (room.onAir != front) offAir(room, ids)
        if (ids.isNotEmpty()) { room.ready += ids; post(room) }
        // Only now: there may be a minute of it here already, and the last word on the one before it goes first.
        if (front != null && room.onAir == null) air(room, front)
        wake(room)
    }

    /** From here on the others hear it as it comes, if they were there when it was begun and their version can. */
    private fun air(room: Room, id: String) {
        room.onAir = id
        val note = engine.notes.of(id) ?: return
        val author = place(note)?.author?.number ?: return
        engine.air(note, room.id, author, room.there[id].orEmpty() - author)
    }

    /** That is over. [ids] are those that are posted next. */
    private fun offAir(room: Room, ids: List<String> = emptyList()) {
        val id = room.onAir ?: return
        room.onAir = null
        engine.offAir(
            id,
            when {
                id in ids -> House.End.WHOLE
                // Burned, or of somebody who is out, or the group is over.
                engine.notes.of(id)?.takeIf { !it.burned }?.let(::place) == null -> House.End.GONE
                else -> House.End.CUT
            },
        )
    }

    private fun wake(room: Room) {
        val at = room.queue.nextAt ?: return
        // With every word it moves on. Then it rings too early, and is set again.
        if (room.alarm?.isActive == true && room.alarmAt <= at) return
        room.alarm?.cancel()
        room.alarmAt = at
        room.alarm = engine.after(at - elapsedMs()) { room.alarm = null; settle(room, room.queue.tick(elapsedMs())) }
    }

    /**
     * Gives what is ready its place, and offers it to everybody. If one cannot be written down, those after
     * it wait as well, or the order would not be the one in which it was said. [tidy] tries again.
     */
    private fun post(room: Room) {
        if (room.ready.isEmpty()) return
        while (true) {
            val id = room.ready.firstOrNull() ?: break
            val note = engine.notes.of(id)?.takeIf { it.seq == 0L && it.whole && !it.burned }
            val place = note?.let(::place)
            if (place != null && !post(room, note, place)) break
            room.ready -= id
            room.there -= id
            if (place != null && note.plays && !place.author.host) engine.notes.of(id)?.let { voice(it, 0) }
        }
        engine.passOn(room.id)
    }

    private fun post(room: Room, note: Note, place: Place): Boolean {
        val there = room.there[note.id]
        // Its author gets the number only.
        val owed = numbers(place.group).filterTo(HashSet()) { it != GroupBook.HOST && (there == null || it in there || it == place.author.number) }
        return engine.notes.post(note.id, room.id, place.author.number, place.author.name, engine.notes.nextSeq(room.id), owed)
    }

    // ---- everybody else's ----

    /**
     * What the host says of the group is written down each time, together with all other groups. Where more of it comes than anybody needs, only the last
     * is, every few seconds: it is always all there is to say.
     */
    private fun heed(link: Contact, said: GroupFrames.Group) {
        val now = elapsedMs()
        val one = heeded.getOrPut(link.id) { Heeded(now) }
        if (now - one.from >= MINUTE_MS) { one.from = now; one.times = 0 }
        if (one.waiting == null && one.times < MOST_HEEDED) { one.times++; return isNow(link, said) }
        if (one.waiting == null) engine.after(HEED_LATER_MS) { val last = one.waiting; one.waiting = null; if (last != null) isNow(link, last) }
        one.waiting = said
    }

    private fun isNow(link: Contact, said: GroupFrames.Group) {
        val group = joined(link.id) ?: return
        // A phone that did not find itself in there could not say who it is the next time, and one with another number not whose its messages are.
        val me = said.people.firstOrNull { it.number == said.you }
        if (me == null || me.host || group.myNumber != 0 && group.myNumber != said.you) return log("Group: makes no sense")
        book.isNow(group.id, said.name, said.you, said.queue, said.mayAsk, said.people.map { PersonRecord(it.number, it.name, it.incognito, it.host) }, said.missed, said.gone)
        if (!said.full && _now.value[group.id]?.full == true) engine.askAgain(link.id)
        set(group.id) { it.copy(full = said.full) }
        engine.begin(link.id)
        invites.begun(group.id)
        connects.say()
    }

    /** What the group looks like, by its host's word. It is asked for if it is another than the one here. */
    private fun pictureIs(link: Contact, said: Frame) {
        val group = joined(link.id) ?: return
        coming -= link.id
        val here = engine.pictures.of(group.id)
        if (said.body.isEmpty()) { if (here != null) engine.pictures.set(group.id, null); return }
        val mark = Picture.markIn(said) ?: return
        if (here?.mark == mark) return
        val hour = fetched.hour(link)
        // On a later line it is said again.
        if (hour.times >= MOST_PICTURES || !engine.say(link.id, Picture.want(said))) return
        hour.times++
        coming[link.id] = PictureComing(mark)
    }

    /** The host is only told "not now", and nobody else would say why nothing comes. */
    private fun lookForRoom() {
        val none = !engine.notes.hasRoom()
        for (group in records.groups) if (joined(group.id) != null) set(group.id) { it.copy(fullHere = none) }
    }

    private fun quietInTime(groupId: String) {
        val at = quietAt[groupId] ?: return
        if (quieting[groupId]?.isActive == true) return
        // It rings too early if more has been said since, and is set again.
        engine.after(at - elapsedMs()) {
            quieting -= groupId
            if (elapsedMs() >= (quietAt[groupId] ?: return@after)) quiet(groupId) else quietInTime(groupId)
        }?.let { quieting[groupId] = it }
    }

    private fun quiet(groupId: String) { quietAt -= groupId; set(groupId) { it.copy(talking = emptyList()) } }

    // ---- both ----

    private fun set(groupId: String, change: (Now) -> Now) = _now.update { all ->
        val next = change(all[groupId] ?: Now())
        if (next == Now()) all - groupId else all + (groupId to next)
    }

    /**
     * Everything is as the book has it. A new link is called or answered from here on, and one that has gone no longer. One that is
     * over is cut off from what goes on, and at the other end they hear so. What was said in a group that is to go, goes. And
     * whoever is asked in, or was, hears what there is to say about it.
     */
    private fun agree() {
        val links = records.links
        val here = engine.contacts.value.associate { it.contact.id to it.contact }
        (here.keys - links.mapTo(HashSet()) { it.id }).forEach { engine.drop(it) }
        for (link in links) {
            val had = here[link.id]
            // It is written down already, so if that fails now it can be tried again.
            if (had == null) try { engine.adopt(link) } catch (_: NotSavedException) { log("Group: link not taken over") }
            else if (had.parting != link.parting) part(link)
        }
        wipe()
        for ((id, room) in rooms.entries.toList()) if (hosted(id) == null) { room.alarm?.cancel(); offAir(room); rooms -= id; set(id) { Now() }; close(id) }
        records.groups.filter { it.hosting && it.state == GroupRecord.State.IN }.forEach(::tell)
        invites.say()
        connects.say()
    }

    private fun part(link: Contact) {
        engine.part(link, words(link))
        if (link.role == Role.HOST) return out(link)
        close(link.id)
        quietAt -= link.id
        set(link.id) { Now() }
    }

    /** What there is to say on a link that is only there for that, first of all on each line. */
    private fun word(link: Contact): Frame? = when {
        link.role == Role.CALLER -> if (link.parting == Parting.WIPED_OR_LEFT) Frame(FrameType.BURN) else null
        link.parting == Parting.WIPED_OR_LEFT -> Frame(FrameType.BURN)
        else -> GroupFrames.Out(if (link.parting == Parting.ENDED) GroupFrames.Why.ENDED else GroupFrames.Why.REMOVED).frame()
    }

    /** All of it: before the last word comes what is burned and they do not know of, and which answer of theirs comes to nothing, for after it they hear nothing more. */
    private fun words(link: Contact): List<Frame> = (if (tells(link)) engine.burns(link.id) else emptyList()) + connects.last(link) + listOfNotNull(word(link))

    /** On [link], which is only there for its end to be told, they hear as well what is burned. Not where all of it goes. */
    private fun tells(link: Contact) = if (link.role == Role.CALLER) link.parting == Parting.WIPED_OR_LEFT else link.parting == Parting.REMOVED || link.parting == Parting.ENDED

    /** Whether of a group that is over, or no longer written down, somebody has still to hear what is burned. */
    private fun telling(groupId: String) = records.group(groupId)?.state != GroupRecord.State.WIPED && records.links.any { it.group == groupId && tells(it) }
    private fun close(groupId: String) = engine.notes.close(groupId, telling(groupId))

    /** It is known here, and written down, that a joined group is over: now its host may hear so. */
    private fun over(link: Contact) {
        book.linkGone(link.id)
        wipe()
        quietAt -= link.id
        set(link.id) { Now() }
        engine.drop(link.id, listOf(Frame(FrameType.BURNED)))
        invites.say()
        connects.say()
    }

    /** What was said in groups that are to go, and what these looked like. Not before the notes are open, or they could still be there after this phone has forgotten why they should not. */
    private fun wipe() {
        engine.pictures.keepOnly(pictured())
        val ids = records.toWipe
        if (ids.isEmpty() || !engine.notes.opened) return
        // By name as well: one that could not be opened is in no list.
        ids.forEach { engine.forget(it, telling(it)); engine.pictures.set(it, null) }
        try { book.wiped(ids) } catch (_: NotSavedException) { log("Group: to be wiped once more") }
    }

    /**
     * What has waited for too long waits no longer, on every phone. Who goes without something for that is written down before it
     * goes, for they are told. Whoever is waiting to be let in, and has no link any more, asks again: see [GroupInvites].
     */
    private fun clear() = try {
        val settled = settled()
        // It was the host's answer that got lost: they no longer know this link, so there is nobody to tell. A phone that
        // is only in trouble, as it may be just after it was started, turns one away as well, but not for so long. The same
        // for whoever is waiting incognito, whose way in is not given up otherwise, and that is written down: see [GroupRecords.holds].
        val refused = engine.contacts.value.filter { it.status == LinkStatus.REFUSED }.mapTo(HashSet()) { it.contact.id }
        turnedDown.keys.retainAll(refused)
        for (link in records.links) if (link.id in refused && records.holds(link)) { if (book.refused(link.id)) book.linkGone(link.id) }
        else if (link.id in refused && link.role == Role.CALLER && link.parting != Parting.NONE) {
            val since = minOf(turnedDown[link.id] ?: wallMs(), wallMs())
            turnedDown[link.id] = since
            if (wallMs() - since > GroupBook.TURNED_DOWN_MS) book.linkGone(link.id)
        }
        book.clear(settled, lapse = settled || behind() <= graceMs)
        for (link in records.links) if (link.role == Role.CALLER && engine.begun(link.id)) hosts.getOrPut(link.id) { There(graceMs) }.seen(elapsedMs())
        if (settled) {
            book.missed(engine.notes.missing())
            engine.notes.clear(::hostWasHere)
        }
        Unit
    } catch (_: NotSavedException) { log("Group: nothing cleared") }

    /**
     * Whether whoever has not come by for so long had the chance to, and what this phone's clock says can be believed. After it was off, or
     * without a network, for days it is this phone that was away: those who call have [graceMs] to get what waits. And Tor does
     * not work with a clock that is far off, as it can be right after a start.
     */
    private fun settled(): Boolean {
        if (graceMs == 0L) return true
        if (!engine.online) return false
        dateAgain()
        val now = elapsedMs()
        reached.seen(now)
        return reached.since(now, graceMs).also { if (it) startedAt = null }
    }

    private fun dated() { if (startedAt == null) startedAt = wallMs() to elapsedMs() }
    /** By how much this phone's clock was put on since, which [dateAgain] has yet to make good. */
    private fun behind(): Long = startedAt?.let { (wall, elapsed) -> wallMs() - wall - (elapsedMs() - elapsed) } ?: 0

    /**
     * What was dated since this phone was started by a clock that was behind, as after a flat battery, and that has been
     * put right since, is dated as if it had been right all along. It would otherwise be given up as soon as it could be.
     */
    private fun dateAgain() {
        val (wall, elapsed) = startedAt ?: return
        val passed = elapsedMs() - elapsed
        val behind = behind()
        if (behind <= graceMs) return
        // What was dated since the clock is right is later than all of this.
        val then = wall..wall + minOf(passed, behind - 1)
        // The one that can fail goes first, and then all of it is tried again.
        book.redate(then, behind)
        engine.notes.redate(then, behind)
        startedAt = wall + behind to elapsed
    }

    /** Whether the host of a joined group has been there for long enough to offer again whatever this phone has not said that it has. */
    private fun hostWasHere(groupId: String) = graceMs == 0L || joined(groupId) == null || hosts[groupId]?.since(elapsedMs(), graceMs) == true

    private companion object {
        /** More would not fit beside the longest names there can be. */
        const val MOST_GONE = 200
        const val MINUTE_MS = 60_000L
        /** In a minute. A group that comes together, with everybody and all switches, says less. */
        const val MOST_HEEDED = 30
        const val HEED_LATER_MS = 3_000L
        const val HOUR_MS = 60 * MINUTE_MS
        /** Of one group in an hour, to or from one phone. Nobody changes it so often. */
        const val MOST_PICTURES = 20
        const val GRACE_MS = HOUR_MS
    }
}
