package com.storage.redirect.x.ui.page

import android.graphics.drawable.Drawable
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.graphics.drawable.toBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.storage.redirect.x.R
import top.yukonga.miuix.kmp.basic.DropdownDefaults
import top.yukonga.miuix.kmp.basic.DropdownImpl
import top.yukonga.miuix.kmp.basic.ListPopupColumn
import top.yukonga.miuix.kmp.basic.PopupPositionProvider
import top.yukonga.miuix.kmp.overlay.OverlayListPopup
import com.storage.redirect.x.ui.component.TOP_BAR_POPUP_POSITION_PROVIDER
import com.storage.redirect.x.data.model.FileMonitorEntry
import com.storage.redirect.x.data.model.MonitorEventRole
import com.storage.redirect.x.data.model.MonitorActionType
import com.storage.redirect.x.data.model.MonitorResultState
import com.storage.redirect.x.data.repository.BRANCH_MONITOR_LIMIT
import com.storage.redirect.x.data.model.MonitorWriterType
import com.storage.redirect.x.ui.component.PageMessageState
import com.storage.redirect.x.ui.component.PillButton
import com.storage.redirect.x.ui.component.PAGE_CONTENT_TOP_PADDING
import com.storage.redirect.x.ui.component.PAGE_HORIZONTAL_PADDING
import com.storage.redirect.x.ui.component.PAGE_ITEM_GAP
import com.storage.redirect.x.ui.component.STATUS_SUCCESS_COLOR
import com.storage.redirect.x.ui.component.SrxScaffold
import com.storage.redirect.x.ui.component.SrxTopAppBar
import com.storage.redirect.x.data.model.MonitorCreationKind
import com.storage.redirect.x.ui.component.StatusTag
import com.storage.redirect.x.ui.icon.AppIcons
import com.storage.redirect.x.ui.util.topBarSurface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import top.yukonga.miuix.kmp.basic.Card
import top.yukonga.miuix.kmp.basic.CircularProgressIndicator
import top.yukonga.miuix.kmp.basic.Icon
import com.storage.redirect.x.ui.component.SrxIconButton as IconButton
import top.yukonga.miuix.kmp.basic.InputField
import top.yukonga.miuix.kmp.basic.MiuixScrollBehavior
import top.yukonga.miuix.kmp.basic.SearchBar
import top.yukonga.miuix.kmp.basic.Text
import top.yukonga.miuix.kmp.basic.rememberTopAppBarState
import top.yukonga.miuix.kmp.theme.MiuixTheme
import top.yukonga.miuix.kmp.utils.overScrollVertical
import top.yukonga.miuix.kmp.window.WindowDialog

private val FILE_MONITOR_CARD_HORIZONTAL_PADDING = 16.dp
private val FILE_MONITOR_CARD_VERTICAL_PADDING = 12.dp
private val FILE_MONITOR_APP_ICON_SIZE = 32.dp
private val FILE_MONITOR_ICON_GAP = 10.dp
private val FILE_MONITOR_SOURCE_TOP_SPACING = 8.dp
private val FILE_MONITOR_PATH_TOP_SPACING = 4.dp

