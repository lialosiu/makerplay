package io.github.gdlbo.makerplay.wolfformat

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class WolfSystemMapsTest {
    private fun system(
        mapPositions: IntArray = intArrayOf(2001),
        locationPositions: IntArray = intArrayOf(1002, 1000, 1001),
        location: IntArray = intArrayOf(12, 34, 1),
    ): WolfSystemMaps {
        val empty = DataBaseDat.DbType(0, null, intArrayOf(), emptyList())
        val maps = DataBaseDat.DbType(0, null, mapPositions, listOf(
            DataBaseDat.Entry(intArrayOf(), listOf("unused", "MapData/Map001.mps")),
            DataBaseDat.Entry(intArrayOf(), listOf("unused", "MapData\\Custom_Name.mps")),
        ))
        val locations = DataBaseDat.DbType(
            0, null, locationPositions, listOf(DataBaseDat.Entry(location, emptyList())),
        )
        return WolfSystemMaps(DataBaseDat(true, listOf(maps) + List(6) { empty } + locations))
    }

    @Test
    fun usesSystemLocationAndRegisteredMapFilename() {
        val system = system()
        assertEquals(WolfSystemMaps.Start(1, 12, 34), system.start())
        assertEquals("Data/MapData/Custom_Name.mps", system.mapPath(system.start().mapId))
        assertEquals("Data/MapData/Map001.mps", system.mapPath(0))
    }

    @Test
    fun rejectsInvalidAndUnsafeSettings() {
        assertThrows(WolfFormatException::class.java) { system().mapPath(2) }
        assertThrows(WolfFormatException::class.java) { system(mapPositions = intArrayOf(1000)).mapPath(0) }
        assertThrows(WolfFormatException::class.java) { system(mapPositions = intArrayOf()).mapPath(0) }
        assertThrows(WolfFormatException::class.java) { system(mapPositions = intArrayOf(2002)).mapPath(0) }
        assertThrows(WolfFormatException::class.java) { system(locationPositions = intArrayOf(2000, 1000, 1001)).start() }
        assertThrows(WolfFormatException::class.java) { system(locationPositions = intArrayOf(1000)).start() }
        assertThrows(WolfFormatException::class.java) { system(location = intArrayOf(1)).start() }
        assertThrows(WolfFormatException::class.java) { system(location = intArrayOf(1, 2, -1)).start() }
        assertThrows(WolfFormatException::class.java) { WolfSystemMaps(DataBaseDat(true, emptyList())).start() }
        assertThrows(WolfFormatException::class.java) {
            WolfSystemMaps.normalizeMapPath("MapData/../../other.mps", 0)
        }
        assertThrows(WolfFormatException::class.java) { WolfSystemMaps.normalizeMapPath("/MapData/Title.mps", 0) }
        assertThrows(WolfFormatException::class.java) { WolfSystemMaps.normalizeMapPath("C:\\Title.mps", 0) }
        assertThrows(WolfFormatException::class.java) { WolfSystemMaps.normalizeMapPath("MapData/Title.txt", 0) }
        assertEquals("Data/MapData/Title.mps", WolfSystemMaps.normalizeMapPath("Data\\MapData\\Title.mps", 0))
    }
}
