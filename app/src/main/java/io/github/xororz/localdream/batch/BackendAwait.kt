package io.github.xororz.localdream.batch

import io.github.xororz.localdream.remote.RemoteHostServer
import io.github.xororz.localdream.remote.RemoteHostStatus
import io.github.xororz.localdream.remote.RemoteProtocol
import kotlinx.coroutines.delay
import org.json.JSONObject

/**
 * Starts the native backend for one model through [control] and returns once
 * it is serving that model and answers [healthy]. Shared by the batch queue,
 * which starts a diffusion model, and by super-resolution, which starts the
 * upscaler-only backend.
 */
internal object BackendAwait {
    const val PREPARE_TIMEOUT_MS = 180_000L
    private const val POLL_INTERVAL_MS = 850L

    suspend fun ensure(
        control: RemoteHostServer.Handler,
        healthy: () -> Boolean,
        modelId: String,
        width: Int,
        height: Int,
        failure: (String) -> Exception,
        now: () -> Long,
    ) {
        val selection = control.select(
            JSONObject()
                .put("model_id", modelId)
                .put("width", width)
                .put("height", height),
        )
        if (selection.code != 200) {
            throw failure(selection.body.optString("error").ifEmpty { "无法启动生成后端" })
        }
        val deadline = now() + PREPARE_TIMEOUT_MS
        var errors = 0
        while (true) {
            val status = RemoteHostStatus.fromJson(control.status())
            val ownError = status.errorModelId == null || status.errorModelId == modelId
            if (status.state == RemoteProtocol.STATE_ERROR && ownError) {
                // The state may still describe a previous selection for a moment.
                errors += 1
                if (errors >= 2) throw failure(status.message ?: "后端启动失败")
            } else {
                errors = 0
            }
            val serving = status.state == RemoteProtocol.STATE_RUNNING &&
                status.servingModelId == modelId &&
                status.width == width && status.height == height
            if (serving && healthy()) return
            if (now() > deadline) throw failure("等待后端就绪超时（180 秒）")
            delay(POLL_INTERVAL_MS)
        }
    }
}
