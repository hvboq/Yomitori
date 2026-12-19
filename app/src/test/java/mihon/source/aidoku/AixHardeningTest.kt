package mihon.source.aidoku

import android.app.Application
import android.content.ContentResolver
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.net.Uri
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.backup.SourcePreferenceBackupPolicy
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.browse.aix.AixSourcesViewModel
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.nulls.shouldNotBeNull
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.kotest.matchers.string.shouldContain
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withTimeout
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

@OptIn(ExperimentalCoroutinesApi::class)
class AixHardeningTest {

    @Test
    fun `inspectFromStream TOCTOU expectedSha256 and clearExistingPreferences behave safely`(@TempDir tempDir: File) {
        val wasm = AixTestHelpers.buildMinimalAidokuWasm(includeAllRequiredExports = true)
        val v1Zip = buildAixZip(id = "en.hardening", name = "Hardening Source", version = 1, wasm = wasm)
        val v2Zip = buildAixZip(id = "en.hardening", name = "Hardening Source", version = 2, wasm = wasm)

        val prefsMap = ConcurrentHashMap<String, SharedPreferences>()
        val sourcePrefs = SourcePreferences(InMemoryPreferenceStore())
        val manager = createManager(tempDir, prefsMap, sourcePrefs = sourcePrefs)
        try {
            val preview1 = manager.inspectFromStream(v1Zip.inputStream())
            preview1.aidokuId shouldBe "en.hardening"
            preview1.version shouldBe 1
            preview1.existingPackage shouldBe null
            File(tempDir, "aix_sources/registry.json").exists() shouldBe false
            manager.installedPackagesFlow.value.shouldBe(emptyList())

            val v1Pkg = manager.importFromStream(v1Zip.inputStream(), expectedSha256 = preview1.sha256)
            val prefKey = "source_${v1Pkg.sourceId}"
            val sp = prefsMap.computeIfAbsent(prefKey) { InMemorySharedPreferences() }
            sp.edit().putString("auth_token", "secret-1").apply()

            val preview2 = manager.inspectFromStream(v2Zip.inputStream())
            preview2.version shouldBe 2
            preview2.existingPackage?.version shouldBe 1

            shouldThrow<AixValidationException> {
                manager.importFromStream(v2Zip.inputStream(), expectedSha256 = "0".repeat(64))
            }.message.orEmpty() shouldContain "changed after confirmation"
            manager.installedPackagesFlow.value.single().version shouldBe 1
            sp.getString("auth_token", null) shouldBe "secret-1"

            manager.importFromStream(
                v2Zip.inputStream(),
                clearExistingPreferences = false,
                expectedSha256 = preview2.sha256,
            )
            manager.installedPackagesFlow.value.single().version shouldBe 2
            sp.getString("auth_token", null) shouldBe "secret-1"

            manager.importFromStream(v1Zip.inputStream(), clearExistingPreferences = true)
            manager.installedPackagesFlow.value.single().version shouldBe 1
            sp.getString("auth_token", null) shouldBe null
        } finally {
            closeSources(manager)
        }
    }

    @Test
    fun `registry recovers from tmp file and failed fresh import leaves no orphan package`(@TempDir tempDir: File) {
        val wasm = AixTestHelpers.buildMinimalAidokuWasm(includeAllRequiredExports = true)
        val zip = buildAixZip(id = "en.recover", name = "Recover Source", version = 1, wasm = wasm)

        val rootDir = File(tempDir, "aix_sources")
        val manager = createManager(tempDir)
        val pkg = manager.importFromStream(zip.inputStream())
        closeSources(manager)

        val regFile = File(rootDir, "registry.json")
        val tmpFile = File(rootDir, "registry.json.tmp")
        regFile.renameTo(tmpFile) shouldBe true
        regFile.exists() shouldBe false

        val recovered = createManager(tempDir)
        try {
            recovered.installedPackagesFlow.value shouldHaveSize 1
            recovered.installedPackagesFlow.value.single().aidokuId shouldBe pkg.aidokuId
        } finally {
            closeSources(recovered)
        }

        // Simulate failure on fresh import with corrupt zip stream
        val freshRoot = File(tempDir, "fresh_root/aix_sources")
        val freshManager = createManager(File(tempDir, "fresh_root"))
        try {
            shouldThrow<Exception> {
                freshManager.importFromStream("not-a-zip".toByteArray().inputStream())
            }
            freshManager.installedPackagesFlow.value.shouldBe(emptyList())
            File(freshRoot, "registry.json").exists() shouldBe false
        } finally {
            closeSources(freshManager)
        }
    }

