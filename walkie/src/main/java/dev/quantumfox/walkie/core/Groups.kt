package dev.quantumfox.walkie.core

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

/**
 * Somebody in a group. On the host's phone those who are OUT stay written down, so that no number is
 * ever given twice. Elsewhere it is what the host said last.
 */
data class PersonRecord(
    val number: Int,
    val name: String,
    val incognito: Boolean = false,
    val host: Boolean = false,
    val state: State = State.IN,
    val since: Long = 0,
    /** On the host's phone: the place of the last message that did not wait for them, 0 if all have. */
    val missed: Long = 0,
    /** What this version does not know, to be written back; see [but]. */
    val more: String = "",
) {
    /** COMING: has been given a way in, and has not been heard from. Holds a place, and nobody else is told. */
    enum class State { COMING, IN, OUT }

    override fun toString() = "PersonRecord($state)" // never a name

    fun toJson(): JSONObject = with(more).put("number", number).put("name", name).put("incognito", incognito).put("state", state.name).put("since", since)
        .apply { if (host) put("host", true); if (missed != 0L) put("missed", missed) }

    companion object {
        private val KNOWN = setOf("number", "name", "incognito", "state", "since", "host", "missed")
        fun fromJson(o: JSONObject) = PersonRecord(
            o.getInt("number"), o.getString("name"), o.optBoolean("incognito"), o.optBoolean("host"),
            State.valueOf(o.getString("state")), o.optLong("since"), o.optLong("missed"), o.but(KNOWN),
        )
    }
}

/** One group, as its host or as one of the others. There its id is that of the link to the host. */
data class GroupRecord(
    val id: String,
    /** Empty until the host has said it, where there was only a link to go by. */
    val name: String,
    val hosting: Boolean,
    /** The host's: where all of the group call. Made when the first of them is let in. */
    val address: String = "",
    val onionKey: String = "",
    /** 0 until the host has said it. The host is 1. */
    val myNumber: Int = 0,
    val incognito: Boolean = false,
    val mayAsk: Boolean = true,
    val queue: Boolean = true,
    val muted: Boolean = false,
    val state: State = State.IN,
    val nextNumber: Int = 1,
    /** This phone's owner is one of them, on every phone. */
    val people: List<PersonRecord> = emptyList(),
    /** Where one has joined: a mark of the way in, to know it again. The link's own key changes when it is used. */
    val cameBy: String = "",
    /** Where one has joined: up to this place some messages did not wait for this phone. 0: none was missed. */
    val missed: Long = 0,
    /** Where one has joined: those who were here incognito and have gone. What they said is still here, and so is what it says beside their name. */
    val masked: Set<Int> = emptySet(),
    /** Where one has joined and waits to be let in, incognito: since when the way in is said to be worth nothing. 0: it is not, or a line came up since. */
    val refusedAt: Long = 0,
    /** How this phone's owner wants to sound there. What goes out is [goesOutAs]. */
    val quality: Quality = Quality.STANDARD,
    val more: String = "",
) {
    /** WIPED, by its host: its messages are to go, or have gone, and all that is left is a line that says so. */
    enum class State { IN, OUT, ENDED, WIPED }

    val me: PersonRecord? get() = person(myNumber)
    /** Joined, and the host has yet to be reached. */
    val waiting: Boolean get() = !hosting && state == State.IN && me?.state == PersonRecord.State.COMING
    /** Those whom everybody may see. */
    val present: List<PersonRecord> get() = people.filter { it.state == PersonRecord.State.IN }
    fun person(number: Int) = people.firstOrNull { it.number == number }
    /** Of somebody who is or was in it. */
    fun isIncognito(number: Int): Boolean = person(number)?.incognito ?: (number in masked)

    /** Incognito always the same: a choice of one's own could tell who one is. And no phone could carry HD from its host to so many. */
    val goesOutAs: Quality get() = if (incognito) Quality.STANDARD else if (quality == Quality.HD && present.size > MOST_HD) Quality.HIGH else quality

    override fun toString() = "GroupRecord($state, hosting=$hosting)" // never a name, an address or a key

    fun toJson(): JSONObject = with(more).put("id", id).put("name", name).put("hosting", hosting).put("address", address).put("onionKey", onionKey)
        .put("myNumber", myNumber).put("incognito", incognito).put("mayAsk", mayAsk).put("queue", queue).put("muted", muted)
        .put("state", state.name).put("nextNumber", nextNumber).put("people", JSONArray(people.map { it.toJson() })).put("cameBy", cameBy)
        .apply { if (missed != 0L) put("missed", missed); if (masked.isNotEmpty()) put("masked", JSONArray(masked.sorted())); if (refusedAt != 0L) put("refusedAt", refusedAt); if (quality != Quality.STANDARD) put("quality", quality.code.toInt()) }

    companion object {
        /** With this phone's owner. */
        const val MOST_HD = 6
        private val KNOWN = setOf("id", "name", "hosting", "address", "onionKey", "myNumber", "incognito", "mayAsk", "queue", "muted", "state", "nextNumber", "people", "cameBy", "missed", "masked", "refusedAt", "quality")
        fun fromJson(o: JSONObject) = GroupRecord(
            o.getString("id"), o.getString("name"), o.getBoolean("hosting"), o.optString("address"), o.optString("onionKey"),
            o.getInt("myNumber"), o.optBoolean("incognito"), o.optBoolean("mayAsk", true), o.optBoolean("queue", true), o.optBoolean("muted"),
            State.valueOf(o.getString("state")), o.getInt("nextNumber"), o.all("people", PersonRecord::fromJson), o.optString("cameBy"), o.optLong("missed"),
            o.optJSONArray("masked")?.let { all -> (0 until all.length()).mapTo(HashSet()) { all.getInt(it) } }.orEmpty(), o.optLong("refusedAt"),
            Quality.of(o.optInt("quality").toByte()) ?: Quality.STANDARD, o.but(KNOWN),
        )
    }
}

/** The host has asked a contact into a group. */
data class InviteOut(
    val token: String,
    val group: String,
    val contactId: String,
    val state: State = State.UNSENT,
    /** While LETTING_IN: the way in they were given. Not kept after that, for nobody has to know who came by which invite. */
    val linkId: String = "",
    /** Once DONE: who they are in the group, so that nobody is asked twice. 0 for whoever is incognito there: then nothing here says whose it was, and it goes at the next [GroupBook.clear]. */
    val number: Int = 0,
    val more: String = "",
) {
    /** UNSENT: they have not said that they have it. TAKEN_BACK: they have not said that they know. */
    enum class State { UNSENT, WAITING, LETTING_IN, DECLINED, DONE, TAKEN_BACK }

    override fun toString() = "InviteOut($state)"

    fun toJson(): JSONObject = with(more).put("token", token).put("groupId", group).put("contactId", contactId).put("state", state.name).put("linkId", linkId)
        .apply { if (number != 0) put("number", number) }

    companion object {
        private val KNOWN = setOf("token", "groupId", "contactId", "state", "linkId", "number")
        fun fromJson(o: JSONObject) =
            InviteOut(o.getString("token"), o.getString("groupId"), o.getString("contactId"), State.valueOf(o.getString("state")), o.optString("linkId"), o.optInt("number"), o.but(KNOWN))
    }
}

/** A contact has asked this phone's owner into theirs. */
data class InviteIn(
    val token: String,
    val contactId: String,
    val groupName: String,
    val at: Long,
    val state: State = State.HERE,
    /** What was chosen when joining. */
    val name: String = "",
    val incognito: Boolean = false,
    /** The way in, once it has come. */
    val linkId: String = "",
    /** What has come of it last. */
    val news: News = News.NONE,
    /** Its row has been before somebody's eyes since there was something new in it. */
    val seen: Boolean = false,
    /**
     * The way in that was given, where this phone is in that very group already and incognito, as [Invite.encodeForGroup] and with the time at which
     * somebody new would give it up. Nobody joins by it. It is only tried, so that whoever asked in hears just what they would from somebody new: see [GroupInvites].
     */
    val way: String = "",
    /** With [way]: it is a good one, and used up. Without: there was no place. In both cases somebody new would say nothing more. */
    val good: Boolean = false,
    /** Once ALREADY_INCOGNITO: the group here that it is about. */
    val there: String = "",
    val more: String = "",
) {
    /**
     * DECLINED: and the host has yet to say that they know. It is no longer shown. OVER: Join was pressed and nothing comes of it,
     * for the reason in [news], and it is shown until somebody puts it away.
     */
    enum class State { HERE, JOINING, DECLINED, OVER }

    enum class News {
        NONE,
        /** Join was pressed, and the group had no place, or this phone was in too many. It can be pressed again. */
        FULL, TOO_MANY,
        /** The way in that was given could not be used in time. Another is being asked for. */
        LAPSED,
        /** The host's phone no longer knows of it, or the host has taken it back, or ended the group. */
        CLOSED, TAKEN_BACK,
        /** This phone is in that group by another way. The host is told so, and not that anybody declined. */
        ALREADY_IN,
        /**
         * The same, but incognito, so nobody is told. Whoever asked in need not be the host: any of the group knows its address, and
         * could find out in this way which of their contacts is in there. If it is put away the answer is no, as from anybody.
         */
        ALREADY_INCOGNITO,
    }

    /** Join was pressed, and this phone is in there incognito. Only its owner is told. */
    internal val hidden: Boolean get() = state == State.OVER && news == News.ALREADY_INCOGNITO

    override fun toString() = "InviteIn($state)"

    fun toJson(): JSONObject = with(more).put("token", token).put("contactId", contactId).put("groupName", groupName).put("at", at)
        .put("state", state.name).put("name", name).put("incognito", incognito).put("linkId", linkId)
        .apply { if (news != News.NONE) put("news", news.name); if (seen) put("seen", true); if (way.isNotEmpty()) put("way", way); if (good) put("good", true); if (there.isNotEmpty()) put("there", there) }

    companion object {
        private val KNOWN = setOf("token", "contactId", "groupName", "at", "state", "name", "incognito", "linkId", "news", "seen", "way", "good", "there")
        fun fromJson(o: JSONObject) = InviteIn(
            o.getString("token"), o.getString("contactId"), o.getString("groupName"), o.optLong("at"), State.valueOf(o.getString("state")),
            o.optString("name"), o.optBoolean("incognito"), o.optString("linkId"),
            o.optString("news").ifEmpty { null }?.let(News::valueOf) ?: News.NONE, o.optBoolean("seen"), o.optString("way"), o.optBoolean("good"), o.optString("there"), o.but(KNOWN),
        )
    }
}

