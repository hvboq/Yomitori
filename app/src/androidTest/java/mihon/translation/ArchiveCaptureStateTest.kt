package mihon.translation

import android.graphics.Color
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.translation.CapturedSourceStore
import eu.kanade.tachiyomi.data.translation.CapturedSourceUniFileIo
import eu.kanade.tachiyomi.data.translation.CompletionManifestCodec
import eu.kanade.tachiyomi.data.translation.OriginalMaterial
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream

@RunWith(AndroidJUnit4::class)
class ArchiveCaptureStateTest {
    @Test(timeout = 120_000)
    fun chapterStatusRequiresSettledCaptureAndQueueRecoversTheOriginal(): Unit = runBlocking {
        val inspectBadge = InstrumentationRegistry.getArguments().getString("chapterBadgeAudit") == "true"
        withTranslationFailureFixture(chapterList = inspectBadge) { f ->
            val dir = requireNotNull(f.page.parentFile)
            val material = File(dir, ".yakuyomi").apply { check(mkdir()) }
            val sourceName = OriginalMaterial.exactName(f.page.name)
            val oldSource = failureEncoded(Color.BLACK)
            val displayed = f.page.readBytes()
            val next = failureEncoded(Color.GREEN)
            val original = File(material, sourceName).apply { writeBytes(oldSource) }
            val manifest = File(dir, CompletionManifestCodec.PRIMARY)
            manifest.writeBytes(CompletionManifestCodec.encode(setOf(f.page.name)))
            val archive = File(dir.parentFile, dir.name + ".cbz")
            fun pack(output: File, include: (File) -> Boolean = { true }) {
                ZipOutputStream(output.outputStream()).use { zip ->
                    dir.walkTopDown().filter { it.isFile && include(it) }.forEach {
                        zip.putNextEntry(ZipEntry(it.relativeTo(dir).invariantSeparatorsPath))
                        it.inputStream().use { input -> input.copyTo(zip) }
                        zip.closeEntry()
                    }
                }
            }
            fun backups() = requireNotNull(archive.parentFile!!.listFiles()).filter {
                it.name.startsWith(archive.name + ".yomitori-original-") && it.name.endsWith(".bak")
            }
            val report = JSONObject()
            val store = CapturedSourceStore(
                CapturedSourceUniFileIo(
                    f.context,
                    f.chapterFile,
                    requireNotNull(f.chapterFile.findFile(material.name)),
                ),
            )
            val probe = File(f.context.cacheDir, "probe.cbz")
            fun probeStatus() = f.translator.isArchiveTranslated(requireNotNull(UniFile.fromFile(probe)))
            store.replace(f.page.name, next, setOf(sourceName), previousComplete = true, setComplete = { complete ->
                check(!complete && store.pendingPages() == setOf(f.page.name))
                check(f.page.readBytes().contentEquals(next) && original.readBytes().contentEquals(next))
                report.put("loosePending", f.manager.chapterDiskInfo(f.manga, f.chapter).translated)
                pack(archive)
                pack(probe) { !it.name.endsWith(".pending") }
                report.put("prepareOnly", probeStatus())
                pack(probe) { !it.name.endsWith(".prepare") }
                report.put("orphanPending", probeStatus())
                manifest.writeBytes(CompletionManifestCodec.encode(emptySet()))
            })
            check(store.pendingPages().isEmpty())
            manifest.writeBytes(CompletionManifestCodec.encode(setOf(f.page.name)))
            pack(probe)
            report.put("committedWithCompleteManifest", probeStatus())
            File(dir, "png").writeText("metadata")
            pack(probe)
            report.put("dotlessMetadata", probeStatus())
            Files.move(dir.toPath(), File(f.context.cacheDir, "held").toPath())
            val pendingBytes = archive.readBytes()
            report.put("archivePending", f.manager.isTranslated(f.manga, f.chapter))
                .put("chapterRowPending", f.manager.chapterDiskInfo(f.manga, f.chapter).translated)
                .put("statusPreservedArchive", archive.readBytes().contentEquals(pendingBytes) && backups().isEmpty())
            emitOnlineReaderFlow("archiveCaptureState", report)
            if (inspectBadge) {
                f.withDownloadedChapter(archive) { exerciseChapterBadge(f, report) }
            } else {
                f.manager.translate(f.manga, listOf(f.chapter), method = FAILURE_METHOD)
            }
            failureAwait {
                f.manager.queueState.value.isEmpty() ||
                    f.manager.queueState.value.any { it.status == TranslationItem.Status.ERROR }
            }
            f.joinDrain()
            check(f.manager.queueState.value.isEmpty())
            ZipFile(archive).use { zip ->
                fun bytes(name: String) = zip.getInputStream(requireNotNull(zip.getEntry(name))).use { it.readBytes() }
                check(bytes(f.page.name).contentEquals(displayed))
                check(bytes(".yakuyomi/$sourceName").contentEquals(oldSource))
                check(zip.entries().asSequence().any { it.name.endsWith(".rollback") })
            }
            check(backups().single().readBytes().contentEquals(pendingBytes))
            check(
                f.manager.isTranslated(f.manga, f.chapter) && f.manager.chapterDiskInfo(f.manga, f.chapter).translated,
            )
            report.put("queueRecoveredDisplaySourceAndStatus", true).put("backupIdenticalToPendingArchive", true)
            emitOnlineReaderFlow("archiveCaptureRecovery", report)
            if (inspectBadge) {
                check(
                    report.getBoolean("unfinishedStateExposed") && report.getBoolean("queuedStateExposed") &&
                        report.getBoolean("finishedStateExposed"),
                )
            }
            check(
                listOf("loosePending", "prepareOnly", "orphanPending", "archivePending", "chapterRowPending")
                    .none { report.getBoolean(it) },
            )
            check(
                listOf("committedWithCompleteManifest", "dotlessMetadata", "statusPreservedArchive")
                    .all { report.getBoolean(it) },
            )
        }
    }
}
