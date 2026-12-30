package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertWithMessage
import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.junit.Test

/**
 * Every way in which a group ends for somebody, with both phones there, one of them off for a week, and one of them off for longer
 * than anybody is told, and each time with either phone dying after its first write, its second, and so on until there are no more.
 * What must be so in the end is what docs/GROUPS.md says, whatever happened on the way.
 */
class GroupEndingsDyingTest : GroupWorldTest() {

    /** One life after the other, from the same beginning. Answers whether it died on the way. */
    private suspend fun World.run(end: End, away: Away, at: String) {
        // Ann has half of a photo, and gets the rest if she is there.
        val annIsThere = away == Away.NOBODY || !end.byHost
        all.forEach { if (annIsThere || it !== a) it.on() }
        reach(at) { b.one.there }
        if (annIsThere) reach(at) { a.one.there && hub.one.owed().isEmpty() && a.one.reads().size == 4 }
        val (mine, half) = speaks(at, annIsThere)
        if (away != Away.NOBODY && !end.byHost) { mine.say("host"); off(0) }
        armed()
        if (!does(end)) assertWithMessage("$at: it was done").that(dead || deaths > 0).isTrue()
        if (dead) revive()
        // It had not been written down, so it has not happened, and is done again.
        if (!holds(end)) { does(end); reach(at) { holds(end) } }
        half?.apply { say("more"); end() }
        if (hub.one.engine.notes.of(hub.one.engine.notes.notes.value.lastOrNull { it.mine && it.kind == Kind.VOICE && it.total < 0 }?.id ?: "") != null) mine.end()

        if (away != Away.NOBODY) {
            // Whoever is there has all there is, and what the host's phone was in the middle of when it died is of no use to anybody.
            if (end.byHost) reach("$at: Bob") { if (end == End.END) b.links.isEmpty() else hub.one.voices().size == 1 && b.one.reads() == hub.one.reads() && hub.one.owed().none { it == 3 } } else delay(5)
            val ms = if (away == Away.A_WEEK) 7 * DAY else 30 * DAY + 1
            // Not all at once: the phones that are on look around now and then.
            later(ms / 2); all.forEachIndexed { n, w -> if (n != (if (end.byHost) 1 else 0) && !dead) w.one.tidied() }
            later(ms - ms / 2); all.forEachIndexed { n, w -> if (n != (if (end.byHost) 1 else 0) && !dead) w.one.tidied() }
            if (dead) revive()
            val back = if (end.byHost) 1 else 0
            // It may have died, and be on again, by what was said last.
            all[back].off(); all[back] = all[back].again(); watched(); all[back].on()
        }
        when {
            away == Away.TOO_LONG && end.byHost -> neverHeard(end, at)
            away == Away.TOO_LONG -> hostNeverHeard(at)
            else -> { heard(at); over(end, away, at) }
        }
        reach(at) { hub.one.disk.saved.leftOver.isEmpty() && a.one.disk.saved.leftOver.isEmpty() }
        delay(10)
        if (dead) revive()
        rest(at)
        // Everything else still works.
        if (deaths == 0) {
            rested()
            val other = a.one.disk.saved.groups.first { it.name == "Fishing" }.id
            a.one.engine.sendFile(other, Kind.TEXT, "still there".toByteArray(), 0, a.one.phone.clock)
            reach(at) { hub.one.notes.about.values.count { it.count == 1 && it.kind == Kind.TEXT && hub.one.disk.saved.group(it.contactId)?.name == "Fishing" && it.owed.isEmpty() } == 4 }
        }
    }

    /** Set by [each]: from then on writes are counted. */
    private var armed: () -> Unit = {}
    private var watched: () -> Unit = {}

    /** Off for more than thirty days: what is there stays, their phone is turned away, and they can go by themselves. */
    private suspend fun World.neverHeard(end: End, at: String) {
        reach(at) { annOnHub().isEmpty() }
        assertWithMessage("$at: Ann's").that(a.written!!.state).isEqualTo(GroupRecord.State.IN)
        assertWithMessage(at).that(a.texts).containsExactly("by Sam", "by Ann", "by Bob").inOrder()
        if (end != End.END) reach(at) { a.one.engine.contacts.value.first { it.contact.id == a.group }.status == LinkStatus.REFUSED }
        assertThat(a.one.hall.leave(a.group, delete = true)).isTrue()
        if (dead) revive()
        // Dying before that was written down.
        if (a.written != null) a.one.hall.leave(a.group, delete = true)
        a.one.phone.clock += 30 * DAY + 1
        a.one.tidied()
        reach(at) { a.links.isEmpty() && a.ofIt().isEmpty() }
        if (end == End.END) reach(at) { hub.links.isEmpty() && hub.written!!.onionKey.isEmpty() }
        else reach(at) { hub.one.owed().isEmpty() && b.one.reads() == hub.one.reads() }
        assertWithMessage(at).that(hub.texts).containsExactly("by Sam", "by Ann", "by Bob").inOrder()
    }

