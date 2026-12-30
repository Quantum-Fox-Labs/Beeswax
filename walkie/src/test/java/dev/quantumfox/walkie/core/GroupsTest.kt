package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.json.JSONObject
import org.junit.Test
import java.io.IOException

/** Who is in which group, as it is written down and as it changes. With nobody on the line. */
class GroupsTest {

    private class Disk(var bytes: ByteArray? = null) : GroupDisk {
        var full = false
        var shut = false
        var damaged = false
        var stuck = false
        var writes = 0
        val aside = ArrayList<ByteArray>()
        override fun read(): ByteArray? {
            if (shut) throw java.security.ProviderException("busy")
            if (damaged && bytes != null) throw DamagedException("altered")
            return bytes
        }
        override fun setAside() { if (stuck) throw IOException("rename"); aside += bytes!!; bytes = null }
        override fun write(bytes: ByteArray) { if (full) throw IOException("No space left on device"); writes++; this.bytes = bytes }
        val text get() = String(bytes!!)
    }

    /** One phone. */
    private inner class Phone(val disk: Disk = Disk()) {
        var book = opened()
        private fun opened() = GroupBook(GroupFile(disk)) { now }.apply { load() }
        fun again() { val before = now(); book = opened(); assertThat(book.records.value).isEqualTo(before) }
        fun now() = book.records.value
        fun group(id: String) = now().group(id)
    }

    private var now = 1_000_000L
    private val hour = 60 * 60 * 1000L
    private val day = 24 * hour
    /** As long as a real one. */
    private val address = "abcdefgh".repeat(7) + ".onion"
    private val host = Phone()
    private val guest = Phone()

    private fun Phone.group(): String = book.start("Hiking", "Sam")!!.id.also { book.housed(it, address, "ED25519-V3:xyz") }
    private fun Phone.way(token: String, from: String = "ann") = (book.letIn(token, from) as GroupBook.Door.Way).link
    /** The engine has shaken hands: both have another key now, and have saved it. */
    private fun Phone.meets(link: String) = book.links.save(book.links.load().map { if (it.id == link) it.copy(met = true, key = ByteArray(32) { 5 }) else it })
    /** As it is on the phone that calls, from just before its proof is sent until the host is heard. */
    private fun Phone.halfMeets(link: String) = book.links.save(book.links.load().map { if (it.id == link) it.copy(met = true, key = ByteArray(32) { 6 }, oldKey = it.key) else it })
    /** Asked, let in, through the door. Answers with the link. */
    private fun Phone.lets(group: String, contact: String, name: String, incognito: Boolean = false): String {
        val link = way(book.invite(group, contact)!!.token, contact).id
        meets(link)
        assertThat(book.hello(link, name, incognito)).isNotNull()
        return link
    }
    private fun fails(what: () -> Unit) = assertThat(runCatching(what).exceptionOrNull()).isInstanceOf(NotSavedException::class.java)

    // ---- the text ----

    @Test fun `a contact is written down exactly as before there were groups`() {
        val c = Contact("0102", "Ann", Role.HOST, "abc.onion", "ED25519-V3:xyz", ByteArray(32) { it.toByte() })
        val all = listOf(
            c, c.copy(role = Role.CALLER, onionKey = null, oldKey = ByteArray(32) { 9 }, met = true, inviteExpiresAt = 5, code = "12 34", codeChecked = true, muted = true, lastHeardAt = 6, missedRings = 2, burnedAt = 7, quality = Quality.HD, hybrid = true),
        )
        // Recorded from the version before.
        val before = """[{"expires":0,"role":"HOST","address":"abc.onion","code":"","codeChecked":false,"burned":0,"quality":2,"hybrid":false,"rings":0,"name":"Ann","onionKey":"ED25519-V3:xyz","id":"0102","met":false,"muted":false,"key":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=","heard":0},""" +
            """{"expires":5,"role":"CALLER","address":"abc.onion","code":"12 34","codeChecked":true,"burned":7,"quality":4,"oldKey":"CQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQkJCQk=","hybrid":true,"rings":2,"name":"Ann","id":"0102","met":true,"muted":true,"key":"AAECAwQFBgcICQoLDA0ODxAREhMUFRYXGBkaGxwdHh8=","heard":6}]"""
        assertThat(Contact.listToJson(all)).isEqualTo(before)
        assertThat(Contact.listFromJson(before)).isEqualTo(all)
        assertThat(Contact.listFromJson(before).all { it.group.isEmpty() && it.number == 0 && it.parting == Parting.NONE && it.partingAt == 0L }).isTrue()
    }

    @Test fun `what a group adds to a link is read back`() {
        for (why in Parting.entries) {
            val link = Contact("1", "", Role.HOST, "abc.onion", "k", ByteArray(32), group = "g", number = 7, parting = why, partingAt = if (why == Parting.NONE) 0 else 9)
            val back = Contact.fromJson(JSONObject(link.toJson().toString()))
            assertThat(back).isEqualTo(link)
            assertThat(listOf(back.group, back.number, back.parting, back.partingAt)).isEqualTo(listOf("g", 7, why, link.partingAt))
        }
        assertThat(Parting.entries.map { it.name }).containsExactly("NONE", "REMOVED", "ENDED", "WIPED_OR_LEFT").inOrder()
    }

    private fun everything() = GroupRecords(
        "Sam",
        listOf(
            GroupRecord("g", "Hiking", true, "abc.onion", "k", 1, false, false, false, true, GroupRecord.State.IN, 4, listOf(
                PersonRecord(1, "Sam", host = true, since = 3), PersonRecord(2, "Ann", true, false, PersonRecord.State.OUT, 4, missed = 8), PersonRecord(3, "", state = PersonRecord.State.COMING))),
            GroupRecord("j", "Fishing", false, myNumber = 9, incognito = true, state = GroupRecord.State.ENDED, cameBy = "0a0b", missed = 7),
        ),
        listOf(Contact("l", "", Role.HOST, "abc.onion", "k", ByteArray(32) { 1 }, group = "g", number = 3)),
        InviteOut.State.entries.map { InviteOut("t$it", "g", "ann", it, "l") },
        InviteIn.State.entries.map { InviteIn("t$it", "bob", "Fishing", 5, it, "Owl", true, "j") },
        AskRecord.State.entries.map { AskRecord("a$it", "g", 2, 3, it, 6, ByteArray(5) { 1 }, ByteArray(6) { 2 }, ByteArray(7) { 3 }, "c") },
        listOf("x", "y"),
    )

