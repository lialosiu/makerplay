package io.github.gdlbo.makerplay.wolfformat

/**
 * WOLF 3.31 archive cipher, adapted from UberWolf's WolfCrypt implementation.
 * See META-INF/NOTICE-UberWolf.txt for its license.
 */
internal class Wolf331Crypto(private val password: ByteArray) {
    private val outerKey = makeStreamKey(true)
    private val innerKey = makeStreamKey(false)
    private val expandedKey: ByteArray
    private val initialCounter: ByteArray

    init {
        require(password.size == 15)
        val key = ByteArray(16)
        initialCounter = ByteArray(16)
        for (i in 0 until 15) {
            key[i] = (u(password[i * 7 % 15]) + i * i).toByte()
            initialCounter[i] = (u(password[i * 11 % 15]) - i * i).toByte()
            key[15] = (u(key[15]) xor (u(password[i]) + i * 3)).toByte()
            initialCounter[15] = (u(initialCounter[15]) xor (u(password[i]) + i * 5)).toByte()
        }
        expandedKey = expandKey(key)
    }

    fun decodeAddresses(header: ByteArray) {
        val rng = Random(u(password[0]) + u(password[7]) * u(password[12]))
        for (i in 0 until 4) {
            for (j in 3 downTo 0) {
                val value = rng.next()
                val offset = 8 + i * 8 + j * 2
                header[offset] = (u(header[offset]) xor value).toByte()
                header[offset + 1] = (u(header[offset + 1]) xor (value ushr 8)).toByte()
            }
        }
    }

    fun outer(data: ByteArray, position: Long) = xorStream(data, position, outerKey)
    fun inner(data: ByteArray, position: Long) = xorStream(data, position, innerKey)

    /** CTR position is relative to the beginning of the first encrypted region. */
    fun aes(data: ByteArray, streamPosition: Long) {
        val counter = initialCounter.copyOf()
        var blocks = streamPosition / 16
        var i = 15
        while (blocks > 0 && i >= 0) {
            val sum = u(counter[i]) + (blocks and 0xff).toInt()
            counter[i] = sum.toByte()
            blocks = (blocks ushr 8) + (sum ushr 8)
            i--
        }
        var offset = 0
        var skip = (streamPosition % 16).toInt()
        while (offset < data.size) {
            val block = encryptBlock(counter)
            val count = minOf(16 - skip, data.size - offset)
            repeat(count) { index ->
                data[offset + index] = (u(data[offset + index]) xor u(block[skip + index])).toByte()
            }
            offset += count
            skip = 0
            for (n in 15 downTo 0) {
                counter[n] = (u(counter[n]) + 1).toByte()
                if (counter[n].toInt() != 0) break
            }
        }
    }

    private fun makeStreamKey(outer: Boolean): ByteArray {
        var s3 = 0
        val length = u(password[if (outer) 8 else 11]) / if (outer) 4 else 3
        val rotate = if (outer) 2 else 3
        repeat(length) { i ->
            val v = s3 xor u(password[i % 15])
            s3 = (i xor ((v ushr rotate) or (v shl (8 - rotate)))) and 0xff
        }
        val rng = Random(u(password[2]) * u(password[5]) + u(password[12]) + s3)
        val factors = IntArray(3)
        factors[s3 % 3] = rng.next() % 256
        val key = ByteArray(768)
        repeat(256) { i ->
            val r = rng.next()
            key[i] = (factors[0] xor rng.next()).toByte()
            key[i + 256] = (factors[1] xor (r ushr 8)).toByte()
            key[i + 512] = (factors[2] xor r).toByte()
        }
        if (outer) {
            val salt = ByteArray(128) { i -> (i / KEY_331.size + u(KEY_331[i % KEY_331.size])).toByte() }
            repeat(3) { group ->
                var t = s3
                repeat(256) { j ->
                    val a = u(salt[j and 127])
                    val b = u(salt[(j + group) and 127])
                    val old = u(key[group * 256 + j])
                    val x = a xor old
                    val round = (b or (a shl 8)) % 7
                    var value = when (round) {
                        1 -> if (b % 11 == 0) old else x
                        2 -> if (a % 29 == 0) x.inv() else x
                        3 -> if ((round + j) % 37 == 0) b xor x else x
                        4 -> if ((a + b) % 97 == 0) a + x else x
                        5 -> if ((j * round) % 123 == 0) x xor t else x
                        6 -> if (a == 255 && b == 0) 0 else x
                        else -> x
                    }
                    if ((j + group) % (a % 5 + 1) == 0) {
                        value = value xor t
                    } else if (round == 6 && a == 255 && b == 0) {
                        value = x.inv()
                    }
                    key[group * 256 + j] = value.toByte()
                    t += group
                }
            }
        }
        return key
    }

