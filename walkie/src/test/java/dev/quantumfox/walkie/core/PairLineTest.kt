package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.security.MessageDigest

/**
 * What a phone says to one contact, frame by frame, held against what it said in an earlier version,
 * before there were groups. A phone that has not been updated has to go on understanding this one, so
 * if one of these fails, it is the app that has to change back and not what is written here.
 */
class PairLineTest : PhonesTest() {

    /** Every frame from the phone on one line, but for signs of life, which come by the clock. */
    private class Record(private val peer: Peer) {
        private val lines = ArrayList<String>()
        /** Notes made by the phone have ids by chance. Here they are called A, B and so on. */
        private val names = LinkedHashMap<String, ByteArray>()
        private var spoken = ArrayList<ByteArray>()

        /** [what] has just been done. So many [frames] come of it, and then nothing more. Answers with the ids in them. */
        fun after(what: String, frames: Int): List<ByteArray> {
            lines += "- $what"
            val came = List(frames) { peer.any() } + peer.answers(peer::any)
            came.forEach(::write)
            endOfSpeech()
            return came.filter { it.type in ABOUT_NOTES }.map { it.body.copyOf(8) }
        }

        private fun write(frame: Frame) {
            // Hundreds of lines all alike would hide the others.
            if (frame.type == FrameType.VOICE) { spoken += frame.body; return }
            endOfSpeech()
            val body = if (frame.type in ABOUT_NOTES) nameOf(frame.body.copyOf(8)) + " " + shown(frame.body.drop(8)) else shown(frame.body.toList())
            lines += "${frame.type.code} ${frame.type} $body".trim()
        }

        private fun endOfSpeech() {
            if (spoken.isEmpty()) return
            lines += "4 VOICE ${spoken.size} times, " + shown(spoken.flatMap { it.toList() })
            spoken = ArrayList()
        }

        private fun nameOf(id: ByteArray): String {
            val hex = hex(id.toList())
            // Theirs are small numbers, chosen by the test.
            if (ByteBuffer.wrap(id).long in 0..99) return hex
            names.putIfAbsent(hex, id)
            return ('A' + names.keys.indexOf(hex)).toString()
        }

        private fun shown(bytes: List<Byte>): String {
            if (bytes.size <= 40) return hex(bytes)
            val sum = MessageDigest.getInstance("SHA-256").digest(bytes.toByteArray()).take(6)
            return hex(bytes.take(12)) + "... ${bytes.size} bytes, sum ${hex(sum)}"
        }

        override fun toString() = lines.joinToString("\n")
    }

    /** The same bytes every time, and no two pieces of them alike. */
    private fun some(size: Int, from: Int = 0) = ByteArray(size) { ((it + from) * 31 + (it + from) / 251).toByte() }
    private fun packets(n: Int, size: Int = 40) = List(n) { some(size, from = it * size) }
    private fun face(size: Int) = Picture.of(byteArrayOf(-1, 0xD8.toByte(), -1) + some(size - 3))!!
    private fun markOf(picture: Picture) = picture.mark.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
    private fun Phone.talk(n: Int) = engine.talk(only.contact.id)!!.apply { packets(n).forEach(::packet); end() }
    private suspend fun Phone.send(kind: Kind, file: ByteArray, lengthMs: Long = 0, name: String = "") =
        engine.sendFile(only.contact.id, kind, file, lengthMs, clock - 1_500, name)
    private fun body(size: Int, fill: ByteBuffer.() -> Unit) = ByteBuffer.allocate(size).apply(fill).array()

