package com.snapschedule.app

import android.Manifest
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
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Event
import androidx.compose.material.icons.filled.PhotoLibrary
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId

class MainActivity : ComponentActivity() {

    private var refreshTrigger = mutableStateOf(0)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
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
                SnapScheduleScreen(
                    refreshKey = refreshTrigger.value,
                    onStartService = { startMonitorService() }
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        refreshTrigger.value++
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
fun SnapScheduleScreen(refreshKey: Int, onStartService: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val repo = remember { ScheduleRepository(context) }

    var events by remember { mutableStateOf(repo.loadAll()) }
    var filterTab by remember { mutableStateOf("all") }
    var showSettings by remember { mutableStateOf(false) }
    var isExtracting by remember { mutableStateOf(false) }

    LaunchedEffect(refreshKey) {
        events = repo.loadAll()
    }

    val imagePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.GetContent()
    ) { uri: Uri? ->
        if (uri != null) {
            isExtracting = true
            scope.launch {
                val res = withContext(Dispatchers.IO) {
                    ScheduleExtractor.extractFromUri(context, uri)
                }
                if (res.events.isNotEmpty()) {
                    events = repo.addEvents(res.events)
                }
                isExtracting = false
                Toast.makeText(context, res.message, Toast.LENGTH_SHORT).show()
            }
        }
    }

    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) {
        onStartService()
    }

    val hasOverlay = Settings.canDrawOverlays(context)
    val mediaPerm = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
        Manifest.permission.READ_MEDIA_IMAGES
    } else {
        Manifest.permission.READ_EXTERNAL_STORAGE
    }
    val hasMedia = ContextCompat.checkSelfPermission(context, mediaPerm) ==
        PackageManager.PERMISSION_GRANTED

    val todayStr = LocalDate.now().toString()
    val filtered = remember(events, filterTab) {
        events.filter {
            when (filterTab) {
                "today" -> it.date == todayStr && !it.done
                "upcoming" -> it.date >= todayStr && !it.done
                "done" -> it.done
                else -> true
            }
        }
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text("SnapSchedule", fontWeight = FontWeight.Bold)
                        Text(
                            if (hasOverlay && hasMedia) "● 后台监听截图中" else "● 请先授权悬浮窗与相册权限",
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
        floatingActionButton = {
            FloatingActionButton(
                onClick = { imagePicker.launch("image/*") },
                containerColor = Color(0xFF4F46E5),
                contentColor = Color.White
            ) {
                Icon(Icons.Default.Add, contentDescription = "选择截图提取")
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
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    colors = CardDefaults.cardColors(containerColor = Color(0xFFEEF2FF))
                ) {
                    Column(Modifier.padding(14.dp)) {
                        Text("开启截屏悬浮球权限", fontWeight = FontWeight.SemiBold)
                        Spacer(Modifier.height(4.dp))
                        Text(
                            "需要「悬浮窗」和「读取相册」权限，才能在截屏后自动弹出图标。",
                            style = MaterialTheme.typography.bodySmall
                        )
                        Spacer(Modifier.height(8.dp))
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

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                listOf("all" to "全部", "today" to "今天", "upcoming" to "待办", "done" to "已完成")
                    .forEach { (key, label) ->
                        FilterChip(
                            selected = filterTab == key,
                            onClick = { filterTab = key },
                            label = { Text(label) }
                        )
                    }
            }

            if (filtered.isEmpty()) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text(
                        "暂无日程\n截屏后点击悬浮图标，或点右下角 + 导入截图",
                        color = Color(0xFF94A3B8)
                    )
                }
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(16.dp),
                    verticalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    items(filtered, key = { it.id }) { ev ->
                        ScheduleCard(
                            event = ev,
                            onToggle = { events = repo.toggleDone(ev.id) },
                            onDelete = { events = repo.deleteEvent(ev.id) },
                            onExportCalendar = { insertIntoSystemCalendar(context, ev) }
                        )
                    }
                }
            }
        }
    }

    if (showSettings) {
        SettingsDialog(
            initialKey = ConfigStore.getGeminiApiKey(context),
            onDismiss = { showSettings = false },
            onSave = { newKey ->
                ConfigStore.setGeminiApiKey(context, newKey)
                showSettings = false
                Toast.makeText(context, "设置已保存", Toast.LENGTH_SHORT).show()
            }
        )
    }
}

