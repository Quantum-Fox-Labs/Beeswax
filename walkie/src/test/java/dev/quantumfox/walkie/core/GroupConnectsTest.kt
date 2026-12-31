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
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Two of a group become contacts, and the host's phone passes it on or is one of the two: whole phones, each with its contacts and its groups. */
class GroupConnectsTest : GroupPhonesTest() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    @After fun over() = scope.cancel()

    private class People(@Volatile var saved: List<Contact> = emptyList()) : ContactStore {
        @Volatile var full = false
        @Volatile var closed = false
        @Volatile var wrote: () -> Unit = {}
        override fun load(): List<Contact> { if (closed) throw java.security.ProviderException("busy"); return saved }
        override fun save(contacts: List<Contact>) { if (full) throw IOException("No space left on device"); saved = contacts.toList(); wrote() }
    }

    /** A phone as the app has it. */
    private inner class Whole(val name: String, disk: Disk = Disk(), notes: MemoryNotes = MemoryNotes(), val people: People = People(), private val said: MemoryNotes = MemoryNotes()) {
        val one = Somebody(name, disk, notes)
        val disk get() = one.disk
        private val line = Phone(notes = said, made = { p ->
            WalkieEngine(p.net, people, said, p.ear, p.faces, { one.phone.clock }, one.phone::elapsed, 1_000, 1_000_000, { Backoff(20, 100) }, aside = one.hall, log = { p.logged += it })
        })
        val pairs = line.engine.also { one.hall.pairs = it }
        val pairNet get() = line.net
        val groupNet get() = one.phone.net
        val desk = GroupDesk(one.book, one.hall, one.engine, scope, { true }, { Backoff(5, 10) }, 10_000, { one.phone.logged += it })
        val rung = AtomicInteger()
        private val following = scope.launch { desk.invited.collect { rung.incrementAndGet() } }

        val records get() = one.disk.saved
        val asks get() = records.asks
        val ask get() = asks.single()
        val contacts get() = pairs.contacts.value
        val contact get() = contacts.single().contact
        val rows get() = asksHere(one.book.records.value)
        val number get() = one.number
        /** As its page shows it. */
        fun how(other: Whole) = groupStates(one.book.records.value, one.engine.contacts.value, one.hall.now.value).first { it.contact.id == one.group }.group!!.connects[one.now.people.firstOrNull { it.name == other.name || it.name == other.mask }?.number]?.how
        /** What its page offers about [other]. */
        fun offers(other: Whole) = groupStates(one.book.records.value, one.engine.contacts.value, one.hall.now.value).first { it.contact.id == one.group }.group!!.doing(other.number)
        var mask = ""

        suspend fun on() = apply { pairs.start(); desk.start(); desk.open(); scope.launch { desk.follow(pairs.contacts) } }
        suspend fun off() { desk.stop(); pairs.stop(); following.cancel() }
        /** The same phone, turned off and on. */
        fun again() = Whole(name, Disk(disk.saved), one.notes, People(people.saved), said).also { it.one.phone.clock = one.phone.clock; it.one.phone.ahead = one.phone.ahead; it.one.group = one.group; it.mask = mask }
        suspend fun asks(other: Whole) = desk.ask(one.group, other.number)
        suspend fun allows() = desk.allow(rows.single().id)
        suspend fun refuses() = desk.refuse(rows.single().id)
        suspend fun tidied() { pairs.onThread { }; one.tidied() }
        suspend fun later(ms: Long) { one.phone.clock += ms; one.later(ms) }
        fun lose() { groupNet.cutEverything(); pairNet.cutEverything() }
        fun online(yes: Boolean) { for (net in listOf(groupNet, pairNet)) { net.online.value = if (yes) (Random.nextInt(2, 1_000_000)) else null; net.cutEverything() } }
        override fun toString() = "$name: ${contacts.map { "${it.contact.name} ${it.contact.role} met=${it.contact.met} ${it.status}" }} ${asks.map { "${it.from}>${it.to} ${it.state} ${it.contactId.isNotEmpty()} ${it.met}" }}"
    }

    private suspend fun Whole.takes(other: Whole, mask: String? = null) = other.also {
        val way = one.way()
        until { directory[way.address] != null }
        it.mask = mask.orEmpty()
        it.one.group = it.desk.join(way, mask ?: it.name, incognito = mask != null).groupId!!
        until { it.one.there && it.records.link(it.one.group)?.oldKey == null }
    }
    /** Sam, who hosts, Ann and Bob. */
    private suspend fun three(vararg names: String = arrayOf("Ann", "Bob")): List<Whole> {
        val s = Whole("Sam").on()
        s.one.group = s.desk.make("Hiking", "Sam").groupId!!
        val all = listOf(s) + names.map { s.takes(Whole(it).on()) }
        until { all.all { it.one.now.present.size == all.size } }
        return all
    }
    private suspend fun met(a: Whole, b: Whole) {
        until { listOf(a, b).all { w -> w.contacts.size == 1 && w.contacts.all { it.contact.met && it.contact.oldKey == null && it.status == LinkStatus.CONNECTED } } }
        assertThat(a.contact.address).isEqualTo(b.contact.address)
        assertThat(a.contact.code).isEqualTo(b.contact.code)
        assertThat(a.contact.code).isNotEmpty()
    }
    private suspend fun over(vararg all: Whole) = until { all.all { w -> w.asks.all { it.state == AskRecord.State.DONE && it.contactId.isEmpty() && it.privateKeys == null && it.publicKeys == null && it.sealedAnswer == null } } }
    private fun long(ms: Long = 60_000, block: suspend () -> Unit) = runBlocking { withTimeout(ms) { block() } }

    // ---- the whole way ----

    @Test fun `asked, shown, allowed, and both have a contact`() = test {
        val (s, a, b) = three()
        assertThat(a.how(b)).isEqualTo(Connecting.How.CAN)
        assertThat(a.how(s)).isEqualTo(Connecting.How.CAN)
        assertThat(a.how(a)).isNull()
        assertThat(a.asks(b)).isNull()
        assertThat(a.how(b)).isEqualTo(Connecting.How.ASKED)
        assertThat(a.asks(b)).isEqualTo(GroupProblem.OVER)
        assertThat(a.asks(a)).isEqualTo(GroupProblem.OVER)
        until { b.rows.size == 1 && b.rung.get() == 1 }
        b.rows.single().let { assertThat(listOf(it.from, it.groupName, it.incognito, it.youIncognito, it.counts)).containsExactly("Ann", "Hiking", false, false, true).inOrder() }
        assertThat(b.how(a)).isEqualTo(Connecting.How.ASKS_YOU)
        // The host's phone only passes it on, and its owner sees nothing.
        assertThat(s.rows).isEmpty(); assertThat(s.rung.get()).isEqualTo(0)
        assertThat(b.desk.asksSeen(listOf(b.rows.single().id))).isNull()
        assertThat(b.rows.single().counts).isFalse()
        assertThat(directory).hasSize(1)

        assertThat(b.allows()).isNull()
        assertThat(b.rows).isEmpty()
        met(a, b); over(s, a, b)
        assertThat(a.contact.name).isEqualTo("Bob"); assertThat(b.contact.name).isEqualTo("Ann")
        assertThat(s.contacts).isEmpty()
        for (w in listOf(a, b)) { assertThat(w.contact.throughGroup).isTrue(); assertThat(w.contact.through).isEqualTo("Hiking"); assertThat(w.contact.waitsFor).isNull(); assertThat(w.contact.codeChecked).isFalse() }
        assertThat(a.how(b)).isEqualTo(Connecting.How.CONNECTED); assertThat(b.how(a)).isEqualTo(Connecting.How.CONNECTED)
        assertThat(directory).hasSize(2)
        assertThat(s.people.saved).isEmpty()

        // From here on it has nothing to do with the group.
        assertThat(a.desk.leave(a.one.group, delete = true)).isNull()
        assertThat(s.desk.end(s.one.group)).isNull()
        until { b.one.now.state == GroupRecord.State.ENDED }
        a.tidied(); b.tidied(); b.later(30 * 24 * HOUR); a.later(30 * 24 * HOUR)
        met(a, b)
        assertThat(a.asks).isEmpty(); assertThat(b.asks).isEmpty()
        assertThat(a.pairs.sendFile(a.contact.id, Kind.TEXT, "hello".toByteArray(), 0, a.one.phone.clock)).isTrue()
        until { b.pairs.notes.notes.value.any { it.kind == Kind.TEXT && it.whole } }
        // And it is still known how it came about.
        a.off(); val later = a.again().on()
        until { later.contacts.size == 1 }
        assertThat(later.contact.throughGroup).isTrue()
    }

    @Test fun `the host asks, and is asked`() = test {
        val (s, a, b) = three()
        assertThat(s.asks(a)).isNull()
        until { a.rows.size == 1 && s.ask.state == AskRecord.State.ASKED }
        assertThat(a.rows.single().from).isEqualTo("Sam")
        assertThat(s.how(a)).isEqualTo(Connecting.How.ASKED)
        a.allows(); met(s, a); over(s, a)
        assertThat(b.asks).isEmpty()
        assertThat(b.asks(s)).isNull()
        until { s.rows.size == 1 && s.rung.get() == 1 && b.ask.state == AskRecord.State.ASKED }
        assertThat(s.how(b)).isEqualTo(Connecting.How.ASKS_YOU)
        assertThat(s.allows()).isNull()
        until { s.contacts.size == 2 && s.contacts.all { it.contact.met } && b.contacts.size == 1 && b.contact.met }
        over(s, a, b)
        assertThat(s.contacts.map { it.contact.name }).containsExactly("Ann", "Bob")
        assertThat(b.contact.name).isEqualTo("Sam")
        assertThat(s.how(a)).isEqualTo(Connecting.How.CONNECTED); assertThat(s.how(b)).isEqualTo(Connecting.How.CONNECTED)
    }

    @Test fun `each of the three is away for days at every step`() = long {
        var (s, a, b) = three()
        s.off(); b.off()
        assertThat(a.asks(b)).isNull()
        assertThat(a.how(b)).isEqualTo(Connecting.How.ASKED)
        for (w in listOf(s, a, b)) w.one.phone.clock += 24 * HOUR
        a.off(); s = s.again().on(); a = a.again().on()
        until { a.ask.state == AskRecord.State.ASKED && s.ask.state == AskRecord.State.TO_ASK }
        a.off()
        for (w in listOf(s, a, b)) w.one.phone.clock += 24 * HOUR
        b = b.again().on()
        until { b.rows.size == 1 && s.ask.state == AskRecord.State.ASKED }
        s.off(); b.off(); b = b.again().on()
        // Allowed with nobody there. It says for whom it waits.
        b.allows()
        until { b.contacts.size == 1 && b.ask.state == AskRecord.State.TO_ALLOW }
        assertThat(b.contact.waitsFor).isEqualTo(WaitsFor("Ann", "Hiking"))
        assertThat(b.how(a)).isEqualTo(Connecting.How.WAITING)
        val sealed = b.ask.sealedAnswer!!
        for (w in listOf(s, a, b)) w.one.phone.clock += 24 * HOUR
        b.off(); b = b.again().on()
        s = s.again().on()
        until { s.ask.state == AskRecord.State.TO_ALLOW && b.ask.state == AskRecord.State.DONE }
        // As it was sealed the first time.
        assertThat(s.ask.sealedAnswer).isEqualTo(sealed)
        b.off(); s.off(); s = s.again().on()
        for (w in listOf(s, a, b)) w.one.phone.clock += 24 * HOUR
        a = a.again().on()
        until { a.contacts.size == 1 && s.ask.state == AskRecord.State.DONE }
        assertThat(a.contact.met).isFalse()
        assertThat(a.contact.waitsFor).isEqualTo(WaitsFor("Bob", "Hiking"))
        s.off(); b = b.again().on()
        met(a, b)
        assertThat(b.contacts).hasSize(1)
        until { b.ask.met }
    }

    @Test fun `it works without a network, and the contact is made once there is one`() = test {
        val (s, a, b) = three()
        a.asks(b); until { b.rows.size == 1 }
        b.online(false)
        assertThat(b.allows()).isNull()
        assertThat(b.rows).isEmpty()
        assertThat(b.how(a)).isEqualTo(Connecting.How.WAITING)
        b.tidied(); assertThat(b.contacts).isEmpty(); assertThat(b.ask.state).isEqualTo(AskRecord.State.ALLOWING)
        b.pairNet.failing.set(1); b.online(true)
        b.tidied(); until { b.one.phone.logged.any { "Ask: no contact, IOException" in it } }
        until { runBlocking { b.tidied() }; b.contacts.isNotEmpty() }
        met(a, b); over(s, a, b)
    }

    // ---- no ----

    @Test fun `declined, and whoever asked sees and may do what they would if nobody had answered`() = test {
        val (s, a, b) = three()
        a.asks(b); until { b.rows.size == 1 }
        assertThat(b.refuses()).isNull()
        assertThat(b.rows).isEmpty()
        assertThat(b.refuseOnce()).isEqualTo(GroupProblem.OVER)
        until { s.ask.state == AskRecord.State.TO_REFUSE && b.ask.state == AskRecord.State.DONE }
        assertThat(s.ask.publicKeys).isNull()
        a.tidied(); a.later(6 * 60_000); delay(50)
        assertThat(a.ask.state).isEqualTo(AskRecord.State.ASKED)
        assertThat(a.how(b)).isEqualTo(Connecting.How.ASKED)
        // Whoever declined can ask themselves.
        assertThat(b.how(a)).isEqualTo(Connecting.How.CAN)
        assertThat(listOf(s, a, b).flatMap { it.contacts }).isEmpty()
        // The host's last: whoever still has the question asks it anew on their next line if the host has none any more.
        for (w in listOf(a, b, s)) w.later(7 * 24 * HOUR + 1)
        assertThat(listOf(s, a, b).flatMap { it.asks }).isEmpty()
        assertThat(a.how(b)).isEqualTo(Connecting.How.CAN)
        a.asks(b); until { b.rows.size == 1 }
        assertThat(directory).hasSize(1)
    }
    private suspend fun Whole.refuseOnce() = desk.refuse(ask.id)

    /** All that comes to a phone whose owner has asked, over days and new lines. */
    private suspend fun hears(answer: suspend (Whole) -> Unit): List<String> {
        val s = Whole("Sam").on(); s.one.group = s.desk.make("Hiking", "Sam").groupId!!
        val b = s.takes(Whole("Bob").on())
        val way = s.one.way()
        val heard = mutableListOf<String>()
        fun Peer.asks(id: Int, to: Int) = say(GroupFrames.Ask("%016x".format(id), GroupFrames.What.ASK, to, Handover.newKeys().public).frame()!!)
        suspend fun Peer.listens() { heard += rest().filter { it.type != FrameType.PONG }.map { "${it.type} ${if (it.type == FrameType.GROUP_ASK) GroupFrames.Ask.of(it.body)!!.let { ask -> "${ask.id} ${ask.what} ${ask.other}" } else ""}" } }
        caller(way).run {
            val number = s.one.now.present.last().number
            asks(1, b.number); listens()
            until { b.rows.size == 1 }
            answer(b)
            until { b.ask.state != AskRecord.State.TO_REFUSE && s.pairs.contacts.value.isEmpty() }
            listens()
            // Whether it says it again, asks anew, or fills up all its places.
            asks(1, b.number); asks(2, b.number); asks(3, GroupBook.HOST); listens()
            s.later(6 * 60_000); listens()
            say(GroupFrames.Ask("%016x".format(1), GroupFrames.What.NOT_POSSIBLE, b.number).frame()!!); say(GroupFrames.Ask("%016x".format(1), GroupFrames.What.GOT_IT, b.number).frame()!!)
            listens()
            assertThat(number).isEqualTo(3)
        }
        b.off(); s.off()
        return heard
    }
    @Test fun `on the line nothing tells a no from silence`() = long {
        val silent = hears { }
        val refused = hears { it.refuses() }
        assertThat(silent.filter { "GROUP_ASK" in it }).containsExactly(
            "GROUP_ASK 0000000000000001 GOT_IT 2", "GROUP_ASK 0000000000000001 GOT_IT 2", "GROUP_ASK 0000000000000003 GOT_IT 1",
        ).inOrder()
        assertThat(refused).isEqualTo(silent)
    }

    // ---- both at once ----

    @Test fun `both ask at once, and it is one contact each`() = long {
        for (pair in listOf(1 to 2, 0 to 1, 1 to 0)) {
            val all = three(); val (x, y) = all[pair.first] to all[pair.second]
            all.forEach { it.online(false) }
            assertThat(x.asks(y)).isNull(); assertThat(y.asks(x)).isNull()
            all.forEach { it.online(true) }
            met(x, y)
            delay(100); all.forEach { it.tidied(); it.later(6 * 60_000) }; delay(100)
            met(x, y)
            assertWithMessage("$pair").that(all.sumOf { it.rows.size }).isEqualTo(0)
            assertThat(directory).hasSize(2)
            all.forEach { it.off() }
            directory.clear()
        }
    }

    @Test fun `asked by somebody who is waiting for an answer, it is that one that is allowed`() = test {
        val (s, a, b) = three()
        a.asks(b); until { b.rows.size == 1 }
        assertThat(b.asks(a)).isNull()
        met(a, b); over(s, a, b)
        assertThat(b.asks).hasSize(1)
    }

    @Test fun `whoever has declined asks later, and that is a yes to the first`() = test {
        val (s, a, b) = three()
        a.asks(b); until { b.rows.size == 1 }
        b.refuses(); until { s.ask.state == AskRecord.State.TO_REFUSE }
        assertThat(b.asks(a)).isNull()
        met(a, b)
        assertThat(a.rows).isEmpty()
    }

    // ---- it cannot be any more ----

    @Test fun `switched off, open ones go everywhere, and what was allowed arrives`() = long {
        val (s, a, b, c) = three("Ann", "Bob", "Cid")
        a.asks(b); b.asks(c); a.asks(s)
        until { b.rows.size == 1 && c.rows.size == 1 && s.rows.size == 1 }
        // Allowed, and on its way to somebody who is not there.
        b.online(false)
        c.allows(); until { s.asks.any { it.state == AskRecord.State.TO_ALLOW } && c.ask.state == AskRecord.State.DONE }
        assertThat(s.desk.mayAsk(s.one.group, false)).isNull()
        assertThat(s.one.now.mayAsk).isFalse(); assertThat(s.one.now.queue).isTrue()
        assertThat(s.rows).isEmpty()
        until { a.how(b) == null && a.how(s) == null }
        assertThat(a.asks(b)).isEqualTo(GroupProblem.OVER)
        b.online(true)
        met(b, c)
        until { b.rows.isEmpty() && b.how(a) == null }
        assertThat(s.asks.map { it.state }.toSet()).isEqualTo(setOf(AskRecord.State.DONE))
        // On again, it can be asked at once.
        s.desk.mayAsk(s.one.group, true)
        until { a.how(b) == Connecting.How.CAN }
        assertThat(a.asks(b)).isNull()
        until { b.rows.size == 1 }
        assertThat(a.desk.mayAsk(a.one.group, false)).isEqualTo(GroupProblem.OVER)
    }

    @Test fun `switched off before an allowed one has reached the host, and nothing is left hanging`() = test {
        val (s, a, b) = three()
        a.asks(b); until { b.rows.size == 1 }
        b.groupNet.online.value = null; b.groupNet.cutEverything()
        b.allows(); until { b.contacts.size == 1 && b.ask.state == AskRecord.State.TO_ALLOW }
        s.desk.mayAsk(s.one.group, false)
        b.groupNet.online.value = 5
        until { b.contacts.isEmpty() && b.asks.isEmpty() && directory.size == 1 }
        assertThat(a.contacts).isEmpty()
    }

    /** What is left once [end] has happened to a question that was allowed while its asker was away. */
    private fun allowedAnd(end: suspend (List<Whole>) -> Unit) = test {
        val all = three(); val (s, a, b) = all
        a.asks(b); until { b.rows.size == 1 && a.ask.state == AskRecord.State.ASKED }
        a.online(false)
        b.allows(); until { b.contacts.size == 1 && b.ask.state == AskRecord.State.DONE && s.ask.state == AskRecord.State.TO_ALLOW }
        end(all)
        a.online(true)
        until { b.contacts.isEmpty() && b.people.saved.isEmpty() }
        delay(50); a.tidied()
        assertThat(a.contacts).isEmpty()
        assertThat(b.asks).isEmpty()
        until { a.asks.isEmpty() }
    }
    @Test fun `whoever asked is removed before it reached them`() = allowedAnd { (s, a) -> s.desk.remove(s.one.group, a.number, wipe = false) }
    @Test fun `whoever asked is removed and wiped before it reached them`() = allowedAnd { (s, a) -> s.desk.remove(s.one.group, a.number, wipe = true) }
    @Test fun `whoever asked leaves before it reached them`() = allowedAnd { (_, a) -> a.desk.leave(a.one.group, delete = true) }
    @Test fun `the group ends before it reached them`() = allowedAnd { (s) -> s.desk.end(s.one.group) }
    @Test fun `the group ends while whoever allowed it is away`() = allowedAnd { (s, _, b) -> b.online(false); s.desk.end(s.one.group); b.online(true) }
    @Test fun `it lapses before it reached them`() = allowedAnd { all ->
        // By the host's clock first.
        all.forEach { it.one.phone.clock += 6 * 24 * HOUR + 23 * HOUR }
        all[0].later(2 * HOUR); all[1].later(2 * HOUR)
    }

    @Test fun `whoever allowed it leaves, and it still arrives`() = test {
        val (s, a, b) = three()
        a.asks(b); until { b.rows.size == 1 && a.ask.state == AskRecord.State.ASKED }
        a.online(false)
        b.allows(); until { s.ask.state == AskRecord.State.TO_ALLOW && b.ask.state == AskRecord.State.DONE }
        b.desk.leave(b.one.group, delete = true)
        until { s.one.now.present.size == 2 }
        a.online(true)
        met(a, b)
    }

    @Test fun `questions go with whoever is out, and with the group`() = test {
        val (s, a, b, c) = three("Ann", "Bob", "Cid")
        a.asks(b); b.asks(c); c.asks(a); a.asks(s)
        until { a.rows.size == 1 && b.rows.size == 1 && c.rows.size == 1 && s.rows.size == 1 }
        s.desk.remove(s.one.group, a.number, wipe = false)
        assertThat(s.rows).isEmpty()
        until { a.asks.isEmpty() && b.rows.isEmpty() && c.rows.size == 1 && c.how(a) == null }
        assertThat(s.asks.map { it.from to it.to }).containsExactly(b.number to c.number)
        s.desk.end(s.one.group)
        assertThat(s.asks).isEmpty()
        until { b.asks.isEmpty() && c.asks.isEmpty() }
    }

    @Test fun `allowed and never reached the host before the group ended, and the contact goes`() = test {
        val (s, a, b) = three()
        a.asks(b); until { b.rows.size == 1 }
        b.groupNet.online.value = null; b.groupNet.cutEverything()
        b.allows(); until { b.contacts.size == 1 && b.ask.state == AskRecord.State.TO_ALLOW }
        assertThat(b.ask.said).isFalse()
        s.desk.end(s.one.group)
        b.groupNet.online.value = 7
        until { b.contacts.isEmpty() && b.asks.isEmpty() }
    }

    @Test fun `whoever allowed it removes the contact that waits`() = test {
        val (s, a, b) = three()
        a.asks(b); until { b.rows.size == 1 && a.ask.state == AskRecord.State.ASKED }
        a.online(false)
        b.allows(); until { s.ask.state == AskRecord.State.TO_ALLOW && b.ask.state == AskRecord.State.DONE }
        b.pairs.burn(b.contact.id)
        until { s.ask.state == AskRecord.State.TO_REFUSE && b.ask.let { it.state == AskRecord.State.DONE && it.contactId.isEmpty() } }
        a.online(true); until { a.one.there }
        a.tidied(); delay(50)
        assertThat(a.contacts).isEmpty(); assertThat(b.contacts).isEmpty()
        assertThat(a.how(b)).isEqualTo(Connecting.How.ASKED)
    }

    @Test fun `it arrived, but they never meet, and it goes on both phones`() = long {
        val (s, a, b) = three()
        a.asks(b); until { b.rows.size == 1 }
        a.pairNet.online.value = null
        b.allows(); until { a.contacts.size == 1 && s.ask.state == AskRecord.State.DONE && b.ask.state == AskRecord.State.DONE }
        s.desk.end(s.one.group)
        until { b.one.now.state == GroupRecord.State.ENDED && a.one.now.state == GroupRecord.State.ENDED }
        a.tidied(); b.tidied()
        assertThat(b.contacts).hasSize(1); assertThat(a.contacts).hasSize(1)
        b.off(); a.off()
        for (w in listOf(a, b)) w.one.phone.clock += 7 * 24 * HOUR + HOUR
        val (a2, b2) = a.again().on() to b.again().on()
        until { runBlocking { a2.tidied(); b2.tidied() }; a2.people.saved.isEmpty() && b2.people.saved.isEmpty() && a2.asks.isEmpty() && b2.asks.isEmpty() }
    }

    @Test fun `the keys are gone when the answer comes, and whoever gave it hears so`() = test {
        val (s, a, b) = three()
        a.asks(b); until { b.rows.size == 1 && a.ask.state == AskRecord.State.ASKED }
        a.later(7 * 24 * HOUR + 1); assertThat(a.asks).isEmpty()
        b.allows()
        until { b.asks.isEmpty() && b.contacts.isEmpty() && s.asks.isEmpty() }
        assertThat(a.contacts).isEmpty()
        until { directory.size == 1 }
    }

    // ---- trouble ----

    @Test fun `the contacts cannot be opened when the answer comes, or cannot be written down`() = long {
        val (s, a, b) = three()
        a.asks(b); until { b.rows.size == 1 && a.ask.state == AskRecord.State.ASKED }
        a.off()
        val shut = a.again(); shut.people.closed = true
        shut.desk.start(); shut.desk.open(); scope.launch { shut.pairs.start(); shut.desk.follow(shut.pairs.contacts) }
        until { shut.one.there }
        b.allows(); until { s.ask.state == AskRecord.State.TO_ALLOW }
        delay(100)
        assertThat(shut.ask.privateKeys).isNotNull(); assertThat(s.ask.state).isEqualTo(AskRecord.State.TO_ALLOW)
        shut.off()
        val full = shut.again(); full.people.full = true
        // The answer is not to come before the contacts are open, or it is said again only minutes later.
        full.groupNet.online.value = null; full.on(); full.one.hall.contactsAre(); full.groupNet.online.value = 1
        until { full.one.phone.logged.any { "Ask: not saved" in it } }
        assertThat(full.contacts).isEmpty(); assertThat(full.ask.privateKeys).isNotNull(); assertThat(s.ask.state).isEqualTo(AskRecord.State.TO_ALLOW)
        full.people.full = false
        s.one.later(6 * 60_000)
        met(full, b); over(s, full, b)
    }

    @Test fun `a full phone does nothing, says so, and is asked again`() = test {
        val (s, a, b) = three()
        a.disk.full = true
        assertThat(a.asks(b)).isEqualTo(GroupProblem.NOT_SAVED)
        assertThat(a.how(b)).isEqualTo(Connecting.How.CAN)
        a.disk.full = false; s.disk.full = true
        a.asks(b); until { s.one.phone.logged.any { "Ask: not saved" in it } }
        assertThat(a.ask.state).isEqualTo(AskRecord.State.TO_ASK)
        s.disk.full = false; b.disk.full = true
        a.later(6 * 60_000); until { b.one.phone.logged.any { "Ask: not saved" in it } }
        assertThat(b.rows).isEmpty()
        b.disk.full = false
        s.later(6 * 60_000); until { b.rows.size == 1 }
        b.disk.full = true
        assertThat(b.allows()).isEqualTo(GroupProblem.NOT_SAVED); assertThat(b.refuses()).isEqualTo(GroupProblem.NOT_SAVED)
        assertThat(b.desk.asksSeen(listOf(b.ask.id))).isEqualTo(GroupProblem.NOT_SAVED)
        assertThat(b.rows.single().counts).isTrue()
        b.disk.full = false; b.people.full = true
        assertThat(b.allows()).isNull()
        until { b.one.phone.logged.any { "Ask: no contact, NotSavedException" in it } }
        assertThat(b.contacts).isEmpty()
        b.people.full = false; b.tidied()
        met(a, b); over(s, a, b)
        s.disk.full = true; assertThat(s.desk.mayAsk(s.one.group, false)).isEqualTo(GroupProblem.NOT_SAVED); assertThat(s.one.now.mayAsk).isTrue(); s.disk.full = false
    }

    @Test fun `the host's phone finds that this one's clock is ahead`() = test {
        val (s, a, b) = three()
        a.one.phone.clock += 300 * 24 * HOUR
        a.asks(b); a.one.phone.clock -= 300 * 24 * HOUR; a.tidied()
        assertThat(a.ask.at).isAtMost(a.one.phone.clock)
        until { b.rows.size == 1 }; b.allows()
        met(a, b); over(s, a, b)
    }

    // ---- limits ----

    @Test fun `three open at a time, and one a week to the same person`() = long {
        val all = three("Ann", "Bob", "Cid", "Dan"); val (s, a, b, c) = all; val d = all[4]
        a.asks(b); a.asks(c); a.asks(d)
        assertThat(a.how(s)).isEqualTo(Connecting.How.TOO_MANY)
        assertThat(a.asks(s)).isEqualTo(GroupProblem.OVER)
        until { listOf(b, c, d).all { it.rows.size == 1 } }
        // A no frees nothing, for that would tell.
        b.refuses(); until { s.asks.any { it.state == AskRecord.State.TO_REFUSE } }
        a.tidied(); assertThat(a.how(s)).isEqualTo(Connecting.How.TOO_MANY)
        c.allows(); until { a.contacts.size == 1 && a.contact.met }
        assertThat(a.how(s)).isEqualTo(Connecting.How.CAN)
        until { s.asks.count { it.state == AskRecord.State.DONE } == 1 }
        assertThat(a.asks(s)).isNull(); until { s.rows.size == 1 }
        assertThat(a.asks(c)).isEqualTo(GroupProblem.OVER)
        all.forEach { it.later(7 * 24 * HOUR + 1) }
        assertThat(a.how(c)).isEqualTo(Connecting.How.CAN)
    }

    // ---- others' apps ----

    private fun Peer.ask(id: Int, what: GroupFrames.What, other: Int, rest: ByteArray = ByteArray(what.bytes)) = say(GroupFrames.Ask("%016x".format(id), what, other, rest).frame()!!)
    private fun Peer.heard(): List<String> = answers().filter { it.type == FrameType.GROUP_ASK }.map { GroupFrames.Ask.of(it.body)!! }.map { "${it.id.trimStart('0')} ${it.what} ${it.other}" }

    @Test fun `a changed app cannot ask for others, answer for others, or ask without end`() = test {
        val (s, a, b) = three()
        val way = s.one.way(); val mal = caller(way)
        until { a.one.now.present.size == 4 }
        mal.heard()
        val keys = Handover.newKeys().public
        // Unknown people, oneself, and more than three.
        mal.ask(1, GroupFrames.What.ASK, 9, keys); mal.ask(1, GroupFrames.What.ASK, 4, keys)
        assertThat(mal.heard()).isEmpty()
        mal.ask(1, GroupFrames.What.ASK, 1, keys); mal.ask(2, GroupFrames.What.ASK, 2, keys); mal.ask(3, GroupFrames.What.ASK, 3, keys)
        assertThat(mal.heard()).containsExactly("1 GOT_IT 1", "2 GOT_IT 2", "3 GOT_IT 3").inOrder()
        for (i in 4..60) mal.ask(i, GroupFrames.What.ASK, 1 + i % 3, keys)
        assertThat(mal.heard()).isEmpty()
        assertThat(s.asks).hasSize(3)
        // The answer is somebody else's to give.
        mal.ask(2, GroupFrames.What.ALLOW, 2); mal.ask(2, GroupFrames.What.NO, 2); mal.ask(77, GroupFrames.What.ALLOW, 2); mal.ask(2, GroupFrames.What.GOT_IT, 2); mal.ask(2, GroupFrames.What.NOT_POSSIBLE, 2)
        assertThat(mal.heard()).containsExactly("2 NOT_POSSIBLE 2", "2 GOT_IT 2", "4d NOT_POSSIBLE 2")
        until { a.rows.size == 1 && b.rows.size == 1 && s.rows.size == 1 }
        assertThat(s.asks.map { it.state }.toSet()).isEqualTo(setOf(AskRecord.State.ASKED))
        // The question of somebody else, by its id.
        a.asks(b); until { b.rows.size == 2 }
        val theirs = a.asks.single { it.from == a.number }
        mal.say(GroupFrames.Ask(theirs.id, GroupFrames.What.ASK, 3, keys).frame()!!); mal.say(GroupFrames.Ask(theirs.id, GroupFrames.What.ALLOW, 2, ByteArray(GroupFrames.What.ALLOW.bytes)).frame()!!)
        mal.heard()
        assertThat(s.asks.single { it.id == theirs.id }.state).isEqualTo(AskRecord.State.ASKED)
        // Allowed twice is allowed once.
        b.desk.allow(theirs.id); met(a, b)
        until { a.asks.single { it.id == theirs.id }.state == AskRecord.State.DONE }
    }

    @Test fun `keys that are none, and an answer that does not open`() = long {
        val (s, a) = three("Ann")
        val mal = caller(s.one.way()); until { a.one.now.present.size == 3 }
        mal.ask(1, GroupFrames.What.ASK, a.number, ByteArray(GroupFrames.What.ASK.bytes) { 5 })
        until { a.rows.size == 1 }; a.allows()
        until { a.one.phone.logged.any { "Ask: cannot be sealed" in it } && a.contacts.isEmpty() && a.ask.state == AskRecord.State.DONE }
        until { directory.size == 1 }
        assertThat(a.asks(a)).isEqualTo(GroupProblem.OVER)
        assertThat(a.desk.ask(a.one.group, 3)).isNull()
        val asked = GroupFrames.Ask.of(mal.first(FrameType.GROUP_ASK).body)!!.let { if (it.what == GroupFrames.What.ASK) it else GroupFrames.Ask.of(mal.first(FrameType.GROUP_ASK).body)!! }
        assertThat(asked.other).isEqualTo(a.number)
        mal.say(GroupFrames.Ask(asked.id, GroupFrames.What.GOT_IT, asked.other).frame()!!)
        mal.say(GroupFrames.Ask(asked.id, GroupFrames.What.ALLOW, asked.other, ByteArray(GroupFrames.What.ALLOW.bytes) { 3 }).frame()!!)
        generateSequence { mal.first(FrameType.GROUP_ASK) }.map { GroupFrames.Ask.of(it.body)!! }.first { it.what == GroupFrames.What.NOT_POSSIBLE && it.id == asked.id }
        mal.say(GroupFrames.Ask(asked.id, GroupFrames.What.GOT_IT, asked.other).frame()!!)
        until { s.asks.none { it.id == asked.id } && a.asks.none { it.id == asked.id } }
        assertThat(a.contacts).isEmpty()
        assertThat(a.how3()).isEqualTo(Connecting.How.CAN)
    }
    private fun Whole.how3() = one.book.records.value.connecting(one.now, 3)?.how

    @Test fun `a version that knows nothing of it, and it lapses`() = test {
        val (s, a) = three("Ann")
        caller(s.one.way()); until { a.one.now.present.size == 3 }
        assertThat(a.desk.ask(a.one.group, 3)).isNull(); assertThat(s.desk.ask(s.one.group, 3)).isNull()
        until { a.ask.state == AskRecord.State.ASKED }
        repeat(3) { s.later(6 * 60_000) }
        assertThat(s.asks.map { it.state }).containsExactly(AskRecord.State.TO_ASK, AskRecord.State.TO_ASK)
        s.later(7 * 24 * HOUR); a.later(7 * 24 * HOUR + 1)
        assertThat(s.asks).isEmpty(); assertThat(a.asks).isEmpty()
        assertThat(a.how3()).isEqualTo(Connecting.How.CAN)
    }

    @Test fun `a host that knows nothing of it, and it lapses`() = test {
        val a = Whole("Ann").on()
        val (host, id) = a.one.hostedByHand(); a.one.group = id
        host.say(trap()); until { a.one.there }
        assertThat(a.desk.ask(id, 1)).isNull()
        assertThat(GroupFrames.Ask.of(host.first(FrameType.GROUP_ASK).body)!!.what).isEqualTo(GroupFrames.What.ASK)
        a.later(6 * 60_000)
        assertThat(GroupFrames.Ask.of(host.first(FrameType.GROUP_ASK).body)!!.what).isEqualTo(GroupFrames.What.ASK)
        assertThat(a.one.book.records.value.connecting(a.one.now, 1)?.how).isEqualTo(Connecting.How.ASKED)
        a.later(7 * 24 * HOUR)
        assertThat(a.asks).isEmpty()
    }

    @Test fun `a host that puts itself in between, and the numbers are not the same`() = long {
        val a = Whole("Ann").on(); val b = Whole("Bob").on()
        fun hiking(you: Int) = GroupFrames.Group("Hiking", you, listOf(GroupFrames.Person(1, "Mal", host = true), GroupFrames.Person(2, "Ann"), GroupFrames.Person(3, "Bob")), true, true).frame()!!
        val (toA, atA) = a.one.hostedByHand(); a.one.group = atA; toA.say(hiking(2)); until { a.one.there }
        val (toB, atB) = b.one.hostedByHand(); b.one.group = atB; toB.say(hiking(3)); until { b.one.there }
        assertThat(a.desk.ask(atA, 3)).isNull()
        val asked = GroupFrames.Ask.of(toA.first(FrameType.GROUP_ASK).body)!!
        val own = Handover.newKeys()
        toB.say(GroupFrames.Ask(asked.id, GroupFrames.What.ASK, 2, own.public).frame()!!)
        until { b.rows.size == 1 }; b.allows()
        val answer = generateSequence { GroupFrames.Ask.of(toB.first(FrameType.GROUP_ASK).body)!! }.first { it.what == GroupFrames.What.ALLOW }
        val theirs = Invite.of(Handover.open(bytes(asked.id), 2, 3, own, answer.rest))!!
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).also { sockets += it }
        val mine = Invite(Base32.encode(Random(8).nextBytes(35)) + ".onion", Random(9).nextBytes(32), theirs.expiresAtMs)
        directory[mine.address] = server.localPort
        toA.say(GroupFrames.Ask(asked.id, GroupFrames.What.ALLOW, 3, Handover.seal(bytes(asked.id), 2, 3, asked.rest, mine.bytes())).frame()!!)
        val fromA = server.accept().also { sockets += it }
        Handshake.answer(fromA.getInputStream(), fromA.getOutputStream(), listOf(Handshake.Key(mine.secret, onlyHybrid = true)))
        until { directory[theirs.address] != null }
        val onB = Socket("127.0.0.1", directory[theirs.address]!!).also { sockets += it }
        Handshake.call(onB.getInputStream(), onB.getOutputStream(), theirs.secret)
        until { a.contacts.singleOrNull()?.contact?.met == true && b.contacts.singleOrNull()?.contact?.met == true }
        assertThat(a.contact.code).isNotEmpty(); assertThat(b.contact.code).isNotEmpty()
        assertThat(a.contact.code).isNotEqualTo(b.contact.code)
        for (w in listOf(a, b)) { assertThat(w.contact.throughGroup).isTrue(); assertThat(w.contact.codeChecked).isFalse() }
    }

    private suspend fun WalkieEngine.tidied() = onThread { WalkieEngine::class.java.getDeclaredMethod("tidy").run { isAccessible = true; invoke(this@tidied) }; Unit }

    @Test fun `an answer that says it is good for ever, and nobody is there`() = test {
        val a = Whole("Ann").on()
        val (host, id) = a.one.hostedByHand(); a.one.group = id
        host.say(trap()); until { a.one.there }
        a.desk.ask(id, 1)
        val asked = GroupFrames.Ask.of(host.first(FrameType.GROUP_ASK).body)!!
        val way = Invite(Base32.encode(Random(8).nextBytes(35)) + ".onion", Random(9).nextBytes(32), a.one.phone.clock + 20 * 365 * 24 * HOUR)
        host.say(GroupFrames.Ask(asked.id, GroupFrames.What.ALLOW, 1, Handover.seal(bytes(asked.id), 2, 1, asked.rest, way.bytes())).frame()!!)
        until { a.contacts.size == 1 && a.ask.met }
        a.one.phone.clock += 7 * 24 * HOUR + HOUR
        a.pairs.tidied()
        assertThat(a.people.saved).isEmpty()
    }

    @Test fun `met on this phone only, and turned away, and it goes once its time is over`() = test {
        val s = Whole("Sam").on(); s.pairs.invite("Ann")
        until { directory[s.contact.address] != null }
        fun half(id: String, ask: String, expires: Long) = Contact(id, id, Role.CALLER, s.contact.address, null, Random(1).nextBytes(32), Random(2).nextBytes(32), met = true, inviteExpiresAt = expires, hybrid = true, ask = ask, through = if (ask.isEmpty()) "" else "Hiking")
        val now = System.currentTimeMillis()
        val a = Whole("Ann", people = People(listOf(half("old", "0011223344556677", now - HOUR), half("new", "0011223344556688", now + HOUR), half("other", "", now - HOUR)))).on()
        until { a.contacts.all { it.status == LinkStatus.REFUSED } }
        a.pairs.tidied()
        assertThat(a.contacts.map { it.contact.id }).containsExactly("new", "other")
        assertThat(a.people.saved).hasSize(2)
    }

    // ---- the same question in two groups ----

    @Test fun `a question that is known from another group is one that nobody knows`() = long {
        val (s, a, b) = three()
        // Bob has become a contact of Ann's by a question in this group, and has another open.
        b.asks(a); until { a.rows.size == 1 }; val met = b.ask.id; a.allows(); met(a, b); over(s, a, b)
        val mal = caller(s.one.way()); until { b.one.now.present.size == 4 }
        mal.ask(1, GroupFrames.What.ASK, b.number, Handover.newKeys().public); until { b.rows.size == 1 }
        // Bob is somebody else in another group, and Cid only there. Whoever hosts that one was in the first as well.
        val c = Whole("Cid").on()
        val here = b.one.group
        val (toB, thereB) = b.one.hostedByHand(); toB.say(trap()); until { b.one.engine.begun(thereB) }
        val (toC, thereC) = c.one.hostedByHand(); toC.say(trap()); until { c.one.engine.begun(thereC) }
        fun Peer.hear(): List<String> {
            for (what in listOf(GroupFrames.What.ALLOW, GroupFrames.What.NOT_POSSIBLE, GroupFrames.What.ASK)) for (id in listOf(met, "%016x".format(1)))
                say(GroupFrames.Ask(id, what, 1, if (what == GroupFrames.What.ASK) Handover.newKeys().public else ByteArray(what.bytes)).frame()!!)
            return heard()
        }
        val ofC = toC.hear()
        assertThat(ofC.count { "NOT_POSSIBLE" in it }).isEqualTo(2); assertThat(ofC.count { "GOT_IT" in it }).isEqualTo(3)
        assertThat(toB.hear()).isEqualTo(ofC)
        // Each stays with its own group.
        until { b.rows.size == 2 }
        assertThat(b.rows.map { it.id }.toSet()).hasSize(2)
        assertThat(b.desk.refuse(b.rows.single { it.groupId == thereB }.id)).isNull()
        assertThat(b.rows.single().groupId).isEqualTo(here)
        assertThat(b.contacts.single().contact.met).isTrue()
        mal.ask(1, GroupFrames.What.GOT_IT, b.number)
        assertThat(b.desk.allow(b.rows.single().id)).isNull()
        until { b.contacts.size == 2 && s.asks.any { it.state == AskRecord.State.TO_ALLOW } }
        // What was refused there was said by the name it has on the line.
        assertThat(generateSequence { GroupFrames.Ask.of(toB.first(FrameType.GROUP_ASK).body)!! }.first { it.what == GroupFrames.What.NO }.id.length).isEqualTo(16)
    }

    // ---- what a changed host's phone cannot do ----

    @Test fun `one question of one's own allows one contact, however often the host asks back`() = long {
        val a = Whole("Ann").on()
        val (host, id) = a.one.hostedByHand(); a.one.group = id
        host.say(trap()); until { a.one.there }
        val made = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        a.people.wrote = { a.people.saved.forEach { made += it.id } }
        a.desk.ask(id, 1)
        for (i in 1..12) { host.ask(i, GroupFrames.What.ASK, 1, Handover.newKeys().public); host.ask(i, GroupFrames.What.NOT_POSSIBLE, 1) }
        host.answers()
        host.ask(99, GroupFrames.What.ASK, 1, Handover.newKeys().public)
        until { a.rows.size == 1 }
        until { runBlocking { a.tidied() }; a.contacts.isEmpty() && directory.size == 1 }
        assertThat(made.size).isAtMost(1)
        assertThat(a.asks.none { it.from == a.number && it.open }).isTrue()
        assertThat(a.how3From(1)).isEqualTo(Connecting.How.ASKS_YOU)
    }
    private fun Whole.how3From(number: Int) = one.book.records.value.connecting(one.now, number)?.how

    @Test fun `so many questions a day and no more, and no sound from a muted group`() = long {
        val a = Whole("Ann").on()
        val (host, id) = a.one.hostedByHand(); a.one.group = id
        host.say(trap()); until { a.one.there }
        assertThat(a.desk.mute(id, true)).isNull()
        fun round(from: Int) = (from until from + 40).forEach { host.ask(it, GroupFrames.What.ASK, 1, Handover.newKeys().public); host.ask(it, GroupFrames.What.NOT_POSSIBLE, 1) }
        round(1)
        // That one is gone is always answered.
        assertThat(host.heard().size).isEqualTo(40 + 30)
        a.later(24 * HOUR)
        host.ask(100, GroupFrames.What.ASK, 1, Handover.newKeys().public)
        assertThat(host.heard()).containsExactly("64 GOT_IT 1")
        until { a.rows.size == 1 }
        assertThat(a.rows.single().counts).isTrue()
        delay(100); assertThat(a.rung.get()).isEqualTo(0)
        assertThat(a.desk.mute(id, false)).isNull()
        host.ask(100, GroupFrames.What.NOT_POSSIBLE, 1); host.ask(101, GroupFrames.What.ASK, 1, Handover.newKeys().public)
        until { a.rung.get() == 1 }
    }

    @Test fun `two who agree on it cannot fill the host's file`() = long {
        val (s, a) = three("Ann")
        val one = caller(s.one.way()); val two = caller(s.one.way())
        until { a.one.now.present.size == 4 }
        for (i in 1..10) {
            one.ask(i, GroupFrames.What.ASK, 4, Handover.newKeys().public); one.answers()
            two.ask(i, GroupFrames.What.ALLOW, 3); two.answers()
            one.ask(i, GroupFrames.What.NOT_POSSIBLE, 4); one.answers()
        }
        assertThat(s.asks.map { it.state }).containsExactly(AskRecord.State.NOT_POSSIBLE, AskRecord.State.NOT_POSSIBLE, AskRecord.State.NOT_POSSIBLE)
        // Once the other says that it knows, there is room again.
        two.ask(1, GroupFrames.What.GOT_IT, 3); two.answers()
        one.ask(11, GroupFrames.What.ASK, 4, Handover.newKeys().public); one.answers()
        assertThat(s.asks.map { it.state }).contains(AskRecord.State.TO_ASK)
    }

    // ---- one after the other ----

    @Test fun `whoever has declined the host asks the host, and that is a yes to the first`() = test {
        val (s, a) = three("Ann")
        s.asks(a); until { a.rows.size == 1 }
        a.refuses(); until { s.ask.state == AskRecord.State.TO_REFUSE }
        assertThat(a.asks(s)).isNull()
        met(a, s); over(s, a)
        assertThat(s.rows).isEmpty(); delay(50); assertThat(s.rung.get()).isEqualTo(0)
    }

    @Test fun `both ask at once, and a phone cannot write down the second of two things`() = long {
        for (pair in listOf(1 to 2, 0 to 1)) {
            val all = three(); val (x, y) = all[pair.first] to all[pair.second]
            all.forEach { it.online(false) }
            x.asks(y); y.asks(x)
            // The question is there, and that it is allowed by one's own is not.
            fun stuck(w: Whole) = w.asks.any { it.to == w.number && it.state == AskRecord.State.ASKED }
            for (w in listOf(x, y)) w.disk.fails = { stuck(w) }
            all.forEach { it.online(true) }
            until { listOf(x, y).any(::stuck) }
            delay(100)
            assertThat(x.contacts.size + y.contacts.size).isEqualTo(0)
            for (w in listOf(x, y)) w.disk.fails = { false }
            all.forEach { it.tidied(); it.later(6 * 60_000) }
            met(x, y)
            all.forEach { it.off() }
            directory.clear()
        }
    }

    @Test fun `switched off and on while whoever was asked is away, and the question is gone there as well`() = test {
        val (s, a, b) = three()
        a.asks(b); until { b.rows.size == 1 && a.ask.state == AskRecord.State.ASKED }
        b.online(false)
        s.desk.mayAsk(s.one.group, false); until { a.how(b) == null }
        s.desk.mayAsk(s.one.group, true); until { a.how(b) == Connecting.How.CAN }
        val old = b.ask.id
        // A new one is not in the way of the old, nor the other way round.
        assertThat(a.asks(b)).isNull(); until { a.asks.last().state == AskRecord.State.ASKED }
        b.online(true)
        until { b.rows.singleOrNull()?.let { it.id != old } == true && s.asks.size == 1 }
        b.allows(); met(a, b); over(s, a, b)
    }

    @Test fun `switched off and on while whoever asked is away, and it is asked anew`() = test {
        val (s, a, b) = three()
        a.asks(b); a.asks(s); until { b.rows.size == 1 && s.rows.size == 1 && a.asks.all { it.state == AskRecord.State.ASKED } }
        a.online(false)
        s.desk.mayAsk(s.one.group, false); assertThat(s.rows).isEmpty()
        until { b.rows.isEmpty() && s.asks.isEmpty() }
        s.desk.mayAsk(s.one.group, true); until { b.how(a) == Connecting.How.CAN }
        assertThat(b.rows).isEmpty()
        a.online(true)
        until { b.rows.size == 1 && s.rows.size == 1 }
        b.allows(); met(a, b)
    }

    @Test fun `the host has allowed it without a network, switches it off, and it is seen through`() = test {
        val (s, a, b) = three()
        a.asks(s); until { s.rows.size == 1 && a.ask.state == AskRecord.State.ASKED }
        s.online(false)
        s.allows()
        s.desk.mayAsk(s.one.group, false)
        assertThat(s.ask.state).isEqualTo(AskRecord.State.ALLOWING)
        s.online(true)
        until { runBlocking { s.tidied() }; s.contacts.isNotEmpty() }
        met(s, a)
        assertThat(b.asks).isEmpty()
    }

    @Test fun `allowed without a network, and declined after all`() = test {
        val (s, a, b) = three()
        a.asks(b); until { b.rows.size == 1 && a.ask.state == AskRecord.State.ASKED }
        assertThat(b.offers(a)).containsExactly(Doing.ALLOW, Doing.DECLINE).inOrder()
        b.online(false); until { b.one.engine.contacts.value.all { it.status == LinkStatus.WAITING_FOR_NETWORK } }
        b.allows()
        assertThat(b.offers(a)).containsExactly(Doing.DECLINE)
        val stands = b.one.book.records.value.connecting(b.one.group, a.number)!!
        assertThat(stands.how).isEqualTo(Connecting.How.WAITING)
        assertThat(b.desk.refuse(stands.ask)).isNull()
        assertThat(b.desk.refuse(stands.ask)).isEqualTo(GroupProblem.OVER)
        assertThat(b.offers(a)).containsExactly(Doing.ASK)
        b.online(true)
        until { s.ask.state == AskRecord.State.TO_REFUSE }
        b.tidied(); delay(50)
        assertThat(listOf(s, a, b).sumOf { it.contacts.size }).isEqualTo(0)
        assertThat(a.how(b)).isEqualTo(Connecting.How.ASKED)
    }

    @Test fun `both ask at once, allowed without a network, declined after all, and no answer to one's own makes a contact`() = test {
        val (s, a, b) = three()
        a.online(false)
        a.asks(b); b.asks(a); until { b.ask.state == AskRecord.State.ASKED }
        // Theirs was first. Hers is with the host as well, and no contact can be made here.
        a.groupNet.online.value = 5
        until { a.asks.any { it.state == AskRecord.State.ALLOWING } && s.asks.map { it.state } == listOf(AskRecord.State.ASKED, AskRecord.State.TO_ASK) }
        assertThat(a.asks.single { it.from == a.number }.state).isEqualTo(AskRecord.State.CLOSED)
        a.online(false); until { a.offers(b) == listOf(Doing.DECLINE) }
        assertThat(a.desk.refuse(a.one.book.records.value.connecting(a.one.group, b.number)!!.ask)).isNull()
        assertThat(a.ask.state).isEqualTo(AskRecord.State.TO_REFUSE)
        assertThat(a.how(b)).isEqualTo(Connecting.How.CAN)
        a.online(true)
        // Bob's phone has allowed hers by itself, and hears that nothing comes of it.
        until { s.asks.isEmpty() && b.asks.isEmpty() && a.ask.state == AskRecord.State.DONE }
        until { b.contacts.isEmpty() && b.people.saved.isEmpty() && directory.size == 1 }
        all(s, a, b); delay(100)
        assertThat(listOf(s, a, b).sumOf { it.contacts.size }).isEqualTo(0)
        assertThat(listOf(s, a, b).sumOf { it.rows.size }).isEqualTo(0)
    }
    private suspend fun all(vararg all: Whole) { for (w in all) { w.tidied(); w.later(6 * 60_000) } }

    // ---- a contact that is gone ----

    @Test fun `one of the two removes the contact, and it does not say any more that there is one`() = test {
        val (s, a, b) = three()
        a.asks(b); until { b.rows.size == 1 }; b.allows(); met(a, b); over(s, a, b)
        until { a.how(b) == Connecting.How.CONNECTED && b.how(a) == Connecting.How.CONNECTED }
        a.pairs.burn(a.contact.id)
        until { a.contacts.isEmpty() && b.contacts.isEmpty() }
        until { a.how(b) == Connecting.How.LATELY && b.how(a) == Connecting.How.CAN }
        assertThat(a.offers(b)).containsExactly(Doing.ASK)
        assertThat(a.asks(b)).isEqualTo(GroupProblem.OVER)
        // The other one can ask, and that is as ever.
        assertThat(b.asks(a)).isNull()
        until { a.rows.size == 1 && a.rung.get() == 1 }
        a.allows(); met(a, b)
    }

    @Test fun `whoever allowed it removes the contact that waits, asks, and is seen to`() = test {
        val (s, a, b) = three()
        a.asks(b); until { b.rows.size == 1 }
        a.pairNet.online.value = null
        b.allows(); until { a.contacts.size == 1 && a.ask.met && b.ask.state == AskRecord.State.DONE }
        assertThat(a.how(b)).isEqualTo(Connecting.How.CONNECTED)
        b.pairs.burn(b.contact.id); until { b.how(a) == Connecting.How.CAN }
        assertThat(b.asks(a)).isNull()
        until { a.rows.size == 1 && a.rung.get() == 1 }
        assertThat(a.how(b)).isEqualTo(Connecting.How.ASKS_YOU)
        a.allows(); a.pairNet.online.value = 7
        until { runBlocking { a.tidied() }; b.contacts.singleOrNull()?.contact?.met == true && a.contacts.count { it.contact.met } == 1 }
        over(s, a, b)
    }

    /** [a] and [b] have met by the question of [a], and [b] had one of their own. Then the contact goes, and [b] can ask as anybody can. */
    private suspend fun askedAnew(s: Whole, a: Whole, b: Whole) {
        met(a, b); over(s, a, b)
        assertThat(listOf(s, a, b).map { w -> w.asks.map { it.from } }).isEqualTo(List(3) { listOf(a.number) })
        // Whoever has yet to hear that nothing is left says it once more, and it is not taken for a new one.
        all(s, a, b); listOf(s, a, b).forEach { it.lose() }; met(a, b); all(s, a, b)
        assertThat(listOf(s, a, b).map { it.asks.size }).containsExactly(1, 1, 1)
        a.pairs.burn(a.contact.id)
        until { a.how(b) == Connecting.How.LATELY && b.how(a) == Connecting.How.CAN && a.contacts.isEmpty() && b.contacts.isEmpty() }
        assertThat(b.asks(a)).isNull()
        until { a.rows.size == 1 && b.asks.single { it.from == b.number }.state == AskRecord.State.ASKED }
        a.allows(); met(a, b)
    }
    @Test fun `both have asked, the contact goes, and whoever allowed it can ask again`() = test {
        val (s, a, b) = three()
        b.online(false); b.asks(a)
        a.asks(b); until { a.ask.state == AskRecord.State.ASKED }
        b.online(true)
        askedAnew(s, a, b)
    }
    @Test fun `declined and then asked, the contact goes, and whoever asked first can ask again`() = test {
        val (s, a, b) = three()
        b.asks(a); until { a.rows.size == 1 }
        a.refuses(); until { s.ask.state == AskRecord.State.TO_REFUSE && a.ask.state == AskRecord.State.DONE }
        a.asks(b)
        askedAnew(s, a, b)
    }

    // ---- time ----

    @Test fun `the host's phone was off for days when it was asked, and an answer counts for as long as it can be given`() = test {
        val (was, a, b) = three()
        was.off(); until { !a.one.there }
        a.asks(b)
        for (w in listOf(was, a, b)) w.one.phone.clock += 3 * 24 * HOUR
        val s = was.again().on(); val all = listOf(s, a, b)
        until { b.rows.size == 1 && a.ask.state == AskRecord.State.ASKED }
        all.forEach { it.later(4 * 24 * HOUR + HOUR) }
        assertThat(a.how(b)).isEqualTo(Connecting.How.ASKED)
        b.allows(); met(a, b); over(s, a, b)
        // And one that nobody answers goes on all three at the same time.
        a.asks(s); until { s.rows.size == 1 && a.asks.last().state == AskRecord.State.ASKED }
        all.forEach { it.later(7 * 24 * HOUR + 1) }
        assertThat(all.flatMap { it.asks }).isEmpty()
        assertThat(a.how(s)).isEqualTo(Connecting.How.CAN)
    }

    @Test fun `the host's phone remembers an answer for as long as whoever gave it may repeat it`() = test {
        val all = three(); val (s, a, b) = all
        a.asks(b); until { b.rows.size == 1 && a.ask.state == AskRecord.State.ASKED }
        all.forEach { it.one.phone.clock += 5 * 24 * HOUR }
        // Told that it has arrived, but does not hear so.
        b.disk.fails = { b.asks.any { it.said } }
        b.allows(); until { s.ask.state == AskRecord.State.DONE && a.ask.met }
        b.online(false)
        all.forEach { it.one.phone.clock += 3 * 24 * HOUR }
        s.tidied(); assertThat(s.asks).hasSize(1)
        b.disk.fails = { false }; b.online(true)
        until { b.ask.state == AskRecord.State.DONE }
        assertThat(b.contacts).hasSize(1); assertThat(a.contacts).hasSize(1)
        all.forEach { it.later(5 * 24 * HOUR) }
        assertThat(s.asks).isEmpty()
    }

    @Test fun `asked by a clock that was behind, and put right before there is a network`() = test {
        val hub = host()
        val a = hub.lets(Somebody("Ann"))
        a.off()
        val late = a.again(graceMs = HOUR).also { it.phone.clock = a.phone.clock - 200 * 24 * HOUR; it.phone.net.online.value = null }.on()
        assertThat(late.hall.ask(late.group, 1)).isTrue()
        late.phone.clock = a.phone.clock
        late.tidied()
        assertThat(late.disk.saved.asks).hasSize(1)
        late.phone.net.online.value = 5; late.tidied()
        assertThat(late.disk.saved.asks.single().at).isAtLeast(a.phone.clock - HOUR)
        // And from there on it lapses like any other.
        late.phone.clock += 7 * 24 * HOUR + HOUR; late.phone.ahead += 7 * 24 * HOUR + HOUR
        late.tidied()
        assertThat(late.disk.saved.asks).isEmpty()
    }

    // ---- who they are ----

    @Test fun `incognito, and it is the name in the group that becomes the contact's`() = test {
        val s = Whole("Sam").on(); s.one.group = s.desk.make("Hiking", "Sam").groupId!!
        val a = s.takes(Whole("Ann").on(), "Owl"); val b = s.takes(Whole("Bob").on(), "Fox")
        until { listOf(s, a, b).all { it.one.now.present.size == 3 } }
        a.asks(b); until { b.rows.size == 1 }
        b.rows.single().let { assertThat(listOf(it.from, it.incognito, it.youIncognito)).containsExactly("Owl", true, true).inOrder() }
        b.allows(); met(a, b)
        assertThat(a.contact.name).isEqualTo("Fox"); assertThat(b.contact.name).isEqualTo("Owl")
        for (w in listOf(s, b)) assertThat(w.records.toString() + w.asks.map { it.toJson() } + w.people.saved.map { it.toJson() }).doesNotContain("Ann")
    }

    @Test fun `contacts already by another way, and it breaks nothing`() = test {
        val (s, a, b) = three()
        val first = a.pairs.invite("Bobby")
        val way = Invite.parse(a.contact.invite.encode())!!
        until { directory[way.address] != null }
        b.pairs.join(way, "Annie"); until { a.contacts.single().status == LinkStatus.CONNECTED }
        assertThat(a.how(b)).isEqualTo(Connecting.How.CAN)
        a.asks(b); until { b.rows.size == 1 }; b.allows()
        until { listOf(a, b).all { w -> w.contacts.size == 2 && w.contacts.all { it.contact.met && it.status == LinkStatus.CONNECTED } } }
        over(s, a, b)
        assertThat(a.contacts.single { it.contact.id == first }.contact.throughGroup).isFalse()
        assertThat(a.contacts.map { it.contact.name }).containsExactly("Bobby", "Bob")
        assertThat(b.contacts.map { it.contact.name }).containsExactly("Annie", "Ann")
        for ((i, c) in a.contacts.withIndex()) assertThat(a.pairs.sendFile(c.contact.id, Kind.TEXT, "to $i".toByteArray(), 0, a.one.phone.clock)).isTrue()
        until { b.pairs.notes.notes.value.count { it.whole } == 2 }
        assertThat(b.pairs.notes.notes.value.map { it.contactId }.toSet()).hasSize(2)
    }

    // ---- what is written down, and what is shown ----

    @Test fun `what earlier builds wrote down is read, and nothing new is written that is not used`() {
        val old = """{"id":"a1","groupId":"g","from":1,"to":2,"state":"ASKED","at":5,"contactId":"","later":7}"""
        val ask = AskRecord.fromJson(org.json.JSONObject(old))
        assertThat(ask.name).isEmpty(); assertThat(ask.seen || ask.met || ask.said).isFalse()
        assertThat(ask.toJson().keySet()).containsExactly("id", "groupId", "from", "to", "state", "at", "contactId", "later")
        val full = AskRecord("a1", "g", 1, 2, AskRecord.State.TO_ALLOW, 5, null, byteArrayOf(1), byteArrayOf(2), "c", name = "Ann", seen = true, said = true)
        val back = AskRecord.fromJson(full.toJson())
        assertThat(back).isEqualTo(full)
        assertThat(listOf(back.name, back.seen, back.met, back.said)).containsExactly("Ann", true, false, true).inOrder()
        val contact = Contact("i", "Ann", Role.HOST, "", null, byteArrayOf(1))
        assertThat(contact.toJson().has("ask") || contact.toJson().has("through")).isFalse()
        assertThat(contact.throughGroup).isFalse(); assertThat(contact.waitsFor).isNull()
        val marked = Contact.fromJson(contact.copy(ask = "a1", through = "Hiking").toJson())
        assertThat(marked.throughGroup).isTrue(); assertThat(marked.waitsFor).isEqualTo(WaitsFor("Ann", "Hiking"))
    }

    @Test fun `who asks has a row in Messages like an invite`() {
        fun ask(id: String, at: Long) = AskHere(id, "g", "Ann", "Hiking", at, incognito = false, youIncognito = false, counts = true)
        fun rows(shown: Shown, finds: (AskHere) -> Boolean = { true }) = messageRows(emptyList(), listOf(InviteHere("t", "c", "Sam", "Choir", 5, InviteHere.How.OPEN, true)), emptyList(), shown, true, { false }, asks = listOf(ask("1", 3), ask("2", 9)), findsAsk = finds)
        for (shown in listOf(Shown.ALL, Shown.GROUPS)) assertThat(rows(shown).rows.map { it.ask?.id ?: it.invite!!.token }).containsExactly("2", "t", "1").inOrder()
        for (shown in listOf(Shown.VOICE, Shown.VIDEOS)) assertThat(rows(shown).none).isEqualTo(NoRows.OF_THIS_KIND)
        assertThat(rows(Shown.ALL) { it.id == "1" }.rows.map { it.id }).containsExactly("invite t", "ask 1").inOrder()
        assertThat(messageRows(emptyList(), emptyList(), emptyList(), Shown.ALL, true, { false }, asks = listOf(ask("1", 3)), findsAsk = { false }).none).isEqualTo(NoRows.BY_THAT_NAME)
    }

    @Test fun `the red mark is for what nobody has seen, of either kind`() {
        val rows = messageRows(
            emptyList(), listOf(InviteHere("t", "c", "Sam", "Choir", 5, InviteHere.How.OPEN, false), InviteHere("u", "c", "Sam", "Hiking", 4, InviteHere.How.OPEN, true)), emptyList(), Shown.ALL, true, { false },
            asks = listOf(AskHere("1", "g", "Ann", "Hiking", 3, incognito = false, youIncognito = false, counts = true), AskHere("2", "g", "Bob", "Hiking", 2, incognito = false, youIncognito = false, counts = false)),
        ).rows
        assertThat(rows.map { it.id to it.counts }).containsExactly("invite t" to false, "invite u" to true, "ask 1" to true, "ask 2" to false).inOrder()
    }

    @Test fun `what the page of the group offers, at every step`() = test {
        val (s, a, b) = three()
        val out = listOf(Doing.REMOVE, Doing.WIPE)
        assertThat(a.offers(b)).containsExactly(Doing.ASK)
        assertThat(a.offers(s)).containsExactly(Doing.ASK)
        assertThat(a.offers(a)).isEmpty()
        assertThat(s.offers(a)).isEqualTo(listOf(Doing.ASK) + out)
        assertThat(s.offers(s)).isEmpty()
        a.asks(b); a.asks(s)
        assertThat(a.offers(b)).isEmpty(); assertThat(a.offers(s)).isEmpty()
        until { b.rows.size == 1 && s.rows.size == 1 }
        assertThat(b.offers(a)).containsExactly(Doing.ALLOW, Doing.DECLINE).inOrder()
        assertThat(s.offers(a)).isEqualTo(listOf(Doing.ALLOW, Doing.DECLINE) + out)
        assertThat(b.allows()).isNull()
        assertThat(b.offers(a)).isEmpty()
        // A question of the host's switch: nothing to ask any more, and removing somebody stays.
        assertThat(s.desk.mayAsk(s.one.group, false)).isNull()
        assertThat(s.offers(a)).isEqualTo(out); assertThat(s.offers(b)).isEqualTo(out)
        until { a.offers(s).isEmpty() && b.offers(s).isEmpty() }
    }

    @Test fun `with three open it is still offered, to say why not`() = long {
        val all = three("Ann", "Bob", "Cid", "Dan"); val a = all[1]
        for (other in listOf(all[0], all[2], all[3])) assertThat(a.asks(other)).isNull()
        assertThat(a.how(all[4])).isEqualTo(Connecting.How.TOO_MANY)
        assertThat(a.offers(all[4])).containsExactly(Doing.ASK)
    }

    @Test fun `an open question on the screen goes with what it is about`() = test {
        val (s, a, b) = three()
        fun stands(w: Whole, other: Whole) = w.one.book.records.value.connecting(w.one.group, other.number)?.how
        assertThat(stands(a, b)).isEqualTo(Connecting.How.CAN)
        assertThat(a.one.book.records.value.connecting("nothing", 1)).isNull()
        a.asks(b); until { b.rows.size == 1 }
        val id = b.rows.single().id
        fun open() = b.one.book.records.value.canAnswer(id)
        assertThat(open()).isTrue()
        assertThat(b.one.book.records.value.canAnswer("another")).isFalse()
        s.desk.remove(s.one.group, a.number, wipe = false)
        until { !open() && stands(b, a) == null }
    }

    @Test fun `whatever a host's phone says of it, nothing breaks and no contact comes of it`() = test {
        val a = Whole("Ann").on()
        val (host, id) = a.one.hostedByHand(); a.one.group = id
        val by = Random(3)
        fun nonsense() = repeat(200) { host.say(FrameType.GROUP_ASK, if (it % 2 == 0) by.nextBytes(by.nextInt(60)) else by.nextBytes(8) + GroupFrames.What.entries.random(by).let { w -> byteArrayOf(w.code, 0, by.nextInt(4).toByte()) + by.nextBytes(w.bytes) }) }
        nonsense()
        host.say(trap()); until { a.one.there }
        assertThat(a.desk.ask(id, 1)).isNull()
        nonsense(); host.answers()
        assertThat(a.contacts).isEmpty()
        assertThat(a.asks.count { it.to == a.number }).isAtMost(3)
        assertThat(a.asks.single { it.from == a.number }.privateKeys).isNotNull()
        assertThat(a.one.there).isTrue()
    }

    // ---- the end of an app, anywhere ----

    /** Allowed, whoever asked is away, and then the host puts them out; and [dying] dies after the [at]th thing it writes down from then on. */
    private suspend fun putOut(dying: Int, at: Int, cut: Boolean): Boolean {
        val all = three().toMutableList(); val a = all[1]
        a.asks(all[2]); until { all[2].rows.size == 1 && a.ask.state == AskRecord.State.ASKED }
        a.online(false)
        all[2].allows(); until { all[0].ask.state == AskRecord.State.TO_ALLOW && all[2].ask.state == AskRecord.State.DONE }
        var left = at; var died = false; var happened = false
        val w = all[dying]
        val wrote = { synchronized(this) {
            if (!happened && --left == 0) {
                happened = true
                if (!cut) { w.disk.full = true; w.people.full = true; died = true; w.groupNet.online.value = null; w.pairNet.online.value = null }
                all.forEach { it.lose() }
            }
        } }
        w.disk.wrote = { wrote() }; w.people.wrote = { wrote() }
        all[0].desk.remove(all[0].one.group, a.number, wipe = false)
        withTimeoutOrNull(10_000) {
            while (true) {
                until { died || all[2].contacts.isEmpty() && all[2].asks.isEmpty() && all[2].people.saved.isEmpty() && all[0].asks.isEmpty() && directory.size == 1 }
                if (!died) break
                all[dying].off(); all[dying] = all[dying].again().also { died = false }; all[dying].on()
            }
        } ?: throw AssertionError("$dying at $at, cut=$cut: $all $directory")
        all.forEach { it.off() }
        directory.clear()
        return happened
    }
    @Test fun `put out after it was allowed, and a phone dies or loses its lines after each thing it writes down`() = long(120_000) {
        for (dying in listOf(0, 2)) for (cut in listOf(false, true)) { var at = 1; while (putOut(dying, at, cut)) at++; assertThat(at).isGreaterThan(2) }
    }

    /** Whether there was an [at]th time that phone [dying] wrote something down, whatever it was. */
    private suspend fun through(asker: Int, asked: Int, dying: Int, at: Int, cut: Boolean, yes: Boolean): Boolean {
        val all = three().toMutableList()
        var left = at
        var died = false
        var happened = false
        fun watch(w: Whole) {
            val wrote = { synchronized(this) {
                if (!happened && --left == 0) {
                    happened = true
                    if (!cut) { w.disk.full = true; w.people.full = true; died = true; w.groupNet.online.value = null; w.pairNet.online.value = null }
                    all.forEach { it.lose() }
                }
            } }
            w.disk.wrote = { wrote() }; w.people.wrote = { wrote() }
        }
        watch(all[dying])
        val where = "$asker>$asked, $dying at $at, cut=$cut, yes=$yes"
        suspend fun reach(what: () -> Boolean) {
            withTimeoutOrNull(10_000) {
                while (true) {
                    until { died || what() }
                    if (!died) break
                    all[dying].off()
                    all[dying] = all[dying].again().also { died = false }
                    all[dying].on()
                }
            } ?: throw AssertionError("$where: $all")
        }
        // As somebody would who sees that it has not happened.
        while (all[asker].asks.isEmpty()) { all[asker].asks(all[asked]); reach { true } }
        reach { all[asked].rows.isNotEmpty() }
        val id = all[asked].rows.single().id
        while (all[asked].rows.isNotEmpty()) { if (yes) all[asked].desk.allow(id) else all[asked].desk.refuse(id); reach { true } }
        if (yes) {
            reach { listOf(asker, asked).all { i -> all[i].contacts.singleOrNull()?.let { it.contact.met && it.contact.oldKey == null && it.status == LinkStatus.CONNECTED } == true } }
            reach { all.all { w -> w.asks.all { it.state == AskRecord.State.DONE && it.contactId.isEmpty() } } }
            assertWithMessage(where).that(all[asker].contact.address).isEqualTo(all[asked].contact.address)
            assertWithMessage(where).that(all.map { it.contacts.size }.sum()).isEqualTo(2)
            assertWithMessage(where).that(all[asked].contact.let { it.throughGroup && it.through == "Hiking" } && all[asker].contact.throughGroup).isTrue()
            reach { directory.size == 2 }
        } else {
            reach { all[asked].asks.single().state.let { it == if (asked == 0) AskRecord.State.TO_REFUSE else AskRecord.State.DONE } && all[0].asks.single().state == AskRecord.State.TO_REFUSE }
            assertWithMessage(where).that(all[asker].how(all[asked])).isEqualTo(Connecting.How.ASKED)
            assertWithMessage(where).that(all.sumOf { it.contacts.size }).isEqualTo(0)
            reach { directory.size == 1 }
        }
        assertWithMessage(where).that(all.map { it.asks.size }.max()).isEqualTo(1)
        all.forEach { it.off() }
        directory.clear()
        return happened
    }
    private fun everywhere(asker: Int, asked: Int, cut: Boolean = false, yes: Boolean = true, least: Int) = long(180_000) {
        var times = 0
        for (dying in if (asker == 0 || asked == 0) listOf(asker, asked) else listOf(0, 1, 2)) {
            var at = 1
            while (through(asker, asked, dying, at, cut, yes)) at++
            times += at - 1
        }
        assertThat(times).isAtLeast(least)
    }
    @Test fun `each phone dies after each thing it writes down`() = everywhere(1, 2, least = 17)
    @Test fun `the same, asked by the host`() = everywhere(0, 1, least = 13)
    @Test fun `the same, and it is the host who is asked`() = everywhere(1, 0, least = 13)
    @Test fun `every line goes after each thing each phone writes down`() = everywhere(1, 2, cut = true, least = 17)
    @Test fun `the same with the host as one of the two`() { everywhere(0, 1, cut = true, least = 13); everywhere(1, 0, cut = true, least = 13) }
    @Test fun `each phone dies after each thing it writes down, and it is a no`() { everywhere(1, 2, yes = false, least = 7); everywhere(0, 1, yes = false, least = 5); everywhere(1, 0, yes = false, least = 3) }
}