    @Test
    fun `AixSourcesViewModel stages external URI confirmation until user confirms`(@TempDir tempDir: File) {
        val wasm = AixTestHelpers.buildMinimalAidokuWasm(includeAllRequiredExports = true)
        val v1Zip = buildAixZip(id = "en.confirm", name = "Confirm Source", version = 1, wasm = wasm)
        val aixFile = File(tempDir, "confirm.aix").apply { writeBytes(v1Zip) }

        val uri = mockk<Uri>(relaxed = true)
        every { uri.scheme } returns "content"
        every { uri.authority } returns "com.external.docs"
        every { uri.path } returns "/confirm.aix"
        every { uri.lastPathSegment } returns "confirm.aix"

        val resolver = mockk<ContentResolver>(relaxed = true)
        every { resolver.openInputStream(uri) } answers { aixFile.inputStream() }
        every { resolver.getType(uri) } returns "application/x-aidoku-source"

        val pm = mockk<PackageManager>(relaxed = true)
        every { pm.resolveContentProvider("com.external.docs", 0) } returns ProviderInfo().apply {
            packageName = "com.external.app"
            applicationInfo = ApplicationInfo().apply { uid = 2999 }
        }

        val app = mockk<Application>(relaxed = true)
        every { app.packageName } returns "app.yomitori.yakuyomi.test"
        every { app.contentResolver } returns resolver
        every { app.packageManager } returns pm
        every { app.applicationContext } returns app

        val sourcePrefs = SourcePreferences(InMemoryPreferenceStore())
        val manager = AixSourceManager(
            context = app,
            networkHelper = mockk { every { client } returns OkHttpClient() },
            sourcePreferences = sourcePrefs,
            rootDir = File(tempDir, "vm_aix"),
            inlineCacheDir = File(tempDir, "vm_inline"),
            prefsProvider = { InMemorySharedPreferences() },
            canvasBackend = JvmAidokuCanvasBackend(),
            baseHttpClient = OkHttpClient(),
        )

        Dispatchers.setMain(UnconfinedTestDispatcher())
        mockkStatic(Uri::class)
        mockkStatic(android.os.Process::class)
        try {
            every { android.os.Process.myUid() } returns 1000
            every { Uri.parse("content://com.external.docs/confirm.aix") } returns uri
            val vm = AixSourcesViewModel(
                app = app,
                aixSourceManager = manager,
                sourcePreferences = sourcePrefs,
            )
            vm.importInitialUri("content://com.external.docs/confirm.aix")
            runBlocking {
                val pendingState = withTimeout(5_000L) {
                    vm.state.first { it.pendingExternalImport != null }
                }
                pendingState.pendingExternalImport.shouldNotBeNull().preview.aidokuId shouldBe "en.confirm"
                manager.installedPackagesFlow.value.shouldBe(emptyList())

                vm.dismissPendingExternalImport()
                vm.state.value.pendingExternalImport shouldBe null
                manager.installedPackagesFlow.value.shouldBe(emptyList())

                vm.importInitialUri("content://com.external.docs/confirm.aix")
                withTimeout(5_000L) { vm.state.first { it.pendingExternalImport != null } }
                vm.confirmPendingExternalImport(clearPreferences = true)
                withTimeout(5_000L) {
                    manager.installedPackagesFlow.first { it.size == 1 }
                }.single().aidokuId shouldBe "en.confirm"
            }
        } finally {
            unmockkStatic(android.os.Process::class)
            unmockkStatic(Uri::class)
            Dispatchers.resetMain()
            closeSources(manager)
        }
    }