    @Test fun `everything there can be is read back`() {
        val all = everything()
        val back = GroupRecords.fromText(all.toText())
        assertThat(back).isEqualTo(all)
        assertThat(back.toText()).isEqualTo(all.toText())
        assertThat(back.asks.first().let { it.privateKeys!!.size + it.publicKeys!!.size + it.sealedAnswer!!.size }).isEqualTo(18)
        assertThat(GroupRecords.fromText(GroupRecords().toText())).isEqualTo(GroupRecords())
        assertThat(back.toWipe).containsExactly("x", "y")
        // Written only where there is something to say.
        for (word in listOf("missed", "leftOver")) assertThat(GroupRecords(groups = listOf(GroupRecord("g", "Hiking", true))).toText()).doesNotContain(word)
    }

    @Test fun `what another version has added is kept, through a change too`() {
        val o = JSONObject(everything().toText())
        o.put("new", JSONObject().put("a", 1))
        for (list in listOf("groups", "invitesOut", "invitesIn", "asks")) o.getJSONArray(list).getJSONObject(0).put("new", "of $list")
        o.getJSONArray("groups").getJSONObject(0).getJSONArray("people").getJSONObject(1).put("new", listOf(1, 2))
        val phone = Phone(Disk(o.toString().toByteArray()))
        phone.book.mute("g", false)
        phone.book.askDone(phone.now().asks.first().id)
        val back = JSONObject(phone.disk.text)
        assertThat(back.getJSONObject("new").getInt("a")).isEqualTo(1)
        for (list in listOf("groups", "invitesOut", "invitesIn", "asks")) assertThat(back.getJSONArray(list).getJSONObject(0).getString("new")).isEqualTo("of $list")
        assertThat(back.getJSONArray("groups").getJSONObject(0).getBoolean("muted")).isFalse()
        assertThat(back.getJSONArray("groups").getJSONObject(0).getJSONArray("people").getJSONObject(1).getJSONArray("new").length()).isEqualTo(2)
    }

    @Test fun `what another version has added about people outlasts what the host says`() {
        val g = guest.isIn()
        val o = JSONObject(guest.disk.text)
        o.getJSONArray("groups").getJSONObject(0).getJSONArray("people").getJSONObject(0).put("new", 3)
        val phone = Phone(Disk(o.toString().toByteArray()))
        phone.book.isNow(g, "Hiking!", 2, true, true, people + PersonRecord(3, "Bob"))
        val back = JSONObject(phone.disk.text).getJSONArray("groups").getJSONObject(0).getJSONArray("people")
        assertThat(List(3) { back.getJSONObject(it).optInt("new") }).containsExactly(3, 0, 0).inOrder()
    }

    @Test fun `the voice quality of a group is written only if it is another than before there was one`() {
        val g = host.group()
        // Every word of it as the version before wrote it.
        assertThat(JSONObject(host.group(g)!!.toJson().toString()).keySet()).containsExactly(
            "id", "name", "hosting", "address", "onionKey", "myNumber", "incognito", "mayAsk", "queue", "muted", "state", "nextNumber", "people", "cameBy")
        val before = host.disk.text
        assertThat(host.group(g)!!.quality).isEqualTo(Quality.STANDARD)
        for (quality in Quality.entries) {
            host.book.quality(g, quality)
            assertThat(host.group(g)!!.quality).isEqualTo(quality)
            assertThat(host.group(g)!!.more).isEmpty()
            assertThat(JSONObject(host.disk.text).getInt("v")).isEqualTo(1)
            host.again()
        }
        host.book.quality(g, Quality.STANDARD)
        assertThat(JSONObject(host.disk.text).toString()).isEqualTo(JSONObject(before).toString())
        // One that only a later version knows.
        assertThat(GroupRecord.fromJson(host.group(g)!!.toJson().put("quality", 9)).quality).isEqualTo(Quality.STANDARD)
        host.book.quality("elsewhere", Quality.HD)
    }

    @Test fun `how a voice goes out into a group`() {
        fun group(people: Int, quality: Quality, incognito: Boolean = false) = GroupRecord(
            "g", "Hiking", false, incognito = incognito, quality = quality,
            // Whoever is on the way in or gone hears nothing of it.
            people = List(people) { PersonRecord(it + 1, "$it") } + PersonRecord(20, "", state = PersonRecord.State.COMING) + PersonRecord(21, "Bob", state = PersonRecord.State.OUT),
        ).goesOutAs
        for (people in listOf(1, 6, 7, 10)) for (quality in Quality.entries) {
            assertThat(group(people, quality)).isEqualTo(if (quality == Quality.HD && people > 6) Quality.HIGH else quality)
            assertThat(group(people, quality, incognito = true)).isEqualTo(Quality.STANDARD)
        }
    }

    @Test fun `nothing private shows where a record is only named`() {
        val r = everything()
        for (one in listOf(r, r.groups[0], r.groups[0].people[0], r.links[0], r.invitesOut[0], r.invitesIn[0], r.asks[0])) {
            for (word in listOf("Sam", "Hiking", "abc", "Owl", "ann", "bob")) assertThat(one.toString()).doesNotContain(word)
        }
    }

    // ---- the file ----

    @Test fun `a file of a later version is left as it is`() {
        val text = JSONObject(everything().toText()).put("v", GroupRecords.VERSION + 1).toString()
        val disk = Disk(text.toByteArray())
        val book = GroupBook(GroupFile(disk)) { now }
        assertThat(runCatching { book.load() }.exceptionOrNull()).isInstanceOf(LaterVersionException::class.java)
        assertThat(book.later).isTrue()
        assertThat(book.opened).isFalse()
        fails { book.start("Hiking", "Sam") }
        fails { book.joinWith(Invite("x.onion", ByteArray(32), now + 1), "Ann", false) }
        assertThat(runCatching { book.links.load() }.isFailure).isTrue()
        assertThat(runCatching { book.links.save(emptyList()) }.isFailure).isTrue()
        assertThat(runCatching { GroupFile(disk).save(GroupRecords()) }.isFailure).isTrue()
        assertThat(disk.text).isEqualTo(text)
        assertThat(disk.aside).isEmpty()
        // The version it needs has been put on.
        disk.bytes = everything().toText().toByteArray()
        book.load()
        assertThat(book.later).isFalse()
        assertThat(book.records.value).isEqualTo(everything())
    }

    @Test fun `what was sealed by this app and makes no sense to it is not taken for damaged`() {
        val odd = JSONObject(everything().toText()).apply { getJSONArray("groups").getJSONObject(0).put("state", "ASLEEP") }.toString()
        for (text in listOf(odd, "{}", "", "[1]", """{"v":1}""")) {
            val disk = Disk(text.toByteArray())
            assertThat(runCatching { GroupFile(disk).load() }.exceptionOrNull()).isInstanceOf(LaterVersionException::class.java)
            assertThat(disk.aside).isEmpty()
            assertThat(disk.text).isEqualTo(text)
        }
    }