/** One person of a group asks another to become contacts. It is on three phones: theirs, and the host's in between. */
class AskRecord(
    /** What this phone knows it by. It is what is said on the line, [wire], with the group behind it if a question in another group had that already. */
    val id: String,
    val group: String,
    val from: Int,
    val to: Int,
    val state: State = State.TO_ASK,
    val at: Long = 0,
    /** On the phone of whoever asks, until it is answered. */
    val privateKeys: ByteArray? = null,
    /** What the question carries, for it is said again until it has arrived. */
    val publicKeys: ByteArray? = null,
    /** Sealed once, and sent again as it is. */
    val sealedAnswer: ByteArray? = null,
    /** On the phone of whoever has allowed it: the contact made for it. */
    val contactId: String = "",
    val more: String = "",
    /** On the phones of the two: what the other is called in the group. They may be gone from there by the time it is needed. */
    val name: String = "",
    /** On the phone of whoever is asked: its row has been before somebody's eyes. */
    val seen: Boolean = false,
    /** There is a contact by it. On the phone of whoever has allowed it: and the two have met. From then on it is not written here which contact that is. */
    val met: Boolean = false,
    /** On the phone of whoever has allowed it: the answer has been sent, and may have arrived. */
    val said: Boolean = false,
) {
    /**
     * TO_ASK, TO_ALLOW, TO_REFUSE: the next phone has yet to say that it has this. ASKED: it has, and
     * no answer has come. On the phone of whoever is asked it is ASKED from the start, and waits for its owner.
     * DONE: over, and kept without its keys so that nobody is asked every day.
     * On the host's phone TO_REFUSE stays until it lapses: it holds its place among the open ones for as long as one that nobody
     * answers, or whoever asked could tell.
     *
     * ALLOWING: allowed, and the contact has yet to be made, which needs a network. NOT_POSSIBLE, on the host's phone: nothing can come of it any
     * more, and whoever was asked has yet to say that they know. CLOSED, on the phone of whoever asked: it is not open any more, and an answer that was on its
     * way before that can still be read.
     */
    enum class State { TO_ASK, ASKED, TO_ALLOW, TO_REFUSE, DONE, ALLOWING, NOT_POSSIBLE, CLOSED }

    /** By this the other phones know it. They choose it, so it says nothing without the group: whoever is in two with this phone could find out by it that both are one person. */
    internal val wire get() = id.substringBefore(' ')
    /** For [Contact.ask]. */
    internal val mark get() = markOf(group, wire)

    /** As far as whoever asked can know nobody has answered. */
    internal val open get() = state == State.TO_ASK || state == State.ASKED || state == State.TO_REFUSE

    internal fun now(
        state: State, sealedAnswer: ByteArray? = this.sealedAnswer, contactId: String = this.contactId, at: Long = this.at, seen: Boolean = this.seen, met: Boolean = this.met,
    ) = (state == State.DONE || state == State.TO_REFUSE || state == State.NOT_POSSIBLE).let { over ->
        AskRecord(id, group, from, to, state, at, privateKeys.takeIf { !over }, publicKeys.takeIf { !over }, sealedAnswer.takeIf { !over }, contactId, more, name, seen, met, said)
    }

    override fun equals(other: Any?) = other is AskRecord && toJson().toString() == other.toJson().toString()
    override fun hashCode() = id.hashCode()
    override fun toString() = "AskRecord($state)"

    fun toJson(): JSONObject = with(more).put("id", id).put("groupId", group).put("from", from).put("to", to).put("state", state.name).put("at", at)
        .putOpt("privateKeys", privateKeys?.let(::encode)).putOpt("publicKeys", publicKeys?.let(::encode)).putOpt("sealedAnswer", sealedAnswer?.let(::encode))
        .put("contactId", contactId)
        .apply { if (name.isNotEmpty()) put("name", name); if (seen) put("seen", true); if (met) put("met", true); if (said) put("said", true) }

    companion object {
        private val KNOWN = setOf("id", "groupId", "from", "to", "state", "at", "privateKeys", "publicKeys", "sealedAnswer", "contactId", "name", "seen", "met", "said")
        internal fun markOf(group: String, wire: String) = "$wire $group"
        private fun encode(b: ByteArray) = Base64.getEncoder().encodeToString(b)
        private fun bytes(o: JSONObject, name: String) = o.optString(name).ifEmpty { null }?.let { Base64.getDecoder().decode(it) }
        fun fromJson(o: JSONObject) = AskRecord(
            o.getString("id"), o.getString("groupId"), o.getInt("from"), o.getInt("to"), State.valueOf(o.getString("state")), o.getLong("at"),
            bytes(o, "privateKeys"), bytes(o, "publicKeys"), bytes(o, "sealedAnswer"), o.optString("contactId"), o.but(KNOWN), o.optString("name"), o.optBoolean("seen"), o.optBoolean("met"), o.optBoolean("said"),
        )
    }
}

/** All there is about groups, written down together, so that a person and their link are never apart. */
data class GroupRecords(
    /** The owner's name in groups where they are not incognito. */
    val me: String = "",
    val groups: List<GroupRecord> = emptyList(),
    /** One for each person on the host's phone, and one to the host on theirs. */
    val links: List<Contact> = emptyList(),
    val invitesOut: List<InviteOut> = emptyList(),
    val invitesIn: List<InviteIn> = emptyList(),
    val asks: List<AskRecord> = emptyList(),
    /** Groups that are no longer written down, and whose messages have yet to be deleted. */
    val leftOver: List<String> = emptyList(),
    val more: String = "",
) {
    fun group(id: String) = groups.firstOrNull { it.id == id }
    fun link(id: String) = links.firstOrNull { it.id == id }
    /** Whether the host of a joined group is called there. */
    fun calls(address: String) = links.any { it.role == Role.CALLER && it.address == address }
    /** By which [number] of [group] is reached, if they are still in it. */
    fun linkOf(group: String, number: Int) = links.firstOrNull { it.group == group && it.number == number && it.parting == Parting.NONE }
    /** The group of which [way] is another way in, if this phone is in it: that would be a second person there. Nobody can tell it from having been removed without having heard so. */
    fun inBy(way: Invite) = allBy(way).firstOrNull()
    internal fun allBy(way: Invite) = groups.filter { g -> !g.hosting && g.state == GroupRecord.State.IN && link(g.id)?.let { it.parting == Parting.NONE && it.address == way.address } == true }
    /** Whether this phone has come in by this very [way], or tried to, incognito, and not for the invite that has [linkId]. It can be over since. */
    internal fun usedIncognito(way: Invite, linkId: String) = groups.any { !it.hosting && it.incognito && it.cameBy == mark(way) && it.id != linkId }
    /**
     * Where one has joined incognito, and been through the door: the host may have them in the group by now, and nobody there could tell
     * who of them it is. So that way in is not given up by the clock alone, and they get in by it however late. See [GroupBook.overdue].
     */
    internal fun holds(link: Contact) = link.met && link.role == Role.CALLER && group(link.group).let { it?.incognito == true && it.waiting }
    /** Whether Join can be pressed for [invite]: also if it was [InviteIn.hidden], and this phone is not in that group any more. */
    internal fun isOpen(invite: InviteIn) = invite.state == InviteIn.State.HERE || invite.hidden && groups.none {
        !it.hosting && it.state == GroupRecord.State.IN && if (invite.there.isEmpty()) it.incognito else it.id == invite.there
    }
    /** Whether that contact came into [groupId] by an invite and is still in it. Nobody knows it of whoever is incognito there, or came by a one-time link. */
    internal fun isIn(groupId: String, contactId: String) =
        invitesOut.any { it.group == groupId && it.contactId == contactId && it.state == InviteOut.State.DONE && group(groupId)?.person(it.number)?.state == PersonRecord.State.IN }
    /**
     * Whether [ask] waits for the same question the other way round, which was here first. Both want it then, and the one is enough: whoever gets it has asked
     * themselves, and allows it at once.
     */
    internal fun held(ask: AskRecord): Boolean = asks.takeWhile { it.id != ask.id }.any {
        it.group == ask.group && it.from == ask.to && it.to == ask.from && (it.state == AskRecord.State.TO_ASK || it.state == AskRecord.State.ASKED)
    }
    /** Whose messages have to go; also after an app that ended halfway, for it does no harm twice. */
    val toWipe: List<String> get() = groups.filter { it.state == GroupRecord.State.WIPED }.map { it.id } + leftOver

    override fun toString() = "GroupRecords" // nor how many

    fun toText(): String = with(more).put("v", VERSION).put("me", me).put("groups", JSONArray(groups.map { it.toJson() }))
        .put("links", JSONArray(links.map { it.toJson() })).put("invitesOut", JSONArray(invitesOut.map { it.toJson() }))
        .put("invitesIn", JSONArray(invitesIn.map { it.toJson() })).put("asks", JSONArray(asks.map { it.toJson() }))
        .apply { if (leftOver.isNotEmpty()) put("leftOver", JSONArray(leftOver)) }.toString()

    companion object {
        /**
         * To be raised for anything that an earlier version must not touch: a new state, or a new field
         * of a link. Other new fields it keeps without knowing them.
         */
        const val VERSION = 1
        private val KNOWN = setOf("v", "me", "groups", "links", "invitesOut", "invitesIn", "asks", "leftOver")

        /**
         * Throws [LaterVersionException] if this cannot be made sense of. It was sealed by this app, so
         * it is not damaged, and another version may well know what it says.
         */
        fun fromText(text: String): GroupRecords = try {
            val o = JSONObject(text)
            if (o.getInt("v") > VERSION) throw LaterVersionException("Of a later version")
            GroupRecords(
                o.optString("me"), o.all("groups", GroupRecord::fromJson), o.all("links", Contact::fromJson), o.all("invitesOut", InviteOut::fromJson),
                o.all("invitesIn", InviteIn::fromJson), o.all("asks", AskRecord::fromJson),
                o.optJSONArray("leftOver")?.let { a -> List(a.length(), a::getString) }.orEmpty(), o.but(KNOWN),
            )
        } catch (e: LaterVersionException) { throw e } catch (e: Exception) { throw LaterVersionException(e.javaClass.simpleName) }
    }
}

