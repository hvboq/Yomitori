package mihon.translation

import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import android.util.Xml
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.TranslationStore
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import org.xmlpull.v1.XmlPullParser
import org.xmlpull.v1.XmlPullParserException
import tachiyomi.domain.chapter.interactor.GetChapter
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import java.io.File
import java.io.FileInputStream
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Proxy
import java.security.MessageDigest
import java.util.UUID

/** Public Store calls and real private XML; no manager, model, Reader, or network fixture. */
@RunWith(AndroidJUnit4::class)
class TranslationStoreNoopSaveTest {
    @Test(timeout = 60_000)
    fun identicalSnapshotsPreserveDiskIdentityAndMissingFilesAreRetried(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val arguments = InstrumentationRegistry.getArguments()
        val target = instrumentation.targetContext
        check(target.packageName == "app.yomitori.yakuyomi.audit") { "STORE_NOOP_AUDIT_REQUIRED" }
        check(arguments.getString("translationStoreNoop") == "true") { "STORE_NOOP_OPT_IN_REQUIRED" }
        check(arguments.getString("configureTranslation") != "true") { "STORE_NOOP_CONFIGURATION_FORBIDDEN" }
        check(Build.VERSION.SDK_INT >= 27) { "STORE_NOOP_NANOSECOND_STAT_REQUIRES_API_27" }
        val runId = requireNotNull(arguments.getString("translationStoreNoopRunId")) { "STORE_NOOP_RUN_ID_REQUIRED" }
        check(runId.matches(Regex("[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}"))) {
            "STORE_NOOP_RUN_ID_NOT_CANONICAL"
        }
        check(UUID.fromString(runId).toString() == runId) { "STORE_NOOP_RUN_ID_NOT_CANONICAL" }
        val cases = JSONArray()
        val report = JSONObject().put("schemaVersion", 2)
            .put("method", "identicalSnapshotsPreserveDiskIdentityAndMissingFilesAreRetried")
            .put("scope", "Owned UUID SharedPreferences; public Store save/restore and empty commit barrier")
            .put("nativeCalls", 0).put("httpCalls", 0).put("readerCalls", 0)
            .put("globalPreferencesReset", false).put("configurationChanged", false)
            .put("actualFailedApplyGenerationTested", false).put("actualProcessDeathTested", false)
            .put("crossStoreConcurrencyTested", false).put("cases", cases)
        val fixtures = mutableListOf<NoopStoreFixture>()
        var failure: Throwable? = null
        try {
            suspend fun owned(code: String, block: suspend (NoopStoreFixture, JSONObject) -> Unit) {
                val row = JSONObject().put("code", code).put("passed", false)
                cases.put(row)
                val fixture = NoopStoreFixture(target, runId, code)
                fixtures += fixture
                block(fixture, row)
                row.put("passed", true)
            }
            owned("identity") { fixture, row -> identityAndClearWriterControl(fixture, row) }
            owned("missing") { fixture, row -> missingFileRetry(fixture, row) }
            owned("contracts") { fixture, row -> changedSnapshotAndFlushContracts(fixture, row) }
        } catch (error: Throwable) {
            failure = error
        } finally {
            var cleaned = 0
            fixtures.asReversed().forEach { fixture ->
                try {
                    fixture.close()
                    cleaned++
                } catch (error: Throwable) {
                    failure = noopFailure(failure, error)
                }
            }
            try {
                report.put("ownedPreferenceCount", fixtures.size).put("cleanedPreferenceCount", cleaned)
                    .put("cleanupPassed", cleaned == fixtures.size).put("terminal", true).put("passed", failure == null)
                failure?.let { report.put("failureClass", it.javaClass.simpleName.take(80)) }
                val encoded = report.toString()
                check(encoded.toByteArray(Charsets.UTF_8).size <= 16_384) { "STORE_NOOP_REPORT_BOUND" }
                instrumentation.sendStatus(2, Bundle().apply { putString("translationStoreNoopEvidence", encoded) })
            } catch (error: Throwable) {
                failure = noopFailure(failure, error)
            }
        }
        failure?.let { throw it }
    }
}

