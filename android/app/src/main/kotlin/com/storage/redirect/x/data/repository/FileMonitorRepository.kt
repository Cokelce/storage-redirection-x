package com.storage.redirect.x.data.repository

import com.google.gson.JsonParser
import com.storage.redirect.x.data.model.BranchMonitorParser
import com.storage.redirect.x.data.model.FileMonitorEntry
import com.storage.redirect.x.data.service.BranchDaemon
import com.storage.redirect.x.data.service.MonitorService
import com.storage.redirect.x.data.service.RootService
import com.storage.redirect.x.util.Logger
import com.storage.redirect.x.util.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal const val BRANCH_MONITOR_LIMIT = 5000

internal sealed interface MonitorCursor {
    data class Upstream(val before: Long) : MonitorCursor
    data class Branch(val entries: List<FileMonitorEntry>, val offset: Int) : MonitorCursor
}

internal data class MonitorPage(
    val entries: List<FileMonitorEntry>,
    val next: MonitorCursor? = null,
    val lost: Long = 0,
    val writeErrors: Long = 0,
    val daemonUpdatedMs: Long? = null,
    val isMonitoringEnabled: Boolean? = null,
    val malformed: Int = 0,
    val isBranch: Boolean = false,
    val isHistoryTruncated: Boolean = false,
)

class FileMonitorRepository {
    internal suspend fun loadPage(cursor: MonitorCursor? = null, lineCount: Int = 500): MonitorPage? =
        withContext(Dispatchers.IO) {
            val limit = lineCount.coerceIn(1, 500)
            when (cursor) {
                is MonitorCursor.Branch -> branchPage(cursor.entries, cursor.offset, limit)
                is MonitorCursor.Upstream -> readUpstreamPage(cursor.before, limit)
                null -> if (BranchDaemon.isAvailable()) readBranchPage(limit) else readUpstreamPage(0L, limit)
            }
        }

    private suspend fun readBranchPage(lineCount: Int): MonitorPage? {
        val path = "${Paths.LOGS_DIR}/file_monitor.log"
        // 每个文件只读取末尾；任何读取错误必须保留退出状态，不由管道末端覆盖。
        val result = RootService.runCommand(
            "found=0; for f in '$path.2' '$path.1' '$path'; do " +
                "[ -e \"\$f\" ] || continue; found=1; " +
                "chunk=\$(tail -n ${BRANCH_MONITOR_LIMIT + 1} \"\$f\") || exit \$?; " +
                "[ -z \"\$chunk\" ] || printf '%s\\n' \"\$chunk\"; done; [ \"\$found\" -eq 1 ]"
        )
        if (!result.isSuccess) return null
        val lines = result.stdout.lineSequence().filter { it.isNotBlank() }.toList()
        val snapshot = BranchMonitorParser.parseSnapshot(lines.takeLast(BRANCH_MONITOR_LIMIT).joinToString("\n"))
        val config = RootService.readFile(Paths.GLOBAL_CONFIG_FILE)
        val enabled = parseOptionalConfig(config) {
            JsonParser.parseString(it).asJsonObject.get("file_monitor_enabled")
                ?.takeIf { value -> value.isJsonPrimitive && value.asJsonPrimitive.isBoolean }?.asBoolean
        }
        return branchPage(snapshot.entries, 0, lineCount).copy(
            isMonitoringEnabled = enabled,
            malformed = snapshot.malformed,
            isHistoryTruncated = lines.size > BRANCH_MONITOR_LIMIT,
        )
    }

    private fun <T> parseOptionalConfig(raw: String?, parse: (String) -> T): T? {
        if (raw.isNullOrBlank()) return null
        return try {
            parse(raw)
        } catch (error: RuntimeException) {
            Logger.warn("Could not read monitor configuration: ${error.javaClass.simpleName}")
            null
        }
    }

    private fun branchPage(entries: List<FileMonitorEntry>, offset: Int, limit: Int): MonitorPage {
        val end = (offset + limit).coerceAtMost(entries.size)
        return MonitorPage(entries.subList(offset, end), next =
            MonitorCursor.Branch(entries, end).takeIf { end < entries.size }, isBranch = true)
    }

    private suspend fun readUpstreamPage(before: Long, lineCount: Int): MonitorPage? {
        val result = MonitorService.query(before, lineCount)
        return if (result.isSuccess) parseUpstreamMonitorPage(result.stdout, before) else null
    }

    suspend fun loadEntries(lineCount: Int): List<FileMonitorEntry>? = loadPage(lineCount = lineCount)?.entries

    suspend fun clear(): Boolean = MonitorService.clear()
}

internal fun parseUpstreamMonitorPage(raw: String, before: Long): MonitorPage? {
    val lines = raw.lineSequence().filter { it.isNotBlank() }.iterator()
    if (!lines.hasNext()) return null
    try {
        val header = JsonParser.parseString(lines.next()).asJsonObject
        require(header.get("version").asInt == 2)
        val entries = ArrayList<FileMonitorEntry>()
        var malformed = 0
        var lastSeenSequence = before
        while (lines.hasNext()) {
            val line = lines.next()
            val sequence = runCatching { JsonParser.parseString(line).asJsonObject.get("sequence").asLong }.getOrNull()
            if (sequence == null || sequence <= 0 || (lastSeenSequence > 0 && sequence >= lastSeenSequence)) {
                malformed++
                continue
            }
            lastSeenSequence = sequence
            try {
                entries.add(FileMonitorEntry.parse(line))
            } catch (_: RuntimeException) {
                malformed++
            }
        }
        val hasMore = header.get("has_more").asBoolean
        if (hasMore && lastSeenSequence == before) return null
        return MonitorPage(
            entries = entries,
            next = MonitorCursor.Upstream(lastSeenSequence).takeIf { hasMore },
            lost = header.get("lost").asLong,
            writeErrors = header.get("write_errors").asLong,
            daemonUpdatedMs = header.get("updated_ms").asLong,
            isMonitoringEnabled = header.get("enabled").asBoolean,
            malformed = malformed,
        )
    } catch (error: RuntimeException) {
        Logger.error("Parse monitor page failed", error)
        return null
    }
}
