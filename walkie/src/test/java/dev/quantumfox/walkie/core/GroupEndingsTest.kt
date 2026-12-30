package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.delay
import org.junit.Test
import java.io.IOException
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** How a group ends, for one person or for all, and what waits no longer once its time is up. */
class GroupEndingsTest : GroupPhonesTest() {

    private fun Somebody.links() = disk.saved.links.filter { it.group == group }
    private fun Somebody.written() = disk.saved.group(group)
    private fun Somebody.names() = now.present.map { it.name }
    /** Nothing says any more that anybody has yet to be told. */
    private fun Somebody.told() = links().none { it.parting != Parting.NONE }
    /** What is on the disk of this group, or under the id of somebody's link to it. */
    private fun Somebody.kept() = notes.about.values.filter { it.contactId == group || disk.saved.group(it.contactId) == null }
    private fun Somebody.dial(yes: Boolean) { phone.net.online.value = if (yes) 1 else null }

    /** Each has said something, and everybody has all of it. */
    private suspend fun List<Somebody>.talked() = also { all -> for ((n, one) in withIndex()) { one.type("by ${one.name}"); all.alike(n + 1) } }

    // ---- somebody is put out ----

    @Test fun `whoever is removed keeps the messages and gets no more, and the others see it at once`() = test {
        val all = together("Ann", "Bob").talked()
        val (hub, a, b) = all
        assertThat(hub.hall.remove(hub.group, 2, wipe = false)).isTrue()
        // From this moment on, whether they have heard of it or not.
        assertThat(hub.names()).containsExactly("Sam", "Bob").inOrder()
        until { a.now.state == GroupRecord.State.OUT && b.names() == listOf("Sam", "Bob") }
        until { hub.told() && a.links().isEmpty() }
        hub.type("later"); b.type("later too")
        listOf(hub, b).let { two -> until { two.all { it.reads().size == 5 } } }
        assertThat(a.texts()).containsExactly("by Sam", "by Ann", "by Bob").inOrder()
        assertThat(a.engine.contacts.value).isEmpty()
        // There is nothing to be said there any more, nor to be recorded.
        assertThat(a.engine.talk(a.group)).isNull()
        assertThat(a.engine.film(a.group, 1)).isNull()
        assertThat(a.engine.connected(a.group)).isFalse()
        // Once is enough, the host stays, and it is not for others to say.
        assertThat(hub.hall.remove(hub.group, 2, wipe = true)).isFalse()
        assertThat(hub.hall.remove(hub.group, 1, wipe = true)).isFalse()
        assertThat(b.hall.remove(b.group, 1, wipe = true)).isFalse()
        assertThat(a.hall.leave(a.group, delete = true)).isFalse()
        // Of theirs one can be taken away here, and then it is gone without a trace.
        a.engine.burnNote(a.engine.notes.notes.value.first { !it.mine }.id)
        assertThat(a.notes.about).hasSize(2)
        assertThat(b.phone.net.dials).isEqualTo(1)
        for (one in all) assertThat(one.phone.logged.filter { it.startsWith("Group") }).isEmpty()
    }

    @Test fun `removed and wiped, that group is gone from their phone and nothing else`() = test {
        val all = together("Ann", "Bob").talked()
        val (hub, a, b) = all
        // Another of the same host's, one of Ann's own, and one of somebody else's.
        val first = hub.group; val mine = a.group
        hub.group = hub.hall.start("Fishing", "Sam")!!.id
        val second = a.hall.joinWith(hub.way(), "Ann", false)!!
        val own = a.hall.start("Own", "Ann")!!.id
        val eve = host("Eve")
        val third = a.hall.joinWith(eve.way(), "Ann", false)!!
        until { a.engine.begun(second) && a.engine.begun(third) }
        for (group in listOf(second, own, third)) { a.group = group; a.type("elsewhere") }
        until { hub.reads().size == 1 && eve.reads().size == 1 && a.notes.about.values.count { it.seq != 0L && it.owed.isEmpty() } == 6 }
        delay(50)
        a.group = mine
        val notes = a.notes.about.filterValues { it.contactId != mine }; val sound = a.notes.sound.filterKeys { it in notes }
        val groups = a.disk.saved.groups.filter { it.id != mine }; val links = a.disk.saved.links.filter { it.id != mine }
        assertThat(hub.hall.remove(first, 2, wipe = true)).isTrue()
        until { a.now.state == GroupRecord.State.WIPED && a.links().isEmpty() }
        assertThat(a.notes.about).isEqualTo(notes)
        assertThat(a.notes.sound).isEqualTo(sound)
        assertThat(a.disk.saved.groups.filter { it.id != mine }).isEqualTo(groups)
        assertThat(a.disk.saved.links).isEqualTo(links)
        // With the host and the others all of it stays, theirs too.
        assertThat(hub.reads(first)).hasSize(3)
        assertThat(b.reads()).isEqualTo(hub.reads(first))
        until { hub.disk.saved.links.none { it.parting != Parting.NONE } }
        // The line that says so is left, until nobody wants it any more.
        assertThat(a.now.let { it.name to it.people }).isEqualTo("Hiking" to emptyList<PersonRecord>())
        assertThat(a.hall.forget(mine)).isTrue()
        assertThat(a.written()).isNull()
        assertThat(a.disk.saved.leftOver).isEmpty()
        a.group = second; a.type("still")
        until { hub.texts() == listOf("elsewhere", "still") }
    }

    @Test fun `whoever is away for a week hears of it when they are back`() = test {
        for (wipe in listOf(false, true)) {
            val all = together("Ann", "Bob").talked()
            val (hub, a, b) = all
            a.off()
            hub.type("said while they were away")
            // Bob has said so as well.
            until { b.reads().size == 4 && hub.owed() == listOf(2) }
            assertThat(hub.hall.remove(hub.group, 2, wipe)).isTrue()
            assertThat(hub.owed()).isEmpty()
            until { b.names() == listOf("Sam", "Bob") }
            // Neither does the host's phone forget it when it is off meanwhile.
            hub.off()
            for (one in listOf(hub, a, b)) one.phone.clock += 7 * DAY
            val again = hub.again().also { it.phone.clock = hub.phone.clock }.on()
            again.tidied()
            assertThat(again.links().map { it.parting }).containsExactly(if (wipe) Parting.WIPED_OR_LEFT else Parting.REMOVED, Parting.NONE)
            // What is said without knowing goes nowhere.
            val back = a.again().also { it.dial(false) }.on()
            back.type("too late")
            back.dial(true)
            until { back.now.state != GroupRecord.State.IN && back.links().isEmpty() && again.told() }
            assertThat(back.now.state).isEqualTo(if (wipe) GroupRecord.State.WIPED else GroupRecord.State.OUT)
            assertThat(back.texts()).isEqualTo(if (wipe) emptyList<String>() else listOf("by Sam", "by Ann", "by Bob", "too late"))
            assertThat(back.notes.about).hasSize(if (wipe) 0 else 4)
            assertThat(again.reads()).isEqualTo(b.reads())
            assertThat(b.reads()).hasSize(4)
            listOf(again, back, b).forEach { it.off() }
        }
    }

