package eu.kanade.tachiyomi.data.backup

import android.content.ContentResolver
import android.content.Context
import android.net.Uri
import eu.kanade.tachiyomi.data.backup.models.Backup
import eu.kanade.tachiyomi.data.backup.models.BackupCategory
import eu.kanade.tachiyomi.data.backup.models.BackupChapter
import eu.kanade.tachiyomi.data.backup.models.BackupHistory
import eu.kanade.tachiyomi.data.backup.models.BackupManga
import eu.kanade.tachiyomi.data.backup.models.BackupPreference
import eu.kanade.tachiyomi.data.backup.models.BackupSource
import eu.kanade.tachiyomi.data.backup.models.BackupSourcePreferences
import eu.kanade.tachiyomi.data.backup.models.IntPreferenceValue
import eu.kanade.tachiyomi.data.backup.models.StringSetPreferenceValue
import io.kotest.assertions.throwables.shouldThrow
import io.kotest.matchers.ints.shouldBeLessThanOrEqual
import io.kotest.matchers.shouldBe
import io.mockk.every
import io.mockk.mockk
import io.mockk.verify
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.protobuf.ProtoBuf
import org.junit.jupiter.api.Test
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.util.zip.GZIPOutputStream

@OptIn(ExperimentalSerializationApi::class)
class BackupDecoderTest {

    @Test
    fun `default limits allow realistic large metadata backup in raw and gzip formats`() {
        BackupDecoder.MAX_INPUT_BYTES shouldBe 64L * 1024 * 1024
        BackupDecoder.MAX_DECODED_BYTES shouldBe 64 * 1024 * 1024
        BackupDecoder.MAX_WIRE_FIELDS shouldBe 2_000_000

        val backup = Backup(
            backupManga = listOf(
                BackupManga(
                    source = -123456789L,
                    url = "/series/sample",
                    title = "Sample Series",
                    genre = listOf("Action", "Adventure"),
                    categories = listOf(0L, 1L, 2L),
                    chapters = List(50) { index ->
                        BackupChapter(url = "/series/sample/$index", name = "Chapter $index")
                    },
                    history = listOf(BackupHistory(url = "/series/sample/0", lastRead = 1000L, readDuration = 50L)),
                ),
            ),
            backupCategories = listOf(BackupCategory(name = "Main", order = 0L, id = 1L)),
            backupSources = listOf(BackupSource(name = "Fixture", sourceId = -123456789L)),
            backupPreferences = listOf(
                BackupPreference("int_pref", IntPreferenceValue(-1)),
                BackupPreference("set_pref", StringSetPreferenceValue(setOf("a", "b"))),
            ),
            backupSourcePreferences = listOf(
                BackupSourcePreferences(
                    sourceKey = "source_1",
                    prefs = listOf(BackupPreference("key", StringSetPreferenceValue(setOf("x")))),
                ),
            ),
        )
        val rawBytes = ProtoBuf.encodeToByteArray(Backup.serializer(), backup)
        val gzipBytes = gzip(rawBytes)
        val decoder = BackupDecoder(context = mockContext(), parser = ProtoBuf)

        decoder.decode(ByteArrayInputStream(rawBytes)).backupManga.single().chapters.size shouldBe 50
        decoder.decode(ByteArrayInputStream(gzipBytes)).backupManga.single().title shouldBe "Sample Series"
    }

    @Test
    fun `null input stream and short headers normalize to IOException`() {
        val resolver = mockk<ContentResolver>()
        val context = mockContext(resolver)
        val uri = mockk<Uri>()
        every { resolver.openInputStream(uri) } returns null
        val decoder = BackupDecoder(context = context, parser = ProtoBuf)

        shouldThrow<IOException> { decoder.decode(uri) }
        shouldThrow<IOException> { decoder.decode(ByteArrayInputStream(byteArrayOf())) }
        shouldThrow<IOException> { decoder.decode(ByteArrayInputStream(byteArrayOf(0x0a))) }
        shouldThrow<IOException> { decoder.decode(ByteArrayInputStream("{}".toByteArray())) }
        shouldThrow<IOException> { decoder.decode(ByteArrayInputStream("{\"a\":1}".toByteArray())) }
        shouldThrow<IOException> { decoder.decode(ByteArrayInputStream("{\n}".toByteArray())) }
    }

    @Test
    fun `raw input stops early when exceeding input or decoded byte limits`() {
        val backing = ByteArray(64 * 1024) { 0x08 }
        val inputStream = CountingInputStream(backing)
        val decoder = BackupDecoder(
            context = mockContext(),
            parser = ProtoBuf,
            maxInputBytes = 128L,
            maxDecodedBytes = 1024,
        )

        shouldThrow<IOException> { decoder.decode(inputStream) }
        inputStream.bytesRead shouldBeLessThanOrEqual 129

        val decodedStream = CountingInputStream(backing)
        val decodedCapped = BackupDecoder(
            context = mockContext(),
            parser = ProtoBuf,
            maxInputBytes = backing.size.toLong(),
            maxDecodedBytes = 128,
        )

        shouldThrow<IOException> { decodedCapped.decode(decodedStream) }
        // Okio buffers at most one 8 KiB segment on initial peek before readBoundedBytes rejects at 129 bytes.
        decodedStream.bytesRead shouldBeLessThanOrEqual 8192
    }

