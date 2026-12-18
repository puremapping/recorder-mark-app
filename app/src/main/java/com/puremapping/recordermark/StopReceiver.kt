package com.puremapping.recordermark

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log

/**
 * 定时结束的闹钟接收器。
 *
 * 为什么不用 PendingIntent.getService 直接发 ACTION_STOP：
 * Android 8+ 限制后台 startService，闹钟在 App 后台时发的服务启动会被系统丢弃，
 * 表现就是「定时未生效」。广播没有这个限制，收到后再 startForegroundService 即可。
 */
class StopReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        Log.i("RecorderMark", "ALARM_RECEIVED - 定时结束闹钟触发")
        val i = Intent(context, RecorderService::class.java).setAction(RecorderService.ACTION_STOP)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(i)
        } else {
            context.startService(i)
        }
    }
}
