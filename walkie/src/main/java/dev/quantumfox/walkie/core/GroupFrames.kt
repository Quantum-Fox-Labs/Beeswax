package dev.quantumfox.walkie.core

import java.io.ByteArrayOutputStream
import java.io.DataOutputStream
import java.nio.BufferUnderflowException
import java.nio.ByteBuffer
import java.security.MessageDigest
import java.text.Normalizer
import java.util.Locale

/**
 * What is said about groups, there and back. All of it comes from phones that are not to be trusted,
 * so whatever is short, too long or makes no sense is null and never an exception: one of those would
 * end more than the line it came by. What a newer version adds at the end is passed over.
 * Nor does building one throw: what cannot be said or does not fit gives null.
 *
 * Ids and tokens are written out in hexadecimal, as everywhere in the app. Names come out of
 * [cleanName] on both sides.
 *
 * What would be written out with a name, an id, a token or how many people there are says less of
 * itself, or that would be in the log as soon as somebody puts one of these into a line there.
 */
object GroupFrames {

    /** To a contact: there is a group called [name], or it is no longer [open] to them. The token stands for this one asking. */
    data class Invited(val token: String, val open: Boolean, /** Of one that is over nobody may know it any more, and then it is empty. */ val name: String) {
        fun frame(): Frame? = build(FrameType.GROUP_INVITE) {
            hex(token, TOKEN_BYTES)
            writeByte(if (open) 1 else 0)
            if (open || name.isNotEmpty()) name(name) else writeByte(0)
        }

        override fun toString() = "Invited(open=$open)"

        companion object {
            fun of(body: ByteArray): Invited? = read(body) {
                val token = hex(TOKEN_BYTES)
                val state = get().toInt()
                if (state !in 0..1) return null
                Invited(token, state == 1, name() ?: if (state == 0) "" else return null)
            }
        }
    }

    /** What can be said about an invite between two contacts. */
    enum class Step(val code: Byte) {
        /** From the invited. It is written down here, or so is that it was taken back. */
        HERE(1),
        NO(2),
        LET_ME_IN(3),
        /** From the host, with the way in. */
        WAY_IN(4),
        /** There is no such invite, or no longer. */
        CLOSED(5),
        /** No place just now. The invite stays. */
        FULL(6),
        /** The [NO] has been written down, or the [ALREADY]. */
        NOTED(7),
        /** From the invited: they are in that group, by another way. Answered as a [NO]. 8 is not in use. */
        ALREADY(9);

        val fromHost get() = this == WAY_IN || this == CLOSED || this == FULL || this == NOTED
    }

    /** [wayIn] comes with a [Step.WAY_IN] and with nothing else. */
    class Reply(val token: String, val step: Step, val wayIn: Invite? = null) {
        fun frame(): Frame? = build(FrameType.GROUP_REPLY) {
            require((step == Step.WAY_IN) == (wayIn != null))
            hex(token, TOKEN_BYTES)
            writeByte(step.code.toInt())
            wayIn?.let {
                require(it.address.length == ADDRESS_LETTERS && it.address.endsWith(".onion") && it.secret.size == Invite.SECRET_BYTES)
                write(it.bytes())
            }
        }

        companion object {
            private const val ADDRESS_LETTERS = 62

            fun of(body: ByteArray): Reply? = read(body) {
                val token = hex(TOKEN_BYTES)
                val code = get()
                val step = Step.entries.firstOrNull { it.code == code } ?: return null
                Reply(token, step, if (step == Step.WAY_IN) Invite.of(bytes(Invite.BYTES)) ?: return null else null)
            }
        }
    }

    /** From a member, first on every line. [hearsLive]: their version takes what is said as it is said, whatever they have chosen. */
    data class Hello(val name: String, val incognito: Boolean, val hearsLive: Boolean = false) {
        fun frame(): Frame? = build(FrameType.GROUP_HELLO) {
            writeByte(VERSION)
            writeByte((if (incognito) 1 else 0) or (if (hearsLive) 2 else 0))
            name(name)
        }

        override fun toString() = "Hello"

        companion object {
            fun of(body: ByteArray): Hello? = read(body) {
                if (!known()) return null
                val flags = get().toInt()
                Hello(name() ?: return null, (flags and 1) != 0, (flags and 2) != 0)
            }
        }
    }

    data class Person(val number: Int, val name: String, val incognito: Boolean = false, val host: Boolean = false) {
        override fun toString() = "Person"
    }

