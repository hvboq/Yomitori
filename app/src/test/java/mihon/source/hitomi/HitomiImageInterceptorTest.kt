package mihon.source.hitomi

import eu.kanade.tachiyomi.network.ProgressListener
import eu.kanade.tachiyomi.network.newCachelessCallWithProgress
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.ServerSocket
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

class HitomiImageInterceptorTest {
    @Test
    fun `stale CDN path refreshes once and preserves image hash and range`() {
        val requests = mutableListOf<Request>()
        client { request ->
            requests.add(request)
            if (request.isRouting()) 200 to "var o = 0; b: 'new/'" else 404 to ""
        }.useClient { client ->
            val request = Request.Builder().url("https://a1.gold-usergeneratedcontent.net/old/3243/000abc.avif")
                .header("Referer", "https://hitomi.la/").header("Range", "bytes=100-").build()
            client.newCall(request).execute().use { it.code shouldBe 404 }
            requests.size shouldBe 3 // A second 404 must not loop.
            requests[1].header("Range") shouldBe null
            requests[2].url.toString() shouldBe "https://a1.gold-usergeneratedcontent.net/new/3243/000abc.avif"
            requests[2].header("Range") shouldBe "bytes=100-"
            requests[2].header("Referer") shouldBe "https://hitomi.la/"
        }
    }

    @Test
    fun `persisted atn thumbnails are routed before sending and reuse current routing`() {
        val requests = mutableListOf<Request>()
        client { request ->
            requests.add(request)
            200 to if (request.isRouting()) CURRENT_ROUTE else "image"
        }.useClient { client ->
            client.fetch(OLD_THUMB)
            client.fetch("https://btn.gold-usergeneratedcontent.net/avifbigtn/6/7e/0007e6.avif")
            requests.map { it.url.host } shouldBe listOf(
                "ltn.gold-usergeneratedcontent.net",
                "btn.gold-usergeneratedcontent.net",
                "atn.gold-usergeneratedcontent.net",
            )
            requests[1].url.encodedPath shouldBe "/avifbigtn/0/05/000050.avif"
            requests[2].url.encodedPath shouldBe "/avifbigtn/6/7e/0007e6.avif"
        }
    }

    @Test
    fun `thumbnail forbidden response refreshes once and retains image request headers`() {
        val requests = mutableListOf<Request>()
        var lookups = 0
        client { request ->
            requests.add(request)
            if (request.isRouting()) {
                lookups++
                200 to if (lookups == 1) CURRENT_ROUTE else "var o = 0; b: 'next/'"
            } else {
                403 to ""
            }
        }.useClient { client ->
            val request = Request.Builder().url(OLD_THUMB).header("Range", "bytes=10-")
                .header("Referer", "https://hitomi.la/").header("If-None-Match", "image-etag").build()
            client.newCall(request).execute().use { it.code shouldBe 403 }
            requests.map { it.url.host } shouldBe listOf(
                "ltn.gold-usergeneratedcontent.net",
                "btn.gold-usergeneratedcontent.net",
                "ltn.gold-usergeneratedcontent.net",
                "atn.gold-usergeneratedcontent.net",
            )
            requests.filter { it.isRouting() }.forEach {
                it.header("Range") shouldBe null
                it.header("If-None-Match") shouldBe null
                it.header("Referer") shouldBe "https://hitomi.la/"
            }
            requests.last().header("Range") shouldBe "bytes=10-"
            requests.last().header("If-None-Match") shouldBe "image-etag"
        }
    }

    @Test
    fun `webp stale w host and previously generated a host recover to w host`() {
        for (oldHost in listOf("w1", "a1")) {
            val requests = mutableListOf<Request>()
            client { request ->
                requests.add(request)
                if (request.isRouting()) 200 to CURRENT_ROUTE else 404 to ""
            }.useClient { client ->
                client.fetch("https://$oldHost.gold-usergeneratedcontent.net/old/5/000050.webp", expectedCode = 404)
                requests.size shouldBe 3
                requests.last().url.toString() shouldBe
                    "https://w2.gold-usergeneratedcontent.net/1792656001/5/000050.webp"
            }
        }
    }

