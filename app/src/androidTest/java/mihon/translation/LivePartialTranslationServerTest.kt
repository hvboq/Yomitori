package mihon.translation

import android.content.Context
import android.os.Bundle
import android.os.Process
import android.os.SystemClock
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeoutOrNull
import li.joye.yakuyomi.engine.LlmModels
import li.joye.yakuyomi.engine.LlmProviders
import li.joye.yakuyomi.engine.LlmTranslator
import li.joye.yakuyomi.engine.ModelSource
import li.joye.yakuyomi.engine.Translator
import li.joye.yakuyomi.engine.TranslatorConfig
import okhttp3.OkHttpClient
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.io.FileDescriptor
import java.net.URI
import java.net.URISyntaxException
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.MessageDigest
import java.util.UUID

/** Explicit server opt-in. Native OCR uses a neutral fixture with one forced first-pass blank. */
@RunWith(AndroidJUnit4::class)
class LivePartialTranslationServerTest {
    @Test
    fun realServerResumesOnlyNewGroupsAndKeepsSuccessfulTargetsAndOriginal() = runBlocking<Unit> {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val arguments = InstrumentationRegistry.getArguments()
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(arguments.getString("livePartialTranslation") == "true") { "EXPLICIT_LIVE_PARTIAL_OPT_IN_REQUIRED" }
        check(arguments.getString("configureTranslation") in listOf(null, "false")) { "CONFIGURATION_WRITES_FORBIDDEN" }
        val runId = arguments.getString("livePartialTranslationRunId").orEmpty()
        check(
            runId.matches(Regex("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")) &&
                UUID.fromString(runId).toString() == runId,
        ) { "CANONICAL_RUN_ID_REQUIRED" }
        val base = arguments.getString("liveTranslationBase").orEmpty()
        val model = arguments.getString("liveTranslationModel").orEmpty()
        val uri = try {
            URI(base).parseServerAuthority()
        } catch (_: URISyntaxException) {
            null
        }
        check(
            base.isNotBlank() && base.length <= 2048 && base.none { it.isISOControl() || it.isWhitespace() } &&
                uri != null && uri.scheme in setOf("http", "https") && !uri.host.isNullOrBlank() &&
                uri.rawUserInfo == null && uri.rawQuery == null && uri.rawFragment == null &&
                (uri.port == -1 || uri.port in 1..65535) &&
                uri.path.none(Char::isISOControl),
        ) { "CLEAN_HTTP_SERVER_BASE_REQUIRED" }
        check(model.isNotBlank() && model.length <= 256 && model.none(Char::isISOControl)) { "BOUNDED_MODEL_REQUIRED" }
        val exportArgument = arguments.getString("exportReleasePartial")
        check(exportArgument in listOf(null, "true", "false")) { "EXPLICIT_EXPORT_BOOLEAN_REQUIRED" }
        val exportPending = exportArgument == "true"
        val owner = LivePartialReportOwner.create(context, runId)
        val report = JSONObject().put("schema", 1).put("runId", runId).put("passed", false).put("finalized", false)
            .put("nativeOcr", true).put("externalServer", true).put("forcedFirstPassBlank", true)
            .put("actualReaderActivity", false).put("httpRetryCountMeasured", false).put("userSettingsChanged", false)
            .put("apiKeyUsed", false)
            .put("pendingExportRequested", exportPending).put("logicalTranslationBatches", 0)
        val batchSizes = mutableListOf<Int>()
        val requestMs = mutableListOf<Long>()
        var completed = false
        var failure: Throwable? = null
        try {
            owner.checkpoint(report)
            val preset = LlmProviders.byId("custom")
            val models = LlmModels.list(LlmProviders.modelsUrlOf(preset, base), ModelSource.OPENAI, "")
            assertTrue("The selected model must be discoverable", models.any { it.id == model })
            report.put("modelCount", models.size)
            owner.checkpoint(report)
            val delegate = LlmTranslator(
                "",
                TranslatorConfig(
                    provider = "custom",
                    apiBase = LlmProviders.chatUrlOf(preset, base),
                    model = model,
                    fromLangName = "Japanese",
                    toLangName = "Korean",
                    sampleSource = "",
                    sampleTarget = "",
                ),
            )
            delegate.use { owned ->
                val probe = object : Translator {
                    override val translationContext get() = owned.translationContext
                    override suspend fun translate(queries: List<String>): List<String> {
                        batchSizes += queries.size
                        report.put("logicalTranslationBatches", batchSizes.size)
                        owner.checkpoint(report)
                        val started = SystemClock.elapsedRealtime()
                        val result = try {
                            owned.translateDetailed(queries)
                        } finally {
                            requestMs += SystemClock.elapsedRealtime() - started
                        }
                        check(result.error == null) { "LIVE_TRANSLATION_CALL_FAILED" }
                        val targets = result.translations
                        assertEquals(queries.size, targets.size)
                        assertTrue(
                            "Every fixture region should have Korean output",
                            targets.all {
                                Regex("[가-힣]").containsMatchIn(it)
                            },
                        )
                        return targets
                    }
                }
                val started = SystemClock.elapsedRealtime()
                val exportedPending = PartialOcrIntegrationTest().use { fixture ->
                    fixture.verifyLiveStoredLifecycle(probe, exportPending) { batchSizes.size }
                }
                assertEquals("First partial and pending-only resume each use one logical batch", 2, batchSizes.size)
                report.put("totalWallMs", SystemClock.elapsedRealtime() - started)
                    .put("successfulTargetsPreserved", true).put("originalBytesPreserved", true)
                    .put("savedActualContextPreserved", true)
                if (exportPending) report.put("pendingExport", requireNotNull(exportedPending))
                owner.checkpoint(report)
            }
            report.put("ownedDelegateAfterClose", requireOwnedDelegateClosed(delegate))
            completed = true
        } catch (caught: Throwable) {
            failure = caught
            report.put("failureClass", caught.javaClass.name)
            throw caught
        } finally {
            report.put("passed", completed && failure == null).put("finalized", true)
                .put("logicalTranslationBatches", batchSizes.size).put("regionsPerBatch", JSONArray(batchSizes))
                .put("requestWallMs", JSONArray(requestMs))
            try {
                val receipt = owner.checkpoint(report)
                instrumentation.sendStatus(
                    2,
                    Bundle().apply {
                        putString(
                            "livePartialTranslationEvidence",
                            JSONObject().put("schema", 1).put("runId", runId)
                                .put("passed", completed && failure == null).put("finalized", true)
                                .put("reportBytes", receipt.bytes).put("reportSha256", receipt.sha256)
                                .put("ownerOnly", true).toString(),
                        )
                    },
                )
            } catch (checkpoint: Throwable) {
                val original = failure
                if (original == null) throw checkpoint
                if (checkpoint !== original) original.addSuppressed(checkpoint)
            }
        }
    }

