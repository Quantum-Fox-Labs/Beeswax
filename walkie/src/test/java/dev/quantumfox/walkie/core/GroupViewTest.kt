package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** What a screen can know of a group. */
class GroupViewTest : GroupPhonesTest() {

    private fun Somebody.sees(id: String = group): ContactState = groupStates(book.records.value, engine.contacts.value, hall.now.value).first { it.contact.id == id }
    private fun Somebody.part(id: String = group): GroupPart = sees(id).group!!

    @Test fun `without a group there is nobody, and a contact is no group`() = test {
        assertThat(groupStates(GroupRecords(), emptyList(), emptyMap())).isEmpty()
        val (a, _) = pair()
        assertThat(a.only.group).isNull()
    }

    @Test fun `the host sees who is there, and the others only the host`() = test {
        val (hub, a, b) = together("Ann", "Bob")
        until { hub.part().there == setOf(2, 3) }
        assertThat(hub.part().standing).isEqualTo(Standing.HOSTING)
        assertThat(hub.sees().status).isEqualTo(LinkStatus.CONNECTED)
        assertThat(a.part().standing).isEqualTo(Standing.HERE)
        assertThat(a.part().there).isEmpty()
        assertThat(a.sees().contact.name).isEqualTo("Hiking")
        assertThat(hub.part().places).isEqualTo(7)
        b.off()
        until { hub.part().there == setOf(2) }
        assertThat(hub.part().active && a.part().active).isTrue()
        a.off()
        until { hub.part().there.isEmpty() }
        // One's own goes on, but there is nobody to talk to just now.
        assertThat(hub.part().active || a.part().active).isFalse()
        assertThat(hub.part().standing).isEqualTo(Standing.HOSTING)
        assertThat(hub.sees().status).isNotEqualTo(LinkStatus.CONNECTED)
        assertThat(a.part().standing).isEqualTo(Standing.OFF)
    }

    @Test fun `no address and no key reaches the screens but in a way in`() = test {
        val (hub, a) = together("Ann")
        for (one in listOf(hub, a)) one.sees().contact.let {
            assertThat(it.address + it.onionKey.orEmpty()).isEmpty()
            assertThat(it.key).isEmpty()
            assertThat(it.met).isTrue()
            assertThat(it.id).isEqualTo(one.group)
        }
    }

    @Test fun `the host's phone goes and comes back`() = test {
        val (hub, a) = together("Ann")
        hub.off()
        until { a.part().standing == Standing.HOST_AWAY }
        assertThat(a.part().active).isFalse()
        a.phone.net.online.value = null
        until { a.part().standing == Standing.NO_NETWORK }
        a.phone.net.online.value = 2
        hub.on()
        until { a.part().standing == Standing.HERE }
    }

    @Test fun `waiting for the host, and turned down at the door`() = test {
        val hub = host()
        val way = hub.way()
        hub.off()
        val a = Somebody("Ann").on()
        a.group = a.hall.joinWith(way, "Ann", false)!!
        until { a.part().standing == Standing.WAITING }
        assertThat(a.sees().contact.name).isEmpty()
        assertThat(a.part().active).isFalse()
        a.off()
        hub.on()
        assertThat(hub.hall.takeBack(hub.group, 2)).isTrue()
        // Somebody else keeps the address up.
        hub.lets(Somebody("Bob"))
        a.on()
        until { a.part().standing == Standing.NOT_LET_IN }
    }

    @Test fun `whoever never heard of being removed is told that the host turns them away`() = test {
        val (hub, a) = together("Ann", "Bob")
        a.off()
        assertThat(hub.hall.remove(hub.group, 2, wipe = false)).isTrue()
        assertThat(hub.part().unanswered.map { it.person.name to it.wiped }).containsExactly("Ann" to false)
        hub.off()
        hub.phone.clock += GroupBook.TELL_FOR_MS + HOUR
        hub.on(); hub.tidied()
        assertThat(hub.part().unanswered).isEmpty()
        a.on()
        until { a.part().standing == Standing.TURNED_AWAY }
    }

