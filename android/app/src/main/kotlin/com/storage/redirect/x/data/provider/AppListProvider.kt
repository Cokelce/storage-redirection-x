package com.storage.redirect.x.data.provider

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.util.LruCache
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.core.graphics.drawable.toBitmap
import com.storage.redirect.x.data.model.AppInfo
import com.storage.redirect.x.data.service.RootService
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.IOException

internal class AppListProvider(context: Context) {
    private val context = context.applicationContext
    private val pm get() = context.packageManager
    private val iconDispatcher = Dispatchers.IO.limitedParallelism(2)
    // Android multi-user UIDs use a 100000 UID range per user (as in the upstream catalog).
    val callingUserId: Int = android.os.Process.myUid() / 100000

    // The icon cache is scoped to one catalog snapshot, not just a package name or a user ID.
    class Catalog(
        val userId: Int,
        val apps: List<AppInfo>,
        internal val applicationInfos: Map<String, ApplicationInfo>,
    ) {
        internal val icons = LruCache<String, ImageBitmap>(96)
    }

    @Suppress("DEPRECATION")
    suspend fun load(userId: Int): Catalog = withContext(Dispatchers.IO) {
        fun installedHere() = pm.getInstalledApplications(0)
            .filter { it.isInstalled() }.associateBy { it.packageName }

        val infos = mutableMapOf<String, ApplicationInfo>()
        fun app(packageName: String, isSystem: Boolean, info: ApplicationInfo?): AppInfo {
            if (info != null) infos[packageName] = info
            val label = info?.let { runCatching { it.loadLabel(pm).toString() }.getOrNull() }
            return AppInfo(packageName, label ?: packageName, isSystem, userId = userId)
        }

        val apps = if (userId == callingUserId) {
            installedHere().values.filterNot { it.packageName == context.packageName }.map { info ->
                ensureActive()
                app(info.packageName, info.flags and ApplicationInfo.FLAG_SYSTEM != 0, info)
            }
        } else {
            require(userId >= 0)
            // Don't use -u or let APK metadata from the calling user decide membership or system status.
            val result = RootService.runCommand(
                "cmd package list packages -f --user $userId && " +
                    "echo '$SYSTEM_PACKAGES_MARKER' && cmd package list packages -s --user $userId",
            )
            if (!result.isSuccess) throw IOException("Package query failed for user $userId: ${result.stderr.trim()}")
            // The calling user's PM is only a metadata shortcut; OEM restrictions must not hide remote rows.
            val localMetadata = runCatching { installedHere() }.getOrElse { emptyMap() }
            parseInstalledPackagePaths(result.stdout).filterNot { it.packageName == context.packageName }.map { entry ->
                ensureActive()
                val metadata = localMetadata[entry.packageName]?.takeIf { it.sourceDir == entry.apkPath }
                    ?: runCatching {
                        pm.getPackageArchiveInfo(entry.apkPath, 0)?.applicationInfo
                            ?.takeIf { it.packageName == entry.packageName }
                            ?.apply {
                                sourceDir = entry.apkPath
                                publicSourceDir = entry.apkPath
                            }
                    }.getOrNull()
                app(entry.packageName, entry.isSystem, metadata)
            }
        }
        Catalog(userId, apps.sortedWith(compareBy<AppInfo> { it.appName.lowercase() }.thenBy { it.packageName }), infos)
    }

    fun cachedIcon(catalog: Catalog, packageName: String): ImageBitmap? = catalog.icons.get(packageName)

    suspend fun loadIcon(catalog: Catalog, packageName: String): ImageBitmap? = withContext(iconDispatcher) {
        catalog.icons.get(packageName)?.let { return@withContext it }
        val info = catalog.applicationInfos[packageName] ?: return@withContext null
        val icon = runCatching { info.loadIcon(pm).toBitmap(72, 72).asImageBitmap() }.getOrNull()
        ensureActive()
        if (icon != null) catalog.icons.put(packageName, icon)
        icon
    }

    @Suppress("DEPRECATION")
    suspend fun loadInstallTimes(catalog: Catalog): Map<String, Long> = withContext(Dispatchers.IO) {
        if (catalog.apps.isEmpty()) return@withContext emptyMap()
        if (catalog.userId == callingUserId) {
            pm.getInstalledPackages(0).asSequence()
                .filter { it.applicationInfo?.isInstalled() == true }
                .associate { it.packageName to it.firstInstallTime }
        } else {
            val result = RootService.runCommand("dumpsys package packages")
            if (!result.isSuccess) throw IOException("Install-time query failed: ${result.stderr.trim()}")
            parseAppListInstallTimes(result.stdout, catalog.userId)
        }
    }

    private fun ApplicationInfo.isInstalled(): Boolean = flags and ApplicationInfo.FLAG_INSTALLED != 0
}
