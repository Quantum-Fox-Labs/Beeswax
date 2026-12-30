package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import org.junit.Test
import java.util.concurrent.CyclicBarrier
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/** What plays by itself, and what becomes of it. [GroupTurnsTest] is about the order alone. */
class GroupVoicesTest : GroupPhonesTest() {
    /** What this phone believes the time is, and the clock that never goes back. */
    private var wall = 1_700_000_000_000L
    private var now = 50_000L
    private val disk = MemoryNotes()
    private val book = NoteBook(disk, Note.AS_POSTED) { wall }.apply { load() }
    private val records = MutableStateFlow(GroupRecords(groups = listOf(group("g"), group("h"))))
    private val silent = HashSet<String>()
    private var waits = GroupVoices.Waits()

    private inner class Speaker : GroupVoices.Loud {
        /** All that was begun, and what else it was told. */
        val begun = ArrayList<String>()
        var hushes = 0
        var rests = 0
        var breaks = false
        /** The talk window is open, so that a video can be seen there. */
        var shows = true
        /** Quiet only a moment after it was told to be. */
        var slow = false
        @Volatile override var idle = true
        /** Of the last that was begun: what of it has come here, and whether that is all, or only for now; null as long as there may be more. */
        val got = ArrayList<Int>()
        var ended: Boolean? = null
        /** Nothing came for too long. It has yet to say so. */
        var gaveUp = false
        override fun begin(note: Note, packets: List<ByteArray>, open: Boolean): Boolean {
            if (breaks) error("no loudspeaker")
            check(idle || voices.playing.value?.id == note.id) { "Two at once" }
            if (note.seq != 0L && note.id !in begun) assertThat(packets).hasSize(note.count)
            if (note.video && !shows) return false
            begun += note.id; idle = false; gaveUp = false
            got.clear(); got += packets.map { it[0].toInt() }; ended = if (open) null else true
            return true
        }
        override fun more(packets: List<ByteArray>): Boolean { check(ended == null) { "It was over" }; if (!gaveUp) got += packets.map { it[0].toInt() }; return !gaveUp }
        override fun end(whole: Boolean) { check(ended == null) { "It was over" }; ended = whole }
        override fun hush() { hushes++; idle = !slow }
        override fun rest() { assertThat(idle).isTrue(); rests++ }
        override fun free() = Unit
    }
    private val out = Speaker()
    private val voices: GroupVoices = GroupVoices(book, records, { it !in silent }, { waits }, out, { now })
    private val playing get() = voices.playing.value?.id

    private fun group(id: String, state: GroupRecord.State = GroupRecord.State.IN, muted: Boolean = false) = GroupRecord(id, "Hiking", hosting = false, state = state, muted = muted)
    private fun change(id: String, how: (GroupRecord) -> GroupRecord) { records.value = records.value.copy(groups = records.value.groups.map { if (it.id == id) how(it) else it }) }

    private var seq = 0L
    private fun came(id: String, ago: Long = 0, group: String = "g", kind: Kind = Kind.VOICE, n: Int = 5, look: Boolean = true) {
        assertThat(book.incoming(id, group, Quality.STANDARD, wall, heard = false, kind, seq = ++seq, author = 2, from = "Ann", postedAt = wall - ago)).isTrue()
        book.ended(id, n); book.more(id, group, 0, List(n) { byteArrayOf(1) })
        voices.came(book.of(id)!!, ago)
        if (look) voices.look()
    }
    /** What is being played has been heard. */
    private fun ends(whole: Boolean = true, audible: Boolean = true) { val id = playing!!; out.idle = true; voices.over(id, whole, audible) }
    private fun new(id: String) = book.of(id)!!.waiting
    private fun sounds(id: String) = new(id) && voices.announced(book.of(id)!!)

    // ---- played to its end, or not ----

    @Test fun `one after the other, and what was played to its end is heard and was no message`() {
        came("1"); came("2", look = false)
        assertThat(playing).isEqualTo("1")
        assertThat(voices.playing.value!!.from).isEqualTo("Ann")
        assertThat(new("1")).isTrue()
        ends()
        assertThat(book.of("1")!!.let { it.heard && it.doneAt == wall }).isTrue()
        assertThat(playing).isEqualTo("2")
        assertThat(sounds("2")).isFalse()
        ends()
        assertThat(playing).isNull()
        assertThat(out.begun).containsExactly("1", "2").inOrder()
        assertThat(voices.unplayed.value).isEmpty()
        assertThat(voices.quiet).isTrue()
        // The loudspeaker itself has just said so, and cannot wait for its own end.
        assertThat(out.rests).isEqualTo(0)
        voices.look()
        assertThat(voices.awake.value).isFalse()
        assertThat(out.rests).isEqualTo(1)
    }

    @Test fun `cut off by something else than somebody here it is as new as before, and is told as a message`() {
        came("1"); came("2")
        ends(whole = false)
        assertThat(sounds("1")).isTrue()
        assertThat(playing).isEqualTo("2")
        // Told of once more, too late.
        voices.over("1", whole = true, audible = true)
        assertThat(new("1")).isTrue()
        assertThat(playing).isEqualTo("2")
    }

    @Test fun `the red number does not go up and down with what plays by itself, and counts what does not`() {
        fun counted() = book.notes.value.filter(voices::counts).map { it.id }
        // On its way: only once all of it is here is it known what becomes of it.
        assertThat(book.incoming("0", "g", Quality.STANDARD, wall, heard = false, Kind.VOICE, seq = ++seq, author = 2, from = "Ann", postedAt = wall)).isTrue()
        book.ended("0", 5)
        book.more("0", "g", 0, List(3) { byteArrayOf(1) })
        assertThat(new("0")).isTrue()
        assertThat(counted()).isEmpty()
        came("1"); came("2")
        assertThat(counted()).isEmpty()
        ends()
        assertThat(playing).isEqualTo("2")
        assertThat(counted()).isEmpty()
        // Cut off, too old, or in a group that is quiet.
        ends(whole = false)
        assertThat(counted()).containsExactly("2")
        came("3", ago = GroupTurns.FRESH_MS); silent += "h"; came("4", group = "h")
        assertThat(counted()).containsExactly("2", "3", "4")
        came("5"); voices.cut()
        assertThat(counted()).containsExactly("2", "3", "4", "5")
        // No more of the first will come.
        change("g") { it.copy(state = GroupRecord.State.ENDED) }
        assertThat(counted()).contains("0")
        assertThat(book.incoming("c", "a contact", Quality.STANDARD, wall, heard = false, Kind.VOICE)).isTrue()
        book.ended("c", 5)
        book.more("c", "a contact", 0, List(3) { byteArrayOf(1) })
        assertThat(book.of("c")!!.whole).isFalse()
        assertThat(voices.counts(book.of("c")!!)).isTrue()
    }

