package mihon.source.hitomi

import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.Filter
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.spyk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.runBlocking
import okhttp3.Cache
import okhttp3.Headers
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import okio.BufferedSource
import okio.ForwardingSource
import okio.Source
import okio.Timeout
import okio.buffer
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.security.MessageDigest
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class HitomiClientTest {
    @Test
    fun `remote suggestions replace the editor token and search every namespace with literal wire paths`() =
        runBlocking<Unit> {
            data class Case(val namespace: String, val segments: List<String>, val encodedPath: String)
            // These are literal protocol expectations, not paths built by the production URL helper.
            val cases = listOf(
                Case(
                    "artist",
                    listOf("artist", "neutral name/a?#%日本-all.nozomi"),
                    "/artist/neutral%20name%2Fa%3F%23%25%E6%97%A5%E6%9C%AC-all.nozomi",
                ),
                Case(
                    "group",
                    listOf("group", "neutral name/a?#%日本-all.nozomi"),
                    "/group/neutral%20name%2Fa%3F%23%25%E6%97%A5%E6%9C%AC-all.nozomi",
                ),
                Case(
                    "series",
                    listOf("series", "neutral name/a?#%日本-all.nozomi"),
                    "/series/neutral%20name%2Fa%3F%23%25%E6%97%A5%E6%9C%AC-all.nozomi",
                ),
                Case(
                    "character",
                    listOf("character", "neutral name/a?#%日本-all.nozomi"),
                    "/character/neutral%20name%2Fa%3F%23%25%E6%97%A5%E6%9C%AC-all.nozomi",
                ),
                Case(
                    "tag",
                    listOf("tag", "neutral name/a?#%日本-all.nozomi"),
                    "/tag/neutral%20name%2Fa%3F%23%25%E6%97%A5%E6%9C%AC-all.nozomi",
                ),
                Case(
                    "female",
                    listOf("tag", "female:neutral name/a?#%日本-all.nozomi"),
                    "/tag/female:neutral%20name%2Fa%3F%23%25%E6%97%A5%E6%9C%AC-all.nozomi",
                ),
                Case(
                    "male",
                    listOf("tag", "male:neutral name/a?#%日本-all.nozomi"),
                    "/tag/male:neutral%20name%2Fa%3F%23%25%E6%97%A5%E6%9C%AC-all.nozomi",
                ),
                Case(
                    "language",
                    listOf("index-neutral name/a?#%日本.nozomi"),
                    "/index-neutral%20name%2Fa%3F%23%25%E6%97%A5%E6%9C%AC.nozomi",
                ),
                Case(
                    "type",
                    listOf("type", "neutral name/a?#%日本-all.nozomi"),
                    "/type/neutral%20name%2Fa%3F%23%25%E6%97%A5%E6%9C%AC-all.nozomi",
                ),
            )
            for (case in cases) {
                var requests = 0
                val client = OkHttpClient.Builder().addInterceptor { chain ->
                    val request = chain.request()
                    request.url.query shouldBe null
                    request.url.fragment shouldBe null
                    request.header("Referer") shouldBe "https://hitomi.la/"
                    val body = when (++requests) {
                        1 -> {
                            request.url.host shouldBe "tagindex.hitomi.la"
                            request.url.encodedPath shouldBe "/${case.namespace}/n.json"
                            """[["Neutral\u3000Name/a?#%日本",31,"${case.namespace}"]]""".toResponseBody()
                        }
                        2 -> {
                            request.url.host shouldBe "ltn.gold-usergeneratedcontent.net"
                            request.url.pathSegments shouldBe case.segments
                            request.url.encodedPath shouldBe case.encodedPath
                            request.header("Range") shouldBe null
                            ids(9, 7, 5).toResponseBody()
                        }
                        else -> error("Unexpected extra fixture request")
                    }
                    Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                        .body(body).build()
                }.build()
                try {
                    val api = HitomiClient(client) { Headers.headersOf("Referer", "https://hitomi.la/") }
                    val query = "${case.namespace}:n"
                    val token = requireNotNull(HitomiSearchQuery.activeToken(query))
                    val suggestion = api.searchSuggestions(token.text).single()
                    suggestion.value shouldBe "${case.namespace}:neutral_name/a?#%日本"
                    suggestion.count shouldBe 31
                    val replacement = requireNotNull(HitomiSearchQuery.replaceAt(query, token, suggestion.value))
                    replacement.query shouldBe "${case.namespace}:neutral_name/a?#%日本 "
                    replacement.caret shouldBe replacement.query.length
                    api.search(replacement.query, "all", 1) shouldBe (listOf(9L, 7L, 5L) to false)
                    requests shouldBe 2
                } finally {
                    client.dispatcher.executorService.shutdownNow()
                    client.connectionPool.evictAll()
                }
            }
        }

    @Test
    fun `every editor whitespace separator preserves query intersection and exclusions`() = runBlocking<Unit> {
        val requests = mutableListOf<List<String>>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request.url.pathSegments
            val data = when (request.url.pathSegments) {
                listOf("type", "manga-all.nozomi") -> ids(9, 7, 5)
                listOf("artist", "neutral name-all.nozomi") -> ids(7, 5)
                listOf("tag", "exclude-all.nozomi") -> ids(5)
                else -> error("Unexpected neutral filter path: ${request.url.encodedPath}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(data.toResponseBody()).build()
        }.build()
        try {
            val api = HitomiClient(client) { Headers.headersOf() }
            val separators = listOf(
                '\u3000', '\u00A0', '\u2007', '\u202F', ' ', '\t', '\n', '\r',
                '\u000B', '\u000C', '\u001C', '\u001D', '\u001E', '\u001F',
            )
            for (separator in separators) {
                separator.isWhitespace() shouldBe true
                requests.clear()
                val query = "type:manga${separator}artist:neutral_name$separator-tag:exclude"
                api.search(query, "all", 1) shouldBe (listOf(7L) to false)
                requests shouldBe listOf(
                    listOf("type", "manga-all.nozomi"),
                    listOf("artist", "neutral name-all.nozomi"),
                    listOf("tag", "exclude-all.nozomi"),
                )
            }
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `missing tag index is an empty search rather than a network failure`() = runBlocking<Unit> {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(404).message("Not Found")
                .body("".toResponseBody()).build()
        }.build()
        try {
            HitomiClient(client) { Headers.headersOf() }.search("tag:missing", "all", 1) shouldBe
                (emptyList<Long>() to false)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `intersection cannot resurrect a prior empty search`() = runBlocking<Unit> {
        val requests = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request.url.encodedPath
            val data = if (request.url.encodedPath == "/tag/empty-all.nozomi") byteArrayOf() else ids(7, 9)
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(data.toResponseBody()).build()
        }.build()
        try {
            val api = HitomiClient(client) { Headers.headersOf("Referer", "https://hitomi.la/") }
            api.search("tag:empty tag:populated", "all", 1) shouldBe (emptyList<Long>() to false)
            requests shouldBe listOf("/tag/empty-all.nozomi")
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `negative tags preserve positive result order`() = runBlocking<Unit> {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val data = when (request.url.encodedPath) {
                "/tag/first-all.nozomi" -> ids(9, 7, 5)
                "/tag/exclude-all.nozomi" -> ids(7)
                else -> error("Unexpected request: ${request.url}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(data.toResponseBody()).build()
        }.build()
        try {
            HitomiClient(client) { Headers.headersOf() }.search("tag:first -tag:exclude", "all", 1) shouldBe
                (listOf(9L, 5L) to false)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `single tag search reads only the prefix needed for distinct pages`() = runBlocking<Unit> {
        val rows = IntArray(100_000) { 100_000 - it / 2 }
        rows[0] = -1 // Unsigned gallery ID.
        rows[1] = -1
        val bytes = ids(*rows)
        val reads = AtomicInteger()
        val closes = AtomicInteger()
        var knownLength = true
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
            val path = request.url.encodedPath
            if (path == "/artist/n.json") {
                return@addInterceptor response.body("""[["neutral",50000,"artist"]]""".toResponseBody()).build()
            }
            if (path.startsWith("/galleries/")) {
                val id = path.substringAfterLast('/').removeSuffix(".js").toLong()
                return@addInterceptor response
                    .body("""galleryinfo = {"id":$id,"title":"Fixture","files":[]}""".toResponseBody()).build()
            }
            path shouldBe "/artist/neutral-all.nozomi"
            val body = countingIndex(bytes, knownLength, reads, closes)
            response.body(body).build()
        }.build()
        try {
            val source = fixtureSource(client)
            val prefix = "artist:n"
            val suggestion = source.getSearchSuggestions(prefix).single()
            val query = HitomiSearchQuery.replace(prefix, HitomiSearchQuery.activeToken(prefix)!!, suggestion.value)
            query shouldBe "artist:neutral "
            val expected = rows.map { it.toLong() and 0xffff_ffffL }.distinct()
            for (page in 1..2) {
                knownLength = page == 1
                reads.set(0)
                closes.set(0)
                val result = source.getSearchManga(page, query, source.getFilterList())
                result.mangas.map { HitomiSource.galleryId(it.url) } shouldBe expected.drop((page - 1) * 25).take(25)
                result.hasNextPage shouldBe true
                closes.get() shouldBe 1
                assertTrue(
                    reads.get() in 1..16384,
                    "Page $page read ${reads.get()} of ${bytes.size} source bytes",
                )
            }
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `compound search stops reading a filter when every candidate has been accounted for`() = runBlocking<Unit> {
        val primary = intArrayOf(-1, -1) + (32 downTo 1).toList().toIntArray()
        val broad = IntArray(100_000) { 200_000 + it }
        primary.reversedArray().copyInto(broad)
        val excluded = IntArray(100_000) { 300_000 + it }
        excluded[0] = -1
        excluded[excluded.lastIndex] = 7 // A late exclusion must still affect page boundaries.
        val includeReads = AtomicInteger()
        val excludeReads = AtomicInteger()
        val closes = AtomicInteger()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            val body = when (path) {
                "/artist/neutral-all.nozomi" -> ids(*primary).toResponseBody()
                "/index-japanese.nozomi" -> countingIndex(ids(*broad), true, includeReads, closes)
                "/tag/partial-all.nozomi" -> countingIndex(ids(*excluded), false, excludeReads, closes)
                else -> {
                    require(path.startsWith("/galleries/"))
                    val id = path.substringAfterLast('/').removeSuffix(".js").toLong()
                    """galleryinfo = {"id":$id,"title":"Fixture","files":[]}""".toResponseBody()
                }
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
                .code(200).message("OK").body(body).build()
        }.build()
        try {
            val source = fixtureSource(client)
            val query = "artist:neutral language:japanese -tag:partial"
            val expected = (32L downTo 1L).filter { it != 7L }
            for (page in 1..2) {
                includeReads.set(0)
                excludeReads.set(0)
                val result = source.getSearchManga(page, query, source.getFilterList())
                result.mangas.map { HitomiSource.galleryId(it.url) } shouldBe expected.drop((page - 1) * 25).take(25)
                result.hasNextPage shouldBe (page == 1)
                closes.get() shouldBe 2 * page
                excludeReads.get() shouldBe excluded.size * 4
                assertTrue(includeReads.get() in 1..16384, "Inclusion read ${includeReads.get()} bytes")
            }
            includeReads.set(0)
            val none = source.getSearchManga(1, "artist:neutral -language:japanese", source.getFilterList())
            none.mangas.isEmpty() shouldBe true
            none.hasNextPage shouldBe false
            closes.get() shouldBe 5
            assertTrue(includeReads.get() in 1..16384, "Exclusion read ${includeReads.get()} bytes")
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `exclusion only search preserves catalog order and distinguishes missing tags from catalog failures`() =
        runBlocking<Unit> {
            var catalogCode = 200
            var filterCode = 200
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                val (code, bytes) = when (request.url.encodedPath) {
                    "/index-all.nozomi" -> catalogCode to ids(-1, 13, 8, -1, 5)
                    "/tag/optional-all.nozomi" -> filterCode to ids(13, 13)
                    else -> error("Unexpected index")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
                    .body(bytes.toResponseBody()).build()
            }.build()
            try {
                val api = HitomiClient(client) { Headers.headersOf() }
                val query = "-tag:optional"
                api.search(query, "all", 1) shouldBe (listOf(4294967295L, 8L, 5L) to false)
                filterCode = 404
                api.search(query, "all", 1) shouldBe (listOf(4294967295L, 13L, 8L, 5L) to false)
                filterCode = 503
                shouldThrow<IOException> { api.search(query, "all", 1) }
                filterCode = 200
                catalogCode = 404
                shouldThrow<IOException> { api.search(query, "all", 1) }
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }

    @Test
    fun `single tag pagination looks past trailing duplicates and handles empty missing and malformed indexes`() =
        runBlocking<Unit> {
            var body = ids(*IntArray(51) { 25 - minOf(it / 2, 24) })
            var code = 200
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1)
                    .code(code).message("fixture").body(body.toResponseBody()).build()
            }.build()
            try {
                val api = HitomiClient(client) { Headers.headersOf() }
                api.search("type:manga", "all", 1) shouldBe ((25L downTo 1L).toList() to false)
                api.search("type:manga", "all", 2) shouldBe (emptyList<Long>() to false)
                api.search("type:manga", "all", Int.MAX_VALUE) shouldBe (emptyList<Long>() to false)
                body += ids(900, 900, 800)
                api.search("type:manga", "all", 1) shouldBe ((25L downTo 1L).toList() to true)
                api.search("type:manga", "all", 2) shouldBe (listOf(900L, 800L) to false)
                body = byteArrayOf()
                api.search("type:manga", "all", 1) shouldBe (emptyList<Long>() to false)
                body = byteArrayOf(1, 2, 3)
                shouldThrow<IllegalArgumentException> { api.search("type:manga", "all", 1) }
                code = 404
                api.search("type:manga", "all", 1) shouldBe (emptyList<Long>() to false)
                code = 503
                shouldThrow<IOException> { api.search("type:manga", "all", 1) }
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }

    @Test
    fun `listing ranges paginate full partial and exhausted pages`() = runBlocking<Unit> {
        val allIds = ids(*IntArray(27) { it + 1 })
        val requestedRanges = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            request.url.encodedPath shouldBe "/index-japanese.nozomi"
            val range = requireNotNull(request.header("Range"))
            requestedRanges += range
            val match = requireNotNull(Regex("bytes=(\\d+)-(\\d+)").matchEntire(range))
            val first = match.groupValues[1].toInt()
            val requestedLast = match.groupValues[2].toInt()
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1)
            if (first >= allIds.size) {
                response.code(416).message("Range Not Satisfiable")
                    .header("Content-Range", "bytes */${allIds.size}")
                    .body(byteArrayOf().toResponseBody()).build()
            } else {
                val last = minOf(requestedLast, allIds.lastIndex)
                response.code(206).message("Partial Content")
                    .header("Content-Range", "bytes $first-$last/${allIds.size}")
                    .body(allIds.copyOfRange(first, last + 1).toResponseBody()).build()
            }
        }.build()
        try {
            val api = HitomiClient(client) { Headers.headersOf() }
            api.page("index-japanese.nozomi", 1) shouldBe ((1L..25L).toList() to true)
            api.page("index-japanese.nozomi", 2) shouldBe (listOf(26L, 27L) to false)
            api.page("index-japanese.nozomi", 3) shouldBe (emptyList<Long>() to false)
            requestedRanges shouldBe listOf("bytes=0-99", "bytes=100-199", "bytes=200-299")
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `public listings use the index length to finish on an exact page boundary`() = runBlocking<Unit> {
        val listingRequests = mutableListOf<Pair<String, String?>>()
        val catalog = ids(*IntArray(50) { it + 1 })
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val path = request.url.encodedPath
            val response = Response.Builder().request(request).protocol(Protocol.HTTP_1_1).message("fixture")
            if (path.startsWith("/galleries/")) {
                val id = path.substringAfterLast('/').removeSuffix(".js").toLong()
                response.code(200).body("""galleryinfo = {"id":$id,"title":"Fixture","files":[]}""".toResponseBody())
            } else {
                listingRequests += path to request.header("Range")
                if (path == "/index-all.nozomi") {
                    response.code(200).body(catalog.toResponseBody())
                } else {
                    val total = if (path == "/popular/week-all.nozomi") "200" else "*"
                    response.code(206).header("Content-Range", "bytes 100-199/$total")
                        .body(catalog.copyOfRange(100, 200).toResponseBody())
                }
            }
            response.build()
        }.build()
        try {
            val source = fixtureSource(client)
            val filters = source.getFilterList()
            val language = filters.filterIsInstance<Filter.Select<*>>().single()
            language.state = language.values.indexOf("Korean")
            val pages = listOf(
                source.getPopularManga(2),
                source.getLatestUpdates(2),
                source.getSearchManga(2, "", filters),
            )
            for (page in pages) page.mangas.map { it.url } shouldBe (26..50).map { "/g/$it" }
            listingRequests shouldBe listOf("/popular/week-all.nozomi", "/index-all.nozomi", "/index-korean.nozomi")
                .map { it to "bytes=100-199" }
            pages.map { it.hasNextPage } shouldBe listOf(false, false, true)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `search exclusions are applied before pagination across a page boundary`() = runBlocking<Unit> {
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val data = when (request.url.encodedPath) {
                "/tag/all-all.nozomi" -> ids(*IntArray(32) { 32 - it })
                "/tag/excluded-all.nozomi" -> ids(32, 8, 7)
                else -> error("Unexpected request: ${request.url}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(data.toResponseBody()).build()
        }.build()
        try {
            val api = HitomiClient(client) { Headers.headersOf() }
            val query = "tag:all -tag:excluded"
            // The first 25 results include 6 and 5, pulled forward after boundary exclusions.
            api.search(query, "all", 1) shouldBe (((31L downTo 9L).toList() + listOf(6L, 5L)) to true)
            api.search(query, "all", 2) shouldBe (listOf(4L, 3L, 2L, 1L) to false)
            api.search(query, "all", 3) shouldBe (emptyList<Long>() to false)
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `negative language does not remove the selected language filter`() = runBlocking<Unit> {
        val requests = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            requests += request.url.encodedPath
            val data = when (request.url.encodedPath) {
                "/type/manga-all.nozomi" -> ids(9, 7, 5)
                "/index-japanese.nozomi" -> ids(7, 5)
                "/index-english.nozomi" -> ids(9)
                else -> error("Unexpected request: ${request.url}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(data.toResponseBody()).build()
        }.build()
        try {
            HitomiClient(client) { Headers.headersOf() }.search("type:manga -language:english", "japanese", 1) shouldBe
                (listOf(7L, 5L) to false)
            requests shouldBe listOf("/type/manga-all.nozomi", "/index-japanese.nozomi", "/index-english.nozomi")
            requests.clear()
            // An explicitly included language still overrides the selected dropdown language.
            HitomiClient(client) { Headers.headersOf() }.search("type:manga language:english", "japanese", 1) shouldBe
                (listOf(9L) to false)
            requests shouldBe listOf("/type/manga-all.nozomi", "/index-english.nozomi")
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `cancelling metadata after headers cancels stalled body and closes it`() =
        verifyStalledBodyCancellation { it.gallery(7) }

    @Test
    fun `cancelling single tag search while reading the index closes the response`() =
        verifyStalledBodyCancellation { it.search("artist:neutral", "all", 1) }

    private fun verifyStalledBodyCancellation(operation: suspend (HitomiClient) -> Unit) = runBlocking<Unit> {
        val reading = CountDownLatch(1)
        val closed = CountDownLatch(1)
        val cancellationObserved = AtomicBoolean(false)
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val body = object : ResponseBody() {
                private val source = object : Source {
                    override fun read(sink: Buffer, byteCount: Long): Long {
                        reading.countDown()
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
                        while (!chain.call().isCanceled() && System.nanoTime() < deadline) Thread.sleep(5)
                        cancellationObserved.set(chain.call().isCanceled())
                        throw IOException("Fixture body stopped")
                    }

                    override fun timeout() = Timeout.NONE
                    override fun close() {
                        closed.countDown()
                    }
                }.buffer()

                override fun contentType(): MediaType? = null
                override fun contentLength() = -1L
                override fun source(): BufferedSource = source
            }
            Response.Builder().request(chain.request()).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body(body).build()
        }.build()
        val task = async(Dispatchers.Default) { operation(HitomiClient(client) { Headers.headersOf() }) }
        try {
            reading.await(2, TimeUnit.SECONDS) shouldBe true
            task.cancelAndJoin()
            closed.await(1, TimeUnit.SECONDS) shouldBe true
            cancellationObserved.get() shouldBe true
            task.isCancelled shouldBe true
        } finally {
            task.cancelAndJoin()
            client.dispatcher.executorService.shutdownNow()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `routing and index version bypass disk cache with no-cache header`() = runBlocking<Unit> {
        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        val cacheDir = Files.createTempDirectory("hitomi-client-cache").toFile()
        val observedCacheControl = Collections.synchronizedList(mutableListOf<Pair<String, String?>>())
        val ggHits = AtomicInteger()
        val versionHits = AtomicInteger()
        val index = buildBTreeIndex(mapOf("alpha" to intArrayOf(42)))
        try {
            ServerSocket(0, 8, loopback).use { server ->
                val serverDone = CountDownLatch(1)
                val serverFailure = AtomicReference<Throwable?>()
                val serverThread = thread(isDaemon = true) {
                    try {
                        // 2x /gg.js + (v1 -> 404 index -> v2 -> 200 index -> 200 data) = 7 requests
                        repeat(7) {
                            server.accept().use { socket ->
                                socket.soTimeout = 3_000
                                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                                val requestLine = checkNotNull(reader.readLine())
                                val target = requestLine.split(' ')[1]
                                val headers = mutableMapOf<String, String>()
                                while (true) {
                                    val line = reader.readLine() ?: break
                                    if (line.isEmpty()) break
                                    val colon = line.indexOf(':')
                                    if (colon > 0) {
                                        headers[line.substring(0, colon).trim().lowercase()] =
                                            line.substring(colon + 1).trim()
                                    }
                                }
                                observedCacheControl += target to headers["cache-control"]
                                val (status, body) = when (target) {
                                    "/gg.js" -> {
                                        val hit = ggHits.incrementAndGet()
                                        "200 OK" to "var o = 0; b: 'route$hit/'".toByteArray(Charsets.UTF_8)
                                    }
                                    "/galleriesindex/version?_=0" -> {
                                        val hit = versionHits.incrementAndGet()
                                        "200 OK" to (100 + hit).toString().toByteArray(Charsets.UTF_8)
                                    }
                                    "/galleriesindex/galleries.101.index" -> "404 Not Found" to byteArrayOf()
                                    "/galleriesindex/galleries.102.index" -> "200 OK" to index.first
                                    "/galleriesindex/galleries.102.data" -> "200 OK" to index.second
                                    else -> error("Unexpected fixture request: $target")
                                }
                                val responseHead = buildString {
                                    append("HTTP/1.1 ").append(status).append("\r\n")
                                    append("Cache-Control: max-age=3600\r\n")
                                    append("Content-Length: ").append(body.size).append("\r\n")
                                    append("Connection: close\r\n\r\n")
                                }
                                socket.getOutputStream().apply {
                                    write(responseHead.toByteArray(Charsets.US_ASCII))
                                    write(body)
                                    flush()
                                }
                            }
                        }
                    } catch (error: Throwable) {
                        serverFailure.set(error)
                    } finally {
                        serverDone.countDown()
                    }
                }
                val cache = Cache(cacheDir, 1024L * 1024L)
                val client = OkHttpClient.Builder()
                    .cache(cache)
                    .addInterceptor { chain ->
                        val req = chain.request()
                        val localUrl = req.url.newBuilder()
                            .scheme("http")
                            .host("127.0.0.1")
                            .port(server.localPort)
                            .build()
                        chain.proceed(req.newBuilder().url(localUrl).build())
                    }
                    .build()
                try {
                    val api = HitomiClient(client) { Headers.headersOf("Referer", "https://hitomi.la/") }
                    api.routing().path shouldBe "route1"
                    api.routing().path shouldBe "route2"
                    api.search("alpha", "all", 1) shouldBe (listOf(42L) to false)
                } finally {
                    client.dispatcher.executorService.shutdown()
                    client.connectionPool.evictAll()
                    cache.close()
                }
                serverDone.await(5, TimeUnit.SECONDS) shouldBe true
                serverThread.join(1_000)
                serverFailure.get()?.let { throw AssertionError("Fixture HTTP server failed", it) }

                ggHits.get() shouldBe 2
                versionHits.get() shouldBe 2
                observedCacheControl.filter { it.first == "/gg.js" || it.first == "/galleriesindex/version?_=0" }
                    .forEach { (_, cc) -> cc shouldBe "no-cache" }
            }
        } finally {
            cacheDir.deleteRecursively()
        }
    }

    @Test
    fun `index or data 404 invalidates saved version and retries once`() = runBlocking<Unit> {
        val index = buildBTreeIndex(mapOf("alpha" to intArrayOf(11, 22), "beta" to intArrayOf(33)))
        var version = 200
        val versionRequests = AtomicInteger()
        val paths = mutableListOf<String>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            paths += request.url.encodedPath
            val (code, body) = when (request.url.encodedPath) {
                "/galleriesindex/version" -> {
                    request.header("Cache-Control") shouldBe "no-cache"
                    versionRequests.incrementAndGet()
                    200 to (++version).toString().toByteArray(Charsets.UTF_8)
                }
                "/galleriesindex/galleries.201.index" -> 404 to byteArrayOf()
                "/galleriesindex/galleries.202.index" -> 200 to index.first
                "/galleriesindex/galleries.202.data" -> 200 to index.second
                else -> error("Unexpected path: ${request.url.encodedPath}")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
                .body(body.toResponseBody()).build()
        }.build()
        try {
            val api = HitomiClient(client) { Headers.headersOf() }
            // Version 201 returns 404 on .index -> invalidates 201 -> retries once with 202 and succeeds.
            api.search("alpha", "all", 1) shouldBe (listOf(11L, 22L) to false)
            versionRequests.get() shouldBe 2
            paths shouldBe listOf(
                "/galleriesindex/version",
                "/galleriesindex/galleries.201.index",
                "/galleriesindex/version",
                "/galleriesindex/galleries.202.index",
                "/galleriesindex/galleries.202.data",
            )

            // Cached version 202 is reused for subsequent searches while valid.
            api.search("beta", "all", 1) shouldBe (listOf(33L) to false)
            versionRequests.get() shouldBe 2
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }

        // Data 404 on v1 -> invalidates v1 -> v2 succeeds; persistent 404 fails after single retry.
        var dataVersion = 300
        val dataVersionRequests = AtomicInteger()
        val dataClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val (code, body) = when (request.url.encodedPath) {
                "/galleriesindex/version" -> {
                    dataVersionRequests.incrementAndGet()
                    200 to (++dataVersion).toString().toByteArray(Charsets.UTF_8)
                }
                "/galleriesindex/galleries.301.index" -> 200 to index.first
                "/galleriesindex/galleries.301.data" -> 404 to byteArrayOf()
                "/galleriesindex/galleries.302.index" -> 200 to index.first
                "/galleriesindex/galleries.302.data" -> 200 to index.second
                else -> 404 to byteArrayOf()
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
                .body(body.toResponseBody()).build()
        }.build()
        try {
            val api = HitomiClient(dataClient) { Headers.headersOf() }
            api.search("alpha", "all", 1) shouldBe (listOf(11L, 22L) to false)
            dataVersionRequests.get() shouldBe 2
        } finally {
            dataClient.dispatcher.executorService.shutdown()
            dataClient.connectionPool.evictAll()
        }

        val failingVersionRequests = AtomicInteger()
        var failingVersion = 400
        val failingClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val (code, body) = when (request.url.encodedPath) {
                "/galleriesindex/version" -> {
                    failingVersionRequests.incrementAndGet()
                    200 to (++failingVersion).toString().toByteArray(Charsets.UTF_8)
                }
                else -> 404 to byteArrayOf()
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
                .body(body.toResponseBody()).build()
        }.build()
        try {
            val api = HitomiClient(failingClient) { Headers.headersOf() }
            shouldThrow<IOException> { api.search("alpha", "all", 1) }
            failingVersionRequests.get() shouldBe 2
        } finally {
            failingClient.dispatcher.executorService.shutdown()
            failingClient.connectionPool.evictAll()
        }
    }

    @Test
    fun `colon terms outside supported namespaces or with empty value fall back to galleriesindex`() =
        runBlocking<Unit> {
            val index = buildBTreeIndex(
                mapOf(
                    "re:zero" to intArrayOf(101, 102),
                    "fate:zero" to intArrayOf(201),
                    "fate:" to intArrayOf(301),
                    "tag:" to intArrayOf(401),
                    "language:" to intArrayOf(501, 502),
                    "language:  " to intArrayOf(501, 502),
                ),
            )
            val requests = mutableListOf<String>()
            val client = OkHttpClient.Builder().addInterceptor { chain ->
                val request = chain.request()
                requests += request.url.encodedPath
                val body = when (request.url.encodedPath) {
                    "/galleriesindex/version" -> "500".toByteArray(Charsets.UTF_8)
                    "/galleriesindex/galleries.500.index" -> index.first
                    "/galleriesindex/galleries.500.data" -> index.second
                    "/index-korean.nozomi" -> ids(502)
                    "/galleries/502.js" -> """galleryinfo = {"id":502,"title":"Fixture","files":[]}""".toByteArray()
                    else -> error("Unexpected request: ${request.url.encodedPath}")
                }
                Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                    .body(body.toResponseBody()).build()
            }.build()
            try {
                val api = HitomiClient(client) { Headers.headersOf() }
                api.search("Re:Zero", "all", 1) shouldBe (listOf(101L, 102L) to false)
                api.search("Fate:Zero", "all", 1) shouldBe (listOf(201L) to false)
                api.search("fate:", "all", 1) shouldBe (listOf(301L) to false)
                api.search("tag:", "all", 1) shouldBe (listOf(401L) to false)
                requests.any { it.endsWith(".nozomi") } shouldBe false
                val source = fixtureSource(client)
                val filters = source.getFilterList()
                val language = filters.filterIsInstance<Filter.Select<*>>().single()
                language.state = language.values.indexOf("Korean")
                for (query in listOf("language:", "LANGUAGE:__")) {
                    requests.clear()
                    val page = source.getSearchManga(1, query, filters)
                    page.mangas.map { it.url } shouldBe listOf("/g/502")
                    page.hasNextPage shouldBe false
                    requests.takeLast(2) shouldBe listOf("/index-korean.nozomi", "/galleries/502.js")
                }
            } finally {
                client.dispatcher.executorService.shutdown()
                client.connectionPool.evictAll()
            }
        }

    private fun fixtureSource(client: OkHttpClient): HitomiSource {
        val network = mockk<NetworkHelper>()
        every { network.client } returns client
        every { network.defaultUserAgentProvider() } returns "fixture"
        val source = spyk(HitomiSource(network))
        every { source.dpiBypassEnabled } returns false
        return source
    }

    private fun buildBTreeIndex(entries: Map<String, IntArray>): Pair<ByteArray, ByteArray> {
        val digest = MessageDigest.getInstance("SHA-256")
        val sorted = entries.entries
            .map { (term, galleryIds) ->
                digest.digest(term.toByteArray()).copyOf(4) to galleryIds
            }
            .sortedWith { left, right -> HitomiProtocol.compareKey(left.first, right.first) }

        val dataChunks = mutableListOf<ByteArray>()
        val values = mutableListOf<Pair<Long, Int>>()
        var offset = 0L
        for ((_, galleryIds) in sorted) {
            val chunk = ByteBuffer.allocate(4 + galleryIds.size * 4).order(ByteOrder.BIG_ENDIAN).apply {
                putInt(galleryIds.size)
                galleryIds.forEach(::putInt)
            }.array()
            values += offset to chunk.size
            offset += chunk.size
            dataChunks += chunk
        }
        val dataBytes = ByteArray(offset.toInt()).also { out ->
            var cursor = 0
            for (chunk in dataChunks) {
                chunk.copyInto(out, cursor)
                cursor += chunk.size
            }
        }
        val nodeSize = 4 + sorted.size * 8 + 4 + sorted.size * 12 + 17 * 8
        val nodeBytes = ByteBuffer.allocate(nodeSize).order(ByteOrder.BIG_ENDIAN).apply {
            putInt(sorted.size)
            for ((key, _) in sorted) {
                putInt(key.size)
                put(key)
            }
            putInt(sorted.size)
            for ((entryOffset, entryLength) in values) {
                putLong(entryOffset)
                putInt(entryLength)
            }
            repeat(17) { putLong(0L) }
        }.array()
        return nodeBytes to dataBytes
    }

    private fun countingIndex(
        bytes: ByteArray,
        knownLength: Boolean,
        reads: AtomicInteger,
        closes: AtomicInteger,
    ): ResponseBody {
        val input = object : ForwardingSource(Buffer().write(bytes)) {
            override fun read(sink: Buffer, byteCount: Long): Long =
                super.read(sink, byteCount).also { if (it > 0) reads.addAndGet(it.toInt()) }

            override fun close() {
                closes.incrementAndGet()
                super.close()
            }
        }
        return object : ResponseBody() {
            private val buffered = input.buffer()
            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = if (knownLength) bytes.size.toLong() else -1L
            override fun source(): BufferedSource = buffered
        }
    }

    private fun ids(vararg values: Int): ByteArray = ByteBuffer.allocate(values.size * 4).apply {
        values.forEach(::putInt)
    }.array()
}
