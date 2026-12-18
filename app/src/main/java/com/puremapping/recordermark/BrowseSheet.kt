package com.puremapping.recordermark

import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private val BrowseInk     = Color(0xFF1C1C1E)
private val BrowseSubInk  = Color(0xFF8E8E93)
private val BrowseHair    = Color(0xFFE5E5EA)
private val BrowseSurface = Color(0xFFFFFFFF)
private val BrowseBG      = Color(0xFFF7F7FA)
private val BrowseBlue    = Color(0xFF007AFF)

/**
 * 历史录音浏览页。
 * - 列表来自 MediaStore（Music/RecorderMark）
 * - 点一下交给系统播放器（第三方 App 播放，不在本 App 内实现解码）
 * - 长按删除（带确认）
 */
@Composable
fun BrowseSheet(onClose: () -> Unit, onRefresh: () -> Unit) {
    val ctx = LocalContext.current
    var items by remember { mutableStateOf<List<Storage.Item>>(emptyList()) }
    var loading by remember { mutableStateOf(true) }
    var pendingDelete by remember { mutableStateOf<Storage.Item?>(null) }
    var reloadKey by remember { mutableStateOf(0) }

    LaunchedEffect(reloadKey) {
        loading = true
        items = Storage.listRecordings(ctx)
        loading = false
    }

    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false)
    ) {
        Box(
            Modifier.fillMaxSize().background(BrowseBG)
        ) {
            Column(Modifier.fillMaxSize()) {
                // 顶栏
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        "历史录音",
                        fontSize = 28.sp,
                        fontWeight = FontWeight.Bold,
                        color = BrowseInk,
                        letterSpacing = (-0.4).sp,
                        modifier = Modifier.weight(1f)
                    )
                    TextButton(onClick = onClose) {
                        Text("完成", fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold, color = BrowseBlue)
                    }
                }

                if (loading) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = BrowseBlue, strokeWidth = 2.dp)
                    }
                } else if (items.isEmpty()) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("还没有录音", fontSize = 16.sp, color = BrowseSubInk)
                            Spacer(Modifier.height(6.dp))
                            Text("回到主页开始第一段", fontSize = 13.sp, color = BrowseSubInk)
                        }
                    }
                } else {
                    LazyColumn(
                        Modifier.fillMaxSize().padding(horizontal = 16.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        items(items, key = { it.audioUri.toString() }) { item ->
                            RecordingRow(
                                item = item,
                                markCount = remember(item.marksUri) {
                                    Storage.countMarks(ctx, item.marksUri)
                                },
                                onPlay = { playAudio(ctx, item.audioUri) },
                                onDelete = { pendingDelete = item }
                            )
                        }
                        item { Spacer(Modifier.height(24.dp)) }
                    }
                }
            }

            // 删除确认
            pendingDelete?.let { target ->
                AlertDialog(
                    onDismissRequest = { pendingDelete = null },
                    shape = RoundedCornerShape(20.dp),
                    containerColor = BrowseSurface,
                    title = { Text("删除录音", fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold, color = BrowseInk) },
                    text = {
                        Text(
                            "「${target.name}」及其打点文件将被删除，无法恢复。",
                            fontSize = 14.sp, color = BrowseSubInk, lineHeight = 20.sp
                        )
                    },
                    confirmButton = {
                        TextButton(onClick = {
                            Storage.deleteItem(ctx, target)
                            pendingDelete = null
                            reloadKey++
                            onRefresh()
                        }) { Text("删除", fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold, color = Color(0xFFFF3B30)) }
                    },
                    dismissButton = {
                        TextButton(onClick = { pendingDelete = null }) {
                            Text("取消", fontSize = 17.sp, color = BrowseBlue)
                        }
                    }
                )
            }
        }
    }
}

@Composable
private fun RecordingRow(
    item: Storage.Item,
    markCount: Int,
    onPlay: () -> Unit,
    onDelete: () -> Unit
) {
    Row(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(BrowseSurface)
            .clickable(onClick = onPlay)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Column(Modifier.weight(1f)) {
            Text(
                item.name,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                color = BrowseInk,
                letterSpacing = (-0.1).sp
            )
            Spacer(Modifier.height(4.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
                        .format(Date(item.modified)),
                    fontSize = 12.sp, color = BrowseSubInk
                )
                Text("  ·  ", fontSize = 12.sp, color = BrowseSubInk)
                Text(fmtSize(item.sizeBytes), fontSize = 12.sp, color = BrowseSubInk)
                if (markCount >= 0) {
                    Text("  ·  ", fontSize = 12.sp, color = BrowseSubInk)
                    Text("$markCount 个打点", fontSize = 12.sp, color = BrowseSubInk)
                }
            }
        }
        Box(
            Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable(onClick = onDelete)
                .padding(horizontal = 10.dp, vertical = 6.dp)
        ) {
            Text("删除", fontSize = 13.sp, color = Color(0xFFFF3B30))
        }
    }
}

/** 交给系统/第三方播放器打开 */
private fun playAudio(ctx: Context, uri: Uri) {
    try {
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "audio/mp4")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(intent, "播放"))
    } catch (_: Exception) {
        try {
            // 兜底：用通用音频 MIME 再试一次
            val intent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(uri, "audio/*")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            ctx.startActivity(Intent.createChooser(intent, "播放"))
        } catch (_: Exception) { }
    }
}

private fun fmtSize(bytes: Long): String = when {
    bytes >= 1024 * 1024 -> String.format(Locale.US, "%.1f MB", bytes / 1024.0 / 1024.0)
    bytes >= 1024 -> "${bytes / 1024} KB"
    else -> "$bytes B"
}
