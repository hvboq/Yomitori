package mihon.source.aidoku

import android.content.Context
import android.content.ContextWrapper
import android.graphics.BitmapFactory
import android.os.SystemClock
import androidx.preference.PreferenceManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.coil.MangaCoverFetcher
import eu.kanade.tachiyomi.data.preference.SharedPreferencesDataStore
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.NetworkPreferences
import kotlinx.coroutines.runBlocking
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference

/**
 * Explicit opt-in live diagnostic suite for exercising `.aix` WASM packages against real remote
 * endpoints on a real Android device (`-e aixLiveProbe true -e aixDir <cache-subdir>`).
 */
@RunWith(AndroidJUnit4::class)
class AixLiveDeviceProbeTest {

    private val ctx: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val cleanups = mutableListOf<() -> Unit>()

    @After
    fun tearDown() {
        cleanups.forEach { runCatching { it() } }
        cleanups.clear()
    }

    @Test
    fun probeAllAixPackagesLiveOnDevice() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        assertEquals(
            "AixLiveDeviceProbeTest requires explicit -e aixLiveProbe true",
            "true",
            args.getString("aixLiveProbe"),
        )
        assertEquals("app.yomitori.yakuyomi.audit", ctx.packageName)

        val aixDirArg = args.getString("aixDir")?.trim().orEmpty()
        assertTrue("Missing -e aixDir <relative-cache-dir>", aixDirArg.isNotEmpty())
        val cacheRoot = ctx.cacheDir.canonicalFile
        val aixDir = File(cacheRoot, aixDirArg).canonicalFile
        assertTrue(
            "aixDir must resolve strictly inside app cacheDir: ${aixDir.path}",
            aixDir.path.startsWith(cacheRoot.path + File.separator),
        )
        val aixFiles = aixDir.listFiles { f -> f.isFile && f.extension.equals("aix", ignoreCase = true) }
            ?.sortedBy { it.name }
            .orEmpty()
        assertTrue("No .aix files found in ${aixDir.path}", aixFiles.isNotEmpty())

        val reportRel = args.getString("reportFile")?.takeIf { it.isNotBlank() } ?: "aix-live-probe-report.json"
        val reportFile = File(cacheRoot, reportRel).canonicalFile
        assertTrue(
            "reportFile must reside inside cacheDir",
            reportFile.path.startsWith(cacheRoot.path + File.separator),
        )

