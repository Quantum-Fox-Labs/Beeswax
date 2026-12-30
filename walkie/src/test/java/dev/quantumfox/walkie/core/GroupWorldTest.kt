package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Three phones with everything there can be around the one group that is about to end: Sam's, with Ann and Bob. The three
 * are in another one of Sam's, Bob is in one of Ann's, and Sam and Ann are contacts, by the same network. Each has said something
 * in all of it. The phones are put as they were as often as is wanted, die where they are told to, and start again from their disk.
 */
@OptIn(ExperimentalCoroutinesApi::class)
abstract class GroupWorldTest : GroupPhonesTest() {

    /** What is on a phone that is off. [group] is what it calls the one that is to end. */
    class Kept(val records: GroupRecords, val notes: MemoryNotes, val people: List<Contact>, val said: MemoryNotes, val group: String)

    /** A phone as the app has it: groups, and contacts beside them. */
    inner class Whole(val name: String, disk: Disk, notes: MemoryNotes, private val people: MemoryStore, private val said: MemoryNotes, val group: String) {
        constructor(name: String, kept: Kept) : this(name, Disk(kept.records), kept.notes.copy(), MemoryStore(kept.people), kept.said.copy(), kept.group)
        /** Several worlds go round at once, and each open line holds a thread. */
        private val io = Dispatchers.IO.limitedParallelism(40)
        val one = Somebody(name, disk, notes, io = io, pingEveryMs = PING_MS).also { it.group = group }
        val pairs = Phone(store = people, notes = said, made = { p ->
            WalkieEngine(one.phone.net, people, said, p.ear, p.faces, { one.phone.clock }, one.phone::elapsed, PING_MS, 1_000_000, { Backoff(20, 100) }, io = io, log = { p.logged += it })
        }).engine
        suspend fun on() = apply { pairs.start(); one.on() }
        suspend fun off() { one.off(); pairs.stop() }
        fun kept() = Kept(one.disk.saved, one.notes.copy(), people.saved, said.copy(), group)
        /** The same phone with what was on it when it [died], or as it is now. */
        fun again(died: Pair<GroupRecords, MemoryNotes>? = null) =
            Whole(name, died?.let { Disk(it.first) } ?: one.disk, died?.second ?: one.notes, people, said, group).also { it.one.phone.clock = one.phone.clock }
        val addresses get() = (one.disk.saved.groups.filter { it.hosting }.map { it.address } + one.disk.saved.links.map { it.address } + people.saved.map { it.address }).toSet()

        /** All that is on the disk and has nothing to do with the one that ends, as it is written there. */
        fun others(): Map<String, String> {
            val all = sortedMapOf<String, String>()
            val r = one.disk.saved
            r.groups.filter { it.id != group }.forEach { all["group ${it.id}"] = it.toJson().toString() }
            r.links.filter { it.group != group }.forEach { all["link ${it.id}"] = it.toJson().toString() }
            val mine = r.links.filter { it.group != group }.map { it.id } + r.groups.map { it.id } - group
            for (note in one.notes.about.values.filter { it.contactId in mine }) all["note ${note.id}"] = note.toJson().toString() + (one.notes.sound[note.id]?.let(::packs) ?: "nothing")
            all["people"] = Contact.listToJson(people.saved)
            for (note in said.about.values) all["said ${note.id}"] = note.toJson().toString() + (said.sound[note.id]?.let(::packs) ?: "nothing")
            all["me"] = r.me
            return all
        }
        private fun packs(all: List<ByteArray>) = all.joinToString(" ") { "${it.size} ${it.contentHashCode()}" }

        /** Of the group that ends, everything shown, by what it is. */
        val texts get() = one.texts()
        val written get() = one.disk.saved.group(group)
        /** The links there are for it. */
        val links get() = one.disk.saved.links.filter { it.group == group }
        /** Of what is on the disk, what is of that group or of nobody at all. */
        fun ofIt(): List<Note> { val r = one.disk.saved; val rest = (r.groups.map { it.id } + r.links.filter { it.group != group }.map { it.id }) - group; return one.notes.about.values.filter { it.contactId !in rest } }

        /** Nothing is there that nothing says anything about, and nothing is said to be there that is not. */
        fun sound(at: String) {
            val r = one.disk.saved
            assertWithMessage("$at: $name, of nobody").that(one.notes.about.values.filter { n -> r.group(n.contactId) == null && r.link(n.contactId) == null }).isEmpty()
            assertWithMessage("$at: $name, without a word about it").that(one.notes.sound.keys - one.notes.about.keys).isEmpty()
            assertWithMessage("$at: $name, without its sound").that(one.notes.about.values.filter { !it.burned && it.whole && (one.notes.sound[it.id]?.size ?: 0) < it.count }).isEmpty()
            assertWithMessage("$at: $name, still to go").that(r.leftOver).isEmpty()
        }
    }

