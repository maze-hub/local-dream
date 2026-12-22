package io.github.xororz.localdream.web

import android.content.Context
import android.util.Log
import io.github.xororz.localdream.batch.BatchGenerationEngine
import io.github.xororz.localdream.batch.BatchJob
import io.github.xororz.localdream.batch.BatchJobState
import io.github.xororz.localdream.batch.BatchJobStatus
import io.github.xororz.localdream.batch.BatchKind
import io.github.xororz.localdream.batch.BatchQueueRunner
import io.github.xororz.localdream.batch.BatchSettings
import io.github.xororz.localdream.batch.BatchState
import io.github.xororz.localdream.batch.StagedImage
import io.github.xororz.localdream.batch.StagedImageException
import io.github.xororz.localdream.batch.StagedImageStore
import io.github.xororz.localdream.data.AppPreferences
import io.github.xororz.localdream.data.DitResolution
import io.github.xororz.localdream.data.GenerationDefaults
import io.github.xororz.localdream.data.ModelRepository
import io.github.xororz.localdream.remote.RemoteProtocol
import io.github.xororz.localdream.remote.WebApiException
import io.github.xororz.localdream.remote.WebApiRequest
import io.github.xororz.localdream.remote.WebApiResult
import io.github.xororz.localdream.remote.WebApiUpload
import io.github.xororz.localdream.remote.optText
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * The batch queue of the web page: images are uploaded first, then one request
 * submits every job. The queue runs on the device, so closing the browser
 * does not stop it, and a reloaded page reads the same status.
 */
