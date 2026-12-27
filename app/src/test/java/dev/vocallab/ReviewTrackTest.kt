package dev.vocallab

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.RandomAccessFile
import kotlin.math.PI
import kotlin.math.sin

class ReviewTrackTest {
    @get:Rule val temp = TemporaryFolder()

    private fun withTake(rate: Int, count: Int, tone: (Int) -> Int, check: (ReviewReader) -> Unit) {
        val f = temp.newFile()
        WavFile(f, rate).use { wav ->
            val data = ShortArray(count) { i -> tone(i).toShort() }
            wav.append(data, count)
        }
        RandomAccessFile(f, "r").use { check(ReviewReader(it)) }
    }

    @Test fun previewUsesLastStableVocalAndRealFileTime() {
        val rate = 44100
        withTake(rate, rate * 7 + 800, { i ->
            when (i / rate) {
                1, 4 -> (12000*sin(2*PI*440*i/rate)).toInt()
                else -> 0
            }
        }) { reader ->
            val preview = reader.window(-1)!!
            assertTrue(preview.cursorMs in 4400L..4600L)
            assertEquals(7018L, preview.duration)
            assertEquals(160, preview.waveform.size)
            assertEquals(1f, preview.waveform.maxOrNull()!!, 1e-6f)
            assertEquals(0f, preview.waveform.first(), 0f)
            assertTrue(preview.frames.zipWithNext().all { (a,b) -> a.timeMs < b.timeMs })
            assertEquals(440.0, preview.frames.first { it.timeMs == preview.cursorMs }.hz, 1.5)
            assertEquals(preview.duration, preview.frames.last().timeMs)
            assertEquals(preview.duration, reader.window(Long.MAX_VALUE)!!.cursorMs)
        }
    }

    @Test fun scrubWindowIsBoundedAndReusesCachedFrames() {
        val rate = 16000
        withTake(rate, 34*rate, { 0 }) { reader ->
            val preview = reader.window(-1)!!
            assertEquals(3000L, preview.cursorMs)
            assertTrue(preview.waveform.all { it == 0f })
            val jumped = reader.window(21_200)!!
            assertTrue(jumped.frames.first().timeMs <= 15200)
            assertTrue(jumped.frames.last().timeMs >= 27200)
            assertTrue(jumped.frames.size <= 600)
            assertSame(jumped.frames, reader.window(21240)!!.frames)
            assertTrue(jumped.frames[80] === reader.window(22_100)!!.frames[40])
            assertNull(reader.window(10) { true })
            assertEquals(25L,reader.window(0)!!.frames.first().timeMs)
        }
    }

    @Test fun partialFrameNearEndDoesNotReadPastWav() {
        withTake(48000, 230, { 0 }) { reader ->
            val preview = reader.window(-1)!!
            assertEquals(4L, preview.duration)
            assertEquals(4L, preview.frames.single().timeMs)
        }
    }
}
