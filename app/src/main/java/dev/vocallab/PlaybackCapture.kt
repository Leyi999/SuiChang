package dev.vocallab

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.projection.MediaProjection
import android.media.projection.MediaProjectionConfig
import android.media.projection.MediaProjectionManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.util.Locale
import kotlin.concurrent.thread
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.sqrt

/**
 * One visible practice session may hold a live MediaProjection across several
 * takes. The system grant is consumed exactly once, never cached or persisted.
 * No virtual display is created. No AudioRecord survives the end of a take.
 * Public entry points, service events and projection callbacks run on main.
 */
internal class PlaybackCapture(
    private val activity: Activity,
    private val sessionChanged: (Boolean) -> Unit = {}
) {
    private val manager get() = checkNotNull(activity.getSystemService(MediaProjectionManager::class.java))
    private val main = Handler(Looper.getMainLooper())
    private var current: Take? = null
    private var service: CaptureService? = null
    private var projection: MediaProjection? = null
    private var callback: MediaProjection.Callback? = null
    private val idleTimeout = Runnable { end() }
    val active: Boolean get() = projection != null

    fun consentIntent(): Intent = when {
        Build.VERSION.SDK_INT >= 37 -> manager.createScreenCaptureIntent(
            MediaProjectionConfig.Builder()
                .setAudioRequested(true)
                .setRequesterHint("随唱练习 · 只采集允许共享的媒体声音，不采集画面")
                .setSourceEnabled(MediaProjectionConfig.PROJECTION_SOURCE_DISPLAY, true)
                .setInitiallySelectedSource(MediaProjectionConfig.PROJECTION_SOURCE_DISPLAY)
                .build()
        )
        Build.VERSION.SDK_INT >= 34 ->
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else -> manager.createScreenCaptureIntent()
    }

    fun start(
        data: Intent?, control: Boolean, music: File,
        onStatus: (String) -> Unit, onInterrupted: () -> Unit, onReady: (Boolean) -> Unit
    ) {
        if (current != null) {
            onStatus("已有伴奏录制任务")
            onReady(false)
            return
        }
        main.removeCallbacks(idleTimeout)
        val take = Take(music, control, onStatus, onInterrupted, onReady)
        current = take
        take.begin(data)
    }

    /** Stop sampling along with the mic, without waiting for its WAV to flush. */
    fun stopSampling() { current?.requestStop() }

    fun finish(done: (TrackTiming?) -> Unit) {
        val take = current ?: return done(null)
        take.stop { timing ->
            if (current === take) {
                current = null
                if (active) {
                    service?.recording(false)
                    if (active) main.postDelayed(idleTimeout, 5 * 60_000L)
                }
            }
            done(timing)
        }
    }

    /** Explicit end, activity backgrounding, or idle timeout. Safe to call repeatedly. */
    fun end() = revoke("共享已结束")

    private fun revoke(reason: String) {
        val take = current
        release()
        take?.interrupt(reason)
    }

    private fun release() {
        main.removeCallbacks(idleTimeout)
        val token = projection
        val registered = callback
        val foreground = service
        projection = null
        callback = null
        service = null
        if (token != null) {
            if (registered != null) runCatching { token.unregisterCallback(registered) }
            runCatching { token.stop() }
        }
        foreground?.release()
        if (token != null) sessionChanged(false)
    }

    private fun register(token: MediaProjection, foreground: CaptureService) {
        val listener = object : MediaProjection.Callback() {
            override fun onStop() {
                if (projection === token) revoke("系统已结束共享，已停止录音")
            }
        }
        projection = token
        callback = listener
        foreground.onLost = {
            if (service === foreground) revoke("共享已停止")
        }
        token.registerCallback(listener, main)
        sessionChanged(true)
    }

    private inner class Take(
        private val file: File,
        private val control: Boolean,
        private val status: (String) -> Unit,
        private val interruptedByUser: () -> Unit,
        private val ready: (Boolean) -> Unit
    ) {
        private val waiters = mutableListOf<(TrackTiming?) -> Unit>()
        private val log = StringBuilder()
        private var notified = false
        private var result: TrackTiming? = null
        private var finished = false
        @Volatile private var stopping = false
        @Volatile private var interrupted: String? = null

        fun interrupt(reason: String) {
            if (stopping || finished) return
            interrupted = reason
            stopping = true
            status(reason)
            interruptedByUser()
        }

        fun requestStop() { stopping = true }

        fun stop(done: (TrackTiming?) -> Unit) {
            if (finished) return done(result)
            waiters += done
            stopping = true
        }

        fun begin(data: Intent?) {
            val mode = if (control) "自检 · 仅随唱" else "系统伴奏 · 允许采集的媒体，排除随唱"
            log.appendLine("伴奏来源  $mode · Android API ${Build.VERSION.SDK_INT}")
            if (Build.VERSION.SDK_INT < 29) return complete(null, "系统版本不支持内部音频采集")
            if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                return complete(null, "缺少录音权限")
            val existing = projection
            if (existing != null) {
                log.appendLine("共享  继续本次练习")
                return launch(existing)
            }
            if (data == null) return complete(null, "共享已结束，请重新授权")
            log.appendLine("共享  新练习")
            CaptureService.open(activity.applicationContext) { foreground, error ->
                if (foreground == null) return@open complete(null, error ?: "采集服务不可用")
                service = foreground
                if (stopping) return@open complete(null, "已取消采集")
                try {
                    val token = checkNotNull(manager.getMediaProjection(Activity.RESULT_OK, data))
                    register(token, foreground)
                    launch(token)
                } catch (_: RuntimeException) {
                    complete(null, "未能取得本次分享授权，请重新录制")
                }
            }
        }

        private fun launch(token: MediaProjection) {
            service?.recording(true)
            if (stopping || projection !== token) return complete(null,"共享已结束")
            thread(name = "Suichang-Playback") { capture(token) }
        }

        private fun complete(timing: TrackTiming?, message: String) {
            if (finished) return
            finished = true
            stopping = true
            result = timing
            // A recorder that did not start, or ended without a user stop,
            // must not leave a grant open. Silence alone is not a start failure.
            if (!notified || recordingFailed) release()
            log.appendLine(message)
            val report = File(file.parentFile, file.nameWithoutExtension + ".txt")
            runCatching {
                report.parentFile?.mkdirs()
                report.writeText(log.toString())
            }
            status(message)
            if (!notified) {
                notified = true
                ready(false)
            }
            waiters.forEach { it(timing) }
            waiters.clear()
        }

        private var recordingFailed = false

        private fun update(message: String) {
            main.post { if (!stopping) status(message) }
        }

        @SuppressLint("MissingPermission")
        private fun capture(token: MediaProjection) {
            if (Build.VERSION.SDK_INT < 29) {
                main.post { complete(null, "系统版本不支持内部音频采集") }
                return
            }
            val rate = StereoWav.RATE
            val clock = CaptureClock(rate)
            val meter = PlaybackMeter()
            var input: AudioRecord? = null
            var timing: TrackTiming? = null
            var failure: String? = null
            try {
                file.parentFile?.mkdirs()
                val builder = AudioPlaybackCaptureConfiguration.Builder(token)
                val self = android.os.Process.myUid()
                val config = if (control) {
                    builder.addMatchingUid(self).addMatchingUsage(AudioAttributes.USAGE_MEDIA).build()
                } else {
                    builder.excludeUid(self)
                        .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                        .addMatchingUsage(AudioAttributes.USAGE_GAME)
                        .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                        .build()
                }
                val stereo = AudioFormat.CHANNEL_IN_STEREO
                val pcm = AudioFormat.ENCODING_PCM_16BIT
                val minimum = AudioRecord.getMinBufferSize(rate, stereo, pcm)
                if (minimum <= 0) throw IOException("设备不支持 48 kHz 立体声采集")
                val record = AudioRecord.Builder()
                    .setAudioFormat(AudioFormat.Builder().setSampleRate(rate)
                        .setChannelMask(stereo).setEncoding(pcm).build())
                    .setBufferSizeInBytes(max(rate, minimum * 2))
                    .setAudioPlaybackCaptureConfig(config).build()
                input = record
                if (record.state != AudioRecord.STATE_INITIALIZED || record.channelCount != 2 ||
                    record.sampleRate != rate || record.audioFormat != pcm)
                    throw IOException("无法初始化播放器音轨")
                val buffer = ShortArray(1920) // 20 ms, L/R interleaved
                StereoWav.write(file) { wav ->
                    if (stopping) throw IOException("已取消采集")
                    record.startRecording()
                    if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING)
                        throw IOException("无法启动播放器音轨")
                    log.appendLine("已启动  48000 Hz · 立体声 · PCM 16 位")
                    main.post {
                        if (!stopping) {
                            notified = true
                            status("伴奏采集已启动，等待信号")
                            ready(true)
                        }
                    }
                    var lastRead = SystemClock.elapsedRealtime()
                    var nextUpdate = lastRead + 500
                    var lastState = ""
                    while (!stopping) {
                        val count = record.read(buffer, 0, buffer.size, AudioRecord.READ_NON_BLOCKING)
                        val now = SystemClock.elapsedRealtime()
                        if (count < 0 || count % 2 != 0) {
                            failure = "伴奏读取中断 ($count)"
                            break
                        }
                        if (count == 0) {
                            if (now - lastRead >= 3000L) {
                                failure = "超过 3 秒未收到播放数据"
                                break
                            }
                            Thread.sleep(5)
                            continue
                        }
                        lastRead = now
                        clock.sample(record, meter.frames + count / 2)
                        meter.write(buffer, count, wav)
                        if (now >= nextUpdate) {
                            nextUpdate = now + 500
                            val state = when {
                                record.activeRecordingConfiguration?.isClientSilenced == true ->
                                    "系统将播放器音轨静音"
                                meter.hasRecentSignal -> "已检测到播放信号"
                                meter.frames < rate * 2L -> "正在等待播放信号"
                                else -> "伴奏静音，请检查播放、分享音频开关或播放器策略"
                            }
                            if (state != lastState) {
                                log.appendLine("${meter.frames * 1000 / rate} ms   $state")
                                lastState = state
                            }
                            update("$state · ${meter.takeLevel()} dBFS")
                        }
                    }
                    if (!meter.hasSignal) throw IOException("未检测到有效伴奏信号，未保留空轨")
                }
                timing = clock.timing(meter.frames)
            } catch (e: IOException) {
                if (failure == null) failure = e.message ?: "无法写入伴奏文件"
            } catch (_: SecurityException) {
                failure = "系统拒绝播放音频采集"
            } catch (e: Exception) {
                failure = "伴奏采集不可用（${e.javaClass.simpleName}）"
            } finally {
                input?.let {
                    runCatching { it.stop() }
                    runCatching { it.release() }
                }
                log.appendLine(meter.summary())
                log.appendLine(clock.diagnosis)
                timing?.let { log.appendLine("起止时间 ns  ${it.startNs} 至 ${it.endNs}") }
                val reason = interrupted ?: failure
                val result = when {
                    timing == null -> (reason ?: "未获取伴奏") + " · 无伴奏轨"
                    reason != null -> "$reason · 已保留有效片段"
                    else -> "已收到独立伴奏轨"
                }
                val unexpected = !stopping
                main.post {
                    recordingFailed = unexpected
                    complete(timing, result)
                }
            }
        }
    }
}

