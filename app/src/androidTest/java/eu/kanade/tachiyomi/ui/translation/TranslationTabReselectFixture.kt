package eu.kanade.tachiyomi.ui.translation

import android.app.NotificationManager
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.content.res.Configuration
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.util.Xml
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.tachiyomi.crash.TraceLog
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.translation.ModelDownloadManager
import eu.kanade.tachiyomi.data.translation.StartupEnginePrewarm
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationCache
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.data.translation.TranslationStatsStore
import eu.kanade.tachiyomi.data.translation.TranslationStore
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.EngineTrace
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.TranslationEngine
import mihon.translation.NativeDiagnosticIdleGuard
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.xmlpull.v1.XmlPullParser
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.domain.category.interactor.GetCategories
import tachiyomi.domain.category.repository.CategoryRepository
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.interactor.GetChaptersByMangaId
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.interactor.GetFavorites
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.model.StubSource
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.translation.service.TranslationPreferences
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.fullType
import uy.kohesive.injekt.api.get
import java.io.Closeable
import java.io.File
import java.io.FileInputStream
import java.io.FileNotFoundException
import java.io.IOException
import java.io.StringReader
import java.lang.reflect.Proxy
import java.lang.reflect.Type
import java.security.MessageDigest
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

internal enum class ReselectState { COLD, MASTER_OFF, WARM_PENDING, PAUSED }

internal data class ReselectSnapshot(
    val master: Boolean,
    val masterIsSet: Boolean,
    val translatePaused: Boolean,
    val nightPaused: Boolean,
    val warm: Boolean,
    val loading: Boolean,
    val engine: Any?,
    val releaseGeneration: Long,
    val serializedQueue: Map<String, Any?>,
    val queue: List<eu.kanade.tachiyomi.data.translation.model.TranslationItem>,
    val inferenceCalls: Int,
    val closeCalls: Int,
    val inFlight: Int,
)

