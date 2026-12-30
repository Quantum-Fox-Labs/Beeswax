package dev.quantumfox.walkie.core

import kotlinx.coroutines.CancellationException
import java.io.IOException
import java.security.SecureRandom

/**
 * Asking to connect: one of a group asks another to become contacts, and the host's phone passes it on. On all three phones, of which the host's
 * can be one of the two; then the half of it that would go to itself goes nowhere.
 *
 * As with [GroupInvites] what there is to say follows from what [GroupBook] has written down, and nothing is answered before it is. It is said on every new
 * line, and again now and then on one that stays, until the other phone has said that it has it. A version that knows nothing of this
 * says nothing, and then it lapses.
 *
 * Whoever allows it makes an ordinary invite, sealed for the one who asked: see [Handover]. The contact made for it is written down first, marked with
 * the question it is for, then the sealed answer, and only then is anything sent. At the other end the contact comes first as well, with the same mark, then that
 * the question is over, and then the answer. So whichever phone dies wherever, the mark says how far it had come. A contact with a mark that has not met, and
 * for which nothing is written down any more, is one that nobody will ever call, and goes.
 *
 * What a question is called is chosen by another phone, so it counts only together with the group it came from: the same said in another group is another
 * question, and is answered as by somebody who has never heard of it.
 *
 * That somebody has declined goes as far as the host's phone. There it stays an open question for as long as one that nobody answers.
 *
 * All of it happens on the thread of the groups' [engine]; what has to wait for the contacts' engine does so beside it, and looks again afterwards.
 */
