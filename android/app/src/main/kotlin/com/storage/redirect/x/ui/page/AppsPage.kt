package com.storage.redirect.x.ui.page

import android.graphics.drawable.Drawable
import android.widget.Toast
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.core.graphics.drawable.toBitmap
import com.storage.redirect.x.R
import com.storage.redirect.x.data.cache.AppPreferences
import com.storage.redirect.x.data.model.AppInfo
import com.storage.redirect.x.data.model.RedirectConfig
import com.storage.redirect.x.data.model.RedirectTemplate
import com.storage.redirect.x.data.provider.AppListProvider
import com.storage.redirect.x.data.repository.ConfigRepository
import com.storage.redirect.x.data.repository.SharedUidRepository
import com.storage.redirect.x.data.repository.TemplateApplyMode
import com.storage.redirect.x.data.repository.TemplateApplyStatus
import com.storage.redirect.x.data.repository.TemplateRepository
import com.storage.redirect.x.data.service.RootService
import com.storage.redirect.x.data.service.SystemUser
import com.storage.redirect.x.util.Logger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

private enum class SortMode { NAME, INSTALL_TIME }

// Each selection/refresh has a unique identity, even across A → B → A.
private class AppListRequest(val userId: Int, val refresh: Boolean = false)

private const val PREF_SHOW_SYSTEM_APPS = "apps_show_system"
private const val PREF_REDIRECTED_FIRST = "apps_redirected_first"
private const val PREF_SORT_MODE = "apps_sort_mode"

internal data class AppsPageData(
    val isLoading: Boolean,
    val isRefreshing: Boolean,
    val filteredApps: List<AppInfo>,
    val listState: LazyListState,
    val appListProvider: AppListProvider,
    val catalog: AppListProvider.Catalog?,
    val redirectedPackages: List<String>,
    val selectedApps: List<AppInfo>,
    val isBatchMode: Boolean,
    val searchQuery: String,
    val showSystemApps: Boolean,
    val redirectedFirst: Boolean,
    val isSortByName: Boolean,
    val systemUsers: List<SystemUser>,
    val currentUserIndex: Int,
    val templates: List<RedirectTemplate>,
    val selectedTemplate: RedirectTemplate?,
    val sharedPackages: List<String>,
    val sharedUidPackages: Set<String>,
    val selectedBatchCount: Int,
    val bottomInnerPadding: Dp,
)

internal data class AppsPageDialogState(
    val showUserMenu: MutableState<Boolean>,
    val showFilterMenu: MutableState<Boolean>,
    val showTemplatePicker: MutableState<Boolean>,
    val showApplyModeDialog: MutableState<Boolean>,
    val showSharedUidConfirmDialog: MutableState<Boolean>,
    val showRestoreRulesDialog: MutableState<Boolean>,
)

internal data class AppsPageActions(
    val onSearchChange: (String) -> Unit,
    val onRefresh: () -> Unit,
    val onUserSelected: (Int) -> Unit,
    val onSortByName: () -> Unit,
    val onSortByInstallTime: () -> Unit,
    val onToggleSystemApps: () -> Unit,
    val onToggleRedirectedFirst: () -> Unit,
    val onAppClick: (AppInfo) -> Unit,
    val onAppLongClick: (AppInfo) -> Unit,
    val onCancelBatch: () -> Unit,
    val onSelectAll: () -> Unit,
    val onInvertSelection: () -> Unit,
    val onOpenTemplates: () -> Unit,
    val onShowTemplatePicker: () -> Unit,
    val onShowRestoreRules: () -> Unit,
    val onConfirmRestoreRules: () -> Unit,
    val onTemplateSelected: (RedirectTemplate) -> Unit,
    val onApplyModeSelected: (TemplateApplyMode) -> Unit,
    val onConfirmSharedApply: () -> Unit,
    val onDismissTemplatePicker: () -> Unit,
    val onDismissApplyMode: () -> Unit,
    val onDismissSharedConfirm: () -> Unit,
)

