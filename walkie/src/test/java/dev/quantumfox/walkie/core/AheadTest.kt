package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.delay
import org.junit.Test
import java.net.InetAddress
import java.net.ServerSocket
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.random.Random

/** What a host passes on while it is still being said, up to where it is a note. The host is by hand, for none says so yet. What is heard of it is in [GroupVoicesTest]. */
class AheadTest : GroupPhonesTest() {

    private inner class Host(val ann: Somebody) {
        private val way = Invite(Base32.encode(Random(5).nextBytes(35)) + ".onion", Random(6).nextBytes(32), ann.phone.clock + HOUR)
        private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1")).also { sockets += it }
        private var key = way.secret
        lateinit var line: Peer
        /** How it greeted on this line. */
        lateinit var hello: ByteArray

        suspend fun begin() = apply {
            directory[way.address] = server.localPort
            ann.on()
            ann.group = ann.hall.joinWith(way, ann.name, false)!!
            answer()
        }
        /** One more line, or the first. */
        suspend fun answer() {
            val s = server.accept().apply { soTimeout = 10_000 }
            val (session, _) = Handshake.answer(s.getInputStream(), s.getOutputStream(), listOf(Handshake.Key(key, onlyHybrid = true)))
            // It changes only when they first meet.
            if (key === way.secret) key = session.channelKey
            line = Peer(s, session).also { sockets += it }
            hello = line.next().also { assertThat(it.type).isEqualTo(FrameType.GROUP_HELLO) }.body
            is_()
            until { ann.there }
        }
        fun is_(vararg people: Int = intArrayOf(1, 2, 3)) =
            line.say(GroupFrames.Group("Hiking", 2, people.map { GroupFrames.Person(it, listOf("Mal", "Ann", "Bob")[it - 1], host = it == 1) }, mayAsk = true, queue = true).frame()!!)

        fun live(what: GroupFrames.Live) = line.say(what.frame()!!)
        fun begun(n: Long, author: Int = 3, kind: Kind = Kind.VOICE, format: Int = if (kind == Kind.VIDEO) 1 else 0) = live(GroupFrames.Live.Begun(wire(n), kind, Quality.STANDARD, author, format.toByte()))
        fun pieces(n: Long, numbers: IntRange, ask: Boolean = false) = live(GroupFrames.Live.Pieces(wire(n), numbers.first, some(numbers), ask))
        fun whole(n: Long, total: Int) = live(GroupFrames.Live.Whole(wire(n), total))
        fun offer(n: Long, total: Int, kind: Kind = Kind.VOICE, order: Long = n) =
            line.say(GroupFrames.Offer(wire(n), kind, total, 5, 5, order, 3, "Bob", lengthMs = if (kind == Kind.VIDEO) 5_000 else 0).frame()!!)
        /** What is said back: of the notes how many are here, and of what comes ahead the same with a star. */
        fun says() = line.answers(line::any).mapNotNull { frame ->
            when (frame.type) {
                FrameType.NOTE_HAVE -> "${frame.count()}"
                FrameType.GROUP_LIVE -> "*${(GroupFrames.Live.of(frame.body) as GroupFrames.Live.Have).count}"
                else -> null
            }
        }
        /** How many are held ahead of that one, or null if none of it is wanted. */
        fun asks(n: Long): Int? { pieces(n, 5_000..5_000, ask = true); return says().singleOrNull()?.removePrefix("*")?.toInt() }
        /** Offers it, and answers with how much is here already. */
        fun offers(n: Long, total: Int, kind: Kind = Kind.VOICE): String { offer(n, total, kind); return says().single() }
        fun rest(n: Long, numbers: IntRange): String { line.part(n, numbers.first, some(numbers)); return says().single() }
    }
    private fun wire(n: Long) = "%016x".format(n)
    private fun some(numbers: IntRange) = numbers.map { "word $it".toByteArray() }
    private fun Somebody.of(n: Long) = engine.notes.of(hereId(group, wire(n)))
    private fun Somebody.words(n: Long) = engine.notes.audio(hereId(group, wire(n))).map { String(it) }
    private fun words(numbers: IntRange) = some(numbers).map { String(it) }

    private suspend fun ann(notes: MemoryNotes = MemoryNotes()) = Host(Somebody("Ann", notes = notes)).begin()

    // ---- what is held ----

