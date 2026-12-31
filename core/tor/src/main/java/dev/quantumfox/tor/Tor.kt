package dev.quantumfox.tor

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Process
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.merge
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.mapNotNull
import kotlinx.coroutines.flow.transformLatest
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/** How Tor is doing, in the order it normally goes. */
sealed interface TorState {
    data object Off : TorState
    /** [slow]: nothing has moved for a while, and nothing else will be tried unasked. */
    data class Starting(val percent: Int, val route: Route = Route.DIRECT, val slow: Boolean = false) : TorState
    /** Running, but the phone itself has no network. */
    data object NoNetwork : TorState
    /** Usable. [run] changes each time Tor is restarted, when onions need publishing again. */
    data class Online(val run: Int, val route: Route = Route.DIRECT) : TorState
    /** It stopped or would not start. It is being tried again. */
    data class Failed(val reason: String) : TorState
}

/** An onion address this phone answers on, and the key that makes it ours. */
class Onion(val address: String, val privateKey: String)

/**
 * One Tor for the whole process. While [Route.AUTO] is looking for a way through there can
 * be several for a moment, one for each way; the first to get there is kept.
 *
 * [start] keeps it running until [stop]: if Tor dies it is started again, waiting longer
 * each time. The phone's network coming and going is passed on to Tor, which would
 * otherwise sit on dead connections for minutes. Where the old network still works when the
 * phone takes to a new one, nothing is cut: see [Run.moveOver].
 */
