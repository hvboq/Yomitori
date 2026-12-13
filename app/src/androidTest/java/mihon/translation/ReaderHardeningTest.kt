package eu.kanade.tachiyomi.ui.reader.loader

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.jakewharton.disklrucache.DiskLruCache
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.model.InsertPage
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.Headers
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Isolated real-ART regression tests for Wave 4 reader hardening:
 * OnlineTranslatedPageLoader withPageOperation (explicitlyStopped + PARTIAL cleanup + Webtoon
 * non-selected owned page), InsertPage cache retain & eviction retry recovery, HttpPageLoader
 * ChapterCache eviction re-download, and stale originalPreview clearing on page switch.
 */
@RunWith(AndroidJUnit4::class)
class ReaderHardeningTest {

    @Test(timeout = 60_000)
    fun withPageOperationBlocksAutoRetranslateAndClearsStalePartialBadge(): Unit = runBlocking {
        withReaderFixture { f ->
            val calls = AtomicInteger(0)
            val session = f.session(count = 2) { _, _ ->
                calls.incrementAndGet()
                PageTranslator.SinglePageOutcome(PageTranslator.SinglePageResult.PARTIAL, displayChanged = true)
            }
            val page0 = session.pages[0]
            val page1 = session.pages[1]
            val load0 = launch(Dispatchers.IO) { session.loader.loadPage(page0) }
            val load1 = launch(Dispatchers.IO) { session.loader.loadPage(page1) }
            try {
                awaitReady(page0)
                awaitReady(page1)

                session.loader.select(page0, translate = true)
                awaitTerminal(session.loader, 0)
                assertEquals(1, calls.get())
                assertEquals(PageTranslator.SinglePageResult.PARTIAL, session.loader.progress.value?.result)

                // User restores original via withPageOperation -> must suppress auto-retranslate and clear PARTIAL.
                assertTrue(session.loader.withPageOperation(page0) { true })

                session.loader.select(page1, translate = false)
                delay(150)
                session.loader.select(page0, translate = true)
                delay(200)

                assertEquals("RESTORE_ORIGINAL_MUST_NOT_AUTO_RETRANSLATE", 1, calls.get())
                assertNull("STALE_PARTIAL_BADGE_MUST_NOT_RESURRECT", session.loader.progress.value)
            } finally {
                load0.cancelAndJoin()
                load1.cancelAndJoin()
            }
        }
    }

    @Test(timeout = 60_000)
    fun withPageOperationAllowsWebtoonNonSelectedOwnedPageAndStillRejectsAfterHandoff(): Unit = runBlocking {
        withReaderFixture { f ->
            val session = f.session(count = 2) { _, _ ->
                PageTranslator.SinglePageOutcome(PageTranslator.SinglePageResult.TRANSLATED, displayChanged = true)
            }
            val page0 = session.pages[0]
            val page1 = session.pages[1]
            val load0 = launch(Dispatchers.IO) { session.loader.loadPage(page0) }
            val load1 = launch(Dispatchers.IO) { session.loader.loadPage(page1) }
            try {
                awaitReady(page0)
                awaitReady(page1)

                // Capture page0, then select page1 (simulating Webtoon where page0 and page1 are both visible
                // and findLastEndVisibleItemPosition selected page1).
                session.loader.select(page0, translate = false)
                withTimeout(5_000) { while (session.loader.resolvePage(page0) == null) delay(10) }
                session.loader.select(page1, translate = false)
                withTimeout(5_000) { while (session.loader.resolvePage(page1) == null) delay(10) }

                assertTrue(
                    "WEBTOON_UPPER_VISIBLE_PAGE_OPERATION_MUST_SUCCEED",
                    session.loader.withPageOperation(page0) { true },
                )

                // After chapter handoff (`keepSelection = false`), operations must still be rejected.
                session.loader.stopAndJoin(keepSelection = false)
                assertFalse(
                    "HANDOFF_STILL_REJECTS_OPERATION",
                    session.loader.withPageOperation(page0) { true },
                )
            } finally {
                load0.cancelAndJoin()
                load1.cancelAndJoin()
            }
        }
    }

