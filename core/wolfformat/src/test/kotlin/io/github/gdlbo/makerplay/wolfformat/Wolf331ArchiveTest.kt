package io.github.gdlbo.makerplay.wolfformat

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class Wolf331ArchiveTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun readsEncryptedArchiveIndexAndEntry() {
        val content = ByteArray(1500) { (it * 17).toByte() }
        val archive = temporaryFolder.newFile("Data.wolf")
        archive.writeBytes(makeArchive(content))

        val reader = WolfArchiveReader(archive)
        val entry = reader.entries().single()
        assertEquals("Game.dat", entry.path)
        assertEquals(content.size.toLong(), entry.size)
        assertArrayEquals(content, reader.extract(entry))
    }

    @Test
    fun rejectsCyclicDirectories() {
        val archive = temporaryFolder.newFile("Data.wolf")
        archive.writeBytes(makeArchive(ByteArray(1500), directoryCycle = true))
        assertThrows(WolfFormatException::class.java) { WolfArchiveReader(archive).entries() }
    }

    @Test
    fun decodesLzBackReferencesAndRejectsBadOffsets() {
        val encoded = byteArrayOf(9, 0, 0, 0, 15, 0, 0, 0, 0xfe.toByte(), 'a'.code.toByte(), 0xfe.toByte(), 0x20, 0)
        encoded[4] = encoded.size.toByte()
        assertEquals("aaaaaaaaa", String(WolfDxCompression.lz(encoded, 9)))
        encoded[12] = 9
        assertThrows(WolfFormatException::class.java) { WolfDxCompression.lz(encoded, 9) }
    }

    @Test
    fun decodesReferenceHuffmanStream() {
        val hex = "169153000000000000000000000000000000000000000000000000c4aeef1f6d8f80000000000000" +
            "000000000000000000000a63eb63e000000000000000000a63eb63e0000000000000000000000000" +
            "0000000003912bb6bb5bc7d02d8fab1f752bb0298fad8f800298f80b63e000c7ce35f38a63ea63eb" +
            "c7c0298fad8f80000000000000000000000000000000000000000000000000000000000000000000" +
            "00000000000000000000000000000000000000000000000000000000000000000000000000000000" +
            "000000000000000000000000000000000000000000000000000000f0df91e81ee6ec1b814d6ef692" +
            "dbe4662fb911"
        val encoded = ByteArray(hex.length / 2) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
        assertEquals("Huffman fixture: abracadabra abracadabra!", String(WolfDxCompression.huffman(encoded, 100)))
        assertThrows(WolfFormatException::class.java) { WolfDxCompression.huffman(encoded, 10) }
    }

    private fun makeArchive(content: ByteArray, directoryCycle: Boolean = false): ByteArray {
        val password = ByteArray(15) { (it * 13 + 7).toByte() }
        val crypto = Wolf331Crypto(password)
        val names = byteArrayOf(
            3, 0, 0, 0,
            'G'.code.toByte(), 'A'.code.toByte(), 'M'.code.toByte(), 'E'.code.toByte(),
            '.'.code.toByte(), 'D'.code.toByte(), 'A'.code.toByte(), 'T'.code.toByte(), 0, 0, 0, 0,
            'G'.code.toByte(), 'a'.code.toByte(), 'm'.code.toByte(), 'e'.code.toByte(),
            '.'.code.toByte(), 'd'.code.toByte(), 'a'.code.toByte(), 't'.code.toByte(), 0, 0, 0, 0,
        )
        val fileTable = names.size
        val directory = fileTable + 72
        val table = ByteArray(directory + 32)
        names.copyInto(table)
        put64(table, fileTable, 0)
        put64(table, fileTable + 8, if (directoryCycle) 16 else 0)
        put64(table, fileTable + 40, 0)
        put64(table, fileTable + 48, content.size.toLong())
        put64(table, fileTable + 56, -1)
        put64(table, fileTable + 64, -1)
        put64(table, directory, -1)
        put64(table, directory + 8, -1)
        put64(table, directory + 16, 1)
        put64(table, directory + 24, 0)

        val data = content.copyOf().also { crypto.inner(it, content.size.toLong()) }
        val index = table.copyOf().also { crypto.inner(it, 0) }
        val first = data.copyOfRange(0, 1024).also { crypto.aes(it, 0) }
        first.copyInto(data)
        crypto.aes(index, 1024)
        val all = ByteArray(64 + data.size + index.size)
        data.copyInto(all, 64)
        index.copyInto(all, 64 + data.size)
        val outer = all.copyOfRange(64, all.size - 64).also { crypto.outer(it, 64) }
        outer.copyInto(all, 64)

        all[0] = 'D'.code.toByte()
        all[1] = 'X'.code.toByte()
        all[2] = 8
        put32(all, 4, table.size)
        put64(all, 8, 64)
        put64(all, 16, 64L + data.size)
        put64(all, 24, fileTable.toLong())
        put64(all, 32, directory.toLong())
        put32(all, 40, 65001)
        put32(all, 44, (331 shl 16) or 2)
        all[48] = 0xff.toByte()
        password.copyInto(all, 49)
        crypto.decodeAddresses(all)
        return all
    }

    private fun put32(data: ByteArray, offset: Int, value: Int) {
        repeat(4) { data[offset + it] = (value ushr (8 * it)).toByte() }
    }
    private fun put64(data: ByteArray, offset: Int, value: Long) {
        repeat(8) { data[offset + it] = (value ushr (8 * it)).toByte() }
    }
}
