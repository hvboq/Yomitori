package eu.kanade.tachiyomi.data.backup

import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.backup.models.Backup
import kotlinx.serialization.SerializationException
import kotlinx.serialization.protobuf.ProtoBuf
import okio.BufferedSource
import okio.buffer
import okio.gzip
import okio.source
import tachiyomi.core.common.i18n.stringResource
import tachiyomi.i18n.MR
import uy.kohesive.injekt.Injekt
import uy.kohesive.injekt.api.get
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.nio.file.Files
import java.nio.file.InvalidPathException
import java.nio.file.LinkOption
import java.nio.file.Paths
import java.nio.file.StandardOpenOption

class BackupDecoder(
    private val context: Context,
    private val parser: ProtoBuf = Injekt.get(),
    private val maxInputBytes: Long = MAX_INPUT_BYTES,
    private val maxDecodedBytes: Int = MAX_DECODED_BYTES,
    private val maxWireFields: Int = MAX_WIRE_FIELDS,
) {
    /**
     * Decode a potentially-gzipped backup.
     */
    fun decode(uri: Uri): Backup {
        val scheme = try {
            uri.scheme
        } catch (_: RuntimeException) {
            null
        }
        val inputStream = if (scheme.equals("file", ignoreCase = true)) {
            openFileInputStreamNoFollow(uri)
        } else {
            context.contentResolver.openInputStream(uri)
                ?: throw corruptBackupException()
        }
        return inputStream.use(::decode)
    }

    private fun openFileInputStreamNoFollow(uri: Uri): InputStream {
        val rawPath = uri.path?.takeIf { it.isNotBlank() } ?: throw corruptBackupException()
        return try {
            val path = Paths.get(rawPath)
            if (Files.isSymbolicLink(path)) {
                throw corruptBackupException()
            }
            Files.newInputStream(path, StandardOpenOption.READ, LinkOption.NOFOLLOW_LINKS)
        } catch (_: IOException) {
            throw corruptBackupException()
        } catch (_: SecurityException) {
            throw corruptBackupException()
        } catch (_: InvalidPathException) {
            throw corruptBackupException()
        } catch (_: UnsupportedOperationException) {
            throw corruptBackupException()
        }
    }

    internal fun decode(inputStream: InputStream): Backup {
        val backupBytes = BoundedInputStream(inputStream, maxInputBytes).source().buffer().use { source ->
            if (!source.request(2)) {
                throw corruptBackupException()
            }
            val peeked = source.peek()
            val magic = ((peeked.readByte().toInt() and 0xff) shl 8) or (peeked.readByte().toInt() and 0xff)
            val decodedSource = when (magic) {
                MAGIC_GZIP_SIGNATURE -> source.gzip().buffer() // 0x1f8b is gzip magic bytes
                MAGIC_JSON_SIGNATURE1, MAGIC_JSON_SIGNATURE2, MAGIC_JSON_SIGNATURE3 -> {
                    throw IOException(context.stringResource(MR.strings.invalid_backup_file_json))
                }
                else -> source
            }
            decodedSource.use { readBoundedBytes(it, maxDecodedBytes) }
        }

        WireValidator(backupBytes, maxWireFields, ::corruptBackupException).validate()

        return try {
            parser.decodeFromByteArray(Backup.serializer(), backupBytes)
        } catch (_: SerializationException) {
            throw corruptBackupException()
        } catch (_: IllegalArgumentException) {
            throw corruptBackupException()
        } catch (_: IndexOutOfBoundsException) {
            throw corruptBackupException()
        }
    }

    private fun corruptBackupException(): IOException =
        IOException(context.stringResource(MR.strings.invalid_backup_file_unknown))

    private fun readBoundedBytes(source: BufferedSource, maxBytes: Int): ByteArray {
        require(maxBytes >= 0) { "maxBytes must be non-negative" }
        val output = ByteArrayOutputStream()
        val buffer = ByteArray(READ_BUFFER_BYTES)
        var total = 0
        while (true) {
            val remaining = maxBytes - total
            val toRead = minOf(buffer.size.toLong(), remaining.toLong() + 1L).toInt()
            val count = source.read(buffer, 0, toRead)
            if (count < 0) return output.toByteArray()
            if (count == 0) continue
            if (count > remaining) {
                throw IOException("Backup file exceeds maximum decoded size ($maxBytes bytes)")
            }
            output.write(buffer, 0, count)
            total += count
        }
    }

    private class BoundedInputStream(
        private val delegate: InputStream,
        private val maxBytes: Long,
    ) : InputStream() {
        private var totalRead = 0L

        override fun read(): Int {
            val value = delegate.read()
            if (value == -1) return -1
            if (totalRead >= maxBytes) {
                throw IOException("Backup file exceeds maximum input size ($maxBytes bytes)")
            }
            totalRead++
            return value
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (len == 0) return 0
            val remaining = maxBytes - totalRead
            val toRead = minOf(len.toLong(), remaining + 1L).toInt()
            val count = delegate.read(b, off, toRead)
            if (count <= 0) return count
            if (count.toLong() > remaining) {
                throw IOException("Backup file exceeds maximum input size ($maxBytes bytes)")
            }
            totalRead += count
            return count
        }

        override fun close() {
            delegate.close()
        }
    }

    private enum class WireScope {
        BACKUP,
        MANGA,
        SOURCE_PREFERENCES,
        PREFERENCE,
        PREFERENCE_VALUE,
        LEAF_MESSAGE,
    }

    private class WireValidator(
        private val bytes: ByteArray,
        private val maxFields: Int,
        private val corruptException: () -> IOException,
    ) {
        private var pos = 0
        private var fieldCount = 0

        fun validate() {
            scanMessage(bytes.size, WireScope.BACKUP)
        }

        private fun scanMessage(end: Int, scope: WireScope) {
            while (pos < end) {
                if (++fieldCount > maxFields) {
                    throw IOException("Backup file exceeds maximum field limit ($maxFields)")
                }
                val rawTag = readVarint64(end)
                val fieldNumber = rawTag ushr 3
                val wireType = (rawTag and 0x7L).toInt()
                if (rawTag < 0L ||
                    rawTag > 0xFFFF_FFFFL ||
                    fieldNumber <= 0L ||
                    fieldNumber > Int.MAX_VALUE.toLong()
                ) {
                    throw corruptException()
                }
                when (wireType) {
                    WIRE_VARINT -> readVarint64(end)
                    WIRE_64BIT -> skipExact(8, end)
                    WIRE_32BIT -> skipExact(4, end)
                    WIRE_LENGTH_DELIMITED -> {
                        val rawLen = readVarint64(end)
                        if (rawLen < 0L || rawLen > (end - pos).toLong()) {
                            throw corruptException()
                        }
                        val sliceEnd = pos + rawLen.toInt()
                        if (scope == WireScope.MANGA && fieldNumber == 17L) {
                            scanPackedVarints(sliceEnd)
                        } else {
                            val childScope = childScopeFor(scope, fieldNumber.toInt())
                            if (childScope != null) {
                                scanMessage(sliceEnd, childScope)
                            } else {
                                pos = sliceEnd
                            }
                        }
                    }
                    else -> throw corruptException()
                }
            }
        }

        private fun scanPackedVarints(end: Int) {
            while (pos < end) {
                if (++fieldCount > maxFields) {
                    throw IOException("Backup file exceeds maximum field limit ($maxFields)")
                }
                readVarint64(end)
            }
        }

        private fun childScopeFor(scope: WireScope, fieldNumber: Int): WireScope? = when (scope) {
            WireScope.BACKUP -> when (fieldNumber) {
                1 -> WireScope.MANGA
                2, 101, 106 -> WireScope.LEAF_MESSAGE
                104 -> WireScope.PREFERENCE
                105 -> WireScope.SOURCE_PREFERENCES
                else -> null
            }
            WireScope.MANGA -> when (fieldNumber) {
                16, 18, 104 -> WireScope.LEAF_MESSAGE
                else -> null
            }
            WireScope.SOURCE_PREFERENCES -> when (fieldNumber) {
                2 -> WireScope.PREFERENCE
                else -> null
            }
            WireScope.PREFERENCE -> when (fieldNumber) {
                2 -> WireScope.PREFERENCE_VALUE
                else -> null
            }
            WireScope.PREFERENCE_VALUE -> when (fieldNumber) {
                2 -> WireScope.LEAF_MESSAGE
                else -> null
            }
            WireScope.LEAF_MESSAGE -> null
        }

        private fun skipExact(count: Int, end: Int) {
            if (end - pos < count) throw corruptException()
            pos += count
        }

        private fun readVarint64(end: Int): Long {
            var result = 0L
            var shift = 0
            while (shift < 64) {
                if (pos >= end) throw corruptException()
                val byteValue = bytes[pos++].toInt()
                result = result or ((byteValue and 0x7f).toLong() shl shift)
                if ((byteValue and 0x80) == 0) return result
                shift += 7
            }
            throw corruptException()
        }
    }

    companion object {
        const val MAX_INPUT_BYTES = 64L * 1024 * 1024
        const val MAX_DECODED_BYTES = 64 * 1024 * 1024
        const val MAX_WIRE_FIELDS = 2_000_000

        private const val READ_BUFFER_BYTES = 8 * 1024
        private const val MAGIC_GZIP_SIGNATURE = 0x1f8b
        private const val MAGIC_JSON_SIGNATURE1 = 0x7b7d // `{}`
        private const val MAGIC_JSON_SIGNATURE2 = 0x7b22 // `{"`
        private const val MAGIC_JSON_SIGNATURE3 = 0x7b0a // `{\n`
        private const val WIRE_VARINT = 0
        private const val WIRE_64BIT = 1
        private const val WIRE_LENGTH_DELIMITED = 2
        private const val WIRE_32BIT = 5
    }
}
