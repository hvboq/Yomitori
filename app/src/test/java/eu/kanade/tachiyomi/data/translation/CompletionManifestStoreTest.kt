package eu.kanade.tachiyomi.data.translation

import io.kotest.assertions.throwables.shouldThrow
import io.kotest.assertions.withClue
import io.kotest.matchers.shouldBe
import org.junit.jupiter.api.Test
import java.io.IOException

class CompletionManifestStoreTest {
    @Test
    fun `changed pages use initial snapshot and three verified writes before cleaning old checkpoints`() {
        val previous = setOf("001.png")
        val updated = previous + "002.png"
        val oldCheckpoint = CompletionManifestCodec.CHECKPOINT_PREFIX + "11111111-1111-1111-1111-111111111111"
        val files = mutableMapOf(
            CompletionManifestCodec.PRIMARY to CompletionManifestCodec.encode(previous),
            oldCheckpoint to CompletionManifestCodec.encode(previous),
        )
        val events = mutableListOf<String>()
        val snapshots = mutableListOf<Map<String, ByteArray>>()
        val writes = mutableListOf<Pair<String, ByteArray>>()
        val deleted = mutableListOf<String>()
        val store = CompletionManifestStore(
            readFiles = {
                events += "read"
                files.toMap().also(snapshots::add)
            },
            write = { name, bytes ->
                events += "write:$name"
                writes += name to bytes.copyOf()
                files[name] = bytes.copyOf()
                true
            },
            delete = { name ->
                events += "delete:$name"
                deleted += name
                files.remove(name)
            },
        )

        store.commit(updated)

        withClue("One authoritative initial read plus three independent write readbacks; cleanup needs no fifth read") {
            snapshots.size shouldBe 4
        }
        writes.size shouldBe 3
        val recovery = writes[0].first
        val completed = writes[2].first
        CompletionManifestCodec.isCheckpoint(recovery) shouldBe true
        writes[1].first shouldBe CompletionManifestCodec.PRIMARY
        CompletionManifestCodec.isCheckpoint(completed) shouldBe true
        (recovery != completed && recovery != oldCheckpoint && completed != oldCheckpoint) shouldBe true
        writes.map { CompletionManifestCodec.decode(it.second) } shouldBe listOf(previous, updated, updated)
        snapshots[0].keys shouldBe setOf(CompletionManifestCodec.PRIMARY, oldCheckpoint)
        for (index in writes.indices) {
            CompletionManifestCodec.decode(snapshots[index + 1].getValue(writes[index].first)) shouldBe
                if (index == 0) previous else updated
        }
        events.take(7) shouldBe listOf(
            "read",
            "write:$recovery",
            "read",
            "write:${CompletionManifestCodec.PRIMARY}",
            "read",
            "write:$completed",
            "read",
        )
        events.drop(7).toSet() shouldBe setOf("delete:$oldCheckpoint", "delete:$recovery")
        deleted.toSet() shouldBe setOf(oldCheckpoint, recovery)
        files.keys shouldBe setOf(CompletionManifestCodec.PRIMARY, completed)
        CompletionManifestCodec.resolve(files) shouldBe updated
    }

    @Test
    fun `invalid or unreadable final readback keeps prior recovery and performs no cleanup`() {
        for (fault in listOf("invalid bytes", "read failure")) {
            withClue(fault) {
                val previous = setOf("001.png")
                val updated = previous + "002.png"
                val oldCheckpoint = CompletionManifestCodec.CHECKPOINT_PREFIX + "11111111-1111-1111-1111-111111111111"
                val oldBytes = CompletionManifestCodec.encode(previous)
                val files = mutableMapOf(
                    CompletionManifestCodec.PRIMARY to oldBytes.copyOf(),
                    oldCheckpoint to oldBytes.copyOf(),
                )
                val writes = mutableListOf<String>()
                val deleted = mutableListOf<String>()
                val readFailure = IOException("Synthetic final completion readback failure")
                var reads = 0
                val store = CompletionManifestStore(
                    readFiles = {
                        reads++
                        if (reads == 4 && fault == "read failure") throw readFailure
                        files.toMap().let { snapshot ->
                            if (reads == 4) {
                                val completed = writes.last()
                                snapshot + (completed to snapshot.getValue(completed).dropLast(1).toByteArray())
                            } else {
                                snapshot
                            }
                        }
                    },
                    write = { name, bytes ->
                        writes += name
                        files[name] = bytes.copyOf()
                        true
                    },
                    delete = { name ->
                        deleted += name
                        files.remove(name)
                    },
                )

                val failure = shouldThrow<Exception> { store.commit(updated) }

                if (fault == "read failure") {
                    (failure === readFailure) shouldBe true
                } else {
                    (failure is IllegalStateException) shouldBe true
                }
                reads shouldBe 4
                writes.size shouldBe 3
                deleted shouldBe emptyList()
                files.getValue(oldCheckpoint).contentEquals(oldBytes) shouldBe true
                CompletionManifestCodec.decode(files.getValue(writes.first())) shouldBe previous
                CompletionManifestCodec.decode(files.getValue(CompletionManifestCodec.PRIMARY)) shouldBe updated
                CompletionManifestCodec.resolve(files) shouldBe updated
            }
        }
    }