    @Test fun `ways in that nobody has used`() = test {
        val (hub, _) = together("Ann")
        assertThat(hub.part().waysIn).isEmpty()
        val door = hub.hall.oneTime(hub.group) as GroupBook.Door.Way
        val way = hub.part().waysIn.single()
        assertThat(way.link).isEqualTo(door.link.invite.encodeForGroup())
        assertThat(way.number).isEqualTo(3)
        assertThat(way.expiresAt).isEqualTo(door.link.inviteExpiresAt)
        assertThat(hub.part().places).isEqualTo(7)
        assertThat(hub.hall.takeBack(hub.group, way.number)).isTrue()
        assertThat(hub.part().waysIn).isEmpty()
        assertThat(hub.part().places).isEqualTo(8)
        // Of nobody it can be said that they have not answered.
        assertThat(hub.part().unanswered).isEmpty()
    }

    @Test fun `a way in is not taken back from somebody who has come in by it`() = test {
        val (hub, a) = together("Ann")
        assertThat(hub.hall.takeBack(hub.group, 2)).isFalse()
        assertThat(hub.hall.takeBack(hub.group, 1)).isFalse()
        assertThat(hub.hall.takeBack(hub.group, 9)).isFalse()
        assertThat(a.hall.takeBack(a.group, 1)).isFalse()
        assertThat(hub.now.present.map { it.name }).containsExactly("Sam", "Ann")
    }

    @Test fun `every ending`() = test {
        val (hub, a, b, c) = together("Ann", "Bob", "Cid")
        c.off()
        assertThat(hub.hall.remove(hub.group, 2, wipe = true)).isTrue()
        until { a.part().standing == Standing.WIPED }
        assertThat(b.hall.leave(b.group, delete = false)).isTrue()
        assertThat(b.part().standing).isEqualTo(Standing.OUT)
        until { hub.now.present.map { it.name } == listOf("Sam", "Cid") }
        assertThat(hub.hall.end(hub.group)).isTrue()
        val over = hub.part()
        assertThat(over.standing).isEqualTo(Standing.ENDED)
        assertThat(over.goesOn).isFalse()
        assertThat(over.unanswered.map { it.person.name to it.wiped }).containsExactly("Cid" to false)
        c.on()
        until { c.part().standing == Standing.ENDED && hub.part().unanswered.isEmpty() }
    }

    @Test fun `muted, and who is speaking`() = test {
        val (hub, a) = together("Ann")
        a.book.mute(a.group, true)
        assertThat(a.sees().contact.muted).isTrue()
        assertThat(hub.sees().contact.muted).isFalse()
        val talk = hub.begin().apply { say("hello") }
        until { a.part().talking == listOf(1) }
        talk.end()
        until { a.part().talking.isEmpty() }
    }

    @Test fun `a voice goes out as its owner has chosen for that group, and incognito always the same`() = test {
        val hub = host()
        val a = hub.lets(Somebody("Ann")); val owl = hub.lets(Somebody("Owl"), incognito = true)
        hub.book.quality(hub.group, Quality.SAVER); a.book.quality(a.group, Quality.HD); owl.book.quality(owl.group, Quality.HD)
        assertThat(a.sees().contact.quality).isEqualTo(Quality.HD)
        for (one in listOf(hub, a, owl)) { assertThat(one.begin().apply { say("hello"); end() }.quality).isEqualTo(one.now.goesOutAs) }
        for (one in listOf(hub, a, owl)) {
            until { one.voices().size == 3 }
            assertThat(one.engine.notes.notes.value.associate { it.author to it.quality }).containsExactly(1, Quality.SAVER, 2, Quality.HD, 3, Quality.STANDARD)
        }
    }