    @Test fun `with the volume at zero it is played, but stays new`() {
        came("1")
        ends(audible = false)
        assertThat(new("1")).isTrue()
        assertThat(sounds("1")).isFalse()
    }

    @Test fun `an app that ends in the middle of one finds it as new as it was`() {
        came("1")
        assertThat(playing).isEqualTo("1")
        val again = NoteBook(disk, Note.AS_POSTED) { wall }.apply { load() }
        assertThat(again.of("1")!!.waiting).isTrue()
    }

    @Test fun `quiet by somebody here is no message coming in`() {
        came("1"); came("2"); came("3", group = "h")
        voices.hush { it == "g" }
        assertThat(out.hushes).isEqualTo(1)
        for (id in listOf("1", "2")) { assertThat(new(id)).isTrue(); assertThat(sounds(id)).isFalse() }
        voices.look()
        assertThat(playing).isEqualTo("3")
        voices.hush()
        voices.look()
        assertThat(playing).isNull()
        assertThat(new("3")).isTrue()
        assertThat(voices.awake.value).isFalse()
        // What comes after that is played again.
        came("4")
        assertThat(playing).isEqualTo("4")
    }

    @Test fun `something the owner wants to hear stops only the one that plays, and the others wait for it`() {
        came("1"); came("2")
        waits = GroupVoices.Waits(keptPlaying = true)
        voices.cut()
        voices.look()
        assertThat(playing).isNull()
        assertThat(new("1")).isTrue(); assertThat(sounds("1")).isFalse()
        waits = GroupVoices.Waits()
        voices.look()
        assertThat(playing).isEqualTo("2")
        assertThat(out.begun).containsExactly("1", "2").inOrder()
    }

    @Test fun `after one that was stopped the next begins only when that is out of the loudspeaker`() {
        out.slow = true
        came("1"); came("2", group = "h")
        voices.hush { it == "g" }
        voices.look(); voices.look()
        assertThat(playing).isNull()
        assertThat(voices.quiet).isFalse()
        assertThat(out.rests).isEqualTo(0)
        out.idle = true
        voices.look()
        assertThat(playing).isEqualTo("2")
    }

    @Test fun `one in line that somebody has played by hand is not played again`() {
        came("1"); came("2"); came("3")
        book.heard("2")
        ends()
        assertThat(playing).isEqualTo("3")
    }

    // ---- what is played, and when ----

    @Test fun `only voices and videos of others`() {
        for (kind in Kind.entries - Kind.VOICE - Kind.VIDEO) { came("$kind", kind = kind); assertThat(sounds("$kind")).isTrue() }
        val mine = book.begin("g", Quality.STANDARD)
        repeat(10) { book.append(mine, byteArrayOf(1)) }
        book.finish(mine)
        book.post(mine, "g", 1, "Sam", 99)
        voices.came(book.of(mine)!!, 0)
        voices.look()
        assertThat(out.begun).isEmpty()
        assertThat(voices.awake.value).isFalse()
        assertThat(voices.unplayed.value).isEmpty()
    }

    @Test fun `what was posted two minutes ago is a message, whatever this phone's clock says`() {
        came("old", ago = 120_000)
        assertThat(sounds("old")).isTrue()
        // Years behind until the network sets it, and then years ahead.
        wall = 0
        came("1", ago = 119_999)
        assertThat(playing).isEqualTo("1")
        wall += 1_900_000_000_000L
        came("2", ago = 5_000); came("older", ago = 121_000)
        ends()
        assertThat(playing).isEqualTo("2")
        ends()
        assertThat(playing).isNull()
        assertThat(voices.unplayed.value).containsExactly("old", "older")
    }

    @Test fun `it waits for a call, the microphone, something kept and a contact`() {
        for (busy in listOf(GroupVoices.Waits(inCall = true), GroupVoices.Waits(micOpen = true), GroupVoices.Waits(keptPlaying = true), GroupVoices.Waits(contactSpeaking = true))) {
            waits = busy
            came("${++seq}")
            repeat(3) { now += 200; voices.look() }
            assertThat(playing).isNull()
            assertThat(voices.quiet).isTrue()
            waits = GroupVoices.Waits()
            voices.look()
            assertThat(playing).isNotNull()
            ends()
        }
    }

    @Test fun `what is not reached in five minutes is told as a message`() {
        waits = GroupVoices.Waits(inCall = true)
        came("1")
        now += 200_000
        came("2")
        now += 100_000
        voices.look()
        assertThat(sounds("1")).isTrue(); assertThat(sounds("2")).isFalse()
        waits = GroupVoices.Waits()
        voices.look()
        assertThat(playing).isEqualTo("2")
    }

    @Test fun `in a group that is not to be heard aloud it is a message, also if the app comes to the front later`() {
        silent += "g"
        came("1")
        assertThat(sounds("1")).isTrue()
        silent -= "g"
        voices.look()
        assertThat(playing).isNull()
        came("2")
        assertThat(playing).isEqualTo("2")
    }

    @Test fun `with the app gone and the phone on silent nothing more begins, and what plays goes on`() {
        came("1"); came("2"); came("3", group = "h"); came("4")
        silent += "g"
        now += 700; voices.look()
        // One screen has made way for another.
        silent -= "g"
        now += 700; voices.look()
        silent += "g"
        now += 900; voices.look()
        assertThat(voices.unplayed.value).isEmpty()
        now += 100; voices.look()
        assertThat(voices.unplayed.value).isEmpty()
        now += 900; voices.look()
        assertThat(voices.unplayed.value).containsExactly("2", "4")
        assertThat(playing).isEqualTo("1")
        silent -= "g"
        ends()
        assertThat(playing).isEqualTo("3")
        ends()
        assertThat(playing).isNull()
    }

    @Test fun `it does not begin just as the app goes`() {
        came("1"); came("2")
        silent += "g"
        ends()
        assertThat(playing).isNull()
        assertThat(sounds("2")).isFalse()
        now += 1_000; voices.look()
        assertThat(sounds("2")).isTrue()
    }

    @Test fun `two groups at once go by turns as they came, and muting one leaves the other`() {
        came("g1"); came("h1", group = "h"); came("g2"); came("h2", group = "h")
        change("g") { it.copy(muted = true) }
        now += 200; voices.look()
        assertThat(playing).isEqualTo("h1")
        assertThat(new("g1") && new("g2")).isTrue()
        // Nor is it news later on.
        assertThat(voices.unplayed.value).isEmpty()
        ends()
        assertThat(playing).isEqualTo("h2")
    }

    @Test fun `a muted group is not played, and there is no trace of it in the line`() {
        change("g") { it.copy(muted = true) }
        came("1")
        assertThat(playing).isNull()
        assertThat(voices.awake.value).isFalse()
    }

    // ---- videos, in the same line ----

