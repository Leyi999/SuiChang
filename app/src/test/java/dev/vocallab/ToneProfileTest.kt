package dev.vocallab

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.*

class ToneProfileTest {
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
            val p=ToneProfile.at(frames,frames.lastIndex,200)!!
            assertEquals(220.0,frame.hz,2.0)
            assertTrue(frame.harmonics[13]>-22f)
            assertTrue(frame.harmonics[19]>-22f)
            assertEquals(100.0/7,p.first,0.25)
            assertEquals(200.0/7,p.second,0.25)
            assertEquals(10*log10(.75),p.balance,.06)
        }
    }

    @Test fun displayLimitsAndGainDoNotChangeMeasurements() {
        val a=signal { sin(200*it)+.4*sin(2800*it)+.2*sin(6400*it) }
        val b=signal { .5*sin(200*it)+.2*sin(2800*it)+.1*sin(6400*it) }
        val p=ToneProfile.at(a,11,SpectrumOptions(5000,20).averageMs)!!
        val q=ToneProfile.at(b,11,SpectrumOptions(8000,-20).averageMs)!!
        assertEquals(100*.16/1.2,p.second,.08)
        assertEquals(p.second,q.second,.08)
        assertEquals(p.peaks.maxOrNull()!!,p.maximum,0f)
        assertEquals(6.02,(p.maximum-q.maximum).toDouble(),.1)
        assertEquals(100,SpectrumOptions().bins)
        assertEquals(160,SpectrumOptions(8000).bins)
    }

    @Test fun averagingIsTrailingAndReferenceIsIndependent() {
        val low=signal { sin(200*it) }
        val high=signal { sin(200*it)+sin(2800*it) }
        val all=low+high.mapIndexed { i,f ->
            VoiceAnalysis.Frame(f.hz,10000.0,4000.0,false,325L+i*25L).also {
                f.spectrum.copyInto(it.spectrum)
                f.bandPower.copyInto(it.bandPower)
            }
        }
        val a=ToneProfile.at(all,11,200)!!
        assertEquals(0.0,a.second,.01)
        assertEquals(50.0,ToneProfile.at(all,15,0)!!.second,.2)
        assertTrue(ToneProfile.at(all,15,200)!!.second in 20.0..41.0)
        assertEquals(0.0,a.second,.01)
        assertNull(ToneProfile.at(all,-1,200))
    }

    @Test fun silencePureTonesAndHighNotesHaveNoFormantTriplet() {
        for(freq in listOf(0,120,500)) {
            val frames=signal { sin(freq*it) }
            val p=ToneProfile.at(frames,11,200)!!
            if(freq==0) {
                assertFalse(p.voiced)
                assertTrue(p.first.isNaN())
                assertTrue(p.balance.isNaN())
            }
            assertNull(p.formants)
        }
    }

    @Test fun estimatesKnownSyntheticVowelResonances() {
        // Five second-order resonators driven by a tilted harmonic source.
        val expected=listOf(600,1450,2650,3500,4400)
        val amps=(1..40).map { harmonic ->
            val x=2*PI*(120*harmonic)/10000
            val r=exp(-PI*120/10000)
            var mag=1.0/harmonic
            for (hz in expected) {
                val a=2*r*cos(2*PI*hz/10000)
                mag/=hypot(1-a*cos(x)+r*r*cos(2*x),a*sin(x)-r*r*sin(2*x))
            }
            mag
        }
        val norm=amps.sum()
        val vowel=signal { t -> amps.indices.sumOf { amps[it]*sin(120*(it+1)*t) }/norm }
        val p=ToneProfile.at(vowel,vowel.lastIndex,200)!!
        assertEquals(120.0,p.pitch,1.0)
        assertNotNull(p.formants)
        for (i in 0..2) assertEquals(expected[i].toDouble(),p.formants!!.hz[i].toDouble(),130.0)
    }
}
