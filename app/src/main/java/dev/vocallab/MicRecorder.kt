package dev.vocallab

import android.annotation.SuppressLint
import android.media.*
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.io.File
import java.io.IOException
import java.util.*
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.*

internal fun AudioDeviceInfo.inputName(): String = when (type) {
    AudioDeviceInfo.TYPE_BUILTIN_MIC -> {
        // Use the system port address. IDs can change when devices are reconnected.
        val location = if (Build.VERSION.SDK_INT >= 28) address else ""
        when (location.orEmpty().lowercase(Locale.ROOT)) {
            "bottom" -> "底部内置麦"
            "back" -> "背面内置麦"
            "top" -> "顶部内置麦"
            "front" -> "正面内置麦"
            else -> "内置麦"
        }
    }
    AudioDeviceInfo.TYPE_USB_HEADSET -> "USB 耳机麦"
    AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_ACCESSORY -> "USB 麦克风"
    AudioDeviceInfo.TYPE_WIRED_HEADSET -> "有线耳机麦"
    AudioDeviceInfo.TYPE_BLUETOOTH_SCO, AudioDeviceInfo.TYPE_BLE_HEADSET -> "蓝牙耳机麦"
    else -> "输入设备"
} + " #$id"

internal fun AudioDeviceInfo.isUsbMic() = type == AudioDeviceInfo.TYPE_USB_HEADSET ||
    type == AudioDeviceInfo.TYPE_USB_DEVICE || type == AudioDeviceInfo.TYPE_USB_ACCESSORY

internal fun AudioDeviceInfo?.label() = this?.inputName() ?: "系统默认"
internal fun clock(ms: Long) = String.format(Locale.ROOT, "%02d:%02d", ms / 60000, ms / 1000 % 60)
internal fun decimal(v: Double) = String.format(Locale.ROOT, "%.1f", v)
internal fun db(v: Double) = if (v <= -119) "−∞" else decimal(v)

internal data class Route(
    val actual: String, val details: String, val warning: String, val format: String
)

