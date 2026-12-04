package io.github.trvny.wambridge.mobile

import kotlin.math.roundToInt

/**
 * Maps the controller's 0..100 volume to the M5's raw 0..30 steps.
 *
 * Until the renderer owns playback and has lifted from its silent start, a controller request is
 * only recorded: writing it would change whatever else the speaker is doing. The start step then
 * honours that request downwards only, never above the safe step.
 */
internal object RendererVolume {
    private const val MAX_RAW = 30

    fun rawStep(percent: Int): Int =
        (percent.coerceIn(0, 100) * MAX_RAW / 100.0).roundToInt()

    fun percent(rawStep: Int): Int =
        (rawStep.coerceIn(0, MAX_RAW) * 100.0 / MAX_RAW).roundToInt()

    fun startStep(requestedPercent: Int?, safeStep: Int): Int =
        requestedPercent?.let { minOf(rawStep(it), safeStep) } ?: safeStep
}
