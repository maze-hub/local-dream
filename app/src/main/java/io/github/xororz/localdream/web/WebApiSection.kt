package io.github.xororz.localdream.web

import io.github.xororz.localdream.remote.WebApi
import io.github.xororz.localdream.remote.WebApiRequest
import io.github.xororz.localdream.remote.WebApiResult
import io.github.xororz.localdream.remote.WebApiUpload
import org.json.JSONObject

/** One group of /api/ routes (queue, models, history, settings). */
internal interface WebApiSection {
    /** Largest body accepted for a streamed-upload route, or null for buffered routes. */
    fun uploadLimit(path: String): Long? = null

    /** True while a control command must not reach the backend (a queue owns it). */
    fun blocksControl(method: String, path: String): Boolean = false

    /** Answers a buffered route; null when this section does not know it. */
    fun handle(request: WebApiRequest): WebApiResult?

    /** Answers an upload route; null when this section does not know it. */
    fun handleUpload(request: WebApiUpload): WebApiResult?
}

/** Offers the routes of every section behind the one authorized web port. */
internal class WebApiHub(private val sections: List<WebApiSection>) : WebApi {
    override fun uploadLimit(path: String): Long? = sections.firstNotNullOfOrNull { it.uploadLimit(path) }

    override fun blocksControl(method: String, path: String): Boolean = sections.any { it.blocksControl(method, path) }

    override fun handle(request: WebApiRequest): WebApiResult = sections.firstNotNullOfOrNull { it.handle(request) } ?: WebApiResult.error(404, "not found")

    override fun handleUpload(request: WebApiUpload): WebApiResult = sections.firstNotNullOfOrNull { it.handleUpload(request) } ?: WebApiResult.error(404, "not found")
}

/** `{"ok": true, "changed": ...}` for a command that is a no-op when it does not apply. */
internal fun changed(result: Boolean): WebApiResult = WebApiResult.json(200, JSONObject().put("ok", true).put("changed", result))
