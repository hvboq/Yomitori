package mihon.source.aidoku

import android.content.Context
import android.content.SharedPreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import io.kotest.assertions.withClue
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.ints.shouldBeGreaterThan
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import javax.imageio.ImageIO

class AixRealPackagesRuntimeTest {

    private val openedManagers = mutableListOf<AixSourceManager>()

    @AfterEach
    fun cleanupManagers() {
        openedManagers.forEach { mgr ->
            mgr.installedPackagesFlow.value.forEach { mgr.uninstall(it.sourceId) }
        }
        openedManagers.clear()
    }

    @Test
    fun `imports reloads upgrades and uninstalls all six real aix packages cleanly`(@TempDir tempDir: File) {
        Assumptions.assumeTrue(
            AixTestHelpers.SIX_WORKSPACE_AIX_FILES.all { AixTestHelpers.findWorkspaceAixFile(it) != null },
            "Workspace .aix fixtures not present",
        )
        val prefStore = InMemoryPreferenceStore()
        val sourcePrefs = SourcePreferences(prefStore)
        val rootDir = File(tempDir, "aix_sources")
        val cacheDir = File(tempDir, "aix_inline")
        val prefsMap = ConcurrentHashMap<String, SharedPreferences>()
        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(404)
                    .message("Not mocked")
                    .body(ByteArray(0).toResponseBody("text/plain".toMediaType()))
                    .build()
            }
            .build()
        val netHelper = mockk<NetworkHelper> { every { client } returns mockHttp }
        val context = mockk<Context>(relaxed = true)

        val manager = AixSourceManager(
            context = context,
            networkHelper = netHelper,
            sourcePreferences = sourcePrefs,
            rootDir = rootDir,
            inlineCacheDir = cacheDir,
            prefsProvider = { k -> prefsMap.computeIfAbsent(k) { InMemorySharedPreferences() } },
            canvasBackend = JvmAidokuCanvasBackend(),
            baseHttpClient = mockHttp,
        ).also { openedManagers.add(it) }

        val imported = AixTestHelpers.SIX_WORKSPACE_AIX_FILES.map { name ->
            AixTestHelpers.resolveWorkspaceAixFile(name).inputStream().use(manager::importFromStream)
        }
        manager.installedPackagesFlow.value shouldHaveSize 6
        imported.forEach { pkg ->
            (pkg.effectiveLang in sourcePrefs.enabledLanguages.get()) shouldBe true
            (pkg.sourceId.toString() !in sourcePrefs.disabledSources.get()) shouldBe true
        }

        // Verify cold reload from persisted registry + files without re-importing
        val reloaded = AixSourceManager(
            context = context,
            networkHelper = netHelper,
            sourcePreferences = sourcePrefs,
            rootDir = rootDir,
            inlineCacheDir = cacheDir,
            prefsProvider = { k -> prefsMap.computeIfAbsent(k) { InMemorySharedPreferences() } },
            canvasBackend = JvmAidokuCanvasBackend(),
            baseHttpClient = mockHttp,
        ).also { openedManagers.add(it) }

        reloaded.installedPackagesFlow.value shouldHaveSize 6
        val mangadexSrc = reloaded.getSource(AixSourceId.fromKey("multi.mangadex")).shouldNotBeNull()
        mangadexSrc.supportsLatest shouldBe true
        mangadexSrc.getFilterList().shouldNotBeEmpty()

        val hitomiSrc = reloaded.getSource(AixSourceId.fromKey("multi.hitomi")).shouldNotBeNull()
        hitomiSrc.supportsSearchSuggestions shouldBe true
        hitomiSrc.isPrimarilyNsfw shouldBe true