@OptIn(ExperimentalCoroutinesApi::class)
class Tor private constructor(private val context: Context) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lifecycle = Mutex()
    private var supervisor: Job? = null

    private val _state = MutableStateFlow<TorState>(TorState.Off)
    val state: StateFlow<TorState> = _state.asStateFlow()

    private val _announced = MutableStateFlow<Set<String>>(emptySet())
    /** Onion addresses of ours that Tor's directory has accepted, so others can find them. */
    val announced: StateFlow<Set<String>> = _announced.asStateFlow()

    /**
     * What the phone is using. A VPN stays the same network to an app while the one beneath it
     * changes, which can leave every connection dead without a word; so [beneath] is part of it.
     */
    private data class Here(val network: Network, val vpn: Boolean, val beneath: String)
    private val network = MutableStateFlow<Here?>(null)
    /** Every network that still works. Android keeps the one it is leaving for about half a minute. */
    private val usable = MutableStateFlow<Set<Network>>(emptySet())
    /** Those on which Android has reached the internet. It cannot on some that work, so this is only a hint. */
    private val online = MutableStateFlow<Set<Network>>(emptySet())

    private val _moves = MutableStateFlow(0)
    /**
     * Counts the moves to another network that cut nothing. Connections made from now on use
     * the new network; those from before still work, but only until the old one is gone.
     */
    val moves: StateFlow<Int> = _moves.asStateFlow()
    @Volatile private var control: TorControl? = null
    private var runs = 0

    private val prefs = context.getSharedPreferences("tor", Context.MODE_PRIVATE)
    private val _route = MutableStateFlow(Route.named(prefs.getString(ROUTE, null)) ?: Route.AUTO)
    /** What was chosen. What is in use, when that is [Route.AUTO], is in [state]. */
    val route: StateFlow<Route> = _route.asStateFlow()
    private val finder = RouteFinder(
        recall = { prefs.getString(WORKED + it, null) },
        remember = { kind, what -> prefs.edit().putString(WORKED + kind, what).apply() },
    )

    /** Counts the choices, so that choosing the same again is seen too: it means "try again". */
    private val asked = MutableStateFlow(0)

    /** At once: a running Tor is started again. [Route.AUTO] then looks for the best way afresh. */
    fun choose(route: Route) {
        prefs.edit().putString(ROUTE, route.name).apply()
        finder.forget(networkKind())
        _route.value = route
        asked.update { it + 1 }
    }

    suspend fun start() = lifecycle.withLock {
        if (supervisor?.isActive == true) return@withLock
        _state.value = TorState.Starting(0, _route.value)
        supervisor = scope.launch { superviseTor() }
    }

    suspend fun stop() = lifecycle.withLock {
        supervisor?.cancelAndJoin()
        supervisor = null
        _state.value = TorState.Off
    }

    /**
     * Answer on an onion address, sending its connections to [localPort] on this phone.
     * A null [privateKey] makes a new address. It lasts until this Tor run ends.
     */
    suspend fun publish(privateKey: String?, port: Int, localPort: Int): Onion = withContext(Dispatchers.IO) {
        publishing.withLock {
            val key = privateKey ?: "NEW:ED25519-V3"
            val reply = requireControl().command("ADD_ONION $key Port=$port,127.0.0.1:$localPort")
            val id = reply.value("ServiceID") ?: throw IOException("Tor gave no address")
            val onion = Onion("$id.onion", privateKey ?: reply.value("PrivateKey") ?: throw IOException("Tor gave no key"))
            published[id] = Published(onion.privateKey, "Port=$port,127.0.0.1:$localPort", System.nanoTime())
            onion
        }
    }

    suspend fun unpublish(address: String): Unit = withContext(Dispatchers.IO) {
        val id = address.removeSuffix(".onion")
        publishing.withLock {
            published -= id
            runCatching { requireControl().command("DEL_ONION $id") }
        }
        _announced.update { it - address }
    }

    private class Published(val key: String, val where: String, val at: Long)
    /** What this Tor answers on. Touched under [publishing] only. */
    private val published = HashMap<String, Published>()
    private val publishing = Mutex()

    /**
     * Publish again whatever Tor has stopped keeping reachable.
     *
     * Tor makes only so many attempts at it in five minutes. A few changes of network use
     * them up, and then it does nothing until the five minutes are over, while nobody can
     * call. For an address newly given to it the count starts afresh. Connections that are
     * open stay open.
     */
    private suspend fun revive(run: Run) {
        val tor = run.control ?: return
        fun silent(): Set<String> {
            val status = tor.command("GETINFO circuit-status").lines.joinToString("\n")
            val settled = System.nanoTime() - SETTLE_MS * 1_000_000
            return withoutIntroductions(status, published.filterValues { it.at < settled }.keys)
        }
        publishing.withLock {
            // Asked twice, as there can be a moment between one attempt and the next.
            val before = silent().ifEmpty { return }
            delay(2_000)
            for (id in silent() intersect before) {
                if (run.lines.wanting.value) return
                val was = published[id] ?: continue
                Log.i(TAG, "Publishing an address again")
                tor.command("DEL_ONION $id")
                tor.command("ADD_ONION ${was.key} ${was.where}")
                published[id] = Published(was.key, was.where, System.nanoTime())
            }
        }
    }

    /** Blocking. See [Socks5.connect] for [isolation] and [opened]. */
    fun dial(
        address: String,
        port: Int,
        isolation: String,
        timeoutMs: Int = 40_000,
        opened: (Socket) -> Unit = {},
    ): Socket {
        // Asked every time: Tor picks a new SOCKS port whenever its network is switched
        // off and on, which happens on every change of Wi-Fi.
        val listeners = requireControl().command("GETINFO net/listeners/socks").value("net/listeners/socks")
        val proxyPort = listeners?.substringBefore(' ')?.trim('"')?.substringAfterLast(':')?.toIntOrNull()
            ?: throw IOException("Tor is not accepting connections")
        return Socks5.connect(proxyPort, address, port, isolation, timeoutMs, opened)
    }

    /** Somebody is looking: a pause because nothing gets through ends now. What runs is left alone. */
    fun hurry() { nudges.update { it + 1 } }
    private val nudges = MutableStateFlow(0)

    /**
     * Forget what Tor remembers about onion addresses it could not reach.
     *
     * Without this, a phone that was off for a while stays unreachable after it is back:
     * Tor keeps the old directions to it, and will not ask the same directory again for
     * up to a quarter of an hour. Open connections are not disturbed.
     */
    fun forgetLookups() {
        runCatching { requireControl().command("SIGNAL NEWNYM") }
    }

    private fun requireControl(): TorControl = control ?: throw IOException("Tor is not running")

    // ---- keeping it running ----

    private suspend fun superviseTor() {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val callback = object : ConnectivityManager.NetworkCallback() {
            // Always follows straight after a network becomes available.
            override fun onCapabilitiesChanged(n: Network, about: NetworkCapabilities) { network.update { here(n, about, it) } }
            override fun onLost(n: Network) { network.update { if (it?.network == n) null else it } }
        }
        val every = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(n: Network) { usable.update { it + n } }
            override fun onCapabilitiesChanged(n: Network, about: NetworkCapabilities) {
                val has = about.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                online.update { if (has) it + n else it - n }
            }
            override fun onLost(n: Network) { usable.update { it - n }; online.update { it - n } }
        }
        fun unregister() {
            runCatching { connectivity.unregisterNetworkCallback(callback) }
            runCatching { connectivity.unregisterNetworkCallback(every) }
        }
        try {
            while (true) {
                network.value = connectivity.activeNetwork?.let { n -> connectivity.about(n)?.let { here(n, it, null) } }
                usable.value = emptySet()
                // Known from the start, or it would seem to have just come on.
                online.value = setOfNotNull(connectivity.activeNetwork?.takeIf {
                    connectivity.about(it)?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
                })
                try {
                    connectivity.registerNetworkCallback(
                        NetworkRequest.Builder().addCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), every,
                    )
                    connectivity.registerDefaultNetworkCallback(callback)
                    break
                } catch (e: RuntimeException) {
                    // Some versions of Android refuse now and then for no reason of ours.
                    Log.w(TAG, "Android would not say what network there is: ${e.javaClass.simpleName}")
                    unregister()
                    _state.value = TorState.Failed("no word about the network")
                    delay(5_000)
                }
            }
            var wait = 2_000L
            var inVain = 0
            while (true) {
                val startedAt = System.nanoTime()
                val choice = asked.value
                val chosen = _route.value
                fun now() = listOf(asked.value, network.value, online.value, nudges.value)
                val was = now()
                try {
                    connect(choice, chosen)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: OtherRoute) {
                    Log.i(TAG, "Starting over: ${e.message}")
                    wait = 2_000L
                    if (e is NoWay) {
                        _state.value = TorState.Failed(if (e.ran) "nothing got through" else "Tor does not start")
                        // Four of them all night long would only empty the battery. Whatever could make a difference ends the pause.
                        // A change during the last round has not been tried from the start either.
                        if (withTimeoutOrNull(pauseMs(inVain++)) { merge(asked, network, online, nudges).first { now() != was } } != null || now() != was) inVain = 0
                    } else inVain = 0
                    continue
                } catch (t: Throwable) {
                    Log.w(TAG, "Tor stopped: ${t.message}")
                    _state.value = TorState.Failed(t.message ?: t.javaClass.simpleName)
                    inVain = 0
                }
                if (System.nanoTime() - startedAt > 60_000_000_000L) wait = 2_000L
                withTimeoutOrNull(wait) { asked.first { it != choice } }
                wait = (wait * 2).coerceAtMost(60_000L)
            }
        } finally {
            unregister()
        }
    }

    /** Over because Tor is to be reached another way, not because anything broke. */
    private open class OtherRoute(why: String) : IOException(why)
    /** Every way was tried. [ran]: at least one of them was a Tor that ran, so it is the network. */
    private class NoWay(val ran: Boolean) : OtherRoute("nothing got through")

    /** Some phones with Android 11 refuse now and then for no reason of ours. What is not known here comes by the callbacks. */
    private fun ConnectivityManager.about(n: Network) = try { getNetworkCapabilities(n) } catch (_: SecurityException) { null }

    private fun here(n: Network, about: NetworkCapabilities, before: Here?): Here {
        if (!about.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) return Here(n, false, "")
        val beneath = listOf(
            NetworkCapabilities.TRANSPORT_WIFI, NetworkCapabilities.TRANSPORT_CELLULAR, NetworkCapabilities.TRANSPORT_ETHERNET,
        ).filter(about::hasTransport).joinToString()
        // Between two networks there can be none for a moment.
        return Here(n, true, beneath.ifEmpty { before?.takeIf { it.network == n }?.beneath.orEmpty() })
    }

    /** What kind of network it is. What works on one Wi-Fi says little about mobile data. */
    private fun networkKind(): String {
        val connectivity = context.getSystemService(ConnectivityManager::class.java)
        val about = network.value?.network?.let { connectivity.about(it) } ?: return "none"
        return when {
            about.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
            about.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
            about.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "mobile"
            else -> "other"
        }
    }

    /** Get through to Tor and stay until that ends, which throws, or this is cancelled. */
    private suspend fun connect(choice: Int, chosen: Route) {
        val over = CompletableDeferred<IOException>()
        coroutineScope {
            /** Those running, and how far each has got. */
            val racing = MutableStateFlow<Map<Run, Int>>(emptyMap())
            /** The one that got there. */
            val used = MutableStateFlow<Run?>(null)
            val slow = MutableStateFlow(false)
            _announced.value = emptySet()
            publishing.withLock { published.clear() }
            val firstRun = runs
            /** Whether any Tor ran for long enough to be given up on. */
            val ran = MutableStateFlow(false)

            fun begin(route: Route): Run {
                val run = Run(++runs, route)
                racing.update { it + (run to 0) }
                val job = launch(Dispatchers.IO, CoroutineStart.LAZY) {
                    val why = try {
                        run.live { percent -> racing.update { if (run in it) it + (run to percent) else it } }
                    } catch (e: IOException) {
                        e
                    }
                    if (why is OtherRoute) ran.value = true
                    racing.update { it - run }
                    if (chosen != Route.AUTO || used.value === run) over.complete(why) else Log.i(TAG, "${run.route} is out: ${why.message}")
                }
                run.job = job
                job.start()
                return run
            }

            val only = if (chosen == Route.AUTO) null else begin(chosen)
            if (only == null) launch { race(finder.order(networkKind()), racing, used, over, ran) { begin(it) } }

            launch {
                val first = racing.mapNotNull { all -> all.entries.firstOrNull { it.value >= 100 }?.key }.first()
                control = first.control
                used.value = first
                racing.value.keys.filter { it !== first }.forEach { it.job?.cancel() }
                if (first !in racing.value) over.complete(IOException("Tor stopped as it got through"))
            }
            launch {
                combine(racing, network, used, slow) { all, net, winner, stuck ->
                    val ahead = all.maxByOrNull { it.value }
                    when {
                        net == null -> TorState.NoNetwork
                        winner != null -> TorState.Online(winner.number, winner.route)
                        ahead == null -> null
                        else -> TorState.Starting(ahead.value, ahead.key.route, stuck)
                    }
                }.filterNotNull().distinctUntilChanged().collect { _state.value = it }
            }
            // A way that was chosen is stuck to, but it is said when it is getting nowhere.
            // Tor's own word for having got through is never taken back; [Lines] knows better.
            launch {
                val run = only ?: used.filterNotNull().first()
                combine(racing.map { it[run] ?: 0 }.distinctUntilChanged(), network, run.lines.wanting) { percent, net, wanting ->
                    if (net == null || percent >= 100 && !wanting) null else percent
                }.collectLatest { stuckAt ->
                    slow.value = false
                    if (stuckAt == null) return@collectLatest
                    delay(if (chosen == Route.AUTO) maxOf(LOST_MS, run.route.patienceMs / 2) else chosen.patienceMs)
                    if (chosen == Route.AUTO) {
                        finder.failed(run.route)
                        over.complete(OtherRoute("${run.route} no longer gets through"))
                    } else {
                        slow.value = true
                    }
                }
            }
            if (chosen == Route.AUTO) launch {
                combine(used, network) { run, net -> run.takeIf { net != null } }.collectLatest { run ->
                    // Up, and has stayed up: worth starting with next time.
                    // Longer than a move may take: until then the old network can be what works.
                    if (run != null) { delay(MOVE_MS + 4_000); if (!run.lines.wanting.value) finder.worked(networkKind(), run.route) }
                }
            }
            launch {
                combine(used, network) { run, net -> if (net == null) null else run?.to(net) }.collectLatest { now ->
                    // Sooner the first time: after a change of network somebody is waiting.
                    var wait = SETTLE_MS / 3
                    while (now != null) {
                        delay(wait)
                        wait = SETTLE_MS
                        if (now.first.lines.wanting.value) continue
                        try { revive(now.first) } catch (_: IOException) { return@collectLatest }
                        delay(REVIVE_EVERY_MS)
                    }
                }
            }
            if (chosen == Route.AUTO) launch {
                // The internet came on only now, as behind a router that has just been started,
                // and the quickest ways have given up on it already. Then not one of the slow ones.
                var here: Network? = null
                var had = true
                combine(network, online) { net, all -> net?.network to (net?.network in all) }.collect { (net, has) ->
                    val cameOn = net != null && net == here && has && !had
                    here = net
                    had = has
                    if (cameOn && used.value == null && runs > firstRun && racing.value.keys.none { it.route == Route.DIRECT }) {
                        finder.forget(networkKind())
                        over.complete(OtherRoute("the internet has just come on"))
                    }
                }
            }
            launch {
                asked.first { it != choice }
                over.complete(OtherRoute("a choice was made"))
            }
            try {
                over.await()
            } finally {
                control = null
                _announced.value = emptySet()
                // The scope does not end before each Tor has exited and left its folder free.
                coroutineContext.cancelChildren()
            }
        }
        throw over.await()
    }

    /**
     * Start with the best bet, and bring in the others when nothing has moved for a moment.
     * On a network that blocks nothing the first is through before that, and stays alone.
     */
    private suspend fun race(
        order: List<Route>,
        racing: StateFlow<Map<Run, Int>>,
        used: StateFlow<Run?>,
        over: CompletableDeferred<IOException>,
        ran: StateFlow<Boolean>,
        begin: (Route) -> Unit,
    ) = coroutineScope {
        val watching = launch {
            // One that stands still for long is not coming.
            val watched = HashSet<Run>()
            racing.collect { all ->
                (all.keys - watched).forEach { run ->
                    watched += run
                    launch {
                        combine(racing.map { it[run] }.distinctUntilChanged(), network) { percent, net -> percent.takeIf { net != null } }
                            .collectLatest { if (it != null && it < 100) { delay(run.route.patienceMs); run.stalled.complete(Unit) } }
                    }
                }
            }
        }
        val waves = listOf(order.take(1), order.drop(1).take(2), order.drop(3))
        val racers = launch {
            waves.forEachIndexed { i, wave ->
                wave.forEach(begin)
                if (i < waves.lastIndex) {
                    // Any step by any of them starts the wait again.
                    combine(racing.map { it.values.sum() }.distinctUntilChanged(), network) { sum, net -> sum to net }
                        .transformLatest { (_, net) -> if (net != null) { delay(HEAD_START_MS[i]); emit(Unit) } }
                        .first()
                }
            }
            racing.first { it.isEmpty() }
            // Most likely there was no internet behind the network. That says nothing about
            // the ways, and the slow ones must not be left in front when it is back.
            finder.forget(networkKind())
            over.complete(NoWay(ran.value))
        }
        used.filterNotNull().first()
        racers.cancel()
        watching.cancel()
    }

    /** One Tor program, reaching the network by [route]. */
    private inner class Run(val number: Int, val route: Route) {
        @Volatile var job: Job? = null
        @Volatile var control: TorControl? = null
        val lines = Lines()
        /** Told to give up. */
        val stalled = CompletableDeferred<Unit>()

        @Volatile private var up = false
        /** Told to keep off some relays; see [moveOver]. */
        @Volatile private var avoiding = false

        /**
         * To the phone's new network without cutting what still runs over [old]. False if that
         * cannot be done, and everything has to be cut and made afresh.
         *
         * A connection stays on the network it was made on, and Tor puts everything it can on
         * the one connection it has to its first relay. So it is told to keep off that relay
         * for now: it turns to the next on its own short list, over the new network. Bridges
         * have no such list, so there it is always the hard way. So it is when a VPN comes or
         * goes, as nothing may be left running outside one that was just turned on.
         */
        private suspend fun moveOver(tor: TorControl, old: Here, new: Here): Boolean {
            val same = old.network == new.network
            fun lasts(all: Set<Network>) = same || !old.vpn && !new.vpn && old.network in all
            if (!up || route.bridges.isNotEmpty() || !lasts(usable.value)) return false
            val leaving = lines.open.value
            val relays = openRelays(tor.command("GETINFO orconn-status").lines.joinToString("\n"))
            if (leaving.isEmpty() || relays.isEmpty()) return false
            avoiding = true
            tor.command("SETCONF ExcludeNodes=" + relays.joinToString(","))
            val there = withTimeoutOrNull(MOVE_MS) {
                combine(lines.open, usable) { open, all -> if ((open - leaving).isNotEmpty()) true else if (!lasts(all)) false else null }
                    .filterNotNull().first()
            }
            if (there != true) return false
            Log.i(TAG, "Moved to another network without a cut")
            publishAgain(tor)
            _moves.update { it + 1 }
            // Not before the old connections are gone, or Tor would go back to using them.
            lines.open.first { open -> open.none { it in leaving } }
            tor.command("RESETCONF ExcludeNodes")
            avoiding = false
            return true
        }

        /** Start it and stay until it ends, answering why. Gone altogether when this returns. */
        suspend fun live(onPercent: (Int) -> Unit): IOException {
            val binary = File(context.applicationInfo.nativeLibraryDir, "libtor.so")
            if (!binary.exists()) throw IOException("The Tor program is missing from this build")
            val dir = folder(route).apply { mkdirs() }
            shareWhatIsKnown(dir)
            val cookie = File(dir, "control_auth_cookie").apply { delete() }
            val portFile = File(dir, "control_port").apply { delete() }
            val config = File(dir, "torrc").apply { writeText(route.config(context.applicationInfo.nativeLibraryDir)) }
            val defaults = File(dir, "torrc-defaults").apply { writeText("") }

            val process = ProcessBuilder(
                binary.path,
                "-f", config.path,
                "--defaults-torrc", defaults.path,
                "--DataDirectory", dir.path,
                "--ControlPort", "auto",
                "--ControlPortWriteToFile", portFile.path,
                "--CookieAuthentication", "1",
                "--CookieAuthFile", cookie.path,
                // Extended errors say which step of finding an onion failed.
                // Any app on the phone can find this port, so it leads to onion addresses only.
                "--SocksPort", "auto ExtendedErrors OnionTrafficOnly",
                // After a day with nothing to do Tor goes to sleep, and would still be asleep when
                // next started. Nothing here would wake it before it has said that it is up.
                "--DormantCanceledByStartup", "1",
                // The usual one asks the system about each connection many times a second, which
                // Android does not allow an app. This is the same without asking.
                "--Schedulers", "KISTLite",
                "--DisableNetwork", "1",
                "--AvoidDiskWrites", "1",
                "--SafeLogging", "1",
                "--Log", "warn stdout",
                // Tor leaves on its own if this process dies without saying goodbye.
                "--__OwningControllerProcess", Process.myPid().toString(),
            ).directory(dir).redirectErrorStream(true).apply { environment()["HOME"] = dir.path }.start()

            val ended = CompletableDeferred<IOException>()
            var lastLine = ""
            thread(name = "tor-output", isDaemon = true) {
                // Has to be read: a full pipe would stop Tor in its tracks.
                runCatching { process.inputStream.bufferedReader().forEachLine { lastLine = it } }
                val code = runCatching { process.waitFor() }.getOrDefault(-1)
                ended.complete(IOException("Tor exited ($code) $lastLine"))
            }

            var socket: Socket? = null
            val job = SupervisorJob()
            try {
                val port = waitForPort(portFile, cookie, ended)
                socket = Socket().apply { connect(InetSocketAddress("127.0.0.1", port), 5_000) }
                val tor = TorControl(
                    socket.getInputStream(), socket.getOutputStream(),
                    onEvent = { onEvent(it, lines) { percent -> if (percent >= 100) up = true; onPercent(percent) } },
                    onClosed = { ended.complete(IOException("Tor closed its control connection")) },
                )
                control = tor
                tor.command("AUTHENTICATE " + cookie.readBytes().joinToString("") { "%02X".format(it) })
                tor.command("TAKEOWNERSHIP")
                tor.command("SETEVENTS STATUS_CLIENT HS_DESC ORCONN")

                val watching = CoroutineScope(Dispatchers.IO + job)
                watching.launch { stalled.await(); ended.complete(OtherRoute("standing still")) }
                watching.launch {
                    try {
                        var was: Here? = null
                        network.collectLatest { current ->
                            val old = was
                            was = current
                            if (old != null && current != null && moveOver(tor, old, current)) return@collectLatest
                            if (avoiding) { tor.command("RESETCONF ExcludeNodes"); avoiding = false }
                            // Off first even when moving from one network straight to another:
                            // that is what makes Tor drop the connections it had.
                            tor.command("SETCONF DisableNetwork=1")
                            lines.reset()
                            if (current != null) {
                                tor.command("SETCONF DisableNetwork=0")
                                // After a day without a network it has gone to sleep, and would not even try.
                                try { tor.command("SIGNAL ACTIVE") } catch (e: IOException) { Log.i(TAG, "Not woken: ${e.message}") }
                            }
                        }
                    } catch (e: IOException) {
                        ended.complete(IOException("Lost touch with Tor: ${e.message}"))
                    }
                }
                return ended.await()
            } finally {
                withContext(NonCancellable) {
                    job.cancelAndJoin()
                    runCatching { socket?.close() } // Tor owns itself to this connection, so it leaves too
                    process.destroy()
                    // Not until it has gone may another be started here: it takes its port file
                    // with it, and by then that could be the next one's.
                    withContext(Dispatchers.IO) {
                        if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly().waitFor(2, TimeUnit.SECONDS)
                    }
                }
            }
        }
    }

    /** Take every address down and put it up again, on whatever Tor would use now. Open connections stay. */
    private suspend fun publishAgain(tor: TorControl) {
        val ids = publishing.withLock {
            for ((id, was) in published.toMap()) {
                _announced.update { it - "$id.onion" }
                tor.command("DEL_ONION $id")
                tor.command("ADD_ONION ${was.key} ${was.where}")
                published[id] = Published(was.key, was.where, System.nanoTime())
            }
            published.keys.map { "$it.onion" }
        }
        // The first directory has it; give the others, one of which will be asked, a moment.
        if (ids.isNotEmpty() && withTimeoutOrNull(MOVE_MS) { announced.first { it.containsAll(ids) } } != null) delay(1_000)
    }

    /** Two Tors cannot share a folder. What each keeps there, such as its first relay, lasts between runs. */
    private fun folder(route: Route) =
        File(context.noBackupFilesDir, if (route == Route.DIRECT) "tor" else "tor-${route.name.lowercase()}")

    /**
     * The public list of relays is the same whichever way it was fetched, and fetching it is
     * most of the work of a first start. The rest of a folder is about its own way only.
     */
    private fun shareWhatIsKnown(dir: File) {
        val mine = File(dir, RELAYS.first()).lastModified()
        val best = RouteFinder.ORDER.map(::folder).filter { it != dir }.maxByOrNull { File(it, RELAYS.first()).lastModified() } ?: return
        if (File(best, RELAYS.first()).lastModified() <= mine) return
        for (name in RELAYS) runCatching {
            val from = File(best, name)
            if (!from.exists()) return@runCatching
            val copy = File(dir, "$name.copy")
            from.copyTo(copy, overwrite = true)
            copy.setLastModified(from.lastModified())
            copy.renameTo(File(dir, name))
        }
    }

    private suspend fun waitForPort(portFile: File, cookie: File, ended: CompletableDeferred<IOException>): Int {
        repeat(150) {
            if (ended.isCompleted) throw ended.await()
            if (portFile.exists() && cookie.length() == 32L) {
                portFile.readText().trim().substringAfterLast(':').toIntOrNull()?.let { return it }
            }
            delay(100)
        }
        throw IOException("Tor did not start in time")
    }

    private fun onEvent(line: String, lines: Lines, onPercent: (Int) -> Unit) {
        val words = line.split(' ')
        when (words.firstOrNull()) {
            "STATUS_CLIENT" -> if (words.getOrNull(2) == "BOOTSTRAP") {
                words.firstOrNull { it.startsWith("PROGRESS=") }
                    ?.removePrefix("PROGRESS=")?.toIntOrNull()?.let(onPercent)
            }
            "ORCONN" -> lines.event(words)
            "HS_DESC" -> if (words.getOrNull(1) == "UPLOADED") {
                words.getOrNull(2)?.let { id -> _announced.update { it + "$id.onion" } }
            }
        }
    }

    companion object {
        private const val TAG = "QFTor"
        private const val ROUTE = "route"
        private const val WORKED = "worked-"
        /** With nothing moving: how long the first has to itself, then how long before the last joins. */
        private val HEAD_START_MS = longArrayOf(4_000, 10_000)
        /** How long a connection that was up may try in vain to come back before others are tried. */
        private const val LOST_MS = 12_000L
        /** How long a new network has to show that Tor can be reached over it, while the old one still works. */
        private const val MOVE_MS = 8_000L
        private const val SETTLE_MS = 8_000L
        private const val REVIVE_EVERY_MS = 20_000L
        private val RELAYS = listOf("cached-microdesc-consensus", "cached-certs", "cached-microdescs", "cached-microdescs.new")

        @Volatile private var instance: Tor? = null

        fun get(context: Context): Tor = instance ?: synchronized(this) {
            instance ?: Tor(context.applicationContext).also { instance = it }
        }
    }
}
