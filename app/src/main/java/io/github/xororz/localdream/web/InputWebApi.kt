package io.github.xororz.localdream.web

import android.content.Context
import io.github.xororz.localdream.batch.BatchGenerationEngine
import io.github.xororz.localdream.data.AppPreferences
import io.github.xororz.localdream.remote.WebApiException
import io.github.xororz.localdream.remote.WebApiRequest
import io.github.xororz.localdream.remote.WebApiResult
import io.github.xororz.localdream.remote.WebApiUpload
import java.io.File
import java.nio.charset.StandardCharsets
import org.json.JSONArray
import org.json.JSONObject

/** The library's folder, in the app's own storage; one library serves every caller. */
internal fun inputLibraryDirectory(context: Context): File = File(context.filesDir, INPUT_DIR)

/** A fresh reader of the library: each call sees the directory as it is now. */
internal fun inputLibrary(context: Context): InputLibrary = InputLibrary.inDirectory(inputLibraryDirectory(context))

/** Thumbnails are cached by picture id, so they go when the picture goes. */
internal fun dropInputThumbnails(context: Context, ids: Collection<Long>) {
    ids.forEach { File(File(context.cacheDir, THUMBNAIL_DIR), "$it.jpg").delete() }
}

private const val INPUT_DIR = "web_inputs"
private const val THUMBNAIL_DIR = "input_thumbs"

/**
 * The input library over the web: the pictures that came from a browser and
 * stay on this device. Pictures uploaded for a task are added by the batch
 * routes; this section lists, serves, accepts, files and removes them.
 */
