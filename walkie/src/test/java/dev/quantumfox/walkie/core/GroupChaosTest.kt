package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import org.junit.Test
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicInteger
import kotlin.random.Random

/** Whatever comes, in whatever order. Each run that fails says by which number it can be had again. */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupChaosTest : GroupPhonesTest() {

    // ---- bytes ----

    private val some = "ab".repeat(8)
    private val people = listOf(GroupFrames.Person(1, "Mal", host = true), GroupFrames.Person(2, "Ann"), GroupFrames.Person(3, "Bob", incognito = true))
    private val asks = GroupFrames.What.entries.map { GroupFrames.Ask(some, it, 2, when (it) { GroupFrames.What.ASK -> Handover.newKeys().public; GroupFrames.What.ALLOW -> ByteArray(1_245); else -> Frame.EMPTY }).frame()!! }
    private fun offers() = Kind.entries.map { kind ->
        val file = kind == Kind.FILE
        GroupFrames.Offer(some.replace("ab", "a${kind.ordinal}"), kind, if (kind == Kind.TEXT) 2 else 9, 5, 5, 7L + kind.ordinal, 1, "Mal", lengthMs = if (kind == Kind.VIDEO) 5 else 0, size = if (file) 9_000 else 0, fileName = if (file) "a.pdf" else "").frame()!!
    }
    /** As one of the others would offer them, and what goes with that. */
    private fun notes(id: ByteArray) = listOf(
        Frame(FrameType.VOICE_START, id + Quality.STANDARD.code), Frame(FrameType.VOICE, ByteArray(40)), Frame(FrameType.VOICE_END, byteArrayOf(0, 0, 0, 9)),
        Frame(FrameType.NOTE_OFFER, id + ByteBuffer.allocate(13).putInt(9).put(Quality.STANDARD.code).putLong(0).array()),
        Frame(FrameType.VIDEO_OFFER, id + ByteBuffer.allocate(16).putInt(9).putLong(0).putInt(5).array()),
        Frame(FrameType.VIDEO_LIVE, id + ByteBuffer.allocate(9).putLong(0).put(1).array()),
        Frame(FrameType.PHOTO_OFFER, id + ByteBuffer.allocate(12).putInt(9).putLong(0).array()),
        Frame(FrameType.TEXT_OFFER, id + ByteBuffer.allocate(12).putInt(1).putLong(0).array()),
        Frame(FrameType.FILE_OFFER, id + ByteBuffer.allocate(21).putInt(9).putLong(0).putLong(9_000).put(65).array()),
        Frame(FrameType.NOTE_PART, id + ByteBuffer.allocate(12).putInt(0).put(1).putShort(5).put(ByteArray(5)).array()),
        Frame(FrameType.NOTE_HAVE, id + byteArrayOf(0, 0, 0, 3)), Frame(FrameType.NOTE_BURN, id),
    )

    /** Every sort of frame with bytes by chance, and each of [meant] cut short anywhere and with some of it changed. Those that would only end it are left out. */
    private fun Peer.nonsense(meant: List<Frame>, random: Random, but: Set<FrameType>) {
        for (type in FrameType.entries - but) for (size in (0..40) + listOf(300, 1_900)) say(type, random.nextBytes(size))
        for (frame in meant) {
            for (size in 0 until frame.body.size step (1 + frame.body.size / 60)) say(frame.type, frame.body.copyOf(size))
            repeat(40) { say(frame.type, frame.body.copyOf().also { body -> if (body.isNotEmpty()) repeat(1 + random.nextInt(3)) { body[random.nextInt(body.size)] = random.nextInt().toByte() } }) }
        }
        for (frame in (meant + meant + meant).shuffled(random)) say(frame)
        answers(::any)
    }
    private fun Somebody.unhurt(at: String) = assertWithMessage(at).that(phone.logged.filter { "Exception" in it || "Error" in it }).isEmpty()

    @Test fun `whatever one of the others says, the whole hall stands and everybody else has what they had`() = test {
        for (seed in 0 until 6) {
            val at = "run $seed"
            val random = Random(seed)
            val (hub, a) = together("Ann")
            a.type("before")
            listOf(hub, a).alike(1)
            val peer = caller(hub.way())
            peer.nonsense(notes(Random(seed).nextBytes(8)) + asks + listOf(GroupFrames.Hello("Mal", false).frame()!!, trap()), random, setOf(FrameType.BURN, FrameType.PING, FrameType.PONG))
            hub.unhurt(at); a.unhurt(at)
            // What they really did say is one's own fault to have a friend like that, but nobody else said it.
            assertWithMessage(at).that(hub.reads().filter { !it.startsWith("3 Mal ") }).containsExactly("2 Ann TEXT before")
            assertWithMessage(at).that(hub.now.present.map { it.name }).containsExactly("Sam", "Ann", "Mal").inOrder()
            assertWithMessage(at).that(hub.now.name).isEqualTo("Hiking")
            assertWithMessage(at).that(hub.engine.contacts.value.all { it.status == LinkStatus.CONNECTED }).isTrue()
            a.type("after")
            until { "after" in hub.texts() && a.reads() == hub.reads() }
            // And it is still possible to be rid of them, with nothing of theirs left lying.
            assertThat(hub.hall.remove(hub.group, 3, wipe = false)).isTrue()
            until { hub.owed().isEmpty() }
            hub.sound(at)
            for (one in listOf(a, hub)) one.off()
        }
    }

    @Test fun `whatever a host says, only their own group is what they make of it`() = test {
        for (seed in 0 until 6) {
            val at = "run $seed"
            val random = Random(seed)
            val hub = host()
            val a = hub.lets(Somebody("Ann"))
            val (mal, bad) = a.hostedByHand()
            val group = GroupFrames.Group("Trap", 2, people, true, true, missed = 5, gone = setOf(4, 5)).frame()!!
            // Before both know who is who, and after.
            mal.nonsense(asks + offers(), random, setOf(FrameType.BURN, FrameType.GROUP_OUT, FrameType.PING, FrameType.PONG, FrameType.CALL_AGAIN, FrameType.GROUP_IS))
            assertWithMessage(at).that(a.reads(bad)).isEmpty()
            mal.say(group)
            until { a.engine.begun(bad) }
            mal.nonsense(listOf(group, GroupFrames.Talking(listOf(1, 3)).frame()!!) + asks + offers() + notes(ByteArray(8) { 9 }).takeLast(3), random, setOf(FrameType.BURN, FrameType.GROUP_OUT, FrameType.PING, FrameType.PONG, FrameType.CALL_AGAIN))
            a.unhurt(at)
            assertWithMessage(at).that(a.now.name).isEqualTo("Hiking")
            assertWithMessage(at).that(a.now.present.map { it.name }).containsExactly("Sam", "Ann").inOrder()
            a.type("elsewhere")
            until { a.reads() == listOf("2 Ann TEXT elsewhere") && hub.reads() == a.reads() }
            assertThat(a.hall.leave(bad, delete = true)).isTrue()
            assertThat(mal.first(FrameType.BURN).body).isEmpty()
            mal.say(FrameType.BURNED)
            until { a.disk.saved.links.size == 1 }
            until { a.disk.saved.let { it.group(bad) == null && it.leftOver.isEmpty() } }
            a.sound(at)
            for (one in listOf(a, hub)) one.off()
            directory.clear()
        }
    }

    @Test fun `whatever a contact says about groups, they stay a contact and the groups stay as they are`() = test {
        val hub = host()
        val phone = Phone(aside = hub.hall)
        hub.hall.pairs = phone.engine
        withPeer(phone) { _, peer ->
            hub.hall.contactsAre()
            val token = "cd".repeat(16)
            val way = Invite("a".repeat(56) + ".onion", ByteArray(32) { 1 }, hub.phone.clock + HOUR)
            val meant = listOf(GroupFrames.Invited(token, true, "Trap").frame()!!, GroupFrames.Invited(token, false, "Trap").frame()!!) +
                GroupFrames.Step.entries.map { GroupFrames.Reply(token, it, way.takeIf { _ -> it == GroupFrames.Step.WAY_IN }).frame()!! }
            for (seed in 0 until 10) {
                val random = Random(seed)
                peer.say(FrameType.CAN, byteArrayOf(3))
                for (type in listOf(FrameType.GROUP_INVITE, FrameType.GROUP_REPLY)) for (size in 0..60) peer.say(type, random.nextBytes(size))
                for (frame in meant) {
                    for (size in 0 until frame.body.size) peer.say(frame.type, frame.body.copyOf(size))
                    repeat(60) { peer.say(frame.type, frame.body.copyOf().also { it[random.nextInt(it.size)] = random.nextInt().toByte() }) }
                }
                for (frame in (meant + meant).shuffled(random)) peer.say(frame)
                peer.answers(peer::any)
                hub.engine.onThread { }
                hub.unhurt("run $seed")
                val records = hub.book.records.value
                assertWithMessage("run $seed").that(records.invitesIn.size).isAtMost(20)
                assertWithMessage("run $seed").that(records.groups.map { it.id }).containsExactly(hub.group)
                assertWithMessage("run $seed").that(records.links).isEmpty()
            }
            assertThat(phone.only.status).isEqualTo(LinkStatus.CONNECTED)
            assertThat(phone.net.dials).isEqualTo(0)
        }
    }

    // ---- everything there is to be done, in any order ----

    /** Nothing is there that nothing says anything about, and nothing is said to be there that is not. */
    private fun Somebody.sound(at: String) {
        val r = disk.saved
        fun its(what: String) = assertWithMessage("$at: $name, $what")
        its("of nobody").that(notes.about.values.filter { r.group(it.contactId) == null && r.link(it.contactId) == null }).isEmpty()
        its("without a word about it").that(notes.sound.keys - notes.about.keys).isEmpty()
        its("without its sound").that(notes.about.values.filter { !it.burned && it.whole && (notes.sound[it.id]?.size ?: 0) < it.count }).isEmpty()
        its("still to go").that(r.leftOver).isEmpty()
        its("without a group").that(r.links.filter { r.group(it.group) == null && it.parting == Parting.NONE }).isEmpty()
    }

    private inner class Run(private val seed: Int) {
        private val random = Random(seed)
        private val io = Dispatchers.IO.limitedParallelism(40)
        private var made = 0
        private var said = 0
        /** Something said, by whom, and who was there and has to have it in the end if both still are. */
        private inner class Said(val by: String, val what: String) { val to = (there + hub).map { it.name } }
        private val all = ArrayList<Said>()
        private lateinit var hub: Somebody
        private val there = ArrayList<Somebody>()
        /** Out by now, and [there] no longer. */
        private val gone = ArrayList<Somebody>()
        private val did = StringBuilder()

        /** They are all put down in one list, to be turned off in the end. */
        private fun phone(name: String, disk: Disk = Disk(), notes: MemoryNotes = MemoryNotes()) = synchronized(phones) { Somebody(name, disk, notes, askAgainMs = 50, io = io).also { mine += it.phone } }
        private val mine = HashSet<Phone>()

        private suspend fun joins() {
            val one = phone("P${++made}")
            hub.lets(one, incognito = random.nextInt(4) == 0)
            there += one
        }

        /** Turned off as by a flat battery: from one moment on nothing is written down any more, nor said. */
        private suspend fun dies(one: Somebody): Somebody {
            one.disk.full = true; one.notes.full = true
            val disk = Disk(one.disk.saved); val notes = one.notes.copy()
            one.phone.net.online.value = null
            one.phone.net.cutEverything()
            one.off()
            return phone(one.name, disk, notes).also { it.group = one.group; it.phone.clock = one.phone.clock; it.on() }
        }

        private suspend fun step() {
            val one = (there + hub).random(random)
            val what = random.nextInt(100)
            did.append(" ").append(one.name).append(":").append(what)
            when {
                what < 40 -> "${one.name} says ${++said}".let { one.type(it); all += Said(one.name, it) }
                what < 55 -> "${one.name} speaks ${++said}".let { one.speak(it, 5 + random.nextInt(30)); all += Said(one.name, it) }
                what < 60 -> { val talk = one.begin(); talk.say("half", 20); if (random.nextBoolean()) talk.end() else { delay(5); talk.end() } }
                what < 65 -> one.send(1 + random.nextInt(60_000))
                what < 72 -> if (there.size < 5) joins()
                what < 78 -> if (one !== hub) { there -= one; gone += one; assertThat(one.hall.leave(one.group, delete = random.nextBoolean())).isTrue() }
                what < 84 -> if (one !== hub) { there -= one; gone += one; assertThat(hub.hall.remove(hub.group, one.number, wipe = random.nextBoolean())).isTrue() }
                what < 90 -> one.phone.net.cutEverything()
                what < 96 -> if (one === hub) hub = dies(one) else there[there.indexOf(one)] = dies(one)
                else -> hub.hall.queue(hub.group, random.nextBoolean())
            }
            if (random.nextInt(3) == 0) delay(random.nextLong(12))
        }

        /** Everything of the group by its place there. */
        private fun Somebody.placed() = engine.notes.notes.value.filter { it.contactId == group && it.whole }.associate { it.seq to "${it.author} ${it.from} ${it.kind} ${engine.notes.audio(it.id).sumOf { p -> p.contentHashCode() }}" }
        /** Speech too, by its first words. */
        private fun Somebody.words() = reads().filter { " TEXT " in it || " VOICE " in it }.map { it.substringAfter(" TEXT ").substringAfter(" VOICE ").substringBefore(" 0 ") }

        suspend fun run() {
            hub = phone("Sam").on().also { it.group = it.hall.start("Hiking", "Sam")!!.id }
            repeat(2) { joins() }
            repeat(25) { step() }
            val here = there + hub
            val names = here.map { it.name }
            val over = withTimeoutOrNull(9_000) {
                until {
                    here.all { one -> one.engine.contacts.value.all { it.contact.parting != Parting.NONE || it.status == LinkStatus.CONNECTED } && one.now.present.map { it.number } == hub.now.present.map { it.number } } &&
                        hub.owed().isEmpty() && here.all { one -> one.engine.notes.notes.value.none { it.contactId != one.group || it.seq == 0L || !it.whole } } &&
                        all.filter { it.by in names }.all { it.what in hub.words() } &&
                        gone.all { one -> one.disk.saved.let { r -> r.links.all { it.parting != Parting.NONE } && r.group(one.group)?.state != GroupRecord.State.IN } }
                }
            }
            assertWithMessage("run $seed, it never came to rest:$did; ${told(here + gone)}").that(over).isNotNull()
            val at = "run $seed,$did"
            // Whoever has heard that it is over may not get to say so any more. Then the other waits for that, but not for ever.
            for (one in gone + hub) if (one.disk.saved.links.any { it.parting != Parting.NONE }) {
                if (withTimeoutOrNull(100) { until { one.disk.saved.links.none { it.parting != Parting.NONE } } } != null) continue
                one.phone.clock += 31 * 24 * HOUR
                one.tidied()
                withTimeoutOrNull(2_000) { until { one.disk.saved.links.none { it.parting != Parting.NONE } } }
            }
            assertWithMessage(at).that(gone.flatMap { it.disk.saved.links }).isEmpty()
            assertWithMessage(at).that(hub.disk.saved.links.map { it.number to it.parting }).containsExactlyElementsIn(there.map { it.number to Parting.NONE })
            val ofHub = hub.placed()
            for (one in here) {
                one.sound(at)
                assertWithMessage("$at: twice at ${one.name}").that(one.words().filter { it.startsWith("P") || it.startsWith("Sam") }).containsNoDuplicates()
                // The very same in the very same order, and all that was said since they came.
                val its = one.placed()
                assertWithMessage("$at: ${one.name}").that(its).isEqualTo(ofHub.filterKeys { it in its })
                assertWithMessage("$at: ${one.name}").that(its.keys.toList()).isInStrictOrder()
                assertWithMessage("$at: ${one.name}").that(one.words()).containsAtLeastElementsIn(all.filter { it.by in names && one.name in it.to }.map { it.what })
                assertWithMessage("$at: ${one.name}").that(one.notes.about.values.filter { it.burned || it.owed.isNotEmpty() }).isEmpty()
                assertWithMessage("$at: ${one.name}").that(one.phone.logged.filter { it.startsWith("Group") && "Exception" in it }).isEmpty()
            }
            for (one in gone) {
                one.sound(at)
                assertWithMessage("$at: ${one.name} is out").that(one.disk.saved.group(one.group)?.state).isNotEqualTo(GroupRecord.State.IN)
                assertWithMessage("$at: twice at ${one.name}").that(one.words().filter { it.startsWith("P") || it.startsWith("Sam") }).containsNoDuplicates()
            }
            for (one in here + gone) one.off()
            synchronized(phones) { phones -= mine }
        }
        private fun told(all: List<Somebody>) = all.joinToString("; ") { one ->
            "${one.name} ${one.disk.saved.group(one.group)?.state} ${one.disk.saved.links.map { "${it.number} ${it.parting}" }} ${one.engine.contacts.value.map { it.status }} " +
                "${one.engine.notes.notes.value.filter { it.seq == 0L || !it.whole || one.engine.notes.of(it.id)?.owed?.isNotEmpty() == true }.map { "${it.kind} ${it.count}/${it.total} ${it.seq != 0L} ${one.engine.notes.of(it.id)?.owed}" }}"
        }
    }

    @Test fun `a hundred random runs of coming, speaking, leaving, being put out and dying leave nothing over and nothing twice`() = runBlocking {
        withTimeout(120_000) { withContext(Dispatchers.Default) {
            val next = AtomicInteger()
            // Some side by side, as most of it is waiting.
            List(6) { async { while (true) { val seed = next.getAndIncrement(); if (seed >= 100) break; Run(seed).run() } } }.awaitAll()
        } }
        Unit
    }
}
