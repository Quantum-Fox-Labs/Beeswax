package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.json.JSONObject
import org.junit.Test

class ErrandsTest {
    private val some = Errands(listOf("c", "d"), listOf("a"), listOf("u"), listOf("b" to "FULL"), listOf("x" to "content://x"), listOf("y"))

    @Test fun `it is the same after it was written down`() {
        assertThat(Errands.fromJson(JSONObject(some.toJson().toString()))).isEqualTo(some)
        assertThat(Errands.fromJson(JSONObject())).isEqualTo(Errands())
    }

    @Test fun `what was cut off counts as not saved`() {
        val now = some.cutOff("CUT_OFF")
        assertThat(now.ahead).isEmpty()
        assertThat(now.not).containsExactly("b" to "FULL", "c" to "CUT_OFF", "d" to "CUT_OFF").inOrder()
    }

    @Test fun `nothing is said while there is more to come`() {
        assertThat(some.toTell).isFalse()
        assertThat(some.copy(ahead = emptyList()).toTell).isTrue()
        assertThat(Errands(out = some.out).toTell).isFalse()
        assertThat(Errands(out = some.out).none).isFalse()
        assertThat(Errands().none).isTrue()
    }

    @Test fun `what came while the last was being read is still to be told`() {
        val read = Errands(saved = listOf("a"), not = listOf("b" to "FULL"))
        val now = read.copy(saved = listOf("a", "a"), left = listOf("z"))
        assertThat(now.after(read)).isEqualTo(Errands(saved = listOf("a"), left = listOf("z")))
        assertThat(read.after(read).none).isTrue()
    }
}
