package dev.vocallab

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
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
 * Captures only the selected player's permitted playback. The platform requires
 * a projection token for audio, but we never create a virtual display or read video.
 * Public entry points and callbacks run on the main thread.
 */
internal class PlaybackCapture(private val activity: Activity) {
    private val manager get() = checkNotNull(activity.getSystemService(MediaProjectionManager::class.java))
    private var current: Take? = null

    fun consentIntent(): Intent = when {
        Build.VERSION.SDK_INT >= 37 -> manager.createScreenCaptureIntent(
            MediaProjectionConfig.Builder()
                .setAudioRequested(true)
                .setSourceEnabled(MediaProjectionConfig.PROJECTION_SOURCE_DISPLAY, true)
                .setInitiallySelectedSource(MediaProjectionConfig.PROJECTION_SOURCE_DISPLAY)
                .build()
        )
        Build.VERSION.SDK_INT >= 34 ->
            manager.createScreenCaptureIntent(MediaProjectionConfig.createConfigForDefaultDisplay())
        else -> manager.createScreenCaptureIntent()
    }

    fun start(
        resultCode: Int, data: Intent, packageName: String, music: File,
        onStatus: (String) -> Unit, onReady: (Boolean) -> Unit
    ) {
        if (current?.finished == false) {
            onStatus("已有伴奏录制任务")
            onReady(false)
            return
        }
        val take = Take(music, onStatus, onReady)
        current = take
        take.begin(resultCode, data, packageName)
    }

    fun finish(done: (TrackTiming?) -> Unit) {
        val take = current
        if (take == null) done(null) else take.stop(done)
    }

    private inner class Take(
        private val file: File,
        private val status: (String) -> Unit,
        private val ready: (Boolean) -> Unit
    ) {
        private val main = Handler(Looper.getMainLooper())
        private val waiters = mutableListOf<(TrackTiming?) -> Unit>()
        private val log = StringBuilder()
        private var service: CaptureService? = null
        private var projection: MediaProjection? = null
        private var notified = false
        private var result: TrackTiming? = null
        var finished = false
            private set
        @Volatile private var stopping = false
        @Volatile private var interrupted: String? = null

        private val callback = object : MediaProjection.Callback() {
            override fun onStop() = interrupt("系统已结束分享，伴奏采集停止")
        }

        private fun interrupt(reason: String) {
            if (stopping || finished) return
            interrupted = reason
            stopping = true
            status(reason)
        }

        fun stop(done: (TrackTiming?) -> Unit) {
            if (finished) return done(result)
            waiters += done
            stopping = true
        }

        @Suppress("DEPRECATION")
        fun begin(code: Int, data: Intent, player: String) {
            log.appendLine("伴奏来源  $player · Android API ${Build.VERSION.SDK_INT}")
            if (Build.VERSION.SDK_INT < 29) return complete(null, "系统版本不支持内部音频采集")
            if (code != Activity.RESULT_OK) return complete(null, "未授权内部音频采集")
            if (activity.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                return complete(null, "缺少录音权限")
            if (player !in setOf("com.netease.cloudmusic", "com.tencent.qqmusic", activity.packageName))
                return complete(null, "未指定支持的播放器")
            val info = try {
                activity.packageManager.getPackageInfo(player, 0)
            } catch (_: PackageManager.NameNotFoundException) {
                return complete(null, "当前用户下未找到所选播放器")
            } catch (_: SecurityException) {
                return complete(null, "无法读取播放器信息")
            }
            val uid = info.applicationInfo?.uid ?: return complete(null, "无法确认播放器身份")
            log.appendLine("播放器版本  ${info.versionName} · 仅采集选定 UID")
            CaptureService.open(activity.applicationContext) { foreground, error ->
                if (foreground == null) return@open complete(null, error ?: "采集服务不可用")
                service = foreground
                foreground.onLost = { interrupt("采集服务已停止") }
                if (stopping) return@open complete(null, "已取消采集")
                try {
                    val token = checkNotNull(manager.getMediaProjection(code, data))
                    projection = token
                    token.registerCallback(callback, main)
                    thread(name = "Suichang-Playback") { capture(token, uid) }
                } catch (_: RuntimeException) {
                    complete(null, "未能取得本次分享授权，请重新录制")
                }
            }
        }

        private fun complete(timing: TrackTiming?, message: String) {
            if (finished) return
            finished = true
            stopping = true
            result = timing
            projection?.let { token ->
                runCatching { token.unregisterCallback(callback) }
                runCatching { token.stop() }
            }
            projection = null
            service?.release()
            service = null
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

        private fun update(message: String) {
            main.post { if (!stopping) status(message) }
        }

        @SuppressLint("MissingPermission")
        private fun capture(token: MediaProjection, uid: Int) {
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
                val config = AudioPlaybackCaptureConfiguration.Builder(token)
                    .addMatchingUid(uid).build()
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
                    else -> "已保存独立伴奏轨"
                }
                main.post { complete(timing, result) }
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