    @Test
    fun `completed checkpoint failure retains validated primary and prior recovery until retry`() {
        val files = mutableMapOf<String, ByteArray>()
        var failCompleted = false
        var checkpointsWritten = 0
        val store = CompletionManifestStore(
            readFiles = { files.toMap() },
            write = { name, bytes ->
                val checkpoint = CompletionManifestCodec.isCheckpoint(name)
                if (checkpoint) checkpointsWritten++
                val fail = failCompleted && checkpoint && checkpointsWritten == 2
                files[name] = if (fail) bytes.copyOf(bytes.size / 2) else bytes
                !fail
            },
            delete = { files.remove(it) },
        )
        store.commit(setOf("001.png"))
        val previous = files.filterKeys(CompletionManifestCodec::isCheckpoint).keys.single()
        val previousBytes = files.getValue(previous).copyOf()
        checkpointsWritten = 0
        failCompleted = true
        shouldThrow<IllegalStateException> { store.commit(setOf("001.png", "002.png")) }
        files.getValue(previous).contentEquals(previousBytes) shouldBe true
        CompletionManifestCodec.decode(files.getValue(CompletionManifestCodec.PRIMARY)) shouldBe
            setOf("001.png", "002.png")
        CompletionManifestCodec.resolve(files) shouldBe setOf("001.png", "002.png")
        failCompleted = false
        store.commit(setOf("001.png", "002.png"))
        CompletionManifestCodec.resolve(files) shouldBe setOf("001.png", "002.png")
        files.filterKeys(CompletionManifestCodec::isCheckpoint).size shouldBe 1
    }

    @Test
    fun `partial checkpoint write after primary corruption preserves the sole good recovery copy`() {
        val files = mutableMapOf<String, ByteArray>()
        var failCheckpoint = false
        val store = CompletionManifestStore(
            readFiles = { files.toMap() },
            write = { name, bytes ->
                val fail = failCheckpoint && CompletionManifestCodec.isCheckpoint(name)
                files[name] = if (fail) bytes.copyOf(bytes.size / 2) else bytes
                !fail
            },
            delete = { files.remove(it) },
        )
        store.commit(setOf("001.png"))
        val originalCheckpoint = files.filterKeys(CompletionManifestCodec::isCheckpoint).keys.single()
        val checkpointBytes = files.getValue(originalCheckpoint).copyOf()
        files[CompletionManifestCodec.PRIMARY] = "001.png\n002.png".toByteArray()
        failCheckpoint = true
        shouldThrow<IllegalStateException> { store.commit(setOf("001.png", "002.png")) }
        files.getValue(originalCheckpoint).contentEquals(checkpointBytes) shouldBe true
        CompletionManifestCodec.resolve(files) shouldBe setOf("001.png")
    }

    @Test
    fun `partial primary and falsely successful checkpoint writes never lose committed pages`() {
        val files = mutableMapOf<String, ByteArray>()
        var failure = ""
        val store = CompletionManifestStore(
            readFiles = { files.toMap() },
            write = { name, bytes ->
                val truncate = (failure == "primary" && name == CompletionManifestCodec.PRIMARY) ||
                    (failure == "checkpoint" && CompletionManifestCodec.isCheckpoint(name))
                files[name] = if (truncate) bytes.copyOf(bytes.size - 1) else bytes
                true // Provider reports success, but verification must reject the incomplete bytes.
            },
            delete = { files.remove(it) },
        )
        store.commit(setOf("001.png"))
        failure = "primary"
        shouldThrow<IllegalStateException> { store.commit(setOf("001.png", "002.png")) }
        CompletionManifestCodec.resolve(files) shouldBe setOf("001.png")
        failure = "checkpoint"
        shouldThrow<IllegalStateException> { store.commit(setOf("001.png", "002.png")) }
        CompletionManifestCodec.resolve(files) shouldBe setOf("001.png")
        failure = ""
        store.commit(setOf("001.png", "002.png"))
        CompletionManifestCodec.resolve(files) shouldBe setOf("001.png", "002.png")
        files.filterKeys(CompletionManifestCodec::isCheckpoint).size shouldBe 1
    }

