package io.github.trvny.wambridge.mobile

import android.content.Context
import android.content.Intent

/**
 * One owner for speaker-control routing used by the app and home-screen widget.
 *
 * Radio owns the WAM channel while it is active, the renderer must not be
 * interrupted, and direct speaker commands need the channel to be free: all of
 * them with the renderer off, volume and mute also while it is on but idle.
 */
internal object SpeakerControls {
    enum class Action { PLAY_PAUSE, MUTE, VOLUME_DOWN, VOLUME_UP }
    enum class Destination { SETTINGS, RADIO }

    data class Outcome(
        val message: String? = null,
        val destination: Destination? = null,
    )

    fun perform(context: Context, action: Action): Outcome = SpeakerControlGate.serial {
        val appContext = context.applicationContext
        if (RadioService.active) {
            appContext.startService(
                Intent(appContext, RadioService::class.java).apply {
                    this.action = when (action) {
                        Action.PLAY_PAUSE -> RadioService.ACTION_TOGGLE_PAUSE
                        Action.MUTE -> RadioService.ACTION_MUTE
                        Action.VOLUME_DOWN -> RadioService.ACTION_VOLUME_DOWN
                        Action.VOLUME_UP -> RadioService.ACTION_VOLUME_UP
                    }
                },
            )
            return@serial Outcome()
        }

        check(rendererAllows(action, RendererService.phase, RendererService.holdsSpeaker)) {
            "The DLNA renderer has this control for now"
        }

        SpeakerSession.whileIdle(appContext) { performIdle(appContext, action) }
    }

    /** Play/pause stays with the renderer while it is on: it could start TuneIn under it. */
    fun rendererAllows(
        action: Action,
        phase: RendererService.Phase,
        holdsSpeaker: Boolean,
    ): Boolean = when (phase) {
        RendererService.Phase.STOPPED -> true
        RendererService.Phase.RUNNING -> action != Action.PLAY_PAUSE && !holdsSpeaker
        RendererService.Phase.STARTING, RendererService.Phase.STOPPING -> false
    }

    private fun performIdle(appContext: Context, action: Action): Outcome {
        val target = SpeakerTarget.resolve(appContext)
            ?: return Outcome(
                message = "No WAM speaker found",
                destination = Destination.SETTINGS,
            )

        return when (action) {
            Action.PLAY_PAUSE -> when (SpeakerRemote.toggleNativePlayback(appContext, target)) {
                SpeakerRemote.PlaybackToggleResult.PAUSED -> {
                    SpeakerStateStore.update {
                        it.copy(
                            owner = SpeakerOwner.RADIO,
                            playback = SpeakerPlaybackState.PAUSED,
                            speakerIp = target,
                            source = it.source ?: "TuneIn",
                            status = "TuneIn paused",
                            lastError = null,
                        )
                    }
                    Outcome("TuneIn paused")
                }

                SpeakerRemote.PlaybackToggleResult.PLAYING -> {
                    SpeakerStateStore.update {
                        it.copy(
                            owner = SpeakerOwner.RADIO,
                            playback = SpeakerPlaybackState.PLAYING,
                            speakerIp = target,
                            source = it.source ?: "TuneIn",
                            status = "TuneIn playing",
                            lastError = null,
                        )
                    }
                    Outcome("TuneIn playing")
                }

                SpeakerRemote.PlaybackToggleResult.NO_NATIVE_PLAYBACK ->
                    Outcome(destination = Destination.RADIO)
            }

            Action.MUTE -> {
                val muted = SpeakerRemote.toggleMute(appContext, target)
                RendererService.noteAppMute(muted)
                SpeakerStateStore.update {
                    it.copy(
                        speakerIp = target,
                        muted = muted,
                        status = if (muted) "Muted" else "Unmuted",
                        lastError = null,
                    )
                }
                Outcome(if (muted) "Muted" else "Unmuted")
            }

            Action.VOLUME_DOWN -> {
                var wrote = false
                val volume = SpeakerRemote.changeVolume(appContext, target, -1) { wrote = true }
                if (wrote) {
                    RendererService.noteAppVolume(volume)
                    RendererService.noteAppMute(false)
                }
                SpeakerStateStore.update {
                    it.copy(
                        speakerIp = target,
                        volume = volume,
                        muted = if (wrote) false else it.muted,
                        status = "Volume $volume",
                        lastError = null,
                    )
                }
                Outcome("Volume $volume")
            }

            Action.VOLUME_UP -> {
                var wrote = false
                val volume = SpeakerRemote.changeVolume(appContext, target, 1) { wrote = true }
                if (wrote) {
                    RendererService.noteAppVolume(volume)
                    RendererService.noteAppMute(false)
                }
                SpeakerStateStore.update {
                    it.copy(
                        speakerIp = target,
                        volume = volume,
                        muted = if (wrote) false else it.muted,
                        status = "Volume $volume",
                        lastError = null,
                    )
                }
                Outcome("Volume $volume")
            }
        }
    }
}
