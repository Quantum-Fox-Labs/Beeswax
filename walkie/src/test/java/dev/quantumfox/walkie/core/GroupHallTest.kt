package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Test
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.nio.ByteBuffer
import kotlin.random.Random

class GroupHallTest : GroupPhonesTest() {

    // ---- what is said ----

    @Test fun `one of every kind from each of ten people is on all ten phones once, from the right one and in the same order`() = test {
        val all = ten()
        coroutineScope { all.forEach { launch(Dispatchers.Default) { it.everything() } } }
        all.alike(50)
        val hub = all.first()
        for (one in all) for (kind in Kind.entries) assertThat(hub.reads().count { it.startsWith("${one.number} ${one.name} $kind ") }).isEqualTo(1)
        assertThat(all.map { it.number }).isEqualTo((1..10).toList())
        for (one in all) {
            assertThat(one.now.name).isEqualTo("Hiking")
            assertThat(one.now.present.map { it.name }).isEqualTo(all.map { it.name })
        }
        assertThat(all.drop(1).map { it.phone.net.dials }.toSet()).containsExactly(1)
        // Nothing went wrong, and nothing said about it would tell anything.
        for (one in all) assertThat(one.phone.logged.map { it.takeWhile { c -> !c.isDigit() } }.toSet() - setOf("Line up, post-quantum", "Live video offered: ", "Live video: ", "Photo: ", "FILE of ", "PHOTO of ", "TEXT of ", "VIDEO of ")).isEmpty()
    }

    @Test fun `of two who speak at once, whoever began first goes first, and with the queue off whoever is done first`() = test {
        val (hub, a, b) = together("Ann", "Bob").also { it.alike(0) }
        for (on in listOf(true, false)) {
            hub.hall.switches(hub.group, queue = on, mayAsk = true)
            until { a.now.queue == on && b.now.queue == on }
            val had = hub.voices().size
            val first = a.begin()
            until { b.talking == listOf(2) }
            val second = b.begin()
            until { hub.talking == listOf(2, 3) && a.talking == listOf(3) }
            assertThat(b.talking).containsExactly(2)
            second.say("short"); second.end()
            until { hub.talking == listOf(2) && a.talking.isEmpty() }
            if (on) {
                // It is all here, and waits.
                until { b.engine.notes.notes.value.last().delivered }
                assertThat(hub.reads().size).isEqualTo(had)
            } else until { a.voices().size == had + 1 }
            first.say("long", 40); first.end()
            listOf(hub, a, b).alike(had + 2)
            assertThat(hub.voices().drop(had)).isEqualTo(if (on) listOf("long", "short") else listOf("short", "long"))
            until { hub.hall.now.value.isEmpty() && a.talking.isEmpty() && b.talking.isEmpty() }
        }
    }

    // ---- and heard as it is said ----

    /** With an app of their own making, writing down what they are told as somebody speaks. */
    private inner class Listener(val peer: Peer) {
        private val got = ArrayList<String>()
        /** How much of a video is there. */
        var answers = true
        init {
            peer.hears = { frame ->
                when (frame.type) {
                    FrameType.GROUP_LIVE -> got += when (val live = GroupFrames.Live.of(frame.body)!!) {
                        is GroupFrames.Live.Begun -> "begun by ${live.author}"
                        is GroupFrames.Live.Pieces -> live.pieces.joinToString(",", "${live.from}: ") { String(it) }
                            .also { if (live.ask && answers) peer.say(GroupFrames.Live.Have(live.id, live.from + live.pieces.size).frame()!!) }
                        is GroupFrames.Live.Whole -> "whole ${live.total}"
                        else -> live::class.java.simpleName.lowercase()
                    }
                    FrameType.GROUP_TALKING -> got += "talking ${GroupFrames.Talking.of(frame.body)!!.numbers}"
                    FrameType.GROUP_OFFER -> got += GroupFrames.Offer.of(frame.body)!!.let { "offer of ${it.author}, ${it.packets}" }
                    else -> Unit
                }
            }
        }
        /** What has come since the last time, or up to [last]. */
        fun hears(last: String? = null): List<String> { do peer.answers(peer::any) while (last != null && last !in got); return got.toList().also { got.clear() } }
        fun live() = hears().filter { !it.startsWith("talking") && !it.startsWith("offer") }
        fun says(vararg numbers: Int) { numbers.forEach { peer.say(FrameType.VOICE, "$it".toByteArray()) }; peer.answers(peer::any) }
        fun says(numbers: IntRange) = says(*numbers.toList().toIntArray())
        fun ends(total: Int) { peer.say(FrameType.VOICE_END, ByteBuffer.allocate(4).putInt(total).array()); peer.answers(peer::any) }
        fun films(id: Long, numbers: IntRange) { peer.part(id, numbers.first, numbers.map { "$it".toByteArray() }); peer.answers(peer::any) }
    }
    private suspend fun Somebody.listener(name: String, hearsLive: Boolean = true) = Listener(caller(way(), GroupFrames.Hello(name, incognito = false, hearsLive = hearsLive).frame()))

    @Test fun `each piece goes to each of the others once, before the button is let go`() = test {
        val hub = host()
        val ann = hub.listener("Ann"); val bob = hub.listener("Bob"); val old = hub.listener("Old", hearsLive = false)
        val all = listOf(ann, bob, old); all.forEach { it.hears() }
        ann.peer.start(1); ann.says(0..3)
        // It may have been touched only.
        assertThat(bob.hears()).containsExactly("talking [2]")
        ann.says(4)
        assertThat(bob.hears()).containsExactly("begun by 2", "0: 0,1,2,3,4").inOrder()
        ann.says(5, 6)
        assertThat(bob.hears()).isEmpty()
        ann.says(7)
        assertThat(bob.hears()).containsExactly("5: 5,6,7")
        ann.says(8); ann.ends(9)
        assertThat(bob.hears("offer of 2, 9")).containsExactly("talking []", "8: 8", "whole 9", "offer of 2, 9").inOrder()
        assertThat(old.hears("offer of 2, 9")).containsExactly("talking [2]", "talking []", "offer of 2, 9").inOrder()
        assertThat(ann.live()).isEmpty()
        assertThat(hub.reads()).hasSize(1)
        // Only a touch.
        ann.peer.start(2); ann.says(0..2); ann.ends(3)
        assertThat(bob.live() + old.live()).isEmpty()
    }

    @Test fun `what the host says goes on as well, and to them it only does if somebody can hear it`() = test {
        val hub = host()
        val old = hub.listener("Old", hearsLive = false)
        hub.begin().apply {
            say("one", 9); hub.tidied()
            assertThat(hub.engine.passedOn(hub.group)).isFalse()
            end()
        }
        val bob = hub.listener("Bob"); bob.hears()
        val talk = hub.begin().apply { say("two", 9) }
        hub.tidied()
        assertThat(hub.engine.passedOn(hub.group)).isTrue()
        assertThat(bob.live().first()).isEqualTo("begun by 1")
        talk.end(); hub.tidied()
        assertThat(bob.live()).containsExactly("whole 9")
        assertThat(hub.engine.passedOn(hub.group)).isFalse()
        assertThat(old.live()).isEmpty()
    }

    @Test fun `whoever begins second is heard from the beginning once the first is over`() = test {
        val hub = host()
        val ann = hub.listener("Ann"); val bob = hub.listener("Bob"); val cid = hub.listener("Cid"); cid.hears()
        ann.peer.start(1); ann.says(0..5)
        bob.peer.start(2); bob.says(10..17)
        assertThat(cid.live()).containsExactly("begun by 2", "0: 0,1,2,3,4").inOrder()
        assertThat(ann.live()).isEmpty()
        ann.ends(6)
        assertThat(cid.live()).containsExactly("5: 5", "whole 6", "begun by 3", "0: 10,11,12,13,14,15,16,17").inOrder()
        assertThat(ann.live()).containsExactly("begun by 3", "0: 10,11,12,13,14,15,16,17").inOrder()
        bob.ends(8)
        assertThat(cid.live()).containsExactly("whole 8")
        assertThat(bob.live()).containsExactly("begun by 2", "0: 0,1,2,3,4", "5: 5", "whole 6").inOrder()
    }

