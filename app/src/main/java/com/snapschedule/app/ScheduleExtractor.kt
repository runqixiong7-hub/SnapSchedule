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
import java.time.format.TextStyle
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

    /** 构造“今天/明天/后天/本周/下周”精确映射表，彻底解决相对日期识别不稳定 */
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

    /** 本地确定性兜底：若模型仍返回了中文相对日期或 MM-DD，强制换算为 YYYY-MM-DD */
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
            val y = ymd.groupValues[1].toInt()
            val m = ymd.groupValues[2].toInt().coerceIn(1, 12)
            val d = ymd.groupValues[3].toInt().coerceIn(1, 31)
            return String.format(Locale.US, "%04d-%02d-%02d", y, m, d)
        }

        val md = Regex("(\\d{1,2})[-/.月](\\d{1,2})").find(s)
        if (md != null) {
            val m = md.groupValues[1].toInt().coerceIn(1, 12)
            val d = md.groupValues[2].toInt().coerceIn(1, 31)
            return String.format(Locale.US, "%04d-%02d-%02d", today.year, m, d)
        }

        return today.toString()
    }

    private fun cnCharToDow(ch: String): Int = when (ch) {
        "一" -> 1
        "二" -> 2
        "三" -> 3
        "四" -> 4
        "五" -> 5
        "六" -> 6
        else -> 7
    }

    private fun buildSchedulePrompt(today: LocalDate): String {
        val table = buildRelativeDateTable(today)
        return """
            你是高速精准的日程提取引擎。请严格参考以下真实日期对照表换算所有相对日期：
            $table
            提取截图中所有会议、约会、DDL、课程、出行或提醒事项。
            只输出纯 JSON 数组，不要包含任何解释或 Markdown 代码块，字段：
            - "title": string
            - "date": string (必须是 YYYY-MM-DD)
            - "start_time": string (24小时制 HH:MM，无则 "")
            - "end_time": string (24小时制 HH:MM，无则 "")
            - "location": string (地点/线上会议链接，无则 "")
            - "category": string (工作/会议/学习/生活/出行/其他)
            - "notes": string (补充备注，无则 "")
            无日程则返回 []。
        """.trimIndent()
    }

    private fun buildPickupPrompt(): String = """
        你是快递取件信息提取引擎。请从截图中提取所有快递/驿站/快递柜取件信息。
        只输出纯 JSON 数组，不要包含任何解释或 Markdown 代码块，字段：
        - "courier": string (派件快递公司，如 顺丰/中通/圆通/申通/韵达/极兔/京东/邮政，不确定则 "")
        - "pickup_code": string (完整取件码，如 12-3-4567)
        - "location": string (存放地点/驿站名/快递柜地址)
        - "notes": string (其他提示如超时时间/手机号尾号，无则 "")
        无取件信息则返回 []。
    """.trimIndent()

    fun extractSchedules(context: Context, uri: Uri): ScheduleExtractionResult {
        val provider = ConfigStore.getProvider(context)
        val apiKey = ConfigStore.getApiKey(context, provider)
        if (apiKey.isBlank()) {
            return ScheduleExtractionResult(emptyList(), "请先在右上角设置中填写 ${provider.displayName} 的 API Key")
        }
        val bytes = readFastJpeg(context, uri)
            ?: return ScheduleExtractionResult(emptyList(), "无法读取截图文件")

        return try {
            val t0 = System.currentTimeMillis()
            val today = LocalDate.now()
            val raw = callVisionApi(context, provider, apiKey, bytes, buildSchedulePrompt(today))
            val sec = String.format(Locale.US, "%.1f", (System.currentTimeMillis() - t0) / 1000.0)
            val arr = extractJsonArray(raw) ?: return ScheduleExtractionResult(emptyList(), "未识别到日程（${sec}s）", sec)
            val list = mutableListOf<ScheduleEvent>()
            val nowMs = System.currentTimeMillis()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                list.add(
                    ScheduleEvent(
                        title = obj.optString("title", "未命名日程").ifBlank { "未命名日程" },
                        date = normalizeDate(obj.optString("date", today.toString()), today),
                        startTime = normalizeTime(obj.optString("start_time", "")),
                        endTime = normalizeTime(obj.optString("end_time", "")),
                        location = obj.optString("location", ""),
                        category = obj.optString("category", "其他"),
                        notes = obj.optString("notes", ""),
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
        val bytes = readFastJpeg(context, uri)
            ?: return PickupExtractionResult(emptyList(), "无法读取截图文件")

        return try {
            val t0 = System.currentTimeMillis()
            val raw = callVisionApi(context, provider, apiKey, bytes, buildPickupPrompt())
            val sec = String.format(Locale.US, "%.1f", (System.currentTimeMillis() - t0) / 1000.0)
            val arr = extractJsonArray(raw) ?: return PickupExtractionResult(emptyList(), "未识别到快递信息（${sec}s）", sec)
            val list = mutableListOf<PickupNote>()
            val nowMs = System.currentTimeMillis()
            for (i in 0 until arr.length()) {
                val obj = arr.getJSONObject(i)
                val code = obj.optString("pickup_code", "").trim()
                val loc = obj.optString("location", "").trim()
                if (code.isBlank() && loc.isBlank()) continue
                list.add(
                    PickupNote(
                        courier = obj.optString("courier", "").ifBlank { "快递" },
                        pickupCode = code.ifBlank { "无取件码" },
                        location = loc.ifBlank { "未注明地点" },
                        notes = obj.optString("notes", ""),
                        screenshotUri = uri.toString(),
                        createdAtMillis = nowMs
                    )
                )
            }
            if (list.isEmpty()) {
                PickupExtractionResult(emptyList(), "未识别到快递信息（${sec}s）", sec)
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

    /** 采样解码 + 压缩到 960px / 70% JPEG，内存极低、上传极快 */
    private fun readFastJpeg(context: Context, uri: Uri): ByteArray? {
        return try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, bounds)
            }
            val maxSide = maxOf(bounds.outWidth, bounds.outHeight)
            var sample = 1
            while (maxSide / sample > 1280) {
                sample *= 2
            }
            val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
            val bmp = context.contentResolver.openInputStream(uri)?.use {
                BitmapFactory.decodeStream(it, null, decodeOpts)
            } ?: return null

            val targetMax = 960
            val curMax = maxOf(bmp.width, bmp.height)
            val finalBmp = if (curMax > targetMax) {
                val scale = targetMax.toFloat() / curMax
                Bitmap.createScaledBitmap(
                    bmp,
                    (bmp.width * scale).toInt(),
                    (bmp.height * scale).toInt(),
                    true
                )
            } else bmp

            ByteArrayOutputStream().use { out ->
                finalBmp.compress(Bitmap.CompressFormat.JPEG, 70, out)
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
                put("generationConfig", JSONObject().put("temperature", 0.05))
            }
            val body = httpPost(endpoint, payload.toString(), emptyMap())
            JSONObject(body).getJSONArray("candidates")
                .getJSONObject(0).getJSONObject("content")
                .getJSONArray("parts").getJSONObject(0).getString("text")
        } else {
            // OpenAI 兼容格式（智谱 GLM-4V-Flash / 通义千问 Qwen2.5-VL / 自定义）
            val endpoint = "$baseUrl/chat/completions"
            val payload = JSONObject().apply {
                put("model", model)
                put("temperature", 0.05)
                put("messages", JSONArray().apply {
                    put(JSONObject().apply {
                        put("role", "user")
                        put("content", JSONArray().apply {
                            put(JSONObject().apply {
                                put("type", "text")
                                put("text", prompt)
                            })
                            put(JSONObject().apply {
                                put("type", "image_url")
                                put("image_url", JSONObject().put("url", "data:image/jpeg;base64,$b64"))
                            })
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
            readTimeout = 20000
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