    /** The group as its host has it. [you] is the number of whoever is told. */
    data class Group(
        val name: String,
        val you: Int,
        val people: List<Person>,
        /** Members may ask one another to connect. */
        val mayAsk: Boolean,
        val queue: Boolean,
        /** The host's phone has no room for more just now. */
        val full: Boolean = false,
        /** The place of the last message that did not wait for whoever is told; 0 if all have. Said every time, so it need not be answered. */
        val missed: Long = 0,
        /** The numbers of those who were there incognito and have gone, and of whom something still waits for whoever is told: they may never have seen them. */
        val gone: Set<Int> = emptySet(),
    ) {
        fun frame(): Frame? = build(FrameType.GROUP_IS) {
            require(missed >= 0 && gone.size <= 0xff)
            writeByte(VERSION)
            writeByte((if (mayAsk) 1 else 0) or (if (queue) 2 else 0) or (if (full) 4 else 0) or (if (missed != 0L) 8 else 0) or (if (gone.isNotEmpty()) 16 else 0))
            number(you)
            name(name)
            require(people.size <= 0xff && people.eachOnce())
            writeByte(people.size)
            for (person in people) {
                number(person.number)
                writeByte((if (person.incognito) 1 else 0) or (if (person.host) 2 else 0))
                name(person.name)
            }
            if (missed != 0L) writeLong(missed)
            if (gone.isNotEmpty()) { writeByte(gone.size); gone.sorted().forEach { number(it) } }
        }

        override fun toString() = "Group"

        companion object {
            /** How many may be in a group is for its host to say. Here it is only what fits. */
            fun of(body: ByteArray): Group? = read(body) {
                if (!known()) return null
                val flags = get().toInt()
                val you = number()
                val name = name() ?: return null
                val people = List(get().toInt() and 0xff) {
                    val number = number()
                    val about = get().toInt()
                    Person(number, name() ?: return null, incognito = (about and 1) != 0, host = (about and 2) != 0)
                }
                if (!people.eachOnce()) return null
                val missed = if ((flags and 8) != 0) long else 0
                if (missed < 0) return null
                val gone = if ((flags and 16) != 0) List(get().toInt() and 0xff) { number() }.toSet() else emptySet()
                Group(name, you, people, mayAsk = (flags and 1) != 0, queue = (flags and 2) != 0, full = (flags and 4) != 0, missed, gone)
            }

            /** With one number twice, nobody could say whose a message is. */
            private fun List<Person>.eachOnce() = distinctBy { it.number }.size == size
        }
    }

    /** "Do you have this?", for every kind of note, since it is also said who it is from. */
    data class Offer(
        /** The host's id for it. In the author's own copy the one that the author gave it. */
        val id: String,
        val kind: Kind,
        /** In all. How many are too many for a note of its kind is for the [NoteBook] to say. */
        val packets: Int,
        /** Since the button went down, for the time that is shown. */
        val agoMs: Long,
        /** Since it was its turn, for whether it still plays by itself. It can have waited long for that. */
        val postedAgoMs: Long,
        /** Its place among the others: the higher, the later. */
        val order: Long,
        val author: Int,
        /** As it was then. They may be gone, or have another name by now. */
        val authorName: String,
        val quality: Quality = Quality.STANDARD,
        /** Of a video. */
        val lengthMs: Int = 0,
        /** Of a file, like [fileName]. */
        val size: Long = 0,
        val fileName: String = "",
    ) {
        fun frame(): Frame? = build(FrameType.GROUP_OFFER) {
            require(packets > 0 && lengthMs >= 0 && size >= 0 && order >= 0)
            hex(id, ID_BYTES)
            writeByte(codeOf(kind))
            writeByte(quality.code.toInt())
            writeInt(packets)
            writeLong(agoMs.coerceIn(0, MOST_AGO_MS))
            writeLong(postedAgoMs.coerceIn(0, MOST_AGO_MS))
            writeInt(lengthMs.coerceAtMost(MOST_LENGTH_MS))
            writeLong(size.coerceAtMost(MOST_SIZE))
            writeLong(order)
            number(author)
            name(authorName)
            val file = (if (kind == Kind.FILE) fileName else "").toByteArray()
            // More would not fit into two bytes, let alone into a frame.
            require(file.size <= MOST_BODY)
            writeShort(file.size)
            write(file)
        }

        override fun toString() = "Offer($kind)"

        companion object {
            private const val MOST_AGO_MS = 365 * 24 * 60 * 60 * 1000L
            private const val MOST_LENGTH_MS = 60_000
            private const val MOST_SIZE = NoteBook.FILE_MOST.toLong()

            fun of(body: ByteArray): Offer? = read(body) {
                val id = hex(ID_BYTES)
                val code = get().toInt()
                val kind = Kind.entries.firstOrNull { codeOf(it) == code } ?: return null
                val quality = Quality.of(get()) ?: return null
                val packets = int
                // Clocks get corrected, and a message is not to be lost over that.
                val ago = long.coerceIn(0, MOST_AGO_MS)
                val postedAgo = long.coerceIn(0, MOST_AGO_MS)
                val lengthMs = int.coerceAtMost(MOST_LENGTH_MS)
                // It is only shown. How much really comes is limited by the packets.
                val size = long.coerceAtMost(MOST_SIZE)
                val order = long
                if (packets <= 0 || lengthMs < 0 || size < 0 || order < 0) return null
                val author = number()
                val authorName = name() ?: return null
                val file = String(bytes(number()))
                Offer(
                    id, kind, packets, ago, postedAgo, order, author, authorName, quality, lengthMs, size,
                    if (kind == Kind.FILE) fileName(file) else "",
                )
            }
        }
    }

