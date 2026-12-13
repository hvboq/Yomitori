package mihon.translation

import android.os.Process
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import androidx.preference.PreferenceManager
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import app.cash.sqldelight.async.coroutines.awaitAsList
import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import eu.kanade.tachiyomi.crash.TraceLog
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import li.joye.yakuyomi.engine.EngineTrace
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.data.Database
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.File
import java.util.UUID
import java.util.concurrent.TimeUnit

/** Explicit recovery of one abandoned synthetic fixture; no Activity, model or server is started. */
@RunWith(AndroidJUnit4::class)
class OnlineReaderFlowCleanupTest {
    @Test
    fun refusedPreparationHasNothingToRelease() = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit")
        val scope = OnlineReaderFlowScope(context)
        val denied = runCatching {
            scope.prepare(TranslationEngineService.DiagnosticCapture.transportOnly {}, onEngineCreated = {})
        }.exceptionOrNull()
        check(denied is IllegalStateException && denied.message == "ONE_EXPLICIT_DIAGNOSTIC_MODE_REQUIRED")
        check(scope.closeVerified(denied).getBoolean("noResourcesAcquired"))
        val missing = runCatching { scope.closeVerified(null) }.exceptionOrNull()
        check(missing is IllegalStateException && missing.message == "Expected a prepared reader fixture")
    }

    @Test
    fun scopedPreferenceInspectionHandlesPresentAbsentAndInvalidEntries() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        check(context.packageName == "app.yomitori.yakuyomi.audit")
        val cache = context.cacheDir.canonicalFile
        val testDir = File(cache, "scoped-pref-inspect-${UUID.randomUUID()}")
        check(testDir.parentFile == cache && testDir.canonicalFile == testDir.absoluteFile && testDir.mkdir())
        val prefix = "online-reader-flow-${UUID.randomUUID()}"
        try {
            val settingsFile = File(testDir, "$prefix-settings.xml").apply { writeText("<map/>") }
            val downloadsFile = File(testDir, "$prefix-active_downloads.xml").apply { writeText("<map/>") }
            val partial = inspectScopedPreferences(testDir, prefix)
            check(partial.keys.toList() == listOf("$prefix-settings", "$prefix-active_downloads"))
            check(partial.values.all { it.size == 6L && it.inode > 0L })

            val dangling = File(testDir, "$prefix-active_translations.xml")
            Os.symlink(File(testDir, "missing-${UUID.randomUUID()}").absolutePath, dangling.absolutePath)
            check(!dangling.exists())
            check(runCatching { inspectScopedPreferences(testDir, prefix) }.isFailure)
            check(dangling.delete())

            val orphanBackup = File(testDir, "$prefix-active_translations.xml.bak").apply { writeText("<map/>") }
            check(runCatching { inspectScopedPreferences(testDir, prefix) }.isFailure)
            check(orphanBackup.delete())

            val presentBackup = File(testDir, "$prefix-settings.xml.bak").apply { writeText("<map/>") }
            check(runCatching { inspectScopedPreferences(testDir, prefix) }.isFailure)
            check(presentBackup.delete())

            val tempFile = File(testDir, "$prefix-settings.xml.tmp").apply { writeText("<map/>") }
            check(runCatching { inspectScopedPreferences(testDir, prefix) }.isFailure)
            check(tempFile.delete())

            val unrelated = File(testDir, "unrelated.xml").apply { writeText("<map/>") }
            check(settingsFile.delete() && downloadsFile.delete())
            check(inspectScopedPreferences(testDir, prefix).isEmpty())
            check(unrelated.delete())
        } finally {
            testDir.list()?.forEach { name -> File(testDir, name).delete() }
            check(testDir.delete() && !testDir.exists())
        }
    }

    @Test(timeout = 120_000)
    fun removeOwnedAbandonedSession() = runBlocking {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val args = InstrumentationRegistry.getArguments()
        check(context.packageName == "app.yomitori.yakuyomi.audit")
        check(args.getString("onlineReaderFlowCleanup") == "true")
        val supplied = checkNotNull(args.getString("onlineReaderFlowCleanupUuid"))
        val uuid = UUID.fromString(supplied)
        check(uuid.toString() == supplied)
        val prefix = "online-reader-flow-$uuid"
        val parent = context.cacheDir.canonicalFile
        val root = File(parent, prefix)
        val ledgerFile = File(root, "owned.json")
        var ledgerBytes: ByteArray? = null
        var prewarm: OnlineReaderFlowPrewarmLease? = null
        var stage = "idle_guard"
        var failure: Throwable? = null
        val report = JSONObject().put("sessionUuid", uuid.toString()).put("passed", false)
            .put("originalPreferenceWrites", false).put("modelFilesWritten", false)
            .put("protectedBytesRequireIndependentHostCheck", true)
        try {
            prewarm = OnlineReaderFlowPrewarmLease.acquire(context)
            check(!TraceLog.isEnabled && EngineTrace.sink == null)
            val original = PreferenceManager.getDefaultSharedPreferences(context).all.toMap()
            check(original["translation_diagnostic_log"] != true)
            val work = WorkManager.getInstance(context)
            val names = listOf("Downloader", "Translator", "TranslatorHeartbeat")
            val beforeWork = names.associateWith { name ->
                work.getWorkInfosForUniqueWork(name).get(5, TimeUnit.SECONDS).also { rows ->
                    check(rows.all { it.state.isFinished })
                }.associate { it.id to it.state }
            }
            report.put("workRowsAllFinishedBefore", true)
            stage = "owned_tree_and_ledger_validate"
            val entries = ownedTree(root, parent, prefix)
            check(
                root.listFiles().orEmpty().all {
                    it.name in setOf("cache", "files", "storage", "evidence", "owned.json")
                },
            )
            check(ledgerFile in entries && ledgerFile.length() in 1L..1024L)
            val ownedLedger = ledgerFile.readBytes()
            ledgerBytes = ownedLedger
            val ledger = JSONObject(ownedLedger.toString(Charsets.UTF_8))
            check(ledger.keys().asSequence().toSet() == setOf("uuid", "mangaId", "chapterId"))
            check(ledger.get("uuid") is String && ledger.getString("uuid") == supplied)
            check(ledger.get("mangaId") is Int || ledger.get("mangaId") is Long)
            check(ledger.get("chapterId") is Int || ledger.get("chapterId") is Long)
            val mangaId = ledger.getLong("mangaId")
            val chapterId = ledger.getLong("chapterId")
            check(mangaId > 0 && chapterId > 0)
            val preferenceDirectory = File(context.applicationInfo.dataDir, "shared_prefs").canonicalFile
            val scopedPreferences = inspectScopedPreferences(preferenceDirectory, prefix)
            stage = "owned_database_rows_remove"
            val database = Injekt.get<Database>()
            database.transaction {
                val all = database.mangasQueries.getAllManga().awaitAsList()
                check(all.size <= 10_000)
                val manga = all.single { it._id == mangaId }
                check(
                    manga.url == "/fixture/$uuid" && manga.title == "Online reader synthetic $uuid" && !manga.favorite,
                )
                check(all.filter { it.source == manga.source } == listOf(manga))
                val chapters = database.chaptersQueries.getChaptersByMangaId(mangaId, 0L).awaitAsList()
                check(chapters.size == 1)
                val chapter = chapters.single()
                check(chapter._id == chapterId && chapter.manga_id == mangaId)
                check(chapter.url == "/chapter" && chapter.name == "Fixture" && !chapter.bookmark)
                check(database.chaptersQueries.getChapterById(chapterId).awaitAsOneOrNull() == chapter)
                check(database.mangasQueries.deleteNonLibraryManga(listOf(manga.source), 0L) == 1L)
                check(database.mangasQueries.getAllManga().awaitAsList() == all.filter { it._id != mangaId })
                check(database.chaptersQueries.getChapterById(chapterId).awaitAsOneOrNull() == null)
                check(database.chaptersQueries.getChaptersByMangaId(mangaId, 0L).awaitAsList().isEmpty())
            }
            report.put("ownedMangaRowsRemoved", 1).put("ownedChapterRowsRemoved", 1)
                .put("otherMangaRowsUnchanged", true)
            stage = "owned_preferences_remove"
            NativeDiagnosticIdleGuard.requireIdle(context)
            check(inspectScopedPreferences(preferenceDirectory, prefix) == scopedPreferences)
            for (name in scopedPreferences.keys) {
                check(context.deleteSharedPreferences(name))
            }
            check(inspectScopedPreferences(preferenceDirectory, prefix).isEmpty())
            report.put("ownedPreferenceStoresRemoved", scopedPreferences.size)
                .put("ownedPreferenceStoresAbsent", ALLOWED_PREFERENCE_SUFFIXES.size - scopedPreferences.size)
            check(PreferenceManager.getDefaultSharedPreferences(context).all == original)
            for ((name, rows) in beforeWork) {
                check(
                    work.getWorkInfosForUniqueWork(name).get(5, TimeUnit.SECONDS).associate { it.id to it.state } ==
                        rows,
                )
            }
            report.put("originalPreferenceValuesUnchanged", true).put("workRowsUnchanged", true)
            stage = "owned_tree_remove"
            val current = ownedTree(root, parent, prefix)
            check(current.toSet() == entries.toSet())
            // Retain the ledger until all other files/directories have been removed.
            for (file in current.asReversed().filter { it != root && it != ledgerFile }) check(file.delete())
            check(root.listFiles().orEmpty().toList() == listOf(ledgerFile))
            check(ledgerFile.delete())
            check(root.delete() && !root.exists())
            report.put("ownedRootRemoved", true).put("ownedTreeEntryCount", entries.size)
            NativeDiagnosticIdleGuard.requireIdle(context)
            check(!TraceLog.isEnabled && EngineTrace.sink == null)
            report.put("sharedNativeAndQueuesIdle", true)
        } catch (error: Throwable) {
            failure = error
            report.put("failureStage", stage).put("failure", onlineReaderFlowFailure(error))
            // A failed delete must retain the ownership proof for another explicit recovery attempt.
            ledgerBytes?.let { bytes ->
                runCatching {
                    if (root.exists() && root.canonicalFile == root.absoluteFile &&
                        OsConstants.S_ISDIR(Os.lstat(root.absolutePath).st_mode) && !ledgerFile.exists()
                    ) {
                        ledgerFile.writeBytes(bytes)
                    }
                }
            }
        } finally {
            withContext(NonCancellable) {
                prewarm?.let {
                    try {
                        it.awaitBackground()
                        it.restore()
                        report.put("prewarmRestored", true)
                    } catch (error: Throwable) {
                        failure = failure ?: error
                        report.put("prewarmFailure", onlineReaderFlowFailure(error))
                    }
                }
            }
        }
        report.put("passed", failure == null)
        emitOnlineReaderFlow("onlineReaderFlowRecovery", report)
        if (failure != null) throw AssertionError("OWNED_ONLINE_READER_RECOVERY_FAILED")
    }

    /** Validate before any delete: no symlinks, foreign hardlinks, large/unbounded trees or path escape. */
    private fun ownedTree(root: File, parent: File, prefix: String): List<File> {
        check(root.name == prefix && root.parentFile == parent && root.canonicalFile == root.absoluteFile)
        val pending = ArrayDeque<File>()
        pending.add(root)
        val result = mutableListOf<File>()
        var total = 0L
        while (pending.isNotEmpty()) {
            val file = pending.removeFirst()
            check(result.size < 1_000)
            check(file == root || file.absolutePath.startsWith(root.absolutePath + File.separator))
            check(file.canonicalFile == file.absoluteFile)
            check(file.relativeTo(root).path.split(File.separatorChar).size <= 16)
            val stat = Os.lstat(file.absolutePath)
            check(stat.st_uid == Process.myUid())
            when {
                OsConstants.S_ISDIR(stat.st_mode) -> {
                    val children = checkNotNull(file.listFiles())
                    check(children.size + pending.size + result.size < 1_000)
                    pending.addAll(children.sortedBy { it.name })
                }
                OsConstants.S_ISREG(stat.st_mode) -> {
                    check(stat.st_nlink == 1L && stat.st_size in 0..16L * 1024 * 1024)
                    total += stat.st_size
                    check(total <= 64L * 1024 * 1024)
                }
                else -> error("OWNED_TREE_REGULAR_FILES_AND_DIRECTORIES_ONLY")
            }
            result += file
        }
        check(OsConstants.S_ISDIR(Os.lstat(root.absolutePath).st_mode))
        return result
    }

    private data class PreferenceFileFact(val device: Long, val inode: Long, val size: Long)

    private fun inspectScopedPreferences(dir: File, prefix: String): Map<String, PreferenceFileFact> {
        check(dir == dir.canonicalFile)
        val directory = Os.lstat(dir.path)
        check(OsConstants.S_ISDIR(directory.st_mode) && directory.st_uid == Process.myUid())
        val actual = checkNotNull(dir.list()).filter { it.startsWith("$prefix-") }.toSet()
        val present = mutableMapOf<String, PreferenceFileFact>()
        for (suffix in ALLOWED_PREFERENCE_SUFFIXES) {
            val name = "$prefix-$suffix"
            val file = File(dir, "$name.xml")
            val stat = try {
                Os.lstat(file.path)
            } catch (error: ErrnoException) {
                if (error.errno != OsConstants.ENOENT) throw error
                continue
            }
            check(OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == Process.myUid() && stat.st_nlink == 1L)
            check(file == file.canonicalFile && stat.st_dev == directory.st_dev && stat.st_size in 0L..256L * 1024)
            present[name] = PreferenceFileFact(stat.st_dev, stat.st_ino, stat.st_size)
        }
        // A backup can replace its XML when Android opens the preferences. Refuse unexpected sidecars.
        check(actual == present.keys.map { "$it.xml" }.toSet()) { "UNEXPECTED_SCOPED_PREFERENCE_ENTRY" }
        return present
    }

    private companion object {
        val ALLOWED_PREFERENCE_SUFFIXES = listOf(
            "settings",
            "active_downloads",
            "active_translations",
            "chapters_to_delete",
            "translation_stats",
            "model-storage",
        )
    }
}