    suspend fun Somebody.met(group: String) = until { engine.begun(group) && disk.saved.link(group)?.oldKey == null }

    /** Made once, and then only ever started from. */
    suspend fun kept(): List<Kept> = made ?: run {
        val names = listOf("Sam", "Ann", "Bob")
        val all = names.map { Whole(it, Disk(), MemoryNotes(), MemoryStore(), MemoryNotes(), "") }
        val (hub, a, b) = all
        all.forEach { it.on() }
        suspend fun group(host: Somebody, name: String, vararg others: Somebody): List<Pair<Somebody, String>> {
            val id = host.hall.start(name, host.name)!!.id
            val back = host.group
            host.group = id
            val ids = listOf(host to id) + others.map { it to it.hall.joinWith(host.way(), it.name, false)!!.also { g -> it.met(g) } }
            host.group = back
            return ids
        }
        suspend fun says(ids: List<Pair<Somebody, String>>, what: String) {
            for ((n, whose) in ids.withIndex()) {
                val (one, id) = whose
                one.engine.sendFile(id, Kind.TEXT, "$what ${one.name}".toByteArray(), 0, one.phone.clock)
                until { ids.all { (o, g) -> o.reads(g).size == n + 1 && o.reads(g).none { it.startsWith("?") } } }
            }
        }
        val it = group(hub.one, "Hiking", a.one, b.one)
        val second = group(hub.one, "Fishing", a.one, b.one)
        val third = group(a.one, "Chess", b.one)
        says(it, "by"); says(second, "elsewhere"); says(third, "at home")
        hub.one.engine.talk(second[0].second)!!.apply { say("over there"); end() }
        hub.one.group = it[0].second
        hub.one.send(200_000)
        until { all.zip(it).all { (w, g) -> w.one.engine.notes.notes.value.count { n -> n.contactId == g.second && n.whole } == 4 } && second.all { (o, g) -> o.reads(g).size == 4 } }
        // Contacts.
        val ann = hub.pairs.invite("Ann")
        val way = Invite.parse(hub.pairs.contacts.value.single().contact.invite.encode())!!
        until { directory[way.address] != null }
        a.pairs.join(way, "Sam")
        until { a.pairs.contacts.value.singleOrNull()?.let { c -> c.status == LinkStatus.CONNECTED && c.contact.oldKey == null } == true }
        hub.pairs.sendFile(ann, Kind.TEXT, "between us".toByteArray(), 0, 1); a.pairs.sendFile(a.pairs.contacts.value.single().contact.id, Kind.PHOTO, ByteArray(9_000) { n -> n.toByte() }, 0, 2)
        until { listOf(hub, a).all { w -> w.pairs.notes.notes.value.let { n -> n.size == 2 && n.all { it.whole && (!it.mine || it.delivered) } } } }
        until { all.all { w -> w.one.owed().isEmpty() && w.one.notes.about.values.all { n -> n.seq != 0L && n.owed.isEmpty() } } }
        delay(50)
        all.forEach { w -> w.off() }
        val done = all.zip(it).map { (w, g) -> w.kept().let { k -> Kept(k.records, k.notes, k.people, k.said, g.second) } }
        // Of the last one Ann has half, and gets the rest when she is there.
        val photo = done[0].notes.about.values.single { n -> n.kind == Kind.PHOTO }
        done[0].notes.about[photo.id] = photo.copy(owed = setOf(2), delivered = false, doneAt = 0)
        val hers = done[1].notes.about.values.single { n -> n.kind == Kind.PHOTO }
        done[1].notes.about[hers.id] = hers.copy(count = 50)
        done[1].notes.sound[hers.id] = done[1].notes.sound[hers.id]!!.take(50)
        directory.clear()
        done.also { made = it }
    }

