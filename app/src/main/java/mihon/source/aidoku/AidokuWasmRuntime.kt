package mihon.source.aidoku

import com.dylibso.chicory.runtime.ByteArrayMemory
import com.dylibso.chicory.runtime.ExportFunction
import com.dylibso.chicory.runtime.HostFunction
import com.dylibso.chicory.runtime.Instance
import com.dylibso.chicory.runtime.Memory
import com.dylibso.chicory.runtime.Store
import com.dylibso.chicory.wasm.ChicoryException
import com.dylibso.chicory.wasm.Parser
import com.dylibso.chicory.wasm.WasmModule
import com.dylibso.chicory.wasm.types.ExternalType
import com.dylibso.chicory.wasm.types.FunctionType
import com.dylibso.chicory.wasm.types.MemoryLimits
import com.dylibso.chicory.wasm.types.ValType
import com.dylibso.chicory.wasm.types.Value
import kotlinx.coroutines.CancellationException
import logcat.LogPriority
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import org.jsoup.Jsoup
import org.jsoup.nodes.Comment
import org.jsoup.nodes.DataNode
import org.jsoup.nodes.Document
import org.jsoup.nodes.Element
import org.jsoup.nodes.Node
import org.jsoup.nodes.TextNode
import org.jsoup.select.Elements
import org.jsoup.select.Selector
import tachiyomi.core.common.util.system.logcat
import java.io.File
import java.io.IOException
import java.util.concurrent.Callable
import java.util.concurrent.Future
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.ThreadFactory
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import org.jsoup.parser.Parser as JsoupParser

internal class AidokuSourceException(
    message: String,
    val errorCode: Int? = null,
    cause: Throwable? = null,
) : IOException(message, cause)

internal data class AidokuSourceFeatures(
    val providesListings: Boolean,
    val providesHome: Boolean,
    val dynamicFilters: Boolean,
    val dynamicSettings: Boolean,
    val dynamicListings: Boolean,
    val processesPages: Boolean,
    val processesCovers: Boolean,
    val providesImageRequests: Boolean,
    val providesPageDescriptions: Boolean,
    val providesAlternateCovers: Boolean,
    val providesBaseUrl: Boolean,
    val handlesNotifications: Boolean,
    val handlesDeepLinks: Boolean,
    val handlesBasicLogin: Boolean,
    val handlesWebLogin: Boolean,
    val handlesMigration: Boolean,
)

internal data class AidokuProcessedImageResult(
    val mimeType: String,
    val bytes: ByteArray,
)

internal class AidokuWasmAbortException(message: String) : RuntimeException(message)

/**
 * Pure-JVM WebAssembly runner (via Chicory) executing Aidoku v0.7+ (`aidoku-rs`) `.wasm` modules.
 */
