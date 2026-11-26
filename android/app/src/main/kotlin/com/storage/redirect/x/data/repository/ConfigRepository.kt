package com.storage.redirect.x.data.repository

import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.storage.redirect.x.BuildConfig
import com.storage.redirect.x.data.model.AppRedirectConfig
import com.storage.redirect.x.data.model.DirectoryPolicyField
import com.storage.redirect.x.data.model.RedirectConfig
import com.storage.redirect.x.data.service.BranchDaemon
import com.storage.redirect.x.data.service.MonitorService
import com.storage.redirect.x.data.service.RootService
import com.storage.redirect.x.util.Logger
import com.storage.redirect.x.util.Paths
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

private const val FILE_DUMP_MARKER = "@@SRX@@"

// 配置仓库：读取/写入全局配置和应用配置
class ConfigRepository {

    private val gson = GsonBuilder().setPrettyPrinting().create()

    // 加载完整配置
    suspend fun load(userId: Int): RedirectConfig {
        Logger.debug("Load config: userId=$userId")
        val globalConfig = readGlobalConfig()
        val appConfigs = readAllAppConfigs(userId)
        val redirectApps = appConfigs.filter { it.isEnabled }.map { it.packageName }

        Logger.debug("Load config done: redirected=${redirectApps.size}, total=${appConfigs.size}")
        return RedirectConfig(
            userId = userId,
            isFileMonitorEnabled = globalConfig.isFileMonitorEnabled,
            isFuseFixerEnabled = globalConfig.isFuseFixerEnabled,
            redirectApps = redirectApps,
            appConfigs = appConfigs,
        )
    }

    suspend fun loadPackages(userId: Int, packageNames: Collection<String>): RedirectConfig {
        val targetPackages = packageNames.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .toSortedSet()
        Logger.debug("Load partial config: userId=$userId, appCount=${targetPackages.size}")
        val globalConfig = readGlobalConfig()
        val appConfigs = targetPackages.mapNotNull { readAppConfig(it, userId) }
        val redirectApps = appConfigs.filter { it.isEnabled }.map { it.packageName }
        return RedirectConfig(
            userId = userId,
            isFileMonitorEnabled = globalConfig.isFileMonitorEnabled,
            isFuseFixerEnabled = globalConfig.isFuseFixerEnabled,
            redirectApps = redirectApps,
            appConfigs = appConfigs,
        )
    }

    // 保存完整配置
    suspend fun save(config: RedirectConfig): Boolean = withContext(Dispatchers.IO) {
        Logger.debug("Save config: userId=${config.userId}, appCount=${config.appConfigs.size}")
        if (!writeGlobalConfig(config.isFileMonitorEnabled, config.isFuseFixerEnabled)) {
            Logger.error("Save global config failed")
            return@withContext false
        }
        if (!ensureAppsConfigDir()) {
            Logger.error("Prepare app config directory failed")
            return@withContext false
        }

        for (appConfig in config.appConfigs) {
            if (!writeAppConfigFile(appConfig, config.userId)) {
                Logger.error("Save app config failed: ${appConfig.packageName}")
                return@withContext false
            }
        }
        Logger.debug("Config saved")
        true
    }

    // 仅保存受影响的应用配置，避免小改动触发整份配置重写
    suspend fun saveAppConfigs(
        config: RedirectConfig,
        packageNames: Collection<String>,
        policyField: DirectoryPolicyField? = null,
    ): Boolean =
        withContext(Dispatchers.IO) {
            val targetPackages = packageNames.asSequence()
                .map { it.trim() }
                .filter { it.isNotEmpty() }
                .toSortedSet()
            Logger.debug("Save partial app configs: userId=${config.userId}, appCount=${targetPackages.size}")
            if (targetPackages.isEmpty()) {
                return@withContext true
            }
            if (!ensureAppsConfigDir()) {
                Logger.error("Prepare app config directory failed")
                return@withContext false
            }

            for (packageName in targetPackages) {
                val appConfig = config.getAppConfig(packageName)
                if (appConfig == null) {
                    Logger.debug("App config missing, skip saving: $packageName")
                    continue
                }
                if (!writeAppConfigFile(appConfig, config.userId, policyField)) {
                    Logger.error("Save app config failed: $packageName")
                    return@withContext false
                }
            }
            Logger.debug("Partial app configs saved")
            // 不用默认用户范围，避免停止其他 Android 用户的同名应用。
            val restartPackages = targetPackages.filter {
                it != BuildConfig.APPLICATION_ID &&
                    it.all { c -> c.isLetterOrDigit() || c == '.' || c == '_' }
            }
            if (restartPackages.isNotEmpty()) {
                RootService.runCommand(restartPackages.joinToString("; ") {
                    "am force-stop --user ${config.userId} '$it'"
                })
            }
            true
        }