    @Test fun `removed in the middle of something, nothing that was still to go out does`() = test {
        val (hub, a) = together("Ann")
        val peer = caller(hub.way())
        until { a.now.present.size == 3 }
        hub.send(1_000_000)
        val id = bytes(peer.offered().id)
        val link = hub.links().first { it.number == 3 }.id
        // More than the line takes: the rest waits on the host's phone.
        while (hub.engine.onThread { hub.engine.say(link, Frame(FrameType.CAN)) }) repeat(20) { peer.has(id, 0) }
        assertThat(hub.hall.remove(hub.group, 3, wipe = false)).isTrue()
        hub.type("for the others"); until { a.texts().size == 1 }
        var last: Frame? = null
        val came = generateSequence { peer.any() }.takeWhile { last = it; it.type != FrameType.GROUP_OUT }.toList()
        // 500 waited, and only what had left already came.
        assertWithMessage("on its way").that(came.size).isLessThan(450)
        assertThat(GroupFrames.Out.of(last!!.body)!!.why).isEqualTo(GroupFrames.Why.REMOVED)
        // Whatever they say now, there is nothing more, and nothing of theirs is taken.
        peer.has(id, 0); peer.text(id(5)); peer.start(6); peer.say(GroupFrames.Hello("Mal", false).frame()!!)
        assertThat(peer.answers(peer::any)).isEmpty()
        assertThat(hub.engine.notes.unfinished(link)).isEqualTo(0)
        // Until they say that they know. Then the line goes, and with it the only key they have.
        peer.say(FrameType.BURNED)
        until { hub.told() }
        assertThat(runCatching { while (true) peer.any() }.isFailure).isTrue()
        until { a.texts().size == 1 && a.names() == listOf("Sam", "Ann") }
    }

    @Test fun `what somebody had begun, or had waiting for its turn, goes with them, and nobody waits for it`() = test {
        for (wipe in listOf(false, true)) {
            val (hub, a, b) = together("Ann", "Bob")
            val talk = a.begin().apply { say("half") }
            until { hub.talking == listOf(2) && hub.kept().isNotEmpty() }
            b.speak("waits for ann")
            until { b.engine.notes.notes.value.single().delivered }
            assertThat(hub.reads()).isEmpty()
            assertThat(hub.hall.remove(hub.group, 2, wipe)).isTrue()
            until { b.voices() == listOf("waits for ann") && hub.talking.isEmpty() && b.talking.isEmpty() }
            assertThat(hub.kept()).hasSize(1)
            // They go on speaking, not knowing.
            talk.say("more"); talk.end()
            until { hub.told() && a.links().isEmpty() }
            if (wipe) until { a.notes.about.isEmpty() && a.notes.sound.isEmpty() }
            // Whole, and waiting behind the host this time.
            val c = hub.lets(Somebody("Cid"))
            val mine = hub.begin()
            until { c.talking == listOf(1) }
            c.speak("never said")
            until { c.engine.notes.notes.value.last().delivered }
            assertThat(hub.hall.remove(hub.group, c.number, wipe)).isTrue()
            mine.say("host"); mine.end()
            until { b.voices() == listOf("waits for ann", "host") }
            assertThat(hub.voices()).isEqualTo(b.voices())
            assertThat(hub.kept()).hasSize(2)
            listOf(hub, a, b, c).forEach { it.off() }
        }
    }

    @Test fun `let in again while the old wipe still waits, only the old conversation goes`() = test {
        val (hub, a, b) = together("Ann", "Bob").talked()
        a.off()
        assertThat(hub.hall.remove(hub.group, 2, wipe = true)).isTrue()
        // Back on without a network, with another way in: the phone has both, by the same address.
        val back = a.again().also { it.dial(false) }.on()
        val old = back.group
        val way = hub.way()
        back.group = back.hall.joinWith(way, "Ann", false)!!
        back.type("here again")
        assertThat(hub.links()).hasSize(3)
        back.dial(true)
        until { back.there && back.disk.saved.group(old)!!.state == GroupRecord.State.WIPED && back.disk.saved.link(old) == null }
        until { back.texts() == listOf("here again") && back.reads() == listOf("4 Ann TEXT here again") && hub.told() }
        assertThat(back.reads(old)).isEmpty()
        assertThat(back.notes.about).hasSize(1)
        assertThat(back.now.state).isEqualTo(GroupRecord.State.IN)
        until { b.names() == listOf("Sam", "Bob", "Ann") }
        hub.type("welcome")
        until { back.texts() == listOf("here again", "welcome") }
        // And the line of the old one can go without the new one going.
        assertThat(back.hall.forget(old)).isTrue()
        assertThat(back.hall.forget(back.group)).isFalse()
        assertThat(back.texts()).hasSize(2)
        assertThat(back.there).isTrue()
    }

    @Test fun `a way in that nobody has used can be taken away as well`() = test {
        val hub = host()
        val way = hub.way()
        until { directory[way.address] != null }
        assertThat(hub.hall.remove(hub.group, 2, wipe = true)).isTrue()
        assertThat(hub.links()).isEmpty()
        assertThat(hub.now.people).hasSize(1)
        until { directory.isEmpty() }
    }

    // ---- somebody leaves ----

    @Test fun `whoever leaves is out at once, with the messages or without, and what they had said is still said`() = test {
        for (delete in listOf(false, true)) {
            val (hub, a, b) = together("Ann", "Bob").talked()
            val mine = hub.begin()
            until { a.talking == listOf(1) }
            a.speak("goodbye")
            until { a.engine.notes.notes.value.all { !it.mine || it.delivered } }
            val talk = a.begin().apply { say("half") }
            until { hub.kept().any { !it.whole && it.seq == 0L && !it.mine } }
            assertThat(a.hall.leave(a.group, delete)).isTrue()
            assertThat(a.engine.talk(a.group)).isNull()
            if (delete) assertThat(a.written() to a.notes.about.size).isEqualTo(null to 0)
            else assertThat(a.now.state).isEqualTo(GroupRecord.State.OUT)
            // While the host is still speaking, for they are not there any more to wait for their turn.
            until { b.voices() == listOf("goodbye") && b.names() == listOf("Sam", "Bob") }
            talk.say("more"); talk.end()
            until { hub.told() && a.links().isEmpty() && a.engine.contacts.value.isEmpty() }
            mine.say("host"); mine.end()
            until { b.voices() == listOf("goodbye", "host") && b.reads() == hub.reads() }
            assertThat(hub.names()).containsExactly("Sam", "Bob").inOrder()
            assertThat(hub.kept()).hasSize(5)
            assertThat(hub.owed()).isEmpty()
            if (delete) assertThat(a.notes.about.size + a.notes.sound.size).isEqualTo(0)
            else assertThat(a.texts()).containsExactly("by Sam", "by Ann", "by Bob").inOrder()
            assertThat(a.hall.leave(a.group, delete)).isFalse()
            assertThat(hub.hall.leave(hub.group, delete)).isFalse()
            // Nobody was cut off for it, nor called twice.
            assertThat(a.phone.net.dials).isEqualTo(1)
            listOf(hub, a, b).forEach { it.off() }
        }
    }

    @Test fun `left with the host's phone off, the host hears of it a week later`() = test {
        for (delete in listOf(false, true)) {
            val (hub, a, b) = together("Ann", "Bob").talked()
            hub.off()
            until { !a.there }
            a.type("not there yet")
            assertThat(a.hall.leave(a.group, delete)).isTrue()
            assertThat(a.texts()).hasSize(if (delete) 0 else 4)
            a.off()
            for (one in listOf(hub, a, b)) one.phone.clock += 7 * DAY
            val back = a.again().also { it.phone.clock = a.phone.clock }.on()
            back.tidied()
            assertThat(back.disk.saved.links).hasSize(1)
            val again = hub.again().also { it.phone.clock = hub.phone.clock }.on()
            until { back.disk.saved.links.isEmpty() && again.names() == listOf("Sam", "Bob") && b.names() == listOf("Sam", "Bob") }
            assertThat(again.links()).hasSize(1)
            // It was not said before they left, so it is not now.
            assertThat(again.texts()).containsExactly("by Sam", "by Ann", "by Bob").inOrder()
            assertThat(back.disk.saved.groups.map { it.state }).isEqualTo(if (delete) emptyList<Any>() else listOf(GroupRecord.State.OUT))
            listOf(again, back, b).forEach { it.off() }
        }
    }

