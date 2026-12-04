package io.github.trvny.wambridge.mobile

import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.Collections
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

private const val IP = "127.0.0.1"
private const val UUID = "abc-123"

private fun body(method: String, client: String = UUID, result: String = "ok", inner: String = "") =
    "<UIC><method>$method</method><user_identifier>$client</user_identifier>" +
        "<response result=\"$result\">$inner</response></UIC>"

private fun response(body: String): ByteArray =
    "HTTP/1.1 200 OK\r\nContent-Length: ${body.toByteArray().size}\r\n\r\n$body".toByteArray()

/** Answers each request with whatever [reply] returns for its target; null hangs up. */
private class FakeSpeaker(private val reply: (String) -> List<String>?) : AutoCloseable {
    private val server = ServerSocket(0, 8, InetAddress.getByName(IP))
    val accepted = AtomicInteger()
    val targets: MutableList<String> = Collections.synchronizedList(mutableListOf<String>())

    init {
        thread(isDaemon = true) {
            while (!server.isClosed) {
                val client = runCatching { server.accept() }.getOrNull() ?: break
                accepted.incrementAndGet()
                thread(isDaemon = true) { runCatching { serve(client) } }
            }
        }
    }

    private fun serve(client: Socket) = client.use {
        val lines = it.getInputStream().bufferedReader()
        while (true) {
            val first = lines.readLine() ?: return
            while (!lines.readLine().isNullOrEmpty()) Unit
            val target = first.split(' ')[1]
            targets += target
            // The opening GetFunc is answered like the real speaker answers it.
            val bodies = if (target.contains("GetFunc")) listOf(body("CurrentFunc")) else reply(target) ?: return
            bodies.forEach { text -> it.getOutputStream().write(response(text)) }
            it.getOutputStream().flush()
        }
    }

    fun session() = SpeakerSession(IP, UUID, server.localPort) { timeout ->
        Socket(IP, server.localPort).apply { soTimeout = timeout }
    }

    override fun close() = server.close()
}

class SpeakerSessionTest {
    @Test
    fun volumeTapRidesOneConnection() {
        FakeSpeaker { target ->
            listOf(
                when {
                    target.contains("GetDeviceId") -> body("DeviceId")
                    else -> body("VolumeLevel", inner = "<volume>4</volume>")
                },
            )
        }.use { speaker ->
            speaker.session().use { session ->
                assertTrue(session.exchange(IP, "GetDeviceId", "/CPM?cmd=GetDeviceId", 2_000)!!.contains("DeviceId"))
                assertTrue(session.exchange(IP, "GetVolume", "/UIC?cmd=GetVolume", 2_000)!!.contains("<volume>4"))
                assertTrue(session.exchange(IP, "SetVolume", "/UIC?cmd=SetVolume", 2_000, "4") != null)
            }
            assertEquals(1, speaker.accepted.get())
        }
    }

    @Test
    fun broadcastsAndOtherClientsNeverAnswer() {
        FakeSpeaker {
            listOf(
                body("VolumeLevel", client = "public", inner = "<volume>30</volume>"),
                body("VolumeChangeEvent", inner = "<volume>29</volume>"),
                body("MuteStatus"),
                body("VolumeLevel", inner = "<volume>5</volume>"),
            )
        }.use { speaker ->
            speaker.session().use { session ->
                assertTrue(session.exchange(IP, "GetVolume", "/UIC?cmd=GetVolume", 2_000)!!.contains("<volume>5<"))
            }
        }
    }

    @Test
    fun replyForAnotherLevelDoesNotConfirmAVolumeWrite() {
        assertFalse(wamReplyAnswers(body("VolumeLevel", inner = "<volume>3</volume>"), "SetVolume", UUID, "4"))
        assertTrue(wamReplyAnswers(body("VolumeLevel", inner = "<volume>4</volume>"), "SetVolume", UUID, "4"))
        val refused = body("VolumeLevel", result = "ng", inner = "<volume>3</volume>")
        assertTrue(wamReplyAnswers(refused, "SetVolume", UUID, "4"))
        assertTrue(wamReplyAnswers(body("MuteStatus"), "SetMute", UUID, null))
        assertTrue(wamReplyAnswers(body("SleepTime"), "SetSleepTimer", UUID, null))
    }

    @Test
    fun hangUpFallsBackToPlainAndStaysClosed() {
        FakeSpeaker { null }.use { speaker ->
            speaker.session().use { session ->
                assertNull(session.exchange(IP, "SetVolume", "/UIC?cmd=SetVolume", 2_000, "4"))
                assertNull(session.exchange(IP, "GetVolume", "/UIC?cmd=GetVolume", 2_000))
            }
            assertEquals(1, speaker.accepted.get())
        }
    }

    @Test
    fun silentReadGoesPlainButSilentWriteFailsWithoutResending() {
        FakeSpeaker { emptyList() }.use { speaker ->
            speaker.session().use { assertNull(it.exchange(IP, "GetVolume", "/UIC?cmd=GetVolume", 200)) }
            speaker.session().use {
                assertThrows(IOException::class.java) {
                    it.exchange(IP, "SetVolume", "/UIC?cmd=SetVolume", 200, "4")
                }
                assertNull(it.exchange(IP, "SetVolume", "/UIC?cmd=SetVolume", 200, "4"))
            }
            assertEquals(1, speaker.targets.count { it.contains("SetVolume") })
        }
    }

    @Test
    fun otherAddressesAndUnmeasuredCommandsStayPlain() {
        FakeSpeaker { listOf(body("VolumeLevel")) }.use { speaker ->
            speaker.session().use { session ->
                assertNull(session.exchange("192.0.2.1", "GetVolume", "/UIC?cmd=GetVolume", 200))
                assertNull(session.exchange(IP, "SetPlaybackControl", "/CPM?cmd=SetPlaybackControl", 200))
            }
            assertEquals(0, speaker.accepted.get())
        }
    }

    @Test
    fun connectTimeoutIsNotRetriedPlain() {
        SpeakerSession(IP, UUID) { throw SocketTimeoutException("connect timed out") }.use { session ->
            assertThrows(IOException::class.java) {
                session.exchange(IP, "GetDeviceId", "/CPM?cmd=GetDeviceId", 200)
            }
            assertNull(session.exchange(IP, "GetVolume", "/UIC?cmd=GetVolume", 200))
        }
    }
}