    suspend fun setFuseFixerEnabled(isEnabled: Boolean): Boolean =
        withContext(Dispatchers.IO) {
            writeGlobalConfig(isFuseFixerEnabled = isEnabled)
        }

    suspend fun readFuseFixerEnabled(): Boolean = readGlobalConfig().isFuseFixerEnabled

    // 保留其他用户；最后一个用户删除后，将文件移入备份目录。
    suspend fun deleteAppConfigs(userId: Int, packageNames: Collection<String>, backupDir: String): Boolean =
        withContext(Dispatchers.IO) {
            for (packageName in packageNames.toSortedSet()) {
                val path = Paths.appConfigFile(packageName)
                val content = RootService.readFile(path) ?: return@withContext false
                val json = try {
                    JsonParser.parseString(content).asJsonObject
                } catch (e: Exception) {
                    Logger.error("Parse app config failed: $packageName", e)
                    return@withContext false
                }
                val users = json.getAsJsonObject("users") ?: return@withContext false
                if (users.remove(userId.toString()) == null) continue
                if (users.size() == 0) {
                    if (!archiveAppConfigFiles(packageName, backupDir)) return@withContext false
                    continue
                }
                if (!writeAppConfigJson(packageName, json)) return@withContext false
            }
            RootService.forceStopPackages(packageNames)
            true
        }

    private suspend fun archiveAppConfigFiles(packageName: String, backupDir: String): Boolean {
        val path = Paths.appConfigFile(packageName)
        if (!RootService.runCommand("mv '$path' '$backupDir/$packageName.removed.json'").isSuccess) return false
        if (BranchDaemon.isAvailable()) return true
        val sharedPath = Paths.sharedAppConfigFile(packageName)
        return RootService.runCommand(
            "if [ -e '$sharedPath' ]; then mv '$sharedPath' '$backupDir/$packageName.shared.removed.json'; fi"
        ).isSuccess
    }

    suspend fun readFileMonitorEnabled(): Boolean = readGlobalConfig().isFileMonitorEnabled.also {
        publishMonitorEnabled(it)
    }

    suspend fun setFileMonitorEnabled(isEnabled: Boolean): Boolean = withContext(Dispatchers.IO) {
        writeGlobalConfig(isFileMonitorEnabled = isEnabled)
    }

    suspend fun readFileMonitorRetention(): Long = readGlobalConfig().fileMonitorRetentionSeconds

    suspend fun setFileMonitorRetention(seconds: Long): Boolean =
        withContext(Dispatchers.IO) {
            if (seconds !in MONITOR_RETENTION_OPTIONS) return@withContext false
            writeGlobalConfig(retentionSeconds = seconds)
        }

    suspend fun readAutoRedirectNewApps(): Boolean = readGlobalConfig().isAutoRedirectNewAppsEnabled

    suspend fun setAutoRedirectNewApps(isEnabled: Boolean): Boolean = withContext(Dispatchers.IO) {
        if (!BranchDaemon.isAvailable()) return@withContext false
        writeGlobalConfig(isAutoRedirectNewAppsEnabled = isEnabled)
    }

