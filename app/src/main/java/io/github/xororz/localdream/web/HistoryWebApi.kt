package io.github.xororz.localdream.web

import android.content.Context
import io.github.xororz.localdream.data.FavoriteFilter
import io.github.xororz.localdream.data.GenerationMode
import io.github.xororz.localdream.data.HistoryFilter
import io.github.xororz.localdream.data.HistoryItem
import io.github.xororz.localdream.data.HistoryManager
import io.github.xororz.localdream.data.ModelRepository
import io.github.xororz.localdream.data.db.AppDatabase
import io.github.xororz.localdream.remote.WebApiException
import io.github.xororz.localdream.remote.WebApiRequest
import io.github.xororz.localdream.remote.WebApiResult
import io.github.xororz.localdream.remote.WebApiUpload
import java.io.File
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject

/** The generation history: browsing, images, favorites, deletion and backups. */
internal class HistoryWebApi(private val context: Context) : WebApiSection {
    private val history = HistoryManager(context)
    private val thumbnails = HistoryThumbnails(File(context.cacheDir, "history_thumbs"))
    private val backups = HistoryBackupRoutes(context)

    override fun uploadLimit(path: String): Long? = if (path == PATH_IMPORT) MAX_BACKUP_BYTES else null

    override fun handle(request: WebApiRequest): WebApiResult? {
        if (!request.path.startsWith(PATH_ROOT)) return null
        return when (request.method to request.path.removePrefix(PATH_ROOT)) {
            "GET" to "" -> list(request)
            "GET" to "/image" -> image(request)
            "GET" to "/backup" -> backups.export(request.query["favorites"] == "1")
            "POST" to "/favorite" -> favorite(request)
            "POST" to "/delete" -> delete(request)
            else -> null
        }
    }

    override fun handleUpload(request: WebApiUpload): WebApiResult? {
        if (request.path != PATH_IMPORT) return null
        return backups.import(request.input, request.contentLength)
    }

    private fun list(request: WebApiRequest): WebApiResult {
        val limit = request.query["limit"]?.toIntOrNull()?.coerceIn(1, MAX_PAGE_SIZE) ?: DEFAULT_PAGE_SIZE
        val offset = request.query["offset"]?.toIntOrNull()?.coerceAtLeast(0) ?: 0
        val filter = filterOf(request)
        val names = modelNames()
        // Count and rows are read as one consistent pair for the same filter.
        val total = runBlocking { history.count(filter) }
        val items = runBlocking { history.page(filter, limit, offset) }
        val known = runBlocking { history.observeKnownModelIds().first() }
        return WebApiResult.json(
            200,
            JSONObject().apply {
                put("total", total)
                put("offset", offset)
                put("limit", limit)
                put("models", JSONArray(known.sorted()))
                put("items", JSONArray().apply { items.forEach { put(itemJson(it, names)) } })
            },
        )
    }

    private fun filterOf(request: WebApiRequest): HistoryFilter {
        val models = request.query["model"]?.split(',')?.map { it.trim() }?.filter { it.isNotEmpty() }
            ?.toSet()?.takeIf { it.isNotEmpty() }
        val modes = request.query["mode"]?.split(',')?.mapNotNull { name ->
            GenerationMode.entries.firstOrNull { it.name.equals(name.trim(), ignoreCase = true) }
        }?.toSet()?.takeIf { it.isNotEmpty() }
        val favorites = if (request.query["favorite"] == "1") setOf(FavoriteFilter.FAVORITE) else null
        val search = request.query["q"]?.trim()?.takeIf { it.isNotEmpty() }
        return HistoryFilter(
            modelIds = models,
            modes = modes,
            favorites = favorites,
            promptSubstring = search,
            descending = request.query["sort"] != "asc",
        )
    }

    private fun modelNames(): Map<String, String> = runBlocking {
        val repository = ModelRepository.getInstance(context)
        repository.ensureLoaded()
        repository.models.associate { it.id to it.name }
    }

    private fun favorite(request: WebApiRequest): WebApiResult {
        val id = request.requireLong("id")
        val favorite = request.bool("favorite", true)
        if (!runBlocking { history.setFavorite(id, favorite) }) throw WebApiException(404, "记录不存在")
        return WebApiResult.ok()
    }

