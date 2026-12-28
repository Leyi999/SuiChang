package dev.vocallab

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlin.math.roundToInt

/** Resampled left/right pair in signed 16-bit units. */
internal fun interface PcmSink {
    fun add(left: Double, right: Double)
}

/** Stream PCM16 at 48 kHz to a private temporary file, publish only a finalized RIFF. */
internal class StereoWav private constructor(private val out: RandomAccessFile) : PcmSink {
    companion object {
        const val RATE = 48_000
        const val MAX_FRAMES = (0xffff_ffffL - 36) / 4

        fun write(file: File, writer: (StereoWav) -> Unit) {
            val parent = requireNotNull(file.absoluteFile.parentFile)
            val placeholder = file.isFile && file.length() == 0L
            if (file.exists() && !placeholder) throw IOException("目标文件已存在")
            val tmp = File.createTempFile(".vl-audio-", ".part", parent)
            try {
                RandomAccessFile(tmp, "rw").use { output ->
                    output.seek(44)
                    val wav = StereoWav(output)
                    writer(wav)
                    wav.finish()
                }
                if (placeholder) {
                    if (file.length() != 0L) throw IOException("目标文件已被修改")
                    Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
                } else {
                    Files.move(tmp.toPath(), file.toPath())
                }
            } finally {
                tmp.delete()
            }
        }
    }

    private val buffer = ByteBuffer.allocate(32 * 1024).order(ByteOrder.LITTLE_ENDIAN)
    private var frames = 0L

    override fun add(left: Double, right: Double) {
        if (frames >= MAX_FRAMES) throw IOException("音频超过 WAV 文件长度限制")
        if (!buffer.hasRemaining()) flush()
        buffer.putShort(left.roundToInt().coerceIn(-32768, 32767).toShort())
        buffer.putShort(right.roundToInt().coerceIn(-32768, 32767).toShort())
        frames++
    }

    private fun flush() {
        out.write(buffer.array(), 0, buffer.position())
        buffer.clear()
    }

    private fun finish() {
        if (frames == 0L) throw IOException("音频为空")
        flush()
        out.seek(0)
        val bytes = (frames * 4).toInt()
        buffer.putInt(0x46464952).putInt(36 + bytes).putInt(0x45564157)
        buffer.putInt(0x20746d66).putInt(16).putShort(1).putShort(2)
        buffer.putInt(RATE).putInt(RATE * 4).putShort(4).putShort(16)
        buffer.putInt(0x61746164).putInt(bytes)
        out.write(buffer.array(), 0, 44)
        out.fd.sync()
    }
}
