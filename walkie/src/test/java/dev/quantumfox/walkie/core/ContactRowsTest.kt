package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test

/** Who is under Contacts and who under Groups, on the Contacts page. */
class ContactRowsTest {

    private fun person(id: String) = ContactState(Contact(id, id, Role.CALLER, "", null, ByteArray(0), met = true), LinkStatus.OFF, delayMs = null)
    private fun group(id: String, standing: Standing = Standing.HERE) = ContactState(
        Contact(id, id, Role.CALLER, "", null, ByteArray(0), met = true, group = id), LinkStatus.OFF, delayMs = null,
        group = GroupPart(GroupRecord(id, id, hosting = false, myNumber = 2), standing),
    )
    private val people = listOf(person("sam"), group("Hike"), person("Eve"), group("choir"), group("Över", Standing.ENDED))

    private fun rows(groups: Boolean, all: List<ContactState> = people, open: Boolean = true, finds: (String) -> Boolean = { true }) = contactRows(all, groups, open, { it.contact.name }, finds)
    private fun ContactRows.ids() = rows.map { it.contact.id }

    @Test fun `each is in one of the two lists, from A to Z whatever the size of the letters`() {
        assertThat(rows(groups = false).ids()).containsExactly("Eve", "sam").inOrder()
        assertThat(rows(groups = true).ids()).containsExactly("choir", "Hike", "Över").inOrder()
        assertThat(rows(groups = true).none).isNull()
    }

    @Test fun `only by the name that is looked for, and only in the list that is open`() {
        assertThat(rows(groups = true) { "hik" in it.lowercase() }.ids()).containsExactly("Hike")
        assertThat(rows(groups = false) { "hik" in it.lowercase() }.rows).isEmpty()
        assertThat(rows(groups = false) { "hik" in it.lowercase() }.none).isEqualTo(NoRows.BY_THAT_NAME)
    }

    @Test fun `why there is nobody`() {
        assertThat(rows(groups = false, listOf(group("Hike"))).none).isEqualTo(NoRows.AT_ALL)
        assertThat(rows(groups = true, listOf(person("sam"))).none).isEqualTo(NoRows.GROUPS)
        // Not that there are none while nobody knows.
        assertThat(rows(groups = true, listOf(person("sam")), open = false).none).isEqualTo(NoRows.UNKNOWN)
        assertThat(rows(groups = false, emptyList(), open = false).none).isEqualTo(NoRows.AT_ALL)
    }
}
