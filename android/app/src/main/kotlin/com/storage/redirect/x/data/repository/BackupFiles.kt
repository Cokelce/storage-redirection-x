package com.storage.redirect.x.data.repository

import com.storage.redirect.x.data.repository.BackupArchive.readBounded
import com.storage.redirect.x.data.service.RootService
import com.storage.redirect.x.util.Logger
import com.storage.redirect.x.util.Paths
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.withContext

// 所有路径来自常量、已验证包名或同一文件系统中的私有 mktemp 目录。
internal object BackupFiles {
    private const val MISSING = 44
    private val stagePattern = Regex("[A-Za-z0-9]{8}")

    fun readOptional(path: String, limit: Int = BackupArchive.MAX_BYTES): ByteArray? {
        require(limit >= 0) { "Backup source exceeds size limit" }
        val file = quote(path)
        val process = ProcessBuilder("su", "-c",
            "if [ -L $file ]; then exit 1; elif [ ! -e $file ]; then exit $MISSING; fi; " +
                "[ -f $file ] && head -c ${limit + 1} $file 2>/dev/null")
            .redirectErrorStream(true).start()
        try {
            process.outputStream.close()
            val bytes = process.inputStream.use { it.readBounded(limit) }
            return when (process.waitFor()) {
                0 -> bytes
                MISSING -> null
                else -> error("Cannot read backup source: $path")
            }
        } finally {
            process.destroy()
        }
    }

    fun listPackages(): List<String> {
        val path = quote(Paths.APPS_CONFIG_DIR)
        val process = ProcessBuilder("su", "-c",
            "[ ! -L $path ] || exit 1; [ -e $path ] || exit 0; [ -d $path ] || exit 1; " +
                "for file in $path/*.json $path/.[!.]*.json $path/..?*.json; do " +
                "if [ -e \"\$file\" ] || [ -L \"\$file\" ]; then printf '%s\\0' \"\${file##*/}\"; fi; done")
            .redirectErrorStream(true).start()
        try {
            process.outputStream.close()
            val listing = BackupArchive.utf8(process.inputStream.use { it.readBounded(BackupArchive.MAX_APPS * 246) })
            check(process.waitFor() == 0) { "Cannot enumerate app configurations" }
            if (listing.isEmpty()) return emptyList()
            check(listing.endsWith('\u0000')) { "Invalid app configuration listing" }
            val names = listing.dropLast(1).split('\u0000').map { name ->
                check(name.endsWith(".json")) { "Invalid app configuration filename" }
                name.removeSuffix(".json").also { check(BackupArchive.isPackageName(it)) { "Invalid backup package name" } }
            }
            check(names.size <= BackupArchive.MAX_APPS && names.distinct().size == names.size) { "Invalid app configuration count" }
            return names.sorted()
        } finally {
            process.destroy()
        }
    }

    suspend fun publish(files: Map<String, ByteArray>, replaceApps: Boolean = false) {
        val config = quote(Paths.CONFIG_DIR)
        val prefix = "${Paths.CONFIG_DIR}/.backup-stage."
        val module = quote(Paths.MODULE_DIR)
        val result = RootService.runCommand(
            "[ -d $module ] && [ ! -L $module ] && [ ! -L $config ] && mkdir -p $config && mktemp -d ${quote(prefix + "XXXXXXXX")}",
        )
        val stage = result.stdout.trim()
        check(result.isSuccess && stage.startsWith(prefix) && stagePattern.matches(stage.removePrefix(prefix))) { "Cannot create backup stage" }
        val location = quote(stage)
        try {
            val appsSetup = if (replaceApps) " && mkdir -m 755 $location/new/apps" else ""
            check(RootService.runCommand("mkdir $location/new $location/old$appsSetup").isSuccess) { "Cannot prepare backup stage" }
            for ((name, bytes) in files) {
                write("$stage/new/$name", bytes, if (name.startsWith('.')) "600" else "644")
            }
            val names = files.keys.filterNot { it.startsWith("apps/") } + if (replaceApps) listOf("apps") else emptyList()
            commit(config, location, names)
        } finally {
            withContext(NonCancellable) {
                // 回滚若失败则保留 stage/old，以便人工恢复。
                if (!RootService.runCommand("[ -e $location/keep ] || rm -rf $location").isSuccess) {
                    Logger.warn("Cannot clean up backup stage")
                }
            }
        }
    }

    private suspend fun commit(config: String, stage: String, names: List<String>) {
        val namesArg = names.joinToString(" ", transform = ::quote)
        val script = """
            c=$config; s=$stage; moved=''; installed=''
            rollback() {
                ok=1
                for name in ${'$'}installed; do rm -rf "${'$'}c/${'$'}name" || ok=0; done
                for name in ${'$'}moved; do mv "${'$'}s/old/${'$'}name" "${'$'}c/${'$'}name" || ok=0; done
                if [ "${'$'}ok" = 1 ]; then rm -f "${'$'}s/keep"; fi
                exit 1
            }
            for name in $namesArg; do [ ! -L "${'$'}c/${'$'}name" ] || exit 1; done
            touch "${'$'}s/keep" || exit 1
            trap rollback HUP INT TERM
            for name in $namesArg; do
                if [ -e "${'$'}c/${'$'}name" ]; then
                    mv "${'$'}c/${'$'}name" "${'$'}s/old/${'$'}name" || rollback
                    moved="${'$'}moved ${'$'}name"
                fi
                mv "${'$'}s/new/${'$'}name" "${'$'}c/${'$'}name" || rollback
                installed="${'$'}installed ${'$'}name"
            done
            trap - HUP INT TERM
            rm -f "${'$'}s/keep"
        """.trimIndent()
        withContext(NonCancellable) {
            check(RootService.runCommand(script).isSuccess) { "Cannot publish backup snapshot" }
        }
    }

    private fun write(path: String, bytes: ByteArray, mode: String) {
        val file = quote(path)
        val process = ProcessBuilder("su", "-c", "umask 077; exec >/dev/null 2>&1; cat > $file && chmod $mode $file").start()
        try {
            process.outputStream.use { it.write(bytes) }
            check(process.waitFor() == 0) { "Cannot write backup stage" }
        } finally {
            process.destroy()
        }
    }

    private fun quote(value: String): String = "'" + value.replace("'", "'\\''") + "'"
}
