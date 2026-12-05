package io.github.trvny.wambridge.mobile

import kotlin.math.roundToInt

/**
 * Maps the controller's 0..100 volume to the M5's raw 0..30 steps.
 *
 * Until the renderer owns playback and has lifted from its silent start, a controller request is
 * only recorded: writing it would change whatever else the speaker is doing. The start step then
 * honours that request downwards only, never above its base: the safe step for the first playback
 * of a renderer session, the speaker's own level for later ones.
 */
internal object RendererVolume {
    private const val MAX_RAW = 30

    fun rawStep(percent: Int): Int =
        (percent.coerceIn(0, 100) * MAX_RAW / 100.0).roundToInt()

    fun percent(rawStep: Int): Int =
        (rawStep.coerceIn(0, MAX_RAW) * 100.0 / MAX_RAW).roundToInt()

    fun startStep(requestedPercent: Int?, baseStep: Int): Int =
        requestedPercent?.let { minOf(rawStep(it), baseStep) } ?: baseStep

    /**
     * Base for a start after this session has already played. [speakerStep] is read before the
     * speaker is silenced, so a level changed in between is kept. Zero is only believed if playback
     * ran at zero: otherwise it is what a start that never opened its stream leaves behind.
     */
    fun resumeBase(speakerStep: Int?, playedStep: Int, safeStep: Int): Int = when {
        speakerStep == null -> safeStep
        speakerStep > 0 || playedStep == 0 -> speakerStep.coerceIn(0, MAX_RAW)
        else -> safeStep
    }
}
