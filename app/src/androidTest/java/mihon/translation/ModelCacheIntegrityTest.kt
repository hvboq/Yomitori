package mihon.translation

import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import android.os.Process
import android.provider.DocumentsContract
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import kotlinx.coroutines.CancellationException
import mihon.testprovider.ModelCacheTestDocumentsProvider
import org.json.JSONArray
import org.json.JSONObject
import org.junit.AfterClass
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.BeforeClass
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID

/**
 * Real ContentResolver/UniFile model-copy regression, using only tiny neutral private documents.
 * The debug provider deliberately controls reported size without changing the actual stream.
 * No real model, model parser, engine, HTTP client, picker grant or user file participates.
 */
@RunWith(AndroidJUnit4::class)
class ModelCacheIntegrityTest {
    @Test(timeout = 30_000)
    fun sameSizeSourceChangeReplacesCachedBytes() = withFixture(
        "SAME_SIZE_UPDATE",
        firstPayload(),
        256,
        firstPayload(),
    ) { fixture, report ->
        val updated = secondPayload()
        fixture.replaceSource(updated)
        val observed = fixture.invokePublic(report)

        assertTrue("The public cache copy must succeed", observed.failure == null)
        assertTrue("The returned path must be the owned cache target", observed.returnedOwnedPath)
        assertEquals("The cached body must follow a same-size source change", sha(updated), observed.after.sha256)
        assertEquals(256L, observed.after.bytes)
        assertTrue("The read-only provider source must remain unchanged", observed.sourceUnchanged)
    }

    @Test(timeout = 30_000)
    fun shortProviderReadFailsAndPreservesExistingCache() = withFixture(
        "SHORT_SOURCE",
        secondPayload().copyOf(32),
        256,
        firstPayload().copyOf(64),
    ) { fixture, report ->
        val observed = fixture.invokePublic(report)

        // Both observations are recorded before the first assertion, including the old body
        // damage on baseline. Cleanup never rewrites it to manufacture a passing result.
        assertEquals(
            "A short provider stream must preserve the old cache node and bytes",
            observed.before,
            observed.after,
        )
        assertTrue("A short provider stream must be reported as an IOException", observed.failure is IOException)
        assertTrue("The read-only provider source must remain unchanged", observed.sourceUnchanged)
    }

    @Test(timeout = 30_000)
    fun identicalSourceReusesCachedFileWithoutReplacingIt() = withFixture(
        "IDENTICAL_REUSE",
        firstPayload(),
        256,
        firstPayload(),
    ) { fixture, report ->
        val observed = fixture.invokePublic(report)

        assertTrue("The public cache reuse must succeed", observed.failure == null)
        assertTrue("The returned path must be the owned cache target", observed.returnedOwnedPath)
        assertEquals(
            "Unchanged source must preserve cache inode, mtime and exact bytes",
            observed.before,
            observed.after,
        )
        assertTrue("The read-only provider source must remain unchanged", observed.sourceUnchanged)
    }

    @Test(timeout = 30_000)
    fun targetSymlinkRefusesWithoutReadingOrChangingReferencedFile() = withFixture(
        "TARGET_SYMLINK",
        firstPayload(),
        256,
        secondPayload(),
        symlink = true,
    ) { fixture, report ->
        val observed = fixture.invokePublic(report)

        assertTrue(
            "A symbolic-link cache target must be refused",
            observed.failure is IOException || observed.failure is IllegalArgumentException,
        )
        assertEquals("Refusal must not remove or replace the owned symbolic link", observed.before, observed.after)
        assertEquals(
            "Refusal must preserve the exact referenced sentinel",
            observed.sentinelBefore,
            observed.sentinelAfter,
        )
        assertEquals("Unsafe cache target must be rejected before opening source bytes", 0, observed.sourceOpens)
        assertTrue("The read-only provider source must remain unchanged", observed.sourceUnchanged)
    }

