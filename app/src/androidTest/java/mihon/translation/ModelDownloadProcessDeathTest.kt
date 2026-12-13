package mihon.translation

import android.os.Process
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import eu.kanade.tachiyomi.data.translation.ModelDownloadManager
import kotlinx.coroutines.runBlocking
import li.joye.yakuyomi.engine.ModelDownloader
import mihon.translation.ModelDownloadPublicationTest.Companion.detectorNames
import mihon.translation.ModelDownloadPublicationTest.Companion.detectorRoles
import mihon.translation.ModelDownloadPublicationTest.Companion.oldBin
import mihon.translation.ModelDownloadPublicationTest.Companion.oldParam
import mihon.translation.ModelDownloadPublicationTest.Fixture
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.UUID

/** Two host-selected runs use the same isolated cache directory across a real process death. */
@RunWith(AndroidJUnit4::class)
class ModelDownloadProcessDeathTest {
    private val args get() = InstrumentationRegistry.getArguments()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    private fun root(): File {
        check(args.getString("modelDownloadProcessDeath") == "true")
        NativeDiagnosticIdleGuard.requireIdle(context)
        val uuid = checkNotNull(args.getString("runUuid"))
        require(UUID.fromString(uuid).toString() == uuid)
        val root = File(context.cacheDir.canonicalFile, "model-pair-death-$uuid")
        check(root == root.canonicalFile)
        return root
    }

    private fun processIdentity(): String {
        val start = File("/proc/self/stat").readText().substringAfterLast(") ").split(' ')[19].toLong()
        return "${Process.myUid()} ${Process.myPid()} $start"
    }

    @Test(timeout = 30_000)
    fun interruptSecondTransfer() = interrupt("transfer")

    @Test(timeout = 30_000)
    fun interruptAfterBinPublication() = interrupt("publication")

    private fun interrupt(cut: String): Unit = runBlocking {
        val root = root()
        check(root.mkdir())
        fun stop() {
            File(root, "interrupted").outputStream().use {
                it.write("${root.name} ${processIdentity()} $cut".toByteArray())
                it.fd.sync()
            }
            Process.killProcess(Process.myPid())
            error("Audit process survived its own kill")
        }
        val fixture = Fixture(
            context,
            root,
            detectorRoles,
            detectorNames,
            onBinRequest = { if (cut == "transfer") stop() },
            onBinPublished = { if (cut == "publication") stop() },
        )
        try {
            fixture.installOldDetector()
            fixture.download()
            error("Requested update boundary was never reached")
        } finally {
            fixture.close()
        }
    }

    @Test(timeout = 30_000)
    fun resolveAndRetryAfterRestart(): Unit = runBlocking {
        val root = root()
        val marker = File(root, "interrupted")
        check(marker == marker.canonicalFile && marker.isFile && marker.length() in 1..160)
        check(ModelDownloader.sha256(marker) == args.getString("markerSha256"))
        val (name, uid, pid, start, cut) = marker.readText().split(' ')
        check(name == root.name && uid.toInt() == Process.myUid())
        check("$uid $pid $start" != processIdentity())
        val fixture = Fixture(context, root, detectorRoles, detectorNames, reopen = true)
        try {
            when (cut) {
                "transfer" -> fixture.assertDetector(oldParam, oldBin)
                "publication" -> {
                    check(fixture.contents[1].contentEquals(fixture.file(1).readBytes()))
                    if (fixture.file(0).exists()) fixture.assertDetector(fixture.contents[0], fixture.contents[1])
                }
                else -> error("Unknown update boundary")
            }
            check(fixture.download() is ModelDownloadManager.State.Done)
            fixture.assertDetector(fixture.contents[0], fixture.contents[1])
            NativeDiagnosticIdleGuard.requireIdle(context)
        } finally {
            fixture.close()
            check(root.deleteRecursively() && !root.exists())
        }
    }
}
