package com.snapschedule.app

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.CalendarContract
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class MainActivity : ComponentActivity() {

    private var refreshTrigger = mutableStateOf(0L)
    private var targetTab = mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleIntentExtras(intent)
        if (ConfigStore.isServiceEnabled(this)) {
            startMonitorService()
        }
        setContent {
            MaterialTheme(
                colorScheme = lightColorScheme(
                    primary = Color(0xFF4F46E5),
                    background = Color(0xFFF8FAFC),
                    surface = Color.White
                )
            ) {
                SnapScheduleApp(
                    refreshKey = refreshTrigger.value,
                    initialTab = targetTab.value,
                    onStartService = { startMonitorService() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        handleIntentExtras(intent)
        refreshTrigger.value = System.currentTimeMillis()
    }

    private fun handleIntentExtras(intent: Intent?) {
        intent?.getIntExtra("target_tab", -1)?.let {
            if (it in 0..2) targetTab.value = it
        }
    }

    private fun startMonitorService() {
        val intent = Intent(this, ScreenshotOverlayService::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            startForegroundService(intent)
        } else {
            startService(intent)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SnapScheduleApp(
    refreshKey: Long,
    initialTab: Int,
    onStartService: () -> Unit
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val scheduleRepo = remember { ScheduleRepository(context) }
    val pickupRepo = remember { PickupRepository(context) }

    var activeTab by remember { mutableStateOf(initialTab) } // 0=日程, 1=甘特图, 2=快递
    var events by remember { mutableStateOf(scheduleRepo.loadAll()) }
    var pickups by remember { mutableStateOf(pickupRepo.loadAll()) }
    var showSettings by remember { mutableStateOf(false) }
    var isExtracting by remember { mutableStateOf(false) }
    var noticeText by remember { mutableStateOf("") }
    var noticeIsWarn by remember { mutableStateOf(false) }
    var nowMillis by remember { mutableStateOf(System.currentTimeMillis()) }

    // 每 10 秒刷新一次甘特图百分比
    LaunchedEffect(Unit) {
        while (true) {
            delay(10_000)
            nowMillis = System.currentTimeMillis()
        }
    }

    LaunchedEffect(refreshKey) {
        events = scheduleRepo.loadAll()
        pickups = pickupRepo.loadAll()
        val (n, warn) = ConfigStore.getLastNotice(context)
        if (n.isNotBlank()) {
            noticeText = n
            noticeIsWarn = warn
        }
    }

    LaunchedEffect(initialTab) {
        activeTab = initialTab
    }

    val conflicts = remember(events) { ConflictDetector.findConflicts(events) }

    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            isExtracting = true
            scope.launch {
                if (activeTab == 2) {
                    val res = withContext(Dispatchers.IO) {
                        ScheduleExtractor.extractPickups(context, uri)
                    }
                    if (res.notes.isNotEmpty()) {
                        val (updated, counts) = pickupRepo.addSmart(res.notes)
                        pickups = updated
                        val msg = "新增 ${counts.first} 条快递便签" +
                            (if (counts.second > 0) "（跳过 ${counts.second} 条重复）" else "") +
                            (if (res.elapsedSec.isNotBlank()) " · ${res.elapsedSec}s" else "")
                        noticeText = msg
                        noticeIsWarn = false
                    } else {
                        noticeText = res.message
                        noticeIsWarn = true
                    }
                } else {
                    val res = withContext(Dispatchers.IO) {
                        ScheduleExtractor.extractSchedules(context, uri)
                    }
                    if (res.events.isNotEmpty()) {
                        val summary = scheduleRepo.addEventsSmart(res.events)
                        events = summary.allEvents
                        val msg = buildString {
                            append("新增 ${summary.addedCount} 条日程")
                            if (summary.skippedDuplicates > 0) append("（跳过 ${summary.skippedDuplicates} 条重复）")
                            if (res.elapsedSec.isNotBlank()) append(" · ${res.elapsedSec}s")
                            if (summary.conflictMessages.isNotEmpty()) {
                                append("\n⚠ ").append(summary.conflictMessages.joinToString("；"))
                            }
                        }
                        noticeText = msg
                        noticeIsWarn = summary.conflictMessages.isNotEmpty()
                    } else {
                        noticeText = res.message
                        noticeIsWarn = true
                    }
                }
                isExtracting = false
            }
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { onStartService() }

    val hasOverlay = Settings.canDrawOverlays(context)
    val mediaPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_IMAGES
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }
    val hasMedia = ContextCompat.checkSelfPermission(context, mediaPerm) ==
        PackageManager.PERMISSION_GRANTED
    val curProvider = ConfigStore.getProvider(context)

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("SnapSchedule v2", fontWeight = FontWeight.Bold)
                        Text(
                            if (hasOverlay && hasMedia) "● 监听中 · ${curProvider.defaultModel}" else "● 请先授权悬浮窗与相册权限",
                            style = MaterialTheme.typography.labelSmall,
                            color = if (hasOverlay && hasMedia) Color(0xFF059669) else Color(0xFFD97706)
                        )
                    }
                },
                actions = {
                    IconButton(onClick = { imagePicker.launch("image/*") }) {
                        Icon(Icons.Default.PhotoLibrary, contentDescription = "导入截图")
                    }
                    IconButton(onClick = { showSettings = true }) {
                        Icon(Icons.Default.Settings, contentDescription = "设置")
                    }
                }
            )
        },
        bottomBar = {
            NavigationBar {
                NavigationBarItem(
                    selected = activeTab == 0,
                    onClick = { activeTab = 0 },
                    icon = { Icon(Icons.Default.Event, contentDescription = "日程") },
                    label = { Text("日程") }
                )
                NavigationBarItem(
                    selected = activeTab == 1,
                    onClick = { activeTab = 1 },
                    icon = { Icon(Icons.Default.Timeline, contentDescription = "甘特图") },
                    label = { Text("甘特图") }
                )
                NavigationBarItem(
                    selected = activeTab == 2,
                    onClick = { activeTab = 2 },
                    icon = { Icon(Icons.Default.LocalShipping, contentDescription = "快递") },
                    label = { Text("快递") }
                )
            }
        },
        floatingActionButton = {
            FloatingActionButton(
                onClick = { imagePicker.launch("image/*") },
                containerColor = if (activeTab == 2) Color(0xFF0EA5E9) else Color(0xFF4F46E5),
                contentColor = Color.White
            ) {
                Icon(Icons.Default.Add, contentDescription = "选择截图识别")
            }
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .background(Color(0xFFF8FAFC))
        ) {
            if (!hasOverlay || !hasMedia) {
                Card(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 8.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFEEF2FF))
                ) {
                    Column(Modifier.padding(12.dp)) {
                        Text("开启截屏悬浮球权限", fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Spacer(Modifier.height(6.dp))
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            if (!hasOverlay) {
                                Button(onClick = {
                                    context.startActivity(
                                        Intent(
                                            Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                                            Uri.parse("package:${context.packageName}")
                                        )
                                    )
                                }) { Text("授权悬浮窗") }
                            }
                            if (!hasMedia) {
                                Button(onClick = {
                                    val perms = mutableListOf(mediaPerm)
                                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                                        perms.add(Manifest.permission.POST_NOTIFICATIONS)
                                    }
                                    permLauncher.launch(perms.toTypedArray())
                                }) { Text("授权相册") }
                            }
                        }
                    }
                }
            }

            if (isExtracting) {
                LinearProgressIndicator(modifier = Modifier.fillMaxWidth())
            }

            if (noticeText.isNotBlank()) {
                Surface(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 6.dp),
                    color = if (noticeIsWarn) Color(0xFFFEF2F2) else Color(0xFFECFDF5),
                    shape = RoundedCornerShape(10.dp),
                    border = BorderStroke(1.dp, if (noticeIsWarn) Color(0xFFFCA5A5) else Color(0xFF6EE7B7))
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = noticeText,
                            modifier = Modifier.weight(1f),
                            fontSize = 12.sp,
                            color = if (noticeIsWarn) Color(0xFFB91C1C) else Color(0xFF047857)
                        )
                        IconButton(
                            onClick = {
                                noticeText = ""
                                ConfigStore.clearLastNotice(context)
                            },
                            modifier = Modifier.size(24.dp)
                        ) {
                            Icon(Icons.Default.Close, contentDescription = "关闭", modifier = Modifier.size(16.dp))
                        }
                    }
                }
            }

            when (activeTab) {
                0 -> ScheduleListTab(
                    events = events,
                    conflicts = conflicts,
                    nowMillis = nowMillis,
                    onToggle = { events = scheduleRepo.toggleDone(it) },
                    onDelete = { events = scheduleRepo.deleteEvent(it) },
                    onExport = { insertIntoSystemCalendar(context, it) }
                )
                1 -> GanttTab(
                    events = events,
                    conflicts = conflicts,
                    nowMillis = nowMillis
                )
                2 -> PickupTab(
                    pickups = pickups,
                    onToggle = { pickups = pickupRepo.togglePickedUp(it) },
                    onDelete = { pickups = pickupRepo.deleteNote(it) },
                    onCopyCode = { code ->
                        val cm = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
                        cm.setPrimaryClip(ClipData.newPlainText("取件码", code))
                        Toast.makeText(context, "已复制取件码：$code", Toast.LENGTH_SHORT).show()
                    }
                )
            }
        }
    }

    if (showSettings) {
        SettingsDialog(
            context = context,
            onDismiss = { showSettings = false }
        )
    }
}

