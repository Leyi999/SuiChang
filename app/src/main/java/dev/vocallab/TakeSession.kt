package dev.vocallab

import android.app.Activity
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.MediaPlayer
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.io.File
import java.nio.file.Files
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.concurrent.thread

internal enum class Source(val title: String, val requiresCapture: Boolean = false) {
    MIC("仅录人声"),
    SYSTEM("系统伴奏", true),
    LOCAL("本地伴奏"),
    CONTROL("采集自检", true)
}

internal fun File.related(suffix: String) = File(parentFile, nameWithoutExtension + "." + suffix)
internal fun File.hasMusic() = related("music.wav").length() > 44
internal fun File.report(): String = listOf(related("txt"), related("music.txt"))
    .mapNotNull { runCatching { it.readText().trim() }.getOrNull() }
    .joinToString("\n\n").ifEmpty { "暂无录音详情" }

/** One pass from recording permission through two independent tracks being closed. */
internal class TakeSession(
    private val host: Activity,
    capture: PlaybackCapture,
    private val requested: AudioDeviceInfo?,
    private val source: Source,
    private val local: File?,
    private val status: (String) -> Unit,
    private val onRoute: (Route) -> Unit,
    private val onFrame: (VoiceAnalysis.Frame) -> Unit,
    private val finished: (File?, String?) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val stamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.ROOT).format(Date())
    private val dir = File(host.cacheDir,"practice").apply { mkdirs() }
    private val music = File(dir,"$stamp.music.wav")
    private val control = File(host.cacheDir,"test-$stamp.wav")
    private val projection = capture.takeIf { source.requiresCapture }
    private var mic: MicRecorder? = null
    private var backing: MediaPlayer? = null
    private var playbackStart = 0L
    private var stopping = false
    private var closed = false
    private var localFailed = false

    fun start(data: Intent?) {
        if (source == Source.LOCAL || source == Source.CONTROL) {
            status("准备播放音频…")
            thread(name = "Suichang-Prepare") {
                val result = runCatching {
                    val file = if (source == Source.CONTROL) {
                        CaptureControl.make(control)
                        control
                    } else {
                        checkNotNull(local?.takeIf { it.isFile }) { "请重新导入伴奏" }
                    }
                    val player = MediaPlayer()
                    try {
                        val attr = AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                        if (source == Source.CONTROL && Build.VERSION.SDK_INT >= 29)
                            attr.setAllowedCapturePolicy(AudioAttributes.ALLOW_CAPTURE_BY_ALL)
                        player.setAudioAttributes(attr.build())
                        player.setDataSource(file.absolutePath)
                        player.prepare()
                        player
                    } catch (e: Exception) { player.release(); throw e }
                }
                main.post {
                    if (stopping) {
                        result.getOrNull()?.release()
                        control.delete()
                    } else result.fold({ p ->
                        backing = p
                        p.setOnErrorListener { _,_,_ ->
                            localFailed = true
                            status("播放中断 · 保留人声")
                            true
                        }
                        open(data)
                    }, { complete(null,it.message ?: "准备音频失败",null) })
                }
            }
        } else open(data)
    }

    private fun open(data: Intent?) {
        val capture = projection
        if (capture == null) {
            status(if (source == Source.LOCAL) "本地伴奏 · 已准备" else "只录制麦克风")
            beginMic()
        } else {
            if (data == null && !capture.active) return complete(null,"共享已结束，请重新授权",null)
            status("正在连接系统音频…")
            capture.start(data,source == Source.CONTROL,music,status,::stop) { ready ->
                if (!stopping) {
                    if (!ready) {
                        backing?.release()
                        backing = null
                        if (source == Source.CONTROL) {
                            complete(null,"自检未能启动，请检查系统音频授权",null)
                            return@start
                        }
                    }
                    beginMic()
                }
            }
        }
    }

    private fun beginMic() {
        if (stopping) return
        mic = MicRecorder(dir,requested,stamp,onRoute,{ frame ->
            if (!stopping && playbackStart == 0L && !localFailed) {
                backing?.let { p ->
                    runCatching {
                        p.start()
                        playbackStart = System.nanoTime()
                        status(if (source == Source.LOCAL) "本地伴奏播放中" else "正在播放短噪声 · 约 6 秒后自动停止")
                    }.onFailure { localFailed = true; status("伴奏播放失败 · 保留人声") }
                }
            }
            if (frame.timeMs in 350..800 && source == Source.LOCAL && !localFailed) {
                // MediaTimestamp anchors the actual playback head in the same monotonic domain.
                val ts = runCatching { backing?.timestamp }.getOrNull()
                if (ts != null && ts.mediaClockRate == 1f) {
                    @Suppress("DEPRECATION")
                    val origin = ts.anchorSytemNanoTime - ts.anchorMediaTimeUs * 1000
                    if (kotlin.math.abs(origin - playbackStart) < 1_000_000_000L) playbackStart = origin
                }
            }
            onFrame(frame)
            if (source == Source.CONTROL && frame.timeMs >= 6700) stop()
        },::complete).also { it.start() }
    }

    fun stop() {
        if (stopping) return
        stopping = true
        projection?.stopSampling()
        val recording = mic
        if (recording == null) complete(null,"已取消",null) else recording.requestStop()
    }

    private fun complete(file: File?, error: String?, voiceTiming: TrackTiming?) {
        if (closed) return
        closed = true
        stopping = true
        backing?.release()
        backing = null
        control.delete()
        val done: (TrackTiming?) -> Unit = { timing ->
            thread(name = "Suichang-Save") {
                var issue = error
                if (file == null) {
                    music.delete()
                    music.related("txt").delete()
                } else {
                    runCatching {
                        var songTiming = timing
                        if (source == Source.LOCAL && local != null && playbackStart > 0L && !localFailed) {
                            // The immutable import is shared with the take. Re-importing creates another file.
                            try {
                                Files.createLink(music.toPath(),local.toPath())
                            } catch (_: Exception) {
                                val temp = File(dir,"$stamp.copy.part")
                                try {
                                    local.copyTo(temp)
                                    check(temp.renameTo(music))
                                } finally { temp.delete() }
                            }
                            val n = (music.length()-44)/4
                            songTiming = TrackTiming(playbackStart,playbackStart+n*1_000_000_000L/48000,n,48000)
                            music.related("txt").writeText("本地伴奏 · 48 kHz 立体声\n")
                        }
                        if (voiceTiming != null) {
                            AudioMix.saveTiming(file,voiceTiming,songTiming)
                            if (songTiming != null) file.related("txt").appendText(
                                "伴奏起点相对人声  ${(songTiming.startNs-voiceTiming.startNs)/1_000_000} ms\n")
                        }
                    }.onFailure { issue = "人声可回听，伴奏或同步信息保存失败" }
                    if (!file.hasMusic() && source != Source.MIC && issue == null)
                        issue = "本段只有人声，可以继续试唱或添加本地伴奏。"
                }
                main.post { finished(file,issue) }
            }
        }
        if (projection == null) done(null) else {
            if (file == null || error != null) projection.end()
            projection.finish(done)
        }
    }
}
