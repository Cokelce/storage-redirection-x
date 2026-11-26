package com.storage.redirect.x.ui.page

import android.content.ContentResolver
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.google.gson.JsonParseException
import com.storage.redirect.x.data.model.RedirectTemplate
import com.storage.redirect.x.data.repository.AutoRedirectSettings
import com.storage.redirect.x.data.repository.BackupExportResult
import com.storage.redirect.x.data.repository.BackupRestoreRepository
import com.storage.redirect.x.data.repository.ConfigRepository
import com.storage.redirect.x.data.repository.RestoreResult
import com.storage.redirect.x.data.repository.TemplateRepository
import com.storage.redirect.x.data.service.MonitorService
import com.storage.redirect.x.data.service.RootService
import com.storage.redirect.x.data.service.BranchDaemon
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.IOException

data class SettingsUiState(
    val hasRoot: Boolean? = null,
    val isWorking: Boolean = false,
    val isFuseFixerEnabled: Boolean = false,
    val isFileMonitorEnabled: Boolean = true,
    val supportsTimeRetention: Boolean = false,
    val supportsAutoRedirectNewApps: Boolean = false,
    val autoRedirectSettings: AutoRedirectSettings = AutoRedirectSettings(),
    val autoRedirectTemplates: List<RedirectTemplate>? = null,
    val fileMonitorRetentionSeconds: Long = 604800L,
)

sealed class SettingsUiEvent {
    data object SaveFailed : SettingsUiEvent()
    data object AutoRedirectSaveFailed : SettingsUiEvent()
    data class BackupFinished(val result: BackupExportResult) : SettingsUiEvent()
    data class RestoreFinished(val result: RestoreResult) : SettingsUiEvent()
}

