package mihon.testprovider

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.os.Binder
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import android.os.Process
import android.provider.DocumentsContract
import android.provider.DocumentsProvider
import java.io.File
import java.io.FileNotFoundException
import java.nio.file.Files
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

/**
 * An opt-in audit destination selected through the actual system CreateDocument UI.
 * It exposes one UUID-owned private directory and one JSON document, never user storage.
 */
class DiagnosticExportTestDocumentsProvider : DocumentsProvider() {
    override fun onCreate(): Boolean = true

    override fun call(method: String, arg: String?, extras: Bundle?): Bundle? {
        requireCaller()
        return super.call(method, arg, extras)
    }

    override fun queryRoots(projection: Array<out String>?): Cursor {
        requireCaller()
        return MatrixCursor(projection ?: ROOT_COLUMNS).apply {
            val session = active.get() ?: return@apply
            session.checkedDirectory()
            newRow().apply {
                for (column in columnNames) {
                    add(
                        when (column) {
                            DocumentsContract.Root.COLUMN_ROOT_ID -> session.uuid
                            DocumentsContract.Root.COLUMN_DOCUMENT_ID -> session.rootId
                            DocumentsContract.Root.COLUMN_TITLE -> session.title
                            DocumentsContract.Root.COLUMN_SUMMARY -> "Owned audit JSON destination"
                            DocumentsContract.Root.COLUMN_FLAGS ->
                                DocumentsContract.Root.FLAG_SUPPORTS_CREATE or DocumentsContract.Root.FLAG_LOCAL_ONLY
                            DocumentsContract.Root.COLUMN_MIME_TYPES -> JSON_MIME
                            DocumentsContract.Root.COLUMN_AVAILABLE_BYTES -> MAX_BYTES.toLong()
                            else -> null
                        },
                    )
                }
            }
        }
    }

    override fun queryDocument(documentId: String, projection: Array<out String>?): Cursor {
        val session = resolve(documentId)
        return MatrixCursor(projection ?: DOCUMENT_COLUMNS).apply { include(session, documentId) }
    }

    override fun queryChildDocuments(
        parentDocumentId: String,
        projection: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val session = resolve(parentDocumentId)
        check(parentDocumentId == session.rootId) { "Owned destination has no nested directories" }
        session.childQueries.incrementAndGet()
        return MatrixCursor(projection ?: DOCUMENT_COLUMNS).apply {
            if (session.document.exists()) include(session, session.documentId)
        }
    }

    override fun createDocument(parentDocumentId: String, mimeType: String, displayName: String): String {
        val session = resolve(parentDocumentId)
        check(parentDocumentId == session.rootId) { "Invalid owned destination parent" }
        require(mimeType == JSON_MIME && displayName == session.fileName) { "Unexpected owned diagnostic document" }
        synchronized(session) {
            session.checkedDirectory()
            check(!session.created.get() && !session.document.exists()) { "Owned diagnostic already exists" }
            check(session.document.createNewFile()) { "Cannot create owned diagnostic" }
            session.createdByUid.set(Binder.getCallingUid())
            session.created.set(true)
            session.checkedDocument()
        }
        return session.documentId
    }

    override fun openDocument(
        documentId: String,
        mode: String,
        signal: CancellationSignal?,
    ): ParcelFileDescriptor {
        val session = resolve(documentId)
        check(documentId == session.documentId) { "Cannot open an owned destination directory" }
        signal?.throwIfCanceled()
        require(mode in setOf("r", "w", "wt", "rw", "rwt")) { "Unsupported owned document mode" }
        val writing = mode != "r"
        if (writing) check(Binder.getCallingUid() == Process.myUid()) { "Only the audited app may write" }
        synchronized(session) {
            val file = session.checkedDocument()
            if (writing) check(session.writeOpens.get() == 0) { "Owned diagnostic accepts only one writer" }
            val descriptor = ParcelFileDescriptor.open(
                file,
                ParcelFileDescriptor.parseMode(mode),
                Handler(Looper.getMainLooper()),
            ) { error ->
                if (writing) {
                    if (error != null || !file.isFile || file.length() !in 1..MAX_BYTES.toLong()) {
                        session.writeCloseFailed.set(true)
                    }
                    session.writeCloses.incrementAndGet()
                } else {
                    session.readCloses.incrementAndGet()
                }
            }
            if (writing) {
                session.openedDocumentId.set(documentId)
                session.openedDocumentUri.set(DocumentsContract.buildDocumentUri(session.authority, documentId))
                session.writerUid.set(Binder.getCallingUid())
                session.writeMode.set(mode)
                session.writeOpens.incrementAndGet()
            } else {
                session.readOpens.incrementAndGet()
            }
            return descriptor
        }
    }