    @Test fun `only what is damaged for certain is set aside, and what cannot be opened just now is waited for`() {
        val disk = Disk(everything().toText().toByteArray())
        val book = GroupBook(GroupFile(disk)) { now }
        disk.shut = true
        assertThat(runCatching { book.load() }.isFailure).isTrue()
        assertThat(book.later).isFalse()
        fails { book.start("Hiking", "Sam") }
        assertThat(disk.aside).isEmpty()
        disk.shut = false; disk.damaged = true; disk.stuck = true
        // It would be written over.
        assertThat(runCatching { book.load() }.isFailure).isTrue()
        fails { book.start("Hiking", "Sam") }
        assertThat(disk.writes).isEqualTo(0)
        disk.stuck = false
        book.load()
        assertThat(disk.aside.single()).isEqualTo(everything().toText().toByteArray())
        assertThat(book.records.value).isEqualTo(GroupRecords())
        assertThat(book.start("Hiking", "Sam")).isNotNull()
        assertThat(GroupRecords.fromText(disk.text)).isEqualTo(book.records.value)
    }

    @Test fun `a save that fails changes nothing, whatever was to change`() {
        val g = host.group()
        val here = host.lets(g, "ann", "Ann")
        val coming = host.book.invite(g, "bob")!!.token
        host.way(coming, "bob")
        val waiting = host.book.invite(g, "cat")!!.token
        host.book.ask(AskRecord("a", g, 1, 2))
        val before = host.now()
        val text = host.disk.text
        host.disk.full = true
        val b = host.book
        for (what in listOf<() -> Unit>(
            { b.start("Fishing", "Sam") }, { b.mute(g, true) }, { b.quality(g, Quality.HD) }, { b.switches(g, false, false) }, { b.invite(g, "dan") }, { b.inviteThere(waiting, "cat") }, { b.inviteDeclined(waiting, "cat") },
            { b.takeBack(coming) }, { b.letIn(waiting, "cat") }, { b.oneTime(g) }, { b.remove(g, 2, true) }, { b.end(g) }, { b.linkGone(here) }, { b.contactGone("bob") },
            { b.invited("t", "ann", "Fishing") }, { b.joinWith(Invite("x.onion", ByteArray(32), now + 1), "Ann", false) }, { b.askThere("a") }, { b.askAllowed("a", ByteArray(1)) }, { b.askDone("a") }, { b.askGone("a") },
            { b.links.load(); b.links.save(emptyList()) }, { now += 40 * day; try { b.clear() } finally { now -= 40 * day } },
        )) { fails(what); assertThat(host.now()).isEqualTo(before) }
        assertThat(host.disk.text).isEqualTo(text)
        host.disk.full = false
        assertThat(host.book.remove(g, 2, true)).isTrue()
        host.again()
    }

    // ---- the host's side ----

    @Test fun `an invite goes from not told to in, and holds a place only once a way in is given`() {
        val g = host.book.start("Hiking", "Sam")!!.id
        val token = host.book.invite(g, "ann")!!.token
        assertThat(token).matches("[0-9a-f]{32}")
        fun state() = host.now().invitesOut.single().state
        assertThat(state()).isEqualTo(InviteOut.State.UNSENT)
        assertThat(host.book.invite(g, "ann")!!.token).isEqualTo(token)
        // Somebody else has nothing to say about it.
        host.book.inviteThere(token, "bob"); assertThat(state()).isEqualTo(InviteOut.State.UNSENT)
        host.book.inviteThere(token, "ann"); assertThat(state()).isEqualTo(InviteOut.State.WAITING)
        assertThat(host.book.letIn(token, "bob")).isEqualTo(GroupBook.Door.Closed)
        assertThat(host.book.letIn(token, "ann")).isEqualTo(GroupBook.Door.NoAddress)
        assertThat(host.group(g)!!.people).hasSize(1)
        host.book.housed(g, "abc.onion", "k"); host.book.housed(g, "other.onion", "k2")

        val link = host.way(token)
        assertThat(state()).isEqualTo(InviteOut.State.LETTING_IN)
        assertThat(link.let { it.address == "abc.onion" && it.role == Role.HOST && it.hybrid && !it.met && it.name.isEmpty() && it.group == g && it.number == 2 && it.key.size == 32 }).isTrue()
        assertThat(link.inviteExpiresAt).isEqualTo(now + day)
        host.again()
        assertThat(host.way(token)).isEqualTo(link)
        // Counted, and not shown.
        assertThat(host.group(g)!!.people.map { it.state }).containsExactly(PersonRecord.State.IN, PersonRecord.State.COMING).inOrder()
        assertThat(host.group(g)!!.present.map { it.name }).containsExactly("Sam")
        // Before they have come through the door nobody can say who they are.
        assertThat(host.book.hello(link.id, "Ann", false)).isNull()
        host.meets(link.id); now += 7
        assertThat(host.book.hello(link.id, "Ann", false)).isEqualTo(PersonRecord(2, "Ann", since = now))
        assertThat(state()).isEqualTo(InviteOut.State.DONE)
        assertThat(host.group(g)!!.present.map { it.name }).containsExactly("Sam", "Ann").inOrder()
        assertThat(host.book.letIn(token, "ann")).isEqualTo(GroupBook.Door.Closed)
        // On the next line, and with another name.
        val writes = host.disk.writes
        assertThat(host.book.hello(link.id, "Sam", true)!!.name).isEqualTo("Ann")
        assertThat(host.disk.writes).isEqualTo(writes)
    }

    @Test fun `once somebody is in, nothing says by which invite they came`() {
        val g = host.group()
        val link = host.lets(g, "ann", "Owl", incognito = true)
        assertThat(host.now().invitesOut.single().linkId).isEmpty()
        assertThat(host.now().link(link)!!.toJson().toString()).doesNotContain("ann")
        assertThat(host.now().group(g)!!.toJson().toString()).doesNotContain("ann")
        assertThat(host.group(g)!!.person(2)!!.incognito).isTrue()
    }

    @Test fun `declined and taken back wait until the other phone knows`() {
        val g = host.group()
        val no = host.book.invite(g, "ann")!!.token
        host.book.inviteDeclined(no, "bob"); assertThat(host.now().invitesOut.single().state).isEqualTo(InviteOut.State.UNSENT)
        host.book.inviteDeclined(no, "ann"); assertThat(host.now().invitesOut.single().state).isEqualTo(InviteOut.State.DECLINED)
        host.book.inviteThere(no, "ann"); assertThat(host.now().invitesOut.single().state).isEqualTo(InviteOut.State.DECLINED)
        assertThat(host.book.letIn(no, "ann")).isEqualTo(GroupBook.Door.Closed)
        // Asked again, it is another one, and the old one is gone.
        val again = host.book.invite(g, "ann")!!.token
        assertThat(again).isNotEqualTo(no)
        assertThat(host.now().invitesOut).hasSize(1)

        host.book.takeBack(again)
        assertThat(host.now().invitesOut.single().state).isEqualTo(InviteOut.State.TAKEN_BACK)
        assertThat(host.book.letIn(again, "ann")).isEqualTo(GroupBook.Door.Closed)
        host.book.inviteDeclined(again, "ann"); assertThat(host.now().invitesOut.single().state).isEqualTo(InviteOut.State.TAKEN_BACK)
        // A new one beside it.
        val third = host.book.invite(g, "ann")!!.token
        assertThat(host.now().invitesOut).hasSize(2)
        host.again()
        host.book.inviteThere(again, "ann")
        assertThat(host.now().invitesOut.single().token).isEqualTo(third)
    }

