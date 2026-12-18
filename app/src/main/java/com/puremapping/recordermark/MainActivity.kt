package com.puremapping.recordermark

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.Locale

// ── Apple 风设计 token ─────────────────────────────────────────────
// 依据 skill apple-design：克制、即时反馈、光学字号、材料层级
private val Ink        = Color(0xFF1C1C1E)
private val SubInk     = Color(0xFF8E8E93)
private val Hairline   = Color(0xFFE5E5EA)
private val Surface    = Color(0xFFFFFFFF)
private val CanvasBG   = Color(0xFFF7F7FA)
private val AccentRed  = Color(0xFFFF3B30)
private val AccentBlue = Color(0xFF007AFF)
private val MarkBlue   = Color(0xFF0A84FF)

/** 触觉反馈（原则 13：因果 + 同帧） */
private fun tap(ctx: Context, ms: Long = 12) {
    try {
        val v = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager)
                .defaultVibrator
        } else {
            @Suppress("DEPRECATION")
            ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q)
            v.vibrate(VibrationEffect.createOneShot(ms, VibrationEffect.DEFAULT_AMPLITUDE))
        else @Suppress("DEPRECATION") v.vibrate(ms)
    } catch (_: Exception) {}
}

class MainActivity : ComponentActivity() {

    private val permLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { /* 结果由 UI 侧重新检查 */ }

    /** SAF 目录选择：拿持久读写权限，之后 JSON 直接写这个目录 */
    private val dirLauncher = registerForActivityResult(
        ActivityResultContracts.OpenDocumentTree()
    ) { uri ->
        if (uri != null) {
            try {
                contentResolver.takePersistableUriPermission(
                    uri,
                    android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION or
                        android.content.Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                )
                Storage.storeTreeUri(this, uri)
                dirChosen = true
            } catch (e: Exception) {
                dirChosen = false
            }
        }
    }

