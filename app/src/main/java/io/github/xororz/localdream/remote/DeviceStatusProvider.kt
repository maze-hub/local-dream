package io.github.xororz.localdream.remote

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import java.io.File
import java.util.concurrent.TimeUnit
import org.json.JSONObject

data class CpuTimes(val total: Long, val idle: Long)

object CpuUsageCalculator {
    fun parseProcStat(line: String): CpuTimes? {
        val fields = line.trim().split(Regex("\\s+"))
        if (fields.firstOrNull() != "cpu" || fields.size < 5) return null
        val values = fields.drop(1).map { it.toLongOrNull() ?: return null }
        val idle = values[3] + values.getOrElse(4) { 0L }
        return CpuTimes(total = values.sum(), idle = idle)
    }

    fun usagePercent(previous: CpuTimes?, current: CpuTimes?): Float? {
        if (previous == null || current == null) return null
        val totalDelta = current.total - previous.total
        val busyDelta = (current.total - current.idle) - (previous.total - previous.idle)
        if (totalDelta <= 0L || busyDelta < 0L) return null
        return (busyDelta.toFloat() * 100f / totalDelta).coerceIn(0f, 100f)
    }

    fun parseToyboxTop(output: String): Float? {
        val total = Regex("([0-9.]+)%cpu").find(output)?.groupValues?.get(1)?.toFloatOrNull()
        val idle = Regex("([0-9.]+)%idle").find(output)?.groupValues?.get(1)?.toFloatOrNull()
        if (total == null || idle == null || total <= 0f) return null
        val usage = ((total - idle) * 100f / total).coerceIn(0f, 100f)
        // With hidepid, top sees only the app's own processes and its summary
        // is pinned at 0% user + 0% system + 100% idle. That is missing data,
        // not an idle device. A real zero from /proc/stat is still accepted.
        return usage.takeIf { it > 0f }
    }
}

/** True for a CPU temperature sensor, not its step or hardware trip threshold. */
internal fun isCpuTemperatureSensor(type: String): Boolean {
    val name = type.trim().lowercase()
    return name.startsWith("cpu") && !name.contains("step") && !name.contains("trip")
}

/** Qualcomm names the NPU/compute-DSP sensors npu-usr or nsphmx/nsphvx. */
internal fun isNpuTemperatureSensor(type: String): Boolean {
    val name = type.trim().lowercase()
    if (name.contains("step") || name.contains("trip")) return false
    return name == "npu" || name.startsWith("npu-") || name.startsWith("nsp")
}

/** GPU sensors are gpuss-* on recent Qualcomm chips and gpu-usr on others. */
internal fun isGpuTemperatureSensor(type: String): Boolean {
    val name = type.trim().lowercase()
    if (name.contains("step") || name.contains("trip")) return false
    return name == "gpu" || name.startsWith("gpu-") || name.startsWith("gpuss")
}

/** Android's thermal throttling levels, as stable names for the web API. */
internal fun thermalStatusName(status: Int): String? = when (status) {
    PowerManager.THERMAL_STATUS_NONE -> "none"
    PowerManager.THERMAL_STATUS_LIGHT -> "light"
    PowerManager.THERMAL_STATUS_MODERATE -> "moderate"
    PowerManager.THERMAL_STATUS_SEVERE -> "severe"
    PowerManager.THERMAL_STATUS_CRITICAL -> "critical"
    PowerManager.THERMAL_STATUS_EMERGENCY -> "emergency"
    PowerManager.THERMAL_STATUS_SHUTDOWN -> "shutdown"
    else -> null
}

private data class BatterySnapshot(val levelPercent: Int?, val state: String?, val temperatureC: Float?)

/** Real, locally readable device metrics; unavailable values stay null. */
class DeviceStatusProvider(context: Context) {
    private val appContext = context.applicationContext
    private var previousCpuTimes: CpuTimes? = null