    /**
     * What the host passes on of a voice or video while it is still being said or filmed. All but [Have] are the host's to say. [id] is
     * the one it is offered by afterwards, and until then there is no note of it.
     */
    sealed class Live(private val step: Int) {
        abstract val id: String

        /** [format]: of a video, what the file is like, as with a VIDEO_LIVE. */
        data class Begun(override val id: String, val kind: Kind, val quality: Quality, val author: Int, val format: Byte = 0) : Live(1)
        /** [from]: the number of the first. [ask]: a [Have] is wanted. */
        class Pieces(override val id: String, val from: Int, val pieces: List<ByteArray>, val ask: Boolean = false) : Live(2)
        /** That was all of it. */
        data class Whole(override val id: String, val total: Int) : Live(3)
        /** No more for now. */
        data class Cut(override val id: String) : Live(4)
        /** Burned, or whoever said it is out. */
        data class Gone(override val id: String) : Live(5)
        data class Have(override val id: String, val count: Int) : Live(6)

        fun frame(): Frame? = build(FrameType.GROUP_LIVE) {
            writeByte(step)
            hex(id, ID_BYTES)
            when (val live = this@Live) {
                is Begun -> {
                    require(live.kind.isHeard)
                    writeByte(codeOf(live.kind))
                    writeByte(live.quality.code.toInt())
                    number(live.author)
                    writeByte(live.format.toInt())
                }
                is Pieces -> {
                    require(live.from >= 0 && live.pieces.isNotEmpty() && live.pieces.all { it.size in 1..NoteBook.PIECE })
                    writeInt(live.from)
                    writeByte(if (live.ask) 1 else 0)
                    live.pieces.forEach { writeShort(it.size); write(it) }
                }
                is Whole -> { require(live.total > 0); writeInt(live.total) }
                is Have -> { require(live.count >= 0); writeInt(live.count) }
                is Cut, is Gone -> Unit
            }
        }

        final override fun toString() = "Live"

        companion object {
            private val Kind.isHeard get() = this == Kind.VOICE || this == Kind.VIDEO

            fun of(body: ByteArray): Live? = read(body) {
                val step = get().toInt()
                val id = hex(ID_BYTES)
                when (step) {
                    1 -> {
                        val code = get().toInt()
                        val kind = Kind.entries.firstOrNull { it.isHeard && codeOf(it) == code } ?: return null
                        Begun(id, kind, Quality.of(get()) ?: return null, number(), get())
                    }
                    2 -> {
                        val from = int
                        val ask = get().toInt() == 1
                        // Nothing says how many there are, so one that was cut can only be told by its length.
                        val pieces = ArrayList<ByteArray>()
                        do {
                            val size = number()
                            if (size !in 1..NoteBook.PIECE) return null
                            pieces += bytes(size)
                        } while (hasRemaining())
                        if (from < 0) null else Pieces(id, from, pieces, ask)
                    }
                    3 -> int.let { if (it > 0) Whole(id, it) else null }
                    4 -> Cut(id)
                    5 -> Gone(id)
                    6 -> int.let { if (it >= 0) Have(id, it) else null }
                    else -> null
                }
            }
        }
    }

    /** Who is speaking just now, by their numbers. */
    data class Talking(val numbers: List<Int>) {
        fun frame(): Frame? = build(FrameType.GROUP_TALKING) { numbers.forEach { number(it) } }

        override fun toString() = "Talking"