@Composable
fun FileMonitorPage(
    monitorViewModel: FileMonitorViewModel = viewModel(),
    bottomInnerPadding: Dp = 0.dp,
    onMenuStateChange: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val uiState by monitorViewModel.uiState.collectAsStateWithLifecycle()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val showClear = rememberSaveable { mutableStateOf(false) }
    var showCaptureRules by rememberSaveable { mutableStateOf(false) }

    LaunchedEffect(lifecycle, monitorViewModel) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            while (true) {
                monitorViewModel.refresh(isSilent = true)
                delay(5_000L)
            }
        }
    }

    // 页面离开时重置搜索状态
    DisposableEffect(Unit) {
        onDispose {
            monitorViewModel.resetFilters()
        }
    }

    // 仅缓存应用名和图标，避免重复查询 PackageManager
    val appNames = remember { mutableStateMapOf<String, String>() }
    val appIcons = remember { mutableStateMapOf<String, Drawable?>() }

    val entries = uiState.entries
    val searchQuery = uiState.searchQuery
    val isLoading = uiState.isLoading
    val isBusy = isLoading || uiState.isClearing || uiState.isLoadingMore

    LaunchedEffect(entries) {
        val unresolvedPackages = entries
            .map { it.displayPackage }
            .filter { it.isNotBlank() && it != "-" }
            .distinct()
            .filter { !appNames.containsKey(it) || !appIcons.containsKey(it) }

        if (unresolvedPackages.isEmpty()) {
            return@LaunchedEffect
        }

        val pm = context.packageManager
        val resolved = withContext(Dispatchers.IO) {
            unresolvedPackages.associateWith { packageName ->
                try {
                    val appInfo = pm.getApplicationInfo(packageName, 0)
                    val appName = appInfo.loadLabel(pm).toString()
                    appName to appInfo.loadIcon(pm)
                } catch (_: Exception) {
                    packageName to null
                }
            }
        }

        resolved.forEach { (packageName, appMeta) ->
            appNames[packageName] = appMeta.first
            appIcons[packageName] = appMeta.second
        }
    }

    val actionTypes = listOf(MonitorActionType.CREATE, MonitorActionType.WRITE, MonitorActionType.READ,
        MonitorActionType.OPEN, MonitorActionType.UPDATE, MonitorActionType.DELETE, MonitorActionType.RENAME,
        MonitorActionType.TRUNCATE, MonitorActionType.MAP, MonitorActionType.SYNC, MonitorActionType.OTHER)
    val filterLabels = listOf(stringResource(R.string.monitor_all)) + actionTypes.map { monitorActionLabel(it) }
    val selectedAction = actionTypes.getOrNull(uiState.opTypeIndex - 1)
    val query = searchQuery.trim()
    val matchingEntries = remember(entries, query, selectedAction, appNames.toMap()) {
        entries.filter { entry ->
            entry.matchesAction(selectedAction) && entry.matchesSearch(query, appNames[entry.displayPackage].orEmpty())
        }
    }
    val mediaMissingDeleteCount = remember(matchingEntries) { matchingEntries.count { it.isUnattributedMediaMissingDelete } }
    val filteredEntries = remember(matchingEntries, uiState.hideMediaMissingDeletes) {
        if (uiState.hideMediaMissingDeletes) matchingEntries.filterNot { it.isUnattributedMediaMissingDelete }
        else matchingEntries
    }

    val scrollBehavior = MiuixScrollBehavior(rememberTopAppBarState())
    // 有记录时搜索栏随顶栏固定，列表从两者下方滑过
    val isSearchVisible = entries.isNotEmpty() || searchQuery.isNotBlank() || uiState.opTypeIndex != 0
    SrxScaffold(
        modifier = Modifier.testTag("page_monitor"),
        topBar = {
            Column(Modifier.topBarSurface()) {
                SrxTopAppBar(
                    title = stringResource(R.string.file_monitor_title),
                    applyBlur = false,
                    actions = {
                        if (uiState.isBranch == true) {
                            IconButton(onClick = { showCaptureRules = true }) {
                                Icon(AppIcons.Info, contentDescription = stringResource(R.string.file_monitor_capture_rules))
                            }
                        }
                        IconButton(onClick = { showClear.value = true }, enabled = !isBusy) {
                            Icon(AppIcons.Delete, contentDescription = stringResource(R.string.file_monitor_clear))
                        }
                        IconButton(onClick = { monitorViewModel.refresh() }, enabled = !isBusy) {
                            Icon(AppIcons.Refresh, contentDescription = stringResource(R.string.file_monitor_refresh))
                        }
                    },
                    scrollBehavior = scrollBehavior,
                )
                if (isSearchVisible) {
                    Spacer(Modifier.height(PAGE_CONTENT_TOP_PADDING))
                    SearchBar(
                            inputField = {
                                InputField(
                                    query = searchQuery,
                                    onQueryChange = { monitorViewModel.updateSearchQuery(it) },
                                    onSearch = {},
                                    expanded = false,
                                    onExpandedChange = {},
                                    label = stringResource(R.string.file_monitor_search_hint),
                                    trailingIcon = {
                                        Row(
                                            modifier = Modifier.padding(end = 4.dp),
                                            verticalAlignment = Alignment.CenterVertically,
                                        ) {
                                            if (searchQuery.isNotEmpty()) {
                                                IconButton(onClick = { monitorViewModel.updateSearchQuery("") }) {
                                                    Icon(AppIcons.Close, contentDescription = stringResource(R.string.browser_clear_search))
                                                }
                                            }
                                            MonitorFilterButton(
                                                labels = filterLabels,
                                                selectedIndex = uiState.opTypeIndex,
                                                onSelect = monitorViewModel::updateOpTypeIndex,
                                                onMenuStateChange = onMenuStateChange,
                                            )
                                        }
                                    },
                                )
                            },
                            onExpandedChange = {},
                            modifier = Modifier.fillMaxWidth(),
                        ) {}
                    Spacer(Modifier.height(10.dp))
                }
            }
        },
    ) { innerPadding ->
        val topPadding = innerPadding.calculateTopPadding()
        if (filteredEntries.isEmpty()) {
            Column(
                Modifier.fillMaxSize()
                    .padding(top = topPadding, bottom = bottomInnerPadding)
                    .nestedScroll(scrollBehavior.nestedScrollConnection),
            ) {
                Box(Modifier.padding(horizontal = PAGE_HORIZONTAL_PADDING)) {
                    MonitorStatus(uiState, mediaMissingDeleteCount, monitorViewModel::toggleMediaMissingDeletes, isEmpty = true)
                }
                if (isLoading) {
                    Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator()
                    }
                } else {
                    MonitorEmptyState(
                        state = uiState,
                        modifier = Modifier.weight(1f),
                        onRetry = { monitorViewModel.refresh() },
                        onClearFilters = monitorViewModel::resetFilters,
                    )
                }
                if (uiState.hasMore) MonitorLoadMore(uiState, monitorViewModel::loadMore)
            }
            return@SrxScaffold
        }
        LazyColumn(
            modifier = Modifier.fillMaxSize().overScrollVertical().nestedScroll(scrollBehavior.nestedScrollConnection),
            overscrollEffect = null,
            contentPadding = PaddingValues(
                start = PAGE_HORIZONTAL_PADDING,
                top = topPadding + PAGE_CONTENT_TOP_PADDING,
                end = PAGE_HORIZONTAL_PADDING,
                bottom = PAGE_CONTENT_TOP_PADDING + bottomInnerPadding,
            ),
            verticalArrangement = Arrangement.spacedBy(PAGE_ITEM_GAP),
        ) {
            item { MonitorStatus(uiState, mediaMissingDeleteCount, monitorViewModel::toggleMediaMissingDeletes) }
            items(filteredEntries, key = { it.recordKey }) { entry ->
                MonitorEntryCard(entry, appNames[entry.displayPackage] ?: entry.displayPackage, appIcons[entry.displayPackage])
            }
            if (uiState.hasMore) {
                item { MonitorLoadMore(uiState, monitorViewModel::loadMore) }
            }
        }
    }
    WindowDialog(
        show = showClear.value,
        title = stringResource(R.string.file_monitor_clear),
        summary = stringResource(R.string.file_monitor_clear_confirmation),
        onDismissRequest = { showClear.value = false },
    ) {
        DialogButtonRow(showClear, stringResource(R.string.common_delete)) {
            monitorViewModel.clear()
            true
        }
    }
    if (showCaptureRules) {
        MonitorFilterDialog(onDismiss = { showCaptureRules = false })
    }
}

