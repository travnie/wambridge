package io.github.trvny.wambridge.mobile

import android.content.Context
import java.io.IOException
import java.net.Socket
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

/**
 * One control connection shared by a short run of idle requests.
 *
 * A plain request is answered with `Connection: close`, so a button press used to
 * cost one connection to port 55001 per command: identity, read, write. The
 * mobile-client request shape with keep-alive carries them on one. Same contract
 * as the desktop `control_session.py`; see `docs/WAM_PROTOCOL.md`.
 *
 * [exchange] returns null when the caller should send the command on a connection
 * of its own. Once anything goes wrong the session stays closed: a late reply must
 * never be read as the answer to a later command. Confined to one thread.
 */
internal class SpeakerSession(
    private val speakerIp: String,
    private val clientUuid: String,
    private val port: Int = PORT,
    private val open: (timeoutMs: Int) -> Socket,
) : AutoCloseable {
    private var socket: Socket? = null
    private var closed = false

    fun exchange(
        speakerIp: String,
        method: String,
        target: String,
        timeoutMs: Int,
        volume: String? = null,
    ): String? {
        if (closed || speakerIp != this.speakerIp) return null
        if (method !in SHARED_METHODS) {
            // Its reply name is unmeasured on a shared connection; do not hold one beside it.
            close()
            return null
        }
        val active = socket ?: connect(timeoutMs) ?: return null
        try {
            discardPending(active)
            active.send(target)
            awaitReply(active, method, timeoutMs, volume)?.let { return it }
        } catch (_: IOException) {
            // Broke without costing a wait. Every command sent here is absolute, so
            // sending it again is safe.
            close()
            return null
        }
        close()
        if (method.startsWith("Get")) return null
        // A silent write has spent its timeout and may have been applied: report it, never resend.
        throw IOException("Cannot reach Samsung WAM at $speakerIp: no reply to $method")
    }

    private fun connect(timeoutMs: Int): Socket? {
        var opened: Socket? = null
        return try {
            opened = open(timeoutMs)
            opened.send(OPENING_TARGET)
            socket = opened
            opened
        } catch (error: SocketTimeoutException) {
            closed = true
            opened?.closeQuietly()
            // A second wait on a plain connect would only double the delay before discovery.
            throw IOException("Cannot reach Samsung WAM at $speakerIp: ${error.message}", error)
        } catch (_: Exception) {
            closed = true
            opened?.closeQuietly()
            null
        }
    }

    private fun Socket.send(target: String) {
        getOutputStream().apply {
            write(wamMobileRequest(speakerIp, port, clientUuid, target))
            flush()
        }
    }

    /** Drop what has already arrived, so an earlier broadcast cannot answer the next command. */
    private fun discardPending(active: Socket) {
        val input = active.getInputStream()
        val bytes = ByteArray(READ_BUFFER_BYTES)
        repeat(MAX_DISCARD_READS) {
            if (input.available() <= 0) return
            if (input.read(bytes) < 0) throw IOException("WAM closed the control connection")
        }
    }

    private fun awaitReply(active: Socket, method: String, timeoutMs: Int, volume: String?): String? {
        // Fresh per command: the rest of a half-discarded message is skipped.
        val parser = WamResponseParser()
        val input = active.getInputStream()
        val bytes = ByteArray(READ_BUFFER_BYTES)
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs.toLong())
        while (true) {
            val remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
            if (remaining <= 0) return null
            active.soTimeout = remaining.coerceIn(1L, 1_000L).toInt()
            val count = try {
                input.read(bytes)
            } catch (_: SocketTimeoutException) {
                continue
            }
            if (count < 0) throw IOException("WAM closed the control connection")
            parser.feed(bytes, count)
                .firstOrNull { wamReplyAnswers(it, method, clientUuid, volume) }
                ?.let { return it }
        }
    }

    override fun close() {
        closed = true
        val active = socket ?: return
        socket = null
        // Closing with unread data resets the connection instead of ending it.
        runCatching { discardPending(active) }
        active.closeQuietly()
    }

    private fun Socket.closeQuietly() {
        runCatching { close() }
    }

    companion object {
        private const val PORT = 55001
        private const val OPENING_TARGET = "/UIC?cmd=%3Cname%3EGetFunc%3C%2Fname%3E"
        private const val READ_BUFFER_BYTES = 8 * 1024
        private const val MAX_DISCARD_READS = 64

        /** Reply names for these were read back from a physical M5 on a keep-alive connection. */
        private val SHARED_METHODS = setOf(
            "GetDeviceId", "GetVolume", "SetVolume", "GetMute", "SetMute",
            "GetPlayStatus", "GetRadioInfo", "GetSleepTimer", "SetSleepTimer",
        )

        private val current = ThreadLocal<SpeakerSession?>()

        /** Route this thread's requests through [session] for the length of [block]. */
        fun <T> use(session: SpeakerSession, block: () -> T): T {
            val previous = current.get()
            current.set(session)
            return try {
                block()
            } finally {
                current.set(previous)
                session.close()
            }
        }

        /** The shared reply for one command, or null to send it plainly. */
        fun shared(
            speakerIp: String,
            method: String,
            target: String,
            timeoutMs: Int,
            volume: String? = null,
        ): String? = current.get()?.exchange(speakerIp, method, target, timeoutMs, volume)

        /**
         * Share one connection to the saved speaker across an idle control action.
         * While radio or the renderer owns the speaker, every request stays plain.
         */
        fun <T> whileIdle(context: Context, block: () -> T): T {
            if (current.get() != null || RadioService.active || RendererService.busy) return block()
            val appContext = context.applicationContext
            val preferences = appContext
                .getSharedPreferences(RendererService.PREFS, Context.MODE_PRIVATE)
            val savedIp = preferences.getString(RendererService.KEY_SPEAKER_IP, "").orEmpty().trim()
            if (!RendererService.isReasonableIpv4(savedIp)) return block()
            val clientUuid = preferences.getString(RendererService.KEY_CLIENT_UUID, null)
                ?: SamsungWamChannel.newClientUuid().also {
                    preferences.edit().putString(RendererService.KEY_CLIENT_UUID, it).apply()
                }
            val session = SpeakerSession(savedIp, clientUuid) { timeoutMs ->
                WifiLan.connectSocket(appContext, savedIp, PORT, timeoutMs)
            }
            return use(session, block)
        }
    }
}