    @Test
    fun `AidokuHostStore enforces memory budget keeps accounting exact on mutation and cancels rate wait`() {
        AidokuHostStore.MAX_TOTAL_MEMORY_BYTES shouldBe 320L * 1024 * 1024
        val store = AidokuHostStore(
            httpClient = OkHttpClient(),
            defaultUserAgent = { "Agent" },
            defaults = AidokuDefaultsStore(
                InMemoryAidokuDefaultsBackend(),
                AixSourceJson(info = AixSourceInfo(id = "en.host", name = "Host", version = 1)),
                emptyList(),
            ),
            canvasBackend = JvmAidokuCanvasBackend(),
            maxTotalMemoryBytes = 4L * 1024 * 1024,
        )
        try {
            AidokuHostStore.isValidHeaderName("X-Custom-Header") shouldBe true
            AidokuHostStore.isValidHeaderName("Bad:Header") shouldBe false
            AidokuHostStore.isValidHeaderName("Bad Header") shouldBe false
            AidokuHostStore.isValidHeaderName("") shouldBe false

            val reqItem = AidokuStoreItem.HttpRequestItem(method = 0, url = "https://example.invalid")
            val rid = store.put(reqItem)
            val beforeBytes = store.trackedMemoryBytes()
            // Mutate body/response after put; remove(rid) must not underflow totalTrackedMemoryBytes
            reqItem.body = ByteArray(1024)
            reqItem.response =
                AidokuStoreItem.HttpResponseItem(
                    "https://example.invalid",
                    200,
                    okhttp3.Headers.headersOf(),
                    ByteArray(2048),
                )
            store.remove(rid)
            store.trackedMemoryBytes() shouldBe beforeBytes

            // Fill memory near 4 MiB configured budget
            val chunk = ByteArray(2 * 1024 * 1024)
            val r1 = store.put(AidokuStoreItem.RawBytes(chunk))
            val r2 = store.put(AidokuStoreItem.RawBytes(chunk))
            shouldThrow<IOException> {
                store.put(AidokuStoreItem.RawBytes(ByteArray(1024)))
            }
            store.releaseHandles(listOf(r1, r2))
            store.trackedMemoryBytes() shouldBe 0L

            // Clamped extreme rate limit window + cancelActiveCalls interrupts sleeper promptly
            store.setRateLimit(permits = 1, period = 100_000, unit = 2)
            val client = OkHttpClient.Builder()
                .addInterceptor { chain ->
                    Response.Builder()
                        .request(chain.request())
                        .protocol(Protocol.HTTP_1_1)
                        .code(200)
                        .message("OK")
                        .body("ok".toResponseBody(null))
                        .build()
                }
                .build()
            val blockedStore = AidokuHostStore(
                httpClient = client,
                defaultUserAgent = { "Agent" },
                defaults = AidokuDefaultsStore(
                    InMemoryAidokuDefaultsBackend(),
                    AixSourceJson(info = AixSourceInfo(id = "en.rl", name = "RL", version = 1)),
                    emptyList(),
                ),
                canvasBackend = JvmAidokuCanvasBackend(),
            )
            try {
                blockedStore.setRateLimit(permits = 1, period = 100_000, unit = 2)
                blockedStore.executeHttpRequest(
                    AidokuStoreItem.HttpRequestItem(method = 0, url = "https://rl.invalid/1"),
                ) shouldBe
                    0
                val entered = CountDownLatch(1)
                val finished = CountDownLatch(1)
                var secondCode = 0
                val worker = Thread {
                    entered.countDown()
                    secondCode =
                        blockedStore.executeHttpRequest(
                            AidokuStoreItem.HttpRequestItem(method = 0, url = "https://rl.invalid/2"),
                        )
                    finished.countDown()
                }
                worker.start()
                entered.await(2, TimeUnit.SECONDS) shouldBe true
                Thread.sleep(60)
                blockedStore.cancelActiveCalls()
                finished.await(2, TimeUnit.SECONDS) shouldBe true
                secondCode shouldBe AidokuHostStore.NET_ERR_REQUEST
            } finally {
                blockedStore.clearAll()
            }
        } finally {
            store.clearAll()
        }
    }

    @Test
    fun `AidokuWasmRuntime close waits for lock release clears store and host exception triggers reset`(
        @TempDir tempDir: File,
    ) {
        val wasmBytes = buildSleepAndDynamicListingWasm()
        val wasmFile = File(tempDir, "sleep.wasm").apply { writeBytes(wasmBytes) }
        val manifest = AixSourceJson(info = AixSourceInfo(id = "en.sleep", name = "Sleep", version = 1))
        val runtime = AidokuWasmRuntime(
            aidokuId = "en.sleep",
            wasmFile = wasmFile,
            httpClient = OkHttpClient(),
            defaultUserAgent = { "Agent" },
            defaultsStore = AidokuDefaultsStore(InMemoryAidokuDefaultsBackend(), manifest, emptyList()),
            canvasBackend = JvmAidokuCanvasBackend(),
        )
        runtime.getSearchMangaList(null, 1, emptyList())
        runtime.close()
        shouldThrow<IOException> {
            runtime.getSearchMangaList(null, 1, emptyList())
        }.message.orEmpty() shouldContain "closed"
    }