    private var dirChosen = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 键盘弹起时压缩布局（而不是遮住底部按钮）
        window.setSoftInputMode(
            android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE or
                android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED
        )
        ensurePermissions()
        setContent { App() }
    }

    private fun ensurePermissions() {
        val need = mutableListOf(Manifest.permission.RECORD_AUDIO)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
            need.add(Manifest.permission.POST_NOTIFICATIONS)
        val missing = need.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) permLauncher.launch(missing.toTypedArray())
    }

    private fun hasMic(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    @Composable
    private fun App() {
        var elapsed by remember { mutableStateOf(0L) }
        var draft by remember { mutableStateOf("") }
        // ⚠️ 打点冻结时间戳。>=0 表示有一条待填写的打点；-1 表示没有。
        // 用它做「内联输入条」开关，不弹窗、不遮罩。
        var pendingMs by remember { mutableStateOf(-1L) }
        // ⚠️ 这些必须是 Compose state：普通 var 改动不会触发重组，界面看起来像「没反应」
        var isRec by remember { mutableStateOf(false) }
        var markCount by remember { mutableStateOf(0) }
        var resultText by remember { mutableStateOf("") }
        var hasDir by remember { mutableStateOf(Storage.hasTreePermission(this@MainActivity)) }
        var showBrowse by remember { mutableStateOf(false) }
        var showNameDialog by remember { mutableStateOf(false) }
        var nameDraft by remember { mutableStateOf("") }
        // 自更新状态
        var checking by remember { mutableStateOf(false) }
        var updateInfo by remember { mutableStateOf<Updater.Release?>(null) }
        var updateMsg by remember { mutableStateOf("") }
        var downloading by remember { mutableStateOf(false) }
        var progress by remember { mutableStateOf(0) }
        // 定时结束：0=不设；1=相对时长；2=绝对时刻
        var timerMode by remember { mutableStateOf(0) }
        var timerMinutes by remember { mutableStateOf("30") }
        var timerHour by remember { mutableStateOf("21") }
        var timerMinute by remember { mutableStateOf("00") }
        val ctx = this@MainActivity
        fun checkUpdate() {
            if (checking) return
            checking = true; updateMsg = "检查中…"; updateInfo = null
            val local = Updater.localCode(ctx)
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
                val r = Updater.check(local)
                checking = false
                r.onSuccess { rel ->
                    if (rel == null) updateMsg = "已是最新版本"
                    else { updateInfo = rel; updateMsg = "" }
                }.onFailure { updateMsg = "检查失败：${it.message ?: "网络错误"}" }
            }
        }
        fun doDownload(rel: Updater.Release) {
            if (downloading) return
            downloading = true; progress = 0; updateMsg = "下载中…"
            kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.Main).launch {
                val r = Updater.download(ctx, rel.apkUrl!!) { progress = it }
                downloading = false
                r.onSuccess { apk -> Updater.install(ctx, apk); updateMsg = "准备安装…" }
                 .onFailure { updateMsg = "下载失败：${it.message ?: "错误"}" }
            }
        }
        // 从系统目录选择器返回时会 resume，此时重读授权状态
        val lifecycleOwner = androidx.lifecycle.compose.LocalLifecycleOwner.current
        DisposableEffect(lifecycleOwner) {
            val obs = androidx.lifecycle.LifecycleEventObserver { _, e ->
                if (e == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                    hasDir = Storage.hasTreePermission(this@MainActivity)
                }
            }
            lifecycleOwner.lifecycle.addObserver(obs)
            onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
        }

        // 计时循环
        LaunchedEffect(isRec) {
            while (isRec) {
                if (startAt > 0) elapsed = SystemClock.elapsedRealtime() - startAt
                // Service 侧自行停止（定时结束/异常）时同步 UI 状态
                if (!State.recording) {
                    isRec = false
                    markCount = State.marks.size
                    resultText = State.resultMsg
                    break
                }
                delay(200)
            }
        }
        // 停止后轮询结果（服务落盘是异步的）
        LaunchedEffect(isRec) {
            if (!isRec) {
                repeat(40) {
                    delay(150)
                    markCount = State.marks.size
                    if (State.resultMsg.isNotBlank()) {
                        resultText = State.resultMsg
                        return@LaunchedEffect
                    }
                }
                if (resultText.isBlank() && State.resultMsg.isNotBlank())
                    resultText = State.resultMsg
            }
        }
        LaunchedEffect(Unit) { }

        MaterialTheme {
            Box(Modifier.fillMaxSize().background(CanvasBG)) {
                Column(
                    Modifier.fillMaxSize()
                        .imePadding()
                        .padding(horizontal = 28.dp)
                        .verticalScroll(rememberScrollState()),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Spacer(Modifier.height(28.dp))

                    Text(
                        "录音",
                        fontSize = 34.sp,
                        fontWeight = FontWeight.Bold,
                        color = Ink,
                        letterSpacing = (-0.5).sp
                    )
                    Spacer(Modifier.height(4.dp))
                    Text(
                        if (isRec) "正在录音" else "轻点开始",
                        fontSize = 15.sp,
                        color = SubInk,
                        letterSpacing = 0.2.sp
                    )
                    Spacer(Modifier.height(10.dp))
                    // 浏览入口 + 检查更新
                    Row(
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            "历史录音",
                            fontSize = 14.sp,
                            color = AccentBlue,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { showBrowse = true }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                        Text(
                            "·",
                            fontSize = 14.sp,
                            color = Hairline,
                            modifier = Modifier.padding(horizontal = 2.dp)
                        )
                        Text(
                            if (checking) "检查中…" else "检查更新",
                            fontSize = 14.sp,
                            color = AccentBlue,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { checkUpdate() }
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                        )
                    }
                    // 更新提示：发现新版 / 下载进度 / 结果消息
                    if (updateInfo != null || updateMsg.isNotBlank()) {
                        Spacer(Modifier.height(8.dp))
                        Card(
                            colors = CardDefaults.cardColors(containerColor = Surface),
                            shape = RoundedCornerShape(12.dp),
                            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                        ) {
                            Column(Modifier.padding(14.dp)) {
                                if (updateInfo != null) {
                                    val rel = updateInfo!!
                                    Text("发现新版本 ${rel.tag}", fontSize = 15.sp,
                                        fontWeight = FontWeight.SemiBold, color = Ink)
                                    Spacer(Modifier.height(4.dp))
                                    Text(
                                        if (downloading) "下载中 $progress%"
                                        else "点击下载并安装",
                                        fontSize = 13.sp, color = SubInk
                                    )
                                    Spacer(Modifier.height(10.dp))
                                    AppleButton("更新", AccentBlue, Color.White, 40) {
                                        doDownload(rel)
                                    }
                                } else {
                                    Text(updateMsg, fontSize = 13.sp, color = SubInk)
                                }
                            }
                        }
                    }

                    Spacer(Modifier.height(36.dp))

                    Text(
                        fmt(elapsed),
                        fontSize = 68.sp,
                        fontWeight = FontWeight.Thin,
                        color = Ink,
                        letterSpacing = (-2).sp
                    )

                    Spacer(Modifier.height(6.dp))
                    if (isRec && State.scheduledEndText.isNotBlank()) {
                        Text(State.scheduledEndText, fontSize = 13.sp, color = MarkBlue)
                        Spacer(Modifier.height(6.dp))
                    }

                    Spacer(Modifier.height(14.dp))

                    Waveform(recording = isRec)
                    Spacer(Modifier.height(24.dp))

                    // 定时结束设置（仅录音前可改）
                    if (!isRec) {
                        Card(
                            colors = CardDefaults.cardColors(containerColor = Surface),
                            shape = RoundedCornerShape(14.dp),
                            elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
                        ) {
                            Column(Modifier.padding(16.dp)) {
                                Text("定时结束", fontSize = 14.sp,
                                    fontWeight = FontWeight.SemiBold, color = Ink)
                                Spacer(Modifier.height(10.dp))
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    listOf("不设", "相对时长", "绝对时刻").forEachIndexed { idx, label ->
                                        val selected = timerMode == idx
                                        Text(
                                            label,
                                            fontSize = 13.sp,
                                            color = if (selected) Color.White else SubInk,
                                            modifier = Modifier
                                                .clip(RoundedCornerShape(8.dp))
                                                .background(if (selected) AccentBlue else CanvasBG)
                                                .clickable { timerMode = idx; tap(ctx, 10) }
                                                .padding(horizontal = 12.dp, vertical = 7.dp)
                                        )
                                        Spacer(Modifier.width(8.dp))
                                    }
                                }
                                if (timerMode == 1) {
                                    Spacer(Modifier.height(10.dp))
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        Text("录制", fontSize = 13.sp, color = SubInk)
                                        Spacer(Modifier.width(8.dp))
                                        androidx.compose.material3.OutlinedTextField(
                                            value = timerMinutes,
                                            onValueChange = { timerMinutes = it.filter { c -> c.isDigit() }.take(3) },
                                            singleLine = true,
                                            modifier = Modifier.width(80.dp),
                                            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp),
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text("分钟后自动停止", fontSize = 13.sp, color = SubInk)
                                    }
                                } else if (timerMode == 2) {
                                    Spacer(Modifier.height(10.dp))
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        androidx.compose.material3.OutlinedTextField(
                                            value = timerHour,
                                            onValueChange = { timerHour = it.filter { c -> c.isDigit() }.take(2) },
                                            singleLine = true,
                                            modifier = Modifier.width(64.dp),
                                            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp),
                                        )
                                        Text(":", fontSize = 16.sp, color = SubInk)
                                        androidx.compose.material3.OutlinedTextField(
                                            value = timerMinute,
                                            onValueChange = { timerMinute = it.filter { c -> c.isDigit() }.take(2) },
                                            singleLine = true,
                                            modifier = Modifier.width(64.dp),
                                            textStyle = androidx.compose.ui.text.TextStyle(fontSize = 14.sp),
                                        )
                                        Spacer(Modifier.width(8.dp))
                                        Text("到点自动停止（过则次日）", fontSize = 12.sp, color = SubInk)
                                    }
                                }
                            }
                        }
                        Spacer(Modifier.height(20.dp))
                    }

                    if (!isRec) {
                        AppleButton("开始录音", AccentRed, Color.White, 64) {
                            if (!hasMic()) { ensurePermissions(); return@AppleButton }
                            startAt = SystemClock.elapsedRealtime()
                            elapsed = 0
                            State.marks = mutableListOf()
                            State.resultMsg = ""
                            resultText = ""
                            markCount = 0
                            isRec = true
                            tap(this@MainActivity, 20)
                            // 定时结束：两种模式算出要传给 Service 的参数
                            var rel = 0L
                            var abs = 0L
                            if (timerMode == 1) {
                                rel = timerMinutes.toLongOrNull()?.takeIf { it > 0 } ?: 0L
                            } else if (timerMode == 2) {
                                val h = timerHour.toIntOrNull()
                                val m = timerMinute.toIntOrNull()
                                if (h != null && m != null && h in 0..23 && m in 0..59) {
                                    val cal = java.util.Calendar.getInstance().apply {
                                        set(java.util.Calendar.HOUR_OF_DAY, h)
                                        set(java.util.Calendar.MINUTE, m)
                                        set(java.util.Calendar.SECOND, 0)
                                    }
                                    var end = cal.timeInMillis
                                    if (end <= System.currentTimeMillis()) end += 24 * 60 * 60 * 1000L
                                    abs = end
                                }
                            }
                            RecorderService.start(this@MainActivity, rel, abs)
                        }
                    } else {
                        AppleButton("打点", MarkBlue, Color.White, 64) {
                            // 已有未填写的打点时，先落下它（空文本），再开新的
                            if (pendingMs >= 0L) {
                                State.addMark(pendingMs, draft)
                                markCount = State.marks.size
                            }
                            pendingMs = SystemClock.elapsedRealtime() - startAt
                            draft = ""
                            tap(this@MainActivity, 18)
                        }
                        Spacer(Modifier.height(12.dp))
                        AppleButton("停止并保存", Color(0xFF3A3A3C), Color.White, 56) {
                            tap(this@MainActivity, 25)
                            // 未填写的打点先落下，不丢
                            if (pendingMs >= 0L) {
                                State.addMark(pendingMs, draft)
                                pendingMs = -1L
                                draft = ""
                                markCount = State.marks.size
                            }
                            // 先问名字，默认填时间戳（标准格式）
                            nameDraft = State.baseName.ifBlank { defaultBaseName() }
                            showNameDialog = true
                        }
                    }

                    Spacer(Modifier.height(24.dp))

                    // ── 打点输入条：不遮挡计时与波形，可在录音继续时从容填写 ──
                    if (pendingMs >= 0L) {
                        val focusRequester = remember { FocusRequester() }
                        LaunchedEffect(pendingMs) {
                            try { focusRequester.requestFocus() } catch (_: Exception) {}
                        }
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Surface)
                                .padding(horizontal = 14.dp, vertical = 12.dp)
                        ) {
                            Row(verticalAlignment = Alignment.Top) {
                                Text(
                                    fmt(pendingMs),
                                    fontSize = 13.sp,
                                    color = AccentBlue,
                                    fontWeight = FontWeight.Medium,
                                    modifier = Modifier.width(56.dp).padding(top = 14.dp)
                                )
                                OutlinedTextField(
                                    value = draft,
                                    onValueChange = { draft = it },
                                    placeholder = {
                                        Text("记下这一刻（可留空）", color = SubInk, fontSize = 15.sp)
                                    },
                                    // 多行：输入法弹起时也有足够高度，按钮不被顶到键盘后面
                                    minLines = 2,
                                    maxLines = 3,
                                    shape = RoundedCornerShape(10.dp),
                                    modifier = Modifier.weight(1f)
                                        .focusRequester(focusRequester),
                                    colors = OutlinedTextFieldDefaults.colors(
                                        focusedBorderColor = AccentBlue.copy(alpha = 0.4f),
                                        unfocusedBorderColor = Hairline,
                                        cursorColor = AccentBlue
                                    )
                                )
                            }
                            Spacer(Modifier.height(8.dp))
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                TextButton(onClick = {
                                    pendingMs = -1L
                                    draft = ""
                                }) { Text("取消", fontSize = 15.sp, color = SubInk) }
                                Spacer(Modifier.width(4.dp))
                                TextButton(onClick = {
                                    State.addMark(pendingMs, draft)
                                    markCount = State.marks.size
                                    pendingMs = -1L
                                    draft = ""
                                }) {
                                    Text("记录", fontSize = 15.sp,
                                        fontWeight = FontWeight.SemiBold, color = AccentBlue)
                                }
                            }
                        }
                        Spacer(Modifier.height(16.dp))
                    }

                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("打点 $markCount", fontSize = 13.sp, color = SubInk)
                        Text("  ·  ", fontSize = 13.sp, color = SubInk)
                        Text(
                            if (hasDir) "目录已授权" else "选择输出目录",
                            fontSize = 13.sp,
                            color = AccentBlue,
                            modifier = Modifier
                                .clip(RoundedCornerShape(8.dp))
                                .clickable { dirLauncher.launch(null) }
                                .padding(horizontal = 8.dp, vertical = 4.dp)
                        )
                    }

                    if (State.marks.isNotEmpty()) {
                        Spacer(Modifier.height(16.dp))
                        Column(
                            Modifier.fillMaxWidth()
                                .clip(RoundedCornerShape(14.dp))
                                .background(Surface)
                        ) {
                            State.marks.forEachIndexed { i, m ->
                                Row(
                                    Modifier.fillMaxWidth()
                                        .padding(horizontal = 16.dp, vertical = 12.dp),
                                    verticalAlignment = Alignment.Top
                                ) {
                                    Text(
                                        fmt(m.ms),
                                        fontSize = 13.sp,
                                        color = SubInk,
                                        modifier = Modifier.width(56.dp)
                                    )
                                    Text(
                                        m.text.ifBlank { "—" },
                                        fontSize = 15.sp,
                                        color = if (m.text.isBlank()) SubInk else Ink,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                                if (i < State.marks.size - 1)
                                    Box(
                                        Modifier.fillMaxWidth()
                                            .padding(start = 72.dp)
                                            .height(0.5.dp)
                                            .background(Hairline)
                                    )
                            }
                        }
                    }

                    if (resultText.isNotBlank()) {
                        Spacer(Modifier.height(16.dp))
                        Text(
                            resultText,
                            fontSize = 12.sp,
                            color = Color(0xFF34C759),
                            lineHeight = 17.sp,
                            modifier = Modifier.fillMaxWidth()
                        )
                    }

                    Spacer(Modifier.height(40.dp))
                }
            }
        }

        // ── 保存命名对话框 ──
        if (showNameDialog) {
            AlertDialog(
                onDismissRequest = { showNameDialog = false },
                shape = RoundedCornerShape(20.dp),
                containerColor = Surface,
                title = {
                    Text("保存为", fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold, color = Ink)
                },
                text = {
                    Column {
                        OutlinedTextField(
                            value = nameDraft,
                            onValueChange = { nameDraft = it },
                            singleLine = true,
                            shape = RoundedCornerShape(10.dp),
                            modifier = Modifier.fillMaxWidth(),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = AccentBlue.copy(alpha = 0.4f),
                                unfocusedBorderColor = Hairline,
                                cursorColor = AccentBlue
                            )
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "格式：日期_时分秒_场合_主题\n例：2026-10-19_182003_课堂_高数导数",
                            fontSize = 11.sp,
                            color = SubInk,
                            lineHeight = 16.sp
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        val n = nameDraft.ifBlank { defaultBaseName() }
                        showNameDialog = false
                        RecorderService.stop(this@MainActivity, n)
                        elapsed = 0
                        isRec = false
                    }) {
                        Text("保存", fontSize = 17.sp,
                            fontWeight = FontWeight.SemiBold, color = AccentBlue)
                    }
                },
                dismissButton = {
                    TextButton(onClick = {
                        // 不改名，直接用默认时间戳
                        showNameDialog = false
                        RecorderService.stop(this@MainActivity)
                        elapsed = 0
                        isRec = false
                    }) { Text("用默认名", fontSize = 16.sp, color = SubInk) }
                }
            )
        }

        // ── 浏览页 ──
        if (showBrowse) {
            BrowseSheet(
                onClose = { showBrowse = false },
                onRefresh = { }
            )
        }
    }

    private companion object {
        var startAt: Long = 0L
    }
}

