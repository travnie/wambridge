package io.github.trvny.wambridge.mobile

import org.junit.Assert.assertEquals
import org.junit.Test

class RendererVolumeTest {
    @Test
    fun startNeverExceedsTheSafeStep() {
        assertEquals(3, RendererVolume.startStep(19, 3))
        assertEquals(3, RendererVolume.startStep(100, 3))
        assertEquals(3, RendererVolume.startStep(null, 3))
    }

    @Test
    fun quieterRequestIsKeptAtStart() {
        assertEquals(1, RendererVolume.startStep(3, 3))
        assertEquals(0, RendererVolume.startStep(0, 3))
    }

    @Test
    fun laterStartKeepsTheSpeakersLevel() {
        assertEquals(7, RendererVolume.resumeBase(7, 7, 3))
        assertEquals(2, RendererVolume.resumeBase(2, 7, 3))
        assertEquals(7, RendererVolume.startStep(null, RendererVolume.resumeBase(7, 7, 3)))
        assertEquals(2, RendererVolume.startStep(7, RendererVolume.resumeBase(7, 7, 3)))
    }

    @Test
    fun unreadableOrLeftoverSilenceFallsBackToTheSafeStep() {
        assertEquals(3, RendererVolume.resumeBase(null, 7, 3))
        assertEquals(3, RendererVolume.resumeBase(0, 7, 3))
        assertEquals(0, RendererVolume.resumeBase(0, 0, 3))
    }

    @Test
    fun percentRoundTripsToTheSameRawStep() {
        for (raw in 0..30) {
            assertEquals(raw, RendererVolume.rawStep(RendererVolume.percent(raw)))
        }
    }
}
