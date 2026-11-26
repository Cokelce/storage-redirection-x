package com.storage.redirect.x.data.repository

import com.google.gson.GsonBuilder
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.storage.redirect.x.data.model.AppRedirectConfig
import com.storage.redirect.x.data.model.MappingEdit
import com.storage.redirect.x.data.model.PathValidationResult
import com.storage.redirect.x.data.model.RedirectConfig
import com.storage.redirect.x.data.model.RedirectTemplate
import com.storage.redirect.x.data.model.editMapping
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal enum class TemplateApplyStatus { Saved, MissingUser, UnsupportedRules, WriteFailed }

enum class TemplateApplyMode { Merge, Replace }

class TemplateRepository internal constructor(private val store: TemplateStore) {
    constructor() : this(TemplateStore())

    private val gson = GsonBuilder().serializeNulls().disableHtmlEscaping().setPrettyPrinting().create()

    suspend fun loadTemplates(): List<RedirectTemplate> = locked { snapshot().templates }

    suspend fun loadInstallTemplates(): List<RedirectTemplate> = locked {
        snapshot().takeIf { it.source !is TemplateSource.Local }?.templates.orEmpty()
    }

    internal suspend fun selectInstallTemplate(templateId: String, save: suspend () -> Boolean): Boolean = locked {
        if (templateId.isNotEmpty()) {
            val current = snapshot()
            if (current.source is TemplateSource.Local || current.templates.none { it.id == templateId }) {
                return@locked false
            }
        }
        save()
    }

    suspend fun saveTemplate(template: RedirectTemplate, expected: RedirectTemplate? = null): List<RedirectTemplate> = mutate {
        if (expected != null && none { it.id == expected.id && it.toJson() == expected.toJson() }) {
            throw IOException("Template changed since it was opened")
        }
        val normalized = template.normalized().copy(updatedAt = System.currentTimeMillis())
        filter { it.id != normalized.id } + normalized
    }

    suspend fun deleteTemplate(templateId: String): List<RedirectTemplate> = locked {
        val current = snapshot()
        if (current.source !is TemplateSource.Local && store.selectedTemplateId() == templateId) {
            throw IOException("Template is selected for new app installs")
        }
        persist(current, current.templates.filter { it.id != templateId })
    }

    suspend fun importTemplates(content: String): List<RedirectTemplate> = mutate {
        val incoming = RedirectTemplate.parseDocument(content)
        val ids = incoming.mapTo(hashSetOf()) { it.id }
        filterNot { it.id in ids } + incoming
    }

    suspend fun exportTemplates(portableUserId: Int): String = document(loadTemplates(), portableUserId)

    suspend fun templatesToBackupJson(): JsonArray = JsonArray().apply { loadTemplates().forEach { add(it.toJson()) } }

    suspend fun restoreTemplatesFromBackup(backupJson: JsonObject) {
        val array = backupJson.get("templates")?.takeIf { it.isJsonArray }?.asJsonArray ?: return
        mutate { RedirectTemplate.parseArray(array) }
    }

    private data class Snapshot(val source: TemplateSource, val templates: List<RedirectTemplate>)

    // 已有模块文件（包括空列表）优先；保留偏好仅供非 SRX-R 使用。
    private suspend fun snapshot(): Snapshot = when (val source = store.read()) {
        TemplateSource.Local -> Snapshot(source, readLegacy())
        is TemplateSource.Module -> Snapshot(source, RedirectTemplate.parseModuleDocument(source.content))
            .also { store.markModuleInitialized() }
        TemplateSource.Missing -> {
            // 初始化后不再迁移，避免模块文件删除后复活旧模板。
            val legacy = if (store.isModuleInitialized()) emptyList() else readLegacy()
            if (legacy.isEmpty()) Snapshot(source, emptyList()) else {
                val content = document(legacy)
                store.writeModule(null, content)
                store.markModuleInitialized()
                Snapshot(TemplateSource.Module(content), legacy)
            }
        }
    }