/** 默认文件名：YYYY-MM-dd_HHmmss（场合_主题由用户手填在其后） */
fun defaultBaseName(): String =
    java.text.SimpleDateFormat("yyyy-MM-dd_HHmmss", Locale.getDefault())
        .format(java.util.Date())

/** Apple 风按钮：按下即缩（原则 1 Response） */
@Composable
fun AppleButton(
    text: String,
    bg: Color,
    fg: Color,
    height: Int,
    onClick: () -> Unit
) {
    val interaction = remember { MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val scale by animateFloatAsState(
        targetValue = if (pressed) 0.97f else 1f,
        animationSpec = spring(
            dampingRatio = Spring.DampingRatioNoBouncy,
            stiffness = Spring.StiffnessMediumLow
        ),
        label = "btnScale"
    )

    Box(
        Modifier
            .fillMaxWidth()
            .height(height.dp)
            .scale(scale)
            .clip(RoundedCornerShape(height.dp / 2))
            .background(bg)
            .clickable(
                interactionSource = interaction,
                indication = null,
                onClick = onClick
            ),
        contentAlignment = Alignment.Center
    ) {
        Text(text, fontSize = 19.sp, fontWeight = FontWeight.SemiBold, color = fg)
    }
}

/** 波形：真实电平，dB 刻度 + 渐变柱 */
@Composable
fun Waveform(recording: Boolean) {
    val levels = remember { mutableStateListOf<Float>() }
    LaunchedEffect(recording) {
        if (!recording) { levels.clear(); return@LaunchedEffect }
        while (true) {
            val amp = RecorderService.currentAmplitude()
            val v = if (amp <= 0) 0f else {
                ((20 * kotlin.math.log10(amp / 32767.0) + 60) / 60).toFloat().coerceIn(0f, 1f)
            }
            levels.add(v)
            if (levels.size > 96) levels.removeAt(0)
            delay(55)
        }
    }

    Canvas(Modifier.fillMaxWidth().height(80.dp)) {
        val mid = size.height / 2
        val barW = size.width / 96f
        val idle = Color(0xFFDDDDE0)
        val grad = Brush.verticalGradient(
            listOf(AccentBlue.copy(alpha = 0.55f), AccentBlue)
        )
        levels.forEachIndexed { i, v ->
            val h = (v * mid * 0.92f).coerceAtLeast(1.5f)
            val x = i * barW + barW / 2
            if (recording && v > 0.02f) {
                drawLine(grad, Offset(x, mid - h), Offset(x, mid + h),
                    barW * 0.55f, StrokeCap.Round)
            } else {
                drawLine(idle, Offset(x, mid - 1.5f), Offset(x, mid + 1.5f),
                    barW * 0.55f, StrokeCap.Round)
            }
        }
    }
}

fun fmt(ms: Long): String {
    val total = ms / 1000
    val h = total / 3600
    val m = (total % 3600) / 60
    val s = total % 60
    return if (h > 0) String.format(Locale.US, "%d:%02d:%02d", h, m, s)
           else String.format(Locale.US, "%02d:%02d", m, s)
}
