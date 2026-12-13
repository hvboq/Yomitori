package eu.kanade.tachiyomi.ui.reader.loader

import com.hippo.unifile.UniFile
import eu.kanade.tachiyomi.data.translation.PageTranslator
import eu.kanade.tachiyomi.data.translation.model.TranslationFailureCode
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.ui.reader.model.ReaderChapter
import eu.kanade.tachiyomi.ui.reader.model.ReaderPage
import io.kotest.matchers.shouldBe
import io.mockk.mockk
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.withContext
import org.junit.jupiter.api.Test
import tachiyomi.domain.chapter.model.Chapter

/** The real stored command owner runs against neutral storage/native callbacks, not a copied actor. */
@OptIn(ExperimentalCoroutinesApi::class)
class StoredPageTranslationControllerTest {
    @Test
    fun completedSelectionDoesNotTranslateAfterEditAndExplicitRetryUsesFreshScope() = runTest {
        var current = "first"
        val admitted = mutableListOf<Pair<OnlineTranslatedPageLoader.StoredPage, String>>()
        val fixture = fixture { stored, _ ->
            admitted += stored to current
            translated()
        }
        try {
            fixture.complete += fixture.targets[0]
            fixture.controller.select(fixture.pages[0], translate = true)
            runCurrent()
            current = "edited"
            fixture.controller.select(fixture.pages[0], translate = true)
            runCurrent()
            admitted.isEmpty() shouldBe true
            fixture.controller.select(fixture.pages[0], translate = true, explicitRetry = true, retryVersion = 1)
            runCurrent()
            admitted shouldBe listOf(fixture.targets[0] to "edited")
        } finally {
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `loading and prefetch never infer and only exact selected pages are admitted`() = runTest {
        val calls = mutableListOf<OnlineTranslatedPageLoader.StoredPage>()
        val fixture = fixture { stored, _ ->
            calls += stored
            translated()
        }
        try {
            fixture.loader.getPages().forEach { fixture.loader.loadPage(it) }
            runCurrent()
            calls shouldBe emptyList()
            fixture.controller.select(fixture.pages[0], translate = false)
            fixture.controller.select(ReaderPage(0).apply { chapter = fixture.chapter }, translate = true)
            runCurrent()
            calls shouldBe emptyList()
            fixture.controller.select(fixture.pages[0], translate = true)
            runCurrent()
            calls shouldBe listOf(fixture.targets[0])
            fixture.loader.loadPage(fixture.pages[1])
            runCurrent()
            calls shouldBe listOf(fixture.targets[0])
            fixture.controller.select(fixture.pages[1], translate = true)
            runCurrent()
            calls shouldBe listOf(fixture.targets[0], fixture.targets[1])
        } finally {
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `completed pages skip while a partial result needs one explicit manual retry`() = runTest {
        val manual = mutableListOf<Boolean>()
        val fixture = fixture { _, isManual ->
            manual += isManual
            if (isManual) {
                translated()
            } else {
                PageTranslator.SinglePageOutcome(
                    PageTranslator.SinglePageResult.PARTIAL,
                    true,
                )
            }
        }
        fixture.complete.add(fixture.targets[1])
        try {
            fixture.controller.select(fixture.pages[0], translate = true)
            runCurrent()
            fixture.controller.progress.value?.result shouldBe PageTranslator.SinglePageResult.PARTIAL
            fixture.controller.select(fixture.pages[1], translate = true)
            runCurrent()
            fixture.controller.progress.value?.result shouldBe PageTranslator.SinglePageResult.TRANSLATED
            fixture.controller.select(fixture.pages[0], translate = true)
            runCurrent()
            manual shouldBe listOf(false)
            fixture.controller.progress.value?.result shouldBe PageTranslator.SinglePageResult.PARTIAL
            fixture.controller.select(fixture.pages[0], translate = true, explicitRetry = true, retryVersion = 7)
            runCurrent()
            fixture.controller.select(fixture.pages[0], translate = true, explicitRetry = true, retryVersion = 7)
            runCurrent()
            manual shouldBe listOf(false, true)
            fixture.controller.progress.value?.retryVersion shouldBe 7L
            fixture.controller.progress.value?.result shouldBe PageTranslator.SinglePageResult.TRANSLATED
        } finally {
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `native drain precedes the next selected page and cancels old terminal delivery`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val order = mutableListOf<String>()
        var first = true
        val fixture = fixture { _, _ ->
            if (first) {
                first = false
                order += "first-enter"
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                order += "first-exit"
            } else {
                order += "second-enter"
            }
            translated()
        }
        try {
            fixture.controller.select(fixture.pages[0], translate = true, explicitRetry = true, retryVersion = 1)
            runCurrent()
            entered.isCompleted shouldBe true
            fixture.controller.select(fixture.pages[1], translate = true, explicitRetry = true, retryVersion = 2)
            runCurrent()
            order shouldBe listOf("first-enter")
            release.complete(Unit)
            runCurrent()
            order shouldBe listOf("first-enter", "first-exit", "second-enter")
            fixture.refreshed shouldBe listOf(fixture.pages[0], fixture.pages[1])
            val terminal = fixture.controller.progress.value!!
            terminal.page shouldBe fixture.pages[1]
            terminal.retryVersion shouldBe 2L
            terminal.matchesSelection(fixture.pages[0], 1, fixture.loader, fixture.chapter, fixture.chapter) shouldBe
                false
            terminal.matchesSelection(fixture.pages[1], 2, fixture.loader, fixture.chapter, fixture.chapter) shouldBe
                true
        } finally {
            release.complete(Unit)
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `superseded queued selection never cancels or starts newer work`() = runTest {
        val calls = mutableListOf<OnlineTranslatedPageLoader.StoredPage>()
        val fixture = fixture { stored, _ ->
            calls += stored
            translated()
        }
        try {
            fixture.controller.select(fixture.pages[0], true)
            fixture.controller.select(fixture.pages[1], true)
            fixture.controller.select(fixture.pages[0], true, explicitRetry = true, retryVersion = 8)
            runCurrent()
            calls shouldBe listOf(fixture.targets[0])
            fixture.controller.progress.value?.retryVersion shouldBe 8L
        } finally {
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `stop acknowledgement waits for native and automatic revisits preserve explicit stop`() = runTest {
        val release = CompletableDeferred<Unit>()
        val calls = mutableListOf<Boolean>()
        val fixture = fixture { _, manual ->
            calls += manual
            if (calls.size == 1) withContext(NonCancellable) { release.await() }
            translated()
        }
        try {
            fixture.controller.select(fixture.pages[0], true)
            runCurrent()
            fixture.controller.stop()
            val stop = async { fixture.controller.stopAndJoin() }
            runCurrent()
            stop.isCompleted shouldBe false
            release.complete(Unit)
            runCurrent()
            stop.isCompleted shouldBe true
            fixture.controller.progress.value shouldBe null
            fixture.controller.select(fixture.pages[0], true)
            runCurrent()
            calls shouldBe listOf(false)
            fixture.controller.select(fixture.pages[0], true, explicitRetry = true, retryVersion = 3)
            runCurrent()
            calls shouldBe listOf(false, true)
        } finally {
            release.complete(Unit)
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `an exclusive restore drains inference and blocks following page until its write closes`() = runTest {
        val release = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val calls = mutableListOf<OnlineTranslatedPageLoader.StoredPage>()
        val fixture = fixture { stored, _ ->
            calls += stored
            translated()
        }
        try {
            fixture.controller.select(fixture.pages[0], translate = false)
            runCurrent()
            val write = async {
                fixture.controller.withExclusivePageOperation(fixture.pages[0]) {
                    entered.complete(Unit)
                    release.await()
                    true
                }
            }
            runCurrent()
            entered.isCompleted shouldBe true
            fixture.controller.select(fixture.pages[1], true)
            runCurrent()
            calls shouldBe emptyList()
            write.isCompleted shouldBe false
            release.complete(Unit)
            runCurrent()
            write.await() shouldBe true
            calls shouldBe listOf(fixture.targets[1])
            fixture.controller.select(fixture.pages[0], true)
            runCurrent()
            calls shouldBe listOf(fixture.targets[1])
        } finally {
            release.complete(Unit)
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `recycle still acknowledges a waiting handoff only after native exits`() = runTest {
        val release = CompletableDeferred<Unit>()
        val fixture = fixture { _, _ ->
            withContext(NonCancellable) { release.await() }
            translated()
        }
        try {
            fixture.controller.select(fixture.pages[0], true)
            runCurrent()
            val stop = async { fixture.controller.stopAndJoin() }
            runCurrent()
            fixture.loader.recycle()
            fixture.controller.recycle()
            runCurrent()
            stop.isCompleted shouldBe false
            release.complete(Unit)
            runCurrent()
            stop.isCompleted shouldBe true
            fixture.controller.progress.value shouldBe null
            fixture.refreshed shouldBe listOf(fixture.pages[0])
        } finally {
            release.complete(Unit)
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `same page object with a different URI authority cannot reuse an old terminal`() = runTest {
        val calls = mutableListOf<OnlineTranslatedPageLoader.StoredPage>()
        val fixture = fixture { stored, _ ->
            calls += stored
            PageTranslator.SinglePageOutcome(
                PageTranslator.SinglePageResult.NOT_TRANSLATED,
                false,
                TranslationFailureCode.SERVER_TIMEOUT,
            )
        }
        try {
            fixture.controller.select(fixture.pages[0], true)
            runCurrent()
            fixture.controller.progress.value?.failureCode shouldBe TranslationFailureCode.SERVER_TIMEOUT
            fixture.authorities[fixture.pages[0]] = "new-authority"
            fixture.resolved[fixture.pages[0]] = fixture.targets[1]
            fixture.controller.select(fixture.pages[0], true, retryVersion = 4)
            runCurrent()
            calls shouldBe listOf(fixture.targets[0], fixture.targets[1])
            fixture.controller.progress.value?.retryVersion shouldBe 4L
        } finally {
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `a managed partial to complete commit is observed without inference or a stale retry notice`() = runTest {
        var calls = 0
        val fixture =
            fixture { _, _ ->
                calls++
                PageTranslator.SinglePageOutcome(PageTranslator.SinglePageResult.PARTIAL, true)
            }
        try {
            fixture.controller.select(fixture.pages[0], true, explicitRetry = true, retryVersion = 2)
            runCurrent()
            fixture.controller.progress.value?.result shouldBe PageTranslator.SinglePageResult.PARTIAL
            fixture.complete.add(fixture.targets[0])
            fixture.complete.add(fixture.targets[1])
            fixture.controller.onStoredPageChanged(fixture.pages[0])
            runCurrent()
            calls shouldBe 1
            fixture.controller.progress.value shouldBe null
            fixture.controller.select(fixture.pages[1], true)
            runCurrent()
            fixture.controller.select(fixture.pages[0], true)
            runCurrent()
            calls shouldBe 1
            fixture.controller.progress.value?.result shouldBe PageTranslator.SinglePageResult.TRANSLATED
            fixture.controller.progress.value?.retryVersion shouldBe 0L
        } finally {
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `revoked completion never republishes a prior success or starts an automatic repair`() = runTest {
        var calls = 0
        val fixture = fixture { _, _ ->
            calls++
            translated()
        }
        fixture.complete.add(fixture.targets[1])
        try {
            fixture.controller.select(fixture.pages[0], true)
            runCurrent()
            fixture.controller.progress.value?.result shouldBe PageTranslator.SinglePageResult.TRANSLATED
            // A previously successful callback is not a substitute for the current durable check.
            fixture.controller.select(fixture.pages[1], true)
            runCurrent()
            fixture.controller.select(fixture.pages[0], true)
            runCurrent()
            calls shouldBe 1
            fixture.controller.progress.value shouldBe null
            fixture.complete.add(fixture.targets[0])
            fixture.controller.onStoredPageChanged(fixture.pages[0])
            runCurrent()
            fixture.complete.remove(fixture.targets[0])
            fixture.controller.onStoredPageChanged(fixture.pages[0])
            runCurrent()
            calls shouldBe 1
            fixture.controller.progress.value shouldBe null
            fixture.controller.select(fixture.pages[0], true, explicitRetry = true, retryVersion = 6)
            runCurrent()
            calls shouldBe 2
        } finally {
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `recycled owners cannot admit an exclusive write before controller teardown`() = runTest {
        val fixture = fixture { _, _ -> translated() }
        try {
            fixture.controller.select(fixture.pages[0], false)
            runCurrent()
            fixture.loader.recycle()
            var writes = 0
            fixture.controller.withExclusivePageOperation(fixture.pages[0]) {
                writes++
                true
            } shouldBe false
            writes shouldBe 0
        } finally {
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `webtoon non selected owned page allows exclusive operation while handoff still rejects`() = runTest {
        val fixture = fixture { _, _ -> translated() }
        try {
            fixture.controller.select(fixture.pages[1], false)
            runCurrent()

            var writes = 0
            fixture.controller.withExclusivePageOperation(fixture.pages[0]) {
                writes++
                true
            } shouldBe true
            writes shouldBe 1

            // Chapter handoff clears selection and must still reject subsequent operations.
            fixture.controller.stopAndJoin(keepSelection = false)
            fixture.controller.withExclusivePageOperation(fixture.pages[0]) {
                writes++
                true
            } shouldBe false
            writes shouldBe 1
        } finally {
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `passive partial status needs no resolve refresh or inference`() = runTest {
        var calls = 0
        val fixture = fixture { _, _ ->
            calls++
            translated()
        }
        fixture.partial.add(fixture.pages[0])
        try {
            fixture.controller.select(fixture.pages[0], translate = false)
            runCurrent()
            fixture.controller.progress.value?.stage shouldBe OnlineTranslatedPageLoader.Stage.STORED_PARTIAL
            fixture.controller.progress.value?.result shouldBe PageTranslator.SinglePageResult.PARTIAL
            fixture.controller.progress.value?.retryVersion shouldBe 0L
            calls shouldBe 0
            fixture.resolveReads shouldBe emptyList()
            fixture.refreshed shouldBe emptyList()
            fixture.controller.select(fixture.pages[1], translate = false)
            runCurrent()
            fixture.controller.progress.value shouldBe null
            fixture.resolveReads shouldBe emptyList()
            fixture.controller.select(fixture.pages[0], true, explicitRetry = true, retryVersion = 4)
            runCurrent()
            calls shouldBe 1
            fixture.controller.progress.value?.stage shouldBe OnlineTranslatedPageLoader.Stage.FINISHED
        } finally {
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `master gate resets status without losing write selection`() = runTest {
        var enabled = false
        var calls = 0
        val fixture = fixture(pendingEnabled = { enabled }) { _, _ ->
            calls++
            translated()
        }
        fixture.partial.add(fixture.pages[0])
        try {
            fixture.controller.select(fixture.pages[0], false, retryVersion = 9)
            runCurrent()
            fixture.pendingReads shouldBe emptyList()
            fixture.controller.progress.value shouldBe null
            enabled = true
            fixture.controller.select(fixture.pages[0], false, retryVersion = 9)
            runCurrent()
            fixture.controller.progress.value?.stage shouldBe OnlineTranslatedPageLoader.Stage.STORED_PARTIAL
            enabled = false
            fixture.controller.select(fixture.pages[0], false, retryVersion = 9)
            runCurrent()
            fixture.controller.progress.value shouldBe null
            fixture.pendingReads shouldBe listOf(fixture.pages[0])
            fixture.controller.select(fixture.pages[1], false)
            runCurrent()
            var writes = 0
            fixture.controller.withExclusivePageOperation(fixture.pages[1]) {
                writes++
                true
            } shouldBe true
            writes shouldBe 1
            calls shouldBe 0
            fixture.resolveReads shouldBe emptyList()
        } finally {
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `explicit stop prevents a passive badge until an actual manual retry`() = runTest {
        var calls = 0
        val fixture = fixture { _, _ ->
            calls++
            translated()
        }
        fixture.partial.add(fixture.pages[0])
        try {
            fixture.controller.select(fixture.pages[0], false)
            runCurrent()
            fixture.controller.progress.value?.stage shouldBe OnlineTranslatedPageLoader.Stage.STORED_PARTIAL
            fixture.controller.stop()
            runCurrent()
            fixture.controller.select(fixture.pages[0], false)
            runCurrent()
            fixture.controller.progress.value shouldBe null
            fixture.pendingReads shouldBe listOf(fixture.pages[0])
            calls shouldBe 0
            fixture.controller.select(fixture.pages[0], true, explicitRetry = true, retryVersion = 1)
            runCurrent()
            calls shouldBe 1
        } finally {
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `late passive lookup cannot follow a newer page selection`() = runTest {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var calls = 0
        val fixture = fixture(pendingRead = { page ->
            if (page.index == 0) {
                entered.complete(Unit)
                withContext(NonCancellable) { release.await() }
                true
            } else {
                false
            }
        }) { _, _ ->
            calls++
            translated()
        }
        try {
            fixture.controller.select(fixture.pages[0], false)
            runCurrent()
            entered.isCompleted shouldBe true
            fixture.controller.select(fixture.pages[1], false)
            runCurrent()
            release.complete(Unit)
            runCurrent()
            fixture.controller.progress.value shouldBe null
            calls shouldBe 0
            fixture.resolveReads shouldBe emptyList()
            fixture.refreshed shouldBe emptyList()
        } finally {
            release.complete(Unit)
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `passive storage errors do not announce a failed translation`() = runTest {
        var calls = 0
        val fixture = fixture(pendingRead = { throw java.io.IOException("unavailable metadata") }) { _, _ ->
            calls++
            translated()
        }
        try {
            fixture.controller.select(fixture.pages[0], false)
            runCurrent()
            fixture.controller.progress.value shouldBe null
            calls shouldBe 0
            fixture.resolveReads shouldBe emptyList()
            fixture.refreshed shouldBe emptyList()
        } finally {
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `managed changes refresh passive hints without resolve or inference`() = runTest {
        var calls = 0
        val fixture = fixture { _, _ ->
            calls++
            translated()
        }
        fixture.partial.add(fixture.pages[0])
        try {
            fixture.controller.select(fixture.pages[0], false)
            runCurrent()
            fixture.controller.onStoredPageChanged(fixture.pages[0])
            runCurrent()
            fixture.controller.progress.value?.stage shouldBe OnlineTranslatedPageLoader.Stage.STORED_PARTIAL
            fixture.partial.clear()
            fixture.complete.add(fixture.targets[0])
            fixture.controller.onStoredPageChanged(fixture.pages[0])
            runCurrent()
            fixture.controller.progress.value shouldBe null
            fixture.partial.add(fixture.pages[0])
            fixture.controller.onStoredPageChanged(fixture.pages[0])
            runCurrent()
            fixture.controller.progress.value?.stage shouldBe OnlineTranslatedPageLoader.Stage.STORED_PARTIAL
            calls shouldBe 0
            fixture.resolveReads shouldBe emptyList()
            fixture.refreshed shouldBe emptyList()
        } finally {
            fixture.controller.recycle()
            runCurrent()
        }
    }

    @Test
    fun `error status and unresolved stored page publish SOURCE_IMAGE_UNAVAILABLE`() = runTest {
        val fixture = fixture { _, _ -> translated() }
        try {
            fixture.pages[0].status = Page.State.Error(RuntimeException("download failed"))
            fixture.controller.select(fixture.pages[0], translate = true)
            runCurrent()
            fixture.controller.progress.value?.let { progress ->
                progress.stage shouldBe OnlineTranslatedPageLoader.Stage.FAILED
                progress.result shouldBe PageTranslator.SinglePageResult.NOT_TRANSLATED
                progress.failureCode shouldBe TranslationFailureCode.SOURCE_IMAGE_UNAVAILABLE
            } ?: error("Expected failure progress for Page.State.Error")

            fixture.resolved.remove(fixture.pages[1])
            fixture.controller.select(fixture.pages[1], translate = true)
            runCurrent()
            fixture.controller.progress.value?.let { progress ->
                progress.stage shouldBe OnlineTranslatedPageLoader.Stage.FAILED
                progress.result shouldBe PageTranslator.SinglePageResult.NOT_TRANSLATED
                progress.failureCode shouldBe TranslationFailureCode.SOURCE_IMAGE_UNAVAILABLE
            } ?: error("Expected failure progress for unresolved stored page")
        } finally {
            fixture.controller.recycle()
            runCurrent()
        }
    }

    private fun TestScope.fixture(
        pendingRead: (suspend (ReaderPage) -> Boolean)? = null,
        pendingEnabled: () -> Boolean = { true },
        translate: suspend (OnlineTranslatedPageLoader.StoredPage, Boolean) -> PageTranslator.SinglePageOutcome,
    ): Fixture {
        val loader = NeutralLoader()
        val chapter = ReaderChapter(Chapter.create().copy(id = 20, mangaId = 10)).apply { pageLoader = loader }
        val pages = listOf(ReaderPage(0), ReaderPage(1)).onEach {
            it.chapter = chapter
            it.status = Page.State.Ready
        }
        loader.pages = pages
        val targets = List(2) { OnlineTranslatedPageLoader.StoredPage(mockk<UniFile>(), mockk<UniFile>()) }
        val authorities = pages.mapIndexed { index, page -> page to "authority-$index" }.toMap().toMutableMap()
        val resolved = pages.zip(targets).toMap().toMutableMap()
        val complete = mutableSetOf<OnlineTranslatedPageLoader.StoredPage>()
        val partial = mutableSetOf<ReaderPage>()
        val pendingReads = mutableListOf<ReaderPage>()
        val resolveReads = mutableListOf<ReaderPage>()
        val refreshed = mutableListOf<ReaderPage>()
        val controller = StoredPageTranslationController(
            owner = loader,
            owns = { page -> chapter.pageLoader === loader && pages.any { it === page } },
            identity = { authorities[it] },
            resolve = {
                resolveReads += it
                resolved[it]
            },
            completed = { it in complete },
            translate = translate,
            refresh = { page, _ -> refreshed += page },
            pending = { page ->
                pendingReads += page
                pendingRead?.invoke(page) ?: (page in partial)
            },
            pendingEnabled = pendingEnabled,
            scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(testScheduler)),
        )
        return Fixture(
            loader, chapter, pages, targets, authorities, resolved, complete, partial, pendingReads,
            resolveReads, refreshed, controller,
        )
    }

    private data class Fixture(
        val loader: NeutralLoader,
        val chapter: ReaderChapter,
        val pages: List<ReaderPage>,
        val targets: List<OnlineTranslatedPageLoader.StoredPage>,
        val authorities: MutableMap<ReaderPage, String>,
        val resolved: MutableMap<ReaderPage, OnlineTranslatedPageLoader.StoredPage>,
        val complete: MutableSet<OnlineTranslatedPageLoader.StoredPage>,
        val partial: MutableSet<ReaderPage>,
        val pendingReads: MutableList<ReaderPage>,
        val resolveReads: MutableList<ReaderPage>,
        val refreshed: MutableList<ReaderPage>,
        val controller: StoredPageTranslationController,
    )

    private class NeutralLoader : PageLoader() {
        var pages: List<ReaderPage> = emptyList()
        override var isLocal = true
        override suspend fun getPages(): List<ReaderPage> = pages
    }

    private fun translated() = PageTranslator.SinglePageOutcome(PageTranslator.SinglePageResult.TRANSLATED, true)
}
