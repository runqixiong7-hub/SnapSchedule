package com.snapschedule.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.util.Locale
import java.util.UUID

enum class ApiProvider(
    val id: String,
    val displayName: String,
    val defaultBaseUrl: String,
    val defaultModel: String
) {
    ZHIPU(
        id = "zhipu",
        displayName = "智谱 GLM-4V-Flash（国内直连/免费）",
        defaultBaseUrl = "https://open.bigmodel.cn/api/paas/v4",
        defaultModel = "glm-4v-flash"
    ),
    QWEN(
        id = "qwen",
        displayName = "通义千问 Qwen2.5-VL（国内直连）",
        defaultBaseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
        defaultModel = "qwen2.5-vl-7b-instruct"
    ),
    GEMINI(
        id = "gemini",
        displayName = "Gemini 3.5 Flash-Lite（需节点）",
        defaultBaseUrl = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-3.5-flash-lite"
    ),
    CUSTOM(
        id = "custom",
        displayName = "自定义 OpenAI 兼容接口",
        defaultBaseUrl = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini"
    );

    companion object {
        fun fromId(id: String?): ApiProvider =
            values().firstOrNull { it.id == id } ?: ZHIPU
    }
}

data class ScheduleEvent(
    val id: String = UUID.randomUUID().toString().take(8),
    val title: String,
    val date: String,
    val startTime: String = "",
    val endTime: String = "",
    val location: String = "",
    val category: String = "其他",
    val notes: String = "",
    val screenshotUri: String = "",
    val done: Boolean = false,
    val createdAtMillis: Long = System.currentTimeMillis()
) {
    fun normalizedKey(): String {
        val cleanTitle = title.lowercase(Locale.ROOT).replace(Regex("[\\s\\p{P}]"), "")
        return "$cleanTitle|$date|$startTime"
    }

    /** 计算该日程的起止时间戳（毫秒），用于冲突检测与甘特图 */
    fun timeWindowMillis(): Pair<Long, Long>? {
        val d = runCatching { LocalDate.parse(date) }.getOrNull() ?: return null
        val zone = ZoneId.systemDefault()
        val hasStart = Regex("^\\d{2}:\\d{2}$").matches(startTime)
        val hasEnd = Regex("^\\d{2}:\\d{2}$").matches(endTime)
        if (!hasStart) {
            return null // 无具体时间不参与小时级时间冲突判定
        }
        val st = runCatching { LocalTime.parse(startTime) }.getOrNull() ?: return null
        val et = if (hasEnd) {
            runCatching { LocalTime.parse(endTime) }.getOrNull()
        } else null
        val startMs = LocalDateTime.of(d, st).atZone(zone).toInstant().toEpochMilli()
        val endMs = if (et != null && et.isAfter(st)) {
            LocalDateTime.of(d, et).atZone(zone).toInstant().toEpochMilli()
        } else {
            startMs + 60L * 60L * 1000L // 未写结束时间默认按 1 小时计算
        }
        return startMs to endMs
    }

    /** 甘特图截止时间（毫秒） */
    fun deadlineMillis(): Long {
        val d = runCatching { LocalDate.parse(date) }.getOrNull() ?: LocalDate.now()
        val zone = ZoneId.systemDefault()
        val targetTime = when {
            Regex("^\\d{2}:\\d{2}$").matches(endTime) -> runCatching { LocalTime.parse(endTime) }.getOrNull()
            Regex("^\\d{2}:\\d{2}$").matches(startTime) -> runCatching { LocalTime.parse(startTime) }.getOrNull()
            else -> null
        } ?: LocalTime.of(23, 59, 59)
        return LocalDateTime.of(d, targetTime).atZone(zone).toInstant().toEpochMilli()
    }

    /** 以任务创建时间为起点、截止时间为终点的进度百分比（0.00 ~ 100.00） */
    fun progressPercent(nowMillis: Long): Double {
        if (done) return 100.0
        val start = createdAtMillis
        val end = deadlineMillis()
        if (end <= start) return 100.0
        val raw = (nowMillis - start).toDouble() / (end - start).toDouble() * 100.0
        return raw.coerceIn(0.0, 100.0)
    }

    fun progressLabel(nowMillis: Long): String =
        String.format(Locale.US, "%.2f%%", progressPercent(nowMillis))
}

