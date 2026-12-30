package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Endings that meet something else: a message on its way, somebody coming in, another ending, a disk that is full, a clock that is put right, and bad will. */
class GroupRacesTest : GroupWorldTest() {

    private suspend fun Somebody.lives(sent: String, to: List<Somebody>) { type(sent); until { to.all { sent in it.texts() } } }
    private suspend fun fails(what: suspend () -> Boolean) = assertThat(runCatching { what() }.exceptionOrNull()).isInstanceOf(NotSavedException::class.java)
    private fun Somebody.linkTo(number: Int) = disk.saved.links.first { it.group == group && it.number == number }

    /** By them, and not that nothing came. */
    private fun closed(peer: Peer) = assertThat(runCatching { while (true) peer.any() }.exceptionOrNull()).isNotInstanceOf(java.net.SocketTimeoutException::class.java)

    // ---- dying more than once ----

    @Test fun `a phone that dies after every few writes gets there in the end`() = long {
        val kept = kept()
        for (end in End.entries) coroutineScope {
            listOf(0 to 2, 0 to 3, 0 to 5, 1 to 2, 1 to 3, 1 to 5).map { (dying, every) -> async(Dispatchers.IO) { GroupRacesTest().run {
                val at = "$end, ${if (dying == 0) "Sam's" else "Ann's"} dies after every $every"
                val world = World(kept, dying)
                try { with(world) {
                    all.forEach { it.on() }
                    reach(at) { a.one.there && b.one.there && hub.one.owed().isEmpty() && a.one.reads().size == 4 }
                    diesEvery(every, 25)
                    does(end); if (dead) revive()
                    repeat(25) { if (!holds(end)) { does(end); if (dead) revive() } }
                    assertWithMessage(at).that(holds(end)).isTrue()
                    // Each life has to get further than the last, for there are not many.
                    reach(at) { a.links.isEmpty() || annOnHub().isEmpty() }
                    reach(at) { if (end == End.WIPE || end == End.DELETE) a.ofIt().isEmpty() else a.written!!.state != GroupRecord.State.IN }
                    reach(at) { hub.one.disk.saved.leftOver.isEmpty() && a.one.disk.saved.leftOver.isEmpty() }
                    assertWithMessage(at).that(a.written?.state).isEqualTo(when (end) { End.REMOVE, End.LEAVE -> GroupRecord.State.OUT; End.WIPE -> GroupRecord.State.WIPED; End.END -> GroupRecord.State.ENDED; End.DELETE -> null })
                    if (end != End.WIPE && end != End.DELETE) assertWithMessage(at).that(a.texts).hasSize(3)
                    assertWithMessage(at).that(hub.texts).hasSize(3)
                    rested(); delay(20); if (dead) revive()
                    rest(at)
                } } catch (e: Throwable) { throw AssertionError("$at\n${world.told()}", e) } finally { world.close() }
            } } }.awaitAll()
        }
    }

    // ---- two endings at once ----

    @Test fun `both end it without knowing, and either phone dies on the way`() = long {
        val kept = kept()
        for (host in listOf(End.REMOVE, End.WIPE, End.END)) for (hers in listOf(End.LEAVE, End.DELETE)) for (dying in 0..1) {
            var from = 1
            while (true) {
                val died = coroutineScope { List(AT_ONCE) { async(Dispatchers.IO) { GroupRacesTest().bothEnd(kept, host, hers, dying, from + it) } }.awaitAll() }
                if (false in died) break
                from += AT_ONCE
            }
        }
    }
    private suspend fun bothEnd(kept: List<Kept>, host: End, hers: End, dying: Int, n: Int): Boolean {
        val at = "$host and $hers, ${if (dying == 0) "Sam's" else "Ann's"} dies after write $n"
        val world = World(kept, dying)
        try { with(world) {
            a.one.phone.net.online.value = null
            all.forEach { it.on() }
            until { b.one.there }
            dies(n)
            does(host); if (dead) revive()
            if (!holds(host)) does(host)
            does(hers); if (dead) { revive(); a.one.phone.net.online.value = null }
            if (!holds(hers)) does(hers)
            assertWithMessage(at).that(holds(host) && holds(hers)).isTrue()
            a.one.phone.net.online.value = 2
            heard(at)
            val state = when { hers == End.DELETE -> null; host == End.WIPE -> GroupRecord.State.WIPED; else -> GroupRecord.State.OUT }
            // It may not have got there before Ann's phone died with her own word just heard; but then the host has said its own.
            assertWithMessage(at).that(a.written?.state).isEqualTo(state)
            if (state == GroupRecord.State.OUT) assertWithMessage(at).that(a.texts).hasSize(3) else reach(at) { a.ofIt().isEmpty() }
            assertWithMessage(at).that(hub.texts).hasSize(3)
            reach(at) { if (host == End.END) b.written!!.state == GroupRecord.State.ENDED else b.written!!.present.size == 2 }
            rested(); delay(10); if (dead) revive()
            rest(at)
        } } catch (e: Throwable) { throw AssertionError("$at\n${world.told()}", e) } finally { world.close() }
        return world.deaths > 0
    }

    @Test fun `both end it at the very same moment, with the line up`() = long {
        val kept = kept()
        for (host in listOf(End.REMOVE, End.WIPE, End.END)) for (hers in listOf(End.LEAVE, End.DELETE)) coroutineScope {
            List(6) { round -> async(Dispatchers.IO) { GroupRacesTest().run {
                val at = "$host and $hers, round $round"
                val world = World(kept)
                try { with(world) {
                    all.forEach { it.on() }
                    until { a.one.there && b.one.there && hub.one.owed().isEmpty() }
                    val did = coroutineScope {
                        val first = async(Dispatchers.Default) { delay(round % 3L); does(host) }
                        val second = async(Dispatchers.Default) { delay((round / 3) * 2L); does(hers) }
                        first.await() to second.await()
                    }
                    heard(at)
                    // Whoever came too late heard so. A wipe that was done was done, whatever she had wanted.
                    val left = a.written?.state
                    if (did.first && host == End.WIPE && hers == End.LEAVE) assertWithMessage(at).that(left).isEqualTo(GroupRecord.State.WIPED)
                    if (did.second && hers == End.DELETE) assertWithMessage(at).that(left).isNull()
                    if (!did.first) assertWithMessage(at).that(did.second).isTrue()
                    if (did.first || did.second) assertWithMessage(at).that(left).isNotEqualTo(GroupRecord.State.IN)
                    if (left == GroupRecord.State.OUT || left == GroupRecord.State.ENDED) assertWithMessage(at).that(a.texts).hasSize(3) else until { a.ofIt().isEmpty() }
                    if (host != End.END) until { b.written!!.present.size == 2 }
                    delay(20)
                    rest(at)
                } } catch (e: Throwable) { throw AssertionError("$at\n${world.told()}", e) } finally { world.close() }
            } } }.awaitAll()
        }
    }

    // ---- in the middle of something ----

