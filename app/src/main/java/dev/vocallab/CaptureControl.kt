package dev.vocallab

import java.io.File
import java.util.Random
import kotlin.math.min

/** A quiet, deterministic noise check. The user initiates playback with consent. */
internal object CaptureControl {
    fun make(file: File) {
        val noise = Random(1907L)
        val rate = StereoWav.RATE
        val fade = rate / 12
        val burst = rate * 3 / 5
        StereoWav.write(file) { out ->
            var filtered = 0.0
            // Six short, softly gated bursts. Keep both channels identical so that
            // either channel, a mono fold-down or a single ear is sufficient.
            repeat(rate * 6) { i ->
                val within = i % rate - rate / 5
                val ramp = min(within, burst - within).coerceIn(0, fade).toDouble() / fade
                filtered += 0.22 * ((noise.nextDouble() * 2 - 1) - filtered)
                val sample = 1750.0 * filtered * ramp
                out.add(sample, sample)
            }
        }
    }
}
