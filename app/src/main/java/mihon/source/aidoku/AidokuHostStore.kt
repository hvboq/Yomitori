package mihon.source.aidoku

import okhttp3.Call
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.jsoup.nodes.Comment
import org.jsoup.nodes.DataNode
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.Elements
import java.io.IOException
import java.nio.charset.Charset
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal sealed interface AidokuStoreItem {
    fun release() {}

    class RawBytes(val bytes: ByteArray) : AidokuStoreItem
    class Str(val value: String) : AidokuStoreItem

    class HttpRequestItem(
        val method: Int,
        var url: String? = null,
        val headers: LinkedHashMap<String, String> = LinkedHashMap(),
        var body: ByteArray? = null,
        var timeoutSeconds: Double? = null,
        @Volatile var response: HttpResponseItem? = null,
    ) : AidokuStoreItem

    class HttpResponseItem(
        val url: String,
        val statusCode: Int,
        val headers: Headers,
        val data: ByteArray,
    ) : AidokuStoreItem

    class HtmlDoc(val doc: Document, val baseUri: String) : AidokuStoreItem
    class HtmlElem(val element: Element, val baseUri: String) : AidokuStoreItem
    class HtmlNodeRef(val node: Node, val baseUri: String) : AidokuStoreItem
    class HtmlElemList(val elements: Elements, val baseUri: String) : AidokuStoreItem
    class HtmlNodeList(val nodes: List<Node>, val baseUri: String) : AidokuStoreItem

    class ImageItem(val image: AidokuCanvasImage) : AidokuStoreItem {
        override fun release() {
            image.release()
        }
    }

    class CanvasItem(val canvas: AidokuCanvasContext) : AidokuStoreItem {
        override fun release() {
            canvas.release()
        }
    }

    class FontItem(val font: Any?) : AidokuStoreItem
}

/**
 * Manages descriptor handles (`Rid`), rate limiting, and active OkHttp calls for an
 * [AidokuWasmRuntime] instance.
 */
