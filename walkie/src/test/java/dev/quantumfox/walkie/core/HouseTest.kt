package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Test
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.ByteBuffer
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/** The lines of a group, with a house that knows no more of groups than it has to. */
class HouseTest : PhonesTest() {

    private val address = Base32.encode(Random(5).nextBytes(35)) + ".onion"
    private fun secret(n: Int) = Random(200 + n).nextBytes(32)
    private fun greeting(n: Int) = GroupFrames.Hello("Member $n", incognito = false).frame()!!
    private val sockets = CopyOnWriteArrayList<AutoCloseable>()
    @After fun hangUp() = sockets.forEach { it.close() }

    /** Posts whatever is whole at once, to everybody it has ever been greeted by. */
    private inner class Small(val group: String, val hosting: Boolean, val number: Int) : House {
        lateinit var engine: WalkieEngine
        /** What it was told, in order. Packets once for any number in a row. */
        val told = CopyOnWriteArrayList<String>()
        val wholes = CopyOnWriteArrayList<Note>()
        val people = sortedSetOf(1)
        @Volatile var answersBurns = true
        /** The kind of frame it chokes on. */
        @Volatile var chokesOn: FrameType? = null

        override fun seat(groupId: String) = if (groupId == group) House.Seat(hosting, number) else null
        override fun opened() { told += "opened" }
        override fun tidy() = Unit
        override fun lineUp(link: Contact): Frame? { told += "up ${link.number}"; return if (hosting) null else greeting(number) }
        override fun lineDown(link: Contact) { told += "down ${link.number}" }
        override fun frame(link: Contact, frame: Frame) {
            check(frame.type != chokesOn) { "about ${link.id}" }
            told += "${frame.type}"
            when (frame.type) {
                FrameType.GROUP_HELLO -> { people += link.number; engine.begin(link.id, isNow(link.number)) }
                FrameType.GROUP_IS -> engine.begin(link.id)
                else -> Unit
            }
        }
        override fun left(link: Contact) { told += "left" }
        override fun started(note: Note) { told += "started" }
        override fun packet(noteId: String) { if (told.lastOrNull() != "packet") told += "packet" }
        override fun stopped(noteId: String) { told += "stopped" }
        override fun whole(note: Note) {
            told += "whole ${note.kind}"
            wholes += note
            if (hosting) post(note)
        }
        fun post(note: Note) {
            val author = if (note.contactId == group) 1 else engine.contacts.value.first { it.contact.id == note.contactId }.contact.number
            check(engine.notes.post(note.id, group, author, "Member $author", engine.notes.nextSeq(group), owed = people - 1))
            engine.passOn(group)
        }
        override fun burnAsked(note: Note, by: Contact?): Boolean {
            told += "burn by ${by?.number}"
            return answersBurns && engine.notes.burnFor(note.id, people - 1 - setOfNotNull(by?.number))
        }
    }

    private fun isNow(number: Int) = GroupFrames.Group("Hiking", number, listOf(GroupFrames.Person(1, "Host", host = true)), mayAsk = true, queue = true).frame()!!
    private fun guest(n: Int) = Contact("link$n", "", Role.HOST, address, address, secret(n), inviteExpiresAt = System.currentTimeMillis() + 3_600_000, hybrid = true, group = HUB, number = n)
    private fun toHost(n: Int) = Contact("group$n", "", Role.CALLER, address, null, secret(n), inviteExpiresAt = System.currentTimeMillis() + 3_600_000, hybrid = true, group = "group$n")

    private val hubStore = MemoryStore()
    private fun hub(vararg members: Int, notes: MemoryNotes = MemoryNotes(), askAgainMs: Long = 60_000, fileMost: Int = NoteBook.FILE_MOST, dayMost: Long = Allowance.MOST_A_DAY): Pair<Phone, Small> {
        if (hubStore.saved.isEmpty()) hubStore.saved = members.map(::guest)
        val house = Small(HUB, true, 1)
        val phone = Phone(hubStore, notes, house = house, askAgainMs = askAgainMs, fileMost = fileMost, dayMost = dayMost, pingEveryMs = PING, deadAfterMs = 10 * PING)
        house.engine = phone.engine
        return phone to house
    }
    private fun member(n: Int, askAgainMs: Long = 60_000): Pair<Phone, Small> {
        val house = Small("group$n", false, n)
        val phone = Phone(MemoryStore(listOf(toHost(n))), house = house, askAgainMs = askAgainMs, pingEveryMs = PING, deadAfterMs = 10 * PING)
        house.engine = phone.engine
        return phone to house
    }
    private suspend fun Phone.on() = apply { engine.start(); if (store === hubStore) until { directory[address] != null } }
    private suspend fun Phone.isThere() = until { engine.contacts.value.isNotEmpty() && engine.contacts.value.all { engine.begun(it.contact.id) } }

