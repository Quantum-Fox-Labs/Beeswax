package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import com.google.common.truth.Truth.assertWithMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.stateIn
import org.junit.After
import org.junit.Test

/** Who is speaking, as the screens are to show it. */
class GroupTalkTest : GroupPhonesTest() {
    private val people = listOf(1 to "Sam", 2 to "Ann", 3 to "Bob", 4 to "Me").map { (n, name) -> PersonRecord(n, name, host = n == 1) }
    private var record = GroupRecord("g", "Hiking", hosting = false, myNumber = 4, people = people)
    private var standing = Standing.HERE
    private var notes = emptyList<Note>()
    private var now = 1_000L
    private val watch = TalkWatch()
    private var seq = 0L

    private fun look(vararg talking: Int) = watch.look(GroupPart(record, standing, talking = talking.toList()), notes, now)
    private fun GroupTalk.names() = talkers.map { it.name + if (it.speaking) "" else "." }
    /** Offered, and [count] of it is here. */
    private fun offered(id: String, who: Int, count: Int = 0, kind: Kind = Kind.VOICE) {
        notes = notes.filter { it.id != id } + Note(id, "g", mine = false, at = 0, quality = Quality.STANDARD, count = count, total = 20, author = who, seq = ++seq, kind = kind)
    }
    private fun mine(id: String, seq: Long = 0, total: Int = -1, kind: Kind = Kind.VOICE) {
        notes = notes.filter { it.id != id } + Note(id, "g", mine = true, at = 0, quality = Quality.STANDARD, count = 9, total = total, seq = seq, kind = kind)
    }

    @Test fun `one under the other in the order they began, each until what they said is here`() {
        assertThat(look()).isEqualTo(GroupTalk())
        assertThat(look(2).names()).containsExactly("Ann")
        assertThat(look(2, 3).names()).containsExactly("Ann", "Bob").inOrder()
        val finished = look(3)
        assertThat(finished.names()).containsExactly("Ann.", "Bob").inOrder()
        offered("a", 2)
        assertThat(look(3).names()).containsExactly("Ann.", "Bob").inOrder()
        assertThat(finished.talkers.notYetIn(notes)).hasSize(2)
        offered("a", 2, count = 4)
        // Whoever draws the two together knows it before this does.
        assertThat(finished.talkers.notYetIn(notes).map { it.name }).containsExactly("Bob")
        assertThat(look(3).names()).containsExactly("Bob")
        offered("b", 3, count = 20)
        assertThat(look()).isEqualTo(GroupTalk())
        assertThat(watch.nextAt).isNull()
    }

    @Test fun `a host that says a thousand times that somebody comes and goes does not fill the phone`() {
        repeat(1_000) { look(2, 3); look(2) }
        val line = TalkWatch::class.java.getDeclaredField("line").run { isAccessible = true; get(watch) as Collection<*> }
        assertThat(line.size).isAtMost(64)
        assertThat(look(2).names()).contains("Ann")
        assertThat(look(2, 3).names()).containsAtLeast("Ann", "Bob").inOrder()
    }

    @Test fun `nothing is left standing when nothing comes`() {
        look(2)
        look()
        assertThat(watch.nextAt).isEqualTo(now + TalkWatch.SOON_MS)
        now += TalkWatch.SOON_MS - 1
        assertThat(look().names()).containsExactly("Ann.")
        now++
        assertThat(look()).isEqualTo(GroupTalk())
    }

    @Test fun `nor when it was offered and never comes, or is burned on its way`() {
        look(2); offered("a", 2); look()
        now += TalkWatch.COMING_MS - 1
        assertThat(look().names()).containsExactly("Ann.")
        now++
        assertThat(look()).isEqualTo(GroupTalk())
        notes = emptyList()
        look(3); look(); offered("b", 3)
        assertThat(look().names()).containsExactly("Bob.")
        notes = emptyList()
        assertThat(look()).isEqualTo(GroupTalk())
    }

    @Test fun `nor when somebody leaves, or the line or the group goes`() {
        assertThat(look(2, 3).names()).hasSize(2)
        record = record.copy(people = people.map { if (it.number == 2) it.copy(state = PersonRecord.State.OUT) else it })
        assertThat(look(2, 3).names()).containsExactly("Bob")
        for (gone in listOf(Standing.HOST_AWAY, Standing.OFF, Standing.NO_NETWORK, Standing.OUT, Standing.ENDED, Standing.WIPED)) {
            standing = Standing.HERE
            assertThat(look(3).names()).containsExactly("Bob")
            standing = gone
            assertWithMessage("$gone").that(look()).isEqualTo(GroupTalk())
            assertWithMessage("$gone").that(look(3)).isEqualTo(GroupTalk())
        }
    }

    @Test fun `something they said before is not taken for what they say now`() {
        offered("old", 2, count = 20)
        look(2)
        // Said earlier, and only here now. And what they send besides is no voice.
        offered("earlier", 2, count = 20)
        assertThat(look(2).names()).containsExactly("Ann")
        assertThat(look(2).talkers.notYetIn(notes)).hasSize(1)
        offered("photo", 2, count = 20, kind = Kind.PHOTO)
        assertThat(look().names()).containsExactly("Ann.")
        assertThat(look().talkers.notYetIn(notes)).hasSize(1)
        offered("this", 2, count = 20)
        assertThat(look()).isEqualTo(GroupTalk())
    }

