package mihon.translation

import org.json.JSONArray
import org.json.JSONObject
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketException
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.concurrent.thread

/** Text-only local fixture. It validates the real HTTP contract, not translation quality. */
internal class FixtureTranslationServer(private val model: String = "fixture-model") : AutoCloseable {
    private val server = ServerSocket(0, 8, InetAddress.getByName("127.0.0.1"))
    val receipts = java.util.concurrent.atomic.AtomicInteger()
    val requests = CopyOnWriteArrayList<String>()
    val disconnectedRequests = CopyOnWriteArrayList<Int>()
    val retryAfterHeaderRequests = CopyOnWriteArrayList<Int>()

    /** These requests must be cancelled by the client before any response; other IO errors fail. */
    @Volatile var expectClientDisconnect: Set<Int> = emptySet()

    @Volatile var duplicateCompletion = false

    @Volatile var malformedResponse = false

    @Volatile var responseStatus: (Int, JSONObject) -> Int = { _, _ -> 200 }

    @Volatile var retryAfterSeconds: (Int) -> Int? = { null }

    @Volatile var firstResponseIsOversized503 = false

    @Volatile var oversizedErrorDeclaredBytes: Int = 0
        private set

    @Volatile var oversizedErrorBytesWritten: Int = 0
        private set

    @Volatile var oversizedErrorClientClosedEarly: Boolean = false
        private set

    /** Optional deterministic gate; runs after recording a request and before choosing its response. */
    @Volatile var beforeResponse: ((requestNumber: Int) -> Unit)? = null

    @Volatile var failure: Throwable? = null
    val base get() = "http://127.0.0.1:${server.localPort}/v1"
    private val worker = thread(name = "yakuyomi-test-llm", isDaemon = true) {
        try {
            while (!server.isClosed) {
                server.accept().use { socket ->
                    socket.soTimeout = 10000
                    val input = socket.getInputStream().buffered()
                    fun line(): String {
                        val bytes = java.io.ByteArrayOutputStream()
                        while (true) {
                            val value = input.read()
                            check(value >= 0)
                            if (value == 10) return bytes.toString("UTF-8").trimEnd('\r')
                            bytes.write(value)
                        }
                    }
                    val requestLine = line()
                    receipts.incrementAndGet()
                    check(requestLine == "POST /v1/chat/completions HTTP/1.1")
                    val headers = buildMap {
                        while (true) {
                            val header = line()
                            if (header.isEmpty()) break
                            put(header.substringBefore(':').lowercase(), header.substringAfter(':').trim())
                        }
                    }
                    check("authorization" !in headers) // Unauthenticated custom server.
                    val length = headers.getValue("content-length").toInt()
                    check(
                        length in 1..(2 * 1024 * 1024) &&
                            headers["content-type"]?.startsWith("application/json") == true,
                    )
                    val bytes = ByteArray(length)
                    java.io.DataInputStream(input).readFully(bytes)
                    val request = bytes.toString(Charsets.UTF_8)
                    val body = JSONObject(request)
                    check(body.getString("model") == model)
                    check(!body.getBoolean("stream"))
                    val messages = body.getJSONArray("messages")
                    // 2 = no example. 4 = the Japanese→Korean example EngineConfigMapping injects for the app's
                    // default Korean target (KoreanTranslationConfigTest pins the same pair). Anything else,
                    // including the built-in Chinese example, must not reach a Korean-target server.
                    check(messages.length() == 2 || messages.length() == 4)
                    check(messages.getJSONObject(0).getString("role") == "system")
                    check(messages.getJSONObject(0).getString("content").contains("Korean"))
                    if (messages.length() == 4) {
                        check(messages.getJSONObject(1).getString("role") == "user")
                        check(messages.getJSONObject(1).getString("content").contains("今日は寒いです"))
                        check(messages.getJSONObject(2).getString("role") == "assistant")
                        check(messages.getJSONObject(2).getString("content").contains("오늘은 춥습니다"))
                    }
                    val userMessage = messages.getJSONObject(messages.length() - 1)
                    check(userMessage.getString("role") == "user")
                    val source = userMessage.getString("content")
                    check(!request.contains("image_url"))
                    val regions = JSONArray(source)
                    val ids = (0 until regions.length()).map { index ->
                        val region = regions.getJSONObject(index)
                        check(region.getInt("id") == index + 1)
                        check(region.getString("text").isNotBlank())
                        region.getInt("id").toString()
                    }
                    check(ids.isNotEmpty())
                    requests += source
                    val requestNumber = requests.size
                    beforeResponse?.invoke(requestNumber)
                    if (requestNumber in expectClientDisconnect) {
                        val eof = try {
                            input.read() == -1
                        } catch (_: SocketException) {
                            true // A peer reset also proves cancellation; a read timeout must fail.
                        }
                        check(eof) { "Expected client to close the cancelled request before headers" }
                        disconnectedRequests += requestNumber
                        return@use
                    }
                    val translated = if (malformedResponse) {
                        ids.dropLast(1).joinToString("\n") { "<|$it|>안녕하세요." } + "\n<|99|>잘못된 번호"
                    } else {
                        ids.joinToString("\n") { "<|$it|>안녕하세요. 오늘도 잘 부탁드립니다." }
                    }
                    val oversized = requestNumber == 1 && firstResponseIsOversized503
                    val status = if (oversized) 503 else responseStatus(requestNumber, body)
                    val response = when (status) {
                        200 -> JSONObject().put(
                            "choices",
                            JSONArray().put(JSONObject().put("message", JSONObject().put("content", translated))),
                        ).toString().let { if (duplicateCompletion) it + it else it }
                        400 -> """{"error":{"message":"thinking not supported"}}"""
                        401 -> """{"error":{"message":"unauthorized"}}"""
                        503 ->
                            """{"error":{"message":"service unavailable"}}""" +
                                if (oversized) " ".repeat(1024 * 1024) else ""
                        else -> error("Unexpected fixture HTTP status $status")
                    }.toByteArray()
                    val retryAfter = retryAfterSeconds(requestNumber)?.let { seconds ->
                        retryAfterHeaderRequests += requestNumber
                        "Retry-After: $seconds\r\n"
                    }.orEmpty()
                    socket.getOutputStream().apply {
                        write(
                            (
                                "HTTP/1.1 $status Fixture\r\nContent-Type: application/json\r\n" +
                                    retryAfter +
                                    "Content-Length: ${response.size}\r\nConnection: close\r\n\r\n"
                                ).toByteArray(),
                        )
                        if (oversized) {
                            flush()
                            oversizedErrorDeclaredBytes = response.size
                            try {
                                while (oversizedErrorBytesWritten < response.size) {
                                    val count = minOf(8192, response.size - oversizedErrorBytesWritten)
                                    write(response, oversizedErrorBytesWritten, count)
                                    oversizedErrorBytesWritten += count
                                }
                                flush()
                            } catch (_: SocketException) {
                                // A client may close after it receives the headers of this oversized fixture.
                                oversizedErrorClientClosedEarly = true
                            }
                        } else {
                            write(response)
                            flush()
                        }
                    }
                }
            }
        } catch (error: Throwable) {
            if (!server.isClosed) failure = error
        }
    }

    override fun close() {
        server.close()
        worker.join(1000)
    }
}
