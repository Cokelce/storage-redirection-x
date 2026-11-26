package com.storage.redirect.x.data.provider

import java.text.SimpleDateFormat
import java.util.Locale

private val packageNamePattern = Regex("[A-Za-z0-9_]+(?:\\.[A-Za-z0-9_]+)*")
private val userPattern = Regex("^\\s*UserInfo\\{(\\d+):(.*):[0-9A-Fa-f]+\\}.*$")
private val packageHeader = Regex("  Package \\[([^]]+)] .*:")
private val userHeader = Regex("    User (\\d+):(?: (.*))?")
private val installedFlag = Regex("(?:^|\\s)installed=true(?:\\s|$)")

internal const val SYSTEM_PACKAGES_MARKER = "@@SRX_SYSTEM@@"

internal fun parseAppListUsers(output: String): Map<Int, String> =
    output.lineSequence().mapNotNull { line ->
        val match = userPattern.matchEntire(line) ?: return@mapNotNull null
        val id = match.groupValues[1].toIntOrNull() ?: return@mapNotNull null
        id to match.groupValues[2]
    }.toMap()

internal data class InstalledPackagePath(val packageName: String, val apkPath: String, val isSystem: Boolean)

internal fun parseInstalledPackagePaths(output: String): List<InstalledPackagePath> {
    val (all, system) = output.split(SYSTEM_PACKAGES_MARKER, limit = 2).takeIf { it.size == 2 }
        ?: throw java.io.IOException("Missing system-package section")
    val systemPackages = system.lineSequence().map { it.trim() }.filter { it.startsWith("package:") }
        .map { it.removePrefix("package:") }.toHashSet()
    return all.lineSequence().mapNotNull { line ->
        val entry = line.trim()
        if (!entry.startsWith("package:/")) return@mapNotNull null
        val separator = entry.lastIndexOf('=')
        if (separator <= "package:".length) return@mapNotNull null
        val packageName = entry.substring(separator + 1)
        if (!packageNamePattern.matches(packageName)) return@mapNotNull null
        InstalledPackagePath(packageName, entry.substring("package:".length, separator), packageName in systemPackages)
    }.distinctBy { it.packageName }.toList()
}

internal fun parseAppListInstallTimes(output: String, userId: Int): Map<String, Long> {
    val format = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT).apply { isLenient = false }
    val times = mutableMapOf<String, Long>()
    var inPackages = false
    var packageName: String? = null
    var activeUserId: Int? = null
    var targetInstalled = false
    var packageTime: Long? = null
    var userTime: Long? = null
    var hasPerUserTimes = false

    fun finishPackage() {
        val name = packageName ?: return
        // Older Android versions expose a package-wide timestamp instead of per-user times.
        if (targetInstalled) (userTime ?: packageTime.takeUnless { hasPerUserTimes })?.let { times[name] = it }
    }

    for (line in output.lineSequence()) {
        if (!inPackages) {
            if (line == "Packages:") inPackages = true
            continue
        }
        if (line.isNotBlank() && !line.first().isWhitespace()) break
        packageHeader.matchEntire(line)?.let {
            finishPackage()
            packageName = it.groupValues[1]
            activeUserId = null
            targetInstalled = false
            packageTime = null
            userTime = null
            hasPerUserTimes = false
        }
        if (packageName == null) continue
        userHeader.matchEntire(line)?.let {
            activeUserId = it.groupValues[1].toIntOrNull()
            if (activeUserId == userId) targetInstalled = installedFlag.containsMatchIn(it.groupValues[2])
        }
        val timePrefix = when {
            activeUserId == null && line.startsWith("    firstInstallTime=") -> "    firstInstallTime="
            activeUserId != null && line.startsWith("      firstInstallTime=") -> "      firstInstallTime="
            else -> continue
        }
        val time = runCatching { format.parse(line.removePrefix(timePrefix))?.time }.getOrNull()
        if (activeUserId != null) {
            hasPerUserTimes = true
            if (activeUserId == userId) userTime = time
        } else {
            packageTime = time
        }
    }
    finishPackage()
    return times
}
