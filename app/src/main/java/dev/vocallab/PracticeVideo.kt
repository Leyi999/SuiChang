package dev.vocallab

import android.graphics.Bitmap
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.media.MediaMuxer
import android.os.SystemClock
import android.view.Surface
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/** Offline chart movie. No microphone, screen capture, or playback privileges are used here. */
internal object PracticeVideo {
    private const val H264 = MediaFormat.MIMETYPE_VIDEO_AVC
    private const val AAC = MediaFormat.MIMETYPE_AUDIO_AAC
    private const val RATE = 48000
    private const val EOS = MediaCodec.BUFFER_FLAG_END_OF_STREAM

    private data class Format(val w: Int, val h: Int, val fps: Int, val bitrate: Int)

    private val formats = listOf(
        Format(1080,1920,60,8_000_000),
        Format(1080,1920,30,5_000_000),
        Format(720,1280,30,3_000_000)
    )

    fun render(vocal: File, mix: File, output: File, waterfall: Boolean = true, options: SpectrumOptions = SpectrumOptions(), progress: (Int) -> Unit = {}) {
        require(output.canonicalFile != vocal.canonicalFile && output.canonicalFile != mix.canonicalFile)
        val placeholder = output.isFile && output.length() == 0L
        require(!output.exists() || placeholder) { "目标视频已存在" }
        val parent = requireNotNull(output.absoluteFile.parentFile)
        val tmp = File.createTempFile("practice-", ".mp4", parent)
        try {
            progress(0)
            RandomAccessFile(vocal, "r").use { voice ->
                RandomAccessFile(mix, "r").use { mixIn ->
                    val rate = validateWav(voice,1)
                    require(validateWav(mixIn,2) == RATE) { "视频需要 48 kHz 双声道混音" }
                    val expected = (voice.length()-44)/2 * RATE/rate
                    require(kotlin.math.abs(expected - (mixIn.length()-44)/4) <= 2) { "人声与混音时长不符" }
                    encode(voice, rate, mixIn, tmp, waterfall, options, progress)
                }
            }
            if (placeholder) {
                if (output.length() != 0L) throw IOException("目标文件已被修改")
                Files.move(tmp.toPath(),output.toPath(),StandardCopyOption.REPLACE_EXISTING)
            } else Files.move(tmp.toPath(),output.toPath())
            progress(100)
        } finally {
            tmp.delete()
        }
    }

    // Only accept the 44-byte PCM header produced by this application.
    private fun validateWav(input: RandomAccessFile, channels: Int): Int {
        val raw = ByteArray(44)
        input.readFully(raw)
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val rate = b.getInt(24)
        val size = input.length() - 44
        require(b.getInt(0) == 0x46464952 && b.getInt(8) == 0x45564157 &&
                b.getInt(36) == 0x61746164 && b.getShort(20).toInt() == 1 &&
                b.getShort(22).toInt() == channels && b.getShort(34).toInt() == 16 &&
                rate in 8000..192000 && size > 0 && size % (channels*2) == 0L &&
                (b.getInt(40).toLong() and 0xffff_ffffL) == size) { "无法识别录音文件" }
        return rate
    }