internal class AidokuHostStore(
    private val httpClient: OkHttpClient,
    private val defaultUserAgent: () -> String,
    val defaults: AidokuDefaultsStore,
    val canvasBackend: AidokuCanvasBackend,
    private val maxTotalMemoryBytes: Long = MAX_TOTAL_MEMORY_BYTES,
) {
    private val nextRid = AtomicInteger(1)
    private val items = HashMap<Int, AidokuStoreItem>()
    private val activeCalls = CopyOnWriteArrayList<Call>()

    @Volatile
    private var rateLimitPermits: Int = 0

    @Volatile
    private var rateLimitWindowMs: Long = 0L

    private val requestTimestampsMs = ArrayDeque<Long>()

    private val memoryLock = Any()
    private var totalTrackedMemoryBytes: Long = 0L
    private val trackedMemoryByRid = ConcurrentHashMap<Int, Long>()

    @Volatile
    private var cancelEpoch: Long = 0L

    internal fun trackedMemoryBytes(): Long = synchronized(memoryLock) { totalTrackedMemoryBytes }

    private fun estimateItemMemoryBytes(item: AidokuStoreItem): Long = when (item) {
        is AidokuStoreItem.RawBytes -> item.bytes.size.toLong()
        is AidokuStoreItem.Str -> item.value.length.toLong() * 2L
        is AidokuStoreItem.HttpRequestItem -> (item.body?.size ?: 0).toLong() +
            (item.response?.data?.size ?: 0).toLong()
        is AidokuStoreItem.HttpResponseItem -> item.data.size.toLong()
        is AidokuStoreItem.ImageItem -> item.image.estimatedMemoryBytes
        is AidokuStoreItem.CanvasItem -> item.canvas.estimatedMemoryBytes
        else -> 0L
    }

    fun put(item: AidokuStoreItem): Int {
        if (items.size >= MAX_OPEN_HANDLES) {
            throw IOException("Aidoku host handle limit exceeded ($MAX_OPEN_HANDLES)")
        }
        val itemBytes = estimateItemMemoryBytes(item)
        synchronized(memoryLock) {
            if (totalTrackedMemoryBytes + itemBytes > maxTotalMemoryBytes) {
                throw IOException("Aidoku host memory budget exceeded ($maxTotalMemoryBytes)")
            }
            val rid = nextRid.getAndIncrement()
            items[rid] = item
            trackedMemoryByRid[rid] = itemBytes
            totalTrackedMemoryBytes += itemBytes
            return rid
        }
    }

    fun get(rid: Int): AidokuStoreItem? = items[rid]

    fun remove(rid: Int): AidokuStoreItem? {
        return items.remove(rid)?.also {
            synchronized(memoryLock) {
                val tracked = trackedMemoryByRid.remove(rid) ?: 0L
                totalTrackedMemoryBytes = (totalTrackedMemoryBytes - tracked).coerceAtLeast(0L)
            }
            it.release()
        }
    }

    /**
     * Detaches ownership of a [AidokuStoreItem] (e.g. a processed [AidokuCanvasImage]) without
     * releasing its underlying bitmap so callers can read its encoded bytes and release it after.
     */
    fun takeWithoutRelease(rid: Int): AidokuStoreItem? = items.remove(rid)?.also {
        synchronized(memoryLock) {
            val tracked = trackedMemoryByRid.remove(rid) ?: 0L
            totalTrackedMemoryBytes = (totalTrackedMemoryBytes - tracked).coerceAtLeast(0L)
        }
    }

    fun releaseHandles(rids: Collection<Int>) {
        for (rid in rids) {
            items.remove(rid)?.let {
                synchronized(memoryLock) {
                    val tracked = trackedMemoryByRid.remove(rid) ?: 0L
                    totalTrackedMemoryBytes = (totalTrackedMemoryBytes - tracked).coerceAtLeast(0L)
                }
                it.release()
            }
        }
    }

    fun clearAll() {
        cancelActiveCalls()
        val copy = items.values.toList()
        items.clear()
        synchronized(memoryLock) {
            trackedMemoryByRid.clear()
            totalTrackedMemoryBytes = 0L
        }
        for (item in copy) {
            item.release()
        }
    }

    fun setRateLimit(permits: Int, period: Int, unit: Int) {
        if (permits <= 0 || period <= 0) {
            synchronized(requestTimestampsMs) {
                rateLimitPermits = 0
                rateLimitWindowMs = 0L
                requestTimestampsMs.clear()
                (requestTimestampsMs as Object).notifyAll()
            }
            return
        }
        val multiplier = when (unit) {
            0 -> 1_000L
            1 -> 60_000L
            2 -> 3_600_000L
            else -> 1_000L
        }
        val rawWindowMs = period.toLong().coerceAtMost(1_000_000L) * multiplier
        synchronized(requestTimestampsMs) {
            rateLimitPermits = permits
            rateLimitWindowMs = rawWindowMs.coerceIn(1L, MAX_RATE_LIMIT_WINDOW_MS)
            (requestTimestampsMs as Object).notifyAll()
        }
    }

    fun cancelActiveCalls() {
        synchronized(requestTimestampsMs) {
            cancelEpoch++
            (requestTimestampsMs as Object).notifyAll()
        }
        for (call in activeCalls) {
            runCatching { call.cancel() }
        }
        activeCalls.clear()
    }

    fun readBytesForBuffer(item: AidokuStoreItem): ByteArray? {
        return when (item) {
            is AidokuStoreItem.RawBytes -> item.bytes
            is AidokuStoreItem.Str -> item.value.toByteArray(Charsets.UTF_8)
            else -> null
        }
    }

    fun readNodeKind(item: AidokuStoreItem): Int {
        return when (item) {
            is AidokuStoreItem.HtmlDoc -> 7
            is AidokuStoreItem.HtmlElemList -> 6
            is AidokuStoreItem.HtmlElem -> 5
            is AidokuStoreItem.HtmlNodeRef -> when (item.node) {
                is Document -> 7
                is Element -> 5
                is Comment -> 4
                is DataNode -> 3
                is TextNode -> 2
                else -> 1
            }
            else -> 0
        }
    }

    fun executeHttpRequest(item: AidokuStoreItem.HttpRequestItem): Int {
        val urlStr = item.url ?: return NET_ERR_MISSING_URL
        val httpUrl = urlStr.toHttpUrlOrNull() ?: return NET_ERR_INVALID_URL
        val methodName = when (item.method) {
            0 -> "GET"
            1 -> "POST"
            2 -> "PUT"
            3 -> "HEAD"
            4 -> "DELETE"
            5 -> "PATCH"
            6 -> "OPTIONS"
            7 -> "CONNECT"
            8 -> "TRACE"
            else -> return NET_ERR_INVALID_METHOD
        }

        val entryEpoch = synchronized(requestTimestampsMs) { cancelEpoch }
        val reqBuilder = Request.Builder().url(httpUrl)
        var hasUserAgent = false
        var contentType: String? = null
        val headersSnapshot = synchronized(item.headers) { item.headers.toList() }
        for ((k, v) in headersSnapshot) {
            if (!isValidHeaderName(k)) continue
            if (k.equals("User-Agent", ignoreCase = true)) hasUserAgent = true
            if (k.equals("Content-Type", ignoreCase = true)) contentType = v
            val sanitized = sanitizeHeaderValue(k, v) ?: continue
            reqBuilder.header(k, sanitized)
        }
        if (!hasUserAgent) {
            val ua = defaultUserAgent().trim()
            if (ua.isNotEmpty()) {
                reqBuilder.header("User-Agent", ua)
            }
        }

        val requiresBody = methodName == "POST" || methodName == "PUT" || methodName == "PATCH"
        val reqBody = when {
            item.body != null && methodName != "GET" && methodName != "HEAD" -> {
                item.body!!.toRequestBody(contentType?.toMediaTypeOrNull())
            }
            requiresBody -> ByteArray(0).toRequestBody(contentType?.toMediaTypeOrNull())
            else -> null
        }
        reqBuilder.method(methodName, reqBody)

        val timeoutSec = item.timeoutSeconds
        val effectiveClient = if (timeoutSec != null && timeoutSec > 0.0) {
            val ms = (timeoutSec * 1000.0).toLong().coerceIn(500L, 120_000L)
            httpClient.newBuilder()
                .connectTimeout(ms, TimeUnit.MILLISECONDS)
                .readTimeout(ms, TimeUnit.MILLISECONDS)
                .callTimeout(ms * 2, TimeUnit.MILLISECONDS)
                .build()
        } else {
            httpClient
        }

        try {
            awaitRateLimitSlot(entryEpoch)
            val call = effectiveClient.newCall(reqBuilder.build())
            activeCalls.add(call)
            try {
                call.execute().use { resp ->
                    val body = resp.body
                    val contentLen = body.contentLength()
                    if (contentLen > MAX_HTTP_BODY_BYTES) {
                        return NET_ERR_REQUEST
                    }
                    val bytes = readBoundedResponseBytes(body.byteStream(), MAX_HTTP_BODY_BYTES)
                        ?: return NET_ERR_REQUEST
                    val currentTracked = synchronized(memoryLock) { totalTrackedMemoryBytes }
                    if (currentTracked + bytes.size.toLong() > maxTotalMemoryBytes) {
                        return NET_ERR_REQUEST
                    }
                    item.response = AidokuStoreItem.HttpResponseItem(
                        url = resp.request.url.toString(),
                        statusCode = resp.code,
                        headers = resp.headers,
                        data = bytes,
                    )
                    return 0
                }
            } finally {
                activeCalls.remove(call)
            }
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
            return NET_ERR_REQUEST
        } catch (_: Exception) {
            return NET_ERR_REQUEST
        }
    }

    private fun awaitRateLimitSlot(entryEpoch: Long) {
        synchronized(requestTimestampsMs) {
            while (true) {
                if (cancelEpoch != entryEpoch || Thread.currentThread().isInterrupted) {
                    throw InterruptedException("Rate limit wait cancelled")
                }
                val permits = rateLimitPermits
                val windowMs = rateLimitWindowMs
                if (permits <= 0 || windowMs <= 0L) return
                val now = System.currentTimeMillis()
                while (requestTimestampsMs.isNotEmpty() && now - requestTimestampsMs.first() >= windowMs) {
                    requestTimestampsMs.removeFirst()
                }
                if (requestTimestampsMs.size < permits) {
                    requestTimestampsMs.addLast(now)
                    return
                }
                val oldest = requestTimestampsMs.first()
                val sleepMs = (oldest + windowMs - now).coerceIn(1L, 1000L)
                (requestTimestampsMs as Object).wait(sleepMs)
            }
        }
    }

    private fun readBoundedResponseBytes(stream: java.io.InputStream, limit: Int): ByteArray? {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = stream.read(buf)
            if (read == -1) break
            total += read
            if (total > limit) return null
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    companion object {
        const val MAX_OPEN_HANDLES = 8192
        const val MAX_HTTP_BODY_BYTES = 32 * 1024 * 1024
        const val MAX_TOTAL_MEMORY_BYTES = 320L * 1024 * 1024
        const val MAX_RATE_LIMIT_WINDOW_MS = 300_000L

        const val NET_ERR_INVALID_DESCRIPTOR = -1
        const val NET_ERR_INVALID_STRING = -2
        const val NET_ERR_INVALID_METHOD = -3
        const val NET_ERR_INVALID_URL = -4
        const val NET_ERR_INVALID_HTML = -5
        const val NET_ERR_INVALID_BUFFER_SIZE = -6
        const val NET_ERR_MISSING_DATA = -7
        const val NET_ERR_MISSING_RESPONSE = -8
        const val NET_ERR_MISSING_URL = -9
        const val NET_ERR_REQUEST = -10
        const val NET_ERR_FAILED_MEMORY_WRITE = -11
        const val NET_ERR_NOT_AN_IMAGE = -12

        fun isValidHeaderName(name: String): Boolean =
            name.isNotEmpty() && name.all { it in '\u0021'..'\u007e' && it != ':' }

        fun sanitizeHeaderValue(name: String, rawValue: String): String? {
            if (rawValue.any { it == '\r' || it == '\n' || it == '\u0000' }) {
                return null
            }
            var needsEncoding = false
            for (ch in rawValue) {
                if (ch != '\t' && (ch < '\u0020' || ch > '\u007e')) {
                    needsEncoding = true
                    break
                }
            }
            if (!needsEncoding) return rawValue

            if (name.equals("Referer", ignoreCase = true) ||
                name.equals("Origin", ignoreCase = true) ||
                rawValue.startsWith("http://", ignoreCase = true) ||
                rawValue.startsWith("https://", ignoreCase = true)
            ) {
                val parsed = rawValue.toHttpUrlOrNull()?.toString()
                if (parsed != null && parsed.all { it == '\t' || (it in '\u0020'..'\u007e') }) {
                    return parsed
                }
            }

            val sb = StringBuilder(rawValue.length + 16)
            var i = 0
            while (i < rawValue.length) {
                val cp = rawValue.codePointAt(i)
                val charCount = Character.charCount(cp)
                if (cp == '\t'.code || cp in 0x20..0x7e) {
                    sb.append(cp.toChar())
                } else if (cp >= 0x80) {
                    val utf8 = String(Character.toChars(cp)).toByteArray(Charsets.UTF_8)
                    for (b in utf8) {
                        val v = b.toInt() and 0xff
                        sb.append('%')
                        sb.append(HEX_CHARS[v ushr 4])
                        sb.append(HEX_CHARS[v and 0x0f])
                    }
                }
                i += charCount
            }
            return sb.toString()
        }

        private val HEX_CHARS = "0123456789ABCDEF".toCharArray()

        fun decodeHtmlString(data: ByteArray, headers: Headers): String {
            val ct = headers["Content-Type"]
            val charsetName = ct?.split(';')
                ?.map { it.trim() }
                ?.firstOrNull { it.startsWith("charset=", ignoreCase = true) }
                ?.substringAfter('=')
                ?.trim()
                ?.trim('"')
            val charset = charsetName?.let { runCatching { Charset.forName(it) }.getOrNull() } ?: Charsets.UTF_8
            return String(data, charset)
        }
    }
}
