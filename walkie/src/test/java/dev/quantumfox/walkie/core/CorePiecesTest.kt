package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.util.concurrent.CompletableFuture
import kotlin.random.Random

class CorePiecesTest {

    private val address = Base32.encode(Random(1).nextBytes(35)) + ".onion"
    private val invite = Invite(address, Random(2).nextBytes(32), 1_800_000_000_000)

    @Test fun `an invite survives being sent in a sentence`() {
        val back = Invite.parse("Talk to me: ${invite.encode()} (works once)")!!
        assertThat(back.address).isEqualTo(address)
        assertThat(back.secret).isEqualTo(invite.secret)
        assertThat(back.expiresAtMs).isEqualTo(invite.expiresAtMs)
        assertThat(address).hasLength(62)
    }

    @Test fun `an invite with one letter wrong or missing is turned down`() {
        val text = invite.encode()
        assertThat(Invite.parse(text.dropLast(3))).isNull()
        val i = Invite.PREFIX.length + 20
        assertThat(Invite.parse(text.replaceRange(i, i + 1, if (text[i] == 'A') "B" else "A"))).isNull()
        assertThat(Invite.parse("hello")).isNull()
    }

    @Test fun `an invite says whether its maker does post-quantum`() {
        val old = Invite(address, invite.secret, invite.expiresAtMs, hybrid = false).encode()
        assertThat(invite.encode()).isEqualTo("$old.2")
        assertThat(Invite.parse("Join: ${invite.encode()}. Bye")!!.hybrid).isTrue()
        assertThat(Invite.parse("Join: $old. Bye")!!.hybrid).isFalse()
    }

    // ---- handshake ----

    private fun meet(callerSecret: ByteArray, hostSecret: ByteArray, hybrid: Boolean = true, onlyHybrid: Boolean = false): Pair<Result<Session>, Result<Session>> {
        val toHost = PipedOutputStream(); val hostIn = PipedInputStream(toHost, 4096)
        val toCaller = PipedOutputStream(); val callerIn = PipedInputStream(toCaller, 4096)
        val host = CompletableFuture.supplyAsync {
            runCatching { Handshake.answer(hostIn, toCaller, hostSecret, onlyHybrid) }.also { toCaller.close() }
        }
        val caller = runCatching { Handshake.call(callerIn, toHost, callerSecret, hybrid) }
        toHost.close()
        return caller to host.get()
    }

    @Test fun `both ends come away with matching keys and the same code`() {
        val (c, h) = meet(invite.secret, invite.secret)
        val caller = c.getOrThrow(); val host = h.getOrThrow()
        assertThat(caller.sendKey).isEqualTo(host.receiveKey)
        assertThat(caller.receiveKey).isEqualTo(host.sendKey)
        assertThat(caller.channelKey).isEqualTo(host.channelKey)
        assertThat(caller.code).isEqualTo(host.code)
        assertThat(caller.code).hasLength(20)
        assertThat(caller.sendKey).isNotEqualTo(caller.receiveKey)
        assertThat(caller.channelKey).isNotEqualTo(invite.secret)
    }

    @Test fun `the old way still works unless the host knows better`() {
        val (c, h) = meet(invite.secret, invite.secret, hybrid = false)
        assertThat(c.getOrThrow().channelKey).isEqualTo(h.getOrThrow().channelKey)
        assertThat(c.getOrThrow().hybrid || h.getOrThrow().hybrid).isFalse()
        val (c2, h2) = meet(invite.secret, invite.secret, hybrid = false, onlyHybrid = true)
        assertThat(c2.exceptionOrNull()).isInstanceOf(RefusedException::class.java)
        assertThat(h2.exceptionOrNull()).isInstanceOf(RefusedException::class.java)
        val (c3, h3) = meet(invite.secret, invite.secret, onlyHybrid = true)
        assertThat(c3.getOrThrow().hybrid && h3.getOrThrow().hybrid).isTrue()
    }

