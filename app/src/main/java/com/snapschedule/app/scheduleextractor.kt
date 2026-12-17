package com.snapschedule.app

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.format.TextStyle
import java.util.Locale

data class ExtractionResult(
    val events: List<ScheduleEvent>,
    val message: String
)

object ScheduleExtractor {

    private const val MODEL_ID = "gemini-3.5-flash-lite"

    fun extractFromUri(context: Context, uri: Uri): ExtractionResult {
        val apiKey = ConfigStore.getGeminiApiKey(context)
        if (apiKey.isBlank()) {
            return ExtractionResult(
                emptyList(),
                "未配置 Gemini API Key，请先在右上角设置中填写"
            )
        }

        val bytes = readCompressedJpeg(context, uri)
            ?: return ExtractionResult(emptyList(), "无法读取截图文件")

        return try {
            val startMs = System.currentTimeMillis()
            val events = callGeminiVision(bytes, apiKey, uri.toString())
            val elapsedSec = String.format(Locale.US, "%.1f", (System.currentTimeMillis() - startMs) / 1000.0)
            if (events.isEmpty()) {
                ExtractionResult(emptyList(), "截图中未识别到明确的日程信息（${elapsedSec}s）")
            } else {
                ExtractionResult(events, "成功提取 ${events.size} 条日程（${elapsedSec}s）")
            }
        } catch (e: Exception) {
            ExtractionResult(emptyList(), "识别失败: ${e.message ?: "网络或接口异常"}")
        }
    }

    private fun readCompressedJpeg(context: Context, uri: Uri): ByteArray? {
        return try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val bmp = BitmapFactory.decodeStream(input) ?: return null
                val maxDim = 1024
                val scale = minOf(1f, maxDim.toFloat() / maxOf(bmp.width, bmp.height))
                val scaled = if (scale < 1f) {
                    Bitmap.createScaledBitmap(
                        bmp,
                        (bmp.width * scale).toInt(),
                        (bmp.height * scale).toInt(),
                        true
                    )
                } else {
                    bmp
                }
                ByteArrayOutputStream().use { out ->
                    scaled.compress(Bitmap.CompressFormat.JPEG, 75, out)
                    out.toByteArray()
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun callGeminiVision(
        jpegBytes: ByteArray,
        apiKey: String,
        screenshotUri: String
    ): List<ScheduleEvent> {
        val today = LocalDate.now()
        val weekday = today.dayOfWeek.getDisplayName(TextStyle.FULL, Locale.CHINA)
        val prompt = """
            你是一个精准的手机截图日程提取助手。今天是 $today（$weekday）。
            请提取截图中所有的会议、约会、待办截止时间、课程、出行或提醒事项，将相对日期换算为 YYYY-MM-DD。
            只返回纯 JSON 数组，不要包含 Markdown 代码块，每个元素字段：
            - "title": string
            - "date": string (YYYY-MM-DD)
            - "start_time": string (HH:MM 或 "")
            - "end_time": string (HH:MM 或 "")
            - "location": string (地点或会议链接，无则 "")
            - "category": string (工作/会议/学习/生活/出行/其他)
            - "notes": string (补充备注，无则 "")
            若无日程则返回 []。
        """.trimIndent()

        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)
        val payload = JSONObject().apply {
            put("contents", JSONArray().apply {
                put(JSONObject().apply {
                    put("parts", JSONArray().apply {
                        put(JSONObject().put("text", prompt))
                        put(JSONObject().put("inline_data", JSONObject().apply {
                            put("mime_type", "image/jpeg")
                            put("data", b64)
                        }))
                    })
                })
            })
            put("generationConfig", JSONObject().put("temperature", 0.1))
        }

        val endpoint =
            "https://generativelanguage.googleapis.com/v1beta/models/$MODEL_ID:generateContent?key=$apiKey"
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 15000
            readTimeout = 30000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }

        conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }

        val code = conn.responseCode
        val stream = if (code in 200..299) conn.inputStream else conn.errorStream
        val body = stream?.bufferedReader()?.readText() ?: ""
        if (code !in 200..299) {
            val detail = try {
                JSONObject(body).optJSONObject("error")?.optString("message") ?: ""
            } catch (_: Exception) {
                ""
            }
            val msg = if (detail.isNotBlank()) "HTTP $code: $detail" else "HTTP $code"
            throw RuntimeException(msg)
        }

        val root = JSONObject(body)
        val rawText = root.getJSONArray("candidates")
            .getJSONObject(0)
            .getJSONObject("content")
            .getJSONArray("parts")
            .getJSONObject(0)
            .getString("text")
            .trim()

        val startIdx = rawText.indexOf('[')
        val endIdx = rawText.lastIndexOf(']')
        if (startIdx == -1 || endIdx <= startIdx) return emptyList()

        val arr = JSONArray(rawText.substring(startIdx, endIdx + 1))
        val results = mutableListOf<ScheduleEvent>()
        for (i in 0 until arr.length()) {
            val obj = arr.getJSONObject(i)
            results.add(
                ScheduleEvent(
                    title = obj.optString("title", "未命名日程").ifBlank { "未命名日程" },
                    date = obj.optString("date", today.toString()).ifBlank { today.toString() },
                    startTime = obj.optString("start_time", ""),
                    endTime = obj.optString("end_time", ""),
                    location = obj.optString("location", ""),
                    category = obj.optString("category", "其他"),
                    notes = obj.optString("notes", ""),
                    screenshotUri = screenshotUri
                )
            )
        }
        return results
    }
}