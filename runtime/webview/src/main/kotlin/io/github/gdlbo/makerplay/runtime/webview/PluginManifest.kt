package io.github.gdlbo.makerplay.runtime.webview

import io.github.gdlbo.makerplay.runtime.api.GamePlugin
import io.github.gdlbo.makerplay.vfs.GameFileSystem
import io.github.gdlbo.makerplay.vfs.VfsOpenResult
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull

internal class PluginManifest private constructor(
    private val script: String,
    private val start: Int,
    private val end: Int,
    private val entries: List<JsonObject>,
) {
    private val originalPlugins: List<GamePlugin> = entries.mapNotNull { entry ->
        val name = (entry["name"] as? JsonPrimitive)?.contentOrNull
            ?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
        val status = entry["status"]
        GamePlugin(
            name = name,
            enabled = if (status == null) false else {
                (status as? JsonPrimitive)?.takeUnless { it.isString }?.booleanOrNull
                    ?: throw IllegalArgumentException("Invalid plugin status")
            },
            description = (entry["description"] as? JsonPrimitive)?.contentOrNull.orEmpty(),
        )
    }
    val plugins: List<GamePlugin> = originalPlugins
        .groupBy { it.name }
        .let { groups ->
            val states = groups.mapValues { (_, group) ->
                val anyEnabled = group.any { it.enabled }
                anyEnabled to (anyEnabled && group.any { !it.enabled })
            }
            originalPlugins.map { plugin ->
                val (enabled, mixed) = states.getValue(plugin.name)
                plugin.copy(
                    enabled = enabled,
                    originalStatesDiffer = mixed,
                )
            }
        }

    fun rewrite(overrides: Map<String, Boolean>): ByteArray {
        val updated = entries.map { entry ->
            val name = (entry["name"] as? JsonPrimitive)?.contentOrNull
            val status = overrides[name]
            if (status == null) entry else JsonObject(entry + ("status" to JsonPrimitive(status)))
        }
        return (script.substring(0, start) + JsonArray(updated).toString() + script.substring(end + 1))
            .toByteArray(Charsets.UTF_8)
    }

    companion object {
        private const val MAX_BYTES = 2 * 1024 * 1024
        private val ASSIGNMENT = Regex("""(?:var|let|const)?\s*\${'$'}plugins\s*=""")

        fun read(fileSystem: GameFileSystem): PluginManifest? {
            return when (val result = fileSystem.open("js/plugins.js")) {
                VfsOpenResult.Missing -> null
                is VfsOpenResult.Found -> {
                    val bytes = result.stream.use { it.readNBytes(MAX_BYTES + 1) }
                    require(bytes.size <= MAX_BYTES) { "Plugin manifest is too large" }
                    parse(bytes.toString(Charsets.UTF_8))
                }
                else -> throw IllegalArgumentException("Plugin manifest is unavailable")
            }
        }

        fun parse(script: String): PluginManifest {
            val assignment = requireNotNull(ASSIGNMENT.find(script)) { "Unsupported plugin manifest" }
            val start = (assignment.range.last + 1 until script.length)
                .firstOrNull { !script[it].isWhitespace() }
                ?: throw IllegalArgumentException("Invalid plugin manifest")
            require(script[start] == '[') { "Unsupported plugin manifest" }
            var depth = 0
            var quoted = false
            var escaped = false
            var end = -1
            for (index in start until script.length) {
                val char = script[index]
                if (quoted) {
                    when {
                        escaped -> escaped = false
                        char == '\\' -> escaped = true
                        char == '"' -> quoted = false
                    }
                } else {
                    when (char) {
                        '"' -> quoted = true
                        '[' -> depth++
                        ']' -> if (--depth == 0) {
                            end = index
                            break
                        }
                    }
                }
            }
            require(end >= 0) { "Invalid plugin manifest" }
            val array = Json.parseToJsonElement(script.substring(start, end + 1)) as? JsonArray
                ?: throw IllegalArgumentException("Invalid plugin manifest")
            val entries = array.map { it as? JsonObject ?: throw IllegalArgumentException("Invalid plugin entry") }
            return PluginManifest(script, start, end, entries)
        }
    }
}
