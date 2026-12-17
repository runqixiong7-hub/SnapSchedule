package com.snapschedule.app

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.database.ContentObserver
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.provider.MediaStore
import android.provider.Settings
import android.util.TypedValue
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class ScreenshotOverlayService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var windowManager: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var observer: ContentObserver? = null
    private var lastHandledUri: String? = null
    private var floatingView: View? = null
    private var autoHideRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        startForegroundCompat()
        registerScreenshotObserver()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        observer?.let { contentResolver.unregisterContentObserver(it) }
        removeFloatingBubble()
        scope.cancel()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val channelId = "snapschedule_monitor"
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val ch = NotificationChannel(
                channelId,
                "截图日程监听",
                NotificationManager.IMPORTANCE_LOW
            )
            nm.createNotificationChannel(ch)
        }
        val pi = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE
        )
        val notif = Notification.Builder(this, channelId)
            .setContentTitle("SnapSchedule 正在监听截图")
            .setContentText("截屏后点击悬浮图标即可自动提取日程")
            .setSmallIcon(android.R.drawable.ic_menu_today)
            .setContentIntent(pi)
            .build()
        startForeground(1001, notif)
    }

    private fun registerScreenshotObserver() {
        observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                checkLatestScreenshot()
            }
        }
        contentResolver.registerContentObserver(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            true,
            observer!!
        )
    }

    private fun checkLatestScreenshot() {
        val projection = arrayOf(
            MediaStore.Images.Media._ID,
            MediaStore.Images.Media.DISPLAY_NAME,
            MediaStore.Images.Media.RELATIVE_PATH,
            MediaStore.Images.Media.DATE_ADDED
        )
        val sortOrder = "${MediaStore.Images.Media.DATE_ADDED} DESC"
        try {
            contentResolver.query(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                projection,
                null,
                null,
                sortOrder
            )?.use { cursor ->
                if (!cursor.moveToFirst()) return
                val id = cursor.getLong(0)
                val name = cursor.getString(1) ?: ""
                val relPath = cursor.getString(2) ?: ""
                val dateAdded = cursor.getLong(3)
                val nowSec = System.currentTimeMillis() / 1000

                val isRecent = (nowSec - dateAdded) in 0..10
                val isScreenshot = name.contains("screenshot", true) ||
                    name.contains("截屏", true) ||
                    relPath.contains("screenshot", true)

                if (isRecent && isScreenshot) {
                    val uri = Uri.withAppendedPath(
                        MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                        id.toString()
                    )
                    val uriStr = uri.toString()
                    if (uriStr != lastHandledUri) {
                        lastHandledUri = uriStr
                        showFloatingBubble(uri)
                    }
                }
            }
        } catch (_: Exception) {
        }
    }

    private fun showFloatingBubble(screenshotUri: Uri) {
        if (!Settings.canDrawOverlays(this)) return
        removeFloatingBubble()

        val dp = { v: Int ->
            TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP,
                v.toFloat(),
                resources.displayMetrics
            ).toInt()
        }

        val container = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(12), dp(10), dp(14), dp(10))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#312E81"))
                cornerRadius = dp(28).toFloat()
                setStroke(dp(2), Color.parseColor("#818CF8"))
            }
            elevation = dp(8).toFloat()
        }

        val iconView = TextView(this).apply {
            text = "📅"
            textSize = 18f
        }
        val labelView = TextView(this).apply {
            text = " 提取日程"
            setTextColor(Color.WHITE)
            textSize = 14f
        }
        container.addView(iconView)
        container.addView(labelView)

        val layoutType = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY
        } else {
            @Suppress("DEPRECATION")
            WindowManager.LayoutParams.TYPE_PHONE
        }

        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            layoutType,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.END
            x = dp(16)
            y = dp(180)
        }

        var processing = false
        var startY = 0
        var touchStartY = 0f
        var moved = false

        container.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startY = params.y
                    touchStartY = event.rawY
                    moved = false
                    true
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (event.rawY - touchStartY).toInt()
                    if (kotlin.math.abs(dy) > 10) {
                        moved = true
                        params.y = startY + dy
                        windowManager.updateViewLayout(container, params)
                    }
                    true
                }
                MotionEvent.ACTION_UP -> {
                    if (!moved && !processing) {
                        processing = true
                        autoHideRunnable?.let { mainHandler.removeCallbacks(it) }
                        labelView.text = " 识别中..."
                        extractAndOpenApp(screenshotUri)
                    }
                    true
                }
                else -> false
            }
        }

        windowManager.addView(container, params)
        floatingView = container

        autoHideRunnable = Runnable { removeFloatingBubble() }.also {
            mainHandler.postDelayed(it, 12000)
        }
    }

    private fun extractAndOpenApp(uri: Uri) {
        scope.launch {
            val result = withContext(Dispatchers.IO) {
                ScheduleExtractor.extractFromUri(this@ScreenshotOverlayService, uri)
            }
            if (result.events.isNotEmpty()) {
                ScheduleRepository(this@ScreenshotOverlayService).addEvents(result.events)
            }
            Toast.makeText(this@ScreenshotOverlayService, result.message, Toast.LENGTH_SHORT).show()
            removeFloatingBubble()

            val launchIntent = Intent(this@ScreenshotOverlayService, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("refresh", true)
            }
            startActivity(launchIntent)
        }
    }

    private fun removeFloatingBubble() {
        autoHideRunnable?.let { mainHandler.removeCallbacks(it) }
        autoHideRunnable = null
        floatingView?.let {
            try {
                windowManager.removeView(it)
            } catch (_: Exception) {
            }
        }
        floatingView = null
    }
}
