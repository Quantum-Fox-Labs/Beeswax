package dev.quantumfox.walkie.core

import com.google.common.truth.Truth.assertThat
import org.junit.Test

class HearingLiveTest {
    /** In the order of the parameters. */
    private fun live(b: List<Boolean>) = watchLive(b[0], b[1], b[2], b[3], b[4], b[5], b[6])

    @Test fun `a video is shown live only when everything is as it should be`() {
        val right = listOf(true, false, true, false, false, false, false)
        for (n in 0 until 128) {
            val now = List(7) { n shr it and 1 == 1 }
            assertThat(live(now)).isEqualTo(now == right)
        }
    }

    @Test fun `each condition by its name`() {
        fun live(
            switchOn: Boolean = true, personMuted: Boolean = false, theirTalkWindowShowing: Boolean = true, photoOpen: Boolean = false,
            micOpen: Boolean = false, inCall: Boolean = false, otherSpeaking: Boolean = false,
        ) = watchLive(
            switchOn = switchOn, personMuted = personMuted, theirTalkWindowShowing = theirTalkWindowShowing, photoOpen = photoOpen,
            micOpen = micOpen, inCall = inCall, otherSpeaking = otherSpeaking,
        )
        assertThat(live()).isTrue()
        assertThat(live(switchOn = false)).isFalse()
        assertThat(live(personMuted = true)).isFalse()
        assertThat(live(theirTalkWindowShowing = false)).isFalse()
        assertThat(live(photoOpen = true)).isFalse()
        assertThat(live(micOpen = true)).isFalse()
        assertThat(live(inCall = true)).isFalse()
        assertThat(live(otherSpeaking = true)).isFalse()
    }
}