/** UUID preferences, repositories, source and storage; no existing manga database is opened. */
internal class TranslationTabReselectFixture(
    private val target: Context,
    method: String,
    locale: Locale = Locale.ENGLISH,
) {
    private val uuid = UUID.randomUUID().toString()
    private val prefix = "translation-reselect-$uuid"
    private val root = File(target.cacheDir.canonicalFile, prefix)
    private val ownedPreferences = ConcurrentHashMap.newKeySet<String>()
    val configuration = Configuration(target.resources.configuration).apply { setLocale(locale) }
    val context: Context = object : ContextWrapper(target.createConfigurationContext(configuration)) {
        override fun getFilesDir() = File(root, "files")
        override fun getCacheDir() = File(root, "cache")
        override fun getApplicationContext(): Context = this
        override fun getDatabasePath(name: String): File {
            check(name.matches(Regex("[A-Za-z0-9_.-]+")))
            return File(root, "database/$name")
        }
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            check(name.matches(Regex("[A-Za-z0-9_.-]+")))
            val owned = "$prefix-$name"
            synchronized(ownedPreferences) {
                if (owned !in ownedPreferences) {
                    for (suffix in listOf(".xml", ".xml.bak")) {
                        val leaf = File(preferenceDirectory(), "$owned$suffix")
                        check(!leaf.exists() && leaf.canonicalFile == leaf.absoluteFile) {
                            "RESELECT_UUID_PREFERENCE_ALREADY_EXISTS"
                        }
                    }
                    ownedPreferences += owned
                }
            }
            return target.getSharedPreferences(owned, mode)
        }
    }
    val report = JSONObject().put("schemaVersion", 1).put("testMethod", method)
        .put("terminal", false).put("passed", false).put("actualHomeNavigationItem", true)
        .put("actualTranslationTabContent", true).put("completeHomeActivity", false)
        .put("nativeInference", false).put("http", false).put("navigationTouchTaps", 0)
        .put("repositoryStorage", "UUID_MEMORY_ONLY").put("existingMangaDatabaseWrites", 0)
    private val leases = mutableListOf<Closeable>()
    private val owners = mutableListOf<Any>()
    private lateinit var oldPreferences: Map<String, ByteArray>
    private lateinit var oldWork: Map<String, List<WorkInfo>>
    private lateinit var oldNotifications: List<String>
    private var prewarm: ReselectPrewarmLease? = null
    private var configLease: ReselectStorageLease? = null
    private var originalStorageIdentity: StoragePreferences? = null
    private var prepared = false
    private var rootCreated = false
    var uiContentStarted = false
    private var compositionOwner: Job? = null
    private val fake = ReselectEngine()
    private lateinit var preferences: TranslationPreferences
    private lateinit var service: TranslationEngineService
    private lateinit var manager: TranslationManager
    private lateinit var store: TranslationStore
    private lateinit var manga: Manga
    private lateinit var chapter: Chapter
    private val repositoryReads = AtomicInteger()
    private val preferenceCaptures = JSONArray()

    fun prepare() = runBlocking {
        NativeDiagnosticIdleGuard.requireIdle(target)
        check(!TraceLog.isEnabled && EngineTrace.sink == null) { "RESELECT_GLOBAL_TRACE_MUST_BE_DISABLED" }
        awaitBackground()
        oldPreferences = rawPreferences("BEFORE")
        oldWork = work()
        check(
            oldWork.values.flatten().all {
                it.state.isFinished
            },
        ) { "RESELECT_EXISTING_TRANSLATION_WORK_MUST_BE_FINISHED" }
        oldNotifications = notifications()
        prewarm = ReselectPrewarmLease()

        // Force this singleton's cache under ORIGINAL DI before installing any private factory.
        val originalStorage = Injekt.get<StoragePreferences>()
        originalStorageIdentity = originalStorage
        val cachedStorage = TranslationEngineConfig.storagePreferences
        check(cachedStorage === originalStorage) { "RESELECT_CONFIG_ORIGINAL_STORAGE_IDENTITY_REQUIRED" }
        check(!root.exists() && root.parentFile == target.cacheDir.canonicalFile && root.mkdir())
        rootCreated = true
        for (name in listOf("files", "cache", "storage")) check(File(root, name).mkdir())
        preferences = TranslationPreferences(privateStore("settings")).apply {
            translationMasterEnabled.set(false)
            translationEnabled.set(false)
            liveTranslate.set(false)
            nightReadEnabled.set(false)
            inpaintMethod.set("boxfill")
            liveInpaintMethod.set("boxfill")
        }
        lease(fullType<TranslationPreferences>().type, preferences)
        lease(fullType<UiPreferences>().type, UiPreferences(privateStore("ui")))
        val storageRoot = File(root, "storage")
        val storagePreferences = StoragePreferences(
            object : FolderProvider {
                override fun directory() = storageRoot
                override fun path() = Uri.fromFile(storageRoot).toString()
            },
            privateStore("storage"),
        )
        configLease = ReselectStorageLease(storagePreferences)
        lease(fullType<StoragePreferences>().type, storagePreferences)
        val storage = StorageManager(context, storagePreferences).also(owners::add)
        lease(fullType<StorageManager>().type, storage)
        val provider = DownloadProvider(context, storage, LibraryPreferences(privateStore("library")))
        lease(fullType<DownloadProvider>().type, provider)

        val ownedId = (UUID.fromString(uuid).mostSignificantBits and Long.MAX_VALUE).coerceAtLeast(10_000_000)
        val source = StubSource(ownedId, "all", "Reselect fixture $uuid")
        val sources = ReselectSources(source)
        lease(fullType<SourceManager>().type, sources)
        manga =
            Manga.create().copy(
                id = ownedId,
                source = source.id,
                title = "Reselect fixture $uuid",
                url = "/$uuid",
                initialized = true,
            )
        chapter =
            Chapter.create().copy(
                id = ownedId,
                mangaId = manga.id,
                name = "Owned pending chapter",
                url = "/$uuid/chapter",
            )
        val mangas = proxy(MangaRepository::class.java) { name, arguments ->
            check(name == "getMangaById" && arguments.first() == manga.id) { "RESELECT_UNOWNED_MANGA_ACCESS" }
            repositoryReads.incrementAndGet()
            manga
        }
        val chapters = proxy(ChapterRepository::class.java) { name, arguments ->
            check(name == "getChapterById" && arguments.first() == chapter.id) { "RESELECT_UNOWNED_CHAPTER_ACCESS" }
            repositoryReads.incrementAndGet()
            chapter
        }
        lease(fullType<MangaRepository>().type, mangas)
        lease(fullType<ChapterRepository>().type, chapters)
        lease(fullType<GetManga>().type, GetManga(mangas))
        lease(fullType<GetChapter>().type, GetChapter(chapters))
        lease(fullType<GetFavorites>().type, GetFavorites(mangas))
        lease(fullType<GetChaptersByMangaId>().type, GetChaptersByMangaId(chapters))
        val categories = proxy(CategoryRepository::class.java) { _, _ -> error("RESELECT_CATEGORY_QUERY_FORBIDDEN") }
        lease(fullType<CategoryRepository>().type, categories)
        lease(fullType<GetCategories>().type, GetCategories(categories))
        service = TranslationEngineService(context).also(owners::add)
        lease(fullType<TranslationEngineService>().type, service)
        lease(fullType<TranslationStatsStore>().type, TranslationStatsStore(context))
        lease(fullType<ModelDownloadManager>().type, ModelDownloadManager(context).also(owners::add))
        val cache = TranslationCache(context, provider, sources, preferences).also(owners::add)
        lease(fullType<TranslationCache>().type, cache)
        manager = TranslationManager(context).also(owners::add)
        lease(fullType<TranslationManager>().type, manager)
        store = reselectField(manager, "translationStore") as TranslationStore
        prepared = true
    }

    fun prepareState(state: ReselectState) = runBlocking {
        check(prepared)
        val pending = state == ReselectState.WARM_PENDING || state == ReselectState.PAUSED
        preferences.translationMasterEnabled.set(state != ReselectState.MASTER_OFF)
        // Load the actual serialized queue through real TranslationStore/Manager and private repos.
        // Item pause is a fixture gate; pool pause remains independent and is asserted below.
        store.save(
            if (pending) {
                listOf(
                    TranslationStore.Saved(
                        manga.id,
                        chapter.id,
                        "boxfill",
                        reRenderMethod = null,
                        errored = false,
                        paused = true,
                    ),
                )
            } else {
                emptyList()
            },
            paused = state == ReselectState.PAUSED,
            nightPaused = false,
        )
        manager.ensureRestored()
        if (pending) {
            assertEquals(listOf(chapter.id), manager.queueState.value.map { it.chapter.id })
            assertTrue(manager.queueState.value.single().paused)
            assertTrue(repositoryReads.get() >= 2)
            manager.markForTranslate(chapter.id)
            assertTrue(chapter.id in store.restorePendingMarks(Long.MIN_VALUE).translate)
            assertEquals(listOf(chapter.id), store.restore().map { it.chapter.id })
            reselectSet(service, "engine", fake)
            reselectSet(service, "warmedUp", true)
            @Suppress("UNCHECKED_CAST")
            (reselectField(service, "_warm") as MutableStateFlow<Boolean>).value = true
        }
        report.put("persistedQueuePrepared", pending).put("durablePendingMarkPrepared", pending)
            .put("individualItemPausedToForbidWorker", pending)
            .put("privateStoreRestoreVerified", true)
        assertPrepared(snapshot(), state)
    }

    fun snapshot(): ReselectSnapshot = ReselectSnapshot(
        master = preferences.translationMasterEnabled.get(),
        masterIsSet = preferences.translationMasterEnabled.isSet(),
        translatePaused = manager.isTranslatePaused.value,
        nightPaused = manager.isNightPaused.value,
        warm = service.warm.value,
        loading = service.loading.value,
        engine = reselectNullableField(service, "engine"),
        releaseGeneration = reselectField(reselectField(service, "idleRelease"), "generation") as Long,
        serializedQueue = context.getSharedPreferences("active_translations", Context.MODE_PRIVATE).all
            .mapValues { (_, value) -> if (value is Set<*>) value.toSet() else value },
        queue = manager.queueState.value.toList(),
        inferenceCalls = fake.calls.get(),
        closeCalls = fake.closes.get(),
        inFlight = (reselectField(service, "inFlight") as AtomicInteger).get(),
    )

    fun assertPrepared(snapshot: ReselectSnapshot, state: ReselectState) {
        val pending = state == ReselectState.WARM_PENDING || state == ReselectState.PAUSED
        assertEquals("RESELECT_MASTER_EXPECTATION", state != ReselectState.MASTER_OFF, snapshot.master)
        assertEquals("RESELECT_POOL_PAUSE_EXPECTATION", state == ReselectState.PAUSED, snapshot.translatePaused)
        assertFalse(snapshot.nightPaused)
        assertEquals(pending, snapshot.warm)
        assertFalse(snapshot.loading)
        assertEquals(if (pending) 1 else 0, snapshot.queue.size)
        if (pending) assertSame(fake, snapshot.engine) else assertEquals(null, snapshot.engine)
        assertEquals(0, snapshot.inferenceCalls)
        assertEquals(0, snapshot.closeCalls)
        assertEquals(0, snapshot.inFlight)
        assertEquals(0, TranslationBusy.active.value)
    }

    override fun toString() = "TranslationTabReselectFixture(owned)"

    fun observeCompositionOwner(owner: Job) {
        check(compositionOwner == null || compositionOwner === owner) { "RESELECT_COMPOSITION_OWNER_CHANGED" }
        compositionOwner = owner
    }

    /** Both settings fixtures capture this boundary before interacting with their Compose host. */
    fun verifyComposeHostPreferenceBoundary() {
        check(prepared && ::oldPreferences.isInitialized && !uiContentStarted && compositionOwner == null)
        check(report.optString("testFamily") in setOf("MODEL_DISCOVERY_SETTINGS_RACE", "MODEL_DOWNLOAD_SETTINGS_RETRY"))
        check(report.optBoolean("composeHostObservedBeforeScenario"))
        check(!report.has("composeHostPreferenceBoundary")) { "RESELECT_HOST_BOUNDARY_ALREADY_CAPTURED" }
        val leaf = "android.app.ActivityThread.IDS.xml"
        val observation = JSONObject().put("phase", "AFTER_COMPOSE_HOST_BEFORE_TEST_SCENARIO")
            .put("allowedChangedFile", "shared_prefs/$leaf").put("initialBeforeCapturePhase", "BEFORE")
            .put("reason", "ANDROID_COMPOSE_COMPONENT_ACTIVITY_HOST_CREATION")
            .put("beforeExistingFileCount", oldPreferences.size).put("devicePreferenceWrites", 0)
            .put("counterFilePresentAtInitialBoundary", leaf in oldPreferences)
            .put("counterDocumentProofApplicable", leaf in oldPreferences)
            .put("counterOrPreferenceValuesReported", false).put("ramBaselineAdvanced", false).put("passed", false)
        report.put("composeHostPreferenceBoundary", observation)

        data class CounterDocument(val text: String, val key: String, val value: String, val valueRange: IntRange)

        fun counterDocument(bytes: ByteArray): CounterDocument {
            val text = bytes.toString(Charsets.UTF_8)
            check(text.toByteArray(Charsets.UTF_8).contentEquals(bytes)) { "RESELECT_HOST_COUNTER_UTF8_REQUIRED" }
            val parser = Xml.newPullParser().apply { setInput(StringReader(text)) }
            var roots = 0
            var entries = 0
            var key: String? = null
            var value: String? = null
            var event = parser.eventType
            while (event != XmlPullParser.END_DOCUMENT) {
                when (event) {
                    XmlPullParser.START_TAG -> when (parser.depth) {
                        1 -> check(++roots == 1 && parser.name == "map" && parser.attributeCount == 0) {
                            "RESELECT_HOST_COUNTER_ROOT_REQUIRED"
                        }
                        2 -> {
                            check(++entries == 1 && parser.name == "int" && parser.attributeCount == 2) {
                                "RESELECT_HOST_SINGLE_INT_COUNTER_REQUIRED"
                            }
                            val attributes = (0 until parser.attributeCount).map { index ->
                                check(parser.getAttributeNamespace(index).isNullOrEmpty())
                                parser.getAttributeName(index)
                            }.toSet()
                            check(attributes == setOf("name", "value")) { "RESELECT_HOST_COUNTER_ATTRIBUTES_REQUIRED" }
                            key = parser.getAttributeValue(null, "name")
                            value = parser.getAttributeValue(null, "value")
                        }
                        else -> error("RESELECT_HOST_COUNTER_NESTING_FORBIDDEN")
                    }
                    XmlPullParser.TEXT -> check(parser.isWhitespace) { "RESELECT_HOST_COUNTER_TEXT_FORBIDDEN" }
                }
                event = parser.next()
            }
            check(roots == 1 && entries == 1 && !key.isNullOrBlank()) { "RESELECT_HOST_COUNTER_FIELDS_REQUIRED" }
            val unsigned = checkNotNull(value)
            check(
                unsigned.matches(Regex("[0-9]+")) &&
                    unsigned.toLongOrNull()?.let { it in 0L..Int.MAX_VALUE.toLong() } == true,
            ) { "RESELECT_HOST_UNSIGNED_INT_COUNTER_REQUIRED" }
            val match = Regex("""\bvalue\s*=\s*(["'])([0-9]+)\1""").findAll(text).singleOrNull()
            check(match != null && match.groupValues[2] == unsigned) { "RESELECT_HOST_RAW_COUNTER_VALUE_REQUIRED" }
            return CounterDocument(text, checkNotNull(key), unsigned, checkNotNull(match.groups[2]).range)
        }

        fun sha256(bytes: ByteArray) = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 0xff) }

        val current = rawPreferences("AFTER_COMPOSE_HOST")
        try {
            val ownedFiles = ownedPreferences.flatMap { listOf("$it.xml", "$it.xml.bak") }.toSet()
            val currentExisting = current.keys - ownedFiles
            val inventoryExact = currentExisting == oldPreferences.keys
            observation.put("afterExistingFileCount", currentExisting.size)
                .put("originalInventoryExact", inventoryExact)
                .put("ownedPreferenceFileCount", current.size - currentExisting.size)
            check(inventoryExact) { "RESELECT_HOST_EXISTING_PREFERENCE_INVENTORY" }
            val changed = oldPreferences.keys.filter { name ->
                !oldPreferences.getValue(name).contentEquals(current.getValue(name))
            }
            val others = oldPreferences.keys - leaf
            val unchangedOthers = others.count { name ->
                oldPreferences.getValue(name).contentEquals(current.getValue(name))
            }
            observation.put("originalStrictRawComparisonPassed", changed.isEmpty())
                .put("changedExistingFileCount", changed.size).put("unchangedOtherFileCount", unchangedOthers)
                .put("unchangedExistingFileCount", oldPreferences.size - changed.size)
                .put("otherExistingRawBytesExact", unchangedOthers == others.size)
            check((changed.isEmpty() || changed == listOf(leaf)) && unchangedOthers == others.size) {
                "RESELECT_HOST_ONLY_ACTIVITY_IDS_COUNTER_MAY_CHANGE"
            }
            if (leaf !in oldPreferences) {
                check(changed.isEmpty() && unchangedOthers == oldPreferences.size) {
                    "RESELECT_HOST_ABSENT_COUNTER_REQUIRES_ALL_RAW_BYTES_EXACT"
                }
                observation.put("counterValueChanged", false).put("ramBaselineAdvanced", false).put("passed", true)
                return
            }
            val before = oldPreferences.getValue(leaf)
            val after = current.getValue(leaf)
            observation.put("initialCounterSha256", sha256(before)).put("hostCounterSha256", sha256(after))
            val original = counterDocument(before)
            val host = counterDocument(after)
            val sameKey = original.key == host.key
            val counterChanged = original.value != host.value
            observation.put("counterDocumentRootIdentity", true).put("counterEntryCountIdentity", true)
                .put("counterEntryTypeIdentity", true).put("counterEntryKeyIdentity", sameKey)
                .put("counterAttributeNamesIdentity", true).put("beforeCounterIsUnsignedInt", true)
                .put("afterCounterIsUnsignedInt", true).put("counterValueChanged", counterChanged)
            check(sameKey && counterChanged == changed.isNotEmpty()) {
                "RESELECT_HOST_COUNTER_FIELDS_IDENTITY_REQUIRED"
            }
            val replaced = original.text.replaceRange(original.valueRange, host.value).toByteArray(Charsets.UTF_8)
            try {
                val exact = replaced.contentEquals(after)
                observation.put("exactCounterValueReplacementMatchesWholeFile", exact)
                check(exact) { "RESELECT_HOST_COUNTER_VALUE_ONLY_RAW_REPLACEMENT_REQUIRED" }
            } finally {
                replaced.fill(0)
            }
            // Never rewrite a device file. Advance RAM only if the verified counter actually changed.
            if (counterChanged) {
                oldPreferences = oldPreferences + (leaf to after.copyOf())
                before.fill(0)
                observation.put("ramBaselineAdvanced", true)
            }
            observation.put("passed", true)
        } finally {
            wipePreferences(current)
        }
    }

    fun close() {
        try {
            closeOwned()
        } finally {
            if (::oldPreferences.isInitialized) wipePreferences(oldPreferences)
        }
    }

    private fun closeOwned() = runBlocking {
        var failure: Throwable? = null
        suspend fun cleanup(action: suspend () -> Unit) {
            try {
                action()
            } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
        }
        cleanup { awaitBackground() }
        cleanup {
            if (uiContentStarted) {
                val owner = checkNotNull(compositionOwner) { "RESELECT_COMPOSITION_LIFETIME_UNPROVEN" }
                withTimeout(10_000) { owner.join() }
                check(owner.isCompleted) { "RESELECT_COMPOSITION_EFFECTS_NOT_DRAINED" }
            }
        }
        report.put("compositionEffectsDrained", failure == null)
        // If the host/effects still own callbacks, leave private bindings/files intact for recovery.
        failure?.let { throw it }
        // Compose's host has closed before this outer rule runs. Stop private queue collectors first.
        if (::manager.isInitialized) cleanup { stopScope(manager) }
        if (::service.isInitialized) cleanup { withTimeout(10_000) { service.shutdown() } }
        for (owner in owners.asReversed()) cleanup { stopScope(owner) }
        report.put("ownedScopesDrained", failure == null)
        failure?.let { throw it }
        cleanup {
            assertEquals("RESELECT_NO_MODEL_INFERENCE", 0, fake.calls.get())
            assertEquals("RESELECT_NO_SHARED_PAGE_OPERATION", 0, TranslationBusy.active.value)
            if (::service.isInitialized) {
                assertFalse(service.warm.value)
                assertFalse(service.loading.value)
                assertEquals(null, reselectNullableField(service, "engine"))
            }
        }
        // Restore the cached configuration only after UI/IO no longer reference private stores.
        cleanup { configLease?.close() }
        report.put("cachedConfigurationRestored", configLease?.restored == true)
        for (lease in leases.asReversed()) cleanup { lease.close() }
        cleanup {
            originalStorageIdentity?.let { original ->
                assertSame("RESELECT_ORIGINAL_STORAGE_FACTORY", original, Injekt.get<StoragePreferences>())
                assertSame(
                    "RESELECT_ORIGINAL_CONFIG_STORAGE_CACHE",
                    original,
                    TranslationEngineConfig.storagePreferences,
                )
            }
        }
        report.put("dependencyFactoriesRestored", leases.all { (it as ReselectFactoryLease).restored })
        cleanup { prewarm?.restore() }
        report.put("prewarmControllerRestored", prewarm?.restored == true)
        cleanup {
            if (::oldWork.isInitialized) assertEquals("RESELECT_EXISTING_WORK_UNCHANGED", oldWork, work())
            if (::oldNotifications.isInitialized) {
                assertEquals("RESELECT_EXISTING_NOTIFICATIONS_UNCHANGED", oldNotifications, notifications())
            }
        }
        report.put(
            "existingWorkAndNotificationsExact",
            failure == null && ::oldWork.isInitialized && ::oldNotifications.isInitialized,
        )
        cleanup {
            for (name in ownedPreferences) {
                check(name.startsWith("$prefix-"))
                check(target.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit())
                check(target.deleteSharedPreferences(name))
            }
            if (rootCreated && root.exists()) {
                check(root.canonicalFile == root.absoluteFile && root.parentFile == target.cacheDir.canonicalFile)
                val entries = root.walkTopDown().toList()
                check(entries.size <= 30 && entries.all { it.canonicalFile == it.absoluteFile && it.isDirectory }) {
                    "RESELECT_UNKNOWN_OWNED_FILE_PRESERVED"
                }
                entries.sortedByDescending { it.path.length }.forEach { check(it.delete()) }
                check(!root.exists())
            }
        }
        report.put("ownedFilesAndPreferencesRemoved", failure == null)
        cleanup {
            if (::oldPreferences.isInitialized) {
                val after = rawPreferences("AFTER")
                try {
                    assertEquals("RESELECT_EXISTING_PREFERENCE_INVENTORY", oldPreferences.keys, after.keys)
                    oldPreferences.forEach { (name, bytes) ->
                        assertArrayEquals("RESELECT_EXISTING_PREFERENCE_BYTES", bytes, after.getValue(name))
                    }
                } finally {
                    wipePreferences(after)
                }
            }
            NativeDiagnosticIdleGuard.requireIdle(target)
        }
        val baselinesCaptured =
            ::oldPreferences.isInitialized && ::oldWork.isInitialized && ::oldNotifications.isInitialized
        report.put("existingRawPreferencesExact", failure == null && ::oldPreferences.isInitialized)
            .put("rawPreferencesBaselineCaptured", ::oldPreferences.isInitialized)
            .put("existingWorkBaselineCaptured", ::oldWork.isInitialized)
            .put("notificationsBaselineCaptured", ::oldNotifications.isInitialized)
            .put("fixtureCleanupPassed", failure == null && baselinesCaptured)
        failure?.let { throw it }
    }

    fun publish(failure: Throwable?) {
        report.put("terminal", true)
        if (failure != null) report.put("passed", false).put("failureClass", failure.javaClass.simpleName)
        InstrumentationRegistry.getInstrumentation().sendStatus(
            2,
            Bundle().apply { putString("translationTabReselectEvidence", report.toString()) },
        )
    }

    private fun privateStore(name: String) = AndroidPreferenceStore(
        context,
        context.getSharedPreferences(name, Context.MODE_PRIVATE),
    )

    private fun lease(type: Type, value: Any) {
        leases += ReselectFactoryLease(type, value)
    }

    private suspend fun stopScope(owner: Any) {
        val scope = reselectField(owner, "scope") as CoroutineScope
        withTimeout(10_000) { checkNotNull(scope.coroutineContext[Job]).cancelAndJoin() }
    }

    private suspend fun awaitBackground() {
        withTimeout(10_000) {
            withContext(Dispatchers.Main.immediate) {
                ProcessLifecycleOwner.get().lifecycle.currentStateFlow.first { !it.isAtLeast(Lifecycle.State.STARTED) }
            }
        }
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    }

    private fun work(): Map<String, List<WorkInfo>> = listOf("Translator", "TranslatorHeartbeat").associateWith { tag ->
        WorkManager.getInstance(target).getWorkInfosByTag(tag).get(5, TimeUnit.SECONDS).sortedBy { it.id.toString() }
    }

    private fun notifications(): List<String> = target.getSystemService(
        NotificationManager::class.java,
    ).activeNotifications
        .map { "${it.key}|${it.postTime}|${it.notification.flags}" }.sorted()

    private fun preferenceDirectory(): File {
        // Context's data directory may be expressed through /data/data or /data/user/0.
        // Resolve that authoritative parent once; reject redirects below it, not its OS alias.
        val data = target.dataDir.canonicalFile
        val original = File(target.applicationInfo.dataDir, "shared_prefs")
        report.put(
            "preferenceDirectoryPathObservation",
            JSONObject().put(
                "contextDataMatchesApplicationInfo",
                data == File(target.applicationInfo.dataDir).canonicalFile,
            )
                .put("originalIsDirectory", original.isDirectory)
                .put("originalCanonicalEqualsAbsolute", original.canonicalFile == original.absoluteFile)
                .put("originalCanonicalParentMatchesTargetData", original.canonicalFile.parentFile == data),
        )
        check(data == File(target.applicationInfo.dataDir).canonicalFile && data.isDirectory) {
            "RESELECT_TARGET_DATA_DIRECTORY_REQUIRED"
        }
        val directory = File(data, "shared_prefs")
        check(
            directory.isDirectory && directory.canonicalFile == directory.absoluteFile && directory.parentFile == data,
        ) {
            "RESELECT_TARGET_PREFERENCE_DIRECTORY_REQUIRED"
        }
        return directory
    }

    private fun rawPreferences(phase: String): Map<String, ByteArray> {
        val directory = preferenceDirectory()
        val observation = JSONObject().put("phase", phase).put("captureAttempts", 0).put("readAttempts", 0)
            .put("existingEntries", 0).put("directoryEntries", 0).put("regularFileEntries", 0)
            .put("readableEntries", 0).put("missingEntries", 0).put("unstableCaptures", 0)
            .put("stabilityMismatches", 0).put("acceptedConsecutiveCaptures", 0)
            .put("canonicalEqualsAbsolute", true).put("canonicalParentEqualsOwnedRoot", true)
        preferenceCaptures.put(observation)
        report.put("preferenceCaptureObservations", preferenceCaptures)
        val deadline = SystemClock.elapsedRealtime() + 10_000
        var previous: Map<String, ByteArray>? = null
        try {
            while (SystemClock.elapsedRealtime() < deadline) {
                observation.increment("captureAttempts")
                val current = try {
                    capturePreferences(directory, observation)
                } catch (_: ReselectPreferenceCaptureUnstable) {
                    observation.increment("unstableCaptures")
                    null
                }
                if (current != null && previous != null && previous.keys == current.keys &&
                    previous.all { (name, bytes) -> bytes.contentEquals(current.getValue(name)) } &&
                    SystemClock.elapsedRealtime() < deadline
                ) {
                    wipePreferences(previous)
                    previous = null
                    observation.put("acceptedConsecutiveCaptures", 2).put("acceptedEntries", current.size)
                    return current
                }
                if (current != null && previous != null) observation.increment("stabilityMismatches")
                previous?.let(::wipePreferences)
                previous = current
                val remaining = deadline - SystemClock.elapsedRealtime()
                if (remaining > 0) Thread.sleep(minOf(100L, remaining))
            }
            error("RESELECT_PREFERENCE_STABILITY_TIMEOUT")
        } finally {
            previous?.let(::wipePreferences)
        }
    }

    private fun capturePreferences(directory: File, observation: JSONObject): Map<String, ByteArray> {
        val captured = linkedMapOf<String, ByteArray>()
        var transferred = false
        try {
            val files = preferenceFiles(directory)
            var total = 0L
            for (file in files) {
                val before = preferenceStat(file, directory, observation)
                check(before.st_size in 0L..(4L * 1024 * 1024)) { "RESELECT_PREFERENCE_FILE_BYTES_BOUND" }
                total += before.st_size
                check(total <= 32L * 1024 * 1024) { "RESELECT_PREFERENCE_TOTAL_BYTES_BOUND" }
                val bytes = ByteArray(before.st_size.toInt())
                captured[file.name] = bytes
                observation.increment("readAttempts")
                try {
                    FileInputStream(file).use { input ->
                        var offset = 0
                        while (offset < bytes.size) {
                            val read = input.read(bytes, offset, bytes.size - offset)
                            if (read <= 0) throw ReselectPreferenceCaptureUnstable()
                            offset += read
                        }
                        if (input.read() != -1) throw ReselectPreferenceCaptureUnstable()
                    }
                } catch (_: FileNotFoundException) {
                    preferenceStat(file, directory, observation)
                    throw ReselectPreferenceCaptureUnstable()
                } catch (_: IOException) {
                    error("RESELECT_PREFERENCE_READ_REQUIRED")
                }
                val after = preferenceStat(file, directory, observation)
                if (before.st_dev != after.st_dev || before.st_ino != after.st_ino || before.st_mode != after.st_mode ||
                    before.st_size != after.st_size || before.st_mtime != after.st_mtime ||
                    before.st_ctime != after.st_ctime
                ) {
                    throw ReselectPreferenceCaptureUnstable()
                }
            }
            if (files.map { it.name } !=
                preferenceFiles(directory).map { it.name }
            ) {
                throw ReselectPreferenceCaptureUnstable()
            }
            transferred = true
            return captured
        } finally {
            if (!transferred) wipePreferences(captured)
        }
    }

    private fun preferenceFiles(directory: File): List<File> {
        check(directory.canonicalFile == directory.absoluteFile && directory.isDirectory) {
            "RESELECT_TARGET_PREFERENCE_DIRECTORY_REQUIRED"
        }
        val files = checkNotNull(directory.listFiles()) { "RESELECT_PREFERENCE_LISTING_REQUIRED" }
        check(files.size <= 256) { "RESELECT_PREFERENCE_FILE_COUNT_BOUND" }
        return files.sortedBy { it.name }
    }

    private fun preferenceStat(file: File, directory: File, observation: JSONObject): StructStat {
        val stat = try {
            Os.lstat(file.path)
        } catch (failure: ErrnoException) {
            if (failure.errno == OsConstants.ENOENT) {
                observation.increment("missingEntries")
                throw ReselectPreferenceCaptureUnstable()
            }
            error("RESELECT_PREFERENCE_STAT_REQUIRED")
        }
        observation.increment("existingEntries")
        if (OsConstants.S_ISDIR(stat.st_mode)) observation.increment("directoryEntries")
        if (OsConstants.S_ISREG(stat.st_mode)) observation.increment("regularFileEntries")
        val readable = file.canRead()
        if (readable) observation.increment("readableEntries")
        val samePath = file.canonicalFile == file.absoluteFile
        val sameParent = file.canonicalFile.parentFile == directory
        observation.put("canonicalEqualsAbsolute", observation.getBoolean("canonicalEqualsAbsolute") && samePath)
            .put(
                "canonicalParentEqualsOwnedRoot",
                observation.getBoolean("canonicalParentEqualsOwnedRoot") && sameParent,
            )
        check(OsConstants.S_ISREG(stat.st_mode) && samePath && sameParent) {
            "RESELECT_PREFERENCE_LEAF_BOUNDARY_REQUIRED"
        }
        if (!readable) {
            try {
                Os.lstat(file.path)
            } catch (failure: ErrnoException) {
                if (failure.errno == OsConstants.ENOENT) {
                    observation.increment("missingEntries")
                    throw ReselectPreferenceCaptureUnstable()
                }
                error("RESELECT_PREFERENCE_STAT_REQUIRED")
            }
            error("RESELECT_PREFERENCE_READ_PERMISSION_REQUIRED")
        }
        return stat
    }

    private fun JSONObject.increment(key: String) {
        put(key, getInt(key) + 1)
    }

    private fun wipePreferences(values: Map<String, ByteArray>) = values.values.forEach { it.fill(0) }

    private fun <T> proxy(type: Class<T>, query: (String, Array<out Any?>) -> Any?): T {
        @Suppress("UNCHECKED_CAST")
        return Proxy.newProxyInstance(type.classLoader, arrayOf(type)) { instance, method, arguments ->
            when (method.name) {
                "toString" -> "OwnedReselectRepository"
                "hashCode" -> System.identityHashCode(instance)
                "equals" -> instance === arguments?.firstOrNull()
                else -> query(method.name, arguments.orEmpty())
            }
        } as T
    }
}