    @Test fun `a video comes between two voices, and is watched only once it was seen to its end`() {
        came("1"); came("film", kind = Kind.VIDEO); came("2")
        assertThat(playing).isEqualTo("1")
        // Neither in line nor while it plays is it a message, or in the red number.
        fun quiet() = new("film") && !voices.counts(book.of("film")!!) && !sounds("film")
        assertThat(quiet()).isTrue()
        ends()
        assertThat(playing).isEqualTo("film")
        assertThat(quiet()).isTrue()
        ends()
        assertThat(book.of("film")!!.let { it.heard && it.doneAt == wall }).isTrue()
        assertThat(playing).isEqualTo("2")
        assertThat(out.begun).containsExactly("1", "film", "2").inOrder()
    }

    @Test fun `with the window closed a video is a message, and the next goes on`() {
        out.shows = false
        came("film", kind = Kind.VIDEO)
        assertThat(playing).isNull()
        assertThat(voices.quiet).isTrue()
        assertThat(voices.contactsWait(sounding = false)).isFalse()
        assertThat(sounds("film") && voices.counts(book.of("film")!!)).isTrue()
        came("other", kind = Kind.VIDEO); came("1")
        assertThat(playing).isEqualTo("1")
        // Nor does it come back when somebody opens the window later on.
        out.shows = true
        ends(); voices.look()
        assertThat(playing).isNull()
        assertThat(out.begun).containsExactly("1")
        assertThat(voices.awake.value).isFalse()
    }

    @Test fun `a video that broke off is news, and one that was stopped here is only new`() {
        came("broken", kind = Kind.VIDEO)
        ends(whole = false)
        assertThat(sounds("broken")).isTrue()
        // By the owner's own button, and then the microphone is open.
        came("stopped", kind = Kind.VIDEO); came("1")
        waits = GroupVoices.Waits(micOpen = true)
        ends(audible = false)
        assertThat(new("stopped")).isTrue(); assertThat(sounds("stopped")).isFalse()
        assertThat(voices.counts(book.of("stopped")!!)).isTrue()
        assertThat(playing).isNull()
        waits = GroupVoices.Waits()
        voices.look()
        assertThat(playing).isEqualTo("1")
    }

    @Test fun `hush, muting and burning end a video as they do a voice`() {
        for (end in listOf<(String) -> Unit>({ voices.hush { it == "g" } }, { change("g") { it.copy(muted = true) } }, { voices.burned(it) }, { book.forget(it, "g") })) {
            records.value = GroupRecords(groups = listOf(group("g"), group("h")))
            val id = "film${++seq}"; val next = "next$seq"
            came(id, kind = Kind.VIDEO); came(next, group = "h", kind = Kind.VIDEO)
            assertThat(playing).isEqualTo(id)
            val before = out.hushes
            end(id)
            voices.look()
            assertThat(out.hushes).isEqualTo(before + 1)
            assertThat(playing).isEqualTo(next)
            assertThat(voices.unplayed.value).isEmpty()
            ends()
        }
        change("g") { it.copy(muted = true) }
        came("film", kind = Kind.VIDEO)
        assertThat(playing).isNull()
        assertThat(voices.awake.value).isFalse()
    }

    @Test fun `a contact who begins while a video has the turn waits for it, and it does not wait for them`() {
        val theirs = Playout()
        var theirsOut = false; var begun = 0L; val film = FilmPlayout()
        came("film", kind = Kind.VIDEO)
        // It has the turn, and is not heard yet.
        theirs.start("ann", now)
        repeat(50) { theirs.packet("ann", byteArrayOf(1), now) }
        theirs.end("ann")
        film.arrived(2_000, now)
        val heard = ArrayList<String>()
        repeat(400) {
            now += Quality.PACKET_MS
            if (playing == "film") {
                // As [GroupPlayer] asks: whether one of them is heard, and not whether one waits.
                if (begun == 0L && !theirsOut) begun = now
                val at = if (begun == 0L) 0 else (now - begun).coerceAtMost(2_000)
                when (film.next(at, now, othersWait = begun != 0L && !theirs.empty)) {
                    FilmPlayout.Next.PLAY -> heard += "film"
                    // The rest of it does not come, and with somebody waiting that is given up soon.
                    FilmPlayout.Next.GIVE_UP -> ends(whole = false)
                    else -> Unit
                }
            }
            if (theirs.empty || !voices.contactsWait(theirsOut)) { theirsOut = theirs.next(now) is Playout.Next.Play; if (theirsOut) heard += "ann" } else theirsOut = false
        }
        assertThat(heard.distinct()).containsExactly("film", "ann").inOrder()
        assertThat(heard.lastIndexOf("film")).isLessThan(heard.indexOf("ann"))
        assertThat(heard.count { it == "ann" }).isEqualTo(50)
        assertThat(sounds("film")).isTrue()
    }

    // ---- what goes meanwhile ----

    @Test fun `burned in line, and while it is played`() {
        came("1"); came("2"); came("3"); came("4"); came("5")
        // By somebody else, and here.
        book.forget("2", "g")
        book.burnFor("3", setOf(2))
        voices.look()
        assertThat(playing).isEqualTo("1")
        voices.burned("1")
        assertThat(out.hushes).isEqualTo(1)
        voices.look()
        assertThat(playing).isEqualTo("4")
        voices.burned("5")
        book.forget("4", "g")
        voices.look()
        assertThat(playing).isNull()
        assertThat(out.hushes).isEqualTo(2)
        assertThat(out.begun).containsExactly("1", "4").inOrder()
        assertThat(voices.unplayed.value).isEmpty()
    }

    @Test fun `however a group ends, what is played and in line from there stops`() {
        for (state in listOf(GroupRecord.State.OUT, GroupRecord.State.ENDED, GroupRecord.State.WIPED, null)) {
            records.value = GroupRecords(groups = listOf(group("g"), group("h")))
            val (one, two, other) = List(3) { "$state$it" }
            came(one); came(two); came(other, group = "h")
            assertThat(playing).isEqualTo(one)
            if (state == null) records.value = GroupRecords(groups = listOf(group("h"))) else change("g") { it.copy(state = state) }
            voices.look()
            assertThat(playing).isEqualTo(other)
            ends()
            assertThat(playing).isNull()
            assertThat(new(one) && new(two)).isTrue()
            assertThat(sounds(one) || sounds(two)).isFalse()
        }
    }

    @Test fun `one that cannot be read does not keep the next from being played`() {
        waits = GroupVoices.Waits(inCall = true)
        came("1"); came("2")
        disk.sound["1"] = disk.sound["1"]!!.take(3)
        waits = GroupVoices.Waits()
        voices.look(); voices.look()
        assertThat(playing).isEqualTo("2")
        assertThat(sounds("1")).isTrue()
    }

