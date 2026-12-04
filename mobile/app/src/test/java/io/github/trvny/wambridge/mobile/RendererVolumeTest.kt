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
    fun percentRoundTripsToTheSameRawStep() {
        for (raw in 0..30) {
            assertEquals(raw, RendererVolume.rawStep(RendererVolume.percent(raw)))
        }
    }
}
