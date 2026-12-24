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
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowInsets
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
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
 * Foreground service that draws a minimal gesture-driven FPS overlay over other apps
 * and streams real-time FPS data to the in-app UI and Status Bar.
 *
 * Gesture Controls:
 * - Single tap: cycles Collapsed -> Horizontal (with • separator) -> Vertical (no •) -> Collapsed
 * - Double tap: pins / unpins position lock
 * - Drag (when unpinned): moves overlay with boundary & status bar clamping
 */
class FpsService : Service() {

    companion object {
        const val PREFS_NAME = "hyperfps_prefs"
        const val KEY_INTERVAL_MS = "interval_ms"
        const val DEFAULT_INTERVAL_MS = 2000L
        const val ACTION_FPS_UPDATE = "com.cramqin.hyperfps.ACTION_FPS_UPDATE"
        const val ACTION_STATUSBAR_ACK = "com.cramqin.hyperfps.ACTION_STATUSBAR_ACK"
        const val ACTION_OVERLAY_CONFIG_CHANGED = "com.cramqin.hyperfps.ACTION_OVERLAY_CONFIG_CHANGED"

        private const val MODE_COLLAPSED = 0
        private const val MODE_HORIZONTAL = 1
        private const val MODE_VERTICAL = 2
        const val KEY_OVERLAY_MAX_PER_ROW = "overlay_max_per_row"
        const val DEFAULT_MAX_PER_ROW = 4

        @Volatile var running = false
        @Volatile var pollingIntervalMs = DEFAULT_INTERVAL_MS
        const val ACTION_START = "com.cramqin.hyperfps.START"
        const val ACTION_STOP = "com.cramqin.hyperfps.STOP"
        private const val CHANNEL = "fps"
        private const val BATTERY_UEVENT_PATH = "/sys/class/power_supply/battery/uevent"
        private val FRAMES_RE = Regex("""totalFrames\s*=\s*(\d+)""")
        private val TIMELINE_FRAMES_RE = Regex("""totalTimelineFrames\s*=\s*(\d+)""")

        data class MetricSpec(
            val id: String,
            val enableKey: String,
            val defaultEnabled: Boolean,
            val colorKey: String,
            val defaultColor: String,
            val placeholder: String
        )

        val METRIC_SPECS = listOf(
            MetricSpec("bat_temp", "overlay_metric_bat_temp", true, "overlay_temp_color", "#FFFFFF", "🔋🌡️ --°C"),
            MetricSpec("watts", "overlay_metric_watts", true, "overlay_watts_color", "#FFFFFF", "⚡ --W"),
            MetricSpec("cpu_temp", "overlay_metric_cpu_temp", false, "overlay_cpu_temp_color", "#FFAB40", "⚙️🌡️ --°C"),
            MetricSpec("gpu_temp", "overlay_metric_gpu_temp", false, "overlay_gpu_temp_color", "#FF5252", "🎮🌡️ --°C"),
            MetricSpec("skin_temp", "overlay_metric_skin_temp", false, "overlay_skin_temp_color", "#FF80AB", "📱🌡️ --°C"),
            MetricSpec("pcb_temp", "overlay_metric_pcb_temp", false, "overlay_pcb_temp_color", "#FF6E40", "🖥️🌡️ --°C"),
            MetricSpec("cpu_usage", "overlay_metric_cpu_usage", false, "overlay_cpu_usage_color", "#40C4FF", "⚙️ --%"),
            MetricSpec("gpu_usage", "overlay_metric_gpu_usage", false, "overlay_gpu_usage_color", "#B388FF", "🎮 --%"),
            MetricSpec("ram_used", "overlay_metric_ram_used", false, "overlay_ram_used_color", "#FFD740", "💾 --G"),
            MetricSpec("ram_free", "overlay_metric_ram_free", false, "overlay_ram_free_color", "#69F0AE", "🆓 --G"),
            MetricSpec("swap_used", "overlay_metric_swap_used", false, "overlay_swap_used_color", "#80DEEA", "🔄 --G"),
            MetricSpec("swap_free", "overlay_metric_swap_free", false, "overlay_swap_free_color", "#A5D6A7", "♻️ --G")
        )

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

        private class TightIconSpan(
            private val advanceRatio: Float,
            private val leftBias: Float,
            private val extraTrailPx: Float = 0f
        ) : android.text.style.ReplacementSpan() {
            override fun getSize(
                paint: android.graphics.Paint,
                text: CharSequence,
                start: Int,
                end: Int,
                fm: android.graphics.Paint.FontMetricsInt?
            ): Int {
                if (fm != null) {
                    val pfm = paint.fontMetricsInt
                    fm.ascent = pfm.ascent
                    fm.descent = pfm.descent
                    fm.top = pfm.top
                    fm.bottom = pfm.bottom
                }
                val rawW = paint.measureText(text, start, end)
                return (rawW * advanceRatio + extraTrailPx).toInt().coerceAtLeast(1)
            }

            override fun draw(
                canvas: android.graphics.Canvas,
                text: CharSequence,
                start: Int,
                end: Int,
                x: Float,
                top: Int,
                y: Int,
                bottom: Int,
                paint: android.graphics.Paint
            ) {
                val rawW = paint.measureText(text, start, end)
                val tightW = rawW * advanceRatio
                val drawX = x - (rawW - tightW) * leftBias
                canvas.drawText(text, start, end, drawX, y.toFloat(), paint)
            }
        }

        fun formatTightIconText(raw: String, dp: Float): CharSequence {
            val trailPx = 4f * dp
            val pairedPrefixes = listOf(
                "🔋" to "🌡️",
                "⚙️" to "🌡️",
                "🎮" to "🌡️",
                "📱" to "🌡️",
                "🖥️" to "🌡️"
            )
            for ((icon1, icon2) in pairedPrefixes) {
                val prefix = "$icon1$icon2"
                if (raw.startsWith(prefix)) {
                    val value = raw.substring(prefix.length).trimStart()
                    val s = android.text.SpannableString("$icon1$icon2$value")
                    s.setSpan(TightIconSpan(0.72f, 0.2f, 0f), 0, icon1.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    s.setSpan(
                        TightIconSpan(0.60f, 0.55f, trailPx),
                        icon1.length,
                        icon1.length + icon2.length,
                        android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                    )
                    return s
                }
            }
            val singlePrefixes = listOf("🎞️", "⚡", "⚙️", "🎮", "💾", "🆓", "🔄", "♻️")
            for (icon in singlePrefixes) {
                if (raw.startsWith(icon)) {
                    val value = raw.substring(icon.length).trimStart()
                    val s = android.text.SpannableString("$icon$value")
                    s.setSpan(TightIconSpan(0.84f, 0.25f, trailPx), 0, icon.length, android.text.Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                    return s
                }
            }
            return raw
        }
    }

    private lateinit var wm: WindowManager
    private var rootView: LinearLayout? = null
    private var view: TextView? = null
    private val metricViews = LinkedHashMap<String, TextView>()
    private val separatorViews = LinkedHashMap<String, TextView>()
    private val enabledMetrics = HashMap<String, Boolean>()
    private var worker: Thread? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var alive = false
    @Volatile private var expandMode = MODE_COLLAPSED
    @Volatile private var isPinned = false
    @Volatile private var maxItemsPerRow = DEFAULT_MAX_PER_ROW

    // Cached CPU thermal zones discovered lazily
    private var cachedCpuThermalPaths: List<String>? = null
    private var cachedGpuThermalPaths: List<String>? = null
    private var cachedSkinThermalPaths: List<String>? = null
    private var cachedPcbThermalPath: String? = null
    private var prevCpuTotal = -1L
    private var prevCpuIdle = -1L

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

        val portraitElevatedY = (systemStatusBarHeight - (10 * dp).toInt()).coerceAtLeast((24 * dp).toInt())
        val landscapeElevatedY = (systemStatusBarHeight - (7 * dp).toInt()).coerceAtLeast((24 * dp).toInt())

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
                    mainHandler.post {
                        applyOverlayAppearance()
                        rootView?.post { adjustPositionRunnable.run() }
                    }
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

    private fun reloadEnabledMetrics(): Boolean {
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        var anyEnabled = false
        for (spec in METRIC_SPECS) {
            val enabled = prefs.getBoolean(spec.enableKey, spec.defaultEnabled)
            enabledMetrics[spec.id] = enabled
            if (enabled) anyEnabled = true
        }
        return anyEnabled
    }

    private fun applyOverlayAppearance() {
        val root = rootView ?: return
        val tv = view ?: return
        val prefs = getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        val dm = resources.displayMetrics
        val dp = dm.density

        reloadEnabledMetrics()

        val font = prefs.getString("overlay_font", "mono") ?: "mono"
        val customFontPath = prefs.getString("overlay_custom_font_path", "") ?: ""
        val isBold = prefs.getBoolean("overlay_bold", true)
        val fontSize = prefs.getFloat("overlay_font_size", 13f)
        val colorHex = prefs.getString("overlay_color", "#00E676") ?: "#00E676"
        val bgStyle = prefs.getString("overlay_bg_style", "semi_dark") ?: "semi_dark"
        val shape = prefs.getString("overlay_shape", "rounded") ?: "rounded"
        val paddingStyle = prefs.getString("overlay_padding", "normal") ?: "normal"

        val baseTypeface = if (font == "custom" && customFontPath.isNotBlank()) {
            runCatching {
                val f = File(customFontPath)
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

        tv.textSize = fontSize
        tv.typeface = tf
        val textColor = runCatching { Color.parseColor(colorHex) }.getOrDefault(Color.parseColor("#00E676"))
        tv.setTextColor(textColor)

        val isTransparent = (bgStyle == "transparent")
        if (isTransparent) {
            tv.setShadowLayer(6f, 2f, 2f, Color.BLACK)
        } else {
            tv.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
        }

        // Apply inherited typography + independent color to each metric & separator
        for (spec in METRIC_SPECS) {
            val mView = metricViews[spec.id]
            val mColorHex = prefs.getString(spec.colorKey, spec.defaultColor) ?: spec.defaultColor
            val mColor = runCatching { Color.parseColor(mColorHex) }.getOrDefault(Color.WHITE)
            mView?.let { v ->
                v.textSize = fontSize
                v.typeface = tf
                v.setTextColor(mColor)
                if (isTransparent) {
                    v.setShadowLayer(6f, 2f, 2f, Color.BLACK)
                } else {
                    v.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                }
            }
            separatorViews[spec.id]?.let { sep ->
                sep.textSize = (fontSize * 0.8f).coerceAtLeast(8f)
                sep.typeface = Typeface.SANS_SERIF
                sep.setTextColor(0x88FFFFFF.toInt())
                if (isTransparent) {
                    sep.setShadowLayer(5f, 1.5f, 1.5f, Color.BLACK)
                } else {
                    sep.setShadowLayer(0f, 0f, 0f, Color.TRANSPARENT)
                }
            }
        }

        val bgColor = when (bgStyle) {
            "solid" -> 0xFF121212.toInt()
            "translucent" -> 0x66121212.toInt()
            "transparent" -> 0x00000000
            else -> 0xCC121212.toInt()
        }

        maxItemsPerRow = prefs.getInt(KEY_OVERLAY_MAX_PER_ROW, DEFAULT_MAX_PER_ROW)
        val effectiveMax = if (maxItemsPerRow <= 0) Int.MAX_VALUE else maxItemsPerRow
        val enabledCount = METRIC_SPECS.count { enabledMetrics[it.id] == true }
        val isMultiRow = (expandMode == MODE_VERTICAL && enabledCount > 0) ||
            (expandMode == MODE_HORIZONTAL && (1 + enabledCount) > effectiveMax)

        val cornerRadius = when (shape) {
            "pill" -> if (isMultiRow) 14f * dp else 999f * dp
            "soft" -> 4f * dp
            "rect" -> 0f
            else -> 8f * dp
        }

        val (padH, padV) = when (paddingStyle) {
            "compact" -> Pair(4f, 2f)
            "relaxed" -> Pair(11f, 6f)
            else -> Pair(7f, 4f)
        }

        if (isTransparent) {
            root.background = null
        } else {
            root.background = GradientDrawable().apply {
                setColor(bgColor)
                this.cornerRadius = cornerRadius
                val strokeColor = if (isPinned) 0x88FFFFFF.toInt() else 0x33FFFFFF.toInt()
                setStroke((1 * dp).toInt(), strokeColor)
            }
        }
        root.setPadding((padH * dp).toInt(), (padV * dp).toInt(), (padH * dp).toInt(), (padV * dp).toInt())
        applyExpandLayout(dp)
    }

    private fun formatTightIconText(raw: String): CharSequence =
        Companion.formatTightIconText(raw, resources.displayMetrics.density)

    private fun detachFromParent(v: View) {
        (v.parent as? android.view.ViewGroup)?.removeView(v)
    }

    private fun applyExpandLayout(dp: Float) {
        val root = rootView ?: return
        val tv = view ?: return
        val sepPadH = (1f * dp).toInt().coerceAtLeast(1)
        val vertGap = (1.5f * dp).toInt().coerceAtLeast(1)

        // Detach all managed views before rebuilding rows
        detachFromParent(tv)
        for (spec in METRIC_SPECS) {
            separatorViews[spec.id]?.let { detachFromParent(it) }
            metricViews[spec.id]?.let { detachFromParent(it) }
        }
        root.removeAllViews()

        when (expandMode) {
            MODE_COLLAPSED -> {
                root.orientation = LinearLayout.HORIZONTAL
                root.gravity = Gravity.CENTER_VERTICAL
                tv.setPadding(0, 0, 0, 0)
                root.addView(tv)
            }
            MODE_HORIZONTAL -> {
                root.orientation = LinearLayout.VERTICAL
                root.gravity = Gravity.START

                val activeItems = ArrayList<Pair<String?, TextView>>()
                activeItems.add(null to tv)
                for (spec in METRIC_SPECS) {
                    if (enabledMetrics[spec.id] == true) {
                        metricViews[spec.id]?.let { activeItems.add(spec.id to it) }
                    }
                }

                // Pack into horizontal rows capped at user-selected maxItemsPerRow (0 = unlimited)
                val effectiveMax = if (maxItemsPerRow <= 0) activeItems.size.coerceAtLeast(1) else maxItemsPerRow
                var idx = 0
                var rowIdx = 0
                while (idx < activeItems.size) {
                    val row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                        gravity = Gravity.CENTER_VERTICAL
                        if (rowIdx > 0) setPadding(0, vertGap, 0, 0)
                    }
                    val end = minOf(idx + effectiveMax, activeItems.size)
                    for (j in idx until end) {
                        val (specId, itemView) = activeItems[j]
                        if (j > idx && specId != null) {
                            separatorViews[specId]?.let { sep ->
                                sep.setPadding(sepPadH, 0, sepPadH, 0)
                                sep.visibility = View.VISIBLE
                                row.addView(sep)
                            }
                        }
                        itemView.setPadding(0, 0, 0, 0)
                        itemView.visibility = View.VISIBLE
                        row.addView(itemView)
                    }
                    root.addView(row)
                    idx = end
                    rowIdx++
                }
            }
            MODE_VERTICAL -> {
                root.orientation = LinearLayout.VERTICAL
                root.gravity = Gravity.START
                tv.setPadding(0, 0, 0, 0)
                root.addView(tv)
                for (spec in METRIC_SPECS) {
                    if (enabledMetrics[spec.id] == true) {
                        // No • separator when expanded downwards
                        metricViews[spec.id]?.let { mv ->
                            mv.setPadding(0, vertGap, 0, 0)
                            mv.visibility = View.VISIBLE
                            root.addView(mv)
                        }
                    }
                }
            }
        }
    }

    // --- Hardware Sensor Readers (on-demand when expanded) ---

    private fun parseBatteryMetrics(suLines: List<String>? = null): Pair<String, String>? {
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

        return Pair(
            String.format(Locale.US, "🔋🌡️ %.1f°C", tempC),
            String.format(Locale.US, "⚡ %.2fW", watts)
        )
    }

    private fun discoverThermalZones(sh: (String) -> List<String>) {
        if (cachedCpuThermalPaths != null && cachedGpuThermalPaths != null && cachedSkinThermalPaths != null) return
        val lines = sh("for z in /sys/class/thermal/thermal_zone*; do echo \"\$z|\$(cat \$z/type 2>/dev/null)\"; done")
        val cpuList = mutableListOf<String>()
        val gpuList = mutableListOf<String>()
        val skinList = mutableListOf<String>()
        for (line in lines) {
            val idx = line.indexOf('|')
            if (idx <= 0) continue
            val path = line.substring(0, idx).trim()
            val type = line.substring(idx + 1).trim().lowercase(Locale.US)
            if (type.startsWith("cpu-") && !type.contains("trip")) {
                cpuList.add("$path/temp")
            } else if (type == "cpu_therm" && cpuList.isEmpty()) {
                cpuList.add("$path/temp")
            }
            if (type.startsWith("gpuss-") || type == "gpu_therm") {
                gpuList.add("$path/temp")
            }
            if (type.contains("skin") || type == "quiet_therm") {
                skinList.add("$path/temp")
            }
        }
        cachedCpuThermalPaths = cpuList
        cachedGpuThermalPaths = gpuList
        cachedSkinThermalPaths = skinList
    }

    private fun sampleExpandedMetrics(sh: (String) -> List<String>): Map<String, String> {
        val result = HashMap<String, String>()

        val needBatTemp = enabledMetrics["bat_temp"] == true
        val needWatts = enabledMetrics["watts"] == true
        val needCpuTemp = enabledMetrics["cpu_temp"] == true
        val needGpuTemp = enabledMetrics["gpu_temp"] == true
        val needSkinTemp = enabledMetrics["skin_temp"] == true
        val needPcbTemp = enabledMetrics["pcb_temp"] == true
        val needCpuUsage = enabledMetrics["cpu_usage"] == true
        val needGpuUsage = enabledMetrics["gpu_usage"] == true
        val needRamUsed = enabledMetrics["ram_used"] == true
        val needRamFree = enabledMetrics["ram_free"] == true
        val needSwapUsed = enabledMetrics["swap_used"] == true
        val needSwapFree = enabledMetrics["swap_free"] == true

        // 1. Battery Temp & Watts
        if (needBatTemp || needWatts) {
            val batLines = sh("cat $BATTERY_UEVENT_PATH 2>/dev/null")
            val metrics = parseBatteryMetrics(batLines)
            if (needBatTemp) result["bat_temp"] = metrics?.first ?: "🔋🌡️ --°C"
            if (needWatts) result["watts"] = metrics?.second ?: "⚡ --W"
        }

        // 2. CPU Temp
        if (needCpuTemp) {
            discoverThermalZones(sh)
            val paths = cachedCpuThermalPaths.orEmpty()
            var maxTemp = -1f
            if (paths.isNotEmpty()) {
                val cmd = "cat ${paths.joinToString(" ")} 2>/dev/null"
                for (line in sh(cmd)) {
                    val v = line.trim().toFloatOrNull() ?: continue
                    val c = if (v > 1000f) v / 1000f else v
                    if (c in 10f..120f && c > maxTemp) maxTemp = c
                }
            }
            result["cpu_temp"] = if (maxTemp > 0f) String.format(Locale.US, "⚙️🌡️ %.0f°C", maxTemp) else "⚙️🌡️ --°C"
        }

        // 3. GPU Temp (matches StatusBarMetrics: gpuss-* thermal zones first, fallback to kgsl)
        if (needGpuTemp) {
            var gpuC = -1f
            discoverThermalZones(sh)
            val paths = cachedGpuThermalPaths.orEmpty()
            if (paths.isNotEmpty()) {
                for (line in sh("cat ${paths.joinToString(" ")} 2>/dev/null")) {
                    val v = line.trim().toFloatOrNull() ?: continue
                    val c = if (v > 1000f) v / 1000f else v
                    if (c in 10f..120f && c > gpuC) gpuC = c
                }
            }
            if (gpuC <= 0f) {
                val kgslTemp = sh("cat /sys/class/kgsl/kgsl-3d0/temp 2>/dev/null").firstOrNull()?.trim()?.toFloatOrNull()
                if (kgslTemp != null) {
                    gpuC = if (kgslTemp > 1000f) kgslTemp / 1000f else kgslTemp
                }
            }
            result["gpu_temp"] = if (gpuC > 0f) String.format(Locale.US, "🎮🌡️ %.0f°C", gpuC) else "🎮🌡️ --°C"
        }

        // 3b. Shell / Skin Temp (matches StatusBarMetrics: board_sensor_temp, fallback to skin/quiet_therm)
        if (needSkinTemp) {
            var skinC = -1f
            val boardRaw = sh("cat /sys/class/thermal/thermal_message/board_sensor_temp 2>/dev/null")
                .firstOrNull()?.trim()?.toFloatOrNull()
            if (boardRaw != null) {
                val c = when {
                    Math.abs(boardRaw) >= 1000f -> boardRaw / 1000f
                    Math.abs(boardRaw) >= 200f -> boardRaw / 10f
                    else -> boardRaw
                }
                if (c in -30f..150f) skinC = c
            }
            if (skinC <= 0f) {
                discoverThermalZones(sh)
                val paths = cachedSkinThermalPaths.orEmpty()
                if (paths.isNotEmpty()) {
                    for (line in sh("cat ${paths.joinToString(" ")} 2>/dev/null")) {
                        val v = line.trim().toFloatOrNull() ?: continue
                        val c = if (v > 1000f) v / 1000f else v
                        if (c in -30f..150f && c > skinC) skinC = c
                    }
                }
            }
            result["skin_temp"] = if (skinC > 0f) String.format(Locale.US, "📱🌡️ %.1f°C", skinC) else "📱🌡️ --°C"
        }

        // 3c. Board / PCB Temp (thermal_zone "batt_temp" = motherboard sensor near SoC, NOT the battery NTC)
        if (needPcbTemp) {
            var pcbC = -1f
            var path = cachedPcbThermalPath
            if (path == null) {
                path = sh("grep -xl '^batt_temp$' /sys/class/thermal/thermal_zone*/type 2>/dev/null").firstOrNull()
                    ?.trim()?.removeSuffix("/type")?.let { "$it/temp" }
                cachedPcbThermalPath = path ?: ""
            }
            if (!path.isNullOrEmpty()) {
                for (line in sh("cat $path 2>/dev/null")) {
                    val v = line.trim().toFloatOrNull() ?: continue
                    val c = when {
                        Math.abs(v) >= 1000f -> v / 1000f
                        Math.abs(v) >= 200f -> v / 10f
                        else -> v
                    }
                    if (c in -30f..150f && c > pcbC) pcbC = c
                }
            }
            result["pcb_temp"] = if (pcbC > 0f) String.format(Locale.US, "🖥️🌡️ %.1f°C", pcbC) else "🖥️🌡️ --°C"
        }

        // 4. CPU Usage % & Peak Freq
        if (needCpuUsage) {
            val statLine = sh("head -n1 /proc/stat 2>/dev/null").firstOrNull().orEmpty()
            var pctStr = "--%"
            val parts = statLine.trim().split(Regex("\\s+"))
            if (parts.size >= 5 && parts[0] == "cpu") {
                val user = parts[1].toLongOrNull() ?: 0L
                val nice = parts[2].toLongOrNull() ?: 0L
                val sys = parts[3].toLongOrNull() ?: 0L
                val idle = parts[4].toLongOrNull() ?: 0L
                val iowait = parts.getOrNull(5)?.toLongOrNull() ?: 0L
                val irq = parts.getOrNull(6)?.toLongOrNull() ?: 0L
                val softirq = parts.getOrNull(7)?.toLongOrNull() ?: 0L
                val steal = parts.getOrNull(8)?.toLongOrNull() ?: 0L
                val idleAll = idle + iowait
                val total = user + nice + sys + idleAll + irq + softirq + steal
                if (prevCpuTotal > 0L && total > prevCpuTotal) {
                    val dTotal = total - prevCpuTotal
                    val dIdle = (idleAll - prevCpuIdle).coerceAtLeast(0L)
                    val pct = (((dTotal - dIdle) * 100.0) / dTotal).coerceIn(0.0, 100.0)
                    pctStr = "${Math.round(pct).toInt()}%"
                }
                prevCpuTotal = total
                prevCpuIdle = idleAll
            }

            var maxKHz = 0L
            for (line in sh("cat /sys/devices/system/cpu/cpu*/cpufreq/scaling_cur_freq 2>/dev/null")) {
                val khz = line.trim().toLongOrNull() ?: continue
                if (khz > maxKHz) maxKHz = khz
            }
            val freqStr = when {
                maxKHz >= 1_000_000L -> String.format(Locale.US, "%.1fG", maxKHz / 1_000_000.0)
                maxKHz > 0L -> "${maxKHz / 1000L}M"
                else -> ""
            }
            result["cpu_usage"] = if (freqStr.isNotEmpty()) "⚙️ $pctStr $freqStr" else "⚙️ $pctStr"
        } else {
            prevCpuTotal = -1L
            prevCpuIdle = -1L
        }

        // 5. GPU Usage % & Freq
        if (needGpuUsage) {
            val busyRaw = sh("cat /sys/class/kgsl/kgsl-3d0/gpu_busy_percentage 2>/dev/null").firstOrNull()?.trim().orEmpty()
            val busyNum = busyRaw.replace("%", "").trim().toIntOrNull()
            val clkMhz = sh("cat /sys/class/kgsl/kgsl-3d0/clock_mhz 2>/dev/null").firstOrNull()?.trim()?.toIntOrNull()
            val pctStr = if (busyNum != null) "${busyNum.coerceIn(0, 100)}%" else "--%"
            val freqStr = when {
                clkMhz != null && clkMhz >= 1000 -> String.format(Locale.US, "%.1fG", clkMhz / 1000.0)
                clkMhz != null && clkMhz > 0 -> "${clkMhz}M"
                else -> ""
            }
            result["gpu_usage"] = if (freqStr.isNotEmpty()) "🎮 $pctStr $freqStr" else "🎮 $pctStr"
        }

        // 6. RAM Used/Left & Virtual RAM (Swap) Used/Left
        if (needRamUsed || needRamFree || needSwapUsed || needSwapFree) {
            val memLines = sh("grep -E '^(MemTotal|MemAvailable|SwapTotal|SwapFree):' /proc/meminfo 2>/dev/null")
            var totalKb = 0L
            var availKb = 0L
            var swapTotalKb = 0L
            var swapFreeKb = 0L
            for (line in memLines) {
                val parts = line.trim().split(Regex("\\s+"))
                if (parts.size >= 2) {
                    val kb = parts[1].toLongOrNull() ?: 0L
                    when {
                        parts[0].startsWith("MemTotal") -> totalKb = kb
                        parts[0].startsWith("MemAvailable") -> availKb = kb
                        parts[0].startsWith("SwapTotal") -> swapTotalKb = kb
                        parts[0].startsWith("SwapFree") -> swapFreeKb = kb
                    }
                }
            }
            if (needRamUsed || needRamFree) {
                if (totalKb > 0L) {
                    val usedGb = (totalKb - availKb).coerceAtLeast(0L) / 1_048_576.0
                    val freeGb = availKb.coerceAtLeast(0L) / 1_048_576.0
                    if (needRamUsed) result["ram_used"] = String.format(Locale.US, "💾 %.1fG", usedGb)
                    if (needRamFree) result["ram_free"] = String.format(Locale.US, "🆓 %.1fG", freeGb)
                } else {
                    if (needRamUsed) result["ram_used"] = "💾 --G"
                    if (needRamFree) result["ram_free"] = "🆓 --G"
                }
            }
            if (needSwapUsed || needSwapFree) {
                if (swapTotalKb > 0L) {
                    val swapUsedGb = (swapTotalKb - swapFreeKb).coerceAtLeast(0L) / 1_048_576.0
                    val swapFreeGb = swapFreeKb.coerceAtLeast(0L) / 1_048_576.0
                    if (needSwapUsed) result["swap_used"] = String.format(Locale.US, "🔄 %.1fG", swapUsedGb)
                    if (needSwapFree) result["swap_free"] = String.format(Locale.US, "♻️ %.1fG", swapFreeGb)
                } else {
                    if (needSwapUsed) result["swap_used"] = "🔄 --G"
                    if (needSwapFree) result["swap_free"] = "♻️ --G"
                }
            }
        }

        return result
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
        metricViews.clear()
        separatorViews.clear()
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
        // Default on first setup: Collapsed (only FPS shown)
        expandMode = prefs.getInt("overlay_expand_mode", MODE_COLLAPSED).coerceIn(MODE_COLLAPSED, MODE_VERTICAL)
        isPinned = prefs.getBoolean("overlay_pinned", false)

        val dm = resources.displayMetrics
        val dp = dm.density
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop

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
            text = formatTightIconText("🎞️ --")
            includeFontPadding = false
            isSingleLine = true
        }
        root.addView(tv)

        metricViews.clear()
        separatorViews.clear()
        for (spec in METRIC_SPECS) {
            val sep = TextView(this).apply {
                text = "•"
                includeFontPadding = false
                isSingleLine = true
                visibility = View.GONE
            }
            root.addView(sep)
            separatorViews[spec.id] = sep

            val mv = TextView(this).apply {
                text = formatTightIconText(spec.placeholder)
                includeFontPadding = false
                isSingleLine = true
                visibility = View.GONE
            }
            root.addView(mv)
            metricViews[spec.id] = mv
        }

        rootView = root
        view = tv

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

        val gestureDetector = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                val anyEnabled = reloadEnabledMetrics()
                if (!anyEnabled) {
                    expandMode = MODE_COLLAPSED
                } else {
                    // Cycle: Collapsed -> Horizontal (with •) -> Vertical (no •) -> Collapsed
                    expandMode = (expandMode + 1) % 3
                }
                prefs.edit().putInt("overlay_expand_mode", expandMode).apply()
                applyOverlayAppearance()
                root.post { adjustPositionRunnable.run() }
                return true
            }

            override fun onDoubleTap(e: MotionEvent): Boolean {
                isPinned = !isPinned
                prefs.edit().putBoolean("overlay_pinned", isPinned).apply()
                applyOverlayAppearance()
                Toast.makeText(
                    this@FpsService,
                    if (isPinned) "Overlay pinned" else "Overlay unpinned",
                    Toast.LENGTH_SHORT
                ).show()
                return true
            }
        })