    @Test fun `with nobody else in it one's own group is off only if this phone is`() = test {
        val hub = host()
        fun with(cut: Cut?) = groupStates(hub.book.records.value, hub.engine.contacts.value, hub.hall.now.value, cut).single()
        assertThat(with(null).status).isEqualTo(LinkStatus.INVITE_OPEN)
        assertThat(with(null).group!!.offline).isFalse()
        assertThat(with(Cut.OFF).status).isEqualTo(LinkStatus.OFF)
        assertThat(with(Cut.NO_NETWORK).status).isEqualTo(LinkStatus.WAITING_FOR_NETWORK)
        for (cut in Cut.entries) with(cut).group!!.run { assertThat(offline).isTrue(); assertThat(this.cut).isEqualTo(cut) }
        assertThat(hub.hall.end(hub.group)).isTrue()
        assertThat(with(null).status).isEqualTo(LinkStatus.OFF)
    }

    @Test fun `with others in it the lines say how it stands`() = test {
        val (hub, a) = together("Ann")
        until { hub.part().there == setOf(2) }
        assertThat(hub.part().offline).isFalse()
        // Nobody there is not the same as knowing of nobody.
        a.off()
        until { hub.part().there.isEmpty() }
        assertThat(hub.part().offline).isFalse()
        hub.phone.net.online.value = null
        until { hub.part().offline }
        assertThat(hub.sees().status).isEqualTo(LinkStatus.WAITING_FOR_NETWORK)
        hub.off()
        until { hub.sees().status == LinkStatus.OFF }
        assertThat(hub.part().offline).isTrue()
    }

    @Test fun `whoever is still waiting to be let in is so with this phone off as well`() = test {
        val hub = host()
        val way = hub.way()
        hub.off()
        val a = Somebody("Ann").on()
        a.group = a.hall.joinWith(way, "Ann", false)!!
        until { a.part().standing == Standing.WAITING }
        assertThat(a.part().waits).isTrue()
        a.phone.net.online.value = null
        until { a.part().standing == Standing.NO_NETWORK }
        assertThat(a.part().run { waits && apart }).isTrue()
        a.off()
        until { a.part().standing == Standing.OFF }
        assertThat(a.part().run { waits && apart }).isTrue()
        a.phone.net.online.value = 2
        hub.on(); a.on()
        until { a.part().standing == Standing.HERE }
        assertThat(a.part().run { waits || apart }).isFalse()
        a.off()
        until { a.part().standing == Standing.OFF }
        assertThat(a.part().run { waits || apart }).isFalse()
    }

    @Test fun `a phone without room for more says so itself, and not that it is the host's`() = test {
        val (hub, a, b) = together("Ann", "Bob")
        a.notes.room = false; a.tidied()
        assertThat(a.part().run { fullHere && !full }).isTrue()
        // Whatever else is heard of the group.
        hub.hall.queue(hub.group, false)
        until { !a.now.queue }
        hub.begin().apply { say("hello"); until { a.part().talking == listOf(1) }; end() }
        until { a.part().talking.isEmpty() }
        assertThat(a.part().fullHere).isTrue()
        assertThat(hub.part().run { full || fullHere } || b.part().run { full || fullHere }).isFalse()
        // Started again it is known from the first moment.
        a.off(); a.on()
        until { a.there }
        assertThat(a.part().fullHere).isTrue()
        a.notes.room = true; a.tidied()
        assertThat(a.part().fullHere).isFalse()
        // The host's own is said as before.
        hub.notes.room = false; hub.tidied()
        assertThat(hub.part().run { full && !fullHere }).isTrue()
        until { a.part().run { full && !fullHere } }
    }

    @Test fun `what stands in a list in the place of what was said last`() {
        fun part(standing: Standing, invited: Boolean = false) = GroupPart(hosted, standing, invited = invited)
        assertThat(Standing.entries.filter { part(it).apart }).containsExactly(Standing.WAITING, Standing.NOT_LET_IN, Standing.TURNED_AWAY, Standing.OUT, Standing.ENDED, Standing.WIPED)
        // By an invite another way in is asked for, and by a link nothing more comes.
        assertThat(Standing.entries.filter { part(it).turnedDown }).containsExactly(Standing.NOT_LET_IN)
        assertThat(Standing.entries.filter { part(it, invited = true).turnedDown }).isEmpty()
    }