    /** Every byte of the ML-KEM part counts: change one and neither end goes on. */
    @Test fun `a meddled post-quantum part is noticed`() {
        for (at in listOf(65, 700, 65 + MlKem.PUBLIC - 1)) assertThat(meddled(toCaller = at)).isFalse()
        for (at in listOf(0, 500, MlKem.SEALED - 1)) assertThat(meddled(fromCaller = 101 + at)).isFalse()
        assertThat(meddled()).isTrue()
    }

    /** Whether the host was satisfied, with one byte changed on its way. */
    private fun meddled(toCaller: Int = -1, fromCaller: Int = -1): Boolean {
        class Meddler(val to: java.io.OutputStream, val at: Int) : java.io.OutputStream() {
            var n = 0
            override fun write(b: Int) { to.write(if (n++ == at) b xor 1 else b) }
            override fun flush() = to.flush()
            override fun close() = to.close()
        }
        val toHost = PipedOutputStream(); val hostIn = PipedInputStream(toHost, 4096)
        val back = PipedOutputStream(); val callerIn = PipedInputStream(back, 4096)
        val host = CompletableFuture.supplyAsync {
            runCatching { Handshake.answer(hostIn, Meddler(back, toCaller), invite.secret) }.also { back.close() }
        }
        runCatching { Handshake.call(callerIn, Meddler(toHost, fromCaller), invite.secret) }
        toHost.close()
        return host.get().isSuccess
    }

    @Test fun `every meeting makes new keys`() {
        val a = meet(invite.secret, invite.secret).first.getOrThrow()
        val b = meet(invite.secret, invite.secret).first.getOrThrow()
        assertThat(a.sendKey).isNotEqualTo(b.sendKey)
    }

    @Test fun `the wrong secret gets silence`() {
        val (c, h) = meet(ByteArray(32), invite.secret)
        assertThat(c.exceptionOrNull()).isInstanceOf(RefusedException::class.java)
        assertThat(h.exceptionOrNull()).isInstanceOf(RefusedException::class.java)
    }

    /** The caller and a host with several [keys], who also says which it was and what it was told of that before the end. */
    private fun meetOneOf(callerSecret: ByteArray, keys: List<Handshake.Key>, hybrid: Boolean = true): Triple<Result<Session>, Result<Pair<Session, Int>>, Int?> {
        val toHost = PipedOutputStream(); val hostIn = PipedInputStream(toHost, 4096)
        val toCaller = PipedOutputStream(); val callerIn = PipedInputStream(toCaller, 4096)
        var proven: Int? = null
        val host = CompletableFuture.supplyAsync {
            runCatching { Handshake.answer(hostIn, toCaller, keys) { proven = it } }.also { toCaller.close() }
        }
        val caller = runCatching { Handshake.call(callerIn, toHost, callerSecret, hybrid) }
        toHost.close()
        return Triple(caller, host.get(), proven)
    }

    private val ten = List(10) { Handshake.Key(Random(it + 10).nextBytes(32), onlyHybrid = it % 2 == 0) }

    @Test fun `the right key is found among ten`() {
        for (n in ten.indices) {
            val (c, h, proven) = meetOneOf(ten[n].secret, ten)
            val (session, which) = h.getOrThrow()
            assertThat(which).isEqualTo(n)
            assertThat(session.channelKey).isEqualTo(c.getOrThrow().channelKey)
            assertThat(session.code).isEqualTo(c.getOrThrow().code)
            assertThat(proven).isEqualTo(n)
        }
    }

    @Test fun `a secret that is none of ten gets silence, and so does any where there are none`() {
        for (keys in listOf(ten, emptyList())) {
            val (c, h, proven) = meetOneOf(invite.secret, keys)
            assertThat(c.exceptionOrNull()).isInstanceOf(RefusedException::class.java)
            assertThat(h.exceptionOrNull()).isInstanceOf(RefusedException::class.java)
            assertThat(proven).isNull()
        }
    }