    @Test fun `ended in the middle of a transfer, either way, nothing of it stays by halves`() = long {
        for (end in End.entries) for (up in listOf(true, false)) {
            val at = "$end ${if (up) "up" else "down"}"
            val (hub, a, b) = together("Ann", "Bob")
            hub.lives("before", listOf(a, b))
            val halfway = AtomicInteger()
            val ended = CountDownLatch(1)
            val to = if (up) hub else a
            // As soon as some of it is written down there. No more of it gets through before the end, however quick the line is.
            to.notes.saved = { if (it.kind == Kind.PHOTO && it.count > 50 && !it.whole && !it.mine) halfway.incrementAndGet() }
            a.phone.net.touched = { if (halfway.get() > 0 && it == (if (up) "written" else "read")) ended.await(10, TimeUnit.SECONDS) }
            (if (up) a else hub).send(1_500_000)
            until { halfway.get() > 0 }
            when (end) {
                End.REMOVE, End.WIPE -> hub.hall.remove(hub.group, 2, end == End.WIPE)
                End.END -> hub.hall.end(hub.group)
                else -> a.hall.leave(a.group, end == End.DELETE)
            }
            ended.countDown()
            until { hub.disk.saved.links.none { it.number == 2 } && a.disk.saved.links.isEmpty() }
            val gone = end == End.WIPE || end == End.DELETE
            until { a.disk.saved.leftOver.isEmpty() && (!gone || a.notes.about.isEmpty() && a.notes.sound.isEmpty()) }
            fun photos(one: Somebody) = one.notes.about.values.filter { it.kind == Kind.PHOTO }
            if (up) {
                // It was never all there, so nobody else has heard of it, and nothing of it takes up room.
                assertWithMessage(at).that(photos(hub)).isEmpty()
                assertWithMessage(at).that(hub.notes.sound).hasSize(1)
                // Her own is still hers.
                if (!gone) assertWithMessage(at).that(photos(a).single().let { it.whole && !it.delivered && a.notes.sound[it.id]!!.size == it.total }).isTrue()
            } else {
                assertWithMessage(at).that(photos(a)).isEmpty()
                assertWithMessage(at).that(a.notes.sound.keys).isEqualTo(a.notes.about.keys)
                assertWithMessage(at).that(photos(hub).single().whole).isTrue()
                if (end != End.END) until { photos(b).singleOrNull()?.whole == true }
            }
            if (end != End.END) { hub.lives("after", listOf(b)); assertThat(hub.owed()).isEmpty() }
            assertWithMessage(at).that(hub.texts()).isEqualTo(if (end == End.END) listOf("before") else listOf("before", "after"))
            listOf(hub, a, b).forEach { it.off() }
        }
    }

    @Test fun `a video being recorded as it ends goes nowhere, and stays only where the messages do`() = long {
        for (end in End.entries) {
            val (hub, a, b) = together("Ann", "Bob")
            hub.lives("before", listOf(a, b))
            val film = a.engine.film(a.group, a.phone.clock)!!
            until { a.engine.takesLive(a.group) }
            repeat(120) { film.add(ByteArray(1_500) { 1 }); if (it % 20 == 0) delay(1) }
            until { hub.engine.notes.unfinished(hub.linkTo(2).id) == 1 }
            when (end) {
                End.REMOVE, End.WIPE -> hub.hall.remove(hub.group, 2, end == End.WIPE)
                End.END -> hub.hall.end(hub.group)
                else -> a.hall.leave(a.group, end == End.DELETE)
            }
            repeat(50) { film.add(ByteArray(1_500) { 2 }) }
            until { a.disk.saved.links.isEmpty() && hub.disk.saved.links.none { it.number == 2 } }
            film.add(ByteArray(1_500)); film.end(3_000)
            delay(30)
            val gone = end == End.WIPE || end == End.DELETE
            assertWithMessage("$end").that(a.notes.about.values.count { it.kind == Kind.VIDEO && it.whole }).isEqualTo(if (gone) 0 else 1)
            assertWithMessage("$end").that(a.notes.sound.keys).isEqualTo(a.notes.about.keys)
            for (one in listOf(hub, b)) assertWithMessage("$end").that(one.notes.about.values.none { it.kind == Kind.VIDEO } && one.notes.sound.size == 1).isTrue()
            listOf(hub, a, b).forEach { it.off() }
        }
    }

    @Test fun `what one goes on saying as it ends burns by itself in its time, without the app starting again`() = long {
        for (end in listOf(End.REMOVE, End.END, End.LEAVE)) {
            val (hub, a) = together("Ann")
            a.phone.burnAfter = HOUR; hub.phone.burnAfter = HOUR
            val hers = a.begin().apply { say("on and on") }
            val his = hub.begin().apply { say("host") }
            until { hub.talking.isNotEmpty() && a.talking.isNotEmpty() }
            when (end) { End.REMOVE -> hub.hall.remove(hub.group, 2, false); End.END -> hub.hall.end(hub.group); else -> a.hall.leave(a.group, false) }
            until { a.now.state != GroupRecord.State.IN && hub.disk.saved.links.none { it.number == 2 } }
            hers.say("more"); hers.end(); his.end()
            delay(20)
            for (one in if (end == End.END) listOf(hub, a) else listOf(a)) {
                assertWithMessage("$end").that(one.notes.about.values.count { it.mine && it.whole }).isEqualTo(1)
                one.tidied()
                one.phone.clock += HOUR + 1_000
                one.tidied(); one.engine.burnDue()
                assertWithMessage("$end: ${one.name}'s own").that(one.notes.about.values.filter { it.mine }).isEmpty()
            }
            listOf(hub, a).forEach { it.off() }
        }
    }

    @Test fun `it ends while somebody is coming in, at any moment of that`() = long {
        // Whose writes are counted, and what the host does at the one it comes to.
        for (joiner in listOf(true, false)) for (whole in listOf(true, false)) {
            var n = 0
            while (true) {
                n++
                val at = "after write $n of ${if (joiner) "theirs" else "the host's"}, ${if (whole) "ended" else "taken away"}"
                val (hub, a) = together("Ann").also { all -> all[0].lives("before", all.drop(1)) }
                val c = Somebody("Cid").on()
                val way = hub.way()
                until { directory[way.address] != null }
                val writes = AtomicInteger()
                (if (joiner) c else hub).disk.wrote = { writes.incrementAndGet() }
                val there = CoroutineScope(Dispatchers.Default).async { while (writes.get() < n) { if (c.group.isNotEmpty() && c.there && hub.names().size == 3 && hub.disk.saved.links.size == 2) return@async false; Thread.sleep(0, 50_000) }; true }
                c.group = c.hall.joinWith(way, "Cid", false)!!
                c.type("said at once")
                val before = there.await()
                assertThat(if (whole) hub.hall.end(hub.group) else hub.hall.remove(hub.group, 3, wipe = false)).isTrue()
                c.type("said later")
                if (!whole) hub.lives("after", listOf(a))
                // Either they hear of it, or the way in was worth nothing any more, and that lapses.
                val out = kotlinx.coroutines.withTimeoutOrNull(1_500) { until { c.disk.saved.links.isEmpty() || c.engine.contacts.value.single().status == LinkStatus.REFUSED || hub.disk.saved.links.none { it.number == 3 } } }
                assertWithMessage("$at: ${c.disk.saved.links.map { it.met to it.parting }} ${c.engine.contacts.value.map { it.status }}").that(out).isNotNull()
                delay(10)
                if (c.disk.saved.links.isNotEmpty()) { c.phone.clock += 25 * HOUR + 1_000; c.tidied() }
                until { c.disk.saved.links.isEmpty() && hub.disk.saved.links.none { it.number == 3 } }
                assertWithMessage(at).that(c.disk.saved.group(c.group)?.state).isAnyOf(null, GroupRecord.State.OUT, GroupRecord.State.ENDED)
                if (c.disk.saved.group(c.group) == null) assertWithMessage(at).that(c.notes.about.size + c.notes.sound.size).isEqualTo(0)
                assertWithMessage(at).that(hub.now.people.none { it.number == 3 && it.state != PersonRecord.State.OUT }).isTrue()
                assertWithMessage(at).that(hub.notes.about.values.filter { it.contactId != hub.group }).isEmpty()
                assertWithMessage(at).that(c.texts()).doesNotContain("before")
                if (whole) until { directory.isEmpty() && a.now.state == GroupRecord.State.ENDED } else { until { a.now.present.size == 2 && hub.owed().isEmpty() }; assertThat(directory).hasSize(1) }
                listOf(hub, a, c).forEach { it.off() }
                if (!before) break
            }
            assertThat(n).isAtLeast(3)
        }
    }
    private fun Somebody.names() = now.present.map { it.name }