    /** The three, and one of them, [dying], that dies after so many more writes. */
    inner class World(kept: List<Kept>, private val dying: Int = 0) {
        val all = kept.zip(listOf("Sam", "Ann", "Bob")).map { (k, name) -> Whole(name, k) }.toMutableList()
        val hub get() = all[0]
        val a get() = all[1]
        val b get() = all[2]
        val who get() = all[dying]
        val before = all.map { it.others() }
        /** What it says of the group on the host's phone, and which of the numbers there is Ann's. */
        val group = hub.group

        /** So many writes from now on. */
        @Volatile private var left = -1
        /** On the disk when it died. */
        @Volatile private var died: Pair<GroupRecords, MemoryNotes>? = null
        var deaths = 0
        /** After each start it dies again, so many times in all. */
        var lives = 1

        fun dies(after: Int) { left = after; watch() }
        private var every = -1
        fun diesEvery(writes: Int, times: Int) { every = writes; lives = times; dies(writes) }
        private fun watch() {
            val phone = who
            val wrote = { synchronized(this) {
                if (left > 0 && who === phone && --left == 0) {
                    // Its engine lives until it is stopped, and on a line opened just now could go on with something this
                    // disk does not know, and answer that it is done. So from here on nothing is written down any more,
                    phone.one.disk.full = true; phone.one.notes.full = true
                    val then = phone.one.disk.saved to phone.one.notes.copy()
                    // and nobody hears of anything it does.
                    phone.one.phone.net.online.value = null
                    gone(phone)
                    all.forEach { it.one.phone.net.cutEverything() }
                    // Last, for with this it is started again, and then its addresses are those of the new one.
                    died = then
                }
            } }
            phone.one.disk.wrote = { wrote() }; phone.one.notes.wrote = wrote
        }
        /** Nobody finds it any more. */
        private fun gone(phone: Whole) =
            directory.keys.removeAll(phone.addresses.filter { address -> phone.one.disk.saved.let { r -> r.groups.any { it.hosting && it.address == address } || r.links.any { it.address == address && it.role == Role.HOST } } || dying == 0 }.toSet())
        val dead get() = died != null
        /** It was not to die so late. */
        fun rested() { synchronized(this) { left = -1 } }
        suspend fun revive() {
            val from = died ?: return
            deaths++
            who.off()
            // It may have been putting itself there as it died.
            gone(who)
            died = null
            all[dying] = who.again(from)
            // Nothing goes before it is written down that it is to go.
            if (who.written?.state.let { it != null && it != GroupRecord.State.WIPED }) assertWithMessage("gone too early").that(who.one.notes.let { n -> n.about.values.count { it.contactId == who.group && it.kind == Kind.TEXT && !it.burned && n.sound.containsKey(it.id) } }).isAtLeast(3)
            left = if (every > 0 && deaths < lives) every else -1
            watch()
            who.on()
        }

        /** Until [what], however often it dies meanwhile. */
        suspend fun reach(at: String, ms: Long = 8_000, what: () -> Boolean) {
            val line = Throwable().stackTrace.first { it.fileName.orEmpty().startsWith("Group") && !it.methodName.startsWith("reach") }.let { "${it.fileName}:${it.lineNumber}" }
            val there = withTimeoutOrNull(ms) {
                while (true) { until { died != null || what() }; if (died == null) break; revive() }
            }
            if (there == null) throw AssertionError("$at: never came to that, $line. ${told()}")
        }
        fun told() = all.joinToString("; ") { w -> "${w.name}: ${w.written?.state} ${w.written?.present?.map { it.name }} links ${w.links.map { "${it.number} ${it.parting}" }} ${w.one.engine.contacts.value.map { it.status }} notes ${w.ofIt().map { "${it.kind} ${it.count}/${it.total} seq=${it.seq != 0L} burned=${it.burned} owed=${it.owed}" }}" }

        /** Turned off and on again by its owner. */
        suspend fun restart(n: Int) { all[n].off(); all[n] = all[n].again(); if (n == dying) watch(); all[n].on() }
        /** After [again] by hand. */
        fun watchAgain() = watch()
        suspend fun off(n: Int) = all[n].off()
        fun later(ms: Long) = all.forEach { it.one.phone.clock += ms }

        /** At the end of it all. Nothing that has to do with anything else has changed by one byte. */
        fun rest(at: String) {
            for ((w, was) in all.zip(before)) {
                w.sound(at)
                assertWithMessage("$at: the rest of ${w.name}'s").that(w.others()).isEqualTo(was)
            }
        }
        suspend fun close() = all.forEach { it.off() }
    }

