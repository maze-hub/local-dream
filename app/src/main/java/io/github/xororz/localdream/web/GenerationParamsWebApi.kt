package io.github.xororz.localdream.web

import android.content.Context
import io.github.xororz.localdream.data.GenerationPreferences
import io.github.xororz.localdream.data.GenerationPrefs
import io.github.xororz.localdream.data.Model
import io.github.xororz.localdream.data.ModelRepository
import io.github.xororz.localdream.remote.WebApiException
import io.github.xororz.localdream.remote.WebApiRequest
import io.github.xororz.localdream.remote.WebApiResult
import io.github.xororz.localdream.remote.WebApiUpload
import io.github.xororz.localdream.remote.optText
import io.github.xororz.localdream.ui.screens.defaultGenerationSize
import io.github.xororz.localdream.ui.screens.snapDitSize
import kotlinx.coroutines.flow.first
import org.json.JSONObject

/**
 * The same per-model generation preferences the phone's run screen uses.
 * Reading them on every model switch and saving after edits keeps both ends on
 * one set of last-used parameters instead of separate browser defaults.
 */
internal class GenerationParamsWebApi(private val context: Context) : WebApiSection {
    private val preferences = GenerationPreferences(context)

    override fun handle(request: WebApiRequest): WebApiResult? {
        if (request.path != PATH) return null
        return when (request.method) {
            "GET" -> read(request.query["id"].orEmpty())
            "POST" -> write(request)
            else -> WebApiResult.error(405, "method not allowed")
        }
    }

    override fun handleUpload(request: WebApiUpload): WebApiResult? = null

    private fun read(modelId: String): WebApiResult {
        val model = model(modelId)
        val saved = await { preferences.getPreferences(model.id).first() }
        return WebApiResult.json(200, resolved(model, saved))
    }

    private fun write(request: WebApiRequest): WebApiResult {
        val model = model(request.text("model_id"))
        val current = await { preferences.getPreferences(model.id).first() }
        val before = resolved(model, current)
        val json = request.json

        val prompt = json.optText("prompt") ?: before.getString("prompt")
        val negative = json.optText("negative_prompt") ?: before.getString("negative_prompt")
        val steps = if (json.has("steps")) json.optDouble("steps") else before.getDouble("steps")
        val cfg = if (json.has("cfg")) json.optDouble("cfg") else before.getDouble("cfg")
        val denoise = if (json.has("denoise")) json.optDouble("denoise") else before.getDouble("denoise")
        val width = request.int("width", before.getInt("width"))
        val height = request.int("height", before.getInt("height"))
        val scheduler = json.optText("scheduler") ?: before.getString("scheduler")
        val aspectRatio = json.optText("aspect_ratio") ?: before.getString("aspect_ratio")
        val seed = json.optText("seed")?.trim() ?: before.getString("seed")
        val batchCounts = request.int("batch_counts", before.getInt("batch_counts"))

        if (steps != steps.toInt().toDouble()) throw WebApiException(400, "采样步数必须是整数")
        BatchValidation.steps(steps.toInt())
        BatchValidation.cfg(cfg)
        BatchValidation.denoise(denoise)
        BatchValidation.size(width, height)
        BatchValidation.scheduler(scheduler)
        BatchValidation.aspectRatio(aspectRatio)
        if (seed.isNotEmpty()) {
            val value = seed.toLongOrNull() ?: throw WebApiException(400, "随机种子格式不正确")
            BatchValidation.seed(value)
        }
        if (batchCounts !in 1..BatchValidation.MAX_JOBS) {
            throw WebApiException(400, "批次数量需在 1 到 ${BatchValidation.MAX_JOBS} 之间")
        }

        await {
            preferences.saveAllFields(
                modelId = model.id,
                prompt = prompt,
                negativePrompt = negative,
                steps = steps.toFloat(),
                cfg = cfg.toFloat(),
                seed = seed,
                width = width,
                height = height,
                denoiseStrength = denoise.toFloat(),
                useOpenCL = json.optBoolean("use_opencl", before.getBoolean("use_opencl")),
                batchCounts = batchCounts,
                scheduler = scheduler,
                aspectRatio = aspectRatio,
            )
        }
        val saved = await { preferences.getPreferences(model.id).first() }
        return WebApiResult.json(200, resolved(model, saved))
    }

    private fun model(id: String): Model {
        if (id.isEmpty()) throw WebApiException(400, "缺少模型 id")
        val repository = ModelRepository.getInstance(context)
        await { repository.ensureLoaded() }
        return repository.models.find { it.id == id && it.isDownloaded }
            ?: throw WebApiException(404, "模型不存在或未安装")
    }

    /** Same first-run/default and saved-resolution rules as ModelRunScreen. */
    private fun resolved(model: Model, saved: GenerationPrefs): JSONObject {
        val defaults = model.defaults
        val firstRun = !saved.hasSaved
        val width = when {
            model.usesFixedCanvas -> 1024
            saved.width == -1 -> defaultGenerationSize(false, model.runOnCpu, model.isDit)
            model.isDit -> snapDitSize(saved.width.toFloat())
            else -> saved.width
        }
        val height = when {
            model.usesFixedCanvas -> 1024
            saved.height == -1 -> defaultGenerationSize(false, model.runOnCpu, model.isDit)
            model.isDit -> snapDitSize(saved.height.toFloat())
            else -> saved.height
        }
        return JSONObject()
            .put("has_saved", saved.hasSaved)
            .put("prompt", if (firstRun) defaults.prompt else saved.prompt)
            .put("negative_prompt", if (firstRun) defaults.negativePrompt else saved.negativePrompt)
            .put("steps", if (firstRun) defaults.steps else saved.steps)
            .put("cfg", if (firstRun) defaults.cfg else saved.cfg)
            .put("scheduler", if (firstRun) defaults.scheduler else saved.scheduler)
            .put("seed", saved.seed)
            .put("denoise", if (firstRun) defaults.denoiseStrength else saved.denoiseStrength)
            .put("use_opencl", saved.useOpenCL)
            .put("batch_counts", saved.batchCounts)
            .put("aspect_ratio", saved.aspectRatio)
            .put("width", width)
            .put("height", height)
    }

    private companion object {
        const val PATH = "/api/model-params"
    }
}
