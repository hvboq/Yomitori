package eu.kanade.tachiyomi.data.translation

import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import li.joye.yakuyomi.engine.GlossaryEntry
import li.joye.yakuyomi.engine.TranslationPromptOptions
import org.junit.jupiter.api.Assertions.assertArrayEquals
import org.junit.jupiter.api.Assertions.assertEquals
import org.junit.jupiter.api.Assertions.assertThrows
import org.junit.jupiter.api.Assertions.assertTrue
import org.junit.jupiter.api.Test
import org.junit.jupiter.api.io.TempDir
import java.nio.ByteBuffer
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.StandardOpenOption.CREATE_NEW
import java.nio.file.StandardOpenOption.READ
import java.nio.file.StandardOpenOption.WRITE
import java.nio.file.attribute.PosixFilePermissions

class MangaTranslationGlossaryStoreTest {
    @TempDir lateinit var root: Path
    private val owner = glossaryOwner(7, "/one")
    private val key = MangaGlossaryKey(1, owner)
    private var current: String? = owner
    private fun store(fs: PosixFileSupport = Nio) = MangaTranslationGlossaryStore(root.toFile(), fs) { current }
    private fun options(name: String, target: String = name, style: String = "") =
        TranslationPromptOptions(listOf(GlossaryEntry(name, target)), style)

    @Test fun freshStoreReopensGlobalAndOnlyItsOwner(): Unit = runBlocking {
        val store = store()
        val global = options("default", style = "global-style")
        store.save(null, null, global)
        store.save(key, null, options("name"))
        val reopened = store()
        assertEquals(global, reopened.effective(null))
        val local = reopened.effective(1, owner)
        assertEquals(listOf("default", "name"), local.glossary.map { it.source })
        assertEquals("global-style", local.styleNote)
        val snap = reopened.openEditor(key)
        assertEquals(GlossarySaveResult.SAVED, reopened.save(key, snap.revision, TranslationPromptOptions.EMPTY))
        assertEquals(global, reopened.effective(1))
        assertEquals(
            "rw-------",
            PosixFilePermissions.toString(
                Files.getPosixFilePermissions(root.resolve("translation-glossaries/global.json")),
            ),
        )
    }

    @Test fun allowsNonPrivateFilesDirAnchorWhileEnforcingPrivateGlossaryDir(): Unit = runBlocking {
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxrwxr-x"))
        val store = store()
        val original = options("initial")
        assertEquals(GlossarySaveResult.SAVED, store.save(null, null, original))

        val folder = root.resolve("translation-glossaries")
        val file = folder.resolve("global.json")
        assertEquals(PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(folder))
        assertEquals(PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file))
        val reopened = store()
        assertEquals(original, reopened.effective(null))