    @Test fun `of a long one that waited only the beginning goes out at once, and with the note comes the rest`() = test {
        val hub = host()
        val ann = hub.listener("Ann"); val bob = hub.listener("Bob"); val cid = hub.listener("Cid"); cid.hears()
        ann.peer.start(1); ann.says(0..5)
        bob.peer.start(2); bob.says(0..999)
        ann.ends(6); bob.ends(1_000)
        val heard = cid.hears("offer of 3, 1000")
        assertThat(heard).containsAtLeast("whole 6", "begun by 3", "whole 1000", "offer of 3, 1000").inOrder()
        // Three seconds of it, and as much as this took.
        assertThat(heard.last { ": " in it }.substringAfterLast(',').toInt()).isIn(49..700)
        val note = bytes(hub.engine.notes.notes.value.single { it.count == 1_000 }.id)
        cid.peer.has(note, 50)
        assertThat(cid.peer.answers(cid.peer::any).first { it.type == FrameType.NOTE_PART }.body.copyOfRange(8, 12)).isEqualTo(byteArrayOf(0, 0, 0, 50))
    }

    @Test fun `one that is burned, breaks off or is of somebody removed goes on no more`() = test {
        val hub = host()
        val ann = hub.listener("Ann"); val bob = hub.listener("Bob"); val cid = hub.listener("Cid")
        ann.peer.start(1); ann.says(0..4)
        ann.peer.say(FrameType.NOTE_BURN, id(1)); ann.says(5..9)
        assertThat(cid.live()).containsExactly("begun by 2", "0: 0,1,2,3,4", "gone").inOrder()
        bob.peer.start(2); bob.says(0..4)
        assertThat(hub.hall.remove(hub.group, 3, wipe = false)).isTrue()
        assertThat(cid.live()).containsExactly("begun by 3", "0: 0,1,2,3,4", "gone").inOrder()
        ann.peer.start(3); ann.says(0..4)
        ann.peer.close()
        until { hub.talking.isEmpty() }
        assertThat(cid.live()).containsExactly("begun by 2", "0: 0,1,2,3,4", "cut").inOrder()
        assertThat(hub.reads()).isEmpty()
        // And the group is over while its host speaks.
        val talk = hub.begin().apply { say("bye", 9) }
        assertThat(hub.hall.end(hub.group)).isTrue()
        talk.say("bye", 9); talk.end()
        hub.tidied()
        assertThat(hub.engine.passedOn(hub.group)).isFalse()
    }

    @Test fun `whoever joins halfway hears nothing of it`() = test {
        val hub = host()
        val ann = hub.listener("Ann"); val bob = hub.listener("Bob"); bob.hears()
        ann.peer.start(1); ann.says(0..4)
        val cid = hub.listener("Cid")
        ann.says(5..7); ann.ends(8)
        assertThat(bob.hears("offer of 2, 8").filter { !it.startsWith("talking") }).containsExactly("begun by 2", "0: 0,1,2,3,4", "5: 5,6,7", "whole 8", "offer of 2, 8").inOrder()
        assertThat(cid.hears().filter { !it.startsWith("talking") }).isEmpty()
        // Nor if it was not anybody's turn yet when they came.
        ann.peer.start(2); ann.says(0..4)
        bob.peer.start(3); bob.says(10..14)
        val dan = hub.listener("Dan")
        ann.ends(5)
        assertThat(cid.live().last()).isEqualTo("0: 10,11,12,13,14")
        assertThat(dan.live()).isEmpty()
    }

    @Test fun `the phones play it while the button is held, the host's as well, and all have one whole note at the end`() = test {
        val all = together("Ann", "Bob")
        val (hub, a, b) = all
        val old = hub.listener("Old", hearsLive = false)
        val outs = listOf(hub, b).associateWith { Speaker() }
        val voices = outs.map { (one, out) -> one.listens(out) }
        val talk = a.begin().apply { say("word", 12) }
        val words = List(20) { "word $it" }
        // The last of them waits for two more.
        until { voices.forEach { it.look() }; outs.values.all { it.got == words.take(11) } }
        assertThat(outs.values.map { it.ended }).containsExactly(null, null)
        assertThat(a.engine.passedOn(a.group)).isTrue()
        assertThat(all.flatMap { it.voices() }).isEmpty()
        (12 until 20).forEach { talk.packet("word $it".toByteArray()) }
        talk.end()
        assertThat(a.engine.passedOn(a.group)).isFalse()
        until { outs.values.all { it.ended == true } }
        assertThat(outs.values.map { it.got }).containsExactly(words, words)
        until { all.all { it.voices() == listOf("word") } }
        assertThat(old.live()).isEmpty()
        val note = hub.engine.notes.notes.value.single().id
        assertThat(all.map { one -> one.engine.notes.audio(one.engine.notes.notes.value.single().id).map { String(it) } }).isEqualTo(List(3) { words })
        voices.forEach { v -> outs.values.forEach { it.idle = true }; v.over(v.playing.value!!.id, whole = true, audible = true) }
        until { listOf(hub, b).all { it.engine.notes.notes.value.single().heard } }
        old.peer.has(bytes(note), 0)
        assertThat(generateSequence { old.peer.any() }.first { it.type == FrameType.NOTE_PART }.body.copyOf(8)).isEqualTo(bytes(note))
    }

    @Test fun `with the line of one who hears it gone and back, there is one whole note at the end`() = test {
        val all = together("Ann", "Bob")
        val (hub, a, b) = all
        val out = Speaker(); val voices = b.listens(out)
        val talk = a.begin().apply { say("word", 12) }
        until { voices.look(); out.got.size == 11 }
        b.off()
        until { !hub.engine.begun(hub.disk.saved.links.single { it.number == 3 }.id) }
        (12 until 15).forEach { talk.packet("word $it".toByteArray()) }
        b.on(); until { b.there }
        (15 until 20).forEach { talk.packet("word $it".toByteArray()) }
        talk.end()
        all.alike(1)
        assertThat(b.engine.notes.audio(b.engine.notes.notes.value.single().id).map { String(it) }).isEqualTo(List(20) { "word $it" })
    }

    // ---- and seen as it is filmed ----

    @Test fun `a video goes on to three of the others while it is filmed, and all of them have it afterwards`() = test {
        val hub = host()
        val ann = hub.listener("Ann"); val others = listOf("Bob", "Cid", "Dan", "Eve").map { hub.listener(it) }; val old = hub.listener("Old", hearsLive = false)
        (others + old).forEach { it.hears() }
        ann.peer.film(1); ann.films(1, 0..3); ann.films(1, 4..4)
        for (one in others.take(3)) assertThat(one.hears()).containsExactly("talking [2]", "begun by 2", "0: 0,1,2,3", "4: 4").inOrder()
        assertThat(others[3].hears() + old.hears()).containsExactly("talking [2]", "talking [2]")
        // The last of it was not sent as it was filmed.
        ann.peer.filmed(1, 7); ann.films(1, 5..6)
        for (one in others.take(3)) assertThat(one.hears("offer of 2, 7")).containsExactly("talking []", "5: 5,6", "whole 7", "offer of 2, 7").inOrder()
        for (one in listOf(others[3], old)) assertThat(one.hears("offer of 2, 7")).containsExactly("talking []", "offer of 2, 7").inOrder()
        assertThat(ann.live()).isEmpty()
        // The next one begins with somebody else.
        ann.peer.film(2); ann.films(2, 0..3)
        assertThat(others.map { it.live().size }).containsExactly(2, 2, 0, 2).inOrder()
        assertThat(hub.reads()).hasSize(1)
    }

