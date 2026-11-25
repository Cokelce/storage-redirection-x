package com.storage.redirect.x.data.repository

import com.storage.redirect.x.data.service.RootService
import com.storage.redirect.x.data.service.BranchDaemon
import com.storage.redirect.x.data.service.BranchDaemon.Action
import com.storage.redirect.x.ui.component.ModuleStatus
import com.storage.redirect.x.util.Paths

// 模块仓库：读取模块安装状态与运行统计信息
class ModuleRepository {

    suspend fun getModuleStatus(): ModuleStatus {
        if (!RootService.isRootAvailable()) return ModuleStatus.NOT_INSTALLED
        val script = """
            if [ -d /data/adb/modules_update/storage.redirect.x ]; then
                echo REBOOT_REQUIRED
            elif [ ! -d "${Paths.MODULE_DIR}" ]; then
                echo "NOT_INSTALLED"
            elif [ -f "${Paths.MODULE_DIR}/disable" ] || [ -f "${Paths.MODULE_DIR}/remove" ]; then
                echo "DISABLED"
            elif ${BranchDaemon.AVAILABLE}; then
                case "$( ${BranchDaemon.command(Action.STATUS)} )" in
                    enabled) if pidof srx_daemon >/dev/null 2>&1; then echo INSTALLED; else echo NOT_RUNNING; fi ;;
                    disabled) echo DISABLED ;;
                    reboot_required) echo REBOOT_REQUIRED ;;
                    *) echo NOT_RUNNING ;;
                esac
            elif pidof srx_logd >/dev/null 2>&1 || ( [ -f "${Paths.LOGS_DIR}/.logd.pid" ] && kill -0 "$(cat "${Paths.LOGS_DIR}/.logd.pid" 2>/dev/null)" 2>/dev/null ); then
                echo "INSTALLED"
            else
                echo "NOT_RUNNING"
            fi
        """.trimIndent()
        val result = RootService.runCommand(script)
        if (!result.isSuccess) return ModuleStatus.NOT_INSTALLED
        return when (result.stdout.trim()) {
            "INSTALLED" -> ModuleStatus.INSTALLED
            "DISABLED" -> ModuleStatus.DISABLED
            "NOT_RUNNING" -> ModuleStatus.NOT_RUNNING
            "REBOOT_REQUIRED" -> ModuleStatus.REBOOT_REQUIRED
            else -> ModuleStatus.NOT_INSTALLED
        }
    }

    suspend fun isModuleInstalled(): Boolean = getModuleStatus() == ModuleStatus.INSTALLED

    // 从 module.prop 解析已安装模块的版本号
    suspend fun getInstalledVersion(): String? {
        val content = RootService.readFile("${Paths.MODULE_DIR}/module.prop") ?: return null
        return content.lineSequence()
            .firstOrNull { it.startsWith("version=") }
            ?.substringAfter("version=")
            ?.trim()
            ?.ifEmpty { null }
    }

    suspend fun setRuntimeEnabled(enabled: Boolean): Boolean =
        BranchDaemon.execute(if (enabled) Action.START else Action.STOP).isSuccess

    suspend fun resetStats(): Boolean = BranchDaemon.execute(Action.RESET_STATS).isSuccess

    suspend fun hostStatus(): String? = BranchDaemon.execute(Action.HOST_STATUS).let {
        it.stdout.trim().takeIf { _ -> it.isSuccess }
    }

    suspend fun doctor(): String {
        val result = BranchDaemon.execute(Action.DOCTOR)
        // Doctor returns nonzero for unhealthy mounts; keep its output, not just the exit code.
        return "exit=${result.exitCode}\n" + listOf(result.stdout, result.stderr)
            .filter { it.isNotBlank() }.joinToString("\n").take(64_000)
    }

    suspend fun loadRedirectCount(): Long {
        val result = RootService.runCommand(
            "if ${BranchDaemon.AVAILABLE}; then cat /data/adb/storage.redirect.x/stats 2>/dev/null; " +
                "else cat ${Paths.MODULE_DIR}/stats 2>/dev/null || cat /data/adb/storage-redirect-x/stats 2>/dev/null; fi"
        )
        if (!result.isSuccess) return 0
        val text = result.stdout.trim()
        val fields = text.lineSequence().filter { '=' in it }
            .associate { it.substringBefore('=').trim() to it.substringAfter('=').trim() }
        return (if (fields.isEmpty()) text.toLongOrNull() else fields["runtime_activations"]
            ?.takeIf { fields["schema"] == "2" }?.toULongOrNull()
            ?.coerceAtMost(Long.MAX_VALUE.toULong())?.toLong())?.coerceAtLeast(0) ?: 0
    }
}
