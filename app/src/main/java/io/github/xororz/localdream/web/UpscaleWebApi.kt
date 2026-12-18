package io.github.xororz.localdream.web

import android.content.Context
import android.graphics.BitmapFactory
import io.github.xororz.localdream.batch.BatchGenerationEngine
import io.github.xororz.localdream.batch.BatchQueueRunner
import io.github.xororz.localdream.data.HistoryManager
import io.github.xororz.localdream.data.Model
import io.github.xororz.localdream.remote.RemoteHostServer
import io.github.xororz.localdream.remote.WebApiException
import io.github.xororz.localdream.remote.WebApiRequest
import io.github.xororz.localdream.remote.WebApiResult
import io.github.xororz.localdream.remote.WebApiUpload
import io.github.xororz.localdream.utils.UPSCALER_NATIVE_SCALE
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
import org.json.JSONObject

/**
 * Super-resolution from the web page: a picture uploaded straight from the
 * browser, or one already in the history, whose upscaled copy is stored in the
 * history as well, as the run screen does.
 */
internal class UpscaleWebApi(
    private val context: Context,
    control: RemoteHostServer.Handler,
    private val runner: BatchQueueRunner,
) : WebApiSection {
    private val engine = UpscaleEngine(context, control)
    private val history = HistoryManager(context)

    override fun uploadLimit(path: String): Long? = if (path == PATH_UPSCALE) MAX_UPLOAD_BYTES else null

    override fun handle(request: WebApiRequest): WebApiResult? {
        if (request.method != "POST" || request.path != PATH_HISTORY_UPSCALE) return null
        val id = request.requireLong("id")
        val upscalerId = request.requireText("upscaler_id")
        val scale = request.int("scale", UPSCALER_NATIVE_SCALE)
        requireInstalled(upscalerId)
        requireIdle()
        if (scale !in SCALES) throw WebApiException(400, "放大倍率只能是 2、3 或 4")

        val item = await { history.getItems(listOf(id)) }.firstOrNull()
            ?: throw WebApiException(404, "记录不存在")
        if (!item.imageFile.isFile) throw WebApiException(404, "图片文件不存在")
        val longSide = maxOf(item.params.width, item.params.height)
        if (longSide <= 0 || longSide * scale > MAX_OUTPUT_EDGE) {
            throw WebApiException(
                400,
                "放大后会超过 $MAX_OUTPUT_EDGE 像素，请选择更小的倍率：${allowedScales(longSide)}",
            )
        }
        val source = BitmapFactory.decodeFile(item.imageFile.path)
            ?: throw WebApiException(404, "无法解码这张图片")
        val result = await { engine.upscale(source, upscalerId, scale) }
        // The copy keeps the picture's model, parameters and mode; only its
        // size and upscaler are new, as for an upscale from the run screen.
        val saved = await {
            history.saveGeneratedImage(
                modelId = item.modelId,
                bitmap = result,
                params = item.params.copy(width = result.width, height = result.height),
                mode = item.mode,
                upscalerId = upscalerId,
            )
        } ?: throw WebApiException(500, "无法把放大结果保存到历史记录")
        return WebApiResult.json(
            200,
            JSONObject().put("ok", true)
                .put("id", saved.id)
                .put("width", result.width)
                .put("height", result.height)
                .put("thumb_url", HistoryWebApi.thumbUrl(saved.id))
                .put("image_url", HistoryWebApi.imageUrl(saved.id)),
        )
    }

    override fun handleUpload(request: WebApiUpload): WebApiResult? {
        if (request.path != PATH_UPSCALE) return null
        val upscalerId = request.query["upscaler"]?.takeIf { it.isNotEmpty() }
            ?: throw WebApiException(400, "缺少 upscaler")
        val scale = request.query["scale"]?.toIntOrNull()?.takeIf { it in SCALES }
            ?: throw WebApiException(400, "放大倍率只能是 2、3 或 4")
        requireInstalled(upscalerId)
        requireIdle()
        if (request.contentLength <= 0) throw WebApiException(400, "没有收到图片")

        val upload = File(File(context.cacheDir, "web_upscale"), "upload-${UUID.randomUUID()}")
        try {
            upload.parentFile?.mkdirs()
            upload.outputStream().use { request.input.copyTo(it) }
            val size = BatchGenerationEngine.imageSize(upload)
                ?: throw WebApiException(415, "不是有效的 PNG 或 JPEG 图片")
            val longSide = maxOf(size.first, size.second)
            if (longSide * UPSCALER_NATIVE_SCALE > MAX_OUTPUT_EDGE) {
                throw WebApiException(413, "图片长边 $longSide 像素，请先缩小到 $MAX_INPUT_EDGE 像素以内")
            }
            val source = BitmapFactory.decodeFile(upload.path)
                ?: throw WebApiException(415, "无法解码这张图片")
            val result = await { engine.upscale(source, upscalerId, scale) }
            val jpeg = java.io.ByteArrayOutputStream()
            result.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, jpeg)
            val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            return WebApiResult.bytes(
                200,
                jpeg.toByteArray(),
                "image/jpeg",
                mapOf(
                    "X-Output-Width" to result.width.toString(),
                    "X-Output-Height" to result.height.toString(),
                    "Content-Disposition" to "attachment; filename=\"localdream-upscaled-$stamp.jpg\"",
                ),
            )
        } finally {
            upload.delete()
        }
    }

    private fun requireInstalled(upscalerId: String) {
        if (upscalerId !in UPSCALER_IDS || !Model.isUpscalerDownloaded(context, upscalerId)) {
            throw WebApiException(400, "放大模型未安装：$upscalerId")
        }
    }

    // An upscale switches the backend to upscaler mode, which would break the
    // job a running queue is about to start.
    private fun requireIdle() {
        if (runner.isActive) throw WebApiException(409, "批量任务正在执行，请等它结束或取消后再放大")
    }

    private fun allowedScales(longSide: Int): String = SCALES.filter { longSide * it <= MAX_OUTPUT_EDGE }.joinToString("、") { "${it}倍" }

    private companion object {
        const val PATH_UPSCALE = "/api/upscale"
        const val PATH_HISTORY_UPSCALE = "/api/history/upscale"
        const val MAX_UPLOAD_BYTES = 64L * 1024 * 1024

        // The model works at 4x; 2x and 3x resize its result.
        val SCALES = listOf(2, 3, UPSCALER_NATIVE_SCALE)

        // Input long side accepted from an upload; 4x of it is the largest
        // picture the backend is asked to produce.
        const val MAX_INPUT_EDGE = 2048
        const val MAX_OUTPUT_EDGE = UPSCALER_NATIVE_SCALE * MAX_INPUT_EDGE
        val UPSCALER_IDS = setOf("upscaler_anime", "upscaler_realistic")
    }
}
