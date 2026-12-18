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
import java.time.DayOfWeek
import java.time.LocalDate
import java.util.Locale

data class ScheduleExtractionResult(
    val events: List<ScheduleEvent>,
    val message: String,
    val elapsedSec: String = ""
)

data class PickupExtractionResult(
    val notes: List<PickupNote>,
    val message: String,
    val elapsedSec: String = ""
)

object ScheduleExtractor {

    private fun buildRelativeDateTable(today: LocalDate): String {
        val sb = StringBuilder()
        val cnDays = mapOf(
            DayOfWeek.MONDAY to "周一",
            DayOfWeek.TUESDAY to "周二",
            DayOfWeek.WEDNESDAY to "周三",
            DayOfWeek.THURSDAY to "周四",
            DayOfWeek.FRIDAY to "周五",
            DayOfWeek.SATURDAY to "周六",
            DayOfWeek.SUNDAY to "周日"
        )
        sb.append("今天/今日=").append(today).append("(").append(cnDays[today.dayOfWeek]).append("), ")
        sb.append("明天/明日=").append(today.plusDays(1)).append("(").append(cnDays[today.plusDays(1).dayOfWeek]).append("), ")
        sb.append("后天=").append(today.plusDays(2)).append("(").append(cnDays[today.plusDays(2).dayOfWeek]).append("), ")
        sb.append("大后天=").append(today.plusDays(3)).append("(").append(cnDays[today.plusDays(3).dayOfWeek]).append(")\n")

        val monday = today.minusDays((today.dayOfWeek.value - 1).toLong())
        sb.append("本周: ")
        for (i in 0..6) {
            val d = monday.plusDays(i.toLong())
            sb.append(cnDays[d.dayOfWeek]).append("=").append(d).append(" ")
        }
        sb.append("\n下周: ")
        val nextMonday = monday.plusDays(7)
        for (i in 0..6) {
            val d = nextMonday.plusDays(i.toLong())
            sb.append("下").append(cnDays[d.dayOfWeek]).append("=").append(d).append(" ")
        }
        return sb.toString()
    }

    fun normalizeDate(raw: String, today: LocalDate = LocalDate.now()): String {
        val s = raw.trim()
        if (Regex("^\\d{4}-\\d{2}-\\d{2}$").matches(s)) return s
        when {
            s.contains("大后天") -> return today.plusDays(3).toString()
            s.contains("后天") -> return today.plusDays(2).toString()
            s.contains("明天") || s.contains("明日") -> return today.plusDays(1).toString()
            s.contains("今天") || s.contains("今日") -> return today.toString()
        }
        val nextWeekMatch = Regex("下(?:个)?(?:星期|周)([一二三四五六日天])").find(s)
        if (nextWeekMatch != null) {
            val targetDow = cnCharToDow(nextWeekMatch.groupValues[1])
            val monday = today.minusDays((today.dayOfWeek.value - 1).toLong()).plusDays(7)
            return monday.plusDays((targetDow - 1).toLong()).toString()
        }
        val thisWeekMatch = Regex("(?:本|这)?(?:星期|周)([一二三四五六日天])").find(s)
        if (thisWeekMatch != null) {
            val targetDow = cnCharToDow(thisWeekMatch.groupValues[1])
            val monday = today.minusDays((today.dayOfWeek.value - 1).toLong())
            val candidate = monday.plusDays((targetDow - 1).toLong())
            return if (candidate.isBefore(today)) candidate.plusDays(7).toString() else candidate.toString()
        }
        val ymd = Regex("(\\d{4})[-/.年](\\d{1,2})[-/.月](\\d{1,2})").find(s)
        if (ymd != null) {
            return String.format(
                Locale.US, "%04d-%02d-%02d",
                ymd.groupValues[1].toInt(),
                ymd.groupValues[2].toInt().coerceIn(1, 12),
                ymd.groupValues[3].toInt().coerceIn(1, 31)
            )
        }
        val md = Regex("(\\d{1,2})[-/.月](\\d{1,2})").find(s)
        if (md != null) {
            return String.format(
                Locale.US, "%04d-%02d-%02d",
                today.year,
                md.groupValues[1].toInt().coerceIn(1, 12),
                md.groupValues[2].toInt().coerceIn(1, 31)
            )
        }
        return today.toString()
    }

    private fun cnCharToDow(ch: String): Int = when (ch) {
        "一" -> 1; "二" -> 2; "三" -> 3; "四" -> 4; "五" -> 5; "六" -> 6; else -> 7
    }