private suspend fun identityAndClearWriterControl(f: NoopStoreFixture, row: JSONObject) {
    f.saveAndVerify(f.items, paused = false, nightPaused = false, marks = f.marks)
    val original = f.disk().identity
    val before = f.observed.counts()
    f.store.save(f.items, false, false, f.marks)
    f.store.flushPendingWrites()
    val unchanged = f.disk().identity
    val noOp = f.observed.counts() - before
    check(original == unchanged) { "STORE_NOOP_IDENTICAL_XML_CHANGED" }
    check(noOp == NoopCalls(applies = 1, emptyApplies = 1, commits = 1, emptyCommits = 1)) {
        "STORE_NOOP_IDENTICAL_EDITOR_ROUTE"
    }
    row.put("before", original.report()).put("after", unchanged.report()).put("sameSaveCalls", noOp.report())

    // This replays the former writer pattern on this build; it is not an old-APK comparison.
    val entries = f.ownEntries()
    val controlBefore = f.observed.counts()
    val editor = f.observed.edit().clear()
    entries.forEach { (key, value) ->
        when (value) {
            is Boolean -> editor.putBoolean(key, value)
            is String -> editor.putString(key, value)
            is Set<*> -> editor.putStringSet(key, value.map { requireNotNull(it as? String) }.toSet())
            else -> error("STORE_NOOP_CLEAR_CONTROL_TYPE")
        }
    }
    editor.apply()
    f.store.flushPendingWrites()
    val rewritten = f.disk()
    check(rewritten.entries == entries) { "STORE_NOOP_CLEAR_CONTROL_CONTENT" }
    check(original.device == rewritten.identity.device && original.inode != rewritten.identity.inode) {
        "STORE_NOOP_CLEAR_CONTROL_DID_NOT_REPLACE_INODE"
    }
    val control = f.observed.counts() - controlBefore
    check(control == NoopCalls(applies = 1, commits = 1, emptyCommits = 1, clears = 1, puts = entries.size)) {
        "STORE_NOOP_CLEAR_CONTROL_EDITOR_ROUTE"
    }
    row.put(
        "clearWriterControl",
        JSONObject().put("kind", "Direct clear/full-put/apply pattern")
            .put("oldApkExecuted", false).put("inodeReplaced", true)
            .put("bytesEqualObserved", original.sha256 == rewritten.identity.sha256)
            .put("after", rewritten.identity.report()).put("calls", control.report()),
    )
}

