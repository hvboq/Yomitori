package eu.kanade.tachiyomi.data.translation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import li.joye.yakuyomi.engine.OcrLineProgress
import li.joye.yakuyomi.engine.PageProgress
import li.joye.yakuyomi.engine.Pt
import li.joye.yakuyomi.engine.RegionProgress
import li.joye.yakuyomi.engine.RegionState
import org.junit.jupiter.api.Test
import java.io.IOException
import java.nio.ByteBuffer

class ArchiveTranslationStateTest {
    @Test
    fun `legacy manifest still covers all top level pages`() {
        val fixture = Fixture()
        fixture.files[CompletionManifestCodec.PRIMARY] = CompletionManifestCodec.encode(setOf(PAGE))
        fixture.isComplete() shouldBe true
        fixture.files["002.png"] = byteArrayOf(1)
        fixture.isComplete() shouldBe false
    }

    @Test
    fun `pending journal overrides old completed checkpoints`() {
        val fixture = Fixture()
        fixture.files[CompletionManifestCodec.PRIMARY] = CompletionManifestCodec.encode(setOf(PAGE))
        fixture.files[CompletionManifestCodec.CHECKPOINT_PREFIX + "11111111-1111-1111-1111-111111111111"] =
            CompletionManifestCodec.encode(setOf(PAGE))
        fixture.commit()
        fixture.isComplete() shouldBe false
    }

    @Test
    fun `missing commit and WIP cannot revive stale completion over partial pixels`() {
        val fixture = Fixture()
        fixture.files[CompletionManifestCodec.PRIMARY] = CompletionManifestCodec.encode(setOf(PAGE))
        fixture.commit()
        fixture.files.keys.removeAll { it.endsWith(".commit") || it.endsWith(".wip") }
        val before = fixture.files.mapValues { it.value.copyOf() }
        fixture.isComplete() shouldBe false
        fixture.assertUnchanged(before)
    }

    @Test
    fun `aborted preparation with unchanged source does not erase prior legacy completion`() {
        val fixture = Fixture()
        fixture.files[CompletionManifestCodec.PRIMARY] = CompletionManifestCodec.encode(setOf(PAGE))
        fixture.crashBeforeWip = true
        shouldThrow<AssertionError> { fixture.commit() }
        val before = fixture.files.mapValues { it.value.copyOf() }
        fixture.isComplete() shouldBe true
        fixture.assertUnchanged(before)
    }

    @Test
    fun `verified completion tombstone survives missing manifest`() {
        val fixture = Fixture()
        val pending = fixture.commit()
        fixture.commit(base = pending.revision, complete = true)
        fixture.isComplete() shouldBe true
    }

    @Test
    fun `completed journal must verify original output mask and visible page`() {
        listOf("original", "snapshot", "mask", "page").forEach { damaged ->
            withClue(damaged) {
                val fixture = Fixture()
                val state = fixture.commit(complete = true)
                val path = when (damaged) {
                    "original" -> ".yakuyomi/${state.original.name}"
                    "snapshot" -> ".yakuyomi/${state.outputSnapshotName}"
                    "mask" -> ".yakuyomi/${state.rawMaskSnapshotName}"
                    else -> PAGE
                }
                fixture.files[path] = fixture.files.getValue(path) + byteArrayOf(1)
                fixture.isComplete() shouldBe false
            }
        }
    }

    @Test
    fun `complete marker cannot override unresolved OCR payload`() {
        val fixture = Fixture()
        fixture.commit(complete = true, pendingPayload = true)
        fixture.isComplete() shouldBe false
    }

    @Test
    fun `unknown OCR schema fails completion without mutating archive`() {
        val fixture = Fixture()
        fixture.commit(complete = true, payload = "{\"schemaVersion\":999}")
        val before = fixture.files.mapValues { it.value.copyOf() }
        fixture.isComplete() shouldBe false
        fixture.assertUnchanged(before)
    }

