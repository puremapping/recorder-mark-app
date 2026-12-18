package com.puremapping.recordermark

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.media.MediaRecorder
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 录音前台服务。职责三件：录音 / 收集打点 / 停止时落盘。
 * 所有状态通过 [State] 单例暴露给 UI。
 */
class RecorderService : Service() {

    private var recorder: MediaRecorder? = null
    private var startedAtElapsed = 0L
    private var lastResultMsg = ""

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startRecording()
            ACTION_MARK -> {
                // 从通知栏打点（无文字，UI 里可补）
                State.addMark(SystemClock.elapsedRealtime() - startedAtElapsed, "")
            }
            ACTION_STOP -> stopRecording(intent.getStringExtra(EXTRA_NAME))
        }
        return START_NOT_STICKY
    }

    private fun startRecording() {
        if (recorder != null) return
        createChannel()
        startForeground(NOTIF_ID, buildNotification(), serviceType())

        val name = buildBaseName()
        State.beginSession(name, FileNameGuard.safe(name))

        val tmp = java.io.File(cacheDir, "rec_tmp.m4a")
        val r = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
            MediaRecorder(this) else @Suppress("DEPRECATION") MediaRecorder()
        try {
            r.setAudioSource(MediaRecorder.AudioSource.MIC)
            r.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            r.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
            r.setAudioSamplingRate(44100)
            r.setAudioEncodingBitRate(128000)
            r.setOutputFile(tmp.absolutePath)
            r.prepare()
            r.start()
        } catch (e: Exception) {
            State.setError("录音启动失败: ${e.message}")
            stopSelf()
            return
        }
        recorder = r
        liveRecorder = r
        startedAtElapsed = SystemClock.elapsedRealtime()
        State.setRecording(true)
    }

    private fun stopRecording(userName: String? = null) {
        val r = recorder ?: return
        val durationMs = SystemClock.elapsedRealtime() - startedAtElapsed
        recorder = null
        liveRecorder = null
        try { r.stop() } catch (_: Exception) {}
        try { r.release() } catch (_: Exception) {}

        // ⚠️ 整段落盘包在 try 里：任何异常都不许让进程崩掉（崩了就看不到结果）
        try {
            val tmp = java.io.File(cacheDir, "rec_tmp.m4a")
            // 保存时改名优先；没给就用开始录音时的默认名（时间戳）
            val base = FileNameGuard.safe(
                userName?.takeIf { it.isNotBlank() } ?: State.baseName.ifBlank {
                    java.text.SimpleDateFormat("yyyy-MM-dd_HHmmss", java.util.Locale.getDefault())
                        .format(java.util.Date())
                }
            ).ifBlank {
                java.text.SimpleDateFormat("yyyy-MM-dd_HHmmss", java.util.Locale.getDefault())
                    .format(java.util.Date())
            }
            var msg = ""

            // 1) 音频：先写公共目录（Syncthing 要读），失败保留私有副本
            if (tmp.exists()) {
                var audioOk = false
                try {
                    val uri = Storage.saveAudio(this, "$base.m4a") { out ->
                        tmp.inputStream().use { it.copyTo(out) }
                    }
                    if (uri != null) {
                        msg = "音频: Music/RecorderMark/$base.m4a"
                        State.lastAudioPath = "Music/RecorderMark/$base.m4a"
                        audioOk = true
                    }
                } catch (e: Exception) {
                    msg = "音频公共目录写入异常: ${e.message}"
                }
                if (!audioOk) {
                    // 兜底：拷到私有目录，至少不丢
                    try {
                        val dir = java.io.File(filesDir, "RecorderMark").apply { mkdirs() }
                        val dst = java.io.File(dir, "$base.m4a")
                        tmp.inputStream().use { i -> dst.outputStream().use { o -> i.copyTo(o) } }
                        State.lastAudioPath = dst.absolutePath
                        msg += "\n音频已存私有目录: ${dst.absolutePath}"
                    } catch (e: Exception) {
                        msg += "\n音频保存彻底失败: ${e.message}"
                    }
                }
                tmp.delete()
            } else {
                msg = "无音频临时文件（录音可能未启动）"
            }

            // 2) 打点 JSON：优先 SAF 授权目录（和音频同处，Syncthing 可搬）
            val json = State.buildJson(durationMs, "$base.m4a")
            val jsonName = "$base.marks.json"
            val safPath = Storage.writeTextToTree(this, jsonName, json)
            if (safPath != null) {
                State.lastMarksPath = safPath
                msg += "\n打点: $jsonName（已写入授权目录）"
            } else {
                val priv = Storage.saveMarksPrivate(this, jsonName, json)
                if (priv != null) {
                    State.lastMarksPath = priv.absolutePath
                    msg += if (Storage.hasTreePermission(this))
                        "\n打点: 授权目录写入失败，已存私有目录\n${priv.absolutePath}"
                    else
                        "\n打点: 未授权输出目录，已存私有目录（点上方「选择输出目录」修复）"
                } else {
                    msg += "\n打点保存失败"
                }
            }

            State.setResult(msg)
        } catch (e: Exception) {
            State.setResult("停止时异常: ${e.message}")
        } finally {
            State.setRecording(false)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun buildBaseName(): String {
        val ts = SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.getDefault()).format(Date())
        return ts
    }

    private fun serviceType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE else 0

    private fun buildNotification(): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE)
        val mark = PendingIntent.getService(
            this, 1, Intent(this, RecorderService::class.java).setAction(ACTION_MARK),
            PendingIntent.FLAG_IMMUTABLE)
        val stop = PendingIntent.getService(
            this, 2, Intent(this, RecorderService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL_ID)
            .setContentTitle("录音中")
            .setContentText("点击「打点」记录重点，或停止结束")
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setContentIntent(open)
            .addAction(Notification.Action.Builder(null, "打点", mark).build())
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
    }

    private fun createChannel() {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        if (nm.getNotificationChannel(CHANNEL_ID) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "录音", NotificationManager.IMPORTANCE_LOW))
        }
    }

    companion object {
        const val CHANNEL_ID = "recorder"
        const val NOTIF_ID = 1001
        const val ACTION_START = "com.puremapping.recordermark.START"
        const val ACTION_MARK = "com.puremapping.recordermark.MARK"
        const val ACTION_STOP = "com.puremapping.recordermark.STOP"
        const val EXTRA_NAME = "extra_name"

        /** 供 UI 读实时振幅（波形用）。未录音时返回 0。 */
        @Volatile
        private var liveRecorder: MediaRecorder? = null

        fun currentAmplitude(): Int = try {
            liveRecorder?.maxAmplitude ?: 0
        } catch (_: Exception) { 0 }

        fun start(ctx: Context) = ctx.startForegroundService(
            Intent(ctx, RecorderService::class.java).setAction(ACTION_START))
        fun mark(ctx: Context) = ctx.startService(
            Intent(ctx, RecorderService::class.java).setAction(ACTION_MARK))
        fun stop(ctx: Context, name: String? = null) = ctx.startService(
            Intent(ctx, RecorderService::class.java)
                .setAction(ACTION_STOP)
                .putExtra(EXTRA_NAME, name))
    }
}
