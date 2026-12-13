package eu.kanade.tachiyomi.data.nightread

import android.content.Context
import android.net.Uri
import com.hippo.unifile.UniFile
import io.kotest.matchers.collections.shouldContainExactly
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import li.joye.yakuyomi.nightread.NightTier
import org.junit.jupiter.api.Test
import tachiyomi.domain.storage.service.StorageManager

class NightStorageAndPolicyCleanupTest {

    private val page = "012.jpg"
    private val std = NightPages.levelName(page, NightLevel.STANDARD)
    private val more = NightPages.levelName(page, NightLevel.MORE)
    private val stamp = NightPages.rulesStampName(page)
    private val proofs = NightPolicy.names(page, "a".repeat(32), moreDistinct = true)
    private val sameProofs = NightPolicy.names(page, "b".repeat(32), moreDistinct = false)

    @Test
    fun `isNightFile recognizes NightPolicy proofs while excluding revision and translation materials`() {
        (proofs + sameProofs).forEach { proof ->
            NightStorage.isNightFile(proof) shouldBe true
        }
        listOf(
            NightSourceRevision.fileName(page),
            "012.orig.jpg",
            "012.mask.png",
            "012.json",
            "012.jpg.nightboxes.json",
        ).forEach { nonNight ->
            NightStorage.isNightFile(nonNight) shouldBe false
        }
    }

    @Test
    fun `deletionOrder revokes NightPolicy proofs before deleting rendered images and stamps`() {
        val names = listOf(
            NightPages.STAMP_PROBE,
            stamp,
            more,
            "$std.tmp",
            std,
            NightPages.legacyName(page),
            NightPages.tierName(page, NightTier.L1),
            proofs.last(),
            proofs.first(),
            "012.orig.jpg",
        )
        val ordered = NightStorage.deletionOrder(names)
        ordered shouldContainExactly listOf(
            proofs.min(),
            proofs.max(),
            NightPages.legacyName(page),
            NightPages.tierName(page, NightTier.L1),
            std,
            more,
            "$std.tmp",
            stamp,
            NightPages.STAMP_PROBE,
        )
    }

    @Test
    fun `usageOf counts NightPolicy proof files in chapter totals`() {
        val usage = NightStorage.usageOf(
            key = "d/src/manga/ch1",
            chapterId = 42L,
            read = true,
            listing = listOf(
                NightStorage.NightFile(std, 1000L),
                NightStorage.NightFile(proofs.first(), 120L),
                NightStorage.NightFile(proofs.last(), 120L),
                NightStorage.NightFile(NightSourceRevision.fileName(page), 999L),
                NightStorage.NightFile("012.orig.jpg", 5000L),
            ),
        )!!
        usage.files.map { it.name } shouldBe listOf(std, proofs.first(), proofs.last())
        usage.bytes shouldBe 1240L
    }

    @Test
    fun `cleanupPlan collects missing-page, missing-std, and outdated NightPolicy proofs`() {
        val otherPage = "099.jpg"
        val missingPageProofs = NightPolicy.names(otherPage, "c".repeat(32), moreDistinct = true)
        val orphanPage = "013.jpg"
        val orphanProofs = NightPolicy.names(orphanPage, "d".repeat(32), moreDistinct = true)
        val outdatedVersionProofs = proofs.map {
            it.replace(".rules${NightPages.RULES_VERSION}.", ".rules${NightPages.RULES_VERSION + 1}.")
        }
        val currentPolicy = checkNotNull(NightPolicy.parse(proofs.first())).policy
        val wrongPolicyProofs = proofs.map { it.replace(".$currentPolicy.", ".old-rgb-policy.") }

        val listing = buildSet {
            add(std)
            add(more)
            addAll(proofs)
            addAll(missingPageProofs)
            addAll(orphanProofs)
            addAll(outdatedVersionProofs)
            addAll(wrongPolicyProofs)
            add(NightSourceRevision.fileName(page))
            add("012.orig.jpg")
        }

        val doomed = NightPages.cleanupPlan(listing, pageNames = setOf(page, orphanPage))
        doomed shouldBe (missingPageProofs + orphanProofs + outdatedVersionProofs + wrongPolicyProofs).toSet()

        // When directory listing is untrusted (pageNames == null), keep valid current proofs
        // that have a matching std image, while still pruning missing-std and outdated proofs.
        val doomedUntrusted = NightPages.cleanupPlan(listing, pageNames = null)
        doomedUntrusted shouldBe (missingPageProofs + orphanProofs + outdatedVersionProofs + wrongPolicyProofs).toSet()

        val validWithNullPages = setOf(std, more) + proofs
        NightPages.cleanupPlan(validWithNullPages, pageNames = null) shouldBe emptySet()
    }

    @Test
    fun `cleanupPlan preserves valid hashed-stem long UTF-8 page proofs and prunes them when page disappears`() {
        val longPage = "あ".repeat(83) + "ab.png"
        val longNames = NightPages.currentNames(longPage)
        val longProofs = NightPolicy.names(longPage, "e".repeat(32), moreDistinct = true)
        val all = longNames.toSet() + longProofs

        NightPages.cleanupPlan(all, pageNames = setOf(longPage)) shouldBe emptySet()
        NightPages.cleanupPlan(all, pageNames = setOf("other.png")) shouldBe all
    }

    @Test
    fun `NightPump does not open fallback model set when shouldStop becomes true during initial open`() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        val governor = NightGovernor(
            scope = backgroundScope,
            busy = MutableStateFlow(false),
            pagesCap = { 1 },
            heapFree = { 512 * NightConcurrency.MB },
            maxMemory = 512 * NightConcurrency.MB,
            thermalThrottled = { false },
            setNice = { _, _ -> },
            myTid = { 1 },
            now = { testScheduler.currentTime },
            log = {},
            gc = {},
        )
        val pump = NightPump<String, AutoCloseable>(governor, dispatcher)
        var stopped = false
        val opened = mutableListOf<NetKind>()

        pump.run(
            pages = listOf("001.jpg"),
            open = { kind ->
                opened += kind
                stopped = true
                error("aborted warm-up")
            },
            estimate = { 1L },
            page = { _, _ -> NightPageOutcome.DONE },
            onError = { _, _ -> error("unexpected page error") },
            onOomFinal = { error("unexpected oom") },
            shouldStop = { stopped },
        )

        opened shouldBe listOf(NetKind.LOCKED)
    }

    @Test
    fun `NightStorageService resets state to Idle when storageManager root changes`() = runTest {
        val rootChanges = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
        val storageManager = mockk<StorageManager>()
        every { storageManager.changes } returns rootChanges
        every { storageManager.getBaseDirectory() } returns null

        val service = NightStorageService(
            context = mockk<Context>(relaxed = true),
            scope = backgroundScope,
            runningNightChapters = { emptySet() },
            queuedMangas = { emptyList() },
            chapterDirOf = { _, _ -> null },
            awaitOtherScan = {},
            onCleared = { _, _, _ -> },
            storageManagerProvider = { storageManager },
        )
        runCurrent()

        service.forgetChapters(listOf(10L))
        rootChanges.tryEmit(Unit) shouldBe true
        advanceUntilIdle()

        service.state.value shouldBe NightStorageService.State.Idle
        // Also verify direct Uri root change invalidation completes cleanly.
        val rootDir = mockk<UniFile>()
        every { rootDir.uri } returns mockk<Uri>(relaxed = true)
        every { storageManager.getBaseDirectory() } returns rootDir
        service.invalidateForStorageChange()
        service.state.value shouldBe NightStorageService.State.Idle
    }
}
