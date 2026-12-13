package eu.kanade.tachiyomi

import android.content.Context
import android.content.pm.FeatureInfo
import android.content.pm.PackageInfo
import android.webkit.CookieManager
import coil3.Extras
import coil3.ImageLoader
import coil3.request.CachePolicy
import coil3.request.Options
import eu.kanade.domain.track.service.TrackPreferences
import eu.kanade.tachiyomi.data.cache.CoverCache
import eu.kanade.tachiyomi.data.coil.MangaCoverFetcher
import eu.kanade.tachiyomi.data.track.anilist.Anilist
import eu.kanade.tachiyomi.data.track.anilist.AnilistInterceptor
import eu.kanade.tachiyomi.data.track.hikka.Hikka
import eu.kanade.tachiyomi.data.track.hikka.HikkaInterceptor
import eu.kanade.tachiyomi.data.track.hikka.dto.HKOAuth
import eu.kanade.tachiyomi.data.track.kavita.Kavita
import eu.kanade.tachiyomi.data.track.kavita.KavitaApi
import eu.kanade.tachiyomi.data.track.kavita.KavitaInterceptor
import eu.kanade.tachiyomi.data.track.kavita.OAuth
import eu.kanade.tachiyomi.data.track.kitsu.KitsuApi
import eu.kanade.tachiyomi.data.track.komga.KomgaApi
import eu.kanade.tachiyomi.data.track.mangaupdates.MangaUpdates
import eu.kanade.tachiyomi.data.track.myanimelist.MALTokenExpired
import eu.kanade.tachiyomi.data.track.myanimelist.MyAnimeList
import eu.kanade.tachiyomi.data.track.myanimelist.MyAnimeListInterceptor
import eu.kanade.tachiyomi.data.track.myanimelist.dto.MALOAuth
import eu.kanade.tachiyomi.data.updater.AppUpdateDownloadJob
import eu.kanade.tachiyomi.extension.util.ExtensionInstaller
import eu.kanade.tachiyomi.extension.util.ExtensionLoader
import eu.kanade.tachiyomi.network.AndroidCookieJar
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.nulls.shouldBeNull
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.string.shouldNotContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import io.mockk.verify
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import mihon.data.extension.repository.ExtensionStoreRepositoryImpl
import mihon.source.hitomi.HitomiClient
import mihon.source.hitomi.HitomiSource
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Interceptor
import okhttp3.MediaType
import okhttp3.MediaType.Companion.toMediaType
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
import org.junit.jupiter.api.BeforeAll
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.data.release.ReleaseServiceImpl
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.release.interactor.GetApplicationRelease
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.addSingleton
import uy.kohesive.injekt.api.get
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

class SecurityNetworkAndUpdaterTest {

    companion object {
        @JvmStatic
        @BeforeAll
        fun registerInjektDefaults() {
            if (runCatching { Injekt.get<Json>() }.isFailure) {
                Injekt.addSingleton(Json { ignoreUnknownKeys = true })
            }
            if (runCatching { Injekt.get<TrackPreferences>() }.isFailure) {
                Injekt.addSingleton(TrackPreferences(InMemoryPreferenceStore()))
            }
        }
    }