    @Test fun `of ten keys only those that may still be used the old way are`() {
        for (n in ten.indices) {
            val (c, h, proven) = meetOneOf(ten[n].secret, ten, hybrid = false)
            assertThat(proven).isEqualTo(if (ten[n].onlyHybrid) null else n)
            if (ten[n].onlyHybrid) {
                assertThat(c.exceptionOrNull()).isInstanceOf(RefusedException::class.java)
                assertThat(h.exceptionOrNull()).isInstanceOf(RefusedException::class.java)
            } else {
                assertThat(h.getOrThrow().second).isEqualTo(n)
                assertThat(h.getOrThrow().first.hybrid || c.getOrThrow().hybrid).isFalse()
            }
        }
    }

    // ---- frames ----

    @Test fun `frames that are altered, repeated or out of order do not open`() {
        val key = ByteArray(32) { 7 }
        fun sealed(vararg frames: Frame) = ByteArrayOutputStream().also { o ->
            val w = FrameWriter(o, key); frames.forEach(w::write)
        }.toByteArray()
        val one = sealed(Frame(FrameType.VOICE, byteArrayOf(1, 2, 3)))
        val good = FrameReader(ByteArrayInputStream(one), key).read()!!
        assertThat(good.type).isEqualTo(FrameType.VOICE)
        assertThat(good.body).isEqualTo(byteArrayOf(1, 2, 3))

        val altered = one.clone().also { it[5] = (it[5] + 1).toByte() }
        assertThrows(IOException::class.java) { FrameReader(ByteArrayInputStream(altered), key).read() }

        val twice = FrameReader(ByteArrayInputStream(one + one), key)
        twice.read()
        assertThrows(IOException::class.java) { twice.read() }

        val two = sealed(Frame(FrameType.VOICE, byteArrayOf(1, 2, 3)), Frame(FrameType.PING))
        assertThrows(IOException::class.java) {
            FrameReader(ByteArrayInputStream(two.copyOfRange(one.size, two.size)), key).read()
        }
    }

    // ---- waiting ----

    @Test fun `each failure waits longer, up to a limit, until it is reset`() {
        val backoff = Backoff(random = Random(3))
        val waits = List(12) { backoff.next() }
        assertThat(waits.take(6)).isInStrictOrder()
        assertThat(waits.max()).isAtMost(138_000)
        assertThat(waits.last()).isAtLeast(102_000)
        backoff.reset()
        assertThat(backoff.next()).isLessThan(2_400)
    }

    // ---- playing ----

    private val p = byteArrayOf(1)

    @Test fun `speech waits for a little in hand, then for more if it runs dry`() {
        val out = Playout(startWith = 3, resumeWith = 2)
        out.start("a", 0)
        out.packet("a", p, 0); out.packet("a", p, 0)
        assertThat(out.next(0)).isEqualTo(Playout.Next.Wait)
        out.packet("a", p, 0)
        repeat(3) { assertThat(out.next(0)).isInstanceOf(Playout.Next.Play::class.java) }
        assertThat(out.next(0)).isEqualTo(Playout.Next.Wait)
        out.packet("a", p, 0)
        assertThat(out.next(0)).isEqualTo(Playout.Next.Wait)
        out.packet("a", p, 0)
        assertThat(out.next(0)).isInstanceOf(Playout.Next.Play::class.java)
    }

    @Test fun `a short word is played once it has ended`() {
        val out = Playout()
        out.start("a", 0); out.packet("a", p, 0); out.end("a")
        assertThat(out.next(0)).isInstanceOf(Playout.Next.Play::class.java)
        assertThat(out.next(0)).isInstanceOf(Playout.Next.Finished::class.java)
        assertThat(out.next(0)).isEqualTo(Playout.Next.Idle)
    }