    @Test fun `what came ahead is the beginning of the note, and only the rest is sent`() = test {
        val host = ann(); val ann = host.ann
        host.begun(7); host.pieces(7, 0..9); host.pieces(7, 10..14)
        // Of speech nothing is answered, and there is no trace of it among the notes or on the disk.
        assertThat(host.says()).isEmpty()
        assertThat(ann.engine.notes.notes.value).isEmpty()
        assertThat(ann.notes.about).isEmpty(); assertThat(ann.notes.sound).isEmpty()
        assertThat(host.offers(7, 20)).isEqualTo("15")
        assertThat(host.rest(7, 15..19)).isEqualTo("20")
        assertThat(ann.words(7)).isEqualTo(words(0..19))
        assertThat(ann.engine.notes.notes.value).hasSize(1)
        assertThat(ann.of(7)!!.let { it.whole && it.author == 3 && it.from == "Bob" && it.seq == 7L }).isTrue()
        assertThat(ann.voiced.map { it.first.id }).containsExactly(ann.of(7)!!.id)
        // It is a note now, so nothing of it is held any more, nor taken once again.
        host.begun(7); host.pieces(7, 0..4)
        assertThat(host.asks(7)).isNull()
        assertThat(host.offers(7, 20)).isEqualTo("20")
        assertThat(ann.voiced).hasSize(1)
    }

    @Test fun `all of it came ahead, and the first answer to its offer says so`() = test {
        val host = ann(); val ann = host.ann
        for ((n, kind) in listOf(1L to Kind.VOICE, 2L to Kind.VIDEO)) {
            host.begun(n, kind = kind); host.pieces(n, 0..29); host.whole(n, 30)
            assertThat(host.offers(n, 30, kind)).isEqualTo("30")
            assertThat(ann.words(n)).isEqualTo(words(0..29))
            assertThat(ann.of(n)!!.kind).isEqualTo(kind)
        }
        assertThat(ann.of(2)!!.videoMs).isEqualTo(5_000)
        assertThat(ann.voiced).hasSize(2)
        // It is on the disk like any other.
        assertThat(ann.notes.sound.values.map { it.size }).containsExactly(30, 30)
    }

    @Test fun `with some missing nothing more is taken, and asked it says how many there are`() = test {
        val host = ann()
        host.begun(1); host.pieces(1, 0..4); host.pieces(1, 8..12); host.pieces(1, 3..9)
        host.pieces(1, 13..13, ask = true)
        assertThat(host.says()).containsExactly("*5")
        host.pieces(1, 5..6, ask = true)
        assertThat(host.says()).containsExactly("*7")
        host.whole(1, 14)
        assertThat(host.offers(1, 14)).isEqualTo("7")
        assertThat(host.rest(1, 7..13)).isEqualTo("14")
        assertThat(host.ann.words(1)).isEqualTo(words(0..13))
    }

    @Test fun `little is held, and not for long`() = test {
        val host = ann(); val ann = host.ann
        host.begun(1)
        for (at in 0 until 1_300 step 100) host.pieces(1, at until at + 100)
        assertThat(host.asks(1)).isEqualTo(NoteBook.MOST)
        // The first goes when a third begins.
        host.begun(2); host.pieces(2, 0..4)
        host.begun(3); host.pieces(3, 0..5)
        assertThat(listOf(1L, 2L, 3L).map(host::asks)).isEqualTo(listOf(null, 5, 6))
        // Only the last still comes in.
        host.pieces(2, 5..9)
        assertThat(host.asks(2)).isEqualTo(5)
        ann.phone.ahead += 5 * 60_000L
        assertThat(listOf(2L, 3L).map(host::asks)).isEqualTo(listOf(null, null))
        assertThat(host.offers(3, 10)).isEqualTo("0")
        assertThat(host.rest(3, 0..9)).isEqualTo("10")
    }

