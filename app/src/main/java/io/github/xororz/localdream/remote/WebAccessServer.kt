package io.github.xororz.localdream.remote

import android.util.Log
import io.github.xororz.localdream.utils.Http
import java.io.BufferedInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okio.BufferedSink
import org.json.JSONObject

/**
 * Authorized browser entry point. Only this port is public; native traffic is
 * proxied to loopback so port 8081 never needs to be exposed for web mode.
 */
class WebAccessServer(
    private val port: Int,
    private val handler: RemoteHostServer.Handler,
    private val deviceStatus: () -> JSONObject,
    private val authorizer: WebAccessAuthorizer,
    private val webPage: () -> ByteArray,
    private val bindAddress: InetAddress? = null,
    private val nativeClient: OkHttpClient = Http.client.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .writeTimeout(0, TimeUnit.MILLISECONDS)
        .callTimeout(0, TimeUnit.MILLISECONDS)
        .build(),
    // Management API ([WebApi]) and the page's own script/style files. Absent
    // in host mode's tests, where only the control routes are driven.
    private val api: WebApi? = null,
    private val staticFile: (String) -> ByteArray? = { null },
    private val log: (String) -> Unit = { Log.i(TAG, it) },
) {
    private data class RequestData(
        val method: String,
        val target: String,
        val path: String,
        val query: Map<String, String>,
        val headers: Map<String, String>,
        val contentLength: Long,
    )

    /** Status, headers and a body writer; a -1 [contentLength] is close-delimited. */
    private class ResponseData(
        val code: Int,
        val contentType: String,
        val contentLength: Long,
        val extraHeaders: Map<String, String> = emptyMap(),
        val body: (OutputStream) -> Unit,
    ) {
        companion object {
            private const val JSON_TYPE = "application/json; charset=utf-8"

            val NO_CONTENT = ResponseData(204, "text/plain", 0) {}

            fun bytes(
                code: Int,
                content: ByteArray,
                contentType: String,
                extraHeaders: Map<String, String> = emptyMap(),
            ) = ResponseData(code, contentType, content.size.toLong(), extraHeaders) { it.write(content) }

            fun json(code: Int, body: JSONObject) = bytes(code, body.toString().toByteArray(StandardCharsets.UTF_8), JSON_TYPE)

            fun error(code: Int, message: String) = bytes(
                code,
                "{\"error\":${jsonString(message)}}".toByteArray(StandardCharsets.UTF_8),
                JSON_TYPE,
            )

            fun of(result: WebApiResult) = ResponseData(
                result.code,
                result.contentType,
                result.contentLength,
                result.extraHeaders,
                result::writeBodyTo,
            )
        }
    }

    @Volatile
    private var serverSocket: ServerSocket? = null

    @Volatile
    private var running = false
    private var acceptThread: Thread? = null
    private var workers: ExecutorService? = null
    private var approvedWorkers: ExecutorService? = null
    private var controlWorkers: ExecutorService? = null
    private var streamWorkers: ExecutorService? = null
    private var apiWorkers: ExecutorService? = null
    private val activeClients = ConcurrentHashMap.newKeySet<Socket>()
    private val unapprovedClients = ConcurrentHashMap.newKeySet<Socket>()
    private val controlLock = Any()

    val localPort: Int
        get() = serverSocket?.localPort ?: port

    @Throws(IOException::class)
    fun start() {
        val socket = ServerSocket(port, 50, bindAddress)
        serverSocket = socket
        running = true
        // Devices that were not approved share a fixed set of workers and are
        // capped in number (see the accept loop), so unknown clients cannot tie
        // the server up.
        workers = boundedExecutor(HEADER_WORKER_COUNT, "web-access-header")
        // Everything an approved device sends queues instead of being dropped:
        // loading the page opens far more connections than a handful at once
        // (styles, scripts, the first API calls), and browsers pre-connect
        // sockets that then stay silent until the request-head timeout.
        approvedWorkers = queuedExecutor(APPROVED_WORKERS, APPROVED_WORKERS, APPROVED_QUEUE, "web-access-approved")
        controlWorkers = queuedExecutor(CONTROL_WORKERS, CONTROL_MAX_WORKERS, CONTROL_QUEUE, "web-access-control")
        streamWorkers = queuedExecutor(STREAM_WORKERS, STREAM_MAX_WORKERS, STREAM_QUEUE, "web-access-stream")
        apiWorkers = queuedExecutor(API_WORKERS, API_MAX_WORKERS, API_QUEUE_CAPACITY, "web-access-api")
        acceptThread = Thread({
            while (running) {
                val client = try {
                    socket.accept()
                } catch (e: IOException) {
                    if (running) log("accept failed: ${e.message}")
                    break
                }
                val peer = client.inetAddress?.hostAddress.orEmpty()
                val approved = authorizer.isAllowed(peer)
                if (!approved && unapprovedClients.size >= MAX_UNAPPROVED_CLIENTS) {
                    runCatching { client.close() }
                    continue
                }
                activeClients.add(client)
                if (!approved) unapprovedClients.add(client)
                try {
                    val executor = if (approved) approvedWorkers else workers
                    if (executor == null) {
                        closeClient(client)
                    } else {
                        executor.execute { serve(client) }
                    }
                } catch (_: RejectedExecutionException) {
                    closeClient(client)
                }
            }
        }, "web-access-accept").apply { start() }
        log("web server listening on $localPort")
    }

    fun shutdown() {
        running = false
        try {
            serverSocket?.close()
        } catch (_: IOException) {
        }
        serverSocket = null
        workers?.shutdownNow()
        approvedWorkers?.shutdownNow()
        controlWorkers?.shutdownNow()
        streamWorkers?.shutdownNow()
        apiWorkers?.shutdownNow()
        workers = null
        approvedWorkers = null
        controlWorkers = null
        streamWorkers = null
        apiWorkers = null
        activeClients.forEach { client -> runCatching { client.close() } }
        activeClients.clear()
        unapprovedClients.clear()
        acceptThread = null
        authorizer.clear()
    }

    private fun serve(client: Socket) {
        var handOff = false
        try {
            client.soTimeout = SOCKET_TIMEOUT_MS
            val input = BufferedInputStream(client.getInputStream())
            val request = parseRequestHead(input)
            if (request == null) {
                refuse(client, input, 0, ResponseData.error(400, "bad request"))
                return
            }
            val peer = client.inetAddress?.hostAddress ?: "unknown"
            val decision = authorizer.check(peer, request.headers["user-agent"].orEmpty())
            if (decision != WebClientDecision.ALLOWED) {
                refuse(client, input, request.contentLength, authorizationResponse(decision))
                return
            }
            if (!sameOriginRequest(request, client.localAddress?.hostAddress)) {
                refuse(client, input, request.contentLength, ResponseData.error(403, "cross-origin request denied"))
                return
            }
            if (request.path.startsWith(API_PREFIX)) {
                handOff = serveApi(client, request, input)
                return
            }
            if (request.method != "OPTIONS" && request.path in NATIVE_PATHS) {
                if (request.contentLength > MAX_NATIVE_BODY_BYTES) {
                    refuse(client, input, request.contentLength, ResponseData.error(413, "request body too large"))
                    return
                }
                handOff = dispatch(streamWorkers, client) { proxyNative(client, request, input) }
                if (!handOff) refuse(client, input, request.contentLength, ResponseData.error(503, "server busy"))
                return
            }
            if (request.contentLength > MAX_CONTROL_BODY_BYTES) {
                refuse(client, input, request.contentLength, ResponseData.error(413, "control request body too large"))
                return
            }
            val body = readBody(input, request.contentLength)
            handOff = dispatch(controlWorkers, client) {
                try {
                    writeResponse(client, route(request, body))
                } catch (e: Exception) {
                    log("control request failed: ${e.message}")
                }
            }
            if (!handOff) refuse(client, input, request.contentLength, ResponseData.error(503, "server busy"))
        } catch (e: Exception) {
            log("request handling failed: ${e.message}")
        } finally {
            if (!handOff) closeClient(client)
        }
    }

    // Answers a request whose body was not read. A socket closed while the
    // peer is still sending is reset on some stacks, and the peer then never
    // sees the status (a browser reports a dropped connection instead of the
    // 413 or 403). So: answer, half-close, and swallow a bounded amount of
    // what is still coming before the socket is closed.
    private fun refuse(client: Socket, input: InputStream, unreadBytes: Long, response: ResponseData) {
        try {
            writeResponse(client, response)
        } finally {
            // With nothing left to read, closing at once is already graceful.
            if (unreadBytes <= 0) return
            runCatching { client.shutdownOutput() }
            runCatching {
                val deadline = System.nanoTime() + DRAIN_TIME_MS * 1_000_000L
                val buffer = ByteArray(DRAIN_BUFFER_BYTES)
                var drained = 0L
                while (drained < MAX_DRAIN_BYTES) {
                    val left = (deadline - System.nanoTime()) / 1_000_000L
                    if (left <= 0) break
                    client.soTimeout = left.toInt()
                    val count = input.read(buffer)
                    // EOF: the peer saw the answer and closed its end.
                    if (count < 0) break
                    drained += count
                }
            }
        }
    }

    /** Routes one /api/ request; true when a worker took the socket over. */
    private fun serveApi(client: Socket, request: RequestData, input: InputStream): Boolean {
        val api = api ?: run {
            refuse(client, input, request.contentLength, ResponseData.error(404, "not found"))
            return false
        }
        val uploadLimit = api.uploadLimit(request.path)
        if (uploadLimit != null && request.method == "POST") {
            if (request.contentLength > uploadLimit) {
                refuse(client, input, request.contentLength, ResponseData.error(413, "upload too large"))
                return false
            }
            return dispatch(streamWorkers, client) {
                try {
                    val upload = WebApiUpload(
                        request.path,
                        request.query,
                        request.headers["content-type"],
                        request.contentLength,
                        WebApiBody(input, request.contentLength),
                    )
                    writeResponse(client, ResponseData.of(api.handleUpload(upload)))
                } catch (e: Exception) {
                    log("upload failed: ${e.message}")
                    runCatching { refuse(client, input, request.contentLength, failure(e)) }
                }
            }
        }
        if (request.contentLength > MAX_CONTROL_BODY_BYTES) {
            refuse(client, input, request.contentLength, ResponseData.error(413, "request body too large"))
            return false
        }
        val body = readBody(input, request.contentLength)
        return dispatch(apiWorkers, client) {
            try {
                val apiRequest = WebApiRequest(request.method, request.path, request.query, body)
                writeResponse(client, ResponseData.of(api.handle(apiRequest)))
            } catch (e: Exception) {
                log("api request failed for ${request.path}: ${e.message}")
                runCatching { writeResponse(client, failure(e)) }
            }
        }
    }

    // Runs [block] on [executor] and always closes the socket afterwards.
    // Returns false, with the socket still open, when the executor is full.
    private inline fun dispatch(executor: ExecutorService?, client: Socket, crossinline block: () -> Unit): Boolean {
        val target = executor ?: return false
        try {
            target.execute {
                try {
                    block()
                } finally {
                    closeClient(client)
                }
            }
            return true
        } catch (_: RejectedExecutionException) {
            return false
        }
    }

    private fun failure(e: Exception): ResponseData = when (e) {
        is WebApiException -> ResponseData.error(e.code, e.message ?: "request failed")
        else -> ResponseData.error(500, e.message ?: e.javaClass.simpleName)
    }

    private fun route(request: RequestData, body: ByteArray): ResponseData {
        if (request.method == "OPTIONS") return ResponseData.NO_CONTENT
        if (request.method == "GET" && request.path == "/") {
            return ResponseData.bytes(200, webPage(), "text/html; charset=utf-8")
        }
        STATIC_FILE.matchAt(request.path, 0)?.let { match ->
            val name = match.groupValues[1]
            val content = staticFile(name)
                ?: return ResponseData.error(404, "not found")
            val type = if (name.endsWith(".css")) "text/css; charset=utf-8" else "text/javascript; charset=utf-8"
            return ResponseData.bytes(200, content, type)
        }
        if (request.method == "GET" && request.path == "/device-status") {
            return ResponseData.bytes(
                200,
                deviceStatus().toString().toByteArray(StandardCharsets.UTF_8),
                "application/json; charset=utf-8",
            )
        }
        if (request.method == "GET" && request.path == RemoteProtocol.PATH_INFO) {
            return ResponseData.json(200, handler.info())
        }
        if (request.method == "GET" && request.path == RemoteProtocol.PATH_MODELS) {
            return ResponseData.json(200, handler.models())
        }
        if (request.method == "GET" && request.path == RemoteProtocol.PATH_STATUS) {
            return ResponseData.json(200, handler.status())
        }
        if (request.method == "POST" && request.path == RemoteProtocol.PATH_SELECT) {
            synchronized(controlLock) {
                if (api?.blocksControl(request.method, request.path) == true) {
                    return ResponseData.error(409, "queue is using the backend")
                }
                val result = handler.select(request.jsonBody(body))
                return ResponseData.json(result.code, result.body)
            }
        }
        if (request.method == "POST" && request.path == RemoteProtocol.PATH_STOP) {
            synchronized(controlLock) {
                if (api?.blocksControl(request.method, request.path) == true) {
                    return ResponseData.error(409, "queue is using the backend")
                }
                return ResponseData.json(200, handler.stop(request.jsonBody(body)))
            }
        }
        return ResponseData.error(404, "not found")
    }

    private fun proxyNative(socket: Socket, request: RequestData, input: InputStream) {
        var responseCommitted = false
        try {
            val builder = Request.Builder()
                .url("http://127.0.0.1:8081${request.target}")
            NATIVE_FORWARD_HEADERS.forEach { name ->
                request.headers[name]?.let { value -> builder.header(name, value) }
            }
            val contentType = request.headers["content-type"]
                ?: if (request.path == "/upscale") "application/octet-stream" else "application/json"
            when (request.method) {
                "GET" -> builder.get()

                "POST" -> builder.post(streamingBody(input, request.contentLength, contentType))

                else -> {
                    refuse(socket, input, request.contentLength, ResponseData.error(405, "method not allowed"))
                    return
                }
            }
            nativeClient.newCall(builder.build()).execute().use { response ->
                val output = socket.getOutputStream()
                val headers = mutableMapOf<String, String>()
                listOf(
                    "x-image-width",
                    "x-image-height",
                    "x-output-width",
                    "x-output-height",
                    "x-duration-ms",
                ).forEach { name ->
                    response.header(name)?.let { headers[name] = it }
                }
                output.write(
                    responseHead(
                        code = response.code,
                        contentLength = response.body?.contentLength() ?: -1L,
                        contentType = response.body?.contentType()?.toString()
                            ?: "application/octet-stream",
                        extraHeaders = headers,
                    ).toByteArray(StandardCharsets.ISO_8859_1),
                )
                responseCommitted = true
                response.body?.byteStream()?.use { nativeInput -> nativeInput.copyTo(output) }
                output.flush()
            }
        } catch (e: Exception) {
            log("native proxy failed: ${e.message}")
            // Once the response has started, a second HTTP response would corrupt
            // the stream. Closing the socket is the only valid failure signal.
            if (!responseCommitted) {
                runCatching { refuse(socket, input, request.contentLength, ResponseData.error(502, "native backend unavailable")) }
            }
        }
    }

    private fun streamingBody(
        input: InputStream,
        contentLength: Long,
        contentType: String,
    ): RequestBody = object : RequestBody() {
        override fun contentType() = contentType.toMediaTypeOrNull()

        override fun contentLength(): Long = contentLength

        override fun writeTo(sink: BufferedSink) {
            val buffer = ByteArray(16 * 1024)
            var remaining = contentLength
            while (remaining > 0) {
                val count = input.read(buffer, 0, minOf(buffer.size.toLong(), remaining).toInt())
                if (count < 0) throw IOException("incomplete request body")
                sink.write(buffer, 0, count)
                remaining -= count
            }
        }
    }

    private fun sameOriginRequest(request: RequestData, localAddress: String?): Boolean {
        val hostHeader = request.headers["host"] ?: return false
        if (!validHostHeader(hostHeader, localAddress)) return false
        val origin = request.headers["origin"] ?: return true
        return origin == "http://$hostHeader" || origin == "https://$hostHeader"
    }

    private fun validHostHeader(hostHeader: String, localAddress: String?): Boolean {
        val hostname = if (hostHeader.startsWith("[")) {
            hostHeader.substringAfter('[').substringBefore(']')
        } else {
            hostHeader.substringBefore(':')
        }
        if (hostname.equals("localhost", ignoreCase = true)) {
            return localAddress == "::1" || localAddress?.startsWith("127.") == true
        }
        if (!isIpLiteral(hostname) || localAddress == null) return false
        return try {
            InetAddress.getByName(hostname) == InetAddress.getByName(localAddress)
        } catch (_: Exception) {
            false
        }
    }

    private fun isIpLiteral(host: String): Boolean {
        if (host.contains('%')) return false
        if (host.contains(':')) {
            return host.all { it.isDigit() || it in 'a'..'f' || it in 'A'..'F' || it == ':' || it == '.' }
        }
        val parts = host.split('.')
        return parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 }
    }

    private fun authorizationResponse(decision: WebClientDecision): ResponseData {
        val (message, refresh) = if (decision == WebClientDecision.PENDING) {
            "请在手机的 Local Dream 中允许此设备加入。页面将自动重试。" to true
        } else {
            "此设备的访问请求已被拒绝。" to false
        }
        val refreshTag = if (refresh) "<meta http-equiv=\"refresh\" content=\"3\">" else ""
        val html = "<!doctype html><html lang=\"zh-CN\"><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<title>Local Dream</title>$refreshTag</head><body style=\"font-family:sans-serif;" +
            "max-width:36rem;margin:15vh auto;padding:2rem;line-height:1.7\">" +
            "<h2>Local Dream 网页访问</h2><p>$message</p></body></html>"
        return ResponseData.bytes(403, html.toByteArray(StandardCharsets.UTF_8), "text/html; charset=utf-8")
    }

    private fun parseRequestHead(input: InputStream): RequestData? {
        val requestLine = readLine(input) ?: return null
        val parts = requestLine.split(" ")
        if (parts.size < 2) return null
        val target = parts[1]
        if (!target.startsWith("/")) return null
        val headers = linkedMapOf<String, String>()
        var contentLength = 0L
        while (true) {
            val line = readLine(input) ?: return null
            if (line.isEmpty()) break
            val name = line.substringBefore(':').trim().lowercase()
            val value = line.substringAfter(':').trim()
            headers[name] = value
            if (name == "content-length") {
                contentLength = value.toLongOrNull() ?: return null
            }
        }
        // The per-route limits come later; this only bounds what a route may ask for.
        if (contentLength < 0 || contentLength > MAX_UPLOAD_BYTES) return null
        if (headers.containsKey("transfer-encoding")) return null
        return RequestData(
            method = parts[0].uppercase(),
            target = target,
            path = target.substringBefore('?'),
            query = parseQuery(target),
            headers = headers,
            contentLength = contentLength,
        )
    }

    // Reads exactly [length] bytes; the caller has already bounded it.
    private fun readBody(input: InputStream, length: Long): ByteArray {
        val body = ByteArray(length.toInt())
        var offset = 0
        while (offset < body.size) {
            val count = input.read(body, offset, body.size - offset)
            if (count < 0) throw IOException("incomplete request body")
            offset += count
        }
        return body
    }

    private fun readLine(input: InputStream): String? {
        val buffer = StringBuilder()
        while (true) {
            val c = input.read()
            if (c < 0) return if (buffer.isEmpty()) null else buffer.toString()
            if (c == '\n'.code) break
            if (c != '\r'.code) buffer.append(c.toChar())
            if (buffer.length > MAX_LINE_LENGTH) return null
        }
        return buffer.toString()
    }

    private fun RequestData.jsonBody(body: ByteArray): JSONObject = try {
        JSONObject(String(body, StandardCharsets.UTF_8))
    } catch (_: Exception) {
        JSONObject()
    }

    private fun writeResponse(socket: Socket, response: ResponseData) {
        val output = socket.getOutputStream()
        output.write(
            responseHead(response.code, response.contentLength, response.contentType, response.extraHeaders)
                .toByteArray(StandardCharsets.ISO_8859_1),
        )
        if (response.code != 204) response.body(output)
        output.flush()
    }

    private fun closeClient(client: Socket) {
        activeClients.remove(client)
        unapprovedClients.remove(client)
        runCatching { client.close() }
    }

    companion object {
        private const val TAG = "WebAccessServer"
        private const val HEADER_WORKER_COUNT = 16

        // Approved devices: enough workers for a browser's six connections per
        // host plus the sockets it opens ahead of time, and a queue behind
        // them. Still bounded, so one slow approved client cannot grow it forever.
        private const val APPROVED_WORKERS = 16
        private const val APPROVED_QUEUE = 256

        // The page, its files, the device status and the control routes.
        private const val CONTROL_WORKERS = 6
        private const val CONTROL_MAX_WORKERS = 8
        private const val CONTROL_QUEUE = 256

        // One native request (a generation stream, an upload) holds a worker
        // for its whole duration, so few run at once.
        private const val STREAM_WORKERS = 8
        private const val STREAM_MAX_WORKERS = 16
        private const val STREAM_QUEUE = 32

        // A history grid asks for dozens of thumbnails at once.
        private const val API_WORKERS = 6
        private const val API_MAX_WORKERS = 12
        private const val API_QUEUE_CAPACITY = 128
        private const val MAX_UNAPPROVED_CLIENTS = 16
        private const val SOCKET_TIMEOUT_MS = 5_000

        // How long, and how much, a refused request waits for the peer to stop sending.
        private const val DRAIN_TIME_MS = 500L
        private const val DRAIN_BUFFER_BYTES = 8 * 1024
        private const val MAX_DRAIN_BYTES = 256L * 1024
        private const val MAX_CONTROL_BODY_BYTES = 64 * 1024L
        private const val MAX_NATIVE_BODY_BYTES = 128L * 1024 * 1024
        private const val MAX_UPLOAD_BYTES = 32L * 1024 * 1024 * 1024
        private const val MAX_LINE_LENGTH = 8 * 1024
        private const val API_PREFIX = "/api/"
        private val NATIVE_PATHS = setOf("/generate", "/tokenize", "/upscale", "/health")
        private val NATIVE_FORWARD_HEADERS = listOf(
            "content-type",
            "x-image-width",
            "x-image-height",
            "x-upscaler-path",
            "x-use-opencl",
        )

        // The page ships its own script and style files; one path segment only.
        private val STATIC_FILE = Regex("^/([A-Za-z0-9._-]+\\.(?:css|js))$")

        // Refuses the moment all [count] workers are busy: for devices that
        // were not approved, a waiting connection would be a way to hold one.
        private fun boundedExecutor(count: Int, threadName: String): ExecutorService = ThreadPoolExecutor(
            count,
            count,
            0L,
            TimeUnit.MILLISECONDS,
            SynchronousQueue(),
        ) { runnable -> Thread(runnable, threadName) }

        // Grows to [max] only once [queue] requests are waiting, and stops
        // the idle extra threads again after a burst.
        private fun queuedExecutor(core: Int, max: Int, queue: Int, threadName: String): ExecutorService = ThreadPoolExecutor(
            core,
            max,
            30L,
            TimeUnit.SECONDS,
            ArrayBlockingQueue(queue),
        ) { runnable -> Thread(runnable, threadName) }
    }
}

private fun responseHead(
    code: Int,
    contentLength: Long,
    contentType: String,
    extraHeaders: Map<String, String>,
): String {
    val reason = when (code) {
        200 -> "OK"
        204 -> "No Content"
        400 -> "Bad Request"
        401 -> "Unauthorized"
        403 -> "Forbidden"
        404 -> "Not Found"
        405 -> "Method Not Allowed"
        409 -> "Conflict"
        411 -> "Length Required"
        413 -> "Payload Too Large"
        415 -> "Unsupported Media Type"
        500 -> "Internal Server Error"
        502 -> "Bad Gateway"
        503 -> "Service Unavailable"
        else -> "Error"
    }
    return buildString {
        append("HTTP/1.1 $code $reason\r\n")
        append("Content-Type: $contentType\r\n")
        if (contentLength >= 0) append("Content-Length: $contentLength\r\n")
        append("Cache-Control: ${extraHeaders["Cache-Control"] ?: "no-store"}\r\n")
        append("X-Content-Type-Options: nosniff\r\n")
        extraHeaders.forEach { (name, value) -> append("$name: $value\r\n") }
        append("Connection: close\r\n\r\n")
    }
}
