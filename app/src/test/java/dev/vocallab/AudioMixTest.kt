package dev.vocallab

import android.media.AudioFormat
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

class AudioMixTest {
    @get:Rule val temp = TemporaryFolder()
    private fun path(name: String) = File(temp.root, name)
    private val vocal get() = path("take.wav")
    private val music get() = path("take.music.wav")
    private val rendered get() = path("mix.wav")

    private fun dry(samples: ShortArray, rate: Int = 48000) {
        WavFile(vocal, rate).use { it.append(samples, samples.size) }
    }

    private fun result(file: File = rendered): ShortArray {
        val b = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(0x46464952, b.getInt(0))
        assertEquals(b.capacity() - 8, b.getInt(4))
        assertEquals(2, b.getShort(22).toInt())
        assertEquals(48000, b.getInt(24))
        assertEquals(48000 * 4, b.getInt(28))
        assertEquals(16, b.getShort(34).toInt())
        assertEquals(b.capacity() - 44, b.getInt(40))
        b.position(44)
        return ShortArray(b.remaining() / 2) { b.short }
    }

    @Test fun stereoGainAndSourceIntegrity() {
        dry(shortArrayOf(500, 1000, -2500))
        StereoWav.write(music) {
            it.add(1000.0, -1000.0)
            it.add(-5000.0, 10000.0)
        }
        val before = vocal.readBytes()
        val original = music.readBytes()
        AudioMix.render(vocal, rendered, MixSettings())
        assertArrayEquals(shortArrayOf(700,300, 0,3000, -2500,-2500), result())
        assertArrayEquals(before, vocal.readBytes())
        assertArrayEquals(original, music.readBytes())
    }

    @Test fun commonPeakScalePreservesBalance() {
        dry(shortArrayOf(20000, 10000))
        StereoWav.write(music) { it.add(30000.0, -30000.0) }
        AudioMix.render(vocal, rendered, MixSettings(100,100))
        assertArrayEquals(shortArrayOf(32767, -6553, 6553, 6553), result())
    }

    @Test fun dryFallbackResamplesAndCompletes() {
        dry(ShortArray(44100) { 1111 }, 44100)
        val updates = mutableListOf<Int>()
        rendered.createNewFile()
        AudioMix.render(vocal, rendered, MixSettings(), updates::add)
        val samples = result()
        assertEquals(96000, samples.size)
        assertTrue(samples.all { it == 1111.toShort() })
        assertEquals(100, updates.last())
        assertEquals(0, updates.first())
        assertTrue(updates.zipWithNext().all { (a,b) -> b > a })
    }

    @Test fun bothDirectionsOfDelayKeepDryTimeline() {
        dry(ShortArray(960) { if (it == 480) 100 else 0 })
        StereoWav.write(music) { wav ->
            repeat(960) { wav.add(if (it == 240) 1000.0 else 0.0, 0.0) }
        }
        AudioMix.saveTiming(vocal,
            TrackTiming(0,20_000_000,960,48000),
            TrackTiming(5_000_000,25_000_000,960,48000))
        for (delay in listOf(-2, 0, 3)) {
            val out = path("mixed-$delay.wav")
            AudioMix.render(vocal, out, MixSettings(100,100,delay))
            val samples = result(out)
            assertEquals(100, samples[480 * 2 + 1].toInt())
            assertEquals(if (delay == 0) 1100 else 1000, samples[(480 - delay * 48) * 2].toInt())
        }
    }

    @Test fun driftAndInvalidClockGuard() {
        val frames = 192000
        dry(ShortArray(frames))
        StereoWav.write(music) { wav ->
            repeat(frames) { wav.add(if (it == 144000) 20000.0 else 0.0, 0.0) }
        }
        val mic = TrackTiming(0,4_000_000_000, frames.toLong(),48000)
        AudioMix.saveTiming(vocal, mic, mic.copy(endNs = 4_004_000_000))
        AudioMix.render(vocal, rendered, MixSettings(0,100))
        assertEquals(20000, result()[144144 * 2].toInt())
        AudioMix.saveTiming(vocal, mic, mic.copy(endNs = 5_000_000_000))
        val fallback = path("fallback.wav")
        AudioMix.render(vocal, fallback, MixSettings(0,100))
        assertEquals(20000, result(fallback)[144000 * 2].toInt())
    }

    @Test fun noClobberAndCancellation() {
        dry(ShortArray(50000) { 12 })
        rendered.writeText("keep me")
        assertThrows(IOException::class.java) { AudioMix.render(vocal, rendered, MixSettings()) }
        assertEquals("keep me", rendered.readText())
        assertThrows(IllegalArgumentException::class.java) { AudioMix.render(vocal, vocal, MixSettings()) }
        val cancelled = path("cancel.wav")
        assertThrows(IOException::class.java) {
            AudioMix.render(vocal, cancelled, MixSettings()) { if (it > 58) throw IOException("cancel") }
        }
        assertFalse(cancelled.exists())
        assertTrue(temp.root.listFiles()!!.none { it.extension == "part" })
    }

    @Test fun malformedTracksFallBackOnlyWhenMuted() {
        dry(shortArrayOf(1000))
        music.writeText("invalid")
        assertThrows(IOException::class.java) { AudioMix.render(vocal, rendered, MixSettings()) }
        AudioMix.render(vocal, rendered, MixSettings(100,0))
        assertArrayEquals(shortArrayOf(1000,1000), result())
    }

    @Test fun pcmImportAcrossChunkBoundaries() {
        StereoWav.write(music) { writer ->
            val import = ImportPcm(writer, 16000, 1, AudioFormat.ENCODING_PCM_16BIT)
            for (value in listOf(0, 300, 600)) {
                val bytes = ByteBuffer.allocate(2).order(ByteOrder.LITTLE_ENDIAN)
                bytes.putShort(0, value.toShort())
                import.accept(bytes)
            }
            import.finish()
        }
        val expected = shortArrayOf(0,100,200,300,400,500,600,600,600)
        assertArrayEquals(ShortArray(expected.size * 2) { expected[it/2] }, result(music))
    }

    @Test fun pcmFloatAndDownsample() {
        StereoWav.write(music) { writer ->
            val import = ImportPcm(writer, 96000, 2, AudioFormat.ENCODING_PCM_FLOAT)
            val bytes = ByteBuffer.allocate(16).order(ByteOrder.LITTLE_ENDIAN)
            bytes.putFloat(0, 0.5f).putFloat(4,-0.75f).putFloat(8,1.0f).putFloat(12,-0.25f)
            import.accept(bytes)
            import.finish()
        }
        assertArrayEquals(shortArrayOf(24576,-16384), result(music))
    }

    @Test fun rejectedImportNeverPublished() {
        assertThrows(IOException::class.java) {
            StereoWav.write(music) {
                val import = ImportPcm(it, 48000, 2, AudioFormat.ENCODING_PCM_16BIT)
                import.accept(ByteBuffer.wrap(ByteArray(3)))
            }
        }
        assertFalse(music.exists())
    }
}