/** For [GroupRecord.cameBy]. */
private fun mark(way: Invite) = MessageDigest.getInstance("SHA-256").digest(way.secret).copyOf(8).joinToString("") { "%02x".format(it) }

/** What a later version has written and this one does not know, as text. It is kept and written back. */
private fun JSONObject.but(known: Set<String>): String {
    val rest = JSONObject()
    for (name in keys()) if (name !in known) rest.put(name, get(name))
    return if (rest.length() == 0) "" else rest.toString()
}
private fun with(more: String) = if (more.isEmpty()) JSONObject() else JSONObject(more)
private fun <T> JSONObject.all(name: String, one: (JSONObject) -> T): List<T> = getJSONArray(name).let { a -> List(a.length()) { one(a.getJSONObject(it)) } }

// ---- on the disk ----

/** The groups were written by another version of the app. They are left as they are, and the screen says so. */
class LaterVersionException(why: String) : IOException(why)

/** Certainly never to be opened again. */
class DamagedException(why: String) : IOException(why)

/** Where groups are kept between runs. */
interface GroupStore {
    /** Throws when they cannot be opened just now, though they may be fine: ask again later. [LaterVersionException]: not by this version. */
    fun load(): GroupRecords
    /** Throws, whatever the reason, when they were not kept. */
    fun save(records: GroupRecords)
}

/** The one file, opened and sealed by the phone. */
interface GroupDisk {
    /** Null if there is none. [DamagedException] only when that is certain; any other error may pass. */
    fun read(): ByteArray?
    /** Out of the way, but not deleted. Throws if it is still there. */
    fun setAside()
    /** All of it or none, and read back. Throws if it is not there afterwards. */
    fun write(bytes: ByteArray)
}

/** Decides what becomes of the file. Nothing is ever written over one that has not been read. */
class GroupFile(private val disk: GroupDisk) : GroupStore {
    private var read = false

    @Synchronized override fun load(): GroupRecords {
        read = false
        val bytes = try { disk.read() } catch (_: DamagedException) { disk.setAside(); null }
        val records = if (bytes == null) GroupRecords() else GroupRecords.fromText(String(bytes, Charsets.UTF_8))
        read = true
        return records
    }

    @Synchronized override fun save(records: GroupRecords) {
        if (!read) throw IOException("Not opened")
        disk.write(records.toText().toByteArray(Charsets.UTF_8))
    }
}

/** Why something about a group was not done. Then nothing has happened. */
enum class GroupProblem {
    /** The groups have not opened for a good while. That may pass. */
    SHUT,
    /** They were written by a later version of the app, and are left as they are. */
    LATER,
    /** This phone is full. Also when a group is to end and something that was said cannot be given its place. */
    NOT_SAVED,
    /** Nothing is left of the name. */
    NO_NAME,
    /** Nor of the one that its owner is to have in groups. */
    NO_OWN_NAME,
    /** This phone hosts, or has joined, as many as it can carry: [GroupBook.MOST_HOSTED], [GroupBook.MOST_JOINED]. */
    TOO_MANY,
    /** The way in is older than a day. */
    EXPIRED,
    /** It leads into a group of this phone's own. */
    OWN,
    /** By this very link this phone is in the group, or waiting to be. */
    ALREADY_IN,
    /** This very link was used here, and that is over. */
    ALREADY_USED,
    /** It is a contact's, and leads into no group. */
    OF_CONTACT,
    /** [GroupBook.MOST_PEOPLE], with the host and with every way in that is still open. */
    FULL,
    /** The first way into a group needs one, for its address. */
    NO_NETWORK,
    /** It makes no sense any more: the group is over or gone, they are not in it, or the way in has been used. */
    OVER,
    /** The group still goes on, so it cannot be taken away: leave or end it first. */
    GOES_ON,
}

// ---- in memory ----

/**
 * The groups on this phone, who is in them, and who has been asked in.
 *
 * Every change is saved before anybody can see it here, and one that could not be saved throws
 * [NotSavedException] and has not happened. So what this answers may be told to another phone.
 * It knows nothing about connections or notes. Names are taken as they are given.
 */
class GroupBook(private val store: GroupStore, private val wallMs: () -> Long) {
    private val random = SecureRandom()
    private val _records = MutableStateFlow(GroupRecords())
    val records: StateFlow<GroupRecords> = _records.asStateFlow()
    private val now get() = _records.value

    /** Until then every change is refused. */
    var opened = false
        @Synchronized get
        private set
    /** They are there, and another version of the app is needed to open them. */
    var later = false
        @Synchronized get
        private set

    /** The links [links] has handed out, and those that are gone, which it may still have. */
    private val given = HashSet<String>()
    private val gone = HashSet<String>()

    /** Throws as [GroupStore.load] does, and can then be called again. */
    @Synchronized fun load() {
        if (opened) return
        try { _records.value = store.load() } catch (e: LaterVersionException) { later = true; throw e }
        later = false
        opened = true
    }

    private fun keep(next: GroupRecords) {
        if (!opened) throw NotSavedException()
        // An address nobody calls any more, and its key, are of no use.
        val tidied = next.copy(groups = next.groups.map { g ->
            if (g.state != GroupRecord.State.IN && g.onionKey.isNotEmpty() && next.links.none { it.group == g.id }) g.copy(address = "", onionKey = "") else g
            // Nor is a word for somebody to whom there is no line.
        }, asks = next.asks.filter { ask -> ask.state != AskRecord.State.NOT_POSSIBLE || next.links.any { it.group == ask.group && it.number == ask.to } })
        if (tidied == now) return
        try { store.save(tidied) } catch (e: Exception) { throw NotSavedException().apply { initCause(e) } }
        now.links.forEach { was -> if (tidied.link(was.id) == null) gone += was.id }
        _records.value = tidied
    }

    private fun GroupRecords.with(group: GroupRecord) = copy(groups = groups.map { if (it.id == group.id) group else it })

    /**
     * Without this link, and without what cannot be without it: on the host's phone whoever it was to
     * is out, or was never in, and on theirs so is this phone's owner.
     */
    private fun GroupRecords.without(linkId: String): GroupRecords {
        val link = link(linkId) ?: return this
        val rest = copy(
            links = links.filter { it.id != linkId },
            invitesOut = invitesOut.map { if (it.linkId == linkId) it.copy(state = InviteOut.State.WAITING, linkId = "") else it },
            invitesIn = invitesIn.map { if (it.linkId == linkId) it.copy(linkId = "", news = InviteIn.News.LAPSED) else it },
        )
        // Forgotten already, but for what was burned there and could only be told on this link.
        val group = group(link.group) ?: return if (rest.links.any { it.group == link.group }) rest else rest.forgotten(link.group)
        return when {
            group.hosting -> rest.with(group.out(link.number)).withoutAsks(group.id, link.number)
            // What was said to it while it waited was heard by nobody, and nobody could see it here either.
            group.waiting -> rest.forgotten(group.id)
            group.state == GroupRecord.State.IN -> rest.with(group.copy(state = GroupRecord.State.OUT)).withoutAsks(group.id)
            else -> rest
        }
    }

    /** Nothing says any more that it was there, and its messages go. */
    private fun GroupRecords.forgotten(groupId: String) = copy(groups = groups.filter { it.id != groupId }, leftOver = (leftOver + groupId).distinct())

