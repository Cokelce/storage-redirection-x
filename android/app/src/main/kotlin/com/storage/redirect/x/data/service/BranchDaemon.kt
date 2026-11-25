package com.storage.redirect.x.data.service

import android.content.ContentResolver
import android.net.Uri
import com.storage.redirect.x.util.Paths
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** The branch installs a fixed shell entry point instead of the upstream srx_logd CLI. */
object BranchDaemon {
    private const val CTL = "${Paths.MODULE_DIR}/bin/srxctl"
    const val AVAILABLE = "[ -r '$CTL' ]"

    suspend fun isAvailable(): Boolean = RootService.runCommand("$AVAILABLE && echo branch || true").stdout.trim() == "branch"

    internal enum class Action(val token: String) {
        STATUS("status"), START("start"), STOP("stop"), REMOUNT("remount-running"),
        HOST_STATUS("host-status"), DOCTOR("doctor"), CLEAR_MONITOR("clear-monitor"),
        RESET_STATS("reset-stats"), ENSURE_COLLECTORS("ensure-collectors")
    }

    internal fun command(action: Action): String = "/system/bin/sh '$CTL' ${action.token}"

    internal suspend fun execute(action: Action): CommandResult =
        RootService.runCommand("$AVAILABLE && timeout 110 ${command(action)}")
    // The archive can include paths, settings and crash traces. Stream it only to the
    // document explicitly chosen by the user; the root staging directory stays private.
    suspend fun exportDiagnosticArchive(resolver: ContentResolver, uri: Uri): Boolean = withContext(Dispatchers.IO) {
        val shell = """
            $AVAILABLE || exit 127
            umask 077
            dir=$(mktemp -d /data/local/tmp/srx_manager_diag.XXXXXXXX) || exit 1
            trap 'rm -rf "${'$'}dir"' EXIT
            timeout 190 /system/bin/sh '$CTL' diagnostic-archive "${'$'}dir/stage" "${'$'}dir/diagnostic.tar.gz" >&2 || exit $?
            [ -s "${'$'}dir/diagnostic.tar.gz" ] || exit 1
            cat "${'$'}dir/diagnostic.tar.gz"
        """.trimIndent()
        try {
            val process = ProcessBuilder("su", "-c", shell)
                .redirectError(java.io.File("/dev/null")).start()
            try {
                process.outputStream.close()
                val copied = process.inputStream.use { input ->
                    resolver.openOutputStream(uri, "w")?.use { output -> input.copyTo(output) } ?: 0L
                }
                process.waitFor() == 0 && copied > 0L
            } finally {
                process.destroy()
            }
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            false
        }
    }
}
