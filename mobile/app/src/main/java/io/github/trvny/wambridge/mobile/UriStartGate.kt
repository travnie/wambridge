package io.github.trvny.wambridge.mobile

/** What `SetAVTransportURI` does to the transport. */
internal enum class UriAction {
    /** Playing: the new URI starts without waiting for `Play`. */
    START,

    /** A start of this same URI is already under way. */
    KEEP,

    /** Not playing: the URI is only stored. */
    IDLE,
}

/**
 * Decides when the renderer has to (re)start its stream.
 *
 * Neutron's "next" sends a lone `SetAVTransportURI` while playing (AVTransport:1 §2.4.1.3: keep playing).
 * Other changes send `Play` right after it, which must not start the same stream twice.
 */
internal class UriStartGate {
    private var starting: String? = null
    private var startedBySetUri: String? = null

    @Synchronized
    fun onSetUri(transportState: String, uri: String): UriAction {
        val action = when {
            uri.isBlank() -> UriAction.IDLE
            transportState == "PLAYING" -> UriAction.START
            transportState != "TRANSITIONING" -> UriAction.IDLE
            uri == starting -> UriAction.KEEP
            else -> UriAction.START
        }
        when (action) {
            UriAction.START -> {
                starting = uri
                startedBySetUri = uri
            }
            UriAction.IDLE -> reset()
            UriAction.KEEP -> Unit
        }
        return action
    }

    /** False when this `Play` only confirms the start [onSetUri] has just made. */
    @Synchronized
    fun onPlay(transportState: String, uri: String): Boolean {
        val confirms = transportState == "TRANSITIONING" && uri == startedBySetUri
        startedBySetUri = null
        starting = uri
        return !confirms
    }

    /** Stream opened, stopped, paused or failed: nothing is pending. */
    @Synchronized
    fun reset() {
        starting = null
        startedBySetUri = null
    }
}