    private fun xorStream(data: ByteArray, position: Long, key: ByteArray) {
        for (i in data.indices) {
            val p = position + i
            data[i] = (u(data[i]) xor u(key[(p and 255).toInt()]) xor
                u(key[256 + ((p ushr 8) and 255).toInt()]) xor
                u(key[512 + ((p ushr 16) and 255).toInt()])).toByte()
        }
    }

    private fun expandKey(key: ByteArray): ByteArray {
        val result = ByteArray(176)
        key.copyInto(result)
        var rcon = 1
        for (word in 4 until 44) {
            val t = IntArray(4) { u(result[(word - 1) * 4 + it]) }
            if (word % 4 == 0) {
                val first = t[0]
                t[0] = SBOX[t[1]] xor rcon
                t[1] = SBOX[t[2]] ushr 4
                t[2] = SBOX[t[3]].inv() and 255
                val s = SBOX[first]
                t[3] = ((s ushr 7) or (s shl 1)) and 255
                rcon = xtime(rcon)
            }
            repeat(4) { result[word * 4 + it] = (u(result[(word - 4) * 4 + it]) xor t[it]).toByte() }
        }
        return result
    }

    private fun encryptBlock(counter: ByteArray): ByteArray {
        val state = IntArray(16) { u(counter[it]) }
        fun addKey(round: Int) {
            repeat(16) { state[it] = state[it] xor u(expandedKey[round * 16 + it]) }
        }
        addKey(0)
        for (round in 1..10) {
            repeat(16) { state[it] = SBOX[state[it]] }
            val before = state.copyOf()
            for (row in 0..3) for (col in 0..3) state[col * 4 + row] = before[((col + row) % 4) * 4 + row]
            if (round != 10) {
                for (col in 0..3) {
                    val o = col * 4
                    val a = state[o]
                    val b = state[o + 1]
                    val c = state[o + 2]
                    val d = state[o + 3]
                    val sum = a xor b xor c xor d
                    state[o] = a xor sum xor xtime(a xor b)
                    state[o + 1] = b xor sum xor xtime(b xor c)
                    state[o + 2] = c xor sum xor xtime(c xor d)
                    state[o + 3] = d xor sum xor xtime(d xor a)
                }
            }
            addKey(round)
        }
        return ByteArray(16) { state[it].toByte() }
    }

    private class Random(private var seed: Int) {
        fun next(): Int {
            seed = seed * 214013 + 2531011
            return (seed ushr 16) and 0x7fff
        }
    }

    companion object {
        private fun u(value: Byte) = value.toInt() and 255
        private fun xtime(value: Int) = ((value shl 1) xor if (value and 128 != 0) 0x11b else 0) and 255

        private val SBOX = IntArray(256) { n ->
            fun multiply(a0: Int, b0: Int): Int {
                var a = a0
                var b = b0
                var result = 0
                repeat(8) {
                    if (b and 1 != 0) result = result xor a
                    a = xtime(a)
                    b = b ushr 1
                }
                return result
            }
            var inverse = if (n == 0) 0 else 1
            if (n != 0) repeat(254) { inverse = multiply(inverse, n) }
            var x = inverse
            var result = inverse xor 0x63
            repeat(4) {
                x = ((x shl 1) or (x ushr 7)) and 255
                result = result xor x
            }
            result
        }
        private val KEY_331 = byteArrayOf(
            0xca.toByte(), 0x08, 0x4c, 0x5d, 0x17, 0x0d, 0xda.toByte(), 0xa1.toByte(),
            0xd7.toByte(), 0x27, 0xc8.toByte(), 0x41, 0x54, 0x38, 0x82.toByte(), 0x32,
            0x54, 0xb7.toByte(), 0xf9.toByte(), 0x46, 0x8e.toByte(), 0x13, 0x6b, 0xca.toByte(),
            0xd0.toByte(), 0x5c, 0x95.toByte(), 0x95.toByte(), 0xe2.toByte(), 0xdc.toByte(),
            0x03, 0x53, 0x60, 0x9b.toByte(), 0x4a, 0x38, 0x17, 0xf3.toByte(), 0x69, 0x59,
            0xa4.toByte(), 0xc7.toByte(), 0x9a.toByte(), 0x43, 0x63, 0xe6.toByte(), 0x54,
            0xaf.toByte(), 0xdb.toByte(), 0xbb.toByte(), 0x43, 0x58,
        )
    }
}
