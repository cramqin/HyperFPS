package com.cramqin.hyperfps.hook

import java.io.File
import java.io.FileInputStream
import java.util.Locale
import java.util.Properties

/**
 * Status bar metric layout + sampling (runs inside SystemUI, no root).
 *
 * Layout string format: columns separated by '|', metrics inside a column separated by ','.
 *   "fps"                       -> single column, FPS only (default)
 *   "fps,bat_temp|watts,ram_free" -> 2 columns x 2 rows
 * Max 2 columns, max 2 metrics per column.
 *
 * All values are plain value + unit (no labels / icons). Sensors are read with plain File I/O,
 * which SystemUI (platform_app) is allowed to do for battery uevent, /proc/meminfo and sysfs_thermal.
 */
object StatusBarMetrics {

    const val DEFAULT_LAYOUT = "fps"
    const val MAX_COLUMNS = 2
    const val MAX_PER_COLUMN = 2

    val ALL_IDS = listOf("fps", "bat_temp", "watts", "ram_free", "ram_used", "cpu_temp", "gpu_temp", "skin_temp", "pcb_temp")

    private const val BATTERY_UEVENT_PATH = "/sys/class/power_supply/battery/uevent"
    private const val BOARD_SENSOR_TEMP_PATH = "/sys/class/thermal/thermal_message/board_sensor_temp"
    // Xiaomi board/PCB zone: thermal_zone71 "batt_temp" (motherboard sensor near SoC, NOT the battery NTC)
    private const val PCB_ZONE_TYPE = "batt_temp"

    @Volatile private var cpuZones: List<String>? = null
    @Volatile private var gpuZones: List<String>? = null
    @Volatile private var skinZones: List<String>? = null
    @Volatile private var pcbZone: String? = null

    fun parseLayout(raw: String?): List<List<String>> {
        val src = raw?.trim().orEmpty().ifEmpty { DEFAULT_LAYOUT }
        val used = HashSet<String>()
        val cols = src.split('|').map { col ->
            col.split(',').map { it.trim() }
                .filter { it in ALL_IDS && used.add(it) }
                .take(MAX_PER_COLUMN)
        }.filter { it.isNotEmpty() }.take(MAX_COLUMNS)
        return cols.ifEmpty { listOf(listOf("fps")) }
    }

    fun serializeLayout(cols: List<List<String>>): String =
        cols.filter { it.isNotEmpty() }.joinToString("|") { it.joinToString(",") }.ifEmpty { DEFAULT_LAYOUT }

    fun isDualRow(cols: List<List<String>>): Boolean = cols.any { it.size >= 2 }

