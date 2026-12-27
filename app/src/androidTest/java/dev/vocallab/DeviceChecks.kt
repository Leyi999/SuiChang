package dev.vocallab

import android.app.Activity
import android.app.Instrumentation
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.Bundle
import java.io.File
import java.io.FileInputStream
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.math.abs

/** On-device, no permissions. Two seconds of generated calibration noise and pulses only. */
class DeviceChecks : Instrumentation() {
    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        start()
    }

    override fun onStart() {
        val report = StringBuilder()
        val result = runCatching {
            val dir = Files.createTempDirectory(targetContext.cacheDir.toPath(), "vl-check-").toFile()
            try {
                exercise(dir, report)
            } finally {
                check(dir.deleteRecursively()) { "Could not clean smoke-test directory" }
            }
        }
        val status = if (result.isSuccess) Activity.RESULT_OK else Activity.RESULT_CANCELED
        finish(status, Bundle().apply {
            putString("stream", "\n" + report + (result.exceptionOrNull()?.let {
                "FAILED\n" + it.stackTraceToString().take(5000)
            } ?: "PASS") + "\n")
        })
    }

    private fun exercise(dir: File, report: StringBuilder) {
        val vocal = File(dir, "check.wav")
        val original = File(dir, "pulses.wav")
        val music = File(dir, "check.music.wav")
        val mix = File(dir, "mixed.wav")
        val video = File(dir, "check.mp4")
        val noise = java.util.Random(20261227L)
        val signal = ShortArray(96_000) { (noise.nextInt(4001) - 2000).toShort() }
        val pulses = ShortArray(88_200) { if (it % 22050 < 441) 12000 else 0 }
        WavFile(vocal, 48000).use { it.append(signal, signal.size) }
        WavFile(original, 44100).use { it.append(pulses, pulses.size) }
        BackingImport.decode(targetContext, Uri.fromFile(original), music)
        check(stereoFrames(music) == 96_000L) { "44.1 to 48 kHz conversion length mismatch" }
        report.appendLine("WAV import 44100 mono -> 48000 stereo, 96000 frames")
        val micTime = TrackTiming(1_000_000_000L, 3_000_000_000L, 96_000L, 48000)
        val musicTime = TrackTiming(1_010_000_000L, 3_010_000_000L, 96_000L, 48000)
        AudioMix.saveTiming(vocal, micTime, musicTime)
        AudioMix.render(vocal, mix, MixSettings(100, 20, 0))
        check(stereoFrames(mix) == 96_000L)
        RandomAccessFile(mix, "r").use {
            // First pulse falls after a 10 ms timestamp offset, spanning frames 480..959.
            for (i in listOf(0, 479, 550, 1040)) {
                it.seek(44L + 4 * i)
                val expected = signal[i].toInt() + if (i == 550) 2400 else 0
                repeat(2) { _ ->
                    check(abs(java.lang.Short.reverseBytes(it.readShort()).toInt() - expected) <= 1) {
                        "Bad gain or alignment at frame $i"
                    }
                }
            }
        }
        report.appendLine("Stereo mix, 10 ms offset, verified both channels")
        PracticeVideo.render(vocal, mix, video) {}
        inspectVideo(video, report)

        // Exercise the compressed path on this device's own AAC encoder output.
        val roundTrip = File(dir, "decoded.wav")
        BackingImport.decode(targetContext, Uri.fromFile(video), roundTrip)
        val frames = stereoFrames(roundTrip)
        check(abs(frames - 96_000) <= 6144) { "Unexpected reimport length $frames" }
        report.appendLine("MP4 audio reimport, $frames frames")
    }

    private fun stereoFrames(file: File): Long {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        FileInputStream(file).use { input ->
            java.io.DataInputStream(input).readFully(header.array())
        }
        check(header.getInt(0) == 0x46464952 && header.getInt(8) == 0x45564157)
        check(header.getShort(20).toInt() == 1 && header.getShort(22).toInt() == 2)
        check(header.getInt(24) == 48000 && header.getShort(34).toInt() == 16)
        val size = header.getInt(40).toLong()
        check(size > 0 && size % 4 == 0L && file.length() == size + 44)
        return size / 4
    }

    private fun inspectVideo(file: File, report: StringBuilder) {
        val extractor = MediaExtractor()
        try {
            FileInputStream(file).use { extractor.setDataSource(it.fd) }
            val tracks = (0 until extractor.trackCount).map { extractor.getTrackFormat(it) }
            fun track(type: String) = tracks.indexOfFirst {
                it.getString(MediaFormat.KEY_MIME)?.startsWith(type) == true
            }.also { check(it >= 0) { "Missing $type track" } }
            val vi = track("video/")
            val ai = track("audio/")
            val width = tracks[vi].getInteger(MediaFormat.KEY_WIDTH)
            val height = tracks[vi].getInteger(MediaFormat.KEY_HEIGHT)
            check(width > 0 && height > 0)
            check(tracks[ai].getInteger(MediaFormat.KEY_SAMPLE_RATE) == 48000)
            check(tracks[ai].getInteger(MediaFormat.KEY_CHANNEL_COUNT) == 2)
            extractor.selectTrack(vi)
            extractor.selectTrack(ai)
            val counts = IntArray(tracks.size)
            val first = LongArray(tracks.size) { Long.MAX_VALUE }
            val last = LongArray(tracks.size) { Long.MIN_VALUE }
            val bytes = ByteBuffer.allocateDirect(4 * 1024 * 1024)
            while (extractor.sampleTrackIndex >= 0) {
                val key = extractor.sampleTrackIndex
                bytes.clear()
                check(extractor.readSampleData(bytes, 0) > 0) { "Empty media packet" }
                counts[key]++
                first[key] = minOf(first[key], extractor.sampleTime)
                last[key] = maxOf(last[key], extractor.sampleTime)
                if (!extractor.advance()) break
            }
            for (key in listOf(vi, ai)) {
                check(counts[key] > 10 && (last[key] - first[key]) in 1_700_000L..2_200_000L) {
                    "Unexpected track $key, packets ${counts[key]}, PTS ${first[key]}..${last[key]}"
                }
            }
            check(abs(last[vi] - last[ai]) < 150_000L) { "Video and audio differ by more than 150 ms" }
            report.appendLine("MP4 ${width}x$height, ${counts[vi]} video and ${counts[ai]} audio packets")
        } finally {
            extractor.release()
        }
    }
}