private suspend fun missingFileRetry(f: NoopStoreFixture, row: JSONObject) {
    f.saveAndVerify(f.items, paused = false, nightPaused = false, marks = f.marks)
    val original = f.disk().identity
    val expectedEntries = f.ownEntries()
    f.deleteOwnXml(original)
    val before = f.observed.counts()
    val started = SystemClock.elapsedRealtime()
    f.store.save(f.items, false, false, f.marks)
    val deadline = started + 5_000
    var restored: NoopDisk? = null
    var polls = 0
    var unstableReads = 0
    val observations = linkedMapOf(
        "ABSENT" to 0,
        "PRE_READ_SIZE_MISMATCH" to 0,
        "BACKUP_PRESENT" to 0,
        "UNSTABLE" to 0,
        "STABLE_HASH_MISMATCH" to 0,
        "STABLE_RAW_MATCH" to 0,
    )
    var completeXmlCount = 0
    var typedMatchCount = 0
    var incompleteXmlCount = 0
    var lastCompleteIdentity: NoopIdentity? = null
    var lastCompleteEntryCount: Int? = null
    var lastCompleteTypedMatch: Boolean? = null
    fun observe(code: String) {
        observations[code] = observations.getValue(code) + 1
    }
    // No editor, commit, or flush is allowed until this observation window finishes.
    while (SystemClock.elapsedRealtime() <= deadline && restored == null) {
        polls++
        val facts = f.statIfPresent(f.xml)
        if (facts == null) {
            observe("ABSENT")
        } else if (f.backup.exists()) {
            observe("BACKUP_PRESENT")
        } else if (facts.st_size == 0L) {
            observe("PRE_READ_SIZE_MISMATCH")
        } else {
            val originalSizeGate = facts.st_size == original.size
            try {
                val candidate = f.disk()
                completeXmlCount++
                val typedMatch = candidate.entries == expectedEntries
                if (typedMatch) typedMatchCount++
                lastCompleteIdentity = candidate.identity
                lastCompleteEntryCount = candidate.entries.size
                lastCompleteTypedMatch = typedMatch
                if (!originalSizeGate) {
                    observe("PRE_READ_SIZE_MISMATCH")
                } else if (candidate.identity.sha256 != original.sha256) {
                    observe("STABLE_HASH_MISMATCH")
                } else {
                    observe("STABLE_RAW_MATCH")
                }
                if (typedMatch) restored = candidate
            } catch (pending: NoopUnstableRead) {
                if (pending.suppressed.isNotEmpty()) throw pending
                if (originalSizeGate) unstableReads++
                observe("UNSTABLE")
            } catch (incomplete: XmlPullParserException) {
                if (originalSizeGate || incomplete.suppressed.isNotEmpty()) throw incomplete
                incompleteXmlCount++
                observe("PRE_READ_SIZE_MISMATCH")
            } catch (incomplete: IllegalStateException) {
                if (
                    originalSizeGate || incomplete.suppressed.isNotEmpty() ||
                    incomplete.message !in setOf("STORE_NOOP_XML_SIZE", "STORE_NOOP_XML_SET_EOF")
                ) {
                    throw incomplete
                }
                incompleteXmlCount++
                observe("PRE_READ_SIZE_MISMATCH")
            }
        }
        if (restored == null) {
            val remaining = deadline - SystemClock.elapsedRealtime()
            if (remaining > 0) delay(minOf(20L, remaining))
        }
    }
    val calls = f.observed.counts() - before
    row.put("pollLimitMs", 5_000).put("polls", polls).put("unstableReads", unstableReads)
        .put("elapsedMs", SystemClock.elapsedRealtime() - started)
        .put("sameSaveCalls", calls.report()).put("before", original.report())
        .put("missingFileObserved", true).put("extraFlushDuringPoll", false)
        .put("fsyncCompletionDuringPollProven", false)
        .put("actualFailedApplyGenerationTested", false)
        .put("recoveryAcceptance", "COMPLETE_TYPED_MAP_EQUALITY")
        .put(
            "recoveryDiagnostics",
            JSONObject()
                .put("rawComparisonIsDiagnosticOnly", true)
                .put("pollCategories", JSONObject(observations.toMap()))
                .put("completeXmlCount", completeXmlCount)
                .put("typedMatchCount", typedMatchCount)
                .put("typedMismatchCount", completeXmlCount - typedMatchCount)
                .put("incompleteXmlCount", incompleteXmlCount)
                .put("expectedEntryCount", expectedEntries.size)
                .put("lastCompleteIdentity", lastCompleteIdentity?.report() ?: JSONObject.NULL)
                .put("lastCompleteEntryCount", lastCompleteEntryCount ?: JSONObject.NULL)
                .put("lastCompleteTypedMatch", lastCompleteTypedMatch ?: JSONObject.NULL),
        )
    check(calls == NoopCalls(applies = 1, emptyApplies = 1)) { "STORE_NOOP_MISSING_FILE_EXTRA_EDITOR" }
    val recovered = requireNotNull(restored) { "STORE_NOOP_MISSING_FILE_TYPED_SNAPSHOT_NOT_RECOVERED" }
    check(recovered.entries == f.ownEntries()) { "STORE_NOOP_MISSING_FILE_DISK_CONTENT" }
    row.put("after", recovered.identity.report()).put("typedMapRecoveryPassed", true)
        .put(
            "sameBytesRecovered",
            recovered.identity.size == original.size && recovered.identity.sha256 == original.sha256,
        )
}