    /** Samples only the non-FPS metrics referenced by [needed]. Returns id -> formatted value. */
    fun sample(needed: Set<String>): Map<String, String> {
        val out = HashMap<String, String>()
        if (needed.isEmpty()) return out

        if ("bat_temp" in needed || "watts" in needed) {
            val props = runCatching {
                FileInputStream(BATTERY_UEVENT_PATH).use { Properties().apply { load(it) } }
            }.getOrNull()
            if ("bat_temp" in needed) {
                val t = props?.getProperty("POWER_SUPPLY_TEMP")?.toIntOrNull()
                out["bat_temp"] = if (t != null) String.format(Locale.US, "%.1f°C", t / 10f) else "--°C"
            }
            if ("watts" in needed) {
                val curr = props?.getProperty("POWER_SUPPLY_CURRENT_NOW")?.toLongOrNull()
                val volt = props?.getProperty("POWER_SUPPLY_VOLTAGE_NOW")?.toLongOrNull()
                out["watts"] = if (curr != null && volt != null) {
                    val w = (volt / 1_000_000.0) * (Math.abs(curr) / 1_000_000.0)
                    String.format(Locale.US, "%.2fW", w)
                } else "--W"
            }
        }

        if ("ram_free" in needed || "ram_used" in needed) {
            var total = 0L
            var avail = 0L
            runCatching {
                File("/proc/meminfo").bufferedReader().use { r ->
                    while (true) {
                        val line = r.readLine() ?: break
                        if (line.startsWith("MemTotal:")) total = kb(line)
                        else if (line.startsWith("MemAvailable:")) { avail = kb(line); break }
                    }
                }
            }
            if ("ram_free" in needed) {
                out["ram_free"] = if (total > 0) String.format(Locale.US, "%.1fG", avail / 1_048_576.0) else "--G"
            }
            if ("ram_used" in needed) {
                out["ram_used"] = if (total > 0) String.format(Locale.US, "%.1fG", (total - avail).coerceAtLeast(0) / 1_048_576.0) else "--G"
            }
        }

        if ("cpu_temp" in needed || "gpu_temp" in needed || "skin_temp" in needed || "pcb_temp" in needed) {
            discoverZones()
            if ("cpu_temp" in needed) {
                out["cpu_temp"] = maxTemp(cpuZones.orEmpty())?.let { String.format(Locale.US, "%.0f°C", it) } ?: "--°C"
            }
            if ("gpu_temp" in needed) {
                out["gpu_temp"] = maxTemp(gpuZones.orEmpty())?.let { String.format(Locale.US, "%.0f°C", it) } ?: "--°C"
            }
            if ("skin_temp" in needed) {
                val t = readTemp(BOARD_SENSOR_TEMP_PATH) ?: maxTemp(skinZones.orEmpty())
                out["skin_temp"] = t?.let { String.format(Locale.US, "%.1f°C", it) } ?: "--°C"
            }
            if ("pcb_temp" in needed) {
                val p = discoverPcbZone()
                val t = p?.let { readTemp(it) }
                out["pcb_temp"] = t?.let { String.format(Locale.US, "%.1f°C", it) } ?: "--°C"
            }
        }
        return out
    }

    private fun kb(line: String): Long =
        line.substringAfter(':').trim().substringBefore(' ').toLongOrNull() ?: 0L

    private fun discoverPcbZone(): String? {
        pcbZone?.let { return it }
        if (pcbZone == "") return null
        val dir = File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") }
            ?.firstOrNull { z ->
                runCatching { File(z, "type").readText().trim() == PCB_ZONE_TYPE }.getOrDefault(false)
            }
        pcbZone = dir?.let { File(it, "temp").absolutePath } ?: ""
        return dir?.let { File(it, "temp").absolutePath }
    }

    private fun discoverZones() {
        if (cpuZones != null) return
        val cpu = ArrayList<String>()
        val gpu = ArrayList<String>()
        val skin = ArrayList<String>()
        val dirs = File("/sys/class/thermal").listFiles { f -> f.name.startsWith("thermal_zone") }.orEmpty()
        for (dir in dirs) {
            val type = runCatching { File(dir, "type").readText().trim().lowercase(Locale.US) }.getOrNull() ?: continue
            val temp = File(dir, "temp").absolutePath
            when {
                // Real CPU core sensors only; "cpu-hw-trip-*" are fixed 95°C trip thresholds, not readings
                type.startsWith("cpu-") && !type.contains("trip") -> cpu.add(temp)
                type.startsWith("gpuss-") || type == "gpu_therm" -> gpu.add(temp)
                type.contains("skin") || type == "quiet_therm" -> skin.add(temp)
            }
        }
        if (cpu.isEmpty()) {
            dirs.firstOrNull { runCatching { File(it, "type").readText().trim() == "cpu_therm" }.getOrDefault(false) }
                ?.let { cpu.add(File(it, "temp").absolutePath) }
        }
        gpuZones = gpu
        skinZones = skin
        cpuZones = cpu
    }

    private fun maxTemp(paths: List<String>): Float? {
        var max: Float? = null
        for (p in paths) {
            val t = readTemp(p) ?: continue
            if (max == null || t > max) max = t
        }
        return max
    }

    private fun readTemp(path: String): Float? {
        val raw = runCatching { File(path).bufferedReader().use { it.readLine()?.trim() } }.getOrNull()
            ?.toFloatOrNull() ?: return null
        val abs = Math.abs(raw)
        val c = when {
            abs >= 1000f -> raw / 1000f
            abs >= 200f -> raw / 10f
            else -> raw
        }
        return if (c in -30f..150f) c else null
    }
}