    /** The other way round: she has told nobody, so to the host she is still in, and can be put out. */
    private suspend fun World.hostNeverHeard(at: String) {
        a.one.tidied()
        reach(at) { a.links.isEmpty() }
        assertWithMessage(at).that(hub.written!!.present.map { it.name }).containsExactly("Sam", "Ann", "Bob").inOrder()
        reach(at) { hub.one.voices().count { it == "waits" } == 1 && b.one.reads() == hub.one.reads() && hub.one.owed().none { it == 3 } }
        assertWithMessage(at).that(hub.one.hall.remove(hub.group, 2, wipe = true)).isTrue()
        if (dead) revive()
        if (hub.written!!.person(2)!!.state == PersonRecord.State.IN) hub.one.hall.remove(hub.group, 2, wipe = true)
        assertWithMessage(at).that(hub.one.owed()).doesNotContain(2)
        hub.one.phone.clock += 30 * DAY + 1
        hub.one.tidied()
        reach(at) { annOnHub().isEmpty() && b.written!!.present.size == 2 && hub.one.owed().isEmpty() }
    }

    private suspend fun once(kept: List<Kept>, end: End, away: Away, dying: Int, n: Int): Boolean {
        val world = World(kept, dying)
        var on = false
        armed = { world.dies(n); on = true }
        watched = { if (on && world.deaths == 0) world.watchAgain() }
        val at = "$end $away, ${if (dying == 0) "Sam's" else "Ann's"} dies after write $n"
        try { world.run(end, away, at) } catch (e: Throwable) { throw AssertionError("$at\n${world.told()}", e) } finally { world.close() }
        return world.deaths > 0
    }

    /** After the first write, the second, and so on, until it gets to the end without. Some at a time, each in a world of its own. */
    private fun each(end: End, away: Away, dying: Int) = long {
        val kept = kept()
        var writes = 0
        while (true) {
            val died = coroutineScope { List(AT_ONCE) { async(Dispatchers.IO) { GroupEndingsDyingTest().once(kept, end, away, dying, writes + it + 1) } }.awaitAll() }
            writes += died.count { it }
            if (false in died) break
        }
        assertThat(writes).isAtLeast(3)
    }

    @Test fun `removed, the host's phone dies`() = each(End.REMOVE, Away.NOBODY, 0)
    @Test fun `removed, their phone dies`() = each(End.REMOVE, Away.NOBODY, 1)
    @Test fun `wiped, the host's phone dies`() = each(End.WIPE, Away.NOBODY, 0)
    @Test fun `wiped, their phone dies`() = each(End.WIPE, Away.NOBODY, 1)
    @Test fun `ended, the host's phone dies`() = each(End.END, Away.NOBODY, 0)
    @Test fun `ended, their phone dies`() = each(End.END, Away.NOBODY, 1)
    @Test fun `left, the host's phone dies`() = each(End.LEAVE, Away.NOBODY, 0)
    @Test fun `left, their phone dies`() = each(End.LEAVE, Away.NOBODY, 1)
    @Test fun `left and deleted, the host's phone dies`() = each(End.DELETE, Away.NOBODY, 0)
    @Test fun `left and deleted, their phone dies`() = each(End.DELETE, Away.NOBODY, 1)

    @Test fun `removed while away for a week, the host's phone dies`() = each(End.REMOVE, Away.A_WEEK, 0)
    @Test fun `removed while away for a week, their phone dies`() = each(End.REMOVE, Away.A_WEEK, 1)
    @Test fun `wiped while away for a week, the host's phone dies`() = each(End.WIPE, Away.A_WEEK, 0)
    @Test fun `wiped while away for a week, their phone dies`() = each(End.WIPE, Away.A_WEEK, 1)
    @Test fun `ended while they are away for a week, the host's phone dies`() = each(End.END, Away.A_WEEK, 0)
    @Test fun `ended while they are away for a week, their phone dies`() = each(End.END, Away.A_WEEK, 1)
    @Test fun `left with the host away for a week, the host's phone dies`() = each(End.LEAVE, Away.A_WEEK, 0)
    @Test fun `left with the host away for a week, their phone dies`() = each(End.LEAVE, Away.A_WEEK, 1)
    @Test fun `left and deleted with the host away for a week, the host's phone dies`() = each(End.DELETE, Away.A_WEEK, 0)
    @Test fun `left and deleted with the host away for a week, their phone dies`() = each(End.DELETE, Away.A_WEEK, 1)

    @Test fun `away for too long, removed, the host's phone dies`() = each(End.REMOVE, Away.TOO_LONG, 0)
    @Test fun `away for too long, wiped, the host's phone dies`() = each(End.WIPE, Away.TOO_LONG, 0)
    @Test fun `away for too long, wiped, their phone dies`() = each(End.WIPE, Away.TOO_LONG, 1)
    @Test fun `away for too long, ended, the host's phone dies`() = each(End.END, Away.TOO_LONG, 0)
    @Test fun `the host away for too long, left, the host's phone dies`() = each(End.LEAVE, Away.TOO_LONG, 0)
    @Test fun `the host away for too long, left, their phone dies`() = each(End.LEAVE, Away.TOO_LONG, 1)
    @Test fun `the host away for too long, left and deleted, their phone dies`() = each(End.DELETE, Away.TOO_LONG, 1)

    private companion object { const val AT_ONCE = 6 }
}
