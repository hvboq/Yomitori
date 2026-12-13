package mihon.translation

import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.os.SystemClock
import android.provider.DocumentsContract
import android.view.KeyEvent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.viewModelScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.work.WorkManager
import com.hippo.unifile.UniFile
import dev.icerock.moko.resources.StringResource
import eu.kanade.tachiyomi.data.download.DownloadManager
import eu.kanade.tachiyomi.data.translation.CompletionManifestCodec
import eu.kanade.tachiyomi.data.translation.PageProcessingDetails
import eu.kanade.tachiyomi.data.translation.PageProcessingOutcome
import eu.kanade.tachiyomi.data.translation.PageProcessingPendingOcr
import eu.kanade.tachiyomi.data.translation.PageProcessingReason
import eu.kanade.tachiyomi.data.translation.PageProcessingSummaryCodec
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationBusy
import eu.kanade.tachiyomi.data.translation.TranslationEngineService
import eu.kanade.tachiyomi.data.translation.TranslationManager
import eu.kanade.tachiyomi.data.translation.TranslationStore
import eu.kanade.tachiyomi.data.translation.toDiagnosticJson
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.ReaderActivity
import eu.kanade.tachiyomi.ui.reader.ReaderViewModel
import eu.kanade.tachiyomi.ui.reader.loader.ArchivePageLoader
import eu.kanade.tachiyomi.ui.reader.loader.DirectoryPageLoader
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import eu.kanade.tachiyomi.ui.reader.setting.ReaderPreferences
import eu.kanade.tachiyomi.ui.reader.setting.ReadingMode
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import li.joye.yakuyomi.engine.OcrLineProgress
import li.joye.yakuyomi.engine.PageAnalysis
import li.joye.yakuyomi.engine.PageProgress
import li.joye.yakuyomi.engine.PageResult
import li.joye.yakuyomi.engine.PageStats
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RegionProgress
import li.joye.yakuyomi.engine.RegionState
import mihon.testprovider.DiagnosticExportTestDocumentsProvider
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.chapter.repository.ChapterRepository
import tachiyomi.domain.download.service.DownloadPreferences
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.model.MangaUpdate
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import tachiyomi.domain.storage.service.StorageManager
import tachiyomi.domain.storage.service.StoragePreferences
import tachiyomi.domain.translation.service.TranslationPreferences
import tachiyomi.i18n.MR
import tachiyomi.source.local.LocalSource
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Actual long presses and menu clicks; saved neutral results need no models or OCR/LLM work. */
@RunWith(AndroidJUnit4::class)
class ProcessingSummaryReaderUiTest {
    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = instrumentation.targetContext

