package mihon.browse

import android.content.Context
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import app.cash.sqldelight.async.coroutines.awaitAsList
import eu.kanade.domain.source.service.SourcePreferences
import eu.kanade.tachiyomi.data.browse.BrowseAnchorLoadManager
import eu.kanade.tachiyomi.data.browse.BrowseAnchorLoadManager.ChunkOutcome
import eu.kanade.tachiyomi.data.notification.Notifications
import eu.kanade.tachiyomi.source.Source
import eu.kanade.tachiyomi.source.model.MangasPage
import eu.kanade.tachiyomi.source.model.SManga
import eu.kanade.tachiyomi.ui.browse.source.browse.BrowseSnapshot
import eu.kanade.tachiyomi.util.system.cancelNotification
import eu.kanade.tachiyomi.util.system.notificationManager
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import tachiyomi.core.common.preference.AndroidPreferenceStore
import tachiyomi.data.Database
import tachiyomi.domain.manga.interactor.NetworkToLocalManga
import tachiyomi.domain.manga.model.Manga
import tachiyomi.domain.manga.repository.MangaRepository
import tachiyomi.domain.source.service.SourceManager
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.IOException
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(AndroidJUnit4::class)
class BrowseSnapshotCheckpointTest {
    @Test
    fun freshRunReplacesAnOlderSnapshotInFeedOrder() = fixture {
        resume.set(1) // Older versions also wrote page one when the initial request failed.
        assertEquals(ChunkOutcome.STOP, manager.runChunk())
        assertEquals(listOf("new", "anchor"), snapshotUrls())
        assertEquals(2, manager.result.value?.loaded)
        for (url in snapshotUrls()) assertEquals(url, repository.getMangaByUrlAndSourceId(url, id)?.title)
    }

    @Test
    fun failedFirstSaveKeepsPreviousSnapshotUntilRetrySucceeds() = fixture {
        writeFailure = IOException("fixture save failed")
        val before = snapshot.get()
        assertEquals(ChunkOutcome.CONTINUE, manager.runChunk())
        assertEquals(before, snapshot.get())
        assertEquals(0, resume.get())
        assertNull(manager.result.value)
        assertNull(repository.getMangaByUrlAndSourceId("new", id))
        writeFailure = null
        assertEquals(ChunkOutcome.STOP, manager.runChunk())
        assertEquals(listOf(1, 1), pages)
        assertEquals(listOf("new", "anchor"), snapshotUrls())
    }

    @Test
    fun cancellationDuringSaveLeavesTheCheckpointUntouched() = fixture {
        val before = snapshot.get()
        val cancelled = CancellationException("fixture stopped")
        writeFailure = cancelled
        val error = runCatching { manager.runChunk() }.exceptionOrNull()
        assertEquals(cancelled, error)
        assertEquals(before, snapshot.get())
        assertEquals(0, resume.get())
        assertEquals(0, prefs.browseAnchorFailStreak.get())
        assertNull(manager.result.value)
    }

    @Test
    fun emptyFeedPreservesTheUsableSnapshotAndReportsZeroNewRows() = fixture {
        snapshot.set(Json.encodeToString(BrowseSnapshot(1, listOf("previous", "anchor", "older"))))
        val before = snapshot.get()
        feed = { pageOf(more = true) }
        assertEquals(ChunkOutcome.CONTINUE, manager.runChunk())
        assertEquals(before, snapshot.get())
        feed = { pageOf() }
        assertEquals(ChunkOutcome.STOP, manager.runChunk())
        assertEquals(before, snapshot.get())
        assertEquals(0, manager.result.value?.loaded)
    }

    @Test
    fun repeatedFailureAfterAnOverlapPausesAtTheUnstoredPage() = fixture {
        snapshot.set(Json.encodeToString(BrowseSnapshot(1, listOf("first"))))
        resume.set(2)
        prefs.browseAnchorChunkPages.set(2)
        feed = { page ->
            if (page == 2) throw IOException("fixture page unavailable")
            pageOf("first", more = true)
        }
        repeat(2) { assertEquals(ChunkOutcome.CONTINUE, manager.runChunk()) }
        assertEquals(ChunkOutcome.STOP, manager.runChunk())
        assertEquals(listOf(1, 2, 1, 2, 1, 2), pages)
        assertEquals(2, resume.get())
        assertEquals(listOf("first"), snapshotUrls())
        assertEquals(false, manager.result.value?.done)
    }