private class ReselectPreferenceCaptureUnstable : RuntimeException()

private class ReselectSources(private val source: StubSource) : SourceManager {
    override val isInitialized: StateFlow<Boolean> = MutableStateFlow(true)
    override val sources: Flow<List<Source>> = flowOf(listOf(source))
    override fun get(sourceKey: Long): Source? = source.takeIf { it.id == sourceKey }
    override fun getOrStub(sourceKey: Long): Source = checkNotNull(get(sourceKey)) { "RESELECT_UNOWNED_SOURCE" }
    override fun getAll(): List<Source> = listOf(source)
    override fun getOnlineSources(): List<HttpSource> = emptyList()
    override fun getStubSources(): List<StubSource> = listOf(source)
}

private class ReselectEngine : TranslationEngine {
    val calls = AtomicInteger()
    val closes = AtomicInteger()
    override suspend fun translatePage(page: android.graphics.Bitmap): PageResult {
        calls.incrementAndGet()
        error("RESELECT_INFERENCE_IS_FORBIDDEN")
    }
    override fun warmUp() {
        calls.incrementAndGet()
        error("RESELECT_NATIVE_WARMUP_IS_FORBIDDEN")
    }
    override fun close() {
        check(closes.incrementAndGet() == 1) { "RESELECT_ENGINE_CLOSED_TWICE" }
    }
}

