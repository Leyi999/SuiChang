package dev.vocallab

import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import java.io.Closeable
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.abs
import kotlin.math.sqrt

/** One scrub/preview session on a private dry-voice WAV. All public calls run on the UI thread. */
internal class ReviewTrack(
    private val file: File,
    private val update: (Window) -> Unit
) : Closeable {
    data class Window(
        val frames: List<VoiceAnalysis.Frame>,
        val duration: Long,
        val waveform: FloatArray,
        val cursorMs: Long
    )

    private val thread = HandlerThread("Suichang-Review").apply { start() }
    private val worker = Handler(thread.looper)
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var closed = false
    @Volatile private var requested = -1L
    private var stream: RandomAccessFile? = null
    private var reader: ReviewReader? = null

    private fun stale(ms: Long): Boolean {
        val latest = requested
        return closed || (ms != latest && (ms < 0 || latest < 0 || abs(ms-latest) > 500))
    }

    private val load = Runnable {
        val ms = requested
        if (closed) return@Runnable
        val result = try {
            val data = reader ?: run {
                val input = stream ?: RandomAccessFile(file, "r").also { stream = it }
                ReviewReader(input).also { reader = it }
            }
            data.window(ms) { stale(ms) }
        } catch (_: Exception) {
            // A missing or incomplete take should never break transport controls.
            Window(emptyList(), 0, FloatArray(160), 0)
        } ?: return@Runnable
        main.post { if (!stale(ms)) update(result) }
    }

    /** A negative position selects a stable sung note for the initial, silent preview. */
    fun seek(positionMs: Long) {
        if (closed) return
        requested = positionMs
        // Keep only the newest request during a fast fling. In-flight work checks for large jumps.
        worker.removeCallbacks(load)
        worker.post(load)
    }

    override fun close() {
        if (closed) return
        closed = true
        worker.removeCallbacks(load)
        worker.post { runCatching { stream?.close() }; reader = null }
        thread.quitSafely()
    }
}

/** Cache whole seconds so playback can move every 25 ms without rescanning or reallocating FFTs. */
internal class ReviewReader(private val file: RandomAccessFile) {
    private val rate: Int
    private val count: Long
    private val duration: Long
    private val lastPage: Int
    private val preroll = 20 // 25 ms blocks, including pitch history before a page boundary
    private val bytes: ByteArray
    private val pcm: ShortArray
    private val pages = mutableMapOf<Int, List<VoiceAnalysis.Frame>>()
    private var center = -1
    private var displayed: List<VoiceAnalysis.Frame> = emptyList()
    private var previewMs: Long? = null
    private val waveform by lazy(LazyThreadSafetyMode.NONE) { overview() }

    init {
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        file.seek(0)
        file.readFully(header.array())
        require(header.getInt(0) == 0x46464952 && header.getInt(8) == 0x45564157)
        require(header.getShort(20).toInt() == 1 && header.getShort(22).toInt() == 1)
        require(header.getShort(34).toInt() == 16 && header.getInt(36) == 0x61746164)
        rate = header.getInt(24)
        require(rate in 8000..96000)
        val size = header.getInt(40).toLong() and 0xffffffffL
        require(size > 0 && size % 2L == 0L && file.length() == 44 + size)
        count = size / 2
        duration = (count * 1000 / rate).coerceAtLeast(1)
        lastPage = ((count - 1) / rate).toInt()
        bytes = ByteArray((rate + rate * preroll / 40) * 2)
        pcm = ShortArray((rate + 39) / 40)
    }

    fun window(positionMs: Long, cancelled: () -> Boolean = { false }): ReviewTrack.Window? {
        if (cancelled()) return null
        val ms = if (positionMs >= 0) positionMs.coerceAtMost(duration) else {
            previewMs ?: run {
                val first = ArrayList<VoiceAnalysis.Frame>(240)
                for (sec in 0..minOf(lastPage, 5)) {
                    first.addAll(page(sec, cancelled) ?: return null)
                }
                preview(first).also { previewMs = it }
            }
        }
        val second = (ms / 1000).toInt().coerceAtMost(lastPage)
        if (second != center) {
            val range = maxOf(0, second-7)..minOf(lastPage, second+7)
            // Prune before reading, including when rapid scrubbing cancels this window.
            pages.keys.retainAll(range.toSet())
            val merged = ArrayList<VoiceAnalysis.Frame>(600)
            for (sec in range) {
                if (cancelled()) return null
                merged.addAll(page(sec, cancelled) ?: return null)
            }
            displayed = merged
            center = second
        }
        return ReviewTrack.Window(displayed, duration, waveform, ms)
    }

    private fun preview(frames: List<VoiceAnalysis.Frame>): Long {
        var start = 0
        var previous = 0.0
        var best: Long? = null
        for ((i, frame) in frames.withIndex()) {
            if (frame.hz <= 0 || frame.rmsDb < -53) {
                start = i + 1
                previous = 0.0
                continue
            }
            val note = VoiceAnalysis.midi(frame.hz)
            if (abs(note - previous) > 1.5) start = i
            previous = note
            if (i - start >= 7) best = frames[(start + i) / 2].timeMs
        }
        return best ?: frames.filter { it.hz > 0 }.maxByOrNull { it.rmsDb }?.timeMs
            ?: (minOf(duration, 6000L) / 2)
    }

    private fun page(second: Int, cancelled: () -> Boolean): List<VoiceAnalysis.Frame>? {
        pages[second]?.let { return it }
        val start = second.toLong() * rate
        val end = minOf(count, start + rate)
        // Rebuild enough history to enter a slide before a page boundary.
        var pos = maxOf(0, start - rate*preroll/40)
        file.seek(44 + pos*2)
        file.readFully(bytes, 0, ((end-pos)*2).toInt())
        val samples = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        val analyzer = VoiceAnalysis(rate)
        val frames = ArrayList<VoiceAnalysis.Frame>(40)
        var step = if (second == 0) 1 else 1-preroll
        while (pos < end) {
            if (cancelled()) return null
            // Frame endpoints follow the file clock. 44.1 kHz alternates 1102 and 1103 samples.
            val stop = minOf(end, start + step.toLong()*rate/40)
            val n = (stop-pos).toInt()
            samples.get(pcm, 0, n)
            val timeMs = if (stop == count) duration else (stop*1000 + rate/2)/rate
            val frame = analyzer.processAt(pcm, n, timeMs)
            // A trailing fraction of a millisecond may share the last full block's timestamp.
            if (step > 0 && timeMs > (frames.lastOrNull()?.timeMs ?: second*1000L)) frames.add(frame)
            pos = stop
            step++
        }
        pages[second] = frames
        return frames
    }

    /** For long files inspect three spaced short blocks per bin, never read an entire song. */
    private fun overview(): FloatArray {
        val levels = FloatArray(160)
        val samples = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
        for (i in levels.indices) {
            val from = count * i / levels.size
            val until = count * (i + 1) / levels.size
            val length = (until-from).toInt()
            if (length == 0) continue
            val chunks = if (length > 4608) 3 else 1
            val n = if (chunks > 1) 1536 else length
            var power = 0.0
            for (j in 0 until chunks) {
                file.seek(44 + 2 * (from + (length-n)*j/2))
                file.readFully(bytes, 0, n*2)
                for (k in 0 until n) {
                    val value = samples[k].toDouble()
                    power += value * value
                }
            }
            levels[i] = sqrt(power / (chunks*n)).toFloat()
        }
        val peak = levels.maxOrNull()?.coerceAtLeast(1f) ?: 1f
        for (i in levels.indices) levels[i] /= peak
        return levels
    }
}