    @Test fun `only from somebody else who is there, and only what can be played as it comes`() = test {
        val host = ann(); val ann = host.ann
        // Nobody by that number, and this phone's own.
        host.begun(1, author = 9); host.pieces(1, 0..4)
        host.begun(2, author = 2); host.pieces(2, 0..4)
        host.begun(3, kind = Kind.VIDEO, format = 2); host.pieces(3, 0..4)
        // Nothing was said of it.
        host.pieces(4, 0..4)
        host.begun(5); host.pieces(5, 0..4)
        host.begun(6, author = 1); host.pieces(6, 0..4)
        assertThat((1L..6L).map(host::asks)).isEqualTo(listOf(null, null, null, null, 5, 5))
        host.is_(1, 2)
        until { ann.now.present.size == 2 }
        host.begun(7); host.pieces(7, 0..4)
        assertThat(host.asks(7)).isNull()
        assertThat(host.offers(7, 5)).isEqualTo("0")
    }

    @Test fun `an offer that comes too early, is for less, or for something else`() = test {
        val host = ann(); val ann = host.ann
        // Before its end was said.
        host.begun(1); host.pieces(1, 0..9)
        assertThat(host.offers(1, 20)).isEqualTo("10")
        host.pieces(1, 10..14); host.whole(1, 20)
        assertThat(host.says()).isEmpty()
        assertThat(host.rest(1, 10..19)).isEqualTo("20")
        assertThat(ann.words(1)).isEqualTo(words(0..19))
        // Of fewer than are held.
        host.begun(2); host.pieces(2, 0..19)
        assertThat(host.offers(2, 12)).isEqualTo("12")
        assertThat(ann.words(2)).isEqualTo(words(0..11))
        // As a video, and with a length that none can have.
        host.begun(3); host.pieces(3, 0..9)
        assertThat(host.offers(3, 10, Kind.VIDEO)).isEqualTo("0")
        assertThat(host.asks(3)).isNull()
        host.begun(4); host.pieces(4, 0..9)
        assertThat(host.offers(4, 5_000)).isEqualTo("-1")
        assertThat(ann.of(4)).isNull()
        assertThat(ann.voiced).hasSize(2)
    }

    @Test fun `it outlives the line, whether it goes on or is offered on the next`() = test {
        val host = ann()
        host.begun(1); host.pieces(1, 0..4)
        host.says()
        host.line.close(); until { !host.ann.there }
        host.answer()
        host.pieces(1, 5..9)
        assertThat(host.asks(1)).isEqualTo(10)
        host.line.close(); until { !host.ann.there }
        host.answer()
        assertThat(host.offers(1, 15)).isEqualTo("10")
        assertThat(host.rest(1, 10..14)).isEqualTo("15")
        assertThat(host.ann.words(1)).isEqualTo(words(0..14))
        assertThat(host.ann.voiced).hasSize(1)
    }

    @Test fun `a phone that has moved lets it come to its end before it makes a new line`() = test {
        val host = ann(); val ann = host.ann
        fun moved() = "Moved, making a new line" in ann.phone.logged
        host.begun(1); host.pieces(1, 0..4)
        host.line.say(FrameType.CALL_AGAIN); host.says()
        delay(300)
        assertThat(moved()).isFalse()
        host.pieces(1, 5..9); host.whole(1, 10)
        until { moved() }
        host.answer()
        assertThat(host.offers(1, 10)).isEqualTo("10")
    }

    @Test fun `one that broke off with the line is over at once, and what was heard of it goes on with the note`() = test {
        val host = ann(); val ann = host.ann
        val out = Speaker(); val voices = ann.listens(out)
        host.begun(1); host.pieces(1, 0..39)
        host.says(); voices.look()
        assertThat(out.ended).isNull()
        host.line.close(); until { !ann.there }
        // The loudspeaker hears so at once, and not after having waited for more.
        until { out.ended == false }
        out.idle = true
        voices.over(voices.playing.value!!.id, whole = true, audible = true)
        host.answer()
        assertThat(host.offers(1, 50)).isEqualTo("40")
        assertThat(host.rest(1, 40..49)).isEqualTo("50")
        until { voices.look(); out.ended == true }
        assertThat(out.got).isEqualTo(words(23..49))
    }

    @Test fun `only what comes over the line there is now is let finish before a new one`() {
        val ahead = Ahead { 0 }
        assertThat(ahead.comes).isFalse()
        ahead.begin("1", Kind.VOICE); ahead.more("1", 0, some(0..4))
        assertThat(ahead.comes).isTrue()
        ahead.lineLost()
        assertThat(ahead.comes).isFalse()
        // It is held all the same, and may go on.
        assertThat(ahead.of("1")!!.pieces).hasSize(5)
        assertThat(ahead.more("1", 5, some(5..9))).hasSize(5)
        assertThat(ahead.comes).isTrue()
        ahead.shut("1")
        assertThat(ahead.comes).isFalse()
    }