private suspend fun changedSnapshotAndFlushContracts(f: NoopStoreFixture, row: JSONObject) {
    var saves = 0
    suspend fun saved(
        items: List<TranslationStore.Saved>,
        paused: Boolean = false,
        nightPaused: Boolean = false,
        marks: TranslationStore.PendingMarks = TranslationStore.PendingMarks(),
    ) {
        f.saveAndVerify(items, paused, nightPaused, marks)
        saves++
    }
    saved(f.items)
    saved(f.items.reversed(), true, true, f.marks)
    check(
        f.store.restorePendingMarks(1_501) == TranslationStore.PendingMarks(
            translate = mapOf(f.items[1].chapterId to 2_000L),
            night = mapOf(f.items[0].chapterId to 3_000L),
        ),
    ) { "STORE_NOOP_MARK_CUTOFF" }
    saved(listOf(f.items[1]), false, true)
    saved(emptyList())
    check(f.ownEntries().size == 4 && f.store.restore().isEmpty()) { "STORE_NOOP_LAST_DELETE" }
    saved(f.items, marks = f.marks)

    var repaired = 0
    fun corrupt(edit: SharedPreferences.Editor.() -> Unit) {
        check(f.raw.edit().apply(edit).commit()) { "STORE_NOOP_OWN_CORRUPTION_COMMIT" }
    }
    suspend fun repair() {
        val before = f.observed.counts()
        saved(f.items, marks = f.marks)
        val calls = f.observed.counts() - before
        check(calls == NoopCalls(applies = 1, commits = 1, emptyCommits = 1, clears = 1, puts = f.items.size + 4)) {
            "STORE_NOOP_CHANGED_SNAPSHOT_SKIPPED"
        }
        repaired++
    }
    corrupt { putString("owned_unknown_key", "neutral") }
    check(f.store.restore().map { it.chapter.id } == f.items.map { it.chapterId }) { "STORE_NOOP_UNKNOWN_RESTORE" }
    repair()
    corrupt { putInt("paused", 0) }
    var wrongTypeRejected = false
    try {
        f.store.restorePaused()
    } catch (expected: ClassCastException) {
        wrongTypeRejected = true
    }
    check(wrongTypeRejected) { "STORE_NOOP_TYPED_READ_CONTRACT" }
    repair()
    corrupt { remove("pending_night") }
    check(f.store.restorePendingMarks(0) == f.marks.copy(night = emptyMap())) { "STORE_NOOP_MISSING_MARK_RESTORE" }
    repair()

    val before = f.observed.counts()
    val diskBefore = f.disk().identity
    f.observed.failNextCommitAfterActualSuccess = true
    var rejected = false
    try {
        f.store.flushPendingWrites()
    } catch (expected: IllegalStateException) {
        rejected = expected.message == "Unable to flush translation queue"
    }
    check(rejected && f.observed.actualCommitSucceeded) { "STORE_NOOP_FALSE_COMMIT_NOT_REJECTED" }
    check(f.observed.counts() - before == NoopCalls(commits = 1, emptyCommits = 1, reportedFailedCommits = 1)) {
        "STORE_NOOP_FLUSH_COMMIT_CONTRACT"
    }
    check(f.disk().identity == diskBefore) { "STORE_NOOP_EMPTY_FLUSH_CHANGED_DISK" }
    row.put("publicSaveAndRestoreChecks", saves).put("typedOrMissingOrUnknownRepairs", repaired)
        .put("missingAndUnknownRestorePassed", true).put("wrongTypedReadRejected", true)
        .put("pauseMarksOrderDeletionPassed", true).put("emptyFatalFlushCommitObserved", true)
        .put("falseCommitRejected", true).put("falseCommitWasSyntheticAfterActualSuccess", true)
        .put("actualDiskFailureInjected", false).put("finalDisk", diskBefore.report())
}

