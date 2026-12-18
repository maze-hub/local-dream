package io.github.xororz.localdream.remote

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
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
        return ((total - idle) * 100f / total).coerceIn(0f, 100f)
    }
}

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
            putNullable("battery_temperature_c", readBatteryTemperature()?.toDouble())
            put(
                "npu",
                JSONObject()
                    .put("available", hasNpu())
                    .put("state", npuState)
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

    private fun readCpuTemperature(): Float? = try {
        File("/sys/class/thermal").listFiles()?.mapNotNull { zone ->
            val type = runCatching { File(zone, "type").readText().trim() }.getOrNull() ?: return@mapNotNull null
            if (!type.startsWith("cpu") || type.contains("step")) return@mapNotNull null
            runCatching { File(zone, "temp").readText().trim().toFloat() / 1000f }.getOrNull()
        }?.maxOrNull()
    } catch (_: Exception) {
        null
    }

    private fun readBatteryTemperature(): Float? {
        val intent = appContext.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val temperature = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1) ?: -1
        return if (temperature >= 0) temperature / 10f else null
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