    @Test
    fun `unrelated hosts unsafe paths and mismatched hash directories are not retried`() {
        val urls = listOf(
            "https://a1.gold-usergeneratedcontent.net.example.org/old/5/000050.avif",
            "https://other.gold-usergeneratedcontent.net/old/5/000050.avif",
            "https://a3.gold-usergeneratedcontent.net/old/5/000050.avif",
            "http://a1.gold-usergeneratedcontent.net/old/5/000050.avif",
            "https://a1.gold-usergeneratedcontent.net:444/old/5/000050.avif",
            "https://a1.gold-usergeneratedcontent.net/old/6/000050.avif",
            "https://atn.gold-usergeneratedcontent.net/avifbigtn/1/05/000050.avif",
            "https://atn.gold-usergeneratedcontent.net/avifbigtn/0/05/000050.html",
            "https://atn.gold-usergeneratedcontent.net/other/0/05/000050.avif",
            "$OLD_THUMB?redirect=other",
        )
        val requests = mutableListOf<Request>()
        client { request ->
            requests.add(request)
            404 to ""
        }.useClient { client ->
            urls.forEach { client.fetch(it, expectedCode = 404) }
            requests.map { it.url.toString() } shouldBe urls
        }
    }

    @Test
    fun `thumbnail routing expires and failed lookup can be retried`() {
        var now = 0L
        var lookups = 0
        client(HitomiImageInterceptor { now }) { request ->
            if (request.isRouting()) {
                lookups++
                if (lookups == 1) 503 to "" else 200 to CURRENT_ROUTE
            } else {
                200 to "image"
            }
        }.useClient { client ->
            shouldThrow<IOException> { client.fetch(OLD_THUMB) }
            client.fetch(OLD_THUMB)
            client.fetch(OLD_THUMB)
            lookups shouldBe 2
            now = TimeUnit.SECONDS.toNanos(60)
            client.fetch(OLD_THUMB)
            lookups shouldBe 3
        }
    }

    @Test
    fun `oversized routing response fails before any image request`() {
        val requests = mutableListOf<Request>()
        client { request ->
            requests.add(request)
            200 to "x".repeat(1_000_001)
        }.useClient { client ->
            shouldThrow<IOException> { client.fetch(OLD_THUMB) }
            requests.size shouldBe 1
            requests.single().isRouting() shouldBe true
        }
    }