private class NoopStoreFixture(private val target: Context, runId: String, tag: String) {
    private val name = "translation-store-noop-$runId-$tag"
    private val dataRoot = File(target.applicationInfo.dataDir).canonicalFile
    private val parent = File(dataRoot, "shared_prefs").canonicalFile
    val xml = File(parent, "$name.xml")
    val backup = File(parent, "$name.xml.bak")
    val raw: SharedPreferences
    val observed: NoopPreferences
    val store: TranslationStore
    private val manga = Manga.create().copy(id = 70_000_001L, source = 0, title = "Neutral owned manga", url = "/owned")
    private val chapters = (1L..2L).map { number ->
        Chapter.create().copy(
            id = 70_000_010L + number,
            mangaId = manga.id,
            name = "Neutral owned chapter",
            url = "/$number",
        )
    }
    val items = chapters.mapIndexed { index, chapter ->
        TranslationStore.Saved(
            manga.id, chapter.id, "neutral", "neutral-render", errored = index == 1,
            mangaPaused = index == 1, nightRender = index == 1, paused = index == 0, nightForce = index.toLong(),
            failureCode = if (index == 1) TranslationFailureCode.OCR_PENDING else null,
        )
    }
    val marks = TranslationStore.PendingMarks(
        translate = mapOf(chapters[0].id to 1_000L, chapters[1].id to 2_000L),
        night = mapOf(chapters[0].id to 3_000L),
    )

    init {
        check(tag in setOf("identity", "missing", "contracts")) { "STORE_NOOP_OWN_TAG" }
        check(parent.parentFile == dataRoot && parent.name == "shared_prefs") { "STORE_NOOP_PARENT_ESCAPE" }
        check(xml.canonicalFile == xml && backup.canonicalFile == backup) { "STORE_NOOP_OWN_PATH" }
        check(statIfPresent(xml) == null && statIfPresent(backup) == null) { "STORE_NOOP_OWN_FILE_ALREADY_EXISTS" }
        raw = target.getSharedPreferences(name, Context.MODE_PRIVATE)
        check(raw.all.isEmpty()) { "STORE_NOOP_OWN_MEMORY_ALREADY_EXISTS" }
        val directory = Os.lstat(parent.path)
        check(OsConstants.S_ISDIR(directory.st_mode) && directory.st_uid == Process.myUid()) {
            "STORE_NOOP_PARENT_TYPE"
        }
        observed = NoopPreferences(raw)
        val context = object : ContextWrapper(target) {
            override fun getSharedPreferences(requested: String, mode: Int): SharedPreferences {
                check(requested == "active_translations" && mode == Context.MODE_PRIVATE) {
                    "STORE_NOOP_UNOWNED_PREFERENCES"
                }
                return observed
            }
            override fun getApplicationContext(): Context = this
        }
        val getManga = GetManga(
            noopRepository<MangaRepository> { method, args ->
                check(method == "getMangaById" && args?.get(0) == manga.id) { "STORE_NOOP_UNOWNED_MANGA" }
                manga
            },
        )
        val getChapter = GetChapter(
            noopRepository<ChapterRepository> { method, args ->
                check(method == "getChapterById") { "STORE_NOOP_UNOWNED_CHAPTER_METHOD" }
                chapters.singleOrNull { it.id == args?.get(0) } ?: error("STORE_NOOP_UNOWNED_CHAPTER")
            },
        )
        store =
            TranslationStore(
                context,
                Json {
                    ignoreUnknownKeys = true
                    explicitNulls = false
                },
                getManga,
                getChapter,
            )
    }

