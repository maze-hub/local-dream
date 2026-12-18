package io.github.xororz.localdream.remote

import java.io.ByteArrayOutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.URI
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import okhttp3.OkHttpClient
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * The authorized web port end to end over a loopback socket: who gets in,
 * which files it serves, and how buffered, streamed and guarded routes behave.
 * The handlers never touch JSON, which is a stub in unit tests.
 */
// The fake upload route accepts at most this much.
private val UPLOAD_LIMIT = 1024L * 1024

class WebAccessServerTest {
    private class Control : RemoteHostServer.Handler {
        val selects = AtomicInteger()

        override fun info(): JSONObject = JSONObject()

        override fun models(): JSONObject = JSONObject()

        // Unreachable here: the one test that selects is blocked before this.
        override fun select(body: JSONObject): RemoteHostServer.Response = error("must be guarded")

        override fun status(): JSONObject = JSONObject()

        override fun stop(body: JSONObject): JSONObject = JSONObject()
    }

    private class Api : WebApi {
        @Volatile
        var guard = false

        val uploads = ConcurrentHashMap<String, ByteArray>()

        override fun uploadLimit(path: String): Long? = if (path == "/api/upload") UPLOAD_LIMIT else null

        override fun blocksControl(method: String, path: String): Boolean = guard && path == RemoteProtocol.PATH_SELECT

        override fun handle(request: WebApiRequest): WebApiResult = when (request.path) {
            "/api/echo" -> WebApiResult.bytes(
                200,
                request.body,
                "text/plain",
                mapOf("X-Query" to request.query["q"].orEmpty()),
            )

            "/api/fail" -> throw WebApiException(400, "nope \"quoted\"")

            "/api/stream" -> WebApiResult.stream("text/plain", 5) { it.write("1234567890".toByteArray()) }

            else -> WebApiResult.error(404, "not found")
        }

        override fun handleUpload(request: WebApiUpload): WebApiResult {
            val bytes = request.input.readBytes()
            uploads[request.query["name"].orEmpty()] = bytes
            return WebApiResult.bytes(200, byteArrayOf(bytes.size.toByte()), "application/octet-stream")
        }
    }

    private val client = HttpClient.newHttpClient()
    private val servers = mutableListOf<WebAccessServer>()

    private fun server(authorizer: WebAccessAuthorizer, api: WebApi): WebAccessServer = WebAccessServer(
        port = 0,
        handler = Control(),
        deviceStatus = { JSONObject() },
        authorizer = authorizer,
        webPage = { "<!doctype html><title>page</title>".toByteArray() },
        bindAddress = InetAddress.getByName("127.0.0.1"),
        nativeClient = OkHttpClient(),
        api = api,
        staticFile = { name -> if (name == "app.js") "console.log(1)".toByteArray() else null },
        log = {},
    ).also {
        it.start()
        servers += it
    }

    private fun url(server: WebAccessServer, path: String): String = "http://127.0.0.1:${server.localPort}$path"

    private fun send(
        server: WebAccessServer,
        method: String,
        path: String,
        body: ByteArray = ByteArray(0),
    ): HttpResponse<String> = client.send(
        HttpRequest.newBuilder(URI.create(url(server, path)))
            .method(method, HttpRequest.BodyPublishers.ofByteArray(body))
            .build(),
        HttpResponse.BodyHandlers.ofString(),
    )

    @After
    fun tearDown() {
        servers.forEach { it.shutdown() }
    }

    @Test
    fun aDeviceThatWasNotApprovedGetsNoPageAndNoApi() {
        val server = server(WebAccessAuthorizer(), Api())
        val page = send(server, "GET", "/")
        val api = send(server, "GET", "/api/anything")
        val script = send(server, "GET", "/app.js")

        assertEquals(403, page.statusCode())
        assertTrue(page.body().contains("Local Dream"))
        assertEquals(403, api.statusCode())
        assertEquals(403, script.statusCode())
    }

    @Test
    fun servesThePageAndItsOwnFilesOnly() {
        val server = server(approved(), Api())
        val page = send(server, "GET", "/")
        val script = send(server, "GET", "/app.js")
        val missing = send(server, "GET", "/missing.js")
        val listing = send(server, "GET", "/web/index.html")

        assertEquals(200, page.statusCode())
        assertEquals("<!doctype html><title>page</title>", page.body())
        assertEquals("text/html; charset=utf-8", page.headers().firstValue("content-type").orElse(""))
        assertEquals("no-store", page.headers().firstValue("cache-control").orElse(""))

        assertEquals(200, script.statusCode())
        assertEquals("console.log(1)", script.body())
        assertEquals("text/javascript; charset=utf-8", script.headers().firstValue("content-type").orElse(""))

        assertEquals(404, missing.statusCode())
        // Not a single path segment: never handed to the file reader.
        assertEquals(404, listing.statusCode())
    }