    // 读取全局配置，字段缺失时走保守默认
    private suspend fun readGlobalConfig(): GlobalConfig {
        val branch = BranchDaemon.isAvailable()
        val defaults = GlobalConfig(isFileMonitorEnabled = !branch, isFuseFixerEnabled = branch)
        val content = RootService.readFile(Paths.GLOBAL_CONFIG_FILE)
        if (content.isNullOrBlank()) return defaults
        return try {
            val json = JsonParser.parseString(content).asJsonObject
            GlobalConfig(
                isFileMonitorEnabled = readBoolean(json, "file_monitor_enabled") ?: defaults.isFileMonitorEnabled,
                isFuseFixerEnabled = readBoolean(json, if (branch) "fuse_fix_enabled" else "fuse_fixer_enabled")
                    ?: defaults.isFuseFixerEnabled,
                isAutoRedirectNewAppsEnabled = readBoolean(json, AUTO_REDIRECT_NEW_APPS_KEY) ?: false,
                fileMonitorRetentionSeconds =
                    json.get("file_monitor_retention_seconds")?.asLong?.takeIf { it >= 0 }
                        ?: 604800L,
            )
        } catch (_: Exception) {
            defaults
        }
    }

    private suspend fun readAllAppConfigs(userId: Int): List<AppRedirectConfig> {
        // 一次 awk 遍历全部配置，空目录不触发读取错误
        val result = RootService.runCommand(
            "set -- ${Paths.APPS_CONFIG_DIR}/*.json; [ -f \"\$1\" ] || exit 0; " +
                "awk 'FNR==1{print \"$FILE_DUMP_MARKER\" FILENAME}{print}' \"\$@\""
        )
        if (!result.isSuccess || result.stdout.isBlank()) return emptyList()
        return parseAppConfigDump(result.stdout, userId)
    }

    // 解析 awk 输出：@@SRX@@<路径> 行作条目分隔，其余为 json 原文
    private fun parseAppConfigDump(stdout: String, userId: Int): List<AppRedirectConfig> {
        val appConfigs = ArrayList<AppRedirectConfig>()
        val content = StringBuilder()
        var packageName: String? = null
        fun flush() {
            val name = packageName ?: return
            parseAppConfigContent(name, content.toString(), userId)?.let { appConfigs.add(it) }
            content.clear()
        }
        for (line in stdout.lineSequence()) {
            if (line.startsWith(FILE_DUMP_MARKER)) {
                flush()
                val fileName = line.removePrefix(FILE_DUMP_MARKER).substringAfterLast('/')
                packageName = fileName.removeSuffix(".json")
            } else {
                content.appendLine(line)
            }
        }
        flush()
        return appConfigs.sortedBy { it.packageName }
    }

    // 读取单个应用配置
    private suspend fun readAppConfig(packageName: String, userId: Int): AppRedirectConfig? {
        val path = Paths.appConfigFile(packageName)
        val content = RootService.readFile(path) ?: return null
        return parseAppConfigContent(packageName, content, userId)
    }

    private fun parseAppConfigContent(packageName: String, content: String, userId: Int): AppRedirectConfig? {
        if (content.isBlank()) return null
        return try {
            val json = JsonParser.parseString(content).asJsonObject
            val users = json.getAsJsonObject("users") ?: return null
            val userObj = users.getAsJsonObject(userId.toString()) ?: return null
            AppRedirectConfig.fromUserJson(packageName, userObj)
        } catch (e: Exception) {
            Logger.error("Parse app config failed: $packageName", e)
            null
        }
    }

