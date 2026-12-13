package mihon.translation

import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.withTimeout
import mihon.source.hitomi.HitomiSource
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import okhttp3.Headers
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.Closeable
import java.util.UUID
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * One explicitly selected real page, with the production Hitomi parser, routing and TLS transport.
 * The reader/gallery path remains RAM-only; persisted manga/chapter rows use the scope's UUID.
 * Image budgets count interceptor entries, not physical HTTP requests or metadata requests.
 */
internal class NativeHitomiReaderSource(
    private val hitomi: HitomiSource,
    uuid: UUID,
    private val readerPath: String,
    val selectedPageNumber: Int,
) : HttpSource(), Closeable {
    override val name = "Online reader Hitomi fixture $uuid"
    override val lang = "ja"
    override val supportsLatest = false
    override val baseUrl = hitomi.baseUrl
    private val budget = HitomiOemRequestBudget()
    private val ownedDispatcher = Dispatcher()
    private val ownedPool = ConnectionPool()
    override val client: OkHttpClient = hitomi.client.newBuilder()
        .dispatcher(ownedDispatcher)
        .connectionPool(ownedPool)
        .cache(null)
        .callTimeout(20, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .addInterceptor(budget.application)
        .addNetworkInterceptor(budget.network)
        .build()
    private val pageLists = AtomicInteger()
    private val imageUrls = AtomicInteger()
    private val imageRequests = AtomicInteger()
    private var selectedDescriptor: String? = null
    private val resolvedUrls = mutableSetOf<String>()

    @Volatile
    private var closed = false
    private var closeVerified = false

    init {
        check(readerPath.matches(Regex("/reader/[1-9][0-9]{0,17}\\.html"))) { "EXPLICIT_RELATIVE_READER_REQUIRED" }
        check(selectedPageNumber in 1..3) { "EXPLICIT_FRONT_PAGE_REQUIRED" }
    }

    override fun headersBuilder(): Headers.Builder = hitomi.headers.newBuilder()

    override suspend fun getPageList(chapter: SChapter): List<Page> {
        check(!closed && chapter.url == "/chapter" && pageLists.incrementAndGet() == 1) {
            "ONE_REAL_PAGE_LIST_DELEGATION_REQUIRED"
        }
        val original = SChapter.create().apply { url = readerPath }
        val pages = withTimeout(15_000) { hitomi.getPageList(original) }
        val selected = checkNotNull(pages.getOrNull(selectedPageNumber - 1)) { "SELECTED_FRONT_PAGE_MISSING" }
        check(selected.url.substringAfterLast('.') in setOf("avif", "webp")) { "NATURAL_HITOMI_FORMAT_REQUIRED" }
        selectedDescriptor = selected.url
        return listOf(Page(0, selected.url))
    }

    override suspend fun getImageUrl(page: Page): String {
        check(!closed && page.index == 0 && page.url == selectedDescriptor && imageUrls.incrementAndGet() <= 4) {
            "SINGLE_SELECTED_IMAGE_RESOLUTION_REQUIRED"
        }
        return withTimeout(15_000) {
            hitomi.getImageUrl(page)
        }.also { synchronized(resolvedUrls) { resolvedUrls += it } }
    }

    override fun imageRequest(page: Page): Request {
        check(
            !closed && page.index == 0 && page.url == selectedDescriptor &&
                synchronized(resolvedUrls) { page.imageUrl in resolvedUrls } && imageRequests.incrementAndGet() <= 4,
        ) { "SINGLE_SELECTED_IMAGE_REQUEST_REQUIRED" }
        return super.imageRequest(page)
    }

    val observationCount: Int get() = pageLists.get() + imageUrls.get() + imageRequests.get() +
        budget.applicationAttempts.get() + budget.networkExchanges.get()

    val naturalFormat: String get() = checkNotNull(selectedDescriptor).substringAfterLast('.')

    fun evidence(): JSONObject = JSONObject()
        .put("pageListCalls", pageLists.get()).put("imageUrlCalls", imageUrls.get())
        .put("imageRequestCalls", imageRequests.get()).put(
            "selectedPageCount",
            if (selectedDescriptor !=
                null
            ) {
                1
            } else {
                0
            },
        )
        .put("applicationInterceptorEntries", budget.applicationAttempts.get())
        .put("networkInterceptorEntries", budget.networkExchanges.get()).put("bodyBytesRead", budget.bytesRead.get())
        .put("metadataHttpAttempts", JSONObject.NULL).put("routingHttpAttempts", JSONObject.NULL)
        .put("physicalHttpAttemptsMeasured", false)
        .put("ownedImageClientClosed", closeVerified)
        .put(
            "imageBudget",
            JSONObject().put("maxSelectedPages", 1).put("maxImageBytes", MAX_IMAGE_BYTES)
                .put("maxTotalBodyBytes", 96L * 1024 * 1024).put("maxApplicationInterceptorEntries", 20)
                .put("maxNetworkInterceptorEntries", 20).put("maxImageResolutionCalls", 4)
                .put("maxImageRequestCalls", 4).put("wallBudgetMs", 120_000).put("callTimeoutMs", 20_000)
                .put("readTimeoutMs", 15_000).put("metadataDelegateTimeoutMs", 15_000)
                .put("metadataProductionBodyLimitBytes", 100_000_000),
        )

    override fun getMangaUrl(manga: SManga) = "https://example.invalid/neutral-audit"
    override fun getChapterUrl(chapter: SChapter) = "https://example.invalid/neutral-audit"
    override suspend fun getPopularManga(page: Int): MangasPage = error("UNSUPPORTED_AUDIT_OPERATION")
    override suspend fun getLatestUpdates(page: Int): MangasPage = error("UNSUPPORTED_AUDIT_OPERATION")
    override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage =
        error("UNSUPPORTED_AUDIT_OPERATION")
    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = error("UNSUPPORTED_AUDIT_OPERATION")

    override fun close() {
        closed = true
        budget.cancelOwnedCalls()
        ownedDispatcher.cancelAll()
        ownedPool.evictAll()
        ownedDispatcher.executorService.shutdown()
        check(ownedDispatcher.executorService.awaitTermination(5, TimeUnit.SECONDS)) {
            "OWNED_IMAGE_CLIENT_NOT_STOPPED"
        }
        check(ownedDispatcher.runningCallsCount() == 0 && ownedDispatcher.queuedCallsCount() == 0)
        check(ownedPool.connectionCount() == 0)
        budget.requireClosed()
        closeVerified = true
    }

    companion object {
        const val MAX_IMAGE_BYTES = HitomiOemRequestBudget.MAX_IMAGE_BYTES
    }
}
