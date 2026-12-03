package io.github.gdlbo.makerplay.feature.importer

import io.github.gdlbo.makerplay.model.GameSummary
import io.github.gdlbo.makerplay.model.GameEngine
import io.github.gdlbo.makerplay.model.defaultBackendId
import io.github.gdlbo.makerplay.vfs.GameFileIndex
import io.github.gdlbo.makerplay.wolfformat.GameDat
import io.github.gdlbo.makerplay.wolfformat.WolfArchiveReader
import io.github.gdlbo.makerplay.wolfformat.WolfFormatException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.LinkOption
import java.util.Locale
import java.util.UUID

internal const val WOLF_DECRYPTED_DIRECTORY = "MakerPlay-decrypted"

class GameImportEngine(
    private val detector: GameDetector = GameDetector(),
    private val now: () -> Long = System::currentTimeMillis,
    /** Parent directory for EVB spool files; null disables packed-exe expansion. */
    private val evbSpoolDir: File? = null,
) {
    suspend fun link(
        source: ImportSource,
        sourceRoot: File,
        store: PrivateGameStore,
        importId: String = UUID.randomUUID().toString(),
        onProgress: suspend (ImportProgress) -> Unit = {},
        sourceLocation: String? = null,
    ): ImportResult = withContext(Dispatchers.IO) {
        expandEvb(source) { expandedSource ->
            linkExpanded(
                expandedSource,
                sourceRoot,
                store,
                importId,
                onProgress,
                sourceLocation ?: sourceRoot.canonicalPath,
            )
        }
    }

    private suspend fun <T> expandEvb(source: ImportSource, block: suspend (ImportSource) -> T): T {
        val spoolDir = evbSpoolDir?.let { File(it, "evb-" + UUID.randomUUID()) }
        if (spoolDir == null) return block(source)
        try {
            return block(EvbExpandingImportSource(source, spoolDir))
        } finally {
            spoolDir.deleteRecursively()
        }
    }

    private suspend fun linkExpanded(
        source: ImportSource,
        sourceRoot: File,
        store: PrivateGameStore,
        importId: String,
        onProgress: suspend (ImportProgress) -> Unit,
        sourceLocation: String?,
    ): ImportResult = withContext(Dispatchers.IO) {
        val scanned = scanEntries(source, onProgress)
        val originalEntries = scanned.filterNot {
            it.relativePath.substringBefore('/').equals(WOLF_DECRYPTED_DIRECTORY, ignoreCase = true)
        }
        val entries = if (originalEntries.any { it.relativePath.endsWith(".wolf", ignoreCase = true) }) {
            originalEntries
        } else {
            scanned
        }
        val detected = detector.detect(entries, source.rootName ?: sourceRoot.name)
        val selected = entries
            .filter { it.relativePath.startsWith(detected.sourcePrefix, ignoreCase = true) }
            .map { entry -> entry.copy(relativePath = entry.relativePath.drop(detected.sourcePrefix.length)) }
            .filter { it.relativePath.isNotBlank() }
            .filterNot(::isReservedRootFile)
        validateEntries(selected)

        val canonicalSource = sourceRoot.canonicalFile
        val actualSourcePrefix = entries
            .firstOrNull {
                it.relativePath.equals(
                    "${detected.sourcePrefix}index.html",
                    ignoreCase = true
                )
            }
            ?.relativePath
            ?.dropLast("index.html".length)
            .orEmpty()
        val contentRoot = actualSourcePrefix.removeSuffix("/")
            .takeIf(String::isNotEmpty)
            ?.let { File(canonicalSource, it).canonicalFile }
            ?: canonicalSource

        // Packed EVB entries are synthetic and disappear when the spool is removed.
        val contentRootUsable = contentRoot.isDirectory &&
            contentRoot.toPath().startsWith(canonicalSource.toPath())
        val missingLooseFiles = !contentRootUsable || selected.any { entry ->
            !File(contentRoot, entry.relativePath).isFile
        }
        val hasWolfArchives = detected.engine == GameEngine.WOLF &&
            selected.any { it.relativePath.endsWith(".wolf", ignoreCase = true) }
        if (hasWolfArchives) {
            store.requireUniqueSource(sourceLocation, contentRoot.canonicalPath)
            return@withContext linkDecryptedWolf(
                selected, detected, canonicalSource, contentRoot.takeUnless { missingLooseFiles },
                store, importId, onProgress, sourceLocation,
            )
        }
        if (missingLooseFiles) {
            return@withContext importExpanded(source, store, importId, onProgress, sourceLocation)
        }
        store.requireUniqueSource(sourceLocation, contentRoot.canonicalPath)

        val totalBytes = selected.sumOf { it.size.coerceAtLeast(0L) }
        onProgress(
            ImportProgress(
                ImportPhase.FINALIZING,
                0L,
                totalBytes,
                0L,
                selected.size.toLong()
            )
        )
        val staging = store.begin(importId)
        try {
            val game = detected.toGameSummary(importId)
            GameFileIndex.build(contentRoot).write(staging)
            store.writeMetadata(
                staging,
                game,
                directSource = contentRoot,
                sourceLocation = sourceLocation,
            )
            val installed = store.commit(staging, game.id)
            onProgress(
                ImportProgress(
                    ImportPhase.FINALIZING,
                    totalBytes,
                    totalBytes,
                    selected.size.toLong(),
                    selected.size.toLong()
                )
            )
            ImportResult(game, installed.name)
        } catch (error: Throwable) {
            store.abort(staging)
            throw error
        }
    }

    private suspend fun linkDecryptedWolf(
        selected: List<ImportEntry>,
        detected: DetectedGame,
        sourceRoot: File,
        archiveRoot: File?,
        store: PrivateGameStore,
        importId: String,
        onProgress: suspend (ImportProgress) -> Unit,
        sourceLocation: String?,
    ): ImportResult {
        val output = File(sourceRoot, WOLF_DECRYPTED_DIRECTORY)
        if (Files.exists(output.toPath(), LinkOption.NOFOLLOW_LINKS) ||
            sourceRoot.listFiles()?.any { it.name.equals(WOLF_DECRYPTED_DIRECTORY, ignoreCase = true) } == true
        ) {
            throw ImportFailure("The WOLF output directory '$WOLF_DECRYPTED_DIRECTORY' already exists; move or remove it before importing.")
        }
        val staging = store.begin(importId)
        var created = false
        var committed = false
        try {
            if (!output.mkdir()) throw ImportFailure("Cannot create WOLF output directory in the selected folder.")
            created = true
            val toCopy = if (archiveRoot == null) selected else selected.filterNot {
                it.relativePath.endsWith(".wolf", ignoreCase = true)
            }
            val copiedBytes = copyEntries(toCopy, output, onProgress)
            extractWolfArchives(output, selected, copiedBytes, onProgress, archiveRoot)
            currentCoroutineContext().ensureActive()
            onProgress(ImportProgress(ImportPhase.FINALIZING, 0L, 0L, 0L, 0L))
            val game = detected.toGameSummary(importId)
            GameFileIndex.build(output).write(staging)
            store.writeMetadata(staging, game, directSource = output, sourceLocation = sourceLocation)
            val installed = store.commit(staging, game.id)
            committed = true
            return ImportResult(game, installed.name)
        } catch (error: Throwable) {
            store.abort(staging)
            if (created && !committed && !output.deleteRecursively()) {
                throw ImportFailure("Cannot remove incomplete WOLF output directory: ${output.path}", error)
            }
            throw error
        }
    }

    suspend fun import(
        source: ImportSource,
        store: PrivateGameStore,
        importId: String = UUID.randomUUID().toString(),
        onProgress: suspend (ImportProgress) -> Unit = {},
        sourceLocation: String? = null,
    ): ImportResult = expandEvb(source) { expandedSource ->
        importExpanded(expandedSource, store, importId, onProgress, sourceLocation)
    }

    private suspend fun importExpanded(
        source: ImportSource,
        store: PrivateGameStore,
        importId: String,
        onProgress: suspend (ImportProgress) -> Unit,
        sourceLocation: String?,
    ): ImportResult = withContext(Dispatchers.IO) {
        store.requireUniqueSource(sourceLocation)
        val entries = scanEntries(source, onProgress)
        val fallbackTitle = source.rootName
        val sourceLayout = detector.detect(entries, fallbackTitle)
        val selected = entries
            .filter { it.relativePath.startsWith(sourceLayout.sourcePrefix, ignoreCase = true) }
            .map { entry -> entry.copy(relativePath = entry.relativePath.drop(sourceLayout.sourcePrefix.length)) }
            .filter { it.relativePath.isNotBlank() }
            .filterNot(::isReservedRootFile)
        validateEntries(selected)
        val staging = store.begin(importId)
        try {
            val copiedBytes = copyEntries(selected, staging, onProgress)
            if (sourceLayout.engine == GameEngine.WOLF) {
                extractWolfArchives(staging, selected, copiedBytes, onProgress)
            }
            onProgress(
                ImportProgress(
                    ImportPhase.FINALIZING,
                    copiedBytes,
                    if (selected.any { it.size <= 0L }) 0L else selected.sumOf { it.size },
                    selected.size.toLong(),
                    selected.size.toLong(),
                ),
            )
            val game = sourceLayout.toGameSummary(importId)
            GameFileIndex.build(staging).write()
            store.writeMetadata(staging, game, sourceLocation = sourceLocation)
            val installed = store.commit(staging, game.id)
            ImportResult(game, installed.name)
        } catch (error: Throwable) {
            store.abort(staging)
            throw error
        }
    }

    private suspend fun copyEntries(
        selected: List<ImportEntry>,
        destinationRoot: File,
        onProgress: suspend (ImportProgress) -> Unit,
    ): Long {
        val totalBytes = if (selected.any { it.size <= 0L }) 0L else selected.sumOf { it.size }
        onProgress(ImportProgress(ImportPhase.COPYING, 0L, totalBytes, 0L, selected.size.toLong()))
        var copiedBytes = 0L
        var copiedFiles = 0L
        val progressThrottle = ProgressThrottle()
        selected.forEach { entry ->
            currentCoroutineContext().ensureActive()
            val destination = resolveDestination(destinationRoot, entry.relativePath)
            val parent = requireNotNull(destination.parentFile)
            check(parent.isDirectory || parent.mkdirs()) { "Unable to create import directory" }
            entry.open().use { input ->
                FileOutputStream(destination).use { output ->
                    val buffer = ByteArray(COPY_BUFFER_BYTES)
                    var fileBytes = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read < 0) break
                        output.write(buffer, 0, read)
                        fileBytes += read
                        copiedBytes += read
                        if (fileBytes > MAX_FILE_BYTES) {
                            throw ImportFailure("A game file exceeds the supported size.")
                        }
                        require(copiedBytes <= MAX_TOTAL_BYTES) { "Import exceeds the supported size" }
                        if (progressThrottle.shouldReport()) {
                            onProgress(
                                ImportProgress(
                                    ImportPhase.COPYING,
                                    copiedBytes,
                                    totalBytes,
                                    copiedFiles,
                                    selected.size.toLong(),
                                ),
                            )
                        }
                    }
                    output.fd.sync()
                }
            }
            copiedFiles++
            if (copiedFiles == selected.size.toLong() || progressThrottle.shouldReport()) {
                onProgress(
                    ImportProgress(
                        ImportPhase.COPYING,
                        copiedBytes,
                        totalBytes,
                        copiedFiles,
                        selected.size.toLong(),
                    ),
                )
            }
        }
        return copiedBytes
    }

    private suspend fun scanEntries(
        source: ImportSource,
        onProgress: suspend (ImportProgress) -> Unit,
    ): List<ImportEntry> {
        var discoveredFiles = 0L
        var discoveredBytes = 0L
        val progressThrottle = ProgressThrottle(SCAN_PROGRESS_INTERVAL_NANOS)
        onProgress(ImportProgress(ImportPhase.SCANNING, 0L, 0L, 0L, 0L))
        val entries = source.scanEntries { entry ->
            currentCoroutineContext().ensureActive()
            discoveredFiles++
            discoveredBytes += entry.size.coerceAtLeast(0L)
            if (discoveredFiles == 1L || progressThrottle.shouldReport()) {
                onProgress(
                    ImportProgress(
                        ImportPhase.SCANNING,
                        discoveredBytes,
                        0L,
                        discoveredFiles,
                        0L,
                    ),
                )
            }
        }
        if (discoveredFiles > 0L) {
            onProgress(
                ImportProgress(
                    ImportPhase.SCANNING,
                    discoveredBytes,
                    0L,
                    discoveredFiles,
                    0L,
                ),
            )
        }
        return validateEntries(entries)
    }

    private fun validateEntries(entries: List<ImportEntry>): List<ImportEntry> {
        if (entries.isEmpty()) throw ImportFailure("The selected folder is empty.")
        val seen = HashSet<String>(entries.size)
        entries.forEach { entry ->
            validateRelativePath(entry.relativePath)
            if (
                isReservedRootFile(entry) &&
                !entry.relativePath.equals(CONTROLLER_LAYOUT_FILE, ignoreCase = true)
            ) {
                throw ImportFailure("The selected folder contains an unsafe file path.")
            }
            if (entry.size > MAX_FILE_BYTES) throw ImportFailure("A game file exceeds the supported size.")
            if (!seen.add(entry.relativePath.lowercase(Locale.ROOT))) {
                throw ImportFailure("The selected folder contains duplicate file paths.")
            }
        }
        return entries
    }

    private suspend fun extractWolfArchives(
        root: File,
        selected: List<ImportEntry>,
        copiedBytes: Long,
        onProgress: suspend (ImportProgress) -> Unit,
        archiveRoot: File? = null,
    ) {
        val source = archiveRoot ?: root
        val archives = selected.filter { it.relativePath.endsWith(".wolf", true) }
            .map { entry ->
                val file = resolveDestination(source, entry.relativePath)
                if (!Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                    throw ImportFailure("A WOLF archive is no longer available.")
                }
                file
            }
            .sortedBy { it.relativeTo(source).invariantSeparatorsPath.lowercase(Locale.ROOT) }
        if (archives.isEmpty()) return
        onProgress(ImportProgress(ImportPhase.DECRYPTING, 0L, 0L, 0L, 0L))

        val gameDat = listOf(
            File(root, "Game.dat"),
            File(root, "Data/BasicData/Game.dat"),
            File(root, "BasicData/Game.dat"),
        ).firstOrNull(File::isFile)
        val archiveKey = try {
            gameDat?.let { GameDat.parse(it.readBytes()).encryptionKey }.orEmpty()
        } catch (e: WolfFormatException) {
            throw ImportFailure("The WOLF game settings could not be read.", e)
        }

        data class Extraction(val archive: File, val reader: WolfArchiveReader, val entry: WolfArchiveReader.Entry, val path: String)
        val loose = selected.asSequence().filterNot { it.relativePath.endsWith(".wolf", true) }
            .map { it.relativePath.lowercase(Locale.ROOT) }.toSet()
        data class PathNode(val path: String, val directory: Boolean)
        val paths = mutableMapOf<String, PathNode>()
        fun registerPath(path: String, existing: Boolean): String {
            var actual = ""
            val segments = path.split('/')
            segments.forEachIndexed { index, segment ->
                val candidate = listOf(actual, segment).filter(String::isNotEmpty).joinToString("/")
                val key = candidate.lowercase(Locale.ROOT)
                val directory = index < segments.lastIndex
                val previous = paths[key]
                if (previous != null) {
                    if (previous.directory != directory || (existing && previous.path != candidate)) {
                        throw ImportFailure("The WOLF game contains conflicting file or directory paths.")
                    }
                    actual = previous.path
                } else {
                    paths[key] = PathNode(candidate, directory)
                    actual = candidate
                }
            }
            return actual
        }
        selected.forEach { registerPath(it.relativePath, existing = true) }
        val plannedPaths = HashSet<String>()
        val planned = mutableListOf<Extraction>()
        var total = 0L
        archives.forEach { file ->
            currentCoroutineContext().ensureActive()
            try {
                val reader = WolfArchiveReader(file, archiveKey)
                reader.entries().forEachIndexed { index, entry ->
                    if (index % 256 == 0) currentCoroutineContext().ensureActive()
                    val path = wolfExtractionPath(source, file, entry.path)
                    validateRelativePath(path)
                    if ('/' !in path && path.lowercase(Locale.ROOT) in GameFileIndex.RESERVED_FILE_NAMES) {
                        throw ImportFailure("The WOLF archive contains a reserved file path.")
                    }
                    if (path.endsWith(".wolf", ignoreCase = true)) {
                        throw ImportFailure("Nested WOLF archives are not supported.")
                    }
                    val normalized = path.lowercase(Locale.ROOT)
                    if (!plannedPaths.add(normalized)) {
                        throw ImportFailure("The WOLF archives contain duplicate file paths.")
                    }
                    if (normalized !in loose) {
                        val actualPath = registerPath(path, existing = false)
                        if (entry.size < 0 || entry.size > MAX_FILE_BYTES || entry.size > MAX_TOTAL_BYTES - total) {
                            throw ImportFailure("The WOLF archive exceeds the supported size.")
                        }
                        total += entry.size
                        planned.add(Extraction(file, reader, entry, actualPath))
                    }
                }
            } catch (e: WolfFormatException) {
                throw ImportFailure(
                    "Cannot read WOLF archive '${file.name}': ${e.message}",
                    e,
                )
            }
        }
        if (copiedBytes > MAX_TOTAL_BYTES - total) throw ImportFailure("Import exceeds the supported size.")
        var processedBytes = 0L
        var processedFiles = 0L
        val progressThrottle = ProgressThrottle()
        suspend fun report() = onProgress(
            ImportProgress(ImportPhase.DECRYPTING, processedBytes, total, processedFiles, planned.size.toLong()),
        )
        report()
        for (item in planned) {
            currentCoroutineContext().ensureActive()
            val bytes = try {
                item.reader.extract(item.entry)
            } catch (e: WolfFormatException) {
                throw ImportFailure("Cannot decrypt WOLF archive '${item.archive.name}': ${e.message}", e)
            }
            currentCoroutineContext().ensureActive()
            val destination = resolveDestination(root, item.path)
            val parent = requireNotNull(destination.parentFile)
            if (!parent.isDirectory && !parent.mkdirs()) {
                throw ImportFailure("Cannot create WOLF archive output directory.")
            }
            if (destination.exists()) throw ImportFailure("The WOLF archive contains a conflicting file path.")
            FileOutputStream(destination).use { output ->
                output.write(bytes)
                output.fd.sync()
            }
            processedBytes += bytes.size
            processedFiles++
            if (processedFiles == planned.size.toLong() || progressThrottle.shouldReport()) report()
        }
        if (archiveRoot == null) {
            archives.forEach { archive ->
                currentCoroutineContext().ensureActive()
                if (!archive.delete()) throw ImportFailure("Cannot remove the copied WOLF archive after extraction.")
            }
        }
    }

    private fun wolfExtractionPath(root: File, archive: File, entry: String): String {
        validateRelativePath(entry)
        val parent = archive.parentFile.relativeTo(root).invariantSeparatorsPath
            .takeUnless { it == "." }.orEmpty()
        val base = listOf(parent, archive.nameWithoutExtension).filter(String::isNotEmpty).joinToString("/")
        return when {
            entry.equals(base, true) || entry.startsWith("$base/", true) -> entry
            entry.equals(archive.nameWithoutExtension, true) ||
                entry.startsWith("${archive.nameWithoutExtension}/", true) ->
                listOf(parent, entry).filter(String::isNotEmpty).joinToString("/")
            else -> "$base/$entry"
        }
    }

    private fun validateRelativePath(path: String) {
        val segments = path.split('/')
        if (
            path.isBlank() || path.startsWith('/') || path.contains('\\') ||
            segments.size > MAX_DEPTH || segments.any { it.isBlank() || it == "." || it == ".." } ||
            segments.any { '/' in it || '\\' in it } ||
            path.equals(PrivateGameStore.METADATA_FILE, ignoreCase = true)
        ) {
            throw ImportFailure("The selected folder contains an unsafe file path.")
        }
    }

    private fun isReservedRootFile(entry: ImportEntry): Boolean =
        '/' !in entry.relativePath &&
                entry.relativePath.lowercase(Locale.ROOT) in GameFileIndex.RESERVED_FILE_NAMES

    private fun resolveDestination(staging: File, relativePath: String): File {
        val destination = File(staging, relativePath).canonicalFile
        val rootPath = staging.canonicalFile.toPath()
        if (!destination.toPath().startsWith(rootPath)) {
            throw ImportFailure("The selected folder contains an unsafe file path.")
        }
        return destination
    }

    private fun DetectedGame.toGameSummary(gameId: String) = GameSummary(
        id = gameId,
        title = title,
        engine = engine,
        backend = engine.defaultBackendId(),
        engineVersion = engineVersion,
        plugins = plugins,
        artworkRelativePath = artworkRelativePath,
        installedAtEpochMillis = now(),
    )

    internal fun File.asImportSource(): ImportSource = ImportSource {
        walkTopDown()
            .filter(File::isFile)
            .map { file ->
                ImportEntry(
                    relativePath = file.relativeTo(this).invariantSeparatorsPath,
                    size = file.length(),
                    open = file::inputStream,
                )
            }
            .toList()
    }

    private companion object {
        const val COPY_BUFFER_BYTES = 64 * 1024
        const val CONTROLLER_LAYOUT_FILE = "gamepad.json"
        const val MAX_DEPTH = 64
        const val MAX_FILE_BYTES = 2L * 1024 * 1024 * 1024
        const val MAX_TOTAL_BYTES = 16L * 1024 * 1024 * 1024
        const val MIN_EVB_IMAGE_BYTES = 1L * 1024 * 1024
        const val SCAN_PROGRESS_INTERVAL_NANOS = 200L * 1_000_000L
    }
}

private class ProgressThrottle(
    private val intervalNanos: Long = 150L * 1_000_000L,
) {
    private var lastReportNanos = System.nanoTime()

    fun shouldReport(): Boolean {
        val now = System.nanoTime()
        if (now - lastReportNanos < intervalNanos) return false
        lastReportNanos = now
        return true
    }
}