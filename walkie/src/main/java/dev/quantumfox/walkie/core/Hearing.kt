package dev.quantumfox.walkie.core

/**
 * Whether somebody is heard aloud as they speak. Heard or not, it is in the voice notes
 * afterwards.
 *
 * With everybody muted, coming to somebody's talk window is how to hear them, and only them.
 * Otherwise the phone being on silent counts for nothing while the app is on the screen.
 */
fun heardAloud(personMuted: Boolean, allMuted: Boolean, theirWindowShowing: Boolean, appShowing: Boolean, phoneSilent: Boolean): Boolean =
    !personMuted && if (allMuted) theirWindowShowing else appShowing || !phoneSilent

/**
 * Whether somebody's video is shown while they are still recording it. Shown or not, it is kept
 * like any other. That everybody is muted does not count: their talk window has to be open anyway,
 * and that is how to hear them then.
 *
 * [otherSpeaking]: somebody is being heard who is not the one who sends it.
 */
fun watchLive(
    switchOn: Boolean, personMuted: Boolean, theirTalkWindowShowing: Boolean, photoOpen: Boolean,
    micOpen: Boolean, inCall: Boolean, otherSpeaking: Boolean,
): Boolean = switchOn && theirTalkWindowShowing && !personMuted && !photoOpen && !micOpen && !inCall && !otherSpeaking
