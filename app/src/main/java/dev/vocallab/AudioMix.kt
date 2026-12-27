package dev.vocallab

import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong

/** Offline mixer for VocalLab's own PCM files. Does not modify the captured tracks. */
internal object AudioMix {
    private fun sidecar(vocal: File) = File(vocal.parentFile, vocal.nameWithoutExtension + ".sync")

    fun saveTiming(vocal: File, mic: TrackTiming, music: TrackTiming?) {
        val sync = sidecar(vocal)
        val tmp = File.createTempFile(".vl-sync-", ".part", sync.absoluteFile.parentFile)
        try {
            fun TrackTiming.serialize() = "$startNs $endNs $frames $rate"
            tmp.writeText(mic.serialize() + "\n" + (music?.serialize() ?: "") + "\n")
            Files.move(tmp.toPath(), sync.toPath(), StandardCopyOption.REPLACE_EXISTING)
        } finally {
            tmp.delete()
        }
    }

    private fun readTiming(vocal: File, mic: Track, music: Track): Pair<TrackTiming, TrackTiming>? {
        val sync = sidecar(vocal)
        if (!sync.isFile || sync.length() !in 1..512) return null
        // A legacy take or invalid sidecar falls back to rate conversion with zero offset.
        return runCatching {
            val lines = sync.readLines()
            fun parse(index: Int, track: Track): TrackTiming {
                val fields = lines[index].split(' ')
                val timing = TrackTiming(fields[0].toLong(), fields[1].toLong(),
                    fields[2].toLong(), fields[3].toInt())
                require(timing.frames == track.frames && timing.rate == track.rate)
                return timing
            }
            val a = parse(0, mic)
            val b = parse(1, music)
            // Ignore stale data from an unrelated session if the two tracks cannot overlap.
            val delta = Math.subtractExact(a.startNs, b.startNs).toDouble()
            require(delta >= -a.frames * a.nsPerFrame() && delta <= b.frames * b.nsPerFrame())
            a to b
        }.getOrNull()
    }

    fun render(vocal: File, output: File, settings: MixSettings, progress: (Int) -> Unit = {}) {
        require(settings.vocal in 0..400 && settings.music in 0..400) { "音量超出范围" }
        val music = File(vocal.parentFile, vocal.nameWithoutExtension + ".music.wav")
        require(output.canonicalFile != vocal.canonicalFile && output.canonicalFile != music.canonicalFile) {
            "请为混音选择独立文件"
        }
        progress(0)
        RandomAccessFile(vocal, "r").use { voiceInput ->
            val mic = Track(voiceInput)
            val length = (mic.frames.toDouble() * StereoWav.RATE / mic.rate).roundToLong()
            if (length > StereoWav.MAX_FRAMES) throw IOException("录音过长，无法保存为双声道 WAV")
            val backing = if (settings.music > 0 && music.isFile) RandomAccessFile(music, "r") else null
            backing.use { backingInput ->
                val song = backingInput?.let { Track(it) }
                val timing = song?.let { readTiming(vocal, mic, it) }
                val voiceStep = mic.rate.toDouble() / StereoWav.RATE
                val musicPeriod = timing?.second?.nsPerFrame() ?: (1e9 / (song?.rate ?: StereoWav.RATE))
                // Output time follows dry vocals, keeping the pitch overlay frame-aligned.
                // Positive delay advances the backing, equivalent to delaying the vocal.
                val offset = timing?.let { it.first.startNs - it.second.startNs } ?: 0L
                val musicStart = (offset + settings.delayMs * 1e6) / musicPeriod
                val elapsedNs = timing?.first?.nsPerFrame()?.times(voiceStep) ?: (1e9 / StereoWav.RATE)
                val musicStep = elapsedNs / musicPeriod
                val vocalGain = settings.vocal / 100.0
                val musicGain = settings.music / 100.0
                var reported = 0
                fun pass(writer: StereoWav?, scale: Double): Double {
                    var peak = 0.0
                    for (i in 0L until length) {
                        if ((i and 4095L) == 0L) {
                            if (Thread.currentThread().isInterrupted) throw InterruptedIOException("已取消混音")
                            val percent = (if (writer == null) 0 else 50) + (i * 50 / length).toInt()
                            if (percent > reported) {
                                progress(percent)
                                reported = percent
                            }
                        }
                        mic.readAt(i * voiceStep)
                        song?.readAt(musicStart + i * musicStep)
                        val left = mic.left * vocalGain + (song?.left ?: 0.0) * musicGain
                        val right = mic.right * vocalGain + (song?.right ?: 0.0) * musicGain
                        if (writer == null) peak = max(peak, max(abs(left), abs(right)))
                        else writer.add(left * scale, right * scale)
                    }
                    return peak
                }

                StereoWav.write(output) { writer ->
                    // One scale factor for the full take avoids hard clipping and gain pumping.
                    val peak = pass(null, 1.0)
                    val scale = if (peak > 32767) 32767 / peak else 1.0
                    pass(writer, scale)
                }
            }
        }
        progress(100)
    }

    /** Canonical 44-byte header generated by WavFile and StereoWav, never untrusted input. */
    private class Track(private val file: RandomAccessFile) {
        val frames: Long
        val rate: Int
        private val channels: Int
        private val bytesPerFrame: Int
        private val buffer = ByteBuffer.allocate(32 * 1024).order(ByteOrder.LITTLE_ENDIAN)
        private var first = -1L
        private var end = -1L
        var left = 0.0
            private set
        var right = 0.0
            private set

        init {
            file.readFully(buffer.array(), 0, 44)
            channels = buffer.getShort(22).toInt()
            rate = buffer.getInt(24)
            val bytes = buffer.getInt(40).toLong() and 0xffff_ffffL
            bytesPerFrame = channels * 2
            if (buffer.getInt(0) != 0x46464952 || buffer.getInt(8) != 0x45564157 ||
                buffer.getInt(12) != 0x20746d66 || buffer.getInt(16) != 16 ||
                buffer.getShort(20).toInt() != 1 || buffer.getShort(34).toInt() != 16 ||
                buffer.getInt(36) != 0x61746164 || channels !in 1..2 || rate !in 8000..48000 ||
                bytes == 0L || bytes % bytesPerFrame != 0L || file.length() != bytes + 44)
                throw IOException("音轨格式错误或文件不完整")
            frames = bytes / bytesPerFrame
        }

        fun readAt(position: Double) {
            if (position < 0.0 || position >= frames) {
                left = 0.0
                right = 0.0
                return
            }
            val frame = position.toLong()
            val next = min(frame + 1, frames - 1)
            if (frame < first || next >= end) {
                first = frame
                end = min(frames, first + buffer.capacity() / bytesPerFrame)
                file.seek(44 + first * bytesPerFrame)
                file.readFully(buffer.array(), 0, ((end - first) * bytesPerFrame).toInt())
            }
            val a = (frame - first).toInt() * bytesPerFrame
            val b = (next - first).toInt() * bytesPerFrame
            val frac = position - frame
            left = interpolate(a, b, frac)
            right = if (channels == 1) left else interpolate(a + 2, b + 2, frac)
        }

        private fun interpolate(a: Int, b: Int, frac: Double): Double {
            val y = buffer.getShort(a)
            return y + (buffer.getShort(b) - y) * frac
        }
    }
}