    @Test fun `a video goes on only so far ahead of what they say they have`() = test {
        val hub = host()
        val ann = hub.listener("Ann"); val bob = hub.listener("Bob"); val cid = hub.listener("Cid").apply { answers = false }
        ann.peer.film(1)
        for (at in 0 until 60 step 4) { ann.films(1, at..at + 3); bob.peer.answers(bob.peer::any) }
        ann.peer.filmed(1, 60); ann.peer.answers(ann.peer::any)
        fun Listener.pieces() = hears("offer of 2, 60").filter { ": " in it }.sumOf { it.count { c -> c == ',' } + 1 }
        assertThat(bob.pieces()).isEqualTo(60)
        assertThat(cid.pieces()).isEqualTo(40)
    }

    @Test fun `a video that is burned, breaks off or is of somebody removed goes on no more`() = test {
        val hub = host()
        val ann = hub.listener("Ann"); val bob = hub.listener("Bob"); val cid = hub.listener("Cid")
        ann.peer.film(1); ann.films(1, 0..4)
        ann.peer.say(FrameType.NOTE_BURN, id(1)); ann.films(1, 5..9)
        assertThat(cid.live()).containsExactly("begun by 2", "0: 0,1,2,3,4", "gone").inOrder()
        bob.peer.film(2); bob.films(2, 0..4)
        assertThat(hub.hall.remove(hub.group, 3, wipe = false)).isTrue()
        assertThat(cid.live()).containsExactly("begun by 3", "0: 0,1,2,3,4", "gone").inOrder()
        ann.peer.film(3); ann.films(3, 0..4)
        ann.peer.close()
        until { hub.talking.isEmpty() }
        assertThat(cid.live()).containsExactly("begun by 2", "0: 0,1,2,3,4", "cut").inOrder()
        // And one of the host's own, burned by them.
        val film = hub.engine.film(hub.group, hub.phone.clock)!!.apply { repeat(5) { add("$it".toByteArray()) } }
        hub.tidied()
        hub.engine.burnNote(film.note)
        film.add("5".toByteArray()); film.end(1_000)
        hub.tidied()
        assertThat(cid.live().last()).isEqualTo("gone")
        assertThat(hub.reads()).isEmpty()
    }

    @Test fun `one made in another way is only seen when it is here, and waits for nobody`() = test {
        val hub = host()
        val ann = hub.listener("Ann"); val bob = hub.listener("Bob"); val cid = hub.listener("Cid"); cid.hears()
        bob.peer.start(9); bob.says(0..4)
        ann.peer.film(1, format = 2); ann.films(1, 0..4); ann.peer.filmed(1, 5)
        assertThat(cid.hears("offer of 2, 5")).containsExactly("talking [3]", "begun by 3", "0: 0,1,2,3,4", "offer of 2, 5").inOrder()
        ann.peer.filmed(2, 3); ann.films(2, 0..2)
        assertThat(hub.reads()).hasSize(2)
        assertThat(cid.hears()).isEmpty()
    }

    @Test fun `whoever speaks right after filming is heard once the end of the video is here`() = test {
        val hub = host()
        val ann = hub.listener("Ann"); val bob = hub.listener("Bob")
        ann.peer.film(1); ann.films(1, 0..3)
        ann.peer.start(2); ann.says(10..14)
        assertThat(bob.live()).containsExactly("begun by 2", "0: 0,1,2,3").inOrder()
        ann.peer.filmed(1, 5); ann.films(1, 4..4)
        assertThat(bob.live()).containsExactly("4: 4", "whole 5", "begun by 2", "0: 10,11,12,13,14").inOrder()
        ann.ends(5)
        assertThat(bob.live()).containsExactly("whole 5")
        assertThat(hub.reads()).hasSize(2)
    }

    @Test fun `the phones see it while it is filmed, by one of them and by the host, and all have one whole video at the end`() = test {
        val all = together("Ann", "Bob")
        val (hub, a, b) = all
        until { a.engine.takesLive(a.group) && a.engine.passesOn(a.group) }
        val pieces = List(50) { "piece $it" }
        for ((n, by) in listOf(a, hub).withIndex()) {
            val outs = (all - by).associateWith { Speaker() }
            val voices = outs.map { (one, out) -> one.listens(out) }
            val film = by.engine.film(by.group, by.phone.clock)!!
            pieces.take(45).forEach { film.add(it.toByteArray()) }
            until { voices.forEach { it.look() }; outs.values.all { it.got == pieces.take(45) } }
            assertThat(outs.values.map { it.ended }).containsExactly(null, null)
            assertThat(by.engine.passedOn(by.group)).isTrue()
            pieces.drop(45).forEach { film.add(it.toByteArray()) }
            assertThat(film.end(5_000)).isTrue()
            until { outs.values.all { it.ended == true && it.got == pieces } }
            until { !by.engine.passedOn(by.group) }
            all.alike(n + 1)
            assertThat(all.all { one -> one.engine.notes.notes.value.all { it.video && it.videoMs == 5_000L } }).isTrue()
            (all - by).forEach { it.ears = null }
        }
    }

    // ---- the queue ----

    @Test fun `switched off halfway, what waits goes at once, and what is not speech never waited`() = test {
        val (hub, a, b) = together("Ann", "Bob")
        val mine = hub.begin()
        until { a.talking == listOf(1) }
        a.speak("one"); b.type("typed")
        until { b.texts() == listOf("typed") && a.engine.notes.notes.value.any { it.kind == Kind.VOICE && it.delivered } }
        assertThat(hub.voices()).isEmpty()
        hub.hall.switches(hub.group, queue = false, mayAsk = false)
        until { b.voices() == listOf("one") && !b.now.mayAsk }
        delay(50)
        // While the host is speaking still.
        assertThat(a.talking).containsExactly(1)
        mine.say("host"); mine.end()
        listOf(hub, a, b).alike(3)
        assertThat(b.voices()).containsExactly("one", "host").inOrder()
    }

    @Test fun `nobody holds up the others for longer than is allowed`() = test {
        val (hub, a) = together("Ann")
        val peer = caller(hub.way())
        peer.start(1)
        until { a.talking == listOf(3) }
        a.speak("waits")
        until { a.engine.notes.notes.value.single().delivered }
        hub.later(9_000)
        peer.say(FrameType.VOICE, "word".toByteArray())
        assertThat(peer.answers().filter { it.type == FrameType.GROUP_OFFER }).isEmpty()
        hub.later(9_000)
        assertThat(hub.reads()).isEmpty()
        // Ten seconds of silence,
        hub.later(1_000)
        until { a.voices() == listOf("waits") && a.talking.isEmpty() }
        // or a good minute, whatever comes. Beginning another does not win anything either.
        peer.start(2)
        until { hub.talking == listOf(3) }
        a.speak("again")
        until { a.engine.notes.notes.value.all { it.delivered } }
        repeat(8) { peer.say(FrameType.VOICE, "word".toByteArray()); peer.answers(); hub.later(9_000) }
        assertThat(hub.voices()).hasSize(1)
        peer.say(FrameType.VOICE, "word".toByteArray()); peer.answers()
        hub.later(3_000)
        until { a.voices() == listOf("waits", "again") }
        // What was finished late comes in at the end.
        peer.say(FrameType.VOICE_END, ByteBuffer.allocate(4).putInt(9).array())
        until { a.voices().size == 3 }
        assertThat(hub.reads().last()).startsWith("3 Mal VOICE")
        // Nobody has to look for that: it is thought of in time.
        peer.start(4)
        until { hub.talking == listOf(3) }
        a.speak("fourth")
        until { a.engine.notes.notes.value.all { !it.mine || it.delivered } }
        hub.later(9_700)
        assertThat("fourth" in hub.voices()).isFalse()
        until { "fourth" in a.voices() }
        // With the line goes the place.
        peer.start(3)
        until { hub.talking == listOf(3) }
        a.speak("third")
        peer.close()
        until { "third" in a.voices() }
    }