    override fun deleteDocument(documentId: String) {
        val session = resolve(documentId)
        check(Binder.getCallingUid() == Process.myUid()) { "Only the audited app may clean its document" }
        check(documentId == session.documentId) { "Cannot delete an owned destination root" }
        synchronized(session) {
            check(session.writeOpens.get() == session.writeCloses.get()) { "Owned writer is still open" }
            check(session.readOpens.get() == session.readCloses.get()) { "Owned reader is still open" }
            check(session.checkedDocument().delete()) { "Cannot delete owned diagnostic" }
            session.deleted.incrementAndGet()
        }
    }

    override fun isChildDocument(parentDocumentId: String, documentId: String): Boolean {
        val parent = resolve(parentDocumentId)
        val child = resolve(documentId)
        return parent === child && parentDocumentId == parent.rootId && documentId == parent.documentId
    }

    private fun resolve(documentId: String): Session {
        requireCaller()
        val session = active.get() ?: throw FileNotFoundException("No active owned diagnostic destination")
        session.checkedDirectory()
        when (documentId) {
            session.rootId -> Unit
            session.documentId -> session.checkedDocument()
            else -> throw FileNotFoundException("Unknown owned diagnostic document")
        }
        return session
    }

    private fun requireCaller() {
        val uid = Binder.getCallingUid()
        if (uid == Process.myUid()) return
        val ctx = checkNotNull(context)
        check(
            ctx.checkPermission(Manifest.permission.MANAGE_DOCUMENTS, Binder.getCallingPid(), uid) ==
                PackageManager.PERMISSION_GRANTED,
        ) { "Only the system document picker may browse the owned destination" }
        val identity = Binder.clearCallingIdentity()
        val picker = try {
            uid in systemPickerUids(ctx)
        } finally {
            Binder.restoreCallingIdentity(identity)
        }
        check(picker) { "Only the system document picker may browse the owned destination" }
    }

    private fun MatrixCursor.include(session: Session, documentId: String) {
        val directory = documentId == session.rootId
        val file = if (directory) session.checkedDirectory() else session.checkedDocument()
        newRow().apply {
            for (column in columnNames) {
                add(
                    when (column) {
                        DocumentsContract.Document.COLUMN_DOCUMENT_ID -> documentId
                        DocumentsContract.Document.COLUMN_DISPLAY_NAME ->
                            if (directory) session.title else session.fileName
                        DocumentsContract.Document.COLUMN_MIME_TYPE ->
                            if (directory) DocumentsContract.Document.MIME_TYPE_DIR else JSON_MIME
                        DocumentsContract.Document.COLUMN_SIZE -> if (directory) 0L else file.length()
                        DocumentsContract.Document.COLUMN_LAST_MODIFIED -> file.lastModified()
                        DocumentsContract.Document.COLUMN_FLAGS -> if (directory) {
                            DocumentsContract.Document.FLAG_DIR_SUPPORTS_CREATE
                        } else {
                            DocumentsContract.Document.FLAG_SUPPORTS_WRITE or
                                DocumentsContract.Document.FLAG_SUPPORTS_DELETE
                        }
                        else -> null
                    },
                )
            }
        }
    }