    private fun openVideo(): Triple<MediaCodec,Surface,Format> {
        var last: Exception? = null
        for (format in formats) {
            val codec = MediaCodec.createEncoderByType(H264)
            var surface: Surface? = null
            try {
                val caps = codec.codecInfo.getCapabilitiesForType(H264).videoCapabilities
                if (caps != null && !caps.areSizeAndRateSupported(format.w,format.h,format.fps.toDouble())) {
                    codec.release()
                    continue
                }
                val request = MediaFormat.createVideoFormat(H264,format.w,format.h).apply {
                    setInteger(MediaFormat.KEY_COLOR_FORMAT,MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
                    setInteger(MediaFormat.KEY_BIT_RATE,format.bitrate)
                    setInteger(MediaFormat.KEY_FRAME_RATE,format.fps)
                    setInteger(MediaFormat.KEY_I_FRAME_INTERVAL,2)
                }
                codec.configure(request,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE)
                surface = codec.createInputSurface()
                codec.start()
                return Triple(codec,surface,format)
            } catch (e: Exception) {
                last = e
                runCatching { surface?.release() }
                runCatching { codec.release() }
            }
        }
        throw IOException("此设备不支持竖屏 H.264 视频编码",last)
    }

    private fun encode(voice: RandomAccessFile, rate: Int, mix: RandomAccessFile,
                       tmp: File, waterfall: Boolean, options: SpectrumOptions, progress: (Int) -> Unit) {
        val (video,surface,fmt) = openVideo()
        var audio: MediaCodec? = null
        var image: Bitmap? = null
        var mux: MediaMuxer? = null
        try {
            val total = (mix.length() - 44) / 4
            val frames = (total * fmt.fps + RATE - 1) / RATE
            // Fit once before drawing. Accumulate only the limits, not a whole song's FFT history.
            val extent = PitchExtent()
            val scan = VideoVoice(voice,rate,fmt.fps)
            var lastPercent = 0
            for (i in 0L until frames) {
                checkActive()
                scan.read(i)?.let(extent::add)
                val percent = (i*10/frames).toInt()
                if (percent>lastPercent) {
                    progress(percent)
                    lastPercent=percent
                }
            }
            val viewport=extent.forVideo(options.viewport)
            val enc = MediaCodec.createEncoderByType(AAC)
            audio = enc
            val request = MediaFormat.createAudioFormat(AAC,RATE,2).apply {
                setInteger(MediaFormat.KEY_AAC_PROFILE,MediaCodecInfo.CodecProfileLevel.AACObjectLC)
                setInteger(MediaFormat.KEY_BIT_RATE,192000)
                setInteger(MediaFormat.KEY_MAX_INPUT_SIZE,4096)
            }
            enc.configure(request,null,null,MediaCodec.CONFIGURE_FLAG_ENCODE)
            enc.start()
            val writer = MediaMuxer(tmp.absolutePath,MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            mux = writer
            val stream = Interleaver(writer)
            val bitmap = Bitmap.createBitmap(fmt.w,fmt.h,Bitmap.Config.ARGB_8888)
            image = bitmap
            val chart = PracticeVideoChart(voice,rate,fmt.fps,waterfall,options.copy(viewport=viewport))
            val bytes = ByteArray(4096)
            var audioPosition = 0L
            PracticeVideoSurface().use { gl ->
                gl.open(surface,bitmap)
                fun feedAudio(until: Long, finish: Boolean) {
                    var start = SystemClock.elapsedRealtime()
                    while (audioPosition < until || finish) {
                        checkActive()
                        stream.drain(enc,1,0L)
                        stream.drain(video,0,0L)
                        check(SystemClock.elapsedRealtime()-start < 15_000) { "音频编码超时" }
                        val index = enc.dequeueInputBuffer(10_000)
                        if (index < 0) continue
                        val pts = audioPosition*1_000_000/RATE
                        if (audioPosition == total) {
                            enc.queueInputBuffer(index,0,0,pts,EOS)
                            return
                        }
                        val buffer = checkNotNull(enc.getInputBuffer(index))
                        buffer.clear()
                        val count = minOf(bytes.size/4,buffer.remaining()/4,
                            (total-audioPosition).coerceAtMost(1024).toInt())
                        check(count > 0) { "音频编码缓冲区不足" }
                        mix.readFully(bytes,0,count*4)
                        buffer.put(bytes,0,count*4)
                        enc.queueInputBuffer(index,0,count*4,pts,0)
                        audioPosition += count
                        start = SystemClock.elapsedRealtime()
                    }
                }
                for (i in 0L until frames) {
                    checkActive()
                    // Keep AAC slightly ahead so both format notifications arrive promptly.
                    feedAudio(minOf(total,i*RATE/fmt.fps+4096),false)
                    stream.drain(video,0,0L)
                    stream.drain(enc,1,0L)
                    chart.paint(bitmap,i)
                    gl.submit(bitmap,i*1_000_000_000L/fmt.fps)
                    val percent = 10+(i*89/frames).toInt()
                    if (percent > lastPercent) {
                        progress(percent)
                        lastPercent = percent
                    }
                }
                video.signalEndOfInputStream()
                feedAudio(total,true)
                val deadline = SystemClock.elapsedRealtime() + 30_000
                while (!stream.finished()) {
                    checkActive()
                    check(SystemClock.elapsedRealtime() < deadline) { "视频编码超时" }
                    stream.drain(video,0,10_000L)
                    stream.drain(enc,1,10_000L)
                }
                stream.finish()
            }
        } finally {
            runCatching { mux?.release() }
            runCatching { video.stop() }
            runCatching { video.release() }
            runCatching { surface.release() }
            runCatching { audio?.stop() }
            runCatching { audio?.release() }
            image?.recycle()
        }
    }

    private fun checkActive() {
        if (Thread.currentThread().isInterrupted) throw InterruptedIOException("视频导出已取消")
    }

    private class Interleaver(private val mux: MediaMuxer) {
        private data class Packet(val kind: Int,val bytes: ByteBuffer,val info: MediaCodec.BufferInfo)
        private val track = intArrayOf(-1,-1)
        private val ended = BooleanArray(2)
        private val written = BooleanArray(2)
        private val pending = ArrayList<Packet>()
        private var queuedBytes = 0
        private var started = false
        private val info = MediaCodec.BufferInfo()

        fun finished() = ended[0] && ended[1]

        fun drain(codec: MediaCodec,kind: Int,wait: Long) {
            var timeout = wait
            while (!ended[kind]) {
                val index = codec.dequeueOutputBuffer(info,timeout)
                timeout = 0
                if (index == MediaCodec.INFO_TRY_AGAIN_LATER) return
                if (index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    check(!started && track[kind] < 0)
                    track[kind] = mux.addTrack(codec.outputFormat)
                    if (track.all { it >= 0 }) {
                        mux.start()
                        started = true
                        for (pkt in pending) mux.writeSampleData(track[pkt.kind],pkt.bytes,pkt.info)
                        pending.clear()
                    }
                } else if (index >= 0) {
                    try {
                        if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 &&
                            info.size > 0 && info.presentationTimeUs >= 0) {
                            val bytes = checkNotNull(codec.getOutputBuffer(index))
                            bytes.position(info.offset)
                            bytes.limit(info.offset+info.size)
                            if (started) mux.writeSampleData(track[kind],bytes,info)
                            else {
                                // Hold only packets preceding the second format notification.
                                queuedBytes += info.size
                                check(queuedBytes <= 8*1024*1024) { "编码器没有提供音视频格式" }
                                val copy = ByteBuffer.allocateDirect(info.size)
                                copy.put(bytes)
                                copy.flip()
                                val tag = MediaCodec.BufferInfo()
                                tag.set(0,info.size,info.presentationTimeUs,info.flags)
                                pending.add(Packet(kind,copy,tag))
                            }
                            written[kind] = true
                        }
                        if (info.flags and EOS != 0) ended[kind] = true
                    } finally {
                        codec.releaseOutputBuffer(index,false)
                    }
                }
            }
        }

        fun finish() {
            check(started && written[0] && written[1]) { "未生成可播放的音视频轨道" }
            mux.stop()
        }
    }
}