    @Test
    fun `simultaneous thumbnails share one routing request without holding a network monitor`() {
        val lookupStarted = CountDownLatch(1)
        val releaseLookup = CountDownLatch(1)
        val callersStarted = CountDownLatch(4)
        val requests = Collections.synchronizedList(mutableListOf<Request>())
        val lookups = AtomicInteger()
        val executor = Executors.newFixedThreadPool(4)
        client { request ->
            requests.add(request)
            if (request.isRouting()) {
                lookups.incrementAndGet()
                lookupStarted.countDown()
                check(releaseLookup.await(5, TimeUnit.SECONDS))
                200 to CURRENT_ROUTE
            } else {
                200 to "image"
            }
        }.useClient { client ->
            try {
                val tasks = List(4) {
                    executor.submit {
                        callersStarted.countDown()
                        client.fetch(OLD_THUMB)
                    }
                }
                callersStarted.await(5, TimeUnit.SECONDS) shouldBe true
                lookupStarted.await(5, TimeUnit.SECONDS) shouldBe true
                releaseLookup.countDown()
                tasks.forEach { it.get(5, TimeUnit.SECONDS) }
                lookups.get() shouldBe 1
                requests.count { it.url.host == "btn.gold-usergeneratedcontent.net" } shouldBe 4
            } finally {
                releaseLookup.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun `cancelling routing owner does not fail other covers waiting for the same lookup`() {
        val lookupStarted = CountDownLatch(1)
        val followersStarted = CountDownLatch(2)
        val followerThreads = ConcurrentHashMap.newKeySet<Thread>()
        val lookups = AtomicInteger()
        val executor = Executors.newFixedThreadPool(3)
        val client = OkHttpClient.Builder().addInterceptor(HitomiImageInterceptor()).addInterceptor { chain ->
            val request = chain.request()
            if (request.isRouting() && lookups.incrementAndGet() == 1) {
                lookupStarted.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!chain.call().isCanceled() && System.nanoTime() < deadline) Thread.sleep(5)
                chain.call().isCanceled() shouldBe true
                throw IOException("Cancelled fixture lookup")
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body((if (request.isRouting()) CURRENT_ROUTE else "image").toResponseBody()).build()
        }.build()
        client.useClient {
            val ownerCall = client.newCall(Request.Builder().url(OLD_THUMB).build())
            try {
                val owner = executor.submit<Boolean> {
                    shouldThrow<IOException> { ownerCall.execute().close() }
                    true
                }
                lookupStarted.await(2, TimeUnit.SECONDS) shouldBe true
                val followers = List(2) {
                    executor.submit {
                        followerThreads.add(Thread.currentThread())
                        followersStarted.countDown()
                        client.fetch(OLD_THUMB)
                    }
                }
                followersStarted.await(2, TimeUnit.SECONDS) shouldBe true
                // Both live calls must have joined the first future before its owner is cancelled.
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                var joinedLookup = false
                while (System.nanoTime() < deadline) {
                    if (followerThreads.all { it.state == Thread.State.TIMED_WAITING }) {
                        joinedLookup = true
                        break
                    }
                    Thread.sleep(5)
                }
                joinedLookup shouldBe true
                lookups.get() shouldBe 1
                ownerCall.cancel()
                owner.get(2, TimeUnit.SECONDS) shouldBe true
                followers.forEach { it.get(2, TimeUnit.SECONDS) }
                lookups.get() shouldBe 2
            } finally {
                ownerCall.cancel()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun `resumed download hitting 404 refreshes gg js without range or premature progress completion`() {
        data class WireRequest(val path: String, val range: String?, val originalHost: String?)
        data class ProgressEvent(val bytesRead: Long, val contentLength: Long, val done: Boolean)

        val loopback = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
        for (existingSize in listOf(100L, 50_000L)) {
            val wireRequests = Collections.synchronizedList(mutableListOf<WireRequest>())
            val progressEvents = Collections.synchronizedList(mutableListOf<ProgressEvent>())
            val progressBeforeRetry = AtomicReference<List<ProgressEvent>>()
            ServerSocket(0, 8, loopback).use { server ->
                val serverDone = CountDownLatch(1)
                val serverFailure = AtomicReference<Throwable?>()
                val serverThread = thread(isDaemon = true) {
                    try {
                        repeat(3) {
                            server.accept().use { socket ->
                                socket.soTimeout = 3_000
                                val reader = BufferedReader(InputStreamReader(socket.getInputStream()))
                                val requestLine = checkNotNull(reader.readLine())
                                val path = requestLine.split(' ')[1]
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
                                wireRequests += WireRequest(path, headers["range"], headers["x-orig-host"])
                                val (status, body) = when (path) {
                                    "/old/3243/000abc.avif" -> "404 Not Found" to ""
                                    "/gg.js" -> "200 OK" to "var o = 0; b: 'new/'"
                                    "/new/3243/000abc.avif" -> {
                                        progressBeforeRetry.set(progressEvents.toList())
                                        "206 Partial Content" to "image-tail"
                                    }
                                    else -> error("Unexpected path: $path")
                                }
                                val bodyBytes = body.toByteArray(Charsets.UTF_8)
                                val response = buildString {
                                    append("HTTP/1.1 ").append(status).append("\r\n")
                                    append("Content-Length: ").append(bodyBytes.size).append("\r\n")
                                    append("Connection: close\r\n\r\n")
                                }
                                socket.getOutputStream().apply {
                                    write(response.toByteArray(Charsets.US_ASCII))
                                    write(bodyBytes)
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
                val client = OkHttpClient.Builder()
                    .addInterceptor(HitomiImageInterceptor())
                    .addInterceptor { chain ->
                        val req = chain.request()
                        val localUrl = req.url.newBuilder()
                            .scheme("http")
                            .host("127.0.0.1")
                            .port(server.localPort)
                            .build()
                        chain.proceed(
                            req.newBuilder()
                                .url(localUrl)
                                .header("X-Orig-Host", req.url.host)
                                .build(),
                        )
                    }
                    .build()
                client.useClient { httpClient ->
                    val listener = object : ProgressListener {
                        override fun update(bytesRead: Long, contentLength: Long, done: Boolean) {
                            progressEvents += ProgressEvent(bytesRead, contentLength, done)
                        }
                    }
                    val imageRequest = Request.Builder()
                        .url("https://a1.gold-usergeneratedcontent.net/old/3243/000abc.avif")
                        .header("Referer", "https://hitomi.la/")
                        .build()
                    httpClient.newCachelessCallWithProgress(imageRequest, listener, existingSize)
                        .execute()
                        .use { response ->
                            response.code shouldBe 206
                            response.body.string() shouldBe "image-tail"
                        }
                }
                serverDone.await(5, TimeUnit.SECONDS) shouldBe true
                serverThread.join(1_000)
                serverFailure.get()?.let { throw AssertionError("Fixture HTTP server failed", it) }

                wireRequests shouldBe listOf(
                    WireRequest("/old/3243/000abc.avif", "bytes=$existingSize-", "a1.gold-usergeneratedcontent.net"),
                    WireRequest("/gg.js", null, "ltn.gold-usergeneratedcontent.net"),
                    WireRequest("/new/3243/000abc.avif", "bytes=$existingSize-", "a1.gold-usergeneratedcontent.net"),
                )
                progressBeforeRetry.get() shouldBe emptyList()
                progressEvents.count { it.done } shouldBe 1
                progressEvents.last() shouldBe ProgressEvent(existingSize + 10L, existingSize + 10L, true)
            }
        }
    }

    @Test
    fun `partial 206 gg js response is rejected and leaves routing cache clean`() {
        val interceptor = HitomiImageInterceptor()
        var lookups = 0
        client(interceptor) { request ->
            if (request.isRouting()) {
                lookups++
                if (lookups == 1) 206 to CURRENT_ROUTE else 200 to CURRENT_ROUTE
            } else {
                200 to "image"
            }
        }.useClient { client ->
            shouldThrow<IOException> { client.fetch(OLD_THUMB) }
            interceptor.freshCachedRouting() shouldBe null
            client.fetch(OLD_THUMB)
            lookups shouldBe 2
            interceptor.freshCachedRouting()?.path shouldBe "1792656001"
        }
    }

    @Test
    fun `concurrent waiters survive multiple owner cancellations while cancelled callers do not retry`() {
        val owner1Started = CountDownLatch(1)
        val owner2Started = CountDownLatch(1)
        val secondOwnerCall = AtomicReference<Call>()
        val candidateThreads = ConcurrentHashMap<Call, Thread>()
        val candidatesStarted = CountDownLatch(2)
        val lookups = AtomicInteger()
        val executor = Executors.newFixedThreadPool(3)
        val client = OkHttpClient.Builder().addInterceptor(HitomiImageInterceptor()).addInterceptor { chain ->
            val request = chain.request()
            if (request.isRouting()) {
                when (lookups.incrementAndGet()) {
                    1 -> {
                        owner1Started.countDown()
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (!chain.call().isCanceled() && System.nanoTime() < deadline) Thread.sleep(5)
                        chain.call().isCanceled() shouldBe true
                        throw IOException("Owner 1 cancelled")
                    }
                    2 -> {
                        secondOwnerCall.set(chain.call())
                        owner2Started.countDown()
                        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                        while (!chain.call().isCanceled() && System.nanoTime() < deadline) Thread.sleep(5)
                        chain.call().isCanceled() shouldBe true
                        throw IOException("Owner 2 cancelled")
                    }
                }
            }
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("OK")
                .body((if (request.isRouting()) CURRENT_ROUTE else "image").toResponseBody()).build()
        }.build()
        client.useClient {
            val call1 = client.newCall(Request.Builder().url(OLD_THUMB).build())
            val call2 = client.newCall(Request.Builder().url(OLD_THUMB).build())
            val call3 = client.newCall(Request.Builder().url(OLD_THUMB).build())
            try {
                val task1 = executor.submit<Boolean> {
                    shouldThrow<IOException> { call1.execute().close() }
                    true
                }
                owner1Started.await(2, TimeUnit.SECONDS) shouldBe true
                val candidateTasks = listOf(call2, call3).associateWith { call ->
                    executor.submit<Boolean> {
                        candidateThreads[call] = Thread.currentThread()
                        candidatesStarted.countDown()
                        try {
                            call.execute().use { it.code == 200 }
                        } catch (_: IOException) {
                            false
                        }
                    }
                }
                candidatesStarted.await(2, TimeUnit.SECONDS) shouldBe true
                val joinDeadline1 = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                var joinedFirst = false
                while (System.nanoTime() < joinDeadline1) {
                    if (candidateThreads.values.all { it.state == Thread.State.TIMED_WAITING }) {
                        joinedFirst = true
                        break
                    }
                    Thread.sleep(5)
                }
                joinedFirst shouldBe true
                lookups.get() shouldBe 1

                call1.cancel()
                task1.get(2, TimeUnit.SECONDS) shouldBe true
                owner2Started.await(2, TimeUnit.SECONDS) shouldBe true

                val owner2 = requireNotNull(secondOwnerCall.get())
                val survivor = if (owner2 === call2) call3 else call2
                val survivorThread = requireNotNull(candidateThreads[survivor])
                val joinDeadline2 = System.nanoTime() + TimeUnit.SECONDS.toNanos(2)
                var joinedSecond = false
                while (System.nanoTime() < joinDeadline2) {
                    if (survivorThread.state == Thread.State.TIMED_WAITING) {
                        joinedSecond = true
                        break
                    }
                    Thread.sleep(5)
                }
                joinedSecond shouldBe true
                lookups.get() shouldBe 2

                owner2.cancel()
                candidateTasks.getValue(owner2).get(2, TimeUnit.SECONDS) shouldBe false
                candidateTasks.getValue(survivor).get(2, TimeUnit.SECONDS) shouldBe true
                lookups.get() shouldBe 3
            } finally {
                call1.cancel()
                call2.cancel()
                call3.cancel()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun `loading is cleared before completing routing future so immediate refresh fetches anew`() {
        val lookup1Started = CountDownLatch(1)
        val releaseLookup1 = CountDownLatch(1)
        val lookups = AtomicInteger()
        val executor = Executors.newFixedThreadPool(2)
        client { request ->
            if (request.isRouting()) {
                val count = lookups.incrementAndGet()
                if (count == 1) {
                    lookup1Started.countDown()
                    check(releaseLookup1.await(5, TimeUnit.SECONDS))
                    200 to CURRENT_ROUTE
                } else {
                    200 to "var o = 0; b: 'next/'"
                }
            } else if (request.url.host == "btn.gold-usergeneratedcontent.net") {
                403 to ""
            } else {
                200 to "image"
            }
        }.useClient { client ->
            try {
                val task1 = executor.submit { client.fetch(OLD_THUMB) }
                lookup1Started.await(2, TimeUnit.SECONDS) shouldBe true
                val task2 = executor.submit { client.fetch(OLD_THUMB) }
                Thread.sleep(30)
                releaseLookup1.countDown()
                task1.get(5, TimeUnit.SECONDS)
                task2.get(5, TimeUnit.SECONDS)
                lookups.get() shouldBe 2
            } finally {
                releaseLookup1.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun `late 403 reuses the route another page already refreshed`() {
        val interceptor = HitomiImageInterceptor()
        interceptor.updateCachedRouting(HitomiProtocol.routing("var o = 0; b: 'cached/'"))
        val slowPageStarted = CountDownLatch(1)
        val releaseSlowPage = CountDownLatch(1)
        val lookups = AtomicInteger()
        val executor = Executors.newSingleThreadExecutor()
        client(interceptor) { request ->
            when {
                request.isRouting() -> {
                    lookups.incrementAndGet()
                    200 to "var o = 0; b: 'new/'"
                }
                request.url.encodedPath == "/cached/5/000050.avif" -> {
                    slowPageStarted.countDown()
                    check(releaseSlowPage.await(5, TimeUnit.SECONDS))
                    403 to ""
                }
                request.url.encodedPath.startsWith("/new/") -> 200 to "image"
                else -> 403 to ""
            }
        }.useClient { client ->
            try {
                val slowPage = executor.submit {
                    client.fetch("https://a1.gold-usergeneratedcontent.net/old/5/000050.avif")
                }
                slowPageStarted.await(5, TimeUnit.SECONDS) shouldBe true
                client.fetch("https://a1.gold-usergeneratedcontent.net/old/5/001050.avif")
                releaseSlowPage.countDown()
                slowPage.get(5, TimeUnit.SECONDS)
                lookups.get() shouldBe 1
            } finally {
                releaseSlowPage.countDown()
                executor.shutdownNow()
            }
        }
    }

    @Test
    fun `stale page 403 recovery reuses refreshed routing across five consecutive stale pages`() {
        val interceptor = HitomiImageInterceptor()
        val lookups = AtomicInteger()
        val stalePages = List(5) { index ->
            "https://a1.gold-usergeneratedcontent.net/old/5/00${index}050.avif"
        }
        client(interceptor) { request ->
            when {
                request.isRouting() -> {
                    val count = lookups.incrementAndGet()
                    200 to if (count == 1) "var o = 0; b: 'new/'" else "var o = 0; b: 'newest/'"
                }
                request.url.encodedPath.startsWith("/old/") -> 403 to ""
                request.url.encodedPath == "/new/5/005050.avif" -> 403 to ""
                request.url.encodedPath.startsWith("/new/") || request.url.encodedPath.startsWith("/newest/") ->
                    200 to "image"
                else -> 404 to ""
            }
        }.useClient { client ->
            stalePages.forEach { client.fetch(it) }
            lookups.get() shouldBe 1
            interceptor.freshCachedRouting()?.path shouldBe "new"

            // If both stale and cached paths return 403, fall back to a forced gg.js refresh once.
            client.fetch("https://a1.gold-usergeneratedcontent.net/old/5/005050.avif")
            lookups.get() shouldBe 2
            interceptor.freshCachedRouting()?.path shouldBe "newest"
        }

        // Pre-populated shared routing recovers a stale 403 page without hitting gg.js at all.
        val sharedInterceptor = HitomiImageInterceptor()
        sharedInterceptor.updateCachedRouting(HitomiProtocol.routing("var o = 0; b: 'shared/'"))
        val sharedLookups = AtomicInteger()
        client(sharedInterceptor) { request ->
            when {
                request.isRouting() -> {
                    sharedLookups.incrementAndGet()
                    200 to "var o = 0; b: 'unused/'"
                }
                request.url.encodedPath.startsWith("/old/") -> 403 to ""
                request.url.encodedPath.startsWith("/shared/") -> 200 to "image"
                else -> 404 to ""
            }
        }.useClient { client ->
            client.fetch("https://a1.gold-usergeneratedcontent.net/old/5/000050.avif")
            sharedLookups.get() shouldBe 0
        }
    }

    @Test
    fun `verified HTTPS CDN requests without Referer add only Hitomi Referer and strip secrets on routing`() {
        val requests = mutableListOf<Request>()
        client { request ->
            requests.add(request)
            200 to if (request.isRouting()) CURRENT_ROUTE else "image"
        }.useClient { client ->
            val coverRequest = Request.Builder()
                .url(OLD_THUMB)
                .build()
            client.newCall(coverRequest).execute().use { it.code shouldBe 200 }

            requests.size shouldBe 2
            val routingReq = requests[0]
            routingReq.url.toString() shouldBe "https://ltn.gold-usergeneratedcontent.net/gg.js"
            routingReq.header("Referer") shouldBe "https://hitomi.la/"
            routingReq.header("Authorization") shouldBe null
            routingReq.header("Cookie") shouldBe null

            val cdnReq = requests[1]
            cdnReq.url.host shouldBe "btn.gold-usergeneratedcontent.net"
            cdnReq.header("Referer") shouldBe "https://hitomi.la/"
            cdnReq.header("Authorization") shouldBe null
            cdnReq.header("Cookie") shouldBe null
            cdnReq.headers.names() shouldBe setOf("Referer")
        }

        val routingWithSecrets = mutableListOf<Request>()
        client { request ->
            routingWithSecrets.add(request)
            200 to if (request.isRouting()) CURRENT_ROUTE else "image"
        }.useClient { client ->
            val req = Request.Builder()
                .url(OLD_THUMB)
                .header("Authorization", "Bearer leaked")
                .header("Cookie", "session=leaked")
                .header("X-Custom-Secret", "leaked")
                .build()
            client.newCall(req).execute().use { it.code shouldBe 200 }

            val ggReq = routingWithSecrets.first { it.isRouting() }
            ggReq.header("Referer") shouldBe "https://hitomi.la/"
            ggReq.header("Authorization") shouldBe null
            ggReq.header("Cookie") shouldBe null
            ggReq.header("X-Custom-Secret") shouldBe null
        }
    }

    @Test
    fun `unverified hosts, HTTP downgrade, non-default ports, userinfo, and queries never gain Hitomi Referer`() {
        val rejectedUrls = listOf(
            "https://evil.example/avifbigtn/0/05/000050.avif",
            "https://atn.gold-usergeneratedcontent.net.evil.example/avifbigtn/0/05/000050.avif",
            "http://atn.gold-usergeneratedcontent.net/avifbigtn/0/05/000050.avif",
            "https://atn.gold-usergeneratedcontent.net:8443/avifbigtn/0/05/000050.avif",
            "https://user@atn.gold-usergeneratedcontent.net/avifbigtn/0/05/000050.avif",
            "https://atn.gold-usergeneratedcontent.net/avifbigtn/0/05/000050.avif?token=1",
            "https://atn.gold-usergeneratedcontent.net/other/0/05/000050.avif",
            "http://a1.gold-usergeneratedcontent.net/old/5/000050.avif",
        )
        for (url in rejectedUrls) {
            val observed = mutableListOf<Request>()
            client { request ->
                observed.add(request)
                200 to "ok"
            }.useClient { client ->
                client.fetch(url)
                observed.size shouldBe 1
                observed.single().header("Referer") shouldBe null
            }
        }
    }

    private fun client(
        interceptor: HitomiImageInterceptor = HitomiImageInterceptor(),
        response: (Request) -> Pair<Int, String>,
    ): OkHttpClient = OkHttpClient.Builder().addInterceptor(interceptor).addInterceptor { chain ->
        val request = chain.request()
        val (code, body) = response(request)
        Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(code).message("Fixture")
            .body(body.toResponseBody()).build()
    }.build()

    private fun OkHttpClient.useClient(block: (OkHttpClient) -> Unit) {
        try {
            block(this)
        } finally {
            dispatcher.executorService.shutdown()
            connectionPool.evictAll()
        }
    }

    private fun OkHttpClient.fetch(url: String, expectedCode: Int = 200) {
        newCall(Request.Builder().url(url).build()).execute().use { it.code shouldBe expectedCode }
    }

    private fun Request.isRouting(): Boolean = url.encodedPath == "/gg.js"

    private companion object {
        const val OLD_THUMB = "https://atn.gold-usergeneratedcontent.net/avifbigtn/0/05/000050.avif"
        const val CURRENT_ROUTE = "var o = 1; switch(g) { case 1662: o = 0; break; } b: '1792656001/'"
    }
}
