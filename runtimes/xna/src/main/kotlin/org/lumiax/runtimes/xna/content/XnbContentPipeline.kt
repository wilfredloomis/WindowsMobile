package org.lumiax.runtimes.xna.content

import org.lumiax.runtimes.xna.game.XnaRectangle
import org.lumiax.runtimes.xna.game.XnaVector3
import org.lumiax.runtimes.xna.graphics.GraphicsDevice
import org.lumiax.runtimes.xna.graphics.SpriteFont
import org.lumiax.runtimes.xna.graphics.SurfaceFormat
import org.lumiax.runtimes.xna.graphics.Texture2D
import org.lumiax.runtimes.xna.input.Song
import org.lumiax.runtimes.xna.input.SoundEffect
import org.lumiax.runtimes.xna.input.XnaAudioOutputSink
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

data class XnbTypeReaderDecl(
    val readerTypeName: String,
    val version: Int,
)

data class XnbHeader(
    val platform: Char,
    val formatVersion: Int,
    val isHiDef: Boolean,
    val isCompressed: Boolean,
    val fileSize: Int,
    val typeReaders: List<XnbTypeReaderDecl>,
    val sharedResourceCount: Int,
)

/**
 * Binary cursor for XNA 4.0 `.xnb` asset streams (little-endian with 7-bit
 * encoded integers and strings per the XNA Content Pipeline binary specification).
 */
class XnbBinaryReader(private val data: ByteArray, startOffset: Int = 0) {
    var position: Int = startOffset
        private set

    fun readByte(): Int {
        require(position < data.size) { "Unexpected EOF in XNB stream at $position" }
        return data[position++].toInt() and 0xFF
    }

    fun readBoolean(): Boolean = readByte() != 0

    fun readInt16(): Int {
        require(position + 2 <= data.size) { "Unexpected EOF reading Int16 at $position" }
        val v = ByteBuffer.wrap(data, position, 2).order(ByteOrder.LITTLE_ENDIAN).short.toInt()
        position += 2
        return v
    }

    fun readInt32(): Int {
        require(position + 4 <= data.size) { "Unexpected EOF reading Int32 at $position" }
        val v = ByteBuffer.wrap(data, position, 4).order(ByteOrder.LITTLE_ENDIAN).int
        position += 4
        return v
    }

    fun readSingle(): Float = java.lang.Float.intBitsToFloat(readInt32())

    fun readChar(): Char {
        val b0 = readByte()
        if ((b0 and 0x80) == 0) return b0.toChar()
        if ((b0 and 0xE0) == 0xC0) {
            val b1 = readByte()
            return (((b0 and 0x1F) shl 6) or (b1 and 0x3F)).toChar()
        }
        val b1 = readByte()
        val b2 = readByte()
        return (((b0 and 0x0F) shl 12) or ((b1 and 0x3F) shl 6) or (b2 and 0x3F)).toChar()
    }

    fun readBytes(count: Int): ByteArray {
        require(count >= 0 && position + count <= data.size) { "Unexpected EOF reading $count bytes at $position" }
        val out = data.copyOfRange(position, position + count)
        position += count
        return out
    }

    fun read7BitEncodedInt(): Int {
        var result = 0
        var shift = 0
        while (true) {
            val b = readByte()
            result = result or ((b and 0x7F) shl shift)
            if ((b and 0x80) == 0) return result
            shift += 7
            require(shift <= 35) { "Corrupt 7-bit encoded integer in XNB stream" }
        }
    }

    fun readString(): String {
        val len = read7BitEncodedInt()
        if (len == 0) return ""
        return String(readBytes(len), StandardCharsets.UTF_8)
    }

    fun readRectangle(): XnaRectangle = XnaRectangle(readInt32(), readInt32(), readInt32(), readInt32())

    fun readVector3(): XnaVector3 = XnaVector3(readSingle(), readSingle(), readSingle())
}

/**
 * Genuine XNA Framework 4.0 `.xnb` binary parser and built-in content readers
 * (`Texture2DReader`, `SpriteFontReader`, `SoundEffectReader`, `SongReader`).
 */
