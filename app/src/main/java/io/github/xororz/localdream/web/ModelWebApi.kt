package io.github.xororz.localdream.web

import android.content.Context
import android.content.Intent
import android.os.Build
import io.github.xororz.localdream.data.DitEngine
import io.github.xororz.localdream.data.Model
import io.github.xororz.localdream.data.ModelRepository
import io.github.xororz.localdream.data.ModelStorage
import io.github.xororz.localdream.data.PinnedModels
import io.github.xororz.localdream.data.RenameResult
import io.github.xororz.localdream.data.UpscalerModel
import io.github.xororz.localdream.data.UpscalerRepository
import io.github.xororz.localdream.remote.RemoteProtocol
import io.github.xororz.localdream.remote.WebApiException
import io.github.xororz.localdream.remote.WebApiRequest
import io.github.xororz.localdream.remote.WebApiResult
import io.github.xororz.localdream.remote.WebApiUpload
import io.github.xororz.localdream.service.BackendService
import io.github.xororz.localdream.service.ModelDownloadService
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** Model management of the app's model list and settings drawer, for the web page. */
internal class ModelWebApi(
    private val context: Context,
    scope: CoroutineScope,
) : WebApiSection {
    private val importer = ModelImporter(context, scope) {
        ModelRepository.getInstance(context).refreshAllModels()
    }

    override fun uploadLimit(path: String): Long? = when (path) {
        "$PATH_IMPORT/upload" -> MAX_ARCHIVE_BYTES
        PATH_EMBEDDING_IMPORT -> MAX_EMBEDDING_BYTES
        else -> null
    }

    override fun handle(request: WebApiRequest): WebApiResult? {
        if (!request.path.startsWith(PATH_MODELS) && !request.path.startsWith(PATH_EMBEDDINGS) &&
            !request.path.startsWith(PATH_FILES)
        ) {
            return null
        }
        return when (request.method to request.path) {
            "GET" to PATH_MODELS -> catalog()
            "POST" to "$PATH_MODELS/download" -> download(request)
            "POST" to "$PATH_MODELS/cancel_download" -> cancelDownload()
            "POST" to "$PATH_MODELS/delete" -> delete(request)
            "POST" to "$PATH_MODELS/rename" -> rename(request)
            "POST" to "$PATH_MODELS/pin" -> pin(request)
            "GET" to PATH_IMPORT -> importer.status()
            "POST" to "$PATH_IMPORT/begin" -> importer.begin(request)
            "POST" to "$PATH_IMPORT/complete" -> importer.complete(request)
            "POST" to "$PATH_IMPORT/abort" -> importer.abort(request)
            "GET" to PATH_EMBEDDINGS -> embeddings()
            "POST" to "$PATH_EMBEDDINGS/delete" -> deleteEmbedding(request)
            "GET" to PATH_FILES -> files()
            "POST" to "$PATH_FILES/delete" -> deleteFile(request)
            "POST" to "$PATH_FILES/clear_cache" -> clearCache(request)
            else -> WebApiResult.error(404, "not found")
        }
    }

    override fun handleUpload(request: WebApiUpload): WebApiResult? = when (request.path) {
        "$PATH_IMPORT/upload" -> importer.upload(request)
        PATH_EMBEDDING_IMPORT -> importEmbedding(request)
        else -> null
    }

    private fun catalog(): WebApiResult {
        val repository = ModelRepository.getInstance(context)
        val upscalerRepository = UpscalerRepository.getInstance(context)
        runBlocking {
            repository.refreshAllModels()
            // Rebuilt on every read: a download started from here, with no
            // dialog open to refresh it, would otherwise stay "not installed".
            upscalerRepository.ensureLoaded()
            upscalerRepository.refreshBaseUrl()
        }
        val models = repository.models
        val pinned = PinnedModels.get(context).toSet()
        val upscalers = upscalerRepository.upscalers
        return WebApiResult.json(
            200,
            JSONObject().apply {
                put(
                    "device",
                    JSONObject()
                        .put(
                            "soc",
                            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) Build.SOC_MODEL else "unknown",
                        )
                        .put("qualcomm", Model.isQualcommDevice())
                        .put("supported", Model.isDeviceSupported())
                        .put("dit", DitEngine.isSupportedDevice()),
                )
                put("storage", StorageInfo.json(context))
                put("download", downloadState())
                put("import", importer.statusBody())
                put("pinned", JSONArray(pinned))
                put("models", JSONArray().apply { models.forEach { put(modelJson(it, it.id in pinned)) } })
                put("upscalers", JSONArray().apply { upscalers.forEach { put(upscalerJson(it)) } })
                put("embeddings", embeddingsJson())
                put("folders", foldersJson())
            },
        )
    }

    private fun modelJson(model: Model, pinned: Boolean): JSONObject = JSONObject().apply {
        val dir = File(Model.getModelsDir(context), model.id)
        put("id", model.id)
        put("name", model.name)
        put("description", model.description)
        put("downloaded", model.isDownloaded)
        put("downloadable", !model.isCustom && (model.fileUri.isNotEmpty() || model.packageFiles.isNotEmpty()))
        put("is_custom", model.isCustom)
        put("run_on_cpu", model.runOnCpu)
        put("is_sdxl", model.isSdxl)
        put("is_anima", model.isAnima)
        put("dit_kind", model.ditKind)
        put("generation_size", model.generationSize)
        put("size_label", model.approximateSize)
        put("backend_type", model.backendType)
        put("pinned", pinned)
        put("size_bytes", sizeOf(dir))
        put("file_count", dir.listFiles()?.count { it.isFile } ?: 0)
    }

    private fun upscalerJson(upscaler: UpscalerModel): JSONObject = JSONObject().apply {
        put("id", upscaler.id)
        put("name", upscaler.name)
        put("description", upscaler.description)
        put("downloaded", upscaler.isDownloaded)
        put("size_bytes", sizeOf(File(Model.getModelsDir(context), upscaler.id)))
    }

    private fun downloadState(): JSONObject {
        val state = ModelDownloadService.downloadState.value
        return when (state) {
            is ModelDownloadService.DownloadState.Downloading -> JSONObject()
                .put("state", "downloading")
                .put("model_id", state.modelId)
                .put("progress", state.progress.toDouble())
                .put("downloaded_bytes", state.downloadedBytes)
                .put("total_bytes", state.totalBytes)

            is ModelDownloadService.DownloadState.Extracting -> JSONObject()
                .put("state", "extracting")
                .put("model_id", state.modelId)

            is ModelDownloadService.DownloadState.Success -> JSONObject()
                .put("state", "success")
                .put("model_id", state.modelId)

            is ModelDownloadService.DownloadState.Error -> JSONObject()
                .put("state", "error")
                .put("model_id", state.modelId)
                .put("message", state.message)

            else -> JSONObject().put("state", "idle")
        }
    }

    private fun download(request: WebApiRequest): WebApiResult {
        val id = request.requireText("id")
        val state = ModelDownloadService.downloadState.value
        if (state is ModelDownloadService.DownloadState.Downloading ||
            state is ModelDownloadService.DownloadState.Extracting
        ) {
            throw WebApiException(409, "已有下载任务正在进行")
        }
        val repository = ModelRepository.getInstance(context)
        val upscalerRepository = UpscalerRepository.getInstance(context)
        runBlocking {
            repository.ensureLoaded()
            upscalerRepository.ensureLoaded()
            upscalerRepository.refreshBaseUrl()
        }
        val model = repository.models.find { it.id == id }
        val upscaler = upscalerRepository.upscalers.find { it.id == id }
        when {
            model != null && model.isCustom -> throw WebApiException(400, "自定义模型无法下载")

            model != null && !model.isDownloaded && (model.fileUri.isNotEmpty() || model.packageFiles.isNotEmpty()) ->
                startDownload { model.startDownload(context) }

            model != null -> throw WebApiException(400, "该模型已经安装")

            upscaler != null && !upscaler.isDownloaded -> startDownload { upscaler.startDownload(context) }

            upscaler != null -> throw WebApiException(400, "该放大模型已经安装")

            else -> throw WebApiException(404, "模型不存在")
        }
        return WebApiResult.json(200, downloadState())
    }

    // Starting the download service is refused when the app is in the
    // background on Android 12+; say so instead of failing silently.
    private fun startDownload(start: () -> Unit) {
        try {
            start()
        } catch (e: Exception) {
            throw WebApiException(503, "无法启动下载：请解锁手机并保持 Local Dream 在前台")
        }
    }

    private fun cancelDownload(): WebApiResult {
        context.startService(
            Intent(context, ModelDownloadService::class.java)
                .setAction(ModelDownloadService.ACTION_CANCEL_DOWNLOAD),
        )
        return WebApiResult.ok()
    }

    private fun delete(request: WebApiRequest): WebApiResult {
        val id = ModelIds.fileName(request.requireText("id"))
        val keepHistory = request.bool("keep_history", true)
        if (isServedByBackend(id)) throw WebApiException(409, "模型正在被生成后端使用，请先停止后端")
        val repository = ModelRepository.getInstance(context)
        runBlocking { repository.ensureLoaded() }
        val model = repository.models.find { it.id == id && it.isDownloaded }
        if (model != null) {
            if (!runBlocking { model.deleteModel(context, keepHistory) }) throw WebApiException(500, "删除失败")
        } else {
            // An upscaler, or a folder an interrupted download left behind.
            val dir = File(ModelStorage.modelsDir(context), id)
            if (!dir.isDirectory) throw WebApiException(404, "模型不存在")
            if (!dir.deleteRecursively()) throw WebApiException(500, "删除失败")
        }
        runBlocking {
            repository.refreshAllModels()
            UpscalerRepository.getInstance(context).refreshUpscalerState(id)
        }
        return WebApiResult.ok()
    }

    // Upscaler weights are loaded by the standalone upscaler backend.
    private fun isServedByBackend(id: String): Boolean {
        val serving = BackendService.servingModelId.value
        return BackendService.backendState.value.let {
            it is BackendService.BackendState.Starting || it is BackendService.BackendState.Running
        } && (serving == id || (serving == RemoteProtocol.UPSCALER_MODEL_ID && id.startsWith("upscaler_")))
    }

    private fun rename(request: WebApiRequest): WebApiResult {
        val id = ModelIds.fileName(request.requireText("id"))
        val repository = ModelRepository.getInstance(context)
        runBlocking { repository.ensureLoaded() }
        val model = repository.models.find { it.id == id } ?: throw WebApiException(404, "模型不存在")
        if (!model.isCustom) throw WebApiException(400, "只能重命名自定义模型")
        if (isServedByBackend(id)) throw WebApiException(409, "模型正在被生成后端使用，请先停止后端")
        when (val result = runBlocking { model.rename(context, request.requireText("name")) }) {
            is RenameResult.Success -> Unit

            is RenameResult.Error -> throw WebApiException(
                when (result.reason) {
                    RenameResult.Reason.BlankName -> 400
                    RenameResult.Reason.Reserved -> 400
                    RenameResult.Reason.Exists -> 409
                    RenameResult.Reason.Io -> 500
                },
                when (result.reason) {
                    RenameResult.Reason.BlankName -> "模型名称不能为空"
                    RenameResult.Reason.Reserved -> "该名称与内置模型冲突，请使用其他名称"
                    RenameResult.Reason.Exists -> "已存在同名模型"
                    RenameResult.Reason.Io -> "重命名失败，模型可能正在被使用"
                },
            )
        }
        runBlocking { repository.refreshAllModels() }
        return WebApiResult.ok()
    }

    private fun pin(request: WebApiRequest): WebApiResult {
        val id = ModelIds.fileName(request.requireText("id"))
        val pinned = request.bool("pinned", true)
        if (pinned) PinnedModels.pin(context, listOf(id)) else PinnedModels.unpin(context, listOf(id))
        return WebApiResult.ok()
    }

    private fun embeddings(): WebApiResult = WebApiResult.json(200, JSONObject().put("embeddings", embeddingsJson()))

    private fun embeddingsJson(): JSONArray {
        val files = ModelStorage.embeddingsDir(context).listFiles()
            ?.filter { it.isFile && it.extension == "safetensors" }
            ?.sortedBy { it.name }
            .orEmpty()
        return JSONArray().apply {
            files.forEach { put(JSONObject().put("name", it.name).put("bytes", it.length())) }
        }
    }

    private fun importEmbedding(request: WebApiUpload): WebApiResult {
        val name = ModelIds.fileName(request.query["name"].orEmpty())
        if (!name.endsWith(".safetensors", ignoreCase = true)) {
            throw WebApiException(400, "Embedding 文件必须以 .safetensors 结尾")
        }
        val target = File(ModelStorage.embeddingsDir(context).apply { mkdirs() }, name)
        val partial = File(target.parentFile, "$name.part")
        try {
            var written = 0L
            partial.outputStream().use { output ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val count = request.input.read(buffer)
                    if (count < 0) break
                    output.write(buffer, 0, count)
                    written += count
                }
            }
            if (written == 0L) throw WebApiException(400, "没有收到文件内容")
            // Replacing an embedding of the same name is what the app's import does.
            target.delete()
            if (!partial.renameTo(target)) throw WebApiException(500, "无法保存 Embedding")
        } finally {
            partial.delete()
        }
        return embeddings()
    }

    private fun deleteEmbedding(request: WebApiRequest): WebApiResult {
        val name = ModelIds.fileName(request.requireText("name"))
        val file = File(ModelStorage.embeddingsDir(context), name)
        if (!file.isFile) throw WebApiException(404, "Embedding 不存在")
        if (!file.delete()) throw WebApiException(500, "删除失败")
        return embeddings()
    }

    private fun files(): WebApiResult = WebApiResult.json(200, JSONObject().put("folders", foldersJson()))

    private fun foldersJson(): JSONArray {
        val folders = ModelStorage.modelsDir(context).listFiles().orEmpty()
            .filter { it.isDirectory }
            .sortedBy { it.name }
        return JSONArray().apply {
            folders.forEach { dir ->
                put(
                    JSONObject()
                        .put("name", dir.name)
                        .put(
                            "files",
                            JSONArray().apply {
                                dir.listFiles().orEmpty().filter { it.isFile }.sortedBy { it.name }
                                    .forEach { put(JSONObject().put("name", it.name).put("bytes", it.length())) }
                            },
                        )
                        .put("cache_bytes", sizeOf(File(dir, "cache"))),
                )
            }
        }
    }

    private fun deleteFile(request: WebApiRequest): WebApiResult {
        val folderName = request.requireText("folder")
        val folder = modelFolder(folderName)
        val file = File(folder, ModelIds.fileName(request.requireText("name")))
        if (!file.isFile) throw WebApiException(404, "文件不存在")
        // A file that is still being downloaded would come back broken, and the
        // backend reads model files lazily: removing one under it fails the
        // next request. Other models may keep running meanwhile.
        val download = ModelDownloadService.downloadState.value
        if (download is ModelDownloadService.DownloadState.Downloading ||
            download is ModelDownloadService.DownloadState.Extracting
        ) {
            throw WebApiException(409, "请先等待下载完成")
        }
        if (isServedByBackend(folderName)) throw WebApiException(409, "该模型正被生成后端使用，请先停止后端")
        if (!file.delete()) throw WebApiException(500, "删除失败")
        return files()
    }

    private fun clearCache(request: WebApiRequest): WebApiResult {
        val cache = File(modelFolder(request.requireText("folder")), "cache")
        if (cache.isDirectory && !cache.deleteRecursively()) throw WebApiException(500, "清除缓存失败")
        return files()
    }

    // A folder directly under models/; the name is validated so it cannot climb out.
    private fun modelFolder(name: String): File {
        val folder = File(ModelStorage.modelsDir(context), ModelIds.fileName(name))
        if (!folder.isDirectory) throw WebApiException(404, "模型目录不存在")
        return folder
    }

    private fun sizeOf(dir: File): Long = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    private companion object {
        const val PATH_MODELS = "/api/models"
        const val PATH_IMPORT = "/api/models/import"
        const val PATH_EMBEDDINGS = "/api/embeddings"
        const val PATH_EMBEDDING_IMPORT = "/api/embeddings/import"
        const val PATH_FILES = "/api/files"
        const val MAX_ARCHIVE_BYTES = 32L * 1024 * 1024 * 1024
        const val MAX_EMBEDDING_BYTES = 2L * 1024 * 1024 * 1024
    }
}