@Composable
private fun MonitorFilterButton(
    labels: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    onMenuStateChange: (Boolean) -> Unit,
) {
    var isExpanded by remember { mutableStateOf(false) }
    LaunchedEffect(isExpanded) {
        onMenuStateChange(isExpanded)
    }
    Box {
        IconButton(
            onClick = { isExpanded = true },
            modifier = Modifier.testTag("monitor_filter_button"),
            holdDownState = isExpanded,
        ) {
            Icon(
                imageVector = AppIcons.Filter,
                contentDescription = stringResource(R.string.monitor_filter_description, labels[selectedIndex]),
                tint = if (selectedIndex == 0) MiuixTheme.colorScheme.onSurfaceVariantSummary else MiuixTheme.colorScheme.primary,
            )
        }
        OverlayListPopup(
            show = isExpanded,
            popupPositionProvider = TOP_BAR_POPUP_POSITION_PROVIDER,
            alignment = PopupPositionProvider.Align.TopEnd,
            onDismissRequest = { isExpanded = false },
        ) {
            ListPopupColumn {
                labels.forEachIndexed { index, label ->
                    DropdownImpl(
                        text = label,
                        optionSize = labels.size,
                        isSelected = index == selectedIndex,
                        index = index,
                        dropdownColors = DropdownDefaults.dropdownColors(),
                        onSelectedIndexChange = {
                            onSelect(it)
                            isExpanded = false
                        },
                    )
                }
            }
        }
    }
}

