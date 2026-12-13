package mihon.data.extension.service

import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToByteArray
import kotlinx.serialization.json.Json
import kotlinx.serialization.protobuf.ProtoBuf
import mihon.data.extension.model.NetworkExtensionStore
import mihon.domain.extension.model.ExtensionStore
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.jupiter.api.Test
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.GZIPOutputStream

class ExtensionStoreServiceTest {

    @Test
    fun `normal HTTPS legacy to v2 flow preserves signing key and loads extensions`() {
        val v2ProtoStore = NetworkExtensionStore(
            name = "Trusted Store",
            badgeLabel = "Trusted",
            signingKey = VALID_SIGNING_KEY,
            contact = NetworkExtensionStore.Contact(
                website = "https://store.example",
                discord = null,
            ),
            extensionList = null,
            extensionListUrl = "https://store.example/v2/extensions.json.gz",
        )
        val v2ProtoGzipped = gzipBytes(ProtoBuf.encodeToByteArray(v2ProtoStore))
        val extensionListJson =
            """{"extensions":[{"name":"Sample","packageName":"eu.kanade.ext.sample",""" +
                """"resources":{"apkUrl":"https://store.example/sample.apk",""" +
                """"iconUrl":"https://store.example/sample.png"},""" +
                """"extensionLib":"1.5","versionCode":3,"versionName":"1.5.3",""" +
                """"contentWarning":"SAFE","sources":[{"id":1,"name":"Sample","language":"en"}]}]}"""
        val extensionListGzipped = gzipBytes(("\r\n  " + extensionListJson).toByteArray(Charsets.UTF_8))

        withService(
            handler = { request ->
                when (request.url.toString()) {
                    "https://store.example/index.min.json" -> okResponse(request, "\r\n  []")
                    "https://store.example/repo.json" -> okResponse(
                        request,
                        legacyRepoJson(
                            name = "Legacy Store",
                            signingKey = VALID_SIGNING_KEY,
                            indexV2 = "https://store.example/v2/index.proto.gz",
                        ),
                    )
                    "https://store.example/v2/index.proto.gz" -> redirectResponse(
                        request,
                        code = 302,
                        location = "/cdn/v2/index.proto.gz",
                    )
                    "https://store.example/cdn/v2/index.proto.gz" -> okBytesResponse(request, v2ProtoGzipped)
                    "https://store.example/v2/extensions.json.gz" -> okBytesResponse(request, extensionListGzipped)
                    else -> error("Unexpected request: ${request.url}")
                }
            },
        ) { service, requestedUrls ->
            val fetched = service.fetch("https://store.example/index.min.json")
            fetched.isSuccess shouldBe true
            val store = fetched.getOrThrow()
            store.indexUrl shouldBe "https://store.example/v2/index.proto.gz"
            store.name shouldBe "Trusted Store"
            store.signingKey shouldBe VALID_SIGNING_KEY
            ExtensionStore.isValidSigningKey(store.signingKey) shouldBe true
            store.isLegacy shouldBe false
            store.extensionListUrl shouldBe "https://store.example/v2/extensions.json.gz"

            val extensionsResult = service.getExtensions(store)
            extensionsResult.isSuccess shouldBe true
            val extensions = extensionsResult.getOrThrow()
            extensions.size shouldBe 1
            extensions.single().pkgName shouldBe "eu.kanade.ext.sample"
            extensions.single().store.signingKey shouldBe VALID_SIGNING_KEY

            requestedUrls shouldBe listOf(
                "https://store.example/index.min.json",
                "https://store.example/repo.json",
                "https://store.example/v2/index.proto.gz",
                "https://store.example/cdn/v2/index.proto.gz",
                "https://store.example/v2/extensions.json.gz",
            )
        }
    }