    private fun readLegacy(): List<RedirectTemplate> = store.readLegacy().let {
        if (it.isBlank()) emptyList() else RedirectTemplate.parseDocument(it)
    }

    private suspend fun mutate(change: List<RedirectTemplate>.() -> List<RedirectTemplate>): List<RedirectTemplate> = locked {
        val current = snapshot()
        persist(current, current.templates.change())
    }

    private suspend fun persist(current: Snapshot, templates: List<RedirectTemplate>): List<RedirectTemplate> {
        val sorted = templates.sortedBy { it.name.lowercase() }
        if (sorted == current.templates) return sorted
        val content = document(sorted)
        // 验证最终模块文档，避免公开写入入口破坏后续读取。
        RedirectTemplate.parseModuleDocument(content)
        when (val source = current.source) {
            TemplateSource.Local -> store.writeLegacy(content)
            else -> {
                store.writeModule((source as? TemplateSource.Module)?.content, content)
                store.markModuleInitialized()
            }
        }
        return sorted
    }

    private fun document(templates: List<RedirectTemplate>, portableUserId: Int? = null): String = gson.toJson(JsonObject().apply {
        add("templates", JsonArray().apply { templates.forEach { add(it.toJson(portableUserId ?: it.portableUserId)) } })
    }) + "\n"

    private suspend fun <T> locked(action: suspend () -> T): T = withContext(Dispatchers.IO) {
        templateMutex.withLock { action() }
    }

