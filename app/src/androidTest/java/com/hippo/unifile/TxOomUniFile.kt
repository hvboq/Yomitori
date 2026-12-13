// This test-only package permits delegation through UniFile's package-private constructor.
package com.hippo.unifile

import android.net.Uri
import java.io.InputStream
import java.io.OutputStream

internal class TxOomUniFile(
    private val delegate: UniFile,
    private val onFindFile: (String) -> Unit,
) : UniFile(null) {
    private fun wrap(file: UniFile?): UniFile? = file?.let { TxOomUniFile(it, onFindFile) }
    override fun createFile(name: String): UniFile? = wrap(delegate.createFile(name))
    override fun createDirectory(name: String): UniFile? = wrap(delegate.createDirectory(name))
    override fun getUri(): Uri = delegate.uri
    override fun getName(): String? = delegate.name
    override fun getType(): String? = delegate.type
    override fun getFilePath(): String? = delegate.filePath
    override fun isDirectory(): Boolean = delegate.isDirectory
    override fun isFile(): Boolean = delegate.isFile
    override fun lastModified(): Long = delegate.lastModified()
    override fun length(): Long = delegate.length()
    override fun canRead(): Boolean = delegate.canRead()
    override fun canWrite(): Boolean = delegate.canWrite()
    override fun delete(): Boolean = delegate.delete()
    override fun exists(): Boolean = delegate.exists()
    override fun listFiles(): Array<UniFile>? = delegate.listFiles()?.map {
        requireNotNull(wrap(it))
    }?.toTypedArray()
    override fun listFiles(filter: FilenameFilter): Array<UniFile>? =
        delegate.listFiles(filter)?.map { requireNotNull(wrap(it)) }?.toTypedArray()
    override fun findFile(name: String): UniFile? {
        onFindFile(name)
        return wrap(delegate.findFile(name))
    }
    override fun renameTo(name: String): Boolean = delegate.renameTo(name)
    override fun openOutputStream(): OutputStream = delegate.openOutputStream()
    override fun openOutputStream(append: Boolean): OutputStream = delegate.openOutputStream(append)
    override fun openInputStream(): InputStream = delegate.openInputStream()
    override fun createRandomAccessFile(mode: String): UniRandomAccessFile = delegate.createRandomAccessFile(mode)
}