    @Test
    fun `fetch and embedded list tolerate padded JSON and preserve protobuf marker collisions`() {
        val url = "https://store.example/store"
        val list = NetworkExtensionStore.ExtensionList(
            listOf(
                NetworkExtensionStore.Extension(
                    name = "Sample",
                    packageName = "eu.kanade.ext.sample",
                    resources = NetworkExtensionStore.Resources("$url/sample.apk", "$url/sample.png"),
                    extensionLib = "1.5",
                    versionCode = 3,
                    versionName = "1.5.3",
                    contentWarning = NetworkExtensionStore.ContentWarning.SAFE,
                    sources = listOf(NetworkExtensionStore.Source(1, "Sample", "en")),
                ),
            ),
        )
        val store = NetworkExtensionStore(
            name = "s".repeat(123),
            badgeLabel = "Store",
            signingKey = VALID_SIGNING_KEY,
            contact = NetworkExtensionStore.Contact("https://store.example", null),
            extensionList = list,
            extensionListUrl = null,
        )
        val json = Json.encodeToString(NetworkExtensionStore.serializer(), store)
        val binary = ProtoBuf.encodeToByteArray(store)
        binary.take(2) shouldBe listOf(0x0A.toByte(), '{'.code.toByte())
        val arrayCollision = ProtoBuf.encodeToByteArray(store.copy(name = "]" + "s".repeat(90)))
        // Field four is unknown in ExtensionList. The varint value is itself the JSON object marker.
        val listWithUnknownField = byteArrayOf(0x20, 0x7B) + ProtoBuf.encodeToByteArray(list)
        for (bytes in listOf(("\r\n  " + json).toByteArray(), binary, arrayCollision)) {
            withService(handler = { request ->
                okBytesResponse(request, if (request.url.toString() == "$url/list") listWithUnknownField else bytes)
            }) { service, _ ->
                val fetched = service.fetch(url).getOrThrow()
                fetched.signingKey shouldBe VALID_SIGNING_KEY
                service.getExtensions(fetched).getOrThrow().single().pkgName shouldBe "eu.kanade.ext.sample"
                val separate = fetched.copy(extensionListUrl = "$url/list")
                service.getExtensions(separate).getOrThrow().single().pkgName shouldBe "eu.kanade.ext.sample"
            }
        }
    }

    @Test
    fun `rejects HTTP userinfo and fragment on initial URL index_v2 and extensionListUrl`() {
        val rejectedInitialUrls = listOf(
            "http://store.example/repo.json",
            "http://127.0.0.1:8080/repo.json",
            "HTTP://store.example/repo.json",
            "https://user:pass@store.example/repo.json",
            "https://user@store.example/repo.json",
            "https://@store.example/repo.json",
            "https://store.example/repo.json#section",
            "https://store.example/repo.json#",
        )

        withService(
            handler = { request -> error("No network request expected for ${request.url}") },
        ) { service, requestedUrls ->
            for (badUrl in rejectedInitialUrls) {
                val result = service.fetch(badUrl)
                result.isFailure shouldBe true
                result.exceptionOrNull().shouldBeInstanceOf<IllegalArgumentException>()
            }
            requestedUrls shouldBe emptyList()
        }

        // createWithClient preserves the exact same HTTPS-only boundary (no localhost/cleartext bypass)
        val injectedRequests = CopyOnWriteArrayList<String>()
        val injectedClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                injectedRequests += chain.request().url.toString()
                error("No network request expected for ${chain.request().url}")
            }
            .build()
        try {
            val injectedService = ExtensionStoreService.createWithClient(
                client = injectedClient,
                json = Json { ignoreUnknownKeys = true },
                protoBuf = ProtoBuf,
            )
            runBlocking<Unit> {
                val httpResult = injectedService.fetch("http://127.0.0.1/repo.json")
                httpResult.isFailure shouldBe true
                httpResult.exceptionOrNull().shouldBeInstanceOf<IllegalArgumentException>()
            }
            injectedRequests shouldBe emptyList()
        } finally {
            injectedClient.dispatcher.executorService.shutdown()
            injectedClient.connectionPool.evictAll()
        }

        val badSecondaryUrls = listOf(
            "http://store.example/v2/index.json",
            "https://user:pass@store.example/v2/index.json",
            "https://@store.example/v2/index.json",
            "https://store.example/v2/index.json#frag",
        )

