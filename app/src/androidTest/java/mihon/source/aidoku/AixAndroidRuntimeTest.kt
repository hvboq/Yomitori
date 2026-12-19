package mihon.source.aidoku

import android.content.Context
import android.content.ContextWrapper
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.preference.EditTextPreference
import androidx.preference.ListPreference
import androidx.preference.MultiSelectListPreference
import androidx.preference.Preference
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceManager
import androidx.preference.PreferenceScreen
import androidx.preference.SwitchPreferenceCompat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.backup.SourcePreferenceBackupPolicy
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.preference.SharedPreferencesDataStore
import eu.kanade.tachiyomi.network.NetworkHelper
import eu.kanade.tachiyomi.network.NetworkPreferences
import eu.kanade.tachiyomi.util.storage.getUriCompat
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class AixAndroidRuntimeTest {

    private val ctx: Context
        get() = InstrumentationRegistry.getInstrumentation().targetContext

    private val tempDirs = mutableListOf<File>()
    private val sharedPrefNames = mutableListOf<String>()
    private val cleanups = mutableListOf<() -> Unit>()

    @After
    fun tearDown() {
        cleanups.forEach { runCatching { it() } }
        cleanups.clear()
        sharedPrefNames.forEach { name ->
            runCatching { ctx.deleteSharedPreferences(name) }
        }
        sharedPrefNames.clear()
        tempDirs.forEach { dir ->
            runCatching { dir.deleteRecursively() }
        }
        tempDirs.clear()
    }

    @Test
    fun wasmRuntimeDecodesRealPostcardFromLinearMemoryOnArt() {
        val workDir = newTempDir()
        val sampleManga = AidokuManga(
            key = "art-1",
            title = "ART Sample",
            cover = "https://art-fixture.invalid/cover.png",
            status = AidokuMangaStatus.ONGOING,
            contentRating = AidokuContentRating.SAFE,
        )
        val payload = PostcardWriter().apply {
            writeVarUInt(1)
            writeRawBytes(AidokuPostcard.encodeManga(sampleManga))
            writeBool(false)
        }.toByteArray()

        val wasmFile = File(workDir, "main.wasm").apply {
            writeBytes(buildAidokuWasmWithSearchPayload(payload))
        }
        val manifest = AixSourceJson(
            info = AixSourceInfo(
                id = "en.arttest",
                name = "ART Runtime Test",
                version = 1,
                languages = listOf("en"),
            ),
        )
        val defaults = AidokuDefaultsStore(
            backend = InMemoryAidokuDefaultsBackend(),
            manifest = manifest,
            settings = emptyList(),
        )
        val client = OkHttpClient()
        val runtime = AidokuWasmRuntime(
            aidokuId = "en.arttest",
            wasmFile = wasmFile,
            httpClient = client,
            defaultUserAgent = { "Yakuyomi-ART-Test" },
            defaultsStore = defaults,
            canvasBackend = AndroidAidokuCanvasBackend(),
        )
        cleanups.add {
            runtime.close()
            client.dispatcher.executorService.shutdown()
            client.connectionPool.evictAll()
        }

        val page = runtime.getSearchMangaList("query", 1, emptyList())
        assertEquals(1, page.entries.size)
        assertEquals("art-1", page.entries[0].key)
        assertEquals("ART Sample", page.entries[0].title)
        assertEquals("https://art-fixture.invalid/cover.png", page.entries[0].cover)
        assertEquals(AidokuMangaStatus.ONGOING, page.entries[0].status)
        assertEquals(AidokuContentRating.SAFE, page.entries[0].contentRating)
        assertFalse(page.hasNextPage)
        assertFalse(runtime.features.providesListings)
    }

    @Test
    fun androidCanvasBackendPreservesNoDensityAndPixelTransforms() {
        val srcBitmap = Bitmap.createBitmap(64, 64, Bitmap.Config.ARGB_8888).apply {
            density = Bitmap.DENSITY_NONE
        }
        val paint = Paint()
        val canvas = Canvas(srcBitmap)
        paint.color = Color.RED
        canvas.drawRect(0f, 0f, 32f, 32f, paint)
        paint.color = Color.GREEN
        canvas.drawRect(32f, 0f, 64f, 32f, paint)
        paint.color = Color.BLUE
        canvas.drawRect(0f, 32f, 32f, 64f, paint)
        paint.color = Color.YELLOW
        canvas.drawRect(32f, 32f, 64f, 64f, paint)

        val srcPng = ByteArrayOutputStream().use { out ->
            assertTrue(srcBitmap.compress(Bitmap.CompressFormat.PNG, 100, out))
            out.toByteArray()
        }
        srcBitmap.recycle()

        val backend = AndroidAidokuCanvasBackend()
        val decoded = backend.decodeImage(srcPng)
        assertNotNull(decoded)
        decoded!!
        assertEquals(64f, decoded.width, 0.01f)
        assertEquals(64f, decoded.height, 0.01f)

        val drawCtx = backend.newContext(64f, 64f)
        assertNotNull(drawCtx)
        drawCtx!!
        try {
            drawCtx.setTransform(0f, 0f, 1f, 1f, 0f)
            assertTrue(drawCtx.copyImage(decoded, 0f, 32f, 32f, 32f, 0f, 0f, 32f, 32f))
            assertTrue(drawCtx.copyImage(decoded, 32f, 32f, 32f, 32f, 32f, 0f, 32f, 32f))
            drawCtx.fill(
                ops = listOf(
                    AidokuPathOp.MoveTo(0f, 32f),
                    AidokuPathOp.LineTo(16f, 32f),
                    AidokuPathOp.LineTo(16f, 48f),
                    AidokuPathOp.LineTo(0f, 48f),
                    AidokuPathOp.Close,
                ),
                r = 255f,
                g = 0f,
                b = 0f,
                a = 1f,
            )
            drawCtx.stroke(
                ops = listOf(
                    AidokuPathOp.MoveTo(32f, 48f),
                    AidokuPathOp.LineTo(60f, 48f),
                ),
                style = AidokuStrokeStyle(
                    color = AidokuColor(0f, 255f, 0f, 1f),
                    width = 2f,
                    cap = AidokuLineCap.BUTT,
                    join = AidokuLineJoin.MITER,
                    miterLimit = 10f,
                    dashArray = listOf(4f, 2f),
                    dashOffset = 0f,
                ),
            )
            drawCtx.drawText(
                text = "A",
                size = 12f,
                x = 40f,
                y = 60f,
                font = backend.systemFont(0),
                r = 255f,
                g = 255f,
                b = 255f,
                a = 1f,
            )

            val snap = drawCtx.snapshotImage()
            assertNotNull(snap)
            snap!!
            try {
                val outPng = snap.encodePng()
                assertNotNull(outPng)
                val outOpts = BitmapFactory.Options().apply { inScaled = false }
                val outBmp = BitmapFactory.decodeByteArray(outPng, 0, outPng!!.size, outOpts)
                assertNotNull(outBmp)
                try {
                    assertEquals(64, outBmp!!.width)
                    assertEquals(64, outBmp.height)
                    assertEquals(Color.BLUE, outBmp.getPixel(16, 16))
                    assertEquals(Color.YELLOW, outBmp.getPixel(48, 16))
                    assertEquals(Color.RED, outBmp.getPixel(8, 40))
                } finally {
                    outBmp?.recycle()
                }
            } finally {
                snap.release()
            }
        } finally {
            drawCtx.release()
            decoded.release()
        }
    }

    @Test
    fun aixSourceManagerPersistsIconReloadsUpgradesAndUninstallsCleanly() {
        val tempRoot = newTempDir()
        val netCacheParent = File(tempRoot, "net_ctx").apply { mkdirs() }
        val isolatedCtx = object : ContextWrapper(ctx) {
            override fun getCacheDir(): File = netCacheParent
        }
        val netHelper = NetworkHelper(isolatedCtx, NetworkPreferences(InMemoryPreferenceStore()))
        val baseHttp = OkHttpClient()
        cleanups.add {
            runCatching { netHelper.client.cache?.close() }
            runCatching { netHelper.client.dispatcher.executorService.shutdown() }
            runCatching { netHelper.client.connectionPool.evictAll() }
            runCatching { baseHttp.dispatcher.executorService.shutdown() }
            runCatching { baseHttp.connectionPool.evictAll() }
        }

        val prefsName = "aix_art_prefs_${UUID.randomUUID()}"
        sharedPrefNames.add(prefsName)
        val sourcePrefs = SourcePreferences(InMemoryPreferenceStore())
        val rootDir = File(tempRoot, "aix_sources")
        val inlineCacheDir = File(tempRoot, "aix_inline")

        val manager1 = AixSourceManager(
            context = ctx,
            networkHelper = netHelper,
            sourcePreferences = sourcePrefs,
            rootDir = rootDir,
            inlineCacheDir = inlineCacheDir,
            prefsProvider = { ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE) },
            canvasBackend = AndroidAidokuCanvasBackend(),
            baseHttpClient = baseHttp,
        )

        val wasmBytes = buildAidokuWasmWithSearchPayload(
            PostcardWriter().apply {
                writeVarUInt(0)
                writeBool(false)
            }.toByteArray(),
        )
        val iconBmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888).apply {
            eraseColor(Color.CYAN)
        }
        val iconPng = ByteArrayOutputStream().use { out ->
            assertTrue(iconBmp.compress(Bitmap.CompressFormat.PNG, 100, out))
            out.toByteArray()
        }
        iconBmp.recycle()

        val v1Zip = buildZipBytes(
            mapOf(
                "Payload/source.json" to
                    """{"info":{"id":"en.artsample","name":"ART Sample V1","version":1,"languages":["en"]}}"""
                        .toByteArray(),
                "Payload/main.wasm" to wasmBytes,
                "Payload/icon.png" to iconPng,
            ),
        )
        val v2Zip = buildZipBytes(
            mapOf(
                "Payload/source.json" to
                    """{"info":{"id":"en.artsample","name":"ART Sample V2","version":2,"languages":["en"]}}"""
                        .toByteArray(),
                "Payload/main.wasm" to wasmBytes,
                "Payload/icon.png" to iconPng,
            ),
        )

        val pkg1 = manager1.importFromStream(v1Zip.inputStream())
        assertEquals(1, pkg1.version)
        assertNotNull(manager1.getIconForSource(pkg1.sourceId))
        assertTrue(File(rootDir, "pkg_${pkg1.sourceId}").isDirectory)

        val dummyInlineFile = File(inlineCacheDir, "${pkg1.sourceId}/cached.bin").apply {
            parentFile?.mkdirs()
            writeBytes(byteArrayOf(1, 2, 3))
        }
        assertTrue(dummyInlineFile.isFile)

        // Close first manager runtime resources via cold reload verification
        manager1.getSource(pkg1.sourceId)?.close()
        val manager2 = AixSourceManager(
            context = ctx,
            networkHelper = netHelper,
            sourcePreferences = sourcePrefs,
            rootDir = rootDir,
            inlineCacheDir = inlineCacheDir,
            prefsProvider = { ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE) },
            canvasBackend = AndroidAidokuCanvasBackend(),
            baseHttpClient = baseHttp,
        )
        cleanups.add { manager2.installedPackagesFlow.value.forEach { manager2.uninstall(it.sourceId) } }

        val reloadedPkg = manager2.installedPackagesFlow.value.single()
        assertEquals(1, reloadedPkg.version)
        assertEquals("ART Sample V1", reloadedPkg.name)

        val pkg2 = manager2.importFromStream(v2Zip.inputStream())
        assertEquals(2, pkg2.version)
        assertEquals("ART Sample V2", manager2.getSource(pkg2.sourceId)?.name)

        assertTrue(manager2.uninstall(pkg2.sourceId))
        assertTrue(manager2.installedPackagesFlow.value.isEmpty())
        assertFalse(File(rootDir, "pkg_${pkg2.sourceId}").exists())
        assertFalse(File(inlineCacheDir, pkg2.sourceId.toString()).exists())
    }

    @Test
    fun uriPolicyAndBackupPolicyEnforceRealAndroidBoundaries() {
        val internalFileUri = Uri.fromFile(File(ctx.filesDir, "private.aix"))
        val internalCacheUri = Uri.fromFile(File(ctx.cacheDir, "cached.aix"))
        val ownProviderUri = Uri.parse("content://${ctx.packageName}.provider/files/test.aix")
        val externalDocUri = Uri.parse(
            "content://com.android.externalstorage.documents/document/primary%3ADownload%2Fsample.aix",
        )

        assertFalse(AixUriPolicy.isSafeExternalAixUri(ctx, internalFileUri))
        assertFalse(AixUriPolicy.isSafeExternalAixUri(ctx, internalCacheUri))
        assertFalse(AixUriPolicy.isSafeExternalAixUri(ctx, ownProviderUri))
        assertTrue(AixUriPolicy.isSafeExternalAixUri(ctx, externalDocUri))

        assertTrue(SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey("__aidoku_rt_ipb_member_id"))
        assertTrue(SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey("__aidoku_rt_ipb_pass_hash"))
        assertTrue(SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey("__aidoku_rt_igneous"))
        assertTrue(SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey("__aidoku_rt_api_key"))
        assertFalse(SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey("__aidoku_rt_language"))
    }

    @Test
    fun settingsMapperPopulatesRealAndroidPreferenceScreenOnMainThread() {
        val prefsName = "aix_art_settings_${UUID.randomUUID()}"
        sharedPrefNames.add(prefsName)
        val prefs = ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val manifest = AixSourceJson(
            info = AixSourceInfo(
                id = "multi.artsettings",
                name = "ART Settings Sample",
                version = 1,
                languages = listOf("en", "ja"),
            ),
        )
        val settings = listOf(
            AixSettingDef(type = "switch", key = "nsfw_toggle", title = "Allow NSFW"),
            AixSettingDef(
                type = "select",
                key = "quality",
                title = "Quality",
                subtitle = "Keep 100% original",
                values = listOf("high", "low"),
                titles = listOf("High", "Low"),
            ),
            AixSettingDef(type = "text", key = "api_token", title = "API Token", secure = true),
            AixSettingDef(
                type = "segment",
                key = "layout_mode",
                title = "Layout",
                subtitle = "100% zoom",
                options = listOf("Auto", "Single"),
            ),
            AixSettingDef(
                type = "page",
                key = "page_section",
                title = "Page Group",
                items = listOf(
                    AixSettingDef(type = "switch", key = "page_switch", title = "Page Switch"),
                ),
            ),
            AixSettingDef(
                type = "group",
                title = "Grouped Section",
                footer = "Full multi-line section explanation",
                items = listOf(
                    AixSettingDef(
                        type = "select",
                        key = "nested_select",
                        title = "Nested Select",
                        values = listOf("a", "b"),
                        titles = listOf("Alpha", "Beta"),
                    ),
                    AixSettingDef(
                        type = "multi-select",
                        key = "nested_multi",
                        title = "Nested Multi",
                        values = listOf("x", "y"),
                        titles = listOf("X", "Y"),
                    ),
                    AixSettingDef(
                        type = "login",
                        key = "oauth_login",
                        title = "Log in",
                        url = "https://auth.example.org/oauth/authorize?client_id=test&redirect_uri=app://cb",
                    ),
                    AixSettingDef(
                        type = "page",
                        key = "nested_page",
                        title = "Subpage Inside Group",
                        items = listOf(
                            AixSettingDef(type = "text", key = "nested_text", title = "Nested Text"),
                        ),
                    ),
                ),
            ),
            AixSettingDef(
                type = "button",
                key = "apply_btn",
                title = "Apply",
                notification = "refresh_cfg",
            ),
        )
        val defaultsStore = AidokuDefaultsStore(
            backend = SharedPreferencesAidokuDefaultsBackend(prefs, manifest, settings),
            manifest = manifest,
            settings = settings,
        )

        val errRef = AtomicReference<Throwable?>(null)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            try {
                val manager = PreferenceManager(ctx).apply {
                    preferenceDataStore = SharedPreferencesDataStore(prefs)
                }
                val screen = manager.createPreferenceScreen(ctx)
                val notifications = mutableListOf<String>()

                AidokuSettingsMapper.populatePreferenceScreen(
                    screen = screen,
                    manifest = manifest,
                    settings = settings,
                    defaultsStore = defaultsStore,
                    prefs = prefs,
                    onNotification = notifications::add,
                )

                val languagesPref = screen.findPreference<MultiSelectListPreference>("languages")
                val switchPref = screen.findPreference<SwitchPreferenceCompat>("nsfw_toggle")
                val selectPref = screen.findPreference<ListPreference>("quality")
                val tokenPref = screen.findPreference<EditTextPreference>("api_token")
                val segmentPref = screen.findPreference<ListPreference>("layout_mode")
                val pageSwitch = screen.findPreference<SwitchPreferenceCompat>("page_switch")
                val nestedSelect = screen.findPreference<ListPreference>("nested_select")
                val nestedMulti = screen.findPreference<MultiSelectListPreference>("nested_multi")
                val oauthLogin = screen.findPreference<Preference>("oauth_login")
                val nestedText = screen.findPreference<EditTextPreference>("nested_text")
                val buttonPref = screen.findPreference<Preference>("apply_btn")

                assertNotNull(languagesPref)
                assertNotNull(switchPref)
                assertNotNull(selectPref)
                assertNotNull(tokenPref)
                assertNotNull(segmentPref)
                assertNotNull(pageSwitch)
                assertNotNull(nestedSelect)
                assertNotNull(nestedMulti)
                assertNotNull(oauthLogin)
                assertNotNull(nestedText)
                assertNotNull(buttonPref)

                // Languages summary should display human-readable title rather than bare code only
                assertTrue(languagesPref!!.summary.toString().contains("(en)"))

                // Top-level "page" must flatten to PreferenceCategory rather than nested PreferenceScreen
                var groupedCategory: PreferenceCategory? = null
                for (i in 0 until screen.preferenceCount) {
                    val p = screen.getPreference(i)
                    assertFalse("Nested PreferenceScreen must not be emitted: ${p.title}", p is PreferenceScreen)
                    if (p is PreferenceCategory) {
                        if (p.title == "Grouped Section") groupedCategory = p
                        for (j in 0 until p.preferenceCount) {
                            assertFalse(p.getPreference(j) is PreferenceCategory)
                            assertFalse(p.getPreference(j) is PreferenceScreen)
                        }
                    }
                }
                assertNotNull(groupedCategory)
                assertEquals(null, groupedCategory!!.summary)
                val footerPref = groupedCategory.getPreference(groupedCategory.preferenceCount - 1)
                assertFalse(footerPref.isSelectable)
                assertFalse(footerPref.isPersistent)
                assertEquals("Full multi-line section explanation", footerPref.summary.toString())

                // Login preference summary should include only host, never raw OAuth query parameters
                val loginSummary = oauthLogin!!.summary.toString()
                assertTrue(loginSummary.contains("auth.example.org"))
                assertFalse(loginSummary.contains("client_id"))

                // '%' in subtitle must not crash ListPreference.summary getter
                assertEquals("Keep 100% original · High", selectPref!!.summary.toString())
                assertEquals("100% zoom · Auto", segmentPref!!.summary.toString())

                // Nested DialogPreferences inside group/page must carry explicit dialogTitle
                assertEquals("Nested Select", nestedSelect!!.dialogTitle.toString())
                assertEquals("Nested Multi", nestedMulti!!.dialogTitle.toString())
                assertEquals("Nested Text", nestedText!!.dialogTitle.toString())

                assertTrue(switchPref!!.callChangeListener(true))
                assertTrue(prefs.getBoolean("nsfw_toggle", false))

                assertTrue(buttonPref!!.onPreferenceClickListener!!.onPreferenceClick(buttonPref))
                assertEquals(listOf("refresh_cfg"), notifications)
            } catch (t: Throwable) {
                errRef.set(t)
            }
        }
        errRef.get()?.let { throw AssertionError("Main-thread PreferenceScreen check failed", it) }
    }

    @Test
    fun canvasBackendRejectsOomBombsAndStepperEditableListReturnFalseAndPersistNormalized() {
        val backend = AndroidAidokuCanvasBackend()
        val oomBombPng = ByteArray(24).apply {
            byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A).copyInto(this, 0)
            byteArrayOf(
                0,
                0,
                0,
                13,
                'I'.code.toByte(),
                'H'.code.toByte(),
                'D'.code.toByte(),
                'R'.code.toByte(),
            ).copyInto(this, 8)
            // 20000 x 5000 exceeds MAX_PIXELS (72M)
            byteArrayOf(0x00, 0x00, 0x4E, 0x20, 0x00, 0x00, 0x13, 0x88.toByte()).copyInto(this, 16)
        }
        assertEquals(null, backend.decodeImage(oomBombPng))

        // 70000 x 10 exceeds MAX_DIMENSION (65536) even at small pixel count
        val dimBombPng = oomBombPng.clone().apply {
            byteArrayOf(0x00, 0x01, 0x11, 0x70, 0x00, 0x00, 0x00, 0x0A).copyInto(this, 16)
        }
        assertEquals(null, backend.decodeImage(dimBombPng))

        // Legitimate tall multi-slice strip (16 x 20000 > 16384 px) decodes cleanly within 72M px budget
        val tallCtx = backend.newContext(16f, 20_000f)
        assertNotNull(tallCtx)
        val tallSnap = tallCtx!!.snapshotImage()
        assertNotNull(tallSnap)
        val tallPng = tallSnap!!.encodePng()
        assertNotNull(tallPng)
        tallSnap.release()
        tallCtx.release()
        val decodedTall = backend.decodeImage(tallPng!!)
        assertNotNull(decodedTall)
        assertEquals(16f, decodedTall!!.width, 0.1f)
        assertEquals(20_000f, decodedTall.height, 0.1f)
        decodedTall.release()

        val ctx1200 = backend.newContext(1200f, 1200f)
        assertNotNull(ctx1200)
        val snap = ctx1200!!.snapshotImage()
        assertNotNull(snap)
        val png = snap!!.encodePng()
        assertNotNull(png)
        assertTrue(png!!.size > 64)
        snap.release()
        ctx1200.release()

        val prefsName = "aix_art_stepper_${UUID.randomUUID()}"
        sharedPrefNames.add(prefsName)
        val prefs = ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE)
        val manifest = AixSourceJson(
            info = AixSourceInfo(id = "multi.steppertest", name = "Stepper ART", version = 1, languages = listOf("en")),
        )
        val settings = listOf(
            AixSettingDef(
                type = "stepper",
                key = "zoom_pct",
                title = "Zoom",
                minimumValue = 200.0,
                maximumValue = 50.0,
            ),
            AixSettingDef(
                type = "editable-list",
                key = "blocked_tags",
                title = "Blocked Tags",
            ),
        )
        val defaultsStore = AidokuDefaultsStore(
            backend = SharedPreferencesAidokuDefaultsBackend(prefs, manifest, settings),
            manifest = manifest,
            settings = settings,
        )
        val errRef = AtomicReference<Throwable?>(null)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            try {
                val manager = PreferenceManager(ctx).apply {
                    preferenceDataStore = SharedPreferencesDataStore(prefs)
                }
                val screen = manager.createPreferenceScreen(ctx)
                AidokuSettingsMapper.populatePreferenceScreen(
                    screen = screen,
                    manifest = manifest,
                    settings = settings,
                    defaultsStore = defaultsStore,
                    prefs = prefs,
                    onNotification = {},
                )
                val stepper = screen.findPreference<EditTextPreference>("zoom_pct")!!
                val editableList = screen.findPreference<EditTextPreference>("blocked_tags")!!

                assertFalse(stepper.callChangeListener("999"))
                assertEquals("200", prefs.getString("zoom_pct", null))
                assertEquals("200", stepper.text)

                assertFalse(stepper.callChangeListener("NaN"))
                assertEquals("200", prefs.getString("zoom_pct", null))

                assertFalse(editableList.callChangeListener("  tag1 \n\n  tag2  \n "))
                assertEquals("tag1\ntag2", prefs.getString("blocked_tags", null))
                assertEquals("tag1\ntag2", editableList.text)
            } catch (t: Throwable) {
                errRef.set(t)
            }
        }
        errRef.get()?.let { throw AssertionError("Stepper / editable-list persistence check failed", it) }
    }

    @Test
    fun aidokuSliceCacheKeysIsolateRealChapterCacheAndBackupExcludesTokens() {
        val cache = ChapterCache(ctx, Json { ignoreUnknownKeys = true })
        val stripUrl = "https://aidoku-art.invalid/strip/${UUID.randomUUID()}.png"
        val slice0 = AidokuPageDescriptor.cacheKeyImageUrl(stripUrl, mapOf("slice" to "0"))
        val slice1 = AidokuPageDescriptor.cacheKeyImageUrl(stripUrl, mapOf("slice" to "1"))
        val nonHttpCh1 = AidokuPageDescriptor.cacheKeyImageUrl(
            "https://aidoku-request.invalid/resolve/101/digestA/0",
            mapOf("slice" to "0"),
        )
        val nonHttpCh2 = AidokuPageDescriptor.cacheKeyImageUrl(
            "https://aidoku-request.invalid/resolve/101/digestB/0",
            mapOf("slice" to "0"),
        )
        assertFalse(slice0 == slice1)
        assertFalse(nonHttpCh1 == nonHttpCh2)

        val bytes0 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 1, 2, 3, 4)
        val bytes1 = byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 5, 6, 7, 8)
        cleanups.add {
            cache.getImageFile(slice0).delete()
            cache.getImageFile(slice1).delete()
        }
        cache.putImageToCache(
            slice0,
            Response.Builder()
                .request(Request.Builder().url(slice0).build())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(bytes0.toResponseBody(null))
                .build(),
        )
        cache.putImageToCache(
            slice1,
            Response.Builder()
                .request(Request.Builder().url(slice1).build())
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(bytes1.toResponseBody(null))
                .build(),
        )
        assertTrue(cache.isImageInCache(slice0))
        assertTrue(cache.isImageInCache(slice1))
        assertTrue(cache.getImageFile(slice0).readBytes().contentEquals(bytes0))
        assertTrue(cache.getImageFile(slice1).readBytes().contentEquals(bytes1))

        assertTrue(SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey("__aidoku_rt_sessionid"))
        assertTrue(SourcePreferenceBackupPolicy.isSensitiveSourcePrefKey("__aidoku_rt_passhash"))
        assertTrue(SourcePreferenceBackupPolicy.isEndpointSourcePrefKey("__aidoku_rt_base_url"))
    }

    @Test
    fun fileProviderSharesDiagnosticsDirectoryAndRejectsPrivateAixFiles() {
        val diagnosticsDir = File(ctx.filesDir, "diagnostics")
        val hadDiagnosticsDir = diagnosticsDir.exists()
        assertTrue(diagnosticsDir.exists() || diagnosticsDir.mkdirs())
        val diagProbe = File(diagnosticsDir, "probe-${UUID.randomUUID()}.log").apply {
            writeText("probe")
        }
        val secretProbe = File(ctx.filesDir, "aix_sources/secret-${UUID.randomUUID()}.json")
        try {
            val sharedUri = diagProbe.getUriCompat(ctx)
            assertEquals("content", sharedUri.scheme)
            assertThrows(IllegalArgumentException::class.java) {
                secretProbe.getUriCompat(ctx)
            }
        } finally {
            diagProbe.delete()
            if (!hadDiagnosticsDir) {
                diagnosticsDir.delete()
            }
        }
    }

    @Test
    fun bundledAssetsSeedFiveSourcesAndRespectUninstall() {
        val tempRoot = newTempDir()
        val netCacheParent = File(tempRoot, "net_ctx").apply { mkdirs() }
        val isolatedCtx = object : ContextWrapper(ctx) {
            override fun getCacheDir(): File = netCacheParent
        }
        val netHelper = NetworkHelper(isolatedCtx, NetworkPreferences(InMemoryPreferenceStore()))
        val baseHttp = OkHttpClient()
        cleanups.add {
            runCatching { netHelper.client.cache?.close() }
            runCatching { netHelper.client.dispatcher.executorService.shutdown() }
            runCatching { netHelper.client.connectionPool.evictAll() }
            runCatching { baseHttp.dispatcher.executorService.shutdown() }
            runCatching { baseHttp.connectionPool.evictAll() }
        }

        val prefsName = "aix_bundled_prefs_${UUID.randomUUID()}"
        sharedPrefNames.add(prefsName)
        val sourcePrefs = SourcePreferences(InMemoryPreferenceStore())
        sourcePrefs.enabledLanguages.set(emptySet())
        val rootDir = File(tempRoot, "aix_sources")
        val inlineCacheDir = File(tempRoot, "aix_inline")

        val bundled = AixSourceManager.listBundledAssets(ctx)
        assertEquals(
            listOf(
                "ja.mangamura.aix",
                "ja.rawkuma.aix",
                "ko.eleventoon.aix",
                "multi.ehentai.aix",
                "multi.mangadex.aix",
            ),
            bundled.map { it.fileName },
        )

        val manager1 = AixSourceManager(
            context = ctx,
            networkHelper = netHelper,
            sourcePreferences = sourcePrefs,
            rootDir = rootDir,
            inlineCacheDir = inlineCacheDir,
            prefsProvider = { ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE) },
            canvasBackend = AndroidAidokuCanvasBackend(),
            baseHttpClient = baseHttp,
            bundledAssetsProvider = { AixSourceManager.listBundledAssets(ctx) },
        )
        val seededIds = manager1.installedPackagesFlow.value.map { it.aidokuId }.toSet()
        assertEquals(
            setOf("ja.mangamura", "ja.rawkuma", "ko.eleventoon", "multi.ehentai", "multi.mangadex"),
            seededIds,
        )
        val removedPkg = manager1.installedPackagesFlow.value.first { it.aidokuId == "ja.rawkuma" }
        assertTrue(manager1.uninstall(removedPkg.sourceId))
        manager1.installedSourcesFlow.value.forEach { it.close() }

        val manager2 = AixSourceManager(
            context = ctx,
            networkHelper = netHelper,
            sourcePreferences = sourcePrefs,
            rootDir = rootDir,
            inlineCacheDir = inlineCacheDir,
            prefsProvider = { ctx.getSharedPreferences(prefsName, Context.MODE_PRIVATE) },
            canvasBackend = AndroidAidokuCanvasBackend(),
            baseHttpClient = baseHttp,
            bundledAssetsProvider = { AixSourceManager.listBundledAssets(ctx) },
        )
        cleanups.add { manager2.installedSourcesFlow.value.forEach { it.close() } }
        assertEquals(
            setOf("ja.mangamura", "ko.eleventoon", "multi.ehentai", "multi.mangadex"),
            manager2.installedPackagesFlow.value.map { it.aidokuId }.toSet(),
        )
    }

    private fun newTempDir(): File {
        val dir = File(ctx.cacheDir, "aix_art_test_${UUID.randomUUID()}")
        assertTrue(dir.mkdirs())
        tempDirs.add(dir)
        return dir
    }

    private fun buildZipBytes(entries: Map<String, ByteArray>): ByteArray {
        val out = ByteArrayOutputStream()
        ZipOutputStream(out).use { zos ->
            for ((path, content) in entries) {
                zos.putNextEntry(ZipEntry(path))
                zos.write(content)
                zos.closeEntry()
            }
        }
        return out.toByteArray()
    }

    private fun buildAidokuWasmWithSearchPayload(payload: ByteArray): ByteArray {
        val resultBuf = ByteBuffer.allocate(8 + payload.size).order(ByteOrder.LITTLE_ENDIAN).apply {
            putInt(8 + payload.size)
            putInt(0)
            put(payload)
        }.array()

        val out = ByteArrayOutputStream()
        out.write(byteArrayOf(0x00, 0x61, 0x73, 0x6d, 0x01, 0x00, 0x00, 0x00))

        // Type section (1)
        val types = ByteArrayOutputStream().apply {
            write(4)
            write(byteArrayOf(0x60, 0x00, 0x00)) // 0: () -> ()
            write(byteArrayOf(0x60, 0x01, 0x7f, 0x00)) // 1: (i32) -> ()
            write(byteArrayOf(0x60, 0x02, 0x7f, 0x7f, 0x01, 0x7f)) // 2: (i32, i32) -> i32
            write(byteArrayOf(0x60, 0x03, 0x7f, 0x7f, 0x7f, 0x01, 0x7f)) // 3: (i32, i32, i32) -> i32
        }.toByteArray()
        writeSection(out, 1, types)

        // Function section (3)
        writeSection(out, 3, byteArrayOf(5, 0, 1, 3, 3, 2))

        // Memory section (5): min=1 page
        writeSection(out, 5, byteArrayOf(1, 0x00, 0x01))

        // Export section (7)
        val exports = ByteArrayOutputStream().apply {
            write(6)
            writeExport(this, "memory", 0x02, 0)
            writeExport(this, "start", 0x00, 0)
            writeExport(this, "free_result", 0x00, 1)
            writeExport(this, "get_search_manga_list", 0x00, 2)
            writeExport(this, "get_manga_update", 0x00, 3)
            writeExport(this, "get_page_list", 0x00, 4)
        }.toByteArray()
        writeSection(out, 7, exports)

        // Code section (10)
        val code = ByteArrayOutputStream().apply {
            write(5)
            write(byteArrayOf(0x02, 0x00, 0x0b)) // fn 0: start -> nop
            write(byteArrayOf(0x02, 0x00, 0x0b)) // fn 1: free_result -> nop
            write(byteArrayOf(0x04, 0x00, 0x41, 0x10, 0x0b)) // fn 2: return ptr=16
            write(byteArrayOf(0x04, 0x00, 0x41, 0x7e, 0x0b)) // fn 3: return -2
            write(byteArrayOf(0x04, 0x00, 0x41, 0x7e, 0x0b)) // fn 4: return -2
        }.toByteArray()
        writeSection(out, 10, code)

        // Data section (11): active segment mem=0 offset=i32.const 16
        val data = ByteArrayOutputStream().apply {
            write(1) // 1 segment
            write(0x00) // active memory 0
            write(byteArrayOf(0x41, 0x10, 0x0b)) // offset = 16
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