    suspend fun saveAndVerify(
        expected: List<TranslationStore.Saved>,
        paused: Boolean,
        nightPaused: Boolean,
        marks: TranslationStore.PendingMarks,
    ) {
        store.save(expected, paused, nightPaused, marks)
        store.flushPendingWrites()
        val restored = store.restore().map {
            TranslationStore.Saved(
                it.manga.id, it.chapter.id, it.method, it.reRenderMethod, it.errored,
                it.mangaPaused, it.nightRender, it.paused, it.nightForce, it.failureCode,
            )
        }
        check(restored == expected) { "STORE_NOOP_PUBLIC_RESTORE_CHANGED" }
        check(store.restorePaused() == paused && store.restoreNightPaused() == nightPaused) {
            "STORE_NOOP_PAUSE_CHANGED"
        }
        check(store.restorePendingMarks(0) == marks) { "STORE_NOOP_MARKS_CHANGED" }
        check(disk().entries == ownEntries()) { "STORE_NOOP_ACTUAL_XML_MISMATCH" }
    }

    fun ownEntries(): Map<String, Any?> = raw.all.mapValues { (_, value) ->
        if (value is Set<*>) value.toSet() else value
    }

    fun statIfPresent(file: File): StructStat? {
        check(file == xml || file == backup) { "STORE_NOOP_UNOWNED_FILE" }
        check(file.parentFile == parent && file.canonicalFile == file) { "STORE_NOOP_FILE_ESCAPE" }
        val facts = try {
            Os.lstat(file.path)
        } catch (error: ErrnoException) {
            if (error.errno == OsConstants.ENOENT) return null
            throw error
        }
        check(OsConstants.S_ISREG(facts.st_mode) && facts.st_nlink == 1L && facts.st_uid == Process.myUid()) {
            "STORE_NOOP_FILE_OWNER_OR_TYPE"
        }
        check((facts.st_mode and 0xFFF) in setOf(0x180, 0x1B0) && facts.st_size in 0L..65_536L) {
            "STORE_NOOP_FILE_MODE_OR_BOUND"
        }
        return facts
    }

    fun disk(): NoopDisk {
        check(statIfPresent(backup) == null) { "STORE_NOOP_BACKUP_NOT_FINISHED" }
        val before = statIfPresent(xml) ?: throw NoopUnstableRead("STORE_NOOP_XML_MISSING")
        check(before.st_size in 1L..65_536L) { "STORE_NOOP_XML_SIZE" }
        val bytes = ByteArray(before.st_size.toInt())
        return try {
            val descriptor = try {
                Os.open(xml.path, OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_CLOEXEC, 0)
            } catch (error: ErrnoException) {
                if (error.errno == OsConstants.ENOENT) throw NoopUnstableRead("STORE_NOOP_XML_VANISHED_BEFORE_OPEN")
                throw error
            }
            val stream = try {
                FileInputStream(descriptor)
            } catch (error: Throwable) {
                try {
                    Os.close(descriptor)
                } catch (close: Throwable) {
                    throw noopFailure(error, close)
                }
                throw error
            }
            stream.use {
                if (noopIdentity(Os.fstat(it.fd), "") != noopIdentity(before, "")) {
                    throw NoopUnstableRead("STORE_NOOP_OPEN_CHANGED")
                }
                var offset = 0
                while (offset < bytes.size) {
                    val read = it.read(bytes, offset, bytes.size - offset)
                    if (read <= 0) throw NoopUnstableRead("STORE_NOOP_XML_SHORT_READ")
                    offset += read
                }
                if (it.read() != -1) throw NoopUnstableRead("STORE_NOOP_XML_GREW")
                if (noopIdentity(Os.fstat(it.fd), "") != noopIdentity(before, "")) {
                    throw NoopUnstableRead("STORE_NOOP_READ_CHANGED")
                }
            }
            val after = statIfPresent(xml) ?: throw NoopUnstableRead("STORE_NOOP_XML_VANISHED_AFTER_READ")
            if (noopIdentity(after, "") != noopIdentity(before, "")) {
                throw NoopUnstableRead("STORE_NOOP_XML_REPLACED_DURING_READ")
            }
            val sha = MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            NoopDisk(noopIdentity(before, sha), noopParseXml(bytes))
        } finally {
            bytes.fill(0)
        }
    }