    @Test
    fun `committed WIP is validated without attempting read only cleanup`() {
        val fixture = Fixture()
        fixture.commit(complete = true)
        val (name, bytes) = checkNotNull(fixture.lastWip)
        fixture.files[name] = bytes
        val before = fixture.files.mapValues { it.value.copyOf() }
        fixture.isComplete() shouldBe true
        fixture.assertUnchanged(before)
    }

    @Test
    fun `unfinished WIP never rolls back an archive during completion query`() {
        val fixture = Fixture()
        fixture.files[CompletionManifestCodec.PRIMARY] = CompletionManifestCodec.encode(setOf(PAGE))
        fixture.crashBeforeCommit = true
        shouldThrow<AssertionError> { fixture.commit(complete = true) }
        val before = fixture.files.mapValues { it.value.copyOf() }
        fixture.isComplete() shouldBe false
        fixture.assertUnchanged(before)
    }

    @Test
    fun `empty archive is never complete`() {
        ArchiveTranslationState.isComplete(emptySet(), emptySet()) { null } shouldBe false
    }

    @Test
    fun `completed migration verifies its captured baseline without modifying the archive`() {
        val fixture = Fixture()
        val previousOutput = "previous successful translation".toByteArray()
        fixture.files[PAGE] = previousOutput
        val baseline = PartialPageStore.InitialBaseline(previousOutput, PartialPageStore.sha256(previousOutput))
        val state = fixture.commit(complete = true, baseline = baseline)
        fixture.isComplete() shouldBe true
        val baselinePath = ".yakuyomi/${state.initialBaselineSnapshotName}"
        fixture.files[baselinePath] = fixture.files.getValue(baselinePath) + byteArrayOf(1)
        val before = fixture.files.mapValues { it.value.copyOf() }
        fixture.isComplete() shouldBe false
        fixture.assertUnchanged(before)
    }

    @Test
    fun `unknown stored translation context cannot validate archive completion`() {
        val fixture = Fixture()
        fixture.commit(complete = true, safeContext = "{\"schemaVersion\":999}")
        val before = fixture.files.mapValues { it.value.copyOf() }
        fixture.isComplete() shouldBe false
        fixture.assertUnchanged(before)
    }

    @Test
    fun `unresolved captured source transactions force incomplete even with complete manifest`() {
        for (stage in listOf("prepare", "pending", "replacePage", "tornCommit")) {
            withClue(stage) {
                val fixture = Fixture()
                fixture.files[CompletionManifestCodec.PRIMARY] = CompletionManifestCodec.encode(setOf(PAGE))
                fixture.isComplete() shouldBe true
                fixture.afterCapture = { operation, name ->
                    val stop = when (stage) {
                        "prepare" -> operation == "createMaterial" && name.endsWith(".prepare")
                        "pending" -> operation == "createMaterial" && name.endsWith(".pending")
                        "replacePage" -> operation == "replacePage"
                        "tornCommit" -> operation == "createMaterial" && name.endsWith(".commit")
                        else -> false
                    }
                    if (stop) {
                        if (stage == "tornCommit") fixture.files[".yakuyomi/$name"] = "torn commit".toByteArray()
                        throw ProcessDeath()
                    }
                }
                shouldThrow<ProcessDeath> { fixture.replaceCapture() }
                if (stage == "tornCommit") {
                    fixture.files[CompletionManifestCodec.PRIMARY] = CompletionManifestCodec.encode(setOf(PAGE))
                }
                val before = fixture.snapshot()
                fixture.isComplete() shouldBe false
                fixture.assertUnchanged(before)
            }
        }
    }

