package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Test

/** What is shown of a group's messages, and when its host counts as away. */
@OptIn(ExperimentalCoroutinesApi::class)
class GroupConversationTest {

    private fun note(id: String, kind: Kind = Kind.VOICE, mine: Boolean = false, count: Int = 3, total: Int = 3, heard: Boolean = false, burned: Boolean = false) =
        Note(id, "g", mine, at = 1, quality = Quality.STANDARD, count = count, total = total, heard = heard, burned = burned, kind = kind)

    private fun shown(vararg notes: Note, speaking: Set<String> = emptySet()) = notes.toList().groupConversation(speaking::contains).map { it.id }

    @Test fun `every voice is in it, heard or not, and one's own`() {
        assertThat(shown(note("mine", mine = true), note("new"), note("heard", heard = true))).containsExactly("mine", "new", "heard").inOrder()
        // With a contact only the one that was missed.
        assertThat(listOf(note("mine", mine = true), note("new"), note("heard", heard = true)).conversation { false }.map { it.id }).containsExactly("new")
    }

    @Test fun `nothing that is still being spoken, has burned or cannot be shown yet`() {
        assertThat(shown(note("mine", mine = true, total = -1))).isEmpty()
        assertThat(shown(note("theirs", total = -1), speaking = setOf("theirs"))).isEmpty()
        assertThat(shown(note("cut off", total = -1))).containsExactly("cut off")
        assertThat(shown(note("burned", burned = true))).isEmpty()
        assertThat(shown(note("nothing", count = 0))).isEmpty()
        assertThat(shown(note("half a photo", Kind.PHOTO, count = 1))).isEmpty()
        assertThat(shown(note("half a file", Kind.FILE, count = 1), note("text", Kind.TEXT))).containsExactly("half a file", "text").inOrder()
    }

    @Test fun `what is not all here can go only where it goes for everybody`() {
        val half = note("half", Kind.FILE, count = 1)
        val member = GroupRecord("g", "Hiking", hosting = false, myNumber = 2)
        assertThat(member.canGo(listOf(note("whole"), half))).isFalse()
        assertThat(member.canGo(listOf(note("whole"), half.copy(mine = true)))).isTrue()
        assertThat(member.copy(state = GroupRecord.State.OUT).canGo(listOf(half.copy(mine = true)))).isFalse()
        assertThat(member.copy(hosting = true, myNumber = 1).canGo(listOf(half))).isTrue()
        assertThat((null as GroupRecord?).canGo(listOf(half))).isTrue()
        assertThat(member.canGo(emptyList())).isTrue()
    }

    private fun group(id: String, standing: Standing) = ContactState(
        Contact(id, "", Role.CALLER, "", null, ByteArray(0), met = true, group = id), LinkStatus.RETRYING, delayMs = null,
        group = GroupPart(GroupRecord(id, "", hosting = false), standing),
    )

    @Test fun `a host is away only after a while, and at once no longer`() = runTest {
        val people = MutableStateFlow(listOf(group("a", Standing.HOST_AWAY), group("b", Standing.HERE)))
        var away = emptySet<String>()
        val watching = launch { people.hostsAway(30_000) { currentTime }.collect { away = it } }
        advanceTimeBy(29_000); runCurrent()
        assertThat(away).isEmpty()
        // Another one goes meanwhile, and the first does not begin anew.
        people.value = listOf(group("a", Standing.HOST_AWAY), group("b", Standing.HOST_AWAY))
        advanceTimeBy(1_000); runCurrent()
        assertThat(away).containsExactly("a")
        advanceTimeBy(29_000); runCurrent()
        assertThat(away).containsExactly("a", "b")
        people.value = listOf(group("a", Standing.HERE), group("b", Standing.HOST_AWAY))
        runCurrent()
        assertThat(away).containsExactly("b")
        // Back for a moment: it counts from the start again.
        people.value = listOf(group("a", Standing.HOST_AWAY), group("b", Standing.HOST_AWAY))
        advanceTimeBy(29_000); runCurrent()
        assertThat(away).containsExactly("b")
        advanceTimeBy(1_000); runCurrent()
        assertThat(away).containsExactly("a", "b")
        // Gone altogether.
        people.value = emptyList()
        runCurrent()
        assertThat(away).isEmpty()
        watching.cancel()
    }
}
