package com.mahadi.claudesessions.ui

import javax.swing.Timer
import kotlin.math.pow

/**
 * The few animations this plugin has, kept in one place so they share a curve and can be turned off.
 *
 * Motion is spent only where it explains a change: the input box growing as you type, a pill
 * fading in. Scrolling, searching and sending are things done many times in a sitting, so they
 * never animate: a delay on those reads as lag, not polish.
 */
internal object Motion {

    private const val FRAME_MILLIS = 15

    /** Tests turn this off so a snapshot shows where an animation ends, not a frame from its middle. */
    @Volatile
    var enabled: Boolean = true

    /** Starts fast and settles: the response is felt at once, which is what makes 120ms feel instant. */
    fun easeOut(progress: Double): Double = 1.0 - (1.0 - progress).pow(4)

    /**
     * Calls [onFrame] with 0.0 up to 1.0 over [durationMillis], eased. Returns the timer so a newer
     * animation can cancel this one: an interrupted tween must stop, not fight the next one.
     */
    fun run(durationMillis: Int, onFrame: (Double) -> Unit, onDone: () -> Unit = {}): Timer? {
        if (!enabled || durationMillis <= 0) {
            onFrame(1.0)
            onDone()
            return null
        }
        val startedAt = System.nanoTime()
        lateinit var timer: Timer
        timer = Timer(FRAME_MILLIS) {
            val elapsedMillis = (System.nanoTime() - startedAt) / 1_000_000.0
            val progress = (elapsedMillis / durationMillis).coerceAtMost(1.0)
            onFrame(easeOut(progress))
            if (progress >= 1.0) {
                timer.stop()
                onDone()
            }
        }
        timer.start()
        return timer
    }
}