    // ---- in again ----

    @Test fun `let in again while the old wipe still waits, whichever phone dies at any point`() = long {
        val kept = kept()
        for (dying in 0..1) {
            var from = 1
            while (true) {
                val died = coroutineScope { List(AT_ONCE) { async(Dispatchers.IO) { GroupRacesTest().inAgain(kept, dying, from + it) } }.awaitAll() }
                if (false in died) break
                from += AT_ONCE
            }
        }
    }
    private suspend fun inAgain(kept: List<Kept>, dying: Int, n: Int): Boolean {
        val at = "${if (dying == 0) "Sam's" else "Ann's"} dies after write $n"
        val world = World(kept, dying)
        try { with(world) {
            val old = a.group
            a.one.phone.net.online.value = null
            all.forEach { it.on() }
            until { b.one.there }
            assertThat(does(End.WIPE)).isTrue()
            val way = hub.one.way()
            // Twice removed: both of these wait for Ann.
            dies(n)
            var new = a.one.hall.joinWith(way, "Ann", false)
            if (dead) { revive(); a.one.phone.net.online.value = null }
            if (new == null || a.one.disk.saved.group(new) == null) new = a.one.hall.joinWith(way, "Ann", false)!!
            a.one.engine.sendFile(new, Kind.TEXT, "again".toByteArray(), 0, a.one.phone.clock)
            if (dead) { revive(); a.one.phone.net.online.value = null }
            if (a.one.reads(new).isEmpty()) a.one.engine.sendFile(new, Kind.TEXT, "again".toByteArray(), 0, a.one.phone.clock)
            a.one.phone.net.online.value = 2
            // The old goes, all of it, and the new one is there with what was said in it.
            reach(at) { a.one.disk.saved.link(old) == null && a.one.disk.saved.group(old)!!.state == GroupRecord.State.WIPED && a.one.reads(old).isEmpty() }
            reach(at) { a.one.engine.begun(new) && hub.texts.lastOrNull() == "again" && b.one.reads() == hub.one.reads() && hub.one.owed().isEmpty() }
            assertWithMessage(at).that(a.one.disk.saved.group(new)!!.state).isEqualTo(GroupRecord.State.IN)
            reach(at) { a.one.reads(new).map { it.substringAfter("TEXT ") } == listOf("again") && a.one.reads(new).none { it.startsWith("?") } }
            rested()
            assertWithMessage(at).that(hub.written!!.present.map { it.name }).containsExactly("Sam", "Bob", "Ann").inOrder()
            // Only what was said since, on her phone; everything on the others'.
            assertWithMessage(at).that(hub.texts).containsExactly("by Sam", "by Ann", "by Bob", "again").inOrder()
            assertWithMessage(at).that(a.one.notes.about.values.filter { it.contactId == old }).isEmpty()
        } } catch (e: Throwable) { throw AssertionError("$at\n${world.told()}", e) } finally { world.close() }
        return world.deaths > 0
    }

    // ---- time ----

    /** Ann is off. Everything that waits for her was begun at this moment, by the host's clock. */
    private inner class Waiting(val hub: Somebody, val a: Somebody, val b: Somebody, val at: Long)
    private suspend fun waiting(ahead: Long = 0): Waiting {
        val (hub, a, b) = together("Ann", "Bob")
        a.lives("before", listOf(hub, b))
        until { a.texts() == listOf("before") && a.reads().none { it.startsWith("?") } && hub.owed().isEmpty() }
        a.off()
        hub.phone.clock += ahead
        val at = hub.phone.clock
        // Something said, something burned, and somebody given a way in.
        hub.lives("waits", listOf(b))
        hub.engine.burnNote(hub.engine.notes.notes.value.first { it.contactId == hub.group && String(hub.engine.notes.audio(it.id)[0]) == "before" }.id)
        until { b.texts() == listOf("waits") && hub.owed().all { it == 2 } }
        hub.hall.oneTime(hub.group)
        return Waiting(hub, a, b, at)
    }
    private fun Somebody.waits() = notes.about.values.any { !it.burned && 2 in it.owed }
    private fun Somebody.tells() = notes.about.values.any { it.burned && 2 in it.owed }

    @Test fun `each limit holds to the millisecond, and nobody who is in is touched by any`() = long {
        val w = waiting()
        suspend fun at(ms: Long) { w.hub.phone.clock = w.at + ms; w.hub.tidied() }
        val hub = w.hub
        at(24 * HOUR); assertThat(hub.now.people).hasSize(4)
        at(24 * HOUR + 1); assertThat(hub.now.people).hasSize(3)
        at(14 * DAY); assertThat(hub.waits() to hub.tells()).isEqualTo(true to true)
        at(14 * DAY + 1); assertThat(hub.waits() to hub.tells()).isEqualTo(false to true)
        at(30 * DAY); assertThat(hub.tells()).isTrue()
        at(30 * DAY + 1); assertThat(hub.tells()).isFalse()
        at(3_000 * DAY)
        assertThat(hub.names()).containsExactly("Sam", "Ann", "Bob").inOrder()
        assertThat(hub.texts()).containsExactly("waits")
        hub.lives("later", listOf(w.b))
        // She is still in, and gets what is new.
        val back = w.a.again().on()
        until { back.texts() == listOf("before", "later") }
        assertThat(back.now.missed).isGreaterThan(0)
    }

