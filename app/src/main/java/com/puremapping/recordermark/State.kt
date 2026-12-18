package com.puremapping.recordermark

import org.json.JSONArray
import org.json.JSONObject

/** 打点记录 */
data class Mark(val ms: Long, var text: String = "")

/**
 * 全局状态（进程内）。服务写、UI 读。
 * 简化：不做 Flow/Room，单进程单实例够用。
 */
object State {
    var recording: Boolean = false
        private set
    var baseName: String = ""
    var marks: MutableList<Mark> = mutableListOf()
    var resultMsg: String = ""
    var errorMsg: String = ""
    /** 落盘实际位置（诊断用，界面显示） */
    var lastAudioPath: String = ""
    var lastMarksPath: String = ""
    /** 定时结束设定结果（录音中 UI 显示用） */
    var scheduledEndText: String = ""

    fun beginSession(name: String, safeName: String) {
        baseName = safeName
        marks = mutableListOf()
        resultMsg = ""
        errorMsg = ""
        lastAudioPath = ""
        lastMarksPath = ""
        scheduledEndText = ""
    }

    fun setRecording(v: Boolean) { recording = v }
    fun setResult(msg: String) { resultMsg = msg }
    fun setError(msg: String) { errorMsg = msg }

    fun addMark(ms: Long, text: String) {
        marks.add(Mark(if (ms < 0) 0 else ms, text))
    }

    fun buildJson(durationMs: Long, audioName: String): String {
        val root = JSONObject()
        root.put("audio", audioName)
        root.put("duration_ms", durationMs)
        val arr = JSONArray()
        marks.forEach { m ->
            arr.put(JSONObject().apply {
                put("ms", m.ms)
                put("text", m.text)
            })
        }
        root.put("marks", arr)
        return root.toString(2)
    }
}

/** 文件名净化：去掉路径分隔符等 */
object FileNameGuard {
    fun safe(name: String): String =
        name.replace(Regex("[\\\\/:*?\"<>|]"), "_").trim()
}