        val revision = reopened.openEditor(null).revision
        val prior = Files.readAllBytes(file)
        Files.setPosixFilePermissions(folder, PosixFilePermissions.fromString("rwxr-xr-x"))
        val readFailure = assertThrows(GlossaryStoreException::class.java) { runBlocking { reopened.effective(null) } }
        assertEquals(GlossaryError.STORAGE, readFailure.error)
        val saveFailure = assertThrows(GlossaryStoreException::class.java) {
            runBlocking { reopened.save(null, revision, options("replacement")) }
        }
        assertEquals(GlossaryError.STORAGE, saveFailure.error)
        assertArrayEquals(prior, Files.readAllBytes(file))
    }

    @Test fun cleanupFailureInSaveFinallyPreservesStaleOwnerAndCancellation(): Unit = runBlocking {
        var failCleanup = false
        val fs = object : PosixFileSupport by Nio {
            override fun lstat(path: Path): GlossaryFileIdentity? {
                if (failCleanup && path.fileName.toString().startsWith("tmp-")) {
                    throw java.io.IOException("cleanup-lstat-failed")
                }
                return Nio.lstat(path)
            }
        }
        var staleCalls = 0
        val staleStore = MangaTranslationGlossaryStore(root.toFile(), fs) {
            if (staleCalls++ == 0) {
                owner
            } else {
                failCleanup = true
                null
            }
        }
        val stale = assertThrows(GlossaryStoreException::class.java) {
            runBlocking { staleStore.save(key, null, options("stale")) }
        }
        assertEquals(GlossaryError.STALE_OWNER, stale.error)

        failCleanup = false
        val job = kotlinx.coroutines.Job()
        var cancelCalls = 0
        val cancellingStore = MangaTranslationGlossaryStore(root.toFile(), fs) {
            if (cancelCalls++ > 0) {
                failCleanup = true
                job.cancel()
            }
            owner
        }
        assertThrows(kotlinx.coroutines.CancellationException::class.java) {
            runBlocking(job) { cancellingStore.save(key, null, options("cancelled")) }
        }
    }

    @Test fun sourceOwnerMismatchAndReusedIdNeverExposeOldTerms(): Unit = runBlocking {
        val store = store()
        store.save(key, null, options("orphan-secret"))
        val old = store.openEditor(key)
        val rebound = MangaGlossaryKey(1, glossaryOwner(8, "/one"))
        current = rebound.ownerSha256
        val clean = store.openEditor(rebound)
        assertEquals(TranslationPromptOptions.EMPTY, clean.own)
        assertEquals(old.revision, clean.revision)
        assertThrows(GlossaryStoreException::class.java) { runBlocking { store.save(key, old.revision, old.own) } }
        val saves = listOf("x", "y").map { async { store.save(rebound, clean.revision, options(it)) } }.awaitAll()
        assertEquals(setOf(GlossarySaveResult.SAVED, GlossarySaveResult.CONFLICT), saves.toSet())
        current = null
        assertTrue(store.effective(1).isEmpty())
        assertThrows(GlossaryStoreException::class.java) { runBlocking { store.effective(1, rebound.ownerSha256) } }
    }

    @Test fun maskedGlobalEditsAndOverflowPreserveLocalTerms(): Unit = runBlocking {
        val store = store()
        val defaults = TranslationPromptOptions(List(100) { GlossaryEntry("a$it", "default") }, "default-style")
        store.save(null, null, defaults)
        val all = TranslationPromptOptions(List(100) { GlossaryEntry("z$it", "local") }, "own-style")
        store.save(key, null, all)
        val snap = store.openEditor(key)
        assertEquals(all, snap.preview().first)
        assertEquals(100, snap.preview().second.omitted)
        val override = options("A0", "override")
        val mixed = snap.preview(override)
        assertEquals(1, mixed.second.overridden)
        assertEquals("default-style", mixed.first.styleNote)
        val global = store.openEditor(null)
        store.save(
            null,
            global.revision,
            TranslationPromptOptions(
                defaults.glossary.map {
                    if (it.source == "a0") GlossaryEntry("a0", "edited") else it
                },
                defaults.styleNote,
            ),
        )
        assertEquals(mixed.first, store.openEditor(key).preview(override).first)
    }

    @Test fun rejectsParentLeafAndDanglingLinks(): Unit = runBlocking {
        val external = Files.createDirectory(root.resolve("external"))
        val sentinel = Files.write(external.resolve("sentinel"), byteArrayOf(42))
        val folder = root.resolve("translation-glossaries")
        Files.createSymbolicLink(folder, external)
        val store = store()
        fun reject() = assertThrows(GlossaryStoreException::class.java) { runBlocking { store.openEditor(null) } }
        reject()
        Files.delete(folder)
        Nio.mkdir(folder)
        val leaf = folder.resolve("global.json")
        for (target in listOf(sentinel, external.resolve("absent"))) {
            Files.createSymbolicLink(leaf, target)
            reject()
            Files.delete(leaf)
        }
        Files.createLink(leaf, sentinel)
        reject()
        Files.delete(leaf)
        Files.createDirectory(leaf)
        reject()
        assertArrayEquals(byteArrayOf(42), Files.readAllBytes(sentinel))
    }

    @Test fun unknownSchemaAndDuplicateFieldsFailClosed(): Unit = runBlocking {
        val store = store()
        store.save(null, null, options("term"))
        val file = root.resolve("translation-glossaries/global.json")
        val good = Files.readAllBytes(file).decodeToString()
        for ((bytes, expected) in listOf(
            good.replace("schemaVersion\":1", "schemaVersion\":2").toByteArray() to GlossaryError.FUTURE_SCHEMA,
            good.replace("schemaVersion\":1", "schemaVersion\":1,\"schemaVersion\":1").toByteArray() to
                GlossaryError.STORAGE,
            """{ "future": {}, "schemaVersion": 2 }""".toByteArray() to GlossaryError.FUTURE_SCHEMA,
            byteArrayOf(-1) to GlossaryError.STORAGE,
            ByteArray(131073) to GlossaryError.STORAGE,
        )) {
            Files.write(file, bytes)
            val failure = assertThrows(GlossaryStoreException::class.java) { runBlocking { store.openEditor(null) } }
            assertEquals(expected, failure.error)
            assertArrayEquals(bytes, Files.readAllBytes(file))
        }
    }

    @Test fun failedSyncOrReadbackPreservesPriorBytesAndRenameUncertaintyIsVisible(): Unit = runBlocking {
        val store = store()
        store.save(null, null, options("initial"))
        val first = store.openEditor(null)
        val path = root.resolve("translation-glossaries/global.json")
        val bytes = Files.readAllBytes(path)
        val fault = object : PosixFileSupport by Nio {
            override fun read(path: Path, expected: GlossaryFileIdentity, limit: Int): ByteArray {
                check(!path.fileName.toString().startsWith("tmp-"))
                return Nio.read(path, expected, limit)
            }
        }
        assertThrows(GlossaryStoreException::class.java) {
            runBlocking { store(fault).save(null, first.revision, options("new")) }
        }
        assertArrayEquals(bytes, Files.readAllBytes(path))
        val moveFailure = object : PosixFileSupport by Nio {
            override fun replace(temp: Path, destination: Path) = error("atomic move unavailable")
        }
        assertThrows(GlossaryStoreException::class.java) {
            runBlocking { store(moveFailure).save(null, first.revision, options("new")) }
        }
        assertArrayEquals(bytes, Files.readAllBytes(path))
        Files.newDirectoryStream(path.parent).use { assertEquals(listOf(path), it.toList()) }
        val uncertain = object : PosixFileSupport by Nio {
            override fun syncDirectory(path: Path, expected: GlossaryFileIdentity, requirePrivate: Boolean) =
                error("simulated sync failure")
        }
        assertEquals(
            GlossarySaveResult.DURABILITY_UNCONFIRMED,
            store(uncertain).save(null, first.revision, options("new")),
        )
        assertEquals(options("new"), store.openEditor(null).own)
    }

    @Test fun retryOfVisibleButUnconfirmedSaveSyncsWithoutReplacingTheFile(): Unit = runBlocking {
        val initial = store()
        initial.save(key, null, options("initial"))
        val folder = root.toRealPath().resolve("translation-glossaries")
        val path = folder.resolve("manga-1.json")
        var failSync = true
        var syncs = 0
        val fs = object : PosixFileSupport by Nio {
            override fun syncDirectory(path: Path, expected: GlossaryFileIdentity, requirePrivate: Boolean) {
                if (path == folder) {
                    syncs++
                    if (failSync) throw java.io.IOException("sync unavailable")
                }
                Nio.syncDirectory(path, expected, requirePrivate)
            }
        }
        val draft = options("replacement")
        val oldRevision = initial.openEditor(key).revision
        assertEquals(GlossarySaveResult.DURABILITY_UNCONFIRMED, store(fs).save(key, oldRevision, draft))
        val visible = initial.openEditor(key)
        assertEquals(draft, visible.own)
        val identity = Nio.lstat(path)
        assertEquals(GlossarySaveResult.CONFLICT, store(fs).save(key, oldRevision, draft))
        assertEquals(GlossarySaveResult.DURABILITY_UNCONFIRMED, store(fs).save(key, visible.revision, draft))
        failSync = false
        assertEquals(GlossarySaveResult.SAVED, store(fs).save(key, visible.revision, draft))
        assertEquals(3, syncs)
        assertEquals(identity, Nio.lstat(path))
        assertEquals(visible.revision, initial.openEditor(key).revision)
    }

    @Test fun retryAfterFailedDirectoryCreationSyncConfirmsTheParent(): Unit = runBlocking {
        val folder = root.toRealPath().resolve("translation-glossaries")
        var failSync = true
        var parentSyncs = 0
        val fs = object : PosixFileSupport by Nio {
            override fun syncDirectory(path: Path, expected: GlossaryFileIdentity, requirePrivate: Boolean) {
                if (path == folder.parent) {
                    parentSyncs++
                    if (failSync) throw java.io.IOException("parent sync unavailable")
                }
                Nio.syncDirectory(path, expected, requirePrivate)
            }
        }
        val draft = options("default")
        repeat(2) {
            val failure = assertThrows(GlossaryStoreException::class.java) {
                runBlocking { store(fs).save(null, null, draft) }
            }
            assertEquals(GlossaryError.STORAGE, failure.error)
            assertTrue(Files.isDirectory(folder))
            assertTrue(Files.notExists(folder.resolve("global.json")))
        }
        failSync = false
        assertEquals(GlossarySaveResult.SAVED, store(fs).save(null, null, draft))
        assertEquals(3, parentSyncs)
        assertEquals(draft, store().effective(null))
    }

    @Test fun pruneChecksOwnerAndRevisionAfterDatabaseCommit(): Unit = runBlocking {
        val store = store()
        store.save(key, null, options("local"))
        val candidates = store.candidates().first
        store.pruneDeleted(candidates)
        assertEquals(options("local"), store.openEditor(key).own)
        val snapshot = store.openEditor(key)
        store.save(key, snapshot.revision, options("updated"))
        current = null
        store.pruneDeleted(candidates)
        assertEquals(1, store.candidates().first.size)
        store.pruneDeleted(store.candidates().first)
        assertTrue(store.candidates().first.isEmpty())
    }

    @Test fun budgetOverflowSkipsLargeInheritedTermAndStillAdmitsALaterSmallTerm() {
        val locals = mutableListOf<GlossaryEntry>()
        while (true) {
            val next = GlossaryEntry("L" + locals.size, "😀".repeat(96))
            if (TranslationPromptOptions.arrayBytes(locals + next) > TranslationPromptOptions.MAX_BYTES - 70) break
            locals += next
        }
        val local = TranslationPromptOptions(locals)
        val huge = GlossaryEntry("a", "😀".repeat(96), "😀".repeat(96))
        val small = GlossaryEntry("z", "x")
        val snapshot = GlossaryEditorSnapshot(local, null, TranslationPromptOptions(listOf(huge, small)))
        val (merged, preview) = snapshot.preview()
        assertEquals(1, preview.omitted)
        assertEquals(1, preview.inherited)
        assertEquals((locals + small).toSet(), merged.glossary.toSet())
    }

    @Test fun failedLookupAndIgnoredTempNeverBecomeAnEmptyCommittedLocal(): Unit = runBlocking {
        val store = store()
        store.save(key, null, options("kept"))
        val path = root.resolve("translation-glossaries")
        val bytes = Files.readAllBytes(path.resolve("manga-1.json"))
        Files.write(path.resolve("tmp-315b20b6-c2e6-4d29-ae71-c75b8ab43b6a"), byteArrayOf(1, 2, 3))
        val unavailable = MangaTranslationGlossaryStore(root.toFile(), Nio) { error("lookup-canary") }
        val failure = assertThrows(GlossaryStoreException::class.java) { runBlocking { unavailable.effective(1) } }
        assertEquals(GlossaryError.STORAGE, failure.error)
        assertEquals("STORAGE", failure.message)
        assertEquals(options("kept"), store().effective(1))
        assertArrayEquals(bytes, Files.readAllBytes(path.resolve("manga-1.json")))
    }

    @Test fun readPairUsesOneSnapshotWhileGlobalIsEdited(): Unit = runBlocking {
        val plain = store()
        val prior = options("global", style = "old")
        val local = options("local")
        plain.save(null, null, prior)
        plain.save(key, null, local)
        val revision = plain.openEditor(null).revision
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val fs = object : PosixFileSupport by Nio {
            override fun read(path: Path, expected: GlossaryFileIdentity, limit: Int): ByteArray {
                val bytes = Nio.read(path, expected, limit)
                if (path.fileName.toString() == "global.json") {
                    started.countDown()
                    check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
                }
                return bytes
            }
        }
        val reader = async(kotlinx.coroutines.Dispatchers.Default) { store(fs).effective(1, owner) }
        try {
            check(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
            val writer = async(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                plain.save(null, revision, options("global", style = "new"))
            }
            check(!writer.isCompleted)
            release.countDown()
            val before = reader.await()
            assertEquals(listOf("global", "local"), before.glossary.map { it.source })
            assertEquals("old", before.styleNote)
            assertEquals(GlossarySaveResult.SAVED, writer.await())
            assertEquals("new", plain.effective(1, owner).styleNote)
        } finally {
            release.countDown()
        }
    }

    private object Nio : PosixFileSupport {
        override fun lstat(path: Path): GlossaryFileIdentity? = try {
            val a = Files.readAttributes(path, "unix:dev,ino,nlink,mode", NOFOLLOW_LINKS)
            fun number(key: String) = a.getValue(key) as Number
            GlossaryFileIdentity(
                number("dev").toLong(),
                number("ino").toLong(),
                number("nlink").toLong(),
                number("mode").toInt(),
            )
        } catch (_: NoSuchFileException) {
            null
        }

        override fun mkdir(path: Path) {
            Files.createDirectory(
                path,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")),
            )
        }

        override fun read(path: Path, expected: GlossaryFileIdentity, limit: Int): ByteArray =
            FileChannel.open(path, READ, NOFOLLOW_LINKS).use { channel ->
                check(lstat(path) == expected && channel.size() <= limit)
                val buf = ByteBuffer.allocate(limit + 1)
                while (buf.hasRemaining() && channel.read(buf) >= 0) Unit
                check(buf.position() <= limit && lstat(path) == expected)
                buf.array().copyOf(buf.position())
            }

        override fun writeNew(path: Path, bytes: ByteArray, created: (GlossaryFileIdentity) -> Unit) {
            FileChannel.open(
                path,
                setOf(CREATE_NEW, WRITE, NOFOLLOW_LINKS),
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")),
            ).use {
                created(checkNotNull(lstat(path)))
                val buf = ByteBuffer.wrap(bytes)
                while (buf.hasRemaining()) it.write(buf)
                it.force(true)
            }
        }

        override fun syncDirectory(path: Path, expected: GlossaryFileIdentity, requirePrivate: Boolean) {
            val actual = checkNotNull(lstat(path))
            if (requirePrivate) actual.requireDirectory() else actual.requireAnyDirectory()
            check(actual.sameDirectoryAs(expected))
            FileChannel.open(path, READ).use { it.force(true) }
        }
    }
}