    @Test fun `an invite taken back or declined takes the way in with it`() {
        val g = host.group()
        val a = host.book.invite(g, "ann")!!.token; val b = host.book.invite(g, "bob")!!.token
        host.way(a); host.way(b, "bob")
        host.book.takeBack(a); host.book.inviteDeclined(b, "bob")
        assertThat(host.now().links).isEmpty()
        assertThat(host.group(g)!!.people).hasSize(1)
        assertThat(host.now().invitesOut.map { it.state to it.linkId }).containsExactly(InviteOut.State.TAKEN_BACK to "", InviteOut.State.DECLINED to "")
        // It had been used just now: they are told that they are out.
        val c = host.book.invite(g, "cat")!!.token
        val link = host.way(c, "cat").id; host.meets(link)
        host.book.takeBack(c)
        assertThat(host.now().link(link)!!.parting).isEqualTo(Parting.REMOVED)
        assertThat(host.book.hello(link, "Cat", false)).isNull()
        assertThat(host.group(g)!!.people).hasSize(1)
    }

    @Test fun `ten people with the host, and unanswered invites do not count`() {
        val g = host.group()
        repeat(20) { host.book.invite(g, "nobody$it") }
        for (n in 1..7) host.lets(g, "c$n", "N$n")
        val coming = host.way(host.book.invite(g, "c8")!!.token, "c8")
        assertThat(host.book.oneTime(g)).isInstanceOf(GroupBook.Door.Way::class.java)
        val token = host.book.invite(g, "late")!!.token
        host.book.inviteThere(token, "late")
        assertThat(host.book.letIn(token, "late")).isEqualTo(GroupBook.Door.Full)
        assertThat(host.book.oneTime(g)).isEqualTo(GroupBook.Door.Full)
        // The invite stays, and is good once there is a place.
        assertThat(host.now().invitesOut.last().state).isEqualTo(InviteOut.State.WAITING)
        host.book.remove(g, 2, wipe = false)
        val number = host.way(token, "late").number
        // Nobody gets a number that somebody had.
        assertThat(number).isEqualTo(11)
        assertThat(host.book.letIn(host.book.invite(g, "later")!!.token, "later")).isEqualTo(GroupBook.Door.Full)
        // Ways in that lapsed hold no place.
        host.meets(coming.id); host.book.hello(coming.id, "N8", false)
        now += day + 1
        assertThat(host.way(host.book.invite(g, "later")!!.token, "later").number).isEqualTo(12)
        assertThat(host.group(g)!!.people.map { it.number }).containsExactly(1, 2, 3, 4, 5, 6, 7, 8, 9, 12)
        assertThat(host.group(g)!!.present).hasSize(8)
    }

    @Test fun `three groups of one's own, and ten of others`() {
        val ids = List(3) { host.book.start("G$it", "Sam")!!.id }
        assertThat(host.book.start("one more", "Sam")).isNull()
        host.book.end(ids[0])
        assertThat(host.book.start("one more", "Sam")).isNotNull()
        repeat(10) { assertThat(guest.book.joinWith(Invite("x.onion", ByteArray(32) { _ -> it.toByte() }, now + day), "Ann", false)).isNotNull() }
        val more = Invite("x.onion", ByteArray(32) { 99 }, now + day)
        assertThat(guest.book.joinWith(more, "Ann", false)).isNull()
        guest.book.invited("t", "sam", "Hiking")
        assertThat(guest.book.join("t", "Ann", false)).isFalse()
        guest.book.leave(guest.now().groups.first().id, wipe = false)
        assertThat(guest.book.joinWith(more, "Ann", false)).isNotNull()
    }

    @Test fun `a name in use gets a number behind it, and stays short enough`() {
        val g = host.group()
        val names = listOf("sam", "Ann", "Ann", "a".repeat(40), "a".repeat(40), "\uD83E\uDD8A".repeat(20), "\uD83E\uDD8A".repeat(20), "\u4E2D".repeat(40), "\u4E2D".repeat(40))
        names.forEachIndexed { n, name -> host.lets(g, "c$n", name) }
        val given = host.group(g)!!.present.map { it.name }
        assertThat(given.subList(0, 4)).containsExactly("Sam", "sam (2)", "Ann", "Ann (2)").inOrder()
        assertThat(given.toSet()).hasSize(10)
        assertThat(given[5]).isEqualTo("a".repeat(36) + " (2)")
        assertThat(given[7]).isEqualTo("\uD83E\uDD8A".repeat(18) + " (2)")
        assertThat(given[9]).isEqualTo("\u4E2D".repeat(36) + " (2)")
        assertThat(given.all { it.length <= 40 && it.toByteArray().size <= 120 }).isTrue()
    }

    @Test fun `removed, a person and their link change together, and the link waits thirty days`() {
        val g = host.group()
        val ann = host.lets(g, "ann", "Ann"); val bob = host.lets(g, "bob", "Bob")
        host.lets(g, "cat", "Cat")
        host.book.ask(AskRecord("x", g, 2, 3)); host.book.ask(AskRecord("y", g, 3, 4))
        val writes = host.disk.writes
        assertThat(host.book.remove(g, 2, wipe = false)).isTrue()
        assertThat(host.disk.writes).isEqualTo(writes + 1)
        assertThat(host.book.remove(g, 3, wipe = true)).isTrue()
        assertThat(host.group(g)!!.present.map { it.name }).containsExactly("Sam", "Cat")
        assertThat(host.now().link(ann)!!.let { it.parting to it.partingAt }).isEqualTo(Parting.REMOVED to now)
        assertThat(host.now().link(bob)!!.parting).isEqualTo(Parting.WIPED_OR_LEFT)
        assertThat(host.now().asks).isEmpty()
        assertThat(host.now().linkOf(g, 2)).isNull()
        assertThat(host.book.remove(g, 2, wipe = true)).isFalse()
        assertThat(host.book.remove(g, 1, wipe = true)).isFalse()
        assertThat(host.book.remove(g, 9, wipe = true)).isFalse()
        assertThat(host.book.hello(ann, "Ann", false)).isNull()
        // Back in while the old link is still there: another person, with another number.
        assertThat(host.lets(g, "ann", "Ann")).isNotEqualTo(ann)
        assertThat(host.group(g)!!.present.last().number).isEqualTo(5)
        now += 30 * day
        assertThat(host.book.clear()).isEmpty()
        now += 1
        assertThat(host.book.clear().map { it.id }).containsExactly(ann, bob)
        assertThat(host.now().links.map { it.number }).containsExactly(4, 5)
        assertThat(host.group(g)!!.people).hasSize(5)
        host.again()
    }