    private fun GroupRecord.out(number: Int) = copy(people = people.mapNotNull {
        when {
            it.number != number -> it
            it.state == PersonRecord.State.COMING -> null
            else -> it.copy(state = PersonRecord.State.OUT)
        }
    })

    /**
     * Those of [number], or all, are over. Not an answer on its way to somebody who is still there; and where it cannot reach them any more, whoever gave it is to hear so.
     * What this phone has given somebody, or may have, holds until it runs out: they can call it without the group.
     */
    private fun GroupRecords.withoutAsks(group: String, number: Int? = null) = copy(asks = asks.mapNotNull {
        when {
            it.group != group || number != null && it.from != number && it.to != number -> it
            it.contactId.isNotEmpty() -> it.takeIf { _ -> it.state == AskRecord.State.DONE || it.said }
            it.state == AskRecord.State.TO_ALLOW -> if (it.to == number) it else it.now(AskRecord.State.NOT_POSSIBLE, at = wallMs())
            // Whoever gave the answer may not have heard yet that it has arrived.
            it.state == AskRecord.State.DONE && number != null -> it
            else -> it.takeIf { _ -> it.state == AskRecord.State.NOT_POSSIBLE }
        }
    })

    private fun hosted(id: String) = now.group(id)?.takeIf { it.hosting && it.state == GroupRecord.State.IN }
    private fun joined(id: String) = now.group(id)?.takeIf { !it.hosting && it.state == GroupRecord.State.IN }
    private fun hosts(r: GroupRecords) = r.groups.count { it.hosting && it.state == GroupRecord.State.IN }
    private fun joins(r: GroupRecords) = r.groups.count { !it.hosting && it.state == GroupRecord.State.IN }
    private fun hex(bytes: Int) = secret(bytes).joinToString("") { "%02x".format(it) }
    private fun secret(bytes: Int) = ByteArray(bytes).also(random::nextBytes)

    // ---- both ----

    @Synchronized fun mute(groupId: String, yes: Boolean) { now.group(groupId)?.let { keep(now.with(it.copy(muted = yes))) } }

    @Synchronized fun quality(groupId: String, quality: Quality) { now.group(groupId)?.let { keep(now.with(it.copy(quality = quality))) } }

    /** The owner's name in the next group. Where they are already, they stay who they are. */
    @Synchronized fun callMe(name: String) = keep(now.copy(me = name))

    /**
     * Its messages are to go. First this, then the messages, and only then [linkGone] or [dismiss]: if the app
     * ends in between, [GroupRecords.toWipe] still says so. The link stays that long, only for the host to be told, who
     * asks again on the next line. False on the phone of a host who has not ended it.
     */
    @Synchronized fun wipe(groupId: String): Boolean {
        val group = now.group(groupId) ?: return true
        if (hosted(groupId) != null) return false
        keep(now.with(group.copy(state = GroupRecord.State.WIPED, people = emptyList())).withoutAsks(groupId).copy(
            links = now.links.map { if (it.id == groupId && it.parting == Parting.NONE) it.copy(parting = Parting.REMOVED, partingAt = wallMs()) else it },
            invitesIn = now.invitesIn.filter { it.linkId != groupId },
        ))
        return true
    }

    /** The line that is left of a wiped group. Those who have yet to be told still are. */
    @Synchronized fun dismiss(groupId: String): Boolean = if (now.group(groupId).let { it != null && it.state != GroupRecord.State.WIPED }) false else forget(groupId)

    /** One that is over goes from this phone, with its messages: then those, and [wiped]. Who has yet to be told still is. False while it is not over. */
    @Synchronized fun forget(groupId: String): Boolean {
        val group = now.group(groupId) ?: return true
        if (group.state == GroupRecord.State.IN) return false
        keep(now.copy(links = now.links.filter { it.group != groupId || it.parting != Parting.NONE }).forgotten(groupId))
        return true
    }

    /** The messages of these are gone. */
    @Synchronized fun wiped(ids: Collection<String>) = keep(now.copy(leftOver = now.leftOver - ids.toSet()))

    /** They have been told all there was to tell, or are gone themselves. */
    @Synchronized fun linkGone(linkId: String) = keep(now.without(linkId))

    /**
     * A contact has been removed. What was open between the two goes with them, also a way in they have not
     * used. Whoever is in a group stays in it. If it was one that somebody of a group was to have, and has not come to, that is as if it had been declined.
     */
    @Synchronized fun contactGone(contactId: String) {
        var next = now
        now.invitesOut.filter { it.contactId == contactId && it.state == InviteOut.State.LETTING_IN }.forEach { next = next.withoutWayIn(it) }
        // Whoever has been there may be in already, and otherwise that way lapses like any other.
        now.invitesIn.filter { it.contactId == contactId && now.link(it.linkId)?.met == false }.forEach { next = next.without(it.linkId) }
        keep(next.copy(
            invitesOut = next.invitesOut.filter { it.contactId != contactId },
            invitesIn = next.invitesIn.filter { it.contactId != contactId },
            asks = next.asks.mapNotNull { if (it.contactId != contactId) it else if (next.group(it.group)?.state == GroupRecord.State.IN) it.now(AskRecord.State.TO_REFUSE, contactId = "") else null },
        ))
    }

    // ---- the host's phone ----

    /** Null if this phone has as many as it can carry. */
    @Synchronized fun start(name: String, myName: String): GroupRecord? {
        if (hosts(now) >= MOST_HOSTED) return null
        val host = PersonRecord(HOST, myName, host = true, since = wallMs())
        val group = GroupRecord(hex(8), name, hosting = true, myNumber = HOST, nextNumber = HOST + 1, people = listOf(host))
        keep(now.copy(me = myName, groups = now.groups + group))
        return group
    }

    /** Its address has been made. One it has already stays, for people may be calling it. */
    @Synchronized fun housed(groupId: String, address: String, onionKey: String) {
        hosted(groupId)?.takeIf { it.address.isEmpty() }?.let { keep(now.with(it.copy(address = address, onionKey = onionKey))) }
    }

    /**
     * Once nobody [mayAsk], the questions that nobody has answered go. Whoever was asked hears of each, for they may be away until it is switched on again, and
     * would keep it. What the host has allowed is seen through.
     */
    @Synchronized fun switches(groupId: String, queue: Boolean, mayAsk: Boolean) {
        val next = now.with((hosted(groupId) ?: return).copy(queue = queue, mayAsk = mayAsk))
        keep(if (mayAsk) next else next.copy(asks = next.asks.map { if (it.group == groupId && it.open) it.now(AskRecord.State.NOT_POSSIBLE, at = wallMs()) else it }))
    }

    /** The invite there is, if it is still open, or a new one. Null if there is no such group. It holds no place. */
    @Synchronized fun invite(groupId: String, contactId: String): InviteOut? {
        hosted(groupId) ?: return null
        val (theirs, others) = now.invitesOut.partition { it.group == groupId && it.contactId == contactId && it.state != InviteOut.State.TAKEN_BACK }
        theirs.firstOrNull { it.state != InviteOut.State.DECLINED && it.state != InviteOut.State.DONE }?.let { return it }
        return InviteOut(hex(TOKEN_BYTES), groupId, contactId).also { keep(now.copy(invitesOut = others + it)) }
    }

    /** The same for several at once, or for none of them. Whoever is in is passed over. */
    @Synchronized fun invite(groupId: String, contactIds: Collection<String>): Boolean {
        hosted(groupId) ?: return false
        keep(contactIds.distinct().filter { !now.isIn(groupId, it) }.fold(now) { r, contactId ->
            val (theirs, others) = r.invitesOut.partition { it.group == groupId && it.contactId == contactId && it.state != InviteOut.State.TAKEN_BACK }
            if (theirs.any { it.state != InviteOut.State.DECLINED && it.state != InviteOut.State.DONE }) r else r.copy(invitesOut = others + InviteOut(hex(TOKEN_BYTES), groupId, contactId))
        })
        return true
    }

    /** A token counts only from the contact it was made for. */
    private fun out(token: String, contactId: String) = now.invitesOut.firstOrNull { it.token == token && it.contactId == contactId }
    private fun GroupRecords.with(invite: InviteOut) = copy(invitesOut = invitesOut.map { if (it.token == invite.token) invite else it })

    /** They have it, or know that it was taken back. */
    @Synchronized fun inviteThere(token: String, contactId: String) {
        val invite = out(token, contactId) ?: return
        when (invite.state) {
            InviteOut.State.UNSENT -> keep(now.with(invite.copy(state = InviteOut.State.WAITING)))
            InviteOut.State.TAKEN_BACK -> keep(now.copy(invitesOut = now.invitesOut - invite))
            else -> Unit
        }
    }

    @Synchronized fun inviteDeclined(token: String, contactId: String) {
        val invite = out(token, contactId)?.takeIf { it.state != InviteOut.State.DONE && it.state != InviteOut.State.TAKEN_BACK } ?: return
        keep(now.withoutWayIn(invite).with(invite.copy(state = InviteOut.State.DECLINED, linkId = "")))
    }

    /** They are in the group by another way, so it is of no use. */
    @Synchronized fun inviteNotNeeded(token: String, contactId: String) {
        val invite = out(token, contactId)?.takeIf { it.state != InviteOut.State.DONE } ?: return
        keep(now.withoutWayIn(invite).let { r -> r.copy(invitesOut = r.invitesOut.filter { it.token != token }) })
    }