    @Synchronized
    fun snapshot(backend: JSONObject, npuActive: Boolean?): JSONObject {
        val memoryInfo = ActivityManager.MemoryInfo().also {
            (appContext.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager)
                .getMemoryInfo(it)
        }
        val currentCpuTimes = readFirstLine("/proc/stat")?.let(CpuUsageCalculator::parseProcStat)
        val cpuUsage = CpuUsageCalculator.usagePercent(previousCpuTimes, currentCpuTimes)
            ?: readToyboxTopUsage()
        previousCpuTimes = currentCpuTimes
        val battery = readBattery()
        val state = backend.optString("state", "idle")
        val npuState = when {
            state == "idle" -> "idle"
            npuActive == true -> state
            npuActive == false -> "idle"
            else -> "unknown"
        }

        return JSONObject().apply {
            put("timestamp", System.currentTimeMillis())
            put("device", Build.MODEL)
            put(
                "soc",
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else "unknown",
            )
            put(
                "memory",
                JSONObject()
                    .put("total_kb", memoryInfo.totalMem / 1024)
                    .put("available_kb", memoryInfo.availMem / 1024),
            )
            put(
                "cpu",
                JSONObject()
                    .putNullable("usage_percent", cpuUsage?.toDouble())
                    .putNullable("temperature_c", readCpuTemperature()?.toDouble()),
            )
            putNullable("battery_temperature_c", battery.temperatureC?.toDouble())
            put(
                "battery",
                JSONObject()
                    .putNullable("level_percent", battery.levelPercent)
                    .putNullable("state", battery.state)
                    .putNullable("temperature_c", battery.temperatureC?.toDouble()),
            )
            put("gpu", JSONObject().putNullable("temperature_c", readGpuTemperature()?.toDouble()))
            put("thermal", JSONObject().putNullable("status", readThermalStatus()))
            put(
                "npu",
                JSONObject()
                    .put("available", hasNpu())
                    .put("state", npuState)
                    .putNullable("temperature_c", readNpuTemperature()?.toDouble())
                    .putNullable("model", backend.optionalString("serving_model_id"))
                    .putNullable(
                        "accelerator",
                        when (npuActive) {
                            true -> "npu"
                            false -> "cpu"
                            null -> null
                        },
                    )
                    // Android has no portable NPU-utilization API. Do not substitute
                    // CPU/GPU counters and present them as NPU usage.
                    .put("utilization_percent", JSONObject.NULL),
            )
            put("backend", backend)
        }
    }

    private fun hasNpu(): Boolean = File("/dev/msm_npu").exists() ||
        (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && Build.SOC_MODEL.startsWith("SM"))

    private fun readCpuTemperature(): Float? = readThermalTemperature(::isCpuTemperatureSensor)

    private fun readNpuTemperature(): Float? = readThermalTemperature(::isNpuTemperatureSensor)

    private fun readThermalTemperature(sensor: (String) -> Boolean): Float? = try {
        File("/sys/class/thermal").listFiles()?.mapNotNull { zone ->
            val type = runCatching { File(zone, "type").readText().trim() }.getOrNull() ?: return@mapNotNull null
            if (!sensor(type)) return@mapNotNull null
            runCatching { File(zone, "temp").readText().trim().toFloat() / 1000f }.getOrNull()
        }?.maxOrNull()
    } catch (_: Exception) {
        null
    }

    private fun readGpuTemperature(): Float? = readThermalTemperature(::isGpuTemperatureSensor)

    private fun readThermalStatus(): String? {
        if (Build.VERSION.SDK_INT < 29) return null
        val status = runCatching {
            appContext.getSystemService(PowerManager::class.java)?.currentThermalStatus
        }.getOrNull() ?: return null
        return thermalStatusName(status)
    }

    private fun readBattery(): BatterySnapshot {
        val intent = runCatching {
            appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val rawTemperature = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        val level = intent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = intent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val state = when (intent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1)) {
            BatteryManager.BATTERY_STATUS_CHARGING -> "charging"
            BatteryManager.BATTERY_STATUS_FULL -> "full"
            BatteryManager.BATTERY_STATUS_DISCHARGING -> "discharging"
            BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "not_charging"
            else -> null
        }
        return BatterySnapshot(
            levelPercent = if (level >= 0 && scale > 0) (level * 100) / scale else null,
            state = state,
            temperatureC = if (rawTemperature >= 0) rawTemperature / 10f else null,
        )
    }

    private fun readFirstLine(path: String): String? = try {
        File(path).bufferedReader().use { it.readLine() }
    } catch (_: Exception) {
        null
    }

    private fun readToyboxTopUsage(): Float? = try {
        val process = ProcessBuilder("toybox", "top", "-b", "-n", "1")
            .redirectErrorStream(true)
            .start()
        if (!process.waitFor(1, TimeUnit.SECONDS)) {
            process.destroyForcibly()
            null
        } else {
            val output = process.inputStream.bufferedReader().use { it.readText() }
            process.destroy()
            CpuUsageCalculator.parseToyboxTop(output)
        }
    } catch (_: Exception) {
        null
    }

    private fun JSONObject.optionalString(name: String): String? {
        if (isNull(name)) return null
        return optString(name).takeIf { it.isNotEmpty() && it != "null" }
    }

    private fun JSONObject.putNullable(name: String, value: Any?): JSONObject = put(name, value ?: JSONObject.NULL)
}