        for (badNextUrl in badSecondaryUrls) {
            withService(
                handler = { request ->
                    when (request.url.toString()) {
                        "https://store.example/repo.json" -> okResponse(
                            request,
                            legacyRepoJson(
                                name = "Legacy",
                                signingKey = VALID_SIGNING_KEY,
                                indexV2 = badNextUrl,
                            ),
                        )
                        "https://store.example/v2.json" -> okResponse(
                            request,
                            v2StoreJson(
                                name = "V2",
                                signingKey = VALID_SIGNING_KEY,
                                extensionListUrl = badNextUrl,
                            ),
                        )
                        else -> error("Bad URL must not be requested: ${request.url}")
                    }
                },
            ) { service, requestedUrls ->
                val v2HopResult = service.fetch("https://store.example/repo.json")
                v2HopResult.isFailure shouldBe true
                v2HopResult.exceptionOrNull().shouldBeInstanceOf<IllegalArgumentException>()

                val listUrlFetchResult = service.fetch("https://store.example/v2.json")
                listUrlFetchResult.isFailure shouldBe true
                listUrlFetchResult.exceptionOrNull().shouldBeInstanceOf<IllegalArgumentException>()

                val storedWithBadList = ExtensionStore(
                    indexUrl = "https://store.example/v2.json",
                    name = "V2",
                    badgeLabel = "V2",
                    signingKey = VALID_SIGNING_KEY,
                    contact = ExtensionStore.Contact(website = "https://store.example", discord = null),
                    isLegacy = false,
                    extensionListUrl = badNextUrl,
                )
                val extResult = service.getExtensions(storedWithBadList)
                extResult.isFailure shouldBe true
                extResult.exceptionOrNull().shouldBeInstanceOf<IllegalArgumentException>()

                requestedUrls shouldBe listOf(
                    "https://store.example/repo.json",
                    "https://store.example/v2.json",
                )
            }
        }
    }

    @Test
    fun `disables OkHttp auto redirects and rejects HTTPS to HTTP downgrade and unsafe redirects`() {
        val baseClient = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .build()
        val storeClient = ExtensionStoreService.createClient(baseClient)
        storeClient.followRedirects shouldBe false
        storeClient.followSslRedirects shouldBe false

        val unsafeLocations = listOf(
            "http://store.example/downgraded.json",
            "HTTP://store.example/downgraded.json",
            "https://user:pass@store.example/index.json",
            "https://@store.example/index.json",
            "//user@store.example/index.json",
            "//@store.example/index.json",
            "https://store.example/index.json#frag",
            "/index.json#frag",
        )

        for (location in unsafeLocations) {
            withService(
                handler = { request ->
                    when (request.url.toString()) {
                        "https://store.example/start.json" -> redirectResponse(request, 302, location)
                        "https://store.example/extensions.json" -> redirectResponse(request, 301, location)
                        else -> error("Unsafe redirect target must not be fetched: ${request.url}")
                    }
                },
            ) { service, requestedUrls ->
                val fetchResult = service.fetch("https://store.example/start.json")
                fetchResult.isFailure shouldBe true
                fetchResult.exceptionOrNull().shouldBeInstanceOf<IllegalArgumentException>()

                val store = ExtensionStore(
                    indexUrl = "https://store.example/start.json",
                    name = "Store",
                    badgeLabel = "Store",
                    signingKey = VALID_SIGNING_KEY,
                    contact = ExtensionStore.Contact(website = "https://store.example", discord = null),
                    isLegacy = false,
                    extensionListUrl = "https://store.example/extensions.json",
                )
                val extResult = service.getExtensions(store)
                extResult.isFailure shouldBe true
                extResult.exceptionOrNull().shouldBeInstanceOf<IllegalArgumentException>()

                requestedUrls shouldBe listOf(
                    "https://store.example/start.json",
                    "https://store.example/extensions.json",
                )
            }
        }

        // Redirect loop A -> B -> A must fail cleanly with IOException
        withService(
            handler = { request ->
                when (request.url.toString()) {
                    "https://store.example/r1.json" -> redirectResponse(request, 302, "https://store.example/r2.json")
                    "https://store.example/r2.json" -> redirectResponse(request, 302, "https://store.example/r1.json")
                    else -> error("Unexpected redirect request: ${request.url}")
                }
            },
        ) { service, requestedUrls ->
            val result = service.fetch("https://store.example/r1.json")
            result.isFailure shouldBe true
            result.exceptionOrNull().shouldBeInstanceOf<IOException>()
            requestedUrls shouldBe listOf(
                "https://store.example/r1.json",
                "https://store.example/r2.json",
            )
        }
    }

    @Test
    fun `rejects self loop 2-node cycle and deep index_v2 chain before StackOverflowError`() {
        // Self-loop (including case/default-port normalization)
        withService(
            handler = { request ->
                okResponse(
                    request,
                    legacyRepoJson(
                        name = "Self Loop",
                        signingKey = VALID_SIGNING_KEY,
                        indexV2 = "https://LOOP.EXAMPLE:443/a.json",
                    ),
                )
            },
        ) { service, requestedUrls ->
            val result = service.fetch("https://loop.example/a.json")
            result.isFailure shouldBe true
            result.exceptionOrNull().shouldBeInstanceOf<IOException>()
            requestedUrls shouldBe listOf("https://loop.example/a.json")
        }

        // 2-node cycle: A -> B -> A
        withService(
            handler = { request ->
                when (request.url.toString()) {
                    "https://cycle.example/a.json" -> okResponse(
                        request,
                        legacyRepoJson("A", VALID_SIGNING_KEY, indexV2 = "https://cycle.example/b.json"),
                    )
                    "https://cycle.example/b.json" -> okResponse(
                        request,
                        legacyRepoJson("B", VALID_SIGNING_KEY, indexV2 = "https://cycle.example/a.json"),
                    )
                    else -> error("Unexpected request: ${request.url}")
                }
            },
        ) { service, requestedUrls ->
            val result = service.fetch("https://cycle.example/a.json")
            result.isFailure shouldBe true
            result.exceptionOrNull().shouldBeInstanceOf<IOException>()
            requestedUrls shouldBe listOf(
                "https://cycle.example/a.json",
                "https://cycle.example/b.json",
            )
        }

        // Deep chain exceeding MAX_INDEX_V2_HOPS
        withService(
            handler = { request ->
                val hop = request.url.encodedPath.removePrefix("/hop-").removeSuffix(".json").toInt()
                okResponse(
                    request,
                    legacyRepoJson(
                        name = "Hop $hop",
                        signingKey = VALID_SIGNING_KEY,
                        indexV2 = "https://deep.example/hop-${hop + 1}.json",
                    ),
                )
            },
        ) { service, requestedUrls ->
            val result = service.fetch("https://deep.example/hop-0.json")
            result.isFailure shouldBe true
            result.exceptionOrNull().shouldBeInstanceOf<IOException>()
            requestedUrls.size shouldBe ExtensionStoreService.MAX_INDEX_V2_HOPS + 1
        }
    }

    @Test
    fun `rejects oversized raw payloads with and without Content-Length and accepts exact limit`() {
        val validJson = v2StoreJson(name = "Exact Limit", signingKey = VALID_SIGNING_KEY, extensionListUrl = null)

        // Known Content-Length exceeding limit fails without consuming stream
        val knownBytesRead = AtomicLong(0L)
        withService(
            handler = { request ->
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        streamingJsonBody(
                            jsonPrefix = validJson,
                            totalBytes = ExtensionStoreService.MAX_RESPONSE_BYTES * 2L,
                            knownContentLength = true,
                            bytesReadCounter = knownBytesRead,
                        ),
                    )
                    .build()
            },
        ) { service, _ ->
            val result = service.fetch("https://store.example/raw-known.json")
            result.isFailure shouldBe true
            result.exceptionOrNull().shouldBeInstanceOf<IOException>()
            knownBytesRead.get() shouldBe 0L
        }

        // Unknown Content-Length (-1) exceeding limit fails and stops reading near the cap
        val chunkedBytesRead = AtomicLong(0L)
        withService(
            handler = { request ->
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        streamingJsonBody(
                            jsonPrefix = validJson,
                            totalBytes = ExtensionStoreService.MAX_RESPONSE_BYTES * 4L,
                            knownContentLength = false,
                            bytesReadCounter = chunkedBytesRead,
                        ),
                    )
                    .build()
            },
        ) { service, _ ->
            val result = service.fetch("https://store.example/raw-chunked.json")
            result.isFailure shouldBe true
            result.exceptionOrNull().shouldBeInstanceOf<IOException>()
            (chunkedBytesRead.get() <= ExtensionStoreService.MAX_RESPONSE_BYTES + 64L * 1024L) shouldBe true
        }

        // Exact limit with unknown Content-Length succeeds
        withService(
            handler = { request ->
                Response.Builder()
                    .request(request)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(
                        streamingJsonBody(
                            jsonPrefix = validJson,
                            totalBytes = ExtensionStoreService.MAX_RESPONSE_BYTES,
                            knownContentLength = false,
                        ),
                    )
                    .build()
            },
        ) { service, _ ->
            val result = service.fetch("https://store.example/raw-exact.json")
            result.isSuccess shouldBe true
            result.getOrThrow().signingKey shouldBe VALID_SIGNING_KEY
        }
    }

    @Test
    fun `rejects oversized gzip payloads with and without Content-Length and accepts exact limit`() {
        val validStoreJson = v2StoreJson(name = "Gzip Store", signingKey = VALID_SIGNING_KEY, extensionListUrl = null)
        val oversizedStoreGzip = gzipJsonPaddedTo(validStoreJson, ExtensionStoreService.MAX_RESPONSE_BYTES + 1L)
        val exactStoreGzip = gzipJsonPaddedTo(validStoreJson, ExtensionStoreService.MAX_RESPONSE_BYTES)
        val oversizedListGzip = gzipJsonPaddedTo(
            """{"extensions":[]}""",
            ExtensionStoreService.MAX_RESPONSE_BYTES + 1L,
        )

        for (knownContentLength in listOf(true, false)) {
            withService(
                handler = { request ->
                    val bytes = when (request.url.toString()) {
                        "https://store.example/bomb.json.gz" -> oversizedStoreGzip
                        "https://store.example/list-bomb.json.gz" -> oversizedListGzip
                        else -> error("Unexpected request: ${request.url}")
                    }
                    rawBytesResponse(request, bytes, knownContentLength)
                },
            ) { service, _ ->
                val fetchResult = service.fetch("https://store.example/bomb.json.gz")
                fetchResult.isFailure shouldBe true
                fetchResult.exceptionOrNull().shouldBeInstanceOf<IOException>()

                val store = ExtensionStore(
                    indexUrl = "https://store.example/index.json",
                    name = "Gzip Store",
                    badgeLabel = "Gzip",
                    signingKey = VALID_SIGNING_KEY,
                    contact = ExtensionStore.Contact(website = "https://store.example", discord = null),
                    isLegacy = false,
                    extensionListUrl = "https://store.example/list-bomb.json.gz",
                )
                val listResult = service.getExtensions(store)
                listResult.isFailure shouldBe true
                listResult.exceptionOrNull().shouldBeInstanceOf<IOException>()
            }
        }

        withService(
            handler = { request -> rawBytesResponse(request, exactStoreGzip, knownContentLength = false) },
        ) { service, _ ->
            val exactResult = service.fetch("https://store.example/exact.json.gz")
            exactResult.isSuccess shouldBe true
            exactResult.getOrThrow().signingKey shouldBe VALID_SIGNING_KEY
        }
    }

    private fun withService(
        handler: (Request) -> Response,
        block: suspend (ExtensionStoreService, List<String>) -> Unit,
    ) = runBlocking<Unit> {
        val requestedUrls = CopyOnWriteArrayList<String>()
        val client = OkHttpClient.Builder()
            .followRedirects(true)
            .followSslRedirects(true)
            .addInterceptor { chain ->
                val request = chain.request()
                requestedUrls += request.url.toString()
                handler(request)
            }
            .build()
        val network = mockk<NetworkHelper>()
        every { network.client } returns client
        val service = ExtensionStoreService(
            network = network,
            json = Json { ignoreUnknownKeys = true },
            protoBuf = ProtoBuf,
        )
        try {
            block(service, requestedUrls)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    private fun okResponse(request: Request, body: String): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body.toResponseBody())
            .build()
    }

    private fun okBytesResponse(request: Request, bytes: ByteArray): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(bytes.toResponseBody())
            .build()
    }

    private fun rawBytesResponse(
        request: Request,
        bytes: ByteArray,
        knownContentLength: Boolean,
    ): Response {
        val body = object : ResponseBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = if (knownContentLength) bytes.size.toLong() else -1L
            override fun source(): BufferedSource = Buffer().write(bytes)
        }
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body(body)
            .build()
    }

    private fun redirectResponse(request: Request, code: Int, location: String): Response {
        return Response.Builder()
            .request(request)
            .protocol(Protocol.HTTP_1_1)
            .code(code)
            .message("Redirect")
            .header("Location", location)
            .body(ByteArray(0).toResponseBody())
            .build()
    }

    private fun legacyRepoJson(name: String, signingKey: String, indexV2: String?): String {
        val v2Field = indexV2?.let { "\"$it\"" } ?: "null"
        return """{"index_v2":$v2Field,"meta":{"name":"$name","shortName":"$name",""" +
            """"website":"https://store.example","signingKeyFingerprint":"$signingKey"}}"""
    }

    private fun v2StoreJson(name: String, signingKey: String, extensionListUrl: String?): String {
        val listUrlField = extensionListUrl?.let { "\"$it\"" } ?: "null"
        return """{"name":"$name","badgeLabel":"$name","signingKey":"$signingKey",""" +
            """"contact":{"website":"https://store.example","discord":null},""" +
            """"extensionList":null,"extensionListUrl":$listUrlField}"""
    }

    private fun gzipBytes(bytes: ByteArray): ByteArray {
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { it.write(bytes) }
        return output.toByteArray()
    }

    private fun gzipJsonPaddedTo(jsonPrefix: String, totalBytes: Long): ByteArray {
        val prefixBytes = jsonPrefix.toByteArray(Charsets.UTF_8)
        require(totalBytes >= prefixBytes.size)
        val output = ByteArrayOutputStream()
        GZIPOutputStream(output).use { gzip ->
            gzip.write(prefixBytes)
            var remaining = totalBytes - prefixBytes.size
            val spaces = ByteArray(8_192) { ' '.code.toByte() }
            while (remaining > 0L) {
                val chunk = minOf(remaining, spaces.size.toLong()).toInt()
                gzip.write(spaces, 0, chunk)
                remaining -= chunk
            }
        }
        return output.toByteArray()
    }

    private fun streamingJsonBody(
        jsonPrefix: String,
        totalBytes: Long,
        knownContentLength: Boolean,
        bytesReadCounter: AtomicLong = AtomicLong(0L),
    ): ResponseBody {
        val prefixBytes = jsonPrefix.toByteArray(Charsets.UTF_8)
        require(totalBytes >= prefixBytes.size)
        val source = object : Source {
            private var emitted = 0L
            private val spaces = ByteArray(8_192) { ' '.code.toByte() }

            override fun read(sink: Buffer, byteCount: Long): Long {
                if (emitted >= totalBytes) return -1L
                val toEmit = minOf(byteCount, totalBytes - emitted)
                if (emitted < prefixBytes.size) {
                    val offset = emitted.toInt()
                    val count = minOf(toEmit, (prefixBytes.size - offset).toLong()).toInt()
                    sink.write(prefixBytes, offset, count)
                    emitted += count
                    bytesReadCounter.addAndGet(count.toLong())
                    return count.toLong()
                }
                val count = minOf(toEmit, spaces.size.toLong()).toInt()
                sink.write(spaces, 0, count)
                emitted += count
                bytesReadCounter.addAndGet(count.toLong())
                return count.toLong()
            }

            override fun timeout(): Timeout = Timeout.NONE

            override fun close() = Unit
        }.buffer()

        return object : ResponseBody() {
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = if (knownContentLength) totalBytes else -1L
            override fun source(): BufferedSource = source
        }
    }

    private companion object {
        val VALID_SIGNING_KEY = "a1".repeat(32)
    }
}