    @Test fun `what they had said is kept for them until it can be written down, and only then do they hear that they are out`() = test {
        val (hub, a, b) = together("Ann", "Bob")
        hub.notes.refuses = { it.seq != 0L }
        a.type("last words")
        until { a.engine.notes.notes.value.single().delivered }
        assertThat(a.hall.leave(a.group, delete = false)).isTrue()
        until { a.phone.net.dials > 2 }
        assertThat(a.links()).hasSize(1)
        assertThat(hub.names()).hasSize(3)
        hub.notes.refuses = { false }
        until { b.texts() == listOf("last words") && a.links().isEmpty() && b.names() == listOf("Sam", "Bob") }
        assertThat(hub.phone.logged.filter { it.startsWith("Group") }.toSet()).containsExactly("Group: NotSavedException")
    }

    @Test fun `what is being said as one leaves does not stay behind`() = test {
        val (hub, a) = together("Ann")
        val talk = a.begin().apply { say("on") }
        val film = a.engine.film(a.group, a.phone.clock)!!.apply { add(ByteArray(1_000)) }
        assertThat(a.hall.leave(a.group, delete = true)).isTrue()
        talk.say("and on"); talk.end()
        repeat(60) { film.add(ByteArray(1_000)) }
        film.end(1_000)
        until { hub.links().isEmpty() }
        delay(50)
        assertThat(a.notes.about).isEmpty()
        assertThat(a.notes.sound).isEmpty()
        assertThat(hub.kept()).isEmpty()
        assertThat(hub.reads()).isEmpty()
    }

    // ---- over for all ----

    @Test fun `ended, everybody keeps what was said, and the address goes when the last of them knows`() = test {
        val all = together("Ann", "Bob", "Cid").talked()
        val (hub, a, b, c) = all
        c.off()
        val unused = hub.way()
        // Two things that are here, and have yet to have their turn.
        val mine = b.begin()
        until { hub.talking == listOf(3) }
        a.speak("waits")
        until { a.engine.notes.notes.value.last().delivered }
        assertThat(hub.hall.end(hub.group)).isTrue()
        assertThat(hub.engine.talk(hub.group)).isNull()
        until { listOf(a, b).all { it.now.state == GroupRecord.State.ENDED && it.links().isEmpty() } }
        mine.say("nobody hears"); mine.end()
        for (one in listOf(hub, a, b)) assertThat(one.texts()).isEqualTo(all.map { "by ${it.name}" })
        // Whoever said it was told that the host has it.
        assertThat(hub.voices()).containsExactly("waits")
        until { hub.links().map { it.parting } == listOf(Parting.ENDED) }
        assertThat(directory.keys).containsExactly(unused.address)
        assertThat(hub.hall.oneTime(hub.group)).isEqualTo(GroupBook.Door.Closed)
        assertThat(hub.hall.end(hub.group)).isFalse()
        assertThat(a.hall.end(a.group)).isFalse()
        // The host may take it away, and the last one is told all the same, also after a restart.
        assertThat(hub.hall.forget(hub.group)).isTrue()
        assertThat(hub.kept()).isEmpty()
        assertThat(hub.written()).isNull()
        hub.off()
        val again = hub.again().on()
        val back = c.again().on()
        until { back.now.state == GroupRecord.State.ENDED && again.disk.saved.links.isEmpty() && directory.isEmpty() }
        assertThat(back.texts()).hasSize(4)
        assertThat(again.disk.saved).isEqualTo(GroupRecords(me = "Sam"))
        assertThat(again.notes.about).isEmpty()
    }

    @Test fun `one that is over is forgotten when that is wanted, and not before it is over`() = test {
        val all = together("Ann").talked()
        val (hub, a) = all
        for (one in all) { assertThat(one.hall.forget(one.group)).isFalse(); assertThat(one.reads()).hasSize(2) }
        hub.hall.remove(hub.group, 2, wipe = false)
        until { a.now.state == GroupRecord.State.OUT }
        assertThat(a.hall.forget(a.group)).isTrue()
        assertThat(a.notes.about.size + a.notes.sound.size + a.disk.saved.groups.size).isEqualTo(0)
        assertThat(a.hall.forget(a.group)).isTrue()
        until { hub.told() }
    }

    // ---- burned before it ended ----

    private fun Somebody.idOf(text: String) = engine.notes.notes.value.first { it.contactId == group && it.kind == Kind.TEXT && String(engine.notes.audio(it.id)[0]) == text }.id
    private fun Somebody.burned() = notes.about.values.filter { it.burned }

    @Test fun `what one has burned for everybody goes from every phone, also if one leaves before the host has heard so`() = test {
        for (delete in listOf(false, true)) {
            val all = together("Ann", "Bob").talked()
            val (hub, a, b) = all
            a.send(3_000, Kind.FILE); all.alike(4)
            hub.off()
            until { !a.there }
            a.engine.burnNote(a.idOf("by Ann"))
            a.engine.burnNote(a.engine.notes.notes.value.single { it.kind == Kind.FILE }.id)
            assertThat(a.hall.leave(a.group, delete)).isTrue()
            assertThat(a.reads()).hasSize(if (delete) 0 else 2)
            a.off()
            // With the messages goes all that says anything about them.
            if (delete) {
                assertThat(a.notes.about.values.map { it.burned }).containsExactly(true, true)
                for (note in a.notes.about.values) for (word in listOf("Ann", "pdf")) assertThat(note.toJson().toString()).doesNotContain(word)
                assertThat(a.notes.sound).isEmpty()
            }
            val back = a.again().on()
            back.tidied()
            assertThat(back.burned()).hasSize(2)
            val again = hub.again().on()
            until { back.disk.saved.links.isEmpty() && b.reads().size == 2 && again.reads() == b.reads() && again.names() == listOf("Sam", "Bob") }
            assertThat(b.texts()).containsExactly("by Sam", "by Bob").inOrder()
            until { back.notes.about.size == (if (delete) 0 else 2) && back.disk.saved.leftOver.isEmpty() && again.burned().isEmpty() }
            listOf(again, back, b).forEach { it.off() }
        }
    }

    @Test fun `with a line that is far behind what is burned is still said, and then that one leaves`() = test {
        val a = Somebody("Ann").on()
        val (mal, id) = a.hostedByHand()
        a.group = id
        mal.say(trap()); until { a.there }
        a.type("regretted")
        val note = mal.first(FrameType.TEXT_OFFER).body.copyOf(8)
        mal.has(note, 1)
        a.send(1_900_000)
        val photo = mal.first(FrameType.PHOTO_OFFER).body.copyOf(8)
        repeat(30) { mal.has(photo, 0) }
        delay(100)
        a.engine.burnNote(a.idOf("regretted"))
        assertThat(a.hall.leave(id, delete = false)).isTrue()
        val came = generateSequence { mal.any() }.takeWhile { it.type != FrameType.BURN }.toList()
        assertThat(came.last().type).isEqualTo(FrameType.NOTE_BURN)
        assertThat(came.last().body.toList()).isEqualTo(note.toList())
        assertThat(came.count { it.type == FrameType.NOTE_PART }).isLessThan(300)
        // Only until the host has answered.
        assertThat(a.burned()).hasSize(1)
        mal.say(FrameType.BURNED)
        until { a.burned().isEmpty() && a.links().isEmpty() }
        assertThat(a.reads()).hasSize(1)
    }