    @Test fun `what has come of a link that was on the screen`() = test {
        val (hub, _) = together("Ann")
        val way = (hub.hall.oneTime(hub.group) as GroupBook.Door.Way).link
        fun end(at: Long, until: Long? = way.inviteExpiresAt) = hub.part().endOf(way.number, until, at)
        // Nobody has used it, or somebody is at the door.
        assertThat(end(0)).isEqualTo(LinkEnd.COMING)
        hub.hall.takeBack(hub.group, way.number)
        assertThat(end(way.inviteExpiresAt - 1)).isEqualTo(LinkEnd.TAKEN_BACK)
        assertThat(end(way.inviteExpiresAt)).isEqualTo(LinkEnd.RAN_OUT)
        assertThat(end(0, until = null)).isEqualTo(LinkEnd.RAN_OUT)
        // Ann came in by hers, and was put out while nobody looked.
        assertThat(hub.part().endOf(2, null, 0)).isEqualTo(LinkEnd.IN)
        hub.hall.remove(hub.group, 2, wipe = false)
        assertThat(hub.part().endOf(2, null, 0)).isEqualTo(LinkEnd.TAKEN_BACK)
        // Of a group that is over nobody asks for another link.
        hub.hall.end(hub.group)
        assertThat(end(way.inviteExpiresAt)).isEqualTo(LinkEnd.TAKEN_BACK)
    }

    // ---- one message ----

    @Test fun `how many have it`() = test {
        val (hub, a, b) = together("Ann", "Bob")
        fun Somebody.last() = engine.notes.notes.value.last { it.contactId == group }
        // Not everything that has arrived is shown at once.
        fun last() = hub.engine.notes.of(hub.last().id)!!
        b.off()
        until { hub.part().there == setOf(2) }
        hub.type("one")
        until { hub.now.having(last()) == Having(1, 2) }
        // Its author has it anyway.
        a.type("two")
        until { hub.texts().size == 2 }
        assertThat(hub.now.having(last())).isEqualTo(Having(0, 1))
        // What the others know is only that the host has it.
        until { a.engine.notes.of(a.last().id)!!.delivered }
        assertThat(a.now.having(a.last())).isNull()
        b.on()
        until { hub.now.having(last()) == Having(1, 1) }
        // Whoever comes later was not meant, and whoever is out does not count.
        hub.phone.clock += 5
        hub.lets(Somebody("Cid"))
        assertThat(hub.now.having(last())).isEqualTo(Having(1, 1))
        assertThat(hub.hall.remove(hub.group, 3, wipe = false)).isTrue()
        assertThat(hub.now.having(last())).isNull()
    }

    private val people = listOf(PersonRecord(1, "Sam", host = true), PersonRecord(2, "Ann", since = 10), PersonRecord(3, "Bob", since = 100), PersonRecord(4, "", state = PersonRecord.State.COMING))
    private val hosted = GroupRecord("g", "Hiking", hosting = true, myNumber = 1, people = people)
    private val note = Note("n", "g", mine = true, at = 50, quality = Quality.STANDARD, count = 10, total = 10, author = 1, from = "Sam", seq = 120, postedAt = 120)

    @Test fun `who came while somebody was speaking, or was away for too long, is not counted`() {
        assertThat(hosted.having(note)).isEqualTo(Having(1, 1))
        assertThat(hosted.having(note.copy(kind = Kind.TEXT))).isEqualTo(Having(2, 2))
        // They were to get it after all.
        assertThat(hosted.having(note.copy(owed = setOf(3)))).isEqualTo(Having(1, 2))
        assertThat(hosted.copy(people = people.map { if (it.number == 2) it.copy(missed = 120) else it }).having(note.copy(kind = Kind.TEXT))).isEqualTo(Having(1, 1))
        // It has yet to have its turn.
        assertThat(hosted.having(note.copy(seq = 0, postedAt = 0))).isNull()
    }