    private suspend fun requireOwnedDelegateClosed(delegate: LlmTranslator): JSONObject {
        val client = LlmTranslator::class.java.getDeclaredField("client").apply { isAccessible = true }
            .get(delegate) as OkHttpClient
        val dispatcher = client.dispatcher
        val executor = dispatcher.executorService
        val closed = withTimeoutOrNull(5_000) {
            while (dispatcher.queuedCallsCount() != 0 || dispatcher.runningCallsCount() != 0 ||
                client.connectionPool.connectionCount() != 0 || !executor.isShutdown || dispatcher.idleCallback != null
            ) {
                delay(10)
            }
            true
        }
        check(closed == true) { "OWNED_PARTIAL_LLM_CLOSE_NOT_OBSERVED" }
        return JSONObject().put("queuedCalls", dispatcher.queuedCallsCount())
            .put("runningCalls", dispatcher.runningCallsCount())
            .put("poolConnections", client.connectionPool.connectionCount())
            .put("executorShutdown", executor.isShutdown).put("executorTerminatedObserved", executor.isTerminated)
            .put("idleCallbackReleased", dispatcher.idleCallback == null)
            .put("executorObservedAfterTwoRealLogicalBatches", true)
    }
}

private data class LivePartialReportReceipt(val bytes: Int, val sha256: String)