internal class MicRecorder(
    private val dir: File,
    private val requested: AudioDeviceInfo?,
    private val stamp: String,
    private val onRoute: (Route) -> Unit,
    private val onFrame: (VoiceAnalysis.Frame) -> Unit,
    private val onFinish: (File?, String?, TrackTiming?) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    private val changed = AtomicBoolean(true)
    private val listener = AudioRouting.OnRoutingChangedListener { changed.set(true) }
    @Volatile private var stop = false
    fun requestStop() { stop = true }
    fun start() { thread(name = "Suichang-Mic") { runTake() } }

    @SuppressLint("MissingPermission")
    private fun openMic(): AudioRecord {
        val channel = AudioFormat.CHANNEL_IN_MONO
        val pcm = AudioFormat.ENCODING_PCM_16BIT
        for (rate in intArrayOf(48000, 44100, 32000, 16000)) {
            val minimum = AudioRecord.getMinBufferSize(rate, channel, pcm)
            if (minimum <= 0) continue
            val candidate = try {
                AudioRecord.Builder()
                    .setAudioSource(MediaRecorder.AudioSource.MIC)
                    .setAudioFormat(AudioFormat.Builder().setEncoding(pcm)
                        .setChannelMask(channel).setSampleRate(rate).build())
                    .setBufferSizeInBytes(max(minimum * 2, rate / 2)).build()
            } catch (_: UnsupportedOperationException) { continue }
              catch (_: IllegalArgumentException) { continue }
            if (candidate.state == AudioRecord.STATE_INITIALIZED &&
                candidate.channelCount == 1 && candidate.audioFormat == pcm) return candidate
            candidate.release()
        }
        throw IOException("无法初始化麦克风，请检查权限或关闭其他录音应用")
    }

    private fun readRoute(mic: AudioRecord, accepted: Boolean): Route {
        val single = mic.routedDevice
        val devices = if (Build.VERSION.SDK_INT >= 36) {
            runCatching { mic.routedDevices }.getOrNull().orEmpty().ifEmpty { listOfNotNull(single) }
        } else listOfNotNull(single)
        val muted = Build.VERSION.SDK_INT >= 29 &&
            mic.activeRecordingConfiguration?.isClientSilenced == true
        val alerts = mutableListOf<String>()
        if (muted) alerts += "系统已将录音静音"
        if (!accepted) alerts += "系统拒绝了输入请求"
        if (devices.isEmpty()) alerts += "暂时无法确认实际输入"
        else if (requested != null && devices.none { it.id == requested.id })
            alerts += "未切换到所选麦克风，当前为 " + devices.joinToString { it.inputName() }
        else if (devices.size > 1) alerts += "正在使用多路输入"
        return Route(
            devices.joinToString { it.inputName() }.ifEmpty { "未报告" },
            devices.joinToString { "${it.inputName()} · ${it.productName}" },
            alerts.joinToString(" · "),
            "${mic.sampleRate} Hz · 单声道 · PCM 16 位"
        )
    }

    // Keep a real free-space reserve for finalizing the WAV header. An ongoing take
    // has no known size; do not count or request eviction of other apps' caches.
    @SuppressLint("UsableSpace")
    private fun freeSpace(): Long = dir.usableSpace

    private fun runTake() {
        val tmp = File(dir, "$stamp.part")
        val target = File(dir, "$stamp.wav")
        val log = StringBuilder("随唱 0.4.0\n${Build.MANUFACTURER} ${Build.MODEL} · Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})\n")
        var mic: AudioRecord? = null
        var timing: TrackTiming? = null
        var issue: String? = null
        var saved: File? = null
        var rate = 0
        var peak = -120.0
        var powerSum = 0.0
        var frames = 0L
        var voiced = 0L
        var hot = false
        try {
            dir.mkdirs()
            if (freeSpace() < 16L * 1024 * 1024) throw IOException("可用空间不足 16 MB")
            val record = openMic()
            mic = record
            val accepted = requested == null || runCatching {
                record.setPreferredDevice(requested)
            }.getOrDefault(false)
            log.appendLine("请求输入  ${requested.label()}  ${requested?.productName ?: ""}")
            if (requested != null) log.appendLine("系统接受请求  " + if (accepted) "是" else "否")
            record.addOnRoutingChangedListener(listener, main)
            rate = record.sampleRate
            log.appendLine("应用录音格式  $rate Hz · 单声道 · PCM 16 位")
            val analyzer = VoiceAnalysis(rate)
            val captureClock = CaptureClock(rate)
            val data = ShortArray(rate / 40)
            var previous: Route? = null
            var lastCheck = 0L
            var lastAudio = SystemClock.elapsedRealtime()
            WavFile(tmp, rate).use { wav ->
                record.startRecording()
                if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING)
                    throw IOException("未能启动录音，请检查麦克风是否被占用")
                var pos = 0
                while (!stop) {
                    val now = SystemClock.elapsedRealtime()
                    if (changed.getAndSet(false) || now - lastCheck >= 400) {
                        lastCheck = now
                        val status = readRoute(record, accepted)
                        if (status != previous) {
                            log.appendLine("${wav.dataSize() * 500 / rate} ms   实际输入  ${status.details.ifEmpty { status.actual }}")
                            if (status.warning.isNotEmpty()) log.appendLine(status.warning)
                            main.post { onRoute(status) }
                            previous = status
                        }
                    }
                    val n = record.read(data, pos, data.size - pos, AudioRecord.READ_NON_BLOCKING)
                    if (n < 0) throw IOException("麦克风读取中断 ($n)，请检查连接后重录")
                    if (n == 0) {
                        if (now - lastAudio > 3000) throw IOException("超过 3 秒没有收到麦克风数据")
                        Thread.sleep(6)
                        continue
                    }
                    lastAudio = now
                    pos += n
                    if (pos < data.size) continue
                    wav.append(data, pos)
                    captureClock.sample(record, wav.dataSize()/2)
                    val frame = analyzer.process(data, pos)
                    pos = 0
                    frames++
                    if (frame.hz > 0) voiced++
                    peak = max(peak, frame.peakDb)
                    powerSum += 10.0.pow(frame.rmsDb / 10)
                    hot = hot || frame.nearFull
                    if (frames % 80L == 0L && freeSpace() < 8 * 1024 * 1024)
                        throw IOException("可用空间不足，已提前停止")
                    main.post { onFrame(frame) }
                }
                if (pos > 0) wav.append(data, pos)
                if (wav.dataSize() > 0) {
                    timing = captureClock.timing(wav.dataSize()/2)
                    log.appendLine("人声时钟  " + captureClock.diagnosis)
                }
            }
        } catch (_: SecurityException) {
            issue = "请检查麦克风权限和系统隐私开关"
        } catch (e: Exception) {
            issue = e.message ?: "录音意外中断"
        } finally {
            mic?.let { m ->
                runCatching { m.removeOnRoutingChangedListener(listener) }
                runCatching { m.stop() }
                m.release()
            }
            if (rate > 0 && tmp.length() > 44 && frames > 0 && tmp.renameTo(target)) {
                saved = target
                val average = 10 * log10(powerSum / frames)
                log.appendLine("时长  ${(target.length()-44)*500/rate} ms")
                log.appendLine("采样峰值  ${db(peak)} dBFS    整段 RMS  ${db(average)} dBFS")
                log.appendLine("出现连续近满幅  " + if (hot) "是" else "否")
                log.appendLine("检测到音高的帧  ${voiced * 100 / frames}%（可能包含串音）")
                if (issue != null) log.appendLine("中断  $issue")
                runCatching { File(dir, "$stamp.txt").writeText(log.toString()) }
                    .onFailure { issue = "人声可回听，未能写入麦克风详情" }
            } else {
                if (frames == 0L) tmp.delete()
                if (issue == null) issue = if (frames == 0L) "录音太短，请再试一次" else "无法写入临时录音"
            }
            main.post { onFinish(saved, issue, timing) }
        }
    }
}
