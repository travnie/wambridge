package io.github.trvny.wambridge.mobile

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SpeakerControlsGateTest {
    private fun allows(action: SpeakerControls.Action, phase: RendererService.Phase, holds: Boolean) =
        SpeakerControls.rendererAllows(action, phase, holds)

    @Test
    fun everythingIsAllowedWithTheRendererOff() {
        SpeakerControls.Action.entries.forEach {
            assertTrue(allows(it, RendererService.Phase.STOPPED, false))
            assertTrue(allows(it, RendererService.Phase.STOPPED, true))
        }
    }

    @Test
    fun idleRendererLeavesVolumeAndMuteButNotPlayPause() {
        assertTrue(allows(SpeakerControls.Action.VOLUME_UP, RendererService.Phase.RUNNING, false))
        assertTrue(allows(SpeakerControls.Action.VOLUME_DOWN, RendererService.Phase.RUNNING, false))
        assertTrue(allows(SpeakerControls.Action.MUTE, RendererService.Phase.RUNNING, false))
        assertFalse(allows(SpeakerControls.Action.PLAY_PAUSE, RendererService.Phase.RUNNING, false))
    }

    @Test
    fun nothingRunsWhileTheRendererHoldsTheSpeakerOrChangesPhase() {
        SpeakerControls.Action.entries.forEach {
            assertFalse(allows(it, RendererService.Phase.RUNNING, true))
            assertFalse(allows(it, RendererService.Phase.STARTING, false))
            assertFalse(allows(it, RendererService.Phase.STOPPING, false))
        }
    }
}
