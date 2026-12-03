package io.github.gdlbo.makerplay.runtime.wolf

import io.github.gdlbo.makerplay.wolfformat.GameDataSource
import io.github.gdlbo.makerplay.wolfformat.GameDat
import io.github.gdlbo.makerplay.wolfformat.WolfArchiveReader
import io.github.gdlbo.makerplay.wolfformat.WolfFormatException
import java.io.File

/**
 * Data source for deployments that store everything inside encrypted `.wolf`
 * archives (no loose data files). Plain files still win when present.
 *
 * Archives use the encryption key in a loose Game.dat when present; plain
 * files still win when present.
 */
class WolfArchiveGameDataSource(
    private val gameRoot: File,
    private val archiveKey: String = "",
) : GameDataSource {

    init {
        if (!gameRoot.isDirectory) {
            throw WolfFormatException("Game root is not a directory: ${gameRoot.path}")
        }
    }

    private val readers: List<Pair<File, WolfArchiveReader>> by lazy {
        val archives = mutableListOf<Pair<File, WolfArchiveReader>>()
        fun scan(dir: File) {
            dir.listFiles()?.forEach { child ->
                when {
                    child.isDirectory -> scan(child)
                    child.extension.equals("wolf", true) ->
                        archives.add(child to WolfArchiveReader(child, resolvedArchiveKey))
                }
            }
        }
        scan(gameRoot)
        archives
    }

    private val resolvedArchiveKey: String by lazy {
        if (archiveKey.isNotEmpty()) return@lazy archiveKey
        val gameDat = listOf(
            gameRoot.resolve(GameDataSource.GAME_DAT),
            gameRoot.resolve(GameDataSource.DATA_GAME_DAT),
            gameRoot.resolve("BasicData/Game.dat"),
        ).firstOrNull(File::isFile) ?: return@lazy ""
        GameDat.parse(gameDat.readBytes()).encryptionKey
    }

    private fun plainFile(relativePath: String): File? {
        val candidates = listOf(
            gameRoot.resolve(relativePath),
            gameRoot.resolve("Data").resolve(relativePath),
        )
        for (candidate in candidates) {
            val canonical = candidate.canonicalFile
            if (!canonical.toPath().startsWith(gameRoot.canonicalFile.toPath())) {
                throw WolfFormatException("Resolved path escapes game root: $relativePath")
            }
            if (canonical.isFile) return canonical
        }
        return null
    }

    override fun read(relativePath: String): ByteArray {
        plainFile(relativePath)?.let { return it.readBytes() }
        for ((archive, reader) in readers) {
            val entry = reader.entries().firstOrNull { candidate ->
                archivePaths(archive, candidate.path).any { it.equals(relativePath, true) }
            } ?: continue
            return reader.extract(entry)
        }
        throw WolfFormatException("Missing game data file: $relativePath")
    }

    override fun list(relativeDir: String): List<String> {
        val names = sortedSetOf(String.CASE_INSENSITIVE_ORDER)
        val plain = gameRoot.resolve(relativeDir)
        if (plain.isDirectory) {
            plain.listFiles()?.forEach { names.add(it.name) }
        }
        val dataPlain = gameRoot.resolve("Data").resolve(relativeDir)
        if (dataPlain.isDirectory) {
            dataPlain.listFiles()?.forEach { names.add(it.name) }
        }
        for ((archive, reader) in readers) {
            reader.entries().forEach { entry ->
                archivePaths(archive, entry.path).forEach pathLoop@ { path ->
                    val prefix = relativeDir.trimEnd('/')
                    val rest = when {
                        prefix.isEmpty() -> path
                        path.startsWith("$prefix/", ignoreCase = true) -> path.substring(prefix.length + 1)
                        else -> return@pathLoop
                    }
                    if (rest.isNotEmpty()) names.add(rest.substringBefore('/'))
                }
            }
        }
        return names.toList()
    }

    internal fun archivePaths(archive: File, entryPath: String): Set<String> {
        val parent = archive.parentFile.relativeTo(gameRoot).invariantSeparatorsPath
            .takeUnless { it == "." }.orEmpty()
        val archiveRoot = listOf(parent, archive.nameWithoutExtension).filter(String::isNotEmpty).joinToString("/")
        val paths = linkedSetOf(entryPath, listOf(parent, entryPath).filter(String::isNotEmpty).joinToString("/"))
        if (!entryPath.equals(archive.nameWithoutExtension, true) &&
            !entryPath.startsWith("${archive.nameWithoutExtension}/", true)
        ) paths.add("$archiveRoot/$entryPath")
        paths.toList().forEach { path ->
            if (path.startsWith("Data/", true)) paths.add(path.substring(5)) else paths.add("Data/$path")
        }
        return paths
    }

    override fun close() = Unit
}
