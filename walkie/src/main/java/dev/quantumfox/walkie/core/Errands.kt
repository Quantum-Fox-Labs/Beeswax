package dev.quantumfox.walkie.core

import org.json.JSONArray
import org.json.JSONObject

/**
 * The files on their way into the vault and out of it, and what became of them, until this phone's
 * owner has read it. Somebody may delete an original because of what is said here, so it is written
 * down: what was cut off by an empty battery is not to pass for saved. All by name.
 */
data class Errands(
    /** Not begun, or not done. */
    val ahead: List<String> = emptyList(),
    val saved: List<String> = emptyList(),
    /** In the vault, but nothing said how large they were, so a part may be missing. */
    val unsure: List<String> = emptyList(),
    /** With the reason, in a word of the app's own. */
    val not: List<Pair<String, String>> = emptyList(),
    /** Copies on their way out, with where to. */
    val out: List<Pair<String, String>> = emptyList(),
    /** Copies cut short, which lie out there unsealed and could not be removed. */
    val left: List<String> = emptyList(),
) {
    private val told get() = saved.isEmpty() && unsure.isEmpty() && not.isEmpty() && left.isEmpty()
    val none get() = told && ahead.isEmpty() && out.isEmpty()
    /** Not one at a time while there are more to come. */
    val toTell get() = !told && ahead.isEmpty()

    /** Nobody is at it any more. */
    fun cutOff(why: String) = copy(ahead = emptyList(), not = not + ahead.map { it to why })

    /** [read] has been read. Anything that came since is after it in each list. */
    fun after(read: Errands) = copy(
        saved = saved.drop(read.saved.size), unsure = unsure.drop(read.unsure.size),
        not = not.drop(read.not.size), left = left.drop(read.left.size),
    )

    fun toJson(): JSONObject = JSONObject().put("ahead", JSONArray(ahead)).put("saved", JSONArray(saved)).put("unsure", JSONArray(unsure))
        .put("not", pairs(not)).put("out", pairs(out)).put("left", JSONArray(left))

    companion object {
        fun fromJson(o: JSONObject) = Errands(
            words(o, "ahead"), words(o, "saved"), words(o, "unsure"), pairs(o, "not"), pairs(o, "out"), words(o, "left"),
        )
        private fun pairs(some: List<Pair<String, String>>) = JSONArray(some.flatMap { listOf(it.first, it.second) })
        private fun words(o: JSONObject, name: String) = o.optJSONArray(name)?.let { a -> List(a.length(), a::getString) }.orEmpty()
        private fun pairs(o: JSONObject, name: String) = words(o, name).chunked(2) { it[0] to it[1] }
    }
}
