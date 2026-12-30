package io.github.trvny.wambridge.mobile

/** What `SetAVTransportURI` does to the transport. */
internal enum class UriAction {
    /** Playing: the new URI starts without waiting for `Play`. */
    START,

    /** This URI is already streaming, or about to: leave the stream alone. */
    KEEP,

    /** Not playing: the URI is only stored. */
    IDLE,
}

/**
 * Decides when the renderer has to (re)start its stream.
 *
 * Neutron's "next" sends a lone `SetAVTransportURI` with the same URI while playing: the next track follows
 * in the stream already open. Restarting it would make the M5 rejoin a FLAC stream past its header, which it
 * cannot decode. A new URI starts at once (AVTransport:1 §2.4.1.3), and a following `Play` must not start it twice.
 */
internal class UriStartGate(private val nowMs: () -> Long = { System.nanoTime() / 1_000_000 }) {
    private var starting: String? = null
    private var startedBySetUri: String? = null
    private var confirmBy: Long? = null

    @Synchronized
    fun onSetUri(transportState: String, uri: String, streamingThisUri: Boolean = false): UriAction {
        val action = when {
            uri.isBlank() -> UriAction.IDLE
            transportState == "PLAYING" -> if (streamingThisUri) UriAction.KEEP else UriAction.START
            transportState != "TRANSITIONING" -> UriAction.IDLE
            uri == starting -> UriAction.KEEP
            else -> UriAction.START
        }
        when (action) {
            UriAction.START -> {
                starting = uri
                startedBySetUri = uri
                confirmBy = null
            }
            UriAction.IDLE -> reset()
            // The controller may follow this Set with a Play too.
            UriAction.KEEP -> {
                startedBySetUri = uri
                confirmBy = null
            }
        }
        return action
    }

    /** The controller is about to get the answer to its `SetAVTransportURI`: a confirming `Play` is due now. */
    @Synchronized
    fun answered() {
        confirmBy = nowMs() + CONFIRM_WINDOW_MS
    }

    /**
     * False when this `Play` only confirms the start [onSetUri] has just made.
     * The speaker may have opened the stream by then, so `PLAYING` counts too.
     */
    @Synchronized
    fun onPlay(transportState: String, uri: String): Boolean {
        val confirms = uri == startedBySetUri && when (transportState) {
            // The speaker has not opened the stream yet: offering it again would only restart that.
            "TRANSITIONING" -> true
            "PLAYING" -> confirmBy?.let { nowMs() <= it } ?: true
            else -> false
        }
        startedBySetUri = null
        starting = uri
        return !confirms
    }

    /** Stopped, paused or failed: nothing is pending. */
    @Synchronized
    fun reset() {
        starting = null
        startedBySetUri = null
        confirmBy = null
    }

    private companion object {
        // Neutron sends its Play about 30 ms after the answer.
        const val CONFIRM_WINDOW_MS = 3_000L
    }
}
