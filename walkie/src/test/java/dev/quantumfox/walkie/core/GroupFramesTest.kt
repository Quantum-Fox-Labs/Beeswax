package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.util.Base64
import kotlin.random.Random

class GroupFramesTest : PhonesTest() {

    private val token = "00112233445566778899aabbccddeeff"
    private val id = "8000000000000001"
    private val way = Invite(Base32.encode(Random(1).nextBytes(35)) + ".onion", Random(2).nextBytes(32), 1_800_000_000_000)
    private val people = listOf(
        GroupFrames.Person(0, "Sam", host = true), GroupFrames.Person(65_535, "Žluťoučký 🐝", incognito = true), GroupFrames.Person(7, "Ann (2)"),
    )
    private val group = GroupFrames.Group("Hiking", 7, people, mayAsk = true, queue = false, full = true)
    private val offer = GroupFrames.Offer(
        id, Kind.FILE, 300, agoMs = 90_000, postedAgoMs = 400, order = 1_800_000_000_001, author = 65_535, authorName = "Žluťoučký 🐝",
        size = 3_000_000, fileName = "Žluť.pdf",
    )
    private val askKeys = Random(3).nextBytes(1_249)
    private val sealed = Random(4).nextBytes(1_245)

    private val invited = listOf(GroupFrames.Invited(token, true, "Hiking"), GroupFrames.Invited(token, false, "Žluťoučký 🐝"))
    private val replies = GroupFrames.Step.entries.map { GroupFrames.Reply(token, it, way.takeIf { _ -> it == GroupFrames.Step.WAY_IN }) }
    private val hellos = listOf(GroupFrames.Hello("Ann", false), GroupFrames.Hello("Žluťoučký 🐝", true), GroupFrames.Hello("Ann", true, hearsLive = true))
    private val groups = listOf(group, group.copy(mayAsk = false, queue = true, full = false), group.copy(people = emptyList()), group.copy(missed = 1_800_000_000_000))
    private val offers = Kind.entries.filter { it != Kind.FILE }.map { offer.copy(kind = it, lengthMs = 9_000, size = 0, fileName = "") } + offer
    private val asks = GroupFrames.What.entries.map {
        GroupFrames.Ask(id, it, 7, when (it) { GroupFrames.What.ASK -> askKeys; GroupFrames.What.ALLOW -> sealed; else -> Frame.EMPTY })
    }
    private val outs = GroupFrames.Why.entries.map { GroupFrames.Out(it) }
    private val lives = listOf(
        GroupFrames.Live.Begun(id, Kind.VOICE, Quality.STANDARD, 65_535), GroupFrames.Live.Begun(id, Kind.VIDEO, Quality.HIGH, 7, format = 1),
        GroupFrames.Live.Whole(id, 1_100), GroupFrames.Live.Cut(id), GroupFrames.Live.Gone(id), GroupFrames.Live.Have(id, 0),
    )
    private val pieces = GroupFrames.Live.Pieces(id, 300, listOf(byteArrayOf(1, 2), ByteArray(300) { it.toByte() }, byteArrayOf(3)), ask = true)

    /** One of each, and what reads it. */
    private val all: List<Pair<Frame, (ByteArray) -> Any?>> =
        invited.map { it.frame()!! to GroupFrames.Invited::of } +
            replies.map { it.frame()!! to GroupFrames.Reply::of } +
            hellos.map { it.frame()!! to GroupFrames.Hello::of } +
            groups.map { it.frame()!! to GroupFrames.Group::of } +
            offers.map { it.frame()!! to GroupFrames.Offer::of } +
            asks.map { it.frame()!! to GroupFrames.Ask::of } +
            outs.map { it.frame()!! to GroupFrames.Out::of } +
            lives.map { it.frame()!! to GroupFrames.Live::of }
    private val readers = all.map { it.second }.distinct() + GroupFrames.Talking::of

    private fun bytes(size: Int, fill: ByteBuffer.() -> Unit) = ByteBuffer.allocate(size).apply(fill).array()
    private fun raw(name: String) = name.toByteArray().let { byteArrayOf(it.size.toByte()) + it }

