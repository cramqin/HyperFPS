package com.cramqin.hyperfps.hook

import android.annotation.SuppressLint
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Message
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.TextView
import io.github.libxposed.api.XposedInterface
import io.github.libxposed.api.XposedModule
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.CopyOnWriteArrayList

/**
 * SystemUI Hook (libxposed API 102):
 * Injects a real-time FPS readout into HyperOS Status Bar.
 *
 * Architecture (HyperCeiler Native Style):
 * - Right Side: Integrated natively as a StatusBarIconHolder ("fps_info", type 92) into StatusBarIconList,
 *   StatusBarIconController, and IconManager. Instantiates native NetworkSpeedView widgets.
 *   - Native screen-on / AOD fade-in (zero early pop-in)
 *   - Native lockscreen-to-unlocked crossfade (zero 500ms disappear flicker)
 *   - Automatic Quick Status Bar / QS Header support via QuickStatusBarHeader's IconManager
 *   - Automatically ordered to the leftmost position relative to battery info and network speed
 *   - Zero layout collision with HyperCeiler battery info ("battery_info", type 91)
 * - Left Side: Container injection into startSideContainer / next to Clock
 * - Color Sync: Clock text color & alpha synchronization
 * - Sampling: Autonomous 2.0s SurfaceFlinger timestats sampling
 */
object StatusBarFpsHook {

    private const val TAG = "HyperFPS"
    private const val SLOT_NAME = "fps_info"
    private const val ICON_TYPE = 92

    private const val ACTION_CONFIG_CHANGED = "com.cramqin.hyperfps.ACTION_CONFIG_CHANGED"
    private const val ACTION_FPS_UPDATE = "com.cramqin.hyperfps.ACTION_FPS_UPDATE"
    private const val ACTION_STATUSBAR_ACK = "com.cramqin.hyperfps.ACTION_STATUSBAR_ACK"
    private const val ACTION_PING = "com.cramqin.hyperfps.ACTION_PING"
    private const val ACTION_PONG = "com.cramqin.hyperfps.ACTION_PONG"
    private const val ACTION_APP_PAUSED = "com.cramqin.hyperfps.ACTION_APP_PAUSED"
    private const val MSG_WORKER_TICK = 200021
    private const val STATUSBAR_POLL_INTERVAL_MS = 2000L

    private const val TAG_LEFT = "hyperfps_statusbar_left"
    private const val TAG_RIGHT = "hyperfps_statusbar_right"
    private const val TAG_FPS_ICON_KEY = 0x7f090000 + 1092
    private const val TAG_NETWORK_SPEED_NUMBER = "network_speed_number"
    private const val TAG_NETWORK_SPEED_UNIT = "network_speed_unit"

    private const val FIELD_CONTAINER = "mContainer"
    private const val FIELD_NETWORK_SPEED_NUMBER_TEXT = "mNetworkSpeedNumberText"
    private const val FIELD_NETWORK_SPEED_UNIT_TEXT = "mNetworkSpeedUnitText"
    private const val FIELD_VISIBLE_BY_CONTROLLER = "mVisibleByController"
    private const val FIELD_M_CLOCK_VIEW = "mClockView"

    private const val PKG_SYSTEMUI = "com.android.systemui"
    private const val ID_CLOCK = "clock"
    private const val STYLE_NETWORK_SPEED_NUMBER = "TextAppearance.StatusBar.NetWorkSpeedNumber"
    private const val STYLE_CLOCK = "TextAppearance.StatusBar.Clock"

    private val leftViews = CopyOnWriteArrayList<View>()
    private val rightViews = CopyOnWriteArrayList<View>()
    private val clockCache = Collections.synchronizedMap(WeakHashMap<View, WeakReference<TextView>>())
    @Volatile private var cachedClockRef: WeakReference<TextView>? = null
    @Volatile private var appContextRef: WeakReference<Context>? = null
    @Volatile private var receiverRegistered = false
    @Volatile private var isDozingOrScreenOff = false
    @Volatile private var isSystemIconAreaHidden = false
    @Volatile private var isAppInForeground = false

    @Volatile private var isEnabled = true
    @Volatile private var currentPosition = "right"
    @Volatile private var statusBarFontSize = 11f
    @Volatile private var statusBarBold = true
    @Volatile private var statusBarMarginLeft = 2
    @Volatile private var statusBarMarginRight = 3
    @Volatile private var statusBarVerticalOffset = 0
    @Volatile private var statusBarFont = "default"
    @Volatile private var statusBarCustomFontPath = ""
    @Volatile private var cachedCustomTypeface: Typeface? = null
    @Volatile private var lastCustomFontPath: String? = null
    @Volatile private var lastFpsText = "0"
    @Volatile private var statusBarLayout = StatusBarMetrics.DEFAULT_LAYOUT
    @Volatile private var statusBarDualFontSize = 8f
    @Volatile private var lastMetricValues: Map<String, String> = emptyMap()
    private val lastOverlayMetricSyncTimes = java.util.concurrent.ConcurrentHashMap<String, Long>()
    private const val TAG_COL1 = "hyperfps_col1"
    private const val TAG_COL2 = "hyperfps_col2"
    private const val COLUMN_GAP_DP = 4f
    @Volatile private var cachedMiBoldTf: Typeface? = null
    @Volatile private var cachedMiNormalTf: Typeface? = null
    @Volatile private var miTfChecked = false

    private var workerThread: HandlerThread? = null
    private var workerHandler: Handler? = null
    private val mainHandler = Handler(Looper.getMainLooper())
    @Volatile private var lastTimestatsEnableTime = 0L
    @Volatile private var lastOverlaySyncTime = 0L

    private val FRAMES_RE = Regex("""totalFrames\s*=\s*(\d+)""")
    private val TIMELINE_FRAMES_RE = Regex("""totalTimelineFrames\s*=\s*(\d+)""")

    private fun resolveMiStatusBarTypeface(bold: Boolean): Typeface? {
        if (!miTfChecked) {
            miTfChecked = true
            val candidates = listOf(
                "/system/fonts/MiSansVF.ttf",
                "/system/fonts/MiLanProVF.ttf",
                "/product/fonts/MiSansVF.ttf"
            )
            val fontFile = candidates.firstOrNull { java.io.File(it).exists() }
            if (fontFile != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                cachedMiBoldTf = runCatching {
                    Typeface.Builder(fontFile).setFontVariationSettings("'wght' 650").build()
                }.getOrNull()
                cachedMiNormalTf = runCatching {
                    Typeface.Builder(fontFile).setFontVariationSettings("'wght' 500").build()
                }.getOrNull()
            }
            if (cachedMiBoldTf == null) {
                cachedMiBoldTf = runCatching { Typeface.create("mipro-bold", Typeface.BOLD) }.getOrNull()
            }
            if (cachedMiNormalTf == null) {
                cachedMiNormalTf = runCatching { Typeface.create("mipro-medium", Typeface.NORMAL) }.getOrNull()
            }
        }
        return if (bold) cachedMiBoldTf else cachedMiNormalTf
    }

    private fun resolveStatusBarTypeface(): Typeface {
        val weight = if (statusBarBold) 700 else 400
        if (statusBarCustomFontPath.isNotBlank()) {
            if (statusBarCustomFontPath != lastCustomFontPath) {
                lastCustomFontPath = statusBarCustomFontPath
                cachedCustomTypeface = runCatching {
                    val f = java.io.File(statusBarCustomFontPath)
                    if (f.exists() && f.canRead()) {
                        Typeface.createFromFile(f)
                    } else null
                }.getOrNull()
            }
            val custom = cachedCustomTypeface
            if (custom != null) {
                return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    Typeface.create(custom, weight, false)
                } else {
                    Typeface.create(custom, if (statusBarBold) Typeface.BOLD else Typeface.NORMAL)
                }
            }
        }

        val fontKey = statusBarFont.lowercase()
        if (fontKey == "default") {
            resolveMiStatusBarTypeface(statusBarBold)?.let { return it }
        }