    class Session internal constructor(
        val directory: File,
        val cacheRoot: File,
        val uuid: String,
        val authority: String,
    ) {
        val title = "Yomitori diagnostic $uuid"
        val fileName = "diagnostic-$uuid.json"
        val rootId = "$uuid:root"
        val documentId = "$uuid:document"
        val document = File(directory, fileName)
        val documentUri: Uri get() = DocumentsContract.buildDocumentUri(authority, documentId)
        val created = AtomicBoolean()
        val createdByUid = AtomicInteger(-1)
        val writerUid = AtomicInteger(-1)
        val openedDocumentId = AtomicReference<String?>()
        val openedDocumentUri = AtomicReference<Uri?>()
        val writeMode = AtomicReference<String?>()
        val writeOpens = AtomicInteger()
        val writeCloses = AtomicInteger()
        val writeCloseFailed = AtomicBoolean()
        val readOpens = AtomicInteger()
        val readCloses = AtomicInteger()
        val deleted = AtomicInteger()
        val childQueries = AtomicInteger()

        internal fun checkedDirectory(): File {
            check(UUID.fromString(uuid).toString() == uuid)
            check(cacheRoot.canonicalFile == cacheRoot && directory.parentFile == cacheRoot)
            check(directory.name == "diagnostic-export-ui-$uuid" && directory.canonicalFile == directory)
            check(!Files.isSymbolicLink(directory.toPath()) && directory.isDirectory)
            val children = checkNotNull(directory.listFiles())
            check(children.size <= 1 && children.all { it == document }) { "Unexpected owned destination entry" }
            return directory
        }

        internal fun checkedDocument(): File {
            checkedDirectory()
            check(created.get() && document.parentFile == directory && document.name == fileName)
            check(!Files.isSymbolicLink(document.toPath()) && document.canonicalFile == document && document.isFile)
            check(document.length() in 0..MAX_BYTES.toLong()) { "Owned diagnostic exceeds bound" }
            return document
        }

        /** The test deletes the exact provider document first; unknown/open entries are retained. */
        fun unregister(context: Context) {
            requireAudit(context)
            synchronized(active) {
                check(active.get() === this) { "Owned destination is not registered" }
                checkedDirectory()
                check(writeOpens.get() == writeCloses.get() && readOpens.get() == readCloses.get()) {
                    "Owned document descriptors are still open"
                }
                check(!document.exists() && checkNotNull(directory.listFiles()).isEmpty()) {
                    "Owned diagnostic must be deleted before unregistering"
                }
                check(directory.delete()) { "Cannot delete owned destination directory" }
                check(active.compareAndSet(this, null))
            }
            context.contentResolver.notifyChange(DocumentsContract.buildRootsUri(authority), null)
        }
    }

    companion object {
        const val MAX_BYTES = 4 * 1024 * 1024
        private const val JSON_MIME = "application/json"
        private val active = AtomicReference<Session?>()
        private val ROOT_COLUMNS = arrayOf(
            DocumentsContract.Root.COLUMN_ROOT_ID,
            DocumentsContract.Root.COLUMN_DOCUMENT_ID,
            DocumentsContract.Root.COLUMN_TITLE,
            DocumentsContract.Root.COLUMN_SUMMARY,
            DocumentsContract.Root.COLUMN_FLAGS,
            DocumentsContract.Root.COLUMN_MIME_TYPES,
            DocumentsContract.Root.COLUMN_AVAILABLE_BYTES,
        )
        private val DOCUMENT_COLUMNS = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED,
            DocumentsContract.Document.COLUMN_FLAGS,
        )

        fun register(context: Context): Session {
            requireAudit(context)
            return synchronized(active) {
                check(active.get() == null) { "An owned destination is already registered" }
                val uuid = UUID.randomUUID().toString()
                val cache = context.cacheDir.canonicalFile
                val directory = File(cache, "diagnostic-export-ui-$uuid")
                check(directory.mkdir()) { "Cannot create owned destination" }
                Session(directory, cache, uuid, "${context.packageName}.diagnosticexportfixture").also {
                    it.checkedDirectory()
                    active.set(it)
                    context.contentResolver.notifyChange(DocumentsContract.buildRootsUri(it.authority), null)
                }
            }
        }

        private fun requireAudit(context: Context) {
            check(
                context.packageName == "app.yomitori.yakuyomi.audit" && context.applicationInfo.uid == Process.myUid(),
            ) {
                "Isolated audit destination only"
            }
        }

        @Suppress("DEPRECATION")
        private fun systemPickerUids(context: Context): Set<Int> {
            val request = Intent(Intent.ACTION_CREATE_DOCUMENT)
                .addCategory(Intent.CATEGORY_OPENABLE)
                .setType(JSON_MIME)
            val systemFlags = ApplicationInfo.FLAG_SYSTEM or ApplicationInfo.FLAG_UPDATED_SYSTEM_APP
            return context.packageManager.queryIntentActivities(request, PackageManager.MATCH_DEFAULT_ONLY)
                .filter { (it.activityInfo.applicationInfo.flags and systemFlags) != 0 }
                .map { it.activityInfo.applicationInfo.uid }
                .toSet()
        }
    }
}
