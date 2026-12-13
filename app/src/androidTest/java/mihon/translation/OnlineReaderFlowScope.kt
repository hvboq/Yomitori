package mihon.translation

import android.app.Application
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.os.Bundle
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ProcessLifecycleOwner
import androidx.lifecycle.viewModelScope
import androidx.preference.PreferenceManager
import androidx.test.core.app.ActivityScenario
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkInfo
import androidx.work.WorkManager
import app.cash.sqldelight.async.coroutines.await
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.db.SqlDriver
import eu.kanade.domain.base.BasePreferences
import eu.kanade.domain.ui.UiPreferences
import eu.kanade.tachiyomi.core.security.SecurityPreferences
import eu.kanade.tachiyomi.crash.TraceLog
import eu.kanade.tachiyomi.data.cache.ChapterCache
import eu.kanade.tachiyomi.data.download.DownloadCache
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.download.DownloadProvider
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.data.translation.MangaTranslationGlossaryStore
import eu.kanade.tachiyomi.data.translation.SecretCipher
import eu.kanade.tachiyomi.data.translation.StartupEnginePrewarm
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationCache
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationStatsStore
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.online.HttpSource
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.EngineTrace
import li.joye.yakuyomi.engine.LlmTranslator
import li.joye.yakuyomi.engine.Pipeline
import mihon.testprovider.SafAliasDocumentsProvider
import mihon.testprovider.SafAliasDocumentsProvider.ReadFaultMode
import okhttp3.ConnectionPool
import okhttp3.Dispatcher
import org.json.JSONArray
import org.json.JSONObject
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.core.common.preference.Preference
import tachiyomi.core.common.preference.PreferenceStore
import tachiyomi.core.common.preference.StringCrypto
import tachiyomi.core.common.storage.FolderProvider
import tachiyomi.data.Database
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.library.service.LibraryPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.source.local.LocalSource
import tachiyomi.source.local.image.LocalCoverManager
import tachiyomi.source.local.io.LocalSourceFileSystem
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.fullType
import uy.kohesive.injekt.api.get
import java.io.Closeable
import java.io.DataInputStream
import java.io.File
import java.io.IOException
import java.lang.reflect.Type
import java.nio.file.AccessDeniedException
import java.nio.file.Files
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** Isolated dependencies for the real reader test; never changes the user's preference stores. */
internal class OnlineReaderFlowScope(
    private val target: Context,
    private val readerModelFolders: Boolean = false,
    private val twoManga: Boolean = false,
    private val localFixture: Boolean = false,
) {
    val uuid: UUID = UUID.randomUUID()
    val prefix = "online-reader-flow-$uuid"
    private val rootOwner = lazy { File(target.cacheDir.canonicalFile, prefix).apply { check(mkdir()) } }
    val root: File by rootOwner
    private val privateCache by lazy { File(root, "cache").apply { check(mkdir()) } }
    private val privateFiles by lazy { File(root, "files").apply { check(mkdir()) } }
    val output: File by lazy { File(root, "evidence").apply { check(mkdir()) } }
    val storageRoot: File by lazy { File(root, "storage").apply { check(mkdir()) } }
    private val preferenceNames = ConcurrentHashMap.newKeySet<String>()
    private val context = object : ContextWrapper(target) {
        override fun getCacheDir() = privateCache
        override fun getFilesDir() = privateFiles
        override fun getSharedPreferences(name: String, mode: Int): SharedPreferences {
            val ownedName = "$prefix-$name"
            preferenceNames += ownedName
            return target.getSharedPreferences(ownedName, mode)
        }
    }

    // Engine/manager model checks see existing models unless readerModelFolders isolates privateFiles + SAF.
    private val modelContext = if (readerModelFolders) {
        context
    } else {
        object : ContextWrapper(context) {
            override fun getFilesDir() = target.filesDir
        }
    }
    private val privateSettings by lazy { context.getSharedPreferences("settings", Context.MODE_PRIVATE) }
    private val storeOwner = lazy { SecretSnapshotStore(AndroidPreferenceStore(context, privateSettings)) }
    private val store by storeOwner
    val basePreferences by lazy { BasePreferences(context, store) }
    val preferences by lazy { TranslationPreferences(store, SecretCipher) }
    val readerPreferences by lazy { ReaderPreferences(store) }
    val downloadPreferences by lazy { DownloadPreferences(store) }
    private val libraryPreferences by lazy { LibraryPreferences(store) }
    private val storagePreferences by lazy {
        StoragePreferences(
            object : FolderProvider {
                override fun directory() = storageRoot
                override fun path() = Uri.fromFile(storageRoot).toString()
            },
            store,
        )
    }
    val glossaryStore by lazy { MangaTranslationGlossaryStore(context.filesDir, Injekt.get<Database>()) }
    private val leases = mutableListOf<OnlineReaderFlowFactoryLease>()
    private val owners = mutableListOf<Any>()
    private val scenarios = mutableListOf<ActivityScenario<ReaderActivity>>()
    private val viewModelJobs = mutableListOf<Job>()
    private val modelSessions = mutableListOf<SafAliasDocumentsProvider.Session>()
    private var modelTrees: Pair<Uri, Uri>? = null
    private var previousStorageOverride: StoragePreferences? = null
    private var modelStorage: StoragePreferences? = null
    private var originalApp: Application? = null
    private var beforeGrants: Map<Uri, Triple<Boolean, Boolean, Long>>? = null
    private var prewarm: OnlineReaderFlowPrewarmLease? = null
    private var prepared = false
    private var configuredKeys: Set<String> = emptySet()
    private var server: OnlineReaderFixtureServer? = null
    private var registrationManager: SourceManager? = null
    private var registeredSource: Source? = null
    private var registration: OnlineReaderSourceRegistration? = null
    private var originalPreferences: Map<String, *>? = null
    private var originalStoragePreferences: StoragePreferences? = null
    private var beforeWork: Map<String, Map<UUID, WorkInfo.State>>? = null
    private var workWitness: JSONObject? = null
    private var beforeNotifications: Set<Pair<String?, Int>>? = null
    private var beforeMangas: List<tachiyomi.data.Mangas>? = null
    private val ownedMangas = mutableListOf<Manga>()
    private val ownedChapters = mutableListOf<Chapter>()
    private var chapterCache: ChapterCache? = null
    lateinit var sources: SourceManager
        private set
    lateinit var engine: TranslationEngineService
        private set
    lateinit var stats: TranslationStatsStore
        private set
    lateinit var provider: DownloadProvider
        private set
    lateinit var cache: TranslationCache
        private set
    lateinit var downloads: DownloadManager
        private set
    lateinit var translations: eu.kanade.tachiyomi.data.translation.TranslationManager
        private set

    suspend fun prepare(
        diagnosticCapture: TranslationEngineService.DiagnosticCapture? = null,
        onEngineCreated: ((li.joye.yakuyomi.engine.TranslationEngine) -> Unit)? = null,
    ) {
        check(diagnosticCapture == null || onEngineCreated == null) { "ONE_EXPLICIT_DIAGNOSTIC_MODE_REQUIRED" }
        check(target.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        prewarm = OnlineReaderFlowPrewarmLease.acquire(target)
        preferences.translationMasterEnabled.set(false)
        preferences.translationEnabled.set(false)
        preferences.liveTranslate.set(false)
        preferences.nightReadEnabled.set(false)
        lease(fullType<TranslationPreferences>().type, preferences)
        val capture = diagnosticCapture ?: onEngineCreated?.let {
            TranslationEngineService.DiagnosticCapture.transportOnly(it)
        }
        lease(fullType<MangaTranslationGlossaryStore>().type, glossaryStore)
        engine = TranslationEngineService(modelContext, glossaryStore, capture)
        lease(fullType<TranslationEngineService>().type, engine)
        val original = PreferenceManager.getDefaultSharedPreferences(target).all.toMap()
        originalPreferences = original
        // No SourceManager, WorkManager, model resolution or other shared manager wait precedes the guard.
        check(!TraceLog.isEnabled && EngineTrace.sink == null) { "PROCESS_TRACE_MUST_ALREADY_BE_DISABLED" }
        // This object caches its first StoragePreferences forever; initialize only under the real binding.
        val originalStorage = Injekt.get<StoragePreferences>()
        originalStoragePreferences = originalStorage
        TranslationEngineConfig.downloadedDir(target)
        check(TranslationEngineConfig.storagePreferences === originalStorage)
        requireVerifiedLocalModels()
        requireCredentialSnapshotContract()
        val typedPreferences = listOf(
            basePreferences,
            preferences,
            readerPreferences,
            downloadPreferences,
            libraryPreferences,
        )
        val keys = typedPreferences.flatMap { instance ->
            instance.javaClass.declaredFields.mapNotNull { field ->
                if (!Preference::class.java.isAssignableFrom(field.type)) return@mapNotNull null
                (field.apply { isAccessible = true }.get(instance) as Preference<*>).key()
            }
        }.toSet()
        configuredKeys = keys
        check(original["translation_diagnostic_log"] != true)
        store.capture(original)
        check(
            store.getAll().filterKeys { it.startsWith("translation_api_key") } ==
                original.filterKeys { it.startsWith("translation_api_key") },
        )
        val edit = privateSettings.edit()
        for ((key, value) in original) {
            if (key !in keys || key.startsWith("translation_api_key")) continue
            when (value) {
                is String -> edit.putString(key, value)
                is Boolean -> edit.putBoolean(key, value)
                is Int -> edit.putInt(key, value)
                is Long -> edit.putLong(key, value)
                is Float -> edit.putFloat(key, value)
                is Set<*> -> {
                    check(value.all { it is String })
                    @Suppress("UNCHECKED_CAST")
                    edit.putStringSet(key, (value as Set<String>).toSet())
                }
                else -> error("UNSUPPORTED_PRIVATE_PREFERENCE_TYPE")
            }
        }
        check(edit.commit())
        // Keep the private engine disabled until its complete private dependency graph exists.
        preferences.translationMasterEnabled.set(false)
        preferences.translationEnabled.set(false)
        preferences.liveTranslate.set(false)
        preferences.nightReadEnabled.set(false)
        // Real engine snapshots must retain the current profile and its RAM-only encrypted credentials.
        val profile = preferences.snapshot()
        check(
            profile.provider.get() == preferences.provider.get() && profile.apiBase.get() == preferences.apiBase.get(),
        )
        check(profile.model.get() == preferences.model.get() && profile.activeApiKey() == preferences.activeApiKey())
        sources = Injekt.get()
        withTimeout(20_000) { sources.isInitialized.first { it } }
        val work = WorkManager.getInstance(target)
        beforeWork = workNames.associateWith { name ->
            work.getWorkInfosForUniqueWork(name).get(5, TimeUnit.SECONDS).also { rows ->
                check(rows.all { it.state.isFinished }) { "EXISTING_READER_WORK_MUST_BE_IDLE" }
            }.associate { it.id to it.state }
        }
        check(ownNotificationIds().isEmpty()) { "EXISTING_READER_NOTIFICATIONS_MUST_BE_ABSENT" }
        beforeNotifications = notificationKeys()
        lease(fullType<BasePreferences>().type, basePreferences)
        lease(fullType<UiPreferences>().type, UiPreferences(store))
        lease(fullType<SecurityPreferences>().type, SecurityPreferences(store))
        lease(fullType<ReaderPreferences>().type, readerPreferences)
        lease(fullType<DownloadPreferences>().type, downloadPreferences)
        lease(fullType<LibraryPreferences>().type, libraryPreferences)
        storagePreferences.baseStorageDirectory.set(Uri.fromFile(storageRoot).toString())
        check(
            withTimeout(2_000) { storagePreferences.baseStorageDirectory.changes().first() } ==
                Uri.fromFile(storageRoot).toString(),
        )
        lease(fullType<StoragePreferences>().type, storagePreferences)
        val storage = StorageManager(context, storagePreferences).also(owners::add)
        lease(fullType<StorageManager>().type, storage)
        if (localFixture) {
            val fs = LocalSourceFileSystem(storage)
            val local = LocalSource(context, fs, LocalCoverManager(context, fs))
            val original = sources
            registrationManager = original
            sources = object : SourceManager by original {
                override fun get(sourceKey: Long) = if (sourceKey == local.id) local else original.get(sourceKey)
                override fun getOrStub(sourceKey: Long) = if (sourceKey ==
                    local.id
                ) {
                    local
                } else {
                    original.getOrStub(sourceKey)
                }
            }
            lease(fullType<SourceManager>().type, sources)
            beforeMangas = Injekt.get<Database>().mangasQueries.getAllManga().awaitAsList()
        }
        provider = DownloadProvider(context, storage, libraryPreferences)
        lease(fullType<DownloadProvider>().type, provider)
        val downloaded = DownloadCache(context, provider, sources, Injekt.get(), storage).also(owners::add)
        lease(fullType<DownloadCache>().type, downloaded)
        chapterCache = ChapterCache(context, Injekt.get()).also { lease(fullType<ChapterCache>().type, it) }
        stats = TranslationStatsStore(context).also { lease(fullType<TranslationStatsStore>().type, it) }
        cache = TranslationCache(context, provider, sources, preferences).also(owners::add)
        lease(fullType<TranslationCache>().type, cache)
        if (readerModelFolders) prepareReaderModelFolders(originalStorage)
        // Its PageTranslator also checks model paths; all non-model stores/cache remain private.
        check(TranslationEngineConfig.modelsResolvable(modelContext))
        check(TranslationEngineConfig.storagePreferences === (modelStorage ?: originalStorage))
        translations = eu.kanade.tachiyomi.data.translation.TranslationManager(modelContext).also(owners::add)
        check(readerField(readerField(translations, "pageTranslator"), "context") === modelContext)
        lease(fullType<eu.kanade.tachiyomi.data.translation.TranslationManager>().type, translations)
        downloads =
            DownloadManager(
                context,
                provider,
                downloaded,
                sourceManager = sources,
                downloadPreferences = downloadPreferences,
            )
        owners += readerField(downloads, "downloader")
        lease(fullType<DownloadManager>().type, downloads)
        check(translations.queueState.value.isEmpty() && downloads.queueState.value.isEmpty() && !downloads.isRunning)
        check(!engine.warm.value && !engine.loading.value && readerNullableField(engine, "engine") == null)
        check(stats.allDays().isEmpty())
        prepared = true
    }

    suspend fun reopenPausedQueue(manga: Manga, chapter: Chapter) {
        check(prepared && !preferences.translationMasterEnabled.get() && !downloads.isRunning)
        check(manga in ownedMangas && chapter in ownedChapters && chapter.mangaId == manga.id)
        check(translations.queueState.value.single().chapter.id == chapter.id)
        val persisted = eu.kanade.tachiyomi.data.translation.TranslationStore(context)
        persisted.flushPendingWrites()
        check(persisted.restorePaused() && persisted.restore().single().chapter.id == chapter.id)
        withTimeout(30_000) { readerJob(translations).cancelAndJoin() }
        translations = eu.kanade.tachiyomi.data.translation.TranslationManager(modelContext).also(owners::add)
        lease(fullType<eu.kanade.tachiyomi.data.translation.TranslationManager>().type, translations)
        translations.ensureRestored()
        val recovered = translations.queueState.value.single()
        check(recovered.manga.id == manga.id && recovered.chapter.id == chapter.id)
    }

    suspend fun openServer(originals: List<ByteArray>, stablePageIdentity: Boolean = false): OnlineReaderFixtureServer {
        check(prepared && server == null)
        val result = OnlineReaderFixtureServer(originals, stablePageIdentity)
        server = result
        registerSource(result.source)
        return result
    }

    /** Own one collision-free source; its gallery identity never enters the neutral database rows. */
    suspend fun registerSource(source: Source) {
        check(prepared && registeredSource == null && registration == null)
        registeredSource = source
        val database = Injekt.get<Database>()
        val all = database.mangasQueries.getAllManga().awaitAsList()
        check(all.size <= 10_000 && all.none { it.source == source.id }) { "FIXTURE_SOURCE_DATABASE_COLLISION" }
        beforeMangas = all
        registration = OnlineReaderSourceRegistration(registrationManager ?: sources, source)
    }

    fun recordManga(manga: Manga) {
        val suffix = if (ownedMangas.isEmpty()) "" else "-b"
        check(ownedMangas.size < if (twoManga) 2 else 1)
        check(!manga.favorite && manga.title == "Online reader synthetic $uuid$suffix")
        if (localFixture && manga.source == LocalSource.ID) {
            check(manga.url == manga.title)
        } else {
            check(manga.source == checkNotNull(registeredSource).id && manga.url == "/fixture/$uuid$suffix")
        }
        ownedMangas += manga
        writeOwnership(manga, null)
    }

    fun recordOwned(manga: Manga, chapter: Chapter) {
        check(manga in ownedMangas && chapter !in ownedChapters && chapter.mangaId == manga.id)
        if (!localFixture) check(ownedChapters.none { it.mangaId == manga.id })
        ownedChapters += chapter
        writeOwnership(manga, chapter)
    }

    private fun writeOwnership(manga: Manga, chapter: Chapter?) {
        val record = JSONObject().put("uuid", uuid.toString()).put("mangaId", manga.id)
        if (chapter != null) record.put("chapterId", chapter.id)
        val filename = if (manga == ownedMangas.first()) "owned.json" else "owned-b.json"
        File(root, filename).writeText(record.toString())
    }

    fun <T> set(preference: Preference<T>, value: T) {
        check(preference.key() in configuredKeys && !preference.key().startsWith("translation_api_key"))
        preference.set(value)
    }

    fun saveReport(report: JSONObject) {
        if (rootOwner.isInitialized()) File(output, "result.json").writeText(report.toString(2))
    }

    fun launchReader(intent: Intent): ActivityScenario<ReaderActivity> =
        ActivityScenario.launch<ReaderActivity>(intent).also { scenario ->
            scenarios += scenario
            scenario.onActivity { viewModelJobs += checkNotNull(it.viewModel.viewModelScope.coroutineContext[Job]) }
        }

    fun selectEmptyReaderModelFolder(empty: Boolean) {
        check(readerModelFolders && prepared)
        val (populated, emptyTree) = checkNotNull(modelTrees)
        checkNotNull(modelStorage).baseStorageDirectory.set((if (empty) emptyTree else populated).toString())
        verifyReaderModelLookup(empty)
    }

    fun removeOptionalReaderOcr() {
        check(readerModelFolders && prepared)
        check(checkNotNull(modelStorage).baseStorageDirectory.get() == checkNotNull(modelTrees).second.toString())
        val installed = File(TranslationEngineConfig.downloadedDir(target).canonicalFile, OPTIONAL_OCR)
        val modelsDir = modelSessions[0].checked(File(modelSessions[0].directory, "models"))
        val owned = modelSessions[0].checked(File(modelsDir, OPTIONAL_OCR))
        check(owned.canonicalFile != installed.canonicalFile)
        verifyModelFile(installed, OPTIONAL_OCR)
        verifyModelFile(owned, OPTIONAL_OCR)
        check(owned.delete() && !owned.exists())
        check(modelsDir.listFiles().orEmpty().map { it.name }.toSet() == baseOcrModels)
        verifyModelFile(installed, OPTIONAL_OCR)
    }

    suspend fun withReaderModelFailure(
        mode: ReadFaultMode?,
        readOnlyCache: Boolean,
        block: suspend (SafAliasDocumentsProvider.Session) -> Unit,
    ) {
        check(readerModelFolders && prepared)
        val session = modelSessions.first()
        check(checkNotNull(modelStorage).baseStorageDirectory.get() == checkNotNull(modelTrees).first.toString())
        val source = session.checked(File(session.directory, "models/$BASE_OCR"))
        verifyModelFile(source, BASE_OCR)
        check(session.readOpenFailures.get() == 0)
        if (readOnlyCache) {
            check(mode == null)
            val filesRoot = modelContext.filesDir.canonicalFile
            check(filesRoot == privateFiles.canonicalFile && filesRoot != target.filesDir.canonicalFile)
            val cache = TranslationEngineConfig.safCacheDir(modelContext).apply {
                if (!exists()) check(mkdir())
            }.canonicalFile
            check(cache.parentFile == filesRoot && cache != target.filesDir.canonicalFile)
            val mixed = session.checked(File(source.parentFile, OPTIONAL_OCR))
            verifyModelFile(mixed, OPTIONAL_OCR)
            val uri = DocumentsContract.buildDocumentUriUsingTree(
                checkNotNull(modelTrees).first,
                session.documentId(mixed),
            )
            val bytes = ByteArray(localModels.getValue(OPTIONAL_OCR).first.toInt())
            DataInputStream(checkNotNull(modelContext.contentResolver.openInputStream(uri))).use { input ->
                input.readFully(bytes)
                check(input.read() == -1 && bytes.contentEquals(mixed.readBytes()))
            }
            // The cache has a complete base pair; only the optional graph still needs a private copy.
            for (name in baseOcrModels) {
                val previous = session.checked(File(source.parentFile, name))
                previous.copyTo(File(cache, name))
            }
            verifyReaderOcrCache(withMixed = false)
            val permissions = Os.stat(cache.path).st_mode and 0xfff
            val writeBits = OsConstants.S_IWUSR or OsConstants.S_IWGRP or OsConstants.S_IWOTH
            try {
                Os.chmod(cache.path, permissions and writeBits.inv())
                val probe = try {
                    Files.createTempFile(cache.toPath(), ".write-probe-", ".tmp")
                } catch (_: AccessDeniedException) {
                    null
                }
                if (probe != null) {
                    Files.delete(probe)
                    error("Expected private cache creation to be denied")
                }
                block(session)
            } finally {
                Os.chmod(cache.path, permissions)
                check(Os.stat(cache.path).st_mode and 0xfff == permissions)
            }
            return
        }
        checkNotNull(mode)
        if (mode != ReadFaultMode.OPEN) {
            checkNotNull(TranslationEngineConfig.resolveModelSet(modelContext))
            verifyReaderOcrCache()
            val uri = DocumentsContract.buildDocumentUriUsingTree(
                checkNotNull(modelTrees).first,
                session.documentId(source),
            )
            // Qualify the actual ContentResolver read before using the same fault in the reader.
            session.failNextRead(source, mode).use {
                DataInputStream(checkNotNull(modelContext.contentResolver.openInputStream(uri))).use { input ->
                    val prefix = ByteArray(257)
                    input.readFully(prefix)
                    val expected = ByteArray(prefix.size)
                    DataInputStream(source.inputStream()).use { local -> local.readFully(expected) }
                    check(prefix.contentEquals(expected))
                    val end = try {
                        input.read(prefix)
                    } catch (_: IOException) {
                        check(mode == ReadFaultMode.STREAM_ERROR)
                        null
                    }
                    check(end == if (mode == ReadFaultMode.SHORT_STREAM) -1 else null)
                }
            }
            check(session.shortReadBytes.getAndSet(0) == 257)
        }
        session.failNextRead(source, mode).use { block(session) }
    }

    fun verifyReaderOcrCache(withMixed: Boolean = true) {
        val cache = TranslationEngineConfig.safCacheDir(modelContext).canonicalFile
        for (name in if (withMixed) allOcr else baseOcrModels) verifyModelFile(File(cache, name), name)
        if (!withMixed) check(!File(cache, OPTIONAL_OCR).exists())
        check(checkNotNull(cache.list()).none { it.startsWith(".saf-model-cache-") })
    }

    suspend fun closeVerified(failure: Throwable?): JSONObject {
        val receipt = close()
        check(receipt.getBoolean("passed"))
        if (receipt.optBoolean("noResourcesAcquired")) {
            check(failure != null) { "Expected a prepared reader fixture" }
        } else {
            check(receipt.getBoolean("privateGraphQuiescent") && receipt.getBoolean("privateNativeEngineClosed"))
            check(receipt.getBoolean("ownedRowsAndPrivateFilesRemoved") && receipt.getBoolean("ownedWorkFinished"))
            check(receipt.getBoolean("originalPreferenceValuesUnchanged"))
        }
        return receipt
    }

    suspend fun close(): JSONObject {
        if (prewarm == null && !rootOwner.isInitialized() && leases.isEmpty() &&
            owners.isEmpty() && scenarios.isEmpty() && !::engine.isInitialized && preferenceNames.isEmpty() &&
            modelStorage == null && modelSessions.isEmpty()
        ) {
            return JSONObject().put("passed", true).put("noResourcesAcquired", true)
        }
        var failed = false
        var cleanupStep = 0
        suspend fun attempt(name: String, block: suspend () -> Unit): Boolean = try {
            cleanupStep++
            block()
            true
        } catch (error: Throwable) {
            failed = true
            emitOnlineReaderFlow(
                "onlineReaderFlowCleanupStepFailure",
                JSONObject()
                    .put("step", cleanupStep).put("stepName", name)
                    .put("failureClass", error.javaClass.name).put("failure", onlineReaderFlowFailure(error)),
            )
            false
        }
        server?.releaseDownload()
        if (::translations.isInitialized) ownedChapters.forEach { translations.cancelPendingTranslation(it.id) }
        if (::downloads.isInitialized) downloads.downloaderStop()
        var quiescent = prewarm != null
        for (scenario in scenarios.asReversed()) {
            quiescent = attempt("reader_activity_close") {
                if (scenario.state != Lifecycle.State.DESTROYED) scenario.close()
            } && quiescent
        }
        for (job in viewModelJobs) {
            quiescent = attempt("reader_viewmodel_join") { withTimeout(30_000) { job.join() } } && quiescent
        }
        quiescent = attempt("process_lifecycle_background") { checkNotNull(prewarm).awaitBackground() } && quiescent
        for (owner in owners.asReversed()) {
            quiescent = attempt("owner_scope_${owner.javaClass.simpleName}") {
                withTimeout(30_000) { readerJob(owner).cancelAndJoin() }
            } && quiescent
        }
        quiescent = attempt("native_engine_client_quiescence") {
            withTimeout(30_000) { TranslationBusy.active.first { it == 0 } }
            if (::engine.isInitialized) {
                check((readerField(engine, "inFlight") as AtomicInteger).get() == 0)
                val pipeline = readerNullableField(engine, "engine") as? Pipeline
                val llm = pipeline?.let { readerNullableField(it, "ownedLlmTranslator") as? LlmTranslator }
                withTimeout(60_000) { engine.shutdown() }
                check(!engine.warm.value && !engine.loading.value && readerNullableField(engine, "engine") == null)
                if (pipeline != null) {
                    for (name in listOf("detector", "ocr", "inpainter")) {
                        val component = readerField(pipeline, name)
                        check(
                            component.javaClass.getDeclaredField("ncnnHandle").apply {
                                isAccessible = true
                            }.getLong(component) ==
                                0L,
                        )
                    }
                }
                if (llm != null) {
                    val dispatcher = readerField(llm, "ownedDispatcher") as Dispatcher
                    val pool = readerField(llm, "ownedConnectionPool") as ConnectionPool
                    withTimeout(10_000) {
                        while (dispatcher.queuedCallsCount() != 0 || dispatcher.runningCallsCount() != 0 ||
                            !dispatcher.executorService.isShutdown
                        ) {
                            delay(25)
                        }
                    }
                    check(pool.connectionCount() == 0)
                }
            }
        } && quiescent
        quiescent = attempt("fixture_http_server_close") { server?.close() } && quiescent
        quiescent = attempt("owned_source_client_close") { (registeredSource as? Closeable)?.close() } && quiescent
        quiescent = attempt("owned_work_finish") { finishOwnedWork() } && quiescent
        if (::engine.isInitialized) {
            quiescent =
                attempt("engine_scope_join") { withTimeout(10_000) { readerJob(engine).cancelAndJoin() } } && quiescent
        }
        if (!quiescent || failed) {
            emitOnlineReaderFlow(
                "onlineReaderFlowCleanup",
                JSONObject().put("passed", false)
                    .put("ownedGraphAndLedgerPreserved", true).put("needsAuditProcessStop", true),
            )
            error("ONLINE_READER_CALLBACK_QUIESCENCE_UNPROVEN")
        }
        // No writer/Activity/worker/engine can resolve a restored real dependency after this point.
        attempt("private_chapter_cache_close") {
            chapterCache?.let { (readerField(it, "diskCache") as Closeable).close() }
        }
        attempt("owned_database_rows_remove") { removeOwnedRows() }
        attempt("fixture_source_unregister") { registration?.close() }
        attempt("prewarm_restore") { prewarm?.restore() }
        attempt("config_storage_restore") {
            modelStorage?.let { owned ->
                check(TranslationEngineConfig.storagePreferences === owned)
                TranslationEngineConfig.storagePreferencesOverride = previousStorageOverride
                modelStorage = null
            }
        }
        for (lease in leases.asReversed()) attempt("dependency_factory_restore") { lease.close() }
        attempt("original_preferences_idle_trace_verify") {
            originalPreferences?.let { check(PreferenceManager.getDefaultSharedPreferences(target).all == it) }
            NativeDiagnosticIdleGuard.requireIdle(target)
            originalStoragePreferences?.let {
                check(TranslationEngineConfig.storagePreferences === it)
                check(Injekt.get<StoragePreferences>() === it)
            }
            originalApp?.let { app ->
                check(
                    Injekt.get<Application>() === app &&
                        TranslationEngineConfig.downloadedDir(app).canonicalFile ==
                        TranslationEngineConfig.downloadedDir(target).canonicalFile,
                )
            }
            beforeGrants?.let {
                check(persistedGrants() == it)
                requireVerifiedLocalModels()
                check(modelSessions.all { it.writeModes.isEmpty() && it.createRequests.isEmpty() })
            }
            check(!TraceLog.isEnabled && EngineTrace.sink == null)
        }
        attempt("notification_baseline_restore") {
            val notifications = target.getSystemService(NotificationManager::class.java)
            beforeNotifications?.let { before ->
                val current = notificationKeys()
                check(current.containsAll(before))
                (current - before).forEach { (tag, id) -> notifications.cancel(tag, id) }
                check(notificationKeys() == before)
            }
        }
        attempt("reader_model_sessions_close") {
            var sessionError: Throwable? = null
            while (modelSessions.isNotEmpty()) {
                val session = modelSessions.removeAt(modelSessions.lastIndex)
                runCatching { session.close().also { check(!session.directory.exists()) } }.exceptionOrNull()?.let {
                    sessionError = sessionError?.apply { addSuppressed(it) } ?: it
                }
            }
            modelTrees = null
            originalApp = null
            beforeGrants = null
            prepared = false
            sessionError?.let { throw it }
        }
        if (failed) error("ONLINE_READER_RESTORE_OR_ROWS_UNPROVEN")
        for (name in preferenceNames) {
            check(name.startsWith("$prefix-"))
            check(target.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit())
            check(target.deleteSharedPreferences(name))
        }
        if (storeOwner.isInitialized()) store.eraseSecrets()
        if (rootOwner.isInitialized()) {
            check(root.parentFile.canonicalFile == target.cacheDir.canonicalFile && root.name == prefix)
            val entries = root.walkTopDown().toList()
            check(entries.size <= 1_000 && entries.all { it.canonicalFile == it.absoluteFile })
            check(root.deleteRecursively() && !root.exists())
        }
        return JSONObject().put("passed", true).put("privateGraphQuiescent", true)
            .put("privateNativeEngineClosed", true)
            .put("originalPreferenceSnapshotCaptured", originalPreferences != null)
            .put("originalPreferenceValuesUnchanged", originalPreferences != null)
            .put("ownedRowsAndPrivateFilesRemoved", true).put("ownedWorkFinished", true)
            .put("work", workWitness)
            .put("originalRawPreferenceBytesRequireIndependentHostCheck", true)
    }

    /** Each required translation file resolves locally; optional night models remain untouched. */
    private fun requireVerifiedLocalModels() {
        val directory = TranslationEngineConfig.downloadedDir(target).canonicalFile
        check(directory.name == "models" && directory.parentFile == target.filesDir.canonicalFile)
        val files = checkNotNull(directory.listFiles()).toList()
        // Production picks the first matching .param. Refuse any unverified alternate for those roles.
        val roleParameters = files.filter { file ->
            val name = file.name.lowercase()
            name.endsWith(".param") && listOf("dbnet", "ocr_48px_ctc.ncnn", "aot").any(name::contains)
        }.map { it.name }.toSet()
        check(
            roleParameters == setOf(
                "dbnet_detect.ncnn.param",
                "ocr_48px_ctc.ncnn.param",
                "mit_aot_fixed512.ncnn.param",
            ),
        )
        for (name in localModels.keys) verifyModelFile(File(directory, name), name)
    }

    private fun verifyModelFile(file: File, name: String) {
        val (expectedSize, expectedSha) = localModels.getValue(name)
        check(file.isFile && file.canRead() && file.canonicalFile == file.absoluteFile)
        check(file.length() == expectedSize) { "VERIFIED_LOCAL_TRANSLATION_MODEL_SIZE_REQUIRED" }
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val size = input.read(buffer)
                if (size < 0) break
                digest.update(buffer, 0, size)
            }
        }
        check(digest.digest().joinToString("") { "%02x".format(it) } == expectedSha) {
            "VERIFIED_LOCAL_TRANSLATION_MODELS_REQUIRED"
        }
    }

    private suspend fun prepareReaderModelFolders(originalStorage: StoragePreferences) {
        beforeGrants = persistedGrants()
        val installedDir = TranslationEngineConfig.downloadedDir(target).canonicalFile
        check(privateFiles.canonicalFile != target.filesDir.canonicalFile)
        check(privateFiles.listFiles().orEmpty().isEmpty())
        // The fixture lives under cacheDir, whose setgid may be inherited. A real filesDir does
        // not give a new model cache that foreign group bit, which the app cannot restore.
        Os.chmod(privateFiles.path, OsConstants.S_IRWXU)
        check(Os.stat(privateFiles.path).st_mode and 0xfff == OsConstants.S_IRWXU)
        val ownedModels = TranslationEngineConfig.downloadedDir(modelContext).apply { check(mkdir()) }
        check(ownedModels.canonicalFile != installedDir && ownedModels.parentFile == privateFiles)
        copyPinned(installedDir, ownedModels, downloadedModels)
        val authority = target.packageManager.getProviderInfo(
            ComponentName(target, SafAliasDocumentsProvider::class.java),
            0,
        ).authority
        val populated = SafAliasDocumentsProvider.createSession(target).also(modelSessions::add)
        val empty = SafAliasDocumentsProvider.createSession(target).also(modelSessions::add)
        val dirs = setOf(populated.directory.canonicalFile, empty.directory.canonicalFile)
        check(dirs.size == 2 && root.canonicalFile !in dirs && target.filesDir.canonicalFile !in dirs)
        val populatedModels = populated.checked(File(populated.directory, "models")).apply { check(mkdir()) }
        copyPinned(installedDir, populatedModels, allOcr)
        check(empty.checked(File(empty.directory, "models")).apply { check(mkdir()) }.listFiles().orEmpty().isEmpty())
        val populatedTree = DocumentsContract.buildTreeDocumentUri(authority, "${populated.id}|root-a")
        val emptyTree = DocumentsContract.buildTreeDocumentUri(authority, "${empty.id}|root-a")
        val reserved = setOf(originalStorage.baseStorageDirectory.get(), Uri.fromFile(storageRoot).toString())
        check(populatedTree != emptyTree && populatedTree.toString() !in reserved && emptyTree.toString() !in reserved)
        modelTrees = populatedTree to emptyTree
        val prefs = context.getSharedPreferences("model-storage", Context.MODE_PRIVATE).also { check(it.all.isEmpty()) }
        val ownedStorage = StoragePreferences(
            object : FolderProvider {
                override fun directory() = populated.directory
                override fun path() = populatedTree.toString()
            },
            AndroidPreferenceStore(context, prefs),
        )
        check(ownedStorage !== originalStorage && ownedStorage !== storagePreferences)
        ownedStorage.baseStorageDirectory.set(populatedTree.toString())
        check(withTimeout(2_000) { ownedStorage.baseStorageDirectory.changes().first() } == populatedTree.toString())
        previousStorageOverride = TranslationEngineConfig.storagePreferencesOverride
        TranslationEngineConfig.storagePreferencesOverride = ownedStorage
        modelStorage = ownedStorage
        val realApp = Injekt.get<Application>().also { originalApp = it }
        val scopedApp = object : Application() {
            init {
                attachBaseContext(target)
            }
            override fun getFilesDir() = privateFiles
        }
        check(scopedApp !== realApp && scopedApp.filesDir.canonicalFile == privateFiles.canonicalFile)
        lease(fullType<Application>().type, scopedApp)
        check(Injekt.get<Application>() === scopedApp)
        verifyReaderModelLookup(empty = false)
    }

    private fun verifyReaderModelLookup(empty: Boolean) {
        val (populatedTree, emptyTree) = checkNotNull(modelTrees)
        val storage = checkNotNull(modelStorage)
        val session = modelSessions[if (empty) 1 else 0]
        val expectedTree = if (empty) emptyTree else populatedTree
        val expectedDir = session.checked(File(session.directory, "models"))
        val expectedUri = DocumentsContract.buildDocumentUriUsingTree(expectedTree, session.documentId(expectedDir))
        val ownedModelsDir = File(privateFiles, "models").canonicalFile
        check(TranslationEngineConfig.storagePreferences === storage)
        check(storagePreferences.baseStorageDirectory.get() == Uri.fromFile(storageRoot).toString())
        check(storage.baseStorageDirectory.get() == expectedTree.toString())
        for (ctx in listOf(modelContext, Injekt.get<Application>())) {
            check(TranslationEngineConfig.downloadedDir(ctx).canonicalFile == ownedModelsDir)
            check(checkNotNull(TranslationEngineConfig.modelsDir(ctx)).uri == expectedUri)
            check(TranslationEngineConfig.modelsResolvable(ctx) == !empty)
            check(!TranslationEngineConfig.modelsOutdated(ctx))
        }
        check(session.documentId(expectedDir) in session.reads)
    }

    private fun copyPinned(sourceDir: File, destDir: File, names: Set<String>) {
        for (name in names) {
            val dest = File(destDir, name)
            check(!dest.exists() && dest.parentFile == destDir)
            File(sourceDir, name).copyTo(dest)
            verifyModelFile(dest, name)
        }
        check(destDir.listFiles().orEmpty().map { it.name }.toSet() == names)
    }

    private fun persistedGrants(): Map<Uri, Triple<Boolean, Boolean, Long>> =
        target.contentResolver.persistedUriPermissions.associate {
            it.uri to Triple(it.isReadPermission, it.isWritePermission, it.persistedTime)
        }

    private suspend fun finishOwnedWork() {
        val before = beforeWork ?: return
        val work = WorkManager.getInstance(target)
        val originals = before.values.flatMap { it.entries }.associate { it.toPair() }
        check(originals.values.all { it.isFinished })
        var presentFinished = 0
        var missingFinished = 0
        for ((id, state) in originals) {
            val current = work.getWorkInfoById(id).get(5, TimeUnit.SECONDS)
            if (current == null) {
                missingFinished++ // REPLACE/pruning may remove terminal history; never claim equality.
            } else {
                check(current.state.isFinished && current.state == state)
                presentFinished++
            }
        }
        val owned = before.keys.flatMap { name -> work.getWorkInfosForUniqueWork(name).get(5, TimeUnit.SECONDS) }
            .distinctBy { it.id }.filter { it.id !in originals }
        val unfinished = owned.filter { !it.state.isFinished }
        unfinished.forEach { work.cancelWorkById(it.id).result.get(5, TimeUnit.SECONDS) }
        withTimeout(15_000) {
            while (before.keys.any { name ->
                    work.getWorkInfosForUniqueWork(name).get(5, TimeUnit.SECONDS).any {
                        it.id !in originals && !it.state.isFinished
                    }
                }
            ) {
                delay(50)
            }
        }
        for ((id, state) in originals) {
            work.getWorkInfoById(id).get(5, TimeUnit.SECONDS)?.let {
                check(it.state.isFinished && it.state == state)
            }
        }
        workWitness = JSONObject().put("originalRowsAllFinishedAtStart", true)
            .put("originalPresentFinishedUnchangedCount", presentFinished)
            .put("originalMissingFinishedCount", missingFinished)
            .put("missingFinishedCauseNotDetermined", missingFinished > 0)
            .put("workHistoryEqualityClaimed", false)
            .put("newWorkObservedCount", owned.size).put("newWorkCancelledCount", unfinished.size)
            .put("newObservedWorkAllFinished", true)
    }

    private suspend fun removeOwnedRows() {
        val original = beforeMangas ?: return
        val database = Injekt.get<Database>()
        val chapters = Injekt.get<ChapterRepository>()
        val driver = Injekt.get<SqlDriver>()
        database.transaction {
            val now = database.mangasQueries.getAllManga().awaitAsList()
            val ids = ownedMangas.map { it.id }.toSet()
            check(now.filterNot { it._id in ids } == original)
            for (manga in ownedMangas) {
                check(
                    now.single { it._id == manga.id }.let {
                        it.source == manga.source && it.url == manga.url &&
                            !it.favorite
                    },
                )
                val expected = ownedChapters.filter { it.mangaId == manga.id }.associate { it.id to it.url }
                val actual = chapters.getChapterByMangaId(manga.id).associate { it.id to it.url }
                check(actual == expected)
            }
            for (manga in ownedMangas) {
                check(
                    driver.execute(
                        null,
                        "DELETE FROM mangas WHERE _id = ? AND source = ? AND url = ? AND favorite = 0",
                        3,
                    ) {
                        bindLong(0, manga.id)
                        bindLong(1, manga.source)
                        bindString(2, manga.url)
                    }.await() == 1L,
                )
            }
        }
        driver.notifyListeners("mangas", "chapters", "history")
        check(database.mangasQueries.getAllManga().awaitAsList() == original) { "NONFIXTURE_MANGA_ROWS_CHANGED" }
    }

    private fun ownNotificationIds(): List<Int> = target.getSystemService(NotificationManager::class.java)
        .activeNotifications.map { it.id }.filter { it in notificationIds }

    private fun notificationKeys() = target.getSystemService(NotificationManager::class.java)
        .activeNotifications.map { it.tag to it.id }.toSet()

    private fun lease(type: Type, instance: Any) {
        leases += OnlineReaderFlowFactoryLease(type, instance)
    }

    private companion object {
        const val BASE_OCR = "ocr_48px_ctc.ncnn.param"
        const val OPTIONAL_OCR = "ocr_48px_ctc_mixed.ncnn.param"

        // Pinned translation entries from yakuyomi-engine/models.json; no model download or mutation.
        val localModels = mapOf(
            "dbnet_detect.ncnn.param" to
                Pair(13392L, "9e6db2f8c6b0662ab00eb2100b3373d3c984a235eaac0e61c0b2a484ee1ff7b5"),
            "dbnet_detect.ncnn.bin" to
                Pair(153010556L, "f57bdbede7764a534c56e88be0269602259a7fcd47e54e8b7d954fd0fcc55c3d"),
            BASE_OCR to
                Pair(18133L, "e701cfc5df9d3c55c9fd0a36725499d01d45c18e32946271fc26e580cd9901bd"),
            OPTIONAL_OCR to
                Pair(18438L, "32e298deca3acb8ba95897ca8cccbd028582ae42a697c3c05b4eaefe198309e3"),
            "ocr_48px_ctc.ncnn.bin" to
                Pair(83037664L, "3e0a809441f5284871d18a3d757a7ec098c4b9ee64bdfd7ac776a84aa057c7a9"),
            "mit_aot_fixed512.ncnn.param" to
                Pair(33810L, "f21ef860d21a6cdf60dfb1742c08d1c0d98837bceeb2ee3fe9c2dbbeee7d32b5"),
            "mit_aot_fixed512.ncnn.bin" to
                Pair(11366088L, "a52db45eafc1dd2aa4ce9a339c711917fa98fefb31ce4506d4c95e8b5e3560b6"),
        )
        val baseOcrModels = setOf(BASE_OCR, "ocr_48px_ctc.ncnn.bin")
        val allOcr = baseOcrModels + OPTIONAL_OCR
        val downloadedModels = localModels.keys - allOcr
        val workNames = listOf("Downloader", "Translator", "TranslatorHeartbeat")
        val notificationIds =
            setOf(
                Notifications.ID_DOWNLOAD_CHAPTER_PROGRESS,
                Notifications.ID_DOWNLOAD_CHAPTER_ERROR,
                Notifications.ID_TRANSLATION_PROGRESS,
            )
    }
}

