package mihon.core.archive

import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.IOException
import java.io.InputStream

class ArchiveReader(pfd: ParcelFileDescriptor) : Closeable {
    private val size: Long
    private val address: Long
    private var closed = false

    // The reader and each open entry/enumeration own one reference to the same mapping.
    private var references = 1

    init {
        try {
            val statSize = pfd.statSize
            if (statSize <= 0L) throw IOException("Archive file is empty or has unknown size")
            size = statSize
            address = Os.mmap(0, statSize, OsConstants.PROT_READ, OsConstants.MAP_PRIVATE, pfd.fileDescriptor, 0)
        } catch (failure: Throwable) {
            runCatching { pfd.close() }.exceptionOrNull()?.let { cleanup ->
                if (cleanup !== failure) failure.addSuppressed(cleanup)
            }
            throw failure
        }
    }

    @Synchronized
    private fun openStream(): ArchiveInputStream {
        if (closed) throw IOException("Archive reader is closed")
        return ArchiveInputStream(address, size, ::release).also { references++ }
    }

    @Synchronized
    private fun release() {
        if (--references == 0) Os.munmap(address, size)
    }

    fun <T> useEntries(
        maxEntries: Int = MAX_ARCHIVE_ENTRIES,
        block: (Sequence<ArchiveEntry>) -> T,
    ): T {
        require(maxEntries >= 0) { "maxEntries must be non-negative" }
        return openStream().use { archive ->
            block(boundedEntriesSequence(archive::getNextEntry, maxEntries))
        }
    }

    /**
     * Scans archive entries in a single pass with an entry count cap.
     * The supplied stream opener reads from the active entry without reopening the archive,
     * may be opened at most once per entry, and becomes invalid once iteration advances.
     */
    fun forEachEntry(action: (entry: ArchiveEntry, openCurrentStream: () -> InputStream) -> Unit) {
        forEachEntry(MAX_ENTRIES, action)
    }

    fun forEachEntry(
        maxEntries: Int,
        action: (entry: ArchiveEntry, openCurrentStream: () -> InputStream) -> Unit,
    ) {
        openStream().use { archive ->
            scanEntries(archive::getNextEntry, archive, maxEntries, action)
        }
    }

    fun getInputStream(entryName: String): InputStream? = getInputStream(entryName, MAX_ENTRIES)

    fun getInputStream(entryName: String, maxEntries: Int): InputStream? {
        require(maxEntries >= 0) { "maxEntries must be non-negative" }
        val archive = openStream()
        try {
            if (findFileEntry(archive::getNextEntry, entryName, maxEntries) != null) {
                return archive
            }
        } catch (e: Throwable) {
            runCatching(archive::close).exceptionOrNull()?.let(e::addSuppressed)
            throw e
        }
        archive.close()
        return null
    }

    @Synchronized
    override fun close() {
        if (closed) return
        closed = true
        release()
    }

    companion object {
        const val MAX_ENTRIES = 100_000
        const val MAX_ARCHIVE_ENTRIES = 50_000
        const val MAX_IMAGE_PROBES = 4_096

        fun boundedEntriesSequence(
            nextEntry: () -> ArchiveEntry?,
            maxEntries: Int = MAX_ARCHIVE_ENTRIES,
        ): Sequence<ArchiveEntry> {
            require(maxEntries >= 0) { "maxEntries must be non-negative" }
            var entryCount = 0
            return generateSequence {
                val entry = nextEntry() ?: return@generateSequence null
                if (++entryCount > maxEntries) {
                    throw IOException("Archive entry limit exceeded ($maxEntries)")
                }
                entry
            }
        }

        fun findFileEntry(
            nextEntry: () -> ArchiveEntry?,
            entryName: String,
            maxEntries: Int = MAX_ENTRIES,
        ): ArchiveEntry? {
            require(maxEntries >= 0) { "maxEntries must be non-negative" }
            var entryCount = 0
            while (true) {
                val entry = nextEntry() ?: return null
                if (++entryCount > maxEntries) {
                    throw IOException("Archive entry limit exceeded ($maxEntries)")
                }
                if (entry.isFile && entry.name == entryName) {
                    return entry
                }
            }
        }

        fun scanEntries(
            nextEntry: () -> ArchiveEntry?,
            currentStream: InputStream,
            maxEntries: Int = MAX_ENTRIES,
            action: (entry: ArchiveEntry, openCurrentStream: () -> InputStream) -> Unit,
        ) {
            require(maxEntries >= 0) { "maxEntries must be non-negative" }
            var entryCount = 0
            var generation = 0
            val scanLock = Any()
            try {
                while (true) {
                    val (entry, currentGeneration) = synchronized(scanLock) {
                        generation++
                        val next = nextEntry() ?: return@synchronized null to generation
                        if (++entryCount > maxEntries) {
                            throw IOException("Archive entry limit exceeded ($maxEntries)")
                        }
                        next to ++generation
                    }
                    if (entry == null) break
                    var opened = false
                    action(entry) {
                        synchronized(scanLock) {
                            if (generation != currentGeneration) {
                                throw IOException("Archive entry stream is closed")
                            }
                            if (opened) {
                                throw IOException("Archive entry stream was already opened")
                            }
                            opened = true
                            EntryBoundInputStream(currentStream, scanLock) { generation == currentGeneration }
                        }
                    }
                }
            } finally {
                synchronized(scanLock) {
                    generation++
                }
            }
        }
    }

    private class EntryBoundInputStream(
        private val delegate: InputStream,
        private val scanLock: Any,
        private val isCurrentEntry: () -> Boolean,
    ) : InputStream() {
        private var closed = false

        private fun requireActive() {
            if (closed || !isCurrentEntry()) {
                throw IOException("Archive entry stream is closed")
            }
        }

        override fun read(): Int = synchronized(scanLock) {
            requireActive()
            delegate.read()
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (off < 0 || len < 0 || len > b.size - off) {
                throw IndexOutOfBoundsException()
            }
            return synchronized(scanLock) {
                requireActive()
                if (len == 0) 0 else delegate.read(b, off, len)
            }
        }

        override fun close() {
            synchronized(scanLock) {
                closed = true
            }
        }
    }
}
