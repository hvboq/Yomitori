package mihon.core.archive

import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import mihon.core.archive.ArchiveEntry as MihonArchiveEntry

internal class ArchiveInputStream(buffer: Long, size: Long, private val onClose: () -> Unit) : InputStream() {
    private var isClosed = false

    private val oneByteBuffer = ByteBuffer.allocateDirect(1)
    private val archive = Archive.readNew()

    init {
        try {
            Archive.setCharset(archive, Charsets.UTF_8.name().toByteArray())
            Archive.readSupportFilterAll(archive)
            Archive.readSupportFormatAll(archive)
            Archive.readOpenMemoryUnsafe(archive, buffer, size)
        } catch (e: Throwable) {
            runCatching { Archive.readFree(archive) }.exceptionOrNull()?.let(e::addSuppressed)
            throw e
        }
    }

    private fun requireOpen() {
        if (isClosed) throw IOException("Archive entry stream is closed")
    }

    @Synchronized
    override fun read(): Int {
        requireOpen()
        oneByteBuffer.clear()
        Archive.readData(archive, oneByteBuffer)
        return if (oneByteBuffer.position() == 0) -1 else oneByteBuffer.get(0).toUByte().toInt()
    }

    @Synchronized
    override fun read(b: ByteArray, off: Int, len: Int): Int {
        val buffer = ByteBuffer.wrap(b, off, len)
        if (!buffer.hasRemaining()) return 0
        requireOpen()
        Archive.readData(archive, buffer)
        val count = buffer.position() - off
        return if (count == 0) -1 else count
    }

    @Synchronized
    override fun close() {
        if (isClosed) return
        isClosed = true
        try {
            Archive.readFree(archive)
        } finally {
            onClose()
        }
    }

    @Synchronized
    fun getNextEntry(): MihonArchiveEntry? {
        requireOpen()
        return Archive.readNextHeader(archive).takeUnless { it == 0L }?.let { entry ->
            val name = ArchiveEntry.pathnameUtf8(entry)
                ?: ArchiveEntry.pathname(entry)?.decodeToString()
                ?: throw IOException("Archive entry is missing a readable pathname")
            val isFile = ArchiveEntry.filetype(entry) == ArchiveEntry.AE_IFREG
            MihonArchiveEntry(name, isFile)
        }
    }
}