    @Test fun `they left, or have been told`() {
        val g = host.group()
        val ann = host.lets(g, "ann", "Ann"); val bob = host.lets(g, "bob", "Bob")
        host.book.linkGone(ann)
        assertThat(host.group(g)!!.person(2)!!.state).isEqualTo(PersonRecord.State.OUT)
        host.book.remove(g, 3, wipe = true); host.book.linkGone(bob)
        assertThat(host.now().links).isEmpty()
        host.book.linkGone(bob)
    }

    @Test fun `ended, everybody is told, and the address goes with the last of them`() {
        val g = host.group()
        val ann = host.lets(g, "ann", "Ann"); val bob = host.lets(g, "bob", "Bob")
        host.book.remove(g, 3, wipe = true)
        val open = host.book.invite(g, "cat")!!.token; val given = host.book.invite(g, "dan")!!.token
        host.way(given, "dan")
        host.book.inviteDeclined(host.book.invite(g, "eve")!!.token, "eve")
        assertThat(host.book.wipe(g)).isFalse()
        assertThat(host.book.end(g)).isTrue()
        assertThat(host.group(g)!!.state).isEqualTo(GroupRecord.State.ENDED)
        assertThat(host.now().links.associate { it.id to it.parting }).isEqualTo(mapOf(ann to Parting.ENDED, bob to Parting.WIPED_OR_LEFT))
        assertThat(host.now().invitesOut.associate { it.token to it.state }).isEqualTo(mapOf(open to InviteOut.State.TAKEN_BACK, given to InviteOut.State.TAKEN_BACK))
        assertThat(host.group(g)!!.people.map { it.state }).containsExactly(PersonRecord.State.IN, PersonRecord.State.OUT, PersonRecord.State.OUT).inOrder()
        assertThat(host.book.invite(g, "fay")).isNull()
        assertThat(host.book.oneTime(g)).isEqualTo(GroupBook.Door.Closed)
        host.book.linkGone(ann)
        assertThat(host.group(g)!!.onionKey).isNotEmpty()
        host.book.linkGone(bob)
        assertThat(host.group(g)!!.let { it.onionKey + it.address }).isEmpty()
        // Its messages, and then the line that is left.
        assertThat(host.book.dismiss(g)).isFalse()
        assertThat(host.book.wipe(g)).isTrue()
        assertThat(host.now().toWipe).containsExactly(g)
        assertThat(host.book.dismiss(g)).isTrue()
        assertThat(host.now().groups).isEmpty()
        // They have yet to hear of it all the same.
        assertThat(host.now().invitesOut).hasSize(2)
        host.again()
    }

    @Test fun `a contact who is removed takes open invites along, and stays in a group`() {
        val g = host.group()
        val link = host.lets(g, "ann", "Ann")
        host.way(host.book.invite(g, "bob")!!.token, "bob"); host.book.invite(g, "cat"); host.book.invited("t", "bob", "Fishing")
        for (contact in listOf("ann", "bob")) host.book.contactGone(contact)
        assertThat(host.now().links.map { it.id }).containsExactly(link)
        assertThat(host.group(g)!!.people.map { it.name }).containsExactly("Sam", "Ann")
        assertThat(host.now().invitesOut.map { it.contactId }).containsExactly("cat")
        assertThat(host.now().invitesIn).isEmpty()
    }

    // ---- everybody else's side ----

    private fun Phone.asked(token: String = "t", from: String = "sam") = assertThat(book.invited(token, from, "Hiking")).isTrue()
    private val people = listOf(PersonRecord(1, "Sam", host = true), PersonRecord(2, "Ann (2)"))

    @Test fun `from an invite to being in, through both phones`() {
        val g = host.group()
        val token = host.book.invite(g, "ann")!!.token
        guest.asked(token); host.book.inviteThere(token, "ann")
        guest.asked(token)
        assertThat(guest.now().invitesIn.single().let { it.state to it.at }).isEqualTo(InviteIn.State.HERE to now)
        // Another contact cannot speak for it.
        assertThat(guest.book.invited(token, "bob", "Hiking")).isFalse()
        guest.book.inviteOver(token, "bob"); assertThat(guest.now().invitesIn).hasSize(1)

        assertThat(guest.book.wayIn(token, "sam", host.way(token).invite)).isNull()
        assertThat(guest.book.join(token, "Ann", false)).isTrue()
        assertThat(guest.now().me).isEqualTo("Ann")
        guest.again()
        // By way of the line, where a second is the smallest there is.
        val sent = Invite.parse(host.way(token).invite.encode())!!
        val link = guest.book.wayIn(token, "sam", sent)!!
        assertThat(link.let { it.address == address && it.role == Role.CALLER && it.onionKey == null && it.hybrid && it.group == it.id && it.key.contentEquals(host.way(token).key) }).isTrue()
        val group = guest.group(link.id)!!
        assertThat(group.let { it.waiting && !it.hosting && it.name == "Hiking" && it.me!!.name == "Ann" }).isTrue()
        // It is said again until they are through.
        val writes = guest.disk.writes
        assertThat(guest.book.wayIn(token, "sam", sent)).isEqualTo(link)
        assertThat(guest.disk.writes).isEqualTo(writes)

        guest.meets(link.id)
        guest.book.isNow(link.id, "Hiking!", 2, queue = false, mayAsk = false, people = people)
        assertThat(guest.now().invitesIn).isEmpty()
        assertThat(guest.group(link.id)!!.let { !it.waiting && it.name == "Hiking!" && it.me!!.name == "Ann (2)" && !it.queue && !it.mayAsk && it.present[0].host }).isTrue()
        now += 50
        val same = guest.disk.writes
        guest.book.isNow(link.id, "Hiking!", 2, queue = false, mayAsk = false, people = people)
        assertThat(guest.disk.writes).isEqualTo(same)
        guest.book.isNow(link.id, "Hiking!", 2, queue = false, mayAsk = false, people = people + PersonRecord(3, "Bob"))
        assertThat(guest.group(link.id)!!.people.map { it.since }).containsExactly(now - 50, now - 50, now).inOrder()
        guest.again()
    }

    @Test fun `a name for being incognito is not the one for the next time`() {
        guest.asked("a"); guest.asked("b")
        guest.book.join("a", "Ann", false); guest.book.join("b", "Owl", true)
        assertThat(guest.now().me).isEqualTo("Ann")
        val link = guest.book.wayIn("b", "sam", Invite("x.onion", ByteArray(32), now + day))!!
        assertThat(guest.group(link.id)!!.let { it.incognito && it.me!!.incognito && it.me!!.name == "Owl" }).isTrue()
    }

