package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.delay
import org.junit.Test
import java.nio.ByteBuffer
import kotlin.random.Random

/** What a group looks like: its host says so, and everybody else is shown it. */
class GroupPictureTest : GroupPhonesTest() {

    private fun face(n: Int, size: Int = 9_000) = Picture.of(byteArrayOf(-1, -40, -1) + Random(n).nextBytes(size - 3))!!
    private val one = face(1)
    private val other = face(2, Picture.MOST_BYTES)
    private suspend fun Somebody.shows(picture: Picture?) = assertThat(hall.picture(group, picture)).isTrue()

    /** What it does every half a minute. */
    private suspend fun WalkieEngine.tidied() = onThread { WalkieEngine::class.java.getDeclaredMethod("tidy").run { isAccessible = true; invoke(this@tidied) }; Unit }

    @Test fun `everybody is shown it, and that it is another, and that there is none any more`() = test {
        val all = together("Ann", "Bob")
        val hub = all.first()
        for (picture in listOf(one, other, one, null, one)) {
            hub.shows(picture)
            until { all.all { it.looks == picture?.mark } }
        }
        assertThat(all.map { it.faces.saved.getValue(it.group).contentHashCode() }.toSet()).containsExactly(one.jpeg.contentHashCode())
        // It is no contact's, nor anybody's own.
        assertThat(all.flatMap { it.engine.pictures.pictures.value.keys }).containsExactlyElementsIn(all.map { it.group })
    }

    @Test fun `with the engine that the app has`() = test {
        val hub = host(real = true)
        val a = hub.lets(Somebody("Ann", real = true))
        hub.shows(other)
        until { a.looks == other.mark }
    }

    @Test fun `whoever comes later has it, also incognito, and whoever was away hears what has changed`() = test {
        val hub = host()
        hub.shows(one)
        val a = hub.lets(Somebody("Ann"))
        val b = hub.lets(Somebody("Raven"), incognito = true)
        until { a.looks == one.mark && b.looks == one.mark }
        a.off()
        hub.shows(other)
        until { b.looks == other.mark }
        assertThat(a.looks).isEqualTo(one.mark)
        a.on()
        until { a.looks == other.mark }
        a.off()
        hub.shows(null)
        a.on()
        until { a.looks == null }
        assertThat(a.faces.saved).isEmpty()
    }

    @Test fun `it is chosen with the phone off as well, and is there after a start`() = test {
        val (hub, a) = together("Ann")
        hub.off()
        hub.shows(one)
        val again = hub.again()
        again.faces.saved["ab"] = other.jpeg // of a group that is gone
        again.on()
        assertThat(again.looks).isEqualTo(one.mark)
        assertThat(again.faces.saved.keys).containsExactly(again.group)
        until { a.looks == one.mark }
        a.off()
        assertThat(a.again().on().looks).isEqualTo(one.mark)
    }

    @Test fun `it is the host's to choose, and only while the group goes on`() = test {
        val (hub, a) = together("Ann", "Bob")
        hub.shows(one)
        until { a.looks == one.mark }
        assertThat(a.hall.picture(a.group, other)).isFalse()
        assertThat(hub.hall.picture("nowhere", other)).isFalse()
        hub.hall.end(hub.group)
        assertThat(hub.hall.picture(hub.group, other)).isFalse()
        until { a.now.state == GroupRecord.State.ENDED }
        // What was said there can still be read, and it still looks the same.
        assertThat(listOf(hub.looks, a.looks)).containsExactly(one.mark, one.mark)
        assertThat(a.hall.forget(a.group)).isTrue()
        assertThat(a.faces.saved).isEmpty()
    }

    @Test fun `it goes with the messages, and whoever is out is not told of another`() = test {
        val (hub, a, b) = together("Ann", "Bob")
        hub.shows(one)
        until { a.looks == one.mark && b.looks == one.mark }
        hub.hall.remove(hub.group, a.number, wipe = true)
        until { a.now.state == GroupRecord.State.WIPED && a.faces.saved.isEmpty() }
        assertThat(a.looks).isNull()
        hub.hall.remove(hub.group, b.number, wipe = false)
        until { b.now.state == GroupRecord.State.OUT }
        hub.shows(other)
        delay(50)
        assertThat(b.looks).isEqualTo(one.mark)
    }

    @Test fun `what does not fit on the phone is not shown to anybody`() = test {
        val (hub, a) = together("Ann")
        hub.shows(one)
        until { a.looks == one.mark }
        hub.faces.full = true
        assertThat(runCatching { hub.hall.picture(hub.group, other) }.exceptionOrNull()).isInstanceOf(NotSavedException::class.java)
        delay(50)
        assertThat(listOf(hub.looks, a.looks)).containsExactly(one.mark, one.mark)
    }

