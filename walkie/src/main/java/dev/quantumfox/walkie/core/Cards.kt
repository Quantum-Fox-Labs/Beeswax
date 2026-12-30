package dev.quantumfox.walkie.core

import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap

/** What this phone's owner has written down about a contact or a group. It is for them alone and never sent. */
class Card(val notes: String = "", val phone: String = "", private val more: JSONObject? = null) {
    fun with(notes: String, phone: String) = Card(notes, phone, more)

    /** What a later version has written is written back. */
    fun toBytes(): ByteArray = (more?.let { JSONObject(it.toString()) } ?: JSONObject()).apply {
        if (notes.isNotEmpty()) put("notes", notes)
        if (phone.isNotEmpty()) put("phone", phone)
    }.toString().toByteArray()

    override fun toString() = "Card" // never what is on it

    companion object {
        const val NOTES_MOST = 4_000
        const val PHONE_MOST = 40

        fun of(bytes: ByteArray): Card {
            val all = JSONObject(String(bytes))
            val (notes, phone) = listOf("notes", "phone").map { name -> all.optString(name).also { all.remove(name) } }
            return Card(notes, phone, all)
        }
    }
}

/** Where cards are kept between runs, by key: see [CardBook]. */
interface CardStore {
    fun keys(): Set<String>
    /** Null if there is none. Throws when it cannot be opened just now, though it may be fine. */
    fun read(key: String): ByteArray?
    /** Answers whether it was kept. */
    fun write(key: String, bytes: ByteArray): Boolean
    /** Also what was set aside. */
    fun delete(key: String)
}

/**
 * The cards, each by the key of whom it is about: [CONTACT] or [GROUP] and then the id. What is written goes at once into
 * memory and from there to the disk. All but [hold] wait for the disk, one after the other.
 */
class CardBook(private val store: CardStore) {
    private val held = ConcurrentHashMap<String, Card>()

    fun hold(key: String, card: Card) { held[key] = card }

    /** Throws when it cannot be opened just now. That is not an empty one. */
    @Synchronized fun open(key: String): Card = held[key] ?: store.read(key)?.let(Card::of) ?: Card()

    /**
     * Writes down what is held; false if any of it could not be. [known]: whether there still is whom it is about, or null
     * if that cannot be told yet, and then it waits. What is about nobody any more is dropped here, but never deleted from
     * the disk: that is for [forget] and [sweep].
     */
    @Synchronized fun settle(known: (String) -> Boolean?): Boolean {
        var kept = true
        for ((key, card) in held) when (known(key)) {
            // Another may have been written since, and that one stays.
            true -> if (store.write(key, card.toBytes())) held.remove(key, card) else kept = false
            false -> held.remove(key)
            null -> Unit
        }
        return kept
    }

    @Synchronized fun forget(key: String) { held.remove(key); store.delete(key) }

    /** Deletes what a crash has left behind of any that begin with [prefix] and are not [known]. Null if that cannot be told, and then it does nothing. */
    @Synchronized fun sweep(prefix: String, known: () -> Set<String>?) {
        val keep = known() ?: return
        store.keys().filter { it.startsWith(prefix) && it !in keep }.forEach(store::delete)
    }

    companion object {
        const val CONTACT = "c-"
        const val GROUP = "g-"
    }
}

/**
 * [phone] as it can be dialled: a plus at the front and digits, or null if there is no digit. So nothing pasted in there can be a code to the phone.
 * Of two numbers it is the first, and what is to be pressed after a pause is left out.
 */
fun dialable(phone: String): String? {
    val from = phone.indexOfFirst { it.isDigit() }
    if (from < 0) return null
    val one = phone.take(ENDS.find(phone, from)?.range?.first ?: phone.length)
    val abroad = '+' in one
    // As in +44 (0) 7700: that nought is for calls within the country.
    val digits = (if (abroad) one.replaceFirst(WITHIN, "") else one).mapNotNull { it.digitToIntOrNull() }.joinToString("")
    return if (abroad) "+$digits" else digits
}
/** A pause, or where another number begins. In 020 / 79460123 it is still the same one. */
private val ENDS = Regex("[,;+]|/\\s*0")
private val WITHIN = Regex("\\(\\s*0\\s*\\)")