    @Test fun `a video of theirs ends it as well, but not one from before nor in place of a voice that is here`() {
        offered("old", 2, count = 20, kind = Kind.VIDEO)
        look(2)
        assertThat(look().names()).containsExactly("Ann.")
        // On its way, of which nothing can be seen yet.
        offered("film", 2, count = 4, kind = Kind.VIDEO)
        now += TalkWatch.SOON_MS
        assertThat(look().names()).containsExactly("Ann.")
        offered("film", 2, count = 20, kind = Kind.VIDEO)
        assertThat(look()).isEqualTo(GroupTalk())
        look(2); look()
        offered("next", 2, kind = Kind.VIDEO)
        assertThat(look().names()).containsExactly("Ann.")
        offered("this", 2, count = 20)
        assertThat(look()).isEqualTo(GroupTalk())
    }

    @Test fun `whoever begins again comes after those who began meanwhile`() {
        look(2, 3)
        assertThat(look(3).names()).containsExactly("Ann.", "Bob").inOrder()
        assertThat(look(3, 2).names()).containsExactly("Bob", "Ann").inOrder()
        // Nobody heard here that Bob had stopped.
        assertThat(look(2, 3).names()).containsExactly("Ann", "Bob").inOrder()
    }

    // ---- yours comes next ----

    @Test fun `yours comes next only if one began before and has yet to be posted`() {
        look()
        mine("m"); assertThat(look().ahead).isEqualTo(0)
        // Whoever begins later does not go before.
        assertThat(look(2).ahead).isEqualTo(0)
        mine("m", seq = 5, total = 9); look(2)
        mine("n"); assertThat(look(2).ahead).isEqualTo(1)
        mine("n", total = 9); assertThat(look(2, 3).ahead).isEqualTo(1)
        assertThat(look(3).ahead).isEqualTo(0)
        mine("n", seq = 6, total = 9)
        assertThat(look(3).ahead).isEqualTo(0)
    }

    @Test fun `with somebody before who still speaks one's own is not heard yet, with the queue on and off`() {
        for (on in listOf(true, false)) {
            record = record.copy(queue = on)
            notes = emptyList()
            look()
            look(2); mine("m$on")
            assertThat(look(2).held).isTrue()
            // Whoever begins later does not go before.
            assertThat(look(2, 3).held).isTrue()
            assertThat(look(3).held).isFalse()
            // The one before is over, and what is said now is not.
            mine("m$on", total = 9); mine("n$on")
            assertThat(look(3).held).isTrue()
            assertThat(look().held).isFalse()
        }
    }

    @Test fun `nor is a video, or what is said while one's own is still on its way`() {
        look(2)
        mine("film", kind = Kind.VIDEO)
        assertThat(look(2).held).isTrue()
        assertThat(look(2, 3).held).isTrue()
        assertThat(look(3).held).isFalse()
        // Filmed, but the host does not have all of it.
        mine("film", kind = Kind.VIDEO, total = 9); mine("m")
        assertThat(look().held).isTrue()
        notes = notes.map { if (it.video) it.copy(delivered = true) else it }
        assertThat(look().held).isFalse()
        // One that was made in another way has no place at the host's.
        notes = emptyList(); look()
        mine("sent", kind = Kind.VIDEO, total = 9); mine("n")
        assertThat(look().held).isFalse()
    }

    @Test fun `one who has finished behind another still goes before`() {
        look(2, 3)
        mine("m"); assertThat(look(2, 3).ahead).isEqualTo(2)
        assertThat(look(2).ahead).isEqualTo(2)
        assertThat(look().ahead).isEqualTo(0)
    }

    @Test fun `also one who had finished before one's own was begun`() {
        look(2, 3)
        look(2)
        // Long after the bubble has gone.
        now += 20_000
        assertThat(look(2).names()).containsExactly("Ann")
        mine("m"); assertThat(look(2).ahead).isEqualTo(2)
        assertThat(look().ahead).isEqualTo(0)
        // Bob had nobody before him any more, so his is out.
        look(2, 3); look(3); look(3, 2)
        mine("m", seq = 5, total = 9); mine("n")
        assertThat(look(3, 2).ahead).isEqualTo(2)
        assertThat(look(2).ahead).isEqualTo(1)
    }

    @Test fun `somebody with two voices before one's own is one, and whoever leaves is nobody`() {
        look(2, 3); look(2); look(2, 3)
        mine("m"); assertThat(look(2, 3).ahead).isEqualTo(2)
        assertThat(look(2).ahead).isEqualTo(2)
        record = record.copy(people = people.map { if (it.number == 3) it.copy(state = PersonRecord.State.OUT) else it })
        assertThat(look(2).ahead).isEqualTo(1)
    }