        // Drag to move (when unpinned) + single-tap expand cycle + double-tap pin/unpin
        var startX = 0; var startY = 0; var touchX = 0f; var touchY = 0f
        var isDragging = false
        root.setOnTouchListener { v, e ->
            gestureDetector.onTouchEvent(e)
            when (e.action) {
                MotionEvent.ACTION_DOWN -> {
                    isDragging = false
                    startX = lp.x; startY = lp.y; touchX = e.rawX; touchY = e.rawY
                }
                MotionEvent.ACTION_MOVE -> {
                    if (isPinned) return@setOnTouchListener true
                    val dx = e.rawX - touchX
                    val dy = e.rawY - touchY
                    if (!isDragging && (dx * dx + dy * dy) > (touchSlop * touchSlop)) {
                        isDragging = true
                        isUserInteracting = true
                        insetsDebounceHandler.removeCallbacks(adjustPositionRunnable)
                    }
                    if (!isDragging) return@setOnTouchListener true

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

                    val targetX = (startX + dx.toInt()).coerceIn(0, maxX)
                    val targetY = (startY + dy.toInt()).coerceIn(minY, maxY)

                    lp.x = targetX
                    lp.y = targetY
                    wm.updateViewLayout(v, lp)
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (isDragging) {
                        isDragging = false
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
            val lastMetricTexts = HashMap<String, String>()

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
                var lastBlockRaw = HashMap<String, Long>() // key -> rawCounter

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
                        lastBlockRaw = HashMap()
                        prevCpuTotal = -1L
                        prevCpuIdle = -1L
                    }

                    Thread.sleep(DEFAULT_INTERVAL_MS)
                    if (!screenOn || !alive) continue

                    val now = SystemClock.elapsedRealtimeNanos()
                    val secs = (now - lastTime) / 1e9
                    lastTime = now
                    // Phone-only frame counter: when an external display (DP/HDMI/USB) is attached,
                    // the legacy global totalFrames mixes both displays. Per-mode totalTimelineFrames
                    // blocks follow mPrimaryFrameRates order; the phone's primary mode (120Hz) is block 0.
                    // Fall back to legacy totalFrames when no phone-only block is found.
                    // SurfaceFlinger timestats dumps one block per display mode and
                    // one per layer. Each mode block carries a displayRefreshRate;
                    // each layer block's per-layer totalFrames / totalTimelineFrames
                    // are its own counters.
                    //
                    // Phone-only FPS that works across devices without hardcoding:
                    // track every counter (keyed by its displayRefreshRate when a mode
                    // block, by its ordinal otherwise) across polls and pick the
                    // counter that advanced the most since the last poll. That is
                    // always the actively-rendering mode on whatever panel is in use
                    // (a 360 Hz vsync panel capped at 120 Hz content: the 360 Hz mode
                    // counter barely moves, the 120 Hz content mode advances at full
                    // speed). No assumption about which rate is "the phone's".
                    //
                    // totalTimelineFrames / totalFrames are 32-bit counters on current
                    // hardware (values well above 65536 observed), so no u16 wrap
                    // correction is applied; a negative delta means the counter set
                    // changed (mode switch / DP connect) and that entry re-seeds.
                    val dumpLines = sh("dumpsys SurfaceFlinger --timestats -dump 2>/dev/null | grep -E '^(displayRefreshRate|renderRate|totalTimelineFrames|totalFrames)'")
                    // Stable key: mode blocks use their displayRefreshRate, layer
                    // blocks use an ordinal ("layer_N"). Counters that repeat the
                    // same rate on different dumps are still distinguishable because
                    // only the *active* one advances, so max-delta picks it either way.
                    val blockCounters = mutableListOf<Pair<String, Long>>()
                    var pendingRefreshRate: String? = null
                    var layerOrdinal = 0
                    for (line in dumpLines) {
                        when {
                            line.startsWith("displayRefreshRate") -> {
                                pendingRefreshRate = line.substringAfter('=', "").substringBefore(' ').trim()
                            }
                            FRAMES_RE.containsMatchIn(line) -> {
                                // totalFrames: first occurrence (before any mode block)
                                // is the global legacy counter; later ones are per-layer.
                                val c = FRAMES_RE.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                                if (c > 0L) {
                                    val key = if (pendingRefreshRate == null) "global" else "layer_$layerOrdinal"
                                    if (pendingRefreshRate != null) layerOrdinal++
                                    blockCounters.add(key to c)
                                }
                            }
                            TIMELINE_FRAMES_RE.containsMatchIn(line) -> {
                                val c = TIMELINE_FRAMES_RE.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                                if (c > 0L) {
                                    val key = pendingRefreshRate?.let { "mode_$it" } ?: "layer_l${layerOrdinal}"
                                    blockCounters.add(key to c)
                                }
                            }
                        }
                    }
                    var currentFrames: Long? = null
                    if (blockCounters.isNotEmpty()) {
                        val prev = lastBlockRaw // key -> rawCounter from previous poll
                        // Delta for each counter; -1 = first poll or new key
                        val deltas = blockCounters.map { (key, raw) ->
                            val old = prev[key] ?: -1L
                            val d = if (old >= 0L && raw >= old) (raw - old) else -1L
                            Triple(key, raw, d)
                        }
                        // The active counter is the one that advanced the most.
                        // First poll: all deltas are -1, seed baselines, report 0.
                        val best = deltas.maxByOrNull { it.third } ?: Triple("none", 0L, -1L)
                        currentFrames = if (best.third < 0L) 0L else best.third.toLong()
                        // Update baseline: keep only keys seen this poll
                        lastBlockRaw = HashMap<String, Long>().apply { putAll(blockCounters) }
                        lastFrames = best.second
                    }
                    val hasBlocks = blockCounters.isNotEmpty()
                    val fpsVal = if (currentFrames != null && secs > 0) currentFrames / secs else null

                    val fpsInt = fpsVal?.let { Math.round(it).toInt() }
                    val fpsStr = fpsInt?.toString() ?: "0"
                    val label = if (!hasBlocks) "no root" else "$fpsStr fps"
                    val overlayLabel = if (!hasBlocks) "no root" else "🎞️ $fpsStr"

                    // Avoid redundant layout/draw invalidations if text is unchanged
                    if (overlayLabel != lastOverlayLabel) {
                        lastOverlayLabel = overlayLabel
                        val formattedOverlay = formatTightIconText(overlayLabel)
                        view?.post { view?.text = formattedOverlay }
                    }

                    // Only sample enabled expanded metrics when expanded (0 I/O when collapsed)
                    var sampledExpanded: Map<String, String>? = null
                    if (expandMode != MODE_COLLAPSED) {
                        val sampled = sampleExpandedMetrics(::sh)
                        sampledExpanded = sampled
                        val changed = HashMap<String, CharSequence>()
                        for ((id, text) in sampled) {
                            if (lastMetricTexts[id] != text) {
                                lastMetricTexts[id] = text
                                changed[id] = formatTightIconText(text)
                            }
                        }
                        if (changed.isNotEmpty()) {
                            mainHandler.post {
                                for ((id, text) in changed) {
                                    metricViews[id]?.text = text
                                }
                            }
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

                    if (hasBlocks && fpsVal != null) {
                        val syncIntent = Intent(ACTION_FPS_UPDATE).apply {
                            setPackage("com.android.systemui")
                            putExtra("fps", fpsStr)
                            sampledExpanded?.forEach { (id, formatted) ->
                                if (id in listOf("bat_temp", "watts", "cpu_temp", "gpu_temp", "skin_temp", "pcb_temp", "ram_free", "ram_used")) {
                                    val plain = formatted.substringAfter(' ').trim()
                                    if (plain.isNotEmpty()) putExtra("metric_$id", plain)
                                }
                            }
                        }
                        sendBroadcast(syncIntent)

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
            }
        }, "hyperfps-reader").apply { start() }
    }
}
