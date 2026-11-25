package com.storage.redirect.x.data.repository

import com.google.gson.JsonParser
import com.storage.redirect.x.data.model.FileMonitorEntry
import com.storage.redirect.x.data.service.MonitorService
import com.storage.redirect.x.data.service.BranchDaemon
import com.storage.redirect.x.data.service.RootService
import com.storage.redirect.x.util.Paths
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import com.storage.redirect.x.util.Logger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class MonitorPage(
    val entries: List<FileMonitorEntry> = emptyList(),
    val hasMore: Boolean = false,
    val lost: Long = 0,
    val writeErrors: Long = 0,
    val daemonUpdatedMs: Long = 0,
    val isMonitoringEnabled: Boolean = true,
    val hasDaemonHeartbeat: Boolean = true,
)

class FileMonitorRepository {
    // 游标按原始记录递进，列表合并不改变数据库中的记录。
    suspend fun loadPage(before: Long = 0, lineCount: Int = 500): MonitorPage? =
        withContext(Dispatchers.IO) { readPage(before, lineCount.coerceIn(1, 500)) }

    // Keep one bounded, newest-first snapshot per view refresh: appends and log rotation
    // cannot shift the indices of pages the user is already scrolling through.
    private var snapshot: List<FileMonitorEntry> = emptyList()
    private var snapshotEnabled = false

    private suspend fun readBranchPage(before: Long, lineCount: Int): MonitorPage? {
        if (before == 0L) {
            val path = "${Paths.LOGS_DIR}/file_monitor.log"
            val result = RootService.runCommand(
                "{ for f in '$path.2' '$path.1' '$path'; do " +
                    "if [ -r \"\$f\" ]; then cat \"\$f\"; fi; done; } | tail -n 5000"
            )
            if (!result.isSuccess) return null
            snapshot = result.stdout.lineSequence().mapNotNull(::parseBranchLine).toList().asReversed()
                .mapIndexed { index, entry -> entry.copy(sequence = index.toLong() + 1) }
            snapshotEnabled = ConfigRepository().readFileMonitorEnabled()
        }
        val start = before.coerceIn(0, snapshot.size.toLong()).toInt()
        val end = (start + lineCount).coerceAtMost(snapshot.size)
        return MonitorPage(snapshot.subList(start, end), end < snapshot.size,
            isMonitoringEnabled = snapshotEnabled, hasDaemonHeartbeat = false)
    }

    private fun parseBranchLine(line: String): FileMonitorEntry? {
        val parts = line.split('|')
        if (parts.size < 5) return null
        val pairs = parts.drop(5).filter { '=' in it }
        val fields = pairs.associate { it.substringBefore('=') to it.substringAfter('=') }
        if (fields["op"] == "monitor_watch") return null
        val ambiguous = fields.size != pairs.size || fields["record_integrity"] == "ambiguous"
        fun decode(value: String): String = if (fields["field_encoding"] == "percent") {
            value.replace("%7C", "|").replace("%0D", "\r").replace("%0A", "\n").replace("%25", "%")
        } else value
        val method = if (ambiguous) "unknown" else fields["identify_method"].orEmpty()
        val caller = if (ambiguous) "" else decode(parts[2]).takeUnless { it == "-" }.orEmpty()
        val result = if (ambiguous) null else fields["ret"]?.toLongOrNull()
        val time = runCatching {
            val stamp = parts[0].replace(' ', 'T')
            LocalDateTime.parse(stamp, DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrDefault(0L)
        val operation = when (val tag = parts[3].uppercase(java.util.Locale.ROOT)) {
            "MKDIR", "MKNOD" -> "CREATE"
            "RMDIR", "UNLINK" -> "DELETE"
            else -> tag
        }
        val path = decode(parts[4])
        if (!path.startsWith('/')) return null
        return FileMonitorEntry(
            timestamp = parts[0], packageName = decode(parts[1]), caller = caller, opType = operation,
            path = path, timeMillis = time, nativeResult = result,
            resultCode = result?.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt(),
            errorNo = fields["errno"]?.toIntOrNull(), identifyMethod = method,
            processId = fields["pid"]?.toIntOrNull() ?: 0,
            uid = fields["caller_uid"]?.toIntOrNull() ?: 0,
            extra = fields["from"]?.let(::decode),
            bytes = if (operation == "READ" || operation == "WRITE") result?.coerceAtLeast(0) ?: 0 else 0,
        )
    }

    private suspend fun readPage(before: Long, lineCount: Int): MonitorPage? {
        if (BranchDaemon.isAvailable()) return readBranchPage(before, lineCount)
        val result = MonitorService.query(before.coerceAtLeast(0), lineCount)
        if (!result.isSuccess) return null
        return try {
            val lines = result.stdout.lineSequence().filter { it.isNotBlank() }.toList()
            val header = JsonParser.parseString(lines.firstOrNull()).asJsonObject
            require(header.get("version").asInt == 2)
            fun number(key: String) = header.get(key).asLong
            MonitorPage(
                entries = lines.drop(1).map(FileMonitorEntry::parse),
                hasMore = header.get("has_more").asBoolean,
                lost = number("lost"),
                writeErrors = number("write_errors"),
                daemonUpdatedMs = number("updated_ms"),
                isMonitoringEnabled = header.get("enabled").asBoolean,
            )
        } catch (error: RuntimeException) {
            Logger.error("Parse monitor page failed", error)
            null
        }
    }

    suspend fun loadEntries(lineCount: Int): List<FileMonitorEntry>? = loadPage(lineCount = lineCount)?.entries

    suspend fun clear(): Boolean = MonitorService.clear()
}
