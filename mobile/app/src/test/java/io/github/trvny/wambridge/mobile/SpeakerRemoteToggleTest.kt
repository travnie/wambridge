package io.github.trvny.wambridge.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class SpeakerRemoteToggleTest {
    @Test
    fun playingStationPauses() {
        assertEquals("pause", SpeakerRemote.toggleCommand("play"))
    }

    @Test
    fun pausedStationResumes() {
        assertEquals("play", SpeakerRemote.toggleCommand("pause"))
        // What the M5 actually reports after a CPM pause.
        assertEquals("play", SpeakerRemote.toggleCommand("stop"))
        assertEquals("play", SpeakerRemote.toggleCommand("STOP"))
    }

    @Test
    fun unrecognisedStateSendsNothing() {
        assertNull(SpeakerRemote.toggleCommand(""))
        assertNull(SpeakerRemote.toggleCommand("buffering"))
    }
}