/** Credential slots stay in RAM; all other declared preferences retain Android's reactive flows. */
private class SecretSnapshotStore(private val delegate: PreferenceStore) : PreferenceStore by delegate {
    private var raw: Map<String, *> = emptyMap<String, Any>()
    private val slots = mutableMapOf<String, MemoryString>()

    @Synchronized
    fun capture(values: Map<String, *>) {
        raw = values.filterKeys { it.startsWith("translation_api_key") }
        slots.forEach { (key, slot) -> slot.capture(raw[key] as? String) }
    }

    @Synchronized
    override fun getString(key: String, defaultValue: String): Preference<String> =
        if (key.startsWith("translation_api_key")) {
            slots.getOrPut(key) { MemoryString(key, defaultValue, raw[key] as? String) }
        } else {
            delegate.getString(key, defaultValue)
        }

    @Synchronized
    override fun getAll(): Map<String, *> = delegate.getAll().filterKeys { !it.startsWith("translation_api_key") }
        .toMutableMap().apply {
            putAll(raw)
            for ((key, slot) in slots) {
                if (slot.isSet()) put(key, slot.get()) else remove(key)
            }
        }

    @Synchronized
    fun eraseSecrets() {
        raw = emptyMap<String, Any>()
        slots.values.forEach { it.delete() }
    }