    enum class End(val byHost: Boolean) { REMOVE(true), WIPE(true), END(true), LEAVE(false), DELETE(false) }
    enum class Away { NOBODY, A_WEEK, TOO_LONG }

    /** False also if the phone it is done on died of it: whether it has been done is seen from its disk. */
    suspend fun World.does(end: End): Boolean = try { doing(end) } catch (e: NotSavedException) { if (dead) false else throw e }
    private suspend fun World.doing(end: End): Boolean = when (end) {
        End.REMOVE -> hub.one.hall.remove(hub.group, 2, wipe = false)
        End.WIPE -> hub.one.hall.remove(hub.group, 2, wipe = true)
        End.END -> hub.one.hall.end(hub.group)
        End.LEAVE -> a.one.hall.leave(a.group, delete = false)
        End.DELETE -> a.one.hall.leave(a.group, delete = true)
    }

    fun World.annOnHub() = hub.links.filter { it.number == 2 }

    /** Whoever does it has it written down. */
    fun World.holds(end: End) = when {
        end == End.END -> hub.written!!.state == GroupRecord.State.ENDED
        end.byHost -> hub.written!!.person(2)!!.state == PersonRecord.State.OUT
        else -> a.written?.state != GroupRecord.State.IN
    }

    /** Both know that the other knows; or one died just before it could say so, and then that ends in its time. */
    suspend fun World.heard(at: String) {
        reach(at) { a.links.isEmpty() || annOnHub().isEmpty() }
        do {
            if (dead) revive()
            val both = withTimeoutOrNull(if (deaths > 0) 300 else 8_000) { until { dead || a.links.isEmpty() && annOnHub().isEmpty() } }
            assertWithMessage("$at: nobody died, and yet one waits").that(both != null || deaths > 0 || dead).isTrue()
        } while (dead)
        // Before the clock moves on everybody else has all there is.
        if (hub.written!!.state == GroupRecord.State.IN) reach(at) { hub.one.owed().isEmpty() && b.one.reads() == hub.one.reads() }
        for (one in listOf(1, 0)) if ((if (one == 0) annOnHub() else a.links).isNotEmpty()) {
            // Ann's is turned down where nobody knows her any more, and then a day is enough.
            if (one == 1) { reach("$at: turned down") { a.one.engine.contacts.value.first { it.contact.id == a.group }.status == LinkStatus.REFUSED }; a.one.tidied(); a.one.phone.clock += DAY }
            else hub.one.phone.clock = annOnHub().single().partingAt + 30 * DAY
            all[one].one.tidied()
            assertWithMessage("$at: ${all[one].name} waits for as long as that").that(if (one == 0) annOnHub() else a.links).isNotEmpty()
            all[one].one.phone.clock += 1
            all[one].one.tidied()
            reach(at) { (if (one == 0) annOnHub() else a.links).isEmpty() }
        }
    }