@Composable
fun ScheduleCard(
    event: ScheduleEvent,
    onToggle: () -> Unit,
    onDelete: () -> Unit,
    onExportCalendar: () -> Unit
) {
    Card(
        shape = RoundedCornerShape(14.dp),
        colors = CardDefaults.cardColors(containerColor = Color.White),
        elevation = CardDefaults.cardElevation(defaultElevation = 1.dp)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clickable { onToggle() }
                .padding(12.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Checkbox(checked = event.done, onCheckedChange = { onToggle() })
            Column(modifier = Modifier.weight(1f).padding(horizontal = 6.dp)) {
                Text(
                    text = event.title,
                    fontWeight = FontWeight.SemiBold,
                    textDecoration = if (event.done) TextDecoration.LineThrough else null,
                    color = if (event.done) Color(0xFF94A3B8) else Color(0xFF0F172A)
                )
                val timeStr = buildString {
                    append(event.date)
                    if (event.startTime.isNotBlank()) {
                        append("  ${event.startTime}")
                        if (event.endTime.isNotBlank()) append("-${event.endTime}")
                    }
                    if (event.location.isNotBlank()) append(" · ${event.location}")
                }
                Text(timeStr, style = MaterialTheme.typography.bodySmall, color = Color(0xFF4F46E5))
                if (event.notes.isNotBlank()) {
                    Text(event.notes, style = MaterialTheme.typography.bodySmall, color = Color(0xFF64748B))
                }
            }
            IconButton(onClick = onExportCalendar) {
                Icon(Icons.Default.Event, contentDescription = "写入系统日历", tint = Color(0xFF4F46E5))
            }
            IconButton(onClick = onDelete) {
                Icon(Icons.Default.Delete, contentDescription = "删除", tint = Color(0xFFEF4444))
            }
        }
    }
}

@Composable
fun SettingsDialog(initialKey: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var apiKey by remember { mutableStateOf(initialKey) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("识别引擎设置") },
        text = {
            Column {
                Text("填写 Gemini API Key 以开启截图自动识别：", style = MaterialTheme.typography.bodySmall)
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(
                    value = apiKey,
                    onValueChange = { apiKey = it },
                    label = { Text("Gemini API Key") },
                    singleLine = true
                )
            }
        },
        confirmButton = {
            Button(onClick = { onSave(apiKey) }) { Text("保存") }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text("取消") }
        }
    )
}

fun insertIntoSystemCalendar(context: android.content.Context, ev: ScheduleEvent) {
    val startMillis = try {
        val d = LocalDate.parse(ev.date)
        val t = if (ev.startTime.matches(Regex("^\\d{2}:\\d{2}$"))) {
            ev.startTime.split(":").let { it[0].toInt() to it[1].toInt() }
        } else 9 to 0
        LocalDateTime.of(d.year, d.monthValue, d.dayOfMonth, t.first, t.second)
            .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
    } catch (_: Exception) {
        System.currentTimeMillis()
    }
    val intent = Intent(Intent.ACTION_INSERT).apply {
        data = CalendarContract.Events.CONTENT_URI
        putExtra(CalendarContract.Events.TITLE, ev.title)
        putExtra(CalendarContract.Events.EVENT_LOCATION, ev.location)
        putExtra(CalendarContract.Events.DESCRIPTION, ev.notes)
        putExtra(CalendarContract.EXTRA_EVENT_BEGIN_TIME, startMillis)
    }
    context.startActivity(intent)
}
