package io.github.gdlbo.makerplay.wolfformat

import java.io.File
import java.io.RandomAccessFile
import java.nio.charset.Charset

internal class Wolf331Archive(
    private val file: File,
    header: ByteArray,
    private val limits: WolfArchiveReader.Limits,
) {
    private val crypto = Wolf331Crypto(header.copyOfRange(49, 64))
    private val dataStart: Long
    private val tableStart: Long
    private val huffmanKb: Int
    private val useInnerKey: Boolean
    private val entriesByPath: Map<String, Item>

    private data class Item(
        val entry: WolfArchiveReader.Entry,
        val compressedSize: Long,
        val huffmanSize: Long,
    )

    init {
        crypto.decodeAddresses(header)
        val headSize = u32(header, 4)
        dataStart = i64(header, 8)
        tableStart = i64(header, 16)
        val fileTable = i64(header, 24)
        val dirTable = i64(header, 32)
        val charset = when (u32(header, 40)) {
            932L -> Charset.forName("windows-31j")
            65001L -> Charsets.UTF_8
            else -> throw WolfFormatException("Unsupported WOLF archive filename encoding")
        }
        huffmanKb = header[48].toInt() and 255
        val flags = u32(header, 44).toInt() and 0xffff
        if (flags and 0xfffc != 0) throw WolfFormatException("Unsupported WOLF archive flags")
        useInnerKey = flags and 1 == 0
        if (headSize !in 32..MAX_TABLE_BYTES.toLong() || dataStart < 64 ||
            tableStart < dataStart || tableStart > file.length() ||
            fileTable < 0 || dirTable < 0 || fileTable > headSize || dirTable > headSize - 32 ||
            file.length() - tableStart > MAX_TABLE_BYTES
        ) throw WolfFormatException("Invalid WOLF archive table offsets")

        val encoded = read(tableStart, (file.length() - tableStart).toInt())
        if (useInnerKey) crypto.inner(encoded, 0)
        val table = if (flags and 2 != 0) {
            if (encoded.size < headSize) throw WolfFormatException("Truncated WOLF archive table")
            encoded.copyOf(headSize.toInt())
        } else {
            val lz = WolfDxCompression.huffman(encoded, MAX_TABLE_BYTES)
            WolfDxCompression.lz(lz, headSize.toInt()).also {
                if (it.size != headSize.toInt()) throw WolfFormatException("Invalid WOLF archive table size")
            }
        }
        val result = linkedMapOf<String, Item>()
        val visited = mutableSetOf<Long>()
        fun directory(offset: Long, prefix: String, depth: Int) {
            if (depth > 64 || !visited.add(offset)) throw WolfFormatException("Invalid WOLF archive directory tree")
            val dir = checkedOffset(dirTable, offset, 32, table.size)
            val count = i64(table, dir + 16)
            val first = i64(table, dir + 24)
            if (count < 0 || count > limits.maxEntries || result.size.toLong() + count > limits.maxEntries) {
                throw WolfFormatException("WOLF archive has too many entries")
            }
            for (i in 0 until count.toInt()) {
                val record = checkedOffset(fileTable, first + i.toLong() * 72, 72, table.size)
                val nameOffset = checkedOffset(0, i64(table, record), 4, table.size)
                val quarters = u16(table, nameOffset)
                if (quarters !in 1..256) throw WolfFormatException("Invalid WOLF archive filename")
                val nameStart = nameOffset + 4 + quarters * 4
                if (nameStart >= table.size) throw WolfFormatException("Truncated WOLF archive filename")
                var end = nameStart
                while (end < table.size && table[end].toInt() != 0 && end - nameStart <= 4096) end++
                if (end == table.size || end - nameStart > 4096) throw WolfFormatException("Invalid WOLF archive filename")
                val name = String(table, nameStart, end - nameStart, charset)
                if (name.isBlank() || name == "." || name == ".." || '/' in name || '\\' in name) {
                    throw WolfFormatException("Unsafe WOLF archive filename")
                }
                val attributes = i64(table, record + 8)
                val address = i64(table, record + 40)
                val size = i64(table, record + 48)
                val compressed = i64(table, record + 56)
                val huffman = i64(table, record + 64)
                val path = prefix + name
                if (attributes and 0x10 != 0L) {
                    directory(address, "$path/", depth + 1)
                } else {
                    if (address < 0 || size < 0 || (compressed < 0 && compressed != -1L) ||
                        (huffman < 0 && huffman != -1L) || address > tableStart - dataStart
                    ) throw WolfFormatException("Invalid WOLF archive entry")
                    val entry = WolfArchiveReader.Entry(
                        path, dataStart + address, size, compressed != -1L || huffman != -1L, byteArrayOf(),
                    )
                    if (result.put(path, Item(entry, compressed, huffman)) != null) {
                        throw WolfFormatException("Duplicate WOLF archive entry")
                    }
                }
            }
        }
        directory(0, "", 0)
        entriesByPath = result
    }

    fun entries(): List<WolfArchiveReader.Entry> = entriesByPath.values.map { it.entry }

    fun extract(entry: WolfArchiveReader.Entry): ByteArray {
        val item = entriesByPath[entry.path]
            ?: throw WolfFormatException("Unknown WOLF archive entry")
        val originalSize = item.entry.size
        val lzSize = if (item.compressedSize == -1L) originalSize else item.compressedSize
        val huffSize = item.huffmanSize
        val max = minOf(limits.maxEntryBytes, Int.MAX_VALUE.toLong())
        if (originalSize > max || lzSize > max || huffSize > max) {
            throw WolfFormatException("WOLF archive entry exceeds size limit")
        }
        val edge = huffmanKb.toLong() * 1024
        val partial = huffSize != -1L && huffmanKb != 255 && lzSize > edge * 2
        val storedSize = if (huffSize == -1L) lzSize else huffSize + if (partial) lzSize - edge * 2 else 0
        if (storedSize > max || item.entry.offset > tableStart - storedSize) {
            throw WolfFormatException("Invalid WOLF archive entry bounds")
        }
        val stored = read(item.entry.offset, storedSize.toInt())
        if (useInnerKey) crypto.inner(stored, originalSize)
        val decoded = if (huffSize == -1L) {
            stored
        } else {
            val expected = if (partial) edge * 2 else lzSize
            val decodedHuffman = WolfDxCompression.huffman(stored.copyOf(huffSize.toInt()), expected.toInt())
            if (decodedHuffman.size.toLong() != expected) throw WolfFormatException("Invalid WOLF Huffman output size")
            if (partial) {
                val output = ByteArray(lzSize.toInt())
                decodedHuffman.copyInto(output, 0, 0, edge.toInt())
                stored.copyInto(output, edge.toInt(), huffSize.toInt())
                decodedHuffman.copyInto(output, (lzSize - edge).toInt(), edge.toInt())
                output
            } else decodedHuffman
        }
        val result = if (item.compressedSize == -1L) decoded else WolfDxCompression.lz(decoded, originalSize.toInt())
        if (result.size.toLong() != originalSize) throw WolfFormatException("Invalid WOLF archive entry size")
        return result
    }

    private fun read(offset: Long, size: Int): ByteArray {
        if (offset < 64 || size < 0 || offset > file.length() - size) {
            throw WolfFormatException("Read past end of WOLF archive")
        }
        val data = ByteArray(size)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(offset)
            raf.readFully(data)
        }
        val outerEnd = minOf(offset + size, file.length() - 64)
        if (outerEnd > offset) {
            val part = data.copyOfRange(0, (outerEnd - offset).toInt())
            crypto.outer(part, offset)
            part.copyInto(data)
        }
        fun applyAes(start: Long, end: Long, streamStart: Long) {
            val from = maxOf(offset, start)
            val to = minOf(offset + size, end)
            if (from >= to) return
            val part = data.copyOfRange((from - offset).toInt(), (to - offset).toInt())
            crypto.aes(part, streamStart + from - start)
            part.copyInto(data, (from - offset).toInt())
        }
        applyAes(64, 1088, 0)
        applyAes(tableStart, file.length(), 1024)
        return data
    }

    private fun checkedOffset(base: Long, offset: Long, length: Int, limit: Int): Int {
        if (base < 0 || offset < 0 || base > limit - length || offset > limit - length - base) {
            throw WolfFormatException("Invalid WOLF archive table address")
        }
        return (base + offset).toInt()
    }

    companion object {
        private const val MAX_TABLE_BYTES = 64 * 1024 * 1024
        private fun u16(data: ByteArray, offset: Int) =
            (data[offset].toInt() and 255) or ((data[offset + 1].toInt() and 255) shl 8)
        private fun u32(data: ByteArray, offset: Int): Long {
            var value = 0L
            for (i in 3 downTo 0) value = (value shl 8) or (data[offset + i].toLong() and 255)
            return value
        }
        private fun i64(data: ByteArray, offset: Int): Long {
            var value = 0L
            for (i in 7 downTo 0) value = (value shl 8) or (data[offset + i].toLong() and 255)
            return value
        }
    }
}
