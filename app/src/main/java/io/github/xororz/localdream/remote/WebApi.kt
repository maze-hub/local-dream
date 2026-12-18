package io.github.xororz.localdream.remote

import java.io.InputStream
import java.io.OutputStream
import java.net.URLDecoder
import org.json.JSONObject

/** Thrown by an API handler; the server answers with [code] and the message. */
class WebApiException(val code: Int, message: String) : RuntimeException(message)

/** Decoded `key=value` pairs of the query string of a request target. */
internal fun parseQuery(target: String): Map<String, String> {
    val query = target.substringAfter('?', "")
    if (query.isEmpty()) return emptyMap()
    val result = LinkedHashMap<String, String>()
    query.split('&').forEach { pair ->
        if (pair.isNotEmpty()) {
            result[queryDecode(pair.substringBefore('='))] = queryDecode(pair.substringAfter('='))
        }
    }
    return result
}

private fun queryDecode(value: String): String = try {
    URLDecoder.decode(value, "UTF-8")
} catch (_: IllegalArgumentException) {
    value
}

/**
 * Request of a buffered management route. The body is fully read and bounded
 * by the server before the handler sees it.
 */
class WebApiRequest(
    val method: String,
    val path: String,
    val query: Map<String, String>,
    val body: ByteArray,
) {
    /** JSON body; an empty object when there is no body or it is not JSON. */
    val json: JSONObject by lazy {
        if (body.isEmpty()) {
            JSONObject()
        } else {
            try {
                JSONObject(String(body, Charsets.UTF_8))
            } catch (_: Exception) {
                JSONObject()
            }
        }
    }

    fun text(name: String): String = json.optString(name).trim()

    /** The field as text, or null when it is absent or JSON null. */
    fun optionalText(name: String): String? = json.optText(name)

    fun requireText(name: String): String = text(name).ifEmpty { throw WebApiException(400, "missing '$name'") }

    fun int(name: String, default: Int): Int = json.optInt(name, default)

    fun long(name: String, default: Long): Long = json.optLong(name, default)

    fun bool(name: String, default: Boolean): Boolean = json.optBoolean(name, default)

    fun requireInt(name: String): Int {
        if (!json.has(name) || json.isNull(name)) throw WebApiException(400, "missing '$name'")
        return json.optInt(name, Int.MIN_VALUE).also {
            if (it == Int.MIN_VALUE) throw WebApiException(400, "'$name' must be an integer")
        }
    }

    fun requireLong(name: String): Long {
        if (!json.has(name) || json.isNull(name)) throw WebApiException(400, "missing '$name'")
        return json.optLong(name, Long.MIN_VALUE).also {
            if (it == Long.MIN_VALUE) throw WebApiException(400, "'$name' must be an integer")
        }
    }
}

/**
 * The first [length] bytes of [source]. The peer keeps the connection open to
 * read the response, so a reader must not wait for EOF on the socket itself.
 */
class WebApiBody(private val source: InputStream, length: Long) : InputStream() {
    private var remaining = length.coerceAtLeast(0L)

    override fun read(): Int {
        if (remaining <= 0L) return -1
        return source.read().also { if (it >= 0) remaining -= 1 }
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (remaining <= 0L) return -1
        return source.read(buffer, offset, minOf(length.toLong(), remaining).toInt()).also {
            if (it > 0) remaining -= it
        }
    }

    override fun available(): Int = minOf(source.available().toLong(), remaining).toInt()
}

/** Request whose body is a streamed upload; [input] ends exactly where the body does. */
class WebApiUpload(
    val path: String,
    val query: Map<String, String>,
    val contentType: String?,
    /** Declared body size in bytes. */
    val contentLength: Long,
    val input: InputStream,
)

/** One API response: status, headers and a body writer. */
class WebApiResult private constructor(
    val code: Int,
    val contentType: String,
    /** Body length in bytes, or -1 when the closed connection delimits it. */
    val contentLength: Long,
    val extraHeaders: Map<String, String>,
    private val writeBody: (OutputStream) -> Unit,
) {
    fun writeBodyTo(output: OutputStream) = writeBody(output)

    companion object {
        private const val JSON_TYPE = "application/json; charset=utf-8"

        fun json(code: Int, body: JSONObject, extraHeaders: Map<String, String> = emptyMap()): WebApiResult = bytes(code, body.toString().toByteArray(Charsets.UTF_8), JSON_TYPE, extraHeaders)

        fun ok(body: JSONObject = JSONObject()): WebApiResult = json(200, body.put("ok", true))

        fun error(code: Int, message: String): WebApiResult = bytes(code, "{\"error\":${jsonString(message)}}".toByteArray(Charsets.UTF_8), JSON_TYPE)

        fun bytes(
            code: Int,
            content: ByteArray,
            contentType: String,
            extraHeaders: Map<String, String> = emptyMap(),
        ): WebApiResult = WebApiResult(code, contentType, content.size.toLong(), extraHeaders) {
            it.write(content)
        }

        /**
         * Streams a body of [length] bytes, or of unknown length when -1 (the
         * closed connection then delimits it). Once the first bytes are out a
         * failure can only end the response early.
         */
        fun stream(
            contentType: String,
            length: Long = -1,
            extraHeaders: Map<String, String> = emptyMap(),
            body: (OutputStream) -> Unit,
        ) = WebApiResult(200, contentType, length, extraHeaders, body)
    }
}

/**
 * Management API behind the authorized web port. Every route is reached only
 * after the device was approved and the request passed the same-origin check.
 */
interface WebApi {
    /** Largest body accepted for a streamed-upload route, or null for buffered routes. */
    fun uploadLimit(path: String): Long?

    /** True while a control command must not reach the backend (a queue owns it). */
    fun blocksControl(method: String, path: String): Boolean

    fun handle(request: WebApiRequest): WebApiResult

    fun handleUpload(request: WebApiUpload): WebApiResult
}

/**
 * The field as text, or null when absent or JSON null. Plain `optString`
 * answers "null" for a JSON null, which is never what a caller wants.
 */
internal fun JSONObject.optText(name: String): String? = if (!has(name) || isNull(name)) null else optString(name)

/** A JSON string literal; the transport layer needs nothing else from JSON. */
internal fun jsonString(value: String): String = buildString {
    append('"')
    for (ch in value) {
        when {
            ch == '"' || ch == '\\' -> append('\\').append(ch)
            ch < ' ' -> append("\\u").append(ch.code.toString(16).padStart(4, '0'))
            else -> append(ch)
        }
    }
    append('"')
}