        val keepInstalled = args.getString("keepInstalled")?.equals("true", ignoreCase = true) == true
        val importOnly = args.getString("importOnly")?.equals("true", ignoreCase = true) == true
        val uuid = UUID.randomUUID().toString()
        val manager: AixSourceManager = if (keepInstalled) {
            Injekt.get()
        } else {
            val tempRoot = File(cacheRoot, "aix_live_run_$uuid").apply { mkdirs() }
            val netCacheDir = File(tempRoot, "net_ctx").apply { mkdirs() }
            val isolatedCtx = object : ContextWrapper(ctx) {
                override fun getCacheDir(): File = netCacheDir
            }
            val netHelper = NetworkHelper(isolatedCtx, NetworkPreferences(InMemoryPreferenceStore()))
            val prefsName = "aix_live_prefs_$uuid"
            val sourcePrefs = SourcePreferences(InMemoryPreferenceStore())
            AixSourceManager(
                context = ctx,
                networkHelper = netHelper,
                sourcePreferences = sourcePrefs,
                rootDir = File(tempRoot, "aix_sources"),
                inlineCacheDir = File(tempRoot, "aix_inline"),
                prefsProvider = { ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE) },
                canvasBackend = AndroidAidokuCanvasBackend(),
                baseHttpClient = netHelper.client,
            ).also { mgr ->
                cleanups.add {
                    mgr.installedPackagesFlow.value.forEach { mgr.uninstall(it.sourceId) }
                    runCatching { netHelper.client.cache?.close() }
                    runCatching { netHelper.client.dispatcher.cancelAll() }
                    runCatching { netHelper.client.dispatcher.executorService.shutdown() }
                    runCatching { netHelper.client.connectionPool.evictAll() }
                    runCatching { ctx.deleteSharedPreferences(prefsName) }
                    runCatching { tempRoot.deleteRecursively() }
                }
            }
        }

        val packageReports = JSONArray()
        val hardFailures = mutableListOf<String>()
        val rootJson = JSONObject()

        try {
            for (aixFile in aixFiles) {
                val pkgReport = probeSinglePackage(
                    aixFile = aixFile,
                    manager = manager,
                    uninstallAfter = !keepInstalled,
                    importOnly = importOnly,
                )
                packageReports.put(pkgReport)
                if (!pkgReport.optBoolean("overallOk", false)) {
                    hardFailures.add("${pkgReport.optString("aidokuId")}: ${pkgReport.optString("failureSummary")}")
                }
            }
        } finally {
            rootJson.put("deviceAbi", android.os.Build.SUPPORTED_ABIS.firstOrNull() ?: "unknown")
            rootJson.put("sdkInt", android.os.Build.VERSION.SDK_INT)
            rootJson.put("packageCount", aixFiles.size)
            rootJson.put("packages", packageReports)
            reportFile.parentFile?.mkdirs()
            reportFile.writeText(rootJson.toString(2), Charsets.UTF_8)
        }

        assertTrue(
            "One or more .aix live checks failed (see ${reportFile.name}):\n${hardFailures.joinToString("\n")}",
            hardFailures.isEmpty(),
        )
    }

    private suspend fun probeSinglePackage(
        aixFile: File,
        manager: AixSourceManager,
        uninstallAfter: Boolean,
        importOnly: Boolean,
    ): JSONObject {
        val report = JSONObject()
        report.put("fileName", aixFile.name)
        val stepFailures = mutableListOf<String>()

        val tImportStart = SystemClock.elapsedRealtime()
        val pkg = try {
            aixFile.inputStream().use(manager::importFromStream)
        } catch (t: Throwable) {
            report.put("overallOk", false)
            report.put("failureSummary", "import: ${t::class.java.simpleName}: ${t.message}")
            return report
        }
        val importMs = SystemClock.elapsedRealtime() - tImportStart

        report.put("aidokuId", pkg.aidokuId)
        report.put("version", pkg.version)
        report.put("importMs", importMs)

        val source = manager.getSource(pkg.sourceId)
        if (source == null) {
            report.put("overallOk", false)
            report.put("failureSummary", "getSource returned null")
            return report
        }

        val icon = manager.getIconForSource(pkg.sourceId)
        report.put("iconDecoded", icon != null)
        if (icon != null) {
            report.put("iconSize", "${icon.width}x${icon.height}")
        } else if (pkg.iconFile != null) {
            stepFailures.add("icon decode failed")
        }

        // Settings screen mapping check
        val settingsStep = JSONObject()
        val settingsErr = AtomicReference<Throwable?>(null)
        val tSettingsStart = SystemClock.elapsedRealtime()
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            try {
                val pm = PreferenceManager(ctx).apply {
                    preferenceDataStore = SharedPreferencesDataStore(source.getSourcePreferences())
                }
                val screen = pm.createPreferenceScreen(ctx)
                source.setupPreferenceScreen(screen)
                settingsStep.put("prefCount", screen.preferenceCount)
                settingsStep.put("ok", true)
            } catch (t: Throwable) {
                settingsErr.set(t)
            }
        }
        settingsStep.put("ms", SystemClock.elapsedRealtime() - tSettingsStart)
        settingsErr.get()?.let { err ->
            settingsStep.put("ok", false)
            settingsStep.put("error", "${err::class.java.simpleName}: ${err.message}")
            stepFailures.add("settings:${err::class.java.simpleName}")
        }
        report.put("settings", settingsStep)

        if (importOnly) {
            if (uninstallAfter) {
                manager.uninstall(pkg.sourceId)
            }
            report.put("overallOk", stepFailures.isEmpty())
            report.put("failureSummary", stepFailures.joinToString(", "))
            return report
        }

        // Popular listing
        val popularStep = JSONObject()
        var firstManga = run {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val page = source.getPopularManga(1)
                popularStep.put("ok", page.mangas.isNotEmpty())
                popularStep.put("count", page.mangas.size)
                popularStep.put("hasNextPage", page.hasNextPage)
                popularStep.put("ms", SystemClock.elapsedRealtime() - t0)
                if (page.mangas.isEmpty()) stepFailures.add("popular:empty")
                page.mangas.firstOrNull()
            } catch (t: Throwable) {
                popularStep.put("ok", false)
                popularStep.put("ms", SystemClock.elapsedRealtime() - t0)
                popularStep.put("error", "${t::class.java.simpleName}: ${sanitizeMsg(t.message)}")
                stepFailures.add("popular:${t::class.java.simpleName}")
                null
            }
        }
        report.put("popular", popularStep)

        // Latest listing
        val latestStep = JSONObject()
        run {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val page = source.getLatestUpdates(1)
                latestStep.put("ok", page.mangas.isNotEmpty())
                latestStep.put("count", page.mangas.size)
                latestStep.put("hasNextPage", page.hasNextPage)
                latestStep.put("ms", SystemClock.elapsedRealtime() - t0)
                if (page.mangas.isEmpty()) stepFailures.add("latest:empty")
                if (firstManga == null) firstManga = page.mangas.firstOrNull()
            } catch (t: Throwable) {
                latestStep.put("ok", false)
                latestStep.put("ms", SystemClock.elapsedRealtime() - t0)
                latestStep.put("error", "${t::class.java.simpleName}: ${sanitizeMsg(t.message)}")
                stepFailures.add("latest:${t::class.java.simpleName}")
            }
        }
        report.put("latest", latestStep)

        // Search + FilterList
        val searchStep = JSONObject()
        run {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val filters = source.getFilterList()
                searchStep.put("filterCount", filters.size)
                val page = source.getSearchManga(1, "one", filters)
                searchStep.put("ok", page.mangas.isNotEmpty())
                searchStep.put("count", page.mangas.size)
                searchStep.put("ms", SystemClock.elapsedRealtime() - t0)
                if (page.mangas.isEmpty()) stepFailures.add("search:empty")
                if (firstManga == null) firstManga = page.mangas.firstOrNull()
            } catch (t: Throwable) {
                searchStep.put("ok", false)
                searchStep.put("ms", SystemClock.elapsedRealtime() - t0)
                searchStep.put("error", "${t::class.java.simpleName}: ${sanitizeMsg(t.message)}")
                stepFailures.add("search:${t::class.java.simpleName}")
            }
        }
        report.put("search", searchStep)

        // Search suggestions if supported
        if (source.supportsSearchSuggestions) {
            val sugStep = JSONObject()
            val t0 = SystemClock.elapsedRealtime()
            try {
                val suggestions = source.getSearchSuggestions("blue")
                sugStep.put("ok", suggestions.isNotEmpty())
                sugStep.put("count", suggestions.size)
                sugStep.put("ms", SystemClock.elapsedRealtime() - t0)
                if (suggestions.isEmpty()) stepFailures.add("suggestions:empty")
            } catch (t: Throwable) {
                sugStep.put("ok", false)
                sugStep.put("ms", SystemClock.elapsedRealtime() - t0)
                sugStep.put("error", "${t::class.java.simpleName}: ${sanitizeMsg(t.message)}")
                stepFailures.add("suggestions:${t::class.java.simpleName}")
            }
            report.put("suggestions", sugStep)
        }

        // Cover image fetch mirroring MangaCoverFetcher
        val coverStep = JSONObject()
        val coverUrl = firstManga?.thumbnail_url?.takeIf { it.isNotBlank() }
        if (coverUrl == null) {
            coverStep.put("ok", false)
            coverStep.put("error", "no cover url from listing")
            stepFailures.add("cover:no_url")
        } else {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val reqBuilder = Request.Builder().url(coverUrl)
                MangaCoverFetcher.resolveHttpCoverHeaders(coverUrl, source.baseUrl, source.headers)
                    ?.let { reqBuilder.headers(it) }
                source.client.newCall(reqBuilder.build()).execute().use { resp ->
                    val body = resp.body.bytes()
                    val bmp = BitmapFactory.decodeByteArray(body, 0, body.size)
                    coverStep.put("httpCode", resp.code)
                    coverStep.put("bytes", body.size)
                    coverStep.put("ms", SystemClock.elapsedRealtime() - t0)
                    if (resp.isSuccessful && bmp != null) {
                        coverStep.put("ok", true)
                        coverStep.put("decoded", "${bmp.width}x${bmp.height}")
                        bmp.recycle()
                    } else {
                        bmp?.recycle()
                        coverStep.put("ok", false)
                        coverStep.put("error", "http=${resp.code} decoded=${bmp != null}")
                        stepFailures.add("cover:http_${resp.code}")
                    }
                }
            } catch (t: Throwable) {
                coverStep.put("ok", false)
                coverStep.put("ms", SystemClock.elapsedRealtime() - t0)
                coverStep.put("error", "${t::class.java.simpleName}: ${sanitizeMsg(t.message)}")
                stepFailures.add("cover:${t::class.java.simpleName}")
            }
        }
        report.put("cover", coverStep)

        // Details + chapters
        val detailStep = JSONObject()
        var firstChapterKey: eu.kanade.tachiyomi.source.model.SChapter? = null
        val targetManga = firstManga
        if (targetManga == null) {
            detailStep.put("ok", false)
            detailStep.put("error", "no manga from listing")
            stepFailures.add("details:no_manga")
        } else {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val upd = source.getMangaUpdate(
                    manga = targetManga,
                    chapters = emptyList(),
                    fetchDetails = true,
                    fetchChapters = true,
                )
                detailStep.put("ms", SystemClock.elapsedRealtime() - t0)
                detailStep.put("chapterCount", upd.chapters.size)
                detailStep.put("hasDesc", !upd.manga.description.isNullOrBlank())
                detailStep.put("tagCount", upd.manga.getGenres().orEmpty().size)
                val ok = upd.chapters.isNotEmpty()
                detailStep.put("ok", ok)
                if (!ok) stepFailures.add("details:no_chapters")
                firstChapterKey = upd.chapters.firstOrNull()
            } catch (t: Throwable) {
                detailStep.put("ok", false)
                detailStep.put("ms", SystemClock.elapsedRealtime() - t0)
                detailStep.put("error", "${t::class.java.simpleName}: ${sanitizeMsg(t.message)}")
                stepFailures.add("details:${t::class.java.simpleName}")
            }
        }
        report.put("detailsAndChapters", detailStep)

        // Page list + first page image fetch
        val pageStep = JSONObject()
        val ch = firstChapterKey
        if (ch == null) {
            pageStep.put("ok", false)
            pageStep.put("error", "no chapter")
            stepFailures.add("pages:no_chapter")
        } else {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val pages = source.getPageList(ch)
                pageStep.put("pageCount", pages.size)
                pageStep.put("listMs", SystemClock.elapsedRealtime() - t0)
                val firstPage = pages.firstOrNull()
                if (firstPage == null) {
                    pageStep.put("ok", false)
                    pageStep.put("error", "empty page list")
                    stepFailures.add("pages:empty")
                } else {
                    val tImg = SystemClock.elapsedRealtime()
                    source.getImage(firstPage).use { resp ->
                        val body = resp.body.bytes()
                        val bmp = BitmapFactory.decodeByteArray(body, 0, body.size)
                        pageStep.put("imageFetchMs", SystemClock.elapsedRealtime() - tImg)
                        pageStep.put("imageHttpCode", resp.code)
                        pageStep.put("imageBytes", body.size)
                        if (resp.isSuccessful && bmp != null) {
                            pageStep.put("ok", true)
                            pageStep.put("imageDecoded", "${bmp.width}x${bmp.height}")
                            bmp.recycle()
                        } else {
                            bmp?.recycle()
                            pageStep.put("ok", false)
                            pageStep.put("error", "http=${resp.code} decoded=${bmp != null}")
                            stepFailures.add("pageImage:http_${resp.code}")
                        }
                    }
                }
            } catch (t: Throwable) {
                pageStep.put("ok", false)
                pageStep.put("ms", SystemClock.elapsedRealtime() - t0)
                pageStep.put("error", "${t::class.java.simpleName}: ${sanitizeMsg(t.message)}")
                stepFailures.add("pages:${t::class.java.simpleName}")
            }
        }
        report.put("pages", pageStep)

        if (uninstallAfter) {
            manager.uninstall(pkg.sourceId)
        }
        report.put("overallOk", stepFailures.isEmpty())
        report.put("failureSummary", stepFailures.joinToString(", "))
        return report
    }

    private fun sanitizeMsg(raw: String?): String {
        if (raw.isNullOrBlank()) return ""
        return raw.replace(Regex("https?://\\S+"), "<url>").take(240)
    }
}
