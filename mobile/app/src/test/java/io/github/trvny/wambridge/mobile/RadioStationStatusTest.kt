package io.github.trvny.wambridge.mobile

import org.junit.Assert.assertEquals
import org.junit.Test

class RadioStationStatusTest {
    @Test
    fun startInProgressIsInformational() {
        assertEquals(MobileUi.StatusKind.INFO, radioStationStatusKind("Starting jazz…", active = false))
        assertEquals(MobileUi.StatusKind.INFO, radioStationStatusKind("Starting radio…", active = true))
    }

    @Test
    fun confirmedPlaybackIsSuccess() {
        assertEquals(
            MobileUi.StatusKind.SUCCESS,
            radioStationStatusKind("Playing jazz · confirmed", active = true),
        )
    }

    @Test
    fun messageLeftByAFailedStartIsAnError() {
        listOf(
            "No WAM speaker found on the active Wi-Fi endpoint.",
            "Could not start jazz: timeout",
            "Radio error: connection reset",
            "jazz stream ended",
            "Starting Point stream ended",
        ).forEach { status ->
            assertEquals(status, MobileUi.StatusKind.ERROR, radioStationStatusKind(status, active = false))
        }
    }

    @Test
    fun deliberateStopIsNotAnError() {
        assertEquals(MobileUi.StatusKind.INFO, radioStationStatusKind("Stopped", active = false))
    }

    @Test
    fun speakerErrorsStayErrorsWhileTheServiceRuns() {
        assertEquals(MobileUi.StatusKind.ERROR, radioStationStatusKind("M5 error 7", active = true))
        assertEquals(
            MobileUi.StatusKind.ERROR,
            radioStationStatusKind("Wi-Fi reconnect failed: timeout", active = true),
        )
    }
}