    @Test
    fun restoredJobWaitsForItsSourceThenContinuesTheSavedPage() = fixture {
        prefs.browseAnchorChunkPages.set(1)
        feed = { page -> if (page == 1) pageOf("first", more = true) else pageOf("new", "anchor") }
        assertEquals(ChunkOutcome.CONTINUE, manager.runChunk())
        assertEquals(2, resume.get())
        val saved = snapshot.get()
        ready.value = false
        val restored = newManager()
        coroutineScope {
            val run = async(start = CoroutineStart.UNDISPATCHED) { restored.runChunk() }
            assertFalse(run.isCompleted)
            assertEquals(saved, snapshot.get())
            assertEquals(id, prefs.browseAnchorCrawlActive.get())
            assertEquals(2, resume.get())
            ready.value = true
            assertEquals(ChunkOutcome.STOP, withTimeout(5_000) { run.await() })
        }
        assertEquals(listOf(1, 2), pages)
        assertEquals(listOf("first", "new", "anchor"), snapshotUrls())
        assertEquals(true, restored.result.value?.found)
        assertEquals(0, resume.get())
    }

    @Test
    fun missingSourcePausesWithItsLastCheckpoint() = fixture {
        available = false
        resume.set(4)
        val saved = snapshot.get()
        repeat(2) { assertEquals(ChunkOutcome.CONTINUE, manager.runChunk()) }
        assertEquals(ChunkOutcome.STOP, manager.runChunk())
        assertEquals(emptyList<Int>(), pages)
        assertEquals(saved, snapshot.get())
        assertEquals(4, resume.get())
        assertEquals(-1L, prefs.browseAnchorCrawlActive.get())
        assertEquals(BrowseAnchorLoadManager.Result(id, 2, found = false, done = false), manager.result.value)
    }

    @Test
    fun replacedJobCannotConsumeNewWorkWhileWaitingForSources() = fixture {
        ready.value = false
        resume.set(3)
        val nextSource = id xor 1L
        val saved = snapshot.get()
        coroutineScope {
            val run = async(start = CoroutineStart.UNDISPATCHED) { manager.runChunk() }
            prefs.browseAnchorCrawlActive.set(nextSource)
            ready.value = true
            assertEquals(ChunkOutcome.STOP, withTimeout(5_000) { run.await() })
        }
        assertEquals(nextSource, prefs.browseAnchorCrawlActive.get())
        assertEquals(3, resume.get())
        assertEquals(saved, snapshot.get())
        assertEquals(emptyList<Int>(), pages)
        assertNull(manager.result.value)
    }

    @Test
    fun continueBeforeSourceRegistrationAdmitsTheSavedPage() = fixture {
        prefs.browseAnchorCrawlActive.set(-1L)
        resume.set(4)
        ready.value = false
        val saved = snapshot.get()
        try {
            assertTrue(manager.start(id, "anchor"))
            assertEquals(id, prefs.browseAnchorCrawlActive.get())
            assertEquals(4, manager.state.value.page)
            assertEquals(saved, snapshot.get())
            assertFalse(manager.start(id, "anchor"))
            ready.value = true
            prefs.browseAnchorChunkPages.set(1)
            assertEquals(ChunkOutcome.STOP, manager.runChunk())
            assertEquals(listOf(4), pages)
        } finally {
            manager.cancel()
        }
    }