    @Test fun `a loudspeaker that breaks, or says nothing any more, keeps nobody waiting`() {
        out.breaks = true
        came("1")
        assertThat(playing).isNull()
        assertThat(voices.contactsWait(sounding = false)).isFalse()
        out.breaks = false
        came("2")
        assertThat(playing).isEqualTo("2")
        out.idle = true
        voices.look()
        // It may be about to say that this is over.
        assertThat(playing).isEqualTo("2")
        voices.look()
        assertThat(playing).isNull()
        assertThat(sounds("2")).isTrue()
        assertThat(voices.contactsWait(sounding = false)).isFalse()
    }

    @Test fun `it is asked for as long as there is a reason, and then no more`() = test {
        val scope = CoroutineScope(Dispatchers.Default)
        scope.launch { voices.run(5) }
        waits = GroupVoices.Waits(inCall = true)
        came("1", look = false)
        until { voices.awake.value }
        waits = GroupVoices.Waits()
        until { playing == "1" }
        out.idle = true
        voices.over("1", whole = true, audible = true)
        until { !voices.awake.value }
        came("2", look = false)
        until { playing == "2" }
        scope.cancel()
    }

    // ---- while it is still being said ----

    private fun some(numbers: IntRange) = numbers.map { byteArrayOf(it.toByte()) }
    private fun begun(id: String, group: String = "g", kind: Kind = Kind.VOICE, author: Int = 2) =
        voices.begun(Note(id, group, mine = false, at = wall, quality = Quality.STANDARD, kind = kind, author = author, from = "Ann"))
    private fun more(id: String, numbers: IntRange, look: Boolean = true) { voices.more(id, numbers.first, some(numbers)); if (look) voices.look() }
    private fun live(id: String, numbers: IntRange, group: String = "g", kind: Kind = Kind.VOICE, author: Int = 2) { begun(id, group, kind, author); more(id, numbers) }
    /** The note, with [n] in all, of which [ahead] had come before it. Where the rest comes by itself it is told of like the engine does. */
    private fun noted(id: String, n: Int, ahead: Int = 0, group: String = "g", kind: Kind = Kind.VOICE, ago: Long = 0, look: Boolean = true) {
        assertThat(book.incoming(id, group, Quality.STANDARD, wall, heard = false, kind, seq = ++seq, author = 2, from = "Ann", postedAt = wall - ago)).isTrue()
        book.ended(id, n)
        book.more(id, group, 0, some(0 until ahead))
        if (ahead < n) { book.more(id, group, ahead, some(ahead until n)); voices.more(id, ahead, some(ahead until n)) }
        assertThat(book.of(id)!!.whole).isTrue()
        // Between being here and being told of it is not counted either, unless nothing was heard of it.
        betweenCounted = voices.counts(book.of(id)!!)
        voices.came(book.of(id)!!, ago)
        if (look) voices.look()
    }
    private var betweenCounted = false
    private val counted get() = book.notes.value.filter(voices::counts).map { it.id }

    @Test fun `it grows while it is played, and is heard once its note is here`() {
        live("1", 0..7)
        assertThat(playing).isEqualTo("1")
        assertThat(voices.playing.value!!.let { listOf(it.contactId, it.from, it.author, it.total) }).isEqualTo(listOf("g", "Ann", 2, -1))
        assertThat(out.ended).isNull()
        more("1", 8..10); more("1", 11..19)
        // Twice, or with something missing before it.
        more("1", 11..19); more("1", 25..30)
        // It came another way, and goes over what is here.
        more("1", 15..24)
        assertThat(out.got).isEqualTo((0..24).toList())
        voices.over("1", House.End.WHOLE)
        assertThat(out.ended).isTrue()
        assertThat(voices.playing.value!!.total).isEqualTo(25)
        assertThat(book.notes.value).isEmpty()
        ends()
        // Heard before its note is here, which is then neither new nor a message, not for a moment.
        assertThat(playing).isNull()
        assertThat(voices.quiet).isTrue()
        noted("1", 25, ahead = 25)
        assertThat(betweenCounted).isFalse()
        assertThat(book.of("1")!!.let { it.heard && it.doneAt == wall }).isTrue()
        assertThat(sounds("1")).isFalse()
        assertThat(playing).isNull()
        assertThat(out.begun).containsExactly("1")
        assertThat(voices.awake.value).isFalse()
        assertThat(voices.byItself.value).isEmpty()
    }

    @Test fun `begun while the microphone is open it waits, and then all of it is played`() {
        waits = GroupVoices.Waits(micOpen = true)
        live("1", 0..7); more("1", 8..20)
        assertThat(playing).isNull()
        waits = GroupVoices.Waits()
        voices.look()
        assertThat(out.got).isEqualTo((0..20).toList())
        more("1", 21..22)
        assertThat(out.got).isEqualTo((0..22).toList())
        // And one that was over by then.
        waits = GroupVoices.Waits(micOpen = true)
        voices.over("1", House.End.WHOLE); ends()
        live("2", 0..9); voices.over("2", House.End.WHOLE)
        waits = GroupVoices.Waits()
        voices.look()
        assertThat(out.got).isEqualTo((0..9).toList())
        assertThat(out.ended).isTrue()
    }

    @Test fun `the note comes in the middle, and the loudspeaker gets the rest`() {
        live("1", 0..9)
        noted("1", 30, ahead = 10)
        assertThat(playing).isEqualTo("1")
        assertThat(out.got).isEqualTo((0..29).toList())
        assertThat(out.ended).isTrue()
        assertThat(voices.playing.value).isEqualTo(book.of("1"))
        assertThat(counted).isEmpty()
        ends()
        assertThat(book.of("1")!!.heard).isTrue()
        // Nor does it matter if nobody told of the rest, or if it was not even in line.
        live("2", 0..9)
        book.incoming("2", "g", Quality.STANDARD, wall, heard = false, seq = ++seq, author = 2, postedAt = wall); book.ended("2", 20); book.more("2", "g", 0, some(0..19))
        voices.came(book.of("2")!!, 0)
        assertThat(out.got).isEqualTo((0..19).toList())
        live("3", 0..9)
        noted("3", 12, ahead = 10)
        ends()
        assertThat(playing).isEqualTo("3")
        assertThat(out.got).isEqualTo((0..11).toList())
        ends()
        assertThat(book.notes.value.all { it.heard }).isTrue()
        assertThat(out.begun).containsExactly("1", "2", "3").inOrder()
    }

    @Test fun `cut off, it goes on from a second before that once the rest is here`() {
        live("1", 0..49)
        voices.over("1", House.End.CUT)
        assertThat(out.ended).isFalse()
        // What there is of it is played to its end.
        ends()
        came("2")
        assertThat(playing).isEqualTo("2")
        noted("1", 80, ahead = 50)
        assertThat(betweenCounted).isFalse()
        assertThat(counted).isEmpty()
        ends()
        assertThat(playing).isEqualTo("1")
        assertThat(out.got).isEqualTo((33..79).toList())
        ends()
        assertThat(book.of("1")!!.heard).isTrue()
        // The line of whoever hears it went, so the loudspeaker gave it up. And this time the rest comes too late to be talk.
        live("3", 0..49)
        ends(whole = false)
        noted("3", 80, ahead = 50, ago = GroupTurns.FRESH_MS)
        assertThat(playing).isNull()
        assertThat(sounds("3")).isTrue()
        // Nothing was missing after all.
        live("4", 0..49)
        ends(whole = false)
        noted("4", 50, ahead = 50)
        assertThat(playing).isNull()
        assertThat(book.of("4")!!.heard).isTrue()
    }

