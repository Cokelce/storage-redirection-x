package com.storage.redirect.x.data.repository

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.storage.redirect.x.data.service.BranchDaemon
import com.storage.redirect.x.data.service.CommandResult
import com.storage.redirect.x.data.service.RootService
import com.storage.redirect.x.util.Paths
import java.security.MessageDigest
import java.util.Locale

internal enum class MonitorFilterSaveResult { SAVED, CHANGED, FAILED }

internal data class MonitorCaptureFilters(val paths: List<String>, val operations: List<String>) {
    companion object {
        private val storageRoots = listOf("sdcard", "storage/emulated", "storage/self/primary", "data/media")
        private val defaultOperations = listOf(
            "open:read", "open*:read", "provider_open:read", "unlink*", "delete*", "rmdir*", "link*", "symlink*",
            "truncate*", "ftruncate*", "chmod*", "fchmod*", "utimens*", "futimens*", "attrib*",
        )
        private val legacyOperations = listOf(
            setOf("delete*", "open:read", "rename*", "unlink*"),
            (defaultOperations - "provider_open:read" + "rename*").toSet(),
        )
        internal const val MAX_RULES = 200

        fun defaults() = MonitorCaptureFilters(listOf("Android/data"), defaultOperations)

        fun fromConfig(json: JsonObject): MonitorCaptureFilters {
            fun read(key: String): List<String> {
                val field = json.get(key) ?: return emptyList()
                val values = if (field.isJsonArray) field.asJsonArray.toList() else listOf(field)
                return values.map {
                    require(it.isJsonPrimitive && it.asJsonPrimitive.isString) { "Invalid monitor filter list" }
                    it.asString
                }.filterNot(String::isBlank)
            }
            val pathValues = read("excluded_paths")
            val operationValues = read("excluded_operations")
            if (json.has("excluded_paths") && pathValues.isEmpty() &&
                !json.get("excluded_paths").isJsonArray &&
                !(json.get("excluded_paths").isJsonPrimitive && json.get("excluded_paths").asJsonPrimitive.isString)
            ) error("Invalid monitor path filters")
            if (json.has("excluded_operations") && operationValues.isEmpty() &&
                !json.get("excluded_operations").isJsonArray &&
                !(json.get("excluded_operations").isJsonPrimitive && json.get("excluded_operations").asJsonPrimitive.isString)
            ) error("Invalid monitor operation filters")
            require(pathValues.size <= MAX_RULES && operationValues.size <= MAX_RULES) { "Too many monitor filters" }
            if (pathValues.any { it.isBlank() } || operationValues.any { it.isBlank() }) error("Empty monitor filter")
            val paths = pathValues.map { normalizePath(it, isLegacy = true) ?: error("Invalid monitor path filter") }
                .distinctBy { it.lowercase(Locale.ROOT) }.sorted()
            val operations = operationValues.map { normalizeOperation(it) ?: error("Invalid monitor operation filter") }
                .distinct().sorted()
            return MonitorCaptureFilters(paths, if (operations.toSet() in legacyOperations) defaultOperations else operations)
        }

        fun normalizePath(raw: String, isLegacy: Boolean = false): String? {
            val input = raw.trim().replace('\\', '/')
            if (!isSafePattern(input) || (!isLegacy && input.startsWith('/'))) return null
            val segments = input.split('/').filter(String::isNotEmpty)
            val value = segments.joinToString("/")
            if (value.isEmpty() || value.startsWith('!') || segments.any { it == "." || it == ".." }) return null
            if (value.any { it in "<>:\"|" }) return null
            val lower = value.lowercase(Locale.ROOT)
            return value.takeUnless { storageRoots.any { root -> lower == root || lower.startsWith("$root/") } }
        }

        fun normalizeOperation(raw: String): String? = raw.trim().lowercase(Locale.ROOT)
            .takeIf { isSafePattern(it) && '/' !in it && '\\' !in it }

        private fun isSafePattern(value: String): Boolean = value.isNotEmpty() &&
            value.none { it < ' ' || it == '\u007f' } && value.toByteArray(Charsets.UTF_8).size <= 512
    }
}

internal data class MonitorFilterSnapshot(
    val revision: String?,
    val filters: MonitorCaptureFilters,
    val document: JsonObject,
)