    @Test fun `whoever burns something and leaves hears that they are out only when that is written down as well`() = test {
        val (hub, a, b) = together("Ann", "Bob").talked()
        hub.off(); until { !a.there }
        a.engine.burnNote(a.idOf("by Ann"))
        assertThat(a.hall.leave(a.group, delete = false)).isTrue()
        // Or he hears it at once, and then there is nothing to write down.
        b.off()
        val again = hub.again()
        again.notes.refuses = { it.burned }
        again.on()
        val dials = a.phone.net.dials
        until { a.phone.net.dials > dials + 20 }
        assertThat(a.links()).hasSize(1)
        again.notes.refuses = { false }
        until { a.links().isEmpty() }
        again.off()
        val last = hub.again().on(); val back = b.again().on()
        until { back.texts() == listOf("by Sam", "by Bob") && last.texts() == back.texts() && last.burned().isEmpty() }
    }

    /** By Sam, by Bob for whom it is over, or by Ann without knowing what was burned. */
    @Test fun `what was burned while somebody was away they still hear of, however it ends for them`() = test {
        for (how in listOf("remove", "end", "end and forget", "leave", "wipe")) {
            val (hub, a, b) = together("Ann", "Bob").talked()
            a.off()
            b.engine.burnNote(b.idOf("by Bob"))
            until { hub.burned().singleOrNull()?.owed == setOf(2) }
            when (how) { "remove", "wipe" -> hub.hall.remove(hub.group, 2, how == "wipe"); "leave" -> Unit; else -> hub.hall.end(hub.group) }
            if (how == "end and forget") assertThat(hub.hall.forget(hub.group)).isTrue()
            hub.off()
            val again = hub.again().on()
            again.tidied()
            // Where all of it goes there is no need.
            assertWithMessage(how).that(again.notes.about.values.count { it.burned }).isEqualTo(if (how == "wipe") 0 else 1)
            val back = a.again().also { it.dial(false) }.on()
            if (how == "leave") assertThat(back.hall.leave(back.group, delete = false)).isTrue()
            assertThat(back.texts()).hasSize(3)
            back.dial(true)
            until { back.links().isEmpty() && again.links().none { it.number == 2 } }
            assertWithMessage(how).that(back.texts()).isEqualTo(if (how == "wipe") emptyList<String>() else listOf("by Sam", "by Ann"))
            assertWithMessage(how).that(back.now.state).isEqualTo(when (how) { "wipe" -> GroupRecord.State.WIPED; "remove", "leave" -> GroupRecord.State.OUT; else -> GroupRecord.State.ENDED })
            until { again.burned().isEmpty() && again.disk.saved.leftOver.isEmpty() }
            assertWithMessage(how).that(again.notes.about).hasSize(if (how == "end and forget") 0 else 2)
            assertThat(back.burned()).isEmpty()
            listOf(again, back, b).forEach { it.off() }
        }
    }

    @Test fun `that something is burned waits no longer than thirty days for somebody who is out either`() = test {
        for (forget in listOf(false, true)) {
            val (hub, a) = together("Ann").talked()
            a.off()
            hub.engine.burnNote(hub.idOf("by Sam"))
            assertThat(hub.hall.end(hub.group)).isTrue()
            if (forget) hub.hall.forget(hub.group)
            hub.phone.clock += 30 * DAY; hub.tidied()
            assertThat(hub.burned()).hasSize(1)
            hub.phone.clock += 1; hub.tidied()
            assertThat(hub.burned()).isEmpty()
            assertThat(hub.disk.saved.links.size + hub.disk.saved.leftOver.size).isEqualTo(0)
            hub.off()
        }
        // The other way round, with the host gone for good.
        val (hub, a) = together("Ann").talked()
        hub.off()
        a.engine.burnNote(a.idOf("by Ann"))
        assertThat(a.hall.leave(a.group, delete = true)).isTrue()
        a.phone.clock += 30 * DAY; a.tidied()
        assertThat(a.burned()).hasSize(1)
        a.phone.clock += 1; a.tidied()
        assertThat(a.notes.about).isEmpty()
        assertThat(a.disk.saved).isEqualTo(GroupRecords(me = "Ann"))
    }

    /** What is on the disk after each write there, while [block] goes on. */
    private suspend fun Somebody.states(block: suspend () -> Unit): List<Pair<GroupRecords, MemoryNotes>> {
        val states = java.util.Collections.synchronizedList(ArrayList<Pair<GroupRecords, MemoryNotes>>())
        disk.wrote = { states += it to notes.copy() }; notes.wrote = { states += disk.saved to notes.copy() }
        block()
        disk.wrote = {}; notes.wrote = {}
        return states.toList()
    }

    @Test fun `what is burned is still told if the phone dies at any point of the ending`() = test {
        for (host in listOf(true, false)) {
            val (hub, a) = together("Ann").talked()
            (if (host) a else hub).off()
            until { !hub.there && !a.there }
            val one = if (host) hub else a
            val text = "by ${one.name}"
            one.engine.burnNote(one.idOf(text))
            val states = one.states {
                if (host) { hub.hall.end(hub.group); hub.hall.forget(hub.group) } else a.hall.leave(a.group, delete = true)
            }
            assertThat(states.size).isAtLeast(3)
            one.off()
            for ((n, state) in states.withIndex()) {
                val at = "${one.name}, write ${n + 1}"
                val again = one.again(Disk(state.first), state.second).on()
                val other = if (host) a else hub
                val theirs = other.again(Disk(other.disk.saved), other.notes.copy()).on()
                until { again.disk.saved.links.isEmpty() && theirs.disk.saved.links.isEmpty() }
                assertWithMessage(at).that(theirs.texts()).containsExactly("by ${other.name}")
                until { again.burned().isEmpty() && again.disk.saved.leftOver.isEmpty() }
                assertWithMessage(at).that(again.notes.about.values.filter { again.disk.saved.group(it.contactId) == null }).isEmpty()
                listOf(again, theirs).forEach { it.off() }
                directory.clear()
            }
        }
    }

    // ---- the last word ----

    @Test fun `nothing one goes on saying goes out behind the last word`() = test {
        for (leaves in listOf(true, false)) {
            val a = Somebody("Ann").on()
            val (mal, id) = a.hostedByHand()
            a.group = id
            mal.say(trap()); until { a.there }
            val talk = a.begin().apply { say("on") }
            mal.first(FrameType.VOICE_START)
            if (leaves) assertThat(a.hall.leave(id, delete = false)).isTrue() else mal.say(GroupFrames.Out(GroupFrames.Why.REMOVED).frame()!!)
            mal.first(if (leaves) FrameType.BURN else FrameType.BURNED)
            talk.say("and on"); talk.end()
            assertThat(mal.answers(mal::any)).isEmpty()
            a.off()
        }
    }

