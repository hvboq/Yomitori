package mihon.source.aidoku

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.backup.SourcePreferenceBackupPolicy
import eu.kanade.tachiyomi.source.model.Filter
import eu.kanade.tachiyomi.source.model.FilterList
import io.kotest.matchers.collections.shouldBeEmpty
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.kotest.matchers.shouldNotBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.io.File

class AidokuFilterAndSettingsMapperTest {

    @Test
    fun `filter mapper handles listings hidesFiltersWhileSearching multiSelect defaults and check toggles`() {
        val defs = listOf(
            AixFilterDef(type = "text", id = "author", title = "Author"),
            AixFilterDef(
                type = "sort",
                id = "sort",
                title = "Sort",
                canAscend = false,
                default = buildJsonObject {
                    put("index", JsonPrimitive(1))
                    put("ascending", JsonPrimitive(true))
                },
                options = listOf("Popular", "Updated", "Title"),
            ),
            AixFilterDef(
                type = "check",
                title = "Other options",
                name = "Has available chapters",
                canExclude = false,
                default = JsonPrimitive(true),
            ),
            AixFilterDef(
                type = "check",
                id = "explicit",
                name = "Explicit",
                canExclude = true,
            ),
            AixFilterDef(
                type = "multi-select",
                id = "categories",
                title = "Categories",
                options = listOf("Manga", "Doujinshi", "CG"),
                ids = listOf("f_manga", "f_doujinshi", "f_cg"),
                defaultIncluded = listOf("f_manga", "f_doujinshi"),
            ),
            AixFilterDef(
                type = "select",
                id = "rating",
                title = "Min Rating",
                options = listOf("Any", "3 stars"),
                ids = listOf("0", "3"),
                default = JsonPrimitive("3"),
            ),
            AixFilterDef(type = "range", id = "pages", title = "Pages", min = 1f, max = 500f),
        )
        val listings = listOf(
            AidokuListing("popular", "Popular"),
            AidokuListing("recent", "Recent"),
        )

        val filterList = AidokuFilterMapper.toMihonFilterList(defs, listings)
        (filterList[0] as AidokuListingFilter).state = 2
        val checkFilter = filterList.filterIsInstance<AidokuCheckFilter>().first()
        checkFilter.state shouldBe true
        checkFilter.state = false // User unchecked a default=true filter
        val triFilter = filterList.filterIsInstance<AidokuTriCheckFilter>().first()
        triFilter.state = Filter.TriState.STATE_EXCLUDE
        val rangeFilter = filterList.filterIsInstance<AidokuRangeGroup>().first()
        rangeFilter.state[0].state = "10"
        rangeFilter.state[1].state = "90"

        val (selectedListing, values) = AidokuFilterMapper.fromMihonFilterList(
            filters = filterList,
            hasQuery = false,
            hidesFiltersWhileSearching = true,
        )
        selectedListing shouldBe AidokuListing("recent", "Recent")
        values shouldContainExactly listOf(
            AidokuFilterValue.Sort("sort", 1, false), // canAscend = false enforced
            AidokuFilterValue.Check("Other options", 0), // default=true explicitly unchecked -> 0
            AidokuFilterValue.Check("explicit", 2),
            AidokuFilterValue.MultiSelect("categories", listOf("f_manga", "f_doujinshi"), emptyList()),
            AidokuFilterValue.Select("rating", "3"),
            AidokuFilterValue.Range("pages", 10f, 90f),
        )

        val (searchListing, searchValues) = AidokuFilterMapper.fromMihonFilterList(
            filters = filterList,
            hasQuery = true,
            hidesFiltersWhileSearching = true,
        )
        searchListing shouldBe null
        searchValues.shouldBeEmpty()
    }

    @Test
    fun `chapter key and page descriptor preserve special characters and context`() {
        val encodedChapter = AidokuChapterKey.encode("manga/12?a=1&b=2", "ch/한글%20#3")
        AidokuChapterKey.decode(encodedChapter) shouldBe ("manga/12?a=1&b=2" to "ch/한글%20#3")

        val ctx = mapOf("key" to "abc=123", "Referer" to "https://example.org/read")
        val encodedPage = AidokuPageDescriptor.encodeUrl("https://cdn.example.org/p1.webp", ctx)
        AidokuPageDescriptor.decodeUrl(encodedPage) shouldBe ("https://cdn.example.org/p1.webp" to ctx)

        val baseUrl = "https://cdn.example.org/strip.jpg"
        AidokuPageDescriptor.cacheKeyImageUrl(baseUrl, null) shouldBe baseUrl
        AidokuPageDescriptor.cacheKeyImageUrl(baseUrl, emptyMap()) shouldBe baseUrl

        val key0 = AidokuPageDescriptor.cacheKeyImageUrl(baseUrl, mapOf("slice" to "0", "slices" to "2"))
        val key0Reordered = AidokuPageDescriptor.cacheKeyImageUrl(baseUrl, mapOf("slices" to "2", "slice" to "0"))
        val key1 = AidokuPageDescriptor.cacheKeyImageUrl(baseUrl, mapOf("slice" to "1", "slices" to "2"))
        key0 shouldBe key0Reordered
        (key0 != key1) shouldBe true
        key0.startsWith("$baseUrl#aidoku-ctx=") shouldBe true
        AidokuPageDescriptor.cacheKeyImageUrl("https://cdn.example.org/p.jpg#existing", ctx)
            .startsWith("https://cdn.example.org/p.jpg#existing&aidoku-ctx=") shouldBe true
        key0.toHttpUrlOrNull().shouldNotBe(null)
    }

