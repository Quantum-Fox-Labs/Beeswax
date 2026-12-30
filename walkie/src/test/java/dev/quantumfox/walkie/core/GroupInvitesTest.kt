package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.After
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Contacts who ask each other into groups: whole phones, each with a line to the other beside those of the groups. */
class GroupInvitesTest : GroupPhonesTest() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun over() = scope.cancel()

    /** A phone as the app has it. Its two engines each have a network, so that one can be without while the other is not. */
    private inner class Whole(val name: String, disk: Disk = Disk(), notes: MemoryNotes = MemoryNotes(), val people: MemoryStore = MemoryStore(), private val said: MemoryNotes = MemoryNotes()) {
        val one = Somebody(name, disk, notes)
        private val line = Phone(store = people, notes = said, made = { p ->
            WalkieEngine(p.net, people, said, p.ear, p.faces, { one.phone.clock }, one.phone::elapsed, 1_000, 1_000_000, { Backoff(20, 100) }, aside = one.hall, log = { p.logged += it })
        })
        val pairs = line.engine.also { one.hall.pairs = it }
        val pairNet get() = line.net
        val groupNet get() = one.phone.net
        val desk = GroupDesk(one.book, one.hall, one.engine, scope, { true }, { Backoff(5, 10) }, 10_000, { one.phone.logged += it })
        val rung = AtomicInteger()
        private val following = scope.launch { desk.invited.collect { rung.incrementAndGet() } }

        val records get() = one.disk.saved
        val contacts get() = pairs.contacts.value
        /** What the other is called here. */
        fun contact(other: String) = contacts.single { it.contact.name == other }.contact.id
        fun asked(group: String = one.group) = askedInto(group, one.book.records.value, contacts).map { "${it.name} ${it.how}" }
        fun token(other: String, group: String = one.group) = askedInto(group, one.book.records.value, contacts).single { it.name == other }.token
        val rows get() = invitesHere(one.book.records.value, contacts)
        val row get() = rows.single()
        fun can(group: String = one.group) = askable(group, one.book.records.value, contacts).associate { it.name to it.why }
        val groups get() = groupStates(one.book.records.value, one.engine.contacts.value, one.hall.now.value).map { it.group!! }

        suspend fun on() = apply {
            pairs.start(); desk.start(); desk.open()
            scope.launch { desk.follow(pairs.contacts) }
        }
        suspend fun off() { desk.stop(); pairs.stop(); following.cancel() }
        /** The same phone, turned off and on, with what was on its disk when it [died] or is now. */
        fun again(died: GroupRecords? = null) =
            Whole(name, died?.let { Disk(it) } ?: Disk(one.disk.saved), one.notes, people, said).also { it.one.phone.clock = one.phone.clock; it.one.phone.ahead = one.phone.ahead; it.one.group = one.group }
        suspend fun hosts(name: String = "Hiking") = desk.make(name, this.name).groupId!!.also { one.group = it }
        suspend fun joins(token: String = row.token) = desk.join(token, name)
        /** Knows its group once there is one, and is in it. */
        suspend fun isIn(name: String = "Hiking") {
            until { records.groups.any { it.name == name && it.state == GroupRecord.State.IN && !it.waiting } }
            one.group = records.groups.single { it.name == name && it.state == GroupRecord.State.IN }.id
            until { one.there }
        }
    }

    private suspend fun Whole.knows(other: Whole) {
        val id = pairs.invite(other.name)
        val way = Invite.parse(contacts.first { it.contact.id == id }.contact.invite.encode())!!
        until { directory[way.address] != null }
        assertThat(other.pairs.join(way, name).problem).isNull()
        until { other.contacts.any { it.contact.id == other.contact(name) && it.contact.oldKey == null && it.knowsGroups == true } && contacts.any { it.contact.id == id && it.knowsGroups == true } }
    }
    private suspend fun two(): Pair<Whole, Whole> { val s = Whole("Sam").on(); val a = Whole("Ann").on(); s.knows(a); s.hosts(); return s to a }
    private suspend fun Whole.asks(other: Whole) {
        val had = other.rows.size
        assertThat(desk.invite(one.group, listOf(contact(other.name)))).isNull()
        until { other.rows.size == had + 1 && "${other.name} WAITING" in asked() }
    }
    private suspend fun Whole.there(other: Whole) = until { contacts.any { it.contact.name == other.name && it.knowsGroups == true } && other.contacts.any { it.contact.name == name && it.knowsGroups == true } }
    private suspend fun talks(vararg all: Whole) {
        val n = all[0].one.texts().size
        for ((i, one) in all.withIndex()) { one.one.type("by ${one.name} $n"); until { all.all { it.one.texts().size == n + i + 1 } } }
        assertThat(all.map { it.one.texts() }.distinct()).hasSize(1)
    }
    private fun long(ms: Long = 60_000, block: suspend () -> Unit) = runBlocking { withTimeout(ms) { block() } }

    // ---- the whole way ----

    @Test fun `asked in, left alone, joined later`() = test {
        val (s, a) = two()
        val addresses = directory.size
        assertThat(s.can()).containsExactly("Ann", null)
        s.asks(a)
        assertThat(s.can()).containsExactly("Ann", Askable.Why.ASKED)
        a.row.let { assertThat(listOf(it.from, it.groupName, it.how, it.counts, it.open, it.over)).containsExactly("Sam", "Hiking", InviteHere.How.OPEN, true, true, false).inOrder() }
        until { a.rung.get() == 1 }
        // Whoever never answers costs nothing: no address, no line, no place, no number.
        delay(60); s.one.tidied(); a.one.tidied()
        assertThat(directory).hasSize(addresses)
        assertThat(a.groupNet.dials).isEqualTo(0)
        assertThat(a.records.let { it.links + it.groups }).isEmpty()
        assertThat(s.records.links).isEmpty()
        assertThat(s.records.group(s.one.group)!!.let { it.address.isEmpty() && it.nextNumber == 2 && it.people.size == 1 }).isTrue()
        assertThat(s.groups.single().places).isEqualTo(9)

        a.desk.invitesSeen(listOf(a.row.token))
        assertThat(a.row.counts).isFalse()
        assertThat(a.joins()).isNull()
        a.isIn()
        until { s.one.now.present.map { it.name } == listOf("Sam", "Ann") }
        assertThat(a.rows).isEmpty()
        assertThat(a.records.invitesIn).isEmpty()
        assertThat(s.asked()).isEmpty()
        assertThat(s.can()).containsExactly("Ann", Askable.Why.IN)
        assertThat(s.groups.single().waysIn).isEmpty()
        assertThat(a.desk.myName).isEqualTo("Ann")
        talks(s, a)
        assertThat(a.rung.get()).isEqualTo(1)
        // Nor can whoever is in be asked again.
        assertThat(s.desk.invite(s.one.group, listOf(s.contact("Ann")))).isNull()
        assertThat(s.asked()).isEmpty()
        s.desk.remove(s.one.group, 2, wipe = false)
        assertThat(s.can()).containsExactly("Ann", null)
    }

    @Test fun `each of the two is away at every step`() = long {
        var s = Whole("Sam").on(); var a = Whole("Ann").on(); s.knows(a); s.hosts()
        a.off()
        assertThat(s.desk.invite(s.one.group, listOf(s.contact("Ann")))).isNull()
        assertThat(s.asked()).containsExactly("Ann NOT_TOLD")
        s.off(); s = s.again().on()
        assertThat(s.asked()).containsExactly("Ann NOT_TOLD")
        a = a.again().on()
        until { a.rows.size == 1 && s.asked() == listOf("Ann WAITING") }
        s.off()
        a.off(); a = a.again().on()
        // Days go by, and nothing opens by itself. What was there before is no news.
        a.one.phone.clock += 40 * 24 * HOUR; a.one.tidied()
        assertThat(a.rung.get()).isEqualTo(0)
        assertThat(a.row.how).isEqualTo(InviteHere.How.OPEN)
        assertThat(a.joins()).isNull()
        assertThat(a.row.how).isEqualTo(InviteHere.How.JOINING)
        // Pressed twice, it is the same.
        assertThat(a.joins()).isNull()
        a.one.phone.clock -= 40 * 24 * HOUR
        a.off(); a = a.again().on()
        assertThat(a.row.how).isEqualTo(InviteHere.How.JOINING)
        s = s.again().on()
        a.isIn(); talks(s, a)
    }

    @Test fun `no is heard, put away, and not for ever`() = test {
        val (s, a) = two()
        s.asks(a)
        val first = s.token("Ann")
        assertThat(a.desk.decline(first)).isNull()
        assertThat(a.rows).isEmpty()
        until { s.asked() == listOf("Ann DECLINED") && a.records.invitesIn.isEmpty() }
        assertThat(a.desk.decline(first)).isEqualTo(GroupProblem.OVER)
        assertThat(s.can()).containsExactly("Ann", null)
        s.asks(a)
        assertThat(s.token("Ann")).isNotEqualTo(first)
        a.desk.decline(a.row.token)
        until { s.asked() == listOf("Ann DECLINED") }
        // Put away.
        assertThat(s.desk.takeBack(s.token("Ann"))).isNull()
        assertThat(s.records.invitesOut).isEmpty()
        // With Sam away it waits.
        s.asks(a); s.off()
        a.desk.decline(a.row.token)
        assertThat(a.rows).isEmpty()
        val again = s.again().on()
        until { again.asked() == listOf("Ann DECLINED") && a.records.invitesIn.isEmpty() }
    }

    @Test fun `taken back at every step`() = long {
        val (s, a) = two()
        s.asks(a)
        assertThat(s.desk.takeBack(s.token("Ann"))).isNull()
        assertThat(s.asked()).isEmpty()
        until { a.rows.isEmpty() && s.records.invitesOut.isEmpty() }

        // Before they have heard of it, and before they have heard that it is taken back.
        a.pairNet.online.value = null; a.pairNet.cutEverything()
        until { s.contacts.single().status != LinkStatus.CONNECTED }
        s.desk.invite(s.one.group, listOf(s.contact("Ann"))); s.desk.takeBack(s.token("Ann"))
        s.desk.invite(s.one.group, listOf(s.contact("Ann")))
        assertThat(s.asked()).containsExactly("Ann NOT_TOLD")
        a.pairNet.online.value = 2
        until { a.rows.size == 1 && s.records.invitesOut.size == 1 && s.asked() == listOf("Ann WAITING") }

        // Join was pressed, and Sam cannot be told.
        a.pairNet.online.value = null; a.pairNet.cutEverything()
        until { s.contacts.single().status != LinkStatus.CONNECTED }
        a.joins(); s.desk.takeBack(s.token("Ann"))
        a.pairNet.online.value = 3
        until { a.row.how == InviteHere.How.TAKEN_BACK }
        assertThat(a.row.counts && a.row.over && !a.row.open).isTrue()
        until { s.records.invitesOut.isEmpty() }
        assertThat(a.joins()).isEqualTo(GroupProblem.OVER)
        assertThat(a.desk.decline(a.row.token)).isNull()
        assertThat(a.records.invitesIn).isEmpty()

        // They were on their way in.
        a.groupNet.online.value = null
        s.asks(a); a.joins()
        until { a.records.groups.size == 1 && s.asked() == listOf("Ann COMING") }
        assertThat(a.rows).isEmpty()
        a.groups.single().let { assertThat(it.invited && it.standing == Standing.NO_NETWORK && it.record.name == "Hiking").isTrue() }
        assertThat(s.groups.single().let { it.waysIn.isEmpty() && it.places == 8 }).isTrue()
        s.desk.takeBack(s.token("Ann"))
        until { a.records.let { it.groups.isEmpty() && it.links.isEmpty() } && a.row.how == InviteHere.How.TAKEN_BACK }
        assertThat(s.groups.single().places).isEqualTo(9)
        assertThat(s.records.links).isEmpty()
        assertThat(s.desk.takeBack("nothing")).isEqualTo(GroupProblem.OVER)
    }

    @Test fun `no after yes, as long as they are not in`() = test {
        val (s, a) = two()
        a.groupNet.online.value = null
        s.asks(a); a.joins()
        until { a.records.groups.size == 1 }
        val token = a.records.invitesIn.single().token
        assertThat(a.desk.decline(token)).isEqualTo(GroupProblem.OVER)
        assertThat(a.desk.leave(a.records.groups.single().id, delete = false)).isNull()
        until { s.asked() == listOf("Ann DECLINED") && a.records.invitesIn.isEmpty() }
        assertThat(s.groups.single().places).isEqualTo(9)
        assertThat(s.records.links).isEmpty()
        assertThat(a.records.groups).isEmpty()
        // Before there is a way in.
        a.pairNet.online.value = null; a.pairNet.cutEverything()
        a.pairNet.online.value = 2
        s.there(a); s.asks(a)
        a.pairNet.online.value = null; a.pairNet.cutEverything()
        a.joins(); a.desk.decline(a.row.token)
        a.pairNet.online.value = 3
        until { s.asked() == listOf("Ann DECLINED") && a.records.invitesIn.isEmpty() }
    }

    // ---- dying, and lines that go ----

    /** [dying] dies, or with [cut] only its lines go, as it writes something down for the [at]th time. False if it never came to that. */
    private suspend fun through(dying: Int, at: Int, cut: Boolean): Boolean {
        val all = mutableListOf(Whole("Sam").on(), Whole("Ann").on())
        all[0].knows(all[1])
        var left = at
        var died: GroupRecords? = null
        var happened = false
        fun watch(w: Whole) { w.one.disk.wrote = { now -> synchronized(this) {
            if (died == null && !happened && --left == 0) {
                happened = true
                if (!cut) { w.one.disk.full = true; died = now; w.groupNet.online.value = null; w.pairNet.online.value = null }
                w.groupNet.cutEverything(); w.pairNet.cutEverything(); all[1 - dying].let { it.groupNet.cutEverything(); it.pairNet.cutEverything() }
            }
        } } }
        watch(all[dying])
        suspend fun reach(what: () -> Boolean) {
            val there = withTimeoutOrNull(10_000) {
                while (true) {
                    until { died != null || what() }
                    val from = died ?: break
                    all[dying].off()
                    all[dying] = all[dying].again(from).also { died = null }
                    if (all[dying].one.group.isEmpty()) from.groups.firstOrNull { it.hosting }?.let { all[dying].one.group = it.id }
                    all[dying].on()
                }
            }
            if (there == null) throw AssertionError("$dying at $at, cut=$cut: ${all.map { w -> "${w.asked()} ${w.rows} ${w.records.invitesOut} ${w.records.invitesIn} ${w.records.groups} ${w.records.links.map { it.parting to it.met }}" }}")
        }
        val (s, a) = 0 to 1
        // As somebody would who sees that it has not happened.
        while (all[s].records.groups.isEmpty()) { all[s].desk.make("Hiking", "Sam").groupId?.let { all[s].one.group = it }; reach { true } }
        while (all[s].records.invitesOut.isEmpty()) { all[s].desk.invite(all[s].one.group, listOf(all[s].contact("Ann"))); reach { true } }
        reach { all[a].rows.isNotEmpty() }
        while (all[a].records.invitesIn.any { it.state == InviteIn.State.HERE }) { all[a].joins(); reach { true } }
        reach { all[a].records.groups.any { !it.waiting } && all[s].records.groups.single().present.size == 2 && all[a].one.engine.contacts.value.any { it.status == LinkStatus.CONNECTED } && all[a].one.engine.begun(all[a].records.groups.single().id) }
        val at2 = "$dying at $at, cut=$cut"
        assertWithMessage(at2).that(all[a].records.let { it.groups.size == 1 && it.links.size == 1 && it.invitesIn.isEmpty() }).isTrue()
        assertWithMessage(at2).that(all[s].records.let { it.links.size == 1 && it.groups.single().people.size == 2 && it.invitesOut.single().state == InviteOut.State.DONE }).isTrue()
        all[a].one.group = all[a].records.groups.single().id
        talks(all[s], all[a])
        all.forEach { it.off() }
        directory.clear()
        return happened
    }
    private fun everywhere(dying: Int, cut: Boolean, least: Int) = long(150_000) {
        var at = 1
        while (through(dying, at, cut)) at++
        assertThat(at).isGreaterThan(least)
    }
    @Test fun `the host's phone dies after each thing it writes down`() = everywhere(0, cut = false, least = 6)
    @Test fun `the other phone dies after each thing it writes down`() = everywhere(1, cut = false, least = 4)
    @Test fun `every line goes after each thing the host's phone writes down`() = everywhere(0, cut = true, least = 6)
    @Test fun `every line goes after each thing the other phone writes down`() = everywhere(1, cut = true, least = 4)

    @Test fun `a phone that is full answers nothing, and is asked again`() = test {
        val (s, a) = two()
        a.one.disk.full = true
        s.desk.invite(s.one.group, listOf(s.contact("Ann")))
        until { a.one.phone.logged.any { "Invite: not saved" in it } }
        assertThat(a.rows).isEmpty(); assertThat(s.asked()).containsExactly("Ann NOT_TOLD")
        a.one.disk.full = false
        s.one.tidied(); assertThat(a.rows).isEmpty()
        // The line stays all the while.
        s.one.later(6 * 60_000)
        until { a.rows.size == 1 && s.asked() == listOf("Ann WAITING") }
        a.one.disk.full = true
        assertThat(a.joins()).isEqualTo(GroupProblem.NOT_SAVED)
        assertThat(a.row.how).isEqualTo(InviteHere.How.OPEN)
        assertThat(a.desk.decline(a.row.token)).isEqualTo(GroupProblem.NOT_SAVED)
        a.one.disk.full = false; s.one.disk.full = true
        a.joins()
        until { s.one.phone.logged.any { "Invite: " in it } }
        assertThat(s.records.links).isEmpty()
        s.one.disk.full = false
        s.one.tidied(); a.one.later(6 * 60_000)
        a.isIn()
        assertThat(s.records.links).hasSize(1)
    }

    @Test fun `no address can be had yet, and they wait for it`() = test {
        val (s, a) = two()
        s.asks(a)
        s.groupNet.failing.set(1)
        a.joins()
        until { s.one.phone.logged.any { "Invite: no address" in it } }
        assertThat(a.row.how).isEqualTo(InviteHere.How.JOINING)
        s.one.tidied()
        a.isIn()
    }

    // ---- how it can end ----

    @Test fun `a contact who is removed takes what is open along, and nobody out of a group`() = long {
        val (s, a) = two()
        s.asks(a); a.joins(); a.isIn()
        s.hosts("Fishing"); s.asks(a)
        s.hosts("Chess"); s.desk.invite(s.one.group, listOf(s.contact("Ann")))
        a.hosts("Cooking"); a.asks(s)
        until { a.rows.size == 2 && s.rows.size == 1 }
        // On its way in, and not used.
        a.groupNet.online.value = null; a.groupNet.cutEverything()
        a.joins(a.rows.single { it.groupName == "Chess" }.token)
        until { a.records.groups.size == 3 }
        s.pairs.burn(s.contact("Ann"))
        until { s.records.let { it.invitesIn.isEmpty() && it.invitesOut.isEmpty() && it.links.size == 1 } }
        until { a.records.let { it.invitesIn.isEmpty() && it.invitesOut.isEmpty() && it.links.size == 1 } }
        assertThat(a.rows).isEmpty()
        assertThat(a.records.groups.map { it.name }).containsExactly("Hiking", "Cooking")
        a.groupNet.online.value = 2
        s.one.group = s.records.groups.single { it.name == "Hiking" }.id
        a.isIn("Hiking"); talks(s, a)
    }

    @Test fun `a contact who was removed while the app was off`() = test {
        val (s, a) = two()
        s.asks(a); s.off()
        s.people.saved = emptyList()
        val again = s.again().on()
        until { again.records.invitesOut.isEmpty() }
        assertThat(a.rows).hasSize(1)
    }

    @Test fun `ended before an answer, and after it`() = test {
        val (s, a) = two()
        s.asks(a)
        s.desk.end(s.one.group)
        until { a.records.invitesIn.isEmpty() && s.records.invitesOut.isEmpty() }
        s.hosts("Fishing"); s.asks(a)
        a.pairNet.online.value = null; a.pairNet.cutEverything()
        until { s.contacts.single().status != LinkStatus.CONNECTED }
        a.joins(); s.desk.end(s.one.group); s.desk.forget(s.one.group)
        a.pairNet.online.value = 2
        until { a.row.how == InviteHere.How.TAKEN_BACK && s.records.invitesOut.isEmpty() }
        assertThat(s.desk.invite(s.one.group, listOf(s.contact("Ann")))).isEqualTo(GroupProblem.OVER)
        // Nobody knows of it any more, as on a phone that was put back.
        s.hosts("Chess"); s.asks(a)
        s.one.book.contactGone(s.contact("Ann"))
        val token = a.rows.single { it.groupName == "Chess" }.token
        a.joins(token)
        until { a.rows.single { it.groupName == "Chess" }.how == InviteHere.How.CLOSED }
        a.rows.forEach { assertThat(a.desk.decline(it.token)).isNull() }
        assertThat(a.records.invitesIn).isEmpty()
    }

    @Test fun `full just now, and later there is a place`() = test {
        val (s, a) = two()
        s.asks(a)
        repeat(9) { assertThat(s.desk.oneTime(s.one.group).problem).isNull() }
        // More can be asked than there are places.
        assertThat(s.groups.single().places).isEqualTo(0)
        a.desk.invitesSeen(listOf(a.row.token))
        a.joins()
        until { a.row.how == InviteHere.How.FULL }
        assertThat(a.row.open && a.row.counts).isTrue()
        assertThat(s.asked()).containsExactly("Ann WAITING")
        // It is not asked for again before somebody presses Join.
        s.desk.takeBack(s.one.group, 2)
        a.one.later(10 * 60_000); s.one.later(10 * 60_000)
        assertThat(a.row.how).isEqualTo(InviteHere.How.FULL)
        a.joins(); a.isIn()
        assertThat(s.one.now.present).hasSize(2)
    }

    @Test fun `removed and asked again, while the old link still waits to say so`() = long {
        val (s, a) = two()
        s.asks(a); a.joins(); a.isIn(); talks(s, a)
        val old = a.one.group
        a.groupNet.online.value = null; a.groupNet.cutEverything()
        until { s.groups.single().there.isEmpty() }
        s.desk.remove(s.one.group, 2, wipe = false)
        s.asks(a); a.joins()
        // As far as Ann's phone knows it is in there, so it has to ask, and cannot.
        until { s.asked() == listOf("Ann COMING") }
        delay(50)
        assertThat(a.records.groups).hasSize(1)
        assertThat(a.row.how).isEqualTo(InviteHere.How.JOINING)
        a.groupNet.online.value = 2
        until { a.records.group(old)?.state == GroupRecord.State.OUT }
        a.isIn()
        assertThat(a.one.group).isNotEqualTo(old)
        assertThat(s.one.now.present.map { it.number }).containsExactly(1, 3)
        // What was said there before is in the old one only.
        s.one.type("welcome back")
        until { a.one.texts() == listOf("welcome back") }
    }

    @Test fun `in by a link as well`() = test {
        val (s, a) = two()
        s.asks(a)
        a.one.group = a.desk.join(s.one.way(), "Ann").groupId!!
        until { a.one.there }
        a.joins()
        until { a.row.how == InviteHere.How.ALREADY_IN && s.records.invitesOut.isEmpty() }
        assertThat(a.row.let { it.over && it.counts }).isTrue()
        assertThat(a.records.groups).hasSize(1)
        until { s.one.now.people.map { it.name } == listOf("Sam", "Ann") }
        assertThat(s.records.links).hasSize(1)
        a.desk.decline(a.row.token)
        until { a.records.invitesIn.isEmpty() }
        talks(s, a)
    }

    @Test fun `nobody is told that somebody is in there incognito`() = test {
        val (s, a) = two()
        s.asks(a)
        a.one.group = a.one.hall.joinWith(s.one.way(), "Owl", incognito = true)!!
        until { a.one.there }
        a.joins()
        until { a.row.how == InviteHere.How.ALREADY_IN }
        a.pairNet.cutEverything(); s.there(a); a.one.tidied(); delay(50)
        assertThat(s.asked()).containsExactly("Ann COMING")
        assertThat(a.desk.decline(a.row.token)).isNull()
        until { s.asked() == listOf("Ann DECLINED") && a.records.invitesIn.isEmpty() }
        assertThat(s.one.now.present.map { it.name }).containsExactly("Sam", "Owl")
    }

    @Test fun `a link that waits for its host, and an invite`() = test {
        val (s, a) = two()
        s.asks(a)
        a.groupNet.online.value = null
        val way = s.one.way()
        a.one.group = a.desk.join(way, "Ann").groupId!!
        a.joins()
        until { s.asked() == listOf("Ann COMING") }
        a.groupNet.online.value = 2
        until { a.one.there && a.row.how == InviteHere.How.ALREADY_IN }
        until { s.one.now.people.size == 2 && s.records.links.size == 1 }
        assertThat(a.records.groups).hasSize(1)
    }

    @Test fun `the way in lapses before it is used, and another comes by itself`() = long {
        val (s, a) = two()
        a.groupNet.online.value = null
        s.asks(a); a.joins()
        until { a.records.groups.size == 1 }
        val first = a.records.links.single()
        for (w in listOf(s, a)) w.one.phone.clock += 24 * HOUR + 1
        s.one.tidied()
        assertThat(s.asked()).containsExactly("Ann WAITING")
        assertThat(s.groups.single().places).isEqualTo(9)
        a.pairNet.online.value = null; a.pairNet.cutEverything()
        a.one.tidied()
        assertThat(a.records.groups).isEmpty()
        assertThat(a.row.how).isEqualTo(InviteHere.How.LAPSED)
        a.pairNet.online.value = 2
        until { a.records.groups.size == 1 }
        assertThat(a.records.links.single().key.contentEquals(first.key)).isFalse()
        a.groupNet.online.value = 2
        a.isIn(); talks(s, a)
        assertThat(s.records.links).hasSize(1)
    }

    @Test fun `the host has given the way in up, and the other phone has not`() = test {
        val (s, a) = two()
        a.groupNet.online.value = null
        s.asks(a); a.joins()
        until { a.records.groups.size == 1 }
        // By the clock of one of them.
        s.one.phone.clock += 24 * HOUR + 1; s.one.tidied()
        s.one.phone.clock -= 24 * HOUR + 1
        assertThat(s.asked()).containsExactly("Ann WAITING")
        a.groupNet.online.value = 2
        delay(100)
        assertThat(a.groups.single().standing).isEqualTo(Standing.WAITING)
        // On the next line it asks whether that still holds.
        val was = a.records.links.single()
        a.pairNet.cutEverything()
        a.isIn(); talks(s, a)
        assertThat(a.records.links.single().id).isNotEqualTo(was.id)
        assertThat(s.records.links).hasSize(1)
    }

    @Test fun `a way in that is turned down is asked for once more`() = test {
        val (s, a) = two()
        // Somebody else is in, so the address is answered.
        s.desk.oneTime(s.one.group)
        a.groupNet.online.value = null
        s.asks(a); a.joins()
        until { a.records.groups.size == 1 }
        val was = a.records.links.single()
        s.one.book.linkGone(s.records.invitesOut.single().linkId); s.one.tidied()
        a.groupNet.online.value = 2
        until { a.groups.single().standing == Standing.NOT_LET_IN }
        a.one.tidied()
        a.isIn(); talks(s, a)
        assertThat(a.records.links.single().id).isNotEqualTo(was.id)
    }

    private fun late(s: Whole, step: GroupFrames.Step = GroupFrames.Step.LET_ME_IN) = s.one.hall.frame(s.contact("Ann"), GroupFrames.Reply(s.records.invitesOut.single().token, step).frame()!!)

    @Test fun `another way in is given just as they come through the door`() = test {
        val (s, a) = two()
        // Through the door, and what they say then is not heard yet.
        s.one.disk.wrote = { now -> if (now.links.any { it.met }) s.one.disk.full = true }
        s.asks(a); a.joins()
        until { a.records.links.singleOrNull()?.let { it.met && it.oldKey == null } == true }
        a.groupNet.online.value = null; a.groupNet.cutEverything()
        s.one.disk.wrote = {}; s.one.disk.full = false
        val was = a.records.links.single()
        assertThat(a.records.groups.single().waiting).isTrue()
        // They had asked once more before that, and this comes only now.
        late(s)
        until { s.records.links.single().let { !it.met && it.number == 3 } }
        a.groupNet.online.value = 2
        // Turned down now, they ask, and take the one they get.
        until { a.one.engine.contacts.value.single().status == LinkStatus.REFUSED }
        a.one.tidied()
        until { a.records.links.singleOrNull()?.let { it.id != was.id } == true }
        a.isIn(); talks(s, a)
        assertThat(s.records.links).hasSize(1)
        assertThat(s.one.now.present.map { it.name }).containsExactly("Sam", "Ann")
    }

    /** Through the door, and Sam never heard who it was, and has given that way in up since. Ann has yet to hear so. */
    private suspend fun neverGreeted(): Pair<Whole, Whole> {
        val (s, a) = two()
        s.one.disk.wrote = { now -> if (now.links.any { it.met }) s.one.disk.full = true }
        s.asks(a); a.joins()
        until { a.records.links.singleOrNull()?.let { it.met && it.oldKey == null } == true }
        a.groupNet.online.value = null; a.groupNet.cutEverything()
        s.one.disk.wrote = {}; s.one.disk.full = false
        a.one.group = a.records.groups.single().id
        a.one.type("am I in?")
        a.pairNet.online.value = null; a.pairNet.cutEverything()
        until { s.contacts.single().status != LinkStatus.CONNECTED }
        for (w in listOf(s, a)) { w.one.phone.clock += 26 * HOUR; w.one.tidied() }
        assertThat(s.asked()).containsExactly("Ann WAITING")
        assertThat(s.records.links.single().parting).isEqualTo(Parting.REMOVED)
        assertThat(a.one.now.waiting).isTrue()
        return s to a
    }

    @Test fun `through the door, and never heard there for more than a day`() = long {
        val (s, a) = neverGreeted()
        a.groupNet.online.value = 2
        // They were never in, so it is not shown as over. It is as it was when Join was pressed.
        until { a.records.groups.isEmpty() && a.records.leftOver.isEmpty() && s.records.links.isEmpty() }
        assertThat(a.records.links).isEmpty()
        assertThat(a.one.engine.notes.notes.value).isEmpty()
        assertThat(a.row.how).isEqualTo(InviteHere.How.LAPSED)
        a.pairNet.online.value = 2
        a.isIn(); talks(s, a)
        assertThat(s.records.links).hasSize(1)
        assertThat(s.one.now.present.map { it.name }).containsExactly("Sam", "Ann")
        assertThat(a.records.groups).hasSize(1)
        assertThat(a.rows).isEmpty()
    }

    @Test fun `through the door, never heard there, and taken back since`() = long {
        val (s, a) = neverGreeted()
        assertThat(s.desk.takeBack(s.token("Ann"))).isNull()
        a.groupNet.online.value = 2
        until { a.records.groups.isEmpty() }
        assertThat(a.row.how).isEqualTo(InviteHere.How.LAPSED)
        a.pairNet.online.value = 2
        until { a.row.over && s.records.invitesOut.isEmpty() }
        assertThat(a.records.let { it.groups + it.links }).isEmpty()
        assertThat(s.records.links).isEmpty()
    }

    /** In as far as Sam knows, and the line went before Ann could hear so. She is without one until that way in has lapsed. */
    private suspend fun neverHeard(): Pair<Whole, Whole> {
        var (s, a) = two()
        s.one.disk.wrote = { now -> if (now.invitesOut.singleOrNull()?.state == InviteOut.State.DONE) for (w in listOf(s, a)) { w.groupNet.online.value = null; w.groupNet.cutEverything() } }
        s.asks(a); a.joins()
        until { s.records.invitesOut.single().state == InviteOut.State.DONE }
        s.one.disk.wrote = {}
        until { s.groups.single().there.isEmpty() }
        assertThat(a.records.groups.single().waiting).isTrue()
        a.off()
        until { s.contacts.single().status != LinkStatus.CONNECTED }
        // Nothing at all came back, not even the first ping.
        a = a.again(a.records.let { r -> r.copy(links = r.links.map { it.copy(oldKey = ByteArray(32) { 1 }) }) })
        a.pairNet.online.value = null; a.groupNet.online.value = null
        a.on()
        s.one.type("is anybody there?")
        for (w in listOf(s, a)) { w.one.phone.clock += 26 * HOUR; w.one.tidied() }
        assertThat(a.row.how).isEqualTo(InviteHere.How.LAPSED)
        assertThat(s.can()).containsExactly("Ann", Askable.Why.IN)
        assertThat(s.one.owed()).containsExactly(2)
        return s to a
    }

    @Test fun `in, but never told so for more than a day`() = long {
        val (s, a) = neverHeard()
        a.pairNet.online.value = 2
        until { s.asked() == listOf("Ann COMING") && a.records.groups.size == 1 }
        assertThat(s.one.now.present.map { it.name }).containsExactly("Sam")
        assertThat(s.one.owed()).isEmpty()
        s.groupNet.online.value = 2; a.groupNet.online.value = 2
        a.isIn()
        until { s.one.now.present.map { it.name to it.number } == listOf("Sam" to 1, "Ann" to 3) }
        assertThat(s.records.links).hasSize(1)
        assertThat(s.can()).containsExactly("Ann", Askable.Why.IN)
        s.one.type("welcome")
        until { a.one.texts() == listOf("welcome") }
    }

    @Test fun `in, but never told so, and then they decline`() = long {
        val (s, a) = neverHeard()
        assertThat(a.desk.decline(a.row.token)).isNull()
        a.pairNet.online.value = 2
        until { s.asked() == listOf("Ann DECLINED") && a.records.invitesIn.isEmpty() }
        assertThat(s.records.links).isEmpty()
        assertThat(s.one.owed()).isEmpty()
        assertThat(s.groups.single().places).isEqualTo(9)
        assertThat(s.can()).containsExactly("Ann", null)
    }

    @Test fun `asked to be let in before they were, and heard after it`() = test {
        val (s, a) = two()
        s.asks(a); a.joins(); a.isIn(); talks(s, a)
        val before = s.records to a.records
        // On the line, however long ago it was, and just after it went.
        suspend fun nothing() { late(s); s.one.engine.onThread { }; s.one.tidied(); delay(30); assertThat(s.records to a.records).isEqualTo(before) }
        nothing()
        s.one.phone.clock += 6 * 60_000
        nothing()
        s.one.phone.clock -= 6 * 60_000
        a.groupNet.online.value = null; a.groupNet.cutEverything()
        until { s.groups.single().there.isEmpty() }
        nothing()
        a.groupNet.online.value = 2
        until { a.one.there }
        talks(s, a)
        // Whoever has been put out is told that it is closed.
        s.desk.remove(s.one.group, 2, wipe = false)
        val token = s.records.invitesOut.single().token
        assertThat(s.one.book.cameBy(token, s.contact("Ann"))).isNull()
        assertThat(s.one.book.letIn(token, s.contact("Ann"))).isEqualTo(GroupBook.Door.Closed)
    }

    @Test fun `several at once, and all or none`() = test {
        val (s, a) = two()
        val b = Whole("Bob").on(); s.knows(b)
        val c = Whole("Cid").on(); s.knows(c); c.off()
        s.one.disk.full = true
        val all = listOf("Ann", "Bob", "Cid").map(s::contact)
        assertThat(s.desk.invite(s.one.group, all)).isEqualTo(GroupProblem.NOT_SAVED)
        assertThat(s.asked()).isEmpty()
        s.one.disk.full = false
        val writes = AtomicInteger(); s.one.disk.wrote = { writes.incrementAndGet() }
        until { s.contacts.single { it.contact.name == "Cid" }.status != LinkStatus.CONNECTED }
        assertThat(s.desk.invite(s.one.group, all + all)).isNull()
        until { s.asked() == listOf("Ann WAITING", "Bob WAITING", "Cid NOT_TOLD") }
        assertThat(writes.get()).isEqualTo(3)
        val before = s.records
        assertThat(s.desk.invite(s.one.group, all)).isNull()
        assertThat(s.records).isEqualTo(before)
        a.joins(); b.joins()
        a.isIn(); b.isIn(); talks(s, a, b)
        assertThat(s.records.group(s.one.group)!!.address).isNotEmpty()
        assertThat(s.can()).containsExactly("Ann", Askable.Why.IN, "Bob", Askable.Why.IN, "Cid", Askable.Why.ASKED)
    }

    @Test fun `each asks the other at the same time`() = test {
        val (s, a) = two()
        a.hosts("Fishing")
        coroutineBoth({ s.desk.invite(s.one.group, listOf(s.contact("Ann"))) }, { a.desk.invite(a.one.group, listOf(a.contact("Sam"))) })
        until { a.rows.size == 1 && s.rows.size == 1 }
        a.joins(); s.joins()
        until { a.records.groups.count { !it.waiting } == 2 && s.records.groups.count { !it.waiting } == 2 && s.records.groups.size == 2 }
    }
    private suspend fun coroutineBoth(vararg what: suspend () -> Unit) = what.map { scope.launch { it() } }.forEach { it.join() }

    @Test fun `in too many groups`() = test {
        val (s, a) = two()
        s.asks(a)
        val r = a.one.book.records.value
        repeat(GroupBook.MOST_JOINED) { a.one.book.joinWith(Invite("x$it.onion", ByteArray(32) { n -> (n + it).toByte() }, a.one.phone.clock + HOUR), "Ann", false) }
        assertThat(r.groups).isEmpty()
        assertThat(a.joins()).isEqualTo(GroupProblem.TOO_MANY)
        assertThat(a.row.how).isEqualTo(InviteHere.How.OPEN)
        assertThat(a.desk.join(a.row.token, " \u200b ")).isEqualTo(GroupProblem.NO_OWN_NAME)
    }

    // ---- incognito ----

    private suspend fun Whole.joinsAs(name: String) = desk.join(row.token, name, incognito = true)

    @Test fun `in incognito by an invite, and nowhere is it written whose they are`() = test {
        val (s, a) = two()
        s.asks(a)
        val (ann, token) = s.records.invitesOut.single().let { it.contactId to it.token }
        // Not for a moment, from when they are in.
        val kept = CopyOnWriteArrayList<String>()
        s.one.disk.wrote = { now -> if (now.groups.single().present.size == 2) kept += now.toText() }
        assertThat(a.desk.join(a.row.token, " \u200b ", incognito = true)).isEqualTo(GroupProblem.NO_OWN_NAME)
        assertThat(a.joinsAs("Quiet Otter")).isNull()
        a.isIn()
        until { s.one.now.present.map { it.name to it.incognito } == listOf("Sam" to false, "Quiet Otter" to true) }
        assertThat(a.one.now.let { it.incognito && it.me!!.incognito && it.me!!.name == "Quiet Otter" }).isTrue()
        // It is no name for the next time.
        assertThat(a.desk.myName).isNull()
        assertThat(s.asked()).isEmpty()
        assertThat(s.can()).containsExactly("Ann", null)
        s.one.tidied()
        assertThat(s.records.invitesOut).isEmpty()
        assertThat(kept).isNotEmpty()
        for (text in kept + s.records.toText()) for (what in listOf(ann, token)) assertThat(text).doesNotContain(what)
        talks(s, a)
        // Whoever leaves is asked anew the next time, and can be somebody else.
        assertThat(a.desk.leave(a.one.group, delete = true)).isNull()
        until { s.one.now.present.size == 1 && a.records.links.isEmpty() }
        s.asks(a)
        a.joins(); a.isIn()
        assertThat(a.one.now.incognito).isFalse()
        until { s.one.now.present.map { it.name to it.incognito } == listOf("Sam" to false, "Ann" to false) }
    }

    /** In as far as Sam knows, who does not know whose contact it is, and Ann never heard so for more than a day. */
    private suspend fun neverHeardIncognito(): Pair<Whole, Whole> {
        var (s, a) = two()
        s.one.disk.wrote = { now -> if (now.groups.single().present.size == 2) for (w in listOf(s, a)) { w.groupNet.online.value = null; w.groupNet.cutEverything() } }
        s.asks(a); a.joinsAs("Owl")
        until { s.records.groups.single().present.size == 2 }
        s.one.disk.wrote = {}
        until { s.groups.single().there.isEmpty() }
        a.off()
        a = a.again(a.records.let { r -> r.copy(links = r.links.map { it.copy(oldKey = ByteArray(32) { 1 }) }) })
        a.groupNet.online.value = null
        a.on()
        a.one.group = a.records.groups.single().id
        a.one.type("am I in?")
        for (w in listOf(s, a)) { w.one.phone.clock += 26 * HOUR; w.one.tidied() }
        return s to a
    }

    @Test fun `in incognito, but never told so for more than a day`() = long {
        val (s, a) = neverHeardIncognito()
        s.there(a)
        // Nothing is given up, for after that nobody could tell who of them it was.
        assertThat(a.one.now.waiting).isTrue()
        assertThat(s.one.now.present.map { it.name }).containsExactly("Sam", "Owl")
        // It is asked whether that way in still holds, and that is closed, as nobody knows any more whose it was. That is no reason to go.
        a.one.tidied(); s.one.engine.onThread { }; a.pairs.onThread { }; delay(50); a.one.tidied()
        assertThat(a.one.now.waiting).isTrue()
        s.groupNet.online.value = 2; a.groupNet.online.value = 2
        a.isIn()
        assertThat(s.one.now.people.map { it.name }).containsExactly("Sam", "Owl")
        until { s.one.texts() == listOf("am I in?") }
        talks(s, a)
    }

    @Test fun `in incognito, never told so, and the host's phone is only ever back for a moment`() = long {
        val (s, a) = neverHeardIncognito()
        // Until it is asked whether that way in still holds, and the answer is there.
        suspend fun closed() { s.there(a); for (one in listOf(a.one.engine, s.one.engine, a.pairs)) one.onThread { }; delay(100); a.one.tidied() }
        for (day in 1..3) {
            closed()
            until { a.records.groups.single().refusedAt != 0L }
            a.one.later(6 * 60_000); closed()
            assertThat(a.one.now.waiting).isTrue()
            a.pairNet.online.value = null; a.pairNet.cutEverything()
            until { a.contacts.single().status != LinkStatus.CONNECTED }
            // Both phones were on all the time, only out of reach of each other. The next day it is their contact's line that comes up first again.
            for (w in listOf(s, a)) { w.one.phone.clock += 25 * HOUR; w.one.later(25 * HOUR) }
            a.pairNet.online.value = 2
        }
        s.groupNet.online.value = 2; a.groupNet.online.value = 2
        a.isIn()
        assertThat(s.one.now.people.map { it.name }).containsExactly("Sam", "Owl")
        until { s.one.texts() == listOf("am I in?") }
        talks(s, a)
    }

    @Test fun `in incognito, never told so, and put out meanwhile`() = long {
        val (s, a) = neverHeardIncognito()
        s.there(a)
        s.desk.remove(s.one.group, 2, wipe = false)
        s.groupNet.online.value = 2; a.groupNet.online.value = 2
        // Then there is a plain end on both phones, once it is time to ask again.
        until { a.records.links.isEmpty() }
        a.one.later(6 * 60_000)
        until { a.rows.singleOrNull()?.how == InviteHere.How.CLOSED && s.records.links.isEmpty() }
        assertThat(a.records.let { it.groups + it.links }).isEmpty()
        assertThat(s.one.now.present.map { it.name }).containsExactly("Sam")
        assertThat(a.desk.decline(a.row.token)).isNull()
        assertThat(a.records.invitesIn).isEmpty()
        s.asks(a); a.joinsAs("Owl"); a.isIn()
    }

    @Test fun `through the door incognito, and the host never heard who it was`() = long {
        val (s, a) = two()
        s.one.disk.wrote = { now -> if (now.links.any { it.met }) s.one.disk.full = true }
        s.asks(a); a.joinsAs("Owl")
        until { a.records.links.singleOrNull()?.met == true }
        a.groupNet.online.value = null; a.groupNet.cutEverything()
        s.one.disk.wrote = {}; s.one.disk.full = false
        s.one.phone.clock += 26 * HOUR; s.one.tidied()
        assertThat(s.asked()).containsExactly("Ann WAITING")
        a.one.phone.clock += 26 * HOUR; a.one.tidied()
        a.groupNet.online.value = 2
        a.isIn()
        assertThat(s.one.now.present.map { it.name }).containsExactly("Sam", "Owl")
        assertThat(s.groups.single().let { it.places to it.unanswered }).isEqualTo(8 to emptyList<Any>())
        talks(s, a)
    }

    @Test fun `by a link incognito, turned away for more than a day`() = test {
        val (s, a) = two()
        a.one.group = a.desk.join(s.one.way(), "Owl", incognito = true).groupId!!
        until { a.one.there && a.records.links.single().oldKey == null }
        // As if it had never heard that it is in.
        a.off()
        val again = a.again(a.records.let { r -> r.copy(groups = r.groups.map { g -> g.copy(myNumber = 0, people = listOf(PersonRecord(0, "Owl", true, state = PersonRecord.State.COMING, since = a.one.phone.clock))) }) })
        s.one.book.linkGone(s.records.links.single().id); s.one.tidied()
        s.desk.oneTime(s.one.group)
        again.on()
        until { again.groups.single().standing == Standing.NOT_LET_IN }
        again.one.later(0)
        assertThat(again.records.groups).hasSize(1)
        again.one.phone.clock += 25 * HOUR; again.one.tidied()
        assertThat(again.records.let { it.groups + it.links }).isEmpty()
    }

    /** All that Ann's phone says to somebody who asks her into the group of [address], from Join on, whatever happens. */
    private suspend fun answersTo(sam: Somebody, address: String, member: Boolean, good: Boolean): List<String> {
        val said = ArrayList<String>()
        alone { a, _, peer ->
            if (member) sam.lets(a, incognito = true)
            suspend fun hear(what: String) { delay(250); a.tidied(); said += "$what: " + peer.rest().map { GroupFrames.Reply.of(it.body)!!.step } }
            fun give(n: Int, way: Invite = way(n, a.phone.clock + HOUR, address)) = peer.say(GroupFrames.Reply(token(5), GroupFrames.Step.WAY_IN, way).frame()!!)
            peer.say(open(5)); hear("asked")
            assertThat(a.hall.accept(token(5), "Ann", false)).isTrue(); hear("Join")
            if (good) {
                give(0, sam.way()); hear("a good one")
                if (member) until { a.disk.saved.invitesIn.single().let { it.hidden && it.good } }
                // And used up, whoever it was, or whoever gave it could try it and see.
                until { sam.disk.saved.links.count { it.met && it.parting == Parting.NONE } == if (member) 2 else 1 }
                a.later(6 * 60_000); hear("later")
                assertThat(sam.now.present).hasSize(2)
            } else {
                give(1); hear("a bad one")
                if (member) until { a.disk.saved.invitesIn.single().hidden }
                give(1); hear("the same")
                a.later(6 * 60_000); hear("later")
                give(2); hear("another bad one")
                sam.off(); give(3); hear("the host is away")
                a.later(6 * 60_000); hear("later")
                a.later(6 * 60_000); hear("later still")
                sam.on(); until { directory[address] != null }; a.phone.net.moves.value++; hear("the host is back")
                a.later(6 * 60_000); hear("later")
                peer.say(GroupFrames.Reply(token(5), GroupFrames.Step.FULL).frame()!!); hear("full")
                a.phone.clock += 25 * HOUR; hear("a day later")
                a.later(6 * 60_000); hear("later")
                peer.say(open(5)); hear("asked again")
                peer.say(GroupFrames.Reply(token(5), GroupFrames.Step.CLOSED).frame()!!); hear("closed")
                a.later(6 * 60_000); hear("later")
                assertThat(a.hall.decline(token(5))).isTrue(); hear("put away")
            }
            assertThat(a.phone.logged.none { address in it || token(5) in it }).isTrue()
        }
        return said
    }

    /** Every one of the group knows its address, and could ask a contact in only to see whether they are in there. */
    @Test fun `somebody in there incognito says what somebody new says, and when they would`() = long {
        for (good in listOf(false, true)) {
            val (new, member) = listOf(false, true).map { member ->
                val sam = host()
                sam.lets(Somebody("Mal"))
                if (good) sam.hall.remove(sam.group, 2, wipe = false)
                answersTo(sam, sam.now.address, member, good)
            }
            assertThat(member).isEqualTo(new)
            assertThat(new[1]).isEqualTo("Join: [LET_ME_IN]")
        }
    }

    /** The same, of [script], for somebody new and for whoever has been made one of the group, or was one. */
    private suspend fun alike(script: suspend (Somebody, Somebody, Peer, suspend (String) -> Unit) -> Unit, vararg made: suspend (Somebody, Somebody) -> Unit) {
        val all = made.map { make ->
            val sam = host(); sam.lets(Somebody("Mal"))
            val said = ArrayList<String>()
            alone { a, _, peer ->
                make(sam, a)
                script(sam, a, peer) { what -> delay(250); a.tidied(); said += "$what: " + peer.rest().map { GroupFrames.Reply.of(it.body)!!.step } }
            }
            said
        }
        for (one in all) assertThat(one).isEqualTo(all[0])
    }
    private fun Peer.gives(way: Invite) = say(GroupFrames.Reply(token(5), GroupFrames.Step.WAY_IN, way).frame()!!)

    @Test fun `a full group says nothing about who is in it either`() = long {
        alike({ sam, a, peer, hear ->
            peer.say(open(5)); hear("asked")
            assertThat(a.hall.accept(token(5), "Ann", false)).isTrue(); hear("Join")
            peer.gives(way(1, a.phone.clock + HOUR, sam.now.address)); hear("a bad one")
            // Once it has run out another is asked for, and there is no place.
            a.phone.clock += 25 * HOUR; a.later(6 * 60_000); hear("a day later")
            peer.say(GroupFrames.Reply(token(5), GroupFrames.Step.FULL).frame()!!); hear("full")
            repeat(3) { a.later(6 * 60_000); hear("later $it") }
            assertThat(a.disk.saved.links.count { !it.met }).isEqualTo(0)
        }, { _, _ -> }, { sam, a -> sam.lets(a, incognito = true) })
    }

    @Test fun `whoever was in there by the very link they are given now says what somebody new would`() = long {
        val used = HashMap<Somebody, Invite>()
        alike({ _, a, peer, hear ->
            peer.say(open(5)); hear("asked")
            assertThat(a.hall.accept(token(5), "Ann", false)).isTrue(); hear("Join")
            peer.gives(used.getValue(a)); hear("one that was used")
            peer.gives(used.getValue(a)); hear("the same")
            repeat(3) { a.later(6 * 60_000); hear("later $it") }
            assertThat(a.disk.saved.invitesIn.single().let { it.state to it.news }).isAnyOf(InviteIn.State.JOINING to InviteIn.News.NONE, InviteIn.State.JOINING to InviteIn.News.LAPSED)
        }, { sam, a ->
            used[a] = sam.way().also { caller(it).also { mal -> mal.say(FrameType.BURN) } }
            until { sam.disk.saved.links.size == 1 }
        }, { sam, a ->
            used[a] = sam.way()
            a.group = a.hall.joinWith(used.getValue(a), "Owl", true)!!
            until { a.there }
            assertThat(a.hall.leave(a.group, delete = false)).isTrue()
            until { sam.disk.saved.links.size == 1 && a.disk.saved.links.isEmpty() }
        })
    }

    @Test fun `in there twice, as oneself and incognito`() = test {
        val (s, a) = two()
        s.asks(a)
        for (incognito in listOf(true, false)) {
            val id = a.desk.join(s.one.way(), if (incognito) "Owl" else "Ann", incognito).groupId!!
            until { a.one.engine.begun(id) }
        }
        a.joins()
        // As they say who is in there only as themselves.
        until { a.row.how == InviteHere.How.ALREADY_IN && s.records.invitesOut.isEmpty() }
        assertThat(a.records.invitesIn.single().hidden).isFalse()
    }

    @Test fun `out of there again, and in by the invite that was not needed`() = long {
        for (left in listOf(true, false)) {
            val (s, a) = two()
            s.asks(a)
            a.one.group = a.desk.join(s.one.way(), "Owl", incognito = true).groupId!!
            until { a.one.there }
            a.joins()
            until { a.records.invitesIn.single().let { it.hidden && it.good } && a.row.how == InviteHere.How.ALREADY_IN }
            assertThat(a.records.canJoin(a.row.token)).isFalse()
            assertThat(a.joins()).isEqualTo(GroupProblem.OVER)
            if (left) assertThat(a.desk.leave(a.one.group, delete = false)).isNull() else assertThat(s.desk.remove(s.one.group, 2, wipe = false)).isNull()
            until { a.records.links.isEmpty() && s.one.now.present.size == 1 }
            // Nobody comes back by themselves.
            for (i in 1..3) { a.one.later(6 * 60_000); delay(50) }
            assertThat(a.records.groups.none { it.state == GroupRecord.State.IN }).isTrue()
            assertThat(a.row.let { it.how == InviteHere.How.OPEN && it.open }).isTrue()
            assertThat(a.records.canJoin(a.row.token)).isTrue()
            assertThat(a.joinsAs("Newt")).isNull()
            a.isIn()
            assertThat(a.rows).isEmpty()
            until { s.one.now.present.map { it.name } == listOf("Sam", "Newt") }
            s.off(); a.off()
        }
    }

    /** Through the door as far as Ann's phone knows, and the line went before Sam's could. */
    private suspend fun through(s: Whole, a: Whole, joins: suspend () -> Unit) {
        a.one.disk.wrote = { now -> if (now.links.any { it.met }) { a.groupNet.online.value = null; a.groupNet.cutEverything() } }
        joins()
        until { a.records.links.singleOrNull()?.met == true }
        a.one.disk.wrote = {}
        assertThat(s.records.links.single().met).isFalse()
    }

    @Test fun `through the door on their own phone only, and the host's has given that way in up`() = long {
        val (s, a) = two()
        through(s, a) { s.asks(a); a.joinsAs("Owl") }
        val was = a.records.links.single().id
        s.one.phone.clock += 26 * HOUR; s.one.tidied()
        // Nobody is left there, so nobody answers at that address, who could turn anybody away.
        assertThat(s.records.links).isEmpty()
        until { directory[s.one.now.address] == null }
        a.groupNet.online.value = 2
        a.one.phone.clock += 26 * HOUR; a.one.tidied()
        a.isIn()
        assertThat(a.records.links.single().id).isNotEqualTo(was)
        until { s.one.now.present.map { it.name } == listOf("Sam", "Owl") }
        assertThat(a.one.now.incognito).isTrue()
        talks(s, a)
    }

    @Test fun `the same, and there is no place any more`() = long {
        val (s, a) = two()
        through(s, a) { s.asks(a); a.joinsAs("Owl") }
        s.one.phone.clock += 26 * HOUR; s.one.tidied()
        repeat(9) { s.desk.oneTime(s.one.group) }
        a.one.phone.clock += 26 * HOUR; a.one.tidied()
        until { a.rows.singleOrNull()?.how == InviteHere.How.FULL }
        assertThat(a.records.let { it.links + it.groups }).isEmpty()
    }

    @Test fun `the same, and the host knows nothing of any invite`() = long {
        val (s, a) = two()
        through(s, a) { s.asks(a); a.joinsAs("Owl") }
        s.one.book.contactGone(s.contact("Ann")); s.one.tidied()
        a.groupNet.online.value = 2
        suspend fun asks() { a.one.later(6 * 60_000); s.there(a); a.pairs.onThread { }; delay(100); a.one.tidied() }
        a.one.phone.clock += 26 * HOUR
        for (i in 1..3) asks()
        // For all that is known they could be in.
        assertThat(a.one.book.records.value.groups.single().waiting).isTrue()
        a.one.phone.clock += 25 * HOUR; a.one.phone.ahead += 2 * HOUR
        asks()
        until { a.rows.singleOrNull()?.how == InviteHere.How.CLOSED }
        assertThat(a.records.let { it.links + it.groups }).isEmpty()
        assertThat(a.desk.decline(a.row.token)).isNull()
        s.one.phone.clock = a.one.phone.clock
        s.asks(a); a.joinsAs("Owl"); a.isIn()
    }

    @Test fun `through the door by a link, and there is nobody to ask`() = long {
        val (s, a) = two()
        through(s, a) { a.one.group = a.desk.join(s.one.way(), "Owl", incognito = true).groupId!! }
        assertThat(a.groups.single().let { it.held && !it.invited }).isTrue()
        s.off()
        a.groupNet.online.value = 2
        a.one.phone.clock += 29 * 24 * HOUR; a.one.tidied()
        assertThat(a.one.now.waiting).isTrue()
        a.one.phone.clock += 2 * 24 * HOUR; a.one.tidied()
        assertThat(a.records.let { it.groups + it.links }).isEmpty()
    }

    @Test fun `turned down for a day, though the phone was off in between`() = test {
        val (s, a) = two()
        through(s, a) { a.one.group = a.desk.join(s.one.way(), "Owl", incognito = true).groupId!! }
        s.one.book.linkGone(s.records.links.single().id); s.one.tidied()
        s.desk.oneTime(s.one.group)
        a.groupNet.online.value = 2
        until { a.groups.single().standing == Standing.NOT_LET_IN }
        a.one.tidied()
        assertThat(a.records.groups.single().refusedAt).isNotEqualTo(0)
        a.off()
        val again = a.again(); again.one.phone.clock += 23 * HOUR; again.on()
        until { again.groups.single().standing == Standing.NOT_LET_IN }
        again.one.tidied()
        assertThat(again.records.groups).hasSize(1)
        again.off()
        val third = again.again(); third.one.phone.clock += 2 * HOUR; third.on()
        until { third.groups.singleOrNull()?.standing.let { it == null || it == Standing.NOT_LET_IN } }
        third.one.tidied()
        assertThat(third.records.let { it.groups + it.links }).isEmpty()
    }

    /** As some phones make them: the time is in there, and which Android it was. */
    private fun film(clock: Long): ByteArray {
        fun box(type: String, vararg of: ByteArray) = of.fold(ByteArray(0), ByteArray::plus).let { ByteBuffer.allocate(8 + it.size).putInt(8 + it.size).put(type.toByteArray()).put(it).array() }
        val dates = ByteBuffer.allocate(12 + 16).putInt(0).putInt((clock / 1000 + 2_082_844_800).toInt()).putInt((clock / 1000 + 2_082_844_800).toInt()).array()
        return box("ftyp", "mp42".toByteArray()) + box("mdat", Random(4).nextBytes(20_000)) +
            box("moov", box("mvhd", dates), box("meta", "com.android.version 14".toByteArray()), box("trak", box("tkhd", dates), box("mdia", box("mdhd", dates))))
    }

    /** Sam's place at the other end of the line, who writes down all that comes, and asks for all there is. */
    private inner class Listening(val peer: Peer) {
        val all = ArrayList<Frame>()
        private val total = HashMap<String, Int>()
        init { peer.hears = { all += it } }
        /** The notes that were offered or begun, by what they are called on the line. */
        val ids get() = all.filter { it.type in NOTES }.mapTo(HashSet()) { hex(it.body.copyOf(8)) }
        fun content(type: FrameType): ByteArray {
            val id = all.first { it.type == type }.body.copyOf(8).toList()
            return all.filter { it.type == FrameType.NOTE_PART && it.body.take(8) == id }.map { packets(it).fold(ByteArray(0), ByteArray::plus) }.fold(ByteArray(0), ByteArray::plus)
        }
        private fun packets(part: Frame) = ByteBuffer.wrap(part.body).apply { position(13) }.let { b -> generateSequence { if (b.hasRemaining()) ByteArray(b.short.toInt()).also(b::get) else null }.toList() }
        private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }
        /** Until nothing more comes for a while. */
        suspend fun listen() {
            var quiet = 0
            while (quiet < 8) {
                val from = peer.answers(peer::any)
                quiet = if (from.isEmpty()) quiet + 1 else 0
                for (it in from) {
                    val id = it.body.copyOf(minOf(8, it.body.size))
                    if (it.type in NOTES && it.type != FrameType.VOICE_START && it.type != FrameType.VIDEO_LIVE) { total[hex(id)] = ByteBuffer.wrap(it.body, 8, 4).int; peer.has(id, 0) }
                    if (it.type == FrameType.NOTE_PART) (ByteBuffer.wrap(it.body, 8, 4).int + packets(it).size).let { n -> if (n == total[hex(id)] || it.body[12] == 1.toByte()) peer.has(id, n) }
                    if (it.type == FrameType.NOTE_BURN) peer.has(id, -1)
                }
                delay(20)
            }
        }
    }
    private val NOTES = setOf(FrameType.NOTE_OFFER, FrameType.VIDEO_OFFER, FrameType.PHOTO_OFFER, FrameType.TEXT_OFFER, FrameType.FILE_OFFER, FrameType.VOICE_START, FrameType.VIDEO_LIVE)

    private operator fun ByteArray.contains(what: ByteArray) = (0..size - what.size).any { at -> what.indices.all { this[at + it] == what[it] } }
    /** Any clock time near [clock], in milliseconds or in seconds since 1970 or 1904, anywhere in it. */
    private fun ByteArray.tells(clock: Long, seconds: Boolean) = indices.any { at ->
        at + 8 <= size && ByteBuffer.wrap(this, at, 8).long in clock - HOUR..clock + HOUR ||
            seconds && at + 4 <= size && (ByteBuffer.wrap(this, at, 4).int.toLong() and 0xffffffff).let { s -> s in clock / 1000 - 3600..clock / 1000 + 3600 || s in clock / 1000 + 2_082_844_800 - 3600..clock / 1000 + 2_082_844_800 + 3600 }
    }

    /** By hand, and incognito. */
    private suspend fun Whole.into(name: String, n: Int): Pair<Listening, String> {
        val way = Invite(Base32.encode(Random(n).nextBytes(35)) + ".onion", Random(n + 100).nextBytes(32), one.phone.clock + HOUR, forGroup = true)
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).also { sockets += it }
        directory[way.address] = server.localPort
        val id = desk.join(way, name, incognito = true).groupId!!
        val s = server.accept().apply { soTimeout = 10_000 }
        val (session, _) = Handshake.answer(s.getInputStream(), s.getOutputStream(), listOf(Handshake.Key(way.secret, onlyHybrid = true)))
        val peer = Peer(s, session).also { sockets += it }
        val listening = Listening(peer)
        assertThat(peer.next().type).isEqualTo(FrameType.GROUP_HELLO)
        peer.say(GroupFrames.Group("Hiking", 2, listOf(GroupFrames.Person(1, "Host", host = true), GroupFrames.Person(2, name, incognito = true), GroupFrames.Person(3, "Bob")), true, true).frame()!!)
        until { !records.group(id)!!.waiting }
        return listening to id
    }

    @Test fun `a day of somebody incognito, and all that leaves their phone`() = long {
        val a = Whole("Annabel Lee"); val s = Whole("Detective Sam").on(); a.on(); s.knows(a)
        // The clock of this phone is a week behind, which nobody else's is.
        a.one.phone.clock -= 7 * 24 * HOUR + 1_234_567
        a.pairs.setPicture(Picture.of(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()) + Random(9).nextBytes(3_000))!!)
        val sam = a.contact("Detective Sam")
        a.pairs.setQuality(sam, Quality.HD)
        a.hosts("The Lees")
        assertThat(a.desk.myName).isEqualTo("Annabel Lee")
        until { a.one.engine.contacts.value.isEmpty() }
        val (first, group) = a.into("Quiet Otter", 1)
        val (second, other) = a.into("Brave Newt", 2)
        assertThat(a.desk.myName).isEqualTo("Annabel Lee")

        val photo = Random(7).nextBytes(20_000); val video = film(a.one.phone.clock)
        val made = ByteBuffer.allocate(4).putInt((a.one.phone.clock / 1000 + 2_082_844_800).toInt()).array()
        // The same to a contact and into both groups.
        a.pairs.sendFile(sam, Kind.PHOTO, photo, 0, a.one.phone.clock); a.pairs.sendFile(sam, Kind.TEXT, "hello".toByteArray(), 0, a.one.phone.clock)
        for (id in listOf(group, other)) {
            assertThat(a.desk.send(id, Kind.PHOTO, photo, 0, a.one.phone.clock)).isNull()
            assertThat(a.desk.send(id, Kind.TEXT, "hello".toByteArray(), 0, a.one.phone.clock)).isNull()
        }
        a.one.engine.talk(group)!!.apply { say("voice"); end() }
        first.listen()
        assertThat(a.desk.send(group, Kind.VIDEO, video, 5_000, a.one.phone.clock)).isNull()
        assertThat(a.desk.send(group, Kind.FILE, Random(8).nextBytes(5_000), 0, a.one.phone.clock, "map.pdf")).isNull()
        a.one.engine.film(group, a.one.phone.clock)!!.apply { repeat(20) { add(Random(100 + it).nextBytes(1_500)) }; end(2_000) }
        first.listen()
        // What others say, how it is heard, and what is burned.
        first.peer.say(GroupFrames.Talking(listOf(3)).frame()!!)
        first.peer.say(GroupFrames.Offer(hex(id(77)), Kind.TEXT, 1, 0, 0, 1, 3, "Bob").frame()!!)
        first.peer.content(id(77), "hi")
        first.listen()
        a.one.engine.notes.notes.value.filter { it.contactId == group }.map { it.id }.forEach { a.one.engine.burnNote(it) }
        // A new line, the time that passes, and the end.
        first.listen(); second.listen()
        a.one.later(6 * 60_000)
        assertThat(a.desk.leave(group, delete = true)).isNull()
        first.listen(); second.listen()

        val both = first.all + second.all
        // It is a whole day that was listened to.
        assertThat(both.map { it.type }.toSet()).containsAtLeast(
            FrameType.GROUP_HELLO, FrameType.PING, FrameType.PONG, FrameType.VOICE_START, FrameType.VOICE, FrameType.VOICE_END, FrameType.PHOTO_OFFER, FrameType.TEXT_OFFER,
            FrameType.VIDEO_OFFER, FrameType.FILE_OFFER, FrameType.NOTE_PART, FrameType.NOTE_HAVE, FrameType.NOTE_BURN, FrameType.BURN,
        )
        // Nothing of what is only between contacts.
        assertThat(both.map { it.type }.toSet().intersect(setOf(FrameType.PICTURE_IS, FrameType.PICTURE_WANT, FrameType.PICTURE_PART, FrameType.CAN, FrameType.RING, FrameType.NOTE_FADE, FrameType.CALL_AGAIN, FrameType.GROUP_INVITE, FrameType.GROUP_REPLY, FrameType.GROUP_ASK))).isEmpty()
        assertThat(first.content(FrameType.PHOTO_OFFER)).isEqualTo(photo)
        assertThat(first.content(FrameType.VIDEO_OFFER)).isEqualTo(withoutDates(video))
        assertThat(both.filter { it.type == FrameType.VOICE_START }.map { it.body.size to it.body[8] }.toSet()).containsExactly(9 to Quality.STANDARD.code)

        val pair = a.contacts.single().contact
        val links = a.records.links + a.records.groups.map { Contact(it.id, "", Role.CALLER, "x", null, ByteArray(32) { 9 }) }
        val own = a.pairs.notes.notes.value.map { it.id }
        val known = listOf("Annabel", "Detective", "The Lees", "com.android", pair.id, pair.address.take(20), group, other) + own + links.map { it.id }
        val face = a.pairs.pictures.mine!!
        val raw: List<ByteArray> = known.map { it.toByteArray() } + (listOf(pair.id, group, other, face.mark) + own + links.map { it.id }).map(::bytes) +
            listOf(pair.key, Base32.decode(pair.address.removeSuffix(".onion")).copyOf(16), face.jpeg.copyOfRange(100, 130))
        for (frame in both) {
            for (what in raw) assertWithMessage("${frame.type}").that(what in frame.body).isFalse()
            // In what was made by chance any four bytes may turn up.
            assertWithMessage("${frame.type}").that(frame.body.tells(a.one.phone.clock, seconds = frame.type != FrameType.NOTE_PART)).isFalse()
        }
        for (one in listOf(first, second)) for (type in listOf(FrameType.VIDEO_OFFER, FrameType.PHOTO_OFFER)) if (one.all.any { it.type == type }) {
            assertThat("com.android".toByteArray() in one.content(type)).isFalse()
        }
        assertThat(made in video).isTrue()
        assertThat(made in first.content(FrameType.VIDEO_OFFER)).isFalse()
        // The names, and each only where it belongs.
        assertThat(first.all.none { "Brave Newt".toByteArray() in it.body } && second.all.none { "Quiet Otter".toByteArray() in it.body }).isTrue()
        // Nothing is the same in two places: what a note goes by, the ways through Tor, the keys.
        assertThat(first.ids intersect second.ids).isEmpty()
        assertThat((first.ids + second.ids) intersect own.toSet()).isEmpty()
        assertThat(first.ids.size).isAtLeast(6)
        val ways = a.groupNet.apart.map { it.substringBefore('/') }.toSet()
        assertThat(ways.size).isAtLeast(2)
        assertThat(ways intersect a.pairNet.apart.map { it.substringBefore('/') }.toSet()).isEmpty()
        // And between the two phones it is as ever.
        until { s.pairs.pictures.of(s.contact("Annabel Lee")) != null }
    }
    private fun hex(b: ByteArray) = b.joinToString("") { "%02x".format(it) }

    @Test fun `the others get the name and the mark, and nothing else`() = long {
        val s = Whole("Sam").on(); val a = Whole("Annabel Lee").on(); s.knows(a); s.hosts()
        a.pairs.setPicture(Picture.of(byteArrayOf(0xff.toByte(), 0xd8.toByte(), 0xff.toByte()) + Random(9).nextBytes(3_000))!!)
        // Bob is there from the first moment on.
        s.asks(a)
        val token = s.records.invitesOut.single().token
        val bob = Listening(caller(s.one.way(), hello = null)).apply { peer.say(GroupFrames.Hello("Bob", false, hearsLive = true).frame()!!); listen() }
        a.joinsAs("Quiet Otter"); a.isIn()
        val shot = film(a.one.phone.clock)
        a.one.speak("hello"); a.one.type("typed")
        a.desk.send(a.one.group, Kind.VIDEO, shot, 5_000, a.one.phone.clock)
        until { s.one.reads().size == 3 }
        bob.listen()
        // So does somebody who joins as well, whatever they call themselves.
        val lists = bob.all.filter { it.type == FrameType.GROUP_IS }.map { GroupFrames.Group.of(it.body)!! }
        assertThat(lists.last().people).containsExactly(GroupFrames.Person(1, "Sam", host = true), GroupFrames.Person(2, "Bob"), GroupFrames.Person(3, "Quiet Otter", incognito = true)).inOrder()
        // Byte by byte: there is no room in it for more.
        assertThat(lists.last().frame()!!.body).isEqualTo(bob.all.last { it.type == FrameType.GROUP_IS }.body)
        val offers = bob.all.filter { it.type == FrameType.GROUP_OFFER }
        assertThat(offers.map { GroupFrames.Offer.of(it.body)!!.author }).containsExactly(3, 3, 3)
        offers.forEach { assertThat(GroupFrames.Offer.of(it.body)!!.frame()!!.body).isEqualTo(it.body) }
        assertThat(bob.all.map { it.type }.toSet() - setOf(FrameType.PING, FrameType.PONG)).isEqualTo(setOf(FrameType.CAN, FrameType.GROUP_IS, FrameType.PICTURE_IS, FrameType.GROUP_OFFER, FrameType.GROUP_TALKING, FrameType.GROUP_LIVE))
        // That is about the group, which has none, though its host has that of the contact who is incognito here.
        val face = a.pairs.pictures.mine!!
        until { s.pairs.pictures.of(s.contacts.single().contact.id)?.mark == face.mark }
        assertThat(bob.all.filter { it.type == FrameType.PICTURE_IS }.map { it.body.size }.toSet()).containsExactly(0)
        // And if he asks for it by its mark, he is not answered.
        bob.peer.say(Picture.want(Picture.said(face))); bob.listen()
        assertThat(bob.all.none { it.type == FrameType.PICTURE_PART }).isTrue()
        for (frame in bob.all) for (what in listOf(bytes(face.mark), face.jpeg.copyOfRange(100, 130))) assertWithMessage("${frame.type}").that(what in frame.body).isFalse()
        // Neither is there in what comes while it is being said, nor what time it is.
        val live = bob.all.filter { it.type == FrameType.GROUP_LIVE }
        assertThat(live.map { GroupFrames.Live.of(it.body)!! }.filterIsInstance<GroupFrames.Live.Begun>().single().author).isEqualTo(3)
        live.forEach { assertThat(GroupFrames.Live.of(it.body)!!.frame()!!.body).isEqualTo(it.body) }
        live.forEach { assertThat(it.body.tells(s.one.phone.clock, seconds = false)).isFalse() }
        val pair = s.contacts.single().contact
        val links = s.records.links.filter { it.number == 3 }
        val known = listOf("Annabel", pair.id, pair.address.take(20), token) + links.map { it.id } + a.records.links.map { it.id } + a.one.engine.notes.notes.value.map { it.id }
        for (frame in bob.all) {
            for (what in known) assertWithMessage("${frame.type}").that(what.toByteArray() in frame.body).isFalse()
            for (what in listOf(pair.id, token) + links.map { it.id } + a.records.links.map { it.id }) assertWithMessage("${frame.type}").that(bytes(what) in frame.body).isFalse()
        }
    }

    @Test fun `a name for being incognito that somebody has, and odd ones`() = test {
        val s = host("Sam")
        val names = listOf("sam", "Ｏtter", "otter", "\u05d0\u05d1", "x".repeat(90), "\u202eEvil\u0000 \n one")
        val all = names.map { name -> Somebody(name).also { s.lets(it, incognito = true) } }
        until { s.now.present.size == 7 }
        assertThat(s.now.present.drop(1).map { it.name }).containsExactly("sam (2)", "Ｏtter", "otter (2)", "\u05d0\u05d1", "x".repeat(40), "Evil one").inOrder()
        assertThat(s.now.present.drop(1).all { it.incognito }).isTrue()
        // Each is told what they are called there.
        until { all.map { it.now.me?.name } == s.now.present.drop(1).map { it.name } }
        assertThat(all.all { it.now.me!!.incognito && it.disk.saved.me.isEmpty() }).isTrue()
        // And what they say has that name, in the vault as well.
        all[0].type("hello"); until { all[3].texts() == listOf("hello") }
        assertThat(all[3].now.label(all[3].engine.notes.notes.value.single())).isEqualTo("sam (2), Hiking")
        assertThat(all[0].now.label(all[0].engine.notes.notes.value.single())).isEqualTo("Hiking")
    }

    @Test fun `whoever was there incognito is still that beside what they said`() = test {
        val s = host("Sam"); val owl = Somebody("Owl"); val bob = Somebody("Bob")
        s.lets(owl, incognito = true); s.lets(bob)
        until { bob.now.present.size == 3 }
        owl.type("hello"); until { bob.texts() == listOf("hello") }
        val open = owl.begin()
        until { bob.talking == listOf(2) }
        val part = groupStates(bob.book.records.value, bob.engine.contacts.value, bob.hall.now.value).single().group!!
        assertThat(TalkWatch().look(part, emptyList(), 0).talkers.map { it.name to it.incognito }).containsExactly("Owl" to true)
        open.end()
        assertThat((0..4).filter(bob.now::isIncognito)).containsExactly(2)
        // Nothing is written for that before somebody has gone.
        assertThat(bob.now.toJson().has("masked")).isFalse()
        assertThat(s.hall.remove(s.group, 2, wipe = false)).isTrue()
        until { bob.now.present.size == 2 }
        for (one in listOf(s, bob)) assertThat((0..4).filter(one.now::isIncognito)).containsExactly(2)
        assertThat(GroupRecords.fromText(bob.disk.saved.toText()).groups.single()).isEqualTo(bob.now)
        assertThat(bob.now.isIncognito(bob.engine.notes.notes.value.first { !it.mine }.author)).isTrue()
    }

    @Test fun `somebody incognito who came and went while another was away`() = test {
        val s = host("Sam"); val bob = Somebody("Bob"); val owl = Somebody("Owl"); val eve = Somebody("Eve")
        s.lets(bob); bob.off()
        until { s.engine.contacts.value.none { it.status == LinkStatus.CONNECTED } }
        s.lets(owl, incognito = true); s.lets(eve)
        owl.type("hello"); eve.type("hi"); until { s.texts().size == 2 }
        for (number in listOf(3, 4)) assertThat(s.hall.remove(s.group, number, wipe = false)).isTrue()
        val again = bob.again(); again.on()
        until { again.texts() == s.texts() }
        assertThat(again.now.present.map { it.name }).containsExactly("Sam", "Bob")
        assertThat((0..5).filter(again.now::isIncognito)).containsExactly(3)
        assertThat(again.engine.notes.notes.value.single { it.from == "Owl" }.author).isEqualTo(3)
    }

    // ---- somebody with an app of their own making ----

    /** Ann, with a contact who says whatever they like. */
    private suspend fun alone(block: suspend (Somebody, WalkieEngine, Peer) -> Unit) {
        val one = Somebody("Ann").on()
        val phone = Phone(aside = one.hall, pingEveryMs = 1_000, deadAfterMs = 1_000_000)
        one.hall.pairs = phone.engine
        withPeer(phone) { _, peer ->
            assertThat(peer.any().body).isEqualTo(byteArrayOf(3))
            peer.say(FrameType.CAN, byteArrayOf(3))
            until { phone.only.knowsGroups == true }
            block(one, phone.engine, peer)
        }
    }
    private fun token(n: Int) = "%032x".format(n)
    private fun open(n: Int, name: String = "Hiking") = GroupFrames.Invited(token(n), true, name).frame()!!
    private fun Peer.reply(): GroupFrames.Reply { while (true) next().let { if (it.type == FrameType.GROUP_REPLY) return GroupFrames.Reply.of(it.body)!! } }
    private fun way(n: Int, expires: Long, address: String = "a".repeat(56) + ".onion") = Invite(address, Random(n).nextBytes(32), expires)

    @Test fun `no line and no address before somebody presses Join, whatever a contact says`() = test {
        alone { a, _, peer ->
            fun nothing() = a.disk.saved.let { it.links.isEmpty() && it.groups.isEmpty() } && a.phone.net.dials == 0
            val far = a.phone.clock + HOUR
            peer.say(GroupFrames.Reply(token(1), GroupFrames.Step.WAY_IN, way(1, far)).frame()!!)
            peer.say(open(1))
            assertThat(peer.reply().step).isEqualTo(GroupFrames.Step.HERE)
            for (step in GroupFrames.Step.entries) for (t in listOf(1, 2)) peer.say(GroupFrames.Reply(token(t), step, if (step == GroupFrames.Step.WAY_IN) way(1, far) else null).frame()!!)
            peer.answers(); a.tidied()
            assertThat(nothing()).isTrue()
            // One that it does not know is closed, whoever wants in.
            peer.say(GroupFrames.Reply(token(77), GroupFrames.Step.LET_ME_IN).frame()!!)
            assertThat(generateSequence { peer.reply() }.first { it.token == token(77) }.step).isEqualTo(GroupFrames.Step.CLOSED)
            // Rubbish of every length.
            val random = Random(3)
            for (n in 0..90) for (type in listOf(FrameType.GROUP_INVITE, FrameType.GROUP_REPLY)) peer.say(type, random.nextBytes(n))
            for (n in 0..16) for (step in 0..12) peer.say(FrameType.GROUP_REPLY, bytes(token(1)).copyOf(n) + step.toByte())
            peer.answers(); a.tidied()
            assertThat(nothing()).isTrue()
            assertThat(a.disk.saved.invitesOut).isEmpty()
        }
    }

    @Test fun `one way in for each asking, and only a good one`() = test {
        alone { a, _, peer ->
            peer.say(open(5)); peer.reply()
            assertThat(a.hall.accept(token(5), "Ann", false)).isTrue()
            assertThat(peer.reply().step).isEqualTo(GroupFrames.Step.LET_ME_IN)
            // Too old by this phone's clock.
            peer.say(GroupFrames.Reply(token(5), GroupFrames.Step.WAY_IN, way(1, a.phone.clock - 1)).frame()!!)
            until { a.disk.saved.invitesIn.single().news == InviteIn.News.LAPSED }
            repeat(20) { peer.say(GroupFrames.Reply(token(5), GroupFrames.Step.WAY_IN, way(it, a.phone.clock + HOUR)).frame()!!) }
            peer.answers(); a.engine.onThread { }
            assertThat(a.disk.saved.links).isEmpty()
            a.later(6 * 60_000)
            assertThat(peer.reply().step).isEqualTo(GroupFrames.Step.LET_ME_IN)
            repeat(20) { peer.say(GroupFrames.Reply(token(5), GroupFrames.Step.WAY_IN, way(it, a.phone.clock + HOUR)).frame()!!) }
            until { a.disk.saved.links.size == 1 }
            peer.answers(); a.tidied()
            assertThat(a.disk.saved.links.single().key.contentEquals(way(0, 0).secret)).isTrue()
        }
    }

    @Test fun `into this phone's own group, or as somebody else's`() = test {
        alone { a, _, peer ->
            a.group = a.hall.start("Mine", "Ann")!!.id
            val mine = a.way()
            peer.say(open(5)); peer.reply()
            a.book.invited(token(6), "somebody else", "Theirs")
            a.hall.accept(token(5), "Ann", false); a.hall.accept(token(6), "Ann", false)
            peer.reply()
            // Of somebody else's nothing is said here, nor heard.
            peer.say(open(6)); peer.say(GroupFrames.Reply(token(6), GroupFrames.Step.WAY_IN, way(3, a.phone.clock + HOUR)).frame()!!)
            peer.say(GroupFrames.Invited(token(6), false, "").frame()!!)
            peer.say(GroupFrames.Reply(token(5), GroupFrames.Step.WAY_IN, way(2, a.phone.clock + HOUR, mine.address)).frame()!!)
            until { a.disk.saved.invitesIn.any { it.token == token(5) && it.state == InviteIn.State.OVER && it.news == InviteIn.News.CLOSED } }
            assertThat(a.disk.saved.invitesIn.single { it.token == token(6) }.state).isEqualTo(InviteIn.State.JOINING)
            assertThat(a.disk.saved.groups).hasSize(1)
        }
    }

    @Test fun `without end`() = test {
        alone { a, engine, peer ->
            val rung = AtomicInteger()
            val listens = scope.launch { a.hall.invited.collect { rung.incrementAndGet() } }
            val names = listOf("\u202eHiking\u0000\n", "A".repeat(40), "\ud83e\udd8a".repeat(9), "\u05d0\u05d1")
            for (name in names) peer.say(FrameType.GROUP_INVITE, bytes(token(1000 + names.indexOf(name))) + 1 + name.toByteArray().let { byteArrayOf(it.size.toByte()) + it })
            repeat(1_000) { peer.say(open(1)) }
            repeat(1_000) { peer.say(open(it)) }
            peer.answers()
            until { runBlocking { a.engine.onThread { } }; a.disk.saved.invitesIn.size == 20 }
            a.disk.saved.invitesIn.forEach { assertThat(it.groupName).isEqualTo(cleanName(it.groupName)) }
            // Asked and taken back over and over, it stops being written down.
            val writes = AtomicInteger(); a.disk.wrote = { writes.incrementAndGet() }
            repeat(300) { peer.say(GroupFrames.Invited(token(it), false, "").frame()!!); peer.say(open(5_000 + it)); peer.say(GroupFrames.Invited(token(5_000 + it), false, "").frame()!!); peer.answers(); a.engine.onThread { } }
            assertThat(writes.get()).isLessThan(200)
            assertThat(rung.get()).isAtMost(70)
            assertThat(engine.underWay()).isLessThan(60)
            assertThat(a.engine.underWay()).isLessThan(60)
            assertThat(a.phone.logged.none { "Exception" in it }).isTrue()
            listens.cancel()
        }
    }

    @Test fun `somebody who keeps asking to be let in`() = test {
        alone { a, engine, peer ->
            a.group = a.hall.start("Mine", "Ann")!!.id
            assertThat(a.hall.invite(a.group, listOf(engine.contacts.value.single().contact.id))).isTrue()
            val token = GroupFrames.Invited.of(peer.next().body)!!.token
            assertThat(a.disk.saved.invitesOut.single().state).isEqualTo(InviteOut.State.UNSENT)
            val ways = List(30) { peer.say(GroupFrames.Reply(token, GroupFrames.Step.LET_ME_IN).frame()!!); peer.reply().wayIn!!.encode() }
            assertThat(ways.distinct()).hasSize(1)
            assertThat(a.now.people).hasSize(2)
            // And if each lapses, not for ever on one day.
            repeat(40) {
                a.phone.clock += 24 * HOUR + 1; a.tidied()
                peer.say(GroupFrames.Reply(token, GroupFrames.Step.LET_ME_IN).frame()!!); peer.answers(); a.engine.onThread { }
            }
            assertThat(a.now.nextNumber).isAtMost(23)
        }
    }

    // ---- beside an older version ----

    @Test fun `with somebody who knows of no groups the line is as it was, but for one bit`() = test {
        suspend fun said(aside: Boolean, bits: Int?): List<Pair<FrameType, List<Byte>>> {
            val one = Somebody("Ann").on()
            val phone = Phone(aside = if (aside) one.hall else Aside.None, pingEveryMs = 1_000, deadAfterMs = 1_000_000)
            one.hall.pairs = phone.engine
            lateinit var all: List<Pair<FrameType, List<Byte>>>
            withPeer(phone) { _, peer ->
                val first = peer.any()
                assertThat(first.type to first.body.single().toInt()).isEqualTo(FrameType.CAN to if (aside) 3 else 1)
                if (bits != null) peer.say(FrameType.CAN, byteArrayOf(bits.toByte()))
                val id = phone.only.contact.id
                one.group = one.hall.start("Mine", "Ann")!!.id
                one.hall.invite(one.group, listOf(id))
                one.book.invited(token(9), id, "Theirs"); one.hall.accept(token(9), "Ann", false)
                peer.start(7); peer.say(FrameType.VOICE, byteArrayOf(1)); peer.say(FrameType.VOICE_END, byteArrayOf(0, 0, 0, 1))
                peer.offer(8, 2)
                // One after the other, or either could come first.
                val answers = peer.rest()
                phone.engine.sendFile(id, Kind.TEXT, "hello".toByteArray(), 0, 1_000)
                one.tidied(); one.later(6 * 60_000)
                // Nor is anything answered to what they should not know of.
                // What a text goes by is made up each time, and how old it is differs.
                all = (answers + peer.rest()).map { it.type to if (it.type == FrameType.TEXT_OFFER) it.body.toList().subList(8, 12) else it.body.toList() }
                if (aside) {
                    until { phone.only.knowsGroups == false }
                    assertThat(askedInto(one.group, one.book.records.value, phone.engine.contacts.value).single().how).isEqualTo(Asked.How.NEEDS_NEWER)
                }
            }
            one.off()
            return all
        }
        val before = said(aside = false, bits = 1)
        assertThat(before.map { it.first }).contains(FrameType.TEXT_OFFER)
        assertThat(said(aside = true, bits = 1)).isEqualTo(before)
        assertThat(said(aside = true, bits = null)).isEqualTo(said(aside = false, bits = null))
    }

    @Test fun `an app without groups makes nothing of the new bit`() = test {
        val new = Whole("Sam").on()
        val old = Phone(); old.engine.start()
        val id = new.pairs.invite("Old")
        val way = Invite.parse(new.contacts.single().contact.invite.encode())!!
        until { directory[way.address] != null }
        old.engine.join(way, "Sam")
        until { new.contacts.single().let { it.knowsGroups == false } && old.engine.takesLive(old.only.contact.id) }
        new.hosts(); new.desk.invite(new.one.group, listOf(id))
        until { new.asked() == listOf("Old NEEDS_NEWER") }
        new.pairs.sendFile(id, Kind.TEXT, "one".toByteArray(), 0, 1); old.engine.sendFile(old.only.contact.id, Kind.TEXT, "two".toByteArray(), 0, 1)
        until { listOf(new.pairs, old.engine).all { e -> e.notes.notes.value.let { n -> n.size == 2 && n.all { it.whole && (!it.mine || it.delivered) } } } }
        assertThat(new.pairs.takesLive(id)).isTrue()
        // They get a newer one, and it goes.
        old.engine.stop()
        until { new.asked() == listOf("Old NOT_TOLD") }
        val a = Whole("Ann", people = old.store).on()
        until { a.rows.size == 1 && new.asked() == listOf("Old WAITING") }
    }

    // ---- what is written down ----

    @Test fun `what an earlier version wrote is read, and nothing new is written that is not used`() {
        val out = InviteOut("t", "g", "c"); val into = InviteIn("t", "c", "Hiking", 5)
        assertThat(out.toJson().has("number")).isFalse()
        assertThat(into.toJson().let { it.has("news") || it.has("seen") }).isFalse()
        val all = GroupRecords(
            invitesOut = listOf(out, out.copy(state = InviteOut.State.DONE, number = 4)),
            invitesIn = InviteIn.News.entries.flatMap { listOf(into.copy(news = it), into.copy(state = InviteIn.State.OVER, news = it, seen = true)) },
        )
        assertThat(GroupRecords.fromText(all.toText())).isEqualTo(all)
        // Nor what is there for somebody incognito.
        assertThat(into.toJson().let { it.has("way") || it.has("good") || it.has("there") }).isFalse()
        assertThat(GroupRecord("g", "Hiking", false).toJson().let { it.has("masked") || it.has("refusedAt") }).isFalse()
        val tried = GroupRecords(invitesIn = listOf(into.copy(state = InviteIn.State.OVER, news = InviteIn.News.ALREADY_INCOGNITO, way = "x", good = true, there = "g")), groups = listOf(GroupRecord("g", "Hiking", false, refusedAt = 7)))
        assertThat(GroupRecords.fromText(tried.toText())).isEqualTo(tried)
    }

    @Test fun `that a contact came in incognito is forgotten also where it was written down`() {
        val done = InviteOut("t", "g", "c", InviteOut.State.DONE)
        val disk = Disk(GroupRecords(invitesOut = listOf(done, done.copy(token = "u", number = 4), done.copy(token = "v", state = InviteOut.State.WAITING))))
        GroupBook(disk) { 5 }.apply { load() }.clear(settled = false)
        assertThat(disk.saved.invitesOut.map { it.token }).containsExactly("u", "v")
    }

    @Test fun `nothing is written in the log but what happened`() = test {
        val (s, a) = two()
        s.asks(a); a.joins(); a.isIn()
        val told = s.records.let { r -> r.invitesOut.flatMap { listOf(it.token, it.contactId) } + r.groups.flatMap { listOf(it.id, it.address, it.name) } } + "Ann" + "Sam"
        for (line in s.one.phone.logged + a.one.phone.logged) for (what in told) assertThat(line).doesNotContain(what)
    }
}