    suspend fun World.over(end: End, away: Away, at: String) {
        // On the phone of whoever is out.
        val state = when (end) { End.REMOVE, End.LEAVE -> GroupRecord.State.OUT; End.WIPE -> GroupRecord.State.WIPED; End.END -> GroupRecord.State.ENDED; End.DELETE -> null }
        assertWithMessage("$at: Ann's").that(a.written?.state).isEqualTo(state)
        if (end == End.WIPE || end == End.DELETE) {
            reach(at) { a.ofIt().isEmpty() }
            if (end == End.WIPE) assertWithMessage("$at: nobody is named").that(a.written!!.people).isEmpty()
        } else {
            assertWithMessage("$at: Ann's").that(a.texts).containsExactly("by Sam", "by Ann", "by Bob").inOrder()
            assertWithMessage("$at: half of something").that(a.ofIt().filter { it.burned || !it.mine && !it.whole }).isEmpty()
            if (away == Away.NOBODY) assertWithMessage("$at: Ann's own").that(a.ofIt().filter { it.mine }.map { it.kind }).containsExactly(Kind.TEXT, Kind.VOICE, Kind.VOICE)
            assertWithMessage("$at: the photo").that(a.ofIt().count { it.kind == Kind.PHOTO }).isEqualTo(if (away == Away.A_WEEK && end.byHost) 0 else 1)
        }
        assertThat(a.one.engine.talk(a.group)).isNull()
        // On the host's.
        assertWithMessage("$at: owed").that(hub.one.owed()).isEmpty()
        assertWithMessage("$at: of hers and not posted").that(hub.ofIt().filter { !it.mine && it.seq == 0L }).isEmpty()
        assertWithMessage("$at: the host's").that(hub.texts).containsExactly("by Sam", "by Ann", "by Bob").inOrder()
        val spoken = away == Away.NOBODY || !end.byHost
        assertWithMessage("$at: what waited").that(hub.one.voices().count { it == "waits" }).isEqualTo(if (!spoken || end == End.REMOVE || end == End.WIPE) 0 else 1)
        assertWithMessage("$at: half").that(hub.one.voices()).doesNotContain("half")
        if (end == End.END) {
            reach(at) { b.links.isEmpty() && b.written!!.state == GroupRecord.State.ENDED }
            // Whether Bob has said so may be lost as well.
            hub.one.phone.clock += 30 * DAY + 1; hub.one.tidied(); if (dead) revive()
            reach(at) { hub.links.isEmpty() && hub.written!!.address.isEmpty() && hub.written!!.onionKey.isEmpty() }
            assertWithMessage(at).that(b.texts).containsExactly("by Sam", "by Ann", "by Bob").inOrder()
            assertWithMessage(at).that(b.ofIt().filter { !it.mine && !it.whole }).isEmpty()
        } else {
            reach(at) { b.written!!.present.map { it.name } == listOf("Sam", "Bob") && hub.one.owed().isEmpty() && b.one.reads() == hub.one.reads() && hub.one.voices().count { it == "host" } == 1 }
            assertWithMessage(at).that(hub.links.map { it.number to it.parting }).containsExactly(3 to Parting.NONE)
        }
    }

    /** Sam is speaking, and behind that something of Ann's waits, and something of hers is half here. */
    suspend fun World.speaks(at: String, ann: Boolean): Pair<WalkieEngine.Talk, WalkieEngine.Talk?> {
        val mine = hub.one.begin().apply { say("host", 60) }
        var half: WalkieEngine.Talk? = null
        if (ann) {
            reach(at) { a.one.talking == listOf(1) }
            a.one.speak("waits")
            reach(at) { a.one.engine.notes.notes.value.any { it.mine && it.kind == Kind.VOICE && it.delivered } }
            half = a.one.begin().apply { say("half", 60) }
            val link = annOnHub().single().id
            reach(at) { hub.one.notes.about.values.count { it.contactId == link } == 2 }
        }
        return mine to half
    }

    fun long(block: suspend () -> Unit) = runBlocking { withTimeout(60_000) { block() } }

    companion object {
        /** As the app has it with contacts. A computer that is busy for some seconds is not to have all of them call again: what somebody is just saying then comes only when they are done. */
        const val PING_MS = 5_000L
        const val DAY = 24 * HOUR
        private var made: List<Kept>? = null
    }
}