    @Test
    fun `defaults store handles seeding language cross-lookup kind 6 null and runtime blobs`() {
        val prefs = InMemorySharedPreferences()
        val manifest = AixSourceJson(
            info = AixSourceInfo(
                id = "multi.test",
                name = "Test",
                version = 1,
                urls = listOf("https://a.example", "https://b.example"),
                languages = listOf("en", "ko", "ja"),
            ),
            config = AixSourceConfig(
                languageSelectType = "single",
                allowsBaseUrlSelect = true,
            ),
        )
        val settings = listOf(
            AixSettingDef(type = "switch", key = "dataSaver", default = JsonPrimitive(true)),
            AixSettingDef(type = "text", key = "ipb_member_id", default = JsonPrimitive("999")),
        )
        val backend = SharedPreferencesAidokuDefaultsBackend(prefs, manifest, settings)
        val store = AidokuDefaultsStore(backend, manifest, settings, deviceLanguage = "ko")

        (store.getRaw("language") as AidokuDefaultValue.Str).value shouldBe "ko"
        (store.getRaw("languages") as AidokuDefaultValue.StrList).values shouldContainExactly listOf("ko")
        (store.getRaw("url") as AidokuDefaultValue.Str).value shouldBe "https://a.example"
        (store.getRaw("dataSaver") as AidokuDefaultValue.Bool).value shouldBe true

        val listBytes = AidokuPostcard.encodeStringList(listOf("second", "first"))
        store.setFromWasm("defaults_hash.keys", kind = 5, data = listBytes) shouldBe true
        (store.getRaw("defaults_hash.keys") as AidokuDefaultValue.StrList).values shouldContainExactly
            listOf("second", "first")

        // kind == 6 clears key cleanly
        store.setFromWasm("defaults_hash.keys", kind = 6, data = null) shouldBe true
        store.getEncoded("defaults_hash.keys") shouldBe null
    }

    @Test
    fun `backup policy marks aidoku secrets and prefixed runtime blobs as sensitive`() {
        SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey("ipb_member_id") shouldBe true
        SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey("ipb_pass_hash") shouldBe true
        SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey("igneous") shouldBe true
        SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey(
            "${SharedPreferencesAidokuDefaultsBackend.RT_PREFIX}ipb_member_id",
        ) shouldBe
            true
        SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey(
            "${SharedPreferencesAidokuDefaultsBackend.RT_PREFIX}apiKey",
        ) shouldBe
            true

        SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey("titlePreference") shouldBe false
        SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey("coverQuality") shouldBe false
        SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey(
            "${SharedPreferencesAidokuDefaultsBackend.RT_PREFIX}titlePreference",
        ) shouldBe
            false
    }

