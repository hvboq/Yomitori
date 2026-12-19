package mihon.source.aidoku

import android.content.SharedPreferences
import androidx.preference.PreferenceScreen
import eu.kanade.tachiyomi.network.GET
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.interceptor.CloudflareInterceptor
import eu.kanade.tachiyomi.source.ConfigurableSource
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import eu.kanade.tachiyomi.source.model.UpdateStrategy
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.source.preferenceKey
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import logcat.LogPriority
import mihon.source.hitomi.HitomiSearchSuggestion
import okhttp3.Headers
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.Interceptor
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MediaType.Companion.toMediaTypeOrNull
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import rx.Observable
import tachiyomi.core.common.util.system.logcat
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.lang.ref.SoftReference
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

internal class AidokuHttpSource(
    val pkg: AixInstalledPackage,
    private val networkHelper: NetworkHelper,
    private val inlineCacheDir: File,
    private val prefsProvider: (String) -> SharedPreferences,
    canvasBackend: AidokuCanvasBackend = AndroidAidokuCanvasBackend(),
    baseHttpClient: OkHttpClient = networkHelper.client,
) : HttpSource(), ConfigurableSource {

    override val id: Long = pkg.sourceId
    override val name: String = pkg.name
    override val lang: String = pkg.effectiveLang

    val aidokuId: String get() = pkg.aidokuId
    val isPrimarilyNsfw: Boolean get() = pkg.isPrimarilyNsfw

    private val sharedPrefs: SharedPreferences by lazy {
        prefsProvider(preferenceKey())
    }

    internal val defaultsStore: AidokuDefaultsStore by lazy {
        AidokuDefaultsStore(
            backend = SharedPreferencesAidokuDefaultsBackend(
                prefs = sharedPrefs,
                manifest = pkg.manifest,
                settings = pkg.settings,
            ),
            manifest = pkg.manifest,
            settings = pkg.settings,
            deviceLanguage = Locale.getDefault().language.ifBlank { "en" },
        )
    }

    // Important: WASM `net` module uses base client WITHOUT `AidokuImageInterceptor`
    // so `get_image_request` / `process_page_image` never recurse into this source client.
    private val wasmNetClient: OkHttpClient = baseHttpClient

    private val notificationScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    internal val runtime: AidokuWasmRuntime by lazy {
        AidokuWasmRuntime(
            aidokuId = pkg.aidokuId,
            wasmFile = pkg.wasmFile,
            httpClient = wasmNetClient,
            defaultUserAgent = {
                headers["User-Agent"] ?: DEFAULT_USER_AGENT
            },
            defaultsStore = defaultsStore,
            canvasBackend = canvasBackend,
            maximumParallelRequests = pkg.manifest.config?.maximumParallelRequests ?: 8,
        )
    }

    private val imageInterceptor = AidokuImageInterceptor()
    private val rawPageCacheLock = Any()

    @Volatile
    private var lastProcessedRawPage: SoftReference<CachedRawPage>? = null

    override val client: OkHttpClient by lazy {
        val builder = baseHttpClient.newBuilder()
        val interceptors = builder.interceptors()
        val cfIndex = interceptors.indexOfFirst { it is CloudflareInterceptor }
        if (cfIndex >= 0) {
            interceptors.add(cfIndex, imageInterceptor)
        } else {
            interceptors.add(0, imageInterceptor)
        }
        builder.build()
    }

    private val suggestionsClient: AidokuSearchSuggestions? by lazy {
        val cfg = pkg.manifest.config?.searchSuggestions ?: return@lazy null
        AidokuSearchSuggestions(
            config = cfg,
            client = wasmNetClient,
            baseHeaders = { headers },
        )
    }

    val supportsSearchSuggestions: Boolean
        get() = suggestionsClient != null

    @Volatile
    private var cachedListings: List<AidokuListing>? = null

    @Volatile
    private var cachedDynamicBaseUrl: String? = null
    private val dynamicBaseUrlResolved = AtomicBoolean(false)

    override val baseUrl: String
        get() {
            val fromDefaults = (defaultsStore.getRaw("url") as? AidokuDefaultValue.Str)?.value
                ?.toHttpUrlOrNull()
                ?.toString()
                ?.trimEnd('/')
            if (fromDefaults != null) return fromDefaults
            val dynamic = cachedDynamicBaseUrl
            if (dynamic != null) return dynamic
            return pkg.baseUrl.trimEnd('/').ifBlank { "https://localhost.invalid" }
        }

    internal fun ensureDynamicBaseUrl(forceRefresh: Boolean = false): String {
        if (runtime.features.providesBaseUrl &&
            (forceRefresh || dynamicBaseUrlResolved.compareAndSet(false, true))
        ) {
            try {
                val resolved = runtime.getBaseUrl()
                    ?.trim()
                    ?.toHttpUrlOrNull()
                    ?.toString()
                    ?.trimEnd('/')
                if (resolved != null || forceRefresh) {
                    cachedDynamicBaseUrl = resolved
                }
            } catch (e: CancellationException) {
                if (!forceRefresh) dynamicBaseUrlResolved.set(false)
                throw e
            } catch (e: Exception) {
                if (!forceRefresh) dynamicBaseUrlResolved.set(false)
                logcat(LogPriority.WARN, e) { "Aidoku[$aidokuId] getBaseUrl failed" }
            }
        }
        return baseUrl
    }

    override fun headersBuilder(): Headers.Builder = Headers.Builder().apply {
        val ua = runCatching { networkHelper.defaultUserAgentProvider() }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?: DEFAULT_USER_AGENT
        add("User-Agent", ua)
    }

    override val supportsLatest: Boolean
        get() = cachedListings?.isNotEmpty()
            ?: (pkg.manifest.listings.orEmpty().isNotEmpty() || runtime.features.providesListings)

    override fun getSourcePreferences(): SharedPreferences = sharedPrefs

    override fun setupPreferenceScreen(screen: PreferenceScreen) {
        AidokuSettingsMapper.populatePreferenceScreen(
            screen = screen,
            manifest = pkg.manifest,
            settings = pkg.settings,
            defaultsStore = defaultsStore,
            prefs = sharedPrefs,
            onNotification = { notification ->
                notificationScope.launch {
                    if (runtime.features.handlesNotifications) {
                        try {
                            runtime.handleNotification(notification)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            logcat(LogPriority.WARN, e) {
                                "Aidoku[$aidokuId] notification '$notification' failed"
                            }
                        }
                    }
                    ensureDynamicBaseUrl(forceRefresh = true)
                }
            },
        )
    }

    override fun getFilterList(): FilterList {
        return AidokuFilterMapper.toMihonFilterList(
            defs = pkg.filters,
            listings = resolveListings(allowDynamicWasm = false),
        )
    }

    override suspend fun getPopularManga(page: Int): MangasPage = withContext(Dispatchers.IO) {
        ensureDynamicBaseUrl()
        val listings = resolveListings(allowDynamicWasm = true)
        val targetListing = when {
            listings.size > 1 -> {
                listings.firstOrNull {
                    it.id.contains("popular", ignoreCase = true) ||
                        it.id.contains("most-viewed", ignoreCase = true) ||
                        it.id.contains("most_viewed", ignoreCase = true) ||
                        it.name.contains("Popular", ignoreCase = true)
                } ?: listings.first()
            }
            listings.isNotEmpty() -> listings.first()
            else -> null
        }
        val res = if (targetListing != null && runtime.features.providesListings) {
            runtime.getMangaList(targetListing, page.coerceAtLeast(1))
        } else {
            runtime.getSearchMangaList(null, page.coerceAtLeast(1), emptyList())
        }
        toMangasPage(res)
    }

    override suspend fun getLatestUpdates(page: Int): MangasPage = withContext(Dispatchers.IO) {
        ensureDynamicBaseUrl()
        val listings = resolveListings(allowDynamicWasm = true)
        val targetListing = when {
            listings.size > 1 -> {
                listings.firstOrNull {
                    it.id.contains("latest", ignoreCase = true) ||
                        it.id.contains("recent", ignoreCase = true) ||
                        it.id.contains("new", ignoreCase = true) ||
                        it.id.contains("date_added", ignoreCase = true) ||
                        it.name.contains("Latest", ignoreCase = true) ||
                        it.name.contains("Recent", ignoreCase = true)
                } ?: listings[1]
            }
            listings.isNotEmpty() -> listings.first()
            else -> null
        }
        val res = if (targetListing != null && runtime.features.providesListings) {
            runtime.getMangaList(targetListing, page.coerceAtLeast(1))
        } else {
            runtime.getSearchMangaList(null, page.coerceAtLeast(1), emptyList())
        }
        toMangasPage(res)
    }

    override suspend fun getSearchManga(
        page: Int,
        query: String,
        filters: FilterList,
    ): MangasPage = withContext(Dispatchers.IO) {
        ensureDynamicBaseUrl()
        val trimmedQuery = query.trim()
        val hidesWhileSearching = pkg.manifest.config?.hidesFiltersWhileSearching == true
        val (selectedListing, filterValues) = AidokuFilterMapper.fromMihonFilterList(
            filters = filters,
            hasQuery = trimmedQuery.isNotEmpty(),
            hidesFiltersWhileSearching = hidesWhileSearching,
        )
        val res = if (trimmedQuery.isEmpty() && selectedListing != null && runtime.features.providesListings) {
            runtime.getMangaList(selectedListing, page.coerceAtLeast(1))
        } else {
            runtime.getSearchMangaList(
                query = trimmedQuery.takeIf { it.isNotEmpty() },
                page = page.coerceAtLeast(1),
                filters = filterValues,
            )
        }
        toMangasPage(res)
    }

    override suspend fun getMangaUpdate(
        manga: SManga,
        chapters: List<SChapter>,
        fetchDetails: Boolean,
        fetchChapters: Boolean,
    ): SMangaUpdate = withContext(Dispatchers.IO) {
        ensureDynamicBaseUrl()
        val input = AidokuManga(
            key = manga.url,
            title = manga.title,
            cover = manga.thumbnail_url,
            description = manga.description,
        )
        val updated = runtime.getMangaUpdate(
            manga = input,
            needsDetails = fetchDetails,
            needsChapters = fetchChapters,
        )
        val outManga = if (fetchDetails) {
            manga.copy().apply { populateSManga(this, updated) }
        } else {
            manga
        }
        val outChapters = if (fetchChapters) {
            updated.chapters.orEmpty().map { toSChapter(updated.key, it) }
        } else {
            chapters
        }
        SMangaUpdate(outManga, outChapters)
    }

    suspend fun getMangaDetails(manga: SManga): SManga = withContext(Dispatchers.IO) {
        ensureDynamicBaseUrl()
        val updated = runtime.getMangaUpdate(
            manga = AidokuManga(key = manga.url, title = manga.title),
            needsDetails = true,
            needsChapters = false,
        )
        manga.copy().apply { populateSManga(this, updated) }
    }

    suspend fun getChapterList(manga: SManga): List<SChapter> = withContext(Dispatchers.IO) {
        ensureDynamicBaseUrl()
        val updated = runtime.getMangaUpdate(
            manga = AidokuManga(key = manga.url, title = manga.title),
            needsDetails = false,
            needsChapters = true,
        )
        updated.chapters.orEmpty().map { toSChapter(updated.key, it) }
    }

    override suspend fun getPageList(chapter: SChapter): List<Page> = withContext(Dispatchers.IO) {
        ensureDynamicBaseUrl()
        val (mangaKey, chapterKey) = AidokuChapterKey.decode(chapter.url)
            ?: ("" to chapter.url)
        val inputManga = AidokuManga(key = mangaKey, title = "")
        val inputChapter = AidokuChapter(
            key = chapterKey,
            title = chapter.name,
            chapterNumber = chapter.chapter_number.takeIf { it >= 0f },
            dateUploaded = chapter.date_upload.takeIf { it > 0L }?.div(1000L),
            scanlators = chapter.scanlator?.takeIf { it.isNotBlank() }?.let { listOf(it) },
        )
        val (aidokuPages, inlineImages) = runtime.getPageList(inputManga, inputChapter)
        if (inlineImages.isNotEmpty() && !inlineCacheDir.exists()) {
            inlineCacheDir.mkdirs()
        }
        aidokuPages.mapIndexed { idx, p ->
            when (val content = p.content) {
                is AidokuPageContent.Url -> {
                    val rawUrl = content.url
                    val encoded = AidokuPageDescriptor.encodeUrl(rawUrl, content.context)
                    val imgUrl = when {
                        rawUrl.toHttpUrlOrNull() != null -> {
                            AidokuPageDescriptor.cacheKeyImageUrl(rawUrl, content.context)
                        }
                        runtime.features.providesImageRequests -> {
                            val urlDigest = sha256Hex(
                                "${pkg.sourceId}\u0000$mangaKey\u0000$chapterKey\u0000$rawUrl"
                                    .toByteArray(Charsets.UTF_8),
                            )
                            AidokuPageDescriptor.cacheKeyImageUrl(
                                "https://aidoku-request.invalid/resolve/${pkg.sourceId}/$urlDigest/$idx",
                                content.context,
                            )
                        }
                        else -> rawUrl
                    }
                    Page(index = idx, url = encoded, imageUrl = imgUrl)
                }
                is AidokuPageContent.Image -> {
                    val png = inlineImages[content.rid]
                    if (png != null) {
                        val token = "${sha256Hex(png)}_$idx"
                        val outFile = File(inlineCacheDir, "$token.png")
                        if (!outFile.exists()) {
                            writeInlineImageAtomic(outFile, png)
                            pruneInlineCacheDir(protectFile = outFile)
                        }
                        val inlineUrl = AidokuPageDescriptor.inlineImageUrl(token)
                        Page(index = idx, url = inlineUrl, imageUrl = inlineUrl)
                    } else {
                        Page(index = idx, url = "", imageUrl = null)
                    }
                }
                is AidokuPageContent.Text -> {
                    throw AidokuSourceException("Text-only Aidoku pages are not supported by image reader")
                }
                is AidokuPageContent.Zip -> {
                    throw AidokuSourceException("Zip page entries are not supported")
                }
            }
        }
    }

    override suspend fun getImageUrl(page: Page): String = withContext(Dispatchers.IO) {
        val (rawUrl, context) = AidokuPageDescriptor.decodeUrl(page.url)
        val candidate = if (rawUrl.isNotBlank()) rawUrl else page.imageUrl.orEmpty()
        val resolved = if (runtime.features.providesImageRequests) {
            try {
                val req = runtime.getImageRequest(candidate, context)
                req.url?.takeIf { it.isNotBlank() } ?: candidate
            } catch (e: AidokuSourceException) {
                if (e.errorCode != -2) throw e
                candidate
            }
        } else {
            candidate
        }
        AidokuPageDescriptor.cacheKeyImageUrl(resolved, context)
    }

    override fun imageRequest(page: Page): Request {
        val (decodedUrl, context) = AidokuPageDescriptor.decodeUrl(page.url)
        val rawUrl = decodedUrl.ifBlank { page.imageUrl.orEmpty() }
        val requestUrl = when {
            rawUrl.toHttpUrlOrNull() != null -> rawUrl
            page.imageUrl?.toHttpUrlOrNull() != null -> page.imageUrl!!
            else -> "https://aidoku-request.invalid/resolve/${page.index}"
        }
        return Request.Builder()
            .url(requestUrl)
            .headers(headers)
            .tag(AidokuPageImageTag::class.java, AidokuPageImageTag(rawUrl, context, isCover = false))
            .build()
    }

    suspend fun getSearchSuggestions(query: String): List<HitomiSearchSuggestion> {
        return suggestionsClient?.get(query).orEmpty()
    }

    @Deprecated("Use the suspend API instead", ReplaceWith("getPopularManga"))
    override fun fetchPopularManga(page: Int): Observable<MangasPage> = observableBlocking {
        getPopularManga(page)
    }

    @Deprecated("Use the suspend API instead", ReplaceWith("getLatestUpdates"))
    override fun fetchLatestUpdates(page: Int): Observable<MangasPage> = observableBlocking {
        getLatestUpdates(page)
    }

    @Deprecated("Use the suspend API instead", ReplaceWith("getSearchManga"))
    override fun fetchSearchManga(
        page: Int,
        query: String,
        filters: FilterList,
    ): Observable<MangasPage> = observableBlocking {
        getSearchManga(page, query, filters)
    }

    @Deprecated("Use the suspend API instead", ReplaceWith("getMangaDetails"))
    override fun fetchMangaDetails(manga: SManga): Observable<SManga> = observableBlocking {
        getMangaDetails(manga)
    }

    @Deprecated("Use the suspend API instead", ReplaceWith("getChapterList"))
    override fun fetchChapterList(manga: SManga): Observable<List<SChapter>> = observableBlocking {
        getChapterList(manga)
    }

    @Deprecated("Use the suspend API instead", ReplaceWith("getPageList"))
    override fun fetchPageList(chapter: SChapter): Observable<List<Page>> = observableBlocking {
        getPageList(chapter)
    }

    @Deprecated("Use the suspend API instead", ReplaceWith("getImageUrl"))
    override fun fetchImageUrl(page: Page): Observable<String> = observableBlocking {
        getImageUrl(page)
    }

    override fun getMangaUrl(manga: SManga): String {
        val candidate = manga.url
        if (candidate.startsWith("http://", ignoreCase = true) || candidate.startsWith("https://", ignoreCase = true)) {
            return candidate
        }
        val base = baseUrl.trimEnd('/')
        val path = if (candidate.startsWith('/')) candidate else "/$candidate"
        return "$base$path"
    }

    override fun getChapterUrl(chapter: SChapter): String {
        val (_, chKey) = AidokuChapterKey.decode(chapter.url) ?: ("" to chapter.url)
        if (chKey.startsWith("http://", ignoreCase = true) || chKey.startsWith("https://", ignoreCase = true)) {
            return chKey
        }
        val base = baseUrl.trimEnd('/')
        val path = if (chKey.startsWith('/')) chKey else "/$chKey"
        return "$base$path"
    }

    fun close() {
        notificationScope.cancel()
        synchronized(rawPageCacheLock) {
            lastProcessedRawPage = null
        }
        runtime.close()
    }

    private fun resolveListings(allowDynamicWasm: Boolean = true): List<AidokuListing> {
        cachedListings?.let { return it }
        val manifestListings = pkg.manifest.listings.orEmpty().map { entry ->
            AidokuListing(
                id = entry.id,
                name = entry.name,
                kind = AidokuListingKind.fromCode(entry.kind),
            )
        }
        if (manifestListings.isNotEmpty() || !runtime.features.dynamicListings) {
            cachedListings = manifestListings
            return manifestListings
        }
        if (!allowDynamicWasm) {
            return manifestListings
        }
        val dynamic = try {
            runtime.getListings()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logcat(LogPriority.WARN, e) { "Aidoku[$aidokuId] getListings failed transiently; leaving uncached" }
            return emptyList()
        }
        cachedListings = dynamic
        return dynamic
    }

    private fun toMangasPage(result: AidokuMangaPageResult): MangasPage {
        val list = result.entries.map { m ->
            SManga.create().apply { populateSManga(this, m) }
        }
        return MangasPage(list, result.hasNextPage)
    }

    private fun populateSManga(target: SManga, src: AidokuManga) {
        target.url = src.key
        target.title = src.title
        target.thumbnail_url = src.cover
        target.artist = src.artists?.takeIf { it.isNotEmpty() }?.joinToString(", ")
        target.author = src.authors?.takeIf { it.isNotEmpty() }?.joinToString(", ")
        target.description = src.description
        target.genre = src.tags?.takeIf { it.isNotEmpty() }?.joinToString(", ")
        target.status = when (src.status) {
            AidokuMangaStatus.ONGOING -> SManga.ONGOING
            AidokuMangaStatus.COMPLETED -> SManga.COMPLETED
            AidokuMangaStatus.CANCELLED -> SManga.CANCELLED
            AidokuMangaStatus.HIATUS -> SManga.ON_HIATUS
            AidokuMangaStatus.UNKNOWN -> SManga.UNKNOWN
        }
        target.update_strategy = when (src.updateStrategy) {
            AidokuUpdateStrategy.ALWAYS -> UpdateStrategy.ALWAYS_UPDATE
            AidokuUpdateStrategy.NEVER -> UpdateStrategy.ONLY_FETCH_ONCE
        }
        target.initialized =
            src.description != null || src.chapters != null || !src.tags.isNullOrEmpty() || !src.authors.isNullOrEmpty()
    }

    private fun toSChapter(mangaKey: String, src: AidokuChapter): SChapter {
        return SChapter.create().apply {
            url = AidokuChapterKey.encode(mangaKey, src.key)
            name = buildChapterTitle(src)
            chapter_number = src.chapterNumber ?: -1f
            date_upload = (src.dateUploaded ?: 0L).coerceAtLeast(0L) * 1000L
            scanlator = src.scanlators?.takeIf { it.isNotEmpty() }?.joinToString(", ")
        }
    }

    private fun buildChapterTitle(ch: AidokuChapter): String {
        val title = ch.title?.trim().orEmpty()
        val chNum = ch.chapterNumber
        val volNum = ch.volumeNumber
        val prefix = buildString {
            if (volNum != null) {
                append("Vol.")
                append(formatNumber(volNum))
                if (chNum != null) append(" ")
            }
            if (chNum != null) {
                append("Ch.")
                append(formatNumber(chNum))
            }
        }
        return when {
            prefix.isNotEmpty() && title.isNotEmpty() -> "$prefix - $title"
            title.isNotEmpty() -> title
            prefix.isNotEmpty() -> prefix
            else -> ch.key
        }
    }

    private fun formatNumber(v: Float): String {
        return if (v % 1f == 0f) v.toInt().toString() else v.toString()
    }

    private fun <T> observableBlocking(block: suspend () -> T): Observable<T> {
        return Observable.fromCallable {
            kotlinx.coroutines.runBlocking {
                block()
            }
        }
    }

    private inner class AidokuImageInterceptor : Interceptor {
        override fun intercept(chain: Interceptor.Chain): Response {
            val origRequest = chain.request()

            // 1. Inline canvas images returned directly by `get_page_list`
            AidokuPageDescriptor.extractInlineToken(origRequest)?.let { token ->
                val sanitized = token.replace(Regex("[^A-Za-z0-9_-]"), "")
                val file = File(inlineCacheDir, "$sanitized.png")
                if (!file.isFile) {
                    throw IOException("Missing inline Aidoku image $sanitized")
                }
                val bytes = file.readBytes()
                return Response.Builder()
                    .request(origRequest)
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "image/png")
                    .body(bytes.toResponseBody("image/png".toMediaType()))
                    .build()
            }

            val tag = origRequest.tag(AidokuPageImageTag::class.java)
            val pageTag = tag?.takeIf { !it.isCover }
            val isCover = pageTag == null
            val features = runtime.features

            var effectiveRequest = origRequest
            if (features.providesImageRequests) {
                val rawTargetUrl = pageTag?.rawUrl ?: tag?.rawUrl ?: origRequest.url.toString()
                val rawContext = pageTag?.context
                val imgReq = try {
                    runtime.getImageRequest(rawTargetUrl, rawContext)
                } catch (e: AidokuSourceException) {
                    if (e.errorCode == -2 || isCover) null else throw e
                }
                if (imgReq != null) {
                    val reqBuilder = origRequest.newBuilder()
                    imgReq.url?.takeIf { it.isNotBlank() }?.let { resolvedUrl ->
                        val parsed = resolvedUrl.toHttpUrlOrNull()
                            ?: throw AidokuSourceException("Invalid URL from get_image_request: $resolvedUrl")
                        reqBuilder.url(parsed)
                    }
                    for ((k, v) in imgReq.headers) {
                        if (!AidokuHostStore.isValidHeaderName(k)) continue
                        val sanitized = AidokuHostStore.sanitizeHeaderValue(k, v) ?: continue
                        reqBuilder.header(k, sanitized)
                    }
                    effectiveRequest = reqBuilder.build()
                }
            }

            if (effectiveRequest.url.host.equals("aidoku-request.invalid", ignoreCase = true)) {
                throw AidokuSourceException("Unresolved non-HTTP page URL: ${tag?.rawUrl}")
            }

            val shouldProcess = (pageTag != null && features.processesPages) || (isCover && features.processesCovers)
            if (!shouldProcess) {
                return chain.proceed(effectiveRequest)
            }

            // Full image bytes are required for Canvas descrambling/processing
            val requestNoRange = if (effectiveRequest.header("Range") != null) {
                effectiveRequest.newBuilder().removeHeader("Range").build()
            } else {
                effectiveRequest
            }

            val reqHeaders = HashMap<String, String>()
            for (i in 0 until requestNoRange.headers.size) {
                reqHeaders[requestNoRange.headers.name(i)] = requestNoRange.headers.value(i)
            }
            val requestUrlStr = requestNoRange.url.toString()
            val canReuseRawStrip = pageTag != null &&
                !pageTag.context.isNullOrEmpty() &&
                requestNoRange.method.equals("GET", ignoreCase = true)
            val headersFingerprint = if (canReuseRawStrip) {
                reqHeaders.entries.sortedBy { it.key.lowercase(Locale.ROOT) }
                    .joinToString("\n") { "${it.key.lowercase(Locale.ROOT)}=${it.value}" }
            } else {
                ""
            }
            val cachedHit = if (canReuseRawStrip) {
                synchronized(rawPageCacheLock) { lastProcessedRawPage?.get() }
                    ?.takeIf { it.url == requestUrlStr && it.headersFingerprint == headersFingerprint }
            } else {
                null
            }

            val statusCode: Int
            val respHeadersObj: Headers
            val respHeaders: Map<String, String>
            val rawBytes: ByteArray
            val passthroughResponse: Response?
            if (cachedHit != null) {
                statusCode = cachedHit.statusCode
                respHeadersObj = cachedHit.responseHeaders
                respHeaders = cachedHit.responseHeadersMap
                rawBytes = cachedHit.rawBytes
                passthroughResponse = Response.Builder()
                    .request(requestNoRange)
                    .protocol(Protocol.HTTP_1_1)
                    .code(statusCode)
                    .message("OK")
                    .headers(respHeadersObj)
                    .build()
            } else {
                val response = chain.proceed(requestNoRange)
                if (!response.isSuccessful) {
                    return response
                }
                if (isCover && tag == null) {
                    val ct = response.header("Content-Type")?.lowercase(Locale.ROOT).orEmpty()
                    if (ct.isNotEmpty() && !ct.startsWith("image/")) {
                        return response
                    }
                }

                val body = response.body
                rawBytes = try {
                    if (body.contentLength() > MAX_PROCESSED_IMAGE_BYTES) {
                        throw IOException("Processed image exceeds max byte limit")
                    }
                    readBoundedBytes(body.byteStream(), MAX_PROCESSED_IMAGE_BYTES)
                } catch (t: Throwable) {
                    response.close()
                    throw t
                }
                response.close()

                statusCode = response.code
                respHeadersObj = response.headers
                val map = HashMap<String, String>(respHeadersObj.size)
                for (i in 0 until respHeadersObj.size) {
                    map[respHeadersObj.name(i)] = respHeadersObj.value(i)
                }
                respHeaders = map
                passthroughResponse = response
                if (canReuseRawStrip && rawBytes.size <= MAX_CACHED_RAW_PAGE_BYTES) {
                    synchronized(rawPageCacheLock) {
                        lastProcessedRawPage = SoftReference(
                            CachedRawPage(
                                url = requestUrlStr,
                                headersFingerprint = headersFingerprint,
                                statusCode = statusCode,
                                responseHeaders = respHeadersObj,
                                responseHeadersMap = respHeaders,
                                rawBytes = rawBytes,
                            ),
                        )
                    }
                }
            }

            val processed = try {
                if (pageTag != null) {
                    runtime.processPageImage(
                        statusCode = statusCode,
                        responseHeaders = respHeaders,
                        requestUrl = requestUrlStr,
                        requestHeaders = reqHeaders,
                        imageBytes = rawBytes,
                        context = pageTag.context,
                    )
                } else {
                    runtime.processCoverImage(
                        statusCode = statusCode,
                        responseHeaders = respHeaders,
                        requestUrl = requestUrlStr,
                        requestHeaders = reqHeaders,
                        imageBytes = rawBytes,
                    )
                }
            } catch (e: AidokuSourceException) {
                // Error code -2 means UNIMPLEMENTED (e.g. a source with processes_pages doesn't touch this image)
                if (e.errorCode == -2) {
                    val passthroughMime = respHeadersObj["Content-Type"] ?: "image/jpeg"
                    val mediaType = passthroughMime.toMediaTypeOrNull() ?: "image/jpeg".toMediaType()
                    return passthroughResponse.newBuilder()
                        .body(rawBytes.toResponseBody(mediaType))
                        .build()
                }
                throw e
            }

            val processedMediaType = processed.mimeType.toMediaTypeOrNull() ?: "image/jpeg".toMediaType()
            return passthroughResponse.newBuilder()
                .removeHeader("Content-Encoding")
                .header("Content-Length", processed.bytes.size.toString())
                .header("Content-Type", processed.mimeType)
                .body(processed.bytes.toResponseBody(processedMediaType))
                .build()
        }
    }

    private class CachedRawPage(
        val url: String,
        val headersFingerprint: String,
        val statusCode: Int,
        val responseHeaders: Headers,
        val responseHeadersMap: Map<String, String>,
        val rawBytes: ByteArray,
    )

    private fun readBoundedBytes(stream: java.io.InputStream, limit: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(16 * 1024)
        var total = 0
        while (true) {
            val read = stream.read(buf)
            if (read == -1) break
            total += read
            if (total > limit) {
                throw IOException("Image exceeds maximum byte limit ($limit)")
            }
            out.write(buf, 0, read)
        }
        return out.toByteArray()
    }

    private fun sha256Hex(bytes: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256").digest(bytes)
        return digest.take(12).joinToString("") { "%02x".format(it) }
    }

    private fun writeInlineImageAtomic(outFile: File, png: ByteArray) {
        val tmpFile = File(inlineCacheDir, "${outFile.name}.${System.nanoTime()}.tmp")
        try {
            tmpFile.writeBytes(png)
            try {
                Files.move(
                    tmpFile.toPath(),
                    outFile.toPath(),
                    StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING,
                )
            } catch (_: Exception) {
                Files.move(
                    tmpFile.toPath(),
                    outFile.toPath(),
                    StandardCopyOption.REPLACE_EXISTING,
                )
            }
        } finally {
            tmpFile.delete()
        }
    }

    private fun pruneInlineCacheDir(protectFile: File) {
        val entries = inlineCacheDir.listFiles()
            ?.filter { it.isFile && !it.name.endsWith(".tmp") && it.absolutePath != protectFile.absolutePath }
            ?.sortedBy { it.lastModified() }
            ?: return
        var totalBytes = (if (protectFile.isFile) protectFile.length() else 0L) + entries.sumOf { it.length() }
        var totalFiles = (if (protectFile.isFile) 1 else 0) + entries.size
        for (candidate in entries) {
            if (totalFiles <= MAX_INLINE_CACHE_FILES && totalBytes <= MAX_INLINE_CACHE_BYTES) break
            val len = candidate.length()
            if (candidate.delete()) {
                totalFiles--
                totalBytes = (totalBytes - len).coerceAtLeast(0L)
            }
        }
    }

    companion object {
        private const val DEFAULT_USER_AGENT =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
                "(KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
        private const val MAX_PROCESSED_IMAGE_BYTES = 32 * 1024 * 1024
        private const val MAX_CACHED_RAW_PAGE_BYTES = 24 * 1024 * 1024
        private const val MAX_INLINE_CACHE_FILES = 256
        private const val MAX_INLINE_CACHE_BYTES = 64L * 1024 * 1024
    }
}
