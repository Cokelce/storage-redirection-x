package com.storage.redirect.x.data.repository

import com.storage.redirect.x.data.service.RootService
import com.storage.redirect.x.data.service.BranchDaemon
import com.storage.redirect.x.util.Paths

// 日志仓库：读取/清空运行日志
class LogRepository {

    // 文件修改时间缓存
    private var lastFileState: String? = null

    suspend fun canClear(): Boolean = !BranchDaemon.isAvailable()

    suspend fun load(lineCount: Int): String? {
        if (!RootService.isRootAvailable()) return null
        val result = RootService.runCommand(
            "if ${BranchDaemon.AVAILABLE}; then " +
                "{ for file in '${Paths.RUNNING_LOG}.2' '${Paths.RUNNING_LOG}.1' '${Paths.RUNNING_LOG}'; do " +
                "if [ -r \"\$file\" ]; then cat \"\$file\"; fi; done; } | tail -n ${lineCount.coerceIn(1, 10000)}; " +
                "else tail -n ${lineCount.coerceIn(1, 10000)} '${Paths.RUNNING_LOG}' 2>/dev/null; fi"
        )
        return if (result.isSuccess) result.stdout else null
    }

    suspend fun clear(): Boolean {
        if (!RootService.isRootAvailable() || !canClear()) return false
        return RootService.runCommand(
            "for binary in ${Paths.MODULE_DIR}/bin/*/srx_logd; do " +
                "[ -x \"\$binary\" ] || continue; " +
                "\"\$binary\" control clear-running || exit \$?; " +
                ": > ${Paths.RUNNING_LOG}; exit \$?; done; exit 1"
        ).isSuccess
    }

    // 检查日志文件是否发生变化（用于自动刷新）
    suspend fun hasLogFileChanged(): Boolean {
        val result = RootService.runCommand("stat -c '%i:%s:%y' '${Paths.RUNNING_LOG}' 2>/dev/null")
        if (!result.isSuccess) return false
        val state = result.stdout.trim()
        if (lastFileState == state) return false
        lastFileState = state
        return true
    }
}