    @Test(timeout = 120_000)
    fun savedAndLegacyRecordsUseTheRealPageMenuWithoutChangingFiles(): Unit = runBlocking {
        withFixture(archive = false) { fixture ->
            val expected = fixture.prepareSavedAndLegacyPages()
            val before = fileHashes(fixture.file)
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val pages = ready(scenario, archive = false)
                val lock = pageMutex(fixture.pageFile())
                val owner = Any()
                lock.lock(owner)
                val query = try {
                    openPageActions(scenario, pages.first())
                    clickRecordAndAwaitLoading(scenario)
                } finally {
                    lock.unlock(owner)
                }
                withTimeout(10_000) { query.join() }
                val saved = awaitSummary(scenario)
                assertEquals(expected, saved.details)
                assertLabel(MR.strings.reader_processing_record_no_text)
                assertLabelText(context.stringResource(MR.strings.reader_processing_record_detected_lines, 0))
                assertLabelText(context.stringResource(MR.strings.reader_processing_record_regions, 0))
                val recordedAt = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM)
                    .format(Date(expected.recordedAtEpochMs))
                assertLabelText(context.stringResource(MR.strings.reader_processing_record_time, recordedAt))
                click(MR.strings.action_ok)
                awaitNoDialog(scenario)

                // This page has a genuine legacy completion entry and saved original, but no summary.
                openPageActions(scenario, pages[1])
                click(MR.strings.reader_processing_record)
                assertNull(awaitSummary(scenario).details)
                assertLabel(MR.strings.reader_processing_record_missing)
                click(MR.strings.action_ok)
                awaitNoDialog(scenario)
            }
            assertEquals(
                "Reading records changed a page, original, journal, manifest or summary",
                before,
                fileHashes(fixture.file),
            )
        }
    }

    @Test(timeout = 120_000)
    fun turningAwayAndBackDiscardsPendingOriginalPreview(): Unit = runBlocking {
        withFixture(archive = false) { fixture ->
            fixture.prepareSavedAndLegacyPages()
            val before = fileHashes(fixture.file)
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val pages = ready(scenario, archive = false)
                val page = pages.first()
                checkPreviewDiscarded(scenario, page) { vm ->
                    val viewer = checkNotNull(vm.state.value.viewer)
                    viewer.moveToPage(pages[1])
                    assertEquals(2, vm.state.value.currentPage)
                    viewer.moveToPage(page)
                    assertEquals(1, vm.state.value.currentPage)
                }
                openPageActions(scenario, page)
                click(MR.strings.reader_show_original)
                waitUntil(10_000) { page.isOriginalPreview }
                scenario.onActivity { checkNotNull(it.viewModel.state.value.viewer).moveToPage(pages[1]) }
                openPageActions(scenario, page)
                click(MR.strings.reader_show_translation)
                waitUntil(10_000) { !page.isOriginalPreview }
            }
            assertEquals(before, fileHashes(fixture.file))
        }
    }

    @Test(timeout = 120_000)
    fun changingThePageFileDiscardsPendingOriginalPreview(): Unit = runBlocking {
        withFixture(archive = false) { fixture ->
            fixture.prepareSavedAndLegacyPages()
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val pages = ready(scenario, archive = false)
                val page = pages.first()
                val uri = checkNotNull(page.uri)
                try {
                    checkPreviewDiscarded(scenario, page) {
                        val replacement = checkNotNull(pages[1].uri)
                        check(replacement != uri)
                        page.uri = replacement
                    }
                } finally {
                    scenario.onActivity { page.uri = uri }
                }
            }
        }
    }

    private suspend fun checkPreviewDiscarded(
        scenario: ActivityScenario<ReaderActivity>,
        page: ReaderPage,
        change: (ReaderViewModel) -> Unit,
    ) {
        openPageActions(scenario, page)
        lateinit var lookup: Job
        scenario.onActivity { activity ->
            val vm = activity.viewModel
            val scope = checkNotNull(vm.viewModelScope.coroutineContext[Job])
            val before = scope.children.toSet()
            vm.toggleOriginalPreview()
            lookup = scope.children.single { it !in before }
            // The lookup cannot publish to Main until this change has finished.
            change(vm)
        }
        withTimeout(10_000) { lookup.join() }
        assertFalse("A stale lookup enabled original preview", page.isOriginalPreview)
    }

    @Test(timeout = 120_000)
    fun dismissedPageMenuCannotReplaceANewerDialogWithRemovalMethods(): Unit = runBlocking {
        withFixture(archive = false) { fixture ->
            fixture.prepareSavedAndLegacyPages()
            val before = fileHashes(fixture.file)
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val pages = ready(scenario, archive = false)
                val page = pages.first()
                openPageActions(scenario, page)
                lateinit var lookup: Job
                scenario.onActivity {
                    val vm = it.viewModel
                    val children = checkNotNull(vm.viewModelScope.coroutineContext[Job]).children
                    val prior = children.toSet()
                    vm.openReRenderDialog(page)
                    lookup = children.single { job -> job !in prior }
                    vm.closeDialog()
                    vm.openChapterListDialog()
                }
                withTimeout(10_000) { lookup.join() }
                assertSame(ReaderViewModel.Dialog.ChapterList, currentDialog(scenario))
            }
            assertEquals(before, fileHashes(fixture.file))
        }
    }

    @Test(timeout = 120_000)
    fun restoreConfirmationCannotOverwriteAReboundPageFile(): Unit = runBlocking {
        withFixture(archive = false, manualTranslation = true) { fixture ->
            fixture.prepareSavedAndLegacyPages()
            val otherFile = File(fixture.file, "002.png")
            val translated = imageBytes(Color.GREEN)
            otherFile.writeBytes(translated)
            val original = File(fixture.file, ".yakuyomi/002.orig.png").readBytes()
            check(!translated.contentEquals(original))
            val before = fileHashes(fixture.file)
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val pages = ready(scenario, archive = false)
                val page = pages.first()
                openPageActions(scenario, page)
                click(MR.strings.reader_change_removal)
                waitUntil(10_000) { (currentDialog(scenario) as? ReaderViewModel.Dialog.ReRenderMethod)?.page === page }
                val firstDialog = currentDialog(scenario) as ReaderViewModel.Dialog.ReRenderMethod
                val uri = checkNotNull(page.uri)
                try {
                    val children = scopeChildren(scenario)
                    scenario.onActivity {
                        val replacement = checkNotNull(pages[1].uri)
                        check(replacement != uri)
                        page.uri = replacement
                    }
                    click(MR.strings.rerender_original)
                    awaitNoDialog(scenario)
                    withTimeout(10_000) { (scopeChildren(scenario) - children).forEach { it.join() } }
                    assertTrue("Restore overwrote the other page", translated.contentEquals(otherFile.readBytes()))
                    assertEquals(before, fileHashes(fixture.file))
                } finally {
                    scenario.onActivity { page.uri = uri }
                }
                openPageActions(scenario, pages[1])
                click(MR.strings.reader_change_removal)
                waitUntil(10_000) { currentDialog(scenario) is ReaderViewModel.Dialog.ReRenderMethod }
                val secondDialog = currentDialog(scenario)
                scenario.onActivity { it.viewModel.reRenderPage("original", firstDialog) }
                assertSame(secondDialog, currentDialog(scenario))
                scenario.onActivity {
                    checkNotNull(it.viewModel.state.value.viewer).moveToPage(page)
                    assertEquals(1, it.viewModel.state.value.currentPage)
                }
                awaitNoDialog(scenario)
                assertEquals(before, fileHashes(fixture.file))
                openPageActions(scenario, pages[1])
                click(MR.strings.reader_change_removal)
                click(MR.strings.rerender_original)
                waitUntil(10_000) { original.contentEquals(otherFile.readBytes()) && TranslationBusy.active.value == 0 }
                assertEquals(before.getValue("001.png"), sha(File(fixture.file, "001.png").readBytes()))
            }
        }
    }

    @Test(timeout = 180_000)
    fun diagnosticSaveUsesTheSystemDocumentPickerAndCancellationAllowsAnotherExport(): Unit = runBlocking {
        withFixture(archive = false) { fixture ->
            fixture.prepareSavedAndLegacyPages()
            val before = fileHashes(fixture.file)
            val pickerPackages = systemDocumentPickerPackages()
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                var pickerFailure: Throwable? = null
                try {
                    val pages = ready(scenario, archive = false)
                    val names = mutableSetOf<String>()
                    repeat(2) {
                        openPageActions(scenario, pages.first())
                        click(MR.strings.reader_processing_record)
                        val summary = awaitSummary(scenario)
                        assertNotNull(summary.details)
                        assertNotNull(summary.anchor)
                        assertFalse(summary.isPreparingExport)
                        click(MR.strings.reader_diagnostic_save)

                        // This is the OEM Activity, not a stubbed result or an opaque fake URI.
                        val picker = awaitDiagnosticDocumentPicker(pickerPackages)
                        assertTrue("A cancelled picker retained the previous export", names.add(picker.second))
                        cancelDiagnosticDocumentPicker(picker.first)
                        awaitNoDialog(scenario)
                        awaitRecordDialogAbsent()
                        assertEquals(context.packageName, activeWindowPackage())
                    }
                } catch (error: Throwable) {
                    pickerFailure = error
                    throw error
                } finally {
                    // Cancellation creates no external document and takes no persistent URI grant.
                    try {
                        activeWindowPackage()?.takeIf { it in pickerPackages }?.let {
                            cancelDiagnosticDocumentPicker(it)
                        }
                    } catch (cleanup: Throwable) {
                        val original = pickerFailure
                        if (original == null) throw cleanup
                        original.addSuppressed(cleanup)
                    }
                }
            }
            assertEquals("Diagnostic export cancellation changed page files", before, fileHashes(fixture.file))
        }
        emitOnlineReaderFlow(
            "diagnosticPickerCancellationEvidence",
            JSONObject().put("passed", true).put("actualPageMenu", true)
                .put("actualSystemDocumentPicker", true).put("pickerCancellations", 2)
                .put("freshFileNameAfterCancellation", true).put("externalDocumentsCreated", 0)
                .put("filesUnchanged", true).put("inferenceStarted", false).put("serverRequests", 0)
                .put("settingsAndFixtureCleanupVerified", true).put("rawPreferencesRequireIndependentHostCheck", true),
        )
    }

    @Test(timeout = 180_000)
    fun diagnosticSaveWritesAndClosesTheOemSelectedOwnedDocumentWithFrozenPageMetadata(): Unit = runBlocking {
        withFixture(archive = false) { fixture ->
            fixture.preparePartialOcrPages()
            val expected = checkNotNull(
                PageTranslator(context).getPageDiagnosticSnapshot(
                    checkNotNull(UniFile.fromFile(fixture.file)),
                    "001.png",
                ),
            ).toDiagnosticJson()
            val before = fileHashes(fixture.file)
            val grantsBefore = context.contentResolver.persistedUriPermissions.map {
                Triple(it.uri, it.isReadPermission, it.isWritePermission)
            }.toSet()
            val pickerPackages = systemDocumentPickerPackages()
            val destination = DiagnosticExportTestDocumentsProvider.register(context)
            val privacySettings = OnlineReaderSettings(context)
            val keyCanary = "diagnostic-secret-${destination.uuid}"
            var failure: Throwable? = null
            try {
                privacySettings.set(Injekt.get<TranslationPreferences>().apiKeyFor("custom"), keyCanary)
                ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                    val pages = ready(scenario, archive = false)
                    openPageActions(scenario, pages.first())
                    click(MR.strings.reader_processing_record)
                    assertNotNull(awaitSummary(scenario).details)
                    click(MR.strings.reader_diagnostic_save)
                    val picker = awaitDiagnosticDocumentPicker(pickerPackages)
                    selectDiagnosticDestination(picker.first, destination)

                    // Controlled public viewer selection while the real picker owns the screen.
                    // This is not a user page-turn gesture: it tests the delayed callback boundary.
                    scenario.onActivity { checkNotNull(it.viewModel.state.value.viewer).moveToPage(pages[1]) }
                    waitUntil(10_000) {
                        var changed = false
                        scenario.onActivity { changed = it.viewModel.state.value.currentPage == 2 }
                        changed
                    }
                    saveOwnedDiagnosticInPicker(picker.first, destination)
                    waitUntil(15_000) { activeWindowPackage() == context.packageName }
                    waitUntil(15_000) { destination.writeCloses.get() == 1 }
                    assertTrue(destination.created.get())
                    assertTrue(
                        "The system picker did not create the destination",
                        destination.createdByUid.get() != context.applicationInfo.uid,
                    )
                    assertEquals(context.applicationInfo.uid, destination.writerUid.get())
                    assertEquals(destination.documentId, destination.openedDocumentId.get())
                    assertEquals(destination.documentUri, destination.openedDocumentUri.get())
                    assertEquals("w", destination.writeMode.get())
                    assertEquals(1, destination.writeOpens.get())
                    assertFalse(
                        "The real output descriptor did not close successfully",
                        destination.writeCloseFailed.get(),
                    )
                    assertEquals(destination.documentId, DocumentsContract.getDocumentId(destination.documentUri))
                    val bytes = readOwnedDiagnostic(destination.documentUri)
                    try {
                        assertTrue(bytes.size in 1..DiagnosticExportTestDocumentsProvider.MAX_BYTES)
                        assertPrivateDiagnosticJson(bytes, expected, fixture, keyCanary)
                    } finally {
                        bytes.fill(0)
                    }
                    awaitNoDialog(scenario)
                }
                assertEquals("Diagnostic save changed the source fixture", before, fileHashes(fixture.file))
            } catch (error: Throwable) {
                failure = error
                throw error
            } finally {
                val cleanupErrors = mutableListOf<Throwable>()
                val cleanup = listOf<() -> Unit>(
                    { activeWindowPackage()?.takeIf { it in pickerPackages }?.let(::cancelDiagnosticDocumentPicker) },
                    { privacySettings.close() },
                    {
                        waitUntil(10_000) {
                            destination.writeOpens.get() == destination.writeCloses.get() &&
                                destination.readOpens.get() == destination.readCloses.get()
                        }
                        if (destination.document.exists()) {
                            check(DocumentsContract.deleteDocument(context.contentResolver, destination.documentUri))
                            assertEquals(1, destination.deleted.get())
                        }
                    },
                    {
                        context.revokeUriPermission(
                            destination.documentUri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION,
                        )
                    },
                    { destination.unregister(context) },
                    {
                        assertTrue(
                            "Diagnostic save changed persistent grants",
                            grantsBefore ==
                                context.contentResolver.persistedUriPermissions.map {
                                    Triple(it.uri, it.isReadPermission, it.isWritePermission)
                                }.toSet(),
                        )
                    },
                )
                cleanup.forEach { action ->
                    try {
                        action()
                    } catch (error: Throwable) {
                        cleanupErrors += error
                    }
                }
                val primary = failure ?: cleanupErrors.firstOrNull()
                cleanupErrors.filter { it !== primary }.forEach { primary?.addSuppressed(it) }
                if (failure == null && primary != null) throw primary
            }
        }
        emitOnlineReaderFlow(
            "diagnosticOwnedDocumentSaveEvidence",
            JSONObject().put("passed", true).put("actualPageMenu", true).put("actualSystemDocumentPicker", true)
                .put("destination", "DEBUG_UUID_PRIVATE_DOCUMENTS_PROVIDER").put("documentCreated", true)
                .put("appWriterOpens", 1).put("successfulWriterCloses", 1).put("jsonReadBack", true)
                .put("frozenPageIndex", 0).put("controlledReaderPageIndexAtResult", 1)
                .put("privacyCanariesAbsent", true).put("ownedDocumentDeleted", true).put("filesUnchanged", true)
                .put("inferenceStarted", false).put("serverRequests", 0).put("settingsAndFixtureCleanupVerified", true)
                .put("rawPreferencesRequireIndependentHostCheck", true),
        )
    }

    @Test(timeout = 120_000)
    fun dismissingDiagnosticPreparationCannotOpenTheDocumentPicker(): Unit = runBlocking {
        withFixture(archive = false) { fixture ->
            fixture.prepareSavedAndLegacyPages()
            val before = fileHashes(fixture.file)
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val page = ready(scenario, archive = false).first()
                openPageActions(scenario, page)
                click(MR.strings.reader_processing_record)
                assertNotNull(awaitSummary(scenario).details)
                val childrenBefore = scopeChildren(scenario)
                val lock = pageMutex(fixture.pageFile())
                val owner = Any()
                var preparation: Job? = null
                lock.lock(owner)
                try {
                    click(MR.strings.reader_diagnostic_save)
                    waitUntil(10_000) {
                        (currentDialog(scenario) as? ReaderViewModel.Dialog.ProcessingSummary)
                            ?.isPreparingExport == true
                    }
                    assertLabel(MR.strings.reader_diagnostic_preparing)
                    waitUntil(10_000) {
                        preparation = scopeChildren(scenario)
                            .filter { it !in childrenBefore && it.isActive }.singleOrNull()
                        preparation != null
                    }
                    click(MR.strings.action_ok)
                    awaitNoDialog(scenario)
                } finally {
                    lock.unlock(owner)
                }
                withTimeout(10_000) { checkNotNull(preparation).join() }
                assertTrue("Closing preparation did not cancel its job", checkNotNull(preparation).isCancelled)
                awaitRecordDialogAbsent()
                assertEquals(context.packageName, activeWindowPackage())
                assertNull(currentDialog(scenario))
            }
            assertEquals("Dismissing preparation changed page files", before, fileHashes(fixture.file))
        }
        emitOnlineReaderFlow(
            "diagnosticPreparationDismissalEvidence",
            JSONObject().put("passed", true).put("actualPageMenu", true)
                .put("preparationIndicatorObserved", true).put("preparationJobCancelled", true)
                .put("pickerOpened", false).put("externalDocumentsCreated", 0).put("filesUnchanged", true)
                .put("inferenceStarted", false).put("serverRequests", 0)
                .put("settingsAndFixtureCleanupVerified", true).put("rawPreferencesRequireIndependentHostCheck", true),
        )
    }

    @Test(timeout = 120_000)
    fun pendingOcrBreakdownAndLegacyUnknownUseTheRealPageMenuWithoutInference(): Unit = runBlocking {
        withFixture(archive = false) { fixture ->
            val expected = fixture.preparePartialOcrPages()
            val before = fileHashes(fixture.file)
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val pages = ready(scenario, archive = false)
                for (index in pages.indices) {
                    openPageActions(scenario, pages[index])
                    click(MR.strings.reader_processing_record)
                    val details = checkNotNull(awaitSummary(scenario).details)
                    assertEquals(expected[index], details)
                    assertEquals(PageProcessingReason.PARTIAL, details.outcome.reason)
                    assertLabel(MR.strings.reader_processing_record_partial)
                    if (index == 0) {
                        assertEquals(PageProcessingPendingOcr(2, 1), details.outcome.pendingOcr)
                        assertLabelText(
                            context.stringResource(MR.strings.reader_processing_record_unrecognized_lines, 2),
                        )
                        assertLabelText(
                            context.stringResource(MR.strings.reader_processing_record_held_recognized_lines, 1),
                        )
                    } else {
                        assertNull("A v1 record has no observed OCR line breakdown", details.outcome.pendingOcr)
                        val unavailable = context.stringResource(
                            MR.strings.reader_processing_record_pending_ocr_unavailable,
                        )
                        val zeroLabels = listOf(
                            context.stringResource(MR.strings.reader_processing_record_unrecognized_lines, 0),
                            context.stringResource(MR.strings.reader_processing_record_held_recognized_lines, 0),
                        )
                        for (zero in zeroLabels) {
                            checkOnlineReaderAction(context.packageName, unavailable, zero, false, beforeClick = {})
                        }
                    }
                    assertLabel(MR.strings.reader_processing_record_pending_ocr_explanation)
                    click(MR.strings.action_ok)
                    awaitNoDialog(scenario)
                }
            }
            assertEquals(
                "Reading partial diagnostics must not rewrite any fixture file",
                before,
                fileHashes(fixture.file),
            )
        }
        emitOnlineReaderFlow(
            "pendingOcrReaderUiEvidence",
            JSONObject().put("passed", true).put("actualPageMenu", true)
                .put("knownUnrecognizedLines", 2).put("knownHeldRecognizedLines", 1)
                .put("legacyV1RecordRead", true).put("legacyBreakdownAbsent", true)
                .put("legacyZeroCountsNotShown", true).put("filesUnchanged", true)
                .put("scriptedOptionalRecordsSeeded", true)
                .put("inferenceStarted", false).put("serverRequests", 0)
                .put("settingsAndFixtureCleanupVerified", true).put("rawPreferencesRequireIndependentHostCheck", true),
        )
    }

    @Test(timeout = 120_000)
    fun dismissedReadsCannotReopenTheDialogOrReplaceALaterPageMenu(): Unit = runBlocking {
        withFixture(archive = false) { fixture ->
            fixture.prepareSavedAndLegacyPages()
            val before = fileHashes(fixture.file)
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val pages = ready(scenario, archive = false)
                val lock = pageMutex(fixture.pageFile())
                val owner = Any()

                lock.lock(owner)
                val closedQuery = try {
                    openPageActions(scenario, pages.first())
                    clickRecordAndAwaitLoading(scenario).also {
                        click(MR.strings.action_ok)
                        awaitNoDialog(scenario)
                        assertFalse("The lookup must still be waiting on the page lock", it.isCompleted)
                    }
                } finally {
                    lock.unlock(owner)
                }
                withTimeout(10_000) { closedQuery.join() }
                instrumentation.waitForIdleSync()
                assertNull(currentDialog(scenario))
                awaitRecordDialogAbsent()

                lock.lock(owner)
                lateinit var laterMenu: ReaderViewModel.Dialog.PageActions
                val supersededQuery = try {
                    openPageActions(scenario, pages.first())
                    clickRecordAndAwaitLoading(scenario).also {
                        click(MR.strings.action_ok)
                        awaitNoDialog(scenario)
                        openPageActions(scenario, pages[1])
                        laterMenu = currentDialog(scenario) as ReaderViewModel.Dialog.PageActions
                        assertSame(pages[1], laterMenu.page)
                        assertFalse("The old lookup completed before the replacement menu", it.isCompleted)
                    }
                } finally {
                    lock.unlock(owner)
                }
                withTimeout(10_000) { supersededQuery.join() }
                instrumentation.waitForIdleSync()
                assertSame("The old result replaced the new page menu", laterMenu, currentDialog(scenario))
                assertLabel(MR.strings.reader_processing_record)
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                awaitNoDialog(scenario)
            }
            assertEquals(before, fileHashes(fixture.file))
        }
    }

    @Test(timeout = 120_000)
    fun archiveEntriesHaveNoSavedRecordAction(): Unit = runBlocking {
        withFixture(archive = true) { fixture ->
            val before = fileHashes(fixture.file)
            ActivityScenario.launch<ReaderActivity>(fixture.intent()).use { scenario ->
                val pages = ready(scenario, archive = true)
                assertTrue(pages.all { it.uri == null })
                openPageActions(scenario, pages.first())
                checkOnlineReaderAction(
                    packageName = context.packageName,
                    expectedLabel = context.stringResource(MR.strings.action_save),
                    forbiddenLabel = context.stringResource(MR.strings.reader_processing_record),
                    click = false,
                    beforeClick = {},
                )
                instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
                awaitNoDialog(scenario)
            }
            assertEquals(before, fileHashes(fixture.file))
        }
    }

    private suspend fun withFixture(
        archive: Boolean,
        manualTranslation: Boolean = false,
        block: suspend (Fixture) -> Unit,
    ): Unit = coroutineScope {
        check(context.packageName == "app.yomitori.yakuyomi.audit") { "Isolated audit installation required" }
        check(InstrumentationRegistry.getArguments().getString("processingSummaryReaderUi") == "true") {
            "Explicit processingSummaryReaderUi=true opt-in required"
        }
        requireIdle()
        val sources = Injekt.get<SourceManager>()
        withTimeout(20_000) { sources.isInitialized.first { it } }
        check(sources.get(LocalSource.ID) is LocalSource)
        val storage = Injekt.get<StorageManager>()
        val oldStorage = effectiveStorage(storage)
        val root = File(context.cacheDir.canonicalFile, "processing-summary-reader-${UUID.randomUUID()}")
            .apply { check(mkdir()) }
        val settings = OnlineReaderSettings(context)
        val server = FixtureTranslationServer()
        val mangas = Injekt.get<MangaRepository>()
        val chapters = Injekt.get<ChapterRepository>()
        val service = Injekt.get<TranslationEngineService>()
        val engineEvents = CopyOnWriteArrayList<String>()
        val observers = listOf(
            launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                service.warm.collect { if (it) engineEvents += "warm" }
            },
            launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                service.loading.collect { if (it) engineEvents += "loading" }
            },
            launch(Dispatchers.Default, start = CoroutineStart.UNDISPATCHED) {
                TranslationBusy.active.collect { if (it != 0) engineEvents += "busy" }
            },
        )
        val title = "Neutral saved record ${root.name}"
        var mangaId: Long? = null
        var chapterId: Long? = null
        var failure: Throwable? = null
        val cleanupFailures = mutableListOf<Throwable>()
        try {
            configure(settings, root, server, manualTranslation)
            waitUntil(20_000) { storage.getLocalSourceDirectory()?.uri == Uri.fromFile(File(root, "local")) }
            val book = File(root, "local/$title").apply { check(mkdirs()) }
            val chapterName = if (archive) "Chapter.cbz" else "Chapter"
            val chapterFile = File(book, chapterName)
            if (archive) {
                ZipOutputStream(chapterFile.outputStream()).use { zip ->
                    for (name in listOf("001.png", "002.png", ".yakuyomi/001.orig.png")) {
                        zip.putNextEntry(ZipEntry(name))
                        zip.write(imageBytes())
                        zip.closeEntry()
                    }
                }
            } else {
                check(chapterFile.mkdir())
                for (name in listOf("001.png", "002.png")) File(chapterFile, name).writeBytes(imageBytes())
            }
            val manga = mangas.insertNetworkManga(
                listOf(Manga.create().copy(source = LocalSource.ID, url = title, title = title, initialized = true)),
            ).single().also { mangaId = it.id }
            mangas.update(MangaUpdate(manga.id, viewerFlags = ReadingMode.LEFT_TO_RIGHT.flagValue.toLong()))
            val chapter = chapters.addAll(
                listOf(Chapter.create().copy(mangaId = manga.id, url = "$title/$chapterName", name = chapterName)),
            ).single().also { chapterId = it.id }
            block(Fixture(manga, chapter, chapterFile))
            assertTrue(
                "Unexpected engine activity: $engineEvents",
                engineEvents.all { manualTranslation && it == "busy" },
            )
            assertFalse(service.warm.value)
            assertFalse(service.loading.value)
            assertEquals("Record lookup sent a translation request", 0, server.requests.size)
            assertNull(server.failure)
            assertTrue(Injekt.get<TranslationManager>().queueState.value.isEmpty())
            assertTrue(Injekt.get<DownloadManager>().queueState.value.isEmpty())
        } catch (error: Throwable) {
            failure = error
        } finally {
            withContext(NonCancellable) {
                suspend fun cleanup(label: String, action: suspend () -> Unit) {
                    try {
                        action()
                    } catch (error: Throwable) {
                        cleanupFailures += AssertionError("Owned processing-record cleanup failed: $label", error)
                    }
                }
                cleanup("observers") { observers.forEach { it.cancelAndJoin() } }
                cleanup("owned database rows") { removeLocalReaderFixtureRows(title, mangaId, chapterId) }
                var storageRestored = false
                cleanup("preference value, presence and effective storage") {
                    settings.close()
                    waitUntil(20_000) { effectiveStorage(storage) == oldStorage }
                    storageRestored = true
                }
                cleanup("fixture server") { server.close() }
                if (storageRestored && TranslationBusy.active.value == 0) {
                    cleanup("owned files") {
                        check(
                            root.canonicalFile == root.absoluteFile &&
                                root.parentFile == context.cacheDir.canonicalFile,
                        )
                        check(root.name.startsWith("processing-summary-reader-") && root.deleteRecursively())
                    }
                } else {
                    cleanupFailures += AssertionError("Retained owned files because storage or work is not idle")
                }
            }
        }
        failure?.let { error ->
            cleanupFailures.forEach(error::addSuppressed)
            throw error
        }
        if (cleanupFailures.isNotEmpty()) {
            throw AssertionError("Processing-record fixture cleanup failed").apply {
                cleanupFailures.forEach(::addSuppressed)
            }
        }
    }

    private inner class Fixture(val manga: Manga, val chapter: Chapter, val file: File) {
        fun intent() = ReaderActivity.newIntent(context, manga.id, chapter.id)
        fun pageFile(): UniFile = checkNotNull(UniFile.fromFile(File(file, "001.png")))

        suspend fun prepareSavedAndLegacyPages(): PageProcessingDetails {
            val directory = checkNotNull(UniFile.fromFile(file))
            val source = image()
            val output = image()
            val mask = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ALPHA_8)
            val translator = PageTranslator(context)
            try {
                assertTrue(
                    translator.persistLivePage(
                        directory,
                        pageFile(),
                        source,
                        output,
                        PageAnalysis(
                            mask,
                            emptyList(),
                            PageProgress(WIDTH, HEIGHT, emptyList(), noTextDetected = true),
                        ),
                        "boxfill",
                    ),
                )
            } finally {
                source.recycle()
                output.recycle()
                mask.recycle()
            }
            val details = checkNotNull(translator.getPageProcessingDetails(directory, "001.png"))
            assertEquals(PageProcessingReason.NO_TEXT, details.outcome.reason)
            assertNotNull(details.outcome.counts)
            File(file, ".yakuyomi/002.orig.png").writeBytes(File(file, "002.png").readBytes())
            File(file, CompletionManifestCodec.PRIMARY).writeBytes(
                CompletionManifestCodec.encode(setOf("001.png", "002.png")),
            )
            assertTrue(translator.isPageTranslated(directory, "002.png"))
            assertNull(translator.getPageProcessingDetails(directory, "002.png"))
            return details
        }

        suspend fun preparePartialOcrPages(): List<PageProcessingDetails> {
            val directory = checkNotNull(UniFile.fromFile(file))
            val translator = PageTranslator(context)
            for (name in listOf("001.png", "002.png")) {
                val source = image()
                val output = image()
                val mask = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ALPHA_8)
                val quad = listOf(Pt(0f, 0f), Pt(16f, 0f), Pt(16f, 16f), Pt(0f, 16f))
                fun line(text: String) = OcrLineProgress(quad, 1f, "h", text)
                val progress = PageProgress(
                    WIDTH,
                    HEIGHT,
                    listOf(
                        RegionProgress(
                            0,
                            RegionState.TRANSLATED,
                            listOf(line("neutral recognized source")),
                            "h",
                            translatedText = "neutral saved target",
                        ),
                        RegionProgress(
                            1,
                            RegionState.OCR_PENDING,
                            listOf(line(""), line(" "), line("neutral held line")),
                            "h",
                        ),
                    ),
                ).also { it.validateFor(WIDTH, HEIGHT) }
                val partial = PageResult.Partial(
                    output,
                    PageStats(
                        progress.regions.sumOf { it.lines.size },
                        progress.regions.size,
                        progress.regions.count { it.state == RegionState.TRANSLATED },
                        0,
                        0,
                        0,
                        0,
                        0,
                    ),
                    PageAnalysis(mask, progress.toTextRegions(), progress),
                )
                try {
                    assertEquals(4, partial.stats.lines)
                    assertTrue(
                        translator.persistLivePage(
                            directory,
                            checkNotNull(UniFile.fromFile(File(file, name))),
                            source,
                            partial.page,
                            partial.analysis,
                            "boxfill",
                        ),
                    )
                    // persistLivePage is a compatibility API with zero statistics, so its
                    // nonempty diagnostic correctly stays UNKNOWN. This UI-only fixture seeds
                    // the optional record from explicit scripted stats, retaining the real
                    // page/original/journal binding and the codec's canonical checksum. Actual
                    // Detailed-result persistence is covered by the separate storage regression.
                    val summary = File(File(file, ".yakuyomi"), PageProcessingSummaryCodec.exactName(name))
                    val stored = checkNotNull(PageProcessingSummaryCodec.decode(summary.readBytes()))
                    assertEquals(PageProcessingReason.UNKNOWN, stored.outcome.reason)
                    val seeded = stored.copy(
                        outcome = PageProcessingOutcome.fromProgress(partial.analysis.progress, partial.stats.lines),
                    )
                    assertEquals(PageProcessingReason.PARTIAL, seeded.outcome.reason)
                    summary.writeBytes(PageProcessingSummaryCodec.encode(seeded))
                    assertEquals(
                        stored.binding,
                        checkNotNull(PageProcessingSummaryCodec.decode(summary.readBytes())).binding,
                    )
                } finally {
                    source.recycle()
                    output.recycle()
                    mask.recycle()
                }
                val details = checkNotNull(translator.getPageProcessingDetails(directory, name))
                assertEquals(PageProcessingReason.PARTIAL, details.outcome.reason)
                assertEquals(PageProcessingPendingOcr(2, 1), details.outcome.pendingOcr)
                assertEquals(1, checkNotNull(details.outcome.counts).pendingRegions)
                assertFalse(
                    "A partial result cannot authorize page completion",
                    translator.isPageTranslated(directory, name),
                )
            }
            // Keep the actual page/journal bindings, but use the frozen v1 outcome fields/checksum.
            val legacyFile = File(File(file, ".yakuyomi"), PageProcessingSummaryCodec.exactName("002.png"))
            val current = Json.parseToJsonElement(legacyFile.readText()).jsonObject
            val record = current.getValue("record").jsonObject
            val legacyOutcome = JsonObject(record.getValue("outcome").jsonObject - "pendingOcr")
            val legacyRecord = JsonObject(record + ("outcome" to legacyOutcome))
            val legacyBytes = buildJsonObject {
                put("schemaVersion", 1)
                put("record", legacyRecord)
                put("checksumSha256", sha(legacyRecord.toString().toByteArray(Charsets.UTF_8)))
            }.toString().toByteArray(Charsets.UTF_8)
            assertNull(checkNotNull(PageProcessingSummaryCodec.decode(legacyBytes)).outcome.pendingOcr)
            legacyFile.writeBytes(legacyBytes)
            return listOf("001.png", "002.png").map { name ->
                checkNotNull(translator.getPageProcessingDetails(directory, name))
            }.also {
                assertEquals(PageProcessingPendingOcr(2, 1), it[0].outcome.pendingOcr)
                assertNull(it[1].outcome.pendingOcr)
            }
        }
    }

    private fun configure(
        settings: OnlineReaderSettings,
        root: File,
        server: FixtureTranslationServer,
        manual: Boolean,
    ) {
        val preferences = Injekt.get<TranslationPreferences>()
        settings.set(preferences.translationMasterEnabled, manual)
        settings.set(preferences.translationEnabled, false)
        settings.set(preferences.liveTranslate, false)
        settings.set(preferences.nightReadEnabled, false)
        settings.set(preferences.apiKeyFor("custom"), "")
        settings.set(preferences.provider, "custom")
        settings.set(preferences.apiBase, server.base)
        settings.set(preferences.model, "fixture-model")
        settings.set(preferences.targetLangName, "Korean")
        settings.set(preferences.inpaintMethod, "boxfill")
        val reader = Injekt.get<ReaderPreferences>()
        settings.set(reader.nightReadMode, false)
        settings.set(reader.landscapeZoom, false)
        settings.set(reader.dualPageSplitPaged, false)
        settings.set(reader.dualPageRotateToFit, false)
        settings.set(reader.imageScaleType, 1)
        settings.set(reader.cropBorders, false)
        settings.set(reader.readWithLongTap, true)
        settings.set(reader.showNavigationOverlayNewUser, false)
        settings.set(reader.showNavigationOverlayOnStart, false)
        val downloads = Injekt.get<DownloadPreferences>()
        settings.set(downloads.autoDownloadWhileReading, 0)
        settings.set(downloads.removeAfterReadSlots, -1)
        settings.set(downloads.removeAfterMarkedAsRead, false)
        settings.set(Injekt.get<StoragePreferences>().baseStorageDirectory, Uri.fromFile(root).toString())
    }

    private suspend fun requireIdle() {
        val stored = context.getSharedPreferences("active_translations", Context.MODE_PRIVATE)
        check(stored.all.keys.all { it in setOf("paused", "paused_night", "pending_translate", "pending_night") })
        for (key in listOf("pending_translate", "pending_night")) {
            check(stored.getStringSet(key, emptySet()).orEmpty().isEmpty())
        }
        val store = TranslationStore(context)
        withTimeout(10_000) { check(store.restore().isEmpty()) }
        val marks = store.restorePendingMarks(Long.MIN_VALUE)
        check(marks.translate.isEmpty() && marks.night.isEmpty())
        val manager = Injekt.get<TranslationManager>()
        withTimeout(10_000) { manager.ensureRestored() }
        check(manager.queueState.value.isEmpty() && Injekt.get<DownloadManager>().queueState.value.isEmpty())
        check(TranslationBusy.active.value == 0 && !Injekt.get<TranslationEngineService>().warm.value)
        for (tag in listOf("Translator", "TranslatorHeartbeat")) {
            check(
                WorkManager.getInstance(context).getWorkInfosByTag(tag).get(5, TimeUnit.SECONDS)
                    .all { it.state.isFinished },
            )
        }
    }

    private fun ready(scenario: ActivityScenario<ReaderActivity>, archive: Boolean): List<ReaderPage> {
        var pages: List<ReaderPage>? = null
        waitUntil(20_000) {
            scenario.onActivity {
                it.viewModel.state.value.viewerChapters?.currChapter?.let { chapter ->
                    if (chapter.pages?.size == 2 && chapter.pages!!.all { page -> page.status == Page.State.Ready }) {
                        check(
                            if (archive) {
                                chapter.pageLoader is ArchivePageLoader
                            } else {
                                chapter.pageLoader is DirectoryPageLoader
                            },
                        )
                        pages = chapter.pages
                    }
                }
            }
            pages != null
        }
        return checkNotNull(pages)
    }

    /** The held real page mutex keeps exactly this new ViewModel IO child alive until the test releases it. */
    private fun clickRecordAndAwaitLoading(scenario: ActivityScenario<ReaderActivity>): Job {
        val before = scopeChildren(scenario)
        click(MR.strings.reader_processing_record)
        waitUntil(10_000) { (currentDialog(scenario) as? ReaderViewModel.Dialog.ProcessingSummary)?.isLoading == true }
        assertLabel(MR.strings.loading)
        var query: Job? = null
        waitUntil(10_000) {
            query = scopeChildren(scenario).filter { it !in before && it.isActive }.singleOrNull()
            query != null
        }
        return checkNotNull(query)
    }

    private fun scopeChildren(scenario: ActivityScenario<ReaderActivity>): Set<Job> {
        var children: Set<Job> = emptySet()
        scenario.onActivity {
            children = checkNotNull(it.viewModel.viewModelScope.coroutineContext[Job]).children.toSet()
        }
        return children
    }

    private fun currentDialog(scenario: ActivityScenario<ReaderActivity>): ReaderViewModel.Dialog? {
        var dialog: ReaderViewModel.Dialog? = null
        scenario.onActivity { dialog = it.viewModel.state.value.dialog }
        return dialog
    }

    private fun awaitSummary(scenario: ActivityScenario<ReaderActivity>): ReaderViewModel.Dialog.ProcessingSummary {
        var summary: ReaderViewModel.Dialog.ProcessingSummary? = null
        waitUntil(10_000) {
            summary = (currentDialog(scenario) as? ReaderViewModel.Dialog.ProcessingSummary)
                ?.takeUnless { it.isLoading }
            summary != null
        }
        return checkNotNull(summary)
    }

    private fun awaitNoDialog(scenario: ActivityScenario<ReaderActivity>) {
        waitUntil(10_000) { currentDialog(scenario) == null }
    }

    @Suppress("DEPRECATION")
    private fun systemDocumentPickerPackages(): Set<String> {
        val request = Intent(Intent.ACTION_CREATE_DOCUMENT)
            .addCategory(Intent.CATEGORY_OPENABLE)
            .setType("application/json")
        val systemFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
        return context.packageManager.queryIntentActivities(request, PackageManager.MATCH_DEFAULT_ONLY)
            .filter { (it.activityInfo.applicationInfo.flags and systemFlags) != 0 }
            .map { it.activityInfo.packageName }
            .filterNot { it == context.packageName || it == instrumentation.context.packageName }
            .toSet()
            .also { check(it.isNotEmpty()) { "A visible system document picker is required" } }
    }

    private fun selectDiagnosticDestination(
        pickerPackage: String,
        destination: DiagnosticExportTestDocumentsProvider.Session,
    ) {
        fun selectRoot() = pickerAction(pickerPackage, {
            it.text?.toString() == destination.title || it.contentDescription?.toString() == destination.title
        }, ::clickPickerNode)
        if (!selectRoot()) {
            val drawerLabels = pickerStrings(pickerPackage, listOf("drawer_open", "show_roots")) +
                setOf("Show roots", "Open navigation drawer", "루트 표시", "탐색 창 열기")
            check(
                pickerAction(pickerPackage, { node ->
                    val bounds = Rect().also(node::getBoundsInScreen)
                    node.className?.toString() == "android.widget.ImageButton" &&
                        (
                            node.contentDescription?.toString() in drawerLabels ||
                                (bounds.left < 160 && bounds.top < 320)
                            )
                }, ::clickPickerNode),
            ) { "System document picker did not expose its navigation drawer" }
            var nextScroll = 0L
            waitUntil(10_000) {
                if (selectRoot()) return@waitUntil true
                if (SystemClock.elapsedRealtime() >= nextScroll) {
                    pickerAction(pickerPackage, {
                        it.isScrollable && it.viewIdResourceName?.endsWith(":id/roots_list") == true
                    }) { it.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD) }
                    nextScroll = SystemClock.elapsedRealtime() + 700
                }
                false
            }
        }
        waitUntil(10_000) { destination.childQueries.get() > 0 }
        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, destination.fileName)
        }
        check(
            pickerAction(pickerPackage, { it.isEditable }) {
                it.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments)
            },
        ) { "System document picker filename could not be set" }
    }

    private fun saveOwnedDiagnosticInPicker(
        pickerPackage: String,
        destination: DiagnosticExportTestDocumentsProvider.Session,
    ) {
        check(destination.childQueries.get() > 0 && !destination.created.get())
        check(pickerAction(pickerPackage, { it.isEditable && it.text?.toString() == destination.fileName }) { true }) {
            "System document picker did not retain the owned filename"
        }
        val labels = pickerStrings(pickerPackage, listOf("save", "menu_save")) + setOf("Save", "SAVE", "저장")
        val ids = setOf("android:id/button1", "$pickerPackage:id/button1", "$pickerPackage:id/save")
        waitUntil(10_000) {
            pickerAction(pickerPackage, { node ->
                node.viewIdResourceName in ids ||
                    (node.className?.toString()?.endsWith("Button") == true && node.text?.toString() in labels)
            }, ::clickPickerNode)
        }
    }

    private fun pickerStrings(packageName: String, names: List<String>): Set<String> {
        val resources = context.packageManager.getResourcesForApplication(packageName)
        return names.mapNotNull { name ->
            resources.getIdentifier(name, "string", packageName).takeIf { it != 0 }?.let(resources::getString)
        }.toSet()
    }

    @Suppress("DEPRECATION")
    private fun pickerAction(
        packageName: String,
        matches: (AccessibilityNodeInfo) -> Boolean,
        action: (AccessibilityNodeInfo) -> Boolean,
    ): Boolean {
        fun visit(node: AccessibilityNodeInfo): Boolean {
            if (node.isVisibleToUser && node.isEnabled && matches(node) && action(node)) return true
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                try {
                    if (visit(child)) return true
                } finally {
                    child.recycle()
                }
            }
            return false
        }
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return false
        return try {
            root.packageName?.toString() == packageName && visit(root)
        } finally {
            root.recycle()
        }
    }

    @Suppress("DEPRECATION")
    private fun clickPickerNode(node: AccessibilityNodeInfo): Boolean {
        var candidate: AccessibilityNodeInfo? = AccessibilityNodeInfo.obtain(node)
        try {
            while (candidate != null) {
                val current = candidate
                if (current.isVisibleToUser && current.isEnabled && current.isClickable) {
                    return current.performAction(AccessibilityNodeInfo.ACTION_CLICK)
                }
                candidate = current.parent
                current.recycle()
            }
            return false
        } finally {
            candidate?.recycle()
        }
    }

    private fun assertPrivateDiagnosticJson(
        bytes: ByteArray,
        expectedPage: JsonObject,
        fixture: Fixture,
        keyCanary: String,
    ) {
        val text = bytes.toString(Charsets.UTF_8)
        val report = Json.parseToJsonElement(text).jsonObject
        assertEquals(2, report.getValue("schemaVersion").jsonPrimitive.int)
        assertFalse(report.getValue("observationsAreAtomic").jsonPrimitive.boolean)
        assertEquals("NOT_RECORDED", report.getValue("historicalEngineConfiguration").jsonPrimitive.content)
        assertEquals("NOT_RECORDED", report.getValue("loadedModelByteIdentity").jsonPrimitive.content)
        assertEquals(
            "CURRENT_PREFERENCES_ONLY",
            report.getValue("currentNativePreferences").jsonObject.getValue("value")
                .jsonObject.getValue("scope").jsonPrimitive.content,
        )
        val excludedFlags = listOf(
            "recognizedTextIncluded",
            "translatedTextIncluded",
            "imagesIncluded",
            "credentialsIncluded",
        )
        for (field in excludedFlags) {
            assertFalse(report.getValue(field).jsonPrimitive.boolean)
        }
        assertEquals(0, report.getValue("selection").jsonObject.getValue("pageIndexZeroBased").jsonPrimitive.int)
        assertEquals(JsonNull, report.getValue("selection").jsonObject.getValue("currentOnlineRetryVersion"))
        val location = report.getValue("readerLocation").jsonObject
        assertEquals(
            setOf("actualLoaderKind", "actualSourceIsBuiltinHitomi", "downloadLookup"),
            location.keys,
        )
        assertEquals("LOCAL_DIRECTORY", location.getValue("actualLoaderKind").jsonPrimitive.content)
        assertFalse(location.getValue("actualSourceIsBuiltinHitomi").jsonPrimitive.boolean)
        val lookup = location.getValue("downloadLookup").jsonObject
        assertEquals(setOf("startedAtEpochMs", "finishedAtEpochMs", "state", "value"), lookup.keys)
        assertEquals("UNAVAILABLE", lookup.getValue("state").jsonPrimitive.content)
        assertEquals(JsonNull, lookup.getValue("value"))
        val saved = report.getValue("savedPage").jsonObject
        assertEquals("AVAILABLE", saved.getValue("state").jsonPrimitive.content)
        assertTrue("Export did not keep the originally selected page snapshot", saved.getValue("value") == expectedPage)
        val forbidden = setOf(
            "text", "source", "target", "translatedtext", "progresspayload", "uri", "pagename", "processfence",
            "epoch", "apikey", "apibase", "prompt", "configsignature", "contextpayload", "message", "exception",
        )
        fun inspect(element: JsonElement) {
            when (element) {
                is JsonObject -> element.forEach { (key, value) ->
                    assertFalse("Export contains a non-allowlisted field", key.lowercase() in forbidden)
                    inspect(value)
                }
                is JsonArray -> element.forEach(::inspect)
                else -> Unit
            }
        }
        inspect(report)
        for (canary in listOf(
            keyCanary, sha(keyCanary.toByteArray(Charsets.UTF_8)), fixture.file.path,
            fixture.manga.url, fixture.manga.title, fixture.chapter.url,
            "001.png", "neutral recognized source",
            "neutral saved target", "neutral held line", "fixture-model",
            Injekt.get<TranslationPreferences>().apiBase.get(),
        )) {
            check(canary.isNotEmpty())
            assertFalse("Export contains excluded fixture data", text.contains(canary))
        }
    }

    private fun readOwnedDiagnostic(uri: Uri): ByteArray =
        checkNotNull(context.contentResolver.openInputStream(uri)).use { input ->
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(8192)
            try {
                while (true) {
                    val remaining = DiagnosticExportTestDocumentsProvider.MAX_BYTES - output.size()
                    val count = input.read(buffer, 0, minOf(buffer.size, remaining + 1))
                    if (count == -1) break
                    check(count > 0 && count <= remaining) { "Owned diagnostic read exceeds its bound" }
                    output.write(buffer, 0, count)
                }
                output.toByteArray()
            } finally {
                buffer.fill(0)
            }
        }

    @Suppress("DEPRECATION")
    private fun awaitDiagnosticDocumentPicker(packages: Set<String>): Pair<String, String> {
        val ownedName = Regex("Yomitori-diagnostic-[a-f0-9]{8}(?:\\.json)?")
        fun findName(node: AccessibilityNodeInfo): String? {
            if (node.isVisibleToUser && node.isEditable) {
                node.text?.toString()?.takeIf(ownedName::matches)?.let { return it }
            }
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                try {
                    findName(child)?.let { return it }
                } finally {
                    child.recycle()
                }
            }
            return null
        }
        var observed: Pair<String, String>? = null
        waitUntil(60_000) {
            val root = instrumentation.uiAutomation.rootInActiveWindow ?: return@waitUntil false
            try {
                val packageName = root.packageName?.toString()
                if (packageName != null && packageName in packages) {
                    findName(root)?.let { observed = packageName to it }
                }
                observed != null
            } finally {
                root.recycle()
            }
        }
        return checkNotNull(observed)
    }

    /** A first Back may dismiss the filename keyboard; only the observed picker receives another. */
    private fun cancelDiagnosticDocumentPicker(pickerPackage: String) {
        repeat(3) {
            val foreground = activeWindowPackage()
            if (foreground == context.packageName) return
            check(foreground == pickerPackage) { "Document picker lost foreground before cancellation" }
            instrumentation.sendKeyDownUpSync(KeyEvent.KEYCODE_BACK)
            val deadline = SystemClock.elapsedRealtime() + 3_000
            while (SystemClock.elapsedRealtime() < deadline) {
                if (activeWindowPackage() == context.packageName) return
                SystemClock.sleep(50)
            }
        }
        check(activeWindowPackage() == context.packageName) { "Document picker cancellation did not return to Reader" }
    }

    @Suppress("DEPRECATION")
    private fun activeWindowPackage(): String? {
        val root = instrumentation.uiAutomation.rootInActiveWindow ?: return null
        return try {
            root.packageName?.toString()
        } finally {
            root.recycle()
        }
    }

    @Suppress("DEPRECATION")
    private fun awaitRecordDialogAbsent() {
        val title = context.stringResource(MR.strings.reader_processing_record)
        fun containsTitle(node: AccessibilityNodeInfo): Boolean {
            if (node.isVisibleToUser && node.text?.toString() == title) return true
            for (index in 0 until node.childCount) {
                val child = node.getChild(index) ?: continue
                try {
                    if (containsTitle(child)) return true
                } finally {
                    child.recycle()
                }
            }
            return false
        }
        waitUntil(5_000) {
            val root = instrumentation.uiAutomation.rootInActiveWindow ?: return@waitUntil false
            try {
                root.packageName?.toString() == context.packageName && !containsTitle(root)
            } finally {
                root.recycle()
            }
        }
    }

    private fun click(resource: StringResource) = action(context.stringResource(resource), click = true)
    private fun assertLabel(resource: StringResource) = assertLabelText(context.stringResource(resource))
    private fun assertLabelText(label: String) = action(label, click = false)

    private fun action(label: String, click: Boolean) = checkOnlineReaderAction(
        context.packageName,
        label,
        "OWNED_PROCESSING_RECORD_ACTION_MUST_NOT_EXIST",
        click,
        beforeClick = {},
    )

    private fun waitUntil(timeout: Long, condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeout
        while (!condition()) {
            check(SystemClock.elapsedRealtime() < deadline) { "Processing-record reader UI timed out" }
            SystemClock.sleep(50)
        }
    }

    private fun pageMutex(pageFile: UniFile): Mutex = PageTranslator.Companion::class.java
        .getDeclaredMethod("pageLock", UniFile::class.java).apply { isAccessible = true }
        .invoke(PageTranslator.Companion, pageFile) as Mutex

    private fun effectiveStorage(storage: StorageManager): Uri? = (
        StorageManager::class.java.getDeclaredField("baseDir").apply { isAccessible = true }.get(storage) as UniFile?
        )?.uri

    private fun fileHashes(file: File): Map<String, String> = if (file.isDirectory) {
        file.walkTopDown().filter { it.isFile }.associate { it.relativeTo(file).path to sha(it.readBytes()) }
    } else {
        mapOf(file.name to sha(file.readBytes()))
    }

    private fun sha(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes)
        .joinToString("") { "%02x".format(it.toInt() and 0xff) }

    private fun image(color: Int = Color.WHITE): Bitmap =
        Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888).apply { eraseColor(color) }

    private fun imageBytes(color: Int = Color.WHITE): ByteArray {
        val bitmap = image(color)
        try {
            return ByteArrayOutputStream().use {
                check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it))
                it.toByteArray()
            }
        } finally {
            bitmap.recycle()
        }
    }

    private companion object {
        const val WIDTH = 256
        const val HEIGHT = 384
    }
}
