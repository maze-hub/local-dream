package io.github.xororz.localdream.web

import android.content.Context
import android.os.Build
import io.github.xororz.localdream.BuildConfig
import io.github.xororz.localdream.data.AppPreferences
import io.github.xororz.localdream.data.DarkModePreference
import io.github.xororz.localdream.data.GenerationPreferences
import io.github.xororz.localdream.data.HistoryBackup
import io.github.xororz.localdream.data.ModelRepository
import io.github.xororz.localdream.data.ModelStorage
import io.github.xororz.localdream.data.ThemePreferences
import io.github.xororz.localdream.data.ThemeState
import io.github.xororz.localdream.data.UpscalerRepository
import io.github.xororz.localdream.remote.WebApiException
import io.github.xororz.localdream.remote.WebApiRequest
import io.github.xororz.localdream.remote.WebApiResult
import io.github.xororz.localdream.remote.WebApiUpload
import io.github.xororz.localdream.remote.optText
import io.github.xororz.localdream.service.WebAccessService
import io.github.xororz.localdream.ui.theme.ThemePreset
import io.github.xororz.localdream.utils.TempCleaner
import kotlinx.coroutines.runBlocking
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.json.JSONArray
import org.json.JSONObject

/** The app's settings drawer, the model storage location and temp-file cleanup. */
internal class SettingsWebApi(private val context: Context) : WebApiSection {
    private val generationPreferences = GenerationPreferences(context)

    override fun handle(request: WebApiRequest): WebApiResult? = when (request.method to request.path) {
        "GET" to PATH_SETTINGS -> WebApiResult.json(200, settingsJson())

        "POST" to PATH_SETTINGS -> update(request)

        "GET" to PATH_STORAGE -> WebApiResult.json(200, StorageInfo.json(context))

        "POST" to "$PATH_STORAGE/move" -> move(request)

        "POST" to "$PATH_MAINTENANCE/clean" -> WebApiResult.json(
            200,
            JSONObject().put("ok", true).put("freed_bytes", runBlocking { TempCleaner.clean(context) }),
        )

        else -> null
    }

    override fun handleUpload(request: WebApiUpload): WebApiResult? = null

    private fun settingsJson(): JSONObject {
        val prefs = context.getSharedPreferences(AppPreferences.FILE, Context.MODE_PRIVATE)
        val theme = ThemePreferences(context).read()
        val stats = runBlocking { HistoryBackup.stats(context) }
        return JSONObject().apply {
            put(
                "download",
                JSONObject()
                    .put("source", runBlocking { generationPreferences.getSelectedSource() })
                    .put("base_url", runBlocking { generationPreferences.getBaseUrl() }),
            )
            put(
                "features",
                JSONObject()
                    .put("use_img2img", prefs.getBoolean(AppPreferences.USE_IMG2IMG, true))
                    .put("show_diffusion_process", prefs.getBoolean(AppPreferences.SHOW_DIFFUSION_PROCESS, false))
                    .put(
                        "show_diffusion_stride",
                        prefs.getInt(AppPreferences.SHOW_DIFFUSION_STRIDE, 1),
                    )
                    .put("enable_log_capture", prefs.getBoolean(AppPreferences.ENABLE_LOG_CAPTURE, false))
                    .put(
                        "enable_tag_autocomplete",
                        prefs.getBoolean(AppPreferences.ENABLE_TAG_AUTOCOMPLETE, true),
                    )
                    .put("sdxl_lowram", prefs.getBoolean(AppPreferences.SDXL_LOWRAM, true))
                    .put("anima_lowram", prefs.getBoolean(AppPreferences.ANIMA_LOWRAM, true))
                    .put("anima_seq_dit", prefs.getBoolean(AppPreferences.ANIMA_SEQ_DIT, false))
                    .put("listen_on_all_addresses", prefs.getBoolean(AppPreferences.LISTEN_ON_ALL_ADDRESSES, false))
                    .put("batch_rest_seconds", AppPreferences.batchRestSeconds(context))
                    .put("keep_web_inputs", AppPreferences.keepWebInputs(context))
                    .put("max_batch_rest_seconds", AppPreferences.MAX_BATCH_REST_SECONDS),
            )
            put(
                "appearance",
                JSONObject()
                    .put("dynamic_color", theme.dynamicColor)
                    .put("preset", theme.preset.name)
                    .put("dark_mode", theme.darkMode.name)
                    .put("dynamic_supported", Build.VERSION.SDK_INT >= Build.VERSION_CODES.S)
                    .put("presets", JSONArray(ThemePreset.entries.map { it.name }))
                    .put("dark_modes", JSONArray(DarkModePreference.entries.map { it.name })),
            )
            put("storage", StorageInfo.json(context))
            put(
                "backup",
                JSONObject()
                    .put("total_count", stats.totalCount)
                    .put("total_bytes", stats.totalBytes)
                    .put("favorite_count", stats.favoriteCount)
                    .put("favorite_bytes", stats.favoriteBytes),
            )
            // Read afresh each time: the library changes while the page is open.
            val inputs = inputLibrary(context).list()
            put("inputs", JSONObject().put("count", inputs.size).put("bytes", inputs.sumOf { it.bytes }))
            put("temp_bytes", runBlocking { TempCleaner.scan(context) })
            put(
                "device",
                JSONObject()
                    .put("model", Build.MODEL)
                    .put(
                        "soc",
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else "unknown",
                    )
                    .put("android", Build.VERSION.RELEASE)
                    .put("version", BuildConfig.VERSION_NAME)
                    .put("web_clients", WebAccessService.allowedClientCount),
            )
        }
    }

