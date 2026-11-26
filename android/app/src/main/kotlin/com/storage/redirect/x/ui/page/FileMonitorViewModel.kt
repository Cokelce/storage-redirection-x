package com.storage.redirect.x.ui.page

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.storage.redirect.x.data.model.FileMonitorEntry
import com.storage.redirect.x.data.model.MonitorAggregation
import com.storage.redirect.x.data.repository.ConfigRepository
import com.storage.redirect.x.data.repository.FileMonitorRepository
import com.storage.redirect.x.data.repository.MonitorCursor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal data class FileMonitorUiState(
    val isLoading: Boolean = true,
    val entries: List<FileMonitorEntry> = emptyList(),
    val searchQuery: String = "",
    val isMonitoringEnabled: Boolean? = null,
    val opTypeIndex: Int = 0,
    val hideMediaMissingDeletes: Boolean = false,
    val hasMore: Boolean = false,
    val isLoadingMore: Boolean = false,
    val isClearing: Boolean = false,
    val lostRecords: Long = 0,
    val writeErrors: Long = 0,
    val hasLoadError: Boolean = false,
    val hasClearError: Boolean = false,
    val isDaemonStale: Boolean = false,
    val isBranch: Boolean? = null,
    val isHistoryTruncated: Boolean = false,
    val isHistoryPinned: Boolean = false,
    val loadedCount: Int = 0,
    val malformed: Int = 0,
)

internal class MonitorHistory {
    private var records = emptyList<FileMonitorEntry>()
    var isPinned = false
        private set

    fun pin() { isPinned = true }

    fun combine(entries: List<FileMonitorEntry>, append: Boolean): List<FileMonitorEntry> =
        if (append) (records + entries).distinctBy { it.recordKey } else entries

    fun publish(entries: List<FileMonitorEntry>, append: Boolean) {
        records = entries
        isPinned = append
    }
}

class FileMonitorViewModel(
    private val monitorRepo: FileMonitorRepository = FileMonitorRepository(),
) : ViewModel() {
    private val _uiState = MutableStateFlow(FileMonitorUiState())
    internal val uiState: StateFlow<FileMonitorUiState> = _uiState.asStateFlow()
    private var request: Job? = null
    private var next: MonitorCursor? = null
    private val history = MonitorHistory()

    init {
        refresh()
        viewModelScope.launch {
            ConfigRepository.monitorEnabled.filterNotNull().collect { isEnabled ->
                if (_uiState.value.isBranch == false) _uiState.update { it.copy(isMonitoringEnabled = isEnabled) }
            }
        }
    }

    fun refresh(isSilent: Boolean = false) {
        if (request?.isActive == true || (isSilent && history.isPinned)) return
        request = viewModelScope.launch {
            if (!isSilent) _uiState.update { it.copy(isLoading = true) }
            loadPage(null, preserveClearStatus = isSilent)
        }
    }

    fun clear() {
        if (_uiState.value.isClearing) return
        val previousRead = request
        _uiState.update { it.copy(isClearing = true, hasClearError = false) }
        request = viewModelScope.launch {
            previousRead?.join()
            if (!monitorRepo.clear()) {
                _uiState.update { it.copy(isClearing = false, hasClearError = true) }
                return@launch
            }
            next = null
            history.publish(emptyList(), append = false)
            _uiState.update { it.copy(entries = emptyList(), loadedCount = 0, hasMore = false,
                isHistoryPinned = false, malformed = 0, isHistoryTruncated = false) }
            try {
                loadPage(null)
            } finally {
                _uiState.update { it.copy(isClearing = false) }
            }
        }
    }

    fun loadMore() {
        val cursor = next ?: return
        if (request?.isActive == true) return
        // 即使翻页遇到错误，自动刷新也不能替换这个快照或销毁重试游标。
        history.pin()
        request = viewModelScope.launch {
            _uiState.update { it.copy(isLoadingMore = true, isHistoryPinned = true) }
            loadPage(cursor)
        }
    }

    private suspend fun loadPage(cursor: MonitorCursor?, preserveClearStatus: Boolean = false) {
        val page = monitorRepo.loadPage(cursor)
        if (page == null) {
            _uiState.update { it.copy(isLoading = false, isLoadingMore = false,
                hasLoadError = true) }
            return
        }
        val append = cursor != null
        val (raw, grouped) = withContext(Dispatchers.Default) {
            val records = history.combine(page.entries, append)
            records to MonitorAggregation.group(records)
        }
        history.publish(raw, append)
        next = page.next
        if (!append && !page.isBranch) page.isMonitoringEnabled?.let(ConfigRepository::publishMonitorEnabled)
        _uiState.update { current ->
            val updated = current.copy(
                entries = grouped, loadedCount = raw.size, isLoading = false, isLoadingMore = false,
                hasLoadError = false, hasMore = next != null,
                isHistoryPinned = history.isPinned, isBranch = page.isBranch,
                malformed = if (append) current.malformed + page.malformed else page.malformed,
            )
            if (append) updated else updated.copy(
                lostRecords = page.lost, writeErrors = page.writeErrors,
                hasClearError = preserveClearStatus && current.hasClearError,
                isMonitoringEnabled = page.isMonitoringEnabled,
                isHistoryTruncated = page.isHistoryTruncated,
                isDaemonStale = page.isMonitoringEnabled != false && page.daemonUpdatedMs?.let {
                    it == 0L || System.currentTimeMillis() - it > 15000
                } == true,
            )
        }
    }

    fun updateSearchQuery(value: String) { _uiState.update { it.copy(searchQuery = value) } }

    fun updateOpTypeIndex(index: Int) { _uiState.update { it.copy(opTypeIndex = index) } }

    fun toggleMediaMissingDeletes() {
        _uiState.update { it.copy(hideMediaMissingDeletes = !it.hideMediaMissingDeletes) }
    }

    fun resetFilters() {
        _uiState.update { it.copy(searchQuery = "", opTypeIndex = 0, hideMediaMissingDeletes = false) }
    }
}
