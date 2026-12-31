package dev.quantumfox.tor

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Ways of reaching Tor. All but [DIRECT] go through a bridge, an entrance that is not on the
 * public list, in a disguise that a network blocking Tor should not recognise.
 *
 * [patienceMs] is how long one may stand still before it counts as not getting through. A
 * step forward starts it again, so a slow connection is not mistaken for a blocked one.
 */
enum class Route(internal val patienceMs: Long = 0, internal val bridges: List<String> = emptyList()) {
    /** Whichever of the others gets through first. */
    AUTO,
    DIRECT(20_000),
    OBFS4(20_000, Bridges.OBFS4),
    SNOWFLAKE(60_000, Bridges.SNOWFLAKE),
    MEEK(60_000, Bridges.MEEK);

    /** The part of Tor's configuration that is about this. [programs] is where lyrebird is. */
    internal fun config(programs: String): String =
        if (bridges.isEmpty()) "" else buildString {
            append("UseBridges 1\n")
            append("ClientTransportPlugin obfs4,snowflake,meek_lite exec $programs/liblyrebird.so\n")
            bridges.forEach { append("Bridge $it\n") }
        }

    companion object {
        internal fun named(name: String?) = entries.firstOrNull { it.name == name }
    }
}

/**
 * What [Route.AUTO] tries, and in which order.
 *
 * First whatever worked last on this kind of network, then the rest from the fastest down.
 * What worked is forgotten after half a day, so that a phone sent round by a slow way on a
 * bad network does not go on using it for ever.
 */
internal class RouteFinder(
    private val recall: (kind: String) -> String?,
    private val remember: (kind: String, what: String) -> Unit,
    private val wallMs: () -> Long = System::currentTimeMillis,
) {
    private val failed = LinkedHashSet<Route>()

    /** All of them, best first. One that has just let us down is left till last. */
    @Synchronized fun order(kind: String): List<Route> {
        if (failed.containsAll(ORDER)) failed.clear()
        return (listOfNotNull(lastOn(kind)) + ORDER).distinct().sortedBy { it in failed }
    }

    @Synchronized fun failed(route: Route) { failed += route }

    @Synchronized fun worked(kind: String, route: Route) {
        failed.clear()
        // The date is that of finding it, not of last using it, or it would never run out.
        if (lastOn(kind) != route) remember(kind, "${route.name} ${wallMs()}")
    }

    @Synchronized fun forget(kind: String) { failed.clear(); remember(kind, "") }

    private fun lastOn(kind: String): Route? {
        val (name, at) = recall(kind)?.split(' ')?.takeIf { it.size == 2 } ?: return null
        val age = wallMs() - (at.toLongOrNull() ?: return null)
        return Route.named(name)?.takeIf { it in ORDER && age in 0..GOOD_FOR_MS }
    }

    companion object {
        val ORDER = listOf(Route.DIRECT, Route.OBFS4, Route.SNOWFLAKE, Route.MEEK)
        const val GOOD_FOR_MS = 12 * 60 * 60_000L
    }
}

/** Before all ways are tried again, once they have been [times] times before without any getting through. */
internal fun pauseMs(times: Int): Long = longArrayOf(5_000, 15_000, 30_000, 60_000, 120_000).let { it[times.coerceIn(it.indices)] }

/**
 * Tor's open connections to the network, from its ORCONN events.
 *
 * Tor says "100%" once and never takes it back, not even after a move to a network that
 * blocks it. What gives that away is that it is trying to connect and has nothing open.
 */
internal class Lines {
    private val _open = MutableStateFlow<Set<String>>(emptySet())
    /** Those that are up, by Tor's own number for each. */
    val open: StateFlow<Set<String>> = _open
    private val _wanting = MutableStateFlow(false)
    val wanting: StateFlow<Boolean> = _wanting

    /** The network was switched off: whatever was being tried is not being tried now. */
    @Synchronized fun reset() { _open.value = emptySet(); _wanting.value = false }

    /** `ORCONN <relay> <status> [REASON=..] [NCIRCS=..] [ID=..]` */
    @Synchronized fun event(words: List<String>) {
        val line = words.firstOrNull { it.startsWith("ID=") } ?: words.getOrNull(1) ?: return
        when (words.getOrNull(2)) {
            "CONNECTED" -> { _open.value += line; _wanting.value = false }
            "LAUNCHED" -> if (_open.value.isEmpty()) _wanting.value = true
            "FAILED", "CLOSED" -> _open.value -= line
        }
    }
}

/** The relays there is an open connection to, from Tor's list: `$<fingerprint>~<name> CONNECTED`. */
internal fun openRelays(status: String): List<String> =
    Regex("""(\$[0-9A-F]{40})\S* CONNECTED""").findAll(status).map { it.groupValues[1] }.distinct().toList()

/**
 * Which of [ids] Tor is not even trying to keep reachable, going by its list of circuits:
 * `<number> <status> [<path>] .. PURPOSE=HS_SERVICE_INTRO .. REND_QUERY=<id> ..`
 */
internal fun withoutIntroductions(circuits: String, ids: Set<String>): Set<String> {
    val kept = circuits.lineSequence().map { it.split(' ') }
        .filter { "PURPOSE=HS_SERVICE_INTRO" in it }
        .mapNotNull { words -> words.firstOrNull { it.startsWith("REND_QUERY=") }?.removePrefix("REND_QUERY=") }
        .toSet()
    return ids - kept
}