    @Test fun `every frame comes back as it went`() {
        for (it in invited) assertThat(GroupFrames.Invited.of(it.frame()!!.body)).isEqualTo(it)
        for (it in hellos) assertThat(GroupFrames.Hello.of(it.frame()!!.body)).isEqualTo(it)
        for (it in groups) assertThat(GroupFrames.Group.of(it.frame()!!.body)).isEqualTo(it)
        for (it in offers) assertThat(GroupFrames.Offer.of(it.frame()!!.body)).isEqualTo(it)
        for (it in outs) assertThat(GroupFrames.Out.of(it.frame()!!.body)).isEqualTo(it)
        for (it in listOf(emptyList(), listOf(7), listOf(0, 65_535, 300)))
            assertThat(GroupFrames.Talking.of(GroupFrames.Talking(it).frame()!!.body)!!.numbers).isEqualTo(it)
        for (it in lives) assertThat(GroupFrames.Live.of(it.frame()!!.body)).isEqualTo(it)
        (GroupFrames.Live.of(pieces.frame()!!.body) as GroupFrames.Live.Pieces).let { back ->
            assertThat(listOf(back.id, back.from, back.ask)).isEqualTo(listOf(id, 300, true))
            assertThat(back.pieces.map { it.toList() }).isEqualTo(pieces.pieces.map { it.toList() })
        }
        for (it in replies) {
            val back = GroupFrames.Reply.of(it.frame()!!.body)!!
            assertThat(back.token).isEqualTo(token)
            assertThat(back.step).isEqualTo(it.step)
            assertThat(back.wayIn?.bytes()).isEqualTo(it.wayIn?.bytes())
            assertThat(back.wayIn?.hybrid).isEqualTo(it.wayIn?.hybrid)
        }
        for (it in asks) {
            val back = GroupFrames.Ask.of(it.frame()!!.body)!!
            assertThat(listOf(back.id, back.what, back.other)).isEqualTo(listOf(id, it.what, 7))
            assertThat(back.rest).isEqualTo(it.rest)
        }
    }

    /** As in docs/GROUPS.md. Another version reads these, so they are written out here once more. */
    @Test fun `the bytes are where the design has them`() {
        val t = ByteArray(16) { (it * 17).toByte() }
        fun of(frame: Frame?) = frame!!.type.code.toInt() to frame.body.toList()
        fun by(code: Int, body: ByteArray) = code to body.toList()
        assertThat(of(invited[0].frame())).isEqualTo(by(26, t + 1 + raw("Hiking")))
        assertThat(of(replies[0].frame())).isEqualTo(by(27, t + 1))
        assertThat(of(replies[3].frame())).isEqualTo(by(27, t + 4 + way.bytes()))
        assertThat(way.bytes()).hasLength(76)
        assertThat(of(hellos[1].frame())).isEqualTo(by(28, byteArrayOf(1, 1) + raw("Žluťoučký 🐝")))
        assertThat(of(group.frame())).isEqualTo(
            by(29, byteArrayOf(1, 5, 0, 7) + raw("Hiking") + 3 + byteArrayOf(0, 0, 2) + raw("Sam") + byteArrayOf(-1, -1, 1) + raw("Žluťoučký 🐝") + byteArrayOf(0, 7, 0) + raw("Ann (2)")),
        )
        // Eight more bytes at the end, that a version without them passes over.
        val missed = groups.last().frame()!!.body
        assertThat(missed.toList()).isEqualTo((group.frame()!!.body.also { it[1] = 13 } + bytes(8) { putLong(1_800_000_000_000) }).toList())
        assertThat(GroupFrames.Group.of(missed.dropLast(8).toByteArray().also { it[1] = 5 })).isEqualTo(group)
        assertThat(GroupFrames.Group.of(missed.dropLast(8).toByteArray() + bytes(8) { putLong(-1) })).isNull()
        val file = "Žluť.pdf".toByteArray()
        assertThat(of(offer.frame())).isEqualTo(
            by(30, bytes(52) { putLong(Long.MIN_VALUE + 1).put(5).put(2).putInt(300).putLong(90_000).putLong(400).putInt(0).putLong(3_000_000).putLong(1_800_000_000_001).putShort(-1) } +
                raw("Žluťoučký 🐝") + bytes(2) { putShort(file.size.toShort()) } + file),
        )
        assertThat(of(GroupFrames.Talking(listOf(7, 300)).frame())).isEqualTo(by(31, byteArrayOf(0, 7, 1, 44)))
        assertThat(of(asks[0].frame())).isEqualTo(by(32, bytes(11) { putLong(Long.MIN_VALUE + 1).put(1).putShort(7) } + askKeys))
        assertThat(asks.map { it.frame()!!.body.size }).isEqualTo(listOf(1_260, 1_256, 11, 11, 11))
        assertThat(outs.map { of(it.frame()) }).isEqualTo(listOf(by(33, byteArrayOf(1)), by(33, byteArrayOf(2))))
        fun live(step: Int, rest: ByteArray = ByteArray(0)) = by(34, bytes(9) { put(step.toByte()).putLong(Long.MIN_VALUE + 1) } + rest)
        assertThat(lives.map { of(it.frame()) }).isEqualTo(
            listOf(live(1, byteArrayOf(1, 2, -1, -1, 0)), live(1, byteArrayOf(2, 3, 0, 7, 1)), live(3, byteArrayOf(0, 0, 4, 76)), live(4), live(5), live(6, ByteArray(4))),
        )
        assertThat(of(pieces.copyWith(pieces.pieces.take(1)).frame())).isEqualTo(live(2, byteArrayOf(0, 0, 1, 44, 1, 0, 2, 1, 2)))
        // Three of a voice as it is sent by default, which one cell of Tor has to hold.
        assertThat(pieces.copyWith(List(3) { ByteArray(120) }).frame()!!.body).hasLength(380)
    }
    private fun GroupFrames.Live.Pieces.copyWith(pieces: List<ByteArray>, from: Int = this.from) = GroupFrames.Live.Pieces(id, from, pieces, ask)

