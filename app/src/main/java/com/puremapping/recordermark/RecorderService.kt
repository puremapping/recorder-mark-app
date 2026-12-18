package com.puremapping.recordermark

import android.app.AlarmManager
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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.util.Log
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
    private var scheduledEndMs = 0L   // 定时结束时刻（wall clock），0=未设定
    private val stopHandler = Handler(Looper.getMainLooper())
    private val stopRunnable = Runnable {
        if (scheduledEndMs > 0L && recorder != null) {
            Log.i(TAG, "HANDLER_STOP fired")
            writeDebugLog("handler_stop at=${System.currentTimeMillis()} scheduled=$scheduledEndMs")
            stopRecording()
        }
    }

    /** 把定时链路的关键时间戳写到公共目录，真机行为可离线取证 */
    private fun writeDebugLog(line: String) {
        try {
            val ts = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.getDefault()).format(Date())
            Storage.appendTextPublic(this, "timer_debug.log", "[$ts] $line\n")
        } catch (_: Exception) {}
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> startRecording(
                intent.getLongExtra(EXTRA_RELATIVE_MIN, 0L),
                intent.getLongExtra(EXTRA_ABSOLUTE_MS, 0L),
            )
            ACTION_MARK -> {
                // 从通知栏打点（无文字，UI 里可补）
                State.addMark(SystemClock.elapsedRealtime() - startedAtElapsed, "")
            }
            ACTION_STOP -> stopRecording(intent.getStringExtra(EXTRA_NAME))
        }
        return START_NOT_STICKY
    }

    private fun startRecording(relativeMin: Long = 0L, absoluteMs: Long = 0L) {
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

        // 定时结束：绝对时刻优先，其次是相对时长。两者都合法时取较早的那个。
        val now = System.currentTimeMillis()
        val relEnd = if (relativeMin > 0) now + relativeMin * 60_000L else 0L
        val chosen = when {
            absoluteMs > now && relEnd > 0L -> minOf(absoluteMs, relEnd)
            absoluteMs > now -> absoluteMs
            relEnd > 0L -> relEnd
            else -> 0L
        }
        if (chosen > 0L) {
            scheduledEndMs = chosen
            // 主机制：前台服务内 Handler 计时。录音期间服务必活（MediaRecorder 持资源，
            // 系统必须保持 CPU 让录音继续），不依赖闹钟权限、不受省电批处理影响。
            val delayMs = (chosen - System.currentTimeMillis()).coerceAtLeast(0L)
            stopHandler.removeCallbacks(stopRunnable)
            stopHandler.postDelayed(stopRunnable, delayMs)
            Log.i(TAG, "TIMER_SET relativeMin=$relativeMin absoluteMs=$absoluteMs chosen=$chosen delayMs=$delayMs")
            writeDebugLog("set relative=$relativeMin absolute=$absoluteMs chosen=$chosen delayMs=$delayMs")
            // 兜底：闹钟（服务若被杀重建，handler 会丢，闹钟补停）
            scheduleStop(chosen)
            val endText = "已设定时结束：" + SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(chosen))
            State.scheduledEndText = endText
            State.setResult(endText)
        }
    }

    /** 用 AlarmManager 设闹钟；锁屏/后台也能触发 StopReceiver */
    private fun scheduleStop(atMs: Long) {
        try {
            val pi = PendingIntent.getBroadcast(
                this, 3,
                Intent(this, StopReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            val am = getSystemService(Context.ALARM_SERVICE) as AlarmManager
            val canExact = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                am.canScheduleExactAlarms() else true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M && canExact) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
                Log.i(TAG, "ALARM_SET exact atMs=$atMs")
            } else {
                // 无精确闹钟权限：降级为非精确（可能延迟几分钟，但不至于完全失效）
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M)
                    am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, atMs, pi)
                else am.set(AlarmManager.RTC_WAKEUP, atMs, pi)
                Log.w(TAG, "ALARM_SET inexact (no exact-alarm permission) atMs=$atMs")
            }
        } catch (e: Exception) {
            Log.e(TAG, "ALARM_SET_FAILED ${e.javaClass.simpleName}: ${e.message}")
            State.setError("定时结束设置失败: ${e.message}")
        }
    }

    private fun cancelScheduledStop() {
        if (scheduledEndMs == 0L) return
        scheduledEndMs = 0L
        stopHandler.removeCallbacks(stopRunnable)
        writeDebugLog("cancel")
        try {
            val pi = PendingIntent.getBroadcast(
                this, 3,
                Intent(this, StopReceiver::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
            )
            (getSystemService(Context.ALARM_SERVICE) as AlarmManager).cancel(pi)
        } catch (_: Exception) {}
    }

    private fun stopRecording(userName: String? = null) {
        Log.i(TAG, "STOP_CALLED scheduledEnd=$scheduledEndMs recorderAlive=${recorder != null}")
        cancelScheduledStop()
        val r = recorder ?: run { Log.w(TAG, "STOP_NO_RECORDER - 闹钟触发但录音已不在"); return }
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
            .setContentText(
                if (scheduledEndMs > 0L)
                    "计划结束 " + SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(scheduledEndMs))
                else "点击「打点」记录重点，或停止结束"
            )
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
        const val TAG = "RecorderMark"
        const val NOTIF_ID = 1001
        const val ACTION_START = "com.puremapping.recordermark.START"
        const val ACTION_MARK = "com.puremapping.recordermark.MARK"
        const val ACTION_STOP = "com.puremapping.recordermark.STOP"
        const val EXTRA_NAME = "extra_name"
        const val EXTRA_RELATIVE_MIN = "extra_relative_min"
        const val EXTRA_ABSOLUTE_MS = "extra_absolute_ms"

        /** 供 UI 读实时振幅（波形用）。未录音时返回 0。 */
        @Volatile
        private var liveRecorder: MediaRecorder? = null

        fun currentAmplitude(): Int = try {
            liveRecorder?.maxAmplitude ?: 0
        } catch (_: Exception) { 0 }

        fun start(
            ctx: Context,
            relativeMin: Long = 0L,
            absoluteMs: Long = 0L,
        ) = ctx.startForegroundService(
            Intent(ctx, RecorderService::class.java)
                .setAction(ACTION_START)
                .putExtra(EXTRA_RELATIVE_MIN, relativeMin)
                .putExtra(EXTRA_ABSOLUTE_MS, absoluteMs)
        )
        fun mark(ctx: Context) = ctx.startService(
            Intent(ctx, RecorderService::class.java).setAction(ACTION_MARK))
        fun stop(ctx: Context, name: String? = null) = ctx.startService(
            Intent(ctx, RecorderService::class.java)
                .setAction(ACTION_STOP)
                .putExtra(EXTRA_NAME, name))
    }
}