    @Test fun `who is speaking is not believed for longer than anybody may speak, nor without a line`() = test {
        val (hub, a, b) = together("Ann", "Bob")
        b.begin()
        until { a.talking == listOf(3) }
        // After so long without a word it would find itself another line.
        val where = directory.toMap()
        directory.clear()
        a.later(74_000)
        assertThat(a.talking).containsExactly(3)
        a.later(1_000)
        assertThat(a.talking).isEmpty()
        directory += where
        a.phone.net.cutEverything()
        // On the next line it is said again.
        until { a.talking == listOf(3) }
        hub.off()
        until { a.talking.isEmpty() }
    }

    @Test fun `whoever joins while somebody speaks does not get that, nor anything from before`() = test {
        val (hub, a) = together("Ann")
        a.type("before")
        until { a.texts().size == 1 && a.reads() == hub.reads() }
        val talk = a.begin().apply { say("begun before") }
        until { hub.talking == listOf(2) }
        val b = hub.lets(Somebody("Bob"))
        until { b.talking == listOf(2) && a.now.present.size == 3 }
        talk.end()
        until { a.voices().size == 1 && a.reads() == hub.reads() }
        a.type("after")
        until { b.texts() == listOf("after") }
        delay(50)
        assertThat(b.reads()).hasSize(1)
        assertThat(hub.reads()).hasSize(3)
    }

    // ---- away, and off ----

    @Test fun `somebody away for twenty messages has them all when they are back`() = test {
        val all = together("Ann", "Bob")
        val (hub, a, b) = all
        b.off()
        repeat(5) { hub.speak("host $it"); hub.type("host $it"); a.speak("ann $it"); a.type("ann $it") }
        listOf(hub, a).let { two -> until { two.all { it.reads().size == 20 } && hub.owed().toSet() == setOf(3) } }
        val back = b.again().on()
        listOf(hub, a, back).alike(20)
        assertThat(back.texts().filter { it.startsWith("ann") }).isEqualTo(List(5) { "ann $it" })
        assertThat(back.voices().filter { it.startsWith("host") }).isEqualTo(List(5) { "host $it" })
    }

    @Test fun `with the host's phone off, and with nobody but the host, everything can be said, and comes later`() = test {
        val (hub, a, b) = together("Ann", "Bob")
        hub.off()
        until { !a.there && !b.there }
        a.everything(); b.everything()
        assertThat(a.reads().all { it.startsWith("?") }).isTrue()
        a.off(); b.off()
        val again = hub.again().on()
        again.everything()
        until { again.reads().size == 5 }
        assertThat(again.owed().toSet()).containsExactly(2, 3)
        listOf(again, a.again().on(), b.again().on()).alike(15)
    }

    @Test fun `all of them off and on again are where they were, and a clock put back does not turn the order round`() = test {
        val all = together("Ann", "Bob")
        all.forEach { it.type("first of ${it.name}") }
        all.alike(3)
        all.forEach { it.off() }
        val again = all.map { it.again() }
        again.first().phone.clock -= 3_600_000
        again.forEach { it.on() }
        until { again.drop(1).all { it.there } }
        again.forEach { it.type("second of ${it.name}"); it.speak("third of ${it.name}") }
        again.alike(9)
        assertThat(again.first().texts().take(3).all { it.startsWith("first") }).isTrue()
        assertThat(again.first().disk.saved.groups.single().people.map { it.number }).containsExactly(1, 2, 3).inOrder()
    }

    /**
     * The host's phone dies when [notes] are as [copy] finds them, and is started again from there. Everything after
     * that moment it only thinks it has done.
     */
    private suspend fun List<Somebody>.diesWhen(before: Boolean = false, moment: (Note) -> Boolean, meanwhile: suspend () -> Unit): List<Somebody> {
        val hub = first()
        var left: Pair<Disk, MemoryNotes>? = null
        val look = { note: Note ->
            if (left == null && moment(note)) {
                left = Disk(hub.disk.saved) to hub.notes.copy()
                directory.clear()
                drop(1).forEach { it.phone.net.cutEverything() }
            }
        }
        if (before) hub.notes.refuses = { look(it); false } else hub.notes.saved = look
        meanwhile()
        until { left != null }
        hub.off()
        return listOf(hub.again(left!!.first, left!!.second).on()) + drop(1)
    }

    @Test fun `a host's phone that dies at any point goes on from there, and nothing is lost or doubled`() = test {
        var all = ten()
        val a = all[1]
        var said = 0
        fun known(note: Note) = a.engine.notes.notes.value.any { it.mine && note.id == hereId(all.first().disk.saved.links.first { l -> l.number == 2 }.id, it.id) && it.delivered }
        for (kind in listOf(Kind.TEXT, Kind.VOICE)) {
            val points = listOf<Pair<Boolean, (Note) -> Boolean>>(
                // All of it is here, and its author has not heard so.
                false to { it.whole && it.kind == kind && it.seq == 0L },
                // Its author knows, and it has no place yet.
                true to { note -> (note.seq != 0L && note.kind == kind).also { now -> if (now) while (!known(note)) Thread.sleep(1) } },
                // It has its place, and nobody has been offered it.
                false to { it.seq != 0L && it.owed.size == 9 },
                // Five of nine have it.
                false to { it.seq != 0L && it.owed.size == 4 },
            )
            for ((before, moment) in points) {
                all = all.diesWhen(before, moment) { if (kind == Kind.TEXT) a.type("text ${said++}") else a.speak("voice ${said++}") }
                all.alike(said)
                assertThat(all.first().notes.about.values.all { it.seq != 0L && it.owed.isEmpty() }).isTrue()
            }
        }
        assertThat(a.texts()).isEqualTo(List(4) { "text $it" })
        // And one of the host's own.
        all = all.diesWhen(moment = { it.seq != 0L && it.owed.size == 6 }) { all.first().type("host") }
        all.alike(said + 1)
    }

    @Test fun `a burning survives the host's phone dying, and the word reaches whoever was away`() = test {
        var all = together("Ann", "Bob")
        val (hub, a, b) = all
        a.type("regretted")
        all.alike(1)
        b.off()
        all = listOf(hub, a).diesWhen(moment = { it.burned }) { a.engine.burnNote(a.engine.notes.notes.value.single().id) }
        until { a.notes.about.isEmpty() && all.first().notes.about.values.single().owed == setOf(3) }
        assertThat(b.notes.about).hasSize(1)
        val back = b.again().on()
        until { back.notes.about.isEmpty() && all.first().notes.about.isEmpty() }
    }

    @Test fun `what is owed to nobody who is there goes when the host's phone starts`() = test {
        val (hub, a) = together("Ann")
        a.off()
        hub.type("text")
        until { hub.reads().size == 1 }
        hub.off()
        val note = hub.notes.about.values.single()
        hub.notes.about[note.id] = note.copy(owed = setOf(2, 7))
        hub.notes.about["0a"] = note.copy(id = "0a", burned = true, owed = setOf(7))
        hub.notes.about["0b"] = note.copy(id = "0b", burned = true, owed = emptySet())
        val again = hub.again().on()
        until { again.notes.about.keys == setOf(note.id) }
        assertThat(again.notes.about.values.single().owed).containsExactly(2)
    }

    @Test fun `one removed from a phone does not come back, though the host has not heard that it was there`() = test {
        for (restarts in listOf(false, true)) {
            val (hub, a) = together("Ann")
            val where = directory.toMap()
            // The line goes just as the last of it is written down, and before that can be said.
            a.notes.saved = { if (it.whole && !it.mine && !it.burned) { directory.clear(); a.phone.net.cutEverything() } }
            hub.type("read and removed")
            until { a.texts().size == 1 && !a.there }
            a.notes.saved = {}
            a.engine.burnNote(a.engine.notes.notes.value.single().id)
            assertThat(a.reads()).isEmpty()
            assertThat(hub.owed()).containsExactly(2)
            val back = if (restarts) { a.off(); a.again().on() } else a
            directory += where
            until { back.there && hub.owed().isEmpty() }
            hub.type("next")
            until { back.texts().isNotEmpty() }
            assertThat(back.texts()).containsExactly("next")
            assertThat(back.wholes.count { it.kind == Kind.TEXT }).isEqualTo(if (restarts) 1 else 2)
            // Neither is that it was removed.
            assertThat(hub.texts()).containsExactly("read and removed", "next").inOrder()
            hub.off(); back.off()
        }
    }