@Composable
private fun MonitorEmptyState(
    state: FileMonitorUiState,
    modifier: Modifier,
    onRetry: () -> Unit,
    onClearFilters: () -> Unit,
) {
    val hasFilter = state.searchQuery.isNotBlank() || state.opTypeIndex != 0 || state.hideMediaMissingDeletes
    PageMessageState(
        modifier = modifier.testTag("monitor_empty_state"),
        icon = when {
            state.hasLoadError || state.hasClearError -> AppIcons.Warning
            hasFilter -> AppIcons.Search
            else -> AppIcons.FileMonitor
        },
        title = stringResource(when {
            state.hasLoadError -> R.string.file_monitor_load_failed
            state.hasClearError -> R.string.file_monitor_clear_failed
            hasFilter -> R.string.monitor_no_match
            state.isMonitoringEnabled == false -> R.string.file_monitor_disabled
            else -> R.string.file_monitor_empty
        }),
        message = stringResource(when {
            state.hasLoadError -> R.string.monitor_load_failed_summary
            state.hasClearError -> R.string.file_monitor_clear_failed
            hasFilter && state.entries.isNotEmpty() -> R.string.file_monitor_no_match_in_loaded
            hasFilter -> R.string.monitor_no_match_summary
            state.isMonitoringEnabled == false -> R.string.monitor_disabled_summary
            else -> R.string.empty_monitor_summary
        }),
        action = if (state.hasLoadError || hasFilter) {
            {
                PillButton(
                    text = stringResource(if (state.hasLoadError) R.string.common_retry else R.string.common_clear_filters),
                    onClick = if (state.hasLoadError) onRetry else onClearFilters,
                )
            }
        } else null,
    )
}

@Composable
private fun MonitorLoadMore(state: FileMonitorUiState, onLoadMore: () -> Unit) {
    Box(Modifier.fillMaxWidth().padding(12.dp), contentAlignment = Alignment.Center) {
        if (state.isLoadingMore) {
            CircularProgressIndicator(Modifier.size(24.dp))
        } else {
            PillButton(
                text = stringResource(R.string.file_monitor_load_more),
                onClick = onLoadMore,
                enabled = !state.isLoading && !state.isClearing,
                modifier = Modifier.testTag("monitor_load_more"),
            )
        }
    }
}

@Composable
private fun MonitorStatus(
    state: FileMonitorUiState,
    mediaMissingDeleteCount: Int,
    onToggleMediaMissingDeletes: () -> Unit,
    isEmpty: Boolean = false,
) {
    val colors = MiuixTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        if (mediaMissingDeleteCount > 0 || state.hideMediaMissingDeletes) {
            PillButton(
                text = stringResource(
                    if (state.hideMediaMissingDeletes) R.string.file_monitor_show_missing_media_deletes
                    else R.string.file_monitor_hide_missing_media_deletes,
                    mediaMissingDeleteCount,
                ),
                onClick = onToggleMediaMissingDeletes,
                modifier = Modifier.testTag("monitor_toggle_missing_media_deletes"),
            )
        }
        if (state.loadedCount > 0) {
            Text(stringResource(R.string.file_monitor_loaded_count, state.loadedCount),
                color = colors.onSurfaceVariantSummary)
        }
        if (state.isHistoryPinned) {
            Text(stringResource(R.string.file_monitor_history_pinned), color = colors.onSurfaceVariantSummary)
        }
        if (state.isHistoryTruncated) {
            Text(stringResource(R.string.file_monitor_history_limit, BRANCH_MONITOR_LIMIT),
                color = colors.onSurfaceVariantSummary)
        }
        if (state.malformed > 0) {
            Text(stringResource(R.string.file_monitor_malformed_count, state.malformed), color = colors.error)
        }
        if (!isEmpty && state.isMonitoringEnabled == false) Text(stringResource(R.string.file_monitor_disabled))
        if (state.lostRecords > 0 || state.writeErrors > 0) {
            Text(stringResource(R.string.file_monitor_gaps, state.lostRecords, state.writeErrors), color = colors.error)
        }
        if (!isEmpty && state.hasLoadError) Text(stringResource(R.string.file_monitor_load_failed), color = colors.error)
        if (state.hasClearError) Text(stringResource(R.string.file_monitor_clear_failed), color = colors.error)
        if (state.isDaemonStale) Text(stringResource(R.string.file_monitor_daemon_stale), color = colors.error)
    }
}