    // 写入全局配置
    private suspend fun writeGlobalConfig(
        isFileMonitorEnabled: Boolean? = null,
        isFuseFixerEnabled: Boolean? = null,
        retentionSeconds: Long? = null,
        isAutoRedirectNewAppsEnabled: Boolean? = null,
    ): Boolean {
        return globalWriteMutex.withLock {
            if (!ensureConfigDir()) {
                return@withLock false
            }
            val branch = BranchDaemon.isAvailable()
            val existing = RootService.readFile(Paths.GLOBAL_CONFIG_FILE)
            val globalJson = try {
                updateGlobalConfig(
                    existing,
                    isFileMonitorEnabled,
                    isFuseFixerEnabled,
                    retentionSeconds,
                    branch,
                    isAutoRedirectNewAppsEnabled,
                )
            } catch (error: RuntimeException) {
                Logger.error("Parse global config failed", error)
                return@withLock false
            }
            val content = gson.toJson(globalJson) + "\n"
            val temporary = "${Paths.GLOBAL_CONFIG_FILE}.tmp"
            val isSaved =
                RootService.writeFile(temporary, content) &&
                    RootService.runCommand(
                            "chmod 644 '$temporary' && mv -f '$temporary' '${Paths.GLOBAL_CONFIG_FILE}'"
                        )
                        .isSuccess
            if (isSaved) {
                if (!branch) mirrorSharedFile(Paths.SHARED_CONFIG_DIR, Paths.SHARED_GLOBAL_CONFIG_FILE, content)
                if (isFileMonitorEnabled != null || retentionSeconds != null) {
                    val isApplied = MonitorService.reloadPolicy()
                    if (!isApplied) return@withLock false
                    publishMonitorEnabled(globalJson.get("file_monitor_enabled").asBoolean)
                }
            }
            isSaved
        }
    }

    // 确保配置目录存在
    private suspend fun ensureConfigDir(): Boolean {
        val result = RootService.runCommand("mkdir -p ${Paths.CONFIG_DIR}")
        return result.isSuccess
    }

    // 确保应用配置目录存在
    private suspend fun ensureAppsConfigDir(): Boolean {
        val result = RootService.runCommand("mkdir -p ${Paths.APPS_CONFIG_DIR}")
        return result.isSuccess
    }

    // 写入单个应用配置，保留其他用户的配置
    private suspend fun writeAppConfigFile(
        config: AppRedirectConfig,
        userId: Int,
        policyField: DirectoryPolicyField? = null,
    ): Boolean =
        appConfigWriteMutex.withLock {
            val path = Paths.appConfigFile(config.packageName)
            val read = RootService.runCommand("if [ -e '$path' ]; then cat '$path'; else exit 44; fi")
            val mergedJson = when (read.exitCode) {
                0 -> parseRuleFile(read.stdout) ?: return@withLock false
                44 -> JsonObject()
                else -> return@withLock false
            }
            if (!mergeUserRule(mergedJson, config, userId, policyField)) return@withLock false
            writeAppConfigJson(config.packageName, mergedJson)
        }

    private suspend fun writeAppConfigJson(packageName: String, json: JsonObject): Boolean {
        val path = Paths.appConfigFile(packageName)
        val content = gson.toJson(json) + "\n"
        val branch = BranchDaemon.isAvailable()
        val temporary = "$path.manager.tmp"
        val isSaved = RootService.writeFile(temporary, content) && RootService.runCommand(
            "chmod 644 '$temporary' && mv -f '$temporary' '$path'"
        ).isSuccess
        if (isSaved && !branch) {
            mirrorSharedFile(
                Paths.SHARED_APPS_CONFIG_DIR,
                Paths.sharedAppConfigFile(packageName),
                content,
            )
        }
        return isSaved
    }

    private suspend fun mirrorSharedFile(
        parentDir: String,
        path: String,
        content: String,
    ): Boolean {
        RootService.runCommand(
            "mkdir -p '$parentDir' && chmod 755 '${Paths.SHARED_CONFIG_DIR}' '$parentDir'"
        )
        val temporary = "$path.tmp"
        val isSaved =
            RootService.writeFile(temporary, content) &&
                RootService.runCommand(
                        "chmod 644 '$temporary' && (chcon u:object_r:shell_data_file:s0 '$temporary' 2>/dev/null || true) && mv -f '$temporary' '$path'"
                    )
                    .isSuccess
        if (!isSaved) Logger.warn("Mirror shared config failed: $path")

        return isSaved
    }