data class PickupNote(
    val id: String = UUID.randomUUID().toString().take(8),
    val courier: String,     // 派件快递公司
    val pickupCode: String,  // 取件码
    val location: String,    // 存放地点
    val notes: String = "",
    val screenshotUri: String = "",
    val pickedUp: Boolean = false,
    val createdAtMillis: Long = System.currentTimeMillis()
) {
    fun normalizedKey(): String {
        val code = pickupCode.trim().uppercase(Locale.ROOT).replace(" ", "")
        val co = courier.trim().lowercase(Locale.ROOT)
        return "$co|$code"
    }
}

object ConflictDetector {
    /** 返回发生时间冲突的所有事件 ID -> 冲突对象标题列表 */
    fun findConflicts(events: List<ScheduleEvent>): Map<String, List<String>> {
        val active = events.filter { !it.done }
        val windows = active.mapNotNull { ev -> ev.timeWindowMillis()?.let { ev to it } }
        val result = mutableMapOf<String, MutableList<String>>()
        for (i in windows.indices) {
            val (evA, winA) = windows[i]
            for (j in i + 1 until windows.size) {
                val (evB, winB) = windows[j]
                if (winA.first < winB.second && winB.first < winA.second) {
                    result.getOrPut(evA.id) { mutableListOf() }.add(evB.title)
                    result.getOrPut(evB.id) { mutableListOf() }.add(evA.title)
                }
            }
        }
        return result
    }
}

object ConfigStore {
    private const val PREF_NAME = "snap_schedule_prefs"
    private const val KEY_PROVIDER = "api_provider"
    private const val KEY_API_KEY = "active_api_key"
    private const val KEY_LEGACY_GEMINI_KEY = "gemini_api_key"
    private const val KEY_BASE_URL = "custom_base_url"
    private const val KEY_MODEL = "custom_model"
    private const val KEY_SERVICE_ENABLED = "service_enabled"
    private const val KEY_LAST_NOTICE = "last_notice"

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)

    fun getProvider(context: Context): ApiProvider =
        ApiProvider.fromId(prefs(context).getString(KEY_PROVIDER, ApiProvider.ZHIPU.id))

    fun setProvider(context: Context, provider: ApiProvider) {
        prefs(context).edit().putString(KEY_PROVIDER, provider.id).apply()
    }

    fun getApiKey(context: Context, provider: ApiProvider = getProvider(context)): String {
        val p = prefs(context)
        val specific = p.getString("${KEY_API_KEY}_${provider.id}", "") ?: ""
        if (specific.isNotBlank()) return specific
        if (provider == ApiProvider.GEMINI) {
            return p.getString(KEY_LEGACY_GEMINI_KEY, "") ?: ""
        }
        return ""
    }

    fun setApiKey(context: Context, key: String, provider: ApiProvider = getProvider(context)) {
        val edit = prefs(context).edit().putString("${KEY_API_KEY}_${provider.id}", key.trim())
        if (provider == ApiProvider.GEMINI) {
            edit.putString(KEY_LEGACY_GEMINI_KEY, key.trim())
        }
        edit.apply()
    }

    fun getBaseUrl(context: Context, provider: ApiProvider = getProvider(context)): String {
        val saved = prefs(context).getString("${KEY_BASE_URL}_${provider.id}", "") ?: ""
        return saved.ifBlank { provider.defaultBaseUrl }
    }

    fun setBaseUrl(context: Context, url: String, provider: ApiProvider = getProvider(context)) {
        prefs(context).edit().putString("${KEY_BASE_URL}_${provider.id}", url.trim()).apply()
    }

    fun getModel(context: Context, provider: ApiProvider = getProvider(context)): String {
        val saved = prefs(context).getString("${KEY_MODEL}_${provider.id}", "") ?: ""
        return saved.ifBlank { provider.defaultModel }
    }

    fun setModel(context: Context, model: String, provider: ApiProvider = getProvider(context)) {
        prefs(context).edit().putString("${KEY_MODEL}_${provider.id}", model.trim()).apply()
    }

    fun isServiceEnabled(context: Context): Boolean =
        prefs(context).getBoolean(KEY_SERVICE_ENABLED, true)

    fun setLastNotice(context: Context, notice: String, isWarning: Boolean = false) {
        prefs(context).edit()
            .putString(KEY_LAST_NOTICE, notice)
            .putBoolean("last_notice_warn", isWarning)
            .apply()
    }

    fun getLastNotice(context: Context): Pair<String, Boolean> {
        val p = prefs(context)
        return (p.getString(KEY_LAST_NOTICE, "") ?: "") to p.getBoolean("last_notice_warn", false)
    }

    fun clearLastNotice(context: Context) {
        prefs(context).edit().remove(KEY_LAST_NOTICE).remove("last_notice_warn").apply()
    }
}

