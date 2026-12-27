package dev.vocallab

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.Looper

/**
 * A single, non-restartable foreground session. Consent lives only in the
 * activity's in-process callback and is never serialized into a restart intent.
 */
internal class CaptureService : Service() {
    companion object {
        private const val CHANNEL = "practice_capture"
        private const val NOTIFICATION = 508
        private val main = Handler(Looper.getMainLooper())
        private var sequence = 0L
        private var active = false
        private var pending: ((CaptureService?, String?) -> Unit)? = null

        // Main thread only. Do not request MediaProjection until startForeground succeeds.
        fun open(context: Context, ready: (CaptureService?, String?) -> Unit) {
            if (pending != null || active) {
                ready(null, "已有录音在使用伴奏采集")
                return
            }
            val serial = ++sequence
            pending = ready
            val cmd = Intent(context, CaptureService::class.java).putExtra("session", serial)
            try {
                checkNotNull(context.startForegroundService(cmd))
                main.postDelayed({
                    if (serial == sequence && pending != null) {
                        runCatching { context.stopService(cmd) }
                        val notify = pending
                        pending = null
                        notify?.invoke(null, "系统启动采集服务超时")
                    }
                }, 8000L)
            } catch (_: RuntimeException) {
                pending = null
                ready(null, "无法启动采集服务，请保持应用在前台")
            }
        }
    }

    var onLost: () -> Unit = {}
    override fun onBind(intent: Intent?) = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val ready = pending
        if (ready == null || intent?.getLongExtra("session", -1) != sequence) {
            if (!active) stopSelf(startId)
            return START_NOT_STICKY
        }
        pending = null
        try {
            val nm = getSystemService(NotificationManager::class.java)!!
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "双轨练习", NotificationManager.IMPORTANCE_LOW))
            val open = PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java)
                    .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
            val note = Notification.Builder(this, CHANNEL)
                .setContentTitle("随唱 · 双轨练习")
                .setContentText("正在采集麦克风和获准的播放音频，点按返回录音页")
                .setSmallIcon(android.R.drawable.ic_btn_speak_now)
                .setContentIntent(open).setOngoing(true).build()
            if (Build.VERSION.SDK_INT >= 29) {
                val mic = if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
                startForeground(NOTIFICATION, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or mic)
            } else {
                startForeground(NOTIFICATION, note)
            }
            active = true
        } catch (_: RuntimeException) {
            stopSelf(startId)
            ready(null, "无法启动前台采集，请检查录音和系统分享权限")
            return START_NOT_STICKY
        }
        ready(this, null)
        return START_NOT_STICKY
    }

    fun release() {
        onLost = {}
        active = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        active = false
        onLost()
        onLost = {}
        super.onDestroy()
    }
}