    /** It stays until they know, unless they had declined. False once they are in, for then they have to be [remove]d, or if it is gone. */
    @Synchronized fun takeBack(token: String): Boolean {
        val invite = now.invitesOut.firstOrNull { it.token == token && it.state != InviteOut.State.DONE && it.state != InviteOut.State.TAKEN_BACK } ?: return false
        keep(now.withoutWayIn(invite).takenBack(invite))
        return true
    }

    /** Nobody has it any more, or never had, if they said no or are in already. */
    private fun GroupRecords.takenBack(invite: InviteOut) = when (invite.state) {
        InviteOut.State.DECLINED, InviteOut.State.DONE -> copy(invitesOut = invitesOut.filter { it.token != invite.token })
        else -> with(invite.copy(state = InviteOut.State.TAKEN_BACK, linkId = ""))
    }

    /** The way in given for [invite] is worth nothing any more. If it was used just now, they are told. */
    private fun GroupRecords.withoutWayIn(invite: InviteOut): GroupRecords = link(invite.linkId)?.let { parted(it, Parting.REMOVED) } ?: this

    /** What the host answers to somebody who wants to come in. */
    sealed interface Door {
        /** With this link's [Contact.invite]. */
        class Way(val link: Contact) : Door
        object Full : Door
        object Closed : Door
        /** The group has no address yet: [housed] first, then ask again. */
        object NoAddress : Door
    }

    /** What they were given for that, if it can still be used. Whoever is through asks no more. If they do, their phone never knew that it was. */
    private fun GroupRecords.wayOf(invite: InviteOut) = link(invite.linkId)?.takeIf { !it.met && it.inviteExpiresAt > wallMs() }
    /** Whether [letIn] would have to make another. */
    @Synchronized fun needsWay(token: String, contactId: String) = out(token, contactId)?.let { now.wayOf(it) == null } == true

    /** They have pressed Join. Asked again, the same way in as long as it can be used, and otherwise another. */
    @Synchronized fun letIn(token: String, contactId: String): Door {
        val invite = out(token, contactId) ?: return Door.Closed
        return when (invite.state) {
            InviteOut.State.UNSENT, InviteOut.State.WAITING -> wayInto(now, invite.group, invite)
            InviteOut.State.LETTING_IN -> now.wayOf(invite)?.let(Door::Way) ?: wayInto(now.without(invite.linkId), invite.group, invite)
            else -> Door.Closed
        }
    }

    /** The link of whoever came in by this invite, if they are in the group still. Null for whoever is incognito: nobody knows. */
    fun cameBy(token: String, contactId: String): Contact? = out(token, contactId)?.takeIf { it.state == InviteOut.State.DONE }?.let { now.linkOf(it.group, it.number) }

    /** They never heard that they are in, and have lost the way in since. So they are out, and the invite is as it was before they pressed Join. */
    @Synchronized fun neverHeard(token: String, contactId: String) {
        val link = cameBy(token, contactId) ?: return
        keep(now.without(link.id).with(out(token, contactId)!!.copy(state = InviteOut.State.WAITING, number = 0)))
    }

    /** For whoever is given the link, which this phone does not know. It holds a place until it has been used or lapsed. */
    @Synchronized fun oneTime(groupId: String): Door = wayInto(now, groupId, null)

    private fun wayInto(from: GroupRecords, groupId: String, invite: InviteOut?): Door {
        hosted(groupId) ?: return Door.Closed
        val r = from.withoutLapsed()
        val group = r.group(groupId) ?: return Door.Closed
        if (group.address.isEmpty()) return Door.NoAddress
        if (group.people.count { it.state != PersonRecord.State.OUT } >= MOST_PEOPLE) return Door.Full
        // Two bytes on the line, and none is used twice.
        if (group.nextNumber > 0xffff) return Door.Closed
        val link = Contact(
            hex(8), "", Role.HOST, group.address, group.onionKey, secret(Invite.SECRET_BYTES),
            inviteExpiresAt = wallMs() + WAY_IN_LIFE_MS, hybrid = true, group = groupId, number = group.nextNumber,
        )
        val coming = PersonRecord(group.nextNumber, "", state = PersonRecord.State.COMING, since = wallMs())
        val next = r.with(group.copy(nextNumber = group.nextNumber + 1, people = group.people + coming)).copy(links = r.links + link)
        keep(if (invite == null) next else next.with(invite.copy(state = InviteOut.State.LETTING_IN, linkId = link.id)))
        return Door.Way(link)
    }

    /**
     * They have come through the door and said who they are. From here on the others see them. Whatever they call
     * themselves later, this stays. Null if they are not, or no longer, in the group.
     */
    @Synchronized fun hello(linkId: String, name: String, incognito: Boolean): PersonRecord? {
        val link = now.link(linkId)?.takeIf { it.met && it.parting == Parting.NONE } ?: return null
        val group = hosted(link.group) ?: return null
        val person = group.person(link.number) ?: return null
        if (person.state != PersonRecord.State.COMING) return person.takeIf { it.state == PersonRecord.State.IN }
        val here = person.copy(name = unlike(name, group.present.map { it.name }), incognito = incognito, state = PersonRecord.State.IN, since = wallMs())
        val next = now.with(group.copy(people = group.people.map { if (it.number == here.number) here else it }))
        // From here on nobody can tell which invite they came with, unless they are here as themselves. Nor is it kept then that this contact has come in at all.
        keep(next.copy(invitesOut = next.invitesOut.map {
            if (it.linkId != linkId) it else if (incognito) InviteOut("", it.group, "", InviteOut.State.DONE) else it.copy(state = InviteOut.State.DONE, linkId = "", number = here.number)
        }))
        return here
    }

    /** [name], or with a number behind it if somebody has it, and still no longer than a name may be. */
    private fun unlike(name: String, taken: List<String>): String {
        var tried = name
        var n = 2
        while (taken.any { it.equals(tried, ignoreCase = true) }) {
            val end = " (${n++})"
            var start = name
            while (start.length + end.length > NAME_LETTERS || (start + end).toByteArray().size > NAME_BYTES) start = start.dropLast(if (start.last().isLowSurrogate()) 2 else 1)
            tried = start.trimEnd() + end
        }
        return tried
    }

    /**
     * Out, and [wipe]: with the messages on their phone. Person and link in one, so nothing more is given to them from this
     * moment on. The link stays until they have been told, or [TELL_FOR_MS]. False if they are not in it.
     */
    @Synchronized fun remove(groupId: String, number: Int, wipe: Boolean): Boolean {
        hosted(groupId) ?: return false
        val link = now.linkOf(groupId, number) ?: return false
        val invites = now.invitesOut.filter { it.linkId != link.id }
        keep(now.parted(link, if (wipe) Parting.WIPED_OR_LEFT else Parting.REMOVED).copy(invitesOut = invites))
        return true
    }

    /** A way in that was given out and is not wanted any more. False if somebody is in by it, or it is gone: whoever is in has to be [remove]d. */
    @Synchronized fun takeWayBack(groupId: String, number: Int): Boolean =
        hosted(groupId)?.person(number)?.state == PersonRecord.State.COMING && remove(groupId, number, wipe = false)

    /** A way in that nobody has used has nobody behind it who could be told. */
    private fun GroupRecords.parted(link: Contact, why: Parting): GroupRecords {
        if (link.parting != Parting.NONE) return this
        val without = without(link.id)
        return if (!link.met) without else without.copy(links = links.map { if (it.id == link.id) it.copy(parting = why, partingAt = wallMs()) else it })
    }

    /** Of each group, whose number missed what, up to which place. To be said to them; see [GroupRecord.missed]. */
    @Synchronized fun missed(who: Map<String, Map<Int, Long>>) = keep(who.entries.fold(now) { r, (id, numbers) ->
        val group = r.group(id) ?: return@fold r
        r.with(group.copy(people = group.people.map { it.copy(missed = maxOf(it.missed, numbers[it.number] ?: 0)) }))
    })

    /** For everybody. Its messages stay here. */
    @Synchronized fun end(groupId: String): Boolean {
        hosted(groupId) ?: return false
        var next = now
        now.links.filter { it.group == groupId }.forEach { next = next.parted(it, Parting.ENDED) }
        now.invitesOut.filter { it.group == groupId }.forEach { next = next.takenBack(it) }
        keep(next.with(next.group(groupId)!!.copy(state = GroupRecord.State.ENDED)).withoutAsks(groupId))
        return true
    }

    // ---- everybody else's ----

    /**
     * A contact asks this phone's owner in. True once it is written down, or was already: then they may be told that it is here. Not if they send
     * them without end.
     */
    @Synchronized fun invited(token: String, contactId: String, groupName: String): Boolean {
        val same = now.invitesIn.firstOrNull { it.token == token }
        if (same != null) return same.contactId == contactId
        if (now.invitesIn.count { it.contactId == contactId } >= MOST_INVITES) return false
        keep(now.copy(invitesIn = now.invitesIn + InviteIn(token, contactId, groupName, wallMs())))
        return true
    }

    private fun into(token: String, contactId: String) = now.invitesIn.firstOrNull { it.token == token && it.contactId == contactId }
    private fun GroupRecords.with(invite: InviteIn) = copy(invitesIn = invitesIn.map { if (it.token == invite.token) invite else it })