    @Test fun `that one knows it is over goes out before all that still waits, for it can be said only once`() = test {
        for (wipe in listOf(false, true)) {
            val a = Somebody("Ann").on()
            val (mal, id) = a.hostedByHand()
            a.group = id
            mal.say(trap()); until { a.there }
            a.send(1_900_000)
            val photo = mal.first(FrameType.PHOTO_OFFER).body.copyOf(8)
            repeat(30) { mal.has(photo, 0) }
            mal.say(if (wipe) Frame(FrameType.BURN) else GroupFrames.Out(GroupFrames.Why.REMOVED).frame()!!)
            until { a.links().isEmpty() }
            // It would be all of the 480 that were asked for.
            assertThat(generateSequence { mal.any() }.takeWhile { it.type != FrameType.BURNED }.count()).isLessThan(300)
            a.off()
        }
    }

    // ---- both at the same moment ----

    @Test fun `two who end it at the same moment do not wait for each other`() = test {
        for (host in listOf("remove", "wipe", "end")) for (delete in listOf(false, true)) {
            val (hub, a) = together("Ann").talked()
            a.dial(false)
            until { hub.engine.contacts.value.single().status != LinkStatus.CONNECTED }
            assertThat(if (host == "end") hub.hall.end(hub.group) else hub.hall.remove(hub.group, 2, host == "wipe")).isTrue()
            assertThat(a.hall.leave(a.group, delete)).isTrue()
            a.dial(true)
            until { hub.links().isEmpty() && a.links().isEmpty() }
            delay(20)
            // The host wanted it gone from there, and so it is, although they had meant to keep it.
            val left = if (delete) null else if (host == "wipe") GroupRecord.State.WIPED else GroupRecord.State.OUT
            assertWithMessage("$host $delete").that(a.written()?.state).isEqualTo(left)
            assertThat(a.notes.about).hasSize(if (left == GroupRecord.State.OUT) 2 else 0)
            assertThat(hub.reads()).hasSize(2)
            listOf(hub, a).forEach { it.off() }
        }
    }

    // ---- not written down ----

    @Test fun `what cannot be written down has not happened, and can be tried again`() = test {
        val all = together("Ann", "Bob").talked()
        val (hub, a, b) = all
        all.forEach { it.disk.full = true }
        val before = all.map { it.disk.saved }
        suspend fun fails(what: suspend () -> Boolean) = assertThat(runCatching { what() }.exceptionOrNull()).isInstanceOf(NotSavedException::class.java)
        fails { hub.hall.remove(hub.group, 2, wipe = true) }
        fails { hub.hall.end(hub.group) }
        for (delete in listOf(false, true)) fails { a.hall.leave(a.group, delete) }
        delay(50)
        assertThat(all.map { it.disk.saved }).isEqualTo(before)
        // Speech still goes in the order in which it began.
        a.begin().let { first -> until { b.talking == listOf(2) }; b.speak("second"); until { b.engine.notes.notes.value.last().delivered }; first.say("first"); first.end() }
        all.alike(5)
        assertThat(hub.voices()).containsExactly("first", "second").inOrder()
        // One who cannot write down that they are to wipe says nothing of having done it, and is asked again.
        hub.disk.full = false
        assertThat(hub.hall.remove(hub.group, 2, wipe = true)).isTrue()
        until { a.phone.net.dials > 2 }
        assertThat(hub.links()).hasSize(2)
        assertThat(a.reads()).hasSize(5)
        a.disk.full = false
        until { a.now.state == GroupRecord.State.WIPED && hub.told() }
        assertThat(a.notes.about).isEmpty()
    }

    // ---- dying in between ----

    /** What happens around it on both phones, while it dies: something waits for its turn, and something is half here. */
    private inner class Scene(val hub: Somebody, val a: Somebody, val b: Somebody) {
        val others = HashMap<Somebody, String>()
    }
    private suspend fun scene(): Scene {
        val all = together("Ann", "Bob").talked()
        val (hub, a, b) = all
        return Scene(hub, a, b).also { scene ->
            // One that Ann alone has taken away, so that something is left to be tidied there.
            hub.type("extra"); all.alike(4)
            a.engine.burnNote(a.engine.notes.notes.value.last().id)
            // One of each one's own, that all this is nothing to.
            for (one in listOf(hub, a)) {
                val group = one.group
                one.group = one.hall.start("Own", one.name)!!.id
                one.type("own"); until { one.reads().size == 1 }
                scene.others[one] = one.group
                one.group = group
            }
            hub.begin().say("host")
            until { a.talking == listOf(1) }
            a.speak("waits")
            until { a.engine.notes.notes.value.last { it.contactId == a.group }.delivered }
            a.begin().say("half")
            until { hub.notes.about.values.count { it.contactId == hub.links().first { l -> l.number == 2 }.id } == 2 }
            delay(20)
        }
    }

    /**
     * Has [who] die right after each write, one after the other, that [ending] makes there, and start again from what was written by then. What
     * it did after that nobody has seen. In the end [check] is told the two again. [host]: it is the host's phone that dies.
     */
    private suspend fun dying(host: Boolean, ending: suspend (Scene) -> Unit, over: (Scene) -> Boolean, check: suspend (Scene, String) -> Unit) {
        var n = 1
        while (true) {
            val scene = scene()
            val who = if (host) scene.hub else scene.a
            var left: Pair<GroupRecords, MemoryNotes>? = null
            var writes = 0
            val wrote = {
                if (++writes == n) {
                    left = who.disk.saved to who.notes.copy()
                    who.phone.net.online.value = null
                    if (host) directory.clear()
                    (if (host) listOf(scene.a, scene.b) else listOf(who)).forEach { it.phone.net.cutEverything() }
                }
            }
            who.disk.wrote = { wrote() }; who.notes.saved = { wrote() }; who.notes.deleted = { wrote() }
            ending(scene)
            until { left != null || over(scene) }
            delay(5)
            val died = left
            val after = if (died == null) scene else {
                who.off()
                val again = who.again(Disk(died.first), died.second).on()
                (if (host) Scene(again, scene.a, scene.b) else Scene(scene.hub, again, scene.b)).also { it.others += scene.others.mapKeys { (one, _) -> if (one === who) again else one } }
            }
            val at = "died after write $n"
            check(after, at)
            for ((one, group) in after.others) assertWithMessage(at).that(one.reads(group).map { it.substringAfter("TEXT ") }).containsExactly("own")
            listOf(after.hub, after.a, after.b).forEach { it.off() }
            if (died == null) break
            n++
        }
        // It went through several.
        assertThat(n).isAtLeast(3)
    }

    /**
     * The two know of each other that it is over. If one of them died just as it had written so down, and before it could be
     * said, the other goes on trying: the host for thirty days, and anybody else until they have been turned down for a day.
     */
    private suspend fun agreed(hub: Somebody, one: Somebody) {
        suspend fun calls() = until { one.links().isEmpty() || hub.links().none { it.number == 2 } }
        calls()
        if (one.links().isEmpty()) return
        until { one.links().isEmpty() || one.engine.contacts.value.any { it.contact.id == one.group && it.status == LinkStatus.REFUSED } }
        one.tidied()
        one.phone.clock += DAY + 1
        until { one.links().isEmpty() || one.engine.contacts.value.any { it.contact.id == one.group && it.status == LinkStatus.REFUSED } }
        one.tidied()
        assertThat(one.links()).isEmpty()
    }

