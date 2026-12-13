package mihon.translation

import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.provider.DocumentsContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.translation.LocalChapterStorage
import eu.kanade.tachiyomi.data.translation.OcrProgressCodec
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.PartialPageStore
import eu.kanade.tachiyomi.ui.main.MainActivity
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import li.joye.yakuyomi.engine.OcrLineProgress
import li.joye.yakuyomi.engine.PageProgress
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RegionProgress
import li.joye.yakuyomi.engine.RegionState
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** An external host kills the isolated audit process after its verified WIP reaches disk. */
@RunWith(AndroidJUnit4::class)
class PartialJournalInterruptionTest {
    private val inst = InstrumentationRegistry.getInstrumentation()
    private val args = InstrumentationRegistry.getArguments()
    private val context get() = inst.targetContext
    private val pageName = "001.png"

    private fun directory(): File {
        val id = args.getString("journalRecoveryUuid")
        assumeTrue(id != null)
        check(context.packageName == "app.yomitori.yakuyomi.audit")
        require(UUID.fromString(id).toString() == id)
        return File(context.filesDir.canonicalFile, "journal-recovery-$id").also {
            check(it.canonicalFile == it && it.parentFile == context.filesDir.canonicalFile)
        }
    }

    private fun png(color: Int): ByteArray {
        val image = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
        try {
            image.eraseColor(color)
            return ByteArrayOutputStream().use {
                check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally {
            image.recycle()
        }
    }

    private fun startTicks(): String = File("/proc/self/stat").readText().substringAfterLast(") ").split(' ')[19]

    private val useSaf: Boolean
        get() = when (args.getString("journalRecoveryStorage")) {
            null, "private" -> false
            "saf" -> true
            else -> error("Unknown journal recovery storage")
        }

    private fun treeUri(dir: File) = DocumentsContract.buildTreeDocumentUri(
        "com.android.externalstorage.documents",
        "primary:Download/${dir.name}",
    )

    private fun selectTree(dir: File) {
        val tree = treeUri(dir)
        val resolver = context.contentResolver
        check(resolver.persistedUriPermissions.none { it.uri == tree })
        val initial = DocumentsContract.buildDocumentUri(tree.authority, DocumentsContract.getTreeDocumentId(tree))
        val result = CompletableDeferred<Uri?>()
        ActivityScenario.launch<MainActivity>(Intent(context, MainActivity::class.java)).use { scenario ->
            scenario.onActivity { activity ->
                activity.activityResultRegistry.register(dir.name, ActivityResultContracts.OpenDocumentTree()) {
                    result.complete(it)
                }.launch(initial)
            }
            check(runBlocking { withTimeout(90_000) { result.await() } } == tree)
            resolver.takePersistableUriPermission(
                tree,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
        }
    }

    private fun chapter(dir: File): UniFile {
        if (!useSaf) return checkNotNull(UniFile.fromFile(dir))
        val tree = treeUri(dir)
        check(
            context.contentResolver.persistedUriPermissions.single { it.uri == tree }.let {
                it.isReadPermission &&
                    it.isWritePermission
            },
        )
        return checkNotNull(UniFile.fromUri(context, tree)).also {
            check(
                it.isDirectory &&
                    it.uri ==
                    DocumentsContract.buildDocumentUriUsingTree(tree, DocumentsContract.getTreeDocumentId(tree)),
            )
        }
    }

    private fun UniFile.bytes() = openInputStream().use { it.readBytes() }

    private fun UniFile.create(name: String, bytes: ByteArray) = checkNotNull(createFile(name)).also { file ->
        check(file.name == name)
        file.openOutputStream().use { it.write(bytes) }
        check(file.bytes().contentEquals(bytes))
    }

    @Test
    fun pauseAfterVerifiedJournalMarker() {
        val dir = directory()
        val mode = args.getString("journalRecoveryCase")
        require(mode in setOf("untouched", "external", "legacy", "externalWrite", "tornWrite"))
        check(dir.mkdir())
        if (useSaf) selectTree(dir)
        val chapter = chapter(dir)
        check(checkNotNull(chapter.listFiles()).isEmpty())
        val materials = checkNotNull(chapter.createDirectory(".yakuyomi"))
        check(materials.name == ".yakuyomi")
        val source = png(Color.WHITE)
        val display = png(Color.BLUE)
        val other = png(Color.RED)
        val candidate = if (mode == "untouched" || mode == "external") display else png(Color.GREEN)
        val page = chapter.create(pageName, source)
        materials.create("001.orig.png", source)
        File(dir, "external.fixture").writeBytes(other)
        val original = PartialPageStore.Original("001.orig.png", PartialPageStore.sha256(source), source.size.toLong())
        val quad = listOf(Pt(2f, 2f), Pt(16f, 2f), Pt(16f, 10f), Pt(2f, 10f))
        val region = RegionProgress(
            0,
            RegionState.OCR_PENDING,
            listOf(OcrLineProgress(quad, 0.9f, "h", "")),
            "h",
            cx = 9f,
            cy = 6f,
            boxW = 14f,
            boxH = 8f,
        )
        val translated = region.copy(
            state = RegionState.TRANSLATED,
            lines = listOf(region.lines.single().copy(text = "A")),
            translatedText = "가",
        )
        val line = region.lines.single().copy(quad = quad.map { Pt(it.x, it.y + 12f) })
        val secondLine = line.copy(quad = line.quad.map { Pt(it.x + 14f, it.y) })
        val pending = region.copy(id = 1, lines = listOf(line, secondLine), cx = 16f, cy = 18f, boxW = 28f)
        val progress = OcrProgressCodec.encode(PageProgress(32, 32, listOf(translated, pending)))
        val attempted = pending.copy(lines = listOf(line.copy(text = "B"), secondLine))
        val nextProgress = OcrProgressCodec.encode(PageProgress(32, 32, listOf(translated, attempted)))
        val journal = PartialPageStore.forUniFile(context, chapter, materials)
        val mask = png(Color.BLACK)
        val prior = journal.commit(pageName, original, 32, 32, progress, display, mask, null, false)
        if (!useSaf) check(File(dir, pageName).setLastModified(1_600_000_000_000L))
        val previousMtime = page.lastModified()
        journal.commit(pageName, original, 32, 32, nextProgress, candidate, mask, prior.revision, false) {
            val marker = materials.listFiles()?.singleOrNull { it.name?.endsWith(".wip") == true }
            if (marker != null && mode == "tornWrite") {
                check(page.bytes().contentEquals(display))
                // Seed the prefix through the same truncating provider stream the journal uses.
                checkNotNull(LocalChapterStorage.openTruncatingOutputStream(context, chapter, page, pageName))
                    .use { it.write(candidate, 0, candidate.size / 2) }
            }
            val visible = if (mode == "tornWrite") candidate.copyOf(candidate.size / 2) else candidate
            if (marker != null && page.bytes().contentEquals(visible)) {
                val ledger = JSONObject().put(
                    "uuid",
                    args.getString("journalRecoveryUuid"),
                ).put("case", mode).put("saf", useSaf)
                    .put("pid", Process.myPid()).put("startTicks", startTicks()).put("priorRevision", prior.revision)
                    .put("source", original.sha256).put("display", prior.outputSha256).put("mtime", previousMtime)
                    .put(
                        "external",
                        PartialPageStore.sha256(other),
                    ).put("candidate", PartialPageStore.sha256(candidate))
                    .put("marker", marker.name).put("markerSha256", PartialPageStore.sha256(marker.bytes()))
                if (mode ==
                    "tornWrite"
                ) {
                    ledger.put("prefix", PartialPageStore.sha256(candidate.copyOf(candidate.size / 2)))
                }
                val bytes = ledger.toString().toByteArray()
                File(dir, "ledger.json").outputStream().use {
                    it.write(bytes)
                    it.fd.sync()
                }
                inst.sendStatus(
                    2,
                    Bundle().apply {
                        putString("verifiedJournalLedger", PartialPageStore.sha256(bytes))
                    },
                )
                CountDownLatch(1).await(120, TimeUnit.SECONDS)
                error("Host did not stop the prepared process")
            }
        }
        error("Journal passed the interruption point")
    }

    @Test
    fun recoverInNewProcess(): Unit = runBlocking {
        val dir = directory()
        val bytes = File(dir, "ledger.json").readBytes()
        check(PartialPageStore.sha256(bytes) == args.getString("journalRecoveryLedger"))
        val ledger = JSONObject(bytes.decodeToString())
        check(ledger.getString("uuid") == args.getString("journalRecoveryUuid"))
        check(Process.myPid() != ledger.getInt("pid") && startTicks() != ledger.getString("startTicks"))
        check(ledger.optBoolean("saf") == useSaf)
        val chapter = chapter(dir)
        val material = checkNotNull(chapter.findFile(".yakuyomi"))
        val marker = checkNotNull(material.listFiles()?.single { it.name?.endsWith(".wip") == true })
        check(
            marker.name == ledger.getString("marker") &&
                PartialPageStore.sha256(marker.bytes()) == ledger.getString("markerSha256"),
        )
        val page = checkNotNull(chapter.findFile(pageName))
        val mode = ledger.getString("case")
        val external = mode == "external" || mode == "externalWrite"
        val before = page.bytes()
        val mtime = page.lastModified()
        val expected = when {
            external -> "external"
            mode == "tornWrite" -> "prefix"
            else -> "candidate"
        }
        check(PartialPageStore.sha256(before) == ledger.getString(expected))
        val journal = PartialPageStore.forUniFile(context, chapter, material)
        val translator = PageTranslator(context)
        if (external) {
            val refused = runCatching { journal.load(pageName) }.exceptionOrNull()
            check(page.bytes().contentEquals(before)) { "Recovery overwrote the external replacement" }
            check(refused is IOException && material.findFile(ledger.getString("marker")) != null)
            check(!translator.reRenderPage(chapter, pageName, "original"))
            check(
                page.bytes().contentEquals(before) && page.lastModified() == mtime &&
                    material.findFile(ledger.getString("marker")) != null,
            )
            check(!translator.isPageTranslated(chapter, pageName))
        } else {
            val previous = checkNotNull(journal.load(pageName))
            check(
                previous.revision == ledger.getString("priorRevision") && !previous.complete &&
                    material.findFile(ledger.getString("marker")) == null,
            )
            check(PartialPageStore.sha256(page.bytes()) == ledger.getString("display"))
            if (mode ==
                "untouched"
            ) {
                check(checkNotNull(chapter.findFile(pageName)).lastModified() == ledger.getLong("mtime"))
            }
            check(translator.reRenderPage(chapter, pageName, "original"))
            check(PartialPageStore.sha256(page.bytes()) == ledger.getString("source"))
            val reset = checkNotNull(journal.load(pageName))
            check(
                !reset.complete && reset.baseRevision == previous.revision &&
                    reset.progressPayload == previous.progressPayload,
            )
        }
        check(
            PartialPageStore.sha256(checkNotNull(material.findFile("001.orig.png")).bytes()) ==
                ledger.getString("source"),
        )
        inst.sendStatus(
            2,
            Bundle().apply {
                putString("journalRecoveredCase", mode)
                putString("journalRecoveryPid", Process.myPid().toString())
                putString("journalRecoveryStartTicks", startTicks())
                putString("journalRecoveryPageSha256", PartialPageStore.sha256(page.bytes()))
            },
        )
        if (useSaf) {
            val tree = treeUri(dir)
            context.contentResolver.releasePersistableUriPermission(
                tree,
                Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
            )
            check(context.contentResolver.persistedUriPermissions.none { it.uri == tree })
        }
        check(dir.deleteRecursively())
    }
}