        companion object {
            /** Nothing says how many there are, so half a number at the end can only be one that was cut. */
            fun of(body: ByteArray): Talking? = read(body) {
                if (body.size % 2 != 0) return null
                Talking(List(body.size / 2) { number() })
            }
        }
    }

    /** [bytes] is what comes along, always so many: see Handover for what is in them. */
    enum class What(val code: Byte, val bytes: Int = 0) {
        /** With two public keys, made for this one time. */
        ASK(1, POINT_BYTES + MlKem.PUBLIC),
        /** With the invite, sealed for them. */
        ALLOW(2, POINT_BYTES + MlKem.SEALED + Invite.BYTES + SEAL_BYTES),
        NO(3), NOT_POSSIBLE(4),
        /** Need not be said again. */
        GOT_IT(5),
    }

    /** [other] is who it is for on the way to the host, and who it is from on the way from there. */
    class Ask(val id: String, val what: What, val other: Int, val rest: ByteArray = Frame.EMPTY) {
        fun frame(): Frame? = build(FrameType.GROUP_ASK) {
            require(rest.size == what.bytes)
            hex(id, ID_BYTES)
            writeByte(what.code.toInt())
            number(other)
            write(rest)
        }

        companion object {
            fun of(body: ByteArray): Ask? = read(body) {
                val id = hex(ID_BYTES)
                val code = get()
                val what = What.entries.firstOrNull { it.code == code } ?: return null
                Ask(id, what, number(), bytes(what.bytes))
            }
        }
    }

    enum class Why(val code: Byte) { REMOVED(1), ENDED(2) }

    data class Out(val why: Why) {
        fun frame(): Frame? = build(FrameType.GROUP_OUT) { writeByte(why.code.toInt()) }

        companion object {
            fun of(body: ByteArray): Out? = read(body) {
                val code = get()
                Out(Why.entries.firstOrNull { it.code == code } ?: return null)
            }
        }
    }

    /**
     * Whether a frame is to be heeded on a group line, [fromHost] or from a member. Everything else is
     * passed over there: what only the host may say, what a changed app might try, and what would give
     * a member away or belongs between two contacts, like a ring. A picture there is only ever that of the
     * group: the host says which, and a member can do no more than ask for it.
     */
    fun permitted(type: FrameType, fromHost: Boolean): Boolean = when (type) {
        FrameType.PING, FrameType.PONG, FrameType.NOTE_HAVE, FrameType.NOTE_PART, FrameType.NOTE_BURN,
        FrameType.BURN, FrameType.BURNED, FrameType.GROUP_ASK, FrameType.GROUP_LIVE -> true

        FrameType.CAN, FrameType.CALL_AGAIN, FrameType.GROUP_IS, FrameType.GROUP_OFFER,
        FrameType.GROUP_TALKING, FrameType.GROUP_OUT, FrameType.PICTURE_IS, FrameType.PICTURE_PART -> fromHost

        FrameType.VOICE_START, FrameType.VOICE, FrameType.VOICE_END, FrameType.VIDEO_LIVE,
        FrameType.NOTE_OFFER, FrameType.VIDEO_OFFER, FrameType.PHOTO_OFFER, FrameType.TEXT_OFFER,
        FrameType.FILE_OFFER, FrameType.GROUP_HELLO, FrameType.PICTURE_WANT -> !fromHost

        FrameType.RING, FrameType.RING_ANSWER, FrameType.NOTE_FADE, FrameType.GROUP_INVITE, FrameType.GROUP_REPLY -> false
    }

    // ---- bytes ----

    /** A later one only adds at the end. */
    private const val VERSION = 1
    private const val TOKEN_BYTES = 16
    private const val ID_BYTES = 8
    private const val POINT_BYTES = 65
    private const val SEAL_BYTES = 16

    /** Not where it stands in [Kind], which is an order of its own and may change. */
    private fun codeOf(kind: Kind) = when (kind) {
        Kind.VOICE -> 1
        Kind.VIDEO -> 2
        Kind.PHOTO -> 3
        Kind.TEXT -> 4
        Kind.FILE -> 5
    }

    /** Null if something in it cannot be said, or if it would not go into one frame. */
    private inline fun build(type: FrameType, fill: DataOutputStream.() -> Unit): Frame? = try {
        ByteArrayOutputStream().also { DataOutputStream(it).fill() }.toByteArray()
            .takeIf { it.size <= MOST_BODY }?.let { Frame(type, it) }
    } catch (_: IllegalArgumentException) {
        null
    }