    @Test fun `with only its rest to come by the note it is over as well when the line goes`() = test {
        val host = ann(); val ann = host.ann
        val out = Speaker(); val voices = ann.listens(out)
        host.begun(1); host.pieces(1, 0..9); host.whole(1, 30)
        host.says(); voices.look()
        assertThat(host.offers(1, 30)).isEqualTo("10")
        assertThat(host.rest(1, 10..19)).isEqualTo("20")
        assertThat(out.ended).isNull()
        host.line.close()
        until { out.ended == false }
        assertThat(out.got).isEqualTo(words(0..19))
    }

    @Test fun `a full phone takes nothing ahead, and one that cannot save it now has it for the next offer`() = test {
        val host = ann(); val ann = host.ann
        ann.notes.room = false
        host.begun(1); host.pieces(1, 0..4)
        assertThat(host.asks(1)).isNull()
        assertThat(host.offers(1, 5)).isEqualTo("${WalkieEngine.NOT_NOW}")
        ann.notes.room = true
        host.begun(2); host.pieces(2, 0..9); host.whole(2, 10)
        host.says()
        ann.notes.full = true
        assertThat(host.offers(2, 10)).isEqualTo("${WalkieEngine.NOT_NOW}")
        assertThat(ann.voiced).isEmpty()
        assertThat(host.asks(2)).isEqualTo(10)
        ann.notes.full = false
        assertThat(host.offers(2, 10)).isEqualTo("10")
        assertThat(ann.voiced).hasSize(1)
        assertThat(ann.notes.sound.getValue(ann.of(2)!!.id)).hasSize(10)
    }

    @Test fun `each counts once against what a host may send, ahead or not`() = test {
        val host = ann(); val ann = host.ann
        // More than half of what is taken in a minute.
        for (n in 1L..150) { host.begun(n); host.pieces(n, 0..4); host.whole(n, 5); host.offer(n, 5) }
        assertThat(host.says()).isEqualTo(List(150) { "5" })
        for (n in 151L..200) host.begun(n)
        host.pieces(200, 0..4)
        assertThat(host.asks(200)).isEqualTo(5)
        host.begun(201); host.pieces(201, 0..4)
        assertThat(host.asks(201)).isNull()
        assertThat(ann.engine.notes.notes.value).hasSize(150)
    }

    @Test fun `nothing is left of what was burned, nor once the group is over`() = test {
        val host = ann(); val ann = host.ann
        host.begun(1); host.pieces(1, 0..4)
        host.live(GroupFrames.Live.Gone(wire(1)))
        assertThat(host.asks(1)).isNull()
        host.begun(2); host.pieces(2, 0..4)
        host.line.say(FrameType.NOTE_BURN, id(2)); host.says()
        assertThat(host.asks(2)).isNull()
        host.begun(3); host.pieces(3, 0..4); host.live(GroupFrames.Live.Cut(wire(3)))
        host.pieces(3, 5..9)
        assertThat(host.asks(3)).isEqualTo(5)
        host.line.say(GroupFrames.Out(GroupFrames.Why.REMOVED).frame()!!)
        until { ann.now.state != GroupRecord.State.IN }
        assertThat(ann.engine.notes.notes.value).isEmpty()
    }

    // ---- what it comes to in the loudspeaker ----

