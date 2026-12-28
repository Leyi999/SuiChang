package dev.vocallab

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class SpectrumWindowTest {
    private fun signal(rate:Int=48000, sample:(Double)->Double):List<VoiceAnalysis.Frame> {
        val a=VoiceAnalysis(rate)
        return List(12) { n ->
            val pcm=ShortArray(rate/40) { i -> (sample(2*PI*(n*(rate/40)+i)/rate)*10000).roundToInt().toShort() }
            a.process(pcm,pcm.size)
        }
    }

    @Test fun summedBinPowerAndHigherHarmonics() {
        for(rate in listOf(16000,32000,44100,48000)) {
            val frames=signal(rate) { t -> sin(220*t)+.5*sin(2200*t)+.5*sin(3080*t)+.5*sin(4400*t) }
            val frame=frames.last()
            val share=SpectrumWindow.share2to4k(frames,frames.lastIndex,200)
            assertEquals(220.0,frame.hz,2.0)
            assertTrue(frame.harmonics[13]>-22f)
            assertTrue(frame.harmonics[19]>-22f)
            assertEquals(200.0/7,share,0.25)
        }
    }

    @Test fun displayLimitsAndGainDoNotChangeMeasurements() {
        val a=signal { sin(200*it)+.4*sin(2800*it)+.2*sin(6400*it) }
        val b=signal { .5*sin(200*it)+.2*sin(2800*it)+.1*sin(6400*it) }
        val p=SpectrumWindow.share2to4k(a,11,SpectrumOptions(5000,20).averageMs)
        val q=SpectrumWindow.share2to4k(b,11,SpectrumOptions(8000,-20).averageMs)
        assertEquals(100*.16/1.2,p,.08)
        assertEquals(p,q,.08)
        val peakA=SpectrumWindow.peaks(a,11,200)!!.maxOrNull()!!
        val peakB=SpectrumWindow.peaks(b,11,200)!!.maxOrNull()!!
        assertEquals(6.02,(peakA-peakB).toDouble(),.1)
        assertEquals(100,SpectrumOptions().bins)
        assertEquals(160,SpectrumOptions(8000).bins)
    }

    @Test fun powerShareUsesOnlyTrailingFrames() {
        val low=signal { sin(200*it) }
        val high=signal { sin(200*it)+sin(2800*it) }
        val all=low+high.mapIndexed { i,f ->
            VoiceAnalysis.Frame(f.hz,10000.0,4000.0,false,325L+i*25L).also {
                f.spectrum.copyInto(it.spectrum)
                it.power0to8k=f.power0to8k
                it.power2to4k=f.power2to4k
            }
        }
        assertEquals(0.0,SpectrumWindow.share2to4k(all,11,200),.01)
        assertEquals(50.0,SpectrumWindow.share2to4k(all,15,0),.2)
        assertTrue(SpectrumWindow.share2to4k(all,15,200) in 20.0..41.0)
        assertTrue(SpectrumWindow.share2to4k(all,-1,200).isNaN())
    }

    @Test fun silentFramesHaveNoShareAndNoPeaks() {
        val frames=signal { 0.0 }
        assertTrue(SpectrumWindow.share2to4k(frames,11,200).isNaN())
        assertTrue(SpectrumWindow.peaks(frames,11,200)!!.all { it<=-119f })
        assertNull(SpectrumWindow.peaks(frames,-1,200))
    }

    @Test fun peakAverageUsesPowerAndExcludesFutureFrames() {
        val frames=listOf(-20f,-10f,0f).mapIndexed { i,db ->
            VoiceAnalysis.Frame(220.0,8000.0,4000.0,false,i*25L).also { it.spectrum.fill(db) }
        }
        assertEquals(-10f,SpectrumWindow.peaks(frames,1,0)!![0],0f)
        assertEquals(-10f,SpectrumWindow.peaks(frames,1,25)!![0],0f)
        assertEquals(10*log10(.055),SpectrumWindow.peaks(frames,1,50)!![0].toDouble(),.0001)
    }
}
