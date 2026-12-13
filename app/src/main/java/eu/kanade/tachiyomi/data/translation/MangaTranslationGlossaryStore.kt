package eu.kanade.tachiyomi.data.translation

import app.cash.sqldelight.async.coroutines.awaitAsOneOrNull
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import li.joye.yakuyomi.engine.GlossaryEntry
import li.joye.yakuyomi.engine.TranslationPromptOptions
import tachiyomi.data.Database
import tachiyomi.domain.manga.model.Manga
import java.io.File
import java.nio.ByteBuffer
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.UUID

internal data class MangaGlossaryKey(val mangaId: Long, val ownerSha256: String) {
    init {
        require(mangaId > 0 && ownerSha256.matches(Regex("[0-9a-f]{64}")))
    }
}

internal fun glossaryOwner(source: Long, url: String): String {
    val digest = MessageDigest.getInstance("SHA-256")
    for (field in listOf("manga-glossary-owner-v1", source.toString(), url)) {
        val bytes = field.toByteArray()
        digest.update(ByteBuffer.allocate(4).putInt(bytes.size).array())
        digest.update(bytes)
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
}

internal fun Manga.toGlossaryKey() = if (id == -1L) null else MangaGlossaryKey(id, glossaryOwner(source, url))

internal enum class GlossaryError { STORAGE, STALE_OWNER, FUTURE_SCHEMA }

internal class GlossaryStoreException(val error: GlossaryError) : Exception(error.name)

data class GlossarySummary(
    val effective: Int = 0,
    val local: Int = 0,
    val inherited: Int = 0,
    val overridden: Int = 0,
    val omitted: Int = 0,
    val localStyle: Boolean = false,
    val inheritedStyle: Boolean = false,
    val unavailable: Boolean = false,
)

internal class GlossaryEditorSnapshot(
    val own: TranslationPromptOptions,
    val revision: String?,
    val defaults: TranslationPromptOptions,
) {
    fun preview(draft: TranslationPromptOptions = own): Pair<TranslationPromptOptions, GlossarySummary> {
        val admitted = draft.glossary.toMutableList()
        val keys = admitted.map { it.sourceKey }.toHashSet()
        var bytes = TranslationPromptOptions.arrayBytes(admitted)
        var overridden = 0
        var omitted = 0
        for (entry in defaults.glossary) {
            val additional = entry.encodedBytes + if (admitted.isEmpty()) 0 else 1
            when {
                entry.sourceKey in keys -> overridden++
                admitted.size >= TranslationPromptOptions.MAX_ENTRIES ||
                    bytes + additional > TranslationPromptOptions.MAX_BYTES -> omitted++
                else -> {
                    admitted.add(entry)
                    bytes += additional
                }
            }
        }
        val effective = TranslationPromptOptions(admitted, draft.styleNote.ifEmpty { defaults.styleNote })
        return effective to GlossarySummary(
            admitted.size,
            draft.glossary.size,
            admitted.size - draft.glossary.size,
            overridden,
            omitted,
            draft.styleNote.isNotEmpty(),
            draft.styleNote.isEmpty() && defaults.styleNote.isNotEmpty(),
        )
    }
}

internal enum class GlossarySaveResult { SAVED, CONFLICT, DURABILITY_UNCONFIRMED }

internal class MangaTranslationGlossaryStore(
    filesDir: File,
    private val fs: PosixFileSupport = AndroidPosixFileSupport,
    private val lookup: suspend (Long) -> String?,
) {
    constructor(filesDir: File, database: Database) : this(filesDir, AndroidPosixFileSupport, { id ->
        database.mangasQueries.getMangaById(id).awaitAsOneOrNull()?.let { glossaryOwner(it.source, it.url) }
    })

    private val anchor by lazy { filesDir.canonicalFile }
    private val root get() = anchor.toPath().resolve("translation-glossaries")
    private val changes = MutableStateFlow(0L)

    @Serializable
    private class Row(val source: String, val target: String, val note: String)

    @Serializable
    private class Document(
        val schemaVersion: Int,
        val ownerSha256: String? = null,
        val glossary: List<Row>,
        val styleNote: String,
    )

    private class Committed(
        val owner: String?,
        val options: TranslationPromptOptions,
        val revision: String,
        val identity: GlossaryFileIdentity,
    )

    private suspend fun <T> locked(action: suspend () -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                action()
            } catch (e: CancellationException) {
                throw e
            } catch (e: GlossaryStoreException) {
                throw e
            } catch (_: Exception) {
                throw GlossaryStoreException(GlossaryError.STORAGE)
            }
        }
    }

    private fun sameDirectory(actual: GlossaryFileIdentity?, expected: GlossaryFileIdentity?): Boolean =
        if (expected == null) actual == null else expected.sameDirectoryAs(actual)

    private fun directory(forNewDocument: Boolean = false): GlossaryFileIdentity? {
        check(anchor.canonicalFile == anchor && anchor.isDirectory)
        var identity = fs.lstat(root)
        if (forNewDocument) {
            val parent = checkNotNull(fs.lstat(anchor.toPath()))
            parent.requireAnyDirectory()
            if (identity == null) fs.mkdir(root)
            val after = checkNotNull(fs.lstat(anchor.toPath()))
            check(after.sameDirectoryAs(parent))
            // A prior mkdir can be visible even though its parent sync failed.
            fs.syncDirectory(anchor.toPath(), after, requirePrivate = false)
            identity = checkNotNull(fs.lstat(root))
        }
        identity?.requireDirectory()
        return identity
    }

    private fun destination(id: Long?): Path {
        require(id == null || id > 0)
        return root.resolve(if (id == null) "global.json" else "manga-$id.json")
    }

    private fun encode(owner: String?, options: TranslationPromptOptions): ByteArray =
        Json.encodeToString(
            Document(
                1,
                owner,
                options.glossary.map {
                    Row(it.source, it.target, it.note)
                },
                options.styleNote,
            ),
        ).toByteArray()

    private fun read(path: Path, manga: Boolean, dir: GlossaryFileIdentity?): Committed? {
        check(path.parent == root && sameDirectory(directory(), dir))
        if (dir == null) return null
        val identity = fs.lstat(path) ?: return null
        identity.requireRegular()
        val bytes = fs.read(path, identity, MAX_FILE)
        check(sameDirectory(directory(), dir) && fs.lstat(path) == identity)
        val text = Charsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
        // Canonical equality also rejects duplicate members and noncanonical field values.
        val document = Json.parseToJsonElement(text).jsonObject
        val version = checkNotNull(document["schemaVersion"]).jsonPrimitive
        check(!version.isString)
        if (checkNotNull(version.longOrNull) > 1) throw GlossaryStoreException(GlossaryError.FUTURE_SCHEMA)
        check(checkNotNull(document["glossary"]).jsonArray.size <= TranslationPromptOptions.MAX_ENTRIES)
        val doc = Json.decodeFromJsonElement<Document>(document)
        check(doc.schemaVersion == 1 && (doc.ownerSha256 != null) == manga)
        check(doc.ownerSha256 == null || doc.ownerSha256.matches(Regex("[0-9a-f]{64}")))
        check(doc.glossary.size <= TranslationPromptOptions.MAX_ENTRIES)
        val options =
            TranslationPromptOptions(doc.glossary.map { GlossaryEntry(it.source, it.target, it.note) }, doc.styleNote)
        check(bytes.contentEquals(encode(doc.ownerSha256, options)))
        return Committed(doc.ownerSha256, options, PartialPageStore.sha256(bytes), identity)
    }

    private suspend fun verify(key: MangaGlossaryKey?) {
        if (key != null &&
            lookup(key.mangaId) != key.ownerSha256
        ) {
            throw GlossaryStoreException(GlossaryError.STALE_OWNER)
        }
    }

    private fun snapshot(key: MangaGlossaryKey?): GlossaryEditorSnapshot {
        val dir = directory()
        val global = read(destination(null), false, dir)
        val empty = TranslationPromptOptions.EMPTY
        if (key == null) return GlossaryEditorSnapshot(global?.options ?: empty, global?.revision, empty)
        val local = read(destination(key.mangaId), true, dir)
        return GlossaryEditorSnapshot(
            local?.takeIf { it.owner == key.ownerSha256 }?.options ?: empty,
            local?.revision,
            global?.options ?: empty,
        )
    }

    suspend fun effective(mangaId: Long?, expectedOwnerSha256: String? = null): TranslationPromptOptions = locked {
        require(mangaId == null || mangaId > 0)
        val owner = mangaId?.let { lookup(it) }
        if (expectedOwnerSha256 != null &&
            owner != expectedOwnerSha256
        ) {
            throw GlossaryStoreException(GlossaryError.STALE_OWNER)
        }
        snapshot(if (mangaId != null && owner != null) MangaGlossaryKey(mangaId, owner) else null).preview().first
    }

    suspend fun openEditor(key: MangaGlossaryKey?) = locked {
        verify(key)
        snapshot(key)
    }

    fun observeSummary(key: MangaGlossaryKey?) = changes.map {
        try {
            openEditor(key).preview().second
        } catch (_: GlossaryStoreException) {
            GlossarySummary(unavailable = true)
        }
    }

    fun observeEditor(key: MangaGlossaryKey?) = changes.map { openEditor(key) }

    private fun confirmSave(
        path: Path,
        manga: Boolean,
        dir: GlossaryFileIdentity,
        revision: String,
    ): GlossarySaveResult = try {
        fs.syncDirectory(root, dir)
        check(read(path, manga, dir)?.revision == revision)
        GlossarySaveResult.SAVED
    } catch (e: CancellationException) {
        throw e
    } catch (_: Exception) {
        check(read(path, manga, dir)?.revision == revision)
        GlossarySaveResult.DURABILITY_UNCONFIRMED
    }

    suspend fun save(
        key: MangaGlossaryKey?,
        expectedRevision: String?,
        draft: TranslationPromptOptions,
    ): GlossarySaveResult = locked {
        verify(key)
        val path = destination(key?.mangaId)
        val existingDir = directory()
        val previous = read(path, key != null, existingDir)
        if (previous?.revision != expectedRevision) return@locked GlossarySaveResult.CONFLICT
        if (previous == null && draft.isEmpty()) return@locked GlossarySaveResult.SAVED
        if (previous != null && previous.owner == key?.ownerSha256 && previous.options == draft) {
            return@locked confirmSave(path, key != null, checkNotNull(existingDir), previous.revision)
        }
        val bytes = encode(key?.ownerSha256, draft)
        check(bytes.size <= MAX_FILE)
        val dir = checkNotNull(if (previous == null) directory(forNewDocument = true) else existingDir)
        val temp = root.resolve("tmp-${UUID.randomUUID()}")
        var created: GlossaryFileIdentity? = null
        try {
            fs.writeNew(temp, bytes) { created = it }
            val checked = checkNotNull(read(temp, key != null, dir))
            check(checked.identity == created && checked.revision == PartialPageStore.sha256(bytes))
            verify(key)
            val latest = read(path, key != null, dir)
            if (latest?.revision != expectedRevision ||
                latest?.identity != previous?.identity
            ) {
                return@locked GlossarySaveResult.CONFLICT
            }
            currentCoroutineContext().ensureActive()
            check(sameDirectory(directory(), dir) && fs.lstat(temp) == created && fs.lstat(path) == previous?.identity)
            fs.replace(temp, path)
            withContext(NonCancellable) {
                try {
                    confirmSave(path, key != null, dir, checked.revision)
                } finally {
                    changes.value++
                }
            }
        } finally {
            try {
                if (created != null && sameDirectory(directory(), dir) && fs.lstat(temp) == created) Files.delete(temp)
            } catch (_: Exception) {
            }
        }
    }

    internal class Candidate(val id: Long, val owner: String, val revision: String)

    suspend fun candidates(): Pair<List<Candidate>, Int> = locked {
        val dir = directory() ?: return@locked emptyList<Candidate>() to 0
        var incomplete = 0
        val result = mutableListOf<Candidate>()
        Files.newDirectoryStream(root).use { paths ->
            for (path in paths) {
                val id = filename.matchEntire(path.fileName.toString())?.groupValues?.get(1)?.toLongOrNull() ?: continue
                try {
                    val file = read(destination(id), true, dir) ?: continue
                    result.add(Candidate(id, checkNotNull(file.owner), file.revision))
                } catch (_: Exception) {
                    incomplete++
                }
            }
        }
        result to incomplete
    }

    suspend fun pruneDeleted(owners: List<Candidate>): Int = locked {
        var incomplete = 0
        for (item in owners) {
            try {
                if (lookup(item.id) != null) continue
                val dir = directory() ?: continue
                val path = destination(item.id)
                val file = read(path, true, dir) ?: continue
                if (file.owner != item.owner || file.revision != item.revision) continue
                check(sameDirectory(directory(), dir) && fs.lstat(path) == file.identity)
                Files.delete(path)
                fs.syncDirectory(root, dir)
                changes.value++
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                incomplete++
            }
        }
        incomplete
    }

    companion object {
        private val mutex = Mutex()
        private val filename = Regex("""manga-([1-9][0-9]*)\.json""")
        const val MAX_FILE = 128 * 1024
    }
}