object XnbReader {
    fun readAsset(
        bytes: ByteArray,
        assetName: String,
        graphicsDevice: GraphicsDevice,
        audioSink: XnaAudioOutputSink? = null,
    ): Any {
        require(bytes.size >= 10) { "XNB file '$assetName' is too short (${bytes.size} bytes)" }
        require(
            bytes[0].toInt() == 'X'.code &&
                bytes[1].toInt() == 'N'.code &&
                bytes[2].toInt() == 'B'.code,
        ) { "Invalid XNB magic in '$assetName'" }

        val platform = bytes[3].toInt().toChar()
        val version = bytes[4].toInt() and 0xFF
        val flags = bytes[5].toInt() and 0xFF
        val isHiDef = (flags and 0x01) != 0
        val isCompressed = (flags and 0x80) != 0
        if (isCompressed) {
            throw UnsupportedOperationException(
                "XNB '$assetName' uses LZX compression (flags=0x${flags.toString(16)}); LZX decompression is not yet implemented",
            )
        }

        val reader = XnbBinaryReader(bytes, startOffset = 6)
        val fileSize = reader.readInt32()
        val readerCount = reader.read7BitEncodedInt()
        val typeReaders = ArrayList<XnbTypeReaderDecl>(readerCount)
        for (i in 0 until readerCount) {
            val typeName = reader.readString()
            val typeVer = reader.readInt32()
            typeReaders += XnbTypeReaderDecl(typeName, typeVer)
        }
        val sharedCount = reader.read7BitEncodedInt()
        val header = XnbHeader(platform, version, isHiDef, isCompressed, fileSize, typeReaders, sharedCount)

        return readObject(reader, header, assetName, graphicsDevice, audioSink)
            ?: throw IllegalStateException("XNB '$assetName' primary asset was null")
    }

    private fun readObject(
        reader: XnbBinaryReader,
        header: XnbHeader,
        assetName: String,
        graphicsDevice: GraphicsDevice,
        audioSink: XnaAudioOutputSink?,
    ): Any? {
        val typeReaderIdx = reader.read7BitEncodedInt()
        if (typeReaderIdx == 0) return null
        val decl = header.typeReaders.getOrNull(typeReaderIdx - 1)
            ?: throw IllegalArgumentException("Invalid XNB type reader index $typeReaderIdx in '$assetName'")
        val shortName = decl.readerTypeName.substringBefore(',').trim()

        return when {
            shortName.endsWith("Texture2DReader") -> readTexture2D(reader, graphicsDevice)
            shortName.endsWith("SpriteFontReader") -> readSpriteFont(reader, header, assetName, graphicsDevice, audioSink)
            shortName.endsWith("SoundEffectReader") -> readSoundEffect(reader, assetName, audioSink)
            shortName.endsWith("SongReader") -> readSong(reader, assetName)
            shortName.contains("ListReader") -> readList(reader, shortName)
            else -> throw UnsupportedOperationException("Unsupported XNB ContentTypeReader: ${decl.readerTypeName}")
        }
    }

    private fun readTexture2D(reader: XnbBinaryReader, graphicsDevice: GraphicsDevice): Texture2D {
        val format = SurfaceFormat.fromId(reader.readInt32())
        val width = reader.readInt32()
        val height = reader.readInt32()
        val mipCount = reader.readInt32().coerceAtLeast(1)
        val tex = Texture2D(graphicsDevice, width, height, format, mipCount)
        for (mip in 0 until mipCount) {
            val byteLen = reader.readInt32()
            val mipBytes = reader.readBytes(byteLen)
            if (mip == 0 && format == SurfaceFormat.COLOR && mipBytes.size >= width * height * 4) {
                tex.setDataRgbaBytes(mipBytes)
            }
        }
        return tex
    }

    private fun readSpriteFont(
        reader: XnbBinaryReader,
        header: XnbHeader,
        assetName: String,
        graphicsDevice: GraphicsDevice,
        audioSink: XnaAudioOutputSink?,
    ): SpriteFont {
        val texture = readObject(reader, header, "$assetName:Texture", graphicsDevice, audioSink) as Texture2D
        @Suppress("UNCHECKED_CAST")
        val glyphs = readObject(reader, header, "$assetName:Glyphs", graphicsDevice, audioSink) as List<XnaRectangle>
        @Suppress("UNCHECKED_CAST")
        val cropping = readObject(reader, header, "$assetName:Cropping", graphicsDevice, audioSink) as List<XnaRectangle>
        @Suppress("UNCHECKED_CAST")
        val chars = readObject(reader, header, "$assetName:Chars", graphicsDevice, audioSink) as List<Char>
        val lineSpacing = reader.readInt32()
        val spacing = reader.readSingle()
        @Suppress("UNCHECKED_CAST")
        val kerning = readObject(reader, header, "$assetName:Kerning", graphicsDevice, audioSink) as List<XnaVector3>
        val hasDefault = reader.readBoolean()
        val defaultChar = if (hasDefault) reader.readChar() else null
        return SpriteFont(texture, glyphs, cropping, chars, lineSpacing, spacing, kerning, defaultChar)
    }