    private data class GlobalConfig(
        val isFileMonitorEnabled: Boolean = true,
        val isFuseFixerEnabled: Boolean = false,
        val fileMonitorRetentionSeconds: Long = 604800L,
        val isAutoRedirectNewAppsEnabled: Boolean = false,
    )

    companion object {
        private const val AUTO_REDIRECT_NEW_APPS_KEY = "auto_enable_redirect_for_new_apps"
        private val monitorEnabledState = MutableStateFlow<Boolean?>(null)
        val monitorEnabled = monitorEnabledState.asStateFlow()

        private val appConfigWriteMutex = Mutex()

        private fun parseRuleFile(content: String): JsonObject? = try {
            JsonParser.parseString(content).takeIf { it.isJsonObject }?.asJsonObject
        } catch (_: JsonParseException) {
            null
        }

        internal fun mergeUserRule(
            json: JsonObject,
            config: AppRedirectConfig,
            userId: Int,
            policyField: DirectoryPolicyField? = null,
        ): Boolean {
            val usersValue = json.get("users")
            if (usersValue != null && !usersValue.isJsonObject) return false
            val users = usersValue?.asJsonObject ?: JsonObject()
            val key = userId.toString()
            val userValue = users.get(key)
            if (userValue != null && !userValue.isJsonObject) return false
            val user = userValue?.asJsonObject ?: JsonObject()
            if (policyField == null && !AppRedirectConfig.writeMappings(user, config.pathMappings)) return false
            val previous = userValue?.let { AppRedirectConfig.fromUserJson(config.packageName, user).toUserJson() }
            val updated = config.toUserJson()
            // 旧编辑器不拥有独立策略字段，切换单个策略也不重写其它规则。
            val fields = if (policyField == null) listOf("enabled", "allowed_real_paths")
            else if (userValue == null) listOf("enabled", policyField.jsonKey)
            else listOf(policyField.jsonKey)
            fields.forEach { field ->
                val desired = updated.get(field)
                if (previous?.get(field) != desired) {
                    if (desired == null) user.remove(field) else user.add(field, desired)
                }
            }
            users.add(key, user)
            json.add("users", users)
            return true
        }

        fun publishMonitorEnabled(isEnabled: Boolean) {
            monitorEnabledState.value = isEnabled
        }

        private fun readBoolean(json: JsonObject, key: String): Boolean? =
            json.get(key)?.takeIf { it.isJsonPrimitive && it.asJsonPrimitive.isBoolean }?.asBoolean

        internal fun updateGlobalConfig(
            existing: String?,
            isMonitorEnabled: Boolean? = null,
            isFuseFixerEnabled: Boolean? = null,
            retentionSeconds: Long? = null,
            branch: Boolean = false,
            isAutoRedirectNewAppsEnabled: Boolean? = null,
        ): JsonObject {
            val json = if (existing.isNullOrBlank()) JsonObject() else JsonParser.parseString(existing).asJsonObject
            if (isMonitorEnabled != null || readBoolean(json, "file_monitor_enabled") == null) {
                json.addProperty("file_monitor_enabled", isMonitorEnabled ?: !branch)
            }
            val fuseKey = if (branch) "fuse_fix_enabled" else "fuse_fixer_enabled"
            if (isFuseFixerEnabled != null || readBoolean(json, fuseKey) == null) {
                json.addProperty(fuseKey, isFuseFixerEnabled ?: branch)
            }
            if (branch) json.addProperty("storage_backend_mode", "auto")
            if (retentionSeconds != null) json.addProperty("file_monitor_retention_seconds", retentionSeconds)
            if (isAutoRedirectNewAppsEnabled != null) {
                json.addProperty(AUTO_REDIRECT_NEW_APPS_KEY, isAutoRedirectNewAppsEnabled)
            }
            return json
        }

        private val globalWriteMutex = Mutex()
        val MONITOR_RETENTION_OPTIONS =
            listOf(3600L, 21600L, 86400L, 259200L, 604800L, 2592000L, 0L)
    }
}