    fun deleteOwnXml(expected: NoopIdentity) {
        check(disk().identity == expected && statIfPresent(backup) == null) { "STORE_NOOP_DELETE_IDENTITY_CHANGED" }
        Os.remove(xml.path)
        check(statIfPresent(xml) == null) { "STORE_NOOP_DELETE_FAILED" }
    }

    fun close() {
        statIfPresent(xml)
        statIfPresent(backup)
        check(raw.edit().commit()) { "STORE_NOOP_CLEANUP_FLUSH" }
        statIfPresent(xml)
        statIfPresent(backup)
        check(target.deleteSharedPreferences(name)) { "STORE_NOOP_CLEANUP_DELETE" }
        check(statIfPresent(xml) == null && statIfPresent(backup) == null) { "STORE_NOOP_CLEANUP_INCOMPLETE" }
    }
}

private data class NoopCalls(
    val applies: Int = 0,
    val emptyApplies: Int = 0,
    val commits: Int = 0,
    val emptyCommits: Int = 0,
    val clears: Int = 0,
    val puts: Int = 0,
    val removes: Int = 0,
    val reportedFailedCommits: Int = 0,
) {
    operator fun minus(other: NoopCalls) = NoopCalls(
        applies - other.applies,
        emptyApplies - other.emptyApplies,
        commits - other.commits,
        emptyCommits - other.emptyCommits,
        clears - other.clears,
        puts - other.puts,
        removes - other.removes,
        reportedFailedCommits - other.reportedFailedCommits,
    )

    fun report(): JSONObject = JSONObject().put("applies", applies).put("emptyApplies", emptyApplies)
        .put("commits", commits).put("emptyCommits", emptyCommits).put("clears", clears).put("puts", puts)
        .put("removes", removes).put("reportedFailedCommits", reportedFailedCommits)
}

private class NoopPreferences(private val original: SharedPreferences) : SharedPreferences by original {
    private var calls = NoopCalls()
    var failNextCommitAfterActualSuccess = false
    var actualCommitSucceeded = false
        private set
    fun counts(): NoopCalls = calls

    override fun edit(): SharedPreferences.Editor {
        val editor = original.edit()
        var modified = false
        return Proxy.newProxyInstance(
            SharedPreferences.Editor::class.java.classLoader,
            arrayOf(SharedPreferences.Editor::class.java),
        ) { proxy, method, args ->
            when (method.name) {
                "equals" -> proxy === args?.get(0)
                "hashCode" -> System.identityHashCode(proxy)
                "toString" -> "Owned no-op editor observer"
                "commit" -> {
                    calls =
                        calls.copy(
                            commits = calls.commits + 1,
                            emptyCommits =
                            calls.emptyCommits + if (modified) 0 else 1,
                        )
                    actualCommitSucceeded = editor.commit()
                    val fail = failNextCommitAfterActualSuccess
                    failNextCommitAfterActualSuccess = false
                    if (fail) calls = calls.copy(reportedFailedCommits = calls.reportedFailedCommits + 1)
                    actualCommitSucceeded && !fail
                }
                else -> {
                    when {
                        method.name == "apply" -> calls = calls.copy(
                            applies = calls.applies + 1,
                            emptyApplies = calls.emptyApplies + if (modified) 0 else 1,
                        )
                        method.name == "clear" -> {
                            modified = true
                            calls = calls.copy(clears = calls.clears + 1)
                        }
                        method.name == "remove" -> {
                            modified = true
                            calls = calls.copy(removes = calls.removes + 1)
                        }
                        method.name.startsWith("put") -> {
                            modified = true
                            calls = calls.copy(puts = calls.puts + 1)
                        }
                    }
                    val result = try {
                        method.invoke(editor, *(args ?: emptyArray()))
                    } catch (error: InvocationTargetException) {
                        throw requireNotNull(error.cause)
                    }
                    if (result === editor) proxy else result
                }
            }
        } as SharedPreferences.Editor
    }
}

