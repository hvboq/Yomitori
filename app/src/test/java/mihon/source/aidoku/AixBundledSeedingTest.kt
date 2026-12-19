package mihon.source.aidoku

import android.content.Context
import android.content.SharedPreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.collections.shouldContainAll
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.collections.shouldNotContain
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.getAndSet
import java.io.File
import java.util.concurrent.ConcurrentHashMap

class AixBundledSeedingTest {

    private val expectedBundledFiles = listOf(
        "ja.mangamura.aix",
        "ja.rawkuma.aix",
        "ko.eleventoon.aix",
        "multi.ehentai.aix",
        "multi.mangadex.aix",
    )

    private fun resolveBundledAssetsDir(): File {
        val candidates = listOf(
            File("src/main/assets/bundled_aix"),
            File("app/src/main/assets/bundled_aix"),
        )
        return candidates.firstOrNull { it.isDirectory }
            ?: error("Could not locate bundled_aix directory from ${File(".").canonicalFile}")
    }

    private fun assetsFromDir(dir: File): List<BundledAixAsset> {
        return dir.listFiles()
            .orEmpty()
            .filter { it.isFile && it.name.endsWith(".aix", ignoreCase = true) }
            .sortedBy { it.name }
            .map { file -> BundledAixAsset(file.name) { file.inputStream() } }
    }

    private fun createManager(
        tempDir: File,
        sourcePrefs: SourcePreferences = SourcePreferences(InMemoryPreferenceStore()),
        prefsMap: ConcurrentHashMap<String, SharedPreferences> = ConcurrentHashMap(),
        bundledAssetsProvider: () -> List<BundledAixAsset>,
    ): AixSourceManager {
        val context = mockk<Context>(relaxed = true)
        val networkHelper = mockk<NetworkHelper>(relaxed = true)
        every { networkHelper.client } returns OkHttpClient()
        every { networkHelper.defaultUserAgentProvider() } returns "Yomitori-Test-UA"
        return AixSourceManager(
            context = context,
            networkHelper = networkHelper,
            sourcePreferences = sourcePrefs,
            rootDir = File(tempDir, "aix_sources"),
            inlineCacheDir = File(tempDir, "aix_inline"),
            prefsProvider = { key -> prefsMap.computeIfAbsent(key) { InMemorySharedPreferences() } },
            baseHttpClient = OkHttpClient(),
            bundledAssetsProvider = bundledAssetsProvider,
        )
    }

    private fun closeSources(manager: AixSourceManager) {
        manager.installedSourcesFlow.value.forEach { it.close() }
    }

    private fun buildAixZip(
        id: String,
        name: String,
        version: Int,
        languages: List<String> = listOf("en"),
    ): ByteArray {
        val wasm = AixTestHelpers.buildMinimalAidokuWasm(includeAllRequiredExports = true)
        val langsJson = languages.joinToString(",") { "\"$it\"" }
        val manifestJson = """
            {
              "info": {
                "id": "$id",
                "name": "$name",
                "version": $version,
                "url": "https://example.invalid",
                "contentRating": 0,
                "languages": [$langsJson]
              }
            }
        """.trimIndent()
        return AixTestHelpers.buildZipBytes(
            mapOf(
                "Payload/source.json" to manifestJson.toByteArray(Charsets.UTF_8),
                "Payload/main.wasm" to wasm,
            ),
        )
    }

    @Test
    fun `bundledAssetsDirectoryContainsExpectedFivePackagesAndSeedsOnFreshInit`(@TempDir tempDir: File) {
        val bundledDir = resolveBundledAssetsDir()
        val actualNames = bundledDir.listFiles()
            .orEmpty()
            .filter { it.isFile && it.name.endsWith(".aix", ignoreCase = true) }
            .map { it.name }
            .sorted()
        actualNames shouldBe expectedBundledFiles
        actualNames shouldNotContain "multi.hitomi.aix"

        val sourcePrefs = SourcePreferences(InMemoryPreferenceStore())
        sourcePrefs.enabledLanguages.set(emptySet())

        val manager = createManager(
            tempDir = tempDir,
            sourcePrefs = sourcePrefs,
            bundledAssetsProvider = { assetsFromDir(bundledDir) },
        )
        try {
            val packages = manager.installedPackagesFlow.value
            packages shouldHaveSize 5
            manager.installedSourcesFlow.value shouldHaveSize 5
            packages.map { it.aidokuId }.toSet() shouldBe setOf(
                "ja.mangamura",
                "ja.rawkuma",
                "ko.eleventoon",
                "multi.ehentai",
                "multi.mangadex",
            )
            sourcePrefs.enabledLanguages.get() shouldContainAll listOf("ja", "ko", "all")
        } finally {
            closeSources(manager)
        }
    }

