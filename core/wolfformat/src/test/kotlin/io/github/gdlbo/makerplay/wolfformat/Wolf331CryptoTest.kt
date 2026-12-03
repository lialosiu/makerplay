package io.github.gdlbo.makerplay.wolfformat

import org.junit.Assert.assertEquals
import org.junit.Test

class Wolf331CryptoTest {
    @Test
    fun matchesUberWolfCipherVectors() {
        val password = bytes("6d3dd7db86d0c5577afa750192af97")
        val crypto = Wolf331Crypto(password)
        val outer = ByteArray(32).also { crypto.outer(it, 64) }
        val inner = ByteArray(32).also { crypto.inner(it, 0) }
        val aes = ByteArray(32).also { crypto.aes(it, 0) }
        assertEquals("3de546673c35ab3442fd91d5912cbb4c66792de05d0c88feee9472f9c3814135", hex(outer))
        assertEquals("cf0b54587b3f4d9ccd3f0f380c9dd1f25970bf81a94b026bd76434d88f550dcc", hex(inner))
        assertEquals("ce51bf1b31d7b54e82315a749fefca7d1e2f9303364acbaa088cdd4d0556704d", hex(aes))
        val slice = ByteArray(19).also { crypto.aes(it, 7) }
        assertEquals(hex(aes.copyOfRange(7, 26)), hex(slice))
    }

    private fun bytes(hex: String) = ByteArray(hex.length / 2) {
        hex.substring(it * 2, it * 2 + 2).toInt(16).toByte()
    }
    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it.toInt() and 255) }
}
