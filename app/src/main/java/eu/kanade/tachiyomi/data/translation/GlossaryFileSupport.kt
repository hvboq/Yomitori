package eu.kanade.tachiyomi.data.translation

import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.system.StructStat
import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

internal data class GlossaryFileIdentity(val device: Long, val inode: Long, val links: Long, val mode: Int) {
    fun requireRegular() {
        check(mode and 0xf000 == 0x8000 && mode and 63 == 0 && links == 1L)
    }

    fun requireDirectory() {
        check(mode and 0xf000 == 0x4000 && mode and 63 == 0)
    }

    fun requireAnyDirectory() {
        check(mode and 0xf000 == 0x4000)
    }

    fun sameDirectoryAs(other: GlossaryFileIdentity?): Boolean =
        other != null && device == other.device && inode == other.inode && mode == other.mode
}

internal interface PosixFileSupport {
    fun lstat(path: Path): GlossaryFileIdentity?
    fun mkdir(path: Path)
    fun read(path: Path, expected: GlossaryFileIdentity, limit: Int): ByteArray
    fun writeNew(path: Path, bytes: ByteArray, created: (GlossaryFileIdentity) -> Unit)
    fun syncDirectory(path: Path, expected: GlossaryFileIdentity, requirePrivate: Boolean = true)
    fun replace(temp: Path, destination: Path) {
        Files.move(temp, destination, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}

internal object AndroidPosixFileSupport : PosixFileSupport {
    private fun StructStat.identity() = GlossaryFileIdentity(st_dev, st_ino, st_nlink, st_mode)

    override fun lstat(path: Path): GlossaryFileIdentity? = try {
        Os.lstat(path.toString()).identity()
    } catch (exception: ErrnoException) {
        if (exception.errno != OsConstants.ENOENT) throw exception
        null
    }

    override fun mkdir(path: Path) = Os.mkdir(path.toString(), 448)

    override fun read(path: Path, expected: GlossaryFileIdentity, limit: Int): ByteArray {
        expected.requireRegular()
        val fd = Os.open(path.toString(), OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK, 0)
        try {
            val stat = Os.fstat(fd)
            check(stat.identity() == expected && stat.st_size in 0..limit.toLong())
            val out = ByteArrayOutputStream(stat.st_size.toInt())
            val buffer = ByteArray(8192)
            while (out.size() <= limit) {
                val count = Os.read(fd, buffer, 0, minOf(buffer.size, limit + 1 - out.size()))
                if (count == 0) break
                out.write(buffer, 0, count)
            }
            check(out.size() <= limit && Os.fstat(fd).identity() == expected && lstat(path) == expected)
            return out.toByteArray()
        } finally {
            Os.close(fd)
        }
    }

    override fun writeNew(path: Path, bytes: ByteArray, created: (GlossaryFileIdentity) -> Unit) {
        val flags = OsConstants.O_CREAT or OsConstants.O_EXCL or OsConstants.O_NOFOLLOW or OsConstants.O_WRONLY
        val fd = Os.open(path.toString(), flags, 384)
        try {
            val identity = Os.fstat(fd).identity()
            identity.requireRegular()
            created(identity)
            var offset = 0
            while (offset < bytes.size) {
                val count = Os.write(fd, bytes, offset, bytes.size - offset)
                check(count > 0)
                offset += count
            }
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    }

    override fun syncDirectory(path: Path, expected: GlossaryFileIdentity, requirePrivate: Boolean) {
        val flags = OsConstants.O_RDONLY or OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK
        val fd = Os.open(path.toString(), flags, 0)
        try {
            Os.fstat(fd).identity().also {
                if (requirePrivate) it.requireDirectory() else it.requireAnyDirectory()
                check(it.sameDirectoryAs(expected))
            }
            Os.fsync(fd)
        } finally {
            Os.close(fd)
        }
    }
}