    @Test fun `a way in lapses after its day, and one half used after an hour more, not before`() = long {
        for (met in listOf(false, true)) {
            val (hub, _) = together("Ann")
            val way = hub.way()
            val start = hub.linkTo(3).inviteExpiresAt - 24 * HOUR
            if (met) { caller(way, hello = null); until { hub.linkTo(3).met } }
            val ends = start + (if (met) 25 else 24) * HOUR
            hub.phone.clock = ends; hub.tidied()
            assertThat(hub.now.people).hasSize(3)
            hub.phone.clock = ends + 1; hub.tidied()
            assertThat(hub.now.people).hasSize(2)
            assertThat(hub.disk.saved.links.count { it.parting == Parting.NONE }).isEqualTo(1)
            // At the very last moment one can still get in, and a moment later not.
            val last = Invite.parseForGroup((hub.hall.oneTime(hub.group) as GroupBook.Door.Way).link.invite.encodeForGroup())!!
            hub.phone.clock += 24 * HOUR
            hub.lets2(Somebody("Late"), last)
            val missed = Invite.parseForGroup((hub.hall.oneTime(hub.group) as GroupBook.Door.Way).link.invite.encodeForGroup())!!
            hub.phone.clock += 24 * HOUR + 1
            assertThat(runCatching { caller(missed, hello = null).any() }.isFailure).isTrue()
            hub.off()
        }
    }
    private suspend fun Somebody.lets2(other: Somebody, way: Invite) {
        other.on()
        other.group = other.hall.joinWith(way, other.name, false)!!
        until { other.there && other.name in names() }
        other.off()
    }

    @Test fun `removed, somebody hears of it on the last of thirty days and not after, whether wiped or not`() = long {
        for (wipe in listOf(false, true)) for (late in listOf(0L, 1L)) {
            val (hub, a) = together("Ann")
            hub.lives("before", listOf(a))
            a.off()
            assertThat(hub.hall.remove(hub.group, 2, wipe)).isTrue()
            hub.phone.clock = hub.linkTo(2).partingAt + 30 * DAY + late
            hub.off()
            val again = hub.again().also { it.phone.clock = hub.phone.clock }.on()
            again.tidied()
            val back = a.again().on()
            if (late == 0L) {
                until { back.disk.saved.links.isEmpty() && again.disk.saved.links.isEmpty() }
                assertThat(back.now.state).isEqualTo(if (wipe) GroupRecord.State.WIPED else GroupRecord.State.OUT)
            } else {
                assertThat(again.disk.saved.links).isEmpty()
                delay(100)
                assertThat(back.now.state).isEqualTo(GroupRecord.State.IN)
                assertThat(back.texts()).containsExactly("before")
            }
            listOf(again, back).forEach { it.off() }
        }
    }

    @Test fun `with the clock put back nothing lapses early, nor waits for longer than it may from then on`() = long {
        // It was a year ahead when all this began, and then the owner puts it right.
        val w = waiting(ahead = 365 * DAY)
        val (hub, b) = w.hub to w.b
        val c = Somebody("Cid")
        hub.lets2(c, hub.way())
        assertThat(hub.hall.remove(hub.group, 5, wipe = true)).isTrue()
        val now = w.at - 365 * DAY
        suspend fun at(ms: Long) { hub.phone.clock = now + ms; hub.tidied() }
        suspend fun told() = hub.disk.saved.links.any { it.parting == Parting.WIPED_OR_LEFT }
        at(0)
        assertThat(hub.now.people.filter { it.state == PersonRecord.State.COMING }).hasSize(1)
        assertThat(hub.waits() to hub.tells()).isEqualTo(true to true)
        assertThat(told()).isTrue()
        at(24 * HOUR); assertThat(hub.now.people.filter { it.state == PersonRecord.State.COMING }).hasSize(1)
        at(24 * HOUR + 1); assertWithMessage("a link from a year ahead").that(hub.now.people.filter { it.state == PersonRecord.State.COMING }).isEmpty()
        at(14 * DAY); assertThat(hub.waits()).isTrue()
        at(14 * DAY + 1); assertWithMessage("a message from a year ahead").that(hub.waits()).isFalse()
        at(30 * DAY); assertThat(hub.tells() to told()).isEqualTo(true to true)
        at(30 * DAY + 1); assertWithMessage("a burning from a year ahead").that(hub.tells()).isFalse()
        assertWithMessage("a removal from a year ahead").that(told()).isFalse()
        assertThat(hub.names()).containsExactly("Sam", "Ann", "Bob").inOrder()
        // What is said now still comes after what was said then.
        hub.lives("now", listOf(b))
        assertThat(b.texts()).containsExactly("waits", "now").inOrder()
    }

    @Test fun `whoever leaves with their clock ahead does not call for a year`() = long {
        val (hub, a) = together("Ann")
        hub.off()
        a.phone.clock += 365 * DAY
        assertThat(a.hall.leave(a.group, delete = true)).isTrue()
        a.phone.clock -= 365 * DAY
        a.tidied()
        val from = a.phone.clock
        a.phone.clock = from + 30 * DAY; a.tidied()
        assertThat(a.disk.saved.links).hasSize(1)
        a.phone.clock = from + 30 * DAY + 1; a.tidied()
        assertThat(a.disk.saved.links).isEmpty()
    }

    @Test fun `with the clock put forward only what waits is given up, on either phone, and nobody is out for it`() = long {
        val w = waiting()
        val (hub, b) = w.hub to w.b
        val back = w.a.again()
        for (one in listOf(hub, b, back)) one.phone.clock += 10 * 365 * DAY
        listOf(hub, b).forEach { it.tidied() }
        assertThat(hub.waits() || hub.tells()).isFalse()
        back.on(); back.tidied()
        until { back.there }
        for (one in listOf(hub, b, back)) one.phone.clock -= 10 * 365 * DAY
        for (one in listOf(hub, b, back)) { one.tidied(); assertThat(one.now.state).isEqualTo(GroupRecord.State.IN) }
        assertThat(hub.names()).containsExactly("Sam", "Ann", "Bob").inOrder()
        assertThat(b.texts()).containsExactly("waits")
        back.lives("all the same", listOf(hub, b))
    }

    /** Ann has yet to get something, to hear of something burned; Bob that he is out; and somebody has a way in. All of them are off, and so is this phone. */
    private suspend fun owing(): Waiting = waiting().also { w ->
        w.b.off()
        assertThat(w.hub.hall.remove(w.hub.group, 3, wipe = true)).isTrue()
        w.hub.off()
    }
    private fun Somebody.owes() = listOf(waits(), tells(), disk.saved.links.any { it.parting == Parting.WIPED_OR_LEFT })