    // ---- not now ----

    @Test fun `with the host's phone full everybody hears so, and once there is room all of it comes over the same line`() = test {
        val hub = host()
        val a = hub.lets(Somebody("Ann", askAgainMs = 100)); val b = hub.lets(Somebody("Bob", askAgainMs = 100))
        hub.notes.room = false
        hub.tidied()
        until { a.hall.now.value[a.group]?.full == true && b.hall.now.value[b.group]?.full == true }
        assertThat(hub.hall.now.value[hub.group]!!.full).isTrue()
        a.everything(); b.everything()
        delay(300)
        assertThat(hub.engine.notes.notes.value).isEmpty()
        assertThat(a.engine.notes.notes.value.none { it.delivered }).isTrue()
        hub.notes.room = true
        listOf(hub, a, b).alike(10)
        hub.tidied()
        until { listOf(hub, a, b).all { it.hall.now.value.isEmpty() } }
        assertThat(a.phone.net.dials).isEqualTo(1)
        assertThat(b.phone.net.dials).isEqualTo(1)
    }

    @Test fun `what cannot be given its place waits, and those after it too`() = test {
        val (hub, a, b) = together("Ann", "Bob")
        // From others it can still be taken in, but nothing can be posted.
        hub.notes.refuses = { it.seq != 0L }
        a.type("one")
        until { a.engine.notes.notes.value.single().delivered }
        a.type("two"); b.speak("three")
        until { a.engine.notes.notes.value.all { it.delivered } && b.engine.notes.notes.value.single().delivered }
        hub.tidied()
        until { a.hall.now.value[a.group]?.full == true }
        assertThat(b.texts()).isEmpty()
        assertThat(hub.reads()).isEmpty()
        hub.notes.refuses = { false }
        hub.tidied()
        listOf(hub, a, b).alike(3)
        assertThat(b.texts()).containsExactly("one", "two").inOrder()
        until { a.hall.now.value.isEmpty() }
    }

    @Test fun `somebody who says too much at once is asked to wait, nobody else is, and nothing is lost`() = test {
        val hub = host()
        val a = hub.lets(Somebody("Ann", askAgainMs = 100)); val b = hub.lets(Somebody("Bob"))
        repeat(25) { a.type("much $it") }
        until { b.texts().size == Allowance.MOST_A_MINUTE }
        a.speak("refused as it begins")
        b.type("b")
        until { "b" in a.texts() }
        delay(150)
        assertThat(hub.reads()).hasSize(Allowance.MOST_A_MINUTE + 1)
        hub.later(60_000)
        listOf(hub, a, b).alike(27)
        assertThat(b.texts() - "b").isEqualTo(List(25) { "much $it" })
        assertThat(a.phone.net.dials).isEqualTo(1)
    }

    @Test fun `presses that came to nothing do not add up until nothing more is taken`() = test {
        val (hub, a) = together("Ann")
        repeat(Allowance.MOST_UNFINISHED + 2) { n ->
            until { a.there }
            val talk = a.begin()
            until { hub.engine.notes.notes.value.any { hub.engine.isReceiving(it.id) } }
            val dials = a.phone.net.dials
            a.phone.net.cutEverything()
            until { a.phone.net.dials > dials && hub.talking.isEmpty() }
            talk.say("brushed $n", 2); talk.end()
        }
        until { a.there }
        a.type("still taken"); a.speak("and this")
        listOf(hub, a).let { all -> until { all.all { it.reads().size == 2 } } }
        assertThat(a.phone.logged.none { it.startsWith("Group") }).isTrue()
    }

    @Test fun `with too many begun at once the rest comes over the same line when some are done`() = test {
        val hub = host()
        // Impatient enough to begin them all side by side.
        val a = hub.lets(Somebody("Ann", askAgainMs = 100, stalledMs = -1))
        var most = 0
        val link = hub.disk.saved.links.single().id
        hub.notes.saved = { most = maxOf(most, hub.engine.notes.unfinished(link)) }
        repeat(12) { a.send(300_000 + it) }
        listOf(hub, a).alike(12)
        assertThat(most).isEqualTo(Allowance.MOST_UNFINISHED)
        assertThat(a.phone.net.dials).isEqualTo(1)
    }

    @Test fun `one who never reads does not hold up the other eight`() = test {
        val hub = host()
        val others = listOf("Ann", "Bob", "Cid", "Dan", "Eve", "Fay", "Gus", "Hal").map { hub.lets(Somebody(it)) }
        val peer = caller(hub.way())
        hub.send(1_000_000)
        val offer = peer.offered()
        // Asks for all of it again and again, and never takes any of it from the line.
        repeat(600) { peer.has(bytes(offer.id), 0) }
        others[0].send(900_000, Kind.FILE)
        others[1].record(400)
        repeat(5) { hub.type("text $it"); others[2].type("more $it"); others[3].speak("voice $it") }
        val all = listOf(hub) + others
        until { others.all { it.reads().size == 18 && it.reads() == hub.reads() } }
        assertThat(hub.owed().toSet()).containsExactly(10)
        assertThat(hub.owed()).hasSize(18)
        assertThat(all.drop(1).map { it.phone.net.dials }.toSet()).containsExactly(1)
        val from = System.nanoTime()
        hub.type("quick")
        until { others.all { "quick" in it.texts() } }
        assertThat((System.nanoTime() - from) / 1_000_000).isLessThan(5_000)
    }

    // ---- burning ----

    @Test fun `the author and the host burn one everywhere, anybody else only at home`() = test {
        val all = together("Ann", "Bob")
        val (hub, a, b) = all
        a.type("of ann"); until { hub.reads().size == 1 }
        a.type("of ann too"); until { hub.reads().size == 2 }
        hub.type("of the host"); hub.type("stays")
        all.alike(4)
        fun Somebody.find(what: String) = engine.notes.notes.value.first { String(engine.notes.audio(it.id).first()) == what }.id
        b.engine.burnNote(b.find("of ann"))
        assertThat(b.texts()).containsExactly("of ann too", "of the host", "stays").inOrder()
        delay(50)
        assertThat(a.reads()).hasSize(4)
        a.engine.burnNote(a.find("of ann"))
        until { all.all { "of ann" !in it.texts() } }
        hub.engine.burnNote(hub.find("of ann too"))
        until { all.all { it.texts() == listOf("of the host", "stays") } }
        hub.engine.burnNote(hub.find("of the host"))
        until { all.all { it.texts() == listOf("stays") } }
        // Nothing is left of them, once everybody knows.
        until { all.all { it.notes.about.size == 1 && it.notes.sound.size == 1 } }
    }

    @Test fun `one that waits for its turn can be burned, and then the others do not wait for it`() = test {
        val (hub, a, b) = together("Ann", "Bob")
        val talk = hub.begin()
        until { a.talking == listOf(1) }
        a.speak("regretted")
        until { a.engine.notes.notes.value.single().delivered }
        b.speak("said")
        until { b.engine.notes.notes.value.single().delivered }
        a.engine.burnNote(a.engine.notes.notes.value.single().id)
        until { a.notes.about.isEmpty() }
        talk.say("host"); talk.end()
        listOf(hub, a, b).alike(2)
        assertThat(a.voices()).containsExactly("host", "said").inOrder()
    }

    // ---- joining ----

