package com.puremapping.recordermark

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * 自更新：查 GitHub Releases latest，有新版则下载 APK 并拉起系统安装器。
 *
 * 判据：release 的 tag_name（形如 v0.8）解析成整数版本码，和本地 versionCode 比。
 * 签名：新旧 APK 必须用同一签名——本机 debug.keystore 固定，故 debug 构建可直接覆盖安装。
 */
object Updater {

    private const val API =
        "https://api.github.com/repos/puremapping/recorder-mark-app/releases/latest"
    private const val UA = "RecorderMark-App"

    data class Release(val tag: String, val code: Int, val apkUrl: String?, val notes: String)

    /** tag "v0.8" -> 8；"v1.2" -> 102。解析失败返回 -1 */
    fun tagToCode(tag: String): Int {
        val t = tag.trim().removePrefix("v").removePrefix("V")
        val parts = t.split(".")
        return try {
            val major = parts.getOrNull(0)?.toInt() ?: return -1
            val minor = parts.getOrNull(1)?.toInt() ?: 0
            major * 100 + minor
        } catch (_: Exception) {
            -1
        }
    }

    /** 查最新 release；返回 null 表示已是最新或无可用 APK */
    suspend fun check(localCode: Int): Result<Release?> = withContext(Dispatchers.IO) {
        try {
            val conn = URL(API).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Accept", "application/vnd.github+json")
            conn.connectTimeout = 12000
            conn.readTimeout = 12000
            val code = conn.responseCode
            if (code != 200) {
                conn.disconnect()
                return@withContext Result.failure(Exception("HTTP $code"))
            }
            val body = conn.inputStream.bufferedReader().use { it.readText() }
            conn.disconnect()

            val json = JSONObject(body)
            val tag = json.optString("tag_name", "")
            val remoteCode = tagToCode(tag)
            if (remoteCode < 0 || remoteCode <= localCode) {
                return@withContext Result.success(null)   // 已是最新
            }
            val notes = json.optString("body", "")
            var apkUrl: String? = null
            val assets = json.optJSONArray("assets")
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.optJSONObject(i) ?: continue
                    val name = a.optString("name", "")
                    if (name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = a.optString("browser_download_url", "")
                        break
                    }
                }
            }
            if (apkUrl.isNullOrBlank()) {
                return@withContext Result.failure(Exception("release 无 APK 附件"))
            }
            Result.success(Release(tag, remoteCode, apkUrl, notes))
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 下载 APK 到 cacheDir/update/，返回本地文件 */
    suspend fun download(
        context: Context,
        url: String,
        onProgress: ((Int) -> Unit)? = null,
    ): Result<File> = withContext(Dispatchers.IO) {
        try {
            val dir = File(context.cacheDir, "update").apply { mkdirs() }
            val apk = File(dir, "update.apk")
            val conn = URL(url).openConnection() as HttpURLConnection
            conn.requestMethod = "GET"
            conn.setRequestProperty("User-Agent", UA)
            conn.connectTimeout = 15000
            conn.readTimeout = 30000
            val code = conn.responseCode
            if (code != 200) {
                conn.disconnect()
                return@withContext Result.failure(Exception("下载 HTTP $code"))
            }
            val total = conn.contentLength
            var read = 0L
            conn.inputStream.use { input ->
                FileOutputStream(apk).use { out ->
                    val buf = ByteArray(8192)
                    var n: Int
                    while (input.read(buf).also { n = it } > 0) {
                        out.write(buf, 0, n)
                        read += n
                        if (total > 0) onProgress?.invoke((read * 100 / total).toInt())
                    }
                }
            }
            conn.disconnect()
            Result.success(apk)
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    /** 拉起系统安装器。Android 8+ 需用户授权「安装未知应用」，首次会弹设置页 */
    fun install(context: Context, apk: File) {
        val uri: Uri = FileProvider.getUriForFile(
            context, "${context.packageName}.fileprovider", apk
        )
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        context.startActivity(intent)
    }

    /** 本地 versionCode（供 UI 显示与比较） */
    fun localCode(context: Context): Int = try {
        val p = context.packageManager.getPackageInfo(context.packageName, 0)
        if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P)
            p.longVersionCode.toInt()
        else
            @Suppress("DEPRECATION") p.versionCode
    } catch (_: Exception) {
        -1
    }
}