    /**
     * Taken back, or closed, or they know that it was declined. A way in that has not been used is worth nothing
     * then either.
     */
    @Synchronized fun inviteOver(token: String, contactId: String) {
        val invite = into(token, contactId) ?: return
        val r = if (now.link(invite.linkId)?.let { now.unsure(it) } == true) now.without(invite.linkId) else now
        keep(r.copy(invitesIn = r.invitesIn.filter { it.token != token }))
    }

    /** The same, and if somebody here had pressed Join and is not in, they are told: it stays to be put away with [decline]. */
    @Synchronized fun inviteClosed(token: String, contactId: String, why: InviteIn.News) {
        val invite = into(token, contactId) ?: return
        val link = now.link(invite.linkId)
        if (!invite.hidden && invite.state != InviteIn.State.JOINING || link != null && !now.unsure(link)) return if (invite.state == InviteIn.State.OVER) Unit else inviteOver(token, contactId)
        keep((if (link != null) now.without(link.id) else now).with(invite.copy(state = InviteIn.State.OVER, linkId = "", news = why, seen = false, way = "", good = false)))
    }

    /** The host has no place just now, or, [why], this phone is in too many. The invite stays, to be tried another time. Of one that is hidden nothing more is said then either. */
    @Synchronized fun inviteFull(token: String, contactId: String, why: InviteIn.News = InviteIn.News.FULL) {
        into(token, contactId)?.takeIf { it.hidden && it.way.isEmpty() }?.let { return keep(now.with(it.copy(good = true))) }
        into(token, contactId)?.takeIf { it.state == InviteIn.State.JOINING && it.linkId.isEmpty() && it.way.isEmpty() }?.let { keep(now.with(it.copy(state = InviteIn.State.HERE, news = why, seen = false))) }
    }

    /** The way in was too old when it came. Another has to be asked for. */
    @Synchronized fun inviteLapsed(token: String, contactId: String) {
        into(token, contactId)?.takeIf { it.state == InviteIn.State.JOINING && it.linkId.isEmpty() && it.way.isEmpty() }?.let { keep(now.with(it.copy(news = InviteIn.News.LAPSED))) }
    }

    /** This phone turns out to be in that group already, which is [there], [incognito] or not. */
    @Synchronized fun inviteNeedless(token: String, there: String, incognito: Boolean) {
        now.invitesIn.firstOrNull { it.token == token && it.state == InviteIn.State.JOINING && it.linkId.isEmpty() }
            ?.let { keep(now.with(it.copy(state = InviteIn.State.OVER, news = if (incognito) InviteIn.News.ALREADY_INCOGNITO else InviteIn.News.ALREADY_IN, there = if (incognito) there else "", seen = false))) }
    }

    /** [way] was given for it, and leads to where this phone is already, incognito. The same again changes nothing. */
    @Synchronized fun inviteTried(token: String, contactId: String, way: Invite) {
        val invite = into(token, contactId)?.takeIf { it.hidden || it.state == InviteIn.State.JOINING && it.linkId.isEmpty() } ?: return
        if (Invite.parseForGroup(invite.way)?.secret.contentEquals(way.secret)) return
        keep(now.with(invite.copy(way = Invite(way.address, way.secret, minOf(way.expiresAtMs, wallMs() + WAY_IN_LIFE_MS)).encodeForGroup(), good = false)))
    }

    /** That one is a good one, and about to be used up. */
    @Synchronized fun inviteGood(token: String, way: String) { now.invitesIn.firstOrNull { it.token == token && it.way == way }?.let { keep(now.with(it.copy(good = true))) } }

    /** This phone turns out not to be there any more, so what was given is of no use, and another way in is wanted. */
    @Synchronized fun inviteUntried(token: String) { now.invitesIn.firstOrNull { it.token == token && it.way.isNotEmpty() }?.let { keep(now.with(it.copy(way = "", good = false))) } }

    /**
     * Not shown from now on, and gone once the host has said that they know: [inviteOver]. Also after Join, as long as no way in has come: then there
     * is the group to [leave]. One that is over is only put away. False if there is none of these.
     */
    @Synchronized fun decline(token: String): Boolean {
        val invite = now.invitesIn.firstOrNull { it.token == token && it.linkId.isEmpty() && it.state != InviteIn.State.DECLINED } ?: return false
        keep(when {
            invite.state != InviteIn.State.OVER || invite.hidden -> now.with(invite.copy(state = InviteIn.State.DECLINED, news = InviteIn.News.NONE, way = "", good = false))
            // The host may not know that yet.
            invite.news == InviteIn.News.ALREADY_IN -> now.with(invite.copy(state = InviteIn.State.DECLINED))
            else -> now.copy(invitesIn = now.invitesIn - invite)
        })
        return true
    }

    /** What there is about these has been read. */
    @Synchronized fun invitesSeen(tokens: Collection<String>) = keep(now.copy(invitesIn = now.invitesIn.map { if (it.token in tokens) it.copy(seen = true) else it }))

    /** Join was pressed. [name] is kept for the next time unless it is for [incognito]. False if this phone is in too many, or the invite is gone. */
    @Synchronized fun join(token: String, name: String, incognito: Boolean): Boolean {
        val invite = now.invitesIn.firstOrNull { it.token == token && now.isOpen(it) } ?: return false
        // The host keeps a place for whoever has pressed Join, so it is not pressed for nothing.
        if (joins(now) + now.invitesIn.count { it.state == InviteIn.State.JOINING && it.linkId.isEmpty() } >= MOST_JOINED) return false
        keep(now.with(invite.copy(state = InviteIn.State.JOINING, name = name, incognito = incognito, news = InviteIn.News.NONE, seen = true, way = "", good = false, there = "")).copy(me = if (incognito) now.me else name))
        return true
    }

    /**
     * The way in has come. The link, and with it the group, are there from now on, and its host is called. Null if nobody here asked for it,
     * or this phone is in too many. The same again changes nothing. Another takes the place of the one there is for as long as nobody is in by it,
     * also if the host has answered on it: they give another only once that one is worth nothing any more.
     */
    @Synchronized fun wayIn(token: String, contactId: String, way: Invite): Contact? {
        val invite = into(token, contactId)?.takeIf { it.state == InviteIn.State.JOINING } ?: return null
        val had = now.link(invite.linkId)
        if (had != null && now.group(had.group).let { it?.waiting != true || it.cameBy == mark(way) }) return had
        return comeIn(now.without(invite.linkId), way, invite.groupName, invite.name, invite.incognito, invite)
    }

    /** With a one-time link. Null if it has been used here already, or this phone is in too many. */
    @Synchronized fun joinWith(way: Invite, name: String, incognito: Boolean): Contact? = comeIn(now, way, "", name, incognito, null)

    /** Why this phone cannot come in by [way]. Null if it can. It only looks, and does not wait for what is being saved. */
    fun refuses(way: Invite): GroupProblem? = refusal(now, way) ?: GroupProblem.EXPIRED.takeIf { way.expiresAtMs < wallMs() }

    private fun refusal(r: GroupRecords, way: Invite): GroupProblem? {
        val same = r.groups.firstOrNull { it.cameBy == mark(way) }
        return when {
            // The address of a group one has joined is no reason to refuse: somebody who was removed can be let in again
            // while the old link is still there. That of one's own group is.
            r.groups.any { it.address == way.address } -> GroupProblem.OWN
            same != null -> if (same.state == GroupRecord.State.IN) GroupProblem.ALREADY_IN else GroupProblem.ALREADY_USED
            joins(r) >= MOST_JOINED -> GroupProblem.TOO_MANY
            else -> null
        }
    }

    private fun comeIn(r: GroupRecords, way: Invite, groupName: String, name: String, incognito: Boolean, invite: InviteIn?): Contact? {
        if (refusal(r, way) != null) return null
        val id = hex(8)
        val link = Contact(id, "", Role.CALLER, way.address, null, way.secret, inviteExpiresAt = way.expiresAtMs, hybrid = true, group = id)
        val me = PersonRecord(0, name, incognito, state = PersonRecord.State.COMING, since = wallMs())
        val next = r.copy(me = if (incognito) r.me else name, groups = r.groups + GroupRecord(id, groupName, hosting = false, incognito = incognito, people = listOf(me), cameBy = mark(way)), links = r.links + link)
        keep(if (invite == null) next else next.with(invite.copy(state = InviteIn.State.JOINING, linkId = id, news = InviteIn.News.NONE, way = "", good = false)))
        return link
    }

    /** How the host says the group is now, which is always all of it. With the first of these this phone's owner is in. [masked]: see [GroupRecord.masked]. */
    @Synchronized fun isNow(groupId: String, name: String, myNumber: Int, queue: Boolean, mayAsk: Boolean, people: List<PersonRecord>, missed: Long = 0, masked: Collection<Int> = emptyList()) {
        val group = joined(groupId) ?: return
        val here = people.map { said ->
            val had = group.person(said.number)
            said.copy(state = PersonRecord.State.IN, since = had?.since ?: wallMs(), more = had?.more.orEmpty())
        }
        val gone = group.people.filter { it.incognito && it.number != 0 && people.none { said -> said.number == it.number } }.map { it.number }
        val next = group.copy(name = name, myNumber = myNumber, queue = queue, mayAsk = mayAsk, people = here, missed = maxOf(group.missed, missed), masked = (group.masked + gone + (masked - people.map { it.number })).newest(), refusedAt = 0)
        val there = here.mapTo(HashSet()) { it.number }
        keep(now.with(next).copy(invitesIn = now.invitesIn.filter { it.linkId != groupId }, asks = now.asks.mapNotNull { ask ->
            val both = ask.from in there && ask.to in there
            when {
                ask.group != groupId || both && mayAsk || ask.contactId.isNotEmpty() -> ask
                // It may have been allowed before that, and the answer is still to come.
                ask.from == myNumber && ask.privateKeys != null -> ask.now(AskRecord.State.CLOSED)
                else -> ask.takeIf { both && ask.state == AskRecord.State.DONE && (ask.from == myNumber || ask.met) }
            }
        }))
    }