    /** The host's phone and Bob's are as if Ann had never been about to say more. */
    private suspend fun settled(scene: Scene, at: String, said: Boolean) {
        val (hub, a, b) = listOf(scene.hub, scene.a, scene.b)
        try {
            until { hub.links().none { it.number == 2 && it.parting == Parting.NONE } }
            agreed(hub, a)
            until { a.disk.saved.leftOver.isEmpty() && hub.links().count { it.parting == Parting.NONE } == 1 }
            until { b.names() == listOf("Sam", "Bob") && hub.owed().isEmpty() && b.reads() == hub.reads() }
        } catch (e: Exception) { throw AssertionError("$at: ${hub.links().size} ${hub.told()} ${a.disk.saved.links.size} ${b.reads()} ${hub.reads()} ${hub.owed()}", e) }
        assertWithMessage(at).that(hub.names()).containsExactly("Sam", "Bob").inOrder()
        assertWithMessage(at).that(b.texts()).containsExactly("by Sam", "by Ann", "by Bob", "extra").inOrder()
        assertWithMessage(at).that(b.voices().count { it == "waits" }).isEqualTo(if (said) 1 else 0)
        assertWithMessage(at).that(b.voices()).doesNotContain("half")
        // The host is still speaking, or was cut off by it.
        assertWithMessage(at).that(hub.kept().filter { !it.mine && it.seq == 0L }).isEmpty()
        assertWithMessage(at).that(hub.notes.sound.keys - hub.notes.about.keys).isEmpty()
    }
    private fun kept(scene: Scene, at: String, state: GroupRecord.State = GroupRecord.State.OUT) {
        assertWithMessage(at).that(scene.a.now.state).isEqualTo(state)
        assertWithMessage(at).that(scene.a.texts()).containsExactly("by Sam", "by Ann", "by Bob").inOrder()
        assertWithMessage(at).that(scene.a.kept().filter { it.burned || !it.mine && !it.whole }).isEmpty()
    }
    private suspend fun gone(scene: Scene, at: String, state: GroupRecord.State?) {
        until { scene.a.kept().isEmpty() }
        assertWithMessage(at).that(scene.a.written()?.state).isEqualTo(state)
        assertWithMessage(at).that(scene.a.notes.sound.keys).isEqualTo(scene.a.notes.about.keys)
        assertWithMessage(at).that(scene.a.notes.about).hasSize(1)
    }

    @Test fun `the host's phone dies at any point of removing somebody`() = test {
        dying(host = true, { it.hub.hall.remove(it.hub.group, 2, wipe = false) }, { it.hub.told() }) { scene, at -> settled(scene, at, said = false); kept(scene, at) }
    }
    @Test fun `the host's phone dies at any point of removing and wiping somebody`() = test {
        dying(host = true, { it.hub.hall.remove(it.hub.group, 2, wipe = true) }, { it.hub.told() }) { scene, at -> settled(scene, at, said = false); gone(scene, at, GroupRecord.State.WIPED) }
    }
    @Test fun `the phone of somebody removed dies at any point of hearing it`() = test {
        dying(host = false, { it.hub.hall.remove(it.hub.group, 2, wipe = false) }, { it.hub.told() }) { scene, at -> settled(scene, at, said = false); kept(scene, at) }
    }
    @Test fun `the phone of somebody wiped dies at any point of it, and goes on when it starts`() = test {
        dying(host = false, { it.hub.hall.remove(it.hub.group, 2, wipe = true) }, { it.hub.told() }) { scene, at -> settled(scene, at, said = false); gone(scene, at, GroupRecord.State.WIPED) }
    }
    @Test fun `the host's phone dies at any point of hearing that somebody leaves`() = test {
        dying(host = true, { it.a.hall.leave(it.a.group, delete = false) }, { it.a.links().isEmpty() }) { scene, at -> settled(scene, at, said = true); kept(scene, at) }
    }
    @Test fun `the phone of somebody who leaves dies at any point of it`() = test {
        dying(host = false, { it.a.hall.leave(it.a.group, delete = false) }, { it.a.links().isEmpty() }) { scene, at -> settled(scene, at, said = true); kept(scene, at) }
    }
    @Test fun `the phone of somebody who leaves and deletes dies at any point of it`() = test {
        dying(host = false, { it.a.hall.leave(it.a.group, delete = true) }, { it.a.disk.saved.links.isEmpty() }) { scene, at -> settled(scene, at, said = true); gone(scene, at, null) }
    }

    private suspend fun allOver(scene: Scene, at: String) {
        val (hub, a, b) = listOf(scene.hub, scene.a, scene.b)
        // It died before it was written down that it is over, so it is not.
        if (hub.now.state == GroupRecord.State.IN) { assertThat(hub.links().none { it.parting != Parting.NONE }).isTrue(); assertThat(hub.hall.end(hub.group)).isTrue() }
        until { a.links().isEmpty() && b.links().isEmpty() }
        // Whoever knew it before the host's phone had written that down is not there any more to say so.
        delay(20)
        hub.phone.clock += 30 * DAY + 1
        hub.tidied()
        assertWithMessage(at).that(hub.links()).isEmpty()
        until { directory.isEmpty() }
        for (one in listOf(a, b)) assertWithMessage(at).that(one.now.state).isEqualTo(GroupRecord.State.ENDED)
        kept(scene, at, GroupRecord.State.ENDED)
        assertWithMessage(at).that(hub.now.state).isEqualTo(GroupRecord.State.ENDED)
        assertWithMessage(at).that(hub.texts()).containsExactly("by Sam", "by Ann", "by Bob", "extra").inOrder()
        assertWithMessage(at).that(hub.voices().count { it == "waits" }).isEqualTo(1)
        assertWithMessage(at).that(hub.owed()).isEmpty()
        assertWithMessage(at).that(hub.kept().filter { !it.mine && it.seq == 0L }).isEmpty()
        assertWithMessage(at).that(hub.now.onionKey).isEmpty()
    }
    @Test fun `the host's phone dies at any point of ending the group`() = test {
        dying(host = true, { it.hub.hall.end(it.hub.group) }, { it.hub.links().isEmpty() }, ::allOver)
    }
    @Test fun `somebody's phone dies at any point of hearing that the group has ended`() = test {
        dying(host = false, { it.hub.hall.end(it.hub.group) }, { it.hub.links().isEmpty() }, ::allOver)
    }

    @Test fun `forgetting one that is over goes on when the phone starts again`() = test {
        val (hub, a) = together("Ann").talked()
        a.hall.leave(a.group, delete = false)
        until { a.links().isEmpty() }
        var left: Pair<GroupRecords, MemoryNotes>? = null
        a.notes.deleted = { if (left == null) left = a.disk.saved to a.notes.copy() }
        a.hall.forget(a.group)
        assertThat(left!!.second.about).hasSize(1)
        assertThat(left!!.first.let { it.groups.size to it.toWipe }).isEqualTo(0 to listOf(a.group))
        val again = a.again(Disk(left!!.first), left!!.second).on()
        until { again.notes.about.isEmpty() && again.disk.saved.toWipe.isEmpty() }
        assertThat(hub.reads()).hasSize(2)
    }

    @Test fun `nothing is given up as wiped before the notes could be opened`() = test {
        val (_, a) = together("Ann").talked()
        a.off()
        a.notes.closed.set(1_000)
        val again = a.again()
        assertThat(again.hall.leave(a.group, delete = true)).isTrue()
        assertThat(again.disk.saved.leftOver).containsExactly(a.group)
        assertThat(again.notes.about).hasSize(2)
        val last = Somebody("Ann", again.disk, again.notes)
        last.notes.closed.set(0)
        last.on()
        until { last.notes.about.isEmpty() && last.disk.saved.leftOver.isEmpty() }
    }