    @Test
    fun `shrinking commit skips redundant superset recovery checkpoint and detects surviving stale checkpoints`() {
        val oldCheckpoint = CompletionManifestCodec.CHECKPOINT_PREFIX + "22222222-2222-2222-2222-222222222222"
        val initial = setOf("001.png", "002.png")
        val reduced = setOf("002.png")
        val files = mutableMapOf(
            CompletionManifestCodec.PRIMARY to CompletionManifestCodec.encode(initial),
            oldCheckpoint to CompletionManifestCodec.encode(initial),
        )
        val writes = mutableListOf<Pair<String, Set<String>>>()
        var refuseDelete = true
        val store = CompletionManifestStore(
            readFiles = { files.toMap() },
            write = { name, bytes ->
                writes += name to checkNotNull(CompletionManifestCodec.decode(bytes))
                files[name] = bytes.copyOf()
                true
            },
            delete = { name ->
                if (!refuseDelete) files.remove(name)
            },
        )

        // When delete fails to retire the stale superset checkpoint, commit must fail explicitly
        // rather than silently resurrecting the removed page, and must not write a brand-new
        // superset recovery checkpoint since oldCheckpoint already covered initial.
        shouldThrow<IllegalStateException> { store.commit(reduced) }
        writes.map { it.second } shouldBe listOf(reduced, reduced)

        refuseDelete = false
        writes.clear()
        store.commit(reduced)
        CompletionManifestCodec.resolve(files) shouldBe reduced
        files.filterKeys(CompletionManifestCodec::isCheckpoint).size shouldBe 1
    }

    @Test
    fun `single overlay commitManifest matches double overlay parity across pending, complete, corrupt, and known`() {
        val mask = ByteArray(33).apply {
            byteArrayOf(-119, 80, 78, 71, 13, 10, 26, 10).copyInto(this)
            this[11] = 13
            "IHDR".toByteArray().copyInto(this, 12)
            this[19] = 4
            this[23] = 3
        }
        val materials = linkedMapOf<String, ByteArray>()
        val pages = mutableMapOf<String, ByteArray>()
        val io = object : PartialPageStore.Io {
            override fun materialNames(): Set<String> = materials.keys.toSet()
            override fun readMaterial(name: String, maxBytes: Int): ByteArray? = materials[name]?.copyOf()
            override fun createMaterial(name: String, bytes: ByteArray): Boolean {
                if (name in materials) return false
                materials[name] = bytes.copyOf()
                return true
            }

            override fun deleteMaterial(name: String): Boolean = materials.remove(name) != null
            override fun readPage(name: String, maxBytes: Int): ByteArray? = pages[name]?.copyOf()
            override fun replacePage(name: String, bytes: ByteArray): Boolean {
                pages[name] = bytes.copyOf()
                return true
            }
        }
        val partialStore = PartialPageStore(io)

        fun commitJournal(page: String, complete: Boolean) {
            val origBytes = "orig-$page".toByteArray()
            val origName = OriginalMaterial.exactName(page)
            materials[origName] = origBytes.copyOf()
            pages[page] = origBytes.copyOf()
            partialStore.commit(
                pageName = page,
                original = PartialPageStore.Original(
                    origName,
                    PartialPageStore.sha256(origBytes),
                    origBytes.size.toLong(),
                ),
                width = 4,
                height = 3,
                progressPayload = "{\"regions\":[]}",
                outputBytes = "out-$page".toByteArray(),
                rawMaskBytes = mask,
                baseRevision = null,
                complete = complete,
            )
        }

        commitJournal("known-pending.png", complete = false)
        commitJournal("known-complete.png", complete = true)
        commitJournal("legacy-now-pending.png", complete = false)
        commitJournal("known-corrupt.png", complete = true)
        val corruptPrefix = "partial-${PartialPageStore.sha256("known-corrupt.png".toByteArray())}-"
        val corruptRecord = materials.keys.single { it.startsWith(corruptPrefix) && it.endsWith(".record") }
        materials[corruptRecord] = byteArrayOf(0)

        val legacy = linkedSetOf("legacy-plain.png", "legacy-now-pending.png")
        val known = linkedSetOf("known-plain.png", "known-pending.png", "known-complete.png", "known-corrupt.png")

        val doubleOverlay = partialStore.applyDoneOverlay(partialStore.applyDoneOverlay(legacy) + known)
        val singleOverlay = partialStore.applyDoneOverlay(
            legacy + known,
            materials.keys.filterTo(LinkedHashSet()) { it.startsWith("partial-") },
        )

        val expected = setOf("legacy-plain.png", "known-plain.png", "known-complete.png")
        singleOverlay shouldBe expected
        singleOverlay shouldBe doubleOverlay

        val manifestFiles = mutableMapOf(
            CompletionManifestCodec.PRIMARY to CompletionManifestCodec.encode(legacy),
        )
        val writes = mutableListOf<String>()
        var reads = 0
        val manifestStore = CompletionManifestStore(
            readFiles = {
                reads++
                manifestFiles.toMap()
            },
            write = { name, bytes ->
                writes += name
                manifestFiles[name] = bytes.copyOf()
                true
            },
            delete = { manifestFiles.remove(it) },
        )
        manifestStore.commit(singleOverlay)

        CompletionManifestCodec.resolve(manifestFiles) shouldBe expected
        writes.size shouldBe 3
        // Initial read + 3 write readbacks + removal verification read because legacy-now-pending.png was removed.
        reads shouldBe 5
    }
}