    /** Those from before this read one bit, and say one. */
    @Test fun `an older version and this one understand each other's greeting`() {
        for (incognito in listOf(false, true)) {
            val now = GroupFrames.Hello("Ann", incognito, hearsLive = true).frame()!!.body
            val before = GroupFrames.Hello("Ann", incognito).frame()!!.body
            assertThat(before[1].toInt()).isEqualTo(if (incognito) 1 else 0)
            assertThat((now[1].toInt() and 1) != 0).isEqualTo(incognito)
            assertThat(now.toList().filterIndexed { at, _ -> at != 1 }).isEqualTo(before.toList().filterIndexed { at, _ -> at != 1 })
            assertThat(GroupFrames.Hello.of(before)!!.hearsLive).isFalse()
        }
    }

    @Test fun `cut short anywhere, none is taken for a whole one`() {
        for ((frame, read) in all) {
            assertThat(read(frame.body)).isNotNull()
            for (size in frame.body.indices) assertWithMessage("${frame.type} cut to $size").that(read(frame.body.copyOf(size))).isNull()
        }
        // This one has no end of its own, so all that shows is half a number.
        val three = GroupFrames.Talking(listOf(1, 2, 3)).frame()!!.body
        assertThat(three.indices.map { GroupFrames.Talking.of(three.copyOf(it))?.numbers?.size }).isEqualTo(listOf(0, null, 1, null, 2, null))
        // Nor has this one, and none of what is in it is half there.
        val some = pieces.frame()!!.body
        val ends = mapOf(18 to 1, 320 to 2)
        for (size in some.indices) assertWithMessage("cut to $size").that((GroupFrames.Live.of(some.copyOf(size)) as GroupFrames.Live.Pieces?)?.pieces?.size).isEqualTo(ends[size])
    }

    @Test fun `what a newer version adds at the end is passed over`() {
        for ((frame, read) in all) {
            val more = read(frame.body + ByteArray(5) { 9 })
            assertWithMessage("${frame.type}").that(more).isNotNull()
            if (more !is GroupFrames.Reply && more !is GroupFrames.Ask) assertThat(more).isEqualTo(read(frame.body))
        }
        val later = hellos[0].frame()!!.body.also { it[0] = 2 }
        assertThat(GroupFrames.Hello.of(later)).isEqualTo(hellos[0])
    }

