package eu.kanade.tachiyomi.data.translation

import eu.kanade.tachiyomi.data.translation.TranslationManager.Entry
import eu.kanade.tachiyomi.data.translation.TranslationManager.OutdatedNight
import eu.kanade.tachiyomi.data.translation.TranslationManager.OutdatedNightScan
import eu.kanade.tachiyomi.data.translation.TranslationManager.OutdatedNightScanCoordinator
import eu.kanade.tachiyomi.data.translation.model.TranslationItem.Status
import io.kotest.matchers.collections.shouldHaveSize
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineExceptionHandler
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter
import tachiyomi.domain.manga.model.Manga

class TranslationManagerStorageAndOutdatedScanTest {

    @Test
    fun `storage change resets translated and night session sets and invalidates active translating entries`() {
        val manga = Manga.create().copy(id = 10L)
        val activeTranslate = Entry(manga, Chapter.create().copy(id = 1L, mangaId = 10L), status = Status.TRANSLATING)
        val activeNight = Entry(
            manga,
            Chapter.create().copy(id = 2L, mangaId = 10L),
            status = Status.TRANSLATING,
            nightRender = true,
        )
        val queued = Entry(manga, Chapter.create().copy(id = 3L, mangaId = 10L), status = Status.QUEUE)
        val failed = Entry(manga, Chapter.create().copy(id = 4L, mangaId = 10L), status = Status.ERROR)

        val nightDoneIds = MutableStateFlow(setOf(1L, 2L))
        val translatedIds = MutableStateFlow(setOf(1L, 3L))
        val sessionChapterManga = hashMapOf(1L to 10L, 2L to 10L, 3L to 10L)

        TranslationManager.resetSessionOutputsOnStorageChange(
            entries = listOf(activeTranslate, activeNight, queued, failed),
            nightDoneIds = nightDoneIds,
            translatedIds = translatedIds,
            sessionChapterManga = sessionChapterManga,
        )

        nightDoneIds.value shouldBe emptySet()
        translatedIds.value shouldBe emptySet()
        sessionChapterManga.isEmpty() shouldBe true
        activeTranslate.outputsForgotten shouldBe true
        activeNight.outputsForgotten shouldBe true
        queued.outputsForgotten shouldBe false
        failed.outputsForgotten shouldBe false
    }

    @Test
    fun `cancelling outdated night scan blocks late progress and completion from overwriting Idle or a newer scan`() {
        runBlocking {
            val manga = Manga.create().copy(id = 1L, title = "Book")
            val staleTargets = listOf(OutdatedNight(manga, listOf(Chapter.create().copy(id = 100L, mangaId = 1L))))
            val freshTargets = listOf(OutdatedNight(manga, listOf(Chapter.create().copy(id = 200L, mangaId = 1L))))

            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                var attempt = 0
                val staleStarted = CompletableDeferred<Unit>()
                val releaseStale = CompletableDeferred<Unit>()
                val staleFinished = CompletableDeferred<Unit>()
                val freshGate = CompletableDeferred<Unit>()

                val coordinator = OutdatedNightScanCoordinator(
                    scope = scope,
                    currentVersion = { 1 },
                    scan = { onProgress ->
                        when (++attempt) {
                            1 -> withContext(NonCancellable) {
                                staleStarted.complete(Unit)
                                releaseStale.await()
                                onProgress(99, 100)
                                try {
                                    staleTargets
                                } finally {
                                    staleFinished.complete(Unit)
                                }
                            }
                            else -> {
                                freshGate.await()
                                onProgress(1, 1)
                                freshTargets
                            }
                        }
                    },
                )

                coordinator.refresh(force = true)
                withTimeout(10_000) { staleStarted.await() }
                coordinator.cancel()
                coordinator.state.value shouldBe OutdatedNightScan.Idle

                // Start a second scan while the first scan's NonCancellable tail is about to finish.
                coordinator.refresh(force = true)
                coordinator.state.value shouldBe OutdatedNightScan.Scanning(0, 0)

                releaseStale.complete(Unit)
                withTimeout(10_000) { staleFinished.await() }
                // Late progress/result from scan #1 must not overwrite Scanning(0, 0) or Done(freshTargets).
                coordinator.state.value shouldBe OutdatedNightScan.Scanning(0, 0)

                freshGate.complete(Unit)
                withTimeout(10_000) { coordinator.awaitCurrentScan() }
                coordinator.state.value shouldBe OutdatedNightScan.Done(freshTargets)

                // Also verify cancel() while idle keeps Idle if a non-cancellable tail finishes alone.
                attempt = 0
                val soloStarted = CompletableDeferred<Unit>()
                val releaseSolo = CompletableDeferred<Unit>()
                val soloFinished = CompletableDeferred<Unit>()
                val coordinator2 = OutdatedNightScanCoordinator(
                    scope = scope,
                    currentVersion = { 1 },
                    scan = { onProgress ->
                        withContext(NonCancellable) {
                            soloStarted.complete(Unit)
                            releaseSolo.await()
                            onProgress(1, 2)
                            try {
                                staleTargets
                            } finally {
                                soloFinished.complete(Unit)
                            }
                        }
                    },
                )
                coordinator2.refresh(force = true)
                withTimeout(10_000) { soloStarted.await() }
                coordinator2.cancel()
                releaseSolo.complete(Unit)
                withTimeout(10_000) { soloFinished.await() }
                coordinator2.state.value shouldBe OutdatedNightScan.Idle
            } finally {
                scope.cancel()
            }
        }
    }

    @Test
    fun `outdated night scan rethrows fatal Error and clears active scan slot`() {
        runBlocking {
            val freshTargets = listOf(
                OutdatedNight(
                    Manga.create().copy(id = 2L, title = "Recovered"),
                    listOf(Chapter.create().copy(id = 202L, mangaId = 2L)),
                ),
            )
            val errorSeen = CompletableDeferred<Throwable>()
            val caughtErrors = mutableListOf<Throwable>()
            val handler = CoroutineExceptionHandler { _, throwable ->
                caughtErrors += throwable
                errorSeen.complete(throwable)
            }
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + handler)
            try {
                var attempt = 0
                val coordinator = OutdatedNightScanCoordinator(
                    scope = scope,
                    currentVersion = { 1 },
                    scan = { onProgress ->
                        if (++attempt == 1) {
                            throw AssertionError("fatal-scan-error")
                        }
                        onProgress(1, 1)
                        freshTargets
                    },
                )

                coordinator.refresh(force = true)
                val uncaught = withTimeout(10_000) { errorSeen.await() }
                uncaught.shouldBeInstanceOf<AssertionError>()
                caughtErrors shouldHaveSize 1
                withTimeout(10_000) { coordinator.awaitCurrentScan() }
                (coordinator.state.value is OutdatedNightScan.Failed) shouldBe false

                // Active scan slot was released in finally so a retry can start immediately.
                coordinator.refresh(force = true)
                withTimeout(10_000) { coordinator.awaitCurrentScan() }
                coordinator.state.value shouldBe OutdatedNightScan.Done(freshTargets)
            } finally {
                scope.cancel()
            }
        }
    }
}