    @Test fun `declined, full, closed and taken back`() {
        for (t in listOf("no", "full", "closed")) guest.asked(t)
        guest.book.decline("no")
        assertThat(guest.now().invitesIn.first().state).isEqualTo(InviteIn.State.DECLINED)
        assertThat(guest.book.join("no", "Ann", false)).isFalse()
        // Until the host knows, it is not taken for a new one.
        guest.asked("no"); assertThat(guest.now().invitesIn.first().state).isEqualTo(InviteIn.State.DECLINED)
        guest.book.inviteOver("no", "sam")
        assertThat(guest.now().invitesIn.map { it.token }).containsExactly("full", "closed")

        guest.book.join("full", "Ann", false)
        guest.book.inviteFull("full", "bob"); assertThat(guest.now().invitesIn.first().state).isEqualTo(InviteIn.State.JOINING)
        guest.book.inviteFull("full", "sam"); assertThat(guest.now().invitesIn.first().state).isEqualTo(InviteIn.State.HERE)
        assertThat(guest.book.join("full", "Ann", false)).isTrue()

        guest.book.join("closed", "Ann", false)
        val link = guest.book.wayIn("closed", "sam", Invite("x.onion", ByteArray(32), now + day))!!
        guest.book.inviteOver("closed", "sam")
        assertThat(guest.group(link.id)).isNull()
        assertThat(guest.now().link(link.id)).isNull()
        assertThat(guest.now().invitesIn.map { it.token }).containsExactly("full")
    }

    @Test fun `one contact cannot fill this phone with invites`() {
        repeat(20) { guest.asked("t$it") }
        assertThat(guest.book.invited("more", "sam", "Hiking")).isFalse()
        guest.asked("other", from = "bob")
        guest.asked("t3")
    }

    @Test fun `a way in that lapsed is asked for again, on both phones`() {
        val g = host.group()
        val token = host.book.invite(g, "ann")!!.token
        guest.asked(token); guest.book.join(token, "Ann", false)
        val first = guest.book.wayIn(token, "sam", host.way(token).invite)!!
        val old = host.now().links.single()
        now += day
        assertThat(host.book.clear()).isEmpty(); assertThat(guest.book.clear()).isEmpty()
        assertThat(host.book.letIn(token, "ann")).isInstanceOf(GroupBook.Door.Way::class.java)
        now += 1
        assertThat(guest.book.clear().map { it.id }).containsExactly(first.id)
        assertThat(guest.now().let { it.groups.isEmpty() && it.links.isEmpty() }).isTrue()
        assertThat(guest.now().invitesIn.single().let { it.state == InviteIn.State.JOINING && it.linkId.isEmpty() && it.name == "Ann" }).isTrue()
        val fresh = host.way(token)
        assertThat(fresh.id).isNotEqualTo(old.id)
        assertThat(fresh.key.contentEquals(old.key)).isFalse()
        assertThat(host.now().links).hasSize(1)
        assertThat(host.group(g)!!.people).hasSize(2)
        assertThat(guest.book.wayIn(token, "sam", fresh.invite)).isNotNull()
        // Neither asked for again: the invite is as it was, and holds no place.
        now += day + 1
        assertThat(host.book.clear().map { it.id }).containsExactly(fresh.id)
        assertThat(host.now().invitesOut.single().state).isEqualTo(InviteOut.State.WAITING)
        assertThat(host.group(g)!!.people).hasSize(1)
    }

    /** Invited, joined, and the line went as this phone was about to prove itself. The host knows nothing of it. */
    private fun cutOff(): Triple<String, String, String> {
        val g = host.group()
        val token = host.book.invite(g, "ann")!!.token
        guest.asked(token); guest.book.join(token, "Ann", false)
        val link = guest.book.wayIn(token, "sam", host.way(token).invite)!!.id
        guest.halfMeets(link)
        return Triple(g, token, link)
    }

    @Test fun `a first meeting cut off is no way in either, and is asked for again`() {
        val (g, token, link) = cutOff()
        // It may still come to something, with the old key.
        val half = guest.now().link(link)!!
        assertThat(guest.book.wayIn(token, "sam", host.way(token).invite)).isEqualTo(half)
        now += day + 1
        assertThat(host.book.clear()).hasSize(1); assertThat(guest.book.clear()).isEmpty()
        now += hour
        assertThat(guest.book.clear().map { it.id }).containsExactly(link)
        assertThat(guest.now().let { it.groups.isEmpty() && it.invitesIn.single().state == InviteIn.State.JOINING && it.invitesIn.single().linkId.isEmpty() }).isTrue()
        val fresh = guest.book.wayIn(token, "sam", host.way(token).invite)!!
        assertThat(fresh.let { !it.met && it.oldKey == null && it.key.contentEquals(host.way(token).key) }).isTrue()
        assertThat(host.group(g)!!.people).hasSize(2)
    }

    @Test fun `another way in takes the place of one that was cut off, and so does its end`() {
        val (_, token, link) = cutOff()
        now += day + 1
        host.book.clear()
        val fresh = guest.book.wayIn(token, "sam", host.way(token).invite)!!
        assertThat(fresh.id).isNotEqualTo(link)
        assertThat(guest.now().let { r -> r.links.map { it.id } + r.groups.map { it.id } }).containsExactly(fresh.id, fresh.id)
        guest.halfMeets(fresh.id)
        guest.book.inviteOver(token, "sam")
        assertThat(guest.now().let { it.links.isEmpty() && it.groups.isEmpty() && it.invitesIn.isEmpty() }).isTrue()
    }

    @Test fun `once the host was heard, being in does not lapse`() {
        val (_, _, link) = cutOff()
        // What the host said is written down, and that the old key can go is not yet.
        guest.book.isNow(link, "Hiking", 2, true, true, people)
        now += 2 * day
        assertThat(guest.book.clear()).isEmpty()
        assertThat(guest.group(link)!!.state).isEqualTo(GroupRecord.State.IN)
        // Left before that: the host is told for as long as anybody.
        val other = guest.book.joinWith(Invite("x.onion", ByteArray(32) { 3 }, now + day), "Ann", false)!!.id
        guest.halfMeets(other); guest.book.leave(other, wipe = false)
        now += 2 * day
        assertThat(guest.book.clear()).isEmpty()
        assertThat(guest.now().link(other)!!.parting).isEqualTo(Parting.WIPED_OR_LEFT)
    }

