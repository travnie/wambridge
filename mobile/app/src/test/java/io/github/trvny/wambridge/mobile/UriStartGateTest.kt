package io.github.trvny.wambridge.mobile

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class UriStartGateTest {
    private var now = 0L
    private val gate = UriStartGate { now }

    @Test
    fun loneSetOfANewUriWhilePlayingStarts() {
        assertEquals(UriAction.START, gate.onSetUri("PLAYING", "b"))
    }

    @Test
    fun loneSetOfTheStreamingUriLeavesTheStreamAlone() {
        assertEquals(UriAction.KEEP, gate.onSetUri("PLAYING", "a", streamingThisUri = true))
        gate.answered()
        assertFalse(gate.onPlay("PLAYING", "a"))
    }

    @Test
    fun playAfterThatStartIsOnlyConfirmedOnce() {
        gate.onSetUri("PLAYING", "b")
        assertFalse(gate.onPlay("TRANSITIONING", "b"))
        assertTrue(gate.onPlay("TRANSITIONING", "b"))
    }

    @Test
    fun repeatedSetDoesNotRestartAndANewOneDoes() {
        gate.onSetUri("PLAYING", "b")
        assertEquals(UriAction.KEEP, gate.onSetUri("TRANSITIONING", "b"))
        assertEquals(UriAction.START, gate.onSetUri("TRANSITIONING", "c"))
        assertFalse(gate.onPlay("TRANSITIONING", "c"))
    }

    @Test
    fun playAfterAKeptSetIsAConfirmation() {
        assertTrue(gate.onPlay("STOPPED", "b"))
        assertEquals(UriAction.KEEP, gate.onSetUri("TRANSITIONING", "b"))
        assertFalse(gate.onPlay("TRANSITIONING", "b"))
    }

    @Test
    fun setOutsidePlaybackOnlyStores() {
        assertEquals(UriAction.IDLE, gate.onSetUri("STOPPED", "b"))
        assertEquals(UriAction.IDLE, gate.onSetUri("PAUSED_PLAYBACK", "b"))
        assertEquals(UriAction.IDLE, gate.onSetUri("PLAYING", ""))
        assertTrue(gate.onPlay("STOPPED", "b"))
    }

    @Test
    fun playAfterResetStartsAgain() {
        gate.onSetUri("PLAYING", "b")
        gate.reset()
        assertTrue(gate.onPlay("TRANSITIONING", "b"))
    }

    @Test
    fun playAfterTheStreamOpenedIsStillOnlyAConfirmation() {
        gate.onSetUri("PLAYING", "b")
        gate.answered()
        now = 600
        assertFalse(gate.onPlay("PLAYING", "b"))
    }

    @Test
    fun aLatePlayDuringTheStartIsStillOnlyAConfirmation() {
        gate.onSetUri("PLAYING", "b")
        gate.answered()
        now = 3_001
        assertFalse(gate.onPlay("TRANSITIONING", "b"))
    }

    @Test
    fun playLongAfterALoneSetRestarts() {
        gate.onSetUri("PLAYING", "b")
        gate.answered()
        now = 60_000
        assertTrue(gate.onPlay("PLAYING", "b"))
    }
}
