package io.github.trvny.wambridge.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeakerRemoteToggleTest {
    @Test
    fun playingStationPauses() {
        assertEquals("pause", SpeakerRemote.toggleCommand("TuneIn", "play"))
    }

    @Test
    fun pausedStationResumes() {
        assertEquals("play", SpeakerRemote.toggleCommand("TuneIn", "pause"))
        // What the M5 actually reports after a CPM pause.
        assertEquals("play", SpeakerRemote.toggleCommand("TuneIn", "stop"))
        assertEquals("play", SpeakerRemote.toggleCommand("tunein", "STOP"))
    }

    @Test
    fun stoppedProviderOtherThanTuneInSendsNothing() {
        assertNull(SpeakerRemote.toggleCommand("Spotify", "stop"))
    }

    @Test
    fun unrecognisedStateSendsNothing() {
        assertNull(SpeakerRemote.toggleCommand("TuneIn", ""))
        assertNull(SpeakerRemote.toggleCommand("TuneIn", "buffering"))
    }
}
