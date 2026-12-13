package mihon.testprovider

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.os.Binder
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

/**
 * Read-only, same-UID DocumentsProvider for small, UUID-owned model-cache tests.
 * It never advertises roots or grants fixture access to another application.
 * Reported length can deliberately differ from the actual read-only file length.
 * No native model, network client, pipe, worker thread or user storage is involved.
 */
class ModelCacheTestDocumentsProvider : DocumentsProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        ownUidOnly()
        return super.call(method, arg, extras)
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        ownUidOnly()
        // DocumentsProvider requires exported/grant flags; private fixtures stay out of the picker.
        return MatrixCursor(projection ?: arrayOf(DocumentsContract.Root.COLUMN_ROOT_ID))
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val session = resolve(documentId)
        session.queryCount.incrementAndGet()
        return MatrixCursor(projection ?: COLUMNS).apply {
            newRow().apply {
                for (column in columnNames) {
                    add(
                        when (column) {
                            DocumentsContract.Document.COLUMN_DOCUMENT_ID -> session.id
                            DocumentsContract.Document.COLUMN_DISPLAY_NAME -> MODEL_NAME
                            DocumentsContract.Document.COLUMN_MIME_TYPE -> "application/octet-stream"
                            DocumentsContract.Document.COLUMN_SIZE -> session.reportedLength.get()
                            DocumentsContract.Document.COLUMN_LAST_MODIFIED -> session.source.lastModified()
                            DocumentsContract.Document.COLUMN_FLAGS -> 0
                            else -> null
                        },
                    )
                }
            }
        }
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        resolve(parentDocumentId)
        return MatrixCursor(projection ?: COLUMNS)
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        val session = resolve(documentId)
        signal?.throwIfCanceled()
        if (mode != "r") throw FileNotFoundException("Owned model fixture is read-only")
        session.openCount.incrementAndGet()
        return ParcelFileDescriptor.open(session.checkedSource(), ParcelFileDescriptor.MODE_READ_ONLY)
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        ownUidOnly()
        throw UnsupportedOperationException("Owned model fixture is read-only")
    }

    override fun deleteDocument(documentId: String) {
        ownUidOnly()
        throw UnsupportedOperationException("Owned model fixture is read-only")
    }

    override fun renameDocument(documentId: String, displayName: String): String {
        ownUidOnly()
        throw UnsupportedOperationException("Owned model fixture is read-only")
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        resolve(parentDocumentId)
        resolve(documentId)
        return false
    }

    private fun resolve(documentId: String): Session {
        ownUidOnly()
        require(UUID.fromString(documentId).toString() == documentId)
        val session = sessions[documentId] ?: throw FileNotFoundException("Unknown owned model fixture")
        session.checkedSource()
        return session
    }

    private fun ownUidOnly() {
        check(Binder.getCallingUid() == Process.myUid()) { "Private model fixture provider" }
    }

    class Session internal constructor(
        val directory: File,
        val id: String,
        val sourceDirectory: File,
        val cachedDirectory: File,
        val source: File,
        reportedLength: Long,
    ) {
        val reportedLength = AtomicLong(reportedLength)
        val queryCount = AtomicInteger()
        val openCount = AtomicInteger()

        fun checkedSource(): File {
            check(directory.name == "model-cache-test-$id")
            check(directory.canonicalFile == directory && directory.parentFile?.name == "cache")
            check(sourceDirectory.parentFile == directory && cachedDirectory.parentFile == directory)
            check(sourceDirectory.canonicalFile == sourceDirectory && cachedDirectory.canonicalFile == cachedDirectory)
            check(source.parentFile == sourceDirectory && source.name == MODEL_NAME)
            check(source.canonicalFile == source && !Files.isSymbolicLink(source.toPath()))
            check(source.isFile && source.length() in 1..MAX_FIXTURE_BYTES)
            return source
        }

        fun replaceSource(bytes: ByteArray, declaredLength: Long = bytes.size.toLong()) {
            require(bytes.size in 1..MAX_FIXTURE_BYTES.toInt() && declaredLength in -1..MAX_FIXTURE_BYTES)
            checkedSource().writeBytes(bytes)
            reportedLength.set(declaredLength)
            checkedSource()
        }

        /** Unregister only; the test validates its full finite tree before deleting exact files. */
        fun unregister() {
            synchronized(sessions) {
                check(sessions.remove(id, this)) { "Owned model fixture was not registered" }
            }
        }
    }

    companion object {
        const val MODEL_NAME = "neutral-model.ncnn.bin"
        private const val MAX_FIXTURE_BYTES = 4096L
        private const val MAX_SESSIONS = 8
        private val sessions = ConcurrentHashMap<String, Session>()
        private val COLUMNS = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_FLAGS,
        )

        fun register(
            context: Context,
            directory: File,
            id: String,
            sourceDirectory: File,
            cachedDirectory: File,
            source: File,
            reportedLength: Long,
        ): Session {
            check(context.packageName == "app.yomitori.yakuyomi.audit") { "Isolated audit only" }
            require(UUID.fromString(id).toString() == id && reportedLength in -1..MAX_FIXTURE_BYTES)
            check(directory.parentFile == context.cacheDir.canonicalFile)
            check(directory.name == "model-cache-test-$id" && directory.canonicalFile == directory)
            return synchronized(sessions) {
                check(sessions.size < MAX_SESSIONS) { "Too many owned model fixtures" }
                Session(directory, id, sourceDirectory, cachedDirectory, source, reportedLength).also {
                    it.checkedSource()
                    check(sessions.putIfAbsent(id, it) == null)
                }
            }
        }
    }
}