    @Test fun `everything two phones can say to each other goes out as it always has`() = test {
        val phone = Phone()
        val mine = face(2_500); val theirs = face(1_000)
        phone.engine.setPicture(mine)
        withPeer(phone) { a, peer ->
            a.clock = NOW
            val record = Record(peer)
            record.after("the line is up", 2)

            peer.say(FrameType.PICTURE_IS, markOf(theirs))
            record.after("they have a picture", 1)
            peer.say(FrameType.PICTURE_PART, markOf(theirs) + body(4) { putInt(theirs.jpeg.size) } + theirs.jpeg)
            record.after("it comes", 0)
            assertThat(a.engine.pictures.of(a.only.contact.id)?.mark).isEqualTo(theirs.mark)
            peer.say(FrameType.PICTURE_WANT, markOf(mine))
            record.after("they want this phone's", 2)

            a.talk(10)
            val first = record.after("somebody speaks here", 12).first()
            peer.has(first, 10)
            record.after("they have all of it", 0)
            a.talk(200)
            val second = record.after("somebody speaks here again", 202).first()
            peer.has(second, 8)
            record.after("they have a little of it", 4)
            peer.has(second, 188)
            record.after("they have most of it", 1)
            peer.has(second, 200)
            record.after("they have all of it", 0)

            peer.say(FrameType.VOICE_START, body(17) { putLong(1).put(Quality.SAVER.code).putLong(NOW - 700) })
            packets(6).forEach { peer.say(FrameType.VOICE, it) }
            peer.say(FrameType.VOICE_END, body(4) { putInt(8) })
            record.after("they speak, and two packets are lost", 1)
            peer.part(1, 6, packets(2))
            record.after("those two come", 1)
            peer.offer(2, 9)
            record.after("they have one more", 1)
            peer.part(2, 0, packets(9))
            record.after("it comes", 1)
            peer.offer(2, 9)
            record.after("they ask about it again", 1)

            a.send(Kind.TEXT, "Žluťoučký 🐝".toByteArray())
            val text = record.after("something is typed here", 1).first()
            peer.has(text, 0)
            record.after("they want it", 1)
            peer.has(text, 1)
            record.after("they have it", 0)
            a.send(Kind.PHOTO, some(3_000))
            val photo = record.after("a photo is taken here", 1).first()
            peer.has(photo, 0)
            record.after("they want it", 2)
            peer.has(photo, 2)
            record.after("they have it", 0)
            a.send(Kind.VIDEO, some(5_000), lengthMs = 9_000)
            val video = record.after("a video is made here", 1).first()
            peer.has(video, 1)
            record.after("they have a third of it", 2)
            peer.has(video, 3)
            record.after("they have it", 0)
            a.send(Kind.FILE, some(35_000), name = "Žluť.pdf")
            val file = record.after("a file is sent from here", 1).first()
            peer.has(file, 0)
            record.after("they want it", 16)
            peer.has(file, 16)
            record.after("they have sixteen pieces", 3)
            peer.has(file, NoteBook.GONE)
            record.after("they want no more of it", 0)

            peer.say(FrameType.PHOTO_OFFER, body(20) { putLong(3).putInt(1).putLong(0) })
            peer.say(FrameType.VIDEO_OFFER, body(24) { putLong(4).putInt(1).putLong(0).putInt(5_000) })
            peer.say(FrameType.TEXT_OFFER, body(20) { putLong(5).putInt(1).putLong(0) })
            peer.say(FrameType.FILE_OFFER, body(28) { putLong(6).putInt(1).putLong(0).putLong(50) } + "a.txt".toByteArray())
            record.after("they send one of each", 4)
            for (id in 3L..6L) peer.part(id, 0, packets(1, 50))
            record.after("all four come", 4)

            peer.canWatch(a)
            val film = a.engine.film(a.only.contact.id, NOW - 200)!!
            film.add(some(NoteBook.PIECE))
            val live = record.after("a video is being made here, and they can watch", 2).first()
            peer.has(live, 1)
            film.add(some(700))
            record.after("it goes on", 1)
            peer.has(live, 2)
            film.end(4_000)
            record.after("it ends", 1)
            peer.has(live, 2)
            record.after("they have it", 0)
            peer.film(7)
            peer.part(7, 0, packets(1, 50))
            record.after("they are making one", 1)
            peer.filmed(7, 1)
            record.after("theirs ends", 1)

            a.engine.burnNote(hex(first.toList()))
            record.after("a note is burned here", 1)
            peer.has(first, NoteBook.GONE)
            record.after("it is gone there", 0)
            peer.say(FrameType.NOTE_BURN, body(8) { putLong(2) })
            record.after("they burn one", 1)
            peer.say(FrameType.NOTE_FADE, body(16) { putLong(1).putLong(60_000) })
            record.after("they want one to burn later", 1)
            a.burnAfter = 60_000
            a.clock += 60_000
            a.engine.burnDue()
            record.after("the time of this phone's own is up", 6)

            a.engine.ring(a.only.contact.id, true); a.engine.ring(a.only.contact.id, false)
            record.after("this phone rings them, and stops", 2)
            a.engine.answerRing(a.only.contact.id, seen = false); a.engine.answerRing(a.only.contact.id, seen = true)
            record.after("their ring arrives, and somebody comes to it", 2)
            a.engine.setPicture(null)
            record.after("this phone's picture is taken away", 1)
            a.net.moves.value++
            record.after("this phone has moved", 1)
            a.engine.burn(a.only.contact.id)
            record.after("the channel is burned here", 1)
            peer.say(FrameType.BURNED)
            until { a.store.saved.isEmpty() }
            assertThat(record.toString()).isEqualTo(EVERYTHING.trimIndent())
        }
    }