internal class MonitorFilterStore(
    private val command: suspend (String, String?) -> CommandResult = RootService::runCommand,
) {
    suspend fun read(): MonitorFilterSnapshot? {
        val result = command("""
            ${BranchDaemon.AVAILABLE} || exit 1
            [ -d '$DIRECTORY' ] && [ ! -L '$DIRECTORY' ] || exit 1
            [ ! -L '$FILE' ] || exit 1
            if [ -e '$FILE' ]; then
                [ -f '$FILE' ] || exit 1
                printf 'present\n'
                head -c ${MAX_BYTES + 1} '$FILE'
            else
                printf 'missing\n'
            fi
        """.trimIndent(), null)
        if (!result.isSuccess) return null
        return when (result.stdout.substringBefore('\n')) {
            "missing" -> MonitorFilterSnapshot(null, MonitorCaptureFilters.defaults(), JsonObject())
            "present" -> parseSnapshot(result.stdout.substringAfter('\n'))
            else -> null
        }
    }

    private fun parseSnapshot(raw: String): MonitorFilterSnapshot? {
        val bytes = raw.toByteArray(Charsets.UTF_8)
        if (bytes.size > MAX_BYTES) return null
        return try {
            val document = BackupJson.parse(raw).asJsonObject
            MonitorFilterSnapshot(
                MessageDigest.getInstance("SHA-256").digest(bytes).toHexString(),
                MonitorCaptureFilters.fromConfig(document),
                document,
            )
        } catch (_: RuntimeException) {
            null
        }
    }

    suspend fun save(snapshot: MonitorFilterSnapshot, filters: MonitorCaptureFilters): MonitorFilterSaveResult {
        if (filters == snapshot.filters) return MonitorFilterSaveResult.SAVED
        val content = buildDocument(snapshot, filters)
        if (content.toByteArray(Charsets.UTF_8).size > MAX_BYTES) return MonitorFilterSaveResult.FAILED
        val revision = snapshot.revision
        // 先在同目录写完整内容，再核对编辑时读取的版本并原子发布。
        val publish = if (revision == null) {
            """
                [ ! -e '$FILE' ] && [ ! -L '$FILE' ] || exit $CONFLICT
                ln -T "${'$'}tmp" '$FILE' || {
                    [ ! -e '$FILE' ] && [ ! -L '$FILE' ] || exit $CONFLICT
                    exit 1
                }
            """.trimIndent()
        } else {
            require(revision.length == 64 && revision.all { it in '0'..'9' || it in 'a'..'f' })
            """
                [ -f '$FILE' ] && [ ! -L '$FILE' ] || exit $CONFLICT
                current=$(sha256sum '$FILE') || exit 1
                [ "${'$'}{current%% *}" = '$revision' ] || exit $CONFLICT
                mv -fT "${'$'}tmp" '$FILE'
            """.trimIndent()
        }
        val result = command("""
            ${BranchDaemon.AVAILABLE} || exit 1
            [ -d '$DIRECTORY' ] && [ ! -L '$DIRECTORY' ] || exit 1
            umask 077
            tmp=$(mktemp '$DIRECTORY/.monitor-filters.manager.XXXXXX') || exit 1
            trap 'rm -f "${'$'}tmp"' EXIT
            cat > "${'$'}tmp" && chmod 644 "${'$'}tmp" || exit 1
            $publish
        """.trimIndent(), content)
        return when (result.exitCode) {
            0 -> MonitorFilterSaveResult.SAVED
            CONFLICT -> MonitorFilterSaveResult.CHANGED
            else -> MonitorFilterSaveResult.FAILED
        }
    }

    private fun buildDocument(snapshot: MonitorFilterSnapshot, filters: MonitorCaptureFilters): String {
        val document = snapshot.document.deepCopy()
        if (snapshot.revision == null || snapshot.document.has("excluded_paths") && filters.paths != snapshot.filters.paths ||
            !snapshot.document.has("excluded_paths") && filters.paths != MonitorCaptureFilters.defaults().paths) {
            document.add("excluded_paths", JsonArray().apply { filters.paths.forEach { add(it) } })
        }
        if (snapshot.revision == null || snapshot.document.has("excluded_operations") && filters.operations != snapshot.filters.operations ||
            !snapshot.document.has("excluded_operations") && filters.operations != MonitorCaptureFilters.defaults().operations) {
            document.add("excluded_operations", JsonArray().apply { filters.operations.forEach { add(it) } })
        }
        return BackupJson.storage(document) + "\n"
    }

    private companion object {
        const val DIRECTORY = Paths.CONFIG_DIR
        const val FILE = "$DIRECTORY/file_monitor_filters.json"
        const val MAX_BYTES = 1024 * 1024
        const val CONFLICT = 73
    }
}

internal fun parseMonitorRuleLines(raw: String, current: List<String>, normalize: (String) -> String?): List<String>? {
    // Completely untouched input preserves older valid rules instead of silently rewriting them.
    if (raw == current.joinToString("\n")) return current
    val rules = LinkedHashSet<String>()
    for (line in raw.lineSequence()) {
        if (line.isBlank()) continue
        val rule = normalize(line) ?: return null
        if (rules.none { it.equals(rule, ignoreCase = true) }) rules.add(rule)
        if (rules.size > MonitorCaptureFilters.MAX_RULES) return null
    }
    return rules.toList().sorted()
}