    @Test fun `whoever came through the door and never said who they are holds no place for ever`() {
        val g = host.group()
        repeat(8) { host.meets((host.book.oneTime(g) as GroupBook.Door.Way).link.id) }
        val token = host.book.invite(g, "ann")!!.token
        val ann = host.way(token).id; host.meets(ann)
        assertThat(host.book.oneTime(g)).isEqualTo(GroupBook.Door.Full)
        // They may be about to say it.
        now += day + 1
        assertThat(host.book.clear()).isEmpty(); assertThat(host.book.oneTime(g)).isEqualTo(GroupBook.Door.Full)
        now += hour
        // Without having been cleared, too.
        assertThat(host.book.oneTime(g)).isInstanceOf(GroupBook.Door.Way::class.java)
        host.book.clear()
        assertThat(host.group(g)!!.people).hasSize(2)
        // If they come back after all, they are told.
        assertThat(host.now().links.count { it.parting == Parting.REMOVED && it.partingAt == now }).isEqualTo(9)
        assertThat(host.book.hello(ann, "Ann", false)).isNull()
        // Ann was asked, and can still come.
        assertThat(host.now().invitesOut.single().let { it.state == InviteOut.State.WAITING && it.linkId.isEmpty() }).isTrue()
        assertThat(host.way(token).id).isNotEqualTo(ann)
        now += 30 * day + 1
        assertThat(host.book.clear()).hasSize(11)
        assertThat(host.now().links).isEmpty()
        host.again()
    }

    @Test fun `a one-time link pressed again is known, also once it was used`() {
        val g = host.group()
        val way = (host.book.oneTime(g) as GroupBook.Door.Way).link.invite
        val link = guest.book.joinWith(way, "Ann", false)!!.id
        guest.halfMeets(link)
        assertThat(guest.book.joinWith(way, "Ann", false)).isNull()
        guest.meets(link); guest.book.links.save(guest.book.links.load().map { it.copy(oldKey = null) })
        guest.book.isNow(link, "Hiking", 2, true, true, people)
        guest.again()
        assertThat(guest.book.joinWith(way, "Ann", false)).isNull()
        guest.book.out(link, ended = false)
        assertThat(guest.book.joinWith(way, "Ann", false)).isNull()
        assertThat(guest.now().groups).hasSize(1)
        // Another to the same group is as good as any.
        assertThat(guest.book.joinWith((host.book.oneTime(g) as GroupBook.Door.Way).link.invite, "Ann", false)).isNotNull()
        // And one's own leads nowhere.
        assertThat(host.book.joinWith(way, "Sam", false)).isNull()
    }

    @Test fun `a one-time link works once, and lapses after a day`() {
        val g = host.group()
        val way = (host.book.oneTime(g) as GroupBook.Door.Way).link
        val link = guest.book.joinWith(way.invite, "Ann", false)!!
        assertThat(guest.group(link.id)!!.let { it.waiting && it.name.isEmpty() }).isTrue()
        assertThat(guest.book.joinWith(way.invite, "Ann", false)).isNull()
        now += day + 1
        host.book.clear(); guest.book.clear()
        for (phone in listOf(host, guest)) assertThat(phone.now().links).isEmpty()
        assertThat(guest.now().groups).isEmpty()
        assertThat(host.group(g)!!.people).hasSize(1)
    }

    private fun Phone.isIn(secret: Byte = 0): String {
        val id = book.joinWith(Invite("x.onion", ByteArray(32) { secret }, now + day), "Ann", false)!!.id
        meets(id); book.isNow(id, "Hiking", 2, true, true, people)
        return id
    }

    @Test fun `out, or ended for all, the group stays to be read and the link is gone`() {
        val a = guest.isIn(); val b = guest.isIn(1)
        guest.book.ask(AskRecord("x", a, 2, 1))
        guest.book.out(a, ended = false); guest.book.out(b, ended = true)
        assertThat(guest.now().groups.map { it.state }).containsExactly(GroupRecord.State.OUT, GroupRecord.State.ENDED).inOrder()
        assertThat(guest.now().let { it.links.isEmpty() && it.asks.isEmpty() && it.toWipe.isEmpty() }).isTrue()
        assertThat(guest.group(a)!!.people).hasSize(2)
        // Late, or once more.
        guest.book.isNow(a, "Hiking", 2, true, true, people); guest.book.out(a, ended = true)
        assertThat(guest.group(a)!!.state).isEqualTo(GroupRecord.State.OUT)
        // Let in again by the same address.
        assertThat(guest.isIn(2)).isNotEqualTo(a)
    }

    @Test fun `wiped by the host, a phone that stops halfway goes on at the next start`() {
        val g = guest.isIn()
        assertThat(guest.book.wipe(g)).isTrue()
        guest.again()
        assertThat(guest.now().toWipe).containsExactly(g)
        assertThat(guest.now().link(g)).isNotNull()
        guest.book.linkGone(g)
        assertThat(guest.group(g)!!.let { it.state == GroupRecord.State.WIPED && it.people.isEmpty() && it.name == "Hiking" }).isTrue()
        guest.book.dismiss(g)
        assertThat(guest.now().groups).isEmpty()
    }

    @Test fun `left, the host is told for thirty days at most, with or without the messages`() {
        val keep = guest.isIn(); val wipe = guest.isIn(1)
        assertThat(guest.book.leave(keep, wipe = false)).isTrue(); assertThat(guest.book.leave(wipe, wipe = true)).isTrue()
        assertThat(guest.now().toWipe).containsExactly(wipe)
        guest.book.dismiss(wipe)
        assertThat(guest.now().groups.map { it.state }).containsExactly(GroupRecord.State.OUT)
        assertThat(guest.now().links.map { it.parting }.toSet()).containsExactly(Parting.WIPED_OR_LEFT)
        assertThat(guest.now().links).hasSize(2)
        assertThat(guest.book.leave(keep, wipe = true)).isFalse()
        guest.book.linkGone(keep)
        now += 30 * day; assertThat(guest.book.clear()).isEmpty()
        now += 1; assertThat(guest.book.clear().map { it.id }).containsExactly(wipe)
        assertThat(guest.now().let { it.links.isEmpty() && it.groups.single().id == keep }).isTrue()
        // Before the host was ever reached there is nobody to tell.
        val id = guest.book.joinWith(Invite("x.onion", ByteArray(32) { 7 }, now + day), "Ann", false)!!.id
        guest.book.leave(id, wipe = false)
        assertThat(guest.now().let { it.link(id) == null && it.group(id) == null }).isTrue()
    }

    // ---- asking to connect ----

