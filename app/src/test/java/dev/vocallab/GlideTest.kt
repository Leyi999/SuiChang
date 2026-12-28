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

    @Test fun draggingWorksAtEveryScaleAndPinchPreservesTheTouchedPitch() {
        for (span in listOf(10f,21.7f,32f,49.99f,50f,54.5f,65f)) {
            val start=PitchViewport(56f,span)
            val moved=start.transform(.16f,.28f)
            assertEquals(start.noteAt(.16f),moved.noteAt(.28f),.0001f)
            assertEquals(span,moved.rows,0f)
            assertTrue(moved.center>start.center)
            val zoom=moved.transform(.32f,.26f,1.37f)
            assertEquals(moved.noteAt(.32f),zoom.noteAt(.26f),.0001f)
            assertTrue(zoom.rows<=moved.rows)
        }
        val view=PitchViewport(64f,32f)
        assertEquals(10f,view.transform(.5f,.5f,50f).rows,0f)
        assertEquals(65f,view.transform(.5f,.5f,.1f).rows,0f)
        assertEquals(23f,view.transform(1f,0f).noteAt(1f),0f)
        assertEquals(97f,view.transform(0f,1f).noteAt(0f),0f)
    }

    @Test fun extremePansKeepUsefulNoteLabelsAndAllowMovementAtAnyZoom() {
        for (rows in listOf(10f,24f,32f,50f,62.5f,65f)) {
            val start=PitchViewport(60f,rows)
            val low=start.transform(1f,-5f)
            val high=start.transform(0f,6f)
            assertTrue(low.noteAt(1f)>=23f)
            assertTrue(high.noteAt(0f)<=97f)
            assertTrue(high.center-low.center>=9f)
            assertEquals(low,PitchViewport.bounded(34f,rows))
            assertEquals(high,PitchViewport.bounded(88f,rows))
        }
        val low=PitchViewport.bounded(34f,65f)
        val notes=(low.noteAt(1f).toInt()..low.noteAt(0f).toInt())
            .filter { PitchRange.label(it,6f) && it>low.noteAt(1f) }.map(VoiceAnalysis::note)
        assertEquals("C1",notes.first())
        assertTrue(notes.containsAll(listOf("C2","D5")))
    }

    @Test fun centerFitsThePhraseAndVideoIncludesTheRestOfTheTake() {
        val extent=PitchExtent()
        assertEquals(PitchViewport(),extent.fitted())
        var time=0L
        fun add(note:Int) {
            time+=25
            extent.add(VoiceAnalysis.Frame(440*2.0.pow((note-69)/12.0),8000.0,6000.0,false,time))
        }
        for (note in 52..74) add(note)
        add(36) // single isolated outlier
        val phrase=extent.fitted()
        assertEquals(63f,phrase.center,.001f)
        assertEquals(29.04f,phrase.rows,.001f)
        assertEquals(phrase,extent.forVideo(phrase))
        add(36)
        val full=extent.forVideo(phrase)
        assertTrue(full.noteAt(1f)<36 && full.noteAt(0f)>74)
        assertEquals(full,extent.forVideo(full))
    }

    @Test fun wideAxisContainsDetectorRangeWithMargin() {
        val wide=PitchViewport(57.5f,65f)
        val lo=wide.noteAt(1f).toInt()
        val hi=wide.noteAt(0f).toInt()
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
            assertTrue(abs(VoiceAnalysis.midi(hz)-wide.center)<wide.rows/2-1)
    }
}
