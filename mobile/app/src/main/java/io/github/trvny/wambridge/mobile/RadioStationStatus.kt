package io.github.trvny.wambridge.mobile

/**
 * Colour for a [RadioService.lastStatus] line shown after a saved station was started. A failed
 * start ends with the service inactive, so any other message left behind then is the failure.
 */
internal fun radioStationStatusKind(status: String, active: Boolean): MobileUi.StatusKind = when {
    status.startsWith("M5 error") ||
        status.startsWith("Radio error") ||
        status.startsWith("Wi-Fi reconnect failed") -> MobileUi.StatusKind.ERROR
    active ->
        if (status.startsWith("Playing ")) MobileUi.StatusKind.SUCCESS else MobileUi.StatusKind.INFO
    // "Starting …" is announced before the service has reacted. The ellipsis matters: other
    // messages begin with the station name, which may itself start with "Starting".
    status == "Stopped" ||
        (status.startsWith("Starting ") && status.endsWith("…")) -> MobileUi.StatusKind.INFO
    else -> MobileUi.StatusKind.ERROR
}