@Composable
private fun monitorActionLabel(type: MonitorActionType): String = stringResource(when (type) {
    MonitorActionType.OPEN -> R.string.file_monitor_action_open
    MonitorActionType.CREATE -> R.string.file_monitor_action_create
    MonitorActionType.DELETE -> R.string.file_monitor_action_delete
    MonitorActionType.RENAME -> R.string.file_monitor_action_rename
    MonitorActionType.UPDATE -> R.string.file_monitor_action_update
    MonitorActionType.READ -> R.string.file_monitor_action_read
    MonitorActionType.WRITE -> R.string.file_monitor_action_write
    MonitorActionType.TRUNCATE -> R.string.file_monitor_action_truncate
    MonitorActionType.MAP -> R.string.file_monitor_action_map
    MonitorActionType.SYNC -> R.string.file_monitor_action_sync
    MonitorActionType.OTHER -> R.string.file_monitor_action_other
})

// 文件监视条目卡片
@Composable
private fun MonitorEntryCard(
    entry: FileMonitorEntry,
    appName: String,
    appIcon: Drawable?
) {
    val colorScheme = MiuixTheme.colorScheme
    val actionLabel = monitorActionLabel(entry.actionType)
    val sourceLabel = when (entry.creationKind) {
        MonitorCreationKind.OBSERVED -> stringResource(R.string.file_monitor_creation_observed)
        MonitorCreationKind.REQUEST -> stringResource(R.string.file_monitor_creation_request)
        MonitorCreationKind.RECORDED -> stringResource(R.string.file_monitor_creation_recorded)
        null -> when (entry.eventRole) {
            MonitorEventRole.OBSERVATION -> stringResource(R.string.file_monitor_observation_action, actionLabel)
            MonitorEventRole.REQUEST -> stringResource(R.string.file_monitor_request_action, actionLabel)
            MonitorEventRole.UNKNOWN -> when (entry.delegatedWriterType) {
                MonitorWriterType.MEDIA -> stringResource(R.string.file_monitor_source_media_action, actionLabel)
                MonitorWriterType.DOWNLOAD -> stringResource(R.string.file_monitor_source_download_action, actionLabel)
                MonitorWriterType.MTP -> stringResource(R.string.file_monitor_source_mtp_action, actionLabel)
                MonitorWriterType.SYSTEM -> stringResource(R.string.file_monitor_source_system_writer_action, actionLabel)
                MonitorWriterType.NONE -> stringResource(R.string.file_monitor_source_filesystem_action, actionLabel)
            }
        }
    }
    val (resultLabel, resultColor) = when (entry.resultState) {
        MonitorResultState.SUCCESS -> stringResource(R.string.file_monitor_result_success) to STATUS_SUCCESS_COLOR
        MonitorResultState.FAILED -> stringResource(R.string.file_monitor_result_failed) to colorScheme.error
        MonitorResultState.UNKNOWN -> stringResource(R.string.file_monitor_result_unknown) to colorScheme.onSurfaceVariantSummary
    }
    val title = when {
        entry.actorIdentity.isNotBlank() -> appName
        entry.observedIdentity.isNotBlank() -> stringResource(R.string.file_monitor_associated_title, appName)
        entry.executorIdentity.isNotBlank() -> stringResource(R.string.file_monitor_unknown_with_executor, appName)
        else -> stringResource(R.string.file_monitor_caller_unknown)
    }
    var isExpanded by rememberSaveable(entry.recordKey) { mutableStateOf(false) }

    Card(
        modifier = Modifier.fillMaxWidth(),
        insideMargin = PaddingValues(
            horizontal = FILE_MONITOR_CARD_HORIZONTAL_PADDING,
            vertical = FILE_MONITOR_CARD_VERTICAL_PADDING,
        ),
        onClick = { isExpanded = !isExpanded },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            MonitorAppIcon(drawable = appIcon, modifier = Modifier.size(FILE_MONITOR_APP_ICON_SIZE))
            Spacer(Modifier.width(FILE_MONITOR_ICON_GAP))
            Text(
                text = title,
                fontSize = 16.sp,
                fontWeight = FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            Text(
                text = formatTimestamp(entry.timestamp),
                fontSize = 13.sp,
                color = colorScheme.onSurfaceVariantSummary,
                modifier = Modifier.padding(start = FILE_MONITOR_ICON_GAP),
            )
        }
        Row(
            modifier = Modifier.padding(top = FILE_MONITOR_SOURCE_TOP_SPACING),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = if (entry.count > 1) stringResource(R.string.file_monitor_repeated, sourceLabel, entry.count) else sourceLabel,
                fontSize = 14.sp,
                color = colorScheme.onSurfaceSecondary,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
            StatusTag(label = resultLabel, color = resultColor, modifier = Modifier.padding(start = FILE_MONITOR_ICON_GAP))
        }
        Text(
            text = if (isExpanded) entry.path else entry.displayPath,
            modifier = Modifier.padding(top = FILE_MONITOR_PATH_TOP_SPACING),
            style = MiuixTheme.textStyles.body2,
            color = colorScheme.onSurfaceVariantSummary,
            fontFamily = FontFamily.Monospace,
            maxLines = if (isExpanded) Int.MAX_VALUE else 2,
            overflow = if (isExpanded) TextOverflow.Clip else TextOverflow.Ellipsis,
        )
        if (isExpanded) MonitorEntryDetails(entry)
    }
}

