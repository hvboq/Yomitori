package eu.kanade.tachiyomi.ui.browse.source.globalsearch

import androidx.lifecycle.ViewModelStore
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.extension.ExtensionManager
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.FilterList
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.Page
import eu.kanade.tachiyomi.source.model.SChapter
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.source.model.SMangaUpdate
import io.kotest.matchers.shouldBe
import io.mockk.coEvery
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.Preference
import tachiyomi.domain.manga.interactor.GetManga
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.source.service.SourceManager
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

class SearchViewModelConcurrencyTest {
    private class TestSearchViewModel(
        sourcePreferences: SourcePreferences,
        sourceManager: SourceManager,
        extensionManager: ExtensionManager,
        networkToLocalManga: NetworkToLocalManga,
        getManga: GetManga,
    ) : SearchViewModel(
        initialState = State(sourceFilter = SourceFilter.All),
        sourcePreferences = sourcePreferences,
        sourceManager = sourceManager,
        extensionManager = extensionManager,
        networkToLocalManga = networkToLocalManga,
        getManga = getManga,
        preferences = sourcePreferences,
    )

    private class FakeSource(
        override val id: Long,
        override val name: String,
        private val inFlight: AtomicInteger,
        private val maxInFlight: AtomicInteger,
    ) : Source {
        override val lang: String = "en"
        override val supportsLatest: Boolean = false

        override suspend fun getPopularManga(page: Int): MangasPage = MangasPage(emptyList(), false)

        override suspend fun getLatestUpdates(page: Int): MangasPage = MangasPage(emptyList(), false)

        override suspend fun getSearchManga(page: Int, query: String, filters: FilterList): MangasPage {
            val current = inFlight.incrementAndGet()
            maxInFlight.accumulateAndGet(current, ::maxOf)
            try {
                val manga = SManga.create().apply {
                    url = "/source/$id/$query"
                    title = "Title-$id-$query"
                }
                return MangasPage(listOf(manga), false)
            } finally {
                inFlight.decrementAndGet()
            }
        }

        override suspend fun getMangaUpdate(
            manga: SManga,
            chapters: List<SChapter>,
            fetchDetails: Boolean,
            fetchChapters: Boolean,
        ): SMangaUpdate = SMangaUpdate(manga, chapters)

        override suspend fun getPageList(chapter: SChapter): List<Page> = emptyList()
    }

    @Test
    fun `twenty concurrent sources releasing together never lose updates or stick in loading`() = runBlocking<Unit> {
        val sourceCount = 20
        val mainDispatcher = Executors.newSingleThreadExecutor { Thread(it, "search-vm-main") }
            .asCoroutineDispatcher()
        Dispatchers.setMain(mainDispatcher)
        val store = ViewModelStore()
        try {
            val inFlight = AtomicInteger()
            val maxInFlight = AtomicInteger()
            val sources = List(sourceCount) { index ->
                FakeSource(
                    id = index.toLong() + 1L,
                    name = "Source-${index.toString().padStart(2, '0')}",
                    inFlight = inFlight,
                    maxInFlight = maxInFlight,
                )
            }

            val enabledLanguagesPref = mockk<Preference<Set<String>>> {
                every { get() } returns setOf("en")
            }
            val disabledSourcesPref = mockk<Preference<Set<String>>> {
                every { get() } returns emptySet()
            }
            val pinnedSourcesPref = mockk<Preference<Set<String>>> {
                every { get() } returns emptySet()
            }
            val filterStatePref = mockk<Preference<Boolean>> {
                every { changes() } returns flowOf(false)
            }
            val sourcePreferences = mockk<SourcePreferences> {
                every { enabledLanguages } returns enabledLanguagesPref
                every { disabledSources } returns disabledSourcesPref
                every { pinnedSources } returns pinnedSourcesPref
                every { globalSearchFilterState } returns filterStatePref
            }
            val sourceManager = mockk<SourceManager> {
                every { getAll() } returns sources
            }
            val extensionManager = mockk<ExtensionManager>(relaxed = true)
            val getManga = mockk<GetManga>(relaxed = true)

            var readyLatch = CountDownLatch(sourceCount)
            var releaseLatch = CountDownLatch(1)
            val networkToLocalManga = mockk<NetworkToLocalManga>()
            coEvery { networkToLocalManga.invoke(any<List<Manga>>()) } answers {
                val input = firstArg<List<Manga>>()
                readyLatch.countDown()
                check(releaseLatch.await(5, TimeUnit.SECONDS)) { "Concurrent release gate timed out" }
                input
            }

            val viewModel = withContext(mainDispatcher) {
                TestSearchViewModel(
                    sourcePreferences = sourcePreferences,
                    sourceManager = sourceManager,
                    extensionManager = extensionManager,
                    networkToLocalManga = networkToLocalManga,
                    getManga = getManga,
                ).also { store.put("search", it) }
            }

            repeat(10) { run ->
                readyLatch = CountDownLatch(sourceCount)
                releaseLatch = CountDownLatch(1)

                withContext(mainDispatcher) {
                    viewModel.updateSearchQuery("query-$run")
                    viewModel.search()
                }

                readyLatch.await(5, TimeUnit.SECONDS) shouldBe true
                releaseLatch.countDown()

                val settled = withTimeout(5_000) {
                    viewModel.state.first { state ->
                        state.items.size == sourceCount &&
                            state.items.values.none { it is SearchItemResult.Loading }
                    }
                }
                settled.items.size shouldBe sourceCount
                settled.items.values.count { it is SearchItemResult.Loading } shouldBe 0
                settled.items.values.count { it is SearchItemResult.Success } shouldBe sourceCount
                settled.progress shouldBe sourceCount
                settled.total shouldBe sourceCount
            }

            (maxInFlight.get() <= 5) shouldBe true
        } finally {
            withContext(mainDispatcher) { store.clear() }
            Dispatchers.resetMain()
            mainDispatcher.close()
        }
    }
}
