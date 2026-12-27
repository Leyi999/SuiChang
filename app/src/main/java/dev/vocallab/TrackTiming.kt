package dev.vocallab

import kotlin.math.abs

/** [endNs] is exclusive. Both endpoints use the same monotonic time base. */
internal data class TrackTiming(val startNs: Long, val endNs: Long, val frames: Long, val rate: Int) {
    // Avoid stretching short takes, malformed timestamps, pauses or discontinuities.
    internal fun nsPerFrame(): Double {
        val nominal = 1_000_000_000.0 / rate
        if (frames < 3L * rate || endNs <= startNs) return nominal
        val observed = (endNs - startNs).toDouble() / frames
        return if (abs(observed / nominal - 1.0) <= 0.002) observed else nominal
    }
}

/** Gain in percent. A positive delay moves the vocal later relative to the accompaniment. */
internal data class MixSettings(val vocal: Int = 100, val music: Int = 20, val delayMs: Int = 0)