    @Test fun `a phone that was off for a month gives those who call now what waited for them, and only then gives them up`() = long {
        val w = owing()
        val hub = w.hub.again(graceMs = HOUR).also { it.phone.clock = w.at + 31 * DAY }.on()
        hub.tidied()
        assertThat(hub.owes()).containsExactly(true, true, true)
        val back = w.a.again().on(); val bob = w.b.again().on()
        until { back.texts() == listOf("waits") && bob.now.state == GroupRecord.State.WIPED && hub.owes().none { it } }
        assertThat(back.now.missed).isEqualTo(0)
        listOf(hub, back, bob).forEach { it.off() }
        // Nobody calls. An hour is enough, and without a network it has not begun.
        val other = owing()
        val alone = other.hub.again(graceMs = HOUR).also { it.phone.clock = other.at + 31 * DAY; it.phone.net.online.value = null }.on()
        suspend fun later(ms: Long) { alone.phone.ahead += ms; alone.tidied() }
        later(0); later(10 * DAY)
        alone.phone.net.online.value = 1
        later(0); later(HOUR - 20_000)
        assertThat(alone.owes()).containsExactly(true, true, true)
        // Gone for a moment is not gone for long.
        alone.phone.net.online.value = null; later(5_000); alone.phone.net.online.value = 1
        later(15_000)
        assertThat(alone.owes()).containsExactly(false, false, false)
        // After days without a network the others get their hour again.
        alone.hall.start("Another", "Sam")
        val c = Somebody("Cid")
        alone.lets2(c, alone.way())
        alone.type("for cid")
        until { 5 in alone.owed() }
        alone.phone.net.online.value = null
        alone.phone.clock += 15 * DAY; later(15 * DAY)
        alone.phone.net.online.value = 1
        later(0)
        assertThat(alone.owed()).contains(5)
        repeat(2) { later(HOUR / 2) }
        assertThat(alone.owed()).isEmpty()
    }

    @Test fun `with a clock that is years behind after a start and then put right nothing is given up`() = long {
        val w = owing()
        val hub = w.hub.again(graceMs = HOUR).also { it.phone.clock = w.at - 3_650 * DAY; it.phone.net.online.value = null }.on()
        hub.tidied()
        assertThat(hub.disk.saved).isEqualTo(w.hub.disk.saved)
        hub.phone.clock = w.at + 60_000
        hub.phone.net.online.value = 1
        suspend fun all() { hub.tidied(); assertThat(hub.owes()).containsExactly(true, true, true); assertThat(hub.now.people.count { it.state == PersonRecord.State.COMING }).isEqualTo(1) }
        all()
        repeat(2) { hub.phone.ahead += HOUR / 2; all() }
        // Nor has any of it got longer by that.
        hub.phone.clock = w.at + 14 * DAY + 1; hub.tidied()
        assertThat(hub.waits() to hub.tells()).isEqualTo(false to true)
    }

    @Test fun `what a host gives out late, after being away, comes through on a phone that was there all the time`() = long {
        val (hub, a) = together("Ann")
        a.phone.net.online.value = null
        until { !hub.engine.begun(hub.linkTo(2).id) }
        hub.send(3_000_000, Kind.FILE)
        until { 2 in hub.owed() }
        hub.off()
        a.phone.clock += 15 * DAY
        val late = hub.again(graceMs = HOUR).also { it.phone.clock = a.phone.clock }.on()
        var half = 0
        fun file() = a.engine.notes.notes.value.firstOrNull { it.kind == Kind.FILE }
        // With some of it there, no more comes before she has looked around.
        val looked = CountDownLatch(1)
        a.phone.net.touched = { if (it == "read" && file().let { f -> f != null && f.count > 50 && !f.whole }) looked.await(10, TimeUnit.SECONDS) }
        a.phone.net.online.value = 1
        while (file()?.whole != true) { a.tidied(); if (file().let { it != null && it.count > 50 && !it.whole }) { half++; a.tidied(); looked.countDown() } }
        assertThat(half).isGreaterThan(0)
        until { late.owed().isEmpty() }
        assertThat(a.reads()).isEqualTo(late.reads())
    }

    @Test fun `what is half here waits fourteen days from when it last grew, however old it is`() = long {
        val ann = Somebody("Ann").on()
        val (mal, id) = ann.hostedByHand()
        ann.group = id
        mal.say(trap()); until { ann.there }
        val wire = "01".repeat(8)
        fun offer() { mal.say(GroupFrames.Offer(wire, Kind.TEXT, 3, 15 * DAY, 15 * DAY, 1, 1, "Mal").frame()!!) }
        fun piece(at: Int) = mal.say(FrameType.NOTE_PART, bytes(wire) + java.nio.ByteBuffer.allocate(5).putInt(at).put(1).array() + byteArrayOf(0, 1) + "x".toByteArray())
        suspend fun later(ms: Long) { ann.phone.clock += ms; ann.tidied() }
        offer(); assertThat(mal.first(FrameType.NOTE_HAVE).count()).isEqualTo(0)
        later(10 * DAY)
        piece(0); assertThat(mal.first(FrameType.NOTE_HAVE).count()).isEqualTo(1)
        later(10 * DAY)
        // On another line it goes on from there.
        offer(); assertThat(mal.first(FrameType.NOTE_HAVE).count()).isEqualTo(1)
        later(14 * DAY); assertThat(ann.notes.about).hasSize(1)
        piece(1); assertThat(mal.first(FrameType.NOTE_HAVE).count()).isEqualTo(2)
        // Nor any longer if the clock was ahead by a week and is put right.
        later(-7 * DAY)
        later(14 * DAY); assertThat(ann.notes.about).hasSize(1)
        later(1); assertThat(ann.notes.about).isEmpty()
    }

    @Test fun `one removed here does not come back from a host who was away for longer than that`() = long {
        val hub = host()
        val a = hub.lets(Somebody("Ann", graceMs = HOUR))
        a.notes.saved = { if (it.whole && !it.mine && !it.burned) { directory.clear(); a.phone.net.cutEverything() } }
        hub.type("seen")
        until { a.engine.notes.notes.value.any { it.whole } }
        a.notes.saved = {}
        a.engine.burnNote(a.engine.notes.notes.value.single().id)
        assertThat(hub.owed()).containsExactly(2)
        hub.off()
        a.phone.clock += 15 * DAY
        a.later(15 * DAY); repeat(3) { a.later(HOUR / 2) }
        val late = hub.again(graceMs = HOUR).also { it.phone.clock = a.phone.clock }.on()
        until { a.there && late.owed().isEmpty() }
        assertThat(a.engine.notes.notes.value).isEmpty()
        assertThat(a.notes.about).hasSize(1)
        // Now it is on the line for an hour, and a line that is silent for so long would go.
        a.later(0)
        for (n in 1..6) {
            assertThat(a.notes.about.values.count { it.burned }).isEqualTo(1)
            late.lives("still there $n", listOf(a))
            a.later(HOUR / 6)
        }
        assertThat(a.notes.about.values.count { it.burned }).isEqualTo(0)
        assertThat(a.texts()).hasSize(6)
    }

