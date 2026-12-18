package io.github.xororz.localdream.web

import android.content.Context
import android.util.Log
import io.github.xororz.localdream.data.ModelRepository
import io.github.xororz.localdream.data.ModelStorage
import io.github.xororz.localdream.data.convertSd15Model
import io.github.xororz.localdream.data.copyConversionBase
import io.github.xororz.localdream.data.extractFlatZip
import io.github.xororz.localdream.remote.WebApiException
import io.github.xororz.localdream.remote.WebApiRequest
import io.github.xororz.localdream.remote.WebApiResult
import io.github.xororz.localdream.remote.WebApiUpload
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/**
 * Imports a custom model from the web page. A model ZIP is streamed straight
 * into its folder while it uploads. An SD 1.5 checkpoint is uploaded as files,
 * then converted in the background exactly as the app's own import does.
 *
 * One import at a time; the lock only guards the task fields, never the
 * transfer, so the status can be polled while gigabytes are still arriving.
 */
internal class ModelImporter(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onModelAdded: suspend () -> Unit,
) {
    private class Task(val token: String, val modelId: String, val kind: String, val clipSkip: Int, val dir: File) {
        @Volatile
        var phase = PHASE_UPLOADING

        @Volatile
        var receivedBytes = 0L

        // The converter's latest line, or why the import ended.
        @Volatile
        var detail: String? = null

        @Volatile
        var loraCount = 0
        var job: Job? = null
        var process: Process? = null
    }

    private val lock = Any()
    private var task: Task? = null

    fun status(): WebApiResult = WebApiResult.json(200, statusBody())

    fun statusBody(): JSONObject {
        val current = task
        return JSONObject().apply {
            put("phase", current?.phase ?: PHASE_NONE)
            put("model_id", current?.modelId ?: JSONObject.NULL)
            put("kind", current?.kind ?: JSONObject.NULL)
            put("token", current?.token ?: JSONObject.NULL)
            put("received_bytes", current?.receivedBytes ?: 0L)
            put("detail", current?.detail ?: JSONObject.NULL)
        }
    }

    /** Opens a task and its (empty) model folder. */
    fun begin(request: WebApiRequest): WebApiResult {
        val kind = request.text("kind").ifEmpty { KIND_ZIP }
        if (kind != KIND_ZIP && kind != KIND_SD15) throw WebApiException(400, "未知的导入类型")
        val clipSkip = request.int("clip_skip", 1)
        if (clipSkip !in 1..2) throw WebApiException(400, "Clip Skip 只能是 1 或 2")
        val id = ModelIds.of(request.requireText("name"))
        if (ModelRepository.isReservedModelId(id, ModelStorage.ignoresCase(context))) {
            throw WebApiException(400, "该名称与内置模型冲突，请使用其他名称")
        }
        // The installed list decides below whether the folder is in use.
        runBlocking { ModelRepository.getInstance(context).ensureLoaded() }
        return synchronized(lock) {
            if (task?.phase in ACTIVE_PHASES) throw WebApiException(409, "已有导入任务正在进行")
            if (ModelStorage.moveState.value is ModelStorage.MoveState.Moving) {
                throw WebApiException(409, "正在移动模型，请等待移动完成")
            }
            val dir = File(ModelStorage.modelsDir(context), id)
            if (dir.exists()) {
                val installed = ModelRepository.getInstance(context).models.any { it.id == id }
                if (installed) throw WebApiException(409, "已存在同名模型，请先删除它")
                // Left by an import that failed; not a model, so replace it.
                if (!dir.deleteRecursively()) throw WebApiException(500, "无法清理已有的残留目录")
            }
            if (!dir.exists() && !dir.mkdirs()) throw WebApiException(500, "无法创建模型目录")
            task = Task(UUID.randomUUID().toString(), id, kind, clipSkip, dir)
            status()
        }
    }

    /** Adds one uploaded file to the open task. */
    fun upload(request: WebApiUpload): WebApiResult {
        val current = active(request.query["token"])
        if (current.phase != PHASE_UPLOADING) throw WebApiException(409, "该导入任务已结束")
        try {
            if (current.kind == KIND_ZIP) {
                extractFlatZip(request.input, current.dir) { current.receivedBytes += it }
                if (current.receivedBytes == 0L) throw WebApiException(400, "压缩包里没有模型文件")
            } else {
                storeCheckpointPart(current, request)
            }
        } catch (e: WebApiException) {
            discard(current, e.message ?: "导入失败")
            throw e
        } catch (e: Exception) {
            val message = "上传失败：${e.message ?: e.javaClass.simpleName}"
            discard(current, message)
            throw WebApiException(500, message)
        }
        return status()
    }

    private fun storeCheckpointPart(current: Task, request: WebApiUpload) {
        val role = request.query["role"] ?: "model"
        val index = request.query["index"]?.toIntOrNull() ?: 1
        if (index !in 1..MAX_LORAS) throw WebApiException(400, "LoRA 编号无效")
        val name = when (role) {
            "model" -> "model.safetensors"
            "lora" -> "lora.$index.safetensors"
            else -> throw WebApiException(400, "未知的文件用途")
        }
        val partial = File(current.dir, "$name.part")
        try {
            var written = 0L
            partial.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = request.input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    written += count
                    current.receivedBytes += count
                }
            }
            if (written < MIN_WEIGHT_BYTES) throw WebApiException(400, "文件过小，不是有效的模型文件")
            if (!partial.renameTo(File(current.dir, name))) throw IOException("could not move $name into place")
            if (role == "lora") current.loraCount = maxOf(current.loraCount, index)
        } finally {
            partial.delete()
        }
    }

    /** Ends the upload phase: a ZIP becomes a model now, a checkpoint starts converting. */
    fun complete(request: WebApiRequest): WebApiResult = synchronized(lock) {
        val current = active(request.requireText("token"))
        if (current.phase != PHASE_UPLOADING) throw WebApiException(409, "该导入任务已结束")
        if (current.kind == KIND_ZIP) {
            // Same rule as the app's ZIP import: only upscaler archives skip the marker.
            if (current.modelId != ANIME_UPSCALER && current.modelId != REALISTIC_UPSCALER) {
                File(current.dir, "npucustom").createNewFile()
            }
            current.phase = PHASE_DONE
            current.job = scope.launch { onModelAdded() }
        } else {
            if (!File(current.dir, "model.safetensors").isFile) {
                throw WebApiException(400, "尚未收到模型文件")
            }
            writeLoraWeights(current, request.json.optJSONArray("lora_weights"))
            current.phase = PHASE_CONVERTING
            current.job = scope.launch { convert(current) }
        }
        status()
    }

    fun abort(request: WebApiRequest): WebApiResult = synchronized(lock) {
        task?.takeIf { request.text("token").isEmpty() || it.token == request.text("token") }?.let {
            // The converter ignores a cancelled coroutine; it has to be killed.
            it.process?.destroyForcibly()
            it.job?.cancel()
            discard(it, "已取消")
        }
        status()
    }

    private fun writeLoraWeights(current: Task, weights: JSONArray?) {
        for (index in 1..current.loraCount) {
            val weight = weights?.optDouble(index - 1, DEFAULT_LORA_WEIGHT) ?: DEFAULT_LORA_WEIGHT
            if (!weight.isFinite() || weight !in 0.0..MAX_LORA_WEIGHT) {
                throw WebApiException(400, "LoRA 权重需在 0 到 $MAX_LORA_WEIGHT 之间")
            }
            File(current.dir, "lora.$index.weight").writeText(weight.toString())
        }
    }

    private suspend fun convert(current: Task) {
        try {
            copyConversionBase(context, current.dir)
            current.process = null
            val converted = convertSd15Model(
                context,
                current.dir,
                current.clipSkip,
                current.loraCount,
                onStart = { current.process = it },
            ) { line ->
                current.detail = line.take(MAX_DETAIL_LENGTH)
            }
            synchronized(lock) {
                if (current.phase != PHASE_CONVERTING) return
                if (converted) {
                    current.phase = PHASE_DONE
                    current.detail = null
                } else {
                    discard(current, "仅支持 SD1.5 架构的模型文件")
                }
            }
            if (converted) onModelAdded()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Log.e(TAG, "conversion failed", e)
            synchronized(lock) { discard(current, "转换失败：${e.message ?: e.javaClass.simpleName}") }
        }
    }

    private fun active(token: String?): Task = synchronized(lock) {
        task?.takeIf { it.token == token } ?: throw WebApiException(404, "导入任务不存在或已结束")
    }

    // Removes a failed or cancelled import's folder, so it never shows up as a half model.
    private fun discard(current: Task, reason: String) {
        synchronized(lock) {
            if (current.phase == PHASE_DONE || current.phase == PHASE_FAILED) return
            current.dir.deleteRecursively()
            current.detail = reason
            current.phase = PHASE_FAILED
        }
    }

    private companion object {
        const val TAG = "ModelImporter"
        const val KIND_ZIP = "npu_zip"
        const val KIND_SD15 = "sd15"
        const val PHASE_NONE = "none"
        const val PHASE_UPLOADING = "uploading"
        const val PHASE_CONVERTING = "converting"
        const val PHASE_DONE = "done"
        const val PHASE_FAILED = "failed"
        val ACTIVE_PHASES = setOf(PHASE_UPLOADING, PHASE_CONVERTING)

        // The two folders a plain upscaler archive may be extracted into.
        const val ANIME_UPSCALER = "upscaler_anime"
        const val REALISTIC_UPSCALER = "upscaler_realistic"

        const val MAX_LORAS = 10
        const val DEFAULT_LORA_WEIGHT = 1.0
        const val MAX_LORA_WEIGHT = 2.0

        // Anything smaller is not a checkpoint or LoRA, whatever its name says.
        const val MIN_WEIGHT_BYTES = 1024L * 1024
        const val MAX_DETAIL_LENGTH = 200
    }
}