    @Test(timeout = 60_000)
    fun insertPageRetainsCapturedOnlineCacheAndRecoversRetryAfterEviction(): Unit = runBlocking {
        withReaderFixture { f ->
            val session = f.session(count = 1) { _, _ ->
                PageTranslator.SinglePageOutcome(PageTranslator.SinglePageResult.TRANSLATED, displayChanged = false)
            }
            val page0 = session.pages[0]
            val load0 = launch(Dispatchers.IO) { session.loader.loadPage(page0) }
            try {
                awaitReady(page0)
                session.loader.select(page0, translate = false)
                withTimeout(5_000) { while (session.loader.resolvePage(page0) == null) delay(10) }
                val stored = requireNotNull(session.loader.resolvePage(page0))
                val requestsBeforeInsert = session.imageRequests.size

                // Clear ChapterCache, then load InsertPage(page0): must pin OnlinePageCache without HTTP!
                session.chapterCache.clear()
                val insert = InsertPage(page0)
                val loadInsert = launch(Dispatchers.IO) { session.loader.loadPage(insert) }
                try {
                    delay(150)
                    assertEquals("INSERT_PAGE_STAYS_READY_OFFLINE", Page.State.Ready, insert.status)
                    assertEquals(
                        "INSERT_PAGE_USES_CACHED_AUTHORITY_NO_HTTP",
                        requestsBeforeInsert,
                        session.imageRequests.size,
                    )
                } finally {
                    loadInsert.cancelAndJoin()
                }

                // Evict OnlinePageCache entry while originalPreview is active, then retry InsertPage.
                page0.showOriginalPreview { ByteArrayInputStream(byteArrayOf(1, 2, 3)) }
                assertTrue(page0.isOriginalPreview)
                session.loader.stopAndJoin(keepSelection = false)
                File(requireNotNull(stored.chapterDir.uri.path)).deleteRecursively()
                insert.status = Page.State.Error(IllegalStateException("Evicted"))

                session.loader.retryPage(insert)
                withTimeout(10_000) {
                    insert.statusFlow.first { it == Page.State.Ready }
                }
                assertFalse("RETRY_CLEARS_STALE_ORIGINAL_PREVIEW", page0.isOriginalPreview)
                assertNull("RETRY_CLEARS_EXPIRED_URI", page0.uri)
                val recoveredBytes = requireNotNull(insert.displayStream).invoke().use { it.readBytes() }
                assertArrayEquals("INSERT_DISPLAY_STREAM_RECOVERED", f.original(0), recoveredBytes)
            } finally {
                load0.cancelAndJoin()
            }
        }
    }

    @Test(timeout = 60_000)
    fun ensurePageRedownloadsWhenChapterCacheEvictsReadyPage(): Unit = runBlocking {
        withReaderFixture { f ->
            val calls = AtomicInteger(0)
            val session = f.session(count = 1) { _, _ ->
                calls.incrementAndGet()
                PageTranslator.SinglePageOutcome(PageTranslator.SinglePageResult.TRANSLATED, displayChanged = false)
            }
            val page0 = session.pages[0]
            val load0 = launch(Dispatchers.IO) { session.loader.loadPage(page0) }
            try {
                awaitReady(page0)
                assertEquals(1, session.imageRequests.size)

                // Evict ChapterCache while page0.status is still Ready!
                session.chapterCache.clear()
                assertEquals(Page.State.Ready, page0.status)

                session.loader.select(page0, translate = true)
                val progress = awaitTerminal(session.loader, 0)
                assertEquals("REDOWNLOADED_AND_TRANSLATED", OnlineTranslatedPageLoader.Stage.FINISHED, progress.stage)
                assertEquals(PageTranslator.SinglePageResult.TRANSLATED, progress.result)
                assertEquals(1, calls.get())
                assertTrue("CHAPTER_CACHE_MISS_TRIGGERED_REDOWNLOAD", session.imageRequests.size >= 2)
            } finally {
                load0.cancelAndJoin()
            }
        }
    }

    @Test(timeout = 60_000)
    fun pageSwitchDuringTranslationStillClearsOriginalPreviewWhenOutputChanges(): Unit = runBlocking {
        withReaderFixture { f ->
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val newBytes = f.encoded(Color.MAGENTA)
            val session = f.session(count = 2) { _, stored ->
                entered.complete(Unit)
                withContext(NonCancellable) {
                    release.await()
                    stored.pageFile.openOutputStream().use { it.write(newBytes) }
                }
                PageTranslator.SinglePageOutcome(PageTranslator.SinglePageResult.TRANSLATED, displayChanged = true)
            }
            val page0 = session.pages[0]
            val page1 = session.pages[1]
            val load0 = launch(Dispatchers.IO) { session.loader.loadPage(page0) }
            val load1 = launch(Dispatchers.IO) { session.loader.loadPage(page1) }
            try {
                awaitReady(page0)
                awaitReady(page1)

                session.loader.select(page0, translate = false)
                withTimeout(5_000) { while (session.loader.resolvePage(page0) == null) delay(10) }
                page0.showOriginalPreview { ByteArrayInputStream(f.original(0)) }
                assertTrue(page0.isOriginalPreview)

                session.loader.select(page0, translate = true)
                withTimeout(5_000) { entered.await() }
                // Switch away to page1 while page0's translation is finishing with modified bytes.
                session.loader.select(page1, translate = false)
                release.complete(Unit)
                withTimeout(5_000) { while (page0.isOriginalPreview) delay(10) }
                assertFalse("CHANGED_BYTES_CLEAR_STALE_ORIGINAL_PREVIEW", page0.isOriginalPreview)
                val visibleBytes = requireNotNull(page0.displayStream).invoke().use { it.readBytes() }
                assertNotNull(visibleBytes)
                assertArrayEquals("DISPLAY_SHOWS_NEW_TRANSLATION", newBytes, visibleBytes)
            } finally {
                release.complete(Unit)
                load0.cancelAndJoin()
                load1.cancelAndJoin()
            }
        }
    }

    private suspend fun awaitReady(page: ReaderPage) {
        val state = withTimeout(5_000) {
            page.statusFlow.first { it == Page.State.Ready || it is Page.State.Error }
        }
        assertEquals(Page.State.Ready, state)
    }