    private fun update(request: WebApiRequest): WebApiResult {
        val json = request.json
        json.keys().asSequence().forEach { key ->
            if (key !in WRITABLE) throw WebApiException(400, "未知的设置项：$key")
        }
        // Turning this on opens the unauthenticated generation port to the whole
        // network; widening that exposure stays a decision made on the phone.
        if (json.optBoolean("listen_on_all_addresses", false)) {
            throw WebApiException(403, "“允许局域网访问”会把生成端口开放给整个网络，请在手机上开启")
        }
        val prefs = context.getSharedPreferences(AppPreferences.FILE, Context.MODE_PRIVATE)

        // Switches. An absent field or JSON null is "leave as is", not "switch off".
        SWITCH_KEYS.forEach { (key, name) ->
            if (!json.isNull(key)) prefs.edit().putBoolean(name, json.optBoolean(key)).apply()
        }
        if (!json.isNull("show_diffusion_stride")) {
            val stride = request.requireInt("show_diffusion_stride")
            if (stride !in 1..10) throw WebApiException(400, "预览步长需在 1 到 10 之间")
            prefs.edit().putInt(AppPreferences.SHOW_DIFFUSION_STRIDE, stride).apply()
        }
        if (!json.isNull("batch_rest_seconds")) {
            val seconds = request.requireInt("batch_rest_seconds")
            BatchValidation.restSeconds(seconds)
            AppPreferences.setBatchRestSeconds(context, seconds)
        }
        updateDownloadSource(json)
        updateAppearance(json)
        return WebApiResult.json(200, settingsJson())
    }

    private fun updateDownloadSource(json: JSONObject) {
        val source = json.optText("download_source")
        val customUrl = json.optText("base_url")?.trim()
        if (source != null && source !in DOWNLOAD_SOURCES) {
            throw WebApiException(400, "未知的下载源：$source")
        }
        // A preset brings its own address; "custom" and a bare address need one.
        val url = when {
            source != null && source != "custom" -> DOWNLOAD_SOURCES[source]
            source == "custom" || customUrl != null -> normalizeUrl(customUrl)
            else -> null
        }
        if (url != null) {
            runBlocking {
                generationPreferences.saveBaseUrl(url)
                source?.let { generationPreferences.saveSelectedSource(it) }
                ModelRepository.getInstance(context).refreshAllModels()
                UpscalerRepository.getInstance(context).refreshBaseUrl()
            }
        }
    }