    @Test
    fun `gzip input enforces both compressed input and decompressed output limits`() {
        val expanded = ByteArray(128 * 1024) { 0x00 }
        val compressed = gzip(expanded)
        val parser = mockk<ProtoBuf>()

        val decodedCapped = BackupDecoder(
            context = mockContext(),
            parser = parser,
            maxInputBytes = compressed.size.toLong() + 1024L,
            maxDecodedBytes = 1024,
        )
        shouldThrow<IOException> { decodedCapped.decode(ByteArrayInputStream(compressed)) }
        verify(exactly = 0) { parser.decodeFromByteArray(Backup.serializer(), any()) }

        val compressedStream = CountingInputStream(compressed)
        val inputCapped = BackupDecoder(
            context = mockContext(),
            parser = parser,
            maxInputBytes = 32L,
            maxDecodedBytes = 256 * 1024,
        )
        shouldThrow<IOException> { inputCapped.decode(compressedStream) }
        compressedStream.bytesRead shouldBeLessThanOrEqual 33
        verify(exactly = 0) { parser.decodeFromByteArray(Backup.serializer(), any()) }
    }

    @Test
    fun `corrupt string length varints and malformed wire tokens normalize to IOException`() {
        val decoder = BackupDecoder(context = mockContext(), parser = ProtoBuf)

        // Backup.backupManga (field 1, len 6) -> BackupManga.url (field 2, len 0x7fffffff)
        val spoofedStringLength = byteArrayOf(
            0x0a,
            0x06,
            0x12,
            0xff.toByte(),
            0xff.toByte(),
            0xff.toByte(),
            0xff.toByte(),
            0x07,
        )
        val overlongVarint = ByteArray(13) { 0x80.toByte() }.apply {
            this[0] = 0x08
            this[12] = 0x01
        }
        val zeroFieldNumber = byteArrayOf(0x00, 0x00)
        val deprecatedGroupWireType = byteArrayOf(0x0b, 0x0c)

        listOf(spoofedStringLength, overlongVarint, zeroFieldNumber, deprecatedGroupWireType).forEach { payload ->
            shouldThrow<IOException> { decoder.decode(ByteArrayInputStream(payload)) }
        }
    }

    @Test
    fun `wire budget rejects repeated elements before ProtoBuf deserialization`() {
        val parser = mockk<ProtoBuf>()
        val decoder = BackupDecoder(
            context = mockContext(),
            parser = parser,
            maxWireFields = 10,
        )

        // Repeated empty BackupManga.genre strings (field 7, wire 2, len 0).
        val repeatedGenres = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x0a, 24))
            repeat(12) { write(byteArrayOf(0x3a, 0x00)) }
        }.toByteArray()
        shouldThrow<IOException> { decoder.decode(ByteArrayInputStream(repeatedGenres)) }

        // Packed BackupManga.categories varints (field 17 = tag 0x8a 0x01, wire 2, 12 one-byte varints).
        val packedCategories = ByteArrayOutputStream().apply {
            write(byteArrayOf(0x0a, 15))
            write(byteArrayOf(0x8a.toByte(), 0x01, 12))
            repeat(12) { write(0x01) }
        }.toByteArray()
        shouldThrow<IOException> { decoder.decode(ByteArrayInputStream(packedCategories)) }

        // Repeated StringSetPreferenceValue entries nested under Backup.backupPreferences.
        val repeatedPrefSet = ProtoBuf.encodeToByteArray(
            Backup.serializer(),
            Backup(
                backupManga = emptyList(),
                backupPreferences = listOf(
                    BackupPreference("k", StringSetPreferenceValue((1..12).map { "v$it" }.toSet())),
                ),
            ),
        )
        shouldThrow<IOException> { decoder.decode(ByteArrayInputStream(repeatedPrefSet)) }

        verify(exactly = 0) { parser.decodeFromByteArray(Backup.serializer(), any()) }
    }

    private fun mockContext(resolver: ContentResolver = mockk(relaxed = true)): Context = mockk(relaxed = true) {
        every { contentResolver } returns resolver
        every { getString(any()) } answers { "res:${firstArg<Int>()}" }
    }

    private fun gzip(bytes: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use { it.write(bytes) }
        return out.toByteArray()
    }

    private class CountingInputStream(private val data: ByteArray) : InputStream() {
        var bytesRead: Int = 0
            private set

        override fun read(): Int {
            if (bytesRead >= data.size) return -1
            return data[bytesRead++].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (bytesRead >= data.size) return -1
            val count = minOf(len, data.size - bytesRead)
            data.copyInto(b, off, bytesRead, bytesRead + count)
            bytesRead += count
            return count
        }
    }
}