    @Test
    fun bufferedApiRoutesSeeTheBodyAndTheQuery() {
        val server = server(approved(), Api())
        val echo = send(server, "POST", "/api/echo?q=hello%20world", "模型".toByteArray())
        val unknown = send(server, "POST", "/api/nothing")
        val failed = send(server, "POST", "/api/fail")
        val streamed = send(server, "GET", "/api/stream")

        assertEquals(200, echo.statusCode())
        assertEquals("模型", echo.body())
        assertEquals("hello world", echo.headers().firstValue("x-query").orElse(""))

        assertEquals(404, unknown.statusCode())
        assertEquals("{\"error\":\"not found\"}", unknown.body())
        // A handler's own failure keeps its code and escapes the message.
        assertEquals(400, failed.statusCode())
        assertEquals("{\"error\":\"nope \\\"quoted\\\"\"}", failed.body())

        assertEquals(200, streamed.statusCode())
        assertEquals("12345", streamed.body())
        assertEquals("5", streamed.headers().firstValue("content-length").orElse(""))
    }

    @Test
    fun uploadRoutesStreamTheBodyAndKeepTheirLimit() {
        val api = Api()
        val server = server(approved(), api)
        val bytes = ByteArray(300_000) { (it % 251).toByte() }
        val upload = send(server, "POST", "/api/upload?name=weights.bin", bytes)
        val tooLarge = send(server, "POST", "/api/upload?name=big.bin", ByteArray((UPLOAD_LIMIT + 1).toInt()))
        val bufferedTooLarge = send(server, "POST", "/api/echo", ByteArray(64 * 1024 + 1))

        assertEquals(200, upload.statusCode())
        assertTrue(api.uploads["weights.bin"]!!.contentEquals(bytes))
        assertFalse(api.uploads.containsKey("big.bin"))
        assertEquals(413, tooLarge.statusCode())
        assertEquals(413, bufferedTooLarge.statusCode())
    }

    @Test
    fun anActiveQueueKeepsOtherCommandsOffTheBackend() {
        val api = Api()
        val server = server(approved(), api)
        api.guard = true
        val blocked = send(server, "POST", "/select", "{}".toByteArray())

        assertEquals(409, blocked.statusCode())
        assertEquals("{\"error\":\"queue is using the backend\"}", blocked.body())

        api.guard = false
        // With the guard gone the request reaches the handler, which this test
        // deliberately cannot run (JSON is a stub); a dropped connection proves it got there.
        val reached = runCatching { send(server, "POST", "/select", "{}".toByteArray()) }
        assertTrue(reached.isFailure || reached.getOrNull()?.statusCode() != 409)
    }

    @Test
    fun aPageLoadWorthOfConnectionsIsAnswered() {
        // A browser fetches the page, two style sheets, seven scripts and the
        // first API calls at once. Every one of them must get its answer.
        val server = server(approved(), Api())
        val port = server.localPort
        val paths = listOf(
            "/", "/styles.css", "/manage.css", "/core.js", "/app.js", "/batch.js", "/models.js",
            "/history.js", "/settings.js", "/main.js", "/api/nothing", "/api/nothing", "/api/nothing", "/api/nothing",
        )
        val answers = java.util.Collections.synchronizedList(mutableListOf<String>())
        val threads = paths.map { path ->
            Thread {
                try {
                    Socket("127.0.0.1", port).use { socket ->
                        socket.soTimeout = 15_000
                        socket.getOutputStream().write("GET $path HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n".toByteArray())
                        val head = socket.getInputStream().bufferedReader().readLine() ?: "closed"
                        answers += "$path -> $head"
                    }
                } catch (error: java.io.IOException) {
                    answers += "$path -> ${error.message}"
                }
            }
        }
        threads.forEach { it.start() }
        threads.forEach { it.join(20_000) }
        assertEquals(paths.size, answers.size)
        assertTrue(answers.joinToString("\n"), answers.all { it.endsWith("200 OK") || it.contains("-> HTTP/1.1 404 ") })
    }

    @Test
    fun idlePreconnectedSocketsDoNotStarveTheNextRequest() {
        // Browsers open spare connections before sending anything on them.
        val server = server(approved(), Api())
        val port = server.localPort
        val idle = (1..8).map { Socket("127.0.0.1", port) }
        try {
            Thread.sleep(300)
            Socket("127.0.0.1", port).use { socket ->
                socket.soTimeout = 15_000
                socket.getOutputStream().write("GET /app.js HTTP/1.1\r\nHost: 127.0.0.1:$port\r\n\r\n".toByteArray())
                assertEquals("HTTP/1.1 200 OK", socket.getInputStream().bufferedReader().readLine())
            }
        } finally {
            idle.forEach { runCatching { it.close() } }
        }
    }

    @Test
    fun jsonErrorBodiesEscapeTheirMessage() {
        assertEquals("\"a\\\"b\\\\c\\u0001\"", jsonString("a\"b\\c\u0001"))
    }

    private fun approved(): WebAccessAuthorizer = WebAccessAuthorizer().apply { allow("127.0.0.1") }
}
