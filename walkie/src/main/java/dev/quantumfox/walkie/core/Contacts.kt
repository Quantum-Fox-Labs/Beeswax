package dev.quantumfox.walkie.core

import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.Base64

/** Which end answers and which end calls. Settled by who made the invite, for good. */
enum class Role { HOST, CALLER }

/** Why a group's link is only there until its end has been told. Written down by its place in this list. */
enum class Parting { NONE, REMOVED, ENDED, WIPED_OR_LEFT }

/** One person: a private channel between two phones. */
data class Contact(
    val id: String,
    val name: String,
    val role: Role,
    val address: String,
    /** The onion's own key; only the host has one. */
    val onionKey: String?,
    /** What proves each phone to the other. The invite's secret until they have met. */
    val key: ByteArray,
    /** The caller's previous key, kept until the host is known to have switched. */
    val oldKey: ByteArray? = null,
    val met: Boolean = false,
    val inviteExpiresAt: Long = 0,
    val code: String = "",
    val codeChecked: Boolean = false,
    val muted: Boolean = false,
    val lastHeardAt: Long = 0,
    /** Rings that nobody came to. */
    val missedRings: Int = 0,
    /** Burned here, and hidden, but the other phone has not been told yet. */
    val burnedAt: Long = 0,
    /** How this phone sends to them. They choose for themselves. */
    val quality: Quality = Quality.STANDARD,
    /**
     * Their phone is known to do the post-quantum exchange, so a connection without it is
     * refused from now on. Otherwise somebody in the way could talk both into the old one.
     */
    val hybrid: Boolean = false,
    /** Of a group's link alone, as is all that follows; see [GroupRecord]. Written down only when used, so an ordinary contact stays as it was. */
    val group: String = "",
    /** The host's: who in the group is at the other end. */
    val number: Int = 0,
    val parting: Parting = Parting.NONE,
    val partingAt: Long = 0,
    /** Of a contact that came about by asking to connect in a group, as is what follows: [AskRecord.mark] of that question. Written down only when used as well. */
    val ask: String = "",
    /** What that group was called then. */
    val through: String = "",
) {
    /** The host of that group passed the invite on, and could have put a phone of their own in between: so comparing the numbers matters more here. */
    val throughGroup: Boolean get() = ask.isNotEmpty()

    val invite: Invite get() = Invite(address, key, inviteExpiresAt)

    override fun equals(other: Any?) = other is Contact && toJson().toString() == other.toJson().toString()
    override fun hashCode() = id.hashCode()
    override fun toString() = "Contact($role, met=$met)" // never a name, an address or a key

    fun toJson(): JSONObject = JSONObject()
        .put("id", id).put("name", name).put("role", role.name).put("address", address)
        .putOpt("onionKey", onionKey)
        .put("key", encode(key)).putOpt("oldKey", oldKey?.let(::encode))
        .put("met", met).put("expires", inviteExpiresAt)
        .put("code", code).put("codeChecked", codeChecked)
        .put("muted", muted).put("heard", lastHeardAt).put("rings", missedRings).put("burned", burnedAt)
        .put("quality", quality.code.toInt()).put("hybrid", hybrid)
        .apply {
            if (group.isNotEmpty()) put("group", group)
            if (number != 0) put("number", number)
            if (parting != Parting.NONE) put("parting", parting.ordinal).put("partingAt", partingAt)
            if (ask.isNotEmpty()) put("ask", ask).put("through", through)
        }

    companion object {
        private fun encode(b: ByteArray) = Base64.getEncoder().encodeToString(b)
        private fun decode(s: String) = Base64.getDecoder().decode(s)

        fun fromJson(o: JSONObject) = Contact(
            id = o.getString("id"),
            name = o.getString("name"),
            role = Role.valueOf(o.getString("role")),
            address = o.getString("address"),
            onionKey = o.optString("onionKey").ifEmpty { null },
            key = decode(o.getString("key")),
            oldKey = o.optString("oldKey").ifEmpty { null }?.let(::decode),
            met = o.getBoolean("met"),
            inviteExpiresAt = o.getLong("expires"),
            code = o.optString("code"),
            codeChecked = o.optBoolean("codeChecked"),
            muted = o.optBoolean("muted"),
            lastHeardAt = o.optLong("heard"),
            missedRings = o.optInt("rings"),
            burnedAt = o.optLong("burned"),
            quality = Quality.of(o.optInt("quality").toByte()) ?: Quality.STANDARD,
            hybrid = o.optBoolean("hybrid"),
            group = o.optString("group"),
            number = o.optInt("number"),
            parting = Parting.entries[o.optInt("parting")],
            partingAt = o.optLong("partingAt"),
            ask = o.optString("ask"),
            through = o.optString("through"),
        )

        fun listToJson(contacts: List<Contact>): String = JSONArray(contacts.map { it.toJson() }).toString()
        fun listFromJson(text: String): List<Contact> =
            JSONArray(text).let { a -> List(a.length()) { fromJson(a.getJSONObject(it)) } }
    }
}

/** What had to be written down first could not be, most likely because the phone is full. */
class NotSavedException : IOException("Not saved")

/** Where contacts are kept between runs. */
interface ContactStore {
    /** Throws when they cannot be opened just now, though they may be fine: ask again later. */
    fun load(): List<Contact>
    /** Throws, whatever the reason, when they were not kept. */
    fun save(contacts: List<Contact>)
}