    @Test fun `what has waited goes out in the same order as always`() = test {
        val (a, b) = pair()
        a.clock = NOW - 9_000
        for (text in listOf("burned", "fading")) { a.send(Kind.TEXT, text.toByteArray()); a.clock++ }
        until { a.engine.notes.notes.value.let { it.size == 2 && it.all(Note::delivered) } }
        val (burned, fading) = a.engine.notes.notes.value.map { it.id }
        b.engine.stop()
        until { a.only.status != LinkStatus.CONNECTED }
        a.engine.notes.burn(fading, 5_000)
        a.engine.notes.burn(burned)
        a.clock = NOW
        a.send(Kind.FILE, some(100), name = "a.pdf")
        a.send(Kind.TEXT, "one".toByteArray())
        a.send(Kind.PHOTO, some(100))
        a.send(Kind.VIDEO, some(100), lengthMs = 2_000)
        val voice = a.engine.notes.begin(a.only.contact.id, Quality.HIGH)
        packets(10).forEach { a.engine.notes.append(voice, it) }
        a.engine.notes.finish(voice)
        Peer(a, b.store.saved.single().key).use { peer ->
            val record = Record(peer)
            val ids = record.after("the line is up", 7)
            peer.has(ids[2], 10)
            val video = record.after("they have the voice", 1).single()
            peer.has(video, 1)
            record.after("they have the video", 1)
            assertThat(record.toString()).isEqualTo(WAITED.trimIndent())
        }
    }

    @Test fun `the phone that calls says the same as the one that answers`() = test {
        val (a, b) = pair()
        a.engine.stop()
        ServerSocket(0).use { server ->
            directory[b.only.contact.address] = server.localPort
            b.net.cutEverything()
            val socket = server.accept().apply { soTimeout = 10_000 }
            Peer(socket, Handshake.answer(socket.getInputStream(), socket.getOutputStream(), b.only.contact.key)).use { peer ->
                val record = Record(peer)
                record.after("the line is up", 2)
                b.clock = NOW
                b.talk(10)
                record.after("somebody speaks here", 12)
                peer.offer(1, 9)
                record.after("they have one", 1)
                peer.say(FrameType.BURN)
                record.after("they burn the channel", 1)
                assertThat(record.toString()).isEqualTo(CALLING.trimIndent())
            }
        }
    }

    @Test fun `frames are sealed as they always were`() {
        val key = ByteArray(32) { it.toByte() }
        val out = ByteArrayOutputStream()
        FrameWriter(out, key).run {
            write(Frame(FrameType.CAN, byteArrayOf(1)))
            write(listOf(Frame(FrameType.VOICE, some(5)), Frame(FrameType.BURNED)))
        }
        assertThat(hex(out.toByteArray().toList())).isEqualTo(SEALED)
        val back = FrameReader(ByteArrayInputStream(out.toByteArray()), key)
        assertThat(List(3) { back.read()!!.type }).containsExactly(FrameType.CAN, FrameType.VOICE, FrameType.BURNED).inOrder()
    }