    private fun delete(request: WebApiRequest): WebApiResult {
        val ids = request.json.optJSONArray("ids") ?: throw WebApiException(400, "缺少 ids")
        if (ids.length() > MAX_DELETE) throw WebApiException(400, "一次最多删除 $MAX_DELETE 条记录")
        val wanted = (0 until ids.length()).map { index ->
            val id = ids.optLong(index, -1L)
            if (id < 0) throw WebApiException(400, "ids 只能是记录编号")
            id
        }
        val deleted = runBlocking { history.deleteHistoryItems(history.getItems(wanted)) }
        return WebApiResult.json(200, JSONObject().put("ok", true).put("deleted", deleted))
    }

    private fun image(request: WebApiRequest): WebApiResult {
        val id = request.query["id"]?.toLongOrNull() ?: throw WebApiException(400, "缺少 id")
        val entity = runBlocking { AppDatabase.get(context).historyDao().getById(id) }
            ?: throw WebApiException(404, "记录不存在")
        val source = resolveHistoryFile(context.filesDir, entity.imagePath)
            ?: throw WebApiException(404, "图片文件不存在")
        if (request.query["size"] == "thumb") {
            val thumbnail = thumbnails.thumbnail(id, source) ?: throw WebApiException(404, "无法生成缩略图")
            return WebApiResult.bytes(200, thumbnail.readBytes(), "image/jpeg", imageCacheHeaders)
        }
        val extension = if (entity.imagePath.endsWith(".jpg")) "jpg" else "png"
        val disposition = if (request.query["download"] == "1") "attachment" else "inline"
        return WebApiResult.stream(
            if (extension == "jpg") "image/jpeg" else "image/png",
            source.length(),
            mapOf(
                "Cache-Control" to "private, max-age=86400",
                "Content-Disposition" to "$disposition; filename=\"localdream-$id.$extension\"",
            ),
        ) { output -> source.inputStream().use { it.copyTo(output) } }
    }

    private fun itemJson(item: HistoryItem, names: Map<String, String>): JSONObject = JSONObject().apply {
        val params = item.params
        put("id", item.id)
        put("model_id", item.modelId)
        put("model_name", names[item.modelId] ?: item.modelId)
        put("timestamp", item.timestamp)
        put("width", params.width)
        put("height", params.height)
        put("mode", item.mode.name)
        put("favorite", item.favorite)
        put("seed", params.seed ?: JSONObject.NULL)
        put("steps", params.steps)
        put("cfg", round(params.cfg))
        put("scheduler", params.scheduler)
        // 0.6 is stored as a float; show it as 0.6, not 0.6000000238418579.
        put("denoise", round(params.denoiseStrength))
        put("run_on_cpu", params.runOnCpu)
        put("use_opencl", params.useOpenCL)
        put("generation_time", params.generationTime ?: JSONObject.NULL)
        put("prompt", params.prompt)
        put("negative_prompt", params.negativePrompt)
        put("upscaler_id", item.upscalerId ?: JSONObject.NULL)
        put("file_bytes", item.imageFile.length())
        put("thumb_url", thumbUrl(item.id))
        put("image_url", imageUrl(item.id))
    }

    companion object {
        private const val PATH_ROOT = "/api/history"
        private const val PATH_IMPORT = "/api/history/backup/import"
        private const val DEFAULT_PAGE_SIZE = 60
        private const val MAX_PAGE_SIZE = 200
        private const val MAX_DELETE = 500
        private const val MAX_BACKUP_BYTES = 64L * 1024 * 1024 * 1024
        private val imageCacheHeaders = mapOf("Cache-Control" to "private, max-age=86400")

        fun thumbUrl(id: Long): String = "$PATH_ROOT/image?id=$id&size=thumb"
        fun imageUrl(id: Long): String = "$PATH_ROOT/image?id=$id"
    }
}

/**
 * The picture a history row names. Rows store `history/<model id>/<file>`
 * relative to the app's files directory; a model id that tried to climb out
 * of the history folder resolves to null.
 */
internal fun resolveHistoryFile(filesDir: File, relativePath: String): File? {
    val root = File(filesDir, "history").canonicalFile
    val file = File(filesDir, relativePath).canonicalFile
    if (!file.path.startsWith(root.path + File.separator)) return null
    return file.takeIf { it.isFile }
}

private fun round(value: Float): Double = Math.round(value * 100.0) / 100.0
