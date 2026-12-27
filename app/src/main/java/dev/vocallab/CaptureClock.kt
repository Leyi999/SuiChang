package dev.vocallab

import android.media.AudioRecord
import android.media.AudioTimestamp
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * Timestamp of PCM frame zero and the exclusive end of the file. Read sizes here
 * count frames (one stereo pair = one frame), never total interleaved shorts.
 * Call on the single thread that drains the AudioRecord.
 */
internal class CaptureClock(private val rate: Int) {
    private val stamp = AudioTimestamp()
    private var fallback: Long? = null
    private var firstFrame = -1L
    private var firstNs = 0L
    private var lastFrame = -1L
    private var lastNs = 0L
    private var nextSample = 0L
    private var rejected = 0
    private var accepted = 0
    private fun duration(frames: Long) = frames * 1_000_000_000L / rate

    fun sample(record: AudioRecord, framesRead: Long) {
        if (framesRead <= 0 || framesRead < nextSample) return
        val now = System.nanoTime()
        if (fallback == null) fallback = now - duration(framesRead)
        // Timestamp queries may perform IPC. Retry quickly during startup.
        nextSample = framesRead + (if (firstFrame < 0) rate / 25 else rate / 4)
        val success = runCatching {
            record.getTimestamp(stamp, AudioTimestamp.TIMEBASE_MONOTONIC) == AudioRecord.SUCCESS
        }.getOrDefault(false)
        if (!success) return
        val pos = stamp.framePosition
        val ns = stamp.nanoTime
        // Some drivers initially report a stale timestamp or a zero frame position.
        if (pos <= 0 || pos <= lastFrame || ns <= lastNs ||
            abs(ns - now) > 1_000_000_000L || abs(pos - framesRead) > rate) {
            rejected++
            return
        }
        if (firstFrame < 0) {
            firstFrame = pos
            firstNs = ns
        }
        lastFrame = pos
        lastNs = ns
        accepted++
    }

    fun timing(totalFrames: Long): TrackTiming {
        val observed = if (lastFrame - firstFrame >= rate * 2L)
            (lastNs - firstNs).toDouble() / (lastFrame - firstFrame) else 0.0
        val nominal = 1_000_000_000.0 / rate
        val step = if (abs(observed / nominal - 1) <= 0.002) observed else nominal
        val start = if (firstFrame >= 0) firstNs - (firstFrame * step).roundToLong()
            else fallback ?: (System.nanoTime() - duration(totalFrames))
        return TrackTiming(start, start + (totalFrames * step).roundToLong(), totalFrames, rate)
    }

    val diagnosis: String
        get() = if (firstFrame < 0) "首个读取时刻估算 · 无有效硬件时间戳"
        else "单调时钟 · 有效 $accepted 次 · 忽略 $rejected 次 · 帧 $firstFrame 至 $lastFrame"
}
