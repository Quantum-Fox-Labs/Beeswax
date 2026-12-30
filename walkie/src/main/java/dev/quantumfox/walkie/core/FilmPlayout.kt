package dev.quantumfox.walkie.core

/**
 * Decides when a video that is still coming in may be played: what [Playout] is for speech. It is
 * held until there is a little in hand, and held again if it runs dry. It is never played faster to
 * catch up, and nothing is left out.
 *
 * Only the deciding lives here, for one video, with the clock passed in.
 */
class FilmPlayout(
    private val startWithMs: Long = 1_500,
    private val resumeWithMs: Long = 2_500,
    private val giveUpMs: Long = 10_000,
    /** The same while somebody's speech is waiting for this to be over. */
    private val hurriedMs: Long = 3_000,
) {
    enum class Next {
        /** Something is coming, but not yet. */
        WAIT,
        PLAY,
        /** Played to its end. */
        OVER,
        /** The rest did not come, or not in time. */
        GIVE_UP,
    }

    private var here = 0L
    /** When more was last here; at first, when anybody first asked. */
    private var lastAt: Long? = null
    /** Since when it has stood still with somebody's speech waiting. A slow line brings a little all the time. */
    private var heldSince: Long? = null
    private var needs = startWithMs
    private var flowing = false
    private var ended = false
    private var whole = false

    /**
     * It can be played up to [hereMs]: the smaller of both tracks' last times. Only more than before
     * counts as something new, so it does no harm to say the same again.
     */
    @Synchronized fun arrived(hereMs: Long, now: Long) {
        if (lastAt == null || hereMs > here) lastAt = now
        here = maxOf(here, hereMs)
    }

    /** Nothing more is coming. What is in hand is still played. */
    @Synchronized fun ended(whole: Boolean) {
        ended = true
        this.whole = whole
    }

    @Synchronized fun next(playedMs: Long, now: Long, othersWait: Boolean): Next {
        val since = lastAt ?: now.also { lastAt = it }
        val inHand = here - playedMs
        if (!flowing) flowing = ended || inHand >= needs
        if (flowing) {
            if (inHand > 0) { heldSince = null; return Next.PLAY }
            if (ended) return if (whole) Next.OVER else Next.GIVE_UP
            flowing = false
            needs = resumeWithMs
        }
        heldSince = if (othersWait) heldSince ?: now else null
        val held = heldSince?.let { now - it >= hurriedMs } == true
        return if (held || now - since >= if (othersWait) hurriedMs else giveUpMs) Next.GIVE_UP else Next.WAIT
    }
}
