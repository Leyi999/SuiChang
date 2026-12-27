package dev.vocallab

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Follow the audible cursor, but measure only the original dry microphone WAV. */
internal class VocalCursor(file: File, private val frame: (VoiceAnalysis.Frame) -> Unit) {
    private val output = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("Suichang-Cursor").apply { start() }
    private val worker = Handler(thread.looper)
    private var input: RandomAccessFile? = null
    private var rate = 48000
    private var analysis: VoiceAnalysis? = null
    private var samples = ShortArray(0)
    private var bytes = ByteArray(0)
    private var closed = false
    private var generation = 0
    init {
        worker.post {
            runCatching {
                val stream = RandomAccessFile(file,"r")
                input = stream
                stream.seek(24)
                rate = Integer.reverseBytes(stream.readInt())
                require(rate in 8000..96000)
                samples = ShortArray(rate * 64 / 1000)
                bytes = ByteArray(2*samples.size)
                analysis = VoiceAnalysis(rate)
            }
        }
    }
    fun seek() { generation++ }

    fun show(ms: Int) {
        if (closed || ms <= 0) return
        val gen = generation
        worker.post {
            val file = input ?: return@post
            val analyzer = analysis ?: return@post
            val f = runCatching {
                val end = (ms.toLong()*rate/1000).coerceAtMost((file.length()-44)/2)
                val n = minOf(end.toInt(), samples.size)
                if (n <= 0) return@post
                file.seek(44 + (end-n)*2)
                file.readFully(bytes,0,n*2)
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(samples,0,n)
                analyzer.analyzeWindow(samples,n,ms.toLong())
            }.getOrNull() ?: return@post
            output.post { if (!closed && gen == generation) frame(f) }
        }
    }

    fun close() {
        closed = true
        worker.post { runCatching { input?.close() } }
        thread.quitSafely()
    }
}
