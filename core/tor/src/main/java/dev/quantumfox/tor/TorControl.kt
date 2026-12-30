package dev.quantumfox.tor

import java.io.BufferedReader
import java.io.Closeable
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * The control-port conversation with a running Tor: one command, one reply, with events
 * arriving in between whenever Tor feels like it.
 *
 * Plain streams in and out, so the parsing can be tested without a Tor to talk to.
 */
class TorControl(
    input: InputStream,
    private val output: OutputStream,
    private val onEvent: (String) -> Unit,
    private val onClosed: () -> Unit = {},
) : Closeable {

    /** Every line of a reply, without its status code. */
    class Reply(val code: Int, val lines: List<String>) {
        /** The value of `key=value` in the reply, with surrounding quotes taken off. */
        fun value(key: String): String? = lines
            .firstOrNull { it.startsWith("$key=") }
            ?.substring(key.length + 1)
            ?.trim()
            ?.removeSurrounding("\"")
    }

    private val replies = LinkedBlockingQueue<Reply>()
    private val reader = BufferedReader(input.reader(Charsets.UTF_8))
    @Volatile private var closed = false

    init {
        thread(name = "tor-control", isDaemon = true) { readLoop() }
    }

    /** Send one command and wait for its answer. Throws if Tor refuses it. */
    @Synchronized
    fun command(line: String): Reply {
        require('\r' !in line && '\n' !in line)
        if (closed) throw IOException("Tor control connection is closed")
        output.write("$line\r\n".toByteArray(Charsets.UTF_8))
        output.flush()
        val reply = replies.poll(REPLY_SECONDS, TimeUnit.SECONDS)
        if (reply == null) {
            // Its answer could still turn up and be taken for the next command's.
            close()
            throw IOException("Tor did not answer")
        }
        // Only the verb is named: the rest of a command can hold a private key.
        if (reply.code / 100 != 2) {
            throw IOException("Tor refused ${line.substringBefore(' ')}: ${reply.code} ${reply.lines.lastOrNull()}")
        }
        return reply
    }

    private fun readLoop() {
        try {
            while (true) {
                val reply = readReply() ?: break
                if (reply.code / 100 == 6) reply.lines.forEach(onEvent) else replies.put(reply)
            }
        } catch (_: IOException) {
            // Closed under us, by either side.
        } finally {
            closed = true
            // Somebody may be waiting for an answer that is never coming.
            replies.offer(Reply(599, listOf("control connection closed")))
            onClosed()
        }
    }

    private fun readReply(): Reply? {
        val lines = mutableListOf<String>()
        while (true) {
            val line = reader.readLine() ?: return null
            if (line.length < 4) throw IOException("Malformed control line")
            val code = line.substring(0, 3).toIntOrNull() ?: throw IOException("Malformed control line")
            val text = line.substring(4)
            when (line[3]) {
                ' ' -> { lines += text; return Reply(code, lines) }
                '-' -> lines += text
                '+' -> {
                    val data = StringBuilder(text)
                    while (true) {
                        val more = reader.readLine() ?: return null
                        if (more == ".") break
                        data.append('\n').append(more.removePrefix("."))
                    }
                    lines += data.toString()
                }
                else -> throw IOException("Malformed control line")
            }
        }
    }

    override fun close() {
        closed = true
        runCatching { output.close() }
    }

    private companion object {
        const val REPLY_SECONDS = 20L
    }
}
