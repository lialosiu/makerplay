package io.github.gdlbo.makerplay.wolfformat

/** Bounded decoders for the Huffman and LZ streams in DX archives. */
internal object WolfDxCompression {
    fun huffman(input: ByteArray, maxOutput: Int): ByteArray {
        val bits = Bits(input)
        val size = bits.read(bits.read(6).toInt() + 1)
        val compressedSize = bits.read(bits.read(6).toInt() + 1)
        if (size < 0 || size > maxOutput || compressedSize < 0 || compressedSize > input.size) {
            throw WolfFormatException("Invalid WOLF Huffman stream size")
        }
        val weights = LongArray(511)
        repeat(256) { i ->
            val n = (bits.read(3).toInt() + 1) * 2
            val negative = bits.read(1) != 0L
            val delta = bits.read(n).toInt()
            val weight = if (i == 0) delta else weights[i - 1].toInt() + if (negative) -delta else delta
            weights[i] = (weight and 0xffff).toLong()
        }
        val offset = bits.bytePosition()
        if (compressedSize > input.size - offset) throw WolfFormatException("Truncated WOLF Huffman stream")
        val parent = IntArray(511) { -1 }
        val left = IntArray(511)
        val right = IntArray(511)
        for (next in 256 until 511) {
            var first = -1
            var second = -1
            for (i in 0 until next) {
                if (parent[i] != -1) continue
                if (first < 0 || weights[i] < weights[first]) {
                    second = first
                    first = i
                } else if (second < 0 || weights[i] < weights[second]) {
                    second = i
                }
            }
            left[next] = first
            right[next] = second
            weights[next] = weights[first] + weights[second]
            parent[first] = next
            parent[second] = next
        }
        var bit = 0L
        val result = ByteArray(size.toInt())
        repeat(result.size) { i ->
            var node = 510
            while (node >= 256) {
                if (bit >= compressedSize * 8) throw WolfFormatException("Truncated WOLF Huffman data")
                val value = (input[offset + (bit / 8).toInt()].toInt() ushr (bit % 8).toInt()) and 1
                bit++
                node = if (value == 0) left[node] else right[node]
            }
            result[i] = node.toByte()
        }
        return result
    }

    fun lz(input: ByteArray, maxOutput: Int): ByteArray {
        if (input.size < 9) throw WolfFormatException("Truncated WOLF LZ header")
        fun u32(offset: Int): Long {
            var value = 0L
            for (i in 3 downTo 0) value = (value shl 8) or (input[offset + i].toLong() and 255)
            return value
        }
        val size = u32(0)
        val encoded = u32(4)
        if (size > maxOutput || encoded < 9 || encoded > input.size) {
            throw WolfFormatException("Invalid WOLF LZ stream size")
        }
        val result = ByteArray(size.toInt())
        val marker = input[8].toInt() and 255
        var source = 9
        var target = 0
        fun next(): Int {
            if (source >= encoded) throw WolfFormatException("Truncated WOLF LZ stream")
            return input[source++].toInt() and 255
        }
        fun put(value: Int) {
            if (target >= result.size) throw WolfFormatException("WOLF LZ output exceeds expected size")
            result[target++] = value.toByte()
        }
        while (source < encoded) {
            val byte = next()
            if (byte != marker) {
                put(byte)
                continue
            }
            var code = next()
            if (code == marker) {
                put(marker)
                continue
            }
            if (code > marker) code--
            var length = code ushr 3
            if (code and 4 != 0) length = length or (next() shl 5)
            length += 4
            val width = (code and 3) + 1
            if (width > 3) throw WolfFormatException("Invalid WOLF LZ distance")
            var distance = 0
            repeat(width) { distance = distance or (next() shl (it * 8)) }
            distance++
            if (distance > target || length > result.size - target) {
                throw WolfFormatException("Invalid WOLF LZ back reference at $source (distance $distance, length $length, output $target)")
            }
            repeat(length) { put(result[target - distance].toInt() and 255) }
        }
        if (target != result.size) throw WolfFormatException("Incomplete WOLF LZ output")
        return result
    }

    private class Bits(private val data: ByteArray) {
        private var position = 0L
        fun read(count: Int): Long {
            if (count !in 1..64 || position + count > data.size.toLong() * 8) {
                throw WolfFormatException("Truncated WOLF Huffman header")
            }
            var result = 0L
            repeat(count) {
                val byte = data[(position / 8).toInt()].toInt() and 255
                result = (result shl 1) or ((byte ushr (7 - (position % 8).toInt())) and 1).toLong()
                position++
            }
            return result
        }
        fun bytePosition(): Int = ((position + 7) / 8).toInt()
    }
}