private class ReselectFactoryLease(private val type: Type, instance: Any) : Closeable {
    private val registrar = Injekt.registrar

    @Suppress("UNCHECKED_CAST")
    private val factories = registrar.javaClass.getDeclaredField("factories").apply { isAccessible = true }
        .get(registrar) as ConcurrentHashMap<Type, () -> Any>
    private val original = checkNotNull(factories[type])
    private val replacement: () -> Any = { instance }
    var restored = false
        private set
    init {
        check(registrar.javaClass.name == "dev.mihon.injekt.PatchedDefaultRegister")
        check(factories.replace(type, original, replacement))
    }
    override fun close() {
        check(factories.replace(type, replacement, original)) { "RESELECT_DEPENDENCY_LEASE_OWNER_CHANGED" }
        restored = true
    }
}

private class ReselectStorageLease(private val replacement: StoragePreferences) : Closeable {
    private val previous = TranslationEngineConfig.storagePreferencesOverride
    var restored = false
        private set

    init {
        TranslationEngineConfig.storagePreferencesOverride = replacement
    }

    override fun close() {
        check(TranslationEngineConfig.storagePreferences === replacement) { "RESELECT_CACHED_CONFIG_OWNER_CHANGED" }
        TranslationEngineConfig.storagePreferencesOverride = previous
        restored = true
    }
}