internal class BatchWebApi(
    private val context: Context,
    private val runner: BatchQueueRunner,
    private val store: StagedImageStore,
    // Source pictures of the jobs are kept here for the device's owner.
    private val library: InputLibrary,
) : WebApiSection {
    // Captured when a queue is submitted; reading it back would rescan the disk.
    @Volatile
    private var modelLabel: String = ""

    override fun uploadLimit(path: String): Long? = if (path == PATH_IMAGE) MAX_IMAGE_BYTES else null

    // A queue owns the backend until it ends: a model switch or stop from
    // another tab would cut off the job that is running.
    override fun blocksControl(method: String, path: String): Boolean = runner.isActive && method == "POST" &&
        (path == RemoteProtocol.PATH_SELECT || path == RemoteProtocol.PATH_STOP)

    override fun handle(request: WebApiRequest): WebApiResult? {
        if (request.path != PATH_BATCH && !request.path.startsWith("$PATH_BATCH/")) return null
        val command = request.path.removePrefix(PATH_BATCH)
        if (request.method == "GET") {
            return if (command.isEmpty()) WebApiResult.json(200, statusJson()) else null
        }
        if (request.method != "POST") return WebApiResult.error(405, "method not allowed")
        return when (command) {
            "" -> submit(request)

            "/pause" -> changed(runner.pause())

            "/resume" -> changed(runner.resume())

            "/skip_rest" -> changed(runner.skipRest())

            // The status that comes back must show the queue after the command.
            "/cancel" -> {
                val cancelled = runner.cancel()
                WebApiResult.json(200, statusJson().put("changed", cancelled))
            }

            "/remove" -> {
                val index = request.query["index"]?.toIntOrNull() ?: throw WebApiException(400, "缺少 index")
                // Only a job that has not started can be dropped.
                if (!runner.remove(index)) throw WebApiException(409, "该任务正在执行或不存在，无法移除")
                WebApiResult.json(200, statusJson())
            }

            "/retry" -> {
                if (!runner.retryFailed()) {
                    WebApiResult.error(409, "没有失败或已取消的任务可重试")
                } else {
                    WebApiResult.json(200, statusJson())
                }
            }

            else -> WebApiResult.error(404, "not found")
        }
    }

    override fun handleUpload(request: WebApiUpload): WebApiResult? {
        if (request.path != PATH_IMAGE) return null
        // A picture that is already in the input library is staged for a new
        // task from the device itself; nothing is uploaded again.
        request.query["from"]?.let { from ->
            val kept = from.toLongOrNull()?.let(library::get)
                ?: throw WebApiException(404, "参考图库里的这张图片已不存在")
            return try {
                val image = store.stage(kept.file.length(), kept.file.inputStream())
                WebApiResult.ok(JSONObject().put("id", image.id).put("bytes", image.bytes).put("mime", image.mime))
            } catch (e: StagedImageException) {
                WebApiResult.error(e.code, e.message ?: "upload refused")
            }
        }
        val image = try {
            store.stage(request.contentLength, request.input)
        } catch (e: StagedImageException) {
            return WebApiResult.error(e.code, e.message ?: "upload refused")
        }
        if (AppPreferences.keepWebInputs(context)) {
            // Keeping the source picture is the point of the library, but a
            // task that was uploaded fine must still run when keeping it fails.
            runCatching {
                library.add(image.bytes, image.file.inputStream(), request.query["name"].orEmpty(), ::sizeOf)
            }.onFailure { Log.w(TAG, "could not keep an uploaded picture", it) }
        }
        return WebApiResult.ok(JSONObject().put("id", image.id).put("bytes", image.bytes).put("mime", image.mime))
    }

    private fun submit(request: WebApiRequest): WebApiResult {
        val json = request.json
        val repository = ModelRepository.getInstance(context)
        runBlocking { repository.ensureLoaded() }
        val model = repository.models.find { it.id == request.text("model_id") && it.isDownloaded }
            ?: throw WebApiException(404, "模型不存在或未安装")
        val ultrafix = json.optBoolean("ultrafix", false)
        if (ultrafix && !model.isSdxl) throw WebApiException(400, "UltraFix 仅支持 SDXL 模型")

        val jobsJson = json.optJSONArray("jobs") ?: throw WebApiException(400, "缺少 jobs")
        BatchValidation.jobCount(jobsJson.length())
        BatchValidation.steps(request.requireInt("steps"))
        BatchValidation.cfg(json.optDouble("cfg", Double.NaN))
        BatchValidation.scheduler(request.text("scheduler").ifEmpty { "dpm" })
        BatchValidation.denoise(json.optDouble("denoise", 0.6))
        BatchValidation.restSeconds(request.int("rest_seconds", 0))
        BatchValidation.aspectRatio(json.optText("aspect_ratio")?.trim()?.ifEmpty { null })
        if (ultrafix) {
            BatchValidation.ultrafixSteps(request.int("ultrafix_steps", GenerationDefaults.GLOBAL.ultrafixSteps.toInt()))
            BatchValidation.ultrafixDenoiseSteps(
                request.int("ultrafix_denoise_steps", GenerationDefaults.GLOBAL.ultrafixDenoiseSteps),
            )
        }

        // UltraFix sends each image at its own size; the backend then only needs
        // the model's canvas. Elsewhere the queue decides the output size.
        val width = if (ultrafix) model.generationSize else request.requireInt("width")
        val height = if (ultrafix) model.generationSize else request.requireInt("height")
        BatchValidation.size(width, height)
        if (model.isDit && (!DitResolution.isSupported(width) || !DitResolution.isSupported(height))) {
            throw WebApiException(
                400,
                "DiT 分辨率需在 512 至 2048 之间，步长 ${DitResolution.SIZE_STEP} 像素",
            )
        }
        val preferences = context.getSharedPreferences(AppPreferences.FILE, Context.MODE_PRIVATE)
        val img2imgAvailable = preferences.getBoolean(AppPreferences.USE_IMG2IMG, true)
        val references = json.optJSONArray("references")?.let { stagedAll(it, "参考图片") }.orEmpty()
        val sharedPrompt = json.optString("prompt")
        val sharedNegative = json.optString("negative_prompt")

        val jobs = (0 until jobsJson.length()).map { index ->
            val item = jobsJson.optJSONObject(index) ?: throw WebApiException(400, "第 ${index + 1} 个任务格式错误")
            val label = item.optText("label")?.trim()?.take(MAX_LABEL_LENGTH)?.ifEmpty { null } ?: "任务 ${index + 1}"
            val image = item.optText("image")?.let { staged(it, label) }
            val mask = item.optText("mask")?.let { staged(it, "$label 的遮罩") }
            val jobReferences = item.optJSONArray("reference_images")?.let { stagedAll(it, "$label 的参考图片") }.orEmpty()
            val pictureCount = listOfNotNull(image, mask).size + jobReferences.size + references.size
            if (pictureCount > MAX_PICTURES_PER_JOB) {
                throw WebApiException(400, "“$label”带有 $pictureCount 张图片，一个任务最多 $MAX_PICTURES_PER_JOB 张")
            }
            if (!img2imgAvailable && (image != null || mask != null || jobReferences.isNotEmpty() || references.isNotEmpty())) {
                throw WebApiException(400, "img2img 已在设置中关闭，无法使用图片条件")
            }
            val seed = if (item.isNull("seed")) null else item.optLong("seed", -1L).also(BatchValidation::seed)
            var jobWidth = width
            var jobHeight = height
            if (ultrafix) {
                val source = image ?: throw WebApiException(400, "“$label”没有图片，无法进行 UltraFix")
                val (imageWidth, imageHeight) = BatchGenerationEngine.imageSize(source.file)
                    ?: throw WebApiException(400, "无法读取“$label”的尺寸")
                if (imageWidth % ULTRAFIX_SIZE_STEP != 0 || imageHeight % ULTRAFIX_SIZE_STEP != 0) {
                    throw WebApiException(
                        400,
                        "“$label”的尺寸 $imageWidth×$imageHeight 不是 8 的倍数，无法进行 UltraFix",
                    )
                }
                if (minOf(imageWidth, imageHeight) < BatchGenerationEngine.ULTRAFIX_MIN_EDGE) {
                    throw WebApiException(
                        400,
                        "“$label”的短边小于 ${BatchGenerationEngine.ULTRAFIX_MIN_EDGE} 像素，请先放大图片",
                    )
                }
                if (maxOf(imageWidth, imageHeight) > BatchGenerationEngine.ULTRAFIX_MAX_EDGE) {
                    throw WebApiException(
                        400,
                        "“$label”的长边超过 ${BatchGenerationEngine.ULTRAFIX_MAX_EDGE} 像素",
                    )
                }
                jobWidth = imageWidth
                jobHeight = imageHeight
            }
            BatchJob(
                label = label,
                kind = when {
                    ultrafix -> BatchKind.ULTRAFIX
                    mask != null -> BatchKind.INPAINT
                    image != null -> BatchKind.IMG2IMG
                    jobReferences.isNotEmpty() || references.isNotEmpty() -> BatchKind.EDIT
                    else -> BatchKind.TXT2IMG
                },
                prompt = item.optText("prompt") ?: sharedPrompt,
                negativePrompt = item.optText("negative_prompt") ?: sharedNegative,
                seed = seed,
                width = jobWidth,
                height = jobHeight,
                image = image,
                mask = mask,
                referenceImages = jobReferences,
            )
        }

        val settings = BatchSettings(
            modelId = model.id,
            width = width,
            height = height,
            steps = request.requireInt("steps"),
            cfg = json.optDouble("cfg", 7.0).toFloat(),
            scheduler = request.text("scheduler").ifEmpty { "dpm" },
            denoiseStrength = json.optDouble("denoise", 0.6).toFloat(),
            aspectRatio = json.optText("aspect_ratio")?.trim()?.ifEmpty { null },
            useOpenCl = json.optBoolean("use_opencl", false),
            referenceImages = references,
            restSeconds = request.int("rest_seconds", 0),
            ultrafix = ultrafix,
            ultrafixSteps = request.int("ultrafix_steps", GenerationDefaults.GLOBAL.ultrafixSteps.toInt()),
            ultrafixDenoiseSteps = request.int(
                "ultrafix_denoise_steps",
                GenerationDefaults.GLOBAL.ultrafixDenoiseSteps,
            ),
        )
        if (!runner.submit(settings, jobs)) throw WebApiException(409, "已有队列在运行")
        modelLabel = model.name
        store.keepOnly(
            references.map { it.id } +
                jobs.flatMap { job ->
                    job.referenceImages.map { it.id } + listOfNotNull(job.image?.id, job.mask?.id)
                },
        )
        return WebApiResult.json(200, statusJson())
    }

    private fun staged(id: String, label: String): StagedImage = store.get(id) ?: throw WebApiException(400, "“$label”的图片已失效，请重新上传")

    private fun stagedAll(ids: JSONArray?, label: String): List<StagedImage> = if (ids == null) emptyList() else (0 until ids.length()).map { staged(ids.optString(it), label) }

    private fun statusJson(): JSONObject {
        val queue = runner.status
            ?: return JSONObject().put("active", false).put("state", "none").put("jobs", JSONArray())
        return JSONObject().apply {
            put("active", queue.isActive)
            put("state", queue.state.name.lowercase())
            put("model_id", queue.settings.modelId)
            put("model_name", modelLabel)
            put("width", queue.settings.width)
            put("height", queue.settings.height)
            put("ultrafix", queue.settings.ultrafix)
            put("rest_seconds", queue.settings.restSeconds)
            put("total", queue.jobs.size)
            put("done", queue.jobs.count { it.status == BatchJobStatus.DONE })
            put("failed", queue.jobs.count { it.status == BatchJobStatus.FAILED })
            put("finished", queue.jobs.count { !isActive(it) })
            put("current", queue.currentIndex)
            put("progress", queue.jobs.getOrNull(queue.currentIndex)?.progress ?: 0f)
            put("step", queue.jobs.getOrNull(queue.currentIndex)?.step ?: 0)
            put("total_steps", queue.jobs.getOrNull(queue.currentIndex)?.totalSteps ?: 0)
            put("rest_remaining", queue.restRemainingSeconds)
            put("paused", queue.state == BatchState.PAUSED)
            put("message", queue.message ?: JSONObject.NULL)
            put("preview", queue.preview?.let { "data:image/jpeg;base64,$it" } ?: JSONObject.NULL)
            put("jobs", JSONArray().apply { queue.jobs.forEach { put(jobJson(it)) } })
        }
    }

    private fun isActive(job: BatchJobState): Boolean = job.status == BatchJobStatus.PENDING || job.status == BatchJobStatus.RUNNING

    private fun jobJson(job: BatchJobState): JSONObject = JSONObject().apply {
        put("label", job.job.label)
        put("kind", job.job.kind)
        put("seed", job.job.seed ?: JSONObject.NULL)
        put("prompt", job.job.prompt)
        put("has_image", job.job.image != null)
        put("references", job.job.referenceImages.size)
        put("status", job.status.name.lowercase())
        put("progress", job.progress)
        put("step", job.step)
        put("total_steps", job.totalSteps)
        put("duration_ms", job.durationMs)
        // Live elapsed time lets the page show a real per-step pace, including
        // for a queue that the page only started tracking halfway through.
        put(
            "elapsed_ms",
            job.startedAtMs?.let { started ->
                if (job.status == BatchJobStatus.RUNNING) System.currentTimeMillis() - started else job.durationMs
            } ?: JSONObject.NULL,
        )
        put("error", job.error ?: JSONObject.NULL)
        job.result?.let { result ->
            put("history_id", result.historyId)
            put("seed_out", result.seed)
            put("width", result.width)
            put("height", result.height)
            put("thumb_url", HistoryWebApi.thumbUrl(result.historyId))
            put("image_url", HistoryWebApi.imageUrl(result.historyId))
        }
    }

    private companion object {
        const val TAG = "BatchWebApi"

        fun sizeOf(file: File): Pair<Int, Int>? = BatchGenerationEngine.imageSize(file)

        const val PATH_BATCH = "/api/batch"
        const val PATH_IMAGE = "/api/batch/image"
        const val MAX_IMAGE_BYTES = 32L * 1024 * 1024
        const val ULTRAFIX_SIZE_STEP = 8
        const val MAX_LABEL_LENGTH = 120
        const val MAX_PICTURES_PER_JOB = 16
    }
}