@Composable
fun ScheduleListTab(
    events: List<ScheduleEvent>,
    conflicts: Map<String, List<String>>,
    nowMillis: Long,
    onToggle: (String) -> Unit,
    onDelete: (String) -> Unit,
    onExport: (ScheduleEvent) -> Unit
) {
    if (events.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("暂无日程\n截屏后点击悬浮球「📅 日程」自动提取", color = Color(0xFF94A3B8))
        }
        return
    }
    LazyColumn(
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(events, key = { it.id }) { ev ->
            val conflictList = conflicts[ev.id]
            val hasConflict = !conflictList.isNullOrEmpty() && !ev.done
            val progress = ev.progressPercent(nowMillis)
            val progressText = ev.progressLabel(nowMillis)

            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(
                    containerColor = if (hasConflict) Color(0xFFFFF5F5) else Color.White
                ),
                border = if (hasConflict) BorderStroke(1.5.dp, Color(0xFFEF4444)) else null,
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Column(Modifier.padding(12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Checkbox(checked = ev.done, onCheckedChange = { onToggle(ev.id) })
                        Column(Modifier.weight(1f).padding(horizontal = 4.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    text = ev.title,
                                    fontWeight = FontWeight.SemiBold,
                                    textDecoration = if (ev.done) TextDecoration.LineThrough else null,
                                    color = when {
                                        ev.done -> Color(0xFF94A3B8)
                                        hasConflict -> Color(0xFFB91C1C)
                                        else -> Color(0xFF0F172A)
                                    },
                                    modifier = Modifier.weight(1f, fill = false)
                                )
                                if (hasConflict) {
                                    Spacer(Modifier.width(6.dp))
                                    Surface(
                                        color = Color(0xFFFEE2E2),
                                        shape = RoundedCornerShape(6.dp)
                                    ) {
                                        Text(
                                            "冲突",
                                            color = Color(0xFFDC2626),
                                            fontSize = 10.sp,
                                            fontWeight = FontWeight.Bold,
                                            modifier = Modifier.padding(horizontal = 5.dp, vertical = 2.dp)
                                        )
                                    }
                                }
                            }
                            val timeStr = buildString {
                                append(ev.date)
                                if (ev.startTime.isNotBlank()) {
                                    append(" ${ev.startTime}")
                                    if (ev.endTime.isNotBlank()) append("-${ev.endTime}")
                                }
                                if (ev.location.isNotBlank()) append(" · ${ev.location}")
                            }
                            Text(
                                timeStr,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (hasConflict) Color(0xFFDC2626) else Color(0xFF4F46E5)
                            )
                            if (hasConflict) {
                                Text(
                                    "与「${conflictList!!.joinToString("、")}」时间冲突",
                                    fontSize = 11.sp,
                                    color = Color(0xFFDC2626)
                                )
                            }
                        }
                        IconButton(onClick = { onExport(ev) }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Default.Event, contentDescription = "写入日历", tint = Color(0xFF4F46E5))
                        }
                        IconButton(onClick = { onDelete(ev.id) }, modifier = Modifier.size(36.dp)) {
                            Icon(Icons.Default.Delete, contentDescription = "删除", tint = Color(0xFFEF4444))
                        }
                    }

                    // 紧凑甘特时间进度条（保留两位小数）
                    Spacer(Modifier.height(6.dp))
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        LinearProgressIndicator(
                            progress = (progress / 100.0).toFloat(),
                            modifier = Modifier.weight(1f).height(6.dp).clip(RoundedCornerShape(3.dp)),
                            color = when {
                                ev.done -> Color(0xFF10B981)
                                hasConflict || progress >= 100.0 -> Color(0xFFEF4444)
                                else -> Color(0xFF4F46E5)
                            },
                            trackColor = Color(0xFFE2E8F0)
                        )
                        Spacer(Modifier.width(8.dp))
                        Text(
                            progressText,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace,
                            color = if (progress >= 100.0 && !ev.done) Color(0xFFDC2626) else Color(0xFF475569)
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun GanttTab(
    events: List<ScheduleEvent>,
    conflicts: Map<String, List<String>>,
    nowMillis: Long
) {
    if (events.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("创建日程后将在这里按时间进程展示百分比甘特图", color = Color(0xFF94A3B8))
        }
        return
    }
    LazyColumn(
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        items(events, key = { it.id }) { ev ->
            val pct = ev.progressPercent(nowMillis)
            val pctStr = ev.progressLabel(nowMillis)
            val hasConflict = !conflicts[ev.id].isNullOrEmpty() && !ev.done
            val statusColor = when {
                ev.done -> Color(0xFF10B981)
                hasConflict || pct >= 100.0 -> Color(0xFFEF4444)
                pct >= 75.0 -> Color(0xFFF59E0B)
                else -> Color(0xFF4F46E5)
            }
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = if (hasConflict) Color(0xFFFFF5F5) else Color.White),
                border = if (hasConflict) BorderStroke(1.5.dp, Color(0xFFEF4444)) else null
            ) {
                Column(Modifier.padding(14.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(ev.title, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
                        Text(
                            pctStr,
                            fontWeight = FontWeight.Bold,
                            fontFamily = FontFamily.Monospace,
                            color = statusColor,
                            fontSize = 15.sp
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(16.dp)
                            .clip(RoundedCornerShape(8.dp))
                            .background(Color(0xFFE2E8F0))
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxWidth((pct / 100.0).toFloat().coerceAtLeast(0.01f))
                                .fillMaxHeight()
                                .clip(RoundedCornerShape(8.dp))
                                .background(statusColor)
                        )
                    }
                    Spacer(Modifier.height(6.dp))
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                        Text("起点：创建时刻", fontSize = 11.sp, color = Color(0xFF64748B))
                        Text(
                            "截止：${ev.date} ${ev.endTime.ifBlank { ev.startTime.ifBlank { "23:59" } }}",
                            fontSize = 11.sp,
                            color = Color(0xFF64748B)
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun PickupTab(
    pickups: List<PickupNote>,
    onToggle: (String) -> Unit,
    onDelete: (String) -> Unit,
    onCopyCode: (String) -> Unit
) {
    if (pickups.isEmpty()) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text("暂无快递便签\n截屏取件码后点击悬浮球「📦 快递」记录", color = Color(0xFF94A3B8))
        }
        return
    }
    LazyColumn(
        contentPadding = PaddingValues(14.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        items(pickups, key = { it.id }) { item ->
            Card(
                shape = RoundedCornerShape(14.dp),
                colors = CardDefaults.cardColors(containerColor = Color.White),
                elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth().padding(12.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Checkbox(checked = item.pickedUp, onCheckedChange = { onToggle(item.id) })
                    Column(Modifier.weight(1f).padding(horizontal = 6.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Surface(color = Color(0xFFE0F2FE), shape = RoundedCornerShape(6.dp)) {
                                Text(
                                    item.courier,
                                    color = Color(0xFF0369A1),
                                    fontSize = 11.sp,
                                    fontWeight = FontWeight.SemiBold,
                                    modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp)
                                )
                            }
                            Spacer(Modifier.width(8.dp))
                            Text(
                                item.pickupCode,
                                fontSize = 18.sp,
                                fontWeight = FontWeight.Bold,
                                fontFamily = FontFamily.Monospace,
                                textDecoration = if (item.pickedUp) TextDecoration.LineThrough else null,
                                color = if (item.pickedUp) Color(0xFF94A3B8) else Color(0xFF0F172A),
                                modifier = Modifier.clickable { onCopyCode(item.pickupCode) }
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text("📍 ${item.location}", fontSize = 13.sp, color = Color(0xFF334155))
                        if (item.notes.isNotBlank()) {
                            Text(item.notes, fontSize = 11.sp, color = Color(0xFF64748B))
                        }
                    }
                    IconButton(onClick = { onCopyCode(item.pickupCode) }, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Default.ContentCopy, contentDescription = "复制取件码", tint = Color(0xFF0EA5E9))
                    }
                    IconButton(onClick = { onDelete(item.id) }, modifier = Modifier.size(34.dp)) {
                        Icon(Icons.Default.Delete, contentDescription = "删除", tint = Color(0xFFEF4444))
                    }
                }
            }
        }
    }
}

@Composable
fun SettingsDialog(context: Context, onDismiss: () -> Unit) {
    var selectedProvider by remember { mutableStateOf(ConfigStore.getProvider(context)) }
    var apiKey by remember(selectedProvider) { mutableStateOf(ConfigStore.getApiKey(context, selectedProvider)) }
    var baseUrl by remember(selectedProvider) { mutableStateOf(ConfigStore.getBaseUrl(context, selectedProvider)) }
    var model by remember(selectedProvider) { mutableStateOf(ConfigStore.getModel(context, selectedProvider)) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("识别引擎设置（推荐国内直连）") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text("选择服务商：", style = MaterialTheme.typography.labelMedium)
                ApiProvider.values().forEach { p ->
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(8.dp))
                            .background(if (selectedProvider == p) Color(0xFFEEF2FF) else Color.Transparent)
                            .clickable { selectedProvider = p }
                            .padding(horizontal = 6.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        RadioButton(selected = selectedProvider == p, onClick = { selectedProvider = p })
                        Text(p.displayName, fontSize = 12.sp)
                    }
                }
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("API Key") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                OutlinedTextField(
                    value = model,
                    onValueChange = { model = it },
                    label = { Text("模型名（可修改）") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth()
                )
                if (selectedProvider == ApiProvider.CUSTOM) {
                    OutlinedTextField(
                        value = baseUrl,
                        onValueChange = { baseUrl = it },
                        label = { Text("Base URL") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth()
                    )
                }
            }
        },
        confirmButton = {
            Button(onClick = {
                ConfigStore.setProvider(context, selectedProvider)
                ConfigStore.setApiKey(context, apiKey, selectedProvider)
                ConfigStore.setModel(context, model, selectedProvider)
                ConfigStore.setBaseUrl(context, baseUrl, selectedProvider)
                onDismiss()
                Toast.makeText(context, "已切换为 ${selectedProvider.displayName}", Toast.LENGTH_SHORT).show()
            }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

fun insertIntoSystemCalendar(context: Context, ev: ScheduleEvent) {
    val startMillis = ev.timeWindowMillis()?.first ?: runCatching {
        LocalDate.parse(ev.date).atTime(9, 0).atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    }.getOrDefault(System.currentTimeMillis())
    val intent = Intent(Intent.ACTION_INSERT).apply {
        data = CalendarContract.Events.CONTENT_URI
        putExtra(CalendarContract.Events.TITLE, ev.title)
        putExtra(CalendarContract.Events.EVENT_LOCATION, ev.location)
        putExtra(CalendarContract.Events.DESCRIPTION, ev.notes)
        putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMillis)
    }
    context.startActivity(intent)
}