    @Test fun `two people at once are heard one after the other`() {
        val out = Playout(startWith = 1)
        out.start("a", 0); out.packet("a", p, 0)
        out.start("b", 0); out.packet("b", p, 0); out.packet("a", p, 0)
        out.end("b"); out.end("a")
        val order = generateSequence { out.next(0).takeIf { it != Playout.Next.Idle } }
            .filterIsInstance<Playout.Next.Play>().map { it.contactId }.toList()
        assertThat(order).containsExactly("a", "a", "b").inOrder()
    }

    @Test fun `a talk that never finishes does not block the next for ever`() {
        val out = Playout(startWith = 3, giveUpAfterMs = 1000)
        out.start("a", 0); out.packet("a", p, 0)
        out.start("b", 0); out.packet("b", p, 0); out.end("b")
        assertThat(out.next(500)).isEqualTo(Playout.Next.Wait)
        assertThat((out.next(1500) as Playout.Next.Play).contactId).isEqualTo("a")
        assertThat(out.next(1500)).isInstanceOf(Playout.Next.Finished::class.java)
        assertThat((out.next(1500) as Playout.Next.Play).contactId).isEqualTo("b")
    }

    @Test fun `silencing gives back the notes that were not heard, and leaves the others`() {
        val out = Playout(startWith = 1)
        out.start("a", 0, "note-a"); repeat(3) { out.packet("a", p, 0) }
        out.start("b", 0, "note-b"); out.packet("b", p, 0); out.end("b")
        assertThat(out.next(0)).isInstanceOf(Playout.Next.Play::class.java)
        assertThat(out.hush("a")).containsExactly("note-a")
        out.packet("a", p, 0) // the rest of what was silenced stays silent
        assertThat((out.next(0) as Playout.Next.Play).contactId).isEqualTo("b")
        out.start("a", 0, "next"); out.packet("a", p, 0)
        assertThat(out.hush(null)).containsExactly("note-b", "next")
        assertThat(out.next(0)).isEqualTo(Playout.Next.Idle)
        assertThat(out.waiting).isEqualTo(0)
    }

    @Test fun `silencing all but one leaves that one`() {
        val out = Playout(startWith = 1)
        for (who in listOf("a", "b", "c")) { out.start(who, 0, "note-$who"); out.packet(who, p, 0); out.end(who) }
        assertThat(out.hushOthers("b")).containsExactly("note-a", "note-c")
        assertThat((out.next(0) as Playout.Next.Play).contactId).isEqualTo("b")
        assertThat(out.hushOthers(null)).containsExactly("note-b")
    }

    @Test fun `with everybody muted only an open talk window is heard`() {
        fun heard(person: Boolean = false, all: Boolean = false, window: Boolean = false, app: Boolean = false, silent: Boolean = false) =
            heardAloud(person, all, window, app, silent)
        assertThat(heard(all = true, app = true)).isFalse()
        assertThat(heard(all = true)).isFalse()
        assertThat(heard(all = true, app = true, window = true)).isTrue()
        assertThat(heard(all = true, app = true, window = true, person = true)).isFalse()
        assertThat(heard()).isTrue()
        assertThat(heard(silent = true)).isFalse()
        assertThat(heard(silent = true, app = true)).isTrue()
        assertThat(heard(person = true, app = true, window = true)).isFalse()
    }

    @Test fun `a video is watched as it is recorded only with their talk window open and nothing in the way`() {
        fun watched(on: Boolean = true, muted: Boolean = false, window: Boolean = true, photo: Boolean = false, mic: Boolean = false, call: Boolean = false, other: Boolean = false) =
            watchLive(on, muted, window, photo, mic, call, other)
        assertThat(watched()).isTrue()
        assertThat(watched(on = false)).isFalse()
        assertThat(watched(muted = true)).isFalse()
        assertThat(watched(window = false)).isFalse()
        assertThat(watched(photo = true)).isFalse()
        assertThat(watched(mic = true)).isFalse()
        assertThat(watched(call = true)).isFalse()
        assertThat(watched(other = true)).isFalse()
    }

