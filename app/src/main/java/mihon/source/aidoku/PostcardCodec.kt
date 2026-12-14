package mihon.source.aidoku

import java.io.ByteArrayOutputStream
import java.io.EOFException
import java.nio.ByteBuffer
import java.nio.ByteOrder

internal class PostcardFormatException(message: String) : IllegalArgumentException(message)

internal class PostcardWriter(initialCapacity: Int = 256) {
    private val out = ByteArrayOutputStream(initialCapacity)

    fun toByteArray(): ByteArray = out.toByteArray()

    fun writeBool(value: Boolean) {
        out.write(if (value) 1 else 0)
    }

    fun writeU8(value: Int) {
        out.write(value and 0xff)
    }

    fun writeU16(value: Int) {
        writeVarULong(value.toLong() and 0xffffL)
    }

    fun writeVarUInt(value: UInt) {
        writeVarULong(value.toULong().toLong())
    }

    fun writeVarUInt(value: Int) {
        require(value >= 0) { "Negative length/discriminant: $value" }
        writeVarULong(value.toLong())
    }

    fun writeVarULong(value: Long) {
        var v = value
        while (true) {
            val byte = (v and 0x7fL).toInt()
            v = v ushr 7
            if (v == 0L) {
                out.write(byte)
                return
            } else {
                out.write(byte or 0x80)
            }
        }
    }

    fun writeVarInt(value: Int) {
        val zigzag = ((value shl 1) xor (value shr 31)).toUInt().toLong()
        writeVarULong(zigzag)
    }

    fun writeVarLong(value: Long) {
        val zigzag = (value shl 1) xor (value shr 63)
        writeVarULong(zigzag)
    }

    fun writeF32(value: Float) {
        val bits = java.lang.Float.floatToRawIntBits(value)
        out.write(bits and 0xff)
        out.write((bits ushr 8) and 0xff)
        out.write((bits ushr 16) and 0xff)
        out.write((bits ushr 24) and 0xff)
    }

    fun writeF64(value: Double) {
        val bits = java.lang.Double.doubleToRawLongBits(value)
        for (shift in 0 until 64 step 8) {
            out.write(((bits ushr shift) and 0xffL).toInt())
        }
    }

    fun writeRawBytes(bytes: ByteArray) {
        out.write(bytes)
    }

    fun writeByteArray(bytes: ByteArray) {
        writeVarUInt(bytes.size)
        out.write(bytes)
    }

    fun writeString(value: String) {
        val utf8 = value.toByteArray(Charsets.UTF_8)
        writeVarUInt(utf8.size)
        out.write(utf8)
    }

    inline fun <T> writeOption(value: T?, writeValue: (T) -> Unit) {
        if (value == null) {
            writeU8(0)
        } else {
            writeU8(1)
            writeValue(value)
        }
    }

    inline fun <T> writeList(items: List<T>, writeItem: (T) -> Unit) {
        writeVarUInt(items.size)
        for (item in items) {
            writeItem(item)
        }
    }

    inline fun <K, V> writeMap(map: Map<K, V>, writeEntry: (K, V) -> Unit) {
        writeVarUInt(map.size)
        for ((k, v) in map) {
            writeEntry(k, v)
        }
    }
}

