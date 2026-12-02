package com.cramqin.hyperfps

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.DisplayMetrics
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.FileInputStream
import java.util.Locale
import java.util.Properties

/**
 * Shared state for in-app UI and outside observers.
 */
object FpsState {
    @Volatile var currentFps: Double? = null
    @Volatile var currentLabel: String = "-- fps"
    @Volatile var isRunning: Boolean = false

    // UI listener callback (dispatched on main thread)
    var listener: ((fps: Double?, label: String) -> Unit)? = null
}

/**
 * Foreground service that draws a small draggable FPS box over other apps
 * and streams real-time FPS data to the in-app UI.
 *
 * Positioning & Rotation Features:
 * 1. Portrait mode: sticks right next to the status bar with 0 gap/margin.
 * 2. Fullscreen / Landscape rotation: allows positioning at the very top (y = 0)
 *    when status bar is hidden.
 * 3. Notification shade auto-offset: when notification shade / status bar is swiped down
 *    over the overlay, it temporarily shifts down to avoid overlap, and automatically
 *    restores back to its exact saved top position when the shade is closed.
 * 4. Screen rotation clamping: preserves boundary bounds across device orientation changes.
 * 5. Quick Settings Tile synchronization.
 * 6. Expandable battery temperature & wattage readout, position pin lock, and quick close.
 */
class FpsService : Service() {

    companion object {
        const val PREFS_NAME = "hyperfps_prefs"
        const val KEY_INTERVAL_MS = "interval_ms"
        const val DEFAULT_INTERVAL_MS = 2000L
        const val ACTION_FPS_UPDATE = "com.cramqin.hyperfps.ACTION_FPS_UPDATE"
        const val ACTION_STATUSBAR_ACK = "com.cramqin.hyperfps.ACTION_STATUSBAR_ACK"
        const val ACTION_OVERLAY_CONFIG_CHANGED = "com.cramqin.hyperfps.ACTION_OVERLAY_CONFIG_CHANGED"

        @Volatile var running = false
        @Volatile var pollingIntervalMs = DEFAULT_INTERVAL_MS
        const val ACTION_START = "com.cramqin.hyperfps.START"
        const val ACTION_STOP = "com.cramqin.hyperfps.STOP"
        private const val CHANNEL = "fps"
        private const val BATTERY_UEVENT_PATH = "/sys/class/power_supply/battery/uevent"
        private val FRAMES_RE = Regex("""totalFrames\s*=\s*(\d+)""")

        fun updateInterval(context: Context, newIntervalMs: Long = DEFAULT_INTERVAL_MS) {
            pollingIntervalMs = DEFAULT_INTERVAL_MS
            context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
                .edit()
                .putLong(KEY_INTERVAL_MS, DEFAULT_INTERVAL_MS)
                .apply()
        }

        fun getSavedInterval(context: Context): Long {
            return DEFAULT_INTERVAL_MS
        }
    }

    private lateinit var wm: WindowManager
    private var rootView: LinearLayout? = null
    private var view: TextView? = null
    private var tempView: TextView? = null
    private var wattsView: TextView? = null
    private var expandBtn: TextView? = null
    private var pinBtn: TextView? = null
    private var closeBtn: TextView? = null
    private var worker: Thread? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var alive = false
    @Volatile private var isExpanded = false
    @Volatile private var isPinned = false

    private val pauseLock = Object()
    @Volatile private var screenOn = true
    private var receiverRegistered = false

    @Volatile private var lastStatusBarAckFps: String? = null
    @Volatile private var lastStatusBarAckTime = 0L

    private var userPortraitY = -1
    private var userLandscapeY = -1
    @Volatile private var isUserInteracting = false

