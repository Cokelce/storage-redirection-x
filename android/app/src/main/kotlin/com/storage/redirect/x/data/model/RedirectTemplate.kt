package com.storage.redirect.x.data.model

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.Strictness
import java.util.UUID

private val templateIdPattern = Regex("[A-Za-z0-9_.-]{1,80}")

// 无用户绑定的旧模板可继续应用于当前用户；WebUI 模板严格按 users 的键选取。
data class RedirectTemplate(
    val id: String = UUID.randomUUID().toString(),
    val name: String,
    val createdAt: Long = System.currentTimeMillis(),
    val updatedAt: Long = createdAt,
    val portableProfile: JsonObject? = JsonObject(),
    val scopedConfig: JsonObject? = null,
    val legacyPathsOnly: Boolean = false,
    val portableUserId: Int = 0,
) {
    val userIds: List<Int>
        get() = scopedConfig?.getAsJsonObject("users")?.keySet()?.map(String::toInt)?.sorted().orEmpty()

    fun profileFor(userId: Int): JsonObject? =
        (portableProfile ?: scopedConfig?.getAsJsonObject("users")?.getAsJsonObject(userId.toString()))?.deepCopy()

    fun withProfile(userId: Int, profile: JsonObject): RedirectTemplate {
        if (portableProfile != null) return copy(
            portableProfile = profile.deepCopy(), legacyPathsOnly = legacyPathsOnly && !hasIndependentPolicies(profile),
        )
        val config = requireNotNull(scopedConfig).deepCopy()
        require(userId in userIds)
        config.getAsJsonObject("users").add(userId.toString(), profile.deepCopy())
        return copy(scopedConfig = config)
    }

    fun normalized(): RedirectTemplate = copy(name = name.trim())

    fun toJson(portableUserId: Int = this.portableUserId): JsonObject = JsonObject().apply {
        addProperty("id", id)
        addProperty("name", name)
        addProperty("created_at", createdAt)
        addProperty("updated_at", updatedAt)
        val portable = portableProfile
        if (portable != null) {
            addProperty("android_portable_user", portableUserId)
            if (legacyPathsOnly) addProperty("android_legacy_paths_only", true)
        }
        add("config", scopedConfig?.deepCopy() ?: JsonObject().apply {
            add("users", JsonObject().apply { add(portableUserId.toString(), portable?.deepCopy() ?: JsonObject()) })
        })
    }

    companion object {
        private val parser = GsonBuilder().setStrictness(Strictness.STRICT).create()
        internal val pathKeys = listOf("allowed_real_paths", "excluded_real_paths", "sandboxed_paths", "read_only_paths")
        internal val knownKeys = pathKeys + listOf("enabled", "mapping_mode_only", "path_mappings")
        private fun hasIndependentPolicies(profile: JsonObject): Boolean =
            profile.has("mapping_mode_only") || pathKeys.drop(1).any(profile::has)

        fun scoped(name: String, userId: Int, profile: JsonObject): RedirectTemplate = RedirectTemplate(
            name = name.trim(),
            portableProfile = null,
            scopedConfig = JsonObject().apply {
                add("users", JsonObject().apply { add(userId.toString(), profile.deepCopy()) })
            },
        )

        fun fromJson(json: JsonObject): RedirectTemplate? {
            val id = json.string("id")?.takeIf(templateIdPattern::matches) ?: return null
            val name = json.string("name")?.trim()?.takeIf(String::isNotEmpty) ?: return null
            val createdAt = json.number("created_at") ?: 0L
            val updatedAt = json.number("updated_at") ?: createdAt
            val config = json.get("config") ?: json.get("app_config") ?: json.takeIf { it.has("users") }
            if (config == null) {
                val profile = JsonObject().apply { knownKeys.forEach { key -> json.get(key)?.let { add(key, it.deepCopy()) } } }
                val isLegacy = !hasIndependentPolicies(profile)
                return RedirectTemplate(id, name, createdAt, updatedAt, profile, legacyPathsOnly = isLegacy)
            }
            val root = config.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            val users = root.get("users")?.takeIf { it.isJsonObject }?.asJsonObject ?: return null
            if (users.size() == 0 || users.entrySet().any { (key, value) ->
                    key.toIntOrNull()?.takeIf { it >= 0 }?.toString() != key || !value.isJsonObject
                }) return null
            val portableUser = json.number("android_portable_user")?.toString()
            if (portableUser != null && users.size() == 1 && users.has(portableUser)) {
                val profile = users.getAsJsonObject(portableUser).deepCopy()
                val legacy = json.get("android_legacy_paths_only")?.takeIf {
                    it.isJsonPrimitive && it.asJsonPrimitive.isBoolean
                }?.asBoolean == true
                return RedirectTemplate(id, name, createdAt, updatedAt, profile,
                    legacyPathsOnly = legacy && !hasIndependentPolicies(profile), portableUserId = portableUser.toInt())
            }
            return RedirectTemplate(id, name, createdAt, updatedAt, null, root.deepCopy())
        }

        // 无法完整解析时让导入失败，不将坏文档当成空列表。
        fun parseDocument(content: String): List<RedirectTemplate> {
            val root = parser.fromJson(content, JsonElement::class.java) ?: throw JsonParseException("Empty template document")
            val array = when {
                root.isJsonArray -> root.asJsonArray
                root.isJsonObject -> root.asJsonObject.get("templates")?.takeIf { it.isJsonArray }?.asJsonArray
                else -> null
            } ?: throw JsonParseException("Missing templates array")
            return parseArray(array)
        }

        internal fun parseModuleDocument(content: String): List<RedirectTemplate> {
            val root = parser.fromJson(content, JsonElement::class.java)
            val array = root?.takeIf { it.isJsonObject }?.asJsonObject?.get("templates")
                ?.takeIf { it.isJsonArray }?.asJsonArray ?: throw JsonParseException("Missing module templates array")
            if (array.any { !it.isJsonObject || !it.asJsonObject.has("config") }) {
                throw JsonParseException("Missing module template config")
            }
            return parseArray(array)
        }

        internal fun parseArray(array: JsonArray): List<RedirectTemplate> {
            val templates = array.map { element ->
                element.takeIf { it.isJsonObject }?.asJsonObject?.let(::fromJson)
                    ?: throw JsonParseException("Invalid template")
            }
            if (templates.distinctBy { it.id }.size != templates.size) throw JsonParseException("Duplicate template IDs")
            return templates.sortedBy { it.name.lowercase() }
        }

        private fun JsonObject.string(key: String): String? =
            get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString

        private fun JsonObject.number(key: String): Long? =
            get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isNumber }?.asString?.toLongOrNull()
    }
}