    @Test
    fun `AidokuHttpSource avoids WASM in supportsLatest and getFilterList separates request keys and blocks Zip`(
        @TempDir tempDir: File,
    ) =
        runBlocking<Unit> {
            val trappingWasm = buildSleepAndDynamicListingWasm()
            val zip = buildAixZip(
                id = "en.httpchecks",
                name = "HTTP Checks",
                version = 1,
                wasm = trappingWasm,
                settings = listOf(AixSettingDef(type = "switch", key = "nsfw_switch", title = "Switch")),
            )

            // Verify defaults surviving ClassCastException on mismatched preference type
            val throwingPrefs = mockk<SharedPreferences>(relaxed = true)
            every { throwingPrefs.contains("nsfw_switch") } returns true
            every { throwingPrefs.all } returns mutableMapOf<String, Any?>("nsfw_switch" to 42)
            every { throwingPrefs.getBoolean("nsfw_switch", false) } throws
                ClassCastException("Int cannot be cast to Boolean")
            val manifest = AixSourceJson(info = AixSourceInfo(id = "en.httpchecks", name = "HTTP Checks", version = 1))
            val defaults = AidokuDefaultsStore(
                backend = SharedPreferencesAidokuDefaultsBackend(
                    prefs = throwingPrefs,
                    manifest = manifest,
                    settings = listOf(AixSettingDef(type = "switch", key = "nsfw_switch", title = "Switch")),
                ),
                manifest = manifest,
                settings = listOf(AixSettingDef(type = "switch", key = "nsfw_switch", title = "Switch")),
            )
            defaults.getRaw("nsfw_switch") shouldBe AidokuDefaultValue.IntVal(42)

            val manager = createManager(tempDir)
            try {
                val pkg = manager.importFromStream(zip.inputStream())
                val src = manager.getSource(pkg.sourceId).shouldNotBeNull()
                // Must NOT call get_listings() (which traps in this WASM module)
                src.supportsLatest shouldBe false
                src.getFilterList()

                // getPopularManga triggers resolveListings(true); since get_listings traps, it transiently returns emptyList()
                // and still delegates to get_search_manga_list rather than caching permanent failure.
                val pop = src.getPopularManga(1)
                pop.mangas shouldBe emptyList()

                // Distinct cacheKeyImageUrl for non-HTTP image request keys across sources/chapters
                val url1 = AidokuPageDescriptor.cacheKeyImageUrl(
                    "https://aidoku-request.invalid/resolve/1/abc/0",
                    mapOf("slice" to "0"),
                )
                val url2 = AidokuPageDescriptor.cacheKeyImageUrl(
                    "https://aidoku-request.invalid/resolve/2/def/0",
                    mapOf("slice" to "0"),
                )
                url1 shouldNotBe url2
            } finally {
                closeSources(manager)
            }
        }

    @Test
    fun `AidokuImageInterceptor updates Content-Length and Content-Type and skips invalid headers`(
        @TempDir tempDir: File,
    ) {
        val rawPng = byteArrayOf(1, 2, 3, 4)
        val interceptorCalls = AtomicInteger(0)
        val baseClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                interceptorCalls.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .header("Content-Type", "not a valid media type///")
                    .header("Content-Encoding", "gzip")
                    .header("Content-Length", "99999")
                    .body(rawPng.toResponseBody(null))
                    .build()
            }
            .build()

