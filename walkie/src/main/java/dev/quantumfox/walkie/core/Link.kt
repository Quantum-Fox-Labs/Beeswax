package dev.quantumfox.walkie.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.IOException
import java.net.Socket
import java.nio.ByteBuffer
import java.security.SecureRandom

/**
 * One open connection to the other phone, after the handshake.
 *
 * It stays open whether or not anybody is talking. Each side sends a ping every
 * [pingEveryMs]; a line that has been silent for [deadAfterMs] is a dead one, whatever
 * the socket claims, and is closed so that it can be dialled again.
 */
internal class Link(
    private val socket: Socket,
    session: Session,
    private val elapsedMs: () -> Long,
    private val pingEveryMs: Long,
    private val deadAfterMs: Long,
    private val onFrame: suspend (Frame) -> Unit,
    private val onDelay: (Long) -> Unit,
    /** Ask for a sign of life sooner when nothing is heard, and take no answer for a no sooner. */
    private val watchful: Boolean,
    /** Nothing has been heard for longer than usual, or something has again. */
    private val onQuiet: (Boolean) -> Unit,
    /** Where it waits for the socket: one thread as long as the line is open, and another while it is slow. */
    private val io: CoroutineDispatcher,
    /** One of many that are up for days: it does not wake to look before there could be anything to see. */
    private val calm: Boolean = false,
) {
    private val writer = FrameWriter(socket.getOutputStream(), session.sendKey)
    private val reader = FrameReader(socket.getInputStream(), session.receiveKey)
    // At least half a minute of speech. Tor can stall for seconds and then catch up, and
    // words that arrive late are better than words that are missing.
    private val outgoing = Channel<List<Frame>>(500)
    @Volatile private var lastHeard = elapsedMs()
    /** There and back, as last measured. */
    @Volatile private var roundTrip = 0L

    /** False when the line is so far behind that the frame was not taken. */
    fun send(frame: Frame): Boolean = send(listOf(frame))

    /** Together or not at all. */
    fun send(frames: List<Frame>): Boolean = outgoing.trySend(frames).isSuccess

    /** In the place of everything that has yet to go out, so that none of that does. */
    fun sendInstead(frames: List<Frame>): Boolean {
        while (outgoing.tryReceive().isSuccess) Unit
        return send(frames)
    }

    /** The other phone sends it back unread, but could read it: our clock counts since this phone was last started. */
    private val offset = SecureRandom().nextLong()
    private fun ping() = send(Frame(FrameType.PING, ByteBuffer.allocate(8).putLong(elapsedMs() + offset).array()))

    fun close() { runCatching { socket.close() } }

    /** Runs until the connection is over; throws nothing but cancellation. */
    suspend fun run() = try {
        coroutineScope {
            // Blocking reads do not notice cancellation, but they do notice this.
            launch(start = CoroutineStart.UNDISPATCHED) { try { awaitCancellation() } finally { close() } }
            launch(io) {
                for (frames in outgoing) writer.write(frames)
            }
            launch {
                while (true) {
                    if (elapsedMs() - lastHeard > deadAfterMs) throw IOException("Silent for too long")
                    ping()
                    delay(pingEveryMs)
                }
            }
            launch {
                var quiet = false
                var askedAt = 0L
                while (true) {
                    val usual = pingEveryMs * 8 / 5
                    delay(maxOf(pingEveryMs / 10, if (calm && !quiet) lastHeard + usual - elapsedMs() else 0))
                    val silence = elapsedMs() - lastHeard
                    if (watchful && silence > pingEveryMs * 3 / 5 && askedAt != lastHeard) { askedAt = lastHeard; ping() }
                    // A slow line gets longer to answer, up to what it always had.
                    val now = silence > if (watchful) (pingEveryMs * 3 / 5 + maxOf(pingEveryMs / 2, roundTrip * 3)).coerceAtMost(usual) else usual
                    if (now != quiet) { quiet = now; onQuiet(now) }
                }
            }
            launch(io) {
                while (true) {
                    val frame = reader.read()
                    lastHeard = elapsedMs()
                    when (frame?.type) {
                        null -> Unit
                        FrameType.PING -> send(Frame(FrameType.PONG, frame.body))
                        FrameType.PONG -> if (frame.body.size == 8) {
                            roundTrip = (elapsedMs() + offset - ByteBuffer.wrap(frame.body).long).coerceAtLeast(0)
                            onDelay(roundTrip / 2)
                        }
                        else -> Unit
                    }
                    if (frame != null) onFrame(frame)
                }
            }
        }
    } catch (_: IOException) {
        // Hung up, timed out or tampered with. All the same from here: dial again.
    } finally {
        close()
        outgoing.close()
    }
}