    @Test
    fun `uri policy accepts external aix files and rejects unsafe internal paths or providers`(@TempDir tempDir: File) {
        val context = mockk<Context>(relaxed = true)
        every { context.packageName } returns "app.yomitori.yakuyomi"
        val privDir = File(tempDir, "priv").apply { mkdirs() }
        every { context.dataDir } returns privDir
        every { context.filesDir } returns File(privDir, "files").apply { mkdirs() }
        every { context.cacheDir } returns File(privDir, "cache").apply { mkdirs() }
        every { context.noBackupFilesDir } returns File(privDir, "nobackup").apply { mkdirs() }
        every { context.codeCacheDir } returns File(privDir, "codecache").apply { mkdirs() }

        val extFile = File(tempDir, "download/sample.aix").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1))
        }
        val safeFileUri = mockUri(scheme = "file", path = extFile.absolutePath)
        AixUriPolicy.isSafeExternalAixUri(
            context = context,
            uri = safeFileUri,
            myUidProvider = { 10001 },
            providerOwnershipResolver = { null },
        ) shouldBe true

        val privateFileUri = mockUri(scheme = "file", path = File(privDir, "files/secret.aix").absolutePath)
        AixUriPolicy.isSafeExternalAixUri(
            context = context,
            uri = privateFileUri,
            myUidProvider = { 10001 },
            providerOwnershipResolver = { null },
        ) shouldBe false

        val wrongExtUri = mockUri(scheme = "file", path = File(tempDir, "download/other.zip").absolutePath)
        AixUriPolicy.isSafeExternalAixUri(
            context = context,
            uri = wrongExtUri,
            myUidProvider = { 10001 },
            providerOwnershipResolver = { null },
        ) shouldBe false

        val contentWithDisplayName = mockUri(
            scheme = "content",
            authority = "com.android.externalstorage.documents",
            path = "/document/1234",
            lastSegment = "1234",
        )
        AixUriPolicy.isSafeExternalAixUri(
            context = context,
            uri = contentWithDisplayName,
            myUidProvider = { 10001 },
            providerOwnershipResolver = { AixUriPolicy.ProviderOwnership("com.android.externalstorage", 10020) },
            displayNameResolver = { "ja.mangamura.aix" },
        ) shouldBe true

        val unsafeContactsUri = mockUri(
            scheme = "content",
            authority = "com.android.contacts",
            path = "/people/1.aix",
            lastSegment = "1.aix",
        )
        AixUriPolicy.isSafeExternalAixUri(
            context = context,
            uri = unsafeContactsUri,
            myUidProvider = { 10001 },
            providerOwnershipResolver = { null },
            displayNameResolver = { "1.aix" },
        ) shouldBe false
    }

    @Test
    fun `header sanitizer encodes non-ASCII Referer URLs and rejects CRLF injection`() {
        AidokuHostStore.sanitizeHeaderValue("Referer", "https://mangadex.org/") shouldBe "https://mangadex.org/"
        AidokuHostStore.sanitizeHeaderValue(
            "Referer",
            "https://mangamura.me/manga/ワンパンマン/ja/chapter-1",
        ) shouldBe "https://mangamura.me/manga/%E3%83%AF%E3%83%B3%E3%83%91%E3%83%B3%E3%83%9E%E3%83%B3/ja/chapter-1"
        AidokuHostStore.sanitizeHeaderValue(
            "Referer",
            "https://mangamura.me/manga/one%20punch/ja/ch-1",
        ) shouldBe "https://mangamura.me/manga/one%20punch/ja/ch-1"
        AidokuHostStore.sanitizeHeaderValue("X-Custom", "café") shouldBe "caf%C3%A9"
        AidokuHostStore.sanitizeHeaderValue("Referer", "https://evil.invalid/\r\nX-Injected: 1") shouldBe null
        AidokuHostStore.sanitizeHeaderValue("Referer", "https://evil.invalid/\u0000") shouldBe null
    }

    @Test
    fun `hasConfigurableSettings reflects settings count multi-language and selectable baseUrl`() {
        fun pkg(
            langs: List<String> = listOf("ja"),
            urls: List<String>? = null,
            allowsBaseUrlSelect: Boolean? = null,
            settings: List<AixSettingDef> = emptyList(),
        ): AixInstalledPackage {
            return AixInstalledPackage(
                aidokuId = "test.source",
                sourceId = 1L,
                directory = File("."),
                manifest = AixSourceJson(
                    info = AixSourceInfo(
                        id = "test.source",
                        name = "Test",
                        version = 1,
                        urls = urls,
                        languages = langs,
                    ),
                    config = AixSourceConfig(allowsBaseUrlSelect = allowsBaseUrlSelect),
                ),
                filters = emptyList(),
                settings = settings,
                wasmFile = File("main.wasm"),
                iconFile = null,
                sha256 = "0000",
                installedAt = 0L,
                effectiveLang = langs.firstOrNull() ?: "all",
                baseUrl = urls?.firstOrNull() ?: "https://example.org",
            )
        }

        pkg().hasConfigurableSettings shouldBe false
        pkg(langs = listOf("en", "ja")).hasConfigurableSettings shouldBe true
        pkg(settings = listOf(AixSettingDef(type = "switch", key = "k", title = "T"))).hasConfigurableSettings shouldBe
            true
        pkg(urls = listOf("https://a.invalid", "https://b.invalid"), allowsBaseUrlSelect = false)
            .hasConfigurableSettings shouldBe false
        pkg(urls = listOf("https://a.invalid", "https://b.invalid"), allowsBaseUrlSelect = true)
            .hasConfigurableSettings shouldBe true
    }

    private fun mockUri(
        scheme: String,
        authority: String? = null,
        path: String? = null,
        lastSegment: String? = null,
    ): Uri {
        return mockk {
            every { this@mockk.scheme } returns scheme
            every { this@mockk.authority } returns authority
            every { this@mockk.path } returns path
            every { lastPathSegment } returns lastSegment
        }
    }
}
