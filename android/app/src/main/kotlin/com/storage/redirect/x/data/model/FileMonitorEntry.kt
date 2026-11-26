package com.storage.redirect.x.data.model

import com.google.gson.JsonParser
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class FileMonitorEntry(
    val timestamp: String,
    val packageName: String,
    val caller: String,
    val opType: String,
    val path: String,
    val resultCode: Int? = null,
    val errorNo: Int? = null,
    val extra: String? = null,
    val sequence: Long = 0,
    val timeMillis: Long = 0,
    val lastTimeMillis: Long = timeMillis,
    val count: Long = 1,
    val bytes: Long = 0,
    val nativeResult: Long? = resultCode?.toLong(),
    val lostRecords: Long = 0,
    val processId: Int = 0,
    val uid: Int = 0,
    val identifyMethod: String = "",
    val recordKey: String = "v2:$sequence",
    val rawOperation: String = opType,
    val operationFilter: String = rawOperation,
    val eventRole: MonitorEventRole = MonitorEventRole.UNKNOWN,
    val source: String = "",
    val observer: String = "",
    val watchPackage: String = "",
    val backendPath: String = "",
    val requestPath: String = "",
    val correlationId: String = "",
    val identifyReliability: String = "",
    val callerUid: Int? = null,
    val callerPid: Int? = null,
    val callerStartTime: Long? = null,
    val callerBoundary: String = "",
    val nativeIdentity: String = "",
    val hasAmbiguousFields: Boolean = false,
    val isBranchRecord: Boolean = false,
    val observationMask: Long? = null,
) {
    val displayPath: String get() = when {
        path == PRIMARY_STORAGE_ROOT -> "/"
        path.startsWith("$PRIMARY_STORAGE_ROOT/") -> path.removePrefix(PRIMARY_STORAGE_ROOT)
        else -> path
    }

    // 调用方缺失时不把执行者或观察到的路径归属当作调用方。
    val actorIdentity: String get() = caller.takeUnless { it == "-" }.orEmpty()
    val observedIdentity: String
        get() = packageName.takeIf {
            eventRole == MonitorEventRole.OBSERVATION && actorIdentity.isEmpty() &&
                identifyMethod in OBSERVED_IDENTITY_METHODS && !hasAmbiguousFields
        }.orEmpty()
    val displayPackage: String get() = actorIdentity.ifBlank { observedIdentity.ifBlank { executorIdentity } }
    val executorIdentity: String get() = packageName.takeUnless { eventRole == MonitorEventRole.OBSERVATION }.orEmpty()
    val subjectPackage: String get() = actorIdentity
    val isSuccess: Boolean get() = resultState == MonitorResultState.SUCCESS
    val resultState: MonitorResultState
        get() = when {
            hasAmbiguousFields || nativeResult == null -> MonitorResultState.UNKNOWN
            nativeResult >= 0 -> MonitorResultState.SUCCESS
            else -> MonitorResultState.FAILED
        }
    val isUnattributedMediaMissingDelete: Boolean
        get() = eventRole == MonitorEventRole.REQUEST && executorIdentity in MEDIA_PROVIDER_PACKAGES &&
            actorIdentity.isBlank() && callerUid == null && callerPid == null &&
            actionType == MonitorActionType.DELETE && resultState == MonitorResultState.FAILED && errorNo == 2 &&
            (path.endsWith("/.nomedia") || path.contains("/.thumbnails/"))

    val hasCreateIntent: Boolean
        get() = !hasAmbiguousFields && operationFilter.endsWith(":create", ignoreCase = true)
    val creationKind: MonitorCreationKind?
        get() {
            if (eventRole == MonitorEventRole.OBSERVATION) {
                // 只有 IN_CREATE 是新增目录项的证据，移动和写入不是。
                if (observationMask?.and(0x100L) != 0x100L) return null
                return MonitorCreationKind.OBSERVED
            }
            return when {
                hasCreateIntent || (actionType == MonitorActionType.CREATE &&
                    resultState == MonitorResultState.FAILED) -> MonitorCreationKind.REQUEST
                actionType == MonitorActionType.CREATE -> MonitorCreationKind.RECORDED
                else -> null
            }
        }
    fun matchesAction(filter: MonitorActionType?): Boolean = when (filter) {
        null -> true
        MonitorActionType.CREATE -> creationKind != null
        MonitorActionType.OPEN -> creationKind == null && actionType == MonitorActionType.OPEN
        else -> filter == actionType
    }

    fun matchesSearch(query: String, appLabel: String): Boolean = query.isBlank() ||
        listOf(actorIdentity, observedIdentity, executorIdentity, nativeIdentity, path, backendPath, requestPath,
            rawOperation, operationFilter, source, observer, watchPackage, correlationId, appLabel,
            callerUid?.toString().orEmpty(), callerPid?.toString().orEmpty(), errorNo?.toString().orEmpty())
            .any { it.contains(query, ignoreCase = true) }

    val isDelegatedBySystemWriter: Boolean get() = identifyMethod == "binder_uid"
    val delegatedWriterType: MonitorWriterType
        get() = when {
            !isDelegatedBySystemWriter -> MonitorWriterType.NONE
            packageName == "com.android.providers.downloads" -> MonitorWriterType.DOWNLOAD
            packageName.contains("providers.media") -> MonitorWriterType.MEDIA
            else -> MonitorWriterType.SYSTEM
        }

    val actionType: MonitorActionType
        get() = when (opType) {
            "CREATE" -> MonitorActionType.CREATE
            "DELETE" -> MonitorActionType.DELETE
            "RENAME" -> MonitorActionType.RENAME
            "UPDATE" -> MonitorActionType.UPDATE
            "READ" -> MonitorActionType.READ
            "WRITE" -> MonitorActionType.WRITE
            "TRUNCATE" -> MonitorActionType.TRUNCATE
            "MMAP" -> MonitorActionType.MAP
            "SYNC" -> MonitorActionType.SYNC
            "OPEN" -> MonitorActionType.OPEN
            else -> MonitorActionType.OTHER
        }

    companion object {
        private const val PRIMARY_STORAGE_ROOT = "/storage/emulated/0"
        private val OBSERVED_IDENTITY_METHODS = setOf("owner_uid", "path_owner", "public_path_package")
        private val MEDIA_PROVIDER_PACKAGES = setOf(
            "com.android.providers.media", "com.android.providers.media.module", "com.google.android.providers.media.module",
        )
        private val TIME_FORMAT = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm:ss.SSS", Locale.ROOT)

        fun parse(line: String): FileMonitorEntry = parse(JsonParser.parseString(line).asJsonObject)

        internal fun parse(json: com.google.gson.JsonObject): FileMonitorEntry {
            require(json.get("version").asInt == 2)
            fun text(key: String) = json.get(key)?.takeUnless { it.isJsonNull }?.asString.orEmpty()
            fun number(key: String) = json.get(key)?.takeUnless { it.isJsonNull }?.asLong ?: 0L
            val time = number("time_ms")
            val result = json.get("result").asLong
            return FileMonitorEntry(
                timestamp = TIME_FORMAT.format(Instant.ofEpochMilli(time).atZone(ZoneId.systemDefault())),
                packageName = json.get("process").asString,
                caller = text("caller"),
                opType = json.get("operation").asString,
                path = json.get("path").asString,
                resultCode = result.coerceIn(Int.MIN_VALUE.toLong(), Int.MAX_VALUE.toLong()).toInt(),
                nativeResult = result,
                errorNo = number("errno").toInt(),
                extra = text("extra").ifBlank { null },
                identifyMethod = text("method"),
                sequence = number("sequence"),
                recordKey = "v2:${number("sequence")}",
                timeMillis = time,
                bytes = if (text("operation") in listOf("READ", "WRITE")) result.coerceAtLeast(0) else 0,
                lostRecords = number("lost"),
                processId = number("pid").toInt(),
                uid = number("uid").toInt(),
            )
        }
    }
}

enum class MonitorActionType { OPEN, CREATE, DELETE, RENAME, UPDATE, READ, WRITE, TRUNCATE, MAP, SYNC, OTHER }
enum class MonitorResultState { SUCCESS, FAILED, UNKNOWN }
enum class MonitorEventRole { REQUEST, OBSERVATION, UNKNOWN }
enum class MonitorCreationKind { REQUEST, OBSERVED, RECORDED }
enum class MonitorWriterType { NONE, MEDIA, DOWNLOAD, MTP, SYSTEM }
