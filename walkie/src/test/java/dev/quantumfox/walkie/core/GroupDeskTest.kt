package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.junit.After
import org.junit.Test
import java.io.IOException

/** What the screens ask for, and what they are told. */
class GroupDeskTest : GroupPhonesTest() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun over() = scope.cancel()

    private fun Somebody.desk(network: suspend () -> Boolean = { true }, addressWithinMs: Long = 10_000, book: GroupBook = this.book) =
        GroupDesk(book, hall, engine, scope, network, { Backoff(firstMs = 5, mostMs = 10) }, addressWithinMs, { phone.logged += it })
    private suspend fun open(name: String) = Somebody(name).let { it to it.desk().apply { start(); open() } }

    /** [trouble]: thrown at each reading as long as it says so. */
    private class Shaky(val trouble: () -> Exception?) : GroupStore {
        var saved = GroupRecords()
        override fun load() = trouble()?.let { throw it } ?: saved
        override fun save(records: GroupRecords) { saved = records }
    }

    // ---- opening ----

    @Test fun `lines begin only once they are wanted and open, in either order`() = test {
        val hub = host()
        for (wantedFirst in listOf(true, false)) {
            val a = Somebody("Ann")
            val desk = a.desk()
            if (wantedFirst) { desk.start(); assertThat(desk.are.value).isEqualTo(GroupDesk.Are.OPENING); desk.open() } else { desk.open(); delay(20); assertThat(a.phone.net.dials).isEqualTo(0); desk.start() }
            a.group = desk.join(hub.way(), "Ann").groupId!!
            until { a.there }
            desk.stop()
            assertThat(a.engine.contacts.value.single().status).isEqualTo(LinkStatus.OFF)
        }
    }

    @Test fun `turned off before they were open they stay off`() = test {
        val desk = Somebody("Ann").desk()
        desk.start(); desk.stop(); desk.open()
        assertThat(desk.make("Hiking", "Ann").problem).isNull()
        // There is nobody to make an address with.
        assertThat(runCatching { phones.last().engine.newAddress() }.exceptionOrNull()).isInstanceOf(IOException::class.java)
    }

    @Test fun `of a later version nothing is touched or begun, and that is said`() = test {
        val store = Shaky { LaterVersionException("Of a later version") }
        val a = Somebody("Ann")
        val desk = a.desk(book = GroupBook(store) { a.phone.clock })
        desk.start(); desk.open()
        assertThat(desk.are.value).isEqualTo(GroupDesk.Are.LATER)
        assertThat(desk.make("Hiking", "Ann").problem).isEqualTo(GroupProblem.LATER)
        assertThat(desk.callMe("Ann")).isEqualTo(GroupProblem.LATER)
        assertThat(desk.oneTime("g").problem).isEqualTo(GroupProblem.LATER)
        assertThat(store.saved).isEqualTo(GroupRecords())
        assertThat(runCatching { a.engine.newAddress() }.isFailure).isTrue()
    }

    @Test fun `what does not open is tried again, and said to be shut only after a good while`() = test {
        var shut = true
        val store = Shaky { if (shut) IOException("the keystore") else null }
        val a = Somebody("Ann")
        val desk = a.desk(book = GroupBook(store) { a.phone.clock })
        val opening = scope.launch { desk.open() }
        // Asked meanwhile it waits, and then says so.
        assertThat(desk.callMe("Ann")).isEqualTo(GroupProblem.SHUT)
        shut = false
        opening.join()
        assertThat(desk.are.value).isEqualTo(GroupDesk.Are.OPEN)
        assertThat(desk.callMe("Ann")).isNull()
        assertThat(store.saved.me).isEqualTo("Ann")
        assertThat(a.phone.logged.none { "keystore" in it }).isTrue()
    }

    // ---- a new one ----

    @Test fun `a new group, and why there is none`() = test {
        val (a, desk) = open("Ann")
        assertThat(desk.myName).isNull()
        assertThat(desk.make(" \u200b ", "Ann").problem).isEqualTo(GroupProblem.NO_NAME)
        assertThat(desk.make("Hiking", "\n").problem).isEqualTo(GroupProblem.NO_OWN_NAME)
        a.disk.full = true
        assertThat(desk.make("Hiking", "Ann").let { it.groupId to it.problem }).isEqualTo(null to GroupProblem.NOT_SAVED)
        assertThat(desk.myName).isNull()
        a.disk.full = false
        val made = desk.make("Hiking", "Ann")
        assertThat(made.problem).isNull()
        assertThat(desk.group(made.groupId!!)!!.name).isEqualTo("Hiking")
        assertThat(desk.myName).isEqualTo("Ann")
        repeat(2) { assertThat(desk.make("Another", "Ann").problem).isNull() }
        assertThat(desk.make("One more", "Ann").problem).isEqualTo(GroupProblem.TOO_MANY)
    }

    @Test fun `my name in groups is that of the next one`() = test {
        val (_, desk) = open("Ann")
        val id = desk.make("Hiking", "Ann").groupId!!
        assertThat(desk.callMe("  ")).isEqualTo(GroupProblem.NO_OWN_NAME)
        assertThat(desk.callMe(" Anna\n")).isNull()
        assertThat(desk.myName).isEqualTo("Anna")
        assertThat(desk.group(id)!!.me!!.name).isEqualTo("Ann")
    }

    @Test fun `the switch for the queue is the host's, and everybody hears of it`() = test {
        val (hub, a) = together("Ann", "Bob")
        val desk = hub.desk().apply { start(); open() }
        val hers = a.desk().apply { start(); open() }
        // On for a new group.
        assertThat(hub.now.queue && a.now.queue).isTrue()
        assertThat(desk.queue(hub.group, false)).isNull()
        assertThat(hub.now.queue).isFalse()
        until { !a.now.queue }
        // The other switch is not touched by it.
        assertThat(hub.now.mayAsk && a.now.mayAsk).isTrue()
        assertThat(hers.queue(a.group, true)).isEqualTo(GroupProblem.OVER)
        assertThat(a.now.queue).isFalse()
        hub.disk.full = true
        assertThat(desk.queue(hub.group, true)).isEqualTo(GroupProblem.NOT_SAVED)
        assertThat(hub.now.queue).isFalse()
        hub.disk.full = false
        assertThat(desk.queue(hub.group, true)).isNull()
        until { a.now.queue }
        assertThat(desk.end(hub.group)).isNull()
        assertThat(desk.queue(hub.group, false)).isEqualTo(GroupProblem.OVER)
        assertThat(desk.queue("nothing", false)).isEqualTo(GroupProblem.OVER)
    }

    @Test fun `switched off while somebody waits for another, what is whole goes out`() = test {
        val (hub, a, b) = together("Ann", "Bob")
        val desk = hub.desk().apply { start(); open() }
        val long = a.begin().apply { say("long") }
        until { hub.talking == listOf(2) }
        b.speak("short")
        until { hub.engine.notes.notes.value.any { it.whole } }
        delay(50)
        assertThat(hub.voices()).isEmpty()
        assertThat(desk.queue(hub.group, false)).isNull()
        until { a.voices() == listOf("short") }
        long.end()
        until { b.voices() == listOf("short", "long") }
    }

    // ---- joining ----

    @Test fun `why somebody cannot come in`() = test {
        val hub = host()
        val (a, desk) = open("Ann")
        val way = hub.way()
        assertThat(desk.join(way, " ").problem).isEqualTo(GroupProblem.NO_OWN_NAME)
        assertThat(desk.join(Invite.parse(way.encode())!!, "Ann").problem).isEqualTo(GroupProblem.OF_CONTACT)
        a.phone.clock += DAY + 1_000
        assertThat(desk.join(way, "Ann").problem).isEqualTo(GroupProblem.EXPIRED)
        a.phone.clock -= DAY + 1_000
        a.disk.full = true
        assertThat(desk.join(way, "Ann").problem).isEqualTo(GroupProblem.NOT_SAVED)
        a.disk.full = false
        assertThat(desk.inBy(way)).isNull()
        a.group = desk.join(way, "Ann").groupId!!
        until { a.there }
        assertThat(desk.join(way, "Ann").problem).isEqualTo(GroupProblem.ALREADY_IN)
        // By another link it would be a second person, which the screen can ask about.
        assertThat(desk.inBy(hub.way())!!.id).isEqualTo(a.group)
        assertThat(desk.inBy(host("Eve").way())).isNull()
        val desk2 = hub.desk().apply { start(); open() }
        assertThat(desk2.join(hub.way(), "Sam").problem).isEqualTo(GroupProblem.OWN)
        assertThat(desk.leave(a.group, delete = false)).isNull()
        assertThat(desk.inBy(hub.way())).isNull()
        assertThat(desk.join(way, "Ann").problem).isEqualTo(GroupProblem.ALREADY_USED)
        a.phone.clock += DAY + 1_000
        // It was used, which says more than that it is old.
        assertThat(desk.join(way, "Ann").problem).isEqualTo(GroupProblem.ALREADY_USED)
    }

    @Test fun `ten groups and no more`() = test {
        val (a, desk) = open("Ann")
        desk.stop()
        fun way(n: Int) = Invite(Base32.encode(ByteArray(35) { n.toByte() }) + ".onion", ByteArray(32) { n.toByte() }, a.phone.clock + HOUR, forGroup = true)
        repeat(GroupBook.MOST_JOINED) { assertThat(desk.join(way(it), "Ann").problem).isNull() }
        assertThat(desk.join(way(77), "Ann").problem).isEqualTo(GroupProblem.TOO_MANY)
        // Why it is of no use in any case is said first.
        assertThat(desk.join(way(1), "Ann").problem).isEqualTo(GroupProblem.ALREADY_IN)
    }

    @Test fun `a link to a group makes nobody a contact, and one of a contact leads into no group`() = test {
        val way = host().way()
        val contact = Phone().also { it.engine.start() }
        val result = contact.engine.join(way, "Sam")
        assertThat(result.problem).isEqualTo(WalkieEngine.JoinProblem.OF_GROUP)
        assertThat(result.contactId).isNull()
        assertThat(contact.engine.contacts.value).isEmpty()
        assertThat(contact.net.dials).isEqualTo(0)
    }

    @Test fun `either kind of link is found in what was pasted, and told apart`() {
        val group = Invite(Base32.encode(ByteArray(35) { 1 }) + ".onion", ByteArray(32) { 2 }, 1_800_000_000_000)
        val contact = Invite(Base32.encode(ByteArray(35) { 3 }) + ".onion", ByteArray(32) { 4 }, 1_800_000_000_000)
        val (g, c) = group.encodeForGroup() to contact.encode()
        assertThat(Invite.any("Come in: $g !")!!.let { it.forGroup to it.address }).isEqualTo(true to group.address)
        assertThat(Invite.any("Call me: $c !")!!.let { it.forGroup to it.address }).isEqualTo(false to contact.address)
        // The first that is whole.
        assertThat(Invite.any("$g $c")!!.forGroup).isTrue()
        assertThat(Invite.any("$c $g")!!.forGroup).isFalse()
        assertThat(Invite.any("${g.dropLast(9)} $c")!!.forGroup).isFalse()
        assertThat(Invite.any("${c.dropLast(9)} $g")!!.forGroup).isTrue()
        for (bad in listOf("", "hello", g.dropLast(9), c.dropLast(9), g.dropLast(2), "beeswax://group/", "beeswax://join/")) assertThat(Invite.any(bad)).isNull()
        assertThat(Invite.parse(g)).isNull()
        assertThat(Invite.parseForGroup(c)).isNull()
    }

    // ---- a link for somebody ----

    @Test fun `the first link waits for the network and the next does without`() = test {
        val hub = Somebody("Sam")
        var there = false
        val desk = hub.desk(network = { there })
        desk.open()
        hub.group = desk.make("Hiking", "Sam").groupId!!
        // Turned off, and there is none.
        assertThat(desk.oneTime(hub.group).problem).isEqualTo(GroupProblem.NO_NETWORK)
        there = true
        val waiting = scope.async { desk.oneTime(hub.group) }
        delay(50)
        desk.start()
        val door = waiting.await()
        assertThat(door.problem).isNull()
        assertThat(Invite.any(door.way!!.link)!!.forGroup).isTrue()
        desk.stop(); there = false
        assertThat(desk.oneTime(hub.group).problem).isNull()
        assertThat(groupStates(hub.book.records.value, hub.engine.contacts.value, emptyMap()).single().group!!.waysIn).hasSize(2)
    }

    @Test fun `asked twice there is one link, also if the first to ask has gone`() = test {
        val hub = Somebody("Sam")
        val desk = hub.desk()
        desk.open()
        hub.group = desk.make("Hiking", "Sam").groupId!!
        assertThat(desk.making.value).isEmpty()
        // Turned off there is no address yet, and it waits.
        val page = scope.launch { desk.oneTime(hub.group) }
        until { desk.making.value == setOf(hub.group) }
        page.cancel(); page.join()
        assertThat(desk.making.value).containsExactly(hub.group)
        val again = List(2) { scope.async { desk.oneTime(hub.group) } }
        delay(50)
        desk.start()
        val doors = again.map { it.await() }
        assertThat(doors.map { it.problem }).containsExactly(null, null)
        assertThat(doors.map { it.way!!.number }.distinct()).hasSize(1)
        assertThat(hub.book.records.value.links).hasSize(1)
        until { desk.making.value.isEmpty() }
        // And the next one is another.
        assertThat(desk.oneTime(hub.group).way!!.number).isNotEqualTo(doors.first().way!!.number)
    }

    @Test fun `whether a link can be used is known also while something is being saved`() = test {
        val way = host().way()
        val saving = java.util.concurrent.CountDownLatch(1); val saved = java.util.concurrent.CountDownLatch(1)
        val book = GroupBook(object : GroupStore {
            override fun load() = GroupRecords()
            override fun save(records: GroupRecords) { saving.countDown(); saved.await() }
        }) { phones.last().clock }.apply { load() }
        val busy = scope.launch { book.callMe("Ann") }
        try {
            saving.await()
            val asked = scope.async { book.refuses(way) to book.refuses(Invite(way.address, way.secret, 1, forGroup = true)) }
            until { asked.isCompleted }
            assertThat(asked.await()).isEqualTo(null to GroupProblem.EXPIRED)
        } finally {
            saved.countDown()
        }
        busy.join()
        assertThat(book.records.value.me).isEqualTo("Ann")
    }

    @Test fun `nobody waits for an address without end`() = test {
        val (_, desk) = Somebody("Sam").let { it to it.desk(addressWithinMs = 100) }
        desk.open()
        val id = desk.make("Hiking", "Sam").groupId!!
        assertThat(desk.oneTime(id).problem).isEqualTo(GroupProblem.NO_NETWORK)
    }

    @Test fun `no link where there is no place, no room and no group`() = test {
        val (hub, desk) = open("Sam")
        hub.group = desk.make("Hiking", "Sam").groupId!!
        assertThat(desk.oneTime(hub.group).problem).isNull()
        hub.disk.full = true
        assertThat(desk.oneTime(hub.group).problem).isEqualTo(GroupProblem.NOT_SAVED)
        hub.disk.full = false
        repeat(8) { assertThat(desk.oneTime(hub.group).problem).isNull() }
        assertThat(desk.oneTime(hub.group).let { it.way to it.problem }).isEqualTo(null to GroupProblem.FULL)
        assertThat(desk.takeBack(hub.group, 2)).isNull()
        assertThat(desk.takeBack(hub.group, 2)).isEqualTo(GroupProblem.OVER)
        assertThat(desk.oneTime(hub.group).problem).isNull()
        assertThat(desk.end(hub.group)).isNull()
        assertThat(desk.oneTime(hub.group).problem).isEqualTo(GroupProblem.OVER)
    }

    // ---- the rest ----

    @Test fun `endings, and what makes no sense`() = test {
        val (hub, a) = together("Ann", "Bob")
        val mine = hub.desk().apply { start(); open() }; val theirs = a.desk().apply { start(); open() }
        assertThat(mine.leave(hub.group, delete = true)).isEqualTo(GroupProblem.OVER)
        assertThat(theirs.end(a.group)).isEqualTo(GroupProblem.OVER)
        assertThat(theirs.remove(a.group, 3, wipe = true)).isEqualTo(GroupProblem.OVER)
        assertThat(mine.forget(hub.group)).isEqualTo(GroupProblem.GOES_ON)
        hub.disk.full = true
        assertThat(mine.remove(hub.group, 2, wipe = false)).isEqualTo(GroupProblem.NOT_SAVED)
        assertThat(mine.mute(hub.group, true)).isEqualTo(GroupProblem.NOT_SAVED)
        assertThat(mine.quality(hub.group, Quality.HIGH)).isEqualTo(GroupProblem.NOT_SAVED)
        assertThat(mine.end(hub.group)).isEqualTo(GroupProblem.NOT_SAVED)
        assertThat(hub.now.state).isEqualTo(GroupRecord.State.IN)
        hub.disk.full = false
        assertThat(mine.mute(hub.group, true)).isNull()
        assertThat(hub.now.muted).isTrue()
        assertThat(mine.quality(hub.group, Quality.HIGH)).isNull()
        assertThat(hub.now.quality).isEqualTo(Quality.HIGH)
        assertThat(mine.remove(hub.group, 2, wipe = false)).isNull()
        assertThat(mine.remove(hub.group, 2, wipe = true)).isEqualTo(GroupProblem.OVER)
        until { a.now.state == GroupRecord.State.OUT }
        assertThat(theirs.leave(a.group, delete = false)).isEqualTo(GroupProblem.OVER)
        assertThat(theirs.forget(a.group)).isNull()
        assertThat(theirs.group(a.group)).isNull()
        assertThat(mine.end(hub.group)).isNull()
        assertThat(mine.forget(hub.group)).isNull()
    }

    @Test fun `what is sent, and why not`() = test {
        val (hub, a) = together("Ann")
        val desk = a.desk().apply { start(); open() }
        val at = a.phone.clock
        assertThat(desk.send(a.group, Kind.TEXT, "hello".toByteArray(), 0, at)).isNull()
        assertThat(desk.send(a.group, Kind.FILE, ByteArray(GROUP_FILE_MOST + 1), 0, at, "a.pdf")).isEqualTo(SendProblem.TOO_LARGE)
        a.notes.full = true
        assertThat(desk.send(a.group, Kind.TEXT, "lost".toByteArray(), 0, at)).isEqualTo(SendProblem.NOT_SAVED)
        a.notes.full = false
        until { hub.texts() == listOf("hello") }
        assertThat(desk.leave(a.group, delete = false)).isNull()
        assertThat(desk.send(a.group, Kind.TEXT, "too late".toByteArray(), 0, at)).isEqualTo(SendProblem.OVER)
        assertThat(desk.send("nobody", Kind.TEXT, "to nobody".toByteArray(), 0, at)).isEqualTo(SendProblem.OVER)
    }

    @Test fun `it is done also if whoever asked has gone`() = test {
        val (hub, a) = together("Ann")
        val desk = a.desk().apply { start(); open() }
        // The thread everything happens on is busy when the screen goes.
        val busy = scope.launch { a.engine.onThread { Thread.sleep(200) } }
        delay(50)
        val screen = scope.launch { desk.leave(a.group, delete = true) }
        delay(50)
        screen.cancel(); screen.join(); busy.join()
        until { desk.group(a.group) == null }
        until { hub.now.present.size == 1 }
    }

    private companion object { const val DAY = 24 * HOUR }
}