class ScheduleRepository(private val context: Context) {
    private val dbFile: File
        get() = File(context.filesDir, "schedules.json")

    fun loadAll(): List<ScheduleEvent> {
        if (!dbFile.exists()) return emptyList()
        return try {
            val arr = JSONArray(dbFile.readText())
            val list = mutableListOf<ScheduleEvent>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    ScheduleEvent(
                        id = obj.optString("id", UUID.randomUUID().toString().take(8)),
                        title = obj.optString("title", "未命名日程"),
                        date = obj.optString("date", LocalDate.now().toString()),
                        startTime = obj.optString("startTime", ""),
                        endTime = obj.optString("endTime", ""),
                        location = obj.optString("location", ""),
                        category = obj.optString("category", "其他"),
                        notes = obj.optString("notes", ""),
                        screenshotUri = obj.optString("screenshotUri", ""),
                        done = obj.optBoolean("done", false),
                        createdAtMillis = obj.optLong("createdAtMillis", System.currentTimeMillis())
                    )
                )
            }
            sortEvents(list)
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveAll(events: List<ScheduleEvent>) {
        val arr = JSONArray()
        events.forEach { ev ->
            arr.put(JSONObject().apply {
                put("id", ev.id)
                put("title", ev.title)
                put("date", ev.date)
                put("startTime", ev.startTime)
                put("endTime", ev.endTime)
                put("location", ev.location)
                put("category", ev.category)
                put("notes", ev.notes)
                put("screenshotUri", ev.screenshotUri)
                put("done", ev.done)
                put("createdAtMillis", ev.createdAtMillis)
            })
        }
        dbFile.writeText(arr.toString())
    }

    data class AddSummary(
        val allEvents: List<ScheduleEvent>,
        val addedCount: Int,
        val skippedDuplicates: Int,
        val conflictMessages: List<String>
    )

    fun addEventsSmart(candidates: List<ScheduleEvent>): AddSummary {
        val current = loadAll().toMutableList()
        val existingKeys = current.map { it.normalizedKey() }.toMutableSet()
        val added = mutableListOf<ScheduleEvent>()
        var skipped = 0

        for (ev in candidates) {
            val key = ev.normalizedKey()
            if (existingKeys.contains(key)) {
                skipped++
            } else {
                existingKeys.add(key)
                current.add(ev)
                added.add(ev)
            }
        }

        val sorted = sortEvents(current)
        if (added.isNotEmpty()) {
            saveAll(sorted)
        }

        val conflictMap = ConflictDetector.findConflicts(sorted)
        val conflictMsgs = added.mapNotNull { ev ->
            val hits = conflictMap[ev.id]
            if (!hits.isNullOrEmpty()) {
                "新建「${ev.title}」与「${hits.joinToString("、")}」时间冲突"
            } else null
        }

        return AddSummary(sorted, added.size, skipped, conflictMsgs)
    }