    @Test
    fun `corrupt and orphan captured source authority force incomplete even with complete manifest`() {
        val cases = listOf(
            "corruptPrepare",
            "oversizedPrepare",
            "orphanCommit",
            "orphanPending",
            "orphanRollback",
            "commitWithoutPending",
        )
        for (damage in cases) {
            withClue(damage) {
                val fixture = Fixture()
                val archiveId = if (damage == "orphanRollback") {
                    fixture.files[CompletionManifestCodec.PRIMARY] = CompletionManifestCodec.encode(setOf(PAGE))
                    fixture.failOnceOnReplacePage()
                    shouldThrow<IOException> { fixture.replaceCapture() }
                    fixture.files.keys.single { it.endsWith(".rollback") }
                        .removePrefix(".yakuyomi/").removeSuffix(".rollback")
                } else {
                    val receipt = fixture.replaceCapture(previousComplete = false)
                    fixture.files[CompletionManifestCodec.PRIMARY] = CompletionManifestCodec.encode(setOf(PAGE))
                    receipt.archiveId
                }
                fixture.isComplete() shouldBe true
                when (damage) {
                    "corruptPrepare" -> fixture.files.getValue(".yakuyomi/$archiveId.prepare")[0] = 0
                    "oversizedPrepare" -> fixture.files[".yakuyomi/$archiveId.prepare"] = ByteArray(128 * 1024 + 1)
                    "orphanCommit" -> {
                        fixture.files.remove(".yakuyomi/$archiveId.prepare")
                        fixture.files.remove(".yakuyomi/$archiveId.pending")
                    }
                    "orphanPending" -> {
                        fixture.files.remove(".yakuyomi/$archiveId.prepare")
                        fixture.files.remove(".yakuyomi/$archiveId.commit")
                    }
                    "orphanRollback" -> {
                        fixture.files.remove(".yakuyomi/$archiveId.prepare")
                        fixture.files.remove(".yakuyomi/$archiveId.pending")
                    }
                    "commitWithoutPending" -> fixture.files.remove(".yakuyomi/$archiveId.pending")
                }
                val before = fixture.snapshot()
                fixture.isComplete() shouldBe false
                fixture.assertUnchanged(before)
            }
        }
    }

    @Test
    fun `verified committed and rolled back captured source records allow complete archive`() {
        val committed = Fixture()
        committed.files[CompletionManifestCodec.PRIMARY] = CompletionManifestCodec.encode(setOf(PAGE))
        val receipt = committed.replaceCapture()
        committed.files.containsKey(".yakuyomi/${receipt.archiveId}.commit") shouldBe true
        committed.isComplete() shouldBe false
        committed.files[PAGE] = "translated after recapture".toByteArray()
        committed.files[CompletionManifestCodec.PRIMARY] = CompletionManifestCodec.encode(setOf(PAGE))
        val committedBefore = committed.snapshot()
        committed.isComplete() shouldBe true
        committed.assertUnchanged(committedBefore)

        val rolledBack = Fixture()
        rolledBack.files[CompletionManifestCodec.PRIMARY] = CompletionManifestCodec.encode(setOf(PAGE))
        rolledBack.failOnceOnReplacePage()
        shouldThrow<IOException> { rolledBack.replaceCapture() }
        rolledBack.files.keys.any { it.endsWith(".rollback") } shouldBe true
        val rolledBackBefore = rolledBack.snapshot()
        rolledBack.isComplete() shouldBe true
        rolledBack.assertUnchanged(rolledBackBefore)
    }

