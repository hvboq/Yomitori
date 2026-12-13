package mihon.core.archive

import android.content.Context
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.StructStat
import com.hippo.unifile.UniFile
import me.zhanghai.android.libarchive.Archive
import me.zhanghai.android.libarchive.ArchiveEntry
import java.io.Closeable
import java.io.IOException
import java.nio.ByteBuffer

class ZipWriter(val context: Context, file: UniFile) : Closeable {
    private val pfd: ParcelFileDescriptor
    private val archive: Long
    private val entry: Long
    private val buffer: ByteBuffer
    private var isClosed = false

    init {
        var openedPfd: ParcelFileDescriptor? = null
        var createdArchive = 0L
        var createdEntry = 0L
        try {
            openedPfd = file.openFileDescriptor(context, "wt")
            createdArchive = Archive.writeNew()
            createdEntry = ArchiveEntry.new2(createdArchive)
            buffer = ByteBuffer.allocateDirect(8192)
            Archive.setCharset(createdArchive, Charsets.UTF_8.name().toByteArray())
            Archive.writeSetFormatZip(createdArchive)
            // Level zero selects STORE in libarchive.
            // Re-select DEFLATE so stream readers can find the end of each entry.
            Archive.writeSetFormatOption(
                createdArchive,
                "zip".toByteArray(),
                "compression-level".toByteArray(),
                "0".toByteArray(),
            )
            Archive.writeZipSetCompressionDeflate(createdArchive)
            Archive.writeOpenFd(createdArchive, openedPfd.fd)
            pfd = openedPfd
            archive = createdArchive
            entry = createdEntry
        } catch (failure: Throwable) {
            if (createdEntry != 0L) {
                runCatching { ArchiveEntry.free(createdEntry) }.exceptionOrNull()?.let { cleanup ->
                    if (cleanup !== failure) failure.addSuppressed(cleanup)
                }
            }
            if (createdArchive != 0L) {
                runCatching { Archive.writeFree(createdArchive) }.exceptionOrNull()?.let { cleanup ->
                    if (cleanup !== failure) failure.addSuppressed(cleanup)
                }
            }
            if (openedPfd != null) {
                runCatching { openedPfd.close() }.exceptionOrNull()?.let { cleanup ->
                    if (cleanup !== failure) failure.addSuppressed(cleanup)
                }
            }
            throw failure
        }
    }

    fun write(file: UniFile) {
        file.openFileDescriptor(context, "r").use {
            val fd = it.fileDescriptor
            ArchiveEntry.clear(entry)
            ArchiveEntry.setPathnameUtf8(entry, file.name)
            val stat = Os.fstat(fd)
            ArchiveEntry.setStat(entry, stat.toArchiveStat())
            Archive.writeHeader(archive, entry)
            while (true) {
                buffer.clear()
                Os.read(fd, buffer)
                if (buffer.position() == 0) break
                buffer.flip()
                while (buffer.hasRemaining()) {
                    val before = buffer.position()
                    Archive.writeData(archive, buffer)
                    if (buffer.position() - before <= 0) {
                        throw IOException("Archive short write made no progress")
                    }
                }
            }
            Archive.writeFinishEntry(archive)
        }
    }

    @Synchronized
    override fun close() {
        if (isClosed) return
        isClosed = true
        var failure: Throwable? = null
        fun record(error: Throwable) {
            val previous = failure
            if (previous == null) {
                failure = error
            } else if (error !== previous) {
                previous.addSuppressed(error)
            }
        }
        try {
            ArchiveEntry.free(entry)
        } catch (e: Throwable) {
            record(e)
        } finally {
            try {
                Archive.writeFree(archive)
            } catch (e: Throwable) {
                record(e)
            } finally {
                try {
                    pfd.close()
                } catch (e: Throwable) {
                    record(e)
                }
            }
        }
        failure?.let { throw it }
    }
}

private fun StructStat.toArchiveStat() = ArchiveEntry.StructStat().apply {
    stDev = st_dev
    stMode = st_mode
    stNlink = st_nlink.toInt()
    stUid = st_uid
    stGid = st_gid
    stRdev = st_rdev
    stSize = st_size
    stBlksize = st_blksize
    stBlocks = st_blocks
    stAtim = st_atime.toTimespec()
    stMtim = st_mtime.toTimespec()
    stCtim = st_ctime.toTimespec()
    stIno = st_ino
}

private fun Long.toTimespec() = ArchiveEntry.StructTimespec().also { it.tvSec = this }