// 设置页状态管理，统一处理 Root 状态和备份还原任务。
class SettingsViewModel(
    private val backupRestoreRepo: BackupRestoreRepository = BackupRestoreRepository(),
    private val configRepo: ConfigRepository = ConfigRepository(),
    private val templateRepo: TemplateRepository = TemplateRepository(),
) : ViewModel() {

    private val _uiState = MutableStateFlow(SettingsUiState())
    val uiState: StateFlow<SettingsUiState> = _uiState.asStateFlow()

    private val _events = MutableSharedFlow<SettingsUiEvent>()
    val events: SharedFlow<SettingsUiEvent> = _events.asSharedFlow()

    private val autoRedirectMutex = Mutex()

    init {
        viewModelScope.launch {
            ConfigRepository.monitorEnabled.filterNotNull().collect { isEnabled ->
                _uiState.update { it.copy(isFileMonitorEnabled = isEnabled) }
            }
        }
    }

    // 刷新当前 Root 可用性。
    fun refreshRootStatus() {
        viewModelScope.launch {
            val hasRoot = RootService.isRootAvailable()
            _uiState.update { it.copy(hasRoot = hasRoot) }
            if (hasRoot) {
                refreshFuseFixerEnabled()
                configRepo.readFileMonitorEnabled()
                if (!BranchDaemon.isAvailable()) {
                    val retention = configRepo.readFileMonitorRetention()
                    _uiState.update {
                        it.copy(
                            supportsTimeRetention = true,
                            supportsAutoRedirectNewApps = false,
                            fileMonitorRetentionSeconds = retention,
                        )
                    }
                } else {
                    refreshAutoRedirectSettings()
                }
            } else {
                _uiState.update { it.copy(supportsAutoRedirectNewApps = false) }
            }
        }
    }

    fun refreshFuseFixerEnabled() {
        viewModelScope.launch {
            val isEnabled = configRepo.readFuseFixerEnabled()
            _uiState.update { it.copy(isFuseFixerEnabled = isEnabled) }
        }
    }

    fun exportPackageConfigsZip(contentResolver: ContentResolver, outputUri: Uri) {
        if (_uiState.value.hasRoot != true || _uiState.value.isWorking) {
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isWorking = true) }
            val result = backupRestoreRepo.exportPackageConfigsZip(contentResolver, outputUri)
            _uiState.update { it.copy(isWorking = false) }
            _events.emit(SettingsUiEvent.BackupFinished(result))
        }
    }

    fun restorePackageConfigs() {
        if (_uiState.value.hasRoot != true || _uiState.value.isWorking) {
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isWorking = true) }
            val result = backupRestoreRepo.restorePackageConfigs()
            _uiState.update { it.copy(isWorking = false) }
            _events.emit(SettingsUiEvent.RestoreFinished(result))
        }
    }

    fun restorePackageConfigsFromUri(contentResolver: ContentResolver, inputUri: Uri) {
        if (_uiState.value.hasRoot != true || _uiState.value.isWorking) {
            return
        }

        viewModelScope.launch {
            _uiState.update { it.copy(isWorking = true) }
            val result = backupRestoreRepo.restorePackageConfigsFromUri(contentResolver, inputUri)
            if (result.isSuccess && BranchDaemon.isAvailable()) refreshAutoRedirectSettings()
            _uiState.update { it.copy(isWorking = false) }
            _events.emit(SettingsUiEvent.RestoreFinished(result))
        }
    }

    fun setFuseFixerEnabled(isEnabled: Boolean) {
        if (_uiState.value.hasRoot != true || _uiState.value.isWorking) {
            return
        }

        viewModelScope.launch {
            val previous = _uiState.value.isFuseFixerEnabled
            _uiState.update { it.copy(isFuseFixerEnabled = isEnabled, isWorking = true) }
            val redirectApps = configRepo.load(0).redirectApps
            val isSaved = configRepo.setFuseFixerEnabled(isEnabled)
            if (isSaved) {
                RootService.restartMediaProvider(redirectApps)
            }
            _uiState.update {
                it.copy(
                    isFuseFixerEnabled = if (isSaved) isEnabled else previous,
                    isWorking = false,
                )
            }
        }
    }

    fun setFileMonitorEnabled(isEnabled: Boolean) {
        if (_uiState.value.hasRoot != true || _uiState.value.isWorking) return
        viewModelScope.launch {
            _uiState.update { it.copy(isWorking = true) }
            val isSaved = configRepo.setFileMonitorEnabled(isEnabled)
            if (isSaved && !isEnabled) {
                MonitorService.clear()
            }
            _uiState.update { it.copy(isWorking = false) }
            if (!isSaved) _events.emit(SettingsUiEvent.SaveFailed)
        }
    }

    private suspend fun refreshAutoRedirectSettings() = autoRedirectMutex.withLock {
        val settings = configRepo.readAutoRedirectSettings()
        val templates = try {
            templateRepo.loadInstallTemplates()
        } catch (_: JsonParseException) {
            null
        } catch (_: IOException) {
            null
        }
        _uiState.update {
            it.copy(
                supportsTimeRetention = false,
                supportsAutoRedirectNewApps = true,
                autoRedirectSettings = settings,
                autoRedirectTemplates = templates,
            )
        }
    }

    fun openAutoRedirectTemplatePicker(onReady: () -> Unit) {
        val state = _uiState.value
        if (state.hasRoot != true || state.isWorking || !state.supportsAutoRedirectNewApps) return
        _uiState.update { it.copy(isWorking = true) }
        viewModelScope.launch {
            try {
                refreshAutoRedirectSettings()
                if (_uiState.value.autoRedirectSettings.isEnabled) onReady()
            } finally {
                _uiState.update { it.copy(isWorking = false) }
            }
        }
    }

    fun setAutoRedirectNewApps(isEnabled: Boolean) = saveAutoRedirectSettings {
        if (configRepo.setAutoRedirectNewApps(isEnabled)) it.copy(isEnabled = isEnabled) else null
    }

    fun setAutoRedirectTemplate(templateId: String) {
        val state = _uiState.value
        if (!state.autoRedirectSettings.isEnabled) return
        if (templateId.isNotEmpty() && state.autoRedirectTemplates.orEmpty().none { it.id == templateId }) return
        saveAutoRedirectSettings {
            val isSaved = try {
                templateRepo.selectInstallTemplate(templateId) { configRepo.setAutoRedirectTemplate(templateId) }
            } catch (_: IOException) {
                false
            } catch (_: JsonParseException) {
                false
            }
            if (isSaved) it.copy(templateId = templateId) else null
        }
    }

    private fun saveAutoRedirectSettings(save: suspend (AutoRedirectSettings) -> AutoRedirectSettings?) {
        val state = _uiState.value
        if (state.hasRoot != true || state.isWorking || !state.supportsAutoRedirectNewApps) return
        _uiState.update { it.copy(isWorking = true) }
        viewModelScope.launch {
            val isSaved = try {
                autoRedirectMutex.withLock {
                    val saved = save(_uiState.value.autoRedirectSettings) ?: return@withLock false
                    _uiState.update { it.copy(autoRedirectSettings = saved) }
                    true
                }
            } finally {
                _uiState.update { it.copy(isWorking = false) }
            }
            if (!isSaved) _events.emit(SettingsUiEvent.AutoRedirectSaveFailed)
        }
    }

    fun setFileMonitorRetention(seconds: Long) {
        if (_uiState.value.hasRoot != true || _uiState.value.isWorking) return
        viewModelScope.launch {
            _uiState.update { it.copy(isWorking = true) }
            val isSaved = configRepo.setFileMonitorRetention(seconds)
            _uiState.update {
                it.copy(
                    isWorking = false,
                    fileMonitorRetentionSeconds = if (isSaved) seconds else it.fileMonitorRetentionSeconds,
                )
            }
            if (!isSaved) _events.emit(SettingsUiEvent.SaveFailed)
        }
    }
}