internal class GroupConnects(
    private val book: GroupBook,
    private val wallMs: () -> Long,
    /** Never goes back. */
    private val elapsedMs: () -> Long,
    /** Never given a name, an id, an address, a key, or how many there are. */
    private val log: (String) -> Unit,
    private val engine: () -> WalkieEngine,
    /** The engine that keeps the contacts, or null as long as it has not opened them. */
    private val pairs: () -> WalkieEngine?,
    /** Somebody has asked this phone's owner. */
    private val ring: () -> Unit,
    /** Whether a question here can be told to be too old; see [GroupBook.clear]. */
    private val lapse: () -> Boolean = { true },
) {
    private val random = SecureRandom()
    private val records get() = book.records.value

    // ---- its owner ----

    /** False if it cannot be. If they have asked already, both want it, and that one is allowed. */
    fun ask(groupId: String, number: Int): Boolean {
        val group = records.group(groupId) ?: return false
        val stands = records.connecting(group, number) ?: return false
        if (stands.how == Connecting.How.ASKS_YOU) return allow(stands.ask)
        if (stands.how != Connecting.How.CAN) return false
        val keys = Handover.newKeys()
        val id = ByteArray(Handover.ID).also(random::nextBytes).joinToString("") { "%02x".format(it) }
        return book.ask(AskRecord(id, groupId, group.myNumber, number, privateKeys = keys.stored(), publicKeys = keys.public), lapse())
    }

    /** Holds from here on. The contact is there as soon as there is a network. */
    fun allow(id: String): Boolean = toMe(id) != null && book.askAllowing(id)

    /** Also after [allow], as long as nothing has been sent. */
    fun refuse(id: String): Boolean = toMe(id)?.state.let { it == AskRecord.State.ASKED || it == AskRecord.State.ALLOWING } && book.askRefused(id, byOwner = true)

    private fun toMe(id: String) = book.askOf(id)?.takeIf { it.to == records.group(it.group)?.myNumber }

    // ---- what there is to say ----

    /** On the line each link has now: by question, what was said and when. */
    private val said = HashMap<String, HashMap<String, Pair<AskRecord.State, Long>>>()

    fun newLine(linkId: String) { said -= linkId }

    private fun due(link: Contact): List<Pair<AskRecord, GroupFrames.Ask>> = records.asks.filter { it.group == link.group }.mapNotNull { ask ->
        val host = link.role == Role.HOST
        fun its(to: Boolean) = if (host) (if (to) ask.to else ask.from) == link.number else (if (to) ask.from else ask.to) == records.group(link.group)?.myNumber
        val what = when (ask.state) {
            // Of two that cross each other only the first is passed on.
            AskRecord.State.TO_ASK -> if (its(to = true) && !(host && records.held(ask))) GroupFrames.What.ASK to (ask.publicKeys ?: return@mapNotNull null) else null
            AskRecord.State.TO_ALLOW -> if (its(to = false)) GroupFrames.What.ALLOW to (ask.sealedAnswer ?: return@mapNotNull null) else null
            // On the host's phone it goes no further.
            AskRecord.State.TO_REFUSE -> if (!host && its(to = false)) GroupFrames.What.NO to Frame.EMPTY else null
            AskRecord.State.NOT_POSSIBLE -> if (host && its(to = true)) GroupFrames.What.NOT_POSSIBLE to Frame.EMPTY else null
            // The host may have none any more, having switched it off and on while this phone was away. Then it is asked anew.
            AskRecord.State.ASKED -> if (!host && its(to = true)) GroupFrames.What.ASK to (ask.publicKeys ?: return@mapNotNull null) else null
            AskRecord.State.DONE, AskRecord.State.ALLOWING, AskRecord.State.CLOSED -> null
        } ?: return@mapNotNull null
        ask to GroupFrames.Ask(ask.wire, what.first, other(ask, link), what.second)
    }

    /** Whoever of the two is not at the other end of [link], or, on the way to the host, not here. */
    private fun other(ask: AskRecord, link: Contact) = if (ask.from == (if (link.role == Role.HOST) link.number else records.group(link.group)?.myNumber)) ask.to else ask.from

    /** What is to be said before the last word on a [link] that is only there for that. */
    fun last(link: Contact): List<Frame> = due(link).filter { (ask, _) -> ask.state == AskRecord.State.NOT_POSSIBLE }.mapNotNull { (_, what) -> what.frame() }

    private fun sayTo(link: Contact) {
        if (link.parting != Parting.NONE || !engine().begun(link.id)) return
        val due = due(link)
        val told = said.getOrPut(link.id) { HashMap() }
        told.keys.retainAll(due.mapTo(HashSet()) { it.first.id })
        for ((ask, what) in due) {
            // They have it, and once on each line is enough to be sure.
            if (ask.state == AskRecord.State.ASKED && ask.id in told) continue
            if (told[ask.id]?.let { (state, at) -> state == ask.state && elapsedMs() - at < AGAIN_MS } == true) continue
            // From here on it may have arrived, whatever happens to the line.
            if (ask.state == AskRecord.State.TO_ALLOW && ask.contactId.isNotEmpty() && !ask.said) book.askSaid(ask.id)
            // Too far behind.
            if (!engine().say(link.id, what.frame() ?: continue)) break
            told[ask.id] = ask.state to elapsedMs()
        }
    }

    /** After any change, and every half minute: what follows from it here, and then what the others are to hear. */
    fun say() = try {
        look()
        records.links.forEach(::sayTo)
    } catch (_: NotSavedException) { log("Ask: not saved") }

    private fun answer(link: Contact, id: String, other: Int, what: GroupFrames.What) { GroupFrames.Ask(id, what, other).frame()?.let { engine().say(link.id, it) } }

    // ---- what they say ----

    fun heed(link: Contact, said: GroupFrames.Ask) {
        // Before that nobody is known to be there. Only that nothing comes of one is also said to somebody who is out.
        if (!engine().begun(link.id) && !(link.role == Role.CALLER && said.what == GroupFrames.What.NOT_POSSIBLE)) return
        try { if (link.role == Role.HOST) onHost(link, said) else fromHost(link, said) } catch (_: NotSavedException) {
            // Nothing was answered, so it is said again.
            log("Ask: not saved")
        }
    }

    /** How many each link has brought today, of which anybody needs a few. */
    private val taken = PerDay(MOST_ASKS, elapsedMs)

    /** False if it cannot be. Then they hear nothing, and say it again: what is in the way may be only that this phone counts the week from later than theirs. */
    private fun take(link: Contact, ask: AskRecord): Boolean {
        val new = book.askIn(ask.group, ask.wire) == null
        if (new && !taken.more(link.id) || !book.ask(ask)) return false
        if (!new) return true
        taken.count(link.id)
        crossed()
        // Not for one that is only passed on, or needs no answer from anybody.
        val here = book.askIn(ask.group, ask.wire)?.id
        if (records.group(ask.group)?.muted == false && asksHere(records).any { it.id == here }) ring()
        return true
    }

    /**
     * Whoever has asked the same themselves allows it by that. On the host's phone only once their own was declined: before, theirs is the one that is answered. It goes
     * by what is written down, for this phone may have died in between.
     */
    private fun crossed() = records.asks.filter { it.state == AskRecord.State.ASKED && toMe(it.id) != null }.forEach { ask ->
        val hosting = records.group(ask.group)?.hosting == true
        if (records.asks.any { it.group == ask.group && it.from == ask.to && it.to == ask.from && it.open && (!hosting || it.state == AskRecord.State.TO_REFUSE) }) book.askAllowing(ask.id)
    }

    private fun onHost(link: Contact, said: GroupFrames.Ask) {
        val n = link.number
        val ask = book.askIn(link.group, said.id)
        when (said.what) {
            GroupFrames.What.ASK -> {
                if (!take(link, AskRecord(said.id, link.group, n, said.other, if (said.other == GroupBook.HOST) AskRecord.State.ASKED else AskRecord.State.TO_ASK, publicKeys = said.rest))) return
                answer(link, said.id, said.other, GroupFrames.What.GOT_IT)
                say()
            }
            GroupFrames.What.ALLOW -> when {
                ask == null || ask.to != n -> answer(link, said.id, said.other, GroupFrames.What.NOT_POSSIBLE)
                ask.from == GroupBook.HOST -> allowed(link, ask, said)
                ask.state == AskRecord.State.TO_REFUSE || ask.state == AskRecord.State.NOT_POSSIBLE -> answer(link, said.id, said.other, GroupFrames.What.NOT_POSSIBLE)
                else -> { book.askAllowed(ask.id, said.rest); answer(link, said.id, said.other, GroupFrames.What.GOT_IT); say() }
            }
            GroupFrames.What.NO -> {
                if (ask?.to == n) { book.askRefused(ask.id); say() }
                answer(link, said.id, said.other, GroupFrames.What.GOT_IT)
            }
            GroupFrames.What.GOT_IT -> when {
                ask?.to == n -> if (ask.state == AskRecord.State.NOT_POSSIBLE) book.askGone(ask.id) else book.askThere(ask.id)
                ask?.from == n && ask.state == AskRecord.State.TO_ALLOW -> book.askDone(ask.id)
            }
            GroupFrames.What.NOT_POSSIBLE -> if (ask?.from == n && ask.state == AskRecord.State.TO_ALLOW) {
                if (ask.to == GroupBook.HOST) book.askGone(ask.id) else book.askNotPossible(ask.id)
                say()
            }
        }
    }

    private fun fromHost(link: Contact, said: GroupFrames.Ask) {
        val me = records.group(link.group)?.myNumber ?: return
        val ask = book.askIn(link.group, said.id)
        when (said.what) {
            GroupFrames.What.ASK -> {
                if (!take(link, AskRecord(said.id, link.group, said.other, me, AskRecord.State.ASKED, publicKeys = said.rest))) return
                answer(link, said.id, said.other, GroupFrames.What.GOT_IT)
                say()
            }
            GroupFrames.What.ALLOW -> allowed(link, ask?.takeIf { it.from == me }, said)
            GroupFrames.What.NOT_POSSIBLE -> {
                if (ask?.to == me) { book.askGone(ask.id); say() }
                answer(link, said.id, said.other, GroupFrames.What.GOT_IT)
            }
            GroupFrames.What.GOT_IT -> when {
                ask?.from == me -> book.askThere(ask.id)
                ask?.to == me && (ask.state == AskRecord.State.TO_ALLOW || ask.state == AskRecord.State.TO_REFUSE) -> book.askDone(ask.id)
            }
            GroupFrames.What.NO -> Unit
        }
    }

    // ---- the phone of whoever asked ----

    /** Those whose answer is being taken in this moment. */
    private val opening = HashSet<String>()

    /** [ask] is null if there is none here by that id any more. Without the contacts there is no answer, and it comes again. */
    private fun allowed(link: Contact, ask: AskRecord?, said: GroupFrames.Ask) {
        val pairs = pairs() ?: return
        // This phone may have died right after that was made, and the answer to this may have got lost.
        val mark = AskRecord.markOf(link.group, said.id)
        if (marked(pairs, mark, Role.CALLER) != null || ask?.met == true) return connected(link, said)
        val stored = ask?.privateKeys ?: return impossible(link, said)
        val sealed = try { Invite.of(Handover.open(bytes(said.id), ask.from, ask.to, Handover.keys(stored), said.rest)) } catch (_: IOException) { null }
        if (sealed == null) { log("Ask: did not open"); return impossible(link, said) }
        // For no longer than an honest one, whatever it says itself, or it would stay for ever if nobody is there.
        val way = Invite(sealed.address, sealed.secret, minOf(sealed.expiresAtMs, wallMs() + GroupBook.ASK_FOR_MS))
        if (!opening.add(mark)) return
        val name = ask.name.ifEmpty { records.group(ask.group)?.person(ask.to)?.name.orEmpty() }
        val taking = engine().meanwhile {
            try {
                val joined = pairs.join(way, name, mark, records.group(ask.group)?.name.orEmpty())
                if (joined.contactId != null || marked(pairs, mark, Role.CALLER) != null) connected(link, said) else impossible(link, said)
            } catch (_: NotSavedException) { log("Ask: not saved") } finally { opening -= mark }
        }
        if (taking == null) opening -= mark
    }

    private fun connected(link: Contact, said: GroupFrames.Ask) {
        book.askIn(link.group, said.id)?.let { book.askConnected(it.id) }
        answer(link, said.id, said.other, GroupFrames.What.GOT_IT)
    }

    /** Whoever allowed it has a contact by now that nobody will ever call, and has to hear so. Here it can be asked again. */
    private fun impossible(link: Contact, said: GroupFrames.Ask) {
        val me = if (link.role == Role.HOST) GroupBook.HOST else records.group(link.group)?.myNumber
        book.askIn(link.group, said.id)?.takeIf { it.from == me }?.let { book.askGone(it.id) }
        answer(link, said.id, said.other, GroupFrames.What.NOT_POSSIBLE)
    }

    private fun marked(pairs: WalkieEngine, mark: String, role: Role): Contact? = pairs.contacts.value.firstOrNull { it.contact.ask == mark && it.contact.role == role }?.contact

    // ---- the phone of whoever allows it ----

    /** The marks of those a contact is being made for at this moment, and the contacts that are going. */
    private val making = HashSet<String>()
    private val going = HashSet<String>()

    /** What is written down here and what there is of contacts are made to agree. */
    private fun look() {
        crossed()
        val pairs = pairs() ?: return
        val through = pairs.contacts.value.map { it.contact }.filter { it.throughGroup }
        for (contact in through) {
            val ask = records.asks.firstOrNull { it.mark == contact.ask }
            when {
                // The answer came, and then this phone died before that was written down. It need not come again, for by now they may have met.
                contact.role == Role.CALLER -> if (ask != null && !ask.met) book.askConnected(ask.id)
                contact.met -> if (ask != null && !ask.met) book.askMet(ask.id)
                ask != null && (ask.contactId == contact.id || ask.state == AskRecord.State.ALLOWING) -> Unit
                contact.id !in going && contact.ask !in making -> {
                    going += contact.id
                    if (engine().meanwhile { try { pairs.giveUp(contact.id) } finally { going -= contact.id } } == null) going -= contact.id
                }
            }
        }
        // Removed since, here or on the other phone.
        records.asks.filter { ask -> ask.met && through.none { it.ask == ask.mark } }.forEach { book.askParted(it.id) }
        if (pairs.online) records.asks.filter { it.state == AskRecord.State.ALLOWING }.forEach { make(it, pairs) }
    }

    private fun make(ask: AskRecord, pairs: WalkieEngine) {
        if (!making.add(ask.mark)) return
        val job = engine().meanwhile {
            try {
                val way = marked(pairs, ask.mark, Role.HOST) ?: pairs.invite(ask.name, GroupBook.ASK_FOR_MS, ask.mark, records.group(ask.group)?.name.orEmpty()).let { marked(pairs, ask.mark, Role.HOST) }
                // Every sealing is with a key of its own, and none of an earlier one has left this phone.
                if (way != null) try {
                    book.askAllowed(ask.id, Handover.seal(bytes(ask.wire), ask.from, ask.to, ask.publicKeys ?: ByteArray(0), way.invite.bytes()), way.id)
                } catch (e: NotSavedException) { throw e } catch (_: IOException) {
                    // What came with the question is no key, and never will be.
                    log("Ask: cannot be sealed")
                    book.askRefused(ask.id)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // [say] tries again.
                log("Ask: no contact, ${e.javaClass.simpleName}")
                return@meanwhile
            } finally { making -= ask.mark }
            say()
        }
        if (job == null) making -= ask.mark
    }

    // ---- both ----

    /** The contacts made for questions that are here. */
    val contacts: List<String> get() = records.asks.map { it.contactId }

    /** The groups' engine has started. */
    fun opened() {
        said.clear(); opening.clear(); making.clear(); going.clear()
        engine().after(0, ::say)
    }

    private fun bytes(id: String) = ByteArray(id.length / 2) { id.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    private companion object {
        /** On a line that stays there for days: a phone may have been full, and has not answered. */
        const val AGAIN_MS = 5 * 60_000L
        /** Of one group's host, or on the host's phone of one of the others. More than anybody would ask, and also with everybody asking everybody again. */
        const val MOST_ASKS = 30
    }
}
