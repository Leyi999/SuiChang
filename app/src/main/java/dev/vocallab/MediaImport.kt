package dev.vocallab

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.nio.ByteBuffer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

/** Read the first audio stream, ignoring any video. Never take persistent access to the source. */
internal object MediaImport {
    fun backing(context: Context, uri: Uri, output: File, progress: (Int) -> Unit = {}) {
        StereoWav.write(output) { writer -> decode(context, uri, writer, progress) }
    }

    /** Review and pitch analysis share the microphone track's canonical mono WAV format. */
    fun practice(context: Context, uri: Uri, scratch: PracticeBuffer, progress: (Int) -> Unit = {}): File {
        check(scratch.dir.isDirectory || scratch.dir.mkdirs()) { "无法创建临时目录" }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ROOT).format(Date())
        val file = File.createTempFile("${stamp}_import_", ".wav", scratch.dir)
        var success = false
        try {
            WavFile(file, StereoWav.RATE).use { wav ->
                val samples = ShortArray(4096)
                var n = 0
                val mono = PcmSink { left, right ->
                    samples[n++] = ((left + right) * .5).roundToInt().coerceIn(-32768, 32767).toShort()
                    if (n == samples.size) {
                        wav.append(samples, n)
                        n = 0
                    }
                }
                decode(context, uri, mono, progress)
                if (n > 0) wav.append(samples, n)
                if (wav.dataSize() == 0L) throw IOException("音轨为空")
            }
            file.related("txt").writeText("导入音轨 · 48 kHz · 单声道\n分析包含音轨中的所有声音。")
            checkCancelled()
            success = true
            return file
        } finally {
            if (!success) scratch.clear(file)
        }
    }

    private fun decode(context: Context, uri: Uri, writer: PcmSink, progress: (Int) -> Unit) {
        require(uri.scheme == "content" || uri.scheme == "file") { "请选择本地音频或视频" }
        progress(0)
        val extractor = MediaExtractor()
        try {
            try {
                extractor.setDataSource(context, uri, null)
            } catch (e: IOException) {
                throw IOException("文件无法读取，请检查格式或下载到本机后重试", e)
            }
            val index = (0 until extractor.trackCount).firstOrNull {
                extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true
            } ?: throw IOException("文件中没有可用的音频轨道")
            extractor.selectTrack(index)
            val format = extractor.getTrackFormat(index)
            val mime = requireNotNull(format.getString(MediaFormat.KEY_MIME))
            val duration = if (format.containsKey(MediaFormat.KEY_DURATION))
                format.getLong(MediaFormat.KEY_DURATION) else 0L
            if (duration > StereoWav.MAX_FRAMES * 1_000_000 / StereoWav.RATE)
                throw IOException("音频过长，无法转换为 WAV")
            var percent = 0
            val report: (Long) -> Unit = { us ->
                if (duration > 0) {
                    val value = (us * 100.0 / duration).coerceIn(0.0, 99.0).toInt()
                    if (value > percent) {
                        percent = value
                        progress(value)
                    }
                }
            }
            if (mime == MediaFormat.MIMETYPE_AUDIO_RAW) {
                val converter = converter(format, writer)
                val bytes = ByteBuffer.allocateDirect(512 * 1024)
                while (true) {
                    checkCancelled()
                    checkProtection(extractor)
                    bytes.clear()
                    val count = extractor.readSampleData(bytes, 0)
                    if (count < 0) break
                    bytes.position(0)
                    bytes.limit(count)
                    converter.accept(bytes)
                    report(extractor.sampleTime)
                    if (!extractor.advance()) break
                }
                converter.finish()
            } else {
                val codec = MediaCodec.createDecoderByType(mime)
                try {
                    codec.configure(format, null, null, 0)
                    codec.start()
                    decodePackets(extractor, codec, writer, report)
                } finally {
                    codec.release()
                }
            }
        } finally {
            extractor.release()
        }
        checkCancelled()
        progress(100)
    }

    private fun converter(format: MediaFormat, writer: PcmSink): ImportPcm {
        val encoding = if (format.containsKey(MediaFormat.KEY_PCM_ENCODING))
            format.getInteger(MediaFormat.KEY_PCM_ENCODING) else AudioFormat.ENCODING_PCM_16BIT
        return ImportPcm(writer, format.getInteger(MediaFormat.KEY_SAMPLE_RATE),
            format.getInteger(MediaFormat.KEY_CHANNEL_COUNT), encoding)
    }

    private fun checkCancelled() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("已取消导入")
    }

    private fun checkProtection(source: MediaExtractor) {
        val flags = source.sampleFlags
        if (flags >= 0 && flags and MediaExtractor.SAMPLE_FLAG_ENCRYPTED != 0)
            throw IOException("无法导入受保护的音频，请选择有权使用的本地文件")
    }

    private fun decodePackets(source: MediaExtractor, codec: MediaCodec, output: PcmSink,
                              report: (Long) -> Unit) {
        val info = MediaCodec.BufferInfo()
        var inputEnded = false
        var pcm: ImportPcm? = null
        var lastProgress = SystemClock.elapsedRealtime()
        while (true) {
            checkCancelled()
            if (SystemClock.elapsedRealtime() - lastProgress > 15_000) throw IOException("音频解码超时")
            if (!inputEnded) {
                val slot = codec.dequeueInputBuffer(5_000)
                if (slot >= 0) {
                    val data = checkNotNull(codec.getInputBuffer(slot))
                    data.clear()
                    checkProtection(source)
                    val count = source.readSampleData(data, 0)
                    if (count < 0) {
                        codec.queueInputBuffer(slot, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        inputEnded = true
                    } else {
                        val partial = source.sampleFlags and MediaExtractor.SAMPLE_FLAG_PARTIAL_FRAME != 0
                        codec.queueInputBuffer(slot, 0, count, source.sampleTime,
                            if (partial) MediaCodec.BUFFER_FLAG_PARTIAL_FRAME else 0)
                        source.advance()
                    }
                    lastProgress = SystemClock.elapsedRealtime()
                }
            }
            val slot = codec.dequeueOutputBuffer(info, 5_000)
            if (slot == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                if (pcm != null) throw IOException("音频中途更改了采样格式")
                continue
            }
            if (slot < 0) continue
            try {
                if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                    val buffer = checkNotNull(codec.getOutputBuffer(slot))
                    buffer.limit(info.offset + info.size)
                    buffer.position(info.offset)
                    val resampler = pcm ?: converter(codec.outputFormat, output).also { pcm = it }
                    resampler.accept(buffer)
                    report(info.presentationTimeUs)
                }
            } finally {
                codec.releaseOutputBuffer(slot, false)
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
            lastProgress = SystemClock.elapsedRealtime()
        }
        pcm?.finish()
    }
}
