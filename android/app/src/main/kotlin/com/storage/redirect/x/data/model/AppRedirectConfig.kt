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
        if (pathMappings.isNotEmpty()) {
            val map = JsonObject()
            pathMappings.forEach { map.addProperty(it.requestPath, it.finalPath) }
            obj.add("path_mappings", map)
        }
        return obj
    }

    companion object {
        // 从用户维度 JSON 解析
        fun fromUserJson(packageName: String, json: JsonObject): AppRedirectConfig {
            val isEnabled = booleanValue(json.get("enabled")) ?: true

            val allowedRealPaths = readPaths(json.get("allowed_real_paths")?.takeIf { it.isJsonArray })

            val mappings = mutableListOf<StoragePathMapping>()
            val mappingsObj = json.get("path_mappings")
            if (mappingsObj != null && mappingsObj.isJsonObject) {
                mappingsObj.asJsonObject.entrySet().forEach { (key, value) ->
                    val requestPath = key.trim()
                    val finalPath = stringValue(value)?.trim() ?: return@forEach
                    if (requestPath.isNotEmpty() && finalPath.isNotEmpty()) {
                        mappings.add(StoragePathMapping(requestPath, finalPath))
                    }
                }
            }

            return AppRedirectConfig(
                packageName = packageName,
                isEnabled = isEnabled,
                allowedRealPaths = allowedRealPaths,
                pathMappings = mappings.sortedBy { it.requestPath },
                isMappingModeOnly = booleanValue(json.get(DirectoryPolicyField.Mode.jsonKey)) ?: false,
                sandboxedPaths = readPaths(json.get(DirectoryPolicyField.Sandbox.jsonKey)),
                readOnlyPaths = readPaths(json.get(DirectoryPolicyField.ReadOnly.jsonKey)),
            )
        }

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