    @Test
    fun refusedNotificationActionKeepsThePostedRetry() = fixture {
        val sources = Injekt.get<SourceManager>()
        withTimeout(5_000) { sources.isInitialized.first { it } }
        check(sources.get(id) == null)
        val actualAnchor = Injekt.get<SourcePreferences>().browseAnchor(id)
        check(!actualAnchor.isSet())
        available = false
        prefs.browseAnchorFailStreak.set(2)
        fun postedRetry() = context.notificationManager.activeNotifications
            .singleOrNull { it.id == Notifications.ID_ANCHOR_LOAD_COMPLETE }?.notification?.actions?.singleOrNull()
        try {
            actualAnchor.set("anchor")
            assertEquals(ChunkOutcome.STOP, manager.runChunk())
            withTimeout(5_000) { while (postedRetry() == null) delay(25) }
            val action = checkNotNull(postedRetry()).actionIntent
            val delivered = CountDownLatch(1)
            action.send(context, 0, null, { _, _, _, _, _ -> delivered.countDown() }, null)
            assertTrue(delivered.await(5, TimeUnit.SECONDS))
            assertEquals(action, postedRetry()?.actionIntent)
            assertEquals(-1L, Injekt.get<SourcePreferences>().browseAnchorCrawlActive.get())
        } finally {
            actualAnchor.delete()
        }
    }

    private class Fixture(val context: Context) {
        val id = UUID.randomUUID().mostSignificantBits
        val prefName = "snapshot-test-$id"
        val prefs = SourcePreferences(AndroidPreferenceStore(context, context.getSharedPreferences(prefName, 0)))
        val snapshot = prefs.browseSnapshot(id)
        val resume = prefs.browseAnchorResumePage(id)
        val pages = mutableListOf<Int>()
        val ready = MutableStateFlow(true)
        var available = true
        var feed: (Int) -> MangasPage = { pageOf("new", "anchor", "older") }
        var writeFailure: Exception? = null
        val repository: MangaRepository = Injekt.get()
        private val sources: SourceManager = Injekt.get()
        private val source = object : Source by sources.getOrStub(0L) {
            override val id = this@Fixture.id
            override val name = "Snapshot fixture"
            override suspend fun getLatestUpdates(page: Int): MangasPage {
                pages.add(page)
                return feed(page)
            }
        }
        val manager = newManager()

        fun newManager() = BrowseAnchorLoadManager(
            context,
            object : SourceManager by sources {
                override val isInitialized = ready
                override fun get(sourceKey: Long) = source.takeIf { it.id == sourceKey && ready.value && available }
                override fun getOrStub(sourceKey: Long) =
                    source.takeIf { it.id == sourceKey } ?: this@Fixture.sources.getOrStub(sourceKey)
            },
            prefs,
            NetworkToLocalManga(object : MangaRepository by repository {
                override suspend fun insertNetworkManga(manga: List<Manga>): List<Manga> {
                    writeFailure?.let { throw it }
                    return repository.insertNetworkManga(manga)
                }
            }),
        )

        fun snapshotUrls() = Json.decodeFromString<BrowseSnapshot>(snapshot.get()).urls

        fun pageOf(vararg urls: String, more: Boolean = false) = MangasPage(
            urls.map { value ->
                SManga.create().apply {
                    url = value
                    title = value
                }
            },
            more,
        )
    }

    private fun fixture(test: suspend Fixture.() -> Unit) = runBlocking<Unit> {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        assumeTrue(context.packageName == "app.yomitori.yakuyomi.audit")
        check(Injekt.get<SourcePreferences>().browseAnchorCrawlActive.get() == -1L)
        val f = Fixture(context)
        val db = Injekt.get<Database>()
        check(db.mangasQueries.getAllMangaSourceAndUrl().awaitAsList().none { it.source == f.id })
        try {
            f.prefs.browseAnchorCrawlActive.set(f.id)
            f.prefs.browseAnchor(f.id).set("anchor")
            f.snapshot.set(Json.encodeToString(BrowseSnapshot(1, listOf("previous", "anchor"))))
            f.test()
        } finally {
            db.transaction {
                val rows = db.mangasQueries.getAllMangaSourceAndUrl().awaitAsList().filter { it.source == f.id }
                check(rows.all { it.url in setOf("new", "anchor", "older", "first") })
                db.mangasQueries.deleteNonLibraryManga(listOf(f.id), 0)
            }
            // Drain pending apply() writes before removing the fixture file.
            check(context.getSharedPreferences(f.prefName, Context.MODE_PRIVATE).edit().commit())
            context.deleteSharedPreferences(f.prefName)
            context.cancelNotification(Notifications.ID_ANCHOR_LOAD_PROGRESS)
            context.cancelNotification(Notifications.ID_ANCHOR_LOAD_COMPLETE)
        }
    }
}
