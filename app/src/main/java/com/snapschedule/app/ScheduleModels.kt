package com.snapschedule.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.time.LocalDate
import java.time.LocalDateTime
import java.util.UUID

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
    val createdAt: String = LocalDateTime.now().toString()
)

object ConfigStore {
    private const val PREF_NAME = "snap_schedule_prefs"
    private const val KEY_GEMINI_API = "gemini_api_key"
    private const val KEY_SERVICE_ENABLED = "service_enabled"

    fun getGeminiApiKey(context: Context): String {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getString(KEY_GEMINI_API, "") ?: ""
    }

    fun setGeminiApiKey(context: Context, key: String) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putString(KEY_GEMINI_API, key.trim()).apply()
    }

    fun isServiceEnabled(context: Context): Boolean {
        return context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .getBoolean(KEY_SERVICE_ENABLED, true)
    }

    fun setServiceEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF_NAME, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_SERVICE_ENABLED, enabled).apply()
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
                        createdAt = obj.optString("createdAt", "")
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
            val obj = JSONObject().apply {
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
                put("createdAt", ev.createdAt)
            }
            arr.put(obj)
        }
        dbFile.writeText(arr.toString(2))
    }

    fun addEvents(newEvents: List<ScheduleEvent>): List<ScheduleEvent> {
        val current = loadAll().toMutableList()
        current.addAll(newEvents)
        val sorted = sortEvents(current)
        saveAll(sorted)
        return sorted
    }

    fun toggleDone(eventId: String): List<ScheduleEvent> {
        val updated = loadAll().map {
            if (it.id == eventId) it.copy(done = !it.done) else it
        }
        val sorted = sortEvents(updated)
        saveAll(sorted)
        return sorted
    }

    fun deleteEvent(eventId: String): List<ScheduleEvent> {
        val updated = loadAll().filterNot { it.id == eventId }
        saveAll(updated)
        return updated
    }

    private fun sortEvents(list: List<ScheduleEvent>): List<ScheduleEvent> {
        return list.sortedWith(
            compareBy<ScheduleEvent> { it.done }
                .thenBy { it.date.ifBlank { "9999-99-99" } }
                .thenBy { it.startTime.ifBlank { "23:59" } }
        )
    }
}
