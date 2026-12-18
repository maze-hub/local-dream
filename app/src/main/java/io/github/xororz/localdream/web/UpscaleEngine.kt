package io.github.xororz.localdream.web

import android.content.Context
import android.graphics.Bitmap
import io.github.xororz.localdream.batch.BackendAwait
import io.github.xororz.localdream.remote.RemoteHostServer
import io.github.xororz.localdream.remote.RemoteProtocol
import io.github.xororz.localdream.remote.WebApiException
import io.github.xororz.localdream.utils.Http
import io.github.xororz.localdream.utils.UPSCALER_NATIVE_SCALE
import io.github.xororz.localdream.utils.performUpscale
import java.util.concurrent.TimeUnit
import kotlin.coroutines.cancellation.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Request

/** Blocks until [block] finishes; for the API handlers, which are not suspend. */
internal fun <T> await(block: suspend () -> T): T = runBlocking { block() }

/**
 * Super-resolution on the device. The picture does not pass through the
 * browser's canvas: the phone decodes it, starts the upscaler-only backend and
 * sends it the raw pixels, the same call the app's own screens make.
 *
 * The result is a decoded bitmap so a history entry and a download are encoded
 * exactly once each.
 */
internal class UpscaleEngine(private val context: Context, private val control: RemoteHostServer.Handler) {
    // One upscale at a time: they share the upscaler backend.
    private val gate = Mutex()

    private val client = Http.client.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(5, TimeUnit.SECONDS)
        .build()

    /**
     * Upscales [source] with the installed upscaler [upscalerId]. The model
     * always works at 4x; a smaller [scale] resizes that result, as in the app.
     */
    suspend fun upscale(source: Bitmap, upscalerId: String, scale: Int): Bitmap = withContext(Dispatchers.IO) {
        gate.withLock {
            BackendAwait.ensure(
                control,
                ::healthy,
                RemoteProtocol.UPSCALER_MODEL_ID,
                512,
                512,
                { message -> WebApiException(502, message) },
                System::currentTimeMillis,
            )
            try {
                performUpscale(context, source, upscalerId, targetScale = scale.coerceIn(1, UPSCALER_NATIVE_SCALE))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                throw WebApiException(502, describeFailure(e))
            }
        }
    }

    private fun healthy(): Boolean = runCatching {
        client.newCall(Request.Builder().url("http://127.0.0.1:${RemoteProtocol.GENERATION_PORT}/health").build())
            .execute().use { it.isSuccessful }
    }.getOrDefault(false)

    // performUpscale only has the backend's status line and JSON body; turn
    // the known failures into something a person can act on.
    private fun describeFailure(e: Exception): String {
        val text = e.message.orEmpty()
        return when {
            text.contains("Failed to initialize upscaler model") ||
                text.contains("QNN runtime is not initialized") ->
                "放大模型无法在这台设备上启动，这颗芯片可能不受放大模型支持"

            text.contains("Failed to create upscaler model") ||
                text.contains("model file not found", ignoreCase = true) ->
                "放大模型文件无法读取，请重新下载该放大模型"

            text.contains("Image data size mismatch") -> "图片数据不完整，请重试"

            text.contains("timed out", ignoreCase = true) -> "放大超时，请重试，或换一张较小的图片"

            else -> "放大服务返回错误：${backendMessage(text)}"
        }
    }

    private fun backendMessage(text: String): String = Regex(""""message"\s*:\s*"([^"]*)"""").find(text)?.groupValues?.get(1) ?: text.take(300)
}
