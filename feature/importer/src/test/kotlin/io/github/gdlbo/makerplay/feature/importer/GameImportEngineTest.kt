package io.github.gdlbo.makerplay.feature.importer

import io.github.gdlbo.makerplay.fixtures.RpgMakerFixtureGenerator
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.FileOutputStream
import java.nio.file.Files
import java.util.Properties
import java.util.concurrent.CancellationException
import kotlinx.coroutines.runBlocking
import io.github.gdlbo.makerplay.vfs.GameFileIndex
import io.github.gdlbo.makerplay.wolfformat.WolfArchiveReader
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class GameImportEngineTest {
    private lateinit var root: java.io.File
    private lateinit var store: PrivateGameStore

    @Before
    fun setUp() {
        root = Files.createTempDirectory("makerplay-import-test").toFile()
        store = PrivateGameStore(root)
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun importsAndReopensMZWithoutChangingSource() = runBlocking {
        val sourceFiles = RpgMakerFixtureGenerator.mz() +
            ("icon/icon.png" to "artwork".toByteArray())
        val originalFiles = sourceFiles.mapValues { (_, bytes) -> bytes.copyOf() }

        val result = GameImportEngine(now = { 1234L }).import(
            source = sourceFiles.asImportSource(),
            store = store,
            importId = "mz-fixture",
        )

        originalFiles.forEach { (path, bytes) -> assertArrayEquals(bytes, sourceFiles.getValue(path)) }
        assertTrue(java.io.File(root, "mz-fixture/index.html").isFile)
        assertTrue(java.io.File(root, "mz-fixture/${GameFileIndex.INDEX_FILE}").isFile)
        assertEquals("icon/icon.png", result.game.artworkRelativePath)
        assertEquals(result.game, PrivateGameStore(root).listGames().single())
        assertEquals(java.io.File(root, result.game.id).canonicalFile, store.findInstalledGame(result.game.id))
        assertNull(store.findInstalledGame("../outside"))
    }

    @Test
    fun stripsDesktopWwwPrefixWhenImportingMV() = runBlocking {
        val sourceFiles = RpgMakerFixtureGenerator.mvInWww()
        val originalFiles = sourceFiles.mapValues { (_, bytes) -> bytes.copyOf() }
        val result = GameImportEngine().import(
            source = sourceFiles.asImportSource(),
            store = store,
            importId = "mv-fixture",
        )

        originalFiles.forEach { (path, bytes) -> assertArrayEquals(bytes, sourceFiles.getValue(path)) }
        assertTrue(java.io.File(root, "mv-fixture/index.html").isFile)
        assertFalse(java.io.File(root, "mv-fixture/www").exists())
        assertFalse(java.io.File(root, "mv-fixture/Game.rpgproject").exists())
        assertEquals(result.game, PrivateGameStore(root).listGames().single())
    }

    @Test
    fun reportsScanningBeforeCopyingAndThenPublishesTotal() = runBlocking {
        val sourceFiles = RpgMakerFixtureGenerator.mz()
        val progress = mutableListOf<ImportProgress>()

        GameImportEngine().import(
            source = sourceFiles.asImportSource(),
            store = store,
            importId = "progress-fixture",
            onProgress = progress::add,
        )

        assertEquals(ImportPhase.SCANNING, progress.first().phase)
        assertEquals(0L, progress.first().copiedFiles)
        val copyingStarted = progress.first { it.phase == ImportPhase.COPYING }
        assertEquals(0L, copyingStarted.copiedFiles)
        assertEquals(sourceFiles.size.toLong(), copyingStarted.totalFiles)
        val copyingFinished = progress.last { it.phase == ImportPhase.COPYING }
        assertEquals(sourceFiles.values.sumOf { it.size.toLong() }, copyingFinished.copiedBytes)
        assertEquals(copyingFinished.totalBytes, copyingFinished.copiedBytes)
        assertEquals(1f, copyingFinished.copyFraction!!, 0f)
        assertEquals(ImportPhase.FINALIZING, progress.last().phase)
    }

    @Test
    fun usesFileProgressWhenAnySourceSizeIsUnknown() = runBlocking {
        val sourceFiles = RpgMakerFixtureGenerator.mz()
        val entries = sourceFiles.asImportSource().entries().toMutableList()
        entries[0] = entries[0].copy(size = 0L)
        val progress = mutableListOf<ImportProgress>()

        GameImportEngine().import(
            source = ImportSource { entries },
            store = store,
            importId = "unknown-size-fixture",
            onProgress = progress::add,
        )

        val copying = progress.filter { it.phase == ImportPhase.COPYING }
        assertTrue(copying.all { it.totalBytes == 0L })
        assertEquals(0f, copying.first().copyFraction!!, 0f)
        assertEquals(1f, copying.last().copyFraction!!, 0f)
    }

    @Test
    fun reportsByteProgressWhileCopyingALargeFile() = runBlocking {
        val sourceFiles = RpgMakerFixtureGenerator.mz()
        val payload = ByteArray(128 * 1024) { 1 }
        val entries = sourceFiles.asImportSource().entries() + ImportEntry(
            relativePath = "large.dat",
            size = payload.size.toLong(),
            open = {
                object : ByteArrayInputStream(payload) {
                    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
                        Thread.sleep(200)
                        return super.read(buffer, offset, length)
                    }
                }
            },
        )
        val progress = mutableListOf<ImportProgress>()

        GameImportEngine().import(
            source = ImportSource { entries },
            store = store,
            importId = "large-progress-fixture",
            onProgress = progress::add,
        )

        assertTrue(progress.any {
            it.phase == ImportPhase.COPYING &&
                it.copiedFiles == sourceFiles.size.toLong() &&
                it.copiedBytes > sourceFiles.values.sumOf { bytes -> bytes.size.toLong() } &&
                it.copiedBytes < it.totalBytes
        })
    }

    @Test
    fun copyFractionUsesBytesAndIsIndeterminateOutsideCopying() {
        val progress = ImportProgress(ImportPhase.COPYING, 25L, 100L, 1L, 2L)
        assertEquals(0.25f, progress.copyFraction!!, 0f)
        assertEquals(1f, progress.copy(copiedBytes = 150L).copyFraction!!, 0f)
        assertEquals(0.5f, progress.copy(totalBytes = 0L).copyFraction!!, 0f)
        assertNull(progress.copy(totalBytes = 0L, totalFiles = 0L).copyFraction)
        assertEquals(0.25f, progress.copy(phase = ImportPhase.DECRYPTING).copyFraction!!, 0f)
        assertEquals(0.5f, progress.copy(phase = ImportPhase.DECRYPTING, totalBytes = 0L).copyFraction!!, 0f)
        assertNull(progress.copy(phase = ImportPhase.DECRYPTING, totalBytes = 0L, totalFiles = 0L).copyFraction)
        assertNull(progress.copy(phase = ImportPhase.FINALIZING).copyFraction)
    }

    @Test
    fun deletesInstalledGameDirectory() = runBlocking {
        val result = GameImportEngine().import(
            source = RpgMakerFixtureGenerator.mz().asImportSource(),
            store = store,
            importId = "delete-fixture",
        )

        assertTrue(store.deleteGame(result.game.id))
        assertFalse(java.io.File(root, result.game.id).exists())
        assertTrue(store.listGames().isEmpty())
        assertFalse(store.deleteGame(result.game.id))
    }

    @Test
    fun linksGameWithoutCopyingOrDeletingSource() = runBlocking {
        val sourceRoot = Files.createTempDirectory("makerplay-direct-source").toFile()
        try {
            val sourceFiles = RpgMakerFixtureGenerator.mvInWww() +
                ("www/gamepad.json" to "game-owned-config".encodeToByteArray())
            sourceFiles.forEach { (path, bytes) ->
                java.io.File(sourceRoot, path).apply {
                    parentFile?.mkdirs()
                    writeBytes(bytes)
                }
            }

            val result = GameImportEngine().link(
                source = sourceFiles.asImportSource(),
                sourceRoot = sourceRoot,
                store = store,
                importId = "direct-fixture",
            )

            val contentRoot = java.io.File(sourceRoot, "www").canonicalFile
            assertEquals(contentRoot, store.findInstalledGame(result.game.id))
            assertTrue(store.isDirectGame(result.game.id))
            assertTrue(java.io.File(root, "direct-fixture/${GameFileIndex.INDEX_FILE}").isFile)
            assertFalse(java.io.File(contentRoot, GameFileIndex.INDEX_FILE).exists())
            val index = GameFileIndex.loadOrBuild(
                contentRoot,
                requireNotNull(store.findIndexDirectory(result.game.id)),
            )
            assertTrue(index.entries.any { it.path.value == "index.html" })
            assertFalse(index.entries.any { it.path.value == "gamepad.json" })
            assertTrue(java.io.File(contentRoot, "gamepad.json").isFile)

            assertTrue(store.deleteGame(result.game.id))
            assertTrue(java.io.File(contentRoot, "index.html").isFile)
        } finally {
            sourceRoot.deleteRecursively()
        }
    }

    @Test
    fun loadsExistingMetadataWithoutArtworkPath() {
        val installed = java.io.File(root, "existing-game").apply { mkdirs() }
        val metadata = Properties().apply {
            setProperty("formatVersion", "1")
            setProperty("id", "existing-game")
            setProperty("title", "Existing game")
            setProperty("engine", "MV")
            setProperty("backend", "WEBVIEW")
            setProperty("engineVersion", "1.6.2")
            setProperty("installedAtEpochMillis", "1234")
            setProperty("pluginCount", "0")
        }
        FileOutputStream(java.io.File(installed, PrivateGameStore.METADATA_FILE)).use { output ->
            metadata.store(output, null)
        }

        assertNull(PrivateGameStore(root).listGames().single().artworkRelativePath)
    }

    @Test
    fun cancellationDeletesOnlyItsStagingDirectory() {
        assertThrows(CancellationException::class.java) {
            runBlocking {
                GameImportEngine().import(
                    source = RpgMakerFixtureGenerator.mz().asImportSource(),
                    store = store,
                    importId = "cancelled-fixture",
                    onProgress = { throw CancellationException("test cancellation") },
                )
            }
        }

        assertFalse(java.io.File(root, ".staging/cancelled-fixture").exists())
        assertTrue(root.isDirectory)
    }

    @Test
    fun rejectsASecondImportFromTheSameSourceLocation() = runBlocking {
        val source = RpgMakerFixtureGenerator.mz().asImportSource()
        GameImportEngine().import(
            source = source,
            store = store,
            importId = "first-copy",
            sourceLocation = "/storage/games/Demo",
        )

        val error = assertThrows(ImportFailure::class.java) {
            runBlocking {
                GameImportEngine().import(
                    source = source,
                    store = store,
                    importId = "second-copy",
                    sourceLocation = "/storage/games/Demo",
                )
            }
        }

        assertTrue(error.userMessage.contains("already in your library"))
        assertEquals("first-copy", store.findGameBySource("/storage/games/Demo")?.id)
    }

    @Test
    fun rejectsCaseFoldedDuplicatePaths() {
        val bytes = "x".toByteArray()
        val source = ImportSource {
            RpgMakerFixtureGenerator.mz().asImportSource().entries() + listOf(
                ImportEntry("INDEX.HTML", 1) { ByteArrayInputStream(bytes) },
            )
        }

        val error = assertThrows(ImportFailure::class.java) {
            runBlocking { GameImportEngine().import(source, store, "duplicate-fixture") }
        }

        assertEquals("The selected folder contains duplicate file paths.", error.userMessage)
    }

    @Test
    fun rejectsReservedMetadataPathAfterRemovingWwwPrefix() {
        val sourceFiles = RpgMakerFixtureGenerator.mvInWww() +
            ("www/${PrivateGameStore.METADATA_FILE}" to "malicious".toByteArray())

        val error = assertThrows(ImportFailure::class.java) {
            runBlocking {
                GameImportEngine().import(sourceFiles.asImportSource(), store, "reserved-fixture")
            }
        }

        assertEquals("The selected folder contains an unsafe file path.", error.userMessage)
        assertFalse(java.io.File(root, ".staging/reserved-fixture").exists())
    }

    @Test
    fun rejectsReservedVfsIndexPath() {
        val sourceFiles = RpgMakerFixtureGenerator.mz() +
            (GameFileIndex.INDEX_FILE to "spoofed".toByteArray())

        val error = assertThrows(ImportFailure::class.java) {
            runBlocking { GameImportEngine().import(sourceFiles.asImportSource(), store, "index-spoof") }
        }

        assertEquals("The selected folder contains an unsafe file path.", error.userMessage)
    }

    @Test
    fun rejectsUndecryptableWolfArchives() {
        val sourceFiles = mapOf("Data/BasicData.wolf" to ByteArray(64))

        val error = assertThrows(ImportFailure::class.java) {
            runBlocking {
                GameImportEngine().import(sourceFiles.asImportSource(), store, "wolf-encrypted")
            }
        }

        assertTrue(error.userMessage.contains("magic mismatch"))
        assertFalse(java.io.File(root, "wolf-encrypted").exists())
    }

    @Test
    fun reportsUnsupportedWolf350Encryption() {
        val archive = ByteArray(64).apply {
            this[0] = 'D'.code.toByte()
            this[1] = 'X'.code.toByte()
            this[2] = 8
            this[46] = 0x5e
            this[47] = 0x01
        }
        val error = assertThrows(ImportFailure::class.java) {
            runBlocking {
                GameImportEngine().import(
                    mapOf("Data.wolf" to archive).asImportSource(),
                    store,
                    "wolf-331",
                )
            }
        }

        assertEquals(
            "Cannot read WOLF archive 'Data.wolf': WOLF archive encryption version 350 is not supported",
            error.userMessage,
        )
        assertFalse(java.io.File(root, "wolf-331").exists())
    }

    @Test
    fun importsWolfArchiveUsingKeyFromGameDat() = runBlocking {
        val key = "CUSTOMKEY"
        val sourceFiles = mapOf(
            "Data/BasicData/Game.dat" to minimalWolfGameDat(key),
            "Data/BasicData.wolf" to encryptedEmptyWolfArchive(key),
        )

        GameImportEngine().import(sourceFiles.asImportSource(), store, "wolf-custom-key")

        assertFalse(java.io.File(root, "wolf-custom-key/Data/BasicData.wolf").exists())
    }

    @Test
    fun decryptsArchiveBeforeCommittingAndIndexesLooseFiles() = runBlocking {
        val data = "decrypted game data".toByteArray()
        val source = mapOf("Data.wolf" to singleWolfArchive("Game.dat", data))
        val progress = mutableListOf<ImportProgress>()
        val result = GameImportEngine().import(source.asImportSource(), store, "wolf-unpacked", progress::add)

        val installed = requireNotNull(store.findInstalledGame(result.game.id))
        assertArrayEquals(data, installed.resolve("Data/Game.dat").readBytes())
        assertFalse(installed.resolve("Data.wolf").exists())
        val index = GameFileIndex.loadOrBuild(installed, installed)
        assertTrue(index.entries.any { it.path.value == "Data/Game.dat" })
        assertEquals(1L, progress.last { it.phase == ImportPhase.DECRYPTING }.copiedFiles)
    }

    @Test
    fun decryptsWolf331ArchiveDuringImport() = runBlocking {
        // Generated by Wolf331ArchiveTest.makeArchive; contains one encrypted Game.dat.
        val archive = requireNotNull(javaClass.getResourceAsStream("/wolf331/Data.wolf")).use { it.readBytes() }
        val result = GameImportEngine().import(
            mapOf("Data.wolf" to archive).asImportSource(),
            store,
            "wolf-331",
        )
        val installed = requireNotNull(store.findInstalledGame(result.game.id))
        assertArrayEquals(ByteArray(1500) { (it * 17).toByte() }, installed.resolve("Data/Game.dat").readBytes())
        assertFalse(installed.resolve("Data.wolf").exists())
    }

    @Test
    fun extractsBasicDataArchiveIntoItsNamedDirectory() = runBlocking {
        val source = mapOf("Data/BasicData.wolf" to singleWolfArchive("Game.dat", byteArrayOf(42)))
        GameImportEngine().import(source.asImportSource(), store, "wolf-basic-data")
        val installed = requireNotNull(store.findInstalledGame("wolf-basic-data"))
        assertArrayEquals(byteArrayOf(42), installed.resolve("Data/BasicData/Game.dat").readBytes())
        assertFalse(installed.resolve("Data/BasicData.wolf").exists())
    }

    @Test
    fun directWolfArchiveImportExtractsBesideSourceAndPreservesFiles() = runBlocking {
        val sourceRoot = Files.createTempDirectory("wolf-direct-source").toFile()
        try {
            val data = "private decoded data".toByteArray()
            val archive = singleWolfArchive("Game.dat", data)
            sourceRoot.resolve("Data.wolf").writeBytes(archive)
            sourceRoot.resolve("loose.txt").writeText("loose")
            val result = GameImportEngine().link(
                mapOf("Data.wolf" to archive, "loose.txt" to "loose".toByteArray()).asImportSource(),
                sourceRoot,
                store,
                "wolf-direct-copy",
            )
            assertTrue(store.isDirectGame(result.game.id))
            assertArrayEquals(archive, sourceRoot.resolve("Data.wolf").readBytes())
            val output = sourceRoot.resolve(WOLF_DECRYPTED_DIRECTORY)
            assertEquals(output.canonicalFile, store.findInstalledGame(result.game.id))
            assertArrayEquals(data, output.resolve("Data/Game.dat").readBytes())
            assertEquals("loose", output.resolve("loose.txt").readText())
            assertFalse(output.resolve("Data.wolf").exists())
            assertTrue(GameFileIndex.loadOrBuild(output, requireNotNull(store.findIndexDirectory(result.game.id))
                ).entries.any { it.path.value == "Data/Game.dat" })
            assertTrue(store.deleteGame(result.game.id))
            assertArrayEquals(archive, sourceRoot.resolve("Data.wolf").readBytes())
            assertArrayEquals(data, output.resolve("Data/Game.dat").readBytes())
        } finally {
            sourceRoot.deleteRecursively()
        }
    }

    @Test
    fun directWolfImportDoesNotOverwriteExistingOutput() = runBlocking {
        val sourceRoot = Files.createTempDirectory("wolf-existing-output").toFile()
        try {
            val archive = singleWolfArchive("Game.dat", byteArrayOf(1))
            sourceRoot.resolve("Data.wolf").writeBytes(archive)
            val output = sourceRoot.resolve(WOLF_DECRYPTED_DIRECTORY)
            assertTrue(output.mkdir())
            output.resolve("keep.txt").writeText("keep")
            try {
                GameImportEngine().link(mapOf("Data.wolf" to archive).asImportSource(), sourceRoot, store, "wolf-existing")
                fail("Expected existing output to be rejected")
            } catch (error: ImportFailure) {
                assertTrue(error.userMessage.contains("already exists"))
            }
            assertEquals("keep", output.resolve("keep.txt").readText())
            assertArrayEquals(archive, sourceRoot.resolve("Data.wolf").readBytes())
            assertNull(store.findInstalledGame("wolf-existing"))
        } finally {
            sourceRoot.deleteRecursively()
        }
    }

    @Test
    fun directWolfImportFailureRemovesOnlyNewOutput() = runBlocking {
        val sourceRoot = Files.createTempDirectory("wolf-failed-output").toFile()
        try {
            val archive = ByteArray(64)
            sourceRoot.resolve("Data.wolf").writeBytes(archive)
            try {
                GameImportEngine().link(mapOf("Data.wolf" to archive).asImportSource(), sourceRoot, store, "wolf-failed")
                fail("Expected invalid archive to fail")
            } catch (_: ImportFailure) {
                assertFalse(sourceRoot.resolve(WOLF_DECRYPTED_DIRECTORY).exists())
                assertArrayEquals(archive, sourceRoot.resolve("Data.wolf").readBytes())
                assertNull(store.findInstalledGame("wolf-failed"))
            }
        } finally {
            sourceRoot.deleteRecursively()
        }
    }

    @Test
    fun directWolf331ImportReadsArchiveFromSourceAndCleansUpOnCancellation() = runBlocking {
        val sourceRoot = Files.createTempDirectory("wolf-331-direct").toFile()
        try {
            val archive = requireNotNull(javaClass.getResourceAsStream("/wolf331/Data.wolf")).use { it.readBytes() }
            sourceRoot.resolve("Data.wolf").writeBytes(archive)
            val source = FileImportSource.forJvmTest(sourceRoot, listOf(sourceRoot))
            try {
                GameImportEngine().link(source, sourceRoot, store, "wolf-331-cancel", onProgress = {
                    if (it.phase == ImportPhase.DECRYPTING) throw CancellationException()
                })
                fail("Expected cancellation")
            } catch (_: CancellationException) {
                assertFalse(sourceRoot.resolve(WOLF_DECRYPTED_DIRECTORY).exists())
                assertArrayEquals(archive, sourceRoot.resolve("Data.wolf").readBytes())
            }
            val result = GameImportEngine().link(source, sourceRoot, store, "wolf-331-direct")
            val output = requireNotNull(store.findInstalledGame(result.game.id))
            assertArrayEquals(ByteArray(1500) { (it * 17).toByte() }, output.resolve("Data/Game.dat").readBytes())
            assertArrayEquals(archive, sourceRoot.resolve("Data.wolf").readBytes())
            assertTrue(store.deleteGame(result.game.id))
            try {
                GameImportEngine().link(source, sourceRoot, store, "wolf-331-again")
                fail("Expected existing output to be rejected")
            } catch (error: ImportFailure) {
                assertTrue(error.userMessage.contains("already exists"))
                assertTrue(output.resolve("Data/Game.dat").isFile)
            }
        } finally {
            sourceRoot.deleteRecursively()
        }
    }

    @Test
    fun directWolfImportHandlesExpandedArchiveEntries() = runBlocking {
        val sourceRoot = Files.createTempDirectory("wolf-expanded-direct").toFile()
        try {
            val archive = singleWolfArchive("Game.dat", byteArrayOf(7))
            val result = GameImportEngine().link(
                mapOf("Data.wolf" to archive).asImportSource(),
                sourceRoot,
                store,
                "wolf-expanded-direct",
            )
            val output = requireNotNull(store.findInstalledGame(result.game.id))
            assertTrue(store.isDirectGame(result.game.id))
            assertArrayEquals(byteArrayOf(7), output.resolve("Data/Game.dat").readBytes())
            assertFalse(output.resolve("Data.wolf").exists())
        } finally {
            sourceRoot.deleteRecursively()
        }
    }

    @Test
    fun existingLooseFileWinsOverArchiveEntry() = runBlocking {
        val loose = "loose data".toByteArray()
        val source = mapOf(
            "Data.wolf" to singleWolfArchive("Game.dat", "archive data".toByteArray()),
            "Data/Game.dat" to loose,
        )
        GameImportEngine().import(source.asImportSource(), store, "wolf-loose")
        assertArrayEquals(loose, java.io.File(root, "wolf-loose/Data/Game.dat").readBytes())
    }

    @Test
    fun extractionUsesExistingDirectoryCase() = runBlocking {
        val source = mapOf(
            "Data.wolf" to singleWolfArchive("Game.dat", byteArrayOf(1)),
            "data/other.txt" to byteArrayOf(2),
        )
        GameImportEngine().import(source.asImportSource(), store, "wolf-case")
        assertTrue(java.io.File(root, "wolf-case/data/Game.dat").isFile)
        assertFalse(java.io.File(root, "wolf-case/Data").exists())
    }

    @Test
    fun conflictingArchiveOutputRollsBackImport() = runBlocking {
        val source = mapOf(
            "Data.wolf" to singleWolfArchive("Game.dat", byteArrayOf(1)),
            "Data/Game.dat/other.txt" to byteArrayOf(2),
        )
        try {
            GameImportEngine().import(source.asImportSource(), store, "wolf-conflict")
            fail("Expected conflicting paths to fail")
        } catch (_: ImportFailure) {
            assertFalse(java.io.File(root, "wolf-conflict").exists())
            assertNull(store.findInstalledGame("wolf-conflict"))
        }
    }

    @Test
    fun nestedArchiveIsRejectedAndImportRolledBack() = runBlocking {
        val source = mapOf("Data.wolf" to singleWolfArchive("nested.wolf", byteArrayOf(1)))
        try {
            GameImportEngine().import(source.asImportSource(), store, "wolf-nested")
            fail("Expected nested archive to fail")
        } catch (error: ImportFailure) {
            assertTrue(error.message.orEmpty().contains("Nested WOLF archives"))
            assertNull(store.findInstalledGame("wolf-nested"))
        }
    }

    @Test
    fun cancellationDuringDecryptionRollsBackImport() = runBlocking {
        val source = mapOf("Data.wolf" to singleWolfArchive("Game.dat", byteArrayOf(1)))
        try {
            GameImportEngine().import(source.asImportSource(), store, "wolf-cancel", onProgress = {
                if (it.phase == ImportPhase.DECRYPTING) throw kotlinx.coroutines.CancellationException()
            })
            fail("Expected cancellation")
        } catch (_: kotlinx.coroutines.CancellationException) {
            assertNull(store.findInstalledGame("wolf-cancel"))
        }
    }

    private fun singleWolfArchive(name: String, data: ByteArray): ByteArray {
        val bytes = name.toByteArray(Charsets.UTF_8)
        val quarters = (bytes.size + 1 + 3) / 4
        val archive = ByteArray(4096 + data.size)
        archive[0] = 'D'.code.toByte()
        archive[1] = 'X'.code.toByte()
        putLittleEndian(archive, 2, 8, 2)
        putLittleEndian(archive, 8, 4096, 8)
        putLittleEndian(archive, 16, 64, 8)
        putLittleEndian(archive, 24, 2200, 8)
        putLittleEndian(archive, 32, 2300, 8)
        putLittleEndian(archive, 40, 65001, 4)
        putLittleEndian(archive, 64, quarters.toLong(), 2)
        bytes.copyInto(archive, 68 + quarters * 4)
        putLittleEndian(archive, 2200 + 48, data.size.toLong(), 8)
        putLittleEndian(archive, 2200 + 56, -1, 8)
        putLittleEndian(archive, 2200 + 64, -1, 8)
        putLittleEndian(archive, 2300, -1, 8)
        putLittleEndian(archive, 2300 + 16, 1, 8)
        val encoded = data.copyOf()
        WolfArchiveReader.decode(encoded, data.size.toLong(), WolfArchiveReader.deriveKey(name))
        encoded.copyInto(archive, 4096)
        return archive
    }

    private fun minimalWolfGameDat(encryptionKey: String): ByteArray {
        val u8Settings = ByteArray(24).apply {
            this[0] = 40
            this[4] = 60
            this[16] = 6
        }
        val strings = listOf("Test", "SERIAL", encryptionKey) + List(10) { "" }
        val out = ByteArrayOutputStream()
        fun writeU4(value: Int) {
            repeat(4) { out.write((value ushr (it * 8)) and 0xFF) }
        }
        fun writeU2(value: Int) {
            out.write(value and 0xFF)
            out.write((value ushr 8) and 0xFF)
        }

        out.write(byteArrayOf(0, 'W'.code.toByte(), 0, 0, 'O'.code.toByte(), 'L'.code.toByte()))
        out.write(byteArrayOf(0, 'F'.code.toByte(), 'M'.code.toByte(), 0x55))
        writeU4(u8Settings.size)
        out.write(u8Settings)
        writeU4(strings.size)
        strings.forEach { value ->
            val bytes = value.toByteArray(Charsets.UTF_8) + 0
            writeU4(bytes.size)
            out.write(bytes)
        }
        writeU4(100)
        writeU4(0)
        writeU4(19)
        repeat(16) { writeU2(0) }
        writeU2(1280)
        writeU2(720)
        writeU2(0x0300)
        repeat(100) { out.write(0) }
        out.write(0xC3)
        return out.toByteArray()
    }

    private fun encryptedEmptyWolfArchive(keyString: String): ByteArray {
        val archiveKey = WolfArchiveReader.deriveKey(keyString)
        val header = ByteArray(64)
        header[0] = 'D'.code.toByte()
        header[1] = 'X'.code.toByte()
        putLittleEndian(header, 2, 5, 2)
        putLittleEndian(header, 8, 64, 8)
        putLittleEndian(header, 16, 64, 8)
        putLittleEndian(header, 24, 64, 8)
        putLittleEndian(header, 32, 64, 8)
        putLittleEndian(header, 40, 65001, 4)
        WolfArchiveReader.decode(header, 0, archiveKey)

        val rootDirectory = ByteArray(32)
        putLittleEndian(rootDirectory, 0, -1, 8)
        WolfArchiveReader.decode(rootDirectory, 64, archiveKey)
        return header + rootDirectory
    }

    private fun putLittleEndian(target: ByteArray, offset: Int, value: Long, byteCount: Int) {
        repeat(byteCount) { index ->
            target[offset + index] = (value ushr (index * 8)).toByte()
        }
    }
}