    @Test
    fun `coldRestartDoesNotReSeedOrReEnableUserDisabledLanguage`(@TempDir tempDir: File) {
        val bundledDir = resolveBundledAssetsDir()
        val sourcePrefs = SourcePreferences(InMemoryPreferenceStore())
        sourcePrefs.enabledLanguages.set(emptySet())

        val first = createManager(
            tempDir = tempDir,
            sourcePrefs = sourcePrefs,
            bundledAssetsProvider = { assetsFromDir(bundledDir) },
        )
        val initialTimestamps = first.installedPackagesFlow.value.associate { it.sourceId to it.installedAt }
        closeSources(first)

        sourcePrefs.enabledLanguages.getAndSet { it - "ja" }
        sourcePrefs.enabledLanguages.get() shouldNotContain "ja"

        val second = createManager(
            tempDir = tempDir,
            sourcePrefs = sourcePrefs,
            bundledAssetsProvider = { assetsFromDir(bundledDir) },
        )
        try {
            val reloadedTimestamps = second.installedPackagesFlow.value.associate { it.sourceId to it.installedAt }
            reloadedTimestamps shouldBe initialTimestamps
            sourcePrefs.enabledLanguages.get() shouldNotContain "ja"
        } finally {
            closeSources(second)
        }
    }

    @Test
    fun `uninstalledBundledSourceDoesNotResurrectAcrossRestartOrBundledUpdate`(@TempDir tempDir: File) {
        val v1Bytes = buildAixZip(id = "en.bundled", name = "Bundled Sample", version = 1)
        val v2Bytes = buildAixZip(id = "en.bundled", name = "Bundled Sample", version = 2)
        val sourcePrefs = SourcePreferences(InMemoryPreferenceStore())

        val first = createManager(
            tempDir = tempDir,
            sourcePrefs = sourcePrefs,
            bundledAssetsProvider = { listOf(BundledAixAsset("en.bundled.aix") { v1Bytes.inputStream() }) },
        )
        val pkg = first.installedPackagesFlow.value.single()
        first.uninstall(pkg.sourceId) shouldBe true
        first.installedPackagesFlow.value shouldHaveSize 0
        closeSources(first)

        val sameRestart = createManager(
            tempDir = tempDir,
            sourcePrefs = sourcePrefs,
            bundledAssetsProvider = { listOf(BundledAixAsset("en.bundled.aix") { v1Bytes.inputStream() }) },
        )
        sameRestart.installedPackagesFlow.value shouldHaveSize 0
        closeSources(sameRestart)

        val updatedRestart = createManager(
            tempDir = tempDir,
            sourcePrefs = sourcePrefs,
            bundledAssetsProvider = { listOf(BundledAixAsset("en.bundled.aix") { v2Bytes.inputStream() }) },
        )
        try {
            updatedRestart.installedPackagesFlow.value shouldHaveSize 0
        } finally {
            closeSources(updatedRestart)
        }
    }

    @Test
    fun `bundledUpdateUpgradesInstalledOlderVersionWhilePreservingPrefs`(@TempDir tempDir: File) {
        val v1Bytes = buildAixZip(id = "en.upgrade", name = "Upgrade Sample", version = 1)
        val v2Bytes = buildAixZip(id = "en.upgrade", name = "Upgrade Sample", version = 2)
        val prefsMap = ConcurrentHashMap<String, SharedPreferences>()
        val sourcePrefs = SourcePreferences(InMemoryPreferenceStore())

        val first = createManager(
            tempDir = tempDir,
            sourcePrefs = sourcePrefs,
            prefsMap = prefsMap,
            bundledAssetsProvider = { listOf(BundledAixAsset("en.upgrade.aix") { v1Bytes.inputStream() }) },
        )
        val pkg1 = first.installedPackagesFlow.value.single()
        pkg1.version shouldBe 1
        prefsMap.computeIfAbsent("source_${pkg1.sourceId}") { InMemorySharedPreferences() }
            .edit()
            .putString("user_pref", "keep-me")
            .apply()
        closeSources(first)

        val upgraded = createManager(
            tempDir = tempDir,
            sourcePrefs = sourcePrefs,
            prefsMap = prefsMap,
            bundledAssetsProvider = { listOf(BundledAixAsset("en.upgrade.aix") { v2Bytes.inputStream() }) },
        )
        try {
            val pkg2 = upgraded.installedPackagesFlow.value.single()
            pkg2.version shouldBe 2
            prefsMap["source_${pkg2.sourceId}"]?.getString("user_pref", null) shouldBe "keep-me"
        } finally {
            closeSources(upgraded)
        }
    }

    @Test
    fun `existingManualInstallSameOrNewerVersionIsNotOverwritten`(@TempDir tempDir: File) {
        val v1Bytes = buildAixZip(id = "en.manual", name = "Manual Sample", version = 1)
        val v2Bytes = buildAixZip(id = "en.manual", name = "Manual Sample", version = 2)
        val sourcePrefs = SourcePreferences(InMemoryPreferenceStore())

        val first = createManager(
            tempDir = tempDir,
            sourcePrefs = sourcePrefs,
            bundledAssetsProvider = { emptyList() },
        )
        val manualPkg = first.importFromStream(v2Bytes.inputStream())
        manualPkg.version shouldBe 2
        closeSources(first)

        val withOlderBundled = createManager(
            tempDir = tempDir,
            sourcePrefs = sourcePrefs,
            bundledAssetsProvider = { listOf(BundledAixAsset("en.manual.aix") { v1Bytes.inputStream() }) },
        )
        try {
            val current = withOlderBundled.installedPackagesFlow.value.single()
            current.version shouldBe 2
            current.sha256 shouldBe manualPkg.sha256
            val registryText = File(tempDir, "aix_sources/registry.json").readText(Charsets.UTF_8)
            registryText.contains("\"en.manual.aix\"") shouldBe true
        } finally {
            closeSources(withOlderBundled)
        }
    }
}