    private fun withFixture(
        case: String,
        sourceBytes: ByteArray,
        reportedLength: Long,
        cachedBytes: ByteArray,
        symlink: Boolean = false,
        block: (Fixture, JSONObject) -> Unit,
    ) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val target = instrumentation.targetContext
        val report = JSONObject().put("schemaVersion", 1).put("caseId", case).put("caseComplete", false)
            .put("passed", false).put("testAssertionsPassed", false).put("fixtureCleanupComplete", false)
            .put("publicCacheCallStarted", false).put("nativeModelCalls", 0).put("llmCalls", 0).put("httpCalls", 0)
            .put("zeroCallScope", "owned-public-cache-copy-path-only-not-global-app-traffic")
            .put("settingsWrittenByTest", 0).put("sharedModelWritesByTest", 0).put("processStopCalls", 0)
            .put("providerIsSameUidFixture", true).put("realSystemPickerTested", false)
            .put("providerPipeThreads", 0).put("originalBaselineMutationNotRepaired", true)
        var fixture: Fixture? = null
        var failure: Throwable? = null
        val cleanupErrors = JSONArray()
        var assertionsPassed = false
        var idleBefore = false
        try {
            check(target.packageName == AUDIT_PACKAGE) { "Model cache tests require isolated audit" }
            report.put("idleBefore", NativeDiagnosticIdleGuard.requireIdle(target))
            idleBefore = true
            val owned = Fixture(target).also { fixture = it }
            owned.initialize(sourceBytes, reportedLength, cachedBytes, symlink)
            report.put(
                "fixtureInputs",
                JSONObject().put("caseId", case).put("initialSourceBytes", sourceBytes.size)
                    .put("initialSourceSha256", sha(sourceBytes)).put("reportedSourceLength", reportedLength)
                    .put("initialCachePayloadBytes", cachedBytes.size)
                    .put("initialCachePayloadSha256", sha(cachedBytes))
                    .put("targetIsSymlink", symlink),
            )
            report.put("fixtureDirectoryName", owned.directory.name)
                .put("providerReportedLength", reportedLength).put("sourceBodyBytes", sourceBytes.size)
                .put("initialCachePayloadBytes", cachedBytes.size).put("intentionalTargetSymlink", symlink)
            block(owned, report)
            assertionsPassed = true
        } catch (error: Throwable) {
            failure = error
        } finally {
            try {
                fixture?.cleanup(report)
                report.put("fixtureCleanupComplete", fixture != null)
            } catch (error: Throwable) {
                cleanupErrors.put(error.javaClass.name)
                if (failure == null) failure = error
            }
            if (idleBefore) {
                try {
                    report.put("idleAfter", NativeDiagnosticIdleGuard.requireIdle(target))
                } catch (error: Throwable) {
                    cleanupErrors.put(error.javaClass.name)
                    if (failure == null) failure = error
                }
            }
            report.put("caseComplete", true).put("testAssertionsPassed", assertionsPassed)
                .put("functionalPassed", assertionsPassed)
                .put("cleanupErrorClasses", cleanupErrors).put("cleanupFailures", cleanupErrors.length())
                .put("passed", failure == null && report.optBoolean("fixtureCleanupComplete"))
            failure?.let { report.put("failureClass", it.javaClass.name) }
            recordCaseEvidence(report)
        }
        failure?.let { error ->
            when (error) {
                is VirtualMachineError -> throw error
                is ThreadDeath -> throw error
                is CancellationException -> throw CancellationException("Owned model cache test cancelled")
                else -> throw AssertionError(
                    "Model cache regression failed (${error.javaClass.simpleName}); details omitted",
                )
            }
        }
    }

    private class Fixture(private val target: Context) {
        private val cache = target.cacheDir.canonicalFile
        private val id = UUID.randomUUID().toString()
        val directory = File(cache, "model-cache-test-$id")
        private val sources = File(directory, "source")
        private val cached = File(directory, "cached")
        private val context = object : ContextWrapper(target) {
            override fun getFilesDir(): File = cached
        }
        private val safCache = TranslationEngineConfig.safCacheDir(context)
        private val source = File(sources, ModelCacheTestDocumentsProvider.MODEL_NAME)
        private val cacheTarget = File(safCache, ModelCacheTestDocumentsProvider.MODEL_NAME)
        private val sentinel = File(directory, "neutral-sentinel.bin")
        private val directories = linkedMapOf<File, StructStat>()
        private var session: ModelCacheTestDocumentsProvider.Session? = null
        private var expectedSource: Node? = null
        private var expectedSentinel: Node? = null
        private var cleanupCache: Node? = null
        private var intentionalLink = false

        fun initialize(sourceBytes: ByteArray, reportedLength: Long, cachedBytes: ByteArray, symlink: Boolean) {
            check(directory.parentFile == cache && directory.canonicalFile == directory)
            for (folder in listOf(directory, sources, cached, safCache)) {
                check(folder.mkdir()) { "Cannot create owned model fixture" }
                Os.chmod(folder.path, OWNER_DIRECTORY)
                directories[folder] = directoryStat(folder)
            }
            writeNew(source, sourceBytes)
            expectedSource = node(source)
            if (symlink) {
                writeNew(sentinel, cachedBytes)
                expectedSentinel = node(sentinel)
                Os.symlink(sentinel.path, cacheTarget.path)
                intentionalLink = true
            } else {
                writeNew(cacheTarget, cachedBytes)
                check(cacheTarget.setLastModified(FIXED_CACHE_MTIME)) { "Cannot fix owned cache mtime" }
            }
            cleanupCache = node(cacheTarget)
            session = ModelCacheTestDocumentsProvider.register(
                target,
                directory,
                id,
                sources,
                cached,
                source,
                reportedLength,
            )
            boundary()
        }

        fun replaceSource(bytes: ByteArray) {
            checkNotNull(session).replaceSource(bytes)
            expectedSource = node(source)
        }

        fun invokePublic(report: JSONObject): Observation {
            boundary()
            val ownedSession = checkNotNull(session)
            val authority = "${target.packageName}.modelcachefixture"
            val roots = context.contentResolver.query(
                DocumentsContract.buildRootsUri(authority),
                arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID),
                null,
                null,
                null,
            )?.use { it.count } ?: error("Cannot inspect owned model provider roots")
            check(roots == 0) { "Owned fixture must not advertise picker roots" }
            val uri = DocumentsContract.buildDocumentUri(authority, id)
            check(DocumentsContract.isDocumentUri(target, uri)) { "Real document URI classification required" }
            val doc = checkNotNull(UniFile.fromUri(target, uri))
            check(doc.name == ModelCacheTestDocumentsProvider.MODEL_NAME && doc.isFile)
            check(doc.length() == ownedSession.reportedLength.get())
            val before = node(cacheTarget)
            val sourceBefore = node(source)
            val sentinelBefore = expectedSentinel?.let { node(sentinel) }
            val opensBefore = ownedSession.openCount.get()
            val queriesBefore = ownedSession.queryCount.get()
            check(sourceBefore == expectedSource)
            report.getJSONObject("fixtureInputs").put("sourceAtCallBytes", sourceBefore.bytes)
                .put("sourceAtCallSha256", sourceBefore.sha256)
            report.put("cachedBefore", before.json()).put("sourceBefore", sourceBefore.json())
                .put("sentinelBefore", sentinelBefore?.json() ?: JSONObject.NULL)
                .put("sameUidDocumentQuerySucceeded", true).put("advertisedPickerRoots", roots)
                .put("actualContentResolverDocumentVerified", true).put("publicCacheCallStarted", true)
            var returned: String? = null
            var failure: Throwable? = null
            try {
                returned = TranslationEngineConfig.ensureLocal(context, doc)
            } catch (error: Throwable) {
                when (error) {
                    is VirtualMachineError -> throw error
                    is ThreadDeath -> throw error
                    is CancellationException -> throw error
                    else -> failure = error
                }
            }
            val after = node(cacheTarget)
            cleanupCache = after
            val sourceAfter = node(source)
            val sentinelAfter = expectedSentinel?.let { node(sentinel) }
            val sourceUnchanged = sourceBefore == sourceAfter && sourceAfter == expectedSource
            val sourceOpens = ownedSession.openCount.get() - opensBefore
            val returnedOwned = returned == cacheTarget.absolutePath
            report.put("cachedAfter", after.json()).put("sourceAfter", sourceAfter.json())
                .put("sentinelAfter", sentinelAfter?.json() ?: JSONObject.NULL)
                .put("sourceUnchangedByProduct", sourceUnchanged).put("sourceOpensByPublicCall", sourceOpens)
                .put("providerQueriesByPublicCall", ownedSession.queryCount.get() - queriesBefore)
                .put("returnedOwnedCachePath", returnedOwned).put("publicCallThrew", failure != null)
                .put("cachedBeforeAfterExact", before == after)
            failure?.let { report.put("publicFailureClass", it.javaClass.name) }
            return Observation(
                before,
                after,
                sentinelBefore,
                sentinelAfter,
                returnedOwned,
                sourceUnchanged,
                sourceOpens,
                failure,
            )
        }

        private fun writeNew(file: File, bytes: ByteArray) {
            check(bytes.size in 1..MAX_FIXTURE_BYTES)
            check(!Files.exists(file.toPath(), NOFOLLOW_LINKS) && file.createNewFile())
            Os.chmod(file.path, OWNER_FILE)
            file.outputStream().use { it.write(bytes) }
            check(node(file).sha256 == sha(bytes))
        }

        private fun boundary() {
            check(directory.parentFile == cache && directory.canonicalFile == directory)
            for ((folder, expected) in directories) {
                check(
                    folder == directory || folder.parentFile == directory ||
                        (folder == safCache && folder.parentFile == cached),
                )
                check(sameIdentity(expected, directoryStat(folder))) { "Owned model directory changed" }
            }
        }

        private fun node(file: File): Node {
            check(file in setOf(source, cacheTarget, sentinel))
            check(file.parentFile in setOf(directory, sources, safCache))
            if (!Files.exists(file.toPath(), NOFOLLOW_LINKS)) return Node("MISSING")
            val stat = Os.lstat(file.path)
            check(stat.st_uid == Process.myUid() && stat.st_nlink == 1L)
            if (OsConstants.S_ISLNK(stat.st_mode)) {
                check(file == cacheTarget && intentionalLink) { "Unexpected fixture symbolic link" }
                check(Os.readlink(file.path) == sentinel.absolutePath)
                return Node("SYMLINK", identity(stat), linkTargetIsOwnedSentinel = true)
            }
            check(OsConstants.S_ISREG(stat.st_mode) && (stat.st_mode and PERMISSION_BITS) == OWNER_FILE)
            check(file.canonicalFile == file && stat.st_size in 0..MAX_FIXTURE_BYTES.toLong())
            val bytes = boundedRead(file)
            val after = Os.lstat(file.path)
            check(sameIdentity(stat, after) && stat.st_size == after.st_size && stat.st_mtime == after.st_mtime)
            check(bytes.size.toLong() == stat.st_size)
            return Node("REGULAR", identity(stat), stat.st_size, sha(bytes))
        }

        fun cleanup(report: JSONObject) {
            try {
                boundary()
                // Validate every child and every protected source before deleting the first item.
                val allowedRoot = setOf(sources, cached) + if (expectedSentinel != null) setOf(sentinel) else emptySet()
                check(checkNotNull(directory.listFiles()).toSet() == allowedRoot)
                check(checkNotNull(sources.listFiles()).toSet() == setOf(source))
                check(checkNotNull(cached.listFiles()).toSet() == setOf(safCache))
                val cacheChildren = checkNotNull(safCache.listFiles()).toSet()
                check(cacheChildren == if (cleanupCache?.kind == "MISSING") emptySet() else setOf(cacheTarget))
                check(node(source) == expectedSource) { "Protected owned source changed" }
                if (expectedSentinel != null) check(node(sentinel) == expectedSentinel) { "Owned sentinel changed" }
                check(node(cacheTarget) == cleanupCache) { "Post-operation cache identity changed" }
                report.put("cleanupCacheObservedPostState", checkNotNull(cleanupCache).json())
                    .put("cleanupDoesNotRestoreOldCache", true)
                if (checkNotNull(cleanupCache).kind != "MISSING") {
                    boundary()
                    check(node(cacheTarget) == cleanupCache)
                    Files.delete(cacheTarget.toPath()) // Unlinks the exact link; never follows its sentinel.
                }
                check(!Files.exists(cacheTarget.toPath(), NOFOLLOW_LINKS))
                if (expectedSentinel != null) {
                    check(node(sentinel) == expectedSentinel)
                    Files.delete(sentinel.toPath())
                }
                check(node(source) == expectedSource)
                Files.delete(source.toPath())
                for ((folder, expected) in directories.entries.toList().asReversed()) {
                    check(sameIdentity(expected, directoryStat(folder)))
                    check(checkNotNull(folder.list()).isEmpty())
                    Files.delete(folder.toPath())
                }
                check(!Files.exists(directory.toPath(), NOFOLLOW_LINKS))
            } finally {
                session?.unregister()
                session = null
            }
        }
    }

    private data class Observation(
        val before: Node,
        val after: Node,
        val sentinelBefore: Node?,
        val sentinelAfter: Node?,
        val returnedOwnedPath: Boolean,
        val sourceUnchanged: Boolean,
        val sourceOpens: Int,
        val failure: Throwable?,
    )

    private data class Node(
        val kind: String,
        val identity: Identity? = null,
        val bytes: Long? = null,
        val sha256: String? = null,
        val linkTargetIsOwnedSentinel: Boolean = false,
    ) {
        fun json(): JSONObject = JSONObject().put("kind", kind)
            .put("identity", identity?.json() ?: JSONObject.NULL).put("bytes", bytes ?: JSONObject.NULL)
            .put("sha256", sha256 ?: JSONObject.NULL).put("linkTargetIsOwnedSentinel", linkTargetIsOwnedSentinel)
    }

    private data class Identity(
        val device: Long,
        val inode: Long,
        val uid: Int,
        val mode: Int,
        val links: Long,
        val mtimeSeconds: Long,
    ) {
        fun json(): JSONObject = JSONObject().put("device", device).put("inode", inode).put("uid", uid)
            .put("mode", mode).put("links", links).put("mtimeSeconds", mtimeSeconds)
    }

    companion object {
        private const val AUDIT_PACKAGE = "app.yomitori.yakuyomi.audit"
        private const val MAX_FIXTURE_BYTES = 4096
        private const val MAX_REPORT_BYTES = 64 * 1024
        private const val OWNER_DIRECTORY = 0x1C0 // 0700
        private const val OWNER_FILE = 0x180 // 0600
        private const val PERMISSION_BITS = 0xFFF
        private const val FIXED_CACHE_MTIME = 1_660_000_000_000L
        private val CASE_IDS = listOf("SAME_SIZE_UPDATE", "SHORT_SOURCE", "IDENTICAL_REUSE", "TARGET_SYMLINK")
        private val caseEvidence = mutableListOf<JSONObject>()

        @BeforeClass
        @JvmStatic
        fun resetEvidence() {
            synchronized(caseEvidence) { caseEvidence.clear() }
        }

        @AfterClass
        @JvmStatic
        fun publishEvidence() {
            val collected = synchronized(caseEvidence) { caseEvidence.toList() }
            val complete = collected.size == CASE_IDS.size &&
                collected.map { it.optString("caseId") }.toSet() == CASE_IDS.toSet()
            val ordered = CASE_IDS.mapNotNull { id -> collected.singleOrNull { it.optString("caseId") == id } }
            val cases = JSONArray().apply { ordered.forEach { put(it) } }
            val cohort = JSONArray().apply {
                ordered.forEach { put(it.optJSONObject("fixtureInputs") ?: JSONObject.NULL) }
            }
            val fixtureInputsComplete = complete && ordered.all {
                val inputs = it.optJSONObject("fixtureInputs")
                inputs != null && inputs.has("sourceAtCallBytes") && inputs.has("sourceAtCallSha256")
            }
            val functionalPassed = complete && ordered.all { it.optBoolean("functionalPassed") }
            val cleanupComplete = complete && ordered.all {
                it.optBoolean("fixtureCleanupComplete") && it.optInt("cleanupFailures", -1) == 0 && it.has("idleAfter")
            }
            val report = JSONObject().put("schemaVersion", 1).put("terminal", true).put("cases", cases)
                .put("expectedCases", CASE_IDS.size).put("observedCases", collected.size)
                .put("fixtureInputsComplete", fixtureInputsComplete)
                .put(
                    "fixtureCohortSha256",
                    if (fixtureInputsComplete) sha(cohort.toString().toByteArray(Charsets.UTF_8)) else JSONObject.NULL,
                )
                .put("functionalPassed", functionalPassed).put("fixtureCleanupComplete", cleanupComplete)
                .put(
                    "collectionPassed",
                    fixtureInputsComplete && ordered.all { it.optBoolean("publicCacheCallStarted") },
                )
                .put("passed", functionalPassed && cleanupComplete)
                .put("nativeModelCalls", 0).put("llmCalls", 0).put("httpCalls", 0)
                .put("zeroCallScope", "owned-public-cache-copy-path-only-not-global-app-traffic")
                .put("settingsWrittenByTest", 0).put("sharedModelWritesByTest", 0).put("processStopCalls", 0)
                .put("realSystemPickerTested", false).put("providerPipeThreads", 0)
                .put("externalUidPermissionProbePerformed", false)
            val encoded = report.toString()
            check(encoded.toByteArray(Charsets.UTF_8).size <= MAX_REPORT_BYTES)
            val evidence = Bundle().apply { putString("modelCacheIntegrityEvidence", encoded) }
            val instrumentation = InstrumentationRegistry.getInstrumentation()
            instrumentation.addResults(evidence)
            instrumentation.sendStatus(2, evidence)
        }

        private fun recordCaseEvidence(report: JSONObject) {
            val encoded = report.toString()
            check(encoded.toByteArray(Charsets.UTF_8).size <= MAX_REPORT_BYTES / 4)
            synchronized(caseEvidence) {
                check(caseEvidence.size < CASE_IDS.size)
                caseEvidence += JSONObject(encoded)
            }
        }

        private fun firstPayload(): ByteArray = ByteArray(256) { (it * 17 + 11).toByte() }
        private fun secondPayload(): ByteArray = ByteArray(256) { (it * 29 + 71).toByte() }
        private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

        private fun directoryStat(file: File): StructStat {
            check(file.canonicalFile == file)
            val stat = Os.lstat(file.path)
            check(OsConstants.S_ISDIR(stat.st_mode) && stat.st_uid == Process.myUid())
            check((stat.st_mode and PERMISSION_BITS) == OWNER_DIRECTORY)
            return stat
        }

        private fun identity(stat: StructStat): Identity = Identity(
            stat.st_dev,
            stat.st_ino,
            stat.st_uid,
            stat.st_mode and PERMISSION_BITS,
            stat.st_nlink,
            stat.st_mtime,
        )

        private fun sameIdentity(a: StructStat, b: StructStat): Boolean =
            a.st_dev == b.st_dev && a.st_ino == b.st_ino && a.st_uid == b.st_uid && a.st_mode == b.st_mode

        private fun boundedRead(file: File): ByteArray {
            val output = ByteArrayOutputStream()
            file.inputStream().use { input ->
                val buffer = ByteArray(512)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    check(count > 0 && output.size() + count <= MAX_FIXTURE_BYTES)
                    output.write(buffer, 0, count)
                }
            }
            return output.toByteArray()
        }
    }
}