    @Test
    fun `unusable manifests fail completion even beside a verified completed journal`() {
        val verified = CompletionManifestCodec.encode(setOf(PAGE))
        val corrupt = verified.copyOf().apply { this[indexOf('\n'.code.toByte()) + 1] = 'g'.code.toByte() }
        val unknownVersion = "YOMITORI-MANIFEST-999\nunsupported".toByteArray()
        val oversized = ByteArray(CompletionManifestCodec.MAX_BYTES + 1)
        val checkpoint = CompletionManifestCodec.CHECKPOINT_PREFIX + "11111111-1111-1111-1111-111111111111"
        val unusableSets = mapOf(
            "corruptPrimary" to mapOf(CompletionManifestCodec.PRIMARY to corrupt),
            "unknownVersionPrimary" to mapOf(CompletionManifestCodec.PRIMARY to unknownVersion),
            "oversizedPrimary" to mapOf(CompletionManifestCodec.PRIMARY to oversized),
            "legacyCheckpointOnly" to mapOf(checkpoint to "$PAGE\n".toByteArray()),
            "allPresentUnusable" to mapOf(
                CompletionManifestCodec.PRIMARY to corrupt,
                CompletionManifestCodec.PREVIOUS to unknownVersion,
                checkpoint to corrupt,
            ),
        )
        for ((label, manifests) in unusableSets) {
            withClue(label) {
                val fixture = Fixture()
                fixture.commit(complete = true)
                fixture.isComplete() shouldBe true
                fixture.files.putAll(manifests)
                val before = fixture.snapshot()
                fixture.isComplete() shouldBe false
                fixture.assertUnchanged(before)
            }
        }

        val recoveredByCheckpoint = Fixture()
        recoveredByCheckpoint.commit(complete = true)
        recoveredByCheckpoint.files[CompletionManifestCodec.PRIMARY] = corrupt
        recoveredByCheckpoint.files[checkpoint] = CompletionManifestCodec.encode(emptySet())
        val recoveredBefore = recoveredByCheckpoint.snapshot()
        recoveredByCheckpoint.isComplete() shouldBe true
        recoveredByCheckpoint.assertUnchanged(recoveredBefore)

        val manifestRecovery = Fixture()
        manifestRecovery.files[CompletionManifestCodec.PRIMARY] = corrupt
        manifestRecovery.files[checkpoint] = verified
        val manifestBefore = manifestRecovery.snapshot()
        manifestRecovery.isComplete() shouldBe true
        manifestRecovery.assertUnchanged(manifestBefore)
    }

    @Test
    fun `listed but unreadable manifest cannot be masked by another valid snapshot`() {
        val complete = CompletionManifestCodec.encode(setOf(PAGE))
        val primary = CompletionManifestCodec.PRIMARY
        val previous = CompletionManifestCodec.PREVIOUS
        ArchiveTranslationState.isComplete(setOf(PAGE), setOf(PAGE, primary, previous)) { name ->
            if (name == previous) complete.inputStream() else null
        } shouldBe false
    }

    @Test
    fun `completedPagesReturnsOnlyConfirmedCompleteImages`() {
        val fixture = Fixture()
        fixture.addPage("002.png", "second page bytes".toByteArray())
        fixture.addPage("003.png", "third page bytes".toByteArray())
        fixture.files[CompletionManifestCodec.PRIMARY] = CompletionManifestCodec.encode(setOf(PAGE, "002.png"))
        fixture.commitPage("003.png", complete = false)

        val before = fixture.snapshot()
        fixture.completedPages() shouldBe setOf(PAGE, "002.png")
        fixture.assertUnchanged(before)
    }

    @Test
    fun `completedPagesExcludesPageWithPendingWipOrPendingJournalOverLegacyManifest`() {
        val fixture = Fixture()
        fixture.addPage("002.png", "second page bytes".toByteArray())
        fixture.addPage("003.png", "third page bytes".toByteArray())
        fixture.files[CompletionManifestCodec.PRIMARY] =
            CompletionManifestCodec.encode(setOf(PAGE, "002.png", "003.png"))
        fixture.files[CompletionManifestCodec.CHECKPOINT_PREFIX + "22222222-2222-2222-2222-222222222222"] =
            CompletionManifestCodec.encode(setOf(PAGE, "002.png", "003.png"))

        // 002.png has a pending journal overriding the older manifest checkpoint.
        fixture.commitPage("002.png", complete = false)

        // 003.png has an unfinished WIP overriding the older manifest checkpoint.
        fixture.crashBeforeCommit = true
        shouldThrow<AssertionError> { fixture.commitPage("003.png", complete = true) }
        fixture.crashBeforeCommit = false

        val before = fixture.snapshot()
        fixture.completedPages() shouldBe setOf(PAGE)
        fixture.assertUnchanged(before)
    }