    /** Somebody with an app of their own making, on the line of a member. */
    private suspend fun caller(n: Int, greet: Boolean = true, key: ByteArray = secret(n)): Peer {
        until { directory[address] != null }
        val s = Socket("127.0.0.1", directory[address]!!).apply { soTimeout = 10_000 }
        val peer = Peer(s, Handshake.call(s.getInputStream(), s.getOutputStream(), key)).also { sockets += it }
        if (greet) {
            peer.say(greeting(n))
            assertThat(peer.any().type).isEqualTo(FrameType.CAN)
            assertThat(peer.any().type).isEqualTo(FrameType.GROUP_IS)
        }
        return peer
    }
    /** The same in the place of the host, called by [phone]. */
    private suspend fun answerer(phone: Phone, n: Int, greet: Boolean = true): Peer {
        val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).also { sockets += it }
        directory[address] = server.localPort
        phone.on()
        val s = server.accept().apply { soTimeout = 10_000 }
        val (session, _) = Handshake.answer(s.getInputStream(), s.getOutputStream(), listOf(Handshake.Key(secret(n), onlyHybrid = true)))
        val peer = Peer(s, session).also { sockets += it }
        if (greet) {
            assertThat(peer.any().type).isEqualTo(FrameType.GROUP_HELLO)
            peer.say(isNow(n))
            until { phone.engine.begun("group$n") }
        }
        return peer
    }

    private fun Peer.say(frame: Frame) = say(frame.type, frame.body)
    private fun id(n: Long) = ByteBuffer.allocate(8).putLong(n).array()
    private fun bytes(id: String) = id.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun text(id: Long, total: Int = 1) = Frame(FrameType.TEXT_OFFER, id(id) + ByteBuffer.allocate(12).putInt(total).putLong(0).array())
    private fun Peer.start(id: Long) = say(FrameType.VOICE_START, id(id) + Quality.STANDARD.code)
    private fun Peer.end(total: Int) = say(FrameType.VOICE_END, ByteBuffer.allocate(4).putInt(total).array())
    private fun Peer.speak(id: Long, packets: Int = 10) { start(id); repeat(packets) { say(FrameType.VOICE, "word $it".toByteArray()) }; end(packets) }
    private fun Frame.count() = ByteBuffer.wrap(body, 8, 4).int
    private fun words(what: String, n: Int = 20) = List(n) { "$what $it" }
    private fun Phone.speak(group: String, what: String, n: Int = 20) = engine.talk(group)!!.apply { words(what, n).forEach { packet(it.toByteArray()) }; end() }
    private suspend fun Phone.type(group: String, what: String) = assertThat(engine.sendFile(group, Kind.TEXT, what.toByteArray(), 0, clock)).isTrue()
    private fun Phone.all(kind: Kind? = null) = engine.notes.notes.value.filter { (kind == null || it.kind == kind) && it.whole }
    private fun Phone.said(note: Note) = String(engine.notes.audio(note.id).reduce { a, b -> a + b })
    private fun Phone.reads() = all().filter { it.seq != 0L }.map { Triple(it.author, it.kind, said(it)) }

    /** Not every change of it is shown, so this looks behind the list. */
    private fun Phone.owed() = all().flatMap { engine.notes.of(it.id)?.owed.orEmpty() }

    // ---- lines ----

    @Test fun `nothing is said about notes before both know who is who`() = test {
        val (hub, house) = hub(2)
        hub.on()
        hub.type(HUB, "from before")
        until { hub.all().any { it.seq != 0L } }
        house.people += 2
        val peer = caller(2, greet = false)
        // Not even what may be said otherwise.
        assertThat(peer.answers(peer::any)).isEmpty()
        peer.say(text(1)); peer.speak(2)
        assertThat(peer.answers(peer::any)).isEmpty()
        assertThat(house.told).containsExactly("opened", "whole TEXT", "up 2").inOrder()
        peer.say(greeting(2))
        assertThat(List(2) { peer.any().type }).containsExactly(FrameType.CAN, FrameType.GROUP_IS).inOrder()
        peer.say(text(1))
        assertThat(peer.any().run { type to count() }).isEqualTo(FrameType.NOTE_HAVE to 0)
        peer.close()
        until { "down 2" in house.told }
    }

    @Test fun `a member says who they are first, and nothing that gives them away`() = test {
        val (phone, house) = member(2)
        phone.engine.setPicture(Picture.of(byteArrayOf(-1, 0xD8.toByte(), -1) + ByteArray(50))!!)
        phone.type("group2", "said before there was a line")
        val host = answerer(phone, 2, greet = false)
        assertThat(host.any().type).isEqualTo(FrameType.GROUP_HELLO)
        assertThat(host.answers(host::any)).isEmpty()
        phone.speak("group2", "too early")
        assertThat(host.answers(host::any)).isEmpty()
        host.say(isNow(2))
        val offers = List(2) { host.any() }
        assertThat(offers.map { it.type }).containsExactly(FrameType.TEXT_OFFER, FrameType.NOTE_OFFER)
        offers.forEach { host.has(it.body.copyOf(8), 99) }
        phone.speak("group2", "live", 6)
        val start = host.any()
        assertThat(start.type).isEqualTo(FrameType.VOICE_START)
        // The id and the quality, and not what time it is there.
        assertThat(start.body.size).isEqualTo(9)
        assertThat(start.body[8]).isEqualTo(Quality.STANDARD.code)
        assertThat(List(7) { host.any().type }).isEqualTo(List(6) { FrameType.VOICE } + FrameType.VOICE_END)
        assertThat(phone.engine.ring("group2", true)).isFalse()
        assertThat(host.answers(host::any)).isEmpty()
        assertThat(house.told).containsExactly("opened", "up 0", "GROUP_IS").inOrder()
    }

    @Test fun `no line before the notes are open`() = test {
        val notes = MemoryNotes().apply { closed.set(3) }
        val (hub, house) = hub(2, notes = notes)
        hub.engine.load()
        assertThat(hub.engine.notes.opened).isFalse()
        notes.closed.set(1_000)
        hub.engine.start()
        delay(200)
        assertThat(directory).isEmpty()
        assertThat(house.told).isEmpty()
        hub.engine.stop()
        notes.closed.set(0)
        hub.on()
        until { directory.isNotEmpty() }
        assertThat(house.told).containsExactly("opened")
    }

    @Test fun `what the group's book has made is answered and called at once, and dropped without its notes`() = test {
        fun book() = GroupBook(object : GroupStore {
            var saved = GroupRecords()
            override fun load() = saved
            override fun save(records: GroupRecords) { saved = records }
        }) { System.currentTimeMillis() }.apply { load() }
        val hubs = book(); val theirs = book()
        val hubHouse = Small("", true, 1)
        val net = Phone().net
        fun engine(book: GroupBook, house: Small) = WalkieEngine(net, book.links, MemoryNotes(), VoiceSink.None, MemoryPictures(), pingEveryMs = 50, house = house).also { house.engine = it }
        val hub = engine(hubs, hubHouse)
        try {
            hub.start()
            val group = hubs.start("Hiking", "Sam")!!
            assertThat(hubs.oneTime(group.id)).isInstanceOf(GroupBook.Door.NoAddress::class.java)
            hub.newAddress().let { hubs.housed(group.id, it.address, it.key) }
            assertThat(directory).isEmpty()
            val links = List(2) { (hubs.oneTime(group.id) as GroupBook.Door.Way).link }
            links.forEach { link -> hub.onThread { hub.adopt(link) } }
            until { hub.contacts.value.map { it.status } == List(2) { LinkStatus.INVITE_OPEN } }
            val mine = theirs.joinWith(links[0].invite, "Ann", incognito = false)!!
            val member = engine(theirs, Small(mine.id, false, 0))
            try {
                member.start()
                until { hub.contacts.value.first().status == LinkStatus.CONNECTED && theirs.records.value.links.single().oldKey == null }
                assertThat(hubs.records.value.link(links[0].id)!!.met).isTrue()
                // Only what the book says of the group is taken over.
                hub.onThread { hub.adopt(links[0].copy(parting = Parting.REMOVED, partingAt = 5)) }
                val now = hub.contacts.value.first().contact
                assertThat(now.parting).isEqualTo(Parting.REMOVED)
                assertThat(now.key).isEqualTo(member.contacts.value.single().contact.key)
                assertThat(member.sendFile(mine.id, Kind.TEXT, "mine".toByteArray(), 0, 1)).isTrue()
                member.onThread { member.drop(mine.id) }
                until { hub.contacts.value.first().status != LinkStatus.CONNECTED }
                assertThat(member.contacts.value).isEmpty()
                assertThat(member.notes.notes.value).hasSize(1)
            } finally { member.stop() }
            // One the book does not know is nobody's.
            assertThat(runCatching { hub.onThread { hub.adopt(guest(7)) } }.exceptionOrNull()).isInstanceOf(NotSavedException::class.java)
            assertThat(hub.contacts.value).hasSize(2)
        } finally { hub.stop() }
    }

    @Test fun `with the same address another secret is another way in, but not into one's own group`() = test {
        val (phone, _) = member(2)
        phone.on()
        suspend fun join(n: Int) = phone.engine.join(Invite(address, secret(n), Long.MAX_VALUE), "").problem
        assertThat(join(2)).isEqualTo(WalkieEngine.JoinProblem.ALREADY_USED)
        assertThat(join(3)).isNull()
        assertThat(join(3)).isEqualTo(WalkieEngine.JoinProblem.ALREADY_USED)
        val (hub, _) = hub(2)
        hub.on()
        assertThat(hub.engine.join(Invite(address, secret(9), Long.MAX_VALUE), "").problem).isEqualTo(WalkieEngine.JoinProblem.OWN)
    }

    @Test fun `an invite lasts as long as it was made for`() = test {
        val phone = Phone().on()
        phone.engine.invite("A", lifeMs = 7 * DAY)
        phone.engine.invite("B")
        assertThat(phone.store.saved.map { (it.inviteExpiresAt - phone.clock + 60_000) / DAY }).containsExactly(7L, 1L).inOrder()
    }

    @Test fun `when the host has moved they are asked to call again one by one`() = test {
        val (hub, _) = hub(2, 3)
        hub.on()
        val callers = listOf(caller(2), caller(3))
        val from = System.nanoTime()
        hub.net.moves.value++
        val at = callers.map { assertThat(it.any().type).isEqualTo(FrameType.CALL_AGAIN); (System.nanoTime() - from) / 1_000_000 }
        assertThat(at[0]).isLessThan(350)
        assertThat(at[1]).isAtLeast(390)
    }

    // ---- what may be said ----

    @Test fun `what is not permitted from a member is passed over, and the line stays`() = test {
        val (hub, house) = hub(2)
        hub.on()
        val peer = caller(2)
        val before = house.told.toList()
        for (type in FrameType.entries) if (!GroupFrames.permitted(type, fromHost = false)) for (body in bodies()) peer.say(type, body)
        assertThat(peer.answers(peer::any)).isEmpty()
        assertThat(house.told).isEqualTo(before)
        assertThat(hub.engine.notes.notes.value).isEmpty()
        assertThat(hub.engine.takesLive("link2")).isFalse()
        assertThat(hub.ear.heard.toSet() - "end").isEmpty()
        assertThat(hub.engine.pictures.pictures.value).isEmpty()
        peer.speak(1)
        assertThat(peer.any().count()).isEqualTo(10)
    }

    @Test fun `what is not permitted from the host is passed over, and the line stays`() = test {
        val (phone, house) = member(2)
        val host = answerer(phone, 2)
        val before = house.told.toList()
        for (type in FrameType.entries) if (!GroupFrames.permitted(type, fromHost = true)) for (body in bodies()) host.say(type, body)
        assertThat(host.answers(host::any)).isEmpty()
        assertThat(house.told).isEqualTo(before)
        assertThat(phone.engine.notes.notes.value).isEmpty()
        assertThat(phone.ear.heard.toSet() - "end").isEmpty()
        assertThat(phone.net.dials).isEqualTo(1)
    }

    private fun bodies() = listOf(Frame.EMPTY, byteArrayOf(1), id(1), id(1) + ByteArray(12) { 1 }, id(1) + ByteArray(40) { 1 })

    @Test fun `every permitted frame may be cut short anywhere, or be nonsense`() = test {
        val (hub, _) = hub(2)
        hub.on()
        val peer = caller(2)
        val random = Random(3)
        for (type in FrameType.entries) if (GroupFrames.permitted(type, fromHost = false) && type != FrameType.PING) {
            for (size in 0..40) peer.say(type, random.nextBytes(size))
            repeat(5) { peer.say(type, random.nextBytes(MOST_BODY)) }
        }
        peer.answers(peer::any)
        assertThat(hub.logged.none { it.startsWith("Group:") || it.startsWith("Call lost") }).isTrue()
        assertThat(hub.only.status).isEqualTo(LinkStatus.CONNECTED)
    }

    @Test fun `a frame that something goes wrong about closes only that line`() = test {
        val (hub, house) = hub(2, 3)
        val (a, _) = member(3)
        hub.on(); a.on()
        val bad = caller(2)
        a.isThere()
        house.chokesOn = FrameType.GROUP_ASK
        bad.say(FrameType.GROUP_ASK, byteArrayOf(1))
        assertThat(runCatching { while (true) bad.any() }.exceptionOrNull()).isInstanceOf(IOException::class.java)
        assertThat(hub.logged.filter { "Group" in it }).containsExactly("Group: IllegalStateException")
        a.speak("group3", "still here")
        until { hub.reads().size == 1 }
        assertThat(a.net.dials).isEqualTo(1)
    }

    @Test fun `on a member's phone too, and it calls again`() = test {
        val (hub, _) = hub(2)
        val (a, house) = member(2)
        house.chokesOn = FrameType.GROUP_IS
        hub.on(); a.on()
        until { a.net.dials >= 2 }
        house.chokesOn = null
        a.isThere()
        assertThat(a.logged.filter { "Group" in it }.toSet()).containsExactly("Group: IllegalStateException")
    }

    // ---- notes ----

    @Test fun `every kind from everybody reaches everybody once, from the right one and in the same order`() = test {
        val (hub, house) = hub(2, 3, 4)
        val members = listOf(2, 3, 4).map { member(it) }
        hub.on(); members.forEach { it.first.on() }
        until { house.people.size == 4 }
        members.forEach { it.first.isThere() }
        val everybody = listOf(hub to HUB) + members.map { (phone, house) -> phone to house.group }
        everybody.forEachIndexed { n, (phone, group) ->
            phone.speak(group, "voice of ${n + 1}", 200)
            phone.type(group, "text of ${n + 1}")
            assertThat(phone.engine.sendFile(group, Kind.PHOTO, Random(n).nextBytes(20_000), 0, phone.clock)).isTrue()
            assertThat(phone.engine.sendFile(group, Kind.FILE, Random(n + 9).nextBytes(90_000), 0, phone.clock, "a$n.pdf")).isTrue()
            val film = phone.engine.film(group, phone.clock)!!
            repeat(60) { film.add(Random(it).nextBytes(1_500)) }
            assertThat(film.end(4_000)).isTrue()
        }
        val all = 5 * 4
        until { everybody.all { it.first.reads().size == all } && hub.owed().isEmpty() }
        val order = hub.reads()
        assertThat(order.groupBy { it.first }.mapValues { it.value.map { it.second }.toSet() }).isEqualTo((1..4).associateWith { Kind.entries.toSet() })
        for ((phone, _) in everybody) {
            assertThat(phone.reads()).isEqualTo(order)
            assertThat(phone.engine.notes.notes.value).hasSize(all)
            assertThat(phone.all().filter { it.mine }.all { phone.engine.notes.of(it.id)!!.delivered }).isTrue()
        }
        assertThat(house.wholes.map { it.id }.toSet()).hasSize(all)
        for ((phone, own) in members) {
            assertThat(own.wholes.map { it.id }).hasSize(all - 5)
            assertThat(own.wholes.map { it.id }.toSet()).hasSize(all - 5)
            assertThat(phone.net.dials).isEqualTo(1)
        }
        assertThat(members[0].first.all(Kind.FILE).first { !it.mine }.name).endsWith(".pdf")
        assertThat((listOf(hub) + members.map { it.first }).flatMap { it.logged }.none { it.startsWith("Group") }).isTrue()
    }

    @Test fun `the host needs nobody there, and neither does a member`() = test {
        val (hub, house) = hub(2)
        val (a, _) = member(2)
        assertThat(hub.engine.talk("elsewhere")).isNull()
        assertThat(hub.engine.film("elsewhere", 1)).isNull()
        assertThat(hub.engine.connected("elsewhere")).isFalse()
        a.on()
        assertThat(a.engine.connected("group2")).isTrue()
        repeat(12) { a.speak("group2", "alone $it") }
        house.people += 2
        // Not even by chance.
        a.net.online.value = null
        hub.on()
        assertThat(hub.engine.connected(HUB)).isTrue()
        hub.speak(HUB, "nobody hears")
        hub.engine.talk(HUB)!!.end()
        hub.type(HUB, "nobody reads")
        until { "whole TEXT" in house.told }
        a.net.online.value = 1
        a.isThere()
        until { hub.reads().size == 14 && a.reads().size == 14 }
        assertThat(house.told.take(5)).containsAtLeast("opened", "started", "packet", "whole VOICE").inOrder()
        assertThat(house.told).contains("stopped")
        // And what waited went in the order in which it was said.
        assertThat(hub.reads().filter { it.first == 2 }.map { it.third }).isEqualTo(List(12) { words("alone $it").joinToString("") })
        assertThat(a.reads()).isEqualTo(hub.reads())
    }

    @Test fun `speech is told of as it comes, also when it is cut off and comes to its end later`() = test {
        val (hub, house) = hub(2)
        hub.on()
        val peer = caller(2)
        house.told.clear()
        peer.start(1); repeat(8) { peer.say(FrameType.VOICE, "word $it".toByteArray()) }
        // Another begun ends it for now.
        peer.speak(2)
        assertThat(peer.any().run { body.copyOf(8).toList() to count() }).isEqualTo(id(2).toList() to 10)
        assertThat(house.told).containsExactly("started", "packet", "stopped", "started", "packet", "whole VOICE").inOrder()
        house.told.clear()
        until { peer.any().type == FrameType.GROUP_OFFER }
        peer.offer(1, 20)
        assertThat(peer.any().count()).isEqualTo(8)
        peer.part(1, 8, List(6) { "word ${it + 8}".toByteArray() })
        assertThat(peer.any().count()).isEqualTo(14)
        peer.part(1, 14, List(6) { "word ${it + 14}".toByteArray() })
        assertThat(peer.any().count()).isEqualTo(20)
        // The first answer was lost, or so they say. It is told once.
        peer.offer(1, 20)
        until { peer.any().let { it.type == FrameType.NOTE_HAVE && it.count() == NoteBook.GONE } }
        assertThat(house.told).containsExactly("packet", "whole VOICE").inOrder()
        // Hardly begun, so it was not meant.
        house.told.clear()
        peer.speak(3, packets = 2)
        until { "stopped" in house.told }
        peer.start(4)
        until { house.told.last() == "started" }
        peer.close()
        until { "down 2" in house.told }
        assertThat(house.told.takeLast(2)).containsExactly("stopped", "down 2").inOrder()
    }

    @Test fun `a video goes up while it is recorded, once both know who is who, and one not taken is offered at its end`() = test {
        val (phone, _) = member(2)
        val host = answerer(phone, 2, greet = false)
        host.any()
        host.say(FrameType.CAN, byteArrayOf(1))
        until { phone.engine.takesLive("group2") }
        val film = phone.engine.film("group2", phone.clock)!!
        film.add(ByteArray(1_000))
        assertThat(host.answers(host::any)).isEmpty()
        host.say(isNow(2))
        until { phone.engine.begun("group2") }
        film.add(ByteArray(1_000))
        assertThat(host.any().type).isEqualTo(FrameType.VIDEO_LIVE)
        assertThat(phone.engine.goesLive("group2")).isTrue()
        val part = host.any()
        assertThat(part.type).isEqualTo(FrameType.NOTE_PART)
        val note = part.body.copyOf(8)
        host.has(note, WalkieEngine.NOT_NOW)
        until { !phone.engine.goesLive("group2") }
        assertThat(film.end(1_000)).isTrue()
        until { host.any().type == FrameType.VIDEO_OFFER }
        host.has(note, 0)
        assertThat(host.any().type).isEqualTo(FrameType.NOTE_PART)
        host.has(note, 2)
        until { phone.engine.notes.notes.value.single().delivered }
    }

    @Test fun `the house hears of a video that can be seen as it comes, from its beginning on`() = test {
        val (hub, house) = hub(2)
        hub.on()
        val peer = caller(2)
        fun told() = house.told.toList().also { house.told.clear() }
        fun words(n: Int) = List(n) { "word $it".toByteArray() }
        told()
        peer.film(1); peer.part(1, 0, words(3)); peer.part(1, 3, words(3))
        peer.answers()
        assertThat(told()).containsExactly("started", "packet").inOrder()
        // The end of it comes after it was offered.
        peer.filmed(1, 9); peer.part(1, 6, words(1)); peer.part(1, 7, words(2))
        peer.answers()
        assertThat(told()).containsExactly("packet", "whole VIDEO").inOrder()
        // One of which nobody knows what it is like, one that is finished, and a photo.
        peer.film(2, format = 2); peer.part(2, 0, words(3)); peer.filmed(2, 3)
        peer.filmed(3, 6); peer.part(3, 0, words(3)); peer.part(3, 3, words(3))
        peer.say(FrameType.PHOTO_OFFER, ByteBuffer.allocate(20).putLong(4).putInt(6).putLong(0).array()); peer.part(4, 0, words(3)); peer.part(4, 3, words(3))
        peer.answers()
        assertThat(told().filter { it != "packet" }).containsExactly("whole VIDEO", "whole VIDEO", "whole PHOTO").inOrder()
        // Burned halfway, and only then is it no more.
        peer.film(5); peer.part(5, 0, words(3)); peer.say(FrameType.NOTE_BURN, ByteBuffer.allocate(8).putLong(5).array())
        peer.answers()
        assertThat(told()).containsExactly("started", "packet", "burn by 2", "stopped").inOrder()
        peer.film(6); peer.part(6, 0, words(3)); peer.close()
        until { "down 2" in house.told }
        assertThat(told()).containsExactly("started", "packet", "stopped", "down 2").inOrder()
        // This phone's own.
        val film = hub.engine.film(HUB, hub.clock)!!
        words(3).forEach(film::add)
        assertThat(film.end(2_000)).isTrue()
        until { "whole VIDEO" in house.told }
        val nothing = hub.engine.film(HUB, hub.clock)!!
        until { house.told.last() == "started" }
        nothing.end(0)
        until { "stopped" in house.told }
        assertThat(told()).containsExactly("started", "packet", "whole VIDEO", "started", "stopped").inOrder()
    }

    @Test fun `speech cut off by the line arrives whole on the next`() = test {
        val (hub, house) = hub(2)
        val (a, _) = member(2)
        hub.on(); a.on(); a.isThere()
        val talk = a.engine.talk("group2")!!
        repeat(10) { talk.packet("word $it".toByteArray()) }
        until { "packet" in house.told }
        a.net.cutEverything()
        until { "stopped" in house.told }
        repeat(10) { talk.packet("word ${it + 10}".toByteArray()) }
        talk.end()
        until { a.reads().size == 1 }
        assertThat(hub.reads()).containsExactly(Triple(2, Kind.VOICE, words("word").joinToString("")))
        assertThat(house.wholes).hasSize(1)
    }

    @Test fun `a link that is only there for its end to be told takes nothing else`() = test {
        hubStore.saved = listOf(guest(2).copy(parting = Parting.REMOVED, partingAt = 1))
        val (hub, house) = hub()
        hub.on()
        val peer = caller(2, greet = false)
        peer.say(greeting(2)); peer.say(FrameType.GROUP_ASK); peer.speak(1); peer.say(text(2))
        peer.say(FrameType.BURNED); peer.say(FrameType.BURN)
        assertThat(peer.answers(peer::any)).isEmpty()
        assertThat(house.told).containsExactly("opened", "up 2", "BURNED", "left").inOrder()
        assertThat(hub.engine.contacts.value).hasSize(1)
    }

    @Test fun `a long voice goes out sixteen frames at a time, and is read from the disk once for all`() = test {
        val notes = MemoryNotes()
        val (hub, house) = hub(2, 3, 4, notes = notes)
        hub.on()
        val callers = listOf(2, 3, 4).map { caller(it) }
        until { house.people.size == 4 }
        hub.engine.talk(HUB)!!.apply { repeat(1_000) { packet(ByteArray(120) { 1 }) }; end() }
        for (peer in callers) {
            val offer = GroupFrames.Offer.of(peer.any().body)!!
            assertThat(offer.packets).isEqualTo(1_000)
            assertThat(offer.author).isEqualTo(1)
            peer.has(bytes(offer.id), 0)
            val parts = peer.answers()
            assertThat(parts.map { it.type }.toSet()).containsExactly(FrameType.NOTE_PART)
            assertThat(parts.map { it.body[12].toInt() }).isEqualTo(List(15) { 0 } + 1)
        }
        assertThat(notes.reads.get()).isEqualTo(1)
    }

    @Test fun `what is said goes on over the line that was there when it was begun, and only to whom it is meant for`() = test {
        val (hub, house) = hub(2, 3, 4)
        hub.on()
        house.people += listOf(2, 3, 4)
        val peers = (2..4).map { caller(it) }
        fun live(peer: Peer) = peer.answers(peer::any).filter { it.type == FrameType.GROUP_LIVE }.map { GroupFrames.Live.of(it.body)!! }
        // The last one's version does not know of it.
        hub.engine.onThread { for (n in 2..3) hub.engine.begin("link$n", hearsLive = true) }
        val talk = hub.engine.talk(HUB)!!
        words("one", 9).forEach { talk.packet(it.toByteArray()) }
        val note = hub.engine.notes.notes.value.single()
        hub.engine.onThread { hub.engine.air(note, HUB, 1, setOf(2, 4)) }
        assertThat(live(peers[0]).map { it::class.java.simpleName }).containsExactly("Begun", "Pieces").inOrder()
        assertThat(live(peers[1]) + live(peers[2])).isEmpty()
        assertThat(hub.engine.passedOn(HUB)).isTrue()
        peers[0].close()
        until { "down 2" in house.told }
        words("two", 9).forEach { talk.packet(it.toByteArray()) }
        hub.engine.onThread { hub.engine.pour(note.id) }
        assertThat(hub.engine.passedOn(HUB)).isFalse()
        val again = caller(2, key = hubStore.saved.single { it.number == 2 }.key)
        hub.engine.onThread { hub.engine.begin("link2", hearsLive = true); hub.engine.pour(note.id) }
        assertThat(live(again)).isEmpty()
        // That it is over is said on any line.
        hub.engine.onThread { hub.engine.offAir(note.id, House.End.CUT) }
        assertThat(live(again).single()).isInstanceOf(GroupFrames.Live.Cut::class.java)
        assertThat(live(peers[1]) + live(peers[2])).isEmpty()
    }

    @Test fun `while somebody is heard as they speak voices and texts go as ever, for not everybody can hear it`() = test {
        val (hub, house) = hub(2, 3, 4, 5)
        hub.on()
        house.people += listOf(2, 3, 4, 5)
        val peers = (2..5).map { caller(it) }
        val talk = hub.engine.talk(HUB)!!
        words("one", 9).forEach { talk.packet(it.toByteArray()) }
        val note = hub.engine.notes.notes.value.single()
        hub.engine.onThread { hub.engine.begin("link2", hearsLive = true); hub.engine.air(note, HUB, 1, setOf(2)) }
        fun parts(peer: Peer) = peer.answers(peer::any).count { it.type == FrameType.NOTE_PART }
        fun offered(kind: Kind): List<Int> {
            for (peer in peers) peer.has(bytes(GroupFrames.Offer.of(generateSequence { peer.any() }.first { it.type == FrameType.GROUP_OFFER }.body)!!.also { assertThat(it.kind).isEqualTo(kind) }.id), 0)
            return peers.map(::parts)
        }
        // From one of them, and nobody answers for it.
        peers[0].start(7); repeat(200) { peers[0].say(FrameType.VOICE, ByteArray(120)) }; peers[0].end(200)
        assertThat(offered(Kind.VOICE)).containsExactly(14, 14, 14, 14)
        hub.type(HUB, "a word")
        assertThat(offered(Kind.TEXT)).containsExactly(1, 1, 1, 1)
        assertThat(hub.engine.passedOn(HUB)).isTrue()
    }

    @Test fun `while somebody is heard as they speak everything large goes in small lots, two in all`() = test {
        val (hub, house) = hub(2, 3, 4, 5)
        hub.on()
        house.people += listOf(2, 3, 4, 5)
        val peers = (2..5).map { caller(it) }
        val talk = hub.engine.talk(HUB)!!
        words("one", 9).forEach { talk.packet(it.toByteArray()) }
        val note = hub.engine.notes.notes.value.single()
        hub.engine.onThread { hub.engine.begin("link2", hearsLive = true); hub.engine.air(note, HUB, 1, setOf(2)) }
        assertThat(hub.engine.sendFile(HUB, Kind.PHOTO, ByteArray(500_000), 0, hub.clock)).isTrue()
        val file = bytes(hub.all(Kind.PHOTO).single().id)
        peers.forEach { peer -> generateSequence { peer.any() }.first { it.type == FrameType.GROUP_OFFER } }
        fun parts(peer: Peer) = peer.answers(peer::any).count { it.type == FrameType.NOTE_PART }
        peers.forEach { it.has(file, 0) }
        assertThat(peers.map(::parts)).containsExactly(4, 4, 0, 0)
        hub.engine.onThread { hub.engine.offAir(note.id, House.End.CUT) }
        val got = IntArray(4)
        until { peers.forEachIndexed { n, peer -> got[n] += parts(peer) }; got.count { it > 4 } == 2 }
    }

    @Test fun `nobody gets what is not owed to them, nor hears whose it is`() = test {
        val (hub, house) = hub(2, 3)
        hub.on()
        hub.type(HUB, "before they came")
        until { hub.reads().size == 1 }
        val note = hub.all().single()
        val peer = caller(2)
        peer.has(bytes(note.id), 0)
        assertThat(peer.answers(peer::any)).isEmpty()
        // One of their own by the same name does not get in its way.
        peer.say(FrameType.TEXT_OFFER, bytes(note.id) + ByteBuffer.allocate(12).putInt(1).putLong(0).array())
        assertThat(peer.any().count()).isEqualTo(0)
        peer.say(FrameType.NOTE_PART, bytes(note.id) + ByteBuffer.allocate(5).putInt(0).put(1).array() + byteArrayOf(0, 1, 65))
        assertThat(peer.any().count()).isEqualTo(1)
        until { hub.reads().size == 2 }
        assertThat(hub.reads().map { it.third }).containsExactly("before they came", "A").inOrder()
        assertThat(house.told).doesNotContain("burn by 2")
    }

    @Test fun `speech begun just as another line takes over is not said before the greeting, and arrives`() = test {
        val (hub, _) = hub(2)
        val (a, _) = member(2)
        hub.on(); a.on(); a.isThere()
        var spoken = false
        a.logs = { if (!spoken && it.startsWith("Line up")) { spoken = true; a.speak("group2", "in between") } }
        a.net.moves.value++
        until { spoken && a.reads().size == 1 }
        assertThat(hub.reads().single().third).isEqualTo(words("in between").joinToString(""))
        assertThat(a.net.dials).isEqualTo(2)
    }

    // ---- burning ----

    @Test fun `the author and the host burn for everybody, anybody else only does without`() = test {
        val (hub, house) = hub(2, 3)
        val (a, _) = member(2)
        hub.on(); a.on()
        a.isThere()
        val peer = caller(3)
        until { house.people.size == 3 }
        a.type("group2", "one"); a.type("group2", "two")
        until { hub.reads().size == 2 }
        val (one, two) = hub.all().filter { it.seq != 0L }
        // They were offered it and do not want it.
        assertThat(GroupFrames.Offer.of(peer.any().body)!!.id).isEqualTo(one.id)
        peer.say(FrameType.NOTE_BURN, bytes(one.id))
        until { hub.engine.notes.of(one.id)!!.owed.isEmpty() }
        assertThat(house.told.none { it.startsWith("burn") }).isTrue()
        assertThat(hub.all()).hasSize(2)
        // The author,
        until { a.reads().size == 2 }
        val own = a.all().first { a.said(it) == "one" }
        a.engine.burnNote(own.id)
        until { a.engine.notes.of(own.id) == null }
        assertThat(house.told).contains("burn by 2")
        until { hub.all().size == 1 }
        // and the host.
        hub.engine.burnNote(two.id)
        assertThat(house.told).contains("burn by null")
        until { a.all().isEmpty() }
        val burned = generateSequence { peer.any() }.filter { it.type == FrameType.NOTE_BURN }.take(2).toList()
        burned.forEach { peer.has(it.body.copyOf(8), NoteBook.GONE) }
        until { hub.engine.notes.of(one.id) == null && hub.engine.notes.of(two.id) == null }
        assertThat(hub.notes.about).isEmpty()
        assertThat(a.notes.about).isEmpty()
    }

    @Test fun `a burning that could not be written down is asked for again`() = test {
        val (hub, house) = hub(2)
        val (a, _) = member(2, askAgainMs = 100)
        hub.on(); a.on(); a.isThere()
        a.type("group2", "gone soon")
        until { a.reads().size == 1 }
        house.answersBurns = false
        a.engine.burnNote(a.all().single().id)
        until { house.told.count { it == "burn by 2" } >= 2 }
        assertThat(a.notes.about).hasSize(1)
        house.answersBurns = true
        until { a.notes.about.isEmpty() && hub.notes.about.isEmpty() }
        assertThat(a.net.dials).isEqualTo(1)
    }

    @Test fun `what burns by itself goes from one phone alone`() = test {
        val (hub, _) = hub(2)
        val (a, _) = member(2)
        hub.on(); a.on(); a.isThere()
        a.speak("group2", "mine")
        until { a.reads().size == 1 && hub.owed().isEmpty() }
        a.burnAfter = 1_000
        a.clock += 60_000
        a.engine.burnDue()
        assertThat(a.notes.about).isEmpty()
        delay(100)
        assertThat(hub.reads()).hasSize(1)
        // Offered to its author once more, whose phone knows only that it was theirs.
        a.net.cutEverything()
        until { a.net.dials == 2 }
        a.isThere()
        delay(50)
        assertThat(a.engine.notes.notes.value).isEmpty()
    }

    // ---- not now ----

    @Test fun `without room it is said that there is none, and once there is all of it comes over the same line`() = test {
        val notes = MemoryNotes()
        val (hub, _) = hub(2, notes = notes)
        val (a, _) = member(2, askAgainMs = 150)
        hub.on(); a.on(); a.isThere()
        notes.room = false
        a.speak("group2", "spoken")
        a.type("group2", "first"); a.type("group2", "second"); a.type("group2", "third")
        delay(400)
        assertThat(hub.engine.notes.notes.value).isEmpty()
        assertThat(a.all().none { it.delivered }).isTrue()
        notes.room = true
        until { a.reads().size == 4 }
        assertThat(hub.reads().filter { it.second == Kind.TEXT }.map { it.third }).containsExactly("first", "second", "third").inOrder()
        // Now nothing can be written, although there seemed to be room.
        notes.full = true
        a.speak("group2", "again")
        a.type("group2", "fourth")
        delay(400)
        assertThat(a.all().count { it.delivered }).isEqualTo(4)
        notes.full = false
        until { a.reads().size == 6 }
        assertThat(hub.reads()).hasSize(6)
        assertThat(a.net.dials).isEqualTo(1)
    }

    @Test fun `each thing that cannot be taken in is answered with not now`() = test {
        val notes = MemoryNotes()
        val (hub, house) = hub(2, notes = notes)
        hub.on()
        val peer = caller(2)
        fun notNow(id: Long) = peer.any().let { assertThat(it.type to it.body.toList()).isEqualTo(FrameType.NOTE_HAVE to (id(id) + ByteBuffer.allocate(4).putInt(WalkieEngine.NOT_NOW).array()).toList()) }
        notes.room = false
        house.told.clear()
        peer.speak(1); notNow(1)
        peer.offer(2, 9); notNow(2)
        peer.filmed(3, 9); notNow(3)
        peer.say(text(4)); notNow(4)
        peer.part(5, 0, listOf(byteArrayOf(1))); notNow(5)
        assertThat(house.told).isEmpty()
        notes.room = true
        // The same one twice cannot be: it is offered, and then what is here of it counts.
        peer.speak(6)
        assertThat(peer.any().count()).isEqualTo(10)
        val id = hereId("link2", "0000000000000006")
        assertThat(hub.engine.notes.of(id)!!.wire).isEqualTo("0000000000000006")
        until { peer.any().type == FrameType.GROUP_OFFER }
        peer.speak(6); notNow(6)
        peer.offer(6, 10)
        assertThat(peer.any().count()).isEqualTo(NoteBook.GONE)
        assertThat(house.told.count { it.startsWith("whole") }).isEqualTo(1)
        // Saving fails at the end.
        peer.offer(7, 1); peer.any()
        peer.say(text(8)); assertThat(peer.any().count()).isEqualTo(0)
        notes.full = true
        peer.part(8, 0, listOf(byteArrayOf(65))); notNow(8)
        notes.full = false
        peer.say(text(8)); assertThat(peer.any().count()).isEqualTo(1)
        assertThat(house.told.last()).isEqualTo("whole TEXT")
    }

    @Test fun `however often somebody says not now, each note waits once and is offered once`() = test {
        val (hub, house) = hub(2, 3, askAgainMs = 400)
        hub.on()
        val peer = caller(2)
        fun after(id: ByteArray, type: FrameType) = runBlocking {
            val before = hub.engine.underWay()
            repeat(1_000) { peer.has(id, WalkieEngine.NOT_NOW) }
            assertThat(peer.answers(peer::any)).isEmpty()
            assertThat(hub.engine.underWay()).isAtMost(before + 1)
            delay(600)
            assertThat(peer.answers(peer::any).map { it.type }).containsExactly(type)
        }
        hub.type(HUB, "wanted by nobody")
        val id = bytes(GroupFrames.Offer.of(peer.any().body)!!.id)
        repeat(2) { after(id, FrameType.GROUP_OFFER) }
        hub.engine.burnNote(hub.all().single().id)
        assertThat(peer.any().type).isEqualTo(FrameType.NOTE_BURN)
        repeat(2) { after(id, FrameType.NOTE_BURN) }
        // About one that they need not be told of it changes nothing.
        house.people += 3
        hub.type(HUB, "again")
        peer.has(peer.any().body.copyOf(8), 1)
        until { hub.owed() == listOf(3) }
        val other = hub.all().single().id
        hub.engine.onThread { hub.engine.notes.burnFor(other, setOf(3)) }
        val before = hub.engine.underWay()
        repeat(10) { peer.has(bytes(other), WalkieEngine.NOT_NOW) }
        assertThat(peer.answers(peer::any)).isEmpty()
        assertThat(hub.engine.underWay()).isAtMost(before)
    }

    @Test fun `nobody gets the same again and again`() = test {
        val notes = MemoryNotes()
        val (hub, house) = hub(2, 3, notes = notes)
        hub.on()
        val peer = caller(2); val other = caller(3)
        until { house.people.size == 3 }
        hub.speak(HUB, "voice", 1_000); hub.type(HUB, "text")
        for (kind in listOf(Kind.PHOTO, Kind.FILE)) assertThat(hub.engine.sendFile(HUB, kind, ByteArray(200_000), 0, 1, "a")).isTrue()
        val ids = List(4) { bytes(GroupFrames.Offer.of(peer.any().body)!!.id) }
        // One in each lot asks for an answer.
        var lots = 0
        fun ask(id: ByteArray, from: Int = 0) { peer.has(id, from); lots += peer.answers(peer::any).count { it.type == FrameType.NOTE_PART && it.body[12] == 1.toByte() } }
        repeat(100) { ids.forEach { ask(it) } }
        // The first time it is new to them.
        assertThat(lots).isEqualTo(4 + Allowance.MOST_AGAIN)
        assertThat(notes.reads.get()).isAtMost(4)
        // Not even a bit further on; the text is all of it there then.
        for (from in 1..9) ids.forEach { ask(it, from) }
        until { hub.all(Kind.TEXT).single().let { hub.engine.notes.of(it.id)!!.owed == setOf(3) } }
        assertThat(lots).isEqualTo(4 + Allowance.MOST_AGAIN)
        // That is their affair alone.
        val offer = GroupFrames.Offer.of(other.any().body)!!
        other.has(bytes(offer.id), 0)
        assertThat(generateSequence { other.any() }.first { it.type == FrameType.NOTE_PART }.body.copyOf(8)).isEqualTo(bytes(offer.id))
        // Another line does not make them somebody new, but what they have not had they may have.
        peer.close()
        until { "down 2" in house.told }
        val again = caller(2, key = hubStore.saved.first { it.number == 2 }.key)
        val offers = List(3) { GroupFrames.Offer.of(again.any().body)!! }
        for (kind in listOf(Kind.PHOTO, Kind.FILE)) again.has(bytes(offers.first { it.kind == kind }.id), if (kind == Kind.FILE) 0 else 16)
        val parts = again.answers(again::any)
        assertThat(parts.map { it.type }.toSet()).containsExactly(FrameType.NOTE_PART)
        assertThat(parts.map { bytes(offers.first { it.kind == Kind.PHOTO }.id).contentEquals(it.body.copyOf(8)) }.toSet()).containsExactly(true)
    }

    @Test fun `one that somebody has had too often waits alone, and what is newer goes to them at once`() = test {
        val (hub, house) = hub(2, 3, askAgainMs = 700)
        hub.on()
        val peer = caller(2); caller(3)
        until { house.people.size == 3 }
        fun offered() = GroupFrames.Offer.of(generateSequence { peer.any() }.first { it.type == FrameType.GROUP_OFFER }.body)!!
        fun Peer.parts() = answers(::any).count { it.type == FrameType.NOTE_PART }
        val old = HashMap<Kind, ByteArray>()
        hub.speak(HUB, "half sent", 200); old[Kind.VOICE] = bytes(offered().id)
        hub.type(HUB, "half sent ".repeat(300)); old[Kind.TEXT] = bytes(offered().id)
        repeat(Allowance.MOST_AGAIN / 2 + 1) { for (id in old.values) { peer.has(id, 0); peer.parts() } }
        for (kind in listOf(Kind.VOICE, Kind.TEXT)) {
            peer.has(old.getValue(kind), 0)
            assertThat(peer.parts()).isEqualTo(0)
            // What came after it does not wait until it may go again, nor for the next time it is asked about.
            val from = System.nanoTime()
            repeat(3) { n ->
                if (kind == Kind.VOICE) hub.speak(HUB, "newer $n") else hub.type(HUB, "newer $n")
                val offer = generateSequence { offered() }.first { !bytes(it.id).contentEquals(old[Kind.VOICE]) && !bytes(it.id).contentEquals(old[Kind.TEXT]) }
                assertThat(offer.kind).isEqualTo(kind)
                peer.has(bytes(offer.id), 0)
                assertThat(peer.parts()).isEqualTo(1)
                peer.has(bytes(offer.id), offer.packets)
            }
            assertThat((System.nanoTime() - from) / 1_000_000).isLessThan(600)
        }
        // They are offered again, one at a time, and once the day is over they may have them.
        val again = List(2) { bytes(offered().id).toList() }
        assertThat(again).containsExactlyElementsIn(old.values.map { it.toList() })
        assertThat(peer.answers(peer::any)).isEmpty()
        hub.ahead += DAY
        peer.has(old.getValue(Kind.VOICE), 0)
        assertThat(peer.parts()).isGreaterThan(0)
        assertThat(hub.engine.contacts.value.first { it.contact.number == 2 }.status).isEqualTo(LinkStatus.CONNECTED)
    }

    @Test fun `what is lost with each line is sent again, however often`() {
        var now = 5L
        val allowance = Allowance { now }
        // The largest file, and after every lot the line goes, with half of the lot.
        var here = 0
        while (here < GROUP_FILE_MOST / NoteBook.PIECE) { assertThat(allowance.maySend("a", here)).isTrue(); allowance.sent("a", here + 16); here += 8 }
        repeat(Allowance.MOST_AGAIN) { allowance.maySend("a", 0) }
        assertThat(allowance.maySend("a", 0)).isFalse()
        // What is new to them they may always have.
        assertThat(allowance.maySend("a", here + 8)).isTrue()
        assertThat(allowance.maySend("b", 0)).isTrue()
        now += DAY
        assertThat(allowance.maySend("a", 0)).isTrue()
    }

    @Test fun `the host waits as well when a member has no room`() = test {
        val (hub, _) = hub(2, askAgainMs = 150)
        val (a, _) = member(2)
        hub.on(); a.on(); a.isThere()
        a.notes.room = false
        hub.type(HUB, "one"); hub.type(HUB, "two"); hub.speak(HUB, "three")
        delay(400)
        assertThat(hub.owed()).containsExactly(2, 2, 2)
        a.notes.room = true
        until { a.reads().size == 3 && hub.owed().isEmpty() }
        assertThat(a.reads()).isEqualTo(hub.reads())
        assertThat(a.net.dials).isEqualTo(1)
    }

    @Test fun `one that is never answered holds up the others for a while only`() = test {
        hubStore.saved = listOf(guest(2))
        val house = Small(HUB, true, 1)
        val hub = Phone(hubStore, stalledMs = 100, house = house).also { house.engine = it.engine }
        hub.on()
        val peer = caller(2)
        repeat(6) { hub.type(HUB, "text $it") }
        val offers = generateSequence { peer.any() }.map { GroupFrames.Offer.of(it.body)!! }.take(6).toList()
        assertThat(offers.map { it.order }).isInStrictOrder()
        delay(150)
        peer.has(bytes(offers[0].id), 0)
        assertThat(peer.any().type).isEqualTo(FrameType.NOTE_PART)
    }

    @Test fun `one member can only ask so much of the host's phone`() = test {
        val (hub, _) = hub(2, 3, fileMost = 10_000)
        hub.on()
        val peer = caller(2)
        fun offer(id: Long): Int { peer.say(text(id, total = 2)); return peer.any().count() }
        repeat(8) { assertThat(offer(it.toLong())).isEqualTo(0) }
        // So many are not here yet,
        assertThat(offer(8)).isEqualTo(WalkieEngine.NOT_NOW)
        // but any of those can go on.
        assertThat(offer(3)).isEqualTo(0)
        repeat(8) { peer.say(FrameType.NOTE_BURN, id(it.toLong())); assertThat(peer.any().count()).isEqualTo(NoteBook.GONE) }
        // Now nothing of them is left, and yet it was eight of twenty.
        assertThat(hub.engine.notes.unfinished("link2")).isEqualTo(0)
        repeat(12) { peer.say(text(100L + it, total = 99)); assertThat(peer.any().count()).isEqualTo(NoteBook.GONE) }
        assertThat(offer(50)).isEqualTo(WalkieEngine.NOT_NOW)
        // Nobody else is held to that.
        val other = caller(3)
        other.say(text(1)); assertThat(other.any().count()).isEqualTo(0)
        // Too large for ever.
        fun file(id: Long, total: Int) { other.say(FrameType.FILE_OFFER, id(id) + ByteBuffer.allocate(21).putInt(total).putLong(0).putLong(1).put(65).array()) }
        file(2, 7); assertThat(other.any().count()).isEqualTo(NoteBook.GONE)
        file(3, 6); assertThat(other.any().count()).isEqualTo(0)
        assertThat(hub.engine.sendFile(HUB, Kind.FILE, ByteArray(10_001), 0, 1, "a")).isFalse()
        assertThat(hub.engine.sendFile(HUB, Kind.FILE, ByteArray(10_000), 0, 1, "a")).isTrue()
    }

    @Test fun `what one member may send in a day is counted, spoken or not`() = test {
        val (hub, _) = hub(2, 3, dayMost = 100_000)
        hub.on()
        val sends = caller(2); val speaks = caller(3)
        fun offer(peer: Peer, id: Long): Int { peer.say(text(id, total = 2)); return generateSequence { peer.any() }.first { it.type == FrameType.NOTE_HAVE }.count() }
        sends.say(FrameType.PHOTO_OFFER, id(1) + ByteBuffer.allocate(12).putInt(60).putLong(0).array()); assertThat(sends.any().count()).isEqualTo(0)
        speaks.start(1)
        repeat(55) { sends.part(1, it, listOf(ByteArray(1_800))); assertThat(sends.any().count()).isEqualTo(it + 1); speaks.say(FrameType.VOICE, ByteArray(1_800)) }
        // The same once more is not counted again.
        repeat(9) { sends.part(1, 3, listOf(ByteArray(1_800))); assertThat(sends.any().count()).isEqualTo(55) }
        for ((n, peer) in listOf(sends, speaks).withIndex()) assertThat(offer(peer, 10L + n)).isEqualTo(0)
        sends.part(1, 55, listOf(ByteArray(1_800))); assertThat(sends.any().count()).isEqualTo(56)
        speaks.say(FrameType.VOICE, ByteArray(1_800))
        for ((n, peer) in listOf(sends, speaks).withIndex()) assertThat(offer(peer, 20L + n)).isEqualTo(WalkieEngine.NOT_NOW)
        // What was begun can still come to its end.
        sends.part(1, 56, List(1) { ByteArray(1_800) }); assertThat(sends.any().count()).isEqualTo(57)
        speaks.end(56)
        until { hub.all(Kind.VOICE).size == 1 }
    }

    @Test fun `the allowance comes back with time`() {
        var now = 5L
        val allowance = Allowance { now }
        repeat(20) { assertThat(allowance.mayBegin(7)).isTrue(); allowance.begun() }
        assertThat(allowance.mayBegin(0)).isFalse()
        now += 60_000
        assertThat(allowance.mayBegin(8)).isFalse()
        assertThat(allowance.mayBegin(0)).isTrue()
        repeat(300) { allowance.came(1024 * 1024) }
        assertThat(allowance.mayBegin(0)).isFalse()
        now += DAY
        assertThat(allowance.mayBegin(0)).isTrue()
    }

    // ---- restarts ----

    @Test fun `a hub that starts again is asked and asks for the rest, and nothing comes twice`() = test {
        val notes = MemoryNotes()
        val (first, house) = hub(2, 3, notes = notes)
        val (a, aHouse) = member(2); val (b, bHouse) = member(3)
        first.on(); a.on(); b.on()
        a.isThere(); b.isThere()
        until { house.people.size == 3 }
        repeat(5) { a.type("group2", "text $it"); first.type(HUB, "host $it") }
        until { first.reads().size >= 3 }
        first.engine.stop()
        repeat(3) { a.speak("group2", "voice $it") }
        val (again, house2) = hub(2, 3, notes = notes)
        house2.people += setOf(2, 3)
        // Those that had come and had no place yet are for the house to find.
        val waiting = notes.about.values.filter { it.whole && it.seq == 0L }.sortedBy { it.at }
        again.on()
        again.engine.onThread { waiting.forEach(house2::post) }
        until { listOf(again, a, b).all { it.reads().size == 13 } }
        assertThat(a.reads()).isEqualTo(again.reads())
        assertThat(b.reads()).isEqualTo(again.reads())
        assertThat(aHouse.wholes.map { it.id }.toSet()).hasSize(aHouse.wholes.size)
        assertThat(bHouse.wholes).hasSize(13)
    }

    // ---- beside contacts ----

    @Test fun `contacts say that they know of groups only where there are any, and are heard about them`() = test {
        val heard = CopyOnWriteArrayList<String>()
        val aside = object : Aside {
            override fun canGroups(contactId: String, yes: Boolean) { heard += "can $yes" }
            override fun frame(contactId: String, frame: Frame) { heard += "${frame.type}" }
        }
        withPeer(Phone(aside = aside)) { a, peer ->
            heard.clear()
            val invite = GroupFrames.Invited("0".repeat(32), true, "Hiking").frame()!!
            assertThat(peer.any().body).isEqualTo(byteArrayOf(3))
            assertThat(a.engine.tellPair(a.only.contact.id, invite)).isFalse()
            peer.say(FrameType.CAN, byteArrayOf(1))
            until { heard.size == 1 }
            assertThat(a.engine.tellPair(a.only.contact.id, invite)).isFalse()
            peer.say(FrameType.CAN, byteArrayOf(3))
            peer.say(FrameType.GROUP_INVITE); peer.say(FrameType.GROUP_REPLY); peer.say(FrameType.GROUP_IS)
            until { heard.size == 4 }
            assertThat(a.engine.tellPair(a.only.contact.id, invite)).isTrue()
            assertThat(peer.next().type).isEqualTo(FrameType.GROUP_INVITE)
            peer.answers()
            assertThat(heard).containsExactly("can false", "can true", "GROUP_INVITE", "GROUP_REPLY").inOrder()
        }
        // The other way round: with none, it is as it was.
        withPeer { _, peer -> assertThat(peer.any().body).isEqualTo(byteArrayOf(1)) }
    }

    private companion object {
        const val HUB = "hub"
        /** Slow enough that a busy laptop is not taken for a line gone silent, and called again. */
        const val PING = 1_000L
        const val DAY = 24 * 60 * 60 * 1000L
    }
}