    private fun buildSchedulePrompt(today: LocalDate): String {
        val table = buildRelativeDateTable(today)
        return """
            你是一个高精度手机全屏截图日程提取器。请先逐行阅读截图中的核心内容，**严格忽略**顶部状态栏时间/电量、聊天软件导航栏、广告弹窗、纯闲聊、表情包、歌名歌词、已发出的消息时间戳。
            相对日期必须严格按以下对照表换算：
            $table
            提取所有明确要办的日程、会议、约会、课程、DDL、出行、预约、考试或提醒。如果多个时间属于同一事件，请合并为一条（不要拆分重复）。
            只返回纯 JSON 数组（不要 Markdown 代码块或任何解释），每项字段：
            - "title": string（简洁动词+事项名，8~20字）
            - "date": string（YYYY-MM-DD）
            - "start_time": string（24小时制 HH:MM，无则 ""）
            - "end_time": string（24小时制 HH:MM，无则 ""）
            - "location": string（地点或线上会议平台，无则 ""）
            - "category": string（工作/会议/学习/生活/出行/其他）
            - "notes": string（关键备注，无则 ""）
            没有明确日程则返回 []。
        """.trimIndent()
    }

    private fun buildPickupPrompt(): String = """
        你是一个高精度快递取件码提取器。请**逐字核对数字和横杠**，忽略顶部状态栏、底部导航栏、广告和无关消息。
        只提取两项核心信息（**不要提取或猜测快递公司**）：
        - "pickup_code": string（完整取件码，原样保留横杠和字母数字，如 12-3-4567 或 A01-8892）
        - "location": string（驿站名称、丰巢/快递柜位置或详细存放地址）
        - "notes": string（可选：如货架号/超时提示，无则 ""）
        只返回纯 JSON 数组（不要 Markdown 代码块或解释）。若没有取件码则返回 []。
    """.trimIndent()