@Composable
internal fun AppIcon(
    drawable: Drawable?,
    modifier: Modifier = Modifier,
    placeholderColor: Color,
) {
    val bitmap = remember(drawable) { drawable?.toBitmap(72, 72)?.asImageBitmap() }
    AppIconBitmap(bitmap, modifier, placeholderColor)
}

@Composable
internal fun AppIconBitmap(bitmap: ImageBitmap?, modifier: Modifier, placeholderColor: Color) {
    if (bitmap != null) {
        Image(
            bitmap = bitmap,
            contentDescription = null,
            modifier = modifier,
        )
    } else {
        Box(
            modifier = modifier
                .clip(CircleShape)
                .background(placeholderColor),
        )
    }
}

@Composable
fun AppsPage(
    onAppClick: (String, String, Int) -> Unit = { _, _, _ -> },
    configVersion: Int = 0,
    bottomInnerPadding: Dp = 0.dp,
    onMenuStateChange: (Boolean) -> Unit = {},
    onBatchModeChange: (Boolean) -> Unit = {},
    onTemplatesClick: () -> Unit = {},
) {
    val context = LocalContext.current
    val focusManager = LocalFocusManager.current
    val configRepo = remember { ConfigRepository() }
    var sharedUidRepo by remember { mutableStateOf(SharedUidRepository()) }
    val templateRepo = remember { TemplateRepository() }
    val scope = rememberCoroutineScope()

    val appListProvider = remember(context) { AppListProvider(context) }
    val callingUserId = appListProvider.callingUserId
    val callingUser = remember(callingUserId) {
        SystemUser(callingUserId, if (callingUserId == 0) "Owner" else "User $callingUserId")
    }
    var request by remember(callingUserId) { mutableStateOf(AppListRequest(callingUserId)) }
    val activeRequest = request
    var isCatalogLoading by remember { mutableStateOf(true) }
    var catalog by remember { mutableStateOf<AppListProvider.Catalog?>(null) }
    val activeCatalog = catalog
    var configLoaded by remember { mutableStateOf(false) }
    var config by remember { mutableStateOf(RedirectConfig(userId = callingUserId)) }
    var usersRevision by remember { mutableIntStateOf(0) }
    var templates by remember { mutableStateOf<List<RedirectTemplate>>(emptyList()) }
    val selectedAppsForBatch = remember { mutableStateListOf<AppInfo>() }
    var selectedTemplateForApply by remember { mutableStateOf<RedirectTemplate?>(null) }
    var pendingApplyMode by remember { mutableStateOf<TemplateApplyMode?>(null) }
    val showTemplatePicker = remember { mutableStateOf(false) }
    val showApplyModeDialog = remember { mutableStateOf(false) }
    val showSharedUidConfirmDialog = remember { mutableStateOf(false) }
    val showRestoreRulesDialog = remember { mutableStateOf(false) }
    var sharedPackagesForSelectedApp by remember { mutableStateOf<List<String>>(emptyList()) }
    var sharedUidPackageSet by remember { mutableStateOf<Set<String>>(emptySet()) }
    var sharedUidKnownFor by remember { mutableStateOf<AppListRequest?>(null) }
    var pendingTemplateSaveJob by remember { mutableStateOf<Job?>(null) }
    var searchQuery by remember { mutableStateOf("") }
    val isBatchSelectionMode = selectedAppsForBatch.isNotEmpty()

    var showSystemApps by remember {
        mutableStateOf(AppPreferences.getBoolean(PREF_SHOW_SYSTEM_APPS, false))
    }
    var redirectedFirst by remember {
        mutableStateOf(AppPreferences.getBoolean(PREF_REDIRECTED_FIRST, true))
    }
    var sortMode by remember {
        val saved = AppPreferences.getString(PREF_SORT_MODE, SortMode.NAME.name)
        mutableStateOf(runCatching { SortMode.valueOf(saved) }.getOrDefault(SortMode.NAME))
    }

    var systemUsers by remember(callingUser) { mutableStateOf(listOf(callingUser)) }
    val currentUserIndex = systemUsers.indexOfFirst { it.id == activeRequest.userId }.coerceAtLeast(0)
    val showUserMenu = remember { mutableStateOf(false) }
    val showFilterMenu = remember { mutableStateOf(false) }
    val appListState = rememberLazyListState()

    BackHandler(enabled = isBatchSelectionMode) {
        selectedAppsForBatch.clear()
    }

    LaunchedEffect(isBatchSelectionMode) {
        onBatchModeChange(isBatchSelectionMode)
    }

    LaunchedEffect(
        showUserMenu.value,
        showFilterMenu.value,
        showTemplatePicker.value,
        showApplyModeDialog.value,
        showSharedUidConfirmDialog.value,
        showRestoreRulesDialog.value,
    ) {
        onMenuStateChange(
            showUserMenu.value ||
                showFilterMenu.value ||
                showTemplatePicker.value ||
                showApplyModeDialog.value ||
                showSharedUidConfirmDialog.value ||
                showRestoreRulesDialog.value,
        )
    }

    fun selectUser(userId: Int) {
        if (request.userId == userId || systemUsers.none { it.id == userId }) return
        request = AppListRequest(userId)
        isCatalogLoading = true
        catalog = null
        configLoaded = false
        config = RedirectConfig(userId = userId)
        sharedUidRepo = SharedUidRepository()
        sharedUidPackageSet = emptySet()
        selectedAppsForBatch.clear()
        selectedTemplateForApply = null
        pendingApplyMode = null
        sharedPackagesForSelectedApp = emptyList()
        showTemplatePicker.value = false
        showApplyModeDialog.value = false
        showSharedUidConfirmDialog.value = false
        showRestoreRulesDialog.value = false
    }

    LaunchedEffect(usersRevision, appListProvider) {
        val users = RootService.getSystemUsers() ?: return@LaunchedEffect
        coroutineContext.ensureActive()
        systemUsers = if (users.any { it.id == callingUserId }) users else (users + callingUser).sortedBy { it.id }
        if (systemUsers.none { it.id == request.userId }) selectUser(callingUserId)
    }

    LaunchedEffect(activeRequest, appListProvider) {
        val startedAt = android.os.SystemClock.elapsedRealtime()
        try {
            val loaded = appListProvider.load(activeRequest.userId)
            coroutineContext.ensureActive()
            if (request !== activeRequest) return@LaunchedEffect
            catalog = loaded
            val installed = loaded.apps.mapTo(hashSetOf()) { it.packageName }
            selectedAppsForBatch.removeAll { it.packageName !in installed }
            Logger.debug("Apps loaded: count=${loaded.apps.size} user=${loaded.userId} " +
                "elapsed_ms=${android.os.SystemClock.elapsedRealtime() - startedAt}")
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.warn("Apps load failed for user ${activeRequest.userId}: ${e.message}")
        } finally {
            if (request === activeRequest && coroutineContext.isActive) isCatalogLoading = false
        }
        if (request === activeRequest) appListState.scrollToItem(0)
    }

    LaunchedEffect(activeRequest, configVersion) {
        val loadedConfig = configRepo.load(activeRequest.userId)
        coroutineContext.ensureActive()
        if (request === activeRequest) {
            config = loadedConfig
            configLoaded = true
        }
    }

    LaunchedEffect(activeRequest) {
        // Use a request-local repository so a cancelled load cannot overwrite the active UID map.
        val repo = SharedUidRepository()
        if (repo.load() && request === activeRequest) {
            coroutineContext.ensureActive()
            sharedUidRepo = repo
            sharedUidKnownFor = activeRequest
            sharedUidPackageSet = repo.allSharedUidPackages()
        }
    }

    var installTimes by remember(activeCatalog) { mutableStateOf<Map<String, Long>?>(null) }
    LaunchedEffect(activeRequest, activeCatalog, sortMode, isCatalogLoading) {
        if (activeCatalog == null || sortMode != SortMode.INSTALL_TIME || installTimes != null || isCatalogLoading) {
            return@LaunchedEffect
        }
        try {
            val times = appListProvider.loadInstallTimes(activeCatalog)
            coroutineContext.ensureActive()
            if (request === activeRequest && catalog === activeCatalog && sortMode == SortMode.INSTALL_TIME) {
                installTimes = times
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Logger.warn("Install-time load failed for user ${activeRequest.userId}: ${e.message}")
        }
    }

    val isLoading = !configLoaded || (activeCatalog == null && isCatalogLoading && !activeRequest.refresh)
    val isRefreshing = activeRequest.refresh && isCatalogLoading

    fun refreshApps() {
        if (request.refresh && isCatalogLoading) return
        searchQuery = ""
        isCatalogLoading = true
        request = AppListRequest(request.userId, refresh = true)
        usersRevision++
    }

    fun saveConfigForTemplate(newConfig: RedirectConfig, affectedPackages: Set<String>, onSaved: (Boolean) -> Unit) {
        val previousConfig = config
        config = newConfig
        pendingTemplateSaveJob?.cancel()
        pendingTemplateSaveJob = scope.launch {
            val saved = configRepo.saveAppConfigs(newConfig, affectedPackages)
            if (!saved && config === newConfig) {
                config = previousConfig
            }
            onSaved(saved)
        }
    }

    fun applyTemplateToBatch(targetApps: List<AppInfo>, template: RedirectTemplate, mode: TemplateApplyMode) {
        val sourceRequest = request
        if (!configLoaded || targetApps.any { it.userId != sourceRequest.userId }) return
        val targets = linkedMapOf<String, Boolean>()
        for (app in targetApps) {
            val peers = sharedUidRepo.getSharedPackages(app.packageName)
            targets[app.packageName] = sharedUidKnownFor !== sourceRequest || peers.isNotEmpty()
            peers.forEach { targets[it] = true }
        }
        showSharedUidConfirmDialog.value = false
        selectedAppsForBatch.clear()
        selectedTemplateForApply = null
        pendingApplyMode = null
        scope.launch {
            pendingTemplateSaveJob?.join()
            if (request !== sourceRequest) return@launch
            val status = configRepo.applyTemplate(sourceRequest.userId, targets, template, mode)
            if ((status == TemplateApplyStatus.Saved || status == TemplateApplyStatus.WriteFailed) && request === sourceRequest) {
                val updated = configRepo.loadPackages(sourceRequest.userId, targets.keys)
                if (request === sourceRequest) updated.appConfigs.forEach { config = config.replaceAppConfig(it) }
            }
            Toast.makeText(context, status.messageId(), Toast.LENGTH_SHORT).show()
        }
    }

    fun requestTemplateApply(template: RedirectTemplate, mode: TemplateApplyMode) {
        val targetApps = selectedAppsForBatch.toList()
        if (targetApps.isEmpty() || !configLoaded || targetApps.any { it.userId != request.userId }) return

        selectedTemplateForApply = template
        pendingApplyMode = mode
        val sharedPackages = targetApps.flatMap { sharedUidRepo.getSharedPackages(it.packageName) }.distinct()
        sharedPackagesForSelectedApp = sharedPackages.filterNot { peer -> targetApps.any { it.packageName == peer } }
        if (sharedPackagesForSelectedApp.isNotEmpty()) {
            showSharedUidConfirmDialog.value = true
            return
        }
        applyTemplateToBatch(targetApps, template, mode)
    }

    fun confirmRestoreRulesForBatch() {
        val targets = selectedAppsForBatch.toList()
        if (targets.isEmpty()) {
            showRestoreRulesDialog.value = false
            return
        }
        var nextConfig = config
        val affectedPackages = linkedSetOf<String>()
        for (app in targets) {
            val current = nextConfig.getAppConfig(app.packageName) ?: continue
            if (current.allowedRealPaths.isEmpty() && current.pathMappings.isEmpty()) continue
            val cleared = current.copy(allowedRealPaths = emptyList(), pathMappings = emptyList())
            nextConfig = nextConfig.updateAppConfig(cleared)
            affectedPackages.add(app.packageName)
        }
        showRestoreRulesDialog.value = false
        selectedAppsForBatch.clear()
        if (affectedPackages.isEmpty()) {
            Toast.makeText(context, R.string.apps_restore_rules_success, Toast.LENGTH_SHORT).show()
            return
        }
        saveConfigForTemplate(nextConfig, affectedPackages) { saved ->
            Toast.makeText(
                context,
                if (saved) R.string.apps_restore_rules_success else R.string.rule_config_save_failed,
                Toast.LENGTH_SHORT,
            ).show()
        }
    }

    fun confirmSharedUidApply() {
        val targetApps = selectedAppsForBatch.toList()
        if (targetApps.isEmpty()) return
        val template = selectedTemplateForApply ?: return
        val mode = pendingApplyMode ?: return
        applyTemplateToBatch(targetApps, template, mode)
    }

    val redirected = remember(config.redirectApps) { config.redirectApps.toHashSet() }
    val filteredApps = remember(
        activeCatalog,
        configLoaded,
        searchQuery,
        showSystemApps,
        redirectedFirst,
        sortMode,
        redirected,
        installTimes,
    ) {
        val apps = if (configLoaded) activeCatalog?.apps.orEmpty() else emptyList()
        var list = apps.filter { app ->
            // Keep configured system apps visible so their redirection can still be disabled.
            (showSystemApps || !app.isSystemApp || app.packageName in redirected) &&
                (searchQuery.isBlank() || app.appName.contains(searchQuery, ignoreCase = true) ||
                    app.packageName.contains(searchQuery, ignoreCase = true))
        }
        val times = installTimes
        if (sortMode == SortMode.INSTALL_TIME && times != null) {
            // Stable sort: missing timestamps and ties fall back to the catalog's name order.
            list = list.sortedByDescending { times[it.packageName] ?: 0L }
        }
        if (redirectedFirst) {
            val (configured, others) = list.partition { it.packageName in redirected }
            configured + others
        } else {
            list
        }
    }

    val data = AppsPageData(
        isLoading = isLoading,
        isRefreshing = isRefreshing,
        filteredApps = filteredApps,
        listState = appListState,
        appListProvider = appListProvider,
        catalog = activeCatalog,
        redirectedPackages = config.redirectApps,
        selectedApps = selectedAppsForBatch,
        isBatchMode = isBatchSelectionMode,
        searchQuery = searchQuery,
        showSystemApps = showSystemApps,
        redirectedFirst = redirectedFirst,
        isSortByName = sortMode == SortMode.NAME,
        systemUsers = systemUsers,
        currentUserIndex = currentUserIndex,
        templates = templates,
        selectedTemplate = selectedTemplateForApply,
        sharedPackages = sharedPackagesForSelectedApp,
        sharedUidPackages = sharedUidPackageSet,
        selectedBatchCount = selectedAppsForBatch.size,
        bottomInnerPadding = bottomInnerPadding,
    )
    val dialogs = AppsPageDialogState(
        showUserMenu = showUserMenu,
        showFilterMenu = showFilterMenu,
        showTemplatePicker = showTemplatePicker,
        showApplyModeDialog = showApplyModeDialog,
        showSharedUidConfirmDialog = showSharedUidConfirmDialog,
        showRestoreRulesDialog = showRestoreRulesDialog,
    )
    val actions = AppsPageActions(
        onSearchChange = { searchQuery = it },
        onRefresh = { refreshApps() },
        onUserSelected = { userId ->
            showUserMenu.value = false
            selectUser(userId)
        },
        onSortByName = {
            showFilterMenu.value = false
            if (sortMode != SortMode.NAME) {
                sortMode = SortMode.NAME
                AppPreferences.put(PREF_SORT_MODE, SortMode.NAME.name)
                scope.launch { if (request === activeRequest) appListState.scrollToItem(0) }
            }
        },
        onSortByInstallTime = {
            showFilterMenu.value = false
            if (sortMode != SortMode.INSTALL_TIME) {
                sortMode = SortMode.INSTALL_TIME
                AppPreferences.put(PREF_SORT_MODE, SortMode.INSTALL_TIME.name)
                scope.launch { if (request === activeRequest) appListState.scrollToItem(0) }
            }
        },
        onToggleSystemApps = {
            showSystemApps = !showSystemApps
            AppPreferences.put(PREF_SHOW_SYSTEM_APPS, showSystemApps)
            showFilterMenu.value = false
        },
        onToggleRedirectedFirst = {
            redirectedFirst = !redirectedFirst
            AppPreferences.put(PREF_REDIRECTED_FIRST, redirectedFirst)
            showFilterMenu.value = false
        },
        onAppClick = click@{ app ->
            if (app.userId != request.userId || catalog !== activeCatalog || !configLoaded) return@click
            focusManager.clearFocus()
            if (isBatchSelectionMode) {
                if (selectedAppsForBatch.any { it.packageName == app.packageName }) {
                    selectedAppsForBatch.removeAll { it.packageName == app.packageName }
                } else {
                    selectedAppsForBatch.add(app)
                }
            } else {
                onAppClick(app.packageName, app.appName, app.userId)
            }
        },
        onAppLongClick = longClick@{ app ->
            if (app.userId != request.userId || catalog !== activeCatalog || !configLoaded) return@longClick
            focusManager.clearFocus()
            if (selectedAppsForBatch.none { it.packageName == app.packageName }) {
                selectedAppsForBatch.add(app)
            }
        },
        onCancelBatch = { selectedAppsForBatch.clear() },
        onSelectAll = {
            for (app in filteredApps) {
                if (selectedAppsForBatch.none { it.packageName == app.packageName }) {
                    selectedAppsForBatch.add(app)
                }
            }
        },
        onInvertSelection = {
            val selectedKeys = selectedAppsForBatch.map { it.packageName }.toHashSet()
            val newSelection = filteredApps.filterNot { it.packageName in selectedKeys }
            selectedAppsForBatch.clear()
            selectedAppsForBatch.addAll(newSelection)
        },
        onOpenTemplates = onTemplatesClick,
        onShowTemplatePicker = {
            scope.launch {
                templateOperation(context) { templateRepo.loadTemplates() }?.let {
                    templates = it
                    showTemplatePicker.value = true
                }
            }
        },
        onShowRestoreRules = { showRestoreRulesDialog.value = true },
        onConfirmRestoreRules = { confirmRestoreRulesForBatch() },
        onTemplateSelected = { template ->
            selectedTemplateForApply = template
            showTemplatePicker.value = false
            showApplyModeDialog.value = true
        },
        onApplyModeSelected = { mode ->
            selectedTemplateForApply?.let { template ->
                showApplyModeDialog.value = false
                requestTemplateApply(template, mode)
            }
        },
        onConfirmSharedApply = { confirmSharedUidApply() },
        onDismissTemplatePicker = { showTemplatePicker.value = false },
        onDismissApplyMode = {
            showApplyModeDialog.value = false
            selectedTemplateForApply = null
            pendingApplyMode = null
        },
        onDismissSharedConfirm = {
            showSharedUidConfirmDialog.value = false
            selectedTemplateForApply = null
            pendingApplyMode = null
        },
    )

    AppsPageMiuix(data = data, dialogs = dialogs, actions = actions)
}