internal class InputWebApi(
    private val context: Context,
    private val library: InputLibrary,
) : WebApiSection {
    private val thumbnails = HistoryThumbnails(File(context.cacheDir, THUMBNAIL_DIR))

    override fun uploadLimit(path: String): Long? = if (path == PATH_ROOT) InputLibrary.MAX_IMAGE_BYTES else null

    override fun handle(request: WebApiRequest): WebApiResult? {
        if (!request.path.startsWith(PATH_ROOT)) return null
        return when (request.method to request.path.removePrefix(PATH_ROOT)) {
            "GET" to "" -> list(request)
            "GET" to "/image" -> image(request)
            "POST" to "/delete" -> delete(request)
            "POST" to "/move" -> move(request)
            "POST" to "/folder/create" -> folderChange(request) { library.createFolder(it.text("name")) }
            "POST" to "/folder/rename" -> folderChange(request) { library.renameFolder(it.text("name"), it.text("to")) }
            "POST" to "/folder/delete" -> folderChange(request) { library.deleteFolder(it.text("name")) }
            else -> null
        }
    }

    override fun handleUpload(request: WebApiUpload): WebApiResult? {
        if (request.path != PATH_ROOT) return null
        val added = try {
            library.add(
                request.contentLength,
                request.input,
                request.query["name"].orEmpty(),
                ::sizeOf,
                folder = request.query["folder"].orEmpty(),
            )
        } catch (e: InputLibraryException) {
            return WebApiResult.error(e.code, e.message ?: "upload refused")
        }
        return WebApiResult.json(
            200,
            json(added.image).put("duplicate", added.existed).put("filed", added.filed),
        )
    }

    private fun list(request: WebApiRequest): WebApiResult {
        // "all" and an absent folder both mean every picture; an empty one,
        // which is how the pictures outside every folder are named, only those.
        val only = request.query["folder"]?.takeIf { it != "all" }
        val names = library.folders()
        // One read gives the listing and the counts of the same moment.
        val everything = library.list()
        val items = if (only == null) everything else everything.filter { it.folder == only }
        val counts = everything.groupingBy { it.folder }.eachCount()
        return WebApiResult.json(
            200,
            JSONObject().apply {
                put("items", JSONArray().apply { items.forEach { put(json(it)) } })
                put("count", items.size)
                put("total_bytes", items.sumOf { it.bytes })
                put("all_count", everything.size)
                put("all_bytes", everything.sumOf { it.bytes })
                put("unfiled_count", counts[InputLibrary.NO_FOLDER] ?: 0)
                put(
                    "folders",
                    JSONArray().apply {
                        names.forEach { put(JSONObject().put("name", it).put("count", counts[it] ?: 0)) }
                    },
                )
                put("limit_bytes", InputLibrary.MAX_LIBRARY_BYTES)
                put("keep_uploads", AppPreferences.keepWebInputs(context))
            },
        )
    }

    /** Runs a change to the folders and answers with the whole library as it is now. */
    private fun folderChange(request: WebApiRequest, change: (WebApiRequest) -> Unit): WebApiResult = try {
        change(request)
        list(request)
    } catch (e: InputLibraryException) {
        WebApiResult.error(e.code, e.message ?: "folder not changed")
    }

    /** The ids of a command, already checked to be picture ids. */
    private fun idsOf(request: WebApiRequest): List<Long> {
        val ids = request.json.optJSONArray("ids") ?: throw WebApiException(400, "缺少 ids")
        if (ids.length() > MAX_DELETE) throw WebApiException(400, "一次最多涉及 $MAX_DELETE 张图片")
        return (0 until ids.length()).map { index ->
            ids.optLong(index, -1L).also {
                if (it < 0) throw WebApiException(400, "ids 只能是图片编号")
            }
        }
    }

    private fun delete(request: WebApiRequest): WebApiResult {
        val wanted = idsOf(request)
        val deleted = library.delete(wanted)
        dropInputThumbnails(context, wanted)
        return WebApiResult.json(200, JSONObject().put("ok", true).put("deleted", deleted))
    }

    private fun move(request: WebApiRequest): WebApiResult {
        val wanted = idsOf(request)
        val moved = try {
            library.move(wanted, request.text("folder"))
        } catch (e: InputLibraryException) {
            return WebApiResult.error(e.code, e.message ?: "not moved")
        }
        return WebApiResult.json(200, JSONObject().put("ok", true).put("moved", moved))
    }

    private fun image(request: WebApiRequest): WebApiResult {
        val id = request.query["id"]?.toLongOrNull() ?: throw WebApiException(400, "缺少 id")
        val image = library.get(id) ?: throw WebApiException(404, "图片不存在")
        if (request.query["size"] == "thumb") {
            val thumbnail = thumbnails.thumbnail(id, image.file) ?: throw WebApiException(404, "无法生成缩略图")
            return WebApiResult.bytes(200, thumbnail.readBytes(), "image/jpeg", cacheHeaders)
        }
        val disposition = if (request.query["download"] == "1") "attachment" else "inline"
        return WebApiResult.stream(
            image.mime,
            image.file.length(),
            mapOf("Cache-Control" to "private, max-age=86400", "Content-Disposition" to contentDisposition(image, disposition)),
        ) { output -> image.file.inputStream().use { it.copyTo(output) } }
    }

    // The plain filename is ASCII for old clients; filename* carries the name
    // as it was typed, which is usually not ASCII.
    private fun contentDisposition(image: InputImage, kind: String): String {
        val extension = if (image.mime == "image/png") "png" else "jpg"
        val encoded = image.name.toByteArray(StandardCharsets.UTF_8).joinToString("") { byte ->
            val code = byte.toInt() and 0xFF
            // Printable ASCII that is neither reserved nor a percent sign
            // stands as itself; everything else is percent-encoded.
            val plain = code in 0x21..0x7E && code.toChar() !in ALWAYS_ENCODED
            if (plain) code.toChar().toString() else "%%%02X".format(code)
        }
        return "$kind; filename=\"${image.id}.$extension\"; filename*=UTF-8''$encoded"
    }

    private fun json(image: InputImage): JSONObject = JSONObject().apply {
        put("id", image.id)
        put("name", image.name)
        put("mime", image.mime)
        put("bytes", image.bytes)
        put("width", image.width)
        put("height", image.height)
        put("created_at", image.createdAt)
        put("folder", image.folder)
        put("thumb_url", "$PATH_ROOT/image?id=${image.id}&size=thumb")
        put("image_url", "$PATH_ROOT/image?id=${image.id}")
    }

    private companion object {
        const val PATH_ROOT = "/api/inputs"
        const val MAX_DELETE = 2000
        val cacheHeaders = mapOf("Cache-Control" to "private, max-age=86400")
        val ALWAYS_ENCODED = setOf('%', '*', '"', '\'', '(', ')')

        fun sizeOf(file: File): Pair<Int, Int>? = BatchGenerationEngine.imageSize(file)
    }
}