    @Test fun `the rest is here before the part there was has been played`() {
        live("1", 0..49)
        voices.over("1", House.End.CUT)
        noted("1", 60, ahead = 50)
        // It cannot be added to what was said to be over.
        assertThat(out.got).hasSize(50)
        assertThat(counted).isEmpty()
        came("2")
        ends()
        assertThat(playing).isEqualTo("1")
        assertThat(out.got).isEqualTo((33..59).toList())
        ends()
        assertThat(playing).isEqualTo("2")
        ends()
        assertThat(book.of("1")!!.heard).isTrue()
        // The same where the loudspeaker has just given up, and nobody could say so yet.
        live("3", 0..49)
        out.gaveUp = true
        more("3", 50..54)
        noted("3", 60, ahead = 55)
        ends(whole = false)
        assertThat(playing).isEqualTo("3")
        assertThat(out.got).isEqualTo((33..59).toList())
    }

    @Test fun `what broke off before it was begun is played as one when it is here`() {
        waits = GroupVoices.Waits(inCall = true)
        live("1", 0..49)
        voices.over("1", House.End.CUT)
        waits = GroupVoices.Waits()
        voices.look()
        assertThat(playing).isNull()
        noted("1", 60, ahead = 50)
        assertThat(out.got).isEqualTo((0..59).toList())
    }

    @Test fun `two in a row, and what has a place goes first`() {
        live("1", 0..9)
        voices.over("1", House.End.WHOLE)
        noted("1", 10, ahead = 10)
        live("2", 0..9, author = 3)
        came("0", n = 7)
        more("2", 10..12)
        ends()
        assertThat(playing).isEqualTo("0")
        ends()
        assertThat(playing).isEqualTo("2")
        assertThat(out.got).isEqualTo((0..12).toList())
        assertThat(out.ended).isNull()
        more("2", 13..14)
        voices.over("2", House.End.WHOLE)
        ends()
        noted("2", 15, ahead = 15)
        assertThat(book.notes.value.all { it.heard }).isTrue()
        assertThat(voices.unplayed.value).isEmpty()
    }

    @Test fun `one of which nothing has come keeps nobody waiting`() {
        begun("1"); voices.look()
        assertThat(voices.awake.value).isFalse()
        assertThat(voices.contactsWait(sounding = false)).isFalse()
        came("2")
        assertThat(playing).isEqualTo("2")
        ends()
        // It comes without a word before it after all.
        noted("1", 10)
        assertThat(playing).isEqualTo("1")
        assertThat(out.got).hasSize(10)
    }

    @Test fun `burned halfway it is silent at once, and nothing is left of it`() {
        live("1", 0..9); live("2", 0..9)
        voices.over("1", House.End.GONE)
        assertThat(out.hushes).isEqualTo(1)
        assertThat(playing).isNull()
        voices.look()
        assertThat(playing).isEqualTo("2")
        live("3", 0..9)
        voices.over("3", House.End.GONE)
        more("3", 10..12); more("1", 10..12)
        ends()
        assertThat(playing).isNull()
        assertThat(out.begun).containsExactly("1", "2").inOrder()
        // By the owner of this phone, with a part of the note here.
        live("4", 0..9)
        book.incoming("4", "g", Quality.STANDARD, wall, heard = false, seq = ++seq, author = 2, postedAt = wall); book.ended("4", 20); book.more("4", "g", 0, some(0..9))
        voices.look()
        assertThat(playing).isEqualTo("4")
        voices.burned("4")
        assertThat(playing).isNull()
        assertThat(voices.byItself.value).containsExactly("2")
    }

    @Test fun `hushed it stays hushed, and new, and is no message`() {
        for ((n, end) in listOf<() -> Unit>({ voices.hush { it == "g" } }, { voices.cut() }, { change("g") { it.copy(muted = true) }; voices.look(); change("g") { it.copy(muted = false) } }).withIndex()) {
            val (one, two) = listOf("one $n", "two $n")
            live(one, 0..9)
            if (n == 0) live(two, 0..9)
            end()
            more(one, 10..19); if (n == 0) more(two, 10..19)
            assertThat(playing).isNull()
            assertThat(out.hushes).isEqualTo(n + 1)
            for (id in if (n == 0) listOf(one, two) else listOf(one)) {
                noted(id, 20, ahead = 20)
                assertThat(playing).isNull()
                assertThat(new(id)).isTrue(); assertThat(sounds(id)).isFalse()
                assertThat(counted).contains(id)
            }
        }
        // With its note there before it is over as well.
        live("last", 0..9); voices.over("last", House.End.CUT); noted("last", 20, ahead = 10)
        voices.hush()
        voices.look()
        assertThat(playing).isNull()
        assertThat(new("last")).isTrue(); assertThat(sounds("last")).isFalse()
        assertThat(voices.awake.value).isFalse()
    }

    @Test fun `what nobody could hear stays new, and what could not be played is told`() {
        live("silent", 0..9); voices.over("silent", House.End.WHOLE); ends(audible = false)
        noted("silent", 10, ahead = 10)
        assertThat(new("silent")).isTrue(); assertThat(sounds("silent")).isFalse()
        live("half", 0..9); voices.over("half", House.End.CUT); ends(audible = false)
        noted("half", 20, ahead = 10)
        assertThat(new("half")).isTrue(); assertThat(sounds("half")).isFalse()
        live("broken", 0..9); voices.over("broken", House.End.WHOLE); ends(whole = false)
        noted("broken", 10, ahead = 10)
        assertThat(sounds("broken")).isTrue()
        assertThat(playing).isNull()
        assertThat(counted).containsExactly("silent", "half", "broken")
    }

    @Test fun `a video is seen as it comes, and is watched only if that was to its end`() {
        live("film", 0..9, kind = Kind.VIDEO)
        assertThat(playing).isEqualTo("film")
        assertThat(voices.playing.value!!.video).isTrue()
        more("film", 10..19); voices.over("film", House.End.WHOLE); ends()
        noted("film", 20, ahead = 20, kind = Kind.VIDEO)
        assertThat(book.of("film")!!.heard).isTrue()
        // All of it came, and it could not be played.
        live("broken", 0..9, kind = Kind.VIDEO); voices.over("broken", House.End.WHOLE); ends(whole = false, audible = false)
        noted("broken", 10, ahead = 10, kind = Kind.VIDEO)
        assertThat(playing).isNull()
        assertThat(sounds("broken")).isTrue()
        // Closed here.
        live("closed", 0..9, kind = Kind.VIDEO); ends(audible = false)
        noted("closed", 20, ahead = 10, kind = Kind.VIDEO)
        assertThat(new("closed")).isTrue(); assertThat(sounds("closed")).isFalse()
        assertThat(playing).isNull()
        // Not to be seen just now: then it is one like any other, and is asked about once more when all of it is here.
        out.shows = false
        live("later", 0..9, kind = Kind.VIDEO)
        assertThat(playing).isNull()
        assertThat(voices.contactsWait(sounding = false)).isFalse()
        more("later", 10..19)
        out.shows = true
        noted("later", 20, ahead = 20, kind = Kind.VIDEO)
        assertThat(playing).isEqualTo("later")
        assertThat(out.got).hasSize(20)
    }