    private fun normalizeUrl(raw: String?): String {
        val text = raw?.takeIf { it.isNotEmpty() } ?: throw WebApiException(400, "请填写下载地址")
        val url = text.toHttpUrlOrNull() ?: throw WebApiException(400, "下载地址格式不正确")
        // Model paths are appended, so the base is a plain folder URL.
        return url.newBuilder().query(null).fragment(null).build().toString()
    }

    private fun updateAppearance(json: JSONObject) {
        if (json.isNull("dynamic_color") && json.isNull("theme_preset") && json.isNull("dark_mode")) return
        val current = ThemePreferences(context).read()
        val preset = json.optText("theme_preset")?.let { name ->
            ThemePreset.entries.firstOrNull { it.name == name }
                ?: throw WebApiException(400, "未知的配色主题：$name")
        } ?: current.preset
        val darkMode = json.optText("dark_mode")?.let { name ->
            DarkModePreference.entries.firstOrNull { it.name == name }
                ?: throw WebApiException(400, "未知的深色模式：$name")
        } ?: current.darkMode
        val dynamic = if (json.isNull("dynamic_color")) current.dynamicColor else json.optBoolean("dynamic_color")
        ThemePreferences(context).write(ThemeState(dynamic, preset, darkMode))
    }

    private fun move(request: WebApiRequest): WebApiResult {
        val target = request.text("to").uppercase().let { name ->
            ModelStorage.Location.entries.firstOrNull { it.name == name }
        } ?: throw WebApiException(400, "未知的存储位置")
        if (ModelStorage.moveState.value is ModelStorage.MoveState.Moving) {
            throw WebApiException(409, "正在移动模型")
        }
        if (!ModelStorage.isChoiceShown(context)) {
            throw WebApiException(400, "此版本不支持更换模型存储位置")
        }
        if (!ModelStorage.isPublicStorageSupported()) {
            throw WebApiException(400, "需要 Android 11 或更高版本")
        }
        if (target == ModelStorage.location(context) && ModelStorage.pendingMove(context) == null) {
            throw WebApiException(400, "模型已经在这个位置")
        }
        // All files access is granted in the system settings, on the phone.
        if (!ModelStorage.hasAllFilesAccess()) {
            throw WebApiException(403, "未授予“所有文件访问权限”，请在手机上授权后再试")
        }
        if (ModelStorage.isBusy()) throw WebApiException(409, "请先等待下载和生成完成")
        if (!ModelStorage.startMove(context, target)) {
            throw WebApiException(409, "无法开始移动，请稍后重试")
        }
        return WebApiResult.ok()
    }

    private companion object {
        const val PATH_SETTINGS = "/api/settings"
        const val PATH_STORAGE = "/api/storage"
        const val PATH_MAINTENANCE = "/api/maintenance"

        val DOWNLOAD_SOURCES = mapOf(
            "huggingface" to "https://huggingface.co/",
            "hf-mirror" to "https://hf-mirror.com/",
        )
        val SWITCH_KEYS = listOf(
            "use_img2img" to AppPreferences.USE_IMG2IMG,
            "show_diffusion_process" to AppPreferences.SHOW_DIFFUSION_PROCESS,
            "enable_log_capture" to AppPreferences.ENABLE_LOG_CAPTURE,
            "enable_tag_autocomplete" to AppPreferences.ENABLE_TAG_AUTOCOMPLETE,
            "sdxl_lowram" to AppPreferences.SDXL_LOWRAM,
            "anima_lowram" to AppPreferences.ANIMA_LOWRAM,
            "anima_seq_dit" to AppPreferences.ANIMA_SEQ_DIT,
            "listen_on_all_addresses" to AppPreferences.LISTEN_ON_ALL_ADDRESSES,
            "keep_web_inputs" to AppPreferences.KEEP_WEB_INPUTS,
        )
        val WRITABLE = SWITCH_KEYS.map { it.first } + listOf(
            "show_diffusion_stride",
            "batch_rest_seconds",
            "download_source",
            "base_url",
            "dynamic_color",
            "theme_preset",
            "dark_mode",
        )
    }
}