    @Test
    fun `completedPagesReturnsNullOnCorruptManifestOrPendingCapture`() {
        val corruptFixture = Fixture()
        val verified = CompletionManifestCodec.encode(setOf(PAGE))
        val corrupt = verified.copyOf().apply { this[indexOf('\n'.code.toByte()) + 1] = 'g'.code.toByte() }
        corruptFixture.files[CompletionManifestCodec.PRIMARY] = corrupt
        corruptFixture.completedPages() shouldBe null

        val captureFixture = Fixture()
        captureFixture.files[CompletionManifestCodec.PRIMARY] = verified
        captureFixture.afterCapture = { operation, name ->
            if (operation == "createMaterial" && name.endsWith(".pending")) {
                throw ProcessDeath()
            }
        }
        shouldThrow<ProcessDeath> { captureFixture.replaceCapture() }
        captureFixture.completedPages() shouldBe null
    }

    private class ProcessDeath : Error()

    private class Fixture {
        val files = mutableMapOf(PAGE to "exact source bytes".toByteArray())
        var lastWip: Pair<String, ByteArray>? = null
        var crashBeforeCommit = false
        var crashBeforeWip = false
        var afterCapture: ((String, String) -> Unit)? = null
        private val original = PartialPageStore.Original(
            OriginalMaterial.exactName(PAGE),
            PartialPageStore.sha256(files.getValue(PAGE)),
            files.getValue(PAGE).size.toLong(),
        )
        private val io = object : PartialPageStore.Io, CapturedSourceStore.Io {
            override fun materialNames(): Set<String> = files.keys.filter { it.startsWith(".yakuyomi/") }
                .mapTo(HashSet()) { it.removePrefix(".yakuyomi/") }
            override fun readMaterial(name: String, maxBytes: Int): ByteArray? = files[".yakuyomi/$name"]
            override fun readPage(name: String, maxBytes: Int): ByteArray? = files[name]
            override fun replacePage(name: String, bytes: ByteArray): Boolean {
                files[name] = bytes.copyOf()
                afterCapture?.invoke("replacePage", name)
                return true
            }
            override fun createMaterial(name: String, bytes: ByteArray): Boolean {
                if (crashBeforeCommit && name.endsWith(".commit")) throw AssertionError("Simulated process death")
                if (crashBeforeWip &&
                    name.endsWith(".wip")
                ) {
                    throw AssertionError("Simulated process death before page write")
                }
                val path = ".yakuyomi/$name"
                if (path in files) return false
                files[path] = bytes.copyOf()
                if (name.endsWith(".wip")) lastWip = path to bytes.copyOf()
                afterCapture?.invoke("createMaterial", name)
                return true
            }
            override fun deleteMaterial(name: String): Boolean = files.remove(".yakuyomi/$name") != null
            override fun replaceMaterial(name: String, bytes: ByteArray): Boolean {
                files[".yakuyomi/$name"] = bytes.copyOf()
                return true
            }
        }
        private val store = PartialPageStore(io)
        private val captureStore = CapturedSourceStore(io)

        init {
            files[".yakuyomi/${original.name}"] = files.getValue(PAGE).copyOf()
        }

        fun replaceCapture(previousComplete: Boolean = true): CapturedSourceStore.Receipt =
            captureStore.replace(PAGE, "new captured source".toByteArray(), setOf(original.name), previousComplete, {
                files[CompletionManifestCodec.PRIMARY] =
                    CompletionManifestCodec.encode(if (it) setOf(PAGE) else emptySet())
            })