    @Test fun `a video that broke off is seen from its beginning once all of it is here, as by those who were shown none of it`() {
        // The host said so, or nothing more came.
        for ((id, cut) in listOf("told" to true, "stood" to false)) {
            live(id, 0..9, kind = Kind.VIDEO); if (cut) voices.over(id, House.End.CUT)
            ends(whole = false, audible = false)
            assertThat(playing).isNull()
            noted(id, 20, ahead = 10, kind = Kind.VIDEO)
            assertThat(betweenCounted).isFalse()
            assertThat(playing).isEqualTo(id)
            assertThat(out.got).isEqualTo((0..19).toList())
            ends()
            assertThat(book.of(id)!!.heard).isTrue()
        }
        // The note is here before that is over.
        live("early", 0..9, kind = Kind.VIDEO); voices.over("early", House.End.CUT)
        noted("early", 20, ahead = 10, kind = Kind.VIDEO)
        assertThat(out.got).hasSize(10)
        ends(whole = false, audible = false)
        assertThat(playing).isEqualTo("early")
        assertThat(out.got).hasSize(20)
        // And if it cannot be played this time either, that is news and the end of it.
        ends(whole = false, audible = false)
        assertThat(playing).isNull()
        assertThat(sounds("early")).isTrue()
        // It is too late to be talk.
        live("late", 0..9, kind = Kind.VIDEO); ends(whole = false, audible = false)
        noted("late", 20, ahead = 10, kind = Kind.VIDEO, ago = GroupTurns.FRESH_MS)
        assertThat(playing).isNull()
        assertThat(sounds("late")).isTrue()
    }

    @Test fun `with the line to its host gone what was coming ahead is over, and nothing of another group is`() {
        live("1", 0..49); live("2", 0..9, author = 3); live("3", 0..9, group = "h")
        voices.lineLost("g")
        assertThat(out.ended).isFalse()
        ends()
        assertThat(playing).isEqualTo("3")
        assertThat(out.ended).isNull()
        voices.lineLost("g")
        assertThat(out.ended).isNull()
        voices.over("3", House.End.WHOLE); ends()
        noted("1", 60, ahead = 50)
        assertThat(out.got).isEqualTo((33..59).toList())
        ends()
        noted("2", 20, ahead = 10)
        assertThat(out.got).isEqualTo((0..19).toList())
    }

    @Test fun `a contact who waits for a voice that stands still waits three seconds, and it goes on once its rest is here`() {
        val both = Both()
        both.voices.begun(Note("1", "g", mine = false, at = wall, quality = Quality.STANDARD, author = 2, from = "Ann"))
        both.voices.more("1", 0, some(0..39))
        repeat(45) { both.step() }
        assertThat(both.heard).hasSize(40)
        both.theirs.start("ann", now); repeat(20) { both.theirs.packet("ann", byteArrayOf(1), now) }; both.theirs.end("ann")
        // A few every second or two do not begin the three seconds again.
        both.voices.more("1", 40, some(40..41))
        repeat(20) { both.step() }
        both.voices.more("1", 42, some(42..43))
        repeat(20) { both.step() }
        assertThat(both.order).containsExactly("g")
        repeat(40) { both.step() }
        assertThat(both.order).containsExactly("g", "ann").inOrder()
        assertThat(both.heard.count { it == "ann" }).isEqualTo(20)
        book.incoming("1", "g", Quality.STANDARD, wall, heard = false, seq = 1, author = 2, from = "Ann", postedAt = wall); book.ended("1", 60); book.more("1", "g", 0, some(0..59))
        both.voices.came(book.of("1")!!, 0)
        repeat(60) { both.step() }
        assertThat(both.order).containsExactly("g", "ann", "g").inOrder()
        assertThat(book.of("1")!!.heard).isTrue()
    }

    @Test fun `a group that is over or not to be heard aloud plays nothing ahead, and holds nothing back`() {
        silent += "g"
        live("1", 0..9)
        assertThat(voices.awake.value).isFalse()
        silent -= "g"
        more("1", 10..12)
        assertThat(playing).isNull()
        noted("1", 13, ahead = 13)
        assertThat(playing).isEqualTo("1")
        live("2", 0..9)
        change("g") { it.copy(state = GroupRecord.State.OUT) }
        voices.look()
        assertThat(playing).isNull()
        live("3", 0..9)
        assertThat(playing).isNull()
        assertThat(voices.awake.value).isFalse()
        live("4", 0..9, group = "h")
        assertThat(playing).isEqualTo("4")
        change("h") { it.copy(state = GroupRecord.State.ENDED) }
        voices.look()
        assertThat(playing).isNull()
    }

    @Test fun `a host that begins one after the other and ends none does not fill this phone`() {
        waits = GroupVoices.Waits(inCall = true)
        for (n in 1..50) live("$n", 0..9)
        assertThat(voices.byItself.value).containsExactly("49", "50")
        waits = GroupVoices.Waits()
        // Of those that were over only the last few are remembered.
        for (n in 100..130) { live("$n", 0..9); voices.over("$n", House.End.WHOLE); while (playing != null) ends() }
        assertThat(voices.byItself.value).hasSize(20)
        assertThat(voices.byItself.value).contains("130")
        assertThat(voices.awake.value).isTrue(); voices.look(); assertThat(voices.awake.value).isFalse()
    }

    @Test fun `the red number never moves for what is heard as it is said`() {
        val seen = HashSet<Int>()
        fun look() { seen += counted.size }
        live("1", 0..9); look()
        assertThat(book.incoming("1", "g", Quality.STANDARD, wall, heard = false, seq = ++seq, author = 2, postedAt = wall)).isTrue(); look()
        book.ended("1", 30); look()
        for (at in 0..29) { book.more("1", "g", at, some(at..at)); look(); voices.more("1", at, some(at..at)); look() }
        voices.came(book.of("1")!!, 0); look()
        ends(); look()
        live("2", 0..9); voices.over("2", House.End.WHOLE); ends(); look()
        noted("2", 10, ahead = 10, look = false); look()
        assertThat(betweenCounted).isFalse()
        assertThat(seen).containsExactly(0)
    }

    // ---- beside contacts ----