/** Ignore numerical silence and isolated clicks, while keeping any usable quiet passage. */
private class PlaybackMeter {
    var frames = 0L
        private set
    private var aboveFloor = 0L
    private var peak = 0
    private var sum = 0.0
    private var blockSum = 0.0
    private var blockFrames = 0L
    private var lastSignal = -StereoWav.RATE.toLong() * 2
    val hasSignal get() = aboveFloor >= StereoWav.RATE / 50
    val hasRecentSignal get() = hasSignal && frames - lastSignal <= StereoWav.RATE

    fun write(raw: ShortArray, count: Int, wav: StereoWav) {
        for (i in 0 until count step 2) {
            val l = raw[i].toInt()
            val r = raw[i+1].toInt()
            val amplitude = max(abs(l), abs(r))
            peak = max(peak, amplitude)
            if (amplitude >= 10) {
                aboveFloor++
                lastSignal = frames
            }
            val energy = l.toDouble() * l + r.toDouble() * r
            sum += energy
            blockSum += energy
            frames++
            blockFrames++
            wav.add(l.toDouble(), r.toDouble())
        }
    }

    private fun level(value: Double) =
        if (value <= 0) "−∞" else String.format(Locale.ROOT, "%.1f", 20 * log10(value / 32768.0))

    fun takeLevel(): String {
        val rms = level(sqrt(blockSum / (2 * blockFrames.coerceAtLeast(1))))
        blockSum = 0.0
        blockFrames = 0
        return rms
    }

    fun summary(): String {
        val rms = level(sqrt(sum / (2 * frames.coerceAtLeast(1))))
        return "总帧数  $frames · 超出静音阈值帧数  $aboveFloor\n峰值  ${level(peak.toDouble())} dBFS · RMS  $rms dBFS"
    }
}