    @Test fun `everybody has it only if nobody may have missed it`() {
        val text = note.copy(kind = Kind.TEXT)
        fun with(number: Int, change: (PersonRecord) -> PersonRecord) = hosted.copy(people = people.map { if (it.number == number) change(it) else it })
        assertThat(hosted.mayLack(text)).isFalse()
        assertThat(with(3) { it.copy(missed = 120) }.mayLack(text)).isTrue()
        assertThat(with(3) { it.copy(missed = 119) }.mayLack(text)).isFalse()
        // It is still to come to them, or was never for them, or they are out.
        assertThat(with(3) { it.copy(missed = 120) }.mayLack(text.copy(owed = setOf(3)))).isFalse()
        assertThat(with(3) { it.copy(missed = 120) }.mayLack(note)).isFalse()
        assertThat(with(3) { it.copy(missed = 120, state = PersonRecord.State.OUT) }.mayLack(text)).isFalse()
        assertThat(with(3) { it.copy(missed = 120) }.mayLack(text.copy(mine = false, author = 3))).isFalse()
    }

    @Test fun `nobody else was there only if nobody was, whoever has left since`() {
        assertThat(hosted.nobodyElse(note)).isFalse()
        val left = hosted.copy(people = people.map { if (it.number == 2) it.copy(state = PersonRecord.State.OUT) else it })
        // Ann may have had it, and Bob came while it was being spoken.
        assertThat(left.having(note)).isNull()
        assertThat(left.nobodyElse(note)).isFalse()
        assertThat(hosted.nobodyElse(note.copy(at = 5, postedAt = 6))).isTrue()
        // One who missed what there was: nobody knows, and there was somebody.
        val away = hosted.copy(people = people.filter { it.number != 3 }.map { if (it.number == 2) it.copy(missed = 120) else it })
        assertThat(away.having(note)).isNull()
        assertThat(away.mayLack(note)).isTrue()
        assertThat(away.nobodyElse(note)).isFalse()
        // A link nobody has used is nobody.
        assertThat(hosted.copy(people = people.filter { it.number != 2 && it.number != 3 }).nobodyElse(note)).isTrue()
    }

    @Test fun `from where it goes when it is burned`() {
        val theirs = note.copy(id = "t", mine = false, author = 2, from = "Ann")
        val joined = hosted.copy(hosting = false, myNumber = 2)
        assertThat(null.burning(listOf(note, theirs))).isEqualTo(Burning.BOTH)
        assertThat(hosted.burning(listOf(note, theirs))).isEqualTo(Burning.EVERYBODY)
        assertThat(joined.burning(listOf(note))).isEqualTo(Burning.EVERYBODY)
        assertThat(joined.burning(listOf(theirs))).isEqualTo(Burning.HERE)
        assertThat(joined.burning(listOf(note, theirs))).isEqualTo(Burning.MIXED)
        // Over, there is nobody to be told.
        for (state in GroupRecord.State.entries - GroupRecord.State.IN) for (group in listOf(hosted, joined)) assertThat(group.copy(state = state).burning(listOf(note, theirs))).isEqualTo(Burning.HERE)
    }

    @Test fun `where the line about what did not wait goes`() {
        val all = listOf(note.copy(seq = 5), note.copy(seq = 9), note.copy(seq = 12), note.copy(seq = 0))
        assertThat(hosted.missedAfter(all)).isNull()
        assertThat(hosted.copy(missed = 9).missedAfter(all)).isEqualTo(2)
        assertThat(hosted.copy(missed = 10).missedAfter(all)).isEqualTo(2)
        assertThat(hosted.copy(missed = 4).missedAfter(all)).isEqualTo(0)
        assertThat(hosted.copy(missed = 20).missedAfter(all)).isEqualTo(3)
        assertThat(hosted.copy(missed = 20).missedAfter(emptyList())).isEqualTo(0)
    }

    @Test fun `what a copy in the vault is called`() {
        val theirs = note.copy(mine = false, author = 2, from = "Ann")
        assertThat(hosted.label(theirs)).isEqualTo("Ann, Hiking")
        assertThat(hosted.label(note)).isEqualTo("Hiking")
        assertThat(hosted.copy(name = "").label(theirs)).isEqualTo("Ann")
        // Each stays in its place, whichever way it is read.
        assertThat(hosted.label(theirs.copy(from = "\u05d0\u05e0\u05d4"))).isEqualTo("\u2068\u05d0\u05e0\u05d4\u2069, Hiking")
    }
}
