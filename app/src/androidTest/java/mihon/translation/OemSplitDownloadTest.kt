package mihon.translation

import android.content.Intent
import android.os.Bundle
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import mihon.testprovider.HitomiOemPickerActivity
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Public download through the external storage provider, with synthetic loopback input. */
@RunWith(AndroidJUnit4::class)
class OemSplitDownloadTest {
    @Test(timeout = 300_000)
    fun neutralTallDownloadPublishesToOemTreeAndDecodesInReader(): Unit = runBlocking {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        val context = instrumentation.targetContext
        val args = InstrumentationRegistry.getArguments()
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "ISOLATED_AUDIT_REQUIRED" }
        check(args.getString("oemSplitDownload") == "true") { "OEM_SPLIT_EXPLICIT_OPT_IN_REQUIRED" }
        val archiveArgument = args.getString("oemSplitArchive")
        check(archiveArgument == null || archiveArgument in setOf("false", "true"))
        val archive = archiveArgument == "true"
        val runId = checkNotNull(args.getString("oemSplitRunId"))
        val uuid = UUID.fromString(runId)
        check(uuid.toString() == runId) { "OEM_SPLIT_CANONICAL_UUID_REQUIRED" }
        NativeDiagnosticIdleGuard.requireIdle(context)

        val cacheRoot = context.cacheDir.canonicalFile
        val ledgerRoot = File(cacheRoot, "oem-split-$uuid").apply { check(mkdir() && canonicalFile == absoluteFile) }
        val marker = File(ledgerRoot, "owned-tree-ledger.json")
        val tree = HitomiOemTree(context, uuid, marker)
        val session = HitomiOemPickerActivity.Session(uuid, tree.initialPickerUri)
        var prewarm: HitomiOemPrewarmLease? = null
        var scenario: ActivityScenario<HitomiOemPickerActivity>? = null
        var installed = false
        var fixture: DownloaderEndToEndFixture? = null
        var failure: Throwable? = null
        try {
            prewarm = HitomiOemPrewarmLease()
            HitomiOemPickerActivity.install(session)
            installed = true
            scenario = ActivityScenario.launch<HitomiOemPickerActivity>(
                Intent(context, HitomiOemPickerActivity::class.java)
                    .putExtra(HitomiOemPickerActivity.EXTRA_SESSION, runId),
            )
            emit("awaitingPicker", JSONObject().put("ownedRootName", session.folderName))
            val result = withTimeout(150_000) { session.result.await() }
            tree.accept(result.uri, result.flags)
            checkNotNull(scenario).close()
            scenario = null
            checkNotNull(prewarm).awaitHostBackground()
            emit("exactPersistedGrantAccepted")

            val owned = DownloaderEndToEndFixture(context, archive = archive, oemTree = tree)
            fixture = owned
            owned.prepare()
            owned.downloadAndRead()
        } catch (error: Throwable) {
            failure = error
        } finally {
            withContext(NonCancellable) {
                suspend fun cleanup(action: suspend () -> Unit): Boolean = try {
                    action()
                    true
                } catch (error: Throwable) {
                    val original = failure
                    if (original == null) failure = error else original.addSuppressed(error)
                    false
                }
                val pickerClosed = cleanup { scenario?.close() }
                val hostStopped = cleanup { prewarm?.awaitHostBackground() }
                val writersStopped = cleanup { fixture?.close() }
                if (pickerClosed && hostStopped && writersStopped) {
                    cleanup { tree.cleanup() }
                }
                if (installed) cleanup { HitomiOemPickerActivity.uninstall(session) }
                if (hostStopped) cleanup { prewarm?.restore() }
                if (tree.released) {
                    cleanup {
                        check(ledgerRoot.parentFile.canonicalFile == cacheRoot)
                        check(ledgerRoot.canonicalFile == ledgerRoot)
                        check(ledgerRoot.listFiles()?.all { it == marker && it.canonicalFile == it } == true)
                        if (marker.exists()) check(marker.delete())
                        check(ledgerRoot.delete())
                    }
                }
                cleanup { NativeDiagnosticIdleGuard.requireIdle(context) }
            }
        }
        failure?.let { throw it }
        check(tree.strictRootEmptyBeforeExactGrantRelease && tree.priorPersistedGrantsEqualAfterRelease)
        val evidence = checkNotNull(fixture).oemEvidence().put("exactGrantReleased", true)
            .put("ownedUuidTreeEmpty", true).put("preexistingGrantsRestored", true)
        emit("complete", evidence)
    }

    private fun emit(phase: String, evidence: JSONObject = JSONObject()) {
        InstrumentationRegistry.getInstrumentation().sendStatus(
            2,
            Bundle().apply { putString("oemSplitDownloadEvidence", evidence.put("phase", phase).toString()) },
        )
    }
}
