package com.puremapping.recordermark

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import androidx.documentfile.provider.DocumentFile
import java.io.File
import java.io.OutputStream

/**
 * 落盘逻辑。目标：写进公共目录 Music/RecorderMark/，让 Syncthing 能读到。
 *
 * 风险点（M1 首要验证）：MediaStore 对自定义格式 .json 的支持。
 * MediaStore 的 volume 只接受有限的 MIME 类型；写 .json 用
 * MediaStore.Files（也就是 Download 类语义）可能失败或落到 Downloads。
 * 因此这里采用「双路径」：
 *   1) 音频 .m4a  → MediaStore.Audio（标准做法，Music 公共目录）
 *   2) .marks.json → 先试 MediaStore.Files 写入 Music/RecorderMark；
 *      失败则退回 app 私有目录，并由调用方提示用户手动导出
 */
object Storage {

    const val SUBDIR = "RecorderMark"

    /** 音频：写入 Music/RecorderMark/，返回写入结果 */
    fun saveAudio(context: Context, displayName: String, write: (OutputStream) -> Unit): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Audio.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Audio.Media.MIME_TYPE, "audio/mp4")
            put(MediaStore.Audio.Media.RELATIVE_PATH,
                Environment.DIRECTORY_MUSIC + "/" + SUBDIR)
            put(MediaStore.Audio.Media.IS_PENDING, 1)
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
            ?: return null
        try {
            resolver.openOutputStream(uri)?.use { write(it) }
            values.clear()
            values.put(MediaStore.Audio.Media.IS_PENDING, 0)
            resolver.update(uri, values, null, null)
            return uri
        } catch (e: Exception) {
            resolver.delete(uri, null, null)
            return null
        }
    }

    /**
     * 打点 JSON：MediaStore.Files 对 application/json 会被拒（2026-10-19 真机实测）。
     * 改用 SAF 目录授权（见 writeTextToTree）。
     */

    /** 保存 SAF 授权目录的 Uri（持久化） */
    fun storeTreeUri(context: Context, uri: Uri) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .edit().putString(KEY_TREE, uri.toString()).apply()
    }

    fun getTreeUri(context: Context): Uri? {
        val s = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString(KEY_TREE, null) ?: return null
        return try { Uri.parse(s) } catch (e: Exception) { null }
    }

    fun hasTreePermission(context: Context): Boolean = getTreeUri(context) != null

    /** 向授权目录的文件追加一行（诊断日志用）。SAF 无 append：读到旧内容再整体重写。失败静默返回 null */
    fun appendTextPublic(context: Context, name: String, line: String): String? {
        return try {
            val tree = getTreeUri(context) ?: return null
            val dir = DocumentFile.fromTreeUri(context, tree) ?: return null
            val f = dir.findFile(name)
            val old = if (f != null && f.exists())
                context.contentResolver.openInputStream(f.uri)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
            else ""
            val newContent = old + line
            val uri = writeTextToTree(context, name, newContent)
            if (uri != null) "SAF:$name" else null
        } catch (_: Exception) { null }
    }

    /** 用 SAF 目录写文本文件，返回 uri 字符串；失败返回 null */
    fun writeTextToTree(context: Context, displayName: String, content: String): String? {
        val tree = getTreeUri(context) ?: return null
        return try {
            val dir = DocumentFile.fromTreeUri(context, tree) ?: return null
            // 同名先删，否则会生成 "(1)" 副本
            dir.findFile(displayName)?.delete()
            val f = dir.createFile("application/json", displayName) ?: return null
            context.contentResolver.openOutputStream(f.uri)?.use {
                it.write(content.toByteArray(Charsets.UTF_8))
            }
            f.uri.toString()
        } catch (e: Exception) {
            null
        }
    }

    private const val PREF = "recorder_mark"
    private const val KEY_TREE = "tree_uri"

    /** 兜底：写 app 私有目录，返回实际文件路径 */
    fun saveMarksPrivate(context: Context, displayName: String, json: String): File? {
        return try {
            val dir = File(context.filesDir, SUBDIR).apply { mkdirs() }
            val f = File(dir, displayName)
            f.writeText(json, Charsets.UTF_8)
            f
        } catch (e: Exception) {
            null
        }
    }

    // ---------- 浏览 ----------

    /** 一条录音记录（音频 + 可选打点 JSON） */
    data class Item(
        val name: String,        // 不含扩展名
        val audioUri: Uri,       // 可直接交给播放器
        val audioPath: String,   // 显示用
        val marksUri: Uri?,      // 打点文件（可能没有）
        val sizeBytes: Long,
        val modified: Long
    )

    /** 列出 Music/RecorderMark 下的录音（查询 MediaStore，按时间倒序） */
    fun listRecordings(context: Context): List<Item> {
        val out = mutableListOf<Item>()
        try {
            val collection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
                MediaStore.Audio.Media.getContentUri(MediaStore.VOLUME_EXTERNAL_PRIMARY)
            else MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
            val proj = arrayOf(
                MediaStore.Audio.Media._ID,
                MediaStore.Audio.Media.DISPLAY_NAME,
                MediaStore.Audio.Media.SIZE,
                MediaStore.Audio.Media.DATE_MODIFIED
            )
            val sel = "${MediaStore.Audio.Media.RELATIVE_PATH} LIKE ?"
            val args = arrayOf("%$SUBDIR%")
            context.contentResolver.query(
                collection, proj, sel, args,
                "${MediaStore.Audio.Media.DATE_MODIFIED} DESC"
            )?.use { c ->
                val iId = c.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val iName = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
                val iSize = c.getColumnIndexOrThrow(MediaStore.Audio.Media.SIZE)
                val iMod = c.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
                while (c.moveToNext()) {
                    val id = c.getLong(iId)
                    val display = c.getString(iName) ?: continue
                    if (!display.endsWith(".m4a", true) && !display.endsWith(".mp4", true)) continue
                    val uri = android.content.ContentUris.withAppendedId(collection, id)
                    val base = display.substringBeforeLast('.')
                    out.add(
                        Item(
                            name = base,
                            audioUri = uri,
                            audioPath = "Music/$SUBDIR/$display",
                            marksUri = findMarkFile(context, "$base.marks.json"),
                            sizeBytes = c.getLong(iSize),
                            modified = c.getLong(iMod) * 1000L
                        )
                    )
                }
            }
        } catch (_: Exception) { }
        return out
    }

    /** 在授权目录里找同名打点文件 */
    fun findMarkFile(context: Context, name: String): Uri? {
        val tree = getTreeUri(context) ?: return null
        return try {
            DocumentFile.fromTreeUri(context, tree)?.findFile(name)?.uri
        } catch (_: Exception) { null }
    }

    /** 读打点条数。失败返回 -1 */
    fun countMarks(context: Context, uri: Uri?): Int {
        if (uri == null) return -1
        return try {
            val text = context.contentResolver.openInputStream(uri)?.use {
                it.readBytes().toString(Charsets.UTF_8)
            } ?: return -1
            org.json.JSONObject(text).optJSONArray("marks")?.length() ?: 0
        } catch (_: Exception) { -1 }
    }

    /** 删除一条录音（含打点文件） */
    fun deleteItem(context: Context, item: Item): Boolean {
        return try {
            context.contentResolver.delete(item.audioUri, null, null)
            findMarkFile(context, "${item.name}.marks.json")?.let {
                DocumentFile.fromSingleUri(context, it)?.delete()
            }
            true
        } catch (_: Exception) { false }
    }
}