    private suspend fun awaitTerminal(
        loader: OnlineTranslatedPageLoader,
        pageIndex: Int,
    ): OnlineTranslatedPageLoader.Progress = withTimeout(10_000) {
        checkNotNull(
            loader.progress.first {
                it != null && it.pageIndex == pageIndex &&
                    (
                        it.stage == OnlineTranslatedPageLoader.Stage.FINISHED ||
                            it.stage == OnlineTranslatedPageLoader.Stage.FAILED
                        )
            },
        )
    }

    private suspend fun withReaderFixture(block: suspend (ReaderHardeningFixture) -> Unit) {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val fixture = ReaderHardeningFixture(target)
        var failure: Throwable? = null
        try {
            block(fixture)
        } catch (error: Throwable) {
            failure = error
        } finally {
            withContext(NonCancellable) {
                try {
                    fixture.close()
                } catch (cleanup: Throwable) {
                    if (failure == null) failure = cleanup else failure!!.addSuppressed(cleanup)
                }
            }
        }
        failure?.let { throw it }
    }
}

private class ReaderHardeningFixture(target: Context) {
    private val root = File(target.cacheDir.canonicalFile, "reader-hardening-${UUID.randomUUID()}").apply {
        check(mkdir())
    }
    private val privateCache = File(root, "cache").apply { check(mkdir()) }
    val context: Context = object : ContextWrapper(target) {
        override fun getCacheDir(): File = privateCache
    }
    private val loaders = mutableListOf<OnlineTranslatedPageLoader>()
    private val caches = mutableListOf<ChapterCache>()
    private val clients = mutableListOf<OkHttpClient>()
    private val chapters = mutableListOf<ReaderChapter>()

    class Session(
        val loader: OnlineTranslatedPageLoader,
        val pages: List<ReaderPage>,
        val chapterCache: ChapterCache,
        val imageRequests: CopyOnWriteArrayList<Int>,
    )

    fun encoded(color: Int): ByteArray {
        val bitmap = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        return try {
            bitmap.eraseColor(color)
            ByteArrayOutputStream().use { out ->
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
                out.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    fun original(index: Int): ByteArray = encoded(Color.rgb(220 - index * 10, 230, 240))

    suspend fun session(
        count: Int,
        translate: suspend (Int, OnlineTranslatedPageLoader.StoredPage) -> PageTranslator.SinglePageOutcome,
    ): Session {
        val requests = CopyOnWriteArrayList<Int>()
        val nonce = UUID.randomUUID().toString()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            val index = request.url.pathSegments.last().removeSuffix(".png").toInt()
            requests += index
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(original(index).toResponseBody("image/png".toMediaType()))
                .build()
        }.build()
        clients += client

        val source = object : HttpSource() {
            override val id = 8_900_001L
            override val name = "Reader Hardening $nonce"
            override val lang = "ja"
            override val supportsLatest = false
            override val baseUrl = "https://reader-hardening.invalid"
            override val client = client
            override fun headersBuilder(): Headers.Builder = Headers.Builder()
            override suspend fun getPageList(chapter: SChapter): List<Page> = (0 until count).map { idx ->
                Page(idx, "/p/$idx", "$baseUrl/$nonce/$idx.png")
            }
        }
        val manga = Manga.create().copy(
            id = 8_900_002L,
            source = source.id,
            title = "Reader Hardening Manga",
            url = "/m/$nonce",
        )
        val chapter = ReaderChapter(
            Chapter.create().copy(
                id = 8_900_003L,
                mangaId = manga.id,
                url = "/c/$nonce",
                name = "Ch 1",
            ),
        )
        chapters += chapter
        val chapterCache = ChapterCache(context, Json).also(caches::add)
        val httpLoader = HttpPageLoader(chapter, source, chapterCache)
        val onlineCache = OnlinePageCache(context)
        var pageList: List<ReaderPage> = emptyList()
        val loader = OnlineTranslatedPageLoader(
            delegate = httpLoader,
            chapter = chapter,
            manga = manga,
            context = context,
            cache = onlineCache,
            translate = { stored ->
                val idx = pageList.indexOfFirst { it.uri == stored.pageFile.uri }.coerceAtLeast(0)
                translate(idx, stored)
            },
        ).also(loaders::add)
        chapter.pageLoader = loader
        pageList = loader.getPages()
        chapter.state = ReaderChapter.State.Loaded(pageList)
        return Session(loader, pageList, chapterCache, requests)
    }

    suspend fun close() {
        for (loader in loaders) loader.stopAndJoin()
        chapters.forEach { it.state = ReaderChapter.State.Wait }
        loaders.forEach(PageLoader::recycle)
        clients.forEach { it.dispatcher.cancelAll() }
        caches.forEach {
            val field = ChapterCache::class.java.getDeclaredField("diskCache").apply { isAccessible = true }
            (field.get(it) as DiskLruCache).close()
        }
        clients.forEach {
            it.connectionPool.evictAll()
            it.dispatcher.executorService.shutdown()
        }
        root.deleteRecursively()
    }
}
