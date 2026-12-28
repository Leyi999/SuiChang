package dev.vocallab

import kotlin.math.*

/** Frequency display settings do not affect the analysis passband. */
internal data class SpectrumOptions(
    val ceiling: Int = 5000,
    val gain: Int = 0,
    val averageMs: Int = 200
) {
    init {
        require(ceiling in 3000..8000 && ceiling%500==0)
        require(gain in -24..24 && averageMs in 0..500)
    }
    val bins get() = ceiling/50
}

/** A snapshot of one short window of dry voice. No PCM or recording paths are retained. */
internal class ToneProfile private constructor(
    val peaks: FloatArray,
    val envelope: FloatArray,
    val pitch: Double,
    val first: Double,
    val second: Double,
    val balance: Double,
    val tilt: Double,
    val formants: Formants?
) {
    val voiced get() = pitch>0
    val maximum = envelope.maxOrNull() ?: -120f

    companion object {
        private fun db(x:Double) = 10*log10(x.coerceAtLeast(1e-12))

        /** Average linear powers over a trailing interval, never across a future syllable. */
        fun at(frames: List<VoiceAnalysis.Frame>, at:Int, averageMs:Int, detail:Boolean=true): ToneProfile? {
            val last=frames.getOrNull(at) ?: return null
            val energy=DoubleArray(Spectrum.BANDS)
            val peakPower=DoubleArray(Spectrum.BANDS)
            var n=0
            var stable=0
            var clipped=false
            for (j in at downTo 0) {
                val f=frames[j]
                if (j!=at && last.timeMs-f.timeMs>=averageMs) break
                for (i in energy.indices) {
                    energy[i]+=f.bandPower[i].toDouble()
                    peakPower[i]+=10.0.pow(f.spectrum[i]/10.0)
                }
                if (f.hz>0 && abs(f.hz-last.hz)<last.hz*.065) stable++
                clipped=clipped || f.nearFull
                n++
            }
            val peaks=FloatArray(energy.size) { db(peakPower[it]/n).toFloat() }
            val pitch=if (last.rmsDb >= -57) last.hz else 0.0
            val envelope=smooth(peakPower,n,pitch)
            val all=energy.sum()
            fun sum(a:Int,b:Int):Double {
                var s=0.0
                for (i in a/50 until b/50) s+=energy[i]
                return s
            }
            fun share(a:Int,b:Int) = if (all>0) 100*sum(a,b)/all else Double.NaN
            val high=sum(2000,8000)
            val low=sum(0,2000)
            val balance=if(high>0 && low>0) db(high/low) else Double.NaN
            // Regression against log2 frequency, using five octave bands of mean power density.
            var tilt=0.0
            for (i in 0..4) {
                val start=250 shl i
                val power=sum(start,2*start)/(start/50)
                if (power<=0) { tilt=Double.NaN; break }
                tilt+=(i-2)*db(power)/10
            }
            val estimate=if (detail && !clipped && pitch in 65.0..350.0 && stable*4>=3*n)
                Formants.fit(energy,pitch,stable) else null
            return ToneProfile(peaks,envelope,pitch,share(1000,3000),share(2000,4000),balance,tilt,estimate)
        }

        // A smoothed spectral contour, not three selected harmonic spikes.
        private fun smooth(power:DoubleArray, count:Int, pitch:Double):FloatArray {
            val radius=(pitch/50).roundToInt().coerceIn(4,14)
            return FloatArray(power.size) { i ->
                var sum=0.0
                var weights=0.0
                for (j in max(0,i-radius)..min(power.lastIndex,i+radius)) {
                    val weight=(radius+1-abs(j-i)).toDouble()
                    sum+=power[j]*weight
                    weights+=weight
                }
                db(sum/(weights*count)).toFloat()
            }
        }
    }
}

/** Approximate LPC envelope from the 0–5 kHz band powers. Suppress ambiguous triplets. */
internal data class Formants(val hz:List<Int>, val stable:Boolean) {
    companion object {
        private const val ORDER=14
        private const val BINS=100
        private val cosines=Array(ORDER+1) { k -> DoubleArray(BINS) { i -> cos(PI*k*(i+.5)/BINS) } }
        private val real=Array(201) { i -> DoubleArray(ORDER+1) { k -> cos(PI*k*i/200) } }
        private val imag=Array(201) { i -> DoubleArray(ORDER+1) { k -> sin(PI*k*i/200) } }

        fun fit(power:DoubleArray, pitch:Double, stableFrames:Int):Formants? {
            // Low-pass to 5 kHz, pre-emphasize, then invert the power spectrum to get autocorrelation.
            val r=DoubleArray(ORDER+1)
            for (i in 0 until BINS) {
                val weight=power[i]*(1+.97*.97-1.94*cosines[1][i])
                for (k in r.indices) r[k]+=weight*cosines[k][i]
            }
            if (r[0]<=1e-10) return null
            // Order 10 favours broad peaks. The second fit can resolve closer resonances.
            val broad=solve(r,10)
            val fine=solve(r,ORDER)
            if (broad==null || fine==null) return (broad ?: fine)?.copy(stable=false)
            val delta=broad.hz.indices.maxOf { abs(broad.hz[it]-fine.hz[it]) }
            if (delta>250) return null
            return Formants(broad.hz,delta<=100 && pitch<230 && stableFrames>=5 &&
                broad.stable && fine.stable)
        }

        private fun solve(r:DoubleArray, order:Int):Formants? {
            val a=DoubleArray(order+1)
            a[0]=1.0
            var error=r[0]*1.0001
            for (i in 1..order) {
                var residual=r[i]
                for (k in 1 until i) residual+=a[k]*r[i-k]
                val reflection=-residual/error
                if (abs(reflection)>=1) return null
                val prev=a.copyOf()
                for (k in 1 until i) a[k]+=reflection*prev[i-k]
                a[i]=reflection
                error*=1-reflection*reflection
            }
            val curve=DoubleArray(real.size) { i ->
                var x=0.0
                var y=0.0
                for (k in a.indices) { x+=a[k]*real[i][k]; y+=a[k]*imag[i][k] }
                -10*log10((x*x+y*y).coerceAtLeast(1e-12))
            }
            val candidates=mutableListOf<Int>()
            var weakest=Double.POSITIVE_INFINITY
            for (i in 8..156) {
                if (curve[i]<curve[i-1] || curve[i]<=curve[i+1]) continue
                var l=curve[i]
                var h=l
                for (j in max(0,i-15)..i) l=min(l,curve[j])
                for (j in i..i+15) h=min(h,curve[j])
                val prominence=curve[i]-max(l,h)
                if (prominence<2.0) continue
                weakest=min(weakest,prominence)
                candidates+=i*25
                if (candidates.size==3) break
            }
            if (candidates.size<3) return null
            val (f1,f2,f3)=candidates
            if (f1 !in 180..1250 || f2 !in 650..2950 || f3 !in 1650..3900 ||
                f2-f1<225 || f3-f2<225) return null
            // Qualitative stability cue only. High F0 gives sparse evidence between harmonics.
            return Formants(candidates,weakest>=3)
        }
    }
}