    @Test fun `with the queue off nobody who has finished waits, also once it is on again`() {
        look(2, 3)
        record = record.copy(queue = false)
        look(2)
        record = record.copy(queue = true)
        mine("m"); assertThat(look(2).ahead).isEqualTo(1)
    }

    @Test fun `one's own knows whose bubbles it belongs under until they are gone`() {
        fun GroupTalk.over(id: String) = talkers.filter { id in it.goesBefore }.map { it.name }
        look(2)
        mine("m"); look(2)
        assertThat(look(2, 3).over("m")).containsExactly("Ann")
        mine("m", total = 9)
        // Hers is on its way, and is not to jump over this one when it comes.
        assertThat(look(3).over("m")).containsExactly("Ann")
        offered("a", 2, count = 20)
        assertThat(look(3).names()).containsExactly("Bob")
        assertThat(look(3).over("m")).isEmpty()
        mine("n"); assertThat(look(3).over("n")).containsExactly("Bob")
        // The first to finish is the first to be played.
        record = record.copy(queue = false)
        assertThat(look(3).over("n")).isEmpty()
    }

    @Test fun `with the first of them gone it is the next`() {
        look(2, 3)
        mine("m"); look(2, 3)
        assertThat(look(3).ahead).isEqualTo(1)
    }

    @Test fun `nobody waits with the queue off, nor with a video, nor for a host who is away`() {
        look(2)
        mine("film", kind = Kind.VIDEO); assertThat(look(2).ahead).isEqualTo(0)
        mine("m"); assertThat(look(2).ahead).isEqualTo(1)
        record = record.copy(queue = false)
        assertThat(look(2).ahead).isEqualTo(0)
        record = record.copy(queue = true)
        mine("n"); assertThat(look(2).ahead).isEqualTo(1)
        standing = Standing.HOST_AWAY
        assertThat(look().ahead).isEqualTo(0)
        // Back again, what waits here is not known to be behind anybody.
        standing = Standing.HERE
        assertThat(look(2).ahead).isEqualTo(0)
    }

    @Test fun `what was burned waits for nobody`() {
        look(2); mine("m"); assertThat(look(2).ahead).isEqualTo(1)
        notes = emptyList()
        assertThat(look(2).ahead).isEqualTo(0)
    }

    @Test fun `no name and no number of people in a log`() {
        val talk = look(2, 3)
        assertThat("$talk ${talk.talkers} ${HeardInGroup("g", "n", 2, "Ann", mine = false, byItself = true)}").doesNotContainMatch("Ann|Bob|[0-9]")
    }

    // ---- whole phones ----

    private val scope = CoroutineScope(Dispatchers.Default)
    @After fun done() = scope.cancel()
    private fun Somebody.screen(): () -> GroupTalk {
        val here = Notebooks(NoteBook(MemoryNotes()) { 0 }, engine.notes, book.records)
        val people = joined(book.records, engine.contacts, hall.now) { groupStates(book.records.value, engine.contacts.value, hall.now.value) }
        val talk = groupTalk(people, here.ofGroups, phone::elapsed).stateIn(scope, SharingStarted.Eagerly, emptyMap())
        return { talk.value[group] ?: GroupTalk() }
    }

    @Test fun `on every phone the one goes as the other comes`() = test {
        val all = together("Ann", "Bob")
        val (hub, a, b) = all
        val (host, ann, bob) = all.map { it.screen() }
        val one = a.begin().apply { say("one") }
        until { host().names() == listOf("Ann") && bob().names() == listOf("Ann") }
        val two = b.begin().apply { say("two") }
        until { host().names() == listOf("Ann", "Bob") && ann().names() == listOf("Bob") && bob().ahead == 1 }
        assertThat(ann().ahead).isEqualTo(0)
        two.end()
        delay(50)
        // It waits for Ann, and still does.
        assertThat(bob().ahead).isEqualTo(1)
        one.end()
        until { all.all { it.voices() == listOf("one", "two") } }
        until { host() == GroupTalk() && ann() == GroupTalk() && bob() == GroupTalk() }
    }

    @Test fun `whoever is said to have finished is so before their voice is here`() = test {
        val (hub, a, b) = together("Ann", "Bob")
        for (one in listOf(hub, b)) {
            val talk = a.begin().apply { say("word") }
            until { one.talking == listOf(2) }
            // Whenever there is one more, nobody is speaking any more.
            val before = one.voices().size
            talk.end()
            until { one.voices().size > before }
            assertThat(one.talking).isEmpty()
            until { hub.owed().isEmpty() && b.voices().size == before + 1 }
        }
    }

    @Test fun `a button only touched, and a line that goes`() = test {
        val (hub, a, b) = together("Ann", "Bob")
        val bob = b.screen()
        b.phone.ahead = 0
        a.begin().apply { say("x", 2) }.also { until { bob().names() == listOf("Ann") } }.end()
        until { bob().names() == listOf("Ann.") }
        until { bob() == GroupTalk() }
        a.begin().say("y")
        until { bob().names() == listOf("Ann") }
        hub.off()
        until { bob() == GroupTalk() }
    }
}
