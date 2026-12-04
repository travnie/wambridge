package io.github.trvny.wambridge.mobile

import java.io.IOException
import java.nio.charset.StandardCharsets

/** Splits the speaker's back-to-back HTTP responses into bodies, by Content-Length. */
internal class WamResponseParser {
    private var pending = ByteArray(0)

    fun feed(bytes: ByteArray, count: Int): List<String> {
        if (count <= 0) return emptyList()
        if (pending.size + count > MAX_PENDING_BYTES) {
            throw IOException("WAM response buffer exceeded limit")
        }
        pending += bytes.copyOf(count)

        val bodies = mutableListOf<String>()
        while (pending.isNotEmpty()) {
            val statusStart = indexOf(pending, HTTP_PREFIX)
            if (statusStart < 0) {
                if (pending.size > HTTP_PREFIX.size) {
                    pending = pending.copyOfRange(pending.size - HTTP_PREFIX.size, pending.size)
                }
                break
            }
            if (statusStart > 0) pending = pending.copyOfRange(statusStart, pending.size)

            val headerEnd = indexOf(pending, HEADER_END)
            if (headerEnd < 0) break
            val headerText = String(pending, 0, headerEnd, StandardCharsets.ISO_8859_1)
            val status = STATUS_REGEX.find(headerText)?.groupValues?.getOrNull(1)
                ?: throw IOException("WAM response missing HTTP status")
            val contentLength = CONTENT_LENGTH_REGEX.find(headerText)
                ?.groupValues
                ?.getOrNull(1)
                ?.toIntOrNull()
                ?: throw IOException("WAM response missing Content-Length")
            if (contentLength !in 0..MAX_BODY_BYTES) {
                throw IOException("WAM response body too large")
            }

            val bodyStart = headerEnd + HEADER_END.size
            val messageEnd = bodyStart + contentLength
            if (pending.size < messageEnd) break
            if (status == "200" && contentLength > 0) {
                bodies += String(pending, bodyStart, contentLength, StandardCharsets.UTF_8)
            }
            pending = pending.copyOfRange(messageEnd, pending.size)
        }
        return bodies
    }

    private fun indexOf(haystack: ByteArray, needle: ByteArray): Int {
        if (needle.isEmpty() || haystack.size < needle.size) return -1
        outer@ for (start in 0..haystack.size - needle.size) {
            for (index in needle.indices) {
                if (haystack[start + index] != needle[index]) continue@outer
            }
            return start
        }
        return -1
    }

    private companion object {
        const val MAX_BODY_BYTES = 1024 * 1024
        const val MAX_PENDING_BYTES = MAX_BODY_BYTES + 16 * 1024 // headroom for headers
        val HTTP_PREFIX = "HTTP/".toByteArray(StandardCharsets.US_ASCII)
        val HEADER_END = "\r\n\r\n".toByteArray(StandardCharsets.US_ASCII)
        val STATUS_REGEX = Regex("^HTTP/1\\.[01]\\s+(\\d{3})\\b", RegexOption.IGNORE_CASE)
        val CONTENT_LENGTH_REGEX = Regex(
            "^Content-Length\\s*:\\s*(\\d+)\\s*$",
            setOf(RegexOption.IGNORE_CASE, RegexOption.MULTILINE),
        )
    }
}

/** The request shape of Samsung's own clients; [target] is the already encoded path and query. */
internal fun wamMobileRequest(speakerIp: String, port: Int, clientUuid: String, target: String): ByteArray =
    buildString {
        append("GET ").append(target).append(" HTTP/1.1\r\n")
        append("Host: ").append(speakerIp).append(':').append(port).append("\r\n")
        append("mobileUUID: ").append(clientUuid).append("\r\n")
        append("mobileName: Wireless Audio\r\n")
        append("mobileVersion: 1.0\r\n")
        append("Connection: keep-alive\r\n\r\n")
    }.toByteArray(StandardCharsets.UTF_8)