    /** Of those who came last, more than any group sees in a year. However many a host names, it all has to be written down with every change. */
    private fun Set<Int>.newest(): Set<Int> = if (size <= MOST_MASKED) this else sortedDescending().take(MOST_MASKED).toSet()

    /**
     * The host says that it is over: for this phone's owner, or, [ended], for everybody. The messages stay. After this they may be told that it is known.
     * Whoever came by an invite and never heard that they are in has only lost that way in, and asks once more. If there is no other, they are told why.
     */
    @Synchronized fun out(groupId: String, ended: Boolean) {
        val group = joined(groupId) ?: return linkGone(groupId)
        if (group.waiting && now.invitesIn.any { it.linkId == groupId }) return linkGone(groupId)
        val state = if (ended) GroupRecord.State.ENDED else GroupRecord.State.OUT
        keep(now.with(group.copy(state = state)).withoutAsks(groupId).without(groupId).copy(invitesIn = now.invitesIn.filter { it.linkId != groupId }))
    }

    /**
     * By this phone's owner. The host is told on the link, which stays until then. [wipe]: nothing says any more that
     * it was there, and the messages are to go too, and then [wiped]. They are in any case where the host was never reached.
     * Whoever was still waiting to be let in by an invite has declined it with that, or their place would be kept.
     */
    @Synchronized fun leave(groupId: String, wipe: Boolean): Boolean {
        val group = joined(groupId) ?: return false
        val link = now.link(groupId)
        val r = now.copy(invitesIn = if (group.waiting) now.invitesIn.map { if (it.linkId == groupId) it.copy(state = InviteIn.State.DECLINED, linkId = "") else it } else now.invitesIn.filter { it.linkId != groupId })
        // Never been there, so there is nobody to tell and nothing to keep.
        if (link == null || !link.met) { keep(r.without(groupId)); return true }
        val left = if (wipe) r.forgotten(groupId) else r.with(group.copy(state = GroupRecord.State.OUT))
        keep(left.withoutAsks(groupId).copy(links = r.links.map { if (it.id == groupId) it.copy(parting = Parting.WIPED_OR_LEFT, partingAt = wallMs()) else it }))
        return true
    }

    // ---- asking to connect ----

    /**
     * Somebody of a group asks another, on any of the three phones. False if it may not be: the host does not want it, one of them
     * is not there, too many are open, or it is less than [ASK_FOR_MS] since the last time. One that is known already is left as it is.
     * The id is what is said on the line. [lapse]: as with [clear].
     */
    @Synchronized fun ask(ask: AskRecord, lapse: Boolean = true): Boolean {
        askIn(ask.group, ask.id)?.let { return it.from == ask.from && it.to == ask.to }
        val group = now.group(ask.group)?.takeIf { it.state == GroupRecord.State.IN && it.mayAsk } ?: return false
        val asks = if (lapse) now.withoutOldAsks().asks else now.asks
        if (ask.from == ask.to || listOf(ask.from, ask.to).any { n -> group.present.none { it.number == n } }) return false
        val (failed, theirs) = asks.filter { it.group == ask.group && it.from == ask.from && it.state != AskRecord.State.CLOSED }.partition { it.state == AskRecord.State.NOT_POSSIBLE }
        if (theirs.any { it.to == ask.to } || theirs.count { it.state != AskRecord.State.DONE } >= MOST_ASKS) return false
        // It may be asked again at once, but two who agree on it could fill this file with what is left of each.
        if (failed.count { it.to == ask.to } >= MOST_ASKS) return false
        val other = when (group.myNumber) { ask.from -> ask.to; ask.to -> ask.from; else -> null }
        val id = if (askOf(ask.id) == null) ask.id else "${ask.id} ${ask.group}"
        keep(now.copy(asks = asks + AskRecord(id, ask.group, ask.from, ask.to, ask.state, wallMs(), ask.privateKeys, ask.publicKeys, ask.sealedAnswer, ask.contactId, name = other?.let(group::person)?.name.orEmpty())))
        return true
    }

    fun askOf(id: String): AskRecord? = now.asks.firstOrNull { it.id == id }
    /** The one that is called [wire] on the lines of [group]. */
    internal fun askIn(group: String, wire: String): AskRecord? = now.asks.firstOrNull { it.group == group && it.wire == wire }
    private fun move(id: String, from: Set<AskRecord.State>, to: (AskRecord) -> AskRecord): Boolean {
        val ask = askOf(id)?.takeIf { it.state in from } ?: return false
        keep(now.copy(asks = now.asks.map { if (it.id == id) to(ask) else it }))
        return true
    }

    /**
     * The next phone has the question. Whoever asked counts from here, as the host does: that phone may have been off for days, and the keys have to be there for as
     * long as it can be allowed. On the host's it has been counted since it came.
     */
    @Synchronized fun askThere(id: String) = move(id, setOf(AskRecord.State.TO_ASK)) { it.now(AskRecord.State.ASKED, at = if (now.group(it.group)?.hosting == true) it.at else wallMs()) }

    /**
     * Its owner has allowed it, and from now on it is seen through whenever there is a network. False if there is none to be answered. If they had asked the
     * same themselves, that has its answer with this, and allows nothing a second time. Its own answer could still be on its way.
     */
    @Synchronized fun askAllowing(id: String): Boolean {
        val ask = askOf(id)?.takeIf { it.state == AskRecord.State.ASKED } ?: return false
        keep(now.copy(asks = now.asks.map {
            when {
                it.id == id -> it.now(AskRecord.State.ALLOWING, at = wallMs(), seen = true)
                it.group == ask.group && it.from == ask.to && it.to == ask.from && it.open -> it.now(AskRecord.State.CLOSED)
                else -> it
            }
        }))
        return true
    }

    /**
     * Allowed. Only once, for [sealedAnswer] may never be made again with the same key. [contactId]: on the phone where that was pressed. There it is kept
     * for as long as that contact can be come to, and so it is on the host's, or that one would say too early that nothing comes of it. The same question the
     * other way round is answered with it.
     */
    @Synchronized fun askAllowed(id: String, sealedAnswer: ByteArray, contactId: String = ""): Boolean {
        val ask = askOf(id)?.takeIf { it.state == AskRecord.State.TO_ASK || it.state == AskRecord.State.ASKED || it.state == AskRecord.State.ALLOWING } ?: return false
        keep(now.settled(ask, others = setOf(ask.to), ask.now(AskRecord.State.TO_ALLOW, sealedAnswer, contactId, at = wallMs())))
        return true
    }

    /** On the phone of whoever asked: there is a contact now. Whatever else was open between the two is over with that. The week counts from here, as on the host's phone from the answer. */
    @Synchronized fun askConnected(id: String) { askOf(id)?.let { keep(now.settled(it, others = setOf(it.from, it.to), it.now(AskRecord.State.DONE, at = wallMs(), met = true))) } }
    /** And now there is none any more. */
    @Synchronized fun askParted(id: String) = move(id, setOf(AskRecord.State.DONE)) { it.now(AskRecord.State.DONE, met = false) }

    /**
     * [ask] is [next] now, and what one of the [others] had asked the other of the two goes. On all three phones, or one would let them ask again and another not. It
     * is not said again after this: whoever allows has put their own away before.
     */
    private fun GroupRecords.settled(ask: AskRecord, others: Set<Int>, next: AskRecord) = copy(asks = asks.mapNotNull {
        when {
            it.id == ask.id -> next
            it.group != ask.group || it.from !in others || setOf(it.from, it.to) != setOf(ask.from, ask.to) || it.contactId.isNotEmpty() || it.state == AskRecord.State.NOT_POSSIBLE -> it
            else -> null
        }
    })

    /**
     * Declined, and the host has yet to know. Whoever asked is never told. An answer that was given before and has not reached them goes. [byOwner]: so does
     * what is left of one's own question to them, for an answer to that could still be on its way, and would be a contact after all.
     */
    @Synchronized fun askRefused(id: String, byOwner: Boolean = false): Boolean {
        val ask = askOf(id)?.takeIf { it.state == AskRecord.State.TO_ASK || it.state == AskRecord.State.ASKED || it.state == AskRecord.State.ALLOWING || it.state == AskRecord.State.TO_ALLOW } ?: return false
        keep(now.copy(asks = now.asks.mapNotNull {
            when {
                it.id == id -> it.now(AskRecord.State.TO_REFUSE, contactId = "")
                byOwner && it.group == ask.group && it.from == ask.to && it.to == ask.from && it.state == AskRecord.State.CLOSED -> null
                else -> it
            }
        }))
        return true
    }

    /** On the host's phone: whoever asked cannot do anything with the answer, so whoever gave it has to know. */
    @Synchronized fun askNotPossible(id: String) = move(id, setOf(AskRecord.State.TO_ALLOW)) { it.now(AskRecord.State.NOT_POSSIBLE, at = wallMs()) }