internal class AidokuWasmRuntime(
    private val aidokuId: String,
    private val wasmFile: File,
    private val httpClient: OkHttpClient,
    private val defaultUserAgent: () -> String,
    private val defaultsStore: AidokuDefaultsStore,
    private val canvasBackend: AidokuCanvasBackend,
    private val maximumParallelRequests: Int = 4,
    private val onPartialResult: ((ByteArray) -> Unit)? = null,
) {
    private val lock = ReentrantLock(true)
    private val hostStore = AidokuHostStore(
        httpClient = httpClient,
        defaultUserAgent = defaultUserAgent,
        defaults = defaultsStore,
        canvasBackend = canvasBackend,
    )
    private val parallelThreads = maximumParallelRequests.coerceIn(1, 12)
    private val parallelExecutor = ThreadPoolExecutor(
        parallelThreads,
        parallelThreads,
        60L,
        TimeUnit.SECONDS,
        LinkedBlockingQueue(),
        ThreadFactory { r ->
            Thread(r, "aidoku-net-$aidokuId").apply { isDaemon = true }
        },
    ).apply {
        allowCoreThreadTimeOut(true)
    }

    @Volatile
    private var cachedModule: WasmModule? = null

    @Volatile
    private var cachedFeatures: AidokuSourceFeatures? = null

    @Volatile
    private var instance: Instance? = null

    @Volatile
    private var needsReset = false

    @Volatile
    private var lastAbortMessage: String? = null

    @Volatile
    private var closed = false
    private val moduleLock = Any()

    val features: AidokuSourceFeatures
        get() {
            cachedFeatures?.let { return it }
            val module = loadModule()
            return computeFeatures(module).also { cachedFeatures = it }
        }

    fun cancelInFlightNetworkCalls() {
        hostStore.cancelActiveCalls()
    }

    fun restart() {
        lock.lockInterruptibly()
        try {
            cancelInFlightNetworkCalls()
            hostStore.clearAll()
            instance = null
            needsReset = false
        } finally {
            lock.unlock()
        }
    }

    fun close() {
        closed = true
        cancelInFlightNetworkCalls()
        parallelExecutor.shutdownNow()
        if (lock.tryLock()) {
            try {
                hostStore.clearAll()
                instance = null
            } finally {
                lock.unlock()
            }
        }
    }

    fun getListings(): List<AidokuListing> = withWasmCall { inst ->
        val fn = inst.exports().function("get_listings")
        val ptr = fn.apply()[0].toInt()
        decodeResult(inst, ptr) { bytes -> AidokuPostcard.decodeListings(bytes) }
    }

    fun getMangaList(listing: AidokuListing, page: Int): AidokuMangaPageResult = withWasmCall { inst ->
        val fn = inst.exports().function("get_manga_list")
        val listingRid = hostStore.put(AidokuStoreItem.RawBytes(AidokuPostcard.encodeListing(listing)))
        try {
            val ptr = fn.apply(listingRid.toLong(), page.toLong())[0].toInt()
            decodeResult(inst, ptr) { bytes -> AidokuPostcard.decodeMangaPageResult(bytes) }
        } finally {
            hostStore.remove(listingRid)
        }
    }

    fun getSearchMangaList(
        query: String?,
        page: Int,
        filters: List<AidokuFilterValue>,
    ): AidokuMangaPageResult = withWasmCall { inst ->
        val fn = inst.exports().function("get_search_manga_list")
        val queryRid = query?.takeIf { it.isNotEmpty() }?.let {
            hostStore.put(AidokuStoreItem.Str(it))
        } ?: -1
        val filtersRid = hostStore.put(AidokuStoreItem.RawBytes(AidokuPostcard.encodeFilterValues(filters)))
        try {
            val ptr = fn.apply(queryRid.toLong(), page.toLong(), filtersRid.toLong())[0].toInt()
            decodeResult(inst, ptr) { bytes -> AidokuPostcard.decodeMangaPageResult(bytes) }
        } finally {
            if (queryRid > 0) hostStore.remove(queryRid)
            hostStore.remove(filtersRid)
        }
    }

    fun getMangaUpdate(
        manga: AidokuManga,
        needsDetails: Boolean,
        needsChapters: Boolean,
    ): AidokuManga = withWasmCall { inst ->
        val fn = inst.exports().function("get_manga_update")
        val mangaRid = hostStore.put(AidokuStoreItem.RawBytes(AidokuPostcard.encodeManga(manga)))
        try {
            val ptr = fn.apply(
                mangaRid.toLong(),
                if (needsDetails) 1L else 0L,
                if (needsChapters) 1L else 0L,
            )[0].toInt()
            decodeResult(inst, ptr) { bytes -> AidokuPostcard.decodeManga(bytes) }
        } finally {
            hostStore.remove(mangaRid)
        }
    }

    fun getPageList(manga: AidokuManga, chapter: AidokuChapter): Pair<List<AidokuPage>, Map<Int, ByteArray>> =
        withWasmCall { inst ->
            val fn = inst.exports().function("get_page_list")
            val mangaRid = hostStore.put(AidokuStoreItem.RawBytes(AidokuPostcard.encodeManga(manga)))
            val chapterRid = hostStore.put(AidokuStoreItem.RawBytes(AidokuPostcard.encodeChapter(chapter)))
            try {
                val ptr = fn.apply(mangaRid.toLong(), chapterRid.toLong())[0].toInt()
                val pages = decodeResult(inst, ptr) { bytes -> AidokuPostcard.decodePages(bytes) }
                val inlineImages = LinkedHashMap<Int, ByteArray>()
                for (page in pages) {
                    val img = page.content as? AidokuPageContent.Image ?: continue
                    val item = hostStore.takeWithoutRelease(img.rid) as? AidokuStoreItem.ImageItem
                    if (item != null) {
                        try {
                            item.image.encodePng()?.let { png -> inlineImages[img.rid] = png }
                        } finally {
                            item.image.release()
                        }
                    }
                }
                pages to inlineImages
            } finally {
                hostStore.remove(mangaRid)
                hostStore.remove(chapterRid)
            }
        }

    fun getImageRequest(url: String, context: Map<String, String>?): AidokuImageRequest = withWasmCall { inst ->
        val fn = inst.exports().function("get_image_request")
        val urlRid = hostStore.put(AidokuStoreItem.RawBytes(AidokuPostcard.encodeString(url)))
        val ctxRid =
            context?.let { hostStore.put(AidokuStoreItem.RawBytes(AidokuPostcard.encodePageContext(it))) } ?: -1
        try {
            val resultRid = decodeResult(inst, fn.apply(urlRid.toLong(), ctxRid.toLong())[0].toInt()) { bytes ->
                AidokuPostcard.decodeI32(bytes)
            }
            val item = try {
                hostStore.get(resultRid) as? AidokuStoreItem.HttpRequestItem
            } finally {
                hostStore.remove(resultRid)
            } ?: throw AidokuSourceException("get_image_request returned invalid request descriptor $resultRid")
            AidokuImageRequest(url = item.url ?: url, headers = LinkedHashMap(item.headers))
        } finally {
            hostStore.remove(urlRid)
            if (ctxRid > 0) hostStore.remove(ctxRid)
        }
    }

    fun processPageImage(
        statusCode: Int,
        responseHeaders: Map<String, String>,
        requestUrl: String?,
        requestHeaders: Map<String, String>,
        imageBytes: ByteArray,
        context: Map<String, String>?,
    ): AidokuProcessedImageResult {
        return processImageInternal(
            fnName = "process_page_image",
            includeContext = true,
            statusCode = statusCode,
            responseHeaders = responseHeaders,
            requestUrl = requestUrl,
            requestHeaders = requestHeaders,
            imageBytes = imageBytes,
            context = context,
        )
    }

    fun processCoverImage(
        statusCode: Int,
        responseHeaders: Map<String, String>,
        requestUrl: String?,
        requestHeaders: Map<String, String>,
        imageBytes: ByteArray,
    ): AidokuProcessedImageResult {
        return processImageInternal(
            fnName = "process_cover_image",
            includeContext = false,
            statusCode = statusCode,
            responseHeaders = responseHeaders,
            requestUrl = requestUrl,
            requestHeaders = requestHeaders,
            imageBytes = imageBytes,
            context = null,
        )
    }

    private fun processImageInternal(
        fnName: String,
        includeContext: Boolean,
        statusCode: Int,
        responseHeaders: Map<String, String>,
        requestUrl: String?,
        requestHeaders: Map<String, String>,
        imageBytes: ByteArray,
        context: Map<String, String>?,
    ): AidokuProcessedImageResult {
        val img = canvasBackend.decodeImage(imageBytes)
            ?: throw AidokuSourceException("Failed to decode image for $fnName")
        var storedInHost = false
        var outImage: AidokuCanvasImage? = null
        try {
            outImage = withWasmCall { inst ->
                val fn = inst.exports().function(fnName)
                val inputImageRid = hostStore.put(AidokuStoreItem.ImageItem(img))
                storedInHost = true
                val imageResponse = AidokuImageResponse(
                    code = statusCode,
                    headers = responseHeaders,
                    request = AidokuImageRequest(url = requestUrl, headers = requestHeaders),
                    imageRid = inputImageRid,
                )
                val responseRid = hostStore.put(
                    AidokuStoreItem.RawBytes(AidokuPostcard.encodeImageResponse(imageResponse)),
                )
                val ctxRid = if (includeContext && context != null) {
                    hostStore.put(AidokuStoreItem.RawBytes(AidokuPostcard.encodePageContext(context)))
                } else {
                    -1
                }
                try {
                    val rawResult = if (includeContext) {
                        fn.apply(responseRid.toLong(), ctxRid.toLong())[0].toInt()
                    } else {
                        fn.apply(responseRid.toLong())[0].toInt()
                    }
                    val outRid = decodeResult(inst, rawResult) { bytes ->
                        AidokuPostcard.decodeI32(bytes)
                    }
                    val outItem = (hostStore.get(outRid) as? AidokuStoreItem.ImageItem)?.also {
                        hostStore.takeWithoutRelease(outRid)
                    } ?: throw AidokuSourceException("$fnName returned invalid image descriptor $outRid")
                    outItem.image
                } finally {
                    hostStore.remove(responseRid)
                    if (ctxRid > 0) hostStore.remove(ctxRid)
                    hostStore.remove(inputImageRid)
                }
            }
            val png = outImage.encodePng()
                ?: throw AidokuSourceException("Failed to encode processed image to PNG ($fnName)")
            return AidokuProcessedImageResult(mimeType = "image/png", bytes = png)
        } finally {
            outImage?.release()
            if (!storedInHost) {
                img.release()
            }
        }
    }

    fun getAlternateCovers(manga: AidokuManga): List<String> = withWasmCall { inst ->
        val fn = inst.exports().function("get_alternate_covers")
        val mangaRid = hostStore.put(AidokuStoreItem.RawBytes(AidokuPostcard.encodeManga(manga)))
        try {
            decodeResult(inst, fn.apply(mangaRid.toLong())[0].toInt()) { bytes ->
                AidokuPostcard.decodeStringList(bytes)
            }
        } finally {
            hostStore.remove(mangaRid)
        }
    }

    fun getBaseUrl(): String? = withWasmCall { inst ->
        val fn = inst.exports().function("get_base_url")
        decodeResult(inst, fn.apply()[0].toInt()) { bytes ->
            AidokuPostcard.decodeString(bytes).takeIf { it.isNotBlank() }
        }
    }

    fun handleNotification(notification: String) = withWasmCall { inst ->
        val fn = inst.exports().function("handle_notification")
        val rid = hostStore.put(AidokuStoreItem.RawBytes(AidokuPostcard.encodeString(notification)))
        try {
            fn.apply(rid.toLong())
        } finally {
            hostStore.remove(rid)
        }
    }

    fun handleDeepLink(url: String): AidokuDeepLinkResult? = withWasmCall { inst ->
        val fn = inst.exports().function("handle_deep_link")
        val rid = hostStore.put(AidokuStoreItem.RawBytes(AidokuPostcard.encodeString(url)))
        try {
            decodeResult(inst, fn.apply(rid.toLong())[0].toInt()) { bytes ->
                AidokuPostcard.decodeDeepLinkResult(bytes)
            }
        } finally {
            hostStore.remove(rid)
        }
    }

    fun getPageDescription(page: AidokuPage): String? = withWasmCall { inst ->
        // Fallback helper if a source exports get_page_description; expects Page encoded
        // Rarely needed; page.description is normally populated statically in get_page_list.
        val fn = inst.exports().function("get_page_description")
        val writer = PostcardWriter()
        when (val c = page.content) {
            is AidokuPageContent.Url -> {
                writer.writeVarUInt(0)
                writer.writeString(c.url)
                writer.writeOption(c.context) { ctx ->
                    writer.writeMap(ctx) { k, v ->
                        writer.writeString(k)
                        writer.writeString(v)
                    }
                }
            }
            is AidokuPageContent.Text -> {
                writer.writeVarUInt(1)
                writer.writeString(c.text)
            }
            is AidokuPageContent.Image -> {
                writer.writeVarUInt(2)
                writer.writeVarInt(c.rid)
            }
            is AidokuPageContent.Zip -> {
                writer.writeVarUInt(3)
                writer.writeString(c.url)
                writer.writeString(c.filePath)
            }
        }
        writer.writeOption(page.thumbnail) { writer.writeString(it) }
        writer.writeBool(page.hasDescription)
        writer.writeOption(page.description) { writer.writeString(it) }

        val rid = hostStore.put(AidokuStoreItem.RawBytes(writer.toByteArray()))
        try {
            decodeResult(inst, fn.apply(rid.toLong())[0].toInt()) { bytes ->
                AidokuPostcard.decodeString(bytes).takeIf { it.isNotEmpty() }
            }
        } finally {
            hostStore.remove(rid)
        }
    }

    private fun <T> withWasmCall(block: (Instance) -> T): T {
        if (closed) throw IOException("WASM runtime is closed for $aidokuId")
        lock.lockInterruptibly()
        try {
            if (closed) throw IOException("WASM runtime is closed for $aidokuId")
            val inst = ensureInstance()
            lastAbortMessage = null
            return try {
                block(inst)
            } catch (e: AidokuWasmAbortException) {
                needsReset = true
                throw AidokuSourceException(e.message ?: "WASM aborted ($aidokuId)", cause = e)
            } catch (e: ChicoryException) {
                needsReset = true
                val detail = lastAbortMessage?.let { ": $it" }.orEmpty()
                throw AidokuSourceException("WASM execution trapped in $aidokuId$detail (${e.message})", cause = e)
            } catch (e: AidokuSourceException) {
                throw e
            } catch (e: CancellationException) {
                throw e
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                needsReset = true
                throw AidokuSourceException("Interrupted during WASM execution in $aidokuId", cause = e)
            } catch (e: PostcardFormatException) {
                throw AidokuSourceException("Malformed Postcard payload from $aidokuId: ${e.message}", cause = e)
            } catch (e: Exception) {
                needsReset = true
                throw AidokuSourceException(
                    "Host exception in $aidokuId: ${e.message ?: e::class.java.simpleName}",
                    cause = e,
                )
            } catch (t: Error) {
                needsReset = true
                throw t
            }
        } finally {
            if (closed) {
                runCatching { hostStore.clearAll() }
                instance = null
            }
            lock.unlock()
        }
    }

    private fun <T> decodeResult(inst: Instance, ptr: Int, decoder: (ByteArray) -> T): T {
        if (ptr == 0) {
            throw AidokuSourceException("Null WASM result pointer from $aidokuId")
        }
        if (ptr < 0) {
            throw AidokuSourceException(describeErrorCode(ptr), errorCode = ptr)
        }
        val freeFn: ExportFunction = inst.exports().function("free_result")
        val memory = inst.memory()
        try {
            val first4 = readInt(memory, ptr)
            if (first4 == -1) {
                val totalLen = readInt(memory, ptr + 8)
                val msgLen = (totalLen - 12).coerceAtLeast(0).coerceAtMost(MAX_MEMORY_SLICE)
                val msg = if (msgLen == 0) "" else readBytes(memory, ptr + 12, msgLen).toString(Charsets.UTF_8)
                throw AidokuSourceException(msg.ifBlank { "Source error ($aidokuId)" }, errorCode = -1)
            }
            if (first4 < 8) {
                throw AidokuSourceException("Malformed result buffer length $first4 from $aidokuId")
            }
            val payloadLen = first4 - 8
            val payload = if (payloadLen == 0) ByteArray(0) else readBytes(memory, ptr + 8, payloadLen)
            return decoder(payload)
        } finally {
            try {
                freeFn.apply(ptr.toLong())
            } catch (_: Throwable) {
                needsReset = true
            }
        }
    }

    private fun describeErrorCode(code: Int): String = when (code) {
        -1 -> "Source returned generic error (-1)"
        -2 -> "Feature unimplemented by source (-2)"
        -3 -> "HTTP request error (-3)"
        -4 -> "HTML parsing error (-4)"
        -5 -> "JavaScript error (-5)"
        -6 -> "Canvas error (-6)"
        -7 -> "UTF-8 error (-7)"
        -8 -> "JSON parse error (-8)"
        -9 -> "Deserialization error (-9)"
        else -> "Source error ($code)"
    }

    private fun loadModule(): WasmModule {
        cachedModule?.let { return it }
        synchronized(moduleLock) {
            cachedModule?.let { return it }
            val parsed = Parser.parse(wasmFile)
            cachedModule = parsed
            cachedFeatures = computeFeatures(parsed)
            return parsed
        }
    }

    private fun computeFeatures(module: WasmModule): AidokuSourceFeatures {
        val exportSection = module.exportSection()
        val exports = HashSet<String>(exportSection.exportCount())
        for (i in 0 until exportSection.exportCount()) {
            val exp = exportSection.getExport(i)
            if (exp.exportType() == ExternalType.FUNCTION) {
                exports.add(exp.name())
            }
        }
        return AidokuSourceFeatures(
            providesListings = "get_manga_list" in exports,
            providesHome = "get_home" in exports,
            dynamicFilters = "get_filters" in exports,
            dynamicSettings = "get_settings" in exports,
            dynamicListings = "get_listings" in exports,
            processesPages = "process_page_image" in exports,
            processesCovers = "process_cover_image" in exports,
            providesImageRequests = "get_image_request" in exports,
            providesPageDescriptions = "get_page_description" in exports,
            providesAlternateCovers = "get_alternate_covers" in exports,
            providesBaseUrl = "get_base_url" in exports,
            handlesNotifications = "handle_notification" in exports,
            handlesDeepLinks = "handle_deep_link" in exports,
            handlesBasicLogin = "handle_basic_login" in exports,
            handlesWebLogin = "handle_web_login" in exports,
            handlesMigration = "handle_key_migration" in exports,
        )
    }

    private fun ensureInstance(): Instance {
        val current = instance
        if (current != null && !needsReset) return current

        hostStore.clearAll()
        val module = loadModule()
        val store = Store()
        registerAllHostFunctions(store)

        val built = Instance.builder(module)
            .withImportValues(store.toImportValues())
            .withMemoryFactory { limits ->
                if (limits.initialPages() > MAX_WASM_PAGES) {
                    throw AidokuSourceException(
                        "WASM initial memory (${limits.initialPages()} pages) exceeds limit ($MAX_WASM_PAGES) for $aidokuId",
                    )
                }
                val maxPages = minOf(maxOf(limits.maximumPages(), limits.initialPages()), MAX_WASM_PAGES)
                ByteArrayMemory(MemoryLimits(limits.initialPages(), maxPages))
            }
            .build()

        // Invoke Aidoku's `start()` constructor export
        built.exports().function("start").apply()
        instance = built
        needsReset = false
        return built
    }

    private fun checkBounds(memory: Memory, ptr: Int, len: Int): Boolean {
        if (len < 0 || len > MAX_MEMORY_SLICE) return false
        if (len == 0 && ptr >= 0) return true
        if (ptr < 0) return false
        val total = memory.pages().toLong() * Memory.PAGE_SIZE.toLong()
        return ptr.toLong() + len.toLong() <= total
    }

    private fun readBytes(memory: Memory, ptr: Int, len: Int): ByteArray {
        if (len == 0) return ByteArray(0)
        if (!checkBounds(memory, ptr, len)) {
            throw AidokuSourceException("WASM memory read out of bounds (ptr=$ptr, len=$len)")
        }
        return memory.readBytes(ptr, len)
    }

    private fun readString(memory: Memory, ptr: Int, len: Int): String? {
        if (!checkBounds(memory, ptr, len)) return null
        if (len == 0) return ""
        return String(memory.readBytes(ptr, len), Charsets.UTF_8)
    }

    private fun readInt(memory: Memory, ptr: Int): Int {
        if (!checkBounds(memory, ptr, 4)) {
            throw AidokuSourceException("WASM memory i32 read out of bounds (ptr=$ptr)")
        }
        return memory.readInt(ptr)
    }

    private fun writeBytes(memory: Memory, ptr: Int, data: ByteArray): Boolean {
        if (!checkBounds(memory, ptr, data.size)) return false
        if (data.isNotEmpty()) {
            memory.write(ptr, data, 0, data.size)
        }
        return true
    }

    private fun writeI32(memory: Memory, ptr: Int, value: Int): Boolean {
        if (!checkBounds(memory, ptr, 4)) return false
        memory.writeI32(ptr, value)
        return true
    }

    /**
     * Reads an `encode`-style buffer pointed to by `valuePtr` (layout: totalLen i32 LE, cap i32 LE, payload...).
     */
    private fun readEncodedArgBytes(memory: Memory, valuePtr: Int): ByteArray? {
        if (!checkBounds(memory, valuePtr, 8)) return null
        val totalLen = memory.readInt(valuePtr)
        if (totalLen < 8 || totalLen > MAX_MEMORY_SLICE) return null
        val payloadLen = totalLen - 8
        if (!checkBounds(memory, valuePtr + 8, payloadLen)) return null
        return if (payloadLen == 0) ByteArray(0) else memory.readBytes(valuePtr + 8, payloadLen)
    }

    private fun fn(
        mod: String,
        name: String,
        params: List<ValType>,
        returns: List<ValType>,
        handler: (Instance, LongArray) -> LongArray,
    ): HostFunction {
        return HostFunction(
            mod,
            name,
            FunctionType.of(params, returns),
        ) { inst, args ->
            handler(inst, args ?: LongArray(0))
        }
    }

    private fun registerAllHostFunctions(store: Store) {
        val i32 = ValType.I32
        val i64 = ValType.I64
        val f32 = ValType.F32
        val f64 = ValType.F64
        val none = emptyList<ValType>()

        val allFunctions = listOf(
            // =========================================================
            // env
            // =========================================================
            fn("env", "abort", none, none) { _, _ ->
                throw AidokuWasmAbortException(lastAbortMessage ?: "abort() called")
            },
            fn("env", "print", listOf(i32, i32), none) { inst, args ->
                val msg = readString(inst.memory(), args[0].toInt(), args[1].toInt())
                if (msg != null) {
                    lastAbortMessage = msg
                    logcat(LogPriority.DEBUG) { "Aidoku[$aidokuId]: $msg" }
                }
                longArrayOf()
            },
            fn("env", "sleep", listOf(i32), none) { _, args ->
                if (closed) throw AidokuWasmAbortException("WASM runtime closed")
                val sec = args[0].toInt().coerceIn(0, 30)
                if (sec > 0) {
                    try {
                        Thread.sleep(sec * 1000L)
                    } catch (_: InterruptedException) {
                        Thread.currentThread().interrupt()
                        throw AidokuWasmAbortException("Interrupted during env.sleep")
                    }
                    if (closed) throw AidokuWasmAbortException("WASM runtime closed")
                }
                longArrayOf()
            },
            fn("env", "send_partial_result", listOf(i32), none) { inst, args ->
                val bytes = readEncodedArgBytes(inst.memory(), args[0].toInt())
                if (bytes != null) {
                    onPartialResult?.invoke(bytes)
                }
                longArrayOf()
            },

            // =========================================================
            // std
            // =========================================================
            fn("std", "destroy", listOf(i32), none) { _, args ->
                hostStore.remove(args[0].toInt())
                longArrayOf()
            },
            fn("std", "buffer_len", listOf(i32), listOf(i32)) { _, args ->
                val item = hostStore.get(args[0].toInt())
                val bytes = item?.let { hostStore.readBytesForBuffer(it) }
                longArrayOf((bytes?.size ?: -1).toLong())
            },
            fn("std", "read_buffer", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val rid = args[0].toInt()
                val ptr = args[1].toInt()
                val size = args[2].toInt()
                val item = hostStore.get(rid)
                val bytes = item?.let { hostStore.readBytesForBuffer(it) }
                    ?: return@fn longArrayOf(-1L)
                if (size < 0 || size > bytes.size) return@fn longArrayOf(-3L)
                val slice = if (size == bytes.size) bytes else bytes.copyOfRange(0, size)
                val ok = writeBytes(inst.memory(), ptr, slice)
                longArrayOf(if (ok) 0L else -3L)
            },
            fn("std", "current_date", none, listOf(f64)) { _, _ ->
                longArrayOf(Value.doubleToLong(AidokuDateParser.currentDateEpochSeconds()))
            },
            fn("std", "utc_offset", none, listOf(i64)) { _, _ ->
                longArrayOf(AidokuDateParser.utcOffsetSeconds())
            },
            fn("std", "parse_date", listOf(i32, i32, i32, i32, i32, i32, i32, i32), listOf(f64)) { inst, args ->
                val mem = inst.memory()
                val dateStr = readString(mem, args[0].toInt(), args[1].toInt())
                    ?: return@fn longArrayOf(Value.doubleToLong(-4.0))
                val fmtStr = readString(mem, args[2].toInt(), args[3].toInt())
                    ?: return@fn longArrayOf(Value.doubleToLong(-4.0))
                val localeLen = args[5].toInt()
                val localeStr = if (localeLen > 0) readString(mem, args[4].toInt(), localeLen) else null
                val tzLen = args[7].toInt()
                val tzStr = if (tzLen > 0) readString(mem, args[6].toInt(), tzLen) else null
                val epochSec = AidokuDateParser.parseDate(dateStr, fmtStr, localeStr, tzStr)
                longArrayOf(Value.doubleToLong(epochSec))
            },

            // =========================================================
            // defaults
            // =========================================================
            fn("defaults", "get", listOf(i32, i32), listOf(i32)) { inst, args ->
                val key = readString(inst.memory(), args[0].toInt(), args[1].toInt())
                    ?: return@fn longArrayOf(-1L)
                val encoded = defaultsStore.getEncoded(key) ?: return@fn longArrayOf(-2L)
                longArrayOf(hostStore.put(AidokuStoreItem.RawBytes(encoded)).toLong())
            },
            fn("defaults", "set", listOf(i32, i32, i32, i32), listOf(i32)) { inst, args ->
                val mem = inst.memory()
                val key = readString(mem, args[0].toInt(), args[1].toInt())
                    ?: return@fn longArrayOf(-1L)
                val kind = args[2].toInt()
                val valuePtr = args[3].toInt()
                if (kind == 6) {
                    defaultsStore.setFromWasm(key, 6, null)
                    return@fn longArrayOf(0L)
                }
                if (kind !in 0..5) return@fn longArrayOf(-2L)
                val bytes = readEncodedArgBytes(mem, valuePtr) ?: return@fn longArrayOf(-4L)
                val ok = defaultsStore.setFromWasm(key, kind, bytes)
                longArrayOf(if (ok) 0L else -4L)
            },

            // =========================================================
            // net
            // =========================================================
            fn("net", "init", listOf(i32), listOf(i32)) { _, args ->
                val rid = hostStore.put(AidokuStoreItem.HttpRequestItem(method = args[0].toInt()))
                longArrayOf(rid.toLong())
            },
            fn("net", "set_url", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val url = readString(inst.memory(), args[1].toInt(), args[2].toInt())
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_STRING.toLong())
                val req = hostStore.get(args[0].toInt()) as? AidokuStoreItem.HttpRequestItem
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_DESCRIPTOR.toLong())
                if (url.toHttpUrlOrNull() == null) {
                    return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_URL.toLong())
                }
                req.url = url
                longArrayOf(0L)
            },
            fn("net", "set_header", listOf(i32, i32, i32, i32, i32), listOf(i32)) { inst, args ->
                val mem = inst.memory()
                val req = hostStore.get(args[0].toInt()) as? AidokuStoreItem.HttpRequestItem
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_DESCRIPTOR.toLong())
                val k = readString(mem, args[1].toInt(), args[2].toInt())
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_STRING.toLong())
                val v = readString(mem, args[3].toInt(), args[4].toInt())
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_STRING.toLong())
                req.headers[k] = v
                longArrayOf(0L)
            },
            fn("net", "set_body", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val mem = inst.memory()
                val req = hostStore.get(args[0].toInt()) as? AidokuStoreItem.HttpRequestItem
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_DESCRIPTOR.toLong())
                val len = args[2].toInt()
                val body = if (checkBounds(mem, args[1].toInt(), len)) {
                    readBytes(mem, args[1].toInt(), len)
                } else {
                    return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_STRING.toLong())
                }
                req.body = body
                longArrayOf(0L)
            },
            fn("net", "set_timeout", listOf(i32, f64), listOf(i32)) { _, args ->
                val req = hostStore.get(args[0].toInt()) as? AidokuStoreItem.HttpRequestItem
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_DESCRIPTOR.toLong())
                req.timeoutSeconds = Value.longToDouble(args[1])
                longArrayOf(0L)
            },
            fn("net", "send", listOf(i32), listOf(i32)) { _, args ->
                val req = hostStore.get(args[0].toInt()) as? AidokuStoreItem.HttpRequestItem
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_DESCRIPTOR.toLong())
                longArrayOf(hostStore.executeHttpRequest(req).toLong())
            },
            fn("net", "send_all", listOf(i32, i32), listOf(i32)) { inst, args ->
                if (closed) return@fn longArrayOf(AidokuHostStore.NET_ERR_REQUEST.toLong())
                val mem = inst.memory()
                val ridsPtr = args[0].toInt()
                val count = args[1].toInt()
                if (count == 0) return@fn longArrayOf(0L)
                if (count < 0 || count > 1024 || !checkBounds(mem, ridsPtr, count * 4)) {
                    return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_DESCRIPTOR.toLong())
                }
                val rids = IntArray(count) { i -> mem.readInt(ridsPtr + i * 4) }
                val seenRids = HashSet<Int>(count)
                val items = rids.map { rid ->
                    if (seenRids.add(rid)) {
                        hostStore.get(rid) as? AidokuStoreItem.HttpRequestItem
                    } else {
                        null
                    }
                }
                val futures = ArrayList<Future<Int>>(count)
                try {
                    for (req in items) {
                        val future = try {
                            parallelExecutor.submit(
                                Callable {
                                    if (req == null) {
                                        AidokuHostStore.NET_ERR_INVALID_DESCRIPTOR
                                    } else {
                                        hostStore.executeHttpRequest(req)
                                    }
                                },
                            )
                        } catch (_: RejectedExecutionException) {
                            return@fn longArrayOf(AidokuHostStore.NET_ERR_REQUEST.toLong())
                        }
                        futures.add(future)
                    }
                    var anyError = false
                    for (i in 0 until count) {
                        val code = try {
                            futures[i].get()
                        } catch (ie: InterruptedException) {
                            hostStore.cancelActiveCalls()
                            Thread.currentThread().interrupt()
                            throw ie
                        } catch (_: Exception) {
                            AidokuHostStore.NET_ERR_REQUEST
                        }
                        if (code != 0) anyError = true
                        if (!writeI32(mem, ridsPtr + i * 4, code)) {
                            return@fn longArrayOf(AidokuHostStore.NET_ERR_FAILED_MEMORY_WRITE.toLong())
                        }
                    }
                    longArrayOf(if (anyError) AidokuHostStore.NET_ERR_REQUEST.toLong() else 0L)
                } finally {
                    for (future in futures) {
                        if (!future.isDone) {
                            future.cancel(true)
                        }
                    }
                }
            },
            fn("net", "data_len", listOf(i32), listOf(i32)) { _, args ->
                val req = hostStore.get(args[0].toInt()) as? AidokuStoreItem.HttpRequestItem
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_DESCRIPTOR.toLong())
                val resp = req.response
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_MISSING_RESPONSE.toLong())
                longArrayOf(resp.data.size.toLong())
            },
            fn("net", "read_data", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val req = hostStore.get(args[0].toInt()) as? AidokuStoreItem.HttpRequestItem
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_DESCRIPTOR.toLong())
                val resp = req.response
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_MISSING_RESPONSE.toLong())
                val size = args[2].toInt()
                if (size < 0 || size > resp.data.size) {
                    return@fn longArrayOf(AidokuHostStore.NET_ERR_FAILED_MEMORY_WRITE.toLong())
                }
                val slice = if (size == resp.data.size) resp.data else resp.data.copyOfRange(0, size)
                val ok = writeBytes(inst.memory(), args[1].toInt(), slice)
                longArrayOf(if (ok) 0L else AidokuHostStore.NET_ERR_FAILED_MEMORY_WRITE.toLong())
            },
            fn("net", "get_image", listOf(i32), listOf(i32)) { _, args ->
                val req = hostStore.get(args[0].toInt()) as? AidokuStoreItem.HttpRequestItem
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_DESCRIPTOR.toLong())
                val resp = req.response
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_MISSING_RESPONSE.toLong())
                val img = canvasBackend.decodeImage(resp.data)
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_NOT_AN_IMAGE.toLong())
                longArrayOf(hostStore.put(AidokuStoreItem.ImageItem(img)).toLong())
            },
            fn("net", "get_header", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val key = readString(inst.memory(), args[1].toInt(), args[2].toInt())
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_STRING.toLong())
                val req = hostStore.get(args[0].toInt()) as? AidokuStoreItem.HttpRequestItem
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_DESCRIPTOR.toLong())
                val resp = req.response
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_MISSING_RESPONSE.toLong())
                val values = resp.headers.values(key)
                if (values.isEmpty()) return@fn longArrayOf(AidokuHostStore.NET_ERR_MISSING_DATA.toLong())
                val joined = values.joinToString(", ")
                longArrayOf(hostStore.put(AidokuStoreItem.Str(joined)).toLong())
            },
            fn("net", "get_status_code", listOf(i32), listOf(i32)) { _, args ->
                val req = hostStore.get(args[0].toInt()) as? AidokuStoreItem.HttpRequestItem
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_DESCRIPTOR.toLong())
                val resp = req.response
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_MISSING_RESPONSE.toLong())
                longArrayOf(resp.statusCode.toLong())
            },
            fn("net", "get_url", listOf(i32), listOf(i32)) { _, args ->
                val req = hostStore.get(args[0].toInt()) as? AidokuStoreItem.HttpRequestItem
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_DESCRIPTOR.toLong())
                val resp = req.response
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_MISSING_RESPONSE.toLong())
                longArrayOf(hostStore.put(AidokuStoreItem.Str(resp.url)).toLong())
            },
            fn("net", "html", listOf(i32), listOf(i32)) { _, args ->
                val req = hostStore.get(args[0].toInt()) as? AidokuStoreItem.HttpRequestItem
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_INVALID_DESCRIPTOR.toLong())
                val resp = req.response
                    ?: return@fn longArrayOf(AidokuHostStore.NET_ERR_MISSING_RESPONSE.toLong())
                val text = AidokuHostStore.decodeHtmlString(resp.data, resp.headers)
                val doc = Jsoup.parse(text, resp.url)
                longArrayOf(hostStore.put(AidokuStoreItem.HtmlDoc(doc, resp.url)).toLong())
            },
            fn("net", "set_rate_limit", listOf(i32, i32, i32), none) { _, args ->
                hostStore.setRateLimit(args[0].toInt(), args[1].toInt(), args[2].toInt())
                longArrayOf()
            },

            // =========================================================
            // html
            // =========================================================
            fn("html", "parse", listOf(i32, i32, i32, i32), listOf(i32)) { inst, args ->
                val mem = inst.memory()
                val htmlStr = readString(mem, args[0].toInt(), args[1].toInt())
                    ?: return@fn longArrayOf(-2L)
                val baseUrl = if (args[3].toInt() > 0) {
                    readString(mem, args[2].toInt(), args[3].toInt()) ?: ""
                } else {
                    ""
                }
                val doc = Jsoup.parse(htmlStr, baseUrl)
                longArrayOf(hostStore.put(AidokuStoreItem.HtmlDoc(doc, baseUrl)).toLong())
            },
            fn("html", "parse_fragment", listOf(i32, i32, i32, i32), listOf(i32)) { inst, args ->
                val mem = inst.memory()
                val htmlStr = readString(mem, args[0].toInt(), args[1].toInt())
                    ?: return@fn longArrayOf(-2L)
                val baseUrl = if (args[3].toInt() > 0) {
                    readString(mem, args[2].toInt(), args[3].toInt()) ?: ""
                } else {
                    ""
                }
                val doc = Jsoup.parseBodyFragment(htmlStr, baseUrl)
                longArrayOf(hostStore.put(AidokuStoreItem.HtmlDoc(doc, baseUrl)).toLong())
            },
            fn("html", "escape", listOf(i32, i32), listOf(i32)) { inst, args ->
                val text = readString(inst.memory(), args[0].toInt(), args[1].toInt())
                    ?: return@fn longArrayOf(-2L)
                val escaped = buildString(text.length) {
                    for (c in text) {
                        when (c) {
                            '&' -> append("&amp;")
                            '<' -> append("&lt;")
                            '>' -> append("&gt;")
                            '"' -> append("&quot;")
                            else -> append(c)
                        }
                    }
                }
                longArrayOf(hostStore.put(AidokuStoreItem.Str(escaped)).toLong())
            },
            fn("html", "unescape", listOf(i32, i32), listOf(i32)) { inst, args ->
                val text = readString(inst.memory(), args[0].toInt(), args[1].toInt())
                    ?: return@fn longArrayOf(-2L)
                val unescaped = JsoupParser.unescapeEntities(text, false)
                longArrayOf(hostStore.put(AidokuStoreItem.Str(unescaped)).toLong())
            },
            fn("html", "kind", listOf(i32), listOf(i32)) { _, args ->
                val item = hostStore.get(args[0].toInt())
                    ?: return@fn longArrayOf(-1L)
                longArrayOf(hostStore.readNodeKind(item).toLong())
            },
            fn("html", "child_nodes", listOf(i32), listOf(i32)) { _, args ->
                val (node, baseUri) = resolveHtmlNode(args[0].toInt())
                    ?: return@fn longArrayOf(-1L)
                longArrayOf(hostStore.put(AidokuStoreItem.HtmlNodeList(node.childNodes(), baseUri)).toLong())
            },
            fn("html", "has_attr", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val key = readString(inst.memory(), args[1].toInt(), args[2].toInt())
                    ?: return@fn longArrayOf(0L)
                val el = resolveSingleElement(args[0].toInt())?.first ?: return@fn longArrayOf(0L)
                val has = if (key.startsWith("abs:", ignoreCase = true)) {
                    el.attr(key).isNotEmpty()
                } else {
                    el.hasAttr(key)
                }
                longArrayOf(if (has) 1L else 0L)
            },
            fn("html", "set_attr", listOf(i32, i32, i32, i32, i32), listOf(i32)) { inst, args ->
                val mem = inst.memory()
                val key = readString(mem, args[1].toInt(), args[2].toInt()) ?: return@fn longArrayOf(-2L)
                val value = readString(mem, args[3].toInt(), args[4].toInt()) ?: return@fn longArrayOf(-2L)
                when (val item = hostStore.get(args[0].toInt())) {
                    is AidokuStoreItem.HtmlElem -> item.element.attr(key, value)
                    is AidokuStoreItem.HtmlDoc -> item.doc.attr(key, value)
                    is AidokuStoreItem.HtmlElemList -> item.elements.attr(key, value)
                    is AidokuStoreItem.HtmlNodeRef -> item.node.attr(key, value)
                    else -> return@fn longArrayOf(-1L)
                }
                longArrayOf(0L)
            },
            fn("html", "remove_attr", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val key = readString(inst.memory(), args[1].toInt(), args[2].toInt()) ?: return@fn longArrayOf(-2L)
                when (val item = hostStore.get(args[0].toInt())) {
                    is AidokuStoreItem.HtmlElem -> item.element.removeAttr(key)
                    is AidokuStoreItem.HtmlDoc -> item.doc.removeAttr(key)
                    is AidokuStoreItem.HtmlElemList -> item.elements.removeAttr(key)
                    is AidokuStoreItem.HtmlNodeRef -> item.node.removeAttr(key)
                    else -> return@fn longArrayOf(-1L)
                }
                longArrayOf(0L)
            },
            fn("html", "set_text", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val text = readString(inst.memory(), args[1].toInt(), args[2].toInt()) ?: return@fn longArrayOf(-2L)
                val el = resolveSingleElement(args[0].toInt())?.first ?: return@fn longArrayOf(-1L)
                el.text(text)
                longArrayOf(0L)
            },
            fn("html", "set_html", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val htmlStr = readString(inst.memory(), args[1].toInt(), args[2].toInt()) ?: return@fn longArrayOf(-2L)
                val el = resolveSingleElement(args[0].toInt())?.first ?: return@fn longArrayOf(-1L)
                el.html(htmlStr)
                longArrayOf(0L)
            },
            fn("html", "prepend", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val htmlStr = readString(inst.memory(), args[1].toInt(), args[2].toInt()) ?: return@fn longArrayOf(-2L)
                val el = resolveSingleElement(args[0].toInt())?.first ?: return@fn longArrayOf(-1L)
                el.prepend(htmlStr)
                longArrayOf(0L)
            },
            fn("html", "append", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val htmlStr = readString(inst.memory(), args[1].toInt(), args[2].toInt()) ?: return@fn longArrayOf(-2L)
                val el = resolveSingleElement(args[0].toInt())?.first ?: return@fn longArrayOf(-1L)
                el.append(htmlStr)
                longArrayOf(0L)
            },
            fn("html", "children", listOf(i32), listOf(i32)) { _, args ->
                val (el, baseUri) = resolveSingleElement(args[0].toInt()) ?: return@fn longArrayOf(-1L)
                longArrayOf(hostStore.put(AidokuStoreItem.HtmlElemList(el.children(), baseUri)).toLong())
            },
            fn("html", "base_uri", listOf(i32), listOf(i32)) { _, args ->
                val (node, fallback) = resolveHtmlNode(args[0].toInt()) ?: return@fn longArrayOf(-1L)
                val uri = node.baseUri().ifEmpty { fallback }
                if (uri.isEmpty()) return@fn longArrayOf(-5L)
                longArrayOf(hostStore.put(AidokuStoreItem.Str(uri)).toLong())
            },
            fn("html", "own_text", listOf(i32), listOf(i32)) { _, args ->
                val el = resolveSingleElement(args[0].toInt())?.first ?: return@fn longArrayOf(-1L)
                val txt = el.ownText()
                if (txt.isEmpty()) return@fn longArrayOf(-5L)
                longArrayOf(hostStore.put(AidokuStoreItem.Str(txt)).toLong())
            },
            fn("html", "data", listOf(i32), listOf(i32)) { _, args ->
                val item = hostStore.get(args[0].toInt()) ?: return@fn longArrayOf(-1L)
                val dataStr = when (item) {
                    is AidokuStoreItem.HtmlElem -> item.element.data()
                    is AidokuStoreItem.HtmlDoc -> item.doc.data()
                    is AidokuStoreItem.HtmlNodeRef -> when (val n = item.node) {
                        is DataNode -> n.wholeData
                        is Comment -> n.data
                        is Element -> n.data()
                        else -> ""
                    }
                    else -> return@fn longArrayOf(-1L)
                }
                if (dataStr.isEmpty()) return@fn longArrayOf(-5L)
                longArrayOf(hostStore.put(AidokuStoreItem.Str(dataStr)).toLong())
            },
            fn("html", "id", listOf(i32), listOf(i32)) { _, args ->
                val el = resolveSingleElement(args[0].toInt())?.first ?: return@fn longArrayOf(-1L)
                val id = el.id()
                if (id.isEmpty()) return@fn longArrayOf(-5L)
                longArrayOf(hostStore.put(AidokuStoreItem.Str(id)).toLong())
            },
            fn("html", "tag_name", listOf(i32), listOf(i32)) { _, args ->
                val el = resolveSingleElement(args[0].toInt())?.first ?: return@fn longArrayOf(-1L)
                val tag = el.tagName()
                if (tag.isEmpty()) return@fn longArrayOf(-5L)
                longArrayOf(hostStore.put(AidokuStoreItem.Str(tag)).toLong())
            },
            fn("html", "class_name", listOf(i32), listOf(i32)) { _, args ->
                val el = resolveSingleElement(args[0].toInt())?.first ?: return@fn longArrayOf(-1L)
                val cls = el.className()
                if (cls.isEmpty()) return@fn longArrayOf(-5L)
                longArrayOf(hostStore.put(AidokuStoreItem.Str(cls)).toLong())
            },
            fn("html", "has_class", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val cls = readString(inst.memory(), args[1].toInt(), args[2].toInt()) ?: return@fn longArrayOf(0L)
                val el = resolveSingleElement(args[0].toInt())?.first ?: return@fn longArrayOf(0L)
                longArrayOf(if (el.hasClass(cls)) 1L else 0L)
            },
            fn("html", "add_class", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val cls = readString(inst.memory(), args[1].toInt(), args[2].toInt()) ?: return@fn longArrayOf(-2L)
                val el = resolveSingleElement(args[0].toInt())?.first ?: return@fn longArrayOf(-1L)
                el.addClass(cls)
                longArrayOf(0L)
            },
            fn("html", "remove_class", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val cls = readString(inst.memory(), args[1].toInt(), args[2].toInt()) ?: return@fn longArrayOf(-2L)
                val el = resolveSingleElement(args[0].toInt())?.first ?: return@fn longArrayOf(-1L)
                el.removeClass(cls)
                longArrayOf(0L)
            },
            fn("html", "first", listOf(i32), listOf(i32)) { _, args ->
                val item = hostStore.get(args[0].toInt()) as? AidokuStoreItem.HtmlElemList
                    ?: return@fn longArrayOf(-1L)
                val first = item.elements.firstOrNull() ?: return@fn longArrayOf(-5L)
                longArrayOf(hostStore.put(AidokuStoreItem.HtmlElem(first, item.baseUri)).toLong())
            },
            fn("html", "last", listOf(i32), listOf(i32)) { _, args ->
                val item = hostStore.get(args[0].toInt()) as? AidokuStoreItem.HtmlElemList
                    ?: return@fn longArrayOf(-1L)
                val last = item.elements.lastOrNull() ?: return@fn longArrayOf(-5L)
                longArrayOf(hostStore.put(AidokuStoreItem.HtmlElem(last, item.baseUri)).toLong())
            },
            fn("html", "get", listOf(i32, i32), listOf(i32)) { _, args ->
                val index = args[1].toInt()
                when (val item = hostStore.get(args[0].toInt())) {
                    is AidokuStoreItem.HtmlElemList -> {
                        val el = item.elements.getOrNull(index) ?: return@fn longArrayOf(-5L)
                        longArrayOf(hostStore.put(AidokuStoreItem.HtmlElem(el, item.baseUri)).toLong())
                    }
                    is AidokuStoreItem.HtmlNodeList -> {
                        val node = item.nodes.getOrNull(index) ?: return@fn longArrayOf(-5L)
                        longArrayOf(hostStore.put(AidokuStoreItem.HtmlNodeRef(node, item.baseUri)).toLong())
                    }
                    else -> longArrayOf(-1L)
                }
            },
            fn("html", "size", listOf(i32), listOf(i32)) { _, args ->
                when (val item = hostStore.get(args[0].toInt())) {
                    is AidokuStoreItem.HtmlElemList -> longArrayOf(item.elements.size.toLong())
                    is AidokuStoreItem.HtmlNodeList -> longArrayOf(item.nodes.size.toLong())
                    else -> longArrayOf(-1L)
                }
            },
            fn("html", "parent", listOf(i32), listOf(i32)) { _, args ->
                val (node, baseUri) = resolveHtmlNode(args[0].toInt()) ?: return@fn longArrayOf(-1L)
                val p = node.parent() ?: return@fn longArrayOf(-5L)
                val rid = if (p is Element) {
                    hostStore.put(AidokuStoreItem.HtmlElem(p, baseUri))
                } else {
                    hostStore.put(AidokuStoreItem.HtmlNodeRef(p, baseUri))
                }
                longArrayOf(rid.toLong())
            },
            fn("html", "siblings", listOf(i32), listOf(i32)) { _, args ->
                when (val item = hostStore.get(args[0].toInt())) {
                    is AidokuStoreItem.HtmlElem -> {
                        longArrayOf(
                            hostStore.put(
                                AidokuStoreItem.HtmlElemList(item.element.siblingElements(), item.baseUri),
                            ).toLong(),
                        )
                    }
                    is AidokuStoreItem.HtmlNodeRef -> {
                        val sib = item.node.siblingNodes()
                        longArrayOf(hostStore.put(AidokuStoreItem.HtmlNodeList(sib, item.baseUri)).toLong())
                    }
                    else -> longArrayOf(-1L)
                }
            },
            fn("html", "next", listOf(i32), listOf(i32)) { _, args ->
                when (val item = hostStore.get(args[0].toInt())) {
                    is AidokuStoreItem.HtmlElem -> {
                        val nxt = item.element.nextElementSibling() ?: return@fn longArrayOf(-5L)
                        longArrayOf(hostStore.put(AidokuStoreItem.HtmlElem(nxt, item.baseUri)).toLong())
                    }
                    is AidokuStoreItem.HtmlNodeRef -> {
                        val nxt = item.node.nextSibling() ?: return@fn longArrayOf(-5L)
                        val rid = if (nxt is Element) {
                            hostStore.put(AidokuStoreItem.HtmlElem(nxt, item.baseUri))
                        } else {
                            hostStore.put(AidokuStoreItem.HtmlNodeRef(nxt, item.baseUri))
                        }
                        longArrayOf(rid.toLong())
                    }
                    else -> longArrayOf(-1L)
                }
            },
            fn("html", "previous", listOf(i32), listOf(i32)) { _, args ->
                when (val item = hostStore.get(args[0].toInt())) {
                    is AidokuStoreItem.HtmlElem -> {
                        val prev = item.element.previousElementSibling() ?: return@fn longArrayOf(-5L)
                        longArrayOf(hostStore.put(AidokuStoreItem.HtmlElem(prev, item.baseUri)).toLong())
                    }
                    is AidokuStoreItem.HtmlNodeRef -> {
                        val prev = item.node.previousSibling() ?: return@fn longArrayOf(-5L)
                        val rid = if (prev is Element) {
                            hostStore.put(AidokuStoreItem.HtmlElem(prev, item.baseUri))
                        } else {
                            hostStore.put(AidokuStoreItem.HtmlNodeRef(prev, item.baseUri))
                        }
                        longArrayOf(rid.toLong())
                    }
                    else -> longArrayOf(-1L)
                }
            },
            fn("html", "attr", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val key = readString(inst.memory(), args[1].toInt(), args[2].toInt()) ?: return@fn longArrayOf(-2L)
                val attrVal = when (val item = hostStore.get(args[0].toInt())) {
                    is AidokuStoreItem.HtmlElem -> readElementAttr(item.element, key)
                    is AidokuStoreItem.HtmlDoc -> readElementAttr(item.doc, key)
                    is AidokuStoreItem.HtmlElemList -> item.elements.firstNotNullOfOrNull { readElementAttr(it, key) }
                    is AidokuStoreItem.HtmlNodeRef -> {
                        if (item.node is Element) {
                            readElementAttr(item.node, key)
                        } else if (item.node.hasAttr(key)) {
                            item.node.attr(key)
                        } else {
                            null
                        }
                    }
                    else -> return@fn longArrayOf(-1L)
                }
                if (attrVal.isNullOrEmpty()) return@fn longArrayOf(-5L)
                longArrayOf(hostStore.put(AidokuStoreItem.Str(attrVal)).toLong())
            },
            fn("html", "outer_html", listOf(i32), listOf(i32)) { _, args ->
                val htmlOut = when (val item = hostStore.get(args[0].toInt())) {
                    is AidokuStoreItem.HtmlElem -> item.element.outerHtml()
                    is AidokuStoreItem.HtmlDoc -> item.doc.outerHtml()
                    is AidokuStoreItem.HtmlElemList -> item.elements.joinToString("\n") { it.outerHtml() }
                    is AidokuStoreItem.HtmlNodeRef -> item.node.outerHtml()
                    else -> return@fn longArrayOf(-1L)
                }
                longArrayOf(hostStore.put(AidokuStoreItem.Str(htmlOut)).toLong())
            },
            fn("html", "remove", listOf(i32), listOf(i32)) { _, args ->
                when (val item = hostStore.get(args[0].toInt())) {
                    is AidokuStoreItem.HtmlElem -> item.element.remove()
                    is AidokuStoreItem.HtmlElemList -> item.elements.remove()
                    is AidokuStoreItem.HtmlNodeRef -> item.node.remove()
                    else -> return@fn longArrayOf(-1L)
                }
                longArrayOf(0L)
            },
            fn("html", "select", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val query = readString(inst.memory(), args[1].toInt(), args[2].toInt()) ?: return@fn longArrayOf(-2L)
                val item = hostStore.get(args[0].toInt()) ?: return@fn longArrayOf(-1L)
                val (selected, baseUri) = try {
                    when (item) {
                        is AidokuStoreItem.HtmlDoc -> item.doc.select(query) to item.baseUri
                        is AidokuStoreItem.HtmlElem -> item.element.select(query) to item.baseUri
                        is AidokuStoreItem.HtmlElemList -> item.elements.select(query) to item.baseUri
                        is AidokuStoreItem.HtmlNodeRef -> {
                            val el = item.node as? Element ?: return@fn longArrayOf(-1L)
                            el.select(query) to item.baseUri
                        }
                        else -> return@fn longArrayOf(-1L)
                    }
                } catch (_: Selector.SelectorParseException) {
                    return@fn longArrayOf(-4L)
                } catch (_: Exception) {
                    return@fn longArrayOf(-6L)
                }
                longArrayOf(hostStore.put(AidokuStoreItem.HtmlElemList(selected, baseUri)).toLong())
            },
            fn("html", "select_first", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val query = readString(inst.memory(), args[1].toInt(), args[2].toInt()) ?: return@fn longArrayOf(-2L)
                val item = hostStore.get(args[0].toInt()) ?: return@fn longArrayOf(-1L)
                val (matched, baseUri) = try {
                    when (item) {
                        is AidokuStoreItem.HtmlDoc -> item.doc.selectFirst(query) to item.baseUri
                        is AidokuStoreItem.HtmlElem -> item.element.selectFirst(query) to item.baseUri
                        is AidokuStoreItem.HtmlElemList -> {
                            val found = item.elements.firstNotNullOfOrNull { it.selectFirst(query) }
                            found to item.baseUri
                        }
                        is AidokuStoreItem.HtmlNodeRef -> {
                            val el = item.node as? Element ?: return@fn longArrayOf(-1L)
                            el.selectFirst(query) to item.baseUri
                        }
                        else -> return@fn longArrayOf(-1L)
                    }
                } catch (_: Selector.SelectorParseException) {
                    return@fn longArrayOf(-4L)
                } catch (_: Exception) {
                    return@fn longArrayOf(-6L)
                }
                if (matched == null) return@fn longArrayOf(-5L)
                longArrayOf(hostStore.put(AidokuStoreItem.HtmlElem(matched, baseUri)).toLong())
            },
            fn("html", "text", listOf(i32), listOf(i32)) { _, args ->
                val text = when (val item = hostStore.get(args[0].toInt())) {
                    is AidokuStoreItem.HtmlElem -> item.element.text()
                    is AidokuStoreItem.HtmlDoc -> item.doc.text()
                    is AidokuStoreItem.HtmlElemList -> item.elements.joinToString(" ") { it.text() }
                    is AidokuStoreItem.HtmlNodeRef -> when (val n = item.node) {
                        is TextNode -> n.text().trim()
                        is Element -> n.text()
                        else -> ""
                    }
                    else -> return@fn longArrayOf(-1L)
                }
                if (text.isEmpty()) return@fn longArrayOf(-5L)
                longArrayOf(hostStore.put(AidokuStoreItem.Str(text)).toLong())
            },
            fn("html", "untrimmed_text", listOf(i32), listOf(i32)) { _, args ->
                val text = when (val item = hostStore.get(args[0].toInt())) {
                    is AidokuStoreItem.HtmlElem -> item.element.wholeText()
                    is AidokuStoreItem.HtmlDoc -> item.doc.wholeText()
                    is AidokuStoreItem.HtmlElemList -> item.elements.joinToString(" ") { it.wholeText() }
                    is AidokuStoreItem.HtmlNodeRef -> when (val n = item.node) {
                        is TextNode -> n.wholeText
                        is Element -> n.wholeText()
                        else -> ""
                    }
                    else -> return@fn longArrayOf(-1L)
                }
                if (text.isEmpty()) return@fn longArrayOf(-5L)
                longArrayOf(hostStore.put(AidokuStoreItem.Str(text)).toLong())
            },
            fn("html", "html", listOf(i32), listOf(i32)) { _, args ->
                val htmlOut = when (val item = hostStore.get(args[0].toInt())) {
                    is AidokuStoreItem.HtmlElem -> item.element.html()
                    is AidokuStoreItem.HtmlDoc -> item.doc.html()
                    is AidokuStoreItem.HtmlElemList -> item.elements.joinToString("\n") { it.html() }
                    else -> return@fn longArrayOf(-1L)
                }
                if (htmlOut.isEmpty()) return@fn longArrayOf(-5L)
                longArrayOf(hostStore.put(AidokuStoreItem.Str(htmlOut)).toLong())
            },

            // =========================================================
            // canvas
            // =========================================================
            fn("canvas", "new_context", listOf(f32, f32), listOf(i32)) { _, args ->
                val w = Value.longToFloat(args[0])
                val h = Value.longToFloat(args[1])
                val ctx = canvasBackend.newContext(w, h) ?: return@fn longArrayOf(-1L)
                longArrayOf(hostStore.put(AidokuStoreItem.CanvasItem(ctx)).toLong())
            },
            fn("canvas", "set_transform", listOf(i32, f32, f32, f32, f32, f32), listOf(i32)) { _, args ->
                val ctx = (hostStore.get(args[0].toInt()) as? AidokuStoreItem.CanvasItem)?.canvas
                    ?: return@fn longArrayOf(-1L)
                ctx.setTransform(
                    Value.longToFloat(args[1]),
                    Value.longToFloat(args[2]),
                    Value.longToFloat(args[3]),
                    Value.longToFloat(args[4]),
                    Value.longToFloat(args[5]),
                )
                longArrayOf(0L)
            },
            fn("canvas", "copy_image", listOf(i32, i32, f32, f32, f32, f32, f32, f32, f32, f32), listOf(i32)) {
                    _,
                    args,
                ->
                val ctx = (hostStore.get(args[0].toInt()) as? AidokuStoreItem.CanvasItem)?.canvas
                    ?: return@fn longArrayOf(-1L)
                val img = (hostStore.get(args[1].toInt()) as? AidokuStoreItem.ImageItem)?.image
                    ?: return@fn longArrayOf(-2L)
                val ok = ctx.copyImage(
                    image = img,
                    srcX = Value.longToFloat(args[2]),
                    srcY = Value.longToFloat(args[3]),
                    srcWidth = Value.longToFloat(args[4]),
                    srcHeight = Value.longToFloat(args[5]),
                    dstX = Value.longToFloat(args[6]),
                    dstY = Value.longToFloat(args[7]),
                    dstWidth = Value.longToFloat(args[8]),
                    dstHeight = Value.longToFloat(args[9]),
                )
                longArrayOf(if (ok) 0L else -4L)
            },
            fn("canvas", "draw_image", listOf(i32, i32, f32, f32, f32, f32), listOf(i32)) { _, args ->
                val ctx = (hostStore.get(args[0].toInt()) as? AidokuStoreItem.CanvasItem)?.canvas
                    ?: return@fn longArrayOf(-1L)
                val img = (hostStore.get(args[1].toInt()) as? AidokuStoreItem.ImageItem)?.image
                    ?: return@fn longArrayOf(-2L)
                val ok = ctx.drawImage(
                    image = img,
                    dstX = Value.longToFloat(args[2]),
                    dstY = Value.longToFloat(args[3]),
                    dstWidth = Value.longToFloat(args[4]),
                    dstHeight = Value.longToFloat(args[5]),
                )
                longArrayOf(if (ok) 0L else -6L)
            },
            fn("canvas", "fill", listOf(i32, i32, f32, f32, f32, f32), listOf(i32)) { inst, args ->
                val ctx = (hostStore.get(args[0].toInt()) as? AidokuStoreItem.CanvasItem)?.canvas
                    ?: return@fn longArrayOf(-1L)
                val pathBytes = readEncodedArgBytes(inst.memory(), args[1].toInt())
                    ?: return@fn longArrayOf(-7L)
                val ops = runCatching { AidokuPostcard.decodePathOps(pathBytes) }.getOrNull()
                    ?: return@fn longArrayOf(-7L)
                ctx.fill(
                    ops,
                    Value.longToFloat(args[2]),
                    Value.longToFloat(args[3]),
                    Value.longToFloat(args[4]),
                    Value.longToFloat(args[5]),
                )
                longArrayOf(0L)
            },
            fn("canvas", "stroke", listOf(i32, i32, i32), listOf(i32)) { inst, args ->
                val mem = inst.memory()
                val ctx = (hostStore.get(args[0].toInt()) as? AidokuStoreItem.CanvasItem)?.canvas
                    ?: return@fn longArrayOf(-1L)
                val pathBytes = readEncodedArgBytes(mem, args[1].toInt()) ?: return@fn longArrayOf(-7L)
                val styleBytes = readEncodedArgBytes(mem, args[2].toInt()) ?: return@fn longArrayOf(-8L)
                val ops = runCatching { AidokuPostcard.decodePathOps(pathBytes) }.getOrNull()
                    ?: return@fn longArrayOf(-7L)
                val style = runCatching { AidokuPostcard.decodeStrokeStyle(styleBytes) }.getOrNull()
                    ?: return@fn longArrayOf(-8L)
                ctx.stroke(ops, style)
                longArrayOf(0L)
            },
            fn("canvas", "draw_text", listOf(i32, i32, i32, f32, f32, f32, i32, f32, f32, f32, f32), listOf(i32)) {
                    inst,
                    args,
                ->
                val ctx = (hostStore.get(args[0].toInt()) as? AidokuStoreItem.CanvasItem)?.canvas
                    ?: return@fn longArrayOf(-1L)
                val text = readString(inst.memory(), args[1].toInt(), args[2].toInt())
                    ?: return@fn longArrayOf(-9L)
                val font = (hostStore.get(args[6].toInt()) as? AidokuStoreItem.FontItem)?.font
                ctx.drawText(
                    text = text,
                    size = Value.longToFloat(args[3]),
                    x = Value.longToFloat(args[4]),
                    y = Value.longToFloat(args[5]),
                    font = font,
                    r = Value.longToFloat(args[7]),
                    g = Value.longToFloat(args[8]),
                    b = Value.longToFloat(args[9]),
                    a = Value.longToFloat(args[10]),
                )
                longArrayOf(0L)
            },
            fn("canvas", "get_image", listOf(i32), listOf(i32)) { _, args ->
                val ctx = (hostStore.get(args[0].toInt()) as? AidokuStoreItem.CanvasItem)?.canvas
                    ?: return@fn longArrayOf(-1L)
                val snap = ctx.snapshotImage() ?: return@fn longArrayOf(-5L)
                longArrayOf(hostStore.put(AidokuStoreItem.ImageItem(snap)).toLong())
            },
            fn("canvas", "new_font", listOf(i32, i32), listOf(i32)) { inst, args ->
                val name = readString(inst.memory(), args[0].toInt(), args[1].toInt())
                    ?: return@fn longArrayOf(-9L)
                val font = canvasBackend.newFont(name)
                longArrayOf(hostStore.put(AidokuStoreItem.FontItem(font)).toLong())
            },
            fn("canvas", "system_font", listOf(i32), listOf(i32)) { _, args ->
                val font = canvasBackend.systemFont(args[0].toInt())
                longArrayOf(hostStore.put(AidokuStoreItem.FontItem(font)).toLong())
            },
            fn("canvas", "load_font", listOf(i32, i32), listOf(i32)) { _, _ ->
                longArrayOf(-11L)
            },
            fn("canvas", "new_image", listOf(i32, i32), listOf(i32)) { inst, args ->
                val mem = inst.memory()
                val len = args[1].toInt()
                val data = if (checkBounds(mem, args[0].toInt(), len)) {
                    readBytes(mem, args[0].toInt(), len)
                } else {
                    return@fn longArrayOf(-3L)
                }
                val img = canvasBackend.decodeImage(data) ?: return@fn longArrayOf(-3L)
                longArrayOf(hostStore.put(AidokuStoreItem.ImageItem(img)).toLong())
            },
            fn("canvas", "get_image_data", listOf(i32), listOf(i32)) { _, args ->
                val img = (hostStore.get(args[0].toInt()) as? AidokuStoreItem.ImageItem)?.image
                    ?: return@fn longArrayOf(-2L)
                val png = img.encodePng() ?: return@fn longArrayOf(-3L)
                longArrayOf(hostStore.put(AidokuStoreItem.RawBytes(png)).toLong())
            },
            fn("canvas", "get_image_width", listOf(i32), listOf(f32)) { _, args ->
                val img = (hostStore.get(args[0].toInt()) as? AidokuStoreItem.ImageItem)?.image
                val w = img?.width ?: -2f
                longArrayOf(Value.floatToLong(w))
            },
            fn("canvas", "get_image_height", listOf(i32), listOf(f32)) { _, args ->
                val img = (hostStore.get(args[0].toInt()) as? AidokuStoreItem.ImageItem)?.image
                val h = img?.height ?: -2f
                longArrayOf(Value.floatToLong(h))
            },

            // =========================================================
            // js / webview stubs for optional module imports
            // =========================================================
            fn("js", "context_create", none, listOf(i32)) { _, _ -> longArrayOf(-1L) },
            fn("js", "context_eval", listOf(i32, i32, i32), listOf(i32)) { _, _ -> longArrayOf(-2L) },
            fn("js", "context_eval_async", listOf(i32, i32, i32), listOf(i32)) { _, _ -> longArrayOf(-2L) },
            fn("js", "context_get", listOf(i32, i32, i32), listOf(i32)) { _, _ -> longArrayOf(-2L) },
            fn("js", "webview_create", none, listOf(i32)) { _, _ -> longArrayOf(-1L) },
            fn("js", "webview_set_rule_list", listOf(i32, i32, i32), listOf(i32)) { _, _ -> longArrayOf(-6L) },
            fn("js", "webview_load", listOf(i32, i32), listOf(i32)) { _, _ -> longArrayOf(-5L) },
            fn("js", "webview_load_html", listOf(i32, i32, i32, i32, i32), listOf(i32)) { _, _ -> longArrayOf(-3L) },
            fn("js", "webview_wait_for_load", listOf(i32), listOf(i32)) { _, _ -> longArrayOf(-1L) },
            fn("js", "webview_eval", listOf(i32, i32, i32), listOf(i32)) { _, _ -> longArrayOf(-4L) },
            fn("js", "webview_eval_async", listOf(i32, i32, i32), listOf(i32)) { _, _ -> longArrayOf(-4L) },
            fn("js", "webview_add_user_script", listOf(i32, i32, i32, i32, i32), listOf(i32)) { _, _ ->
                longArrayOf(-3L)
            },
            fn("js", "webview_get_cookies", listOf(i32), listOf(i32)) { _, _ -> longArrayOf(-8L) },
            fn("js", "webview_delete_cookie", listOf(i32, i32, i32, i32, i32, i32, i32), listOf(i32)) { _, _ ->
                longArrayOf(-8L)
            },
        )

        store.addFunction(*allFunctions.toTypedArray())
    }

    private fun resolveHtmlNode(rid: Int): Pair<Node, String>? {
        return when (val item = hostStore.get(rid)) {
            is AidokuStoreItem.HtmlDoc -> item.doc to item.baseUri
            is AidokuStoreItem.HtmlElem -> item.element to item.baseUri
            is AidokuStoreItem.HtmlNodeRef -> item.node to item.baseUri
            else -> null
        }
    }

    private fun resolveSingleElement(rid: Int): Pair<Element, String>? {
        return when (val item = hostStore.get(rid)) {
            is AidokuStoreItem.HtmlDoc -> item.doc to item.baseUri
            is AidokuStoreItem.HtmlElem -> item.element to item.baseUri
            is AidokuStoreItem.HtmlNodeRef -> (item.node as? Element)?.let { it to item.baseUri }
            else -> null
        }
    }

    private fun readElementAttr(el: Element, key: String): String? {
        val value = el.attr(key)
        return if (key.startsWith("abs:", ignoreCase = true)) {
            value.takeIf { it.isNotEmpty() }
        } else if (el.hasAttr(key)) {
            value
        } else {
            null
        }
    }

    companion object {
        private const val MAX_MEMORY_SLICE = 32 * 1024 * 1024
        internal const val MAX_WASM_PAGES = 2048 // 128 MiB
    }
}
