package dev.quantumfox.walkie.core

import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.io.ByteArrayOutputStream
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

enum class FrameType(val code: Byte) {
    /** Body: the sender's clock from a random start, eight bytes, which comes back unread in the [PONG]. */
    PING(1), PONG(2),
    /** Body: the note's id, its quality, and when it was spoken by the speaker's clock. */
    VOICE_START(3),
    /** Body: one Opus packet. */
    VOICE(4),
    /** Body: how many packets there were, so that the other end knows if it has them all. */
    VOICE_END(5),
    /** This channel is over: forget it. */
    BURN(6), BURNED(7),

    // The notes. A line that drops takes with it whatever was on its way, so what is
    // missing is asked for on the next one. See WalkieEngine, "whole notes".
    /** Body: id, packets in all, quality, how long ago it was spoken. "Do you have this?" */
    NOTE_OFFER(8),
    /** Body: id, packets held, or -1 for "gone, and not wanted". */
    NOTE_HAVE(9),
    /** Body: id, number of the first packet, 1 if an answer is wanted, then packets, each after its length. */
    NOTE_PART(10),
    /** Body: id. Answered with a [NOTE_HAVE] of -1. */
    NOTE_BURN(11),
    // 12 was the dial in an early version, when it was shared. Not to be used again.

    // An earlier version passes over these two, so nothing answers a ring there.
    /** Body: 1 to start ringing, 0 to stop. */
    RING(13),
    /** Body: 0 when the ring has arrived, whether or not it makes a sound; 1 when somebody has come to it. */
    RING_ANSWER(14),

    /**
     * "Call me again, this line will not last": from the phone that is called, when it has moved
     * to another network. An older version passes over it, and calls when the line has gone.
     */
    CALL_AGAIN(15),

    // Pictures. An earlier version passes over all three, and so does one that knows them between contacts only.
    /** Body: the mark of the sender's own picture, or of the group's from its host, or nothing when there is none. Said on every new line. */
    PICTURE_IS(16),
    /** Body: that mark. "I do not have it yet." */
    PICTURE_WANT(17),
    /** Body: the mark, how many bytes the picture has in all, then the next of them. */
    PICTURE_PART(18),

    /**
     * Body: id, packets in all, how long ago it was recorded, how long it runs. The rest goes as
     * for a [NOTE_OFFER], with the file for the sound. A type of its own, so that an earlier
     * version passes over it: it would play the file as if it were a voice.
     */
    VIDEO_OFFER(19),

    /**
     * Body: id, and how long in milliseconds. "Burn this one that long after it has been heard."
     * Answered as a [NOTE_BURN] is, once it has been written down. An earlier version
     * passes over it, keeps the note, and is asked on every new line.
     */
    NOTE_FADE(20),

    /**
     * Body: id, packets in all, how long ago it was taken. As for a [VIDEO_OFFER], with a JPEG. An
     * earlier version passes over it, and is asked on every new line.
     */
    PHOTO_OFFER(21),

    // Typed messages and files. An earlier version passes over both.
    /** Body: id, packets in all, how long ago it was sent. As for a [PHOTO_OFFER], with UTF-8. */
    TEXT_OFFER(22),
    /** Body: id, packets in all, how long ago it was sent, its size in bytes, its name in UTF-8. */
    FILE_OFFER(23),

    // Videos sent while they are recorded. A version from before passes over both.
    /** Body: one byte of bits, the first of which says "I take a video as it is recorded". Said on every new line. */
    CAN(24),
    /**
     * Body: id, how long ago it was begun, and 1 for what the file is like. It is being recorded,
     * and its pieces follow as [NOTE_PART]s. Not answered. At its end comes a [VIDEO_OFFER], as for any other.
     */
    VIDEO_LIVE(25),

    // Groups; see GroupFrames for what is in them. A version from before passes over all of them. The
    // first two go between contacts, the others only between the phone of a group's host and a member's.
    /** Host to contact: there is a group, do you want in? Or no longer. */
    GROUP_INVITE(26),
    /** The steps from there to being in the group, both ways. */
    GROUP_REPLY(27),
    /** Member to host, first on every line: what name I go by. */
    GROUP_HELLO(28),
    /** Host to member: the group's name and everybody in it. Always all of it. */
    GROUP_IS(29),
    /** Host to member: "Do you have this?" For every kind of note, and with who it is from. */
    GROUP_OFFER(30),
    /** Host to member: who is speaking just now. */
    GROUP_TALKING(31),
    /** Between two members who want to be contacts, by way of the host. */
    GROUP_ASK(32),
    /** Host to member: you are out, or the group is over. Answered with [BURNED]. */
    GROUP_OUT(33),
    /**
     * Host to member: some of a voice or video while it is still being said or filmed, for whoever has said in their [GROUP_HELLO] that they
     * take that. The note itself is offered afterwards as ever. And from a member how much of it is there. An earlier version passes over it.
     */
    GROUP_LIVE(34);

    companion object {
        fun of(code: Byte) = entries.firstOrNull { it.code == code }
    }
}

class Frame(val type: FrameType, val body: ByteArray = EMPTY) {
    companion object {
        val EMPTY = ByteArray(0)
    }
}

/**
 * Frames sealed one after another. The nonce is a count both ends keep for themselves, so
 * one that was dropped, repeated, reordered or altered simply fails to open.
 */
internal class FrameWriter(private val out: OutputStream, key: ByteArray) {
    private val key = SecretKeySpec(key, "AES")
    private var count = 0L

    fun write(frame: Frame) = write(listOf(frame))

    /** In one write, so that they leave together: Tor would send each on its own otherwise. */
    fun write(frames: List<Frame>) {
        val together = ByteArrayOutputStream()
        for (frame in frames) {
            val sealed = cipher(Cipher.ENCRYPT_MODE, key, count++).doFinal(byteArrayOf(frame.type.code) + frame.body)
            require(sealed.size <= MAX_SEALED)
            together.write(ByteBuffer.allocate(2 + sealed.size).putShort(sealed.size.toShort()).put(sealed).array())
        }
        out.write(together.toByteArray())
        out.flush()
    }
}

internal class FrameReader(input: InputStream, key: ByteArray) {
    private val input = DataInputStream(input)
    private val key = SecretKeySpec(key, "AES")
    private var count = 0L

    /** Blocks for the next frame. Null for a kind a newer version might send. */
    fun read(): Frame? {
        val size = input.readUnsignedShort()
        if (size !in 17..MAX_SEALED) throw IOException("Bad frame")
        val sealed = ByteArray(size).also { input.readFully(it) }
        val plain = try {
            cipher(Cipher.DECRYPT_MODE, key, count++).doFinal(sealed)
        } catch (e: java.security.GeneralSecurityException) {
            throw IOException("A frame did not open", e)
        }
        return FrameType.of(plain[0])?.let { Frame(it, plain.copyOfRange(1, plain.size)) }
    }
}

private const val MAX_SEALED = 2048
/** The longest body: the seal takes sixteen bytes and the type one. */
internal const val MOST_BODY = MAX_SEALED - 17

private fun cipher(mode: Int, key: SecretKeySpec, count: Long): Cipher =
    Cipher.getInstance("AES/GCM/NoPadding").apply {
        init(mode, key, GCMParameterSpec(128, ByteBuffer.allocate(12).putInt(0).putLong(count).array()))
    }