    /** The contact made for it has met whoever asked. Then it is one like any other, and nothing here says any more whose it is. */
    @Synchronized fun askMet(id: String) = move(id, AskRecord.State.entries.toSet()) { it.now(AskRecord.State.DONE, contactId = "", met = true) }

    /** The rows of these have been read. */
    @Synchronized fun asksSeen(ids: Collection<String>) = keep(now.copy(asks = now.asks.map { if (it.id in ids && !it.seen) it.now(it.state, seen = true) else it }))

    /** On the phone of whoever has allowed it: to be written down before the answer is sent for the first time. */
    @Synchronized fun askSaid(id: String) = move(id, setOf(AskRecord.State.TO_ALLOW)) { ask -> with(ask) { AskRecord(id, group, from, to, state, at, privateKeys, publicKeys, sealedAnswer, contactId, more, name, seen, met, said = true) } }

    /** Nothing more is to be said about it. What it was sealed with goes now. */
    @Synchronized fun askDone(id: String) = move(id, AskRecord.State.entries.toSet() - AskRecord.State.DONE) { it.now(AskRecord.State.DONE) }

    /** It never got anywhere, so it can be asked again at once. */
    @Synchronized fun askGone(id: String) = keep(now.copy(asks = now.asks.filter { it.id != id }))

    // ---- time ----

    /**
     * Whether the host may never have heard of this. Whoever calls has another key written down before the host can
     * know of it, so having met says nothing there until the host has been heard, and [Contact.oldKey] is gone.
     */
    private fun GroupRecords.unsure(link: Contact) = !link.met || link.oldKey != null && group(link.group)?.waiting == true

    /** On the host's phone: through the door, and has never said who they are. */
    private fun GroupRecords.nameless(link: Contact) =
        link.met && link.parting == Parting.NONE && group(link.group)?.let { it.hosting && it.person(link.number)?.state == PersonRecord.State.COMING } == true

    private fun GroupRecords.past(link: Contact) = wallMs() > minOf(link.inviteExpiresAt, comingSince(link) + WAY_IN_LIFE_MS) + if (link.met) SETTLE_MS else 0
    /**
     * Whether [link] would have been given up by now, had one not gone through the door by it incognito: [GroupRecords.holds]. The host's phone may not know of
     * that, and then have dropped it, and nobody need be there who could say so. So whoever has asked in is asked once more, and what they give takes its place.
     */
    fun overdue(link: Contact): Boolean = now.holds(link) && now.past(link)

    /** The way into [groupId], where one waits incognito, is said to be worth nothing. Whether that has been so for more than a day, also if this phone was started again meanwhile. */
    @Synchronized fun refused(groupId: String): Boolean {
        val group = joined(groupId) ?: return false
        val since = group.refusedAt.takeIf { it in 1..wallMs() } ?: wallMs()
        keep(now.with(group.copy(refusedAt = since)))
        return wallMs() - since > TURNED_DOWN_MS
    }
    /** And now it was not. */
    @Synchronized fun notRefused(groupId: String) { joined(groupId)?.let { keep(now.with(it.copy(refusedAt = 0))) } }

    /** Those who have come through the door get [SETTLE_MS] more, for they may be there this very moment. */
    private fun GroupRecords.withoutLapsed(): GroupRecords = links.fold(this) { r, link ->
        when {
            !r.past(link) -> r
            r.unsure(link) -> if (r.holds(link)) r else r.without(link.id)
            // Holds a place, and nobody sees them who could remove them. If they do come back, they are told.
            r.nameless(link) -> r.parted(link, Parting.REMOVED)
            else -> r
        }
    }
    /** Whoever [link] is for, or this phone's owner, as long as they are not in. */
    private fun GroupRecords.comingSince(link: Contact) =
        group(link.group)?.let { if (it.hosting) it.person(link.number) else it.me }?.takeIf { it.state == PersonRecord.State.COMING }?.since ?: (Long.MAX_VALUE - WAY_IN_LIFE_MS)

    /** What began while this phone's clock was ahead begins now that it was put right, or it would wait for all that time as well. */
    private fun GroupRecords.notAhead() = wallMs().let { at -> copy(
        groups = groups.map { g -> g.copy(people = g.people.map { if (it.state == PersonRecord.State.COMING && it.since > at) it.copy(since = at) else it }) },
        links = links.map { if (it.partingAt > at) it.copy(partingAt = at) else it },
        asks = asks.map { if (it.at > at) it.now(it.state, at = at) else it },
    ) }
    /** This phone's clock was behind, and whoever was put out, left or asked [then] did so really [by] later. */
    @Synchronized fun redate(then: LongRange, by: Long) = keep(now.copy(
        links = now.links.map { if (it.parting != Parting.NONE && it.partingAt in then) it.copy(partingAt = it.partingAt + by) else it },
        asks = now.asks.map { if (it.at in then) it.now(it.state, at = it.at + by) else it },
    ))

    /** Of those that are only tried, the ones somebody new would have given up by now. */
    private fun GroupRecords.withoutOldWays() = copy(invitesIn = invitesIn.map { if (it.way.isNotEmpty() && !it.good && (Invite.parseForGroup(it.way)?.expiresAtMs ?: 0) < wallMs()) it.copy(way = "") else it })

    /** On the host's phone whoever was asked hears that it has lapsed. They had it later than this phone, and could allow it for nothing. */
    private fun GroupRecords.withoutOldAsks() = wallMs().let { at -> copy(asks = asks.mapNotNull {
        when {
            at - it.at <= ASK_FOR_MS -> it
            (it.state == AskRecord.State.ASKED || it.state == AskRecord.State.TO_ALLOW) && it.to != HOST && group(it.group)?.hosting == true -> it.now(AskRecord.State.NOT_POSSIBLE, at = at)
            else -> null
        }
    }) }

    /**
     * What has waited too long: ways in that nobody used, or not to the end, those who could not be told that they are out, and questions without
     * an answer. Answers with the links that went by this. Whoever joined and did not get in is back where they had pressed Join, and asks once more.
     * Whoever [GroupRecords.holds] theirs and has nobody to ask is given up as late as those.
     * Unless this phone's clock and its network can be relied upon, [settled], nobody is given up who may still be told, nor any time put right.
     * [lapse]: false while what was dated before the clock was put right has yet to be: see [redate]. Then no question goes.
     */
    @Synchronized fun clear(settled: Boolean = true, lapse: Boolean = true): List<Contact> {
        val before = if (settled) now.notAhead() else now
        val told = before.links.filter { settled && it.parting != Parting.NONE && wallMs() - it.partingAt > TELL_FOR_MS }
        val alone = before.links.filter { link -> settled && before.holds(link) && !before.byInvite(link.id) && wallMs() - before.comingSince(link) > TELL_FOR_MS }
        val next = (told + alone).fold(before.withoutLapsed()) { r, link -> r.without(link.id) }.let { if (lapse) it.withoutOldAsks() else it }.withoutOldWays()
        keep(next.copy(invitesOut = next.invitesOut.filter { it.state != InviteOut.State.DONE || it.number != 0 }))
        return before.links.filter { now.link(it.id) == null }
    }

    // ---- the engine's side of the links ----

    /**
     * The links as [WalkieEngine] keeps its contacts. It changes keys and what goes with them. Whose link it is, and whether
     * it is to end, is said here alone, and a new one begins here alone.
     */
    val links: ContactStore = object : ContactStore {
        override fun load(): List<Contact> = synchronized(this@GroupBook) {
            this@GroupBook.load()
            now.links.also { all -> all.forEach { given += it.id } }
        }

        override fun save(contacts: List<Contact>) = synchronized(this@GroupBook) {
            val theirs = contacts.associateBy { it.id }
            // One of these would be nobody's.
            if (theirs.keys.any { it !in gone && now.link(it) == null }) throw NotSavedException()
            val kept = now.copy(links = now.links.map { ours ->
                // When they were last heard is not worth a write at every press.
                theirs[ours.id]?.copy(group = ours.group, number = ours.number, parting = ours.parting, partingAt = ours.partingAt, lastHeardAt = 0) ?: ours
            })
            // What it never had, it does not leave out on purpose: it was let in a moment ago.
            keep(now.links.filter { it.id in given && it.id !in theirs }.fold(kept) { r, link -> r.without(link.id) })
            given += theirs.keys
        }
    }

    companion object {
        /** The host is always this number. */
        const val HOST = 1
        /** With the host. */
        const val MOST_PEOPLE = 10
        const val MOST_HOSTED = 3
        const val MOST_JOINED = 10
        const val MOST_ASKS = 3
        const val MOST_MASKED = 200
        const val TOKEN_BYTES = 16
        const val WAY_IN_LIFE_MS = 24 * 60 * 60 * 1000L
        const val SETTLE_MS = 60 * 60 * 1000L
        const val TELL_FOR_MS = 30 * 24 * 60 * 60 * 1000L
        const val TURNED_DOWN_MS = 24 * 60 * 60 * 1000L
        const val ASK_FOR_MS = 7 * 24 * 60 * 60 * 1000L
        /** Of one contact's, waiting here. */
        private const val MOST_INVITES = 20
        private const val NAME_LETTERS = 40
        private const val NAME_BYTES = 120
    }
}