    @Test fun `an ask goes its way, and what it was sealed with goes when it is over`() {
        val g = host.group(); host.lets(g, "a", "Ann"); host.lets(g, "b", "Bob")
        assertThat(host.book.ask(AskRecord("x", g, 2, 3, privateKeys = ByteArray(3), publicKeys = ByteArray(4)))).isTrue()
        assertThat(host.book.askOf("x")!!.at).isEqualTo(now)
        assertThat(host.book.askThere("x")).isTrue(); assertThat(host.book.askThere("x")).isFalse()
        assertThat(host.book.askAllowed("x", ByteArray(5) { 1 }, "new contact")).isTrue()
        // Never sealed twice.
        assertThat(host.book.askAllowed("x", ByteArray(5) { 2 })).isFalse()
        host.again()
        assertThat(host.book.askOf("x")!!.let { it.sealedAnswer!!.contentEquals(ByteArray(5) { 1 }) && it.privateKeys != null }).isTrue()
        assertThat(host.book.askDone("x")).isTrue()
        assertThat(host.book.askOf("x")!!.let { it.privateKeys == null && it.publicKeys == null && it.sealedAnswer == null && it.contactId == "new contact" }).isTrue()
        assertThat(host.disk.text).doesNotContain("sealedAnswer")
        // The other way round is another question. Declined, nothing is left but that.
        host.book.ask(AskRecord("y", g, 3, 2, publicKeys = ByteArray(4)))
        assertThat(host.book.askRefused("y")).isTrue()
        assertThat(host.book.askOf("y")!!.let { it.state == AskRecord.State.TO_REFUSE && it.publicKeys == null }).isTrue()
    }

    @Test fun `three open asks, once a week to the same person, and only where the host allows it`() {
        val g = host.group(); for (n in 2..6) host.lets(g, "c$n", "N$n")
        fun ask(id: String, from: Int, to: Int) = host.book.ask(AskRecord(id, g, from, to))
        assertThat(ask("a", 2, 3)).isTrue()
        assertThat(ask("a", 2, 3)).isTrue()
        assertThat(ask("a", 2, 4)).isFalse()
        assertThat(ask("b", 2, 3)).isFalse()
        assertThat(ask("b", 2, 2)).isFalse()
        assertThat(ask("b", 2, 9)).isFalse()
        ask("b", 2, 4); ask("c", 2, 5)
        assertThat(ask("d", 2, 6)).isFalse()
        host.book.askDone("a")
        assertThat(ask("d", 2, 6)).isTrue()
        assertThat(ask("e", 2, 3)).isFalse()
        host.book.askGone("b"); assertThat(ask("b2", 2, 4)).isTrue()
        now += 7 * day; host.book.clear(); assertThat(host.now().asks).hasSize(4)
        now += 1; host.book.clear(); assertThat(host.now().asks).isEmpty()
        host.book.switches(g, queue = true, mayAsk = false)
        assertThat(ask("f", 2, 3)).isFalse()
    }

    // ---- the engine's side ----

    @Test fun `the engine changes keys, and not whose link it is or that it ends`() {
        val g = host.group(); val ann = host.lets(g, "ann", "Ann")
        val stale = host.book.links.load()
        host.book.remove(g, 2, wipe = true)
        host.book.links.save(stale.map { it.copy(key = ByteArray(32) { 8 }, code = "12", group = "x", number = 9) })
        assertThat(host.now().link(ann)!!.let { it.key[0] == 8.toByte() && it.code == "12" && it.group == g && it.number == 2 && it.parting == Parting.WIPED_OR_LEFT && it.partingAt == now }).isTrue()
        // When they were heard is not worth a write.
        val writes = host.disk.writes
        host.book.links.save(host.book.links.load().map { it.copy(lastHeardAt = 77) })
        assertThat(host.disk.writes).isEqualTo(writes)
    }

    @Test fun `a link that the engine has not seen yet is not lost, and one that is gone does not come back`() {
        val g = host.group(); val ann = host.lets(g, "ann", "Ann")
        val before = host.book.links.load()
        val bob = host.way(host.book.invite(g, "bob")!!.token, "bob").id
        host.book.links.save(before.map { it.copy(code = "12") })
        assertThat(host.now().links.map { it.id }).containsExactly(ann, bob)
        host.book.linkGone(ann)
        host.book.links.save(before)
        assertThat(host.now().links.map { it.id }).containsExactly(bob)
        // Dropped by the engine: the person goes with it.
        val cat = host.lets(g, "cat", "Cat")
        host.book.links.save(host.book.links.load().filter { it.id != cat })
        assertThat(host.group(g)!!.present.map { it.name }).containsExactly("Sam")
        assertThat(host.group(g)!!.people.last().state).isEqualTo(PersonRecord.State.OUT)
        // One that belongs to nobody is refused.
        fails { host.book.links.save(host.now().links + before[0].copy(id = "stranger")) }
    }

    /** Whatever happens, whoever is in a group has a link, and whoever has not is out of it. */
    @Test fun `a person and their link are never apart`() {
        val random = java.util.Random(7)
        repeat(60) {
            val phone = Phone(); val b = phone.book
            val g = phone.group(); val j = phone.isIn(1)
            repeat(60) {
                val r = phone.now()
                fun <T> any(of: List<T>) = if (of.isEmpty()) null else of[random.nextInt(of.size)]
                val contact = "c${random.nextInt(5)}"
                phone.disk.full = random.nextInt(6) == 0
                try {
                    when (random.nextInt(14)) {
                        0, 1 -> b.invite(g, contact)
                        2, 3 -> any(r.invitesOut)?.let { b.letIn(it.token, it.contactId) }
                        4, 5 -> any(r.links)?.let { phone.meets(it.id) }
                        6, 7 -> any(r.links)?.let { b.hello(it.id, "N", random.nextBoolean()) }
                        8 -> b.remove(g, random.nextInt(8), random.nextBoolean())
                        9 -> any(r.links)?.let { b.linkGone(it.id) }
                        10 -> { now += random.nextInt(20).toLong() * hour; b.clear() }
                        11 -> any(r.invitesOut)?.let { b.takeBack(it.token) }
                        12 -> b.contactGone(contact)
                        13 -> when (random.nextInt(12)) { 0 -> b.end(g); 1 -> b.out(j, true); 2 -> b.leave(j, true); else -> b.oneTime(g) }
                    }
                } catch (_: NotSavedException) { assertThat(phone.now()).isEqualTo(r) }
                val s = phone.now()
                for (group in s.groups) {
                    val open = s.links.filter { it.group == group.id && it.parting == Parting.NONE }
                    if (group.hosting) {
                        assertThat(open.map { it.number }).containsExactlyElementsIn(group.people.filter { !it.host && it.state != PersonRecord.State.OUT }.map { it.number })
                        assertThat(group.people.count { it.state != PersonRecord.State.OUT }).isAtMost(10)
                    } else assertThat(open).hasSize(if (group.state == GroupRecord.State.IN) 1 else 0)
                    assertThat(group.people.map { it.number }.toSet()).hasSize(group.people.size)
                }
                for (invite in s.invitesOut) assertThat(invite.state == InviteOut.State.LETTING_IN).isEqualTo(s.link(invite.linkId) != null)
            }
            phone.disk.full = false
            phone.again()
        }
    }
}
