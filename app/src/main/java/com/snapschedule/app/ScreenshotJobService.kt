package com.snapschedule.app

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore

/**
 * 系统级零驻留截图触发器（Android JobScheduler ContentUri）
 * 即使 App 已被划掉后台清理，截图写入相册时仍由系统直接唤醒弹出悬浮球！
 */
object ScreenshotJobScheduler {
    private const val JOB_ID = 7001

    fun schedule(context: Context) {
        val js = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
        val component = ComponentName(context, ScreenshotJobService::class.java)
        val builder = JobInfo.Builder(JOB_ID, component)
            .addTriggerContentUri(
                JobInfo.TriggerContentUri(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    JobInfo.TriggerContentUri.FLAG_NOTIFY_FOR_DESCENDANTS
                )
            )
            .setTriggerContentUpdateDelay(200)
            .setTriggerContentMaxDelay(600)
        js.schedule(builder.build())
    }
}

class ScreenshotJobService : JobService() {
    private val handler = Handler(Looper.getMainLooper())

    override fun onStartJob(params: JobParameters?): Boolean {
        val triggerUri = findLatestScreenshotUri(this, params?.triggeredContentUris)
        if (triggerUri != null) {
            val svcIntent = Intent(this, ScreenshotOverlayService::class.java).apply {
                action = ScreenshotOverlayService.ACTION_SHOW_BUBBLE
                putExtra(ScreenshotOverlayService.EXTRA_SCREENSHOT_URI, triggerUri.toString())
            }
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    startForegroundService(svcIntent)
                } else {
                    startService(svcIntent)
                }
            } catch (_: Exception) {
            }
        }
        // 立即重新注册下一次监听（JobScheduler ContentUri 为一次性触发）
        handler.postDelayed({
            ScreenshotJobScheduler.schedule(this)
            jobFinished(params, false)
        }, 100)
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        ScreenshotJobScheduler.schedule(this)
        return true
    }
}

class BootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action == Intent.ACTION_BOOT_COMPLETED) {
            ScreenshotJobScheduler.schedule(context)
            if (ConfigStore.isServiceEnabled(context)) {
                val svcIntent = Intent(context, ScreenshotOverlayService::class.java)
                try {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        context.startForegroundService(svcIntent)
                    } else {
                        context.startService(svcIntent)
                    }
                } catch (_: Exception) {
                }
            }
        }
    }
}

/** 统一查询并去重最新系统截图 Uri */
fun findLatestScreenshotUri(context: Context, hintedUris: Array<Uri>? = null): Uri? {
    val projection = arrayOf(
        MediaStore.Images.Media._ID,
        MediaStore.Images.Media.DISPLAY_NAME,
        MediaStore.Images.Media.RELATIVE_PATH,
        MediaStore.Images.Media.DATE_MODIFIED,
        MediaStore.Images.Media.DATE_ADDED
    )
    val sortOrder = "${MediaStore.Images.Media.DATE_MODIFIED} DESC, ${MediaStore.Images.Media._ID} DESC"
    return try {
        context.contentResolver.query(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            projection,
            null,
            null,
            sortOrder
        )?.use { cursor ->
            if (!cursor.moveToFirst()) return null
            val id = cursor.getLong(0)
            if (id == ConfigStore.getLastHandledMediaId(context)) return null

            val name = cursor.getString(1) ?: ""
            val relPath = cursor.getString(2) ?: ""
            val dateMod = cursor.getLong(3)
            val dateAdd = cursor.getLong(4)
            val latestTs = maxOf(dateMod, dateAdd)
            val nowSec = System.currentTimeMillis() / 1000

            val isRecent = (nowSec - latestTs) in -3..30
            val lower = "$name $relPath".lowercase()
            val isScreenshot = lower.contains("screenshot") ||
                lower.contains("screen_shot") ||
                lower.contains("截屏") ||
                lower.contains("screenshots")

            if (isRecent && isScreenshot) {
                ConfigStore.setLastHandledMediaId(context, id)
                Uri.withAppendedPath(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, id.toString())
            } else {
                null
            }
        }
    } catch (_: Exception) {
        null
    }
}
