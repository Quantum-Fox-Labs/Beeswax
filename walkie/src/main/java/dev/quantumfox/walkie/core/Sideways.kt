package dev.quantumfox.walkie.core

import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * How the phone is held, as the screen would be turned if it went along with it: 0, 90, 180 or 270. [tilt] is what the sensor
 * says, clockwise from the way the phone is meant to be held, or -1 while it lies flat; then it is as [before]. It takes more
 * than half of a quarter turn to leave the one before, so that a phone held askew does not go to and fro.
 */
fun heldTurn(tilt: Int, before: Int?): Int? {
    if (tilt !in 0..359) return before
    val nearest = (360 - (tilt + 45) / 90 * 90 % 360) % 360
    if (before == null) return nearest
    val off = abs((tilt + before + 540) % 360 - 180)
    return if (off <= STAYS_WITHIN) before else nearest
}

/**
 * How large a picture is to be shown in a box. An upright one is seen whole. A wide one fills the box, and what is too much is
 * cut off on both sides alike, but a little less than half of it is always seen: in the long low box of a tablet something stays free beside it.
 */
fun shownIn(boxWidth: Int, boxHeight: Int, width: Int, height: Int): Pair<Int, Int> {
    val across = boxWidth.toFloat() / width
    val down = boxHeight.toFloat() / height
    val whole = minOf(across, down)
    val by = if (width > height) minOf(maxOf(across, down), whole / LEAST_SHOWN) else whole
    return (width * by).roundToInt() to (height * by).roundToInt()
}

private const val STAYS_WITHIN = 60
private const val LEAST_SHOWN = .45f