    companion object {
        private val templateMutex = Mutex()

        internal fun mergeUserProfile(
            json: JsonObject, source: JsonObject, packageName: String, userId: Int,
            mode: TemplateApplyMode, supportsBranch: Boolean, isSharedUid: Boolean, legacyPathsOnly: Boolean,
        ): TemplateApplyStatus {
            val usersValue = json.get("users")
            if (usersValue != null && !usersValue.isJsonObject) return TemplateApplyStatus.WriteFailed
            val users = usersValue?.asJsonObject ?: JsonObject()
            val key = userId.toString()
            val current = users.get(key)
            if (current != null && !current.isJsonObject) return TemplateApplyStatus.WriteFailed
            val profile = applyProfile(
                current?.asJsonObject ?: JsonObject(), source, packageName, userId, mode,
                supportsBranch, isSharedUid, legacyPathsOnly,
            ) ?: return TemplateApplyStatus.UnsupportedRules
            users.add(key, profile)
            json.add("users", users)
            return TemplateApplyStatus.Saved
        }

        // 使用原始用户对象，保留目标侧未参与模板的字段，不经过普通编辑器的白名单剪枝。
        internal fun applyProfile(
            current: JsonObject,
            source: JsonObject,
            packageName: String,
            userId: Int,
            mode: TemplateApplyMode,
            supportsBranch: Boolean,
            isSharedUid: Boolean,
            legacyPathsOnly: Boolean,
        ): JsonObject? {
            if (source.keySet().any { it !in RedirectTemplate.knownKeys }) return null
            val merge = mode == TemplateApplyMode.Merge
            val result = current.deepCopy()
            val enabled = source.booleanOrNull("enabled")
            val mappingOnly = source.booleanOrNull("mapping_mode_only")
            if ((source.has("enabled") && enabled == null) ||
                (source.has("mapping_mode_only") && mappingOnly == null)) return null
            if (!supportsBranch && (mappingOnly == true || RedirectTemplate.pathKeys.drop(1).any {
                    source.has(it) && source.paths(it)?.isNotEmpty() != false
                })) return null
            result.addProperty("enabled", enabled ?: true)
            if (!legacyPathsOnly && (mappingOnly != null || !merge)) {
                result.addProperty("mapping_mode_only", mappingOnly ?: false)
            }
            for (key in RedirectTemplate.pathKeys) {
                if (legacyPathsOnly && key != "allowed_real_paths") continue
                val incoming = source.paths(key) ?: return null
                if (incoming.any { !isSafeRulePath(key, it) }) return null
                if (merge && incoming.isEmpty()) continue
                val combined = if (merge) (current.paths(key) ?: return null) + incoming else incoming
                result.add(key, JsonArray().apply { combined.distinct().forEach { add(it) } })
            }
            if (!applyMappings(result, source, packageName, userId, merge, supportsBranch, isSharedUid)) return null
            return result
        }

        private fun applyMappings(
            result: JsonObject, source: JsonObject, packageName: String, userId: Int,
            merge: Boolean, supportsBranch: Boolean, isSharedUid: Boolean,
        ): Boolean {
            val raw = source.get("path_mappings")
            val incoming = AppRedirectConfig.readMappings(raw)
            if (raw != null && when {
                    raw.isJsonObject -> raw.asJsonObject.size() != incoming.size
                    raw.isJsonArray -> raw.asJsonArray.size() != incoming.size || raw.asJsonArray.any {
                        !it.isJsonObject || it.asJsonObject.keySet() != setOf("request_path", "final_path")
                    }
                    else -> true
                }) return false
            if (merge && incoming.isEmpty()) return true
            val existing = AppRedirectConfig.readMappings(result.get("path_mappings"))
            fun literalKey(rawPath: String) = rawPath.trim().split('/').filter(String::isNotEmpty).joinToString("/")
                .map { if (it in 'A'..'Z') it.lowercaseChar() else it }.joinToString("")
            val sources = incoming.mapTo(hashSetOf()) { literalKey(it.requestPath) }
            val retained = if (merge) existing.filterNot {
                !it.requestPath.trim().startsWith('/') && literalKey(it.requestPath) in sources
            } else emptyList()
            val combined = retained + incoming
            // 逐条用目标包和用户做现有边界校验，接受时仍保留原始路径文本和顺序。
            for ((index, mapping) in incoming.withIndex()) {
                if (listOf(mapping.requestPath, mapping.finalPath).any { path -> invalidPathText(path) }) return false
                if (editMapping(combined, retained.size + index, mapping.requestPath, mapping.finalPath,
                        packageName, userId, supportsBranch, isSharedUid) !is MappingEdit.Accepted) return false
            }
            return AppRedirectConfig.writeMappings(result, combined)
        }

        private fun isSafeRulePath(key: String, value: String): Boolean {
            if (invalidPathText(value)) return false
            return if (key == "allowed_real_paths" || key == "excluded_real_paths") {
                val valid = RedirectConfig.validateAllowedPath(value) as? PathValidationResult.Valid
                    ?: return false
                val normalized = valid.normalized
                val body = if (normalized.first() in "!^") normalized.drop(1) else normalized
                !body.startsWith('!') && !body.startsWith('^') &&
                    (!body.substringBefore('/').equals("Android", ignoreCase = true) ||
                        (body.split('/').getOrNull(1).equals("media", ignoreCase = true) &&
                            (key == "excluded_real_paths" || valid.normalized.first() in "!^")))
            } else RedirectConfig.normalizePolicyPath(value) != null
        }

        private fun invalidPathText(value: String): Boolean = value.any { it.isISOControl() || it == '\\' }

        private fun JsonObject.booleanOrNull(key: String): Boolean? =
            get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean

        internal fun readPaths(profile: JsonObject, key: String): List<String>? = profile.paths(key)

        private fun JsonObject.paths(key: String): List<String>? {
            val value = get(key) ?: return emptyList()
            return if (value.isJsonArray) value.asJsonArray.map { it.pathString() ?: return null }
            else if (key == "read_only_paths" || key == "sandboxed_paths") listOf(value.pathString() ?: return null)
            else null
        }

        private fun JsonElement.pathString(): String? =
            takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isString }?.asString
    }
}
