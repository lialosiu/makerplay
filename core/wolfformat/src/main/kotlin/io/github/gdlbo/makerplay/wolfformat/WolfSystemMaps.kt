package io.github.gdlbo.makerplay.wolfformat

/** Map filenames and the initial location stored in the WOLF system database. */
class WolfSystemMaps(private val database: DataBaseDat) {
    data class Start(val mapId: Int, val x: Int, val y: Int)

    fun start(): Start {
        val type = database.types.getOrNull(7)
            ?: throw WolfFormatException("System database is missing the location settings")
        val entry = type.entries.firstOrNull()
            ?: throw WolfFormatException("System database is missing the starting location")
        fun number(field: Int): Int {
            val position = type.propertyPositions.getOrNull(field)
                ?: throw WolfFormatException("Starting location is missing field $field")
            if (position !in DataBaseDat.INT_START until DataBaseDat.STRING_START) {
                throw WolfFormatException("Starting location field $field is not numeric")
            }
            return entry.numbers.getOrNull(position - DataBaseDat.INT_START)
                ?: throw WolfFormatException("Starting location field $field has an invalid index")
        }
        val start = Start(number(0), number(1), number(2))
        if (start.mapId < 0 || start.x < 0 || start.y < 0) {
            throw WolfFormatException("Invalid WOLF starting location: $start")
        }
        return start
    }

    fun mapPath(mapId: Int): String {
        val type = database.types.getOrNull(0)
            ?: throw WolfFormatException("System database is missing the map settings")
        val entry = type.entries.getOrNull(mapId)
            ?: throw WolfFormatException("System database has no map ID $mapId")
        val position = type.propertyPositions.getOrNull(0)
            ?: throw WolfFormatException("System map filename field is missing")
        if (position < DataBaseDat.STRING_START) {
            throw WolfFormatException("System map filename field is not a string")
        }
        val name = entry.strings.getOrNull(position - DataBaseDat.STRING_START)
            ?: throw WolfFormatException("System map filename has an invalid index")
        return normalizeMapPath(name, mapId)
    }

    companion object {
        fun load(source: GameDataSource): WolfSystemMaps =
            WolfSystemMaps(DataBaseDat.parse(source.read("Data/BasicData/SysDatabase.dat")))

        fun normalizeMapPath(name: String, mapId: Int): String {
            val path = name.trim().replace('\\', '/').removePrefix("./")
            val relative = if (path.startsWith("Data/", ignoreCase = true)) path.substring(5) else path
            if (relative.isBlank() || relative.split('/').any { it.isBlank() || it == "." || it == ".." } ||
                ':' in relative || !relative.endsWith(".mps", ignoreCase = true)
            ) {
                throw WolfFormatException("Invalid filename for WOLF map ID $mapId")
            }
            return "Data/$relative"
        }
    }
}
