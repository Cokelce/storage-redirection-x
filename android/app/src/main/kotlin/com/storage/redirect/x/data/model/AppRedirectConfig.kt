package com.storage.redirect.x.data.model

import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonElement

enum class DirectoryPolicyField(val jsonKey: String) {
    Mode("mapping_mode_only"),
    Sandbox("sandboxed_paths"),
    ReadOnly("read_only_paths"),
}

// 应用重定向配置
data class AppRedirectConfig(
    val packageName: String,
    val isEnabled: Boolean = true,
    val allowedRealPaths: List<String> = emptyList(),
    val pathMappings: List<StoragePathMapping> = emptyList(),
    val isMappingModeOnly: Boolean = false,
    val sandboxedPaths: List<String> = emptyList(),
    val readOnlyPaths: List<String> = emptyList(),
) {
    val isActive: Boolean get() = isEnabled

    // 序列化为 JSON（用于写入用户维度配置）
    fun toUserJson(): JsonObject {
        val obj = JsonObject()
        obj.addProperty("enabled", isEnabled)
        if (isMappingModeOnly) obj.addProperty(DirectoryPolicyField.Mode.jsonKey, true)
        for ((key, paths) in listOf(
            "allowed_real_paths" to allowedRealPaths,
            DirectoryPolicyField.Sandbox.jsonKey to sandboxedPaths,
            DirectoryPolicyField.ReadOnly.jsonKey to readOnlyPaths,
        )) {
            if (paths.isNotEmpty()) obj.add(key, JsonArray().apply { paths.forEach { add(it) } })
        }
        encodeMappings(pathMappings)?.let { obj.add("path_mappings", it) }
        return obj
    }

    companion object {
        // 从用户维度 JSON 解析
        fun fromUserJson(packageName: String, json: JsonObject): AppRedirectConfig {
            val isEnabled = booleanValue(json.get("enabled")) ?: true

            val allowedRealPaths = readPaths(json.get("allowed_real_paths")?.takeIf { it.isJsonArray })

            return AppRedirectConfig(
                packageName = packageName,
                isEnabled = isEnabled,
                allowedRealPaths = allowedRealPaths,
                pathMappings = readMappings(json.get("path_mappings")),
                isMappingModeOnly = booleanValue(json.get(DirectoryPolicyField.Mode.jsonKey)) ?: false,
                sandboxedPaths = readPaths(json.get(DirectoryPolicyField.Sandbox.jsonKey)),
                readOnlyPaths = readPaths(json.get(DirectoryPolicyField.ReadOnly.jsonKey)),
            )
        }

        internal fun readMappings(value: JsonElement?): List<StoragePathMapping> = when {
            value == null -> emptyList()
            value.isJsonObject -> value.asJsonObject.entrySet().mapNotNull { (request, target) ->
                stringValue(target)?.let { StoragePathMapping(request, it) }
            }
            value.isJsonArray -> value.asJsonArray.mapNotNull(::readMappingRow)
            else -> emptyList()
        }

        private fun readMappingRow(value: JsonElement): StoragePathMapping? {
            if (!value.isJsonObject) return null
            val row = value.asJsonObject
            val request = row.get("request_path")?.let(::stringValue) ?: return null
            val target = row.get("final_path")?.let(::stringValue) ?: return null
            return StoragePathMapping(request, target)
        }

        private fun encodeMappings(mappings: List<StoragePathMapping>, original: JsonElement? = null): JsonElement? {
            if (mappings.isEmpty()) return null
            if (original?.isJsonArray != true && mappings.distinctBy { it.requestPath }.size == mappings.size) {
                return JsonObject().apply { mappings.forEach { addProperty(it.requestPath, it.finalPath) } }
            }
            val originalRows = original?.takeIf { it.isJsonArray }?.asJsonArray.orEmptyRows()
                .groupBy(::readMappingRow).mapValues { (_, rows) -> ArrayDeque(rows) }
            return JsonArray().apply {
                mappings.forEach { mapping ->
                    add(originalRows[mapping]?.removeFirstOrNull() ?: JsonObject().apply {
                        addProperty("request_path", mapping.requestPath)
                        addProperty("final_path", mapping.finalPath)
                    })
                }
            }
        }

        // 无法识别的字段值不能用部分解析的列表覆盖。
        internal fun writeMappings(user: JsonObject, mappings: List<StoragePathMapping>): Boolean {
            val original = user.get("path_mappings")
            val previous = readMappings(original)
            if (mappings == previous) return true
            val originalCount = when {
                original == null -> 0
                original.isJsonArray -> original.asJsonArray.size()
                original.isJsonObject -> original.asJsonObject.size()
                else -> return false
            }
            if (originalCount != previous.size) return false
            val updated = encodeMappings(mappings, original)
            if (updated == null) user.remove("path_mappings") else user.add("path_mappings", updated)
            return true
        }

        private fun JsonArray?.orEmptyRows(): Iterable<JsonElement> = this ?: emptyList()

        private fun readPaths(value: JsonElement?): List<String> = when {
            value == null -> emptyList()
            value.isJsonArray -> value.asJsonArray.mapNotNull(::stringValue)
            else -> listOfNotNull(stringValue(value))
        }.map(String::trim).filter(String::isNotEmpty)

        private fun stringValue(value: JsonElement): String? =
            value.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

        private fun booleanValue(value: JsonElement?): Boolean? =
            value?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean
    }
}
