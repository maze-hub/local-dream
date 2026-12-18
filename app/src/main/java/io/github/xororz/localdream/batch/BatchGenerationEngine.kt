package io.github.xororz.localdream.batch

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Log
import io.github.xororz.localdream.R
import io.github.xororz.localdream.data.GenerationMode
import io.github.xororz.localdream.data.HistoryManager
import io.github.xororz.localdream.data.Model
import io.github.xororz.localdream.data.ModelRepository
import io.github.xororz.localdream.remote.RemoteHostServer
import io.github.xororz.localdream.remote.RemoteHostStatus
import io.github.xororz.localdream.remote.RemoteProtocol
import io.github.xororz.localdream.ui.screens.GenerationParameters
import io.github.xororz.localdream.ui.screens.formatGenerationTime
import io.github.xororz.localdream.ui.screens.ultrafixDenoiseStrength
import io.github.xororz.localdream.utils.Http
import java.io.BufferedReader
import java.io.InputStreamReader
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject

/** Why a queue could not start or a job failed; the message is shown as is. */
class BatchFailure(message: String) : RuntimeException(message)

/**
 * Runs the jobs of a batch queue on the local native backend and stores each
 * result in the generation history, the same way the run screen does.
 */
class BatchGenerationEngine(
    private val context: Context,
    // Starts the backend and reports its state; the same handler the control
    // routes use, so a queue and a browser command never disagree about it.
    private val control: RemoteHostServer.Handler,
    private val now: () -> Long = System::currentTimeMillis,
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) : BatchEngine {
    private val history = HistoryManager(context)

    // The in-flight /generate call; abort() closes it, which makes the backend
    // stop computing a result nobody will read.
    @Volatile
    private var activeCall: Call? = null

    @Volatile
    private var model: Model? = null

    // One request can stream for many minutes on a large model.
    private val client = Http.client.newBuilder()
        .connectTimeout(30, TimeUnit.SECONDS)
        .readTimeout(1, TimeUnit.HOURS)
        .writeTimeout(10, TimeUnit.MINUTES)
        .build()

    override suspend fun prepare(settings: BatchSettings): Unit = withContext(Dispatchers.IO) {
        val repository = ModelRepository.getInstance(context)
        repository.ensureLoaded()
        val found = repository.models.find { it.id == settings.modelId && it.isDownloaded }
            ?: throw BatchFailure("模型不存在或未安装")
        model = found
        ensureBackend(found, settings)
    }

    override suspend fun run(
        job: BatchJob,
        settings: BatchSettings,
        onProgress: (step: Int, totalSteps: Int, preview: String?) -> Unit,
    ): BatchJobResult = withContext(Dispatchers.IO) {
        val current = model ?: throw BatchFailure("模型尚未准备")
        val startedAt = now()
        val payload = requestFor(job, settings).toString().toRequestBody(JSON_MEDIA)
        val call = client.newCall(Request.Builder().url("$BACKEND/generate").post(payload).build())
        activeCall = call
        log("generate ${job.kind} ${job.width}x${job.height}, ${stepsFor(settings)} steps")
        try {
            val complete = call.execute().use { response ->
                if (!response.isSuccessful) {
                    throw BatchFailure(context.getString(R.string.error_request_failed, response.code.toString()))
                }
                readEvents(response.body?.byteStream() ?: throw BatchFailure("生成服务返回了空响应"), onProgress)
            }
            val encoded = complete.optString("image")
            if (encoded.isEmpty()) throw BatchFailure("生成结果中没有图像")
            val seed = complete.optLong("seed", job.seed ?: 0L)
            val resultWidth = complete.optInt("width", job.width)
            val resultHeight = complete.optInt("height", job.height)
            val mode = modeFor(job, settings, current)
            val item = history.saveEncodedImage(
                modelId = settings.modelId,
                imageBytes = Base64.getDecoder().decode(encoded),
                isJpeg = complete.optString("format", "png") == "jpeg",
                params = GenerationParameters(
                    steps = stepsFor(settings),
                    cfg = settings.cfg,
                    seed = seed,
                    prompt = job.prompt,
                    negativePrompt = job.negativePrompt,
                    generationTime = formatGenerationTime(now() - startedAt),
                    // The result is the source of truth: SDXL crops a non-1:1
                    // aspect out of its 1024 canvas, as on the run screen.
                    width = resultWidth,
                    height = resultHeight,
                    runOnCpu = current.runOnCpu,
                    denoiseStrength = denoiseFor(settings),
                    useOpenCL = settings.useOpenCl,
                    scheduler = settings.scheduler,
                    mode = mode,
                ),
                mode = mode,
            ) ?: throw BatchFailure("无法把生成结果保存到历史记录")
            log("job ${job.label} saved as history ${item.id} after ${now() - startedAt} ms")
            BatchJobResult(item.id, seed, resultWidth, resultHeight)
        } finally {
            activeCall = null
        }
    }

    override fun abort() {
        activeCall?.cancel()
    }

    private suspend fun ensureBackend(model: Model, settings: BatchSettings) {
        val selection = control.select(
            JSONObject()
                .put("model_id", model.id)
                .put("width", settings.width)
                .put("height", settings.height),
        )
        if (selection.code != 200) {
            throw BatchFailure(selection.body.optString("error").ifEmpty { "无法启动生成后端" })
        }
        val deadline = now() + PREPARE_TIMEOUT_MS
        var errors = 0
        while (true) {
            val status = RemoteHostStatus.fromJson(control.status())
            val ownError = status.errorModelId == null || status.errorModelId == model.id
            if (status.state == RemoteProtocol.STATE_ERROR && ownError) {
                // The state may still describe a previous selection for a moment.
                errors += 1
                if (errors >= 2) throw BatchFailure(status.message ?: "后端启动失败")
            } else {
                errors = 0
            }
            val serving = status.state == RemoteProtocol.STATE_RUNNING &&
                status.servingModelId == model.id &&
                status.width == settings.width && status.height == settings.height
            if (serving && healthy()) return
            if (now() > deadline) throw BatchFailure("等待后端就绪超时（180 秒）")
            delay(POLL_INTERVAL_MS)
        }
    }

    private fun healthy(): Boolean = runCatching {
        client.newCall(Request.Builder().url("$BACKEND/health").build()).execute().use { it.isSuccessful }
    }.getOrDefault(false)

    /** Reads the SSE stream up to the complete event, forwarding each step. */
    private fun readEvents(
        stream: java.io.InputStream,
        onProgress: (step: Int, totalSteps: Int, preview: String?) -> Unit,
    ): JSONObject = BufferedReader(InputStreamReader(stream)).use { reader ->
        while (true) {
            val line = reader.readLine() ?: break
            if (!line.startsWith(DATA_PREFIX)) continue
            val data = line.substring(DATA_PREFIX.length).trim()
            if (data == "[DONE]") break
            val message = try {
                JSONObject(data)
            } catch (_: Exception) {
                continue
            }
            when (message.optString("type")) {
                "progress" -> onProgress(
                    message.optInt("step"),
                    message.optInt("total_steps"),
                    message.optString("image").ifEmpty { null },
                )

                "complete" -> return message

                "error" -> throw BatchFailure(message.optString("message").ifEmpty { "生成失败" })
            }
        }
        throw BatchFailure("生成服务没有返回完成消息")
    }

    private fun requestFor(job: BatchJob, settings: BatchSettings): JSONObject = JSONObject().apply {
        put("prompt", job.prompt)
        put("negative_prompt", job.negativePrompt)
        put("steps", stepsFor(settings))
        put("cfg", settings.cfg)
        // Steps come back as small JPEGs; the result as lossless PNG, which is
        // what the history keeps. UltraFix results are 4x-class, so they are
        // JPEG, also as the history would store them.
        put("preview_format", "jpeg")
        put("output_format", if (settings.ultrafix) "jpeg" else "png")
        put("width", job.width)
        put("height", job.height)
        put("denoise_strength", denoiseFor(settings))
        put("use_opencl", settings.useOpenCl)
        put("scheduler", settings.scheduler)
        // UltraFix never streams previews: each one would tile-decode the
        // whole image (the backend rejects it as well).
        put("show_diffusion_process", !settings.ultrafix)
        put("show_diffusion_stride", 1)
        if (settings.ultrafix) {
            put("ultrafix", true)
            put("tile_size", maxOf(job.width, job.height))
        } else {
            settings.aspectRatio?.let { put("aspect_ratio", it) }
        }
        job.seed?.let { put("seed", it) }
        job.image?.let { put("image", base64Of(it)) }
        job.mask?.let { put("mask", base64Of(it)) }
        if (settings.referenceImages.isNotEmpty()) {
            put("reference_images", JSONArray(settings.referenceImages.map { base64Of(it) }))
        }
    }

    private fun base64Of(image: StagedImage): String = Base64.getEncoder().encodeToString(image.file.readBytes())

    private fun stepsFor(settings: BatchSettings): Int = if (settings.ultrafix) settings.ultrafixSteps else settings.steps

    // UltraFix states its denoise as a number of steps; see ultrafixDenoiseStrength.
    private fun denoiseFor(settings: BatchSettings): Float = if (settings.ultrafix) {
        ultrafixDenoiseStrength(settings.ultrafixDenoiseSteps, settings.ultrafixSteps)
    } else {
        settings.denoiseStrength
    }

    private fun modeFor(job: BatchJob, settings: BatchSettings, model: Model): GenerationMode {
        val editsReferences = settings.referenceImages.isNotEmpty() &&
            (model.ditKind == "klein" || model.ditKind == "qwen21")
        return when {
            settings.ultrafix -> GenerationMode.ULTRAFIX
            editsReferences -> GenerationMode.EDIT
            job.mask != null -> GenerationMode.INPAINT
            job.image != null -> GenerationMode.IMG2IMG
            else -> GenerationMode.TXT2IMG
        }
    }

    companion object {
        private const val TAG = "BatchGenerationEngine"
        private const val BACKEND = "http://127.0.0.1:${RemoteProtocol.GENERATION_PORT}"
        private const val DATA_PREFIX = "data: "
        private const val PREPARE_TIMEOUT_MS = 180_000L
        private const val POLL_INTERVAL_MS = 850L
        private val JSON_MEDIA = "application/json".toMediaType()

        /** Pixel size of an UltraFix source, without decoding it. */
        fun imageSize(file: java.io.File): Pair<Int, Int>? {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(file.path, bounds)
            val width = bounds.outWidth
            val height = bounds.outHeight
            return if (width > 0 && height > 0) width to height else null
        }

        /** Short edge, size step and longest edge UltraFix asks of an image (SDXL). */
        const val ULTRAFIX_MIN_EDGE = 1024
        const val ULTRAFIX_MAX_EDGE = 8192
    }
}