    /** What comes out of any of them can be said again, so nothing senseless got through. */
    private fun survives(read: (ByteArray) -> Any?, body: ByteArray): Boolean {
        val out = read(body) ?: return false
        val again = when (out) {
            is GroupFrames.Invited -> out.frame()
            is GroupFrames.Reply -> out.frame()
            is GroupFrames.Hello -> out.frame()
            is GroupFrames.Group -> out.frame()
            is GroupFrames.Offer -> out.frame()
            is GroupFrames.Talking -> out.frame()
            is GroupFrames.Ask -> out.frame()
            is GroupFrames.Out -> out.frame()
            is GroupFrames.Live -> out.frame()
            else -> error("Which is this?")
        }
        // Letters that are none come back longer than they went, which can be more than fits.
        if (again == null) assertThat(body.size).isGreaterThan(MOST_BODY / 3)
        return true
    }

    @Test fun `bytes by chance never throw`() {
        val random = Random(26)
        for (read in readers) {
            repeat(20_000) { survives(read, random.nextBytes(random.nextInt(0, 90))) }
            repeat(300) { survives(read, random.nextBytes(random.nextInt(0, MOST_BODY + 1))) }
        }
    }

    @Test fun `a good frame with some bytes changed never throws`() {
        val random = Random(33)
        var taken = 0
        for ((frame, read) in all) repeat(3_000) {
            val body = frame.body.copyOf()
            repeat(random.nextInt(1, 4)) { body[random.nextInt(body.size.coerceAtMost(80))] = random.nextInt().toByte() }
            if (survives(read, body)) taken++
        }
        // Or it would only have been about the first byte or two.
        assertThat(taken).isGreaterThan(10_000)
    }

    @Test fun `what makes no sense is not taken`() {
        fun offerWith(at: Int, fill: ByteBuffer.() -> Unit) =
            GroupFrames.Offer.of(offer.frame()!!.body.also { ByteBuffer.wrap(it).position(at); ByteBuffer.wrap(it, at, it.size - at).fill() })
        assertThat(offerWith(8) { put(0) }).isNull()
        assertThat(offerWith(8) { put(6) }).isNull()
        assertThat(offerWith(9) { put(9) }).isNull()
        assertThat(offerWith(10) { putInt(0) }).isNull()
        assertThat(offerWith(10) { putInt(-1) }).isNull()
        assertThat(offerWith(30) { putInt(-1) }).isNull()
        assertThat(offerWith(34) { putLong(-1) }).isNull()
        assertThat(offerWith(42) { putLong(-1) }).isNull()
        // A clock that was put right is no reason to lose a message.
        assertThat(offerWith(14) { putLong(-5) }!!.agoMs).isEqualTo(0)
        assertThat(offerWith(22) { putLong(Long.MAX_VALUE) }!!.postedAgoMs).isEqualTo(365 * 24 * 60 * 60 * 1000L)
        // Nor is a file shown as larger than any can be.
        assertThat(offerWith(34) { putLong(Long.MAX_VALUE) }!!.size).isEqualTo(NoteBook.FILE_MOST)
        assertThat(offer.copy(size = Long.MAX_VALUE).frame()!!.body).isEqualTo(offer.copy(size = NoteBook.FILE_MOST.toLong()).frame()!!.body)

        fun invited(state: Int) = GroupFrames.Invited.of(ByteArray(16) + state.toByte() + raw("Hiking"))
        assertThat(invited(1)).isNotNull()
        assertThat(invited(2)).isNull()
        assertThat(invited(-1)).isNull()
        for (code in listOf(0, 8, -1)) assertThat(GroupFrames.Reply.of(ByteArray(16) + code.toByte() + way.bytes())).isNull()
        assertThat(GroupFrames.Reply.of(ByteArray(16) + 4 + way.bytes().also { it[40] = (it[40] + 1).toByte() })).isNull()
        for (code in listOf(0, 6)) assertThat(GroupFrames.Ask.of(ByteArray(8) + code.toByte() + ByteArray(1_300))).isNull()
        for (code in listOf(0, 3)) assertThat(GroupFrames.Out.of(byteArrayOf(code.toByte()))).isNull()
        assertThat(GroupFrames.Hello.of(byteArrayOf(0, 0) + raw("Ann"))).isNull()
        fun live(vararg about: Int) = GroupFrames.Live.of(ByteArray(9).also { it[0] = about[0].toByte() } + about.drop(1).map { it.toByte() })
        assertThat(live(1, 1, 2, 0, 7, 0)).isNotNull()
        // Only what is heard comes like this.
        for (kind in listOf(0, 3, 4, 5, 6)) assertThat(live(1, kind, 2, 0, 7, 0)).isNull()
        assertThat(live(1, 1, 9, 0, 7, 0)).isNull()
        for (step in listOf(0, 7, -1)) assertThat(live(step, 0, 0, 0, 1, 1, 0, 1, 5)).isNull()
        assertThat(live(2, 0, 0, 0, 0, 0, 0, 1, 5)).isNotNull()
        assertThat(live(2, -1, 0, 0, 0, 0, 0, 1, 5)).isNull()
        assertThat(live(2, 0, 0, 0, 0, 0)).isNull()
        assertThat(live(2, 0, 0, 0, 0, 0, 0, 0)).isNull()
        assertThat(live(3, 0, 0, 0, 0)).isNull()
        assertThat(live(3, -1, 0, 0, 0)).isNull()
        assertThat(live(6, -1, 0, 0, 0)).isNull()
        // Two with one number.
        assertThat(GroupFrames.Group.of(byteArrayOf(1, 0, 0, 1) + raw("Hiking") + 2 + byteArrayOf(0, 1, 2) + raw("Sam") + byteArrayOf(0, 1, 0) + raw("Ann"))).isNull()
        for (read in readers) assertThat(read(ByteArray(MOST_BODY + 1))).isNull()
    }