    private class MemoryString(
        private val key: String,
        private val default: String,
        initial: String?,
    ) : Preference<String> {
        private val value = MutableStateFlow(initial)
        fun capture(raw: String?) {
            value.value = raw
        }
        override fun key() = key
        override fun get() = value.value ?: default
        override fun set(value: String) {
            this.value.value = value
        }
        override fun isSet() = value.value != null
        override fun delete() {
            value.value = null
        }
        override fun defaultValue() = default
        override fun changes(): Flow<String> = value.map { it ?: default }
        override fun stateIn(
            scope: CoroutineScope,
        ): StateFlow<String> = changes().stateIn(scope, SharingStarted.Eagerly, get())
    }
}

/** Exercises real TranslationPreferences.snapshot without user credentials, disk writes or Android Keystore. */
private fun requireCredentialSnapshotContract() {
    val delegate = InMemoryPreferenceStore()
    val store = SecretSnapshotStore(delegate)
    val crypto = object : StringCrypto {
        override fun encrypt(plain: String) = "fixture-cipher:$plain"
        override fun decrypt(encrypted: String) = encrypted.takeIf { it.startsWith("fixture-cipher:") }
            ?.removePrefix("fixture-cipher:")
    }
    store.capture(
        mapOf(
            "translation_api_key_enc__custom" to crypto.encrypt("fixture-custom-one"),
            "translation_api_key_enc__sakura" to crypto.encrypt("fixture-sakura"),
            "translation_api_key" to "fixture-legacy",
        ),
    )
    val preferences = TranslationPreferences(store, crypto)
    // The untouched sakura slot tests enumeration even before getString materializes that slot.
    val first = preferences.snapshot()
    check(first.activeApiKey() == "fixture-custom-one")
    check(first.apiKeyFor("sakura").get() == "fixture-sakura")
    check(first.apiKey.get() == "fixture-legacy")
    check("translation_api_key" !in store.getAll())
    check(store.getAll()["translation_api_key_enc"] == crypto.encrypt("fixture-legacy"))
    preferences.apiKeyFor("custom").set("fixture-custom-two")
    check(preferences.snapshot().activeApiKey() == "fixture-custom-two")
    check(first.activeApiKey() == "fixture-custom-one")
    preferences.apiKeyFor("custom").delete()
    check("translation_api_key_enc__custom" !in store.getAll())
    check(preferences.snapshot().activeApiKey().isEmpty())
    preferences.apiKey.delete()
    check("translation_api_key_enc" !in store.getAll() && "translation_api_key" !in store.getAll())
    check(preferences.snapshot().apiKey.get().isEmpty())
    check(delegate.getAll().keys.none { it.startsWith("translation_api_key") })
    store.eraseSecrets()
    check(store.getAll().keys.none { it.startsWith("translation_api_key") })
}