private class ReselectPrewarmLease {
    private val controller: Any
    private val finished: Boolean
    private val everForeground: Boolean
    private val pending: Job?
    var restored = false
        private set
    init {
        var selected: Any? = null
        onMain {
            check(!ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            selected = reselectField(StartupEnginePrewarm, "controller")
        }
        controller = checkNotNull(selected)
        finished = reselectField(controller, "finished") as Boolean
        everForeground = reselectField(controller, "everForeground") as Boolean
        pending = reselectNullableField(controller, "pending") as Job?
        check(pending?.isActive != true)
        onMain { reselectSet(controller, "finished", true) }
    }
    fun restore() {
        onMain {
            check(!ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            check(reselectField(StartupEnginePrewarm, "controller") === controller)
            check(reselectField(controller, "finished") == true)
            check((reselectNullableField(controller, "pending") as Job?)?.isActive != true)
            reselectSet(controller, "pending", pending)
            reselectSet(controller, "everForeground", everForeground)
            reselectSet(controller, "finished", finished)
            check(reselectField(controller, "finished") == finished)
            restored = true
        }
    }
    private fun onMain(action: () -> Unit) {
        var failure: Throwable? = null
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            try {
                action()
            } catch (error: Throwable) {
                failure = error
            }
        }
        failure?.let { throw it }
    }
}

private fun reselectField(owner: Any, name: String): Any = checkNotNull(reselectNullableField(owner, name))
private fun reselectNullableField(owner: Any, name: String): Any? = owner.javaClass.getDeclaredField(name)
    .apply { isAccessible = true }.get(owner)
private fun reselectSet(owner: Any, name: String, value: Any?) = owner.javaClass.getDeclaredField(name)
    .apply { isAccessible = true }.set(owner, value)