    @Test fun `it is heard while it is said, and whoever falls behind does not notice which way the rest came`() = test {
        val host = ann(); val ann = host.ann
        val out = Speaker(); val voices = ann.listens(out)
        host.begun(1); host.pieces(1, 0..4)
        host.says(); voices.look()
        assertThat(voices.playing.value!!.let { listOf(it.contactId, it.author, it.from) }).isEqualTo(listOf(ann.group, 3, "Bob"))
        host.pieces(1, 5..7)
        host.says()
        assertThat(out.got).isEqualTo(words(0..7))
        // The line could not take the next ones, so all that is left comes with the note.
        host.pieces(1, 11..13); host.whole(1, 20)
        host.says()
        assertThat(out.ended).isNull()
        assertThat(host.offers(1, 20)).isEqualTo("8")
        assertThat(host.rest(1, 8..13)).isEqualTo("14")
        assertThat(out.got).isEqualTo(words(0..13))
        assertThat(out.ended).isNull()
        assertThat(host.rest(1, 14..19)).isEqualTo("20")
        until { out.ended == true }
        assertThat(out.got).isEqualTo(words(0..19))
        out.idle = true
        voices.over(ann.of(1)!!.id, whole = true, audible = true)
        assertThat(ann.of(1)!!.heard).isTrue()
        // The next one is over before its note is here.
        host.begun(2, author = 1); host.pieces(2, 0..9)
        host.says(); voices.look()
        host.whole(2, 10); host.says()
        assertThat(out.ended).isTrue()
        out.idle = true
        voices.over(hereId(ann.group, wire(2)), whole = true, audible = true)
        assertThat(host.offers(2, 10)).isEqualTo("10")
        until { ann.of(2)!!.heard }
        voices.look()
        assertThat(voices.playing.value).isNull()
        // The end of this one got lost, and then somebody else begins.
        host.begun(3); host.pieces(3, 0..9); host.says(); voices.look()
        host.begun(4); host.says()
        assertThat(out.ended).isFalse()
        host.live(GroupFrames.Live.Gone(wire(3))); host.says()
        assertThat(voices.playing.value).isNull()
    }

    @Test fun `as something else than was said it is not played on`() = test {
        val host = ann(); val ann = host.ann
        val out = Speaker(); val voices = ann.listens(out)
        host.begun(1); host.pieces(1, 0..9); host.says(); voices.look()
        assertThat(voices.playing.value).isNotNull()
        host.offers(1, 10, Kind.VIDEO)
        assertThat(voices.playing.value).isNull()
        assertThat(out.got).isEqualTo(words(0..9))
    }

    // ---- who can do it ----

    @Test fun `a member says that it can, whatever is chosen, and hears from the host whether it does`() = test {
        val host = ann(); val ann = host.ann
        assertThat(GroupFrames.Hello.of(host.hello)).isEqualTo(GroupFrames.Hello("Ann", incognito = false, hearsLive = true))
        assertThat(ann.engine.passesOn(ann.group)).isFalse()
        // As every host before this.
        host.line.say(FrameType.CAN, byteArrayOf(1)); host.says()
        assertThat(ann.engine.takesLive(ann.group)).isTrue()
        assertThat(ann.engine.passesOn(ann.group)).isFalse()
        host.line.say(FrameType.CAN, byteArrayOf(5)); host.says()
        assertThat(ann.engine.takesLive(ann.group) && ann.engine.passesOn(ann.group)).isTrue()
        ann.book.mute(ann.group, true)
        host.line.close(); until { !ann.there }
        host.answer()
        assertThat(GroupFrames.Hello.of(host.hello)!!.hearsLive).isTrue()
        assertThat(ann.engine.passesOn(ann.group)).isFalse()
    }

    @Test fun `a host knows of each on every line whether they can, and an older one hears nothing new`() = test {
        val hub = host()
        val bob = hub.lets(Somebody("Bob"))
        val way = hub.way()
        val old = caller(way, hello = null)
        old.say(GroupFrames.Hello("Old", incognito = false).frame()!!)
        val can = old.any()
        // The first bit, which is all it reads, is as it was.
        assertThat(can.type to (can.body.single().toInt() and 1)).isEqualTo(FrameType.CAN to 1)
        fun link(number: Int) = hub.disk.saved.links.single { it.number == number }.id
        until { hub.engine.begun(link(3)) }
        assertThat(hub.engine.hearsLive(link(2))).isTrue()
        assertThat(hub.engine.hearsLive(link(3))).isFalse()
        // From a member it means nothing, neither from this one nor from one that could.
        old.say(GroupFrames.Live.Begun(wire(1), Kind.VOICE, Quality.STANDARD, 1).frame()!!); old.say(GroupFrames.Live.Have(wire(1), 3).frame()!!)
        bob.speak("hello")
        until { hub.voices() == listOf("hello") }
        val heard = ArrayList<FrameType>()
        old.hears = { heard += it.type }
        assertThat(old.offered().authorName).isEqualTo("Bob")
        assertThat(heard).doesNotContain(FrameType.GROUP_LIVE)
        assertThat(hub.engine.notes.notes.value).hasSize(1)
    }
}