private class OnlineReaderFlowFactoryLease(type: Type, instance: Any) : Closeable {
    private val registrar = Injekt.registrar

    @Suppress("UNCHECKED_CAST")
    private val factories = readerField(registrar, "factories") as ConcurrentHashMap<Type, () -> Any>
    private val original = checkNotNull(factories[type])
    private val key = type
    private val replacement: () -> Any = { instance }
    init {
        check(registrar.javaClass.name == "dev.mihon.injekt.PatchedDefaultRegister")
        check(factories.replace(key, original, replacement))
    }
    override fun close() {
        check(factories.replace(key, replacement, original))
    }
}

internal class OnlineReaderFlowPrewarmLease private constructor() {
    private lateinit var controller: Any
    private var finished = false
    private var everForeground = false
    private var pending: Job? = null
    private var background = false
    companion object {
        suspend fun acquire(context: Context): OnlineReaderFlowPrewarmLease {
            NativeDiagnosticIdleGuard.requireIdle(context)
            awaitOnlineReaderFlowBackground("acquire")
            NativeDiagnosticIdleGuard.requireIdle(context)
            return OnlineReaderFlowPrewarmLease()
        }
    }
    init {
        readerMain {
            check(!ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            controller = readerField(StartupEnginePrewarm, "controller")
            check(controller.javaClass.name.endsWith(".StartupPrewarmController"))
            pending = readerNullableField(controller, "pending") as Job?
            check(pending?.isActive != true)
            finished = readerField(controller, "finished") as Boolean
            everForeground = readerField(controller, "everForeground") as Boolean
            set("finished", true)
        }
    }
    suspend fun awaitBackground() {
        awaitOnlineReaderFlowBackground("cleanup")
        InstrumentationRegistry.getInstrumentation().waitForIdleSync()
        readerMain {
            check(readerField(controller, "finished") == true)
            check((readerNullableField(controller, "pending") as Job?)?.isActive != true)
            background = true
        }
    }
    fun restore() {
        check(background)
        readerMain {
            check(!ProcessLifecycleOwner.get().lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED))
            check(readerField(StartupEnginePrewarm, "controller") === controller)
            check(readerField(controller, "finished") == true)
            check((readerNullableField(controller, "pending") as Job?)?.isActive != true)
            set("pending", pending)
            set("everForeground", everForeground)
            set("finished", finished)
        }
    }
    private fun set(name: String, value: Any?) {
        controller.javaClass.getDeclaredField(name).apply { isAccessible = true }.set(controller, value)
    }
}