    @Test fun `only a small jpeg counts as a picture`() {
        val jpeg = byteArrayOf(-1, 0xD8.toByte(), -1, 0)
        assertThat(Picture.of(jpeg)!!.mark).hasLength(16)
        assertThat(Picture.of("RIFF....WEBP".toByteArray())).isNull()
        assertThat(Picture.of(ByteArray(0))).isNull()
        assertThat(Picture.of(jpeg + ByteArray(Picture.MOST_BYTES))).isNull()
    }

    @Test fun `a file's name from another phone is made safe`() {
        assertThat(fileName("../../data/evil.apk")).isEqualTo("evil.apk")
        assertThat(fileName("C:\\Users\\x\\Plan 2.docx")).isEqualTo("Plan 2.docx")
        // Written from right to left, it would look like exe.gpj and be something else.
        assertThat(fileName("photo\u202Egpj.exe")).isEqualTo("photogpj.exe")
        assertThat(fileName("..")).isEqualTo("file")
        assertThat(fileName("a\u0000b\n.txt")).isEqualTo("ab.txt")
        assertThat(fileName("n".repeat(500) + ".pdf")).isEqualTo("n".repeat(80) + ".pdf")
        // Half an emoji is no letter, and could not be read back as it was written.
        for (name in listOf("v1. Vacation12\uD83C\uDFD6", "n".repeat(79) + "\uD83C\uDFD6.pdf")) fileName(name).let { assertThat(String(it.toByteArray())).isEqualTo(it) }
    }

    @Test fun `a conversation holds everything but the voices that were heard as they were spoken`() {
        fun note(id: String, kind: Kind, mine: Boolean = false, heard: Boolean = false, count: Int = 9) =
            Note(id, "sam", mine, 0, Quality.STANDARD, count, 9, heard = heard, kind = kind)
        val all = listOf(
            note("heard", Kind.VOICE, heard = true), note("missed", Kind.VOICE), note("said", Kind.VOICE, mine = true), note("played", Kind.VOICE, heard = true).copy(missed = true),
            note("typed", Kind.TEXT, mine = true), note("read", Kind.TEXT, heard = true), note("coming", Kind.FILE, count = 3), note("half", Kind.PHOTO, count = 3),
            note("film", Kind.VIDEO, heard = true), note("burned", Kind.TEXT).copy(burned = true),
        )
        assertThat(all.conversation { false }.map { it.id }).containsExactly("missed", "played", "typed", "read", "coming", "film").inOrder()
    }

    @Test fun `each thing that comes in is announced once, and nothing that was there or was heard`() {
        fun note(id: String, kind: Kind = Kind.TEXT, mine: Boolean = false, heard: Boolean = false, count: Int = 9, total: Int = 9) =
            Note(id, "sam", mine, 0, Quality.STANDARD, count, total, heard = heard, kind = kind)
        val arrivals = Arrivals()
        val old = listOf(note("old"), note("old voice", Kind.VOICE))
        assertThat(arrivals.any(emptyList(), opened = false)).isFalse()
        assertThat(arrivals.any(old, opened = true)).isFalse()
        assertThat(arrivals.any(old + note("half", count = 3), opened = true)).isFalse()
        assertThat(arrivals.any(old + note("half"), opened = true)).isTrue()
        assertThat(arrivals.any(old + note("half", heard = true), opened = true)).isFalse()
        // Read before anybody looked: it came in all the same.
        assertThat(arrivals.any(old + note("half") + note("read", heard = true), opened = true)).isTrue()
        assertThat(arrivals.any(old + note("mine", mine = true), opened = true)).isFalse()
        // Of speech only what was missed, once it is over.
        val live = note("live", Kind.VOICE, heard = true)
        assertThat(arrivals.any(old + note("live", Kind.VOICE, total = -1), opened = true)).isFalse()
        assertThat(arrivals.any(old + live, opened = true)).isFalse()
        assertThat(arrivals.any(old + live.copy(heard = false), opened = true)).isTrue()
        assertThat(arrivals.any(old + live, opened = true)).isFalse()
        assertThat(arrivals.any(old + live.copy(heard = false), opened = true)).isFalse()
        // Silenced by a mute here while it was playing.
        val silenced = note("silenced", Kind.VOICE, heard = true)
        assertThat(arrivals.any(old + silenced, opened = true)).isFalse()
        arrivals.hushed("silenced")
        assertThat(arrivals.any(old + silenced.copy(heard = false), opened = true)).isFalse()
    }