@Composable
private fun MonitorEntryDetails(entry: FileMonitorEntry) {
    SelectionContainer {
        Column(Modifier.padding(top = 10.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            MonitorDetail(R.string.file_monitor_detail_caller, entry.actorIdentity.ifBlank {
                stringResource(R.string.file_monitor_caller_unknown)
            })
            MonitorDetail(R.string.file_monitor_detail_associated, entry.observedIdentity)
            MonitorDetail(R.string.file_monitor_detail_process, entry.executorIdentity)
            MonitorDetail(R.string.file_monitor_detail_observer, entry.observer)
            MonitorDetail(R.string.file_monitor_detail_watch_package, entry.watchPackage)
            MonitorDetail(R.string.file_monitor_detail_request_path, entry.requestPath)
            MonitorDetail(R.string.file_monitor_detail_backend, entry.backendPath)
            MonitorDetail(R.string.file_monitor_detail_operation, entry.operationFilter)
            MonitorDetail(R.string.file_monitor_detail_source, entry.source)
            val evidence = listOf(entry.identifyMethod, entry.identifyReliability).filter { it.isNotBlank() }.joinToString(" · ")
            MonitorDetail(R.string.file_monitor_detail_identity, evidence)
            entry.callerUid?.let { MonitorDetail(R.string.file_monitor_detail_uid, it.toString()) }
            entry.callerPid?.let { MonitorDetail(R.string.file_monitor_detail_pid, it.toString()) }
            entry.errorNo?.takeIf { it > 0 }?.let {
                MonitorDetail(R.string.file_monitor_detail_errno, it.toString())
            }
            MonitorDetail(R.string.file_monitor_detail_correlation, entry.correlationId)
        }
    }
}

@Composable
private fun MonitorDetail(label: Int, value: String) {
    if (value.isBlank()) return
    Text(text = stringResource(label, value), style = MiuixTheme.textStyles.body2,
        color = MiuixTheme.colorScheme.onSurfaceVariantSummary)
}

@Composable
private fun MonitorAppIcon(drawable: Drawable?, modifier: Modifier = Modifier) {
    if (drawable != null) {
        val bitmap = remember(drawable) {
            drawable.toBitmap(48, 48).asImageBitmap()
        }
        Image(bitmap = bitmap, contentDescription = null, modifier = modifier)
    } else {
        Box(
            modifier = modifier
                .clip(CircleShape)
                .background(MiuixTheme.colorScheme.onSurface.copy(alpha = 0.08f))
        )
    }
}

// 提取详细时间部分（去掉毫秒）
private fun formatTimestamp(timestamp: String): String =
    timestamp.substringBeforeLast('.')