private data class NoopIdentity(
    val device: Long,
    val inode: Long,
    val size: Long,
    val mode: Int,
    val uid: Int,
    val gid: Int,
    val modifiedSeconds: Long,
    val modifiedNanos: Long,
    val changedSeconds: Long,
    val changedNanos: Long,
    val sha256: String,
) {
    fun report(): JSONObject = JSONObject().put("device", device).put("inode", inode).put("bytes", size)
        .put("mode", mode).put("uid", uid).put("gid", gid)
        .put("modifiedSeconds", modifiedSeconds).put("modifiedNanos", modifiedNanos)
        .put("changedSeconds", changedSeconds).put("changedNanos", changedNanos).put("sha256", sha256)
}

private fun noopIdentity(stat: StructStat, sha: String): NoopIdentity {
    if (Build.VERSION.SDK_INT < 27) error("STORE_NOOP_NANOSECOND_STAT_REQUIRES_API_27")
    return NoopIdentity(
        stat.st_dev, stat.st_ino, stat.st_size, stat.st_mode and 0xFFF, stat.st_uid, stat.st_gid,
        stat.st_mtim.tv_sec, stat.st_mtim.tv_nsec, stat.st_ctim.tv_sec, stat.st_ctim.tv_nsec, sha,
    )
}

private data class NoopDisk(val identity: NoopIdentity, val entries: Map<String, Any>)

private class NoopUnstableRead(code: String) : IllegalStateException(code)

private fun noopParseXml(bytes: ByteArray): Map<String, Any> {
    val entries = linkedMapOf<String, Any>()
    val parser = Xml.newPullParser().apply { setInput(bytes.inputStream(), "UTF-8") }
    while (parser.next() != XmlPullParser.END_DOCUMENT) {
        if (parser.eventType != XmlPullParser.START_TAG) continue
        if (parser.depth == 1) {
            check(parser.name == "map") { "STORE_NOOP_XML_ROOT" }
            continue
        }
        check(parser.depth == 2) { "STORE_NOOP_XML_DEPTH" }
        val key = requireNotNull(parser.getAttributeValue(null, "name")) { "STORE_NOOP_XML_KEY" }
        val value: Any = when (parser.name) {
            "string" -> parser.nextText()
            "boolean" -> when (parser.getAttributeValue(null, "value")) {
                "true" -> true
                "false" -> false
                else -> error("STORE_NOOP_XML_BOOLEAN")
            }
            "set" -> {
                val set = linkedSetOf<String>()
                while (parser.next() != XmlPullParser.END_TAG || parser.depth != 2) {
                    check(parser.eventType != XmlPullParser.END_DOCUMENT) { "STORE_NOOP_XML_SET_EOF" }
                    if (parser.eventType == XmlPullParser.START_TAG) {
                        check(parser.depth == 3 && parser.name == "string") { "STORE_NOOP_XML_SET_TYPE" }
                        check(set.add(parser.nextText())) { "STORE_NOOP_XML_DUPLICATE_SET_ITEM" }
                    }
                }
                set
            }
            else -> error("STORE_NOOP_XML_VALUE_TYPE")
        }
        check(entries.put(key, value) == null) { "STORE_NOOP_XML_DUPLICATE_KEY" }
    }
    return entries
}

private inline fun <reified T> noopRepository(crossinline lookup: (String, Array<out Any?>?) -> Any): T =
    Proxy.newProxyInstance(T::class.java.classLoader, arrayOf(T::class.java)) { proxy, method, args ->
        when (method.name) {
            "equals" -> proxy === args?.get(0)
            "hashCode" -> System.identityHashCode(proxy)
            "toString" -> "Owned no-op repository"
            else -> lookup(method.name, args)
        }
    } as T

private fun noopFailure(previous: Throwable?, next: Throwable): Throwable {
    if (previous == null) return next
    fun fatal(error: Throwable) = error is VirtualMachineError || error is ThreadDeath || error is LinkageError
    if (fatal(next) && !fatal(previous)) {
        next.addSuppressed(previous)
        return next
    }
    if (previous !== next) previous.addSuppressed(next)
    return previous
}
