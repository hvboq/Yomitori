package tachiyomi.data.source

import android.os.SystemClock
import androidx.paging.PagingSource.LoadParams
import androidx.paging.PagingSource.LoadResult
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SManga
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.shouldBe
import io.kotest.matchers.types.shouldBeInstanceOf
import io.mockk.coEvery
import io.mockk.coVerify
import io.mockk.every
import io.mockk.mockk
import io.mockk.mockkStatic
import io.mockk.unmockkStatic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.junit.jupiter.api.AfterEach
import org.junit.jupiter.api.BeforeEach
import org.junit.jupiter.api.Test
import tachiyomi.core.common.preference.InMemoryPreferenceStore
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository

class SourcePagingTest {
    private val source = mockk<Source> { every { id } returns 1L }
    private val repository = mockk<MangaRepository>()
    private val pager = object : BaseSourcePagingSource(
        source,
        NetworkToLocalManga(repository),
        InMemoryPreferenceStore(),
    ) {
        override suspend fun requestNextPage(currentPage: Int) = source.getPopularManga(currentPage)
    }
    private val refresh = LoadParams.Refresh<Long>(null, 25, false)
    private val append = LoadParams.Append(2L, 25, false)

    @BeforeEach
    fun setClock() {
        mockkStatic(SystemClock::class)
        var now = 0L
        every { SystemClock.elapsedRealtime() } answers {
            now += 10_000L
            now
        }
    }

    @AfterEach
    fun restoreClock() = unmockkStatic(SystemClock::class)

    @Test
    fun `empty refresh shows no results and empty terminal append ends normally`() = runBlocking<Unit> {
        coEvery { source.getPopularManga(any()) } returns MangasPage(emptyList(), false)
        pager.load(refresh).shouldBeInstanceOf<LoadResult.Error<Long, Manga>>().throwable
            .shouldBeInstanceOf<NoResultsException>()
        val terminal = pager.load(append).shouldBeInstanceOf<LoadResult.Page<Long, Manga>>()
        terminal.data shouldBe emptyList()
        terminal.nextKey shouldBe null
        coVerify(exactly = 0) { repository.insertNetworkManga(any()) }
    }

    @Test
    fun `a failed save can retry every new manga and still deduplicates subsequent pages`() = runBlocking<Unit> {
        coEvery { source.getPopularManga(1) } returns MangasPage(results("/a", "/b", "/a"), true)
        coEvery { source.getPopularManga(2) } returns MangasPage(results("/b", "/c"), false)
        val writes = mutableListOf<List<String>>()
        coEvery { repository.insertNetworkManga(any()) } answers {
            val manga = firstArg<List<Manga>>()
            writes.add(manga.map { it.url })
            if (writes.size == 1) error("Fixture storage failure")
            manga
        }
        pager.load(refresh).shouldBeInstanceOf<LoadResult.Error<Long, Manga>>()
        val retry = pager.load(refresh).shouldBeInstanceOf<LoadResult.Page<Long, Manga>>()
        retry.data.map { it.url } shouldBe listOf("/a", "/b")
        retry.nextKey shouldBe 2L
        val last = pager.load(append).shouldBeInstanceOf<LoadResult.Page<Long, Manga>>()
        last.data.map { it.url } shouldBe listOf("/c")
        last.nextKey shouldBe null
        writes shouldBe listOf(listOf("/a", "/b"), listOf("/a", "/b"), listOf("/c"))
    }

    @Test
    fun `cancelling a source request propagates to Paging`() = runBlocking<Unit> {
        coEvery { source.getPopularManga(1) } throws CancellationException("Fixture cancellation")
        shouldThrow<CancellationException> { pager.load(refresh) }
    }

    @Test
    fun `an overlapping append and a retry can deliver rows from a cancelled save`() = runBlocking<Unit> {
        val saving = CompletableDeferred<Unit>()
        val readNext = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        coEvery { source.getPopularManga(1) } returns MangasPage(results("/a", "/b"), true)
        coEvery { source.getPopularManga(2) } coAnswers {
            readNext.complete(Unit)
            MangasPage(results("/b", "/c"), false)
        }
        coEvery { repository.insertNetworkManga(any()) } coAnswers {
            if (saving.complete(Unit)) withContext(NonCancellable) { finish.await() }
            firstArg<List<Manga>>()
        }
        val load = launch { pager.load(refresh) }
        try {
            withTimeout(5_000) { saving.await() }
            val next = async { pager.load(append) }
            withTimeout(5_000) { readNext.await() }
            load.cancel()
            finish.complete(Unit)
            val page = next.await().shouldBeInstanceOf<LoadResult.Page<Long, Manga>>()
            page.data.map { it.url } shouldBe listOf("/b", "/c")
        } finally {
            finish.complete(Unit)
        }
        load.join()
        pager.load(refresh).shouldBeInstanceOf<LoadResult.Page<Long, Manga>>().data.map { it.url } shouldBe listOf("/a")
    }

    private fun results(vararg urls: String) = urls.map { url ->
        SManga.create().apply {
            this.url = url
            title = "Fixture"
        }
    }
}
