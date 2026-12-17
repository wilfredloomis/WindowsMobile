package org.lumiax.runtimes.silverlight.clr

import java.net.URLDecoder
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * Reads standard .NET binary `.resources` streams (`0xBEEFCACE` format), such
 * as `<AssemblyName>.g.resources` where MSBuild embeds Silverlight XAML pages
 * (`app.xaml`, `mainpage.xaml`, etc.) as `Stream` or `ByteArray` entries.
 */
object DotNetResourceReader {
    const val MAGIC: Int = 0xBEEFCACE.toInt()

    private const val TYPE_NULL = 0
    private const val TYPE_STRING = 1
    private const val TYPE_BYTE_ARRAY = 0x20
    private const val TYPE_STREAM = 0x21
    private const val MAX_RESOURCES = 4_096

    fun read(bytes: ByteArray): Map<String, ByteArray> {
        if (bytes.size < 28) return emptyMap()
        val cursor = Cursor(bytes)
        if (cursor.readInt32() != MAGIC) return emptyMap()
        val headerVersion = cursor.readInt32()
        if (headerVersion < 1) return emptyMap()
        val skipBytes = cursor.readInt32()
        if (skipBytes < 0 || skipBytes > cursor.remaining) return emptyMap()
        cursor.skip(skipBytes)

        val runtimeVersion = cursor.readInt32()
        if (runtimeVersion != 1 && runtimeVersion != 2) return emptyMap()
        val resourceCount = cursor.readInt32()
        if (resourceCount !in 0..MAX_RESOURCES) return emptyMap()
        if (resourceCount == 0) return emptyMap()
        val typeCount = cursor.readInt32()
        if (typeCount !in 0..MAX_RESOURCES) return emptyMap()

        val types = ArrayList<String>(typeCount)
        repeat(typeCount) {
            types += cursor.read7BitString()
        }

        // Pad to 8-byte boundary from start of the .resources stream.
        val pad = (8 - (cursor.position and 7)) and 7
        if (pad > cursor.remaining) return emptyMap()
        cursor.skip(pad)

        // Skip name hashes (4 bytes * resourceCount).
        val hashesBytes = resourceCount * 4
        if (hashesBytes > cursor.remaining) return emptyMap()
        cursor.skip(hashesBytes)

        val nameOffsets = IntArray(resourceCount)
        for (i in 0 until resourceCount) {
            nameOffsets[i] = cursor.readInt32()
        }

        val dataSectionOffset = cursor.readInt32()
        val nameSectionOffset = cursor.position
        if (dataSectionOffset < nameSectionOffset || dataSectionOffset > bytes.size) return emptyMap()

        val entries = LinkedHashMap<String, ByteArray>(resourceCount)
        for (i in 0 until resourceCount) {
            val namePos = nameSectionOffset + nameOffsets[i]
            if (namePos < nameSectionOffset || namePos >= dataSectionOffset) continue
            val nameCursor = Cursor(bytes, namePos)
            val utf16ByteLen = nameCursor.read7BitInt()
            if (utf16ByteLen < 0 || utf16ByteLen > dataSectionOffset - nameCursor.position) continue
            val rawName = String(bytes, nameCursor.position, utf16ByteLen, StandardCharsets.UTF_16LE)
            nameCursor.skip(utf16ByteLen)
            if (nameCursor.remaining < 4) continue
            val dataRelOffset = nameCursor.readInt32()
            val dataPos = dataSectionOffset + dataRelOffset
            if (dataPos < dataSectionOffset || dataPos >= bytes.size) continue

            val payload = decodePayload(Cursor(bytes, dataPos), runtimeVersion, types) ?: continue
            val normalizedName = normalizeResourceKey(rawName)
            entries[normalizedName] = payload
        }
        return entries
    }

    fun decodeText(bytes: ByteArray): String {
        if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xff) == 0xef &&
            (bytes[1].toInt() and 0xff) == 0xbb &&
            (bytes[2].toInt() and 0xff) == 0xbf
        ) {
            return String(bytes, 3, bytes.size - 3, StandardCharsets.UTF_8)
        }
        if (bytes.size >= 2 &&
            (bytes[0].toInt() and 0xff) == 0xff &&
            (bytes[1].toInt() and 0xff) == 0xfe
        ) {
            return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
        }
        return String(bytes, StandardCharsets.UTF_8)
    }

    private fun normalizeResourceKey(name: String): String {
        val decoded = try {
            URLDecoder.decode(name, StandardCharsets.UTF_8.name())
        } catch (_: IllegalArgumentException) {
            name
        }
        return decoded.replace('\\', '/').trimStart('/').lowercase()
    }

    private fun decodePayload(cursor: Cursor, runtimeVersion: Int, types: List<String>): ByteArray? {
        if (cursor.remaining < 1) return null
        val typeCode = cursor.read7BitInt()
        if (runtimeVersion == 2) {
            return when (typeCode) {
                TYPE_NULL -> null
                TYPE_STRING -> cursor.read7BitString().toByteArray(StandardCharsets.UTF_8)
                TYPE_BYTE_ARRAY, TYPE_STREAM -> {
                    if (cursor.remaining < 4) return null
                    val length = cursor.readInt32()
                    if (length < 0 || length > cursor.remaining) return null
                    cursor.readBytes(length)
                }
                else -> null
            }
        } else {
            if (typeCode < 0 || typeCode >= types.size) return null
            val typeName = types[typeCode]
            return when {
                typeName.startsWith("System.String") -> cursor.read7BitString().toByteArray(StandardCharsets.UTF_8)
                typeName.contains("Byte[]") || typeName.contains("Stream") -> {
                    if (cursor.remaining < 4) return null
                    val length = cursor.readInt32()
                    if (length < 0 || length > cursor.remaining) return null
                    cursor.readBytes(length)
                }
                else -> null
            }
        }
    }

    private class Cursor(private val data: ByteArray, var position: Int = 0) {
        val remaining: Int get() = data.size - position

        fun skip(count: Int) {
            require(count in 0..remaining) { "Truncated .resources stream" }
            position += count
        }

        fun readInt32(): Int {
            require(remaining >= 4) { "Truncated .resources int32" }
            val v = ByteBuffer.wrap(data, position, 4).order(ByteOrder.LITTLE_ENDIAN).int
            position += 4
            return v
        }

        fun read7BitInt(): Int {
            var count = 0
            var shift = 0
            while (shift < 35) {
                require(remaining >= 1) { "Truncated .resources 7-bit integer" }
                val b = data[position++].toInt() and 0xff
                count = count or ((b and 0x7f) shl shift)
                if ((b and 0x80) == 0) return count
                shift += 7
            }
            throw IllegalArgumentException("Corrupt 7-bit integer in .resources stream")
        }

        fun read7BitString(): String {
            val len = read7BitInt()
            require(len in 0..remaining) { "Truncated .resources string" }
            val s = String(data, position, len, StandardCharsets.UTF_8)
            position += len
            return s
        }

        fun readBytes(length: Int): ByteArray {
            require(length in 0..remaining) { "Truncated .resources byte slice" }
            val out = data.copyOfRange(position, position + length)
            position += length
            return out
        }
    }
}
