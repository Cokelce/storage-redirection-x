package com.storage.redirect.x.data.repository

import android.content.ContentResolver
import android.net.Uri
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.storage.redirect.x.BuildConfig
import com.storage.redirect.x.data.cache.AppPreferences
import com.storage.redirect.x.data.service.RootService
import com.storage.redirect.x.util.Logger
import com.storage.redirect.x.util.Paths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

data class BackupExportResult(
    val isSuccess: Boolean,
    val packageCount: Int,
)

data class RestoreResult(
    val isSuccess: Boolean,
    val restoredPackageCount: Int,
    val isLegacy: Boolean = false,
    val hasPreservedUiPreferences: Boolean = false,
)

class BackupRestoreRepository {
    suspend fun backupPackageConfigs(): BackupExportResult = operation(BackupExportResult(false, 0)) {
        val data = readSnapshot()
        val bytes = BackupArchive.encode(data, BuildConfig.VERSION_NAME)
        BackupFiles.publish(mapOf(CACHE_FILE to bytes))
        BackupExportResult(true, data.getAsJsonObject("apps").size())
    }

    suspend fun exportPackageConfigsZip(contentResolver: ContentResolver, outputUri: Uri): BackupExportResult =
        operation(BackupExportResult(false, 0)) {
            val data = readSnapshot()
            val bytes = BackupArchive.encode(data, BuildConfig.VERSION_NAME)
            BackupFiles.publish(mapOf(CACHE_FILE to bytes))
            val output = checkNotNull(contentResolver.openOutputStream(outputUri, "wt")) { "Cannot open backup destination" }
            output.use { BackupArchive.writeZip(it, bytes) }
            BackupExportResult(true, data.getAsJsonObject("apps").size())
        }

    suspend fun restorePackageConfigs(): RestoreResult = operation(RestoreResult(false, 0)) {
        val bytes = BackupFiles.readOptional("${Paths.CONFIG_DIR}/$CACHE_FILE")
            ?: BackupFiles.readOptional(Paths.APPS_CONFIG_BACKUP_FILE)
            ?: error("Local backup missing")
        restore(BackupArchive.decode(bytes), bytes)
    }

    suspend fun restorePackageConfigsFromUri(contentResolver: ContentResolver, inputUri: Uri): RestoreResult =
        operation(RestoreResult(false, 0)) {
            val input = checkNotNull(contentResolver.openInputStream(inputUri)) { "Cannot open backup source" }
            val (bytes, snapshot) = input.use { BackupArchive.read(it) }
            restore(snapshot, bytes)
        }

    private suspend fun readSnapshot(): JsonObject {
        val data = BackupFiles.readOptional("${Paths.CONFIG_DIR}/$EXTRA_FILE")?.let(BackupArchive::parseObject)
            ?: JsonObject()
        check(data.keySet().none { it in BackupArchive.sections }) { "Invalid backup metadata cache" }
        var remaining = BackupArchive.MAX_BYTES - BackupArchive.jsonBytes(data).size
        suspend fun read(path: String): ByteArray? = BackupFiles.readOptional(path, remaining)?.also { remaining -= it.size }
        for ((section, name) in configFiles) {
            if (section == "templates") continue
            read("${Paths.CONFIG_DIR}/$name")?.let { data.add(section, BackupArchive.parseObject(it)) }
        }
        val diskTemplates = read("${Paths.CONFIG_DIR}/${configFiles.getValue("templates")}")
            ?.let { requireNotNull(BackupArchive.parseObject(it).getAsJsonArray("templates")) }
        data.add("templates", diskTemplates ?: if (com.storage.redirect.x.data.service.BranchDaemon.isAvailable()) {
            // Initialize/migrate through the same repository as the template editor.
            TemplateRepository().loadInstallTemplates()
            read("${Paths.CONFIG_DIR}/${configFiles.getValue("templates")}")
                ?.let { requireNotNull(BackupArchive.parseObject(it).getAsJsonArray("templates")) } ?: JsonArray()
        } else combineTemplates(null))
        val apps = JsonObject()
        for (name in BackupFiles.listPackages()) {
            val bytes = checkNotNull(read(Paths.appConfigFile(name))) { "App configuration disappeared during backup" }
            apps.add(name, BackupArchive.parseObject(bytes))
        }
        data.add("apps", apps)
        return data
    }

    private fun combineTemplates(onDisk: JsonArray?): JsonArray {
        val legacy = AppPreferences.getString(TEMPLATE_PREF)
        require(legacy.length <= BackupArchive.MAX_BYTES) { "Android templates exceed backup limit" }
        val local = if (legacy.isBlank()) JsonArray() else {
            val root = BackupJson.parse(legacy)
            if (root.isJsonArray) root.asJsonArray else requireNotNull(root.asJsonObject.getAsJsonArray("templates"))
        }
        val byId = linkedMapOf<String, JsonObject>()
        for (source in listOfNotNull(onDisk, local)) {
            val seen = mutableSetOf<String>()
            for (raw in BackupArchive.convertTemplates(source)) {
                val template = raw.asJsonObject
                val id = template.get("id").asString
                check(seen.add(id)) { "Duplicate template ID" }
                val previous = byId.putIfAbsent(id, template)
                check(previous == null || BackupJson.storage(previous) == BackupJson.storage(template) ||
                    BackupJson.canonical(previous) == BackupJson.canonical(template)) {
                    "Android and WebUI templates with the same ID differ"
                }
            }
        }
        return JsonArray().apply { byId.values.forEach { add(it) } }
    }

    private suspend fun restore(snapshot: BackupArchive.Snapshot, original: ByteArray): RestoreResult {
        val data = snapshot.data
        val files = linkedMapOf(CACHE_FILE to original)
        for ((key, name) in configFiles) {
            val value = data.get(key) ?: continue
            files[name] = BackupArchive.jsonBytes(if (key == "templates") {
                JsonObject().apply { add("templates", value) }
            } else value)
        }
        val extra = JsonObject().apply {
            for ((key, value) in data.entrySet()) if (key !in BackupArchive.sections) add(key, value)
        }
        if (!snapshot.isLegacy) files[EXTRA_FILE] = BackupArchive.jsonBytes(extra)
        for ((name, config) in snapshot.apps.entrySet()) {
            files["apps/$name.json"] = BackupArchive.jsonBytes(config)
        }
        // 所有部分验证完成后才发布。旧包未携带的部分不覆盖。
        withContext(NonCancellable) {
            BackupFiles.publish(files, replaceApps = true)
            data.getAsJsonArray("templates")?.takeUnless {
                com.storage.redirect.x.data.service.BranchDaemon.isAvailable()
            }?.let { templates ->
                val document = JsonObject().apply {
                    addProperty("version", 1)
                    add("templates", templates)
                }
                AppPreferences.put(TEMPLATE_PREF, BackupJson.storage(document))
            }
        }
        return RestoreResult(true, snapshot.apps.size(), snapshot.isLegacy, extra.has("ui"))
    }

    private suspend fun <T> operation(failure: T, action: suspend () -> T): T = withContext(Dispatchers.IO) {
        operationMutex.withLock {
            try {
                if (RootService.isRootAvailable()) action() else failure
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Logger.error("Backup or restore failed", e)
                failure
            }
        }
    }

    private companion object {
        const val CACHE_FILE = ".manager-backup.json"
        const val EXTRA_FILE = ".backup-extra.json"
        const val TEMPLATE_PREF = "redirect_templates"
        val operationMutex = Mutex()
        val configFiles = mapOf(
            "global" to "global.json",
            "templates" to "templates.json",
            "monitor_filters" to "file_monitor_filters.json",
        )
    }
}
