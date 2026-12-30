package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Which rows there are in Messages, and who can be ticked in the list of those to ask into a group. */
class MessageRowsTest {

    private fun person(id: String) = ContactState(Contact(id, id, Role.CALLER, "", null, ByteArray(0), met = true), LinkStatus.OFF, delayMs = null)
    private fun group(id: String, standing: Standing = Standing.HERE, since: Long = 0) = ContactState(
        Contact(id, id, Role.CALLER, "", null, ByteArray(0), met = true, group = id), LinkStatus.OFF, delayMs = null,
        group = GroupPart(GroupRecord(id, id, hosting = false, people = if (since == 0L) emptyList() else listOf(PersonRecord(2, "Me", since = since)), myNumber = 2), standing),
    )
    private fun invite(token: String, at: Long, how: InviteHere.How = InviteHere.How.OPEN, from: String = "sam") = InviteHere(token, from, from, "Hiking", at, how, counts = true)
    private fun note(with: String, at: Long, kind: Kind = Kind.TEXT) =
        Note("$with$at", with, mine = false, at = at, quality = Quality.STANDARD, count = 1, total = 1, kind = kind)

    private fun rows(
        people: List<ContactState>, invites: List<InviteHere>, notes: List<Note>, shown: Shown = Shown.ALL, open: Boolean = true,
        finds: (ContactState) -> Boolean = { true }, findsInvite: (InviteHere) -> Boolean = { true },
    ) = messageRows(people, invites, notes, shown, open, { false }, finds, findsInvite)
    private fun MessageRows.ids() = rows.map { it.invite?.token ?: it.id }

    private val people = listOf(person("sam"), person("eve"), person("quiet"), group("hike", since = 30), group("choir", since = 5))
    private val notes = listOf(note("sam", 10), note("eve", 20, Kind.VOICE), note("choir", 40), note("sam", 50, Kind.VIDEO))

    @Test fun `all of them, latest first, and an invite at its place by when it came`() {
        assertThat(rows(people, listOf(invite("t1", 25), invite("t2", 60)), notes).ids()).containsExactly("t2", "sam", "choir", "hike", "t1", "eve").inOrder()
    }

    @Test fun `without groups and invites it is contacts alone`() {
        val alone = rows(people.take(3), emptyList(), notes.filter { it.contactId != "choir" })
        assertThat(alone.ids()).containsExactly("sam", "eve").inOrder()
        assertThat(alone.none).isNull()
        assertThat(rows(people.take(3), emptyList(), emptyList(), open = false).none).isEqualTo(NoRows.AT_ALL)
    }

    @Test fun `groups are those with nothing in them as well, and invites, and nobody else`() {
        assertThat(rows(people, listOf(invite("t1", 25)), notes, Shown.GROUPS).ids()).containsExactly("choir", "hike", "t1").inOrder()
    }

    @Test fun `a kind is that of people and groups, and never an invite`() {
        assertThat(rows(people, listOf(invite("t1", 25)), notes, Shown.VOICE).ids()).containsExactly("eve")
        assertThat(rows(people, listOf(invite("t1", 25)), notes + note("hike", 90, Kind.VIDEO), Shown.VIDEOS).ids()).containsExactly("hike", "sam").inOrder()
    }

    @Test fun `what a contact has typed or sent is under all`() {
        for (kind in listOf(Kind.TEXT, Kind.PHOTO, Kind.FILE)) {
            assertThat(rows(people, emptyList(), listOf(note("sam", 1, kind))).ids()).contains("sam")
            assertThat(Shown.entries.filter { "sam" in rows(people, emptyList(), listOf(note("sam", 1, kind)), it).ids() }).containsExactly(Shown.ALL)
        }
    }

    @Test fun `one that was wiped is at the top, for nobody knows when`() {
        assertThat(rows(people + group("gone", Standing.WIPED), listOf(invite("t1", 99)), notes).ids().first()).isEqualTo("gone")
    }

    @Test fun `why there is nothing`() {
        assertThat(rows(people.take(3), emptyList(), notes, Shown.GROUPS).none).isEqualTo(NoRows.GROUPS)
        // Not to be offered a new one while nobody knows which there are.
        assertThat(rows(people.take(3), emptyList(), notes, Shown.GROUPS, open = false).none).isEqualTo(NoRows.UNKNOWN)
        assertThat(rows(people, emptyList(), emptyList(), Shown.VOICE).none).isEqualTo(NoRows.OF_THIS_KIND)
        assertThat(rows(people, listOf(invite("t1", 1)), notes, finds = { false }, findsInvite = { false }).none).isEqualTo(NoRows.BY_THAT_NAME)
        assertThat(rows(emptyList(), listOf(invite("t1", 1)), emptyList()).none).isNull()
    }

    @Test fun `an invite is found by itself`() {
        assertThat(rows(people, listOf(invite("t1", 1), invite("t2", 2, from = "eve")), notes, finds = { false }, findsInvite = { it.from == "eve" }).ids()).containsExactly("t2")
    }

    @Test fun `two invites of one contact are two rows, and none has the id of a person`() {
        val rows = rows(people, listOf(invite("sam", 1), invite("eve", 1)), notes).rows
        assertThat(rows.map { it.id }.toSet()).hasSize(rows.size)
    }

    @Test fun `what was chosen by another version leads to all of them`() {
        assertThat(Shown.entries.map { Shown.of(it.name) }).containsExactlyElementsIn(Shown.entries).inOrder()
        for (odd in listOf(null, "", "CHATS", "groups")) assertThat(Shown.of(odd)).isEqualTo(Shown.ALL)
    }

    @Test fun `only who can be asked is ticked`() {
        val all = listOf(Askable("a", "Al", null), Askable("b", "Bo", Askable.Why.ASKED), Askable("c", "Cy", Askable.Why.IN), Askable("d", "Di", null))
        // "e" has been removed since.
        assertThat(all.ticked(setOf("a", "b", "c", "e"))).containsExactly("a")
        assertThat(all.ticked(emptySet())).isEmpty()
    }

    @Test fun `which questions about an invite still stand`() {
        fun into(state: InviteIn.State) = GroupRecords(invitesIn = listOf(InviteIn("t", "sam", "Hiking", 1, state)))
        fun out(state: InviteOut.State) = GroupRecords(invitesOut = listOf(InviteOut("t", "g", "sam", state)))
        assertThat(InviteIn.State.entries.filter { into(it).canJoin("t") }).containsExactly(InviteIn.State.HERE)
        assertThat(InviteOut.State.entries.filter { out(it).canTakeBack("t") }).containsExactly(InviteOut.State.UNSENT, InviteOut.State.WAITING, InviteOut.State.LETTING_IN)
        assertThat(GroupRecords().canJoin("t") || GroupRecords().canTakeBack("t")).isFalse()
    }
}