private class LivePartialReportOwner private constructor(
    private val cache: File,
    private val cacheIdentity: StructStat,
    private val directory: File,
    private val directoryIdentity: StructStat,
    private val file: File,
    private val fileIdentity: StructStat,
) {
    fun checkpoint(report: JSONObject): LivePartialReportReceipt {
        boundary()
        report.put(
            "privateOwnership",
            JSONObject().put("directory", identity(directoryIdentity))
                .put("result", identity(fileIdentity)),
        )
        val bytes = report.toString().toByteArray(Charsets.UTF_8)
        check(bytes.size in 1..65_536) { "BOUNDED_PRIVATE_REPORT_REQUIRED" }
        val fd = Os.open(file.path, OsConstants.O_WRONLY or OsConstants.O_NOFOLLOW, 0)
        var failure: Throwable? = null
        try {
            regular(Os.fstat(fd))
            boundary()
            Os.ftruncate(fd, 0L)
            var offset = 0
            while (offset < bytes.size) {
                val count = Os.write(fd, bytes, offset, minOf(16_384, bytes.size - offset))
                check(count > 0 && count <= bytes.size - offset)
                offset += count
            }
            Os.fsync(fd)
            regular(Os.fstat(fd))
            check(Os.fstat(fd).st_size == bytes.size.toLong())
        } catch (caught: Throwable) {
            failure = caught
            throw caught
        } finally {
            closeLivePartialDescriptor(fd, failure)
        }
        boundary()
        check(Os.lstat(file.path).st_size == bytes.size.toLong())
        return LivePartialReportReceipt(
            bytes.size,
            MessageDigest.getInstance("SHA-256").digest(bytes)
                .joinToString("") { "%02x".format(it.toInt() and 255) },
        )
    }

    private fun boundary() {
        check(cache.canonicalFile == cache && directory.parentFile == cache && directory.canonicalFile == directory)
        val currentCache = Os.lstat(cache.path)
        check(
            OsConstants.S_ISDIR(currentCache.st_mode) && currentCache.st_uid == Process.myUid() &&
                currentCache.st_dev == cacheIdentity.st_dev && currentCache.st_ino == cacheIdentity.st_ino,
        )
        val currentDirectory = Os.lstat(directory.path)
        check(
            OsConstants.S_ISDIR(currentDirectory.st_mode) && currentDirectory.st_uid == Process.myUid() &&
                currentDirectory.st_dev == directoryIdentity.st_dev &&
                currentDirectory.st_ino == directoryIdentity.st_ino &&
                currentDirectory.st_mode and 0x1FF == 0x1C0,
        )
        check(file.parentFile == directory && file.canonicalFile == file)
        check(checkNotNull(directory.list()).toList() == listOf("result.json"))
        regular(Os.lstat(file.path))
    }

    private fun regular(stat: StructStat) {
        check(
            OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == Process.myUid() && stat.st_nlink == 1L &&
                stat.st_mode and 0x1FF == 0x180 && stat.st_dev == fileIdentity.st_dev &&
                stat.st_ino == fileIdentity.st_ino,
        )
    }

    private fun identity(stat: StructStat): JSONObject = JSONObject().put("device", stat.st_dev)
        .put("inode", stat.st_ino)
        .put("uid", stat.st_uid).put("gid", stat.st_gid).put("permissionsLow0777", stat.st_mode and 0x1FF)
        .put("links", stat.st_nlink).put("regular", OsConstants.S_ISREG(stat.st_mode))

    companion object {
        fun create(context: Context, runId: String): LivePartialReportOwner {
            val cache = context.cacheDir.canonicalFile
            val cacheIdentity = Os.lstat(cache.path)
            check(OsConstants.S_ISDIR(cacheIdentity.st_mode) && cacheIdentity.st_uid == Process.myUid())
            val directory = File(cache, "live-partial-server-$runId")
            check(
                directory.parentFile == cache && directory.canonicalFile == directory &&
                    !Files.exists(directory.toPath(), NOFOLLOW_LINKS),
            )
            Os.mkdir(directory.path, 0x1C0) // 0700; keep any inherited setgid bit.
            val directoryIdentity = Os.lstat(directory.path)
            check(
                OsConstants.S_ISDIR(directoryIdentity.st_mode) && directoryIdentity.st_uid == Process.myUid() &&
                    directoryIdentity.st_dev == cacheIdentity.st_dev && directoryIdentity.st_mode and 0x1FF == 0x1C0,
            )
            val file = File(directory, "result.json")
            val fd = Os.open(
                file.path,
                OsConstants.O_WRONLY or OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW,
                0x180,
            )
            var failure: Throwable? = null
            val fileIdentity = try {
                Os.fstat(fd).also { stat ->
                    check(
                        OsConstants.S_ISREG(stat.st_mode) && stat.st_uid == Process.myUid() && stat.st_nlink == 1L &&
                            stat.st_mode and 0x1FF == 0x180 && stat.st_dev == directoryIdentity.st_dev,
                    )
                }
            } catch (caught: Throwable) {
                failure = caught
                throw caught
            } finally {
                closeLivePartialDescriptor(fd, failure)
            }
            val owner = LivePartialReportOwner(cache, cacheIdentity, directory, directoryIdentity, file, fileIdentity)
            owner.boundary()
            return owner
        }
    }
}

private fun closeLivePartialDescriptor(fd: FileDescriptor, failure: Throwable?) {
    try {
        Os.close(fd)
    } catch (close: Throwable) {
        if (failure == null) throw close
        if (close !== failure) failure.addSuppressed(close)
    }
}
