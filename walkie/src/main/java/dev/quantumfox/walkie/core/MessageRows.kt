package dev.quantumfox.walkie.core

// Which rows there are in Messages, and in which order. What stands in one is up to the screen.

/** What can be chosen over them. What was typed, photos and files are under ALL, and in GROUPS those of groups. */
enum class Shown(val kinds: Set<Kind> = Kind.entries.toSet()) {
    ALL, VOICE(setOf(Kind.VOICE)), VIDEOS(setOf(Kind.VIDEO)),
    /** And whatever contacts have asked this phone's owner into, and who of a group asks to connect. */
    GROUPS;

    companion object {
        /** By its [name], as it was written down, maybe by another version. */
        fun of(name: String?): Shown = entries.firstOrNull { it.name == name } ?: ALL
    }
}

/** One of them: a person or a group, [who], with what there is of them that is [shown][Shown], or an [invite], or somebody who [asks][ask] to connect. */
class MessageRow private constructor(val id: String, val at: Long, val who: ContactState?, val notes: List<Note>, val invite: InviteHere?, val ask: AskHere? = null) {
    internal constructor(who: ContactState, notes: List<Note>) : this(who.contact.id, notes.lastOrNull()?.at ?: who.group?.let(::begun) ?: 0, who, notes, null)
    /** Never the [id] of a contact or a group. */
    internal constructor(invite: InviteHere) : this("invite ${invite.token}", invite.at, null, emptyList(), invite)
    internal constructor(ask: AskHere) : this("ask ${ask.id}", ask.at, null, emptyList(), null, ask)

    /** The red number counts it for itself, and not for messages in it: an [invite] or [ask] nobody has seen. */
    val counts: Boolean get() = invite?.counts ?: ask?.counts ?: false

    override fun toString() = "MessageRow" // never a name

    private companion object {
        /** Since when it is here. One that was wiped has lost even that, and is news until somebody has seen it. */
        fun begun(group: GroupPart): Long = if (group.standing == Standing.WIPED) Long.MAX_VALUE else group.record.me?.since ?: 0
    }
}

/** Why there may be nothing to be seen. */
enum class NoRows {
    /** There is, but not by the name that is looked for. */
    BY_THAT_NAME,
    AT_ALL, OF_THIS_KIND,
    /** Groups are open, and there are none, nor an invite into one. */
    GROUPS,
    /** They are not open, so nobody knows. */
    UNKNOWN,
}

/** [none] says why [rows] is empty, and is null if it is not. */
class MessageRows(val rows: List<MessageRow>, val none: NoRows?)

/**
 * Latest first. A person is there if there is something with them, and a group from the start, or nobody would find it again; with
 * only one kind [shown], both are there if they have something of it. An invite is at its place by when it came, and so is one of [asks]. [finds]: whether a name is one that is looked for.
 */
fun messageRows(
    people: List<ContactState>, invites: List<InviteHere>, notes: List<Note>, shown: Shown, groupsOpen: Boolean,
    speaking: (noteId: String) -> Boolean, finds: (ContactState) -> Boolean = { true }, findsInvite: (InviteHere) -> Boolean = { true },
    asks: List<AskHere> = emptyList(), findsAsk: (AskHere) -> Boolean = { true },
): MessageRows {
    val with = notes.groupBy { it.contactId }
    val everyKind = shown == Shown.ALL || shown == Shown.GROUPS
    val some = people.filter { shown != Shown.GROUPS || it.group != null }.mapNotNull { who ->
        val theirs = with[who.contact.id].orEmpty()
        val all = (if (who.group != null) theirs.groupConversation(speaking) else theirs.conversation(speaking)).filter { it.kind in shown.kinds }
        if (all.isEmpty() && (who.group == null || !everyKind)) null else MessageRow(who, all)
    }
    val asked = if (everyKind) invites else emptyList()
    val asking = if (everyKind) asks else emptyList()
    val found = some.filter { finds(it.who!!) } + asked.filter(findsInvite).map { MessageRow(it) } + asking.filter(findsAsk).map { MessageRow(it) }
    return MessageRows(found.sortedByDescending { it.at }, when {
        found.isNotEmpty() -> null
        some.isNotEmpty() || asked.isNotEmpty() || asking.isNotEmpty() -> NoRows.BY_THAT_NAME
        shown == Shown.ALL -> NoRows.AT_ALL
        shown == Shown.GROUPS -> if (groupsOpen) NoRows.GROUPS else NoRows.UNKNOWN
        else -> NoRows.OF_THIS_KIND
    })
}

// ---- asking contacts into a group ----

/** Those of [picked] who can be asked at this moment. Somebody may have been removed since, have been asked, or have come in. */
fun List<Askable>.ticked(picked: Set<String>): List<String> = filter { it.why == null && it.contactId in picked }.map { it.contactId }