    fun extractSchedules(context: Context, uri: Uri): ScheduleExtractionResult {
        val provider = ConfigStore.getProvider(context)
        val apiKey = ConfigStore.getApiKey(context, provider)
        if (apiKey.isBlank()) {
            return ScheduleExtractionResult(emptyList(), "请先在右上角设置中填写 ${provider.displayName} 的 API Key")
        }
        val bytes = readCrispJpeg(context, uri)
            ?: return ScheduleExtractionResult(emptyList(), "无法读取截图文件")

        return try {
            val t0 = System.currentTimeMillis()
            val today = LocalDate.now()
            val raw = callVisionApi(context, provider, apiKey, bytes, buildSchedulePrompt(today))
            val sec = String.format(Locale.US, "%.1f", (System.currentTimeMillis() - t0) / 1000.0)
            val arr = extractJsonArray(raw)
                ?: return ScheduleExtractionResult(emptyList(), "未识别到日程（${sec}s）", sec)
            val list = mutableListOf<ScheduleEvent>()
            val nowMs = System.currentTimeMillis()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val title = obj.optString("title", "").trim()
                if (title.isBlank()) continue
                list.add(
                    ScheduleEvent(
                        title = title,
                        date = normalizeDate(obj.optString("date", today.toString()), today),
                        startTime = normalizeTime(obj.optString("start_time", "")),
                        endTime = normalizeTime(obj.optString("end_time", "")),
                        location = obj.optString("location", "").trim(),
                        category = obj.optString("category", "其他"),
                        notes = obj.optString("notes", "").trim(),
                        screenshotUri = uri.toString(),
                        createdAtMillis = nowMs
                    )
                )
            }
            if (list.isEmpty()) {
                ScheduleExtractionResult(emptyList(), "未识别到明确日程（${sec}s）", sec)
            } else {
                ScheduleExtractionResult(list, "提取 ${list.size} 条日程（${sec}s）", sec)
            }
        } catch (e: Exception) {
            ScheduleExtractionResult(emptyList(), "识别失败: ${e.message ?: "网络异常"}")
        }
    }

    fun extractPickups(context: Context, uri: Uri): PickupExtractionResult {
        val provider = ConfigStore.getProvider(context)
        val apiKey = ConfigStore.getApiKey(context, provider)
        if (apiKey.isBlank()) {
            return PickupExtractionResult(emptyList(), "请先在右上角设置中填写 ${provider.displayName} 的 API Key")
        }
        val bytes = readCrispJpeg(context, uri)
            ?: return PickupExtractionResult(emptyList(), "无法读取截图文件")

        return try {
            val t0 = System.currentTimeMillis()
            val raw = callVisionApi(context, provider, apiKey, bytes, buildPickupPrompt())
            val sec = String.format(Locale.US, "%.1f", (System.currentTimeMillis() - t0) / 1000.0)
            val arr = extractJsonArray(raw)
                ?: return PickupExtractionResult(emptyList(), "未识别到取件码（${sec}s）", sec)
            val list = mutableListOf<PickupNote>()
            val nowMs = System.currentTimeMillis()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val code = obj.optString("pickup_code", "").trim()
                val loc = obj.optString("location", "").trim()
                if (code.isBlank() && loc.isBlank()) continue
                list.add(
                    PickupNote(
                        pickupCode = code.ifBlank { "未识别取件码" },
                        location = loc.ifBlank { "未注明存放地点" },
                        notes = obj.optString("notes", "").trim(),
                        screenshotUri = uri.toString(),
                        createdAtMillis = nowMs
                    )
                )
            }
            if (list.isEmpty()) {
                PickupExtractionResult(emptyList(), "未识别到取件码（${sec}s）", sec)
            } else {
                PickupExtractionResult(list, "提取 ${list.size} 条快递便签（${sec}s）", sec)
            }
        } catch (e: Exception) {
            PickupExtractionResult(emptyList(), "识别失败: ${e.message ?: "网络异常"}")
        }
    }

    private fun normalizeTime(raw: String): String {
        val m = Regex("(\\d{1,2})[:：](\\d{2})").find(raw) ?: return ""
        val h = m.groupValues[1].toInt().coerceIn(0, 23)
        val min = m.groupValues[2].toInt().coerceIn(0, 59)
        return String.format(Locale.US, "%02d:%02d", h, min)
    }

    /**
     * 高清文字优先压缩：针对手机竖屏全屏截图（如 1080×2400），
     * 按**宽度**限制到 1080px（而不是把高度压成 960px 导致文字糊成一团），
     * 并用 JPEG 90% 保留锐利边缘。
     */
    private fun readCrispJpeg(context: Context, uri: Uri): ByteArray? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            val origW = bounds.outWidth
            var sample = 1
            while (origW / sample > 1440) {
                sample *= 2
            }
            val bmp = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply { inSampleSize = sample })
            } ?: return null

            val maxWidth = 1080
            val maxHeight = 2400
            val scaleW = maxWidth.toFloat() / bmp.width
            val scaleH = maxHeight.toFloat() / bmp.height
            val scale = minOf(1f, scaleW, scaleH)
            val finalBmp = if (scale < 1f) {
                Bitmap.createScaledBitmap(
                    bmp,
                    (bmp.width * scale).toInt().coerceAtLeast(1),
                    (bmp.height * scale).toInt().coerceAtLeast(1),
                    true
                )
            } else bmp

            ByteArrayOutputStream().use { out ->
                finalBmp.compress(Bitmap.CompressFormat.JPEG, 90, out)
                if (finalBmp !== bmp) finalBmp.recycle()
                bmp.recycle()
                out.toByteArray()
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun callVisionApi(
        context: Context,
        provider: ApiProvider,
        apiKey: String,
        jpegBytes: ByteArray,
        prompt: String
    ): String {
        val baseUrl = ConfigStore.getBaseUrl(context, provider).trimEnd('/')
        val model = ConfigStore.getModel(context, provider)
        val b64 = Base64.encodeToString(jpegBytes, Base64.NO_WRAP)

        return if (provider == ApiProvider.GEMINI) {
            val endpoint = "$baseUrl/models/$model:generateContent?key=$apiKey"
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
                put("generationConfig", JSONObject().put("temperature", 0.0))
            }
            val body = httpPost(endpoint, payload.toString(), emptyMap())
            JSONObject(body).getJSONArray("candidates")
                .getJSONObject(0).getJSONObject("content")
                .getJSONArray("parts").getJSONObject(0).getString("text")
        } else {
            val endpoint = "$baseUrl/chat/completions"
            val payload = JSONObject().apply {
                put("model", model)
                put("temperature", 0.0)
                put("messages", JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "user")
                        put("content", JSONArray().apply {
                            put(JSONObject().put("type", "text").put("text", prompt))
                            put(JSONObject().put("type", "image_url").put(
                                "image_url",
                                JSONObject().put("url", "data:image/jpeg;base64,$b64")
                            ))
                        })
                    })
                })
            }
            val body = httpPost(
                endpoint,
                payload.toString(),
                mapOf("Authorization" to "Bearer $apiKey")
            )
            JSONObject(body).getJSONArray("choices")
                .getJSONObject(0).getJSONObject("message").getString("content")
        }
    }

    private fun httpPost(endpoint: String, jsonBody: String, headers: Map<String, String>): String {
        val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8000
            readTimeout = 25000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
            headers.forEach { (k, v) -> setRequestProperty(k, v) }
        }
        try {
            conn.outputStream.use { it.write(jsonBody.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.readText() ?: ""
            if (code !in 200..299) {
                val detail = try {
                    JSONObject(body).optJSONObject("error")?.optString("message") ?: ""
                } catch (_: Exception) { "" }
                throw RuntimeException(if (detail.isNotBlank()) "HTTP $code: $detail" else "HTTP $code")
            }
            return body
        } finally {
            conn.disconnect()
        }
    }

    private fun extractJsonArray(raw: String): JSONArray? {
        val s = raw.indexOf('[')
        val e = raw.lastIndexOf(']')
        if (s == -1 || e <= s) return null
        return runCatching { JSONArray(raw.substring(s, e + 1)) }.getOrNull()
    }
}