    @Test fun `written out, none says who or what it is about`() {
        val talking = GroupFrames.Talking(listOf(7, 65_535))
        assertThat((invited + hellos + people + group + offers + talking + lives + pieces).map { "$it" }.distinct()).containsExactly(
            "Invited(open=true)", "Invited(open=false)", "Hello", "Person", "Group",
            "Offer(VOICE)", "Offer(VIDEO)", "Offer(PHOTO)", "Offer(TEXT)", "Offer(FILE)", "Talking", "Live",
        )
        for (it in replies + asks) assertThat("$it").doesNotContain(if (it is GroupFrames.Reply) token else id)
    }

    @Test fun `what cannot be said gives no frame`() {
        assertThat(GroupFrames.Talking(List(MOST_BODY / 2) { 1 }).frame()).isNotNull()
        assertThat(GroupFrames.Talking(List(MOST_BODY / 2 + 1) { 1 }).frame()).isNull()
        assertThat(offer.copy(fileName = "n".repeat(MOST_BODY)).frame()).isNull()
        assertThat(offer.copy(fileName = "n".repeat(65_536)).frame()).isNull()
        assertThat(group.copy(people = List(300) { GroupFrames.Person(it, "A") }).frame()).isNull()
        assertThat(group.copy(people = List(20) { GroupFrames.Person(it, "語".repeat(40)) }).frame()).isNull()
        assertThat(group.copy(people = listOf(people[0], people[0])).frame()).isNull()
        assertThat(group.copy(you = 65_536).frame()).isNull()
        assertThat(group.copy(you = -1).frame()).isNull()
        assertThat(GroupFrames.Hello("\u202e \n", false).frame()).isNull()
        for (bad in listOf("", "8", id + "00", "800000000000000g", "80000000000000é1", "8000000000 00001")) assertThat(offer.copy(id = bad).frame()).isNull()
        assertThat(offer.copy(packets = 0).frame()).isNull()
        assertThat(offer.copy(size = -1).frame()).isNull()
        for (kind in listOf(Kind.PHOTO, Kind.TEXT, Kind.FILE)) assertThat(GroupFrames.Live.Begun(id, kind, Quality.STANDARD, 7).frame()).isNull()
        assertThat(GroupFrames.Live.Begun(id, Kind.VOICE, Quality.STANDARD, 65_536).frame()).isNull()
        assertThat(pieces.copyWith(listOf(ByteArray(NoteBook.PIECE))).frame()).isNotNull()
        for (bad in listOf(emptyList(), listOf(ByteArray(0)), listOf(ByteArray(NoteBook.PIECE + 1)), List(2) { ByteArray(NoteBook.PIECE) })) assertThat(pieces.copyWith(bad).frame()).isNull()
        assertThat(pieces.copyWith(pieces.pieces, from = -1).frame()).isNull()
        assertThat(GroupFrames.Live.Whole(id, 0).frame()).isNull()
        assertThat(GroupFrames.Live.Have("8", 1).frame()).isNull()
        for (what in GroupFrames.What.entries) assertThat(GroupFrames.Ask(id, what, 7, ByteArray(what.bytes + 1)).frame()).isNull()
        assertThat(GroupFrames.Reply(token, GroupFrames.Step.WAY_IN).frame()).isNull()
        assertThat(GroupFrames.Reply(token, GroupFrames.Step.HERE, way).frame()).isNull()
        for (address in listOf("", "x.onion", "1" + way.address.drop(1), "a".repeat(62)))
            assertThat(GroupFrames.Reply(token, GroupFrames.Step.WAY_IN, Invite(address, way.secret, 0)).frame()).isNull()
        assertThat(GroupFrames.Reply(token, GroupFrames.Step.WAY_IN, Invite(way.address, ByteArray(31), 0)).frame()).isNull()
    }

