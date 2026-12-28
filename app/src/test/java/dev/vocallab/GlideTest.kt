package dev.vocallab

import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import kotlin.math.*

class GlideTest {
    @get:Rule val temp=TemporaryFolder()

    @Test fun slideContinuesPastInterferingLowerToneAtLiveAndVideoCadence() {
        val rate = 48000
        val take=ShortArray(rate*2)
        for (fps in listOf(40,60,30)) {
            val analyzer = VoiceAnalysis(rate)
            var phase = 0.0
            val pcm = ShortArray(rate/fps)
            for (k in 0 until 2*fps) {
                for (i in pcm.indices) {
                    val t = (k*pcm.size+i).toDouble()/rate
                    val hz = 220 * 2.0.pow(1-abs(t-1))
                    phase += 2*PI*hz/rate
                    // Introduce a stationary lower tone partway through a continuous sweep.
                    val lower = if (t in .55..1.45) .32*sin(2*PI*206*t) else 0.0
                    pcm[i] = (10000*(sin(phase) + .15*sin(2*phase) + lower)).roundToInt().toShort()
                }
                pcm.copyInto(take,k*pcm.size)
                val frame = analyzer.process(pcm,pcm.size)
                if (frame.timeMs<100) continue
                val expected = 57+12*(1-abs(frame.timeMs/1000.0-.025-1))
                assertTrue("Dropped slide at $fps fps, ${frame.timeMs} ms",frame.hz>0)
                assertEquals("Glide at $fps fps, ${frame.timeMs} ms",expected,VoiceAnalysis.midi(frame.hz),.8)
            }
        }
        val file=temp.newFile("sweep.wav")
        WavFile(file,rate).use { it.append(take,take.size) }
        RandomAccessFile(file,"r").use {
            val frames = ReviewReader(it).window(1025)!!.frames
            for (f in frames.filter { it.timeMs in 900L..1200L })
                assertTrue("Octave error at page boundary ${f.timeMs}",f.hz in 350.0..460.0)
        }
    }

    @Test fun silenceAndRealOctaveChangeStayDistinct() {
        val a = VoiceAnalysis(48000)
        val pcm = ShortArray(1200)
        fun note(hz:Double,second:Double=0.0):VoiceAnalysis.Frame {
            var f: VoiceAnalysis.Frame? = null
            repeat(8) { k ->
                for (i in pcm.indices) {
                    val phase = 2*PI*hz*(k*pcm.size+i)/48000
                    pcm[i] = (2600*sin(phase)+second*sin(2*phase)).roundToInt().toShort()
                }
                f=a.process(pcm,pcm.size)
            }
            return f!!
        }
        assertEquals(440.0,note(440.0).hz,2.0)
        assertEquals(220.0,note(220.0,20000.0).hz,2.0)
        assertEquals(0.0,note(0.0).hz,0.0)
        val high=note(880.0)
        assertEquals(880.0,high.hz,3.0)
        assertTrue(high.noteDb[81] > high.noteDb[69]+20)
        assertFalse(PitchRange.joins(57f,69f,25,false))
        assertFalse(PitchRange.joins(57f,57f,100,true))
        assertFalse(PitchRange.joins(57f,60f,50,true))
        assertTrue(PitchRange.joins(57f,57.4f,50,true))
    }

    @Test fun detectorRecognizesBothEndsOfThePracticeRange() {
        for (fps in listOf(30,40,60)) {
            val detector=VoiceAnalysis(48000)
            val pcm=ShortArray(48000/fps)
            for (hz in listOf(65.406,587.33,65.406)) {
                for (k in 0 until fps/2) {
                    for (i in pcm.indices) {
                        val t=(pcm.size*k+i)/48000.0
                        pcm[i]=(12000*sin(2*PI*hz*t)).roundToInt().toShort()
                    }
                    val frame=detector.process(pcm,pcm.size)
                    if (k>=fps/5) assertEquals(hz,frame.hz,1.0)
                }
            }
        }
    }

    @Test fun practiceRangeFitsC2ToD5AndRestoresAfterZoom() {
        val home=PitchScale.PRACTICE
        assertEquals(50f, home.rows, 0f)
        assertEquals(55f, home.center, 0f)
        for (note in listOf(36f,74f))
            assertEquals(.12f, .5f-abs(note-home.center)/home.rows, .0001f)
        for (request in listOf(25f,55f,90f)) {
            assertEquals(home.center,PitchRange.centered(request,home.rows),0f)
            val wide=PitchScale.WIDE
            assertEquals(wide.center,PitchRange.centered(request,wide.rows),0f)
            for (n in 10..65) {
                val center=PitchRange.centered(request,n.toFloat())
                assertTrue(center-n*.5f>=25 && center+n*.5f<=90)
            }
        }
    }

    @Test fun wideAxisContainsDetectorRangeWithMargin() {
        assertEquals(65f,PitchScale.WIDE.rows,0f)
        val lo=(PitchScale.WIDE.center-PitchScale.WIDE.rows/2).toInt()
        val hi=(PitchScale.WIDE.center+PitchScale.WIDE.rows/2).toInt()
        val notes=(lo..hi).filter { PitchRange.label(it,6f) }.map(VoiceAnalysis::note)
        assertEquals("D1",notes.first())
        assertEquals("F6",notes.last())
        assertEquals(listOf("C4","D4","E4","F4","G4","A4","B4"),notes.filter { it.endsWith("4") })
        for (step in listOf(1.4f,2.6f,3.6f,4.3f,4.7f,5f,6f,8f,10f,12f,32f)) {
            val size=PitchRange.font(step)
            val positions=(lo..hi).filter { PitchRange.label(it,step) }
                .map { it*step-PitchRange.labelOffset(it,step) }
            assertTrue("Crowded at $step",positions.zipWithNext().all { (a,b)->b-a>size*.85f })
        }
        for (hz in listOf(60.0,1250.0))
            assertTrue(abs(VoiceAnalysis.midi(hz)-PitchScale.WIDE.center)<PitchScale.WIDE.rows/2-1)
    }
}
