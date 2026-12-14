package mihon.source.aidoku

import android.content.Context
import android.content.SharedPreferences
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.network.NetworkHelper
import io.kotest.matchers.collections.shouldNotBeEmpty
import io.kotest.matchers.nulls.shouldNotBeNull
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.runBlocking
import okhttp3.OkHttpClient
import org.junit.jupiter.api.Assumptions
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Opt-in live network smoke verification (`-DaixLiveSmoke=true`).
 * Keeps CI and offline builds deterministic while letting engineers verify live sources on demand.
 */
class AixLiveSmokeTest {

    @Test
    fun `live smoke checks mangadex listing and hitomi search suggestions`(@TempDir tempDir: File): Unit =
        runBlocking<Unit> {
            val enabled = System.getProperty("aixLiveSmoke") == "true" ||
                System.getenv("AIX_LIVE_SMOKE") == "true"
            Assumptions.assumeTrue(enabled, "Opt-in live smoke disabled")
            Assumptions.assumeTrue(
                AixTestHelpers.findWorkspaceAixFile("multi.mangadex.aix") != null &&
                    AixTestHelpers.findWorkspaceAixFile("multi.hitomi.aix") != null,
                "Workspace .aix fixtures not present",
            )

            val client = OkHttpClient.Builder()
                .connectTimeout(15, TimeUnit.SECONDS)
                .readTimeout(20, TimeUnit.SECONDS)
                .build()
            val netHelper = mockk<NetworkHelper> {
                every { this@mockk.client } returns client
                every { defaultUserAgentProvider() } returns
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"
            }
            val prefsMap = ConcurrentHashMap<String, SharedPreferences>()
            val manager = AixSourceManager(
                context = mockk<Context>(relaxed = true),
                networkHelper = netHelper,
                sourcePreferences = SourcePreferences(InMemoryPreferenceStore()),
                rootDir = File(tempDir, "aix_sources"),
                inlineCacheDir = File(tempDir, "aix_inline"),
                prefsProvider = { k -> prefsMap.computeIfAbsent(k) { InMemorySharedPreferences() } },
                canvasBackend = JvmAidokuCanvasBackend(),
                baseHttpClient = client,
            )

            val mdPkg = AixTestHelpers.resolveWorkspaceAixFile(
                "multi.mangadex.aix",
            ).inputStream().use(manager::importFromStream)
            val mdSource = manager.getSource(mdPkg.sourceId).shouldNotBeNull()
            val mdPage = mdSource.getPopularManga(1)
            mdPage.mangas.shouldNotBeEmpty()

            val hitomiPkg = AixTestHelpers.resolveWorkspaceAixFile(
                "multi.hitomi.aix",
            ).inputStream().use(manager::importFromStream)
            val hitomiSource = manager.getSource(hitomiPkg.sourceId).shouldNotBeNull()
            val suggestions = hitomiSource.getSearchSuggestions("blue")
            suggestions.shouldNotBeEmpty()

            manager.uninstall(mdPkg.sourceId)
            manager.uninstall(hitomiPkg.sourceId)
        }
}
