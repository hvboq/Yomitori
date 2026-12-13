package mihon.data.extension.service

import eu.kanade.tachiyomi.extension.model.Extension
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.HttpException
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.await
import eu.kanade.tachiyomi.network.sanitizeUrlStringForLog
import kotlinx.serialization.SerializationException
import kotlinx.serialization.decodeFromByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.okio.decodeFromBufferedSource
import kotlinx.serialization.protobuf.ProtoBuf
import logcat.LogPriority
import mihon.data.extension.model.NetworkExtensionStore
import mihon.data.extension.model.NetworkLegacyExtension
import mihon.data.extension.model.NetworkLegacyExtensionRepo
import mihon.data.extension.model.toAvailableExtensions
import mihon.domain.extension.model.ExtensionStore
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Response
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Source
import okio.buffer
import okio.gzip
import tachiyomi.core.common.util.system.logcat
import java.io.EOFException
import java.io.IOException
import kotlin.coroutines.cancellation.CancellationException

class ExtensionStoreService private constructor(
    private val client: OkHttpClient,
    private val json: Json,
    private val protoBuf: ProtoBuf,
) {
    constructor(
        network: NetworkHelper,
        json: Json,
        protoBuf: ProtoBuf,
    ) : this(
        client = createClient(network.client),
        json = json,
        protoBuf = protoBuf,
    )

    suspend fun fetch(indexUrl: String): Result<ExtensionStore> {
        var updatedIndexUrl = indexUrl
        try {
            var currentHttpUrl = validateStoreUrl(updatedIndexUrl)
            val visitedIndexUrls = mutableSetOf<HttpUrl>()
            var indexV2Hops = 0

            while (true) {
                if (!visitedIndexUrls.add(currentHttpUrl)) {
                    throw IOException("Circular extension store index_v2 reference detected")
                }

                val payload = executeGet(currentHttpUrl).use { readBoundedPayload(it) }
                if (payload.isEmpty()) {
                    throw EOFException("Extension store response is empty")
                }

                val marker = payload.jsonMarker()
                val networkStore = if (marker == '[') {
                    if (
                        currentHttpUrl.encodedQuery != null ||
                        !currentHttpUrl.encodedPath.endsWith("/index.min.json") ||
                        !updatedIndexUrl.endsWith("/index.min.json")
                    ) {
                        throw IllegalArgumentException("Provided legacy store url is not valid")
                    }
                    val repoUrl = updatedIndexUrl.removeSuffix("/index.min.json") + "/repo.json"
                    val repoHttpUrl = validateStoreUrl(repoUrl)
                    if (!visitedIndexUrls.add(repoHttpUrl)) {
                        throw IOException("Circular extension store index_v2 reference detected")
                    }
                    updatedIndexUrl = repoUrl
                    currentHttpUrl = repoHttpUrl
                    val repoPayload = executeGet(currentHttpUrl).use { readBoundedPayload(it) }
                    if (repoPayload.isEmpty()) {
                        throw EOFException("Extension store response is empty")
                    }
                    json.decodeFromBufferedSource<NetworkLegacyExtensionRepo>(Buffer().write(repoPayload))
                } else if (marker == '{') {
                    try {
                        json.decodeFromBufferedSource<NetworkLegacyExtensionRepo>(Buffer().write(payload))
                    } catch (_: IllegalArgumentException) {
                        decodeObject<NetworkExtensionStore>(payload)
                    }
                } else {
                    protoBuf.decodeFromByteArray<NetworkExtensionStore>(payload)
                }

                if (networkStore is NetworkLegacyExtensionRepo && networkStore.indexV2 != null) {
                    val nextUrl = networkStore.indexV2
                    val nextHttpUrl = validateStoreUrl(nextUrl)
                    if (nextHttpUrl in visitedIndexUrls) {
                        throw IOException("Circular extension store index_v2 reference detected")
                    }
                    if (indexV2Hops >= MAX_INDEX_V2_HOPS) {
                        throw IOException("Exceeded maximum extension store index_v2 hops ($MAX_INDEX_V2_HOPS)")
                    }
                    indexV2Hops++
                    updatedIndexUrl = nextUrl
                    currentHttpUrl = nextHttpUrl
                    continue
                }

                val store = networkStore.toExtensionStore(updatedIndexUrl)
                store.extensionListUrl?.let(::validateStoreUrl)
                return Result.success(store)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.ERROR, e) {
                "Failed to add extension store '${sanitizeUrlStringForLog(updatedIndexUrl)}'"
            }
            return Result.failure(e)
        }
    }

    suspend fun getExtensions(store: ExtensionStore): Result<List<Extension.Available>> {
        return try {
            val extensions = if (store.extensionListUrl != null) {
                val listUrl = validateStoreUrl(store.extensionListUrl!!)
                val payload = executeGet(listUrl).use { readBoundedPayload(it) }
                if (payload.isEmpty()) {
                    throw EOFException("Extension store response is empty")
                }
                decodeObject<NetworkExtensionStore.ExtensionList>(payload)
                    .toAvailableExtensions(store)
            } else if (!store.isLegacy) {
                val indexUrl = validateStoreUrl(store.indexUrl)
                val payload = executeGet(indexUrl).use { readBoundedPayload(it) }
                if (payload.isEmpty()) {
                    throw EOFException("Extension store response is empty")
                }
                decodeObject<NetworkExtensionStore>(payload)
                    .extensionList!!
                    .toAvailableExtensions(store)
            } else {
                validateStoreUrl(store.indexUrl)
                val storeBaseUrl = store.indexUrl.removeSuffix("/repo.json")
                val legacyListUrl = validateStoreUrl("$storeBaseUrl/index.min.json")
                val payload = executeGet(legacyListUrl).use { readBoundedPayload(it) }
                if (payload.isEmpty()) {
                    throw EOFException("Extension store response is empty")
                }
                json.decodeFromBufferedSource<List<NetworkLegacyExtension>>(Buffer().write(payload))
                    .map { it.toAvailableExtension(store, storeBaseUrl) }
            }
            Result.success(extensions)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }

    private fun Byte.isJsonWhitespace(): Boolean = toInt() in 9..10 || toInt() == 13 || toInt() == 32

    private fun ByteArray.jsonMarker(): Char? {
        val offset = indexOfFirst { !it.isJsonWhitespace() }
        val marker = getOrNull(offset)?.toInt()?.toChar()
        if (offset > 0 && marker == '[') {
            // A store name of length 91 starts with LF + '['. Required protobuf string field 2
            // has tag 0x12, which cannot occur literally anywhere in a JSON array.
            if (any { it.toInt() in 0..31 && !it.isJsonWhitespace() }) return null
        }
        return marker
    }

    private inline fun <reified T> decodeObject(payload: ByteArray): T {
        if (payload.jsonMarker() == '{') {
            try {
                return json.decodeFromBufferedSource<T>(Buffer().write(payload))
            } catch (e: SerializationException) {
                if (payload[0] == '{'.code.toByte()) throw e
            }
        }
        return protoBuf.decodeFromByteArray(payload)
    }

    private suspend fun executeGet(initialUrl: HttpUrl): Response {
        var currentUrl = initialUrl
        val visitedUrls = mutableSetOf(currentUrl)
        var redirects = 0

        while (true) {
            val response = client.newCall(GET(currentUrl)).await()
            if (response.code in REDIRECT_STATUS_CODES) {
                val location = response.header("Location")
                response.close()
                if (location.isNullOrBlank()) {
                    throw HttpException(response.code)
                }
                if (redirects >= MAX_HTTP_REDIRECTS) {
                    throw IOException("Too many redirects while fetching extension store")
                }
                val nextUrl = resolveRedirectUrl(currentUrl, location)
                if (!visitedUrls.add(nextUrl)) {
                    throw IOException("Redirect loop detected while fetching extension store")
                }
                currentUrl = nextUrl
                redirects++
                continue
            }

            if (!response.isSuccessful) {
                response.close()
                throw HttpException(response.code)
            }

            try {
                validateHttpUrl(response.request.url)
            } catch (e: Exception) {
                response.close()
                throw e
            }
            return response
        }
    }

    private fun readBoundedPayload(
        response: Response,
        maxBytes: Long = MAX_RESPONSE_BYTES,
    ): ByteArray {
        val body = response.body
        val contentLength = body.contentLength()
        if (contentLength > maxBytes + GZIP_OVERHEAD_BYTES) {
            throw IOException("Extension store response exceeded maximum size of $maxBytes bytes")
        }
        val rawSource = body.source()
        val isGzip = rawSource.isGzipped()
        val maxRawBytes = if (isGzip) maxBytes + GZIP_OVERHEAD_BYTES else maxBytes
        if (contentLength > maxRawBytes) {
            throw IOException("Extension store response exceeded maximum size of $maxBytes bytes")
        }
        val boundedRaw = if (isGzip) {
            BoundedSource(rawSource, maxRawBytes).buffer()
        } else {
            rawSource
        }
        val payloadSource = if (isGzip) boundedRaw.gzip().buffer() else boundedRaw
        return payloadSource.use { source ->
            readBoundedBytes(source, maxBytes)
        }
    }

    private fun readBoundedBytes(source: BufferedSource, maxBytes: Long): ByteArray {
        val sink = Buffer()
        while (true) {
            val remaining = maxBytes - sink.size
            val toRead = minOf(READ_CHUNK_BYTES, remaining + 1L)
            val read = source.read(sink, toRead)
            if (read == -1L) {
                break
            }
            if (sink.size > maxBytes) {
                throw IOException("Extension store response exceeded maximum size of $maxBytes bytes")
            }
        }
        return sink.readByteArray()
    }

    private fun BufferedSource.isGzipped(): Boolean {
        return peek().use { peeked ->
            try {
                peeked.request(2L) && peeked.readShort().toInt() == 0x1f8b
            } catch (_: Exception) {
                false
            }
        }
    }

    private class BoundedSource(
        delegate: Source,
        private val maxBytes: Long,
    ) : ForwardingSource(delegate) {
        private var totalRead = 0L

        override fun read(sink: Buffer, byteCount: Long): Long {
            if (totalRead > maxBytes) {
                throw IOException("Extension store compressed response exceeded maximum size of $maxBytes bytes")
            }
            if (byteCount == 0L) {
                return 0L
            }
            val remaining = maxBytes - totalRead
            val toRead = minOf(byteCount, remaining + 1L)
            val read = super.read(sink, toRead)
            if (read > 0L) {
                totalRead += read
                if (totalRead > maxBytes) {
                    throw IOException("Extension store compressed response exceeded maximum size of $maxBytes bytes")
                }
            }
            return read
        }
    }

    companion object {
        const val MAX_RESPONSE_BYTES = 16L * 1024L * 1024L
        const val MAX_INDEX_V2_HOPS = 4
        const val MAX_HTTP_REDIRECTS = 5

        private const val GZIP_OVERHEAD_BYTES = 64L * 1024L
        private const val READ_CHUNK_BYTES = 8_192L
        private val REDIRECT_STATUS_CODES = setOf(301, 302, 303, 307, 308)

        fun createWithClient(
            client: OkHttpClient,
            json: Json,
            protoBuf: ProtoBuf,
        ): ExtensionStoreService {
            return ExtensionStoreService(
                client = createClient(client),
                json = json,
                protoBuf = protoBuf,
            )
        }

        fun createClient(baseClient: OkHttpClient): OkHttpClient {
            return baseClient.newBuilder()
                .followRedirects(false)
                .followSslRedirects(false)
                .addNetworkInterceptor { chain ->
                    try {
                        validateHttpUrl(chain.request().url)
                    } catch (e: IllegalArgumentException) {
                        throw IOException(e.message, e)
                    }
                    chain.proceed(chain.request())
                }
                .build()
        }

        private fun validateStoreUrl(rawUrl: String): HttpUrl {
            if (rawUrl.isBlank() || rawUrl != rawUrl.trim() || rawUrl.any { it.isISOControl() }) {
                throw IllegalArgumentException("Extension store URL is not valid")
            }
            if (!rawUrl.startsWith("https://", ignoreCase = true)) {
                throw IllegalArgumentException("Extension store URL must use HTTPS")
            }
            if (rawUrl.contains('#')) {
                throw IllegalArgumentException("Extension store URL must not contain a fragment")
            }
            if (hasAuthorityUserInfo(rawUrl)) {
                throw IllegalArgumentException("Extension store URL must not contain userinfo")
            }
            val parsed = rawUrl.toHttpUrlOrNull()
                ?: throw IllegalArgumentException("Extension store URL is not valid")
            return validateHttpUrl(parsed)
        }

        private fun resolveRedirectUrl(currentUrl: HttpUrl, location: String): HttpUrl {
            if (location.isBlank() || location != location.trim() || location.any { it.isISOControl() }) {
                throw IllegalArgumentException("Extension store redirect URL is not valid")
            }
            if (location.contains('#')) {
                throw IllegalArgumentException("Extension store URL must not contain a fragment")
            }
            if (hasAuthorityUserInfo(location)) {
                throw IllegalArgumentException("Extension store URL must not contain userinfo")
            }
            val resolved = currentUrl.resolve(location)
                ?: throw IllegalArgumentException("Extension store redirect URL is not valid")
            return validateHttpUrl(resolved)
        }

        private fun validateHttpUrl(url: HttpUrl): HttpUrl {
            if (!url.isHttps) {
                throw IllegalArgumentException("Extension store URL must use HTTPS")
            }
            if (url.encodedUsername.isNotEmpty() || url.encodedPassword.isNotEmpty()) {
                throw IllegalArgumentException("Extension store URL must not contain userinfo")
            }
            if (url.fragment != null) {
                throw IllegalArgumentException("Extension store URL must not contain a fragment")
            }
            if (url.host.isBlank()) {
                throw IllegalArgumentException("Extension store URL must have a valid host")
            }
            return url
        }

        private fun hasAuthorityUserInfo(rawUrl: String): Boolean {
            val isSchemeRelative = rawUrl.length >= 2 &&
                (rawUrl[0] == '/' || rawUrl[0] == '\\') &&
                (rawUrl[1] == '/' || rawUrl[1] == '\\')
            val authorityStart = if (isSchemeRelative) {
                var idx = 2
                while (idx < rawUrl.length && (rawUrl[idx] == '/' || rawUrl[idx] == '\\')) {
                    idx++
                }
                idx
            } else {
                val colonIndex = rawUrl.indexOf(':')
                val firstDelimiter = rawUrl.indexOfAny(charArrayOf('/', '?', '#', '\\'))
                if (colonIndex <= 0 || firstDelimiter in 0 until colonIndex) {
                    return false
                }
                var idx = colonIndex + 1
                if (idx >= rawUrl.length || (rawUrl[idx] != '/' && rawUrl[idx] != '\\')) {
                    return false
                }
                while (idx < rawUrl.length && (rawUrl[idx] == '/' || rawUrl[idx] == '\\')) {
                    idx++
                }
                idx
            }
            val authorityEnd = rawUrl.indexOfAny(charArrayOf('/', '?', '#', '\\'), startIndex = authorityStart)
                .let { if (it < 0) rawUrl.length else it }
            return rawUrl.substring(authorityStart, authorityEnd).contains('@')
        }
    }
}
