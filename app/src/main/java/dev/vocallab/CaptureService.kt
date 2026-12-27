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

/** One non-restartable foreground session. An intent never contains the projection grant. */
internal class CaptureService : Service() {
    companion object {
        private const val CHANNEL = "practice_capture"
        private const val NOTIFICATION = 508
        private const val END = "dev.vocallab.END_PRACTICE"
        private val main = Handler(Looper.getMainLooper())
        private var sequence = 0L
        private var active = false
        private var pending: ((CaptureService?, String?) -> Unit)? = null

        fun open(context: Context, ready: (CaptureService?, String?) -> Unit) {
            if (pending != null || active) {
                ready(null, "已有练习在使用伴奏采集")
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
    private var sessionId = 0L
    override fun onBind(intent: Intent?) = null

    private fun notification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stop = PendingIntent.getService(
            this, sessionId.toInt(),
            Intent(this,CaptureService::class.java).setAction(END).putExtra("session",sessionId),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("随唱 · 系统音频共享")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .addAction(Notification.Action.Builder(null, "结束共享", stop).build())
            .build()
    }

    private fun foreground(text: String) {
        val note = notification(text)
        if (Build.VERSION.SDK_INT >= 29) {
            val microphone = if (Build.VERSION.SDK_INT >= 30)
                ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0
            startForeground(NOTIFICATION, note, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION or microphone)
        } else startForeground(NOTIFICATION, note)
    }

    fun recording(inProgress: Boolean) {
        if (!active || sessionId != sequence) return
        val text = if (inProgress) "正在录制人声与获准共享的媒体音频"
                   else "已停止录音 · 五分钟内可继续练习"
        runCatching { foreground(text) }.onFailure { onLost() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == END) {
            if (active && sessionId == intent.getLongExtra("session", -1)) onLost()
            if (!active && pending == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        val ready = pending
        if (ready == null || intent?.getLongExtra("session", -1) != sequence) {
            if (!active && pending == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        pending = null
        sessionId = sequence
        try {
            val nm = getSystemService(NotificationManager::class.java)!!
            nm.createNotificationChannel(NotificationChannel(CHANNEL, "双轨练习", NotificationManager.IMPORTANCE_LOW))
            foreground("正在准备本次练习")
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
        if (sessionId == sequence) active = false
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onDestroy() {
        if (sessionId == sequence) active = false
        val lost = onLost
        onLost = {}
        lost()
        super.onDestroy()
    }
}
