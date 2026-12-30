package dev.quantumfox.walkie.core

/**
 * How a voice is sent, from the least the network can carry to the best it can sound.
 *
 * Tor moves everything in cells of 514 bytes, and a packet sent on its own fills one
 * however small it is. So a lower bitrate saves nothing by itself: the packets also have
 * to travel together, [perWrite] at a time, which is what makes the lower settings light.
 * The price is a little more delay. Each is chosen so that one write fits in one cell.
 *
 * Every packet of a setting is the same size; see VoiceEncoder for why that matters.
 */
enum class Quality(
    val code: Byte, val rate: Int, val bitrate: Int, val perWrite: Int,
    /** What a phone really sends while talking, Tor and all, as measured. */
    val lineKbit: Int,
) {
    SAVER(1, 16_000, 8_000, 6, 20),
    STANDARD(2, 16_000, 16_000, 3, 35),
    HIGH(3, 24_000, 24_000, 2, 45),
    HD(4, 48_000, 56_000, 1, 90);

    /** Sound in one packet. */
    val samples get() = rate * PACKET_MS / 1000

    companion object {
        const val PACKET_MS = 60
        fun of(code: Byte) = entries.firstOrNull { it.code == code }
    }
}
