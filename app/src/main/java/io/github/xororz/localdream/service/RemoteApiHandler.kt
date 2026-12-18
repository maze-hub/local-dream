package io.github.xororz.localdream.service

import android.content.Context
import android.content.Intent
import android.os.Build
import android.util.Log
import io.github.xororz.localdream.BuildConfig
import io.github.xororz.localdream.data.DitResolution
import io.github.xororz.localdream.data.Model
import io.github.xororz.localdream.data.ModelRepository
import io.github.xororz.localdream.data.PatchScanner
import io.github.xororz.localdream.remote.RemoteCatalog
import io.github.xororz.localdream.remote.RemoteHostInfo
import io.github.xororz.localdream.remote.RemoteHostServer
import io.github.xororz.localdream.remote.RemoteHostStatus
import io.github.xororz.localdream.remote.RemoteModelDefaults
import io.github.xororz.localdream.remote.RemoteModelInfo
import io.github.xororz.localdream.remote.RemoteProtocol
import io.github.xororz.localdream.remote.RemoteUpscalerInfo
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject

/** Shared local implementation of the control API used by host and web modes. */
class RemoteApiHandler(private val context: Context) : RemoteHostServer.Handler {
    @Volatile
    private var lastSelectedModelId: String? = null

    override fun info(): JSONObject = RemoteHostInfo(
        protocol = RemoteProtocol.PROTOCOL_VERSION,
        version = BuildConfig.VERSION_NAME,
        deviceName = Build.MODEL,
    ).toJson()

    override fun models(): JSONObject {
        val repository = ModelRepository.getInstance(context)
        runBlocking { repository.refreshAllModels() }
        val preferences = context.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
        return RemoteCatalog(
            useImg2img = preferences.getBoolean("use_img2img", true),
            models = repository.models
                .filter { it.isDownloaded }
                .map { model -> toRemoteInfo(model) },
            upscalers = installedUpscalers(),
        ).toJson()
    }

    override fun select(body: JSONObject): RemoteHostServer.Response {
        val modelId = body.optString("model_id")
        val width = body.optInt("width", 512)
        val height = body.optInt("height", 512)
        val backendType: String
        if (modelId == RemoteProtocol.UPSCALER_MODEL_ID) {
            backendType = BackendService.BACKEND_TYPE_UPSCALER
        } else {
            val repository = ModelRepository.getInstance(context)
            runBlocking { repository.ensureLoaded() }
            val model = repository.models.find { it.id == modelId && it.isDownloaded }
                ?: return RemoteHostServer.Response(
                    404,
                    JSONObject().put("error", "model not found"),
                )
            backendType = model.backendType
            if (model.isDit &&
                (!DitResolution.isSupported(width) || !DitResolution.isSupported(height))
            ) {
                return RemoteHostServer.Response(
                    400,
                    JSONObject().put(
                        "error",
                        "DiT resolution must be 512..2048 in ${DitResolution.SIZE_STEP}-pixel steps",
                    ),
                )
            }
        }
        val intent = Intent(context, BackendService::class.java).apply {
            putExtra("modelId", modelId)
            putExtra("backendType", backendType)
            putExtra("width", width)
            putExtra("height", height)
        }
        return try {
            context.startService(intent)
            lastSelectedModelId = modelId
            RemoteHostServer.Response(200, JSONObject().put("ok", true))
        } catch (e: Exception) {
            Log.e(TAG, "failed to start backend for remote select", e)
            RemoteHostServer.Response(
                500,
                JSONObject().put("error", "backend start rejected"),
            )
        }
    }

    override fun status(): JSONObject {
        val state = BackendService.backendState.value
        val resolution = BackendService.servingResolution.value
        return when (state) {
            is BackendService.BackendState.Idle -> RemoteHostStatus(
                servingModelId = null,
                state = RemoteProtocol.STATE_IDLE,
                message = null,
                errorModelId = null,
                width = null,
                height = null,
            )

            is BackendService.BackendState.Starting -> RemoteHostStatus(
                servingModelId = BackendService.servingModelId.value,
                state = RemoteProtocol.STATE_STARTING,
                message = null,
                errorModelId = null,
                width = resolution?.first,
                height = resolution?.second,
            )

            is BackendService.BackendState.Running -> RemoteHostStatus(
                servingModelId = BackendService.servingModelId.value,
                state = RemoteProtocol.STATE_RUNNING,
                message = null,
                errorModelId = null,
                width = resolution?.first,
                height = resolution?.second,
            )

            is BackendService.BackendState.Error -> RemoteHostStatus(
                servingModelId = BackendService.servingModelId.value,
                state = RemoteProtocol.STATE_ERROR,
                message = state.message,
                errorModelId = state.modelId,
                width = resolution?.first,
                height = resolution?.second,
            )
        }.toJson()
    }

    override fun stop(body: JSONObject): JSONObject {
        val targetModelId = body.optString("model_id").takeIf { it.isNotEmpty() }
        if (targetModelId != null && targetModelId != lastSelectedModelId) {
            return JSONObject().put("ok", true).put("ignored", true)
        }
        lastSelectedModelId = null
        try {
            context.startService(
                Intent(context, BackendService::class.java)
                    .setAction(BackendService.ACTION_STOP),
            )
        } catch (e: Exception) {
            Log.e(TAG, "failed to stop backend for remote stop", e)
        }
        return JSONObject().put("ok", true)
    }

    /** Accelerator of the currently serving model, or null when it is unknown. */
    fun currentModelUsesNpu(): Boolean? {
        val modelId = BackendService.servingModelId.value ?: return null
        if (modelId == RemoteProtocol.UPSCALER_MODEL_ID) return true
        val repository = ModelRepository.getInstance(context)
        runBlocking { repository.ensureLoaded() }
        return repository.models.find { it.id == modelId }?.let { !it.runOnCpu }
    }

    private fun toRemoteInfo(model: Model): RemoteModelInfo {
        val defaults = model.defaults
        val resolutions = if (!model.runOnCpu && !model.usesFixedCanvas && !model.isDit) {
            val patches = PatchScanner.scanAvailableResolutions(context, model.id)
            (listOf(Pair(512, 512)) + patches.map { Pair(it.width, it.height) })
                .distinct()
        } else {
            emptyList()
        }
        return RemoteModelInfo(
            id = model.id,
            name = model.name,
            description = model.description,
            runOnCpu = model.runOnCpu,
            isSdxl = model.isSdxl,
            isAnima = model.isAnima,
            ditKind = model.ditKind,
            isCustom = model.isCustom,
            generationSize = model.generationSize,
            defaults = RemoteModelDefaults(
                prompt = defaults.prompt,
                negativePrompt = defaults.negativePrompt,
                steps = defaults.steps,
                cfg = defaults.cfg,
                scheduler = defaults.scheduler,
            ),
            resolutions = resolutions,
        )
    }

    private fun installedUpscalers(): List<RemoteUpscalerInfo> = UPSCALER_IDS.mapNotNull { id ->
        if (!Model.isUpscalerDownloaded(context, id)) return@mapNotNull null
        val file = File(File(Model.getModelsDir(context), id), Model.UPSCALER_FILE_NAME)
        RemoteUpscalerInfo(id = id, path = file.absolutePath)
    }

    companion object {
        private const val TAG = "RemoteApiHandler"
        private const val PREFS_NAME = "app_prefs"
        private val UPSCALER_IDS = listOf("upscaler_anime", "upscaler_realistic")
    }
}