    @Test fun `two of one name can be told apart, also when they only look alike, and it stays that way`() = test {
        val hub = host()
        val a = hub.lets(Somebody("sam")); val b = hub.lets(Somebody("Ｓａｍ"), incognito = true); val c = hub.lets(Somebody("Cid"), incognito = true)
        until { listOf(a, b, c).all { it.now.present.size == 4 } }
        val names = listOf("Sam", "sam (2)", "Ｓａｍ (3)", "Cid")
        for (one in listOf(hub, a, b, c)) {
            assertThat(one.now.present.map { it.name }).isEqualTo(names)
            assertThat(one.now.present.map { it.incognito }).containsExactly(false, false, true, true).inOrder()
            assertThat(one.now.present.map { it.host }).containsExactly(true, false, false, false).inOrder()
        }
        // With the name they were given they say hello again.
        a.off()
        val again = a.again().on()
        until { again.there }
        again.type("me")
        until { c.reads() == listOf("2 sam (2) TEXT me") }
        assertThat(hub.now.present.map { it.name }).isEqualTo(names)
        // Theirs alone, for the next time.
        assertThat(c.disk.saved.me).isEmpty()
        assertThat(a.disk.saved.me).isEqualTo("sam")
    }

    @Test fun `a way in is for one, and one that nobody used makes room again`() = test {
        val hub = host()
        val way = hub.way()
        val a = Somebody("Ann").on(); val b = Somebody("Bob").on()
        a.group = a.hall.joinWith(way, "Ann", false)!!
        until { a.there }
        assertThat(a.hall.joinWith(way, "Ann", false)).isNull()
        assertThat(hub.hall.joinWith(hub.way(), "Sam", false)).isNull()
        assertThat(b.hall.joinWith(way, "\u200b", false)).isNull()
        b.group = b.hall.joinWith(way, "Bob", false)!!
        until { b.engine.contacts.value.single().status == LinkStatus.REFUSED }
        assertThat(hub.now.present).hasSize(2)
        // So far there are Ann, and the one the host made for nobody; seven more fit.
        repeat(7) { hub.way() }
        assertThat(hub.hall.oneTime(hub.group)).isInstanceOf(GroupBook.Door.Full::class.java)
        assertThat(hub.engine.contacts.value).hasSize(9)
        hub.phone.clock += 25 * HOUR
        assertThat(hub.hall.oneTime(hub.group)).isInstanceOf(GroupBook.Door.Way::class.java)
        // The engine has let go of them too, but not of the address, nor of Ann.
        assertThat(hub.engine.contacts.value).hasSize(2)
        a.type("still here")
        until { hub.texts() == listOf("still here") }
        b.phone.clock += 25 * HOUR
        assertThat(b.hall.joinWith(way, "Bob", false)).isNull()
        assertThat(hub.hall.start("\n", "Sam")).isNull()
        assertThat(hub.hall.oneTime("nowhere")).isInstanceOf(GroupBook.Door.Closed::class.java)
    }

    @Test fun `what is said while waiting to get in comes as soon as one is in`() = test {
        val hub = host()
        val way = hub.way()
        hub.off()
        val a = Somebody("Ann").on()
        a.group = a.hall.joinWith(way, "Ann", false)!!
        a.type("hello"); a.speak("anybody")
        val again = hub.again().on()
        listOf(again, a).alike(2)
        assertThat(a.now.name).isEqualTo("Hiking")
    }

    @Test fun `who joins is only told of once that is written down`() = test {
        val (hub, a) = together("Ann")
        val b = Somebody("Bob").on()
        val way = hub.way()
        b.group = b.hall.joinWith(way, "Bob", false)!!
        until { b.there }
        // On both sides it is on the disk by now.
        assertThat(hub.disk.saved.groups.single().person(3)!!.state).isEqualTo(PersonRecord.State.IN)
        assertThat(b.disk.saved.groups.single().myNumber).isEqualTo(3)
        until { a.now.present.size == 3 }
        val peer = caller(hub.way(), hello = null)
        until { hub.disk.saved.links.count { it.met } == 3 }
        hub.disk.full = true
        peer.say(GroupFrames.Hello("Cid", false).frame()!!)
        assertThat(runCatching { while (true) peer.any() }.exceptionOrNull()).isInstanceOf(IOException::class.java)
        assertThat(hub.now.present).hasSize(3)
        assertThat(hub.phone.logged).contains("Group: NotSavedException")
    }

    @Test fun `whichever phone dies in the middle of joining, it goes on from there`() = test {
        val points = listOf<Pair<Boolean, (GroupRecords) -> Boolean>>(
            // The host has let them through the door, and they have not heard so.
            true to { r -> r.links.any { it.number == 3 && it.met } },
            // They are in, and nobody has heard so.
            true to { r -> r.groups.single().person(3)?.state == PersonRecord.State.IN },
            // They have another key, and the host has yet to hear that they know the first.
            false to { r -> r.links.single().met },
            // They know that they are in.
            false to { r -> r.groups.single().myNumber == 3 },
        )
        for ((hosts, moment) in points) {
            val (hub, a) = together("Ann")
            val b = Somebody("Bob")
            val dying = if (hosts) hub else b
            var left: GroupRecords? = null
            dying.disk.wrote = { records ->
                if (left == null && moment(records)) {
                    left = records
                    listOf(a, b).forEach { it.phone.net.cutEverything() }
                    if (hosts) directory.clear()
                }
            }
            b.on()
            val way = hub.way()
            until { directory[way.address] != null }
            b.group = b.hall.joinWith(way, "Bob", false)!!
            until { left != null }
            dying.off()
            val again = dying.again(Disk(left!!)).on()
            val all = if (hosts) listOf(again, a, b) else listOf(hub, a, again)
            until { all.all { it.now.present.map { p -> p.name } == listOf("Sam", "Ann", "Bob") } }
            until { all.drop(1).all { it.there } }
            all.forEach { it.type("by ${it.name}") }
            all.alike(3)
            all.forEach { it.off() }
        }
    }

    @Test fun `two groups on one phone have nothing to do with each other`() = test {
        val (hub, a) = together("Ann")
        val first = hub.group
        val second = hub.hall.start("Fishing", "Sam")!!.id
        hub.group = second
        val mine = a.group
        // The same Ann in both, and Bob only in the second.
        val b = hub.lets(Somebody("Bob"))
        val other = a.hall.joinWith(hub.way(), "Ann", false)!!
        until { a.engine.begun(other) }
        a.type("hiking")
        a.group = other
        a.type("fishing")
        b.speak("bob")
        until { a.reads(other).size == 2 && a.reads(mine).size == 1 && b.reads().size == 2 && hub.reads(first).size == 1 && hub.reads(second).size == 2 }
        assertThat(hub.reads(first).single()).isEqualTo("2 Ann TEXT hiking")
        assertThat(b.reads()).contains("3 Ann TEXT fishing")
        assertThat(directory).hasSize(2)
        assertThat(hub.disk.saved.groups.map { it.address }.toSet()).hasSize(2)
    }

    // ---- those who mean harm ----