/** Commands whose reply carries an unrelated name; only entries observed on a physical M5. */
private val REPLY_ALIASES = mapOf("SetMute" to "MuteStatus")

private val REPLY_METHOD = Regex("<method>\\s*([^<]+?)\\s*</method>", RegexOption.IGNORE_CASE)
private val REPLY_RESULT = Regex(
    "<response\\b[^>]*\\bresult\\s*=\\s*['\"]([^'\"]*)['\"]",
    RegexOption.IGNORE_CASE,
)
private val REPLY_CLIENT = Regex(
    "<user_identifier>\\s*(?:<!\\[CDATA\\[)?\\s*([^<\\]]+?)\\s*(?:]]>)?\\s*</user_identifier>",
    RegexOption.IGNORE_CASE,
)
private val REPLY_VOLUME = Regex("<volume>\\s*([0-9]+)\\s*</volume>", RegexOption.IGNORE_CASE)

/** Tell this command's reply apart from whatever else the speaker says. */
internal fun wamReplyAnswers(body: String, method: String, clientUuid: String, volume: String?): Boolean {
    val reply = REPLY_METHOD.find(body)?.groupValues?.get(1) ?: return false
    val result = REPLY_RESULT.find(body)?.groupValues?.get(1) ?: return false
    // Every reply carries the asking client's identifier; broadcasts say `public` or name another.
    val client = REPLY_CLIENT.find(body)?.groupValues?.get(1)
    if (!client.equals(clientUuid, ignoreCase = true)) return false
    if (!wamMethodsAgree(method, reply)) return false
    // A rejection is an answer whatever level it reports.
    if (method == "SetVolume" && result.equals("ok", ignoreCase = true)) {
        // A reply still in flight for another level must not confirm this one.
        val reported = REPLY_VOLUME.find(body)?.groupValues?.get(1)
        if (reported != null && volume != null && reported != volume) return false
    }
    return true
}

private fun wamMethodsAgree(command: String, reply: String): Boolean {
    if (command == reply) return true
    if (reply.endsWith("Event")) return false
    if (REPLY_ALIASES[command] == reply) return true
    val left = normalisedMethod(command)
    val right = normalisedMethod(reply)
    return left.isNotEmpty() && right.isNotEmpty() && (left in right || right in left)
}

private fun normalisedMethod(name: String): String {
    val prefix = listOf("Set", "Get", "Current").firstOrNull { name.startsWith(it) }.orEmpty()
    return name.removePrefix(prefix).filter(Char::isLetterOrDigit).lowercase()
}