    private fun readList(reader: XnbBinaryReader, readerTypeName: String): List<Any> {
        val count = reader.readInt32()
        val out = ArrayList<Any>(count)
        for (i in 0 until count) {
            when {
                readerTypeName.contains("Rectangle") -> out += reader.readRectangle()
                readerTypeName.contains("Char") -> out += reader.readChar()
                readerTypeName.contains("Vector3") -> out += reader.readVector3()
                readerTypeName.contains("Int32") -> out += reader.readInt32()
                else -> throw UnsupportedOperationException("Unsupported XNB List element type in $readerTypeName")
            }
        }
        return out
    }

    private fun readSoundEffect(
        reader: XnbBinaryReader,
        assetName: String,
        audioSink: XnaAudioOutputSink?,
    ): SoundEffect {
        val formatSize = reader.readInt32()
        val fmtBytes = reader.readBytes(formatSize)
        val bb = ByteBuffer.wrap(fmtBytes).order(ByteOrder.LITTLE_ENDIAN)
        val channels = if (fmtBytes.size >= 4) bb.getShort(2).toInt() and 0xFFFF else 1
        val sampleRate = if (fmtBytes.size >= 8) bb.getInt(4) else 44100
        val bitsPerSample = if (fmtBytes.size >= 16) bb.getShort(14).toInt() and 0xFFFF else 16
        val dataSize = reader.readInt32()
        val pcm = reader.readBytes(dataSize)
        // LoopStart, LoopLength, DurationMs
        if (formatSize >= 0) {
            reader.readInt32()
            reader.readInt32()
            reader.readInt32()
        }
        return SoundEffect(
            pcmData = pcm,
            sampleRate = sampleRate,
            channels = channels,
            bitsPerSample = bitsPerSample,
            name = assetName,
            sink = audioSink,
        )
    }

    private fun readSong(reader: XnbBinaryReader, assetName: String): Song {
        val fileName = reader.readString()
        val durationMs = reader.readInt32().toLong()
        return Song(name = assetName, assetPath = fileName, durationMillis = durationMs)
    }
}

/**
 * XNA 4.0 `Microsoft.Xna.Framework.Content.ContentManager` caching parsed XNB
 * assets and managing disposal on `unload()`.
 */
class ContentManager(
    val graphicsDevice: GraphicsDevice,
    var rootDirectory: String = "Content",
    private val audioSink: XnaAudioOutputSink? = null,
    private val assetLoader: (String) -> ByteArray?,
) {
    private val cache = LinkedHashMap<String, Any>()

    @Suppress("UNCHECKED_CAST")
    fun <T : Any> load(assetName: String): T {
        val norm = normalizeAssetPath(assetName)
        cache[norm]?.let { return it as T }
        val bytes = assetLoader(norm)
            ?: assetLoader("$norm.xnb")
            ?: throw IllegalArgumentException("XNA content asset not found: $norm (.xnb)")
        val asset = XnbReader.readAsset(bytes, assetName, graphicsDevice, audioSink)
        cache[norm] = asset
        return asset as T
    }

    fun unload() {
        for (asset in cache.values) {
            when (asset) {
                is Texture2D -> asset.dispose()
                is SpriteFont -> asset.texture.dispose()
                is SoundEffect -> asset.dispose()
            }
        }
        cache.clear()
    }

    fun loadedAssetCount(): Int = cache.size

    private fun normalizeAssetPath(assetName: String): String {
        val clean = assetName.replace('\\', '/').trimStart('/').removeSuffix(".xnb")
        val root = rootDirectory.replace('\\', '/').trim('/')
        return if (root.isEmpty() || clean.startsWith("$root/", ignoreCase = true)) clean else "$root/$clean"
    }
}