    @Test fun `a member with an app of their own gets and does no more than the others`() = test {
        val (hub, a) = together("Ann")
        a.type("before")
        until { a.reads().size == 1 && a.reads() == hub.reads() }
        val peer = caller(hub.way())
        until { a.now.present.size == 3 }
        val before = hub.engine.notes.notes.value.single().id
        // Not what is from before they came, though they know what it is called,
        peer.has(bytes(before), 0)
        assertThat(peer.answers()).isEmpty()
        // nor what is somebody else's to burn,
        peer.say(FrameType.NOTE_BURN, bytes(before))
        assertThat(peer.first(FrameType.NOTE_HAVE).count()).isEqualTo(NoteBook.GONE)
        // nor to say for others what only the host may.
        peer.say(GroupFrames.Group("Mine", 1, listOf(GroupFrames.Person(1, "Mal", host = true)), true, true).frame()!!)
        peer.say(GroupFrames.Talking(listOf(2)).frame()!!)
        peer.say(GroupFrames.Out(GroupFrames.Why.ENDED).frame()!!)
        peer.say(GroupFrames.Offer("00".repeat(8), Kind.TEXT, 1, 0, 0, 1, 2, "Ann").frame()!!)
        // Nor another name than the first.
        repeat(50) { peer.say(GroupFrames.Hello("Ann", false).frame()!!) }
        for (type in listOf(FrameType.GROUP_ASK, FrameType.BURNED, FrameType.GROUP_OUT, FrameType.GROUP_HELLO)) for (size in 0..20) peer.say(type, ByteArray(size) { 1 })
        assertThat(peer.answers()).isEmpty()
        assertThat(a.reads()).containsExactly("2 Ann TEXT before")
        assertThat(hub.reads()).containsExactly("2 Ann TEXT before")
        assertThat(a.now.present.map { it.name }).containsExactly("Sam", "Ann", "Mal").inOrder()
        assertThat(a.now.name).isEqualTo("Hiking")
        // What they want no part of is kept for the others.
        a.type("for all")
        val id = peer.offered().id
        peer.say(FrameType.NOTE_BURN, bytes(id))
        until { hub.engine.notes.of(id)!!.owed.isEmpty() }
        assertThat(peer.next().count()).isEqualTo(NoteBook.GONE)
        assertThat(a.texts()).contains("for all")
        // One of their own with the name of Ann's is one more, and theirs.
        peer.text(bytes(before)); assertThat(peer.next().count()).isEqualTo(0)
        peer.content(bytes(before), "mine")
        until { a.reads() == listOf("2 Ann TEXT before", "2 Ann TEXT for all", "3 Mal TEXT mine") }
        assertThat(peer.next().count()).isEqualTo(1)
        // They are told its place, under the name they gave it.
        peer.offered().let { assertThat(it.id to it.author).isEqualTo(before to 3) }
        // To burn that name is to do without Ann's, once more, and costs nobody anything.
        peer.say(FrameType.NOTE_BURN, bytes(before))
        assertThat(peer.next().count()).isEqualTo(NoteBook.GONE)
        peer.answers()
        assertThat(hub.reads()).isEqualTo(a.reads())
        assertThat(hub.reads()).hasSize(3)
        assertThat(hub.phone.logged.none { it.startsWith("Group") }).isTrue()
    }

    @Test fun `somebody in one group cannot reach into another of the same host's, not even with the same number`() = test {
        val (hub, a) = together("Ann")
        val b = hub.lets(Somebody("Bob"))
        b.off()
        a.type("regretted by nobody")
        until { a.reads() == hub.reads() && hub.owed() == listOf(3) }
        val first = hub.group
        val note = hub.engine.notes.notes.value.single().id
        hub.group = hub.hall.start("Fishing", "Sam")!!.id
        val peer = caller(hub.way())
        assertThat(hub.now.present.map { it.number to it.name }).containsExactly(1 to "Sam", 2 to "Mal")
        // Neither to burn it as if it were theirs, nor to have it, nor to say that they do.
        peer.say(FrameType.NOTE_BURN, bytes(note))
        assertThat(peer.next().count()).isEqualTo(NoteBook.GONE)
        peer.has(bytes(note), 0); peer.has(bytes(note), 1)
        assertThat(peer.answers()).isEmpty()
        // And to use its name only makes one of their own.
        peer.text(bytes(note)); assertThat(peer.next().count()).isEqualTo(0)
        peer.content(bytes(note), "fish"); assertThat(peer.next().count()).isEqualTo(1)
        until { hub.reads() == listOf("2 Mal TEXT fish") }
        assertThat(hub.reads(first)).containsExactly("2 Ann TEXT regretted by nobody")
        val back = b.again().on()
        until { back.reads() == a.reads() && a.reads().size == 1 }
    }

    @Test fun `one who begins again and again only ever has one place`() = test {
        val (hub, a) = together("Ann")
        val peer = caller(hub.way())
        repeat(6) { peer.start(it.toLong()); peer.say(FrameType.VOICE, "word".toByteArray()) }
        peer.answers()
        assertThat(hub.talking).containsExactly(3)
        a.speak("ann")
        until { a.engine.notes.notes.value.single().delivered }
        // Another one begun goes behind.
        peer.start(99)
        until { a.voices() == listOf("ann") }
    }

    @Test fun `a member who floods the host's phone gets nothing by it, and the others wait for nothing`() = test {
        val (hub, a, b) = together("Ann", "Bob")
        val peer = caller(hub.way())
        until { b.now.present.size == 4 }
        hub.speak("voice", 500); hub.type("text"); hub.send(100_000); hub.send(100_000, Kind.FILE)
        val ids = List(4) { bytes(peer.offered().id) }
        listOf(a, b).let { all -> until { all.all { it.reads().size == 4 } } }
        val before = hub.engine.underWay()
        val random = Random(4)
        repeat(3_000) { n ->
            val id = ids[n % 4]
            when (random.nextInt(6)) {
                0 -> peer.has(id, 0)
                1 -> peer.has(id, WalkieEngine.NOT_NOW)
                2 -> peer.say(FrameType.NOTE_BURN, id(n.toLong()))
                3 -> peer.text(id(random.nextLong(9)))
                4 -> { peer.start(n.toLong()); peer.say(FrameType.VOICE, ByteArray(9)) }
                else -> peer.say(GroupFrames.Hello("Mal", false).frame()!!)
            }
        }
        val from = System.nanoTime()
        a.type("quick")
        until { "quick" in b.texts() }
        assertThat((System.nanoTime() - from) / 1_000_000).isLessThan(5_000)
        // A place in the queue rings, and each sort of thing has a few in line.
        peer.answers(peer::any)
        assertThat(hub.engine.underWay()).isAtMost(before + 10)
        assertThat(hub.engine.notes.unfinished(hub.disk.saved.links.first { it.number == 4 }.id)).isAtMost(Allowance.MOST_UNFINISHED)
        assertThat(a.phone.net.dials + b.phone.net.dials).isEqualTo(2)
    }

    // ---- with the engine that the app has ----

    @Test fun `with the settings of the app all of it goes round, and no file is larger than it may be`() = test {
        val hub = host(real = true)
        val all = listOf(hub, hub.lets(Somebody("Ann", real = true)), hub.lets(Somebody("Bob", real = true)))
        all.forEach { it.everything() }
        all.alike(15)
        for (one in all.take(2)) {
            assertThat(one.engine.sendFile(one.group, Kind.FILE, ByteArray(GROUP_FILE_MOST + 1), 0, 1, "a")).isFalse()
            one.send(GROUP_FILE_MOST, Kind.FILE)
        }
        all.alike(17)
        assertThat(all.drop(1).map { it.phone.net.dials }).containsExactly(1, 1)
        // Whose app does not look at that is not asked to go on.
        val peer = caller(hub.way())
        fun file(id: Long, size: Int) { peer.say(FrameType.FILE_OFFER, id(id) + ByteBuffer.allocate(21).putInt((size + NoteBook.PIECE - 1) / NoteBook.PIECE).putLong(0).putLong(size.toLong()).put(65).array()) }
        file(1, GROUP_FILE_MOST + NoteBook.PIECE); assertThat(peer.first(FrameType.NOTE_HAVE).count()).isEqualTo(NoteBook.GONE)
        file(2, GROUP_FILE_MOST); assertThat(peer.first(FrameType.NOTE_HAVE).count()).isEqualTo(0)
    }

    @Test fun `with the settings of the app strangers at every door of three groups keep nobody out`() = test {
        val hub = host(real = true)
        val groups = listOf(hub.group) + listOf("Fishing", "Chess").map { hub.hall.start(it, "Sam")!!.id }
        val ways = groups.map { hub.group = it; hub.way() }
        until { ways.all { directory[it.address] != null } }
        // Each of them holds a thread, and that is more than there usually are.
        val strangers = ways.map { way -> List(24) { Socket("127.0.0.1", directory[way.address]!!).also { sockets += it; delay(2) } } }
        fun shownOut(s: Socket) = try { s.soTimeout = 20; s.getInputStream().read() < 0 } catch (_: SocketTimeoutException) { false } catch (_: IOException) { true }
        delay(300)
        assertThat(strangers.map { it.count(::shownOut) }).containsExactly(0, 0, 0)
        val a = Somebody("Ann", real = true).on()
        a.group = a.hall.joinWith(ways[0], "Ann", false)!!
        withTimeout(8_000) { until { a.there } }
        // The one who had been there longest made room.
        assertThat(strangers.map { it.count(::shownOut) }).containsExactly(1, 0, 0).inOrder()
        assertThat(shownOut(strangers[0][0])).isTrue()
    }