    @Test fun `ten people with the longest names go into one frame`() {
        for (letter in listOf("n", "ž", "語", "🐝")) {
            // As many of each as a name may have, in letters or in bytes.
            val longest = cleanName(letter.repeat(60))!!
            val ten = group.copy(name = longest, people = List(10) { GroupFrames.Person(it, longest, incognito = true) })
            val frame = ten.frame()!!
            assertThat(frame.body.size).isLessThan(MOST_BODY)
            assertThat(GroupFrames.Group.of(frame.body)).isEqualTo(ten)
            if (letter == "語") assertThat(frame.body.size).isEqualTo(5 + 121 + 10 * (3 + 121))
        }
        // And an offer with all of it at its longest.
        val file = "語".repeat(200) + "." + "語".repeat(20)
        val longest = offer.copy(authorName = "語".repeat(40), fileName = fileName(file))
        assertThat(GroupFrames.Offer.of(longest.frame()!!.body)).isEqualTo(longest)
    }

    @Test fun `the longest body still goes through the seal`() {
        val out = ByteArrayOutputStream()
        val frame = GroupFrames.Talking(List(MOST_BODY / 2) { 1 }).frame()!!
        FrameWriter(out, ByteArray(32)).write(Frame(frame.type, frame.body + 0))
        assertThat(FrameReader(ByteArrayInputStream(out.toByteArray()), ByteArray(32)).read()!!.body).hasLength(MOST_BODY)
        assertThat(MOST_BODY).isEqualTo(2_031)
    }

    // ---- names ----

    @Test fun `a name is one line of what can be seen`() {
        assertThat(cleanName("Ann")).isEqualTo("Ann")
        assertThat(cleanName("  Ann \t\u00a0 Lee\u3000")).isEqualTo("Ann Lee")
        assertThat(cleanName("Ann\nLee\r\nfrom\u2028next\u2029door")).isEqualTo("Ann Lee from next door")
        assertThat(cleanName("A\u0000n\u0007n\u007f\u0085")).isEqualTo("Ann")
        // Written from right to left, isolated, joined, or marked in ways that do not show.
        assertThat(cleanName("\u202eAnn\u202c \u2066L\u200be\u200de\u2069\ufeff\u200f")).isEqualTo("Ann Lee")
        assertThat(cleanName("Ann\u3164\u2800\ufe0f\udb40\udc41\udb40\udd00")).isEqualTo("Ann")
        assertThat(cleanName("A\ud83dnn\udc1d")).isEqualTo("Ann")
        assertThat(cleanName("שרה 🐝")).isEqualTo("שרה 🐝")
        for (nothing in listOf("", " ", "\n", "\u202e", "\u200b\u3164 \u00a0", "\ud83d")) assertThat(cleanName(nothing)).isNull()
    }