    @Test fun `what is ended, burned or said while the clock is behind after a start waits for as long as anything else`() = long {
        val (hub, a, b) = together("Ann", "Bob")
        hub.lives("before", listOf(a, b))
        until { hub.owed().isEmpty() }
        listOf(hub, a, b).forEach { it.off() }
        val right = hub.phone.clock
        val late = hub.again(graceMs = HOUR).also { it.phone.clock = right - 200 * DAY; it.phone.net.online.value = null }.on()
        late.type("waits")
        late.engine.burnNote(late.engine.notes.notes.value.first { String(late.engine.notes.audio(it.id)[0]) == "before" }.id)
        assertThat(late.hall.remove(late.group, 3, wipe = true)).isTrue()
        until { late.owes().all { it } }
        late.tidied()
        late.phone.clock = right
        // Once it cannot be written down, and then it can.
        late.disk.full = true
        late.phone.net.online.value = 1
        late.tidied()
        assertThat(late.linkTo(3).partingAt).isLessThan(right - 199 * DAY)
        late.disk.full = false
        late.later(0)
        late.type("right")
        repeat(3) { late.later(HOUR / 2) }
        assertThat(late.owes()).containsExactly(true, true, true)
        // By how long this test has taken so far it may be less.
        for (at in listOf(late.linkTo(3).partingAt) + late.notes.about.values.filter { 2 in it.owed }.map { if (it.burned) it.doneAt else it.postedAt }) assertThat(at).isIn(com.google.common.collect.Range.closed(right - 60_000, right))
        suspend fun at(ms: Long) { late.phone.clock = right + ms; late.tidied() }
        at(14 * DAY - 60_000); assertThat(late.owes()).containsExactly(true, true, true)
        at(14 * DAY + 1); assertThat(late.owes()).containsExactly(false, true, true).inOrder()
        at(30 * DAY - 60_000); assertThat(late.owes()).containsExactly(false, true, true).inOrder()
        at(30 * DAY + 1); assertThat(late.owes()).containsExactly(false, false, false)
    }

    // ---- not written down ----

    @Test fun `each write in turn fails, on either phone, once or for a while, and all comes right`() = long {
        val kept = kept()
        for (end in End.entries) for (who in 0..1) for (once in listOf(true, false)) {
            var from = 1
            while (true) {
                val failed = coroutineScope { List(AT_ONCE) { async(Dispatchers.IO) { GroupRacesTest().failing(kept, end, who, once, from + it) } }.awaitAll() }
                if (false in failed) break
                from += AT_ONCE
            }
            assertThat(from + AT_ONCE).isAtLeast(3)
        }
    }
    /** Answers whether it came to that. */
    private suspend fun failing(kept: List<Kept>, end: End, who: Int, once: Boolean, n: Int): Boolean {
        val at = "$end, write $n${if (once) "" else " and all after it"} fails on ${if (who == 0) "Sam's" else "Ann's"}"
        val world = World(kept)
        var failed = false
        try { with(world) {
            all.forEach { it.on() }
            reach(at) { a.one.there && b.one.there && hub.one.owed().isEmpty() && a.one.reads().size == 4 }
            val (mine, half) = speaks(at, true)
            val writes = AtomicInteger()
            val room = java.util.concurrent.atomic.AtomicBoolean()
            val fails = { !room.get() && writes.incrementAndGet().let { if (once) it == n else it >= n }.also { if (it) failed = true } }
            val one = all[who].one
            one.disk.fails = fails; one.notes.fails = fails
            val was = listOf(hub, a).map { it.written to it.links }
            val done = try { does(end) } catch (_: NotSavedException) {
                // Then nothing has happened, on either phone.
                assertWithMessage("$at: nothing has happened").that(listOf(hub, a).map { it.written to it.links }).isEqualTo(was)
                false
            }
            if (!once) delay(30)
            if (!done) {
                assertWithMessage("$at: did nothing for no reason").that(failed).isTrue()
                room.set(true)
                assertWithMessage("$at: again").that(does(end)).isTrue()
            }
            half!!.apply { say("more"); end() }
            if (hub.one.engine.notes.notes.value.any { it.mine && it.kind == Kind.VOICE && it.total < 0 }) mine.end()
            if (!once) { delay(30); room.set(true) }
            // As every half minute.
            all.forEach { it.one.tidied() }
            // What it could not write down once it is told again; where it was the last word that was lost, that has its time.
            reach(at) { a.links.isEmpty() || annOnHub().isEmpty() }
            kotlinx.coroutines.withTimeoutOrNull(if (failed) 300 else 5_000) { until { a.links.isEmpty() && annOnHub().isEmpty() } }
            if (!failed) assertWithMessage(at).that(a.links.isEmpty() && annOnHub().isEmpty()).isTrue()
            if (end != End.END) reach(at) { hub.one.owed().isEmpty() && b.one.reads() == hub.one.reads() }
            if (annOnHub().isNotEmpty()) { hub.one.phone.clock += 30 * DAY + 1; hub.one.tidied() }
            if (a.links.isNotEmpty()) { a.one.phone.clock += 30 * DAY + 1; a.one.tidied() }
            reach(at) { a.links.isEmpty() && annOnHub().isEmpty() }
            // And with what is on the disk now, whatever is in memory. Speech that could not be written down may be lost with that.
            restart(0); restart(1)
            all.forEach { it.one.tidied() }
            delay(10)
            val state = when (end) { End.REMOVE, End.LEAVE -> GroupRecord.State.OUT; End.WIPE -> GroupRecord.State.WIPED; End.END -> GroupRecord.State.ENDED; End.DELETE -> null }
            assertWithMessage(at).that(a.written?.state).isEqualTo(state)
            if (end == End.WIPE || end == End.DELETE) assertWithMessage(at).that(a.ofIt()).isEmpty()
            else { assertWithMessage(at).that(a.texts).containsExactly("by Sam", "by Ann", "by Bob").inOrder(); assertWithMessage(at).that(a.ofIt().filter { !it.mine && !it.whole }).isEmpty() }
            assertWithMessage(at).that(hub.texts).containsExactly("by Sam", "by Ann", "by Bob").inOrder()
            // Whoever leaves, and whoever was in a group that ends, was told that this one is here.
            if (end == End.REMOVE || end == End.WIPE) { if (done) assertWithMessage(at).that(hub.one.voices()).doesNotContain("waits") }
            else assertWithMessage("$at: what waited").that(hub.one.voices().count { it == "waits" }).isEqualTo(1)
            assertWithMessage(at).that(hub.ofIt().filter { !it.mine && it.seq == 0L }).isEmpty()
            if (end == End.END) reach(at) { b.written!!.state == GroupRecord.State.ENDED }
            else reach(at) { b.written!!.present.size == 2 && hub.written!!.present.size == 2 && hub.one.owed().isEmpty() }
            rest(at)
        } } catch (e: Throwable) { throw AssertionError("$at\n${world.told()}", e) } finally { world.close() }
        return failed
    }

    @Test fun `a group does not end while something that is here cannot be given its place`() = long {
        val (hub, a, b) = together("Ann", "Bob")
        val mine = hub.begin().apply { say("host") }
        until { a.talking == listOf(1) }
        a.speak("waits")
        until { a.engine.notes.notes.value.any { it.mine && it.delivered } }
        hub.notes.refuses = { it.seq != 0L }
        // Ann was told that it is here, and the end would throw it away.
        fails { hub.hall.end(hub.group) }
        assertThat(hub.now.state).isEqualTo(GroupRecord.State.IN)
        assertThat(listOf(a, b).map { it.now.state }.toSet()).containsExactly(GroupRecord.State.IN)
        hub.notes.refuses = { false }
        assertThat(hub.hall.end(hub.group)).isTrue()
        mine.end()
        assertThat(hub.voices()).containsExactly("waits")
        until { listOf(a, b).all { it.now.state == GroupRecord.State.ENDED } }
    }