    private companion object {
        const val NOW = 1_766_700_000_000

        /** Those that begin with the id of a note. */
        val ABOUT_NOTES = setOf(
            FrameType.VOICE_START, FrameType.NOTE_OFFER, FrameType.NOTE_HAVE, FrameType.NOTE_PART, FrameType.NOTE_BURN, FrameType.NOTE_FADE,
            FrameType.VIDEO_OFFER, FrameType.PHOTO_OFFER, FrameType.TEXT_OFFER, FrameType.FILE_OFFER, FrameType.VIDEO_LIVE,
        )

        fun hex(bytes: List<Byte>) = bytes.joinToString("") { "%02x".format(it) }

        const val SEALED = "001216bd01a8c9a1d58182cdaf37adc15b456fb5001611d6a0c2198887f2d5667635de05353348b2e0c32cdc0011cebb2b81bd4da18db7299411436ffb4286"

        const val EVERYTHING = """
            - the line is up
            24 CAN 01
            16 PICTURE_IS 9c1c3db6a11a7168
            - they have a picture
            17 PICTURE_WANT 023eb82ec85b086c
            - it comes
            - they want this phone's
            18 PICTURE_PART 9c1c3db6a11a7168000009c4... 1912 bytes, sum bd231bb2b3ca
            18 PICTURE_PART 9c1c3db6a11a7168000009c4... 612 bytes, sum 9b63458f2bfc
            - somebody speaks here
            3 VOICE_START A 020000019b5786a300
            4 VOICE 10 times, 001f3e5d7c9bbad9f8173655... 400 bytes, sum 8b2363356ee0
            5 VOICE_END 0000000a
            - they have all of it
            - somebody speaks here again
            3 VOICE_START B 020000019b5786a300
            4 VOICE 200 times, 001f3e5d7c9bbad9f8173655... 8000 bytes, sum d6613d35d1ba
            5 VOICE_END 000000c8
            - they have a little of it
            10 NOTE_PART B 00000008000028c1e0ff1e3d... 1895 bytes, sum 31fe4e99bed7
            10 NOTE_PART B 00000035000028c0dffe1d3c... 1895 bytes, sum bcf918a1000f
            10 NOTE_PART B 00000062000028bfdefd1c3b... 1895 bytes, sum 56d2507e98c7
            10 NOTE_PART B 0000008f010028beddfc1b3a... 1895 bytes, sum 9e0cb5477cd8
            - they have most of it
            10 NOTE_PART B 000000bc010028bddcfb1a39... 509 bytes, sum b76b55ebccea
            - they have all of it
            - they speak, and two packets are lost
            9 NOTE_HAVE 0000000000000001 00000006
            - those two come
            9 NOTE_HAVE 0000000000000001 00000008
            - they have one more
            9 NOTE_HAVE 0000000000000002 00000000
            - it comes
            9 NOTE_HAVE 0000000000000002 00000009
            - they ask about it again
            9 NOTE_HAVE 0000000000000002 00000009
            - something is typed here
            22 TEXT_OFFER C 0000000100000000000005dc
            - they want it
            10 NOTE_PART C 00000000010012c5bd6c75c5a56f75c48d6bc3bd20f09f909d
            - they have it
            - a photo is taken here
            21 PHOTO_OFFER D 0000000200000000000005dc
            - they want it
            10 NOTE_PART D 0000000000076a001f3e5d7c... 1905 bytes, sum fefa79b485ee
            10 NOTE_PART D 0000000101044eddfc1b3a59... 1109 bytes, sum bcfd0adaadbd
            - they have it
            - a video is made here
            19 VIDEO_OFFER E 0000000300000000000005dc00002328
            - they have a third of it
            10 NOTE_PART E 0000000100076addfc1b3a59... 1905 bytes, sum 0bbd56d254fb
            10 NOTE_PART E 000000020104b4bbdaf91837... 1211 bytes, sum 7fd3d00dee3d
            - they have it
            - a file is sent from here
            23 FILE_OFFER F 0000001300000000000005dc00000000000088b8c5bd6c75c5a52e706466
            - they want it
            10 NOTE_PART F 0000000000076a001f3e5d7c... 1905 bytes, sum fefa79b485ee
            10 NOTE_PART F 0000000100076addfc1b3a59... 1905 bytes, sum 0bbd56d254fb
            10 NOTE_PART F 0000000200076abbdaf91837... 1905 bytes, sum 3d585adddb4a
            10 NOTE_PART F 0000000300076a98b7d6f514... 1905 bytes, sum 5b8bad125e50
            10 NOTE_PART F 0000000400076a7695b4d3f2... 1905 bytes, sum 87ea7b960976
            10 NOTE_PART F 0000000500076a537291b0cf... 1905 bytes, sum 6885a907cbd0
            10 NOTE_PART F 0000000600076a31506f8ead... 1905 bytes, sum 80c90b6c54e5
            10 NOTE_PART F 0000000700076a0e2d4c6b8a... 1905 bytes, sum 0431d79694a0
            10 NOTE_PART F 0000000800076aec0b2a4968... 1905 bytes, sum 8aeffbcceba9
            10 NOTE_PART F 0000000900076acae9082746... 1905 bytes, sum a37ef871affa
            10 NOTE_PART F 0000000a00076aa7c6e50423... 1905 bytes, sum fb4bddcb4286
            10 NOTE_PART F 0000000b00076a85a4c3e201... 1905 bytes, sum 47badf9e2536
            10 NOTE_PART F 0000000c00076a6281a0bfde... 1905 bytes, sum 76f6c21bcb6b
            10 NOTE_PART F 0000000d00076a405f7e9dbc... 1905 bytes, sum b8af82cd6c57
            10 NOTE_PART F 0000000e00076a1d3c5b7a99... 1905 bytes, sum e8d5203a555b
            10 NOTE_PART F 0000000f01076afb1a395877... 1905 bytes, sum 1a807bca896c
            - they have sixteen pieces
            10 NOTE_PART F 0000001000076ad8f7163655... 1905 bytes, sum a136dcfccca0
            10 NOTE_PART F 0000001100076ab6d5f41332... 1905 bytes, sum c39b06cf4b0e
            10 NOTE_PART F 0000001201034494b3d2f110... 843 bytes, sum c414c3f47a25
            - they want no more of it
            - they send one of each
            9 NOTE_HAVE 0000000000000003 00000000
            9 NOTE_HAVE 0000000000000004 00000000
            9 NOTE_HAVE 0000000000000005 00000000
            9 NOTE_HAVE 0000000000000006 00000000
            - all four come
            9 NOTE_HAVE 0000000000000003 00000001
            9 NOTE_HAVE 0000000000000004 00000001
            9 NOTE_HAVE 0000000000000005 00000001
            9 NOTE_HAVE 0000000000000006 00000001
            - a video is being made here, and they can watch
            25 VIDEO_LIVE G 00000000000000c801
            10 NOTE_PART G 0000000001076a001f3e5d7c... 1905 bytes, sum fb20fc6cdd01
            - it goes on
            10 NOTE_PART G 000000010102bc001f3e5d7c... 707 bytes, sum a7f912fb8892
            - it ends
            19 VIDEO_OFFER G 0000000200000000000000c800000fa0
            - they have it
            - they are making one
            9 NOTE_HAVE 0000000000000007 00000001
            - theirs ends
            9 NOTE_HAVE 0000000000000007 00000001
            - a note is burned here
            11 NOTE_BURN A
            - it is gone there
            - they burn one
            9 NOTE_HAVE 0000000000000002 ffffffff
            - they want one to burn later
            9 NOTE_HAVE 0000000000000001 ffffffff
            - the time of this phone's own is up
            20 NOTE_FADE B 000000000000ea60
            20 NOTE_FADE C 000000000000ea60
            20 NOTE_FADE D 000000000000ea60
            20 NOTE_FADE E 000000000000ea60
            20 NOTE_FADE F 000000000000ea60
            20 NOTE_FADE G 000000000000ea60
            - this phone rings them, and stops
            13 RING 01
            13 RING 00
            - their ring arrives, and somebody comes to it
            14 RING_ANSWER 00
            14 RING_ANSWER 01
            - this phone's picture is taken away
            16 PICTURE_IS
            - this phone has moved
            15 CALL_AGAIN
            - the channel is burned here
            6 BURN
        """

        const val WAITED = """
            - the line is up
            24 CAN 01
            16 PICTURE_IS
            11 NOTE_BURN A
            20 NOTE_FADE B 0000000000001388
            8 NOTE_OFFER C 0000000a030000000000000000
            22 TEXT_OFFER D 0000000100000000000005dc
            23 FILE_OFFER E 0000000100000000000005dc0000000000000064612e706466
            - they have the voice
            19 VIDEO_OFFER F 0000000100000000000005dc000007d0
            - they have the video
            21 PHOTO_OFFER G 0000000100000000000005dc
        """

        const val CALLING = """
            - the line is up
            24 CAN 01
            16 PICTURE_IS
            - somebody speaks here
            3 VOICE_START A 020000019b5786a300
            4 VOICE 10 times, 001f3e5d7c9bbad9f8173655... 400 bytes, sum 8b2363356ee0
            5 VOICE_END 0000000a
            - they have one
            9 NOTE_HAVE 0000000000000001 00000000
            - they burn the channel
            7 BURNED
        """
    }
}