    // ---- what has waited too long ----

    @Test fun `messages wait fourteen days for somebody, who then hears that some did not`() = test {
        val all = together("Ann", "Bob").talked()
        val (hub, a, b) = all
        b.off()
        repeat(3) { hub.type("old $it") }
        listOf(hub, a).let { two -> until { two.all { it.reads().size == 6 } } }
        for (one in all) one.phone.clock += 5 * DAY
        a.type("new")
        until { hub.reads().size == 7 && hub.owed().size == 4 }
        for (one in all) one.phone.clock += 9 * DAY
        hub.tidied()
        assertThat(hub.owed()).hasSize(4)
        for (one in all) one.phone.clock += 1
        hub.tidied()
        assertThat(hub.owed()).containsExactly(3)
        val last = hub.engine.notes.notes.value.first { it.contactId == hub.group && hub.engine.notes.audio(it.id).let { s -> String(s[0]) } == "old 2" }.seq
        // The host's phone may go off before they are back.
        hub.off()
        val again = hub.again().also { it.phone.clock = hub.phone.clock }.on()
        assertThat(again.now.person(3)!!.missed).isEqualTo(last)
        val back = b.again().also { it.phone.clock = b.phone.clock }.on()
        until { back.texts() == listOf("by Sam", "by Ann", "by Bob", "new") }
        assertThat(back.now.missed).isEqualTo(last)
        // That is its place between the others, so the screen can say so there.
        assertThat(back.engine.notes.notes.value.filter { it.seq > last }.map { String(back.engine.notes.audio(it.id)[0]) }).containsExactly("new")
        until { a.there }
        assertThat(a.now.missed).isEqualTo(0)
        assertThat(again.texts()).hasSize(7)
        // It is said on every line, and stays the same.
        val dials = back.phone.net.dials
        back.phone.net.cutEverything()
        until { back.phone.net.dials > dials && back.there }
        assertThat(back.now.missed).isEqualTo(last)
    }

    @Test fun `who has missed something is written down before it waits no more`() = test {
        val (hub, a) = together("Ann")
        a.off()
        hub.type("old")
        until { hub.owed().size == 1 }
        hub.phone.clock += 14 * DAY + 1
        hub.disk.full = true
        hub.tidied()
        assertThat(hub.owed()).hasSize(1)
        assertThat(hub.phone.logged).contains("Group: nothing cleared")
        hub.disk.full = false
        hub.tidied()
        assertThat(hub.owed()).isEmpty()
        assertThat(hub.disk.saved.group(hub.group)!!.person(2)!!.missed).isGreaterThan(0)
    }

    @Test fun `whoever only waited to hear the place of their own has missed nothing, and it gets one`() = test {
        val (hub, a) = together("Ann")
        // The line goes as soon as the host has said that it is here.
        hub.notes.refuses = { it.seq != 0L }
        a.type("mine")
        until { a.engine.notes.notes.value.single().delivered }
        a.off()
        hub.notes.refuses = { false }
        hub.tidied()
        assertThat(hub.owed()).containsExactly(2)
        for (one in listOf(hub, a)) one.phone.clock += 14 * DAY + 1
        hub.tidied()
        assertThat(hub.owed()).isEmpty()
        val back = a.again().also { it.phone.clock = a.phone.clock }.on()
        until { back.there }
        assertThat(back.now.missed).isEqualTo(0)
        back.tidied()
        hub.type("next")
        until { back.texts().size == 2 }
        assertThat(back.texts()).containsExactly("mine", "next").inOrder()
        assertThat(back.engine.notes.notes.value.none { it.seq == 0L }).isTrue()
    }

    @Test fun `what is only half on somebody's phone goes from there when the host has given it up`() = test {
        val ann = Somebody("Ann").on()
        val (mal, id) = ann.hostedByHand()
        ann.group = id
        mal.say(trap()); until { ann.there }
        fun offer(n: Int, packets: Int) = mal.say(GroupFrames.Offer("0$n".repeat(8), Kind.TEXT, packets, 0, 0, n.toLong(), 1, "Mal").frame()!!)
        offer(1, 2); assertThat(mal.first(FrameType.NOTE_HAVE).count()).isEqualTo(0)
        mal.content(bytes("01".repeat(8)), "half"); assertThat(mal.first(FrameType.NOTE_HAVE).count()).isEqualTo(1)
        offer(2, 1); mal.first(FrameType.NOTE_HAVE)
        mal.content(bytes("02".repeat(8)), "whole"); assertThat(mal.first(FrameType.NOTE_HAVE).count()).isEqualTo(1)
        // One taken away here, whose bare id is only there to be known again.
        offer(3, 1); mal.first(FrameType.NOTE_HAVE)
        mal.content(bytes("03".repeat(8)), "removed"); mal.first(FrameType.NOTE_HAVE)
        ann.engine.burnNote(hereId(id, "03".repeat(8)))
        ann.phone.clock += 14 * DAY
        ann.tidied()
        assertThat(ann.notes.about).hasSize(3)
        ann.phone.clock += 1
        ann.tidied()
        assertThat(ann.notes.about.keys).containsExactly(hereId(id, "02".repeat(8)))
        // Put out in the middle of one, that goes at once.
        offer(4, 2); mal.first(FrameType.NOTE_HAVE)
        mal.content(bytes("04".repeat(8)), "half"); mal.first(FrameType.NOTE_HAVE)
        mal.say(GroupFrames.Out(GroupFrames.Why.REMOVED).frame()!!)
        mal.first(FrameType.BURNED)
        assertThat(ann.now.state).isEqualTo(GroupRecord.State.OUT)
        assertThat(ann.notes.about.keys).containsExactly(hereId(id, "02".repeat(8)))
    }

    @Test fun `whoever stays away for more than thirty days is not told any more, and what nobody waits for goes`() = test {
        for (wipe in listOf(true, false)) {
            val all = together("Ann", "Bob").talked()
            val (hub, a, b) = all
            a.off(); b.off()
            // One is out, and the other has yet to hear that something was burned.
            assertThat(hub.hall.remove(hub.group, 2, wipe)).isTrue()
            hub.engine.burnNote(hub.engine.notes.notes.value.first { it.contactId == hub.group }.id)
            assertThat(hub.notes.about.values.single { it.burned }.owed).containsExactly(3)
            hub.phone.clock += 30 * DAY
            hub.tidied()
            assertThat(hub.links()).hasSize(2)
            assertThat(hub.notes.about).hasSize(3)
            hub.phone.clock += 1
            hub.tidied()
            assertThat(hub.links().map { it.number }).containsExactly(3)
            assertThat(hub.engine.contacts.value).hasSize(1)
            assertThat(hub.notes.about).hasSize(2)
            // Nobody answers them, and they keep what they have.
            val back = a.again().on(); val bob = b.again().on()
            until { back.engine.contacts.value.single().status == LinkStatus.REFUSED && bob.there }
            assertThat(back.reads()).hasSize(3)
            // Then they can only leave by themselves, and that is over in time as well: at once when nobody knows them, or else after as long.
            if (wipe) back.dial(false)
            assertThat(back.hall.leave(back.group, delete = true)).isTrue()
            if (!wipe) until { back.engine.contacts.value.single().status == LinkStatus.REFUSED }
            back.tidied()
            back.phone.clock += if (wipe) 30 * DAY else DAY
            back.tidied()
            assertThat(back.links()).hasSize(1)
            back.phone.clock += 1
            until { wipe || back.engine.contacts.value.single().status == LinkStatus.REFUSED }
            back.tidied()
            assertThat(back.disk.saved).isEqualTo(GroupRecords(me = "Ann"))
            assertThat(back.engine.contacts.value).isEmpty()
            listOf(hub, back, bob).forEach { it.off() }
        }
    }

