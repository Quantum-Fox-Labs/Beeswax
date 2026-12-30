package dev.quantumfox.walkie.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import java.io.IOException

/**
 * Where the screens ask for anything about groups. It opens them, starts and stops their [engine], and has the
 * [hall] do what is wanted. What is asked for is seen through in [scope], also if whoever asked goes away, and is
 * answered with why it was not done, or null.
 *
 * Whatever is wrong with the groups stays here: contacts neither wait for them nor hear of it.
 */
class GroupDesk(
    private val book: GroupBook,
    private val hall: GroupHall,
    private val engine: WalkieEngine,
    private val scope: CoroutineScope,
    /** Waits until there is Tor, and answers false if there is no network. */
    private val network: suspend () -> Boolean,
    private val newBackoff: () -> Backoff = { Backoff() },
    /** How long somebody waits for a group's address. */
    private val addressWithinMs: Long = 4 * 60_000L,
    /** Never given a name, an id, an address or a key. */
    private val log: (String) -> Unit = {},
) {
    /** SHUT: for a good while already, and it is still being tried. LATER: never by this version of the app; the screen says so. */
    enum class Are { OPENING, OPEN, SHUT, LATER }
    private val _are = MutableStateFlow(Are.OPENING)
    val are: StateFlow<Are> = _are.asStateFlow()

    val records: StateFlow<GroupRecords> get() = book.records
    fun group(id: String): GroupRecord? = records.value.group(id)

    // ---- on and off ----

    private val switching = Mutex()
    @Volatile private var wanted = false

    /** To be called once. Goes on until they are open, or can never be. If [start] was called before, the lines begin now. */
    suspend fun open() {
        val backoff = newBackoff()
        var tries = 0
        while (true) {
            try {
                book.load()
                break
            } catch (_: LaterVersionException) {
                log("Groups are of a later version")
                _are.value = Are.LATER
                return
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                log("Groups not opened: ${e.javaClass.simpleName}")
            }
            if (++tries == LONG_WAITED) _are.value = Are.SHUT
            delay(backoff.next().coerceAtMost(MOST_PAUSE_MS))
        }
        engine.load()
        _are.value = Are.OPEN
        settle()
    }

    /** Does not wait for them to open. */
    suspend fun start() { wanted = true; settle() }
    suspend fun stop() { wanted = false; settle() }
    private suspend fun settle() = switching.withLock { if (!wanted) engine.stop() else if (are.value == Are.OPEN) engine.start() }

    // ---- what is asked for ----

    private suspend fun shut() = when (are.first { it != Are.OPENING }) {
        Are.LATER -> GroupProblem.LATER
        Are.SHUT -> GroupProblem.SHUT
        else -> null
    }

    private suspend fun done(what: suspend () -> GroupProblem?): GroupProblem? = shut() ?: scope.async {
        try { what() } catch (_: NotSavedException) { GroupProblem.NOT_SAVED }
    }.await()
    private suspend fun sure(what: suspend () -> Boolean) = done { if (what()) null else GroupProblem.OVER }

    /** What its owner is called in groups. Null until that was asked: once, for contacts never hear it. */
    val myName: String? get() = records.value.me.ifEmpty { null }

    /** For the groups to come: where one is already, nobody changes their name. NO_OWN_NAME, NOT_SAVED. */
    suspend fun callMe(name: String): GroupProblem? = done {
        val clean = cleanName(name)
        if (clean == null) GroupProblem.NO_OWN_NAME else { book.callMe(clean); null }
    }

    /** [groupId] if there is no [problem]. */
    class Answer(val groupId: String?, val problem: GroupProblem?)
    private suspend fun answer(what: suspend () -> Answer): Answer {
        var said: Answer? = null
        val problem = done { what().also { said = it }.problem }
        return Answer(said?.groupId, problem)
    }

    /** A new one, hosted here. Works without a network, and turned off as well. NO_NAME, NO_OWN_NAME, TOO_MANY, NOT_SAVED. */
    suspend fun make(name: String, myName: String): Answer = answer {
        when {
            cleanName(name) == null -> Answer(null, GroupProblem.NO_NAME)
            cleanName(myName) == null -> Answer(null, GroupProblem.NO_OWN_NAME)
            else -> hall.start(name, myName)?.let { Answer(it.id, null) } ?: Answer(null, GroupProblem.TOO_MANY)
        }
    }

    /**
     * With a one-time link, from [Invite.any]: as oneself, or [incognito], and then the name is for this group alone and [GroupDesk.myName] stays as it is. The group is there at once, without its name, and [Standing.WAITING] until the
     * host is reached. NO_OWN_NAME, OF_CONTACT, OWN, ALREADY_IN, ALREADY_USED, EXPIRED, TOO_MANY, NOT_SAVED.
     */
    suspend fun join(way: Invite, myName: String, incognito: Boolean = false): Answer = answer {
        if (!way.forGroup) Answer(null, GroupProblem.OF_CONTACT)
        else hall.join(way, myName, incognito).let { Answer(it.groupId, it.problem) }
    }

    /** Why [way] cannot be used here, known before anything is asked: as [join] would answer. Null if it can. */
    fun refuses(way: Invite): GroupProblem? = book.refuses(way)

    /** Somebody who holds [way] may be in that group already, by another link: see [GroupRecords.inBy]. To be asked about before [join]. */
    fun inBy(way: Invite): GroupRecord? = records.value.inBy(way)

    class Door(val way: GroupPart.WayIn?, val problem: GroupProblem?)

    /**
     * A new link for somebody, good once and for a day. The first of a group waits for Tor, for some minutes at most; whoever asks turns the app on before.
     * It is in [GroupPart.waysIn] from then on. Asked again while one is being made, it is that one. FULL, OVER, NO_NETWORK, NOT_SAVED.
     */
    suspend fun oneTime(groupId: String): Door = synchronized(doors) {
        doors.getOrPut(groupId) {
            _making.update { it + groupId }
            // Begun only once it is in there, or it might be over before that.
            scope.async(start = CoroutineStart.LAZY) {
                try {
                    withTimeoutOrNull(addressWithinMs) { door(groupId) } ?: Door(null, GroupProblem.NO_NETWORK)
                } finally {
                    synchronized(doors) { doors.remove(groupId); _making.update { it - groupId } }
                }
            }
        }.also { it.start() }
    }.await()
    private val doors = HashMap<String, Deferred<Door>>()
    private val _making = MutableStateFlow(emptySet<String>())
    /** The groups [oneTime] is making a link for. */
    val making: StateFlow<Set<String>> = _making.asStateFlow()

    private suspend fun door(groupId: String): Door {
        while (true) {
            var way: GroupPart.WayIn? = null
            var offline = false
            val problem = done {
                try {
                    when (val door = hall.oneTime(groupId)) {
                        is GroupBook.Door.Way -> { way = GroupPart.WayIn(door.link); null }
                        GroupBook.Door.Full -> GroupProblem.FULL
                        else -> GroupProblem.OVER
                    }
                } catch (e: NotSavedException) {
                    throw e
                } catch (_: IOException) {
                    offline = true
                    GroupProblem.NO_NETWORK
                }
            }
            if (!offline || !network()) return Door(way, problem)
            delay(AGAIN_MS)
        }
    }

    /** One of [GroupPart.waysIn]. OVER: it is gone, or somebody has just come in by it, and stays. NOT_SAVED. */
    suspend fun takeBack(groupId: String, number: Int) = sure { hall.takeBack(groupId, number) }

    // Invites, from contact to contact. What there is of them is in [askedInto], [askable] and [invitesHere].

    /**
     * The host's: asks all of [contactIds] in, or none of them. It works without a network, and they hear of it when both phones are next there. Whoever is
     * in, or has been asked and has not said no, is passed over. Nobody gets a place by being asked, so it may be more than there are places. OVER, NOT_SAVED.
     */
    suspend fun invite(groupId: String, contactIds: Collection<String>) = sure { hall.invite(groupId, contactIds) }

    /** The host's: one of [askedInto]. It goes from here at once, and from their phone when it is next there. One that was declined is put away. OVER: they are in by now, or it is gone. NOT_SAVED. */
    suspend fun takeBack(token: String) = sure { hall.takeBack(token) }

    /**
     * Join, on one of [invitesHere]: as oneself, or [incognito], as with a link. From then on it is [InviteHere.How.JOINING], and once the host's phone has answered the group is
     * there in its place, [Standing.WAITING] at first. NO_OWN_NAME, TOO_MANY, OVER: it was taken back just now, NOT_SAVED.
     */
    suspend fun join(token: String, myName: String, incognito: Boolean = false): GroupProblem? = done {
        when {
            cleanName(myName) == null -> GroupProblem.NO_OWN_NAME
            hall.accept(token, myName, incognito) -> null
            else -> when (records.value.invitesIn.firstOrNull { it.token == token }?.state) {
                InviteIn.State.JOINING -> null
                InviteIn.State.HERE -> GroupProblem.TOO_MANY
                else -> GroupProblem.OVER
            }
        }
    }

    /** Decline, on one of [invitesHere], also while it is JOINING, or put away one of which nothing comes any more. It is gone at once, and the host hears of it. OVER: there is a group by now, to [leave], or it is gone. NOT_SAVED. */
    suspend fun decline(token: String) = sure { hall.decline(token) }

    /** The rows of these [invitesHere] are before somebody's eyes, so the red number does not count them any more. NOT_SAVED. */
    suspend fun invitesSeen(tokens: Collection<String>) = done { hall.invitesSeen(tokens); null }

    // Asking to connect. How it stands with each person is in [GroupPart.connects], and who asks this phone's owner in [asksHere].

    /**
     * Asks [number] to become a contact. It works without a network. If they have asked already, that is allowed, for both want it. Nobody hears of it if they decline.
     * OVER: it cannot be at this moment, see [connecting]. NOT_SAVED.
     */
    suspend fun ask(groupId: String, number: Int) = sure { hall.ask(groupId, number) }

    /**
     * Allow, on one of [asksHere]. It is gone from there at once, and as soon as there is a network a contact is there that waits for them, see [Contact.waitsFor]. That goes again by itself if
     * they can never come. OVER: it is not open any more. NOT_SAVED.
     */
    suspend fun allow(askId: String) = sure { hall.allow(askId) }

    /** Decline, also after [allow] as long as nothing has been sent. They are not told. OVER, NOT_SAVED. */
    suspend fun refuse(askId: String) = sure { hall.refuse(askId) }

    /** The rows of these [asksHere] are before somebody's eyes, as with [invitesSeen]. NOT_SAVED. */
    suspend fun asksSeen(askIds: Collection<String>) = done { hall.asksSeen(askIds); null }

    /** The host's switch: whether people can ask to connect. Off, what nobody has answered goes on every phone, and what was allowed still arrives. It is [GroupRecord.mayAsk]. OVER, NOT_SAVED. */
    suspend fun mayAsk(groupId: String, on: Boolean) = sure { hall.mayAsk(groupId, on) }

    /** Rings when a contact has asked this phone's owner in, or somebody of a group to connect. For one listener, who misses none. */
    val invited: Flow<Unit> get() = hall.invited

    /** To be called once, when [contacts] are open, and does not end: what is open with somebody who is removed goes, and what was open until they had met is over. */
    suspend fun follow(contacts: StateFlow<List<ContactState>>) {
        if (are.first { it == Are.OPEN || it == Are.LATER } == Are.LATER) return
        contacts.map { all -> all.mapTo(HashSet()) { it.contact.id to (it.contact.throughGroup && it.contact.met) } }.distinctUntilChanged().collect { hall.contactsAre() }
    }

    /** The host's; with [wipe] their messages go too. They are in [GroupPart.unanswered] until they have answered. OVER: they are not in it any more. NOT_SAVED. */
    suspend fun remove(groupId: String, number: Int, wipe: Boolean) = sure { hall.remove(groupId, number, wipe) }

    /** Anybody else's. With [delete] the group is gone at once, and otherwise [Standing.OUT]. OVER, NOT_SAVED. */
    suspend fun leave(groupId: String, delete: Boolean) = sure { hall.leave(groupId, delete) }

    /** The host's: [Standing.ENDED] for everybody. OVER, NOT_SAVED. */
    suspend fun end(groupId: String) = sure { hall.end(groupId) }

    /** One that is over goes from this phone, with its messages, or with the line that is left of it. GOES_ON, NOT_SAVED. */
    suspend fun forget(groupId: String) = done { if (hall.forget(groupId)) null else GroupProblem.GOES_ON }

    /** The host's switch: whether those who speak at once are lined up, first come first played. Off, whoever finishes first goes first. It is [GroupRecord.queue]. OVER: not one's own, or it has ended. NOT_SAVED. */
    suspend fun queue(groupId: String, on: Boolean) = sure { hall.queue(groupId, on) }

    /** The host's: the picture everybody in the group sees, or null to take it away. OVER: not one's own, or it has ended. NOT_SAVED. */
    suspend fun picture(groupId: String, picture: Picture?) = sure { hall.picture(groupId, picture) }

    /** NOT_SAVED. */
    suspend fun mute(groupId: String, yes: Boolean) = done { book.mute(groupId, yes); null }

    /** NOT_SAVED. */
    suspend fun quality(groupId: String, quality: Quality) = done { book.quality(groupId, quality); null }

    /** Something typed, a photo, a video or a file. It waits here for the host as long as it takes. Whoever is incognito there does not say when a video was made; a file goes as it is. */
    suspend fun send(groupId: String, kind: Kind, file: ByteArray, lengthMs: Long, at: Long, name: String = ""): SendProblem? = scope.async {
        when {
            !engine.connected(groupId) -> SendProblem.OVER
            kind == Kind.FILE && file.size > GROUP_FILE_MOST -> SendProblem.TOO_LARGE
            engine.sendFile(groupId, kind, if (kind == Kind.VIDEO && group(groupId)?.incognito == true) withoutDates(file) else file, lengthMs, at, name) -> null
            else -> SendProblem.NOT_SAVED
        }
    }.await()

    private companion object {
        /** So many tries come to about half a minute. */
        const val LONG_WAITED = 6
        const val MOST_PAUSE_MS = 8_000L
        const val AGAIN_MS = 1_000L
    }
}

/** Why something was not sent. It is lost then, unless whoever wrote it still has it. */
enum class SendProblem {
    /** This phone is full. */
    NOT_SAVED,
    /** More than [GROUP_FILE_MOST] into a group, or [NoteBook.FILE_MOST] to a contact. */
    TOO_LARGE,
    /** The group is over, or this phone's owner is out of it. */
    OVER,
}