    @Test fun `a video watched as it came in is not announced, unless that went wrong`() {
        fun film(count: Int, total: Int) = listOf(Note("film", "sam", false, 0, Quality.STANDARD, count, total, kind = Kind.VIDEO))
        fun arrivals() = Arrivals().apply { any(emptyList(), opened = true); any(film(1, -1), opened = true); hushed("film") }
        assertThat(arrivals().any(film(9, 9), opened = true)).isFalse()
        val cut = arrivals()
        assertThat(cut.any(film(5, -1), opened = true)).isFalse()
        cut.again("film")
        assertThat(cut.any(film(5, 9), opened = true)).isFalse()
        assertThat(cut.any(film(9, 9), opened = true)).isTrue()
        assertThat(cut.any(film(9, 9), opened = true)).isFalse()
    }

    @Test fun `what somebody left is played from the first not heard, one after the other`() {
        fun note(id: String, heard: Boolean, mine: Boolean = false, count: Int = 9, total: Int = 9) =
            Note(id, "sam", mine, 0, Quality.STANDARD, count, total, heard = heard)
        val all = listOf(
            note("a", heard = true), note("me", heard = false, mine = true), note("b", heard = false), note("live", heard = true), note("c", heard = false),
            note("empty", heard = false, count = 0), note("cut", heard = false, total = -1), note("now", heard = false, total = -1),
        ).left { it == "now" }
        assertThat(all.map { it.id }).containsExactly("a", "b", "live", "c", "cut").inOrder()
        assertThat(all.playFrom().id).isEqualTo("b")
        assertThat(all.following("b")?.id).isEqualTo("c")
        assertThat(all.following("cut")).isNull()
        // A photo is passed over, and waits to be opened.
        assertThat(all.map { if (it.id == "c") it.copy(kind = Kind.PHOTO) else it }.following("b")?.id).isEqualTo("cut")
        assertThat(all.following("gone")).isNull()
        assertThat(all.map { it.copy(heard = true) }.playFrom().id).isEqualTo("cut")
    }

    @Test fun `ringing has a limit, for each person apart`() {
        val limit = RingLimit(apartMs = 45, most = 3, withinMs = 1000)
        assertThat(limit.allow("a", 0)).isTrue()
        assertThat(limit.allow("a", 44)).isFalse()
        assertThat(limit.allow("b", 44)).isTrue()
        assertThat(limit.allow("a", 45)).isTrue()
        assertThat(limit.allow("a", 100)).isTrue()
        assertThat(limit.allow("a", 500)).isFalse()
        assertThat(limit.allow("a", 1000)).isTrue()
    }

    @Test fun `a contact survives being saved`() {
        val c = Contact("1", "Sam", Role.CALLER, address, null, ByteArray(32) { 1 }, ByteArray(32) { 2 }, true, 5, "123", true, true, 6, 7, 8)
        val back = Contact.listFromJson(Contact.listToJson(listOf(c))).single()
        assertThat(back).isEqualTo(c)
        assertThat(back.oldKey).isEqualTo(c.oldKey)
        assertThat(back.onionKey).isNull()
        assertThat(c.toString()).doesNotContain("Sam")
    }
}
