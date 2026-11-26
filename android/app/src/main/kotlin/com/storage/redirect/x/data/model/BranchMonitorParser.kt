package com.storage.redirect.x.data.model

import java.security.MessageDigest
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

internal data class BranchMonitorSnapshot(val entries: List<FileMonitorEntry>, val malformed: Int)

internal object BranchMonitorParser {
    fun parseSnapshot(raw: String): BranchMonitorSnapshot {
        val digest = MessageDigest.getInstance("SHA-256")
        val occurrences = HashMap<String, Int>()
        val entries = ArrayList<FileMonitorEntry>()
        var malformed = 0
        for (line in raw.lineSequence()) {
            if (line.isBlank()) continue
            val columns = line.split('|')
            val extras = HashMap<String, String>()
            var ambiguous = false
            for (field in columns.drop(5)) {
                val separator = field.indexOf('=')
                if (separator <= 0 || extras.putIfAbsent(field.substring(0, separator),
                        field.substring(separator + 1)) != null) ambiguous = true
            }
            ambiguous = ambiguous || extras["record_integrity"] == "ambiguous"
            if (!ambiguous && extras["op"] == "monitor_watch") continue
            val entry = parseEntry(columns, extras, ambiguous)
            if (entry == null) {
                malformed++
                continue
            }
            val fingerprint = digest.digest(line.toByteArray(Charsets.UTF_8)).toHexString()
            val ordinal = occurrences.getOrDefault(fingerprint, 0)
            occurrences[fingerprint] = ordinal + 1
            entries.add(entry.copy(recordKey = "branch:$fingerprint:$ordinal"))
        }
        return BranchMonitorSnapshot(entries.asReversed(), malformed)
    }

    private fun parseEntry(columns: List<String>, extras: Map<String, String>, ambiguous: Boolean): FileMonitorEntry? {
        if (columns.size < 5 || columns[0].isBlank() || columns[3].isBlank()) return null
        fun decode(value: String): String = if (extras["field_encoding"] == "percent") {
            value.replace("%7C", "|").replace("%0D", "\r").replace("%0A", "\n").replace("%25", "%")
        } else value
        fun trusted(key: String): String = if (ambiguous) "" else extras[key]?.let(::decode).orEmpty()
        fun identity(value: String) = decode(value).takeUnless { it == "-" }.orEmpty()

        val path = decode(columns[4]).removePrefix("file://")
        if (!path.startsWith('/') || '\u0000' in path) return null
        val tag = columns[3].uppercase(Locale.ROOT)
        val rawOp = trusted("op").ifBlank { columns[3] }
        val filterOp = trusted("op_filter").ifBlank { rawOp }
        val method = trusted("identify_method")
        val reliability = trusted("identify_reliability")
        val role = when (trusted("event_role")) {
            "request" -> MonitorEventRole.REQUEST
            "observation" -> MonitorEventRole.OBSERVATION
            "" -> when {
                ambiguous -> MonitorEventRole.UNKNOWN
                method in setOf("daemon_inotify", "media_provider_fallback") || rawOp == "inotify" ->
                    MonitorEventRole.OBSERVATION
                method in setOf("provider_open", "provider_mkdir", "saf_provider", "caller") -> MonitorEventRole.REQUEST
                else -> MonitorEventRole.UNKNOWN
            }
            else -> MonitorEventRole.UNKNOWN
        }
        val operation = normalizedOperation(tag, filterOp)
        val process = identity(columns[1])
        // 文件归属和监视目录都不足以证明实际调用方。
        val isAttributedObservation = role == MonitorEventRole.OBSERVATION &&
            method in PROVIDER_METHODS && reliability == "high" && trusted("correlation_id").isNotEmpty()
        val caller = if (ambiguous || (role == MonitorEventRole.OBSERVATION && !isAttributedObservation) ||
            method == "unknown" || reliability == "none" || trusted("caller_boundary").isNotEmpty()) ""
            else identity(columns[2])
        val result = trusted("ret").toLongOrNull()
        val time = runCatching {
            LocalDateTime.parse(columns[0].replace(' ', 'T'), DateTimeFormatter.ISO_LOCAL_DATE_TIME)
                .atZone(ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrNull() ?: return null
        return FileMonitorEntry(
            timestamp = columns[0], packageName = process, caller = caller, opType = operation,
            path = path, timeMillis = time, nativeResult = result,
            resultCode = result?.takeIf { it in Int.MIN_VALUE.toLong()..Int.MAX_VALUE.toLong() }?.toInt(),
            errorNo = trusted("errno").toIntOrNull(), identifyMethod = method,
            processId = trusted("pid").toIntOrNull() ?: 0,
            bytes = if (tag == "READ" || tag == "WRITE") result?.coerceAtLeast(0) ?: 0 else 0,
            rawOperation = rawOp, operationFilter = filterOp, eventRole = role,
            source = trusted("source"), observer = trusted("observer_package"), watchPackage = trusted("watch_package"),
            backendPath = trusted("backend"), requestPath = trusted("from"),
            correlationId = trusted("correlation_id"), identifyReliability = reliability,
            callerUid = trusted("caller_uid").toIntOrNull()?.takeIf { it >= 0 },
            callerPid = trusted("caller_pid").toIntOrNull()?.takeIf { it > 0 },
            callerStartTime = trusted("caller_start_time").toLongOrNull(), callerBoundary = trusted("caller_boundary"),
            nativeIdentity = trusted("native"), hasAmbiguousFields = ambiguous, isBranchRecord = true,
            observationMask = trusted("mask").takeIf { it.startsWith("0x") }?.drop(2)?.toLongOrNull(16),
        )
    }

    private fun normalizedOperation(tag: String, filterOp: String): String = when (tag) {
        "MKDIR", "MKDIRAT", "MKNOD", "MKNODAT", "CREAT", "FUSE_CREATE" -> "CREATE"
        "RMDIR", "UNLINK", "UNLINKAT" -> "DELETE"
        "ATTRIB", "CHMOD", "FCHMOD", "UTIMENS", "UTIMENSAT" -> "UPDATE"
        "RENAMEAT", "RENAMEAT2" -> "RENAME"
        "FTRUNCATE" -> "TRUNCATE"
        "FSYNC", "FDATASYNC" -> "SYNC"
        "OPEN", "OPENAT", "OPENAT2", "PROVIDER_OPEN" -> when {
            filterOp.endsWith(":read", ignoreCase = true) -> "READ"
            filterOp.endsWith(":write", ignoreCase = true) -> "WRITE"
            else -> "OPEN"
        }
        else -> tag
    }

    private val PROVIDER_METHODS = setOf("provider_open", "provider_mkdir", "saf_provider")
}