        val base = when (fontKey) {
            "mono", "monospace" -> Typeface.MONOSPACE
            "sans", "sans-serif" -> Typeface.SANS_SERIF
            "serif" -> Typeface.SERIF
            else -> Typeface.DEFAULT
        }
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            Typeface.create(base, weight, false)
        } else {
            Typeface.create(base, if (statusBarBold) Typeface.BOLD else Typeface.NORMAL)
        }
    }

    fun init(module: XposedModule, classLoader: ClassLoader) {
        Log.i(TAG, "StatusBarFpsHook initializing (HyperCeiler native StatusBarIconController architecture)")

        // 1. Initial preferences
        loadInitialPrefs(module)

        // 2. Early broadcast receiver registration
        setupApplicationHook(module, classLoader)

        // 3. Right side native hooks (StatusBarIconList + StatusBarIconController + IconManager + NetworkSpeedView)
        val nsvCls = findClass("com.android.systemui.statusbar.views.NetworkSpeedView", classLoader)
        if (nsvCls != null) {
            setupNetworkSpeedViewHooks(module, nsvCls)
            setupRightSideHooks(module, classLoader, nsvCls)
        } else {
            Log.e(TAG, "NetworkSpeedView class not found in SystemUI")
        }

        // 4. Left side container hook (near Clock)
        setupLeftStatusBarContainer(module, classLoader)

        // 5. Clock color & alpha synchronization
        setupClockColorSync(module, classLoader)

        // 6. Background sampling worker
        startSamplingWorker()

        // 7. System Icon Area visibility (MiuiCollapsedStatusBarFragment show/hide)
        setupSystemIconAreaVisibility(module, classLoader)

        // 8. Doze / AOD state listener
        setupDozeListener(module, classLoader)
    }

    private fun loadInitialPrefs(module: XposedModule) {
        var loaded = false

        // Strategy 1: JSON file from internal files dir
        runCatching {
            val jsonFile = java.io.File("/data/user/0/com.cramqin.hyperfps/files/hyperfps_config.json")
            if (jsonFile.exists() && jsonFile.canRead()) {
                val json = org.json.JSONObject(jsonFile.readText())
                applyJsonConfig(json)
                loaded = true
                Log.i(TAG, "Loaded config from internal files JSON: enabled=$isEnabled, pos=$currentPosition")
            }
        }

        // Strategy 2: Shared prefs XML
        if (!loaded) {
            runCatching {
                val xmlFile = java.io.File("/data/user/0/com.cramqin.hyperfps/shared_prefs/hyperfps_prefs.xml")
                if (xmlFile.exists() && xmlFile.canRead()) {
                    applyXmlConfig(xmlFile.readText())
                    loaded = true
                    Log.i(TAG, "Loaded config from shared_prefs XML: enabled=$isEnabled, pos=$currentPosition")
                }
            }
        }

        // Strategy 3: RemotePreferences via libxposed module
        runCatching {
            val remotePrefs = module.getRemotePreferences("hyperfps_prefs")
            if (remotePrefs != null) {
                isEnabled = remotePrefs.getBoolean("statusbar_enabled", isEnabled)
                currentPosition = remotePrefs.getString("statusbar_position", currentPosition) ?: currentPosition
                statusBarFontSize = remotePrefs.getFloat("statusbar_font_size", statusBarFontSize)
                statusBarBold = remotePrefs.getBoolean("statusbar_bold", statusBarBold)
                statusBarMarginLeft = remotePrefs.getInt("statusbar_margin_left", statusBarMarginLeft)
                statusBarMarginRight = remotePrefs.getInt("statusbar_margin_right", statusBarMarginRight)
                statusBarVerticalOffset = remotePrefs.getInt("statusbar_vertical_offset", statusBarVerticalOffset)
                statusBarFont = remotePrefs.getString("statusbar_font", statusBarFont) ?: statusBarFont
                statusBarCustomFontPath = remotePrefs.getString("statusbar_custom_font_path", statusBarCustomFontPath) ?: statusBarCustomFontPath
                statusBarLayout = remotePrefs.getString("statusbar_layout", statusBarLayout) ?: statusBarLayout
                statusBarDualFontSize = remotePrefs.getFloat("statusbar_dual_font_size", statusBarDualFontSize)
                Log.i(TAG, "Merged remotePrefs: enabled=$isEnabled, pos=$currentPosition, layout=$statusBarLayout")
            }
        }

        if (isEnabled) lastTimestatsEnableTime = 0L
    }

    private fun applyJsonConfig(json: org.json.JSONObject) {
        isEnabled = json.optBoolean("statusbar_enabled", isEnabled)
        currentPosition = json.optString("statusbar_position", currentPosition)
        statusBarFontSize = json.optDouble("statusbar_font_size", statusBarFontSize.toDouble()).toFloat()
        statusBarBold = json.optBoolean("statusbar_bold", statusBarBold)
        statusBarMarginLeft = json.optInt("statusbar_margin_left", statusBarMarginLeft)
        statusBarMarginRight = json.optInt("statusbar_margin_right", statusBarMarginRight)
        statusBarVerticalOffset = json.optInt("statusbar_vertical_offset", statusBarVerticalOffset)
        statusBarFont = json.optString("statusbar_font", statusBarFont)
        statusBarCustomFontPath = json.optString("statusbar_custom_font_path", statusBarCustomFontPath)
        statusBarLayout = json.optString("statusbar_layout", statusBarLayout)
        statusBarDualFontSize = json.optDouble("statusbar_dual_font_size", statusBarDualFontSize.toDouble()).toFloat()
    }

    private fun applyXmlConfig(xml: String) {
        Regex("""<boolean name="statusbar_enabled" value="(\w+)" />""").find(xml)?.let {
            isEnabled = it.groupValues[1].toBoolean()
        }
        Regex("""<string name="statusbar_position">(.*?)</string>""").find(xml)?.let {
            currentPosition = it.groupValues[1]
        }
        Regex("""<float name="statusbar_font_size" value="(.*?)" />""").find(xml)?.let {
            it.groupValues[1].toFloatOrNull()?.let { size -> statusBarFontSize = size }
        }
        Regex("""<float name="statusbar_dual_font_size" value="(.*?)" />""").find(xml)?.let {
            it.groupValues[1].toFloatOrNull()?.let { size -> statusBarDualFontSize = size }
        }
        Regex("""<boolean name="statusbar_bold" value="(\w+)" />""").find(xml)?.let {
            statusBarBold = it.groupValues[1].toBoolean()
        }
        Regex("""<string name="statusbar_font">(.*?)</string>""").find(xml)?.let {
            statusBarFont = it.groupValues[1]
        }
        Regex("""<string name="statusbar_layout">(.*?)</string>""").find(xml)?.let {
            statusBarLayout = it.groupValues[1]
        }
    }

    private fun setupApplicationHook(module: XposedModule, classLoader: ClassLoader) {
        val appCls = findClass("android.app.Application", classLoader) ?: return
        for (m in appCls.declaredMethods.filter { it.name == "onCreate" && it.parameterTypes.isEmpty() }) {
            hookMethod(module, m) { chain ->
                val res = chain.proceed()
                (chain.thisObject as? Context)?.let { registerReceiverWithContext(it) }
                res
            }
        }
    }

    private fun registerReceiverWithContext(context: Context) {
        val appContext = runCatching { context.applicationContext }.getOrNull() ?: context
        appContextRef = WeakReference(appContext)
        if (receiverRegistered) return
        val pm = appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
        if (pm != null && !pm.isInteractive) {
            isDozingOrScreenOff = true
        }
        val filter = IntentFilter().apply {
            addAction(ACTION_CONFIG_CHANGED)
            addAction(ACTION_FPS_UPDATE)
            addAction(ACTION_PING)
            addAction(ACTION_APP_PAUSED)
            addAction(Intent.ACTION_SCREEN_OFF)
            addAction(Intent.ACTION_SCREEN_ON)
            addAction(Intent.ACTION_USER_PRESENT)
        }
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(ctx: Context?, intent: Intent?) {
                when (intent?.action) {
                    Intent.ACTION_SCREEN_OFF -> {
                        isDozingOrScreenOff = true
                        isAppInForeground = false
                        pauseSamplingWorker()
                        updateVisibilities()
                    }
                    Intent.ACTION_SCREEN_ON -> {
                        val km = ctx?.getSystemService(Context.KEYGUARD_SERVICE) as? android.app.KeyguardManager
                        if (km != null && km.isKeyguardLocked) {
                            isSystemIconAreaHidden = true
                        }
                        if (isDozingOrScreenOff) {
                            isDozingOrScreenOff = false
                        }
                        resumeSamplingWorker()
                        updateVisibilities()
                    }
                    Intent.ACTION_USER_PRESENT -> {
                        isDozingOrScreenOff = false
                        isSystemIconAreaHidden = false
                        resumeSamplingWorker()
                        updateVisibilities()
                    }
                    ACTION_PING -> {
                        isAppInForeground = true
                        val pongIntent = Intent(ACTION_PONG).apply {
                            setPackage("com.cramqin.hyperfps")
                            if (isEnabled && lastFpsText != "--") {
                                putExtra("fps", lastFpsText)
                            }
                        }
                        runCatching { ctx?.sendBroadcast(pongIntent) }
                    }
                    ACTION_APP_PAUSED -> {
                        isAppInForeground = false
                    }
                    ACTION_CONFIG_CHANGED -> {
                        val prevEnabled = isEnabled
                        isEnabled = intent.getBooleanExtra("enabled", isEnabled)
                        currentPosition = intent.getStringExtra("position") ?: currentPosition
                        statusBarFontSize = intent.getFloatExtra("font_size", statusBarFontSize)
                        statusBarBold = intent.getBooleanExtra("bold", statusBarBold)
                        statusBarMarginLeft = intent.getIntExtra("margin_left", statusBarMarginLeft)
                        statusBarMarginRight = intent.getIntExtra("margin_right", statusBarMarginRight)
                        statusBarVerticalOffset = intent.getIntExtra("vertical_offset", statusBarVerticalOffset)
                        statusBarFont = intent.getStringExtra("font") ?: statusBarFont
                        statusBarCustomFontPath = intent.getStringExtra("custom_font_path") ?: statusBarCustomFontPath
                        statusBarLayout = intent.getStringExtra("layout") ?: statusBarLayout
                        statusBarDualFontSize = intent.getFloatExtra("dual_font_size", statusBarDualFontSize)
                        if (isEnabled && !prevEnabled) {
                            lastTimestatsEnableTime = 0L
                        }
                        if (isEnabled && !isDozingOrScreenOff) {
                            resumeSamplingWorker()
                        } else {
                            pauseSamplingWorker()
                        }
                        Log.i(TAG, "Config updated: enabled=$isEnabled, pos=$currentPosition, size=$statusBarFontSize, dual=$statusBarDualFontSize, layout=$statusBarLayout")
                        applyStyleAndLayout()
                        updateVisibilities()
                    }
                    ACTION_FPS_UPDATE -> {
                        val fps = intent.getStringExtra("fps")
                        if (!fps.isNullOrEmpty()) {
                            val syncNow = SystemClock.elapsedRealtime()
                            lastOverlaySyncTime = syncNow
                            val merged = HashMap(lastMetricValues)
                            var anyMetric = false
                            for (id in StatusBarMetrics.ALL_IDS) {
                                if (id == "fps") continue
                                val v = intent.getStringExtra("metric_$id")
                                if (!v.isNullOrEmpty()) {
                                    merged[id] = v
                                    lastOverlayMetricSyncTimes[id] = syncNow
                                    anyMetric = true
                                }
                            }
                            if (anyMetric) lastMetricValues = merged
                            if (isEnabled) {
                                mainHandler.post { updateFpsText(fps) }
                            }
                            val ackIntent = Intent(ACTION_STATUSBAR_ACK).apply {
                                setPackage("com.cramqin.hyperfps")
                                putExtra("fps", fps)
                            }
                            runCatching { ctx?.sendBroadcast(ackIntent) }
                        }
                    }
                }
            }
        }
        runCatching {
            if (Build.VERSION.SDK_INT >= 33) {
                appContext.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
            } else {
                appContext.registerReceiver(receiver, filter)
            }
            receiverRegistered = true
            Log.i(TAG, "Broadcast receiver registered")
        }.onFailure {
            Log.e(TAG, "Failed to register broadcast receiver", it)
        }
    }

    // --- Right Side Native Integration Hooks (HyperCeiler Architecture) ---

    private fun isCustomFpsIcon(view: View): Boolean {
        return view.getTag(TAG_FPS_ICON_KEY) == ICON_TYPE || TAG_RIGHT == view.tag || rightViews.contains(view)
    }

    private fun setupNetworkSpeedViewHooks(module: XposedModule, nsvCls: Class<*>) {
        // 1. getSlot() -> return SLOT_NAME ("fps_info")
        for (m in nsvCls.declaredMethods.filter { it.name == "getSlot" && it.parameterTypes.isEmpty() }) {
            hookMethod(module, m) { chain ->
                val nsView = chain.thisObject as? View
                if (nsView != null && isCustomFpsIcon(nsView)) {
                    SLOT_NAME
                } else {
                    chain.proceed()
                }
            }
        }

        // 2. setVisibleState(state)
        for (m in nsvCls.declaredMethods.filter { it.name == "setVisibleState" && it.parameterTypes.size == 1 }) {
            hookMethod(module, m) { chain ->
                val nsView = chain.thisObject as? View
                if (nsView != null && isCustomFpsIcon(nsView)) {
                    val state = chain.args[0] as? Int ?: 0
                    val visible = state != 2
                    val cols = StatusBarMetrics.parseLayout(statusBarLayout)
                    val col1 = nsView.findViewWithTag<TextView>(TAG_COL1)
                        ?: (getField(nsView, FIELD_NETWORK_SPEED_NUMBER_TEXT) as? TextView)
                        ?: (nsView as? TextView)
                    val col2 = nsView.findViewWithTag<TextView>(TAG_COL2)
                    col1?.visibility = if (visible) View.VISIBLE else View.GONE
                    col2?.visibility = if (visible && cols.size >= 2) View.VISIBLE else View.GONE
                    null
                } else {
                    chain.proceed()
                }
            }
        }

        // 3. Block external setNetworkSpeed calls from overwriting FPS with null/speed
        for (m in nsvCls.declaredMethods.filter { it.name == "setNetworkSpeed" }) {
            hookMethod(module, m) { chain ->
                val nsView = chain.thisObject as? View
                if (nsView != null && isCustomFpsIcon(nsView)) {
                    null
                } else {
                    chain.proceed()
                }
            }
        }

        // 4. Theme / Resource / Font / Attach updates
        for (m in nsvCls.declaredMethods.filter {
            it.name in listOf("onDensityOrFontScaleChanged", "onMiuiThemeChanged", "onAttachedToWindow", "onConfigurationChanged") ||
                it.name.startsWith("updateResources")
        }) {
            hookMethod(module, m) { chain ->
                val res = chain.proceed()
                val nsView = chain.thisObject as? View
                if (nsView != null && isCustomFpsIcon(nsView)) {
                    val lp = nsView.layoutParams ?: LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
                    initStatusbarFpsIcon(nsView.context, lp, nsView)
                    nsView.post {
                        val postLp = nsView.layoutParams ?: LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        initStatusbarFpsIcon(nsView.context, postLp, nsView)
                    }
                }
                res
            }
        }

        // 5. Dark / Light tint changes
        for (m in nsvCls.declaredMethods.filter {
            it.name in listOf("onDarkChanged", "onLightDarkTintChanged", "onDarkChangedWithContrast")
        }) {
            hookMethod(module, m) { chain ->
                val res = chain.proceed()
                val nsView = chain.thisObject as? View
                if (nsView != null && isCustomFpsIcon(nsView)) {
                    syncColorWithClock(nsView)
                }
                res
            }
        }
    }

    private fun setupRightSideHooks(module: XposedModule, classLoader: ClassLoader, nsvCls: Class<*>) {
        setupStatusBarIconList(module, classLoader)
        setupNetworkSpeedController(module, classLoader)
        setupStatusBarIconControllerImpl(module, classLoader)
        setupIconManager(module, classLoader, nsvCls)
    }

    private fun setupStatusBarIconList(module: XposedModule, classLoader: ClassLoader) {
        // HyperOS 4.0: CentralSurfacesDependenciesModule_ProvideStatusBarIconListFactory
        val factoryCls = findClass("com.android.systemui.statusbar.dagger.CentralSurfacesDependenciesModule_ProvideStatusBarIconListFactory", classLoader)
        if (factoryCls != null) {
            for (m in factoryCls.declaredMethods.filter { it.name == "provideStatusBarIconList" }) {
                hookMethod(module, m) { chain ->
                    val result = chain.proceed()
                    if (result != null) {
                        setupOS4Slots(result)
                    }
                    result
                }
            }
        }

        // Pre-OS4 / AOSP: StatusBarIconList constructor
        val sbiListCls = findClass("com.android.systemui.statusbar.phone.ui.StatusBarIconList", classLoader)
            ?: findClass("com.android.systemui.statusbar.phone.StatusBarIconList", classLoader)
        if (sbiListCls != null) {
            for (ctor in sbiListCls.declaredConstructors.filter { it.parameterTypes.size == 1 && it.parameterTypes[0] == Array<String>::class.java }) {
                hookConstructor(module, ctor) { chain ->
                    val slots = chain.args[0] as? Array<String>
                    if (slots != null) {
                        val slotList = ArrayList(slots.toList())
                        slotList.remove(SLOT_NAME)
                        // Index 0 guarantees leftmost position before both battery_info and network_speed
                        slotList.add(0, SLOT_NAME)
                        chain.args[0] = slotList.toTypedArray()
                    }
                    chain.proceed()
                }
            }
        }
    }

    private fun setupOS4Slots(statusBarIconList: Any) {
        runCatching {
            // Ensure slot object exists
            callMethod(statusBarIconList, "findOrInsertSlot", SLOT_NAME)

            val slots = getField(statusBarIconList, "mSlots") as? MutableList<Any> ?: return
            val fpsSlot = slots.firstOrNull { (getField(it, "mName") as? String) == SLOT_NAME } ?: return
            val currentIdx = slots.indexOf(fpsSlot)
            if (currentIdx != 0) {
                slots.remove(fpsSlot)
                // Index 0 guarantees leftmost position before both HyperCeiler battery_info and stock network_speed
                slots.add(0, fpsSlot)
                Log.i(TAG, "OS4 status bar slots: $SLOT_NAME moved to leftmost index 0 (was $currentIdx)")
            }
        }.onFailure {
            Log.w(TAG, "setupOS4Slots failed", it)
        }
    }

    private fun setupNetworkSpeedController(module: XposedModule, classLoader: ClassLoader) {
        val nscCls = findClass("com.android.systemui.statusbar.policy.NetworkSpeedController", classLoader) ?: return
        for (ctor in nscCls.declaredConstructors) {
            hookConstructor(module, ctor) { chain ->
                val res = chain.proceed()
                val iconController = getField(chain.thisObject, "mStatusBarIconController")
                if (iconController != null) {
                    registerIconToController(classLoader, iconController)
                }
                res
            }
        }
    }

    private fun registerIconToController(classLoader: ClassLoader, iconController: Any) {
        // Re-verify slot order before registering icon (handles any module load order vs HyperCeiler)
        getField(iconController, "mStatusBarIconList")?.let { setupOS4Slots(it) }

        runCatching {
            callMethod(iconController, "setIcon", null, SLOT_NAME, 0)
        }.onFailure {
            runCatching {
                val slotIndex = callMethod(iconController, "getSlotIndex", SLOT_NAME) as? Int ?: 0
                val sbHolderCls = findClass("com.android.systemui.statusbar.phone.StatusBarIconHolder", classLoader)
                if (sbHolderCls != null) {
                    val holder = sbHolderCls.declaredConstructors.firstOrNull { it.parameterTypes.isEmpty() }?.newInstance()
                    if (holder != null) {
                        setField(holder, "type", ICON_TYPE)
                        setField(holder, "mType", ICON_TYPE)
                        callMethod(iconController, "setIcon", slotIndex, holder)
                    }
                }
            }
        }
    }

    private fun setupStatusBarIconControllerImpl(module: XposedModule, classLoader: ClassLoader) {
        val sbicImplCls = findClass("com.android.systemui.statusbar.phone.ui.StatusBarIconControllerImpl", classLoader)
            ?: findClass("com.android.systemui.statusbar.phone.StatusBarIconControllerImpl", classLoader)
            ?: return

        for (m in sbicImplCls.declaredMethods.filter { it.name == "setIcon" && it.parameterTypes.size == 2 }) {
            hookMethod(module, m) { chain ->
                val slotName = chain.args[0] as? String
                if (slotName == SLOT_NAME) {
                    val iconHolder = chain.args[1]
                    if (iconHolder != null) {
                        setField(iconHolder, "type", ICON_TYPE)
                        setField(iconHolder, "mType", ICON_TYPE)
                    }
                }
                chain.proceed()
            }
        }
    }

    private fun setupIconManager(module: XposedModule, classLoader: ClassLoader, nsvCls: Class<*>) {
        val iconManagerCls = findClass("com.android.systemui.statusbar.phone.ui.IconManager", classLoader)
            ?: findClass("com.android.systemui.statusbar.phone.StatusBarIconController\$IconManager", classLoader)
            ?: return

        for (m in iconManagerCls.declaredMethods.filter { it.name == "addHolder" && it.parameterTypes.size == 4 }) {
            hookMethod(module, m) { chain ->
                val iconHolder = chain.args[3]
                if (iconHolder != null) {
                    val type = (getField(iconHolder, "type") as? Int)
                        ?: (getField(iconHolder, "mType") as? Int)
                        ?: -1
                    if (type == ICON_TYPE) {
                        return@hookMethod handleIconManagerAddHolder(chain, nsvCls)
                    }
                }
                chain.proceed()
            }
        }
    }

    private fun handleIconManagerAddHolder(chain: XposedInterface.Chain, nsvCls: Class<*>): View {
        val mContext = getField(chain.thisObject, "mContext") as Context
        val lp = runCatching { callMethod(chain.thisObject, "onCreateLayoutParams") as LinearLayout.LayoutParams }
            .getOrElse { LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT) }
        val mGroup = getField(chain.thisObject, "mGroup") as ViewGroup
        val existing = mGroup.findViewWithTag<View>(TAG_RIGHT)
        if (existing != null) {
            if (!rightViews.contains(existing)) {
                rightViews.add(existing)
            }
            return existing
        }
        val iconView = createStatusbarFpsIcon(nsvCls, mContext, lp)
        val index = (chain.args[0] as? Int ?: 0).coerceIn(0, mGroup.childCount)
        mGroup.addView(iconView, index)
        rightViews.add(iconView)
        Log.i(TAG, "Added native NetworkSpeedView to IconManager group (childCount=${mGroup.childCount})")
        updateVisibilities()
        return iconView
    }

    private fun createStatusbarFpsIcon(
        nsvCls: Class<*>,
        mContext: Context,
        lp: ViewGroup.LayoutParams
    ): View {
        val constructors = nsvCls.declaredConstructors
        val constructor = constructors.firstOrNull { it.parameterTypes.size == 1 && it.parameterTypes[0] == Context::class.java }
            ?: constructors.firstOrNull { it.parameterTypes.size == 2 }
            ?: constructors.first()
        constructor.isAccessible = true

        val iconView = if (constructor.parameterTypes.size == 1) {
            constructor.newInstance(mContext) as ViewGroup
        } else {
            constructor.newInstance(mContext, null) as ViewGroup
        }

        iconView.tag = TAG_RIGHT
        iconView.setTag(TAG_FPS_ICON_KEY, ICON_TYPE)
        iconView.layoutParams = lp
        (iconView as? LinearLayout)?.let {
            it.orientation = LinearLayout.HORIZONTAL
            it.gravity = Gravity.CENTER_VERTICAL
        }

        val col1 = TextView(mContext).apply {
            tag = TAG_COL1
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
            gravity = Gravity.CENTER
            includeFontPadding = false
            fontFeatureSettings = "tnum"
            text = lastFpsText
        }
        iconView.addView(col1)

        val col2 = TextView(mContext).apply {
            tag = TAG_COL2
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
            gravity = Gravity.CENTER
            includeFontPadding = false
            fontFeatureSettings = "tnum"
            visibility = View.GONE
        }
        iconView.addView(col2)

        val unit = TextView(mContext).apply {
            tag = TAG_NETWORK_SPEED_UNIT
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, 0)
            visibility = View.GONE
            isSingleLine = true
        }
        iconView.addView(unit)

        setField(iconView, FIELD_CONTAINER, col1)
        setField(iconView, FIELD_NETWORK_SPEED_NUMBER_TEXT, col1)
        setField(iconView, FIELD_NETWORK_SPEED_UNIT_TEXT, unit)
        setField(iconView, FIELD_VISIBLE_BY_CONTROLLER, true)
        setField(iconView, "mNetworkSpeedNumber", lastFpsText)
        setField(iconView, "mNetworkSpeedUnit", "")

        runCatching {
            iconView.javaClass.declaredMethods.filter { it.name.startsWith("updateResources") }.forEach {
                it.isAccessible = true
                it.invoke(iconView)
            }
        }

        initStatusbarFpsIcon(mContext, lp, iconView)
        iconView.post {
            val postLp = iconView.layoutParams ?: lp
            initStatusbarFpsIcon(iconView.context, postLp, iconView)
        }
        return iconView
    }

    private fun resolveMetricValue(id: String): String {
        if (id == "fps") return lastFpsText
        return lastMetricValues[id] ?: when (id) {
            "bat_temp", "cpu_temp", "gpu_temp", "skin_temp", "pcb_temp" -> "--°C"
            "watts" -> "--W"
            "ram_free", "ram_used" -> "--G"
            else -> "--"
        }
    }

    private fun formatColumnText(colIds: List<String>): String {
        return colIds.joinToString("\n") { resolveMetricValue(it) }
    }

    private fun applyColumnsStyleAndText(container: View, applyTextAppearance: Boolean) {
        val ctx = container.context ?: return
        val res = ctx.resources
        val density = res.displayMetrics?.density ?: 2.75f
        val cols = StatusBarMetrics.parseLayout(statusBarLayout)
        val tf = resolveStatusBarTypeface()
        val leftMarginPx = (statusBarMarginLeft * density).toInt()
        val rightMarginPx = (statusBarMarginRight * density).toInt()
        val colGapPx = (COLUMN_GAP_DP * density).toInt()
        val transY = statusBarVerticalOffset * density

        (container as? LinearLayout)?.let {
            it.orientation = LinearLayout.HORIZONTAL
            it.gravity = Gravity.CENTER_VERTICAL
        }

        val col1 = container.findViewWithTag<TextView>(TAG_COL1)
            ?: (getField(container, FIELD_NETWORK_SPEED_NUMBER_TEXT) as? TextView)
            ?: (container as? TextView)
            ?: return
        val col2 = container.findViewWithTag<TextView>(TAG_COL2)

        val styleId = if (applyTextAppearance) {
            res.getIdentifier(STYLE_CLOCK, "style", PKG_SYSTEMUI).takeIf { it != 0 }
                ?: res.getIdentifier(STYLE_NETWORK_SPEED_NUMBER, "style", PKG_SYSTEMUI)
        } else 0

        fun styleCol(tv: TextView, colIds: List<String>, padStart: Int, padEnd: Int) {
            if (styleId != 0) runCatching { tv.setTextAppearance(styleId) }
            val twoLines = colIds.size >= 2
            tv.typeface = tf
            tv.includeFontPadding = false
            tv.fontFeatureSettings = "tnum"
            tv.isSingleLine = !twoLines
            tv.maxLines = if (twoLines) 2 else 1
            if (twoLines) {
                tv.setLineSpacing(0f, 0.86f)
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, statusBarDualFontSize)
            } else {
                tv.setLineSpacing(0f, 1.0f)
                tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, statusBarFontSize)
            }
            // True geometric centering: with includeFontPadding off and a <1.0 line-spacing
            // multiplier, the 0.86 multiplier compresses the inter-line gap below the
            // 1.0 baseline gap, pulling line 2 upward and making the 2-line ink block
            // read top-biased inside its centered line-space box. Shift the block down
            // by half the saved inter-line gap so Vertical Offset 0 lands on the bar's
            // geometric center; the user offset still nudges from that centered position.
            // Single-line columns use multiplier 1.0 (no saved gap), so no correction.
            var centeringTransY = transY
            if (twoLines) {
                val savedGap = (tv.textSize * (1.0f - tv.lineSpacingMultiplier))
                val shiftDown = savedGap / 2.0f
                if (shiftDown > 0.5f) {
                    centeringTransY = transY + shiftDown
                }
            }
            tv.translationX = 0f
            tv.translationY = centeringTransY
            tv.gravity = Gravity.CENTER
            tv.setPaddingRelative(padStart, 0, padEnd, 0)
            tv.text = formatColumnText(colIds)
        }

        val hasCol2 = cols.size >= 2 && col2 != null
        styleCol(col1, cols[0], leftMarginPx, if (hasCol2) 0 else rightMarginPx)
        col1.visibility = View.VISIBLE
        if (col2 != null) {
            if (hasCol2) {
                styleCol(col2, cols[1], colGapPx, rightMarginPx)
                col2.visibility = View.VISIBLE
            } else {
                col2.visibility = View.GONE
            }
        }
        syncColorWithClock(container)
    }

    private fun initStatusbarFpsIcon(
        mContext: Context,
        lp: ViewGroup.LayoutParams,
        iconView: View
    ) {
        applyColumnsStyleAndText(iconView, applyTextAppearance = true)
    }

    // --- Left Side Container Hook ---

    private fun setupLeftStatusBarContainer(module: XposedModule, classLoader: ClassLoader) {
        val controllerCls = findClass("com.android.systemui.statusbar.phone.PhoneStatusBarViewController", classLoader)
        if (controllerCls != null) {
            for (m in controllerCls.declaredMethods.filter { it.name == "onViewAttached" && it.parameterTypes.isEmpty() }) {
                hookMethod(module, m) { chain ->
                    val res = chain.proceed()
                    val controller = chain.thisObject
                    val statusBarView = (getField(controller, "mView") as? ViewGroup)
                        ?: (getField(controller, "phoneStatusBarView") as? ViewGroup)
                        ?: (chain.thisObject as? ViewGroup)
                    val clockView = (getField(controller, "clock") as? View) ?: (getField(controller, FIELD_M_CLOCK_VIEW) as? View)
                    val startSide = getField(controller, "startSideContainer") as? ViewGroup
                    val context = statusBarView?.context ?: clockView?.context ?: startSide?.context

                    if (context != null) {
                        registerReceiverWithContext(context)
                        val resIds = context.resources
                        val clockId = resIds.getIdentifier(ID_CLOCK, "id", PKG_SYSTEMUI)
                        val resolvedClock = clockView ?: if (clockId != 0 && statusBarView != null) statusBarView.findViewById(clockId) else null
                        val leftContainer = startSide ?: (resolvedClock?.parent as? ViewGroup)
                        injectToLeftContainer(context, leftContainer, resolvedClock)
                    }
                    res
                }
            }
        }

        for (fName in listOf("com.android.systemui.statusbar.phone.MiuiCollapsedStatusBarFragment", "com.android.systemui.statusbar.phone.CollapsedStatusBarFragment")) {
            val fCls = findClass(fName, classLoader) ?: continue
            for (m in fCls.declaredMethods.filter { (it.name == "initMiuiViewsOnViewCreated" || it.name == "onViewCreated") && it.parameterTypes.isNotEmpty() }) {
                hookMethod(module, m) { chain ->
                    val res = chain.proceed()
                    val fragment = chain.thisObject
                    val rootView = chain.args.getOrNull(0) as? View
                    val context = rootView?.context ?: runCatching { fragment.javaClass.getMethod("getContext").invoke(fragment) as? Context }.getOrNull()
                    if (context != null) {
                        registerReceiverWithContext(context)
                        val resIds = context.resources
                        val clockId = resIds.getIdentifier(ID_CLOCK, "id", PKG_SYSTEMUI)
                        val clockView = (getField(fragment, FIELD_M_CLOCK_VIEW) as? View) ?: if (clockId != 0 && rootView != null) rootView.findViewById(clockId) else null
                        val leftContainer = clockView?.parent as? ViewGroup
                        injectToLeftContainer(context, leftContainer, clockView)
                    }
                    res
                }
            }
        }

        // 3. MiuiPhoneStatusBarView / PhoneStatusBarView
        for (vName in listOf("com.android.systemui.statusbar.phone.MiuiPhoneStatusBarView", "com.android.systemui.statusbar.phone.PhoneStatusBarView")) {
            val vCls = findClass(vName, classLoader) ?: continue
            for (m in vCls.declaredMethods.filter { (it.name == "onFinishInflate" || it.name == "onAttachedToWindow") && it.parameterTypes.isEmpty() }) {
                hookMethod(module, m) { chain ->
                    val res = chain.proceed()
                    val view = chain.thisObject as? ViewGroup ?: return@hookMethod res
                    view.post {
                        val context = view.context ?: return@post
                        registerReceiverWithContext(context)
                        val clockId = view.resources.getIdentifier(ID_CLOCK, "id", PKG_SYSTEMUI)
                        val clockView = if (clockId != 0) view.findViewById<View>(clockId) else null
                        val leftContainer = (clockView?.parent as? ViewGroup)
                        if (leftContainer != null) {
                            injectToLeftContainer(context, leftContainer, clockView)
                        }
                    }
                    res
                }
            }
        }
    }

    private fun injectToLeftContainer(
        context: Context,
        targetContainer: ViewGroup?,
        clockView: View?
    ) {
        val container = targetContainer ?: return
        // Never inject into keyguard / lockscreen / QS header containers (prevents overlapping carrier text / duplicates)
        var check: View? = container
        while (check != null) {
            val clsName = check.javaClass.name
            val resName = runCatching {
                if (check.id != View.NO_ID) check.resources.getResourceEntryName(check.id) else ""
            }.getOrDefault("")
            if (clsName.contains("Keyguard", ignoreCase = true) ||
                resName.contains("keyguard", ignoreCase = true) ||
                clsName.contains("Header", ignoreCase = true)
            ) {
                return
            }
            check = check.parent as? View
        }

        val existing = container.findViewWithTag<View>(TAG_LEFT)
        if (existing != null) {
            if (!leftViews.contains(existing)) leftViews.add(existing)
            syncColorWithClock(existing)
            applyStyleToView(existing)
            return
        }

        val lp = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
        val fpsView = createFpsTextView(context, lp).apply { tag = TAG_LEFT }

        val index = if (clockView != null && clockView.parent === container) {
            (container.indexOfChild(clockView) + 1).coerceIn(0, container.childCount)
        } else {
            container.childCount
        }
        container.addView(fpsView, index)
        leftViews.add(fpsView)
        syncColorWithClock(fpsView)
        Log.i(TAG, "Injected $TAG_LEFT into left container at index $index")
        updateVisibilities()
    }

    private fun createFpsTextView(context: Context, lp: ViewGroup.LayoutParams): View {
        val box = LinearLayout(context).apply {
            id = View.generateViewId()
            layoutParams = lp
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            alpha = 1.0f
        }
        val col1 = TextView(context).apply {
            tag = TAG_COL1
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
            gravity = Gravity.CENTER
            includeFontPadding = false
            fontFeatureSettings = "tnum"
            setTextColor(Color.WHITE)
            text = lastFpsText
        }
        val col2 = TextView(context).apply {
            tag = TAG_COL2
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT).apply {
                gravity = Gravity.CENTER_VERTICAL
            }
            gravity = Gravity.CENTER
            includeFontPadding = false
            fontFeatureSettings = "tnum"
            setTextColor(Color.WHITE)
            visibility = View.GONE
        }
        box.addView(col1)
        box.addView(col2)
        applyColumnsStyleAndText(box, applyTextAppearance = true)
        return box
    }

    private fun applyStyleAndLayout() {
        mainHandler.post {
            for (v in leftViews) applyStyleToView(v)
            for (v in rightViews) {
                val lp = v.layoutParams ?: LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
                initStatusbarFpsIcon(v.context, lp, v)
            }
        }
    }

    private fun applyStyleToView(view: View) {
        applyColumnsStyleAndText(view, applyTextAppearance = false)
        view.requestLayout()
    }

    private fun setupClockColorSync(module: XposedModule, classLoader: ClassLoader) {
        val clockClasses = listOf(
            "com.android.systemui.statusbar.views.MiuiClock",
            "com.android.systemui.statusbar.views.MiuiStatusBarClock",
            "com.android.systemui.statusbar.policy.Clock"
        )
        val methods = listOf("setTextColor", "setTextColorDark", "updateClockColor", "onDarkChanged", "setTextDark", "updateTime")

        for (clsName in clockClasses) {
            val cls = findClass(clsName, classLoader) ?: continue
            for (mName in methods) {
                for (m in cls.declaredMethods.filter { it.name == mName }) {
                    hookMethod(module, m) { chain ->
                        val res = chain.proceed()
                        val clock = chain.thisObject as? TextView
                        if (clock != null) {
                            mainHandler.post {
                                cachedClockRef = WeakReference(clock)
                                for (v in leftViews) syncColorWithClock(v, clock)
                                for (v in rightViews) syncColorWithClock(v, clock)
                            }
                        }
                        res
                    }
                }
            }
        }
    }

    private fun setupSystemIconAreaVisibility(module: XposedModule, classLoader: ClassLoader) {
        val fragmentClasses = listOf(
            "com.android.systemui.statusbar.phone.MiuiCollapsedStatusBarFragment",
            "com.android.systemui.statusbar.phone.CollapsedStatusBarFragment"
        )
        for (fName in fragmentClasses) {
            val fCls = findClass(fName, classLoader) ?: continue
            for (m in fCls.declaredMethods.filter { it.name == "showSystemIconArea" && it.parameterTypes.size == 1 }) {
                hookMethod(module, m) { chain ->
                    val res = chain.proceed()
                    mainHandler.post {
                        if (isSystemIconAreaHidden) {
                            isSystemIconAreaHidden = false
                            updateVisibilities()
                        }
                    }
                    res
                }
            }
            for (m in fCls.declaredMethods.filter { it.name == "hideSystemIconArea" && it.parameterTypes.size == 1 }) {
                hookMethod(module, m) { chain ->
                    val res = chain.proceed()
                    mainHandler.post {
                        if (!isSystemIconAreaHidden) {
                            isSystemIconAreaHidden = true
                            updateVisibilities()
                        }
                    }
                    res
                }
            }
        }
    }

    private fun setupDozeListener(module: XposedModule, classLoader: ClassLoader) {
        val sscCls = findClass("com.android.systemui.statusbar.SysuiStatusBarStateController", classLoader)
            ?: findClass("com.android.systemui.statusbar.StatusBarStateControllerImpl", classLoader)
            ?: return

        for (m in sscCls.declaredMethods.filter { it.name == "setIsDozing" }) {
            hookMethod(module, m) { chain ->
                val res = chain.proceed()
                val dozing = chain.args.getOrNull(0) as? Boolean ?: false
                if (dozing) {
                    mainHandler.post {
                        if (!isDozingOrScreenOff) {
                            isDozingOrScreenOff = true
                            pauseSamplingWorker()
                            updateVisibilities()
                        }
                    }
                }
                res
            }
        }
        for (m in sscCls.declaredMethods.filter { it.name == "setDozeAmount" }) {
            hookMethod(module, m) { chain ->
                val res = chain.proceed()
                val amount = (chain.args.getOrNull(0) as? Number)?.toFloat() ?: 0f
                if (amount >= 0.99f && !isDozingOrScreenOff) {
                    mainHandler.post {
                        isDozingOrScreenOff = true
                        pauseSamplingWorker()
                        updateVisibilities()
                    }
                } else if (amount <= 0.05f && isDozingOrScreenOff) {
                    mainHandler.post {
                        isDozingOrScreenOff = false
                        resumeSamplingWorker()
                        updateVisibilities()
                    }
                }
                res
            }
        }
    }

    private fun syncColorWithClock(view: View, clockView: TextView? = null) {
        val col1 = view.findViewWithTag<TextView>(TAG_COL1)
            ?: (getField(view, FIELD_NETWORK_SPEED_NUMBER_TEXT) as? TextView)
            ?: (view as? TextView) ?: return
        val col2 = view.findViewWithTag<TextView>(TAG_COL2)
        val tf = resolveStatusBarTypeface()
        col1.typeface = tf
        col2?.typeface = tf

        val clock = clockView ?: findCachedClock(view)
        if (clock != null) {
            val colors = clock.textColors
            val curColor = clock.currentTextColor
            if (colors != null) {
                col1.setTextColor(colors)
                col2?.setTextColor(colors)
            } else if (curColor != 0) {
                col1.setTextColor(curColor)
                col2?.setTextColor(curColor)
            } else {
                col1.setTextColor(Color.WHITE)
                col2?.setTextColor(Color.WHITE)
            }
            // Only mirror clock.alpha for left-side views; right-side views are managed natively by IconManager
            // so left-side clock fades during heads-up notifications / HyperIsland won't blink right-side FPS.
            if (view.tag == TAG_LEFT && clock.visibility == View.VISIBLE) {
                val clockAlpha = clock.alpha
                if (java.lang.Math.abs(view.alpha - clockAlpha) > 0.01f) {
                    view.alpha = clockAlpha
                }
            }
        } else {
            col1.setTextColor(Color.WHITE)
            col2?.setTextColor(Color.WHITE)
        }
    }

    private fun findCachedClock(iconView: View): TextView? {
        val container = iconView.parent as? ViewGroup ?: return cachedClockRef?.get()
        synchronized(clockCache) {
            clockCache[iconView]?.get()?.let { cached ->
                if (cached.isAttachedToWindow) return cached
                clockCache.remove(iconView)
            }

            var p: View? = container
            while (p != null) {
                val clockId = p.resources?.getIdentifier(ID_CLOCK, "id", PKG_SYSTEMUI) ?: 0
                if (clockId != 0) {
                    val clock = p.findViewById<TextView>(clockId)
                    if (clock != null) {
                        clockCache[iconView] = WeakReference(clock)
                        return clock
                    }
                }
                p = p.parent as? View
            }
            return cachedClockRef?.get()
        }
    }

    private fun updateVisibilities() {
        mainHandler.post {
            val showLeft = isEnabled && currentPosition == "left" && !isDozingOrScreenOff && !isSystemIconAreaHidden
            for (v in leftViews) {
                v.visibility = if (showLeft) View.VISIBLE else View.GONE
                if (showLeft) {
                    v.alpha = 1.0f
                    applyColumnsStyleAndText(v, applyTextAppearance = false)
                }
            }

            val showRight = isEnabled && currentPosition == "right" && !isDozingOrScreenOff
            for (v in rightViews) {
                runCatching {
                    callMethod(v, "setVisibilityByController", showRight)
                }.onFailure {
                    v.visibility = if (showRight) View.VISIBLE else View.GONE
                }
            }
        }
    }

    /**
     * The geometric-centering correction that [applyColumnsStyleAndText] applies to a
     * 2-line column so the ink block lands on the bar's true center when Vertical
     * Offset is 0. The 0.86 line-spacing multiplier saves `size*(1-mult)` of gap
     * between the two lines and pulls line 2 up, so half that saved gap is shifted
     * down to recenter. Mirrors the inline formula in [styleCol] so the text-update
     * path and the style path agree. Returns 0f for single-line columns (mult = 1.0).
     */
    private fun twoLineCenteringCorrection(tv: TextView): Float {
        val twoLines = tv.maxLines >= 2 && tv.textSize > 0f
        if (!twoLines) return 0f
        // Mirror of the inline correction in applyColumnsStyleAndText's styleCol:
        // half the inter-line gap saved by the <1.0 multiplier, moved down to recenter.
        val savedGap = tv.textSize * (1.0f - tv.lineSpacingMultiplier)
        val shiftDown = savedGap / 2.0f
        return if (shiftDown > 0.5f) shiftDown else 0f
    }

    private fun updateStatusBarDisplay() {
        val cols = StatusBarMetrics.parseLayout(statusBarLayout)
        val col1Text = formatColumnText(cols[0])
        val col2Text = if (cols.size >= 2) formatColumnText(cols[1]) else null

        for (v in leftViews) {
            val c1 = v.findViewWithTag<TextView>(TAG_COL1) ?: (v as? TextView)
            val c2 = v.findViewWithTag<TextView>(TAG_COL2)
            c1?.text = col1Text
            if (c2 != null) {
                if (col2Text != null) {
                    c2.text = col2Text
                    if (c2.visibility != View.VISIBLE) c2.visibility = View.VISIBLE
                } else if (c2.visibility != View.GONE) {
                    c2.visibility = View.GONE
                }
            }
            syncColorWithClock(v)
        }
        for (v in rightViews) {
            val c1 = v.findViewWithTag<TextView>(TAG_COL1)
                ?: (getField(v, FIELD_NETWORK_SPEED_NUMBER_TEXT) as? TextView)
                ?: (v as? TextView)
            val c2 = v.findViewWithTag<TextView>(TAG_COL2)
            setField(v, "mNetworkSpeedNumber", col1Text)
            if (c1 != null) {
                c1.text = col1Text
                val dm = c1.resources?.displayMetrics
                if (dm != null) {
                    val expectedSp = if (cols[0].size >= 2) statusBarDualFontSize else statusBarFontSize
                    val expectedPx = TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_SP, expectedSp, dm)
                    if (java.lang.Math.abs(c1.textSize - expectedPx) > 0.5f) {
                        val lp = v.layoutParams ?: LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        initStatusbarFpsIcon(v.context, lp, v)
                    } else {
                        val expectedTransY = statusBarVerticalOffset * dm.density + twoLineCenteringCorrection(c1)
                        if (java.lang.Math.abs(c1.translationY - expectedTransY) > 0.5f) {
                            c1.translationY = expectedTransY
                            c2?.translationY = expectedTransY
                        }
                    }
                }
            }
            if (c2 != null) {
                if (col2Text != null) {
                    c2.text = col2Text
                    if (c2.visibility != View.VISIBLE) {
                        val lp = v.layoutParams ?: LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.MATCH_PARENT)
                        initStatusbarFpsIcon(v.context, lp, v)
                    }
                } else if (c2.visibility != View.GONE) {
                    c2.visibility = View.GONE
                }
            }
            syncColorWithClock(v)
        }
    }

    private fun updateFpsText(fps: String) {
        val safeFps = fps.trim().takeIf { it.isNotEmpty() && it != "null" && it != "--" } ?: "0"
        lastFpsText = safeFps
        updateStatusBarDisplay()
    }

    // --- Autonomous SurfaceFlinger Timestats & Metric Polling Worker ---

    private fun pauseSamplingWorker() {
        workerHandler?.removeMessages(MSG_WORKER_TICK)
    }

    private fun resumeSamplingWorker() {
        val h = workerHandler ?: return
        if (isEnabled && !isDozingOrScreenOff) {
            h.removeMessages(MSG_WORKER_TICK)
            h.sendEmptyMessage(MSG_WORKER_TICK)
        }
    }

    private fun startSamplingWorker() {
        if (workerThread != null) return
        val thread = HandlerThread("HyperFpsStatusWorker").apply { start() }
        workerThread = thread
        workerHandler = object : Handler(thread.looper) {
            private var lastSampleTime = 0L
            private var lastTotalFrames = -1L
            // key -> rawCounter from the previous poll, for per-counter deltas
            private var lastBlockRaw = HashMap<String, Long>()

            override fun handleMessage(msg: Message) {
                if (msg.what == MSG_WORKER_TICK) {
                    if (!isEnabled || isDozingOrScreenOff) {
                        lastTotalFrames = -1L
                        lastBlockRaw = HashMap()
                        return
                    }
                    val nextDelay = sampleFpsAndReschedule()
                    removeMessages(MSG_WORKER_TICK)
                    if (isEnabled && !isDozingOrScreenOff) {
                        sendEmptyMessageDelayed(MSG_WORKER_TICK, nextDelay)
                    }
                }
            }

            private fun sampleFpsAndReschedule(): Long {
                val now = SystemClock.elapsedRealtime()

                if (!isEnabled || isDozingOrScreenOff) {
                    lastTotalFrames = -1L
                    lastBlockRaw = HashMap()
                    lastSampleTime = now
                    return STATUSBAR_POLL_INTERVAL_MS
                }

                val cols = StatusBarMetrics.parseLayout(statusBarLayout)
                val allMetrics = cols.flatten().toSet()
                val nonFpsMetrics = (allMetrics - "fps").filter { id ->
                    now - (lastOverlayMetricSyncTimes[id] ?: 0L) >= 3000L
                }.toSet()
                var updatedAny = false

                if (nonFpsMetrics.isNotEmpty()) {
                    val fresh = StatusBarMetrics.sample(nonFpsMetrics)
                    val merged = HashMap(lastMetricValues)
                    merged.putAll(fresh)
                    lastMetricValues = merged
                    updatedAny = true
                }

                // If overlay service is active and pushed an update recently (< 3.0s ago), rely on it for FPS
                val needLocalFps = ("fps" in allMetrics) && (now - lastOverlaySyncTime >= 3000L)
                if (!needLocalFps) {
                    if (updatedAny) {
                        mainHandler.post { updateStatusBarDisplay() }
                    }
                    return STATUSBAR_POLL_INTERVAL_MS
                }

                try {
                    ensureTimestatsEnabled()
                    // Track each counter (keyed by displayRefreshRate or layer ordinal)
                    // across polls and pick the one that advanced the most since the
                    // last poll — the actively-rendering mode, on any panel.
                    // totalTimelineFrames values are 32-bit on current hardware.
                    val blockCounters = readBlockValues()
                    if (!blockCounters.isNullOrEmpty()) {
                        val prev = lastBlockRaw // key -> rawCounter from previous poll
                        val deltas = blockCounters.map { (key, raw) ->
                            val old = prev[key] ?: -1L
                            val d = if (old >= 0L && raw >= old) (raw - old) else -1L
                            Triple(key, raw, d)
                        }
                        // The active counter is the one that advanced the most.
                        // First poll: all deltas are -1, seed baselines, report 0.
                        val best = deltas.maxByOrNull { it.third } ?: Triple("none", 0L, -1L)
                        val dFrames = if (best.third < 0L) 0L else best.third.toLong()
                        lastBlockRaw = HashMap<String, Long>().apply { putAll(blockCounters) }
                        if (lastTotalFrames > 0L && lastSampleTime > 0L) {
                            val dtSec = (now - lastSampleTime) / 1000.0
                            if (dtSec >= 0.8 && dtSec <= 5.0) {
                                if (dFrames in 0L..(360.0 * dtSec * 4).toLong()) {
                                    val computedFps = (dFrames / dtSec).coerceIn(0.0, 360.0)
                                    val fpsStr = Math.round(computedFps).toInt().toString()
                                    mainHandler.post { updateFpsText(fpsStr) }
                                    updatedAny = false
                                    // Only send IPC broadcast when MainActivity is actively in foreground
                                    if (isAppInForeground) {
                                        appContextRef?.get()?.let { ctx ->
                                            val syncIntent = Intent(ACTION_STATUSBAR_ACK).apply {
                                                setPackage("com.cramqin.hyperfps")
                                                putExtra("fps", fpsStr)
                                            }
                                            runCatching { ctx.sendBroadcast(syncIntent) }
                                        }
                                    }
                                }
                            }
                        }
                        lastTotalFrames = best.second
                        lastSampleTime = now
                    } else {
                        lastBlockRaw = HashMap()
                        lastTotalFrames = -1L
                        lastSampleTime = now
                    }
                } catch (e: Exception) {
                    Log.e(TAG, "StatusBarFpsHook worker error", e)
                }
                if (updatedAny) {
                    mainHandler.post { updateStatusBarDisplay() }
                }
                return STATUSBAR_POLL_INTERVAL_MS
            }
        }
        if (isEnabled && !isDozingOrScreenOff) {
            workerHandler?.sendEmptyMessage(MSG_WORKER_TICK)
        }
    }

    private fun ensureTimestatsEnabled() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastTimestatsEnableTime > 20000L) {
            lastTimestatsEnableTime = now
            runCatching {
                ProcessBuilder("dumpsys", "SurfaceFlinger", "--timestats", "-enable").start().waitFor()
            }
        }
    }

    /**
     * Read all per-mode / per-layer frame counters from a single timestats dump.
     *
     * Each counter gets a stable key: mode blocks are keyed by their
     * displayRefreshRate (e.g. "mode_120"), per-layer totalFrames by an ordinal
     * ("layer_0"), the leading global totalFrames as "global". Keys are stable
     * across polls while the mode set is unchanged, so the caller can compute
     * per-counter deltas and pick the one that advanced the most — the actively
     * rendering mode, regardless of which rate that is on this device.
     *
     * totalTimelineFrames / totalFrames are 32-bit counters on current hardware
     * (values well above 65536 observed), so no u16 wrap correction is needed.
     */
    private fun readBlockValues(): List<Pair<String, Long>>? {
        return try {
            val proc = ProcessBuilder("dumpsys", "SurfaceFlinger", "--timestats", "-dump").start()
            val reader = proc.inputStream.bufferedReader()
            var line: String?
            val counters = mutableListOf<Pair<String, Long>>()
            var pendingRefreshRate: String? = null
            var layerOrdinal = 0
            while (true) {
                line = reader.readLine() ?: break
                when {
                    line.startsWith("displayRefreshRate") -> {
                        pendingRefreshRate = line.substringAfter('=', "").substringBefore(' ').trim()
                    }
                    TIMELINE_FRAMES_RE.containsMatchIn(line) -> {
                        val c = TIMELINE_FRAMES_RE.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                        if (c > 0L) {
                            val key = pendingRefreshRate?.let { "mode_$it" } ?: "layer_l$layerOrdinal"
                            counters.add(key to c)
                        }
                    }
                    FRAMES_RE.containsMatchIn(line) -> {
                        val c = FRAMES_RE.find(line)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
                        if (c > 0L) {
                            val key = if (pendingRefreshRate == null) "global" else "layer_$layerOrdinal"
                            if (pendingRefreshRate != null) layerOrdinal++
                            counters.add(key to c)
                        }
                    }
                }
            }
            proc.destroy()
            counters
        } catch (_: Exception) {
            null
        }
    }

    // --- Helper Utilities ---

    private fun findClass(name: String, classLoader: ClassLoader): Class<*>? = runCatching {
        Class.forName(name, false, classLoader)
    }.getOrNull()

    private fun hookMethod(
        module: XposedModule,
        method: Method,
        callback: (chain: XposedInterface.Chain) -> Any?
    ) {
        runCatching {
            method.isAccessible = true
            module.hook(method).intercept { chain ->
                callback(chain)
            }
        }.onFailure {
            Log.w(TAG, "Failed hooking method ${method.declaringClass.name}#${method.name}: ${it.message}")
        }
    }

    private fun hookConstructor(
        module: XposedModule,
        constructor: Constructor<*>,
        callback: (chain: XposedInterface.Chain) -> Any?
    ) {
        runCatching {
            constructor.isAccessible = true
            module.hook(constructor).intercept { chain ->
                callback(chain)
            }
        }.onFailure {
            Log.w(TAG, "Failed hooking constructor ${constructor.declaringClass.name}: ${it.message}")
        }
    }

    private fun getField(obj: Any, fieldName: String): Any? {
        var cls: Class<*>? = obj.javaClass
        while (cls != null && cls != Any::class.java) {
            val f = runCatching { cls.getDeclaredField(fieldName).apply { isAccessible = true } }.getOrNull()
            if (f != null) return f.get(obj)
            cls = cls.superclass
        }
        return null
    }

    private fun setField(obj: Any, fieldName: String, value: Any?) {
        var cls: Class<*>? = obj.javaClass
        while (cls != null && cls != Any::class.java) {
            val f = runCatching { cls.getDeclaredField(fieldName).apply { isAccessible = true } }.getOrNull()
            if (f != null) {
                f.set(obj, value)
                return
            }
            cls = cls.superclass
        }
    }

    private fun callMethod(
        obj: Any,
        methodName: String,
        vararg args: Any?
    ): Any? {
        var cls: Class<*>? = obj.javaClass
        while (cls != null && cls != Any::class.java) {
            val m = runCatching {
                cls.declaredMethods.firstOrNull { it.name == methodName && it.parameterTypes.size == args.size }?.apply { isAccessible = true }
            }.getOrNull()
            if (m != null) return runCatching { m.invoke(obj, *args) }.getOrNull()
            cls = cls.superclass
        }
        return null
    }
}
