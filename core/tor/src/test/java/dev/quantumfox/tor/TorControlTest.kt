package dev.quantumfox.tor

import com.google.common.truth.Truth.assertThat
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.io.PipedInputStream
import java.io.PipedOutputStream
import java.io.ByteArrayOutputStream
import java.util.concurrent.CopyOnWriteArrayList

class TorControlTest {
    private val fromTor = PipedOutputStream()
    private val sent = ByteArrayOutputStream()
    private val events = CopyOnWriteArrayList<String>()
    private val control = TorControl(PipedInputStream(fromTor, 8192), sent, { events += it })

    private fun tor(text: String) { fromTor.write(text.toByteArray()); fromTor.flush() }

    @Test fun `reads the new address and its key`() {
        tor("250-ServiceID=abc\r\n250-PrivateKey=ED25519-V3:xyz==\r\n250 OK\r\n")
        val reply = control.command("ADD_ONION NEW:ED25519-V3 Port=1,127.0.0.1:2")
        assertThat(reply.value("ServiceID")).isEqualTo("abc")
        assertThat(reply.value("PrivateKey")).isEqualTo("ED25519-V3:xyz==")
        assertThat(sent.toString()).endsWith("\r\n")
    }

    @Test fun `an event in the middle is not taken for the answer`() {
        tor("650 STATUS_CLIENT NOTICE BOOTSTRAP PROGRESS=100 TAG=done\r\n250-net/listeners/socks=\"127.0.0.1:9\"\r\n250 OK\r\n")
        assertThat(control.command("GETINFO net/listeners/socks").value("net/listeners/socks")).isEqualTo("127.0.0.1:9")
        assertThat(events).containsExactly("STATUS_CLIENT NOTICE BOOTSTRAP PROGRESS=100 TAG=done")
    }

    @Test fun `a refusal throws without repeating the key`() {
        tor("512 Bad arguments\r\n")
        val e = assertThrows(IOException::class.java) { control.command("ADD_ONION ED25519-V3:SECRET Port=1") }
        assertThat(e.message).doesNotContain("SECRET")
    }

    @Test fun `tor going away ends a waiting command`() {
        Thread { Thread.sleep(100); fromTor.close() }.start()
        assertThrows(IOException::class.java) { control.command("GETINFO version") }
    }
}
