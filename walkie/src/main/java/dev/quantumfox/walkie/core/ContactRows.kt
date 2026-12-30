package dev.quantumfox.walkie.core

import java.text.Collator

/** Who is in one of the two lists on the Contacts page. [none] says why there is nobody, and is null if there is somebody. */
class ContactRows(val rows: List<ContactState>, val none: NoRows?)

/** Contacts, or with [groups] those and nobody else, from A to Z by their [nameOf]. [finds]: whether a name is one that is looked for. */
fun contactRows(people: List<ContactState>, groups: Boolean, groupsOpen: Boolean, nameOf: (ContactState) -> String, finds: (String) -> Boolean = { true }): ContactRows {
    val order = Collator.getInstance()
    val all = people.filter { (it.group != null) == groups }.map { it to nameOf(it) }
    val found = all.filter { finds(it.second) }.sortedWith { a, b -> order.compare(a.second, b.second) }.map { it.first }
    return ContactRows(found, when {
        found.isNotEmpty() -> null
        all.isNotEmpty() -> NoRows.BY_THAT_NAME
        !groups -> NoRows.AT_ALL
        else -> if (groupsOpen) NoRows.GROUPS else NoRows.UNKNOWN
    })
}