internal class PostcardReader(
    private val data: ByteArray,
    private val maxCollectionElements: Int = MAX_COLLECTION_ELEMENTS,
    private val maxStringBytes: Int = MAX_STRING_BYTES,
) {
    private var pos = 0
    private var remainingElements = maxCollectionElements

    val remaining: Int get() = data.size - pos

    fun readBool(): Boolean {
        val b = readU8()
        return when (b) {
            0 -> false
            1 -> true
            else -> throw PostcardFormatException("Invalid bool byte: $b")
        }
    }

    fun readU8(): Int {
        if (pos >= data.size) throw PostcardFormatException("Unexpected EOF at offset $pos")
        return data[pos++].toInt() and 0xff
    }

    fun readU16(): Int {
        val value = readVarULong(maxBits = 16)
        return value.toInt()
    }

    fun readVarUInt(): Int {
        val value = readVarULong(maxBits = 32)
        if (value > Int.MAX_VALUE.toLong()) {
            throw PostcardFormatException("VarUInt overflow: $value")
        }
        return value.toInt()
    }

    fun readVarULong(maxBits: Int = 64): Long {
        var result = 0L
        var shift = 0
        while (true) {
            if (pos >= data.size) throw PostcardFormatException("Unexpected EOF in varint at offset $pos")
            val b = data[pos++].toInt() and 0xff
            val payload = (b and 0x7f).toLong()
            if (shift >= maxBits || (maxBits < 64 && payload >= (1L shl (maxBits - shift))) ||
                (shift == 63 && payload > 1L)
            ) {
                throw PostcardFormatException("VarInt overflow for $maxBits-bit unsigned value")
            }
            result = result or (payload shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
        }
    }

    fun readVarInt(): Int {
        val raw = readVarULong(maxBits = 32).toInt()
        return (raw ushr 1) xor -(raw and 1)
    }

    fun readVarLong(): Long {
        val raw = readVarULong(maxBits = 64)
        return (raw ushr 1) xor -(raw and 1L)
    }

    fun readF32(): Float {
        if (remaining < 4) throw PostcardFormatException("Unexpected EOF reading f32 at $pos")
        val bits = (data[pos].toInt() and 0xff) or
            ((data[pos + 1].toInt() and 0xff) shl 8) or
            ((data[pos + 2].toInt() and 0xff) shl 16) or
            ((data[pos + 3].toInt() and 0xff) shl 24)
        pos += 4
        return java.lang.Float.intBitsToFloat(bits)
    }

    fun readF64(): Double {
        if (remaining < 8) throw PostcardFormatException("Unexpected EOF reading f64 at $pos")
        val value = ByteBuffer.wrap(data, pos, 8).order(ByteOrder.LITTLE_ENDIAN).double
        pos += 8
        return value
    }

    fun readByteArray(): ByteArray {
        val len = readVarUInt()
        if (len < 0 || len > maxStringBytes || len > remaining) {
            throw PostcardFormatException("Invalid byte array length $len (remaining=$remaining)")
        }
        val slice = data.copyOfRange(pos, pos + len)
        pos += len
        return slice
    }

    fun readString(): String {
        val len = readVarUInt()
        if (len < 0 || len > maxStringBytes || len > remaining) {
            throw PostcardFormatException("Invalid string length $len (remaining=$remaining)")
        }
        val str = String(data, pos, len, Charsets.UTF_8)
        pos += len
        return str
    }

    inline fun <T> readOption(readValue: () -> T): T? {
        return when (val tag = readU8()) {
            0 -> null
            1 -> readValue()
            else -> throw PostcardFormatException("Invalid Option tag: $tag")
        }
    }

    inline fun <T> readList(readItem: () -> T): List<T> {
        val count = readCollectionCount(1)
        if (count == 0) return emptyList()
        val result = ArrayList<T>(minOf(count, 1024))
        repeat(count) {
            result.add(readItem())
        }
        return result
    }

    inline fun <K, V> readMap(readEntry: () -> Pair<K, V>): Map<K, V> {
        val count = readCollectionCount(2)
        if (count == 0) return emptyMap()
        val result = LinkedHashMap<K, V>(minOf(count, 256))
        repeat(count) {
            val (k, v) = readEntry()
            result[k] = v
        }
        return result
    }

    fun readCollectionCount(elementsPerEntry: Int): Int {
        val count = readVarUInt()
        if (count < 0 || count > remainingElements / elementsPerEntry) {
            throw PostcardFormatException("Collection count $count exceeds budget $remainingElements")
        }
        remainingElements -= count * elementsPerEntry
        return count
    }

    companion object {
        const val MAX_COLLECTION_ELEMENTS = 200_000
        const val MAX_STRING_BYTES = 16 * 1024 * 1024
    }
}