    @Test
    fun `ReleaseServiceImpl ignores non-apk checksum assets when selecting ABI and universal downloads`() = runTest {
        val releaseJson = """
            {
              "tag_name": "v1.5.0",
              "body": "Release notes",
              "html_url": "https://github.com/hvboq/Yomitori/releases/tag/v1.5.0",
              "assets": [
                {
                  "name": "yomitori-arm64-v8a.apk.sha256",
                  "browser_download_url": "https://github.com/hvboq/Yomitori/releases/download/v1.5.0/yomitori-arm64-v8a.apk.sha256"
                },
                {
                  "name": "yomitori-arm64-v8a.apk",
                  "browser_download_url": "https://github.com/hvboq/Yomitori/releases/download/v1.5.0/yomitori-arm64-v8a.apk"
                },
                {
                  "name": "yomitori.apk.asc",
                  "browser_download_url": "https://github.com/hvboq/Yomitori/releases/download/v1.5.0/yomitori.apk.asc"
                },
                {
                  "name": "yomitori-universal.APK",
                  "browser_download_url": "https://github.com/hvboq/Yomitori/releases/download/v1.5.0/yomitori-universal.APK"
                },
                {
                  "name": "yomitori-foss.apk.sha256",
                  "browser_download_url": "https://github.com/hvboq/Yomitori/releases/download/v1.5.0/yomitori-foss.apk.sha256"
                },
                {
                  "name": "yomitori-foss.apk",
                  "browser_download_url": "https://github.com/hvboq/Yomitori/releases/download/v1.5.0/yomitori-foss.apk"
                }
              ]
            }
        """.trimIndent()

        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(releaseJson.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val networkHelper = mockk<NetworkHelper> {
            every { this@mockk.client } returns client
        }
        val json = Json { ignoreUnknownKeys = true }

        val arm64Service = ReleaseServiceImpl(networkHelper, json) { arrayOf("arm64-v8a") }
        val arm64Release = arm64Service.latest(
            GetApplicationRelease.Arguments(
                isFoss = false,
                isPreview = false,
                commitCount = 0,
                versionName = "v1.0.0",
                repository = "hvboq/Yomitori",
            ),
        )
        arm64Release?.downloadLink shouldBe
            "https://github.com/hvboq/Yomitori/releases/download/v1.5.0/yomitori-arm64-v8a.apk"

        val fallbackService = ReleaseServiceImpl(networkHelper, json) { arrayOf("riscv64") }
        val universalRelease = fallbackService.latest(
            GetApplicationRelease.Arguments(
                isFoss = false,
                isPreview = false,
                commitCount = 0,
                versionName = "v1.0.0",
                repository = "hvboq/Yomitori",
            ),
        )
        universalRelease?.downloadLink shouldBe
            "https://github.com/hvboq/Yomitori/releases/download/v1.5.0/yomitori-universal.APK"

        val fossRelease = arm64Service.latest(
            GetApplicationRelease.Arguments(
                isFoss = true,
                isPreview = false,
                commitCount = 0,
                versionName = "v1.0.0",
                repository = "hvboq/Yomitori",
            ),
        )
        fossRelease?.downloadLink shouldBe
            "https://github.com/hvboq/Yomitori/releases/download/v1.5.0/yomitori-foss.apk"
    }

    @Test
    fun `AppUpdateDownloadJob uses private cacheDir, validates GitHub HTTPS hosts, and checks archive integrity`() {
        val tempDir = Files.createTempDirectory("updater-cache-test").toFile()
        try {
            val context = mockk<Context> {
                every { cacheDir } returns tempDir
            }
            val apkPath = AppUpdateDownloadJob.updateApk(context)
            apkPath.parentFile?.name shouldBe "updates"
            apkPath.name shouldBe "update.apk"
            apkPath.absolutePath.startsWith(tempDir.absolutePath) shouldBe true

            AppUpdateDownloadJob.validateUpdateUrl(
                "https://github.com/hvboq/Yomitori/releases/download/v1.0.0/app.apk",
            ).shouldNotBeNull()
            AppUpdateDownloadJob.validateUpdateUrl(
                "https://release-assets.githubusercontent.com/asset/app.apk",
            ).shouldNotBeNull()
            AppUpdateDownloadJob.validateUpdateUrl(
                "http://github.com/hvboq/Yomitori/releases/download/v1.0.0/app.apk",
            ).shouldBeNull()
            AppUpdateDownloadJob.validateUpdateUrl(
                "https://evil.example.com/app.apk",
            ).shouldBeNull()
            AppUpdateDownloadJob.validateUpdateUrl(
                "https://user:pass@github.com/hvboq/Yomitori/app.apk",
            ).shouldBeNull()

            val archivePkg = mockk<PackageInfo>(relaxed = true).apply { packageName = "eu.kanade.tachiyomi" }
            val installedPkg = mockk<PackageInfo>(relaxed = true).apply { packageName = "eu.kanade.tachiyomi" }
            val wrongPkg = mockk<PackageInfo>(relaxed = true).apply { packageName = "com.attacker.app" }

            AppUpdateDownloadJob.validateUpdatePackageInfo(
                archivePkg = archivePkg,
                installedPkg = installedPkg,
                expectedPackageName = "eu.kanade.tachiyomi",
                signaturesProvider = { setOf("aa".repeat(32)) },
                versionCodeProvider = { if (it === archivePkg) 20L else 10L },
            ) shouldBe true

            AppUpdateDownloadJob.validateUpdatePackageInfo(
                archivePkg = wrongPkg,
                installedPkg = installedPkg,
                expectedPackageName = "eu.kanade.tachiyomi",
                signaturesProvider = { setOf("aa".repeat(32)) },
                versionCodeProvider = { 20L },
            ) shouldBe false

            AppUpdateDownloadJob.validateUpdatePackageInfo(
                archivePkg = archivePkg,
                installedPkg = installedPkg,
                expectedPackageName = "eu.kanade.tachiyomi",
                signaturesProvider = { setOf("aa".repeat(32)) },
                versionCodeProvider = { if (it === archivePkg) 5L else 10L },
            ) shouldBe false

            AppUpdateDownloadJob.validateUpdatePackageInfo(
                archivePkg = archivePkg,
                installedPkg = installedPkg,
                expectedPackageName = "eu.kanade.tachiyomi",
                signaturesProvider = { if (it === archivePkg) setOf("bb".repeat(32)) else setOf("aa".repeat(32)) },
                versionCodeProvider = { 20L },
            ) shouldBe false
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `ExtensionInstaller derives non-negative download IDs and enforces HTTPS URL policy`() {
        val negativeHashPkg = "eu.kanade.tachiyomi.extension.en.mangadex"
        require(negativeHashPkg.hashCode() < 0) { "Test fixture must have negative hashCode" }
        val downloadId = ExtensionInstaller.downloadIdFor(negativeHashPkg)
        (downloadId >= 0L) shouldBe true
        downloadId shouldBe (negativeHashPkg.hashCode().toLong() and 0x7FFF_FFFFL)

        ExtensionInstaller.validateDownloadUrl("https://repo.example.com/ext.apk").shouldNotBeNull()
        ExtensionInstaller.validateDownloadUrl("http://repo.example.com/ext.apk").shouldBeNull()
        ExtensionInstaller.validateDownloadUrl("https://user:pass@repo.example.com/ext.apk").shouldBeNull()
        ExtensionInstaller.validateDownloadUrl("https://repo.example.com/ext.apk#frag").shouldBeNull()
    }

    @Test
    fun `ExtensionLoader validates extension package name, signing hash, non-downgrade, and installed signers`() {
        val extFeature = mockk<FeatureInfo>(relaxed = true).apply { name = "tachiyomi.extension" }
        val validPkg = mockk<PackageInfo>(relaxed = true).apply {
            packageName = "eu.kanade.tachiyomi.extension.en.sample"
            reqFeatures = arrayOf(extFeature)
        }
        val currentPkg = mockk<PackageInfo>(relaxed = true).apply {
            packageName = "eu.kanade.tachiyomi.extension.en.sample"
            reqFeatures = arrayOf(extFeature)
        }
        val nonExtPkg = mockk<PackageInfo>(relaxed = true).apply {
            packageName = "eu.kanade.tachiyomi.extension.en.sample"
            reqFeatures = emptyArray()
        }
        val expectedHash = "a1".repeat(32)

        ExtensionLoader.validateExtensionArchiveInfo(
            pkgInfo = validPkg,
            currentExtension = currentPkg,
            expectedPkgName = "eu.kanade.tachiyomi.extension.en.sample",
            expectedSignatureHash = expectedHash,
            signaturesProvider = { listOf(expectedHash) },
            versionCodeProvider = { if (it === validPkg) 12L else 10L },
        ) shouldBe true

        ExtensionLoader.validateExtensionArchiveInfo(
            pkgInfo = nonExtPkg,
            currentExtension = null,
            expectedPkgName = "eu.kanade.tachiyomi.extension.en.sample",
            expectedSignatureHash = expectedHash,
            signaturesProvider = { listOf(expectedHash) },
            versionCodeProvider = { 12L },
        ) shouldBe false

        ExtensionLoader.validateExtensionArchiveInfo(
            pkgInfo = validPkg,
            currentExtension = null,
            expectedPkgName = "eu.kanade.tachiyomi.extension.en.other",
            expectedSignatureHash = expectedHash,
            signaturesProvider = { listOf(expectedHash) },
            versionCodeProvider = { 12L },
        ) shouldBe false

        ExtensionLoader.validateExtensionArchiveInfo(
            pkgInfo = validPkg,
            currentExtension = null,
            expectedPkgName = "eu.kanade.tachiyomi.extension.en.sample",
            expectedSignatureHash = "ff".repeat(32),
            signaturesProvider = { listOf(expectedHash) },
            versionCodeProvider = { 12L },
        ) shouldBe false

        ExtensionLoader.validateExtensionArchiveInfo(
            pkgInfo = validPkg,
            currentExtension = currentPkg,
            expectedPkgName = "eu.kanade.tachiyomi.extension.en.sample",
            expectedSignatureHash = expectedHash,
            signaturesProvider = { listOf(expectedHash) },
            versionCodeProvider = { if (it === validPkg) 8L else 10L },
        ) shouldBe false

        ExtensionLoader.validateExtensionArchiveInfo(
            pkgInfo = validPkg,
            currentExtension = currentPkg,
            expectedPkgName = "eu.kanade.tachiyomi.extension.en.sample",
            expectedSignatureHash = null,
            signaturesProvider = { if (it === validPkg) listOf("bb".repeat(32)) else listOf(expectedHash) },
            versionCodeProvider = { 12L },
        ) shouldBe false
    }

    @Test
    fun `MangaCoverFetcher rejects oversized cover responses and closes body`(): Unit = runBlocking<Unit> {
        val tempDir = Files.createTempDirectory("cover-limit-test").toFile()
        val closeCount = AtomicInteger()
        val oversizedBody = object : ResponseBody() {
            private val chunk = ByteArray(64 * 1024)
            private var emitted = 0L
            private val limit = MangaCoverFetcher.MAX_COVER_BYTES + 64 * 1024
            private val src = object : Source {
                override fun read(sink: Buffer, byteCount: Long): Long {
                    if (emitted >= limit) return -1L
                    val toWrite = minOf(byteCount, chunk.size.toLong(), limit - emitted).toInt()
                    sink.write(chunk, 0, toWrite)
                    emitted += toWrite
                    return toWrite.toLong()
                }

                override fun timeout(): Timeout = Timeout.NONE
                override fun close() {
                    closeCount.incrementAndGet()
                }
            }.buffer()

            override fun contentType(): MediaType? = null
            override fun contentLength(): Long = -1L
            override fun source(): BufferedSource = src
        }
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(oversizedBody)
                    .build()
            }
            .build()
        try {
            val coverFile = File(tempDir, "library-cover.jpg")
            val options = mockk<Options> {
                every { extras } returns Extras.EMPTY
                every { diskCachePolicy } returns CachePolicy.ENABLED
                every { networkCachePolicy } returns CachePolicy.ENABLED
            }
            val imageLoader = mockk<ImageLoader> {
                every { diskCache } returns null
            }
            val fetcher = MangaCoverFetcher(
                url = "https://example.test/huge.jpg",
                isLibraryManga = true,
                options = options,
                coverFileLazy = lazyOf(coverFile),
                customCoverFileLazy = lazyOf(File(tempDir, "custom.jpg")),
                diskCacheKeyLazy = lazyOf("huge-key"),
                sourceLazy = lazyOf(null),
                callFactoryLazy = lazyOf(client),
                imageLoader = imageLoader,
            )

            shouldThrow<IOException> { fetcher.fetch() }
            coverFile.exists() shouldBe false
            closeCount.get() shouldBe 1
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `CoverCache enforces MAX_COVER_BYTES on custom cover streams`() {
        val tempDir = Files.createTempDirectory("custom-cover-limit").toFile()
        try {
            val context = mockk<Context> {
                every { getExternalFilesDir(any()) } answers {
                    File(tempDir, firstArg<String>()).apply { mkdirs() }
                }
                every { filesDir } returns tempDir
            }
            val coverCache = CoverCache(context)
            val manga = mockk<Manga> { every { id } returns 42L }

            coverCache.setCustomCoverToCache(manga, ByteArrayInputStream("ok-image".toByteArray()))
            coverCache.getCustomCoverFile(42L).readBytes().decodeToString() shouldBe "ok-image"

            val oversizedStream = object : InputStream() {
                private var remaining = CoverCache.MAX_COVER_BYTES + 16_384L
                override fun read(): Int = if (remaining-- > 0) 0 else -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (remaining <= 0L) return -1
                    val n = minOf(len.toLong(), remaining).toInt()
                    remaining -= n
                    return n
                }
            }

            shouldThrow<IOException> {
                coverCache.setCustomCoverToCache(manga, oversizedStream)
            }
            // Existing custom cover remains intact after failed write.
            coverCache.getCustomCoverFile(42L).readBytes().decodeToString() shouldBe "ok-image"
        } finally {
            tempDir.deleteRecursively()
        }
    }

    @Test
    fun `HitomiSource scopeGuardInterceptor rejects non-HTTPS and out-of-scope hosts with IOException`() {
        val allowedChain = mockk<Interceptor.Chain>()
        val allowedRequest = Request.Builder().url("https://ltn.gold-usergeneratedcontent.net/gg.js").build()
        val okResponse = Response.Builder()
            .request(allowedRequest)
            .protocol(Protocol.HTTP_1_1)
            .code(200)
            .message("OK")
            .body("".toResponseBody())
            .build()
        every { allowedChain.request() } returns allowedRequest
        every { allowedChain.proceed(allowedRequest) } returns okResponse

        HitomiSource.scopeGuardInterceptor.intercept(allowedChain) shouldBe okResponse

        for (badUrl in listOf("http://hitomi.la/index.html", "https://attacker.example.com/gg.js")) {
            val badChain = mockk<Interceptor.Chain>()
            every { badChain.request() } returns Request.Builder().url(badUrl).build()
            shouldThrow<IOException> {
                HitomiSource.scopeGuardInterceptor.intercept(badChain)
            }
        }
    }

    @Test
    fun `HitomiClient enforces per-endpoint routing size cap`(): Unit = runBlocking<Unit> {
        val oversized = ByteArray(HitomiClient.MAX_ROUTING_BYTES.toInt() + 1)
        val client = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body(oversized.toResponseBody())
                    .build()
            }
            .build()
        try {
            val hitomiClient = HitomiClient(client) { Headers.headersOf() }
            shouldThrow<IllegalArgumentException> {
                hitomiClient.routing()
            }
        } finally {
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }
    }

    @Test
    fun `AndroidCookieJar trims whitespace around cookie names before matching and clearing`() {
        mockkStatic(CookieManager::class)
        try {
            val manager = mockk<CookieManager>(relaxed = true)
            every { CookieManager.getInstance() } returns manager
            every { manager.getCookie("https://example.test/") } returns "first=1; session=secret; theme=dark; "

            val jar = AndroidCookieJar()
            val removed = jar.remove("https://example.test/".toHttpUrl(), listOf("session"))

            removed shouldBe 1
            verify(exactly = 1) { manager.setCookie("https://example.test/", "session=;Max-Age=-1") }
            verify(exactly = 0) { manager.setCookie("https://example.test/", "first=;Max-Age=-1") }
        } finally {
            unmockkStatic(CookieManager::class)
        }
    }

    @Test
    fun `AnilistInterceptor throws IOException instead of NPE when loadOAuth returns null`() {
        val anilist = mockk<Anilist> {
            every { loadOAuth() } returns null
        }
        val interceptor = AnilistInterceptor(anilist, "stale-token")
        val chain = mockk<Interceptor.Chain> {
            every { request() } returns Request.Builder().url("https://graphql.anilist.co/").build()
        }

        shouldThrow<IOException> {
            interceptor.intercept(chain)
        }
    }

    @Test
    fun `MyAnimeListInterceptor closes 401 response before refreshing and retrying`() {
        val expiredOrRejected = MALOAuth(
            tokenType = "Bearer",
            refreshToken = "refresh-1",
            accessToken = "old-access",
            expiresIn = 3600L,
            createdAt = System.currentTimeMillis() / 1000L,
        )
        val myAnimeList = mockk<MyAnimeList>(relaxed = true) {
            every { loadOAuth() } returns expiredOrRejected
            every { getIfAuthExpired() } returns false
        }
        val interceptor = MyAnimeListInterceptor(myAnimeList)

        val first401Closed = AtomicBoolean(false)
        val seenAuthHeaders = mutableListOf<String?>()
        val callIndex = AtomicInteger(0)
        val chain = mockk<Interceptor.Chain> {
            every { request() } returns Request.Builder().url("https://api.myanimelist.net/v2/users/@me").build()
            every { proceed(any()) } answers {
                val req = firstArg<Request>()
                when (callIndex.getAndIncrement()) {
                    0 -> {
                        seenAuthHeaders += req.header("Authorization")
                        val closeTrackingBody = object : ResponseBody() {
                            override fun contentType(): MediaType? = null
                            override fun contentLength(): Long = 0L
                            override fun source(): BufferedSource = object : Source {
                                override fun read(sink: Buffer, byteCount: Long): Long = -1L
                                override fun timeout(): Timeout = Timeout.NONE
                                override fun close() {
                                    first401Closed.set(true)
                                }
                            }.buffer()
                        }
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(401)
                            .message("Unauthorized")
                            .body(closeTrackingBody)
                            .build()
                    }
                    1 -> {
                        // Refresh call must run AFTER the initial 401 response was closed.
                        first401Closed.get() shouldBe true
                        val refreshedJson = """
                            {
                              "token_type": "Bearer",
                              "refresh_token": "refresh-2",
                              "access_token": "new-access",
                              "expires_in": 3600
                            }
                        """.trimIndent()
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body(refreshedJson.toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                    else -> {
                        seenAuthHeaders += req.header("Authorization")
                        Response.Builder()
                            .request(req)
                            .protocol(Protocol.HTTP_1_1)
                            .code(200)
                            .message("OK")
                            .body("{}".toResponseBody("application/json".toMediaType()))
                            .build()
                    }
                }
            }
        }

        val finalResponse = interceptor.intercept(chain)
        finalResponse.code shouldBe 200
        first401Closed.get() shouldBe true
        seenAuthHeaders shouldBe listOf("Bearer old-access", "Bearer new-access")

        // Verify 401 during refresh also closes response and marks auth expired.
        val refresh401Closed = AtomicBoolean(false)
        val expiring = MALOAuth(
            tokenType = "Bearer",
            refreshToken = "refresh-expired",
            accessToken = "expired-access",
            expiresIn = 10L,
            createdAt = 0L,
        )
        interceptor.setAuth(expiring)
        val expireChain = mockk<Interceptor.Chain> {
            every { request() } returns Request.Builder().url("https://api.myanimelist.net/v2/users/@me").build()
            every { proceed(any()) } answers {
                val req = firstArg<Request>()
                val body = object : ResponseBody() {
                    override fun contentType(): MediaType? = null
                    override fun contentLength(): Long = 0L
                    override fun source(): BufferedSource = object : Source {
                        override fun read(sink: Buffer, byteCount: Long): Long = -1L
                        override fun timeout(): Timeout = Timeout.NONE
                        override fun close() {
                            refresh401Closed.set(true)
                        }
                    }.buffer()
                }
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(401)
                    .message("Unauthorized")
                    .body(body)
                    .build()
            }
        }
        shouldThrow<MALTokenExpired> { interceptor.intercept(expireChain) }
        refresh401Closed.get() shouldBe true
        verify(exactly = 1) { myAnimeList.setAuthExpired() }
    }

    @Test
    fun `Kavita logout clears auth, KavitaInterceptor omits blank tokens, and URL builders redact secrets`() {
        val kavita = Kavita(99L)
        kavita.authentications = OAuth().apply {
            authentications[0].apiUrl = "https://kavita.local/api"
            authentications[0].jwtToken = "jwt-secret"
        }
        kavita.logout()
        kavita.authentications.shouldBeNull()

        val mockApi = mockk<KavitaApi> {
            every { getApiFromUrl(any()) } returns "https://kavita.local/api"
        }
        val mockKavita = mockk<Kavita>(relaxed = true) {
            every { authentications } returns OAuth()
            every { api } returns mockApi
        }
        val capturedRequest = AtomicReference<Request>()
        val chain = mockk<Interceptor.Chain> {
            every { request() } returns Request.Builder().url("https://kavita.local/api/Series/1").build()
            every { proceed(any()) } answers {
                val req = firstArg<Request>()
                capturedRequest.set(req)
                Response.Builder()
                    .request(req)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody())
                    .build()
            }
        }
        KavitaInterceptor(mockKavita).intercept(chain)
        capturedRequest.get().header("Authorization").shouldBeNull()

        val authUrl = KavitaApi.buildAuthenticateUrl("https://kavita.local/api", "key&extra=1#frag")
        authUrl.queryParameter("apiKey") shouldBe "key&extra=1#frag"
        authUrl.queryParameter("pluginName") shouldBe "Tachiyomi-Kavita"

        val sensitiveUrl = "https://user:secret@host.local:8443/api/v1/series/1?apiKey=topsecret#frag"
        for (redacted in listOf(
            KavitaApi.redactUrl(sensitiveUrl),
            KomgaApi.redactUrl(sensitiveUrl),
            ExtensionStoreRepositoryImpl.redactUrl(sensitiveUrl),
        )) {
            redacted shouldBe "https://host.local:8443/api/v1/series/1"
            redacted shouldNotContain "secret"
            redacted shouldNotContain "topsecret"
            redacted shouldNotContain "frag"
        }
    }

    @Test
    fun `MangaUpdates logout clears cached session token in interceptor`() {
        val mangaUpdates = MangaUpdates(77L)
        mangaUpdates.interceptor.newAuth("session-token-123")
        mangaUpdates.logout()

        val chain = mockk<Interceptor.Chain> {
            every { request() } returns Request.Builder().url("https://api.mangaupdates.com/v1/account").build()
        }
        shouldThrow<IOException> {
            mangaUpdates.interceptor.intercept(chain)
        }
    }

    @Test
    fun `HikkaInterceptor and KitsuApi scope custom auth headers to HTTPS expected API hosts only`() {
        val validHikkaAuth = HKOAuth(
            accessToken = "hikka-secret",
            expiration = System.currentTimeMillis() / 1000L + 3600L,
            created = System.currentTimeMillis() / 1000L,
        )
        val hikka = mockk<Hikka>(relaxed = true) {
            every { loadOAuth() } returns validHikkaAuth
        }
        val hikkaInterceptor = HikkaInterceptor(hikka)

        fun runHikka(url: String, preAuth: String? = null): Request {
            val captured = AtomicReference<Request>()
            val req = Request.Builder().url(url).apply {
                if (preAuth != null) header("auth", preAuth)
            }.build()
            val chain = mockk<Interceptor.Chain> {
                every { request() } returns req
                every { proceed(any()) } answers {
                    val forwarded = firstArg<Request>()
                    captured.set(forwarded)
                    Response.Builder()
                        .request(forwarded)
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("{}".toResponseBody())
                        .build()
                }
            }
            hikkaInterceptor.intercept(chain)
            return captured.get()
        }

        runHikka("https://api.hikka.io/user/me").header("auth") shouldBe "hikka-secret"
        runHikka("http://api.hikka.io/user/me", preAuth = "leaked").header("auth").shouldBeNull()
        runHikka("https://evil.example.com/user/me", preAuth = "leaked").header("auth").shouldBeNull()

        KitsuApi.isAllowedAlgoliaUrl("https://AWQO5J657S-dsn.algolia.net/1/indexes/query".toHttpUrl()) shouldBe true
        KitsuApi.isAllowedAlgoliaUrl("https://AWQO5J657S-1.algolianet.com/1/indexes/query".toHttpUrl()) shouldBe true
        KitsuApi.isAllowedAlgoliaUrl("http://AWQO5J657S-dsn.algolia.net/1/indexes/query".toHttpUrl()) shouldBe false
        KitsuApi.isAllowedAlgoliaUrl("https://evil.example.com/1/indexes/query".toHttpUrl()) shouldBe false
    }
}
