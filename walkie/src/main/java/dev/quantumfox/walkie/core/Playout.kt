package dev.quantumfox.walkie.core

/**
 * Decides when speech that has arrived may be played.
 *
 * Tor delivers in lumps: nothing for a second, then a second's worth at once. So a talk
 * is held until there is a little in hand, and if it still runs dry it is held again
 * rather than played in crumbs. Talks are played whole and in turn, never on top of
 * each other.
 *
 * Only the deciding lives here, with the clock passed in; see VoicePlayer for the sound.
 */
class Playout(
    private val startWith: Int = 8,
    private val resumeWith: Int = 6,
    private val giveUpAfterMs: Long = 15_000,
    /** How long it may stand still while somebody else's speech is waiting for it to be over. */
    private val hurriedMs: Long = 3_000,
    /** Nine minutes. Whoever starts speaking is only let in while [waiting] is well below this. */
    private val mostPackets: Int = 9_000,
    /** How long one talk may go on arriving. A press is a minute at most, and a slow line takes longer to bring it. */
    private val longestMs: Long = 180_000,
) {
    sealed interface Next {
        class Play(val contactId: String, val packet: ByteArray) : Next
        /** Something is coming, but not yet. */
        data object Wait : Next
        /** [note] was played. [cutOff] says that it was given up on: the rest of it may still arrive, and is not played. */
        class Finished(val contactId: String, val note: String?, val cutOff: Boolean) : Next
        data object Idle : Next
    }

    private class Talk(val contactId: String, val note: String?, var needs: Int, var lastAt: Long) {
        val startedAt = lastAt
        val packets = ArrayDeque<ByteArray>()
        var ended = false
        /** Ended here, for want of anything arriving or for want of an end, and not by whoever was speaking. */
        var gaveUp = false
        var flowing = false
        /** Since when it has stood still. A slow line brings a little all the time. */
        var stillSince: Long? = null
    }

    private val talks = ArrayDeque<Talk>()

    /** Packets still to be played. */
    @get:Synchronized val waiting: Int get() = talks.sumOf { it.packets.size }

    /** Nobody to be played, nor expected. */
    @get:Synchronized val empty: Boolean get() = talks.isEmpty()

    /** [note] is what this talk is kept as, for [hush] to give back. */
    @Synchronized fun start(contactId: String, now: Long, note: String? = null) {
        end(contactId)
        talks += Talk(contactId, note, startWith, now)
    }

    @Synchronized fun packet(contactId: String, packet: ByteArray, now: Long) {
        val talk = open(contactId) ?: return
        // One that never ends would keep everybody else waiting. What is in hand is still played.
        if (now - talk.startedAt > longestMs) { talk.gaveUp = true; talk.ended = true; return }
        talk.lastAt = now
        if (talks.sumOf { it.packets.size } < mostPackets) talk.packets += packet
    }

    /** Whether what comes from somebody now would still be played. */
    @Synchronized fun expects(contactId: String): Boolean = open(contactId) != null

    @Synchronized fun end(contactId: String) { open(contactId)?.ended = true }

    /** Forget everything from somebody, at once. */
    @Synchronized fun drop(contactId: String) { talks.removeAll { it.contactId == contactId } }

    /**
     * Stop, and let nothing in hand be heard: from one person, or from everybody. Answers
     * with the notes of what was not heard, or not to its end.
     */
    @Synchronized fun hush(contactId: String?): List<String> {
        val hushed = talks.filter { contactId == null || it.contactId == contactId }
        talks.removeAll(hushed)
        return hushed.mapNotNull { it.note }
    }

    /** The same for everybody but [contactId]. */
    @Synchronized fun hushOthers(contactId: String?): List<String> =
        talks.map { it.contactId }.distinct().filter { it != contactId }.flatMap(::hush)

    /** [othersWait]: somebody who is not in here waits for this to be over. */
    @Synchronized fun next(now: Long, othersWait: Boolean = false): Next {
        val talk = talks.firstOrNull() ?: return Next.Idle
        if (!talk.flowing) talk.flowing = talk.ended || talk.packets.size >= talk.needs
        if (talk.flowing) {
            talk.packets.removeFirstOrNull()?.let { talk.stillSince = null; return Next.Play(talk.contactId, it) }
            if (!talk.ended) {
                talk.flowing = false
                talk.needs = resumeWith
            }
        }
        val still = now - (talk.stillSince ?: now.also { talk.stillSince = it })
        if (talk.ended || othersWait && still >= hurriedMs || now - talk.lastAt > giveUpAfterMs) {
            if (!talk.ended) talk.gaveUp = true
            // Given up on with a few packets still in hand: let those be heard first.
            if (talk.packets.isNotEmpty()) { talk.ended = true; return next(now, othersWait) }
            talks.removeFirst()
            return Next.Finished(talk.contactId, talk.note, talk.gaveUp)
        }
        return Next.Wait
    }

    private fun open(contactId: String) = talks.lastOrNull { it.contactId == contactId && !it.ended }
}