    @Test fun `a contact goes before what is still being said, and none of that is lost`() {
        val both = Both()
        both.theirs.start("ann", now)
        repeat(50) { both.theirs.packet("ann", byteArrayOf(1), now) }
        fun note(id: String) = Note(id, "g", mine = false, at = wall, quality = Quality.STANDARD, author = 2)
        both.voices.begun(note("1"))
        // As fast as it is said, three at a time.
        for (n in 0 until 300) {
            if (n % 3 == 0 && n < 120) both.voices.more("1", n, some(n..n + 2))
            if (n == 60) both.theirs.end("ann")
            if (n == 120) both.voices.over("1", House.End.WHOLE)
            both.step()
        }
        assertThat(both.order).containsExactly("ann", "g").inOrder()
        assertThat(both.heard.count { it == "ann" }).isEqualTo(50)
        assertThat(both.heard.count { it == "g" }).isEqualTo(120)
        assertThat(both.voices.byItself.value).containsExactly("1")
    }


    /** The two loudspeakers as the app has them, with [GroupVoices.contactsWait] between them, for as long as there is anything to be heard. */
    private inner class Both {
        val theirs = Playout()
        val ours = Playout()
        val heard = ArrayList<String>()
        var theirsOut = false
        private var group = ""
        val voices = GroupVoices(book, records, { true }, { GroupVoices.Waits(contactSpeaking = !theirs.empty || theirsOut) }, object : GroupVoices.Loud {
            override val idle get() = ours.empty && !oursOut
            override fun begin(note: Note, packets: List<ByteArray>, open: Boolean): Boolean { group = note.contactId; ours.start(group, now, note.id); more(packets); if (!open) ours.end(group); return true }
            override fun more(packets: List<ByteArray>): Boolean { packets.forEach { ours.packet(group, it, now) }; return ours.expects(group) }
            override fun end(whole: Boolean) = ours.end(group)
            override fun hush() { ours.hush(null) }
            override fun rest() = Unit
            override fun free() = Unit
        }, { now })
        var oursOut = false
        private var steps = 0
        /** Sixty milliseconds. */
        fun step() {
            now += Quality.PACKET_MS
            if (steps++ % 3 == 0) voices.look()
            var spoke = 0
            if (theirs.empty || !voices.contactsWait(theirsOut)) when (val it = theirs.next(now)) {
                is Playout.Next.Play -> { theirsOut = true; spoke++; heard += it.contactId }
                Playout.Next.Idle -> theirsOut = false
                else -> Unit
            } else theirsOut = false
            when (val it = ours.next(now, othersWait = !theirs.empty)) {
                is Playout.Next.Play -> { oursOut = true; spoke++; heard += it.contactId }
                is Playout.Next.Finished -> voices.over(it.note!!, !it.cutOff, audible = true)
                Playout.Next.Idle -> oursOut = false
                else -> Unit
            }
            assertWithMessage("two at once").that(spoke).isAtMost(1)
        }
        val order get() = heard.fold(ArrayList<String>()) { all, who -> all.apply { if (lastOrNull() != who) add(who) } }
    }

    @Test fun `in a long line a contact waits for the one that plays and for no other`() {
        val both = Both()
        val minute = 60_000 / Quality.PACKET_MS
        for (n in 1..4) { came("$n", n = minute, look = false); both.voices.came(book.of("$n")!!, 0) }
        val from = now
        while (now < from + 300_000) {
            // Into the second one: Ann, and Ben a second later, who speak for as long as they like.
            for ((who, at) in listOf("ann" to 80_000L, "ben" to 81_000L)) {
                val since = now - from - at
                if (since in 0 until Quality.PACKET_MS) both.theirs.start(who, now)
                if (since in 0..6_000) both.theirs.packet(who, byteArrayOf(1), now)
                if (since in 6_001..6_060) both.theirs.end(who)
            }
            both.step()
        }
        assertThat(both.order).containsExactly("g", "ann", "ben", "g").inOrder()
        assertThat(both.heard.takeWhile { it == "g" }).hasSize(2 * minute)
        assertThat(both.heard.count { it == "ann" }).isAtLeast(100)
        assertThat(both.heard.count { it == "g" }).isEqualTo(4 * minute)
        assertThat((1..4).none { new("$it") }).isTrue()
    }

    @Test fun `a contact who speaks is not interrupted, and is heard as if there were no groups`() {
        fun run(withGroup: Boolean): List<Int> {
            val both = Both()
            val at = ArrayList<Int>()
            if (withGroup) came("n${++seq}", look = false)
            both.theirs.start("ann", now)
            for (n in 0 until 200) {
                if (n < 100) both.theirs.packet("ann", byteArrayOf(1), now)
                if (n == 100) both.theirs.end("ann")
                if (withGroup && n == 20) both.voices.came(book.notes.value.last(), 0)
                both.step()
                if (both.heard.count { it == "ann" } > at.size) at += n
            }
            if (withGroup) assertThat(both.order).containsExactly("ann", "g").inOrder()
            return at
        }
        assertThat(run(withGroup = true)).isEqualTo(run(withGroup = false))
    }

    /** Each says first that it wants to, and then looks at the other. */
    @Test fun `a contact and a group that begin at the same moment are not heard together`() {
        came("1", look = false)
        val both = AtomicInteger(); val ours = AtomicInteger()
        val gate = CyclicBarrier(2)
        val times = 3_000
        val contact = arrayOf(false); val speaks = arrayOf(false)
        val theirs = Any()
        val speaker = object : GroupVoices.Loud {
            @Volatile override var idle = true
            override fun begin(note: Note, packets: List<ByteArray>, open: Boolean): Boolean { idle = false; return true }
            override fun more(packets: List<ByteArray>) = true
            override fun end(whole: Boolean) = Unit
            override fun hush() { idle = true }
            override fun rest() = Unit
            override fun free() = Unit
        }
        val one = GroupVoices(book, records, { true }, { GroupVoices.Waits(contactSpeaking = synchronized(theirs) { contact[0] }) }, speaker, { now })
        val group = thread {
            repeat(times) {
                one.came(book.of("1")!!, 0)
                gate.await(); one.look(); gate.await(); gate.await()
            }
        }
        repeat(times) {
            gate.await()
            synchronized(theirs) { contact[0] = true }
            speaks[0] = !one.contactsWait(sounding = false)
            gate.await()
            if (one.playing.value != null) { ours.incrementAndGet(); if (speaks[0]) both.incrementAndGet() }
            // If they had to wait for nothing, then only for a moment.
            else assertThat(one.contactsWait(sounding = false)).isFalse()
            synchronized(theirs) { contact[0] = false }
            one.hush()
            gate.await()
        }
        group.join()
        assertThat(both.get()).isEqualTo(0)
    }