    @Test fun `a member can neither choose one nor have it sent again and again`() = test {
        val hub = host()
        hub.shows(one)
        val mal = caller(hub.way())
        val said = mal.first(FrameType.PICTURE_IS)
        assertThat(Picture.markIn(said)).isEqualTo(one.mark)
        for (frame in listOf(Picture.said(other), Picture.said(null)) + other.parts()) mal.say(frame)
        // Another than there is, or none.
        mal.say(Picture.want(Picture.said(other)))
        mal.say(FrameType.PICTURE_WANT)
        assertThat(mal.answers(mal::any).map { it.type }).doesNotContain(FrameType.PICTURE_PART)
        assertThat(hub.looks).isEqualTo(one.mark)
        repeat(50) { mal.say(Picture.want(said)) }
        val got = mal.answers(mal::any).filter { it.type == FrameType.PICTURE_PART }
        assertThat(got).hasSize(one.parts().size)
        val coming = PictureComing(one.mark)
        assertThat(got.mapNotNull(coming::more).single().mark).isEqualTo(one.mark)
        // Taken away and put back, it is news.
        hub.shows(null)
        hub.shows(one)
        mal.say(Picture.want(said))
        until { mal.answers(mal::any).any { it.type == FrameType.PICTURE_PART } }
    }

    @Test fun `whoever calls again and again for it has it so many times and no more`() = test {
        val hub = host()
        hub.shows(other)
        val way = hub.way()
        // From the second time on with the key they were given on the first line.
        suspend fun had() = caller(if (hub.now.present.size == 1) way else Invite(way.address, hub.disk.saved.links.single().key, way.expiresAtMs)).use { mal ->
            mal.say(Picture.want(mal.first(FrameType.PICTURE_IS)))
            mal.answers(mal::any).any { it.type == FrameType.PICTURE_PART }
        }
        assertThat((1..25).count { had() }).isEqualTo(20)
        hub.phone.ahead += HOUR
        assertThat(had()).isTrue()
    }

    @Test fun `while they cannot be opened nobody hears that there is none, and later all is as it was`() = test {
        val (hub, a) = together("Ann")
        hub.shows(one)
        until { a.looks == one.mark }
        hub.off()
        hub.faces.closed.set(1_000)
        val again = hub.again().on()
        a.type("hello")
        until { again.texts() == listOf("hello") }
        assertThat(again.looks).isNull()
        assertThat(a.looks).isEqualTo(one.mark)
        again.faces.closed.set(0)
        again.engine.tidied()
        until { again.looks == one.mark }
        assertThat(a.looks).isEqualTo(one.mark)
        // Another, chosen in the meantime, is not undone by that.
        again.off()
        again.faces.closed.set(1_000)
        val last = again.again().on()
        last.shows(other)
        until { a.looks == other.mark }
        last.faces.closed.set(0)
        last.engine.tidied()
        until { last.engine.pictures.opened }
        assertThat(last.looks).isEqualTo(other.mark)
    }

    @Test fun `it is wiped though it could not be opened`() = test {
        val (hub, a) = together("Ann")
        hub.shows(one)
        until { a.looks == one.mark }
        a.off()
        hub.hall.remove(hub.group, a.number, wipe = true)
        a.faces.closed.set(1_000)
        val again = a.again().on()
        until { again.now.state == GroupRecord.State.WIPED && again.faces.saved.isEmpty() }
    }

    @Test fun `a host can neither fill a phone nor pass anything else off as one`() = test {
        val a = Somebody("Ann").on()
        val (mal, id) = a.hostedByHand()
        mal.say(trap())
        until { a.engine.begun(id) }
        fun looks() = a.engine.pictures.of(id)?.mark
        suspend fun wanted(picture: Picture): Boolean { mal.say(Picture.said(picture)); return mal.answers(mal::any).any { it.type == FrameType.PICTURE_WANT } }
        // Nobody has asked for it.
        one.parts().forEach { mal.say(it) }
        mal.answers(mal::any)
        assertThat(looks()).isNull()
        // It is not what was asked for, or too large, or no picture.
        assertThat(wanted(one)).isTrue()
        val mark = Picture.said(one).body
        fun part(total: Int, bytes: ByteArray) = mal.say(FrameType.PICTURE_PART, mark + ByteBuffer.allocate(4).putInt(total).array() + bytes)
        part(1_000, other.jpeg.copyOf(1_000))
        assertThat(wanted(one)).isTrue()
        part(Int.MAX_VALUE, other.jpeg.copyOf(1_000))
        one.parts().forEach { mal.say(it) }
        assertThat(wanted(one)).isTrue()
        part(-1, Frame.EMPTY)
        mal.answers(mal::any)
        assertThat(looks()).isNull()
        assertThat(wanted(one)).isTrue()
        one.parts().forEach { mal.say(it) }
        mal.answers(mal::any)
        assertThat(looks()).isEqualTo(one.mark)
        // Asked for four times by now.
        assertThat((10..60).count { wanted(face(it)) }).isEqualTo(20 - 4)
        a.phone.ahead += HOUR
        assertThat(wanted(other)).isTrue()
        // Taking it away costs nothing, and is heeded always.
        mal.say(Picture.said(null))
        mal.answers(mal::any)
        assertThat(a.faces.saved).isEmpty()
    }
}
