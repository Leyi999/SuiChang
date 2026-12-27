package dev.vocallab

import android.media.AudioFormat
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToLong

/** Converts successive decoder buffers to a single stereo stream with a continuous sample clock. */
internal class ImportPcm(
    private val output: StereoWav,
    private val rate: Int,
    private val channels: Int,
    private val encoding: Int
) {
    private val frameSize: Int
    private var sourceFrames = 0L
    private var nextOutput = 0L
    private var lastLeft = 0.0
    private var lastRight = 0.0
    private var leftTotal = 0.0
    private var rightTotal = 0.0
    private var accumulated = 0

    init {
        if (rate !in 8000..192000 || channels !in 1..2)
            throw IOException("仅支持 8–192 kHz 的单声道或双声道伴奏")
        frameSize = channels * when (encoding) {
            AudioFormat.ENCODING_PCM_8BIT -> 1
            AudioFormat.ENCODING_PCM_16BIT -> 2
            AudioFormat.ENCODING_PCM_24BIT_PACKED -> 3
            AudioFormat.ENCODING_PCM_32BIT, AudioFormat.ENCODING_PCM_FLOAT -> 4
            else -> throw IOException("不支持此 PCM 采样格式")
        }
    }

    fun accept(buffer: ByteBuffer) {
        if (buffer.remaining() % frameSize != 0) throw IOException("伴奏的采样帧不完整")
        buffer.order(ByteOrder.LITTLE_ENDIAN)
        while (buffer.hasRemaining()) {
            val left = sample(buffer)
            val right = if (channels == 1) left else sample(buffer)
            when {
                rate == StereoWav.RATE -> output.add(left, right)
                rate < StereoWav.RATE -> interpolate(left, right)
                else -> downsample(left, right)
            }
            sourceFrames++
        }
    }

    private fun sample(b: ByteBuffer): Double = when (encoding) {
        AudioFormat.ENCODING_PCM_8BIT -> ((b.get().toInt() and 255) - 128) * 256.0
        AudioFormat.ENCODING_PCM_16BIT -> b.short.toDouble()
        AudioFormat.ENCODING_PCM_FLOAT -> b.float.let {
            if (it.isFinite()) it.coerceIn(-1f, 1f) * 32768.0 else 0.0
        }
        AudioFormat.ENCODING_PCM_24BIT_PACKED -> {
            val low = b.get().toInt() and 255
            b.short.toDouble() + low / 256.0
        }
        AudioFormat.ENCODING_PCM_32BIT -> b.int / 65536.0
        else -> error("PCM")
    }

    private fun interpolate(left: Double, right: Double) {
        val now = sourceFrames * StereoWav.RATE
        while (nextOutput * rate <= now) {
            val fraction = 1.0 - (now - nextOutput * rate).toDouble() / StereoWav.RATE
            output.add(lastLeft + fraction * (left - lastLeft), lastRight + fraction * (right - lastRight))
            nextOutput++
        }
        lastLeft = left
        lastRight = right
    }

    // Integrate over the output frame instead of dropping arbitrary input samples.
    private fun downsample(left: Double, right: Double) {
        var remaining = StereoWav.RATE
        while (remaining > 0) {
            val weight = minOf(remaining, rate - accumulated)
            leftTotal += weight * left
            rightTotal += weight * right
            accumulated += weight
            remaining -= weight
            if (accumulated == rate) {
                output.add(leftTotal / rate, rightTotal / rate)
                leftTotal = 0.0
                rightTotal = 0.0
                accumulated = 0
            }
        }
    }

    fun finish() {
        if (rate < StereoWav.RATE) {
            val count = (sourceFrames.toDouble() * StereoWav.RATE / rate).roundToLong()
            while (nextOutput < count) {
                output.add(lastLeft, lastRight)
                nextOutput++
            }
        } else if (accumulated > 0 && accumulated * 2 >= rate) {
            output.add(leftTotal / accumulated, rightTotal / accumulated)
        }
    }
}