    // ---- hosts who mean harm ----

    @Test fun `a host with an app of their own cannot touch what is in another group`() = test {
        val (hub, a) = together("Ann")
        val (mal, bad) = a.hostedByHand()
        val people = listOf(GroupFrames.Person(1, "Mal", host = true), GroupFrames.Person(2, "Ann"))
        fun group(you: Int = 2, who: List<GroupFrames.Person> = people) = GroupFrames.Group("Trap", you, who, true, true).frame()!!
        // Nobody can be in there without being in there, or be the host of it.
        mal.say(group(you = 3)); mal.say(group(you = 1))
        assertThat(mal.answers()).isEmpty()
        assertThat(a.engine.begun(bad)).isFalse()
        assertThat(a.book.records.value.group(bad)!!.waiting).isTrue()
        mal.say(group())
        until { a.engine.begun(bad) }
        mal.say(group(you = 1)); mal.say(group(you = 3, who = people + GroupFrames.Person(3, "X")))
        // Mal is in the other group too, and is quicker to offer what is said there.
        hub.type("real")
        until { a.texts() == listOf("real") }
        val real = hub.engine.notes.notes.value.single().id
        fun offer(id: String, order: Long, author: Int = 1) = GroupFrames.Offer(id, Kind.TEXT, 1, 0, 0, order, author, "Mal").frame()!!
        mal.say(offer(real, 1)); assertThat(mal.next().count()).isEqualTo(0)
        mal.content(bytes(real), "false"); assertThat(mal.next().count()).isEqualTo(1)
        // Also in the other order.
        val next = hub.begin().apply { say("next") }
        val coming = hub.engine.notes.notes.value.first { it.kind == Kind.VOICE }.id
        mal.say(offer(coming, 2)); assertThat(mal.next().count()).isEqualTo(0)
        next.end()
        until { a.voices() == listOf("next") }
        mal.say(FrameType.NOTE_BURN, bytes(real)); mal.say(FrameType.NOTE_BURN, bytes(coming))
        repeat(2) { assertThat(mal.next().count()).isEqualTo(NoteBook.GONE) }
        // By what it is called here neither.
        for (note in a.engine.notes.notes.value) mal.say(FrameType.NOTE_BURN, bytes(note.id))
        mal.say(FrameType.GROUP_TALKING, byteArrayOf(0, 9, 0, 2, 0, 1, 0, 1))
        until { a.hall.now.value[bad]?.talking == listOf(1) }
        listOf(hub, a).alike(2)
        assertThat(a.reads(bad)).isEmpty()
        assertThat(a.talking).isEmpty()
        assertThat(a.book.records.value.group(bad)!!.myNumber).isEqualTo(2)
        assertThat(a.phone.logged.count { it == "Group: makes no sense" }).isEqualTo(4)
        // Somebody's words cannot be put down as one's own: it is said that they are here, and they are not taken in.
        mal.say(offer("ab".repeat(8), 3, author = 2))
        assertThat(generateSequence { mal.next() }.first { it.type == FrameType.NOTE_HAVE && it.body.copyOf(8).contentEquals(bytes("ab".repeat(8))) }.count()).isEqualTo(1)
        assertWithMessage("shown").that(a.reads(bad)).isEmpty()
        // Nor can any other than his own be wiped by him, or ended.
        mal.say(FrameType.BURN)
        until { a.book.records.value.group(bad)!!.state == GroupRecord.State.WIPED && a.book.records.value.link(bad) == null }
        assertThat(a.now.state).isEqualTo(GroupRecord.State.IN)
        hub.type("still")
        until { a.texts() == listOf("real", "still") }
    }

    @Test fun `what a host sends may be cut short anywhere, or be nonsense`() = test {
        val hub = host()
        val a = hub.lets(Somebody("Ann"))
        val (mal, bad) = a.hostedByHand()
        val random = Random(8)
        val offer = GroupFrames.Offer("ab".repeat(8), Kind.FILE, 9, 5, 5, 7, 1, "Mal", size = 9_000, fileName = "a.pdf").frame()!!
        val meant = listOf(trap(), offer, GroupFrames.Talking(listOf(1, 2)).frame()!!)
        // Before both know who is who, and after.
        repeat(2) { turn ->
            for (type in FrameType.entries) if (GroupFrames.permitted(type, fromHost = true) && type !in listOf(FrameType.PING, FrameType.CALL_AGAIN, FrameType.BURN, FrameType.GROUP_OUT)) {
                for (size in 0..60) mal.say(type, random.nextBytes(size))
                repeat(5) { mal.say(type, random.nextBytes(2_000)) }
            }
            for (frame in meant) {
                for (size in 0 until frame.body.size) mal.say(frame.type, frame.body.copyOf(size))
                repeat(200) { mal.say(frame.type, frame.body.copyOf().also { it[random.nextInt(it.size)] = random.nextInt().toByte() }) }
            }
            // Of an ending he says whose, or it is none.
            for (body in listOf(Frame.EMPTY, byteArrayOf(0), byteArrayOf(3, 1), byteArrayOf(-1))) mal.say(FrameType.GROUP_OUT, body)
            mal.answers(mal::any)
            if (turn == 0) { mal.say(trap()); until { a.engine.begun(bad) } }
        }
        // About one of theirs that he has yet to say he has, whatever he says instead.
        assertThat(a.engine.sendFile(bad, Kind.TEXT, "to the trap".toByteArray(), 0, 1)).isTrue()
        val own = mal.first(FrameType.TEXT_OFFER).body.copyOf(8)
        for (size in 8..11) mal.say(FrameType.NOTE_HAVE, own.copyOf(size))
        for (count in listOf(Int.MIN_VALUE, -3)) mal.has(own, count)
        mal.answers(mal::any)
        // The only thing said about it is that something makes no sense, and the line has held.
        assertThat(a.phone.logged.filter { it.startsWith("Group") || it.startsWith("Call lost") }.toSet() - "Group: makes no sense").isEmpty()
        assertThat(a.phone.net.dials).isEqualTo(2)
        assertThat(a.engine.contacts.value.all { it.status == LinkStatus.CONNECTED }).isTrue()
        a.type("elsewhere")
        listOf(hub, a).alike(1)
    }

    @Test fun `a host who floods makes nobody's phone keep more and more`() = test {
        val hub = host()
        val a = hub.lets(Somebody("Ann", askAgainMs = 300))
        val (mal, bad) = a.hostedByHand()
        mal.say(trap())
        until { a.engine.begun(bad) }
        val before = a.engine.underWay()
        repeat(2_000) { mal.say(GroupFrames.Talking(if (it % 3 == 0) emptyList() else listOf(1)).frame()!!) }
        mal.answers(mal::any)
        assertThat(a.engine.underWay()).isAtMost(before + 1)
        mal.say(GroupFrames.Talking(listOf(1)).frame()!!)
        until { a.hall.now.value[bad]?.talking == listOf(1) }
        assertThat(a.engine.sendFile(bad, Kind.TEXT, "text".toByteArray(), 0, 1)).isTrue()
        val own = mal.first(FrameType.TEXT_OFFER).body.copyOf(8)
        repeat(1_000) { mal.has(own, WalkieEngine.NOT_NOW) }
        assertThat(mal.answers(mal::any)).isEmpty()
        assertThat(a.engine.underWay()).isAtMost(before + 2)
        delay(500)
        assertThat(mal.answers(mal::any).map { it.type }).containsExactly(FrameType.TEXT_OFFER)
        a.type("elsewhere")
        listOf(hub, a).alike(1)
    }
}