    @Test fun `what came just before the host's phone died is not lost when the group ends before anything else`() = long {
        val (hub, a) = together("Ann")
        // It dies between telling Ann that it has it and giving it its place; and the end comes before it is on again.
        hub.notes.refuses = { it.seq != 0L }
        a.type("last")
        until { a.engine.notes.notes.value.single().delivered }
        hub.off()
        hub.notes.refuses = { false }
        val again = hub.again()
        assertThat(again.hall.end(again.group)).isTrue()
        again.on()
        until { a.now.state == GroupRecord.State.ENDED }
        assertThat(again.texts()).containsExactly("last")
    }

    // ---- bad will ----

    @Test fun `whoever is out and stays on the line gets nothing and does nothing, however long and whatever they say`() = long {
        for (wipe in listOf(false, true)) {
            val (hub, a) = together("Ann")
            val peer = caller(hub.way())
            until { a.now.present.size == 3 }
            // One of their own is among the group's, and one of Ann's is owed to them.
            peer.text(id(1)); peer.first(FrameType.NOTE_HAVE); peer.content(id(1), "mine")
            until { a.texts() == listOf("mine") }
            // They know its place.
            peer.has(bytes(generateSequence { peer.offered() }.first { it.author == 3 }.id), 1)
            a.type("anns")
            val offered = generateSequence { peer.offered() }.first { it.author == 2 }
            // Half of something, and somebody speaking.
            peer.say(FrameType.PHOTO_OFFER, id(2) + java.nio.ByteBuffer.allocate(12).putInt(9).putLong(0).array())
            peer.start(3); peer.say(FrameType.VOICE, "x".toByteArray())
            until { a.talking == listOf(3) }
            val link = hub.linkTo(3).id
            assertThat(hub.hall.remove(hub.group, 3, wipe)).isTrue()
            until { a.talking.isEmpty() && a.now.present.size == 2 }
            val word = generateSequence { peer.any() }.first { it.type == FrameType.GROUP_OUT || it.type == FrameType.BURN }
            assertThat(word.type).isEqualTo(if (wipe) FrameType.BURN else FrameType.GROUP_OUT)
            val was = hub.notes.about.toMap()
            // They answer nothing, and go on.
            repeat(3) { round ->
                peer.say(FrameType.VOICE, "y".toByteArray()); peer.say(FrameType.VOICE_END, byteArrayOf(0, 0, 0, 2))
                peer.has(bytes(offered.id), 0); peer.has(bytes(offered.id), 1)
                peer.say(FrameType.NOTE_BURN, id(1)); peer.say(FrameType.NOTE_BURN, bytes(offered.id))
                peer.text(id(10L + round)); peer.content(id(10L + round), "in spite"); peer.start(20L + round); peer.film(30L + round)
                peer.say(GroupFrames.Hello("Mal", false).frame()!!); peer.say(FrameType.GROUP_ASK, ByteArray(20)); peer.say(FrameType.BURN)
                assertThat(peer.answers(peer::any)).isEmpty()
            }
            assertThat(hub.notes.about).isEqualTo(was)
            assertThat(hub.engine.notes.unfinished(link)).isEqualTo(0)
            hub.lives("without them", listOf(a))
            assertThat(peer.answers(peer::any)).isEmpty()
            assertThat(hub.owed()).isEmpty()
            // Turned off and on they hear the same, first of all, and still not a word about the group.
            val key = hub.engine.contacts.value.first { it.contact.id == link }.contact.key
            val socket = java.net.Socket("127.0.0.1", directory[hub.now.address]!!).apply { soTimeout = 10_000 }
            Peer(socket, Handshake.call(socket.getInputStream(), socket.getOutputStream(), key)).use { next ->
                next.say(GroupFrames.Hello("Mal", false).frame()!!)
                assertThat(next.any().let { it.type to it.body.toList() }).isEqualTo(word.type to word.body.toList())
                assertThat(next.answers(next::any)).isEmpty()
                assertThat(hub.names()).containsExactly("Sam", "Ann").inOrder()
                // It ends with the thirty days, with them on the line.
                hub.phone.clock = hub.linkTo(3).partingAt + 30 * DAY + 1
                hub.tidied()
                assertThat(hub.disk.saved.links.map { it.number }).containsExactly(2)
                closed(next)
            }
            assertThat(a.there).isTrue()
            hub.lives("still", listOf(a))
            assertThat(hub.texts()).containsExactly("mine", "anns", "without them", "still").inOrder()
            listOf(hub, a).forEach { it.off() }
        }
    }

    @Test fun `whoever is put out hears that instead of all that was still on its way to them`() = long {
        for (end in listOf(End.REMOVE, End.WIPE, End.END)) {
            val (hub, _) = together("Ann")
            val peer = caller(hub.way())
            until { hub.names().size == 3 }
            // They want all of it, and read nothing for a while, so it piles up in front of their line.
            hub.send(1_900_000); hub.send(1_900_000, Kind.FILE)
            repeat(2) { peer.offered().let { o -> repeat(20) { peer.has(bytes(o.id), 0) } } }
            delay(100)
            when (end) { End.END -> hub.hall.end(hub.group); else -> hub.hall.remove(hub.group, 3, end == End.WIPE) }
            val word = if (end == End.WIPE) FrameType.BURN else FrameType.GROUP_OUT
            val before = generateSequence { peer.any() }.takeWhile { it.type != word }.count { it.type == FrameType.NOTE_PART }
            // Some had left this phone already. Otherwise it would be all of the 400 that they had asked for.
            assertWithMessage("$end").that(before).isLessThan(200)
            assertThat(peer.answers(peer::any)).isEmpty()
            hub.off()
        }
    }

    @Test fun `whoever leaves before saying who they are was never in, and nobody else hears of them`() = long {
        val (hub, a) = together("Ann")
        hub.lives("before", listOf(a))
        until { hub.owed().isEmpty() }
        val before = hub.notes.about.toMap() to a.now
        val peer = caller(hub.way(), hello = null)
        until { hub.linkTo(3).met }
        assertThat(hub.now.people).hasSize(3)
        // A hello that comes too late means nothing.
        peer.say(FrameType.BURN); peer.say(GroupFrames.Hello("Mal", false).frame()!!); peer.say(FrameType.BURN)
        assertThat(generateSequence { runCatching { peer.any() }.getOrNull() }.first { it.type != FrameType.PING }.type).isEqualTo(FrameType.BURNED)
        until { hub.disk.saved.links.size == 1 }
        assertThat(hub.now.people.map { it.name }).containsExactly("Sam", "Ann").inOrder()
        assertThat(hub.notes.about.toMap() to a.now).isEqualTo(before)
        hub.lives("after", listOf(a))
    }