    private fun DataOutputStream.hex(id: String, size: Int) {
        require(id.length == 2 * size && id.all { it in '0'..'9' || it in 'a'..'f' })
        for (at in id.indices step 2) writeByte(id.substring(at, at + 2).toInt(16))
    }

    private fun DataOutputStream.number(n: Int) {
        require(n in 0..0xffff)
        writeShort(n)
    }

    private fun DataOutputStream.name(said: String) {
        val bytes = requireNotNull(cleanName(said)).toByteArray()
        writeByte(bytes.size)
        write(bytes)
    }

    /** Null as well when there is less than was looked for. */
    private inline fun <T> read(body: ByteArray, take: ByteBuffer.() -> T?): T? = try {
        if (body.size > MOST_BODY) null else ByteBuffer.wrap(body).take()
    } catch (_: BufferUnderflowException) {
        null
    }

    private fun ByteBuffer.bytes(size: Int): ByteArray {
        if (size > remaining()) throw BufferUnderflowException()
        return ByteArray(size).also { get(it) }
    }

    private fun ByteBuffer.hex(size: Int) = bytes(size).joinToString("") { "%02x".format(it) }
    private fun ByteBuffer.number() = short.toInt() and 0xffff
    private fun ByteBuffer.name(): String? = cleanName(String(bytes(get().toInt() and 0xff)))
    private fun ByteBuffer.known() = (get().toInt() and 0xff) >= VERSION
}

/**
 * What a note that came by [link] with the id [wire] is called on this phone. Its sender chose [wire],
 * and could choose one that is already in use for another conversation here, which would keep that
 * other note away. The id of a link is made by chance and never sent, so nobody can aim for this one.
 */
fun hereId(link: String, wire: String): String =
    MessageDigest.getInstance("SHA-256").digest("qfox group note$link$wire".toByteArray())
        .take(8).joinToString("") { "%02x".format(it) }

/**
 * The name of a person or a group, made fit to be shown among others: on one line, not too long, and
 * without anything that cannot be seen, which could turn the text around it or make two names look
 * alike. Null if nothing is left of it.
 */
fun cleanName(said: String): String? = cut(said, NAME_LETTERS, NAME_BYTES).ifEmpty { null }

/** [name] as it is, or with a number behind it if somebody among [used] looks the same. */
fun nameAmong(name: String, used: Collection<String>): String {
    val taken = used.mapTo(HashSet(), ::alike)
    if (alike(name) !in taken) return name
    var n = 2
    while (true) {
        val behind = " (${n++})"
        // Within the limits as a whole, or the other phones would cut off just what makes the difference.
        val other = cut(name, NAME_LETTERS - behind.length, NAME_BYTES - behind.length) + behind
        if (alike(other) !in taken) return other
    }
}

/** Large and small letters, or full-width ones, do not make another name. */
private fun alike(name: String) = Normalizer.normalize(name, Normalizer.Form.NFKC).lowercase(Locale.ROOT)

private fun cut(said: String, letters: Int, bytes: Int): String = buildString {
    var lettersLeft = letters
    var bytesLeft = bytes
    var space = false
    var at = 0
    while (at < said.length) {
        val letter = said.codePointAt(at)
        at += Character.charCount(letter)
        if (Character.isWhitespace(letter) || Character.isSpaceChar(letter)) { space = isNotEmpty(); continue }
        if (unseen(letter)) continue
        val before = if (space) 1 else 0
        val size = when { letter < 0x80 -> 1; letter < 0x800 -> 2; letter < 0x10000 -> 3; else -> 4 }
        lettersLeft -= before + 1
        bytesLeft -= before + size
        if (lettersLeft < 0 || bytesLeft < 0) break
        if (space) append(' ')
        space = false
        appendCodePoint(letter)
    }
}

private fun unseen(letter: Int): Boolean = when (Character.getType(letter).toByte()) {
    Character.CONTROL, Character.FORMAT, Character.SURROGATE -> true
    // Counted as letters, marks or signs, and yet there is nothing to see. Or not in use so far, but
    // set aside by Unicode to be drawn as nothing. Others not in use stay: they may be a newer emoji.
    else -> letter in BLANKS || letter in 0xfe00..0xfe0f || letter in 0xfff0..0xfff8 || letter in 0xe0000..0xe0fff
}
private val BLANKS = setOf(0x034f, 0x115f, 0x1160, 0x17b4, 0x17b5, 0x180b, 0x180c, 0x180d, 0x180f, 0x2065, 0x2800, 0x3164, 0xffa0)

private const val NAME_LETTERS = 40
private const val NAME_BYTES = 120