        // Verify uninstall deletes package dir and clears source entry
        val removeId = imported.first().sourceId
        reloaded.uninstall(removeId) shouldBe true
        reloaded.installedPackagesFlow.value shouldHaveSize 5
        File(rootDir, "pkg_$removeId").exists() shouldBe false
    }

    @Test
    fun `all six real aix wasm modules initialize run mock end to end flows and mangamura canvas descrambles`(
        @TempDir tempDir: File,
    ): Unit = runBlocking<Unit> {
        Assumptions.assumeTrue(
            AixTestHelpers.SIX_WORKSPACE_AIX_FILES.all { AixTestHelpers.findWorkspaceAixFile(it) != null },
            "Workspace .aix fixtures not present",
        )
        val recordedUrls = mutableListOf<String>()
        val recordedHeaders = ConcurrentHashMap<String, okhttp3.Headers>()

        // Build deterministic 240x320 test image divided into distinct colored quadrants & scrambled for mangamura
        val originalImg = buildQuadrantTestImage(240, 320)
        val scrambledPng = buildScrambledImageMatchingMangamuraOrGrid(originalImg)

        val mockInterceptor = Interceptor { chain ->
            val req = chain.request()
            val url = req.url.toString()
            recordedUrls.add(url)
            recordedHeaders[url] = req.headers
            val (code, mime, body) = routeMockHttp(
                url = url,
                method = req.method,
                bodyStr = req.body?.let { b -> Buffer().apply { b.writeTo(this) }.readUtf8() }.orEmpty(),
                imageBytes = scrambledPng,
            )
            Response.Builder()
                .request(req)
                .protocol(Protocol.HTTP_1_1)
                .code(code)
                .message("OK")
                .header("Content-Type", mime)
                .body(body.toResponseBody(mime.toMediaType()))
                .build()
        }
        val mockClient = OkHttpClient.Builder().addInterceptor(mockInterceptor).build()
        val netHelper = mockk<NetworkHelper> { every { client } returns mockClient }
        val sourcePrefs = SourcePreferences(InMemoryPreferenceStore())
        val prefsMap = ConcurrentHashMap<String, SharedPreferences>()
        val context = mockk<Context>(relaxed = true)

        val trackedCanvas = TrackingCanvasBackend(JvmAidokuCanvasBackend())
        val manager = AixSourceManager(
            context = context,
            networkHelper = netHelper,
            sourcePreferences = sourcePrefs,
            rootDir = File(tempDir, "aix_sources"),
            inlineCacheDir = File(tempDir, "aix_inline"),
            prefsProvider = { k -> prefsMap.computeIfAbsent(k) { InMemorySharedPreferences() } },
            canvasBackend = trackedCanvas,
            baseHttpClient = mockClient,
        ).also { openedManagers.add(it) }

        AixTestHelpers.SIX_WORKSPACE_AIX_FILES.forEach { fileName ->
            AixTestHelpers.resolveWorkspaceAixFile(fileName).inputStream().use(manager::importFromStream)
        }

        // 1. multi.mangadex
        val mdSource = manager.getSource(AixSourceId.fromKey("multi.mangadex")).shouldNotBeNull()
        val mdPopular = mdSource.getPopularManga(1)
        mdPopular.mangas.shouldNotBeEmpty()
        mdPopular.mangas.first().title shouldBe "Dex Sample Work"
        val mdUpdate = mdSource.getMangaUpdate(
            mdPopular.mangas.first(),
            emptyList(),
            fetchDetails = true,
            fetchChapters = true,
        )
        mdUpdate.manga.description shouldBe "Dex sample synopsis"
        mdUpdate.chapters.shouldNotBeEmpty()
        val mdPages = mdSource.getPageList(mdUpdate.chapters.first())
        mdPages.shouldNotBeEmpty()
        // Cover request must apply `get_image_request` (e.g. Referer + User-Agent for MangaDex CDN)
        mdSource.client.newCall(
            Request.Builder().url(mdPopular.mangas.first().thumbnail_url!!).build(),
        ).execute().use { coverResp ->
            coverResp.isSuccessful shouldBe true
        }
        val mdCoverHdrs = recordedHeaders[mdPopular.mangas.first().thumbnail_url!!].shouldNotBeNull()
        mdCoverHdrs["Referer"] shouldBe "https://mangadex.org/"
        mdCoverHdrs["User-Agent"] shouldBe "Aidoku"

        // 2. multi.hitomi (listings + details/chapters/pages + searchSuggestions)
        val hitomiSource = manager.getSource(AixSourceId.fromKey("multi.hitomi")).shouldNotBeNull()
        val hitomiPopular = hitomiSource.getPopularManga(1)
        io.kotest.assertions.withClue({ "Hitomi URLs=$recordedUrls" }) {
            hitomiPopular.mangas.shouldNotBeEmpty()
        }
        hitomiPopular.mangas.first().title shouldBe "Hitomi Sample Entry"
        val hitomiUpdate = hitomiSource.getMangaUpdate(
            hitomiPopular.mangas.first(),
            emptyList(),
            fetchDetails = true,
            fetchChapters = true,
        )
        io.kotest.assertions.withClue({ "Hitomi chapters URLs=$recordedUrls" }) {
            hitomiUpdate.chapters.shouldNotBeEmpty()
        }
        val hitomiPages = hitomiSource.getPageList(hitomiUpdate.chapters.first())
        hitomiPages.shouldNotBeEmpty()
        val hitomiCoverUrl = "https://atn.gold-usergeneratedcontent.net/avifbigtn/c/1/sample.avif"
        hitomiSource.client.newCall(Request.Builder().url(hitomiCoverUrl).build()).execute().use { coverResp ->
            coverResp.isSuccessful shouldBe true
        }
        recordedHeaders[hitomiCoverUrl].shouldNotBeNull()["Referer"] shouldBe "https://hitomi.la/"
        val suggestions = hitomiSource.getSearchSuggestions("blue")
        suggestions.map { it.value } shouldBe listOf("tag:blue_sky", "artist:blue_pen")

        // 3. multi.ehentai
        val ehSource = manager.getSource(AixSourceId.fromKey("multi.ehentai")).shouldNotBeNull()
        val ehPopular = ehSource.getPopularManga(1)
        io.kotest.assertions.withClue({ "EH URLs=$recordedUrls" }) {
            ehPopular.mangas.shouldNotBeEmpty()
        }
        val ehUpdate = ehSource.getMangaUpdate(
            ehPopular.mangas.first(),
            emptyList(),
            fetchDetails = true,
            fetchChapters = true,
        )
        io.kotest.assertions.withClue({ "EH chapters URLs=$recordedUrls" }) {
            ehUpdate.chapters.shouldNotBeEmpty()
        }
        val ehPages = ehSource.getPageList(ehUpdate.chapters.first())
        ehPages.shouldNotBeEmpty()

        // 4. ja.rawkuma
        val rkSource = manager.getSource(AixSourceId.fromKey("ja.rawkuma")).shouldNotBeNull()
        val rkPopular = rkSource.getPopularManga(1)
        io.kotest.assertions.withClue({ "Rawkuma URLs=$recordedUrls" }) {
            rkPopular.mangas.shouldNotBeEmpty()
        }
        val rkUpdate = rkSource.getMangaUpdate(
            rkPopular.mangas.first(),
            emptyList(),
            fetchDetails = true,
            fetchChapters = true,
        )
        io.kotest.assertions.withClue({ "Rawkuma chapters URLs=$recordedUrls" }) {
            rkUpdate.chapters.shouldNotBeEmpty()
        }
        val rkPages = rkSource.getPageList(rkUpdate.chapters.first())
        rkPages.shouldNotBeEmpty()

        // 5. ko.eleventoon
        val etSource = manager.getSource(AixSourceId.fromKey("ko.eleventoon")).shouldNotBeNull()
        val etPopular = etSource.getPopularManga(1)
        io.kotest.assertions.withClue({ "11toon URLs=$recordedUrls" }) {
            etPopular.mangas.shouldNotBeEmpty()
        }
        val etUpdate = etSource.getMangaUpdate(
            etPopular.mangas.first(),
            emptyList(),
            fetchDetails = true,
            fetchChapters = true,
        )
        io.kotest.assertions.withClue({ "11toon chapters URLs=$recordedUrls" }) {
            etUpdate.chapters.shouldNotBeEmpty()
        }
        val etPages = etSource.getPageList(etUpdate.chapters.first())
        etPages.shouldNotBeEmpty()

        // 6. ja.mangamura + Canvas process_page_image + process_page_image pipeline verification
        val mmSource = manager.getSource(AixSourceId.fromKey("ja.mangamura")).shouldNotBeNull()
        mmSource.runtime.features.processesPages shouldBe true
        val mmPopular = mmSource.getPopularManga(1)
        io.kotest.assertions.withClue({ "Mangamura URLs=$recordedUrls" }) {
            mmPopular.mangas.shouldNotBeEmpty()
        }
        val mmUpdate = mmSource.getMangaUpdate(
            mmPopular.mangas.first(),
            emptyList(),
            fetchDetails = true,
            fetchChapters = true,
        )
        io.kotest.assertions.withClue({ "Mangamura chapters URLs=$recordedUrls" }) {
            mmUpdate.chapters.shouldNotBeEmpty()
        }
        val mmPages = mmSource.getPageList(mmUpdate.chapters.first())
        mmPages.shouldNotBeEmpty()
        // Exercise image interceptor pipeline (`AidokuHttpSource.getImage` -> `AidokuImageInterceptor`)
        mmSource.getImage(mmPages.first()).use { imgResp ->
            imgResp.isSuccessful shouldBe true
            val outBytes = imgResp.body.bytes()
            outBytes.size shouldBeGreaterThan 0
            val outImg = ImageIO.read(outBytes.inputStream()).shouldNotBeNull()
            outImg.width shouldBe 240
            outImg.height shouldBe 320
        }

        // Exercise page request whose context / Referer contains non-ASCII Japanese UTF-8 characters
        val jpPage = Page(
            index = 0,
            url = AidokuPageDescriptor.encodeUrl(
                "https://cdn.mangamura.me/page1.png",
                mapOf(
                    "Referer" to "https://mangamura.me/manga/ワンパン/ja/ch-1",
                    "referer" to "https://mangamura.me/manga/ワンパン/ja/ch-1",
                ),
            ),
            imageUrl = "https://cdn.mangamura.me/page1.png",
        )
        mmSource.getImage(jpPage).use { jpResp ->
            jpResp.isSuccessful shouldBe true
            jpResp.body.bytes().shouldNotBeEmpty()
        }

        // Exercise real Canvas vertical slicing in `ja.mangamura.aix`'s `process_page_image` via `AidokuImageInterceptor`:
        // consecutive slices sharing the same strip URL must get distinct cache keys AND reuse the raw network response.
        val stripUrl = "https://cdn.mangamura.me/sliced_strip.png"
        val slice0Ctx = mapOf("slice" to "0", "slices" to "2")
        val slice1Ctx = mapOf("slice" to "1", "slices" to "2")
        val slice0CacheKey = AidokuPageDescriptor.cacheKeyImageUrl(stripUrl, slice0Ctx)
        val slice1CacheKey = AidokuPageDescriptor.cacheKeyImageUrl(stripUrl, slice1Ctx)
        (slice0CacheKey != slice1CacheKey) shouldBe true

        val slice0Page = Page(
            index = 0,
            url = AidokuPageDescriptor.encodeUrl(stripUrl, slice0Ctx),
            imageUrl = slice0CacheKey,
        )
        val slice1Page = Page(
            index = 1,
            url = AidokuPageDescriptor.encodeUrl(stripUrl, slice1Ctx),
            imageUrl = slice1CacheKey,
        )
        mmSource.getImage(slice0Page).use { slicedResp ->
            slicedResp.isSuccessful shouldBe true
            val slicedBytes = slicedResp.body.bytes()
            val slicedImg = ImageIO.read(slicedBytes.inputStream()).shouldNotBeNull()
            slicedImg.width shouldBe 240
            slicedImg.height shouldBe 160
            slicedImg.getRGB(60, 80) shouldBe Color.RED.rgb
            slicedImg.getRGB(180, 80) shouldBe Color.GREEN.rgb
        }
        mmSource.getImage(slice1Page).use { slicedResp ->
            slicedResp.isSuccessful shouldBe true
            val slicedBytes = slicedResp.body.bytes()
            val slicedImg = ImageIO.read(slicedBytes.inputStream()).shouldNotBeNull()
            slicedImg.width shouldBe 240
            slicedImg.height shouldBe 160
            slicedImg.getRGB(60, 80) shouldBe Color.BLUE.rgb
            slicedImg.getRGB(180, 80) shouldBe Color.YELLOW.rgb
        }
        recordedUrls.count { it == stripUrl } shouldBe 1

        // Verify search with mapped FilterList across multiple sources
        withClue({ "mdSearch urls=$recordedUrls" }) {
            mdSource.getSearchManga(1, "sample", mdSource.getFilterList()).mangas.shouldNotBeEmpty()
        }
        val preMmSearchCount = recordedUrls.size
        withClue({ "mmSearch urls=${recordedUrls.drop(preMmSearchCount)}" }) {
            mmSource.getSearchManga(1, "sample", mmSource.getFilterList()).mangas.shouldNotBeEmpty()
        }
        withClue({ "ehSearch urls=$recordedUrls" }) {
            ehSource.getSearchManga(1, "sample", ehSource.getFilterList()).mangas.shouldNotBeEmpty()
        }
        withClue({ "rkSearch urls=$recordedUrls" }) {
            rkSource.getSearchManga(1, "sample", rkSource.getFilterList()).mangas.shouldNotBeEmpty()
        }
        rkSource.getLatestUpdates(1).mangas.shouldNotBeEmpty()

        recordedUrls.shouldNotBeEmpty()
        trackedCanvas.encodedAfterReleaseCount.get() shouldBe 0
        trackedCanvas.activeImages.get() shouldBe 0
        trackedCanvas.activeContexts.get() shouldBe 0
    }

    private class TrackingCanvasBackend(
        private val delegate: AidokuCanvasBackend,
    ) : AidokuCanvasBackend {
        val activeImages = AtomicInteger(0)
        val activeContexts = AtomicInteger(0)
        val encodedAfterReleaseCount = AtomicInteger(0)

        private inner class TrackedImage(
            val inner: AidokuCanvasImage,
        ) : AidokuCanvasImage {
            @Volatile
            private var released = false
            override val width: Float get() = inner.width
            override val height: Float get() = inner.height

            init {
                activeImages.incrementAndGet()
            }

            override fun encodePng(): ByteArray? {
                if (released) encodedAfterReleaseCount.incrementAndGet()
                return inner.encodePng()
            }

            override fun release() {
                if (!released) {
                    released = true
                    activeImages.decrementAndGet()
                    inner.release()
                }
            }
        }

        private inner class TrackedContext(
            private val inner: AidokuCanvasContext,
        ) : AidokuCanvasContext {
            @Volatile
            private var released = false

            init {
                activeContexts.incrementAndGet()
            }

            override fun setTransform(
                translateX: Float,
                translateY: Float,
                scaleX: Float,
                scaleY: Float,
                rotateAngleRad: Float,
            ) = inner.setTransform(translateX, translateY, scaleX, scaleY, rotateAngleRad)

            override fun copyImage(
                image: AidokuCanvasImage,
                srcX: Float,
                srcY: Float,
                srcWidth: Float,
                srcHeight: Float,
                dstX: Float,
                dstY: Float,
                dstWidth: Float,
                dstHeight: Float,
            ): Boolean {
                val unwrapped = (image as? TrackedImage)?.inner ?: image
                return inner.copyImage(unwrapped, srcX, srcY, srcWidth, srcHeight, dstX, dstY, dstWidth, dstHeight)
            }

            override fun drawImage(
                image: AidokuCanvasImage,
                dstX: Float,
                dstY: Float,
                dstWidth: Float,
                dstHeight: Float,
            ): Boolean {
                val unwrapped = (image as? TrackedImage)?.inner ?: image
                return inner.drawImage(unwrapped, dstX, dstY, dstWidth, dstHeight)
            }

            override fun fill(ops: List<AidokuPathOp>, r: Float, g: Float, b: Float, a: Float) =
                inner.fill(ops, r, g, b, a)

            override fun stroke(ops: List<AidokuPathOp>, style: AidokuStrokeStyle) = inner.stroke(ops, style)

            override fun drawText(
                text: String,
                size: Float,
                x: Float,
                y: Float,
                font: Any?,
                r: Float,
                g: Float,
                b: Float,
                a: Float,
            ) = inner.drawText(text, size, x, y, font, r, g, b, a)

            override fun snapshotImage(): AidokuCanvasImage? = inner.snapshotImage()?.let(::TrackedImage)

            override fun release() {
                if (!released) {
                    released = true
                    activeContexts.decrementAndGet()
                    inner.release()
                }
            }
        }

        override fun decodeImage(bytes: ByteArray): AidokuCanvasImage? =
            delegate.decodeImage(bytes)?.let(::TrackedImage)

        override fun newContext(width: Float, height: Float): AidokuCanvasContext? =
            delegate.newContext(width, height)?.let(::TrackedContext)

        override fun newFont(name: String): Any? = delegate.newFont(name)
        override fun systemFont(weight: Int): Any? = delegate.systemFont(weight)
        override fun loadFont(bytes: ByteArray): Any? = delegate.loadFont(bytes)
    }

    private fun routeMockHttp(
        url: String,
        method: String,
        bodyStr: String,
        imageBytes: ByteArray,
    ): Triple<Int, String, ByteArray> {
        return when {
            url.endsWith(".jpg") || url.endsWith(".png") || url.endsWith(".webp") || url.endsWith(".avif") -> {
                Triple(200, "image/png", imageBytes)
            }

            // MangaDex API
            url.startsWith("https://api.mangadex.org/manga?") -> jsonResp(MANGADEX_LIST_JSON)
            url.matches(Regex("^https://api\\.mangadex\\.org/manga/[^/?]+\\?.*")) -> jsonResp(MANGADEX_SINGLE_JSON)
            url.startsWith("https://api.mangadex.org/manga/") && "/feed" in url -> jsonResp(MANGADEX_FEED_JSON)
            url.startsWith("https://api.mangadex.org/at-home/server/") -> jsonResp(MANGADEX_AT_HOME_JSON)

            // Hitomi mocks
            "tagindex.hitomi.la" in url -> jsonResp("""[["blue sky",42,"tag"],["blue pen",12,"artist"]]""")
            "ltn.gold-usergeneratedcontent.net/gg.js" in url -> {
                val ggJs = "var gg = { b: '1700000000/', s: function(h){ var m=/(..)(.)$/.exec(h); " +
                    "return parseInt(m[2]+m[1],16).toString(10); }, " +
                    "m: function(g){ switch(g){ default: return 0; } } };"
                Triple(200, "application/javascript", ggJs.toByteArray())
            }
            url.endsWith(".nozomi") -> {
                val bb = ByteBuffer.allocate(4).order(ByteOrder.BIG_ENDIAN).putInt(123456).array()
                Triple(200, "application/octet-stream", bb)
            }
            "galleries/" in url && url.endsWith(".js") -> Triple(
                200,
                "application/javascript",
                ("var galleryinfo = " + HITOMI_GALLERY_JSON).toByteArray(),
            )

            // E-Hentai mocks
            url.startsWith("https://e-hentai.org/g/") -> htmlResp(EHENTAI_DETAIL_HTML)
            url.startsWith("https://e-hentai.org/s/") -> htmlResp(EHENTAI_READER_HTML)
            "e-hentai.org" in url -> htmlResp(EHENTAI_LIST_HTML)

            // Rawkuma mocks
            "rawkuma.net" in url && "action=chapter_list" in url -> htmlResp(RAWKUMA_CHAPTERS_HTML)
            "rawkuma.net" in url && "action=advanced_search" in url -> htmlResp(RAWKUMA_SEARCH_HTML)
            url.startsWith("https://rawkuma.net/manga/") && "/chapter-" in url -> htmlResp(RAWKUMA_READER_HTML)
            url.startsWith("https://rawkuma.net/manga/") -> htmlResp(RAWKUMA_DETAIL_HTML)
            "rawkuma.net" in url -> htmlResp(RAWKUMA_LIST_HTML)

            // 11toon mocks
            "11toon.com" in url && "bo_table=toon_c" in url -> htmlResp(ELEVENTOON_LIST_HTML)
            "11toon.com" in url && "wr_id=" in url -> htmlResp(ELEVENTOON_READER_HTML)
            "11toon.com" in url && "bo_table=toons" in url -> htmlResp(ELEVENTOON_DETAIL_HTML)
            "11toon.com" in url -> htmlResp(ELEVENTOON_LIST_HTML)

            // Mangamura mocks
            "mangamura.me/json/chapter" in url -> jsonResp(
                """{"status":true,"html":"$MANGAMURA_READER_HTML_ESCAPED"}""",
            )
            url.startsWith("https://mangamura.me/read/") -> htmlResp(MANGAMURA_READ_HTML)
            "mangamura.me" in url &&
                ("/filter" in url || "/search" in url || "?q=" in url || "&q=" in url) -> {
                htmlResp(MANGAMURA_SEARCH_HTML)
            }
            url.startsWith("https://mangamura.me/") && !url.contains("latest") && !url.contains("most") &&
                !url.contains("?") &&
                !url.endsWith("/") -> {
                htmlResp(MANGAMURA_DETAIL_HTML)
            }
            "mangamura.me" in url -> htmlResp(MANGAMURA_LIST_HTML)

            else -> Triple(200, "text/html", "<html><body>$method $url $bodyStr</body></html>".toByteArray())
        }
    }

    private fun jsonResp(s: String) = Triple(200, "application/json", s.toByteArray())
    private fun htmlResp(s: String) = Triple(200, "text/html; charset=utf-8", s.toByteArray())

    private fun buildQuadrantTestImage(w: Int, h: Int): BufferedImage {
        val img = BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB)
        val g = img.createGraphics()
        g.color = Color.RED
        g.fillRect(0, 0, w / 2, h / 2)
        g.color = Color.GREEN
        g.fillRect(w / 2, 0, w / 2, h / 2)
        g.color = Color.BLUE
        g.fillRect(0, h / 2, w / 2, h / 2)
        g.color = Color.YELLOW
        g.fillRect(w / 2, h / 2, w / 2, h / 2)
        g.dispose()
        return img
    }

    private fun buildScrambledImageMatchingMangamuraOrGrid(img: BufferedImage): ByteArray {
        val out = ByteArrayOutputStream()
        ImageIO.write(img, "png", out)
        return out.toByteArray()
    }

    companion object {
        private const val MANGADEX_LIST_JSON = """
        {
          "result": "ok",
          "response": "collection",
          "data": [{
            "id": "11111111-1111-1111-1111-111111111111",
            "type": "manga",
            "attributes": {
              "title": {"en": "Dex Sample Work"},
              "altTitles": [],
              "description": {"en": "Dex sample synopsis"},
              "status": "ongoing",
              "contentRating": "safe",
              "tags": []
            },
            "relationships": [{"id": "cov-1", "type": "cover_art", "attributes": {"fileName": "cover.jpg"}}]
          }],
          "total": 1
        }
        """

        private const val MANGADEX_SINGLE_JSON = """
        {
          "result": "ok",
          "response": "entity",
          "data": {
            "id": "11111111-1111-1111-1111-111111111111",
            "type": "manga",
            "attributes": {
              "title": {"en": "Dex Sample Work"},
              "altTitles": [],
              "description": {"en": "Dex sample synopsis"},
              "status": "ongoing",
              "contentRating": "safe",
              "tags": []
            },
            "relationships": [{"id": "cov-1", "type": "cover_art", "attributes": {"fileName": "cover.jpg"}}]
          }
        }
        """

        private const val MANGADEX_FEED_JSON = """
        {
          "result": "ok",
          "response": "collection",
          "data": [{
            "id": "22222222-2222-2222-2222-222222222222",
            "type": "chapter",
            "attributes": {
              "title": "Start",
              "volume": "1",
              "chapter": "1",
              "pages": 1,
              "translatedLanguage": "en",
              "publishAt": "2025-07-01T13:00:00+00:00",
              "readableAt": "2025-07-01T13:00:00+00:00"
            },
            "relationships": []
          }],
          "total": 1
        }
        """

        private const val MANGADEX_AT_HOME_JSON = """
        {
          "result": "ok",
          "baseUrl": "https://uploads.mangadex.org",
          "chapter": {
            "hash": "abc123",
            "data": ["page1.png"],
            "dataSaver": ["page1.png"]
          }
        }
        """

        private const val HITOMI_GALLERY_BLOCK_HTML = """
        <div class="dj">
          <a href="/doujinshi/sample-123456.html"><h1 class="lillie">Hitomi Sample Entry</h1></a>
          <div class="dj-img-cont"><picture><img src="//atn.gold-usergeneratedcontent.net/avifbigtn/1/cover.jpg"></picture></div>
          <div class="artist-list"><ul><li><a href="/artist/a.html">Sample Artist</a></li></ul></div>
        </div>
        """

        private const val HITOMI_GALLERY_JSON = """
        {
          "id": "123456",
          "title": "Hitomi Sample Entry",
          "japanese_title": null,
          "galleryurl": "/doujinshi/sample-123456.html",
          "type": "doujinshi",
          "language": "english",
          "language_localname": "English",
          "date": "2025-07-01 13:00:00-00",
          "artists": [{"artist": "sample artist", "url": "/artist/sample-all.html"}],
          "groups": [],
          "parodys": [],
          "characters": [],
          "tags": [{"tag": "blue sky", "male": "", "female": "1", "url": "/tag/female:blue%20sky-all.html"}],
          "languages": [{"galleryid": "123456", "name": "english", "url": "/index-english.html"}],
          "related": [],
          "files": [{"name": "001.jpg", "hash": "abcdef1234567890abcdef1234567890abcdef1234567890abcdef1234567890", "width": 800, "height": 1200, "hasavif": 1, "haswebp": 1, "hasjxl": 0}]
        }
        """

        private const val EHENTAI_LIST_HTML = """
        <html><body>
        <table class="itg glte">
          <tr>
            <td class="gl1e"><div><a href="https://e-hentai.org/g/100/abcdef/"><img src="https://ehgt.org/t/thumb.jpg" /></a></div></td>
            <td class="gl2e">
              <div class="glname"><a href="https://e-hentai.org/g/100/abcdef/"><span class="glink">EH Sample Gallery</span></a></div>
              <div class="gl3e"><div class="cn">Doujinshi</div></div>
            </td>
          </tr>
        </table>
        </body></html>
        """

        private const val EHENTAI_DETAIL_HTML = """
        <html><body>
        <div id="gd1"><div style="background:url(https://ehgt.org/t/cover.jpg)"></div></div>
        <h1 id="gn">EH Sample Gallery</h1>
        <h1 id="gj"></h1>
        <div id="gdc"><div class="cs">Doujinshi</div></div>
        <div id="gdn"><a href="#">eh_uploader</a></div>
        <div id="gdd"><table>
          <tr><td class="gdt1">Posted:</td><td class="gdt2">2025-07-01 13:00</td></tr>
          <tr><td class="gdt1">Length:</td><td class="gdt2">1 pages</td></tr>
        </table></div>
        <div id="taglist"><table><tr><td class="tc">artist:</td><td><div class="gt"><a href="#">eh_artist</a></div></td></tr></table></div>
        <div id="gdt"><div class="gdtl"><a href="https://e-hentai.org/s/00112233/100-1"><img alt="01" src="https://ehgt.org/t/1.jpg" /></a></div></div>
        </body></html>
        """

        private const val EHENTAI_READER_HTML = """
        <html><body>
        <div id="i3"><a onclick="return nl('1')"><img id="img" src="https://ehgt.org/i/page1.png" /></a></div>
        </body></html>
        """

        private const val RAWKUMA_LIST_HTML = """
        <html><body>
          <div id="search-results">
            <div>
              <a href="https://rawkuma.net/manga/rawkuma-sample/"><img src="https://rawkuma.net/cover.jpg" /></a>
              <h1>Rawkuma Sample</h1>
            </div>
          </div>
        </body></html>
        """

        private const val RAWKUMA_SEARCH_HTML = """
        <div class="search-card">
          <img src="https://rawkuma.net/cover.jpg" />
          <a class="text-base" href="/manga/rawkuma-sample/">Rawkuma Sample</a>
        </div>
        """

        private const val RAWKUMA_DETAIL_HTML = """
        <html><body class="postid-1">
        <h1 class="text-2xl">Rawkuma Sample</h1>
        <img class="object-cover wp-post-image" src="https://rawkuma.net/cover.jpg" />
        <div id="tabpanel-description"><div itemprop="description">Rawkuma description</div><a itemprop="genre">Action</a></div>
        <div class="space-y-2"><div><h4>Type</h4><div class="inline"><p>Manga</p></div></div></div>
        <div id="chapter-list" hx-get="https://rawkuma.net/wp-admin/admin-ajax.php?manga_id=1&page=1&action=chapter_list"></div>
        </body></html>
        """

        private const val RAWKUMA_CHAPTERS_HTML = """
        <html><body>
        <div id="chapter-list">
          <div data-chapter-number="1">
            <a href="https://rawkuma.net/manga/rawkuma-sample/chapter-1/">Chapter 1</a>
            <time datetime="2025-07-01T13:00:00Z">2025-07-01</time>
          </div>
        </div>
        </body></html>
        """

        private const val RAWKUMA_READER_HTML = """
        <html><body>
        <section data-image-data><img src="https://cdn.rawkuma.net/page1.png" /></section>
        </body></html>
        """

        private const val ELEVENTOON_LIST_HTML = """
        <html><body>
        <ul class="homelist">
          <li>
            <a data-id="999" href="https://11toon.com/bbs/board.php?bo_table=toons&is=999">
              <span class="homelist-thumb" style="background-image:url('https://11toon.com/thumb.jpg')"></span>
              <span class="homelist-title">11toon Sample</span>
            </a>
          </li>
        </ul>
        </body></html>
        """

        private const val ELEVENTOON_DETAIL_HTML = """
        <html><body>
        <h2 class="title">11toon Sample</h2>
        <img class="banner" src="https://11toon.com/banner.jpg" />
        <div class="publisher">Pub</div>
        <div class="genre-subtitle"><span class="genre-link">Action</span></div>
        <ul id="comic-episode-list">
          <li>
            <button class="episode" onclick="location.href='https://11toon.com/bbs/board.php?bo_table=toons&wr_id=1001&is=999'">
              <span class="episode-title">제1화</span>
              <span class="free-date">2025-07-01</span>
            </button>
          </li>
        </ul>
        </body></html>
        """

        private const val ELEVENTOON_READER_HTML = """
        <html><body>
        <script>var img_list = ["https://cdn.11toon.com/p1.png"];</script>
        </body></html>
        """

        private const val MANGAMURA_LIST_HTML = """
        <html><body>
        <div class="manga_list-sbs">
          <div class="item">
            <a class="manga-poster" href="/manga/mm-sample-1"><img data-src="https://mangamura.me/poster.jpg" /></a>
            <h3 class="manga-name"><a href="/manga/mm-sample-1">Mangamura Sample</a></h3>
          </div>
        </div>
        </body></html>
        """

        private const val MANGAMURA_SEARCH_HTML = """
        <html><body>
        <div class="manga_list-sbs">
          <div class="item">
            <a class="manga-poster" href="/manga/mm-sample-1" title="Mangamura Sample">
              <img data-src="https://mangamura.me/poster.jpg" src="https://mangamura.me/poster.jpg" alt="Mangamura Sample" />
              <span class="manga-name">Mangamura Sample</span>
            </a>
          </div>
        </div>
        </body></html>
        """

        private const val MANGAMURA_DETAIL_HTML = """
        <html><body>
        <div id="ani_detail" data-id="42">
          <h2 class="manga-name">Mangamura Sample</h2>
          <div class="manga-poster"><img src="https://mangamura.me/poster.jpg" /></div>
          <div class="anisc-info">
            <div class="item"><span class="item-head">Status:</span><span class="name">Ongoing</span></div>
          </div>
        </div>
        <ul id="ja-chaps">
          <li class="chapter" data-id="777" data-number="1"><a href="https://mangamura.me/read/mm-sample-1/ja/chapter-1"><span class="name">Chapter 1</span></a></li>
        </ul>
        </body></html>
        """

        private const val MANGAMURA_READ_HTML = """
        <html><body>
        <div data-reading-id="777"></div>
        </body></html>
        """

        private const val MANGAMURA_READER_HTML_ESCAPED =
            "<div class=\\\"container-reader-chapter\\\"><div><img data-url=\\\"https://cdn.mangamura.me/page1.png\\\" /></div></div>"
    }
}