    @Test fun `somebody out who never reads what they are sent holds up nobody`() = long {
        val (hub, a) = together("Ann")
        val peer = caller(hub.way())
        until { a.now.present.size == 3 }
        repeat(3) { hub.send(1_000_000 + it) }
        peer.offered().let { o -> repeat(120) { peer.has(bytes(o.id), 0) } }
        assertThat(hub.hall.remove(hub.group, 3, wipe = true)).isTrue()
        // It is asked for again and again, and never looked at.
        until { a.notes.about.values.count { it.whole } == 3 && hub.owed().isEmpty() }
        hub.lives("on it goes", listOf(a))
        a.lives("and on", listOf(hub))
    }

    /** Ann in a good group, one of her own and with a contact, and in one whose host does as they like. */
    private suspend fun trapped(block: suspend (hub: Somebody, a: Somebody, mal: Peer, trap: String, rest: () -> Any) -> Unit) {
        val (hub, a) = together("Ann")
        a.lives("here", listOf(hub)); hub.lives("there", listOf(a))
        until { a.reads().none { it.startsWith("?") } && hub.owed().isEmpty() }
        val own = a.hall.start("Own", "Ann")!!.id
        a.engine.sendFile(own, Kind.TEXT, "own".toByteArray(), 0, 1)
        val (mal, trap) = a.hostedByHand()
        until { a.notes.about.values.count { it.seq != 0L } == 3 }
        delay(20)
        fun rest(): Any = listOf(
            a.disk.saved.groups.filter { it.id != trap }.map { it.toJson().toString() }, a.disk.saved.links.filter { it.id != trap }.map { it.toJson().toString() },
            a.notes.about.values.filter { it.contactId != trap }.map { it.toJson().toString() }.toSet(), a.notes.sound.filterKeys { id -> a.notes.about[id]?.contactId != trap }.mapValues { (_, s) -> s.map { String(it) } },
        )
        block(hub, a, mal, trap, ::rest)
        until { a.there }
        hub.lives("still in", listOf(a)); a.lives("both ways", listOf(hub))
        listOf(hub, a).forEach { it.off() }
    }

    @Test fun `a host who says the end of another group only ends their own`() = long {
        for (wipe in listOf(true, false)) for (greeted in listOf(true, false)) trapped { hub, a, mal, trap, rest ->
            val before = rest()
            if (greeted) {
                mal.say(trap()); until { a.engine.begun(trap) }
                mal.say(GroupFrames.Offer("01".repeat(8), Kind.TEXT, 1, 0, 0, 1, 1, "Mal").frame()!!); mal.first(FrameType.NOTE_HAVE)
                mal.content(bytes("01".repeat(8)), "bait"); mal.first(FrameType.NOTE_HAVE)
                assertThat(a.reads(trap)).hasSize(1)
            }
            // With everything Ann's phone calls the others behind it, and what they are on the host's.
            val aimed = listOf(a.group, hub.group, a.disk.saved.groups.first { it.hosting }.id, a.disk.saved.links.first().id).map { bytes(it) }.reduce(ByteArray::plus)
            // Of an unknown sort, or none: that is nothing.
            for (why in listOf(0, 3, 127, -1)) mal.say(FrameType.GROUP_OUT, byteArrayOf(why.toByte()) + aimed)
            mal.say(FrameType.GROUP_OUT); mal.say(FrameType.BURNED, aimed)
            for (note in a.notes.about.values.filter { it.contactId != trap }) { mal.say(FrameType.NOTE_BURN, bytes(note.id)); if (note.wire.isNotEmpty()) mal.say(FrameType.NOTE_BURN, bytes(note.wire)) }
            mal.answers(mal::any)
            assertThat(a.disk.saved.group(trap)!!.state).isEqualTo(GroupRecord.State.IN)
            assertThat(rest()).isEqualTo(before)
            if (wipe) mal.say(FrameType.BURN, aimed) else mal.say(FrameType.GROUP_OUT, byteArrayOf(2) + aimed)
            // And all that they can think of, behind it.
            mal.say(FrameType.BURN, aimed); mal.say(FrameType.GROUP_OUT, byteArrayOf(1) + aimed); mal.say(trap())
            mal.say(GroupFrames.Offer("02".repeat(8), Kind.TEXT, 1, 0, 0, 2, 1, "Mal").frame()!!); mal.say(FrameType.CALL_AGAIN)
            val said = generateSequence { runCatching { mal.any() }.getOrNull() }.takeWhile { it.type != FrameType.BURNED }.toList()
            assertThat(said.map { it.type }).doesNotContain(FrameType.NOTE_HAVE)
            until { a.disk.saved.link(trap) == null }
            assertThat(a.disk.saved.group(trap)!!.state).isEqualTo(if (wipe) GroupRecord.State.WIPED else GroupRecord.State.ENDED)
            // Ended first, the messages stay: after that there is nothing more they can say.
            assertThat(a.reads(trap)).hasSize(if (wipe || !greeted) 0 else 1)
            assertThat(rest()).isEqualTo(before)
        }
    }

    @Test fun `a host who never answers that somebody has left hears it for thirty days and does nothing by that`() = long {
        for (delete in listOf(false, true)) trapped { _, a, mal, trap, rest ->
            mal.say(trap()); until { a.engine.begun(trap) }
            a.engine.sendFile(trap, Kind.TEXT, "unsaid".toByteArray(), 0, 1)
            mal.first(FrameType.TEXT_OFFER)
            val before = rest()
            assertThat(a.hall.leave(trap, delete)).isTrue()
            mal.first(FrameType.BURN)
            // They want what was offered, tell of others, and say that she is in.
            mal.has(id(1), 0); mal.say(trap()); mal.say(GroupFrames.Talking(listOf(1)).frame()!!)
            mal.say(GroupFrames.Offer("03".repeat(8), Kind.TEXT, 1, 0, 0, 1, 1, "Mal").frame()!!)
            assertThat(mal.answers(mal::any)).isEmpty()
            assertThat(a.disk.saved.group(trap)?.state).isEqualTo(if (delete) null else GroupRecord.State.OUT)
            assertThat(a.reads(trap)).hasSize(if (delete) 0 else 1)
            assertThat(a.hall.now.value[trap]).isNull()
            a.phone.clock = a.disk.saved.link(trap)!!.partingAt + 30 * DAY; a.tidied()
            assertThat(a.disk.saved.link(trap)).isNotNull()
            a.phone.clock += 1; a.tidied()
            assertThat(a.disk.saved.link(trap)).isNull()
            closed(mal)
            assertThat(rest()).isEqualTo(before)
        }
    }

    @Test fun `on the line of a contact the end of a group is nothing`() = test {
        withPeer { phone, peer ->
            phone.engine.sendFile(phone.only.contact.id, Kind.TEXT, "ours".toByteArray(), 0, 1)
            peer.next()
            val before = phone.notes.about.toMap()
            for (why in listOf(1, 2)) peer.say(FrameType.GROUP_OUT, byteArrayOf(why.toByte()))
            peer.say(trap()); peer.say(FrameType.BURNED)
            assertThat(peer.answers()).isEmpty()
            assertThat(phone.notes.about).isEqualTo(before)
            assertThat(phone.engine.contacts.value).hasSize(1)
        }
    }

    private companion object { const val AT_ONCE = 6 }
}
