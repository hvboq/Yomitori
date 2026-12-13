package mihon.translation

import android.graphics.Color
import android.net.Uri
import androidx.test.ext.junit.runners.AndroidJUnit4
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.TranslationEngineConfig
import eu.kanade.tachiyomi.data.translation.TranslationStore
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.data.translation.model.TranslationItem
import eu.kanade.tachiyomi.ui.translation.translationFailureBadgeText
import eu.kanade.tachiyomi.ui.translation.translationFailureMessage
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import java.io.File

@RunWith(AndroidJUnit4::class)
class ChapterFailureRetryTargetTest {

    @Test
    fun tappingTranslationServerErrorRetriesTheSavedTranslationOnly() = checkChapterRetry(restoreFirst = false)

    @Test
    fun tappingRestoreErrorRestoresOriginalAndLeavesTranslationFailure() = checkChapterRetry(restoreFirst = true)

    private fun checkChapterRetry(restoreFirst: Boolean): Unit = runBlocking {
        withTranslationFailureFixture(chapterList = true) { f ->
            val translation = TranslationStore.Saved(
                mangaId = f.manga.id,
                chapterId = f.chapter.id,
                method = "auto_whole",
                reRenderMethod = null,
                errored = true,
                failureCode = TranslationFailureCode.SERVER_HTTP,
                failureHttpCode = 503,
            )
            val restore = translation.copy(
                reRenderMethod = PageTranslator.ORIGINAL_METHOD,
                failureCode = TranslationFailureCode.STORAGE,
                failureHttpCode = null,
            )
            val saved = if (restoreFirst) listOf(restore, translation) else listOf(translation, restore)
            val original = failureEncoded(Color.GREEN)
            val directory = requireNotNull(f.page.parentFile)
            val material = File(directory, ".yakuyomi/001.orig.png")
            check(requireNotNull(material.parentFile).mkdir())
            material.writeBytes(original)
            val displayed = f.page.readBytes()
            check(!original.contentEquals(displayed))
            if (!restoreFirst) {
                // Use the fixture's model filenames only for the Activity's readiness check.
                checkNotNull(TranslationEngineConfig.storagePreferencesOverride).baseStorageDirectory
                    .set(Uri.fromFile(f.context.filesDir).toString())
                check(TranslationEngineConfig.modelsResolvable(f.target))
            }
            f.store.save(saved, paused = false, nightPaused = false)
            failureField(f.manager, "restored").setBoolean(f.manager, false)
            f.manager.ensureRestored()
            val (target, sibling) = f.manager.queueState.value.also { check(it.size == 2) }
            val expectedKind = if (restoreFirst) TranslationItem.Kind.RERENDER else TranslationItem.Kind.TRANSLATE
            assertEquals(expectedKind, target.kind)
            val badge = translationFailureBadgeText(target.failureCode, target.failureHttpCode)
            val message = f.target.stringResource(translationFailureMessage(target.failureCode))
            f.withDownloadedChapter(directory) {
                withChapterBadgeActivity(f) {
                    val drain = failureField(f.manager, "drainMutex").get(f.manager) as Mutex
                    drain.withLock {
                        try {
                            checkOnlineReaderAction(f.target.packageName, "$badge $message", null, click = true)
                            val missing = f.target.stringResource(MR.strings.translation_models_missing_action)
                            failureAwait {
                                f.manager.queueState.value.any { it.status == TranslationItem.Status.QUEUE } ||
                                    visibleReaderLabel(missing) == true
                            }
                            val rows = f.manager.queueState.value
                            val queued = rows.singleOrNull { it.status == TranslationItem.Status.QUEUE }
                            emitOnlineReaderFlow(
                                "chapterRetry",
                                JSONObject()
                                    .put("badgeKind", target.kind.name)
                                    .put("modelsResolvable", TranslationEngineConfig.modelsResolvable(f.target))
                                    .put("missingModelHint", visibleReaderLabel(missing) == true)
                                    .put("queuedKind", queued?.kind?.name)
                                    .put("siblingUnchanged", rows[1] == sibling),
                            )
                            assertEquals("The other failure must remain unchanged", sibling, rows[1])
                            val retried = rows.first()
                            assertEquals(target.kind, retried.kind)
                            assertEquals(target.method, retried.method)
                            assertEquals(TranslationItem.Status.QUEUE, retried.status)
                            assertNull(retried.failureCode)
                            assertNull(retried.failureHttpCode)
                        } catch (error: Throwable) {
                            f.manager.cancel(listOf(f.chapter.id))
                            throw error
                        }
                        if (!restoreFirst) f.manager.cancel(listOf(f.chapter.id))
                    }
                    if (restoreFirst) {
                        failureAwait { f.manager.queueState.value == listOf(sibling) }
                        f.joinDrain()
                        assertArrayEquals(original, f.page.readBytes())
                        assertArrayEquals(original, material.readBytes())
                        assertFalse(f.manager.isTranslated(f.manga, f.chapter))
                    } else {
                        assertArrayEquals(displayed, f.page.readBytes())
                    }
                }
            }
        }
    }
}
