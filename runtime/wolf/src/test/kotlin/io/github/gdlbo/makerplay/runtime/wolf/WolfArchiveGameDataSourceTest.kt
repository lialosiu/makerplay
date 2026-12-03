package io.github.gdlbo.makerplay.runtime.wolf

import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class WolfArchiveGameDataSourceTest {
    @get:Rule
    val temporaryFolder = TemporaryFolder()

    @Test
    fun mapsArchiveContentsToDataPaths() {
        val root = temporaryFolder.newFolder()
        val source = WolfArchiveGameDataSource(root)
        val rootArchive = root.resolve("Data.wolf")
        val nestedArchive = root.resolve("Data/BasicData.wolf")

        assertTrue("Data/BasicData/Game.dat" in source.archivePaths(rootArchive, "BasicData/Game.dat"))
        assertTrue("Data/MapData/Map001.mps" in source.archivePaths(rootArchive, "MapData/Map001.mps"))
        assertTrue("Data/BasicData/Game.dat" in source.archivePaths(nestedArchive, "Game.dat"))
        assertTrue("Data/BasicData/Game.dat" in source.archivePaths(nestedArchive, "BasicData/Game.dat"))
    }
}