    private val insetsDebounceHandler = Handler(Looper.getMainLooper())
    private val adjustPositionRunnable = Runnable {
        if (!alive || isUserInteracting) return@Runnable
        val v = rootView ?: return@Runnable
        val lp = v.layoutParams as? WindowManager.LayoutParams ?: return@Runnable
        val dm = resources.displayMetrics
        val dp = dm.density
        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val systemStatusBarHeight = if (resId > 0) resources.getDimensionPixelSize(resId) else (28 * dp).toInt()
        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE

        val insets = if (Build.VERSION.SDK_INT >= 30) {
            wm.currentWindowMetrics.windowInsets
        } else null

        val isStatusBarVisible = if (Build.VERSION.SDK_INT >= 30 && insets != null) {
            insets.isVisible(WindowInsets.Type.statusBars())
        } else true

        val statusBarHeight = systemStatusBarHeight

        val bounds = if (Build.VERSION.SDK_INT >= 30) {
            wm.currentWindowMetrics.bounds
        } else {
            val d = DisplayMetrics()
            @Suppress("DEPRECATION")
            wm.defaultDisplay.getRealMetrics(d)
            Rect(0, 0, d.widthPixels, d.heightPixels)
        }
        val screenW = bounds.width()
        val screenH = bounds.height()
        val width = v.width.takeIf { it > 0 } ?: (60 * dp).toInt()
        val height = v.height.takeIf { it > 0 } ?: (30 * dp).toInt()

        val portraitElevatedY = (statusBarHeight - (10 * dp).toInt()).coerceAtLeast((24 * dp).toInt())
        val landscapeElevatedY = (statusBarHeight - (7 * dp).toInt()).coerceAtLeast((24 * dp).toInt())

        val minY = if (isStatusBarVisible) {
            if (isLandscape) landscapeElevatedY else portraitElevatedY
        } else {
            0
        }

        val maxX = (screenW - width).coerceAtLeast(0)
        val maxY = (screenH - height).coerceAtLeast(minY)

        val targetX = lp.x.coerceIn(0, maxX)
        val targetY = if (isLandscape) {
            val preferred = if (userLandscapeY >= 0) userLandscapeY else minY
            preferred.coerceIn(minY, maxY)
        } else {
            val preferred = if (userPortraitY >= 0) userPortraitY else minY
            preferred.coerceIn(minY, maxY)
        }

        if (lp.x != targetX || lp.y != targetY) {
            lp.x = targetX
            lp.y = targetY
            runCatching { wm.updateViewLayout(v, lp) }
        }
    }

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            when (intent?.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    screenOn = false
                }
                Intent.ACTION_SCREEN_ON -> {
                    screenOn = true
                    synchronized(pauseLock) {
                        pauseLock.notifyAll()
                    }
                }
                ACTION_STATUSBAR_ACK -> {
                    val ackFps = intent.getStringExtra("fps")
                    if (!ackFps.isNullOrEmpty()) {
                        lastStatusBarAckFps = ackFps
                        lastStatusBarAckTime = SystemClock.elapsedRealtime()
                    }
                }
                ACTION_OVERLAY_CONFIG_CHANGED -> {
                    mainHandler.post { applyOverlayAppearance() }
                }
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (running) return START_STICKY
        running = true
        pollingIntervalMs = getSavedInterval(this)
        startInForeground()
        if (Settings.canDrawOverlays(this)) {
            addOverlay()
        }
        registerScreenReceiver()
        startWorker()
        FpsTileService.requestUpdate(this)
        return START_STICKY
    }

    private fun registerScreenReceiver() {
        if (!receiverRegistered) {
            val filter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(ACTION_STATUSBAR_ACK)
                addAction(ACTION_OVERLAY_CONFIG_CHANGED)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                registerReceiver(screenReceiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                registerReceiver(screenReceiver, filter)
            }
            receiverRegistered = true
        }
    }

    private fun applyOverlayAppearance() {
        val root = rootView ?: return
        val tv = view ?: return
        val tView = tempView
        val wView = wattsView
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val dm = resources.displayMetrics
        val dp = dm.density

        val font = prefs.getString("overlay_font", "mono") ?: "mono"
        val customFontPath = prefs.getString("overlay_custom_font_path", "") ?: ""
        val isBold = prefs.getBoolean("overlay_bold", true)
        val fontSize = prefs.getFloat("overlay_font_size", 13f)
        val colorHex = prefs.getString("overlay_color", "#00E676") ?: "#00E676"
        val bgStyle = prefs.getString("overlay_bg_style", "semi_dark") ?: "semi_dark"
        val shape = prefs.getString("overlay_shape", "rounded") ?: "rounded"
        val paddingStyle = prefs.getString("overlay_padding", "normal") ?: "normal"

        tv.textSize = fontSize
        val baseTypeface = if (font == "custom" && customFontPath.isNotBlank()) {
            runCatching {
                val f = java.io.File(customFontPath)
                if (f.exists() && f.canRead()) Typeface.createFromFile(f) else null
            }.getOrNull() ?: Typeface.MONOSPACE
        } else {
            when (font) {
                "sans", "sans_bold", "sans-serif" -> Typeface.SANS_SERIF
                "serif" -> Typeface.SERIF
                "default" -> Typeface.DEFAULT
                else -> Typeface.MONOSPACE
            }
        }
        val tf = Typeface.create(baseTypeface, if (isBold) Typeface.BOLD else Typeface.NORMAL)
        tv.typeface = tf
        val textColor = runCatching { Color.parseColor(colorHex) }.getOrDefault(Color.parseColor("#00E676"))
        tv.setTextColor(textColor)

        val tempColorHex = prefs.getString("overlay_temp_color", "#FFFFFF") ?: "#FFFFFF"
        val tempColor = runCatching { Color.parseColor(tempColorHex) }.getOrDefault(Color.WHITE)
        tView?.let { v ->
            v.textSize = fontSize
            v.typeface = tf
            v.setTextColor(tempColor)
        }

        val wattsColorHex = prefs.getString("overlay_watts_color", "#FFFFFF") ?: "#FFFFFF"
        val wattsColor = runCatching { Color.parseColor(wattsColorHex) }.getOrDefault(Color.WHITE)
        wView?.let { v ->
            v.textSize = fontSize
            v.typeface = tf
            v.setTextColor(wattsColor)
        }

        val btnSize = (fontSize * 0.88f).coerceIn(10f, 15f)
        expandBtn?.textSize = btnSize
        pinBtn?.textSize = (btnSize * 0.92f).coerceAtLeast(9f)
        closeBtn?.textSize = btnSize

        val bgColor = when (bgStyle) {
            "solid" -> 0xFF121212.toInt()
            "translucent" -> 0x66121212.toInt()
            "transparent" -> 0x00000000
            else -> 0xCC121212.toInt()
        }

        val cornerRadius = when (shape) {
            "pill" -> 999f * dp
            "soft" -> 4f * dp
            "rect" -> 0f
            else -> 8f * dp
        }

        val (padH, padV) = when (paddingStyle) {
            "compact" -> Pair(6f, 2f)
            "relaxed" -> Pair(14f, 7f)
            else -> Pair(10f, 5f)
        }

        if (bgStyle == "transparent") {
            root.background = null
            tv.setShadowLayer(6f, 2f, 2f, Color.BLACK)
            tView?.setShadowLayer(6f, 2f, 2f, Color.BLACK)
            wView?.setShadowLayer(6f, 2f, 2f, Color.BLACK)
            expandBtn?.setShadowLayer(5f, 1.5f, 1.5f, Color.BLACK)
            pinBtn?.setShadowLayer(5f, 1.5f, 1.5f, Color.BLACK)
            closeBtn?.setShadowLayer(5f, 1.5f, 1.5f, Color.BLACK)
        } else {
            tv.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            tView?.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            wView?.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            expandBtn?.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            pinBtn?.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            closeBtn?.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
            root.background = GradientDrawable().apply {
                setColor(bgColor)
                this.cornerRadius = cornerRadius
                setStroke((1 * dp).toInt(), 0x33FFFFFF.toInt())
            }
        }
        root.setPadding((padH * dp).toInt(), (padV * dp).toInt(), (padH * dp).toInt(), (padV * dp).toInt())
        updateControlButtonStates()
    }

    private fun updateControlButtonStates() {
        expandBtn?.text = if (isExpanded) "◂" else "▸"
        expandBtn?.setTextColor(0xCCFFFFFF.toInt())

        pinBtn?.text = "📌"
        pinBtn?.alpha = if (isPinned) 1.0f else 0.35f

        closeBtn?.text = "✕"
        closeBtn?.setTextColor(0xB3FFFFFF.toInt())

        val metricsVis = if (isExpanded) View.VISIBLE else View.GONE
        tempView?.visibility = metricsVis
        wattsView?.visibility = metricsVis
    }

    private fun readBatteryMetrics(suLines: List<String>? = null): Pair<String, String>? {
        val props = Properties()
        var loaded = false
        if (!suLines.isNullOrEmpty()) {
            for (line in suLines) {
                val eq = line.indexOf('=')
                if (eq > 0) {
                    props.setProperty(line.substring(0, eq).trim(), line.substring(eq + 1).trim())
                    loaded = true
                }
            }
        }
        if (!loaded) {
            runCatching {
                FileInputStream(BATTERY_UEVENT_PATH).use { fis ->
                    props.load(fis)
                    loaded = true
                }
            }
        }
        if (!loaded) return null

        val tempRaw = props.getProperty("POWER_SUPPLY_TEMP")?.toIntOrNull() ?: return null
        val tempC = tempRaw / 10f

        val currRaw = props.getProperty("POWER_SUPPLY_CURRENT_NOW")?.toLongOrNull() ?: 0L
        val voltRaw = props.getProperty("POWER_SUPPLY_VOLTAGE_NOW")?.toLongOrNull() ?: 0L
        val currMa = Math.abs(currRaw / 1000.0)
        val voltV = voltRaw / 1_000_000.0
        val watts = (voltV * currMa) / 1000.0

        val tempStr = String.format(Locale.US, "%.1f°C", tempC)
        val wattsStr = String.format(Locale.US, "%.2fW", watts)
        return Pair(tempStr, wattsStr)
    }

    override fun onDestroy() {
        alive = false
        running = false
        FpsState.isRunning = false
        FpsState.currentFps = null
        FpsState.currentLabel = "-- fps"
        mainHandler.post {
            FpsState.listener?.invoke(null, "-- fps")
        }

        if (receiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            receiverRegistered = false
        }

        synchronized(pauseLock) {
            pauseLock.notifyAll()
        }
        insetsDebounceHandler.removeCallbacks(adjustPositionRunnable)
        worker?.interrupt()
        rootView?.let { runCatching { wm.removeView(it) } }
        rootView = null
        view = null
        tempView = null
        wattsView = null
        expandBtn = null
        pinBtn = null
        closeBtn = null
        FpsTileService.requestUpdate(this)
        super.onDestroy()
    }

    private fun startInForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "FPS overlay", NotificationManager.IMPORTANCE_LOW)
        )
        val stop = PendingIntent.getService(
            this, 0,
            Intent(this, FpsService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_qs_fps)
            .setContentTitle("HyperFPS running")
            .setContentText("Monitoring on-screen refresh rate")
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "Stop", stop).build())
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(1, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(1, n)
        }
    }

    @SuppressLint("ClickableViewAccessibility", "SetTextI18n")
    private fun addOverlay() {
        wm = getSystemService(WindowManager::class.java)
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        isExpanded = prefs.getBoolean("overlay_expanded", false)
        isPinned = prefs.getBoolean("overlay_pinned", false)

        val dm = resources.displayMetrics
        val dp = dm.density

        val resId = resources.getIdentifier("status_bar_height", "dimen", "android")
        val systemStatusBarHeight = if (resId > 0) resources.getDimensionPixelSize(resId) else (28 * dp).toInt()
        val portraitElevatedY = (systemStatusBarHeight - (10 * dp).toInt()).coerceAtLeast((24 * dp).toInt())
        val landscapeElevatedY = (systemStatusBarHeight - (7 * dp).toInt()).coerceAtLeast((24 * dp).toInt())

        val isLandscape = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val isStatusBarVisible = if (Build.VERSION.SDK_INT >= 30) {
            wm.currentWindowMetrics.windowInsets.isVisible(WindowInsets.Type.statusBars())
        } else true
        val initialMinY = if (isStatusBarVisible) {
            if (isLandscape) landscapeElevatedY else portraitElevatedY
        } else {
            0
        }

        if (userPortraitY < 0) userPortraitY = portraitElevatedY
        if (userLandscapeY < 0) userLandscapeY = initialMinY

        val initialY = if (isLandscape) {
            if (userLandscapeY >= 0) userLandscapeY.coerceAtLeast(initialMinY) else initialMinY
        } else {
            if (userPortraitY >= 0) userPortraitY.coerceAtLeast(initialMinY) else initialMinY
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val tv = TextView(this).apply {
            text = "-- fps"
            includeFontPadding = false
            isSingleLine = true
        }
        root.addView(tv)

        val initialMetrics = readBatteryMetrics()
        val tView = TextView(this).apply {
            text = initialMetrics?.first ?: "--°C"
            includeFontPadding = false
            isSingleLine = true
            setPadding((6 * dp).toInt(), 0, 0, 0)
            visibility = if (isExpanded) View.VISIBLE else View.GONE
        }
        root.addView(tView)

        val wView = TextView(this).apply {
            text = initialMetrics?.second ?: "--W"
            includeFontPadding = false
            isSingleLine = true
            setPadding((6 * dp).toInt(), 0, 0, 0)
            visibility = if (isExpanded) View.VISIBLE else View.GONE
        }
        root.addView(wView)

        val btnPadH = (4 * dp).toInt()
        val btnPadV = (1 * dp).toInt()

        val expBtn = TextView(this).apply {
            text = if (isExpanded) "◂" else "▸"
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding((6 * dp).toInt(), btnPadV, btnPadH, btnPadV)
            setOnClickListener {
                isExpanded = !isExpanded
                prefs.edit().putBoolean("overlay_expanded", isExpanded).apply()
                applyOverlayAppearance()
                if (isExpanded) {
                    val immediate = readBatteryMetrics()
                    if (immediate != null) {
                        tempView?.text = immediate.first
                        wattsView?.text = immediate.second
                    }
                }
                root.post { adjustPositionRunnable.run() }
            }
        }
        root.addView(expBtn)

        val pBtn = TextView(this).apply {
            text = "📌"
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(btnPadH, btnPadV, btnPadH, btnPadV)
            setOnClickListener {
                isPinned = !isPinned
                prefs.edit().putBoolean("overlay_pinned", isPinned).apply()
                updateControlButtonStates()
            }
        }
        root.addView(pBtn)

        val cBtn = TextView(this).apply {
            text = "✕"
            includeFontPadding = false
            gravity = Gravity.CENTER
            setPadding(btnPadH, btnPadV, 0, btnPadV)
            setOnClickListener {
                stopSelf()
            }
        }
        root.addView(cBtn)

        rootView = root
        view = tv
        tempView = tView
        wattsView = wView
        expandBtn = expBtn
        pinBtn = pBtn
        closeBtn = cBtn

        applyOverlayAppearance()

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (16 * dp).toInt()
            y = initialY
            if (Build.VERSION.SDK_INT >= 28) {
                layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS
            }
        }

        // Drag to move with dynamic screen boundary and strict status bar collision (locked when pinned)
        var startX = 0; var startY = 0; var touchX = 0f; var touchY = 0f
        root.setOnTouchListener { v, e ->
            if (isPinned) return@setOnTouchListener false
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    isUserInteracting = true
                    insetsDebounceHandler.removeCallbacks(adjustPositionRunnable)
                    startX = lp.x; startY = lp.y; touchX = e.rawX; touchY = e.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    val width = v.width.takeIf { it > 0 } ?: (80 * dp).toInt()
                    val height = v.height.takeIf { it > 0 } ?: (30 * dp).toInt()

                    val bounds = if (Build.VERSION.SDK_INT >= 30) {
                        wm.currentWindowMetrics.bounds
                    } else {
                        val d = DisplayMetrics()
                        @Suppress("DEPRECATION")
                        wm.defaultDisplay.getRealMetrics(d)
                        Rect(0, 0, d.widthPixels, d.heightPixels)
                    }
                    val screenW = bounds.width()
                    val screenH = bounds.height()

                    val insets = if (Build.VERSION.SDK_INT >= 30) {
                        wm.currentWindowMetrics.windowInsets
                    } else null
                    val isStatusBarVisibleNow = if (Build.VERSION.SDK_INT >= 30 && insets != null) {
                        insets.isVisible(WindowInsets.Type.statusBars())
                    } else true
                    val currentStatusBarH = systemStatusBarHeight
                    val currentPortraitElevatedY = (currentStatusBarH - (10 * dp).toInt()).coerceAtLeast((24 * dp).toInt())
                    val currentLandscapeElevatedY = (currentStatusBarH - (7 * dp).toInt()).coerceAtLeast((24 * dp).toInt())

                    val isLandscapeNow = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                    val minY = if (isStatusBarVisibleNow) {
                        if (isLandscapeNow) currentLandscapeElevatedY else currentPortraitElevatedY
                    } else {
                        0
                    }
                    val maxX = (screenW - width).coerceAtLeast(0)
                    val maxY = (screenH - height).coerceAtLeast(minY)

                    val targetX = (startX + (e.rawX - touchX).toInt()).coerceIn(0, maxX)
                    val targetY = (startY + (e.rawY - touchY).toInt()).coerceIn(minY, maxY)

                    lp.x = targetX
                    lp.y = targetY
                    wm.updateViewLayout(v, lp)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    isUserInteracting = false
                    val isLandscapeNow = resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
                    if (isLandscapeNow) {
                        userLandscapeY = lp.y
                    } else {
                        userPortraitY = lp.y
                    }
                    insetsDebounceHandler.removeCallbacks(adjustPositionRunnable)
                    insetsDebounceHandler.postDelayed(adjustPositionRunnable, 150L)
                }
            }
            true
        }

        root.setOnApplyWindowInsetsListener { _, insets ->
            insetsDebounceHandler.removeCallbacks(adjustPositionRunnable)
            insetsDebounceHandler.postDelayed(adjustPositionRunnable, 150L)
            insets
        }

        wm.addView(root, lp)
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        insetsDebounceHandler.removeCallbacks(adjustPositionRunnable)
        insetsDebounceHandler.postDelayed(adjustPositionRunnable, 150L)
    }

    private fun startWorker() {
        alive = true
        FpsState.isRunning = true
        worker = Thread({
            var proc: Process? = null
            var w: BufferedWriter? = null
            var r: BufferedReader? = null
            var lastOverlayLabel = ""
            var lastBatteryLabel = ""

            fun sh(cmd: String): List<String> {
                val out = ArrayList<String>()
                w!!.write("$cmd\necho __END__\n")
                w!!.flush()
                while (true) {
                    val line = r!!.readLine() ?: break
                    if (line == "__END__") break
                    out += line
                }
                return out
            }

            try {
                proc = ProcessBuilder("su").redirectErrorStream(true).start()
                w = proc.outputStream.bufferedWriter()
                r = proc.inputStream.bufferedReader()

                sh("dumpsys SurfaceFlinger --timestats -enable >/dev/null 2>&1")
                var lastTime = SystemClock.elapsedRealtimeNanos()
                var lastFrames = -1L

                while (alive) {
                    // Battery Saver: If screen is turned off, pause polling completely
                    if (!screenOn) {
                        synchronized(pauseLock) {
                            while (!screenOn && alive) {
                                pauseLock.wait()
                            }
                        }
                        if (!alive) break
                        lastTime = SystemClock.elapsedRealtimeNanos()
                        lastFrames = -1L
                    }

                    val currentInterval = DEFAULT_INTERVAL_MS
                    Thread.sleep(currentInterval)
                    if (!screenOn || !alive) continue

                    val out = sh("dumpsys SurfaceFlinger --timestats -dump 2>/dev/null | grep -m1 totalFrames")
                    val now = SystemClock.elapsedRealtimeNanos()
                    val secs = (now - lastTime) / 1e9
                    lastTime = now
                    val currentFrames = out.firstNotNullOfOrNull {
                        FRAMES_RE.find(it)?.groupValues?.get(1)?.toLongOrNull()
                    }
                    val fpsVal = if (currentFrames != null && lastFrames >= 0 && secs > 0) {
                        val deltaFrames = (currentFrames - lastFrames).coerceAtLeast(0)
                        deltaFrames / secs
                    } else null

                    if (currentFrames != null) {
                        lastFrames = currentFrames
                    }

                    val fpsInt = fpsVal?.let { Math.round(it).toInt() }
                    val fpsStr = fpsInt?.toString() ?: "0"
                    val label = if (currentFrames == null) "no root" else "$fpsStr fps"

                    // Avoid redundant layout/draw invalidations if text is unchanged
                    if (label != lastOverlayLabel) {
                        lastOverlayLabel = label
                        view?.post { view?.text = label }
                    }

                    // Only sample battery temp & watts when expanded (saves I/O when collapsed)
                    if (isExpanded) {
                        val batLines = sh("cat $BATTERY_UEVENT_PATH 2>/dev/null")
                        val metrics = readBatteryMetrics(batLines)
                        val tempStr = metrics?.first ?: "--°C"
                        val wattsStr = metrics?.second ?: "--W"
                        val combined = "$tempStr|$wattsStr"
                        if (combined != lastBatteryLabel) {
                            lastBatteryLabel = combined
                            tempView?.post { tempView?.text = tempStr }
                            wattsView?.post { wattsView?.text = wattsStr }
                        }
                    }

                    FpsState.currentFps = fpsVal
                    FpsState.currentLabel = label
                    mainHandler.post {
                        FpsState.listener?.invoke(fpsVal, label)
                        if (!isUserInteracting) {
                            adjustPositionRunnable.run()
                        }
                    }

                    if (currentFrames != null && fpsVal != null) {
                        val syncIntent = Intent(ACTION_FPS_UPDATE).apply {
                            setPackage("com.android.systemui")
                            putExtra("fps", fpsStr)
                        }
                        sendBroadcast(syncIntent)

                        // Lightweight self-check: verify status bar acknowledged identical reading.
                        // If mismatched or lagging, re-dispatch immediate resync.
                        val nowMs = SystemClock.elapsedRealtime()
                        if (lastStatusBarAckFps != null && lastStatusBarAckFps != fpsStr && nowMs - lastStatusBarAckTime < 3500L) {
                            mainHandler.postDelayed({
                                if (alive) {
                                    val resync = Intent(ACTION_FPS_UPDATE).apply {
                                        setPackage("com.android.systemui")
                                        putExtra("fps", fpsStr)
                                    }
                                    sendBroadcast(resync)
                                }
                            }, 120)
                        }
                    }
                }
            } catch (_: InterruptedException) {
            } catch (e: Exception) {
                val errLabel = "no root"
                view?.post { view?.text = errLabel }
                FpsState.currentFps = null
                FpsState.currentLabel = errLabel
                mainHandler.post {
                    FpsState.listener?.invoke(null, errLabel)
                }
            } finally {
                runCatching {
                    w?.write("exit\n")
                    w?.flush()
                    proc?.waitFor()
                }
                proc?.destroy()
                FpsState.isRunning = false
                FpsTileService.requestUpdate(this@FpsService)
            }
        }, "fps-reader").apply { start() }
    }
}