    /** All that Unicode wants drawn as nothing (Default_Ignorable_Code_Point), in use so far or not. */
    @Test fun `nothing that is never drawn is left in a name`() {
        val undrawn = listOf(
            0xad..0xad, 0x34f..0x34f, 0x61c..0x61c, 0x115f..0x1160, 0x17b4..0x17b5, 0x180b..0x180f, 0x200b..0x200f, 0x202a..0x202e,
            0x2060..0x206f, 0x3164..0x3164, 0xfe00..0xfe0f, 0xfeff..0xfeff, 0xffa0..0xffa0, 0xfff0..0xfff8, 0x1bca0..0x1bca3,
            0x1d173..0x1d17a, 0xe0000..0xe0fff,
        )
        for (letter in undrawn.flatten()) assertWithMessage("%s", letter.toString(16)).that(cleanName("Sam" + String(Character.toChars(letter)))).isEqualTo("Sam")
        assertThat(nameAmong(cleanName("Sam\u2065")!!, listOf("Sam"))).isEqualTo("Sam (2)")
        // Not in use either, but it may be an emoji that this phone does not know yet.
        val newer = "Sam " + String(Character.toChars(0x1faff))
        assertThat(cleanName(newer)).isEqualTo(newer)
    }

    @Test fun `a name is not too long, and no letter is cut in two`() {
        assertThat(cleanName("n".repeat(41))).isEqualTo("n".repeat(40))
        assertThat(cleanName("語".repeat(41))).isEqualTo("語".repeat(40))
        assertThat(cleanName("🐝".repeat(41))).isEqualTo("🐝".repeat(30))
        assertThat(cleanName("n".repeat(39) + "  n")).isEqualTo("n".repeat(39))
    }

    @Test fun `whatever is said as a name, it is fit after one time`() {
        val random = Random(40)
        val some = listOf("a", " ", "\n", "é", "語", "🐝", "\u202e", "\u200d", "\u3164", "\ud83d", "\udc1d", "\u0301", "\u2028", "\u0000")
        repeat(20_000) {
            val said = List(random.nextInt(0, 80)) { some.random(random) }.joinToString("")
            val name = cleanName(said) ?: return@repeat
            assertThat(cleanName(name)).isEqualTo(name)
            assertThat(name.codePointCount(0, name.length)).isAtMost(40)
            assertThat(name.toByteArray().size).isAtMost(120)
            assertThat(String(name.toByteArray())).isEqualTo(name)
            assertThat(name.any { it.isISOControl() || it.category == CharCategory.FORMAT || it in "\u2028\u2029" }).isFalse()
        }
    }

    @Test fun `somebody whose name is in use gets a number behind it`() {
        assertThat(nameAmong("Ann", listOf("Sam"))).isEqualTo("Ann")
        assertThat(nameAmong("Ann", listOf("Sam", "Ann"))).isEqualTo("Ann (2)")
        assertThat(nameAmong("Ann", listOf("Ann", "Ann (2)"))).isEqualTo("Ann (3)")
        assertThat(nameAmong("Ann (2)", listOf("Ann", "Ann (2)"))).isEqualTo("Ann (2) (2)")
        // They look alike, or nearly.
        assertThat(nameAmong("ANN", listOf("Ann"))).isEqualTo("ANN (2)")
        assertThat(nameAmong("Ａnn", listOf("Ann"))).isEqualTo("Ａnn (2)")
        assertThat(nameAmong("Zoe\u0301", listOf("Zo\u00e9"))).isEqualTo("Zoe\u0301 (2)")
        // The number has to be within what the other phones leave of a name.
        for (letter in listOf("n", "語", "🐝")) {
            val used = ArrayList<String>()
            repeat(12) { used += nameAmong(cleanName(letter.repeat(50))!!, used) }
            assertThat(used.toSet()).hasSize(12)
            assertThat(used.map(::cleanName)).isEqualTo(used)
            assertThat(used.last()).endsWith(" (12)")
        }
    }

    // ---- ids ----