private suspend fun awaitOnlineReaderFlowBackground(phase: String) {
    val waitedMs = withTimeout(10_000) {
        withContext(Dispatchers.Main.immediate) {
            val lifecycle = ProcessLifecycleOwner.get().lifecycle
            if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) return@withContext null
            val start = android.os.SystemClock.elapsedRealtime()
            lifecycle.currentStateFlow.first { !it.isAtLeast(Lifecycle.State.STARTED) }
            android.os.SystemClock.elapsedRealtime() - start
        }
    }
    if (waitedMs != null) {
        emitOnlineReaderFlow(
            "onlineReaderFlowBackgroundWait",
            JSONObject().put("phase", phase).put("elapsedMs", waitedMs),
        )
    }
}

private fun readerJob(owner: Any): Job = checkNotNull(
    (readerField(owner, "scope") as CoroutineScope).coroutineContext[Job],
)
private fun readerField(owner: Any, name: String): Any = checkNotNull(readerNullableField(owner, name))
private fun readerNullableField(
    owner: Any,
    name: String,
): Any? = owner.javaClass.getDeclaredField(name).apply {
    isAccessible =
        true
}.get(owner)
private fun readerMain(block: () -> Unit) {
    var failure: Throwable? = null
    InstrumentationRegistry.getInstrumentation().runOnMainSync {
        try {
            block()
        } catch (error: Throwable) {
            failure =
                error
        }
    }
    failure?.let { throw it }
}
internal fun emitOnlineReaderFlow(key: String, value: JSONObject) {
    InstrumentationRegistry.getInstrumentation().sendStatus(2, Bundle().apply { putString(key, value.toString()) })
}

/** Bounded structural exception evidence; never includes messages, URLs, response text or credentials. */
internal fun onlineReaderFlowFailure(error: Throwable): JSONObject {
    fun frame(value: StackTraceElement) = JSONObject().put("class", value.className)
        .put("method", value.methodName).put("file", value.fileName).put("line", value.lineNumber)
    fun structural(value: Throwable) = JSONObject().put("class", value.javaClass.name)
        .put("frames", JSONArray(value.stackTrace.take(8).map(::frame)))
    val result = structural(error)
    val causes = JSONArray()
    var cause = error.cause
    repeat(3) {
        val current = cause ?: return@repeat
        causes.put(structural(current))
        cause = current.cause.takeUnless { it === current }
    }
    return result.put("causes", causes)
}
