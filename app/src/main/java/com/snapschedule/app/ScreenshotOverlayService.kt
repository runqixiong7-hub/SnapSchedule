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

    companion object {
        const val ACTION_SHOW_BUBBLE = "com.snapschedule.app.SHOW_BUBBLE"
        const val EXTRA_SCREENSHOT_URI = "screenshot_uri"
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var windowManager: WindowManager
    private val mainHandler = Handler(Looper.getMainLooper())

    private var observer: ContentObserver? = null
    private var floatingView: View? = null
    private var autoHideRunnable: Runnable? = null
    private var pendingScanRunnable: Runnable? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
        startForegroundCompat()
        registerScreenshotObserver()
        ScreenshotJobScheduler.schedule(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForegroundCompat()
        ScreenshotJobScheduler.schedule(this)
        if (intent?.action == ACTION_SHOW_BUBBLE) {
            val uriStr = intent.getStringExtra(EXTRA_SCREENSHOT_URI)
            if (!uriStr.isNullOrBlank()) {
                showDualActionBubble(Uri.parse(uriStr))
            }
        }
        return START_STICKY
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        observer?.let { contentResolver.unregisterContentObserver(it) }
        pendingScanRunnable?.let { mainHandler.removeCallbacks(it) }
        removeFloatingBubble()
        scope.cancel()
        super.onDestroy()
    }

    private fun startForegroundCompat() {
        val channelId = "snapschedule_monitor"
        val nm = getSystemService(NotificationManager::class.java)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            nm.createNotificationChannel(
                NotificationChannel(channelId, "截图助手监听", NotificationManager.IMPORTANCE_LOW)
            )
        }
        val pi = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE
        )
        val notif = Notification.Builder(this, channelId)
            .setContentTitle("SnapSchedule 正在监听截图")
            .setContentText("截屏后弹出悬浮球：日程 / 快递便签")
            .setSmallIcon(android.R.drawable.ic_menu_today)
            .setContentIntent(pi)
            .setOngoing(true)
            .build()
        startForeground(1001, notif)
    }

    private fun registerScreenshotObserver() {
        observer = object : ContentObserver(mainHandler) {
            override fun onChange(selfChange: Boolean, uri: Uri?) {
                super.onChange(selfChange, uri)
                pendingScanRunnable?.let { mainHandler.removeCallbacks(it) }
                pendingScanRunnable = Runnable {
                    val found = findLatestScreenshotUri(this@ScreenshotOverlayService)
                    if (found != null) showDualActionBubble(found)
                }
                mainHandler.postDelayed(pendingScanRunnable!!, 300)
            }
        }
        contentResolver.registerContentObserver(
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            true,
            observer!!
        )
    }

    private fun showDualActionBubble(screenshotUri: Uri) {
        if (!Settings.canDrawOverlays(this)) return
        removeFloatingBubble()

        val dp = { v: Int ->
            TypedValue.applyDimension(
                TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), resources.displayMetrics
            ).toInt()
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(6))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E1B4B"))
                cornerRadius = dp(28).toFloat()
                setStroke(dp(2), Color.parseColor("#818CF8"))
            }
            elevation = dp(10).toFloat()
        }

        fun makeActionChip(text: String, bgHex: String): TextView = TextView(this).apply {
            this.text = text
            setTextColor(Color.WHITE)
            textSize = 13f
            setPadding(dp(12), dp(7), dp(12), dp(7))
            background = GradientDrawable().apply {
                setColor(Color.parseColor(bgHex))
                cornerRadius = dp(20).toFloat()
            }
        }

        val scheduleBtn = makeActionChip("📅 日程", "#4F46E5")
        val pickupBtn = makeActionChip("📦 快递", "#0EA5E9")
        val closeBtn = TextView(this).apply {
            text = " × "
            setTextColor(Color.parseColor("#CBD5E1"))
            textSize = 16f
            setPadding(dp(6), dp(4), dp(6), dp(4))
        }

        root.addView(scheduleBtn)
        root.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(6), 1) })
        root.addView(pickupBtn)
        root.addView(closeBtn)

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
            x = dp(12)
            y = dp(190)
        }

        var busy = false
        scheduleBtn.setOnClickListener {
            if (busy) return@setOnClickListener
            busy = true
            autoHideRunnable?.let { mainHandler.removeCallbacks(it) }
            scheduleBtn.text = "⏳ 识别中"
            pickupBtn.visibility = View.GONE
            runScheduleExtraction(screenshotUri)
        }

        pickupBtn.setOnClickListener {
            if (busy) return@setOnClickListener
            busy = true
            autoHideRunnable?.let { mainHandler.removeCallbacks(it) }
            pickupBtn.text = "⏳ 识别中"
            scheduleBtn.visibility = View.GONE
            runPickupExtraction(screenshotUri)
        }

        closeBtn.setOnClickListener { removeFloatingBubble() }

        var startY = 0
        var touchY = 0f
        root.setOnTouchListener { _, event ->
            when (event.action) {
                MotionEvent.ACTION_DOWN -> {
                    startY = params.y
                    touchY = event.rawY
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dy = (event.rawY - touchY).toInt()
                    if (kotlin.math.abs(dy) > 15) {
                        params.y = startY + dy
                        windowManager.updateViewLayout(root, params)
                        true
                    } else false
                }
                else -> false
            }
        }

        windowManager.addView(root, params)
        floatingView = root

        autoHideRunnable = Runnable { removeFloatingBubble() }.also {
            mainHandler.postDelayed(it, 15000)
        }
    }

    private fun runScheduleExtraction(uri: Uri) {
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                ScheduleExtractor.extractSchedules(this@ScreenshotOverlayService, uri)
            }
            if (res.events.isNotEmpty()) {
                val summary = ScheduleRepository(this@ScreenshotOverlayService).addEventsSmart(res.events)
                val msg = buildString {
                    append("新增 ${summary.addedCount} 条日程")
                    if (summary.skippedDuplicates > 0) append("（跳过 ${summary.skippedDuplicates} 条重复）")
                    if (res.elapsedSec.isNotBlank()) append(" · ${res.elapsedSec}s")
                    if (summary.conflictMessages.isNotEmpty()) {
                        append("\n⚠ ").append(summary.conflictMessages.joinToString("；"))
                    }
                }
                ConfigStore.setLastNotice(
                    this@ScreenshotOverlayService, msg, isWarning = summary.conflictMessages.isNotEmpty()
                )
                Toast.makeText(this@ScreenshotOverlayService, msg, Toast.LENGTH_LONG).show()
            } else {
                ConfigStore.setLastNotice(this@ScreenshotOverlayService, res.message, isWarning = true)
                Toast.makeText(this@ScreenshotOverlayService, res.message, Toast.LENGTH_SHORT).show()
            }
            removeFloatingBubble()
            openMainApp(tabIndex = 0)
        }
    }

    private fun runPickupExtraction(uri: Uri) {
        scope.launch {
            val res = withContext(Dispatchers.IO) {
                ScheduleExtractor.extractPickups(this@ScreenshotOverlayService, uri)
            }
            if (res.notes.isNotEmpty()) {
                val (_, counts) = PickupRepository(this@ScreenshotOverlayService).addSmart(res.notes)
                val msg = buildString {
                    append("新增 ${counts.first} 条快递便签")
                    if (counts.second > 0) append("（跳过 ${counts.second} 条重复）")
                    if (res.elapsedSec.isNotBlank()) append(" · ${res.elapsedSec}s")
                }
                ConfigStore.setLastNotice(this@ScreenshotOverlayService, msg, isWarning = false)
                Toast.makeText(this@ScreenshotOverlayService, msg, Toast.LENGTH_LONG).show()
            } else {
                ConfigStore.setLastNotice(this@ScreenshotOverlayService, res.message, isWarning = true)
                Toast.makeText(this@ScreenshotOverlayService, res.message, Toast.LENGTH_SHORT).show()
            }
            removeFloatingBubble()
            openMainApp(tabIndex = 1)
        }
    }

    private fun openMainApp(tabIndex: Int) {
        startActivity(Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
            putExtra("target_tab", tabIndex)
            putExtra("refresh", System.currentTimeMillis())
        })
    }

    private fun removeFloatingBubble() {
        autoHideRunnable?.let { mainHandler.removeCallbacks(it) }
        autoHideRunnable = null
        floatingView?.let {
            try { windowManager.removeView(it) } catch (_: Exception) { }
        }
        floatingView = null
    }
}