    @Test fun `whoever left while the host was away for a week goes on telling them, though they are turned down at first`() = test {
        val (hub, a) = together("Ann").talked()
        hub.off()
        assertThat(a.hall.leave(a.group, delete = false)).isTrue()
        a.phone.clock += 7 * DAY; hub.phone.clock += 7 * DAY
        a.tidied()
        val address = a.links().single().address
        fun status() = a.engine.contacts.value.single().status
        ServerSocket(0).use { trouble ->
            // As a phone does that is not yet itself: it answers, and hangs up.
            val hangsUp = thread { try { while (true) trouble.accept().use { it.shutdownOutput(); it.getInputStream().readBytes() } } catch (_: IOException) {} }
            directory[address] = trouble.localPort
            until { status() == LinkStatus.REFUSED }
            a.tidied()
            a.phone.clock += DAY
            a.tidied()
            assertThat(a.links()).hasSize(1)
            directory.remove(address)
            trouble.close(); hangsUp.join()
        }
        // Nobody there is not the same as being turned down, and the day begins anew.
        until { status() != LinkStatus.REFUSED }
        a.tidied()
        a.phone.clock += DAY
        a.tidied()
        assertThat(a.links()).hasSize(1)
        val back = hub.again().on()
        until { a.links().isEmpty() && back.links().isEmpty() }
        assertThat(back.names()).containsExactly("Sam")
    }

    @Test fun `ended, the address goes after thirty days though somebody never heard of it`() = test {
        val (hub, a) = together("Ann").talked()
        a.off()
        assertThat(hub.hall.end(hub.group)).isTrue()
        hub.phone.clock += 30 * DAY
        hub.tidied()
        assertThat(directory).hasSize(1)
        hub.phone.clock += 1
        hub.tidied()
        assertThat(hub.now.let { it.address + it.onionKey }).isEmpty()
        until { directory.isEmpty() }
        assertThat(hub.texts()).hasSize(2)
    }

    @Test fun `a one-time link is worth nothing after a day, by itself`() = test {
        val (hub, a) = together("Ann")
        val way = hub.way()
        hub.phone.clock += DAY
        hub.tidied()
        assertThat(hub.links()).hasSize(2)
        assertThat(hub.now.people).hasSize(3)
        hub.phone.clock += 5_000
        hub.tidied()
        assertThat(hub.links()).hasSize(1)
        assertThat(hub.now.people).hasSize(2)
        assertThat(hub.engine.contacts.value).hasSize(1)
        // Whoever has it, and whose clock is behind, waits in vain, and then no longer; nothing of it is left.
        val b = Somebody("Bob").on()
        b.group = b.hall.joinWith(way, "Bob", false)!!
        b.type("said to nobody")
        until { b.engine.contacts.value.single().status == LinkStatus.REFUSED }
        b.phone.clock += DAY + 5_000
        b.tidied()
        assertThat(b.disk.saved).isEqualTo(GroupRecords(me = "Bob"))
        assertThat(b.notes.about.size + b.notes.sound.size).isEqualTo(0)
        a.type("still here"); until { hub.texts().size == 1 }
    }

    @Test fun `what was said while waiting goes also if the phone dies just as the way in lapses`() = test {
        val hub = host()
        val way = hub.way()
        hub.off()
        val a = Somebody("Ann").on()
        a.group = a.hall.joinWith(way, "Ann", false)!!
        a.type("hello")
        var left: Pair<GroupRecords, MemoryNotes>? = null
        a.disk.wrote = { if (left == null) left = it to a.notes.copy() }
        a.phone.clock += DAY + 5_000
        a.tidied()
        assertThat(left!!.second.about).hasSize(1)
        val again = a.again(Disk(left!!.first), left!!.second).on()
        until { again.notes.about.isEmpty() && again.disk.saved == GroupRecords(me = "Ann") }
    }

    @Test fun `a first meeting that never came to its end lapses after an hour more, on both phones`() = test {
        // Through the door, and then not a word.
        val (hub, a) = together("Ann")
        val peer = caller(hub.way(), hello = null)
        until { hub.links().count { it.met } == 2 }
        hub.phone.clock += 25 * HOUR
        hub.tidied()
        assertThat(hub.now.people).hasSize(3)
        hub.phone.clock += 5_000
        hub.tidied()
        assertThat(hub.now.people).hasSize(2)
        // They are there after all, and hear so. They can no longer get in by it.
        assertThat(peer.any().let { it.type to it.body.toList() }).isEqualTo(FrameType.GROUP_OUT to listOf<Byte>(1))
        peer.say(GroupFrames.Hello("Mal", false).frame()!!)
        assertThat(peer.answers(peer::any)).isEmpty()
        assertThat(a.names()).hasSize(2)
        peer.say(FrameType.BURNED)
        until { hub.links().size == 1 }
        // The other way round: the host never said a word.
        val b = Somebody("Bob").on()
        val (mal, id) = b.hostedByHand()
        assertThat(b.engine.contacts.value.single().contact.met).isTrue()
        mal.close(); directory -= b.engine.contacts.value.single().contact.address
        until { b.engine.contacts.value.single().status != LinkStatus.CONNECTED }
        // That way in was for an hour.
        b.phone.clock += 2 * HOUR - 5_000
        b.tidied()
        assertThat(b.disk.saved.group(id)).isNotNull()
        b.phone.clock += 10_000
        b.tidied()
        assertThat(b.disk.saved).isEqualTo(GroupRecords(me = "Bob"))
        assertThat(b.engine.contacts.value).isEmpty()
    }

    // ---- those who mean harm ----

    @Test fun `a member cannot end anything for anybody but themselves`() = test {
        val (hub, a) = together("Ann").talked()
        val peer = caller(hub.way())
        until { a.now.present.size == 3 }
        // That somebody is out who has not been told so,
        peer.say(FrameType.BURNED)
        assertThat(peer.answers()).isEmpty()
        assertThat(hub.names()).hasSize(3)
        // and with that they go: what is said after it is not heeded.
        peer.say(FrameType.BURN); peer.text(id(1)); peer.say(FrameType.BURN); peer.say(GroupFrames.Hello("Mal", false).frame()!!)
        assertThat(peer.answers().map { it.type }).containsExactly(FrameType.BURNED)
        assertThat(hub.names()).containsExactly("Sam", "Ann").inOrder()
        until { a.names() == listOf("Sam", "Ann") }
        assertThat(hub.reads()).hasSize(2)
        assertThat(a.reads()).hasSize(2)
        assertThat(a.there).isTrue()
    }

    @Test fun `the key of somebody who is out opens nothing`() = test {
        val (hub, a) = together("Ann")
        val key = a.engine.contacts.value.single().contact.key
        val address = hub.now.address
        hub.hall.remove(hub.group, 2, wipe = false)
        until { hub.links().isEmpty() && directory.isEmpty() }
        hub.way()
        until { directory[address] != null }
        Socket("127.0.0.1", directory[address]!!).use { s ->
            s.soTimeout = 10_000
            assertThat(runCatching { Handshake.call(s.getInputStream(), s.getOutputStream(), key) }.isFailure).isTrue()
        }
    }

    private companion object { const val DAY = 24 * HOUR }
}