    fun toggleDone(eventId: String): List<ScheduleEvent> {
        val updated = sortEvents(loadAll().map {
            if (it.id == eventId) it.copy(done = !it.done) else it
        })
        saveAll(updated)
        return updated
    }

    fun deleteEvent(eventId: String): List<ScheduleEvent> {
        val updated = loadAll().filterNot { it.id == eventId }
        saveAll(updated)
        return updated
    }

    private fun sortEvents(list: List<ScheduleEvent>): List<ScheduleEvent> =
        list.sortedWith(
            compareBy<ScheduleEvent> { it.done }
                .thenBy { it.date.ifBlank { "9999-99-99" } }
                .thenBy { it.startTime.ifBlank { "23:59" } }
        )
}

class PickupRepository(private val context: Context) {
    private val dbFile: File
        get() = File(context.filesDir, "pickups.json")

    fun loadAll(): List<PickupNote> {
        if (!dbFile.exists()) return emptyList()
        return try {
            val arr = JSONArray(dbFile.readText())
            val list = mutableListOf<PickupNote>()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    PickupNote(
                        id = obj.optString("id", UUID.randomUUID().toString().take(8)),
                        courier = obj.optString("courier", "未知快递"),
                        pickupCode = obj.optString("pickupCode", ""),
                        location = obj.optString("location", "未指定地点"),
                        notes = obj.optString("notes", ""),
                        screenshotUri = obj.optString("screenshotUri", ""),
                        pickedUp = obj.optBoolean("pickedUp", false),
                        createdAtMillis = obj.optLong("createdAtMillis", System.currentTimeMillis())
                    )
                )
            }
            list.sortedWith(compareBy<PickupNote> { it.pickedUp }.thenByDescending { it.createdAtMillis })
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun saveAll(notes: List<PickupNote>) {
        val arr = JSONArray()
        notes.forEach { n ->
            arr.put(JSONObject().apply {
                put("id", n.id)
                put("courier", n.courier)
                put("pickupCode", n.pickupCode)
                put("location", n.location)
                put("notes", n.notes)
                put("screenshotUri", n.screenshotUri)
                put("pickedUp", n.pickedUp)
                put("createdAtMillis", n.createdAtMillis)
            })
        }
        dbFile.writeText(arr.toString())
    }

    fun addSmart(candidates: List<PickupNote>): Pair<List<PickupNote>, Pair<Int, Int>> {
        val current = loadAll().toMutableList()
        val keys = current.map { it.normalizedKey() }.toMutableSet()
        var added = 0
        var skipped = 0
        for (n in candidates) {
            val k = n.normalizedKey()
            if (n.pickupCode.isNotBlank() && keys.contains(k)) {
                skipped++
            } else {
                keys.add(k)
                current.add(n)
                added++
            }
        }
        val sorted = current.sortedWith(compareBy<PickupNote> { it.pickedUp }.thenByDescending { it.createdAtMillis })
        if (added > 0) saveAll(sorted)
        return sorted to (added to skipped)
    }

    fun togglePickedUp(id: String): List<PickupNote> {
        val updated = loadAll().map { if (it.id == id) it.copy(pickedUp = !it.pickedUp) else it }
            .sortedWith(compareBy<PickupNote> { it.pickedUp }.thenByDescending { it.createdAtMillis })
        saveAll(updated)
        return updated
    }

    fun deleteNote(id: String): List<PickupNote> {
        val updated = loadAll().filterNot { it.id == id }
        saveAll(updated)
        return updated
    }
}
