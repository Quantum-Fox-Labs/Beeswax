package dev.quantumfox.walkie.core

/**
 * On the host's phone: whose speech goes out next when several people in a group speak at once. A video that comes in while it is
 * filmed is speech here as well.
 *
 * A place is taken when the button goes down, not when it is let go, so a short word does not
 * overtake somebody who began earlier. Only the [front] one is passed on as it is said. Speech is posted to the others once all of it is here and
 * every place before it is over. A place is over when its speech has been posted or dropped, and
 * also when nothing has come for a while, when the line has gone, and a good minute after the start, of a
 * video less, whatever still arrives: nobody holds up the others for longer than that, not even with a changed
 * app. What is finished after its place was lost comes in at the end.
 *
 * Switched off, whoever is finished first goes out first, and the places only tell who is speaking.
 *
 * Everything else is posted as soon as it is whole, also a video that has no place here. It holds ids and people's
 * numbers, and is told the time, by a clock that never goes back. For one thread at a time. Every
 * call answers with the ids to be posted now, in that order, and each id is given out once: do not
 * call [whole] again for one that has been posted.
 */
class TalkQueue(on: Boolean = true) {

    private class Place(val id: String, val who: Int, val startedAt: Long, val film: Boolean) {
        var lastAt = startedAt
        var whole = false
    }

    /** In the order in which they were taken. At most one per person and kind is not [Place.whole]. */
    private val places = ArrayList<Place>()

    var on = on
        private set

    /** The numbers of those who are speaking, whoever began first in front. */
    val talking: List<Int> get() = places.filter { !it.whole }.map { it.who }.distinct()

    /** The one that the others may hear while it is still being said: whoever began first of those who are speaking. The next comes only when that is over. */
    val front: String? get() = places.firstOrNull { !it.whole }?.id

    /** When to call [tick] if nothing happens before; null when there is nobody to wait for. */
    val nextAt: Long? get() = places.filter { !it.whole }.minOfOrNull(::endsAt)

    /**
     * Somebody has begun. What they had open before has lost its place: they have only one voice. But of a [film] the end may
     * still be on its way when they speak again, so that only goes for another film, and speech for speech.
     */
    fun start(id: String, who: Int, now: Long, film: Boolean = false): List<String> {
        if (places.none { it.id == id }) {
            places.removeAll { it.who == who && !it.whole && it.film == film }
            places += Place(id, who, now, film)
        }
        return due(now)
    }

    /** Some more of it has arrived. That does not win back a place that was lost. */
    fun heard(id: String, now: Long): List<String> {
        expire(now)
        places.firstOrNull { it.id == id }?.lastAt = now
        return due(now)
    }

    /** All of it is here, and written down. A [film] without a place waits for nobody. */
    fun whole(id: String, who: Int, now: Long, film: Boolean = false): List<String> {
        expire(now)
        val place = places.firstOrNull { it.id == id } ?: if (film) return due(now) + id else Place(id, who, now, film).also { places += it }
        place.whole = true
        return due(now)
    }

    /** It is not to be posted any more: burned, or refused. */
    fun drop(id: String, now: Long): List<String> {
        places.removeAll { it.id == id }
        return due(now)
    }

    /** Their line has gone. What is whole keeps its place. */
    fun gone(who: Int, now: Long): List<String> {
        places.removeAll { it.who == who && !it.whole }
        return due(now)
    }

    /** They leave the group. What they had finished goes out at once, out of turn, as their link goes next. */
    fun left(who: Int, now: Long): List<String> {
        val last = places.filter { it.who == who && it.whole }.map { it.id }
        return last + removed(who, now)
    }

    /** They were removed from the group, and nothing of theirs is to be posted any more. */
    fun removed(who: Int, now: Long): List<String> {
        places.removeAll { it.who == who }
        return due(now)
    }

    /** The host's switch. Off: everything whole goes out now, in the order in which it was begun. */
    fun turn(on: Boolean, now: Long): List<String> {
        this.on = on
        return due(now)
    }

    /** Time has passed. */
    fun tick(now: Long): List<String> = due(now)

    private fun due(now: Long): List<String> {
        expire(now)
        val out = if (on) places.takeWhile { it.whole } else places.filter { it.whole }
        places.removeAll(out.toSet())
        return out.map { it.id }
    }

    private fun expire(now: Long) { places.removeAll { !it.whole && now >= endsAt(it) } }

    private fun endsAt(place: Place) = minOf(place.lastAt + SILENT_MS, place.startedAt + if (place.film) LONGEST_FILM_MS else LONGEST_MS)

    companion object {
        /** With nothing new for this long, somebody has lost their place. */
        const val SILENT_MS = 10_000L
        /** The longest speech is a minute and a bit. */
        const val LONGEST_MS = 75_000L
        /** One lasts twenty seconds, and its end may take a while to come. */
        const val LONGEST_FILM_MS = 45_000L
    }
}
