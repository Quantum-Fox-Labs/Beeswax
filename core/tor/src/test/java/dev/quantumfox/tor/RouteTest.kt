package dev.quantumfox.tor

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class RouteTest {
    private val kept = HashMap<String, String>()
    private var now = 1_000_000L
    private fun finder() = RouteFinder(kept::get, kept::put) { now }

    private fun RouteFinder.next(kind: String) = order(kind).first()

    @Test fun `each way is tried once, fastest first, then round again`() {
        val finder = finder()
        val tried = List(5) { finder.next("wifi").also(finder::failed) }
        assertThat(tried).containsExactly(Route.DIRECT, Route.OBFS4, Route.SNOWFLAKE, Route.MEEK, Route.DIRECT).inOrder()
    }

    @Test fun `with no way through the pauses grow, to two minutes at most`() {
        val pauses = List(400) { pauseMs(it) }
        assertThat(pauses.first()).isEqualTo(5_000)
        assertThat(pauses).isInOrder()
        assertThat(pauses.last()).isEqualTo(120_000)
    }

    @Test fun `every way is in the race once, and one that just failed goes last`() {
        val finder = finder()
        assertThat(finder.order("wifi")).isEqualTo(RouteFinder.ORDER)
        finder.worked("wifi", Route.SNOWFLAKE)
        assertThat(finder.order("wifi")).containsExactly(Route.SNOWFLAKE, Route.DIRECT, Route.OBFS4, Route.MEEK).inOrder()
        finder.failed(Route.SNOWFLAKE)
        assertThat(finder.order("wifi")).containsExactly(Route.DIRECT, Route.OBFS4, Route.MEEK, Route.SNOWFLAKE).inOrder()
    }

    @Test fun `what worked comes first next time, on that kind of network only`() {
        finder().worked("wifi", Route.SNOWFLAKE)
        val later = finder()
        assertThat(later.next("mobile")).isEqualTo(Route.DIRECT)
        assertThat(later.next("wifi")).isEqualTo(Route.SNOWFLAKE)
        later.failed(Route.SNOWFLAKE)
        assertThat(later.next("wifi")).isEqualTo(Route.DIRECT)
    }

    @Test fun `what worked is forgotten after half a day, however often it is used`() {
        finder().worked("wifi", Route.MEEK)
        now += RouteFinder.GOOD_FOR_MS - 1
        finder().worked("wifi", Route.MEEK)
        assertThat(finder().next("wifi")).isEqualTo(Route.MEEK)
        now += 2
        assertThat(finder().next("wifi")).isEqualTo(Route.DIRECT)
    }

    @Test fun `asked to look afresh, it starts from the fastest`() {
        val finder = finder()
        finder.worked("wifi", Route.MEEK)
        finder.failed(Route.DIRECT)
        finder.forget("wifi")
        assertThat(finder.next("wifi")).isEqualTo(Route.DIRECT)
    }

    @Test fun `something unreadable on disk is ignored`() {
        for (bad in listOf("", "MEEK", "MEEK x", "GONE 1", "AUTO $now")) {
            kept["wifi"] = bad
            assertThat(finder().next("wifi")).isEqualTo(Route.DIRECT)
        }
    }

    @Test fun `direct asks for no bridges and the others name the program`() {
        assertThat(Route.DIRECT.config("/x")).isEmpty()
        for (route in listOf(Route.OBFS4, Route.SNOWFLAKE, Route.MEEK)) {
            val lines = route.config("/x").trim().lines()
            assertThat(lines).contains("UseBridges 1")
            assertThat(lines.single { it.startsWith("ClientTransportPlugin") }).endsWith("exec /x/liblyrebird.so")
            assertThat(lines.count { it.startsWith("Bridge ") }).isEqualTo(route.bridges.size)
            assertThat(route.bridges).isNotEmpty()
        }
    }

    @Test fun `an address tor has given up on is told from one it is working on`() {
        val circuits = """
            circuit-status=
            3 BUILT ${'$'}AA~a,${'$'}BB~b BUILD_FLAGS=IS_INTERNAL PURPOSE=HS_SERVICE_INTRO HS_STATE=HSSI_ESTABLISHED REND_QUERY=one TIME_CREATED=x
            4 LAUNCHED BUILD_FLAGS=IS_INTERNAL PURPOSE=HS_SERVICE_INTRO HS_STATE=HSSI_CONNECTING REND_QUERY=two TIME_CREATED=x
            5 BUILT ${'$'}AA~a PURPOSE=HS_SERVICE_REND HS_STATE=HSSR_JOINED REND_QUERY=three TIME_CREATED=x
        """.trimIndent()
        assertThat(withoutIntroductions(circuits, setOf("one", "two", "three", "four"))).containsExactly("three", "four")
        assertThat(withoutIntroductions("circuit-status=", setOf("one"))).containsExactly("one")
        assertThat(withoutIntroductions(circuits, emptySet())).isEmpty()
    }

    @Test fun `only relays with an open connection are named`() {
        val a = "$" + "A1".repeat(20); val b = "$" + "B2".repeat(20)
        assertThat(openRelays("orconn-status=\n$a~one CONNECTED\n$b~two LAUNCHED\n$a~one CONNECTED")).containsExactly(a)
        assertThat(openRelays("orconn-status=$b CONNECTED")).containsExactly(b)
        assertThat(openRelays("orconn-status=")).isEmpty()
    }

    @Test fun `trying with nothing open is noticed, and one connection settles it`() {
        val lines = Lines()
        fun event(status: String, id: Int) = lines.event("ORCONN \$AB~x $status NCIRCS=1 ID=$id".split(' '))
        event("LAUNCHED", 1); assertThat(lines.wanting.value).isTrue()
        event("FAILED", 1); assertThat(lines.wanting.value).isTrue()
        event("LAUNCHED", 2); event("CONNECTED", 2); assertThat(lines.wanting.value).isFalse()
        event("LAUNCHED", 3); assertThat(lines.wanting.value).isFalse()
        event("CLOSED", 2); assertThat(lines.wanting.value).isFalse()
        event("LAUNCHED", 4); assertThat(lines.wanting.value).isTrue()
    }
}
