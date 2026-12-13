package mihon.archive

import android.system.Os
import org.junit.Assert.assertEquals
import java.io.File

private val MAPPED_FILE = Regex("""\S+\s+\S+\s+\S+\s+\S+\s+(\d+)\s+(.+)""")

/** Matches the private fixture by filename, directory, device, and inode, including Android path aliases. */
internal class ArchiveFixtureMapping(private val file: File) {
    private val identity = Os.stat(file.absolutePath)
    private val directory = Os.stat(checkNotNull(file.absoluteFile.parent))

    fun isMapped(): Boolean = count() == 1

    fun requireMapped(message: String) = assertEquals(message, 1, count())

    fun count(): Int = File("/proc/self/maps").useLines { lines ->
        lines.filter { it.endsWith("/${file.name}") }.count { line ->
            val row = MAPPED_FILE.matchEntire(line) ?: return@count false
            val (inode, path) = row.destructured
            if (inode.toULongOrNull() != identity.st_ino.toULong()) return@count false
            val backing = Os.stat(path)
            val parent = Os.stat(checkNotNull(File(path).parent))
            backing.st_dev == identity.st_dev && backing.st_ino == identity.st_ino &&
                parent.st_dev == directory.st_dev && parent.st_ino == directory.st_ino
        }
    }
}
