package dev.quantumfox.walkie.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.receiveAsFlow

/**
 * What is said about groups between contacts, on both phones: who is asked into which, what they answer, and the way in for whoever
 * has pressed Join. Nobody gets an address before that, nor holds a place, so an invite can wait for as long as they like.
 *
 * What there is to say follows from what [GroupBook] has written down, and nothing is answered before it is. It is said on every new line of that
 * contact's, and again now and then on one that stays, until the next step has come. So whatever gets lost, and whichever of the
 * two phones is off or dies in the middle of it, it goes on from there.
 *
 * A contact can have an app of their own making. A token counts only from the contact it was made for or came from, a way in only if somebody
 * here has pressed Join and it was asked for, and once for each asking. The rest is passed over.
 *
 * Whoever is in a group incognito, and is asked into that group as a contact, says what somebody new would say, and when they would: nobody is told that
 * they are in, neither the host nor another of the group, who knows its address and could ask to find out. See [Knock]. All that is left to see is that nobody
 * new is in there afterwards, as with somebody whose phone went off just then.
 *
 * What contacts say only gets in line here, on their engine's thread. All else happens on that of the groups' [engine].
 */
internal class GroupInvites(
    private val book: GroupBook,
    private val wallMs: () -> Long,
    /** Never goes back. */
    private val elapsedMs: () -> Long,
    /** Never given a name, an id, an address, a key, or how many there are. */
    private val log: (String) -> Unit,
    private val engine: () -> WalkieEngine,
    /** Has the engine keep the links that the book has. */
    private val agree: () -> Unit,
    /** Whoever was at the other end of this link is out of a group hosted here, and the book has it so already: nothing waits for them any more. */
    private val out: (Contact) -> Unit,
    /** Contacts that something else rests on; see [GroupConnects.contacts]. */
    private val others: () -> List<String>,
) : Aside {
    /** The engine that keeps the contacts. Without one nobody is told anything. */
    @Volatile var pairs: WalkieEngine? = null
    /** It has opened them. Before that nobody being there means nothing. */
    @Volatile var pairsOpen = false

    private val _invited = Channel<Unit>(Channel.CONFLATED)
    /** Rings when somebody has asked this phone's owner in, once it is written down. For one listener, who misses none. */
    val invited: Flow<Unit> = _invited.receiveAsFlow()
    fun ring() { _invited.trySend(Unit) }

    private val records get() = book.records.value

    // ---- from the contacts' engine ----

    /** [frame] is null for a new line, on which they have said that they know of groups. */
    private class Word(val contactId: String, val frame: Frame?)
    private val words = ArrayDeque<Word>()

    override fun canGroups(contactId: String, yes: Boolean) { if (yes) heard(Word(contactId, null)) }
    override fun frame(contactId: String, frame: Frame) = heard(Word(contactId, frame))

    private fun heard(word: Word) {
        synchronized(words) {
            // Whoever says so much at once has the rest of it passed over. An honest phone says it again.
            if (words.count { it.contactId == word.contactId } >= MOST_IN_LINE) return
            words += word
        }
        // While groups are not running it waits for [opened].
        engine().after(0, ::work)
    }

    /** All that is in line. */
    fun work() {
        while (true) {
            val word = synchronized(words) { words.removeFirstOrNull() } ?: return
            try {
                if (word.frame == null) { said -= word.contactId; lineAt[word.contactId] = elapsedMs(); sayTo(word.contactId, newLine = true) } else heed(word.contactId, word.frame)
            } catch (_: NotSavedException) {
                // Nothing was answered, so it is said again.
                log("Invite: not saved")
            }
        }
    }

    // ---- what there is to say ----

    /** To each contact on the line they are on: by token, what they were told and when. */
    private val said = HashMap<String, HashMap<String, Pair<Any, Long>>>()
    /** Join was pressed, and the host has been asked for the way in and has not given it. */
    private val asking = HashSet<String>()

    /** By token: what it is, to know it from another about the same invite, and the frame. On a [newLine] also whether the way in still holds. */
    private fun due(contactId: String, newLine: Boolean): Map<String, Pair<Any, Frame?>> {
        val r = records
        val due = LinkedHashMap<String, Pair<Any, Frame?>>()
        for (it in r.invitesOut) if (it.contactId == contactId) when (it.state) {
            InviteOut.State.UNSENT -> due[it.token] = it.state to GroupFrames.Invited(it.token, true, r.group(it.group)?.name.orEmpty()).frame()
            InviteOut.State.TAKEN_BACK -> due[it.token] = it.state to GroupFrames.Invited(it.token, false, r.group(it.group)?.name.orEmpty()).frame()
            // They have it, and the next step is theirs.
            InviteOut.State.WAITING, InviteOut.State.LETTING_IN, InviteOut.State.DECLINED, InviteOut.State.DONE -> Unit
        }
        for (it in r.invitesIn) if (it.contactId == contactId) {
            val step = when {
                it.news == InviteIn.News.ALREADY_IN -> GroupFrames.Step.ALREADY
                it.state == InviteIn.State.DECLINED -> GroupFrames.Step.NO
                (it.state == InviteIn.State.JOINING || it.hidden) && wantsWay(it, newLine) -> GroupFrames.Step.LET_ME_IN
                else -> continue
            }
            // Once Join was pressed it is the same thing that is said, whatever this phone has found out meanwhile.
            due[it.token] = ((if (it.hidden) InviteIn.State.JOINING else it.state) to step) to GroupFrames.Reply(it.token, step).frame()
        }
        return due
    }

    /** Also if there is one that has not been used: the host may have given it up before this phone did. And if one is [GroupBook.overdue], again and again. */
    private fun wantsWay(it: InviteIn, newLine: Boolean) = when {
        it.good -> false
        it.way.isNotEmpty() -> newLine || knocks[it.token]?.turnedDown == true
        else -> it.linkId.isEmpty() || newLine && records.link(it.linkId)?.met == false || records.group(it.linkId)?.waiting == true && refused(it.linkId) ||
            records.link(it.linkId)?.let(book::overdue) == true
    }

    private fun refused(linkId: String) = engine().contacts.value.firstOrNull { it.contact.id == linkId }?.status == LinkStatus.REFUSED

    private fun sayTo(contactId: String, newLine: Boolean = false) {
        val pairs = pairs ?: return
        val due = due(contactId, newLine)
        val told = said.getOrPut(contactId) { HashMap() }
        told.keys.retainAll(due.keys)
        for ((token, what) in due) {
            val (step, frame) = what
            val before = told[token]
            if (frame == null || before != null && before.first == step && elapsedMs() - before.second < AGAIN_MS) continue
            // Not there, or too far behind.
            if (!pairs.tellPair(contactId, frame)) break
            told[token] = step to elapsedMs()
            if (records.invitesIn.any { it.token == token && (it.state == InviteIn.State.JOINING || it.hidden) }) asking += token
        }
        if (told.isEmpty()) said -= contactId
    }

    /** After any change, and every half minute. */
    fun say() {
        look()
        (records.invitesOut.map { it.contactId } + records.invitesIn.map { it.contactId } + said.keys).distinct().forEach(::sayTo)
    }

    private fun answer(contactId: String, token: String, step: GroupFrames.Step, wayIn: Invite? = null) {
        GroupFrames.Reply(token, step, wayIn).frame()?.let { pairs?.tellPair(contactId, it) }
    }

    // ---- what they say ----

    private fun heed(contactId: String, frame: Frame) {
        if (frame.type == FrameType.GROUP_INVITE) {
            val invite = GroupFrames.Invited.of(frame.body) ?: return
            if (invite.open) {
                val new = records.invitesIn.none { it.token == invite.token }
                // As long as they may have no more here, or if it is somebody else's, they get no answer.
                if (new && !asks.more(contactId) || !book.invited(invite.token, contactId, invite.name)) return
                if (new) { asks.count(contactId); ring() }
            } else over(contactId, invite.token, InviteIn.News.TAKEN_BACK)
            return answer(contactId, invite.token, GroupFrames.Step.HERE)
        }
        val reply = GroupFrames.Reply.of(frame.body) ?: return
        val token = reply.token
        when (reply.step) {
            GroupFrames.Step.HERE -> book.inviteThere(token, contactId)
            GroupFrames.Step.NO, GroupFrames.Step.ALREADY -> {
                if (reply.step == GroupFrames.Step.NO) inAfterAll(token, contactId)
                if (reply.step == GroupFrames.Step.NO) book.inviteDeclined(token, contactId) else book.inviteNotNeeded(token, contactId)
                door -= token
                agree()
                // Also if this phone knows nothing of it, or they would say it for ever.
                answer(contactId, token, GroupFrames.Step.NOTED)
            }
            GroupFrames.Step.LET_ME_IN -> letIn(token, contactId)
            GroupFrames.Step.WAY_IN -> wayIn(token, contactId, reply.wayIn ?: return)
            GroupFrames.Step.CLOSED -> if (!onTheWayIn(token) || lost(token, contactId)) over(contactId, token, InviteIn.News.CLOSED)
            GroupFrames.Step.FULL -> if (asking.remove(token)) {
                said[contactId]?.remove(token)
                // They have dropped the way in there was, or they would not look for a place.
                heldBy(token, contactId)?.let { book.linkGone(it.id); agree() }
                book.inviteFull(token, contactId)
            }
            GroupFrames.Step.NOTED -> if (records.invitesIn.any { it.token == token && it.state == InviteIn.State.DECLINED }) book.inviteOver(token, contactId)
        }
    }

    /**
     * Incognito, through the door, and not turned away. The host's phone answers in this way to what this one said before it was let in, for there it is
     * not known any more who came by which invite. It is the line of the group that says how it stands.
     */
    private fun onTheWayIn(token: String): Boolean {
        val invite = records.invitesIn.firstOrNull { it.token == token && it.incognito } ?: return false
        return records.link(invite.linkId)?.met == true && !refused(invite.linkId)
    }

    /** The way in for that invite, if it is one that is [GroupBook.overdue]. */
    private fun heldBy(token: String, contactId: String): Contact? =
        records.invitesIn.firstOrNull { it.token == token && it.contactId == contactId }?.let { records.link(it.linkId) }?.takeIf(book::overdue)

    /**
     * On the way in, but the line of the group has never come up again, and for more than a day they have said that it is closed. Then that is so.
     * But only once their phone has been there for a good while at a stretch: it could be back for a moment, and the line of the group is often the later one.
     */
    private fun lost(token: String, contactId: String): Boolean {
        val link = heldBy(token, contactId) ?: return false
        // Either phone may have been off all the time since they said so first.
        if (!book.refused(link.id) || elapsedMs() - maxOf(openedAt, lineAt[contactId] ?: return false) < TRIED_FOR_MS) return false
        book.linkGone(link.id)
        return true
    }

    private fun over(contactId: String, token: String, why: InviteIn.News) {
        book.inviteClosed(token, contactId, why)
        if (records.invitesIn.any { it.token == token && it.contactId != contactId }) return
        asking -= token
        agree()
    }

    // ---- the host's phone: letting them in ----

    /** Those who have asked and have no answer yet, as the group's address is still being made. By token, their contact. */
    private val door = LinkedHashMap<String, String>()
    /** The groups whose address is being made. */
    private val housing = HashSet<String>()

    private fun letIn(token: String, contactId: String) {
        val new = book.needsWay(token, contactId)
        if (new && !given.more(contactId)) return
        // Closed it is not, and there is nothing else to say.
        if (inAfterAll(token, contactId)) return
        val answer = book.letIn(token, contactId)
        if (answer === GroupBook.Door.NoAddress) {
            door[token] = contactId
            records.invitesOut.firstOrNull { it.token == token }?.let { address(it.group) }
            return
        }
        door -= token
        when (answer) {
            is GroupBook.Door.Way -> {
                if (new) given.count(contactId)
                agree()
                answer(contactId, token, GroupFrames.Step.WAY_IN, answer.link.invite)
            }
            GroupBook.Door.Full -> answer(contactId, token, GroupFrames.Step.FULL)
            else -> answer(contactId, token, GroupFrames.Step.CLOSED)
        }
    }

    /**
     * Whether they are in by this invite, and only said this before they knew. Otherwise, if they came in by it, they have never heard so: the line
     * went just then, and since then their phone has given up the way in. Then they are out again, or they would be shown here for ever,
     * and it goes on as if they had not been in.
     */
    private fun inAfterAll(token: String, contactId: String): Boolean {
        val link = book.cameBy(token, contactId) ?: return false
        val since = records.group(link.group)?.person(link.number)?.since ?: 0
        // Nothing is on its way for as long as that.
        if (wallMs() - since in 0 until AGAIN_MS || engine().contacts.value.any { it.contact.id == link.id && it.status == LinkStatus.CONNECTED }) return true
        book.neverHeard(token, contactId)
        out(link)
        agree()
        return false
    }

    /** The first who is let in makes the group reachable. */
    private fun address(groupId: String) {
        if (!housing.add(groupId)) return
        val making = engine().meanwhile {
            try {
                engine().newAddress().let { book.housed(groupId, it.address, it.key) }
                housing -= groupId
                atTheDoor()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Also if it could not be saved. [tidy] tries again.
                log("Invite: no address, ${e.javaClass.simpleName}")
            } finally {
                housing -= groupId
            }
        }
        if (making == null) housing -= groupId
    }

    private fun atTheDoor() = door.entries.toList().forEach { (token, contactId) -> letIn(token, contactId) }

    // ---- the phone of whoever is asked ----

    private fun wayIn(token: String, contactId: String, way: Invite) {
        val invite = records.invitesIn.firstOrNull { it.token == token && it.contactId == contactId && (it.state == InviteIn.State.JOINING || it.hidden) } ?: return
        if (!asking.remove(token)) return
        // By this phone's clock. It would be given up at once.
        if (way.expiresAtMs < wallMs()) return book.inviteLapsed(token, contactId)
        // Whoever is in there as themselves as well says so, as they would if that were all.
        val there = records.allBy(way).filter { it.id != invite.linkId && !refused(it.id) }.minByOrNull { it.incognito }
        // Also if it was used here before, incognito, by a link that came from somewhere else: that it is worth nothing any more is not known here before it is tried.
        if (invite.hidden || there?.incognito == true || there == null && records.usedIncognito(way, invite.linkId)) { book.inviteTried(token, contactId, way); return say() }
        if (there != null) return doubt(there.id, token)
        if (book.wayIn(token, contactId, way) != null) return agree()
        // It was given for one that was turned down, and has come to nothing before.
        if (invite.linkId.isNotEmpty()) return
        if (book.refuses(way) == GroupProblem.TOO_MANY) { said[contactId]?.remove(token); book.inviteFull(token, contactId, InviteIn.News.TOO_MANY) }
        // It leads into this phone's own group, or was used here before.
        else over(contactId, token, InviteIn.News.CLOSED)
    }

    /**
     * This phone is in the very group it would now come into, by [number]'s link, as after a one-time link or by the invite of a second
     * contact who is the same person. Or it was removed from there, and has not heard so. Only the host can tell.
     */
    private class Doubt(val number: Long) { val tokens = HashSet<String>() }
    private val doubts = HashMap<String, Doubt>()
    private var asked = 0L

    private fun doubt(groupId: String, token: String) {
        doubts[groupId] = Doubt(++asked).also { it.tokens += token; it.tokens += doubts[groupId]?.tokens.orEmpty() }
        // If there is no line just now, [begun] asks.
        engine().ask(groupId, asked)
    }

    /** The host of [groupId] has greeted this phone. */
    fun begun(groupId: String) {
        doubts[groupId]?.let { engine().ask(groupId, it.number) }
        knock()
    }

    /** And here is the answer. Had this phone been removed, that would have come first. */
    fun answered(groupId: String, number: Long) {
        val doubt = doubts[groupId]?.takeIf { it.number == number } ?: return
        doubt.tokens.forEach { book.inviteNeedless(it, groupId, incognito = records.group(groupId)?.incognito != false) }
        doubts -= groupId
        say()
    }

    /**
     * The same where this phone is in there incognito. To ask the host would tell them, at that very moment, whose contact this is. And to say nothing
     * more to whoever asked in would tell them as well, if they are only one of the group and what they gave is no way in: somebody new is turned down
     * with it, and says so. So it is tried, as somebody new would, and what comes of that is all that is said. A good one is used up by that: a link that
     * still works would tell whoever gave it that nobody needed it.
     */
    private class Knock(val way: String) {
        var job: Job? = null
        /** Whether the host has been reached since the way in came. Then this phone would have heard by now that it was put out. */
        var reached = false
        var turnedDown = false
    }
    private val knocks = HashMap<String, Knock>()

    /** Sees to it that each is tried that has to be, and that its owner is told once it is sure that they are in there. */
    private fun knock() = try {
        for (it in records.invitesIn) if (it.way.isNotEmpty()) {
            val way = Invite.parseForGroup(it.way) ?: continue
            val there = records.allBy(way).firstOrNull { g -> !refused(g.id) }
            if (there == null && !it.hidden && !records.usedIncognito(way, it.linkId)) {
                book.inviteUntried(it.token)
                said.values.forEach { told -> told -= it.token }
                continue
            }
            if (!it.good && knocks[it.token]?.way != it.way) {
                knocks.remove(it.token)?.job?.cancel()
                knocks[it.token] = Knock(it.way).also { mine -> mine.job = engine().knock(way, { book.inviteGood(it.token, it.way) }) { taken -> tried(it.token, mine, taken) } }
            }
            if (it.state == InviteIn.State.JOINING && there != null && (it.good || knocks[it.token]?.reached == true) && engine().begun(there.id)) book.inviteNeedless(it.token, there.id, incognito = true)
        }
        // Not one that is a good one, or it could be broken off before that is said.
        knocks.entries.removeAll { (token, one) -> records.invitesIn.none { it.token == token && it.way == one.way }.also { if (it) one.job?.cancel() } }
        Unit
    } catch (_: NotSavedException) { log("Invite: not saved") }

    private fun tried(token: String, one: Knock, taken: Boolean?) {
        if (knocks[token] !== one) return
        if (taken != null) one.reached = true
        one.turnedDown = taken == false
        // It was a good one, and only the end of that call got lost.
        if (one.turnedDown && records.invitesIn.any { it.token == token && it.good }) one.job?.cancel()
        knock()
    }

    /** Whether any of the [doubts] is over because this phone turns out not to be in there any more. Then the way in is asked for once more. */
    private fun look() {
        for ((id, doubt) in doubts.entries.toList()) {
            if (records.group(id)?.state == GroupRecord.State.IN && records.link(id)?.parting == Parting.NONE && !refused(id)) continue
            doubts -= id
            said.values.forEach { it.keys -= doubt.tokens }
        }
        knock()
    }

    // ---- both ----

    /** How many ways in each contact was given today, where one is all that anybody needs, and how often they have asked in. */
    private val given = PerDay(MOST_WAYS, elapsedMs)
    private val asks = PerDay(MOST_ASKS, elapsedMs)

    private var openedAt = 0L
    /** Since when each contact has been on the line they are on. */
    private val lineAt = HashMap<String, Long>()

    /** The groups' engine has started. What was said before on a line that is still there may never have arrived. */
    fun opened() {
        openedAt = elapsedMs()
        said.clear(); asking.clear(); door.clear(); housing.clear(); doubts.clear(); knocks.clear()
        // Not from in here: then links could not be called yet.
        engine().after(0) { work(); say() }
    }

    fun tidy() {
        gone()
        try { atTheDoor() } catch (_: NotSavedException) { log("Invite: not saved") }
        work()
        say()
    }

    /** What was open with contacts who have been removed since goes. If it cannot be written down, [tidy] tries again. */
    fun gone() {
        val here = pairs?.takeIf { pairsOpen }?.contacts?.value?.mapTo(HashSet()) { it.contact.id } ?: return
        val gone = (records.invitesOut.map { it.contactId } + records.invitesIn.map { it.contactId } + others()).toSet() - here - ""
        if (gone.isEmpty()) return
        try { gone.forEach(book::contactGone) } catch (_: NotSavedException) { return log("Invite: not saved") }
        said -= gone
        lineAt -= gone
        door.values.removeAll(gone)
        agree()
    }

    private companion object {
        /** On a line that stays there for days: a phone may have been full, and has not answered. */
        const val AGAIN_MS = 5 * 60_000L
        /** Of what one contact says, waiting to be heeded. More than all invites they can have here, each said once. */
        const val MOST_IN_LINE = 64
        const val MOST_WAYS = 20
        const val MOST_ASKS = 60
        /** Far longer than the groups' engine ever waits before it calls again. */
        const val TRIED_FOR_MS = 60 * 60_000L
    }
}

/** For something of which there may be [most] from each in a day. A new day begins for all at once, and when this phone is started. */
internal class PerDay(private val most: Int, private val elapsedMs: () -> Long) {
    private val so = HashMap<String, Int>()
    private var dayAt: Long? = null

    /** Whether there may be one more from [who]. */
    fun more(who: String): Boolean {
        val now = elapsedMs()
        if (dayAt.let { it == null || now - it >= DAY_MS }) { dayAt = now; so.clear() }
        return (so[who] ?: 0) < most
    }
    fun count(who: String) { so[who] = (so[who] ?: 0) + 1 }

    private companion object { const val DAY_MS = 24 * 60 * 60_000L }
}