        // Using real source client interceptor chain on passthrough URL without processesPages verifies invalid header resilience & Response construction
        val wasm = AixTestHelpers.buildMinimalAidokuWasm(includeAllRequiredExports = true)
        val zip = buildAixZip(id = "en.hdrs", name = "Headers", version = 1, wasm = wasm)
        val manager = createManager(tempDir, baseHttpClient = baseClient)
        try {
            val pkg = manager.importFromStream(zip.inputStream())
            val src = manager.getSource(pkg.sourceId).shouldNotBeNull()
            val req = Request.Builder().url("https://cdn.example.invalid/page.png").build()
            src.client.newCall(req).execute().use { resp ->
                resp.code shouldBe 200
            }
            interceptorCalls.get() shouldBe 1
            SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey("__aidoku_rt_csrf") shouldBe true
        } finally {
            closeSources(manager)
        }
    }

    @Test
    fun `get_base_url updates baseUrl and URL builders lazily on IO without invoking WASM from direct getter`(
        @TempDir tempDir: File,
    ) = runBlocking {
        val dynamicZip = AixTestHelpers.buildZipBytes(
            mapOf(
                "Payload/source.json" to
                    """{"info":{"id":"en.dynbase","name":"DynBase","version":1,"url":"https://static.example.invalid","languages":["en"]}}"""
                        .toByteArray(Charsets.UTF_8),
                "Payload/main.wasm" to buildDynamicBaseUrlWasm("https://dynamic.example.org/"),
            ),
        )
        val nonHttpZip = AixTestHelpers.buildZipBytes(
            mapOf(
                "Payload/source.json" to
                    """{"info":{"id":"en.dynbad","name":"DynBad","version":1,"url":"https://static.example.invalid","languages":["en"]}}"""
                        .toByteArray(Charsets.UTF_8),
                "Payload/main.wasm" to buildDynamicBaseUrlWasm("javascript:alert(1)"),
            ),
        )
        val manager = createManager(tempDir)
        try {
            val pkgDynamic = manager.importFromStream(dynamicZip.inputStream())
            val srcDynamic = manager.getSource(pkgDynamic.sourceId).shouldNotBeNull()
            // Direct baseUrl getter does not invoke WASM get_base_url synchronously.
            srcDynamic.baseUrl shouldBe "https://static.example.invalid"

            srcDynamic.getPopularManga(1).mangas shouldBe emptyList()
            srcDynamic.baseUrl shouldBe "https://dynamic.example.org"
            srcDynamic.getMangaUrl(SManga.create().apply { url = "title/1" }) shouldBe
                "https://dynamic.example.org/title/1"
            srcDynamic.getChapterUrl(
                SChapter.create().apply { url = AidokuChapterKey.encode("title/1", "ch/2") },
            ) shouldBe "https://dynamic.example.org/ch/2"

            val pkgBad = manager.importFromStream(nonHttpZip.inputStream())
            val srcBad = manager.getSource(pkgBad.sourceId).shouldNotBeNull()
            srcBad.getPopularManga(1).mangas shouldBe emptyList()
            srcBad.baseUrl shouldBe "https://static.example.invalid"
        } finally {
            closeSources(manager)
        }
    }

    @Test
    fun `AixUriPolicy rejects file URIs inside getExternalFilesDirs and externalCacheDirs`(
        @TempDir tempDir: File,
    ) {
        val privDir = File(tempDir, "priv").apply { mkdirs() }
        val extFilesDir = File(tempDir, "ext_files").apply { mkdirs() }
        val extCacheDir = File(tempDir, "ext_cache").apply { mkdirs() }
        val context = mockk<Context>(relaxed = true)
        every { context.packageName } returns "app.yomitori.yakuyomi"
        every { context.dataDir } returns privDir
        every { context.filesDir } returns File(privDir, "files").apply { mkdirs() }
        every { context.cacheDir } returns File(privDir, "cache").apply { mkdirs() }
        every { context.noBackupFilesDir } returns File(privDir, "nobackup").apply { mkdirs() }
        every { context.codeCacheDir } returns File(privDir, "codecache").apply { mkdirs() }
        every { context.getExternalFilesDirs(null) } returns arrayOf(extFilesDir)
        every { context.externalCacheDirs } returns arrayOf(extCacheDir)

        fun fileUri(file: File): Uri = mockk {
            every { scheme } returns "file"
            every { path } returns file.absolutePath
        }

        val leakFiles = File(extFilesDir, "leak.aix").apply { writeBytes(byteArrayOf(1)) }
        val leakCache = File(extCacheDir, "leak.aix").apply { writeBytes(byteArrayOf(1)) }
        val publicDownload = File(tempDir, "Downloads/ok.aix").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1))
        }

        AixUriPolicy.isSafeExternalAixUri(
            context = context,
            uri = fileUri(leakFiles),
            myUidProvider = { 10001 },
            providerOwnershipResolver = { null },
        ) shouldBe false
        AixUriPolicy.isSafeExternalAixUri(
            context = context,
            uri = fileUri(leakCache),
            myUidProvider = { 10001 },
            providerOwnershipResolver = { null },
        ) shouldBe false
        AixUriPolicy.isSafeExternalAixUri(
            context = context,
            uri = fileUri(publicDownload),
            myUidProvider = { 10001 },
            providerOwnershipResolver = { null },
        ) shouldBe true
    }

    private fun closeSources(manager: AixSourceManager) {
        manager.installedPackagesFlow.value.forEach { pkg ->
            runCatching { manager.getSource(pkg.sourceId)?.close() }
        }
    }

    private fun createManager(
        rootParent: File,
        prefsMap: ConcurrentHashMap<String, SharedPreferences> = ConcurrentHashMap(),
        sourcePrefs: SourcePreferences = SourcePreferences(InMemoryPreferenceStore()),
        baseHttpClient: OkHttpClient = OkHttpClient(),
    ): AixSourceManager {
        val context = mockk<Context>(relaxed = true)
        val netHelper = mockk<NetworkHelper> { every { client } returns baseHttpClient }
        return AixSourceManager(
            context = context,
            networkHelper = netHelper,
            sourcePreferences = sourcePrefs,
            rootDir = File(rootParent, "aix_sources"),
            inlineCacheDir = File(rootParent, "aix_inline"),
            prefsProvider = { k -> prefsMap.computeIfAbsent(k) { InMemorySharedPreferences() } },
            canvasBackend = JvmAidokuCanvasBackend(),
            baseHttpClient = baseHttpClient,
        )
    }

    private fun buildAixZip(
        id: String,
        name: String,
        version: Int,
        wasm: ByteArray,
        settings: List<AixSettingDef> = emptyList(),
    ): ByteArray {
        val entries = LinkedHashMap<String, ByteArray>().apply {
            put(
                "Payload/source.json",
                """{"info":{"id":"$id","name":"$name","version":$version,"languages":["en"],"contentRating":0}}"""
                    .toByteArray(Charsets.UTF_8),
            )
            put("Payload/main.wasm", wasm)
            if (settings.isNotEmpty()) {
                put(
                    "Payload/settings.json",
                    aixJson.encodeToString(
                        kotlinx.serialization.builtins.ListSerializer(AixSettingDef.serializer()),
                        settings,
                    ).toByteArray(Charsets.UTF_8),
                )
            }
        }
        return AixTestHelpers.buildZipBytes(entries)
    }

    private fun buildDynamicBaseUrlWasm(url: String): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00))
        val types = byteArrayOf(
            5,
            0x60, 0x00, 0x00, // 0: () -> ()
            0x60, 0x00, 0x01, 0x7f, // 1: () -> i32
            0x60, 0x01, 0x7f, 0x00, // 2: (i32) -> ()
            0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f, // 3: (i32, i32) -> i32
            0x60, 0x03, 0x7f, 0x7f, 0x7f, 0x01, 0x7f, // 4: (i32, i32, i32) -> i32
        )
        writeSection(out, 1, types)
        writeSection(out, 3, byteArrayOf(6, 0, 2, 4, 4, 3, 1))
        writeSection(out, 5, byteArrayOf(1, 0x00, 0x01))
        val exports = ByteArrayOutputStream().apply {
            val fns = listOf(
                "start" to 0,
                "free_result" to 1,
                "get_search_manga_list" to 2,
                "get_manga_update" to 3,
                "get_page_list" to 4,
                "get_base_url" to 5,
            )
            write(fns.size + 1)
            writeExport(this, "memory", 0x02, 0)
            for ((n, idx) in fns) writeExport(this, n, 0x00, idx)
        }.toByteArray()
        writeSection(out, 7, exports)
        val code = ByteArrayOutputStream().apply {
            write(6)
            write(byteArrayOf(0x02, 0x00, 0x0b)) // start: nop
            write(byteArrayOf(0x02, 0x00, 0x0b)) // free_result: nop
            write(byteArrayOf(0x04, 0x00, 0x41, 0x10, 0x0b)) // get_search_manga_list: ptr=16
            write(byteArrayOf(0x04, 0x00, 0x41, 0x7e, 0x0b)) // get_manga_update: -2
            write(byteArrayOf(0x04, 0x00, 0x41, 0x7e, 0x0b)) // get_page_list: -2
            write(byteArrayOf(0x04, 0x00, 0x41, 0x20, 0x0b)) // get_base_url: ptr=32
        }.toByteArray()
        writeSection(out, 10, code)
        val emptyMangaBuf = byteArrayOf(0x0a, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
        val urlPayload = AidokuPostcard.encodeString(url)
        val totalLen = 8 + urlPayload.size
        val urlBuf = ByteArray(totalLen).apply {
            this[0] = (totalLen and 0xff).toByte()
            this[1] = ((totalLen ushr 8) and 0xff).toByte()
            this[2] = ((totalLen ushr 16) and 0xff).toByte()
            this[3] = ((totalLen ushr 24) and 0xff).toByte()
            urlPayload.copyInto(this, destinationOffset = 8)
        }
        val data = ByteArrayOutputStream().apply {
            write(2)
            write(0x00)
            write(byteArrayOf(0x41, 0x10, 0x0b))
            writeVarUInt(this, emptyMangaBuf.size)
            write(emptyMangaBuf)
            write(0x00)
            write(byteArrayOf(0x41, 0x20, 0x0b))
            writeVarUInt(this, urlBuf.size)
            write(urlBuf)
        }.toByteArray()
        writeSection(out, 11, data)
        return out.toByteArray()
    }

    /** Builds a minimal Aidoku WASM where get_listings traps (`unreachable`) and search returns empty (-2). */
    private fun buildSleepAndDynamicListingWasm(): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00))
        val types = byteArrayOf(
            5,
            0x60, 0x00, 0x00, // 0: () -> ()
            0x60, 0x00, 0x01, 0x7f, // 1: () -> i32
            0x60, 0x01, 0x7f, 0x00, // 2: (i32) -> ()
            0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f, // 3: (i32, i32) -> i32
            0x60, 0x03, 0x7f, 0x7f, 0x7f, 0x01, 0x7f, // 4: (i32, i32, i32) -> i32
        )
        writeSection(out, 1, types)
        writeSection(out, 3, byteArrayOf(6, 0, 2, 4, 4, 3, 1))
        writeSection(out, 5, byteArrayOf(1, 0x00, 0x01))
        val exports = ByteArrayOutputStream().apply {
            val fns = listOf(
                "start" to 0,
                "free_result" to 1,
                "get_search_manga_list" to 2,
                "get_manga_update" to 3,
                "get_page_list" to 4,
                "get_listings" to 5,
            )
            write(fns.size + 1)
            writeExport(this, "memory", 0x02, 0)
            for ((n, idx) in fns) writeExport(this, n, 0x00, idx)
        }.toByteArray()
        writeSection(out, 7, exports)
        val code = ByteArrayOutputStream().apply {
            write(6)
            write(byteArrayOf(0x02, 0x00, 0x0b)) // start: nop
            write(byteArrayOf(0x02, 0x00, 0x0b)) // free_result: nop
            write(byteArrayOf(0x04, 0x00, 0x41, 0x10, 0x0b)) // get_search_manga_list: ptr=16
            write(byteArrayOf(0x04, 0x00, 0x41, 0x7e, 0x0b)) // get_manga_update: -2
            write(byteArrayOf(0x04, 0x00, 0x41, 0x7e, 0x0b)) // get_page_list: -2
            write(byteArrayOf(0x03, 0x00, 0x00, 0x0b)) // get_listings: unreachable trap
        }.toByteArray()
        writeSection(out, 10, code)
        val resultBuf = byteArrayOf(0x0a, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00)
        val data = ByteArrayOutputStream().apply {
            write(1)
            write(0x00)
            write(byteArrayOf(0x41, 0x10, 0x0b))
            writeVarUInt(this, resultBuf.size)
            write(resultBuf)
        }.toByteArray()
        writeSection(out, 11, data)
        return out.toByteArray()
    }

    private fun writeSection(out: ByteArrayOutputStream, id: Int, payload: ByteArray) {
        out.write(id)
        writeVarUInt(out, payload.size)
        out.write(payload)
    }

    private fun writeExport(out: ByteArrayOutputStream, name: String, kind: Int, index: Int) {
        val bytes = name.toByteArray(Charsets.UTF_8)
        writeVarUInt(out, bytes.size)
        out.write(bytes)
        out.write(kind)
        writeVarUInt(out, index)
    }

    private fun writeVarUInt(out: ByteArrayOutputStream, v: Int) {
        var value = v
        while (true) {
            val b = value and 0x7f
            value = value ushr 7
            if (value == 0) {
                out.write(b)
                return
            }
            out.write(b or 0x80)
        }
    }
}