    @Test fun `a contact who uses the id of one from a group does not get in its way, nor it in theirs`() {
        val contacts = NoteBook(MemoryNotes()) { wall }.apply { load() }
        val all = Notebooks(contacts, book, records) { voices.announced(it) }
        all.arrived()
        assertThat(contacts.incoming("x", "mallory", Quality.STANDARD, wall, heard = true)).isTrue()
        repeat(10) { contacts.append("x", byteArrayOf(9)) }
        contacts.ended("x", 10)
        came("x")
        assertThat(playing).isEqualTo("x")
        assertThat(voices.playing.value!!.contactId).isEqualTo("g")
        // Theirs was cut off, and was played in the loudspeaker for contacts.
        contacts.unheard("x")
        assertThat(playing).isEqualTo("x")
        ends()
        assertThat(book.of("x")!!.heard).isTrue()
        assertThat(contacts.of("x")!!.heard).isFalse()
    }

    @Test fun `what plays by itself makes no sound of a message, at whatever moment it is asked for`() {
        val contacts = NoteBook(MemoryNotes()) { wall }.apply { load() }
        val all = Notebooks(contacts, book, records) { voices.announced(it) }
        all.arrived()
        // It is here, and it is not known yet what becomes of it.
        assertThat(book.incoming("1", "g", Quality.STANDARD, wall, heard = false, seq = ++seq, postedAt = wall)).isTrue()
        book.ended("1", 5); book.more("1", "g", 0, List(5) { byteArrayOf(1) })
        assertThat(all.arrived()).isFalse()
        voices.came(book.of("1")!!, 0); voices.look()
        assertThat(all.arrived()).isFalse()
        ends()
        assertThat(all.arrived()).isFalse()
        came("2")
        ends(whole = false)
        assertThat(all.arrived()).isTrue()
        assertThat(all.arrived()).isFalse()
        came("3", ago = 200_000); came("4", kind = Kind.TEXT)
        assertThat(all.arrived()).isTrue()
        assertThat(all.arrived()).isFalse()
        // Muted, and not told later on either.
        change("g") { it.copy(muted = true) }
        came("5")
        assertThat(all.arrived()).isFalse()
        change("g") { it.copy(muted = false) }
        assertThat(all.arrived()).isFalse()
        contacts.incoming("6", "ann", Quality.STANDARD, wall, heard = false)
        contacts.ended("6", 5); contacts.more("6", "ann", 0, List(5) { byteArrayOf(1) })
        assertThat(all.arrived()).isTrue()
    }

    @Test fun `a message is told by its sound after a long line from groups, and not long after anything else`() = test {
        val busy = MutableStateFlow(true); val plays = MutableStateFlow(true)
        var call = false
        fun moment() = Moment(1_000, busy, plays, { call }, { System.nanoTime() / 1_000_000 })
        // Longer than a sound may be late, with a contact in between, and to its very end.
        val scope = CoroutineScope(Dispatchers.Default)
        val told = scope.async { moment().comes() }
        delay(1_300)
        plays.value = false; delay(100); plays.value = true
        delay(1_300)
        assertThat(told.isActive).isTrue()
        busy.value = false; plays.value = false
        assertThat(told.await()).isTrue()
        // At once, if there is nothing.
        assertThat(moment().comes()).isTrue()
        // Too late: somebody else, or a call.
        busy.value = true
        assertThat(moment().comes()).isFalse()
        busy.value = false; call = true
        assertThat(moment().comes()).isFalse()
        val soon = scope.async { moment().comes() }
        delay(100); call = false
        assertThat(soon.await()).isTrue()
        scope.cancel()
    }

    @Test fun `those there were when the app started are not played and are no news`() {
        for (n in 1..3) { book.incoming("$n", "g", Quality.STANDARD, wall, heard = false, seq = ++seq, postedAt = wall); book.ended("$n", 5); book.more("$n", "g", 0, List(5) { byteArrayOf(1) }) }
        val contacts = NoteBook(MemoryNotes()) { wall }.apply { load() }
        val all = Notebooks(contacts, book, records) { voices.announced(it) }
        assertThat(all.arrived()).isFalse()
        voices.look()
        assertThat(all.arrived()).isFalse()
        assertThat(playing).isNull()
        assertThat((1..3).all { new("$it") }).isTrue()
    }

    // ---- whole phones ----

    @Test fun `everybody but its author is told of a voice and of a video, once, the host's phone too`() = test {
        val all = together("Ann", "Bob")
        val (hub, a, b) = all
        a.everything()
        until { all.all { it.reads().size == 5 } }
        hub.speak("the host")
        until { all.all { it.voices().size == 2 } }
        delay(50)
        fun Somebody.told(kind: Kind) = voiced.filter { it.first.kind == kind }.map { it.first.from }
        assertThat(hub.told(Kind.VOICE)).containsExactly("Ann")
        assertThat(a.told(Kind.VOICE)).containsExactly("Sam")
        assertThat(b.told(Kind.VOICE)).containsExactly("Ann", "Sam").inOrder()
        for (one in listOf(hub, b)) assertThat(one.told(Kind.VIDEO)).containsExactly("Ann")
        // And of nothing else.
        assertThat(all.map { it.voiced.size }).containsExactly(2, 1, 3).inOrder()
        for (one in all) for ((note, ago) in one.voiced) {
            assertThat(note.contactId).isEqualTo(one.group)
            assertThat(note.whole && note.seq != 0L).isTrue()
            assertThat(ago).isIn(-1_000L..10_000L)
        }
    }

    @Test fun `how long ago it was posted hangs on nobody's clock`() = test {
        val (hub, a, b) = together("Ann", "Bob")
        // The host's is a year behind, and that of Bob a year ahead.
        val year = 365 * 24 * HOUR
        hub.phone.clock -= year; b.phone.clock += year
        a.speak("now")
        until { hub.voiced.size == 1 && b.voiced.size == 1 }
        assertThat(b.voiced.single().second).isIn(-1_000L..10_000L)
        b.off()
        a.speak("missed")
        until { hub.voiced.size == 2 }
        hub.phone.clock += 5 * 60_000L
        b.phone.clock -= 2 * year
        b.on()
        until { b.voiced.size == 2 }
        // Bob was away for five minutes by the host's word, though by his own clock it is two years earlier.
        assertThat(b.voiced.last().second).isIn(299_000L..310_000L)
    }

    @Test fun `a phone that starts again is not told of what it had`() = test {
        val (hub, a, b) = together("Ann", "Bob")
        a.speak("one")
        until { hub.voiced.size == 1 && b.voiced.size == 1 }
        until { hub.owed().isEmpty() }
        b.off(); hub.off()
        val hub2 = hub.again().on(); val b2 = b.again().on()
        a.speak("two")
        until { hub2.voiced.isNotEmpty() && b2.voiced.isNotEmpty() }
        delay(50)
        for (one in listOf(hub2, b2)) assertThat(one.voiced.map { String(one.engine.notes.audio(it.first.id).first()) }).containsExactly("two 0")
    }
}
