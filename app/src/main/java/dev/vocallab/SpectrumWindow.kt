package dev.vocallab

import kotlin.math.*

/** Frequency display settings do not affect the analysis passband. */
internal data class SpectrumOptions(
    val ceiling: Int = 5000,
    val gain: Int = 0,
    val averageMs: Int = 200,
    val pitchBackdrop: Boolean = false,
    val viewport: PitchViewport = PitchViewport()
) {
    init {
        require(ceiling in 3000..8000 && ceiling%500==0)
        require(gain in -24..24 && averageMs in 0..500)
    }
    val bins get() = ceiling/50
}

/** Read only the trailing window, so scrubbing never includes a future syllable. */
internal object SpectrumWindow {
    private fun first(frames:List<VoiceAnalysis.Frame>, at:Int, ms:Int):Int {
        val start=frames[at].timeMs-ms
        var i=at
        while (i>0 && frames[i-1].timeMs>start) i--
        return i
    }

    /** Percentage of 0–8 kHz power in 2–4 kHz. Unvoiced audio has no readout. */
    fun share2to4k(frames:List<VoiceAnalysis.Frame>, at:Int, ms:Int):Double {
        val last=frames.getOrNull(at) ?: return Double.NaN
        if (last.hz<=0 || last.rmsDb < -57) return Double.NaN
        var selected=0.0
        var total=0.0
        for (i in first(frames,at,ms)..at) {
            selected+=frames[i].power2to4k
            total+=frames[i].power0to8k
        }
        return if (total>0) 100*selected/total else Double.NaN
    }

    /** Only the peak plot needs a complete averaged spectrum. */
    fun peaks(frames:List<VoiceAnalysis.Frame>, at:Int, ms:Int):FloatArray? {
        val last=frames.getOrNull(at) ?: return null
        val from=first(frames,at,ms)
        if (from==at) return last.spectrum
        val count=at-from+1
        return FloatArray(Spectrum.BANDS) { bin ->
            var power=0.0
            for (i in from..at) power+=10.0.pow(frames[i].spectrum[bin]/10.0)
            (10*log10((power/count).coerceAtLeast(1e-12))).toFloat()
        }
    }
}