    @Test fun `a note gets an id of its own from every line`() {
        val here = hereId("0011223344556677", id)
        assertThat(here).matches("[0-9a-f]{16}")
        assertThat(hereId("0011223344556677", id)).isEqualTo(here)
        assertThat(here).isNotEqualTo(id)
        assertThat(hereId("0011223344556678", id)).isNotEqualTo(here)
        assertThat(hereId("0011223344556677", "8000000000000002")).isNotEqualTo(here)
        // Notes are kept under these, so they must not change from one version to the next.
        assertThat(here).isEqualTo("637af7f66e5278df")
    }

    // ---- the one-time link ----

    @Test fun `a way into a group survives being sent in a sentence`() {
        val link = way.encodeForGroup()
        assertThat(link).isEqualTo("beeswax://group/" + Base64.getUrlEncoder().withoutPadding().encodeToString(way.bytes()) + ".2")
        val back = Invite.parseForGroup("Come in: $link. Bye")!!
        assertThat(back.address).isEqualTo(way.address)
        assertThat(back.secret).isEqualTo(way.secret)
        assertThat(back.expiresAtMs).isEqualTo(way.expiresAtMs)
        assertThat(back.hybrid).isTrue()
        for (size in link.indices) assertThat(Invite.parseForGroup(link.take(size))).isNull()
        val i = Invite.GROUP_PREFIX.length + 20
        assertThat(Invite.parseForGroup(link.replaceRange(i, i + 1, if (link[i] == 'A') "B" else "A"))).isNull()
    }

    @Test fun `a contact's invite and a way into a group are never taken for each other`() {
        for (hybrid in listOf(true, false)) {
            val contact = Invite(way.address, way.secret, way.expiresAtMs, hybrid)
            assertThat(Invite.parseForGroup(contact.encode())).isNull()
            assertThat(Invite.parse(contact.encodeForGroup())).isNull()
        }
        // Both in one message: each finds its own.
        val other = Invite(way.address, ByteArray(32), way.expiresAtMs)
        for (text in listOf(way.encode() + " " + other.encodeForGroup(), other.encodeForGroup() + way.encode())) {
            assertThat(Invite.parse(text)!!.secret).isEqualTo(way.secret)
            assertThat(Invite.parseForGroup(text)!!.secret).isEqualTo(other.secret)
        }
    }

    // ---- what is heeded ----

    @Test fun `it is settled for every frame who may say it in a group`() {
        // h: the host, m: a member.
        val may = mapOf(
            1 to "hm", 2 to "hm", 3 to "m", 4 to "m", 5 to "m", 6 to "hm", 7 to "hm", 8 to "m", 9 to "hm", 10 to "hm", 11 to "hm",
            13 to "", 14 to "", 15 to "h", 16 to "h", 17 to "m", 18 to "h", 19 to "m", 20 to "", 21 to "m", 22 to "m", 23 to "m", 24 to "h", 25 to "m",
            26 to "", 27 to "", 28 to "m", 29 to "h", 30 to "h", 31 to "h", 32 to "hm", 33 to "h", 34 to "hm",
        )
        for (code in 1..34) {
            val type = FrameType.of(code.toByte())
            if (code == 12) { assertThat(type).isNull(); continue }
            val said = (if (GroupFrames.permitted(type!!, fromHost = true)) "h" else "") + if (GroupFrames.permitted(type, fromHost = false)) "m" else ""
            assertWithMessage("$code $type").that(said).isEqualTo(may.getValue(code))
        }
        assertThat(FrameType.entries.map { it.code.toInt() }).isEqualTo((1..34) - 12)
    }

    @Test fun `on a contact's line all of them are passed over`() = test {
        withPeer { phone, peer ->
            peer.answers()
            val before = phone.only.contact
            for ((frame, _) in all) peer.say(frame.type, frame.body)
            for (code in 26..34) { peer.say(FrameType.of(code.toByte())!!); peer.say(FrameType.of(code.toByte())!!, ByteArray(MOST_BODY)) }
            assertThat(peer.answers()).isEmpty()
            assertThat(phone.only.contact).isEqualTo(before)
            assertThat(phone.only.status).isEqualTo(LinkStatus.CONNECTED)
            assertThat(phone.engine.notes.of(id)).isNull()
        }
    }
}