        fun failOnceOnReplacePage() {
            var failed = false
            afterCapture = { operation, _ ->
                if (!failed && operation == "replacePage") {
                    failed = true
                    throw IOException("Simulated captured page write failure")
                }
            }
        }

        fun snapshot(): Map<String, ByteArray> = files.mapValues { it.value.copyOf() }

        fun addPage(pageName: String, bytes: ByteArray) {
            files[pageName] = bytes.copyOf()
            files[".yakuyomi/${OriginalMaterial.exactName(pageName)}"] = bytes.copyOf()
        }

        fun commitPage(
            pageName: String,
            base: String? = null,
            complete: Boolean = false,
            pendingPayload: Boolean = !complete,
            payload: String = progress(pendingPayload),
            baseline: PartialPageStore.InitialBaseline? = null,
            safeContext: String? = null,
        ): PartialPageStore.State {
            val origBytes = files.getValue(".yakuyomi/${OriginalMaterial.exactName(pageName)}")
            val pageOriginal = PartialPageStore.Original(
                OriginalMaterial.exactName(pageName),
                PartialPageStore.sha256(origBytes),
                origBytes.size.toLong(),
            )
            return store.commit(
                pageName,
                pageOriginal,
                WIDTH,
                HEIGHT,
                payload,
                (if (complete) "complete output" else "partial output").toByteArray(),
                mask(),
                base,
                complete,
                initialBaseline = baseline,
                safeContextPayload = safeContext,
            )
        }

        fun commit(
            base: String? = null,
            complete: Boolean = false,
            pendingPayload: Boolean = !complete,
            payload: String = progress(pendingPayload),
            baseline: PartialPageStore.InitialBaseline? = null,
            safeContext: String? = null,
        ): PartialPageStore.State = store.commit(
            PAGE, original, WIDTH, HEIGHT, payload,
            (if (complete) "complete output" else "partial output").toByteArray(), mask(), base, complete,
            initialBaseline = baseline,
            safeContextPayload = safeContext,
        )

        fun isComplete(): Boolean = ArchiveTranslationState.isComplete(
            files.keys.filter { '/' !in it && it.endsWith(".png") }.toSet(),
            files.keys.toSet(),
        ) { files[it]?.inputStream() }

        fun completedPages(): Set<String>? = ArchiveTranslationState.completedPages(
            files.keys.filter { '/' !in it && it.endsWith(".png") }.toSet(),
            files.keys.toSet(),
        ) { files[it]?.inputStream() }

        fun assertUnchanged(before: Map<String, ByteArray>) {
            files.keys shouldBe before.keys
            before.forEach { (name, bytes) ->
                withClue(name) { files.getValue(name).contentEquals(bytes) shouldBe true }
            }
        }
    }

    companion object {
        private const val PAGE = "001.png"
        private const val WIDTH = 4
        private const val HEIGHT = 6

        private fun progress(pending: Boolean): String = OcrProgressCodec.encode(
            PageProgress(
                WIDTH,
                HEIGHT,
                listOf(
                    RegionProgress(
                        0,
                        if (pending) RegionState.OCR_PENDING else RegionState.TRANSLATED,
                        listOf(
                            OcrLineProgress(
                                listOf(Pt(0f, 0f), Pt(4f, 0f), Pt(4f, 6f), Pt(0f, 6f)),
                                1f,
                                "v",
                                if (pending) "" else "source",
                            ),
                        ),
                        "v",
                        translatedText = if (pending) "" else "번역",
                    ),
                ),
            ),
        )

        // Storage-format fixture only. These tests do not assert native PNG decoding.
        private fun mask(): ByteArray = ByteArray(33).also { bytes ->
            byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10).copyInto(bytes)
            ByteBuffer.wrap(bytes).apply {
                position(8)
                putInt(13)
                put("IHDR".toByteArray())
                putInt(WIDTH)
                putInt(HEIGHT)
            }
        }
    }
}
